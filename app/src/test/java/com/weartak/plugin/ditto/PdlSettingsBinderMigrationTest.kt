// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.pdlsnapshot.v1.IPdlSnapshotV1
import com.weartak.plugin.sdk.pdlsnapshot.v1.PdlSnapshotContractV1
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PdlSettingsBinderMigrationTest {
    private class Storage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private class Host : IPdlSnapshotV1.Stub() {
        var recipient: IBinder.DeathRecipient? = null
        var live = true
        var ack: (String, String, ByteArray) -> Int = { _, _, _ -> PdlSnapshotContractV1.OK }
        var response: (String) -> Bundle = { id ->
            Bundle().apply {
                putInt(PdlSnapshotContractV1.KEY_CODE, PdlSnapshotContractV1.OK)
                putString(PdlSnapshotContractV1.KEY_TRANSFER_ID, id)
                putBoolean(PdlSnapshotContractV1.KEY_ENABLED, true)
                putInt(PdlSnapshotContractV1.KEY_SOURCE, PdlSnapshotContractV1.CUSTOM)
                putString(PdlSnapshotContractV1.KEY_COMMUNITY_IDENTITY, "community")
                putString(PdlSnapshotContractV1.KEY_CUSTOM_IDENTITY, null)
                putByteArray(PdlSnapshotContractV1.KEY_NONCE, ByteArray(16) { 7 })
            }
        }
        override fun isBinderAlive() = live
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        override fun read(sessionId: String, transferId: String) = response(transferId)
        override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray) =
            ack(sessionId, transferId, nonce)
    }

    private fun store() = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32), "AES"))

    @Test
    fun `proxy stages full snapshot before ack and preserves nullable custom`() {
        val store = store()
        val host = Host()
        host.ack = { session, id, nonce ->
            assertEquals("bound-session", session)
            assertEquals("snapshot", id)
            assertArrayEquals(ByteArray(16) { 7 }, nonce)
            assertNull(store.importedSettings())
            PdlSnapshotContractV1.OK
        }
        val remote = object : Binder() {
            override fun queryLocalInterface(descriptor: String): IInterface? = null
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
                host.transact(code, data, reply, flags)
        }
        PdlSettingsBinderMigration("bound-session", remote, store, { true }, { it() }, {}).use {
            it.migrate("snapshot")
        }
        assertTrue(checkNotNull(store.importedSettings()).enabled)
        assertNull(store.importedSettings()?.custom)
        assertEquals("", store.confirmed()?.identity)
    }

    @Test
    fun `malformed response and lost session never confirm`() {
        for (invalidResponse in listOf(true, false)) {
            val store = store()
            val host = Host()
            var live = true
            if (invalidResponse) {
                host.response = { Bundle().apply { putInt(PdlSnapshotContractV1.KEY_CODE, PdlSnapshotContractV1.OK) } }
            } else {
                host.ack = { _, _, _ -> live = false; PdlSnapshotContractV1.OK }
            }
            PdlSettingsBinderMigration("session", host, store, { live }, { if (live) it() }, {}).use {
                assertThrows(IllegalStateException::class.java) { it.migrate("snapshot") }
            }
            assertNull(store.importedSettings())
        }
    }
}
