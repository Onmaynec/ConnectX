package dev.connectx.app

/** Monotonic, process-local identity; used exclusively from the main/UI thread. */
internal class SessionIdentity {
    private var sequence = 0L
    var current: Long = 0L
        private set

    fun begin(): Long {
        current = ++sequence
        return current
    }

    fun accepts(id: Long): Boolean = id != 0L && id == current

    fun finish(id: Long) {
        if (accepts(id)) current = 0L
    }
}
