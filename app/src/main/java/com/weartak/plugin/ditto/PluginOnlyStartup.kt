// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning
import com.weartak.plugin.ditto.lifecycle.DittoNetworkMonitor
import com.weartak.plugin.ditto.lifecycle.DittoPluginEngine
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.community.v1.ICommunityIdentityControlV1
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal interface PluginOnlyEngine : AutoCloseable {
    fun publish(xml: String, valid: () -> Boolean)
}

internal class PluginOnlyStartup(
    private val enabled: () -> Boolean,
    private val trusted: (Int, String) -> Boolean,
    private val recovery: RecoveryFence,
    private val startEngine: (DittoSharedKeyProvisioning, String, ((() -> Unit) -> Unit), () -> Unit) -> PluginOnlyEngine,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "ditto-plugin-only-start").apply { isDaemon = true }
    },
    private val readTimeoutMillis: Long = 5_000,
) {
    internal enum class State { UNAVAILABLE, STARTING, STARTED, UNCERTAIN }

    private val lock = Any()
    private var connection: Connection? = null
    private var closed = false
    private var attempted = false
    private var nativeAdmitted = false
    private var engine: PluginOnlyEngine? = null
    private var transport: PluginOnlyPliTransport? = null
    private var state = State.UNAVAILABLE

    private class Connection(
        val uid: Int,
        val packageName: String,
        val identity: ICommunityIdentityControlV1,
        val control: IWearTakPluginControl,
        val transport: IPluginTransportHostV1,
        val identityBinder: IBinder,
        val controlBinder: IBinder,
        val transportBinder: IBinder,
        val death: IBinder.DeathRecipient,
    )

    internal fun state(): State = synchronized(lock) { state }

    fun initialize(uid: Int, packageName: String, extras: Bundle, control: IWearTakPluginControl?) {
        invalidate()
        if (!enabled() || !trusted(uid, packageName) ||
            extras.getInt(PLUGIN_ONLY_VERSION, 0) != VERSION ||
            extras.getInt(CommunityIdentityContract.EXTRA_VERSION, 0) != CommunityIdentityContract.VERSION ||
            extras.getInt(TransportContract.EXTRA_VERSION, 0) != TransportContract.VERSION ||
            control == null
        ) return
        val identityBinder = extras.getBinder(CommunityIdentityContract.EXTRA_CONTROL) ?: return
        val transportBinder = extras.getBinder(TransportContract.EXTRA_CONTROL) ?: return
        val controlBinder = control.asBinder() ?: return
        val identity = ICommunityIdentityControlV1.Stub.asInterface(identityBinder) ?: return
        val transport = IPluginTransportHostV1.Stub.asInterface(transportBinder) ?: return
        synchronized(lock) {
            if (closed || attempted || connection != null) return
            val death = object : IBinder.DeathRecipient {
                override fun binderDied() {
                    invalidate(this)
                }
            }
            try {
                identityBinder.linkToDeath(death, 0)
                try {
                    controlBinder.linkToDeath(death, 0)
                    try {
                        transportBinder.linkToDeath(death, 0)
                    } catch (error: RemoteException) {
                        unlink(controlBinder, death)
                        throw error
                    }
                } catch (error: RemoteException) {
                    unlink(identityBinder, death)
                    throw error
                }
            } catch (_: RemoteException) {
                Log.w(TAG, "Plugin-only host control unavailable")
                return
            }
            if (!identityBinder.isBinderAlive || !controlBinder.isBinderAlive || !transportBinder.isBinderAlive) {
                unlink(identityBinder, death)
                unlink(controlBinder, death)
                unlink(transportBinder, death)
                return
            }
            connection = Connection(uid, packageName, identity, control, transport, identityBinder, controlBinder, transportBinder, death)
        }
    }

    fun start() {
        val selected = synchronized(lock) {
            if (!enabled() || closed || attempted) return
            val current = connection ?: return
            attempted = true
            state = State.STARTING
            current
        }
        try {
            executor.execute {
                var pending: PluginOnlyEngine? = null
                try {
                    checkValid(selected)
                    check(recovery.canBegin()) { "Plugin-only recovery state unavailable" }
                    val reads = BoundedSdkCalls(readTimeoutMillis)
                    val inputs = try {
                        reads.invoke { readInputs(selected) }
                    } finally {
                        reads.shutdown()
                    }
                    checkValid(selected)
                    check(recovery.markDirty()) { "Plugin-only recovery fence unavailable" }
                    checkValid(selected)
                    val admit: (() -> Unit) -> Unit = { operation ->
                        check(trusted(selected.uid, selected.packageName)) { "Plugin-only host no longer trusted" }
                        synchronized(lock) {
                            check(current(selected)) { "Plugin-only connection unavailable" }
                            nativeAdmitted = true
                        }
                        operation()
                    }
                    val started = startEngine(inputs.first, inputs.second, admit) { invalidate(selected.death) }
                    pending = started
                    val hostStillTrusted = trusted(selected.uid, selected.packageName)
                    val accepted = synchronized(lock) {
                        if (hostStillTrusted && current(selected)) {
                            engine = started
                            state = State.STARTED
                            true
                        } else {
                            state = State.UNCERTAIN
                            false
                        }
                    }
                    pending = null
                    if (!accepted) closeEngine(started, null)
                    if (accepted) {
                        val pli = PluginOnlyPliTransport(
                            selected.transport, selected.uid,
                            { trusted(selected.uid, selected.packageName) },
                            { synchronized(lock) { current(selected) && engine === started } },
                            started::publish, ::invalidate,
                        )
                        synchronized(lock) {
                            check(current(selected) && engine === started)
                            transport = pli
                        }
                        pli.register()
                    }
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    invalidate()
                    try {
                        pending?.close()
                    } catch (closeError: Exception) {
                        if (closeError is InterruptedException) Thread.currentThread().interrupt()
                        error.addSuppressed(closeError)
                    }
                    synchronized(lock) {
                        state = if (nativeAdmitted) State.UNCERTAIN else State.UNAVAILABLE
                    }
                    Log.w(TAG, "Plugin-only startup unavailable")
                }
            }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) { state = State.UNAVAILABLE }
            Log.w(TAG, "Plugin-only startup could not be scheduled")
        }
    }

    private fun readInputs(selected: Connection): Pair<DittoSharedKeyProvisioning, String> {
        checkValid(selected)
        check(selected.identity.version == CommunityIdentityContract.VERSION)
        checkValid(selected)
        val result = checkNotNull(selected.identity.readCommunityIdentity())
        checkValid(selected)
        require(result.keySet() == setOf(CommunityIdentityContract.KEY_STATUS, CommunityIdentityContract.KEY_IDENTITY))
        require(result.getString(CommunityIdentityContract.KEY_STATUS) == CommunityIdentityContract.OK)
        val provisioning = DittoCommunityProvisioning.parse(
            checkNotNull(result.getString(CommunityIdentityContract.KEY_IDENTITY)), System.currentTimeMillis(),
        )
        checkValid(selected)
        val status = checkNotNull(selected.control.deviceStatus)
        checkValid(selected)
        require(!status.online && status.summary == "identity" &&
            status.telemetry.keySet() == setOf(DeviceStatusContract.KEY_TAK_UID))
        val uid = checkNotNull(status.telemetry.getString(DeviceStatusContract.KEY_TAK_UID))
        require(uid.isNotBlank() && uid.length <= 512 && uid.none(Char::isISOControl))
        return provisioning to uid
    }

    private fun checkValid(selected: Connection) {
        check(trusted(selected.uid, selected.packageName) && synchronized(lock) { current(selected) }) {
            "Plugin-only connection unavailable"
        }
    }

    private fun current(selected: Connection): Boolean =
        enabled() && !closed && connection === selected && selected.identityBinder.isBinderAlive &&
            selected.controlBinder.isBinderAlive && selected.transportBinder.isBinderAlive

    fun invalidate() = invalidate(null)

    private fun invalidate(recipient: IBinder.DeathRecipient?) {
        val (stopped, pli) = synchronized(lock) {
            val previous = connection
            if (recipient != null && previous?.death !== recipient) return
            connection = null
            if (nativeAdmitted) state = State.UNCERTAIN else state = State.UNAVAILABLE
            if (previous != null) {
                unlink(previous.identityBinder, previous.death)
                unlink(previous.controlBinder, previous.death)
                unlink(previous.transportBinder, previous.death)
            }
            val result = engine to transport
            engine = null
            transport = null
            result
        }
        pli?.close()
        if (stopped != null) {
            try {
                executor.execute {
                    try {
                        closeEngine(stopped, pli)
                    } catch (error: Exception) {
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        Log.w(TAG, "Plugin-only cleanup failed")
                    }
                }
            } catch (_: RejectedExecutionException) {
                Log.w(TAG, "Plugin-only cleanup could not be scheduled")
            }
        }
    }

    private fun closeEngine(stopped: PluginOnlyEngine, pli: PluginOnlyPliTransport?) {
        val drained = pli?.awaitClosed(readTimeoutMillis) ?: true
        stopped.close()
        if (!drained) {
            Log.w(TAG, "Plugin-only transport did not drain; recovery remains uncertain")
            return
        }
        if (recovery.markCleanAfterLocalShutdown()) {
            synchronized(lock) {
                nativeAdmitted = false
                state = State.UNAVAILABLE
            }
        } else {
            Log.w(TAG, "Plugin-only recovery fence could not be cleared")
        }
    }

    fun close() {
        synchronized(lock) { closed = true }
        invalidate()
        executor.shutdown()
    }

    private fun unlink(binder: IBinder, death: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(death, 0)
        } catch (_: NoSuchElementException) {
            Log.w(TAG, "Plugin-only death recipient already removed")
        }
    }

    companion object {
        const val PLUGIN_ONLY_VERSION = "com.weartak.plugin.ditto.pluginOnly.version"
        private const val VERSION = 1
        private const val TAG = "DittoPluginOnly"

        fun production(context: Context, recovery: RecoveryFence): PluginOnlyStartup {
            val trust = CommunityHostTrust(context.packageManager)
            return PluginOnlyStartup({ false }, trust::matches, recovery, { provisioning, uid, admit, failed ->
                val calls = BoundedSdkCalls(5_000)
                var engine: DittoPluginEngine? = null
                var monitor: DittoNetworkMonitor? = null
                try {
                    calls.invoke {
                        admit {
                            engine = DittoPluginEngine.forSdk(context, provisioning, PrivateGroups.forApp(context))
                        }
                    }
                    val active = checkNotNull(engine)
                    calls.invoke { admit { active.initializeTransport(uid) } }
                    val aware = context.packageManager.hasSystemFeature(
                        android.content.pm.PackageManager.FEATURE_WIFI_AWARE,
                    )
                    val network = DittoNetworkMonitor(context) { wifi, internet ->
                        try {
                            calls.invoke { admit { active.updateNetwork(aware, wifi, internet) } }
                        } catch (error: Exception) {
                            failed()
                            throw error
                        }
                    }
                    monitor = network
                    network.start()
                    calls.invoke { admit { active.runtime.startSync() } }
                    network.requireHealthy()
                    object : PluginOnlyEngine {
                        override fun publish(xml: String, valid: () -> Boolean) {
                            calls.invoke { admit { active.publish(xml, valid) } }
                        }

                        override fun close() {
                            try {
                                network.close()
                                try {
                                    calls.invoke { active.runtime.stopSync() }
                                } finally {
                                    calls.invoke { active.runtime.close() }
                                }
                            } finally {
                                calls.shutdown()
                            }
                        }
                    }
                } catch (error: Exception) {
                    try {
                        monitor?.close()
                        engine?.let { active -> calls.invoke { active.runtime.close() } }
                    } catch (closeError: Exception) {
                        error.addSuppressed(closeError)
                    }

                    calls.shutdown()
                    throw error
                }

            })
        }
    }
}
