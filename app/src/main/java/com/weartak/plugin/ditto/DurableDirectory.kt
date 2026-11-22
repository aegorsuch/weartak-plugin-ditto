// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.system.Os
import android.system.OsConstants
import java.io.File

internal fun syncDirectory(directory: File) {
    val descriptor = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) { "Invalid storage directory" }
        Os.fsync(descriptor)
    } finally {
        Os.close(descriptor)
    }
}
