// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.IBinder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.util.SparseArray
import com.weartak.plugin.ditto.document.PointSnapshotFrame
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.sdk.pointcutover.v1.IPointCutoverV1
import com.weartak.plugin.sdk.pointcutover.v1.PointCutoverContractV1
import com.weartak.plugin.sdk.transport.TransportValidator
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class PointDescriptorInfo(val regular: Boolean, val length: Long, val readOnly: Boolean, val offset: Long = 0)

internal fun describePointDescriptor(fd: ParcelFileDescriptor): PointDescriptorInfo {
    val stat = Os.fstat(fd.fileDescriptor)
    val flags = Os.fcntlInt(fd.fileDescriptor, OsConstants.F_GETFL, 0)
    return PointDescriptorInfo(
        OsConstants.S_ISREG(stat.st_mode), stat.st_size,
        flags and OsConstants.O_ACCMODE == OsConstants.O_RDONLY, Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_CUR),
    )
}

/**
 * Inactive until wired. The session guard and exclusive import fence must share the
 * authenticated binding lifecycle and fence every point reader and writer.
 */
internal class PointCutoverBinderMigration(
    private val sessionId: String,
    private val binder: IBinder,
    private val snapshots: PointSnapshotStore,
    private val importer: PointSnapshotImporter,
    private val validSession: () -> Boolean,
    private val withCurrentSession: (() -> Unit) -> Unit,
    onHostDeath: () -> Unit,
    private val timeoutMillis: Long = 5_000,
    private val describe: (ParcelFileDescriptor) -> PointDescriptorInfo = ::describePointDescriptor,
    private val retirement: LocalRetirementBarrier? = null,
) : AutoCloseable {
    private val alive = AtomicBoolean(true)
    private val host = checkNotNull(IPointCutoverV1.Stub.asInterface(binder))
    private val death = IBinder.DeathRecipient {
        alive.set(false)
        onHostDeath()
    }
    private var transferId: String? = null
    private var prior: Transfer? = null
    private var uncertain = false

    init {
        require(TransportValidator.id(sessionId) && timeoutMillis > 0) { "Invalid point session" }
        binder.linkToDeath(death, 0)
        try {
            check(valid()) { "Point host unavailable" }
        } catch (error: RuntimeException) {
            unlink()
            throw error
        }
    }

    @Synchronized
    fun migrate(id: String) {
        require(TransportValidator.id(id)) { "Invalid point transfer" }
        check(valid() && !uncertain && (transferId == null || transferId == id)) {
            "Point migration session unavailable"
        }
        transferId = id
        val calls = BoundedSdkCalls(timeoutMillis, retirement)
        try {
            val transfer = try {
                calls.invoke { read(id) }
            } catch (error: ReadFailure) {
                if (error.code == PointCutoverContractV1.UNCERTAIN) uncertain = true
                throw error
            }
            check(valid() && (prior == null || prior!!.matches(transfer))) { "Point transfer changed" }
            prior = transfer
            var imported = false
            withCurrentSession {
                check(!imported && valid()) { "Point migration session unavailable" }
                PointSnapshotFrame.stage(
                    ByteArrayInputStream(transfer.payload), transfer.payload.size.toLong(),
                    transfer.localCount, transfer.watermarkCount, transfer.digest, snapshots, ::valid,
                )
                importer.import()
                check(valid()) { "Point migration session unavailable" }
                imported = true
            }
            check(imported) { "Point migration session unavailable" }

            var receivedReply = false
            val code = try {
                calls.invoke {
                    check(valid()) { "Point migration session unavailable" }
                    host.acknowledge(sessionId, id, transfer.nonce.copyOf())
                }.also { receivedReply = true }
            } finally {
                if (!receivedReply) uncertain = true
            }
            if (code == PointCutoverContractV1.UNCERTAIN ||
                code !in PointCutoverContractV1.OK..PointCutoverContractV1.UNCERTAIN
            ) uncertain = true
            check(code == PointCutoverContractV1.OK) { "Point host acknowledgment failed: $code" }
            var confirmed = false
            var completed = false
            try {
                withCurrentSession {
                    check(!confirmed && valid()) { "Point migration session unavailable" }
                    confirmed = true
                }
                check(confirmed) { "Point migration session unavailable" }
                completed = true
            } finally {
                if (!completed) uncertain = true
            }
        } finally {
            if (calls.isUncertain()) uncertain = true
            calls.shutdown()
        }
    }

    private fun read(id: String): Transfer {
        check(valid()) { "Point migration session unavailable" }
        val result = checkNotNull(host.read(sessionId, id))
        try {
            check(valid() && PointCutoverContractV1.isValidReadResult(result, id)) {
                "Invalid point host response"
            }
            val code = result.getInt(PointCutoverContractV1.KEY_CODE)
            if (code != PointCutoverContractV1.OK) throw ReadFailure(code)
            @Suppress("DEPRECATION")
            val fd = checkNotNull(result.getParcelable<ParcelFileDescriptor>(PointCutoverContractV1.KEY_PAYLOAD))
            val length = result.getLong(PointCutoverContractV1.KEY_LENGTH)
            val info = describe(fd)
            check(info.regular && info.length == length && info.readOnly && info.offset == 0L) { "Invalid point transfer descriptor" }
            val bytes = ByteArray(length.toInt())
            val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd))
            input.readFully(bytes)
            check(input.read() == -1 && valid()) { "Invalid point transfer descriptor" }
            return Transfer(
                bytes,
                checkNotNull(result.getByteArray(PointCutoverContractV1.KEY_NONCE)).copyOf(),
                checkNotNull(result.getByteArray(PointCutoverContractV1.KEY_DIGEST)).copyOf(),
                result.getInt(PointCutoverContractV1.KEY_LOCAL_COUNT),
                result.getInt(PointCutoverContractV1.KEY_WATERMARK_COUNT),
            )
        } finally {
            closeDescriptors(result)
        }
    }

    @Suppress("DEPRECATION")
    private fun closeDescriptors(bundle: Bundle) {
        val seen = IdentityHashMap<Any, Boolean>()
        val pending = ArrayDeque<Any>()
        var failure: Exception? = null
        fun record(error: Exception) {
            val first = failure
            if (first == null) failure = error else first.addSuppressed(error)
        }
        fun enqueue(value: Any?) {
            if (value != null) pending.addLast(value)
        }
        enqueue(bundle)
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (seen.put(value, true) != null) continue
            when (value) {
                is ParcelFileDescriptor -> try {
                    value.close()
                } catch (error: IOException) {
                    record(error)
                }
                is Bundle -> try {
                    value.keySet().forEach { key ->
                        try {
                            enqueue(value.get(key))
                        } catch (error: RuntimeException) {
                            record(error)
                        }
                    }
                } catch (error: RuntimeException) {
                    record(error)
                }
                is Array<*> -> value.forEach(::enqueue)
                is Iterable<*> -> value.forEach(::enqueue)
                is SparseArray<*> -> (0 until value.size()).forEach { enqueue(value.valueAt(it)) }
            }
        }
        failure?.let { throw it }
    }

    private fun valid() = alive.get() && binder.isBinderAlive && validSession()

    override fun close() {
        if (alive.getAndSet(false)) unlink()
    }

    private fun unlink() {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w("PointCutoverMigration", "Point host death recipient already removed")
        }
    }

    private class Transfer(
        val payload: ByteArray,
        val nonce: ByteArray,
        val digest: ByteArray,
        val localCount: Int,
        val watermarkCount: Int,
    ) {
        fun matches(other: Transfer) =
            payload.contentEquals(other.payload) && MessageDigest.isEqual(nonce, other.nonce) &&
                MessageDigest.isEqual(digest, other.digest) && localCount == other.localCount &&
                watermarkCount == other.watermarkCount
    }

    private class ReadFailure(val code: Int) : IllegalStateException("Point host read failed: $code")
}
