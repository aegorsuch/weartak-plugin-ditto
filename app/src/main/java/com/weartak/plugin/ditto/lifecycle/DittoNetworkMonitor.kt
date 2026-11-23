// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoNetworkMonitor.kt at 00290203f9a6bb09870c53f2cdac0e110ed88125.
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class DittoNetworkMonitor(
    context: Context,
    private val closeTimeoutMillis: Long = 5_000,
    private val unregisterCallback: (ConnectivityManager, ConnectivityManager.NetworkCallback) -> Unit =
        { manager, callback -> manager.unregisterNetworkCallback(callback) },
    private val ble: DittoBleSession? = null,
    private val changed: (Boolean, Boolean) -> Unit,
) : ConnectivityManager.NetworkCallback(), AutoCloseable {
    private val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val networks = mutableMapOf<Network, NetworkCapabilities>()
    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val unregisterExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ditto-network-close").apply { isDaemon = true }
    }
    private var registered = false
    private var failed = false
    private var unregister: Future<*>? = null

    init {
        require(closeTimeoutMillis > 0)
    }

    fun isClosed() = closed.get()

    fun start() = lock.withLock {
        check(!closed.get() && !registered) { "Network monitor unavailable" }
        connectivity.registerNetworkCallback(NetworkRequest.Builder().clearCapabilities().build(), this)
        registered = true
        connectivity.allNetworks.forEach { network ->
            connectivity.getNetworkCapabilities(network)?.let { networks[network] = it }
        }
        publish()
        ble?.start()
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        if (closed.get()) return
        lock.withLock {
            if (closed.get() || failed) return
            networks[network] = capabilities
            publishCallback()
        }
    }

    override fun onLost(network: Network) {
        if (closed.get()) return
        lock.withLock {
            if (closed.get() || failed) return
            networks.remove(network)
            publishCallback()
        }
    }

    private fun publishCallback() {
        try {
            publish()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            failed = true
            Log.w(TAG, "Network transport update failed")
        }
    }

    private fun publish() {
        changed(
            networks.values.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
            networks.values.any {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            },
        )
    }

    fun requireHealthy() = lock.withLock {
        check(!failed) { "Network transport update failed" }
    }

    fun isRunningHealthy(): Boolean = lock.withLock {
        registered && !closed.get() && !failed
    }

    fun reconcile() = lock.withLock {
        check(registered && !closed.get() && !failed) { "Network monitor unavailable" }
        try {
            publish()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            failed = true
            throw error
        }
    }

    override fun close() {
        closed.set(true)
        val bleFailure = try {
            ble?.close()
            null
        } catch (error: Exception) {
            error
        }
        val locked = try {
            lock.tryLock(closeTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Network monitor close interrupted", error)
        }
        check(locked) { "Network monitor update did not drain" }
        try {
            if (registered) {
                val pending = unregister ?: unregisterExecutor.submit {
                    unregisterCallback(connectivity, this)
                }.also {
                    unregister = it
                    unregisterExecutor.shutdown()
                }
                try {
                    pending.get(closeTimeoutMillis, TimeUnit.MILLISECONDS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException("Network unregister interrupted", error)
                } catch (error: TimeoutException) {
                    throw IllegalStateException("Network unregister timed out", error)
                } catch (error: ExecutionException) {
                    throw IllegalStateException("Network unregister failed", error.cause ?: error)
                }
                registered = false
            }
            networks.clear()
            unregisterExecutor.shutdown()
        } finally {
            lock.unlock()
        }
        bleFailure?.let { throw it }
    }

    fun awaitClosed(): Boolean {
        if (ble?.awaitClosed() == false) return false
        val terminated = try {
            unregisterExecutor.awaitTermination(closeTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!terminated) return false
        val locked = try {
            lock.tryLock(closeTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!locked) return false
        return try {
            closed.get() && !registered
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        const val TAG = "DittoNetworkMonitor"
    }
}
