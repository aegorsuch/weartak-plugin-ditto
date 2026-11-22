// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.IBinder
import android.util.Log
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.DittoCotDocument
import com.weartak.plugin.ditto.document.PointHostIngress
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.activation.v1.ITransportReadinessV1
import com.weartak.plugin.sdk.cutover.v1.CutoverCompletionContractV1
import com.weartak.plugin.sdk.cutover.v1.ICutoverCompletionV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyHostV1
import com.weartak.plugin.sdk.transport.TransportValidator
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Inactive until wired to an authenticated session. All adapters must share its guard; callers must drain
 * old binding operations before creating a replacement. Success does not promote the runtime.
 */
internal class CutoverBinderCoordinator(
    private val sessionId: String,
    private val binder: IBinder,
    private val pdlBinder: IBinder,
    private val pointBinder: IBinder,
    snapshots: PointSnapshotStore,
    private val pdlStore: PdlMigrationStore,
    private val pointImporter: PointSnapshotImporter,
    private val receipt: CutoverReceiptStore,
    private val validSession: () -> Boolean,
    private val withCurrentSession: (() -> Unit) -> Unit,
    private val onHostDeath: () -> Unit,
    private val timeoutMillis: Long = 5_000,
    describe: (android.os.ParcelFileDescriptor) -> PointDescriptorInfo = ::describePointDescriptor,
    private val retirement: LocalRetirementBarrier? = null,
) : AutoCloseable {
    private val alive = AtomicBoolean(true)
    private val host = checkNotNull(ICutoverCompletionV1.Stub.asInterface(binder))
    private val death = IBinder.DeathRecipient {
        alive.set(false)
        onHostDeath()
    }
    @Volatile private var uncertain = false
    @Volatile private var committedId: String? = null
    private val activationAttempted = AtomicBoolean(false)
    private val pdl: PdlSettingsBinderMigration
    private val points: PointCutoverBinderMigration

    init {
        require(TransportValidator.id(sessionId) && timeoutMillis > 0) { "Invalid cutover session" }
        binder.linkToDeath(death, 0)
        try {
            check(valid()) { "Cutover host unavailable" }
            val revoke = {
                alive.set(false)
                onHostDeath()
            }
            val pdlMigration = PdlSettingsBinderMigration(
                sessionId, pdlBinder, pdlStore, ::valid, withCurrentSession, revoke, timeoutMillis, retirement,
            )
            try {
                points = PointCutoverBinderMigration(
                    sessionId, pointBinder, snapshots, pointImporter, ::valid,
                    withCurrentSession, revoke, timeoutMillis, describe, retirement,
                )
                pdl = pdlMigration
            } catch (error: Exception) {
                pdlMigration.close()
                throw error
            }
        } catch (error: Exception) {
            unlink()
            throw error
        }
    }

    @Synchronized
    fun reconcile(pdlTransferId: String, pointTransferId: String): String {
        check(valid() && !uncertain && committedId == null) { "Cutover session unavailable" }
        val calls = BoundedSdkCalls(timeoutMillis, retirement)
        var started = false
        try {
            val result = calls.invoke {
                check(valid()) { "Cutover session unavailable" }
                checkNotNull(host.readCutover(sessionId))
            }
            check(valid() && CutoverCompletionContractV1.isValidReadResult(result)) { "Invalid cutover response" }
            check(result.getInt(CutoverCompletionContractV1.KEY_CODE) == CutoverCompletionContractV1.OK) {
                "Cutover state unavailable"
            }
            val id = checkNotNull(result.getString(CutoverCompletionContractV1.KEY_CUTOVER_ID))
            val phase = result.getInt(CutoverCompletionContractV1.KEY_PHASE)
            started = true
            when (phase) {
                CutoverCompletionContractV1.PREPARED -> {
                    val existing = receipt.read()
                    check(existing == null || existing == id) { "Cutover receipt mismatch" }
                    pdl.migrate(pdlTransferId)
                    points.migrate(pointTransferId)
                    guard {
                        verifyImports()
                        receipt.recordAfterImports(id)
                    }
                }
                CutoverCompletionContractV1.COMPLETED -> guard {
                    check(receipt.read() == id) { "Cutover recovery required" }
                    verifyImports()
                }
                else -> error("Invalid cutover phase")
            }
            val code = calls.invoke {
                check(valid()) { "Cutover session unavailable" }
                host.commitCutover(sessionId, id)
            }
            check(code == CutoverCompletionContractV1.OK) { "Cutover commit unavailable" }
            guard {
                check(receipt.read() == id) { "Cutover recovery required" }
                verifyImports()
            }
            committedId = id
            return id
        } catch (error: Exception) {
            if (started || calls.isUncertain()) uncertain = true
            throw error
        } finally {
            calls.shutdown()
        }
    }

    @Synchronized
    fun prepareRuntime(requireEnabled: Boolean = false): DittoSharedKeyProvisioning {
        check(!uncertain && valid()) { "Cutover session unavailable" }
        val id = checkNotNull(committedId) { "Cutover not committed" }
        return PdlRuntimeBootstrap(
            id, receipt::read, { pdlStore }, ::valid, withCurrentSession,
        ).prepare(requireEnabled)
    }

    /** Admit work only on the binding that completed and retained both original imports. */
    fun withCompletedBinding(operation: (String) -> Unit) {
        check(!uncertain) { "Cutover session unavailable" }
        val id = checkNotNull(committedId) { "Cutover not committed" }
        guard {
            check(!uncertain && committedId == id) { "Cutover session unavailable" }
            check(receipt.read() == id) { "Cutover recovery required" }
            verifyImports()
            operation(id)
            check(!uncertain && committedId == id) { "Cutover session unavailable" }
        }
    }

    fun ownedSettings(recovery: RecoveryFence, localCommunityIdentity: String): PdlOwnedSettings {
        val gate = PdlSettingsRecoveryGate(recovery) { operation ->
            withCompletedBinding { operation() }
        }
        return PdlOwnedSettings({ pdlStore }, gate::access, { localCommunityIdentity })
    }

    fun retainCompletedWork(): AutoCloseable {
        var token: AutoCloseable? = null
        try {
            withCompletedBinding {
                token = checkNotNull(checkNotNull(retirement) { "Retirement accounting unavailable" }
                    .enter(LocalRetirementBarrier.Kind.WORKER)) { "Cutover admission closed" }
            }
            return checkNotNull(token)
        } catch (error: Exception) {
            token?.close()
            throw error
        }
    }

    fun matches(session: PluginPreactivation.Session): Boolean =
        session.id == sessionId && session.pdl === pdlBinder && session.points === pointBinder &&
            session.completion === binder && session.retirement === retirement && session.valid() && valid()

    /** Caller must still authenticate the operation and guard its whole execution on this binding. */
    fun pointIngress(inbox: PointOperationInbox, ledger: DittoPointLedger): PointHostIngress =
        PointHostIngress(inbox, ledger, historicalBaseline = { cutoverId, uid, owner ->
            var baseline: DittoCotDocument? = null
            withCompletedBinding { completedId ->
                check(completedId == cutoverId) { "Point cutover mismatch" }
                baseline = pointImporter.historicalBaseline(uid, owner)
            }
            baseline
        })

    /** Caller must supply live host-retirement admission and proof of this fresh native store. */
    fun hydrateFirstPoints(
        writer: DittoPointWriter,
        hostRetirementAdmission: ((() -> Unit) -> Unit),
        freshNativeStore: () -> Boolean,
        verifyHydratedStore: () -> Boolean,
    ): Boolean {
        var entered = false
        var result: Boolean? = null
        var failure: Exception? = null
        val caller = Thread.currentThread()
        val active = AtomicBoolean(true)
        try {
            hostRetirementAdmission {
                check(active.get() && Thread.currentThread() === caller && !entered) {
                    "Host retirement admission unavailable"
                }
                entered = true
                try {
                    result = hydrateFirstPointsAdmitted(writer, freshNativeStore, verifyHydratedStore)
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        } finally {
            active.set(false)
        }
        failure?.let { throw it }
        check(entered) { "Host retirement admission unavailable" }
        return checkNotNull(result)
    }

    private fun hydrateFirstPointsAdmitted(
        writer: DittoPointWriter,
        freshNativeStore: () -> Boolean,
        verifyHydratedStore: () -> Boolean,
    ): Boolean {
        val token = retainCompletedWork()
        var hydrated = false
        try {
            withCompletedBinding { id ->
                when (receipt.pointHydrationPhase(id)) {
                    CutoverReceiptStore.PointHydrationPhase.COMPLETE -> {
                        if (!verifyHydratedStore()) {
                            writer.access.fenceIncompleteHydration()
                            error("Hydrated native point continuity unproven")
                        }
                        hydrated = true
                    }
                    CutoverReceiptStore.PointHydrationPhase.STARTED -> {
                        writer.access.fenceIncompleteHydration()
                        error("Incomplete point hydration requires recovery")
                    }
                    null -> {
                        check(freshNativeStore()) { "Fresh native point store unproven" }
                        val original = pointImporter.originalLocalSnapshot()
                        val ledger = pointImporter.ownedLedger()
                        check(ledger.access === writer.access) { "Point stores require one access gate" }
                        var hydrationStarted = false
                        ledger.hydrateOriginal(
                            original,
                            begin = {
                                withCompletedBinding { check(it == id && freshNativeStore()) }
                                hydrationStarted = true
                                receipt.beginPointHydration(id)
                            },
                            write = { document ->
                                withCompletedBinding { check(it == id); writer.write(document) }
                            },
                            complete = {
                                withCompletedBinding { check(it == id); receipt.completePointHydration(id) }
                            },
                        )
                        check(hydrationStarted) { "Point hydration was not started" }
                        hydrated = true
                    }
                }
            }
        } finally {
            token.close()
        }
        return hydrated
    }

    /** Caller must bind deviceUid to this authenticated host session; this does not start native code. */
    fun wearRuntime(
        context: Context,
        deviceUid: String,
        recovery: RecoveryFence,
        hostRetirementAdmission: ((() -> Unit) -> Unit)? = null,
        freshNativeStore: () -> Boolean = { false },
        verifyHydratedStore: () -> Boolean = { false },
    ): CutoverRuntimeSession {
        require(deviceUid.isNotBlank() && deviceUid.length <= 512 && deviceUid.none(Char::isISOControl)) {
            "Invalid host device UID"
        }
        return CutoverRuntimeSession(
            this, recovery,
            startupAdmission = hostRetirementAdmission,
            requireStartupAdmission = true,
            hydrate = { handle ->
                val admission = hostRetirementAdmission
                if (admission == null) false else {
                    (handle as? OfflinePointHydrationHandle
                        ?: throw IllegalStateException("Point hydration runtime unavailable")).hydrateOffline { writer ->
                        PointOperationInbox.forApp(context.applicationContext)
                        hydrateFirstPointsAdmitted(writer, freshNativeStore, verifyHydratedStore)
                    }
                }
            },
            create = SdkGuardedRuntimeFactory.forCutoverEngine(
                context.applicationContext, deviceUid, ::valid, withCurrentSession,
            ),
        )
    }

    @Synchronized
    fun applyPolicy(
        policy: IEnablePolicyHostV1,
        readiness: ITransportReadinessV1,
        apply: (Boolean) -> Boolean,
        proveReadiness: () -> Boolean,
    ) {
        check(!uncertain && valid() && committedId != null) { "Cutover session unavailable" }
        check(activationAttempted.compareAndSet(false, true)) { "Policy activation already attempted" }
        try {
            PolicyActivation(
                sessionId, policy, readiness, ::valid, withCurrentSession, apply, proveReadiness, onHostDeath,
                checkNotNull(retirement) { "Retirement accounting unavailable" }, timeoutMillis,
            ).applyAndPromote()
        } catch (error: Exception) {
            uncertain = true
            throw error
        }
    }

    private fun guard(operation: () -> Unit) {
        var completed = false
        withCurrentSession {
            check(!completed && valid()) { "Cutover session unavailable" }
            operation()
            check(valid()) { "Cutover session unavailable" }
            completed = true
        }
        check(completed) { "Cutover session unavailable" }
    }

    private fun verifyImports() {
        checkNotNull(pdlStore.importedSettings()) { "PDL settings receipt unavailable" }
        pdlStore.owned()
        pointImporter.verifyOriginalImport()
    }

    private fun valid() = alive.get() && binder.isBinderAlive && validSession()

    override fun close() {
        if (alive.getAndSet(false)) unlink()
        pdl.close()
        points.close()
    }

    private fun unlink() {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w("DittoCutover", "Cutover death recipient already removed")
        }
    }
}
