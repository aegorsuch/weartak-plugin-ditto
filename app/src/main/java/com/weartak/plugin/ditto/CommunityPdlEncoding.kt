// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Base64
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract

internal object CommunityPdlEncoding {
    private val alphabet = Regex("[A-Za-z0-9_-]+={0,2}")

    fun decode(encoded: String): ByteArray {
        require(encoded.isNotBlank() && encoded.length <= CommunityIdentityContract.MAX_IDENTITY_LENGTH) {
            "Invalid Community PDL"
        }
        val trimmed = encoded.trim()
        val compact = trimmed.filterNot { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
        require(alphabet.matches(compact) && compact.length % 4 != 1 &&
            ('=' !in compact || compact.length % 4 == 0)) { "Invalid Community PDL" }
        return try {
            Base64.decode(trimmed, Base64.URL_SAFE or Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid Community PDL")
        }
    }
}
