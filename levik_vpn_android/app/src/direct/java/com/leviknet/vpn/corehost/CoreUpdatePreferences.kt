package com.leviknet.vpn.corehost

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import java.security.SecureRandom

interface CoreUpdatePreferenceStore {
    var backgroundDownloadsEnabled: Boolean
    var unmeteredOnly: Boolean
    val rolloutBucket: Int
    var lastHintTriggerEpochMs: Long
    var lastReportedCurrentRevision: Long
        get() = -1L
        set(_) = Unit
    fun allowBackgroundDownloadOnCurrentNetwork(): Boolean
}

/**
 * Persisted user preferences and physical-network metered check for Direct core-module updates
 * (Plan Section 4.2). Checks physical non-VPN networks whenever an active VPN tunnel is up so
 * a VPN interface cannot disguise metered cellular data as unmetered.
 */
internal class AndroidCoreUpdatePreferences(context: Context) : CoreUpdatePreferenceStore {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var backgroundDownloadsEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_DOWNLOADS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BACKGROUND_DOWNLOADS, value).apply()
        }

    override var unmeteredOnly: Boolean
        get() = prefs.getBoolean(KEY_UNMETERED_ONLY, true)
        set(value) {
            prefs.edit().putBoolean(KEY_UNMETERED_ONLY, value).apply()
        }

    override val rolloutBucket: Int
        get() {
            val existing = prefs.getInt(KEY_ROLLOUT_BUCKET, -1)
            if (existing in 0..99) return existing
            val generated = SecureRandom().nextInt(100)
            prefs.edit().putInt(KEY_ROLLOUT_BUCKET, generated).apply()
            return generated
        }

    override var lastHintTriggerEpochMs: Long
        get() = prefs.getLong(KEY_LAST_HINT_TRIGGER_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_HINT_TRIGGER_MS, value).apply()
        }

    override var lastReportedCurrentRevision: Long
        get() = prefs.getLong(KEY_LAST_REPORTED_CURRENT_REVISION, -1L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_REPORTED_CURRENT_REVISION, value).apply()
        }

    override fun allowBackgroundDownloadOnCurrentNetwork(): Boolean {
        if (!backgroundDownloadsEnabled) return false
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val activeNetwork = connectivity.activeNetwork ?: return false
        val activeCaps = connectivity.getNetworkCapabilities(activeNetwork) ?: return false
        if (!activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (!unmeteredOnly) return true

        val physicalUnmetered = if (activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            // Android can propagate the physical transports of a VPN onto its capabilities.
            // A Wi-Fi-only VPN should not be blocked by an idle cellular radio. If the
            // underlay is unknown or mixed, keep the conservative all-networks check.
            val wifiOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && activeCaps.ownerUid == Process.myUid() &&
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            connectivity.allNetworks
                .mapNotNull(connectivity::getNetworkCapabilities)
                .filter { caps ->
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        (!wifiOnly || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                }
                .map { caps -> caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
        } else {
            null
        }
        return canDownloadCoreOnNetwork(
            activeUnmetered = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            physicalUnmetered = physicalUnmetered,
            requireUnmetered = true,
        )
    }

    companion object {
        private const val PREFS_NAME = "levik_direct_core_module_prefs"
        private const val KEY_BACKGROUND_DOWNLOADS = "background_downloads_enabled"
        private const val KEY_UNMETERED_ONLY = "unmetered_only"
        private const val KEY_ROLLOUT_BUCKET = "rollout_bucket"
        private const val KEY_LAST_HINT_TRIGGER_MS = "last_hint_trigger_ms"
        private const val KEY_LAST_REPORTED_CURRENT_REVISION = "last_reported_current_revision"
    }
}

internal fun canDownloadCoreOnNetwork(
    activeUnmetered: Boolean,
    physicalUnmetered: List<Boolean>?,
    requireUnmetered: Boolean,
): Boolean {
    if (!requireUnmetered) return true
    return activeUnmetered &&
        (physicalUnmetered == null || (physicalUnmetered.isNotEmpty() && physicalUnmetered.all { it }))
}
