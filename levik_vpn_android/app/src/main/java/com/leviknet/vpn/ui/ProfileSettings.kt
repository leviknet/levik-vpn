package com.leviknet.vpn.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.R
import com.leviknet.vpn.data.AppIcon
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.guard.GuardBridgeAccess

internal enum class ProfilePage(@StringRes val title: Int, val parent: ProfilePage? = null) {
    PROFILE(R.string.nav_profile),
    ACCOUNT(R.string.pd_account, PROFILE),
    PLAN(R.string.profile_subscription, PROFILE),
    DEVICES(R.string.remote_devices_title, PROFILE),
    DROP(R.string.pd_drop, PROFILE),
    INVITE(R.string.friends_title, PROFILE),
    HELP(R.string.pd_help, PROFILE),
    SETTINGS(R.string.profile_settings, PROFILE),
    PROTECTION(R.string.pd_protection, SETTINGS),
    PRIVACY(R.string.pd_telemetry, PROTECTION),
    ROUTES(R.string.pd_routes, SETTINGS),
    APPEARANCE(R.string.pd_appearance, SETTINGS),
    ADVANCED(R.string.pd_advanced, SETTINGS),
    ABOUT(R.string.pd_details, SETTINGS),
}

@Composable
internal fun ProfileSettings(
    mode: String,
    onOpenMode: () -> Unit,
    gameAvailable: Boolean,
    gameSelectedCount: Int,
    onOpenGame: () -> Unit,
    themeMode: ThemeMode,
    authenticated: Boolean,
    settingsSyncEnabled: Boolean,
    settingsSyncedAt: String?,
    onSettingsSyncChanged: (Boolean) -> Unit,
    onRunDiagnostics: () -> Unit,
    open: (ProfilePage) -> Unit,
) {
    ProfileGroup(R.string.pd_connection) {
        ProfileRow(R.drawable.lv_waypoints, R.string.ui_mode, onOpenMode, ProfileTone.BLUE, value = mode)
        ProfileDivider()
        ProfileRow(R.drawable.lv_split, R.string.pd_routes, { open(ProfilePage.ROUTES) }, ProfileTone.TEAL)
        ProfileDivider()
        ProfileRow(R.drawable.lv_shield_check, R.string.pd_protection, { open(ProfilePage.PROTECTION) }, ProfileTone.VIOLET)
        if (gameAvailable) {
            ProfileDivider()
            ProfileRow(R.drawable.lv_gamepad_2, R.string.game_title, onOpenGame, ProfileTone.GOLD,
                value = if (gameSelectedCount > 0) gameSelectedCount.toString() else null)
        }
    }
    ProfileGroup(R.string.pd_app) {
        ProfileRow(R.drawable.lv_palette, R.string.pd_appearance, { open(ProfilePage.APPEARANCE) },
            ProfileTone.BLUE, value = stringResource(themeLabel(themeMode)))
        if (authenticated) {
            ProfileDivider()
            ProfileToggle(R.drawable.lv_refresh_cw, R.string.settings_sync_title, settingsSyncEnabled, onSettingsSyncChanged,
                subtitle = if (settingsSyncEnabled && settingsSyncedAt != null) {
                    stringResource(R.string.settings_sync_done, settingsSyncedAt)
                } else null)
        }
        ProfileDivider()
        ProfileRow(R.drawable.lv_sliders_horizontal, R.string.pd_advanced, { open(ProfilePage.ADVANCED) })
    }
    ProfileGroup(R.string.pd_help) {
        ProfileRow(R.drawable.lv_activity, R.string.diagnostics_title, onRunDiagnostics, ProfileTone.TEAL)
        ProfileDivider()
        ProfileRow(R.drawable.lv_info, R.string.pd_details, { open(ProfilePage.ABOUT) })
    }
}

