package com.leviknet.vpn.ui.growth

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.FamilyMember
import com.leviknet.vpn.core.network.GiftLink
import com.leviknet.vpn.core.network.InvitePreview
import com.leviknet.vpn.ui.activationQrBitmap
import com.leviknet.vpn.ui.LevikGroup
import com.leviknet.vpn.ui.ProfileAction
import com.leviknet.vpn.ui.ProfileDivider
import com.leviknet.vpn.ui.ProfileGroup
import com.leviknet.vpn.ui.ProfileHero
import com.leviknet.vpn.ui.ProfileNote
import com.leviknet.vpn.ui.ProfilePageDialog
import com.leviknet.vpn.ui.ProfileRow
import com.leviknet.vpn.ui.ProfileTone
import com.leviknet.vpn.ui.theme.LevikDimensions
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Asks before anything is accepted: the link alone never changes the account. */
@Composable
internal fun InviteDialog(
    state: InviteUiState,
    onAccept: () -> Unit,
    onSignIn: () -> Unit,
    onRetry: () -> Unit,
    onOpenSubscriptions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val preview = state.preview
    val claimed = state.claimed
    AlertDialog(
        onDismissRequest = { if (!state.claiming) onDismiss() },
        icon = {
            Icon(
                painter = painterResource(R.drawable.lv_gift),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                when {
                    claimed != null -> stringResource(claimedTitle(claimed.kind))
                    preview != null -> stringResource(inviteTitle(preview.kind))
                    else -> stringResource(R.string.invite_title_generic)
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    state.loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(32.dp))
                    }
                    claimed != null -> Text(stringResource(claimedBody(claimed.kind)))
                    preview != null -> InvitePreviewText(preview)
                }
                state.error?.let { code ->
                    Text(
                        stringResource(growthErrorText(code)),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            when {
                claimed != null && claimed.kind != "referral" -> Button(onClick = onOpenSubscriptions) {
                    Text(stringResource(R.string.invite_open_subscriptions))
                }
                claimed != null -> Button(onClick = onDismiss) { Text(stringResource(R.string.invite_done)) }
                state.error == GrowthController.ACCOUNT_REQUIRED -> Button(onClick = onSignIn) {
                    Text(stringResource(R.string.invite_sign_in))
                }
                preview?.status == "active" -> Button(onClick = onAccept, enabled = !state.claiming) {
                    if (state.claiming) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(acceptLabel(preview.kind)))
                    }
                }
                state.error != null && preview == null -> Button(onClick = onRetry) {
                    Text(stringResource(R.string.invite_retry))
                }
                else -> Unit
            }
        },
        dismissButton = {
            if (claimed == null) {
                TextButton(onClick = onDismiss, enabled = !state.claiming) {
                    Text(stringResource(R.string.invite_not_now))
                }
            }
        },
    )
}

@Composable
private fun InvitePreviewText(preview: InvitePreview) {
    val inviter = preview.inviterName ?: stringResource(R.string.invite_someone)
    when (preview.status) {
        "used" -> Text(stringResource(R.string.invite_status_used))
        "expired" -> Text(stringResource(R.string.invite_status_expired))
        else -> when (preview.kind) {
            "family" -> {
                Text(stringResource(R.string.invite_family_body, inviter))
                val seats = preview.seats ?: 0
                val free = (seats - (preview.usedSeats ?: 0)).coerceAtLeast(0)
                Text(
                    stringResource(R.string.invite_family_seats, free, seats),
                    fontWeight = FontWeight.SemiBold,
                )
            }
            "gift" -> Text(
                stringResource(
                    R.string.invite_gift_body,
                    inviter,
                    preview.tariffTitle ?: "Levik VPN",
                    preview.months ?: 1,
                ),
            )
            else -> Text(stringResource(R.string.invite_referral_body, inviter, preview.discountPercent ?: 0))
        }
    }
}

