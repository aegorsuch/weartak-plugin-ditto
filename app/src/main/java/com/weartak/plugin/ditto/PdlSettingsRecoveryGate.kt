// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.atomic.AtomicBoolean

/** Legacy migration binding guard; ordinary plugin-owned startup and settings do not use it. */
internal class PdlSettingsRecoveryGate(
    private val recovery: RecoveryFence,
    private val withCompletedBinding: ((() -> Unit) -> Unit),
) {
    fun access(operation: (PdlSettingsCommit) -> Unit) {
        var entered = false
        val active = AtomicBoolean(true)
        val caller = Thread.currentThread()
        try {
            withCompletedBinding {
                check(active.get() && Thread.currentThread() === caller && !entered) { "Invalid settings binding" }
                entered = true
                synchronized(recovery) {
                    check(recovery.canBegin()) { "Ditto shutdown not confirmed" }
                    var committed = false
                    var acceptingCommit = true
                    try {
                        operation { write ->
                            check(active.get() && acceptingCommit && Thread.currentThread() === caller && !committed) {
                                "Settings already committed"
                            }
                            committed = true
                            check(recovery.markDirty()) { "Settings recovery fence unavailable" }
                            write()
                            check(recovery.markCleanAfterLocalShutdown()) { "Settings recovery remains uncertain" }
                        }
                    } finally {
                        acceptingCommit = false
                    }
                }
            }
        } finally {
            active.set(false)
        }
        check(entered) { "Settings binding unavailable" }
    }
}