@Composable
internal fun ProfileProtection(
    autoHealingEnabled: Boolean,
    onAutoHealingChanged: (Boolean) -> Unit,
    autoFallbackServer: Boolean,
    onAutoFallbackChanged: (Boolean) -> Unit,
    killSwitchEnabled: Boolean,
    onOpenKillSwitch: () -> Unit,
    wifiProtectionEnabled: Boolean,
    onWifiProtectionChanged: (Boolean) -> Unit,
    trustedWifiCount: Int,
    onOpenWifiProtection: () -> Unit,
    authenticated: Boolean,
    sharePresence: Boolean,
    onSharePresenceChanged: (Boolean) -> Unit,
    sleepAtHome: Boolean,
    onSleepAtHomeChanged: (Boolean) -> Unit,
    telemetryEnabled: Boolean,
    onOpenPrivacy: () -> Unit,
) {
    val hasPresence = authenticated && !BuildConfig.IS_PLAY_DISTRIBUTION
    ProfileGroup(R.string.pd_recovery) {
        ProfileToggle(R.drawable.lv_refresh_cw, R.string.pd_reconnect, autoHealingEnabled, onAutoHealingChanged,
            ProfileTone.BLUE, stringResource(R.string.pd_reconnect_hint))
        ProfileDivider()
        ProfileToggle(R.drawable.lv_network, R.string.pd_switch_server, autoFallbackServer, onAutoFallbackChanged,
            subtitle = stringResource(R.string.pd_switch_server_hint))
        ProfileDivider()
        ProfileRow(R.drawable.lv_shield_ban, R.string.kill_switch_dialog_title, onOpenKillSwitch, ProfileTone.TEAL,
            value = stateLabel(killSwitchEnabled), subtitle = stringResource(R.string.pd_kill_hint))
    }
    ProfileGroup(R.string.pd_wifi) {
        ProfileToggle(R.drawable.lv_wifi, R.string.pd_wifi_protect, wifiProtectionEnabled, onWifiProtectionChanged,
            ProfileTone.BLUE, stringResource(R.string.pd_wifi_hint))
        ProfileDivider()
        ProfileRow(R.drawable.lv_house, R.string.trusted_wifi_list_title, onOpenWifiProtection,
            value = trustedWifiCount.toString())
        if (hasPresence) {
            ProfileDivider()
            ProfileToggle(R.drawable.lv_power, R.string.sleep_at_home_title, sleepAtHome, onSleepAtHomeChanged,
                subtitle = stringResource(R.string.pd_sleep_hint))
        }
    }
    ProfileGroup(R.string.settings_section_privacy) {
        if (hasPresence) {
            ProfileToggle(R.drawable.lv_user_round, R.string.share_presence_title, sharePresence, onSharePresenceChanged,
                subtitle = stringResource(R.string.share_presence_desc))
            ProfileDivider()
        }
        ProfileRow(R.drawable.lv_chart_no_axes_column, R.string.pd_telemetry, onOpenPrivacy,
            value = stateLabel(telemetryEnabled))
    }
    ProfileNote(R.drawable.lv_shield_check, R.string.pd_stats_info)
}

@Composable
internal fun ProfilePrivacy(
    connectionTelemetryEnabled: Boolean,
    onConnectionTelemetryChanged: (Boolean) -> Unit,
    anonymousTelemetryEnabled: Boolean,
    onAnonymousTelemetryChanged: (Boolean) -> Unit,
    whitelistMapEnabled: Boolean,
    onWhitelistMapChanged: (Boolean) -> Unit,
    onOpenWhitelistMap: () -> Unit,
) {
    LevikGroup {
        ProfileToggle(R.drawable.lv_chart_no_axes_column, R.string.connection_telemetry_title,
            connectionTelemetryEnabled, onConnectionTelemetryChanged, ProfileTone.BLUE,
            stringResource(R.string.connection_telemetry_desc))
        ProfileDivider()
        ProfileToggle(R.drawable.lv_activity, R.string.censorship_radar_title,
            anonymousTelemetryEnabled, onAnonymousTelemetryChanged, ProfileTone.TEAL,
            stringResource(R.string.censorship_radar_desc))
        ProfileDivider()
        ProfileToggle(R.drawable.lv_map, R.string.whitelist_map_title, whitelistMapEnabled, onWhitelistMapChanged,
            subtitle = stringResource(R.string.whitelist_map_description))
        ProfileDivider()
        ProfileRow(R.drawable.lv_globe, R.string.whitelist_map_open, onOpenWhitelistMap)
    }
    ProfileNote(R.drawable.lv_shield_check, R.string.connection_telemetry_notice_body)
}

@Composable
internal fun ProfileRoutes(
    onOpenRules: (() -> Unit)?,
    apps: String,
    onOpenApps: () -> Unit,
    directCount: Int,
    proxyCount: Int,
    onOpenSites: () -> Unit,
    adBlock: String,
    onOpenAdBlock: () -> Unit,
    mode: String,
    onOpenMode: () -> Unit,
) {
    if (onOpenRules != null) {
        ProfileGroup(R.string.pd_all_devices) {
            ProfileRow(R.drawable.lv_list_filter, R.string.rules_entry_title, onOpenRules,
                ProfileTone.BLUE, subtitle = stringResource(R.string.pd_rules_hint))
        }
        ProfileNote(R.drawable.lv_cloud, R.string.pd_rules_info)
    }
    ProfileGroup(R.string.pd_local) {
        ProfileRow(R.drawable.lv_layout_grid, R.string.pd_apps, onOpenApps, ProfileTone.TEAL, subtitle = apps)
        ProfileDivider()
        ProfileRow(R.drawable.lv_globe, R.string.rules_sites_title, onOpenSites, ProfileTone.VIOLET,
            subtitle = stringResource(R.string.settings_sites_counts, directCount, proxyCount))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ProfileDivider()
            ProfileRow(R.drawable.lv_shield_minus, R.string.pd_ad_block, onOpenAdBlock, subtitle = adBlock)
        }
    }
    ProfileGroup(R.string.pd_base_mode) {
        ProfileRow(R.drawable.lv_waypoints, R.string.ui_mode, onOpenMode, ProfileTone.BLUE, value = mode)
    }
    ProfileNote(R.drawable.lv_info, R.string.pd_base_info)
}

