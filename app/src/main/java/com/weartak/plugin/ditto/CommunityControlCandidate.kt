package com.weartak.plugin.ditto

import android.os.BadParcelableException
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.community.v1.ICommunityIdentityControlV1
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production runtime provisioning remains disabled until ownership and recovery are proven.
 */
internal class CommunityControlCandidate(
    private val trustHost: (Int, String) -> Boolean,
    private val readAllowed: () -> Boolean = { false },
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val retryDelayMillis: Long = 500,
    private val owner: TrackerDittoOwnership? = null,
    private val profile: DittoPliProfile? = null,
) : RuntimeProvisioning {
    internal enum class State { UNAVAILABLE, RETRYING, UNAUTHORIZED, VALIDATED }

    private val lock = Any()
    private var closed = false
    @Volatile private var candidate: Candidate? = null
    private var pending: ScheduledFuture<*>? = null
    private var currentState = State.UNAVAILABLE

    private class Candidate(
        val uid: Int,
        val packageName: String,
        val binder: IBinder,
        val death: IBinder.DeathRecipient,
        val hostControl: IWearTakPluginControl?,
        val hostBinder: IBinder?,
        val session: IBinder?,
        val generation: Long,
    ) {
        val invalidated = AtomicBoolean(false)
    }

    internal class Inputs(
        val provisioning: DittoSharedKeyProvisioning,
        val uid: String,
        private val stillValid: () -> Boolean,
        private val nativeValid: () -> Boolean,
        private val nativeAdmission: ((() -> Unit) -> Unit),
    ) : PreparedRuntime {
        override fun valid() = stillValid()
        fun validForNative() = nativeValid()
        fun withNativeAdmission(operation: () -> Unit) {
            check(nativeValid()) { "Community lease no longer valid" }
            nativeAdmission {
                check(nativeValid()) { "Community lease no longer valid" }
                operation()
            }
        }
        override fun toString() = "CommunityInputs([REDACTED])"
    }

    internal val hasCandidate: Boolean get() = synchronized(lock) {
        candidate?.invalidated?.get() == false
    }
    internal val state: State get() = synchronized(lock) {
        if (candidate?.invalidated?.get() == true) State.UNAVAILABLE else currentState
    }

    fun initialize(
        uid: Int,
        packageName: String,
        extras: Bundle,
        control: IWearTakPluginControl? = null,
    ) {
        val pending = fenceCandidate(candidate)
        try {
            serialize {
                synchronized(lock) {
                    detach()
                    if (closed || !trustHost(uid, packageName) ||
                        extras.getInt(CommunityIdentityContract.EXTRA_VERSION, 0) != CommunityIdentityContract.VERSION
                    ) return@synchronized
                    val binder = extras.getBinder(CommunityIdentityContract.EXTRA_CONTROL) ?: return@synchronized
                    if (!binder.isBinderAlive) return@synchronized
                    val death = object : IBinder.DeathRecipient {
                        override fun binderDied() {
                            val selected = candidate ?: return
                            if (selected.death !== this) return
                            val change = fenceCandidate(selected)
                            try {
                                executor.execute {
                                    try {
                                        serialize {
                                            synchronized(lock) { if (candidate === selected) detach() }
                                        }
                                    } finally {
                                        change?.close()
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                Log.w("DittoPlugin", "Control death cleanup could not be scheduled; admission remains fenced")
                            }
                        }
                    }
                    val hostBinder = control?.asBinder()
                    try {
                        binder.linkToDeath(death, 0)
                        hostBinder?.linkToDeath(death, 0)
                    } catch (_: RemoteException) {
                        unlink(binder, death)
                        hostBinder?.let { unlink(it, death) }
                        return@synchronized
                    }
                    if (!binder.isBinderAlive || (hostBinder != null && !hostBinder.isBinderAlive)) {
                        unlink(binder, death)
                        hostBinder?.let { unlink(it, death) }
                        return@synchronized
                    }
                    candidate = Candidate(
                        uid, packageName, binder, death, control, hostBinder,
                        extras.getBinder(DittoPliProfile.SESSION), extras.getLong(DittoPliProfile.GENERATION, 0),
                    )
                }
            }
        } finally {
            pending?.close()
        }
    }

    override fun prepare(lease: TrackerDittoOwnership.LeaseSnapshot): PreparedRuntime? {
        val leaseOwner = owner ?: return null
        if (!lease.belongsTo(leaseOwner)) return null
        val selected = synchronized(lock) { candidate } ?: return null
        val host = selected.hostControl ?: return null
        val acceptedProfile = profile ?: return null
        fun controlsValid(): Boolean = selected.uid == lease.uid &&
            selected.session == lease.session && selected.generation == lease.generation &&
            acceptedProfile.matches(lease.session, lease.generation) &&
            synchronized(lock) {
                !closed && candidate === selected && !selected.invalidated.get() && selected.binder.isBinderAlive &&
                    selected.hostBinder?.isBinderAlive == true && trustHost(selected.uid, selected.packageName)
            }
        fun valid(): Boolean = lease.valid() && lease.validForNative() && controlsValid()
        if (!valid()) return null
        val community = ICommunityIdentityControlV1.Stub.asInterface(selected.binder)
        if (community.version != CommunityIdentityContract.VERSION || !valid()) return null
        val result = community.readCommunityIdentity() ?: return null
        if (!valid() || result.keySet() != setOf(CommunityIdentityContract.KEY_STATUS, CommunityIdentityContract.KEY_IDENTITY) ||
            result.getString(CommunityIdentityContract.KEY_STATUS) != CommunityIdentityContract.OK
        ) return null
        val encoded = result.getString(CommunityIdentityContract.KEY_IDENTITY) ?: return null
        val provisioning = DittoCommunityProvisioning.parse(encoded, System.currentTimeMillis())
        if (!valid()) return null
        val status = host.deviceStatus ?: return null
        if (!valid() || status.online || status.summary != "identity" ||
            status.telemetry.keySet() != setOf(DeviceStatusContract.KEY_TAK_UID)
        ) return null
        val uid = status.telemetry.getString(DeviceStatusContract.KEY_TAK_UID) ?: return null
        if (uid.isBlank() || uid.length > 512 || uid.any(Char::isISOControl) || !valid()) return null
        return Inputs(
            provisioning, uid, ::valid,
            { lease.validForNative() && controlsValid() },
            { operation -> lease.withNativeAdmission(operation) },
        )
    }

    fun start() = synchronized(lock) {
        val selected = candidate ?: return
        if (pending != null) return
        if (!readAllowed()) return
        if (!isCurrent(selected)) {
            detach()
            return
        }
        currentState = State.RETRYING
        pending = executor.schedule({ read(selected, 0) }, 0, TimeUnit.MILLISECONDS)
    }

    private fun read(selected: Candidate, retries: Int) {
        var completed = false
        try {
            readAttempt(selected, retries)
            completed = true
        } finally {
            if (!completed) synchronized(lock) {
                if (candidate === selected) {
                    pending = null
                    currentState = State.UNAVAILABLE
                    Log.w("DittoPlugin", "Community identity control failed")
                }
            }
        }
    }

    private fun readAttempt(selected: Candidate, retries: Int) {
        synchronized(lock) {
            if (!isCurrent(selected)) {
                if (candidate === selected) detach()
                return
            }
        }
        val control = ICommunityIdentityControlV1.Stub.asInterface(selected.binder)
        val result = try {
            if (control.version != CommunityIdentityContract.VERSION) {
                State.UNAVAILABLE
            } else {
                synchronized(lock) {
                    if (!isCurrent(selected)) {
                        if (candidate === selected) detach()
                        return
                    }
                }
                val response = control.readCommunityIdentity()
                synchronized(lock) {
                    if (!isCurrent(selected)) {
                        if (candidate === selected) detach()
                        return
                    }
                    validate(response)
                }
            }
        } catch (_: RemoteException) {
            State.UNAVAILABLE
        } catch (_: SecurityException) {
            State.UNAUTHORIZED
        } catch (_: BadParcelableException) {
            State.UNAVAILABLE
        }
        synchronized(lock) {
            if (!isCurrent(selected)) {
                if (candidate === selected) detach()
                return
            }
            if (result == State.RETRYING && retries < MAX_RETRIES) {
                pending = executor.schedule({ read(selected, retries + 1) }, retryDelayMillis, TimeUnit.MILLISECONDS)
            } else {
                pending = null
                currentState = if (result == State.RETRYING) State.UNAVAILABLE else result
            }
        }
    }

    private fun validate(result: Bundle?): State {
        if (result == null) return State.UNAVAILABLE
        @Suppress("DEPRECATION")
        val status = result.get(CommunityIdentityContract.KEY_STATUS) as? String
            ?: return State.UNAVAILABLE
        return when (status) {
            CommunityIdentityContract.INACTIVE ->
                if (result.keySet() == setOf(CommunityIdentityContract.KEY_STATUS)) {
                    State.RETRYING
                } else {
                    State.UNAVAILABLE
                }
            CommunityIdentityContract.UNAUTHORIZED ->
                if (result.keySet() == setOf(CommunityIdentityContract.KEY_STATUS)) {
                    State.UNAUTHORIZED
                } else {
                    State.UNAVAILABLE
                }
            CommunityIdentityContract.UNAVAILABLE -> State.UNAVAILABLE
            CommunityIdentityContract.OK -> {
                if (result.keySet() != setOf(
                        CommunityIdentityContract.KEY_STATUS,
                        CommunityIdentityContract.KEY_IDENTITY,
                    )
                ) return State.UNAVAILABLE
                @Suppress("DEPRECATION")
                val encoded = result.get(CommunityIdentityContract.KEY_IDENTITY) as? String
                    ?: return State.UNAVAILABLE
                if (validEncodedIdentity(encoded)) State.VALIDATED else State.UNAVAILABLE
            }
            else -> State.UNAVAILABLE
        }
    }

    private fun validEncodedIdentity(encoded: String): Boolean {
        val decoded = try {
            CommunityPdlEncoding.decode(encoded)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return (decoded.isNotEmpty()).also { decoded.fill(0) }
    }

    private fun isCurrent(selected: Candidate): Boolean =
        !closed && candidate === selected && !selected.invalidated.get() && readAllowed() && selected.binder.isBinderAlive &&
            trustHost(selected.uid, selected.packageName)

    fun invalidate() = changeCandidate { detach() }

    fun close() = changeCandidate {
        closed = true
        detach()
        executor.shutdownNow()
    }

    private fun changeCandidate(block: () -> Unit) {
        val pending = fenceCandidate(candidate)
        try {
            serialize { synchronized(lock) { block() } }
        } finally {
            pending?.close()
        }
    }

    private fun detach() {
        val old = candidate
        val change = fenceCandidate(old)
        try {
            pending?.cancel(false)
            pending = null
            currentState = State.UNAVAILABLE
            if (old == null) return
            candidate = null
            unlink(old.binder, old.death)
            old.hostBinder?.let { unlink(it, old.death) }
        } finally {
            change?.close()
        }
    }

    private fun fenceCandidate(selected: Candidate?): AutoCloseable? {
        if (selected == null || !selected.invalidated.compareAndSet(false, true)) return null
        return owner?.beginNativeDependencyChange(selected.session, selected.generation)
    }

    private fun unlink(binder: IBinder, death: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w("DittoPlugin", "Control death recipient unavailable")
        }
    }

    private fun <T> serialize(block: () -> T): T =
        if (owner == null) block() else owner.serializeLeaseState(block)

    private companion object {
        const val MAX_RETRIES = 20
    }
}
