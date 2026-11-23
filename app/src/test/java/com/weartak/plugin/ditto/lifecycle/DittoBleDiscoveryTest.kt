// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DittoBleDiscoveryTest {
    private val scope = TestScope()
    private val writes = mutableListOf<Boolean>()
    private val records = mutableListOf<BleDiscoveryRecord>()
    private var accept: (Boolean) -> Boolean = { true }
    private var jitter = 0.5

    private fun discovery() = DittoBleDiscovery(
        scope,
        { enabled -> accept(enabled).also { if (it) writes += enabled } },
        { records += it },
        { scope.testScheduler.currentTime },
        { jitter },
    )

    private fun advance(ms: Long) {
        scope.advanceTimeBy(ms)
        scope.runCurrent()
    }

    @Test
    fun boundedWindowsFollowRetryLadder() {
        val ble = discovery()
        ble.setAllowed(true)
        assertTrue(ble.isEnabled())

        advance(DittoBleDiscovery.WINDOW_MS)
        assertFalse(ble.isEnabled())
        advance(29_999)
        assertFalse(ble.isEnabled())
        advance(1)
        assertTrue("first retry after 30 s", ble.isEnabled())

        advance(DittoBleDiscovery.WINDOW_MS)
        assertFalse(ble.isEnabled())
        advance(59_999)
        assertFalse(ble.isEnabled())
        advance(1)
        assertTrue("second retry after 60 s", ble.isEnabled())
        assertEquals(listOf(true, false, true, false, true), writes)
        ble.close()
    }

    @Test
    fun jitterIsBoundedAndCapped() {
        jitter = 1.0
        val ble = discovery()
        ble.setAllowed(true)
        val delays = mutableListOf<Long>()
        repeat(5) {
            advance(DittoBleDiscovery.WINDOW_MS)
            val backoff = records.last { it.action == BleDiscoveryAction.BACKOFF }
            delays += backoff.delayMs
            advance(backoff.delayMs)
            assertTrue(ble.isEnabled())
        }
        assertEquals(listOf(33_000L, 66_000L, 99_000L, 120_000L, 120_000L), delays)
        ble.close()
    }

    @Test
    fun directBleLinkKeepsTransportEnabled() {
        val ble = discovery()
        ble.setAllowed(true)
        ble.peersChanged(setOf("a:b:Bluetooth"), 1)
        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS * 2)
        assertTrue(ble.isEnabled())
        assertEquals(listOf(true), writes)

        ble.peersChanged(emptySet(), 0)
        advance(DittoBleDiscovery.WINDOW_MS)
        assertFalse("link loss reopens a bounded window", ble.isEnabled())
        ble.close()
    }

    @Test
    fun rejectedEnableIsRetriedWithoutClaimingEnabled() {
        var rejections = 1
        accept = { enabled -> !(enabled && rejections-- > 0) }
        val ble = discovery()
        ble.setAllowed(true)
        assertFalse(ble.isEnabled())
        assertEquals(BleDiscoveryReason.ENABLE_FAILED, records.last().reason)

        advance(30_000)
        assertTrue(ble.isEnabled())
        assertEquals(listOf(true), writes)
        ble.close()
    }

    @Test
    fun radioOffCancelsDiscoveryUntilRadioReturns() {
        val ble = discovery()
        ble.setAllowed(true)
        ble.setRadioAvailable(false)
        assertFalse(ble.isEnabled())
        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS * 2)
        assertEquals(listOf(true, false), writes)

        ble.setRadioAvailable(true)
        assertTrue("budget frozen while radio unavailable", ble.isEnabled())
        ble.close()
    }

    @Test
    fun noLinkBudgetStopsRecoveryUntilDirectLinkOrRetryNow() {
        val ble = discovery()
        ble.setAllowed(true)
        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS)
        assertFalse(ble.isEnabled())
        val count = writes.size
        ble.request(BleDiscoveryReason.RADIO_ON)
        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS)
        assertEquals("timed out discovery stays off", count, writes.size)

        ble.retryNow()
        assertTrue(ble.isEnabled())
        advance(DittoBleDiscovery.WINDOW_MS)
        assertFalse(ble.isEnabled())

        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS)
        ble.peersChanged(setOf("a:b:Bluetooth"), 1)
        assertTrue("direct link resets the budget", ble.isEnabled())
        ble.close()
    }

    @Test
    fun closeCancelsWorkWithoutTransportWrite() {
        val ble = discovery()
        ble.setAllowed(true)
        ble.close()
        advance(DittoBleDiscovery.NO_LINK_BUDGET_MS * 2)
        ble.setAllowed(true)
        ble.retryNow()
        ble.peersChanged(setOf("a:b:Bluetooth"), 1)
        assertEquals(listOf(true), writes)
    }
}
