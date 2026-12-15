@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package pl.luki.frankenflasher.perf

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.luki.frankenflasher.powerinsight.PiIcons
import pl.luki.frankenflasher.powerinsight.PiLocale
import pl.luki.frankenflasher.powerinsight.PowerInsightAppTheme
import pl.luki.frankenflasher.powerinsight.PowerInsightService
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Wydajnosc tego telefonu (miks Franken): optymalizacja aplikacji, limity CPU/GPU, aplikacje w tle - jak w AxionOS
 * (AxionParts), ale bez frameworku AxionOS, takze na miksach z ColorOS. Mechanizmy w [Perf].
 */
class PerfActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        val lang = PiLocale.lang(newBase)
        PiLocale.locale = PiLocale.localeFor(lang, newBase)
        super.attachBaseContext(PiLocale.wrap(newBase, lang))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        PiLocale.syncI18n(this)
        // zamrazanie i dlugie operacje dzialaja w procesie uslugi PowerInsight
        PowerInsightService.ensure(this, "Wydajnosc")
        setContent { PowerInsightAppTheme { PerfRoot(onExit = { finish() }) } }
    }
}

private fun t(pl: String, en: String) = if (PiLocale.polish) pl else en

private enum class Page { Home, Dexopt, Kernel, Stats, Bg, Apps, Integrity }

@Composable
private fun PerfRoot(onExit: () -> Unit) {
    val ctx = LocalContext.current
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    val avail = remember { Perf.available(ctx) }
    BackHandler(page != Page.Home) { page = Page.Home }
    val title = when (page) {
        Page.Home -> t("Wydajność", "Performance")
        Page.Dexopt -> t("Optymalizacja aplikacji", "App optimisation")
        Page.Kernel -> t("Limity CPU i GPU", "CPU and GPU limits")
        Page.Stats -> t("Czas w częstotliwościach", "Time in frequencies")
        Page.Bg -> t("Aplikacje w tle", "Background apps")
        Page.Apps -> t("Odinstaluj aplikacje", "Uninstall apps")
        Page.Integrity -> t("Integralność Play (root)", "Play Integrity (root)")
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(title) }, navigationIcon = {
            IconButton(onClick = { if (page == Page.Home) onExit() else page = Page.Home }) { Icon(PiIcons.ArrowBack, null) }
        })
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (page) {
                Page.Home -> Home(avail) { page = it }
                Page.Dexopt -> DexoptScreen(avail)
                Page.Kernel -> KernelScreen(avail)
                Page.Stats -> StatsScreen()
                Page.Bg -> BgScreen(avail)
                Page.Apps -> AppsScreen()
                Page.Integrity -> IntegrityScreen()
            }
        }
    }
}

@Composable
private fun Note(text: String, warn: Boolean = false) {
    Surface(color = if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium,
            color = if (warn) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val unavailableText get() = t(
    "Działa w miksie Franken 2.9.8+ z wbudowanym Franken Flasherem (product/etc/franken.prop: perf=1). Zbuduj miks ponownie tą wersją.",
    "Works in a Franken 2.9.8+ mix with the embedded Franken Flasher (product/etc/franken.prop: perf=1). Rebuild the mix with this version.")

@Composable
private fun Home(avail: Boolean, open: (Page) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!avail) item { Note(unavailableText, warn = true) }
        item { Tile(PiIcons.Speed, t("Optymalizacja aplikacji", "App optimisation"), t("Kompilacja ODEX - szybsze uruchamianie aplikacji", "ODEX compilation - faster app launch")) { open(Page.Dexopt) } }
        item { Tile(PiIcons.FlashOn, t("Limity CPU i GPU", "CPU and GPU limits"), t("Minimalne i maksymalne zegary, governor", "Minimum and maximum clocks, governor")) { open(Page.Kernel) } }
        item { Tile(PiIcons.Assessment, t("Czas w częstotliwościach", "Time in frequencies"), t("Ile CPU i GPU pracowały na każdym zegarze", "How long CPU and GPU ran at each clock")) { open(Page.Stats) } }
        item { Tile(PiIcons.Apps, t("Aplikacje w tle", "Background apps"), t("Autostart, aktywność w tle, zamrażanie", "Autostart, background activity, freezing")) { open(Page.Bg) } }
        item { Tile(PiIcons.Close, t("Odinstaluj aplikacje", "Uninstall apps"), t("Także systemowe, z przywracaniem - bez roota, jak ADB", "System ones too, with restore - no root, like ADB")) { open(Page.Apps) } }
        item { Tile(PiIcons.Security, t("Integralność Play (root)", "Play Integrity (root)"), t("Twój keybox.xml i pif.json dla TrickyStore i modułu PIF", "Your keybox.xml and pif.json for TrickyStore and the PIF module")) { open(Page.Integrity) } }
    }
}

