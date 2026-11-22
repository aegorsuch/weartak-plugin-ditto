// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.ditto.syncDirectory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

internal class PointSnapshot(
    val local: Map<String, String>,
    val watermarks: Map<String, String>,
)

/** Staging alone proves neither snapshot completeness nor host acknowledgment. */
internal class PointSnapshotStore(
    private val file: File,
    private val syncParent: (File) -> Unit = ::syncDirectory,
) {
    private val pending = File(file.path + ".new")

    fun stage(local: Map<String, String>, watermarks: Map<String, String>) = synchronized(lock) {
        val snapshot = PointSnapshot(local.toMap(), watermarks.toMap())
        validate(snapshot)
        val previous = readLocked()
        if (previous != null) {
            check(same(previous, snapshot)) { "Point snapshot already staged" }
            return@synchronized
        }
        try {
            FileOutputStream(pending).use { stream ->
                val digest = MessageDigest.getInstance("SHA-256")
                val output = DataOutputStream(BufferedOutputStream(DigestOutputStream(stream, digest)))
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                writeRecords(output, snapshot.local)
                writeRecords(output, snapshot.watermarks)
                output.flush()
                stream.write(digest.digest())
                stream.fd.sync()
            }
            Files.move(
                pending.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
            syncParent(checkNotNull(file.absoluteFile.parentFile))
        } finally {
            Files.deleteIfExists(pending.toPath())
        }
        check(readLocked()?.let { same(it, snapshot) } == true) { "Point snapshot readback failed" }
    }

    fun read(): PointSnapshot? = synchronized(lock) { readLocked() }

    private fun readLocked(): PointSnapshot? {
        syncParent(checkNotNull(file.absoluteFile.parentFile))
        check(!pending.exists()) { "Point snapshot staging interrupted" }
        if (!file.exists()) return null
        check(file.length() <= MAX_FILE_BYTES) { "Point snapshot too large" }
        val digest = MessageDigest.getInstance("SHA-256")
        val digestInput = DigestInputStream(BufferedInputStream(FileInputStream(file)), digest)
        val snapshot = DataInputStream(digestInput).use { input ->
            check(input.readInt() == MAGIC && input.readInt() == VERSION) { "Invalid point snapshot" }
            val local = readRecords(input, DittoPointLedger.MAX_ENTRIES, DittoPointLedger.MAX_RECORD_BYTES)
            val watermarks = readRecords(input, DittoPointIngress.MAX_ENTRIES, DittoPointIngress.MAX_BYTES)
            digestInput.on(false)
            val expected = ByteArray(32)
            input.readFully(expected)
            check(MessageDigest.isEqual(digest.digest(), expected)) { "Invalid point snapshot" }
            check(input.read() == -1) { "Invalid point snapshot" }
            PointSnapshot(local, watermarks)
        }
        validate(snapshot)
        return snapshot
    }

    private fun writeRecords(output: DataOutputStream, records: Map<String, String>) {
        output.writeInt(records.size)
        records.toSortedMap().forEach { (key, value) ->
            val keyBytes = encode(key)
            val valueBytes = encode(value)
            output.writeInt(keyBytes.size)
            output.write(keyBytes)
            output.writeInt(valueBytes.size)
            output.write(valueBytes)
        }
    }

    private fun readRecords(input: DataInputStream, maxEntries: Int, maxRecordBytes: Int): Map<String, String> {
        val count = input.readInt()
        check(count in 0..maxEntries) { "Invalid point snapshot" }
        val records = LinkedHashMap<String, String>()
        repeat(count) {
            val key = readString(input, 64)
            val value = readString(input, maxRecordBytes)
            check(records.put(key, value) == null) { "Invalid point snapshot" }
        }
        return records
    }

    private fun readString(input: DataInputStream, maximum: Int): String {
        val size = input.readInt()
        check(size in 0..maximum) { "Invalid point snapshot" }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun encode(value: String): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(value))
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun validate(snapshot: PointSnapshot) {
        DittoPointLedger.validateSnapshot(snapshot.local)
        DittoPointIngress.validateSnapshot(snapshot.watermarks)
    }

    private fun same(left: PointSnapshot, right: PointSnapshot): Boolean =
        left.local == right.local && left.watermarks == right.watermarks

    companion object {
        private val lock = Any()
        private const val MAGIC = 0x57545053
        private const val VERSION = 1
        private const val MAX_FILE_BYTES = 18L * 1024 * 1024
    }
}
