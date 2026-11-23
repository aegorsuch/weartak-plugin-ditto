// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import android.content.Context
import android.content.pm.PackageManager
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeInstanceFactory
import com.weartak.plugin.ditto.lifecycle.DittoPluginEngine
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.ditto.lifecycle.configureDittoInstance
import com.weartak.plugin.ditto.lifecycle.DittoNetworkMonitor
import com.weartak.plugin.ditto.lifecycle.DittoBleSession
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.lifecycle.DittoSdkRuntimeHandle

internal interface OfflinePointHydrationHandle {
    fun hydrateOffline(action: (DittoPointWriter) -> Boolean): Boolean
}

internal class SdkGuardedRuntimeFactory private constructor(
    private val create: (BoundedSdkCalls, PreparedRuntime) -> SdkGuardedRuntimeHandle,
    private val timeoutMillis: Long = SDK_CALL_TIMEOUT_MILLIS,
) : GuardedRuntimeFactory {
    constructor(factory: DittoRuntimeInstanceFactory, timeoutMillis: Long = SDK_CALL_TIMEOUT_MILLIS) :
        this({ calls, _ -> SdkGuardedRuntimeHandle(factory.create(), calls) }, timeoutMillis)

    override fun open(prepared: PreparedRuntime): GuardedRuntimeHandle {
        val calls = BoundedSdkCalls(timeoutMillis)
        return try {
            calls.invoke { create(calls, prepared) }
        } catch (error: Exception) {
            calls.shutdown()
            throw error
        }
    }

    companion object {
        fun forEngine(create: () -> DittoPluginEngine): SdkGuardedRuntimeFactory =
            SdkGuardedRuntimeFactory({ calls, _ -> SdkGuardedRuntimeHandle(create(), calls) })

        /** No native work runs until the returned factory is invoked by admitted cutover startup. */
        fun forCutoverEngine(
            context: Context,
            uid: String,
            valid: () -> Boolean,
            nativeAdmission: ((() -> Unit) -> Unit),
        ): (DittoSharedKeyProvisioning) -> GuardedRuntimeHandle = { provisioning ->
            val calls = BoundedSdkCalls(SDK_CALL_TIMEOUT_MILLIS)
            var monitor: DittoNetworkMonitor? = null
            try {
                val engine = configureDittoInstance(
                    create = {
                        check(valid()) { "Cutover session unavailable" }
                        DittoPluginEngine.forSdk(context, provisioning, PrivateGroups.forApp(context))
                    },
                    configure = {
                        check(valid()) { "Cutover session unavailable" }
                        it.initializeTransport(uid)
                        val aware = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
                        lateinit var network: DittoNetworkMonitor
                        val configured = it
                        val ble = DittoBleSession.forEngine(context, configured) { enabled ->
                            calls.invoke {
                                if (!network.isClosed()) {
                                    nativeAdmission {
                                        check(valid()) { "Cutover session unavailable" }
                                        if (!network.isClosed()) configured.setBluetoothLe(enabled)
                                    }
                                }
                            }
                        }
                        network = DittoNetworkMonitor(context.applicationContext, ble = ble) { wifi, internet ->
                            calls.invoke {
                                if (!network.isClosed()) {
                                    nativeAdmission {
                                        check(valid()) { "Cutover session unavailable" }
                                        if (!network.isClosed()) it.updateNetwork(aware, wifi, internet)
                                    }
                                }
                            }
                        }
                        monitor = network
                    },
                    close = { it.runtime.close() },
                )
                SdkGuardedRuntimeHandle(engine, calls, monitor, nativeAdmission, cutoverReadiness = true)
            } catch (error: Exception) {
                monitor?.close()
                calls.shutdown()
                throw error
            }
        }

        fun forProvisionedEngine(
            context: Context,
            create: (DittoSharedKeyProvisioning) -> DittoPluginEngine,
        ): SdkGuardedRuntimeFactory =
            SdkGuardedRuntimeFactory({ calls, prepared ->
                val inputs = prepared as? CommunityControlCandidate.Inputs
                    ?: throw IllegalArgumentException("Community runtime inputs required")
                lateinit var monitor: DittoNetworkMonitor
                lateinit var engine: DittoPluginEngine
                inputs.withNativeAdmission {
                    engine = configureDittoInstance(
                        create = {
                            check(inputs.validForNative()) { "Community lease no longer valid" }
                            create(inputs.provisioning)
                        },
                        configure = {
                            check(inputs.validForNative()) { "Community lease no longer valid" }
                            it.initializeTransport(inputs.uid)
                            val aware = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
                            val configured = it
                            val ble = DittoBleSession.forEngine(context, configured) { enabled ->
                                calls.invoke {
                                    if (!monitor.isClosed()) {
                                        inputs.withNativeAdmission {
                                            if (!monitor.isClosed()) configured.setBluetoothLe(enabled)
                                        }
                                    }
                                }
                            }
                            monitor = DittoNetworkMonitor(context.applicationContext, ble = ble) { wifi, internet ->
                                calls.invoke {
                                    if (!monitor.isClosed()) {
                                        inputs.withNativeAdmission {
                                            if (!monitor.isClosed()) it.updateNetwork(aware, wifi, internet)
                                        }
                                    }
                                }
                            }
                        },
                        close = { it.runtime.close() },
                    )
                }
                SdkGuardedRuntimeHandle(engine, calls, monitor, inputs::withNativeAdmission)
            })
    }
}