@Composable
private fun Tile(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick), shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(icon, null, Modifier.padding(12.dp).size(28.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(PiIcons.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ------------------------------------------------------------------------------------------- integralnosc Play (root)

@Composable
private fun IntegrityScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var st by remember { mutableStateOf<Integrity.Status?>(null) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }   // tekst, blad
    var plan by remember { mutableStateOf<Integrity.Plan?>(null) }
    fun load() = scope.launch { busy = true; st = withContext(Dispatchers.IO) { Integrity.status() }; busy = false }
    LaunchedEffect(Unit) { load() }
    fun picked(keybox: Boolean): (android.net.Uri?) -> Unit = { uri ->
        if (uri != null) scope.launch {
            busy = true; msg = null
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = Integrity.read(ctx, uri)
                    val s = st ?: Integrity.status()
                    if (keybox) Integrity.keyboxPlan(bytes, s) else Integrity.pifPlan(bytes, s)
                }
            }
            busy = false
            r.onSuccess { plan = it }.onFailure { msg = (it.message ?: it.toString()) to true }
        }
    }
    val kbPick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), picked(true))
    val pifPick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), picked(false))
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Note(t("Wymaga roota (APatch / Magisk / KernelSU) oraz modułów: TrickyStore albo TEESimulator (keybox) i Play Integrity Fork albo PIF Inject (pif.json). " +
            "Pliki podajesz sam - aplikacja ich nie pobiera, tylko sprawdza i kładzie tam, gdzie czytają je moduły. Przed każdą podmianą zostaje kopia poprzedniego pliku.",
            "Needs root (APatch / Magisk / KernelSU) and modules: TrickyStore or TEESimulator (keybox) and Play Integrity Fork or PIF Inject (pif.json). " +
            "You provide the files - the app does not download them, it only checks them and puts them where the modules read them. Every replaced file is backed up first.")) }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        msg?.let { (m, err) -> item { Note(m, warn = err) } }
        val s = st
        if (s != null && !s.root) item { Note(s.rootMsg, warn = true) }
        if (s != null && s.root) {
            item {
                Group("TrickyStore", if (s.tsDir) s.tsModules.joinToString().ifBlank { "/data/adb/tricky_store" } else t("brak", "missing")) {
                    if (!s.tsDir) Text(t("Brak /data/adb/tricky_store - zainstaluj TrickyStore albo TEESimulator i uruchom telefon ponownie.",
                        "No /data/adb/tricky_store - install TrickyStore or TEESimulator and reboot."), style = MaterialTheme.typography.bodyMedium)
                    else {
                        Text(s.keybox?.summary() ?: s.keyboxErr?.let { t("obecny keybox: $it", "current keybox: $it") } ?: t("brak keybox.xml", "no keybox.xml"),
                            style = MaterialTheme.typography.bodyMedium)
                        val miss = IntegrityFiles.missingTargets(s.target)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            IntegrityFiles.GMS_TARGETS.forEach { pk -> Chip(pk.substringAfterLast('.') + if (pk in miss) " ✗" else " ✓", pk !in miss) }
                        }
                        if (miss.isNotEmpty()) Text(t("target.txt bez ${miss.joinToString()} - dopiszę przy wgrywaniu keyboxa", "target.txt lacks ${miss.joinToString()} - added when writing a keybox"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { kbPick.launch(arrayOf("*/*")) }, enabled = !busy && s.tsDir, modifier = Modifier.fillMaxWidth()) { Text(t("Wgraj keybox.xml", "Write keybox.xml")) }
                }
            }
            item {
                Group(t("Moduł PIF", "PIF module"), if (s.pif.disabled) t("wyłączony", "disabled") else "") {
                    Text(s.pif.label, style = MaterialTheme.typography.bodyMedium)
                    s.pif.fingerprints.forEach { (f, fp) -> Text("${f.substringAfterLast('/')}: $fp", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { pifPick.launch(arrayOf("*/*")) }, enabled = !busy && s.pif.kind != Integrity.PifKind.NONE, modifier = Modifier.fillMaxWidth()) {
                        Text(t("Wgraj pif.json", "Write pif.json"))
                    }
                }
            }
            item { OutlinedButton(onClick = { load() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(t("Odśwież stan", "Refresh status")) } }
        }
    }
    plan?.let { p ->
        AlertDialog(onDismissRequest = { plan = null }, title = { Text(p.title) },
            text = { Text(p.steps.joinToString("\n") { if (it.startsWith("  ")) it else "• $it" }, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = {
                    plan = null
                    scope.launch {
                        busy = true
                        val (ok, out) = withContext(Dispatchers.IO) { Integrity.run(p) }
                        msg = out to !ok
                        busy = false
                        load()
                    }
                }) { Text(t("Wgraj", "Write")) }
            },
            dismissButton = { TextButton(onClick = { plan = null }) { Text(t("Anuluj", "Cancel")) } })
    }
}

// ------------------------------------------------------------------------------------------- czas w czestotliwosciach

private fun dur(ms: Long): String {
    val m = ms / 60_000
    return when {
        m >= 60 -> "${m / 60} h ${m % 60} min"
        m >= 1 -> "$m min"
        else -> "${ms / 1000} s"
    }
}

@Composable
private fun StatsScreen() {
    val ctx = LocalContext.current
    var cpu by remember { mutableStateOf<List<Perf.Residency>>(emptyList()) }
    var gpu by remember { mutableStateOf<Perf.Residency?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf(Perf.residencyBase(ctx)) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            val r = withContext(Dispatchers.IO) { Perf.cpuResidency() to Perf.gpuResidency() }
            cpu = r.first; gpu = r.second; loaded = true
            delay(5000)
        }
    }
    val all = cpu.map { Perf.minus(it, base) } + listOfNotNull(gpu?.let { Perf.minus(it, base) })
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            val since = base?.let { java.text.SimpleDateFormat("d.MM HH:mm", PiLocale.locale).format(java.util.Date(it.since)) }
            Note(if (since != null) t("Od wyzerowania: $since. Głęboki sen telefonu nie jest liczony.", "Since reset: $since. Phone deep sleep is not counted.")
                else t("Od uruchomienia telefonu. Głęboki sen telefonu nie jest liczony.", "Since the phone booted. Phone deep sleep is not counted."))
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = {
                    val raw = cpu + listOfNotNull(gpu)
                    Perf.residencyReset(ctx, raw); base = Perf.residencyBase(ctx)
                }, enabled = cpu.isNotEmpty() || gpu != null, modifier = Modifier.weight(1f)) { Text(t("Zeruj teraz", "Reset now")) }
                OutlinedButton(onClick = { Perf.residencyReset(ctx, null); base = null }, enabled = base != null, modifier = Modifier.weight(1f)) {
                    Text(t("Od uruchomienia", "Since boot"))
                }
            }
        }
        item { SwitchRow(t("Pokaż też nieużywane zegary", "Also show unused clocks"), null, showAll, true) { showAll = it } }
        if (loaded && all.isEmpty()) item {
            Note(t("Brak statystyk - jądro nie udostępnia cpufreq stats ani devfreq trans_stat albo SELinux blokuje odczyt.",
                "No statistics - the kernel exposes no cpufreq stats or devfreq trans_stat, or SELinux blocks reading."), warn = true)
        }
        all.forEach { r ->
            item(key = r.key) {
                val title = if (r.key == "gpu") "GPU" else t("Rdzenie ${r.name}", "Cores ${r.name}")
                Group(title, t("średnio ${r.avg} MHz", "avg ${r.avg} MHz")) {
                    val total = r.total
                    val rows = if (showAll) r.rows else r.rows.filter { total > 0 && it.second * 1000 / total >= 1 }
                    rows.asReversed().forEach { (f, ms) ->
                        val frac = if (total > 0) ms.toFloat() / total else 0f
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("$f", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(52.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            Spacer(Modifier.width(10.dp))
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.weight(1f).height(8.dp),
                                drawStopIndicator = {}, gapSize = 0.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("%.1f%%".format(PiLocale.locale, frac * 100), style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(48.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.End)
                            Text(dur(ms), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(78.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                        }
                    }
                    Text(t("MHz · razem ${dur(total)} · ${r.source}", "MHz · total ${dur(total)} · ${r.source}"),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        if (all.isNotEmpty()) item {
            Note(t("CPU: czas, w którym klaster miał ustawiony dany zegar, razem z chwilami bezczynności rdzeni. " +
                    "GPU (devfreq): czas na każdym zegarze, także w spoczynku; gpu_clock_stats liczy tylko czas pracy.",
                "CPU: time the cluster was set to each clock, including core idle moments. " +
                    "GPU (devfreq): time at each clock, including idle; gpu_clock_stats counts busy time only."))
        }
    }
}

// ------------------------------------------------------------------------------------------- optymalizacja aplikacji

@Composable
private fun DexoptScreen(avail: Boolean) {
    val ctx = LocalContext.current
    var mode by rememberSaveable { mutableStateOf("speed-profile") }
    var apps by remember { mutableStateOf<List<Perf.App>?>(null) }
    var status by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sys by rememberSaveable { mutableStateOf(false) }
    val st by Perf.dex.collectAsStateWithLifecycle()
    LaunchedEffect(sys) { apps = null; apps = withContext(Dispatchers.IO) { Perf.optimisableApps(ctx, sys) } }
    LaunchedEffect(st.done / 5, st.finishedAt) { status = withContext(Dispatchers.IO) { Perf.dexoptStatus() } }
    val list = apps
    val need = list?.filter { !Perf.isGood(status[it.pkg], mode) }.orEmpty()
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!avail) item { Note(unavailableText, warn = true) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Stat(t("Do optymalizacji", "To optimise"), if (list == null) "…" else need.size.toString(), Modifier.weight(1f))
                Stat(t("Wszystkich", "Total"), list?.size?.toString() ?: "…", Modifier.weight(1f))
            }
        }
        item {
            SwitchRow(t("Pokaż aplikacje systemowe", "Show system apps"),
                t("Wbudowane w obrazy - zwykle skompilowane już przy budowie ROM-u", "Built into the images - usually compiled when the ROM was built"),
                sys, !st.running) { sys = it }
        }
        if (list != null && status.isEmpty()) item {
            Note(t("Nie odczytano stanu kompilacji (dumpsys package dexopt) - lista pokazuje wszystkie aplikacje.",
                "Compilation state not read (dumpsys package dexopt) - the list shows all apps."))
        }
        item {
            Column {
                ModeRow(mode == "speed-profile", t("Szybki (speed-profile)", "Quick (speed-profile)"),
                    t("Często używany kod, mało miejsca - to samo robi system w nocy", "Frequently used code, little space - the system does this at night")) { mode = "speed-profile" }
                ModeRow(mode == "speed", t("Pełny (speed)", "Full (speed)"),
                    t("Cała aplikacja - najszybsze uruchamianie, więcej miejsca i czasu", "Whole app - fastest launch, more space and time")) { mode = "speed" }
            }
        }
        item {
            if (st.running) OutlinedButton(onClick = { Perf.stopDexopt() }, Modifier.fillMaxWidth()) { Text(t("Zatrzymaj", "Stop")) }
            else Button(onClick = { Perf.startDexopt(need.map { it.pkg }, mode) }, Modifier.fillMaxWidth(), enabled = avail && need.isNotEmpty()) {
                Text(if (need.isEmpty() && list != null) t("Wszystko zoptymalizowane", "All optimised") else t("Optymalizuj teraz (${need.size})", "Optimise now (${need.size})"))
            }
        }
        if (st.running || st.finishedAt > 0) item {
            Column {
                if (st.running) {
                    Text("${st.done + 1} / ${st.total} · ${st.current}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { if (st.total == 0) 0f else st.done / st.total.toFloat() }, Modifier.fillMaxWidth())
                } else Text(t("Gotowe: ${st.done - st.failed} z ${st.total}", "Done: ${st.done - st.failed} of ${st.total}") +
                    (if (st.failed > 0) t(", błędy: ${st.failed} (${st.last})", ", errors: ${st.failed} (${st.last})") else ""),
                    style = MaterialTheme.typography.bodySmall, color = if (st.failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                // speed-profile kompiluje tylko kod z profilu uzycia - aplikacja bez profilu (rzadko otwierana) zostaje "verify"
                val same = need.count { it.pkg in Perf.lastPkgs }
                if (!st.running && mode == "speed-profile" && same > 0) Text(
                    t("Bez zmian: $same - te aplikacje nie mają jeszcze profilu użycia (rzadko otwierane), więc tryb Szybki zostawia verify. Otwórz je kilka razy albo wybierz Pełny (speed).",
                        "Unchanged: $same - these apps have no usage profile yet (rarely opened), so Quick mode leaves verify. Open them a few times or choose Full (speed)."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (list == null) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        else items(list.sortedBy { Perf.isGood(status[it.pkg], mode) }, key = { it.pkg }) { a ->
            val s = status[a.pkg]
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(a.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Chip(s ?: "?", Perf.isGood(s, mode))
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(16.dp), modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontSize = 26.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun Chip(text: String, good: Boolean) {
    Surface(color = if (good) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(8.dp)) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall,
            color = if (good) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onTertiaryContainer)
    }
}

@Composable
private fun ModeRow(selected: Boolean, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ------------------------------------------------------------------------------------------- limity CPU i GPU

private class Lim(val min: Int, val max: Int, val gov: String)

@Composable
private fun KernelScreen(avail: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var clusters by remember { mutableStateOf<List<Perf.Cluster>?>(null) }
    var gpu by remember { mutableStateOf<Perf.Gpu?>(null) }
    val lim = remember { mutableStateMapOf<Int, Lim>() }   // indeksy w tablicy czestotliwosci
    var gMin by remember { mutableIntStateOf(0) }
    var gMax by remember { mutableIntStateOf(0) }
    val cur = remember { mutableStateMapOf<Int, Int>() }
    var gCur by remember { mutableIntStateOf(0) }
    var restore by remember { mutableStateOf(Perf.prefs(ctx).getBoolean("restore_boot", false)) }
    val hist = remember { mutableStateMapOf<String, List<Float>>() }
    var cores by remember { mutableStateOf<List<Pair<Int, Int>>>(emptyList()) }
    var overlay by remember { mutableStateOf(FreqOverlay.on) }
    var overlayAsk by remember { mutableStateOf(false) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    // po powrocie z ustawien zgody na okienko - wlacz je, jesli zgoda jest
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && overlayAsk && FreqOverlay.allowed(ctx)) {
                overlayAsk = false; FreqOverlay.setOn(ctx, true); overlay = FreqOverlay.on
            }
        }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun idx(l: List<Int>, v: Int) = l.indices.minByOrNull { abs(l[it] - v) } ?: 0
    suspend fun load() {
        val c = withContext(Dispatchers.IO) { Perf.clusters() }
        val g = withContext(Dispatchers.IO) { Perf.gpu() }
        val p = Perf.prefs(ctx)
        val e = p.edit()
        c.forEach { k -> if (!p.contains("def_gov${k.policy}") && k.gov.isNotEmpty()) e.putString("def_gov${k.policy}", k.gov) }
        e.apply()
        // suwaki: zapisane limity albo pelny zakres - nie obecne wartosci systemu (ColorOS obniza maksimum np. przy niskiej
        // baterii; "Zastosuj" utrwalaloby to ograniczenie, RMX8899 2026-12-06: 2265/1651 MHz przy 16 %)
        lim.clear()
        c.forEach { k ->
            lim[k.policy] = Lim(idx(k.freqs, p.getString("p${k.policy}_min", null)?.toIntOrNull() ?: k.freqs.first()),
                idx(k.freqs, p.getString("p${k.policy}_max", null)?.toIntOrNull() ?: k.freqs.last()),
                p.getString("p${k.policy}_gov", null) ?: k.gov)
        }
        if (g != null) {
            gMin = idx(g.freqs, p.getString("gpu_min", null)?.toIntOrNull() ?: g.freqs.first())
            gMax = idx(g.freqs, p.getString("gpu_max", null)?.toIntOrNull() ?: g.freqs.last())
        }
        clusters = c; gpu = g
    }
    LaunchedEffect(Unit) {
        load()
        while (true) {
            withContext(Dispatchers.IO) {
                clusters?.forEach { cur[it.policy] = Perf.curFreq(it.policy) }
                gCur = Perf.gpuCur()
                cores = Perf.coreFreqs()
            }
            // wykres: ostatnia minuta, zegar jako % maksimum danego klastra / GPU
            clusters?.forEach { k -> hist["c${k.policy}"] = ((hist["c${k.policy}"] ?: emptyList()) + (cur[k.policy] ?: 0) / k.freqs.last().toFloat()).takeLast(60) }
            gpu?.let { g -> if (gCur > 0) hist["gpu"] = ((hist["gpu"] ?: emptyList()) + gCur / g.freqs.last().toFloat()).takeLast(60) }
            delay(1000)
        }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t("Pływające okienko z zegarami", "Floating clock window"), style = MaterialTheme.typography.bodyLarge)
                    Text(t("CPU, GPU i temperatura nad innymi aplikacjami (np. w grach); przesuń palcem", "CPU, GPU and temperature over other apps (e.g. games); drag to move"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(overlay, { on ->
                    if (on && !FreqOverlay.allowed(ctx)) {
                        overlayAsk = true
                        try {
                            ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:${ctx.packageName}")))
                        } catch (_: Exception) {}
                    } else { FreqOverlay.setOn(ctx, on); overlay = FreqOverlay.on }
                })
            }
        }
        if (!avail) item { Note(unavailableText, warn = true) }
        val cl = clusters
        if (cl == null) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        else {
            if (cl.isEmpty()) item { Note(t("Brak odczytu cpufreq (/sys/devices/system/cpu/cpufreq).", "cpufreq not readable (/sys/devices/system/cpu/cpufreq)."), warn = true) }
            items(cl, key = { it.policy }) { k ->
                val l = lim[k.policy] ?: return@items
                Group(t("Rdzenie ${k.cpus}", "Cores ${k.cpus}"), t("teraz ${(cur[k.policy] ?: k.cur) / 1000} MHz", "now ${(cur[k.policy] ?: k.cur) / 1000} MHz")) {
                    SysLine(k.min / 1000, k.max / 1000, k.freqs.first() / 1000, k.freqs.last() / 1000)
                    FreqSlider("min", k.freqs.map { it / 1000 }, l.min) { v -> lim[k.policy] = Lim(v, maxOf(v, l.max), l.gov) }
                    FreqSlider("max", k.freqs.map { it / 1000 }, l.max) { v -> lim[k.policy] = Lim(minOf(v, l.min), v, l.gov) }
                    if (k.govs.isNotEmpty()) GovRow(l.gov, k.govs) { g -> lim[k.policy] = Lim(l.min, l.max, g) }
                }
            }
            gpu?.let { g ->
                item {
                    Group("GPU", t("teraz $gCur MHz", "now $gCur MHz")) {
                        SysLine(g.min, g.max, g.freqs.first(), g.freqs.last())
                        FreqSlider("min", g.freqs, gMin) { v -> gMin = v; if (gMax < v) gMax = v }
                        FreqSlider("max", g.freqs, gMax) { v -> gMax = v; if (gMin > v) gMin = v }
                    }
                }
            }
            item {
                val colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.secondary)
                val series = cl.mapIndexed { i, k -> Series(t("Rdzenie ${k.cpus}", "Cores ${k.cpus}"), hist["c${k.policy}"].orEmpty(), "${(cur[k.policy] ?: 0) / 1000} MHz", colors[i % colors.size]) } +
                    listOfNotNull(gpu?.let { Series("GPU", hist["gpu"].orEmpty(), "$gCur MHz", colors[cl.size % colors.size]) })
                Group(t("Ostatnia minuta", "Last minute"), t("% maksimum", "% of max")) { LiveChart(series) }
            }
            if (cores.isNotEmpty()) item {
                Group(t("Rdzenie", "Cores"), t("MHz, wspólny zegar w klastrze", "MHz, shared clock per cluster")) {
                    cores.chunked(4).forEach { row ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { (n, mhz) ->
                                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(10.dp), modifier = Modifier.weight(1f)) {
                                    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("cpu$n", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(if (mhz > 0) "$mhz" else t("wył.", "off"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            item {
                Note(t("Governor: ColorOS i AxionOS są strojone pod walt - inny może popsuć płynność i czas pracy. " +
                    "Usługa wydajności systemu może przy grach i nagrzaniu nadpisać maksimum - po zastosowaniu sprawdź odczyt.",
                    "Governor: ColorOS and AxionOS are tuned for walt - another one can hurt smoothness and battery life. " +
                    "The system performance service may override the maximum in games or when hot - check the read-back after applying."))
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("Przywracaj po restarcie", "Restore after reboot"), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(restore, { restore = it; Perf.prefs(ctx).edit().putBoolean("restore_boot", it).apply() })
                }
            }
            msg?.let { (m, ok) -> item { Text(m, style = MaterialTheme.typography.bodySmall, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) } }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(enabled = avail && !busy, modifier = Modifier.weight(1f), onClick = {
                        busy = true
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { Perf.restoreDefaults(ctx).also { Thread.sleep(700) } }
                            load()
                            msg = (if (r.ok) t("Przywrócono domyślne", "Defaults restored") else t("Błąd: ${r.msg}", "Error: ${r.msg}")) to r.ok
                            busy = false
                        }
                    }) { Text(t("Przywróć domyślne", "Restore defaults")) }
                    Button(enabled = avail && !busy, modifier = Modifier.weight(1f), onClick = {
                        busy = true
                        scope.launch {
                            val e = Perf.prefs(ctx).edit()
                            cl.forEach { k ->
                                lim[k.policy]?.let { l ->
                                    e.putString("p${k.policy}_min", k.freqs[l.min].toString())
                                    e.putString("p${k.policy}_max", k.freqs[l.max].toString())
                                    if (l.gov.isNotEmpty()) e.putString("p${k.policy}_gov", l.gov)
                                }
                            }
                            gpu?.let { g -> e.putString("gpu_min", g.freqs[gMin].toString()); e.putString("gpu_max", g.freqs[gMax].toString()) }
                            e.commit()
                            val r = withContext(Dispatchers.IO) { Perf.applyLimits(ctx).also { Thread.sleep(700) } }
                            val now = withContext(Dispatchers.IO) { Perf.clusters() to Perf.gpu() }
                            clusters = now.first; now.second?.let { gpu = it }
                            // odczyt = najnizszy ze wszystkich sufitow (Twoj, ColorOS, termika): wyzszy od ustawionego = zapis nie doszedl,
                            // nizszy = system ma teraz wlasny, nizszy sufit (Twoj limit nadal obowiazuje jako gorna granica)
                            val want = cl.mapNotNull { k -> lim[k.policy]?.let { k.policy to k.freqs[it.max] } }.toMap()
                            val notSet = now.first.filter { c -> want[c.policy]?.let { c.max > it } == true }
                            val capped = now.first.filter { c -> want[c.policy]?.let { c.max < it } == true }
                            val gWant = Perf.prefs(ctx).getString("gpu_max", null)?.toIntOrNull()
                            val gNotSet = gWant != null && (now.second?.max ?: 0) > gWant
                            val gCapped = gWant != null && now.second != null && now.second!!.max < gWant
                            val read = now.first.joinToString(" · ") { "${it.cpus}: ${it.min / 1000}-${it.max / 1000} MHz ${it.gov}" } +
                                (now.second?.let { " · GPU ${it.min}-${it.max} MHz" } ?: "")
                            msg = when {
                                !r.ok -> t("Błąd: ${r.msg}", "Error: ${r.msg}") to false
                                notSet.isNotEmpty() || gNotSet -> read + t(
                                    "\nLimit się nie zapisał (odczyt wyższy niż ustawiony): " +
                                        (notSet.map { "rdzenie ${it.cpus}" } + if (gNotSet) listOf("GPU") else emptyList()).joinToString(", "),
                                    "\nLimit was not written (reading above the set value): " +
                                        (notSet.map { "cores ${it.cpus}" } + if (gNotSet) listOf("GPU") else emptyList()).joinToString(", ")) to false
                                capped.isNotEmpty() || gCapped -> read + t(
                                    "\nUstawione. ColorOS ma teraz własny, niższy sufit: " +
                                        (capped.map { "rdzenie ${it.cpus} ${it.max / 1000} zamiast ${want[it.policy]!! / 1000} MHz" } +
                                            if (gCapped) listOf("GPU ${now.second!!.max} zamiast $gWant MHz") else emptyList()).joinToString(", ") +
                                        ". Twój limit działa jako górna granica - obniżyć można zawsze, podnieść ponad sufit systemu nie.",
                                    "\nApplied. ColorOS currently has its own lower ceiling: " +
                                        (capped.map { "cores ${it.cpus} ${it.max / 1000} instead of ${want[it.policy]!! / 1000} MHz" } +
                                            if (gCapped) listOf("GPU ${now.second!!.max} instead of $gWant MHz") else emptyList()).joinToString(", ") +
                                        ". Your limit still works as an upper bound - you can always go lower, not above the system ceiling.") to true
                                else -> read to true
                            }
                            busy = false
                        }
                    }) { Text(t("Zastosuj", "Apply")) }
                }
            }
        }
    }
}

private class Series(val name: String, val points: List<Float>, val value: String, val color: androidx.compose.ui.graphics.Color)

/** Przebieg zegarow (0-100 % maksimum) z ostatnich 60 s. */
@Composable
private fun LiveChart(series: List<Series>) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(150.dp).padding(vertical = 6.dp)) {
        val w = size.width; val hgt = size.height
        for (i in 0..4) {
            val y = hgt * i / 4f
            drawLine(grid, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(w, y), strokeWidth = 1f)
        }
        val step = w / 59f
        for (s in series) {
            if (s.points.size < 2) continue
            val path = androidx.compose.ui.graphics.Path()
            val start = 60 - s.points.size
            s.points.forEachIndexed { i, v ->
                val x = (start + i) * step
                val y = hgt * (1f - v.coerceIn(0f, 1f))
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, s.color, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
        }
    }
    series.forEach { s ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 1.dp)) {
            Surface(color = s.color, shape = RoundedCornerShape(3.dp), modifier = Modifier.size(10.dp)) {}
            Spacer(Modifier.width(8.dp))
            Text(s.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Text(s.value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Zakres ustawiony teraz w systemie (moze byc obnizony przez ColorOS), gdy rozny od pelnego. */
@Composable
private fun SysLine(min: Int, max: Int, hwMin: Int, hwMax: Int) {
    if (min == hwMin && max == hwMax) return
    Text(t("teraz w systemie: $min-$max MHz (pełny zakres $hwMin-$hwMax)", "system now: $min-$max MHz (full range $hwMin-$hwMax)"),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Group(title: String, right: String, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(right, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

@Composable
private fun FreqSlider(label: String, freqsMhz: List<Int>, index: Int, onChange: (Int) -> Unit) {
    val n = freqsMhz.size
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(36.dp), style = MaterialTheme.typography.bodyMedium)
        Slider(value = index.toFloat(), onValueChange = { onChange(it.roundToInt().coerceIn(0, n - 1)) },
            valueRange = 0f..maxOf(1, n - 1).toFloat(), steps = maxOf(0, n - 2), modifier = Modifier.weight(1f))
        Text("${freqsMhz.getOrElse(index) { 0 }} MHz", Modifier.width(84.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun GovRow(gov: String, govs: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Governor", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton(onClick = { open = true }) { Text(gov.ifEmpty { "?" }) }
            DropdownMenu(open, { open = false }) {
                govs.forEach { g -> DropdownMenuItem(text = { Text(g) }, onClick = { open = false; onPick(g) }) }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------- aplikacje w tle

@Composable
private fun BgScreen(avail: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<Perf.BgApp>?>(null) }
    val over = remember { mutableStateMapOf<String, Perf.BgApp>() }
    var query by rememberSaveable { mutableStateOf("") }
    var minutes by remember { mutableIntStateOf(Perf.freezeMinutes(ctx)) }
    var err by remember { mutableStateOf<String?>(null) }
    // blad przy konkretnej aplikacji - widoczny przy przelaczniku, takze po przewinieciu listy
    val cardErr = remember { mutableStateMapOf<String, String>() }
    var sys by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(sys) { apps = null; apps = withContext(Dispatchers.IO) { Perf.bgApps(ctx, sys) } }

    fun refresh(p: String) = scope.launch {
        val pm = ctx.packageManager
        val a = (over[p] ?: apps?.firstOrNull { it.pkg == p }) ?: return@launch
        val n = withContext(Dispatchers.IO) {
            val r = Perf.bootReceivers(pm, p)
            Perf.BgApp(p, a.label, r, r.isNotEmpty() && Perf.autostartOn(pm, r), Perf.bgAllowed(ctx, p), p in Perf.freezeSet(ctx))
        }
        over[p] = n
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!avail) item { Note(unavailableText, warn = true) }
        item {
            Note(t("Aplikacja bez autostartu albo zamrożona nie dostaje powiadomień push, dopóki jej nie otworzysz - komunikatorów lepiej nie ruszać.",
                "An app without autostart or a frozen one gets no push notifications until you open it - better leave messengers alone."))
        }
        item {
            var open by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t("Zamrażaj po wyjściu z aplikacji", "Freeze after leaving the app"), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Box {
                    TextButton(onClick = { open = true }) { Text("$minutes min") }
                    DropdownMenu(open, { open = false }) {
                        listOf(1, 5, 15, 30, 60).forEach { m ->
                            DropdownMenuItem(text = { Text("$m min") }, onClick = {
                                open = false; minutes = m
                                Perf.prefs(ctx).edit().putInt("freeze_min", m).apply(); Perf.Freezer.kick()
                            })
                        }
                    }
                }
            }
        }
        item {
            val f = Perf.Freezer
            if (f.frozen > 0 || f.lastError != null) Text(
                (if (f.frozen > 0) t("Zamrożono od uruchomienia: ${f.frozen}, ostatnio ${f.lastPkg}", "Frozen since start: ${f.frozen}, last ${f.lastPkg}") else "") +
                    (f.lastError?.let { t(" · błąd: $it", " · error: $it") } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            SwitchRow(t("Pokaż aplikacje systemowe", "Show system apps"),
                t("Także bez ikony, które uruchamiają się same. Telefon, SMS, interfejs, sieci i usługi Google są pominięte.",
                    "Also those without an icon that start by themselves. Phone, SMS, UI, networking and Google services are left out."),
                sys, true) { sys = it }
        }
        if (sys) item {
            Note(t("Systemowe zmieniaj pojedynczo i sprawdzaj telefon - wyłączenie autostartu albo zamrażanie usługi może zepsuć powiadomienia, synchronizację lub funkcje ColorOS. Cofniesz to tym samym przełącznikiem.",
                "Change system apps one at a time and check the phone - disabling autostart or freezing a service may break notifications, sync or ColorOS features. Undo with the same switch."), warn = true)
        }
        err?.let { e -> item { Text(e, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) } }
        item {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(t("Szukaj aplikacji", "Search apps")) })
        }
        val list = apps
        if (list == null) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        else items(list.map { over[it.pkg] ?: it }.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }, key = { it.pkg }) { a ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(a.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    SwitchRow(t("Autostart", "Autostart"), if (a.receivers.isEmpty()) t("nie uruchamia się sama", "does not start itself") else null,
                        a.autostart, avail && a.receivers.isNotEmpty()) { on ->
                        over[a.pkg] = Perf.BgApp(a.pkg, a.label, a.receivers, on, a.bg, a.freeze)
                        scope.launch { err = withContext(Dispatchers.IO) { Perf.setAutostart(ctx, a.pkg, on) }?.let { t("Autostart: $it", "Autostart: $it") }; refresh(a.pkg) }
                    }
                    SwitchRow(t("Aktywność w tle", "Background activity"), null, a.bg, avail) { on ->
                        over[a.pkg] = Perf.BgApp(a.pkg, a.label, a.receivers, a.autostart, on, a.freeze)
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { Perf.setBg(a.pkg, on) }
                            val now = withContext(Dispatchers.IO) { Perf.bgAllowed(ctx, a.pkg) }
                            val m = when {
                                !r.ok -> t("Aktywność w tle - nie zmieniono: ${r.msg.ifEmpty { "kod ${r.code}" }}",
                                    "Background activity - not changed: ${r.msg.ifEmpty { "code ${r.code}" }}")
                                now != on -> t("Polecenie wykonane, ale system nadal zgłasza " + (if (now) "zgodę" else "blokadę") +
                                    " - ColorOS może sam zarządzać tym ustawieniem (Bateria aplikacji)",
                                    "Command done, but the system still reports " + (if (now) "allowed" else "blocked") +
                                    " - ColorOS may manage this itself (app battery settings)")
                                else -> null
                            }
                            if (m == null) cardErr.remove(a.pkg)
                            else { cardErr[a.pkg] = m; android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_LONG).show() }
                            refresh(a.pkg)
                        }
                    }
                    SwitchRow(t("Zamrażaj w tle", "Freeze in background"), null, a.freeze, avail) { on ->
                        Perf.setFreeze(ctx, a.pkg, on)
                        over[a.pkg] = Perf.BgApp(a.pkg, a.label, a.receivers, a.autostart, a.bg, on)
                    }
                    cardErr[a.pkg]?.let { e -> Text(e, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------- odinstaluj aplikacje

@Composable
private fun levelColor(level: String?) = when (level) {
    "Unsafe" -> MaterialTheme.colorScheme.error
    "Expert" -> androidx.compose.ui.graphics.Color(0xFFE08A00)
    "Advanced" -> MaterialTheme.colorScheme.tertiary
    "Recommended" -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun AppsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ok = remember { Perf.appsAvailable(ctx) }
    var apps by remember { mutableStateOf<List<Perf.AppEntry>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    // 0 systemowe, 1 uzytkownika, 2 odinstalowane
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var ask by remember { mutableStateOf<Perf.AppEntry?>(null) }
    val msg = remember { mutableStateMapOf<String, String>() }
    suspend fun reload() { apps = withContext(Dispatchers.IO) { Perf.allApps(ctx) } }
    LaunchedEffect(Unit) { reload() }

    fun doRun(a: Perf.AppEntry) {
        busy = a.pkg
        scope.launch {
            val r = withContext(Dispatchers.IO) { if (a.installed) Perf.uninstall(a.pkg) else Perf.restore(a.pkg) }
            val now = withContext(Dispatchers.IO) { Perf.installedForUser(ctx, a.pkg) }
            when {
                now == !a.installed -> msg.remove(a.pkg)
                // aplikacja uzytkownika odinstalowana do konca - znika z listy
                a.installed && now == null && r.ok -> msg.remove(a.pkg)
                else -> msg[a.pkg] = (if (a.installed) t("Nie odinstalowano: ", "Not uninstalled: ") else t("Nie przywrócono: ", "Not restored: ")) +
                    r.msg.ifEmpty { t("kod ${r.code}", "code ${r.code}") }
            }
            reload(); busy = null
        }
    }

    ask?.let { a ->
        val risky = a.level == "Unsafe" || a.level == "Expert" || a.warn != null
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(t("Odinstalować ${a.label}?", "Uninstall ${a.label}?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (a.level != null) Text("UAD-ng: " + pl.luki.frankenflasher.franken.UadList.short(a.level) + (a.desc?.let { "\n" + it.take(400) } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = levelColor(a.level))
                    a.warn?.let { Text(t("To $it - bez innej takiej aplikacji nie odbierzesz połączenia / SMS.", "This is the $it app - without another one you can't take calls / SMS."),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Text(if (a.system) t("Aplikacja systemowa zostaje w obrazie - wróci przyciskiem Przywróć (zakładka Odinstalowane). Format Data przywraca wszystkie.",
                        "The system app stays in the image - restore it with Restore (Uninstalled tab). Format Data restores all.")
                    else t("Aplikacja użytkownika - dane zostają, wróci po ponownej instalacji.", "User app - data is kept, it comes back after reinstalling."),
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { ask = null; doRun(a) }) {
                Text(if (risky) t("Odinstaluj mimo to", "Uninstall anyway") else t("Odinstaluj", "Uninstall"), color = if (risky) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text(t("Anuluj", "Cancel")) } })
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!ok) item {
            Note(t("Działa w miksie zbudowanym Frankenem 2.9.37+ z wbudowanym Franken Flasherem i Wydajnością. Zbuduj miks ponownie.",
                "Works in a mix built with Franken 2.9.37+ with the embedded Franken Flasher and Performance. Rebuild the mix."), warn = true)
        }
        item {
            Note(t("Odinstalowanie dla użytkownika, jak ADB/UAD - bez roota, polecenie wykonuje init. Obraz systemu się nie zmienia: aplikacja systemowa wraca przyciskiem Przywróć. Oceny z listy UAD-ng: NIEBEZPIECZNE i Ekspert mogą zepsuć funkcje albo start telefonu.",
                "Uninstall for the user, like ADB/UAD - no root, init runs the command. The system image does not change: a system app comes back with Restore. Ratings from the UAD-ng list: UNSAFE and Expert may break features or booting."))
        }
        val all = apps
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val n = listOf(all?.count { it.system && it.installed }, all?.count { !it.system && it.installed }, all?.count { !it.installed })
                listOf(t("Systemowe", "System"), t("Użytkownika", "User"), t("Odinstalowane", "Uninstalled")).forEachIndexed { i, l ->
                    FilterChip(selected = tab == i, onClick = { tab = i }, label = { Text(l + (n[i]?.let { " $it" } ?: "")) })
                }
            }
        }
        item {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text(t("Szukaj aplikacji", "Search apps")) })
        }
        if (all == null) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        else {
            val shown = all.filter { a ->
                (when (tab) { 0 -> a.system && a.installed; 1 -> !a.system && a.installed; else -> !a.installed }) &&
                    (query.isBlank() || a.label.contains(query, true) || a.pkg.contains(query, true))
            }
            if (shown.isEmpty()) item { Text(t("Brak aplikacji", "No apps"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(shown, key = { it.pkg }) { a ->
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(a.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val tags = listOfNotNull(a.level?.let { pl.luki.frankenflasher.franken.UadList.short(it) }, a.lock?.let { t("blokada: $it", "locked: $it") }, a.warn)
                            if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                                color = if (a.lock != null) MaterialTheme.colorScheme.onSurfaceVariant else levelColor(a.level), fontWeight = FontWeight.Medium)
                            msg[a.pkg]?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        }
                        Spacer(Modifier.width(8.dp))
                        if (busy == a.pkg) CircularProgressIndicator(Modifier.size(24.dp))
                        else if (a.installed) OutlinedButton(onClick = { ask = a }, enabled = ok && busy == null && a.lock == null) { Text(t("Odinstaluj", "Uninstall")) }
                        else Button(onClick = { doRun(a) }, enabled = ok && busy == null) { Text(t("Przywróć", "Restore")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, sub: String?, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            sub?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked, onChange, enabled = enabled)
    }
}
