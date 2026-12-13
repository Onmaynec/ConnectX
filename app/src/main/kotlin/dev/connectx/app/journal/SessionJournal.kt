package dev.connectx.app.journal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.connectx.app.connectivity.ConnectivityReport
import dev.connectx.app.connectivity.ProbeFailure
import dev.connectx.app.connectivity.ProbeStage
import dev.connectx.core.model.ConnectionEvent
import dev.connectx.core.model.EngineMode

internal enum class JournalKind(val title: String, val isError: Boolean = false) {
    REQUESTED("Запрошен запуск"),
    PERMISSION("Ожидание разрешения VPN"),
    GRANTED("Разрешение VPN получено"),
    REVOKED("Разрешение VPN отозвано", true),
    DENIED("Разрешение VPN отклонено", true),
    STARTED("Локальный TUN запущен"),
    STOPPING("Запрошена остановка"),
    STOPPED("Сессия остановлена"),
    FAILED("Ошибка сессии", true),
    LAB_DONE("Проверка завершена"),
    NATIVE_OK("Модуль JNI доступен"),
    NATIVE_ERROR("Модуль JNI недоступен", true),
    EVIDENCE_STARTED("Запущена проверка TLS"),
    EVIDENCE_DONE("Проверка TLS завершена"),
    EVIDENCE_ERROR("Ошибка проверки TLS", true),
    DIRECT_RESPONSE("Получен ответ HTTPS"),
    DIRECT_FAILURE("Ошибка прямой проверки", true),
    DIRECT_CANCELLED("Прямая проверка отменена"),
}

/** No free text, target, DNS answer, raw intent, session ID or exception message. */
internal data class JournalEntry(
    val sequence: Long,
    val timeMillis: Long,
    val kind: JournalKind,
    val mode: EngineMode? = null,
    val stage: ProbeStage? = null,
    val failure: ProbeFailure? = null,
    val httpStatus: Int? = null,
    val durationMillis: Long? = null,
)

internal enum class JournalFilter(val title: String) {
    ALL("Все"), HTTPS("HTTPS"), ERRORS("Ошибки");

    fun matches(entry: JournalEntry): Boolean = when (this) {
        ALL -> true
        HTTPS -> entry.kind in setOf(
            JournalKind.DIRECT_RESPONSE, JournalKind.DIRECT_FAILURE, JournalKind.DIRECT_CANCELLED,
        )
        ERRORS -> entry.kind.isError
    }
}

/** Main-thread only. Replace the bounded immutable snapshot on each accepted event. */
internal class SessionJournal(private val clock: () -> Long = System::currentTimeMillis) {
    var enabled by mutableStateOf(false)
        private set
    var entries by mutableStateOf(emptyList<JournalEntry>())
        private set
    private var sequence = 0L

    fun configure(collect: Boolean) {
        enabled = collect
        if (!collect) clear()
    }

    fun clear() {
        entries = emptyList()
    }

    fun record(event: ConnectionEvent, currentMode: EngineMode) {
        when (event) {
            ConnectionEvent.ClearTraffic -> Unit
            is ConnectionEvent.StartRequested -> record(JournalKind.REQUESTED, event.mode)
            ConnectionEvent.PermissionRequired -> record(JournalKind.PERMISSION)
            ConnectionEvent.PermissionGranted -> record(JournalKind.GRANTED)
            ConnectionEvent.PermissionDenied -> record(JournalKind.DENIED)
            is ConnectionEvent.TunnelStarted -> record(JournalKind.STARTED, event.mode)
            ConnectionEvent.StopRequested -> record(JournalKind.STOPPING, currentMode)
            ConnectionEvent.TunnelStopped -> record(JournalKind.STOPPED, currentMode)
            is ConnectionEvent.Failed ->
                record(if (event.revoked) JournalKind.REVOKED else JournalKind.FAILED, currentMode)
            is ConnectionEvent.NativeAvailabilityChecked ->
                record(if (event.available) JournalKind.NATIVE_OK else JournalKind.NATIVE_ERROR)
            is ConnectionEvent.ProbeCompleted -> record(JournalKind.LAB_DONE, EngineMode.NATIVE_TCP_PROBE, event.latencyMillis)
            is ConnectionEvent.UdpProbeCompleted -> record(JournalKind.LAB_DONE, EngineMode.NATIVE_UDP_PROBE, event.latencyMillis)
            is ConnectionEvent.DnsProbeCompleted -> record(JournalKind.LAB_DONE, EngineMode.NATIVE_DNS_PROBE, event.latencyMillis)
            is ConnectionEvent.StrategyProbeCompleted ->
                record(JournalKind.LAB_DONE, EngineMode.NATIVE_TLS_SPLIT_PROBE, event.latencyMillis)
            is ConnectionEvent.StrategyEvaluationCompleted ->
                record(JournalKind.LAB_DONE, EngineMode.NATIVE_STRATEGY_EVALUATION)
        }
    }

    fun record(kind: JournalKind, mode: EngineMode? = null, latency: Long? = null) {
        if (!enabled) return
        append(JournalEntry(++sequence, clock(), kind, mode, durationMillis = latency?.takeIf { it >= 0 }))
    }

    fun record(report: ConnectivityReport) {
        if (!enabled) return
        val error = report.steps.firstOrNull { it.failure != null }
        append(
            JournalEntry(
                ++sequence, clock(),
                if (error == null) JournalKind.DIRECT_RESPONSE else JournalKind.DIRECT_FAILURE,
                stage = error?.stage,
                failure = error?.failure,
                httpStatus = report.httpStatus,
                durationMillis = report.steps.sumOf { it.durationMillis ?: 0L },
            ),
        )
    }

    private fun append(entry: JournalEntry) {
        entries = listOf(entry) + entries.take(CAPACITY - 1)
    }

    companion object {
        const val CAPACITY = 64
    }
}
