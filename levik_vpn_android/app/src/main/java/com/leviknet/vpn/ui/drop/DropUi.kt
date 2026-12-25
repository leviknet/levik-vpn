package com.leviknet.vpn.ui.drop

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.drop.AndroidDropFolders
import com.leviknet.vpn.core.drop.DropAction
import com.leviknet.vpn.core.drop.DropDevice
import com.leviknet.vpn.core.drop.DropFormat
import com.leviknet.vpn.core.drop.DropPrompt
import com.leviknet.vpn.core.drop.DropState
import com.leviknet.vpn.core.drop.DropTransferView
import com.leviknet.vpn.core.drop.DropUserError
import com.leviknet.vpn.core.drop.LinkStatus
import com.leviknet.vpn.core.drop.SessionPath
import com.leviknet.vpn.core.drop.dropPlatformLabel
import com.leviknet.vpn.ui.LevikGroup
import com.leviknet.vpn.ui.LevikRow
import com.leviknet.vpn.ui.LevikSheet
import com.leviknet.vpn.ui.ProfileDivider
import com.leviknet.vpn.ui.ProfileGroup
import com.leviknet.vpn.ui.ProfileHero
import com.leviknet.vpn.ui.ProfileTone

private const val DROP_STALE_MS = 30_000L

/** LevikDrop page inside the profile screen, docs/levik-drop.md. */
@Composable
internal fun DropCard(state: DropUiState, controller: DropController) {
    val snapshot = state.snapshot
    LaunchedEffect(Unit) {
        val loadedAt = snapshot.loadedAtMs
        if (loadedAt == null || System.currentTimeMillis() - loadedAt >= DROP_STALE_MS) controller.refresh()
    }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        target?.let { deviceId -> controller.send(deviceId, uris, shared = false) }
        target = null
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) controller.setFolder(tree)
    }
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.fillMaxWidth()) {
            val local = snapshot.currentDevice?.takeIf { snapshot.available }
            val repeated = snapshot.devices.distinctBy { it.label.name }.size < snapshot.devices.size
            ProfileHero(
                icon = R.drawable.lv_send,
                title = stringResource(R.string.ui_transfer_files),
                subtitle = listOfNotNull(
                    local?.let { stringResource(R.string.drop_this_device, it.text) },
                    when {
                        repeated -> stringResource(R.string.drop_check_tag)
                        local == null && snapshot.devices.isNotEmpty() -> stringResource(R.string.transfer_pick_device)
                        else -> null
                    },
                ).joinToString("\n"),
            )
            IconButton(onClick = controller::refresh, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.drop_refresh))
            }
        }
        state.message?.let { message ->
            Row(
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    dropMessage(message, snapshot.maxFiles),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = controller::dismissMessage) { Text(stringResource(R.string.close)) }
            }
        }
        when {
            snapshot.loadedAtMs == null && snapshot.error == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                DropNote(stringResource(R.string.drop_loading))
            }
            snapshot.loadedAtMs == null -> DropNote(dropMessage(DropMessage.Api(snapshot.error.orEmpty()), snapshot.maxFiles))
            !snapshot.available -> DropNote(stringResource(R.string.drop_unavailable))
            snapshot.devices.isEmpty() -> DropNote(stringResource(R.string.drop_no_devices))
            else -> LevikGroup {
                snapshot.devices.forEachIndexed { index, device ->
                    if (index > 0) ProfileDivider()
                    DropDeviceRow(
                        device = device,
                        sending = state.sendingTo == device.deviceId,
                        enabled = state.sendingTo == null,
                        onSend = {
                            target = device.deviceId
                            picker.launch(arrayOf("*/*"))
                        },
                    )
                }
            }
        }
        if (snapshot.available) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painterResource(R.drawable.lv_lock_keyhole), null,
                    Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DropNote(stringResource(R.string.drop_caption, snapshot.maxFiles, DropFormat.bytes(context, snapshot.maxBytes)))
                    snapshot.quota?.let { quota ->
                        DropNote(stringResource(R.string.drop_quota, DropFormat.bytes(context, quota.usedBytes), DropFormat.bytes(context, quota.limitBytes)))
                    }
                }
            }
        }
        if (snapshot.transfers.isNotEmpty()) {
            ProfileGroup(R.string.drop_history) {
                snapshot.transfers.forEachIndexed { index, transfer ->
                    if (index > 0) ProfileDivider()
                    DropTransferRow(transfer, controller)
                }
            }
        }
        if (snapshot.available) {
            DropFolderRow(
                folder = snapshot.folder,
                onChange = { folderPicker.launch(null) },
                onReset = { controller.setFolder(null) },
            )
        }
    }
}

