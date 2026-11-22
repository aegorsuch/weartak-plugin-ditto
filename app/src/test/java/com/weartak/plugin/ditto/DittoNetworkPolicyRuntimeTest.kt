// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DittoNetworkPolicyRuntimeTest {
    @Test
    fun `enable and disable apply sync without closing local store`() {
        val events = mutableListOf<String>()
        val runtime = object : DittoRuntimeHandle {
            override fun startSync() { events += "start" }
            override fun stopSync() { events += "stop" }
            override fun close() { events += "close" }
        }
        val calls = BoundedSdkCalls(1_000)
        try {
            val policy = DittoNetworkPolicyRuntime(runtime, calls, { true }, {}, { events += "reconcile" })
            assertTrue(policy.apply(true))
            assertTrue(policy.apply(false))
            assertEquals(listOf("start", "reconcile", "stop"), events)
        } finally {
            calls.shutdown()
        }
    }

    @Test
    fun `revocation or unhealthy network never confirms policy`() {
        var live = true
        val calls = BoundedSdkCalls(1_000)
        val runtime = object : DittoRuntimeHandle {
            override fun startSync() { live = false }
            override fun stopSync() = Unit
            override fun close() = Unit
        }
        try {
            val policy = DittoNetworkPolicyRuntime(runtime, calls, { live }, {}, {})
            assertThrows(IllegalStateException::class.java) { policy.apply(true) }
            live = true
            val unhealthy = DittoNetworkPolicyRuntime(runtime, calls, { live }, { error("network failed") }, {})
            assertThrows(IllegalStateException::class.java) { unhealthy.apply(false) }
        } finally {
            calls.shutdown()
        }
    }
}
