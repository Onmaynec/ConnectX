package dev.connectx.app.connectivity

import dev.connectx.strategy.api.ExternalTlsEvidenceTarget
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ProbeControllerTest {
    private val queue = LinkedBlockingQueue<() -> Unit>()
    private val results = mutableListOf<ConnectivityReport>()
    private fun next(): () -> Unit = checkNotNull(queue.poll(5, TimeUnit.SECONDS))
    private var cancelled = 0
    private fun controller(open: () -> ProbeTransport) = ProbeController(
        open, post = { queue.add(it) }, onResult = { results.add(it) }, onCancelled = { cancelled++ },
    )

    private open class Fake : ProbeTransport {
        override val networkType = ProbeNetwork.WIFI
        override fun resolve(host: String): List<InetAddress> =
            listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
        override fun connect(target: ExternalTlsEvidenceTarget) = Unit
        override fun handshake(host: String) = Unit
        override fun head(host: String) = 204
        override fun verifyNetwork() = Unit
        override fun close() = Unit
    }

    @Test fun showsProgressInOrderAndDiscardsQueuedResultAfterCancelAndRestart() {
        controller { Fake() }.use { probe ->
            probe.start("example.org")
            probe.start("duplicate.example.org")
            for (stage in ProbeStage.entries) {
                next().invoke()
                assertEquals(stage, probe.state.stage)
                assertEquals(ProbeStage.entries.take(stage.ordinal), probe.state.completed.map { it.stage })
            }
            val stale = next()
            probe.cancel()
            probe.start("localhost")
            stale()
            assertTrue(results.isEmpty())
            next().invoke()
            assertEquals(ProbeFailure.INVALID_HOST, results.single().steps.first().failure)
            assertNull(probe.state.stage)
            assertEquals(1, cancelled)
        }
    }

    @Test fun disposingDuringReadClosesTransportAndRejectsAllCallbacks() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val probe = controller {
            object : Fake() {
                override fun head(host: String): Int {
                    reading.countDown()
                    try {
                        release.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Simulate an I/O operation completing after cancellation.
                    }
                    return 204
                }
                override fun close() = closed.countDown()
                override fun cancel() = release.countDown()
            }
        }
        probe.use {
            it.start("example.org")
            assertTrue(reading.await(5, TimeUnit.SECONDS))
        }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertEquals(0L, release.count)
        repeat(4) { next().invoke() }
        assertTrue(probe.state.cancelled)
        assertTrue(results.isEmpty())
        assertEquals(1, cancelled)
    }

    @Test fun rechecksNetworkOnSocketErrorAndDiscardsHttpStatusAfterHandover() {
        for (socketFailure in listOf(true, false)) {
            val fake = object : Fake() {
                var changed = false
                override fun head(host: String): Int {
                    changed = true
                    if (socketFailure) throw ProbeException(ProbeFailure.HTTP_TIMEOUT)
                    return 204
                }
                override fun verifyNetwork() {
                    if (changed) throw ProbeException(ProbeFailure.NETWORK_CHANGED)
                }
            }
            val report = ConnectivityProbe({ fake }).run("example.org")
            assertEquals(ProbeNetwork.WIFI, report.network)
            assertEquals(ProbeFailure.NETWORK_CHANGED, report.steps.last().failure)
            assertNull(report.httpStatus)
        }
    }
}
