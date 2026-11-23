// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.RemoteException
import com.weartak.plugin.ditto.lifecycle.HostCotRejectedException
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class PluginOnlyPliTransportTest {
    private class Host : IPluginTransportHostV1.Stub() {
        lateinit var callback: IPluginTransportCallbackV1
        lateinit var capabilities: TransportCapabilitiesParcel
        val deliveries = LinkedBlockingQueue<TransportDeliveryParcel>()
        val received = LinkedBlockingQueue<Triple<String?, String?, TransportMessageParcel?>>()
        var failReport = false
        var onDelivery: (TransportDeliveryParcel) -> Unit = {}
        var unregisterCalls = 0
        var unregister: () -> TransportResultParcel = { TransportResultParcel(TransportResultCode.ACCEPTED) }
        var beforeRegisterReturns: (IPluginTransportCallbackV1) -> Unit = {}
        var receiveResult: (String?) -> TransportResultParcel = { TransportResultParcel(TransportResultCode.ACCEPTED, it, null) }
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(capabilities: TransportCapabilitiesParcel, callback: IPluginTransportCallbackV1): TransportResultParcel {
            this.capabilities = capabilities
            this.callback = callback
            beforeRegisterReturns(callback)
            return TransportResultParcel(TransportResultCode.ACCEPTED, "session", null)
        }
        override fun unregisterTransport(sessionId: String?): TransportResultParcel {
            unregisterCalls++
            return unregister()
        }
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?): TransportResultParcel {
            received.add(Triple(sessionId, channelId, message))
            return receiveResult(sessionId)
        }
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel): TransportResultParcel {
            if (failReport) throw RemoteException("synthetic failure")
            deliveries.add(delivery)
            onDelivery(delivery)
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }

    private fun request(id: String = "one", deadline: Long = 2_000, channel: String = PluginOnlyPliTransport.CHANNEL) =
        TransportSendRequestParcel(
            "session", channel,
            TransportMessageParcel(id, TransportPayloadKind.COT_XML_UTF8, "<event/>".toByteArray(), "synthetic-watch"),
            deadline,
        )

    @After fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `registered host submits once and reports local submission only`() {
        val host = Host()
        val written = LinkedBlockingQueue<String>()
        val executor = Executors.newSingleThreadExecutor()
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { xml, valid ->
            check(valid())
            written.add(xml)
        },
            { fail("Unexpected failure") }, executor, now = { 1_000 })
        try {
            transport.register()
            assertEquals(listOf(PluginOnlyPliTransport.CHANNEL), host.capabilities.channelIds)
            assertEquals(listOf(TransportPayloadKind.COT_XML_UTF8), host.capabilities.inboundPayloadKinds)
            assertEquals(listOf(TransportPayloadKind.COT_XML_UTF8), host.capabilities.outboundPayloadKinds)
            assertFalse(host.capabilities.deviceReceipts)
            assertFalse(host.capabilities.recipientReceipts)
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertEquals("<event/>", written.poll(5, TimeUnit.SECONDS))
            val delivery = host.deliveries.poll(5, TimeUnit.SECONDS)
            assertNotNull(delivery)
            assertEquals(TransportDeliveryStage.CHANNEL_SUBMITTED, delivery.stage)
            assertEquals("one", delivery.messageId)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(TransportResultCode.DUPLICATE, host.callback.sendMessage(request()).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `plugin CoT egress uses exact transport session and sender metadata`() {
        val host = Host()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> fail("Unexpected host-to-plugin publish") }, {},
        )
        try {
            val sessionId = transport.register()
            val xml = "<event uid='marker-1'/>"
            transport.sendCot(xml, "watch-owner", "Host Parent", "marker-1", 1_700_000_000_000L) { true }

            val (receivedSession, channel, message) = host.received.poll(5, TimeUnit.SECONDS)!!
            assertEquals(sessionId, receivedSession)
            assertEquals(PluginOnlyPliTransport.CHANNEL, channel)
            assertEquals(TransportPayloadKind.COT_XML_UTF8, message?.payloadKind)
            assertEquals(xml, message?.payload?.toString(Charsets.UTF_8))
            assertEquals("watch-owner", message?.senderUid)
            assertEquals("Host Parent", message?.senderCallsign)
            assertEquals("marker-1", message?.externalId)
            assertEquals(1_700_000_000_000L, message?.sentAtEpochMillis)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `host unsupported CoT is a per-document decline that keeps the session`() {
        val host = Host()
        val failures = AtomicInteger()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> fail("Unexpected host-to-plugin publish") },
            { failures.incrementAndGet() },
        )
        try {
            transport.register()
            host.receiveResult = { TransportResultParcel(TransportResultCode.UNSUPPORTED) }
            assertFalse(transport.sendCot("<event uid='chat-1'/>", "peer", "Peer", "chat-1", 1L) { true })
            host.receiveResult = { TransportResultParcel(TransportResultCode.ACCEPTED, it, null) }
            assertTrue(transport.sendCot("<event uid='chat-2'/>", "peer", "Peer", "chat-2", 2L) { true })

            assertEquals(2, host.received.size)
            assertEquals(0, failures.get())
            assertEquals(0, host.unregisterCalls)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `host session auth and transport rejections still fail CoT dispatch`() {
        val rejections = listOf<(String?) -> TransportResultParcel>(
            { TransportResultParcel(TransportResultCode.INACTIVE_SESSION) },
            { TransportResultParcel(TransportResultCode.UNAUTHORIZED) },
            { TransportResultParcel(TransportResultCode.UNAVAILABLE) },
            { TransportResultParcel(TransportResultCode.LIMIT_EXCEEDED) },
            { TransportResultParcel(TransportResultCode.INVALID_REQUEST) },
            { TransportResultParcel(TransportResultCode.ACCEPTED, "other-session", null) },
        )
        for (rejection in rejections) {
            val host = Host()
            val transport = PluginOnlyPliTransport(
                host, 123, { true }, { true }, { _, _ -> fail("Unexpected host-to-plugin publish") }, {},
            )
            try {
                transport.register()
                host.receiveResult = rejection
                val error = assertThrows(IllegalStateException::class.java) {
                    transport.sendCot("<event uid='chat-1'/>", "peer", "Peer", "chat-1", 1L) { true }
                }
                assertEquals("CoT dispatch unavailable", error.message)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun `unauthorized expired invalid channel and stale session are rejected`() {
        val host = Host()
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ -> fail("Unexpected publish") }, {}, now = { 1_000 })
        try {
            transport.register()
            ShadowBinder.setCallingUid(456)
            assertEquals(TransportResultCode.UNAUTHORIZED, host.callback.sendMessage(request()).code)
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.EXPIRED, host.callback.sendMessage(request(deadline = 1_000)).code)
            assertEquals(TransportResultCode.INVALID_REQUEST,
                host.callback.sendMessage(request(deadline = 1_001 + TransportContract.MAX_DEADLINE_MS)).code)
            assertEquals(TransportResultCode.UNSUPPORTED, host.callback.sendMessage(request(channel = "other")).code)
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request().copy(sessionId = "stale")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `session closure fences admitted work without reporting delivery`() {
        val host = Host()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ ->
            entered.countDown()
            assertTrue(proceed.await(5, TimeUnit.SECONDS))
        }, { failed.countDown() }, now = { 1_000 })
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            host.callback.onSessionClosed("session", 1)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            proceed.countDown()
            assertNull(host.deliveries.poll(200, TimeUnit.MILLISECONDS))
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("two")).code)
        } finally {
            proceed.countDown()
            transport.close()
        }
    }

    @Test
    fun `retiring queued transport work is harmless and does not report failure`() {
        val host = Host()
        val executor = Executors.newSingleThreadExecutor()
        val executorEntered = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        executor.execute {
            executorEntered.countDown()
            check(releaseExecutor.await(5, TimeUnit.SECONDS))
        }
        assertTrue(executorEntered.await(5, TimeUnit.SECONDS))
        val published = AtomicInteger()
        val failures = AtomicInteger()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true },
            { _, _ -> published.incrementAndGet() },
            { failures.incrementAndGet() },
            executor,
            now = { 1_000 },
        )
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            transport.close()
            releaseExecutor.countDown()

            assertTrue(transport.awaitSessionClosed(5_000))
            assertEquals(0, published.get())
            assertEquals(0, failures.get())
            assertNull(host.deliveries.poll())
        } finally {
            releaseExecutor.countDown()
            transport.close()
        }
    }

    @Test
    fun `unknown delivery report fails closed`() {
        val host = Host().apply { failReport = true }
        val failed = CountDownLatch(1)
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ -> }, { failed.countDown() }, now = { 1_000 })
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("two")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `handler failure reports failed stage before fencing session`() {
        val host = Host()
        val failed = CountDownLatch(1)
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true },
            { _, _ -> throw IllegalStateException("synthetic handler failure") },
            { failed.countDown() }, now = { 1_000 },
        )
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertEquals(TransportDeliveryStage.FAILED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("two")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `pre-effect host CoT rejection reports failed but keeps session`() {
        val host = Host()
        val attempts = AtomicInteger()
        val executor = Executors.newSingleThreadExecutor()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> fail("Unexpected publish") },
            { fail("Pre-effect rejection must not fence session") }, executor, now = { 1_000 },
            publishHostCot = { _, _, _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    throw HostCotRejectedException("alert", IllegalArgumentException("synthetic"))
                }
            },
        )
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertEquals(TransportDeliveryStage.FAILED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request("two")).code)
            val next = host.deliveries.poll(5, TimeUnit.SECONDS)
            assertEquals("two", next?.messageId)
            assertEquals(TransportDeliveryStage.CHANNEL_SUBMITTED, next?.stage)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `host dispatching next message inside terminal report is admitted without fencing session`() {
        val host = Host()
        val executor = Executors.newSingleThreadExecutor()
        val published = AtomicInteger()
        val fenced = AtomicInteger()
        val secondStarted = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val nested = LinkedBlockingQueue<Int>()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> fail("Unexpected PLI publish") },
            { fenced.incrementAndGet() }, executor, now = { 1_000 },
            publishHostCot = { _, _, _, valid ->
                check(valid())
                if (published.incrementAndGet() == 2) {
                    secondStarted.countDown()
                    releaseSecond.await(5, TimeUnit.SECONDS)
                }
            },
        )
        host.onDelivery = {
            if (it.messageId == "alert") nested.add(host.callback.sendMessage(request("point")).code)
        }
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request("alert")).code)
            val first = host.deliveries.poll(5, TimeUnit.SECONDS)
            assertEquals("alert", first?.messageId)
            assertEquals(TransportDeliveryStage.CHANNEL_SUBMITTED, first?.stage)
            assertEquals(TransportResultCode.ACCEPTED, nested.poll(5, TimeUnit.SECONDS))
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            // The finished alert's completion must not have cleared the reentrantly admitted point.
            assertEquals(TransportResultCode.UNAVAILABLE, host.callback.cancelMessage("session", "point").code)
            releaseSecond.countDown()
            val next = host.deliveries.poll(5, TimeUnit.SECONDS)
            assertEquals("point", next?.messageId)
            assertEquals(TransportDeliveryStage.CHANNEL_SUBMITTED, next?.stage)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(host.deliveries.isEmpty())
            assertEquals(2, published.get())
            assertEquals(0, fenced.get())
        } finally {
            releaseSecond.countDown()
            transport.close()
        }
    }

    @Test
    fun `reentrantly admitted message is fenced when terminal report fails`() {
        val host = Host()
        val executor = Executors.newSingleThreadExecutor()
        val published = AtomicInteger()
        val failed = CountDownLatch(1)
        val nested = LinkedBlockingQueue<Int>()
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> fail("Unexpected PLI publish") },
            { failed.countDown() }, executor, now = { 1_000 },
            publishHostCot = { _, _, _, _ -> published.incrementAndGet() },
        )
        host.onDelivery = {
            if (it.messageId == "alert") {
                nested.add(host.callback.sendMessage(request("point")).code)
                throw RemoteException("synthetic report loss")
            }
        }
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request("alert")).code)
            assertEquals(TransportResultCode.ACCEPTED, nested.poll(5, TimeUnit.SECONDS))
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(1, published.get())
            assertEquals(listOf("alert"), host.deliveries.map { it.messageId })
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("next")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `pre-effect rejection whose report fails still fences session`() {
        val host = Host().apply { failReport = true }
        val failed = CountDownLatch(1)
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { true }, { _, _ -> }, { failed.countDown() }, now = { 1_000 },
            publishHostCot = { _, _, _, _ -> throw HostCotRejectedException("parse", null) },
        )
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("two")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `cancel after connection loss is inactive for host and unauthorized for others`() {
        val host = Host()
        val connected = java.util.concurrent.atomic.AtomicBoolean(true)
        val transport = PluginOnlyPliTransport(
            host, 123, { true }, { connected.get() }, { _, _ -> }, {}, now = { 1_000 },
        )
        try {
            transport.register()
            connected.set(false)
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.cancelMessage("session", "one").code)
            ShadowBinder.setCallingUid(456)
            assertEquals(TransportResultCode.UNAUTHORIZED, host.callback.cancelMessage("session", "one").code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `callback before registration response is rejected`() {
        val earlyResult = LinkedBlockingQueue<Int>()
        val host = Host().apply {
            beforeRegisterReturns = {
                ShadowBinder.setCallingUid(123)
                try {
                    earlyResult.add(it.sendMessage(request()).code)
                } finally {
                    ShadowBinder.reset()
                }
            }
        }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ -> }, {}, now = { 1_000 })
        try {
            transport.register()
            assertEquals(TransportResultCode.INACTIVE_SESSION, earlyResult.poll(5, TimeUnit.SECONDS))
        } finally {
            transport.close()
        }
    }

    @Test
    fun `session closure before registration response prevents activation`() {
        val failed = CountDownLatch(1)
        val host = Host().apply {
            beforeRegisterReturns = {
                ShadowBinder.setCallingUid(123)
                try {
                    it.onSessionClosed("session", 1)
                } finally {
                    ShadowBinder.reset()
                }
            }
        }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true },
            { _, _ -> fail("Unexpected publish") }, { failed.countDown() }, now = { 1_000 })
        try {
            assertThrows(IllegalStateException::class.java) { transport.register() }
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(1, host.unregisterCalls)
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request()).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `queued cancellation prevents publish and reports cancellation`() {
        val host = Host()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute { blocked.countDown(); release.await(5, TimeUnit.SECONDS) }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true },
            { _, _ -> fail("Unexpected publish") }, { fail("Unexpected failure") }, executor, now = { 1_000 })
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.cancelMessage("session", "one").code)
            release.countDown()
            assertEquals(TransportDeliveryStage.CANCELLED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(TransportResultCode.DUPLICATE, host.callback.sendMessage(request()).code)
        } finally {
            release.countDown()
            transport.close()
        }
    }

    @Test
    fun `queued request expiring before execution reports failure without publish`() {
        val host = Host()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val clock = AtomicLong(1_000)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute { blocked.countDown(); release.await(5, TimeUnit.SECONDS) }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true },
            { _, _ -> fail("Unexpected publish") }, { failed.countDown() }, executor, now = clock::get)
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            clock.set(2_000)
            release.countDown()
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(TransportDeliveryStage.FAILED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("two", 3_000)).code)
        } finally {
            release.countDown()
            transport.close()
        }
    }

    @Test
    fun `expiry during preparation fences final write`() {
        val host = Host()
        val clock = AtomicLong(1_000)
        val failed = CountDownLatch(1)
        val written = LinkedBlockingQueue<String>()
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { xml, valid ->
            clock.set(2_000)
            check(valid())
            written.add(xml)
        }, { failed.countDown() }, now = clock::get)
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request()).code)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertNull(written.poll())
            assertEquals(TransportDeliveryStage.FAILED, host.deliveries.poll(5, TimeUnit.SECONDS)?.stage)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `session retains admitted ids and stops at bounded capacity`() {
        val host = Host()
        val executor = Executors.newSingleThreadExecutor()
        val failed = CountDownLatch(1)
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true },
            { _, valid -> check(valid()) }, { failed.countDown() }, executor, now = { 1_000 })
        try {
            transport.register()
            ShadowBinder.setCallingUid(123)
            repeat(256) { index ->
                assertEquals(TransportResultCode.ACCEPTED, host.callback.sendMessage(request("message-$index")).code)
                assertNotNull(host.deliveries.poll(5, TimeUnit.SECONDS))
                executor.submit {}.get(5, TimeUnit.SECONDS)
            }
            assertEquals(TransportResultCode.DUPLICATE, host.callback.sendMessage(request("message-0")).code)
            assertEquals(TransportResultCode.LIMIT_EXCEEDED, host.callback.sendMessage(request("message-256")).code)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(TransportResultCode.INACTIVE_SESSION, host.callback.sendMessage(request("message-257")).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `close waits for successful unregister and draining`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = Host().apply {
            unregister = {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                TransportResultParcel(TransportResultCode.ACCEPTED)
            }
        }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ -> }, {})
        try {
            transport.register()
            transport.close()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(transport.awaitClosed(20))
            release.countDown()
            assertTrue(transport.awaitClosed(5_000))
        } finally {
            release.countDown()
            transport.close()
        }
    }

    @Test
    fun `failed unregister never proves transport drained`() {
        val host = Host().apply {
            unregister = { TransportResultParcel(TransportResultCode.UNAVAILABLE) }
        }
        val transport = PluginOnlyPliTransport(host, 123, { true }, { true }, { _, _ -> }, {})
        try {
            transport.register()
            transport.close()
            assertFalse(transport.awaitClosed(5_000))
        } finally {
            transport.close()
        }
    }
}
