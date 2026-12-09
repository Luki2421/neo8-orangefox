package pl.luki.frankenflasher.franken

import org.json.JSONObject
import pl.luki.frankenflasher.ota.Classifier
import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Pakiet serwisowy OPLUS (rozpakowany OFP: IMAGES/, META/, version_info.txt, all_files_checksum.txt) -> folder w ukladzie
 * Frankena (CRITICAL/EXTRA/MODEM/BOOTLOADER/SYSTEM + super_def.json), z ktorego Super flasher / hybrid ZIP robi pakiet
 * do recovery albo fastboot.
 *
 *  - partycje fizyczne: IMAGES/rawprogram{N}.xml (label -> plik; ta sama mapa co narzedzie fabryczne w EDL),
 *  - partycje logiczne: META/super_def.<nv_id>.json (nv_id z version_info.txt) - nazwy i pliki obrazow (sparse -> surowe),
 *  - nigdy: partycje z danymi tego egzemplarza (persist, modemst, fsg, devinfo, frp, userdata...) i GPT,
 *  - ARB: indeks anti-rollback z xbl_config (metadane OEM segmentu HASH, jak arbextract) porownany z baza - starszy niz
 *    w bazie = oprogramowanie ukladowe (CRITICAL/EXTRA/MODEM) odlozone do _POMINIETE_ARB (bezpiecznik Qualcomma moze juz
 *    miec wyzsza wartosc i telefon nie wystartuje).
 */
