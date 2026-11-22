// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keys must already exist and survive restart; this class never provisions or replaces them. */
internal class PointReceiptCipher(private val keys: Keys) {
    data class Keys(val index: SecretKey, val encryption: SecretKey)
    data class Receipt(val digest: String, val binding: String, val outcome: PointNativeTransaction.Outcome)

    fun id(operationKey: String): String {
        require(HASH.matches(operationKey))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(keys.index)
        return mac.doFinal(("point-receipt-index-v1:$operationKey").toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun sealSentinel(): String = seal(SENTINEL_ID, sentinelValue())

    fun checkSentinel(value: String) {
        check(open(SENTINEL_ID, value) == sentinelValue()) { "Invalid native receipt key sentinel" }
    }

    private fun sentinelValue(): String = "$SENTINEL:${id("0".repeat(64))}"

    fun sealReceipt(id: String, receipt: Receipt): String {
        require(HASH.matches(id) && HASH.matches(receipt.digest) && HASH.matches(receipt.binding))
        require(receipt.outcome == PointNativeTransaction.Outcome.LOCAL_APPLIED ||
            receipt.outcome == PointNativeTransaction.Outcome.LOCAL_REJECTED)
        return seal(id, "${receipt.digest}:${receipt.binding}:${receipt.outcome.name}")
    }

    fun openReceipt(id: String, value: String): Receipt {
        require(HASH.matches(id))
        val parts = open(id, value).split(':')
        check(parts.size == 3 && HASH.matches(parts[0]) && HASH.matches(parts[1])) {
            "Invalid native receipt contents"
        }
        val outcome = when (parts[2]) {
            PointNativeTransaction.Outcome.LOCAL_APPLIED.name -> PointNativeTransaction.Outcome.LOCAL_APPLIED
            PointNativeTransaction.Outcome.LOCAL_REJECTED.name -> PointNativeTransaction.Outcome.LOCAL_REJECTED
            else -> error("Invalid native receipt outcome")
        }
        return Receipt(parts[0], parts[1], outcome)
    }

    private fun seal(id: String, text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.encryption)
        val nonce = cipher.iv
        check(nonce.size == 12) { "Invalid native receipt nonce" }
        cipher.updateAAD(("point-receipt-v1:$id").toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(text.toByteArray(Charsets.US_ASCII)))
    }

    private fun open(id: String, value: String): String {
        check(value.length in 40..256) { "Invalid native receipt size" }
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw IllegalStateException("Invalid native receipt encoding")
        }
        check(bytes.size in 28..192 && Base64.getEncoder().encodeToString(bytes) == value) {
            "Invalid native receipt encoding"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keys.encryption, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(("point-receipt-v1:$id").toByteArray(Charsets.US_ASCII))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        check(plain.all { it.toInt() in 0..127 }) { "Invalid native receipt contents" }
        return String(plain, Charsets.US_ASCII)
    }

    companion object {
        const val SENTINEL_ID = "weartak-point-receipt-key-v1"
        private const val SENTINEL = "weartak-point-receipt-keycheck-v1"
        private val HASH = Regex("[0-9a-f]{64}")
    }
}