@Composable
internal fun ProfileAdvanced(
    advancedMode: Boolean,
    onAdvancedModeChanged: (Boolean) -> Unit,
    turboCellular: Boolean,
    onTurboCellularChanged: (Boolean) -> Unit,
    dns: String,
    onOpenDns: () -> Unit,
    antiDpiPreset: String?,
    antiDpiEnabled: Boolean,
    onOpenAntiDpi: () -> Unit,
    onAntiDpiChanged: (Boolean) -> Unit,
    onOpenWhitelistMap: () -> Unit,
    autoConnectOnBoot: Boolean,
    onAutoConnectBootChanged: (Boolean) -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val context = LocalContext.current
    var guardBridgeEnabled by remember { mutableStateOf(GuardBridgeAccess.isEnabled(context)) }
    ProfileGroup(R.string.pd_network) {
        ProfileToggle(R.drawable.lv_sliders_horizontal, R.string.settings_advanced_mode, advancedMode,
            onAdvancedModeChanged, ProfileTone.BLUE, stringResource(R.string.pd_advanced_hint))
        if (!BuildConfig.IS_PLAY_DISTRIBUTION && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ProfileDivider()
            ProfileToggle(R.drawable.lv_waypoints, R.string.tsubasa_turbo_cellular, turboCellular,
                onTurboCellularChanged, ProfileTone.TEAL, stringResource(R.string.tsubasa_turbo_cellular_hint))
        }
        ProfileDivider()
        ProfileRow(R.drawable.lv_globe, R.string.pd_dns, onOpenDns, subtitle = dns)
        ProfileDivider()
        ProfileRow(R.drawable.lv_network, R.string.pd_dpi, onOpenAntiDpi, subtitle = antiDpiPreset)
        ProfileDivider()
        ProfileToggle(R.drawable.lv_split, R.string.anti_dpi_enable_toggle, antiDpiEnabled, onAntiDpiChanged)
        ProfileDivider()
        ProfileRow(R.drawable.lv_map, R.string.whitelist_map_title, onOpenWhitelistMap, ProfileTone.TEAL)
    }
    ProfileGroup(R.string.pd_background) {
        ProfileToggle(R.drawable.lv_power, R.string.pd_boot, autoConnectOnBoot, onAutoConnectBootChanged)
        ProfileDivider()
        ProfileRow(R.drawable.lv_battery, R.string.battery_optimization_open, onRequestBatteryOptimization)
    }
    ProfileGroup(R.string.pd_diagnostic) {
        ProfileRow(R.drawable.lv_file_text, R.string.pd_log, onOpenLogs)
        ProfileDivider()
        ProfileRow(R.drawable.lv_shield, R.string.pd_guard, {
            val guardIntent = context.packageManager.getLaunchIntentForPackage("com.leviknet.guard")
                ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.leviknet.guard"))
            runCatching { context.startActivity(guardIntent) }.onFailure {
                Toast.makeText(context, R.string.guard_bridge_not_installed, Toast.LENGTH_LONG).show()
            }
        }, ProfileTone.VIOLET)
        ProfileDivider()
        ProfileToggle(R.drawable.lv_monitor_smartphone, R.string.guard_bridge_title, guardBridgeEnabled, { enabled ->
            guardBridgeEnabled = GuardBridgeAccess.setEnabled(context, enabled)
            if (enabled && !guardBridgeEnabled) {
                Toast.makeText(context, R.string.guard_bridge_not_installed, Toast.LENGTH_LONG).show()
            }
        }, subtitle = stringResource(R.string.guard_bridge_description))
    }
}

@Composable
private fun stateLabel(enabled: Boolean) = stringResource(if (enabled) R.string.pd_on else R.string.pd_off)

@StringRes
private fun themeLabel(themeMode: ThemeMode): Int = when (themeMode) {
    ThemeMode.DARK -> R.string.theme_dark
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.SYSTEM -> R.string.theme_system
}

