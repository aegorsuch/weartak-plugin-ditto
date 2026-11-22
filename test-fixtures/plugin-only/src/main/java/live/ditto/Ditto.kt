// SPDX-License-Identifier: GPL-3.0-only
package live.ditto

class Ditto {
    val store: Store get() = error("Native Ditto unavailable in fixture")
}

class Store {
    fun write(operation: (Transaction) -> Unit): List<DittoWriteTransactionResult> =
        error("Native Ditto unavailable in fixture")
}

class Transaction {
    fun scoped(collection: String): Scoped = error("Native Ditto unavailable in fixture")
}

class Scoped {
    fun upsert(document: Map<String, Any?>): DittoDocumentId = error("Native Ditto unavailable in fixture")
}
