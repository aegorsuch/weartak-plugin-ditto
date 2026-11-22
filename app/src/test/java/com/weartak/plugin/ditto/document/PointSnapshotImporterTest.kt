// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.Context
import android.content.SharedPreferences
import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PointSnapshotImporterTest {
    @get:Rule val folder = TemporaryFolder()
    private val access = PointAccessGate()

    private class Marker : GroupBlobStore {
        var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private fun preferences() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("point-import-${UUID.randomUUID()}", Context.MODE_PRIVATE)

    private val point = DittoCotDocument("point", "peer", "alice", 1700000000000, 1700000000001, "a-h-G", "")
    private val local = mapOf(
        DittoCotDocument.digest("unpublished") to """{"uid":"unpublished","owner":"alice","deleted":true}""",
    )
    private val watermarks = mapOf(
        point.key to """{"owner":"alice","time":1700000000000,"revision":"","deleted":true}""",
    )

    private fun snapshots(): PointSnapshotStore =
        PointSnapshotStore(File(folder.root, "snapshot")) { }.also { it.stage(local, watermarks) }

    private fun importer(
        snapshots: PointSnapshotStore,
        marker: Marker,
        localPrefs: SharedPreferences,
        remotePrefs: SharedPreferences,
        sync: () -> Unit = {},
        guard: (() -> Unit) -> Unit = { it() },
        gate: PointAccessGate = access,
    ) = PointSnapshotImporter(snapshots, marker, localPrefs, remotePrefs, sync, { true }, guard, gate)

    @Test
    fun `imports paired records and preserves unrelated existing ownership`() {
        val source = snapshots()
        val marker = Marker()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        val extra = DittoPointLedger(localPrefs, access)
        extra.created("existing", "alice")
        var syncs = 0
        val importer = importer(source, marker, localPrefs, remotePrefs, { syncs++ })
        importer.import()
        assertEquals(1, syncs)
        assertTrue(extra.owns("unpublished"))
        val imported = DittoPointLedger(localPrefs, access)
        assertTrue(imported.owns("existing"))
        assertTrue(imported.owns("unpublished"))
        assertFalse(imported.hasPending())
        assertTrue(DittoPointIngress(remotePrefs, access).deleted(point))
        assertEquals(local.values.single(), localPrefs.getString(local.keys.single(), null))
        assertEquals(watermarks.values.single(), remotePrefs.getString(point.key, null))
        importer.import()
        assertEquals(2, syncs)
    }

    @Test
    fun `imported legacy pending live points and tombstones fence same UID`() {
        for (deleted in listOf(false, true)) {
            val sourcePrefs = preferences()
            val source = DittoPointLedger(sourcePrefs, PointAccessGate())
            val document = mapOf(
                "_id" to "legacy", "_v" to 2, "_r" to false, "a" to "historical-peer", "d" to "alice",
                "b" to 1700000000000L, "n" to 1700000000000L, "o" to 1700000060000L, "w" to "a-h-G",
                "g" to "2.0", "p" to "h-g-i-g-o", "q" to "Undefined",
                "j" to 38.0, "l" to -77.0, "i" to 100.0, "h" to 5.0, "k" to 7.0,
                "r" to "<detail><contact callsign='ALICE'/></detail>",
            )
            source.created("legacy", "alice")
            source.publish(document) {}
            if (deleted) source.delete("legacy", "alice", 1700000000001L)
            val key = DittoCotDocument.digest("legacy")
            val legacy = JSONObject(checkNotNull(sourcePrefs.getString(key, null))).put("pending", true)
            legacy.remove("directNeverDispatched")
            val snapshots = PointSnapshotStore(File(folder.root, "legacy-${UUID.randomUUID()}")) {}
            snapshots.stage(mapOf(key to legacy.toString()), emptyMap())
            val destination = preferences()
            val gate = PointAccessGate(requireInbox = true)
            PointOperationInbox(Marker(), gate)
            val priorLedger = DittoPointLedger(destination, gate)
            gate.runtime { gate.checkTransactionWrite("legacy") }
            importer(snapshots, Marker(), destination, preferences(), gate = gate).import()
            assertThrows(IllegalStateException::class.java) {
                gate.runtime { gate.checkTransactionWrite("legacy") }
            }
            assertTrue(priorLedger.hasPending())
            gate.runtime { gate.checkTransactionWrite("other") }
            assertThrows(IllegalStateException::class.java) {
                gate.runtime { gate.checkTransactionWrite("legacy") }
            }
            assertFalse(priorLedger.hasRetryablePending())
            var failure: Exception? = null
            priorLedger.retry({ fail("legacy pending record must not write") }) { failure = it }
            assertTrue(failure is IllegalStateException)
            assertThrows(IllegalStateException::class.java) { priorLedger.publish(document) { fail("must not write") } }
            assertThrows(IllegalStateException::class.java) { priorLedger.delete("legacy", "alice", 1700000000002L) }
            val replacement = DittoPointLedger(destination, gate)
            failure = null
            replacement.retry({ fail("legacy pending record must not retry") }) { failure = it }
            assertTrue(failure is IllegalStateException)
            assertEquals(legacy.toString(), destination.getString(key, null))

            val forged = JSONObject(legacy.toString()).put("directNeverDispatched", true)
            val untrustedProvenance = PointSnapshotStore(File(folder.root, "untrusted-${UUID.randomUUID()}")) {}
            untrustedProvenance.stage(mapOf(key to forged.toString()), emptyMap())
            val untouched = preferences()
            assertThrows(IllegalStateException::class.java) {
                importer(untrustedProvenance, Marker(), untouched, preferences(), gate = PointAccessGate()).import()
            }
            assertTrue(untouched.all.isEmpty())
        }
    }

    @Test
    fun `completed marker cannot hide lost imported records`() {
        val source = snapshots()
        val marker = Marker()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        val importer = importer(source, marker, localPrefs, remotePrefs)
        importer.import()
        assertTrue(remotePrefs.edit().remove(point.key).commit())
        assertThrows(IllegalStateException::class.java) { importer.import() }
        assertTrue(String(checkNotNull(marker.value)).startsWith("complete:"))
    }

    @Test
    fun `interrupted second store remains pending and exact retry completes`() {
        val source = snapshots()
        val marker = Marker()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        val failed = object : SharedPreferences by remotePrefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = remotePrefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            importer(source, marker, localPrefs, failed).import()
        }
        assertTrue(String(checkNotNull(marker.value)).startsWith("pending:"))
        assertThrows(IllegalStateException::class.java) { DittoPointLedger(localPrefs, access) }
        assertTrue(remotePrefs.all.isEmpty())
        val restarted = PointAccessGate()
        importer(source, marker, localPrefs, remotePrefs, gate = restarted).import()
        assertTrue(String(checkNotNull(marker.value)).startsWith("complete:"))
        assertTrue(DittoPointIngress(remotePrefs, restarted).deleted(point))
    }

    @Test
    fun `conflicts and revoked guard do not overwrite existing records`() {
        val source = snapshots()
        val marker = Marker()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        val key = local.keys.single()
        val original = """{"uid":"unpublished","owner":"alice","deleted":false}"""
        assertTrue(localPrefs.edit().putString(key, original).commit())
        assertThrows(IllegalStateException::class.java) {
            importer(source, marker, localPrefs, remotePrefs).import()
        }
        assertNull(marker.value)
        assertEquals(original, localPrefs.getString(key, null))
        assertThrows(IllegalStateException::class.java) {
            importer(source, marker, localPrefs, remotePrefs, guard = { }).import()
        }
        assertEquals(original, localPrefs.getString(key, null))
    }

    @Test
    fun `revocation during import keeps durable marker pending`() {
        val source = snapshots()
        val marker = Marker()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        var valid = true
        val importer = PointSnapshotImporter(
            source, marker, localPrefs, remotePrefs,
            { valid = false }, { valid }, { it() }, access,
        )
        assertThrows(IllegalStateException::class.java) { importer.import() }
        assertTrue(String(checkNotNull(marker.value)).startsWith("pending:"))
        importer(source, marker, localPrefs, remotePrefs, gate = PointAccessGate()).import()
        assertTrue(String(checkNotNull(marker.value)).startsWith("complete:"))
    }

    @Test
    fun `runtime and import exclude each other without waiting under storage lock`() {
        val source = snapshots()
        val localPrefs = preferences()
        val remotePrefs = preferences()
        val ledger = DittoPointLedger(localPrefs, access)
        val ingress = DittoPointIngress(remotePrefs, access)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val importer = importer(source, Marker(), localPrefs, remotePrefs, sync = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        })
        try {
            val running = executor.submit { importer.import() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { ledger.owns("unpublished") }
            assertThrows(IllegalStateException::class.java) { ingress.deleted(point) }
            assertThrows(IllegalStateException::class.java) { access.claimNative() }
            release.countDown()
            running.get(5, TimeUnit.SECONDS)
            assertTrue(ledger.owns("unpublished"))
            assertTrue(ingress.deleted(point))
            access.runtime {
                assertThrows(IllegalStateException::class.java) { importer.import() }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `native admission permanently blocks import until shutdown proof exists`() {
        val source = snapshots()
        val gate = PointAccessGate()
        gate.claimNative()
        assertThrows(IllegalStateException::class.java) {
            importer(source, Marker(), preferences(), preferences(), gate = gate).import()
        }
    }

    @Test
    fun `concurrent runtime point operations serialize`() {
        val gate = PointAccessGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit {
                gate.runtime {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = executor.submit<Int> {
                secondStarted.countDown()
                gate.runtime { 42 }
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertFalse(second.isDone)
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            assertEquals(42, second.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