@Composable
internal fun ProfileAppearance(
    theme: ThemeMode,
    onThemeSelected: (ThemeMode) -> Unit,
    useDynamicColors: Boolean,
    onDynamicColorsChanged: (Boolean) -> Unit,
    appIcon: AppIcon,
    onOpenAppIcon: () -> Unit,
    onHome: () -> Unit,
) {
    val systemTheme = if (isSystemInDarkTheme()) ThemeMode.DARK else ThemeMode.LIGHT
    Text(stringResource(R.string.pd_theme), Modifier.padding(top = 11.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(ThemeMode.DARK, ThemeMode.LIGHT).forEach { mode ->
            val selected = theme == mode
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                    .selectable(selected, role = Role.RadioButton, onClick = { onThemeSelected(mode) })
                    .padding(bottom = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val shape = RoundedCornerShape(18.dp)
                Column(
                    Modifier.fillMaxWidth().height(166.dp)
                        .background(if (mode == ThemeMode.DARK) Color(0xFF101B2C) else Color(0xFFF1F5FB), shape)
                        .border(if (selected) 2.dp else 1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else Color(0x578CA4D4), shape),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(55.dp).background(
                            Brush.verticalGradient(listOf(Color(0xFF59AEFF), Color(0xFF1263E9))), CircleShape,
                        ), contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.lv_power), null, Modifier.size(25.dp), tint = Color.White)
                    }
                    Spacer(Modifier.height(22.dp))
                    Box(Modifier.fillMaxWidth(0.76f).height(12.dp).background(Color(0x3080A1CC), CircleShape))
                    Spacer(Modifier.height(7.dp))
                    Box(Modifier.fillMaxWidth(0.54f).height(12.dp).background(Color(0x3080A1CC), CircleShape))
                }
                Text(stringResource(themeLabel(mode)), style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                Box(
                    Modifier.size(22.dp).then(
                        if (selected) Modifier.background(MaterialTheme.colorScheme.primary, CircleShape)
                        else Modifier.border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape),
                    ), contentAlignment = Alignment.Center,
                ) {
                    if (selected) Icon(painterResource(R.drawable.lv_check), null, Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onPrimary)
                }
            }
        }
    }
    LevikGroup {
        ProfileToggle(R.drawable.lv_smartphone, R.string.theme_system, theme == ThemeMode.SYSTEM,
            { enabled -> onThemeSelected(if (enabled) ThemeMode.SYSTEM else systemTheme) })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ProfileDivider()
            ProfileToggle(R.drawable.lv_palette, R.string.pd_wallpaper, useDynamicColors,
                onDynamicColorsChanged, ProfileTone.VIOLET, stringResource(R.string.pd_dynamic_hint))
        }
    }
    ProfileGroup(R.string.app_icon_title) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(MaterialTheme.shapes.large)
                .clickable(role = Role.Button, onClick = onOpenAppIcon)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(appIcon.previewResource), null, Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
                val label = when (appIcon) {
                    AppIcon.LIGHT -> R.string.app_icon_light
                    AppIcon.DARK -> R.string.app_icon_dark
                    AppIcon.MONOCHROME -> R.string.app_icon_monochrome
                }
                Text(stringResource(label), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    ProfileNote(R.drawable.lv_smartphone, R.string.pd_theme_note)
    ProfileAction(R.string.pd_home, onHome)
}

@Composable
internal fun ProfileHelp(
    onRunDiagnostics: () -> Unit,
    onWebsiteSupport: () -> Unit,
    onSupport: () -> Unit,
    onFreeProxy: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    ProfileHero(R.drawable.lv_activity, stringResource(R.string.pd_not_working), stringResource(R.string.diagnostics_description))
    ProfileAction(R.string.diagnostics_btn, onRunDiagnostics)
    ProfileGroup(R.string.pd_support_section) {
        ProfileRow(R.drawable.lv_message_circle, R.string.pd_website, onWebsiteSupport, ProfileTone.BLUE,
            subtitle = stringResource(R.string.pd_website_hint))
        ProfileDivider()
        ProfileRow(R.drawable.lv_send, R.string.pd_telegram, onSupport, ProfileTone.TEAL,
            subtitle = stringResource(R.string.pd_telegram_hint))
        ProfileDivider()
        ProfileRow(R.drawable.lv_globe, R.string.free_proxy_button, onFreeProxy)
    }
    ProfileGroup(R.string.pd_log_section) {
        ProfileRow(R.drawable.lv_file_text, R.string.pd_log, onOpenLogs)
    }
    ProfileNote(R.drawable.lv_lock_keyhole, R.string.pd_log_hint)
}
