package dev.connectx.vpn.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * Uses a passive non-VPN INTERNET callback rather than a default-network
 * callback, which could mistake our own TUN for a physical handover. This is
 * intentionally conservative: changes to eligible network membership stop
 * the lab session; no hidden reconnection or network binding is attempted.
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

    private val guard = NetworkTopologyGuard(snapshot())
    // All guard/closed access after construction is on the lifecycle worker.
    private var closed = false
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = enqueue {
            if (!closed && guard.available(network)) onChange()
        }

        override fun onLost(network: Network) = enqueue {
            if (!closed && guard.lost(network)) onChange()
        }
    }

    fun start() {
        check(!registered && !closed)
        connectivity.registerNetworkCallback(request, callback)
        registered = true
        // Close the registration/snapshot race even if a baseline network
        // disappeared before Android could replay its initial callback.
        if (guard.reconcile(snapshot())) {
            enqueue { if (!closed) onChange() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (registered) {
            connectivity.unregisterNetworkCallback(callback)
            registered = false
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshot(): Set<Network> = connectivity.allNetworks.filterTo(mutableSetOf()) { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@filterTo false
        // Match NetworkRequest.Builder's default capabilities as well as our
        // explicit INTERNET / NOT_VPN selection; no SSID or IP collection.
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }
}
