package dev.connectx.vpn.service

/**
 * Session-local snapshot of eligible underlying networks. Initial callback
 * replay is harmless. Any membership change invalidates this generation once.
 * Network identifiers are never logged or exported.
 */
internal class NetworkTopologyGuard<T>(initial: Set<T>) {
    private val baseline = initial.toSet()
    private var invalidated = false

    fun available(network: T): Boolean = invalidateIf(network !in baseline)
    fun lost(network: T): Boolean = invalidateIf(network in baseline)
    fun reconcile(current: Set<T>): Boolean = invalidateIf(current != baseline)

    private fun invalidateIf(changed: Boolean): Boolean {
        if (!changed || invalidated) return false
        invalidated = true
        return true
    }
}
