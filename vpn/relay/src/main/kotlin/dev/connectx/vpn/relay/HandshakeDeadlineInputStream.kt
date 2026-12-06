package dev.connectx.vpn.relay

import java.io.FilterInputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** An absolute negotiation deadline: receiving a byte cannot renew the slot forever. */
internal class HandshakeDeadlineInputStream(
    private val socket: Socket,
    timeoutMillis: Int,
) : FilterInputStream(socket.getInputStream()) {
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
    private var negotiating = true

    private fun setRemainingTimeout() {
        if (!negotiating) return
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) throw SocketTimeoutException("SOCKS negotiation deadline exceeded")
        socket.soTimeout = (TimeUnit.NANOSECONDS.toMillis(remaining) + 1).toInt()
    }

    override fun read(): Int {
        setRemainingTimeout()
        return super.read()
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        setRemainingTimeout()
        return super.read(bytes, offset, length)
    }

    fun finish() {
        if (deadline - System.nanoTime() <= 0L) {
            throw SocketTimeoutException("SOCKS negotiation deadline exceeded")
        }
        negotiating = false
    }
}
