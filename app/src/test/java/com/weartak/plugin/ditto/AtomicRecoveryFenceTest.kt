// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AtomicRecoveryFenceTest {
    @get:Rule val folder = TemporaryFolder()
    private class Storage(var bytes: ByteArray? = null) : GroupBlobStore {
        var failWrite = false
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) {
            this.bytes = bytes.copyOf()
            if (failWrite) throw IOException("synthetic sync failure")
        }
    }

    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences(
        "atomic-fence-${java.util.UUID.randomUUID()}", Context.MODE_PRIVATE,
    )

    @Test
    fun `missing or invalid atomic state never promotes legacy clean`() {
        val prefs = prefs()
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val storage = Storage()
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        storage.bytes = "invalid".toByteArray()
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        assertEquals("clean", prefs.getString("runtime_ownership_state", null))
    }

    @Test
    fun `both fences remain dirty across restart until owner completes shutdown`() {
        val prefs = prefs()
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val storage = Storage("clean".toByteArray())
        val fence = AtomicRecoveryFence(DurableRecoveryFence(prefs), storage)
        assertTrue(fence.canBegin())
        assertTrue(fence.markDirty())
        assertEquals("dirty", String(checkNotNull(storage.bytes)))
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).markCleanAfterLocalShutdown())
        assertTrue(fence.markCleanAfterLocalShutdown())
        assertTrue(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
    }

    @Test
    fun `atomic write failure cannot admit runtime even if legacy remains clean`() {
        val prefs = prefs()
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val storage = Storage("clean".toByteArray()).apply { failWrite = true }
        val fence = AtomicRecoveryFence(DurableRecoveryFence(prefs), storage)
        assertFalse(fence.markDirty())
        assertFalse(fence.canBegin())
        assertEquals("clean", prefs.getString("runtime_ownership_state", null))
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
    }

    @Test
    fun `legacy dirty write failure leaves atomic state dirty`() {
        val storage = Storage("clean".toByteArray())
        val legacy = object : RecoveryFence {
            override fun canBegin() = true
            override fun markDirty() = false
            override fun isCurrentAttemptDirty() = false
            override fun markCleanAfterLocalShutdown() = false
        }
        val fence = AtomicRecoveryFence(legacy, storage)
        assertFalse(fence.markDirty())
        assertEquals("dirty", String(checkNotNull(storage.bytes)))
        assertFalse(AtomicRecoveryFence(legacy, storage).canBegin())
    }

    @Test
    fun `legacy dirty or missing remains unavailable even with atomic clean`() {
        val prefs = prefs()
        val storage = Storage("clean".toByteArray())
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        assertTrue(prefs.edit().putString("runtime_ownership_state", "dirty").commit())
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        assertEquals("dirty", prefs.getString("runtime_ownership_state", null))
    }

    @Test
    fun `filesystem fence survives reopen and sync failures stay unavailable`() {
        val prefs = prefs()
        assertTrue(prefs.edit().putString("runtime_ownership_state", "clean").commit())
        val file = File(folder.root, "fence")
        var failSync = false
        val storage = AtomicGroupBlobStore(file) {
            if (failSync) throw IOException("synthetic directory sync failure")
        }
        storage.write("clean".toByteArray())
        val fence = AtomicRecoveryFence(DurableRecoveryFence(prefs), storage)
        assertTrue(fence.markDirty())
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        assertTrue(fence.markCleanAfterLocalShutdown())
        assertTrue(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
        failSync = true
        assertFalse(AtomicRecoveryFence(DurableRecoveryFence(prefs), storage).canBegin())
    }
}
