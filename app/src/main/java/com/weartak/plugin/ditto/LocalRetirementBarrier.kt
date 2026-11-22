// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Tracks application work, not delivery of Binder replies. */
internal class LocalRetirementBarrier {
    enum class Kind { WORKER, CALL, CALLBACK, TEARDOWN }

    data class Snapshot(
        val closed: Boolean,
        val sealed: Boolean,
        val workers: Int,
        val calls: Int,
        val callbacks: Int,
        val teardown: Int,
        val uncertain: Boolean,
    ) {
        val handlersDrained: Boolean
            get() = closed && sealed && workers == 0 && calls == 0 &&
                callbacks == 0 && teardown == 0 && !uncertain
    }

    private var closed = false
    private var sealed = false
    private var uncertain = false
    private val counts = IntArray(Kind.values().size)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    fun enter(kind: Kind): AutoCloseable? = lock.withLock {
        if (sealed || (closed && kind != Kind.TEARDOWN)) return null
        counts[kind.ordinal]++
        Token(kind)
    }

    fun closeAdmission() = lock.withLock { closed = true }
    fun markUncertain() = lock.withLock {
        uncertain = true
        changed.signalAll()
    }
    fun seal() = lock.withLock { closed = true; sealed = true }

    fun snapshot() = lock.withLock { Snapshot(closed, sealed, counts[0], counts[1], counts[2], counts[3], uncertain) }

    fun awaitOutboundDrain(timeoutMillis: Long): Boolean =
        awaitDrain(timeoutMillis, Kind.WORKER, Kind.CALL)

    fun awaitCallbackDrain(timeoutMillis: Long): Boolean = awaitDrain(timeoutMillis, Kind.CALLBACK)

    private fun awaitDrain(timeoutMillis: Long, vararg kinds: Kind): Boolean = lock.withLock {
        check(closed)
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        try {
            while (!uncertain && kinds.any { counts[it.ordinal] != 0 }) {
                if (remaining <= 0) return false
                remaining = changed.awaitNanos(remaining)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        !uncertain
    }

    private inner class Token(private val kind: Kind) : AutoCloseable {
        private var done = false
        override fun close() {
            lock.withLock {
                check(!done)
                done = true
                counts[kind.ordinal]--
                changed.signalAll()
            }
        }
    }
}
