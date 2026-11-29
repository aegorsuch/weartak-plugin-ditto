// SPDX-License-Identifier: GPL-3.0-only
package live.ditto.android;

import android.content.Context;
import live.ditto.DittoDependencies;

/** Minimal Android dependency API stub for scoped persistence unit tests. */
public interface AndroidDittoDependencies extends DittoDependencies {
    Context context();
}