private enum class FamilyPage(@StringRes val title: Int) {
    OVERVIEW(R.string.family_screen_title),
    HELP(R.string.pd_family_help),
    REFERRAL(R.string.friends_title),
    GIFTS(R.string.gifts_title),
}

/** Family, the personal invite link and gifts, opened from the profile. */
@Composable
internal fun FamilyAndFriendsScreen(
    state: FamilyUiState,
    externalPurchasesEnabled: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onCreateInvite: () -> Unit,
    onRemoveMember: (Long) -> Unit,
    onLeave: () -> Unit,
    onShare: (String) -> Unit,
    onOpenPlans: () -> Unit,
    onBuyGift: () -> Unit,
    helpEnabled: Boolean = false,
    onSetHelp: (Boolean) -> Unit = {},
    onSendHelp: (memberId: Long, deviceRef: String, command: String) -> Unit = { _, _, _ -> },
) {
    var confirmRemove by remember { mutableStateOf<FamilyMember?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }
    val context = LocalContext.current

    var requested by rememberSaveable { mutableStateOf(FamilyPage.OVERVIEW) }
    val help = state.help?.takeIf { helpEnabled && state.family?.role == "owner" }
    val referral = state.referral
    val hasGifts = state.gifts.isNotEmpty() || externalPurchasesEnabled
    val page = when {
        requested == FamilyPage.HELP && help == null -> FamilyPage.OVERVIEW
        requested == FamilyPage.REFERRAL && referral == null -> FamilyPage.OVERVIEW
        requested == FamilyPage.GIFTS && !hasGifts -> FamilyPage.OVERVIEW
        else -> requested
    }
    ProfilePageDialog(
        title = page.title,
        onDismiss = {
            if (page == FamilyPage.OVERVIEW) onClose() else requested = FamilyPage.OVERVIEW
        },
        action = {
            IconButton(onClick = onRefresh, enabled = !state.loading) {
                if (state.loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.family_refresh),
                    Modifier.size(20.dp))
            }
        },
        scrollable = false,
    ) {
        androidx.compose.runtime.key(page) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 8.dp, bottom = 26.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (state.loading && state.family == null) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                }
                state.notice?.let { notice -> item { NoticeText(stringResource(noticeText(notice))) } }
                state.error?.let { code -> item { NoticeText(stringResource(growthErrorText(code)), error = true) } }
                when (page) {
                    FamilyPage.OVERVIEW -> {
                        if (state.family != null) {
                            item {
                                FamilyCard(
                                    state = state,
                                    externalPurchasesEnabled = externalPurchasesEnabled,
                                    onCreateInvite = onCreateInvite,
                                    onShare = onShare,
                                    onCopy = { copyLink(context, it) },
                                    onRemove = { confirmRemove = it },
                                    onLeave = { confirmLeave = true },
                                    onOpenPlans = onOpenPlans,
                                    helpEnabled = helpEnabled,
                                    onSetHelp = onSetHelp,
                                )
                            }
                        }
                        if (help != null || referral != null || hasGifts) {
                            item {
                                LevikGroup {
                                    if (help != null) {
                                        ProfileRow(R.drawable.lv_users_round, R.string.pd_family_help,
                                            { requested = FamilyPage.HELP }, ProfileTone.TEAL,
                                            subtitle = stringResource(R.string.pd_family_permission))
                                    }
                                    if (referral != null) {
                                        if (help != null) ProfileDivider()
                                        ProfileRow(R.drawable.lv_gift, R.string.friends_title,
                                            { requested = FamilyPage.REFERRAL }, ProfileTone.GOLD)
                                    }
                                    if (hasGifts) {
                                        if (help != null || referral != null) ProfileDivider()
                                        ProfileRow(R.drawable.lv_layers, R.string.gifts_title,
                                            { requested = FamilyPage.GIFTS }, ProfileTone.VIOLET)
                                    }
                                }
                            }
                        }
                    }
                    FamilyPage.HELP -> if (help != null) {
                        item {
                            FamilyHelpSection(
                                help = help,
                                sending = state.helpSending,
                                error = state.helpError,
                                onSend = onSendHelp,
                            )
                        }
                    }
                    FamilyPage.REFERRAL -> if (referral != null) {
                        item {
                            ProfileHero(
                                R.drawable.lv_gift, stringResource(R.string.pd_family_friend),
                                stringResource(R.string.friends_body, referral.discountPercent, referral.rewardDays),
                                tone = ProfileTone.VIOLET,
                            )
                        }
                        item {
                            LevikGroup {
                                ReferralStat(R.string.pd_family_invited, referral.invited)
                                HorizontalDivider(Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant)
                                ReferralStat(R.string.pd_family_rewarded, referral.rewarded)
                            }
                        }
                        item {
                            val shareText = stringResource(R.string.friends_share_text, referral.url)
                            ProfileAction(R.string.pd_family_share, { onShare(shareText) })
                            TextButton(onClick = { copyLink(context, referral.url) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.pd_family_copy))
                            }
                            Text(referral.url, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    FamilyPage.GIFTS -> {
                        item {
                            ProfileHero(R.drawable.lv_gift, stringResource(R.string.gifts_title),
                                stringResource(R.string.gifts_body), compact = true, tone = ProfileTone.VIOLET)
                        }
                        state.gifts.forEach { gift ->
                            item {
                                LevikGroup {
                                    Box(Modifier.padding(16.dp)) {
                                        GiftRow(gift, onShare) { copyLink(context, it) }
                                    }
                                }
                            }
                        }
                        if (externalPurchasesEnabled) {
                            item { ProfileAction(R.string.gifts_buy, onBuyGift) }
                        }
                    }
                }
            }
        }
    }

    confirmRemove?.let { member ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text(stringResource(R.string.family_remove_title, member.name)) },
            text = { Text(stringResource(R.string.family_remove_body)) },
            confirmButton = {
                Button(onClick = {
                    confirmRemove = null
                    onRemoveMember(member.id)
                }) { Text(stringResource(R.string.family_remove_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = null }) { Text(stringResource(R.string.invite_not_now)) }
            },
        )
    }
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.family_leave_title)) },
            text = { Text(stringResource(R.string.family_leave_body)) },
            confirmButton = {
                Button(onClick = {
                    confirmLeave = false
                    onLeave()
                }) { Text(stringResource(R.string.family_leave_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.invite_not_now)) }
            },
        )
    }
}

