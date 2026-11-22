// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeInstanceFactory
import com.weartak.plugin.ditto.lifecycle.DittoNetworkMonitor
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class SdkGuardedRuntimeHandleTest {
    @After fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `SDK executor drain rejects uncertain late completion`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = BoundedSdkCalls(100)
        try {
            assertThrows(IllegalStateException::class.java) {
                calls.invoke {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(calls.awaitClosed())
            release.countDown()
            assertFalse(calls.awaitClosed())
        } finally {
            release.countDown()
            calls.shutdown()
        }
    }

    @Test
    fun `SDK executor drain confirms completed operations`() {
        val calls = BoundedSdkCalls(1_000)
        calls.invoke { Unit }
        calls.shutdown()
        assertTrue(calls.awaitClosed())
    }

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
            val runtime = GuardedRuntime(SdkGuardedRuntimeFactory(sdkFactory), RuntimeProvisioning { UnspecifiedRuntimeInputs }, recovery)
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

    @Test
    fun `timed out SDK start fences cleanup and ownership even if call returns later`() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val calls = mutableListOf<String>()
        val fake = object : DittoRuntimeHandle {
            override fun startSync() {
                entered.countDown()
                try { check(unblock.await(5, TimeUnit.SECONDS)) } finally { returned.countDown() }
            }
            override fun stopSync() { synchronized(calls) { calls += "stop" } }
            override fun close() { synchronized(calls) { calls += "close" } }
        }
        val recovery = FakeRecoveryFence()
        val runtime = GuardedRuntime(
            GuardedRuntimeFactory { SdkGuardedRuntimeHandle(fake, BoundedSdkCalls(100)) },
            RuntimeProvisioning { UnspecifiedRuntimeInputs },
            recovery,
        )
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        try {
            val lease = binder.acquire(session, host)
            assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
            assertEquals(0L, entered.count)
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
            assertFalse(recovery.canBegin())
            assertFalse(owner.available())
            unblock.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            assertTrue(synchronized(calls) { calls.isEmpty() })
        } finally {
            unblock.countDown()
        }
    }

    @Test
    fun `timed out creation cannot grant clean recovery`() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val factory = SdkGuardedRuntimeFactory(DittoRuntimeInstanceFactory {
            entered.countDown()
            try {
                check(unblock.await(5, TimeUnit.SECONDS))
                object : DittoRuntimeHandle {
                    override fun startSync() = Unit
                    override fun stopSync() = Unit
                    override fun close() = Unit
                }
            } finally { returned.countDown() }
        }, timeoutMillis = 100)
        val recovery = FakeRecoveryFence()
        val runtime = GuardedRuntime(factory, RuntimeProvisioning { UnspecifiedRuntimeInputs }, recovery)
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        ShadowBinder.setCallingUid(123)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        try {
            val lease = binder.acquire(session, host)
            assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
            assertEquals(0L, entered.count)
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
            assertFalse(recovery.canBegin())
            unblock.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            assertFalse(owner.available())
        } finally {
            unblock.countDown()
        }
    }

    @Test
    fun `timed out stop or close never reports shutdown or runs overlapping calls`() {
        for (blocked in listOf("stop", "close")) {
            val entered = CountDownLatch(1)
            val unblock = CountDownLatch(1)
            val calls = mutableListOf<String>()
            val fake = object : DittoRuntimeHandle {
                private fun call(name: String) {
                    synchronized(calls) { calls += name }
                    if (name == blocked) {
                        entered.countDown()
                        check(unblock.await(5, TimeUnit.SECONDS))
                    }
                }
                override fun startSync() = call("start")
                override fun stopSync() = call("stop")
                override fun close() = call("close")
            }
            val adapter = SdkGuardedRuntimeHandle(fake, BoundedSdkCalls(100))
            try {
                if (blocked == "stop") {
                    assertThrows(IllegalStateException::class.java) { adapter.stopWorkersAndJoin() }
                    assertThrows(IllegalStateException::class.java) { adapter.close() }
                    assertEquals(listOf("stop"), synchronized(calls) { calls.toList() })
                } else {
                    assertThrows(IllegalStateException::class.java) { adapter.close() }
                    assertEquals(listOf("close"), synchronized(calls) { calls.toList() })
                }
                assertEquals(0L, entered.count)
            } finally {
                unblock.countDown()
            }
        }
    }

    @Test
    fun `monitor drain timeout prevents native stop and close`() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).clearAllNetworks()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        var updates = 0
        val monitor = DittoNetworkMonitor(context, 100) { _, _ ->
            if (++updates == 2) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
        }
        val calls = mutableListOf<String>()
        val handle = object : DittoRuntimeHandle {
            override fun startSync() { calls += "start" }
            override fun stopSync() { calls += "stop" }
            override fun close() { calls += "close" }
        }
        val adapter = SdkGuardedRuntimeHandle(handle, monitor = monitor)
        val pool = Executors.newSingleThreadExecutor()
        try {
            monitor.start()
            val update = pool.submit {
                val network = Network::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(50)
                val caps = ShadowNetworkCapabilities.newInstance()
                shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                monitor.onCapabilitiesChanged(network, caps)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { adapter.stopWorkersAndJoin() }
            assertThrows(IllegalStateException::class.java) { adapter.close() }
            assertTrue(calls.isEmpty())
            resume.countDown()
            update.get(5, TimeUnit.SECONDS)
            monitor.close()
        } finally {
            resume.countDown()
            pool.shutdownNow()
            monitor.close()
        }
    }

    @Test
    fun `timed out admitted SDK start retains lease fence until and after worker returns`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val runtime = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        }
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = owner.acquire(session, host)
        val snapshot = checkNotNull(owner.captureLease(session, lease.generation))
        val fake = object : DittoRuntimeHandle {
            override fun startSync() {
                entered.countDown()
                try { check(proceed.await(5, TimeUnit.SECONDS)) } finally { returned.countDown() }
            }
            override fun stopSync() = Unit
            override fun close() = Unit
        }
        val adapter = SdkGuardedRuntimeHandle(
            fake, BoundedSdkCalls(100), nativeAdmission = { snapshot.withNativeAdmission(it) },
        )
        try {
            assertThrows(IllegalStateException::class.java) { adapter.start() }
            assertEquals(0L, entered.count)
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, owner.release(session, lease.generation).status)
            assertThrows(IllegalStateException::class.java) { snapshot.withNativeAdmission { } }
            proceed.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            assertFalse(owner.available())
        } finally {
            proceed.countDown()
        }
    }
}
