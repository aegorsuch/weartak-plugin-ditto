// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle
import android.os.ParcelFileDescriptor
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
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.community.v1.ICommunityIdentityControlV1
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.IPointEndpointV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.routestatus.RouteConnectionState
import com.weartak.plugin.sdk.routestatus.RouteStatusContract
import com.weartak.plugin.sdk.routestatus.RouteStatusResultCode
import com.weartak.plugin.sdk.routestatus.aidl.IPluginRouteStatusControlV1
import com.weartak.plugin.sdk.routestatus.model.PluginRouteStatusParcel
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.AbstractExecutorService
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
    private class Transport(private val events: MutableList<String>? = null) : IPluginTransportHostV1.Stub() {
        lateinit var callback: IPluginTransportCallbackV1
        val deliveries = LinkedBlockingQueue<TransportDeliveryParcel>()
        var beforeRegisterReturns: () -> Unit = {}
        var unregister: () -> TransportResultParcel = { TransportResultParcel(TransportResultCode.ACCEPTED) }
        private var registrationCount = 0
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(capabilities: TransportCapabilitiesParcel?, callback: IPluginTransportCallbackV1?): TransportResultParcel {
            events?.add("transport-register")
            this.callback = checkNotNull(callback)
            beforeRegisterReturns()
            registrationCount++
            val id = if (registrationCount == 1) "synthetic-session" else "synthetic-session-$registrationCount"
            return TransportResultParcel(TransportResultCode.ACCEPTED, id, null)
        }
        override fun unregisterTransport(sessionId: String?): TransportResultParcel {
            events?.add("transport-unregister")
            return unregister()
        }
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?) =
            TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?): TransportResultParcel {
            deliveries.add(checkNotNull(delivery))
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }

    private fun engine(proven: Boolean = true, close: () -> Unit = {}) = object : PluginOnlyEngine {
        override fun publish(xml: String, valid: () -> Boolean) = Unit
        override fun close() = close()
        override fun shutdownProven() = proven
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

    private class QueuedExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); tasks.addLast(command) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return tasks.toMutableList().also { tasks.clear() }
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private class Control : IWearTakPluginControl.Stub() {
        var reads = 0
        override fun getDeviceStatus(): DeviceStatusParcel {
            reads++
            return DeviceStatusParcel(true, "connected", Bundle().apply {
                putString(DeviceStatusContract.KEY_TAK_UID, "synthetic-watch")
                putInt("batteryPercent", 72)
                putString("callsign", "Watch")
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

    private class PointHost(private val events: MutableList<String>? = null) : IPointHostV1.Stub() {
        val registrations = mutableListOf<Pair<String?, IPointEndpointV1?>>()
        val registerResponses = mutableListOf<Int>()
        var registerResult = PointContractV1.REGISTERED
        var beforeRegisterReturns: () -> Unit = {}
        override fun register(sessionId: String?, endpoint: IPointEndpointV1?): Int {
            beforeRegisterReturns()
            registrations += sessionId to endpoint
            events?.add("point-register")
            return if (registerResponses.isEmpty()) registerResult else registerResponses.removeAt(0)
        }
        override fun apply(sessionId: String?, operation: PointOperationV1?, payload: android.os.ParcelFileDescriptor?) =
            error("Unexpected point apply")
    }

    private fun extras(
        identity: Identity,
        version: Int = 1,
        transport: Transport = Transport(),
        pointHost: PointHost = PointHost(),
    ) = Bundle().apply {
        putInt(PluginOnlyStartup.PLUGIN_ONLY_VERSION, version)
        putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
        putBinder(CommunityIdentityContract.EXTRA_CONTROL, identity)
        putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
        putBinder(TransportContract.EXTRA_CONTROL, transport)
        putInt(PointContractV1.EXTRA_VERSION, PointContractV1.VERSION)
        putBinder(PointContractV1.EXTRA_CONTROL, pointHost)
    }

    private fun testPdl(key: String = "synthetic-key") : String {
        val json = """{"v":2,"it":"SK","a":"synthetic-app","s":"$key","t":"synthetic-token","e":4102444800000}"""
        val bytes = ByteArrayOutputStream()
        DeflaterOutputStream(bytes).use { it.write(json.toByteArray()) }
        return Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
    }

    private class Storage : GroupBlobStore {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
    }

    private class RouteStatusControl : IPluginRouteStatusControlV1.Stub() {
        val reports = mutableListOf<PluginRouteStatusParcel>()
        val removals = mutableListOf<String>()
        override fun getContractVersion() = RouteStatusContract.CONTRACT_VERSION
        override fun reportRouteStatus(status: PluginRouteStatusParcel): Int {
            reports += status
            return RouteStatusResultCode.OK
        }
        override fun removeRoute(routeId: String): Int {
            removals += routeId
            return RouteStatusResultCode.OK
        }
        override fun clearRoutes() = RouteStatusResultCode.OK
    }

    private fun routeStatusInit(control: RouteStatusControl) =
        PluginInitParcel("host", 123, BuildConfig.APPLICATION_ID).copy(
            hostExtras = Bundle().apply {
                putBoolean(RouteStatusContract.EXTRA_CAPABILITY, true)
                putBinder(RouteStatusContract.EXTRA_CONTROL, control)
            },
        )

    private fun pluginOnlyStartup(
        enabled: () -> Boolean,
        trusted: (Int, String) -> Boolean,
        recovery: RecoveryFence?,
        startEngine: (DittoSharedKeyProvisioning, String, ((() -> Unit) -> Unit), () -> Unit) -> PluginOnlyEngine,
        executor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor(),
        readTimeoutMillis: Long = 5_000,
        communityIdentity: () -> String = ::testPdl,
        prepareStart: () -> Unit = {},
        processGate: PluginOnlyRuntimeGate = PluginOnlyRuntimeGate(),
        selectedRevision: () -> PdlIdentityRevision? = { null },
        isCurrentRevision: (PdlIdentityRevision) -> Boolean = { false },
    ) = PluginOnlyStartup(
        enabled, trusted, recovery, startEngine, executor, readTimeoutMillis, communityIdentity, prepareStart,
        processGate, selectedRevision, isCurrentRevision,
    )

    @Test
    fun `disabled untrusted and undeclared hosts never read identity`() {
        for ((enabled, trusted, version) in listOf(
            Triple(false, true, 1), Triple(true, false, 1), Triple(true, true, 0),
        )) {
            val identity = Identity()
            val control = Control()
            val executor = Executors.newSingleThreadExecutor()
            val startup = pluginOnlyStartup({ enabled }, { _, _ -> trusted }, FakeRecoveryFence(), { _, _, _, _ ->
                fail("Engine must remain inactive")
                engine()
            }, executor)
            try {
                startup.initialize(123, "host", extras(identity, version), control)
                startup.start()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                assertEquals(0, identity.reads)
                assertEquals(0, control.reads)
                assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            } finally {
                startup.close()
            }
        }
    }

    @Test
    fun `authenticated host binding is retained until standalone identity is configured`() {
        var configured = false
        val identity = Identity()
        val control = Control()
        val started = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup(
            { configured },
            { uid, pkg -> uid == 123 && pkg == "host" },
            FakeRecoveryFence(),
            { _, _, admit, _ ->
                admit { started.countDown() }
                engine()
            },
            executor,
        )
        try {
            startup.initialize(123, "host", extras(identity), control)
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            assertEquals(0, identity.reads)
            assertEquals(0, control.reads)

            configured = true
            startup.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (startup.state() == PluginOnlyStartup.State.STARTING && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(0, identity.reads)
            assertEquals(1, control.reads)
        } finally {
            startup.close()
        }
    }

    @Test
    fun `authenticated host and plugin PDL feed direct engine`() {
        val identity = Identity()
        val control = Control()
        val started = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val startup = pluginOnlyStartup({ true }, { uid, pkg -> uid == 123 && pkg == "host" },
            FakeRecoveryFence(), { provisioning, uid, admit, _ ->
                assertEquals("synthetic-watch", uid)
                provisioning.applyOfflineLicense(System.currentTimeMillis()) { assertEquals("synthetic-token", it) }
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
            startup.stop()
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            allowCleanup.countDown()
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
            assertEquals(0, identity.reads)
            assertEquals(1, control.reads)
        } finally {
            allowCleanup.countDown()
            startup.close()
        }
    }

    @Test
    fun `successful local stop permits same host restart`() {
        val executor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit { starts.incrementAndGet() }
            engine(proven = true) { closes.incrementAndGet() }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())

            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            assertEquals(1, closes.get())

            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(2, starts.get())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `retired generation cannot admit sdk work after same host restarts`() {
        val executor = Executors.newSingleThreadExecutor()
        val admissions = mutableListOf<((() -> Unit) -> Unit)>()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admissions.add(admit)
            admit {}
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(2, admissions.size)

            var effects = 0
            assertThrows(IllegalStateException::class.java) {
                admissions[0] { effects++ }
            }
            admissions[1] { effects++ }
            assertEquals(1, effects)
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `stale release cannot retire replacement and uncertain retirement stays poisoned`() {
        val gate = PluginOnlyRuntimeGate()
        val first = Any()
        val second = Any()
        assertTrue(gate.acquire(first, 50))
        gate.release(first, provenStopped = true)
        assertTrue(gate.acquire(second, 50))
        gate.release(first, provenStopped = true)
        assertFalse(gate.acquire(Any(), 50))
        gate.recordNativeAdmission(second)
        gate.release(second, provenStopped = false)
        assertThrows(IllegalStateException::class.java) { gate.recordNativeAdmission(second) }
        gate.release(second, provenStopped = true)
        assertFalse(gate.acquire(Any(), 50))
    }

    @Test
    fun `shutdown drains admitted sdk work before engine close`() {
        val executor = Executors.newSingleThreadExecutor()
        val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closed = CountDownLatch(1)
        lateinit var admit: (() -> Unit) -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, guard, _ ->
            admit = guard
            guard {}
            engine { closed.countDown() }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            val work = worker.submit {
                admit {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startup.stop()
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS))
            assertThrows(IllegalStateException::class.java) { admit {} }
            finish.countDown()
            work.get(5, TimeUnit.SECONDS)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(0, closed.count)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            finish.countDown()
            startup.close()
            worker.shutdownNow()
            worker.awaitTermination(5, TimeUnit.SECONDS)
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `undrained sdk work poisons runtime and skips engine close`() {
        val executor = Executors.newSingleThreadExecutor()
        val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val fences = java.util.concurrent.atomic.AtomicInteger()
        lateinit var admit: (() -> Unit) -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, guard, _ ->
            admit = guard
            guard {}
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) = Unit
                override fun close() { closes.incrementAndGet() }
                override fun shutdownProven() = true
                override fun fenceUncertain() { fences.incrementAndGet() }
            }
        }, executor, readTimeoutMillis = 1_000)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            val work = worker.submit {
                admit {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertEquals(0, closes.get())
            assertEquals(1, fences.get())
            finish.countDown()
            work.get(5, TimeUnit.SECONDS)
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
        } finally {
            finish.countDown()
            startup.close()
            worker.shutdownNow()
            worker.awaitTermination(5, TimeUnit.SECONDS)
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `stopped runtime reservation excludes active runtime and retains ownership during update`() {
        val executor = Executors.newSingleThreadExecutor()
        val updater = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val requesting = CountDownLatch(1)
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val gate = PluginOnlyRuntimeGate()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit { starts.incrementAndGet() }
            engine()
        }, executor, processGate = gate)
        try {
            assertNull(startup.tryWithProvenStoppedRuntime(50) { fail("Unbound runtime cannot admit a write") })
            assertThrows(IllegalStateException::class.java) {
                startup.withProvenStoppedRuntime(50) { fail("Unbound runtime cannot be proven stopped") }
            }
            startup.initialize(123, "host", extras(Identity()), Control())
            val writeFailure = IllegalStateException("Ambiguous write")
            assertSame(writeFailure, assertThrows(IllegalStateException::class.java) {
                startup.tryWithProvenStoppedRuntime(1_000) { throw writeFailure }
            })
            val update = updater.submit<String> {
                startup.withProvenStoppedRuntime(1_000) {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    "saved"
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val requested = updater.submit {
                requesting.countDown()
                startup.start()
            }
            assertTrue(requesting.await(5, TimeUnit.SECONDS))
            assertEquals(0, starts.get())
            finish.countDown()
            assertEquals("saved", update.get(5, TimeUnit.SECONDS))
            requested.get(5, TimeUnit.SECONDS)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertNull(startup.tryWithProvenStoppedRuntime(50) { fail("Active runtime cannot admit a write") })
            assertThrows(IllegalStateException::class.java) {
                startup.withProvenStoppedRuntime(50) { fail("Active runtime cannot be proven stopped") }
            }
            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertNull(startup.tryWithProvenStoppedRuntime(1_000) { fail("Native close cannot prove shutdown") })
            assertThrows(IllegalStateException::class.java) {
                startup.withProvenStoppedRuntime(1_000) { fail("Native shutdown is not proven") }
            }
            val replacement = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
                fail("Replacement must not start")
                engine()
            }, processGate = gate)
            try {
                replacement.initialize(123, "host", extras(Identity()), Control())
                assertThrows(IllegalStateException::class.java) {
                    replacement.withProvenStoppedRuntime(1_000) { fail("Previous native shutdown is not proven") }
                }
            } finally {
                replacement.close()
            }
        } finally {
            finish.countDown()
            startup.close()
            updater.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `uncertain cleanup never permits stopped runtime reservation`() {
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit {}
            engine(proven = false)
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertThrows(IllegalStateException::class.java) {
                startup.withProvenStoppedRuntime(50) { fail("Uncertain runtime cannot be proven stopped") }
            }
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `community default and saved selections survive startup`() {
        val community = testPdl("community")
        val custom = testPdl("custom")
        val storage = Storage()
        val store = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { 8 }, "AES"))
        val selection = PluginOnlyIdentitySelection(
            community,
            { storage.read() != null },
            { store.selectedIdentitySnapshot() },
            { store.isCurrentIdentityRevision(it) },
        )

        selection.refresh()
        assertEquals(community, selection.selectedIdentity())
        assertNull(selection.currentRevision())
        store.initializeStandalone(community)
        selection.refresh()
        assertEquals(community, selection.selectedIdentity())
        assertNotNull(selection.currentRevision())

        PdlOwnedSettings.local({ store }, { community }).saveCustom(custom)
        assertNull(selection.currentRevision())
        selection.refresh()
        assertEquals(custom, selection.selectedIdentity())
        assertNotNull(selection.currentRevision())
        PdlOwnedSettings.local({ store }, { community }).selectCommunity()
        assertNull(selection.currentRevision())
        selection.refresh()
        assertEquals(community, selection.selectedIdentity())
    }

    @Test
    fun `same binding restart reloads custom identity saved after first start`() {
        val executor = Executors.newSingleThreadExecutor()
        val community = testPdl("community")
        val custom = testPdl("custom")
        val storage = Storage()
        val store = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { 7 }, "AES"))
        val settings = PdlOwnedSettings.local({ store }, { community })
        val selection = PluginOnlyIdentitySelection(
            community,
            { storage.read() != null },
            { store.selectedIdentitySnapshot() },
            { store.isCurrentIdentityRevision(it) },
        )
        val usedIdentities = mutableListOf<String>()
        val startup = pluginOnlyStartup(
            selection::isConfigured,
            { _, _ -> true },
            FakeRecoveryFence(),
            { _, _, admit, _ ->
                admit { }
                engine()
            },
            executor,
            communityIdentity = {
                checkNotNull(selection.selectedIdentity()).also(usedIdentities::add)
            },
            prepareStart = selection::refresh,
            selectedRevision = selection::currentRevision,
            isCurrentRevision = store::isCurrentIdentityRevision,
        )
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(community), usedIdentities)
            assertNull(startup.activeIdentityRevision())

            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())

            store.initializeStandalone(community)
            val saved = settings.saveCustomWithRevision(custom)
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(community, custom), usedIdentities)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertSame(saved.revision, startup.activeIdentityRevision())
            settings.selectCommunity()
            assertNull(startup.activeIdentityRevision())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `identity snapshot waits for previous runtime ownership release`() {
        val gate = PluginOnlyRuntimeGate()
        val holder = Any()
        assertTrue(gate.acquire(holder, 100))
        val executor = Executors.newSingleThreadExecutor()
        val snapshotStarted = CountDownLatch(1)
        var stored = testPdl("old")
        var snapshot = stored
        val identities = mutableListOf<String>()
        val startup = pluginOnlyStartup(
            { true }, { _, _ -> true }, FakeRecoveryFence(),
            { _, _, admit, _ -> admit {}; engine() },
            executor,
            communityIdentity = { snapshot.also(identities::add) },
            prepareStart = { snapshotStarted.countDown(); snapshot = stored },
            processGate = gate,
        )
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertFalse(snapshotStarted.await(250, TimeUnit.MILLISECONDS))
            stored = testPdl("new")
            gate.release(holder, provenStopped = true)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(stored), identities)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
        } finally {
            gate.release(holder, provenStopped = true)
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `write during startup cannot confirm stale active identity`() {
        val community = testPdl("community")
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        store.initializeStandalone(community)
        val settings = PdlOwnedSettings.local({ store }, { community })
        val selection = PluginOnlyIdentitySelection(
            community, { true }, store::selectedIdentitySnapshot, store::isCurrentIdentityRevision,
        )
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup(
            selection::isConfigured, { _, _ -> true }, FakeRecoveryFence(),
            { _, _, admit, _ ->
                settings.saveCustom(testPdl("replacement"))
                admit {}
                engine()
            },
            executor,
            communityIdentity = { checkNotNull(selection.selectedIdentity()) },
            prepareStart = selection::refresh,
            selectedRevision = selection::currentRevision,
            isCurrentRevision = store::isCurrentIdentityRevision,
        )
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertNull(startup.activeIdentityRevision())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `route status follows local lifecycle and fences replaced status binding`() {
        val startupExecutor = Executors.newSingleThreadExecutor()
        val routeExecutor = QueuedExecutor()
        val routeStatus = DittoRouteStatus(routeExecutor)
        val oldControl = RouteStatusControl()
        val currentControl = RouteStatusControl()
        val startup = pluginOnlyStartup(
            { true },
            { _, _ -> true },
            FakeRecoveryFence(),
            { _, _, admit, _ ->
                admit { }
                engine(proven = true)
            },
            startupExecutor,
        )
        startup.setStateListener(routeStatus::update)
        try {
            routeStatus.initialize(routeStatusInit(oldControl), startup.state())
            startup.initialize(123, "host", extras(Identity()), Control())
            routeExecutor.runAll()
            assertEquals(RouteConnectionState.DISCONNECTED, oldControl.reports.single().state)

            startup.start()
            routeStatus.initialize(routeStatusInit(currentControl), startup.state())
            routeExecutor.runAll()
            assertEquals(1, oldControl.reports.size)
            assertEquals(RouteConnectionState.CONNECTING, currentControl.reports.last().state)

            startupExecutor.submit {}.get(5, TimeUnit.SECONDS)
            routeExecutor.runAll()
            assertEquals(RouteConnectionState.CONNECTED, currentControl.reports.last().state)
            assertEquals(
                "Routes ready locally; peer delivery not confirmed",
                currentControl.reports.last().statusText,
            )

            startup.stop()
            routeExecutor.runAll()
            assertEquals(RouteConnectionState.ERROR, currentControl.reports.last().state)
            assertEquals("Runtime state uncertain", currentControl.reports.last().statusText)

            startupExecutor.submit {}.get(5, TimeUnit.SECONDS)
            routeExecutor.runAll()
            assertEquals(RouteConnectionState.DISCONNECTED, currentControl.reports.last().state)
            assertEquals("Runtime unavailable", currentControl.reports.last().statusText)
        } finally {
            startup.close()
            routeStatus.close()
            startupExecutor.awaitTermination(5, TimeUnit.SECONDS)
            assertTrue(routeExecutor.isTerminated)
        }
    }

    @Test
    fun `entered network callback failure after stop preserves host binding for restart`() {
        val executor = Executors.newSingleThreadExecutor()
        val callbackExecutor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        lateinit var staleNetworkCallback: () -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, failed ->
            val generation = starts.incrementAndGet()
            admit { }
            if (generation == 1) {
                staleNetworkCallback = {
                    callbackEntered.countDown()
                    check(releaseCallback.await(5, TimeUnit.SECONDS))
                    try {
                        admit { }
                    } catch (error: Exception) {
                        failed()
                        throw error
                    }
                }
            }
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())

            val callback = callbackExecutor.submit {
                try {
                    staleNetworkCallback()
                } catch (_: Exception) {
                    // Stop intentionally fences this already-entered callback.
                }
            }
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))
            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
            releaseCallback.countDown()
            callback.get(5, TimeUnit.SECONDS)

            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(2, starts.get())
        } finally {
            releaseCallback.countDown()
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            callbackExecutor.shutdownNow()
            callbackExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `completed PLI effect drains after stop and permits queued restart without receipt`() {
        val executor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val publishes = java.util.concurrent.atomic.AtomicInteger()
        val publishReturned = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val restartedRoutes = CountDownLatch(1)
        val transport = Transport()
        lateinit var startup: PluginOnlyStartup
        startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            val generation = starts.incrementAndGet()
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) {
                    check(valid())
                    publishes.incrementAndGet()
                    if (generation == 1) {
                        startup.stop()
                        publishReturned.countDown()
                    }
                }

                override fun startRoutes(
                    pointHost: IPointHostV1,
                    transport: PluginOnlyPliTransport,
                    sessionId: String,
                    ownerUid: String,
                    valid: () -> Boolean,
                    failed: () -> Unit,
                ) {
                    if (generation == 2) restartedRoutes.countDown()
                }

                override fun close() {
                    if (generation == 1) {
                        closeEntered.countDown()
                        check(allowClose.await(5, TimeUnit.SECONDS))
                    }
                }

                override fun shutdownProven() = true
            }
        }, executor)
        try {
            startup.initialize(
                123, "host", extras(Identity(), transport = transport, pointHost = PointHost()), Control(),
            )
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            ShadowBinder.setCallingUid(123)
            val firstCallback = transport.callback
            val request = TransportSendRequestParcel(
                "synthetic-session", PluginOnlyPliTransport.CHANNEL,
                TransportMessageParcel(
                    "completed-in-flight", TransportPayloadKind.COT_XML_UTF8,
                    "<event/>".toByteArray(), "synthetic-watch",
                ),
                System.currentTimeMillis() + 60_000,
            )
            assertEquals(TransportResultCode.ACCEPTED, firstCallback.sendMessage(request).code)
            assertTrue(publishReturned.await(5, TimeUnit.SECONDS))
            startup.start()
            assertTrue(closeEntered.await(5, TimeUnit.SECONDS))
            allowClose.countDown()
            assertTrue(restartedRoutes.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(2, starts.get())
            assertEquals(1, publishes.get())
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertNull(transport.deliveries.poll())
            assertEquals(TransportResultCode.UNAUTHORIZED, firstCallback.sendMessage(request).code)
        } finally {
            allowClose.countDown()
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            ShadowBinder.reset()
        }
    }

    @Test
    fun `host disconnect and rebind starts replacement after local cleanup`() {
        val executor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit {
                if (starts.getAndIncrement() == 0) firstStarted.countDown() else secondStarted.countDown()
            }
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)

            startup.invalidate()
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `new startup instance waits for prior binder cleanup before transport registration`() {
        val gate = PluginOnlyRuntimeGate()
        val oldExecutor = Executors.newSingleThreadExecutor()
        val newExecutor = Executors.newSingleThreadExecutor()
        val oldCloseEntered = CountDownLatch(1)
        val allowOldClose = CountDownLatch(1)
        val oldCloseFinished = CountDownLatch(1)
        val newTransportRegistered = CountDownLatch(1)
        val oldStartup = pluginOnlyStartup(
            { true },
            { _, _ -> true },
            FakeRecoveryFence(),
            { _, _, admit, _ ->
                admit {}
                engine(close = {
                    oldCloseEntered.countDown()
                    check(allowOldClose.await(5, TimeUnit.SECONDS))
                    oldCloseFinished.countDown()
                })
            },
            oldExecutor,
            processGate = gate,
        )
        val newTransport = Transport().apply {
            beforeRegisterReturns = {
                newTransportRegistered.countDown()
            }
        }
        val newStartup = pluginOnlyStartup(
            { true },
            { _, _ -> true },
            FakeRecoveryFence(),
            { _, _, admit, _ ->
                admit {}
                engine()
            },
            newExecutor,
            processGate = gate,
        )
        try {
            oldStartup.initialize(123, "host", extras(Identity()), Control())
            oldStartup.start()
            oldExecutor.submit {}.get(5, TimeUnit.SECONDS)

            oldStartup.close()
            assertTrue(oldCloseEntered.await(5, TimeUnit.SECONDS))

            newStartup.initialize(123, "host", extras(Identity(), transport = newTransport), Control())
            newStartup.start()
            assertFalse(newTransportRegistered.await(200, TimeUnit.MILLISECONDS))

            allowOldClose.countDown()
            assertTrue(newTransportRegistered.await(5, TimeUnit.SECONDS))
            assertTrue(oldCloseFinished.await(5, TimeUnit.SECONDS))
            newExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, newStartup.state())
        } finally {
            allowOldClose.countDown()
            oldStartup.close()
            newStartup.close()
            oldExecutor.awaitTermination(5, TimeUnit.SECONDS)
            newExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `native startup failure without engine poisons process gate`() {
        val gate = PluginOnlyRuntimeGate()
        val firstExecutor = Executors.newSingleThreadExecutor()
        val secondExecutor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val first = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit {
                starts.incrementAndGet()
                error("synthetic native startup failure")
            }
            engine()
        }, firstExecutor, processGate = gate)
        val second = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit { starts.incrementAndGet() }
            engine()
        }, secondExecutor, processGate = gate)
        try {
            first.initialize(123, "host", extras(Identity()), Control())
            first.start()
            firstExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, first.state())
            assertFalse(gate.acquire(first, 1))

            second.initialize(123, "host", extras(Identity()), Control())
            second.start()
            secondExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, second.state())
            assertEquals(1, starts.get())
        } finally {
            first.close()
            second.close()
            firstExecutor.awaitTermination(5, TimeUnit.SECONDS)
            secondExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `stop during transport registration cleans orphan session and permits restart`() {
        val executor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val engineClosed = CountDownLatch(1)
        val host = Transport()
        var unregisters = 0
        host.unregister = {
            unregisters++
            TransportResultParcel(TransportResultCode.ACCEPTED)
        }
        lateinit var startup: PluginOnlyStartup
        host.beforeRegisterReturns = { startup.stop() }
        startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
            admit { starts.incrementAndGet() }
            engine(proven = true) { closes.incrementAndGet(); engineClosed.countDown() }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            assertTrue(engineClosed.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, starts.get())
            assertEquals(1, closes.get())
            assertEquals(1, unregisters)
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())

            host.beforeRegisterReturns = {}
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(2, starts.get())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `timed out point registration cannot prove local revocation`() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val host = PointHost().apply {
            beforeRegisterReturns = {
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                returned.countDown()
            }
        }
        val session = PluginOnlyPointSession(host, "session", 123, { true }, { true }, 100)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val registration = executor.submit { session.register() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.ExecutionException::class.java) {
                registration.get(5, TimeUnit.SECONDS)
            }
            assertFalse(session.revoke())
            finish.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            assertFalse(session.revoke())
        } finally {
            finish.countDown()
            session.close()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `ordinary point endpoint registers after transport and is revoked before transport session closes`() {
        val events = mutableListOf<String>()
        var nativePublishes = 0
        val executor = Executors.newSingleThreadExecutor()
        val transport = Transport(events)
        val pointHost = PointHost(events)
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) {
                    nativePublishes++
                }
                override fun startRoutes(
                    pointHost: IPointHostV1,
                    transport: PluginOnlyPliTransport,
                    sessionId: String,
                    ownerUid: String,
                    valid: () -> Boolean,
                    failed: () -> Unit,
                ) {
                    events += "routes-start"
                }
                override fun close() = Unit
                override fun shutdownProven() = true
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = transport, pointHost = pointHost), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(
                listOf("transport-register", "point-register", "routes-start"),
                events,
            )
            assertEquals("synthetic-session", pointHost.registrations.single().first)
            val endpoint = checkNotNull(pointHost.registrations.single().second)

            val operation = PointOperationV1(
                PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, "unsupported-point", null,
                "watch", "point", null, 1_700_000_000_000L, 0, "WATCH",
                PointContractV1.PAYLOAD_COT_UTF8, 1,
            )
            assertTrue(PointContractV1.isValidOperation(operation, true))
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                ShadowBinder.setCallingUid(123)
                assertEquals(
                    PointContractV1.REJECTED,
                    endpoint.apply("synthetic-session", operation, pipe[0]).code,
                )
                assertFalse(pipe[0].fileDescriptor.valid())
            } finally {
                ShadowBinder.setCallingUid(0)
                pipe[0].close()
                pipe[1].close()
            }
            assertEquals(0, nativePublishes)
            assertEquals(listOf("transport-register", "point-register", "routes-start"), events)

            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(
                listOf("transport-register", "point-register", "routes-start", "transport-unregister"),
                events,
            )
            ShadowBinder.setCallingUid(123)
            try {
                assertEquals(
                    PointContractV1.UNKNOWN,
                    endpoint.apply("synthetic-session", null, null).code,
                )
            } finally {
                ShadowBinder.setCallingUid(0)
            }
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())

            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(
                listOf(
                    "transport-register", "point-register", "routes-start", "transport-unregister",
                    "transport-register", "point-register", "routes-start",
                ),
                events,
            )
            assertEquals(
                listOf("synthetic-session", "synthetic-session-2"),
                pointHost.registrations.map { it.first },
            )
            assertNotSame(endpoint, pointHost.registrations.last().second)
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `ordinary point registration retries busy response on same session`() {
        val events = mutableListOf<String>()
        val executor = Executors.newSingleThreadExecutor()
        val transport = Transport(events)
        val pointHost = PointHost(events).apply {
            registerResponses += PointContractV1.REGISTER_BUSY
            registerResponses += PointContractV1.REGISTERED
        }
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) = Unit
                override fun startRoutes(
                    pointHost: IPointHostV1,
                    transport: PluginOnlyPliTransport,
                    sessionId: String,
                    ownerUid: String,
                    valid: () -> Boolean,
                    failed: () -> Unit,
                ) {
                    events += "routes-start"
                }
                override fun close() = Unit
                override fun shutdownProven() = true
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = transport, pointHost = pointHost), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(
                listOf("transport-register", "point-register", "point-register", "routes-start"),
                events,
            )
            assertEquals(2, pointHost.registrations.size)
            assertEquals(pointHost.registrations[0].first, pointHost.registrations[1].first)
            assertSame(pointHost.registrations[0].second, pointHost.registrations[1].second)
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `failed ordinary point registration closes transport without starting routes`() {
        val events = mutableListOf<String>()
        val executor = Executors.newSingleThreadExecutor()
        val transport = Transport(events)
        val pointHost = PointHost(events).apply {
            registerResult = PointContractV1.REGISTER_UNAVAILABLE
        }
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) = Unit
                override fun startRoutes(
                    pointHost: IPointHostV1,
                    transport: PluginOnlyPliTransport,
                    sessionId: String,
                    ownerUid: String,
                    valid: () -> Boolean,
                    failed: () -> Unit,
                ) {
                    fail("Routes must not start before point registration")
                }
                override fun close() = Unit
                override fun shutdownProven() = true
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = transport, pointHost = pointHost), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(
                listOf("transport-register", "point-register", "transport-unregister"),
                events,
            )
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `revocation while plugin PDL read is pending prevents native admission`() {
        val identity = Identity()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val readPdl = {
            entered.countDown()
            assertTrue(proceed.await(5, TimeUnit.SECONDS))
            testPdl()
        }
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            fail("Revoked connection reached native startup")
            engine()
        }, executor, communityIdentity = readPdl)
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
    fun `startup does not depend on migration recovery fence`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val readPdl = {
            entered.countDown()
            check(proceed.await(5, TimeUnit.SECONDS))
            testPdl()
        }
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("startup-fence-${java.util.UUID.randomUUID()}", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val fence = DurableRecoveryFence(prefs)
        val startupExecutor = Executors.newSingleThreadExecutor()
        val settingsExecutor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit { started.countDown() }
            engine()
        }, startupExecutor, communityIdentity = readPdl)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val settings = settingsExecutor.submit<Boolean> {
                try {
                    PdlSettingsRecoveryGate(fence) { it() }.access {}
                    true
                } catch (_: IllegalStateException) {
                    false
                }
            }
            assertTrue(settings.get(2, TimeUnit.SECONDS))
            proceed.countDown()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            startupExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(fence.canBegin())
        } finally {
            proceed.countDown()
            startup.close()
            settingsExecutor.shutdown()
        }
    }

    @Test
    fun `timed out plugin PDL read fences late response`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val released = CountDownLatch(1)
        val readPdl = {
            entered.countDown()
            assertTrue(proceed.await(5, TimeUnit.SECONDS))
            released.countDown()
            testPdl()
        }
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            fail("Timed-out provisioning reached native startup")
            engine()
        }, executor, 50, readPdl)
        try {
            startup.initialize(123, "host", extras(Identity()), control)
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
    fun `missing plugin PDL prevents native admission`() {
        val identity = Identity()
        val control = Control()
        val executor = Executors.newSingleThreadExecutor()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(false), { _, _, _, _ ->
            fail("Engine must remain inactive")
            engine()
        }, executor, communityIdentity = { "" })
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
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, admit, _ ->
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
    fun `runtime failure fences further admission and retains uncertainty`() {
        val executor = Executors.newSingleThreadExecutor()
        val cleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        lateinit var failed: () -> Unit
        lateinit var admit: (() -> Unit) -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, gate, onFailure ->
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
    fun `permission refresh reaches running engine through admission without restart`() {
        val executor = Executors.newSingleThreadExecutor()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val refreshes = java.util.concurrent.atomic.AtomicInteger()
        lateinit var admit: (() -> Unit) -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, gate, _ ->
            admit = gate
            admit { starts.incrementAndGet() }
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) = Unit
                override fun close() = Unit
                override fun shutdownProven() = true
                override fun refreshPermissions() = admit { refreshes.incrementAndGet() }
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            // Grant arriving while startup is queued is serialized behind it, then applied.
            startup.start()
            startup.refreshPermissions()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            assertEquals(1, refreshes.get())

            startup.refreshPermissions()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(2, refreshes.get())
            assertEquals(1, starts.get())
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())

            startup.stop()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.refreshPermissions()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(2, refreshes.get())
            assertEquals(PluginOnlyStartup.State.UNAVAILABLE, startup.state())
        } finally {
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `failed permission refresh fails closed and is not applied while uncertain`() {
        val executor = Executors.newSingleThreadExecutor()
        val refreshes = java.util.concurrent.atomic.AtomicInteger()
        val allowCleanup = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        lateinit var admit: (() -> Unit) -> Unit
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, _, gate, _ ->
            admit = gate
            admit {}
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) = Unit
                override fun close() {
                    assertTrue(allowCleanup.await(5, TimeUnit.SECONDS))
                    cleaned.countDown()
                }
                override fun shutdownProven() = true
                override fun refreshPermissions() {
                    refreshes.incrementAndGet()
                    throw IllegalStateException("synthetic refresh failure")
                }
            }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.STARTED, startup.state())
            startup.refreshPermissions()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (startup.state() == PluginOnlyStartup.State.STARTED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            // Cleanup is held, so shutdown is unproven: never reported running or stopped.
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertEquals(1, refreshes.get())
            assertThrows(IllegalStateException::class.java) { admit { fail("Unexpected native admission") } }
            startup.refreshPermissions()
            allowCleanup.countDown()
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, refreshes.get())
        } finally {
            allowCleanup.countDown()
            startup.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `unregister result does not gate local restart eligibility`() {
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
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine { closed.countDown() }
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.invalidate()
            assertTrue(unregistering.await(5, TimeUnit.SECONDS))
            assertTrue(fence.canBegin())
            assertTrue(DurableRecoveryFence(prefs).canBegin())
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
    fun `transport unregister failure blocks restart and close failure remains uncertain`() {
        for (failUnregister in listOf(true, false)) {
            val executor = Executors.newSingleThreadExecutor()
            val fence = FakeRecoveryFence()
            val host = Transport().apply {
                if (failUnregister) unregister = { TransportResultParcel(TransportResultCode.UNAVAILABLE) }
            }
            val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
                admit {}
                engine { if (!failUnregister) throw IllegalStateException("synthetic close failure") }
            }, executor)
            try {
                startup.initialize(123, "host", extras(Identity(), transport = host), Control())
                startup.start()
                executor.submit {}.get(5, TimeUnit.SECONDS)
                startup.stop()
                executor.submit {}.get(10, TimeUnit.SECONDS)
                assertTrue(fence.canBegin())
                assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
                if (!failUnregister) {
                    startup.start()
                    executor.submit {}.get(5, TimeUnit.SECONDS)
                    assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
                }
            } finally {
                startup.close()
            }
        }
    }

    @Test
    fun `SDK close without worker termination proof keeps startup uncertain`() {
        val executor = Executors.newSingleThreadExecutor()
        val fence = FakeRecoveryFence()
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine(proven = false)
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity()), Control())
            startup.start()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            startup.invalidate()
            executor.submit {}.get(10, TimeUnit.SECONDS)
            assertTrue(fence.canBegin())
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
        } finally {
            startup.close()
        }
    }

    @Test
    fun `transport drain timeout keeps startup uncertain even after late unregister`() {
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
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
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
            assertTrue(fence.canBegin())
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            release.countDown()
            assertTrue(fence.canBegin())
        } finally {
            release.countDown()
            startup.close()
        }
    }

    @Test
    fun `revocation fences in flight host publication`() {
        val executor = Executors.newSingleThreadExecutor()
        val fence = FakeRecoveryFence()
        val host = Transport()
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            object : PluginOnlyEngine {
                override fun publish(xml: String, valid: () -> Boolean) {
                    publishing.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    check(valid())
                }
                override fun close() = Unit
                override fun shutdownProven() = true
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
            assertTrue(fence.canBegin())
            release.countDown()
            executor.submit {}.get(10, TimeUnit.SECONDS)
            assertNull(host.deliveries.poll())
            assertTrue(fence.canBegin())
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
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, fence, { _, _, admit, _ ->
            admit {}
            engine()
        }, executor)
        try {
            startup.initialize(123, "host", extras(Identity(), transport = host), Control())
            startup.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(15, TimeUnit.SECONDS)
            assertEquals(PluginOnlyStartup.State.UNCERTAIN, startup.state())
            assertTrue(fence.canBegin())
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
    fun `registered stopped owner serializes start and rejects replaced host generations`() {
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
        val startup = pluginOnlyStartup({ false }, { _, _ -> true }, FakeRecoveryFence(), { _, _, _, _ ->
            throw AssertionError("Saving must not start mesh")
        }, processGate = PluginOnlyRuntimeGate())
        val lifecycle = PluginLifecycleMachine().apply { dispatch(PluginLifecycleEvent.BIND_ATTACHED) }
        val binder = DittoPluginBinder(app, lifecycle, pluginOnly = startup)
        val registry = PluginBindingRegistry()
        val workers = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val startRequested = CountDownLatch(1)
        try {
            assertTrue(binder.registerBinding(registry))
            val init = PluginInitParcel("host", 123, BuildConfig.APPLICATION_ID, extras(Identity()))
            binder.initializePluginV2(init, Control(), null)
            val stale = checkNotNull(registry.hostSnapshot(123))
            binder.initializePluginV2(init, Control(), null)
            assertNull(binder.withStoppedPdlOwner(stale) { fail("Stale generation cannot write") })
            val current = checkNotNull(registry.hostSnapshot(123))
            val save = workers.submit<String?> {
                registry.withCurrentBinding { binding ->
                    binding.withStoppedPdlOwner(current) {
                        entered.countDown()
                        check(finish.await(5, TimeUnit.SECONDS))
                        "saved"
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val start = workers.submit {
                ShadowBinder.setCallingUid(123)
                startRequested.countDown()
                binder.startPlugin()
            }
            assertTrue(startRequested.await(5, TimeUnit.SECONDS))
            assertFalse(start.isDone)
            finish.countDown()
            assertEquals("saved", save.get(5, TimeUnit.SECONDS))
            start.get(5, TimeUnit.SECONDS)
            val requested = checkNotNull(registry.hostSnapshot(123))
            assertNull(binder.withStoppedPdlOwner(requested) { fail("Requested runtime cannot write") })
        } finally {
            finish.countDown()
            binder.close()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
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
        val startup = pluginOnlyStartup({ true }, { uid, pkg -> uid == 123 && pkg == "host" },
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
            assertEquals("Ditto routes registered; peer delivery not confirmed", binder.status.message)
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
        val startup = pluginOnlyStartup({ true }, { _, _ -> true }, FakeRecoveryFence(), { _, uid, admit, _ ->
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
