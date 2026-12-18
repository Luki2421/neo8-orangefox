package pl.luki.frankenflasher.perf

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import pl.luki.frankenflasher.FrankenConf
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ekrany Wydajnosc wbudowanego Franken Flashera (miks Franken 2.9.8+, franken.prop perf=1), bez roota:
 *  - wlasciwosci vendor.franken.* (aplikacja moze je ustawiac dzieki regulom SELinux dopisanym przez Franken),
 *  - init (product/etc/init/franken-perf.rc) zapisuje limity CPU/GPU po "kapply" albo uruchamia
 *    product/etc/franken/franken-perf.sh jako uid system (domena SELinux shell) (cmd package compile, cmd appops, am set-standby-bucket),
 *  - uprawnienia uprzywilejowane z privapp-permissions: autostart (wylaczanie odbiornikow startu systemu), zamrazanie
 *    (zatrzymanie aplikacji po czasie w tle), stan kompilacji (dumpsys package dexopt).
 */
internal object Perf {
    const val TAG = "FrankenPerf"
    private const val PREFS = "perf"
    private const val REQ = "vendor.franken.perf_req"
    private const val RES = "vendor.franken.perf_res"
    private const val DEX_REQ = "vendor.franken.dex_req"
    private const val CPUFREQ = "/sys/devices/system/cpu/cpufreq"
    private const val KGSL = "/sys/class/kgsl/kgsl-3d0"

    fun available(ctx: Context): Boolean = FrankenConf.present(ctx) && FrankenConf.read()["perf"] == "1"

    /** Ikona "Wydajnosc" w launcherze (PerfLauncher) tylko tam, gdzie ekrany dzialaja. */
    fun syncLauncher(ctx: Context) {
        try {
            val c = ComponentName(ctx.packageName, "pl.luki.frankenflasher.perf.PerfLauncher")
            val pm = ctx.packageManager
            val want = if (available(ctx)) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (pm.getComponentEnabledSetting(c) != want) pm.setComponentEnabledSetting(c, want, PackageManager.DONT_KILL_APP)
        } catch (e: Exception) { Log.w(TAG, "ikona: $e") }
    }

    fun prefs(ctx: Context): SharedPreferences = (ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- wlasciwosci i polecenia przez init

    private val sp by lazy { Class.forName("android.os.SystemProperties") }

    fun getProp(k: String): String = try { sp.getMethod("get", String::class.java).invoke(null, k) as String } catch (_: Exception) { "" }

    fun setProp(k: String, v: String) {
        try { sp.getMethod("set", String::class.java, String::class.java).invoke(null, k, v) }
        catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException ?: e }
    }

    class Res(val code: Int, val msg: String) { val ok get() = code == 0 }
    private val SHELL_CMDS = setOf("dexopt", "uninstall", "restore")

    private val reqLock = Any()
    private val seq = AtomicInteger((System.currentTimeMillis() / 1000 % 100000).toInt())

