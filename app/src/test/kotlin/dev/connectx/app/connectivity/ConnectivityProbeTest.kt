package dev.connectx.app.connectivity

import dev.connectx.strategy.api.ExternalTlsEvidenceTarget
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class ConnectivityProbeTest {
    private fun ipv4(vararg bytes: Int) = InetAddress.getByAddress(bytes.map(Int::toByte).toByteArray())

    private class Fake(
        private val addresses: List<InetAddress>,
        private val failAt: String? = null,
    ) : ProbeTransport {
        val calls = mutableListOf<String>()
        var closed = false
        override fun resolve(host: String): List<InetAddress> { calls += "dns:$host"; return addresses }
        override fun connect(target: ExternalTlsEvidenceTarget) { calls += "tcp:${target.ipv4Address}"; if (failAt == "tcp") throw ProbeException(ProbeFailure.TCP_TIMEOUT) }
        override fun handshake(host: String) { calls += "tls:$host"; if (failAt == "tls") throw ProbeException(ProbeFailure.CERTIFICATE_FAILED) }
        override fun head(host: String): Int { calls += "head:$host"; return 302 }
        override fun verifyNetwork() { if (failAt == "network" && calls.isNotEmpty()) throw ProbeException(ProbeFailure.NETWORK_CHANGED) }
        override fun close() { closed = true }
    }
    private fun public() = listOf(ipv4(8, 8, 8, 8), ipv4(1, 1, 1, 1))

    @Test fun resolvesOncePinsPublicIpv4AndDoesNotFollowRedirect() {
        val fake = Fake(public())
        val result = ConnectivityProbe({ fake }).run("EXAMPLE.ORG.")
        assertEquals(listOf("dns:example.org", "tcp:1.1.1.1", "tls:example.org", "head:example.org"), fake.calls)
        assertTrue(fake.closed)
        assertTrue(result.steps.all { it.outcome == ProbeOutcome.PASSED })
        assertEquals(302, result.httpStatus)
        assertFalse(result.redactedText().contains("example.org"))
        assertFalse(result.redactedText().contains("1.1.1.1"))
    }

    @Test fun invalidHostNeverOpensTransport() {
        for (host in listOf("127.0.0.1", "127.1", "127。0。0。1", "http://example.org", "local.test", "foo.local")) {
            val result = ConnectivityProbe({ error("transport opened for invalid host") }).run(host)
            assertEquals(ProbeFailure.INVALID_HOST, result.steps.first().failure)
            assertTrue(result.steps.drop(1).all { it.outcome == ProbeOutcome.NOT_RUN })
        }
    }

    @Test fun mixedPrivatePublicResponseNeverConnects() {
        val fake = Fake(public() + ipv4(10, 0, 0, 1))
        val result = ConnectivityProbe({ fake }).run("example.org")
        assertEquals(ProbeFailure.ADDRESS_REJECTED, result.steps.first().failure)
        assertEquals(listOf("dns:example.org"), fake.calls)
        assertTrue(fake.closed)
    }

    @Test fun tcpFailureSkipsTlsAndHttps() {
        val fake = Fake(public(), "tcp")
        val result = ConnectivityProbe({ fake }).run("example.org")
        assertEquals(ProbeFailure.TCP_TIMEOUT, result.steps[1].failure)
        assertTrue(result.steps.drop(2).all { it.outcome == ProbeOutcome.NOT_RUN })
        assertEquals(2, fake.calls.size)
        assertTrue(fake.closed)
    }

    @Test fun certificateFailureNeverSendsHttp() {
        val fake = Fake(public(), "tls")
        val result = ConnectivityProbe({ fake }).run("example.org")
        assertEquals(ProbeFailure.CERTIFICATE_FAILED, result.steps[2].failure)
        assertEquals(ProbeOutcome.NOT_RUN, result.steps[3].outcome)
        assertEquals(3, fake.calls.size)
        assertTrue(fake.closed)
    }

    @Test fun changedNetworkAfterDnsStopsWithoutFallback() {
        val fake = Fake(public(), "network")
        val result = ConnectivityProbe({ fake }).run("example.org")
        assertEquals(ProbeFailure.NETWORK_CHANGED, result.steps.first().failure)
        assertEquals(1, fake.calls.size)
        assertTrue(fake.closed)
    }

    @Test fun statusParserAcceptsOnlyFinalHttpResponse() {
        assertEquals(200, parseHttpStatus("HTTP/1.1 200 OK"))
        assertEquals(404, parseHttpStatus("HTTP/1.0 404 Not Found"))
        assertEquals(302, parseHttpStatus("HTTP/1.1 302"))
        for (line in listOf("HTTP/1.1 100 Continue", "HTTP/2 200 OK", "HTTP/1.1 999 bad", "HTTP/1.1 200\nSecret")) {
            try { parseHttpStatus(line); fail("accepted malformed status") }
            catch (error: ProbeException) { assertEquals(ProbeFailure.HTTP_INVALID, error.failure) }
        }
    }
}
