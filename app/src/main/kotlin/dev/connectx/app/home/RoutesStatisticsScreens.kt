package dev.connectx.app.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connectx.core.model.ConnectionUiState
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
internal fun StatisticsScreen(uiState: ConnectionUiState) {
    val uploadedBytes = uiState.latestUploadedBytes()
    val downloadedBytes = uiState.latestDownloadedBytes()
    val latency = uiState.latestLatencyMillis()
    val connections = uiState.latestConnectionCount()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle("Статистика") }
        item {
            PreviewNotice(
                "Показаны только реальные данные последней локальной Lab-проверки. Статистика обычного трафика пока не собирается.",
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard(
                    label = "Отправлено",
                    value = uploadedBytes.formatBytesOrDash(),
                    arrow = "↑",
                    modifier = Modifier.weight(1f),
                )
                MetricCard(
                    label = "Получено",
                    value = downloadedBytes.formatBytesOrDash(),
                    arrow = "↓",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            TrafficChart(
                hasTelemetry = uploadedBytes != null || downloadedBytes != null,
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallStat(
                    title = "Lab-соединения",
                    value = connections?.toString() ?: "—",
                    modifier = Modifier.weight(1f),
                )
                SmallStat(
                    title = "Стратегия",
                    value = uiState.strategyProbe.segments?.let { "$it writes" } ?: "—",
                    modifier = Modifier.weight(1f),
                )
                SmallStat(
                    title = "Задержка",
                    value = latency?.let { "$it ms" } ?: "—",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            CxCard {
                Text(
                    text = "Протоколы",
                    color = CxColors.Text,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(10.dp))
                ProtocolBar("TLS", 0f, "—")
                ProtocolBar("HTTP/2", 0f, "—")
                ProtocolBar("QUIC", 0f, "—")
                ProtocolBar("Другие", 0f, "—")
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Распределение протоколов появится только после подключения безопасной metadata telemetry без содержимого пакетов.",
                    color = CxColors.TextMuted,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                )
            }
        }
    }
}
