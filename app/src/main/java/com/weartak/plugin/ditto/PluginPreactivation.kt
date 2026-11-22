// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.activation.v1.TransportReadinessContractV1
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.brokerretirement.v1.BrokerRetirementContractV1
import com.weartak.plugin.sdk.brokerretirement.v1.IBrokerRetirementV1
import com.weartak.plugin.sdk.cutover.v1.CutoverCompletionContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.EnablePolicyContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyHostV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyListenerV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.PdlSnapshotContractV1
import com.weartak.plugin.sdk.pointcutover.v1.PointCutoverContractV1
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

internal class PreactivationProcessGate {
    private val occupied = AtomicBoolean(false)
    fun acquire() = occupied.compareAndSet(false, true)
}

internal class PluginPreactivation(
    private val enabled: () -> Boolean,
    private val trusted: (Int, String) -> Boolean,
    private val recovery: RecoveryFence,
    private val processGate: PreactivationProcessGate,
    private val migrate: (Session) -> Unit,
    private val timeoutMillis: Long = 5_000,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "ditto-preactivation").apply { isDaemon = true }
    },
    private val identitySummary: IdentitySummary? = null,
) {
    internal enum class State { UNAVAILABLE, PENDING, UNCERTAIN }

    internal class Session(
        val id: String,
        val pdl: IBinder,
        val points: IBinder,
        val completion: IBinder,
        val valid: () -> Boolean,
        val guard: ((() -> Unit) -> Unit),
        val revoke: () -> Unit,
        val retirement: LocalRetirementBarrier,
        private val recovery: RecoveryFence,
        private val installRuntime: (CutoverRuntimeSession) -> Unit,
        private val pointHost: IBinder?,
        private val hostDomain: String,
        private val authorized: () -> Boolean,
        private val isInstalledRuntime: (CutoverRuntimeSession) -> Boolean,
        private val timeoutMillis: Long,
    ) {
        fun startRuntime(
            cutover: CutoverBinderCoordinator,
            hydrate: ((GuardedRuntimeHandle) -> Boolean)? = null,
            create: (DittoSharedKeyProvisioning) -> GuardedRuntimeHandle,
        ): CutoverRuntimeSession {
            val runtime = CutoverRuntimeSession(cutover, recovery, hydrate = hydrate, create = create)
            installRuntime(runtime)
            check(runtime.startIn(this)) { "Runtime unavailable" }
            return runtime
        }

        fun startSdkRuntime(
            context: Context,
            cutover: CutoverBinderCoordinator,
            deviceUid: String,
            hostRetirementAdmission: ((() -> Unit) -> Unit)? = null,
            freshNativeStore: () -> Boolean = { false },
            verifyHydratedStore: () -> Boolean = { false },
        ): CutoverRuntimeSession {
            val runtime = cutover.wearRuntime(
                context, deviceUid, recovery, hostRetirementAdmission, freshNativeStore, verifyHydratedStore,
            )
            installRuntime(runtime)
            check(runtime.startIn(this)) { "Runtime unavailable" }
            return runtime
        }

        fun registerPoints(
            cutover: CutoverBinderCoordinator,
            runtime: CutoverRuntimeSession,
            inbox: PointOperationInbox,
            ledger: DittoPointLedger,
            writer: DittoPointWriter,
            owner: String,
            peer: String,
            syncLedger: () -> Unit,
            describe: (android.os.ParcelFileDescriptor) -> PointDescriptorInfo = ::describePointDescriptor,
        ): PointIpcEndpoint {
            check(cutover.matches(this) && isInstalledRuntime(runtime) && runtime.dataReady()) {
                "Point binding unavailable"
            }
            require(inbox.access === ledger.access && inbox.access === writer.access) { "Point stores require one access gate" }
            var cutoverId: String? = null
            cutover.withCompletedBinding { cutoverId = it }
            val host = checkNotNull(IPointHostV1.Stub.asInterface(checkNotNull(pointHost))) {
                "Point host unavailable"
            }
            val endpoint = PointIpcEndpoint(this, checkNotNull(cutoverId), cutover.pointIngress(inbox, ledger), writer, hostDomain,
                owner, peer, { isInstalledRuntime(runtime) && runtime.dataReady() }, authorized, syncLedger, describe)
            val calls = BoundedSdkCalls(timeoutMillis, retirement)
            try {
                val code = calls.invoke {
                    check(valid() && isInstalledRuntime(runtime) && runtime.dataReady()) { "Point binding unavailable" }
                    host.register(id, endpoint)
                }
                check(code == PointContractV1.REGISTERED && valid() &&
                    isInstalledRuntime(runtime) && runtime.dataReady()) { "Point registration unavailable" }
                return endpoint
            } finally {
                calls.shutdown()
            }
        }
    }

    private class Binding(
        val uid: Int,
        val packageName: String,
        val transport: IBinder,
        val policy: IBinder,
        val pdl: IBinder,
        val points: IBinder,
        val completion: IBinder,
        val retirementControl: IBinder,
        val pointHost: IBinder?,
        val controls: List<IBinder>,
    ) {
        val revoked = AtomicBoolean(false)
        val cleanupStarted = AtomicBoolean(false)
        val retirement = LocalRetirementBarrier()
        @Volatile var sessionId: String? = null
        var summarySession: IdentitySummary.Session? = null
        var localOperations = 0
        var transportCallback: IPluginTransportCallbackV1? = null
        var policyListener: IEnablePolicyListenerV1? = null
        var runtime: CutoverRuntimeSession? = null
        lateinit var death: IBinder.DeathRecipient
    }

    private val lock = Any()
    private val sessionLock = Any()
    @Volatile private var binding: Binding? = null
    private var closed = false
    private var attempted = false
    private var state = State.UNAVAILABLE

    fun state(): State = synchronized(lock) { state }
    fun localRetirement(): LocalRetirementBarrier.Snapshot? = synchronized(lock) {
        binding?.retirement?.snapshot()
    }
    fun requested(): Boolean = enabled()
    /** Local runtime observation, not proof that migrated data is present in native storage. */
    fun runtimeReady(): Boolean {
        val runtime = synchronized(sessionLock) { binding?.runtime } ?: return false
        return runtime.ready()
    }

    fun initialize(uid: Int, packageName: String, extras: Bundle, control: IWearTakPluginControl?) {
        if (!enabled()) return
        if (!trusted(uid, packageName) || control == null) return missingControls()
        fun endpoint(version: String, expected: Int, key: String): IBinder? =
            if (extras.getInt(version, 0) == expected) extras.getBinder(key) else null
        val transport = endpoint(TransportContract.EXTRA_VERSION, TransportContract.VERSION, TransportContract.EXTRA_CONTROL) ?: return missingControls()
        val policy = endpoint(EnablePolicyContractV1.EXTRA_VERSION, EnablePolicyContractV1.VERSION, EnablePolicyContractV1.EXTRA_CONTROL) ?: return missingControls()
        val pdl = endpoint(PdlSnapshotContractV1.EXTRA_VERSION, PdlSnapshotContractV1.VERSION, PdlSnapshotContractV1.EXTRA_CONTROL) ?: return missingControls()
        val points = endpoint(PointCutoverContractV1.EXTRA_VERSION, PointCutoverContractV1.VERSION, PointCutoverContractV1.EXTRA_CONTROL) ?: return missingControls()
        val completion = endpoint(CutoverCompletionContractV1.EXTRA_VERSION, CutoverCompletionContractV1.VERSION, CutoverCompletionContractV1.EXTRA_CONTROL) ?: return missingControls()
        val retirement = endpoint(BrokerRetirementContractV1.EXTRA_VERSION, BrokerRetirementContractV1.VERSION, BrokerRetirementContractV1.EXTRA_CONTROL) ?: return missingControls()
        val readiness = endpoint(TransportReadinessContractV1.EXTRA_VERSION, TransportReadinessContractV1.VERSION, TransportReadinessContractV1.EXTRA_CONTROL) ?: return missingControls()
        val pointHost = endpoint(PointContractV1.EXTRA_VERSION, PointContractV1.VERSION, PointContractV1.EXTRA_CONTROL)
        val selected = Binding(uid, packageName, transport, policy, pdl, points, completion, retirement, pointHost,
            (listOf(control.asBinder(), transport, policy, pdl, points, completion, retirement, readiness) +
                listOfNotNull(pointHost)).distinct())
        selected.death = IBinder.DeathRecipient { invalidate(selected) }
        val linked = mutableListOf<IBinder>()
        try {
            for (binder in selected.controls) {
                binder.linkToDeath(selected.death, 0)
                linked += binder
                check(binder.isBinderAlive) { "Preactivation control unavailable" }
            }
            synchronized(lock) {
                check(!closed && !attempted && binding == null && !selected.revoked.get() &&
                    selected.controls.all { it.isBinderAlive }) {
                    "Preactivation binding unavailable"
                }
                binding = selected
            }
        } catch (error: Exception) {
            linked.forEach { unlink(it, selected.death) }
            Log.w(TAG, "Preactivation controls unavailable")
        }
    }

    fun start() {
        val selected = synchronized(lock) {
            if (!enabled() || closed || attempted) return
            val current = binding ?: return
            attempted = true
            state = State.PENDING
            current
        }
        if (!processGate.acquire()) {
            revokeAdmission(selected)
            synchronized(lock) { state = State.UNCERTAIN }
            cleanup(selected)
            return
        }
        val worker = selected.retirement.enter(LocalRetirementBarrier.Kind.WORKER)
        if (worker == null) {
            revokeAdmission(selected)
            synchronized(lock) { state = State.UNCERTAIN }
            cleanup(selected)
            return
        }
        try {
            executor.execute {
                try {
                    run(selected)
                } finally {
                    worker.close()
                    if (selected.revoked.get()) cleanup(selected)
                }
            }
        } catch (_: RejectedExecutionException) {
            worker.close()
            revokeAdmission(selected)
            synchronized(lock) { state = State.UNCERTAIN }
            cleanup(selected)
            Log.w(TAG, "Preactivation scheduling failed")
        }
    }

    private fun run(selected: Binding) {
        val calls = BoundedSdkCalls(timeoutMillis, selected.retirement)
        try {
            check(valid(selected)) { "Preactivation binding unavailable" }
            synchronized(recovery) {
                check(recovery.canBegin() && recovery.markDirty()) { "Recovery fence unavailable" }
            }
            val transport = checkNotNull(IPluginTransportHostV1.Stub.asInterface(selected.transport))
            val callback = object : IPluginTransportCallbackV1.Stub() {
                override fun sendMessage(request: TransportSendRequestParcel?) = callback(selected,
                    TransportResultParcel(TransportResultCode.UNAVAILABLE)) {
                    TransportResultParcel(
                        if (authorized(selected)) TransportResultCode.UNAVAILABLE else TransportResultCode.UNAUTHORIZED,
                        null, null,
                    )
                }
                override fun cancelMessage(sessionId: String?, messageId: String?) = callback(selected,
                    TransportResultParcel(TransportResultCode.UNAVAILABLE)) {
                    TransportResultParcel(
                        if (authorized(selected)) TransportResultCode.UNAVAILABLE else TransportResultCode.UNAUTHORIZED,
                        null, null,
                    )
                }
                override fun onSessionClosed(sessionId: String?, reason: Int) {
                    callback(selected, Unit) {
                        if (authorized(selected) && (selected.sessionId == null || selected.sessionId == sessionId)) {
                            invalidate(selected)
                        }
                    }
                }
            }
            selected.transportCallback = callback
            val capabilities = TransportCapabilitiesParcel(
                outboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
                channelIds = listOf(PluginOnlyPliTransport.CHANNEL),
                maxPendingMessages = 1,
                runtimeAvailable = false,
            )
            val registration = calls.invoke {
                check(valid(selected))
                transport.registerTransport(capabilities, callback)
            }
            val id = registration.sessionId
            check(registration.code == TransportResultCode.ACCEPTED && id != null && TransportValidator.id(id)) {
                "Preactivation registration unavailable"
            }
            selected.sessionId = id
            synchronized(sessionLock) {
                check(locallyValid(selected)) { "Preactivation binding unavailable" }
                selected.summarySession = identitySummary?.beginSession(id)
            }
            check(valid(selected))
            val policy = checkNotNull(IEnablePolicyHostV1.Stub.asInterface(selected.policy))
            val listener = object : IEnablePolicyListenerV1.Stub() {
                override fun onPolicyChanged(sessionId: String?, revision: Long) {
                    callback(selected, Unit) {
                        if (authorized(selected) && sessionId == id && revision > 0) invalidate(selected)
                    }
                }
            }
            selected.policyListener = listener
            val registered = calls.invoke {
                check(valid(selected))
                policy.register(id, listener)
            }
            check(registered == EnablePolicyContractV1.OK && valid(selected)) { "Policy registration unavailable" }
            val policyState = calls.invoke {
                check(valid(selected))
                policy.read(id)
            }
            check(valid(selected) && EnablePolicyContractV1.isValidReadResult(policyState) &&
                policyState.getInt(EnablePolicyContractV1.KEY_CODE) == EnablePolicyContractV1.OK) {
                "Policy state unavailable"
            }
            val session = Session(id, selected.pdl, selected.points, selected.completion,
                { valid(selected) },
                { operation ->
                    check(valid(selected))
                    val token = synchronized(sessionLock) {
                        check(locallyValid(selected))
                        val admitted = checkNotNull(selected.retirement.enter(LocalRetirementBarrier.Kind.WORKER)) {
                            "Preactivation admission closed"
                        }
                        selected.localOperations++
                        admitted
                    }
                    try {
                        operation()
                    } finally {
                        synchronized(sessionLock) { selected.localOperations-- }
                        token.close()
                    }
                    check(valid(selected))
                },
                { invalidate(selected) },
                selected.retirement,
                recovery,
                { runtime ->
                    synchronized(sessionLock) {
                        check(locallyValid(selected) && selected.runtime == null) { "Runtime binding unavailable" }
                        selected.runtime = runtime
                    }
                },
                selected.pointHost,
                selected.packageName,
                { authorized(selected) },
                { runtime -> synchronized(sessionLock) {
                    locallyValid(selected) && selected.runtime === runtime
                } },
                timeoutMillis,
            )
            migrate(session)
            check(valid(selected)) { "Preactivation session unavailable" }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            revokeAdmission(selected)
            synchronized(lock) { state = State.UNCERTAIN }
            Log.w(TAG, "Preactivation failed; recovery remains fenced")
        } finally {
            calls.shutdown()
        }
    }

    private fun authorized(selected: Binding) =
        Binder.getCallingUid() == selected.uid && trusted(selected.uid, selected.packageName)

    private fun <T> callback(selected: Binding, rejected: T, action: () -> T): T {
        val token = selected.retirement.enter(LocalRetirementBarrier.Kind.CALLBACK) ?: return rejected
        return try { action() } finally { token.close() }
    }

    private fun locallyValid(selected: Binding): Boolean =
        !selected.revoked.get() && selected.controls.all { it.isBinderAlive } &&
            synchronized(lock) { !closed && binding === selected }

    private fun valid(selected: Binding): Boolean =
        enabled() && trusted(selected.uid, selected.packageName) && locallyValid(selected)

    fun invalidate() {
        val selected = synchronized(lock) { binding } ?: return
        invalidate(selected)
    }

    private fun invalidate(selected: Binding) {
        if (!revokeAdmission(selected)) return
        synchronized(lock) { if (binding === selected) state = State.UNCERTAIN }
        try {
            executor.execute { cleanup(selected) }
        } catch (_: RejectedExecutionException) {
            selected.controls.forEach { unlink(it, selected.death) }
            selected.retirement.markUncertain()
            selected.retirement.seal()
            Log.w(TAG, "Preactivation cleanup could not be scheduled")
        }
    }

    private fun revokeAdmission(selected: Binding): Boolean {
        synchronized(sessionLock) {
            if (!selected.revoked.compareAndSet(false, true)) return false
            selected.retirement.closeAdmission()
            selected.summarySession?.let { identitySummary?.revoke(it) }
            selected.summarySession = null
        }
        return true
    }

    private fun cleanup(selected: Binding) {
        if (!selected.cleanupStarted.compareAndSet(false, true)) return
        selected.retirement.closeAdmission()
        try {
            if (!selected.retirement.awaitOutboundDrain(timeoutMillis)) {
                selected.retirement.markUncertain()
                Log.w(TAG, "Preactivation outbound work not drained")
                return
            }
            val runtime = synchronized(sessionLock) { selected.runtime.also { selected.runtime = null } }
            if (runtime != null) {
                runtime.stop()
                val shutdown = runtime.localShutdown()
                if (shutdown == null || !shutdown.workersStopped || !shutdown.nativeClosed) {
                    selected.retirement.markUncertain()
                }
            }
            val id = selected.sessionId
            if (id == null || selected.controls.any { !it.isBinderAlive } ||
                !trusted(selected.uid, selected.packageName)
            ) {
                selected.retirement.markUncertain()
                Log.w(TAG, "Preactivation binding unavailable during retirement")
                return
            }
            val calls = BoundedSdkCalls(timeoutMillis, selected.retirement, LocalRetirementBarrier.Kind.TEARDOWN)
            val retired = try {
                calls.invoke {
                    IBrokerRetirementV1.Stub.asInterface(selected.retirementControl).retire(id) ==
                        BrokerRetirementContractV1.RETIRED
                }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                false
            } finally {
                calls.shutdown()
            }
            val drained = synchronized(sessionLock) { selected.localOperations == 0 }
            if (!retired || !calls.awaitClosed() || !drained || selected.controls.any { !it.isBinderAlive } ||
                !trusted(selected.uid, selected.packageName) ||
                !selected.retirement.awaitCallbackDrain(timeoutMillis)
            ) {
                selected.retirement.markUncertain()
                Log.w(TAG, "Preactivation local drain unconfirmed")
            }
        } finally {
            selected.controls.forEach { unlink(it, selected.death) }
            selected.retirement.seal()
            Log.w(TAG, "Preactivation recovery remains fenced")
        }
    }

    fun close() {
        invalidate()
        synchronized(lock) { closed = true }
        executor.shutdown()
    }

    private fun unlink(binder: IBinder, death: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w(TAG, "Preactivation death recipient already removed")
        }
    }

    private fun missingControls() {
        Log.w(TAG, "Preactivation controls unavailable")
    }

    companion object {
        private const val TAG = "DittoPreactivation"
        private val processGate = PreactivationProcessGate()

        fun production(context: Context, recovery: RecoveryFence, identitySummary: IdentitySummary): PluginPreactivation {
            val app = context.applicationContext
            return PluginPreactivation({ false }, CommunityHostTrust(app.packageManager)::matches, recovery, processGate,
                { session ->
                    val root = app.noBackupFilesDir
                    val snapshots = PointSnapshotStore(File(root, "ditto-point-snapshot-v1.bin"))
                    val importer = PointSnapshotImporter(
                        snapshots,
                        AtomicGroupBlobStore(File(root, "ditto-point-import-v1.bin"), ::syncDirectory),
                        app.getSharedPreferences("ditto-point-ledger-v1", Context.MODE_PRIVATE),
                        app.getSharedPreferences("ditto-point-watermarks-v1", Context.MODE_PRIVATE),
                        { syncDirectory(File(app.applicationInfo.dataDir, "shared_prefs")) },
                        session.valid,
                        session.guard,
                    )
                    CutoverBinderCoordinator(
                        session.id, session.completion, session.pdl, session.points, snapshots,
                        PdlMigrationStore.forApp(app), importer, CutoverReceiptStore.forApp(app),
                        session.valid, session.guard, session.revoke,
                        retirement = session.retirement,
                    ).use {
                        it.reconcile(UUID.randomUUID().toString(), UUID.randomUUID().toString())
                    }
                }, identitySummary = identitySummary)
        }
    }
}
