// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PdlOwnedSettingsTest {
    private fun access(): PdlSettingsAccess = PdlSettingsRecoveryGate(FakeRecoveryFence(), { it() })::access

    private class Storage : GroupBlobStore {
        var bytes: ByteArray? = null
        var failAfterWrite = false
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) {
            this.bytes = bytes.copyOf()
            if (failAfterWrite) throw IOException("synthetic write uncertainty")
        }
    }

    private fun identity(key: String, expires: Long = 2_000): String {
        val data = """{"v":2,"it":"SK","a":"synthetic-app","s":"$key","t":"synthetic-token","e":$expires}"""
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(data.toByteArray(Charsets.UTF_8)) }
        return Base64.getUrlEncoder().encodeToString(out.toByteArray())
    }

    private fun migrated(storage: Storage, selection: PdlSelection): PdlMigrationStore {
        val store = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        store.stage("transfer", ByteArray(16), selection)
        store.confirmAfterHostAck("transfer", ByteArray(16))
        store.stageOwned("settings-transfer", ByteArray(16), PdlOwnedState(
            selection.source, false,
            selection.identity.takeIf { selection.source == PdlSource.COMMUNITY },
            selection.identity.takeIf { selection.source == PdlSource.CUSTOM },
        ))
        store.confirmOwnedAfterHostAck("settings-transfer", ByteArray(16))
        return store
    }

    @Test
    fun `settings remain inaccessible without completed cutover and never load store`() {
        var opened = false
        val settings = PdlOwnedSettings(
            { opened = true; error("must not open") },
            { throw IllegalStateException("cutover unavailable") },
            { error("must not read") },
        )
        assertThrows(IllegalStateException::class.java) { settings.snapshot() }
        assertThrows(IllegalStateException::class.java) { settings.saveCustom("synthetic") }
        assertFalse(opened)
    }

    @Test
    fun `standalone settings initialize locally persist custom PDL and need no migration gate`() {
        val storage = Storage()
        val store = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { 2 }, "AES"))
        store.initializeStandalone("")
        val settings = PdlOwnedSettings.local({ store }, { "" }, { 1_000 })

        assertNull(store.selectedIdentity())
        assertEquals(IdentitySummary.Source.NONE, settings.snapshot().identitySummarySource())
        val custom = identity("standalone")
        assertEquals(PdlSource.CUSTOM, settings.saveCustom(custom).source)
        assertEquals(custom, store.selectedIdentity())

        val restored = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { 2 }, "AES"))
        restored.initializeStandalone(identity("new-default"))
        assertEquals(custom, restored.selectedIdentity())
        assertEquals(custom, restored.owned().custom)
        assertThrows(IllegalStateException::class.java) {
            restored.stage("migration", ByteArray(16), PdlSelection(PdlSource.COMMUNITY, identity("other")))
        }
    }

    @Test
    fun `concurrent settings updates preserve both identities`() {
        val community = identity("community")
        val custom = identity("custom")
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        store.initializeStandalone(community)
        val firstAtCommit = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val first = PdlOwnedSettings({ store }, { operation ->
            operation { write ->
                firstAtCommit.countDown()
                check(allowCommit.await(5, TimeUnit.SECONDS))
                write()
            }
        }, { community }, { 1_000 })
        val second = PdlOwnedSettings({ store }, { operation ->
            secondEntered.countDown()
            operation { it() }
        }, { community }, { 1_000 })
        val workers = Executors.newFixedThreadPool(2)
        try {
            val saved = workers.submit<PdlSettingsView> { first.saveCustom(custom) }
            assertTrue(firstAtCommit.await(5, TimeUnit.SECONDS))
            val selected = workers.submit<PdlSettingsView> { second.selectCommunity() }
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS))
            try {
                selected.get(250, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // The second operation waits for the first read-modify-write.
            }
            allowCommit.countDown()
            saved.get(5, TimeUnit.SECONDS)
            selected.get(5, TimeUnit.SECONDS)
            val owned = store.owned()
            assertEquals(PdlSource.COMMUNITY, owned.source)
            assertEquals(custom, owned.custom)
        } finally {
            allowCommit.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun `identity revision is invalidated on ambiguous storage write`() {
        val storage = Storage()
        val store = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32), "AES"))
        store.initializeStandalone(identity("community"))
        val previous = store.selectedIdentitySnapshot()
        assertTrue(store.isCurrentIdentityRevision(previous.revision))
        assertFalse(previous.toString().contains(checkNotNull(previous.identity)))

        storage.failAfterWrite = true
        val settings = PdlOwnedSettings.local({ store }, { identity("community") }, { 1_000 })
        assertThrows(IOException::class.java) { settings.saveCustom(identity("custom")) }
        assertFalse(store.isCurrentIdentityRevision(previous.revision))
    }

    @Test
    fun `runtime bootstrap uses selected plugin-owned identity only after matching receipt`() {
        val community = identity("community")
        val storage = Storage()
        val store = migrated(storage, PdlSelection(PdlSource.COMMUNITY, community))
        var opened = false
        var live = true
        var receipt: String? = null
        val cutoverId = "0123456789abcdef0123456789abcdef"
        val bootstrap = PdlRuntimeBootstrap(
            cutoverId, { receipt }, { opened = true; store }, { live }, { it() }, { 1_000 },
        )
        assertThrows(IllegalStateException::class.java) { bootstrap.prepare() }
        assertFalse(opened)
        receipt = cutoverId
        assertFalse(bootstrap.prepare().toString().contains(community))
        val settings = PdlOwnedSettings({ store }, access(), { community }, { 1_000 })
        settings.saveCustom(identity("custom"))
        assertNotNull(bootstrap.prepare())
        live = false
        assertThrows(IllegalStateException::class.java) { bootstrap.prepare() }
    }

    @Test
    fun `runtime bootstrap never falls back from missing or invalid custom identity`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        val nonce = ByteArray(16)
        store.stageOwned("snapshot", nonce, PdlOwnedState(PdlSource.CUSTOM, true, identity("community"), null))
        store.confirmOwnedAfterHostAck("snapshot", nonce)
        val cutoverId = "0123456789abcdef0123456789abcdef"
        val bootstrap = PdlRuntimeBootstrap(cutoverId, { cutoverId }, { store }, { true }, { it() }, { 1_000 })
        assertThrows(IllegalStateException::class.java) { bootstrap.prepare() }
        store.replaceOwned(PdlOwnedState(PdlSource.CUSTOM, true, identity("community"), "invalid"))
        assertThrows(IllegalArgumentException::class.java) { bootstrap.prepare() }
        store.replaceOwned(PdlOwnedState(PdlSource.CUSTOM, true, identity("community"), identity("expired", 999)))
        assertThrows(IllegalArgumentException::class.java) { bootstrap.prepare() }
    }

    @Test
    fun `confirmed cutover permits repair of invalid custom without community fallback`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        val nonce = ByteArray(16)
        store.stageOwned("snapshot", nonce, PdlOwnedState(PdlSource.CUSTOM, true, identity("community"), "invalid"))
        store.confirmOwnedAfterHostAck("snapshot", nonce)
        val fence = FakeRecoveryFence()
        var bindingCurrent = true
        val gate = PdlSettingsRecoveryGate(fence) { operation ->
            check(bindingCurrent) { "Cutover binding unavailable" }
            operation()
            check(bindingCurrent) { "Cutover binding unavailable" }
        }
        val settings = PdlOwnedSettings({ store }, gate::access, { error("must not use fallback") }, { 1_000 })
        assertEquals(PdlSource.CUSTOM, settings.snapshot().source)
        assertThrows(IllegalArgumentException::class.java) { settings.saveCustom("invalid") }
        assertEquals("invalid", store.owned().custom)
        val replacement = identity("repaired")
        assertEquals(PdlSource.CUSTOM, settings.saveCustom(replacement).source)
        assertEquals(replacement, store.owned().custom)
        assertEquals("invalid", store.importedSettings()?.custom)
        bindingCurrent = false
        assertThrows(IllegalStateException::class.java) { settings.saveCustom(identity("other")) }
        assertEquals(replacement, store.owned().custom)
    }

    @Test
    fun `identity summary source reflects selection rather than identity validity`() {
        for ((selected, custom, expected) in listOf(
            Triple(PdlSource.COMMUNITY, "invalid", IdentitySummary.Source.COMMUNITY),
            Triple(PdlSource.CUSTOM, "invalid", IdentitySummary.Source.CUSTOM),
            Triple(PdlSource.CUSTOM, null, IdentitySummary.Source.NONE),
            Triple(PdlSource.CUSTOM, "", IdentitySummary.Source.NONE),
            Triple(PdlSource.CUSTOM, " \t\n", IdentitySummary.Source.NONE),
        )) {
            val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
            val original = PdlOwnedState(selected, true, identity("community"), custom)
            val nonce = ByteArray(16)
            store.stageOwned("snapshot", nonce, original)
            store.confirmOwnedAfterHostAck("snapshot", nonce)
            val settings = PdlOwnedSettings({ store }, access(), { error("must not use fallback") })
            assertEquals(expected, settings.snapshot().identitySummarySource())
            assertEquals(selected, store.owned().source)
            assertEquals(custom, store.owned().custom)
        }
    }

    @Test
    fun `authenticated completion and drained runtime are both required`() {
        val storage = Storage()
        val community = identity("community")
        val store = migrated(storage, PdlSelection(PdlSource.COMMUNITY, community))
        var completed = false
        var stopped = false
        val gate = PdlSettingsRecoveryGate(FakeRecoveryFence()) { operation ->
            check(completed && stopped)
            operation()
        }
        val settings = PdlOwnedSettings({ store }, gate::access, { community }, { 1_000 })
        assertThrows(IllegalStateException::class.java) { settings.saveCustom(identity("custom")) }
        completed = true
        assertThrows(IllegalStateException::class.java) { settings.saveCustom(identity("custom")) }
        stopped = true
        assertEquals(PdlSource.CUSTOM, settings.saveCustom(identity("custom")).source)
    }

    @Test
    fun `local selections survive restart and retain immutable migrated identity`() {
        val storage = Storage()
        val community = identity("community")
        val custom = identity("custom")
        val store = migrated(storage, PdlSelection(PdlSource.COMMUNITY, community))
        val settings = PdlOwnedSettings({ store }, access(), { community }, { 1_000 })
        assertFalse(settings.snapshot().enabled)
        assertEquals(PdlSource.CUSTOM, settings.saveCustom(" $custom ").source)
        assertEquals(PdlSource.COMMUNITY, settings.selectCommunity().source)
        assertEquals(PdlSource.CUSTOM, settings.selectCustom().source)
        val restored = PdlMigrationStore(storage, SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        assertEquals(community, restored.confirmed()?.identity)
        val owned = restored.owned()
        assertFalse(owned.enabled)
        assertEquals(community, owned.community)
        assertEquals(custom, owned.custom)
        assertFalse(String(checkNotNull(storage.bytes), Charsets.ISO_8859_1).contains(custom))
        assertFalse(settings.snapshot().toString().contains(custom))
        assertThrows(IllegalStateException::class.java) {
            restored.stage("again", ByteArray(16), PdlSelection(PdlSource.COMMUNITY, community))
        }
    }

    @Test
    fun `invalid and expired edits cannot replace identity`() {
        val storage = Storage()
        val community = identity("community")
        val store = migrated(storage, PdlSelection(PdlSource.COMMUNITY, community))
        val settings = PdlOwnedSettings({ store }, access(), { community }, { 1_000 })
        assertThrows(IllegalArgumentException::class.java) { settings.saveCustom("invalid") }
        assertThrows(IllegalArgumentException::class.java) { settings.saveCustom(identity("expired", 999)) }
        assertEquals(PdlSource.COMMUNITY, settings.snapshot().source)
        assertFalse(settings.snapshot().hasCustom)
    }

    @Test
    fun `pending migration cannot be replaced by local settings`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        store.stage("transfer", ByteArray(16), PdlSelection(PdlSource.CUSTOM, "legacy"))
        val settings = PdlOwnedSettings({ store }, access(), { "" })
        assertThrows(IllegalStateException::class.java) { settings.snapshot() }
        assertThrows(IllegalStateException::class.java) { settings.selectCommunity() }
        assertNull(store.confirmed())
    }

    @Test
    fun `full snapshot stages without V1 and retains original after edits and retries`() {
        val storage = Storage()
        val key = SecretKeySpec(ByteArray(32), "AES")
        val store = PdlMigrationStore(storage, key)
        val community = identity("community")
        val initial = PdlOwnedState(PdlSource.CUSTOM, true, community, null)
        val nonce = ByteArray(16) { 3 }
        store.stageOwned("snapshot", nonce, initial)
        assertNull(store.confirmed())
        assertThrows(IllegalStateException::class.java) { store.owned() }
        assertThrows(IllegalStateException::class.java) { store.confirmOwnedAfterHostAck("snapshot", ByteArray(16)) }
        store.stageOwned("snapshot", nonce, initial)
        store.confirmOwnedAfterHostAck("snapshot", nonce)
        assertEquals("", store.confirmed()?.identity)
        assertNull(store.importedSettings()?.custom)
        assertTrue(checkNotNull(store.importedSettings()).enabled)
        val active = PdlOwnedSettings({ store }, access(), { community }, { 1_000 })
        val custom = identity("new")
        active.saveCustom(custom)
        store.stageOwned("snapshot", nonce, initial)
        store.confirmOwnedAfterHostAck("snapshot", nonce)
        val restored = PdlMigrationStore(storage, key)
        assertNull(restored.importedSettings()?.custom)
        assertEquals(custom, restored.owned().custom)
        val retryNonce = ByteArray(16) { 8 }
        store.stageOwned("new-binding", retryNonce, initial)
        assertThrows(IllegalStateException::class.java) { store.owned() }
        store.confirmOwnedAfterHostAck("new-binding", retryNonce)
        assertEquals(custom, store.owned().custom)
        assertNull(store.importedSettings()?.custom)
        assertThrows(IllegalStateException::class.java) {
            store.stageOwned("snapshot", nonce, PdlOwnedState(PdlSource.CUSTOM, true, community, ""))
        }
    }

    @Test
    fun `full snapshot rejects mismatched previously confirmed V1`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        store.stage("v1", ByteArray(16), PdlSelection(PdlSource.CUSTOM, "legacy"))
        store.confirmAfterHostAck("v1", ByteArray(16))
        assertThrows(IllegalStateException::class.java) {
            store.stageOwned("snapshot", ByteArray(16),
                PdlOwnedState(PdlSource.CUSTOM, true, "community", "different"))
        }
        assertEquals("legacy", store.confirmed()?.identity)
    }

    @Test
    fun `authenticated snapshot stages before acknowledgment and confirms after it`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
        val original = PdlOwnedState(PdlSource.CUSTOM, true, identity("community"), "legacy-invalid")
        val nonce = ByteArray(16) { 4 }
        var acknowledged = false
        val migration = PdlSettingsMigration(
            store, { true },
            { PdlSettingsTransfer(it, nonce, original) },
            { id, received ->
                assertEquals("snapshot", id)
                assertArrayEquals(nonce, received)
                assertNull(store.importedSettings())
                acknowledged = true
            },
            { operation -> assertTrue(acknowledged); operation() },
        )
        migration.migrate("snapshot")
        assertEquals("legacy-invalid", store.confirmed()?.identity)
        assertTrue(checkNotNull(store.importedSettings()).enabled)
        assertEquals("legacy-invalid", store.owned().custom)
    }

    @Test
    fun `lost acknowledgment or session confirmation leaves snapshot unconfirmed`() {
        for (loseAck in listOf(true, false)) {
            val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))
            var live = true
            val migration = PdlSettingsMigration(
                store, { live },
                { PdlSettingsTransfer(it, ByteArray(16), PdlOwnedState(PdlSource.COMMUNITY, false, "legacy", null)) },
                { _, _ ->
                    if (loseAck) throw IOException("synthetic acknowledgment failure")
                    live = false
                },
                { operation -> if (live) operation() },
            )
            assertThrows(Exception::class.java) { migration.migrate("snapshot") }
            assertNull(store.confirmed())
            assertNull(store.importedSettings())
            live = true
            assertThrows(IllegalStateException::class.java) { migration.migrate("snapshot") }
        }
    }

    @Test
    fun `uncertain write poisons gate and preserves original receipt`() {
        val storage = Storage()
        val original = identity("community")
        val store = migrated(storage, PdlSelection(PdlSource.COMMUNITY, original))
        val recovery = FakeRecoveryFence()
        val settings = PdlOwnedSettings({ store }, PdlSettingsRecoveryGate(recovery, { it() })::access, { original }, { 1_000 })
        storage.failAfterWrite = true
        assertThrows(IOException::class.java) { settings.saveCustom(identity("custom")) }
        storage.failAfterWrite = false
        assertThrows(IllegalStateException::class.java) { settings.snapshot() }
        assertEquals(original, store.confirmed()?.identity)
    }
}
