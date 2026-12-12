package com.leviknet.vpn.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.SubscriptionSummary
import com.leviknet.vpn.data.isActiveAt
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import java.time.Instant

internal enum class ProfileTone {
    NEUTRAL, BLUE, TEAL, VIOLET, GOLD;

    @Composable
    fun color(): Color {
        val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        return when (this) {
            NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
            BLUE -> MaterialTheme.colorScheme.primary
            TEAL -> if (dark) Color(0xFF45E6CE) else Color(0xFF007F74)
            VIOLET -> if (dark) Color(0xFFC1A6FF) else Color(0xFF7143C5)
            GOLD -> if (dark) Color(0xFFFFC263) else Color(0xFFA65600)
        }
    }
}

@Composable
internal fun ProfilePageDialog(
    @StringRes title: Int,
    onDismiss: () -> Unit,
    action: (@Composable () -> Unit)? = null,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 620.dp).fillMaxSize().padding(horizontal = 20.dp)) {
                    LevikHeader(stringResource(title), onBack = onDismiss, action = action)
                    if (scrollable) {
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 26.dp),
                            verticalArrangement = Arrangement.spacedBy(13.dp),
                            content = content,
                        )
                    } else {
                        content()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProfileGroup(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(13.dp)) {
        Text(
            text = stringResource(title),
            modifier = Modifier.padding(top = 11.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            fontSize = 17.sp,
            letterSpacing = (-0.5).sp,
        )
        LevikGroup(content = content)
    }
}

@Composable
internal fun ProfileDivider() {
    HorizontalDivider(
        Modifier.padding(start = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) 14.dp else 64.dp, end = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
internal fun ProfileRow(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    tone: ProfileTone = ProfileTone.NEUTRAL,
    value: String? = null,
    subtitle: String? = null,
) {
    LevikRow(icon, stringResource(label), onClick, value = value, subtitle = subtitle, tint = tone.color())
}

@Composable
internal fun ProfileToggle(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    tone: ProfileTone = ProfileTone.NEUTRAL,
    subtitle: String? = null,
) {
    LevikRow(
        icon, stringResource(label), { onChange(!checked) },
        checked = checked, subtitle = subtitle, tint = tone.color(),
    )
}

@Composable
internal fun ProfileNote(@DrawableRes icon: Int, @StringRes text: Int) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource(icon), null, Modifier.padding(top = 1.dp).size(18.dp), tint = color)
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

@Composable
internal fun ProfileAction(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    val shape = RoundedCornerShape(19.dp)
    val gradient = Brush.horizontalGradient(listOf(Color(0xFF2B74E9), Color(0xFF205DD8)))
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .then(if (enabled) Modifier.background(gradient, shape) else Modifier),
        shape = shape,
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White),
    ) {
        Text(stringResource(label), fontWeight = FontWeight.SemiBold, fontSize = 16.sp, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun ProfileIdentity(name: String, onClick: () -> Unit) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 1.dp, end = 10.dp, top = 6.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(56.dp)
                .background(
                    Brush.linearGradient(
                        if (dark) listOf(Color(0xFF2C4976), Color(0xFF10203A))
                        else listOf(Color(0xFFECF5FF), Color(0xFFCCE0FF)),
                    ),
                    CircleShape,
                )
                .border(1.dp, Color(0x4D4B95FF), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.lv_user_round), null, Modifier.size(27.dp),
                tint = if (dark) Color(0xFF8FC4FF) else MaterialTheme.colorScheme.primary,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleLarge, fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.pd_account), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        }
        Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ProfilePass(
    subscription: SubscriptionSummary?,
    profile: PreparedTunnelProfile?,
    onClick: (() -> Unit)? = null,
) {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
    val status = when {
        subscription != null -> subscription.localizedSubscriptionStatus()
        profile != null -> stringResource(R.string.profile_local_status)
        else -> stringResource(R.string.not_available)
    }
    val expiry = if (subscription != null) subscription.expireAt else profile?.subscriptionExpiresAt
    val isActive = subscription?.isActiveAt(Instant.now()) == true
    val headline = when {
        subscription != null && !isActive -> status
        expiry != null -> stringResource(R.string.pd_plan_date, formatDate(expiry, locale))
        isActive || profile != null -> stringResource(R.string.profile_no_expiry)
        else -> status
    }
    val unlimited = subscription?.let {
        isActive && !it.lteExhausted && it.lteStatus != "unknown" && it.tariffId != "lte_solo" &&
            (it.components?.regular?.traffic ?: it.traffic).limitBytes <= 0
    } == true
    val shape = RoundedCornerShape(24.dp)
    val pale = Color(0xFFD4E5FF)
    Box(
        Modifier.fillMaxWidth().clip(shape).border(1.dp, Color(0x66638FCE), shape)
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)),
    ) {
        Image(
            painterResource(R.drawable.levik_ribbon), contentDescription = null,
            modifier = Modifier.matchParentSize().graphicsLayer {
                scaleX = 1.24f
                scaleY = 1.24f
                rotationZ = -12f
                translationY = size.height * 0.06f
            },
            contentScale = ContentScale.Crop,
            colorFilter = ColorFilter.tint(Color(0xFF103F83), BlendMode.Screen),
        )
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to Color(0xFF0A295F), 0.55f to Color(0xF00E3574), 1f to Color(0x361B6DDC),
        )))
        Column(Modifier.padding(horizontal = if (largeText) 14.dp else 21.dp, vertical = 19.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (!largeText) Icon(painterResource(R.drawable.lv_layers), null, Modifier.size(21.dp), tint = pale)
                Text(
                    subscription?.title ?: stringResource(
                        if (profile != null) R.string.profile_local_plan else R.string.profile_subscription,
                    ),
                    modifier = Modifier.weight(1f), color = pale, fontWeight = FontWeight.Medium,
                    fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (onClick != null) {
                    Icon(painterResource(R.drawable.lv_arrow_up_right), null, Modifier.size(22.dp), tint = Color.White)
                }
            }
            Spacer(Modifier.height(15.dp))
            Text(headline, color = Color.White, style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 31.sp, letterSpacing = (-0.8).sp)
            if (unlimited || status != headline || expiry != null) {
                Spacer(Modifier.height(7.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Icon(painterResource(if (unlimited) R.drawable.lv_infinity else R.drawable.lv_info),
                        null, Modifier.size(21.dp), tint = pale)
                    Text(
                        when {
                            unlimited -> stringResource(R.string.pd_unlimited)
                            status == headline && expiry != null -> formatDate(expiry, locale)
                            else -> status
                        },
                        color = pale, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ProfileHero(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String = "",
    compact: Boolean = false,
    tone: ProfileTone = ProfileTone.BLUE,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(if (compact) 108.dp else 128.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val r = size.minDimension / 2f
                val (highlight, color, shadow) = when (tone) {
                    ProfileTone.TEAL -> Triple(Color(0xFF48FFE1), Color(0xFF008EB8), Color(0xFF045572))
                    ProfileTone.VIOLET -> Triple(Color(0xFFE58DFF), Color(0xFF7948EB), Color(0xFF472494))
                    ProfileTone.GOLD -> Triple(Color(0xFFFFDA86), Color(0xFFD37119), Color(0xFF9A4D10))
                    else -> Triple(Color(0xFF67D3FF), Color(0xFF176DF3), Color(0xFF1044A1))
                }
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.58f), Color.Transparent)), r)
                drawCircle(color.copy(alpha = 0.35f), r - 1.dp.toPx(), style = Stroke(1.dp.toPx()))
                drawCircle(highlight.copy(alpha = 0.38f), r * 0.83f, style = Stroke(1.dp.toPx()))
                drawCircle(Brush.radialGradient(
                    listOf(highlight, color, shadow),
                    center = Offset(r * 0.72f, r * 0.38f), radius = r * 1.4f,
                ), r * 0.68f)
                drawCircle(Color.White.copy(alpha = 0.38f), r * 0.68f, style = Stroke(1.dp.toPx()))
            }
            Icon(painterResource(icon), null, Modifier.size(if (compact) 31.dp else 38.dp), tint = Color.White)
        }
        Spacer(Modifier.height(if (compact) 12.dp else 19.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
        }
    }
}
