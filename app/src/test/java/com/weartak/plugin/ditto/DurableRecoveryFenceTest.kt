// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class DurableRecoveryFenceTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("synthetic-fence", Context.MODE_PRIVATE)

    @Test
    fun `missing and invalid records cannot establish clean state`() {
        assertFalse(DurableRecoveryFence(prefs).canBegin())
        prefs.edit().putString("runtime_ownership_state", "unexpected").commit()
        assertFalse(DurableRecoveryFence(prefs).canBegin())
    }

    @Test
    fun `dirty state survives recreation and cannot be cleared by new process`() {
        prefs.edit().putString("runtime_ownership_state", "clean").commit()
        val first = DurableRecoveryFence(prefs)
        assertTrue(first.markDirty())
        val restarted = DurableRecoveryFence(prefs)
        assertFalse(restarted.canBegin())
        assertFalse(restarted.markCleanAfterLocalShutdown())
        assertFalse(DurableRecoveryFence(prefs).canBegin())
        assertTrue(first.markCleanAfterLocalShutdown())
        assertTrue(DurableRecoveryFence(prefs).canBegin())
    }

    @Test
    fun `storage write failure latches unavailable`() {
        prefs.edit().putString("runtime_ownership_state", "clean").commit()
        val failing = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        val fence = DurableRecoveryFence(failing)
        assertFalse(fence.markDirty())
        assertFalse(fence.canBegin())
    }

    @Test
    fun `lease marks dirty before quiescence and failed close stays dirty after restart`() {
        prefs.edit().putString("runtime_ownership_state", "clean").commit()
        val fence = DurableRecoveryFence(prefs)
        val handle = object : GuardedRuntimeHandle {
            override fun start() = true
            override fun stopWorkersAndJoin() = true
            override fun close() = false
        }
        val runtime = GuardedRuntime(GuardedRuntimeFactory { handle }, RuntimeProvisioning { UnspecifiedRuntimeInputs }, fence)
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine(): Boolean {
                assertEquals("dirty", prefs.getString("runtime_ownership_state", null))
                return true
            }
        }
        try {
            ShadowBinder.setCallingUid(123)
            val lease = binder.acquire(session, host)
            assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
            binder.start(session, lease.generation)
            binder.stop(session, lease.generation)
            assertFalse(DurableRecoveryFence(prefs).canBegin())
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
        } finally {
            ShadowBinder.reset()
        }
    }
}
