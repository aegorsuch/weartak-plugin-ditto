package com.weartak.plugin.ditto

import android.os.Binder
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.DittoStatusV1
import com.weartak.plugin.sdk.ditto.v1.IDittoDiscoveryV1
import com.weartak.plugin.sdk.ditto.v1.IDittoOwnershipV1

internal class TrackerDittoDiscovery(
    private val trust: TrackerHostTrust,
    private val ownership: TrackerDittoOwnership = TrackerDittoOwnership(trust::matches, runtime = null),
) : IDittoDiscoveryV1.Stub() {
    private val restrictedOwnership = object : IDittoOwnershipV1.Stub() {
        override fun acquire(session: android.os.IBinder?, host: com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1?)
            : com.weartak.plugin.sdk.ditto.v1.DittoLeaseResultV1 {
            requireTracker()
            return ownership.acquire(session, host)
        }

        override fun release(session: android.os.IBinder?, generation: Long)
            : com.weartak.plugin.sdk.ditto.v1.DittoLeaseResultV1 {
            requireTracker()
            return ownership.release(session, generation)
        }
    }

    override fun getStatus(): DittoStatusV1 {
        requireTracker()
        return DittoStatusV1().apply {
            protocolVersion = DittoContractV1.VERSION
            availability = if (ownership.available()) {
                DittoContractV1.AVAILABILITY_AVAILABLE
            } else {
                DittoContractV1.AVAILABILITY_UNAVAILABLE
            }
        }
    }

    override fun getOwnership(): IDittoOwnershipV1? {
        requireTracker()
        return if (ownership.available()) restrictedOwnership else null
    }

    private fun requireTracker() {
        if (!trust.matches(Binder.getCallingUid())) {
            throw SecurityException("Tracker caller not authorized")
        }
    }
}
