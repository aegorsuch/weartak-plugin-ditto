// SPDX-License-Identifier: GPL-3.0-or-later
package live.ditto;

/** Synthetic test double; not the Ditto SDK. */
public abstract class DittoWriteTransactionResult {
    public static final class Inserted extends DittoWriteTransactionResult {
        public final DittoDocumentId id;
        public final String collection;

        public Inserted(DittoDocumentId id, String collection) {
            this.id = id;
            this.collection = collection;
        }
    }

    public static final class Updated extends DittoWriteTransactionResult {
        public final DittoDocumentId id;
        public final String collection;

        public Updated(DittoDocumentId id, String collection) {
            this.id = id;
            this.collection = collection;
        }
    }

    public static final class Removed extends DittoWriteTransactionResult {
        public final DittoDocumentId id;
        public final String collection;

        public Removed(DittoDocumentId id, String collection) {
            this.id = id;
            this.collection = collection;
        }
    }
}
