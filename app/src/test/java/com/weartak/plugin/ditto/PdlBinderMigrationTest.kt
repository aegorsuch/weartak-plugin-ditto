// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.pdltransfer.v1.IPdlTransferV1
import com.weartak.plugin.sdk.pdltransfer.v1.PdlTransferContractV1
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PdlBinderMigrationTest {
    private class Storage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private class Host : IPdlTransferV1.Stub() {
        var recipient: IBinder.DeathRecipient? = null
        var live = true
        var reads = 0
        var acknowledge: (String, String, ByteArray) -> Int = { _, _, _ -> PdlTransferContractV1.OK }
        var readResult: (String, String) -> Bundle = { _, id ->
            Bundle().apply {
                putInt(PdlTransferContractV1.KEY_CODE, PdlTransferContractV1.OK)
                putString(PdlTransferContractV1.KEY_TRANSFER_ID, id)
                putInt(PdlTransferContractV1.KEY_SOURCE, PdlTransferContractV1.CUSTOM)
                putString(PdlTransferContractV1.KEY_IDENTITY, "")
                putByteArray(PdlTransferContractV1.KEY_NONCE, ByteArray(16) { 1 })
            }
        }
        override fun isBinderAlive() = live
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        override fun read(sessionId: String, transferId: String): Bundle {
            reads++
            return readResult(sessionId, transferId)
        }
        override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int =
            acknowledge.invoke(sessionId, transferId, nonce)
        fun die() { live = false; recipient?.binderDied() }
    }

    private fun store() = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))

    @Test
    fun `authenticated session stages before acknowledgment and preserves empty custom`() {
        val store = store()
        val host = Host()
        host.acknowledge = { session, id, nonce ->
            assertEquals("session", session)
            assertEquals("transfer", id)
            assertArrayEquals(ByteArray(16) { 1 }, nonce)
            assertNull(store.confirmed())
            PdlTransferContractV1.OK
        }
        PdlBinderMigration("session", host, store, { true }, { it() }, {}).use {
            it.migrate("transfer")
        }
        assertEquals(PdlSource.CUSTOM, store.confirmed()?.source)
        assertEquals("", store.confirmed()?.identity)
        assertNull(host.recipient)
    }

    @Test
    fun `invalid session response and host death do not promote`() {
        val store = store()
        val host = Host()
        var valid = true
        var dead = false
        val migration = PdlBinderMigration("session", host, store, { valid }, { if (valid) it() }, { dead = true })
        host.readResult = { _, _ -> Bundle().apply { putInt(PdlTransferContractV1.KEY_CODE, PdlTransferContractV1.OK) } }
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertNull(store.confirmed())
        host.die()
        assertTrue(dead)
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertEquals(1, host.reads)
        migration.close()
        valid = false
    }

    @Test
    fun `host acknowledgment rejection cannot promote`() {
        val store = store()
        val host = Host()
        host.acknowledge = { _, _, _ -> PdlTransferContractV1.CHANGED }
        PdlBinderMigration("session", host, store, { true }, { it() }, {}).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertNull(store.confirmed())
    }

    @Test
    fun `generated proxy transfers and acknowledges exact session`() {
        val store = store()
        val host = Host()
        var acknowledged = false
        host.acknowledge = { session, id, _ ->
            assertEquals("bound-session", session)
            assertEquals("transfer", id)
            acknowledged = true
            PdlTransferContractV1.OK
        }
        val remote = object : Binder() {
            override fun queryLocalInterface(descriptor: String): IInterface? = null
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
                host.transact(code, data, reply, flags)
        }
        PdlBinderMigration("bound-session", remote, store, { true }, { it() }, {}).use {
            it.migrate("transfer")
        }
        assertTrue(acknowledged)
        assertEquals("", store.confirmed()?.identity)
    }

    @Test
    fun `revoked binding blocks host read`() {
        val store = store()
        val host = Host()
        var valid = true
        val migration = PdlBinderMigration("session", host, store, { valid }, { if (valid) it() }, {})
        valid = false
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertEquals(0, host.reads)
        migration.close()
    }
}
