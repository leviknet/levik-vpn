package com.leviknet.vpn.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.platform.IssuedCommand
import com.leviknet.vpn.core.platform.RemoteCommand
import com.leviknet.vpn.core.platform.RemoteCommandState
import com.leviknet.vpn.core.platform.RemoteCommands
import com.leviknet.vpn.core.platform.RemoteDevice
import com.leviknet.vpn.core.platform.RemotePlatform
import com.leviknet.vpn.core.platform.RemoteSnapshot

private const val REMOTE_STALE_MS = 60_000L

/** "My devices" in the profile: the account's other apps and their remote, docs/app-platform.md "Remote". */
@Composable
internal fun RemoteDevicesCard(
    remote: RemoteSnapshot,
    loading: Boolean,
    failed: Boolean,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
) {
    LaunchedEffect(Unit) {
        val loadedAt = remote.loadedAtMs
        if (loadedAt == null || System.currentTimeMillis() - loadedAt >= REMOTE_STALE_MS) onRefresh()
    }
    val others = remote.devices.filterNot(RemoteDevice::current)
    remote.devices.firstOrNull { it.current }?.let { current ->
        ProfileGroup(R.string.pd_current_device) {
            RemoteDeviceRow(current, onOpen)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.pd_other_devices),
                Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            IconButton(onClick = onRefresh, enabled = !loading) {
                if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(
                    painterResource(R.drawable.lv_refresh_cw),
                    stringResource(R.string.remote_devices_refresh),
                    Modifier.size(20.dp),
                )
            }
        }
        LevikGroup {
            when {
                remote.loadedAtMs == null && loading -> RemoteNote(R.string.remote_devices_loading)
                remote.loadedAtMs == null && failed -> RemoteNote(R.string.remote_devices_error)
                others.isEmpty() -> RemoteNote(R.string.remote_devices_empty)
                else -> others.forEachIndexed { index, device ->
                    if (index > 0) ProfileDivider()
                    RemoteDeviceRow(device, onOpen)
                }
            }
        }
    }
    ProfileNote(R.drawable.lv_info, R.string.remote_devices_caption)
}

