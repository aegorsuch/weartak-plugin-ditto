// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import com.weartak.plugin.ditto.document.PointAccessGate
import live.ditto.Ditto
import live.ditto.DittoDependencies
import live.ditto.DittoIdentity
import live.ditto.android.AndroidDittoDependencies
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.SecretKey

internal class DittoSharedKeyProvisioning(
    private val appId: String,
    private val sharedKey: String,
    private val offlineLicenseToken: String,
    private val expiresAtMillis: Long,
    private val siteId: BigInteger?,
) {
    init {
        require(appId.isNotBlank())
        require(sharedKey.isNotBlank())
        require(offlineLicenseToken.isNotBlank())
        require(expiresAtMillis > 0)
    }

    internal fun requireValidAt(nowMillis: Long) {
        require(nowMillis > 0 && nowMillis < expiresAtMillis) { "Invalid or expired Ditto license" }
    }

    internal fun createIdentity(dependencies: DittoDependencies): DittoIdentity =
        siteId?.let { DittoIdentity.SharedKey(dependencies, appId, sharedKey, it) }
            ?: DittoIdentity.SharedKey(dependencies, appId, sharedKey)

    internal fun applyOfflineLicense(nowMillis: Long, apply: (String) -> Unit) {
        requireValidAt(nowMillis)
        apply(offlineLicenseToken)
    }

    internal fun storageNamespace(key: SecretKey): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        mac.update("WearTAK Ditto identity storage v1".toByteArray(Charsets.UTF_8))
        for (value in listOf(appId, sharedKey)) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            try {
                mac.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                mac.update(bytes)
            } finally {
                bytes.fill(0)
            }
        }
        val site = siteId?.toByteArray()
        try {
            mac.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(site?.size ?: -1).array())
            if (site != null) mac.update(site)
        } finally {
            site?.fill(0)
        }
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    override fun toString(): String = "DittoSharedKeyProvisioning([REDACTED])"
}

@Suppress("DEPRECATION")
internal class ScopedAndroidDittoDependencies(
    private val context: Context,
    private val directory: File,
) : AndroidDittoDependencies {
    override fun context(): Context = context

    override fun persistenceDirectory(): String = directory.absolutePath

    override fun ensureDirectoryExists(path: String) {
        val root = directory.canonicalFile
        val target = File(path).canonicalFile
        check(target == root || target.path.startsWith(root.path + File.separator)) {
            "Ditto persistence directory unavailable"
        }
        check(target.isDirectory || target.mkdirs()) { "Ditto persistence directory unavailable" }
    }
}

internal fun <T> configureDittoInstance(
    create: () -> T,
    configure: (T) -> Unit,
    close: (T) -> Unit,
): T {
    val instance = create()
    try {
        configure(instance)
    } catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        try {
            close(instance)
        } catch (closeError: Exception) {
            if (closeError is InterruptedException) Thread.currentThread().interrupt()
            error.addSuppressed(closeError)
        }
        throw error
    }
    return instance
}

internal class DittoSdkRuntimeFactory(
    context: Context,
    private val provisioning: DittoSharedKeyProvisioning,
    private val storageFactory: (Context, DittoSharedKeyProvisioning) -> DittoIdentityStorage =
        { app, identity -> DittoIdentityStorage.forApp(app).forIdentity(identity) },
) : DittoRuntimeInstanceFactory {
    private val applicationContext = context.applicationContext ?: context
    internal val storage: DittoIdentityStorage by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        storageFactory(applicationContext, provisioning)
    }

    @Suppress("DEPRECATION")
    internal fun dependencies(): AndroidDittoDependencies =
        ScopedAndroidDittoDependencies(applicationContext, storage.sdkDirectory)

    @Suppress("DEPRECATION")
    override fun create(): DittoSdkRuntimeHandle {
        provisioning.requireValidAt(System.currentTimeMillis())
        PointAccessGate.process.claimStorageNamespace(storage.name)
        PointAccessGate.process.claimNative()
        val dependencies = dependencies()
        val identity = provisioning.createIdentity(dependencies)
        val ditto = configureDittoInstance(
            create = { Ditto(dependencies, identity) },
            configure = { instance ->
                provisioning.applyOfflineLicense(System.currentTimeMillis(), instance::setOfflineOnlyLicenseToken)
            },
            close = { it.close() },
        )
        return DittoSdkRuntimeHandle(ditto)
    }
}
