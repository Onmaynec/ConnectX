package dev.connectx.app.connectivity

import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class HttpsProbeProtocolTest {
    // Test-only self-signed certificate/private key; never present in app assets
    // or the production trust store. Trust is injected exclusively in this test.
    private val store = KeyStore.getInstance("PKCS12").apply {
        val fixture = checkNotNull(HttpsProbeProtocolTest::class.java.classLoader?.getResourceAsStream("diagnostics-test-server.p12.b64"))
        val bytes = fixture.use { Base64.getMimeDecoder().decode(it.readBytes()) }
        load(bytes.inputStream(), "connectx-test".toCharArray())
    }
    private val serverContext = SSLContext.getInstance("TLS").apply {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, "connectx-test".toCharArray())
        init(keys.keyManagers, null, null)
    }
    private val trustedClient = SSLContext.getInstance("TLS").apply {
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(store)
        init(null, trust.trustManagers, null)
    }

    @Test
    fun verifiedPinnedTlsSendsOnlyHeadAndReturnsRedirectStatus() {
        withServer({ peer ->
            val reader = peer.inputStream.bufferedReader(Charsets.US_ASCII)
            val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            assertEquals(listOf(
                "HEAD / HTTP/1.1",
                "Host: diagnostics.example.org",
                "User-Agent: ConnectX-Diagnostics",
                "Connection: close",
            ), lines)
            peer.outputStream.write("HTTP/1.1 302 Found\r\nLocation: https://untrusted.invalid/\r\n\r\n".toByteArray())
            peer.outputStream.flush()
        }) { raw ->
            createVerifiedTlsSocket(raw, "diagnostics.example.org", trustedClient.socketFactory).use {
                it.startHandshake()
                assertEquals(302, writeHeadAndReadStatus(it, "diagnostics.example.org"))
            }
        }
    }

    @Test
    fun mismatchedHostnameFailsBeforeHttp() {
        withServer({ peer -> runCatching { peer.startHandshake() } }) { raw ->
            createVerifiedTlsSocket(raw, "wrong.example.org", trustedClient.socketFactory).use {
                assertThrows(SSLHandshakeException::class.java) { it.startHandshake() }
            }
        }
    }

    @Test
    fun defaultTrustRejectsUntrustedCertificate() {
        withServer({ peer -> runCatching { peer.startHandshake() } }) { raw ->
            createVerifiedTlsSocket(raw, "diagnostics.example.org").use {
                assertThrows(SSLHandshakeException::class.java) { it.startHandshake() }
            }
        }
    }

    private fun withServer(serverAction: (SSLSocket) -> Unit, clientAction: (Socket) -> Unit) {
        val address = InetAddress.getLoopbackAddress()
        val executor = Executors.newSingleThreadExecutor()
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 1, address) as SSLServerSocket).use { server ->
                server.soTimeout = 5_000
                val result = executor.submit {
                    (server.accept() as SSLSocket).use { peer ->
                        peer.soTimeout = 5_000
                        serverAction(peer)
                    }
                }
                Socket(address, server.localPort).use { raw ->
                    raw.soTimeout = 5_000
                    clientAction(raw)
                }
                result.get(10, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