@Composable
private fun RemoteNote(@StringRes text: Int) {
    Text(stringResource(text), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@DrawableRes
private fun RemotePlatform.icon(): Int = when (this) {
    RemotePlatform.ANDROID -> R.drawable.lv_smartphone
    RemotePlatform.MACOS -> R.drawable.lv_laptop
    RemotePlatform.WINDOWS, RemotePlatform.LINUX -> R.drawable.lv_monitor_smartphone
}

@Composable
private fun RemoteDeviceRow(device: RemoteDevice, onOpen: (String) -> Unit) {
    val clickable = device.remote && !device.current
    val label = stringResource(R.string.remote_open_for, device.name)
    val color = if (device.platform == RemotePlatform.WINDOWS) ProfileTone.NEUTRAL.color() else ProfileTone.BLUE.color()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(MaterialTheme.shapes.medium)
            .then(if (clickable) Modifier.clickable(role = Role.Button, onClickLabel = label) { onOpen(device.deviceId) }
                else Modifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).background(color.copy(alpha = 0.13f), MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(device.platform.icon()), null, Modifier.size(20.dp), tint = color)
        }
        Column(Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.titleMedium)
            val meta = device.appVersion?.let { stringResource(R.string.remote_device_meta, device.platform.label(), it) }
                ?: device.platform.label()
            Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                presence(device), style = MaterialTheme.typography.bodySmall,
                color = if (device.online) ProfileTone.TEAL.color() else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!device.remote && !device.current) {
                Text(stringResource(R.string.remote_update_app), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (device.online) Box(Modifier.size(7.dp).background(ProfileTone.TEAL.color(), CircleShape))
        if (clickable) Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun presence(device: RemoteDevice): String = when {
    !device.online -> stringResource(R.string.remote_offline)
    !device.vpnConnected -> stringResource(R.string.remote_online_vpn_off)
    device.country != null -> stringResource(R.string.remote_online_vpn_on_country, device.country)
    else -> stringResource(R.string.remote_online_vpn_on)
}

private fun RemotePlatform.label(): String = when (this) {
    RemotePlatform.ANDROID -> "Android"
    RemotePlatform.WINDOWS -> "Windows"
    RemotePlatform.MACOS -> "macOS"
    RemotePlatform.LINUX -> "Linux"
}

@StringRes
private fun RemoteCommand.label(): Int = when (this) {
    RemoteCommand.CONNECT -> R.string.remote_command_connect
    RemoteCommand.AUTO_SERVER -> R.string.remote_command_auto_server
    RemoteCommand.REFRESH_PROFILE -> R.string.remote_command_refresh_profile
    RemoteCommand.CHECK_UPDATE -> R.string.remote_command_check_update
    RemoteCommand.COLLECT_DIAGNOSTICS -> R.string.remote_command_collect_diagnostics
}

/** The remote for one app: five commands, and never a disconnect. */
@Composable
internal fun RemoteControlDialog(
    device: RemoteDevice,
    latest: IssuedCommand?,
    note: String?,
    sending: RemoteCommand?,
    error: RemoteSendError?,
    onSend: (RemoteCommand) -> Unit,
    onOpenNote: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val waiting = latest != null && !latest.state.final
    val enabled = sending == null && !waiting
    val control: @Composable (RemoteCommand) -> Unit = { command ->
        val icon = when (command) {
            RemoteCommand.CONNECT -> R.drawable.lv_power
            RemoteCommand.AUTO_SERVER -> R.drawable.lv_globe
            RemoteCommand.REFRESH_PROFILE -> R.drawable.lv_refresh_cw
            RemoteCommand.CHECK_UPDATE -> R.drawable.lv_download
            RemoteCommand.COLLECT_DIAGNOSTICS -> R.drawable.lv_activity
        }
        val tone = when (command) {
            RemoteCommand.CONNECT -> ProfileTone.BLUE
            RemoteCommand.COLLECT_DIAGNOSTICS -> ProfileTone.TEAL
            else -> ProfileTone.NEUTRAL
        }
        LevikRow(
            icon,
            stringResource(if (sending == command) R.string.remote_sending else command.label()),
            onClick = { onSend(command) },
            tint = tone.color(),
            enabled = enabled,
        )
    }
    ProfilePageDialog(R.string.pd_remote, onDismiss) {
        ProfileHero(device.platform.icon(), device.name, "${device.platform.label()} · ${presence(device)}")
        ProfileGroup(R.string.pd_remote_commands) {
            RemoteCommand.entries.filterNot { it == RemoteCommand.COLLECT_DIAGNOSTICS }.forEachIndexed { index, command ->
                if (index > 0) ProfileDivider()
                control(command)
            }
        }
        ProfileGroup(R.string.pd_remote_diagnostics) {
            control(RemoteCommand.COLLECT_DIAGNOSTICS)
        }
        ProfileNote(R.drawable.lv_lock_keyhole, R.string.pd_remote_report)
        Row(
            Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (waiting) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                status(device, latest, error),
                style = MaterialTheme.typography.bodyMedium,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (note != null && latest != null) {
            ProfileAction(R.string.remote_open_note, { onOpenNote(latest.id) })
        }
    }
}

@Composable
private fun status(device: RemoteDevice, command: IssuedCommand?, error: RemoteSendError?): String {
    if (error != null) {
        return stringResource(
            when (error) {
                RemoteSendError.RATE_LIMITED -> R.string.remote_rate_limited
                RemoteSendError.DEVICE_GONE -> R.string.remote_device_gone
                RemoteSendError.FAILED -> R.string.remote_send_failed
            },
        )
    }
    if (command == null) {
        return stringResource(if (device.platform == RemotePlatform.ANDROID) R.string.remote_idle_phone else R.string.remote_idle_computer)
    }
    val detail = command.detail
    val text = when (command.state) {
        RemoteCommandState.PENDING -> stringResource(
            if (device.platform == RemotePlatform.ANDROID && !device.online) R.string.remote_state_pending_phone else R.string.remote_state_pending,
        )
        RemoteCommandState.DELIVERED -> stringResource(R.string.remote_state_delivered)
        RemoteCommandState.DONE -> when {
            command.command == RemoteCommand.CHECK_UPDATE && detail?.startsWith(RemoteCommands.AVAILABLE_PREFIX) == true ->
                stringResource(R.string.remote_state_update_available, detail.removePrefix(RemoteCommands.AVAILABLE_PREFIX))
            command.command == RemoteCommand.CHECK_UPDATE -> stringResource(R.string.remote_state_up_to_date)
            command.command == RemoteCommand.COLLECT_DIAGNOSTICS -> stringResource(R.string.remote_state_diagnostics_done)
            else -> stringResource(R.string.remote_state_done)
        }
        RemoteCommandState.FAILED -> stringResource(
            if (detail == RemoteCommands.VPN_PERMISSION) R.string.remote_state_vpn_permission else R.string.remote_state_failed,
        )
        RemoteCommandState.UNSUPPORTED -> stringResource(R.string.remote_state_unsupported)
        RemoteCommandState.EXPIRED -> stringResource(R.string.remote_state_expired)
    }
    return stringResource(R.string.remote_status_line, stringResource(command.command.label()), text)
}
