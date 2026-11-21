// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DittoCommunityProvisioningTest {
    private val valid = """{"v":2,"it":"SK","a":"synthetic-app","s":"synthetic-key","t":"synthetic-token","e":1000}"""

    private fun encode(bytes: ByteArray, padded: Boolean = true): String {
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(bytes) }
        val encoder = if (padded) Base64.getUrlEncoder() else Base64.getUrlEncoder().withoutPadding()
        return encoder.encodeToString(compressed.toByteArray())
    }

    private fun encode(json: String, padded: Boolean = true) = encode(json.toByteArray(), padded)

    @Test
    fun `host synthetic fixture produces unexpired provisioning without disclosure`() {
        for (padded in listOf(true, false)) {
            val result = DittoCommunityProvisioning.parse(encode(valid, padded), 999)
            var applied: String? = null
            result.applyOfflineLicense(999) { applied = it }
            assertEquals("synthetic-token", applied)
            assertEquals("DittoSharedKeyProvisioning([REDACTED])", result.toString())
            assertThrows(IllegalArgumentException::class.java) {
                result.applyOfflineLicense(1000) { fail("Expired token applied") }
            }
        }
    }

    @Test
    fun `rejects invalid expired and ambiguous PDL without exposing values`() {
        val invalid = listOf(
            "",
            "a".repeat(16_385),
            "not-base64!",
            Base64.getUrlEncoder().encodeToString(byteArrayOf(1, 2, 3)),
            encode(valid.replace(""""v":2""", """"v":1""")),
            encode(valid.replace(""""it":"SK"""", """"it":"other"""")),
            encode(valid.replace(""""a":"synthetic-app"""", """"a":" """")),
            encode(valid.replace(""""t":"synthetic-token"""", """"t":null""")),
            encode(valid.replace(""","t":"synthetic-token"""", "")),
            encode(valid.replace(""","e":1000""", "")),
            encode(valid.replace(""""e":1000""", """"e":0""")),
            encode(valid.replace(""""v":2""", """"v":2,"v":2""")),
            encode("$valid {}"),
            encode("{".repeat(65_537)),
            encode(byteArrayOf(0xc3.toByte(), 0x28)),
        )
        for (value in invalid) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                DittoCommunityProvisioning.parse(value, 999)
            }
            assertFalse(error.toString().contains("synthetic"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DittoCommunityProvisioning.parse(encode(valid), 1000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DittoCommunityProvisioning.parse(encode(valid), 0)
        }
    }

    @Test
    fun `allows unrelated PDL fields but rejects trailing compressed data`() {
        DittoCommunityProvisioning.parse(encode(valid.dropLast(1) + ""","future":{"v":3}}"""), 1)
        val compressed = Base64.getUrlDecoder().decode(encode(valid))
        val trailing = Base64.getUrlEncoder().encodeToString(compressed + byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) {
            DittoCommunityProvisioning.parse(trailing, 1)
        }
    }

    @Test
    fun `accepts core JSON coercion and trimmed encoded input`() {
        val coerced = """{"v":"2","it":"SK","a":123,"s":456,"t":789,"e":"1000"}"""
        val result = DittoCommunityProvisioning.parse(" \n${encode(coerced)} \n", 999)
        var token: String? = null
        result.applyOfflineLicense(999) { token = it }
        assertEquals("789", token)
        val wrapped = encode(valid).let { it.take(8) + "\n" + it.drop(8) }
        DittoCommunityProvisioning.parse(wrapped, 999)
    }

    @Test
    fun `inflated byte limit includes boundary`() {
        val prefix = valid.dropLast(1) + ""","extra":""""
        val suffix = """"}"""
        val boundary = prefix + "x".repeat(65_536 - prefix.length - suffix.length) + suffix
        assertEquals(65_536, boundary.toByteArray().size)
        DittoCommunityProvisioning.parse(encode(boundary), 1)
        assertThrows(IllegalArgumentException::class.java) {
            DittoCommunityProvisioning.parse(encode(boundary.dropLast(2) + "x" + suffix), 1)
        }
    }
}
