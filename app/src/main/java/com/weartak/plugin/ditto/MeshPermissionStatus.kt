// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Non-secret mesh-permission state published to the authenticated host as [KEY]:
 * [GRANTED], [MISSING] (host may auto-launch [MeshPermissionActivity] once from a foreground
 * screen), or [DECLINED] (an automatic prompt was already consumed; only a user-initiated
 * request from the plugin screen may prompt again). Always recomputed from Android's actual
 * grants; the one-shot marker is cleared once every permission is granted. Absent = unknown.
 */
internal class MeshPermissionStatus(
    private val probe: MeshPermissionProbe,
    private val prefs: SharedPreferences,
) {
    sealed interface AutomaticPrompt {
        data class Show(val permissions: List<String>) : AutomaticPrompt
        object Granted : AutomaticPrompt
        object AlreadyUsed : AutomaticPrompt
        /** Grants or prompt state could not be read/persisted; nothing was consumed. */
        object Unavailable : AutomaticPrompt
    }

    /** Current wire value, or null (unknown; host must not act) when grants cannot be read. */
    fun current(): Int? = synchronized(LOCK) { valueFor(missingOrNull()) }

    private fun valueFor(missing: List<String>?): Int? = synchronized(LOCK) {
        missing ?: return null
        val consumed = prefs.getBoolean(AUTO_PROMPT_CONSUMED, false)
        when {
            missing.isEmpty() -> {
                if (consumed && !prefs.edit().remove(AUTO_PROMPT_CONSUMED).commit()) {
                    Log.w(TAG, "Mesh permission prompt state reset failed")
                }
                GRANTED
            }
            consumed -> DECLINED
            else -> MISSING
        }
    }

    /**
     * Claims the single automatic prompt. The marker is persisted before prompting so duplicate
     * launches cannot re-prompt; callers that end up not showing Android's dialog must call
     * [releaseAutomaticPrompt].
     */
    fun claimAutomaticPrompt(): AutomaticPrompt {
        val claimed = synchronized(LOCK) {
            val missing = missingOrNull()
            when {
                missing == null -> AutomaticPrompt.Unavailable
                missing.isEmpty() -> {
                    prefs.edit().remove(AUTO_PROMPT_CONSUMED).commit()
                    AutomaticPrompt.Granted
                }
                prefs.getBoolean(AUTO_PROMPT_CONSUMED, false) -> AutomaticPrompt.AlreadyUsed
                persistConsumed() -> AutomaticPrompt.Show(missing)
                else -> AutomaticPrompt.Unavailable
            }
        }
        changed()
        return claimed
    }

    /** Re-arms a claimed automatic prompt whose dialog was never requested. */
    fun releaseAutomaticPrompt() {
        synchronized(LOCK) {
            val released = runCatching { prefs.edit().remove(AUTO_PROMPT_CONSUMED).commit() }.getOrDefault(false)
            if (!released) Log.w(TAG, "Mesh permission prompt release failed")
        }
        changed()
    }

    /** Missing permissions for a user-initiated request, or null when grants cannot be read. */
    fun missingForUserRequest(): List<String>? = missingOrNull()

    /** Call after any permission result or screen resume so the host re-reads [KEY]. */
    fun changed() {
        observe()
    }

    /**
     * Host status read: grants changed outside the plugin (e.g. Android Settings, then straight
     * back to the host) are noticed here, so listeners still fire without a plugin screen.
     */
    fun observe(): Int? {
        // Read and record under one lock so a stale concurrent read cannot overwrite a newer one.
        val (value, statusChanged, grantsChanged) = synchronized(LOCK) {
            val missing = missingOrNull()
            val value = valueFor(missing)
            val missingSet = missing?.toSet()
            val status = lastPublished != value
            // Partial grants keep the wire value (e.g. DECLINED) but can enable a transport.
            val grants = missingSet != null && missingSet != lastMissing
            lastPublished = value
            if (missingSet != null) lastMissing = missingSet
            Triple(value, status, grants)
        }
        if (statusChanged) listeners.forEach { it() }
        if (grantsChanged) grantListeners.forEach { it() }
        return value
    }

    private fun missingOrNull(): List<String>? = try {
        probe.missingPermissions()
    } catch (error: RuntimeException) {
        unavailable(error)
    }

    private fun unavailable(error: Throwable): List<String>? {
        Log.w(TAG, "Mesh permission state unavailable: ${error.javaClass.simpleName}")
        return null
    }

    private fun persistConsumed(): Boolean = try {
        prefs.edit().putBoolean(AUTO_PROMPT_CONSUMED, true).commit()
            .also { if (!it) Log.w(TAG, "Mesh permission prompt state unavailable") }
    } catch (error: RuntimeException) {
        Log.w(TAG, "Mesh permission prompt state unavailable: ${error.javaClass.simpleName}")
        false
    }

    companion object {
        const val KEY = "com.weartak.plugin.ditto.meshPermissions.v1"
        const val GRANTED = 1
        const val MISSING = 2
        const val DECLINED = 3
        const val ACTION_REQUEST = "com.weartak.plugin.ditto.action.REQUEST_MESH_PERMISSIONS_V1"

        private const val TAG = "DittoMeshPermissions"
        private const val PREFS = "ditto_mesh_permission_prompt"
        private const val AUTO_PROMPT_CONSUMED = "autoPromptConsumed"
        private val LOCK = Any()
        private var lastPublished: Int? = null
        private var lastMissing: Set<String>? = null
        private val listeners = CopyOnWriteArraySet<() -> Unit>()
        private val grantListeners = CopyOnWriteArraySet<() -> Unit>()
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

        /** Fires when the set of missing Android grants changes, even if [KEY]'s value does not. */
        fun addGrantListener(listener: () -> Unit) {
            grantListeners += listener
        }

        fun removeGrantListener(listener: () -> Unit) {
            grantListeners -= listener
        }

        internal fun resetForTest() = synchronized(LOCK) {
            lastPublished = null
            lastMissing = null
        }
    }
}
