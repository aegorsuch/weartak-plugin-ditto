// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalRetirementBarrierTest {
    @Test
    fun `outbound and callback drains wait for their own admitted work`() {
        val barrier = LocalRetirementBarrier()
        val worker = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.WORKER))
        val call = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.CALL))
        val callback = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.CALLBACK))
        barrier.closeAdmission()
        assertFalse(barrier.awaitOutboundDrain(10))
        worker.close()
        assertFalse(barrier.awaitOutboundDrain(10))
        call.close()
        assertTrue(barrier.awaitOutboundDrain(10))
        assertFalse(barrier.awaitCallbackDrain(10))
        callback.close()
        assertTrue(barrier.awaitCallbackDrain(10))
    }

    @Test
    fun `closed admission waits for worker callback and teardown handlers`() {
        val barrier = LocalRetirementBarrier()
        val worker = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.WORKER))
        val callback = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.CALLBACK))
        barrier.closeAdmission()
        assertNull(barrier.enter(LocalRetirementBarrier.Kind.CALL))
        assertNull(barrier.enter(LocalRetirementBarrier.Kind.CALLBACK))
        val teardown = checkNotNull(barrier.enter(LocalRetirementBarrier.Kind.TEARDOWN))
        barrier.seal()
        assertNull(barrier.enter(LocalRetirementBarrier.Kind.TEARDOWN))
        assertFalse(barrier.snapshot().handlersDrained)
        worker.close()
        callback.close()
        assertFalse(barrier.snapshot().handlersDrained)
        teardown.close()
        assertTrue(barrier.snapshot().handlersDrained)
    }

    @Test
    fun `timed out call stays uncertain even after late reply`() {
        val barrier = LocalRetirementBarrier()
        val calls = BoundedSdkCalls(50, barrier)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        try {
            val result = caller.submit {
                assertThrows(IllegalStateException::class.java) {
                    calls.invoke {
                        entered.countDown()
                        try { check(release.await(5, TimeUnit.SECONDS)) } finally { finished.countDown() }
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            result.get(5, TimeUnit.SECONDS)
            barrier.closeAdmission()
            barrier.seal()
            assertEquals(1, barrier.snapshot().calls)
            assertFalse(barrier.snapshot().handlersDrained)
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            calls.shutdown()
            assertFalse(calls.awaitClosed())
            assertEquals(0, barrier.snapshot().calls)
            assertTrue(barrier.snapshot().uncertain)
            assertFalse(barrier.snapshot().handlersDrained)
        } finally {
            release.countDown()
            calls.shutdown()
            caller.shutdownNow()
        }
    }
}
