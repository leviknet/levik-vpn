package com.leviknet.vpn.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.TrafficSummary
import com.leviknet.vpn.data.DailyTraffic
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.ui.theme.LevikTheme
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.TunnelServerCategory
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import java.io.File
import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose screens, local sample data only. No account, traffic measurement or VPN service. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ServerStatsInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private data class Viewport(val width: Int, val theme: ThemeMode) {
        val height = if (width == 320) 640 else 810
        val font = if (width == 320) 1.6f else 1f
        val suffix = "${theme.name.lowercase(Locale.ROOT)}-$width"
    }

    private val sizes = listOf(412, 320).flatMap {
        listOf(Viewport(it, ThemeMode.DARK), Viewport(it, ThemeMode.LIGHT))
    }
    private var viewport by mutableStateOf(sizes.first())
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val strings by lazy { localized(sizes.first()) }

    @Test fun selectCountryNodeAndMobileServer() {
        var selection: String? = null
        mount(AppTab.SERVERS) { modifier, _ -> Catalog(modifier) { selection = it } }
        for (size in sizes) {
            compose.runOnIdle { viewport = size; selection = null }
            text(R.string.catalog_smart_auto).assertIsSelected()
            capture("servers-${size.suffix}")
            catalogItem("Нидерланды").performClick()
            val city = "Амстердам 02"
            val item = compose.onNodeWithText(city).performScrollTo().assertIsDisplayed()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // The root above the dialog marker resolves to the activity window.
                // Capture the actual sheet window after entrance and scroll have settled.
                val sheet = compose.onNode(isDialog() and hasAnyDescendant(hasText(city)))
                compose.mainClock.advanceTimeBy(600)
                compose.waitForIdle()
                sheet.assertIsDisplayed()
                item.assertIsDisplayed()
                capture("cities-${size.suffix}", sheet)
            }
            item.performClick()
            compose.runOnIdle { assertEquals("nl2", selection) }
            val chip = compose.onNode(
                hasText(strings.getString(R.string.filter_mobile_allowlist)) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected),
            )
            chip.performScrollTo().performClick()
            chip.assertIsSelected()
            catalogItem("Сервер 1").performClick()
            compose.runOnIdle { assertEquals("mobile1", selection) }
            compose.onNodeWithText("Сервер 1").assertIsSelected().assertIsDisplayed()
            capture("mobile-${size.suffix}")
        }
    }

    @Test fun liveSessionHistoryPeriodsAndAppUsage() {
        var exports = 0
        mount(AppTab.STATS) { modifier, nested ->
            val today = remember { LocalDate.now() }
            val speed = remember {
                val now = System.currentTimeMillis()
                List(60) { i ->
                    SpeedSample((12 + ((i * 13 + i * i) % 70)) * 125_000L, (1 + i % 11) * 125_000L, now - (60 - i) * 1000L)
                }
            }
            StatsScreen(
                modifier = modifier,
                vpn = VpnSnapshot(
                    state = VpnConnectionState.CONNECTED, connectedDurationSeconds = 2538,
                    downloadBytesPerSecond = 6_075_000L, uploadBytesPerSecond = 1_025_000L,
                    downloadedBytes = 1_975_684_301L, uploadedBytes = 132_120_576L,
                ),
                liveSpeedHistory = speed,
                trafficHistory = List(30) { i ->
                    DailyTraffic(today.minusDays(29L - i).toString(), (1 + i * 5 % 9) * 500_000_000L, 300_000_000L)
                },
                perAppTraffic = listOf("Браузер", "Музыка", "Сообщения", "Карты", "Почта").mapIndexed { i, label ->
                    AppTrafficUsage("example.app$i", label, null, 800_000_000L shr i, 12_000_000L)
                },
                onRunDiagnostics = {}, onAnalyzeAppTraffic = {}, onResetPerAppTrafficBaseline = {},
                onClearTrafficHistory = {}, onExportTrafficHistory = { exports++ },
                onHome = {}, onStatsNestedChanged = nested,
            )
        }
        for (size in sizes) {
            compose.runOnIdle { viewport = size }
            text(R.string.speed).assertIsDisplayed()
            capture("stats-${size.suffix}")
            compose.onNodeWithText("00:42:18").performScrollTo().assertIsDisplayed()
            description(R.string.stats_history).performScrollTo().performClick()
            text(R.string.traffic_history_7d).assertIsSelected()
            capture("history-${size.suffix}")
            text(R.string.traffic_history_30d).performClick().assertIsSelected()
            capture("month-${size.suffix}")
            description(R.string.traffic_history_export_btn).performClick()
            description(R.string.ui_back).performClick()
            text(R.string.stats_apps).performScrollTo().assertIsDisplayed().performClick()
            catalogItem("Браузер")
            capture("apps-${size.suffix}")
            description(R.string.ui_back).performClick()
        }
        compose.runOnIdle { assertEquals(sizes.size, exports) }
    }

    @Composable
    private fun Catalog(modifier: Modifier, selected: (String) -> Unit) {
        var filter by remember { mutableStateOf(ServerFilterType.ALL) }
        var chosen by remember { mutableStateOf<String?>(null) }
        val servers = remember {
            (1..4).map { server("nl$it", "NL", "Нидерланды · Амстердам 0$it") } +
                listOf("DE", "FI", "FR", "GB", "SE", "PL", "CH", "IT").map { server(it, it, it) } +
                (1..3).map { server("mobile$it", "XX", "Сервер $it", TunnelServerCategory.MOBILE) }
        }
        ServersScreen(
            modifier = modifier, mobileTraffic = TrafficSummary(2_576_980_377L, 10_737_418_240L),
            profile = PreparedTunnelProfile(1, "test", "synthetic", "2026-01-01T00:00:00Z", servers = servers),
            advancedMode = false, selectedServerId = chosen, vpn = VpnSnapshot(), onReconnectAll = {},
            loading = false, selectingAutomatic = false, canRefresh = true, onRefresh = {},
            onServerSelected = { chosen = it; selected(it) }, onCountrySelected = {}, onYandexSetup = {},
            yandexAvailable = false, automaticServer = chosen == null, onAutomaticServer = { chosen = null },
            serverPings = servers.mapIndexed { i, node -> node.id to (28L + 4 * i) }.toMap(),
            serverMaintenance = emptyMap(), serverLoad = servers.associate { it.id to 0.3 },
            pingingServers = false, favoriteServerIds = setOf("nl1", "FI"), onToggleFavorite = {},
            searchQuery = "", onSearchQueryChanged = {}, filterType = filter, onFilterChanged = { filter = it },
        )
    }

    private fun server(id: String, code: String, name: String, category: TunnelServerCategory = TunnelServerCategory.REGULAR) =
        TunnelServer(
            id, id, name, code, category = category,
            outbound = buildJsonObject {
                put("protocol", "vless")
                put("settings", buildJsonObject {
                    put("vnext", buildJsonArray {
                        add(buildJsonObject { put("address", "$id.example.org"); put("port", 443) })
                    })
                })
            },
        )

    private fun mount(tab: AppTab, content: @Composable (Modifier, (Boolean) -> Unit) -> Unit) {
        assertEquals("Use HotSwitchTestRunner", Application::class.java, app.javaClass)
        compose.setContent {
            val size = viewport
            key(size) {
                val context = remember { localized(size) }
                var nested by remember { mutableStateOf(false) }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth.toFloat() / size.width, constraints.maxHeight.toFloat() / size.height)
                    CompositionLocalProvider(
                        LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                        LocalDensity provides Density(density, size.font),
                    ) {
                        LevikTheme(size.theme) {
                            Surface(
                                Modifier.size(size.width.dp, size.height.dp).consumeWindowInsets(WindowInsets.safeDrawing)
                                    .testTag("serverstats"),
                                color = MaterialTheme.colorScheme.background,
                                contentColor = MaterialTheme.colorScheme.onBackground,
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    content(Modifier.weight(1f)) { nested = it }
                                    if (!nested) AppNavigationBar(tab) {}
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun localized(size: Viewport) = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("ru"))
        fontScale = size.font
        screenWidthDp = size.width
        screenHeightDp = size.height
    })

    private fun text(id: Int) = compose.onNodeWithText(strings.getString(id))
    private fun description(id: Int) = compose.onNodeWithContentDescription(strings.getString(id))

    private fun catalogItem(label: String): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        return compose.onNodeWithText(label).assertIsDisplayed()
    }

    private fun capture(name: String, node: SemanticsNodeInteraction = compose.onNodeWithTag("serverstats")) {
        val directory = File(app.filesDir, "serverstats").apply { mkdirs() }
        val bitmap = node.captureToImage().asAndroidBitmap()
        File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