// Local sync activity does not prove delivery or that native transport workers have stopped.
internal class SdkGuardedRuntimeHandle(
    private val handle: DittoRuntimeHandle,
    private val calls: BoundedSdkCalls = BoundedSdkCalls(SDK_CALL_TIMEOUT_MILLIS),
    private val engine: DittoPluginEngine? = null,
    private val monitor: DittoNetworkMonitor? = null,
    private val nativeAdmission: ((() -> Unit) -> Unit)? = null,
    private val cutoverReadiness: Boolean = false,
) : GuardedPliRuntimeHandle, OfflinePointHydrationHandle {
    constructor(
        engine: DittoPluginEngine,
        calls: BoundedSdkCalls = BoundedSdkCalls(SDK_CALL_TIMEOUT_MILLIS),
        monitor: DittoNetworkMonitor? = null,
        nativeAdmission: ((() -> Unit) -> Unit)? = null,
        cutoverReadiness: Boolean = false,
    ) : this(engine.runtime, calls, engine, monitor, nativeAdmission, cutoverReadiness)

    override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
        val composed = engine ?: return false
        admit { composed.publish(xml, leaseValid) }
        return true
    }

    override fun start(): Boolean {
        monitor?.start()
        calls.invoke { admit { handle.startSync() } }
        monitor?.requireHealthy()
        return locallyReady()
    }

    override fun locallyReady(): Boolean {
        if (!cutoverReadiness || engine == null || monitor == null || nativeAdmission == null ||
            !engine.transportInitialized()) return false
        var active = false
        calls.invoke { admit { active = handle.isSyncActive() } }
        return active && monitor.isRunningHealthy()
    }

    override fun hydrateOffline(action: (DittoPointWriter) -> Boolean): Boolean {
        check(cutoverReadiness && engine != null && nativeAdmission != null && engine.transportInitialized()) {
            "Point hydration runtime unavailable"
        }
        val sdk = (handle as? DittoSdkRuntimeHandle)?.ditto
            ?: throw IllegalStateException("Point hydration SDK unavailable")
        var complete = false
        calls.invoke {
            admit {
                check(!handle.isSyncActive()) { "Point hydration requires offline sync" }
                complete = action(DittoPointWriter.forSdk(sdk))
                check(!handle.isSyncActive()) { "Point hydration sync became active" }
            }
        }
        return complete
    }

    override fun stopWorkersAndJoin(): Boolean {
        withMonitorClosed {
            calls.invoke { handle.stopSync() }
            monitor?.requireHealthy()
        }
        Log.w(TAG, "SDK stop returned without worker termination proof")
        return false
    }

    override fun close(): Boolean {
        try {
            withMonitorClosed { calls.invoke { handle.close() } }
        } finally {
            calls.shutdown()
        }
        val monitorDrained = monitor?.awaitClosed() ?: true
        val callsDrained = calls.awaitClosed()
        return monitorDrained && callsDrained
    }

    private fun withMonitorClosed(operation: () -> Unit) {
        monitor?.close()
        operation()
    }

    private fun admit(operation: () -> Unit) {
        val admission = nativeAdmission
        if (admission == null) operation() else admission(operation)
    }

    private companion object {
        const val TAG = "SdkGuardedRuntime"
    }
}

private const val SDK_CALL_TIMEOUT_MILLIS = 5_000L
