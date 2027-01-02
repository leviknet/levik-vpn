package com.leviknet.vpn.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.core.content.ContextCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.R
import com.leviknet.vpn.core.auth.ChallengeAuthorization
import com.leviknet.vpn.core.auth.DeepLinkRouter
import com.leviknet.vpn.core.auth.ActivationCodeParser
import com.leviknet.vpn.core.logger.LogEntry
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.core.network.MobileAccountResponse
import com.leviknet.vpn.core.network.SubscriptionSummary
import com.leviknet.vpn.core.network.TrafficSummary
import com.leviknet.vpn.core.network.WhitelistMode
import com.leviknet.vpn.core.platform.AnnouncementLevel
import com.leviknet.vpn.core.platform.AppAnnouncement
import com.leviknet.vpn.data.AntiDpiPreset
import com.leviknet.vpn.data.DnsProvider
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.SessionStatus
import com.leviknet.vpn.data.SplitTunnelMode
import com.leviknet.vpn.data.AppAdBlockMode
import com.leviknet.vpn.data.AppAdBlockSettings
import com.leviknet.vpn.data.SplitTunnelPackageList
import com.leviknet.vpn.data.AppIcon
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.data.isActiveAt
import com.leviknet.vpn.ui.theme.*
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.EffectiveRoutingProfile
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnFailure
import com.leviknet.vpn.vpn.ExternalPoolProgress
import com.leviknet.vpn.vpn.VpnSnapshot
import com.leviknet.vpn.vpn.InternetCheck
import com.leviknet.vpn.vpn.connectionCheck
import com.leviknet.vpn.vpn.title
import com.leviknet.vpn.ui.diagnosis.ConnectionRepair
import com.leviknet.vpn.ui.diagnosis.RepairAction
import com.leviknet.vpn.vpn.HotSwitchPhase
import com.leviknet.vpn.vpn.SmartSwitchReason
import com.leviknet.vpn.vpn.smartProtocolLabel
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.createYandexGuestIntent
import com.leviknet.vpn.vpn.isMobileServer
import com.leviknet.vpn.vpn.localizedName
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import com.leviknet.vpn.core.network.ReferralSummary
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun LevikVpnApp(viewModel: AppViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sharing by com.leviknet.vpn.core.sharing.SharingStateStore.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val problem = state.problem ?: state.message?.asProblem()
    val message = state.message?.takeIf { it.asProblem() == null }?.localized()
    val context = LocalContext.current
    val yandexGuestLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val documentUrl = result.data?.getStringExtra("documentUrl")
            val providerAuth = result.data?.getStringExtra("providerAuth")
            if (documentUrl != null && providerAuth != null) viewModel.installYandexDocument(documentUrl, providerAuth)
        }
    }
    val trafficHistoryShareTitle = stringResource(R.string.traffic_history_export_title)
    val logsShareTitle = stringResource(R.string.logs_viewer_title)

    var showPauseDialog by remember { mutableStateOf(false) }
    var showAntiDpiDialog by remember { mutableStateOf(false) }
    var showSplitTunnelDialog by remember { mutableStateOf(false) }
    var showAdBlockDialog by rememberSaveable { mutableStateOf(false) }
    var showAdBlockApps by rememberSaveable { mutableStateOf(false) }
    var editAdBlockPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingInstalledAppsAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showAppSelectorDialog by remember { mutableStateOf(false) }
    var showGameDialog by remember { mutableStateOf(false) }
    var showGameAppSelectorDialog by remember { mutableStateOf(false) }
    var showDnsDialog by remember { mutableStateOf(false) }
    var showAppIconDialog by remember { mutableStateOf(false) }
    var showCustomRoutingDialog by remember { mutableStateOf(false) }
    var showRoutingPresetDialog by remember { mutableStateOf(false) }
    var showWifiProtectionDialog by remember { mutableStateOf(false) }
    var showKillSwitchDialog by remember { mutableStateOf(false) }
    var showLogsDialog by remember { mutableStateOf(false) }
    var showDevicesDialog by remember { mutableStateOf(false) }
    var showActivationScanner by remember { mutableStateOf(false) }
    // Device pairing, both ways: DevicePairingUi.kt.
    var showQrLoginChoice by remember { mutableStateOf(false) }
    var showPairingCodeEntry by remember { mutableStateOf(false) }
    var showConnectDevice by remember { mutableStateOf(false) }
    var showActivationCodeEntry by remember { mutableStateOf(false) }
    var showRelinkLogin by rememberSaveable { mutableStateOf(false) }
    val hasCamera = remember(context) { context.hasCamera() }
    LaunchedEffect(state.session, showRelinkLogin) {
        if (state.session != SessionStatus.SignedOut && showRelinkLogin) showRelinkLogin = false
    }
    var showSharing by remember { mutableStateOf(false) }
    var showSharingScanner by remember { mutableStateOf(false) }
    var showBatteryHint by rememberSaveable { mutableStateOf(false) }
    val tetheringActive = !BuildConfig.IS_PLAY_DISTRIBUTION && com.leviknet.vpn.ui.sharing.rememberTetheringActive()
    var sharingHintDismissed by rememberSaveable { mutableStateOf(false) }
    // A dismissed hint comes back the next time the hotspot is switched on.
    LaunchedEffect(tetheringActive) { if (!tetheringActive) sharingHintDismissed = false }
    val sharingVpnConnected = state.vpn.state == VpnConnectionState.CONNECTED
    LaunchedEffect(sharingVpnConnected, state.tab, sharing.guest != null) {
        if (sharingVpnConnected && state.tab == AppTab.HOME && sharing.guest == null &&
            viewModel.consumeBatteryOptimizationHint()
        ) showBatteryHint = true
    }
    var sharingInvitation by remember { mutableStateOf<String?>(null) }
    var selectedSubscriptionForDevices by remember { mutableStateOf<SubscriptionSummary?>(null) }
    var showClearTrafficHistoryDialog by remember { mutableStateOf(false) }

    LaunchedEffect(message) {
        if (message != null) {
            viewModel.clearMessage()
            snackbarHostState.showSnackbar(message)
        }
    }

    val smartSwitch = state.smartSwitch
    val resources = LocalResources.current
    LaunchedEffect(smartSwitch) {
        if (smartSwitch != null) {
            viewModel.clearSmartSwitch()
            val servers = state.profile?.servers.orEmpty()
            val from = servers.firstOrNull { it.id == smartSwitch.fromServerId }?.localizedName(resources)
                ?: smartProtocolLabel(smartSwitch.fromProtocol)
            val to = servers.firstOrNull { it.id == smartSwitch.toServerId }?.localizedName(resources)
                ?: smartProtocolLabel(smartSwitch.toProtocol)
            val notice = if (!state.advancedMode) resources.getString(R.string.smart_auto_switched_simple) else when (smartSwitch.reason) {
                SmartSwitchReason.ALLOWLIST_ON -> resources.getString(R.string.smart_auto_allowlist_on, to)
                SmartSwitchReason.ALLOWLIST_NEXT -> resources.getString(R.string.smart_auto_allowlist_next, from, to)
                SmartSwitchReason.ALLOWLIST_OFF -> resources.getString(R.string.smart_auto_allowlist_off, to)
                else -> resources.getString(
                    R.string.smart_auto_switched,
                    smartProtocolLabel(smartSwitch.fromProtocol),
                    smartProtocolLabel(smartSwitch.toProtocol),
                )
            }
            snackbarHostState.showSnackbar(notice)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
        ) {
            when {
                !BuildConfig.IS_PLAY_DISTRIBUTION && sharing.guest != null -> {
                    com.leviknet.vpn.ui.sharing.SharingGuestScreen(sharing, onManage = { showSharing = true })
                }
                state.session == SessionStatus.Loading -> LoadingScreen()
                shouldShowLoginScreen(
                    session = state.session,
                    hasCachedProfile = state.profile != null,
                    login = state.login,
                    relinkRequested = showRelinkLogin,
                ) -> LoginScreen(
                    appIcon = state.appIcon,
                    login = state.login,
                    snackbarHostState = snackbarHostState,
                    hasCamera = hasCamera,
                    onTelegramLogin = viewModel::beginTelegramLogin,
                    onWebsiteLogin = if (shouldUseQrForWebsiteLogin(hasCamera)) {
                        viewModel::beginQrLogin
                    } else {
                        viewModel::beginWebsiteLogin
                    },
                    onQrLogin = { showQrLoginChoice = true },
                    onReceiveInternet = { showSharing = true },
                    onDeviceTrial = viewModel::activateDeviceTrial,
                    trialUsed = state.deviceTrialUsed,
                    trialRecommendation = viewModel::trialRecommendation,
                    onLteTrial = viewModel::activateLteTrial,
                    onFreeProxy = viewModel::openFreeProxyBot,
                    onOpenAgain = viewModel::openLoginUriAgain,
                    onOpenTelegram = viewModel::openLoginTelegram,
                    onRetry = viewModel::retryLogin,
                    onOtherWay = viewModel::cancelLogin,
                    onPrivacyPolicy = viewModel::openPrivacyPolicy,
                    onBackToOffline = if (state.profile != null) {
                        {
                            viewModel.cancelLogin()
                            showRelinkLogin = false
                        }
                    } else {
                        null
                    },
                )
                else -> MainContent(
                    state = state,
                    trafficMetrics = viewModel.trafficMetrics,
                    snackbarHostState = snackbarHostState,
                    onTabSelected = viewModel::selectTab,
                    onPreviousTab = viewModel::backToPreviousTab,
                    onConnect = viewModel::connectOrDisconnect,
                    onReconnectAll = viewModel::reconnectAllVpn,
                    onTrial = viewModel::activateLteTrial,
                    onOpenPauseVpn = { showPauseDialog = true },
                    onResumeVpn = viewModel::resumeVpn,
                    onServerSelected = viewModel::selectServer,
                    onCountrySelected = viewModel::selectCountry,
                    onYandexSetup = viewModel::openYandexSetup,
                    onRefresh = viewModel::refreshAccount,
                    onSupport = viewModel::openSupport,
                    onFreeProxy = viewModel::openFreeProxyBot,
                    onPrivacyPolicy = viewModel::openPrivacyPolicy,
                    onDeleteAccount = viewModel::openAccountDeletion,
                    onRelinkAccount = {
                        if (state.session == SessionStatus.SignedOut) showRelinkLogin = true
                    },
                    onLogout = viewModel::requestLogout,
                    onRoutingPresetSelected = viewModel::setRoutingPreset,
                    onOpenRoutingPreset = { showRoutingPresetDialog = true },
                    onAdvancedModeChanged = viewModel::setAdvancedMode,
                    onTurboCellularChanged = viewModel::setTurboCellular,
                    onOpenAntiDpi = { showAntiDpiDialog = true },
                    onAntiDpiChanged = viewModel::setAntiDpiEnabled,
                    onAutoHealingChanged = viewModel::setAutoHealingEnabled,
                    onOpenKillSwitch = { showKillSwitchDialog = true },
                    onOpenWifiProtection = { showWifiProtectionDialog = true },
                    onAutomaticServer = viewModel::selectAutomaticServer,
                    onSubscriptionSelected = viewModel::selectSubscription,
                    onSubscriptionShieldChanged = viewModel::setSubscriptionShield,
                    onToggleFavorite = viewModel::toggleFavoriteServer,
                    onSearchQueryChanged = viewModel::setServerSearchQuery,
                    onServerFilterChanged = viewModel::setServerFilter,
                    onRunDiagnostics = viewModel::runDiagnostics,
                    onRecheckInternet = viewModel::recheckInternet,
                    onRepair = viewModel::repairConnection,
                    onAnalyzeAppTraffic = {
                        if (viewModel.hasInstalledAppsConsent()) {
                            viewModel.loadPerAppTraffic(context.packageManager, context)
                        } else {
                            pendingInstalledAppsAction = {
                                viewModel.loadPerAppTraffic(context.packageManager, context)
                            }
                        }
                    },
                    onResetPerAppTrafficBaseline = {
                        viewModel.resetPerAppTrafficBaseline(context.packageManager, context)
                    },
                    onClearTrafficHistory = { showClearTrafficHistoryDialog = true },
                    onExportTrafficHistory = {
                        viewModel.exportTrafficHistory(
                            trafficHistoryShareTitle,
                        )
                    },
                    onScanActivation = { showConnectDevice = true },
                    onOpenDevices = { sub ->
                        selectedSubscriptionForDevices = sub
                        showDevicesDialog = true
                        viewModel.refreshDevices()
                    },
                    onOpenLogs = { showLogsDialog = true },
                    onOpenSplitTunneling = {
                        if (!viewModel.hasInstalledAppsConsent()) {
                            pendingInstalledAppsAction = {
                                viewModel.loadInstalledApps(context.packageManager)
                                showSplitTunnelDialog = true
                            }
                        } else {
                            viewModel.loadInstalledApps(context.packageManager)
                            showSplitTunnelDialog = true
                        }
                    },
                    onOpenAdBlock = {
                        val open = {
                            viewModel.loadInstalledApps(context.packageManager)
                            showAdBlockDialog = true
                        }
                        if (viewModel.hasInstalledAppsConsent()) open() else pendingInstalledAppsAction = open
                    },
                    onOpenGame = {
                        if (!viewModel.hasInstalledAppsConsent()) {
                            pendingInstalledAppsAction = {
                                viewModel.loadInstalledApps(context.packageManager)
                                showGameDialog = true
                            }
                        } else {
                            viewModel.loadInstalledApps(context.packageManager)
                            showGameDialog = true
                        }
                    },
                    onOpenDns = { showDnsDialog = true },
                    onThemeSelected = viewModel::setThemeMode,
                    onDynamicColorsChanged = viewModel::setUseDynamicColors,
                    onWifiProtectionChanged = viewModel::setAutoConnectUntrustedWifi,
                    onWebsiteSupport = viewModel::openWebsiteSupport,
                    onOpenAppIcon = { showAppIconDialog = true },
                    onOpenCustomRouting = { showCustomRoutingDialog = true },
                    onAutoConnectBootChanged = viewModel::setAutoConnectOnBoot,
                    onAutoFallbackChanged = viewModel::setAutoFallbackServer,
                    onAnonymousTelemetryChanged = viewModel::setAnonymousTelemetryEnabled,
                    onConnectionTelemetryChanged = viewModel::setConnectionTelemetryEnabled,
                    onWhitelistMapChanged = viewModel::setWhitelistMapEnabled,
                    onOpenWhitelistMap = viewModel::openWhitelistMap,
                    onShareReferralLink = viewModel::shareReferralLink,
                    onOpenFamily = viewModel.growth::openFamily,
                    onOpenPlans = { openDistributionPlans(viewModel) },
                    onCloseSubscriptionManagement = viewModel::closeSubscriptionManagement,
                    onRefreshSubscriptionManagement = viewModel::refreshSubscriptionManagement,
                    onPurchase = viewModel::purchaseAccess,
                    personalIpCard = { subscription ->
                        PersonalIpCard(
                            subscription = subscription,
                            methods = state.purchaseCatalog?.paymentMethods.orEmpty(),
                            loading = state.refreshing || state.purchaseLoading,
                            onRefresh = viewModel::refreshAccount,
                            onLoadMethods = viewModel::loadIpPaymentMethods,
                            onPurchase = viewModel::purchaseIp,
                            onOrders = { viewModel.openCabinet(com.leviknet.vpn.core.platform.CabinetTarget.ORDERS) },
                            onSupport = viewModel::openSupport,
                            onRoutes = { viewModel.openCabinet(com.leviknet.vpn.core.platform.CabinetTarget.RULES) },
                        )
                    },
                    onContinueOrder = viewModel::continueOrderPayment,
                    onRequestBatteryOptimization = viewModel::requestIgnoreBatteryOptimization,
                    batteryHint = {
                        if (sharingVpnConnected && showBatteryHint) {
                            BatteryOptimizationHint(
                                onOpen = {
                                    showBatteryHint = false
                                    viewModel.requestIgnoreBatteryOptimization()
                                },
                                onDismiss = { showBatteryHint = false },
                            )
                        }
                    },
                    onCheckForUpdates = viewModel::checkForUpdates,
                    onDismissAnnouncement = viewModel::dismissAnnouncement,
                    onOpenAnnouncementLink = viewModel::openAnnouncementLink,
                    onOpenCabinet = { viewModel.openCabinet() },
                    onSettingsSyncChanged = viewModel::setSettingsSyncEnabled,
                    onSharePresenceChanged = viewModel::setSharePresence,
                    onSleepAtHomeChanged = viewModel::setSleepAtHome,
                    sharingBanner = {
                        if (!BuildConfig.IS_PLAY_DISTRIBUTION) {
                            com.leviknet.vpn.ui.sharing.SharingHomeBanner(
                                snapshot = sharing,
                                hotspotHint = tetheringActive && sharingVpnConnected && !sharingHintDismissed,
                                onOpen = { showSharing = true },
                                onDismissHint = { sharingHintDismissed = true },
                            )
                        }
                    },
                    onOpenSharing = if (BuildConfig.IS_PLAY_DISTRIBUTION) null else ({ showSharing = true }),
                    onOpenRules = if (viewModel.rules.enabled) viewModel.rules::open else null,
                    remoteDevices = if (!viewModel.remoteAvailable) null else ({
                        RemoteDevicesCard(
                            remote = state.remote,
                            loading = state.remoteLoading,
                            failed = state.remoteFailed,
                            onRefresh = viewModel::refreshRemote,
                            onOpen = viewModel::openRemote,
                        )
                    }),
                    dropContent = viewModel.drop?.let { drop ->
                        @Composable {
                            val dropState by drop.state.collectAsStateWithLifecycle()
                            com.leviknet.vpn.ui.drop.DropCard(state = dropState, controller = drop)
                        }
                    },
                    dropDock = {
                        viewModel.drop?.let { drop ->
                            val dropState by drop.state.collectAsStateWithLifecycle()
                            com.leviknet.vpn.ui.drop.DropDock(state = dropState, controller = drop)
                        }
                    },
                )
            }
        }
    }

    if (showSharing && !BuildConfig.IS_PLAY_DISTRIBUTION && !showSharingScanner) {
        com.leviknet.vpn.ui.sharing.SharingDialog(
            snapshot = sharing,
            ownerConnected = state.vpn.state == VpnConnectionState.CONNECTED && sharing.guest == null,
            incomingInvitation = sharingInvitation,
            onReceive = { invitation ->
                sharingInvitation = null
                showSharing = false
                viewModel.connectSharingGuest(invitation)
            },
            onScan = { showSharingScanner = true },
            onDismiss = { showSharing = false; sharingInvitation = null },
        )
    }
    if (showSharingScanner && !BuildConfig.IS_PLAY_DISTRIBUTION) {
        ActivationScannerDialog(
            onCodeScanned = { code -> sharingInvitation = code; showSharingScanner = false; showSharing = true },
            onDismiss = { showSharingScanner = false },
            title = stringResource(R.string.sharing_scan),
            parseCode = { raw -> runCatching { com.leviknet.vpn.core.sharing.SharingInvitation.parse(raw); raw.trim() }.getOrNull() },
        )
    }

    ConnectionTelemetryNoticeDialog(
        visible = shouldShowConnectionTelemetryNotice(state),
        requiresConsent = BuildConfig.IS_PLAY_DISTRIBUTION,
        onOpenDetails = viewModel::openConnectionTelemetryDetails,
        onAnswer = viewModel::answerConnectionTelemetryNotice,
    )

    DistributionDataDisclosureDialog(
        disclosure = state.optionalDataDisclosure,
        onAccept = viewModel::acceptOptionalDataDisclosure,
        onDecline = viewModel::declineOptionalDataDisclosure,
    )

    val invite by viewModel.growth.invite.collectAsStateWithLifecycle()
    val familyState by viewModel.growth.family.collectAsStateWithLifecycle()
    LaunchedEffect(state.session) {
        if (state.session == SessionStatus.Authenticated) viewModel.growth.onSignedIn()
    }
    invite?.takeUnless { it.waitingForSignIn }?.let { inviteState ->
        com.leviknet.vpn.ui.growth.InviteDialog(
            state = inviteState,
            onAccept = viewModel.growth::claimInvite,
            onSignIn = {
                viewModel.growth.waitForSignIn()
                viewModel.selectTab(AppTab.PROFILE)
            },
            onRetry = viewModel.growth::loadInvitePreview,
            onOpenSubscriptions = {
                viewModel.growth.dismissInvite()
                viewModel.selectTab(AppTab.PROFILE)
            },
            onDismiss = viewModel.growth::dismissInvite,
        )
    }
    if (familyState.open) {
        com.leviknet.vpn.ui.growth.FamilyAndFriendsScreen(
            state = familyState,
            externalPurchasesEnabled = BuildConfig.EXTERNAL_PURCHASES_ENABLED,
            onClose = viewModel.growth::closeFamily,
            onRefresh = viewModel.growth::refreshFamily,
            onCreateInvite = viewModel.growth::createFamilyInvite,
            onRemoveMember = viewModel.growth::removeFamilyMember,
            onLeave = viewModel.growth::leaveFamily,
            onShare = { text -> viewModel.shareText("Levik VPN", text) },
            onOpenPlans = {
                viewModel.growth.closeFamily()
                viewModel.selectTab(AppTab.PROFILE)
                viewModel.openSubscriptionManagement()
            },
            onBuyGift = { viewModel.openCabinet(com.leviknet.vpn.core.platform.CabinetTarget.PLANS) },
            helpEnabled = viewModel.growth.helpEnabled,
            onSetHelp = viewModel.growth::setFamilyHelp,
            onSendHelp = viewModel.growth::sendFamilyHelp,
        )
    }

    viewModel.drop?.let { drop ->
        val dropState by drop.state.collectAsStateWithLifecycle()
        com.leviknet.vpn.ui.drop.DropDialogs(
            state = dropState,
            controller = drop,
            signedIn = state.session == SessionStatus.Authenticated,
        )
    }

    val rulesState by viewModel.rules.state.collectAsStateWithLifecycle()
    val serviceRoutesState by viewModel.serviceRoutesState.collectAsStateWithLifecycle()
    val serviceRouteExclusions by viewModel.serviceRouteExclusions.collectAsStateWithLifecycle()
    val serviceRouteDetail by viewModel.serviceRouteDetail.collectAsStateWithLifecycle()
    if (rulesState.open) {
        com.leviknet.vpn.ui.rules.RulesScreen(
            state = rulesState,
            routingPreset = state.routingPreset,
            onOpenRouting = { viewModel.rules.close(); showRoutingPresetDialog = true },
            onClose = viewModel.rules::close,
            onRefresh = viewModel.rules::refresh,
            onSetCategory = viewModel.rules::setCategory,
            onSetDomain = viewModel.rules::setDomain,
            onRemoveDomain = viewModel.rules::removeDomain,
            onOpenServiceRoutes = { viewModel.openCabinet(com.leviknet.vpn.core.platform.CabinetTarget.RULES) },
            serviceRouteState = serviceRoutesState,
            serviceRouteDetail = serviceRouteDetail,
            hasAppExclusions = serviceRouteExclusions,
            onOpenAppExclusions = { viewModel.rules.close(); showSplitTunnelDialog = true },
        )
    }
    rulesState.shared?.let { site ->
        com.leviknet.vpn.ui.rules.SharedSiteDialog(
            site = site,
            busy = rulesState.busy,
            error = rulesState.error,
            onChoose = viewModel.rules::applyShared,
            onDismiss = viewModel.rules::dismissShared,
        )
    }
    if (rulesState.sharedWithoutSite) {
        AlertDialog(
            onDismissRequest = viewModel.rules::dismissShared,
            text = { Text(stringResource(R.string.rules_shared_no_site)) },
            confirmButton = {
                TextButton(onClick = viewModel.rules::dismissShared) { Text(stringResource(R.string.rules_ok)) }
            },
        )
    }

    DistributionInstalledAppsDisclosure(
        visible = pendingInstalledAppsAction != null,
        onAccept = {
            viewModel.acceptInstalledAppsConsent()
            val action = pendingInstalledAppsAction
            pendingInstalledAppsAction = null
            action?.invoke()
        },
        onDecline = { pendingInstalledAppsAction = null },
    )

    if (state.showAppDataDisclosure) {
        var allowVpn by rememberSaveable { mutableStateOf(false) }
        LevikSheet(viewModel::declineAppDataDisclosure) {
            SheetTitle(stringResource(R.string.app_data_disclosure_title))
            LevikGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(stringResource(R.string.app_data_disclosure_body))
                    if (state.offerVpnDisclosureWithData) {
                        HorizontalDivider()
                        Text(stringResource(R.string.vpn_disclosure_body))
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .toggleable(allowVpn, role = Role.Checkbox, onValueChange = { allowVpn = it }),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(checked = allowVpn, onCheckedChange = null)
                            Text(stringResource(R.string.vpn_disclosure_allow_alongside))
                        }
                    }
                }
            }
            TextButton(onClick = viewModel::openPrivacyPolicy) {
                Text(stringResource(R.string.profile_privacy_policy))
            }
            LevikButton(stringResource(R.string.app_data_disclosure_accept), { viewModel.acceptAppDataDisclosure(allowVpn) })
            TextButton(onClick = viewModel::declineAppDataDisclosure, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.app_data_disclosure_decline))
            }
        }
    }

    if (state.showVpnDisclosure) {
        LevikSheet(viewModel::declineVpnDisclosure) {
            ProfileHero(R.drawable.lv_shield_check, stringResource(R.string.vpn_disclosure_title), compact = true)
            LevikGroup {
                Text(
                    stringResource(R.string.vpn_disclosure_body), Modifier.padding(18.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Spacer(Modifier.height(20.dp))
            LevikButton(stringResource(R.string.vpn_disclosure_accept), viewModel::acceptVpnDisclosure)
            TextButton(onClick = viewModel::declineVpnDisclosure, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.vpn_disclosure_decline))
            }
        }
    }

    if (state.showRelayIntroduction) {
        RelayConnectionGuideDialog(
            onDismiss = viewModel::dismissRelayIntroduction,
            onContinue = viewModel::confirmRelayIntroduction,
        )
    }

    if (state.showYandexSetup) {
        YandexSetupDialog(
            initialUrl = state.yandexDocumentUrl,
            telemost = state.yandexSetupTelemost,
            onSaveTelemost = viewModel::saveTelemostLink,
            onDismiss = viewModel::dismissYandexSetup,
            onOpenGuest = { documentUrl ->
                val intent = createYandexGuestIntent(context, documentUrl)
                if (intent != null) {
                    viewModel.dismissYandexSetup()
                    yandexGuestLauncher.launch(intent)
                } else {
                    viewModel.yandexGuestUnavailable()
                }
            },
        )
    }

    if (state.showLteWhitelistWarning) {
        AlertDialog(
            onDismissRequest = viewModel::dismissLteWhitelistWarning,
            title = { Text(stringResource(R.string.lte_whitelist_warning_title)) },
            text = { Text(stringResource(R.string.lte_whitelist_warning_body)) },
            confirmButton = {
                Button(onClick = viewModel::confirmLteWhitelistWarning) {
                    Icon(
                        painter = painterResource(R.drawable.ic_power),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.lte_whitelist_connect_anyway))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissLteWhitelistWarning) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (state.showAllowlistRequiredWarning) {
        AlertDialog(
            onDismissRequest = viewModel::dismissAllowlistRequiredWarning,
            title = { Text(stringResource(R.string.allowlist_required_title)) },
            text = { Text(stringResource(R.string.allowlist_required_body)) },
            confirmButton = {
                Button(onClick = viewModel::confirmAllowlistConnectionAttempt) {
                    Text(stringResource(R.string.allowlist_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissAllowlistRequiredWarning) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (state.showLogoutConfirmation) {
        AlertDialog(
            onDismissRequest = viewModel::cancelLogout,
            title = { Text(stringResource(R.string.profile_logout_confirm_title)) },
            text = { Text(stringResource(R.string.profile_logout_confirm_body)) },
            confirmButton = {
                Button(onClick = viewModel::confirmLogout) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelLogout) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val isMobileServer = (state.vpn.state == VpnConnectionState.CONNECTED &&
        state.vpn.effectiveRoutingProfile == EffectiveRoutingProfile.LTE) ||
        state.profile?.servers?.firstOrNull { it.id == displayedServerId(state) }?.isMobileServer() == true

    if (showRoutingPresetDialog) {
        RoutingPresetDialog(
            currentPreset = state.routingPreset,
            onRules = if (viewModel.rules.enabled && state.session == SessionStatus.Authenticated) {
                {
                    showRoutingPresetDialog = false
                    viewModel.rules.open()
                }
            } else null,
            isMobileServer = isMobileServer,
            onPresetSelected = {
                viewModel.setRoutingPreset(it)
                showRoutingPresetDialog = false
            },
            onDismiss = { showRoutingPresetDialog = false },
        )
    }

    if (showAntiDpiDialog) {
        AntiDpiDialog(
            enabled = state.antiDpiEnabled,
            currentPreset = state.antiDpiPreset,
            customPackets = state.antiDpiPackets,
            customLength = state.antiDpiLength,
            customInterval = state.antiDpiInterval,
            onPresetSelected = { preset ->
                viewModel.setAntiDpiPreset(preset)
                showAntiDpiDialog = false
            },
            onCustomParamsChanged = { packets, length, interval ->
                viewModel.setAntiDpiCustomParams(packets, length, interval)
                showAntiDpiDialog = false
            },
            onEnabledChanged = { enabled ->
                viewModel.setAntiDpiEnabled(enabled)
                showAntiDpiDialog = false
            },
            onDismiss = { showAntiDpiDialog = false },
        )
    }

    if (showSplitTunnelDialog) {
        SplitTunnelModeDialog(
            currentMode = state.splitTunnelMode,
            selectedCount = state.splitTunnelPackages.size,
            onModeSelected = { mode ->
                viewModel.setSplitTunnelMode(mode)
            },
            onSelectApps = {
                showAppSelectorDialog = true
            },
            onDismiss = { showSplitTunnelDialog = false },
        )
    }

    if (showAppSelectorDialog) {
        AppSelectorDialog(
            apps = state.installedApps,
            selectedPackages = state.splitTunnelPackages,
            onTogglePackage = viewModel::toggleSplitTunnelPackage,
            onImportPackages = viewModel::importSplitTunnelPackages,
            onDismiss = { showAppSelectorDialog = false },
        )
    }

    if (showAdBlockDialog) {
        AdBlockModeDialog(
            settings = state.appAdBlock,
            catalogAvailable = state.adBlockCatalogAvailable,
            onModeSelected = viewModel::setAppAdBlockMode,
            onSelectApps = { showAdBlockApps = true },
            onDismiss = { showAdBlockDialog = false },
        )
    }

    if (showAdBlockApps) {
        val game = (state.vpn.engine ?: state.profile?.servers?.firstOrNull { it.id == displayedServerId(state) }?.engine) ==
            TunnelEngineKind.LEVIK_GAME
        val (mode, routedPackages) = if (game) SplitTunnelMode.ALLOWED to state.gamePackages else
            com.leviknet.vpn.vpn.withAccountDirectApps(
                state.splitTunnelMode, state.splitTunnelPackages,
                if (BuildConfig.IS_PLAY_DISTRIBUTION) emptyList() else state.profile?.directApps.orEmpty(),
            )
        AppSelectorDialog(
            apps = state.installedApps,
            selectedPackages = state.appAdBlock.packages,
            onTogglePackage = viewModel::toggleAppAdBlockPackage,
            onImportPackages = viewModel::importAppAdBlockPackages,
            onDismiss = { showAdBlockApps = false },
            title = stringResource(
                if (state.appAdBlock.mode == AppAdBlockMode.ALL_EXCEPT) R.string.ad_block_exclusions else R.string.ad_block_applications,
            ),
            note = stringResource(R.string.ad_block_scope),
            appDetail = { item ->
                if (state.appAdBlock.includes(item.packageName)) {
                    if (!com.leviknet.vpn.core.platform.AppCatalogPolicy.goesThroughVpn(mode, routedPackages, item.packageName)) {
                        Text(
                            stringResource(R.string.ad_block_app_bypasses),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(onClick = { editAdBlockPackage = item.packageName }) {
                        Text(stringResource(R.string.ad_block_custom_domains))
                    }
                }
            },
        )
    }

    editAdBlockPackage?.let { packageName ->
        AdBlockDomainsDialog(
            app = state.installedApps.firstOrNull { it.packageName == packageName }?.label ?: packageName,
            stored = state.appAdBlock.customDomains[packageName].orEmpty(),
            onSave = { input ->
                viewModel.setCustomAdBlockDomains(packageName, input).also { if (it) editAdBlockPackage = null }
            },
            onDismiss = { editAdBlockPackage = null },
        )
    }

    val gameConfig = state.profile?.servers?.firstOrNull { it.engine == TunnelEngineKind.LEVIK_GAME }?.gameConfig
    if (showGameDialog && gameConfig != null) {
        val gameConnected = state.vpn.state == VpnConnectionState.CONNECTED && state.vpn.engine == TunnelEngineKind.LEVIK_GAME
        GameSettingsDialog(
            config = gameConfig,
            carrier = state.gameCarrier.takeIf { gameConnected },
            selectedCount = state.gamePackages.size,
            exitId = state.gameExitId,
            status = state.gameStatus.takeIf { gameConnected },
            onSelectApps = { showGameAppSelectorDialog = true },
            onExitSelected = viewModel::setGameExit,
            onServers = { showGameDialog = false; viewModel.selectTab(AppTab.SERVERS) },
            onDismiss = { showGameDialog = false },
        )
    }

    if (showGameAppSelectorDialog) {
        AppSelectorDialog(
            // Only games: Levik Game is never a VPN for a browser or a proxy client.
            apps = state.installedApps.filter(InstalledAppItem::game),
            selectedPackages = state.gamePackages,
            onTogglePackage = viewModel::toggleGamePackage,
            onImportPackages = viewModel::importGamePackages,
            onDismiss = { showGameAppSelectorDialog = false },
            title = stringResource(R.string.game_select_apps, state.gamePackages.size),
            note = stringResource(R.string.game_select_apps_note),
        )
    }

    if (showDnsDialog) {
        DnsProviderDialog(
            currentProvider = state.dnsProvider,
            customIp = state.customDnsIpv4,
            useDoh = state.useDoh,
            customDohUrl = state.customDohUrl,
            onProviderSelected = viewModel::setDnsProvider,
            onCustomIpChanged = viewModel::setCustomDnsIpv4,
            onUseDohChanged = viewModel::setUseDoh,
            onCustomDohUrlChanged = viewModel::setCustomDohUrl,
            onDismiss = { showDnsDialog = false },
        )
    }

    if (showWifiProtectionDialog) {
        WifiProtectionDialog(
            autoConnect = state.autoConnectUntrustedWifi,
            trustedSsids = state.trustedWifiSsids,
            onAutoConnectChanged = viewModel::setAutoConnectUntrustedWifi,
            onAddTrusted = viewModel::addTrustedWifi,
            onRemoveTrusted = viewModel::removeTrustedWifi,
            onDismiss = { showWifiProtectionDialog = false },
        )
    }

    if (showKillSwitchDialog) {
        KillSwitchDialog(
            enabled = state.killSwitchEnabled,
            onEnabledChanged = viewModel::setKillSwitchEnabled,
            onOpenSettings = {
                val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(intent) }
                showKillSwitchDialog = false
            },
            onDismiss = { showKillSwitchDialog = false },
        )
    }

    if (showAppIconDialog) {
        AppIconDialog(
            currentIcon = state.appIcon,
            onIconSelected = viewModel::setAppIcon,
            onDismiss = { showAppIconDialog = false },
        )
    }

    if (showCustomRoutingDialog) {
        CustomRoutingDialog(
            directDomains = state.customDirectDomains,
            proxyDomains = state.customProxyDomains,
            onAddDirect = viewModel::addCustomDirectDomain,
            onRemoveDirect = viewModel::removeCustomDirectDomain,
            onAddProxy = viewModel::addCustomProxyDomain,
            onRemoveProxy = viewModel::removeCustomProxyDomain,
            onDismiss = { showCustomRoutingDialog = false },
        )
    }

    if (showLogsDialog) {
        LogsViewerDialog(
            logs = viewModel.getLogs(),
            formattedLogs = viewModel.getFormattedLogs(),
            onClear = viewModel::clearLogs,
            onShare = { logText ->
                viewModel.shareText(logsShareTitle, logText)
            },
            onSendSupport = viewModel::openSupport,
            onDismiss = { showLogsDialog = false },
        )
    }

    if (state.session == SessionStatus.Authenticated) {
        state.approvalPrompt(java.time.Instant.now())?.let { approval ->
            SignInApprovalDialog(
                approval = approval,
                answering = state.answeringApproval,
                onAnswer = { number -> viewModel.answerApproval(approval.id, number) },
                onLater = { viewModel.hideApproval(approval.id) },
            )
        }
    }

    state.remoteDeviceId?.let { deviceId -> state.remote.devices.firstOrNull { it.deviceId == deviceId } }?.let { device ->
        val latest = state.remote.latestFor(device.deviceId)
        RemoteControlDialog(
            device = device,
            latest = latest,
            note = latest?.let { state.remote.notes[it.id] },
            sending = state.remoteSending,
            error = state.remoteError,
            onSend = viewModel::sendRemoteCommand,
            onOpenNote = viewModel::openRemoteNote,
            onDismiss = viewModel::closeRemote,
        )
    }

    state.directAppPrompt(java.time.Instant.now())?.let { suggestion ->
        DirectAppDialog(
            suggestion = suggestion,
            onRouteDirectly = { viewModel.routeAppDirectly(suggestion) },
            onKeepInVpn = { viewModel.keepAppInVpn(suggestion) },
            onDismiss = viewModel::postponeDirectApp,
        )
    }

    if (showPauseDialog) {
        PauseVpnDialog(
            onDismiss = { showPauseDialog = false },
            onPause = { minutes ->
                viewModel.pauseVpn(minutes)
                showPauseDialog = false
            },
        )
    }

    DistributionUpdateDialog(
        updateState = state.updateState,
        onDownload = viewModel::downloadAndInstallUpdate,
        onDismiss = viewModel::dismissUpdateDialog,
    )

    val installedNotes = state.installedReleaseNotes
    if (installedNotes != null && state.updateState == com.leviknet.vpn.core.update.UpdateState.Idle &&
        state.session != SessionStatus.Loading && state.login == LoginUiState.Idle &&
        !state.showAppDataDisclosure && !state.showVpnDisclosure && state.problem == null &&
        state.optionalDataDisclosure == null && pendingInstalledAppsAction == null && !shouldShowConnectionTelemetryNotice(state)
    ) {
        val language = LocalConfiguration.current.locales[0].language
        LevikSheet(viewModel::dismissInstalledReleaseNotes) {
            ProfileHero(
                R.drawable.lv_layers,
                stringResource(R.string.update_whats_new_title, BuildConfig.VERSION_NAME),
                compact = true,
            )
            Text(
                installedNotes.localized(language) ?: stringResource(R.string.update_whats_new_summary),
                modifier = Modifier.padding(vertical = 18.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
            )
            LevikButton(stringResource(R.string.close), viewModel::dismissInstalledReleaseNotes)
        }
    }

    val liveDeviceSubscription = state.account?.subscriptions
        ?.firstOrNull { it.uuid == selectedSubscriptionForDevices?.uuid }
    if (showDevicesDialog && liveDeviceSubscription != null) {
        SubscriptionDevicesDialog(
            subscription = liveDeviceSubscription,
            busy = state.refreshing,
            onRefresh = viewModel::refreshDevices,
            onConnect = {
                showDevicesDialog = false
                viewModel.retryProblem(AppProblem(ProblemReason.DEVICE_LIMIT, ProblemOperation.CONNECT, liveDeviceSubscription.uuid))
            },
            onRevokeDevice = viewModel::revokeDevice,
            onScanActivation = {
                showDevicesDialog = false
                showConnectDevice = true
            },
            onOpenPlans = {
                showDevicesDialog = false
                selectedSubscriptionForDevices = null
                openDistributionPlans(viewModel)
            },
            onDismiss = {
                showDevicesDialog = false
                selectedSubscriptionForDevices = null
            },
        )
    }

    if (showQrLoginChoice) {
        QrLoginChoiceDialog(
            hasCamera = hasCamera,
            onShowQr = {
                showQrLoginChoice = false
                viewModel.beginQrLogin()
            },
            onScan = {
                showQrLoginChoice = false
                showActivationScanner = true
            },
            onEnterCode = {
                showQrLoginChoice = false
                showPairingCodeEntry = true
            },
            onDismiss = { showQrLoginChoice = false },
        )
    }

    if (showPairingCodeEntry) {
        PairingCodeDialog(
            title = stringResource(R.string.pairing_login_code_title),
            description = stringResource(R.string.pairing_login_code_dialog_description),
            groups = 3,
            parse = com.leviknet.vpn.core.auth.ActivationCodeParser::parsePairingCode,
            onSubmit = { code ->
                showPairingCodeEntry = false
                viewModel.claimPairingCode(code)
            },
            onDismiss = { showPairingCodeEntry = false },
        )
    }

    if (showConnectDevice && state.session == SessionStatus.Authenticated) {
        ConnectDeviceDialog(
            hasCamera = hasCamera,
            onShowQr = {
                showConnectDevice = false
                viewModel.showDevicePairing()
            },
            onScan = {
                showConnectDevice = false
                showActivationScanner = true
            },
            onEnterCode = {
                showConnectDevice = false
                showActivationCodeEntry = true
            },
            onDismiss = { showConnectDevice = false },
        )
    }

    if (showActivationCodeEntry && state.session == SessionStatus.Authenticated) {
        PairingCodeDialog(
            title = stringResource(R.string.pairing_connect_code_title),
            description = stringResource(R.string.pairing_connect_code_dialog_description),
            groups = 4,
            parse = com.leviknet.vpn.core.auth.ActivationCodeParser::parseTyped,
            onSubmit = { code ->
                showActivationCodeEntry = false
                viewModel.authorizeActivation(code)
            },
            onDismiss = { showActivationCodeEntry = false },
        )
    }

    state.devicePairing?.takeIf { state.session == SessionStatus.Authenticated }?.let { pairing ->
        DevicePairingDialog(
            state = pairing,
            onRefresh = viewModel::showDevicePairing,
            onDismiss = viewModel::closeDevicePairing,
        )
    }

    if (showActivationScanner) {
        ActivationScannerDialog(
            onCodeScanned = { code ->
                showActivationScanner = false
                if (DeepLinkRouter.pairingToken(code) != null) {
                    viewModel.claimPairingUri(code)
                } else {
                    viewModel.requestActivation(code)
                }
            },
            onDismiss = { showActivationScanner = false },
        )
    }

    if (state.showExternalPairing && state.session == SessionStatus.SignedOut && !state.showAppDataDisclosure) {
        AlertDialog(
            onDismissRequest = viewModel::dismissExternalPairing,
            title = { Text(stringResource(R.string.pairing_link_confirm_title)) },
            text = { Text(stringResource(R.string.pairing_link_confirm_body)) },
            confirmButton = {
                Button(onClick = viewModel::confirmExternalPairing) {
                    Text(stringResource(R.string.pairing_link_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissExternalPairing) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    state.pendingActivationCode?.takeIf { state.session != SessionStatus.Loading && !state.showExternalPairing }?.let { code ->
        val signedIn = state.session == SessionStatus.Authenticated
        AlertDialog(
            onDismissRequest = viewModel::dismissActivation,
            title = { Text(stringResource(if (signedIn) R.string.activation_confirm_title else R.string.activation_sign_in_title)) },
            text = {
                Text(if (signedIn) stringResource(R.string.activation_confirm_body, code)
                    else stringResource(R.string.activation_sign_in_body))
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.dismissActivation()
                    if (signedIn) {
                        viewModel.authorizeActivation(code)
                    } else {
                        showRelinkLogin = true
                        if (!hasCamera) viewModel.beginQrLogin() else viewModel.beginWebsiteLogin()
                    }
                }) {
                    Text(stringResource(if (signedIn) R.string.activation_confirm_button else R.string.activation_sign_in_button))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissActivation) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (problem != null) {
        val subscription = problemSubscription(problem, state)
        ProblemDialog(
            problem = problem,
            subscription = subscription,
            busy = state.refreshing || state.purchaseLoading,
            onDismiss = viewModel::dismissProblem,
            onAction = { action ->
                viewModel.dismissProblem()
                when (action) {
                    ProblemAction.SCAN_QR -> {
                        if (state.session == SessionStatus.SignedOut) showRelinkLogin = true
                        showQrLoginChoice = true
                    }
                    ProblemAction.RETRY -> viewModel.retryProblem(problem)
                    ProblemAction.DEVICES -> {
                        selectedSubscriptionForDevices = subscription
                        showDevicesDialog = subscription != null
                        viewModel.refreshDevices()
                    }
                    ProblemAction.SUBSCRIPTIONS -> {
                        showDevicesDialog = false
                        if (state.session == SessionStatus.SignedOut) {
                            showRelinkLogin = true
                            if (shouldUseQrForWebsiteLogin(hasCamera)) viewModel.beginQrLogin() else viewModel.beginWebsiteLogin()
                        } else {
                            viewModel.selectTab(AppTab.PROFILE)
                        }
                    }
                    ProblemAction.PLANS -> {
                        showDevicesDialog = false
                        openDistributionPlans(viewModel)
                    }
                    ProblemAction.LOGIN -> {
                        if (state.session == SessionStatus.SignedOut) showRelinkLogin = true
                        if (shouldUseQrForWebsiteLogin(hasCamera)) viewModel.beginQrLogin() else viewModel.beginWebsiteLogin()
                    }
                    ProblemAction.SUPPORT -> viewModel.openSupport()
                    ProblemAction.SERVERS -> viewModel.selectTab(AppTab.SERVERS)
                    ProblemAction.DIAGNOSTICS -> {
                        viewModel.selectTab(AppTab.HOME)
                        viewModel.runDiagnostics()
                    }
                    ProblemAction.SETTINGS, ProblemAction.CLOCK -> {
                        val intent = if (action == ProblemAction.CLOCK) {
                            android.content.Intent(android.provider.Settings.ACTION_DATE_SETTINGS)
                        } else {
                            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package", context.packageName, null))
                        }
                        try {
                            context.startActivity(intent)
                        } catch (_: android.content.ActivityNotFoundException) {
                            viewModel.openSupport()
                        } catch (_: SecurityException) {
                            viewModel.openSupport()
                        }
                    }
                }
            },
        )
    }

    if (showClearTrafficHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearTrafficHistoryDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.traffic_history_clear_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.traffic_history_clear_confirm_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.clearTrafficHistory()
                        showClearTrafficHistoryDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.traffic_history_clear_btn), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearTrafficHistoryDialog = false },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    if (state.runningDiagnostics || state.diagnosticReport != null ||
        (state.helpRequested && state.session == SessionStatus.Authenticated)) {
        com.leviknet.vpn.ui.diagnosis.ConnectionHelpDialog(state, viewModel)
    }
}

@Composable
private fun LoadingScreen() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(130.dp))
        CircularProgressIndicator(Modifier.size(112.dp), strokeWidth = 2.dp)
    }
}

internal fun shouldShowLoginScreen(
    session: SessionStatus,
    hasCachedProfile: Boolean,
    login: LoginUiState,
    relinkRequested: Boolean,
): Boolean =
    session == SessionStatus.SignedOut &&
        (!hasCachedProfile || login != LoginUiState.Idle || relinkRequested)

internal enum class RelinkBackAction {
    CANCEL_LOGIN,
    EXIT_TO_OFFLINE,
    IGNORE,
}

internal fun resolveRelinkBackAction(login: LoginUiState): RelinkBackAction =
    when (login) {
        is LoginUiState.Waiting, LoginUiState.Expired -> RelinkBackAction.CANCEL_LOGIN
        LoginUiState.Idle -> RelinkBackAction.EXIT_TO_OFFLINE
        LoginUiState.Loading -> RelinkBackAction.IGNORE
    }

internal fun shouldUseQrForWebsiteLogin(hasCamera: Boolean): Boolean = !hasCamera

internal fun shouldShowActivationQr(
    waitingForQr: Boolean,
    hasCamera: Boolean,
    waitingForWebsite: Boolean,
): Boolean = waitingForQr || (!hasCamera && waitingForWebsite)

@Composable
internal fun LoginScreen(
    appIcon: AppIcon,
    login: LoginUiState,
    snackbarHostState: SnackbarHostState,
    hasCamera: Boolean = true,
    onTelegramLogin: () -> Unit,
    onWebsiteLogin: () -> Unit,
    onQrLogin: () -> Unit,
    onReceiveInternet: () -> Unit,
    onDeviceTrial: () -> Unit,
    trialUsed: Boolean,
    trialRecommendation: () -> WhitelistMode,
    onLteTrial: () -> Unit,
    onFreeProxy: () -> Unit,
    onOpenAgain: () -> Unit,
    onOpenTelegram: () -> Unit,
    onRetry: () -> Unit,
    onOtherWay: () -> Unit,
    onPrivacyPolicy: () -> Unit,
    onBackToOffline: (() -> Unit)? = null,
) {
    var showTrialChoice by remember { mutableStateOf(false) }
    var showSignInChoice by remember { mutableStateOf(false) }
    val waitingForApproval = (login as? LoginUiState.Waiting)?.approvalRequested == true
    val waitingForWebsite =
        (login as? LoginUiState.Waiting)?.authorization is ChallengeAuthorization.AccountActivation
    val waitingForQr = (login as? LoginUiState.Waiting)?.showQr == true
    val showActivationQr = shouldShowActivationQr(waitingForQr, hasCamera, waitingForWebsite)

    if (onBackToOffline != null) {
        BackHandler(enabled = true) {
            when (resolveRelinkBackAction(login)) {
                RelinkBackAction.CANCEL_LOGIN -> onOtherWay()
                RelinkBackAction.EXIT_TO_OFFLINE -> onBackToOffline()
                RelinkBackAction.IGNORE -> Unit
            }
        }
    }

    if (showTrialChoice) {
        var recommendation by remember { mutableStateOf(WhitelistMode.UNKNOWN) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                // Re-read the local cache only. Do not start a network probe or a background poll.
                try {
                    while (true) {
                        recommendation = trialRecommendation()
                        kotlinx.coroutines.delay(1_000)
                    }
                } finally {
                    recommendation = WhitelistMode.UNKNOWN
                }
            }
        }
        var selectedMobile by rememberSaveable { mutableStateOf(trialUsed) }
        LevikSheet({ showTrialChoice = false }) {
            SheetTitle(stringResource(R.string.ui_trial), stringResource(R.string.trial_choice_description))
            if (trialUsed) {
                Text(stringResource(R.string.trial_device_already_used), Modifier.padding(bottom = 14.dp))
            }
            Column(Modifier.selectableGroup()) {
                if (!trialUsed) {
                    LevikChoice(
                        R.drawable.lv_wifi, stringResource(R.string.trial_regular_title),
                        stringResource(R.string.trial_regular_description) +
                            if (recommendation == WhitelistMode.INACTIVE) "\n" + stringResource(R.string.trial_recommend_regular) else "",
                        !selectedMobile,
                    ) { selectedMobile = false }
                }
                LevikChoice(
                    R.drawable.lv_radio_tower, stringResource(R.string.trial_lte_title),
                    stringResource(R.string.trial_lte_description) +
                        if (recommendation == WhitelistMode.ACTIVE) "\n" + stringResource(R.string.trial_recommend_lte) else "",
                    selectedMobile,
                ) { selectedMobile = true }
            }
            Spacer(Modifier.height(10.dp))
            LevikButton(
                stringResource(if (selectedMobile) R.string.login_confirm_telegram else R.string.login_try_free),
                onClick = {
                    showTrialChoice = false
                    if (selectedMobile || trialUsed) onLteTrial() else onDeviceTrial()
                },
            )
        }
    }

    if (showSignInChoice) {
        LevikSheet({ showSignInChoice = false }) {
            SheetTitle(stringResource(R.string.ui_sign_in), stringResource(R.string.ui_login_choice))
            LevikGroup {
                LevikRow(R.drawable.lv_user_round, stringResource(R.string.ui_link), {
                    showSignInChoice = false
                    onWebsiteLogin()
                })
                ProfileDivider()
                LevikRow(R.drawable.lv_send, stringResource(R.string.login_confirm_telegram), {
                    showSignInChoice = false
                    onTelegramLogin()
                }, tint = MaterialTheme.colorScheme.tertiary)
                ProfileDivider()
                LevikRow(R.drawable.lv_qr_code, stringResource(R.string.login_qr), {
                    showSignInChoice = false
                    onQrLogin()
                }, tint = MaterialTheme.colorScheme.secondary)
            }
            Spacer(Modifier.height(16.dp))
            ProfileNote(R.drawable.lv_lock_keyhole, R.string.login_telegram_privacy_note)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val idle = login == LoginUiState.Idle
            val wide = maxWidth >= 600.dp && maxHeight < 520.dp && idle
            val artHeight = when {
                wide -> (maxHeight * .54f).coerceIn(100.dp, 256.dp)
                idle -> (maxHeight - 475.dp * LocalDensity.current.fontScale).coerceIn(144.dp, 338.dp)
                else -> 90.dp
            }
            val inset = if (maxWidth < 360.dp) 16.dp else 24.dp
            val title: @Composable () -> Unit = {
                WelcomeMark(appIcon, artHeight, idle)
                Column(Modifier.padding(horizontal = inset), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = when (login) {
                            is LoginUiState.Waiting -> stringResource(
                                if (waitingForQr) {
                                    R.string.login_waiting_qr
                                } else if (waitingForApproval) {
                                    R.string.login_waiting_approval
                                } else if (waitingForWebsite) {
                                    R.string.login_waiting_website
                                } else {
                                    R.string.login_waiting_telegram
                                },
                            )
                            LoginUiState.Expired -> stringResource(R.string.login_expired)
                            else -> stringResource(R.string.app_name)
                        },
                        style = if (idle) MaterialTheme.typography.displayMedium else MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (login is LoginUiState.Waiting) {
                            stringResource(
                                if (waitingForQr) {
                                    R.string.login_waiting_qr_description
                                } else if (waitingForApproval) {
                                    R.string.login_waiting_approval_description
                                } else if (waitingForWebsite) {
                                    R.string.login_waiting_website_description
                                } else {
                                    R.string.login_waiting_telegram_description
                                },
                            )
                        } else {
                            stringResource(if (idle) R.string.ui_welcome else R.string.login_description)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 23.sp,
                    )
                }
            }
            val actions: @Composable () -> Unit = {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = inset).padding(bottom = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (login is LoginUiState.Waiting) {
                        Spacer(Modifier.height(18.dp))
                        if (showActivationQr) {
                            val qrBitmap = remember(login.authorization.uri) {
                                activationQrBitmap(login.authorization.uri)
                            }
                            Image(
                                bitmap = qrBitmap.asImageBitmap(),
                                contentDescription = stringResource(R.string.login_qr_code_description),
                                modifier = Modifier
                                    .widthIn(max = 240.dp)
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(16.dp)),
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                        login.matchNumber?.let { number ->
                            LoginMatchNumber(
                                number = number,
                                hint = stringResource(
                                    if (waitingForApproval) R.string.login_waiting_approval_description else R.string.login_match_hint,
                                ),
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        ) {
                            Text(
                                text = login.authorization.code,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 3.sp,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (showActivationQr) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.login_qr_caption),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    Spacer(Modifier.height(if (wide) 10.dp else 28.dp))
                    when (login) {
                        LoginUiState.Loading -> CircularProgressIndicator()
                        is LoginUiState.Waiting -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (login.telegramUri != null) OutlinedButton(
                                onClick = onOpenTelegram,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = LevikDimensions.ButtonHeight),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_telegram),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.login_match_telegram), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            }
                            if (!waitingForQr) OutlinedButton(
                                onClick = onOpenAgain,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = LevikDimensions.ButtonHeight),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(
                                    stringResource(
                                        if (waitingForApproval) {
                                            R.string.login_confirm_website
                                        } else if (waitingForWebsite) {
                                            R.string.login_open_website_again
                                        } else {
                                            R.string.login_open_telegram_again
                                        },
                                    ),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            // A TV that shows its QR can still be signed in another way.
                            TextButton(onClick = onOtherWay, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.login_other_way))
                            }
                        }
                        LoginUiState.Expired -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = onRetry,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = LevikDimensions.ButtonHeight),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(stringResource(R.string.login_retry), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(onClick = onOtherWay, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.login_other_way))
                            }
                        }
                        LoginUiState.Idle -> {
                            LevikButton(stringResource(R.string.login_try_free), { showTrialChoice = true })
                            Spacer(Modifier.height(12.dp))
                            LevikButton(stringResource(R.string.login_sign_in), { showSignInChoice = true }, secondary = true)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    if (!BuildConfig.IS_PLAY_DISTRIBUTION) {
                        TextButton(onClick = onReceiveInternet) {
                            Icon(painterResource(R.drawable.lv_wifi), null, Modifier.size(19.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(stringResource(R.string.sharing_receive), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center)
                        }
                    }
                    TextButton(onClick = onFreeProxy) {
                        Icon(painterResource(R.drawable.lv_send), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.free_proxy_button), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center)
                    }
                    TextButton(onClick = onPrivacyPolicy) {
                        Text(stringResource(R.string.profile_privacy_policy), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                    }
                    if (onBackToOffline != null && login == LoginUiState.Idle) {
                        TextButton(
                            onClick = onBackToOffline,
                            modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
                        ) {
                            Text(stringResource(R.string.close))
                        }
                    }
                }
            }
            if (wide) {
                Row(Modifier.widthIn(max = 980.dp).fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) { title() }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { actions() }
                }
            } else {
                Column(
                    modifier = Modifier.widthIn(max = 520.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    title()
                    actions()
                }
            }
        }
    }
}

@Composable
private fun MainContent(
    state: AppUiState,
    trafficMetrics: kotlinx.coroutines.flow.StateFlow<VpnTrafficMetrics>,
    snackbarHostState: SnackbarHostState,
    onTabSelected: (AppTab) -> Unit,
    onPreviousTab: () -> Unit,
    onConnect: () -> Unit,
    onReconnectAll: () -> Unit,
    onTrial: () -> Unit,
    onOpenPauseVpn: () -> Unit,
    onResumeVpn: () -> Unit,
    onServerSelected: (String) -> Unit,
    onCountrySelected: (String) -> Unit,
    onYandexSetup: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSupport: () -> Unit,
    onFreeProxy: () -> Unit,
    onPrivacyPolicy: () -> Unit,
    onDeleteAccount: () -> Unit,
    onRelinkAccount: () -> Unit,
    onLogout: () -> Unit,
    onRoutingPresetSelected: (RoutingPreset) -> Unit,
    onOpenRoutingPreset: () -> Unit,
    onAdvancedModeChanged: (Boolean) -> Unit,
    onTurboCellularChanged: (Boolean) -> Unit,
    onOpenAntiDpi: () -> Unit,
    onAntiDpiChanged: (Boolean) -> Unit,
    onAutoHealingChanged: (Boolean) -> Unit,
    onOpenKillSwitch: () -> Unit,
    onOpenWifiProtection: () -> Unit,
    onAutomaticServer: () -> Unit,
    onSubscriptionSelected: (String) -> Unit,
    onSubscriptionShieldChanged: (String, Boolean) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onServerFilterChanged: (ServerFilterType) -> Unit,
    onRunDiagnostics: () -> Unit,
    onRecheckInternet: () -> Unit,
    onRepair: (RepairAction) -> Unit,
    onAnalyzeAppTraffic: () -> Unit,
    onResetPerAppTrafficBaseline: () -> Unit,
    onClearTrafficHistory: () -> Unit,
    onExportTrafficHistory: () -> Unit,
    onOpenDevices: (SubscriptionSummary) -> Unit,
    onScanActivation: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSplitTunneling: () -> Unit,
    onOpenAdBlock: () -> Unit,
    onOpenGame: () -> Unit,
    onOpenDns: () -> Unit,
    onThemeSelected: (ThemeMode) -> Unit,
    onDynamicColorsChanged: (Boolean) -> Unit,
    onWifiProtectionChanged: (Boolean) -> Unit,
    onWebsiteSupport: () -> Unit,
    onOpenAppIcon: () -> Unit,
    onOpenCustomRouting: () -> Unit,
    onAutoConnectBootChanged: (Boolean) -> Unit,
    onAutoFallbackChanged: (Boolean) -> Unit,
    onAnonymousTelemetryChanged: (Boolean) -> Unit,
    onConnectionTelemetryChanged: (Boolean) -> Unit,
    onWhitelistMapChanged: (Boolean) -> Unit,
    onOpenWhitelistMap: () -> Unit,
    onShareReferralLink: (String) -> Unit,
    onOpenFamily: () -> Unit,
    onOpenPlans: () -> Unit,
    onCloseSubscriptionManagement: () -> Unit,
    onRefreshSubscriptionManagement: () -> Unit,
    onPurchase: (String, String?, String?, Int?, String) -> Unit,
    personalIpCard: @Composable (SubscriptionSummary) -> Unit,
    onContinueOrder: (Long) -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    batteryHint: @Composable () -> Unit,
    onCheckForUpdates: () -> Unit,
    onDismissAnnouncement: (String) -> Unit,
    onOpenAnnouncementLink: (String) -> Unit,
    onOpenCabinet: () -> Unit,
    onSettingsSyncChanged: (Boolean) -> Unit,
    onSharePresenceChanged: (Boolean) -> Unit,
    onSleepAtHomeChanged: (Boolean) -> Unit,
    sharingBanner: @Composable () -> Unit = {},
    onOpenSharing: (() -> Unit)? = null,
    onOpenRules: (() -> Unit)? = null,
    remoteDevices: (@Composable () -> Unit)? = null,
    dropContent: (@Composable () -> Unit)? = null,
    /** LevikDrop above the tab bar, on every tab. */
    dropDock: @Composable () -> Unit = {},
) {
    val isTelevision = LocalConfiguration.current.uiMode and
        Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
    val profileState = androidx.compose.runtime.key(state.tab) {
        androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    }
    var showProfileSettings by rememberSaveable { mutableStateOf(false) }
    var showDrop by rememberSaveable { mutableStateOf(false) }
    var profileNested by remember { mutableStateOf(false) }
    var statsNested by remember { mutableStateOf(false) }
    val nested = when (state.tab) {
        AppTab.PROFILE -> profileNested || state.subscriptionManagementOpen
        AppTab.STATS -> statsNested
        else -> false
    }
    BackHandler(enabled = !nested && state.previousTab != null, onBack = onPreviousTab)
    BackHandler(
        enabled = state.tab == AppTab.PROFILE && state.subscriptionManagementOpen,
        onBack = onCloseSubscriptionManagement,
    )
    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = if (isTelevision) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
        snackbarHost = {
            Column(horizontalAlignment = Alignment.End) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) { dropDock() }
                SnackbarHost(snackbarHostState)
            }
        },
        bottomBar = {
            if (!isTelevision && !nested) {
                AppNavigationBar(
                    selected = state.tab,
                    onSelected = onTabSelected,
                )
            }
        },
    ) { padding ->
        val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
            when (state.tab) {
            AppTab.HOME -> HomeScreen(
                modifier = contentModifier,
                state = state,
                trafficMetrics = trafficMetrics,
                onRunDiagnostics = onRunDiagnostics,
                onRecheckInternet = onRecheckInternet,
                onRepair = onRepair,
                onConnect = onConnect,
                onReconnectAll = onReconnectAll,
                onTrial = onTrial,
                onOpenPauseVpn = onOpenPauseVpn,
                onResumeVpn = onResumeVpn,
                onSettings = { showProfileSettings = true; onTabSelected(AppTab.PROFILE) },
                onDrop = if (state.session != SessionStatus.Authenticated || dropContent == null) null else ({ showDrop = true; onTabSelected(AppTab.PROFILE) }),
                onStats = { onTabSelected(AppTab.STATS) },
                onServers = { onTabSelected(AppTab.SERVERS) },
                onOpenRoutingPreset = onOpenRoutingPreset,
                onDismissAnnouncement = onDismissAnnouncement,
                onOpenAnnouncementLink = onOpenAnnouncementLink,
                batteryHint = batteryHint,
                sharingBanner = sharingBanner,
            )
            AppTab.SERVERS -> ServersScreen(
                modifier = contentModifier,
                mobileTraffic = state.lteTraffic ?: state.mobileSubscriptionTraffic(),
                profile = state.profile,
                advancedMode = state.advancedMode,
                selectedServerId = displayedServerId(state),
                vpn = state.vpn,
                onReconnectAll = onReconnectAll,
                loading = state.refreshing,
                selectingAutomatic = state.selectingAutomatic,
                canRefresh = state.session == SessionStatus.Authenticated,
                onRefresh = onRefresh,
                onServerSelected = onServerSelected,
                onCountrySelected = onCountrySelected,
                onYandexSetup = onYandexSetup,
                yandexAvailable = state.yandexSupported && state.account?.subscriptions?.any {
                    it.uuid == (state.selectedSubscriptionId ?: state.profile?.subscriptionId) && it.capabilities.yandexRelay
                } == true,
                automaticServer = state.automaticServer,
                onAutomaticServer = onAutomaticServer,
                serverPings = state.serverPings,
                serverMaintenance = state.serverMaintenance,
                serverLoad = state.serverLoad,
                pingingServers = state.pingingServers,
                favoriteServerIds = state.favoriteServerIds,
                onToggleFavorite = onToggleFavorite,
                searchQuery = state.serverSearchQuery,
                onSearchQueryChanged = onSearchQueryChanged,
                filterType = state.serverFilter,
                onFilterChanged = onServerFilterChanged,
                levikStatus = state.levikStatus,
            )
            AppTab.STATS -> StatsScreen(
                modifier = contentModifier,
                vpn = state.vpn,
                trafficMetrics = trafficMetrics,
                trafficHistory = state.trafficHistory,
                perAppTraffic = state.perAppTraffic,
                onRunDiagnostics = onRunDiagnostics,
                onHome = { onTabSelected(AppTab.HOME) },
                onStatsNestedChanged = { statsNested = it },
                onAnalyzeAppTraffic = onAnalyzeAppTraffic,
                onResetPerAppTrafficBaseline = onResetPerAppTrafficBaseline,
                onClearTrafficHistory = onClearTrafficHistory,
                onExportTrafficHistory = onExportTrafficHistory,
            )
            AppTab.PROFILE -> if (state.subscriptionManagementOpen) {
                SubscriptionManagementScreen(
                    modifier = contentModifier,
                    account = state.account,
                    catalog = state.purchaseCatalog,
                    loading = state.purchaseLoading || state.refreshing,
                    onBack = onCloseSubscriptionManagement,
                    onRefresh = onRefreshSubscriptionManagement,
                    onPurchase = onPurchase,
                    personalIpCard = personalIpCard,
                    onContinueOrder = onContinueOrder,
                )
            } else profileState.SaveableStateProvider("profile") {
                ProfileScreen(
                    appIcon = state.appIcon,
                    modifier = contentModifier,
                    account = state.account,
                    profile = state.profile,
                    session = state.session,
                    login = state.login,
                    loading = state.refreshing,
                    onRefresh = onRefresh,
                    onSupport = onSupport,
                    onFreeProxy = onFreeProxy,
                    onPrivacyPolicy = onPrivacyPolicy,
                    onDeleteAccount = onDeleteAccount,
                    onRelinkAccount = onRelinkAccount,
                    onLogout = onLogout,
                    routingPreset = state.routingPreset,
                    isMobileServer = (state.vpn.state == VpnConnectionState.CONNECTED &&
                        state.vpn.effectiveRoutingProfile == EffectiveRoutingProfile.LTE) ||
                        state.profile?.servers?.firstOrNull { it.id == displayedServerId(state) }?.isMobileServer() == true,
                    onOpenRoutingPreset = onOpenRoutingPreset,
                    advancedMode = state.advancedMode,
                    onAdvancedModeChanged = onAdvancedModeChanged,
                    turboCellular = state.turboCellular,
                    onTurboCellularChanged = onTurboCellularChanged,
                    antiDpiPreset = state.antiDpiPreset,
                    antiDpiEnabled = state.antiDpiEnabled,
                    onOpenAntiDpi = onOpenAntiDpi,
                    onAntiDpiChanged = onAntiDpiChanged,
                    autoHealingEnabled = state.autoHealingEnabled,
                    onAutoHealingChanged = onAutoHealingChanged,
                    onOpenKillSwitch = onOpenKillSwitch,
                    onOpenWifiProtection = onOpenWifiProtection,
                    selectedSubscriptionId = state.selectedSubscriptionId,
                    subscriptionSelectionEnabled = state.vpn.state in setOf(
                        VpnConnectionState.DISCONNECTED,
                        VpnConnectionState.ERROR,
                    ),
                    onSubscriptionSelected = onSubscriptionSelected,
                    onSubscriptionShieldChanged = onSubscriptionShieldChanged,
                    onOpenDevices = onOpenDevices,
                    onScanActivation = onScanActivation,
                    splitTunnelMode = state.splitTunnelMode,
                    splitTunnelSelectedCount = state.splitTunnelPackages.size,
                    onOpenSplitTunneling = onOpenSplitTunneling,
                    onOpenAdBlock = onOpenAdBlock,
                    adBlockMode = state.appAdBlock.mode,
                    gameAvailable = state.profile?.servers?.any { it.engine == TunnelEngineKind.LEVIK_GAME } == true,
                    gameSelectedCount = state.gamePackages.size,
                    onOpenGame = onOpenGame,
                    dnsProvider = state.dnsProvider,
                    useDoh = state.useDoh,
                    onOpenDns = onOpenDns,
                    themeMode = state.themeMode,
                    onThemeSelected = onThemeSelected,
                    useDynamicColors = state.useDynamicColors,
                    onDynamicColorsChanged = onDynamicColorsChanged,
                    onProfileNestedChanged = { profileNested = it },
                    initialSettings = showProfileSettings,
                    onSettingsConsumed = { showProfileSettings = false },
                    initialDrop = showDrop,
                    onDropConsumed = { showDrop = false },
                    onWebsiteSupport = onWebsiteSupport,
                    onRunDiagnostics = onRunDiagnostics,
                    onHome = {
                        if (state.previousTab == AppTab.HOME) onPreviousTab()
                        else onTabSelected(AppTab.HOME)
                    },
                    killSwitchEnabled = state.killSwitchEnabled,
                    wifiProtectionEnabled = state.autoConnectUntrustedWifi,
                    trustedWifiCount = state.trustedWifiSsids.size,
                    onWifiProtectionChanged = onWifiProtectionChanged,
                    onOpenRules = onOpenRules,
                    onOpenSharing = onOpenSharing,
                    dropContent = dropContent,
                    onOpenAppIcon = onOpenAppIcon,
                    onOpenCustomRouting = onOpenCustomRouting,
                    customDirectCount = state.customDirectDomains.size,
                    customProxyCount = state.customProxyDomains.size,
                    autoConnectOnBoot = state.autoConnectOnBoot,
                    onAutoConnectBootChanged = onAutoConnectBootChanged,
                    autoFallbackServer = state.autoFallbackServer,
                    onAutoFallbackChanged = onAutoFallbackChanged,
                    anonymousTelemetryEnabled = state.anonymousTelemetryEnabled,
                    whitelistMapEnabled = state.whitelistMapEnabled,
                    onWhitelistMapChanged = onWhitelistMapChanged,
                    onOpenWhitelistMap = onOpenWhitelistMap,
                    onAnonymousTelemetryChanged = onAnonymousTelemetryChanged,
                    connectionTelemetryEnabled = state.connectionTelemetryEnabled,
                    onConnectionTelemetryChanged = onConnectionTelemetryChanged,
                    onShareReferralLink = onShareReferralLink,
                    onOpenFamily = onOpenFamily,
                    onOpenPlans = onOpenPlans,
                    onRequestBatteryOptimization = onRequestBatteryOptimization,
                    onCheckForUpdates = onCheckForUpdates,
                    onOpenLogs = onOpenLogs,
                    settingsSyncEnabled = state.settingsSyncEnabled,
                    settingsSyncedAt = state.settingsSyncedAt,
                    onSettingsSyncChanged = onSettingsSyncChanged,
                    sharePresence = state.sharePresence,
                    onSharePresenceChanged = onSharePresenceChanged,
                    sleepAtHome = state.sleepAtHome,
                    onSleepAtHomeChanged = onSleepAtHomeChanged,
                    onOpenCabinet = onOpenCabinet,
                    personalIpCard = personalIpCard,
                    remoteDevices = remoteDevices,
                )
            }
            }
        }
        if (isTelevision) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .safeDrawingPadding(),
            ) {
                TvNavigationRail(
                    selected = state.tab,
                    onSelected = onTabSelected,
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    tabContent(
                        Modifier
                            .fillMaxSize()
                            .widthIn(max = 1_200.dp),
                    )
                }
            }
        } else {
            Box(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                contentAlignment = Alignment.TopCenter,
            ) {
                tabContent(Modifier.widthIn(max = 680.dp))
            }
        }
    }
}

@Composable
private fun TvNavigationRail(
    selected: AppTab,
    onSelected: (AppTab) -> Unit,
) {
    val initialFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        initialFocus.requestFocus()
    }
    Surface(
        modifier = Modifier
            .fillMaxHeight()
            .padding(end = 12.dp),
        shape = RoundedCornerShape(LevikDimensions.CardRadius),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outline,
        ),
        shadowElevation = 4.dp,
    ) {
        NavigationRail(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            header = { Spacer(Modifier.height(12.dp)) },
        ) {
            NavigationDestination.entries.forEach { destination ->
                val isSelected = selected == destination.tab
                NavigationRailItem(
                    selected = isSelected,
                    onClick = { onSelected(destination.tab) },
                    modifier = if (isSelected) {
                        Modifier.focusRequester(initialFocus)
                    } else {
                        Modifier
                    },
                    icon = {
                        Icon(
                            painter = painterResource(destination.icon),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    label = {
                        Text(
                            text = stringResource(destination.label),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                        )
                    },
                    alwaysShowLabel = true,
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = LevikBlue,
                        selectedTextColor = LevikBlue,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        indicatorColor = LevikBlue.copy(alpha = 0.12f),
                    ),
                )
            }
        }
    }
}

private val AnnouncementWarning = Color(0xFFD97706)

@Composable
private fun AnnouncementBanner(
    announcement: AppAnnouncement,
    onDismiss: () -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val accent = when (announcement.level) {
        AnnouncementLevel.INFO -> LevikBlue
        AnnouncementLevel.WARNING -> AnnouncementWarning
        AnnouncementLevel.CRITICAL -> MaterialTheme.colorScheme.error
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_shield),
                contentDescription = null,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp),
                tint = accent,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = announcement.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = announcement.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                announcement.linkUrl?.let { url ->
                    TextButton(
                        onClick = { onOpenLink(url) },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.announcement_details), color = accent)
                    }
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(LevikDimensions.IconButtonSize),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.announcement_dismiss),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun HomeScreen(
    onRunDiagnostics: () -> Unit,
    onRecheckInternet: () -> Unit,
    onRepair: (RepairAction) -> Unit,
    modifier: Modifier,
    state: AppUiState,
    trafficMetrics: kotlinx.coroutines.flow.StateFlow<VpnTrafficMetrics>,
    onConnect: () -> Unit,
    onReconnectAll: () -> Unit,
    onTrial: () -> Unit,
    onOpenPauseVpn: () -> Unit,
    onResumeVpn: () -> Unit,
    onSettings: () -> Unit,
    onDrop: (() -> Unit)?,
    onStats: () -> Unit,
    onServers: () -> Unit,
    onOpenRoutingPreset: () -> Unit,
    onDismissAnnouncement: (String) -> Unit,
    onOpenAnnouncementLink: (String) -> Unit,
    batteryHint: @Composable () -> Unit,
    /** Hotspot hint or active-sharing status; emits nothing (not even spacing) otherwise. */
    sharingBanner: @Composable () -> Unit = {},
) {
    val isConnected = state.vpn.state == VpnConnectionState.CONNECTED
    val account = state.account
    val trialAvailable = account?.trial?.eligible == true
    val activeSubscriptions = account?.subscriptions.orEmpty().filter { it.isActiveAt(Instant.now()) }
    val currentSubscriptionId = state.profile?.subscriptionId ?: state.selectedSubscriptionId
    val currentSubscription = activeSubscriptions.firstOrNull { it.uuid == currentSubscriptionId }
        ?: activeSubscriptions.singleOrNull()

    ConnectionOverview(
        state, modifier, onSettings, onDrop, onConnect, onResumeVpn, onOpenPauseVpn, onServers,
        onOpenRoutingPreset, onStats,
        trafficMetrics = trafficMetrics,
        notices = {
            sharingBanner()
            state.announcements.forEach { announcement ->
                Spacer(Modifier.height(12.dp))
                AnnouncementBanner(
                    announcement = announcement,
                    onDismiss = { onDismissAnnouncement(announcement.id) },
                    onOpenLink = onOpenAnnouncementLink,
                )
            }
            if (state.whitelistMode == WhitelistMode.ACTIVE) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        LevikBlue.copy(alpha = 0.35f),
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = LevikBlue,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                if (currentSubscription?.capabilities?.whitelistRelay == false) {
                                    R.string.whitelist_plan_unsupported_banner
                                } else {
                                    R.string.whitelist_active_banner
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }
            val gameStatus = state.gameStatus
            if (isConnected && state.vpn.engine == TunnelEngineKind.LEVIK_GAME && gameStatus != null) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = androidx.compose.foundation.BorderStroke(1.dp, LevikBlue.copy(alpha = 0.35f)),
                ) {
                    GameStatusText(gameStatus, Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                }
            }
        },
        details = {
            HotSwitchNotice(state.vpn, onReconnectAll, Modifier.padding(top = 14.dp))

            state.vpn.failure?.let { failure ->
                Spacer(Modifier.height(14.dp))
                Text(
                    text = failure.localized(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                state.vpn.failureDetail?.let { detail ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.failure_detail_label, detail),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val check = state.vpn.connectionCheck()
            if (check != InternetCheck.VERIFIED && state.vpn.engine != TunnelEngineKind.LEVIK_GAME && !state.refreshing &&
                (isConnected || state.vpn.state == VpnConnectionState.ERROR || state.vpn.state == VpnConnectionState.LOCKDOWN ||
                    state.vpn.internetCheck == InternetCheck.OFFLINE)) {
                Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!BuildConfig.IS_PLAY_DISTRIBUTION) ConnectionRepair(state.vpn, state.automaticServer, onRepair, onServers)
                    if (check == InternetCheck.UNKNOWN || check == InternetCheck.OFFLINE || check == InternetCheck.BLOCKED) {
                        TextButton(onClick = onRecheckInternet) { Text(stringResource(R.string.internet_retry)) }
                    }
                    TextButton(onClick = onRunDiagnostics, enabled = !state.runningDiagnostics) {
                        Text(stringResource(if (check == InternetCheck.CHECKING)
                            R.string.internet_check else R.string.internet_help))
                    }
                }
            }
            if (check == InternetCheck.VERIFIED && !BuildConfig.IS_PLAY_DISTRIBUTION && state.vpn.repair != null) {
                ConnectionRepair(state.vpn, state.automaticServer, onRepair, onServers)
            }
            if (trialAvailable) {
                Spacer(Modifier.height(22.dp))
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                    elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp),
                ) {
                    Column(Modifier.padding(18.dp)) {
                        Text(
                            text = stringResource(R.string.trial_mobile_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.trial_mobile_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))
                        Button(
                            onClick = onTrial,
                            enabled = !state.refreshing && state.login !is LoginUiState.Loading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = LevikDimensions.ButtonHeight),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_shield),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.trial_mobile_activate),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
            batteryHint()
        },
    )
}

@Composable
private fun WelcomeMark(icon: AppIcon, height: androidx.compose.ui.unit.Dp, showRibbon: Boolean) {
    val light = MaterialTheme.colorScheme.background.luminance() > .5f
    val background = MaterialTheme.colorScheme.background
    val colorFilter = remember(light) {
        if (!light) null else ColorFilter.colorMatrix(
            ColorMatrix(floatArrayOf(
                0f, 0f, -1f, 0f, 255f,
                0f, -.8f, 0f, 0f, 255f,
                -.4f, 0f, 0f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            )),
        )
    }
    Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
        if (showRibbon) {
            Image(
                painterResource(R.drawable.levik_ribbon), null,
                modifier = Modifier.fillMaxSize().drawWithCache {
                    val mask = Brush.verticalGradient(
                        0f to background, .37f to Color.Transparent, .78f to Color.Transparent, 1f to background,
                    )
                    onDrawWithContent { drawContent(); drawRect(mask) }
                },
                contentScale = ContentScale.FillBounds,
                colorFilter = colorFilter,
                alpha = if (light) .62f else .94f,
            )
        }
        Image(
            painterResource(icon.foregroundResource), null,
            Modifier.size(height * .43f).scale(2.12f),
        )
    }
}

