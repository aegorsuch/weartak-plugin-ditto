// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Looper
import android.view.WindowManager
import com.weartak.plugin.ditto.group.GroupBlobStore
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DittoIdentityActivityTest {
    private class Storage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    @After
    fun reset() {
        DittoIdentityActivity.settingsFactory = null
        MeshPermissionStatus.factory = null
        MeshPermissionStatus.resetForTest()
        PdlModeStatus.update(null)
    }

    private fun idle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `identity screen publishes mode and requests missing mesh permissions once`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32) { 5 }, "AES"))
            .also { it.initializeStandalone("") }
        DittoIdentityActivity.settingsFactory = { PdlOwnedSettings.local({ store }, { "" }) }
        val prefs = org.robolectric.RuntimeEnvironment.getApplication()
            .getSharedPreferences("identity-test-mesh", android.content.Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }
        MeshPermissionStatus.factory = {
            MeshPermissionStatus(MeshPermissionProbe { listOf("android.permission.BLUETOOTH_SCAN") }, prefs)
        }
        PdlModeStatus.update(null)
        val controller = Robolectric.buildActivity(DittoIdentityActivity::class.java).setup()
        try {
            val activity = controller.get()
            val deadline = System.currentTimeMillis() + 5_000
            while ((PdlModeStatus.current() == null || shadowOf(activity).lastRequestedPermission == null) &&
                System.currentTimeMillis() < deadline
            ) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(IdentitySummary.Source.NONE.wireValue, PdlModeStatus.current())
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            val request = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertArrayEquals(arrayOf("android.permission.BLUETOOTH_SCAN"), request.requestedPermissions)
            controller.pause().resume()
            idle()
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertSame(request, shadowOf(activity).lastRequestedPermission)
        } finally {
            controller.pause().stop().destroy()
        }
        val reopened = Robolectric.buildActivity(DittoIdentityActivity::class.java).setup()
        try {
            idle()
            assertNull("automatic prompt is one-shot across opens", shadowOf(reopened.get()).lastRequestedPermission)
        } finally {
            reopened.pause().stop().destroy()
        }
    }

    @Test
    fun `unreadable mesh grants do not prompt or consume the automatic prompt`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32) { 6 }, "AES"))
            .also { it.initializeStandalone("") }
        DittoIdentityActivity.settingsFactory = { PdlOwnedSettings.local({ store }, { "" }) }
        val prefs = org.robolectric.RuntimeEnvironment.getApplication()
            .getSharedPreferences("identity-test-mesh-failure", android.content.Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }
        MeshPermissionStatus.factory = {
            MeshPermissionStatus(MeshPermissionProbe { throw SecurityException("hidden") }, prefs)
        }
        val controller = Robolectric.buildActivity(DittoIdentityActivity::class.java).setup()
        try {
            idle()
            assertNull(shadowOf(controller.get()).lastRequestedPermission)
            assertFalse(prefs.getBoolean("autoPromptConsumed", false))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
