// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class TrackerDittoOwnershipTest {
    private val uid = 12345
    private val runtime = Runtime()
    private val ownership = TrackerDittoOwnership({ it == uid }, runtime)

    private class Runtime : TrackerOwnershipRuntime {
        var canAcquire = true
        var stopped = true
        var stops = 0
        override fun canAcquireLease() = canAcquire
        override fun stopAndProveStopped(): Boolean {
            stops++
            return stopped
        }
    }

    private class Session : Binder() {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (!alive) throw RemoteException("dead")
            recipients.add(recipient)
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) =
            recipients.remove(recipient)
        fun die() {
            alive = false
            recipients.toList().forEach { it.binderDied() }
        }
    }

    private class Host(val quiesce: () -> Boolean = { true }) : IDittoHostControlV1.Stub() {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (!alive) throw RemoteException("dead")
            recipients.add(recipient)
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) =
            recipients.remove(recipient)
        override fun quiesceBundledEngine() = quiesce()
        fun die() {
            alive = false
            recipients.toList().forEach { it.binderDied() }
        }
    }

    private fun authorized() = ShadowBinder.setCallingUid(uid)

    @After
    fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `disabled runtime never quiesces or grants ownership`() {
        authorized()
        var calls = 0
        val disabled = TrackerDittoOwnership({ it == uid }, null)
        assertFalse(disabled.available())
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, disabled.acquire(Session(), Host { calls++; true }).status)
        assertEquals(0, calls)
    }

    @Test
    fun `each ownership call rejects an unauthorized uid`() {
        ShadowBinder.setCallingUid(uid + 1)
        assertThrows(SecurityException::class.java) { ownership.acquire(Session(), Host()) }
        assertThrows(SecurityException::class.java) { ownership.release(Session(), 1) }
    }

    @Test
    fun `failed or false quiescence never grants a lease`() {
        authorized()
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, ownership.acquire(Session(), Host { false }).status)
        assertEquals(
            DittoContractV1.LEASE_UNAVAILABLE,
            ownership.acquire(Session(), Host { throw RemoteException("failed") }).status,
        )
        assertEquals(0, runtime.stops)
        assertTrue(ownership.available())
    }

    @Test
    fun `lease is exclusive and stale generations cannot release it`() {
        authorized()
        val first = Session()
        val acquired = ownership.acquire(first, Host())
        assertEquals(DittoContractV1.LEASE_ACQUIRED, acquired.status)
        assertEquals(DittoContractV1.LEASE_BUSY, ownership.acquire(Session(), Host()).status)
        assertEquals(DittoContractV1.LEASE_STALE, ownership.release(first, acquired.generation + 1).status)
        assertEquals(DittoContractV1.LEASE_STALE, ownership.release(Session(), acquired.generation).status)
        assertEquals(DittoContractV1.LEASE_STOPPED, ownership.release(first, acquired.generation).status)
        val second = ownership.acquire(first, Host())
        assertEquals(DittoContractV1.LEASE_ACQUIRED, second.status)
        assertTrue(second.generation > acquired.generation)
        assertEquals(DittoContractV1.LEASE_STALE, ownership.release(first, acquired.generation).status)
        assertEquals(DittoContractV1.LEASE_STOPPED, ownership.release(first, second.generation).status)
        assertEquals(2, runtime.stops)
    }

    @Test
    fun `session death cleans up and failed cleanup fences all future leases`() {
        authorized()
        val session = Session()
        assertEquals(DittoContractV1.LEASE_ACQUIRED, ownership.acquire(session, Host()).status)
        runtime.stopped = false
        session.die()
        assertEquals(1, runtime.stops)
        assertFalse(ownership.available())
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, ownership.acquire(Session(), Host()).status)
    }

    @Test
    fun `host and session death stop a lease and allow a fresh generation`() {
        authorized()
        val firstSession = Session()
        val host = Host()
        val first = ownership.acquire(firstSession, host)
        host.die()
        assertEquals(1, runtime.stops)
        assertEquals(DittoContractV1.LEASE_STALE, ownership.release(firstSession, first.generation).status)
        val secondSession = Session()
        val second = ownership.acquire(secondSession, Host())
        assertTrue(second.generation > first.generation)
        secondSession.die()
        assertEquals(2, runtime.stops)
        assertTrue(ownership.available())
    }

    @Test
    fun `dead session is rejected before quiescence`() {
        authorized()
        val session = Session()
        session.die()
        var calls = 0
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, ownership.acquire(session, Host { calls++; true }).status)
        assertEquals(0, calls)
        assertTrue(ownership.available())
    }

    @Test
    fun `release reports uncertain when cleanup cannot be proven`() {
        authorized()
        val session = Session()
        val acquired = ownership.acquire(session, Host())
        runtime.stopped = false
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, ownership.release(session, acquired.generation).status)
        assertFalse(ownership.available())
    }

    @Test
    fun `death during quiescence and concurrent acquisition never grant ownership`() {
        authorized()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val session = Session()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<Int> {
                authorized()
                ownership.acquire(session, Host {
                    entered.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                    true
                }).status
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(DittoContractV1.LEASE_BUSY, ownership.acquire(Session(), Host()).status)
            session.die()
            proceed.countDown()
            assertEquals(DittoContractV1.LEASE_UNAVAILABLE, pending.get(5, TimeUnit.SECONDS))
            assertEquals(1, runtime.stops)
        } finally {
            proceed.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `trust change after quiescence cleans up and fences unproven shutdown`() {
        authorized()
        var trusted = true
        val owner = TrackerDittoOwnership({ it == uid && trusted }, runtime)
        runtime.stopped = false
        val result = owner.acquire(Session(), Host {
            trusted = false
            true
        })
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, result.status)
        assertEquals(1, runtime.stops)
        trusted = true
        assertFalse(owner.available())
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, owner.acquire(Session(), Host()).status)
    }

    @Test
    fun `lease capability changing after quiescence requires cleanup`() {
        authorized()
        val result = ownership.acquire(Session(), Host {
            runtime.canAcquire = false
            true
        })
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, result.status)
        assertEquals(1, runtime.stops)
        assertFalse(ownership.available())
    }

    @Test
    fun `concurrent acquisition stays fenced until cleanup completes`() {
        authorized()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val runtime = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped(): Boolean {
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
                return true
            }
        }
        val owner = TrackerDittoOwnership({ it == uid }, runtime)
        val session = Session()
        val acquired = owner.acquire(session, Host())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val release = executor.submit<Int> {
                authorized()
                owner.release(session, acquired.generation).status
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(DittoContractV1.LEASE_BUSY, owner.acquire(Session(), Host()).status)
            assertFalse(owner.available())
            proceed.countDown()
            assertEquals(DittoContractV1.LEASE_STOPPED, release.get(5, TimeUnit.SECONDS))
            assertTrue(owner.available())
        } finally {
            proceed.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `release fences admitted native work without waiting for it`() {
        authorized()
        val session = Session()
        val lease = ownership.acquire(session, Host())
        val snapshot = checkNotNull(ownership.captureLease(session, lease.generation))
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val native = pool.submit {
                snapshot.withNativeAdmission {
                    entered.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, ownership.release(session, lease.generation).status)
            assertEquals(0, runtime.stops)
            assertThrows(IllegalStateException::class.java) { snapshot.withNativeAdmission { } }
            assertFalse(ownership.available())
            proceed.countDown()
            native.get(5, TimeUnit.SECONDS)
            assertFalse(ownership.available())
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, ownership.acquire(Session(), Host()).status)
        } finally {
            proceed.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `revocation before native admission rejects stale work`() {
        authorized()
        val session = Session()
        val lease = ownership.acquire(session, Host())
        val snapshot = checkNotNull(ownership.captureLease(session, lease.generation))
        assertEquals(DittoContractV1.LEASE_STOPPED, ownership.release(session, lease.generation).status)
        var ran = false
        assertThrows(IllegalStateException::class.java) {
            snapshot.withNativeAdmission { ran = true }
        }
        assertFalse(ran)
    }

    @Test
    fun `death fences admission without waiting for owner lock`() {
        authorized()
        val session = Session()
        val lease = ownership.acquire(session, Host())
        val snapshot = checkNotNull(ownership.captureLease(session, lease.generation))
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holding = pool.submit {
                ownership.serializeLeaseState {
                    entered.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit { session.die() }.get(1, TimeUnit.SECONDS)
            assertThrows(IllegalStateException::class.java) { snapshot.withNativeAdmission { } }
            assertEquals(0, runtime.stops)
            proceed.countDown()
            holding.get(5, TimeUnit.SECONDS)
            assertFalse(ownership.available())
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, ownership.acquire(Session(), Host()).status)
        } finally {
            proceed.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `release during final grant check cannot grant revoked lease`() {
        authorized()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val guarded = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun canCompleteLease(): Boolean {
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
                return true
            }
            override fun stopAndProveStopped() = true
        }
        val owner = TrackerDittoOwnership({ it == uid }, guarded)
        val session = Session()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val acquiring = pool.submit<Int> {
                authorized()
                owner.acquire(session, Host()).status
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, owner.release(session, 1).status)
            proceed.countDown()
            assertEquals(DittoContractV1.LEASE_UNCERTAIN, acquiring.get(5, TimeUnit.SECONDS))
            assertFalse(owner.available())
        } finally {
            proceed.countDown()
            pool.shutdownNow()
        }
    }
}
