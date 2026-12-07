package pl.luki.frankenflasher.powerinsight

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun tr(pl: String, en: String) = if (PiLocale.polish) pl else en

/** Karta "Bateria": szczegoly z wezlow sterownika Oplus i oficjalnego API (BatteryDetails), odswiezane co 2 s. */
@Composable
fun BatteryDetailsScreen(modifier: Modifier = Modifier) {
    var snap by remember { mutableStateOf<BatteryDetails.Snapshot?>(null) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    var showDiag by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            snap = withContext(Dispatchers.IO) { runCatching { BatteryDetails.read() }.getOrNull() }
            delay(2000)
        }
    }
    val s = snap
    if (s == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (s.sections.isEmpty()) item {
            Text(
                tr("Brak danych - węzły sterownika baterii są niedostępne. Zobacz Diagnostykę niżej.",
                    "No data - the battery driver nodes are not available. See Diagnostics below."),
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
        }
        items(s.sections, key = { it.title }) { sec -> Group(sec.title) { sec.rows.forEachIndexed { i, r -> if (i > 0) Divider(); ValueRow(r) } } }

        if (s.log.isNotEmpty()) item(key = "log") {
            Group(tr("Dziennik układu pomiarowego (${s.log.size})", "Fuel-gauge log (${s.log.size})"),
                onTitle = { showLog = !showLog }, hint = if (showLog) "▲" else "▼") {
                if (showLog) s.log.forEachIndexed { i, (k, v) ->
                    if (i > 0) Divider()
                    ValueRow(BatteryDetails.Row(k, v, ""), mono = true)
                } else Text(tr("battery_log_head / battery_log_content - dotknij, aby rozwinąć",
                    "battery_log_head / battery_log_content - tap to expand"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp))
            }
        }

        item(key = "diag") {
            Group(tr("Diagnostyka", "Diagnostics"), onTitle = { showDiag = !showDiag }, hint = if (showDiag) "▲" else "▼") {
                ValueRow(BatteryDetails.Row("OplusBatteryManager", s.api, ""))
                if (showDiag) {
                    s.roots.forEach { (p, ok) -> Divider(); ValueRow(BatteryDetails.Row(p, if (ok) "OK" else tr("brak lub brak dostępu", "missing or no access"), ""), mono = true) }
                    if (s.unreadable.isEmpty()) { Divider(); ValueRow(BatteryDetails.Row(tr("Nieczytelne węzły", "Unreadable nodes"), "0", "")) }
                    s.unreadable.forEach { (p, why) -> Divider(); ValueRow(BatteryDetails.Row(p, why, ""), mono = true) }
                } else {
                    Divider()
                    ValueRow(BatteryDetails.Row(tr("Nieczytelne węzły", "Unreadable nodes"), s.unreadable.size.toString(), ""))
                }
            }
        }
    }
}

@Composable
private fun Divider() = HorizontalDivider(color = MaterialTheme.colorScheme.surfaceContainerHighest)

@Composable
private fun Group(title: String, onTitle: (() -> Unit)? = null, hint: String? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().then(if (onTitle != null) Modifier.clickable(onClick = onTitle) else Modifier)
                .padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = PowerInsightType.groupHeader, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Surface(shape = PowerInsightShapes.group, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Column { content() }
        }
    }
}

@Composable
private fun ValueRow(r: BatteryDetails.Row, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(r.label, style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium)
            if (r.source.isNotEmpty()) Text(r.source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            r.value,
            style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(if (r.value.length > 24) 1f else 0.6f),
        )
    }
}
