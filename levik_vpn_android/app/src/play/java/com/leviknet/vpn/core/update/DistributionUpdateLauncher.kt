package com.leviknet.vpn.core.update

import android.app.Activity
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.Lifecycle
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.leviknet.vpn.R

internal class DistributionUpdateLauncher(
    private val activity: ComponentActivity,
    private val launcher: ActivityResultLauncher<IntentSenderRequest>,
) {
    private val updates = AppUpdateManagerFactory.create(activity)
    private val options = AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build()
    private var checking = false
    private var running = false
    private var manualCheck = false

    fun check(manual: Boolean) {
        if (running) return
        manualCheck = manualCheck || manual
        if (checking) return
        checking = true
        updates.appUpdateInfo.addOnCompleteListener { task ->
            checking = false
            val requested = manualCheck
            manualCheck = false
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || running) {
                return@addOnCompleteListener
            }
            if (!task.isSuccessful) {
                if (requested) toast(R.string.play_update_unavailable)
                return@addOnCompleteListener
            }
            val info = task.result
            when (info.updateAvailability()) {
                UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
                    start { updates.startUpdateFlowForResult(info, launcher, options) }
                UpdateAvailability.UPDATE_AVAILABLE -> if (requested) {
                    if (info.isUpdateTypeAllowed(options)) {
                        start { updates.startUpdateFlowForResult(info, launcher, options) }
                    } else toast(R.string.play_update_unavailable)
                }
                UpdateAvailability.UPDATE_NOT_AVAILABLE -> if (requested) toast(R.string.play_update_current)
                else -> if (requested) toast(R.string.play_update_unavailable)
            }
        }
    }

    fun onResult(resultCode: Int) {
        running = false
        if (resultCode != Activity.RESULT_OK && resultCode != Activity.RESULT_CANCELED) {
            toast(R.string.play_update_unavailable)
        }
    }

    private fun start(launch: () -> Boolean) {
        running = runCatching(launch).getOrDefault(false)
        if (!running) toast(R.string.play_update_unavailable)
    }

    private fun toast(message: Int) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
