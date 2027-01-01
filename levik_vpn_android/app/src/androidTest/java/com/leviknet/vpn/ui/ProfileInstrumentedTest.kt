package com.leviknet.vpn.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.AccountUser
import com.leviknet.vpn.core.network.DeviceSummary
import com.leviknet.vpn.core.network.FreeProxySummary
import com.leviknet.vpn.core.network.MobileAccountResponse
import com.leviknet.vpn.core.network.ReferralSummary
import com.leviknet.vpn.core.network.SubscriptionActions
import com.leviknet.vpn.core.network.SubscriptionCapabilities
import com.leviknet.vpn.core.network.SubscriptionComponent
import com.leviknet.vpn.core.network.SubscriptionComponents
import com.leviknet.vpn.core.network.SubscriptionSummary
import com.leviknet.vpn.core.network.TrafficSummary
import com.leviknet.vpn.core.network.TrialSummary
import com.leviknet.vpn.data.AppIcon
import com.leviknet.vpn.data.SessionStatus
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.ui.theme.LevikTheme
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real native profile on local sample data. No VPN, account services or persistent setting changes. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ProfileInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private data class Viewport(val width: Int, val theme: ThemeMode) {
        val height = if (width == 320) 640 else 810
        val font = if (width == 320) 1.5f else 1f
        val suffix = "${theme.name.lowercase(Locale.ROOT)}-${width}-font${(font * 100).toInt()}"
    }

    private val sizes = listOf(412, 320).flatMap { listOf(Viewport(it, ThemeMode.DARK), Viewport(it, ThemeMode.LIGHT)) }
    private var screen by mutableStateOf(sizes.first())
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val strings by lazy { localized(sizes.first()) }
    private val actions = mutableListOf<String>()

    @Test fun profileSettingsAndThemeStayReachable() {
        mount()
        val home = strings.getString(R.string.nav_home)
        val navigation = compose.onNode(hasText(home) or hasContentDescription(home))
        for (size in sizes) {
            compose.runOnIdle { screen = size }
            navigation.assertIsDisplayed()
            compose.onNodeWithText(subscription.title).assertIsDisplayed()
            capture("profile")
            if (size.width == 412) {
                compose.onNodeWithText(subscription.title).performClick()
                capture("plan")
                back()
                compose.onNodeWithText(account.user.userLabel).performClick()
                capture("account")
                back()
            }
            row(R.string.profile_settings).performClick()
            navigation.assertDoesNotExist()
            capture("settings")
            row(R.string.pd_protection).performClick()
            capture("protection")
            row(R.string.pd_reconnect).assertIsOn().performClick().assertIsOff()
            row(R.string.pd_telemetry).assertIsEnabled()
            if (size.width == 320) capture("protection-bottom")
            back()
            row(R.string.pd_routes).performClick()
            capture("routes")
            row(R.string.ui_mode).performClick()
            back()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P &&
                !com.leviknet.vpn.BuildConfig.IS_PLAY_DISTRIBUTION
            ) {
                row(R.string.pd_advanced).performClick()
                row(R.string.tsubasa_turbo_cellular).assertIsOff().performClick().assertIsOn()
                capture("turbo")
                row(R.string.tsubasa_turbo_cellular).performClick().assertIsOff()
                back()
            }
            row(R.string.pd_appearance).performClick()
            capture("appearance")
            val from = if (size.theme == ThemeMode.DARK) R.string.theme_dark else R.string.theme_light
            val to = if (size.theme == ThemeMode.DARK) R.string.theme_light else R.string.theme_dark
            row(from).assertIsSelected()
            row(to).performClick().assertIsSelected()
            row(R.string.theme_system).assertIsOff().performClick().assertIsOn()
            row(from).performClick().assertIsSelected()
            row(R.string.pd_home).assertIsEnabled()
            if (size.width == 320) capture("appearance-bottom")
            back()
            row(R.string.diagnostics_title).performClick()
            back()
            navigation.assertIsDisplayed()
            row(R.string.pd_support).performClick()
            capture("help")
            row(R.string.diagnostics_btn).performClick()
            back()
        }
        compose.runOnIdle { assertEquals(sizes.flatMap { listOf("mode", "diagnostics", "diagnostics") }, actions) }
    }

    private fun mount() {
        assertEquals("Use HotSwitchTestRunner", Application::class.java, app.javaClass)
        compose.setContent {
            val size = screen
            key(size) {
                val context = remember { localized(size) }
                var theme by remember { mutableStateOf(size.theme) }
                var nested by remember { mutableStateOf(false) }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth.toFloat() / size.width, constraints.maxHeight.toFloat() / size.height)
                    CompositionLocalProvider(
                        LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                        LocalDensity provides Density(density, size.font),
                    ) {
                        LevikTheme(theme) {
                            Column(
                                Modifier.size(size.width.dp, size.height.dp).consumeWindowInsets(WindowInsets.safeDrawing)
                                    .background(MaterialTheme.colorScheme.background).testTag("profile"),
                            ) {
                                Profile(Modifier.weight(1f), theme, { theme = it }, { nested = it })
                                if (!nested) AppNavigationBar(AppTab.PROFILE) {}
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Profile(modifier: Modifier, theme: ThemeMode, select: (ThemeMode) -> Unit, nested: (Boolean) -> Unit) {
        val defaults = remember { AppUiState() }
        var reconnect by remember { mutableStateOf(true) }
        var turboCellular by remember { mutableStateOf(false) }
        ProfileScreen(
            modifier = modifier, appIcon = AppIcon.MONOCHROME, account = account, profile = profile,
            session = SessionStatus.Authenticated, login = defaults.login, loading = false,
            onRefresh = {}, onSupport = {}, onFreeProxy = {}, onPrivacyPolicy = {}, onDeleteAccount = {},
            onRelinkAccount = {}, onLogout = {}, routingPreset = defaults.routingPreset,
            onOpenRoutingPreset = { actions.add("mode") }, advancedMode = false, onAdvancedModeChanged = {},
            turboCellular = turboCellular, onTurboCellularChanged = { turboCellular = it },
            antiDpiPreset = defaults.antiDpiPreset, antiDpiEnabled = false, onOpenAntiDpi = {}, onAntiDpiChanged = {},
            autoHealingEnabled = reconnect, onAutoHealingChanged = { reconnect = it },
            onOpenKillSwitch = {}, onOpenWifiProtection = {}, selectedSubscriptionId = subscription.uuid,
            subscriptionSelectionEnabled = true, onSubscriptionSelected = {}, onSubscriptionShieldChanged = { _, _ -> },
            onOpenDevices = {}, onScanActivation = {}, splitTunnelMode = defaults.splitTunnelMode,
            splitTunnelSelectedCount = 0, onOpenSplitTunneling = {}, onOpenAdBlock = {}, adBlockMode = defaults.appAdBlock.mode,
            gameAvailable = true, gameSelectedCount = 2, onOpenGame = {}, dnsProvider = defaults.dnsProvider,
            useDoh = true, onOpenDns = {}, themeMode = theme, onThemeSelected = select,
            useDynamicColors = false, onDynamicColorsChanged = {}, onProfileNestedChanged = nested,
            onWebsiteSupport = {}, onRunDiagnostics = { actions.add("diagnostics") }, onHome = {},
            killSwitchEnabled = false, wifiProtectionEnabled = true, trustedWifiCount = 2, onWifiProtectionChanged = {},
            onOpenRules = {}, onOpenSharing = {}, dropContent = {}, onOpenAppIcon = {}, onOpenCustomRouting = {},
            customDirectCount = 0, customProxyCount = 0, autoConnectOnBoot = false, onAutoConnectBootChanged = {},
            autoFallbackServer = true, onAutoFallbackChanged = {}, anonymousTelemetryEnabled = false,
            whitelistMapEnabled = false, onWhitelistMapChanged = {}, onOpenWhitelistMap = {}, onAnonymousTelemetryChanged = {},
            connectionTelemetryEnabled = false, onConnectionTelemetryChanged = {}, onShareReferralLink = {},
            onOpenFamily = {}, onOpenPlans = {}, onRequestBatteryOptimization = {}, onCheckForUpdates = {}, onOpenLogs = {},
            settingsSyncEnabled = false, settingsSyncedAt = null, onSettingsSyncChanged = {},
            sharePresence = false, onSharePresenceChanged = {}, sleepAtHome = false, onSleepAtHomeChanged = {},
            onOpenCabinet = {}, remoteDevices = null,
        )
    }

    private fun localized(size: Viewport) = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("ru"))
        fontScale = size.font
        screenWidthDp = size.width
        screenHeightDp = size.height
    })

    private fun row(id: Int) = compose.onNodeWithText(strings.getString(id)).performScrollTo().assertIsDisplayed()
    private fun back() = compose.onNodeWithContentDescription(strings.getString(R.string.ui_back)).performClick()

    private fun capture(name: String) {
        val directory = File(app.filesDir, "profile").apply { mkdirs() }
        val bitmap = compose.onNodeWithTag("profile").captureToImage().asAndroidBitmap()
        File(directory, "$name-${screen.suffix}.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private companion object {
        val regular = SubscriptionComponent(TrafficSummary(0, 0), DeviceSummary(3, 5, emptyList()))
        val mobile = SubscriptionComponent(TrafficSummary(2_576_980_378, 10_737_418_240), DeviceSummary(2, 3, emptyList()))
        val subscription = SubscriptionSummary(
            uuid = "demo", tariffId = "multi", title = "Мультиподписка", status = "active",
            expireAt = "2030-03-18T12:00:00Z", traffic = mobile.traffic, devices = regular.devices,
            components = SubscriptionComponents(regular, mobile), capabilities = SubscriptionCapabilities(whitelistRelay = true),
            actions = SubscriptionActions(true, false, true, true, true),
        )
        val profile = PreparedTunnelProfile(1, "demo", subscription.uuid, "2026-12-10T00:00:00Z", subscription.expireAt, servers = emptyList())
        val account = MobileAccountResponse(
            ok = true, user = AccountUser("demo", "Алексей"), trial = TrialSummary(false, "unavailable"),
            referrals = ReferralSummary(2, 1, 20, 14, "https://example.org/invite"),
            subscriptions = listOf(subscription), orders = emptyList(), freeProxy = FreeProxySummary(false, false),
        )
    }
}
