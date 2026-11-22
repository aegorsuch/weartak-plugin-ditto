// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PointSnapshotStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private fun store(file: File) = PointSnapshotStore(file) { }

    private fun local(): Map<String, String> {
        val record = """{"uid":"unpublished","owner":"alice","deleted":true}"""
        return mapOf(DittoCotDocument.digest("unpublished") to record)
    }

    private fun watermarks(): Map<String, String> {
        val record = """{"owner":"alice","time":1700000000000,"revision":"","deleted":true}"""
        return mapOf(DittoCotDocument.digest("peer\u0000point") to record)
    }

    @Test
    fun `staged snapshots survive reopening without changing records`() {
        val file = File(folder.root, "snapshot")
        val store = store(file)
        val local = local()
        val watermarks = watermarks()
        store.stage(local, watermarks)
        val saved = checkNotNull(store(file).read())
        assertEquals(local, saved.local)
        assertEquals(watermarks, saved.watermarks)
        store.stage(local, watermarks)
        assertThrows(IllegalStateException::class.java) {
            store.stage(emptyMap(), watermarks)
        }
        assertEquals(local, checkNotNull(store.read()).local)
    }

    @Test
    fun `invalid and interrupted staging fails closed`() {
        val file = File(folder.root, "snapshot")
        val store = store(file)
        val local = local()
        val key = local.keys.single()
        val invalid = JSONObject(local.getValue(key)).put("owner", "").toString()
        assertThrows(IllegalStateException::class.java) {
            store.stage(mapOf(key to invalid), watermarks())
        }
        assertNull(store.read())
        File(file.path + ".new").writeText("incomplete")
        assertThrows(IllegalStateException::class.java) { store.stage(local, watermarks()) }
        assertThrows(IllegalStateException::class.java) { store.read() }
    }

    @Test
    fun `corrupted staged snapshot fails closed`() {
        val file = File(folder.root, "snapshot")
        val store = store(file)
        store.stage(local(), watermarks())
        file.appendBytes(byteArrayOf(1))
        assertThrows(IllegalStateException::class.java) { store.read() }
    }

    @Test
    fun `well formed but altered snapshot fails integrity check`() {
        val file = File(folder.root, "snapshot")
        val store = store(file)
        store.stage(local(), watermarks())
        val bytes = file.readBytes()
        val marker = "alice".toByteArray()
        val index = bytes.indices.first { start ->
            start + marker.size <= bytes.size &&
                marker.indices.all { bytes[start + it] == marker[it] }
        }
        bytes[index + marker.size - 1] = 'a'.code.toByte()
        file.writeBytes(bytes)
        assertThrows(IllegalStateException::class.java) { store.read() }
    }

    @Test
    fun `snapshots larger than group storage limit remain readable`() {
        val local = (0 until 8).associate { index ->
            val uid = "point-$index"
            val record = JSONObject().put("uid", uid).put("owner", "alice").put("deleted", false)
                .put("extra", "x".repeat(300_000)).toString()
            DittoCotDocument.digest(uid) to record
        }
        val store = store(File(folder.root, "large-snapshot"))
        store.stage(local, watermarks())
        assertEquals(local, checkNotNull(store.read()).local)
    }

    @Test
    fun `both stores accept their aggregate byte limits without truncation`() {
        var remaining = DittoPointLedger.MAX_TOTAL_BYTES
        val local = mutableMapOf<String, String>()
        var index = 0
        while (remaining > 0) {
            val uid = "point-${index++}"
            val prefix = """{"uid":"$uid","owner":"alice","deleted":false,"extra":""""
            val suffix = """"}"""
            val size = minOf(remaining, DittoPointLedger.MAX_RECORD_BYTES)
            val record = prefix + "x".repeat(size - prefix.length - suffix.length) + suffix
            local[DittoCotDocument.digest(uid)] = record
            remaining -= size
        }
        val watermarkPrefix = """{"owner":"alice","time":1700000000000,"revision":"","deleted":true,"extra":""""
        val watermarkSuffix = """"}"""
        val watermarkSize = DittoPointIngress.MAX_BYTES / 2
        val watermark = watermarkPrefix +
            "x".repeat(watermarkSize - watermarkPrefix.length - watermarkSuffix.length) + watermarkSuffix
        val watermarks = mapOf(
            DittoCotDocument.digest("peer\u0000first") to watermark,
            DittoCotDocument.digest("peer\u0000second") to watermark,
        )
        val store = store(File(folder.root, "maximum-snapshot"))
        store.stage(local, watermarks)
        val saved = checkNotNull(store.read())
        assertEquals(local, saved.local)
        assertEquals(watermarks, saved.watermarks)
    }

    @Test
    fun `directory sync failure blocks staging and retries sync before read`() {
        val file = File(folder.root, "snapshot")
        var calls = 0
        var fail = true
        val store = PointSnapshotStore(file) {
            calls++
            if (calls == 2 && fail) throw IllegalStateException("synthetic sync failure")
        }
        assertThrows(IllegalStateException::class.java) { store.stage(local(), watermarks()) }
        assertTrue(file.exists())
        fail = false
        store.stage(local(), watermarks())
        assertEquals(local(), checkNotNull(store.read()).local)
        assertTrue(calls >= 4)
    }
}
