// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.model.DittoCotParcel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class DittoPliProfileTest {
    @After fun resetCaller() = ShadowBinder.reset()

    @Test fun `profile acknowledgment requires exact active authorized lease`() {
        val owner = TrackerDittoOwnership({ it == 123 }, object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        })
        val profile = DittoPliProfile(owner)
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        val session = Binder()
        fun extras(version: Int, binder: Binder = session, generation: Long = 1) = Bundle().apply {
            putInt(DittoPliProfile.PROFILE, version)
            putBinder(DittoPliProfile.SESSION, binder)
            putLong(DittoPliProfile.GENERATION, generation)
        }
        ShadowBinder.setCallingUid(123)
        profile.initialize(extras(1))
        assertNull(profile.acknowledgment())
        val lease = owner.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        profile.initialize(extras(2, generation = lease.generation))
        assertNull(profile.acknowledgment())
        profile.initialize(extras(1, Binder(), lease.generation))
        assertNull(profile.acknowledgment())
        profile.initialize(extras(1, generation = lease.generation + 1))
        assertNull(profile.acknowledgment())
        profile.initialize(extras(1, generation = lease.generation))
        val acknowledgment = checkNotNull(profile.acknowledgment())
        assertEquals(1, acknowledgment.getInt(DittoPliProfile.PROFILE))
        assertSame(session, acknowledgment.getBinder(DittoPliProfile.SESSION))
        assertEquals(lease.generation, acknowledgment.getLong(DittoPliProfile.GENERATION))
        ShadowBinder.setCallingUid(999)
        assertNull(profile.acknowledgment())
        profile.initialize(extras(1, generation = lease.generation))
        ShadowBinder.setCallingUid(123)
        assertNull(profile.acknowledgment())
        profile.initialize(extras(1, generation = lease.generation))
        assertEquals(DittoContractV1.LEASE_STOPPED, owner.release(session, lease.generation).status)
        assertNull(profile.acknowledgment())
    }

    @Test fun `profile revocation is rechecked at PLI write boundary`() {
        val recovery = FakeRecoveryFence()
        lateinit var profile: DittoPliProfile
        var wrote = false
        val runtime = GuardedRuntime(GuardedRuntimeFactory {
            object : GuardedPliRuntimeHandle {
                override fun start() = true
                override fun stopWorkersAndJoin() = true
                override fun close() = true
                override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
                    profile.clear()
                    if (!leaseValid()) return false
                    wrote = true
                    return true
                }
            }
        }, RuntimeProvisioning { UnspecifiedRuntimeInputs }, recovery)
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        profile = DittoPliProfile(owner)
        val binder = DittoRuntimeBinder(owner, runtime, profile::matches)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        profile.initialize(Bundle().apply {
            putInt(DittoPliProfile.PROFILE, 1)
            putBinder(DittoPliProfile.SESSION, session)
            putLong(DittoPliProfile.GENERATION, lease.generation)
        })
        assertEquals(DittoRuntimeResultCode.OK, binder.start(session, lease.generation).code)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.publishCot(session, lease.generation, DittoCotParcel("synthetic")).code)
        assertFalse(wrote)
        assertEquals(DittoContractV1.LEASE_STOPPED, binder.release(session, lease.generation).status)
    }

    @Test fun `session death withdraws profile acknowledgment`() {
        val owner = TrackerDittoOwnership({ it == 123 }, object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        })
        val profile = DittoPliProfile(owner)
        val session = object : Binder() {
            private var alive = true
            private var death: IBinder.DeathRecipient? = null
            override fun isBinderAlive() = alive
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = true
            fun die() { alive = false; death?.binderDied() }
        }
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = owner.acquire(session, host)
        profile.initialize(Bundle().apply {
            putInt(DittoPliProfile.PROFILE, 1)
            putBinder(DittoPliProfile.SESSION, session)
            putLong(DittoPliProfile.GENERATION, lease.generation)
        })
        assertNotNull(profile.acknowledgment())
        session.die()
        assertNull(profile.acknowledgment())
        assertEquals(DittoContractV1.LEASE_STALE, owner.release(session, lease.generation).status)
    }

    @Test fun `profile withdrawal waits for in-flight lease publication`() {
        val entered = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val clearing = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        val runtime = GuardedRuntime(GuardedRuntimeFactory {
            object : GuardedPliRuntimeHandle {
                override fun start() = true
                override fun stopWorkersAndJoin() = true
                override fun close() = true
                override fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean {
                    entered.countDown()
                    check(allowWrite.await(5, TimeUnit.SECONDS))
                    return leaseValid()
                }
            }
        }, RuntimeProvisioning { UnspecifiedRuntimeInputs }, FakeRecoveryFence())
        val owner = TrackerDittoOwnership({ it == 123 }, runtime)
        val profile = DittoPliProfile(owner)
        val binder = DittoRuntimeBinder(owner, runtime, profile::matches)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        profile.initialize(Bundle().apply {
            putInt(DittoPliProfile.PROFILE, 1)
            putBinder(DittoPliProfile.SESSION, session)
            putLong(DittoPliProfile.GENERATION, lease.generation)
        })
        assertEquals(DittoRuntimeResultCode.OK, binder.start(session, lease.generation).code)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val publication = pool.submit<Int> {
                ShadowBinder.setCallingUid(123)
                binder.publishCot(session, lease.generation, DittoCotParcel("synthetic")).code
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val withdrawal = pool.submit {
                clearing.countDown()
                profile.clear()
                cleared.countDown()
            }
            assertTrue(clearing.await(5, TimeUnit.SECONDS))
            assertFalse(cleared.await(100, TimeUnit.MILLISECONDS))
            allowWrite.countDown()
            assertEquals(DittoRuntimeResultCode.OK, publication.get(5, TimeUnit.SECONDS).toInt())
            withdrawal.get(5, TimeUnit.SECONDS)
            assertEquals(DittoRuntimeResultCode.NOT_READY, binder.publishCot(session, lease.generation, DittoCotParcel("synthetic")).code)
        } finally {
            allowWrite.countDown()
            pool.shutdownNow()
            binder.release(session, lease.generation)
        }
    }

    @Test
    fun `pending profile withdrawal blocks native admission before owner lock is available`() {
        val owner = TrackerDittoOwnership({ it == 123 }, object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        })
        val profile = DittoPliProfile(owner)
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        val session = Binder()
        ShadowBinder.setCallingUid(123)
        val lease = owner.acquire(session, host)
        profile.initialize(Bundle().apply {
            putInt(DittoPliProfile.PROFILE, 1)
            putBinder(DittoPliProfile.SESSION, session)
            putLong(DittoPliProfile.GENERATION, lease.generation)
        })
        val snapshot = checkNotNull(owner.captureLease(session, lease.generation))
        val locked = CountDownLatch(1)
        val unlock = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holding = pool.submit {
                owner.serializeLeaseState {
                    locked.countDown()
                    check(unlock.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            val clear = pool.submit { profile.clear() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (snapshot.validForNative() && System.nanoTime() < deadline) Thread.yield()
            assertFalse(snapshot.validForNative())
            assertThrows(IllegalStateException::class.java) { snapshot.withNativeAdmission { fail("late admission") } }
            unlock.countDown()
            holding.get(5, TimeUnit.SECONDS)
            clear.get(5, TimeUnit.SECONDS)
            assertThrows(IllegalStateException::class.java) { snapshot.withNativeAdmission { fail("stale admission") } }
            assertEquals(DittoContractV1.LEASE_STOPPED, owner.release(session, lease.generation).status)
        } finally {
            unlock.countDown()
            pool.shutdownNow()
        }
    }
}
