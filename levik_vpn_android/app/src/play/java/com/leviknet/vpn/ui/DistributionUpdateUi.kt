package com.leviknet.vpn.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.leviknet.vpn.MainActivity
import com.leviknet.vpn.R
import com.leviknet.vpn.core.update.AppUpdateDto
import com.leviknet.vpn.core.update.UpdateState

@Composable
@Suppress("UNUSED_PARAMETER")
internal fun DistributionUpdateSettingsItem(onCheckForUpdates: () -> Unit) {
    val activity = LocalActivity.current as? MainActivity ?: return
    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = activity::checkForPlayUpdates) {
        Text(stringResource(R.string.play_update_check))
    }
}

@Composable
@Suppress("UNUSED_PARAMETER")
internal fun DistributionUpdateDialog(
    updateState: UpdateState,
    onDownload: (AppUpdateDto) -> Unit,
    onDismiss: () -> Unit,
) = Unit
