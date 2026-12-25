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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.leviknet.vpn.R
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.ui.theme.LevikTheme
import com.leviknet.vpn.vpn.InternetCheck
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real overview and navigation on synthetic state. No account, VPN service or network. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ConnectionOverviewInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private data class Screen(
        val width: Int = 412,
        val height: Int = 810,
        val font: Float = 1f,
        val theme: ThemeMode = ThemeMode.DARK,
    )

    private val screen = mutableStateOf(Screen())
    private val model = mutableStateOf(AppUiState())
    private val actions = mutableListOf<String>()
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val strings by lazy { localized(Screen()) }

    @Test fun ribbonMovesIndependentlyAndTheDiscRespondsToTouch() {
        // Control the frame clock so Compose does not cancel the idle animation to settle the test.
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        compose.mainClock.autoAdvance = false
        model.value = AppUiState(vpn = connected())
        mount()
        fun frame(name: String, deltaMs: Long): Bitmap {
            compose.mainClock.advanceTimeBy(deltaMs)
            compose.waitForIdle()
            return capture(name)
        }
        try {
            val first = frame("ribbon-rest", 400)
            val second = frame("ribbon-motion", 1_100)
            // Measure the strip on the left of the dial. No text, clock, buttons or charts.
            fun edge(bitmap: Bitmap): Bitmap = Bitmap.createBitmap(
                bitmap, 0, bitmap.height / 4, bitmap.width / 6, bitmap.height / 4,
            )
            org.junit.Assert.assertFalse("Static ribbon", edge(first).sameAs(edge(second)))
            power().performTouchInput { down(center) }
            val pressed = frame("ribbon-pressed", 180)
            power().performTouchInput { up() }
            val released = frame("ribbon-released", 480)
            val bounds = power().fetchSemanticsNode().boundsInRoot
            val root = compose.onNodeWithTag(ROOT).fetchSemanticsNode().boundsInRoot
            fun disc(frame: Bitmap): Bitmap = Bitmap.createBitmap(
                frame, (bounds.left - root.left).toInt(), (bounds.top - root.top).toInt(),
                bounds.width.toInt(), bounds.height.toInt(),
            )
            org.junit.Assert.assertFalse("Button did not respond", disc(pressed).sameAs(disc(released)))
            compose.runOnIdle { assertEquals(listOf("toggle"), actions) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun connectionControlsAndNavigation() {
        mount()
        text(R.string.ui_off).assertIsDisplayed()
        capture("off-dark-412")
        power().assertIsEnabled().performTouchInput { click() }
        show(VpnSnapshot(state = VpnConnectionState.CONNECTING))
        text(R.string.ui_connecting).assertIsDisplayed()
        capture("connecting-dark-412")
        power().assertIsEnabled().performTouchInput { click() }
        show(VpnSnapshot(state = VpnConnectionState.RECONNECTING))
        power().assertIsEnabled().performClick()
        show(VpnSnapshot(state = VpnConnectionState.STOPPING))
        power().assertIsNotEnabled()
        show(connected())
        text(R.string.ui_pause).assertIsDisplayed().performClick()
        show(VpnSnapshot(state = VpnConnectionState.PAUSED, pausedRemainingSeconds = 900))
        text(R.string.ui_paused).assertIsDisplayed()
        capture("paused-dark-412")
        power().assertIsEnabled().performTouchInput { click() }
        text(R.string.ui_resume).assertIsDisplayed().performClick()
        show(connected())
        text(R.string.ui_mode).assertIsDisplayed().performClick()
        text(R.string.nav_profile).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf("toggle", "toggle", "toggle", "pause", "resume", "resume", "mode", "PROFILE"),
                actions,
            )
        }
    }

    @Test fun latencyFollowsTheConfirmedServerWhileOtherMeasurementsArePending() {
        mount()
        compose.runOnIdle {
            model.value = AppUiState(
                vpn = connected(), selectedServerId = "saved",
                serverPings = mapOf("saved" to 105L), pingingServers = true,
            )
        }
        text(R.string.server_ping_checking_short).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(strings.getString(R.string.ping_ms, 105)).assertDoesNotExist()
        compose.runOnIdle {
            model.value = model.value.copy(serverPings = model.value.serverPings + ("synthetic" to 28L))
        }
        compose.onNodeWithText(strings.getString(R.string.ping_ms, 28)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { model.value = model.value.copy(vpn = connected().copy(serverId = "saved")) }
        compose.onNodeWithText(strings.getString(R.string.ping_ms, 105)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(strings.getString(R.string.ping_ms, 28)).assertDoesNotExist()
    }

    @Test fun unverifiedOrUnavailableInternetNeverAnnouncesSuccess() {
        mount()
        show(connected())
        text(R.string.ui_on).assertIsDisplayed()
        val outcomes = listOf(
            InternetCheck.UNKNOWN to R.string.internet_unknown,
            InternetCheck.CHECKING to R.string.internet_checking,
            InternetCheck.OFFLINE to R.string.internet_offline,
            InternetCheck.BLOCKED to R.string.internet_blocked,
        )
        for ((check, label) in outcomes) {
            show(connected().copy(internetCheck = check))
            text(label).assertIsDisplayed()
            text(R.string.ui_on).assertDoesNotExist()
            text(R.string.internet_verified).assertDoesNotExist()
            val semantics = power().assertIsEnabled().fetchSemanticsNode().config
            assertEquals(strings.getString(label), semantics[SemanticsProperties.StateDescription])
            capture("${check.name.lowercase(Locale.ROOT)}-dark-412")
        }
        show(connected().copy(mainSelectionCertain = false))
        text(R.string.hot_switch_uncertain_title).assertIsDisplayed()
        text(R.string.ui_on).assertDoesNotExist()
        compose.onNodeWithText(strings.getString(R.string.ping_ms, 28)).assertDoesNotExist()
        show(VpnSnapshot(state = VpnConnectionState.ERROR))
        text(R.string.ui_try_again).assertIsEnabled()
        capture("error-dark-412")
    }

    @Test fun responsiveOverviewKeepsDialRoutesAndNavigationReachable() {
        mount()
        for (size in listOf(
            Screen(), Screen(theme = ThemeMode.LIGHT),
            Screen(360, 720), Screen(320, 640, theme = ThemeMode.LIGHT),
            Screen(320, 640, 2f, ThemeMode.LIGHT), Screen(320, 640, 1.6f), Screen(360, 720, 1.5f, ThemeMode.LIGHT),
            Screen(720, 360), Screen(720, 360, 1.3f, ThemeMode.LIGHT),
            Screen(600, 900), Screen(600, 900, 1.6f, ThemeMode.LIGHT),
        )) {
            val longName = size.font > 1f
            val name = if (longName) "Амстердам · Северная Голландия · Сервер 128" else "Амстердам"
            val suffix = "${size.theme.name.lowercase(Locale.ROOT)}-${size.width}-font${(size.font * 100).toInt()}"
            show(connected().copy(serverName = name), size)
            power().assertIsDisplayed().assertIsEnabled()
            text(R.string.ui_on).assertIsDisplayed()
            val home = strings.getString(R.string.nav_home)
            compose.onNode(hasText(home) or hasContentDescription(home)).assertIsSelected().assertIsDisplayed()
            capture("connected-$suffix")
            compose.onNodeWithText(name, substring = true).performScrollTo().assertIsDisplayed()
            text(R.string.ui_mode).performScrollTo().assertIsDisplayed()
            text(R.string.ui_send).performScrollTo().assertIsDisplayed()
            if (longName) capture("routes-$suffix")
        }
    }

    private fun connected() = VpnSnapshot(
        state = VpnConnectionState.CONNECTED, internetCheck = InternetCheck.VERIFIED,
        serverId = "synthetic", serverCountryCode = "NL", serverName = "Амстердам",
        connectedDurationSeconds = 2_538, downloadBytesPerSecond = 6_075_000, uploadBytesPerSecond = 1_025_000,
    )

    private fun show(vpn: VpnSnapshot, size: Screen = Screen()) {
        compose.runOnIdle {
            screen.value = size
            model.value = AppUiState(
                vpn = vpn, serverPings = mapOf("synthetic" to 28L),
                liveSpeedHistory = listOf(14, 7, 29, 34, 24, 43, 82, 32, 35, 57, 48, 73, 41, 52, 69, 48)
                    .mapIndexed { index, rate -> SpeedSample(rate * 125_000L, (rate + index % 4 * 13) * 14_000L) },
            )
        }
        compose.waitForIdle()
    }

    private fun mount() {
        assertEquals("Use HotSwitchTestRunner", Application::class.java, app.javaClass)
        compose.setContent {
            val size = screen.value
            val context = remember(size) { localized(size) }
            key(size) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    // Fit the logical app viewport into the actual surface without clipping the captured image.
                    val ratio = minOf(constraints.maxWidth.toFloat() / size.width, constraints.maxHeight.toFloat() / size.height)
                    CompositionLocalProvider(
                        LocalContext provides context,
                        LocalConfiguration provides context.resources.configuration,
                        LocalDensity provides Density(ratio, size.font),
                    ) {
                        LevikTheme(size.theme) {
                            Column(
                                Modifier.size(size.width.dp, size.height.dp).consumeWindowInsets(WindowInsets.safeDrawing)
                                    .background(MaterialTheme.colorScheme.background).testTag(ROOT),
                            ) {
                                ConnectionOverview(
                                    state = model.value,
                                    modifier = Modifier.weight(1f),
                                    onSettings = { actions.add("settings") },
                                    onDrop = { actions.add("drop") },
                                    onConnect = { actions.add("toggle") },
                                    onResume = { actions.add("resume") },
                                    onPause = { actions.add("pause") },
                                    onServers = { actions.add("servers") },
                                    onMode = { actions.add("mode") },
                                    onStats = { actions.add("stats") },
                                )
                                AppNavigationBar(AppTab.HOME) { actions.add(it.name) }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun localized(size: Screen): Context {
        val config = Configuration(app.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("ru"))
            fontScale = size.font
            screenWidthDp = size.width
            screenHeightDp = size.height
        }
        return app.createConfigurationContext(config)
    }

    private fun text(label: Int) = compose.onNodeWithText(strings.getString(label))

    private fun power() = compose.onNodeWithContentDescription(strings.getString(R.string.content_power_button))

    private fun capture(name: String): Bitmap {
        val directory = File(app.filesDir, "overview").apply { mkdirs() }
        val image = compose.onNodeWithTag(ROOT).captureToImage().asAndroidBitmap()
        File(directory, "$name.png").outputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        return image
    }

    private companion object {
        const val ROOT = "connection-overview"
    }
}
