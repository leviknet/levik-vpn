package com.leviknet.vpn.core.telemetry

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val BUILD = Regex("[A-Za-z0-9._+-]{1,64}")
private val SENSITIVE_BUILD = Regex(
    """(?:[0-9]{1,3}\.){3}[0-9]{1,3}|[0-9A-Fa-f]{32,}|[A-Za-z0-9_-]{43,}|[0-9A-Fa-f]{8}-(?:[0-9A-Fa-f]{4}-){3}[0-9A-Fa-f]{12}""",
)
private val APP_VERSION = Regex("""\d{1,4}\.\d{1,4}\.\d{1,4}(?:[-+][0-9A-Za-z._-]{1,16})?""")
private val UPDATE_STATUSES = setOf(
    "disabled", "queued", "checking", "deferred", "current", "downloaded",
    "probed", "trial", "activated", "fallback", "failed",
)
private val UPDATE_REASONS = setOf(
    "network_policy", "user_disabled", "remote_disabled", "missing_keys", "pending_check", "hint", "periodic",
    "outside_rollout", "probe_deferred", "candidate_quarantined", "binary_store_failed", "pointer_fetch_failed",
    "pointer_sig_fetch_failed", "pointer_sig_malformed", "manifest_fetch_failed", "manifest_sig_fetch_failed",
    "manifest_sig_malformed", "verification_failed", "probe_failed", "worker_failed", "load_failed",
    "self_test_failed", "crashed", "denied_by_policy", "incompatible_with_apk", "unsupported_abi",
    "awaiting_connection", "awaiting_verification", "binary_fetch_failed",
)
private val TURBO_STATES = setOf("inactive", "waiting", "requesting", "connecting", "probing", "active", "cooldown")
private val TURBO_REASONS = setOf(
    "no_route", "low_demand", "demand", "offer_denied", "invalid_offer", "offer_error", "starting",
    "bind_failed", "transit_failed", "path_failed", "measuring", "contributing", "no_gain", "idle",
    "expired", "network_changed", "stopped",
)

data class TsubasaModule(
    val build: String,
    val source: String,
    val revision: Long,
    val candidateTrial: Boolean,
) {
    internal fun writeTo(json: JsonObjectBuilder) {
        if (!BUILD.matches(build) || SENSITIVE_BUILD.matches(build)) return
        if (source == "builtin" && revision == 0L && !candidateTrial || source == "downloaded" && revision > 0) {
            json.put("levikBuild", build)
            json.put("moduleSource", source)
            json.put("moduleRevision", revision)
            json.put("candidateTrial", candidateTrial)
        }
    }
}

data class CoreUpdateObservation(val status: String, val reason: String?, val catalogRevision: Long?) {
    internal fun writeTo(json: JsonObjectBuilder) {
        if (status !in UPDATE_STATUSES) return
        json.put("updateStatus", status)
        reason?.takeIf { it in UPDATE_REASONS }?.let { json.put("updateReason", it) }
        catalogRevision?.takeIf { it >= 0 }?.let { json.put("catalogRevision", it) }
    }

    internal fun anonymousBody(app: String, abi: String): String? {
        if (status !in UPDATE_STATUSES || app.length !in 1..32 || !APP_VERSION.matches(app) || abi !in TSUBASA_ABIS) return null
        return buildJsonObject {
            put("v", 1)
            put("app", app)
            put("abi", abi)
            writeTo(this)
        }.toString()
    }
}

data class TurboDiagnostics(
    val state: String,
    val reason: String?,
    val bytesUp: Long,
    val bytesDown: Long,
    val attempts: Long,
    val secondaryInterface: Boolean = false,
) {
    internal fun writeTo(json: JsonObjectBuilder) {
        if (state !in TURBO_STATES || bytesUp < 0 || bytesDown < 0 || attempts < 0) return
        val contributing = state == "active" && (bytesUp > 0 || bytesDown > 0)
        if (state == "active" && !contributing) return
        json.put("turboState", state)
        reason?.takeIf { it in TURBO_REASONS }?.let { json.put("turboReason", it) }
        json.put("turboBytesUp", bytesUp)
        json.put("turboBytesDown", bytesDown)
        json.put("turboAttempts", attempts)
        if (contributing) {
            json.put("turboContributed", true)
            if (secondaryInterface) json.put("secondaryInterface", true)
        }
    }
}
