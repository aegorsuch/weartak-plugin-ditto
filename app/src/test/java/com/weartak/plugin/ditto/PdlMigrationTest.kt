// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.group.GroupBlobStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PdlMigrationTest {
    private class Storage : GroupBlobStore {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
    }

    private val nonce = ByteArray(16) { (it + 1).toByte() }
    private fun store() = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))

    @Test
    fun `host acknowledgment promotes persisted selection`() {
        val store = store()
        var acknowledged = false
        val migration = PdlMigration(
            store, { true },
            { PdlTransfer(it, nonce, PdlSelection(PdlSource.CUSTOM, "synthetic")) },
            { id, received ->
                assertNull(store.confirmed())
                assertEquals("transfer", id)
                assertArrayEquals(nonce, received)
                acknowledged = true
            },
            { it() },
        )
        migration.migrate("transfer")
        assertTrue(acknowledged)
        assertEquals(PdlSource.CUSTOM, store.confirmed()?.source)
        assertEquals("synthetic", store.confirmed()?.identity)
    }

    @Test
    fun `failed or revoked acknowledgment leaves prior confirmed identity intact`() {
        val store = store()
        store.stage("prior", nonce, PdlSelection(PdlSource.COMMUNITY, "previous"))
        store.confirmAfterHostAck("prior", nonce)
        for (revoke in listOf(false, true)) {
            var valid = true
            val migration = PdlMigration(
                store, { valid },
                { PdlTransfer(it, nonce, PdlSelection(PdlSource.COMMUNITY, "previous")) },
                { _, _ ->
                    if (revoke) valid = false else throw IllegalStateException("synthetic failure")
                },
                { action -> if (valid) action() },
            )
            assertThrows(IllegalStateException::class.java) {
                migration.migrate(if (revoke) "revoked" else "failed")
            }
            assertEquals("previous", store.confirmed()?.identity)
        }
    }

    @Test
    fun `timed out acknowledgment cannot promote late result`() {
        val store = store()
        var reads = 0
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val migration = PdlMigration(
            store, { true },
            { reads++; PdlTransfer(it, nonce, PdlSelection(PdlSource.CUSTOM, "synthetic")) },
            { _, _ ->
                entered.countDown()
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                } finally {
                    done.countDown()
                }
            },
            { it() }, 500,
        )
        try {
            assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
            assertEquals(0L, entered.count)
            assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
            assertEquals(1, reads)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNull(store.confirmed())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `uncertain transfer requires same id and immutable response in this session`() {
        val store = store()
        var reads = 0
        var changed = false
        val migration = PdlMigration(
            store, { true },
            {
                reads++
                PdlTransfer(it, if (changed) ByteArray(16) else nonce, PdlSelection(PdlSource.CUSTOM, "synthetic"))
            },
            { _, _ -> throw IllegalStateException("synthetic lost acknowledgment") },
            { it() },
        )
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertThrows(IllegalStateException::class.java) { migration.migrate("different") }
        assertEquals(1, reads)
        changed = true
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertEquals(2, reads)
        assertNull(store.confirmed())
    }

    @Test
    fun `invalid transfer id is rejected before host read`() {
        var reads = 0
        val migration = PdlMigration(
            store(), { true },
            { reads++; PdlTransfer(it, nonce, PdlSelection(PdlSource.CUSTOM, "")) },
            { _, _ -> },
            { it() },
        )
        assertThrows(IllegalArgumentException::class.java) { migration.migrate("invalid\uD800") }
        assertEquals(0, reads)
    }

    @Test
    fun `exact transfer can be retried after lost acknowledgment`() {
        val store = store()
        var attempts = 0
        val migration = PdlMigration(
            store, { true },
            { PdlTransfer(it, nonce, PdlSelection(PdlSource.CUSTOM, "synthetic")) },
            { _, _ ->
                attempts++
                if (attempts == 1) throw IllegalStateException("synthetic lost acknowledgment")
            },
            { it() },
        )
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertNull(store.confirmed())
        migration.migrate("transfer")
        assertEquals(2, attempts)
        assertEquals("synthetic", store.confirmed()?.identity)
    }
}
