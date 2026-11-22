// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * Host-launched, UI-less entry for the single automatic mesh-permission prompt. The host must
 * start it only from a resumed foreground screen while Ditto mesh is enabled and the status extra
 * reports [MeshPermissionStatus.MISSING]. Android's own dialog remains the only consent surface;
 * duplicate or repeated launches finish without prompting.
 */
class MeshPermissionActivity : Activity() {
    private val status by lazy { MeshPermissionStatus.forApp(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean(IN_FLIGHT) == true) {
            inFlight = true
            return
        }
        val prompt = status.claimAutomaticPrompt()
        if (prompt !is MeshPermissionStatus.AutomaticPrompt.Show) {
            complete()
            return
        }
        inFlight = true
        try {
            requestPermissions(prompt.permissions.toTypedArray(), REQUEST_CODE)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Mesh permission prompt unavailable: ${error.javaClass.simpleName}")
            status.releaseAutomaticPrompt()
            complete()
        }
    }

    @Deprecated("Android permission result callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE) complete()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(IN_FLIGHT, inFlight)
        super.onSaveInstanceState(outState)
    }

    private var inFlight = false

    /** Optional result for startActivityForResult callers; status also notifies the host. */
    private fun complete() {
        inFlight = false
        val value = status.current()
        status.changed()
        setResult(
            if (value == MeshPermissionStatus.GRANTED) RESULT_OK else RESULT_CANCELED,
            Intent().apply { if (value != null) putExtra(MeshPermissionStatus.KEY, value) },
        )
        finish()
    }

    private companion object {
        const val TAG = "DittoMeshPermissions"
        const val REQUEST_CODE = 103
        const val IN_FLIGHT = "inFlight"
    }
}
