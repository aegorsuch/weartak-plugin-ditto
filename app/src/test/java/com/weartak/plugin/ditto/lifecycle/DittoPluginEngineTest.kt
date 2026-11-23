// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.os.Binder
import android.os.IBinder
import com.weartak.plugin.ditto.DittoRuntimeBinder
import com.weartak.plugin.ditto.FakeRecoveryFence
import com.weartak.plugin.ditto.GuardedPliRuntimeHandle
import com.weartak.plugin.ditto.GuardedRuntime
import com.weartak.plugin.ditto.GuardedRuntimeFactory
import com.weartak.plugin.ditto.RuntimeProvisioning
import com.weartak.plugin.ditto.UnspecifiedRuntimeInputs
import com.weartak.plugin.ditto.SdkGuardedRuntimeHandle
import com.weartak.plugin.ditto.SdkGuardedRuntimeFactory
import com.weartak.plugin.ditto.TrackerDittoOwnership
import com.weartak.plugin.ditto.TrackerOwnershipRuntime
import com.weartak.plugin.ditto.document.DittoCotXml
import com.weartak.plugin.ditto.document.DittoMapDocument
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.document.TrackWriteReceipt
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.COMMUNITY
import com.weartak.plugin.ditto.group.PrivateGroups
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import live.ditto.transports.DittoTransportConfig
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.model.DittoCotParcel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetworkCapabilities
import android.net.Network
import android.net.NetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class DittoPluginEngineTest {
    @After fun resetCaller() = ShadowBinder.reset()

    private class MemoryBlob : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private class Runtime : DittoRuntimeHandle {
        var starts = 0
        override fun startSync() { starts++ }
        override fun stopSync() = Unit
        override fun close() = Unit
    }

    private class Session : Binder() {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { recipients.add(recipient) }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = recipients.remove(recipient)
        fun die() {
            alive = false
            recipients.toList().forEach { it.binderDied() }
        }
    }

    private val xml = "<event version='2.0' uid='watch' type='a-f-G-U-C' time='2023-11-14T22:13:20Z' " +
        "start='2023-11-14T22:13:20Z' stale='2023-11-14T22:14:20Z' how='m-g' access='Undefined'>" +
        "<point lat='38.0' lon='-77.0' hae='100.0' ce='5.0' le='7.0'/>" +
        "<detail><contact callsign='WATCH'/><uid Droid='watch'/><track speed='0.0'/>" +
        "<weartak_location timeMillis='1700000000000'/></detail></event>"
    private val metadata = DittoPliTransport.Metadata("peer", "4.14.7", "Twatch")

    @Test
    fun `cutover local readiness requires configured engine active sync healthy monitor and live admission`() {
        var active = false
        var valid = true
        var failMonitor = false
        var observations = 0
        val runtime = object : DittoRuntimeHandle {
            override fun startSync() = Unit
            override fun isSyncActive(): Boolean { observations++; return active }
            override fun stopSync() = Unit
            override fun close() = Unit
        }
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        val engine = DittoPluginEngine(
            runtime, { config }, { config = it }, {},
            DittoTrackWriter(groups) { error("no native writes") }, { metadata },
        )
        val monitor = DittoNetworkMonitor(RuntimeEnvironment.getApplication()) { _, _ ->
            check(!failMonitor) { "synthetic monitor failure" }
        }
        val adapter = SdkGuardedRuntimeHandle(engine, monitor = monitor,
            nativeAdmission = { check(valid); it() }, cutoverReadiness = true)
        try {
            assertFalse(adapter.locallyReady())
            assertEquals(0, observations)
            engine.initializeTransport("watch")
            assertFalse(adapter.start())
            active = true
            val secondMonitor = DittoNetworkMonitor(RuntimeEnvironment.getApplication()) { _, _ -> }
            val second = SdkGuardedRuntimeHandle(engine, monitor = secondMonitor,
                nativeAdmission = { check(valid); it() }, cutoverReadiness = true)
            try {
                assertTrue(second.start())
            } finally {
                assertTrue(second.close())
            }
            assertTrue(adapter.locallyReady())
            active = false
            assertFalse(adapter.locallyReady())
            active = true
            valid = false
            assertThrows(IllegalStateException::class.java) { adapter.locallyReady() }
            valid = true
            failMonitor = true
            val network = Network::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(71)
            val caps = ShadowNetworkCapabilities.newInstance()
            org.robolectric.Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            monitor.onCapabilitiesChanged(network, caps)
            assertFalse(adapter.locallyReady())
        } finally {
            assertTrue(adapter.close())
        }
    }

    @Test
    fun `private group never falls back to community subscriptions and switches revoke old scope`() {
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        groups.importMembership("private", ByteArray(16) { 2 }, ByteArray(32) { 3 })
        val guard = DittoPluginEngine.communitySubscriptionGuard(groups) { true }
        assertTrue(guard())
        groups.select(groups.options().last().id)
        assertFalse(guard())
        assertThrows(IllegalStateException::class.java) { DittoPluginEngine.communitySubscriptionGuard(groups) { true } }
        groups.select(COMMUNITY)
        assertFalse(guard())
        assertTrue(DittoPluginEngine.communitySubscriptionGuard(groups) { true }())
    }

    private fun pdl(expiry: Long): String {
        val json = """{"v":2,"it":"SK","a":"synthetic-app","s":"synthetic-key","t":"synthetic-token","e":$expiry}"""
        val bytes = ByteArrayOutputStream()
        DeflaterOutputStream(bytes).use { it.write(json.toByteArray()) }
        return Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
    }

    @Test
    fun `decoded provisioning transport and PLI compose without starting runtime`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        config.peerToPeer.bluetoothLe.enabled = true
        config.connect.websocketUrls = mutableSetOf("wss://example.invalid/sync")
        val runtime = Runtime()
        var writes = 0
        var trackWrites = 0
        var metadataReads = 0
        var deviceName = ""
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val trackWriter = DittoTrackWriter(groups) { document ->
            trackWrites++
            assertEquals("watch", document["_id"])
            assertEquals("peer-$trackWrites", document["a"])
            val id = DittoDocumentId("watch")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
        }
        val engine = DittoPluginEngine.fromPdl(pdl(1000), 999) { provisioning ->
            provisioning.applyOfflineLicense(999) { assertEquals("synthetic-token", it) }
            DittoPluginEngine(runtime, { config }, { config = it; writes++ }, { deviceName = it }, trackWriter) {
                metadataReads++
                DittoPliTransport.Metadata("peer-$metadataReads", "4.14.7", "Twatch")
            }
        }
        assertThrows(IllegalStateException::class.java) { engine.publish(xml) }
        assertThrows(IllegalStateException::class.java) { engine.setBluetoothLe(true) }
        assertEquals(0, metadataReads)
        engine.initializeTransport("watch")
        assertEquals("Twatch", deviceName)
        assertFalse(config.peerToPeer.bluetoothLe.enabled)
        assertEquals(1, writes)
        engine.updateNetwork(true, true, false)
        assertTrue(config.peerToPeer.wifiAware.enabled)
        assertTrue(config.peerToPeer.lan.enabled)
        assertTrue(config.connect.websocketUrls.isEmpty())
        assertEquals(2, writes)
        engine.updateNetwork(true, true, false)
        assertEquals(2, writes)
        engine.updateNetwork(true, true, true)
        assertEquals(setOf("wss://example.invalid/sync"), config.connect.websocketUrls)
        val beforeBle = writes
        engine.setBluetoothLe(true)
        engine.setBluetoothLe(true)
        assertEquals(beforeBle + 1, writes)
        engine.updateNetwork(true, false, true)
        assertTrue("network updates preserve discovery-owned BLE", config.peerToPeer.bluetoothLe.enabled)
        engine.setBluetoothLe(false)
        assertFalse(config.peerToPeer.bluetoothLe.enabled)
        assertTrue(config.peerToPeer.wifiAware.enabled)
        engine.publish(xml)
        engine.publish(xml)
        assertEquals(2, trackWrites)
        assertEquals(2, metadataReads)
        assertEquals(0, runtime.starts)
        assertSame(runtime, engine.runtime)
    }

    @Test
    fun `expired PDL and transport failure do not proceed`() {
        var created = false
        assertThrows(IllegalArgumentException::class.java) {
            DittoPluginEngine.fromPdl(pdl(1000), 1000) {
                created = true
                throw AssertionError("Expired PDL accepted")
            }
        }
        assertFalse(created)
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        config.peerToPeer.bluetoothLe.enabled = true
        var fail = true
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            Runtime(), { config },
            { if (fail) throw IllegalStateException("synthetic transport failure"); config = it },
            { },
            DittoTrackWriter(groups) { throw AssertionError("Track must not be submitted") },
            { metadata },
        )
        assertThrows(IllegalStateException::class.java) { engine.initializeTransport("watch") }
        assertTrue(config.peerToPeer.bluetoothLe.enabled)
        assertThrows(IllegalStateException::class.java) { engine.publish(xml) }
        fail = false
        engine.initializeTransport("watch")
        assertFalse(config.peerToPeer.bluetoothLe.enabled)
    }

    @Test
    fun `network and track failures propagate without starting runtime`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        var failNetwork = false
        val networkFailure = IllegalStateException("synthetic network failure")
        val trackFailure = IllegalStateException("synthetic write failure")
        val runtime = Runtime()
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            runtime, { config },
            { if (failNetwork) throw networkFailure; config = it },
            { },
            DittoTrackWriter(groups) { throw trackFailure },
            { metadata },
        )
        engine.initializeTransport("watch")
        failNetwork = true
        assertSame(networkFailure, assertThrows(IllegalStateException::class.java) {
            engine.updateNetwork(true, true, false)
        })
        assertFalse(config.peerToPeer.lan.enabled)
        failNetwork = false
        engine.updateNetwork(true, true, false)
        assertTrue(config.peerToPeer.lan.enabled)
        assertSame(trackFailure, assertThrows(IllegalStateException::class.java) {
            engine.publish(xml)
        })
        assertEquals(0, runtime.starts)
    }

    @Test
    fun `missing local peer metadata fails before submitting track`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        var submitted = false
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            Runtime(), { config }, { config = it }, { },
            DittoTrackWriter(groups) {
                submitted = true
                throw AssertionError("Invalid metadata submitted")
            },
            { DittoPliTransport.Metadata("", "4.14.7", "Twatch") },
        )
        engine.initializeTransport("watch")
        assertThrows(IllegalArgumentException::class.java) { engine.publish(xml) }
        assertFalse(submitted)
    }

    @Test
    fun `host marker keeps parent callsign separate from point title`() {
        val app = RuntimeEnvironment.getApplication()
        val gate = PointAccessGate()
        val ledger = DittoPointLedger(
            app.getSharedPreferences(java.util.UUID.randomUUID().toString(), android.content.Context.MODE_PRIVATE),
            gate,
        )
        val written = mutableListOf<Map<String, Any?>>()
        val writer = DittoPointWriter(gate) { document ->
            written.add(document)
            val id = DittoDocumentId(document["_id"] as String)
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        val engine = DittoPluginEngine(
            Runtime(), { config }, { config = it }, { },
            DittoTrackWriter(groups) { error("Marker CoT must not publish as PLI") },
            { metadata },
        )
        engine.configurePointEgress(ledger, writer, app.cacheDir)
        engine.initializeTransport("watch")

        fun marker(uid: String, title: String, time: String = "22:13:20Z") = """
            <event version="2.0" uid="$uid" type="u-d-f" time="2023-11-14T$time"
                start="2023-11-14T$time" stale="2023-11-14T22:14:30Z"
                how="h-g-i-g-o" access="Undefined">
              <point lat="38.0" lon="-77.0" hae="100.0" ce="5.0" le="7.0"/>
              <detail>
                <contact callsign="$title"/>
                <link uid="watch" type="a-f-G-U-C" relation="p-p"/>
                <remarks>marker</remarks>
              </detail>
            </event>
        """.trimIndent()

        engine.publishHostCot(marker("marker-1", "Point Name"), "watch", "Host Parent", { true })
        engine.publishHostCot(marker("marker-2", "Second Point"), "watch", "", { true })
        engine.publishHostCot(marker("marker-1", "Updated Point Name", "22:13:25Z"), "watch", "Host Parent", { true })
        engine.publishHostCot(
            "<event version='2.0' uid='clear-event' type='t-x-d-d' time='2023-11-14T22:13:30Z' " +
                "start='2023-11-14T22:13:30Z' stale='2023-11-14T22:14:30Z' how='h-g-i-g-o' access='Undefined'>" +
                "<point lat='38.0' lon='-77.0' hae='100.0' ce='5.0' le='7.0'/>" +
                "<detail><link uid='marker-1' relation='none' type='none'/><__forcedelete/></detail></event>",
            "watch",
            "Host Parent",
            { true },
        )

        assertEquals(4, written.size)
        assertEquals("Host Parent", written[0]["authorCs"])
        assertEquals("Host Parent", written[0]["e"])
        assertEquals("Point Name", written[0]["c"])
        assertEquals("", written[1]["authorCs"])
        assertEquals("", written[1]["e"])
        assertEquals("Second Point", written[1]["c"])
        assertEquals("marker-1", written[2]["_id"])
        assertEquals("Updated Point Name", written[2]["c"])
        assertEquals("Host Parent", written[2]["authorCs"])
        assertEquals("marker-1", written[3]["_id"])
        assertEquals(true, written[3]["_r"])
        assertEquals(true, (written[3][DittoPointLedger.METADATA] as Map<*, *>)["deleted"])
    }

    @Test
    fun `core emergency contact newline uses host sender as alert author`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            Runtime(), { config }, { config = it }, { },
            DittoTrackWriter(groups) { error("Alert CoT must not publish as PLI") },
            { metadata },
        )
        fun alert(type: String, detail: String) = """
            <event version="2.0" uid="alert-1" type="$type" time="2023-11-14T22:13:20Z"
                start="2023-11-14T22:13:20Z" stale="2023-11-14T22:14:30Z" how="h-e" access="Undefined">
              <point lat="38.0" lon="-77.0" hae="0.0" ce="5.0" le="7.0"/>
              <detail>$detail</detail>
            </event>
        """.trimIndent()
        val emergency = alert(
            "b-a-o-tbl",
            "<link uid=\"watch\" type=\"a-f-G-U-C\" relation=\"p-p\"/>" +
                "<contact callsign=\"SENDER&#10;Manual Alert\"/>" +
                "<emergency type=\"911 Alert\">SENDER</emergency>",
        )
        val cancel = alert("b-a-o-can", "<emergency cancel=\"true\">SENDER</emergency>")

        val input = engine.alertInput(DittoCotXml.parseEvent(emergency), emergency, "watch", "Host Sender")
        assertEquals("Host Sender", input.authorCallsign)
        assertEquals("SENDER", input.eventCallsign)
        DittoMapDocument.encode(input)

        val fallback = engine.alertInput(DittoCotXml.parseEvent(cancel), cancel, "watch", " ")
        assertEquals("watch", fallback.authorCallsign)
        assertNull(fallback.eventCallsign)
        DittoMapDocument.encode(fallback)
    }

    @Test
    fun `host alert activation and cancellation write only through live session and surface failures`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            Runtime(), { config }, { config = it }, { },
            DittoTrackWriter(groups) { error("Alert CoT must not publish as PLI") },
            { metadata },
        )
        val written = mutableListOf<Pair<String, Map<String, Any?>>>()
        var failNext = false
        val writer = com.weartak.plugin.ditto.document.DittoContentWriter(groups) { collection, document ->
            if (failNext) {
                failNext = false
                throw IllegalStateException("synthetic native write failure")
            }
            written += collection to document
            val id = DittoDocumentId(checkNotNull(document["_id"]) as String)
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, collection)))
        }
        DittoPluginEngine::class.java.getDeclaredField("contentWriter").apply { isAccessible = true }
            .set(engine, writer)
        fun alert(type: String, detail: String, lat: String = "38.0") = """
            <event version="2.0" uid="alert-1" type="$type" time="2023-11-14T22:13:20Z"
                start="2023-11-14T22:13:20Z" stale="2023-11-14T22:14:30Z" how="h-e" access="Undefined">
              <point lat="$lat" lon="-77.0" hae="0.0" ce="5.0" le="7.0"/>
              <detail>$detail</detail>
            </event>
        """.trimIndent()
        val activate = alert(
            "b-a-o-tbl",
            "<link uid=\"watch\" type=\"a-f-G-U-C\" relation=\"p-p\"/>" +
                "<contact callsign=\"SENDER\"/><emergency type=\"911 Alert\">SENDER</emergency>",
        )
        val cancel = alert("b-a-o-can", "<emergency cancel=\"true\">SENDER</emergency>")

        assertThrows(IllegalStateException::class.java) {
            engine.publishHostCot(activate, "watch", "Host Sender", { true })
        }
        engine.initializeTransport("watch")

        assertThrows(IllegalStateException::class.java) {
            engine.publishHostCot(activate, "watch", "Host Sender", { false })
        }
        assertThrows(HostCotRejectedException::class.java) {
            engine.publishHostCot(activate, " ", "Host Sender", { true })
        }
        assertThrows(HostCotRejectedException::class.java) {
            engine.publishHostCot(alert("b-a-o-tbl", "", lat = "north"), "watch", "Host Sender", { true })
        }
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            engine.publishHostCot(activate, "watch", "Host Sender", { ++checks == 1 })
        }
        assertTrue(written.isEmpty())

        failNext = true
        assertThrows(IllegalStateException::class.java) {
            engine.publishHostCot(activate, "watch", "Host Sender", { true })
        }
        assertTrue(written.isEmpty())

        engine.publishHostCot(activate, "watch", "Host Sender", { true })
        engine.publishHostCot(cancel, "watch", "Host Sender", { true })
        assertEquals(listOf("alert", "alert"), written.map { it.first })
        assertEquals(listOf("b-a-o-tbl", "b-a-o-can"), written.map { it.second["w"] })
        assertEquals(listOf("alert-1", "alert-1"), written.map { it.second["_id"] })
        assertTrue(written.all { it.second["AuthorId"] == "watch" && it.second["authorCs"] == "Host Sender" })
        assertTrue((written[1].second["r"] as String).contains("cancel"))
    }

    @Test
    fun `host UID configures core-style device name and fences PLI identity`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        var deviceName = ""
        var submitted = false
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val engine = DittoPluginEngine(
            Runtime(), { config }, { config = it }, { deviceName = it },
            DittoTrackWriter(groups) {
                submitted = true
                val id = DittoDocumentId("watch")
                TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
            },
            { metadata },
        )
        assertThrows(IllegalArgumentException::class.java) { engine.initializeTransport(" ") }
        assertEquals("", deviceName)
        engine.initializeTransport("WEAROS_12345678")
        assertEquals("T2345678", deviceName)
        assertThrows(IllegalArgumentException::class.java) { engine.publish(xml) }
        assertFalse(submitted)
    }

    @Test
    fun `synthetic lease gates provisioning startup identity and PLI composition`() {
        val owner = TrackerDittoOwnership({ it == 123 }, object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        })
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        val session = Binder()
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        var name = ""
        var writes = 0
        var engine: DittoPluginEngine? = null
        ShadowBinder.setCallingUid(123)
        assertNull(owner.withActiveLease(session, 1) { error("No lease") })
        val lease = owner.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        owner.withActiveLease(session, lease.generation) { valid ->
            check(valid())
            engine = DittoPluginEngine.fromPdl(pdl(1000), 999) { provisioning ->
                provisioning.applyOfflineLicense(999) { assertEquals("synthetic-token", it) }
                DittoPluginEngine(
                    Runtime(), { config }, { config = it }, { name = it },
                    DittoTrackWriter(groups) {
                        writes++
                        assertEquals("watch", it["_id"])
                        val id = DittoDocumentId("watch")
                        TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
                    },
                    { metadata },
                )
            }
            check(valid())
            checkNotNull(engine).initializeTransport("watch")
            checkNotNull(engine).publish(xml)
            check(valid())
        }
        assertEquals("Twatch", name)
        assertEquals(1, writes)
        assertNull(owner.withActiveLease(session, lease.generation + 1) { error("Stale lease") })
        assertEquals(DittoContractV1.LEASE_STOPPED, owner.release(session, lease.generation).status)
        assertNull(owner.withActiveLease(session, lease.generation) { error("Released lease") })
        ShadowBinder.setCallingUid(999)
        assertThrows(SecurityException::class.java) {
            owner.withActiveLease(session, lease.generation) { error("Unauthorized") }
        }
        assertEquals(1, writes)
    }

    @Test
    fun `runtime binder gates composed self PLI by profile and live lease`() {
        val session = Session()
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        var writes = 0
        var failWrite = false
        var dieDuringMetadata = false
        var profile = false
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val runtime = GuardedRuntime(GuardedRuntimeFactory {
            val engine = DittoPluginEngine.fromPdl(pdl(1000), 999) {
                DittoPluginEngine(
                    Runtime(), { config }, { config = it }, { },
                    DittoTrackWriter(groups) {
                        if (failWrite) throw IllegalStateException("synthetic write failure")
                        writes++
                        val id = DittoDocumentId("watch")
                        TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
                    },
                    { if (dieDuringMetadata) session.die(); metadata },
                )
            }
            engine.initializeTransport("watch")
            val adapter = SdkGuardedRuntimeHandle(engine)
            object : GuardedPliRuntimeHandle {
                override fun start() = true
                override fun stopWorkersAndJoin() = true
                override fun close() = true
                override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
                    return adapter.publishPli(xml, leaseValid)
                }
            }
        }, RuntimeProvisioning { UnspecifiedRuntimeInputs }, FakeRecoveryFence())
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime) { candidate, generation ->
            profile && candidate == session && generation == 1L
        }
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        assertEquals(DittoRuntimeResultCode.OK, binder.start(session, lease.generation).code)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        profile = true
        assertEquals(DittoRuntimeResultCode.INVALID_ARGUMENT, binder.publishCot(session, lease.generation, null).code)
        assertEquals(DittoRuntimeResultCode.INVALID_ARGUMENT, binder.publishCot(session, lease.generation, DittoCotParcel(xml.replace("watch", "other"))).code)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.publishCot(session, lease.generation + 1, DittoCotParcel(xml)).code)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.publishCot(Binder(), lease.generation, DittoCotParcel(xml)).code)
        assertEquals(DittoRuntimeResultCode.OK, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        assertEquals(1, writes)
        failWrite = true
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        failWrite = false
        ShadowBinder.setCallingUid(999)
        assertThrows(SecurityException::class.java) { binder.publishCot(session, lease.generation, DittoCotParcel(xml)) }
        ShadowBinder.setCallingUid(123)
        dieDuringMetadata = true
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        assertEquals(1, writes)
    }

    @Test
    fun `SDK engine factory opens only after quiescence without claiming ready`() {
        var config = DittoTransportConfig::class.java.getConstructor().newInstance()
        val groups = PrivateGroups.open(MemoryBlob(), SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        var opened = false
        val sdk = Runtime()
        val factory = SdkGuardedRuntimeFactory.forEngine {
            opened = true
            DittoPluginEngine(
                sdk, { config }, { config = it }, { },
                DittoTrackWriter(groups) { error("PLI must not be written") },
                { metadata },
            ).also { it.initializeTransport("watch") }
        }
        val recovery = FakeRecoveryFence()
        val guarded = GuardedRuntime(factory, RuntimeProvisioning { UnspecifiedRuntimeInputs }, recovery)
        val owner = TrackerDittoOwnership({ it == 123 }, guarded)
        val binder = DittoRuntimeBinder(owner, guarded) { _, _ -> true }
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine(): Boolean {
                assertFalse(opened)
                return true
            }
        }
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        assertFalse(opened)
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
        assertTrue(opened)
        assertEquals(1, sdk.starts)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
        assertFalse(recovery.canBegin())
    }

    @Test
    fun `invalid host egress record is isolated while runtime failures stay fatal`() {
        val handled = mutableListOf<Any?>()
        val documents = listOf(mapOf("_id" to "bad"), mapOf("_id" to "good"))
        val rejected = DittoPluginEngine.forEachIsolatedRecord<Any>("chat", documents, { true }, decode = {
            require(it["_id"] != "bad") { "Missing Ditto chat field" }
            it["_id"]
        }) { handled.add(it) }
        org.junit.Assert.assertEquals(1, rejected)
        org.junit.Assert.assertEquals(listOf<Any?>("good"), handled)

        val skipped = mutableListOf<Any?>()
        val decodeNothing: (Map<String, Any?>) -> Any? = { null }
        val keep: (Any) -> Unit = { value -> skipped.add(value) }
        val nullRejected: Int = DittoPluginEngine.forEachIsolatedRecord("chat", documents, { true }, decodeNothing, keep)
        org.junit.Assert.assertEquals(0, nullRejected)
        org.junit.Assert.assertTrue(skipped.isEmpty())

        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            DittoPluginEngine.forEachIsolatedRecord<Any>("chat", documents, { true }, decode = { it }) {
                error("Point host unavailable")
            }
        }
        val delivered = mutableListOf<Any?>()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            DittoPluginEngine.forEachIsolatedRecord<Any>("chat", documents, { true }, decode = { it["_id"] }) {
                delivered.add(it)
                throw IllegalArgumentException("host/transport rejected delivery")
            }
        }
        org.junit.Assert.assertEquals(listOf<Any?>("bad"), delivered)
        var valid = true
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            DittoPluginEngine.forEachIsolatedRecord<Any>("chat", documents, { valid }, decode = {
                valid = false
                throw IllegalArgumentException("revoked mid-record")
            }) { }
        }
    }

    @Test
    fun `hidden records match legacy core visibility rules`() {
        org.junit.Assert.assertTrue(DittoPluginEngine.hiddenRecord(mapOf("_r" to true)))
        org.junit.Assert.assertTrue(DittoPluginEngine.hiddenRecord(mapOf("visible" to false)))
        org.junit.Assert.assertTrue(DittoPluginEngine.hiddenRecord(mapOf("f" to false)))
        org.junit.Assert.assertFalse(DittoPluginEngine.hiddenRecord(mapOf("_r" to false, "visible" to true)))
    }

    @Test
    fun `point egress skips host-refused self and future points and memoizes per peer`() {
        val now = 1_700_000_000_000L
        fun point(peer: String = "peer-a", author: String = "remote", uid: String = "point-1", time: Long = now) =
            com.weartak.plugin.ditto.document.DittoCotDocument(uid, peer, author, time, time + 60_000L, "b-m-p-s-m",
                "<event uid='$uid'/>")
        fun revision(document: com.weartak.plugin.ditto.document.DittoCotDocument, sent: Map<String, String> = emptyMap()) =
            DittoPluginEngine.pointRevision(document, null, "owner", "local-peer", now, sent)

        assertNull(revision(point(author = "owner")))
        assertNull(revision(point(uid = "owner")))
        assertNull(revision(point(peer = "local-peer")))
        assertNull(revision(point(time = now + DittoPluginEngine.MAX_FUTURE_MILLIS + 1)))
        assertNotNull(revision(point(time = now + DittoPluginEngine.MAX_FUTURE_MILLIS)))
        val first = revision(point())!!
        val sent = mapOf(first)
        assertNull(revision(point(), sent))
        val otherPeer = revision(point(peer = "peer-b"), sent)!!
        assertNotEquals(first.first, otherPeer.first)
        assertEquals(first.second, otherPeer.second)
        assertNotNull(revision(point(), mapOf(first.first to "stale-revision")))
        assertNotNull(DittoPluginEngine.pointRevision(point(), 5L, "owner", "local-peer", now, sent))
    }
}
