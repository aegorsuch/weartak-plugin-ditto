// SPDX-License-Identifier: GPL-3.0-only
package live.ditto;

/** Minimal API stub required by the synthetic unit-test SDK adapter. */
public interface DittoDependencies {
    String persistenceDirectory();

    void ensureDirectoryExists(String path);
}
