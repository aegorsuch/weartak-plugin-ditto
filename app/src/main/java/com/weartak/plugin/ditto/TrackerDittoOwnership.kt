// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.DittoLeaseResultV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.ditto.v1.IDittoOwnershipV1

// A future runtime must not start before the lease and must prove complete shutdown.
internal interface TrackerOwnershipRuntime {
    fun canAcquireLease(): Boolean
    fun prepareLease(): Boolean = true
    fun canCompleteLease(): Boolean = canAcquireLease()
    fun abortAcquisition(): Boolean = true
    fun stopAndProveStopped(): Boolean
}

internal class TrackerDittoOwnership(
    private val isTrusted: (Int) -> Boolean,
    private val runtime: TrackerOwnershipRuntime?,
) : IDittoOwnershipV1.Stub() {
    private val lock = Any()
    private var nextGeneration = 0L
    private var current: Lease? = null
    private var uncertain = false

    private enum class Phase { ACQUIRING, OWNED, STOPPING }

    private inner class Lease(
        val uid: Int,
        val session: IBinder,
        val host: IBinder,
        val generation: Long,
    ) {
        var phase = Phase.ACQUIRING
        var cancelled = false
        val sessionDeath = IBinder.DeathRecipient { onDeath(this) }
        val hostDeath = IBinder.DeathRecipient { onDeath(this) }
    }

    fun available(): Boolean = synchronized(lock) {
        !uncertain && current == null && leaseAvailable()
    }

    fun isActive(session: IBinder?, generation: Long): Boolean {
        val uid = requireTracker()
        return synchronized(lock) {
            activeLease(uid, session, generation) != null
        }
    }

    fun <T> withActiveLease(session: IBinder?, generation: Long, operation: (() -> Boolean) -> T): T? {
        val uid = requireTracker()
        return synchronized(lock) {
            val lease = activeLease(uid, session, generation) ?: return@synchronized null
            val valid = { activeLease(uid, session, generation) === lease && stillTrusted(uid) }
            val result = operation(valid)
            if (!valid()) onDeath(lease)
            if (valid()) result else null
        }
    }

    private fun activeLease(uid: Int, session: IBinder?, generation: Long): Lease? {
        val lease = current
        return lease?.takeIf {
            it.phase == Phase.OWNED && !it.cancelled && it.uid == uid &&
                it.session == session && it.generation == generation &&
                it.session.isBinderAlive && it.host.isBinderAlive
        }
    }

    override fun acquire(session: IBinder?, host: IDittoHostControlV1?): DittoLeaseResultV1 {
        val uid = requireTracker()
        if (session == null || host == null) return result(DittoContractV1.LEASE_UNAVAILABLE)
        val hostBinder = host.asBinder() ?: return result(DittoContractV1.LEASE_UNAVAILABLE)
        val lease = synchronized(lock) {
            if (uncertain) return result(DittoContractV1.LEASE_UNCERTAIN)
            if (current != null) return result(DittoContractV1.LEASE_BUSY)
            if (!leaseAvailable() || nextGeneration == Long.MAX_VALUE) {
                return result(DittoContractV1.LEASE_UNAVAILABLE)
            }
            if (!prepareLease()) {
                uncertain = true
                return result(DittoContractV1.LEASE_UNCERTAIN)
            }
            Lease(uid, session, hostBinder, ++nextGeneration).also { current = it }
        }

        try {
            session.linkToDeath(lease.sessionDeath, 0)
            hostBinder.linkToDeath(lease.hostDeath, 0)
        } catch (error: RemoteException) {
            Log.w(TAG, "Tracker ownership death registration failed", error)
            return result(if (abandon(lease)) DittoContractV1.LEASE_UNAVAILABLE else DittoContractV1.LEASE_UNCERTAIN)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Tracker ownership death registration failed", error)
            return result(if (abandon(lease)) DittoContractV1.LEASE_UNAVAILABLE else DittoContractV1.LEASE_UNCERTAIN)
        }

        val mayQuiesce = synchronized(lock) {
            current === lease && !lease.cancelled && session.isBinderAlive && hostBinder.isBinderAlive
        }
        val quiesced = if (mayQuiesce) {
            try {
                host.quiesceBundledEngine()
            } catch (error: RemoteException) {
                Log.w(TAG, "Tracker bundled engine quiescence failed", error)
                false
            } catch (error: RuntimeException) {
                Log.w(TAG, "Tracker bundled engine quiescence failed", error)
                false
            }
        } else {
            false
        }
        val cleanupNeeded = synchronized(lock) {
            if (quiesced && current === lease && !lease.cancelled &&
                session.isBinderAlive && hostBinder.isBinderAlive && stillTrusted(uid) &&
                canCompleteLease()
            ) {
                lease.phase = Phase.OWNED
                return result(DittoContractV1.LEASE_ACQUIRED, lease.generation)
            }
            if (quiesced && current === lease) {
                lease.phase = Phase.STOPPING
                true
            } else {
                false
            }
        }
        if (cleanupNeeded) {
            return result(if (stop(lease)) DittoContractV1.LEASE_UNAVAILABLE else DittoContractV1.LEASE_UNCERTAIN)
        }
        return result(if (abandon(lease)) DittoContractV1.LEASE_UNAVAILABLE else DittoContractV1.LEASE_UNCERTAIN)
    }

    override fun release(session: IBinder?, generation: Long): DittoLeaseResultV1 {
        val uid = requireTracker()
        val lease = synchronized(lock) {
            val active = current
            if (active == null || active.uid != uid || active.session != session ||
                active.generation != generation
            ) return result(DittoContractV1.LEASE_STALE)
            if (active.phase != Phase.OWNED) {
                if (active.phase == Phase.ACQUIRING) active.cancelled = true
                return result(DittoContractV1.LEASE_STOPPING)
            }
            active.phase = Phase.STOPPING
            active
        }
        return result(if (stop(lease)) DittoContractV1.LEASE_STOPPED else DittoContractV1.LEASE_UNCERTAIN)
    }

    private fun onDeath(lease: Lease) {
        val shouldStop = synchronized(lock) {
            if (current !== lease) return
            lease.cancelled = true
            if (lease.phase == Phase.OWNED) {
                lease.phase = Phase.STOPPING
                true
            } else {
                false
            }
        }
        if (shouldStop) stop(lease)
    }

    private fun stop(lease: Lease): Boolean {
        val stopped = try {
            runtime?.stopAndProveStopped() == true
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Tracker ownership cleanup failed", error)
            false
        }
        if (!stopped) Log.w(TAG, "Tracker ownership cleanup not proven")
        synchronized(lock) {
            if (!stopped) uncertain = true
            if (current === lease) current = null
        }
        unlink(lease)
        return stopped
    }

    private fun abandon(lease: Lease): Boolean {
        val cleaned = try {
            runtime?.abortAcquisition() == true
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Tracker acquisition cleanup failed", error)
            false
        }
        synchronized(lock) {
            if (!cleaned) uncertain = true
            if (current === lease) current = null
        }
        unlink(lease)
        return cleaned
    }

    private fun unlink(lease: Lease) {
        unlink(lease.session, lease.sessionDeath)
        unlink(lease.host, lease.hostDeath)
    }

    private fun unlink(binder: IBinder, recipient: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(recipient, 0)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Tracker ownership death recipient removal failed", error)
        }
    }

    private fun leaseAvailable(): Boolean = try {
        runtime?.canAcquireLease() == true
    } catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        Log.w(TAG, "Tracker lease availability check failed", error)
        false
    }

    private fun prepareLease(): Boolean = try {
        runtime?.prepareLease() == true
    } catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        Log.w(TAG, "Tracker lease preparation failed", error)
        false
    }

    private fun canCompleteLease(): Boolean = try {
        runtime?.canCompleteLease() == true
    } catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        Log.w(TAG, "Tracker lease completion check failed", error)
        false
    }

    private fun stillTrusted(uid: Int): Boolean = try {
        isTrusted(uid)
    } catch (error: RuntimeException) {
        Log.w(TAG, "Tracker caller revalidation failed", error)
        false
    }

    private fun requireTracker(): Int {
        val uid = Binder.getCallingUid()
        if (!stillTrusted(uid)) {
            val revokedLease = synchronized(lock) { current?.takeIf { it.uid == uid } }
            if (revokedLease != null) onDeath(revokedLease)
            throw SecurityException("Ditto host caller not authorized")
        }
        return uid
    }

    private fun result(status: Int, generation: Long = 0) = DittoLeaseResultV1().apply {
        this.status = status
        this.generation = generation
    }

    companion object {
        private const val TAG = "TrackerDittoOwnership"
    }
}
