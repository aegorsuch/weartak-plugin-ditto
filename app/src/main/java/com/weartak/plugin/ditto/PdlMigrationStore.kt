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

internal class PdlOwnedState(
    val source: PdlSource,
    val enabled: Boolean,
    val community: String?,
    val custom: String?,
) {
    override fun toString(): String = "PdlOwnedState(redacted)"
}

internal class PdlIdentityRevision

internal class PdlIdentitySnapshot(val identity: String?, val revision: PdlIdentityRevision) {
    override fun toString(): String = "PdlIdentitySnapshot(redacted)"
}

internal class PdlMigrationStore(
    private val storage: GroupBlobStore,
    private val key: SecretKey,
) {
    private var identityRevision = PdlIdentityRevision()
    private class Pending(val id: String, val nonce: ByteArray, val selection: PdlSelection)
    private class SettingsTransfer(val id: String, val nonce: ByteArray, val value: PdlOwnedState)
    private class State(
        val confirmed: PdlSelection?,
        val pending: Pending?,
        val settingsPending: SettingsTransfer? = null,
        val imported: SettingsTransfer? = null,
        val owned: PdlOwnedState? = null,
        val localOwned: Boolean = false,
    )

    @Synchronized
    fun confirmed(): PdlSelection? = read()?.confirmed

    @Synchronized
    fun initializeStandalone(defaultCommunity: String) {
        val current = read()
        if (current?.localOwned == true) return
        if (current?.owned != null && current.imported != null &&
            current.pending == null && current.settingsPending == null
        ) return
        check(current?.pending == null && current?.settingsPending == null) {
            "PDL settings migration incomplete"
        }
        check(current?.imported == null || current.owned != null) {
            "PDL settings migration incomplete"
        }

        if (current?.owned != null) {
            persist(State(current.confirmed, null, null, null, current.owned, localOwned = true))
            check(read()?.localOwned == true) { "Standalone PDL settings promotion failed" }
            return
        }

        val prior = current?.confirmed
        val community = when {
            prior?.source == PdlSource.COMMUNITY -> prior.identity
            defaultCommunity.isNotBlank() -> defaultCommunity
            else -> null
        }
        val custom = prior?.identity?.takeIf { prior.source == PdlSource.CUSTOM }
        val source = prior?.source ?: PdlSource.COMMUNITY
        val selected = when (source) {
            PdlSource.COMMUNITY -> community
            PdlSource.CUSTOM -> custom
        }
        val settings = PdlOwnedState(source, !selected.isNullOrBlank(), community, custom)
        validateOwned(settings)
        persist(State(current?.confirmed, null, null, null, settings, localOwned = true))
        val saved = checkNotNull(read()) { "Standalone PDL settings readback failed" }
        check(saved.localOwned && saved.owned != null && sameOwned(saved.owned, settings)) {
            "Standalone PDL settings readback failed"
        }
    }

    @Synchronized
    fun selectedIdentity(): String? {
        val state = read() ?: return null
        check(state.pending == null && state.settingsPending == null) {
            "PDL settings migration incomplete"
        }
        val settings = if (state.localOwned) {
            checkNotNull(state.owned) { "Standalone PDL settings unavailable" }
        } else {
            check(state.imported != null) { "PDL settings migration incomplete" }
            checkNotNull(state.owned) { "PDL settings migration incomplete" }
        }
        return when (settings.source) {
            PdlSource.COMMUNITY -> settings.community
            PdlSource.CUSTOM -> settings.custom
        }?.takeIf(String::isNotBlank)
    }

    @Synchronized
    fun selectedIdentitySnapshot(): PdlIdentitySnapshot =
        PdlIdentitySnapshot(selectedIdentity(), identityRevision)

    @Synchronized
    fun isCurrentIdentityRevision(revision: PdlIdentityRevision): Boolean =
        identityRevision === revision

    @Synchronized
    fun currentIdentityRevision(): PdlIdentityRevision = identityRevision

    @Synchronized
    fun owned(): PdlOwnedState {
        val state = checkNotNull(read()) { "PDL migration unavailable" }
        check(state.pending == null) { "PDL migration pending" }
        check(state.settingsPending == null) { "PDL settings migration pending" }
        if (state.localOwned) return checkNotNull(state.owned) { "Standalone PDL settings unavailable" }
        check(state.imported != null) { "Full PDL settings migration incomplete" }
        return checkNotNull(state.owned) { "Full PDL settings migration incomplete" }
    }

    @Synchronized
    fun importedSettings(): PdlOwnedState? = read()?.imported?.value

    @Synchronized
    fun stageOwned(id: String, nonce: ByteArray, value: PdlOwnedState) {
        require(validTransferId(id) && nonce.size == NONCE_BYTES) { "Invalid PDL settings transfer" }
        require(value.community != null) { "Community identity unavailable" }
        val state = read() ?: State(null, null)
        check(!state.localOwned) { "Plugin-owned PDL settings cannot be migrated" }
        check(state.pending == null) {
            "PDL settings migration unavailable"
        }
        val selection = effectiveSelection(value)
        check(state.confirmed == null || same(state.confirmed, selection)) { "PDL snapshot mismatch" }
        val transfer = SettingsTransfer(id, nonce.copyOf(), value)
        state.imported?.let {
            check(sameOwned(it.value, value) && state.owned != null) { "PDL settings snapshot changed" }
            if (state.settingsPending == null && sameSettingsTransfer(it, transfer)) return
        }
        state.settingsPending?.let {
            check(sameSettingsTransfer(it, transfer)) { "PDL settings snapshot changed" }
            return
        }
        check(state.imported != null || state.owned == null) { "PDL settings migration unavailable" }
        validateOwned(value)
        persist(State(state.confirmed, null, transfer, state.imported, state.owned))
        val saved = checkNotNull(read()?.settingsPending) { "PDL settings staging readback failed" }
        check(sameSettingsTransfer(saved, transfer)) { "PDL settings staging readback failed" }
    }

    @Synchronized
    fun confirmOwnedAfterHostAck(id: String, nonce: ByteArray) {
        val state = checkNotNull(read()) { "PDL settings transfer missing" }
        check(!state.localOwned) { "Plugin-owned PDL settings cannot be migrated" }
        val transfer = state.settingsPending
        if (transfer == null) {
            val imported = checkNotNull(state.imported) { "PDL settings transfer missing" }
            check(imported.id == id && MessageDigest.isEqual(imported.nonce, nonce) && state.owned != null) {
                "PDL settings transfer mismatch"
            }
            return
        }
        check(transfer.id == id && MessageDigest.isEqual(transfer.nonce, nonce)) {
            "PDL settings transfer mismatch"
        }
        val confirmed = state.confirmed ?: effectiveSelection(transfer.value)
        val imported = state.imported ?: transfer
        val active = state.owned ?: transfer.value
        persist(State(confirmed, null, null, imported, active))
        val saved = checkNotNull(read()) { "PDL settings confirmation readback failed" }
        check(saved.settingsPending == null && saved.imported != null &&
            sameSettingsTransfer(saved.imported, imported) &&
            saved.owned != null && sameOwned(saved.owned, active)) { "PDL settings confirmation readback failed" }
    }

    @Synchronized
    fun replaceOwned(value: PdlOwnedState) {
        val state = checkNotNull(read()) { "PDL migration unavailable" }
        if (state.localOwned) {
            validateOwned(value)
            persist(State(state.confirmed, null, null, null, value, localOwned = true))
            val saved = checkNotNull(read()) { "Standalone PDL settings readback failed" }
            check(saved.localOwned && saved.owned != null && sameOwned(saved.owned, value)) {
                "Standalone PDL settings readback failed"
            }
            return
        }
        check(state.confirmed != null && state.pending == null && state.settingsPending == null &&
            state.imported != null && state.owned != null) {
            "PDL settings migration incomplete"
        }
        writeOwned(state, value)
    }

    private fun validateOwned(value: PdlOwnedState) {
        require(listOfNotNull(value.community, value.custom).all {
            it.length <= CommunityIdentityContract.MAX_IDENTITY_LENGTH
        }) { "Invalid PDL settings" }
    }

    private fun writeOwned(state: State, value: PdlOwnedState) {
        val imported = checkNotNull(state.imported)
        validateOwned(value)
        persist(State(state.confirmed, null, null, imported, value))
        val saved = checkNotNull(read()) { "PDL settings readback failed" }
        check(saved.imported != null && sameSettingsTransfer(saved.imported, imported) &&
            saved.owned != null && sameOwned(saved.owned, value)) { "PDL settings readback failed" }
    }

    @Synchronized
    fun stage(id: String, nonce: ByteArray, selection: PdlSelection) {
        require(validTransferId(id) && nonce.size == NONCE_BYTES &&
            selection.identity.length <= CommunityIdentityContract.MAX_IDENTITY_LENGTH) {
            "Invalid PDL transfer"
        }
        val current = read()
        check(current?.localOwned != true) { "Plugin-owned PDL settings cannot be migrated" }
        check(current?.settingsPending == null && current?.imported == null && current?.owned == null) {
            "Plugin-owned PDL settings already exist"
        }
        check(current?.confirmed == null || same(current.confirmed, selection)) {
            "Confirmed PDL selection cannot be replaced by migration"
        }
        val pending = Pending(id, nonce.copyOf(), selection)
        if (current?.pending?.id == id) {
            check(same(current.pending, pending)) { "PDL transfer changed" }
            return
        }
        persist(State(current?.confirmed, pending, current?.settingsPending, current?.imported, current?.owned))
        val saved = checkNotNull(read()?.pending) { "PDL transfer readback failed" }
        check(same(saved, pending)) { "PDL transfer readback failed" }
    }

    @Synchronized
    fun confirmAfterHostAck(id: String, nonce: ByteArray) {
        val current = checkNotNull(read()) { "PDL transfer missing" }
        check(!current.localOwned) { "Plugin-owned PDL settings cannot be migrated" }
        val pending = checkNotNull(current.pending) { "PDL transfer missing" }
        check(pending.id == id && MessageDigest.isEqual(pending.nonce, nonce)) {
            "PDL transfer mismatch"
        }
        persist(State(pending.selection, null, current.settingsPending, current.imported, current.owned))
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
            val version = root.getInt("version")
            val expected = when (version) {
                1 -> setOf("version", "confirmed", "pending")
                2 -> setOf("version", "confirmed", "pending", "owned")
                3 -> setOf("version", "confirmed", "pending", "settingsPending", "imported", "owned")
                else -> setOf("version", "confirmed", "pending", "settingsPending", "imported", "owned", "localOwned")
            }
            require(version in 1..4 && root.keys().asSequence().toSet() == expected) {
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
            fun settings(value: JSONObject): PdlOwnedState {
                require(value.keys().asSequence().toSet() == setOf("source", "enabled", "community", "custom") &&
                    value.get("enabled") is Boolean) { "Invalid PDL storage" }
                val source = when (value.getString("source")) {
                    "COMMUNITY" -> PdlSource.COMMUNITY
                    "CUSTOM" -> PdlSource.CUSTOM
                    else -> throw IllegalArgumentException("Invalid PDL storage")
                }
                fun storedIdentity(name: String, expectedSource: PdlSource): String? {
                    if (value.isNull(name)) return null
                    val stored = selection(value.getJSONObject(name))
                    require(stored.source == expectedSource) { "Invalid PDL storage" }
                    return stored.identity
                }
                return PdlOwnedState(source, value.getBoolean("enabled"),
                    storedIdentity("community", PdlSource.COMMUNITY),
                    storedIdentity("custom", PdlSource.CUSTOM))
            }
            fun transfer(name: String): SettingsTransfer? {
                if (!root.has(name) || root.isNull(name)) return null
                val value = root.getJSONObject(name)
                require(value.keys().asSequence().toSet() == setOf("id", "nonce", "settings")) { "Invalid PDL storage" }
                val id = value.getString("id")
                val nonce = Base64.getDecoder().decode(value.getString("nonce"))
                require(validTransferId(id) && nonce.size == NONCE_BYTES) { "Invalid PDL storage" }
                return SettingsTransfer(id, nonce, settings(value.getJSONObject("settings")))
            }
            val settingsPending = transfer("settingsPending")
            val imported = transfer("imported")
            val owned = if (!root.has("owned") || root.isNull("owned")) null else settings(root.getJSONObject("owned"))
            val localOwned = version == 4 && root.getBoolean("localOwned")
            require(if (localOwned) {
                owned != null && imported == null && settingsPending == null && pending == null
            } else (owned == null && imported == null && settingsPending == null) ||
                (pending == null && (imported == null || (confirmed != null && owned != null)) &&
                    (owned == null || imported != null || version == 2))) {
                "Invalid PDL storage"
            }
            return State(confirmed, pending, settingsPending, imported, owned, localOwned)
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
        fun settings(settings: PdlOwnedState?): JSONObject? = settings?.let {
            JSONObject().put("source", it.source.name).put("enabled", it.enabled)
                .put("community", it.community?.let { identity -> value(PdlSelection(PdlSource.COMMUNITY, identity)) }
                    ?: JSONObject.NULL)
                .put("custom", it.custom?.let { identity -> value(PdlSelection(PdlSource.CUSTOM, identity)) }
                    ?: JSONObject.NULL)
        }
        fun transfer(transfer: SettingsTransfer?): JSONObject? = transfer?.let {
            JSONObject().put("id", it.id).put("nonce", Base64.getEncoder().encodeToString(it.nonce))
                .put("settings", settings(it.value))
        }
        val json = JSONObject().put("version", 4)
            .put("confirmed", state.confirmed?.let(::value) ?: JSONObject.NULL)
            .put("pending", pending ?: JSONObject.NULL)
            .put("settingsPending", transfer(state.settingsPending) ?: JSONObject.NULL)
            .put("imported", transfer(state.imported) ?: JSONObject.NULL)
            .put("owned", settings(state.owned) ?: JSONObject.NULL)
            .put("localOwned", state.localOwned)
        val plain = json.toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(AAD)
            val encrypted = cipher.doFinal(plain)
            check(cipher.iv.size == 12 && encrypted.size + 13 <= MAX_STATE_BYTES) { "Invalid PDL storage" }
            identityRevision = PdlIdentityRevision()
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

    private fun sameOwned(left: PdlOwnedState, right: PdlOwnedState): Boolean {
        fun sameIdentity(source: PdlSource, a: String?, b: String?): Boolean =
            if (a == null || b == null) a == b else same(PdlSelection(source, a), PdlSelection(source, b))
        return left.source == right.source && left.enabled == right.enabled &&
            sameIdentity(PdlSource.COMMUNITY, left.community, right.community) &&
            sameIdentity(PdlSource.CUSTOM, left.custom, right.custom)
    }

    private fun sameSettingsTransfer(left: SettingsTransfer, right: SettingsTransfer): Boolean =
        left.id == right.id && MessageDigest.isEqual(left.nonce, right.nonce) && sameOwned(left.value, right.value)

    private fun effectiveSelection(value: PdlOwnedState): PdlSelection =
        PdlSelection(value.source, when (value.source) {
            PdlSource.COMMUNITY -> checkNotNull(value.community) { "Community identity unavailable" }
            PdlSource.CUSTOM -> value.custom ?: ""
        })

    companion object {
        private const val NONCE_BYTES = 16
        private const val MAX_STATE_BYTES = 1024 * 1024
        private const val KEY_ALIAS = "weartak-ditto-pdl-migration-v1"
        private const val STORE_FILE = "ditto-pdl-migration.bin"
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

        fun hasAppState(context: Context, verifyMissingState: Boolean = true): Boolean {
            val file = File(context.applicationContext.noBackupFilesDir, STORE_FILE)
            val hasFile = file.exists()
            check(!hasFile || file.isFile) { "Invalid PDL storage path" }
            if (!hasFile && !verifyMissingState) return false
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val hasKey = keyStore.containsAlias(KEY_ALIAS)
            check(hasFile == hasKey) { "PDL storage or key missing" }
            return hasFile
        }

        private fun open(context: Context): PdlMigrationStore {
            val storage = AtomicGroupBlobStore(File(context.noBackupFilesDir, STORE_FILE), ::syncDirectory)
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
