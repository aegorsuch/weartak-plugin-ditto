// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.Context
import com.weartak.plugin.ditto.CutoverReceiptStore
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.syncDirectory
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only receipt format, not a wire contract. The caller must authenticate the binding,
 * validate payload semantics and authorize ownership before admission. A committed effect must
 * prove durable native application. LOCAL_PROCESSED only records a successful local write
 * and ledger acknowledgment; it does not prove native durability or delivery.
 */
internal class PointOperationInbox(
    private val storage: GroupBlobStore,
    internal val access: PointAccessGate = PointAccessGate.process,
) {
    enum class Outcome { ABSENT, UNCERTAIN, COMMITTED, REJECTED, CONFLICT, LOCAL_PROCESSED }
    enum class ProvenEffect { COMMITTED, REJECTED, STAGED, LOCAL_PROCESSED }

    internal data class StoredRequest(
        val operation: PointOperationV1,
        val payload: ByteArray?,
        val outcome: Outcome,
    )

    private data class Record(
        val domain: String,
        val cutoverId: String,
        val point: ByteArray,
        val digest: ByteArray,
        val outcome: Outcome,
        val operation: PointOperationV1,
        val payload: ByteArray?,
    )
    private var poisoned = false
    private var effectThread: Thread? = null
    private var effectPoint: String? = null
    private var effectTag: String? = null

    init {
        access.registerInbox(this)
    }

    internal fun isCurrentEffect(uid: String, tag: String): Boolean = synchronized(processLock) {
        effectThread === Thread.currentThread() && effectPoint == uid && effectTag == tag
    }

    internal fun currentEffectTag(uid: String): String? = synchronized(processLock) {
        if (effectThread === Thread.currentThread() && effectPoint == uid) effectTag else null
    }

    internal fun checkUncertain(uid: String, allowedTag: String?) = synchronized(processLock) {
        check(!poisoned) { "Point operation recovery required" }
        check(read().values.none {
            it.operation.pointUid == uid && it.outcome == Outcome.UNCERTAIN &&
                (allowedTag == null || receiptTag(it.domain, it.cutoverId, it.operation, it.payload) != allowedTag)
        }) { "Prior point operation outcome is uncertain" }
    }

    /**
     * The binding guard must be synchronous and exclude revocation for the entire operation.
     * Exceptions after intent persistence leave a durable uncertain record.
     */
    fun apply(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray?,
        withBinding: ((() -> Unit) -> Unit),
        validate: (PointOperationV1, ByteArray?) -> Unit,
        effect: (PointOperationV1, ByteArray?) -> ProvenEffect,
    ): Outcome = access.runtime {
        synchronized(processLock) {
            check(!poisoned) { "Point operation recovery required" }
            val bytes = payload?.copyOf()
            val key = key(domain, cutoverId, operation.operationId)
            val point = pointKey(domain, cutoverId, operation.pointUid)
            val digest = digest(operation, bytes)
            var outcome = Outcome.UNCERTAIN
            guarded(withBinding) {
                val records = read()
                val previous = records[key]
                if (previous != null) {
                    outcome = existing(previous, digest)
                    return@guarded
                }
                access.checkPoint(operation.pointUid)
                validate(operation, bytes?.copyOf())
                check(records.size < MAX_RECORDS) { "Point operation receipt capacity reached" }
                records[key] = Record(domain, cutoverId, point, digest, Outcome.UNCERTAIN, operation, bytes)
                persist(records)
                check(effectThread == null) { "Point effect already admitted" }
                effectThread = Thread.currentThread()
                effectPoint = operation.pointUid
                effectTag = receiptTag(domain, cutoverId, operation, bytes)
                val applied = try {
                    effect(operation, bytes?.copyOf())
                } finally {
                    effectThread = null
                    effectPoint = null
                    effectTag = null
                }
                val terminal = when (applied) {
                    ProvenEffect.COMMITTED -> Outcome.COMMITTED
                    ProvenEffect.REJECTED -> Outcome.REJECTED
                    ProvenEffect.STAGED -> Outcome.UNCERTAIN
                    ProvenEffect.LOCAL_PROCESSED -> Outcome.LOCAL_PROCESSED
                }
                if (terminal != Outcome.UNCERTAIN) {
                    records[key] = Record(domain, cutoverId, point, digest, terminal, operation, bytes)
                    persist(records)
                }
                outcome = terminal
            }
            outcome
        }
    }

    fun recoverLocal(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        withBinding: ((() -> Unit) -> Unit),
        acknowledged: (String) -> Boolean,
    ): Outcome = access.runtime {
        synchronized(processLock) {
            check(!poisoned) { "Point operation recovery required" }
            val key = key(domain, cutoverId, operation.operationId)
            val digest = digest(operation, payload)
            var outcome = Outcome.UNCERTAIN
            guarded(withBinding) {
                val records = read()
                val previous = records[key]
                outcome = if (previous == null) Outcome.UNCERTAIN else existing(previous, digest)
                if (previous != null && outcome == Outcome.UNCERTAIN &&
                    acknowledged(receiptTag(domain, cutoverId, operation, payload))) {
                    records[key] = previous.copy(outcome = Outcome.LOCAL_PROCESSED)
                    persist(records)
                    outcome = Outcome.LOCAL_PROCESSED
                }
            }
            outcome
        }
    }

    /** ABSENT is a local observation, not proof that prior attempts were drained or had no effect. */
    fun lookup(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray?,
        withBinding: ((() -> Unit) -> Unit),
    ): Outcome = access.runtime {
        synchronized(processLock) {
            check(!poisoned) { "Point operation recovery required" }
            val key = key(domain, cutoverId, operation.operationId)
            val digest = digest(operation, payload?.copyOf())
            var outcome = Outcome.UNCERTAIN
            guarded(withBinding) {
                outcome = read()[key]?.let { existing(it, digest) } ?: Outcome.ABSENT
            }
            outcome
        }
    }

    /** Recovery inspection only; possession of a stored request does not authorize replay. */
    fun storedRequest(
        domain: String,
        cutoverId: String,
        operationId: String,
        withBinding: ((() -> Unit) -> Unit),
    ): StoredRequest? = access.runtime {
        synchronized(processLock) {
            check(!poisoned) { "Point operation recovery required" }
            val key = key(domain, cutoverId, operationId)
            var result: StoredRequest? = null
            guarded(withBinding) {
                read()[key]?.let {
                    check(it.operation.operationId == operationId && MessageDigest.isEqual(
                        it.point, pointKey(domain, cutoverId, it.operation.pointUid),
                    )) { "Invalid point receipt scope" }
                    result = StoredRequest(it.operation, it.payload?.copyOf(), it.outcome)
                }
            }
            result
        }
    }

    private fun guarded(withBinding: ((() -> Unit) -> Unit), operation: () -> Unit) {
        var entered = false
        val active = AtomicBoolean(true)
        var failure: Exception? = null
        val caller = Thread.currentThread()
        try {
            withBinding {
                check(active.get() && Thread.currentThread() === caller && !entered) { "Invalid point binding guard" }
                entered = true
                try {
                    operation()
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        } finally {
            active.set(false)
        }
        failure?.let { throw it }
        check(entered) { "Point binding unavailable" }
    }

    private fun existing(record: Record, digest: ByteArray): Outcome =
        if (MessageDigest.isEqual(record.digest, digest)) record.outcome else Outcome.CONFLICT

    private fun persist(records: Map<String, Record>) {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(records.size)
            records.toSortedMap().forEach { (key, record) ->
                output.write(hexBytes(key))
                output.write(record.point)
                output.write(record.digest)
                output.writeByte(when (record.outcome) {
                    Outcome.UNCERTAIN -> 0
                    Outcome.COMMITTED -> 1
                    Outcome.REJECTED -> 2
                    Outcome.LOCAL_PROCESSED -> 3
                    else -> error("Invalid point receipt")
                })
                output.writeText(record.domain)
                output.writeText(record.cutoverId)
                output.writeOperation(record.operation, record.payload)
            }
        }
        val data = body.toByteArray()
        val encoded = data + sha256(data)
        check(encoded.size <= MAX_FILE_BYTES) { "Point operation storage capacity reached" }
        try {
            storage.write(encoded)
            check(storage.read()?.contentEquals(encoded) == true) { "Point receipt readback failed" }
        } catch (error: Exception) {
            poisoned = true
            throw error
        }
    }

    private fun read(): MutableMap<String, Record> {
        val bytes = storage.read() ?: return mutableMapOf()
        check(bytes.size in 44..MAX_FILE_BYTES) { "Invalid point receipt storage" }
        val body = bytes.copyOfRange(0, bytes.size - 32)
        check(MessageDigest.isEqual(sha256(body), bytes.copyOfRange(bytes.size - 32, bytes.size))) {
            "Invalid point receipt storage"
        }
        val result = mutableMapOf<String, Record>()
        DataInputStream(ByteArrayInputStream(body)).use { input ->
            check(input.readInt() == MAGIC && input.readInt() == VERSION) { "Invalid point receipt storage" }
            val count = input.readInt()
            check(count in 0..MAX_RECORDS) {
                "Invalid point receipt storage"
            }
            repeat(count) {
                val key = ByteArray(32).also(input::readFully).toHex()
                val point = ByteArray(32).also(input::readFully)
                val digest = ByteArray(32).also(input::readFully)
                val outcome = when (input.readUnsignedByte()) {
                    0 -> Outcome.UNCERTAIN
                    1 -> Outcome.COMMITTED
                    2 -> Outcome.REJECTED
                    3 -> Outcome.LOCAL_PROCESSED
                    else -> error("Invalid point receipt storage")
                }
                val domain = requireNotNull(input.readText())
                val cutoverId = requireNotNull(input.readText())
                val (operation, payload) = input.readOperation()
                check(key == key(domain, cutoverId, operation.operationId) &&
                    MessageDigest.isEqual(point, pointKey(domain, cutoverId, operation.pointUid))) {
                    "Invalid point receipt scope"
                }
                check(MessageDigest.isEqual(digest, digest(operation, payload))) { "Invalid point request digest" }
                check(result.put(key, Record(domain, cutoverId, point, digest, outcome, operation, payload)) == null) {
                    "Duplicate point receipt"
                }
            }
            check(input.available() == 0) { "Invalid point receipt storage" }
        }
        return result
    }

    companion object {
        private const val MAGIC = 0x5754504f
        private const val VERSION = 4
        private const val DIGEST_VERSION = 2
        private const val MAX_RECORDS = 4096
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
        private val processLock = Any()

        fun forApp(
            context: Context,
            directory: File = context.applicationContext.noBackupFilesDir,
            namespace: String? = null,
            access: PointAccessGate = PointAccessGate.process,
        ): PointOperationInbox {
            access.checkStorageNamespace(namespace)
            val file = File(directory, "ditto-point-operations-v1.bin")
            val pending = File(file.path + ".new")
            val atomic = AtomicGroupBlobStore(file, ::syncDirectory)
            val guarded = object : GroupBlobStore {
                override fun read(): ByteArray? {
                    check(!pending.exists()) { "Point receipt staging interrupted" }
                    return atomic.read()
                }
                override fun write(bytes: ByteArray) {
                    check(!pending.exists()) { "Point receipt staging interrupted" }
                    atomic.write(bytes)
                }
            }
            return PointOperationInbox(guarded, access)
        }

        private fun key(domain: String, cutoverId: String, operationId: String): String {
            require(domain.isNotBlank() && domain.length <= 512 && domain.none(Char::isISOControl))
            require(CutoverReceiptStore.valid(cutoverId))
            require(operationId.isNotBlank() && operationId.length <= PointContractV1.MAX_TEXT_UTF16_UNITS &&
                operationId.toByteArray(Charsets.UTF_8).size <= PointContractV1.MAX_ID_BYTES &&
                operationId.none(Char::isISOControl)) { "Invalid point operation ID" }
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).use {
                it.writeText(domain)
                it.writeText(cutoverId)
                it.writeText(operationId)
            }
            return sha256(encoded.toByteArray()).toHex()
        }

        private fun pointKey(domain: String, cutoverId: String, uid: String): ByteArray {
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).use {
                it.writeText(domain)
                it.writeText(cutoverId)
                it.writeText(uid)
            }
            return sha256(encoded.toByteArray())
        }

        fun receiptTag(domain: String, cutoverId: String, operation: PointOperationV1, payload: ByteArray?): String =
            sha256(hexBytes(key(domain, cutoverId, operation.operationId)) + digest(operation, payload)).toHex()

        fun operationKey(domain: String, cutoverId: String, operation: PointOperationV1): String =
            key(domain, cutoverId, operation.operationId)

        fun requestDigest(operation: PointOperationV1, payload: ByteArray?): String =
            digest(operation, payload).toHex()

        private fun digest(operation: PointOperationV1, payload: ByteArray?): ByteArray {
            require(operation.direction == PointContractV1.HOST_TO_PLUGIN &&
                PointContractV1.isValidOperation(operation, payload != null) &&
                operation.payloadLength == (payload?.size ?: 0)) { "Invalid point operation" }
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).use {
                it.writeInt(DIGEST_VERSION)
                it.writeInt(operation.direction)
                it.writeInt(operation.kind)
                it.writeText(operation.operationId)
                it.writeText(operation.peer)
                it.writeText(operation.owner)
                it.writeText(operation.pointUid)
                it.writeText(operation.revision)
                it.writeLong(operation.eventTimeMillis)
                it.writeLong(operation.deletedAtMillis)
                it.writeText(operation.authorCallsign)
                it.writeInt(operation.payloadKind)
                it.writeInt(operation.payloadLength)
                if (payload != null) it.write(sha256(payload))
            }
            return sha256(encoded.toByteArray())
        }

        private fun DataOutputStream.writeText(value: String?) {
            if (value == null) {
                writeInt(-1)
                return
            }
            val encoded = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value))
            writeInt(encoded.remaining())
            val bytes = ByteArray(encoded.remaining())
            encoded.get(bytes)
            write(bytes)
        }

        private fun DataOutputStream.writeOperation(operation: PointOperationV1, payload: ByteArray?) {
            writeInt(operation.direction)
            writeInt(operation.kind)
            writeText(operation.operationId)
            writeText(operation.peer)
            writeText(operation.owner)
            writeText(operation.pointUid)
            writeText(operation.revision)
            writeLong(operation.eventTimeMillis)
            writeLong(operation.deletedAtMillis)
            writeText(operation.authorCallsign)
            writeInt(operation.payloadKind)
            writeInt(operation.payloadLength)
            writeBoolean(payload != null)
            if (payload != null) write(payload)
        }

        private fun DataInputStream.readOperation(): Pair<PointOperationV1, ByteArray?> {
            val direction = readInt()
            val kind = readInt()
            val operationId = requireNotNull(readText())
            val peer = readText()
            val owner = requireNotNull(readText())
            val pointUid = requireNotNull(readText())
            val revision = readText()
            val eventTimeMillis = readLong()
            val deletedAtMillis = readLong()
            val authorCallsign = readText()
            val payloadKind = readInt()
            val payloadLength = readInt()
            val hasPayload = readBoolean()
            check(payloadLength in 0..MAX_FILE_BYTES && (!hasPayload || payloadLength <= available())) {
                "Invalid stored point payload"
            }
            val payload = if (hasPayload) ByteArray(payloadLength).also(::readFully) else null
            return PointOperationV1(
                direction, kind, operationId, peer, owner, pointUid, revision,
                eventTimeMillis, deletedAtMillis, authorCallsign, payloadKind, payloadLength,
            ) to payload
        }

        private fun DataInputStream.readText(): String? {
            val length = readInt()
            if (length == -1) return null
            check(length in 0..MAX_FILE_BYTES && length <= available()) { "Invalid stored point text" }
            val bytes = ByteArray(length).also(::readFully)
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun hexBytes(value: String): ByteArray =
            ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
