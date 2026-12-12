package com.leviknet.vpn.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.ui.theme.LevikSwitchDefaults
import com.leviknet.vpn.vpn.countryFlag
import com.leviknet.vpn.vpn.localizedCountryName
import java.util.Locale

@Composable
internal fun LevikGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainer,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .7f)),
    ) {
        Column(content = content)
    }
}

@Composable
internal fun LevikRow(
    @DrawableRes icon: Int,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    subtitle: String? = null,
    tint: Color = MaterialTheme.colorScheme.primary,
    checked: Boolean? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale
    val interaction = if (checked != null) {
        Modifier.toggleable(checked, enabled = enabled, role = Role.Switch) { onClick() }
    } else {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    }
    BoxWithConstraints(modifier.fillMaxWidth().alpha(if (enabled) 1f else .45f)) {
        val compact = maxWidth < 320.dp || scale > 1.25f
        val showIcon = maxWidth >= 260.dp && !(compact && scale > 1.3f)
        val below = compact || (value?.length ?: 0) > 11 || title.length + (value?.length ?: 0) > 27
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).then(interaction)
                .heightIn(min = 58.dp)
                .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 9.dp else 13.dp),
        ) {
            if (showIcon) {
                Box(
                    Modifier.size(34.dp).background(tint.copy(alpha = .13f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(icon), null, Modifier.size(20.dp), tint)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (below && !value.isNullOrBlank()) {
                    Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                }
            }
            if (!below && !value.isNullOrBlank()) {
                Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            when {
                checked != null -> Switch(checked = checked, onCheckedChange = null, colors = LevikSwitchDefaults.colors())
                trailing != null -> trailing()
                else -> Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun LevikHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.lv_arrow_left), stringResource(R.string.ui_back))
            }
        }
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            style = if (onBack == null) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        action?.invoke()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LevikSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    // The dialog has its own window. Resolve its copy using the screen's app locale.
    val hostResources = LocalResources.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
    ) {
        CompositionLocalProvider(LocalResources provides hostResources) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                    .padding(bottom = 22.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun CountryFlag(code: String?, modifier: Modifier = Modifier) {
    val flag = when (code?.trim()?.uppercase(Locale.ROOT)) {
        "NL" -> R.drawable.flag_nl
        "DE" -> R.drawable.flag_de
        "FI" -> R.drawable.flag_fi
        "FR" -> R.drawable.flag_fr
        "GB" -> R.drawable.flag_gb
        "SE" -> R.drawable.flag_se
        "PL" -> R.drawable.flag_pl
        "CH" -> R.drawable.flag_ch
        "US" -> R.drawable.flag_us
        "AT" -> R.drawable.flag_at
        "LV" -> R.drawable.flag_lv
        "CZ" -> R.drawable.flag_cz
        "IT" -> R.drawable.flag_it
        "TR" -> R.drawable.flag_tr
        "KZ" -> R.drawable.flag_kz
        "BY" -> R.drawable.flag_by
        "RU" -> R.drawable.flag_ru
        "ES" -> R.drawable.flag_es
        "EE" -> R.drawable.flag_ee
        "JP" -> R.drawable.flag_jp
        "IL" -> R.drawable.flag_il
        "CA" -> R.drawable.flag_ca
        "BE" -> R.drawable.flag_be
        "AM" -> R.drawable.flag_am
        "UA" -> R.drawable.flag_ua
        "DK" -> R.drawable.flag_dk
        "SG" -> R.drawable.flag_sg
        "NO" -> R.drawable.flag_no
        "LT" -> R.drawable.flag_lt
        "MD" -> R.drawable.flag_md
        "RO" -> R.drawable.flag_ro
        "BG" -> R.drawable.flag_bg
        "AE" -> R.drawable.flag_ae
        "GE" -> R.drawable.flag_ge
        "HU" -> R.drawable.flag_hu
        "IN" -> R.drawable.flag_in
        else -> null
    }
    val shape = modifier.size(36.dp).clip(CircleShape)
    if (flag != null) {
        Image(
            painterResource(flag),
            contentDescription = localizedCountryName(code),
            modifier = shape.border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .3f), CircleShape),
        )
    } else {
        Box(shape, contentAlignment = Alignment.Center) {
            if (localizedCountryName(code) != null) {
                Text(countryFlag(code), fontSize = with(LocalDensity.current) { 26.dp.toSp() })
            } else {
                Icon(painterResource(R.drawable.lv_globe), null, tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
internal fun SheetTitle(title: String, subtitle: String? = null) {
    Text(
        title, Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall,
    )
    if (subtitle != null) {
        Text(
            subtitle,
            Modifier.padding(top = 6.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
    Spacer(Modifier.height(18.dp))
}

@Composable
internal fun LevikChoice(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
        shape = shape,
        contentColor = colors.onSurface,
        color = if (selected) colors.primaryContainer.copy(alpha = .7f) else colors.surfaceContainer,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().clip(shape).selectable(selected, role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 17.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (LocalDensity.current.fontScale <= 1.4f) {
                Box(
                    Modifier.size(36.dp).background(colors.primary.copy(alpha = .13f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(icon), null, Modifier.size(21.dp), tint = colors.primary)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            Box(
                Modifier.size(22.dp).clip(CircleShape)
                    .background(if (selected) colors.primary else Color.Transparent)
                    .border(1.dp, if (selected) colors.primary else colors.outline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(painterResource(R.drawable.lv_check), null, Modifier.size(16.dp), colors.onPrimary)
            }
        }
    }
}

@Composable
internal fun LevikButton(title: String, onClick: () -> Unit, secondary: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        shape = MaterialTheme.shapes.medium,
        colors = if (secondary) ButtonDefaults.buttonColors(colors.surfaceContainerHigh, colors.onSurface)
            else ButtonDefaults.buttonColors(Color(0xFF2269E9), Color.White),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}
