// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.IBinder
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeState
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class GuardedRuntimeTest {
    private class Session : Binder() {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { recipients.add(recipient) }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = recipients.remove(recipient)
        fun die() {
            alive = false
            recipients.toList().forEach { it.binderDied() }
        }
    }

    private class FakeHandle : GuardedRuntimeHandle {
        var startResult = true
        var workersResult = true
        var closeResult = true
        var onStart: () -> Unit = {}
        val calls = mutableListOf<String>()
        override fun start(): Boolean { calls += "start"; onStart(); return startResult }
        override fun stopWorkersAndJoin(): Boolean { calls += "workers"; return workersResult }
        override fun close(): Boolean { calls += "close"; return closeResult }
    }

    private val host = object : IDittoHostControlV1.Stub() {
        override fun quiesceBundledEngine() = true
    }

    @After fun resetCaller() = ShadowBinder.reset()

    private fun setup(handle: FakeHandle, recovery: Boolean = true, provisioned: Boolean = true):
        Pair<DittoRuntimeBinder, TrackerDittoOwnership> {
        ShadowBinder.setCallingUid(123)
        val runtime = GuardedRuntime(GuardedRuntimeFactory { handle }, RuntimeProvisioning { provisioned }, FakeRecoveryFence(recovery))
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        return DittoRuntimeBinder(owner, runtime) to owner
    }

    @Test
    fun `process restart without recovery proof denies acquisition`() {
        val handle = FakeHandle()
        val (binder, _) = setup(handle, recovery = false)
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, binder.acquire(Session(), host).status)
        assertTrue(handle.calls.isEmpty())
    }

    @Test
    fun `missing provisioning never opens runtime`() {
        val handle = FakeHandle()
        val (binder, _) = setup(handle, provisioned = false)
        val session = Session()
        val lease = binder.acquire(session, host)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.start(session, lease.generation).code)
        assertTrue(handle.calls.isEmpty())
    }

    @Test
    fun `ready and stopped require successful startup worker join and close`() {
        val handle = FakeHandle()
        val (binder, _) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        val started = binder.start(session, lease.generation)
        assertEquals(DittoRuntimeResultCode.OK, started.code)
        assertEquals(DittoRuntimeState.READY, started.status?.state)
        val stopped = binder.stop(session, lease.generation)
        assertEquals(DittoRuntimeResultCode.OK, stopped.code)
        assertEquals(DittoRuntimeState.STOPPED, stopped.status?.state)
        assertEquals(listOf("start", "workers", "close"), handle.calls)
        assertEquals(DittoContractV1.LEASE_STOPPED, binder.release(session, lease.generation).status)
    }

    @Test
    fun `partial start failure closes runtime without reporting ready`() {
        val handle = FakeHandle().apply { startResult = false }
        val (binder, _) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
        assertEquals(listOf("start", "workers", "close"), handle.calls)
        assertEquals(DittoContractV1.LEASE_STOPPED, binder.release(session, lease.generation).status)
    }

    @Test
    fun `close failure fences future ownership and never reports stopped`() {
        val handle = FakeHandle().apply { closeResult = false }
        val (binder, owner) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        binder.start(session, lease.generation)
        val stopped = binder.stop(session, lease.generation)
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, stopped.code)
        assertNull(stopped.status)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
        assertFalse(owner.available())
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.acquire(Session(), host).status)
    }

    @Test
    fun `failed worker join still closes but does not prove shutdown`() {
        val handle = FakeHandle().apply { workersResult = false }
        val (binder, owner) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        binder.start(session, lease.generation)
        val result = binder.stop(session, lease.generation)
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, result.code)
        assertNull(result.status)
        assertEquals(listOf("start", "workers", "close"), handle.calls)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
        assertFalse(owner.available())
    }

    @Test
    fun `factory failure fences ownership when partial creation cannot be ruled out`() {
        ShadowBinder.setCallingUid(123)
        val runtime = GuardedRuntime(
            GuardedRuntimeFactory { throw IllegalStateException("synthetic") },
            RuntimeProvisioning { true },
            FakeRecoveryFence(),
        )
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val session = Session()
        val lease = binder.acquire(session, host)
        assertEquals(DittoRuntimeResultCode.INTERNAL_ERROR, binder.start(session, lease.generation).code)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.release(session, lease.generation).status)
        assertFalse(owner.available())
    }

    @Test
    fun `owner death drains workers and closes before allowing release`() {
        val handle = FakeHandle()
        val (binder, _) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        binder.start(session, lease.generation)
        session.die()
        assertEquals(listOf("start", "workers", "close"), handle.calls)
        assertEquals(DittoContractV1.LEASE_STALE, binder.release(session, lease.generation).status)
    }

    @Test
    fun `death during partial start fences and closes without reporting ready`() {
        val handle = FakeHandle()
        val (binder, owner) = setup(handle)
        val session = Session()
        val lease = binder.acquire(session, host)
        handle.onStart = { session.die() }
        val result = binder.start(session, lease.generation)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, result.code)
        assertNull(result.status)
        assertEquals(listOf("start", "workers", "close"), handle.calls)
        assertFalse(owner.available())
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.acquire(Session(), host).status)
    }

    @Test
    fun `death during provisioning prevents runtime construction`() {
        ShadowBinder.setCallingUid(123)
        val session = Session()
        val handle = FakeHandle()
        var opens = 0
        val runtime = GuardedRuntime(
            GuardedRuntimeFactory { opens++; handle },
            RuntimeProvisioning { session.die(); true },
            FakeRecoveryFence(),
        )
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val lease = binder.acquire(session, host)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.start(session, lease.generation).code)
        assertEquals(0, opens)
        assertTrue(handle.calls.isEmpty())
    }

    @Test
    fun `death during construction closes handle without starting it`() {
        ShadowBinder.setCallingUid(123)
        val session = Session()
        val handle = FakeHandle()
        val runtime = GuardedRuntime(
            GuardedRuntimeFactory { session.die(); handle },
            RuntimeProvisioning { true },
            FakeRecoveryFence(),
        )
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val lease = binder.acquire(session, host)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.start(session, lease.generation).code)
        assertEquals(listOf("workers", "close"), handle.calls)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, binder.acquire(Session(), host).status)
    }
}
