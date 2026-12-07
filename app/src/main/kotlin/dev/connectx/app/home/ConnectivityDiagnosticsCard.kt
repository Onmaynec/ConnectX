package dev.connectx.app.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Composable
internal fun ConnectivityDiagnosticsCard(state: ConnectionState) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { checkNotNull(context.getSystemService(ConnectivityManager::class.java)) }
    val handler = remember { Handler(Looper.getMainLooper()) }
    val worker = remember {
        ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) { task ->
            Thread(task, "connectx-direct-diagnostics").apply { isDaemon = true }
        }
    }
    var snapshot by remember { mutableStateOf(NetworkSnapshot.read(manager)) }
    var hostname by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<ConnectivityReport?>(null) }
    var running by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0) }
    var future by remember { mutableStateOf<Future<*>?>(null) }
    val enabled = state in setOf(ConnectionState.OFF, ConnectionState.ERROR)

    fun cancel() {
        generation++
        future?.cancel(true)
        future = null
        worker.purge()
        running = false
    }

    DisposableEffect(worker) {
        onDispose {
            cancel()
            worker.shutdownNow()
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) cancel()
        snapshot = NetworkSnapshot.read(manager)
    }

    CxCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Состояние сети (Android)", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
            DiagnosticLine("Транспорт", snapshot.transport)
            DiagnosticLine("INTERNET", snapshot.internet)
            DiagnosticLine("Проверка ОС", snapshot.validated)
            DiagnosticLine("Тарифицируемая", snapshot.metered)
            DiagnosticLine("Маршрут по умолчанию", snapshot.defaultRoute)
            OutlinedButton(onClick = { snapshot = NetworkSnapshot.read(manager) }) {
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
                        onClick = { hostname = checkNotNull(preset.hostname); report = null },
                        enabled = enabled && !running,
                        modifier = Modifier.weight(1f),
                    ) { Text(preset.displayName) }
                }
            }
            OutlinedTextField(
                value = hostname,
                onValueChange = { hostname = it.take(253); report = null },
                label = { Text("Публичный домен") },
                singleLine = true,
                enabled = enabled && !running,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!enabled) Text("Остановите лабораторную сессию перед прямой проверкой.", color = CxColors.TextMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = enabled && !running && hostname.isNotBlank(),
                    onClick = {
                        generation++
                        val token = generation
                        val input = hostname
                        running = true
                        report = null
                        future = runCatching {
                            worker.submit {
                                val result = ConnectivityProbe({ AndroidProbeTransport(manager) }).run(input)
                                handler.post {
                                    if (generation == token) {
                                        report = result
                                        running = false
                                        future = null
                                        snapshot = NetworkSnapshot.read(manager)
                                    }
                                }
                            }
                        }.getOrElse {
                            running = false
                            null
                        }
                    },
                ) { Text(if (running) "Выполняется…" else "Проверить") }
                if (running) OutlinedButton(onClick = { cancel() }) { Text("Отмена") }
            }
            report?.let { result ->
                result.steps.forEach { step ->
                    val label = when (step.outcome) {
                        ProbeOutcome.PASSED -> "Ответ получен"
                        ProbeOutcome.NOT_RUN -> "Не запускалось"
                        ProbeOutcome.FAILED -> failureTitle(step.failure)
                    }
                    DiagnosticLine(step.stage.name, label + (step.durationMillis?.let { " · $it мс" } ?: ""))
                }
                result.httpStatus?.let { DiagnosticLine("HTTP-статус", it.toString()) }
                OutlinedButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("ConnectX", result.redactedText()),
                    )
                }) { Text("Копировать обезличенный отчёт") }
            }
        }
    }
}

private fun failureTitle(failure: ProbeFailure?): String = when (failure) {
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
