// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.pdl

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.ditto.CommunityHostTrust
import com.weartak.plugin.ditto.LocalRetirementBarrier
import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlApplyResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlContractV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlSessionResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlStatusV1
import com.weartak.plugin.sdk.dittopdl.v1.IDittoPdlControlV1
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class DittoPdlServiceV1 : Service() {
    private var binder: DittoPdlControl? = null

    private fun createControl(): DittoPdlControl {
        val trust = CommunityHostTrust(packageManager)
        return DittoPdlControl(
            callerUid = Binder::getCallingUid,
            trusted = { uid ->
                val permission = try {
                    packageManager.getPermissionInfo(DittoPdlContractV1.BIND_PERMISSION, 0)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                }
                trust.matches(uid, HOST_PACKAGE) &&
                    packageManager.checkPermission(DittoPdlContractV1.BIND_PERMISSION, HOST_PACKAGE) ==
                    PackageManager.PERMISSION_GRANTED &&
                    permission?.protection == PermissionInfo.PROTECTION_SIGNATURE &&
                    packageManager.checkSignatures(permission.packageName, packageName) ==
                    PackageManager.SIGNATURE_MATCH
            },
            saveForSession = { uid -> StoppedPdlSave.forSession(applicationContext, uid) },
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != DittoPdlContractV1.ACTION) return null
        return binder ?: createControl().also { binder = it }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        binder?.close()
        binder = null
        return false
    }

    override fun onDestroy() {
        binder?.close()
        binder = null
        super.onDestroy()
    }

    private companion object {
        const val HOST_PACKAGE = "com.aitech.weartak_civ"
    }
}

internal class PdlOperationSlot {
    private val occupied = AtomicBoolean(false)
    fun acquire(): Boolean = occupied.compareAndSet(false, true)
    fun release() { check(occupied.compareAndSet(true, false)) }
    fun busy(): Boolean = occupied.get()

    companion object {
        val PROCESS = PdlOperationSlot()
    }
}

