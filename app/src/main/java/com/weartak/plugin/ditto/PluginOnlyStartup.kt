// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.lifecycle.DittoBleSession
import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning
import com.weartak.plugin.ditto.lifecycle.DittoNetworkMonitor
import com.weartak.plugin.ditto.lifecycle.DittoPluginEngine
import com.weartak.plugin.ditto.lifecycle.DittoPointRetrySession
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface PluginOnlyEngine : AutoCloseable {
    fun publish(xml: String, valid: () -> Boolean)
    fun publish(xml: String, senderUid: String?, senderCallsign: String?, valid: () -> Boolean) = publish(xml, valid)
    fun startRoutes(
        pointHost: IPointHostV1,
        transport: PluginOnlyPliTransport,
        sessionId: String,
        ownerUid: String,
        valid: () -> Boolean,
        failed: () -> Unit,
    ) = Unit
    fun shutdownProven(): Boolean = false
    fun fenceUncertain() = Unit
    fun refreshPermissions() = Unit
}

internal class PluginOnlyIdentitySelection(
    private val defaultIdentity: String,
    private val hasStoredSettings: () -> Boolean,
    private val storedIdentity: () -> PdlIdentitySnapshot,
    private val isCurrentRevision: (PdlIdentityRevision) -> Boolean,
) {
    @Volatile private var selected: PdlIdentitySnapshot? = null

    fun refresh() {
        selected = if (hasStoredSettings()) {
            storedIdentity()
        } else {
            null
        }
    }

    fun isConfigured(): Boolean = !selectedIdentity().isNullOrBlank()

    fun selectedIdentity(): String? {
        val snapshot = selected
        return if (snapshot == null) defaultIdentity.takeIf(String::isNotBlank) else snapshot.identity
    }

    /** A current revision identifies only the saved selection, not an active runtime. */
    fun currentRevision(): PdlIdentityRevision? {
        val revision = selected?.revision ?: return null
        return revision.takeIf(isCurrentRevision)
    }
}

internal class PluginOnlyRuntimeGate {
    private val monitor = java.lang.Object()
    private var owner: Any? = null
    private var uncertain = false
    // A returned SDK close has no independent native-worker termination receipt.
    private var nativeAdmissionAttempted = false

