// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks the live plugin binding, not native runtime shutdown. Absence is always unknown.
 */
internal class PluginBindingRegistry {
    internal class HostSnapshot(
        internal val binding: DittoPluginBinder,
        internal val generation: Any,
        internal val uid: Int,
        val runtimeRequested: Boolean,
    )

    private val current = AtomicReference<DittoPluginBinder?>(null)

    fun register(binding: DittoPluginBinder): Boolean = current.compareAndSet(null, binding)

    fun isCurrent(binding: DittoPluginBinder): Boolean = current.get() === binding

    fun unregister(binding: DittoPluginBinder) {
        check(current.compareAndSet(binding, null)) { "Plugin binding ownership lost" }
    }

    /** The callback is a short observation under the binding lock, not a drain or operation receipt. */
    fun <T> withCurrentBinding(action: (DittoPluginBinder) -> T): T? {
        val binding = current.get() ?: return null
        return binding.withRegisteredBinding(this, action)
    }

    fun hostSnapshot(uid: Int): HostSnapshot? =
        withCurrentBinding { it.hostSnapshot(uid) }

    fun isCurrent(snapshot: HostSnapshot): Boolean =
        withCurrentBinding { it.isCurrentHostSnapshot(snapshot) } == true

    companion object {
        val process = PluginBindingRegistry()
    }
}
