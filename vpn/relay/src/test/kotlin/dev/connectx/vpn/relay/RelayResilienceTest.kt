package dev.connectx.vpn.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class RelayResilienceTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val credentials = Socks5Credentials("connectx", "transport-test")
    private fun server() = ServerSocket().apply { bind(InetSocketAddress(loopback, 0)) }
    private fun relay(idle: Long = 2_000, write: Long = 2_000, slots: Int = 2) =
        DirectTcpRelay(SocketProtector { true }, credentials, targetResolver = testLoopbackOnly, maxConcurrentConnections = slots,
            tcpIdleTimeoutMillis = idle, tcpWriteTimeoutMillis = write)
    private fun client(port: Int) = Socket(loopback, port).apply { soTimeout = 5_000 }

    private fun connect(port: Int, targetPort: Int): Socket {
        val socket = client(port)
        try {
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            output.write(byteArrayOf(5, 1, 2)); output.flush()
            assertArrayEquals(byteArrayOf(5, 2), ByteArray(2).also(input::readFully))
            val user = credentials.username.encodeToByteArray()
            val pass = credentials.password.encodeToByteArray()
            output.writeByte(1); output.writeByte(user.size); output.write(user)
            output.writeByte(pass.size); output.write(pass); output.flush()
            assertArrayEquals(byteArrayOf(1, 0), ByteArray(2).also(input::readFully))
            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1,
                (targetPort ushr 8).toByte(), targetPort.toByte()))
            output.flush()
            val reply = ByteArray(10).also(input::readFully)
            assertEquals(0, reply[1].toInt())
            return socket
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Condition not reached", condition())
    }

    @Test
    fun idleConnectionClosesAndReleasesSlotForNewConnection() {
        server().use { target ->
            val accepted = CountDownLatch(1)
            val peer = thread(isDaemon = true) {
                target.accept().use { socket ->
                    accepted.countDown()
                    socket.getInputStream().read()
                }
                target.accept().use { socket ->
                    val byte = socket.getInputStream().read()
                    socket.getOutputStream().write(byte)
                }
            }
            relay(idle = 350, slots = 1).use { relay ->
                val port = relay.start()
                connect(port, target.localPort).use { socket ->
                    assertTrue(accepted.await(3, TimeUnit.SECONDS))
                    assertEquals(-1, socket.getInputStream().read())
                }
                await { relay.stats().tcpIdleTimeouts == 1L && relay.stats().activeConnections == 0L }
                connect(port, target.localPort).use { socket ->
                    socket.getOutputStream().write(42)
                    assertEquals(42, socket.getInputStream().read())
                }
                peer.join(2_000)
                assertFalse(peer.isAlive)
                await { relay.stats().activeConnections == 0L }
            }
        }
    }

    @Test
    fun oneWayTrafficAndHalfCloseAreNotTreatedAsFailure() {
        server().use { target ->
            val peer = thread(isDaemon = true) {
                target.accept().use { socket ->
                    assertEquals(-1, socket.getInputStream().read())
                    repeat(10) { i ->
                        socket.getOutputStream().write(i)
                        socket.getOutputStream().flush()
                        Thread.sleep(100)
                    }
                }
            }
            relay(idle = 500).use { relay ->
                connect(relay.start(), target.localPort).use { socket ->
                    socket.shutdownOutput()
                    repeat(10) { i -> assertEquals(i, socket.getInputStream().read()) }
                    assertEquals(-1, socket.getInputStream().read())
                }
                peer.join(2_000)
                await { relay.stats().activeConnections == 0L }
                assertEquals(0L, relay.stats().tcpIdleTimeouts)
            }
        }
    }

    @Test
    fun saturatedConnectionsAreRejectedAndRelayRestartsWithoutWorkers() {
        relay(slots = 2).use { relay ->
            val port = relay.start()
            client(port).use {
                client(port).use {
                    await { relay.stats().activeConnections == 2L }
                    repeat(20) {
                        client(port).use { rejected ->
                            try {
                                assertEquals(-1, rejected.getInputStream().read())
                            } catch (_: java.net.SocketException) {
                                // A reset is also a bounded admission rejection.
                            }
                        }
                    }
                    assertEquals(20L, relay.stats().rejectedConnections)
                    assertEquals(2L, relay.stats().activeConnections)
                }
            }
            await { relay.stats().activeConnections == 0L }
            relay.stop()
            assertEquals(0, relay.activeWorkerCountForTest())
            server().use { target ->
                val peer = thread(isDaemon = true) {
                    target.accept().use { socket ->
                        val byte = socket.getInputStream().read()
                        socket.getOutputStream().write(byte)
                    }
                }
                connect(relay.start(), target.localPort).use { socket ->
                    socket.getOutputStream().write(65)
                    assertEquals(65, socket.getInputStream().read())
                }
                peer.join(2_000)
                assertFalse(peer.isAlive)
            }
        }
    }

    @Test
    fun slowHandshakeCannotRenewTheAdmissionSlot() {
        DirectTcpRelay(SocketProtector { true }, credentials, targetResolver = testLoopbackOnly, maxConcurrentConnections = 1,
            handshakeTimeoutMillis = 450).use { relay ->
            client(relay.start()).use { socket ->
                val sender = thread(isDaemon = true) {
                    try {
                        // Declares 255 methods but drips bytes slower than a
                        // complete negotiation can finish.
                        socket.getOutputStream().write(byteArrayOf(5, 255.toByte()))
                        repeat(12) {
                            Thread.sleep(90)
                            socket.getOutputStream().write(2)
                        }
                    } catch (_: IOException) {
                        // Deadline closed the connection.
                    }
                }
                await { relay.stats().failedConnections == 1L && relay.stats().activeConnections == 0L }
                sender.join(2_000)
                assertFalse(sender.isAlive)
            }
        }
    }

    @Test
    fun stalledConsumerCannotHoldConnectionIndefinitely() {
        // Small receive window and an intentionally never-reading loopback peer.
        ServerSocket().use { target ->
            target.receiveBufferSize = 1024
            target.bind(InetSocketAddress(loopback, 0))
            val releasePeer = CountDownLatch(1)
            val peer = thread(isDaemon = true) {
                target.accept().use { socket ->
                    socket.receiveBufferSize = 1024
                    releasePeer.await(10, TimeUnit.SECONDS)
                }
            }
            try {
                relay(idle = 8_000, write = 400, slots = 1).use { relay ->
                    connect(relay.start(), target.localPort).use { socket ->
                        val sender = thread(isDaemon = true) {
                            try {
                                val buffer = ByteArray(32 * 1024)
                                repeat(4096) { socket.getOutputStream().write(buffer) }
                            } catch (_: IOException) {
                                // The write-stall watchdog closes both sockets.
                            }
                        }
                        await { relay.stats().tcpWriteTimeouts == 1L && relay.stats().activeConnections == 0L }
                        sender.join(3_000)
                        assertFalse(sender.isAlive)
                        assertEquals(0L, relay.stats().tcpIdleTimeouts)
                    }
                }
            } finally {
                releasePeer.countDown()
                peer.join(2_000)
            }
        }
    }
}
