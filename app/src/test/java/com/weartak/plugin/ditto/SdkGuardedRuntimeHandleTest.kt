// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeInstanceFactory
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class SdkGuardedRuntimeHandleTest {
    @After fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `SDK calls without native evidence never prove ready or worker shutdown`() {
        val calls = mutableListOf<String>()
        val fake = object : DittoRuntimeHandle {
            override fun startSync() { calls += "start" }
            override fun stopSync() { calls += "stop" }
            override fun close() { calls += "close" }
        }
        val adapter = SdkGuardedRuntimeHandle(fake)
        assertFalse(adapter.start())
        assertFalse(adapter.stopWorkersAndJoin())
        assertTrue(adapter.close())
        assertEquals(listOf("start", "stop", "close"), calls)
    }

    @Test
    fun `SDK adapter is constructed after quiescence and cannot clear fence without proof`() {
        for (failingCall in listOf("none", "start", "stop", "close")) {
            val calls = mutableListOf<String>()
            val sdkFactory = DittoRuntimeInstanceFactory {
                calls += "create"
                object : DittoRuntimeHandle {
                    private fun call(name: String) {
                        calls += name
                        if (name == failingCall) throw IllegalStateException("synthetic")
                    }
                    override fun startSync() = call("start")
                    override fun stopSync() = call("stop")
                    override fun close() = call("close")
                }
            }
            val recovery = FakeRecoveryFence()
            val runtime = GuardedRuntime(SdkGuardedRuntimeFactory(sdkFactory), RuntimeProvisioning { true }, recovery)
            val owner = TrackerDittoOwnership({ it == 123 }, runtime)
            val binder = DittoRuntimeBinder(owner, runtime)
            val session = Binder()
            val host = object : IDittoHostControlV1.Stub() {
                override fun quiesceBundledEngine(): Boolean { calls += "quiesce"; return true }
            }
            ShadowBinder.setCallingUid(123)
            val lease = binder.acquire(session, host)
            assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
            assertEquals(listOf("quiesce"), calls)
            assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
            assertEquals(listOf("quiesce", "create", "start", "stop", "close"), calls)
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
            assertFalse(recovery.canBegin())
            assertFalse(owner.available())
        }
    }
}
