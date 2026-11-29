package com.leviknet.vpn.core.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.edit

internal class DirectUpdatePreferences(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("levik_direct_update_choices", Context.MODE_PRIVATE)

    var predownload: Boolean
        get() = preferences.getBoolean("predownload_unmetered", false)
        set(value) = preferences.edit { putBoolean("predownload_unmetered", value) }

    fun allowPredownload(): Boolean {
        if (!predownload) return false
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = connectivity.activeNetwork ?: return false
        val active = connectivity.getNetworkCapabilities(network) ?: return false
        val physical = if (active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            // Our VPN interface can be marked unmetered while it runs over cellular.
            // With no single trusted underlay, require every usable physical path to be unmetered.
            connectivity.allNetworks.mapNotNull(connectivity::getNetworkCapabilities)
                .filter {
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }.map { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
        } else null
        return canPredownloadOnNetwork(active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED), physical)
    }
}

internal fun canPredownloadOnNetwork(activeUnmetered: Boolean, physicalUnmetered: List<Boolean>?): Boolean =
    activeUnmetered && (physicalUnmetered == null || physicalUnmetered.isNotEmpty() && physicalUnmetered.all { it })
