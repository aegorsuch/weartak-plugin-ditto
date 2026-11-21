// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.Context
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.document.TrackWriteReceipt
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.community.v1.ICommunityIdentityControlV1
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.DeflaterOutputStream
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class PluginOnlyStartupTest {
    private class Transport : IPluginTransportHostV1.Stub() {
        lateinit var callback: IPluginTransportCallbackV1
        val deliveries = LinkedBlockingQueue<TransportDeliveryParcel>()
        var beforeRegisterReturns: () -> Unit = {}
        var unregister: () -> TransportResultParcel = { TransportResultParcel(TransportResultCode.ACCEPTED) }
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(capabilities: TransportCapabilitiesParcel?, callback: IPluginTransportCallbackV1?): TransportResultParcel {
            this.callback = checkNotNull(callback)
            beforeRegisterReturns()
            return TransportResultParcel(TransportResultCode.ACCEPTED, "synthetic-session", null)
        }
        override fun unregisterTransport(sessionId: String?) = unregister()
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?) =
            TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?): TransportResultParcel {
            deliveries.add(checkNotNull(delivery))
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }

    private fun engine(close: () -> Unit = {}) = object : PluginOnlyEngine {
        override fun publish(xml: String, valid: () -> Boolean) = Unit
        override fun close() = close()
    }

    private class Identity : ICommunityIdentityControlV1.Stub() {
        var reads = 0
        var beforeRead: () -> Unit = {}
        override fun getVersion() = CommunityIdentityContract.VERSION
        override fun readCommunityIdentity(): Bundle {
            reads++
            beforeRead()
            val json = """{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"synthetic","e":4102444800000}"""
            val bytes = ByteArrayOutputStream()
            DeflaterOutputStream(bytes).use { it.write(json.toByteArray()) }
            return Bundle().apply {
                putString(CommunityIdentityContract.KEY_STATUS, CommunityIdentityContract.OK)
                putString(CommunityIdentityContract.KEY_IDENTITY, Base64.getUrlEncoder().encodeToString(bytes.toByteArray()))
            }
        }
    }

    private class Control : IWearTakPluginControl.Stub() {
        var reads = 0
        override fun getDeviceStatus(): DeviceStatusParcel {
            reads++
            return DeviceStatusParcel(false, "identity", Bundle().apply {
                putString(DeviceStatusContract.KEY_TAK_UID, "synthetic-watch")
            })
        }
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

    private fun extras(identity: Identity, version: Int = 1, transport: Transport = Transport()) = Bundle().apply {
        putInt(PluginOnlyStartup.PLUGIN_ONLY_VERSION, version)
        putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
        putBinder(CommunityIdentityContract.EXTRA_CONTROL, identity)
        putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
        putBinder(TransportContract.EXTRA_CONTROL, transport)
    }

    @Test
    fun `disabled untrusted and undeclared hosts never read identity`() {
        for ((enabled, trusted, version) in listOf(
            Triple(false, true, 1), Triple(true, false, 1), Triple(true, true, 0),
        )) {
            val identity = Identity()
            val control = Control()
            val startup = PluginOnlyStartup({ enabled }, { _, _ -> trusted }, FakeRecoveryFence(), { _, _, _, _ ->
                fail("Engine must remain inactive")
                engine()
            })
            try {
                startup.initialize(123, "host", extras(identity, version), control)
                startup.start()
                assertEquals(0, identity.reads)
                assertEquals(0, control.reads)
                assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            } finally {
                startup.close()
            }
        }
    }

    @Test
    fun `authenticated synthetic controls feed direct engine without claiming ready`() {
        val identity = Identity()
        val control = Control()
        val started = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val startup = PluginOnlyStartup({ true }, { uid, pkg -> uid == 123 && pkg == "host" },
            FakeRecoveryFence(), { provisioning, uid, admit, _ ->
                assertEquals("synthetic-watch", uid)
                provisioning.applyOfflineLicense(System.currentTimeMillis()) { assertEquals("synthetic", it) }
                admit { started.countDown() }
                engine {
                    assertTrue(allowCleanup.await(5, TimeUnit.SECONDS))
                    cleaned.countDown()
                }
            })
        try {
            startup.initialize(123, "host", extras(identity), control)
            startup.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            startup.invalidate()
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            allowCleanup.countDown()
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
            assertEquals(1, identity.reads)
            assertEquals(1, control.reads)
        } finally {
            allowCleanup.countDown()
            startup.close()
        }
    }

    @Test
    fun `revocation while identity read is pending prevents native admission`() {
        val identity = Identity()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        identity.beforeRead = {
            entered.countDown()
            assertTrue(proceed.await(5, TimeUnit.SECONDS))
        }
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            fail("Revoked connection reached native startup")
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(identity), control)
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startup.invalidate()
            proceed.countDown()
            startup.close()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(0, control.reads)
        } finally {
            proceed.countDown()
            startup.close()
        }
    }

    @Test
    fun `timed out identity read fences late response`() {
        val identity = Identity()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val released = CountDownLatch(1)
        identity.beforeRead = {
            entered.countDown()
            assertTrue(proceed.await(5, TimeUnit.SECONDS))
            released.countDown()
        }
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            fail("Timed-out identity reached native startup")
            engine()
        }, executor, 50)
        try {
            startup.initialize(123, "host", extras(identity), control)
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            proceed.countDown()
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertEquals(0, control.reads)
        } finally {
            proceed.countDown()
            startup.close()
        }
    }

    @Test
    fun `missing clean recovery state prevents identity reads`() {
        val identity = Identity()
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(false), { _, _, _, _ ->
            fail("Engine must remain inactive")
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(identity), control)
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(0, identity.reads)
            assertEquals(0, control.reads)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            startup.close()
        }
    }

    @Test
    fun `revocation fences later native work without waiting for admitted work`() {
        val identity = Identity()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var laterAdmission = false
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit {
                entered.countDown()
                assertTrue(proceed.await(5, TimeUnit.SECONDS))
            }
            admit { laterAdmission = true }
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(identity), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startup.invalidate()
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            proceed.countDown()
            startup.close()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertFalse(laterAdmission)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
        } finally {
            proceed.countDown()
            startup.close()
        }
    }

    @Test
    fun `revocation does not wait for blocked recovery write`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val fence = object : RecoveryFence {
            override fun canBegin() = true
            override fun markDirty(): Boolean {
                entered.countDown()
                assertTrue(proceed.await(5, TimeUnit.SECONDS))
                return true
            }
            override fun isCurrentAttemptDirty() = true
            override fun markCleanAfterLocalShutdown() = false
        }
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, _, _ ->
            fail("Revoked connection reached native startup")
            engine()
        }, executor)
        val revokeExecutor = Executors.newSingleThreadExecutor()
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            revokeExecutor.submit { startup.invalidate() }.get(5, TimeUnit.SECONDS)
            proceed.countDown()
            startup.close()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            proceed.countDown()
            startup.close()
            revokeExecutor.shutdown()
        }
    }

    @Test
    fun `direct startup fences legacy lease acquisition through shared recovery state`() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("plugin-only-shared-fence-test", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val fence = DurableRecoveryFence(prefs)
        val legacy = GuardedRuntime(GuardedRuntimeFactory { error("Unexpected open") },
            RuntimeProvisioning { UnspecifiedRuntimeInputs }, fence)
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit { entered.countDown() }
            engine()
        }, executor)
        try {
            assertTrue(legacy.canAcquireLease())
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(legacy.canAcquireLease())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `runtime failure fences further admission and retains uncertainty`() {
        val executor = Executors.newSingleThreadExecutor()
        val cleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        lateinit var failed: () -> Unit
        lateinit var admit: (() -> Unit) -> Unit
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, gate, onFailure ->
            admit = gate
            failed = onFailure
            admit {}
            engine {
                assertTrue(allowCleanup.await(5, TimeUnit.SECONDS))
                cleaned.countDown()
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            failed()
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertThrows(IllegalStateException::class.java) { admit { fail("Unexpected native admission") } }
            allowCleanup.countDown()
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        } finally {
            allowCleanup.countDown()
            startup.close()
        }
    }

    @Test
    fun `recovery remains dirty until transport drains and engine closes`() {
        val executor = Executors.newSingleThreadExecutor()
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("direct-cleanup-persistence-test", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().putString("runtime_ownership_state", "clean").commit())
        val fence = DurableRecoveryFence(prefs)
        val unregistering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val host = Transport().apply {
            unregister = {
                unregistering.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                TransportResultParcel(TransportResultCode.ACCEPTED)
            }
        }
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine { closed.countDown() }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.invalidate()
            assertTrue(unregistering.await(5, TimeUnit.SECONDS))
            assertFalse(fence.canBegin())
            assertFalse(DurableRecoveryFence(prefs).canBegin())
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertEquals(1L, closed.count)
            release.countDown()
            executor.submit {}.get(10, TimeUnit.SECONDS)
            assertEquals(0L, closed.count)
            assertTrue(fence.canBegin())
            assertTrue(DurableRecoveryFence(prefs).canBegin())
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            release.countDown()
            startup.close()
        }
    }

    @Test
    fun `failed unregister or engine close keeps recovery dirty`() {
        for (failUnregister in listOf(true, false)) {
            val executor = Executors.newSingleThreadExecutor()
            val fence = FakeRecoveryFence()
            val host = Transport().apply {
                if (failUnregister) unregister = { TransportResultParcel(TransportResultCode.UNAVAILABLE) }
            }
            val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
                admit {}
                engine { if (!failUnregister) throw IllegalStateException("synthetic close failure") }
            }, executor)
            try {
                startup.initialize(123, "host", extras(Identity(), transport = host), Control())
                startup.start()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                startup.invalidate()
                executor.submit {}.get(10, TimeUnit.SECONDS)
                assertFalse(fence.canBegin())
                assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            } finally {
                startup.close()
            }
        }
    }

    @Test
    fun `transport drain timeout leaves fence dirty even after late unregister`() {
        val executor = Executors.newSingleThreadExecutor()
        val fence = FakeRecoveryFence()
        val unregistering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = Transport().apply {
            unregister = {
                unregistering.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                TransportResultParcel(TransportResultCode.ACCEPTED)
            }
        }
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine()
        }, executor, 1_000)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.invalidate()
            assertTrue(unregistering.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(fence.canBegin())
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            release.countDown()
            assertFalse(fence.canBegin())
        } finally {
            release.countDown()
            startup.close()
        }
    }

    @Test
    fun `revocation fences in flight host publication before recovery`() {
        val executor = Executors.newSingleThreadExecutor()
        val fence = FakeRecoveryFence()
        val host = Transport()
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) {
                    publishing.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    check(valid())
                }
                override fun close() = Unit
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            ShadowBinder.setCallingUid(123)
            val request = TransportSendRequestParcel(
                "synthetic-session", PluginOnlyPliTransport.CHANNEL,
                TransportMessageParcel("in-flight", TransportPayloadKind.COT_XML_UTF8,
                    "<event/>".toByteArray(), "synthetic-watch"),
                System.currentTimeMillis() + 60_000,
            )
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request).code)
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            startup.invalidate()
            assertFalse(fence.canBegin())
            release.countDown()
            executor.submit {}.get(10, TimeUnit.SECONDS)
            assertNull(host.deliveries.poll())
            assertFalse(fence.canBegin())
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
        } finally {
            release.countDown()
            startup.close()
            ShadowBinder.reset()
        }
    }

    @Test
    fun `registration timeout fences late response and leaves runtime uncertain`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val host = Transport().apply {
            beforeRegisterReturns = {
                entered.countDown()
                try {
                    check(release.await(15, TimeUnit.SECONDS))
                } finally {
                    finished.countDown()
                }
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        val fence = FakeRecoveryFence()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(10, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertFalse(fence.canBegin())
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            ShadowBinder.setCallingUid(123)
            val request = TransportSendRequestParcel(
                "synthetic-session", PluginOnlyPliTransport.CHANNEL,
                TransportMessageParcel("late", com.weartak.plugin.sdk.transport.TransportPayloadKind.COT_XML_UTF8,
                    "<event/>".toByteArray(), "synthetic-watch"),
                System.currentTimeMillis() + 60_000,
            )
            assertNotEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request).code)
        } finally {
            release.countDown()
            startup.close()
            ShadowBinder.reset()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `authenticated plugin lifecycle starts and fences direct path`() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val signature = Signature("010203")
        pm.getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(signature)
        pm.addPackage(PackageInfo().apply {
            packageName = "host"
            applicationInfo = ApplicationInfo().apply { packageName = "host"; uid = 123 }
            signatures = arrayOf(signature)
            requestedPermissions = arrayOf(WearTakPluginContract.PERMISSION_BIND_PLUGIN)
            requestedPermissionsFlags = intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED)
        })
        pm.setPackagesForUid(123, "host")
        ShadowBinder.setCallingUid(123)
        val started = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { uid, pkg -> uid == 123 && pkg == "host" },
            FakeRecoveryFence(), { _, _, admit, _ ->
                admit { started.countDown() }
                engine {
                    assertTrue(allowCleanup.await(5, TimeUnit.SECONDS))
                    cleaned.countDown()
                }
            }, executor)
        val lifecycle = PluginLifecycleMachine().apply { dispatch(PluginLifecycleEvent.BIND_ATTACHED) }
        val binder = DittoPluginBinder(app, lifecycle, pluginOnly = startup)
        try {
            val init = PluginInitParcel("host", 123, BuildConfig.APPLICATION_ID, extras(Identity()))
            binder.initializePluginV2(init, Control(), null)
            binder.startPlugin()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals("Ditto start returned; network readiness unverified", binder.status.message)
            binder.stopPlugin()
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertEquals("Ditto runtime state uncertain", binder.status.message)
            allowCleanup.countDown()
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        } finally {
            allowCleanup.countDown()
            binder.close()
            ShadowBinder.reset()
        }
    }

    @Test
    fun `synthetic host PLI reaches actual track writer through direct lifecycle`() {
        val host = Transport()
        val documents = LinkedBlockingQueue<Map<String, Any?>>()
        val blob = object : GroupBlobStore {
            override fun read(): ByteArray? = null
            override fun write(bytes: ByteArray) = Unit
        }
        val groups = PrivateGroups.open(blob, SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val writer = DittoTrackWriter(groups) { document ->
            documents.add(document)
            val id = DittoDocumentId(checkNotNull(document["_id"]))
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
        }
        val executor = Executors.newSingleThreadExecutor()
        val startup = PluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, uid, admit, _ ->
            admit {}
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) {
                    admit { writer.publish(xml, DittoPliTransport.Metadata("synthetic-peer", "test", "watch"), uid, valid) }
                }
                override fun close() = Unit
            }
        }, executor)
        val xml = "<event version='2.0' uid='synthetic-watch' type='a-f-G-U-C' time='2023-11-14T22:13:20Z' " +
            "start='2023-11-14T22:13:20Z' stale='2023-11-14T22:14:20Z' how='m-g' access='Undefined'>" +
            "<point lat='0.0' lon='0.0' hae='100.0' ce='5.0' le='7.0'/>" +
            "<detail><contact callsign='TEST'/><uid Droid='synthetic-watch'/><track speed='0.0'/>" +
            "<weartak_location timeMillis='1699999995000'/></detail></event>"
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            ShadowBinder.setCallingUid(123)
            val message = TransportMessageParcel(
                "synthetic-pli", com.weartak.plugin.sdk.transport.TransportPayloadKind.COT_XML_UTF8,
                xml.toByteArray(), "synthetic-watch",
            )
            val request = TransportSendRequestParcel(
                "synthetic-session", PluginOnlyPliTransport.CHANNEL, message, System.currentTimeMillis() + 60_000,
            )
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request).code)
            val document = documents.poll(5, TimeUnit.SECONDS)
            assertNotNull(document)
            assertEquals("synthetic-watch", document["_id"])
            val delivery = host.deliveries.poll(5, TimeUnit.SECONDS)
            assertNotNull(delivery)
            assertEquals(com.weartak.plugin.sdk.transport.TransportDeliveryStage.CHANNEL_SUBMITTED, delivery.stage)
        } finally {
            startup.close()
            ShadowBinder.reset()
        }
    }
}