@Composable
private fun BatteryOptimizationHint(onOpen: () -> Unit, onDismiss: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp)) {
            Text(
                text = stringResource(R.string.battery_optimization_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.battery_optimization_later)) }
                TextButton(onClick = onOpen) { Text(stringResource(R.string.battery_optimization_open)) }
            }
        }
    }
}

@StringRes
internal fun routingModeLabel(preset: RoutingPreset, mobile: Boolean): Int = when (preset) {
    RoutingPreset.GLOBAL -> R.string.routing_preset_global_short
    RoutingPreset.BYPASS_RU -> if (mobile) R.string.routing_preset_mobile_short else R.string.routing_preset_bypass_short
    RoutingPreset.BLOCKED_ONLY -> R.string.routing_preset_blocked_short
}

@Composable
internal fun SignalBarsIndicator(
    pingMs: Long?,
    modifier: Modifier = Modifier,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val (bars, color) = when {
        pingMs == null -> 0 to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
        pingMs < 70 -> 4 to (if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A))
        pingMs < 140 -> 3 to (if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A))
        pingMs < 250 -> 2 to (if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706))
        else -> 1 to MaterialTheme.colorScheme.error
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        val heights = listOf(5.dp, 8.dp, 11.dp, 14.dp)
        heights.forEachIndexed { index, height ->
            val isBarActive = index < bars
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(height)
                    .clip(RoundedCornerShape(1.dp))
                    .background(
                        if (isBarActive) color
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    ),
            )
        }
    }
}

