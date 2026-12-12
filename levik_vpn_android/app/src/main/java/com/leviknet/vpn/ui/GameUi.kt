package com.leviknet.vpn.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.vpn.GameRuntimeStatus
import com.leviknet.vpn.vpn.GameServerConfig
import kotlin.math.roundToInt

/** Games and the exit for Levik Game; [status] is the live sidecar status while Game is connected. */
@Composable
internal fun GameSettingsDialog(
    config: GameServerConfig,
    carrier: String?,
    selectedCount: Int,
    exitId: String?,
    status: GameRuntimeStatus?,
    onSelectApps: () -> Unit,
    onExitSelected: (String?) -> Unit,
    onServers: () -> Unit,
    onDismiss: () -> Unit,
) {
    // A node with no link of its own is never an exit; disabled nodes are already gone from the routes.
    val exits = config.nodes.filter { node ->
        node.state != "disabled" && config.routes.any { it.nodeId == node.nodeId }
    }
    val selectedExit = exitId?.takeIf { id -> exits.any { it.nodeId == id } }
    var choosingExit by rememberSaveable { mutableStateOf(false) }
    ProfilePageDialog(R.string.game_title, onDismiss) {
        ProfileHero(
            R.drawable.lv_gamepad_2,
            stringResource(R.string.pd_game_mode),
            stringResource(R.string.pd_game_hint),
            tone = ProfileTone.VIOLET,
        )
        if (status != null) GameStatusText(status)
        LevikGroup {
            ProfileRow(R.drawable.lv_gamepad_2, R.string.pd_game_choose, onSelectApps, ProfileTone.VIOLET,
                value = selectedCount.toString())
            ProfileDivider()
            ProfileRow(R.drawable.lv_network, R.string.game_exit_title, { choosingExit = true }, ProfileTone.BLUE,
                value = exits.firstOrNull { it.nodeId == selectedExit }?.name ?: stringResource(R.string.pd_game_auto))
        }
        ProfileNote(R.drawable.lv_activity, R.string.pd_game_auto_hint)
        Text(stringResource(R.string.pd_game_how), Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.pd_game_paths), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = when {
                config.only -> stringResource(R.string.game_other_traffic_direct)
                carrier != null -> stringResource(R.string.game_other_traffic_carrier, carrier)
                else -> stringResource(R.string.game_other_traffic_fastest)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ProfileAction(R.string.pd_game_servers, onServers)
    }
    if (choosingExit) {
        LevikSheet(onDismiss = { choosingExit = false }) {
            LevikHeader(stringResource(R.string.game_exit_title), onBack = { choosingExit = false })
            LevikGroup {
                Column(Modifier.selectableGroup()) {
                    GameExitOption(
                        label = stringResource(R.string.game_exit_auto),
                        selected = selectedExit == null,
                        onClick = {
                            onExitSelected(null)
                            choosingExit = false
                        },
                    )
                    exits.forEach { node ->
                        val name = listOfNotNull(node.name, node.city?.takeIf(String::isNotBlank)).joinToString(" · ")
                        ProfileDivider()
                        GameExitOption(
                            label = if (node.state == "draining") stringResource(R.string.game_exit_draining, name) else name,
                            selected = selectedExit == node.nodeId,
                            onClick = {
                                onExitSelected(node.nodeId)
                                choosingExit = false
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GameExitOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(MaterialTheme.shapes.medium)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(14.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** One line on how Levik Game carries the games right now. */
@Composable
internal fun GameStatusText(status: GameRuntimeStatus, modifier: Modifier = Modifier) {
    val exit = status.exitName?.takeIf(String::isNotBlank)
    val latency = status.latencyMs?.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
    val text = when {
        status.auth == "invalid" -> stringResource(R.string.game_auth_invalid)
        status.auth == "limit" -> stringResource(R.string.game_auth_limit)
        exit == null || latency == null || status.state == "unavailable" -> stringResource(R.string.game_status_searching)
        status.state == "protected" -> stringResource(R.string.game_status_protected, exit, latency)
        else -> stringResource(R.string.game_status_single, exit, latency)
    }
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        color = if (status.auth == "invalid" || status.auth == "limit") {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        },
    )
}
