// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto.group

import android.os.Bundle
import com.weartak.plugin.sdk.model.SettingsApplyMode
import com.weartak.plugin.sdk.model.SettingsApplyResultParcel
import com.weartak.plugin.sdk.model.SettingsFieldParcel
import com.weartak.plugin.sdk.model.SettingsFieldTypes
import com.weartak.plugin.sdk.model.SettingsOptionParcel
import com.weartak.plugin.sdk.model.SettingsSchemaParcel
import com.weartak.plugin.sdk.model.SettingsValidationErrorParcel
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.sdk.validation.SettingsApplyValidator

internal class GroupSettings(
    private val groups: PrivateGroups,
    private val forwarding: CotForwardingSetting,
) {
    fun schema(): SettingsSchemaParcel = SettingsSchemaParcel(
        title = "Ditto group",
        fields = listOf(SettingsFieldParcel(
            fieldId = GROUP_FIELD,
            label = "Active group",
            fieldType = SettingsFieldTypes.SELECT,
            options = groups.options().map { SettingsOptionParcel(it.id, it.label) },
            required = true,
            defaultValueLiteral = COMMUNITY,
            helpText = "Local selection only; Ditto is unavailable.",
        ), SettingsFieldParcel(
            fieldId = FORWARD_FIELD,
            label = "Send chat, alerts and markers via Ditto",
            fieldType = SettingsFieldTypes.TOGGLE,
            defaultValueLiteral = CotForwardingSetting.DEFAULT.toString(),
            helpText = "Ditto power and consent are controlled separately by WearTAK.",
        )),
    )

    fun values(): Bundle = Bundle().apply {
        putString(GROUP_FIELD, groups.selected())
        putBoolean(FORWARD_FIELD, forwarding.enabled())
    }

    fun apply(incoming: Bundle?, mode: Int): SettingsApplyResultParcel {
        if (mode !in setOf(SettingsApplyMode.PARTIAL_PATCH, SettingsApplyMode.FULL_REPLACEMENT)) {
            return failure(mode, "INVALID_MODE", "Unsupported settings mode")
        }
        val previous = values()
        val result = SettingsApplyValidator.mergeSettings(schema(), previous, incoming, applyMode = mode)
        if (result is ContractValidationResult.Err) {
            return failure(mode, "INVALID_SETTINGS", "Invalid Ditto settings")
        }
        result as ContractValidationResult.Ok
        val selected = result.value.values.getString(GROUP_FIELD)
            ?: return failure(mode, "INVALID_SETTINGS", "Invalid group selection")
        val forward = result.value.values.getBoolean(FORWARD_FIELD, CotForwardingSetting.DEFAULT)
        val previousForward = previous.getBoolean(FORWARD_FIELD)
        if (forward != previousForward && !forwarding.setEnabled(forward)) {
            return failure(mode, "SETTINGS_STORAGE_UNAVAILABLE", "Ditto routing setting unavailable", FORWARD_FIELD)
        }
        try {
            groups.select(selected)
        } catch (error: Throwable) {
            // A failed rollback leaves the forwarding store poisoned, so later reads fail closed.
            if (forward != previousForward) {
                val restored = try {
                    forwarding.setEnabled(previousForward)
                } catch (rollback: Exception) {
                    error.addSuppressed(rollback)
                    null
                }
                if (restored == false) error.addSuppressed(IllegalStateException("Ditto routing rollback not saved"))
            }
            throw error
        }
        return SettingsApplyResultParcel(
            success = true,
            applyMode = mode,
            values = values(),
            anyValueChanged = selected != previous.getString(GROUP_FIELD) || forward != previousForward,
        )
    }

    companion object {
        const val GROUP_FIELD = "activeGroup"

        /** Core's `PluginCotEgress.SETTING_FORWARD_OUTBOUND_COT`; gates Core's Ditto chat, alert and marker routes. */
        const val FORWARD_FIELD = "forwardOutboundCot"

        fun failure(mode: Int, code: String, message: String, fieldId: String = GROUP_FIELD) =
            SettingsApplyResultParcel(
                success = false,
                applyMode = mode,
                errors = listOf(SettingsValidationErrorParcel(fieldId = fieldId, code = code, message = message)),
            )
    }
}
