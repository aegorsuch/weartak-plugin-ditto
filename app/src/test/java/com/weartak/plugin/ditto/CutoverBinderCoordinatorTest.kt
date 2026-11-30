// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.document.DittoCotDocument
import com.weartak.plugin.ditto.document.DittoMapDocument
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.cutover.v1.CutoverCompletionContractV1
import com.weartak.plugin.sdk.cutover.v1.ICutoverCompletionV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.IPdlSnapshotV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.PdlSnapshotContractV1
import com.weartak.plugin.sdk.pointcutover.v1.IPointCutoverV1
import com.weartak.plugin.sdk.pointcutover.v1.PointCutoverContractV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CutoverBinderCoordinatorTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = "0123456789abcdef0123456789abcdef"

    private class Storage : GroupBlobStore {
        var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private inner class Fixture(private val nonEmptyPointSnapshot: Boolean = false) {
        val events = mutableListOf<String>()
        val pdlStore = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        val receipt = CutoverReceiptStore(Storage())
        val marker = Storage()
        val snapshot = PointSnapshotStore(File(folder.root, UUID.randomUUID().toString())) {}
        val pointAccess = PointAccessGate()
        val context = RuntimeEnvironment.getApplication()
        val local = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val remote = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val importer = PointSnapshotImporter(snapshot, marker, local, remote, {}, { true }, { it() }, pointAccess)
        var live = true
        var phase = CutoverCompletionContractV1.PREPARED
        var lostCommit = false
        var rejectCommit = false
        var expectFreshReceipt = true
        var revokeAtPointAck = false
        var nonceByte: Byte = 1
        var enabled = true
        var communityIdentity = "community"
        var customIdentity: String? = null
        val frame = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.write("WTPAIR01".toByteArray(Charsets.US_ASCII))
                it.writeInt(1)
                it.writeInt(if (nonEmptyPointSnapshot) 1 else 0)
                it.writeInt(0)
                if (nonEmptyPointSnapshot) {
                    val record = """{"uid":"point","owner":"alice","deleted":true}""".toByteArray()
                    it.write(DittoCotDocument.digest("point").toByteArray(Charsets.US_ASCII))
                    it.writeInt(record.size)
                    it.write(record)
                }
            }
        }.toByteArray()
        val payload = File(folder.root, UUID.randomUUID().toString()).also { it.writeBytes(frame) }
        val pdl = object : IPdlSnapshotV1.Stub() {
            override fun read(sessionId: String, transferId: String): Bundle {
                events += "pdl-read"
                return Bundle().apply {
                    putInt("code", PdlSnapshotContractV1.OK)
                    putString("transferId", transferId)
                    putBoolean("enabled", enabled)
                    putInt("source", PdlSnapshotContractV1.CUSTOM)
                    putString("communityIdentity", communityIdentity)
                    putString("customIdentity", customIdentity)
                    putByteArray("nonce", ByteArray(16) { nonceByte })
                }
            }
            override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int {
                events += "pdl-ack"
                if (expectFreshReceipt) assertNull(receipt.read())
                return PdlSnapshotContractV1.OK
            }
        }
        val point = object : IPointCutoverV1.Stub() {
            override fun read(sessionId: String, transferId: String): Bundle {
                events += "point-read"
                return Bundle().apply {
                    putInt("code", PointCutoverContractV1.OK)
                    putInt("version", 1)
                    putString("transferId", transferId)
                    putByteArray("nonce", ByteArray(16) { nonceByte })
                    putParcelable("payload", ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY))
                    putLong("length", frame.size.toLong())
                    putInt("localCount", if (nonEmptyPointSnapshot) 1 else 0)
                    putInt("watermarkCount", 0)
                    putByteArray("digest", MessageDigest.getInstance("SHA-256").digest(frame))
                }
            }
            override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int {
                events += "point-ack"
                importer.verifyOriginalImport()
                if (expectFreshReceipt) assertNull(receipt.read())
                if (revokeAtPointAck) live = false
                return PointCutoverContractV1.OK
            }
        }
        val host = object : ICutoverCompletionV1.Stub() {
            override fun readCutover(sessionId: String): Bundle {
                events += "cutover-read"
                return Bundle().apply {
                    putInt("code", CutoverCompletionContractV1.OK)
                    putInt("phase", phase)
                    putString("cutoverId", id)
                }
            }
            override fun commitCutover(sessionId: String, cutoverId: String): Int {
                events += "commit"
                assertEquals(id, receipt.read())
                assertNotNull(pdlStore.importedSettings())
                importer.verifyOriginalImport()
                if (rejectCommit) return CutoverCompletionContractV1.UNAVAILABLE
                phase = CutoverCompletionContractV1.COMPLETED
                if (lostCommit) throw RemoteException("synthetic lost response")
                return CutoverCompletionContractV1.OK
            }
        }

        fun coordinator(proxy: Boolean = false, retirement: LocalRetirementBarrier? = null) = CutoverBinderCoordinator(
            "session", if (proxy) object : Binder() {
                override fun queryLocalInterface(descriptor: String): IInterface? = null
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int) =
                    host.transact(code, data, reply, flags)
            } else host, pdl, point, snapshot, pdlStore, importer, receipt,
            { live }, { if (live) it() }, {}, describe = { PointDescriptorInfo(true, frame.size.toLong(), true) },
            retirement = retirement,
        )
    }

    @Test
    fun `prepared cutover imports and acknowledges both before durable receipt and commit`() {
        val fixture = Fixture()
        fixture.coordinator(proxy = true).use {
            assertThrows(IllegalStateException::class.java) { it.prepareRuntime() }
            assertEquals(id, it.reconcile("pdl-transfer", "point-transfer"))
            assertThrows(IllegalStateException::class.java) { it.prepareRuntime() }
        }

        assertEquals(listOf("cutover-read", "pdl-read", "pdl-ack", "point-read", "point-ack", "commit"), fixture.events)
        assertEquals(id, fixture.receipt.read())
        assertNull(fixture.pdlStore.importedSettings()?.custom)
    }

    @Test
    fun `completed admission belongs to committing live binding and checks original imports`() {
        val fixture = Fixture()
        val first = fixture.coordinator()
        var admissions = 0
        assertThrows(IllegalStateException::class.java) {
            first.withCompletedBinding { admissions++ }
        }
        first.reconcile("pdl", "point")
        first.withCompletedBinding { cutover ->
            assertEquals(id, cutover)
            admissions++
        }
        assertEquals(1, admissions)
        val recovery = object : RecoveryFence {
            var dirty = false
            override fun canBegin() = !dirty
            override fun markDirty(): Boolean = if (dirty) false else { dirty = true; true }
            override fun isCurrentAttemptDirty() = dirty
            override fun markCleanAfterLocalShutdown(): Boolean = if (dirty) { dirty = false; true } else false
        }
        val settings = first.ownedSettings(recovery, "synthetic-community")
        assertEquals(PdlSource.CUSTOM, settings.snapshot().source)
        assertTrue(recovery.markDirty())
        assertThrows(IllegalStateException::class.java) { settings.snapshot() }
        assertTrue(recovery.markCleanAfterLocalShutdown())
        val second = fixture.coordinator()
        assertThrows(IllegalStateException::class.java) {
            second.withCompletedBinding { admissions++ }
        }
        fixture.marker.value = null
        assertThrows(IllegalStateException::class.java) {
            first.withCompletedBinding { admissions++ }
        }
        fixture.live = false
        assertThrows(IllegalStateException::class.java) {
            first.withCompletedBinding { admissions++ }
        }
        assertEquals(1, admissions)
        second.close()
        first.close()
    }

    @Test
    fun `point ingress baseline belongs to same completed live cutover`() {
        val fixture = Fixture()
        val coordinator = fixture.coordinator()
        coordinator.reconcile("pdl", "point")
        val access = PointAccessGate()
        val inbox = PointOperationInbox(Storage(), access)
        val ledger = DittoPointLedger(fixture.local, access)
        val ingress = coordinator.pointIngress(inbox, ledger)
        val document = DittoMapDocument.encode(DittoMapDocument.Input(
            DittoMapDocument.Collection.MAPITEM, "point", "alice", "ALPHA", "MARKER", "peer",
            1_700_000_000_000L, 1_700_000_060_000L, 38.0, -77.0, 100.0, 5.0, 7.0,
            "h-g-i-g-o", "Undefined", "<detail><contact callsign='MARKER'/></detail>", "a-h-G",
        ))
        val decoded = DittoCotDocument.decode(document)
        val payload = decoded.xml.toByteArray(Charsets.UTF_8)
        val operation = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, "op", null, "alice", decoded.uid,
            null, decoded.time, 0, "ALPHA", PointContractV1.PAYLOAD_COT_UTF8, payload.size,
        )
        val writer = DittoPointWriter(access) { error("must not write") }
        try {
            assertThrows(IllegalStateException::class.java) {
                ingress.applyIncumbent("host", "1".repeat(32), operation, payload, "alice", "peer", { it() }, {}, writer)
            }

            fixture.live = false
            assertThrows(IllegalStateException::class.java) {
                ingress.applyIncumbent("host", id, operation, payload, "alice", "peer", { it() }, {}, writer)
            }
            assertFalse(ledger.owns("point"))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `first point hydration requires current cutover retirement and fresh-store admission`() {
        val fixture = Fixture()
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        coordinator.reconcile("pdl", "point")
        val writer = DittoPointWriter(fixture.pointAccess) { error("empty snapshot must not write") }
        var admissionCalls = 0
        assertThrows(IllegalStateException::class.java) {
            coordinator.hydrateFirstPoints(writer, { it() }, { false }, { false })
        }
        assertNull(fixture.receipt.pointHydrationPhase(id))
        assertTrue(coordinator.hydrateFirstPoints(writer, { work ->
            coordinator.withCompletedBinding { assertEquals(id, it) }
            admissionCalls++
            work()
        }, { true }, { false }))
        assertEquals(1, admissionCalls)
        assertEquals(CutoverReceiptStore.PointHydrationPhase.COMPLETE, fixture.receipt.pointHydrationPhase(id))
        assertTrue(coordinator.hydrateFirstPoints(writer, { it() }, { false }, { true }))
        assertThrows(IllegalStateException::class.java) {
            coordinator.hydrateFirstPoints(writer, { it() }, { true }, { false })
        }
        fixture.live = false
        assertThrows(IllegalStateException::class.java) {
            coordinator.hydrateFirstPoints(writer, { it() }, { true }, { false })
        }
        coordinator.close()
    }

    @Test
    fun `missing startup retirement admission opens no runtime`() {
        fun identity(): String {
            val bytes = ByteArrayOutputStream()
            java.util.zip.DeflaterOutputStream(bytes).use {
                it.write("""{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"synthetic","e":253402300799999}""".toByteArray())
            }
            return java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        }
        val fixture = Fixture().apply { customIdentity = identity() }
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        coordinator.reconcile("pdl", "point")
        val recovery = FakeRecoveryFence()
        var opened = false
        val runtime = CutoverRuntimeSession(
            coordinator, recovery, requireStartupAdmission = true,
            create = {
            opened = true
            error("must not create runtime before host retirement admission")
            },
        )
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        assertFalse(opened)
        assertEquals(CutoverRuntimeSession.State.UNCERTAIN, runtime.state())
        coordinator.close()
    }

    @Test
    fun `cutover runtime uses selected custom identity and fences edits until retirement is proven`() {
        fun identity(token: String): String {
            val bytes = ByteArrayOutputStream()
            java.util.zip.DeflaterOutputStream(bytes).use {
                it.write("""{"v":2,"it":"SK","a":"synthetic-app","s":"synthetic-key","t":"$token","e":253402300799999}""".toByteArray())
            }
            return java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        }
        val fixture = Fixture().apply {
            communityIdentity = identity("community-token")
            customIdentity = identity("custom-token")
        }
        val retirement = LocalRetirementBarrier()
        val coordinator = fixture.coordinator(retirement = retirement)
        coordinator.reconcile("pdl", "point")
        val recovery = object : RecoveryFence {
            var dirty = false
            override fun canBegin() = !dirty
            override fun markDirty(): Boolean = if (dirty) false else { dirty = true; true }
            override fun isCurrentAttemptDirty() = dirty
            override fun markCleanAfterLocalShutdown(): Boolean = if (dirty) { dirty = false; true } else false
        }
        var token = ""
        var starts = 0
        var stops = 0
        var closes = 0
        var localReady = true
        var admitted = false
        val runtime = CutoverRuntimeSession(
            coordinator, recovery,
            hydrate = { check(admitted); true },
            create = { provisioning ->
                check(admitted)
                provisioning.applyOfflineLicense(System.currentTimeMillis()) { token = it }
                object : GuardedRuntimeHandle {
                    override fun start(): Boolean { starts++; return true }
                    override fun locallyReady() = localReady
                    override fun stopWorkersAndJoin(): Boolean { stops++; return true }
                    override fun close(): Boolean { closes++; return true }
                }
            },
            startupAdmission = { work -> admitted = true; work() },
            requireStartupAdmission = true,
        )
        assertTrue(runtime.start())
        assertEquals("custom-token", token)
        assertEquals(CutoverRuntimeSession.State.ACTIVE, runtime.state())
        assertTrue(runtime.ready())
        assertTrue(runtime.dataReady())
        localReady = false
        assertFalse(runtime.ready())
        localReady = true
        fixture.live = false
        assertFalse(runtime.ready())
        fixture.live = true
        val settings = coordinator.ownedSettings(recovery, "unused")
        assertThrows(IllegalStateException::class.java) { settings.snapshot() }
        assertFalse(runtime.stop())
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(1, closes)
        assertEquals(CutoverRuntimeSession.State.UNCERTAIN, runtime.state())
        assertFalse(recovery.canBegin())
        coordinator.close()
    }

    @Test
    fun `late runtime creation after binding loss is closed and remains fenced`() {
        val fixture = Fixture()
        val bytes = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(bytes).use {
            it.write("""{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"synthetic","e":253402300799999}""".toByteArray())
        }
        fixture.customIdentity = java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        coordinator.reconcile("pdl", "point")
        val recovery = object : RecoveryFence {
            var dirty = false
            override fun canBegin() = !dirty
            override fun markDirty(): Boolean { dirty = true; return true }
            override fun isCurrentAttemptDirty() = dirty
            override fun markCleanAfterLocalShutdown() = false
        }
        var started = false
        var closed = false
        val runtime = CutoverRuntimeSession(coordinator, recovery) {
            fixture.live = false
            object : GuardedRuntimeHandle {
                override fun start(): Boolean { started = true; return true }
                override fun stopWorkersAndJoin() = true
                override fun close(): Boolean { closed = true; return true }
            }
        }
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        assertFalse(started)
        assertTrue(closed)
        assertEquals(CutoverRuntimeSession.State.UNCERTAIN, runtime.state())
        assertFalse(recovery.canBegin())
        coordinator.close()
    }

    @Test
    fun `disabled imported identity never starts engine`() {
        val fixture = Fixture().apply { enabled = false }
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        coordinator.reconcile("pdl", "point")
        val recovery = object : RecoveryFence {
            override fun canBegin() = true
            override fun markDirty(): Boolean = error("disabled startup must not dirty recovery")
            override fun isCurrentAttemptDirty() = false
            override fun markCleanAfterLocalShutdown() = false
        }
        val runtime = CutoverRuntimeSession(coordinator, recovery) { error("disabled startup must not open native") }
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        assertEquals(CutoverRuntimeSession.State.IDLE, runtime.state())
        coordinator.close()
    }

    @Test
    fun `preactivation startup rejects different binding and missing dirty attempt`() {
        val fixture = Fixture()
        val barrier = LocalRetirementBarrier()
        val coordinator = fixture.coordinator(retirement = barrier)
        coordinator.reconcile("pdl", "point")
        val recovery = FakeRecoveryFence()
        fun session(id: String, retirement: LocalRetirementBarrier) = PluginPreactivation.Session(
            id, fixture.pdl, fixture.point, fixture.host, { fixture.live }, { it() }, {},
            retirement, recovery, {}, null, "host", { true }, { true }, 5_000,
        )
        try {
            val clean = CutoverRuntimeSession(coordinator, recovery) { error("must not create runtime") }
            assertThrows(IllegalStateException::class.java) { clean.startIn(session("session", barrier)) }
            assertTrue(recovery.markDirty())
            for (wrong in listOf(session("other", barrier), session("session", LocalRetirementBarrier()))) {
                val runtime = CutoverRuntimeSession(coordinator, recovery) { error("must not create runtime") }
                assertThrows(IllegalStateException::class.java) { runtime.startIn(wrong) }
                assertFalse(runtime.ready())
            }
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `stop during start closes handle and never publishes readiness`() {
        val fixture = Fixture()
        val bytes = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(bytes).use {
            it.write("""{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"synthetic","e":253402300799999}""".toByteArray())
        }
        fixture.customIdentity = java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        coordinator.reconcile("pdl", "point")
        val recovery = FakeRecoveryFence()
        val entered = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        var closed = false
        val runtime = CutoverRuntimeSession(coordinator, recovery) {
            object : GuardedRuntimeHandle {
                override fun start(): Boolean {
                    entered.countDown()
                    check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return true
                }
                override fun stopWorkersAndJoin() = true
                override fun close(): Boolean { closed = true; return true }
            }
        }
        var ready = false
        val thread = Thread {
            try { ready = runtime.start() } catch (_: IllegalStateException) { }
        }
        thread.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(runtime.stop())
        } finally {
            proceed.countDown()
            thread.join(5000)
            coordinator.close()
        }
        assertFalse(thread.isAlive)
        assertFalse(ready)
        assertFalse(runtime.ready())
        assertTrue(closed)
        assertEquals(CutoverRuntimeSession.LocalShutdown(true, true), runtime.localShutdown())
        assertFalse(recovery.canBegin())
    }

    @Test
    fun `concurrent stop closes late created handle outside admission locks`() {
        val fixture = Fixture()
        val bytes = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(bytes).use {
            it.write("""{"v":2,"it":"SK","a":"synthetic","s":"synthetic","t":"synthetic","e":253402300799999}""".toByteArray())
        }
        fixture.customIdentity = java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        val barrier = LocalRetirementBarrier()
        val coordinator = fixture.coordinator(retirement = barrier)
        coordinator.reconcile("pdl", "point")
        val recovery = object : RecoveryFence {
            var dirty = false
            override fun canBegin() = !dirty
            override fun markDirty(): Boolean { dirty = true; return true }
            override fun isCurrentAttemptDirty() = dirty
            override fun markCleanAfterLocalShutdown() = false
        }
        val entered = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        var closed = false
        var started = false
        val runtime = CutoverRuntimeSession(coordinator, recovery) {
            entered.countDown()
            check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            object : GuardedRuntimeHandle {
                override fun start(): Boolean { started = true; return true }
                override fun stopWorkersAndJoin() = true
                override fun close(): Boolean { closed = true; return true }
            }
        }
        val thread = Thread {
            try { runtime.start() } catch (_: IllegalStateException) { }
        }
        thread.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, barrier.snapshot().workers)
            assertFalse(runtime.stop())
        } finally {
            proceed.countDown()
            thread.join(5000)
        }
        assertFalse(thread.isAlive)
        assertFalse(started)
        assertTrue(closed)
        assertEquals(0, barrier.snapshot().workers)
        assertEquals(CutoverRuntimeSession.State.UNCERTAIN, runtime.state())
        coordinator.close()
    }

    @Test
    fun `wear runtime accepts empty snapshot but refuses unowned point hydration`() {
        val bytes = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(bytes).use {
            it.write(
                """{"v":2,"it":"SK","a":"synthetic-app","s":"synthetic-key","t":"token","e":253402300799999}"""
                    .toByteArray(),
            )
        }
        val identity = java.util.Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        for (nonEmpty in listOf(false, true)) {
            val fixture = Fixture(nonEmpty).apply {
                communityIdentity = identity
                customIdentity = identity
            }
            val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
            coordinator.reconcile("pdl", "point")
            val recovery = object : RecoveryFence {
                var dirty = false
                override fun canBegin() = !dirty
                override fun markDirty(): Boolean { dirty = true; return true }
                override fun isCurrentAttemptDirty() = dirty
                override fun markCleanAfterLocalShutdown() = false
            }
            var hydrated = false
            var started = false
            var closed = false
            val runtime = coordinator.wearRuntime(
                fixture.context, "synthetic-uid", recovery,
                hostRetirementAdmission = { it() },
                createRuntime = {
                    object : GuardedRuntimeHandle, OfflinePointHydrationHandle {
                        override fun hydrateOffline(action: (DittoPointWriter) -> Boolean): Boolean {
                            hydrated = true
                            return true
                        }
                        override fun start(): Boolean { started = true; return true }
                        override fun locallyReady() = true
                        override fun stopWorkersAndJoin() = true
                        override fun close(): Boolean { closed = true; return true }
                    }
                },
            )
            if (nonEmpty) {
                val error = assertThrows(IllegalStateException::class.java) { runtime.start() }
                assertEquals("Legacy point identity ownership unproven", error.message)
                assertFalse(started)
                assertTrue(closed)
                assertEquals(CutoverRuntimeSession.State.UNCERTAIN, runtime.state())
            } else {
                assertTrue(runtime.start())
                assertTrue(started)
                assertTrue(runtime.dataReady())
                runtime.stop()
                assertTrue(closed)
            }
            assertFalse(hydrated)
            coordinator.close()
        }
    }

    @Test
    fun `real engine composition remains dormant without completed binding`() {
        val fixture = Fixture()
        val coordinator = fixture.coordinator(retirement = LocalRetirementBarrier())
        val recovery = object : RecoveryFence {
            override fun canBegin() = true
            override fun markDirty(): Boolean = error("native admission must not occur")
            override fun isCurrentAttemptDirty() = false
            override fun markCleanAfterLocalShutdown() = false
        }
        val runtime = coordinator.wearRuntime(fixture.context, "synthetic-uid", recovery)
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        coordinator.close()
    }

    @Test
    fun `completed state never reimports and requires matching original receipts`() {
        val fixture = Fixture()
        fixture.phase = CutoverCompletionContractV1.COMPLETED
        fixture.coordinator().use {
            assertThrows(IllegalStateException::class.java) { it.reconcile("pdl", "point") }
        }
        assertEquals(listOf("cutover-read"), fixture.events)
        fixture.phase = CutoverCompletionContractV1.PREPARED
        fixture.events.clear()
        fixture.coordinator().use { it.reconcile("pdl", "point") }
        fixture.events.clear()
        fixture.coordinator().use { it.reconcile("unused-pdl", "unused-point") }
        assertEquals(listOf("cutover-read", "commit"), fixture.events)
        fixture.marker.value = null
        fixture.events.clear()
        fixture.coordinator().use {
            assertThrows(IllegalStateException::class.java) { it.reconcile("unused-pdl", "unused-point") }
        }
        assertEquals(listOf("cutover-read"), fixture.events)
    }

    @Test
    fun `lost commit response blocks same attempt and completed reconciliation checks receipts`() {
        val fixture = Fixture()
        fixture.lostCommit = true
        fixture.coordinator().use {
            assertThrows(Exception::class.java) { it.reconcile("pdl", "point") }
            assertThrows(IllegalStateException::class.java) { it.reconcile("pdl", "point") }
        }
        fixture.lostCommit = false
        fixture.events.clear()
        fixture.coordinator().use { it.reconcile("unused-pdl", "unused-point") }
        assertEquals(listOf("cutover-read", "commit"), fixture.events)
    }

    @Test
    fun `prepared rebind revalidates original snapshots with fresh nonce and IDs`() {
        val fixture = Fixture()
        fixture.rejectCommit = true
        fixture.coordinator().use {
            assertThrows(IllegalStateException::class.java) { it.reconcile("pdl-old", "point-old") }
        }
        assertEquals(id, fixture.receipt.read())
        fixture.rejectCommit = false
        fixture.expectFreshReceipt = false
        fixture.nonceByte = 9
        fixture.events.clear()
        fixture.coordinator().use { it.reconcile("pdl-new", "point-new") }
        assertEquals(listOf("cutover-read", "pdl-read", "pdl-ack", "point-read", "point-ack", "commit"), fixture.events)
        assertNull(fixture.pdlStore.importedSettings()?.custom)
    }

    @Test
    fun `revoked binding after point ack cannot create receipt or commit`() {
        val fixture = Fixture()
        fixture.revokeAtPointAck = true
        fixture.coordinator().use {
            assertThrows(IllegalStateException::class.java) { it.reconcile("pdl", "point") }
        }
        assertNull(fixture.receipt.read())
        assertFalse(fixture.events.contains("commit"))
    }
}
