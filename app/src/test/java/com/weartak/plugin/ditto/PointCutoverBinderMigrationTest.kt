// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.weartak.plugin.ditto.document.PointSnapshotImporter
import com.weartak.plugin.ditto.document.PointSnapshotStore
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.sdk.pointcutover.v1.IPointCutoverV1
import com.weartak.plugin.sdk.pointcutover.v1.PointCutoverContractV1
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PointCutoverBinderMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private class Marker : GroupBlobStore {
        var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private class Host(val payload: File) : IPointCutoverV1.Stub() {
        var recipient: IBinder.DeathRecipient? = null
        var live = true
        var reads = 0
        var acks = 0
        var mode = ParcelFileDescriptor.MODE_READ_ONLY
        var nonceByte: Byte = 7
        var code = PointCutoverContractV1.OK
        var readCode = PointCutoverContractV1.OK
        var beforeRead: () -> Unit = {}
        var beforeAck: () -> Unit = {}
        var addUnexpectedDescriptor = false
        @Volatile
        var sent: ParcelFileDescriptor? = null
        var unexpected: ParcelFileDescriptor? = null
        override fun isBinderAlive() = live
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        override fun read(sessionId: String, transferId: String): Bundle {
            reads++
            beforeRead()
            if (readCode != PointCutoverContractV1.OK) return Bundle().apply { putInt("code", readCode) }
            return Bundle().apply {
                putInt("code", PointCutoverContractV1.OK)
                putInt("version", 1)
                putString("transferId", transferId)
                putByteArray("nonce", ByteArray(16) { nonceByte })
                putParcelable("payload", ParcelFileDescriptor.open(payload, mode).also { sent = it })
                putLong("length", payload.length())
                putInt("localCount", 0)
                putInt("watermarkCount", 0)
                putByteArray("digest", MessageDigest.getInstance("SHA-256").digest(payload.readBytes()))
                if (addUnexpectedDescriptor) {
                    putParcelable("unexpected", ParcelFileDescriptor.open(payload, mode).also { unexpected = it })
                }
            }
        }
        override fun acknowledge(sessionId: String, transferId: String, nonce: ByteArray): Int {
            beforeAck()
            assertEquals("bound-session", sessionId)
            assertEquals("transfer", transferId)
            assertArrayEquals(ByteArray(16) { nonceByte }, nonce)
            acks++
            return code
        }
        fun die() { live = false; recipient?.binderDied() }
    }

    private fun payload(): File {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.write("WTPAIR01".toByteArray(Charsets.US_ASCII))
            it.writeInt(1)
            it.writeInt(0)
            it.writeInt(0)
        }
        return folder.newFile().also { it.writeBytes(bytes.toByteArray()) }
    }

    private fun migration(
        binder: IBinder,
        marker: Marker,
        valid: () -> Boolean = { true },
        death: () -> Unit = {},
        describe: (ParcelFileDescriptor) -> PointDescriptorInfo = { PointDescriptorInfo(true, 20, true) },
        timeoutMillis: Long = 5_000,
        guard: (() -> Unit) -> Unit = { it() },
    ): PointCutoverBinderMigration {
        val snapshot = PointSnapshotStore(File(folder.root, "snapshot-${UUID.randomUUID()}")) { }
        val context = RuntimeEnvironment.getApplication()
        val local = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val remote = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val importer = PointSnapshotImporter(snapshot, marker, local, remote, {}, valid, { it() }, PointAccessGate())
        return PointCutoverBinderMigration(
            "bound-session", binder, snapshot, importer, valid, guard, death, timeoutMillis, describe,
        )
    }

    @Test
    fun `generated proxy imports before ack`() {
        val host = Host(payload())
        val remote = object : Binder() {
            override fun queryLocalInterface(descriptor: String): IInterface? = null
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                val handled = host.transact(code, data, reply, flags)
                host.sent?.close()
                host.sent = null
                return handled
            }
        }
        val marker = Marker()
        host.beforeAck = { assertTrue(String(checkNotNull(marker.value)).startsWith("complete:")) }
        migration(remote, marker).use { it.migrate("transfer") }
        assertTrue(String(checkNotNull(marker.value)).startsWith("complete:"))
        assertEquals(1, host.acks)
    }

    @Test
    fun `writable descriptor cannot be imported or acknowledged`() {
        val host = Host(payload())
        host.mode = ParcelFileDescriptor.MODE_READ_WRITE
        val marker = Marker()
        migration(host, marker, describe = { PointDescriptorInfo(true, 20, false) }).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertNull(marker.value)
        assertEquals(0, host.acks)
    }

    @Test
    fun `host death prevents reads and release unlinks`() {
        val host = Host(payload())
        var dead = false
        val migration = migration(host, Marker(), death = { dead = true })
        host.die()
        assertTrue(dead)
        assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
        assertEquals(0, host.reads)
        migration.close()
    }

    @Test
    fun `unexpected descriptors in malformed response are closed`() {
        val host = Host(payload())
        host.addUnexpectedDescriptor = true
        val marker = Marker()
        migration(host, marker).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertFalse(checkNotNull(host.sent).fileDescriptor.valid())
        assertFalse(checkNotNull(host.unexpected).fileDescriptor.valid())
        assertNull(marker.value)
        assertEquals(0, host.acks)
    }

    @Test
    fun `uncertain ack blocks retry`() {
        val host = Host(payload())
        host.code = PointCutoverContractV1.UNCERTAIN
        migration(host, Marker()).use {
            val error = assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
            assertEquals("Point host acknowledgment failed: 10", error.message)
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertEquals(1, host.reads)
        assertEquals(1, host.acks)
    }

    @Test
    fun `uncertain read blocks retry`() {
        val host = Host(payload())
        host.readCode = PointCutoverContractV1.UNCERTAIN
        migration(host, Marker()).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertEquals(1, host.reads)
        assertEquals(0, host.acks)
    }

    @Test
    fun `unknown acknowledgment and lost session confirmation block retry`() {
        val unknown = Host(payload())
        unknown.code = 999
        migration(unknown, Marker()).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertEquals(1, unknown.acks)

        val host = Host(payload())
        var guards = 0
        val guard: (() -> Unit) -> Unit = {
            guards++
            it()
            if (guards == 2) error("Session lost after ACK")
        }
        migration(host, Marker(), guard = guard).use {
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertEquals(1, host.reads)
        assertEquals(1, host.acks)
    }

    @Test
    fun `same transfer retries but changed nonce never acknowledges`() {
        val host = Host(payload())
        migration(host, Marker()).use {
            it.migrate("transfer")
            it.migrate("transfer")
            host.nonceByte = 8
            assertThrows(IllegalStateException::class.java) { it.migrate("transfer") }
        }
        assertEquals(3, host.reads)
        assertEquals(2, host.acks)
    }

    @Test
    fun `timed out late read cannot import or acknowledge and closes descriptor`() {
        val host = Host(payload())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        host.beforeRead = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val marker = Marker()
        val migration = migration(host, marker, timeoutMillis = 250)
        try {
            assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { migration.migrate("transfer") }
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((host.sent == null || host.sent!!.fileDescriptor.valid()) && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertNotNull(host.sent)
            assertFalse(host.sent!!.fileDescriptor.valid())
            assertNull(marker.value)
            assertEquals(0, host.acks)
        } finally {
            release.countDown()
            migration.close()
        }
    }
}
