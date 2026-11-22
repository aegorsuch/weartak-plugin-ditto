// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.security.MessageDigest

internal class PdlSettingsTransfer(
    val id: String,
    nonce: ByteArray,
    val settings: PdlOwnedState,
) {
    private val nonce = nonce.copyOf()
    fun nonceCopy(): ByteArray = nonce.copyOf()

    fun matches(other: PdlSettingsTransfer): Boolean =
        id == other.id && MessageDigest.isEqual(nonce, other.nonce) &&
            settings.source == other.settings.source && settings.enabled == other.settings.enabled &&
            settings.community == other.settings.community && settings.custom == other.settings.custom

    override fun toString(): String = "PdlSettingsTransfer(redacted)"
}

/** Callers must authenticate and fence the same host binding for the complete operation. */
internal class PdlSettingsMigration(
    private val store: PdlMigrationStore,
    private val valid: () -> Boolean,
    private val read: (String) -> PdlSettingsTransfer,
    private val acknowledge: (String, ByteArray) -> Unit,
    private val withCurrentSession: (() -> Unit) -> Unit,
    private val timeoutMillis: Long = 5_000,
    private val retirement: LocalRetirementBarrier? = null,
) {
    private var transferId: String? = null
    private var received: PdlSettingsTransfer? = null
    private var uncertain = false

    @Synchronized
    fun migrate(id: String) {
        require(PdlMigrationStore.validTransferId(id)) { "Invalid PDL settings transfer" }
        check(valid() && !uncertain) { "PDL settings migration unavailable" }
        check(transferId == null || transferId == id) { "PDL settings transfer changed" }
        transferId = id
        val calls = BoundedSdkCalls(timeoutMillis, retirement)
        var staging = false
        try {
            val transfer = calls.invoke { read(id) }
            check(transfer.id == id && valid()) { "PDL settings session unavailable" }
            check(received == null || received!!.matches(transfer)) { "PDL settings snapshot changed" }
            received = transfer
            val nonce = transfer.nonceCopy()
            try {
                staging = true
                store.stageOwned(id, nonce, transfer.settings)
                check(valid()) { "PDL settings session unavailable" }
                val acknowledgmentNonce = nonce.copyOf()
                calls.invoke {
                    try {
                        acknowledge(id, acknowledgmentNonce)
                    } finally {
                        acknowledgmentNonce.fill(0)
                    }
                }
                var confirmed = false
                withCurrentSession {
                    check(!confirmed && valid()) { "PDL settings session unavailable" }
                    store.confirmOwnedAfterHostAck(id, nonce)
                    confirmed = true
                }
                check(confirmed) { "PDL settings session unavailable" }
            } finally {
                nonce.fill(0)
            }
        } catch (error: Exception) {
            if (staging || calls.isUncertain()) uncertain = true
            throw error
        } finally {
            calls.shutdown()
        }
    }
}
