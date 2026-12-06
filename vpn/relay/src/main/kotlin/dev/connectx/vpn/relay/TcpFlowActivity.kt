package dev.connectx.vpn.relay

internal enum class TcpFlowEnd { IDLE, WRITE_STALLED, IO_FAILURE }

/** Monotonic activity for both halves of a TCP connection. No addresses or payloads. */
internal class TcpFlowActivity(startedNanos: Long = System.nanoTime()) {
    private var lastProgress = startedNanos
    private val writes = arrayOfNulls<Long>(2)

    @Synchronized
    fun beginWrite(direction: Int, now: Long) {
        writes[direction] = now
        // A read showed activity, but a stalled write has its own deadline.
        progress(now)
    }

    @Synchronized
    fun progress(now: Long) {
        // A timestamp captured on another thread can arrive out of order.
        if (now - lastProgress > 0) lastProgress = now
    }

    @Synchronized
    fun endWrite(direction: Int) {
        writes[direction] = null
    }

    @Synchronized
    fun expired(now: Long, idleNanos: Long, writeNanos: Long): TcpFlowEnd? {
        if (writes.any { it != null && now - it >= writeNanos }) return TcpFlowEnd.WRITE_STALLED
        if (now - lastProgress >= idleNanos) return TcpFlowEnd.IDLE
        return null
    }
}
