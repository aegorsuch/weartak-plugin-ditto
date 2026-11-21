// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.policy.DittoSdkTransportConfig
import live.ditto.transports.DittoTransportConfig

/**
 * Inactive composition only. Callers must enforce the existing authenticated ownership,
 * lifecycle, provisioning and private-profile gates before creating or using an engine.
 */
internal class DittoPluginEngine(
    val runtime: DittoRuntimeHandle,
    private val readTransport: () -> DittoTransportConfig,
    private val writeTransport: (DittoTransportConfig) -> Unit,
    private val writeDeviceName: (String) -> Unit,
    private val trackWriter: DittoTrackWriter,
    private val metadata: () -> DittoPliTransport.Metadata,
) {
    private var websocketUrls: Set<String>? = null
    private var hostUid: String? = null

    @Synchronized
    fun initializeTransport(uid: String) {
        check(websocketUrls == null) { "Transport already initialized" }
        require(uid.isNotBlank()) { "Invalid host UID" }
        val config = readTransport().clone()
        val urls = DittoSdkTransportConfig.initialize(config)
        writeDeviceName("T" + uid.takeLast(7))
        writeTransport(config)
        hostUid = uid
        websocketUrls = urls
    }

    @Synchronized
    fun updateNetwork(wifiAwareSupported: Boolean, wifiAvailable: Boolean, validatedInternetAvailable: Boolean) {
        val urls = checkNotNull(websocketUrls) { "Transport not initialized" }
        val config = readTransport().clone()
        val before = Triple(
            config.peerToPeer.wifiAware.enabled,
            config.peerToPeer.lan.enabled,
            config.connect.websocketUrls.toSet(),
        )
        DittoSdkTransportConfig.apply(config, wifiAwareSupported, wifiAvailable, validatedInternetAvailable, urls)
        val after = Triple(
            config.peerToPeer.wifiAware.enabled,
            config.peerToPeer.lan.enabled,
            config.connect.websocketUrls.toSet(),
        )
        if (before != after) writeTransport(config)
    }

    @Synchronized
    fun publish(xml: String, leaseValid: () -> Boolean = { true }) {
        check(websocketUrls != null) { "Transport not initialized" }
        trackWriter.publish(xml, metadata(), checkNotNull(hostUid), leaseValid)
    }

    companion object {
        fun fromPdl(
            encoded: String,
            nowMillis: Long,
            create: (DittoSharedKeyProvisioning) -> DittoPluginEngine,
        ): DittoPluginEngine = create(DittoCommunityProvisioning.parse(encoded, nowMillis))

        fun forSdk(context: Context, encoded: String, groups: PrivateGroups): DittoPluginEngine =
            fromPdl(encoded, System.currentTimeMillis()) { provisioning ->
                forSdk(context, provisioning, groups)
            }

        fun forSdk(context: Context, provisioning: DittoSharedKeyProvisioning, groups: PrivateGroups): DittoPluginEngine {
            val handle = DittoSdkRuntimeFactory(context, provisioning).create()
            val ditto = handle.ditto
            return DittoPluginEngine(
                handle,
                readTransport = { ditto.transportConfig },
                writeTransport = { ditto.transportConfig = it },
                writeDeviceName = { ditto.deviceName = it },
                trackWriter = DittoTrackWriter.forSdk(groups, ditto),
                metadata = {
                    DittoPliTransport.Metadata(
                        ditto.presence.graph.localPeer.peerKeyString,
                        ditto.sdkVersion,
                        ditto.deviceName,
                    )
                },
            )
        }
    }
}
