package com.leviknet.vpn.data

import com.leviknet.vpn.core.network.ApiException
import java.io.IOException

internal fun canUseCachedProfileAfter(error: Throwable): Boolean = when (error) {
    is ApiException.Network, is ApiException.InvalidResponse, is IOException -> true
    is ApiException.Rejected -> !isCachedProfileAccessDenied(error) &&
        (error.status in setOf(403, 408, 425, 451) ||
            error.retryable && (error.status >= 500 || error.status == 429))
    else -> false
}

internal fun isCachedProfileAccessDenied(error: Throwable): Boolean = when (error) {
    is ApiException.Unauthorized -> true
    is ApiException.Rejected -> error.code in setOf("subscription_expired", "subscription_inactive", "subscription_not_found", "device_revoked")
    else -> false
}