internal class DittoPdlControl(
    private val callerUid: () -> Int,
    private val trusted: (Int) -> Boolean,
    private val saveForSession: (Int) -> StoppedPdlSave? = { null },
    private val executor: Executor = WORKER,
    private val operationSlot: PdlOperationSlot = PdlOperationSlot.PROCESS,
) : IDittoPdlControlV1.Stub() {
    private class Session(
        val uid: Int,
        val token: IBinder,
        val generation: Any,
        val death: IBinder.DeathRecipient,
        val save: StoppedPdlSave?,
    ) {
        val retirement = LocalRetirementBarrier()
        var operation: Operation? = null
    }

    private class Operation(val id: String, val digest: ByteArray, var identity: String?) {
        var status = DittoPdlStatusV1.PENDING
    }

    private class SessionRevoked : IllegalStateException()

    private val lock = Any()
    private var session: Session? = null
    private var closed = false

    override fun openSession(token: IBinder?): Int = synchronized(lock) {
        val uid = callerUid()
        if (!trusted(uid)) return@synchronized DittoPdlSessionResultV1.UNAUTHORIZED
        if (token == null) return@synchronized DittoPdlSessionResultV1.INVALID_ARGUMENT
        if (closed) return@synchronized DittoPdlSessionResultV1.UNAVAILABLE
        val current = session
        if (current != null) {
            if (!current.token.isBinderAlive) remove(current)
            else return@synchronized if (current.uid == uid && current.token === token) {
                DittoPdlSessionResultV1.OK
            } else {
                DittoPdlSessionResultV1.BUSY
            }
        }
        if (operationSlot.busy()) return@synchronized DittoPdlSessionResultV1.BUSY
        val generation = Any()
        val death = IBinder.DeathRecipient {
            synchronized(lock) {
                session?.takeIf { it.generation === generation }?.let(::remove)
            }
        }
        try {
            token.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            return@synchronized DittoPdlSessionResultV1.UNAVAILABLE
        }
        if (!token.isBinderAlive) {
            unlink(token, death)
            return@synchronized DittoPdlSessionResultV1.UNAVAILABLE
        }
        session = Session(uid, token, generation, death, saveForSession(uid))
        DittoPdlSessionResultV1.OK
    }

    override fun closeSession(token: IBinder?): Int = synchronized(lock) {
        val uid = callerUid()
        if (!trusted(uid)) return@synchronized DittoPdlSessionResultV1.UNAUTHORIZED
        val current = active(uid, token) ?: return@synchronized DittoPdlSessionResultV1.INACTIVE_SESSION
        remove(current)
        DittoPdlSessionResultV1.OK
    }

    override fun getVersion(token: IBinder?): Int = synchronized(lock) {
        val uid = callerUid()
        if (trusted(uid) && active(uid, token) != null) {
            DittoPdlContractV1.VERSION
        } else {
            DittoPdlContractV1.VERSION_UNAVAILABLE
        }
    }

    override fun applyCustomPdl(token: IBinder?, operationId: String?, encodedIdentity: String?): Int =
        synchronized(lock) {
            val uid = callerUid()
            if (!trusted(uid)) return@synchronized if (ownsOperation(uid, token, operationId)) {
                DittoPdlApplyResultV1.UNCERTAIN
            } else {
                DittoPdlApplyResultV1.UNAUTHORIZED
            }
            val current = active(uid, token) ?: return@synchronized DittoPdlApplyResultV1.INACTIVE_SESSION
            val existing = current.operation
            if (existing != null &&
                (existing.id != operationId || !DittoPdlContractV1.isValidIdentitySize(encodedIdentity))
            ) return@synchronized DittoPdlApplyResultV1.OPERATION_CONFLICT
            if (!DittoPdlContractV1.isValidOperationId(operationId) ||
                !DittoPdlContractV1.isValidIdentitySize(encodedIdentity)
            ) return@synchronized DittoPdlApplyResultV1.INVALID_ARGUMENT
            val identity = checkNotNull(encodedIdentity)
            val id = checkNotNull(operationId)
            val bytes = identity.toByteArray(Charsets.UTF_16BE)
            val digest = try {
                MessageDigest.getInstance("SHA-256").digest(bytes)
            } finally {
                bytes.fill(0)
            }
            current.operation?.let {
                return@synchronized if (it.id == id && MessageDigest.isEqual(it.digest, digest)) {
                    DittoPdlApplyResultV1.ACCEPTED_PENDING
                } else {
                    DittoPdlApplyResultV1.OPERATION_CONFLICT
                }
            }
            if (current.save == null) return@synchronized DittoPdlApplyResultV1.UNAVAILABLE
            if (!operationSlot.acquire()) return@synchronized DittoPdlApplyResultV1.BUSY
            val operation = Operation(id, digest, identity)
            current.operation = operation
            try {
                executor.execute { perform(current, operation) }
            } catch (_: RejectedExecutionException) {
                current.operation = null
                operation.identity = null
                operationSlot.release()
                Log.w(TAG, "PDL save worker unavailable")
                return@synchronized DittoPdlApplyResultV1.UNAVAILABLE
            }
            DittoPdlApplyResultV1.ACCEPTED_PENDING
        }

    override fun getApplyStatus(token: IBinder?, operationId: String?): Int = synchronized(lock) {
        val uid = callerUid()
        if (!trusted(uid)) return@synchronized if (ownsOperation(uid, token, operationId)) {
            DittoPdlStatusV1.UNCERTAIN
        } else {
            DittoPdlStatusV1.UNAUTHORIZED
        }
        val current = active(uid, token) ?: return@synchronized DittoPdlStatusV1.INACTIVE_SESSION
        current.operation?.takeIf { it.id == operationId }?.status ?: DittoPdlStatusV1.UNKNOWN
    }

    private fun ownsOperation(uid: Int, token: IBinder?, operationId: String?): Boolean {
        val current = session ?: return false
        return current.uid == uid && current.token === token && current.operation?.id == operationId &&
            current.operation != null
    }

    private fun perform(current: Session, operation: Operation) {
        var writeStarted = false
        fun failed(error: Exception): Int {
            Log.w(TAG, "PDL save failed: ${error.javaClass.simpleName}")
            return if (writeStarted) DittoPdlStatusV1.UNCERTAIN else DittoPdlStatusV1.REJECTED
        }
        try {
            val identity = checkNotNull(operation.identity).trim()
            DittoCommunityProvisioning.parse(identity, System.currentTimeMillis())
            val status = checkNotNull(current.save).save(identity) { write ->
                val admission = synchronized(lock) {
                    if (closed || session !== current || !current.token.isBinderAlive || !trusted(current.uid)) {
                        null
                    } else {
                        current.retirement.enter(LocalRetirementBarrier.Kind.CALL)
                    }
                } ?: throw SessionRevoked()
                admission.use {
                    writeStarted = true
                    write()
                }
            }
            synchronized(lock) { operation.status = status }
        } catch (error: IOException) {
            synchronized(lock) { operation.status = failed(error) }
        } catch (error: GeneralSecurityException) {
            synchronized(lock) { operation.status = failed(error) }
        } catch (error: SecurityException) {
            synchronized(lock) { operation.status = failed(error) }
        } catch (error: IllegalArgumentException) {
            synchronized(lock) { operation.status = failed(error) }
        } catch (error: IllegalStateException) {
            synchronized(lock) { operation.status = failed(error) }
        } finally {
            synchronized(lock) {
                if (operation.status == DittoPdlStatusV1.PENDING) {
                    operation.status = DittoPdlStatusV1.UNCERTAIN
                    Log.w(TAG, "PDL save exited without a terminal receipt")
                }
                operation.identity = null
            }
            operationSlot.release()
        }
    }

    fun close() = synchronized(lock) {
        closed = true
        session?.let(::remove)
    }

    private fun active(uid: Int, token: IBinder?): Session? {
        val current = session ?: return null
        if (!current.token.isBinderAlive) {
            remove(current)
            return null
        }
        return current.takeIf { !closed && it.uid == uid && it.token === token }
    }

    private fun remove(current: Session) {
        if (session !== current) return
        current.retirement.seal()
        session = null
        unlink(current.token, current.death)
    }

    private fun unlink(token: IBinder, death: IBinder.DeathRecipient) {
        try {
            token.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            // The token may already have died.
        }
    }

    private companion object {
        const val TAG = "DittoPdl"
        val WORKER: Executor = Executors.newSingleThreadExecutor {
            Thread(it, "ditto-pdl-save").apply { isDaemon = true }
        }
    }
}
