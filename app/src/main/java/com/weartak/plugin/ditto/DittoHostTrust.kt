// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context

internal class DittoHostTrust(
    private val wear: CommunityHostTrust,
    private val tracker: TrackerHostTrust,
) {
    constructor(context: Context) : this(
        CommunityHostTrust(context.packageManager),
        TrackerHostTrust(context),
    )

    fun matches(uid: Int): Boolean =
        wear.matches(uid, "com.aitech.weartak_civ") || tracker.matches(uid)
}
