package com.leviknet.vpn.data

import android.os.Build
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.core.auth.ActivationCodeParser
import com.leviknet.vpn.core.auth.DeepLinkRouter
import com.leviknet.vpn.core.auth.ExternalUriPolicy
import com.leviknet.vpn.core.auth.LoginApproval
import com.leviknet.vpn.core.auth.PairingSecret
import com.leviknet.vpn.core.auth.PendingApproval
import com.leviknet.vpn.core.network.ApiException
import com.leviknet.vpn.core.network.AuthChallengeRequest
import com.leviknet.vpn.core.network.AuthChallengeResponse
import com.leviknet.vpn.core.network.AuthStatusRequest
import com.leviknet.vpn.core.network.CatalogResponse
import com.leviknet.vpn.core.network.CreateOrderRequest
import com.leviknet.vpn.core.network.CreatedDevicePairing
import com.leviknet.vpn.core.network.DevicePairingRequest
import com.leviknet.vpn.core.network.DevicePairingsRequest
import com.leviknet.vpn.core.network.DevicePairingsResponse
import com.leviknet.vpn.core.network.FreeProxyResponse
import com.leviknet.vpn.core.network.DeviceTrialActivationRequest
import com.leviknet.vpn.core.network.OrderSummary
import com.leviknet.vpn.core.network.LoginState
import com.leviknet.vpn.core.network.MobileAccountResponse
import com.leviknet.vpn.core.network.MobileApiClient
import com.leviknet.vpn.core.network.SiteRepair
import com.leviknet.vpn.core.network.RepairSnapshot
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.core.security.DeviceIdentity
import com.leviknet.vpn.core.security.HybridProfileDecryptor
import com.leviknet.vpn.core.security.SecureFileStore
import com.leviknet.vpn.core.security.TrialDeviceBinding
import com.leviknet.vpn.core.security.validateYandexProfileBinding
import com.leviknet.vpn.vpn.isSubscriptionPlaceholder
import com.leviknet.vpn.vpn.YandexContract
import com.leviknet.vpn.vpn.YandexProviderAuth
import com.leviknet.vpn.vpn.YANDEX_AUTH_REFRESH_LEAD_SECONDS
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.TunnelProfileParser
import com.leviknet.vpn.vpn.TunnelProfilePreparer
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.ServiceRouteEndpoint
import com.leviknet.vpn.vpn.ServiceRouteProfile
import com.leviknet.vpn.vpn.ServiceRouteReport
import com.leviknet.vpn.vpn.isMobileServer
import com.leviknet.vpn.vpn.isStandardMobileServer
import com.leviknet.vpn.vpn.isHomeRoadServer
import com.leviknet.vpn.vpn.syncHost
import com.leviknet.vpn.vpn.syncPort
import com.leviknet.vpn.vpn.isEligibleForAutomaticSelection
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

