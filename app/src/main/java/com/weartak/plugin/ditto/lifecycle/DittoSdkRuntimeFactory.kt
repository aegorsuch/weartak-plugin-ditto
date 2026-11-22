// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import com.weartak.plugin.ditto.document.PointAccessGate
import live.ditto.Ditto
import live.ditto.DittoDependencies
import live.ditto.DittoIdentity
import live.ditto.android.DefaultAndroidDittoDependencies
import java.math.BigInteger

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

    override fun toString(): String = "DittoSharedKeyProvisioning([REDACTED])"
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
) : DittoRuntimeInstanceFactory {
    private val applicationContext = context.applicationContext ?: context

    @Suppress("DEPRECATION")
    override fun create(): DittoSdkRuntimeHandle {
        PointAccessGate.process.claimNative()
        provisioning.requireValidAt(System.currentTimeMillis())
        val dependencies = DefaultAndroidDittoDependencies(applicationContext)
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
