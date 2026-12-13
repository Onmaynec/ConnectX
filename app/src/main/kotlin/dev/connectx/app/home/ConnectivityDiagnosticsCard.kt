package dev.connectx.app.home

import android.content.ClipData
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.connectx.app.connectivity.*
import dev.connectx.core.model.ConnectionState
import dev.connectx.strategy.api.ExternalTlsEvidencePreset
import dev.connectx.app.UiSessionStore
import dev.connectx.app.journal.JournalKind

internal class DirectDiagnostics(
    val manager: ConnectivityManager,
    val probe: ProbeController,
    val enabled: Boolean,
    private val input: MutableState<String>,
) {
    var hostname: String by input
}

// Scope work to the diagnostics destination. LazyColumn can dispose a card on scroll.
@Composable
internal fun rememberDirectDiagnostics(visible: Boolean, state: ConnectionState): DirectDiagnostics {
    val context = LocalContext.current.applicationContext
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle
    val manager = remember(context) { checkNotNull(context.getSystemService(ConnectivityManager::class.java)) }
    val input = remember { mutableStateOf("") }
    val controller = remember(manager) {
        val handler = Handler(Looper.getMainLooper())
        var cachedBuild: ProbeBuild? = null
        ProbeController(
            open = { AndroidProbeTransport(manager) },
            post = { action -> handler.post { action() } },
            build = {
                cachedBuild ?: ProbeBuild.read(context).also { if (it.apkSha256 != null) cachedBuild = it }
            },
            onResult = { UiSessionStore.journal.record(it) },
            onCancelled = { UiSessionStore.journal.record(JournalKind.DIRECT_CANCELLED) },
        )
    }
    val enabled = visible && state in setOf(ConnectionState.OFF, ConnectionState.ERROR)
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) controller.cancel()
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            controller.close()
        }
    }
    DisposableEffect(controller, enabled) {
        if (!enabled) {
            controller.cancel()
            controller.clearResult()
        }
        onDispose { }
    }
    return DirectDiagnostics(manager, controller, enabled, input)
}

@Composable
internal fun ConnectivityDiagnosticsCard(direct: DirectDiagnostics) {
    val context = LocalContext.current.applicationContext
    val probe = direct.probe
    val view = probe.state
    val enabled = direct.enabled
    val running = view.stage != null
    var snapshot by remember(direct.manager, view.report, enabled) {
        mutableStateOf(NetworkSnapshot.read(direct.manager))
    }

    CxCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Состояние сети (Android)", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
            DiagnosticLine("Транспорт", snapshot.transport)
            DiagnosticLine("INTERNET", snapshot.internet)
            DiagnosticLine("Проверка ОС", snapshot.validated)
            DiagnosticLine("Тарифицируемая", snapshot.metered)
            DiagnosticLine("Маршрут по умолчанию", snapshot.defaultRoute)
            OutlinedButton(onClick = { snapshot = NetworkSnapshot.read(direct.manager) }) {
                Text("Обновить состояние")
            }
            Text("Прямая диагностика HTTPS", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
            Text(
                "Только по запросу: DNS A, TCP 443, TLS с проверкой сертификата и HEAD /. " +
                    "Без учётных записей, редиректов и передачи через ConnectX VPN. Ответ HTTP не доказывает доступность всего сервиса.",
                color = CxColors.TextMuted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ExternalTlsEvidencePreset.entries.filter { it.hostname != null }.forEach { preset ->
                    OutlinedButton(
                        onClick = { direct.hostname = checkNotNull(preset.hostname); probe.clearResult() },
                        enabled = enabled && !running,
                        modifier = Modifier.weight(1f),
                    ) { Text(preset.displayName) }
                }
            }
            OutlinedTextField(
                value = direct.hostname,
                onValueChange = { direct.hostname = it.take(253); probe.clearResult() },
                label = { Text("Публичный домен") },
                singleLine = true,
                enabled = enabled && !running,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!enabled) Text("Остановите лабораторную сессию перед прямой проверкой.", color = CxColors.TextMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = enabled && !running && direct.hostname.isNotBlank(),
                    onClick = { probe.start(direct.hostname) },
                ) { Text(if (running) "Проверка…" else "Проверить") }
                if (running) OutlinedButton(onClick = probe::cancel) { Text("Отмена") }
            }
            if (view.cancelled) Text("Проверка отменена", color = CxColors.TextMuted)
            if (view.unavailable) Text("Не удалось завершить проверку. Повторите запуск.", color = CxColors.Red)
            view.stage?.let { stage ->
                view.completed.forEach { DiagnosticLine(it.stage.name, "Готово · ${it.durationMillis} мс") }
                DiagnosticLine(stage.name, "Выполняется…")
            }
            view.report?.let { result ->
                val network = when (result.network) {
                    ProbeNetwork.WIFI -> "Wi-Fi"
                    ProbeNetwork.CELLULAR -> "Мобильная сеть"
                    ProbeNetwork.ETHERNET -> "Ethernet"
                    ProbeNetwork.OTHER -> "Другая сеть"
                    ProbeNetwork.UNKNOWN -> "Не определена"
                }
                DiagnosticLine("Сеть при запуске", network)
                result.steps.forEach { step ->
                    val label = when (step.outcome) {
                        ProbeOutcome.PASSED -> "Готово"
                        ProbeOutcome.NOT_RUN -> "Не запускалось"
                        ProbeOutcome.FAILED -> failureTitle(step.failure)
                    }
                    DiagnosticLine(step.stage.name, label + (step.durationMillis?.let { " · $it мс" } ?: ""))
                }
                result.httpStatus?.let { DiagnosticLine("HTTP-статус", it.toString()) }
                DiagnosticLine("Коммит сборки", result.build?.sourceCommit?.take(10) ?: "Не указан")
                DiagnosticLine("SHA-256 APK", result.build?.apkSha256?.take(12)?.plus("…") ?: "Недоступен")
                Text(
                    "В отчёте указаны сборка, класс устройства, API, архитектура и тип сети. Домен и адрес исключены.",
                    color = CxColors.TextMuted,
                )
                OutlinedButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("ConnectX", result.redactedText()),
                    )
                }) { Text("Копировать обезличенный отчёт") }
            }
        }
    }
}

internal fun failureTitle(failure: ProbeFailure?): String = when (failure) {
    ProbeFailure.INVALID_HOST -> "Недопустимый домен"
    ProbeFailure.NO_NETWORK -> "Нет прямой сети"
    ProbeFailure.DNS_TIMEOUT -> "Таймаут DNS"
    ProbeFailure.DNS_FAILED -> "Ошибка DNS"
    ProbeFailure.ADDRESS_REJECTED -> "Адрес отклонён политикой безопасности"
    ProbeFailure.TCP_TIMEOUT -> "Таймаут TCP"
    ProbeFailure.TCP_FAILED -> "Не удалось подключиться"
    ProbeFailure.TLS_TIMEOUT -> "Таймаут TLS"
    ProbeFailure.TLS_FAILED -> "Ошибка TLS"
    ProbeFailure.CERTIFICATE_FAILED -> "Сертификат не прошёл проверку"
    ProbeFailure.HTTP_TIMEOUT -> "Таймаут HTTPS"
    ProbeFailure.HTTP_INVALID -> "Некорректный HTTP-ответ"
    ProbeFailure.NETWORK_CHANGED -> "Сеть изменилась; повторите проверку"
    ProbeFailure.CANCELLED -> "Отменено"
    ProbeFailure.INTERNAL, null -> "Внутренняя ошибка"
}
