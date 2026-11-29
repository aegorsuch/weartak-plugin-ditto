// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.weartak.plugin.ditto.syncDirectory
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Storage for a new identity; legacy data is never read, moved, or attributed here. */
internal class DittoIdentityStorage private constructor(
    internal val directory: File,
    internal val sdkDirectory: File,
    internal val name: String,
) {
    override fun toString(): String = "DittoIdentityStorage(redacted)"

    fun preferences(context: Context, purpose: String): SharedPreferences {
        require(purpose.matches(Regex("[a-z0-9-]+"))) { "Invalid identity storage purpose" }
        return context.getSharedPreferences("ditto-$name-$purpose", Context.MODE_PRIVATE)
    }

    internal class Factory(
        private val root: File,
        private val key: (existingRoot: Boolean) -> SecretKey,
        private val sync: (File) -> Unit,
    ) {
        fun forIdentity(provisioning: DittoSharedKeyProvisioning): DittoIdentityStorage =
            synchronized(processLock) {
                val exists = root.exists()
                if (exists) checkDirectory(root)
                val name = provisioning.storageNamespace(key(exists))
                ensureDirectory(root, sync)
                val identity = File(root, name)
                ensureDirectory(identity, sync)
                val sdk = File(identity, "sdk")
                ensureDirectory(sdk, sync)
                DittoIdentityStorage(identity, sdk, name)
            }
    }

    companion object {
        private const val KEY_ALIAS = "weartak-ditto-identity-storage-v1"
        private const val DIRECTORY = "ditto-identity-storage-v1"
        private val processLock = Any()

        fun forApp(context: Context): Factory {
            val app = context.applicationContext ?: context
            return Factory(File(app.noBackupFilesDir, DIRECTORY), ::keyForRoot, ::syncDirectory)
        }

        private fun keyForRoot(existingRoot: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(KEY_ALIAS, null)
            if (existing != null) return existing as? SecretKey
                ?: throw IllegalStateException("Identity storage key unavailable")
            check(!existingRoot) { "Identity storage key unavailable" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
                generateKey()
            }
        }

        private fun ensureDirectory(directory: File, sync: (File) -> Unit) {
            if (!directory.exists()) {
                check(directory.mkdir()) { "Identity storage directory unavailable" }
                sync(checkNotNull(directory.parentFile))
            }
            checkDirectory(directory)
        }

        private fun checkDirectory(directory: File) {
            check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) {
                "Identity storage directory unavailable"
            }
        }
    }
}
