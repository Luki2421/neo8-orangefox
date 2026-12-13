package pl.luki.frankenflasher.franken

import org.json.JSONObject
import pl.luki.frankenflasher.ota.Classifier
import pl.luki.frankenflasher.tr
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Pakiet EDL OPLUS (rozpakowany OFP: IMAGES/, META/, version_info.txt, all_files_checksum.txt) - folder albo ZIP -> folder
 * w ukladzie Frankena (CRITICAL/EXTRA/MODEM/BOOTLOADER/SYSTEM + super_def.json), z ktorego Super flasher / hybrid ZIP robi
 * pakiet do recovery albo fastboot, a Franken uzywa go jako bazy (jak OTA rozpakowanego z payload.bin).
 *
 *  - partycje fizyczne: IMAGES/rawprogram{N}.xml (label -> plik; ta sama mapa co narzedzie fabryczne w EDL),
 *  - partycje logiczne: META/super_def.<nv_id>.json (nv_id z version_info.txt) - nazwy i pliki obrazow (sparse -> surowe),
 *  - nigdy: partycje z danymi tego egzemplarza (persist, modemst, fsg, devinfo, frp, userdata...) i GPT,
 *  - sumy: kazdy plik sprawdzany z all_files_checksum.txt (MD5) w trakcie kopiowania - uszkodzony ZIP = przerwanie,
 *  - jako baza: partycje, ktorych pelne OTA tego telefonu nie wgrywa (oplusstanvbk z konfiguracja NV/5G, apdp...), ida do
 *    _TYLKO_EDL - mix z taka baza wgrywa to samo, co z bazy rozpakowanej z OTA,
 *  - ARB: indeks anti-rollback kazdego podpisanego obrazu ELF (metadane OEM segmentu HASH, jak arbextract) porownany
 *    z tym samym obrazem bazy (albo z xbl_config bazy) - nizszy albo nieporownywalny = obraz odlozony do _POMINIETE_ARB
 *    (bezpiecznik Qualcomma moze juz miec wyzsza wartosc i telefon nie wystartuje). Obrazy bez podpisu ELF (modem w FAT,
 *    boot, dtbo, splash...) nie sa sprawdzane przez bezpiecznik lancucha startu - wchodza zawsze.
 */
