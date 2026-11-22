// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.content.Context
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.document.DittoCotDocument
import com.weartak.plugin.ditto.document.DittoMapDocument
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.document.TrackWriteReceipt
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.activation.v1.TransportReadinessContractV1
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.brokerretirement.v1.BrokerRetirementContractV1
import com.weartak.plugin.sdk.brokerretirement.v1.IBrokerRetirementV1
import com.weartak.plugin.sdk.cutover.v1.CutoverCompletionContractV1
import com.weartak.plugin.sdk.cutover.v1.ICutoverCompletionV1
import com.weartak.plugin.sdk.enablepolicy.v1.EnablePolicyContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyHostV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyListenerV1
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.pdlsnapshot.v1.PdlSnapshotContractV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.IPdlSnapshotV1
import com.weartak.plugin.sdk.pointcutover.v1.PointCutoverContractV1
import com.weartak.plugin.sdk.pointcutover.v1.IPointCutoverV1
import com.weartak.plugin.sdk.point.v1.IPointEndpointV1
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.*
import java.util.Collections
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class PluginPreactivationTest {
    private class Control : IWearTakPluginControl.Stub() {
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

    private class Fixture {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val recovery = FakeRecoveryFence()
        val gate = PreactivationProcessGate()
        val executor = Executors.newSingleThreadExecutor()
        var pdl: IBinder = Binder()
        var points: IBinder = Binder()
        var completion: IBinder = Binder()
        var pointHost: IBinder? = null
        var migration: (PluginPreactivation.Session) -> Unit = { session ->
            assertEquals("session", session.id)
            assertSame(pdl, session.pdl)
            assertSame(points, session.points)
            assertSame(completion, session.completion)
            session.guard { events.add("migration") }
        }
        var registerPolicyCode = EnablePolicyContractV1.OK
        var retirementCode = BrokerRetirementContractV1.RETIRED
        var registerTransport: () -> Unit = {}
        lateinit var callback: IPluginTransportCallbackV1
        lateinit var listener: IEnablePolicyListenerV1
        val transport = object : IPluginTransportHostV1.Stub() {
            override fun getHostCapabilities() = TransportCapabilitiesParcel()
            override fun registerTransport(capabilities: TransportCapabilitiesParcel?, callback: IPluginTransportCallbackV1?): TransportResultParcel {
                assertFalse(checkNotNull(capabilities).runtimeAvailable)
                this@Fixture.callback = checkNotNull(callback)
                events.add("transport")
                registerTransport()
                return TransportResultParcel(TransportResultCode.ACCEPTED, "session", null)
            }
            override fun unregisterTransport(sessionId: String?): TransportResultParcel {
                events.add("unregister")
                return TransportResultParcel(TransportResultCode.ACCEPTED)
            }
            override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?) =
                TransportResultParcel(TransportResultCode.UNAVAILABLE)
            override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?) =
                TransportResultParcel(TransportResultCode.UNAVAILABLE)
        }
        val policy = object : IEnablePolicyHostV1.Stub() {
            override fun register(sessionId: String?, listener: IEnablePolicyListenerV1?): Int {
                assertEquals("session", sessionId)
                this@Fixture.listener = checkNotNull(listener)
                events.add("policy-register")
                return registerPolicyCode
            }
            override fun read(sessionId: String?): Bundle {
                events.add("policy-read")
                return Bundle().apply {
                    putInt("code", EnablePolicyContractV1.OK)
                    putLong("revision", 1)
                    putBoolean("desiredEnabled", true)
                    putBoolean("localEnableBlocked", false)
                    putBoolean("menuNavigationBlocked", false)
                    putInt("application", EnablePolicyContractV1.PENDING)
                }
            }
            override fun requestEnabled(sessionId: String?, expectedRevision: Long, enabled: Boolean) =
                EnablePolicyContractV1.REQUEST_UNAVAILABLE
            override fun reportApplied(sessionId: String?, revision: Long, application: Int) =
                EnablePolicyContractV1.UNAVAILABLE
        }
        val retirement = object : IBrokerRetirementV1.Stub() {
            override fun retire(sessionId: String?): Int {
                assertEquals("session", sessionId)
                events.add("retire")
                return retirementCode
            }
        }
        fun extras(): Bundle = Bundle().apply {
            putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
            putBinder(TransportContract.EXTRA_CONTROL, transport)
            putInt(EnablePolicyContractV1.EXTRA_VERSION, EnablePolicyContractV1.VERSION)
            putBinder(EnablePolicyContractV1.EXTRA_CONTROL, policy)
            putInt(PdlSnapshotContractV1.EXTRA_VERSION, PdlSnapshotContractV1.VERSION)
            putBinder(PdlSnapshotContractV1.EXTRA_CONTROL, pdl)
            putInt(PointCutoverContractV1.EXTRA_VERSION, PointCutoverContractV1.VERSION)
            putBinder(PointCutoverContractV1.EXTRA_CONTROL, points)
            putInt(CutoverCompletionContractV1.EXTRA_VERSION, CutoverCompletionContractV1.VERSION)
            putBinder(CutoverCompletionContractV1.EXTRA_CONTROL, completion)
            putInt(BrokerRetirementContractV1.EXTRA_VERSION, BrokerRetirementContractV1.VERSION)
            putBinder(BrokerRetirementContractV1.EXTRA_CONTROL, retirement)
            putInt(TransportReadinessContractV1.EXTRA_VERSION, TransportReadinessContractV1.VERSION)
            putBinder(TransportReadinessContractV1.EXTRA_CONTROL, Binder())
            pointHost?.let {
                putInt(PointContractV1.EXTRA_VERSION, PointContractV1.VERSION)
                putBinder(PointContractV1.EXTRA_CONTROL, it)
            }
        }
        fun client(enabled: Boolean = true, timeout: Long = 5_000, summary: IdentitySummary? = null) = PluginPreactivation(
            { enabled }, { uid, pkg -> uid == 123 && pkg == "host" }, recovery, gate,
            { session -> migration(session) }, timeout, executor, summary,
        )
        fun waitForWorker() = executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `disabled and missing brokers never register`() {
        for (disabled in listOf(true, false)) {
            val f = Fixture()
            val client = f.client(enabled = !disabled)
            try {
                val extras = f.extras()
                if (!disabled) extras.remove(EnablePolicyContractV1.EXTRA_CONTROL)
                client.initialize(123, "host", extras, Control())
                client.start()
                f.waitForWorker()
                assertTrue(f.events.isEmpty())
                assertEquals(PluginPreactivation.State.UNAVAILABLE, client.state())
                assertTrue(f.recovery.canBegin())
            } finally { client.close() }
        }
    }

    @Test
    fun `registers unavailable then policy then migration and retains fence on stop`() {
        val f = Fixture()
        val client = f.client()
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            assertEquals(listOf("transport", "policy-register", "policy-read", "migration"), f.events)
            assertEquals(PluginPreactivation.State.PENDING, client.state())
            assertFalse(f.recovery.canBegin())
            ShadowBinder.setCallingUid(999)
            f.listener.onPolicyChanged("session", 2)
            assertEquals(PluginPreactivation.State.PENDING, client.state())
            assertEquals(TransportResultCode.UNAUTHORIZED, f.callback.cancelMessage("session", "message").code)
            ShadowBinder.setCallingUid(123)
            f.listener.onPolicyChanged("session", 2)
            f.waitForWorker()
            assertEquals("retire", f.events.last())
            assertFalse(f.events.contains("unregister"))
            assertEquals(PluginPreactivation.State.UNCERTAIN, client.state())
            assertFalse(f.recovery.canBegin())
            assertFalse(f.gate.acquire())
            assertTrue(checkNotNull(client.localRetirement()).handlersDrained)
            assertEquals(TransportResultCode.UNAVAILABLE, f.callback.cancelMessage("session", "message").code)
        } finally { client.close() }
    }

    @Test
    fun `registered session and authenticated revocation advance unavailable summary`() {
        val f = Fixture()
        val summary = IdentitySummary()
        val client = f.client(summary = summary)
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            val registered = checkNotNull(summary.snapshot())
            assertEquals(2L, registered.getLong("revision"))
            assertEquals(0, registered.getInt("availability"))
            ShadowBinder.setCallingUid(999)
            f.callback.onSessionClosed("session", 0)
            assertEquals(2L, checkNotNull(summary.snapshot()).getLong("revision"))
            ShadowBinder.setCallingUid(123)
            f.callback.onSessionClosed("session", 0)
            val revoked = checkNotNull(summary.snapshot())
            assertEquals(3L, revoked.getLong("revision"))
            assertEquals(setOf("version", "revision", "availability"), revoked.keySet())
            f.waitForWorker()
        } finally {
            ShadowBinder.reset()
            client.close()
        }
    }

    @Test
    fun `failed registration after accepted transport revokes summary session`() {
        val f = Fixture()
        f.registerPolicyCode = EnablePolicyContractV1.UNAVAILABLE
        val summary = IdentitySummary()
        val client = f.client(summary = summary)
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            val unavailable = checkNotNull(summary.snapshot())
            assertEquals(3L, unavailable.getLong("revision"))
            assertEquals(0, unavailable.getInt("availability"))
        } finally { client.close() }
    }

    @Test
    fun `failed policy registration never reads or migrates and retains fence`() {
        val f = Fixture()
        f.registerPolicyCode = EnablePolicyContractV1.UNAVAILABLE
        val client = f.client()
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            assertEquals(listOf("transport", "policy-register", "retire"), f.events)
            assertEquals(PluginPreactivation.State.UNCERTAIN, client.state())
            assertFalse(f.recovery.canBegin())
            assertFalse(f.gate.acquire())
        } finally { client.close() }
    }

    @Test
    fun `missing retirement control fails before registration`() {
        val f = Fixture()
        val client = f.client()
        try {
            val extras = f.extras()
            extras.remove(BrokerRetirementContractV1.EXTRA_CONTROL)
            client.initialize(123, "host", extras, Control())
            client.start()
            f.waitForWorker()
            assertTrue(f.events.isEmpty())
            assertEquals(PluginPreactivation.State.UNAVAILABLE, client.state())
        } finally { client.close() }
    }

    @Test
    fun `unproven host retirement never unregisters or clears fence`() {
        val f = Fixture()
        f.retirementCode = BrokerRetirementContractV1.UNCERTAIN
        val client = f.client()
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            client.invalidate()
            f.waitForWorker()
            assertEquals("retire", f.events.last())
            assertFalse(f.events.contains("unregister"))
            assertTrue(checkNotNull(client.localRetirement()).uncertain)
            assertFalse(f.recovery.canBegin())
            assertFalse(f.gate.acquire())
        } finally { client.close() }
    }

    @Test
    fun `timed out registration fences replacement even after late reply`() {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.registerTransport = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val client = f.client(timeout = 50)
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            f.waitForWorker()
            assertEquals(PluginPreactivation.State.UNCERTAIN, client.state())
            assertFalse(f.recovery.canBegin())
            assertFalse(f.gate.acquire())
            assertTrue(checkNotNull(client.localRetirement()).uncertain)
            assertEquals(1, checkNotNull(client.localRetirement()).calls)
            release.countDown()
            assertEquals(listOf("transport"), f.events)
        } finally {
            release.countDown()
            client.close()
        }
    }

    @Test
    fun `host death during migration revokes local guard and prevents reuse`() {
        val f = Fixture()
        val endpoint = DeathBinder()
        f.points = endpoint
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var wrote = false
        f.migration = { session ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            session.guard { wrote = true }
        }
        val client = f.client()
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            endpoint.die()
            release.countDown()
            f.waitForWorker()
            assertFalse(wrote)
            assertFalse(f.events.contains("retire"))
            assertTrue(checkNotNull(client.localRetirement()).uncertain)
            assertFalse(f.recovery.canBegin())
            assertFalse(f.gate.acquire())
            assertEquals(PluginPreactivation.State.UNCERTAIN, client.state())
        } finally {
            release.countDown()
            client.close()
        }
    }

    @Test
    fun `retirement tracks admitted local work beyond migration return`() {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        f.migration = { session ->
            worker.submit {
                session.guard {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            check(entered.await(5, TimeUnit.SECONDS))
        }
        val client = f.client(timeout = 100)
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            client.invalidate()
            f.waitForWorker()
            val pending = checkNotNull(client.localRetirement())
            assertEquals(1, pending.workers)
            assertFalse(pending.handlersDrained)
            assertTrue(pending.uncertain)
            assertFalse(f.events.contains("retire"))
            assertFalse(f.recovery.canBegin())
            release.countDown()
        } finally {
            release.countDown()
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            client.close()
        }
    }

    @Test
    fun `registered session composes selected identity and revokes runtime after cutover`() {
        val f = Fixture()
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir, UUID.randomUUID().toString()).apply { check(mkdirs()) }
        val frame = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.write("WTPAIR01".toByteArray(Charsets.US_ASCII))
                it.writeInt(1)
                it.writeInt(0)
                it.writeInt(0)
            }
        }.toByteArray()
        val payload = File(dir, "points").apply { writeBytes(frame) }
        val nonce = ByteArray(16) { 1 }
        val cutoverId = "0123456789abcdef0123456789abcdef"
        val identityBytes = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(identityBytes).use {
            it.write("""{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"custom-token","e":253402300799999}""".toByteArray())
        }
        val customIdentity = java.util.Base64.getUrlEncoder().encodeToString(identityBytes.toByteArray())
        val pdlStore = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        val receipt = CutoverReceiptStore(Storage())
        val snapshots = PointSnapshotStore(File(dir, "snapshot")) {}
        f.pdl = object : IPdlSnapshotV1.Stub() {
            override fun read(sessionId: String, transferId: String) = Bundle().apply {
                assertEquals("session", sessionId)
                f.events.add("pdl-read")
                putInt("code", PdlSnapshotContractV1.OK)
                putString("transferId", transferId)
                putBoolean("enabled", true)
                putInt("source", PdlSnapshotContractV1.CUSTOM)
                putString("communityIdentity", "synthetic")
                putString("customIdentity", customIdentity)
                putByteArray("nonce", nonce)
            }
            override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int {
                f.events.add("pdl-ack")
                return PdlSnapshotContractV1.OK
            }
        }
        f.points = object : IPointCutoverV1.Stub() {
            override fun read(sessionId: String, transferId: String) = Bundle().apply {
                assertEquals("session", sessionId)
                f.events.add("point-read")
                putInt("code", PointCutoverContractV1.OK)
                putInt("version", 1)
                putString("transferId", transferId)
                putByteArray("nonce", nonce)
                putParcelable("payload", ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY))
                putLong("length", frame.size.toLong())
                putInt("localCount", 0)
                putInt("watermarkCount", 0)
                putByteArray("digest", MessageDigest.getInstance("SHA-256").digest(frame))
            }
            override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int {
                f.events.add("point-ack")
                return PointCutoverContractV1.OK
            }
        }
        f.completion = object : ICutoverCompletionV1.Stub() {
            override fun readCutover(sessionId: String) = Bundle().apply {
                assertEquals("session", sessionId)
                f.events.add("cutover-read")
                putInt("code", CutoverCompletionContractV1.OK)
                putInt("phase", CutoverCompletionContractV1.PREPARED)
                putString("cutoverId", cutoverId)
            }
            override fun commitCutover(sessionId: String, id: String): Int {
                assertEquals(cutoverId, receipt.read())
                f.events.add("commit")
                return CutoverCompletionContractV1.OK
            }
        }
        var coordinator: CutoverBinderCoordinator? = null
        lateinit var runtime: CutoverRuntimeSession
        lateinit var pointEndpoint: IPointEndpointV1
        var pointWrites = 0
        val writing = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val blockWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        var descriptorOffset = 0L
        f.pointHost = object : IPointHostV1.Stub() {
            override fun register(sessionId: String?, endpoint: IPointEndpointV1?): Int {
                assertEquals("session", sessionId)
                pointEndpoint = checkNotNull(endpoint)
                f.events.add("point-register")
                return PointContractV1.REGISTERED
            }
            override fun apply(sessionId: String?, operation: PointOperationV1?, payload: ParcelFileDescriptor?) =
                error("host apply must not be called")
        }
        f.migration = { session ->
            val pointAccess = PointAccessGate()
            val local = app.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
            val importer = PointSnapshotImporter(
                snapshots, Storage(), local,
                app.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE),
                {}, session.valid, session.guard, pointAccess,
            )
            val current = CutoverBinderCoordinator(
                session.id, session.completion, session.pdl, session.points, snapshots, pdlStore,
                importer, receipt, session.valid, session.guard, session.revoke,
                describe = { PointDescriptorInfo(true, frame.size.toLong(), true) }, retirement = session.retirement,
            )
            coordinator = current
            current.reconcile("pdl", "points")
            runtime = session.startRuntime(current, hydrate = { true }) { provisioning ->
                provisioning.applyOfflineLicense(System.currentTimeMillis()) { assertEquals("custom-token", it) }
                f.events.add("open")
                object : GuardedRuntimeHandle {
                    override fun start(): Boolean { f.events.add("start"); return true }
                    override fun locallyReady() = true
                    override fun stopWorkersAndJoin(): Boolean { f.events.add("stop"); return false }
                    override fun close(): Boolean { f.events.add("close"); return true }
                }
            }
            val inbox = PointOperationInbox(Storage(), pointAccess)
            val ledger = DittoPointLedger(local, pointAccess)
            val writer = DittoPointWriter(pointAccess) {
                pointWrites++
                if (blockWrite.get()) {
                    writing.countDown()
                    check(finishWrite.await(5, TimeUnit.SECONDS))
                }
                val id = DittoDocumentId("point")
                TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
            }
            session.registerPoints(current, runtime, inbox, ledger, writer, "watch", "historical-peer", {},
                describe = { PointDescriptorInfo(true, it.statSize, true, descriptorOffset) })
        }
        val client = f.client()
        try {
            client.initialize(123, "host", f.extras(), Control())
            client.start()
            f.waitForWorker()
            assertEquals(listOf("transport", "policy-register", "policy-read", "cutover-read", "pdl-read",
                "pdl-ack", "point-read", "point-ack", "commit", "open", "start", "point-register"), f.events)
            assertEquals(cutoverId, receipt.read())
            assertEquals(PluginPreactivation.State.PENDING, client.state())
            assertTrue(client.runtimeReady())
            assertTrue(runtime.dataReady())
            val document = DittoMapDocument.encode(DittoMapDocument.Input(
                DittoMapDocument.Collection.MAPITEM, "point", "watch", "WATCH", "MARKER", "historical-peer",
                1_700_000_000_000L, 1_700_000_060_000L, 38.0, -77.0, 100.0, 5.0, 7.0,
                "h-g-i-g-o", "Undefined", "<detail><contact callsign='MARKER'/></detail>", "a-h-G",
            ))
            val decoded = DittoCotDocument.decode(document)
            val bytes = decoded.xml.toByteArray(Charsets.UTF_8)
            val operation = PointOperationV1(
                PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, "ipc-point", null, "watch",
                "point", null, decoded.time, 0, "WATCH", PointContractV1.PAYLOAD_COT_UTF8, bytes.size,
            )
            val pointFile = File(dir, "ipc-point").apply { writeBytes(bytes) }
            fun descriptor() = ParcelFileDescriptor.open(pointFile, ParcelFileDescriptor.MODE_READ_ONLY)
            ShadowBinder.setCallingUid(999)
            assertEquals(PointContractV1.UNKNOWN, pointEndpoint.apply("session", operation, descriptor()).code)
            ShadowBinder.setCallingUid(123)
            assertEquals(PointContractV1.UNKNOWN, pointEndpoint.apply("other", operation, descriptor()).code)
            descriptorOffset = 1
            assertEquals(PointContractV1.UNKNOWN, pointEndpoint.apply("session", operation, descriptor()).code)
            assertEquals(0, pointWrites)
            descriptorOffset = 0
            val applied = pointEndpoint.apply("session", operation, descriptor())
            assertEquals(PointContractV1.LOCAL_PROCESSED, applied.code)
            assertEquals(decoded.fingerprint, applied.revision)
            assertEquals(PointContractV1.LOCAL_PROCESSED, pointEndpoint.apply("session", operation, descriptor()).code)
            assertEquals(1, pointWrites)
            val newer = DittoCotDocument.decode(document + mapOf(
                "b" to decoded.time + 1_000, "n" to decoded.time + 1_000, "o" to decoded.stale + 1_000,
            ))
            val newerBytes = newer.xml.toByteArray(Charsets.UTF_8)
            val newerFile = File(dir, "ipc-point-newer").apply { writeBytes(newerBytes) }
            val newerOperation = operation.copy(operationId = "ipc-newer", eventTimeMillis = newer.time,
                payloadLength = newerBytes.size)
            blockWrite.set(true)
            var concurrentCode = -1
            val callback = Thread {
                ShadowBinder.setCallingUid(123)
                try {
                    concurrentCode = pointEndpoint.apply("session", newerOperation,
                        ParcelFileDescriptor.open(newerFile, ParcelFileDescriptor.MODE_READ_ONLY)).code
                } finally {
                    ShadowBinder.reset()
                }
            }
            callback.start()
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            f.listener.onPolicyChanged("session", 2)
            assertFalse(client.runtimeReady())
            assertEquals(PointContractV1.UNKNOWN, pointEndpoint.apply("session", operation, descriptor()).code)
            finishWrite.countDown()
            callback.join(5000)
            assertFalse(callback.isAlive)
            assertEquals(PointContractV1.UNKNOWN, concurrentCode)
            assertEquals(2, pointWrites)
            f.waitForWorker()
            assertEquals(listOf("stop", "close", "retire"), f.events.takeLast(3))
            assertEquals(CutoverRuntimeSession.LocalShutdown(false, true), runtime.localShutdown())
            assertTrue(checkNotNull(client.localRetirement()).uncertain)
            assertFalse(checkNotNull(client.localRetirement()).handlersDrained)
            assertFalse(f.recovery.canBegin())
        } finally {
            finishWrite.countDown()
            ShadowBinder.reset()
            client.close()
            coordinator?.close()
        }
    }

    private class Storage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private class DeathBinder : Binder() {
        private var alive = true
        private var recipient: IBinder.DeathRecipient? = null
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        fun die() {
            alive = false
            recipient?.binderDied()
        }
    }
}
