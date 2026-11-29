package com.leviknet.vpn.core.update

import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest

@Suppress("UNUSED_PARAMETER")
internal class DistributionUpdateLauncher(
    activity: ComponentActivity,
    launcher: ActivityResultLauncher<IntentSenderRequest>,
) {
    fun check(manual: Boolean) = Unit
    fun onResult(resultCode: Int) = Unit
}