class ServicePackage(
    private val log: (String) -> Unit,
    private val step: (String) -> Unit,
    private val progress: (Long, Long) -> Unit,
) {
    class Result(val out: File, val version: String, val firmwareSkipped: Boolean)

    /**
     * [outDir] - jawny folder wyjsciowy (inaczej outParent/<wersja>); [checkArb] - sprawdzanie ARB (dawca: nie, jego
     * firmware nie jest wgrywane); [asBase] - jak baza z OTA (partycje spoza OTA -> _TYLKO_EDL); [otaNames] - partycje
     * fizyczne pelnego OTA tego telefonu (z bazy rozpakowanej z OTA), null = odkladane tylko [EDL_ONLY];
     * [marker] - tresc extract_ok.txt (nazwa pliku zrodlowego); [kind] - nazwa w logu.
     */
    class Options(
        val outDir: File? = null,
        val checkArb: Boolean = true,
        val asBase: Boolean = false,
        val otaNames: Set<String>? = null,
        val marker: String? = null,
        val kind: String? = null,
        /** Pliki pakietu do pominiecia (niedokonczone pobieranie - leza w brakujacych kawalkach). */
        val skip: Set<String> = emptySet(),
    )

    companion object {
        /** Partycje z danymi egzemplarza / stanem - nie zapisywac nigdy (dokladnie albo prefiks z "*"). */
        private val NEVER = listOf("persist", "vm-persist", "userdata", "metadata", "super", "misc", "frp", "devinfo",
            "modemst1", "modemst2", "fsg", "fsc", "ssd", "keystore", "oplusreserve*", "logfs", "logdump", "rawdump", "secdata",
            "spunvm", "uefivarstore", "limits*", "last_parti", "primarygpt", "backupgpt", "cdrom", "ocdt", "param", "carrier",
            // fabryczne: dane bezpieczenstwa linii produkcyjnej i oprogramowanie pamieci UFS/eMMC
            "sec", "sec_smt", "emmc_fw*", "ufs_fw*")
        private fun matches(list: List<String>, n: String) = list.any { if (it.endsWith("*")) n.startsWith(it.dropLast(1)) else n == it }
        /** Partycja z danymi egzemplarza / stanem, ktorej nie wolno zapisywac (nazwa bez _a/_b). */
        fun neverFlash(name: String) = matches(NEVER, name.lowercase().removeSuffix("_a").removeSuffix("_b"))

        /** Bez bazy z OTA do porownania: partycje, ktorych pelne OTA OPLUS nie zawiera (konfiguracja NV/regionu - 5G, polityka debugowania). */
        val EDL_ONLY = setOf("oplusstanvbk", "apdp")
        private val RAWPROG = Regex("IMAGES/rawprogram\\d+\\.xml", RegexOption.IGNORE_CASE)

        /**
         * Obrazy odlozone przy rozpakowaniu do _POMINIETE_ARB (brak porownania albo nizszy ARB) - ponowne sprawdzenie
         * wzgledem [ref]: folderu bazy z firmware, ktore jest teraz w telefonie, albo partycji pobranych z serwera
         * (<GRUPA>/<nazwa>.img, takze _POMINIETE_ARB i pliki bez grupy). ARB >= odniesienia (tego samego obrazu, a gdy go
         * nie ma - xbl_config) wraca do swojej grupy; nizszy albo bez odniesienia zostaje. Zwraca (przywrocone, zostaly).
         */
        fun recheckArb(base: File, ref: File, log: (String) -> Unit): Pair<List<String>, List<String>> {
            val bc = base.canonicalPath; val rc = ref.canonicalPath
            if (rc == bc || rc.startsWith(bc + File.separator) || bc.startsWith(rc + File.separator))
                throw IOException(tr("Odniesieniem musi byc inny folder niz sama baza (firmware, ktore jest teraz w telefonie)",
                    "The reference must be a folder other than the base itself (the firmware now on the phone)",
                    "Эталоном должна быть другая папка, не сама база (прошивка, что сейчас в телефоне)"))
            val refs = ref.walkTopDown().maxDepth(4).filter { it.isFile && it.name.endsWith(".img", true) }
                .groupBy { it.name.substringBeforeLast('.').removeSuffix("_a").lowercase() }
            val refVer = File(ref, "franken_service.txt").takeIf { it.isFile }?.readLines()?.firstOrNull { it.startsWith("version=") }?.substringAfter('=')
            return recheckArb(base, ref.name, refVer, { n -> refs[n.lowercase()]?.firstNotNullOfOrNull { arbIndex(it) } }, log)
        }

        /**
         * Odniesienie z pakietu EDL (ZIP albo folder z IMAGES/rawprogram*.xml) bez rozpakowania: obraz partycji
         * kopiowany do [tmp] tylko na czas odczytu ARB.
         */
        fun recheckArb(base: File, ref: PkgSource, tmp: File, log: (String) -> Unit): Pair<List<String>, List<String>> {
            val tag = Regex("<program\\b[^>]*>", RegexOption.IGNORE_CASE)
            fun attr(t: String, k: String) = Regex("\\b$k\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)?.trim() ?: ""
            val files = ref.files()
            val map = HashMap<String, String>()
            for (x in files.filter { RAWPROG.matches(it) }.sortedBy { it.lowercase() }) for (m in tag.findAll(ref.text(x))) {
                val label = attr(m.value, "label"); val file = attr(m.value, "filename")
                if (label.isEmpty() || file.isEmpty()) continue
                val path = "IMAGES/" + file.replace('\\', '/')
                if (ref.has(path)) map.putIfAbsent(label.lowercase().removeSuffix("_a").removeSuffix("_b"), path)
            }
            val refVer = files.firstOrNull { it.equals("version_info.txt", true) }?.let { vi ->
                Regex("\"version_name\"\\s*:\\s*\"([^\"]+)\"").find(ref.text(vi))?.groupValues?.get(1) }
            val cache = HashMap<String, Int>()
            val none = HashSet<String>()
            fun refArb(n: String): Int? {
                val k = n.lowercase()
                cache[k]?.let { return it }
                if (k in none) return null
                val p = map[k]
                val a = if (p == null || ref.size(p) > (256L shl 20)) null else {
                    tmp.mkdirs()
                    val f = File(tmp, "$k.img")
                    try { ref.open(p).use { i -> f.outputStream().use { o -> i.copyTo(o) } }; arbIndex(f) } finally { f.delete() }
                }
                if (a == null) none += k else cache[k] = a
                return a
            }
            return recheckArb(base, ref.label.substringAfterLast('/'), refVer, ::refArb, log)
        }

        private fun recheckArb(base: File, refName: String, refVer: String?, refArb: (String) -> Int?, log: (String) -> Unit): Pair<List<String>, List<String>> {
            val baseVer = File(base, "franken_service.txt").takeIf { it.isFile }?.readLines()?.firstOrNull { it.startsWith("version=") }?.substringAfter('=')
            if (refVer != null && baseVer != null && refVer == baseVer)
                throw IOException(tr("$refName to ta sama wersja co baza ($baseVer) - odniesieniem ma byc firmware, ktore jest teraz w telefonie",
                    "$refName is the same version as the base ($baseVer) - the reference must be the firmware now on the phone",
                    "$refName - та же версия, что и база ($baseVer) - эталоном должна быть прошивка, что сейчас в телефоне"))
            val aside = File(base, "_POMINIETE_ARB")
            val files = aside.walkTopDown().filter { it.isFile && it.name.endsWith(".img") }.toList()
            if (files.isEmpty()) return emptyList<String>() to emptyList()
            val refXbl = refArb("xbl_config")
            if (refXbl == null && files.none { refArb(it.name.removeSuffix(".img")) != null })
                throw IOException(tr("$refName: brak podpisanych obrazow firmware (xbl_config, xbl, tz...) do porownania",
                    "$refName: no signed firmware images (xbl_config, xbl, tz...) to compare with",
                    "$refName: нет подписанных образов прошивки (xbl_config, xbl, tz...) для сравнения"))
            val ref = File(refName)
            val back = ArrayList<String>(); val up = ArrayList<String>(); val kept = ArrayList<String>()
            for (f in files.sortedBy { it.name }) {
                val n = f.name.removeSuffix(".img"); val g = f.parentFile!!.name
                val a = arbIndex(f)
                val b = refArb(n) ?: refXbl
                when {
                    a == null || b == null -> kept += "$n (" + tr("brak odniesienia", "no reference", "нет эталона") + ")"
                    a < b -> kept += "$n (ARB $a < $b)"
                    else -> {
                        val t = File(base, "$g/$n.img"); t.parentFile?.mkdirs()
                        if (!f.renameTo(t)) { f.copyTo(t, overwrite = true); f.delete() }
                        back += n
                        if (a > b) up += "$n ($b -> $a)"
                    }
                }
            }
            aside.walkBottomUp().filter { it.isDirectory && it.list()?.isEmpty() == true }.forEach { it.delete() }
            log(tr("ARB wzgledem ${ref.name}: przywrocone ${back.size}" + (if (back.isNotEmpty()) " (${back.joinToString()})" else ""),
                "ARB against ${ref.name}: restored ${back.size}" + (if (back.isNotEmpty()) " (${back.joinToString()})" else ""),
                "ARB относительно ${ref.name}: возвращено ${back.size}" + (if (back.isNotEmpty()) " (${back.joinToString()})" else "")))
            if (up.isNotEmpty()) log(tr("  WYZSZE niz w telefonie - po wgraniu bezpiecznik podniesie sie na stale: ${up.joinToString()}",
                "  HIGHER than on the phone - flashing raises the fuse for good: ${up.joinToString()}",
                "  ВЫШЕ, чем в телефоне - после прошивки предохранитель поднимется навсегда: ${up.joinToString()}"))
            if (kept.isNotEmpty()) log(tr("  zostaja w _POMINIETE_ARB (mix ich nie wgra, zostanie firmware z telefonu): ${kept.joinToString()}",
                "  stay in _POMINIETE_ARB (the mix won't flash them, the phone's firmware stays): ${kept.joinToString()}",
                "  остаются в _POMINIETE_ARB (микс их не прошьёт, останется прошивка телефона): ${kept.joinToString()}"))
            File(base, "franken_service.txt").takeIf { it.isFile }?.appendText("arb_recheck=${ref.name}\narb_restored=${back.joinToString(",")}\n")
            return back to kept
        }

        /**
         * Indeks anti-rollback obrazu Qualcomm (ELF64, secboot z metadanymi): ostatni niepusty segment PT_NULL = HASH,
         * naglowek {version, common, qti, oem, hash_table, ...} (36 B), metadane OEM: major, minor, anti_rollback.
         */
        fun arbIndex(f: File): Int? = try {
            RandomAccessFile(f, "r").use { r ->
                val h = ByteArray(64); r.readFully(h)
                if (h[0] != 0x7F.toByte() || h[1] != 'E'.code.toByte() || h[4] != 2.toByte() || h[5] != 1.toByte()) return null
                fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
                fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
                fun u64(b: ByteArray, o: Int) = u32(b, o) or (u32(b, o + 4) shl 32)
                val phOff = u64(h, 0x20); val phSize = u16(h, 0x36); val phNum = u16(h, 0x38)
                if (phSize < 56 || phNum == 0) return null
                var segOff = 0L; var segSize = 0L
                for (i in phNum - 1 downTo 0) {
                    val ph = ByteArray(56); r.seek(phOff + i.toLong() * phSize); r.readFully(ph)
                    if (u32(ph, 0) == 0L && u64(ph, 0x20) > 0) { segOff = u64(ph, 0x08); segSize = u64(ph, 0x20); break }
                }
                if (segSize <= 0 || segSize > 1 shl 20 || segOff + segSize > r.length()) return null
                val s = ByteArray(segSize.toInt()); r.seek(segOff); r.readFully(s)
                var o = 0
                while (o < 0x1000 && o + 36 <= s.size) {
                    val ver = u32(s, o); val common = u32(s, o + 4); val qti = u32(s, o + 8); val oem = u32(s, o + 12); val ht = u32(s, o + 16)
                    if (ver in 1..10 && common <= 0x1000 && oem in 12..0x4000 && ht <= 0x4000 && o + 36 + common + qti + oem <= s.size) {
                        val m = (o + 36 + common + qti).toInt()
                        return u32(s, m + 8).toInt()
                    }
                    o += 4
                }
                null
            }
        } catch (_: Exception) { null }

        /** Folder wyglada na pakiet serwisowy OPLUS. */
        fun looksLike(root: File) = File(root, "IMAGES").isDirectory && File(root, "META").isDirectory &&
            (File(root, "IMAGES").listFiles { f -> f.name.startsWith("rawprogram") }?.isNotEmpty() == true)

        fun looksLike(src: PkgSource): Boolean {
            val fs = src.files()
            return fs.any { RAWPROG.matches(it) } && fs.any { it.startsWith("META/", true) }
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    fun convert(root: File, outParent: File, base: File?): Result = FolderSource(root).use { convert(it, outParent, base, Options()) }

    fun convert(src: PkgSource, outParent: File, base: File?, o: Options): Result {
        val kind = o.kind ?: tr("Pakiet serwisowy", "Service package", "Сервисный пакет")
        if (!looksLike(src)) throw IOException(tr("To nie jest pakiet EDL OPLUS (brak IMAGES/rawprogram*.xml i META)",
            "Not an OPLUS EDL package (no IMAGES/rawprogram*.xml and META)", "Это не пакет EDL OPLUS (нет IMAGES/rawprogram*.xml и META)"))
        val files = src.files()
        val skipLc = o.skip.map { it.replace('\\', '/').lowercase() }.toSet()
        fun skipped(p: String) = p.replace('\\', '/').lowercase() in skipLc
        // metadane pakietu musza byc cale - bez nich nie wiadomo, co gdzie wgrac
        (listOf("version_info.txt", "all_files_checksum.txt") + files.filter { RAWPROG.matches(it) || it.startsWith("META/", true) })
            .firstOrNull { skipped(it) }?.let {
                throw IOException(tr("$it lezy w brakujacym kawalku pobierania - bez niego nie da sie rozpakowac; dokoncz pobieranie (nowy link albo inne zrodlo)",
                    "$it is in a missing download chunk - can't extract without it; finish the download (new link or another source)",
                    "$it находится в недостающей части загрузки - без него распаковать нельзя; докачайте файл"))
            }
        // --- wersja i nv_id ---
        val vi = if (src.has("version_info.txt")) src.text("version_info.txt") else null
        fun viField(k: String) = vi?.let { Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
        val version = viField("version_name") ?: src.label.substringAfterLast('/').removeSuffix(".zip").removeSuffix(".ZIP")
        val nv = viField("nv_id")
        log("$kind: $version" + (nv?.let { ", nv $it" } ?: "") + (viField("platform")?.let { ", $it" } ?: ""))
        files.firstOrNull { it.startsWith("OTA/", true) && it.count { c -> c == '/' } == 1 && it.endsWith(".zip", true) }?.let {
            log(tr("  w folderze OTA jest ${it.substringAfter('/')} - to pelne OTA, mozna go tez uzyc wprost (zakladka OTA)",
                "  the OTA folder has ${it.substringAfter('/')} - a full OTA, it can also be used directly (OTA tab)",
                "  в папке OTA есть ${it.substringAfter('/')} - полная OTA, её можно использовать напрямую (вкладка OTA)"))
        }
        // --- sumy MD5 pakietu ---
        val md5 = HashMap<String, String>()
        if (src.has("all_files_checksum.txt")) {
            val rx = Regex("^([0-9a-fA-F]{32})\\s+\\*?(.+?)\\s*$")
            src.text("all_files_checksum.txt").lineSequence().forEach { l ->
                rx.find(l)?.let { md5[it.groupValues[2].replace('\\', '/').lowercase()] = it.groupValues[1].lowercase() }
            }
        }
        log(if (md5.isNotEmpty()) tr("  sumy MD5: all_files_checksum.txt (${md5.size}) - kazdy plik sprawdzany przy kopiowaniu",
                "  MD5 sums: all_files_checksum.txt (${md5.size}) - every file checked while copying",
                "  суммы MD5: all_files_checksum.txt (${md5.size}) - каждый файл проверяется при копировании")
            else tr("  brak all_files_checksum.txt - pliki bez sprawdzania sum", "  no all_files_checksum.txt - files not checksummed",
                "  нет all_files_checksum.txt - файлы без проверки сумм"))
        // --- uklad super ---
        val defs = files.filter { it.startsWith("META/", true) && it.substringAfterLast('/').let { n -> n.startsWith("super_def") && n.endsWith(".json") } }.sorted()
        val defPath = defs.firstOrNull { nv != null && it.equals("META/super_def.$nv.json", true) } ?: defs.firstOrNull { it.equals("META/super_def.json", true) } ?: defs.lastOrNull()
            ?: throw IOException(tr("Brak META/super_def*.json", "No META/super_def*.json", "Нет META/super_def*.json"))
        val defName = defPath.substringAfterLast('/')
        val def = JSONObject(src.text(defPath))
        val logical = LinkedHashMap<String, String>()
        val skipLogical = HashSet<String>()
        val parts = def.optJSONArray("partitions")
        for (i in 0 until (parts?.length() ?: 0)) {
            val p = parts!!.getJSONObject(i)
            val name = p.optString("name").removeSuffix("_a").removeSuffix("_b")
            val path = p.optString("path").replace('\\', '/').removePrefix("./")
            if (name.isEmpty() || name in logical || name in skipLogical) continue
            if (path.isEmpty()) { if (!p.optString("name").endsWith("_b")) skipLogical += name; continue }
            if (src.has(path)) logical[name] = path
            else log(tr("  super: $name - brak pliku $path", "  super: $name - missing $path", "  super: $name - нет файла $path"))
        }
        if (logical.isEmpty()) throw IOException(tr("$defName: brak partycji z plikami", "$defName: no partitions with files", "$defName: нет разделов с файлами"))
        val lost = ArrayList<String>()
        for (n in logical.filterValues { skipped(it) }.keys.toList()) { logical.remove(n); lost += n }
        log(tr("  super: $defName - ${logical.size} partycji: ${logical.keys.joinToString()}",
            "  super: $defName - ${logical.size} partitions: ${logical.keys.joinToString()}",
            "  super: $defName - ${logical.size} разделов: ${logical.keys.joinToString()}"))
        // --- partycje fizyczne z rawprogram ---
        val phys = LinkedHashMap<String, String>()
        val never = LinkedHashSet<String>()
        val progs = files.filter { RAWPROG.matches(it) }.sortedBy { it.lowercase() }
        val tag = Regex("<program\\b[^>]*>", RegexOption.IGNORE_CASE)
        fun attr(t: String, k: String) = Regex("\\b$k\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)?.trim() ?: ""
        for (x in progs) for (m in tag.findAll(src.text(x))) {
            val label = attr(m.value, "label"); val file = attr(m.value, "filename")
            if (label.isEmpty() || file.isEmpty()) continue
            val n = label.lowercase().removeSuffix("_a").removeSuffix("_b")
            val path = "IMAGES/" + file.replace('\\', '/')
            if (!src.has(path)) continue
            when {
                n in logical || n in skipLogical || n == "super" || file.startsWith("gpt_") || file.startsWith("zeros") -> {}
                matches(NEVER, n) -> never += n
                else -> phys.putIfAbsent(n, path)
            }
        }
        if (phys.isEmpty()) throw IOException(tr("rawprogram*.xml: brak partycji z plikami", "rawprogram*.xml: no partitions with files", "rawprogram*.xml: нет разделов с файлами"))
        for (n in phys.filterValues { skipped(it) }.keys.toList()) { phys.remove(n); lost += n }
        if (lost.isNotEmpty()) log(tr("  NIEPELNE POBIERANIE - pominiete (ich pliki leza w brakujacych kawalkach): ${lost.joinToString()}. Reszta cala, sprawdzana sumami MD5",
            "  INCOMPLETE DOWNLOAD - skipped (their files are in missing chunks): ${lost.joinToString()}. The rest is complete, MD5-checked",
            "  НЕПОЛНАЯ ЗАГРУЗКА - пропущены (их файлы в недостающих частях): ${lost.joinToString()}. Остальное целое, проверяется MD5"))
        if (never.isNotEmpty()) log(tr("  pominiete zawsze (dane tego telefonu): ${never.joinToString()}", "  always skipped (this phone's data): ${never.joinToString()}",
            "  всегда пропущены (данные этого телефона): ${never.joinToString()}"))
        // --- jako baza: tylko to, co wgrywa pelne OTA ---
        val edlOnly = LinkedHashSet<String>()
        if (o.asBase) for (n in phys.keys) if (o.otaNames?.let { n !in it } ?: (n in EDL_ONLY)) edlOnly += n
        if (edlOnly.isNotEmpty()) log(tr("  _TYLKO_EDL (pelne OTA ich nie wgrywa, mix z ta baza tez nie): ${edlOnly.joinToString()}" +
                (if ("oplusstanvbk" in edlOnly) " - konfiguracja NV/5G w telefonie zostaje" else ""),
            "  _TYLKO_EDL (a full OTA doesn't flash them, neither will a mix on this base): ${edlOnly.joinToString()}" +
                (if ("oplusstanvbk" in edlOnly) " - the phone's NV/5G config stays" else ""),
            "  _TYLKO_EDL (полная OTA их не прошивает, микс на этой базе тоже): ${edlOnly.joinToString()}" +
                (if ("oplusstanvbk" in edlOnly) " - конфигурация NV/5G в телефоне сохраняется" else "")))
        // --- miejsce ---
        val dynSet = logical.keys
        fun rawLen(path: String): Long = try {
            src.open(path).use { i ->
                val h = ByteArray(28); var r = 0
                while (r < 28) { val k = i.read(h, r, 28 - r); if (k < 0) break; r += k }
                if (r == 28) SparseRaw.headerRawSize(h).takeIf { it >= 0 } else null
            }
        } catch (_: Exception) { null } ?: src.size(path)
        val sizes = logical.values.sumOf { rawLen(it) } + phys.values.sumOf { src.size(it) }
        val out = o.outDir ?: File(outParent, version.replace(Regex("[^A-Za-z0-9._()-]"), "_"))
        val parent = out.absoluteFile.parentFile ?: outParent
        parent.mkdirs()
        if (parent.usableSpace < sizes + (512L shl 20)) throw IOException(tr("Za malo miejsca: potrzeba ${sizes shr 20} MB", "Not enough space: ${sizes shr 20} MB needed",
            "Недостаточно места: нужно ${sizes shr 20} МБ"))
        out.deleteRecursively(); out.mkdirs()
        var done = 0L
        var md5Ok = 0
        val t0 = System.currentTimeMillis()
        fun put(path: String, dst: File) {
            dst.parentFile?.mkdirs()
            val start = done
            val exp = md5[path.lowercase()]
            /** Jedno przejscie: obraz (sparse -> raw albo kopia) do [dst]; zwraca MD5 calego pliku z pakietu. */
            fun once(input: InputStream): String {
                val md = MessageDigest.getInstance("MD5")
                BufferedInputStream(DigestStream(input, md), 1 shl 20).use { bin ->
                    bin.mark(64)
                    val h = ByteArray(4); var hn = 0
                    while (hn < 4) { val k = bin.read(h, hn, 4 - hn); if (k < 0) break; hn += k }
                    bin.reset()
                    if (hn == 4 && SparseRaw.isSparseHeader(h)) SparseRaw.toRaw(bin, path, dst) { d, _ -> progress(start + d, sizes) }
                    else dst.outputStream().use { os ->
                        val b = ByteArray(1 shl 20); var w = 0L
                        while (true) { val n = bin.read(b); if (n < 0) break; os.write(b, 0, n); w += n; progress(start + w, sizes) }
                    }
                    // suma z calego pliku pakietu (takze bajty za ostatnim fragmentem sparse)
                    val sink = ByteArray(1 shl 16)
                    while (bin.read(sink) >= 0) { }
                }
                return hex(md.digest())
            }
            var err: IOException? = null
            var got: String? = try { once(src.open(path)) } catch (e: IOException) { err = e; null }
            if (err != null || (exp != null && got != exp)) {
                val first = err?.message ?: tr("zla suma MD5 ($got)", "bad MD5 ($got)", "неверная MD5 ($got)")
                val alt = try { src.openAlt(path) } catch (_: Exception) { null }
                if (alt != null) {
                    log(tr("  $path: $first - czytam ponownie systemowym czytnikiem ZIP", "  $path: $first - reading again with the system ZIP reader",
                        "  $path: $first - читаю заново системным ZIP"))
                    done = start; progress(done, sizes)
                    err = null
                    got = try { once(alt) } catch (e: IOException) { err = e; null }
                    if (err == null && (exp == null || got == exp)) log(tr("  $path: systemowy czytnik ZIP - dobrze, suma zgodna", "  $path: system ZIP reader - fine, checksum OK",
                        "  $path: системный ZIP - нормально, сумма совпадает"))
                }
            }
            val e2 = err
            if (e2 != null || (exp != null && got != exp)) {
                // diagnoza: czy same dane pliku w pakiecie sa cale (MD5 surowych bajtow)
                val raw = try {
                    src.open(path).use { i ->
                        val md = MessageDigest.getInstance("MD5"); val b = ByteArray(1 shl 20)
                        while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) }
                        hex(md.digest())
                    }
                } catch (_: Exception) { null }
                val info = (src as? ZipSource)?.let { " [" + it.describe(path) + "]" } ?: ""
                throw IOException(when {
                    exp != null && raw != null && raw != exp -> tr(
                        "PLIK USZKODZONY w pakiecie: $path$info - suma MD5 $raw, a w pakiecie $exp" + (if (e2 != null) " (${e2.message})" else "") + ". Pakiet pobrany z bledem - pobierz go ponownie",
                        "DAMAGED FILE in the package: $path$info - MD5 $raw, the package says $exp" + (if (e2 != null) " (${e2.message})" else "") + ". The package was downloaded with errors - download it again",
                        "ПОВРЕЖДЁННЫЙ ФАЙЛ в пакете: $path$info - MD5 $raw, в пакете $exp" + (if (e2 != null) " (${e2.message})" else "") + ". Пакет скачан с ошибками - скачайте заново")
                    e2 != null && exp != null && raw == exp -> tr("$path$info: dane pliku cale (MD5 zgodne), ale: ${e2.message}",
                        "$path$info: the file data is intact (MD5 OK), but: ${e2.message}", "$path$info: данные файла целые (MD5 совпадает), но: ${e2.message}")
                    e2 != null -> tr("$path$info: ${e2.message}", "$path$info: ${e2.message}", "$path$info: ${e2.message}")
                    else -> tr("ZLA SUMA MD5: $path$info ($got, w pakiecie $exp) - plik uszkodzony, pobierz pakiet ponownie",
                        "BAD MD5: $path$info ($got, package says $exp) - damaged file, download the package again",
                        "НЕВЕРНАЯ MD5: $path$info ($got, в пакете $exp) - файл повреждён, скачайте пакет заново")
                })
            }
            done = start + dst.length()
            progress(done, sizes)
            if (exp != null) md5Ok++
        }
        val physGroup = LinkedHashMap<String, String>()
        try {
            step("$kind: " + tr("partycje fizyczne", "physical partitions", "физические разделы"))
            for ((n, path) in phys) {
                val g = Classifier.folder(n, dynSet)
                val dir = if (n in edlOnly) "_TYLKO_EDL/$g" else g
                put(path, File(out, "$dir/$n.img"))
                if (n !in edlOnly) physGroup[n] = g
            }
            step("$kind: " + tr("super (sparse -> surowe)", "super (sparse -> raw)", "super (sparse -> raw)"))
            for ((n, path) in logical) put(path, File(out, "SYSTEM/$n.img"))
        } catch (e: Exception) {
            out.deleteRecursively()
            throw e
        }
        val secs = ((System.currentTimeMillis() - t0) / 1000.0).coerceAtLeast(0.001)
        log(tr("  zapis %.1f MB/s".format(done / secs / (1 shl 20)), "  write %.1f MB/s".format(done / secs / (1 shl 20)), "  запись %.1f МБ/с".format(done / secs / (1 shl 20))) +
            (if (md5.isNotEmpty()) tr(", sumy MD5 zgodne: $md5Ok", ", MD5 sums OK: $md5Ok", ", суммы MD5 совпадают: $md5Ok") else ""))
        // --- ARB: kazdy podpisany obraz pakietu vs ten sam obraz bazy (albo xbl_config bazy) ---
        val arbSkip = LinkedHashMap<String, String>()   // nazwa -> powod
        var baseXblArb: Int? = null
        if (o.checkArb) {
            fun baseFile(n: String) = base?.let { b -> listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER").flatMap { g -> listOf("$g/$n.img", "$g/${n}_a.img") }
                .map { File(b, it) }.firstOrNull { it.isFile } }
            baseXblArb = baseFile("xbl_config")?.let { arbIndex(it) }
            val arbUp = ArrayList<String>()
            var arbOk = 0
            for ((n, g) in physGroup) {
                val a = arbIndex(File(out, "$g/$n.img")) ?: continue      // bez podpisu ELF z metadanymi - bezpiecznik go nie dotyczy
                val b = baseFile(n)?.let { arbIndex(it) } ?: baseXblArb
                when {
                    b == null -> arbSkip[n] = "ARB $a, " + tr("brak porownania z baza", "no base to compare", "нет сравнения с базой")
                    a < b -> arbSkip[n] = "ARB $a < $b"
                    a > b -> { arbUp += "$n ($b -> $a)"; arbOk++ }
                    else -> arbOk++
                }
            }
            for (n in arbSkip.keys) {
                val g = physGroup.getValue(n)
                val f = File(out, "$g/$n.img"); val t = File(out, "_POMINIETE_ARB/$g/$n.img")
                t.parentFile?.mkdirs()
                if (!f.renameTo(t)) { f.copyTo(t, overwrite = true); f.delete() }
            }
            log(tr("  ARB (podpisane obrazy): zgodne z baza $arbOk" + (if (arbUp.isNotEmpty()) ", WYZSZE niz baza (bezpiecznik podniesie sie na stale): ${arbUp.joinToString()}" else "") +
                    (if (arbSkip.isNotEmpty()) "; odlozone do _POMINIETE_ARB: ${arbSkip.entries.joinToString { "${it.key} (${it.value})" }}" else ""),
                "  ARB (signed images): matching the base $arbOk" + (if (arbUp.isNotEmpty()) ", HIGHER than the base (the fuse goes up for good): ${arbUp.joinToString()}" else "") +
                    (if (arbSkip.isNotEmpty()) "; set aside in _POMINIETE_ARB: ${arbSkip.entries.joinToString { "${it.key} (${it.value})" }}" else ""),
                "  ARB (подписанные образы): совпадают с базой $arbOk" + (if (arbUp.isNotEmpty()) ", ВЫШЕ базы: ${arbUp.joinToString()}" else "") +
                    (if (arbSkip.isNotEmpty()) "; отложены в _POMINIETE_ARB: ${arbSkip.entries.joinToString { "${it.key} (${it.value})" }}" else "")))
            if (base == null) log(if (o.asBase)
                tr("  UWAGA: brak bazy do porownania ARB - podpisane obrazy (xbl, abl, tz...) odlozone; mix z ta baza ich nie wgra (zostaje firmware z telefonu). Bez ponownego rozpakowania: Narzedzia -> ARB: porownaj odlozone obrazy (folder bazy z firmware, ktore masz w telefonie, albo partycje pobrane z serwera)",
                    "  WARNING: no base to compare ARB - signed images (xbl, abl, tz...) set aside; a mix on this base won't flash them (the phone keeps its firmware). Without extracting again: Tools -> ARB: compare set-aside images (a base folder with the firmware your phone runs, or partitions downloaded from the server)",
                    "  ВНИМАНИЕ: нет базы для сравнения ARB - подписанные образы (xbl, abl, tz...) отложены; микс на этой базе их не прошьёт. Без повторной распаковки: Инструменты -> ARB: сравнить отложенные образы")
            else tr("  UWAGA: nie wybrano folderu bazy - podpisane obrazy (xbl, abl, tz...) odlozone. Wybierz baze (rozpakowane OTA, ktore masz w telefonie) i powtorz, zeby weszly",
                "  WARNING: no base folder - signed images (xbl, abl, tz...) set aside. Pick the base (extracted OTA you run) and repeat to include them",
                "  ВНИМАНИЕ: не выбрана папка базы - подписанные образы (xbl, abl, tz...) отложены. Выберите базу и повторите"))
            else if (o.asBase && arbSkip.isNotEmpty()) log(tr("  UWAGA: czesc firmware odlozona - mix wgra mieszanke (reszta zostaje z telefonu). Bezpieczniej: baza z tym samym ARB co telefon",
                "  WARNING: part of the firmware set aside - a mix will flash a blend (the rest stays from the phone). Safer: a base with the same ARB as the phone",
                "  ВНИМАНИЕ: часть прошивки отложена - микс прошьёт смесь. Надёжнее: база с тем же ARB, что и телефон"))
        }
        // --- pliki pomocnicze ---
        src.open(defPath).use { i -> File(out, "super_def.json").outputStream().use { i.copyTo(it) } }
        File(out, "franken_service.txt").writeText("source=${src.label}\nversion=$version\nnv=${nv ?: ""}\nsuper_def=$defName\n" +
            "arb_base_xbl_config=${baseXblArb ?: ""}\narb_skipped=${arbSkip.keys.joinToString(",")}\nedl_only=${edlOnly.joinToString(",")}\n" +
            "incomplete=${lost.joinToString(",")}\n")
        if (lost.isNotEmpty()) File(out, "_NIEPELNE.txt").writeText(tr("Niedokonczone pobieranie pakietu - brak partycji: ", "Incomplete package download - missing partitions: ",
            "Неполная загрузка пакета - нет разделов: ") + lost.joinToString(", ") + "\n")
        o.marker?.let { File(out, "extract_ok.txt").writeText("$it\n") }
        val counts = out.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.flatMap { d ->
            if (d.name.startsWith("_")) d.listFiles { f -> f.isDirectory }.orEmpty().map { "${d.name}/${it.name}" to (it.listFiles()?.size ?: 0) }
            else listOf(d.name to (d.listFiles()?.size ?: 0))
        }.filter { it.second > 0 }
        val stanvbk = "oplusstanvbk" in physGroup && "oplusstanvbk" !in arbSkip
        log(tr("  gotowe: ${counts.joinToString { "${it.first} ${it.second}" }}" +
                (if (stanvbk) " (z oplusstanvbk z pakietu - konfiguracja regionu/NV wraca do fabrycznej, zmiany 5G trzeba powtorzyc)" else ""),
            "  done: ${counts.joinToString { "${it.first} ${it.second}" }}" +
                (if (stanvbk) " (with the package's oplusstanvbk - region/NV config back to factory, 5G changes must be redone)" else ""),
            "  готово: ${counts.joinToString { "${it.first} ${it.second}" }}"))
        return Result(out, version, arbSkip.isNotEmpty())
    }
}
