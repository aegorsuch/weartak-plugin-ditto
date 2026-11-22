// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Non-secret mesh-permission state published to the authenticated host as [KEY]:
 * [GRANTED], [MISSING] (host may auto-launch [MeshPermissionActivity] once from a foreground
 * screen), or [DECLINED] (an automatic prompt was already consumed; only a user-initiated
 * request from the plugin screen may prompt again). Always recomputed from Android's actual
 * grants; the one-shot marker is cleared once every permission is granted.
 */
internal class MeshPermissionStatus(
    private val probe: MeshPermissionProbe,
    private val prefs: SharedPreferences,
) {
    fun current(): Int = synchronized(LOCK) {
        if (probe.missingPermissions().isEmpty()) {
            if (prefs.getBoolean(AUTO_PROMPT_CONSUMED, false)) {
                prefs.edit().remove(AUTO_PROMPT_CONSUMED).commit()
            }
            GRANTED
        } else if (prefs.getBoolean(AUTO_PROMPT_CONSUMED, false)) {
            DECLINED
        } else {
            MISSING
        }
    }

    /**
     * Claims the single automatic prompt. Returns missing permissions to request, or null when
     * nothing should be shown (already granted, or the automatic prompt was already consumed).
     * The marker is persisted before prompting so a killed or duplicate launch cannot re-prompt.
     */
    fun claimAutomaticPrompt(): List<String>? {
        val claimed = synchronized(LOCK) {
            val missing = probe.missingPermissions()
            when {
                missing.isEmpty() -> {
                    prefs.edit().remove(AUTO_PROMPT_CONSUMED).commit()
                    null
                }
                prefs.getBoolean(AUTO_PROMPT_CONSUMED, false) -> null
                prefs.edit().putBoolean(AUTO_PROMPT_CONSUMED, true).commit() -> missing
                else -> null
            }
        }
        changed()
        return claimed
    }

    /** User-initiated request; never suppressed by the automatic one-shot marker. */
    fun missingForUserRequest(): List<String> = probe.missingPermissions()

    /** Call after any permission result or screen resume so the host re-reads [KEY]. */
    fun changed() {
        val value = current()
        val previous = synchronized(LOCK) { lastPublished.also { lastPublished = value } }
        if (previous != value) listeners.forEach { it() }
    }

    companion object {
        const val KEY = "com.weartak.plugin.ditto.meshPermissions.v1"
        const val GRANTED = 1
        const val MISSING = 2
        const val DECLINED = 3
        const val ACTION_REQUEST = "com.weartak.plugin.ditto.action.REQUEST_MESH_PERMISSIONS_V1"

        private const val PREFS = "ditto_mesh_permission_prompt"
        private const val AUTO_PROMPT_CONSUMED = "autoPromptConsumed"
        private val LOCK = Any()
        private var lastPublished: Int? = null
        private val listeners = CopyOnWriteArraySet<() -> Unit>()
        internal var factory: ((Context) -> MeshPermissionStatus)? = null

        fun forApp(context: Context): MeshPermissionStatus = factory?.invoke(context) ?: MeshPermissionStatus(
            DittoMeshPermissionProbe(context),
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
        )

        fun addListener(listener: () -> Unit) {
            listeners += listener
        }

        fun removeListener(listener: () -> Unit) {
            listeners -= listener
        }

        internal fun resetForTest() = synchronized(LOCK) { lastPublished = null }
    }
}
