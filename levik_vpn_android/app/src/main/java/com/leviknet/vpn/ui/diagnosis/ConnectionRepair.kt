package com.leviknet.vpn.ui.diagnosis

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.leviknet.vpn.R
import com.leviknet.vpn.vpn.InternetCheck
import com.leviknet.vpn.vpn.RepairState
import com.leviknet.vpn.vpn.VpnSnapshot
import com.leviknet.vpn.vpn.connectionCheck

enum class RepairAction { START, CANCEL, KEEP }

@Composable
internal fun ConnectionRepair(
    vpn: VpnSnapshot,
    automatic: Boolean,
    onRepair: (RepairAction) -> Unit,
    onServers: () -> Unit,
) {
    val check = vpn.connectionCheck() ?: return
    var confirm by remember(vpn.serverId, vpn.ownerGeneration, check) { mutableStateOf(false) }
    when (vpn.repair) {
        RepairState.TESTING -> {
            Text(stringResource(R.string.repair_testing))
            TextButton(onClick = { onRepair(RepairAction.CANCEL) }) { Text(stringResource(R.string.cancel)) }
            return
        }
        RepairState.RESTORED -> if (check == InternetCheck.VERIFIED) {
            Text(stringResource(R.string.repair_success))
            if (!automatic) TextButton(onClick = { onRepair(RepairAction.KEEP) }) {
                Text(stringResource(R.string.repair_keep))
            }
        }
        RepairState.SAVED -> if (check == InternetCheck.VERIFIED) Text(stringResource(R.string.repair_saved))
        RepairState.UNCONFIRMED -> Text(stringResource(R.string.repair_unconfirmed))
        RepairState.FAILED -> if (check == InternetCheck.BLOCKED) Text(stringResource(R.string.repair_failed))
        RepairState.CANCELLED, RepairState.NO_ALTERNATIVE, null -> Unit
    }
    if (check != InternetCheck.BLOCKED) return
    if (vpn.repair == RepairState.NO_ALTERNATIVE || vpn.hotSwitchServerIds.none { it != vpn.serverId }) {
        Text(stringResource(R.string.repair_no_alternative))
        TextButton(onClick = onServers) { Text(stringResource(R.string.diagnosis_action_mobile_servers)) }
        return
    }
    Button(onClick = { confirm = true }) { Text(stringResource(R.string.repair_try)) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.internet_help)) },
        text = { Text(stringResource(R.string.repair_confirm)) },
        confirmButton = {
            Button(onClick = { confirm = false; onRepair(RepairAction.START) }) {
                Text(stringResource(R.string.repair_try))
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
