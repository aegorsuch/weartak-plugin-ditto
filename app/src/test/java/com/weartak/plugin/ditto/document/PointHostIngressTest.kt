// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.Context
import android.content.SharedPreferences
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.File
import java.io.IOException
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PointHostIngressTest {
    @get:Rule val temporary = TemporaryFolder()
    private val domain = "host-signer-domain"
    private val cutover = "0123456789abcdef0123456789abcdef"
    private val binding: ((() -> Unit) -> Unit) = { it() }
    private val at = 1_700_000_000_000L
    private val tag = "a".repeat(64)

    private fun document(time: Long = at): Map<String, Any?> = DittoMapDocument.encode(
        DittoMapDocument.Input(
            DittoMapDocument.Collection.MAPITEM, "point-1", "alice", "ALPHA", "MARKER", "peer",
            time, time + 60_000, 38.0, -77.0, 100.0, 5.0, 7.0,
            "h-g-i-g-o", "Undefined", "<detail><contact callsign='MARKER'/></detail>", "a-h-G",
        ),
    )

    private fun operation(doc: Map<String, Any?>, id: String = "op"): Pair<PointOperationV1, ByteArray> {
        val decoded = DittoCotDocument.decode(doc)
        val payload = decoded.xml.toByteArray(Charsets.UTF_8)
        return PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, id, null, "alice", decoded.uid,
            null, decoded.time, 0, "ALPHA", PointContractV1.PAYLOAD_COT_UTF8, payload.size,
        ) to payload
    }

    @Test
    fun `canonical upsert stages real ledger without publishing and survives restart`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-upsert", Context.MODE_PRIVATE)
        val file = File(temporary.root, "receipts")
        val inbox = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
        val ledger = DittoPointLedger(preferences, access)
        val receiver = PointHostIngress(inbox, ledger)
        val doc = document()
        val (op, payload) = operation(doc)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            receiver.stageUpsert(domain, cutover, op, payload, "alice", "peer", binding))
        assertEquals(PointHostIngress.Reconciliation(PointOperationInbox.Outcome.UNCERTAIN, DittoPointLedger.HostMarker.STAGED),
            receiver.reconcile(domain, cutover, op, payload, binding))
        assertTrue(ledger.hasPending())
        assertFalse(ledger.hasRetryablePending())
        ledger.retry({ fail("held point must not publish") }, { throw it })
        assertThrows(IllegalStateException::class.java) { ledger.publish(doc) { fail("held point") } }
        assertThrows(IllegalStateException::class.java) { ledger.delete("point-1", "alice", at + 1) }
        val receiptTag = PointOperationInbox.receiptTag(domain, cutover, op, payload)
        assertThrows(IllegalStateException::class.java) {
            ledger.attemptHeldWrite("point-1", receiptTag, binding, {}, write = {})
        }
        assertEquals(PointHostIngress.Reconciliation(PointOperationInbox.Outcome.UNCERTAIN, DittoPointLedger.HostMarker.STAGED),
            receiver.reconcile(domain, cutover, op, payload, binding))

        val restored = DittoPointLedger(preferences, access)
        DittoPointLedger.validateSnapshot(preferences.all.mapValues { it.value as String })
        assertTrue(restored.hasPending())
        assertFalse(restored.hasRetryablePending())
        val restartedInbox = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, restartedInbox.lookup(domain, cutover, op, payload, binding))
        val (later, laterPayload) = operation(document(at + 1), "later")
        assertThrows(IllegalStateException::class.java) {
            PointHostIngress(restartedInbox, restored).stageUpsert(
                domain, cutover, later, laterPayload, "alice", "peer", binding,
            )
        }
    }

    @Test
    fun `payload author and origin mismatches never mutate ledger`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-invalid", Context.MODE_PRIVATE)
        val inbox = PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "receipts")) { }, access)
        val ledger = DittoPointLedger(preferences, access)
        val receiver = PointHostIngress(inbox, ledger)
        val doc = document()
        val (op, payload) = operation(doc)
        assertThrows(IllegalArgumentException::class.java) {
            receiver.stageUpsert(domain, cutover, op, payload, "mallory", "peer", binding)
        }
        val withPeer = String(payload, Charsets.UTF_8).replace("<event ", "<event pks='peer' ").toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            receiver.stageUpsert(domain, cutover, op.copy(payloadLength = withPeer.size), withPeer, "alice", "wrong-peer", binding)
        }
        val altered = payload.copyOf().also { it[0] = 0 }
        assertThrows(IllegalArgumentException::class.java) {
            receiver.stageUpsert(domain, cutover, op, altered, "alice", "peer", binding)
        }
        assertFalse(ledger.owns("point-1"))
        assertEquals(PointOperationInbox.Outcome.ABSENT, inbox.lookup(domain, cutover, op, payload, binding))
    }

    @Test
    fun `noncanonical but equivalent XML stages and raw bytes remain the idempotency boundary`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-semantic", Context.MODE_PRIVATE)
        val inbox = PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "receipts")) { }, access)
        val ledger = DittoPointLedger(preferences, access)
        val receiver = PointHostIngress(inbox, ledger)
        val (original, canonical) = operation(document())
        val xml = String(canonical, Charsets.UTF_8)
            .replace("lat='38.0'", "lat=\"38\"")
            .replace("<detail>", "<detail>\n  ")
            .replace("callsign='MARKER'", "callsign=\"MAR&#75;ER\"")
        val payload = xml.toByteArray(Charsets.UTF_8)
        assertFalse(payload.contentEquals(canonical))
        val op = original.copy(payloadLength = payload.size)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            receiver.stageUpsert(domain, cutover, op, payload, "alice", "peer", binding))
        assertEquals(PointOperationInbox.Outcome.CONFLICT,
            receiver.stageUpsert(domain, cutover, original, canonical, "alice", "peer", binding))
        val stored = org.json.JSONObject(preferences.all.values.single() as String).getJSONObject("document")
        assertEquals(38.0, stored.getDouble("j"), 0.0)
        assertEquals("MARKER", stored.getString("c"))
        assertTrue(stored.getString("r").contains("contact"))
    }

    @Test
    fun `malformed and unsupported marker payloads fail before journaling`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-malformed", Context.MODE_PRIVATE)
        val inbox = PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "receipts")) { }, access)
        val receiver = PointHostIngress(inbox, DittoPointLedger(preferences, access))
        val (op, original) = operation(document())
        val xml = String(original, Charsets.UTF_8)
        val invalid = listOf(
            "<!DOCTYPE event [<!ENTITY x SYSTEM 'file:///secret'>]>$xml".toByteArray(),
            xml.replace("a-h-G", "t-x-d-d").toByteArray(),
            xml.replace("<point ", "<point unexpected='1' ").toByteArray(),
            xml.replace("</detail>", "<contact callsign='OTHER'/></detail>").toByteArray(),
            xml.replace("lat='38.0'", "lat='NaN'").toByteArray(),
            byteArrayOf(0xc3.toByte(), 0x28),
        )
        for (payload in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                receiver.stageUpsert(domain, cutover, op.copy(payloadLength = payload.size), payload, "alice", "peer", binding)
            }
        }
        assertTrue(preferences.all.isEmpty())
        assertEquals(PointOperationInbox.Outcome.ABSENT, inbox.lookup(domain, cutover, op, original, binding))
    }

    @Test
    fun `detail extraction ignores markup inside comments and cdata`() {
        val (op, original) = operation(document())
        val xml = String(original, Charsets.UTF_8)
            .replace("<point ", "<!-- <detail><contact callsign='decoy'/></detail> --><point ")
            .replace("</detail>", "<remarks><![CDATA[</detail><detail>]]></remarks></detail>")
        val payload = xml.toByteArray(Charsets.UTF_8)
        val result = PointCotMaterializer.materialize(op.copy(payloadLength = payload.size), payload, "alice", "peer")
        val detail = result.getValue("r") as String
        assertTrue(detail.contains("<![CDATA[</detail><detail>]]>"))
        assertFalse(detail.contains("decoy"))
    }

    @Test
    fun `ledger commit failure leaves receipt uncertain and poisons process`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-failure", Context.MODE_PRIVATE)
        val failing = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean = false
                }
            }
        }
        val file = File(temporary.root, "receipts")
        val inbox = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
        val doc = document()
        val (op, payload) = operation(doc)
        assertThrows(IllegalStateException::class.java) {
            PointHostIngress(inbox, DittoPointLedger(failing, access))
                .stageUpsert(domain, cutover, op, payload, "alice", "peer", binding)
        }
        assertThrows(IllegalStateException::class.java) { inbox.lookup(domain, cutover, op, payload, binding) }
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(preferences, access) }
        val inspection = PointOperationInbox(AtomicGroupBlobStore(file) { }, PointAccessGate())
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, inspection.lookup(domain, cutover, op, payload, binding))
    }

    @Test
    fun `held deletion requires exact prior revision and never retries`() {
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-delete", Context.MODE_PRIVATE)
        val ledger = DittoPointLedger(preferences, PointAccessGate())
        val doc = document()
        val decoded = DittoCotDocument.decode(doc)
        ledger.created(decoded.uid, decoded.author)
        ledger.publish(doc) {}
        assertFalse(ledger.stageHostDelete(decoded.uid, decoded.author, decoded.peer, "0".repeat(64), at, at + 1, tag))
        assertTrue(ledger.stageHostDelete(decoded.uid, decoded.author, decoded.peer, decoded.fingerprint, at, at + 1, tag))
        val restored = DittoPointLedger(preferences, PointAccessGate())
        assertTrue(restored.hasPending())
        assertFalse(restored.hasRetryablePending())
        restored.retry({ fail("held tombstone must not publish") }, { throw it })
        assertThrows(IllegalStateException::class.java) { restored.publish(doc) { fail("held tombstone") } }
        val stored = preferences.all.values.single() as String
        assertTrue(stored.contains("\"deletedAt\":${at + 1}"))
    }

    @Test
    fun `native attempt is marked before write and cannot repeat after restart`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("held-attempt", Context.MODE_PRIVATE)
        val ledger = DittoPointLedger(preferences, access)
        val inbox = PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "held-attempt-inbox")) {}, access)
        val (operation, payload) = operation(document())
        val actualTag = PointOperationInbox.receiptTag(domain, cutover, operation, payload)
        var synced = false
        var attempts = 0
        val writer = DittoPointWriter(access) { doc ->
            assertTrue(synced)
            assertTrue((preferences.all.values.single() as String).contains("\"hostNativeAttempted\":true"))
            attempts++
            val id = DittoDocumentId("point-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            inbox.apply(domain, cutover, operation, payload, binding, { _, _ -> }) { _, _ ->
                assertTrue(ledger.stageHostUpsert(document(), "alice", "peer", actualTag))
                ledger.attemptHeldWrite("point-1", actualTag, binding, { synced = true }, write = writer::write)
                PointOperationInbox.ProvenEffect.STAGED
            })
        val restored = DittoPointLedger(preferences, access)
        assertThrows(IllegalStateException::class.java) {
            restored.attemptHeldWrite("point-1", actualTag, binding, { fail("must not sync again") }, write = writer::write)
        }
        assertEquals(1, attempts)
        assertTrue(restored.hasPending())
        assertFalse(restored.hasRetryablePending())
    }

    @Test
    fun `incumbent create edit delete acknowledge locally and preserve original outcomes`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("incumbent-point", Context.MODE_PRIVATE)
        val file = File(temporary.root, "incumbent-inbox")
        val inbox = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
        val ledger = DittoPointLedger(preferences, access)
        val ingress = PointHostIngress(inbox, ledger)
        val (create, createPayload) = operation(document(), "create")
        val (edit, editPayload) = operation(document(at + 1_000), "edit")
        val written = mutableListOf<Map<String, Any?>>()
        val writer = DittoPointWriter(access) { doc ->
            assertEquals("point-1", doc["_id"])
            written += doc
            val id = DittoDocumentId("point-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            ingress.applyIncumbent(domain, cutover, create, createPayload, "alice", "peer", binding, {}, writer))
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            ingress.applyIncumbent(domain, cutover, edit, editPayload, "alice", "peer", binding, {}, writer))
        val current = written.last()
        val point = DittoPointIngress.decodePoint(current)
        val deletedAt = point.document.time + 1_000
        val tombstone = current + mapOf(
            "_r" to true, "visible" to false, "f" to false,
            DittoPointLedger.METADATA to mapOf("version" to 1, "owner" to "alice",
                "revision" to point.document.fingerprint, "deleted" to true, "deletedAt" to deletedAt),
        )
        val payload = org.json.JSONObject().put("version", 1)
            .put("document", org.json.JSONObject(tombstone)).toString().toByteArray(Charsets.UTF_8)
        val delete = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "delete", null, "alice", "point-1",
            point.document.fingerprint, point.document.time, deletedAt, null,
            PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, payload.size,
        )
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            ingress.applyIncumbent(domain, cutover, delete, payload, "alice", "peer", binding, {}, writer))
        assertEquals(3, written.size)
        assertTrue(DittoPointIngress.decodePoint(written.last()).deleted)
        assertFalse(ledger.hasPending())
        val restarted = PointHostIngress(
            PointOperationInbox(AtomicGroupBlobStore(file) { }, access), DittoPointLedger(preferences, access),
        )
        for ((request, bytes) in listOf(create to createPayload, edit to editPayload, delete to payload)) {
            assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
                restarted.applyIncumbent(domain, cutover, request, bytes, "alice", "peer", binding, {}, writer))
        }
        assertEquals(3, written.size)
        val (later, laterPayload) = operation(document(at + 2_000), "later")
        assertEquals(PointOperationInbox.Outcome.REJECTED,
            restarted.applyIncumbent(domain, cutover, later, laterPayload, "alice", "peer", binding, {}, writer))
        assertEquals(3, written.size)
    }

    @Test
    fun `failed incumbent write or post-write ledger sync fences later edits after restart`() {
        for (failWrite in listOf(true, false)) {
            val access = PointAccessGate()
            val preferences = RuntimeEnvironment.getApplication()
                .getSharedPreferences("incumbent-failure-$failWrite", Context.MODE_PRIVATE)
            val file = File(temporary.root, "incumbent-failure-$failWrite")
            val ingress = PointHostIngress(
                PointOperationInbox(AtomicGroupBlobStore(file) { }, access), DittoPointLedger(preferences, access),
            )
            val (op, payload) = operation(document())
            var writes = 0
            var syncs = 0
            val writer = DittoPointWriter(access) {
                writes++
                if (failWrite) throw IOException("native outcome unavailable")
                val id = DittoDocumentId("point-1")
                TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
            }
            assertThrows(IOException::class.java) {
                ingress.applyIncumbent(domain, cutover, op, payload, "alice", "peer", binding, {
                    syncs++
                    if (!failWrite && syncs == 2) throw IOException("ledger acknowledgment unavailable")
                }, writer)
            }
            val restored = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
            assertEquals(PointOperationInbox.Outcome.UNCERTAIN, restored.lookup(domain, cutover, op, payload, binding))
            val restarted = PointHostIngress(restored, DittoPointLedger(preferences, access))
            assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
                restarted.applyIncumbent(domain, cutover, op, payload, "alice", "peer", binding, {}, writer))
            assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
                restarted.recoverLocal(domain, cutover, op, payload, "alice", "peer", binding))
            assertThrows(IllegalStateException::class.java) {
                DittoPointLedger(preferences, access).publish(document(at + 1)) { fail("held point must not publish") }
            }
            val (later, laterPayload) = operation(document(at + 1), "later")
            assertThrows(IllegalStateException::class.java) {
                restarted.applyIncumbent(domain, cutover, later, laterPayload, "alice", "peer", binding, {}, writer)
            }
            assertEquals(1, writes)
        }
    }

    @Test
    fun `failed post-write ledger commit leaves operation uncertain`() {
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("incumbent-ack-commit-failure", Context.MODE_PRIVATE)
        var commits = 0
        val failing = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        commits++
                        return if (commits == 3) false else editor.commit()
                    }
                }
            }
        }
        val file = File(temporary.root, "incumbent-ack-commit-failure")
        val inbox = PointOperationInbox(AtomicGroupBlobStore(file) { }, access)
        val ingress = PointHostIngress(inbox, DittoPointLedger(failing, access))
        val (op, payload) = operation(document())
        var writes = 0
        val writer = DittoPointWriter(access) {
            writes++
            val id = DittoDocumentId("point-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        assertThrows(IllegalStateException::class.java) {
            ingress.applyIncumbent(domain, cutover, op, payload, "alice", "peer", binding, {}, writer)
        }
        assertThrows(IllegalStateException::class.java) { inbox.lookup(domain, cutover, op, payload, binding) }
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(preferences, access) }
        val inspection = PointOperationInbox(AtomicGroupBlobStore(file) { }, PointAccessGate())
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, inspection.lookup(domain, cutover, op, payload, binding))
        assertEquals(1, writes)
    }

    @Test
    fun `crash after ledger acknowledgment fences direct writes until exact local recovery`() {
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("incumbent-crash-after-ack", Context.MODE_PRIVATE)
        val backing = AtomicGroupBlobStore(File(temporary.root, "incumbent-crash-after-ack")) {}
        val failing = object : GroupBlobStore {
            var writes = 0
            override fun read(): ByteArray? = backing.read()
            override fun write(bytes: ByteArray) {
                if (++writes == 2) throw IOException("terminal inbox write lost")
                backing.write(bytes)
            }
        }
        val firstAccess = PointAccessGate()
        val ingress = PointHostIngress(PointOperationInbox(failing, firstAccess), DittoPointLedger(preferences, firstAccess))
        val (op, payload) = operation(document(), "crash")
        var writes = 0
        var savedDocument: Map<String, Any?>? = null
        fun writerFor(access: PointAccessGate) = DittoPointWriter(access) { document ->
            writes++
            savedDocument = document
            val id = DittoDocumentId("point-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        assertThrows(IOException::class.java) {
            ingress.applyIncumbent(domain, cutover, op, payload, "alice", "peer", binding, {}, writerFor(firstAccess))
        }
        val access = PointAccessGate()
        val inbox = PointOperationInbox(backing, access)
        val ledger = DittoPointLedger(preferences, access)
        val unproven = PointHostIngress(inbox, ledger)
        val restarted = PointHostIngress(inbox, ledger, acknowledgmentProven = { true })
        val writer = writerFor(access)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            unproven.recoverLocal(domain, cutover, op, payload, "alice", "peer", binding))
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            restarted.recoverLocal(domain, cutover, op.copy(operationId = "missing"), payload, "alice", "peer", binding))
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, inbox.lookup(domain, cutover, op, payload, binding))
        assertThrows(IllegalStateException::class.java) {
            ledger.publish(document(at + 1)) { fail("uncertain point must not publish") }
        }
        assertThrows(IllegalStateException::class.java) { ledger.delete("point-1", "alice", at + 1) }
        assertThrows(IllegalStateException::class.java) { writer.write(checkNotNull(savedDocument)) }
        val (later, laterPayload) = operation(document(at + 1), "later")
        assertThrows(IllegalStateException::class.java) {
            restarted.applyIncumbent("new-domain", "1".repeat(32), later, laterPayload,
                "alice", "peer", binding, {}, writer)
        }
        assertEquals(PointOperationInbox.Outcome.CONFLICT,
            restarted.recoverLocal(domain, cutover, op.copy(authorCallsign = "OTHER"), payload, "alice", "peer", binding))
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            restarted.recoverLocal(domain, cutover, op, payload, "alice", "wrong-peer", binding))
        val entry = preferences.all.entries.single()
        val original = entry.value as String
        val mismatch = org.json.JSONObject(original).put("hostProcessedTag", "0".repeat(64)).toString()
        assertTrue(preferences.edit().putString(entry.key, mismatch).commit())
        val mismatched = PointHostIngress(inbox, DittoPointLedger(preferences, access), acknowledgmentProven = { true })
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            mismatched.recoverLocal(domain, cutover, op, payload, "alice", "peer", binding))
        assertTrue(preferences.edit().putString(entry.key, original).commit())
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            restarted.recoverLocal(domain, cutover, op, payload, "alice", "peer", binding))
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            restarted.applyIncumbent(domain, cutover, later, laterPayload, "alice", "peer", binding, {}, writer))
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED, inbox.lookup(domain, cutover, op, payload, binding))
        assertEquals(2, writes)
    }

    @Test
    fun `production-style gate refuses point effects until inbox is installed`() {
        val access = PointAccessGate(requireInbox = true)
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("required-point-inbox", Context.MODE_PRIVATE)
        val ledger = DittoPointLedger(preferences, access)
        assertThrows(IllegalStateException::class.java) { ledger.created("point-1", "alice") }
        PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "required-inbox")) {}, access)
        ledger.created("point-1", "alice")
        assertTrue(ledger.owns("point-1"))
    }

    @Test
    fun `inbox installation cannot race an admitted point effect`() {
        val access = PointAccessGate()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val thread = Thread {
            access.runtime {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        thread.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) {
                PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "racing-inbox")) {}, access)
            }
        } finally {
            release.countDown()
            thread.join(5000)
        }
        assertFalse(thread.isAlive)
        PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "racing-inbox")) {}, access)
    }

    @Test
    fun `verified import preserves historical peer across fresh native identity and edits`() {
        val app = RuntimeEnvironment.getApplication()
        val source = app.getSharedPreferences("historical-source", Context.MODE_PRIVATE)
        val sourceLedger = DittoPointLedger(source, PointAccessGate())
        val original = document()
        sourceLedger.created("point-1", "alice")
        sourceLedger.publish(original) {}
        val snapshots = PointSnapshotStore(File(temporary.root, "historical-snapshot")) {}
        snapshots.stage(source.all.mapValues { it.value as String }, emptyMap())
        val marker = object : GroupBlobStore {
            var value: ByteArray? = null
            override fun read(): ByteArray? = value?.copyOf()
            override fun write(bytes: ByteArray) { value = bytes.copyOf() }
        }
        val access = PointAccessGate()
        val local = app.getSharedPreferences("historical-target", Context.MODE_PRIVATE)
        val importer = PointSnapshotImporter(
            snapshots, marker, local, app.getSharedPreferences("historical-watermarks", Context.MODE_PRIVATE),
            {}, { true }, binding, access,
        )
        importer.import()
        val ledger = DittoPointLedger(local, access)
        val inbox = PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "historical-inbox")) {}, access)
        val ingress = PointHostIngress(inbox, ledger, historicalBaseline = { selectedCutover, uid, owner ->
            check(selectedCutover == cutover)
            importer.historicalBaseline(uid, owner)
        })
        val (base, originalPayload) = operation(document(at + 1_000), "historical-edit")
        val payload = String(originalPayload, Charsets.UTF_8)
            .replace("<event ", "<event pks='peer' ").toByteArray(Charsets.UTF_8)
        val request = base.copy(payloadLength = payload.size)
        val revision = DittoCotDocument.decode(PointCotMaterializer.materialize(request, payload, "alice", "peer")).fingerprint
        assertNotEquals(DittoCotDocument.digest(String(payload, Charsets.UTF_8)), revision)
        val writerDocuments = mutableListOf<Map<String, Any?>>()
        val writer = DittoPointWriter(access) { doc ->
            writerDocuments += doc
            val id = DittoDocumentId("point-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        val savedMarker = checkNotNull(marker.value)
        marker.value = null
        assertThrows(IllegalStateException::class.java) {
            ingress.applyIncumbent(domain, cutover, request, payload, "alice", "fresh-native-peer", binding, {}, writer)
        }
        marker.value = savedMarker
        val wrongPeer = String(payload, Charsets.UTF_8).replace("pks='peer'", "pks='fresh-native-peer'")
            .toByteArray(Charsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            ingress.applyIncumbent(domain, cutover, request.copy(payloadLength = wrongPeer.size), wrongPeer,
                "alice", "fresh-native-peer", binding, {}, writer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ingress.applyIncumbent(domain, cutover, request.copy(peer = "peer"), payload,
                "alice", "fresh-native-peer", binding, {}, writer)
        }
        val mismatched = app.getSharedPreferences("historical-mismatched", Context.MODE_PRIVATE)
        val entry = source.all.entries.single()
        val altered = org.json.JSONObject(entry.value as String)
        altered.getJSONObject("document").put("a", "unexpected-peer")
        assertTrue(mismatched.edit().putString(entry.key, altered.toString()).commit())
        val otherAccess = PointAccessGate()
        val mismatchedIngress = PointHostIngress(
            PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "historical-mismatched-inbox")) {}, otherAccess),
            DittoPointLedger(mismatched, otherAccess),
            historicalBaseline = { selectedCutover, uid, owner ->
            check(selectedCutover == cutover)
            importer.historicalBaseline(uid, owner)
            },
        )
        val mismatchedWriter = DittoPointWriter(otherAccess) { error("must not write") }
        assertThrows(IllegalArgumentException::class.java) {
            mismatchedIngress.applyIncumbent(domain, cutover, request, payload,
                "alice", "fresh-native-peer", binding, {}, mismatchedWriter)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ingress.applyIncumbent(domain, cutover, request.copy(revision = "0".repeat(64)), payload,
                "alice", "fresh-native-peer", binding, {}, writer)
        }
        val edit = request.copy(revision = revision)
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            ingress.applyIncumbent(domain, cutover, edit, payload, "alice", "fresh-native-peer", binding, {}, writer))
        val current = writerDocuments.single()
        val decoded = DittoPointIngress.decodePoint(current).document
        assertEquals("peer", decoded.peer)
        val deletedAt = decoded.time + 1_000
        val tombstone = current + mapOf(
            "_r" to true, "visible" to false, "f" to false,
            DittoPointLedger.METADATA to mapOf("version" to 1, "owner" to "alice",
                "revision" to decoded.fingerprint, "deleted" to true, "deletedAt" to deletedAt),
        )
        val bytes = org.json.JSONObject().put("version", 1)
            .put("document", org.json.JSONObject(tombstone)).toString().toByteArray(Charsets.UTF_8)
        val delete = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "historical-delete", null, "alice", "point-1",
            decoded.fingerprint, decoded.time, deletedAt, null, PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, bytes.size,
        )
        assertEquals(PointOperationInbox.Outcome.LOCAL_PROCESSED,
            ingress.applyIncumbent(domain, cutover, delete, bytes, "alice", "fresh-native-peer", binding, {}, writer))
        val deleted = DittoPointIngress.decodePoint(writerDocuments.last())
        assertTrue(deleted.deleted)
        assertEquals("peer", deleted.document.peer)
        assertEquals(decoded.fingerprint, deleted.document.fingerprint)
        assertEquals(deletedAt, deleted.deletedAt)
        assertEquals(2, writerDocuments.size)
    }

    @Test
    fun `host producer marker reconstructs expected revision`() {
        val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes'?><event version='2.0' uid='point' type='a-h-G' time='2023-11-14T22:13:20.000Z' start='2023-11-14T22:13:20.000Z' stale='2024-11-14T22:13:20.000Z' how='h-g-i-g-o' access='Undefined'><point lat='41.0' lon='-87.0' hae='0.0' ce='9999999.0' le='9999999.0'/><detail><status readiness='true' battery='null'/><precisionlocation altsrc='SRTM1'/><link uid='watch' production_time='2023-11-14T22:13:20.000Z' type='a-f-G-U-C' parent_callsign='' relation='p-p'/><color argb='-1'/><usericon iconsetpath='COT_MAPPING_2525C/a-h/a-h-G'/><remarks>Observation</remarks><contact callsign='Point'/></detail></event>"""
        val payload = xml.toByteArray(Charsets.UTF_8)
        assertEquals(647, payload.size)
        val op = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, "producer-drop", null, "watch", "point",
            "671640926003344ec35ee34e89c4c119a55d995f480e3ee85b90c62359bfdce3",
            1_700_000_000_000L, 0, "WATCH", PointContractV1.PAYLOAD_COT_UTF8, payload.size,
        )
        val materialized = PointCotMaterializer.materialize(op, payload, "watch", "historical-peer")
        assertEquals(op.revision, DittoCotDocument.decode(materialized).fingerprint)
        val editXml = xml.replace("22:13:20", "22:13:21").replace("callsign='Point'", "callsign='Edited'")
        val editBytes = editXml.toByteArray(Charsets.UTF_8)
        assertEquals(648, editBytes.size)
        val editRevision = "b422be0a1449bacaf61993b6443018399054eab4115c322296d5a33c656b24ed"
        val edit = op.copy(operationId = "producer-edit", revision = editRevision,
            eventTimeMillis = 1_700_000_001_000L, payloadLength = editBytes.size)
        val editDocument = PointCotMaterializer.materialize(edit, editBytes, "watch", "historical-peer")
        assertEquals(editRevision, DittoCotDocument.decode(editDocument).fingerprint)
        val deleteJson = """{"version":1,"document":{"_id":"point","_r":true,"_v":2,"authorCs":"WATCH","AuthorId":"watch","authorType":"a-h-G","visible":false,"a":"historical-peer","b":1700000001000,"c":"Edited","d":"watch","e":"WATCH","f":false,"g":"2.0","h":9999999,"i":0,"j":41,"k":9999999,"l":-87,"n":1700000001000,"o":1731622401000,"p":"h-g-i-g-o","q":"Undefined","r":"<detail><status readiness='true' battery='null'\/><precisionlocation altsrc='SRTM1'\/><link uid='watch' production_time='2023-11-14T22:13:21.000Z' type='a-f-G-U-C' parent_callsign='' relation='p-p'\/><color argb='-1'\/><usericon iconsetpath='COT_MAPPING_2525C\/a-h\/a-h-G'\/><remarks>Observation<\/remarks><contact callsign='Edited'\/><\/detail>","w":"a-h-G","weartakPoint":{"version":1,"owner":"watch","revision":"b422be0a1449bacaf61993b6443018399054eab4115c322296d5a33c656b24ed","deleted":true,"deletedAt":1700000002234}}}"""
        val deleteBytes = deleteJson.toByteArray(Charsets.UTF_8)
        assertEquals(870, deleteBytes.size)
        val delete = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "producer-delete", null, "watch", "point",
            editRevision, 1_700_000_001_000L, 1_700_000_002_234L, null,
            PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, deleteBytes.size,
        )
        val deleted = PointDeleteMaterializer.materialize(delete, deleteBytes, "watch", "historical-peer")
        assertEquals(editRevision, deleted.document.fingerprint)
        assertEquals("historical-peer", deleted.document.peer)
        assertEquals(1_700_000_002_234L, deleted.deletedAt)
    }

    @Test
    fun `uncertain sync or native failure permanently fences automatic attempts`() {
        for (failSync in listOf(true, false)) {
            val access = PointAccessGate()
            val preferences = RuntimeEnvironment.getApplication()
                .getSharedPreferences("held-attempt-failure-$failSync", Context.MODE_PRIVATE)
            val ledger = DittoPointLedger(preferences, access)
            val inbox = PointOperationInbox(
                AtomicGroupBlobStore(File(temporary.root, "held-attempt-failure-$failSync")) {}, access,
            )
            val (operation, payload) = operation(document())
            val actualTag = PointOperationInbox.receiptTag(domain, cutover, operation, payload)
            var writes = 0
            assertThrows(IOException::class.java) {
                inbox.apply(domain, cutover, operation, payload, binding, { _, _ -> }) { _, _ ->
                    assertTrue(ledger.stageHostUpsert(document(), "alice", "peer", actualTag))
                    ledger.attemptHeldWrite("point-1", actualTag, binding, {
                        if (failSync) throw IOException("synthetic sync failure")
                    }) {
                        writes++
                        throw IOException("synthetic native failure")
                    }
                    PointOperationInbox.ProvenEffect.STAGED
                }
            }
            assertEquals(if (failSync) 0 else 1, writes)
            val restored = DittoPointLedger(preferences, access)
            assertThrows(IllegalStateException::class.java) {
                restored.attemptHeldWrite("point-1", actualTag, binding, {}, write = { fail("must not retry") })
            }
            restored.retry({ fail("held point must not publish") }, { throw it })
        }
    }
}
