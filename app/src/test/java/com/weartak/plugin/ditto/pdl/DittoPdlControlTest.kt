// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.pdl

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PermissionInfo
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlApplyResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlContractV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlSessionResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlStatusV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.zip.DeflaterOutputStream

@RunWith(RobolectricTestRunner::class)
class DittoPdlControlTest {
    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun run() { tasks.removeFirst().run() }
    }

    private fun identity(key: String = "synthetic-key"): String {
        val json = """{"v":2,"it":"SK","a":"synthetic-app","s":"$key","t":"synthetic-token","e":4102444800000}"""
        val bytes = ByteArrayOutputStream()
        DeflaterOutputStream(bytes).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
    }

    private class Token : Binder() {
        private var recipient: IBinder.DeathRecipient? = null
        private var alive = true
        var rejectDeathRegistration = false
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (rejectDeathRegistration) throw RemoteException("unavailable")
            this.recipient = recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        fun die() {
            alive = false
            recipient?.binderDied()
        }
        fun deathCallback() = checkNotNull(recipient)
    }

    @Test
    fun `service requires signature permission and expected action`() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getServiceInfo(ComponentName(context, DittoPdlServiceV1::class.java), 0)
        assertTrue(info.exported)
        assertEquals(DittoPdlContractV1.BIND_PERMISSION, info.permission)
        assertEquals(
            PermissionInfo.PROTECTION_SIGNATURE,
            context.packageManager.getPermissionInfo(DittoPdlContractV1.BIND_PERMISSION, 0).protection,
        )
        val service = Robolectric.buildService(DittoPdlServiceV1::class.java).create()
        try {
            assertNull(service.get().onBind(Intent("unexpected")))
            assertNotNull(service.get().onBind(Intent(DittoPdlContractV1.ACTION)))
            service.get().onUnbind(Intent(DittoPdlContractV1.ACTION))
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `live authorized session reports unavailable without retaining identity`() {
        var caller = 123
        var authorized = true
        val control = DittoPdlControl({ caller }, { it == 123 && authorized })
        val token = Token()
        val other = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlSessionResultV1.BUSY, control.openSession(other))
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(token))
        assertEquals(DittoPdlApplyResultV1.INVALID_ARGUMENT, control.applyCustomPdl(token, "", "identity"))
        assertEquals(DittoPdlApplyResultV1.UNAVAILABLE, control.applyCustomPdl(token, "operation-1", "identity"))
        assertEquals(DittoPdlStatusV1.UNKNOWN, control.getApplyStatus(token, "operation-1"))
        caller = 456
        assertEquals(DittoPdlApplyResultV1.UNAUTHORIZED, control.applyCustomPdl(token, "operation-1", "identity"))
        assertEquals(DittoPdlContractV1.VERSION_UNAVAILABLE, control.getVersion(token))
        caller = 123
        authorized = false
        assertEquals(DittoPdlSessionResultV1.UNAUTHORIZED, control.closeSession(token))
        authorized = true
        assertEquals(DittoPdlSessionResultV1.OK, control.closeSession(token))
        assertEquals(DittoPdlStatusV1.INACTIVE_SESSION, control.getApplyStatus(token, "operation-1"))
        control.close()
        assertEquals(DittoPdlSessionResultV1.UNAVAILABLE, control.openSession(other))
    }

    @Test
    fun `session death invalidates token and allows a new session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val first = Token()
        val second = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(first))
        first.die()
        assertEquals(DittoPdlApplyResultV1.INACTIVE_SESSION, control.applyCustomPdl(first, "op-1", "identity"))
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(second))
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(second))
        control.close()
    }

    @Test
    fun `failed death registration cannot establish session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val token = Token().apply { rejectDeathRegistration = true }
        assertEquals(DittoPdlSessionResultV1.UNAVAILABLE, control.openSession(token))
        assertEquals(DittoPdlContractV1.VERSION_UNAVAILABLE, control.getVersion(token))
        control.close()
    }

    @Test
    fun `delayed old death callback cannot revoke replacement session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val token = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        val oldDeath = token.deathCallback()
        assertEquals(DittoPdlSessionResultV1.OK, control.closeSession(token))
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        oldDeath.binderDied()
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(token))
        control.close()
    }

    @Test
    fun `queued save is correlated idempotent and never reports applied`() {
        val queue = Queue()
        var writes = 0
        val control = DittoPdlControl({ 123 }, { true }, {
            StoppedPdlSave { _, commit ->
                commit { writes++ }
                DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
            }
        }, queue, PdlOperationSlot())
        val token = Token()
        val id = "00000000-0000-4000-8000-000000000001"
        val encoded = identity()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, encoded))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, encoded))
        assertEquals(DittoPdlApplyResultV1.OPERATION_CONFLICT, control.applyCustomPdl(token, id, identity("other")))
        assertEquals(DittoPdlApplyResultV1.OPERATION_CONFLICT, control.applyCustomPdl(token, id, ""))
        assertEquals(DittoPdlStatusV1.PENDING, control.getApplyStatus(token, id))
        assertEquals(DittoPdlStatusV1.UNKNOWN, control.getApplyStatus(token, "other"))
        assertEquals(0, writes)
        queue.run()
        assertEquals(1, writes)
        assertEquals(DittoPdlStatusV1.SAVED_PENDING_ACTIVATION, control.getApplyStatus(token, id))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, encoded))
        assertEquals(1, writes)
        control.close()
    }

    @Test
    fun `dead queued session cannot write or overlap replacement service`() {
        val queue = Queue()
        val slot = PdlOperationSlot()
        var writes = 0
        val backend = StoppedPdlSave { _, commit ->
            commit { writes++ }
            DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
        }
        val first = DittoPdlControl({ 123 }, { true }, { backend }, queue, slot)
        val second = DittoPdlControl({ 123 }, { true }, { backend }, queue, slot)
        val token = Token()
        val next = Token()
        val id = "00000000-0000-4000-8000-000000000002"
        assertEquals(DittoPdlSessionResultV1.OK, first.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, first.applyCustomPdl(token, id, identity()))
        token.die()
        assertEquals(DittoPdlSessionResultV1.BUSY, second.openSession(next))
        queue.run()
        assertEquals(0, writes)
        assertEquals(DittoPdlStatusV1.INACTIVE_SESSION, first.getApplyStatus(token, id))
        assertEquals(DittoPdlSessionResultV1.OK, second.openSession(next))
        assertEquals(DittoPdlStatusV1.UNKNOWN, second.getApplyStatus(next, id))
        first.close()
        second.close()
    }

    @Test
    fun `write uncertainty is not reported as rejected or saved`() {
        val queue = Queue()
        val token = Token()
        val id = "00000000-0000-4000-8000-000000000003"
        lateinit var control: DittoPdlControl
        control = DittoPdlControl({ 123 }, { true }, {
            StoppedPdlSave { _, commit ->
                commit {
                    assertEquals(DittoPdlStatusV1.PENDING, control.getApplyStatus(token, id))
                    throw IOException("synthetic uncertainty")
                }
                DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
            }
        }, queue, PdlOperationSlot())
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, identity()))
        queue.run()
        assertEquals(DittoPdlStatusV1.UNCERTAIN, control.getApplyStatus(token, id))
        control.close()
    }

    @Test
    fun `close during admitted write is prompt but fences subsequent commits and new admission`() {
        val queue = Queue()
        val slot = PdlOperationSlot()
        val token = Token()
        val next = Token()
        val id = "00000000-0000-4000-8000-000000000005"
        var writes = 0
        val replacement = DittoPdlControl({ 123 }, { true }, executor = queue, operationSlot = slot)
        lateinit var control: DittoPdlControl
        control = DittoPdlControl({ 123 }, { true }, {
            StoppedPdlSave { _, commit ->
                commit {
                    writes++
                    assertEquals(DittoPdlSessionResultV1.OK, control.closeSession(token))
                    assertEquals(DittoPdlSessionResultV1.BUSY, replacement.openSession(next))
                }
                commit { writes++ }
                DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
            }
        }, queue, slot)
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, identity()))
        queue.run()
        assertEquals(1, writes)
        assertEquals(DittoPdlStatusV1.INACTIVE_SESSION, control.getApplyStatus(token, id))
        assertEquals(DittoPdlSessionResultV1.OK, replacement.openSession(next))
        replacement.close()
        control.close()
    }

    @Test
    fun `trust revocation after admission cannot claim mutation free rejection`() {
        val queue = Queue()
        var trusted = true
        val token = Token()
        val id = "00000000-0000-4000-8000-000000000006"
        val encoded = identity()
        lateinit var control: DittoPdlControl
        control = DittoPdlControl({ 123 }, { trusted }, {
            StoppedPdlSave { _, commit ->
                commit { trusted = false }
                DittoPdlStatusV1.SAVED_PENDING_ACTIVATION
            }
        }, queue, PdlOperationSlot())
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, encoded))
        queue.run()
        assertEquals(DittoPdlStatusV1.UNCERTAIN, control.getApplyStatus(token, id))
        assertEquals(DittoPdlApplyResultV1.UNCERTAIN, control.applyCustomPdl(token, id, encoded))
        assertEquals(DittoPdlStatusV1.UNAUTHORIZED, control.getApplyStatus(Token(), id))
        control.close()
    }

    @Test
    fun `invalid identity and unavailable stopped proof never invoke write`() {
        val queue = Queue()
        var calls = 0
        val control = DittoPdlControl({ 123 }, { true }, {
            StoppedPdlSave { _, _ ->
                calls++
                DittoPdlStatusV1.REJECTED
            }
        }, queue, PdlOperationSlot())
        val token = Token()
        val id = "00000000-0000-4000-8000-000000000004"
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, control.applyCustomPdl(token, id, "invalid"))
        queue.run()
        assertEquals(0, calls)
        assertEquals(DittoPdlStatusV1.REJECTED, control.getApplyStatus(token, id))
        control.close()

        val next = Token()
        val unavailable = DittoPdlControl({ 123 }, { true }, {
            StoppedPdlSave { _, _ -> DittoPdlStatusV1.REJECTED }
        }, queue, PdlOperationSlot())
        assertEquals(DittoPdlSessionResultV1.OK, unavailable.openSession(next))
        assertEquals(DittoPdlApplyResultV1.ACCEPTED_PENDING, unavailable.applyCustomPdl(next, id, identity()))
        queue.run()
        assertEquals(DittoPdlStatusV1.REJECTED, unavailable.getApplyStatus(next, id))
        unavailable.close()
    }
}
