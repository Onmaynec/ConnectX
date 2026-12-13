package dev.connectx.vpn.service

/**
 * Binder may revoke consent while the lifecycle worker holds the service monitor.
 * Only ticket bookkeeping takes this lock. No I/O, resource locks or callbacks.
 */
internal class RevocationGuard {
    class Ticket internal constructor()
    private var active: Ticket? = null
    private var revoked = false

    @Synchronized fun begin() {
        // A duplicate START on the same live service cannot undo a revocation.
        if (active == null) active = Ticket()
    }

    @Synchronized fun revoke(): Ticket? {
        val ticket = active ?: return null
        if (revoked) return null
        revoked = true
        return ticket
    }

    @Synchronized fun pending(ticket: Ticket): Boolean = revoked && active === ticket

    @Synchronized fun isRevoked(): Boolean = revoked

    /** Reserve a delayed success only if cancellation has not won. */
    @Synchronized fun reserveCompletion(): Boolean {
        if (active == null || revoked) return false
        active = null
        return true
    }

    /** Linearization point shared by stop, failed startup and normal completion. */
    @Synchronized fun finish(): Boolean {
        val result = revoked
        active = null
        revoked = false
        return result
    }
}
