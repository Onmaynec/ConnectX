package dev.connectx.vpn.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertThrows
import org.junit.Test

class ProbeRelayPrimitivesTest {
    private val ipv4Loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun `exact override rewrites only reserved probe endpoint`() {
        val resolver = ExactRelayTargetOverride(
            source = RelayTarget("192.0.2.1", 18_080),
            destination = RelayTarget("127.0.0.1", 32_001),
        )

        assertEquals(
            RelayTarget("127.0.0.1", 32_001),
            resolver.resolve("192.0.2.1", 18_080),
        )
        assertThrows(IllegalArgumentException::class.java) { resolver.resolve("192.0.2.1", 443) }
        assertThrows(IllegalArgumentException::class.java) { resolver.resolve("198.51.100.1", 18_080) }
        assertThrows(IllegalArgumentException::class.java) { resolver.resolve("localhost", 18_080) }
    }

    @Test
    fun `authenticated requests outside policy never reach outbound socket protection`() {
        val calls = AtomicInteger()
        val credentials = Socks5Credentials("cx", "deny-test")
        val protector = SocketProtector { calls.incrementAndGet(); false }
        val allowed = ExactRelayTargetOverride(RelayTarget("192.0.2.1", 443), RelayTarget("127.0.0.1", 32001))
        fun rejected(relay: DirectTcpRelay, lastOctet: Byte, port: Int) {
            Socket(ipv4Loopback, relay.start()).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = DataOutputStream(client.getOutputStream())
                authenticate(input, output, credentials)
                output.write(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, lastOctet))
                output.writeShort(port)
                output.flush()
                val reply = ByteArray(10)
                input.readFully(reply)
                assertEquals(Socks5Protocol.REPLY_GENERAL_FAILURE, reply[1].toInt())
                assertEquals(0, calls.get())
            }
        }
        DirectTcpRelay(protector, credentials).use { rejected(it, 1, 443) }
        DirectTcpRelay(protector, credentials, allowed).use {
            rejected(it, 2, 443)
            rejected(it, 1, 80)
        }
    }

    @Test
    fun `loopback echo server returns bounded payload`() {
        val echoServer = LoopbackTcpEchoServer(maxPayloadBytes = 256)
        try {
            val port = echoServer.start()
            val payload = "connectx-alpha4-probe".encodeToByteArray()

            Socket(ipv4Loopback, port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write(payload)
                socket.getOutputStream().flush()

                val echoed = ByteArray(payload.size)
                DataInputStream(socket.getInputStream()).readFully(echoed)
                assertArrayEquals(payload, echoed)
            }
        } finally {
            echoServer.close()
        }
    }

    @Test
    fun `authenticated relay applies exact target override`() {
        val credentials = Socks5Credentials("connectx", "alpha4-test")
        val echoServer = LoopbackTcpEchoServer(maxPayloadBytes = 256)
        val echoPort = echoServer.start()
        val relay = DirectTcpRelay(
            socketProtector = SocketProtector { true },
            credentials = credentials,
            targetResolver = ExactRelayTargetOverride(
                source = RelayTarget("192.0.2.1", 18_080),
                destination = RelayTarget("127.0.0.1", echoPort),
            ),
        )

        try {
            Socket(ipv4Loopback, relay.start()).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = DataOutputStream(client.getOutputStream())
                authenticate(input, output, credentials)

                output.write(
                    byteArrayOf(
                        0x05,
                        0x01,
                        0x00,
                        0x01,
                        192.toByte(),
                        0,
                        2,
                        1,
                        (18_080 ushr 8).toByte(),
                        18_080.toByte(),
                    ),
                )
                output.flush()

                val reply = ByteArray(10)
                input.readFully(reply)
                assertEquals(0, reply[1].toInt() and 0xFF)

                val payload = "through-resolver".encodeToByteArray()
                output.write(payload)
                output.flush()
                val echoed = ByteArray(payload.size)
                input.readFully(echoed)
                assertArrayEquals(payload, echoed)
            }
        } finally {
            relay.close()
            echoServer.close()
        }
    }

    private fun authenticate(
        input: DataInputStream,
        output: DataOutputStream,
        credentials: Socks5Credentials,
    ) {
        output.write(byteArrayOf(0x05, 0x01, 0x02))
        output.flush()
        assertArrayEquals(byteArrayOf(0x05, 0x02), ByteArray(2).also(input::readFully))

        val username = credentials.username.encodeToByteArray()
        val password = credentials.password.encodeToByteArray()
        output.writeByte(0x01)
        output.writeByte(username.size)
        output.write(username)
        output.writeByte(password.size)
        output.write(password)
        output.flush()
        assertArrayEquals(byteArrayOf(0x01, 0x00), ByteArray(2).also(input::readFully))
    }
}
