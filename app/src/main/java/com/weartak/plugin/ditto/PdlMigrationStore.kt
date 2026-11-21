// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal enum class PdlSource { COMMUNITY, CUSTOM }

internal class PdlSelection(val source: PdlSource, val identity: String) {
    override fun toString(): String = "PdlSelection(redacted)"
}

internal class PdlMigrationStore(
    private val storage: GroupBlobStore,
    private val key: SecretKey,
) {
    private class Pending(val id: String, val nonce: ByteArray, val selection: PdlSelection)
    private class State(val confirmed: PdlSelection?, val pending: Pending?)

    @Synchronized
    fun confirmed(): PdlSelection? = read()?.confirmed

    @Synchronized
    fun stage(id: String, nonce: ByteArray, selection: PdlSelection) {
        require(validTransferId(id) && nonce.size == NONCE_BYTES &&
            selection.identity.length <= CommunityIdentityContract.MAX_IDENTITY_LENGTH) {
            "Invalid PDL transfer"
        }
        val current = read()
        check(current?.confirmed == null || same(current.confirmed, selection)) {
            "Confirmed PDL selection cannot be replaced by migration"
        }
        val pending = Pending(id, nonce.copyOf(), selection)
        if (current?.pending?.id == id) {
            check(same(current.pending, pending)) { "PDL transfer changed" }
            return
        }
        persist(State(current?.confirmed, pending))
        val saved = checkNotNull(read()?.pending) { "PDL transfer readback failed" }
        check(same(saved, pending)) { "PDL transfer readback failed" }
    }

    @Synchronized
    fun confirmAfterHostAck(id: String, nonce: ByteArray) {
        val current = checkNotNull(read()) { "PDL transfer missing" }
        val pending = checkNotNull(current.pending) { "PDL transfer missing" }
        check(pending.id == id && MessageDigest.isEqual(pending.nonce, nonce)) {
            "PDL transfer mismatch"
        }
        persist(State(pending.selection, null))
        val saved = checkNotNull(read()) { "PDL confirmation readback failed" }
        check(saved.pending == null && same(saved.confirmed, pending.selection)) {
            "PDL confirmation readback failed"
        }
    }

    private fun read(): State? {
        val bytes = storage.read() ?: return null
        require(bytes.size in 29..MAX_STATE_BYTES && bytes[0] == 1.toByte()) { "Invalid PDL storage" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(bytes.copyOfRange(13, bytes.size))
        try {
            val root = JSONObject(plain.toString(Charsets.UTF_8))
            require(root.keys().asSequence().toSet() == setOf("version", "confirmed", "pending") &&
                root.getInt("version") == 1) {
                "Invalid PDL storage"
            }
            val confirmed = if (root.isNull("confirmed")) null else selection(root.getJSONObject("confirmed"))
            val pending = if (root.isNull("pending")) null else {
                val value = root.getJSONObject("pending")
                require(value.keys().asSequence().toSet() == setOf("id", "nonce", "selection")) { "Invalid PDL storage" }
                val id = value.getString("id")
                val nonce = Base64.getDecoder().decode(value.getString("nonce"))
                require(validTransferId(id) && nonce.size == NONCE_BYTES) { "Invalid PDL storage" }
                Pending(id, nonce, selection(value.getJSONObject("selection")))
            }
            return State(confirmed, pending)
        } finally {
            plain.fill(0)
        }
    }

    private fun selection(value: JSONObject): PdlSelection {
        require(value.keys().asSequence().toSet() == setOf("source", "identity")) { "Invalid PDL storage" }
        val encoded = Base64.getDecoder().decode(value.getString("identity"))
        require(encoded.size % 2 == 0 &&
            encoded.size / 2 <= CommunityIdentityContract.MAX_IDENTITY_LENGTH) { "Invalid PDL storage" }
        val identity = String(CharArray(encoded.size / 2) { index ->
            (((encoded[index * 2].toInt() and 0xff) shl 8) or
                (encoded[index * 2 + 1].toInt() and 0xff)).toChar()
        })
        encoded.fill(0)
        val source = when (value.getString("source")) {
            "COMMUNITY" -> PdlSource.COMMUNITY
            "CUSTOM" -> PdlSource.CUSTOM
            else -> throw IllegalArgumentException("Invalid PDL storage")
        }
        return PdlSelection(source, identity)
    }

    private fun persist(state: State) {
        fun value(selection: PdlSelection): JSONObject {
            val bytes = identityBytes(selection.identity)
            return try {
                JSONObject().put("source", selection.source.name)
                    .put("identity", Base64.getEncoder().encodeToString(bytes))
            } finally {
                bytes.fill(0)
            }
        }
        val pending = state.pending?.let {
            JSONObject().put("id", it.id).put("nonce", Base64.getEncoder().encodeToString(it.nonce))
                .put("selection", value(it.selection))
        }
        val json = JSONObject().put("version", 1)
            .put("confirmed", state.confirmed?.let(::value) ?: JSONObject.NULL)
            .put("pending", pending ?: JSONObject.NULL)
        val plain = json.toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(AAD)
            val encrypted = cipher.doFinal(plain)
            check(cipher.iv.size == 12 && encrypted.size + 13 <= MAX_STATE_BYTES) { "Invalid PDL storage" }
            storage.write(byteArrayOf(1) + cipher.iv + encrypted)
        } finally {
            plain.fill(0)
        }
    }

    private fun same(left: PdlSelection?, right: PdlSelection): Boolean {
        if (left == null || left.source != right.source) return false
        val leftBytes = identityBytes(left.identity)
        val rightBytes = identityBytes(right.identity)
        return try {
            MessageDigest.isEqual(leftBytes, rightBytes)
        } finally {
            leftBytes.fill(0)
            rightBytes.fill(0)
        }
    }

    private fun identityBytes(identity: String): ByteArray = ByteArray(identity.length * 2).also { bytes ->
        identity.forEachIndexed { index, char ->
            bytes[index * 2] = (char.code shr 8).toByte()
            bytes[index * 2 + 1] = char.code.toByte()
        }
    }

    private fun same(left: Pending, right: Pending): Boolean =
        left.id == right.id && MessageDigest.isEqual(left.nonce, right.nonce) &&
            same(left.selection, right.selection)

    companion object {
        private const val NONCE_BYTES = 16
        private const val MAX_STATE_BYTES = 256 * 1024
        private const val KEY_ALIAS = "weartak-ditto-pdl-migration-v1"
        private val AAD = "weartak-ditto-pdl-migration-v1".toByteArray(Charsets.UTF_8)
        private var instance: PdlMigrationStore? = null

        fun validTransferId(id: String): Boolean {
            if (id.isBlank() || id.length > 128 || id.any(Char::isISOControl)) return false
            return try {
                Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(id)).remaining() <= 128
            } catch (_: CharacterCodingException) {
                false
            }
        }

        @Synchronized
        fun forApp(context: Context): PdlMigrationStore = instance ?: open(context.applicationContext).also {
            instance = it
        }

        private fun open(context: Context): PdlMigrationStore {
            val storage = AtomicGroupBlobStore(File(context.noBackupFilesDir, "ditto-pdl-migration.bin"), ::syncDirectory)
            val saved = storage.read()
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val hasKey = keyStore.containsAlias(KEY_ALIAS)
            check((saved == null) == !hasKey) { "PDL storage or key missing" }
            val key = if (hasKey) {
                keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                    ?: throw IllegalStateException("Invalid PDL storage key")
            } else {
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                    init(KeyGenParameterSpec.Builder(
                        KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build())
                    generateKey()
                }
            }
            return PdlMigrationStore(storage, key).also {
                if (!hasKey) it.persist(State(null, null))
            }
        }
    }
}
