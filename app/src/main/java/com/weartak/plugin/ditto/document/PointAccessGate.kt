// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

internal class PointAccessGate(private val requireInbox: Boolean = false) {
    private val lock = java.lang.Object()
    private var runtimeOwner: Thread? = null
    private var runtimeDepth = 0
    private var importing = false
    private var poisoned = false
    private var retiring = false
    private var nativeClaimed = false
    private var storageNamespace: String? = null
    private var revision = 0L
    private val inboxes = mutableListOf<PointOperationInbox>()
    private val uncertainDirect = mutableSetOf<String>()
    private var directAdmission: String? = null
    private var directWriteAvailable = false
    private var ledgerInstalled = false
    private var hydrationBlocked = false
    private var hydrationThread: Thread? = null

    fun poison() {
        synchronized(lock) {
            poisoned = true
            lock.notifyAll()
        }
    }

    fun registerInbox(inbox: PointOperationInbox) {
        synchronized(lock) {
            check(runtimeOwner == null && !importing && !poisoned && !retiring) {
                "Point inbox installation unavailable"
            }
            inboxes.add(inbox)
        }
    }

    fun checkPoint(uid: String) {
        val guards = synchronized(lock) {
            check(!hydrationBlocked) { "Point hydration incomplete" }
            check(!requireInbox || ledgerInstalled) { "Point ledger unavailable" }
            check(uid !in uncertainDirect) { "Point native outcome uncertain" }
            inboxes.toList()
        }
        check(!requireInbox || guards.isNotEmpty()) { "Point inbox unavailable" }
        guards.forEach { it.checkUncertain(uid, null) }
    }

    fun checkHostAttempt(uid: String, tag: String) {
        val guards = synchronized(lock) {
            check(!hydrationBlocked) { "Point hydration incomplete" }
            check(runtimeOwner === Thread.currentThread()) { "Point attempt not admitted" }
            check(!requireInbox || ledgerInstalled) { "Point ledger unavailable" }
            check(uid !in uncertainDirect) { "Point native outcome uncertain" }
            inboxes.toList()
        }
        check(guards.any { it.isCurrentEffect(uid, tag) }) { "Point attempt not admitted" }
        guards.forEach { it.checkUncertain(uid, tag) }
    }

    fun checkHostStage(uid: String, tag: String) {
        val admitted = synchronized(lock) { inboxes.toList() }.any { it.isCurrentEffect(uid, tag) }
        if (admitted) checkHostAttempt(uid, tag) else checkPoint(uid)
    }

    fun checkNativeWrite(uid: String) {
        val direct = synchronized(lock) {
            check(!hydrationBlocked || hydrationThread === Thread.currentThread()) {
                "Point hydration incomplete"
            }
            check(!requireInbox || ledgerInstalled) { "Point ledger unavailable" }
            if (runtimeOwner === Thread.currentThread() && directAdmission == uid && directWriteAvailable) {
                directWriteAvailable = false
                true
            } else false
        }
        val guards = synchronized(lock) { inboxes.toList() }
        val tag = guards.firstNotNullOfOrNull { it.currentEffectTag(uid) }
        if (tag != null) {
            checkHostAttempt(uid, tag)
        } else if (direct) {
            check(!requireInbox || guards.isNotEmpty()) { "Point inbox unavailable" }
            guards.forEach { it.checkUncertain(uid, null) }
        } else {
            throw IllegalStateException("Point write has no recorded attempt")
        }
    }

    fun checkTransactionWrite(uid: String) {
        val guards = synchronized(lock) { inboxes.toList() }
        val tag = guards.firstNotNullOfOrNull { it.currentEffectTag(uid) }
        if (tag == null) checkPoint(uid) else checkHostAttempt(uid, tag)
    }

