package com.leviknet.vpn.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileApiFailurePolicyTest {
    @Test
    fun `clears authentication only for terminal session failures`() {
        assertTrue(
            mobileApiExceptionForHttpFailure(
                401,
                ApiFailure("authentication_required", false),
            ) is ApiException.Unauthorized,
        )
        assertTrue(
            mobileApiExceptionForHttpFailure(
                401,
                ApiFailure("session_expired", false),
            ) is ApiException.Unauthorized,
        )
    }

    @Test
    fun `preserves authentication for nonterminal request failures`() {
        val exception = mobileApiExceptionForHttpFailure(
            401,
            ApiFailure("stale_request", false),
        )

        assertTrue(exception is ApiException.Rejected)
        exception as ApiException.Rejected
        assertEquals("stale_request", exception.code)
        assertEquals(401, exception.status)
        assertFalse(exception.retryable)
    }

    @Test
    fun `does not discard a session for an unstructured unauthorized response`() {
        val exception = mobileApiExceptionForHttpFailure(401, null)

        assertTrue(exception is ApiException.Rejected)
        exception as ApiException.Rejected
        assertEquals("http_401", exception.code)
        assertFalse(exception.retryable)
    }

    @Test
    fun `unstructured blocking responses invalidate origins without masquerading as account errors`() {
        assertTrue(mobileApiExceptionForHttpFailure(403, null) is ApiException.InvalidResponse)
        assertTrue(mobileApiExceptionForHttpFailure(451, null) is ApiException.InvalidResponse)
        val revoked = mobileApiExceptionForHttpFailure(403, ApiFailure("device_revoked", false))
        assertTrue(revoked is ApiException.Rejected)
        assertEquals("device_revoked", (revoked as ApiException.Rejected).code)
    }
}
