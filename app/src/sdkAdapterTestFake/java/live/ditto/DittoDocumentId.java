// SPDX-License-Identifier: GPL-3.0-or-later
package live.ditto;

/** Synthetic test double; not the Ditto SDK. */
public final class DittoDocumentId {
    private final Object value;

    public DittoDocumentId(Object value) { this.value = value; }
    public Object getValue() { return value; }

    @Override public boolean equals(Object other) {
        return other instanceof DittoDocumentId && value.equals(((DittoDocumentId) other).value);
    }

    @Override public int hashCode() { return value.hashCode(); }
}
