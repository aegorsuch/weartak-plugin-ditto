// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.pdl

import android.content.Context
import com.weartak.plugin.ditto.BuildConfig
import com.weartak.plugin.ditto.PdlMigrationStore
import com.weartak.plugin.ditto.PdlOwnedSettings
import com.weartak.plugin.ditto.PdlSettingsCommit
import com.weartak.plugin.ditto.PluginBindingRegistry
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlStatusV1

internal fun interface StoppedPdlSave {
    fun save(identity: String, commit: ((() -> Unit) -> Unit)): Int

    companion object {
        fun forSession(context: Context, uid: Int): StoppedPdlSave? {
            val registry = PluginBindingRegistry.process
            val snapshot = registry.hostSnapshot(uid) ?: return null
            if (registry.withCurrentBinding { binding ->
                    binding.withStoppedPdlOwner(snapshot) { true }
                } != true
            ) return null
            val app = context.applicationContext
            return StoppedPdlSave { identity, commit ->
                registry.withCurrentBinding { binding ->
                    binding.withStoppedPdlOwner(snapshot) {
                        val guardedCommit: PdlSettingsCommit = { write ->
                            check(binding.stoppedPdlOwnerIsCurrent(snapshot)) { "PDL lifecycle owner revoked" }
                            commit(write)
                        }
                        val storage = PdlMigrationStore.forApp(app)
                        // Initialization can write; it needs the same session admission as the selection.
                        guardedCommit { storage.initializeStandalone(BuildConfig.DITTO_COMMUNITY_IDENTITY) }
                        val settings = PdlOwnedSettings(
                            { storage },
                            { operation -> operation(guardedCommit) },
                            { BuildConfig.DITTO_COMMUNITY_IDENTITY },
                        )
                        settings.saveCustomWithRevision(identity)
                        check(binding.stoppedPdlOwnerIsCurrent(snapshot)) { "PDL lifecycle owner revoked" }
                        DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
                    }
                } ?: DittoPdlStatusV1.REJECTED
            }
        }
    }
}
