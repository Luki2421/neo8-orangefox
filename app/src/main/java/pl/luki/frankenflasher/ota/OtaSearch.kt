package pl.luki.frankenflasher.ota

import org.json.JSONObject
import pl.luki.frankenflasher.tr
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Szukanie najnowszego oprogramowania OPlus jak najszybciej - na podstawie narzedzi z 2026:
 *  - OPlus-Tracker (JerryTse-OSS): serie _11.A/C/F/H/J, regiony, kody 2004/308, obejscie blokady ColorOS 16+
 *    (od ~10.2025: tryb taste + kolejne zapytanie z otaVersion poprzedniej odpowiedzi), isSuportPki (ColorOS 17),
 *    pakiety EDL realme (rms11/rms01.realme.net),
 *  - katalog OTA Pulse: litera serii zalezy od urzadzenia (pierwszy system = A, kolejne duze aktualizacje C, F, H, J...),
 *    przyrostki modelu IN/RU/TR/EEA,
 *  - roms.danielspringer.at: publiczne API katalogu (glownie OnePlus) - gotowa lista wydan, jedno zapytanie.
 * Serwer OTA podaje tylko najnowsza wersje w obrebie serii, wiec serie odpytujemy rownolegle i bierzemy najnowsza.
 */
class OtaSearch(private val log: (String) -> Unit) {

    class Hit(val region: String, val taste: Boolean, val r: OplusOta.Result, val source: String = "OPlus") {
        val series: String? get() = seriesOf(r.otaVersion)
    }

    companion object {
        /** Kolejne serie (duze wersje systemu) - po A zwykle C, F, H, J, K, L, M. */
        val LETTERS = listOf("A", "C", "F", "H", "J", "K", "L", "M")
        private val SERIES_RE = Regex("""_\d{2}\.[A-Z]""")

        fun seriesOf(ota: String?): String? = ota?.let { Regex("""_\d{2}\.([A-Z])""").find(it)?.groupValues?.get(1) }

        /** Czy wpis ma juz serie albo pelna wersje (RMX8899_11.C / RMX8899_11.C.32_5320_202601301658). */
        fun hasSeries(input: String) = SERIES_RE.containsMatchIn(input) || input.count { it == '_' } >= 3

        /** "RMX8899_16.0.3.532(CN01)" -> [16, 0, 3, 532]; null gdy nie da sie odczytac. */
        private fun numbers(v: String?): List<Int>? {
            val core = v?.substringBefore('(')?.substringAfter('_', "")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return core.split('.').map { it.toIntOrNull() ?: return null }
        }

        /** Porownanie wersji wyswietlanych po liczbach (jak OPlus Firmware Download); nieczytelne - remis. */
        fun compareVersion(a: String?, b: String?): Int {
            val x = numbers(a); val y = numbers(b)
            if (x == null || y == null) return if (x == null && y == null) 0 else if (x == null) -1 else 1
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
                if (d != 0) return d
            }
            return x.size.compareTo(y.size)
        }

        /** Najnowsze najpierw: wersja, potem seria (litera), potem data publikacji. */
        fun newestFirst(hits: List<Hit>): List<Hit> = hits.sortedWith { a, b ->
            var d = compareVersion(b.r.versionName, a.r.versionName)
            if (d == 0) d = (b.series ?: "").compareTo(a.series ?: "")
            if (d == 0) d = (b.r.published ?: 0L).compareTo(a.r.published ?: 0L)
            d
        }

