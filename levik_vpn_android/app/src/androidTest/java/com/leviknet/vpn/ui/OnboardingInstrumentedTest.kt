package com.leviknet.vpn.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.WhitelistMode
import com.leviknet.vpn.data.AppIcon
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.ui.theme.LevikTheme
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class OnboardingInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val localized by lazy {
        app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) })
    }

    private fun text(id: Int) = compose.onNodeWithText(localized.getString(id))

    @Test fun welcomeKeepsTrialAndAllSignInOptionsReachable() {
        assertEquals(Application::class.java, app.javaClass)
        val actions = mutableListOf<String>()
        val sizes = listOf(412 to 840, 320 to 600, 720 to 360)
        var size by mutableStateOf(sizes.first())
        var mode by mutableStateOf(ThemeMode.DARK)
        compose.setContent {
            val (width, height) = size
            key(size, mode) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth.toFloat() / width, constraints.maxHeight.toFloat() / height)
                    val font = if (width == 320) 1.6f else 1f
                    CompositionLocalProvider(
                        LocalContext provides localized,
                        LocalConfiguration provides localized.resources.configuration,
                        LocalDensity provides Density(density, font),
                    ) {
                        LevikTheme(mode) {
                            Surface(
                                Modifier.size(width.dp, height.dp).consumeWindowInsets(WindowInsets.safeDrawing).testTag("welcome"),
                                color = MaterialTheme.colorScheme.background,
                            ) {
                                LoginScreen(
                                    appIcon = AppIcon.LIGHT, login = LoginUiState.Idle,
                                    snackbarHostState = remember { SnackbarHostState() },
                                    onTelegramLogin = { actions.add("telegram") },
                                    onWebsiteLogin = { actions.add("website") },
                                    onQrLogin = { actions.add("qr") }, onReceiveInternet = {},
                                    onDeviceTrial = { actions.add("trial") }, trialUsed = false,
                                    trialRecommendation = { WhitelistMode.INACTIVE }, onLteTrial = { actions.add("mobile") },
                                    onFreeProxy = {}, onOpenAgain = {}, onOpenTelegram = {}, onRetry = {},
                                    onOtherWay = {}, onPrivacyPolicy = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        for (sizeToTest in sizes) for (theme in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
            compose.runOnIdle { size = sizeToTest; mode = theme }
            val directory = File(app.filesDir, "welcome").apply { mkdirs() }
            val image = compose.onNodeWithTag("welcome").captureToImage().asAndroidBitmap()
            File(directory, "welcome-${theme.name.lowercase(Locale.ROOT)}-${sizeToTest.first}.png").outputStream()
                .use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            text(R.string.login_try_free).performScrollTo().assertIsDisplayed().performClick()
            text(R.string.trial_lte_title).performScrollTo().assertIsDisplayed().performClick()
            text(R.string.login_confirm_telegram).performScrollTo().performClick()
            text(R.string.login_sign_in).performScrollTo().assertIsDisplayed().performClick()
            text(R.string.ui_link).performScrollTo().assertIsDisplayed()
            text(R.string.login_confirm_telegram).performScrollTo().assertIsDisplayed()
            text(R.string.login_qr).performScrollTo().assertIsDisplayed().performClick()
            text(R.string.profile_privacy_policy).performScrollTo().assertIsDisplayed()
        }
        compose.runOnIdle { assertEquals(List(sizes.size * 2) { listOf("mobile", "qr") }.flatten(), actions) }
    }

    @Test fun confirmPauseAndChooseRouting() {
        var pause by mutableStateOf(true)
        var minutes = 0
        var route: RoutingPreset? = null
        compose.setContent {
            LevikTheme(ThemeMode.LIGHT) {
                if (pause) {
                    PauseVpnDialog({}, onPause = { minutes = it; pause = false })
                } else {
                    RoutingPresetDialog(RoutingPreset.BYPASS_RU, onPresetSelected = { route = it }, onDismiss = {})
                }
            }
        }
        compose.onNodeWithText(app.getString(R.string.pause_1h)).performClick()
        compose.onNodeWithText(app.getString(R.string.pause_vpn_confirm)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.routing_preset_global_short)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(60, minutes); assertEquals(RoutingPreset.GLOBAL, route) }
    }

    @Test fun previouslySelectedUninstalledAppCanStillBeRemoved() {
        var selected by mutableStateOf(setOf("example.offline"))
        compose.setContent {
            LevikTheme(ThemeMode.DARK) {
                AppSelectorDialog(
                    apps = listOf(InstalledAppItem("example.test", "Test", null)),
                    selectedPackages = selected, onTogglePackage = { selected = selected - it },
                    onImportPackages = { 0 }, onDismiss = {},
                )
            }
        }
        compose.onNode(hasText("example.offline") and isToggleable()).assertIsOn().performClick()
        compose.onNodeWithText("example.offline").assertDoesNotExist()
        compose.onNodeWithText("Test").assertIsOff()
    }
}
