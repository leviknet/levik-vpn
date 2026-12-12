package com.leviknet.vpn.ui.sharing

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import com.leviknet.vpn.R
import com.leviknet.vpn.core.sharing.SharingController
import com.leviknet.vpn.core.sharing.SharingInvitation
import com.leviknet.vpn.core.sharing.SharingNetworks
import com.leviknet.vpn.core.sharing.SharingSnapshot
import com.leviknet.vpn.core.sharing.SharingStateStore
import com.leviknet.vpn.ui.LevikGroup
import com.leviknet.vpn.ui.LevikHeader
import com.leviknet.vpn.ui.LevikRow
import com.leviknet.vpn.ui.ProfileAction
import com.leviknet.vpn.ui.ProfileDivider
import com.leviknet.vpn.ui.ProfileHero
import com.leviknet.vpn.ui.ProfileNote
import com.leviknet.vpn.ui.ProfileTone
import com.leviknet.vpn.ui.activationQrBitmap
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Live system tethering (hotspot/USB) state; false when the OS does not report it. */
@Composable
fun rememberTetheringActive(): Boolean {
    val context = LocalContext.current.applicationContext
    var active by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                active = SharingNetworks.isTethering(intent)
            }
        }
        // Sent by the tethering module, not by our app, so it must be exported. A spoofed
        // broadcast can only toggle the dismissible hint; sharing itself re-validates addresses.
        val sticky = ContextCompat.registerReceiver(
            context, receiver, IntentFilter(SharingNetworks.TETHER_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
        active = SharingNetworks.isTethering(sticky)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return active
}

/** Home banner: shown only while sharing runs or the hotspot is on and VPN is connected. */
@Composable
fun SharingHomeBanner(snapshot: SharingSnapshot, hotspotHint: Boolean, onOpen: () -> Unit, onDismissHint: () -> Unit) {
    val host = snapshot.host
    if (host == null && !hotspotHint) return
    Spacer(Modifier.height(12.dp))
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = if (host == null) 0.dp else 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.lv_radio_tower), contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        when {
                            host == null -> R.string.sharing_hotspot_hint_title
                            host.ready -> R.string.sharing_active_title
                            else -> R.string.sharing_not_ready
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (host == null) stringResource(R.string.sharing_hotspot_hint_body)
                    else stringResource(R.string.sharing_until, time(host.expiresAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (host == null) {
                IconButton(onClick = onDismissHint) {
                    Icon(
                        painterResource(R.drawable.lv_x),
                        contentDescription = stringResource(R.string.sharing_hint_dismiss),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SharingTabs(
    @StringRes first: Int,
    @StringRes second: Int,
    secondSelected: Boolean,
    enabled: Boolean = true,
    onSelect: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(18.dp))
            .selectableGroup().padding(4.dp),
    ) {
        listOf(first, second).forEachIndexed { index, label ->
            val active = secondSelected == (index == 1)
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                    .background(if (active) colors.primaryContainer else Color.Transparent)
                    .selectable(active, enabled, role = Role.Tab) { onSelect(index == 1) }
                    .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(label), style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold,
                    color = if (active) colors.primary else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SharingStep(number: Int, text: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(32.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(number.toString(), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        }
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SharingGuide(recipient: ProxyRecipient, onChoose: (ProxyRecipient) -> Unit) {
    Text(stringResource(R.string.sharing_choose_device), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ProxyRecipient.entries.forEach { choice ->
            FilterChip(selected = recipient == choice, onClick = { onChoose(choice) },
                label = { Text(stringResource(choice.title)) })
        }
    }
    Text(stringResource(R.string.sharing_help), style = MaterialTheme.typography.titleMedium)
    stringArrayResource(recipient.steps).forEachIndexed { index, step -> SharingStep(index + 1, step) }
    Text(stringResource(R.string.sharing_guide_version), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.sharing_restore_title), fontWeight = FontWeight.SemiBold)
    Text(stringResource(R.string.sharing_restore_note))
    Text(stringResource(recipient.restore))
    Text(stringResource(R.string.sharing_troubleshooting), style = MaterialTheme.typography.bodySmall)
}

@Composable
fun SharingGuestScreen(snapshot: SharingSnapshot, onManage: () -> Unit) {
    val context = LocalContext.current
    val guest = snapshot.guest ?: return
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically),
    ) {
        ProfileHero(
            R.drawable.lv_radio_tower, stringResource(R.string.sharing_guest_active, guest.name),
            stringResource(if (guest.connected) R.string.sharing_guest_connected else R.string.sharing_guest_waiting),
            tone = ProfileTone.TEAL,
        )
        snapshot.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(stringResource(R.string.sharing_until, time(guest.expiresAt)), style = MaterialTheme.typography.titleMedium)
        ProfileNote(R.drawable.lv_info, R.string.sharing_guest_limit)
        LevikGroup { LevikRow(R.drawable.lv_message_circle_question_mark, stringResource(R.string.sharing_help), onManage) }
        ProfileAction(R.string.sharing_leave, onClick = { SharingController.disconnectGuest(context) })
    }
}

/** Secrets live only in this dialog/state, never rememberSaveable or a URI log. */
@Composable
fun SharingDialog(
    snapshot: SharingSnapshot,
    ownerConnected: Boolean,
    incomingInvitation: String?,
    onReceive: (String) -> Unit,
    onScan: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var receive by remember { mutableStateOf(!ownerConnected || snapshot.guest != null) }
    var invitation by remember { mutableStateOf(incomingInvitation.orEmpty()) }
    var addresses by remember { mutableStateOf(SharingNetworks.localAddresses()) }
    var address by remember { mutableStateOf(addresses.singleOrNull().orEmpty()) }
    var trusted by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var showProxy by remember { mutableStateOf(true) }
    var recipient by remember { mutableStateOf(ProxyRecipient.ANDROID) }
    var confirmInvite by remember { mutableStateOf<SharingInvitation?>(null) }
    var confirmStop by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var probeRunning by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<Boolean?>(null) }
    val scroll = rememberScrollState()
    LaunchedEffect(receive, snapshot.guest != null, snapshot.host != null, showProxy) { scroll.scrollTo(0) }
    LaunchedEffect(localError, snapshot.error) {
        if (localError != null || snapshot.error != null) scroll.scrollTo(0)
    }
    val invalid = stringResource(R.string.sharing_guest_invalid)
    val actionFailed = stringResource(R.string.sharing_action_failed)
    val noSettings = stringResource(R.string.sharing_open_settings_failed)
    LaunchedEffect(incomingInvitation) {
        if (incomingInvitation != null) { invitation = incomingInvitation; receive = true }
    }
    LaunchedEffect(snapshot.host?.address, snapshot.host?.proxyPort, snapshot.host?.ready) { probeResult = null }

    fun act(action: () -> Unit) {
        localError = null
        SharingStateStore.clearError()
        try { action() } catch (_: Exception) { localError = actionFailed }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp)) {
                LevikHeader(stringResource(R.string.sharing_title), onBack = onDismiss) {
                    IconButton(onClick = { showHelp = true }) {
                        Icon(painterResource(R.drawable.lv_message_circle_question_mark), stringResource(R.string.sharing_help))
                    }
                }
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (snapshot.guest == null && snapshot.host == null) {
                        SharingTabs(R.string.sharing_host_short, R.string.sharing_receive_short,
                            secondSelected = receive, enabled = !snapshot.busy) { receive = it }
                    }
                    (localError ?: snapshot.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (snapshot.busy) Text(stringResource(R.string.sharing_preparing))

                    val guest = snapshot.guest
                    val host = snapshot.host
                    when {
                        guest != null -> {
                            ProfileHero(
                                R.drawable.lv_radio_tower, stringResource(R.string.sharing_guest_active, guest.name),
                                stringResource(if (guest.connected) R.string.sharing_guest_connected else R.string.sharing_guest_waiting),
                                tone = ProfileTone.TEAL,
                            )
                            Text(stringResource(R.string.sharing_until, time(guest.expiresAt)))
                            ProfileNote(R.drawable.lv_info, R.string.sharing_guest_limit)
                            ProfileAction(R.string.sharing_leave, onClick = { act { SharingController.disconnectGuest(context) } })
                        }
                        host != null -> {
                            ProfileHero(
                                R.drawable.lv_radio_tower,
                                stringResource(if (host.ready) R.string.sharing_ready else R.string.sharing_not_ready),
                                stringResource(R.string.sharing_until, time(host.expiresAt)),
                                compact = true, tone = ProfileTone.TEAL,
                            )
                            SharingTabs(R.string.sharing_without_app, R.string.sharing_with_app,
                                secondSelected = !showProxy) { showProxy = !it }
                            if (showProxy) {
                                LevikGroup {
                                    CopyField(stringResource(R.string.sharing_address), host.address)
                                    ProfileDivider()
                                    CopyField(stringResource(R.string.sharing_port), host.proxyPort.toString())
                                }
                                Text(stringResource(R.string.sharing_proxy_note), style = MaterialTheme.typography.bodySmall)
                                Text(stringResource(R.string.sharing_proxy_limit), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedButton(enabled = host.ready && !probeRunning, onClick = {
                                    val checked = host
                                    probeRunning = true
                                    scope.launch {
                                        try {
                                            val result = testProxy(checked.address, checked.proxyPort)
                                            if (SharingStateStore.state.value.host == checked) probeResult = result
                                        } finally { probeRunning = false }
                                    }
                                }) { Text(stringResource(if (probeRunning) R.string.sharing_checking else R.string.sharing_check_proxy)) }
                                probeResult?.let { Text(stringResource(if (it) R.string.sharing_check_ok else R.string.sharing_check_failed)) }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                SharingGuide(recipient) { recipient = it }
                            } else {
                                Text(stringResource(R.string.sharing_invite_title), fontWeight = FontWeight.SemiBold)
                                Text(stringResource(R.string.sharing_invite_note))
                                if (host.ready) {
                                    val qr = remember(host.invitation) { activationQrBitmap(host.invitation, size = 768).asImageBitmap() }
                                    Image(qr, contentDescription = stringResource(R.string.sharing_invite_qr),
                                        modifier = Modifier.align(Alignment.CenterHorizontally).size(248.dp).background(Color.White).padding(8.dp))
                                    OutlinedButton(onClick = { copy(context, host.invitation, sensitive = true) }) { Text(stringResource(R.string.sharing_copy_invite)) }
                                }
                                Text(stringResource(R.string.sharing_invite_secret), style = MaterialTheme.typography.bodySmall)
                            }
                            ProfileAction(R.string.sharing_stop, onClick = { confirmStop = true })
                        }
                        receive -> {
                            ProfileHero(
                                R.drawable.lv_scan_line, stringResource(R.string.transfer_receive_wifi),
                                stringResource(R.string.transfer_receive_hint), tone = ProfileTone.TEAL,
                            )
                            stringArrayResource(R.array.transfer_receive_steps).forEachIndexed { i, step ->
                                SharingStep(i + 1, step)
                            }
                            Button(
                                onClick = onScan, enabled = !snapshot.busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                shape = RoundedCornerShape(19.dp),
                            ) {
                                Icon(painterResource(R.drawable.lv_scan_line), null, Modifier.size(22.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.transfer_scan), fontWeight = FontWeight.SemiBold)
                            }
                            ProfileNote(R.drawable.lv_scan_line, R.string.transfer_scan_hint)
                            OutlinedTextField(
                                value = invitation, onValueChange = { if (it.length <= 2048) invitation = it },
                                modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.sharing_invite_field)) },
                                visualTransformation = PasswordVisualTransformation(), maxLines = 3,
                                shape = MaterialTheme.shapes.medium,
                            )
                            ProfileAction(R.string.sharing_join, enabled = invitation.isNotBlank() && !snapshot.busy, onClick = {
                                localError = null
                                confirmInvite = try { SharingInvitation.parse(invitation) } catch (_: Exception) { localError = invalid; null }
                            })
                            Text(stringResource(R.string.transfer_confirm_hint), style = MaterialTheme.typography.bodyMedium)
                            ProfileNote(R.drawable.lv_info, R.string.sharing_guest_limit)
                        }
                        else -> {
                            ProfileHero(R.drawable.lv_radio_tower, stringResource(R.string.transfer_share_wifi), tone = ProfileTone.TEAL)
                            stringArrayResource(R.array.transfer_host_steps).forEachIndexed { i, step ->
                                SharingStep(i + 1, step)
                            }
                            if (!ownerConnected) Text(stringResource(R.string.sharing_host_requires_vpn), color = MaterialTheme.colorScheme.error)
                            ProfileAction(R.string.transfer_hotspot_settings, onClick = {
                                val opened = runCatching { context.startActivity(Intent("android.settings.TETHER_SETTINGS")); true }.getOrDefault(false)
                                if (!opened && runCatching { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)); true }.getOrDefault(false).not()) localError = noSettings
                            })
                            ProfileNote(R.drawable.lv_clock_3, R.string.transfer_host_duration)
                            LevikGroup {
                                LevikRow(R.drawable.lv_info, stringResource(R.string.transfer_host_manual), { showHelp = true })
                            }
                            OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
                                addresses = SharingNetworks.localAddresses()
                                if (address !in addresses) address = addresses.singleOrNull().orEmpty()
                                trusted = false
                            }) { Text(stringResource(R.string.sharing_refresh)) }
                            if (addresses.isEmpty()) Text(stringResource(R.string.sharing_network_empty)) else {
                                Text(stringResource(R.string.sharing_network_label), fontWeight = FontWeight.SemiBold)
                                LevikGroup(Modifier.selectableGroup()) {
                                    addresses.forEach { candidate ->
                                        Row(
                                            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                                                .selectable(candidate == address, role = Role.RadioButton) {
                                                    address = candidate
                                                    trusted = false
                                                }
                                                .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(candidate, Modifier.weight(1f))
                                            if (candidate == address) Icon(painterResource(R.drawable.lv_check), null,
                                                tint = MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                                Text(stringResource(R.string.sharing_network_note), style = MaterialTheme.typography.bodySmall)
                            }
                            Row(
                                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                                    .toggleable(trusted, role = Role.Checkbox) { trusted = it }
                                    .heightIn(min = 48.dp).padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked = trusted, onCheckedChange = null)
                                Text(stringResource(R.string.sharing_trusted), style = MaterialTheme.typography.bodySmall)
                            }
                            Text(stringResource(R.string.sharing_restart_notice), style = MaterialTheme.typography.bodySmall)
                            ProfileAction(R.string.sharing_start, enabled = ownerConnected && trusted && address in addresses && !snapshot.busy,
                                onClick = { act { SharingController.startHost(context, address) } })
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.sharing_close))
                }
            }
        }
    }
    if (showHelp) AlertDialog(
        onDismissRequest = { showHelp = false },
        title = { Text(stringResource(R.string.sharing_help)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (receive && snapshot.host == null) {
                    Text(stringResource(R.string.sharing_guest_steps))
                    Text(stringResource(R.string.sharing_guest_limit))
                } else {
                    Text(stringResource(R.string.sharing_host_steps))
                    Text(stringResource(R.string.sharing_proxy_limit))
                    SharingGuide(recipient) { recipient = it }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showHelp = false }) { Text(stringResource(R.string.sharing_close)) } },
    )
    confirmInvite?.let { parsed ->
        AlertDialog(onDismissRequest = { confirmInvite = null }, title = { Text(stringResource(R.string.sharing_confirm_join)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(parsed.name)
                Text(stringResource(R.string.sharing_until, time(parsed.expiresAt)))
                Text(stringResource(R.string.sharing_guest_replace))
            } },
            confirmButton = { Button(onClick = { confirmInvite = null; onReceive(invitation.trim()); invitation = "" }) { Text(stringResource(R.string.sharing_join)) } },
            dismissButton = { TextButton(onClick = { confirmInvite = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (confirmStop) AlertDialog(onDismissRequest = { confirmStop = false },
        title = { Text(stringResource(R.string.sharing_stop_confirm)) }, text = { Text(stringResource(R.string.sharing_stop_body)) },
        confirmButton = { Button(onClick = { confirmStop = false; act { SharingController.stopHost(context) } }) { Text(stringResource(R.string.sharing_stop)) } },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun CopyField(label: String, value: String) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.labelMedium); SelectionContainer { Text(value, style = MaterialTheme.typography.titleMedium) } }
        TextButton(onClick = { copy(context, value, sensitive = false) }) { Text(stringResource(R.string.sharing_copy)) }
    }
}

private fun copy(context: Context, value: String, sensitive: Boolean) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("Levik", value)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    clipboard.setPrimaryClip(clip)
}

private fun time(epochMs: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs))

/** Tests the actual configured HTTP CONNECT path, not the app's ordinary network. */
private suspend fun testProxy(address: String, port: Int): Boolean = withContext(Dispatchers.IO) {
    val connection = URL("https://www.gstatic.com/generate_204").openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(address, port))) as HttpURLConnection
    try {
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.responseCode == 204
    } catch (_: Exception) { false } finally { connection.disconnect() }
}
