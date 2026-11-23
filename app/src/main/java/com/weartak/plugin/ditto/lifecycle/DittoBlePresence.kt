// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoBleDiscovery.kt at b7fc59ebe740dc78d63ddff54be7f69e94d13e48.
package com.weartak.plugin.ditto.lifecycle

import live.ditto.Ditto
import live.ditto.DittoConnectionType
import live.ditto.DittoPresenceGraph

internal data class BlePeerSnapshot(val topology: Set<String>, val localBleConnections: Int)

/** Read-only presence view; callbacks may arrive on an SDK thread that must not write transport config. */
internal interface DittoBlePresence {
    fun read(): BlePeerSnapshot
    fun observe(changed: (BlePeerSnapshot) -> Unit): AutoCloseable
}

internal fun sdkBlePresence(ditto: Ditto): DittoBlePresence = object : DittoBlePresence {
    override fun read() = blePeerSnapshot(ditto.presence.graph)
    override fun observe(changed: (BlePeerSnapshot) -> Unit): AutoCloseable {
        val observer = ditto.presence.observe { graph: DittoPresenceGraph ->
            changed(blePeerSnapshot(graph))
            Unit
        }
        return AutoCloseable { observer.close() }
    }
}

internal fun blePeerSnapshot(graph: DittoPresenceGraph): BlePeerSnapshot {
    val local = graph.localPeer.peerKeyString
    val connections = (graph.localPeer.connections + graph.remotePeers.flatMap { it.connections })
        .distinctBy { it.id }
    return BlePeerSnapshot(
        // SDK connection IDs and client/server roles churn for the same peer.
        connections.map {
            "${minOf(it.peerKeyString1, it.peerKeyString2)}:" +
                "${maxOf(it.peerKeyString1, it.peerKeyString2)}:${it.connectionType}"
        }.toSet(),
        connections.count {
            it.connectionType == DittoConnectionType.Bluetooth &&
                (it.peerKeyString1 == local || it.peerKeyString2 == local)
        },
    )
}
