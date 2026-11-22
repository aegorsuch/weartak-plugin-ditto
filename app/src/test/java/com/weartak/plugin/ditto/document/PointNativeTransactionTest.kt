// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.Context
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
class PointNativeTransactionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val domain = "host-signer-domain"
    private val cutover = "0123456789abcdef0123456789abcdef"
    private val admission: ((() -> Unit) -> Unit) = { it() }
    private val time = 1_700_000_000_000L
    private val keys = PointReceiptCipher.Keys(
        SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256"),
        SecretKeySpec(ByteArray(32) { 2 }, "AES"),
    )

    private fun request(time: Long = this.time, id: String = "op"): Pair<PointOperationV1, ByteArray> {
        val raw = DittoMapDocument.encode(DittoMapDocument.Input(
            DittoMapDocument.Collection.MAPITEM, "point-1", "alice", "ALPHA", "MARKER", "peer",
            time, time + 60_000, 38.0, -77.0, 100.0, 5.0, 7.0,
            "h-g-i-g-o", "Undefined", "<detail><contact callsign='MARKER'/></detail>", "a-h-G",
        ))
        val doc = DittoCotDocument.decode(raw)
        val payload = doc.xml.toByteArray(Charsets.UTF_8)
        return PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, id, null, "alice", doc.uid,
            null, doc.time, 0, "ALPHA", PointContractV1.PAYLOAD_COT_UTF8, payload.size,
        ) to payload
    }

    private class FakeStore {
        var points = mutableMapOf<String, Map<String, Any?>>()
        var receipts = mutableMapOf<String, Map<String, Any?>>()
        var failReceipt = false
        var failAfterCommit = false
        var pointWrites = 0

        fun run(action: (PointNativeTransaction.Query) -> PointNativeTransaction.Outcome): PointNativeTransaction.Outcome {
            val nextPoints = points.toMutableMap()
            val nextReceipts = receipts.toMutableMap()
            var writes = 0
            val result = action(PointNativeTransaction.Query { dql, args ->
                when {
                    dql.startsWith("SELECT * FROM weartak_point_receipts") ->
                        listOfNotNull(nextReceipts[args["id"]])
                    dql.startsWith("SELECT _id FROM weartak_point_receipts") ->
                        nextReceipts.values.take(4097)
                    dql.startsWith("SELECT * FROM mapitem") ->
                        listOfNotNull(nextPoints[args["id"]])
                    dql.startsWith("INSERT INTO mapitem") -> {
                        @Suppress("UNCHECKED_CAST")
                        val doc = args.getValue("document") as Map<String, Any?>
                        nextPoints[doc.getValue("_id") as String] = doc
                        writes++
                        emptyList()
                    }
                    dql.startsWith("INSERT INTO weartak_point_receipts") -> {
                        check(!failReceipt) { "simulated receipt failure" }
                        @Suppress("UNCHECKED_CAST")
                        val doc = args.getValue("document") as Map<String, Any?>
                        check(nextReceipts.putIfAbsent(doc.getValue("_id") as String, doc) == null)
                        emptyList()
                    }
                    else -> error("Unexpected DQL")
                }
            })
            points = nextPoints
            receipts = nextReceipts
            pointWrites += writes
            check(!failAfterCommit) { "simulated lost transaction reply" }
            return result
        }
    }

    private fun native(fake: FakeStore, access: PointAccessGate = PointAccessGate()): PointNativeTransaction {
        val sentinel = PointReceiptCipher.SENTINEL_ID
        if (fake.receipts.isEmpty()) {
            fake.receipts[sentinel] = mapOf("_id" to sentinel, "sealed" to PointReceiptCipher(keys).sealSentinel())
        }
        return PointNativeTransaction(fake::run, { keys }, access)
    }

    private fun apply(store: PointNativeTransaction, op: PointOperationV1, payload: ByteArray) =
        store.applyUpsert(domain, cutover, op, payload, "alice", "peer", admission)

    @Test
    fun `atomic write retains original observation across restart and supersession`() {
        val fake = FakeStore()
        val (first, payload) = request()
        var native = native(fake)
        assertEquals(PointNativeTransaction.Outcome.ABSENT, native.lookup(domain, cutover, first, payload, "alice", "peer", admission))
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, first, payload))
        val (later, laterPayload) = request(time + 1000, "later")
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, later, laterPayload))
        native = native(fake)
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, native.lookup(domain, cutover, first, payload, "alice", "peer", admission))
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, first, payload))
        assertEquals(2, fake.pointWrites)
        assertEquals(time + 1000, DittoCotDocument.decode(fake.points.getValue("point-1")).time)
        val changed = first.copy(authorCallsign = "OTHER")
        assertEquals(PointNativeTransaction.Outcome.CONFLICT, apply(native, changed, payload))
        assertEquals(2, fake.pointWrites)
    }

    @Test
    fun `transaction failure rolls back point and receipt`() {
        val fake = FakeStore().apply { failReceipt = true }
        val native = native(fake)
        val (op, payload) = request()
        assertThrows(IllegalStateException::class.java) { apply(native, op, payload) }
        assertTrue(fake.points.isEmpty())
        assertEquals(1, fake.receipts.size)
        assertEquals(PointNativeTransaction.Outcome.ABSENT, native.lookup(domain, cutover, op, payload, "alice", "peer", admission))
    }

    @Test
    fun `stale point is rejected once and foreign ownership fails closed`() {
        val fake = FakeStore()
        val native = native(fake)
        val (new, newPayload) = request(time + 1000, "new")
        val (old, oldPayload) = request(time, "old")
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, new, newPayload))
        assertEquals(PointNativeTransaction.Outcome.LOCAL_REJECTED, apply(native, old, oldPayload))
        assertEquals(PointNativeTransaction.Outcome.LOCAL_REJECTED, apply(native, old, oldPayload))
        assertEquals(1, fake.pointWrites)
        fake.points["point-1"] = fake.points.getValue("point-1") + ("a" to "foreign-peer")
        val (another, anotherPayload) = request(time + 2000, "another")
        assertThrows(IllegalArgumentException::class.java) { apply(native, another, anotherPayload) }
        assertEquals(PointNativeTransaction.Outcome.ABSENT, native.lookup(domain, cutover, another, anotherPayload, "alice", "peer", admission))
    }

    @Test
    fun `delete uses matching local baseline and retains original transaction observation`() {
        val fake = FakeStore()
        val native = native(fake)
        val (upsert, payload) = request()
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, upsert, payload))
        val current = fake.points.getValue("point-1")
        val decoded = DittoPointIngress.decodePoint(current)
        val deletedAt = time + 3000
        val metadata = mapOf("version" to 1, "owner" to "alice", "revision" to decoded.document.fingerprint,
            "deleted" to true, "deletedAt" to deletedAt)
        val tombstone = current + mapOf("_r" to true, "visible" to false, "f" to false,
            DittoPointLedger.METADATA to metadata)
        val json = JSONObject().put("version", 1).put("document", JSONObject(tombstone)).toString().toByteArray()
        val delete = PointOperationV1(
            PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "delete", null, "alice", "point-1",
            decoded.document.fingerprint, time, deletedAt, null, PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, json.size,
        )
        val restored = native(fake)
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED,
            restored.applyDelete(domain, cutover, delete, json, "alice", "peer", admission))
        assertTrue(DittoPointIngress.decodePoint(fake.points.getValue("point-1")).deleted)
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED,
            restored.applyDelete(domain, cutover, delete, json, "alice", "peer", admission))
        assertEquals(2, fake.pointWrites)
        val (later, laterPayload) = request(time + 4000, "later")
        assertEquals(PointNativeTransaction.Outcome.LOCAL_REJECTED, apply(restored, later, laterPayload))

        val conflicting = delete.copy(deletedAtMillis = deletedAt + 1)
        assertEquals(PointNativeTransaction.Outcome.CONFLICT,
            restored.applyDelete(domain, cutover, conflicting, json, "alice", "peer", admission))
        val duplicateKey = String(json).replaceFirst("\"version\":1", "\"version\":1,\"version\":1").toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            restored.applyDelete(domain, cutover, delete.copy(operationId = "bad", payloadLength = duplicateKey.size),
                duplicateKey, "alice", "peer", admission)
        }
    }

    @Test
    fun `delete without baseline remains unavailable rather than recorded rejection`() {
        val fake = FakeStore()
        val native = native(fake)
        val (upsert, payload) = request()
        val document = PointCotMaterializer.materialize(upsert, payload, "alice", "peer")
        val fingerprint = DittoCotDocument.decode(document).fingerprint
        val metadata = mapOf("version" to 1, "owner" to "alice", "revision" to fingerprint,
            "deleted" to true, "deletedAt" to time + 1)
        val tombstone = document + mapOf("_r" to true, "visible" to false, "f" to false,
            DittoPointLedger.METADATA to metadata)
        val json = JSONObject().put("version", 1).put("document", JSONObject(tombstone)).toString().toByteArray()
        val delete = PointOperationV1(PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "delete", null,
            "alice", "point-1", fingerprint, time, time + 1, null,
            PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, json.size)
        assertThrows(IllegalStateException::class.java) {
            native.applyDelete(domain, cutover, delete, json, "alice", "peer", admission)
        }
        assertEquals(PointNativeTransaction.Outcome.ABSENT, native.lookup(domain, cutover, delete, json, "alice", "peer", admission))
    }

    @Test
    fun `missing reset or altered receipt keys never allow a new effect`() {
        val fake = FakeStore()
        val native = native(fake)
        val (op, payload) = request()
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, apply(native, op, payload))
        val id = PointReceiptCipher(keys).id(PointOperationInbox.operationKey(domain, cutover, op))
        val stored = fake.receipts.getValue(id)
        val sealed = stored.getValue("sealed") as String
        fake.receipts[id] = stored + ("sealed" to (sealed.substring(0, 20) +
            (if (sealed[20] == 'A') "B" else "A") + sealed.substring(21)))
        assertThrows(Exception::class.java) { apply(native, op, payload) }
        assertEquals(1, fake.pointWrites)
        fake.receipts[id] = stored
        val changedKeys = PointReceiptCipher.Keys(
            SecretKeySpec(ByteArray(32) { 3 }, "HmacSHA256"),
            SecretKeySpec(ByteArray(32) { 4 }, "AES"),
        )
        val reset = PointNativeTransaction(fake::run, { changedKeys }, PointAccessGate())
        assertThrows(Exception::class.java) { apply(reset, op, payload) }
        val indexReset = PointNativeTransaction(fake::run, {
            PointReceiptCipher.Keys(changedKeys.index, keys.encryption)
        }, PointAccessGate())
        assertThrows(IllegalStateException::class.java) { apply(indexReset, op, payload) }
        assertThrows(IllegalStateException::class.java) {
            native.lookup(domain, cutover, op, payload, "alice", "other-peer", admission)
        }
        val missingKeys = PointNativeTransaction(fake::run, { error("missing key") }, PointAccessGate())
        assertThrows(IllegalStateException::class.java) { apply(missingKeys, op, payload) }
        fake.receipts.remove(PointReceiptCipher.SENTINEL_ID)
        assertThrows(IllegalStateException::class.java) { apply(native, op, payload) }
        assertEquals(1, fake.pointWrites)
    }

    @Test
    fun `receipt ciphertext is opaque and cannot be rebound to another operation`() {
        val fake = FakeStore()
        val native = native(fake)
        val (first, payload) = request()
        val (second, laterPayload) = request(time + 1000, "later")
        apply(native, first, payload)
        apply(native, second, laterPayload)
        val cipher = PointReceiptCipher(keys)
        val firstId = cipher.id(PointOperationInbox.operationKey(domain, cutover, first))
        val secondId = cipher.id(PointOperationInbox.operationKey(domain, cutover, second))
        val firstRecord = fake.receipts.getValue(firstId)
        val secondRecord = fake.receipts.getValue(secondId)
        assertEquals(setOf("_id", "sealed"), firstRecord.keys)
        assertFalse(firstRecord.toString().contains("alice"))
        assertFalse(firstRecord.toString().contains("point-1"))
        fake.receipts[secondId] = secondRecord + ("sealed" to firstRecord.getValue("sealed"))
        assertThrows(Exception::class.java) { apply(native, second, laterPayload) }
        assertEquals(2, fake.pointWrites)
    }

    @Test
    fun `existing key loader refuses missing or wrong keys`() {
        assertThrows(IllegalStateException::class.java) { PointReceiptKeystore.load { null } }
        assertThrows(IllegalStateException::class.java) {
            PointReceiptKeystore.load { keys.encryption }
        }
        val loaded = PointReceiptKeystore.load { alias ->
            if (alias.contains("index")) keys.index else keys.encryption
        }
        assertEquals(keys, loaded)
    }

    @Test
    fun `journal and held ledger fence lost reply and missing native receipt without replay`() {
        val fake = FakeStore()
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("native-journal", Context.MODE_PRIVATE)
        val file = File(temporary.root, "receipts")
        val native = native(fake, access)
        var ingress = PointHostIngress(PointOperationInbox(AtomicGroupBlobStore(file) { }, access),
            DittoPointLedger(preferences, access))
        val (op, payload) = request()
        fake.failAfterCommit = true
        assertThrows(IllegalStateException::class.java) {
            ingress.applyNative(domain, cutover, op, payload, "alice", "peer", admission, {}, native)
        }
        fake.failAfterCommit = false
        ingress = PointHostIngress(PointOperationInbox(AtomicGroupBlobStore(file) { }, access),
            DittoPointLedger(preferences, access))
        val observed = ingress.reconcileNative(domain, cutover, op, payload, "alice", "peer", admission, native)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, observed.outcome)
        assertEquals(DittoPointLedger.HostMarker.ATTEMPT_RECORDED, observed.marker)
        assertEquals(PointNativeTransaction.Outcome.LOCAL_APPLIED, observed.observation)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            ingress.applyNative(domain, cutover, op, payload, "alice", "peer", admission, {}, native))
        assertEquals(1, fake.pointWrites)
        fake.receipts.remove(PointReceiptCipher(keys).id(PointOperationInbox.operationKey(domain, cutover, op)))
        assertEquals(PointNativeTransaction.Outcome.ABSENT,
            ingress.reconcileNative(domain, cutover, op, payload, "alice", "peer", admission, native).observation)
        val (later, laterPayload) = request(time + 1000, "later")
        assertThrows(IllegalStateException::class.java) {
            ingress.applyNative(domain, cutover, later, laterPayload, "alice", "peer", admission, {}, native)
        }
        assertEquals(1, fake.pointWrites)
    }

    @Test
    fun `failed attempt sync prevents native write and cannot be retried`() {
        val fake = FakeStore()
        val access = PointAccessGate()
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("native-sync", Context.MODE_PRIVATE)
        val native = native(fake, access)
        val ingress = PointHostIngress(PointOperationInbox(AtomicGroupBlobStore(File(temporary.root, "inbox")) { }, access),
            DittoPointLedger(preferences, access))
        val (op, payload) = request()
        assertThrows(IllegalStateException::class.java) {
            ingress.applyNative(domain, cutover, op, payload, "alice", "peer", admission, { error("sync failed") }, native)
        }
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            ingress.applyNative(domain, cutover, op, payload, "alice", "peer", admission, {}, native))
        assertEquals(0, fake.pointWrites)
    }

    @Test
    fun `host golden tombstone validates without canonicalizing payload`() {
        val json = """{"version":1,"document":{"_id":"point","_v":2,"_r":true,"a":"peer","b":1700000000000,"n":1700000000000,"o":1700000600000,"d":"watch","AuthorId":"watch","w":"a-f-G","g":"2.0","p":"m-g","q":"Undefined","r":"\u003cdetail\u003e\u003ccontact callsign=\u0027Point\u0027/\u003e\u003c/detail\u003e","h":1,"i":50,"j":38,"k":1,"l":-77,"visible":false,"f":false,"authorCs":"Point","e":"Point","c":"Point","authorType":"a-f-G","weartakPoint":{"version":1,"owner":"watch","revision":"4531a117db21a45005bd032c6b764fa7231c876f99435fbc69954936961018a6","deleted":true,"deletedAt":1700000001234}}}""".toByteArray()
        assertEquals(580, json.size)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(json)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("31d04b2bd8abfbc3c473aa8ae539e174af9595de72208f73e86e208091dc813c", digest)
        val op = PointOperationV1(PointContractV1.HOST_TO_PLUGIN, PointContractV1.DELETE, "golden-delete-1",
            null, "watch", "point", "4531a117db21a45005bd032c6b764fa7231c876f99435fbc69954936961018a6",
            1700000000000, 1700000001234, null, PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1, json.size)
        val result = PointDeleteMaterializer.materialize(op, json, "watch", "peer")
        assertTrue(result.deleted)
        assertEquals(1700000001234L, result.deletedAt)
        assertThrows(IllegalArgumentException::class.java) {
            PointDeleteMaterializer.materialize(op, json, "watch", "other-peer")
        }
    }
}
