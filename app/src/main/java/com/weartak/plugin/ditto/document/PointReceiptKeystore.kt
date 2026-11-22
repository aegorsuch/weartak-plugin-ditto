// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.security.Key
import java.security.KeyStore
import javax.crypto.SecretKey

/** Loads existing keys only. Provisioning and storage-continuity proof are deliberately absent. */
internal object PointReceiptKeystore {
    private const val INDEX_ALIAS = "weartak-point-receipt-index-v1"
    private const val ENCRYPTION_ALIAS = "weartak-point-receipt-encryption-v1"

    fun load(): PointReceiptCipher.Keys {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return load { alias -> store.getKey(alias, null) }
    }

    internal fun load(getKey: (String) -> Key?): PointReceiptCipher.Keys {
        val index = getKey(INDEX_ALIAS) as? SecretKey ?: error("Point receipt index key unavailable")
        val encryption = getKey(ENCRYPTION_ALIAS) as? SecretKey ?: error("Point receipt encryption key unavailable")
        check(index.algorithm.equals("HmacSHA256", ignoreCase = true) &&
            encryption.algorithm.equals("AES", ignoreCase = true)) { "Invalid point receipt keys" }
        return PointReceiptCipher.Keys(index, encryption)
    }
}
