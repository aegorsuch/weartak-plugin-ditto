// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PointAccessGateTest {
    @Test
    fun `retirement drains admitted work and rejects queued and stale work`() {
        val gate = PointAccessGate()
        gate.claimStorageNamespace("a".repeat(64))
        val executor = Executors.newFixedThreadPool(3)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val queued = CountDownLatch(1)
        try {
            val active = executor.submit {
                gate.runtime {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    gate.runtime { gate.claimNative() }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val waiting = executor.submit<Boolean> {
                queued.countDown()
                try {
                    gate.runtime { true }
                } catch (_: IllegalStateException) {
                    false
                }
            }
            assertTrue(queued.await(5, TimeUnit.SECONDS))
            val retired = executor.submit<Boolean> { gate.retire(5_000) }
            assertFalse(waiting.get(5, TimeUnit.SECONDS))
            finish.countDown()
            active.get(5, TimeUnit.SECONDS)
            assertTrue(retired.get(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { gate.runtime { } }
            assertThrows(IllegalStateException::class.java) { gate.claimStorageNamespace("b".repeat(64)) }
            PointAccessGate().claimStorageNamespace("b".repeat(64))
        } finally {
            finish.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `timed out retirement cannot be healed by a late drain`() {
        val gate = PointAccessGate()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            val active = executor.submit {
                gate.runtime {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(gate.retire(50))
            finish.countDown()
            active.get(5, TimeUnit.SECONDS)
            assertFalse(gate.retire(50))
            assertThrows(IllegalStateException::class.java) { gate.runtime { } }
        } finally {
            finish.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `uncertain point effect prevents successful retirement`() {
        val gate = PointAccessGate()
        gate.runtime { gate.noteUncertainDirect("point") }
        assertFalse(gate.retire(50))
        assertFalse(gate.retire(50))
    }
}
