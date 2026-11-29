package com.leviknet.vpn.vpn

import android.content.pm.PackageManager
import android.os.Process
import com.leviknet.vpn.core.platform.AppCatalogPolicy
import com.leviknet.vpn.data.AppAdBlockMode
import com.leviknet.vpn.data.AppAdBlockSettings
import com.leviknet.vpn.data.SplitTunnelMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AppAdBlockRouting private constructor(private val rules: List<JsonObject>) {
    val enabled: Boolean get() = rules.isNotEmpty()

    fun apply(config: JsonObject): JsonObject {
        if (!enabled) return config
        val routing = config["routing"] as? JsonObject ?: return config
        val existing = routing["rules"] as? JsonArray ?: return config
        return JsonObject(config + ("routing" to JsonObject(routing + ("rules" to JsonArray(rules + existing)))))
    }

    companion object {
        val OFF = AppAdBlockRouting(emptyList())

        fun install(
            packageManager: PackageManager,
            settings: AppAdBlockSettings,
            domains: Set<String>,
            splitMode: SplitTunnelMode,
            splitPackages: Set<String>,
            vpnPackage: String,
        ): AppAdBlockRouting {
            if (settings.mode == AppAdBlockMode.OFF || domains.isEmpty() && settings.customDomains.isEmpty()) return OFF
            val owners = try {
                val uids = packageManager.getInstalledApplications(0).asSequence()
                    .filter { it.enabled && Process.isApplicationUid(it.uid) &&
                        (settings.includes(it.packageName) || settings.customDomains.containsKey(it.packageName)) }
                    .map { it.uid }.toSet()
                uids.associateWith { uid -> packageManager.getPackagesForUid(uid)?.toSet().orEmpty() }
            } catch (_: RuntimeException) {
                return OFF
            }
            return forOwners(settings, domains, owners, splitMode, splitPackages, vpnPackage)
        }

        fun forOwners(
            settings: AppAdBlockSettings,
            domains: Set<String>,
            owners: Map<Int, Set<String>>,
            splitMode: SplitTunnelMode,
            splitPackages: Set<String>,
            vpnPackage: String,
        ): AppAdBlockRouting {
            val eligible = owners.filter { (uid, packages) ->
                uid > 0 && packages.isNotEmpty() && packages.all {
                    it != vpnPackage && settings.includes(it) && AppCatalogPolicy.goesThroughVpn(splitMode, splitPackages, it)
                }
            }
            val rules = buildList {
                if (eligible.isNotEmpty() && domains.isNotEmpty()) add(block(eligible.keys, domains))
                eligible.forEach { (uid, packages) ->
                    // A UID may be shared; a custom domain must be selected for every package with that UID.
                    val common = packages.map { settings.customDomains[it].orEmpty() }.reduce(Set<String>::intersect)
                    if (common.isNotEmpty()) add(block(setOf(uid), common))
                }
            }
            return AppAdBlockRouting(rules)
        }

        private fun block(uids: Set<Int>, domains: Set<String>): JsonObject = buildJsonObject {
            put("type", "field")
            put("inboundTag", JsonArray(listOf(JsonPrimitive("levik-tun-in"))))
            put("process", JsonArray(uids.sorted().map { JsonPrimitive(it.toString()) }))
            put("domain", JsonArray(domains.sorted().map { JsonPrimitive("domain:$it") }))
            put("outboundTag", "levik-block")
        }
    }
}