    fun noteUncertainDirect(uid: String) = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread()) { "Point attempt not admitted" }
        uncertainDirect.add(uid)
    }

    fun noteLedgerInstalled() = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread()) { "Point ledger installation unavailable" }
        ledgerInstalled = true
    }

    fun noteStoreChanged() = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread()) { "Point store write not admitted" }
        revision++
    }

    fun beginHydration() = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread() && !hydrationBlocked) {
            "Point hydration unavailable"
        }
        hydrationBlocked = true
        hydrationThread = Thread.currentThread()
    }

    fun completeHydration() = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread() && hydrationBlocked &&
            hydrationThread === Thread.currentThread()) { "Point hydration completion unavailable" }
        hydrationBlocked = false
        hydrationThread = null
    }

    fun fenceIncompleteHydration() = synchronized(lock) {
        hydrationBlocked = true
        hydrationThread = null
    }

    fun <T> directAttempt(uid: String, block: () -> T): T {
        synchronized(lock) {
            check(runtimeOwner === Thread.currentThread() && uid in uncertainDirect && directAdmission == null) {
                "Point attempt not admitted"
            }
            directAdmission = uid
            directWriteAvailable = true
        }
        try {
            return block()
        } finally {
            synchronized(lock) {
                directAdmission = null
                directWriteAvailable = false
            }
        }
    }

    fun acknowledgeDirect(uid: String) = synchronized(lock) {
        check(runtimeOwner === Thread.currentThread() && directAdmission == null && uid in uncertainDirect) {
            "Point acknowledgment unavailable"
        }
        uncertainDirect.remove(uid)
    }

    fun claimNative() {
        synchronized(lock) {
            check(!poisoned && !importing && (!retiring || runtimeOwner === Thread.currentThread())) {
                "Point storage unavailable"
            }
            nativeClaimed = true
        }
    }

    fun claimStorageNamespace(namespace: String) = synchronized(lock) {
        require(namespace.matches(Regex("[0-9a-f]{64}"))) { "Invalid point storage namespace" }
        check(!poisoned && !importing && !retiring) { "Point storage unavailable" }
        if (storageNamespace == null) {
            check(!nativeClaimed && inboxes.isEmpty()) { "Point storage ownership unavailable" }
            storageNamespace = namespace
        } else {
            check(storageNamespace == namespace) { "Point storage identity changed; restart required" }
        }
    }

    fun checkStorageNamespace(namespace: String?) = synchronized(lock) {
        check(!retiring && !poisoned && storageNamespace == namespace) { "Point storage ownership unavailable" }
    }

    fun <T> runtime(block: (Long) -> T): T {
        val version = synchronized(lock) {
            while (runtimeOwner != null && runtimeOwner !== Thread.currentThread() &&
                !poisoned && !importing && !retiring
            ) {
                lock.wait()
            }
            check(!poisoned && !importing && (!retiring || runtimeOwner === Thread.currentThread())) {
                "Point storage unavailable"
            }
            runtimeOwner = Thread.currentThread()
            runtimeDepth++
            revision
        }
        try {
            return block(version)
        } finally {
            synchronized(lock) {
                runtimeDepth--
                if (runtimeDepth == 0) {
                    runtimeOwner = null
                    lock.notifyAll()
                }
            }
        }
    }

    fun <T> import(block: () -> T): T {
        synchronized(lock) {
            check(!poisoned && !retiring && !importing && !nativeClaimed && runtimeOwner == null) {
                "Point storage unavailable"
            }
            importing = true
        }
        var completed = false
        try {
            val result = block()
            completed = true
            return result
        } finally {
            synchronized(lock) {
                if (completed) {
                    revision++
                    ledgerInstalled = false
                } else poisoned = true
                importing = false
                lock.notifyAll()
            }
        }
    }

    /** Retires this gate permanently; success drains only work admitted through this gate. */
    fun retire(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        synchronized(lock) {
            check(runtimeOwner !== Thread.currentThread()) { "Point retirement cannot drain itself" }
            if (poisoned) return false
            retiring = true
            lock.notifyAll()
            while (runtimeOwner != null || importing) {
                if (poisoned) return false
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) {
                    poisoned = true
                    lock.notifyAll()
                    return false
                }
                try {
                    lock.wait(maxOf(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)))
                } catch (_: InterruptedException) {
                    poisoned = true
                    lock.notifyAll()
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (poisoned || hydrationBlocked || uncertainDirect.isNotEmpty()) {
                poisoned = true
                return false
            }
            return true
        }
    }

    companion object {
        val process = PointAccessGate(requireInbox = true)
    }
}
