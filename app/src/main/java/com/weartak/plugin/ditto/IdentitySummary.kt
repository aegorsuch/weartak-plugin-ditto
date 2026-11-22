// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle

/**
 * One instance belongs to one service binder. Callers must prove authentication, completed
 * cutover and safe access before publishing; the transport session ID is not authorization.
 */
internal class IdentitySummary(initialRevision: Long = 1L) {
    internal enum class Source(val wireValue: Int) { COMMUNITY(1), CUSTOM(2), NONE(3) }
    internal class Session internal constructor(internal val id: String)

    private data class Available(
        val session: Session,
        val source: Source,
        val identitySettingsReady: Boolean,
        val diagnosticsReady: Boolean,
    )

    private var revision = initialRevision
    private var session: Session? = null
    private var available: Available? = null
    private var withdrawn = false
    private var closed = false

    init {
        require(initialRevision >= 0)
    }

    @Synchronized
    fun beginSession(id: String): Session {
        check(!closed && !withdrawn) { "Identity summary unavailable" }
        require(validSessionId(id)) { "Invalid transport session ID" }
        check(session == null) { "Previous transport session not revoked" }
        val next = Session(id)
        session = next
        available = null
        advance()
        check(!withdrawn) { "Identity summary revision exhausted" }
        return next
    }

    @Synchronized
    fun revoke(selected: Session): Boolean {
        if (closed || withdrawn || session !== selected) return false
        session = null
        available = null
        advance()
        return true
    }

    @Synchronized
    fun publish(
        selected: Session,
        source: Source,
        identitySettingsReady: Boolean,
        diagnosticsReady: Boolean,
    ): Boolean {
        if (closed || withdrawn || session !== selected) return false
        val next = Available(selected, source, identitySettingsReady, diagnosticsReady)
        if (available != next) {
            available = next
            advance()
        }
        return !withdrawn
    }

    @Synchronized
    fun unavailable(selected: Session): Boolean {
        if (closed || withdrawn || session !== selected) return false
        if (available != null) {
            available = null
            advance()
        }
        return !withdrawn
    }

    @Synchronized
    fun snapshot(): Bundle? {
        if (closed || withdrawn) return null
        val value = available
        return Bundle().apply {
            putInt("version", 1)
            putLong("revision", revision)
            putInt("availability", if (value == null) 0 else 1)
            if (value != null) {
                putString("sessionId", value.session.id)
                putInt("source", value.source.wireValue)
                putBoolean("identitySettingsReady", value.identitySettingsReady)
                putBoolean("diagnosticsReady", value.diagnosticsReady)
            }
        }
    }

    @Synchronized
    fun close() {
        closed = true
        session = null
        available = null
    }

    private fun advance() {
        if (revision == Long.MAX_VALUE) {
            withdrawn = true
            session = null
            available = null
        } else {
            revision++
        }
    }

    private fun validSessionId(id: String): Boolean {
        if (id.isBlank() || id.length > 128 || id.any(Char::isISOControl)) return false
        var index = 0
        while (index < id.length) {
            val char = id[index]
            if (Character.isHighSurrogate(char)) {
                if (index + 1 >= id.length || !Character.isLowSurrogate(id[index + 1])) return false
                index++
            } else if (Character.isLowSurrogate(char)) {
                return false
            }
            index++
        }
        return id.toByteArray(Charsets.UTF_8).size <= 128
    }
}