        private fun nextLetter(l: String): String? = LETTERS.getOrNull(LETTERS.indexOf(l) + 1)
    }

    private fun ok(r: OplusOta.Result?) = r != null && r.best() != null

    /** Zapytanie z przyrostkiem modelu dla regionu, a przy braku wyniku (IN/RU/TR) jeszcze raz bez przyrostka. */
    private fun ask(q: OplusOta, input: String, region: String, taste: Boolean, pki: Boolean = false, ota: String? = null): OplusOta.Result {
        val r = q.query(input, region, null, taste, pki, ota)
        if (!ok(r) && r.code == OplusOta.NO_RESULT && region in setOf("IN", "RU", "TR"))
            return q.query(input, region, input.substringBefore('_').let { m -> m.removeSuffix(region) }, taste, pki, ota)
        return r
    }

    private fun <T> parallel(jobs: List<() -> T>, threads: Int, progress: (Int, Int) -> Unit): List<T> {
        if (jobs.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(threads, jobs.size))
        val done = AtomicInteger()
        try {
            return jobs.map { j -> pool.submit(Callable { j().also { progress(done.incrementAndGet(), jobs.size) } }) }.map { it.get() }
        } finally { pool.shutdownNow() }
    }

    /**
     * Najnowsze wydania modelu w jednym regionie:
     *  1. wszystkie serie naraz (stabilne),
     *  2. [beta]: taste w serii najnowszej i nastepnej (tam sa bety), przy braku wyniku jeszcze z isSuportPki (ColorOS 17),
     *  3. gdy stabilnych brak (blokada ColorOS 16+): taste po kolei, kazda nastepna seria z otaVersion poprzedniej odpowiedzi.
     */
    fun latest(input: String, region: String, beta: Boolean, progress: (Int, Int) -> Unit = { _, _ -> }): List<Hit> {
        val q = OplusOta { }
        val t0 = System.currentTimeMillis()
        val series = hasSeries(input)
        val base = input.substringBefore('_')
        val names = if (series) listOf(input) else LETTERS.map { "${base}_11.$it" }
        log(tr("OTA: $region - ${names.size} ${if (series) "seria" else "serii naraz"} (${names.joinToString { it.substringAfter('_') }})",
            "OTA: $region - ${names.size} ${if (series) "series" else "series at once"} (${names.joinToString { it.substringAfter('_') }})",
            "OTA: $region - ${names.size} ${if (series) "серия" else "серий сразу"} (${names.joinToString { it.substringAfter('_') }})"))
        val hits = ArrayList<Hit>()
        parallel(names.map { n -> { n to ask(q, n, region, false) } }, 8, progress).forEach { (n, r) ->
            if (ok(r)) hits += Hit(region, false, r)
            else if (r.code != OplusOta.NO_RESULT) log(tr("  ${n.substringAfter('_')}: kod ${r.code}${r.err?.let { " ($it)" } ?: ""}", "  ${n.substringAfter('_')}: code ${r.code}${r.err?.let { " ($it)" } ?: ""}", "  ${n.substringAfter('_')}: код ${r.code}${r.err?.let { " ($it)" } ?: ""}"))
        }
        if (beta) {
            val newest = hits.mapNotNull { it.series }.maxByOrNull { LETTERS.indexOf(it) }
            val tl = when {
                series -> listOf(input)
                newest != null -> listOfNotNull(newest, nextLetter(newest)).map { "${base}_11.$it" }
                else -> emptyList()
            }
            parallel(tl.map { n -> {
                var r = ask(q, n, region, true)
                if (!ok(r)) r = ask(q, n, region, true, pki = true)
                r
            } }, 4, progress).filter { ok(it) }.forEach { hits += Hit(region, true, it) }
        }
        if (hits.none { !it.taste } && !series || (series && hits.isEmpty())) {
            // blokada ColorOS 16+ (od ~10.2025): taste po kolei, nastepna seria z otaVersion poprzedniej odpowiedzi
            log(tr("OTA: brak wynikow stabilnych - proba obejscia blokady ColorOS 16+ (taste + lancuch wersji)",
                "OTA: no stable results - trying the ColorOS 16+ restriction bypass (taste + version chain)",
                "OTA: нет стабильных результатов - пробую обход ограничения ColorOS 16+ (taste + цепочка версий)"))
            var fake: String? = null
            for (n in names) {
                var r = ask(q, n, region, true)
                if (!ok(r) && r.code == OplusOta.NO_RESULT && fake != null) r = ask(q, n, region, true, ota = fake)
                if (ok(r)) {
                    if (hits.none { it.r.best()?.md5 != null && it.r.best()?.md5 == r.best()?.md5 }) hits += Hit(region, true, r, "OPlus/anti")
                    fake = r.serverOtaVersion ?: fake
                }
            }
        }
        val out = newestFirst(hits.distinctBy { it.r.best()?.md5?.lowercase() ?: (it.r.otaVersion + it.taste) })
        log(tr("OTA: $region - znaleziono ${out.size} w ${(System.currentTimeMillis() - t0) / 100 / 10.0} s",
            "OTA: $region - found ${out.size} in ${(System.currentTimeMillis() - t0) / 100 / 10.0} s",
            "OTA: $region - найдено ${out.size} за ${(System.currentTimeMillis() - t0) / 100 / 10.0} с"))
        return out
    }

    /**
     * Wszystkie regiony: najpierw serie w regionie domowym (szybko ustala, ktore litery istnieja), potem tylko te
     * serie (+ nastepna) w pozostalych regionach, stabilne i beta. Bez wyniku w domowym - wszystkie serie wszedzie.
     * Do tego katalog danielspringer (jedno zapytanie).
     */
    fun allRegions(input: String, home: String, progress: (Int, Int) -> Unit): List<Hit> {
        val q = OplusOta { }
        val t0 = System.currentTimeMillis()
        val base = input.substringBefore('_')
        val ds = Executors.newSingleThreadExecutor()
        val dsHits = ds.submit(Callable { try { danielspringer(base) } catch (_: Exception) { emptyList() } })
        var first = latest(input, home, true) { _, _ -> }
        if (first.isEmpty() && !hasSeries(input)) {
            // model spoza regionu domowego (np. RMX5210 przy CN): serie ustalamy w trzech glownych pulach
            val probe = listOf("GL", "EU", "IN").filter { it != home }
            log(tr("OTA: w $home brak - ustalam serie w ${probe.joinToString()}", "OTA: nothing in $home - finding series in ${probe.joinToString()}", "OTA: в $home нет - определяю серии в ${probe.joinToString()}"))
            first = parallel(probe.map { rg -> { latest(input, rg, false) } }, 3) { _, _ -> }.flatten()
        }
        if (first.isEmpty() && !hasSeries(input)) {
            log(tr("OTA: zadna seria nie istnieje dla $base - sprawdz model", "OTA: no series exists for $base - check the model", "OTA: ни одной серии для $base - проверьте модель"))
            val d = try { dsHits.get(30, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() }
            ds.shutdownNow()
            return newestFirst(d)
        }
        val letters = if (hasSeries(input)) listOf(seriesOf(input) ?: "A")
            else first.mapNotNull { it.series }.distinct().let { f ->
                (f + listOfNotNull(f.maxByOrNull { LETTERS.indexOf(it) }?.let { nextLetter(it) })).distinct()
            }
        val regs = OplusOta.REGIONS.map { it.id }.filter { it != home }
        val jobs = ArrayList<() -> Hit?>()
        for (rg in regs) for (l in letters) {
            val n = if (hasSeries(input)) input else "${base}_11.$l"
            jobs += { ask(q, n, rg, false).takeIf { ok(it) }?.let { Hit(rg, false, it) } }
            jobs += { ask(q, n, rg, true).takeIf { ok(it) }?.let { Hit(rg, true, it) } }
        }
        log(tr("OTA: ${regs.size} regionow x serie ${letters.joinToString("")} x (stabilne, beta) = ${jobs.size} zapytan",
            "OTA: ${regs.size} regions x series ${letters.joinToString("")} x (stable, beta) = ${jobs.size} queries",
            "OTA: ${regs.size} регионов x серии ${letters.joinToString("")} x (стабильные, бета) = ${jobs.size} запросов"))
        val rest = parallel(jobs, 8, progress).filterNotNull()
        val all = first + rest + (try { dsHits.get(30, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() })
        ds.shutdownNow()
        log(tr("OTA: wszystkie regiony - ${all.size} wynikow w ${(System.currentTimeMillis() - t0) / 1000} s",
            "OTA: all regions - ${all.size} results in ${(System.currentTimeMillis() - t0) / 1000} s",
            "OTA: все регионы - ${all.size} результатов за ${(System.currentTimeMillis() - t0) / 1000} с"))
        return newestFirst(all)
    }

    /**
     * Katalog roms.danielspringer.at (publiczne API dla aplikacji: GET /api/ota.php?model=...): wydania z adresem
     * downloadCheck, rozmiarem i MD5 - glownie OnePlus, takze starsze wersje. Jedno zapytanie (strona ogranicza
     * nadmiar zapytan az do blokady IP - bez ponawiania).
     */
    fun danielspringer(model: String): List<Hit> {
        val c = URL("https://roms.danielspringer.at/api/ota.php?model=" + java.net.URLEncoder.encode(model, "UTF-8")).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 20000
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36")
        try {
            val code = c.responseCode
            if (code != 200) { log(tr("danielspringer: HTTP $code - pomijam", "danielspringer: HTTP $code - skipped", "danielspringer: HTTP $code - пропускаю")); return emptyList() }
            val j = JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
            val arr = j.optJSONArray("releases") ?: return emptyList()
            val out = ArrayList<Hit>()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                fun s(k: String) = e.optString(k).takeIf { it.isNotEmpty() && it != "null" }
                if (!e.optString("model").equals(model, true)) continue
                val url = s("source_url")?.takeIf { it.startsWith("http") } ?: continue
                val r = OplusOta.Result(200, null, s("version"), s("ota_version"), null, null, s("security_patch"), null, null,
                    listOf(OplusOta.Package("ota", url, e.optLong("size"), s("md5")?.takeIf { it.length == 32 })))
                out += Hit("DS-" + (s("region") ?: "?"), false, r, "danielspringer")
            }
            log(tr("danielspringer: $model - ${out.size} wydan w katalogu", "danielspringer: $model - ${out.size} releases in the catalog", "danielspringer: $model - ${out.size} выпусков в каталоге"))
            return out
        } finally { c.disconnect() }
    }

    /**
     * Pakiet EDL (serwisowy, z firmware) realme do wersji z wyniku OTA - jak realme_edl_query z OPlus-Tracker:
     * https://rms11.realme.net/sw/<MODEL>domestic_11_<wersja>_<data 12 cyfr z otaVersion><4 cyfry>.zip
     * (CN: rms11/domestic, EU/TR: rms01/GDPR, reszta: rms01/export). Ostatnie 4 cyfry nieznane - sprawdzamy HEAD,
     * najpierw sekundy 00-59; wersja z nawiasami "(CN01)" i bez.
     */
    fun realmeEdl(versionName: String, otaVersion: String, region: String, cancel: () -> Boolean, progress: (Long, Long) -> Unit): String? {
        val m = Regex("""^(RMX\d+)[A-Z]*_(\d[\d.]+(?:\([A-Z0-9]+\))?)""").find(versionName.trim()) ?: throw IllegalArgumentException(
            tr("To nie wersja realme (RMX...): $versionName", "Not a realme version (RMX...): $versionName", "Не версия realme (RMX...): $versionName"))
        val model = m.groupValues[1]; val ver = m.groupValues[2]
        val date = otaVersion.split('_').getOrNull(3)?.takeIf { it.length == 12 && it.all(Char::isDigit) } ?: throw IllegalArgumentException(
            tr("Brak daty kompilacji w wersji OTA ($otaVersion) - potrzebna pelna wersja z wyniku Szukaj",
                "No build date in the OTA version ($otaVersion) - a full version from Search is needed",
                "Нет даты сборки в версии OTA ($otaVersion) - нужна полная версия из поиска"))
        val (server, bucket) = when (region.substringBefore('/').uppercase()) {
            "CN", "CN_CMCC" -> "rms11.realme.net" to "domestic"
            "EU", "EEA", "TR", "ROE" -> "rms01.realme.net" to "GDPR"
            else -> "rms01.realme.net" to "export"
        }
        val vers = listOf(ver.replace("(", "").replace(")", ""), ver).distinct()
        val order = (0 until 60).flatMap { ss -> (0 until 100).map { ss * 100 + it } } + (6000 until 10000)
        val total = (vers.size * order.size).toLong()
        val found = AtomicReference<String?>(null)
        val done = AtomicInteger()
        val pool = Executors.newFixedThreadPool(48)
        try {
            for (v in vers) {
                val prefix = "https://$server/sw/$model${bucket}_11_${v}_$date"
                log(tr("EDL: $prefix????.zip", "EDL: $prefix????.zip", "EDL: $prefix????.zip"))
                val futures = order.map { n -> pool.submit(Runnable {
                    if (found.get() != null || cancel()) return@Runnable
                    val u = prefix + "%04d".format(n) + ".zip"
                    try {
                        val c = URL(u).openConnection() as HttpURLConnection
                        c.requestMethod = "HEAD"; c.connectTimeout = 4000; c.readTimeout = 4000; c.instanceFollowRedirects = true
                        try { if (c.responseCode == 200) found.compareAndSet(null, u) } finally { c.disconnect() }
                    } catch (_: Exception) {}
                    val d = done.incrementAndGet()
                    if (d % 200 == 0) progress(d.toLong(), total)
                }) }
                for (f in futures) { if (found.get() != null || cancel()) break; try { f.get() } catch (_: Exception) {} }
                if (found.get() != null || cancel()) break
            }
        } finally { pool.shutdownNow(); progress(0, 0) }
        return found.get()
    }
}
