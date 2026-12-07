package dev.connectx.app.connectivity

import dev.connectx.strategy.api.ExternalTlsEvidenceTarget
import dev.connectx.strategy.api.HostnameValidationResult
import dev.connectx.strategy.api.TargetResolutionResult
import java.net.InetAddress
import kotlin.math.max

internal enum class ProbeStage { DNS, TCP, TLS, HTTPS }
internal enum class ProbeOutcome { PASSED, FAILED, NOT_RUN }
internal enum class ProbeFailure {
    INVALID_HOST, NO_NETWORK, DNS_TIMEOUT, DNS_FAILED, ADDRESS_REJECTED,
    TCP_TIMEOUT, TCP_FAILED, TLS_TIMEOUT, TLS_FAILED, CERTIFICATE_FAILED,
    HTTP_TIMEOUT, HTTP_INVALID, NETWORK_CHANGED, CANCELLED, INTERNAL,
}
internal class ProbeException(val failure: ProbeFailure) : Exception(failure.name)

internal data class ProbeStep(
    val stage: ProbeStage,
    val outcome: ProbeOutcome,
    val durationMillis: Long? = null,
    val failure: ProbeFailure? = null,
)

/** Only allow-listed aggregates: never stores a hostname, IP, certificate or response text. */
internal data class ConnectivityReport(
    val steps: List<ProbeStep>,
    val httpStatus: Int? = null,
) {
    fun redactedText(): String = buildString {
        appendLine("ConnectX connectivity report schema=1")
        appendLine("scope=direct_https_not_vpn")
        for (step in steps) {
            appendLine("${step.stage.name}=${step.outcome.name};ms=${step.durationMillis ?: "-"};reason=${step.failure?.name ?: "-"}")
        }
        appendLine("http_status=${httpStatus ?: "-"}")
        append("claim=observed_response_only")
    }
}

internal interface ProbeTransport : AutoCloseable {
    fun resolve(host: String): List<InetAddress>
    fun connect(target: ExternalTlsEvidenceTarget)
    fun handshake(host: String)
    fun head(host: String): Int
    fun verifyNetwork()
}

/** Linear, fail-closed stage runner. One resolution; no redirect or retry. */
internal class ConnectivityProbe(
    private val open: () -> ProbeTransport,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    fun run(rawHostname: String): ConnectivityReport {
        val validation = ExternalTlsEvidenceTarget.validateHostname(rawHostname)
        if (validation !is HostnameValidationResult.Valid) {
            return failedAtStart(ProbeFailure.INVALID_HOST)
        }
        val host = validation.normalizedHostname
        val steps = mutableListOf<ProbeStep>()
        var httpStatus: Int? = null
        var live: ProbeTransport? = null
        var target: ExternalTlsEvidenceTarget? = null
        try {
            for (stage in ProbeStage.entries) {
                val started = clock()
                try {
                    if (Thread.currentThread().isInterrupted) throw ProbeException(ProbeFailure.CANCELLED)
                    if (stage == ProbeStage.DNS) live = open()
                    val transport = checkNotNull(live)
                    transport.verifyNetwork()
                    when (stage) {
                        ProbeStage.DNS -> {
                            val addresses = transport.resolve(host)
                            val result = ExternalTlsEvidenceTarget.bindResolvedAddresses(host, addresses)
                            target = (result as? TargetResolutionResult.Valid)?.target
                                ?: throw ProbeException(ProbeFailure.ADDRESS_REJECTED)
                        }
                        ProbeStage.TCP -> transport.connect(checkNotNull(target))
                        ProbeStage.TLS -> transport.handshake(host)
                        ProbeStage.HTTPS -> {
                            val code = transport.head(host)
                            if (code !in 200..599) throw ProbeException(ProbeFailure.HTTP_INVALID)
                            httpStatus = code
                        }
                    }
                    transport.verifyNetwork()
                    steps += ProbeStep(stage, ProbeOutcome.PASSED, max(0, clock() - started))
                } catch (error: Exception) {
                    httpStatus = null
                    val failure = when (error) {
                        is ProbeException -> error.failure
                        is InterruptedException -> {
                            Thread.currentThread().interrupt()
                            ProbeFailure.CANCELLED
                        }
                        else -> ProbeFailure.INTERNAL
                    }
                    steps += ProbeStep(stage, ProbeOutcome.FAILED, max(0, clock() - started), failure)
                    break
                }
            }
        } finally {
            // The transport owns its sockets and cancellation timers.
            runCatching { live?.close() }
        }
        for (stage in ProbeStage.entries.drop(steps.size)) {
            steps += ProbeStep(stage, ProbeOutcome.NOT_RUN)
        }
        return ConnectivityReport(steps.toList(), httpStatus)
    }

    private fun failedAtStart(reason: ProbeFailure) = ConnectivityReport(
        ProbeStage.entries.mapIndexed { index, stage ->
            if (index == 0) ProbeStep(stage, ProbeOutcome.FAILED, 0, reason)
            else ProbeStep(stage, ProbeOutcome.NOT_RUN)
        },
    )
}

/** Accept only one bounded final HTTP/1.x status line, not arbitrary response text. */
internal fun parseHttpStatus(line: String): Int {
    val match = Regex("HTTP/1\\.[01] ([2-5][0-9]{2})(?: [ -~]*)?").matchEntire(line)
        ?: throw ProbeException(ProbeFailure.HTTP_INVALID)
    return match.groupValues[1].toInt()
}