    fun acquire(requester: Any, timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        synchronized(monitor) {
            while (true) {
                if (uncertain) return false
                if (owner === requester) return true
                if (owner == null) {
                    owner = requester
                    return true
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                try {
                    monitor.wait(maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining)))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
    }

    fun release(requester: Any, provenStopped: Boolean) = synchronized(monitor) {
        if (owner !== requester) return@synchronized
        if (!provenStopped) uncertain = true
        else if (!uncertain) owner = null
        monitor.notifyAll()
    }

    fun recordNativeAdmission(requester: Any) = synchronized(monitor) {
        check(owner === requester && !uncertain) { "Runtime ownership unavailable" }
        nativeAdmissionAttempted = true
    }

    fun hasNativeAdmission(): Boolean = synchronized(monitor) { nativeAdmissionAttempted }

    companion object {
        val PROCESS = PluginOnlyRuntimeGate()
    }
}

internal class PluginOnlyStartup(
    private val enabled: () -> Boolean,
    private val trusted: (Int, String) -> Boolean,
    @Suppress("unused") private val recovery: RecoveryFence?,
    private val startEngine: (DittoSharedKeyProvisioning, String, ((() -> Unit) -> Unit), () -> Unit) -> PluginOnlyEngine,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "ditto-plugin-only-start").apply { isDaemon = true }
    },
    private val readTimeoutMillis: Long = 5_000,
    private val communityIdentity: () -> String = { "" },
    private val prepareStart: () -> Unit = {},
    private val processGate: PluginOnlyRuntimeGate = PluginOnlyRuntimeGate.PROCESS,
    private val selectedRevision: () -> PdlIdentityRevision? = { null },
    private val isCurrentRevision: (PdlIdentityRevision) -> Boolean = { false },
) {
    internal enum class State { UNAVAILABLE, STARTING, STARTED, UNCERTAIN }
    private class ProcessGateUnavailable : IllegalStateException()

    private val lock = Any()
    private var connection: Connection? = null
    private var closed = false
    private var attempted = false
    private var startupRunning = false
    private var cleanupInProgress = false
    private var startRequested = false
    private var accepting = false
    private var nativeAdmitted = false
    private var activeGeneration: Generation? = null
    private var engine: PluginOnlyEngine? = null
    private var transport: PluginOnlyPliTransport? = null
    private var pointSession: PluginOnlyPointSession? = null
    private var stateListener: ((State) -> Unit)? = null
    private var startedRevision: PdlIdentityRevision? = null
    private var state = State.UNAVAILABLE
        set(value) {
            if (field == value) return
            if (value != State.STARTED) startedRevision = null
            field = value
            stateListener?.invoke(value)
        }

    private class Connection(
        val uid: Int,
        val packageName: String,
        val control: IWearTakPluginControl,
        val transport: IPluginTransportHostV1,
        val pointHost: IPointHostV1,
        val controlBinder: IBinder,
        val transportBinder: IBinder,
        val pointHostBinder: IBinder,
        val death: IBinder.DeathRecipient,
    )

    private class Generation {
        val retirement = LocalRetirementBarrier()
    }

    private data class Cleanup(
        val engine: PluginOnlyEngine?,
        val transport: PluginOnlyPliTransport?,
        val points: PluginOnlyPointSession?,
        val remoteTransportActive: Boolean,
        val generation: Generation?,
    )

    internal fun state(): State = synchronized(lock) { state }
    /** Process-local observation only; callers must separately fence their host session and operation. */
    internal fun activeIdentityRevision(): PdlIdentityRevision? = synchronized(lock) {
        val selected = connection ?: return@synchronized null
        val revision = startedRevision ?: return@synchronized null
        if (state != State.STARTED || engine == null || activeGeneration == null ||
            !current(selected) || !trusted(selected.uid, selected.packageName) ||
            !isCurrentRevision(revision)
        ) null else revision
    }

    /** Proves shutdown only during [operation], which must not start native work; callers must fence their host session. */
    internal fun <T : Any> withProvenStoppedRuntime(timeoutMillis: Long, operation: () -> T): T =
        checkNotNull(tryWithProvenStoppedRuntime(timeoutMillis, operation)) { "Plugin-only shutdown not proven" }

    /**
     * Null means no admission and no callback invocation. Callback failures propagate unchanged:
     * an ambiguous settings write must not be mistaken for a mutation-free unavailable result.
     */
    internal fun <T : Any> tryWithProvenStoppedRuntime(timeoutMillis: Long, operation: () -> T): T? {
        val reservation = Any()
        if (!processGate.acquire(reservation, timeoutMillis)) return null
        try {
            return synchronized(lock) {
                if (!stoppedHostIsLive()) return@synchronized null
                operation()
            }
        } finally {
            processGate.release(reservation, provenStopped = true)
        }
    }

    /** Recheck within a held stopped reservation; this observation alone does not admit writes. */
    internal fun stoppedHostIsLive(): Boolean = synchronized(lock) {
        val selected = connection ?: return@synchronized false
        !processGate.hasNativeAdmission() && !closed && trusted(selected.uid, selected.packageName) &&
            selected.controlBinder.isBinderAlive && selected.transportBinder.isBinderAlive &&
            selected.pointHostBinder.isBinderAlive &&
            state == State.UNAVAILABLE && !startupRunning && !cleanupInProgress &&
            !nativeAdmitted && !accepting && !attempted && activeGeneration == null &&
            engine == null && transport == null && pointSession == null
    }

    internal fun setStateListener(listener: ((State) -> Unit)?) = synchronized(lock) {
        stateListener = listener
        listener?.invoke(state)
    }

    fun initialize(uid: Int, packageName: String, extras: Bundle, control: IWearTakPluginControl?) {
        invalidate()
        if (!trusted(uid, packageName) ||
            extras.getInt(PLUGIN_ONLY_VERSION, 0) != VERSION ||
            extras.getInt(TransportContract.EXTRA_VERSION, 0) != TransportContract.VERSION ||
            extras.getInt(PointContractV1.EXTRA_VERSION, 0) != PointContractV1.VERSION ||
            control == null
        ) return
        val transportBinder = extras.getBinder(TransportContract.EXTRA_CONTROL) ?: return
        val pointHostBinder = extras.getBinder(PointContractV1.EXTRA_CONTROL) ?: return
        val controlBinder = control.asBinder() ?: return
        val transport = IPluginTransportHostV1.Stub.asInterface(transportBinder) ?: return
        val pointHost = IPointHostV1.Stub.asInterface(pointHostBinder) ?: return
        synchronized(lock) {
            if (closed || connection != null ||
                (attempted && !startupRunning && !cleanupInProgress)
            ) return
            val death = object : IBinder.DeathRecipient {
                override fun binderDied() {
                    invalidate(this)
                }
            }
            try {
                listOf(controlBinder, transportBinder, pointHostBinder).forEach { it.linkToDeath(death, 0) }
            } catch (_: RemoteException) {
                listOf(controlBinder, transportBinder, pointHostBinder).forEach { unlink(it, death) }
                Log.w(TAG, "Plugin-only host control unavailable")
                return
            }
            if (listOf(controlBinder, transportBinder, pointHostBinder).any { !it.isBinderAlive }) {
                listOf(controlBinder, transportBinder, pointHostBinder).forEach { unlink(it, death) }
                return
            }
            connection = Connection(
                uid, packageName, control, transport, pointHost, controlBinder, transportBinder, pointHostBinder, death,
            )
        }
    }

    fun start() {
        val shouldPrepare = synchronized(lock) {
            if (closed || connection == null) {
                false
            } else if (cleanupInProgress || startupRunning) {
                startRequested = true
                false
            } else if (attempted) {
                false
            } else {
                true
            }
        }
        if (!shouldPrepare) return
        val attempt = synchronized(lock) {
            if (closed) return@synchronized null
            val current = connection ?: return@synchronized null
            if (cleanupInProgress || startupRunning) {
                startRequested = true
                return@synchronized null
            }
            if (attempted) return@synchronized null
            attempted = true
            startupRunning = true
            accepting = true
            startRequested = false
            state = State.STARTING
            Generation().also { activeGeneration = it }.let { current to it }
        }
        val (selected, generation) = attempt ?: return
        try {
            executor.execute {
                var pending: PluginOnlyEngine? = null
                var pendingTransport: PluginOnlyPliTransport? = null
                var gateAcquired = false
                try {
                    checkConnection(selected)
                    if (!processGate.acquire(generation, readTimeoutMillis)) throw ProcessGateUnavailable()
                    gateAcquired = true
                    checkConnection(selected)
                    prepareStart()
                    val configured = synchronized(lock) {
                        check(currentConnection(selected)) { "Plugin-only connection unavailable" }
                        if (!enabled()) {
                            state = State.UNAVAILABLE
                            false
                        } else true
                    }
                    if (!configured) return@execute
                    checkValid(selected)
                    val identityRevision = selectedRevision()
                    val reads = BoundedSdkCalls(readTimeoutMillis)
                    val inputs = try {
                        reads.invoke { readInputs(selected) }
                    } finally {
                        reads.shutdown()
                    }
                    checkValid(selected)
                    val admit: (() -> Unit) -> Unit = { operation ->
                        check(trusted(selected.uid, selected.packageName)) { "Plugin-only host no longer trusted" }
                        val admission = synchronized(lock) {
                            check(current(selected) && activeGeneration === generation) {
                                "Plugin-only generation unavailable"
                            }
                            processGate.recordNativeAdmission(generation)
                            nativeAdmitted = true
                            checkNotNull(generation.retirement.enter(LocalRetirementBarrier.Kind.CALL)) {
                                "Plugin-only generation retired"
                            }
                        }
                        try {
                            operation()
                        } finally {
                            admission.close()
                        }
                    }
                    val started = startEngine(inputs.first, inputs.second, admit) {
                        invalidate(selected.death, generation)
                    }
                    pending = started
                    val hostStillTrusted = trusted(selected.uid, selected.packageName)
                    val accepted = synchronized(lock) {
                        if (hostStillTrusted && current(selected)) {
                            engine = started
                            state = State.STARTING
                            true
                        } else {
                            state = State.UNCERTAIN
                            false
                        }
                    }
                    pending = null
                    if (!accepted) {
                        synchronized(lock) { cleanupInProgress = true }
                        closeEngine(started, null, generation)
                    }
                    if (accepted) {
                        val pli = PluginOnlyPliTransport(
                            selected.transport, selected.uid,
                            { trusted(selected.uid, selected.packageName) },
                            { synchronized(lock) {
                                current(selected) && activeGeneration === generation && engine === started
                            } },
                            started::publish, { invalidate(selected.death, generation) },
                            publishHostCot = started::publish,
                        )
                        pendingTransport = pli
                        synchronized(lock) {
                            check(current(selected) && engine === started)
                            transport = pli
                        }
                        val transportSession = pli.register()
                        val points = PluginOnlyPointSession(
                            selected.pointHost, transportSession, selected.uid,
                            { trusted(selected.uid, selected.packageName) },
                            { synchronized(lock) {
                                current(selected) && activeGeneration === generation && engine === started
                            } },
                            readTimeoutMillis,
                        )
                        synchronized(lock) {
                            check(current(selected) && engine === started)
                            pointSession = points
                            pendingTransport = null
                        }
                        points.register()
                        check(synchronized(lock) {
                            current(selected) && engine === started && pointSession === points
                        }) { "Plugin-only point session unavailable" }
                        started.startRoutes(
                            selected.pointHost,
                            pli,
                            transportSession,
                            inputs.second,
                            { synchronized(lock) {
                                current(selected) && activeGeneration === generation && engine === started
                            } },
                        ) { invalidate(selected.death, generation) }
                        check(synchronized(lock) {
                            if (current(selected) && activeGeneration === generation &&
                                engine === started && pointSession === points
                            ) {
                                startedRevision = identityRevision
                                state = State.STARTED
                                true
                            } else false
                        }) { "Plugin-only routes unavailable" }
                    }
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    val stopped = synchronized(lock) {
                        connection === selected && !accepting && !closed
                    }
                    val processGateUnavailable = error.isProcessGateUnavailable()
                    if (!stopped && !processGateUnavailable) invalidate(selected.death, generation)
                    try {
                        if (pending != null) {
                            synchronized(lock) { cleanupInProgress = true }
                            closeEngine(checkNotNull(pending), null, generation)
                        }
                    } catch (closeError: Exception) {
                        if (closeError is InterruptedException) Thread.currentThread().interrupt()
                        error.addSuppressed(closeError)
                    }
                    val nativeAdmissionWithoutEngine = pending == null && synchronized(lock) {
                        nativeAdmitted && engine == null && !cleanupInProgress
                    }
                    if (nativeAdmissionWithoutEngine) {
                        processGate.release(generation, provenStopped = false)
                    }
                    synchronized(lock) {
                        state = if (nativeAdmitted || processGateUnavailable) {
                            State.UNCERTAIN
                        } else {
                            State.UNAVAILABLE
                        }
                    }
                    Log.w(TAG, "Plugin-only startup unavailable")
                } finally {
                    try {
                        pendingTransport?.let {
                            it.close()
                            if (!it.awaitLocalDrain(readTimeoutMillis)) {
                                Log.w(TAG, "Unattached plugin-only transport did not drain")
                            }
                        }
                    } finally {
                        if (gateAcquired && synchronized(lock) {
                                !nativeAdmitted && engine == null && !cleanupInProgress
                            }
                        ) {
                            processGate.release(generation, provenStopped = true)
                        }
                        finishStartup()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) {
                startupRunning = false
                accepting = false
                activeGeneration = null
                if (!nativeAdmitted) attempted = false
                state = if (nativeAdmitted) State.UNCERTAIN else State.UNAVAILABLE
            }
            Log.w(TAG, "Plugin-only startup could not be scheduled")
        }
    }

    private fun Throwable.isProcessGateUnavailable(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is ProcessGateUnavailable) return true
            current = current.cause
        }
        return false
    }

    private fun finishStartup() {
        val restart = synchronized(lock) {
            startupRunning = false
            accepting = engine != null
            if (engine == null && !nativeAdmitted && !cleanupInProgress) {
                attempted = false
                if (connection == null) state = State.UNAVAILABLE
            }
            startRequested && !closed && !cleanupInProgress && !attempted && connection != null
        }
        if (restart) start()
    }

    private fun readInputs(selected: Connection): Pair<DittoSharedKeyProvisioning, String> {
        checkValid(selected)
        val provisioning = DittoCommunityProvisioning.parse(
            communityIdentity().also { require(it.isNotBlank()) { "Ditto COMMUNITY identity is not configured" } },
            System.currentTimeMillis(),
        )
        checkValid(selected)
        val status = checkNotNull(selected.control.deviceStatus)
        checkValid(selected)
        val uid = checkNotNull(status.telemetry.getString(DeviceStatusContract.KEY_TAK_UID))
        require(uid.isNotBlank() && uid.length <= 512 && uid.none(Char::isISOControl))
        return provisioning to uid
    }

    private fun checkValid(selected: Connection) {
        check(trusted(selected.uid, selected.packageName) && synchronized(lock) { current(selected) }) {
            "Plugin-only connection unavailable"
        }
    }

    private fun checkConnection(selected: Connection) {
        check(trusted(selected.uid, selected.packageName) && synchronized(lock) { currentConnection(selected) }) {
            "Plugin-only connection unavailable"
        }
    }

    private fun currentConnection(selected: Connection): Boolean =
        !closed && accepting && connection === selected && selected.controlBinder.isBinderAlive &&
            selected.transportBinder.isBinderAlive && selected.pointHostBinder.isBinderAlive

    private fun current(selected: Connection): Boolean =
        enabled() && currentConnection(selected)

    /**
     * Mesh grants changed: let the running engine re-read them. Serialized behind any in-flight
     * startup or cleanup on [executor]; runs only for a current STARTED engine, and a failed
     * refresh invalidates that generation (fail closed) rather than reporting it running.
     */
    fun refreshPermissions() {
        val eligible = synchronized(lock) { !closed && connection != null && (startupRunning || engine != null) }
        if (!eligible) return
        try {
            executor.execute {
                val target = synchronized(lock) {
                    val selected = connection
                    val active = engine
                    val generation = activeGeneration
                    if (selected == null || active == null || generation == null ||
                        state != State.STARTED || !current(selected)
                    ) null else Triple(selected, active, generation)
                } ?: return@execute
                try {
                    target.second.refreshPermissions()
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    Log.w(TAG, "Plugin-only permission refresh failed")
                    invalidate(target.first.death, target.third)
                }
            }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "Plugin-only permission refresh could not be scheduled")
        }
    }

    fun invalidate() = invalidate(null)

    private fun invalidate(recipient: IBinder.DeathRecipient?, expectedGeneration: Generation? = null) {
        val cleanup = synchronized(lock) {
            val previous = connection
            if (recipient != null && previous?.death !== recipient) return
            if (expectedGeneration != null && activeGeneration !== expectedGeneration) return
            val generation = activeGeneration
            generation?.retirement?.closeAdmission()
            connection = null
            accepting = false
            startRequested = false
            activeGeneration = null
            if (nativeAdmitted) state = State.UNCERTAIN else state = State.UNAVAILABLE
            if (previous != null) {
                unlink(previous.controlBinder, previous.death)
                unlink(previous.transportBinder, previous.death)
                unlink(previous.pointHostBinder, previous.death)
            }
            val result = Triple(engine, transport, pointSession)
            engine = null
            transport = null
            pointSession = null
            if (result.first != null) cleanupInProgress = true
            else if (!startupRunning && !nativeAdmitted && !cleanupInProgress) attempted = false
            Cleanup(
                result.first, result.second, result.third,
                remoteTransportActive = previous?.transportBinder?.isBinderAlive == true,
                generation = generation,
            )
        }
        val revoked = cleanup.points?.revoke() ?: true
        cleanup.transport?.close()
        if (cleanup.engine != null) {
            try {
                executor.execute {
                    closeEngine(
                        cleanup.engine,
                        cleanup.transport,
                        checkNotNull(cleanup.generation),
                        revoked,
                        cleanup.remoteTransportActive,
                    )
                }
            } catch (_: RejectedExecutionException) {
                synchronized(lock) { cleanupInProgress = false; state = State.UNCERTAIN }
                cleanup.engine.fenceUncertain()
                cleanup.generation?.let { processGate.release(it, provenStopped = false) }
                Log.w(TAG, "Plugin-only cleanup could not be scheduled")
            }
        }
    }

    private fun closeEngine(
        stopped: PluginOnlyEngine,
        pli: PluginOnlyPliTransport?,
        generation: Generation,
        pointRevoked: Boolean = true,
        remoteTransportActive: Boolean = false,
    ) {
        var proven = false
        generation.retirement.closeAdmission()
        try {
            val drained = if (remoteTransportActive) {
                pli?.awaitSessionClosed(readTimeoutMillis) ?: true
            } else {
                pli?.awaitLocalDrain(readTimeoutMillis) ?: true
            }
            val callsDrained = generation.retirement.awaitOutboundDrain(readTimeoutMillis)
            if (callsDrained) {
                stopped.close()
                proven = pointRevoked && drained && stopped.shutdownProven()
            } else {
                generation.retirement.markUncertain()
            }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Plugin-only local shutdown failed")
        }
        if (!proven) stopped.fenceUncertain()
        val restart = synchronized(lock) {
            cleanupInProgress = false
            if (proven) {
                nativeAdmitted = false
                attempted = false
                if (!startupRunning) state = State.UNAVAILABLE
            } else {
                attempted = true
                state = State.UNCERTAIN
            }
            startRequested && proven && !startupRunning && !closed && connection != null
        }
        processGate.release(generation, proven)
        if (restart) start()
    }

    fun stop() {
        val cleanup = synchronized(lock) {
            accepting = false
            startRequested = false
            val generation = activeGeneration
            generation?.retirement?.closeAdmission()
            activeGeneration = null
            if (nativeAdmitted) state = State.UNCERTAIN else state = State.UNAVAILABLE
            val result = Triple(engine, transport, pointSession)
            val remoteTransportActive = connection?.transportBinder?.isBinderAlive == true
            engine = null
            transport = null
            pointSession = null
            if (result.first != null) cleanupInProgress = true
            else if (!startupRunning && !nativeAdmitted && !cleanupInProgress) attempted = false
            Cleanup(result.first, result.second, result.third, remoteTransportActive, generation)
        }
        val revoked = cleanup.points?.revoke() ?: true
        cleanup.transport?.close()
        if (cleanup.engine != null) {
            try {
                executor.execute {
                    closeEngine(
                        cleanup.engine, cleanup.transport, checkNotNull(cleanup.generation),
                        revoked, cleanup.remoteTransportActive,
                    )
                }
            } catch (_: RejectedExecutionException) {
                synchronized(lock) { cleanupInProgress = false; state = State.UNCERTAIN }
                cleanup.engine.fenceUncertain()
                cleanup.generation?.let { processGate.release(it, provenStopped = false) }
                Log.w(TAG, "Plugin-only local shutdown could not be scheduled")
            }
        }
    }

    fun close() {
        synchronized(lock) { closed = true }
        invalidate()
        executor.shutdown()
    }

    private fun unlink(binder: IBinder, death: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w(TAG, "Plugin-only death recipient already removed")
        }
    }

    companion object {
        const val PLUGIN_ONLY_VERSION = "com.weartak.plugin.ditto.pluginOnly.version"
        private const val VERSION = 1
        private const val TAG = "DittoPluginOnly"

        fun production(context: Context): PluginOnlyStartup {
            val trust = CommunityHostTrust(context.packageManager)
            val settings by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
                PdlMigrationStore.forApp(context).also {
                    it.initializeStandalone(BuildConfig.DITTO_COMMUNITY_IDENTITY)
                }
            }
            val identitySelection = PluginOnlyIdentitySelection(
                BuildConfig.DITTO_COMMUNITY_IDENTITY,
                {
                    PdlMigrationStore.hasAppState(
                        context,
                        verifyMissingState = BuildConfig.DITTO_COMMUNITY_IDENTITY.isNotBlank(),
                    )
                },
                { settings.selectedIdentitySnapshot() },
                { settings.isCurrentIdentityRevision(it) },
            )
            return PluginOnlyStartup(
                identitySelection::isConfigured,
                trust::matches, null, { provisioning, uid, admit, failed ->
                val calls = BoundedSdkCalls(5_000)
                var engine: DittoPluginEngine? = null
                var monitor: DittoNetworkMonitor? = null
                val nativeEntered = AtomicBoolean(false)
                try {
                    calls.invoke {
                        admit {
                            nativeEntered.set(true)
                            engine = DittoPluginEngine.forSdk(context, provisioning, PrivateGroups.forApp(context))
                        }
                    }
                    val active = checkNotNull(engine)
                    calls.invoke { admit { active.initializeTransport(uid) } }
                    val aware = context.packageManager.hasSystemFeature(
                        android.content.pm.PackageManager.FEATURE_WIFI_AWARE,
                    )
                    val ble = DittoBleSession.forEngine(context, active) { enabled ->
                        calls.invoke { admit { active.setBluetoothLe(enabled) } }
                    }
                    val network = DittoNetworkMonitor(context, ble = ble) { wifi, internet ->
                        try {
                            calls.invoke { admit { active.updateNetwork(aware, wifi, internet) } }
                        } catch (error: Exception) {
                            failed()
                            throw error
                        }
                    }
                    monitor = network
                    network.start()
                    calls.invoke { admit { active.runtime.startSync() } }
                    network.requireHealthy()
                    val pointRetry = active.pointChanges()?.let { changes ->
                        DittoPointRetrySession(
                            changes,
                            hasRetryable = {
                                var pending = false
                                calls.invoke { admit { pending = active.hasRetryablePoints() } }
                                pending
                            },
                            retry = { calls.invoke { admit { active.retryPendingPoints() } } },
                            failed = failed,
                        )
                    }
                    object : PluginOnlyEngine {
                        private var proven = false

                        override fun publish(xml: String, valid: () -> Boolean) {
                            calls.invoke { admit { active.publish(xml, valid) } }
                        }

                        override fun publish(
                            xml: String,
                            senderUid: String?,
                            senderCallsign: String?,
                            valid: () -> Boolean,
                        ) {
                            calls.invoke { admit { active.publishHostCot(xml, senderUid, senderCallsign, valid) } }
                        }

                        override fun startRoutes(
                            pointHost: IPointHostV1,
                            transport: PluginOnlyPliTransport,
                            sessionId: String,
                            ownerUid: String,
                            valid: () -> Boolean,
                            failed: () -> Unit,
                        ) {
                            active.startHostEgress(pointHost, transport, sessionId, ownerUid, valid, failed)
                        }

                        override fun close() {
                            try {
                                pointRetry?.close()
                                network.close()
                                check(active.closeHostEgress()) {
                                    "Ditto host egress did not drain"
                                }
                                check(pointRetry?.awaitClosed() != false && network.awaitClosed()) {
                                    "Ditto workers did not drain"
                                }
                                try {
                                    calls.invoke { active.runtime.stopSync() }
                                } finally {
                                    calls.invoke { active.runtime.close() }
                                }
                            } finally {
                                calls.shutdown()
                            }
                            proven = calls.awaitClosed()
                        }

                        override fun shutdownProven() = proven

                        override fun fenceUncertain() = PointAccessGate.process.poison()

                        override fun refreshPermissions() {
                            calls.invoke { admit { active.runtime.refreshPermissions() } }
                        }
                    }
                } catch (error: Exception) {
                    if (nativeEntered.get() || calls.isUncertain()) PointAccessGate.process.poison()
                    try {
                        monitor?.close()
                        engine?.let { active -> calls.invoke { active.runtime.close() } }
                    } catch (closeError: Exception) {
                        error.addSuppressed(closeError)
                    }

                    calls.shutdown()
                    throw error
                }

            },
                communityIdentity = {
                    checkNotNull(identitySelection.selectedIdentity()) { "Selected PDL unavailable" }
                },
                prepareStart = identitySelection::refresh,
                selectedRevision = identitySelection::currentRevision,
                isCurrentRevision = { settings.isCurrentIdentityRevision(it) },
            )
        }
    }
}
