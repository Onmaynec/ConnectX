package dev.connectx.vpn.service

/** Observations are session-local; VPN/default-unknown events must not imply a handover. */
internal class NetworkRouteGuard<N, R>(
    initialRoutes: Map<N, R>,
    initialDefault: N?,
) {
    private val routes = initialRoutes.toMutableMap()
    private var observedDefault = initialDefault
    private var invalidated = false

    /** First route snapshot for a network without link properties is a baseline. */
    fun routeChanged(network: N, route: R): Boolean {
        if (invalidated) return false
        val previous = routes.put(network, route)
        return invalidateIf(previous != null && previous != route)
    }

    /** Null represents VPN or an unavailable/hidden app default, not a physical switch. */
    fun defaultChanged(network: N?): Boolean {
        if (network == null || invalidated) return false
        val previous = observedDefault
        observedDefault = network
        return invalidateIf(previous != null && previous != network)
    }

    private fun invalidateIf(changed: Boolean): Boolean {
        if (!changed || invalidated) return false
        invalidated = true
        return true
    }
}
