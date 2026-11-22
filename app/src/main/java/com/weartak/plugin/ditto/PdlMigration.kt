// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.security.MessageDigest

internal class PdlTransfer(
    val id: String,
    nonce: ByteArray,
    val selection: PdlSelection,
) {
    private val nonce = nonce.copyOf()
    fun nonceCopy(): ByteArray = nonce.copyOf()
    fun matches(other: PdlTransfer): Boolean =
        id == other.id && MessageDigest.isEqual(nonce, other.nonce) &&
            selection.source == other.selection.source && selection.identity == other.selection.identity

    override fun toString(): String = "PdlTransfer(redacted)"
}

/** Each instance belongs to one live, authenticated host session. */
internal class PdlMigration(
    private val store: PdlMigrationStore,
    private val valid: () -> Boolean,
    private val read: (String) -> PdlTransfer,
    private val acknowledge: (String, ByteArray) -> Unit,
    private val withCurrentSession: (() -> Unit) -> Unit,
    private val timeoutMillis: Long = 5_000,
) {
    private var transferId: String? = null
    private var received: PdlTransfer? = null
    private var uncertainCall = false

    @Synchronized
    fun migrate(transferId: String) {
        require(PdlMigrationStore.validTransferId(transferId)) { "Invalid PDL transfer" }
        check(valid()) { "PDL migration session unavailable" }
        check(!uncertainCall) { "PDL migration call remains uncertain" }
        check(this.transferId == null || this.transferId == transferId) { "PDL transfer changed" }
        this.transferId = transferId
        val calls = BoundedSdkCalls(timeoutMillis)
        try {
            val transfer = calls.invoke { read(transferId) }
            check(transfer.id == transferId && valid()) { "PDL migration session unavailable" }
            check(received == null || received!!.matches(transfer)) { "PDL transfer changed" }
            received = transfer
            val nonce = transfer.nonceCopy()
            try {
                store.stage(transfer.id, nonce, transfer.selection)
                check(valid()) { "PDL migration session unavailable" }
                val acknowledgmentNonce = nonce.copyOf()
                calls.invoke {
                    try {
                        acknowledge(transfer.id, acknowledgmentNonce)
                    } finally {
                        acknowledgmentNonce.fill(0)
                    }
                }
                var committed = false
                withCurrentSession {
                    check(!committed && valid()) { "PDL migration session unavailable" }
                    store.confirmAfterHostAck(transfer.id, nonce)
                    committed = true
                }
                check(committed) { "PDL migration session unavailable" }
            } finally {
                nonce.fill(0)
            }
        } finally {
            uncertainCall = calls.isUncertain()
            calls.shutdown()
        }
    }

}
