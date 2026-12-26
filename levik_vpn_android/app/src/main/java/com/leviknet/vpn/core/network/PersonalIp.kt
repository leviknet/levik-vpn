package com.leviknet.vpn.core.network

import kotlinx.serialization.Serializable

@Serializable
data class PersonalUsage(
    val usedBytes: Long,
    val limitBytes: Long,
    val connections: Int,
    val connectionLimit: Int,
    val resetAt: Long,
    val sampled: Long,
)

@Serializable
data class PersonalIp(
    val state: String,
    val priceRub: Int,
    val countries: List<String>,
    val country: String? = null,
    val address: String? = null,
    val until: String? = null,
    val refundPending: Boolean = false,
    val usage: PersonalUsage? = null,
) {
    val regions get() = countries.distinct().filter { it in supported }
    val canBuy get() = state == "available" && regions.isNotEmpty() && !refundPending && priceRub > 0
    val canRenew get() = state == "active" && !address.isNullOrBlank() && country in supported && !refundPending && priceRub > 0

    fun order(subscriptionId: String, region: String, method: String): CreateOrderRequest? {
        if (subscriptionId.isBlank() || method !in CatalogPaymentMethod.supportedIds) return null
        val kind = when {
            canBuy && region in regions -> "personal_ip"
            canRenew && region == country -> "personal_renew"
            else -> return null
        }
        return CreateOrderRequest(kind = kind, subscriptionId = subscriptionId, paymentMethodId = method, country = region)
    }

    companion object {
        private val supported = "US GB DE NL FR CA CZ JP HK SG KR IT ES PL IL TW IN BR TH TR RO LV AT".split(" ").toSet()
    }
}
