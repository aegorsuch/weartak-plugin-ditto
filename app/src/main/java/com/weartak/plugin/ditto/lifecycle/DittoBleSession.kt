// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoBleDiscovery.kt (DittoBleDiscoverySession) at b7fc59ebe740dc78d63ddff54be7f69e94d13e48.
package com.weartak.plugin.ditto.lifecycle

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.weartak.plugin.ditto.MeshPermissionStatus
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel

/** Adapter enabled and the runtime Bluetooth permissions Ditto's BLE transport needs. */
internal fun bleRadioAvailable(context: Context): Boolean {
    val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    if (required.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
        return false
    }
    return try {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }
}

/**
 * Owns BLE discovery event registrations while the runtime's network monitor is running. All discovery
 * work, including transport writes, runs on one private thread; presence and adapter callbacks only post.
 */
internal class DittoBleSession(
    private val context: Context,
    private val presence: DittoBlePresence,
    setEnabled: (Boolean) -> Unit,
    private val radioProbe: () -> Boolean = { bleRadioAvailable(context) },
    elapsedClock: () -> Long = SystemClock::elapsedRealtime,
    private val closeTimeoutMillis: Long = 5_000,
    jitter: () -> Double = { Random.nextDouble() },
) : AutoCloseable {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ditto-ble-discovery").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private val discovery = DittoBleDiscovery(
        scope,
        { enabled ->
            try {
                setEnabled(enabled)
                true
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                Log.w(TAG, "BLE transport change rejected (enabled=$enabled): ${error.javaClass.simpleName}")
                false
            }
        },
        ::recordTransition,
        elapsedClock,
        jitter,
    )
    private val lock = Any()
    private var started = false
    private var closed = false
    private var receiverRegistered = false
    private var observer: AutoCloseable? = null
    private var cleanupFailed = false

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF ->
                    post { discovery.setRadioAvailable(false) }
                BluetoothAdapter.STATE_ON -> post { reprobe() }
            }
        }
    }
    private val grantListener: () -> Unit = { post { reprobe() } }

    fun start() = synchronized(lock) {
        check(!started && !closed) { "BLE discovery unavailable" }
        started = true
        MeshPermissionStatus.addGrantListener(grantListener)
        ContextCompat.registerReceiver(
            context, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
        post {
            reprobe()
            update(presence.read())
            discovery.setAllowed(true)
        }
        observer = presence.observe { snapshot -> post { update(snapshot) } }
    }

    private fun reprobe() {
        val available = try {
            radioProbe()
        } catch (error: RuntimeException) {
            Log.w(TAG, "BLE radio state unavailable: ${error.javaClass.simpleName}")
            false
        }
        discovery.setRadioAvailable(available)
    }

    private fun update(snapshot: BlePeerSnapshot) {
        discovery.peersChanged(snapshot.topology, snapshot.localBleConnections)
    }

    private fun post(action: () -> Unit) {
        try {
            executor.execute {
                try {
                    action()
                } catch (error: RuntimeException) {
                    Log.w(TAG, "BLE discovery update failed: ${error.javaClass.simpleName}")
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closed: late callbacks are ignored.
        }
    }

    private fun recordTransition(event: BleDiscoveryRecord) {
        Log.i(TAG, "BLE discovery ${event.action} reason=${event.reason} " +
            "radio=${if (event.radioAvailable) "on" else "off"} bleLinks=${event.bleConnections} " +
            "delayMs=${event.delayMs} level=${event.backoffLevel}")
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        discovery.close()
        MeshPermissionStatus.removeGrantListener(grantListener)
        val failures = mutableListOf<Exception>()
        synchronized(lock) {
            if (receiverRegistered) {
                try {
                    context.unregisterReceiver(adapterReceiver)
                    receiverRegistered = false
                } catch (error: IllegalArgumentException) {
                    Log.w(TAG, "Bluetooth adapter receiver was not registered")
                    receiverRegistered = false
                } catch (error: RuntimeException) {
                    failures += error
                }
            }
            try {
                observer?.close()
                observer = null
            } catch (error: Exception) {
                failures += error
            }
            if (failures.isNotEmpty()) cleanupFailed = true
        }
        scope.cancel()
        executor.shutdown()
        if (failures.isNotEmpty()) {
            throw IllegalStateException("BLE discovery cleanup failed", failures.first()).apply {
                failures.drop(1).forEach(::addSuppressed)
            }
        }
    }

    /** True only once registrations are released and the discovery thread, including any transport write, ended. */
    fun awaitClosed(): Boolean {
        val terminated = try {
            executor.awaitTermination(closeTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return terminated && synchronized(lock) {
            closed && !cleanupFailed && !receiverRegistered && observer == null
        }
    }

    companion object {
        private const val TAG = "DittoBleDiscovery"

        /** Null when the engine has no SDK presence view; BLE then stays disabled as initialized. */
        fun forEngine(context: Context, engine: DittoPluginEngine, setEnabled: (Boolean) -> Unit): DittoBleSession? =
            engine.blePresence?.let { DittoBleSession(context.applicationContext, it, setEnabled) }
    }
}
