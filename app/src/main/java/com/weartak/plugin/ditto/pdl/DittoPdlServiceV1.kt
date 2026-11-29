// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.pdl

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.ditto.CommunityHostTrust
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlApplyResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlContractV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlSessionResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlStatusV1
import com.weartak.plugin.sdk.dittopdl.v1.IDittoPdlControlV1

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

internal class DittoPdlControl(
    private val callerUid: () -> Int,
    private val trusted: (Int) -> Boolean,
) : IDittoPdlControlV1.Stub() {
    private class Session(
        val uid: Int,
        val token: IBinder,
        val generation: Any,
        val death: IBinder.DeathRecipient,
    )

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
        session = Session(uid, token, generation, death)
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
            if (!trusted(uid)) return@synchronized DittoPdlApplyResultV1.UNAUTHORIZED
            if (active(uid, token) == null) return@synchronized DittoPdlApplyResultV1.INACTIVE_SESSION
            if (!DittoPdlContractV1.isValidOperationId(operationId) ||
                !DittoPdlContractV1.isValidIdentitySize(encodedIdentity)
            ) return@synchronized DittoPdlApplyResultV1.INVALID_ARGUMENT
            // Runtime ownership and isolated persistence are not yet available.
            DittoPdlApplyResultV1.UNAVAILABLE
        }

    override fun getApplyStatus(token: IBinder?, operationId: String?): Int = synchronized(lock) {
        val uid = callerUid()
        if (!trusted(uid)) return@synchronized DittoPdlStatusV1.UNAUTHORIZED
        if (active(uid, token) == null) return@synchronized DittoPdlStatusV1.INACTIVE_SESSION
        DittoPdlStatusV1.UNKNOWN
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
}
