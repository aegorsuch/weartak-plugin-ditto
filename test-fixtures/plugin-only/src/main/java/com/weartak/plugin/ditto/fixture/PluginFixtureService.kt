// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.fixture

import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import com.weartak.plugin.ditto.PluginOnlyPliTransport
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.document.TrackWriteReceipt
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.v2.aidl.IWearTakPluginHostControlV2
import com.weartak.plugin.sdk.v3.aidl.IWearTakPluginHostControlV3
import java.util.concurrent.Executors
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult

private const val HOST = "com.aitech.weartak_civ.dev"
private const val PLUGIN = "com.weartak.plugin.ditto"
private const val UID = "synthetic-watch"
private const val ACTION = "com.weartak.plugin.ditto.fixture.PLUGIN"
private const val SUBMITTED = "com.weartak.plugin.ditto.fixture.submitted"

class PluginFixtureService : Service() {
    private lateinit var fixture: PluginFixture

    override fun onCreate() {
        super.onCreate()
        check(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE == "goldfish" || Build.HARDWARE == "ranchu") { "Emulator required" }
        fixture = PluginFixture(::trusted)
    }

    private fun trusted(uid: Int): Boolean {
        val pm = packageManager
        val packages = pm.getPackagesForUid(uid)?.toSet() ?: return false
        if (uid == applicationInfo.uid || HOST !in packages ||
            packages.any { it != HOST && it != "$HOST.test" }
        ) return false
        return try {
            val host = pm.getApplicationInfo(HOST, 0)
            host.uid == uid && host.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                pm.checkSignatures(packageName, HOST) == PackageManager.SIGNATURE_MATCH &&
                ("$HOST.test" !in packages ||
                    (pm.getApplicationInfo("$HOST.test", 0).flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                        pm.checkSignatures(packageName, "$HOST.test") == PackageManager.SIGNATURE_MATCH))
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = if (intent?.action == ACTION) fixture.binder else null

    override fun onDestroy() {
        fixture.close()
        super.onDestroy()
    }
}

internal class PluginFixture(private val trusted: (Int) -> Boolean) : AutoCloseable {
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor()
    private var hostUid: Int? = null
    private var host: IPluginTransportHostV1? = null
    private var transport: PluginOnlyPliTransport? = null
    private var attempted = false
    private var closed = false
    private var state = "unavailable"
    private var submissions = 0
    private val metadata = DittoPliTransport.Metadata("synthetic-peer", "synthetic-sdk", "Tsynthetic")
    private val groups = PrivateGroups.open(object : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }, SecretKeySpec(ByteArray(32) { 1 }, "AES"))
    private val writer = DittoTrackWriter(groups) { document ->
        val id = DittoDocumentId(checkNotNull(document["_id"]))
        synchronized(lock) { submissions++ }
        TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
    }

    private fun requireHost() {
        val uid = Binder.getCallingUid()
        if (!trusted(uid) || synchronized(lock) { closed || (hostUid != null && hostUid != uid) }) {
            throw SecurityException("Synthetic host not authorized")
        }
    }

    private fun initialize(init: PluginInitParcel?, control: IWearTakPluginControl?) {
        requireHost()
        val uid = Binder.getCallingUid()
        require(init != null && init.hostPackageName == HOST && init.hostUid == uid &&
            init.pluginIdExpected == PLUGIN && control != null)
        val extras = init.hostExtras
        require(extras.getInt("com.weartak.plugin.ditto.pluginOnly.version", 0) == 1 &&
            extras.getInt(CommunityIdentityContract.EXTRA_VERSION, 0) == CommunityIdentityContract.VERSION &&
            extras.getBinder(CommunityIdentityContract.EXTRA_CONTROL) != null &&
            extras.getInt(TransportContract.EXTRA_VERSION, 0) == TransportContract.VERSION)
        val transportHost = checkNotNull(IPluginTransportHostV1.Stub.asInterface(
            checkNotNull(extras.getBinder(TransportContract.EXTRA_CONTROL)),
        ))
        synchronized(lock) {
            check(!closed && !attempted && host == null)
            hostUid = uid
            host = transportHost
        }
    }

    private fun start() {
        requireHost()
        val selected = synchronized(lock) {
            check(!closed && !attempted)
            attempted = true
            state = "starting"
            checkNotNull(host) to checkNotNull(hostUid)
        }
        executor.execute {
            var created: PluginOnlyPliTransport? = null
            try {
                val pli = PluginOnlyPliTransport(
                    selected.first, selected.second, { trusted(selected.second) },
                    { synchronized(lock) { !closed && host === selected.first && selected.first.asBinder().isBinderAlive } },
                    { xml, valid ->
                        val parsed = DittoPliTransport.parse(xml, metadata)
                        require(parsed.deviceUid == UID && parsed.latitude == 0.0 && parsed.longitude == 0.0)
                        writer.publish(xml, metadata, UID, valid)
                    },
                    { invalidate() },
                )
                created = pli
                synchronized(lock) {
                    check(!closed && host === selected.first)
                    transport = pli
                }
                pli.register()
                synchronized(lock) {
                    check(!closed && transport === pli)
                    state = "registered"
                }
                created = null
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                Log.w("DittoFixture", "Synthetic registration failed")
                invalidate()
                created?.close()
            }
        }
    }

    private fun invalidate() {
        val old = synchronized(lock) {
            host = null
            state = "unavailable"
            transport.also { transport = null }
        }
        old?.close()
    }

    val binder = object : IWearTakPlugin.Stub() {
        override fun getPluginInfo(): PluginInfoParcel {
            requireHost()
            return PluginInfoParcel(pluginId = PLUGIN, displayName = "Synthetic Ditto fixture",
                versionName = "fixture", packageName = PLUGIN, description = "Synthetic only")
        }
        override fun getCapabilities(): PluginCapabilitiesParcel { requireHost(); return PluginCapabilitiesParcel() }
        override fun getApiVersion(): Int { requireHost(); return com.weartak.plugin.sdk.WearTakPluginContract.CONTRACT_API_VERSION }
        override fun getStatus(): PluginStatusParcel {
            requireHost()
            return synchronized(lock) {
                PluginStatusParcel(PluginLifecycleState.BOUND, state, 0, Bundle().apply {
                    putInt(SUBMITTED, submissions)
                })
            }
        }
        override fun initializePlugin(init: PluginInitParcel?, control: IWearTakPluginControl?) = initialize(init, control)
        override fun initializePluginV2(init: PluginInitParcel?, control: IWearTakPluginControl?, controlV2: IWearTakPluginHostControlV2?) = initialize(init, control)
        override fun initializePluginV3(init: PluginInitParcel?, control: IWearTakPluginControl?, controlV2: IWearTakPluginHostControlV2?, controlV3: IWearTakPluginHostControlV3?) = initialize(init, control)
        override fun startPlugin() = start()
        override fun stopPlugin() { requireHost(); invalidate() }
        override fun shutdownPlugin() { requireHost(); invalidate() }
        private fun unsupported(): Nothing { requireHost(); throw UnsupportedOperationException("Synthetic fixture method unavailable") }
        override fun registerHostCallback(callback: IWearTakHostCallback?) = unsupported()
        override fun unregisterHostCallback(callback: IWearTakHostCallback?) = unsupported()
        override fun getSettingsSchema(): SettingsSchemaParcel = unsupported()
        override fun getSettingsValues(): Bundle = unsupported()
        override fun applySettings(settings: Bundle?) = unsupported()
        override fun applySettingsWithResult(settings: Bundle?, requestId: Int): SettingsApplyResultParcel = unsupported()
        override fun onHostSettingsChanged(settings: HostSettingsParcel?) = unsupported()
        override fun getMainUiSchema(): PluginMainUiSchemaParcel = unsupported()
        override fun getMainUiState(): Bundle = unsupported()
        override fun invokeMainUiAction(action: String?, args: Bundle?) = unsupported()
    }

    override fun close() {
        synchronized(lock) { closed = true }
        invalidate()
        executor.shutdown()
    }
}
