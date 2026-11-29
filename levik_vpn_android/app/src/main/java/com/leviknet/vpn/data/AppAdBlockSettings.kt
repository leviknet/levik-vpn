package com.leviknet.vpn.data

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
enum class AppAdBlockMode { OFF, SELECTED, ALL_EXCEPT }

@Serializable
data class AppAdBlockSettings(
    val mode: AppAdBlockMode = AppAdBlockMode.OFF,
    val selectedPackages: Set<String> = emptySet(),
    val excludedPackages: Set<String> = emptySet(),
    val customDomains: Map<String, Set<String>> = emptyMap(),
) {
    val packages: Set<String>
        get() = if (mode == AppAdBlockMode.ALL_EXCEPT) excludedPackages else selectedPackages

    fun includes(packageName: String): Boolean = when (mode) {
        AppAdBlockMode.OFF -> false
        AppAdBlockMode.SELECTED -> packageName in packages
        AppAdBlockMode.ALL_EXCEPT -> packageName !in packages
    }

    internal fun withPackages(packages: Set<String>): AppAdBlockSettings =
        if (mode == AppAdBlockMode.ALL_EXCEPT) copy(excludedPackages = packages) else copy(selectedPackages = packages)

    internal fun sanitized(): AppAdBlockSettings = copy(
        selectedPackages = sanitizedPackages(selectedPackages),
        excludedPackages = sanitizedPackages(excludedPackages),
        customDomains = customDomains.asSequence()
            .filter { PACKAGE_NAME.matches(it.key) }.take(MAX_CUSTOM_APPS)
            .map { (name, domains) -> name to domains.mapNotNull(::adBlockDomain).take(MAX_CUSTOM_DOMAINS).toSet() }
            .filter { it.second.isNotEmpty() }.toMap(),
    )

    private fun sanitizedPackages(values: Set<String>): Set<String> =
        values.asSequence().filter(PACKAGE_NAME::matches).take(MAX_PACKAGES).toSet()

    internal companion object {
        const val MAX_PACKAGES = 512
        const val MAX_CUSTOM_APPS = 32
        const val MAX_CUSTOM_DOMAINS = 24
        val PACKAGE_NAME = Regex("^(?=.{3,200}$)[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}

private val DOMAIN_NAME = Regex("^(?=.{4,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$")

internal fun adBlockDomain(raw: String): String? = raw.trim().lowercase(Locale.ROOT).takeIf {
    DOMAIN_NAME.matches(it) && it.substringAfterLast('.').any { character -> character in 'a'..'z' } &&
        !it.endsWith(".localhost") && !it.endsWith(".local") && !it.endsWith(".arpa")
}
