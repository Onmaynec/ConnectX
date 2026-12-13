package dev.connectx.app.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connectx.core.model.ConnectionUiState
import dev.connectx.core.model.EngineMode
import dev.connectx.core.model.TrafficHistory
import dev.connectx.vpn.api.TunnelContract

@Composable
internal fun RoutesScreen(uiState: ConnectionUiState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle("Маршруты") }
        item {
            CxCard {
                Text("Локальный TUN", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                DiagnosticLine("Состояние", statusTitle(uiState))
                DiagnosticLine("Подсеть при запуске", "${TunnelContract.TEST_ROUTE}/${TunnelContract.TEST_ROUTE_PREFIX}")
                DiagnosticLine("Назначение", "Стенд TEST-NET")
            }
        }
        item {
            InfoBanner(
                title = "Трафик приложений",
                text = "ConnectX добавляет только указанный лабораторный маршрут. Обычный трафик идёт по маршрутам Android. Правила для отдельных приложений и доменов пока недоступны.",
            )
        }
        item {
            InfoBanner(
                title = "Прямая диагностика",
                text = "Проверка HTTPS запускается вручную без активной сессии ConnectX и использует текущую сеть Android.",
            )
        }
    }
}

@Composable
internal fun StatisticsScreen(uiState: ConnectionUiState, onClearTraffic: () -> Unit) {
    val history = uiState.traffic
    val total = history.uploadedBytes + history.downloadedBytes
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle("Статистика") }
        item {
            Text(
                "В памяти хранятся счётчики последних ${TrafficHistory.CAPACITY} проверок Lab. " +
                    "Трафик приложений и прямые проверки HTTPS сюда не входят.",
                color = CxColors.TextMuted, fontSize = 12.sp, lineHeight = 17.sp,
            )
        }
        item { TrafficChart(history) }
        if (history.samples.isEmpty()) return@LazyColumn
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard(
                    label = "Всего отправлено",
                    value = history.uploadedBytes.formatBytesOrDash(),
                    arrow = "↑",
                    modifier = Modifier.weight(1f),
                )
                MetricCard(
                    label = "Всего получено",
                    value = history.downloadedBytes.formatBytesOrDash(),
                    arrow = "↓",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (total > 0) {
            item {
                CxCard {
                    Text("Доля байтов по режимам", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    history.bytesByMode.entries.sortedByDescending { it.value }.forEach { (mode, bytes) ->
                        val fraction = bytes.toFloat() / total
                        val label = when (mode) {
                            EngineMode.NATIVE_TCP_PROBE -> "TCP"
                            EngineMode.NATIVE_UDP_PROBE -> "UDP"
                            EngineMode.NATIVE_DNS_PROBE -> "DNS"
                            EngineMode.NATIVE_TLS_SPLIT_PROBE -> "TLS"
                            EngineMode.NATIVE_STRATEGY_EVALUATION -> "A/B/A"
                            else -> engineModeTitle(mode)
                        }
                        TrafficShareBar(label, fraction, "${(fraction * 100 + 0.5f).toInt()} %")
                    }
                }
            }
        }
        item {
            CxCard {
                Text("Сначала новые · ${history.samples.size}", color = CxColors.Text, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                history.samples.asReversed().forEach { sample ->
                    val latency = sample.latencyMillis?.let { " · $it мс" }.orEmpty()
                    DiagnosticLine(
                        engineModeTitle(sample.mode),
                        "↑ ${sample.uploadedBytes} Б   ↓ ${sample.downloadedBytes} Б$latency",
                    )
                }
                TextButton(onClick = onClearTraffic) {
                    Text("Очистить график и сводку", color = CxColors.Purple)
                }
            }
        }
    }
}
