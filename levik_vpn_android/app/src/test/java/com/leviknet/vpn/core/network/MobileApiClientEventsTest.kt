package com.leviknet.vpn.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileApiClientEventsTest {
    @Test
    fun `invalidates origin only on redirects, blocked statuses, or non-sse 200 responses`() {
        assertTrue(shouldInvalidateEventsOrigin(status = 302, isEventStream = false))
        assertTrue(shouldInvalidateEventsOrigin(status = 307, isEventStream = false))
        assertTrue(shouldInvalidateEventsOrigin(status = 403, isEventStream = false))
        assertTrue(shouldInvalidateEventsOrigin(status = 451, isEventStream = false))
        assertTrue(shouldInvalidateEventsOrigin(status = 200, isEventStream = false))

        assertFalse(shouldInvalidateEventsOrigin(status = 200, isEventStream = true))
        assertFalse(shouldInvalidateEventsOrigin(status = 401, isEventStream = false))
        assertFalse(shouldInvalidateEventsOrigin(status = 429, isEventStream = false))
        assertFalse(shouldInvalidateEventsOrigin(status = 500, isEventStream = false))
        assertFalse(shouldInvalidateEventsOrigin(status = 503, isEventStream = false))
    }
}