@Composable
private fun FamilyCard(
    state: FamilyUiState,
    externalPurchasesEnabled: Boolean,
    onCreateInvite: () -> Unit,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
    onRemove: (FamilyMember) -> Unit,
    onLeave: () -> Unit,
    onOpenPlans: () -> Unit,
    helpEnabled: Boolean,
    onSetHelp: (Boolean) -> Unit,
) {
    val family = state.family ?: return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when (family.role) {
            "owner" -> {
                val used = family.usedSeats ?: family.members.size
                val free = (family.seats - used).coerceAtLeast(0)
                val accent = ProfileTone.VIOLET.color()
                Column(
                    Modifier.fillMaxWidth().background(
                        Brush.verticalGradient(listOf(accent.copy(alpha = 0.16f), accent.copy(alpha = 0.025f))),
                        MaterialTheme.shapes.large,
                    ).padding(horizontal = 16.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy((-9).dp)) {
                        family.members.take(3).forEachIndexed { index, member ->
                            val colors = when (index) {
                                0 -> listOf(Color(0xFF61B6FF), Color(0xFF255CDD))
                                1 -> listOf(Color(0xFFB098FF), Color(0xFF7248E8))
                                else -> listOf(Color(0xFF39CABA), Color(0xFF007667))
                            }
                            Box(
                                Modifier.size(58.dp).background(Brush.linearGradient(colors), CircleShape)
                                    .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                val initial = member.name.firstOrNull { it.isLetterOrDigit() }
                                if (initial == null) Icon(painterResource(R.drawable.lv_user_round), null, tint = Color.White)
                                else Text(initial.uppercaseChar().toString(), color = Color.White,
                                    style = MaterialTheme.typography.headlineSmall)
                            }
                        }
                    }
                    Text(stringResource(R.string.family_owner_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.family_owner_body, free, family.seats, formatDate(family.expiresAt)),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (family.members.isNotEmpty()) {
                    ProfileGroup(R.string.pd_family_members) {
                        family.members.forEachIndexed { index, member ->
                            if (index > 0) ProfileDivider()
                            MemberRow(member, onRemove.takeIf { member.role == "member" }, showHelp = helpEnabled)
                        }
                    }
                }
                state.inviteLink?.let { link ->
                    InviteQr(link.url)
                    Text(
                        stringResource(R.string.family_invite_hint, formatDate(link.expiresAt)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinkActions(
                        url = link.url,
                        shareText = stringResource(R.string.family_share_text, link.url),
                        onShare = onShare,
                        onCopy = onCopy,
                    )
                }
                if (free > 0) {
                    ProfileAction(
                        if (state.inviteLink == null) R.string.family_invite else R.string.family_invite_again,
                        onCreateInvite, enabled = !state.busy,
                    )
                }
                ProfileNote(R.drawable.lv_info, R.string.pd_family_info)
            }
            "member" -> {
                ProfileHero(
                    R.drawable.lv_users_round,
                    stringResource(R.string.family_member_title, family.ownerName ?: stringResource(R.string.invite_someone)),
                    stringResource(R.string.family_member_body, formatDate(family.expiresAt)),
                    compact = true, tone = ProfileTone.VIOLET,
                )
                if (helpEnabled) {
                    LevikGroup {
                        FamilyHelpSwitch(allowed = family.helpAllowed, busy = state.busy, onChange = onSetHelp)
                    }
                }
                OutlinedButton(
                    onClick = onLeave, enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = LevikDimensions.ButtonHeight),
                    shape = MaterialTheme.shapes.medium,
                ) { Text(stringResource(R.string.family_leave)) }
            }
            else -> {
                ProfileHero(
                    R.drawable.lv_users_round, stringResource(R.string.family_none_title),
                    if (family.available) stringResource(R.string.family_none_body, family.seats)
                    else stringResource(R.string.family_unavailable_body),
                    tone = ProfileTone.VIOLET,
                )
                if (family.available && externalPurchasesEnabled) {
                    ProfileAction(R.string.family_choose_plan, onOpenPlans)
                }
            }
        }
    }
}

@Composable
private fun ReferralStat(@StringRes label: Int, count: Int) {
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(count.toString(), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun MemberRow(member: FamilyMember, onRemove: ((FamilyMember) -> Unit)?, showHelp: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val tone = if (onRemove == null) ProfileTone.BLUE.color() else ProfileTone.VIOLET.color()
        Box(Modifier.size(34.dp).background(tone.copy(alpha = 0.13f), MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.lv_user_round), null, Modifier.size(20.dp), tint = tone)
        }
        Column(Modifier.weight(1f)) {
            Text(member.name, fontWeight = FontWeight.SemiBold)
            Text(
                if (member.lastActiveAt != null) {
                    stringResource(R.string.family_member_devices_seen, member.devices, formatDate(member.lastActiveAt))
                } else {
                    stringResource(R.string.family_member_devices, member.devices)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (showHelp && member.helpAllowed) {
                Text(
                    stringResource(R.string.family_member_help_allowed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onRemove != null) {
            IconButton(onClick = { onRemove(member) }) {
                Icon(painterResource(R.drawable.lv_trash_2), stringResource(R.string.family_remove_title, member.name),
                    Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Text(
                stringResource(R.string.family_owner_badge),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GiftRow(gift: GiftLink, onShare: (String) -> Unit, onCopy: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.gift_line, gift.tariffTitle, gift.months), fontWeight = FontWeight.SemiBold)
        Text(
            stringResource(
                when (gift.status) {
                    "active" -> R.string.gift_status_active
                    "used" -> R.string.gift_status_used
                    else -> R.string.gift_status_expired
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        gift.url?.let { url ->
            LinkActions(
                url = url,
                shareText = stringResource(R.string.gift_share_text, url),
                onShare = onShare,
                onCopy = onCopy,
            )
        }
    }
}

@Composable
private fun InviteQr(url: String) {
    val bitmap = remember(url) { activationQrBitmap(url, size = 512).asImageBitmap() }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(16.dp), color = androidx.compose.ui.graphics.Color.White) {
            Image(
                bitmap = bitmap,
                contentDescription = stringResource(R.string.family_invite_qr),
                modifier = Modifier.padding(12.dp).size(180.dp),
            )
        }
    }
}

@Composable
private fun LinkActions(url: String, shareText: String, onShare: (String) -> Unit, onCopy: (String) -> Unit) {
    Text(url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    ProfileAction(R.string.pd_family_share, { onShare(shareText) })
    TextButton(onClick = { onCopy(url) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pd_family_copy))
    }
}

@Composable
internal fun SectionCard(title: String, body: String, content: @Composable () -> Unit) {
    LevikGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun NoticeText(text: String, error: Boolean = false) {
    Text(
        text,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
    )
}

private fun copyLink(context: Context, url: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Levik VPN", url))
    Toast.makeText(context, R.string.link_copied, Toast.LENGTH_SHORT).show()
}

private fun formatDate(value: String?): String {
    if (value.isNullOrBlank()) return "—"
    return runCatching {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
            .withZone(ZoneId.systemDefault())
            .format(Instant.parse(value))
    }.getOrDefault("—")
}

@StringRes
private fun inviteTitle(kind: String): Int = when (kind) {
    "family" -> R.string.invite_family_title
    "gift" -> R.string.invite_gift_title
    else -> R.string.invite_referral_title
}

@StringRes
private fun acceptLabel(kind: String): Int = when (kind) {
    "family" -> R.string.invite_family_accept
    "gift" -> R.string.invite_gift_accept
    else -> R.string.invite_referral_accept
}

@StringRes
private fun claimedTitle(kind: String): Int = when (kind) {
    "family" -> R.string.invite_family_done_title
    "gift" -> R.string.invite_gift_done_title
    else -> R.string.invite_referral_done_title
}

@StringRes
private fun claimedBody(kind: String): Int = when (kind) {
    "referral" -> R.string.invite_referral_done_body
    else -> R.string.invite_access_done_body
}

@StringRes
private fun noticeText(notice: FamilyNotice): Int = when (notice) {
    FamilyNotice.MEMBER_REMOVED -> R.string.family_member_removed
    FamilyNotice.LEFT -> R.string.family_left
    FamilyNotice.HELP_ALLOWED -> R.string.family_help_allowed
    FamilyNotice.HELP_STOPPED -> R.string.family_help_stopped
}

@StringRes
internal fun growthErrorText(code: String): Int = when (code) {
    "invite_not_found" -> R.string.growth_error_invite_not_found
    "invite_used" -> R.string.growth_error_invite_used
    "own_invite" -> R.string.growth_error_own_invite
    "not_first_purchase" -> R.string.growth_error_not_first_purchase
    "already_invited" -> R.string.growth_error_already_invited
    "already_in_family" -> R.string.growth_error_already_in_family
    "family_full" -> R.string.growth_error_family_full
    "family_expired" -> R.string.growth_error_family_expired
    "owner_cannot_leave" -> R.string.growth_error_owner_cannot_leave
    "gift_delivery_failed" -> R.string.growth_error_gift_delivery_failed
    "rate_limited" -> R.string.growth_error_rate_limited
    GrowthController.ACCOUNT_REQUIRED -> R.string.growth_error_account_required
    GrowthController.NETWORK -> R.string.growth_error_network
    else -> R.string.growth_error_generic
}
