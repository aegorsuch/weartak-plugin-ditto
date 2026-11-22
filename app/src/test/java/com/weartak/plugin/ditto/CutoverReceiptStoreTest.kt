// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CutoverReceiptStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `receipt survives reopen and rejects replacement`() {
        val file = File(folder.root, "receipt")
        val store = CutoverReceiptStore(AtomicGroupBlobStore(file) {})
        val id = "0123456789abcdef0123456789abcdef"
        store.recordAfterImports(id)
        assertEquals(id, CutoverReceiptStore(AtomicGroupBlobStore(file) {}).read())
        store.recordAfterImports(id)
        assertThrows(IllegalStateException::class.java) { store.recordAfterImports("f".repeat(32)) }
        assertEquals(id, store.read())
    }

    @Test
    fun `invalid and corrupt receipts fail closed`() {
        val file = File(folder.root, "receipt")
        val store = CutoverReceiptStore(AtomicGroupBlobStore(file) {})
        assertThrows(IllegalArgumentException::class.java) { store.recordAfterImports("A".repeat(32)) }
        file.writeText("a".repeat(31), Charsets.US_ASCII)
        assertThrows(IllegalStateException::class.java) { store.read() }
        assertThrows(IllegalStateException::class.java) { store.recordAfterImports("a".repeat(32)) }
    }

    @Test
    fun `point hydration receipt fences incomplete attempt and never repeats completion`() {
        val file = File(folder.root, "receipt")
        val id = "0123456789abcdef0123456789abcdef"
        val first = CutoverReceiptStore(AtomicGroupBlobStore(file) {})
        first.recordAfterImports(id)
        first.beginPointHydration(id)
        assertEquals(CutoverReceiptStore.PointHydrationPhase.STARTED, first.pointHydrationPhase(id))
        val reopened = CutoverReceiptStore(AtomicGroupBlobStore(file) {})
        assertEquals(id, reopened.read())
        assertEquals(CutoverReceiptStore.PointHydrationPhase.STARTED, reopened.pointHydrationPhase(id))
        assertThrows(IllegalStateException::class.java) { reopened.beginPointHydration(id) }
        reopened.completePointHydration(id)
        assertEquals(CutoverReceiptStore.PointHydrationPhase.COMPLETE, reopened.pointHydrationPhase(id))
        assertThrows(IllegalStateException::class.java) { reopened.beginPointHydration(id) }
        assertEquals(CutoverReceiptStore.PointHydrationPhase.COMPLETE,
            CutoverReceiptStore(AtomicGroupBlobStore(file) {}).pointHydrationPhase(id))
    }
}