@Composable
private fun DropNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DropDeviceRow(
    device: DropDevice,
    sending: Boolean,
    enabled: Boolean,
    shared: Boolean = false,
    onSend: () -> Unit,
) {
    // The engine negotiates the relay slot; independent LAN transfers can run concurrently.
    val ready = device.ready && device.supported
    val status = when {
        sending -> stringResource(R.string.drop_sending)
        !device.supported -> stringResource(R.string.drop_device_update)
        device.ready -> stringResource(R.string.drop_device_ready)
        device.platform == "android" -> stringResource(R.string.drop_device_phone_offline)
        else -> stringResource(R.string.drop_device_offline)
    }
    val tint = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val icon = when (device.platform) {
        "android" -> R.drawable.lv_smartphone
        "macos", "linux" -> R.drawable.lv_laptop
        else -> R.drawable.lv_monitor_smartphone
    }
    val label = stringResource(R.string.drop_send_to, device.label.text)
    // Files supplied by Android's share sheet are already selected. Keep a distinct send action.
    val action = if (shared) Modifier else Modifier.clickable(
        enabled = enabled && ready, role = Role.Button, onClickLabel = label, onClick = onSend,
    )
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .then(action)
            .heightIn(min = 65.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(35.dp).background(tint.copy(alpha = .13f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(device.label.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    device.label.tag,
                    modifier = Modifier.background(tint.copy(alpha = .1f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tint,
                )
            }
            val platform = dropPlatformLabel(device.platform)
            DropNote(if (device.label.name == platform) status else "$platform · $status")
        }
        when {
            sending -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            shared -> TextButton(
                enabled = enabled && ready, onClick = onSend,
                modifier = Modifier.semantics { contentDescription = label },
            ) {
                Text(stringResource(R.string.drop_send))
            }
            enabled && ready -> {
                Spacer(Modifier.size(7.dp).background(ProfileTone.TEAL.color(), CircleShape))
                Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp),
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** "Downloads/Levik", "Folder “Documents”" or a call to pick one. */
@Composable
internal fun folderLabel(folder: String?): String {
    if (folder == null) return stringResource(R.string.drop_folder_none)
    if (folder == AndroidDropFolders.DOWNLOADS) return stringResource(R.string.drop_folder_downloads)
    val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(folder)) }.getOrNull().orEmpty()
    val name = id.substringAfter(':').substringAfterLast('/').ifEmpty { id }
    return stringResource(R.string.drop_folder_picked, name)
}

@Composable
private fun DropFolderRow(folder: String?, onChange: () -> Unit, onReset: () -> Unit) {
    LevikGroup {
        LevikRow(
            R.drawable.lv_download,
            stringResource(R.string.transfer_received_files),
            onClick = onChange,
            subtitle = folderLabel(folder),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (folder != null && folder != AndroidDropFolders.DOWNLOADS && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            ProfileDivider()
            TextButton(onClick = onReset, modifier = Modifier.align(Alignment.End).padding(end = 8.dp)) {
                Text(stringResource(R.string.drop_folder_reset))
            }
        }
    }
}

@Composable
private fun DropTransferRow(transfer: DropTransferView, controller: DropController) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val files = transfer.files
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val tint = if (transfer.sender) ProfileTone.VIOLET.color() else ProfileTone.TEAL.color()
            Box(
                Modifier.size(35.dp).background(tint.copy(alpha = .13f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.lv_file_text), null, Modifier.size(20.dp), tint)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    if (!files.isNullOrEmpty() && files.size <= 3) files.joinToString(", ") { it.name }
                    else DropFormat.fileCount(context, transfer.fileCount),
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                DropNote(stringResource(if (transfer.sender) R.string.drop_to else R.string.drop_from, transfer.peerName))
            }
            Text(DropFormat.bytes(context, transfer.totalBytes), style = MaterialTheme.typography.labelLarge)
        }
        if (transfer.state.open) {
            LinearProgressIndicator(
                progress = { if (transfer.totalBytes > 0) (transfer.doneBytes.toFloat() / transfer.totalBytes).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            )
            val done = DropFormat.bytes(context, transfer.doneBytes)
            val total = DropFormat.bytes(context, transfer.totalBytes)
            Text(
                transfer.bytesPerSecond?.let { stringResource(R.string.drop_progress_rate, done, total, DropFormat.bytes(context, it)) }
                    ?: stringResource(R.string.drop_progress_line, done, total),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            dropStatus(transfer),
            style = MaterialTheme.typography.bodySmall,
            color = when (transfer.state) {
                DropState.FAILED -> MaterialTheme.colorScheme.error
                DropState.DONE -> ProfileTone.TEAL.color()
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (transfer.state.open && transfer.prompt == null) {
            transfer.verificationCode?.let { code ->
                Text(stringResource(R.string.drop_code_description, code), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.drop_code_available_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val prompt = transfer.prompt
            if (prompt != null) {
                Button(onClick = { controller.reopen(transfer.id, prompt.code) }, shape = RoundedCornerShape(12.dp)) {
                    Text(stringResource(if (prompt.kind == DropPrompt.Kind.OFFER) R.string.drop_status_answer else R.string.drop_check_code))
                }
            }
            if (transfer.state == DropState.ACTIVE && prompt == null) {
                TextButton(onClick = { controller.control(transfer.id, DropAction.PAUSE) }) { Text(stringResource(R.string.drop_pause)) }
            }
            if (transfer.state == DropState.PAUSED && transfer.link == null) {
                TextButton(onClick = { controller.control(transfer.id, DropAction.RESUME) }) { Text(stringResource(if (transfer.route == "lan" || transfer.reason == "lan") R.string.drop_resume_lan else R.string.drop_resume)) }
            }
            if (transfer.state == DropState.PAUSED && transfer.route != null && transfer.route != "relay" && transfer.fileCount <= 20 && transfer.totalBytes <= 2L * 1024 * 1024 * 1024) {
                TextButton(onClick = { controller.control(transfer.id, DropAction.RELAY) }) { Text(stringResource(R.string.drop_resume_relay)) }
            }
            if (transfer.state.open) {
                TextButton(onClick = { controller.control(transfer.id, DropAction.CANCEL) }) { Text(stringResource(R.string.drop_cancel)) }
            }
            if (!transfer.sender && transfer.saved && transfer.folder == AndroidDropFolders.DOWNLOADS) {
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }) { Text(stringResource(R.string.drop_show)) }
            }
        }
    }
}

@Composable
private fun failure(reason: String?): String = stringResource(
    when (reason) {
        "source_changed" -> R.string.drop_failure_source_changed
        "integrity" -> R.string.drop_failure_integrity
        "storage_full" -> R.string.drop_failure_storage_full
        "storage_error" -> R.string.drop_failure_storage_error
        "source_unreadable" -> R.string.drop_failure_source_unreadable
        "protocol" -> R.string.drop_failure_protocol
        "key_rejected" -> R.string.drop_failure_key_rejected
        else -> R.string.drop_failure_other
    },
)

/** One line under the transfer, the same as the desktop apps show. */
@Composable
internal fun dropStatus(transfer: DropTransferView): String {
    val peer = transfer.peerName
    return when (transfer.state) {
        DropState.OFFERED -> when {
            transfer.prompt?.kind == DropPrompt.Kind.OFFER && transfer.route != null -> stringResource(if (transfer.path == SessionPath.LAN) R.string.drop_route_lan else R.string.drop_route_relay)
            transfer.route != null && transfer.path == null -> stringResource(R.string.drop_route_checking)
            transfer.sender && transfer.prompt?.kind == DropPrompt.Kind.CONFIRM -> stringResource(R.string.drop_status_check_code)
            transfer.sender && transfer.link == LinkStatus.SESSION -> stringResource(R.string.drop_status_waiting_accept, peer)
            transfer.sender -> stringResource(R.string.drop_status_waiting_peer, peer)
            transfer.prompt != null -> stringResource(R.string.drop_status_answer)
            else -> stringResource(R.string.drop_status_manifest)
        }
        DropState.ACTIVE -> when {
            transfer.prompt?.kind == DropPrompt.Kind.CONFIRM -> stringResource(R.string.drop_status_check_code)
            transfer.link != LinkStatus.SESSION && transfer.peerPlatform == "android" -> stringResource(R.string.drop_status_waiting_phone, peer)
            transfer.link != LinkStatus.SESSION -> stringResource(R.string.drop_status_waiting_resume, peer)
            transfer.path == SessionPath.LAN -> stringResource(R.string.drop_status_lan)
            else -> stringResource(R.string.drop_status_relay)
        }
        DropState.PAUSED -> stringResource(when (transfer.reason) { "lan" -> R.string.drop_paused_lan; "quota" -> R.string.drop_status_paused_quota; else -> R.string.drop_status_paused })
        DropState.DONE -> stringResource(if (transfer.sender) R.string.drop_status_delivered else R.string.drop_status_received)
        DropState.DECLINED -> if (transfer.sender) stringResource(R.string.drop_status_declined_by_peer, peer) else stringResource(R.string.drop_status_declined_self)
        DropState.CANCELLED -> stringResource(if (transfer.reason == "device_revoked") R.string.drop_status_cancelled_revoked else R.string.drop_status_cancelled)
        DropState.FAILED -> stringResource(R.string.drop_status_failed, failure(transfer.reason))
        DropState.EXPIRED -> stringResource(R.string.drop_status_expired)
    }
}

@Composable
private fun dropMessage(message: DropMessage, maxFiles: Int): String {
    return when (message) {
        is DropMessage.User -> when (message.kind) {
            DropUserError.Kind.SIGNED_OUT -> stringResource(R.string.drop_error_signed_out)
            DropUserError.Kind.BUSY -> stringResource(R.string.drop_error_busy)
            DropUserError.Kind.NOTHING -> stringResource(R.string.drop_error_nothing)
            DropUserError.Kind.TOO_MANY_FILES -> stringResource(R.string.drop_error_too_many, maxFiles)
            DropUserError.Kind.TOO_LARGE -> stringResource(R.string.drop_error_too_large)
            DropUserError.Kind.UNREADABLE -> message.detail?.let { stringResource(R.string.drop_error_unreadable, it) }
                ?: stringResource(R.string.drop_error_unreadable_any)
            DropUserError.Kind.NOT_A_FILE -> stringResource(R.string.drop_error_not_a_file, message.detail.orEmpty())
            DropUserError.Kind.BAD_RESPONSE -> stringResource(R.string.drop_error_bad_response)
            DropUserError.Kind.STALE -> stringResource(R.string.drop_error_stale)
            DropUserError.Kind.NO_FOLDER -> stringResource(R.string.drop_error_no_folder)
        }
        is DropMessage.Api -> stringResource(
            when (message.code) {
                "subscription_required" -> R.string.drop_error_subscription
                "device_not_ready" -> R.string.drop_error_not_ready
                "device_busy" -> R.string.drop_error_device_busy
                "upgrade_required" -> R.string.drop_upgrade_required
                "relay_limits", "lan_required" -> R.string.drop_relay_limits
                "quota_exceeded" -> R.string.drop_error_quota
                "device_not_found" -> R.string.drop_error_device_gone
                "drop_unavailable" -> R.string.drop_unavailable
                "rate_limited" -> R.string.drop_error_rate_limited
                "unauthorized" -> R.string.drop_error_signed_out
                "network" -> R.string.drop_error_network
                else -> R.string.drop_error_other
            },
        )
    }
}

/**
 * Dialogs that may come up on any screen: a folder for Android 9 and older and
 * files shared from another app. Offers and codes are in [DropDock].
 */
@Composable
internal fun DropDialogs(state: DropUiState, controller: DropController, signedIn: Boolean) {
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) controller.setFolder(tree) else controller.cancelFolder()
    }
    LaunchedEffect(state.folderFor) {
        if (state.folderFor != null) folderPicker.launch(null)
    }
    if (state.shared.isNotEmpty()) {
        DropShareDialog(state, controller, signedIn)
    }
}

@Composable
private fun DropShareDialog(state: DropUiState, controller: DropController, signedIn: Boolean) {
    val context = LocalContext.current
    val snapshot = state.snapshot
    LevikSheet(onDismiss = controller::dismissShared) {
        Text(stringResource(R.string.drop_share_title, DropFormat.fileCount(context, state.shared.size)),
            style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                !signedIn -> DropNote(stringResource(R.string.drop_share_signed_out))
                snapshot.loadedAtMs == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    DropNote(stringResource(R.string.drop_loading))
                }
                !snapshot.available -> DropNote(stringResource(R.string.drop_unavailable))
                snapshot.devices.isEmpty() -> DropNote(stringResource(R.string.drop_no_devices))
                else -> {
                    DropNote(stringResource(R.string.drop_share_body))
                    snapshot.devices.forEach { device ->
                        DropDeviceRow(
                            device = device,
                            sending = state.sendingTo == device.deviceId,
                            enabled = state.sendingTo == null,
                            shared = true,
                            onSend = { controller.send(device.deviceId, state.shared, shared = true) },
                        )
                    }
                }
            }
            state.message?.let { message ->
                Text(dropMessage(message, snapshot.maxFiles), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        TextButton(onClick = controller::dismissShared, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.close))
        }
    }
}
