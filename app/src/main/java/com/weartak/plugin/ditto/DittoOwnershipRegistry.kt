// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context

internal class DittoOwnershipRegistry private constructor(context: Context) {
    private val trackerTrust = TrackerHostTrust(context)
    private val hostTrust = DittoHostTrust(context)
    val runtime = GuardedRuntime(
        factory = null,
        provisioning = null,
        recoveryFence = DurableRecoveryFence(context.getSharedPreferences("ditto-recovery-fence", Context.MODE_PRIVATE)),
    )
    val ownership = TrackerDittoOwnership(
        hostTrust::matches,
        runtime = runtime,
    )
    val discovery = TrackerDittoDiscovery(trackerTrust, ownership)

    companion object {
        private var instance: DittoOwnershipRegistry? = null

        @Synchronized
        fun get(context: Context): DittoOwnershipRegistry =
            instance ?: DittoOwnershipRegistry(context.applicationContext).also { instance = it }
    }
}
