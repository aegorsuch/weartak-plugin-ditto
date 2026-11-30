// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import com.weartak.plugin.ditto.document.DittoContentWriter
import com.weartak.plugin.ditto.document.DittoChatDocument
import com.weartak.plugin.ditto.document.DittoCotDocument
import com.weartak.plugin.ditto.document.DittoCotXml
import com.weartak.plugin.ditto.document.DittoPointIngress
import com.weartak.plugin.ditto.document.DittoPointLedger
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.DittoMapDocument
import com.weartak.plugin.ditto.document.DittoPliTransport
import com.weartak.plugin.ditto.document.DittoTrackWriter
import com.weartak.plugin.ditto.document.PointCotMaterializer
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.PluginOnlyPliTransport
import com.weartak.plugin.ditto.group.COMMUNITY
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.policy.DittoSdkTransportConfig
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.point.v1.PointResultV1
import live.ditto.transports.DittoTransportConfig
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.w3c.dom.Element

/**
 * Plugin-owned runtime composition. Callers must enforce authenticated plugin lifecycle,
 * host compatibility, provisioning and runtime cleanup before creating or using an engine.
 */
internal class DittoPluginEngine(
    val runtime: DittoRuntimeHandle,
    private val readTransport: () -> DittoTransportConfig,
    private val writeTransport: (DittoTransportConfig) -> Unit,
    private val writeDeviceName: (String) -> Unit,
    private val trackWriter: DittoTrackWriter,
    private val metadata: () -> DittoPliTransport.Metadata,
) {
    private var pointLedger: DittoPointLedger? = null
    private var pointWriter: DittoPointWriter? = null
    private var pointDirectory: File? = null
    private var websocketUrls: Set<String>? = null
    private var hostUid: String? = null
    private var contentWriter: DittoContentWriter? = null
    private var groups: PrivateGroups? = null
    private var hostSubscriptions: DittoLiveSubscriptions? = null
    private val sentPointRevisions = mutableMapOf<String, String>()
    internal var replayJournal: DittoReplayJournal? = null
    internal var now: () -> Long = System::currentTimeMillis
    internal var blePresence: DittoBlePresence? = null
    internal var chatRetention: DittoLiveSubscriptions.Retention? = null

    internal fun configurePointEgress(
        ledger: DittoPointLedger,
        writer: DittoPointWriter,
        directory: File,
    ) {
        pointLedger = ledger
        pointWriter = writer
        pointDirectory = directory
    }

    @Synchronized
    fun transportInitialized(): Boolean = websocketUrls != null && hostUid != null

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

    /** BLE starts disabled at [initializeTransport]; only bounded discovery toggles it. */
    @Synchronized
    fun setBluetoothLe(enabled: Boolean) {
        checkNotNull(websocketUrls) { "Transport not initialized" }
        val config = readTransport().clone()
        if (config.peerToPeer.bluetoothLe.enabled == enabled) return
        config.peerToPeer.bluetoothLe.enabled = enabled
        writeTransport(config)
    }

    @Synchronized
    fun publish(xml: String, leaseValid: () -> Boolean = { true }) {
        check(websocketUrls != null) { "Transport not initialized" }
        trackWriter.publish(xml, metadata(), checkNotNull(hostUid), leaseValid)
    }

    @Synchronized
    fun publishHostCot(
        xml: String,
        senderUid: String?,
        senderCallsign: String?,
        valid: () -> Boolean,
    ) {
        check(websocketUrls != null && valid()) { "Ditto session unavailable" }
        val event = rejectBeforeEffect("parse") { DittoCotXml.parseEvent(xml) }
        val type = event.getAttribute("type")
        val uid = senderUid?.takeIf(String::isNotBlank)
            ?: throw HostCotRejectedException("sender", null)
        when {
            type == "b-t-f" -> checkNotNull(contentWriter).publishChat(xml, metadata().peerKey, uid, valid)
            type.startsWith("b-a-") -> {
                val input = rejectBeforeEffect("alert") {
                    alertInput(event, xml, uid, senderCallsign).also { DittoMapDocument.encode(it) }
                }
                checkNotNull(contentWriter).publishAlert(input, uid, valid)
            }
            type == "t-x-d-d" -> {
                val link = single(event, "link")
                val target = link.getAttribute("uid")
                require(target.isNotBlank() && link.getAttribute("relation") == "none" &&
                    link.getAttribute("type") == "none" &&
                    event.getElementsByTagName("__forcedelete").length == 1) {
                    "Invalid marker clear"
                }
                val ledger = checkNotNull(pointLedger) { "Point ledger unavailable" }
                ledger.delete(target, uid, System.currentTimeMillis())
                ledger.retry(checkNotNull(pointWriter)::write) { throw it }
            }
            DittoCotDocument.isMarkerType(type) -> {
                val ledger = checkNotNull(pointLedger) { "Point ledger unavailable" }
                val peer = metadata().peerKey
                val pointUid = event.getAttribute("uid")
                require(pointUid.isNotBlank() && single(event, "link").getAttribute("uid") == uid) {
                    "Invalid marker owner"
                }
                val payload = xml.toByteArray(Charsets.UTF_8)
                val eventTime = java.time.Instant.parse(event.getAttribute("time")).toEpochMilli()
                val operation = PointOperationV1(
                    PointContractV1.HOST_TO_PLUGIN, PointContractV1.UPSERT, UUID.randomUUID().toString(),
                    null, uid, pointUid, null, eventTime, 0,
                    senderCallsign ?: throw IllegalArgumentException("CoT sender callsign unavailable"),
                    PointContractV1.PAYLOAD_COT_UTF8, payload.size,
                )
                val document = PointCotMaterializer.materialize(operation, payload, uid, peer)
                if (!ledger.owns(pointUid)) ledger.created(pointUid, uid)
                ledger.publish(document, checkNotNull(pointWriter)::write)
            }
            else -> trackWriter.publish(xml, metadata(), uid, valid)
        }
    }

    internal fun pointChanges(): kotlinx.coroutines.flow.Flow<Long>? = pointLedger?.changes

    @Synchronized
    fun hasRetryablePoints(): Boolean = websocketUrls != null && pointLedger?.hasRetryablePending() == true

    /** Per-record failures are contained; uncertain native outcomes are refused by the ledger. */
    @Synchronized
    fun retryPendingPoints() {
        check(websocketUrls != null) { "Transport not initialized" }
        val ledger = pointLedger ?: return
        ledger.retry(checkNotNull(pointWriter)::write) {
            android.util.Log.w("DittoPluginEngine", "Point retry deferred: ${it.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun publishChat(xml: String, sessionValid: () -> Boolean) {
        check(websocketUrls != null && sessionValid()) { "Chat session unavailable" }
        checkNotNull(contentWriter) { "Chat writer unavailable" }
            .publishChat(xml, metadata().peerKey, checkNotNull(hostUid), sessionValid)
    }

    @Synchronized
    fun publishAlert(input: DittoMapDocument.Input, sessionValid: () -> Boolean) {
        check(websocketUrls != null && sessionValid()) { "Alert session unavailable" }
        check(input.peerKey == metadata().peerKey) { "Invalid alert session" }
        checkNotNull(contentWriter) { "Alert writer unavailable" }
            .publishAlert(input, checkNotNull(hostUid), sessionValid)
    }

    /** Caller must revoke and drain subscriptions on group changes and before closing runtime. */
    fun subscriptions(
        receive: (String, List<Map<String, Any?>>, () -> Boolean) -> Unit,
        valid: () -> Boolean,
        failed: () -> Unit,
    ): DittoLiveSubscriptions {
        val sdk = (runtime as? DittoSdkRuntimeHandle)?.ditto
            ?: throw IllegalStateException("Ditto SDK runtime unavailable")
        val guard = communitySubscriptionGuard(checkNotNull(groups), valid)
        return DittoLiveSubscriptions.forSdk(sdk, receive, guard, failed, chatRetention)
    }

    @Synchronized
    fun startHostEgress(
        pointHost: IPointHostV1,
        transport: PluginOnlyPliTransport,
        sessionId: String,
        ownerUid: String,
        valid: () -> Boolean,
        failed: () -> Unit,
    ) {
        check(hostSubscriptions == null && valid()) { "Ditto host egress unavailable" }
        val journal = checkNotNull(replayJournal) { "Ditto replay journal unavailable" }
        val localPeer = metadata().peerKey
        val active = subscriptions({ collection, documents, sessionValid ->
            forEachIsolatedRecord<EgressRecord>(collection, documents, sessionValid, decode = { document ->
                if (collection == "mapitem" && pointMetadata(document)) {
                    preparePoint(ownerUid, localPeer, document, now())
                } else {
                    prepareCot(collection, document, ownerUid, localPeer, journal, now())
                }
            }) { record ->
                when (record) {
                    is EgressRecord.Point -> sendPoint(pointHost, sessionId, record, sessionValid)
                    is EgressRecord.Cot -> deliverCot(transport, journal, record, sessionValid)
                }
            }
        }, valid, failed)
        active.start()
        hostSubscriptions = active
    }

    @Synchronized
    fun closeHostEgress(timeoutMillis: Long = 5_000): Boolean {
        require(timeoutMillis > 0)
        val active = synchronized(this) {
            hostSubscriptions.also { hostSubscriptions = null }
        }
        if (active == null) return true
        active.close()
        return active.awaitClosed(timeoutMillis)
    }

    internal sealed class EgressRecord {
        class Cot(val document: DittoCotDocument, val callsign: String, val expired: Boolean = false) : EgressRecord()
        class Point(val key: String, val revision: String, val operation: PointOperationV1, val payload: ByteArray?) : EgressRecord()
    }

    /** Peer-input decoding/validation only; [IllegalArgumentException] here means an invalid record. */
    private fun preparePoint(ownerUid: String, localPeer: String, raw: Map<String, Any?>, nowMillis: Long): EgressRecord.Point? {
        val point = DittoPointIngress.decodePoint(raw)
        val (key, revision) = pointRevision(point.document, point.deletedAt, ownerUid, localPeer, nowMillis,
            sentPointRevisions) ?: return null
        val payload = if (point.deleted) null else point.document.xml.toByteArray(Charsets.UTF_8)
        val operation = PointOperationV1(
            PointContractV1.PLUGIN_TO_HOST,
            if (point.deleted) PointContractV1.DELETE else PointContractV1.UPSERT,
            UUID.randomUUID().toString(),
            point.document.peer,
            point.document.author,
            point.document.uid,
            point.document.fingerprint,
            point.document.time,
            point.deletedAt ?: 0L,
            raw["c"] as? String ?: raw["e"] as? String,
            if (point.deleted) PointContractV1.PAYLOAD_NONE else PointContractV1.PAYLOAD_COT_UTF8,
            payload?.size ?: 0,
        )
        require(PointContractV1.isValidOperation(operation, payload != null)) { "Invalid outbound point" }
        return EgressRecord.Point(key, revision, operation, payload)
    }

    private fun sendPoint(
        host: IPointHostV1,
        sessionId: String,
        record: EgressRecord.Point,
        valid: () -> Boolean,
    ) {
        val operation = record.operation
        check(valid()) { "Ditto host egress unavailable" }
        val result = if (record.payload != null) {
            withReadOnlyPayload(checkNotNull(pointDirectory), record.payload) { fd ->
                host.apply(sessionId, operation, fd)
            }
        } else {
            host.apply(sessionId, operation, null)
        }
        check(PointContractV1.isValidResult(operation, result) &&
            result.code in setOf(PointContractV1.LOCAL_PROCESSED, PointContractV1.LOCAL_POINT_PROTECTED)) {
            "Point host application unavailable"
        }
        sentPointRevisions[record.key] = record.revision
    }

    private fun pointMetadata(document: Map<String, Any?>): Boolean =
        document[DittoPointLedger.METADATA] is Map<*, *>

    private fun withReadOnlyPayload(directory: File, bytes: ByteArray, action: (ParcelFileDescriptor) -> PointResultV1): PointResultV1 {
        val file = File.createTempFile("ditto-point-", ".cot", directory)
        try {
            FileOutputStream(file).use { it.write(bytes); it.fd.sync() }
            check(file.setReadable(false, false) && file.setReadable(true, true)) { "Point payload permissions unavailable" }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use(action)
        } finally {
            check(file.delete() || !file.exists()) { "Point payload cleanup failed" }
        }
    }

    /**
     * Author identity comes from the host-authenticated sender, not the event. Core emergency events encode
     * `contact callsign` as "callsign&#10;description", so only its first line is usable as an event label.
     */
    internal fun alertInput(event: Element, xml: String, senderUid: String, senderCallsign: String?): DittoMapDocument.Input {
        val point = single(event, "point")
        val contact = event.getElementsByTagName("contact").item(0) as? Element
        fun number(name: String) = point.getAttribute(name).toDoubleOrNull()
            ?: throw IllegalArgumentException("Invalid alert location")
        val detail = DittoCotXml.eventDetail(xml)
        return DittoMapDocument.Input(
            collection = DittoMapDocument.Collection.ALERT,
            uid = event.getAttribute("uid"),
            authorUid = senderUid,
            authorCallsign = senderCallsign?.takeIf(String::isNotBlank) ?: senderUid,
            eventCallsign = contact?.getAttribute("callsign")
                ?.substringBefore('\n')?.substringBefore('\r')?.trim()?.takeIf(String::isNotEmpty),
            peerKey = metadata().peerKey,
            timeMillis = java.time.Instant.parse(event.getAttribute("time")).toEpochMilli(),
            staleMillis = java.time.Instant.parse(event.getAttribute("stale")).toEpochMilli(),
            latitude = number("lat"),
            longitude = number("lon"),
            hae = number("hae"),
            ce = number("ce"),
            le = number("le"),
            how = event.getAttribute("how"),
            access = event.getAttribute("access"),
            detailXml = detail,
            type = event.getAttribute("type"),
        )
    }

    private inline fun <T> rejectBeforeEffect(stage: String, block: () -> T): T =
        try {
            block()
        } catch (error: IllegalArgumentException) {
            throw HostCotRejectedException(stage, error)
        }

    private fun single(parent: Element, name: String): Element {
        val nodes = parent.getElementsByTagName(name)
        require(nodes.length == 1) { "Invalid CoT structure" }
        return nodes.item(0) as Element
    }

    companion object {
        private const val TAG = "DittoHostEgress"

        /** Legacy Core parity: hidden/removed records are not delivered (points handle deletion separately). */
        internal fun hiddenRecord(document: Map<String, Any?>): Boolean =
            document["_r"] == true || document["visible"] == false || document["f"] == false

        internal const val MAX_FUTURE_MILLIS = 300_000L

        /**
         * Returns the peer-scoped memo key and revision to send, or null to skip. Host REJECTED is fatal (it also
         * signals authorization/session failure), so self-origin and future-dated points the host refuses are
         * skipped here. Host point sources are keyed by peer digest, so the memo is keyed by peer and UID.
         */
        internal fun pointRevision(
            document: DittoCotDocument,
            deletedAt: Long?,
            ownerUid: String,
            localPeer: String,
            nowMillis: Long,
            sent: Map<String, String>,
        ): Pair<String, String>? {
            if (document.author == ownerUid || document.uid == ownerUid || document.peer == localPeer) return null
            if (document.time > nowMillis + MAX_FUTURE_MILLIS) {
                Log.w(TAG, "Skipped future-dated Ditto point")
                return null
            }
            val key = "${document.peer}\u0000${document.uid}"
            val revision = "${document.fingerprint}:$deletedAt"
            return if (sent[key] == revision) null else key to revision
        }

        /**
         * Legacy Core DittoCotReceiver parity for non-point CoT: skip hidden, self-originated, expired chat and
         * already-accepted revisions; reject future-dated documents. [IllegalArgumentException] means invalid input.
         */
        internal fun prepareCot(
            collection: String,
            document: Map<String, Any?>,
            ownerUid: String,
            localPeer: String,
            journal: DittoReplayJournal,
            nowMillis: Long,
        ): EgressRecord.Cot? {
            if (hiddenRecord(document)) return null
            val decoded = if (collection == "chat") DittoChatDocument.decode(document)
                else DittoCotDocument.decode(document)
            if (decoded.peer == localPeer || decoded.author == ownerUid || decoded.uid == ownerUid) return null
            require(decoded.time <= nowMillis + MAX_FUTURE_MILLIS) { "Future-dated Ditto event" }
            val expired = decoded.stale <= nowMillis
            if (expired && decoded.type == "b-t-f") return null
            if (!journal.shouldOffer(decoded, expired, nowMillis)) return null
            return EgressRecord.Cot(decoded, document["e"] as? String ?: decoded.author, expired)
        }

        /** Host IPC and watermark persistence failures propagate and fence the session; only ACCEPTED advances the watermark. */
        internal fun deliverCot(
            transport: PluginOnlyPliTransport,
            journal: DittoReplayJournal,
            record: EgressRecord.Cot,
            sessionValid: () -> Boolean,
        ) {
            val accepted = transport.sendCot(
                record.document.xml, record.document.author, record.callsign,
                record.document.uid, record.document.time, sessionValid,
            )
            // A watermark persistence failure throws and fences the session (fail closed).
            if (accepted) journal.record(record.document, record.expired)
        }

        /**
         * Rejects an invalid peer record without stopping the remaining records or collections.
         * Only [decode] (peer input decoding/validation) is isolated; any failure from [deliver]
         * (host IPC, transport, lifecycle) propagates and fences the session.
         */
        internal fun <T : Any> forEachIsolatedRecord(
            collection: String,
            documents: List<Map<String, Any?>>,
            sessionValid: () -> Boolean,
            decode: (Map<String, Any?>) -> T?,
            deliver: (T) -> Unit,
        ): Int {
            var rejected = 0
            for (document in documents) {
                check(sessionValid()) { "Ditto host egress unavailable" }
                val record = try {
                    decode(document)
                } catch (error: IllegalArgumentException) {
                    check(sessionValid()) { "Ditto host egress unavailable" }
                    rejected++
                    Log.w(TAG, DittoLiveSubscriptions.failureSummary(error, "record", collection)
                        .replace("Ditto subscriptions failed", "Rejected Ditto record"))
                    null
                } ?: continue
                check(sessionValid()) { "Ditto host egress unavailable" }
                deliver(record)
            }
            return rejected
        }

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
            val factory = DittoSdkRuntimeFactory(context, provisioning)
            val storage = factory.storage
            val handle = factory.create()
            try {
                val ditto = handle.ditto
                PointOperationInbox.forApp(context, storage.directory, storage.name)
                val pointLedger = DittoPointLedger(
                    storage.preferences(context, "owned-points"),
                )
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
                ).apply {
                    configurePointEgress(
                        ledger = pointLedger,
                        writer = DittoPointWriter.forSdk(ditto),
                        directory = storage.directory,
                    )
                    contentWriter = DittoContentWriter.forSdk(groups, ditto)
                    replayJournal = DittoReplayJournal(
                        storage.preferences(context, "replay-journal"),
                    )
                    this.groups = groups
                    blePresence = sdkBlePresence(ditto)
                    chatRetention = DittoChatRetentionGate(
                        storage.preferences(context, "chat-retention"),
                    )
                }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                try {
                    handle.close()
                } catch (closeError: Exception) {
                    if (closeError is InterruptedException) Thread.currentThread().interrupt()
                    error.addSuppressed(closeError)
                }
                throw error
            }
        }

        internal fun communitySubscriptionGuard(groups: PrivateGroups, valid: () -> Boolean): () -> Boolean {
            val scope = groups.replayScope()
            check(scope.groupId == COMMUNITY) { "Private group subscriptions are not available" }
            return {
                valid() && groups.replayScope().let {
                    it.groupId == scope.groupId && it.generation == scope.generation && it.owner === scope.owner
                }
            }
        }
    }
}
