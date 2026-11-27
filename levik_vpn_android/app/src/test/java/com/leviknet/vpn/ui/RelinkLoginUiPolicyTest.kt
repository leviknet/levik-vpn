package com.leviknet.vpn.ui

import com.leviknet.vpn.core.auth.ChallengeAuthorization
import com.leviknet.vpn.core.network.AuthChallengeResponse
import com.leviknet.vpn.data.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelinkLoginUiPolicyTest {
    private val sampleWaiting = LoginUiState.Waiting(
        challenge = AuthChallengeResponse(
            ok = true,
            loginToken = "token",
            pollIntervalSeconds = 2,
            expiresAt = "2026-12-01T00:00:00Z",
        ),
        authorization = ChallengeAuthorization.AccountActivation(
            code = "ABCD-EFGH-JKLM-NPQR",
            uri = "https://leviknet.org/activate?code=ABCD-EFGH-JKLM-NPQR",
        ),
        showQr = false,
        matchNumber = 42,
        approvalRequested = true,
    )

    @Test
    fun `signed out without cached profile always shows login screen`() {
        assertTrue(
            shouldShowLoginScreen(
                session = SessionStatus.SignedOut,
                hasCachedProfile = false,
                login = LoginUiState.Idle,
                relinkRequested = false,
            ),
        )
    }

    @Test
    fun `signed out with cached offline profile stays on main screen while idle`() {
        assertFalse(
            shouldShowLoginScreen(
                session = SessionStatus.SignedOut,
                hasCachedProfile = true,
                login = LoginUiState.Idle,
                relinkRequested = false,
            ),
        )
    }

    @Test
    fun `signed out with cached offline profile switches to login screen when login starts or relink is requested`() {
        assertTrue(
            shouldShowLoginScreen(
                session = SessionStatus.SignedOut,
                hasCachedProfile = true,
                login = sampleWaiting,
                relinkRequested = false,
            ),
        )
        assertTrue(
            shouldShowLoginScreen(
                session = SessionStatus.SignedOut,
                hasCachedProfile = true,
                login = LoginUiState.Idle,
                relinkRequested = true,
            ),
        )
    }

    @Test
    fun `authenticated session never shows login screen even if relink flag is stale`() {
        assertFalse(
            shouldShowLoginScreen(
                session = SessionStatus.Authenticated,
                hasCachedProfile = true,
                login = sampleWaiting,
                relinkRequested = true,
            ),
        )
    }

    @Test
    fun `camera-less devices always render activation QR on website activation screen`() {
        assertTrue(
            shouldShowActivationQr(
                waitingForQr = false,
                hasCamera = false,
                waitingForWebsite = true,
            ),
        )
        assertFalse(
            shouldShowActivationQr(
                waitingForQr = false,
                hasCamera = true,
                waitingForWebsite = true,
            ),
        )
        assertTrue(
            shouldShowActivationQr(
                waitingForQr = true,
                hasCamera = true,
                waitingForWebsite = false,
            ),
        )
    }

    @Test
    fun `camera-less devices prefer QR flow over external browser for website login`() {
        assertTrue(shouldUseQrForWebsiteLogin(hasCamera = false))
        assertFalse(shouldUseQrForWebsiteLogin(hasCamera = true))
    }

    @Test
    fun `relink back action ignores loading state and cancels waiting or expired states`() {
        assertEquals(RelinkBackAction.IGNORE, resolveRelinkBackAction(LoginUiState.Loading))
        assertEquals(RelinkBackAction.CANCEL_LOGIN, resolveRelinkBackAction(sampleWaiting))
        assertEquals(RelinkBackAction.CANCEL_LOGIN, resolveRelinkBackAction(LoginUiState.Expired))
        assertEquals(RelinkBackAction.EXIT_TO_OFFLINE, resolveRelinkBackAction(LoginUiState.Idle))
    }
}
