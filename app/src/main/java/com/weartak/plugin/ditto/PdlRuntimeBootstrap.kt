// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The caller must supply the cutover ID returned by a successful commit on this binding.
 * The guard must admit and drain this read as part of that same binding's lifecycle.
 */
internal class PdlRuntimeBootstrap(
    private val cutoverId: String,
    private val receipt: () -> String?,
    private val store: () -> PdlMigrationStore,
    private val valid: () -> Boolean,
    private val guard: ((() -> Unit) -> Unit),
    private val now: () -> Long = System::currentTimeMillis,
) {
    init {
        require(CutoverReceiptStore.valid(cutoverId)) { "Invalid cutover ID" }
    }

    fun prepare(requireEnabled: Boolean = false): DittoSharedKeyProvisioning {
        var entered = false
        var result: DittoSharedKeyProvisioning? = null
        val active = AtomicBoolean(true)
        val caller = Thread.currentThread()
        try {
            guard {
                check(active.get() && Thread.currentThread() === caller && !entered && valid()) {
                    "PDL runtime binding unavailable"
                }
                entered = true
                check(receipt() == cutoverId && valid()) { "PDL runtime cutover unavailable" }
                val settings = store().owned()
                check(!requireEnabled || settings.enabled) { "Ditto is disabled" }
                val identity = when (settings.source) {
                    PdlSource.COMMUNITY -> settings.community
                    PdlSource.CUSTOM -> settings.custom
                }
                result = DittoCommunityProvisioning.parse(
                    checkNotNull(identity) { "Selected PDL unavailable" },
                    now(),
                )
                check(valid()) { "PDL runtime binding unavailable" }
            }
        } finally {
            active.set(false)
        }
        check(entered && valid()) { "PDL runtime binding unavailable" }
        return checkNotNull(result) { "PDL runtime provisioning unavailable" }
    }
}
