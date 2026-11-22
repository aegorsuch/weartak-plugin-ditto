package com.weartak.plugin.ditto.document

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DittoPointLifecycleTest {
    private val pointAccess = PointAccessGate()
    private fun preferences(): SharedPreferences = RuntimeEnvironment.getApplication()
        .getSharedPreferences("synthetic-point-${UUID.randomUUID()}", Context.MODE_PRIVATE)

    private fun document(
        at: Long = 1_700_000_000_000L,
        author: String = "alice",
        detail: String = "<detail><contact callsign='ALPHA'/></detail>",
    ): Map<String, Any?> = mapOf(
        "_id" to "point-1", "_v" to 2, "_r" to false, "a" to "remote-peer", "d" to author,
        "b" to at, "n" to at, "o" to at + 60_000L, "w" to "a-h-G",
        "g" to "2.0", "p" to "h-g-i-g-o", "q" to "Undefined",
        "j" to 38.0, "l" to -77.0, "i" to 100.0, "h" to 5.0, "k" to 7.0, "r" to detail,
    )

    private fun published(raw: Map<String, Any?>): Map<String, Any?> {
        val doc = DittoCotDocument.decode(raw)
        return raw + (DittoPointLedger.METADATA to mapOf(
            "version" to 1, "owner" to doc.author, "revision" to doc.fingerprint, "deleted" to false,
        ))
    }

    private fun tombstone(raw: Map<String, Any?>): Map<String, Any?> {
        val live = published(raw)
        val metadata = live.getValue(DittoPointLedger.METADATA) as Map<*, *>
        return live + mapOf(
            "_r" to true,
            DittoPointLedger.METADATA to metadata + mapOf("deleted" to true, "deletedAt" to raw.getValue("b")),
        )
    }

    @Test
    fun `successful publication and pending tombstone survive ledger replacement`() {
        val prefs = preferences()
        val ledger = DittoPointLedger(prefs, pointAccess)
        ledger.created("point-1", "alice")
        val writes = mutableListOf<Map<String, Any?>>()
        val errors = mutableListOf<Exception>()
        assertTrue(ledger.publish(document(), writes::add))
        val restarted = DittoPointLedger(prefs, pointAccess)
        assertEquals(1, writes.size)
        assertFalse(restarted.hasPending())
        assertEquals(0L, restarted.generation)
        assertEquals(false, writes.single()["_r"])

        restarted.delete("point-1", "alice", 1_700_000_000_001L)
        assertTrue(restarted.hasPending())
        assertEquals(1L, restarted.generation)
        val afterDeletion = DittoPointLedger(prefs, pointAccess)
        assertTrue(afterDeletion.hasPending())
        afterDeletion.retry(writes::add, errors::add)
        assertTrue(errors.isEmpty())
        assertFalse(afterDeletion.hasPending())
        assertEquals(true, writes.last()["_r"])
        assertEquals(false, writes.last()["visible"])
        assertEquals(false, writes.last()["f"])
        val point = DittoPointIngress(preferences()).decode(writes.last())
        assertTrue(point.deleted)
        assertFalse(afterDeletion.publish(document()) { fail("Deleted point must not publish") })
        assertThrows(IllegalArgumentException::class.java) { afterDeletion.created("point-1", "alice") }
    }

    @Test
    fun `unpublished deletion creates no tombstone and ownership is enforced`() {
        val ledger = DittoPointLedger(preferences(), pointAccess)
        ledger.created("point-1", "alice")
        assertThrows(IllegalArgumentException::class.java) { ledger.delete("point-1", "mallory", 1L) }
        assertThrows(IllegalArgumentException::class.java) { ledger.publish(document(author = "mallory")) {} }
        ledger.delete("point-1", "alice", 1L)
        assertFalse(ledger.hasPending())
        ledger.retry({ fail("Unpublished point must not write") }, { throw it })
        assertFalse(ledger.publish(document()) { fail("Deleted point must not publish") })
    }

    @Test
    fun `legacy point snapshots validate without changing ownership or watermarks`() {
        val localPrefs = preferences()
        val ledger = DittoPointLedger(localPrefs, pointAccess)
        ledger.created("unpublished", "alice")
        ledger.delete("unpublished", "alice", 1L)
        ledger.created("point-1", "alice")
        ledger.publish(document()) {}
        ledger.delete("point-1", "alice", 1_700_000_000_001L)
        val local = localPrefs.all.mapValues { it.value as String }
        DittoPointLedger.validateSnapshot(local)
        assertTrue(ledger.hasPending())
        assertTrue(ledger.owns("unpublished"))

        val remotePrefs = preferences()
        val ingress = DittoPointIngress(remotePrefs)
        ingress.accept(ingress.decode(tombstone(document())))
        val remote = remotePrefs.all.mapValues { it.value as String }
        DittoPointIngress.validateSnapshot(remote)
        assertTrue(ingress.deleted(DittoCotDocument.decode(document())))

        val localKey = local.keys.first()
        assertThrows(IllegalStateException::class.java) {
            DittoPointLedger.validateSnapshot(local - localKey + ("incorrect" to local.getValue(localKey)))
        }
        val remoteKey = remote.keys.single()
        val corrupt = JSONObject(remote.getValue(remoteKey)).put("revision", "invalid").toString()
        assertThrows(IllegalStateException::class.java) {
            DittoPointIngress.validateSnapshot(mapOf(remoteKey to corrupt))
        }
    }

    @Test
    fun `point snapshots enforce record and entry limits`() {
        val oversized = "x".repeat(DittoPointLedger.MAX_RECORD_BYTES + 1)
        assertThrows(IllegalStateException::class.java) {
            DittoPointLedger.validateSnapshot(mapOf("key" to oversized))
        }
        val tooMany = (0..DittoPointIngress.MAX_ENTRIES).associate { it.toString() to "{}" }
        assertThrows(IllegalStateException::class.java) {
            DittoPointIngress.validateSnapshot(tooMany)
        }
    }

    @Test
    fun `legacy empty revision watermark remains conservative across restart`() {
        for (deleted in listOf(false, true)) {
            val prefs = preferences()
            val doc = DittoCotDocument.decode(document())
            val legacy = JSONObject().put("owner", doc.author).put("time", doc.time)
                .put("revision", "").put("deleted", deleted).toString()
            val snapshot = mapOf(doc.key to legacy)
            DittoPointIngress.validateSnapshot(snapshot)
            assertTrue(prefs.edit().putString(doc.key, legacy).commit())
            val ingress = DittoPointIngress(prefs)
            assertFalse(ingress.accept(ingress.decode(published(document()))))
            val newer = ingress.decode(published(document(at = doc.time + 1)))
            assertEquals(!deleted, ingress.accept(newer))
            if (deleted) assertTrue(ingress.deleted(doc))
        }
    }

    @Test
    fun `local revisions cannot roll back change origin or conflict at equal time`() {
        val ledger = DittoPointLedger(preferences(), pointAccess)
        ledger.created("point-1", "alice")
        ledger.publish(document()) {}
        assertFalse(ledger.publish(document(at = 1_699_999_999_999L)) { fail("Old revision must not publish") })
        assertThrows(IllegalArgumentException::class.java) {
            ledger.publish(document(detail = "<detail><contact callsign='BRAVO'/></detail>")) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            ledger.publish(document(at = 1_700_000_000_001L) + ("a" to "other-peer")) {}
        }
        assertThrows(IllegalArgumentException::class.java) { ledger.publish(document() + ("w" to "a-f-G-U-C")) {} }
    }

    @Test
    fun `preexisting ledger instances observe newer writes before publishing`() {
        val prefs = preferences()
        val first = DittoPointLedger(prefs, pointAccess)
        val second = DittoPointLedger(prefs, pointAccess)
        val writes = mutableListOf<Map<String, Any?>>()
        first.created("point-1", "alice")
        first.publish(document(), writes::add)
        first.publish(document(at = 1_700_000_000_002L), writes::add)
        assertFalse(second.publish(document(at = 1_700_000_000_001L)) { fail("old revision must not write") })
        assertEquals(2, writes.size)
        first.delete("point-1", "alice", 1_700_000_000_003L)
        assertFalse(second.publish(document(at = 1_700_000_000_004L)) { fail("deleted point must not write") })
        assertEquals(2, writes.size)
    }

    @Test
    fun `preexisting ingress instances observe newer watermarks`() {
        val prefs = preferences()
        val first = DittoPointIngress(prefs, pointAccess)
        val second = DittoPointIngress(prefs, pointAccess)
        assertTrue(first.accept(first.decode(published(document(at = 1_700_000_000_002L)))))
        assertFalse(second.accept(second.decode(published(document(at = 1_700_000_000_001L)))))
    }

    @Test
    fun `first hydration writes only acknowledged original documents while offline`() {
        val prefs = preferences()
        val source = DittoPointLedger(prefs, PointAccessGate())
        val live = document() + ("_id" to "live")
        val tomb = document(at = 1_700_000_000_010L) + ("_id" to "tomb")
        source.created("live", "alice")
        source.publish(live) {}
        source.created("tomb", "alice")
        source.publish(tomb) {}
        source.delete("tomb", "alice", 1_700_000_000_011L)
        source.created("unpublished-delete", "alice")
        source.delete("unpublished-delete", "alice", 1_700_000_000_012L)

        val tombKey = DittoCotDocument.digest("tomb")
        val savedTomb = JSONObject(checkNotNull(prefs.getString(tombKey, null)))
            .put("pending", false)
        savedTomb.remove("directNeverDispatched")
        assertTrue(prefs.edit().putString(tombKey, savedTomb.toString()).commit())
        val original = prefs.all.mapValues { it.value as String }
        val access = PointAccessGate()
        val ledger = DittoPointLedger(prefs, access)
        val native = linkedMapOf<String, Map<String, Any?>>()
        val calls = mutableListOf<String>()
        var online = false
        var hydrating = false
        val writer = DittoPointWriter(access) { value ->
            if (hydrating) check(!online) { "Hydration must precede sync" }
            val uid = value["_id"] as String
            calls += uid
            native[uid] = value.toMap()
            val id = DittoDocumentId(uid)
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "mapitem")))
        }
        var begun = false
        var complete = false
        hydrating = true
        ledger.hydrateOriginal(original, { begun = true }, writer::write, { complete = true })
        hydrating = false
        assertTrue(begun && complete)
        assertEquals(setOf("live", "tomb"), native.keys)
        assertEquals(listOf("live", "tomb"), calls.sorted())
        assertEquals("remote-peer", native.getValue("live")["a"])
        assertEquals(1_700_000_000_000L, native.getValue("live")["b"])
        assertEquals(live["r"], native.getValue("live")["r"])
        assertEquals(true, native.getValue("tomb")["_r"])
        assertEquals("remote-peer", native.getValue("tomb")["a"])
        assertFalse(ledger.hasPending())

        val restartAccess = PointAccessGate()
        val restarted = DittoPointLedger(prefs, restartAccess)
        assertThrows(IllegalStateException::class.java) {
            restarted.hydrateOriginal(original, { check(!complete) }, {
                fail("completed hydration must not reseed")
            }, { fail("completed hydration cannot be repeated") })
        }
        assertEquals(2, calls.size)

        val edit = live + mapOf(
            "b" to 1_700_000_000_020L,
            "n" to 1_700_000_000_020L,
            "o" to 1_700_000_060_020L,
            "r" to "<detail><contact callsign='EDITED'/></detail>",
        )
        online = true
        assertTrue(ledger.publish(edit, writer::write))
        val previousCalls = calls.size
        assertThrows(IllegalStateException::class.java) {
            ledger.hydrateOriginal(original, { fail("edited data cannot start another hydration") },
                { fail("active edits must not be overwritten") }, { fail("must not complete") })
        }
        assertEquals(previousCalls, calls.size)
        assertEquals(1_700_000_000_020L, DittoCotDocument.decode(native.getValue("live")).time)
    }

    @Test
    fun `failed or revoked hydration stays globally fenced without replay`() {
        val prefs = preferences()
        val source = DittoPointLedger(prefs, PointAccessGate())
        val first = document() + ("_id" to "first")
        val second = document(at = 1_700_000_000_010L) + ("_id" to "second")
        source.created("first", "alice")
        source.publish(first) {}
        source.created("second", "alice")
        source.publish(second) {}
        val original = prefs.all.mapValues { it.value as String }
        val access = PointAccessGate()
        val ledger = DittoPointLedger(prefs, access)
        var valid = true
        var attempts = 0
        val writer = DittoPointWriter(access) {
            attempts++
            valid = false
            throw IllegalStateException("binding lost during native write")
        }
        var completed = false
        assertThrows(IllegalStateException::class.java) {
            ledger.hydrateOriginal(original, {}, writer::write, { completed = true })
        }
        assertFalse(completed)
        assertEquals(1, attempts)
        assertThrows(IllegalStateException::class.java) {
            ledger.hydrateOriginal(original, {}, writer::write, { fail("must remain incomplete") })
        }
        assertEquals(1, attempts)
        assertThrows(IllegalStateException::class.java) {
            ledger.publish(second + ("b" to 1_700_000_000_020L)) { fail("incomplete batch must fence all points") }
        }
    }

    @Test
    fun `point watermarks reject rollback conflicts and resurrection across restart`() {
        val prefs = preferences()
        val ingress = DittoPointIngress(prefs)
        val live = published(document())
        assertTrue(ingress.accept(ingress.decode(live)))
        assertFalse(ingress.accept(ingress.decode(published(document(at = 1_699_999_999_999L)))))
        val conflict = published(document(detail = "<detail><contact callsign='BRAVO'/></detail>"))
        assertFalse(ingress.accept(ingress.decode(conflict)))
        assertThrows(IllegalArgumentException::class.java) {
            ingress.accept(ingress.decode(published(document(author = "mallory"))))
        }
        val removed = tombstone(document())
        assertTrue(ingress.accept(ingress.decode(removed)))
        val restarted = DittoPointIngress(prefs)
        assertTrue(restarted.deleted(DittoCotDocument.decode(document())))
        assertTrue(restarted.accept(restarted.decode(removed)))
        assertFalse(restarted.accept(restarted.decode(published(document(at = 1_700_000_000_002L)))))
        assertFalse(restarted.accept(restarted.decode(tombstone(document(at = 1_700_000_000_002L)))))
    }

    @Test
    fun `tombstone replay requires identical deletion time and legacy ambiguity is rejected`() {
        val prefs = preferences()
        val ingress = DittoPointIngress(prefs)
        val first = tombstone(document())
        assertTrue(ingress.accept(ingress.decode(first)))
        val metadata = first.getValue(DittoPointLedger.METADATA) as Map<*, *>
        val conflicting = first + (DittoPointLedger.METADATA to
            metadata + ("deletedAt" to 1_700_000_000_001L))
        val restarted = DittoPointIngress(prefs)
        assertFalse(restarted.accept(restarted.decode(conflicting)))
        assertTrue(restarted.accept(restarted.decode(first)))

        val doc = DittoCotDocument.decode(document())
        val legacyPrefs = preferences()
        val legacy = JSONObject().put("owner", doc.author).put("time", doc.time)
            .put("revision", doc.fingerprint).put("deleted", true).toString()
        assertTrue(legacyPrefs.edit().putString(doc.key, legacy).commit())
        DittoPointIngress.validateSnapshot(mapOf(doc.key to legacy))
        val legacyIngress = DittoPointIngress(legacyPrefs)
        assertFalse(legacyIngress.accept(legacyIngress.decode(first)))
        assertTrue(legacyIngress.deleted(doc))
    }

    @Test
    fun `ingress rejects inconsistent or forged point metadata`() {
        val ingress = DittoPointIngress(preferences())
        val live = published(document())
        val metadata = live.getValue(DittoPointLedger.METADATA) as Map<*, *>
        val invalid = listOf(
            live - DittoPointLedger.METADATA,
            live + ("_r" to true),
            live + (DittoPointLedger.METADATA to metadata + ("owner" to "mallory")),
            live + (DittoPointLedger.METADATA to metadata + ("revision" to "wrong")),
            live + (DittoPointLedger.METADATA to metadata + ("version" to 2)),
            live + ("w" to "a-f-G-U-C"),
            tombstone(document()) + (DittoPointLedger.METADATA to metadata + mapOf("deleted" to true, "deletedAt" to 1L)),
        )
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { ingress.decode(it) } }
    }

    @Test
    fun `failed persistence poisons watermark and ledger access`() {
        val ingressPrefs = FailOncePreferences(preferences())
        val ingressAccess = PointAccessGate()
        val ingress = DittoPointIngress(ingressPrefs, ingressAccess)
        val point = ingress.decode(published(document()))
        ingressPrefs.failNext = true
        assertThrows(IllegalStateException::class.java) { ingress.accept(point) }
        assertThrows(IllegalStateException::class.java) { ingress.accept(point) }
        assertThrows(IllegalStateException::class.java) { DittoPointIngress(ingressPrefs, ingressAccess) }

        val localPrefs = FailOncePreferences(preferences())
        val ledger = DittoPointLedger(localPrefs, pointAccess)
        ledger.created("point-1", "alice")
        ledger.publish(document()) {}
        localPrefs.failNext = true
        assertThrows(IllegalStateException::class.java) { ledger.delete("point-1", "alice", 1L) }
        assertThrows(IllegalStateException::class.java) { ledger.hasPending() }
        assertThrows(IllegalStateException::class.java) { ledger.delete("point-1", "alice", 1L) }
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(localPrefs, pointAccess) }
    }

    @Test
    fun `invalid persistent state blocks startup without revealing data`() {
        val prefs = preferences()
        prefs.edit().putString("bad-key", "private-synthetic").commit()
        val error = assertThrows(IllegalStateException::class.java) { DittoPointIngress(prefs) }
        assertFalse(error.message.orEmpty().contains("private-synthetic"))
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(prefs, pointAccess) }

        val wrongType = preferences()
        wrongType.edit().putInt("bad-key", 1).commit()
        assertThrows(IllegalStateException::class.java) { DittoPointIngress(wrongType) }

        val local = preferences()
        val ledger = DittoPointLedger(local, pointAccess)
        ledger.created("point-1", "alice")
        ledger.publish(document()) {}
        val localKey = local.all.keys.single()
        val corruptLocal = JSONObject(local.getString(localKey, null)!!).put("owner", "mallory")
        local.edit().putString(localKey, corruptLocal.toString()).commit()
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(local, pointAccess) }

        val incoming = preferences()
        val ingress = DittoPointIngress(incoming)
        ingress.accept(ingress.decode(published(document())))
        val incomingKey = incoming.all.keys.single()
        val corruptWatermark = JSONObject(incoming.getString(incomingKey, null)!!).put("revision", "invalid")
        incoming.edit().putString(incomingKey, corruptWatermark.toString()).commit()
        assertThrows(IllegalStateException::class.java) { DittoPointIngress(incoming) }
    }

    @Test
    fun `local identity and persisted owner reject sensitive enrollment text`() {
        val sensitive = "#weartakcommand enrollserver placeholder-secret"
        val local = preferences()
        val ledger = DittoPointLedger(local, pointAccess)
        assertThrows(IllegalArgumentException::class.java) { ledger.created(sensitive, "alice") }
        assertThrows(IllegalArgumentException::class.java) { ledger.created("point-1", sensitive) }
        ledger.created("point-1", "alice")
        val key = local.all.keys.single()
        val corrupt = JSONObject(local.getString(key, null)!!).put("owner", sensitive)
        local.edit().putString(key, corrupt.toString()).commit()
        val error = assertThrows(IllegalStateException::class.java) { DittoPointLedger(local, pointAccess) }
        assertFalse(error.message.orEmpty().contains("placeholder-secret"))
    }

    private class FailOncePreferences(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        var failNext = false

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    editor.putString(key, value)
                    return this
                }

                override fun remove(key: String?): SharedPreferences.Editor {
                    editor.remove(key)
                    return this
                }

                override fun commit(): Boolean {
                    val result = editor.commit()
                    if (failNext) {
                        failNext = false
                        return false
                    }
                    return result
                }
            }
        }
    }
}