    /** Polecenie w product/etc/franken/franken-perf.sh (uid system, domena shell, przez init - ColorOS blokuje uid shell przy appops); czeka na wynik. */
    fun run(cmd: String, pkg: String, arg: String, timeoutMs: Long = 180_000): Res = synchronized(reqLock) {
        val id = seq.incrementAndGet().toString()
        // dexopt i odinstalowanie przez usluge jako uid shell (ART; pm uninstall jak adb), reszta jako uid system
        // (ColorOS blokuje appops od shell); miks < 2.9.17: jedna usluga
        val reqProp = if (cmd in SHELL_CMDS && FrankenConf.read()["perf_dex"] == "1") DEX_REQ else REQ
        try { setProp(RES, "-"); setProp(reqProp, "$id|$cmd|$pkg|$arg") } catch (e: Throwable) { return Res(-3, e.message ?: e.toString()) }
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val r = getProp(RES)
            // skrypt z mixa zbudowanego przed 2.9.14 nie rozbieral polecenia (wynik bez id)
            if (r.startsWith("|")) return Res(-4, "skrypt w mixie jest z wersji < 2.9.14 - zbuduj mix ponownie")
            if (r.startsWith("$id|")) {
                val p = r.split('|', limit = 3)
                return Res(p.getOrNull(1)?.toIntOrNull() ?: -1, p.getOrNull(2).orEmpty())
            }
            Thread.sleep(120)
        }
        Res(-2, "timeout")
    }

    // ---------------------------------------------------------------- pliki sysfs

    private fun rd(p: String): String? = try { File(p).readText().trim() } catch (_: Exception) { null }
    private fun ints(s: String?): List<Int> = s?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }.orEmpty()

    class Cluster(val policy: Int, val cpus: String, val freqs: List<Int>, val govs: List<String>,
                  val cur: Int, val min: Int, val max: Int, val gov: String)

    /** Klastry CPU (cpufreq/policyN); czestotliwosci w kHz rosnaco. */
    fun clusters(): List<Cluster> {
        val dirs = File(CPUFREQ).listFiles { f -> f.name.startsWith("policy") }.orEmpty()
            .mapNotNull { f -> f.name.removePrefix("policy").toIntOrNull()?.let { it to f.path } }.sortedBy { it.first }
        return dirs.mapNotNull { (n, d) ->
            var freqs = ints(rd("$d/scaling_available_frequencies")).distinct().sorted()
            val hwMin = rd("$d/cpuinfo_min_freq")?.toIntOrNull()
            val hwMax = rd("$d/cpuinfo_max_freq")?.toIntOrNull()
            if (freqs.isEmpty() && hwMin != null && hwMax != null) freqs = listOf(hwMin, hwMax)
            if (freqs.isEmpty()) return@mapNotNull null
            Cluster(n, rd("$d/related_cpus") ?: rd("$d/affected_cpus") ?: "?", freqs,
                rd("$d/scaling_available_governors")?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty(),
                rd("$d/scaling_cur_freq")?.toIntOrNull() ?: 0, rd("$d/scaling_min_freq")?.toIntOrNull() ?: freqs.first(),
                rd("$d/scaling_max_freq")?.toIntOrNull() ?: freqs.last(), rd("$d/scaling_governor") ?: "")
        }
    }

    fun curFreq(policy: Int): Int = rd("$CPUFREQ/policy$policy/scaling_cur_freq")?.toIntOrNull() ?: 0

    class Gpu(val freqs: List<Int>, val cur: Int, val min: Int, val max: Int)

    /** GPU Adreno (kgsl); MHz rosnaco. */
    fun gpu(): Gpu? {
        var f = ints(rd("$KGSL/gpu_available_frequencies")).map { it / 1_000_000 }
        if (f.isEmpty()) f = ints(rd("$KGSL/freq_table_mhz"))
        f = f.filter { it > 0 }.distinct().sorted()
        if (f.isEmpty()) return null
        val cur = rd("$KGSL/clock_mhz")?.toIntOrNull() ?: ((rd("$KGSL/gpuclk")?.toLongOrNull() ?: 0L) / 1_000_000).toInt()
        return Gpu(f, cur, rd("$KGSL/min_clock_mhz")?.toIntOrNull() ?: f.first(), rd("$KGSL/max_clock_mhz")?.toIntOrNull() ?: f.last())
    }

    /** Obciazenie GPU w % (kgsl gpu_busy_percentage) albo null. */
    fun gpuBusy(): Int? = rd("$KGSL/gpu_busy_percentage")?.removeSuffix("%")?.trim()?.toIntOrNull()

    /** Zegar kazdego rdzenia w MHz (0 = rdzen wylaczony); rdzenie jednego klastra maja wspolny zegar. */
    fun coreFreqs(): List<Pair<Int, Int>> = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }.orEmpty()
        .mapNotNull { f -> f.name.removePrefix("cpu").toIntOrNull()?.let { n ->
            val online = rd("${f.path}/online")?.let { it == "1" } ?: true
            n to (if (online) (rd("${f.path}/cpufreq/scaling_cur_freq")?.toIntOrNull() ?: 0) / 1000 else 0)
        } }.sortedBy { it.first }

    fun gpuCur(): Int = rd("$KGSL/clock_mhz")?.toIntOrNull() ?: ((rd("$KGSL/gpuclk")?.toLongOrNull() ?: 0L) / 1_000_000).toInt()

    // ---------------------------------------------------------------- czas w czestotliwosciach

    /** Czas w czestotliwosciach jednego zrodla: (MHz, ms), rosnaco po czestotliwosci. */
    class Residency(val key: String, val name: String, val rows: List<Pair<Int, Long>>, val source: String) {
        val total: Long get() = rows.sumOf { it.second }
        /** Srednia wazona czasem, MHz. */
        val avg: Int get() = if (total == 0L) 0 else (rows.sumOf { it.first.toDouble() * it.second } / total).toInt()
    }

    private fun sumRows(rows: List<Pair<Int, Long>>) = rows.groupBy { it.first }.map { (k, v) -> k to v.sumOf { it.second } }.sortedBy { it.first }

    /** cpufreq stats/time_in_state kazdego klastra (jednostki 10 ms; czas glebokiego uspienia telefonu nie jest liczony). */
    fun cpuResidency(): List<Residency> = File(CPUFREQ).listFiles { f -> f.name.startsWith("policy") }.orEmpty()
        .mapNotNull { f -> f.name.removePrefix("policy").toIntOrNull()?.let { it to f } }.sortedBy { it.first }
        .mapNotNull { (n, f) ->
            val rows = rd("${f.path}/stats/time_in_state")?.lines()?.mapNotNull { l ->
                val p = l.trim().split(Regex("\\s+"))
                val k = p.getOrNull(0)?.toLongOrNull(); val t = p.getOrNull(1)?.toLongOrNull()
                if (k == null || t == null) null else (k / 1000).toInt() to t * 10
            }
            if (rows.isNullOrEmpty()) null else Residency("p$n", rd("${f.path}/related_cpus") ?: "policy$n", sumRows(rows), "cpufreq stats/time_in_state")
        }

    /** GPU: devfreq trans_stat (czas na czestotliwosci, ms), inaczej kgsl gpu_clock_stats (czas pracy na poziomie, us). */
    fun gpuResidency(): Residency? {
        val df = listOf("$KGSL/devfreq/trans_stat") + File("/sys/class/devfreq").listFiles { f -> f.name.contains("kgsl") }.orEmpty().map { "${it.path}/trans_stat" }
        for (path in df) {
            val s = rd(path) ?: continue
            val rows = s.lines().mapNotNull { l ->
                val m = Regex("""^\s*\*?\s*(\d+):\s+(.*)$""").find(l) ?: return@mapNotNull null
                val nums = m.groupValues[2].trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
                if (nums.isEmpty()) null else (m.groupValues[1].toLong() / 1_000_000).toInt() to nums.last()
            }.filter { it.first > 0 }
            if (rows.isNotEmpty()) return Residency("gpu", "GPU", sumRows(rows), "devfreq trans_stat")
        }
        val f = ints(rd("$KGSL/gpu_available_frequencies")).map { it / 1_000_000 }   // kolejnosc poziomow kgsl (0 = najwyzszy)
        val t = rd("$KGSL/gpu_clock_stats")?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() }.orEmpty()
        if (f.isEmpty() || t.isEmpty()) return null
        return Residency("gpu", "GPU", sumRows(f.zip(t).filter { it.first > 0 }.map { it.first to it.second / 1000 }), "kgsl gpu_clock_stats")
    }

    private fun bootCount(ctx: Context) = android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)

    /** Punkt zerowania statystyk (licznikow jadra nie da sie wyzerowac bez roota - aplikacja odejmuje zapamietany stan). */
    class Base(val since: Long, val map: Map<String, Map<Int, Long>>)

    fun residencyReset(ctx: Context, all: List<Residency>?) {
        val e = prefs(ctx).edit()
        if (all == null) e.remove("res_base")
        else e.putString("res_base", "${bootCount(ctx)};${System.currentTimeMillis()};" +
            all.joinToString("|") { r -> r.key + "=" + r.rows.joinToString(",") { "${it.first}:${it.second}" } })
        e.apply()
    }

    /** Zapamietany punkt zerowania albo null (brak albo z poprzedniego uruchomienia telefonu). */
    fun residencyBase(ctx: Context): Base? {
        val p = prefs(ctx).getString("res_base", null)?.split(';', limit = 3) ?: return null
        if (p.size < 3 || p[0] != bootCount(ctx).toString()) return null
        val m = p[2].split('|').filter { it.contains('=') }.associate { x ->
            val k = x.substringBefore('='); k to x.substringAfter('=').split(',').mapNotNull { y ->
                val a = y.substringBefore(':').toIntOrNull(); val b = y.substringAfter(':').toLongOrNull()
                if (a == null || b == null) null else a to b
            }.toMap()
        }
        return Base(p[1].toLongOrNull() ?: 0L, m)
    }

    fun minus(r: Residency, b: Base?): Residency {
        val m = b?.map?.get(r.key) ?: return r
        return Residency(r.key, r.name, r.rows.map { (f, t) -> f to (t - (m[f] ?: 0L)).coerceAtLeast(0L) }, r.source)
    }

    // ---------------------------------------------------------------- limity CPU/GPU

    /** Zapisane limity (prefs) do wlasciwosci i "kapply" - init zapisuje je do sysfs. */
    fun applyLimits(ctx: Context): Res {
        val p = prefs(ctx)
        return try {
            for (k in p.all.keys.filter { it.startsWith("p") && (it.endsWith("_min") || it.endsWith("_max") || it.endsWith("_gov")) || it.startsWith("gpu_") }) {
                setProp("vendor.franken.$k", p.all[k].toString())
            }
            // domyslne minimum perf HAL Qualcomma = minimum z Frankena: perf HAL przywraca je po kazdej blokadzie obnizajacej
            // minimum (bez tego wracalo 556 MHz ze skryptu vendora); init zapisuje plik i przeladowuje perf HAL tylko przy zmianie
            val perfd = clusters().joinToString(" ") { c -> "${c.policy}:${p.all["p${c.policy}_min"]?.toString()?.toIntOrNull() ?: c.freqs.first()}" }
            if (perfd.isNotEmpty()) try { setProp("vendor.franken.perfd", perfd) } catch (e: Throwable) { Log.w(TAG, "perfd: $e") }
            setProp("vendor.franken.kapply", (System.currentTimeMillis() / 1000).toString())
            Res(0, "")
        } catch (e: Throwable) { Res(-3, e.message ?: e.toString()) }
    }

    /** Wartosci fabryczne: pelny zakres, governor sprzed pierwszej zmiany; potem zapisane limity usuniete. */
    fun restoreDefaults(ctx: Context): Res {
        val p = prefs(ctx)
        val e = p.edit()
        for (c in clusters()) {
            e.putString("p${c.policy}_min", c.freqs.first().toString())
            e.putString("p${c.policy}_max", c.freqs.last().toString())
            p.getString("def_gov${c.policy}", null)?.let { e.putString("p${c.policy}_gov", it) }
        }
        gpu()?.let { g -> e.putString("gpu_min", g.freqs.first().toString()); e.putString("gpu_max", g.freqs.last().toString()) }
        e.commit()
        val r = applyLimits(ctx)
        val c = p.edit()
        p.all.keys.filter { it.startsWith("p") && (it.endsWith("_min") || it.endsWith("_max") || it.endsWith("_gov")) || it.startsWith("gpu_") }.forEach { c.remove(it) }
        c.commit()
        return r
    }

    /** Po starcie systemu (FrankenBoot): limity, jesli wlaczone "Przywracaj po restarcie"; zamrazanie. */
    fun onBoot(ctx: Context) {
        if (!available(ctx)) return
        val app = ctx.applicationContext ?: ctx
        Thread {
            try {
                // usluga wydajnosci systemu ustawia swoje wartosci przy starcie - limity po niej
                Thread.sleep(20_000)
                if (prefs(app).getBoolean("restore_boot", false)) Log.i(TAG, "limity po starcie: " + applyLimits(app).msg.ifEmpty { "OK" })
            } catch (e: Exception) { Log.w(TAG, "start: $e") }
        }.start()
    }

    // ---------------------------------------------------------------- optymalizacja aplikacji (ART)

    /** Stan kompilacji aplikacji: pakiet -> filtr (speed-profile, speed, verify...) z "dumpsys package dexopt". */
    fun dexoptStatus(): Map<String, String> {
        val text = dump("package", arrayOf("dexopt")) ?: return emptyMap()
        val out = HashMap<String, String>()
        var cur: String? = null
        val head = Regex("""^\s*\[([A-Za-z0-9_.]+)]\s*$""")
        val st = Regex("""\[status=([^\]]+)]""")
        for (l in text.lineSequence()) {
            head.find(l)?.let { cur = it.groupValues[1]; return@let }
            val p = cur ?: continue
            if (p !in out) st.find(l)?.let { out[p] = it.groupValues[1] }
        }
        return out
    }

    private fun dump(service: String, args: Array<String>): String? = try {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, service) as IBinder
        val pipe = ParcelFileDescriptor.createPipe()
        val w = Thread {
            try { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { b.dump(it.fd, args) } } catch (_: Exception) {}
        }.apply { start() }
        val s = ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader().use { it.readText() }
        w.join(5000)
        s
    } catch (e: Exception) { Log.w(TAG, "dump $service: $e"); null }

    class App(val pkg: String, val label: String, val system: Boolean)

    /** Aplikacje z kodem: zainstalowane przez uzytkownika i zaktualizowane systemowe; [system] - takze wbudowane w obrazy. */
    fun optimisableApps(ctx: Context, system: Boolean = false): List<App> {
        val pm = ctx.packageManager
        return pm.getInstalledApplications(0).filter { a ->
            (a.flags and ApplicationInfo.FLAG_HAS_CODE) != 0 &&
                (system || a.flags and ApplicationInfo.FLAG_SYSTEM == 0 || a.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
        }.map { App(it.packageName, it.loadLabel(pm).toString(), it.flags and ApplicationInfo.FLAG_SYSTEM != 0) }.sortedBy { it.label.lowercase() }
    }

    fun isGood(status: String?, mode: String): Boolean = when (mode) {
        "speed" -> status == "speed" || status == "everything"
        else -> status == "speed-profile" || status == "speed" || status == "everything"
    }

    data class DexState(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val current: String = "",
                        val failed: Int = 0, val last: String = "", val finishedAt: Long = 0)

    private val _dex = MutableStateFlow(DexState())
    val dex: StateFlow<DexState> = _dex
    @Volatile private var dexStop = false

    /** Kompilacja po kolei (watek w procesie aplikacji - usluga PowerInsight trzyma go przy zycia). */
    /** Pakiety ostatniej kompilacji (ekran pokazuje te, ktore zostaly bez zmian). */
    @Volatile var lastPkgs: Set<String> = emptySet()

    fun startDexopt(pkgs: List<String>, mode: String) {
        if (_dex.value.running || pkgs.isEmpty()) return
        lastPkgs = pkgs.toSet()
        dexStop = false
        _dex.value = DexState(true, 0, pkgs.size)
        Thread {
            var failed = 0
            var last = ""
            for ((i, p) in pkgs.withIndex()) {
                if (dexStop) break
                _dex.value = _dex.value.copy(done = i, current = p)
                val r = run("dexopt", p, mode)
                if (!r.ok) { failed++; last = "$p: ${r.msg}"; Log.w(TAG, "dexopt $p: ${r.code} ${r.msg}") }
                if (r.code == -3) break   // brak uprawnien do wlasciwosci - dalej nie ma sensu
            }
            _dex.value = _dex.value.copy(running = false, done = if (dexStop) _dex.value.done else pkgs.size, current = "",
                failed = failed, last = last, finishedAt = System.currentTimeMillis())
        }.start()
    }

    fun stopDexopt() { dexStop = true }

    // ---------------------------------------------------------------- aplikacje w tle

    private val BOOT_ACTIONS = listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON")

    /** Odbiorniki startu systemu aplikacji (takze wylaczone). */
    fun bootReceivers(pm: PackageManager, pkg: String): List<ComponentName> {
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        return BOOT_ACTIONS.flatMap { a ->
            try { pm.queryBroadcastReceivers(Intent(a).setPackage(pkg), flags) } catch (_: Exception) { emptyList() }
        }.map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }.distinct()
    }

    fun autostartOn(pm: PackageManager, comps: List<ComponentName>): Boolean = comps.any { c ->
        when (pm.getComponentEnabledSetting(c)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> try { pm.getReceiverInfo(c, PackageManager.MATCH_DISABLED_COMPONENTS).enabled } catch (_: Exception) { true }
            else -> false
        }
    }

    fun setAutostart(ctx: Context, pkg: String, on: Boolean): String? = try {
        val pm = ctx.packageManager
        for (c in bootReceivers(pm, pkg)) pm.setComponentEnabledSetting(c,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        null
    } catch (e: Exception) { e.message ?: e.toString() }

    fun bgAllowed(ctx: Context, pkg: String): Boolean = try {
        val uid = ctx.packageManager.getApplicationInfo(pkg, 0).uid
        val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return true
        val op = "android:run_any_in_background"
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, uid, pkg)
            else ops.checkOpNoThrow(op, uid, pkg)
        mode != AppOpsManager.MODE_IGNORED
    } catch (_: Exception) { true }

    fun setBg(pkg: String, allow: Boolean): Res = run("bg", pkg, if (allow) "allow" else "ignore", 20_000)

    // ---------------------------------------------------------------- odinstalowanie aplikacji (jak adb/UAD, bez roota)

    /** Miks ma polecenia uninstall/restore w franken-perf.sh (Franken 2.9.37+). */
    fun appsAvailable(ctx: Context): Boolean = available(ctx) && FrankenConf.read()["apps"] == "1"

    /**
     * Aplikacja dla ekranu "Odinstaluj aplikacje". [installed] = zainstalowana dla uzytkownika 0 (odinstalowana systemowa
     * zostaje w obrazie i wraca przez [restore]); [level]/[desc] - ocena i opis z listy UAD-ng; [lock] - powod blokady
     * (podstawa systemu, ekran glowny, klawiatura), [warn] - domyslna aplikacja Telefonu/SMS.
     */
    class AppEntry(val pkg: String, val label: String, val system: Boolean, val installed: Boolean,
                   val level: String?, val desc: String?, val lock: String?, val warn: String?)

    /** Bez nich telefon sie nie uruchomi albo nie da sie go obslugiwac - odinstalowanie zablokowane. */
    private val CORE = setOf("android", "com.android.systemui", "com.android.settings", "com.android.phone", "com.android.shell",
        "com.android.providers.settings", "com.android.providers.telephony", "com.android.server.telecom",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.permissioncontroller",
        "com.google.android.permissioncontroller", "com.android.networkstack", "com.google.android.networkstack",
        "com.android.networkstack.tethering", "com.google.android.networkstack.tethering", "com.android.bluetooth",
        "com.android.nfc", "com.android.se", "com.android.location.fused", "com.android.externalstorage",
        "com.android.providers.media", "com.android.providers.media.module", "com.google.android.providers.media.module",
        "com.android.providers.downloads", "com.android.providers.contacts", "com.android.keychain",
        "com.android.inputdevices", "com.android.wallpaperbackup", "com.android.webview", "com.google.android.webview",
        "com.android.cellbroadcastreceiver.module", "com.google.android.cellbroadcastreceiver", "com.android.modulemetadata")

    fun allApps(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val uad = try {
            pl.luki.frankenflasher.franken.UadList(File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/uad_lists.json")) {}.load()
        } catch (_: Exception) { emptyMap() }
        val home = try { pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName } catch (_: Exception) { null }
        val ime = try { android.provider.Settings.Secure.getString(ctx.contentResolver, "default_input_method")?.substringBefore('/') } catch (_: Exception) { null }
        val dialer = try { (ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager).defaultDialerPackage } catch (_: Exception) { null }
        val sms = try { android.provider.Telephony.Sms.getDefaultSmsPackage(ctx) } catch (_: Exception) { null }
        @Suppress("DEPRECATION")
        val list = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
        return list.map { ai ->
            val p = ai.packageName
            val label = try { ai.loadLabel(pm).toString() } catch (_: Exception) { p }
            val e = uad[p]
            val lock = when (p) {
                ctx.packageName -> "Franken Flasher"
                home -> "ekran glowny"
                ime -> "klawiatura"
                in CORE -> "podstawa systemu"
                else -> null
            }
            val warn = when (p) { dialer -> "domyslny Telefon"; sms -> "domyslne SMS"; else -> null }
            AppEntry(p, label, (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0, (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0,
                e?.removal?.ifEmpty { null }, e?.description?.ifEmpty { null }, lock, warn)
        }.sortedBy { it.label.lowercase() }
    }

    /** Stan po poleceniu wedlug PackageManagera (wynik polecenia moze byc pusty albo mylacy). */
    fun installedForUser(ctx: Context, pkg: String): Boolean? = try {
        @Suppress("DEPRECATION")
        (ctx.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES).flags and ApplicationInfo.FLAG_INSTALLED) != 0
    } catch (_: Exception) { null }

    fun uninstall(pkg: String): Res = run("uninstall", pkg, "-", 60_000)
    fun restore(pkg: String): Res = run("restore", pkg, "-", 60_000)

    class BgApp(val pkg: String, val label: String, val receivers: List<ComponentName>, val autostart: Boolean, val bg: Boolean, val freeze: Boolean)

    /** Uslugi, bez ktorych telefon nie dziala (polaczenia, SMS, interfejs, sieci, GMS) - nigdy na liscie systemowych. */
    private val PROTECTED = listOf("android", "com.android.systemui", "com.android.phone", "com.android.server.telecom",
        "com.android.providers.", "com.android.networkstack", "com.android.bluetooth", "com.android.nfc", "com.android.se",
        "com.android.shell", "com.android.keychain", "com.android.permissioncontroller", "com.android.cellbroadcast",
        "com.google.android.gms", "com.google.android.gsf", "com.google.android.ext.services", "com.qualcomm.", "com.qti.",
        "vendor.qti.", "com.android.ims", "com.oplus.ims", "com.android.launcher", "com.oplus.launcher", "com.android.inputmethod",
        "com.oplus.battery", "com.oplus.athena", "com.oplus.securitypermission", "com.coloros.safecenter")

    fun isProtected(p: String) = PROTECTED.any { if (it.endsWith(".")) p.startsWith(it) else p == it || p.startsWith("$it.") }

    /** Aplikacje z ikona; [system] - takze systemowe bez ikony, ktore uruchamiaja sie same (z pominieciem [PROTECTED]). */
    fun bgApps(ctx: Context, system: Boolean = false): List<BgApp> {
        val pm = ctx.packageManager
        val fr = freezeSet(ctx)
        var launch = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.toSet() - ctx.packageName
        if (system) launch = launch + pm.getInstalledApplications(0).filter { a ->
            a.flags and ApplicationInfo.FLAG_SYSTEM != 0 && a.flags and ApplicationInfo.FLAG_PERSISTENT == 0 &&
                !isProtected(a.packageName) && bootReceivers(pm, a.packageName).isNotEmpty()
        }.map { it.packageName } - ctx.packageName
        return launch.mapNotNull { p ->
            val ai = try { pm.getApplicationInfo(p, 0) } catch (_: Exception) { return@mapNotNull null }
            val r = bootReceivers(pm, p)
            BgApp(p, ai.loadLabel(pm).toString(), r, r.isNotEmpty() && autostartOn(pm, r), bgAllowed(ctx, p), p in fr)
        }.sortedBy { it.label.lowercase() }
    }

    fun freezeSet(ctx: Context): Set<String> = prefs(ctx).getStringSet("freeze", emptySet()).orEmpty()

    fun setFreeze(ctx: Context, pkg: String, on: Boolean) {
        val s = freezeSet(ctx).toMutableSet()
        if (on) s += pkg else s -= pkg
        prefs(ctx).edit().putStringSet("freeze", s).apply()
        Freezer.kick()
    }

    fun freezeMinutes(ctx: Context): Int = prefs(ctx).getInt("freeze_min", 5)

    // ---------------------------------------------------------------- zamrazanie

    /**
     * Aplikacje z listy, ktore od [freezeMinutes] nie byly na ekranie, a ich proces dziala - wymuszone zatrzymanie
     * (jak "Package freezer" w AxionOS i blokada uruchamiania powiazanego w ColorOS CN: zatrzymana aplikacja nie dostaje
     * rozgloszen, alarmow ani zadan do ponownego otwarcia). Pomija aplikacje na ekranie i odtwarzajace multimedia.
     */
    object Freezer {
        private var h: Handler? = null
        private var app: Context? = null
        @Volatile var frozen = 0; private set
        @Volatile var lastPkg = ""; private set
        @Volatile var lastAt = 0L; private set
        @Volatile var lastError: String? = null; private set
        private const val PERIOD = 120_000L

        @Synchronized
        fun start(ctx: Context) {
            if (h != null || !available(ctx)) return
            val c = ctx.applicationContext ?: ctx
            app = c
            val t = HandlerThread("FrankenFreezer").apply { start() }
            val hh = Handler(t.looper)
            h = hh
            try {
                val f = IntentFilter(Intent.ACTION_SCREEN_OFF)
                if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(x: Context, i: Intent) { kick() }
                }, f, null, hh, Context.RECEIVER_NOT_EXPORTED)
                else c.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(x: Context, i: Intent) { kick() }
                }, f, null, hh)
            } catch (e: Exception) { Log.w(TAG, "freezer: $e") }
            hh.post(tick)
        }

        fun kick() { h?.let { it.removeCallbacks(tick); it.post(tick) } }

        private val tick = object : Runnable {
            override fun run() {
                try { check() } catch (e: Exception) { lastError = e.toString(); Log.w(TAG, "freezer: $e") }
                h?.postDelayed(this, PERIOD)
            }
        }

        private fun check() {
            val c = app ?: return
            val list = freezeSet(c)
            if (list.isEmpty()) return
            val now = System.currentTimeMillis()
            val limit = freezeMinutes(c) * 60_000L
            // ostatnie przejscie na pierwszy plan / w tlo
            val usm = c.getSystemService(UsageStatsManager::class.java) ?: return
            val resumed = HashMap<String, Long>()
            val paused = HashMap<String, Long>()
            usm.queryEvents(now - 24 * 3600_000L, now)?.let { ev ->
                val e = UsageEvents.Event()
                while (ev.getNextEvent(e)) {
                    if (e.packageName !in list) continue
                    when (e.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> resumed[e.packageName] = e.timeStamp
                        UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> paused[e.packageName] = e.timeStamp
                    }
                }
            }
            val am = c.getSystemService(ActivityManager::class.java) ?: return
            val running = am.runningAppProcesses.orEmpty().flatMap { it.pkgList?.toList().orEmpty() }.toSet()
            val playing = try {
                c.getSystemService(MediaSessionManager::class.java)!!.getActiveSessions(null)
                    .filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }.map { it.packageName }.toSet()
            } catch (_: Exception) { emptySet() }
            for (p in list) {
                if (p !in running || p in playing) continue
                val r = resumed[p] ?: 0L
                val ps = paused[p] ?: 0L
                if (r > ps) continue                   // na ekranie
                if (now - maxOf(r, ps) < limit) continue // za krotko w tle
                try {
                    am.javaClass.getMethod("forceStopPackage", String::class.java).invoke(am, p)
                    frozen++; lastPkg = p; lastAt = now; lastError = null
                    Log.i(TAG, "zamrozono $p")
                } catch (e: Exception) {
                    lastError = ((e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e).toString()
                }
            }
        }
    }
}
