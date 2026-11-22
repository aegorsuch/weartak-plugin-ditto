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
        DittoIdentityActivity.permissionProbeFactory = null
        PdlModeStatus.update(null)
    }

    @Test
    fun `identity screen publishes mode and requests missing mesh permissions once`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32) { 5 }, "AES"))
            .also { it.initializeStandalone("") }
        DittoIdentityActivity.settingsFactory = { PdlOwnedSettings.local({ store }, { "" }) }
        DittoIdentityActivity.permissionProbeFactory = {
            MeshPermissionProbe { listOf("android.permission.BLUETOOTH_SCAN") }
        }
        PdlModeStatus.update(null)
        val controller = Robolectric.buildActivity(DittoIdentityActivity::class.java).setup()
        try {
            val activity = controller.get()
            val deadline = System.currentTimeMillis() + 5_000
            while (PdlModeStatus.current() == null && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(IdentitySummary.Source.NONE.wireValue, PdlModeStatus.current())
            assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            val request = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertArrayEquals(arrayOf("android.permission.BLUETOOTH_SCAN"), request.requestedPermissions)
            controller.pause().resume()
            assertSame(request, shadowOf(activity).lastRequestedPermission)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
