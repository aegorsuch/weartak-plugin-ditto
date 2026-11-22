// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import java.io.File
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PdlMigrationStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private class Storage : GroupBlobStore {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) {
            this.bytes = bytes.copyOf()
        }
    }

    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val nonce = ByteArray(16) { (it + 1).toByte() }

    @Test
    fun `staging persists encrypted candidate without replacing confirmed selection`() {
        val storage = Storage()
        val store = PdlMigrationStore(storage, key)
        store.stage("first", nonce, PdlSelection(PdlSource.COMMUNITY, "synthetic-community"))
        assertNull(PdlMigrationStore(storage, key).confirmed())
        store.confirmAfterHostAck("first", nonce)
        assertThrows(IllegalStateException::class.java) {
            store.stage("second", nonce, PdlSelection(PdlSource.CUSTOM, "synthetic-custom"))
        }
        val restored = PdlMigrationStore(storage, key)
        assertEquals(PdlSource.COMMUNITY, restored.confirmed()?.source)
        assertEquals("synthetic-community", restored.confirmed()?.identity)
        assertFalse(String(checkNotNull(storage.bytes), Charsets.ISO_8859_1).contains("synthetic"))
        restored.stage("second", nonce, PdlSelection(PdlSource.COMMUNITY, "synthetic-community"))
        restored.confirmAfterHostAck("second", nonce)
        assertEquals("synthetic-community", store.confirmed()?.identity)
    }

    @Test
    fun `wrong transfer cannot promote and empty custom selection survives`() {
        val storage = Storage()
        val store = PdlMigrationStore(storage, key)
        store.stage("transfer", nonce, PdlSelection(PdlSource.CUSTOM, ""))
        assertThrows(IllegalStateException::class.java) { store.confirmAfterHostAck("other", nonce) }
        assertThrows(IllegalStateException::class.java) { store.confirmAfterHostAck("transfer", ByteArray(16)) }
        assertThrows(IllegalStateException::class.java) {
            store.stage("transfer", nonce, PdlSelection(PdlSource.CUSTOM, "changed"))
        }
        assertNull(store.confirmed())
        PdlMigrationStore(storage, key).confirmAfterHostAck("transfer", nonce)
        assertEquals("", store.confirmed()?.identity)
        assertEquals(PdlSource.CUSTOM, store.confirmed()?.source)
    }

    @Test
    fun `custom identity preserves unpaired UTF-16 code units`() {
        val storage = Storage()
        val identity = "invalid\uD800identity"
        val store = PdlMigrationStore(storage, key)
        store.stage("transfer", nonce, PdlSelection(PdlSource.CUSTOM, identity))
        store.confirmAfterHostAck("transfer", nonce)
        assertEquals(identity, PdlMigrationStore(storage, key).confirmed()?.identity)
    }

    @Test
    fun `malformed input and tampered encrypted state fail closed`() {
        val storage = Storage()
        val store = PdlMigrationStore(storage, key)
        assertThrows(IllegalArgumentException::class.java) {
            store.stage("transfer", ByteArray(15), PdlSelection(PdlSource.COMMUNITY, "synthetic"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.stage("invalid\uD800", nonce, PdlSelection(PdlSource.COMMUNITY, "synthetic"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.stage("\u00e9".repeat(65), nonce, PdlSelection(PdlSource.COMMUNITY, "synthetic"))
        }
        store.stage("transfer", nonce, PdlSelection(PdlSource.COMMUNITY, "synthetic"))
        checkNotNull(storage.bytes)[15] = (checkNotNull(storage.bytes)[15].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { store.confirmed() }
    }

    @Test
    fun `directory sync failure blocks staging until durable read retry`() {
        var calls = 0
        var fail = true
        val storage = AtomicGroupBlobStore(File(folder.root, "pdl-state")) {
            calls++
            if (calls == 2 && fail) throw IllegalStateException("synthetic sync failure")
        }
        val store = PdlMigrationStore(storage, key)
        val selection = PdlSelection(PdlSource.CUSTOM, "synthetic")
        assertThrows(IllegalStateException::class.java) { store.stage("transfer", nonce, selection) }
        fail = false
        assertNull(store.confirmed())
        store.stage("transfer", nonce, selection)
        store.confirmAfterHostAck("transfer", nonce)
        assertEquals("synthetic", store.confirmed()?.identity)
        assertTrue(calls >= 4)
    }
}
