package dev.connectx.vpn.service

/** Process-wide exclusive ownership; all changes run on the lifecycle executor. */
internal class SessionOwner<T : Any> {
    private var owner: T? = null
    private var quarantined = false

    fun acquire(candidate: T): Boolean {
        if (quarantined || (owner != null && owner !== candidate)) return false
        owner = candidate
        return true
    }

    fun owns(candidate: T): Boolean = owner === candidate

    fun release(candidate: T, failedCleanup: Boolean = false) {
        if (owner !== candidate) return
        if (failedCleanup) quarantined = true
        owner = null
    }
}
