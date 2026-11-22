// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.fixture

import android.os.Binder
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class PluginFixtureTest {
    private class Host : IPluginTransportHostV1.Stub() {
        lateinit var callback: IPluginTransportCallbackV1
        val deliveries = LinkedBlockingQueue<TransportDeliveryParcel>()
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(capabilities: TransportCapabilitiesParcel, callback: IPluginTransportCallbackV1): TransportResultParcel {
            this.callback = callback
            return TransportResultParcel(TransportResultCode.ACCEPTED, "session", null)
        }
        override fun unregisterTransport(sessionId: String?) = TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?) =
            TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel): TransportResultParcel {
            deliveries.add(delivery)
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }

    private val control = object : IWearTakPluginControl.Stub() {
        override fun getDeviceStatus(): DeviceStatusParcel? = null
        override fun requestCotDispatch(request: CotRequestParcel?) = Unit
        override fun requestAlert(request: AlertRequestParcel?) = Unit
        override fun requestToast(request: ToastRequestParcel?) = Unit
        override fun requestMarkerPublish(request: MarkerParcel?) = Unit
        override fun requestMarkerUpdate(request: MarkerParcel?) = Unit
        override fun requestMarkerClear(request: MarkerParcel?) = Unit
        override fun registerCepRules(a: String?, b: String?, c: String?) = Unit
        override fun unregisterCepRules(a: String?, b: String?) = Unit
        override fun applyCepRuleEvent(event: CepRuleEventParcel?) = Unit
        override fun isCotConnected() = false
        override fun getHostCapabilities(): HostCapabilitiesParcel? = null
        override fun getMapLayerControl(): IWearTakMapLayerControl? = null
    }

    @After fun reset() = ShadowBinder.reset()

    @Suppress("DEPRECATION")
    @Test
    fun `service requires debug host with matching signer and exclusive uid`() {
        ReflectionHelpers.setStaticField(Build::class.java, "HARDWARE", "ranchu")
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val signature = Signature("010203")
        pm.getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(signature)
        fun hostInfo(signer: Signature, debuggable: Boolean) = PackageInfo().apply {
            packageName = "com.aitech.weartak_civ.dev"
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.aitech.weartak_civ.dev"
                uid = 123
                flags = if (debuggable) ApplicationInfo.FLAG_DEBUGGABLE else 0
            }
            signatures = arrayOf(signer)
        }
        pm.addPackage(hostInfo(signature, true))
        pm.setPackagesForUid(123, "com.aitech.weartak_civ.dev")
        val service = Robolectric.buildService(PluginFixtureService::class.java).create()
        try {
            val binder = com.weartak.plugin.sdk.aidl.IWearTakPlugin.Stub.asInterface(
                service.get().onBind(Intent("com.weartak.plugin.ditto.fixture.PLUGIN")),
            )
            ShadowBinder.setCallingUid(123)
            assertEquals("unavailable", binder.status.message)
            pm.setPackagesForUid(123, "com.aitech.weartak_civ.dev", "other")
            assertThrows(SecurityException::class.java) { binder.status }
            pm.setPackagesForUid(123, "com.aitech.weartak_civ.dev")
            pm.addPackage(hostInfo(Signature("040506"), true))
            assertThrows(SecurityException::class.java) { binder.status }
            pm.addPackage(hostInfo(signature, false))
            assertThrows(SecurityException::class.java) { binder.status }
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `lifecycle registers actual transport and reports synthetic local write`() {
        val fixture = PluginFixture { it == 123 }
        val host = Host()
        val extras = Bundle().apply {
            putInt("com.weartak.plugin.ditto.pluginOnly.version", 1)
            putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
            putBinder(CommunityIdentityContract.EXTRA_CONTROL, Binder())
            putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
            putBinder(TransportContract.EXTRA_CONTROL, host)
        }
        val init = PluginInitParcel("com.aitech.weartak_civ.dev", 123, "com.weartak.plugin.ditto", extras)
        try {
            ShadowBinder.setCallingUid(456)
            assertThrows(SecurityException::class.java) { fixture.binder.initializePluginV2(init, control, null) }
            ShadowBinder.setCallingUid(123)
            fixture.binder.initializePluginV2(init, control, null)
            fixture.binder.startPlugin()
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (fixture.binder.status.message == "starting" && System.nanoTime() < limit) Thread.sleep(10)
            assertEquals("registered", fixture.binder.status.message)
            val xml = "<event version='2.0' uid='synthetic-watch' type='a-f-G-U-C' time='2023-11-14T22:13:20Z' " +
                "start='2023-11-14T22:13:20Z' stale='2023-11-14T22:14:20Z' how='m-g' access='Undefined'>" +
                "<point lat='0.0' lon='0.0' hae='100.0' ce='5.0' le='7.0'/>" +
                "<detail><contact callsign='TEST'/><uid Droid='synthetic-watch'/><track speed='0.0'/>" +
                "<weartak_location timeMillis='1699999995000'/></detail></event>"
            val request = TransportSendRequestParcel("session", "ditto-pli-v1",
                TransportMessageParcel("test", TransportPayloadKind.COT_XML_UTF8, xml.toByteArray(), "synthetic-watch"),
                System.currentTimeMillis() + 60_000)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request).code)
            assertEquals(TransportDeliveryStage.CHANNEL_SUBMITTED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
            assertEquals(1, fixture.binder.status.extras.getInt("com.weartak.plugin.ditto.fixture.submitted"))
            fixture.binder.stopPlugin()
            assertEquals("unavailable", fixture.binder.status.message)
        } finally {
            fixture.close()
        }
    }
}
