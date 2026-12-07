package dev.connectx.app.connectivity

import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** OS-provided state, not an active network check. No identifiers or addresses. */
internal data class NetworkSnapshot(
    val transport: String,
    val internet: String,
    val validated: String,
    val metered: String,
    val defaultRoute: String,
) {
    companion object {
        fun read(manager: ConnectivityManager): NetworkSnapshot = runCatching {
            val network = manager.activeNetwork
            val caps = network?.let(manager::getNetworkCapabilities)
            val properties = network?.let(manager::getLinkProperties)
            if (caps == null) {
                return NetworkSnapshot("Нет доступной сети", "Неизвестно", "Неизвестно", "Неизвестно", "Неизвестно")
            }
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN (физическая сеть скрыта)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Другая сеть"
            }
            val routes = properties?.routes?.filter { it.isDefaultRoute }
            val defaultRoute = if (routes == null) "Неизвестно" else {
                val families = buildList {
                    if (routes.any { it.destination.address is java.net.Inet4Address }) add("IPv4")
                    if (routes.any { it.destination.address is java.net.Inet6Address }) add("IPv6")
                }
                families.joinToString(" / ").ifEmpty { "Нет" }
            }
            NetworkSnapshot(
                transport,
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) "Заявлен ОС" else "Нет",
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "Подтверждён ОС" else "Не подтверждён",
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "Нет" else "Да",
                defaultRoute,
            )
        }.getOrElse { NetworkSnapshot("Неизвестно", "Неизвестно", "Неизвестно", "Неизвестно", "Неизвестно") }
    }
}
