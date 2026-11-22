// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle

/** Applies network policy only; neither result proves native or application retirement. */
internal class DittoNetworkPolicyRuntime(
    private val runtime: DittoRuntimeHandle,
    private val calls: BoundedSdkCalls,
    private val valid: () -> Boolean,
    private val requireHealthyNetworkMonitor: () -> Unit,
    private val reconcileNetworkPolicy: () -> Unit,
) {
    @Synchronized
    fun apply(enabled: Boolean): Boolean {
        check(valid()) { "Network policy binding unavailable" }
        requireHealthyNetworkMonitor()
        calls.invoke {
            check(valid()) { "Network policy binding unavailable" }
            if (enabled) runtime.startSync() else runtime.stopSync()
        }
        check(valid()) { "Network policy binding unavailable" }
        if (enabled) reconcileNetworkPolicy()
        requireHealthyNetworkMonitor()
        check(valid()) { "Network policy binding unavailable" }
        return true
    }
}