@Composable
internal fun ExternalPoolCheck(progress: ExternalPoolProgress) {
    val fraction by animateFloatAsState(
        targetValue = progress.checked.toFloat() / progress.total.coerceAtLeast(1),
        animationSpec = tween(240), label = "externalPoolProgress",
    )
    Surface(modifier = Modifier.widthIn(max = 390.dp).fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = LevikBlue.copy(alpha = 0.07f), border = androidx.compose.foundation.BorderStroke(1.dp, LevikBlue.copy(alpha = 0.2f))) {
        Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = LevikBlue)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.external_pool_progress, progress.checked, progress.total),
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.external_pool_cancel), style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun HotSwitchNotice(vpn: VpnSnapshot, onReconnectAll: () -> Unit, modifier: Modifier = Modifier) {
    if (vpn.state != VpnConnectionState.CONNECTED) return
    val change = vpn.hotSwitch
    val phase = displayedHotSwitchPhase(vpn) ?: return
    val target = change?.targetServerName?.displayName() ?: stringResource(R.string.hot_switch_target)
    val preferenceSaved = change?.preferenceSaved != false
    val warning = phase == HotSwitchPhase.FAILED || phase == HotSwitchPhase.UNCERTAIN ||
        phase == HotSwitchPhase.APPLIED && !preferenceSaved
    val title = when (phase) {
        HotSwitchPhase.PREPARING -> R.string.hot_switch_preparing_title
        HotSwitchPhase.APPLIED -> R.string.hot_switch_applied_title
        HotSwitchPhase.FAILED -> R.string.hot_switch_failed_title
        HotSwitchPhase.UNCERTAIN -> R.string.hot_switch_uncertain_title
    }
    val description = when (phase) {
        HotSwitchPhase.PREPARING -> if (vpn.mainSelectionCertain) stringResource(R.string.hot_switch_preparing_desc, target)
            else stringResource(R.string.hot_switch_preparing_unknown_desc)
        HotSwitchPhase.APPLIED -> stringResource(R.string.hot_switch_applied_desc, target)
        HotSwitchPhase.FAILED -> stringResource(R.string.hot_switch_failed_desc)
        HotSwitchPhase.UNCERTAIN -> stringResource(R.string.hot_switch_uncertain_desc)
    }
    Surface(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp,
            if (warning) MaterialTheme.colorScheme.error.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (phase == HotSwitchPhase.APPLIED && !preferenceSaved) {
                Text(stringResource(R.string.hot_switch_preference_not_saved), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            if (phase != HotSwitchPhase.PREPARING) {
                Text(stringResource(R.string.hot_switch_reconnect_desc), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onReconnectAll, enabled = change?.phase != HotSwitchPhase.PREPARING) {
                    Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.hot_switch_reconnect_all))
                }
            }
        }
    }
}

