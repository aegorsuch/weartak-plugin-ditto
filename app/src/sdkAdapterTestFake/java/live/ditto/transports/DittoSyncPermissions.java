// SPDX-License-Identifier: GPL-3.0-or-later
package live.ditto.transports;

import android.content.Context;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Synthetic test double; not the Ditto SDK. Reports real (Robolectric) Android grant state. */
public final class DittoSyncPermissions {
    private final Context context;

    public DittoSyncPermissions(Context context) { this.context = context; }

    public List<String> requiredPermissions() {
        return Arrays.asList(
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN");
    }

    public String[] missingPermissions(List<String> permissions) {
        List<String> missing = new ArrayList<>();
        for (String permission : permissions) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        return missing.toArray(new String[0]);
    }
}
