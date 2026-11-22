package com.weartak.plugin.ditto

internal class FakeRecoveryFence(private var clean: Boolean = true) : RecoveryFence {
    private var dirty = false
    override fun canBegin() = clean && !dirty
    override fun markDirty(): Boolean {
        if (!canBegin()) return false
        clean = false
        dirty = true
        return true
    }
    override fun isCurrentAttemptDirty() = dirty
    override fun markCleanAfterLocalShutdown(): Boolean {
        if (!dirty) return false
        clean = true
        dirty = false
        return true
    }
}
