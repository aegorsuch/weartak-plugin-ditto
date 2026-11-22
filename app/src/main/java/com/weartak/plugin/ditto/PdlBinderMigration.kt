// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.IBinder
import android.util.Log
import com.weartak.plugin.sdk.pdltransfer.v1.IPdlTransferV1
import com.weartak.plugin.sdk.pdltransfer.v1.PdlTransferContractV1
import com.weartak.plugin.sdk.transport.TransportValidator
import java.util.concurrent.atomic.AtomicBoolean

/** Inactive until the session guard is bound to authenticated host identity and Binder lifecycle. */
internal class PdlBinderMigration(
    sessionId: String,
    binder: IBinder,
    store: PdlMigrationStore,
    validSession: () -> Boolean,
    withCurrentSession: (() -> Unit) -> Unit,
    onHostDeath: () -> Unit,
    timeoutMillis: Long = 5_000,
) : AutoCloseable {
    private val alive = AtomicBoolean(true)
    private val binder = binder
    private val death = IBinder.DeathRecipient {
        alive.set(false)
        onHostDeath()
    }
    private val migration: PdlMigration

    init {
        require(TransportValidator.id(sessionId)) { "Invalid PDL session" }
        val host = checkNotNull(IPdlTransferV1.Stub.asInterface(binder)) { "PDL host unavailable" }
        binder.linkToDeath(death, 0)
        try {
            check(binder.isBinderAlive && validSession()) { "PDL host unavailable" }
        } catch (error: RuntimeException) {
            try {
                binder.unlinkToDeath(death, 0)
            } catch (_: NoSuchElementException) {
                Log.w("PdlBinderMigration", "PDL host death recipient already removed")
            }
            throw error
        }
        val valid = { alive.get() && binder.isBinderAlive && validSession() }
        migration = PdlMigration(
            store, valid,
            { transferId ->
                check(valid()) { "PDL host unavailable" }
                val result = checkNotNull(host.read(sessionId, transferId))
                check(valid() && PdlTransferContractV1.isValidReadResult(result, transferId)) {
                    "Invalid PDL host response"
                }
                val code = result.getInt(PdlTransferContractV1.KEY_CODE)
                check(code == PdlTransferContractV1.OK) { "PDL host read failed: $code" }
                val source = when (result.getInt(PdlTransferContractV1.KEY_SOURCE)) {
                    PdlTransferContractV1.COMMUNITY -> PdlSource.COMMUNITY
                    PdlTransferContractV1.CUSTOM -> PdlSource.CUSTOM
                    else -> throw IllegalStateException("Invalid PDL source")
                }
                PdlTransfer(
                    transferId,
                    checkNotNull(result.getByteArray(PdlTransferContractV1.KEY_NONCE)),
                    PdlSelection(source, checkNotNull(result.getString(PdlTransferContractV1.KEY_IDENTITY))),
                )
            },
            { transferId, nonce ->
                check(valid()) { "PDL host unavailable" }
                val code = host.acknowledge(sessionId, transferId, nonce)
                check(valid() && code == PdlTransferContractV1.OK) { "PDL host acknowledgment failed: $code" }
            },
            withCurrentSession, timeoutMillis,
        )
    }

    fun migrate(transferId: String) = migration.migrate(transferId)

    override fun close() {
        if (!alive.getAndSet(false)) return
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w("PdlBinderMigration", "PDL host death recipient already removed")
        }
    }
}
