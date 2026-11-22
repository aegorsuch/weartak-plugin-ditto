// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.Context
import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PointSnapshotFrameTest {
    @get:Rule val folder = TemporaryFolder()
    private val localKey = DittoCotDocument.digest("point")
    private val remoteKey = DittoCotDocument.digest("peer\u0000point")
    private val local = """{"uid":"point","owner":"alice","deleted":true,"extra":"é"}"""
    private val remote = """{"owner":"alice","time":1700000000000,"revision":"","deleted":true}"""

    private fun frame(
        local: List<Pair<String, ByteArray>>,
        remote: List<Pair<String, ByteArray>>,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.write("WTPAIR01".toByteArray(Charsets.US_ASCII))
            output.writeInt(1)
            output.writeInt(local.size)
            output.writeInt(remote.size)
            (local + remote).forEach { (key, value) ->
                output.write(key.toByteArray(Charsets.US_ASCII))
                output.writeInt(value.size)
                output.write(value)
            }
        }
        return bytes.toByteArray()
    }

    private fun store() = PointSnapshotStore(File(folder.root, "snapshot")) { }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test
    fun `authenticated framed pair stages exact original records`() {
        val bytes = frame(listOf(localKey to local.toByteArray()), listOf(remoteKey to remote.toByteArray()))
        val store = store()
        PointSnapshotFrame.stage(ByteArrayInputStream(bytes), bytes.size.toLong(), 1, 1, digest(bytes), store) { true }
        val snapshot = checkNotNull(store.read())
        assertEquals(local, snapshot.local[localKey])
        assertEquals(remote, snapshot.watermarks[remoteKey])
    }

    @Test
    fun `wrong digest length count or trailing bytes never stage`() {
        val bytes = frame(listOf(localKey to local.toByteArray()), listOf(remoteKey to remote.toByteArray()))
        val store = store()
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(bytes), bytes.size.toLong(), 1, 1, ByteArray(32), store) { true }
        }
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(bytes), bytes.size.toLong() + 1, 1, 1, digest(bytes), store) { true }
        }
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(bytes), bytes.size.toLong(), 0, 1, digest(bytes), store) { true }
        }
        val trailing = bytes + byteArrayOf(0)
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(trailing), trailing.size.toLong(), 1, 1, digest(trailing), store) { true }
        }
        assertNull(store.read())
    }

    @Test
    fun `invalid UTF8 and duplicate keys fail closed`() {
        val malformed = frame(listOf(localKey to byteArrayOf(0xc3.toByte(), 0x28)), emptyList())
        val store = store()
        assertThrows(Exception::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(malformed), malformed.size.toLong(), 1, 0, digest(malformed), store) { true }
        }
        val value = local.toByteArray()
        val duplicate = frame(listOf(localKey to value, localKey to value), emptyList())
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(duplicate), duplicate.size.toLong(), 2, 0, digest(duplicate), store) { true }
        }
        assertNull(store.read())
    }

    @Test
    fun `invalid metadata closes source without staging`() {
        val source = object : ByteArrayInputStream(ByteArray(0)) {
            var closed = false
            override fun close() { closed = true; super.close() }
        }
        val staged = store()
        assertThrows(IllegalArgumentException::class.java) {
            PointSnapshotFrame.stage(source, 19, 0, 0, ByteArray(32), staged) { true }
        }
        assertTrue(source.closed)
        assertNull(staged.read())
    }

    @Test
    fun `unsorted keys and oversized record fail without staging`() {
        val value = local.toByteArray()
        val keys = listOf(DittoCotDocument.digest("one"), DittoCotDocument.digest("two")).sortedDescending()
        val unsorted = frame(keys.map { it to value }, emptyList())
        val staged = store()
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(unsorted), unsorted.size.toLong(), 2, 0, digest(unsorted), staged) { true }
        }
        val oversized = frame(
            listOf(localKey to ByteArray(DittoPointLedger.MAX_RECORD_BYTES + 1)), emptyList(),
        )
        assertThrows(IllegalStateException::class.java) {
            PointSnapshotFrame.stage(ByteArrayInputStream(oversized), oversized.size.toLong(), 1, 0, digest(oversized), staged) { true }
        }
        assertNull(staged.read())
    }

    @Test
    fun `framed snapshots import into usable point stores`() {
        val frameBytes = frame(listOf(localKey to local.toByteArray()), listOf(remoteKey to remote.toByteArray()))
        val staged = store()
        PointSnapshotFrame.stage(
            ByteArrayInputStream(frameBytes), frameBytes.size.toLong(), 1, 1, digest(frameBytes), staged,
        ) { true }
        val context = RuntimeEnvironment.getApplication()
        val localPrefs = context.getSharedPreferences("framed-local-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val remotePrefs = context.getSharedPreferences("framed-remote-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val marker = object : GroupBlobStore {
            var bytes: ByteArray? = null
            override fun read(): ByteArray? = bytes?.copyOf()
            override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
        }
        PointSnapshotImporter(staged, marker, localPrefs, remotePrefs, {}, { true }, { it() }).import()
        assertTrue(DittoPointLedger(localPrefs).owns("point"))
        val doc = DittoCotDocument("point", "peer", "alice", 1700000000000, 1700000000001, "a-h-G", "")
        assertTrue(DittoPointIngress(remotePrefs).deleted(doc))
    }
}