class ServicePackage(
    private val log: (String) -> Unit,
    private val step: (String) -> Unit,
    private val progress: (Long, Long) -> Unit,
) {
    class Result(val out: File, val version: String, val firmwareSkipped: Boolean)

    companion object {
        /** Partycje z danymi egzemplarza / stanem - nie zapisywac nigdy (dokladnie albo prefiks z "*"). */
        private val NEVER = listOf("persist", "vm-persist", "userdata", "metadata", "super", "misc", "frp", "devinfo",
            "modemst1", "modemst2", "fsg", "fsc", "ssd", "keystore", "oplusreserve*", "logfs", "logdump", "rawdump", "secdata",
            "spunvm", "uefivarstore", "limits*", "last_parti", "primarygpt", "backupgpt", "cdrom", "ocdt", "param", "carrier",
            // fabryczne: dane bezpieczenstwa linii produkcyjnej i oprogramowanie pamieci UFS/eMMC
            "sec", "sec_smt", "emmc_fw*", "ufs_fw*")
        /** Zapisywane tylko swiadomie (folder _POMINIETE): konfiguracja regionu/NV (zmiany 5G) i polityka debugowania. */
        private val OPTIONAL = mapOf("oplusstanvbk" to "konfiguracja regionu/NV (nadpisalaby np. zmiany 5G)",
            "apdp" to "polityka debugowania Qualcomma (nie ma jej w OTA)")

        private fun matches(list: List<String>, n: String) = list.any { if (it.endsWith("*")) n.startsWith(it.dropLast(1)) else n == it }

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
    }

    fun convert(root: File, outParent: File, base: File?): Result {
        val images = File(root, "IMAGES"); val meta = File(root, "META")
        if (!looksLike(root)) throw IOException(tr("To nie jest pakiet serwisowy OPLUS (brak IMAGES/rawprogram*.xml i META)",
            "Not an OPLUS service package (no IMAGES/rawprogram*.xml and META)", "Это не сервисный пакет OPLUS (нет IMAGES/rawprogram*.xml и META)"))
        // --- wersja i nv_id ---
        val vi = File(root, "version_info.txt").takeIf { it.isFile }?.readText()
        fun viField(k: String) = vi?.let { Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
        val version = viField("version_name") ?: root.name
        val nv = viField("nv_id")
        log(tr("Pakiet serwisowy: $version" + (nv?.let { ", nv $it" } ?: "") + (viField("platform")?.let { ", $it" } ?: ""),
            "Service package: $version" + (nv?.let { ", nv $it" } ?: "") + (viField("platform")?.let { ", $it" } ?: ""),
            "Сервисный пакет: $version" + (nv?.let { ", nv $it" } ?: "") + (viField("platform")?.let { ", $it" } ?: "")))
        File(root, "OTA").listFiles { f -> f.isFile && f.name.endsWith(".zip", true) }?.firstOrNull()?.let {
            log(tr("  w folderze OTA jest ${it.name} - to pelne OTA, mozna go tez uzyc wprost (zakladka OTA)",
                "  the OTA folder has ${it.name} - a full OTA, it can also be used directly (OTA tab)",
                "  в папке OTA есть ${it.name} - полная OTA, её можно использовать напрямую (вкладка OTA)"))
        }
        // --- uklad super ---
        val defs = meta.listFiles { f -> f.name.startsWith("super_def") && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
        val defFile = defs.firstOrNull { nv != null && it.name == "super_def.$nv.json" } ?: defs.firstOrNull { it.name == "super_def.json" } ?: defs.lastOrNull()
            ?: throw IOException(tr("Brak META/super_def*.json", "No META/super_def*.json", "Нет META/super_def*.json"))
        val def = JSONObject(defFile.readText())
        val logical = LinkedHashMap<String, File>()
        val parts = def.optJSONArray("partitions")
        for (i in 0 until (parts?.length() ?: 0)) {
            val p = parts!!.getJSONObject(i)
            val name = p.optString("name").removeSuffix("_a").removeSuffix("_b")
            val path = p.optString("path")
            if (name.isEmpty() || name in logical) continue
            if (path.isEmpty()) { if (!p.optString("name").endsWith("_b")) logical.putIfAbsent(name, File("")); continue }
            File(root, path).takeIf { it.isFile }?.let { logical[name] = it }
                ?: log(tr("  super: $name - brak pliku $path", "  super: $name - missing $path", "  super: $name - нет файла $path"))
        }
        logical.entries.removeAll { it.value.path.isEmpty() }
        if (logical.isEmpty()) throw IOException(tr("${defFile.name}: brak partycji z plikami", "${defFile.name}: no partitions with files", "${defFile.name}: нет разделов с файлами"))
        log(tr("  super: ${defFile.name} - ${logical.size} partycji: ${logical.keys.joinToString()}",
            "  super: ${defFile.name} - ${logical.size} partitions: ${logical.keys.joinToString()}",
            "  super: ${defFile.name} - ${logical.size} разделов: ${logical.keys.joinToString()}"))
        // --- partycje fizyczne z rawprogram ---
        val phys = LinkedHashMap<String, File>()
        val never = LinkedHashSet<String>(); val optional = LinkedHashMap<String, File>()
        val progs = images.listFiles { f -> Regex("rawprogram\\d+\\.xml").matches(f.name) }.orEmpty().sortedBy { it.name }
        val tag = Regex("<program\\b[^>]*>", RegexOption.IGNORE_CASE)
        fun attr(t: String, k: String) = Regex("\\b$k\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)?.trim() ?: ""
        for (x in progs) for (m in tag.findAll(x.readText())) {
            val label = attr(m.value, "label"); val file = attr(m.value, "filename")
            if (label.isEmpty() || file.isEmpty()) continue
            val n = label.lowercase().removeSuffix("_a").removeSuffix("_b")
            val src = File(images, file).takeIf { it.isFile } ?: continue
            when {
                n in logical || n == "super" || file.startsWith("gpt_") || file.startsWith("zeros") -> {}
                matches(NEVER, n) -> never += n
                n in OPTIONAL -> optional.putIfAbsent(n, src)
                else -> phys.putIfAbsent(n, src)
            }
        }
        if (phys.isEmpty()) throw IOException(tr("rawprogram*.xml: brak partycji z plikami", "rawprogram*.xml: no partitions with files", "rawprogram*.xml: нет разделов с файлами"))
        if (never.isNotEmpty()) log(tr("  pominiete zawsze (dane tego telefonu): ${never.joinToString()}", "  always skipped (this phone's data): ${never.joinToString()}",
            "  всегда пропущены (данные этого телефона): ${never.joinToString()}"))
        // --- ARB: pakiet vs baza ---
        val pkgArb = phys["xbl_config"]?.let { arbIndex(it) }
        val baseXbl = base?.let { b -> listOf("CRITICAL/xbl_config.img", "CRITICAL/xbl_config_a.img", "xbl_config.img").map { File(b, it) }.firstOrNull { it.isFile } }
        val baseArb = baseXbl?.let { arbIndex(it) }
        val skipFw = pkgArb == null || baseArb == null || pkgArb < baseArb
        log(when {
            pkgArb == null -> tr("  ARB: nie odczytano z xbl_config pakietu - oprogramowanie ukladowe odlozone (bezpiecznie: tylko system i boot)",
                "  ARB: could not read the package xbl_config - firmware set aside (safe: system and boot only)",
                "  ARB: не прочитан xbl_config пакета - прошивка чипов отложена (безопасно: только system и boot)")
            baseArb == null -> tr("  ARB pakietu: $pkgArb; brak porownania z baza (wybierz folder bazy we Frankenie) - oprogramowanie ukladowe odlozone do _POMINIETE_ARB",
                "  package ARB: $pkgArb; no comparison with the base (pick the base folder in Franken) - firmware set aside in _POMINIETE_ARB",
                "  ARB пакета: $pkgArb; нет сравнения с базой (выберите папку базы во Franken) - прошивка чипов отложена в _POMINIETE_ARB")
            pkgArb < baseArb -> tr("  ARB pakietu $pkgArb < baza $baseArb - oprogramowanie ukladowe ODLOZONE (starsze moglo by zablokowac telefon)",
                "  package ARB $pkgArb < base $baseArb - firmware SET ASIDE (older could lock the phone)",
                "  ARB пакета $pkgArb < база $baseArb - прошивка чипов ОТЛОЖЕНА (старая может заблокировать телефон)")
            pkgArb > baseArb -> tr("  ARB pakietu $pkgArb > baza $baseArb - po wgraniu bezpiecznik podniesie sie na stale (powrot do bazy z nizszym ARB juz nie)",
                "  package ARB $pkgArb > base $baseArb - after flashing the fuse goes up for good (no way back to a lower-ARB base)",
                "  ARB пакета $pkgArb > база $baseArb - после прошивки предохранитель поднимется навсегда")
            else -> tr("  ARB pakietu = bazy ($pkgArb) - oprogramowanie ukladowe bezpieczne do wgrania",
                "  package ARB = base ($pkgArb) - firmware safe to flash", "  ARB пакета = базы ($pkgArb) - прошивку чипов можно шить")
        })
        // --- miejsce ---
        val dynSet = logical.keys
        val sizes = logical.values.sumOf { if (SparseRaw.isSparse(it)) SparseRaw.rawSize(it) else it.length() } +
            phys.values.sumOf { it.length() } + optional.values.sumOf { it.length() }
        val out = File(outParent, version.replace(Regex("[^A-Za-z0-9._()-]"), "_"))
        outParent.mkdirs()
        if (outParent.usableSpace < sizes + (512L shl 20)) throw IOException(tr("Za malo miejsca: potrzeba ${sizes shr 20} MB", "Not enough space: ${sizes shr 20} MB needed",
            "Недостаточно места: нужно ${sizes shr 20} МБ"))
        out.deleteRecursively(); out.mkdirs()
        var done = 0L
        fun put(src: File, dst: File) {
            dst.parentFile?.mkdirs()
            if (SparseRaw.isSparse(src)) SparseRaw.toRaw(src, dst) { d, _ -> progress(done + d, sizes) }
            else src.inputStream().use { i -> dst.outputStream().use { o ->
                val b = ByteArray(1 shl 20); var n: Int
                while (i.read(b).also { n = it } > 0) { o.write(b, 0, n); done += n; progress(done, sizes) }
                done -= src.length()
            } }
            done += dst.length(); progress(done, sizes)
        }
        step(tr("Pakiet serwisowy: partycje fizyczne", "Service package: physical partitions", "Сервисный пакет: физические разделы"))
        val fwGroups = setOf("CRITICAL", "EXTRA", "MODEM")
        val counts = LinkedHashMap<String, Int>()
        for ((n, src) in phys) {
            val g = Classifier.folder(n, dynSet)
            val dir = if (skipFw && g in fwGroups) "_POMINIETE_ARB/$g" else g
            put(src, File(out, "$dir/$n.img")); counts[dir] = (counts[dir] ?: 0) + 1
        }
        for ((n, src) in optional) put(src, File(out, "_POMINIETE/$n.img"))
        step(tr("Pakiet serwisowy: super (sparse -> surowe)", "Service package: super (sparse -> raw)", "Сервисный пакет: super (sparse -> raw)"))
        for ((n, src) in logical) { put(src, File(out, "SYSTEM/$n.img")); counts["SYSTEM"] = (counts["SYSTEM"] ?: 0) + 1 }
        defFile.copyTo(File(out, "super_def.json"), overwrite = true)
        File(out, "franken_service.txt").writeText("source=${root.path}\nversion=$version\nnv=${nv ?: ""}\nsuper_def=${defFile.name}\n" +
            "arb_package=${pkgArb ?: ""}\narb_base=${baseArb ?: ""}\nfirmware_skipped=$skipFw\n")
        log(tr("  gotowe: ${counts.entries.joinToString { "${it.key} ${it.value}" }}" +
                (if (optional.isNotEmpty()) "; _POMINIETE: ${optional.keys.joinToString { "$it (${OPTIONAL[it]})" }} - przenies do CRITICAL, jesli chcesz je wgrac" else ""),
            "  done: ${counts.entries.joinToString { "${it.key} ${it.value}" }}" +
                (if (optional.isNotEmpty()) "; _POMINIETE: ${optional.keys.joinToString()} - move to CRITICAL to flash them" else ""),
            "  готово: ${counts.entries.joinToString { "${it.key} ${it.value}" }}" +
                (if (optional.isNotEmpty()) "; _POMINIETE: ${optional.keys.joinToString()} - перенесите в CRITICAL, чтобы прошить" else "")))
        return Result(out, version, skipFw)
    }
}
