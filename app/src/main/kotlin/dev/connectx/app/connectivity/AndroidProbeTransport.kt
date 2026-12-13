package dev.connectx.app.connectivity

import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.CancellationSignal
import dev.connectx.strategy.api.ExternalTlsEvidenceTarget
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/** Direct, manually triggered diagnostics; pins all stages to the same Android Network. */
internal class AndroidProbeTransport(private val connectivity: ConnectivityManager) : ProbeTransport {
    private val network: Network = connectivity.activeNetwork ?: throw ProbeException(ProbeFailure.NO_NETWORK)
    override val networkType = classify(connectivity.getNetworkCapabilities(network))
        ?: throw ProbeException(ProbeFailure.NO_NETWORK)
    private val deadlines = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "connectx-diagnostic-deadline").apply { isDaemon = true }
    }
    @Volatile private var rawSocket: Socket? = null
    private val cancelled = AtomicBoolean(false)
    private var tlsSocket: SSLSocket? = null

    override fun cancel() {
        cancelled.set(true)
        // Interrupt alone cannot release a blocking socket read. Keep close off the Looper.
        runCatching { deadlines.execute { runCatching { rawSocket?.close() } } }
    }

    override fun verifyNetwork() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw ProbeException(ProbeFailure.CANCELLED)
        if (connectivity.activeNetwork != network || classify(connectivity.getNetworkCapabilities(network)) != networkType) {
            throw ProbeException(ProbeFailure.NETWORK_CHANGED)
        }
    }

    override fun resolve(host: String): List<InetAddress> {
        val cancellation = CancellationSignal()
        val finished = CountDownLatch(1)
        val answer = AtomicReference<List<InetAddress>?>(null)
        val failed = AtomicBoolean(false)
        try {
            DnsResolver.getInstance().query(
                network, host, DnsResolver.TYPE_A, DnsResolver.FLAG_EMPTY,
                Executor { command -> command.run() }, cancellation,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(value: List<InetAddress>, rcode: Int) {
                        if (rcode == 0) answer.set(value) else failed.set(true)
                        finished.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        failed.set(true)
                        finished.countDown()
                    }
                },
            )
            if (!finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw ProbeException(ProbeFailure.DNS_TIMEOUT)
            }
            if (failed.get()) throw ProbeException(ProbeFailure.DNS_FAILED)
            return answer.get().orEmpty()
        } catch (error: InterruptedException) {
            throw error
        } catch (error: ProbeException) {
            throw error
        } catch (_: Exception) {
            throw ProbeException(ProbeFailure.DNS_FAILED)
        } finally {
            cancellation.cancel()
        }
    }

    override fun connect(target: ExternalTlsEvidenceTarget) {
        try {
            val socket = network.socketFactory.createSocket()
            rawSocket = socket
            verifyNetwork()
            socket.soTimeout = TIMEOUT_MILLIS.toInt()
            // The policy has already validated and selected exactly one IPv4.
            // Construct InetAddress from bytes; do not resolve a second time.
            val address = InetAddress.getByAddress(target.ipv4Address.split('.').map { it.toInt().toByte() }.toByteArray())
            bounded(ProbeFailure.TCP_TIMEOUT, ProbeFailure.TCP_FAILED) {
                socket.connect(InetSocketAddress(address, 443), TIMEOUT_MILLIS.toInt())
            }
        } catch (error: ProbeException) {
            throw error
        } catch (_: IOException) {
            throw ProbeException(ProbeFailure.TCP_FAILED)
        }
    }

    override fun handshake(host: String) {
        bounded(ProbeFailure.TLS_TIMEOUT, ProbeFailure.TLS_FAILED) {
            val socket = createVerifiedTlsSocket(checkNotNull(rawSocket), host)
            tlsSocket = socket
            socket.soTimeout = TIMEOUT_MILLIS.toInt()
            try {
                socket.startHandshake()
            } catch (error: SSLHandshakeException) {
                // Certificate/hostname trust failures must never fall back to
                // permissive trust. Other handshake failures use TLS_FAILED.
                var cause: Throwable? = error
                while (cause != null) {
                    if (cause is java.security.cert.CertificateException ||
                        cause is java.security.cert.CertPathValidatorException) {
                        throw ProbeException(ProbeFailure.CERTIFICATE_FAILED)
                    }
                    cause = cause.cause
                }
                throw error
            }
        }
    }

    override fun head(host: String): Int = bounded(ProbeFailure.HTTP_TIMEOUT, ProbeFailure.HTTP_INVALID) {
        writeHeadAndReadStatus(checkNotNull(tlsSocket), host)
    }

    /** Socket read timeout alone is not an absolute deadline (slow-drip peer). */
    private fun <T> bounded(timeout: ProbeFailure, error: ProbeFailure, block: () -> T): T {
        // 0=running, 1=completed, 2=deadline won. A previously completed
        // phase's watchdog cannot close the socket in the following phase.
        val state = AtomicInteger(0)
        val watchdog = deadlines.schedule({
            if (state.compareAndSet(0, 2)) runCatching { rawSocket?.close() }
        }, TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        try {
            val value = block()
            if (!state.compareAndSet(0, 1)) throw ProbeException(timeout)
            return value
        } catch (failure: Exception) {
            state.compareAndSet(0, 1)
            if (state.get() == 2 || failure is SocketTimeoutException) throw ProbeException(timeout)
            if (failure is ProbeException) throw failure
            if (Thread.currentThread().isInterrupted) throw ProbeException(ProbeFailure.CANCELLED)
            throw ProbeException(error)
        } finally {
            watchdog.cancel(false)
        }
    }

    override fun close() {
        // Close underlying socket first; never wait for TLS close_notify.
        runCatching { rawSocket?.close() }
        runCatching { tlsSocket?.close() }
        deadlines.shutdownNow()
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
        fun classify(caps: NetworkCapabilities?): ProbeNetwork? {
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            ) return null
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> ProbeNetwork.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> ProbeNetwork.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ProbeNetwork.ETHERNET
                else -> ProbeNetwork.OTHER
            }
        }
    }
}
