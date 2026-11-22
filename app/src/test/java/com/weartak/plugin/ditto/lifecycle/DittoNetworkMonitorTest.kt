// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DittoNetworkMonitorTest {
    private fun network(id: Int) = Network::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(id)
    private fun capabilities(transport: Int, internet: Boolean, validated: Boolean): NetworkCapabilities {
        val result = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(result)
        shadow.addTransportType(transport)
        if (internet) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (validated) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return result
    }

    @Suppress("DEPRECATION")
    @Test
    fun `seed and callbacks track local wifi and validated internet independently`() {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        shadow.clearAllNetworks()
        val wifi = network(42)
        val cellular = network(43)
        val wifiCaps = capabilities(NetworkCapabilities.TRANSPORT_WIFI, false, false)
        shadow.addNetwork(wifi, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true,
        ))
        shadow.setNetworkCapabilities(wifi, wifiCaps)
        val observations = mutableListOf<Pair<Boolean, Boolean>>()
        val monitor = DittoNetworkMonitor(context) { local, internet -> observations += local to internet }
        try {
            monitor.start()
            assertEquals(true to false, observations.last())
            assertTrue(monitor in shadow.networkCallbacks)
            monitor.onCapabilitiesChanged(cellular, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR, true, true))
            assertEquals(true to true, observations.last())
            monitor.onLost(wifi)
            assertEquals(false to true, observations.last())
            monitor.onCapabilitiesChanged(cellular, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR, true, false))
            assertEquals(false to false, observations.last())
            val beforeReconcile = observations.size
            monitor.reconcile()
            assertEquals(beforeReconcile + 1, observations.size)
            assertEquals(false to false, observations.last())
        } finally {
            monitor.close()
        }
        assertFalse(monitor in shadow.networkCallbacks)
        assertTrue(monitor.awaitClosed())
        assertThrows(IllegalStateException::class.java) { monitor.reconcile() }
        val count = observations.size
        monitor.onCapabilitiesChanged(wifi, wifiCaps)
        monitor.onLost(cellular)
        assertEquals(count, observations.size)
        monitor.close()
    }

    @Test
    fun `callback failure is reported and prevents further updates`() {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).clearAllNetworks()
        var updates = 0
        val monitor = DittoNetworkMonitor(context) { _, _ ->
            updates++
            if (updates > 1) throw IllegalStateException("synthetic")
        }
        try {
            monitor.start()
            val wifi = network(44)
            monitor.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI, false, false))
            monitor.onLost(wifi)
            assertEquals(2, updates)
            assertThrows(IllegalStateException::class.java) { monitor.requireHealthy() }
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `close waits for in-flight update and fences later callbacks`() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).clearAllNetworks()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closing = CountDownLatch(1)
        var updates = 0
        val monitor = DittoNetworkMonitor(context) { _, _ ->
            updates++
            if (updates == 2) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }

        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            monitor.start()
            val wifi = network(45)
            val update = pool.submit {
                monitor.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI, false, false))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val close = pool.submit { closing.countDown(); monitor.close() }
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                close.get(100, TimeUnit.MILLISECONDS)
            }
            resume.countDown()
            update.get(5, TimeUnit.SECONDS)
            close.get(5, TimeUnit.SECONDS)
            monitor.onLost(wifi)
            assertEquals(2, updates)
        } finally {
            resume.countDown()
            pool.shutdownNow()
            monitor.close()
        }
    }

    @Test
    fun `close times out and fences delayed update until callback drains`() {
        val context = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        shadow.clearAllNetworks()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val updates = AtomicInteger()
        val sdkCalls = AtomicInteger()
        lateinit var monitor: DittoNetworkMonitor
        monitor = DittoNetworkMonitor(context, 100) { _, _ ->
            if (updates.incrementAndGet() == 2) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            if (!monitor.isClosed()) sdkCalls.incrementAndGet()
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            monitor.start()
            val wifi = network(46)
            val update = pool.submit {
                monitor.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI, false, false))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { monitor.close() }
            assertTrue(monitor.isClosed())
            assertTrue(monitor in shadow.networkCallbacks)
            resume.countDown()
            update.get(5, TimeUnit.SECONDS)
            monitor.onLost(wifi)
            assertEquals(1, sdkCalls.get())
            monitor.close()
            assertFalse(monitor in shadow.networkCallbacks)
        } finally {
            resume.countDown()
            pool.shutdownNow()
            monitor.close()
        }
    }

    @Test
    fun `close times out on unregister and retries waiting for same operation`() {
        val context = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        shadow.clearAllNetworks()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val attempts = AtomicInteger()
        val monitor = DittoNetworkMonitor(context, 100, { manager, callback ->
            attempts.incrementAndGet()
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            manager.unregisterNetworkCallback(callback)
        }) { _, _ -> }
        try {
            monitor.start()
            assertThrows(IllegalStateException::class.java) { monitor.close() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(monitor.isClosed())
            assertFalse(monitor.awaitClosed())
            assertThrows(IllegalStateException::class.java) { monitor.close() }
            assertEquals(1, attempts.get())
            resume.countDown()
            monitor.close()
            assertFalse(monitor in shadow.networkCallbacks)
            assertEquals(1, attempts.get())
        } finally {
            resume.countDown()
            monitor.close()
        }
    }
}
