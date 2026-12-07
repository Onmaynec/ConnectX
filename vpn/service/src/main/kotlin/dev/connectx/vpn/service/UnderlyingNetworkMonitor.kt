package dev.connectx.vpn.service

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo

/**
 * Monitor eligible non-VPN networks, their per-link default routes and the
 * observable app default. Android can hide the physical default behind a VPN;
 * we never interpret the VPN appearing as a physical handover.
 */
internal class UnderlyingNetworkMonitor(
    private val connectivity: ConnectivityManager,
    private val enqueue: (() -> Unit) -> Unit,
    private val onChange: () -> Unit,
) : AutoCloseable {
    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    private val baseline = snapshot()
    private val guard = NetworkTopologyGuard(baseline)
    private val routeGuard = NetworkRouteGuard(
        baseline.mapNotNull { network ->
            connectivity.getLinkProperties(network)?.let { network to fingerprint(it) }
        }.toMap(),
        connectivity.activeNetwork?.takeIf { it in baseline },
    )
    private var closed = false
    private var registered = false
    private var defaultRegistered = false
    private var invalidated = false

    private fun invalidate(changed: Boolean) {
        if (!closed && changed && !invalidated) {
            invalidated = true
            onChange()
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = enqueue {
            if (!closed) invalidate(guard.available(network))
        }

        override fun onLost(network: Network) = enqueue {
            if (!closed) invalidate(guard.lost(network))
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val route = fingerprint(properties)
            enqueue {
                if (!closed && network in baseline) {
                    invalidate(routeGuard.routeChanged(network, route))
                }
            }
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val eligible = isEligible(capabilities)
            enqueue {
                if (!closed && eligible && network in baseline) {
                    invalidate(routeGuard.defaultChanged(network))
                }
            }
        }
    }

    fun start() {
        check(!registered && !closed)
        connectivity.registerNetworkCallback(request, callback)
        registered = true
        connectivity.registerDefaultNetworkCallback(defaultCallback)
        defaultRegistered = true
        // Reconcile the registration race without invoking stop inline: the
        // current START command must finish its ownership/setup transaction.
        val current = snapshot()
        var changed = guard.reconcile(current)
        for (network in current.intersect(baseline)) {
            connectivity.getLinkProperties(network)?.let {
                if (routeGuard.routeChanged(network, fingerprint(it))) changed = true
            }
        }
        if (routeGuard.defaultChanged(connectivity.activeNetwork?.takeIf { it in baseline })) changed = true
        if (changed) enqueue { invalidate(true) }
    }

    override fun close() {
        if (closed) return
        closed = true
        // If either unregister fails, still attempt the other. The owner
        // quarantines cleanup failure; queued callbacks are already fenced.
        try {
            if (defaultRegistered) connectivity.unregisterNetworkCallback(defaultCallback)
        } finally {
            defaultRegistered = false
            if (registered) {
                try {
                    connectivity.unregisterNetworkCallback(callback)
                } finally {
                    registered = false
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshot(): Set<Network> = connectivity.allNetworks.filterTo(mutableSetOf()) { network ->
        connectivity.getNetworkCapabilities(network)?.let(::isEligible) == true
    }

    private fun isEligible(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)

    // RouteInfo has value equality. Only default routes/interface are compared:
    // DNS changes, local routes and ordering are not handovers. These values
    // stay in memory and never enter a log, broadcast or diagnostic export.
    private data class RouteFingerprint(val iface: String?, val defaults: Set<RouteInfo>)

    private fun fingerprint(properties: LinkProperties) = RouteFingerprint(
        properties.interfaceName,
        properties.routes.filter { it.isDefaultRoute }.toSet(),
    )
}
