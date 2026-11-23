// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DittoBleSessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val writes = CopyOnWriteArrayList<Boolean>()

    private class FakePresence(var snapshot: BlePeerSnapshot = BlePeerSnapshot(emptySet(), 0)) : DittoBlePresence {
        var listener: ((BlePeerSnapshot) -> Unit)? = null
        var closed = false
        override fun read() = snapshot
        override fun observe(changed: (BlePeerSnapshot) -> Unit): AutoCloseable {
            listener = changed
            return AutoCloseable { closed = true }
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not reached" }
            Thread.sleep(10)
        }
    }

    private fun adapter(state: Int) {
        context.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun adapterStateAndPresenceDriveBleWithoutWritesOnClose() {
        var radio = false
        val presence = FakePresence()
        val session = DittoBleSession(context, presence, { writes += it }, { radio })
        session.start()
        Thread.sleep(100)
        assertTrue("radio unavailable keeps BLE disabled", writes.isEmpty())

        radio = true
        adapter(BluetoothAdapter.STATE_ON)
        await { writes == listOf(true) }

        presence.listener!!(BlePeerSnapshot(setOf("a:b:Bluetooth"), 1))
        adapter(BluetoothAdapter.STATE_OFF)
        await { writes == listOf(true, false) }

        session.close()
        assertTrue(session.awaitClosed())
        assertTrue(presence.closed)
        adapter(BluetoothAdapter.STATE_ON)
        Thread.sleep(100)
        assertEquals(listOf(true, false), writes)
    }

    @Test
    fun rejectedTransportWriteIsContainedAndCloseIsProven() {
        val presence = FakePresence()
        val session = DittoBleSession(context, presence, { error("synthetic rejection") }, { true })
        session.start()
        Thread.sleep(100)
        session.close()
        assertTrue(session.awaitClosed())
    }

    @Test
    fun failedPresenceCleanupIsNotProvenClosed() {
        val presence = object : DittoBlePresence {
            override fun read() = BlePeerSnapshot(emptySet(), 0)
            override fun observe(changed: (BlePeerSnapshot) -> Unit) = AutoCloseable { error("synthetic close") }
        }
        val session = DittoBleSession(context, presence, { writes += it }, { false })
        session.start()
        val failure = runCatching { session.close() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(session.awaitClosed())
    }
}
