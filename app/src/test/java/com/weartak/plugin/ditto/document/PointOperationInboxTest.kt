// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PointOperationInboxTest {
    @get:Rule val temporary = TemporaryFolder()
    private val domain = "host-signer-domain"
    private val cutover = "0123456789abcdef0123456789abcdef"
    private val payload = "<event/>".toByteArray()
    private val binding: ((() -> Unit) -> Unit) = { it() }

    private fun operation(id: String = "operation", bytes: ByteArray = payload) = PointOperationV1(
        direction = PointContractV1.HOST_TO_PLUGIN,
        kind = PointContractV1.UPSERT,
        operationId = id,
        peer = null,
        owner = "owner",
        pointUid = "point",
        revision = null,
        eventTimeMillis = 1000,
        deletedAtMillis = 0,
        authorCallsign = "callsign",
        payloadKind = PointContractV1.PAYLOAD_COT_UTF8,
        payloadLength = bytes.size,
    )

    private fun inbox(file: File) = PointOperationInbox(
        AtomicGroupBlobStore(file) { }, PointAccessGate(),
    )

    @Test
    fun `durable outcome survives restart and exact replay never reexecutes`() {
        val file = temporary.newFile()
        assertTrue(file.delete())
        val op = operation()
        var effects = 0
        val first = inbox(file)
        assertEquals(PointOperationInbox.Outcome.COMMITTED,
            first.apply(domain, cutover, op, payload, binding, { _, _ -> }) { _, _ ->
                effects++
                PointOperationInbox.ProvenEffect.COMMITTED
            })
        val restarted = inbox(file)
        assertEquals(PointOperationInbox.Outcome.COMMITTED, restarted.lookup(domain, cutover, op, payload, binding))
        assertEquals(PointOperationInbox.Outcome.COMMITTED,
            restarted.apply(domain, cutover, op, payload, binding, { _, _ -> fail("must not revalidate") }) { _, _ ->
                fail("must not reexecute")
                PointOperationInbox.ProvenEffect.COMMITTED
            })
        assertEquals(1, effects)
        assertEquals(PointOperationInbox.Outcome.CONFLICT,
            restarted.lookup(domain, cutover, op.copy(owner = "other"), payload, binding))
        val changed = "<change/>".toByteArray()
        assertEquals(PointOperationInbox.Outcome.CONFLICT,
            restarted.lookup(domain, cutover, op.copy(payloadLength = changed.size), changed, binding))
        assertEquals(PointOperationInbox.Outcome.ABSENT,
            restarted.lookup(domain, cutover, operation("new"), payload, binding))
        assertEquals(PointOperationInbox.Outcome.ABSENT,
            restarted.lookup("different-domain", cutover, op, payload, binding))
    }

    @Test
    fun `ambiguous native effect stays uncertain across restart and cannot retry`() {
        val file = File(temporary.root, "receipts")
        val op = operation()
        val first = inbox(file)
        assertThrows(IOException::class.java) {
            first.apply(domain, cutover, op, payload, binding, { _, _ -> }) { _, _ ->
                throw IOException("synthetic lost native outcome")
            }
        }
        val restarted = inbox(file)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, restarted.lookup(domain, cutover, op, payload, binding))
        val stored = requireNotNull(restarted.storedRequest(domain, cutover, op.operationId, binding))
        assertEquals(op, stored.operation)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, stored.outcome)
        assertArrayEquals(payload, stored.payload)
        requireNotNull(stored.payload)[0] = 0
        assertArrayEquals(payload, requireNotNull(restarted.storedRequest(domain, cutover, op.operationId, binding)).payload)
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN,
            restarted.apply(domain, cutover, op, payload, binding, { _, _ -> }) { _, _ ->
                fail("uncertain operation must not retry")
                PointOperationInbox.ProvenEffect.COMMITTED
            })
        assertThrows(IllegalStateException::class.java) {
            restarted.apply(domain, cutover, operation("later"), payload, binding, { _, _ -> }) { _, _ ->
                fail("later operation must not overtake uncertain point")
                PointOperationInbox.ProvenEffect.COMMITTED
            }
        }
        assertEquals(PointOperationInbox.Outcome.ABSENT,
            restarted.lookup(domain, cutover, operation("later"), payload, binding))
        assertEquals(PointOperationInbox.Outcome.REJECTED,
            restarted.apply(domain, cutover, operation("other").copy(pointUid = "other-point"), payload, binding, { _, _ -> }) { _, _ ->
                PointOperationInbox.ProvenEffect.REJECTED
            })
    }

    @Test
    fun `failed terminal persistence poisons instance and retains uncertain intent`() {
        val backing = AtomicGroupBlobStore(File(temporary.root, "receipts")) { }
        val failing = object : GroupBlobStore {
            var writes = 0
            override fun read(): ByteArray? = backing.read()
            override fun write(bytes: ByteArray) {
                if (++writes == 2) throw IOException("synthetic persistence failure")
                backing.write(bytes)
            }
        }
        val first = PointOperationInbox(failing, PointAccessGate())
        val op = operation()
        assertThrows(IOException::class.java) {
            first.apply(domain, cutover, op, payload, binding, { _, _ -> }) { _, _ ->
                PointOperationInbox.ProvenEffect.COMMITTED
            }
        }
        assertThrows(IllegalStateException::class.java) { first.lookup(domain, cutover, op, payload, binding) }
        val restarted = PointOperationInbox(backing, PointAccessGate())
        assertEquals(PointOperationInbox.Outcome.UNCERTAIN, restarted.lookup(domain, cutover, op, payload, binding))
    }

    @Test
    fun `binding and semantic validation precede every new effect`() {
        val box = inbox(File(temporary.root, "receipts"))
        val op = operation()
        assertThrows(SecurityException::class.java) {
            box.apply(domain, cutover, op, payload, { throw SecurityException("synthetic") }, { _, _ -> }) { _, _ ->
                fail("unauthorized")
                PointOperationInbox.ProvenEffect.COMMITTED
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            box.apply(domain, cutover, op, payload, binding, { _, _ -> throw IllegalArgumentException("invalid") }) { _, _ ->
                fail("invalid payload")
                PointOperationInbox.ProvenEffect.COMMITTED
            }
        }
        assertEquals(PointOperationInbox.Outcome.ABSENT, box.lookup(domain, cutover, op, payload, binding))
        assertNull(box.storedRequest(domain, cutover, op.operationId, binding))
        assertThrows(SecurityException::class.java) {
            box.storedRequest(domain, cutover, op.operationId) { throw SecurityException("synthetic") }
        }
        assertThrows(IllegalStateException::class.java) {
            box.lookup(domain, cutover, op, payload) { }
        }
    }

    @Test
    fun `terminal outcomes survive newer operations and deletion metadata conflicts`() {
        val file = File(temporary.root, "receipts")
        val box = inbox(file)
        val record = "{}".toByteArray()
        val deletion = PointOperationV1(
            direction = PointContractV1.HOST_TO_PLUGIN,
            kind = PointContractV1.DELETE,
            operationId = "delete",
            peer = null,
            owner = "owner",
            pointUid = "point",
            revision = "a".repeat(64),
            eventTimeMillis = 1000,
            deletedAtMillis = 1001,
            authorCallsign = null,
            payloadKind = PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1,
            payloadLength = record.size,
        )
        assertEquals(PointOperationInbox.Outcome.REJECTED,
            box.apply(domain, cutover, deletion, record, binding, { _, _ -> }) { _, _ ->
                PointOperationInbox.ProvenEffect.REJECTED
            })
        assertEquals(PointOperationInbox.Outcome.COMMITTED,
            box.apply(domain, cutover, operation("later"), payload, binding, { _, _ -> }) { _, _ ->
                PointOperationInbox.ProvenEffect.COMMITTED
            })
        val restored = inbox(file)
        assertEquals(PointOperationInbox.Outcome.REJECTED,
            restored.lookup(domain, cutover, deletion, record, binding))
        assertEquals(PointOperationInbox.Outcome.CONFLICT,
            restored.lookup(domain, cutover, deletion.copy(deletedAtMillis = 1002), record, binding))
    }

    @Test
    fun `corrupt receipt storage never returns absent`() {
        val file = File(temporary.root, "receipts")
        val box = inbox(file)
        box.apply(domain, cutover, operation(), payload, binding, { _, _ -> }) { _, _ ->
            PointOperationInbox.ProvenEffect.REJECTED
        }
        val bytes = file.readBytes()
        bytes[15] = (bytes[15].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(IllegalStateException::class.java) {
            inbox(file).lookup(domain, cutover, operation(), payload, binding)
        }
    }

    @Test
    fun `request digest detects altered payload even with valid file checksum`() {
        val file = File(temporary.root, "receipts")
        val box = inbox(file)
        val op = operation()
        box.apply(domain, cutover, op, payload, binding, { _, _ -> }) { _, _ ->
            PointOperationInbox.ProvenEffect.REJECTED
        }
        val encoded = file.readBytes()
        val offset = encoded.indices.first { index ->
            index + payload.size <= encoded.size - 32 &&
                encoded.copyOfRange(index, index + payload.size).contentEquals(payload)
        }
        encoded[offset] = (encoded[offset].toInt() xor 1).toByte()
        val checksum = MessageDigest.getInstance("SHA-256").digest(encoded.copyOfRange(0, encoded.size - 32))
        checksum.copyInto(encoded, encoded.size - 32)
        file.writeBytes(encoded)
        assertThrows(IllegalStateException::class.java) {
            inbox(file).storedRequest(domain, cutover, op.operationId, binding)
        }
    }

    @Test
    fun `corrupt point scope cannot bypass uncertain same-point fence`() {
        val file = File(temporary.root, "receipts")
        val box = inbox(file)
        assertThrows(IOException::class.java) {
            box.apply(domain, cutover, operation(), payload, binding, { _, _ -> }) { _, _ ->
                throw IOException("synthetic uncertain effect")
            }
        }
        val encoded = file.readBytes()
        val pointOffset = 12 + 32
        encoded[pointOffset] = (encoded[pointOffset].toInt() xor 1).toByte()
        val checksum = MessageDigest.getInstance("SHA-256").digest(encoded.copyOfRange(0, encoded.size - 32))
        checksum.copyInto(encoded, encoded.size - 32)
        file.writeBytes(encoded)
        var effects = 0
        assertThrows(IllegalStateException::class.java) {
            inbox(file).apply(domain, cutover, operation("later"), payload, binding, { _, _ -> }) { _, _ ->
                effects++
                PointOperationInbox.ProvenEffect.COMMITTED
            }
        }
        assertEquals(0, effects)
    }

    @Test
    fun `capacity rejection occurs before effect and preserves existing receipts`() {
        val backing = object : GroupBlobStore {
            var value: ByteArray? = null
            override fun read(): ByteArray? = value?.copyOf()
            override fun write(bytes: ByteArray) { value = bytes.copyOf() }
        }
        val box = PointOperationInbox(backing, PointAccessGate())
        val large = ByteArray(PointContractV1.MAX_COT_BYTES) { 65 }
        var effects = 0
        var rejected: PointOperationV1? = null
        for (index in 0..10) {
            val op = operation("capacity-$index", large)
            try {
                box.apply(domain, cutover, op, large, binding, { _, _ -> }) { _, _ ->
                    effects++
                    PointOperationInbox.ProvenEffect.REJECTED
                }
            } catch (error: IllegalStateException) {
                assertEquals("Point operation storage capacity reached", error.message)
                rejected = op
                break
            }
        }
        assertTrue(effects > 0)
        val refused = requireNotNull(rejected)
        assertEquals(PointOperationInbox.Outcome.ABSENT, box.lookup(domain, cutover, refused, large, binding))
        assertEquals(PointOperationInbox.Outcome.REJECTED,
            box.lookup(domain, cutover, operation("capacity-0", large), large, binding))
    }
}
