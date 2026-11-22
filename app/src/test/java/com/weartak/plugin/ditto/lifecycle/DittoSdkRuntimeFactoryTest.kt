// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import org.junit.Assert.*
import org.junit.Test

class DittoSdkRuntimeFactoryTest {
    @Test
    fun `requires nonempty offline token and unexpired license`() {
        assertThrows(IllegalArgumentException::class.java) {
            DittoSharedKeyProvisioning("app", "key", "", 100, null)
        }
        val provisioning = DittoSharedKeyProvisioning("app", "key", "synthetic-token", 100, null)
        var applied: String? = null
        provisioning.applyOfflineLicense(99) { applied = it }
        assertEquals("synthetic-token", applied)
        assertThrows(IllegalArgumentException::class.java) {
            provisioning.applyOfflineLicense(100) { fail("Expired token applied") }
        }
        assertThrows(IllegalArgumentException::class.java) { provisioning.requireValidAt(0) }
        assertFalse(provisioning.toString().contains("synthetic-token"))
    }

    @Test
    fun `configuration must succeed before instance is returned`() {
        val instance = Any()
        val calls = mutableListOf<String>()
        val actual = configureDittoInstance(
            create = { calls += "create"; instance },
            configure = { assertSame(instance, it); calls += "configure" },
            close = { calls += "close" },
        )
        assertSame(instance, actual)
        assertEquals(listOf("create", "configure"), calls)
    }

    @Test
    fun `configuration failure attempts close and propagates cleanup failure`() {
        val failure = IllegalStateException("synthetic configuration")
        val closeFailure = IllegalStateException("synthetic close")
        val calls = mutableListOf<String>()
        val actual = assertThrows(IllegalStateException::class.java) {
            configureDittoInstance(
                create = { calls += "create"; Any() },
                configure = { calls += "configure"; throw failure },
                close = { calls += "close"; throw closeFailure },
            )
        }
        assertSame(failure, actual)
        assertArrayEquals(arrayOf(closeFailure), actual.suppressed)
        assertEquals(listOf("create", "configure", "close"), calls)
    }
}
