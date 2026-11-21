// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import java.io.File

internal class DittoOwnershipRegistry private constructor(context: Context) {
    private val trackerTrust = TrackerHostTrust(context)
    private val hostTrust = DittoHostTrust(context)
    val recoveryFence = AtomicRecoveryFence(
        DurableRecoveryFence(context.getSharedPreferences("ditto-recovery-fence", Context.MODE_PRIVATE)),
        AtomicGroupBlobStore(File(context.noBackupFilesDir, "ditto-runtime-fence-v1.bin"), ::syncDirectory),
    )
    val runtime = GuardedRuntime(
        factory = null,
        provisioning = null,
        recoveryFence = recoveryFence,
    )
    val ownership = TrackerDittoOwnership(
        hostTrust::matches,
        runtime = runtime,
    )
    val pliProfile = DittoPliProfile(ownership)
    val discovery = TrackerDittoDiscovery(trackerTrust, ownership)
    var communityControl: CommunityControlCandidate? = null
        private set

    @Synchronized
    fun replaceCommunityControl(context: Context): CommunityControlCandidate {
        communityControl?.close()
        return CommunityControlCandidate(
            CommunityHostTrust(context.packageManager)::matches, owner = ownership, profile = pliProfile,
        ).also { communityControl = it }
    }

    companion object {
        private var instance: DittoOwnershipRegistry? = null

        @Synchronized
        fun get(context: Context): DittoOwnershipRegistry =
            instance ?: DittoOwnershipRegistry(context.applicationContext).also { instance = it }
    }
}
