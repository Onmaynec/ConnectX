package dev.connectx.app.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connectx.app.BuildConfig
import dev.connectx.app.UiSessionStore
import dev.connectx.app.journal.JournalEntry
import dev.connectx.app.journal.JournalFilter
import dev.connectx.app.journal.SessionJournal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun JournalToggle() {
    val context = LocalContext.current
    ToggleRow(
        title = "Журнал событий",
        subtitle = "До ${SessionJournal.CAPACITY} событий в памяти. Отключение очищает журнал. Сохраняется только положение переключателя.",
        checked = UiSessionStore.journal.enabled,
        onChecked = { UiSessionStore.configureJournal(context, it) },
    )
}

@Composable
internal fun LogsScreen() {
    val journal = UiSessionStore.journal
    var filter by rememberSaveable { mutableStateOf(JournalFilter.ALL) }
    val visible = journal.entries.filter(filter::matches)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle("События") }
        item { CxCard(contentPadding = 0.dp) { JournalToggle() } }
        if (journal.enabled) {
            item {
                SegmentedControl(
                    labels = JournalFilter.entries.map { it.title },
                    selected = filter.ordinal,
                    onSelect = { filter = JournalFilter.entries[it] },
                )
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Показано ${visible.size} из ${journal.entries.size}", color = CxColors.TextMuted, fontSize = 12.sp)
                    OutlinedButton(enabled = journal.entries.isNotEmpty(), onClick = journal::clear) {
                        Text("Очистить всё")
                    }
                }
            }
            if (visible.isEmpty()) {
                item {
                    EmptyState(
                        title = if (journal.entries.isEmpty()) "Событий пока нет" else "Нет совпадений",
                        subtitle = "Здесь появятся новые события подключения и проверок. Адреса и содержимое трафика в журнал не попадают.",
                    )
                }
            }
            items(visible, key = { it.sequence }) { entry -> JournalRow(entry) }
        }
    }
}

@Composable
private fun JournalRow(entry: JournalEntry) {
    val time = remember(entry) { SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(entry.timeMillis)) }
    val details = listOfNotNull(
        entry.mode?.let(::engineModeTitle),
        entry.stage?.name,
        entry.failure?.let(::failureTitle),
        entry.httpStatus?.let { "HTTP $it" },
        entry.durationMillis?.let { "$it мс" },
    )
    CxCard {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                entry.kind.title,
                color = if (entry.kind.isError) CxColors.Red else CxColors.Text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Text(time, color = CxColors.TextMuted, fontSize = 12.sp)
        }
        if (details.isNotEmpty()) Text(details.joinToString(" · "), color = CxColors.TextMuted, fontSize = 12.sp)
    }
}

@Composable
internal fun SettingsScreen(
    onDiagnostics: () -> Unit,
    openAbout: () -> Unit,
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ScreenTitle("Настройки") }
        item { CxCard(contentPadding = 0.dp) { JournalToggle() } }
        item {
            CxCard(contentPadding = 0.dp) {
                SettingRow("Уведомления", "Настройки Android") {
                    context.openSetting(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
                HorizontalDivider(color = CxColors.BorderSoft)
                SettingRow("Диагностика сети и движка", "Открыть", onDiagnostics)
                HorizontalDivider(color = CxColors.BorderSoft)
                SettingRow("О ConnectX", "v${BuildConfig.VERSION_NAME}", openAbout)
            }
        }
        item { ProjectLinks() }
    }
}

@Composable
internal fun ProjectLinks() {
    val context = LocalContext.current
    fun open(path: String) {
        context.openSetting(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Onmaynec/ConnectX$path")))
    }
    CxCard(contentPadding = 0.dp) {
        SettingRow("Обновления", "GitHub Releases") { open("/releases") }
        HorizontalDivider(color = CxColors.BorderSoft)
        SettingRow("Исходный код", "GitHub") { open("") }
        HorizontalDivider(color = CxColors.BorderSoft)
        SettingRow("Сообщить об ошибке", "Issues") { open("/issues") }
        HorizontalDivider(color = CxColors.BorderSoft)
        SettingRow("Сторонние компоненты", "Лицензии") { open("/blob/main/THIRD_PARTY_NOTICES.md") }
    }
}

private fun android.content.Context.openSetting(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(this, "Нет приложения для открытия ссылки или настройки", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "Android ограничил доступ", Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun SelectionScreen(
    title: String,
    description: String,
    items: List<SelectionItem>,
    selectedTitle: String,
    onSelect: (String) -> Unit,
    onBack: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { BackTitle(title, onBack) }
        item {
            PreviewNotice(
                "Выбор сохраняется только в UI текущего процесса и не выдаётся за работающую engine-функцию.",
            )
        }
        items(items, key = { it.title }) { item ->
            SelectionCard(
                item = item,
                selected = item.title == selectedTitle,
                onClick = { onSelect(item.title) },
            )
        }
        item {
            InfoBanner(
                title = "Как это работает",
                text = description,
            )
        }
    }
}
