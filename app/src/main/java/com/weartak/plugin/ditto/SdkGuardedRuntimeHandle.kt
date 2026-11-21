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
                            monitor = DittoNetworkMonitor(context.applicationContext) { wifi, internet ->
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

// SDK calls alone do not prove readiness or that native transport workers have stopped.
internal class SdkGuardedRuntimeHandle(
    private val handle: DittoRuntimeHandle,
    private val calls: BoundedSdkCalls = BoundedSdkCalls(SDK_CALL_TIMEOUT_MILLIS),
    private val engine: DittoPluginEngine? = null,
    private val monitor: DittoNetworkMonitor? = null,
    private val nativeAdmission: ((() -> Unit) -> Unit)? = null,
) : GuardedPliRuntimeHandle {
    constructor(
        engine: DittoPluginEngine,
        calls: BoundedSdkCalls = BoundedSdkCalls(SDK_CALL_TIMEOUT_MILLIS),
        monitor: DittoNetworkMonitor? = null,
        nativeAdmission: ((() -> Unit) -> Unit)? = null,
    ) : this(engine.runtime, calls, engine, monitor, nativeAdmission)

    override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
        val composed = engine ?: return false
        admit { composed.publish(xml, leaseValid) }
        return true
    }

    override fun start(): Boolean {
        monitor?.start()
        calls.invoke { admit { handle.startSync() } }
        monitor?.requireHealthy()
        Log.w(TAG, "SDK start returned without readiness proof")
        return false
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
        return try {
            withMonitorClosed { calls.invoke { handle.close() } }
            true
        } finally {
            calls.shutdown()
        }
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