class AppRepository(
    private val apiClient: MobileApiClient,
    private val deviceIdentity: DeviceIdentity,
    private val trialDeviceBinding: TrialDeviceBinding,
    private val secureStore: SecureFileStore,
    private val profileDecryptor: HybridProfileDecryptor,
    private val tunnelProfilePreparer: TunnelProfilePreparer,
    private val supportedTunnelEngines: Set<TunnelEngineKind>,
    private val json: Json,
) {
    private val profileParser = TunnelProfileParser(
        json = json,
        supportedEngines = supportedTunnelEngines,
    )
    private val authMutex = Mutex()
    private val profileMutex = Mutex()
    private val sessionCacheMutex = Mutex()
    private val _session = MutableStateFlow<SessionStatus>(SessionStatus.Loading)
    private val _account = MutableStateFlow<MobileAccountResponse?>(null)
    private val _tunnelProfile = MutableStateFlow<PreparedTunnelProfile?>(null)
    private val _revokedTunnelAccess = MutableSharedFlow<String>(extraBufferCapacity = 1)
    private val _serviceRouteState = MutableStateFlow("disabled")
    private val _activeServiceRoutes = MutableStateFlow<ServiceRouteProfile?>(null)
    private val _serviceRouteExclusions = MutableStateFlow(false)
    private val _serviceRouteDetail = MutableStateFlow<String?>(null)
    private var pendingServiceRoutes: CachedServiceRoutes? = null
    private val lastServiceRouteReport = MutableStateFlow<ServiceRouteReport?>(null)
    private var serviceRouteSubscriptionId: String? = null

    val session: StateFlow<SessionStatus> = _session.asStateFlow()
    val account: StateFlow<MobileAccountResponse?> = _account.asStateFlow()
    val tunnelProfile: StateFlow<PreparedTunnelProfile?> = _tunnelProfile.asStateFlow()
    internal val revokedTunnelAccess = _revokedTunnelAccess.asSharedFlow()
    val serviceRouteState: StateFlow<String> = _serviceRouteState.asStateFlow()
    val activeServiceRoutes: StateFlow<ServiceRouteProfile?> = _activeServiceRoutes.asStateFlow()
    val serviceRouteReceipt: StateFlow<ServiceRouteReport?> = lastServiceRouteReport.asStateFlow()
    val serviceRouteExclusions: StateFlow<Boolean> = _serviceRouteExclusions.asStateFlow()
    val serviceRouteDetail: StateFlow<String?> = _serviceRouteDetail.asStateFlow()

    fun supportsYandex(): Boolean = TunnelEngineKind.LEVIK_YANDEX in supportedTunnelEngines &&
        Build.VERSION.SDK_INT >= 28

    suspend fun savedYandexDocumentUrl(): String? = withContext(Dispatchers.IO) {
        val bytes = secureStore.get(SecureFileStore.YANDEX_DOCUMENT) ?: return@withContext null
        try {
            runCatching { YandexContract.validateDocumentUrl(bytes.decodeToString()) }.getOrNull()
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun prepareYandexTunnel(
        subscriptionId: String,
        documentUrl: String,
        providerAuth: YandexProviderAuth,
        selectAfterPreparation: Boolean = true,
    ): PreparedTunnelProfile = profileMutex.withLock {
        require(supportsYandex()) { "Yandex is unavailable in this build" }
        val subscription = _account.value?.subscriptions?.firstOrNull { it.uuid == subscriptionId }
        require(subscription?.capabilities?.yandexRelay == true && subscription.isActiveAt(Instant.now())) {
            "Yandex access is unavailable for this subscription"
        }
        YandexContract.validateDocumentUrl(documentUrl)
        YandexContract.validateProviderAuth(providerAuth)
        val token = requireToken()
        val expectedDeviceId = withContext(Dispatchers.IO) { deviceIdentity.deviceId() }
        val envelope = try {
            apiClient.yandexTunnelProfile(token, subscriptionId, documentUrl, providerAuth)
        } catch (error: ApiException.Unauthorized) {
            clearAuthentication(expectedToken = token)
            throw error
        }
        val plaintext = withContext(Dispatchers.IO) { profileDecryptor.decrypt(envelope) }
        val yandex = try {
            withContext(Dispatchers.Default) {
                val profile = profileParser.parse(plaintext, subscriptionId, expectedDeviceId)
                require(profile.version == 3 && profile.engine == TunnelEngineKind.LEVIK_YANDEX)
                val bootstrap = requireNotNull(profile.yandexBootstrap)
                require(bootstrap.documentUrl == documentUrl &&
                    bootstrap.providerAuth.token == providerAuth.token &&
                    bootstrap.providerAuth.balancerUrl.trimEnd('/') == providerAuth.balancerUrl.trimEnd('/')
                ) { "Yandex document authorization does not match the request" }
                validateYandexProfileBinding(envelope.aad, profile, expectedDeviceId)
                tunnelProfilePreparer.prepare(profile)
            }
        } finally {
            plaintext.fill(0)
        }
        sessionCacheMutex.withLock {
            requireCurrentSession(token)
            val currentSubscription = _account.value?.subscriptions?.firstOrNull { it.uuid == subscriptionId }
            require(currentSubscription?.capabilities?.yandexRelay == true && currentSubscription.isActiveAt(Instant.now())) {
                "Yandex access is unavailable for this subscription"
            }
            val cached = _tunnelProfile.value ?: withContext(Dispatchers.IO) { cachedTunnelBlocking() }
            val prepared = mergeYandexProfile(cached?.takeIf { it.subscriptionId == subscriptionId }, yandex)
            persistPreparedTunnel(prepared)
            withContext(Dispatchers.IO) {
                val encoded = documentUrl.encodeToByteArray()
                try { secureStore.put(SecureFileStore.YANDEX_DOCUMENT, encoded) } finally { encoded.fill(0) }
            }
            if (selectAfterPreparation) selectServer("yandex:document")
            _tunnelProfile.value = prepared
            prepared
        }
    }

    suspend fun savedTelemostUrl(): String? = withContext(Dispatchers.IO) {
        val bytes = secureStore.get(SecureFileStore.YANDEX_TELEMOST) ?: return@withContext null
        try { runCatching { YandexContract.validateConferenceUrl(bytes.decodeToString()) }.getOrNull() } finally { bytes.fill(0) }
    }

    suspend fun saveTelemostUrl(url: String) = withContext(Dispatchers.IO) {
        val bytes = YandexContract.validateConferenceUrl(url).encodeToByteArray()
        try { secureStore.put(SecureFileStore.YANDEX_TELEMOST, bytes) } finally { bytes.fill(0) }
    }

    suspend fun prepareTelemostTunnel(
        subscriptionId: String,
        conferenceUrl: String,
        selectAfterPreparation: Boolean = true,
    ): PreparedTunnelProfile = profileMutex.withLock {
        require(supportsYandex()) { "Yandex is unavailable in this build" }
        val subscription = _account.value?.subscriptions?.firstOrNull { it.uuid == subscriptionId }
        require(subscription?.capabilities?.yandexRelay == true && subscription.isActiveAt(Instant.now())) {
            "Yandex access is unavailable for this subscription"
        }
        YandexContract.validateConferenceUrl(conferenceUrl)
        val token = requireToken()
        val expectedDeviceId = withContext(Dispatchers.IO) { deviceIdentity.deviceId() }
        val envelope = try {
            apiClient.telemostTunnelProfile(token, subscriptionId, conferenceUrl)
        } catch (error: ApiException.Unauthorized) {
            clearAuthentication(expectedToken = token)
            throw error
        }
        val plaintext = withContext(Dispatchers.IO) { profileDecryptor.decrypt(envelope) }
        val yandex = try {
            withContext(Dispatchers.Default) {
                val profile = profileParser.parse(plaintext, subscriptionId, expectedDeviceId)
                require(profile.version == 4 && profile.engine == TunnelEngineKind.LEVIK_YANDEX)
                val bootstrap = requireNotNull(profile.telemostBootstrap)
                require(bootstrap.conferenceUrl == conferenceUrl) { "Telemost link does not match the request" }
                validateYandexProfileBinding(envelope.aad, profile, expectedDeviceId)
                tunnelProfilePreparer.prepare(profile)
            }
        } finally {
            plaintext.fill(0)
        }
        sessionCacheMutex.withLock {
            requireCurrentSession(token)
            val currentSubscription = _account.value?.subscriptions?.firstOrNull { it.uuid == subscriptionId }
            require(currentSubscription?.capabilities?.yandexRelay == true && currentSubscription.isActiveAt(Instant.now())) {
                "Yandex access is unavailable for this subscription"
            }
            val cached = _tunnelProfile.value ?: withContext(Dispatchers.IO) { cachedTunnelBlocking() }
            val prepared = mergeYandexProfile(cached?.takeIf { it.subscriptionId == subscriptionId }, yandex)
            persistPreparedTunnel(prepared)
            withContext(Dispatchers.IO) {
                val encoded = conferenceUrl.encodeToByteArray()
                try { secureStore.put(SecureFileStore.YANDEX_TELEMOST, encoded) } finally { encoded.fill(0) }
            }
            if (selectAfterPreparation) selectServer("yandex:telemost")
            _tunnelProfile.value = prepared
            prepared
        }
    }

    suspend fun initialize() {
        val token = readToken()
        _session.value = if (token == null) SessionStatus.SignedOut else SessionStatus.Authenticated
        retryPendingRevocation()
        if (token == null) {
            return
        }
        try {
            refreshAccount()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The cache and local session are already available during a control-plane outage.
        }
    }

    suspend fun hasAppDataDisclosureConsent(): Boolean = withContext(Dispatchers.IO) {
        val bytes = runCatching {
            secureStore.get(SecureFileStore.APP_DATA_DISCLOSURE_CONSENT)
        }.getOrNull() ?: return@withContext false
        try {
            bytes.contentEquals(APP_DATA_DISCLOSURE_CONSENT_VALUE)
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun acceptAppDataDisclosure() = withContext(Dispatchers.IO) {
        secureStore.put(
            SecureFileStore.APP_DATA_DISCLOSURE_CONSENT,
            APP_DATA_DISCLOSURE_CONSENT_VALUE,
        )
    }

    suspend fun beginLogin(accountActivationSupported: Boolean): AuthChallengeResponse =
        authMutex.withLock {
            val request = withContext(Dispatchers.IO) {
                AuthChallengeRequest(
                    accountActivationSupported = accountActivationSupported,
                    publicKeySpki = deviceIdentity.publicKeySpkiBase64Url(),
                    deviceLabel = deviceLabel(),
                    deviceModel = Build.MODEL.sanitized(MAX_DEVICE_FIELD_LENGTH),
                    deviceOs = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
                        .sanitized(MAX_DEVICE_FIELD_LENGTH),
                    appVersion = BuildConfig.VERSION_NAME,
                    requestSigningAlgorithm = deviceIdentity.requestSigningAlgorithm(),
                    profileEncryptionAlgorithm = deviceIdentity.profileEncryptionAlgorithm(),
                ).withNumberMatch(accountActivationSupported)
            }
            apiClient.createChallenge(request)
        }

    /** Direct builds ask to be approved by number on the user's other devices; Google Play builds do not. */
    private fun AuthChallengeRequest.withNumberMatch(accountActivationSupported: Boolean): AuthChallengeRequest {
        if (BuildConfig.IS_PLAY_DISTRIBUTION || !accountActivationSupported) return this
        val hint = secureStore.get(SecureFileStore.ACCOUNT_HINT)
            ?.let { bytes -> String(bytes, Charsets.UTF_8).also { bytes.fill(0) } }
            ?.takeIf(LoginApproval::isAccountHint)
        return copy(numberMatchSupported = true, accountHint = hint)
    }

    internal suspend fun claimDevicePairing(secret: PairingSecret): Unit = authMutex.withLock {
        when (secret) {
            is PairingSecret.Token -> require(secret.value.matches(Regex("[A-Za-z0-9_-]{43}"))) { "Invalid pairing token" }
            is PairingSecret.Code -> require(ActivationCodeParser.parsePairingCode(secret.value) == secret.value) { "Invalid pairing code" }
        }
        if (readToken() != null) {
            throw ApiException.Rejected("pairing_requires_sign_out", false, 409)
        }
        val request = withContext(Dispatchers.IO) {
            DevicePairingRequest(
                pairingToken = (secret as? PairingSecret.Token)?.value,
                pairingCode = (secret as? PairingSecret.Code)?.value,
                publicKeySpki = deviceIdentity.publicKeySpkiBase64Url(),
                deviceLabel = deviceLabel(),
                deviceModel = Build.MODEL.sanitized(MAX_DEVICE_FIELD_LENGTH),
                deviceOs = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
                    .sanitized(MAX_DEVICE_FIELD_LENGTH),
                appVersion = BuildConfig.VERSION_NAME,
                requestSigningAlgorithm = deviceIdentity.requestSigningAlgorithm(),
                profileEncryptionAlgorithm = deviceIdentity.profileEncryptionAlgorithm(),
            )
        }
        val response = apiClient.claimDevicePairing(request)
        val accessToken = requireNotNull(response.accessToken)
        require(accessToken.length in 32..MAX_ACCESS_TOKEN_LENGTH) { "Invalid access token" }
        writeSessionToken(accessToken)
    }

    suspend fun activateDeviceTrial(): MobileAccountResponse = authMutex.withLock {
        check(readToken() == null) { "A signed-in session cannot be replaced by a device trial" }
        val request = withContext(Dispatchers.IO) {
            DeviceTrialActivationRequest(
                trialBinding = trialDeviceBinding.value(),
                publicKeySpki = deviceIdentity.publicKeySpkiBase64Url(),
                deviceLabel = deviceLabel(),
                deviceModel = Build.MODEL.sanitized(MAX_DEVICE_FIELD_LENGTH),
                deviceOs = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
                    .sanitized(MAX_DEVICE_FIELD_LENGTH),
                appVersion = BuildConfig.VERSION_NAME,
                requestSigningAlgorithm = deviceIdentity.requestSigningAlgorithm(),
                profileEncryptionAlgorithm = deviceIdentity.profileEncryptionAlgorithm(),
            )
        }
        val response = apiClient.activateDeviceTrial(request)
        val accessToken = requireNotNull(response.accessToken)
        require(accessToken.length in 32..MAX_ACCESS_TOKEN_LENGTH) {
            "Invalid access token"
        }
        writeSessionToken(accessToken)
        refreshAccount()
    }

    suspend fun activateMobileTrial(): MobileAccountResponse = authMutex.withLock {
        val token = requireToken()
        apiClient.activateMobileTrial(token)
        refreshAccount()
    }

    suspend fun pollLogin(loginToken: String): LoginPollResult = authMutex.withLock {
        require(loginToken.length in 16..MAX_LOGIN_TOKEN_LENGTH) { "Invalid login token" }
        val response = apiClient.pollStatus(AuthStatusRequest(loginToken))
        when (val state = LoginState.fromWire(response.state)) {
            LoginState.PENDING -> LoginPollResult.Pending(response.pollIntervalSeconds)
            LoginState.EXPIRED -> LoginPollResult.Expired
            LoginState.DENIED -> LoginPollResult.Denied
            LoginState.DECLINED -> LoginPollResult.Declined
            LoginState.AUTHENTICATED -> {
                val accessToken = requireNotNull(response.accessToken)
                require(accessToken.length in 32..MAX_ACCESS_TOKEN_LENGTH) {
                    "Invalid access token"
                }
                writeSessionToken(accessToken)
                response.accountHint
                    ?.takeIf { !BuildConfig.IS_PLAY_DISTRIBUTION && LoginApproval.isAccountHint(it) }
                    ?.let { hint ->
                        withContext(Dispatchers.IO) {
                            secureStore.put(SecureFileStore.ACCOUNT_HINT, hint.toByteArray(Charsets.UTF_8))
                        }
                    }
                refreshAccount()
                LoginPollResult.Authenticated
            }
        }
    }

    suspend fun refreshAccount(): MobileAccountResponse {
        val token = requireToken()
        return try {
            apiClient.account(token).also { response ->
                profileMutex.withLock {
                    sessionCacheMutex.withLock {
                        requireCurrentSession(token)
                        reconcileCachedProfile(response)
                        _account.value = response
                    }
                }
            }
        } catch (error: ApiException) {
            if (error is ApiException.Unauthorized || error is ApiException.Rejected && error.code == "device_revoked") {
                invalidateTunnelAuthorization(token)
            }
            throw error
        }
    }

    suspend fun prepareTunnel(subscriptionId: String): PreparedTunnelProfile =
        profileMutex.withLock {
            require(subscriptionId.matches(UUID_OR_SAFE_ID)) { "Invalid subscription id" }
            val token = requireToken()
            val expectedDeviceId = withContext(Dispatchers.IO) {
                deviceIdentity.deviceId()
            }
            val xrayPrepared = try {
                fetchPreparedTunnelProfile(
                    token = token,
                    subscriptionId = subscriptionId,
                    expectedDeviceId = expectedDeviceId,
                    engine = null,
                )
            } catch (error: ApiException) {
                if (isCachedProfileAccessDenied(error)) {
                    invalidateTunnelAuthorization(token, subscriptionId.takeUnless { error is ApiException.Unauthorized })
                }
                throw error
            }
            val relayCapabilityEnabled =
                TunnelEngineKind.LEVIK_RELAY in supportedTunnelEngines &&
                    _account.value?.subscriptions
                        ?.firstOrNull { it.uuid == subscriptionId }
                        ?.capabilities
                        ?.whitelistRelay == true
            val cached = sessionCacheMutex.withLock {
                requireCurrentSession(token)
                _tunnelProfile.value ?: withContext(Dispatchers.IO) { cachedTunnelBlocking() }
            }
            val cachedRelay = cached
                ?.takeIf { relayCapabilityEnabled && it.subscriptionId == subscriptionId }
            val freshRelay = if (relayCapabilityEnabled) {
                try {
                    fetchPreparedTunnelProfile(
                        token = token,
                        subscriptionId = subscriptionId,
                        expectedDeviceId = expectedDeviceId,
                        engine = RELAY_ENGINE_WIRE_NAME,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: ApiException.Unauthorized) {
                    invalidateTunnelAuthorization(token)
                    throw error
                } catch (error: Throwable) {
                    AppLogger.w(
                        "AppRepository",
                        "Relay profile refresh failed",
                    )
                    cachedRelay?.takeIf { canUseCachedRelayProfileAfter(error, it, Instant.now()) }
                }
            } else {
                null
            }
            val base = mergePreparedProfiles(xrayPrepared, freshRelay)
            sessionCacheMutex.withLock {
                requireCurrentSession(token)
                val cachedYandex = cached?.takeIf {
                    it.subscriptionId == subscriptionId && supportsYandex() &&
                        _account.value?.subscriptions?.firstOrNull { sub -> sub.uuid == subscriptionId }
                            ?.let { sub -> sub.capabilities.yandexRelay && sub.isActiveAt(Instant.now()) } == true
                }?.servers?.filter { it.engine == TunnelEngineKind.LEVIK_YANDEX && it.hasUsableYandexAuth() }
                    .orEmpty()
                val prepared = base.copy(servers = base.servers + cachedYandex)
                persistPreparedTunnel(prepared)
                val selected = selectedServerId()
                if (selected == null || prepared.servers.none { it.id == selected }) {
                    val defaultServer = prepared.servers
                        .firstOrNull { it.isEligibleForAutomaticSelection() }
                        ?: prepared.servers.first()
                    selectServer(defaultServer.id)
                }
                _tunnelProfile.value = prepared
                prepared
            }
        }

    internal suspend fun admitsCachedRelay(profile: PreparedTunnelProfile): Boolean =
        readToken() != null && canReuseRelayCache(profile, _account.value?.subscriptions, Instant.now())

    /** Refreshes the short-lived relay access without depending on a regular-server profile fetch. */
    suspend fun prepareRelayConnection(
        subscriptionId: String,
        forceRefresh: Boolean = false,
    ): PreparedTunnelProfile {
        // A device-bound credential remains valid during a temporary account API outage.
        // Known revocation still fails closed; the relay endpoint authorizes every renewal.
        return profileMutex.withLock connection@{
            require(subscriptionId.matches(UUID_OR_SAFE_ID)) { "Invalid subscription id" }
            val token = requireToken()
            if (TunnelEngineKind.LEVIK_RELAY !in supportedTunnelEngines) {
                throw ApiException.Rejected("relay_not_available", retryable = false, status = 403)
            }
            val knownAccount = _account.value
            val cached = sessionCacheMutex.withLock {
                requireCurrentSession(token)
                (_tunnelProfile.value ?: withContext(Dispatchers.IO) { cachedTunnelBlocking() })
                    ?.takeIf { it.subscriptionId == subscriptionId }
            }
            if (!forceRefresh && cached != null &&
                canReuseRelayCache(cached, knownAccount?.subscriptions, Instant.now()) &&
                !relayProfileRefreshDue(cached, Instant.now())
            ) {
                return@connection cached
            }
            val expectedDeviceId = withContext(Dispatchers.IO) { deviceIdentity.deviceId() }
            val relay = try {
                fetchPreparedTunnelProfile(
                    token = token,
                    subscriptionId = subscriptionId,
                    expectedDeviceId = expectedDeviceId,
                    engine = RELAY_ENGINE_WIRE_NAME,
                )
            } catch (error: ApiException.Unauthorized) {
                invalidateTunnelAuthorization(token)
                throw error
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (cached != null && isRelayAccessDenied(error)) {
                    sessionCacheMutex.withLock {
                        requireCurrentSession(token)
                        val revoked = withoutRelayServers(cached)
                        persistPreparedTunnel(revoked)
                        _tunnelProfile.value = revoked
                    }
                }
                if (cached == null || !canUseCachedRelayProfileAfter(
                        error, cached, Instant.now(), knownAccount?.subscriptions,
                    )
                ) throw error
                return@connection sessionCacheMutex.withLock {
                    requireCurrentSession(token)
                    requireRelayEntitlement(subscriptionId)
                    // Time spent retrying the API must not carry the cache past its hard expiry.
                    if (!hasUsableRelayCredential(cached, Instant.now())) throw error
                    cached
                }
            }
            val prepared = replaceRelayProfile(cached, relay)
            sessionCacheMutex.withLock {
                requireCurrentSession(token)
                // This successful authenticated endpoint supersedes an old account snapshot
                // (for example after payment). A newer explicit denial still wins the race.
                if (_account.value !== knownAccount) requireRelayEntitlement(subscriptionId)
                persistPreparedTunnel(prepared)
                _tunnelProfile.value = prepared
            }
            prepared
        }
    }

    private fun requireRelayEntitlement(subscriptionId: String) {
        if (TunnelEngineKind.LEVIK_RELAY !in supportedTunnelEngines) {
            throw ApiException.Rejected("relay_not_available", retryable = false, status = 403)
        }
        relayEntitlementFailure(subscriptionId, _account.value?.subscriptions, Instant.now())?.let { code ->
            throw ApiException.Rejected(code, retryable = false, status = 403)
        }
    }

    private suspend fun fetchPreparedTunnelProfile(
        token: String,
        subscriptionId: String,
        expectedDeviceId: String,
        engine: String?,
    ): PreparedTunnelProfile {
        val envelope = apiClient.tunnelProfile(token, subscriptionId, engine)
        val plaintext = withContext(Dispatchers.IO) {
            profileDecryptor.decrypt(envelope)
        }
        return try {
            val profile = withContext(Dispatchers.Default) {
                profileParser.parse(plaintext, subscriptionId, expectedDeviceId)
            }
            val previous = _tunnelProfile.value ?: cachedTunnel()
            withContext(Dispatchers.Default) {
                val prepared = tunnelProfilePreparer.prepare(profile)
                com.leviknet.vpn.vpn.retainExternalPool(prepared, previous)
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun persistPreparedTunnel(prepared: PreparedTunnelProfile) {
        val encoded = withContext(Dispatchers.Default) {
            json.encodeToString(PreparedTunnelProfile.serializer(), prepared)
                .encodeToByteArray()
        }
        try {
            withContext(Dispatchers.IO) {
                secureStore.put(SecureFileStore.TUNNEL_PROFILE, encoded)
            }
        } finally {
            encoded.fill(0)
        }
    }

    suspend fun cachedTunnel(): PreparedTunnelProfile? = sessionCacheMutex.withLock {
        val profile = withContext(Dispatchers.IO) { cachedTunnelBlocking() }
        _tunnelProfile.value = profile
        profile
    }

    private fun cachedTunnelBlocking(): PreparedTunnelProfile? {
        val bytes = try {
            secureStore.get(SecureFileStore.TUNNEL_PROFILE)
        } catch (_: Exception) {
            secureStore.remove(SecureFileStore.TUNNEL_PROFILE)
            return null
        } ?: return null

        return try {
            val decoded = json.decodeFromString<PreparedTunnelProfile>(bytes.decodeToString())
            val sanitized = com.leviknet.vpn.vpn.enforceExternalPoolAccess(decoded.copy(servers = decoded.servers.filter {
                it.engine in supportedTunnelEngines &&
                    (it.engine != TunnelEngineKind.LEVIK_YANDEX || supportsYandex()) &&
                    // Caches from before 2.8.3 may hold Remnawave's stub link as a server.
                    !it.isSubscriptionPlaceholder()
            }))
            if (sanitized != decoded) persistPreparedTunnelBlocking(sanitized)
            sanitized
        } catch (_: Exception) {
            secureStore.remove(SecureFileStore.TUNNEL_PROFILE)
            null
        } finally {
            bytes.fill(0)
        }
    }

    private fun persistPreparedTunnelBlocking(prepared: PreparedTunnelProfile) {
        val encoded = json.encodeToString(PreparedTunnelProfile.serializer(), prepared)
            .encodeToByteArray()
        try {
            secureStore.put(SecureFileStore.TUNNEL_PROFILE, encoded)
        } finally {
            encoded.fill(0)
        }
    }

    suspend fun selectedServerId(): String? = withContext(Dispatchers.IO) {
        selectedServerIdBlocking()
    }

    private fun selectedServerIdBlocking(): String? =
        try {
            secureStore.get(SecureFileStore.SELECTED_SERVER)
                ?.let { bytes ->
                    try {
                        bytes.decodeToString()
                    } finally {
                        bytes.fill(0)
                    }
                }
        } catch (_: Exception) {
            secureStore.remove(SecureFileStore.SELECTED_SERVER)
            null
        }

    suspend fun selectServer(serverId: String) = withContext(Dispatchers.IO) {
        require(serverId.matches(SAFE_SERVER_ID)) { "Invalid server identifier" }
        secureStore.put(SecureFileStore.SELECTED_SERVER, serverId.encodeToByteArray())
    }

    suspend fun revokeDevice(subscriptionId: String, deviceId: String) {
        val token = requireToken()
        apiClient.revokeDevice(token, subscriptionId, deviceId)
        refreshAccount()
    }

    suspend fun setSubscriptionShield(subscriptionId: String, enabled: Boolean) {
        val token = requireToken()
        apiClient.setSubscriptionShield(token, subscriptionId, enabled)
        refreshAccount()
    }

    suspend fun authorizeActivation(code: String) {
        val token = requireToken()
        apiClient.authorizeActivation(token, code)
    }

    /** A QR and code that sign a new device in to this account; valid for five minutes. */
    suspend fun createDevicePairing(): CreatedDevicePairing {
        val response = apiClient.devicePairings(requireToken(), DevicePairingsRequest(op = "create"))
        val pairing = requireNotNull(response.pairing) { "Mobile API returned no pairing" }
        require(
            DeepLinkRouter.pairingToken(pairing.uri) != null &&
                ActivationCodeParser.parsePairingCode(pairing.code) == pairing.code &&
                PAIRING_ID.matches(pairing.id),
        ) { "Mobile API returned an invalid pairing" }
        return pairing
    }

    /** pending, connected or expired, with the name of the device that signed in. */
    suspend fun devicePairingStatus(id: String): DevicePairingsResponse {
        require(PAIRING_ID.matches(id)) { "Invalid pairing" }
        return apiClient.devicePairings(requireToken(), DevicePairingsRequest(op = "status", id = id))
    }

    suspend fun cancelDevicePairing(id: String) {
        require(PAIRING_ID.matches(id)) { "Invalid pairing" }
        apiClient.devicePairings(requireToken(), DevicePairingsRequest(op = "cancel", id = id))
    }

    suspend fun fetchFreeProxyLink(): String = fetchFreeProxyDestination(apiClient::freeProxy)

    suspend fun catalog(): CatalogResponse = apiClient.catalog(requireToken())

    suspend fun syncedSettings(): kotlinx.serialization.json.JsonElement = apiClient.settings(requireToken())

    suspend fun updateSyncedSettings(
        changes: Map<String, kotlinx.serialization.json.JsonPrimitive>,
    ): kotlinx.serialization.json.JsonElement = apiClient.updateSettings(requireToken(), changes)

    /** Returns whether the account shares presence; false means nothing was stored. */
    suspend fun reportPresence(report: com.leviknet.vpn.core.platform.PresenceReport): Boolean =
        apiClient.reportPresence(requireToken(), report)

    suspend fun clearPresence() {
        val token = readToken() ?: return
        apiClient.clearPresence(token)
    }

    /** Sign-ins on the user's other devices waiting for this phone; see core/auth/LoginApproval.kt. */
    suspend fun pendingApprovals(): List<PendingApproval> =
        LoginApproval.parse(apiClient.approvals(requireToken()).approvals, Instant.now())

    /** True when the sign-in was approved, false when it was declined. */
    suspend fun decideApproval(id: String, number: Int?): Boolean =
        apiClient.decideApproval(requireToken(), id, number).state == "approved"

    /** The account's apps and the commands sent lately; see core/platform/RemoteCommands.kt. */
    suspend fun remoteDevices(): kotlinx.serialization.json.JsonObject = apiClient.remoteDevices(requireToken())

    suspend fun issueCommand(deviceId: String, command: String, replyKey: String?): kotlinx.serialization.json.JsonObject =
        apiClient.issueCommand(requireToken(), deviceId, command, replyKey)

    suspend fun takeCommands(): kotlinx.serialization.json.JsonObject = apiClient.takeCommands(requireToken())

    suspend fun takeNotifications(): kotlinx.serialization.json.JsonObject = apiClient.takeNotifications(requireToken())

    suspend fun reportHomeSighting(homeId: String, window: Long, proof: String): kotlinx.serialization.json.JsonObject =
        apiClient.reportHomeSighting(requireToken(), homeId, window, proof)

    suspend fun commandResult(id: String, result: String, detail: String?) =
        apiClient.commandResult(requireToken(), id, result, detail)

    /** The live event stream of this session; see core/platform/LiveEvents.kt. */
    suspend fun openEvents(): javax.net.ssl.HttpsURLConnection = apiClient.openEvents(requireToken())

    /** LevikDrop, docs/levik-drop.md "Website API". */
    suspend fun dropPresence(key: String) = dropRequest { apiClient.dropPresence(it, key) }

    suspend fun clearDropPresence() {
        val token = readToken() ?: return
        apiClient.clearDropPresence(token)
    }

    suspend fun dropDevices(): kotlinx.serialization.json.JsonObject = dropRequest { apiClient.dropDevices(it) }

    suspend fun dropTransfers(): kotlinx.serialization.json.JsonObject = dropRequest { apiClient.dropTransfers(it) }

    suspend fun createDropTransfer(receiverDeviceId: String, fileCount: Int, totalBytes: Long): kotlinx.serialization.json.JsonObject =
        dropRequest { apiClient.createDropTransfer(it, receiverDeviceId, fileCount, totalBytes) }

    suspend fun updateDropTransfer(id: String, action: String, reason: String?): kotlinx.serialization.json.JsonObject =
        dropRequest { apiClient.updateDropTransfer(it, id, action, reason) }

    private suspend fun <T> dropRequest(request: suspend (String) -> T): T {
        val token = requireToken()
        val response = request(token)
        requireCurrentSession(token)
        return response
    }

        /** A one-time link that opens the website signed in; null when it is not a Levik /handoff link. */
    suspend fun webHandoffUrl(target: String): String? =
        apiClient.webHandoff(requireToken(), target).url
            .takeIf(com.leviknet.vpn.core.platform.AppLinks::isHandoffUrl)

    suspend fun createOrder(request: CreateOrderRequest): OrderSummary =
        apiClient.createOrder(requireToken(), request).order

    suspend fun invitePreview(code: String): com.leviknet.vpn.core.network.InvitePreview =
        apiClient.invitePreview(requireToken(), code)

    suspend fun claimInvite(code: String): com.leviknet.vpn.core.network.InviteClaimResult =
        apiClient.claimInvite(requireToken(), code)

    suspend fun family(
        action: String,
        memberId: Long? = null,
        allowed: Boolean? = null,
    ): com.leviknet.vpn.core.network.FamilyResponse = apiClient.family(
        requireToken(),
        com.leviknet.vpn.core.network.FamilyRequest(action, memberId, allowed),
    )

    suspend fun accountRules(): com.leviknet.vpn.core.network.RulesResponse =
        apiClient.accountRules(requireToken())

    /** Tunnel startup admits only local policy for the current account and exact endpoint. */
    suspend fun prepareCachedServiceRoutes(
        profile: PreparedTunnelProfile,
        selected: TunnelServer,
        enabled: Boolean,
    ): PreparedTunnelProfile {
        val base = profile.copy(serviceRoutes = null, serviceRouteOwner = null)
        val token = readToken() ?: return base
        val owner = serviceRouteOwner(token)
        val stored = try {
            withContext(Dispatchers.IO) { readServiceRoutes(profile.subscriptionId, owner) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        return sessionCacheMutex.withLock {
            requireCurrentSession(token)
            _serviceRouteDetail.value = null
            if (serviceRouteSubscriptionId != profile.subscriptionId) {
                serviceRouteSubscriptionId = profile.subscriptionId
                pendingServiceRoutes = null
                lastServiceRouteReport.value = null
                _activeServiceRoutes.value = null
                _serviceRouteExclusions.value = false
            }
            if (serviceRouteEndpoint(profile, selected) == null) {
                if (selected.isStandardMobileServer() && profile.ltePersonal?.entry == selected.syncHost() && selected.syncPort() == 443) {
                    _serviceRouteDetail.value = "lte_personal"
                }
                _serviceRouteState.value = "suspended"
                return@withLock base
            }
            val existing = pendingServiceRoutes?.takeIf { it.belongsTo(profile.subscriptionId, owner) }?.policy
            val cached = existing?.takeIf { stored == null || it.revision >= stored.revision } ?: stored
            val applicable = cached?.let {
                CachedServiceRoutes(profile.subscriptionId, owner, it).forEndpoint(profile.subscriptionId, owner, selected)
            }
            if (applicable == null || (selected.engine == TunnelEngineKind.LEVIK_TUIC && applicable.rules.isNotEmpty())) {
                // A registry for a different endpoint cannot configure this transport.
                _activeServiceRoutes.value = null
                _serviceRouteExclusions.value = false
                _serviceRouteState.value = when {
                    applicable != null -> "unsupported"
                    enabled -> "pending"
                    else -> "disabled"
                }
                return@withLock base
            }
            pendingServiceRoutes = CachedServiceRoutes(profile.subscriptionId, owner, applicable)
            _serviceRouteState.value = "pending"
            base.copy(serviceRoutes = applicable, serviceRouteOwner = owner)
        }
    }

    /** Control-plane policy is refreshed only once the selected transport is running. */
    suspend fun refreshServiceRoutes(
        profile: PreparedTunnelProfile,
        selected: TunnelServer,
        enabled: Boolean,
        isCurrent: () -> Boolean,
    ): ServiceRouteProfile? {
        val endpoint = serviceRouteEndpoint(profile, selected) ?: return null
        val token = readToken() ?: return null
        val owner = serviceRouteOwner(token)
        if (!enabled && !sessionCacheMutex.withLock {
                pendingServiceRoutes?.belongsTo(profile.subscriptionId, owner) == true
            }
        ) return null
        val response = apiClient.serviceRouteProfile(token, com.leviknet.vpn.core.network.ServiceRouteProfileRequest(
            profile.subscriptionId, endpoint,
        ))
        val policy = response.profile ?: return null
        require(policy.exitFor(selected) != null) { "Service route registry does not include the selected endpoint" }
        if (selected.engine == TunnelEngineKind.LEVIK_TUIC && policy.rules.isNotEmpty()) {
            sessionCacheMutex.withLock {
                requireCurrentServiceRouteScope(token, profile.subscriptionId)
                if (!isCurrent()) return null
                _serviceRouteState.value = "unsupported"
            }
            apiClient.reportServiceRoutes(token, ServiceRouteReport(policy.revision, policy.fingerprint, "unsupported", emptyList(), "tuic_not_supported"))
            return null
        }
        return sessionCacheMutex.withLock {
            requireCurrentServiceRouteScope(token, profile.subscriptionId)
            if (!isCurrent()) return@withLock null
            val previous = pendingServiceRoutes?.takeIf { it.belongsTo(profile.subscriptionId, owner) }?.policy
            if (previous != null && policy.revision < previous.revision) return@withLock null
            pendingServiceRoutes = CachedServiceRoutes(profile.subscriptionId, owner, policy)
            policy
        }
    }

    private fun serviceRouteEndpoint(profile: PreparedTunnelProfile, selected: TunnelServer): ServiceRouteEndpoint? {
        if (profile.gameOnly || selected.engine !in setOf(TunnelEngineKind.XRAY, TunnelEngineKind.LEVIK_TUIC) ||
            selected.isMobileServer() || selected.isHomeRoadServer() || selected.id.startsWith("external:")
        ) return null
        val host = selected.syncHost() ?: return null
        val port = selected.syncPort() ?: return null
        val protocol = if (selected.engine == TunnelEngineKind.LEVIK_TUIC) "tuic" else
            (selected.outbound["protocol"] as? JsonPrimitive)?.content ?: return null
        return ServiceRouteEndpoint(host, port, protocol)
    }

    /** Launched after connection; this optional receipt must never delay a protected transport. */
    suspend fun reportSuspendedServiceRoutes(subscriptionId: String) {
        try {
            val token = requireToken()
            val report = sessionCacheMutex.withLock {
                requireCurrentServiceRouteScope(token, subscriptionId)
                _activeServiceRoutes.value?.takeIf { _serviceRouteState.value == "suspended" }
                    ?.let { ServiceRouteReport(it.revision, it.fingerprint, "suspended", emptyList()) }
            } ?: return
            requireCurrentServiceRouteScope(token, subscriptionId)
            apiClient.reportServiceRoutes(token, report)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) { /* An old target or offline control plane does not alter this transport. */ }
    }

    suspend fun reportServiceRoutes(report: ServiceRouteReport, expectedOwner: String? = null) {
        val token = requireToken()
        val owner = serviceRouteOwner(token)
        if (expectedOwner != null && expectedOwner != owner) throw ApiException.Unauthorized()
        val effective = sessionCacheMutex.withLock {
            requireCurrentSession(token)
            val pending = requireNotNull(pendingServiceRoutes?.takeIf {
                it.owner == owner && it.subscriptionId == serviceRouteSubscriptionId && it.policy.fingerprint == report.fingerprint
            }) { "Service route report is no longer current" }
            var normalized = if (pending.policy.revision > report.revision) report.copy(revision = pending.policy.revision) else report
            if (normalized.state == "applied") {
                pending.takeIf { it.policy.revision == normalized.revision }?.let { candidate ->
                    try {
                        withContext(Dispatchers.IO) {
                            val current = readServiceRouteSet()
                            val updated = current.updated(candidate)
                            if (updated != current) {
                                val bytes = json.encodeToString(CachedServiceRouteSet.serializer(), updated).encodeToByteArray()
                                try { secureStore.put(SecureFileStore.SERVICE_ROUTES, bytes) } finally { bytes.fill(0) }
                            }
                        }
                        _activeServiceRoutes.value = candidate.policy
                    } catch (_: ServiceRouteCacheLimitException) {
                        normalized = normalized.copy(state = "error", detail = "cache_limit")
                    }
                }
            }
            _serviceRouteState.value = normalized.state
            _serviceRouteExclusions.value = normalized.detail == "app_exclusions_active"
            _serviceRouteDetail.value = normalized.detail
            lastServiceRouteReport.value = normalized
            normalized
        }
        requireCurrentSession(token)
        apiClient.reportServiceRoutes(token, effective)
    }

    suspend fun acknowledgeUnchangedServiceRoutes(policy: ServiceRouteProfile) {
        val previous = lastServiceRouteReport.value?.takeIf { it.fingerprint == policy.fingerprint }
        reportServiceRoutes(previous?.copy(revision = policy.revision)
            ?: ServiceRouteReport(policy.revision, policy.fingerprint, "applied", emptyList()))
    }

    fun requiresLocalServiceRoutes(): Boolean = _serviceRouteState.value in setOf("pending", "applied", "error") &&
        (_activeServiceRoutes.value?.rules?.isNotEmpty() == true || pendingServiceRoutes?.policy?.rules?.isNotEmpty() == true)

    fun serviceRoutesStopped() {
        if (_serviceRouteState.value != "suspended" && requiresLocalServiceRoutes()) _serviceRouteState.value = "pending"
    }

    private fun readServiceRoutes(subscriptionId: String, owner: String): ServiceRouteProfile? {
        val cached = readServiceRouteSet().records.singleOrNull { it.belongsTo(subscriptionId, owner) } ?: return null
        cached.policy.validate()
        return cached.policy
    }

    private fun readServiceRouteSet(): CachedServiceRouteSet {
        val bytes = secureStore.get(SecureFileStore.SERVICE_ROUTES) ?: return CachedServiceRouteSet()
        return try {
            json.decodeFromString(CachedServiceRouteSet.serializer(), bytes.decodeToString()).also { cached ->
                require(cached.records.size <= 100)
                require(cached.records.map { it.owner to it.subscriptionId }.distinct().size == cached.records.size)
            }
        } finally { bytes.fill(0) }
    }

    @Serializable
    internal data class CachedServiceRoutes(val subscriptionId: String, val owner: String, val policy: ServiceRouteProfile) {
        fun belongsTo(subscription: String, sessionOwner: String): Boolean = subscriptionId == subscription && owner == sessionOwner

        fun forEndpoint(subscription: String, sessionOwner: String, selected: TunnelServer): ServiceRouteProfile? =
            policy.takeIf {
                belongsTo(subscription, sessionOwner) && runCatching {
                    it.validate()
                    it.exitFor(selected) != null
                }.getOrDefault(false)
            }
    }

    @Serializable
    internal data class CachedServiceRouteSet(val records: List<CachedServiceRoutes> = emptyList()) {
        fun updated(candidate: CachedServiceRoutes): CachedServiceRouteSet {
            val retained = records.filter { it.owner == candidate.owner && it.subscriptionId != candidate.subscriptionId }
            if (retained.size >= 100) throw ServiceRouteCacheLimitException()
            return CachedServiceRouteSet(retained + candidate)
        }
    }

    internal class ServiceRouteCacheLimitException : IllegalStateException("cache_limit")

    private fun serviceRouteOwner(token: String): String = DeviceIdentity.sha256Hex(token.encodeToByteArray())

    internal suspend fun siteRepairOwner(): Pair<String, String> {
        check(!BuildConfig.IS_PLAY_DISTRIBUTION)
        val token = requireToken()
        return serviceRouteOwner(token) to withContext(Dispatchers.IO) { deviceIdentity.deviceId() }
    }

    internal suspend fun siteRoutes(owner: String, mutation: kotlinx.serialization.json.JsonObject? = null): RepairSnapshot {
        val token = requireToken()
        check(serviceRouteOwner(token) == owner && !BuildConfig.IS_PLAY_DISTRIBUTION)
        val result = apiClient.siteRoutes(token, mutation)
        requireCurrentSession(token)
        return result
    }

    internal suspend fun rememberSiteRepair(owner: String, attempt: SiteRepair?) = sessionCacheMutex.withLock {
        check(serviceRouteOwner(requireToken()) == owner && !BuildConfig.IS_PLAY_DISTRIBUTION)
        withContext(Dispatchers.IO) {
            if (attempt == null) secureStore.remove(SecureFileStore.SITE_REPAIR)
            else {
                check(attempt.owner == owner)
                val data = json.encodeToString(SiteRepair.serializer(), attempt).encodeToByteArray()
                try { secureStore.put(SecureFileStore.SITE_REPAIR, data) } finally { data.fill(0) }
            }
        }
    }

    internal suspend fun pendingSiteRepair(): SiteRepair? {
        if (BuildConfig.IS_PLAY_DISTRIBUTION || !withContext(Dispatchers.IO) { secureStore.contains(SecureFileStore.SITE_REPAIR) }) return null
        val (owner, device) = siteRepairOwner()
        return withContext(Dispatchers.IO) {
            val data = secureStore.get(SecureFileStore.SITE_REPAIR) ?: return@withContext null
            try {
                json.decodeFromString(SiteRepair.serializer(), data.decodeToString()).takeIf {
                    it.owner == owner && it.device == device
                }
            } finally { data.fill(0) }
        }
    }

    private suspend fun requireCurrentServiceRouteScope(token: String, subscriptionId: String) {
        requireCurrentSession(token)
        check(serviceRouteSubscriptionId == subscriptionId) { "Service route subscription is no longer current" }
    }

    suspend fun changeAccountRules(change: com.leviknet.vpn.core.platform.RuleChange): com.leviknet.vpn.core.network.AccountRules =
        apiClient.changeAccountRules(requireToken(), change)

    suspend fun familyHelp(): com.leviknet.vpn.core.network.FamilyHelpResponse =
        apiClient.familyHelp(requireToken())

    suspend fun sendFamilyHelp(memberId: Long, deviceRef: String, command: String): com.leviknet.vpn.core.network.FamilyHelpCommand =
        apiClient.sendFamilyHelp(requireToken(), com.leviknet.vpn.core.network.FamilyHelpRequest(memberId, deviceRef, command))

    suspend fun referrals(): com.leviknet.vpn.core.network.ReferralsResponse =
        apiClient.referrals(requireToken())

    suspend fun openOrderPayment(orderId: Long): String {
        require(orderId > 0) { "Invalid order id" }
        return apiClient.openOrderPayment(requireToken(), orderId).paymentUrl
    }

    suspend fun logout() {
        val token = readToken()
        if (token != null) {
            try {
                apiClient.logout(token)
                withContext(Dispatchers.IO) {
                    secureStore.remove(SecureFileStore.PENDING_REVOCATION_TOKEN)
                }
            } catch (error: ApiException.Unauthorized) {
                withContext(Dispatchers.IO) {
                    secureStore.remove(SecureFileStore.PENDING_REVOCATION_TOKEN)
                }
            } catch (_: Exception) {
                withContext(Dispatchers.IO) {
                    secureStore.put(
                        SecureFileStore.PENDING_REVOCATION_TOKEN,
                        token.encodeToByteArray(),
                    )
                }
            }
        }
        clearLocalSession(keepPendingRevocation = true)
    }

    private suspend fun retryPendingRevocation() {
        val bytes = withContext(Dispatchers.IO) {
            runCatching {
                secureStore.get(SecureFileStore.PENDING_REVOCATION_TOKEN)
            }.getOrNull()
        } ?: return
        val token = try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
        try {
            apiClient.logout(token)
            withContext(Dispatchers.IO) {
                secureStore.remove(SecureFileStore.PENDING_REVOCATION_TOKEN)
            }
        } catch (_: ApiException.Unauthorized) {
            withContext(Dispatchers.IO) {
                secureStore.remove(SecureFileStore.PENDING_REVOCATION_TOKEN)
            }
        } catch (_: Exception) {
            // Keep the encrypted token for the next foreground retry.
        }
    }

    private suspend fun requireToken(): String =
        readToken() ?: throw ApiException.Unauthorized()

    private suspend fun writeSessionToken(token: String) = sessionCacheMutex.withLock {
        withContext(Dispatchers.IO) {
            if (readTokenBlocking() != token) clearServiceRoutesBlocking()
            val encoded = token.encodeToByteArray()
            try { secureStore.put(SecureFileStore.SESSION_TOKEN, encoded) } finally { encoded.fill(0) }
        }
        _session.value = SessionStatus.Authenticated
    }

    private suspend fun requireCurrentSession(expectedToken: String) {
        if (readToken() != expectedToken) throw ApiException.Unauthorized()
    }

    private suspend fun invalidateTunnelAuthorization(token: String, subscriptionId: String? = null) =
        sessionCacheMutex.withLock {
            withContext(Dispatchers.IO) {
                if (readTokenBlocking() != token) return@withContext
                val revoked = cachedTunnelBlocking()?.subscriptionId
                if (subscriptionId == null) {
                    clearAuthenticationBlocking(keepPendingRevocation = false)
                } else if (revoked != subscriptionId) {
                    return@withContext
                }
                clearTunnelProfile()
                if (revoked != null) _revokedTunnelAccess.tryEmit(revoked)
            }
        }

    private suspend fun readToken(): String? = withContext(Dispatchers.IO) {
        readTokenBlocking()
    }

    private fun readTokenBlocking(): String? {
        val bytes = try {
            secureStore.get(SecureFileStore.SESSION_TOKEN)
        } catch (_: Exception) {
            secureStore.remove(SecureFileStore.SESSION_TOKEN)
            return null
        } ?: return null
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun clearLocalSession(keepPendingRevocation: Boolean = false) =
        sessionCacheMutex.withLock {
            withContext(Dispatchers.IO) {
                clearAuthenticationBlocking(keepPendingRevocation)
                clearTunnelProfile()
            }
        }

    private suspend fun clearAuthentication(keepPendingRevocation: Boolean = false, expectedToken: String? = null) =
        sessionCacheMutex.withLock {
            withContext(Dispatchers.IO) {
                if (expectedToken == null || readTokenBlocking() == expectedToken) {
                    clearAuthenticationBlocking(keepPendingRevocation)
                }
            }
        }

    private fun clearAuthenticationBlocking(keepPendingRevocation: Boolean) {
        secureStore.remove(SecureFileStore.SESSION_TOKEN)
        clearServiceRoutesBlocking()
        secureStore.remove(SecureFileStore.YANDEX_DOCUMENT)
        secureStore.remove(SecureFileStore.SITE_REPAIR)
        if (!keepPendingRevocation) {
            secureStore.remove(SecureFileStore.PENDING_REVOCATION_TOKEN)
        }
        _account.value = null
        _session.value = SessionStatus.SignedOut
    }

    private fun clearServiceRoutesBlocking() {
        secureStore.remove(SecureFileStore.SERVICE_ROUTES)
        pendingServiceRoutes = null
        lastServiceRouteReport.value = null
        serviceRouteSubscriptionId = null
        _activeServiceRoutes.value = null
        _serviceRouteState.value = "disabled"
        _serviceRouteExclusions.value = false
        _serviceRouteDetail.value = null
    }

    private suspend fun reconcileCachedProfile(account: MobileAccountResponse) {
        // Caller holds profileMutex then sessionCacheMutex; do not re-enter cachedTunnel().
        val cached = withContext(Dispatchers.IO) { cachedTunnelBlocking() } ?: return
        _tunnelProfile.value = cached
        val subscription = account.subscriptions.firstOrNull { it.uuid == cached.subscriptionId }
        if (subscription?.isActiveAt(Instant.now()) != true) {
            withContext(Dispatchers.IO) {
                clearTunnelProfile()
                _revokedTunnelAccess.tryEmit(cached.subscriptionId)
            }
            return
        }
        val relayUnavailable = !subscription.capabilities.whitelistRelay ||
            TunnelEngineKind.LEVIK_RELAY !in supportedTunnelEngines
        val yandexUnavailable = !subscription.capabilities.yandexRelay || !supportsYandex()
        val filtered = cached.copy(servers = cached.servers.filter {
            (it.engine != TunnelEngineKind.LEVIK_RELAY || !relayUnavailable) &&
                (it.engine != TunnelEngineKind.LEVIK_YANDEX || !yandexUnavailable)
        }, relayCredentialExpiresAt = if (relayUnavailable) null else cached.relayCredentialExpiresAt)
        val sanitized = if (relayUnavailable) com.leviknet.vpn.vpn.withoutExternalPool(filtered) else filtered
        if (sanitized != cached) {
            persistPreparedTunnel(sanitized)
            val selected = selectedServerId()
            if (sanitized.servers.none { it.id == selected }) {
                sanitized.servers.firstOrNull(TunnelServer::isEligibleForAutomaticSelection)
                    ?.let { selectServer(it.id) }
            }
            _tunnelProfile.value = sanitized
        }
    }

    private fun clearTunnelProfile() {
        secureStore.remove(SecureFileStore.TUNNEL_PROFILE)
        secureStore.remove(SecureFileStore.SELECTED_SERVER)
        _tunnelProfile.value = null
    }

    private fun deviceLabel(): String {
        val manufacturer = Build.MANUFACTURER
            .replaceFirstChar { character ->
                if (character.isLowerCase()) character.titlecase(Locale.ROOT) else character.toString()
            }
        return "$manufacturer ${Build.MODEL}".sanitized(MAX_DEVICE_FIELD_LENGTH)
    }

    private fun String.sanitized(maxLength: Int): String =
        replace(CONTROL_CHARACTERS, " ")
            .replace(MULTIPLE_SPACES, " ")
            .trim()
            .take(maxLength)
            .ifBlank { "Android device" }

    companion object {
        private val PAIRING_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private const val MAX_DEVICE_FIELD_LENGTH = 96
        private const val MAX_LOGIN_TOKEN_LENGTH = 512
        private const val MAX_ACCESS_TOKEN_LENGTH = 4096
        private const val RELAY_ENGINE_WIRE_NAME = "levik-relay"
        private val APP_DATA_DISCLOSURE_CONSENT_VALUE =
            "accepted-v1".encodeToByteArray()
        private val CONTROL_CHARACTERS = Regex("\\p{C}")
        private val MULTIPLE_SPACES = Regex("\\s{2,}")
        private val UUID_OR_SAFE_ID = Regex("[A-Za-z0-9._:-]{8,128}")
        private val SAFE_SERVER_ID = Regex("[A-Za-z0-9._:-]{1,128}")
    }
}

internal suspend fun fetchFreeProxyDestination(issueProxy: suspend () -> FreeProxyResponse): String {
    val response = try {
        issueProxy()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
    // The website runs its own issuance flow when the signed API cannot provide a link.
    return response?.takeIf { it.ok }?.link?.let(ExternalUriPolicy::canonicalFreeProxyUrl)
        ?: "https://leviknet.org/#proxy"
}

internal fun TunnelServer.hasUsableYandexAuth(now: Instant = Instant.now()): Boolean =
    yandexConfig?.let { it.expiresAt > now.epochSecond + YANDEX_AUTH_REFRESH_LEAD_SECONDS } == true

internal fun mergeYandexProfile(base: PreparedTunnelProfile?, yandex: PreparedTunnelProfile): PreparedTunnelProfile {
    require(yandex.servers.size == 1 && yandex.servers.single().engine == TunnelEngineKind.LEVIK_YANDEX)
    if (base == null) return yandex
    require(base.subscriptionId == yandex.subscriptionId)
    return base.copy(
        version = maxOf(base.version, yandex.version),
        profileId = yandex.profileId,
        subscriptionExpiresAt = earliestExpiry(base.subscriptionExpiresAt, yandex.subscriptionExpiresAt),
        servers = base.servers.filter { it.engine != TunnelEngineKind.LEVIK_YANDEX } + yandex.servers,
    )
}

private val REGULAR_PROFILE_ENGINES = setOf(
    TunnelEngineKind.XRAY,
    TunnelEngineKind.LEVIK_TUIC,
    TunnelEngineKind.LEVIK_TRUSTTUNNEL,
    TunnelEngineKind.LEVIK_GAME,
)

internal fun mergePreparedProfiles(
    xray: PreparedTunnelProfile,
    relay: PreparedTunnelProfile?,
): PreparedTunnelProfile {
    val relayServers = relay?.servers
        .orEmpty()
        .filter { it.engine == TunnelEngineKind.LEVIK_RELAY }
    if (relayServers.isEmpty()) {
        return withoutRelayServers(xray)
    }
    require(relay?.subscriptionId == xray.subscriptionId) {
        "Relay and Xray subscriptions do not match"
    }
    val profileIds = "${xray.profileId}\u0000${relay.profileId}".encodeToByteArray()
    val compositeId = try {
        MessageDigest.getInstance("SHA-256")
            .digest(profileIds)
            .joinToString(separator = "") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
    } finally {
        profileIds.fill(0)
    }
    return xray.copy(
        version = maxOf(xray.version, relay.version),
        profileId = "composite:$compositeId",
        subscriptionExpiresAt = earliestExpiry(
            xray.subscriptionExpiresAt,
            relay.subscriptionExpiresAt,
        ),
        relayCredentialExpiresAt = relay.relayCredentialExpiresAt,
        servers = xray.servers.filter { it.engine in REGULAR_PROFILE_ENGINES } + relayServers,
    )
}

private fun earliestExpiry(first: String?, second: String?): String? =
    listOfNotNull(first, second)
        .minByOrNull { value -> Instant.parse(value) }

internal fun hasUsableRelayCredential(
    profile: PreparedTunnelProfile,
    now: Instant = Instant.now(),
): Boolean {
    profile.subscriptionExpiresAt?.let { expiry ->
        if (!runCatching { Instant.parse(expiry).isAfter(now) }.getOrDefault(false)) return false
    }
    val expiries = relayCredentialExpiries(profile)
    return expiries.isNotEmpty() && expiries.all { value ->
        runCatching { Instant.parse(value).isAfter(now) }.getOrDefault(false)
    }
}

internal fun relayProfileRefreshDue(
    profile: PreparedTunnelProfile,
    now: Instant,
    refreshLeadSeconds: Long = 5 * 60L,
): Boolean {
    require(refreshLeadSeconds >= 0)
    return !hasUsableRelayCredential(profile, now.plusSeconds(refreshLeadSeconds))
}

private fun relayCredentialExpiries(profile: PreparedTunnelProfile): List<String> {
    val servers = profile.servers.filter { it.engine == TunnelEngineKind.LEVIK_RELAY }
    if (servers.isEmpty()) return emptyList()
    return listOfNotNull(profile.relayCredentialExpiresAt) + servers.map { server ->
        server.relayConfig?.bootstrap?.expiresAt ?: return emptyList()
    }
}

internal fun replaceRelayProfile(
    cached: PreparedTunnelProfile?,
    relay: PreparedTunnelProfile,
    now: Instant = Instant.now(),
): PreparedTunnelProfile {
    require(hasUsableRelayCredential(relay, now)) { "Relay credential is expired or missing" }
    if (cached == null) return relay
    // A fresh, authenticated profile is authoritative for the same subscription's expiry.
    // Keeping the old cache's earlier date would undo a paid renewal during relay refresh.
    val merged = mergePreparedProfiles(cached.copy(subscriptionExpiresAt = relay.subscriptionExpiresAt), relay)
    return merged.copy(
        servers = cached.servers.filter { it.engine != TunnelEngineKind.LEVIK_RELAY } +
            relay.servers.filter { it.engine == TunnelEngineKind.LEVIK_RELAY },
    )
}

internal fun relayEntitlementFailure(
    subscriptionId: String,
    knownSubscriptions: List<com.leviknet.vpn.core.network.SubscriptionSummary>?,
    now: Instant,
): String? {
    if (knownSubscriptions == null) return null
    val subscription = knownSubscriptions.firstOrNull { it.uuid == subscriptionId }
    return when {
        subscription?.isActiveAt(now) != true -> "subscription_inactive"
        !subscription.capabilities.whitelistRelay -> "relay_not_available"
        else -> null
    }
}

internal fun canUseCachedRelayProfileAfter(
    error: Throwable,
    profile: PreparedTunnelProfile,
    now: Instant,
    knownSubscriptions: List<com.leviknet.vpn.core.network.SubscriptionSummary>? = null,
): Boolean = !isRelayAccessDenied(error) && canUseCachedProfileAfter(error) &&
    canReuseRelayCache(profile, knownSubscriptions, now)

internal fun canReuseRelayCache(
    profile: PreparedTunnelProfile,
    knownSubscriptions: List<com.leviknet.vpn.core.network.SubscriptionSummary>?,
    now: Instant,
): Boolean = relayEntitlementFailure(profile.subscriptionId, knownSubscriptions, now) == null &&
    hasUsableRelayCredential(profile, now)

internal fun isRelayAccessDenied(error: Throwable): Boolean = when (error) {
    is ApiException.Unauthorized -> true
    is ApiException.Rejected -> !error.retryable && error.status in setOf(401, 403, 404) &&
        error.code in RELAY_ACCESS_DENIAL_CODES
    else -> false
}

private val RELAY_ACCESS_DENIAL_CODES = setOf(
    "authentication_required", "session_expired", "account_not_found", "invalid_device_binding",
    "subscription_not_found", "subscription_expired", "subscription_inactive", "relay_not_available",
    "device_not_found", "relay_device_not_registered", "device_limit_reached", "hwid_limit_reached",
    "device_limit_exceeded", "traffic_limit_reached", "traffic_exhausted", "traffic_limit_exceeded",
)

internal fun withoutRelayServers(profile: PreparedTunnelProfile): PreparedTunnelProfile =
    profile.copy(
        relayCredentialExpiresAt = null,
        servers = profile.servers.filter { it.engine != TunnelEngineKind.LEVIK_RELAY },
    )

internal fun com.leviknet.vpn.core.network.SubscriptionSummary.isActiveAt(
    now: Instant,
): Boolean =
    status.equals("active", ignoreCase = true) &&
        expireAt?.let { value ->
            runCatching { Instant.parse(value).isAfter(now) }.getOrDefault(false)
        } != false

internal fun Iterable<com.leviknet.vpn.core.network.SubscriptionSummary>
    .containsActiveSubscription(
        subscriptionId: String,
        now: Instant,
    ): Boolean =
    any { subscription ->
        subscription.uuid == subscriptionId && subscription.isActiveAt(now)
    }

sealed interface SessionStatus {
    data object Loading : SessionStatus
    data object SignedOut : SessionStatus
    data object Authenticated : SessionStatus
}

sealed interface LoginPollResult {
    data class Pending(val pollIntervalSeconds: Int) : LoginPollResult
    data object Authenticated : LoginPollResult
    data object Expired : LoginPollResult
    data object Denied : LoginPollResult
    /** A wrong number or "this is not me" on the user's other device. */
    data object Declined : LoginPollResult
}
