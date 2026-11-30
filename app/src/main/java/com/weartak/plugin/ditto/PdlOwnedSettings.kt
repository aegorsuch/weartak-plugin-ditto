// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.lifecycle.DittoCommunityProvisioning

internal data class PdlSettingsView(
    val source: PdlSource,
    val enabled: Boolean,
    val hasCustom: Boolean,
    val hasCommunity: Boolean = true,
) {
    fun identitySummarySource(): IdentitySummary.Source = when {
        source == PdlSource.COMMUNITY && hasCommunity -> IdentitySummary.Source.COMMUNITY
        source == PdlSource.CUSTOM && hasCustom -> IdentitySummary.Source.CUSTOM
        else -> IdentitySummary.Source.NONE
    }
}
internal typealias PdlSettingsCommit = (() -> Unit) -> Unit
internal typealias PdlSettingsAccess = ((PdlSettingsCommit) -> Unit) -> Unit

internal data class PdlSettingsUpdate(val view: PdlSettingsView, val revision: PdlIdentityRevision)

/**
 * Migration callers supply a gate that fences active runtime work. Standalone settings use
 * [local] and apply identity changes to the next plugin start.
 */
internal class PdlOwnedSettings(
    private val store: () -> PdlMigrationStore,
    private val gate: PdlSettingsAccess,
    private val community: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun snapshot(): PdlSettingsView = guarded { _, current, _ ->
        current.view()
    }

    fun selectCommunity(): PdlSettingsView = update { current ->
        val identity = current.community ?: community()
        validate(identity)
        PdlOwnedState(PdlSource.COMMUNITY, current.enabled, identity, current.custom)
    }

    fun saveCustom(input: String): PdlSettingsView = saveCustomWithRevision(input).view

    fun saveCustomWithRevision(input: String): PdlSettingsUpdate = versionedUpdate { current ->
        val identity = input.trim()
        validate(identity)
        PdlOwnedState(PdlSource.CUSTOM, current.enabled, current.community, identity)
    }

    fun selectCustom(): PdlSettingsView = update { current ->
        val identity = checkNotNull(current.custom) { "Custom identity unavailable" }
        validate(identity)
        PdlOwnedState(PdlSource.CUSTOM, current.enabled, current.community, identity)
    }

    private fun validate(identity: String) {
        DittoCommunityProvisioning.parse(identity, now())
    }

    private fun update(change: (PdlOwnedState) -> PdlOwnedState): PdlSettingsView =
        versionedUpdate(change).view

    private fun versionedUpdate(change: (PdlOwnedState) -> PdlOwnedState): PdlSettingsUpdate =
        guarded { storage, current, commit ->
            val updated = change(current)
            commit { storage.replaceOwned(updated) }
            PdlSettingsUpdate(updated.view(), storage.currentIdentityRevision())
        }

    private fun <T> guarded(operation: (PdlMigrationStore, PdlOwnedState, PdlSettingsCommit) -> T): T {
        var entered = false
        var result: T? = null
        gate { commit ->
            check(!entered) { "Invalid PDL settings gate" }
            entered = true
            val storage = store()
            synchronized(storage) {
                result = operation(storage, storage.owned(), commit)
            }
        }
        check(entered) { "PDL settings unavailable" }
        return checkNotNull(result) { "PDL settings unavailable" }
    }

    private fun PdlOwnedState.view() = PdlSettingsView(
        source = source,
        enabled = enabled,
        hasCustom = !custom.isNullOrBlank(),
        hasCommunity = !community.isNullOrBlank(),
    )

    companion object {
        fun forApp(context: android.content.Context): PdlOwnedSettings {
            val app = context.applicationContext
            val store by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
                PdlMigrationStore.forApp(app).also {
                    it.initializeStandalone(BuildConfig.DITTO_COMMUNITY_IDENTITY)
                }
            }
            return local({ store }, { BuildConfig.DITTO_COMMUNITY_IDENTITY })
        }

        fun local(
            store: () -> PdlMigrationStore,
            community: () -> String,
            now: () -> Long = System::currentTimeMillis,
        ) = PdlOwnedSettings(
            store,
            { operation -> operation { write -> write() } },
            community,
            now,
        )
    }
}
