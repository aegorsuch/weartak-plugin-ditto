// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.DigestInputStream
import java.security.MessageDigest

/** Callers must bound blocking reads and authenticate the transfer metadata. */
internal object PointSnapshotFrame {
    const val MAX_FRAME_BYTES = 17_612_820
    private val MAGIC = "WTPAIR01".toByteArray(Charsets.US_ASCII)
    private val keyPattern = Regex("[0-9a-f]{64}")

    fun stage(
        stream: InputStream,
        length: Long,
        localCount: Int,
        watermarkCount: Int,
        expectedDigest: ByteArray,
        store: PointSnapshotStore,
        valid: () -> Boolean,
    ) = stream.use { source ->
        require(length in 20..MAX_FRAME_BYTES.toLong() &&
            localCount in 0..DittoPointLedger.MAX_ENTRIES &&
            watermarkCount in 0..DittoPointIngress.MAX_ENTRIES &&
            expectedDigest.size == 32) { "Invalid point transfer metadata" }
        val expected = expectedDigest.copyOf()
        check(valid()) { "Point transfer session unavailable" }
        val digest = MessageDigest.getInstance("SHA-256")
        val counted = CountingStream(source)
        val input = DataInputStream(DigestInputStream(counted, digest))
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        check(magic.contentEquals(MAGIC) && input.readInt() == 1 &&
            input.readInt() == localCount && input.readInt() == watermarkCount) {
            "Invalid point transfer frame"
        }
        val local = records(input, localCount, DittoPointLedger.MAX_RECORD_BYTES, DittoPointLedger.MAX_TOTAL_BYTES, valid)
        val watermarks = records(input, watermarkCount, DittoPointIngress.MAX_BYTES, DittoPointIngress.MAX_BYTES, valid)
        check(valid() && input.read() == -1 && counted.count == length &&
            MessageDigest.isEqual(digest.digest(), expected)) { "Invalid point transfer frame" }
        check(valid()) { "Point transfer session unavailable" }
        store.stage(local, watermarks)
        check(valid()) { "Point transfer session unavailable" }
    }

    private fun records(
        input: DataInputStream,
        count: Int,
        maxRecord: Int,
        maxTotal: Int,
        valid: () -> Boolean,
    ): Map<String, String> {
        val records = LinkedHashMap<String, String>()
        var previous: String? = null
        var total = 0L
        repeat(count) {
            check(valid()) { "Point transfer session unavailable" }
            val rawKey = ByteArray(64)
            input.readFully(rawKey)
            val key = rawKey.toString(Charsets.US_ASCII)
            check(keyPattern.matches(key) && (previous == null || previous!! < key)) {
                "Invalid point transfer key"
            }
            previous = key
            val size = input.readInt()
            check(size in 0..maxRecord) { "Invalid point transfer record size" }
            total += size
            check(total <= maxTotal) { "Point transfer capacity exceeded" }
            val bytes = ByteArray(size)
            input.readFully(bytes)
            val value = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
            records[key] = value
        }
        return records
    }

    private class CountingStream(input: InputStream) : FilterInputStream(input) {
        var count = 0L
            private set
        override fun read(): Int {
            val result = `in`.read()
            if (result >= 0) count++
            return result
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val read = `in`.read(bytes, offset, length)
            if (read > 0) count += read
            return read
        }
    }
}
