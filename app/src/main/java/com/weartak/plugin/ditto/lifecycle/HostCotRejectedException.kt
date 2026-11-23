// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

/** Host CoT refused during validation, before any Ditto store, ledger or writer effect. */
internal class HostCotRejectedException(
    val stage: String,
    cause: Throwable?,
) : IllegalArgumentException("Host CoT rejected before effect: $stage", cause)
