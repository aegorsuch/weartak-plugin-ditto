// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class PointReceiptCompatibilityTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    // Test-only reproduction of SDK 211c framing, not a production wire implementation.
    private fun frame(op: PointOperationV1, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            fun text(value: String?) {
                if (value == null) data.writeInt(-1) else {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    data.writeInt(bytes.size)
                    data.write(bytes)
                }
            }
            data.write("WTPOINTRECEIPT".toByteArray(Charsets.US_ASCII))
            data.writeInt(1)
            data.writeInt(1)
            data.writeInt(op.direction)
            data.writeInt(op.kind)
            text(op.operationId)
            text(op.peer)
            text(op.owner)
            text(op.pointUid)
            text(op.revision)
            data.writeLong(op.eventTimeMillis)
            data.writeLong(op.deletedAtMillis)
            text(op.authorCallsign)
            data.writeInt(op.payloadKind)
            data.writeInt(op.payloadLength)
            data.write(MessageDigest.getInstance("SHA-256").digest(payload))
        }
        return out.toByteArray()
    }

    @Test
    fun `SDK 211c golden request digests differ from local journal digests`() {
        val upsert = "<event version='2.0' uid='point' type='a-f-G' time='2023-11-14T22:13:20Z' start='2023-11-14T22:13:20Z' stale='2023-11-14T22:23:20Z' how='h-g-i-g-o' access='Undefined'><point lat='38.0' lon='-77.0' hae='50.0' ce='1.0' le='1.0'/><detail><contact callsign='Point'/></detail></event>".toByteArray()
        val delete = """{"version":1,"document":{"_id":"point","_v":2,"_r":true,"a":"peer","b":1700000000000,"n":1700000000000,"o":1700000600000,"d":"watch","AuthorId":"watch","w":"a-f-G","g":"2.0","p":"m-g","q":"Undefined","r":"\u003cdetail\u003e\u003ccontact callsign=\u0027Point\u0027/\u003e\u003c/detail\u003e","h":1,"i":50,"j":38,"k":1,"l":-77,"visible":false,"f":false,"authorCs":"Point","e":"Point","c":"Point","authorType":"a-f-G","weartakPoint":{"version":1,"owner":"watch","revision":"4531a117db21a45005bd032c6b764fa7231c876f99435fbc69954936961018a6","deleted":true,"deletedAt":1700000001234}}}""".toByteArray()
        val cases = listOf(
            Triple(PointOperationV1(1, 1, "golden-upsert-1", null, "watch", "point", null,
                1700000000000, 0, "Point", 1, upsert.size), upsert,
                "1a0ca1e5fc51b360d8a5f5b487c25d0bb516eaa82a7f13f104ce005cf41c1e39"),
            Triple(PointOperationV1(1, 2, "golden-delete-1", null, "watch", "point",
                "4531a117db21a45005bd032c6b764fa7231c876f99435fbc69954936961018a6",
                1700000000000, 1700000001234, null, 2, delete.size), delete,
                "e6f415c20084f919d2c12a392b400b14c4dd1ed38e829e01aaccd9a7476e6e2c"),
        )
        for ((operation, payload, expected) in cases) {
            assertTrue(PointContractV1.isValidOperation(operation, true))
            val sdkDigest = hex(MessageDigest.getInstance("SHA-256").digest(frame(operation, payload)))
            assertEquals(expected, sdkDigest)
            assertNotEquals(sdkDigest, PointOperationInbox.requestDigest(operation, payload))
        }
    }
}
