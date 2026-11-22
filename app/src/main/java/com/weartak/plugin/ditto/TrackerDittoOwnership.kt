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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
    private val lock = ReentrantLock()
    private var nextGeneration = 0L
    @Volatile private var current: Lease? = null
    @Volatile private var uncertain = false

    private enum class Phase { ACQUIRING, OWNED, STOPPING }

    private inner class Lease(
        val uid: Int,
        val session: IBinder,
        val host: IBinder,
        val generation: Long,
    ) {
        @Volatile var phase = Phase.ACQUIRING
        @Volatile var cancelled = false
        private val nativeLock = Any()
        private var nativeAdmissions = 0
        private var nativeAdmissionClosed = false
        private var nativeEverAdmitted = false
        private var dependencyChanges = 0
        private var dependencyEpoch = 0L
        val sessionDeath = IBinder.DeathRecipient { onDeath(this) }
        val hostDeath = IBinder.DeathRecipient { onDeath(this) }

        fun nativeEpoch(): Long = synchronized(nativeLock) { dependencyEpoch }

        fun nativeEpochValid(epoch: Long): Boolean = synchronized(nativeLock) {
            current === this && phase == Phase.OWNED && !cancelled && !nativeAdmissionClosed &&
                dependencyChanges == 0 && dependencyEpoch == epoch
        }

        fun <T> withNativeAdmission(epoch: Long, operation: () -> T): T {
            synchronized(nativeLock) {
                check(nativeEpochValid(epoch)) {
                    "Inactive ownership lease"
                }
                nativeAdmissions++
                nativeEverAdmitted = true
            }
            return try {
                operation()
            } finally {
                synchronized(nativeLock) { nativeAdmissions-- }
            }
        }

        fun beginDependencyChange(): AutoCloseable? = synchronized(nativeLock) {
            if (current !== this) return@synchronized null
            if (dependencyChanges == Int.MAX_VALUE) {
                nativeAdmissionClosed = true
                cancelled = true
                uncertain = true
                return@synchronized null
            }
            dependencyChanges++
            advanceDependencyEpoch()
            if (nativeEverAdmitted) {
                nativeAdmissionClosed = true
                cancelled = true
                uncertain = true
            }
            val finished = AtomicBoolean(false)
            AutoCloseable {
                if (finished.compareAndSet(false, true)) {
                    synchronized(nativeLock) {
                        dependencyChanges--
                        advanceDependencyEpoch()
                    }
                }
            }
        }

        private fun advanceDependencyEpoch() {
            if (dependencyEpoch == Long.MAX_VALUE) {
                nativeAdmissionClosed = true
                cancelled = true
                uncertain = true
            } else {
                dependencyEpoch++
            }
        }

        fun grantIfOpen(): Boolean = synchronized(nativeLock) {
            if (nativeAdmissionClosed || cancelled) false else {
                phase = Phase.OWNED
                true
            }
        }

        fun beginRevocation(): Boolean? = synchronized(nativeLock) {
            if (current !== this) return@synchronized null
            nativeAdmissionClosed = true
            cancelled = true
            if (nativeAdmissions != 0 || !lock.tryLock()) {
                uncertain = true
                false
            } else {
                true
            }
        }

        fun detachIfCurrent() = synchronized(nativeLock) {
            if (current === this) current = null
        }
    }

    fun available(): Boolean = lock.withLock {
        !uncertain && current == null && leaseAvailable()
    }

    fun isActive(session: IBinder?, generation: Long): Boolean {
        val uid = requireTracker()
        return lock.withLock {
            activeLease(uid, session, generation) != null
        }
    }

    fun <T> serializeLeaseState(operation: () -> T): T = lock.withLock { operation() }

    fun beginNativeDependencyChange(session: IBinder?, generation: Long): AutoCloseable? {
        val lease = current ?: return null
        if (lease.session != session || lease.generation != generation) return null
        return lease.beginDependencyChange()
    }

    internal interface LeaseSnapshot {
        val uid: Int
        val session: IBinder
        val generation: Long
        fun belongsTo(owner: TrackerDittoOwnership): Boolean
        fun valid(): Boolean
        fun validForNative(): Boolean
        fun <T> withNativeAdmission(operation: () -> T): T
        fun <T> withLease(operation: (() -> Boolean) -> T): T?
    }

    fun captureLease(session: IBinder?, generation: Long): LeaseSnapshot? {
        val uid = requireTracker()
        return lock.withLock {
            val lease = activeLease(uid, session, generation) ?: return@withLock null
            val epoch = lease.nativeEpoch()
            object : LeaseSnapshot {
                override val uid = lease.uid
                override val session = lease.session
                override val generation = lease.generation
                override fun belongsTo(owner: TrackerDittoOwnership) = owner === this@TrackerDittoOwnership
                override fun valid(): Boolean = lock.withLock {
                    activeLease(uid, session, generation) === lease && stillTrusted(uid)
                }

                override fun validForNative(): Boolean =
                    lease.nativeEpochValid(epoch) &&
                        lease.session.isBinderAlive && lease.host.isBinderAlive && stillTrusted(uid)

                override fun <T> withNativeAdmission(operation: () -> T): T =
                    lease.withNativeAdmission(epoch, operation)

                override fun <T> withLease(operation: (() -> Boolean) -> T): T? = lock.withLock {
                    if (!valid()) return@withLock null
                    val result = operation(::valid)
                    if (!valid()) onDeath(lease)
                    if (valid()) result else null
                }
            }
        }
    }

    fun <T> withActiveLease(session: IBinder?, generation: Long, operation: (() -> Boolean) -> T): T? {
        val uid = requireTracker()
        return lock.withLock {
            val lease = activeLease(uid, session, generation) ?: return@withLock null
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
        val lease = lock.withLock {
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

        val mayQuiesce = lock.withLock {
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
        val cleanupNeeded = lock.withLock {
            if (quiesced && current === lease && !lease.cancelled &&
                session.isBinderAlive && hostBinder.isBinderAlive && stillTrusted(uid) &&
                canCompleteLease() && lease.grantIfOpen()
            ) {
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
        val lease = current
        if (lease == null || lease.uid != uid || lease.session != session || lease.generation != generation) {
            return result(DittoContractV1.LEASE_STALE)
        }
        when (lease.beginRevocation()) {
            null -> return result(DittoContractV1.LEASE_STALE)
            false -> return result(DittoContractV1.LEASE_UNCERTAIN)
            true -> Unit
        }
        try {
            if (current !== lease) return result(DittoContractV1.LEASE_STALE)
            if (lease.phase != Phase.OWNED) {
                return result(DittoContractV1.LEASE_STOPPING)
            }
            lease.phase = Phase.STOPPING
        } finally {
            lock.unlock()
        }
        return result(if (stop(lease)) DittoContractV1.LEASE_STOPPED else DittoContractV1.LEASE_UNCERTAIN)
    }

    private fun onDeath(lease: Lease) {
        if (lease.beginRevocation() != true) return
        val shouldStop = try {
            if (current !== lease) return
            if (lease.phase == Phase.OWNED) {
                lease.phase = Phase.STOPPING
                true
            } else {
                false
            }
        } finally {
            lock.unlock()
        }
        if (shouldStop) stop(lease)
    }

    private fun stop(lease: Lease): Boolean {
        if (uncertain) return false
        val stopped = try {
            runtime?.stopAndProveStopped() == true
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Tracker ownership cleanup failed", error)
            false
        }
        if (!stopped) Log.w(TAG, "Tracker ownership cleanup not proven")
        lock.withLock {
            if (!stopped) uncertain = true
            lease.detachIfCurrent()
        }
        unlink(lease)
        return stopped && !uncertain
    }

    private fun abandon(lease: Lease): Boolean {
        if (uncertain) return false
        val cleaned = try {
            runtime?.abortAcquisition() == true
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Tracker acquisition cleanup failed", error)
            false
        }
        lock.withLock {
            if (!cleaned) uncertain = true
            lease.detachIfCurrent()
        }
        unlink(lease)
        return cleaned && !uncertain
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
            val revokedLease = current?.takeIf { it.uid == uid }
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
