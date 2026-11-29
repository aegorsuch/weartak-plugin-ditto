// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import java.io.File
import java.math.BigInteger
import android.content.Context
import com.weartak.plugin.ditto.document.PointAccessGate
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.ditto.group.GroupBlobStore
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DittoIdentityStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val storageKey = SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")

    private fun identity(appId: String, sharedKey: String, token: String = "license") =
        DittoSharedKeyProvisioning(appId, sharedKey, token, 100, null)

    @Test
    fun `same app and key reuse storage while changed key is isolated`() {
        val root = File(temporary.root, "identities")
        val legacy = File(temporary.root, "legacy").apply { writeText("unowned data") }
        val factory = DittoIdentityStorage.Factory(root, { storageKey }, {})

        val first = factory.forIdentity(identity("synthetic-app", "synthetic-key-one"))
        File(first.sdkDirectory, "data").writeText("first identity")
        val renewed = factory.forIdentity(identity("synthetic-app", "synthetic-key-one", "new-license"))
        val rotated = factory.forIdentity(identity("synthetic-app", "synthetic-key-two"))
        val differentApp = factory.forIdentity(identity("other-app", "synthetic-key-one"))
        val differentSite = factory.forIdentity(
            DittoSharedKeyProvisioning("synthetic-app", "synthetic-key-one", "license", 100, BigInteger.ONE),
        )

        assertEquals(first.directory, renewed.directory)
        assertEquals("first identity", File(renewed.sdkDirectory, "data").readText())
        assertNotEquals(first.directory, rotated.directory)
        assertNotEquals(first.directory, differentApp.directory)
        assertNotEquals(first.directory, differentSite.directory)
        assertFalse(File(rotated.sdkDirectory, "data").exists())
        assertEquals("unowned data", legacy.readText())
        assertFalse(first.directory.path.contains("synthetic-app"))
        assertFalse(first.directory.path.contains("synthetic-key-one"))
        assertFalse(first.toString().contains(first.name))
    }

    @Test
    fun `length framing prevents ambiguous identities`() {
        val factory = DittoIdentityStorage.Factory(File(temporary.root, "identities"), { storageKey }, {})
        assertNotEquals(
            factory.forIdentity(identity("ab", "c")).directory,
            factory.forIdentity(identity("a", "bc")).directory,
        )
    }

    @Test
    fun `missing key with existing storage fails closed`() {
        val root = File(temporary.root, "identities")
        var storedKey: SecretKey? = storageKey
        val factory = DittoIdentityStorage.Factory(root, { exists ->
            storedKey ?: if (exists) error("Identity storage key unavailable") else storageKey
        }, {})
        val original = factory.forIdentity(identity("app", "key"))
        File(original.sdkDirectory, "data").writeText("keep")
        storedKey = null
        assertThrows(IllegalStateException::class.java) { factory.forIdentity(identity("app", "key")) }
        assertEquals("keep", File(original.sdkDirectory, "data").readText())
    }

    @Test
    fun `SDK dependencies reject paths outside scoped storage`() {
        val storage = DittoIdentityStorage.Factory(File(temporary.root, "identities"), { storageKey }, {})
            .forIdentity(identity("app", "key"))
        val context = RuntimeEnvironment.getApplication()
        val dependencies = ScopedAndroidDittoDependencies(context, storage.sdkDirectory)
        assertSame(context, dependencies.context())
        assertEquals(storage.sdkDirectory.absolutePath, dependencies.persistenceDirectory())
        dependencies.ensureDirectoryExists(File(storage.sdkDirectory, "nested").path)
        assertTrue(File(storage.sdkDirectory, "nested").isDirectory)
        assertThrows(IllegalStateException::class.java) {
            dependencies.ensureDirectoryExists(File(storage.directory, "outside").path)
        }
    }

    @Test
    fun `production factory resolves scoped SDK and app state for each identity`() {
        val context = RuntimeEnvironment.getApplication()
        val namespaces = DittoIdentityStorage.Factory(File(temporary.root, "identities"), { storageKey }, {})
        val firstIdentity = identity("factory-app", "first-key")
        val secondIdentity = identity("factory-app", "second-key")
        val first = DittoSdkRuntimeFactory(context, firstIdentity) { _, provisioning ->
            namespaces.forIdentity(provisioning)
        }
        val same = DittoSdkRuntimeFactory(context, firstIdentity) { _, provisioning ->
            namespaces.forIdentity(provisioning)
        }
        val second = DittoSdkRuntimeFactory(context, secondIdentity) { _, provisioning ->
            namespaces.forIdentity(provisioning)
        }
        assertEquals(first.storage.sdkDirectory.absolutePath, first.dependencies().persistenceDirectory())
        assertEquals(first.dependencies().persistenceDirectory(), same.dependencies().persistenceDirectory())
        assertNotEquals(first.dependencies().persistenceDirectory(), second.dependencies().persistenceDirectory())

        for ((purpose, legacyName) in listOf(
            "owned-points" to "ditto-owned-points",
            "replay-journal" to DittoReplayJournal.PREFERENCES,
            "chat-retention" to DittoChatRetentionGate.PREFERENCES,
        )) {
            val legacy = context.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
            val old = first.storage.preferences(context, purpose)
            val rotated = second.storage.preferences(context, purpose)
            legacy.edit().putString("value", "legacy").commit()
            old.edit().putString("value", "first").commit()
            assertEquals("first", same.storage.preferences(context, purpose).getString("value", null))
            assertNull(rotated.getString("value", null))
            assertEquals("legacy", legacy.getString("value", null))
        }
    }

    @Test
    fun `point gate refuses cross identity and unowned inbox reuse`() {
        val namespaces = DittoIdentityStorage.Factory(File(temporary.root, "identities"), { storageKey }, {})
        val first = namespaces.forIdentity(identity("app", "first-key"))
        val second = namespaces.forIdentity(identity("app", "second-key"))
        val gate = PointAccessGate()
        gate.claimStorageNamespace(first.name)
        gate.claimNative()
        gate.claimStorageNamespace(first.name)
        PointOperationInbox.forApp(RuntimeEnvironment.getApplication(), first.directory, first.name, gate)
        assertThrows(IllegalStateException::class.java) { gate.claimStorageNamespace(second.name) }
        assertThrows(IllegalStateException::class.java) { gate.checkStorageNamespace(null) }
        assertThrows(IllegalStateException::class.java) {
            PointOperationInbox.forApp(RuntimeEnvironment.getApplication(), temporary.root, null, gate)
        }

        val unowned = PointAccessGate()
        PointOperationInbox(object : GroupBlobStore {
            override fun read(): ByteArray? = null
            override fun write(bytes: ByteArray) = Unit
        }, unowned)
        assertThrows(IllegalStateException::class.java) { unowned.claimStorageNamespace(first.name) }
    }
}