private fun String.displayName(): String = removePrefix("🚀").trimStart().ifBlank { this }

@Composable
internal fun ProfileScreen(
    appIcon: AppIcon,
    modifier: Modifier,
    account: MobileAccountResponse?,
    profile: PreparedTunnelProfile?,
    session: SessionStatus,
    login: LoginUiState,
    loading: Boolean,
    onRefresh: () -> Unit,
    onSupport: () -> Unit,
    onFreeProxy: () -> Unit,
    onPrivacyPolicy: () -> Unit,
    onDeleteAccount: () -> Unit,
    onRelinkAccount: () -> Unit,
    onLogout: () -> Unit,
    routingPreset: RoutingPreset,
    isMobileServer: Boolean = false,
    onOpenRoutingPreset: () -> Unit,
    advancedMode: Boolean,
    turboCellular: Boolean,
    onAdvancedModeChanged: (Boolean) -> Unit,
    onTurboCellularChanged: (Boolean) -> Unit,
    antiDpiPreset: AntiDpiPreset,
    antiDpiEnabled: Boolean,
    onOpenAntiDpi: () -> Unit,
    onAntiDpiChanged: (Boolean) -> Unit,
    autoHealingEnabled: Boolean,
    onAutoHealingChanged: (Boolean) -> Unit,
    onOpenKillSwitch: () -> Unit,
    onOpenWifiProtection: () -> Unit,
    selectedSubscriptionId: String?,
    subscriptionSelectionEnabled: Boolean,
    onSubscriptionSelected: (String) -> Unit,
    onSubscriptionShieldChanged: (String, Boolean) -> Unit,
    onOpenDevices: (SubscriptionSummary) -> Unit,
    onScanActivation: () -> Unit,
    splitTunnelMode: SplitTunnelMode,
    splitTunnelSelectedCount: Int,
    onOpenSplitTunneling: () -> Unit,
    onOpenAdBlock: () -> Unit,
    adBlockMode: AppAdBlockMode,
    gameAvailable: Boolean,
    gameSelectedCount: Int,
    onOpenGame: () -> Unit,
    dnsProvider: DnsProvider,
    useDoh: Boolean,
    onOpenDns: () -> Unit,
    themeMode: ThemeMode,
    onThemeSelected: (ThemeMode) -> Unit,
    useDynamicColors: Boolean,
    onDynamicColorsChanged: (Boolean) -> Unit,
    onProfileNestedChanged: (Boolean) -> Unit,
    initialSettings: Boolean = false,
    onSettingsConsumed: () -> Unit = {},
    initialDrop: Boolean = false,
    onDropConsumed: () -> Unit = {},
    onWebsiteSupport: () -> Unit,
    onRunDiagnostics: () -> Unit,
    onHome: () -> Unit,
    killSwitchEnabled: Boolean,
    wifiProtectionEnabled: Boolean,
    trustedWifiCount: Int,
    onWifiProtectionChanged: (Boolean) -> Unit,
    onOpenRules: (() -> Unit)?,
    onOpenSharing: (() -> Unit)?,
    dropContent: (@Composable () -> Unit)?,
    onOpenAppIcon: () -> Unit,
    onOpenCustomRouting: () -> Unit,
    customDirectCount: Int,
    customProxyCount: Int,
    autoConnectOnBoot: Boolean,
    onAutoConnectBootChanged: (Boolean) -> Unit,
    autoFallbackServer: Boolean,
    onAutoFallbackChanged: (Boolean) -> Unit,
    anonymousTelemetryEnabled: Boolean,
    whitelistMapEnabled: Boolean,
    onWhitelistMapChanged: (Boolean) -> Unit,
    onOpenWhitelistMap: () -> Unit,
    onAnonymousTelemetryChanged: (Boolean) -> Unit,
    connectionTelemetryEnabled: Boolean,
    onConnectionTelemetryChanged: (Boolean) -> Unit,
    onShareReferralLink: (String) -> Unit,
    onOpenFamily: () -> Unit,
    onOpenPlans: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onOpenLogs: () -> Unit,
    settingsSyncEnabled: Boolean,
    settingsSyncedAt: Long?,
    onSettingsSyncChanged: (Boolean) -> Unit,
    sharePresence: Boolean,
    onSharePresenceChanged: (Boolean) -> Unit,
    sleepAtHome: Boolean,
    onSleepAtHomeChanged: (Boolean) -> Unit,
    onOpenCabinet: () -> Unit,
    remoteDevices: (@Composable () -> Unit)?,
    personalIpCard: @Composable (SubscriptionSummary) -> Unit = {},
) {
    val authenticated = session == SessionStatus.Authenticated
    var showDeviceBinding by rememberSaveable(session) { mutableStateOf(false) }
    val activeSubscriptions = account?.subscriptions.orEmpty().filter { it.isActiveAt(Instant.now()) }
    val subscription = activeSubscriptions.firstOrNull { it.uuid == selectedSubscriptionId }
        ?: activeSubscriptions.firstOrNull()
        ?: account?.subscriptions?.firstOrNull()
    val referrals = referralSummaryForDisplay(account)
    val context = LocalContext.current
    val name = account?.user?.userLabel?.takeIf { it.isNotBlank() } ?: stringResource(
        if (session == SessionStatus.SignedOut) R.string.profile_offline_access else R.string.account_default_name,
    )
    val canOpenDevices = subscription != null || authenticated
    val deviceCount = subscription?.takeUnless { it.devicesAvailable == false }?.devices?.used?.toString()
    val mode = stringResource(routingModeLabel(routingPreset, isMobileServer))
    val request = when {
        initialDrop && authenticated && dropContent != null -> ProfilePage.DROP
        initialSettings -> ProfilePage.SETTINGS
        else -> null
    }
    var page by rememberSaveable(session) { mutableStateOf(request ?: ProfilePage.PROFILE) }
    var entryFromHome by rememberSaveable(session) { mutableStateOf(request) }
    var devicesFromAccount by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(initialSettings, initialDrop) {
        if (request != null) {
            entryFromHome = request
            page = request
        }
        if (initialSettings) onSettingsConsumed()
        if (initialDrop) onDropConsumed()
    }
    LaunchedEffect(page, referrals != null, authenticated, dropContent != null) {
        if ((page == ProfilePage.INVITE && referrals == null) ||
            (page == ProfilePage.DROP && (!authenticated || dropContent == null))
        ) page = ProfilePage.PROFILE
    }
    val nested = page != ProfilePage.PROFILE
    LaunchedEffect(nested) { onProfileNestedChanged(nested) }
    DisposableEffect(Unit) { onDispose { onProfileNestedChanged(false) } }
    val goBack: () -> Unit = {
        when {
            page == entryFromHome -> onHome()
            page == ProfilePage.DEVICES && devicesFromAccount -> page = ProfilePage.ACCOUNT
            else -> page = page.parent ?: ProfilePage.PROFILE
        }
    }
    BackHandler(enabled = nested, onBack = goBack)
    val devicesRow: @Composable () -> Unit = {
        ProfileRow(R.drawable.lv_monitor_smartphone, R.string.remote_devices_title, {
            devicesFromAccount = page == ProfilePage.ACCOUNT
            page = ProfilePage.DEVICES
        }, ProfileTone.BLUE, value = deviceCount)
    }
    val relink: @Composable () -> Unit = {
        ProfileAction(
            if (login is LoginUiState.Waiting) R.string.profile_relink_waiting else R.string.profile_relink,
            onRelinkAccount,
            enabled = login !is LoginUiState.Loading && login !is LoginUiState.Waiting,
        )
    }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 620.dp).fillMaxSize().padding(horizontal = 20.dp)) {
            LevikHeader(
                title = stringResource(page.title),
                onBack = if (nested) goBack else null,
                action = {
                    when (page) {
                        ProfilePage.PROFILE -> IconButton(onClick = { page = ProfilePage.SETTINGS }) {
                            Icon(painterResource(R.drawable.lv_settings), stringResource(R.string.profile_settings),
                                Modifier.size(22.dp))
                        }
                        ProfilePage.PLAN -> if (authenticated) {
                            IconButton(enabled = !loading, onClick = onRefresh) {
                                if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                else Icon(painterResource(R.drawable.lv_refresh_cw),
                                    stringResource(R.string.profile_refresh_subscription), Modifier.size(21.dp))
                            }
                        }
                        else -> Unit
                    }
                },
            )
            val scrollStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            scrollStates.SaveableStateProvider(page.name) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 26.dp),
                    verticalArrangement = Arrangement.spacedBy(13.dp),
                ) {
                    when (page) {
                        ProfilePage.PROFILE -> {
                            ProfileIdentity(name) { page = ProfilePage.ACCOUNT }
                            if (session == SessionStatus.SignedOut) {
                                ProfileNote(R.drawable.lv_lock_keyhole, R.string.profile_offline_description)
                                relink()
                            }
                            ProfilePass(subscription, profile) { page = ProfilePage.PLAN }
                            if (authenticated && subscription?.personalIp != null) personalIpCard(subscription)
                            if (canOpenDevices || referrals != null) {
                                LevikGroup {
                                    if (canOpenDevices) devicesRow()
                                    if (authenticated) {
                                        ProfileDivider()
                                        ProfileRow(R.drawable.lv_users_round, R.string.family_entry_title,
                                            onOpenFamily, ProfileTone.VIOLET)
                                    }
                                    if (referrals != null) {
                                        if (canOpenDevices) ProfileDivider()
                                        ProfileRow(R.drawable.lv_gift, R.string.friends_title,
                                            { page = ProfilePage.INVITE }, ProfileTone.GOLD)
                                    }
                                }
                            }
                            if (authenticated && (dropContent != null || onOpenSharing != null)) {
                                LevikGroup {
                                    if (dropContent != null) {
                                        ProfileRow(R.drawable.lv_send, R.string.pd_drop, { page = ProfilePage.DROP },
                                            ProfileTone.BLUE)
                                    }
                                    if (onOpenSharing != null) {
                                        if (dropContent != null) ProfileDivider()
                                        ProfileRow(R.drawable.lv_radio_tower, R.string.sharing_chip,
                                            onOpenSharing, ProfileTone.TEAL)
                                    }
                                }
                            }
                            LevikGroup {
                                ProfileRow(R.drawable.lv_sliders_horizontal, R.string.profile_settings,
                                    { page = ProfilePage.SETTINGS })
                                ProfileDivider()
                                ProfileRow(R.drawable.lv_message_circle_question_mark, R.string.pd_support,
                                    { page = ProfilePage.HELP })
                            }
                        }
                        ProfilePage.ACCOUNT -> {
                            ProfileHero(R.drawable.lv_user_round, name, stringResource(
                                if (authenticated) R.string.pd_account_hint else R.string.profile_offline_description,
                            ), compact = true)
                            if (session == SessionStatus.SignedOut) relink()
                            if (canOpenDevices) {
                                LevikGroup {
                                    if (BuildConfig.EXTERNAL_PURCHASES_ENABLED && authenticated) {
                                        ProfileRow(R.drawable.lv_user_round, R.string.profile_cabinet,
                                            onOpenCabinet, ProfileTone.BLUE)
                                        ProfileDivider()
                                    }
                                    devicesRow()
                                    if (authenticated) {
                                        ProfileDivider()
                                        ProfileRow(R.drawable.lv_scan_line, R.string.activation_scan_button, onScanActivation)
                                    }
                                }
                            }
                            ProfileGroup(R.string.pd_private) {
                                if (authenticated) {
                                    ProfileRow(R.drawable.lv_shield_check, R.string.pd_binding,
                                        { showDeviceBinding = true }, ProfileTone.TEAL, value = stringResource(R.string.active))
                                    ProfileDivider()
                                }
                                ProfileRow(R.drawable.lv_file_text, R.string.profile_privacy_policy, onPrivacyPolicy)
                            }
                            LevikGroup {
                                ProfileRow(R.drawable.lv_log_out, R.string.profile_logout, onLogout)
                                ProfileDivider()
                                ProfileRow(R.drawable.lv_trash_2, R.string.profile_delete_account,
                                    onDeleteAccount, ProfileTone.GOLD)
                            }
                            if (showDeviceBinding) {
                                LevikSheet(onDismiss = { showDeviceBinding = false }) {
                                    ProfileHero(R.drawable.lv_shield_check, stringResource(R.string.profile_device_bound),
                                        stringResource(R.string.profile_device_bound_description), compact = true)
                                    ProfileAction(R.string.close, { showDeviceBinding = false })
                                }
                            }
                        }
                        ProfilePage.PLAN -> {
                            SubscriptionCard(
                                subscription = subscription,
                                profile = profile,
                                loading = loading,
                                onOpenDevices = onOpenDevices,
                                onShieldChanged = onSubscriptionShieldChanged,
                            )
                            DistributionRenewPlanButton(
                                onOpenPlans = onOpenPlans,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            )
                            if (activeSubscriptions.isNotEmpty()) {
                                ProfileGroup(R.string.profile_active_subscription) {
                                    Column(Modifier.selectableGroup()) {
                                        activeSubscriptions.forEachIndexed { index, item ->
                                            if (index > 0) ProfileDivider()
                                            val selected = item.uuid == subscription?.uuid
                                            val enabled = subscriptionSelectionEnabled && !loading
                                            Row(
                                                Modifier.fillMaxWidth().heightIn(min = 62.dp)
                                                    .clip(RoundedCornerShape(16.dp))
                                                    .selectable(selected, enabled = enabled, role = Role.RadioButton,
                                                        onClick = { onSubscriptionSelected(item.uuid) })
                                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(item.title, style = MaterialTheme.typography.titleMedium)
                                                    Text(item.expireAt?.let { formatDate(it, LocalConfiguration.current.locales[0]) }
                                                        ?: stringResource(R.string.profile_no_expiry),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                RadioButton(selected = selected, enabled = enabled, onClick = null)
                                            }
                                        }
                                    }
                                }
                                if (!subscriptionSelectionEnabled) {
                                    ProfileNote(R.drawable.lv_info, R.string.pd_subscriptions_disabled)
                                }
                            }
                        }
                        ProfilePage.DEVICES -> {
                            if (authenticated) remoteDevices?.invoke()
                            LevikGroup {
                                if (subscription != null) {
                                    ProfileRow(R.drawable.lv_monitor_smartphone, R.string.pd_manage_devices,
                                        { onOpenDevices(subscription) }, ProfileTone.BLUE,
                                        subtitle = if (subscription.devicesAvailable == false) {
                                            stringResource(R.string.not_available)
                                        } else stringResource(R.string.devices_count_format,
                                            subscription.devices.used, subscription.devices.limit))
                                }
                                if (authenticated) {
                                    if (subscription != null) ProfileDivider()
                                    ProfileRow(R.drawable.lv_scan_line, R.string.activation_scan_button, onScanActivation)
                                }
                            }
                        }
                        ProfilePage.DROP -> if (authenticated) dropContent?.invoke()
                        ProfilePage.INVITE -> if (referrals != null) {
                            ReferralCard(
                                referrals = referrals,
                                onShare = { onShareReferralLink(referrals.referralLink) },
                                onCopy = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Levik VPN Referral", referrals.referralLink))
                                },
                            )
                        }
                        ProfilePage.HELP -> ProfileHelp(
                            onRunDiagnostics, onWebsiteSupport, onSupport, onFreeProxy, onOpenLogs,
                        )
                        ProfilePage.SETTINGS -> ProfileSettings(
                            mode, onOpenRoutingPreset, gameAvailable, gameSelectedCount, onOpenGame, themeMode,
                            authenticated, settingsSyncEnabled, settingsSyncedAt?.let(::formatDateTime),
                            onSettingsSyncChanged, onRunDiagnostics, open = { page = it },
                        )
                        ProfilePage.PROTECTION -> ProfileProtection(
                            autoHealingEnabled, onAutoHealingChanged, autoFallbackServer, onAutoFallbackChanged,
                            killSwitchEnabled, onOpenKillSwitch, wifiProtectionEnabled, onWifiProtectionChanged,
                            trustedWifiCount, onOpenWifiProtection, authenticated, sharePresence, onSharePresenceChanged,
                            sleepAtHome, onSleepAtHomeChanged,
                            telemetryEnabled = connectionTelemetryEnabled || anonymousTelemetryEnabled || whitelistMapEnabled,
                            onOpenPrivacy = { page = ProfilePage.PRIVACY },
                        )
                        ProfilePage.PRIVACY -> ProfilePrivacy(
                            connectionTelemetryEnabled, onConnectionTelemetryChanged, anonymousTelemetryEnabled,
                            onAnonymousTelemetryChanged, whitelistMapEnabled, onWhitelistMapChanged, onOpenWhitelistMap,
                        )
                        ProfilePage.ROUTES -> ProfileRoutes(
                            onOpenRules = if (authenticated) onOpenRules else null,
                            apps = when (splitTunnelMode) {
                                SplitTunnelMode.OFF -> stringResource(R.string.split_tunnel_off)
                                SplitTunnelMode.ALLOWED -> stringResource(R.string.split_tunnel_include_count, splitTunnelSelectedCount)
                                SplitTunnelMode.DISALLOWED -> stringResource(R.string.split_tunnel_exclude_count, splitTunnelSelectedCount)
                            },
                            onOpenApps = onOpenSplitTunneling,
                            directCount = customDirectCount,
                            proxyCount = customProxyCount,
                            onOpenSites = onOpenCustomRouting,
                            adBlock = stringResource(adBlockModeLabel(adBlockMode)),
                            onOpenAdBlock = onOpenAdBlock,
                            mode = mode,
                            onOpenMode = onOpenRoutingPreset,
                        )
                        ProfilePage.APPEARANCE -> ProfileAppearance(
                            themeMode, onThemeSelected, useDynamicColors, onDynamicColorsChanged,
                            appIcon, onOpenAppIcon, onHome,
                        )
                        ProfilePage.ADVANCED -> ProfileAdvanced(
                            advancedMode, onAdvancedModeChanged,
                            turboCellular, onTurboCellularChanged,
                            dns = dnsProviderTitle(dnsProvider) + if (useDoh) " · DoH" else "",
                            onOpenDns = onOpenDns,
                            antiDpiPreset = when {
                                antiDpiPreset == AntiDpiPreset.OFF -> null
                                LocalConfiguration.current.locales[0]?.language == "ru" -> antiDpiPreset.titleRu
                                else -> antiDpiPreset.titleEn
                            },
                            antiDpiEnabled = antiDpiEnabled,
                            onOpenAntiDpi = onOpenAntiDpi,
                            onAntiDpiChanged = onAntiDpiChanged,
                            onOpenWhitelistMap = onOpenWhitelistMap,
                            autoConnectOnBoot = autoConnectOnBoot,
                            onAutoConnectBootChanged = onAutoConnectBootChanged,
                            onRequestBatteryOptimization = onRequestBatteryOptimization,
                            onOpenLogs = onOpenLogs,
                        )
                        ProfilePage.ABOUT -> {
                            ProfileHero(R.drawable.lv_info, stringResource(R.string.app_name),
                                stringResource(R.string.pd_version, BuildConfig.VERSION_NAME), compact = true)
                            DistributionUpdateSettingsItem(onCheckForUpdates)
                            LevikGroup {
                                ProfileRow(R.drawable.lv_file_text, R.string.profile_privacy_policy, onPrivacyPolicy)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun referralSummaryForDisplay(account: MobileAccountResponse?): ReferralSummary? =
    account?.referrals

@Composable
private fun AntiDpiDialog(
    enabled: Boolean,
    currentPreset: AntiDpiPreset,
    customPackets: String,
    customLength: String,
    customInterval: String,
    onPresetSelected: (AntiDpiPreset) -> Unit,
    onCustomParamsChanged: (String, String, String) -> Unit,
    onEnabledChanged: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val isRussian = LocalConfiguration.current.locales[0]?.language == "ru"
    var isEnabled by remember(enabled) { mutableStateOf(enabled) }
    var selectedPreset by remember(currentPreset) { mutableStateOf(currentPreset) }
    var packetsText by remember(customPackets) { mutableStateOf(customPackets) }
    var lengthText by remember(customLength) { mutableStateOf(customLength) }
    var intervalText by remember(customInterval) { mutableStateOf(customInterval) }
    var isCustomFormatError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        text = {
            val colors = MaterialTheme.colorScheme
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            ) {
                SheetTitle(stringResource(R.string.anti_dpi_dialog_title))
                LevikGroup {
                    LevikRow(
                        R.drawable.lv_shield, stringResource(R.string.anti_dpi_enable_toggle),
                        checked = isEnabled,
                        onClick = {
                            isEnabled = !isEnabled
                            if (isEnabled && selectedPreset == AntiDpiPreset.OFF) {
                                selectedPreset = AntiDpiPreset.TLS_HELLO
                            }
                        },
                    )
                }
                Text(
                    stringResource(R.string.anti_dpi_dialog_desc),
                    Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                if (isEnabled) {
                    Text(
                        stringResource(R.string.anti_dpi_presets_header),
                        Modifier.padding(top = 20.dp, bottom = 10.dp), style = MaterialTheme.typography.titleMedium,
                    )
                    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        AntiDpiPreset.entries.filter { it != AntiDpiPreset.OFF }.forEach { preset ->
                            val selected = selectedPreset == preset
                            val shape = MaterialTheme.shapes.medium
                            Column(
                                Modifier.fillMaxWidth().clip(shape)
                                    .background(if (selected) colors.primaryContainer else colors.surfaceContainer)
                                    .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
                                    .selectable(selected, role = Role.RadioButton, onClick = { selectedPreset = preset })
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (isRussian) preset.titleRu else preset.titleEn,
                                        Modifier.weight(1f).padding(end = 10.dp),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    RadioButton(selected = selected, onClick = null)
                                }
                                Text(
                                    if (isRussian) preset.descriptionRu else preset.descriptionEn,
                                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                                )
                                if (preset != AntiDpiPreset.CUSTOM) {
                                    FlowRow(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(
                                            "packets ${preset.defaultPackets}",
                                            "length ${preset.defaultLength}",
                                            "interval ${preset.defaultInterval} ms",
                                        ).forEach { value ->
                                            Text(
                                                value, style = MaterialTheme.typography.labelSmall,
                                                fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (selectedPreset == AntiDpiPreset.CUSTOM) {
                        Text(
                            stringResource(R.string.anti_dpi_custom_header), Modifier.padding(top = 18.dp),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        @Composable
                        fun ParameterField(
                            @StringRes labelId: Int,
                            @StringRes hintId: Int,
                            value: String,
                            onChange: (String) -> Unit,
                        ) {
                            val label = stringResource(labelId)
                            Text(label, Modifier.padding(top = 14.dp, bottom = 7.dp), style = MaterialTheme.typography.titleSmall)
                            OutlinedTextField(
                                value = value,
                                onValueChange = { onChange(it); isCustomFormatError = false },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                            )
                            Text(
                                stringResource(hintId), Modifier.padding(top = 6.dp),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            )
                        }
                        ParameterField(R.string.anti_dpi_packets_label, R.string.anti_dpi_packets_hint, packetsText) {
                            packetsText = it
                        }
                        ParameterField(R.string.anti_dpi_length_label, R.string.anti_dpi_length_hint, lengthText) {
                            lengthText = it
                        }
                        ParameterField(R.string.anti_dpi_interval_label, R.string.anti_dpi_interval_hint, intervalText) {
                            intervalText = it
                        }
                        if (isCustomFormatError) {
                            Text(
                                stringResource(R.string.anti_dpi_custom_invalid),
                                Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                color = colors.error, style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (!isEnabled) {
                        onEnabledChanged(false)
                    } else {
                        if (selectedPreset == AntiDpiPreset.CUSTOM) {
                            val cleanPackets = packetsText.trim()
                            val cleanLength = lengthText.trim()
                            val cleanInterval = intervalText.trim()
                            val safeRegex = Regex("^[a-zA-Z0-9,-]+$")
                            if (!cleanPackets.matches(safeRegex) || !cleanLength.matches(safeRegex) || !cleanInterval.matches(safeRegex)) {
                                isCustomFormatError = true
                                return@Button
                            }
                            onCustomParamsChanged(cleanPackets, cleanLength, cleanInterval)
                        } else {
                            onPresetSelected(selectedPreset)
                        }
                    }
                },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
            ) {
                Text(stringResource(R.string.anti_dpi_apply_btn), fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
            ) {
                Text(stringResource(R.string.cancel), fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

@Composable
internal fun RoutingPresetDialog(
    currentPreset: RoutingPreset,
    isMobileServer: Boolean = false,
    onRules: (() -> Unit)? = null,
    onPresetSelected: (RoutingPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.ui_mode), stringResource(R.string.routing_preset_desc))
        Column(Modifier.selectableGroup()) {
            listOf(RoutingPreset.BYPASS_RU, RoutingPreset.GLOBAL, RoutingPreset.BLOCKED_ONLY).forEach { preset ->
                val (icon, description) = when (preset) {
                    RoutingPreset.GLOBAL -> R.drawable.lv_globe to R.string.routing_preset_global_description
                    RoutingPreset.BYPASS_RU -> R.drawable.lv_waypoints to
                        if (isMobileServer) R.string.routing_preset_lte_description else R.string.routing_preset_bypass_description
                    RoutingPreset.BLOCKED_ONLY -> R.drawable.lv_list_filter to R.string.routing_preset_blocked_description
                }
                LevikChoice(
                    icon, stringResource(routingModeLabel(preset, isMobileServer)), stringResource(description),
                    selected = currentPreset == preset,
                ) { onPresetSelected(preset) }
            }
        }
        if (onRules != null) {
            LevikRow(R.drawable.lv_sliders_horizontal, stringResource(R.string.rules_entry_title), onRules)
        }
    }
}

@Composable
private fun WifiProtectionDialog(
    autoConnect: Boolean,
    trustedSsids: Set<String>,
    onAutoConnectChanged: (Boolean) -> Unit,
    onAddTrusted: (String) -> Unit,
    onRemoveTrusted: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var newSsidText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        text = {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    SheetTitle(stringResource(R.string.wifi_protection_dialog_title))
                    LevikGroup {
                        LevikRow(
                            R.drawable.lv_wifi, stringResource(R.string.untrusted_wifi_auto_connect),
                            checked = autoConnect,
                            onClick = { onAutoConnectChanged(!autoConnect) },
                        )
                    }
                    Text(
                        stringResource(R.string.untrusted_wifi_auto_connect_desc),
                        Modifier.padding(top = 10.dp, bottom = 20.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val label = stringResource(R.string.trusted_wifi_list_title)
                    Text(label, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = newSsidText,
                        onValueChange = { newSsidText = it },
                        placeholder = { Text(stringResource(R.string.add_trusted_wifi_hint)) },
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                    Spacer(Modifier.height(10.dp))
                    LevikButton(
                        stringResource(R.string.add),
                        onClick = {
                            if (newSsidText.isNotBlank()) {
                                onAddTrusted(newSsidText)
                                newSsidText = ""
                            }
                        },
                    )
                }
                if (trustedSsids.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.no_trusted_wifi), Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    items(trustedSsids.toList()) { ssid ->
                        LevikGroup {
                            Text(
                                ssid, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            TextButton(
                                onClick = { onRemoveTrusted(ssid) },
                                modifier = Modifier.align(Alignment.End).padding(horizontal = 6.dp),
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) {
                                Icon(painterResource(R.drawable.lv_trash_2), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.delete))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { LevikButton(stringResource(R.string.close), onDismiss, secondary = true) },
    )
}

@Composable
private fun KillSwitchDialog(
    enabled: Boolean,
    onEnabledChanged: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.kill_switch_dialog_title), stringResource(R.string.kill_switch_app_desc))
        LevikGroup {
            LevikRow(R.drawable.lv_shield_ban, stringResource(R.string.kill_switch_enable),
                onClick = { onEnabledChanged(!enabled) }, checked = enabled)
        }
        Text(stringResource(R.string.kill_switch_dialog_body), Modifier.padding(vertical = 20.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        LevikButton(stringResource(R.string.open_vpn_settings), onOpenSettings)
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.close)) }
    }
}

@Composable
internal fun LogsViewerDialog(
    logs: List<LogEntry>,
    formattedLogs: String,
    onClear: () -> Unit,
    onShare: (String) -> Unit,
    onSendSupport: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(stringResource(R.string.logs_viewer_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.heightIn(max = 400.dp)) {
                if (logs.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.logs_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(logs) { entry ->
                            Text(
                                text = entry.toFormattedString(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            DialogActionsWithClose(onDismiss) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TextButton(
                        onClick = onClear,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
                    ) {
                        Text(stringResource(R.string.logs_clear_btn), fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = { onShare(formattedLogs) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
                    ) {
                        Text(stringResource(R.string.logs_share_btn), fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = onSendSupport,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.heightIn(min = LevikDimensions.ButtonHeight),
                    ) {
                        Text(stringResource(R.string.logs_send_support), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
    )
}

@Composable
private fun SplitTunnelModeDialog(
    currentMode: SplitTunnelMode,
    selectedCount: Int,
    onModeSelected: (SplitTunnelMode) -> Unit,
    onSelectApps: () -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.settings_apps_routing))
        LevikGroup(Modifier.selectableGroup()) {
            SplitTunnelMode.entries.forEach { mode ->
                val label = when (mode) {
                    SplitTunnelMode.OFF -> R.string.split_tunnel_mode_off
                    SplitTunnelMode.DISALLOWED -> R.string.split_tunnel_mode_disallowed
                    SplitTunnelMode.ALLOWED -> R.string.split_tunnel_mode_allowed
                }
                OptionRow(label, currentMode == mode) { onModeSelected(mode) }
            }
        }
        if (currentMode != SplitTunnelMode.OFF) {
            Spacer(Modifier.height(18.dp))
            LevikButton(stringResource(R.string.split_tunnel_select_apps, selectedCount), onSelectApps)
        }
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.close)) }
    }
}

@Composable
private fun OptionRow(@StringRes label: Int, checked: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .selectable(checked, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        RadioButton(selected = checked, onClick = null)
    }
}

@Composable
private fun AdBlockModeDialog(
    settings: AppAdBlockSettings,
    catalogAvailable: Boolean,
    onModeSelected: (AppAdBlockMode) -> Unit,
    onSelectApps: () -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.ad_block_title), stringResource(R.string.ad_block_scope))
        if (!catalogAvailable && settings.mode != AppAdBlockMode.OFF) {
            Text(stringResource(R.string.ad_block_catalog_unavailable), Modifier.padding(bottom = 14.dp),
                color = MaterialTheme.colorScheme.error)
        }
        LevikGroup(Modifier.selectableGroup()) {
            AppAdBlockMode.entries.forEach { mode ->
                OptionRow(adBlockModeLabel(mode), settings.mode == mode) { onModeSelected(mode) }
            }
        }
        if (settings.mode != AppAdBlockMode.OFF) {
            Spacer(Modifier.height(16.dp))
            LevikButton(stringResource(R.string.ad_block_choose_apps, settings.packages.size), onSelectApps)
        }
        ProfileNote(R.drawable.lv_info, R.string.ad_block_next_connection)
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.close)) }
    }
}

private fun adBlockModeLabel(mode: AppAdBlockMode): Int = when (mode) {
    AppAdBlockMode.OFF -> R.string.ad_block_off
    AppAdBlockMode.SELECTED -> R.string.ad_block_selected
    AppAdBlockMode.ALL_EXCEPT -> R.string.ad_block_all_except
}

@Composable
private fun AdBlockDomainsDialog(app: String, stored: Set<String>, onSave: (String) -> Boolean, onDismiss: () -> Unit) {
    var input by rememberSaveable(app) { mutableStateOf(stored.sorted().joinToString("\n")) }
    var invalid by rememberSaveable(app) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ad_block_custom_title, app)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { text ->
                    if (text.length <= AppAdBlockSettings.MAX_CUSTOM_DOMAINS * 254) input = text
                    invalid = false
                },
                modifier = Modifier.fillMaxWidth(),
                supportingText = {
                    Text(stringResource(if (invalid) R.string.ad_block_custom_invalid else R.string.ad_block_custom_hint))
                },
                isError = invalid,
                minLines = 3,
                maxLines = 5,
            )
        },
        confirmButton = { Button(onClick = { invalid = !onSave(input) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun AppSelectorDialog(
    apps: List<InstalledAppItem>,
    selectedPackages: Set<String>,
    onTogglePackage: (String) -> Unit,
    onImportPackages: (String) -> Int,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.split_tunnel_select_apps, selectedPackages.size),
    note: String? = null,
    appDetail: (@Composable (InstalledAppItem) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var searchQuery by remember { mutableStateOf("") }
    val selectableApps = remember(apps, selectedPackages) {
        val installedPackages = apps.mapTo(mutableSetOf(), InstalledAppItem::packageName)
        // Keep imported packages removable even when they are not installed on this device.
        apps + (selectedPackages - installedPackages).sorted().map { packageName ->
            InstalledAppItem(packageName, packageName, null)
        }
    }
    val filteredApps = remember(selectableApps, searchQuery) {
        if (searchQuery.isBlank()) selectableApps
        else selectableApps.filter {
            it.label.contains(searchQuery, ignoreCase = true) ||
                it.packageName.contains(searchQuery, ignoreCase = true)
        }
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 620.dp).fillMaxSize().padding(horizontal = 20.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item {
                        LevikHeader(title, onBack = onDismiss)
                        if (note != null) {
                            Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                enabled = selectedPackages.isNotEmpty(),
                                onClick = {
                                    val message = try {
                                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                                            ?: error("Clipboard unavailable")
                                        clipboard.setPrimaryClip(
                                            ClipData.newPlainText(
                                                resources.getString(R.string.split_tunneling_title),
                                                SplitTunnelPackageList.format(selectedPackages),
                                            ),
                                        )
                                        resources.getString(R.string.split_tunnel_copied, selectedPackages.size)
                                    } catch (_: RuntimeException) {
                                        AppLogger.w("AppSelectorDialog", "Unable to copy or import split tunnel packages")
                                        resources.getString(R.string.split_tunnel_clipboard_error)
                                    }
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                },
                            ) {
                                Icon(painterResource(R.drawable.ic_copy), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.split_tunnel_copy))
                            }
                            TextButton(
                                onClick = {
                                    val message = try {
                                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                                            ?: error("Clipboard unavailable")
                                        val clip = clipboard.primaryClip
                                        // Read text only: do not resolve clipboard URIs or launch intents.
                                        val text = if (clip == null) "" else (0 until clip.itemCount)
                                            .mapNotNull { clip.getItemAt(it).text }
                                            .joinToString("\n")
                                        val addedCount = onImportPackages(text)
                                        if (addedCount == 0) {
                                            resources.getString(R.string.split_tunnel_nothing_to_import)
                                        } else {
                                            resources.getString(R.string.split_tunnel_imported, addedCount)
                                        }
                                    } catch (_: RuntimeException) {
                                        AppLogger.w("AppSelectorDialog", "Unable to copy or import split tunnel packages")
                                        resources.getString(R.string.split_tunnel_clipboard_error)
                                    }
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                },
                            ) {
                                Icon(painterResource(R.drawable.ic_paste), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.split_tunnel_paste))
                            }
                        }
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            leadingIcon = { Icon(painterResource(R.drawable.lv_search), null) },
                            placeholder = { Text(stringResource(R.string.split_tunnel_search)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                        )
                    }
                    if (filteredApps.isEmpty()) {
                        item {
                            Text(stringResource(R.string.split_tunnel_no_apps), Modifier.padding(vertical = 20.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(filteredApps, key = InstalledAppItem::packageName) { app ->
                        val isSelected = selectedPackages.contains(app.packageName)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .toggleable(isSelected, role = Role.Checkbox) { onTogglePackage(app.packageName) }
                                .heightIn(min = 64.dp)
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (app.icon != null) {
                                Image(
                                    bitmap = remember(app.icon) { app.icon.toBitmap(112, 112).asImageBitmap() },
                                    contentDescription = null,
                                    modifier = Modifier.size(36.dp),
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.lv_layout_grid),
                                    contentDescription = null,
                                    modifier = Modifier.size(36.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                appDetail?.invoke(app)
                            }
                            Checkbox(checked = isSelected, onCheckedChange = null)
                        }
                    }
                    item {
                        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.close))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun dnsProviderTitle(provider: DnsProvider): String =
    if (provider == DnsProvider.CUSTOM) stringResource(R.string.dns_custom_provider) else provider.title

@Composable
private fun DnsProviderDialog(
    currentProvider: DnsProvider,
    customIp: String,
    useDoh: Boolean,
    customDohUrl: String,
    onProviderSelected: (DnsProvider) -> Unit,
    onCustomIpChanged: (String) -> Unit,
    onUseDohChanged: (Boolean) -> Unit,
    onCustomDohUrlChanged: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var customText by remember { mutableStateOf(customIp) }
    var customDohText by remember { mutableStateOf(customDohUrl) }

    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.dns_settings_title))
        LevikGroup {
            LevikRow(
                icon = R.drawable.lv_lock_keyhole,
                title = stringResource(R.string.doh_enable_toggle),
                subtitle = stringResource(R.string.doh_enable_toggle_desc),
                checked = useDoh,
                onClick = { onUseDohChanged(!useDoh) },
            )
        }
        Spacer(Modifier.height(18.dp))
        Column(Modifier.selectableGroup()) {
            DnsProvider.entries.forEach { provider ->
                val description = when (provider) {
                    DnsProvider.CLOUDFLARE -> R.string.dns_cloudflare_description
                    DnsProvider.GOOGLE -> R.string.dns_google_description
                    DnsProvider.ADGUARD -> R.string.dns_adguard_description
                    DnsProvider.QUAD9 -> R.string.dns_quad9_description
                    DnsProvider.CUSTOM -> R.string.dns_custom_description
                }
                LevikChoice(
                    icon = if (provider == DnsProvider.CUSTOM) R.drawable.lv_sliders_horizontal else R.drawable.lv_globe,
                    title = dnsProviderTitle(provider),
                    description = stringResource(description),
                    selected = currentProvider == provider,
                    onClick = { onProviderSelected(provider) },
                )
            }
        }
        if (currentProvider == DnsProvider.CUSTOM) {
            val ipLabel = stringResource(R.string.dns_custom_ip_label)
            Text(ipLabel, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = customText,
                onValueChange = {
                    customText = it
                    onCustomIpChanged(it)
                },
                placeholder = { Text(stringResource(R.string.dns_custom_ip_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = ipLabel },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
            )
            if (useDoh) {
                val urlLabel = stringResource(R.string.doh_custom_url_label)
                Text(urlLabel, Modifier.padding(top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = customDohText,
                    onValueChange = {
                        customDohText = it
                        onCustomDohUrlChanged(it)
                    },
                    placeholder = { Text(stringResource(R.string.doh_custom_url_hint)) },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = urlLabel },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        LevikButton(stringResource(R.string.close), onDismiss, secondary = true)
    }
}

@Composable
private fun AppIconDialog(
    currentIcon: AppIcon,
    onIconSelected: (AppIcon) -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.app_icon_title))
        LevikGroup(Modifier.selectableGroup()) {
            AppIcon.entries.forEachIndexed { index, icon ->
                val label = when (icon) {
                    AppIcon.LIGHT -> R.string.app_icon_light
                    AppIcon.DARK -> R.string.app_icon_dark
                    AppIcon.MONOCHROME -> R.string.app_icon_monochrome
                }
                val selected = currentIcon == icon
                if (index > 0) HorizontalDivider(Modifier.padding(start = 76.dp, end = 16.dp))
                Row(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                        .selectable(selected, role = Role.RadioButton, onClick = { onIconSelected(icon) })
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(icon.previewResource), null,
                        Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
                    )
                    Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    RadioButton(selected = selected, onClick = null)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        LevikButton(stringResource(R.string.close), onDismiss, secondary = true)
    }
}

@Composable
private fun CustomRoutingDialog(
    directDomains: Set<String>,
    proxyDomains: Set<String>,
    onAddDirect: (String) -> Unit,
    onRemoveDirect: (String) -> Unit,
    onAddProxy: (String) -> Unit,
    onRemoveProxy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedTab by remember { mutableStateOf(0) }
    var newDomainText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        text = {
            val colors = MaterialTheme.colorScheme
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    SheetTitle(stringResource(R.string.custom_routing_title))
                    val tabs = listOf(
                        stringResource(R.string.rules_direct) to directDomains.size,
                        stringResource(R.string.rules_proxy) to proxyDomains.size,
                    )
                    FlowRow(
                        Modifier.fillMaxWidth().selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        tabs.forEachIndexed { index, (label, count) ->
                            val active = selectedTab == index
                            Box(
                                Modifier.clip(MaterialTheme.shapes.medium)
                                    .background(if (active) colors.primaryContainer else colors.surfaceVariant)
                                    .selectable(active, role = Role.Tab, onClick = { selectedTab = index })
                                    .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "$label ($count)", style = MaterialTheme.typography.titleSmall,
                                    color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    OutlinedTextField(
                        value = newDomainText,
                        onValueChange = { newDomainText = it },
                        label = { Text(stringResource(R.string.rules_site_label)) },
                        placeholder = { Text(stringResource(R.string.add_domain_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                    Spacer(Modifier.height(10.dp))
                    LevikButton(
                        stringResource(R.string.add),
                        onClick = {
                            if (newDomainText.isNotBlank()) {
                                if (selectedTab == 0) onAddDirect(newDomainText)
                                else onAddProxy(newDomainText)
                                newDomainText = ""
                            }
                        },
                    )
                }
                val currentList = if (selectedTab == 0) directDomains.toList() else proxyDomains.toList()
                if (currentList.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.no_custom_domains),
                            Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    items(currentList) { domain ->
                        LevikGroup {
                            Text(
                                domain, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            TextButton(
                                onClick = {
                                    if (selectedTab == 0) onRemoveDirect(domain)
                                    else onRemoveProxy(domain)
                                },
                                modifier = Modifier.align(Alignment.End).padding(horizontal = 6.dp),
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                            ) {
                                Icon(painterResource(R.drawable.lv_trash_2), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.delete))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { LevikButton(stringResource(R.string.close), onDismiss, secondary = true) },
    )
}

@Composable
internal fun PauseVpnDialog(
    onDismiss: () -> Unit,
    onPause: (Int) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(15) }
    LevikSheet(onDismiss) {
        SheetTitle(stringResource(R.string.pause_vpn_title), stringResource(R.string.pause_vpn_desc))
        val scale = LocalDensity.current.fontScale
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 285.dp * scale
            val option: @Composable (Int, Int, Modifier) -> Unit = { minutes, label, modifier ->
                val active = minutes == selected
                val colors = MaterialTheme.colorScheme
                val shape = MaterialTheme.shapes.medium
                Box(
                    modifier.heightIn(min = 52.dp).clip(shape)
                        .background(if (active) colors.primaryContainer else colors.surfaceContainerHigh)
                        .border(1.dp, if (active) colors.primary else colors.outlineVariant, shape)
                        .selectable(active, role = Role.RadioButton, onClick = { selected = minutes })
                        .padding(8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(label), style = MaterialTheme.typography.labelLarge,
                        color = if (active) colors.primary else colors.onSurface, textAlign = TextAlign.Center,
                    )
                }
            }
            val choices = listOf(5 to R.string.pause_5m, 15 to R.string.pause_15m, 60 to R.string.pause_1h)
            if (stacked) {
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { (minutes, label) -> option(minutes, label, Modifier.fillMaxWidth()) }
                }
            } else {
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { (minutes, label) -> option(minutes, label, Modifier.weight(1f)) }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        LevikButton(stringResource(R.string.pause_vpn_confirm), { onPause(selected) })
    }
}

@Composable
private fun ReferralCard(
    referrals: ReferralSummary,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    ProfileHero(
        R.drawable.lv_gift, stringResource(R.string.referral_title),
        stringResource(R.string.referral_subtitle), tone = ProfileTone.VIOLET,
    )
    LevikGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.referral_terms_base), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.referral_terms_tiers), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    LevikGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.referral_stats_invited, referrals.invited))
            Text(stringResource(R.string.referral_stats_rewarded, referrals.rewarded),
                color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.SemiBold)
        }
    }
    LevikButton(stringResource(R.string.referral_share_btn), onShare)
    TextButton(onClick = onCopy, modifier = Modifier.fillMaxWidth()) {
        Icon(painterResource(R.drawable.ic_copy), null, Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.referral_copy_btn))
    }
}

@Composable
private fun SubscriptionCard(
    subscription: SubscriptionSummary?,
    profile: PreparedTunnelProfile?,
    loading: Boolean,
    onOpenDevices: (SubscriptionSummary) -> Unit,
    onShieldChanged: (String, Boolean) -> Unit,
) {
    ProfilePass(subscription, profile)
    if (subscription == null) return

    val components = subscription.components
    val knownDevices = subscription.devicesAvailable != false
    val knownTraffic = subscription.lteStatus != "unknown"
    if (components == null) {
        PlanUsage(
            R.string.profile_subscription,
            subscription.traffic.takeIf { knownTraffic },
            subscription.devices.takeIf { knownDevices },
        )
        ProfileLine(
            stringResource(R.string.profile_whitelist_bypass),
            stringResource(if (subscription.capabilities.whitelistRelay) R.string.profile_whitelist_bypass_included
                else R.string.profile_whitelist_bypass_not_included),
        )
    } else {
        PlanUsage(R.string.multi_regular_component, components.regular.traffic, components.regular.devices.takeIf { knownDevices })
        PlanUsage(
            R.string.multi_mobile_component, components.mobile.traffic.takeIf { knownTraffic },
            components.mobile.devices.takeIf { knownDevices && knownTraffic },
        )
    }
    LevikGroup {
        if (subscription.shield.supported) {
            LevikRow(
                R.drawable.lv_shield_check, stringResource(R.string.levik_shield_title),
                onClick = { onShieldChanged(subscription.uuid, !subscription.shield.enabled) },
                subtitle = stringResource(R.string.levik_shield_description),
                checked = subscription.shield.enabled,
                enabled = !loading,
            )
            ProfileDivider()
        }
        LevikRow(
            R.drawable.lv_monitor_smartphone, stringResource(R.string.pd_manage_devices),
            onClick = { onOpenDevices(subscription) },
        )
    }
}

@Composable
private fun PlanUsage(
    @StringRes label: Int,
    traffic: TrafficSummary?,
    devices: com.leviknet.vpn.core.network.DeviceSummary?,
) {
    ProfileGroup(label) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
            ProfileLine(
                stringResource(R.string.profile_traffic),
                if (traffic == null) stringResource(R.string.not_available)
                else if (traffic.limitBytes <= 0L && traffic.usedBytes == 0L) stringResource(R.string.server_badge_regular)
                else "${formatBytes(traffic.usedBytes)} / ${formatLimitBytes(traffic.limitBytes)}",
            )
            if (traffic != null && traffic.limitBytes > 0) {
                UsageMeter(traffic.usedBytes.toFloat() / traffic.limitBytes, Modifier.height(7.dp))
                Spacer(Modifier.height(6.dp))
            }
            ProfileLine(
                stringResource(R.string.profile_devices),
                if (devices != null) stringResource(R.string.subscription_management_usage, devices.used.toString(), devices.limit.toString())
                else stringResource(R.string.not_available),
            )
            if (devices != null && devices.limit > 0) {
                UsageMeter(devices.used.toFloat() / devices.limit, Modifier.height(7.dp))
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun SubscriptionDevicesDialog(
    subscription: SubscriptionSummary,
    busy: Boolean,
    onRefresh: () -> Unit,
    onConnect: () -> Unit,
    onRevokeDevice: (subscriptionId: String, deviceId: String) -> Unit,
    onScanActivation: () -> Unit,
    onOpenPlans: () -> Unit,
    onDismiss: () -> Unit,
) {
    var deviceToRevoke by remember(subscription.uuid) { mutableStateOf<com.leviknet.vpn.core.network.DeviceItem?>(null) }

    deviceToRevoke?.let { dev ->
        AlertDialog(
            onDismissRequest = { deviceToRevoke = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.device_revoke_confirm_title), fontWeight = FontWeight.Bold) },
            text = {
                Text(stringResource(R.string.device_revoke_confirm_message, dev.label))
            },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick = {
                        onRevokeDevice(subscription.uuid, dev.id)
                        deviceToRevoke = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.device_revoke_btn), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { deviceToRevoke = null },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    ProfilePageDialog(
        R.string.remote_devices_title, onDismiss,
        action = {
            IconButton(onClick = onRefresh, enabled = !busy) {
                Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.problem_action_refresh_devices))
            }
        },
    ) {
        ProfileHero(
            R.drawable.lv_monitor_smartphone, subscription.title,
            if (subscription.devicesAvailable == false) stringResource(R.string.access_devices_unknown)
            else stringResource(R.string.devices_count_format, subscription.devices.used, subscription.devices.limit),
            compact = true,
        )
        if (subscription.devicesAvailable != false) SubscriptionSlotUsage(subscription)
        LevikGroup {
            LevikRow(
                R.drawable.lv_scan_line, stringResource(R.string.activation_scan_button),
                onScanActivation, enabled = !busy,
            )
        }
        ProfileNote(R.drawable.lv_info, R.string.devices_dialog_desc)
        if (subscription.devicesAvailable != false) {
            if (subscription.devices.items.isEmpty()) {
                Text(stringResource(R.string.devices_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LevikGroup {
                    subscription.devices.items.forEachIndexed { index, dev ->
                        if (index > 0) ProfileDivider()
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(painterResource(R.drawable.lv_smartphone), null, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Text(dev.label, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        stringResource(R.string.device_client_format, dev.connectionClient()
                                            ?: stringResource(R.string.device_client_unknown)),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (subscription.actions.revokeDevice) {
                                TextButton(
                                    onClick = { deviceToRevoke = dev },
                                    enabled = !busy,
                                    modifier = Modifier.align(Alignment.End),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                ) { Text(stringResource(R.string.device_revoke_btn)) }
                            }
                        }
                    }
                }
            }
        }
        DistributionAddonActions(
            slotAddon = subscription.actions.slotAddon,
            trafficAddon = subscription.actions.trafficAddon,
            onOpenPlans = onOpenPlans,
        )
        ProfileAction(R.string.problem_action_connect, onConnect, enabled = !busy)
        TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.close))
        }
    }
}

@Composable
private fun ActivationScannerDialog(
    onCodeScanned: (String) -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.activation_scan_title),
    parseCode: (String) -> String? = ActivationCodeParser::parseQr,
) {
    val context = LocalContext.current
    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> permissionGranted = granted }
    var cameraUnavailable by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!permissionGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            if (cameraUnavailable) {
                Text(stringResource(R.string.activation_camera_unavailable))
            } else if (permissionGranted) {
                QrCameraPreview(
                    onCodeScanned = onCodeScanned,
                    parseCode = parseCode,
                    onCameraError = { cameraUnavailable = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 320.dp)
                        .clip(RoundedCornerShape(16.dp)),
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.activation_camera_permission))
                    OutlinedButton(onClick = {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }) {
                        Text(stringResource(R.string.activation_camera_permission_button))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun QrCameraPreview(
    onCodeScanned: (String) -> Unit,
    onCameraError: () -> Unit,
    modifier: Modifier = Modifier,
    parseCode: (String) -> String? = ActivationCodeParser::parseQr,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val delivered = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }
    val cameraProviderFuture = remember { ProcessCameraProvider.getInstance(context) }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            PreviewView(viewContext).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                cameraProviderFuture.addListener({
                    if (disposed.get() || delivered.get()) return@addListener
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = surfaceProvider
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(analyzerExecutor) { image ->
                            try {
                                if (!disposed.get() && !delivered.get()) {
                                    decodeQrCode(image)?.let(parseCode)?.let { code ->
                                        if (delivered.compareAndSet(false, true)) {
                                            ContextCompat.getMainExecutor(context).execute {
                                                if (!disposed.get()) onCodeScanned(code)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                image.close()
                            }
                        }
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis,
                        )
                    } catch (_: Exception) {
                        if (!disposed.get() && delivered.compareAndSet(false, true)) {
                            onCameraError()
                        }
                    }
                }, ContextCompat.getMainExecutor(viewContext))
            }
        },
    )

    DisposableEffect(cameraProviderFuture, lifecycleOwner) {
        onDispose {
            disposed.set(true)
            delivered.set(true)
            if (cameraProviderFuture.isDone) {
                runCatching { cameraProviderFuture.get().unbindAll() }
            }
            analyzerExecutor.shutdownNow()
        }
    }
}

private fun decodeQrCode(image: androidx.camera.core.ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    val buffer = plane.buffer
    val data = ByteArray(width * height)
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val row = ByteArray(rowStride)
    buffer.rewind()
    for (y in 0 until height) {
        val bytesToRead = minOf(rowStride, buffer.remaining())
        if (bytesToRead <= 0) break
        buffer.get(row, 0, bytesToRead)
        for (x in 0 until width) {
            val sourceIndex = x * pixelStride
            if (sourceIndex < bytesToRead) data[y * width + x] = row[sourceIndex]
        }
    }
    val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
    val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }
    return runCatching {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    }.getOrNull().also { reader.reset() }
}

internal fun activationQrBitmap(value: String, size: Int = 768): Bitmap {
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size)
    val pixels = IntArray(size * size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            pixels[y * size + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

@Composable
private fun ProfileLine(label: String, value: String) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            text = value,
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Start,
        )
    }
}

private const val GIB = 1024.0 * 1024.0 * 1024.0
private const val MIB = 1024.0 * 1024.0
private const val KIB = 1024.0

private val DATE_FORMATTER = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val DATE_TIME_FORMATTER = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)

private fun formatDateTime(epochMs: Long): String =
    DATE_TIME_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

internal fun formatDate(iso: String, locale: Locale = Locale.getDefault()): String = runCatching {
    val instant = Instant.parse(iso)
    val local = instant.atZone(ZoneId.systemDefault()).toLocalDate()
    DATE_FORMATTER.withLocale(locale).format(local)
}.getOrDefault(iso)

@Composable
private fun UiMessage.localized(): String = stringResource(
    when (this) {
        UiMessage.PAIRING_ALREADY_SIGNED_IN -> R.string.pairing_already_signed_in
        UiMessage.GENERIC_ERROR -> R.string.generic_error
        UiMessage.SESSION_EXPIRED -> R.string.session_expired
        UiMessage.SUBSCRIPTION_REQUIRED -> R.string.subscription_required
        UiMessage.PROFILE_UNAVAILABLE -> R.string.profile_unavailable
        UiMessage.DEVICE_LIMIT_REACHED -> R.string.device_limit_reached
        UiMessage.RATE_LIMITED -> R.string.rate_limited
        UiMessage.VPN_PERMISSION_DENIED -> R.string.vpn_permission_denied
        UiMessage.NOTIFICATION_PERMISSION_DENIED -> R.string.notification_permission_denied
        UiMessage.LOCATION_PERMISSION_DENIED -> R.string.location_permission_denied
        UiMessage.LOGIN_DENIED -> R.string.login_denied
        UiMessage.LOGIN_DECLINED -> R.string.login_declined
        UiMessage.APPROVAL_CONFIRMED -> R.string.approval_confirmed
        UiMessage.APPROVAL_DECLINED -> R.string.approval_declined
        UiMessage.APPROVAL_GONE -> R.string.approval_gone
        UiMessage.DIRECT_APP_ADDED -> R.string.direct_app_added
        UiMessage.ATTESTATION_UNAVAILABLE -> R.string.attestation_unavailable
        UiMessage.SUBSCRIPTION_UPDATED -> R.string.subscription_updated
        UiMessage.SERVER_PING_UNAVAILABLE -> R.string.server_ping_unavailable
        UiMessage.DEVICE_REVOKED_SUCCESS -> R.string.device_revoked_success
        UiMessage.DEVICE_REVOKE_FAILED -> R.string.device_revoke_failed
        UiMessage.DEVICE_AUTHORIZED_SUCCESS -> R.string.device_authorized_success
        UiMessage.DEVICE_AUTHORIZATION_FAILED -> R.string.device_authorization_failed
        UiMessage.TRAFFIC_HISTORY_CLEARED -> R.string.traffic_history_cleared
        UiMessage.TRAFFIC_HISTORY_EXPORTED -> R.string.traffic_history_exported
        UiMessage.PAYMENT_OPEN_FAILED -> R.string.payment_open_failed
        UiMessage.PAYMENT_NOT_AVAILABLE -> R.string.payment_not_available
        UiMessage.PAYMENT_ALREADY_PENDING -> R.string.payment_already_pending
    },
)

@Composable
private fun VpnFailure.localized(): String = stringResource(
    when (this) {
        VpnFailure.CORE_UNAVAILABLE -> R.string.core_unavailable
        VpnFailure.INVALID_PROFILE -> R.string.core_rejected_config
        VpnFailure.PERMISSION_REVOKED -> R.string.vpn_permission_denied
        VpnFailure.NETWORK -> R.string.problem_vpn_network_body
        VpnFailure.NETWORK_REQUIREMENT -> R.string.network_requirement_unavailable
    },
)

@Composable
internal fun formatBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0).toDouble()
    return when {
        value >= GIB -> stringResource(R.string.bytes_gb, value / GIB)
        value >= MIB -> stringResource(R.string.bytes_mb, value / MIB)
        value >= KIB -> stringResource(R.string.bytes_kb, value / KIB)
        else -> stringResource(R.string.bytes_b, value)
    }
}

@Composable
internal fun formatLimitBytes(bytes: Long): String =
    if (bytes <= 0L) "∞" else formatBytes(bytes)

enum class NavigationDestination(
    val tab: AppTab,
    @DrawableRes val icon: Int,
    @StringRes val label: Int,
) {
    HOME(AppTab.HOME, R.drawable.lv_house, R.string.nav_home),
    SERVERS(AppTab.SERVERS, R.drawable.lv_globe, R.string.nav_servers),
    STATS(AppTab.STATS, R.drawable.lv_chart_no_axes_column, R.string.nav_stats),
    PROFILE(AppTab.PROFILE, R.drawable.lv_user_round, R.string.nav_profile),
}
