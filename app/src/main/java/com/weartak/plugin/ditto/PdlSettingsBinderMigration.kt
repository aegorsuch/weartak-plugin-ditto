// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.IBinder
import android.util.Log
import com.weartak.plugin.sdk.pdlsnapshot.v1.IPdlSnapshotV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.PdlSnapshotContractV1
import com.weartak.plugin.sdk.transport.TransportValidator
import java.util.concurrent.atomic.AtomicBoolean

/** Inactive until the session guard is bound to authenticated host identity and lifecycle. */
internal class PdlSettingsBinderMigration(
    sessionId: String,
    private val binder: IBinder,
    store: PdlMigrationStore,
    validSession: () -> Boolean,
    withCurrentSession: (() -> Unit) -> Unit,
    onHostDeath: () -> Unit,
    timeoutMillis: Long = 5_000,
    retirement: LocalRetirementBarrier? = null,
) : AutoCloseable {
    private val alive = AtomicBoolean(true)
    private val death = IBinder.DeathRecipient {
        alive.set(false)
        onHostDeath()
    }
    private val migration: PdlSettingsMigration

    init {
        require(TransportValidator.id(sessionId)) { "Invalid PDL settings session" }
        val host = checkNotNull(IPdlSnapshotV1.Stub.asInterface(binder)) { "PDL settings host unavailable" }
        binder.linkToDeath(death, 0)
        try {
            check(binder.isBinderAlive && validSession()) { "PDL settings host unavailable" }
        } catch (error: RuntimeException) {
            binder.unlinkToDeath(death, 0)
            throw error
        }
        val valid = { alive.get() && binder.isBinderAlive && validSession() }
        migration = PdlSettingsMigration(
            store, valid,
            { transferId ->
                check(valid()) { "PDL settings host unavailable" }
                val result = checkNotNull(host.read(sessionId, transferId))
                check(valid() && PdlSnapshotContractV1.isValidReadResult(result, transferId)) {
                    "Invalid PDL settings response"
                }
                check(result.getInt(PdlSnapshotContractV1.KEY_CODE) == PdlSnapshotContractV1.OK) {
                    "PDL settings read failed"
                }
                val source = when (result.getInt(PdlSnapshotContractV1.KEY_SOURCE)) {
                    PdlSnapshotContractV1.COMMUNITY -> PdlSource.COMMUNITY
                    PdlSnapshotContractV1.CUSTOM -> PdlSource.CUSTOM
                    else -> throw IllegalStateException("Invalid PDL settings source")
                }
                PdlSettingsTransfer(
                    transferId,
                    checkNotNull(result.getByteArray(PdlSnapshotContractV1.KEY_NONCE)),
                    PdlOwnedState(
                        source,
                        result.getBoolean(PdlSnapshotContractV1.KEY_ENABLED),
                        checkNotNull(result.getString(PdlSnapshotContractV1.KEY_COMMUNITY_IDENTITY)),
                        result.getString(PdlSnapshotContractV1.KEY_CUSTOM_IDENTITY),
                    ),
                )
            },
            { transferId, nonce ->
                check(valid()) { "PDL settings host unavailable" }
                val code = host.acknowledge(sessionId, transferId, nonce)
                check(valid() && code == PdlSnapshotContractV1.OK) { "PDL settings acknowledgment failed" }
            },
            withCurrentSession, timeoutMillis, retirement,
        )
    }

    fun migrate(transferId: String) = migration.migrate(transferId)

    override fun close() {
        if (!alive.getAndSet(false)) return
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w("PdlSettingsMigration", "PDL settings death recipient already removed")
        }
    }
}
