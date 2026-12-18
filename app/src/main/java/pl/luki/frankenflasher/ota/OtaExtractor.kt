package pl.luki.frankenflasher.ota

import pl.luki.frankenflasher.tr
import pl.luki.frankenflasher.firmware.FirmwareFolder
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Brak payload.bin w ZIP - komunikat zalezny od tego, co jest w srodku (pakiet EDL, zaszyfrowany OFP, cos innego). */
internal fun noPayloadError(ch: FileChannel): Exception {
    val es = try { ZipLocator.entries(ch) } catch (_: Exception) { emptyList() }
    return when (pl.luki.frankenflasher.franken.ZipSource.kind(es)) {
        "edl" -> IllegalArgumentException(tr("To pakiet EDL OPLUS (IMAGES/ + META/), a nie OTA - uzyj Rozpakuj jako BAZA albo DAWCA",
            "This is an OPLUS EDL package (IMAGES/ + META/), not an OTA - use Extract as BASE or DONOR",
            "Это пакет EDL OPLUS (IMAGES/ + META/), а не OTA - используйте «Распаковать как БАЗУ» или «ДОНОРА»"))
        "ofp" -> IllegalArgumentException(tr("W ZIP jest zaszyfrowany pakiet .ofp/.ops - Franken czyta pakiety EDL rozpakowane (IMAGES/ + META/). " +
                "Rozpakuj OFP na komputerze (np. OPlus EDL Tool albo oppo_decrypt) i wybierz ZIP albo folder z IMAGES i META",
            "The ZIP holds an encrypted .ofp/.ops package - Franken reads extracted EDL packages (IMAGES/ + META/). " +
                "Decrypt the OFP on a PC (e.g. OPlus EDL Tool or oppo_decrypt) and pick a ZIP or folder with IMAGES and META",
            "В ZIP зашифрованный пакет .ofp/.ops - Franken читает распакованные пакеты EDL (IMAGES/ + META/). " +
                "Расшифруйте OFP на ПК (напр. OPlus EDL Tool или oppo_decrypt) и выберите ZIP или папку с IMAGES и META"))
        else -> IllegalArgumentException(tr("W ZIP nie ma payload.bin", "No payload.bin in the ZIP", "В ZIP нет payload.bin") +
            (if (es.isNotEmpty()) " (" + es.take(6).joinToString { it.name } + (if (es.size > 6) ", ...)" else ")")
            else tr(" - nie da sie odczytac spisu plikow ZIP: ", " - cannot read the ZIP file list: ", " - не удаётся прочитать список файлов ZIP: ") + ZipLocator.describe(ch)))
    }
}

/** Podzial partycji na foldery jak w FastbootFirmwareFlasher (+ partycje logiczne z metadanych OTA zawsze do SYSTEM). */
object Classifier {
    private val BOOT = listOf("boot", "init_boot", "recovery", "vbmeta", "vbmeta_system", "vbmeta_vendor", "vendor_boot", "dtbo")
    private val SYSTEM = listOf("my_bigball", "my_carrier", "my_company", "my_engineering", "my_heytap", "my_manifest", "my_preload",
        "my_product", "my_region", "my_stock", "odm", "odm_dlkm", "product", "system", "system_dlkm", "system_ext", "vendor", "vendor_dlkm")
    private val CRITICAL = listOf("abl", "aop", "aop_config", "bluetooth", "cpucp", "devcfg", "dsp", "engineering_cdt", "featenabler", "hyp",
        "imagefv", "keymaster", "oplus_sec", "oplusstanvbk", "qupfw", "shrm", "splash", "tz", "uefi", "uefisecapp", "apusys", "audio_dsp",
        "ccu", "cdt_engineering", "dpm", "gpueb", "gz", "lk", "mcf_ota", "mcump", "md1img", "mvpu_algo", "pi_img", "preloader_raw", "scp",
        "spmfw", "sspm", "tee", "multiimgoem", "qweslicstore", "vm-bootsys", "xbl", "xbl_config", "xbl_ramdump")

    fun folder(name: String, dynamic: Set<String>): String {
        val n = name.lowercase()
        return when {
            n in dynamic -> "SYSTEM"
            BOOT.any { n.startsWith(it) } -> "BOOTLOADER"
            n.startsWith("modem") -> "MODEM"
            SYSTEM.any { n.startsWith(it) } -> "SYSTEM"
            n.startsWith("my_") -> "SYSTEM"
            CRITICAL.any { n.removeSuffix("_a").removeSuffix("_b").startsWith(it) } -> "CRITICAL"
            else -> "EXTRA"
        }
    }
}

/** Rozpakowuje pelne OTA (payload.bin lub ZIP z payload.bin) do folderu SAF w ukladzie FFF. */
class OtaExtractor(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val progress: (Long, Long) -> Unit,
) {
    class Result(val tree: Uri, val folderDocId: String)

    private fun openPayload(input: Uri, inputName: String): Pair<android.os.ParcelFileDescriptor, PayloadInfo> {
        val pfd = ctx.contentResolver.openFileDescriptor(input, "r") ?: throw java.io.IOException(tr("Nie mozna otworzyc $inputName", "Cannot open $inputName", "Не удаётся открыть $inputName"))
        val ch = FileInputStream(pfd.fileDescriptor).channel
        val base = if (inputName.endsWith(".zip", true)) {
            ZipLocator.findStored(ch, "payload.bin") ?: throw noPayloadError(ch)
        } else 0L
        return pfd to PayloadParser.parse(ch, base)
    }

    private fun sha256(uri: Uri, onBytes: (Long) -> Unit): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        (ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("odczyt $uri")).use { i ->
            while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n); onBytes(n.toLong()) }
        }
        return md.digest()
    }

    /** Obrazy bez sumy w OTA przy ostatnim [verify] - "niesprawdzone", nie "zgodne". */
    var unverified: List<String> = emptyList()
        private set

    /** Sprawdza rozpakowane obrazy (wg nazwy) z sumami SHA-256 zapisanymi w OTA. Zwraca liste bledow; bez sumy -> [unverified]. */
    fun verify(input: Uri, inputName: String, images: Map<String, Uri>): List<String> {
        val unv = ArrayList<String>()
        val (pfd, info) = openPayload(input, inputName)
        pfd.close()
        val total = info.parts.sumOf { it.size }
        var done = 0L
        val bad = ArrayList<String>()
        for (p in info.parts) {
            val u = images[p.name]
            when {
                u == null -> bad += tr("${p.name}: brak pliku", "${p.name}: file missing", "${p.name}: файл отсутствует")
                p.hash == null -> { unv += p.name; log(tr("  ${p.name}: brak sumy w OTA - NIESPRAWDZONY", "  ${p.name}: no checksum in OTA - NOT VERIFIED", "  ${p.name}: нет контрольной суммы в OTA - НЕ ПРОВЕРЕН")) }
                else -> {
                    val h = sha256(u) { n -> done += n; progress(done, total) }
                    if (h.contentEquals(p.hash)) log("  OK ${p.name}") else bad += tr("${p.name}: ZLA SUMA", "${p.name}: BAD CHECKSUM", "${p.name}: НЕВЕРНАЯ КОНТРОЛЬНАЯ СУММА")
                }
            }
        }
        unverified = unv
        return bad
    }

    /** Folder wyjsciowy: SAF albo zwykly katalog (dostep do wszystkich plikow). */
    private interface Out {
        fun sub(name: String): Out
        fun create(name: String): android.os.ParcelFileDescriptor
        fun input(name: String): InputStream
        fun write(name: String, b: ByteArray)
    }

    private inner class SafOut(val uri: Uri) : Out {
        private val files = java.util.concurrent.ConcurrentHashMap<String, Uri>()
        private val cr get() = ctx.contentResolver
        override fun sub(name: String) = SafOut(DocumentsContract.createDocument(cr, uri, DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: throw java.io.IOException(tr("Nie mozna utworzyc $name", "Cannot create $name", "Не удаётся создать $name")))
        override fun create(name: String): android.os.ParcelFileDescriptor {
            val d = DocumentsContract.createDocument(cr, uri, "application/octet-stream", name) ?: throw java.io.IOException(tr("Nie mozna utworzyc $name", "Cannot create $name", "Не удаётся создать $name"))
            files[name] = d
            return cr.openFileDescriptor(d, "rw") ?: throw java.io.IOException(tr("Zapis $name niemozliwy", "Cannot write $name", "Не удаётся записать $name"))
        }
        override fun input(name: String) = cr.openInputStream(files.getValue(name)) ?: throw java.io.IOException("odczyt $name")
        override fun write(name: String, b: ByteArray) {
            val file = files[name]
            if (file == null) create(name).use { FileOutputStream(it.fileDescriptor).write(b) }
            else (cr.openOutputStream(file, "wt") ?: throw java.io.IOException("Cannot replace $name")).use { it.write(b) }
        }
    }

    private class FileOut(val dir: java.io.File) : Out {
        init { dir.mkdirs() }
        override fun sub(name: String) = FileOut(java.io.File(dir, name))
        override fun create(name: String): android.os.ParcelFileDescriptor = android.os.ParcelFileDescriptor.open(java.io.File(dir, name),
            android.os.ParcelFileDescriptor.MODE_READ_WRITE or android.os.ParcelFileDescriptor.MODE_CREATE or android.os.ParcelFileDescriptor.MODE_TRUNCATE)
        override fun input(name: String): InputStream = java.io.File(dir, name).inputStream()
        override fun write(name: String, b: ByteArray) = java.io.File(dir, name).writeBytes(b)
    }

    fun extract(input: Uri, inputName: String, outTree: Uri, threads: Int = PayloadWriter.defaultThreads()): Result {
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(outTree, DocumentsContract.getTreeDocumentId(outTree))
        val outName = inputName.substringBeforeLast('.').ifEmpty { "firmware" }
        val outDir = SafOut(rootDoc).sub(outName)
        extractTo(input, inputName, outDir, outName, threads)
        return Result(outTree, DocumentsContract.getDocumentId(outDir.uri))
    }

    /** Rozpakowanie do zwyklego katalogu [dir] (tworzonego, jesli nie istnieje). */
    fun extractToDir(input: Uri, inputName: String, dir: java.io.File, threads: Int = PayloadWriter.defaultThreads()) {
        extractTo(input, inputName, FileOut(dir), dir.name, threads)
    }

    private fun extractTo(input: Uri, inputName: String, outDir: Out, outName: String, threads: Int) {
        val pfd = ctx.contentResolver.openFileDescriptor(input, "r") ?: throw java.io.IOException(tr("Nie mozna otworzyc $inputName", "Cannot open $inputName", "Не удаётся открыть $inputName"))
        pfd.use { extractChannel(FileInputStream(pfd.fileDescriptor).channel, inputName, outDir, outName, threads, null) }
    }

    /** Lista partycji OTA bez pobierania calosci (HTTP Range). */
    fun remoteInfo(url: String): Pair<HttpChannel, PayloadInfo> {
        val ch = HttpChannel(url)
        val base = ZipLocator.findStored(ch, "payload.bin") ?: throw noPayloadError(ch)
        return ch to PayloadParser.parse(ch, base)
    }

    /** Wybrane partycje (albo wszystkie przy [only] = null) prosto z serwera do katalogu [dir]. */
    fun extractRemote(ch: HttpChannel, name: String, dir: java.io.File, only: Set<String>?) {
        extractChannel(ch, "$name.zip", FileOut(dir), dir.name, 1, only)
    }

    private fun extractChannel(ch: FileChannel, inputName: String, outDir: Out, outName: String, threads: Int, only: Set<String>?) {
        run {
            val base = if (inputName.endsWith(".zip", true)) {
                ZipLocator.findStored(ch, "payload.bin") ?: throw noPayloadError(ch)
            } else 0L
            val info = PayloadParser.parse(ch, base)
            // pelny firmware: bez wyboru albo wybrane wszystkie partycje. Tylko wtedy uklad super (super_def.json,
            // super_groups.txt) i znacznik extract_ok.txt - po nich folder uchodzi za kompletny (baza miksu, budowa super)
            val full = only == null || info.parts.all { it.name in only }
            val superDef = if (inputName.endsWith(".zip", true)) try {
                ZipLocator.readEntry(ch) { n -> n.replace('\\', '/').contains("META/") && n.substringAfterLast('/').startsWith("super_def") && n.endsWith(".json") }
            } catch (_: Exception) { null } else null
            if (superDef != null) log(if (full) tr("OTA: znaleziono ${superDef.first} (uklad partycji super)", "OTA: found ${superDef.first} (super partition layout)", "OTA: найден ${superDef.first} (разметка раздела super)")
                else tr("OTA: ${superDef.first} pominiety (wybrane partycje, nie caly firmware)", "OTA: ${superDef.first} skipped (selected partitions, not the full firmware)", "OTA: ${superDef.first} пропущен (выбранные разделы, не вся прошивка)"))
            log(tr("payload: ${info.parts.size} partycji, blok ${info.blockSize}, logicznych: ${info.dynamic.size}", "payload: ${info.parts.size} partitions, block ${info.blockSize}, logical: ${info.dynamic.size}", "payload: разделов ${info.parts.size}, блок ${info.blockSize}, логических: ${info.dynamic.size}"))
            if (only != null && full) log(tr("Wybrano wszystkie partycje - folder jak po pelnym rozpakowaniu (uklad super i znacznik)", "All partitions selected - folder as after a full extraction (super layout and marker)", "Выбраны все разделы - папка как после полной распаковки (разметка super и маркер)"))
            val parts = if (only == null) info.parts else info.parts.filter { it.name in only }
            for (p in parts) for (o in p.ops) {
                if (o.type !in setOf(OpType.REPLACE, OpType.REPLACE_BZ, OpType.REPLACE_XZ, OpType.ZSTD, OpType.ZERO, OpType.DISCARD))
                    throw IllegalArgumentException(tr("${p.name}: operacja typu ${o.type} - to OTA przyrostowe, potrzebne pelne OTA", "${p.name}: operation type ${o.type} - incremental OTA, a full OTA is required", "${p.name}: тип операции ${o.type} - инкрементальная OTA, нужна полная OTA"))
            }
            // Leave an explicit block on incomplete folders, even after process death or a checksum error.
            outDir.write(FirmwareFolder.MANIFEST, "PARTIAL\n".toByteArray())
            val groupDirs = HashMap<String, Out>()
            for (g in parts.map { Classifier.folder(it.name, info.dynamic) }.distinct()) groupDirs[g] = outDir.sub(g)

            val total = parts.sumOf { it.size }
            val done = AtomicLong()
            val bad = ArrayList<String>()
            val reread = AtomicInteger()
            val t0 = System.currentTimeMillis()
            val opened = java.util.Collections.synchronizedSet(HashSet<android.os.ParcelFileDescriptor>())
            try {
                val targets = parts.sortedByDescending { it.size }.map { p ->
                    val g = Classifier.folder(p.name, info.dynamic)
                    val gd = groupDirs[g]!!
                    val opfd = gd.create("${p.name}.img")
                    opened += opfd
                    Os.ftruncate(opfd.fileDescriptor, p.size)
                    PayloadWriter.Target(p, FileOutputStream(opfd.fileDescriptor).channel) { inline ->
                        opened -= opfd
                        opfd.close()
                        // Suma zwykle policzona w locie; z pliku tylko gdy sie nie dalo.
                        val ok = p.hash?.let { h -> inline ?: sha256(gd.input("${p.name}.img")).contentEquals(h).also { reread.incrementAndGet() } }
                        when (ok) {
                            true -> log(tr("  $g/${p.name}.img (${p.size / (1 shl 20)} MB) - suma OK", "  $g/${p.name}.img (${p.size / (1 shl 20)} MB) - checksum OK", "  $g/${p.name}.img (${p.size / (1 shl 20)} МБ) - контрольная сумма в порядке"))
                            false -> { synchronized(bad) { bad += p.name }; log(tr("  $g/${p.name}.img - ZLA SUMA SHA-256!", "  $g/${p.name}.img - BAD SHA-256 CHECKSUM!", "  $g/${p.name}.img - НЕВЕРНАЯ КОНТРОЛЬНАЯ СУММА SHA-256!")) }
                            null -> log(tr("  $g/${p.name}.img (${p.size / (1 shl 20)} MB) - brak sumy w OTA", "  $g/${p.name}.img (${p.size / (1 shl 20)} MB) - no checksum in OTA", "  $g/${p.name}.img (${p.size / (1 shl 20)} МБ) - нет контрольной суммы в OTA"))
                        }
                    }
                }
                log(tr("Rozpakowywanie: $threads watkow", "Extracting: $threads threads", "Распаковка: потоков $threads"))
                val stats = PayloadWriter.run(ch, info, targets, threads) { n -> progress(done.addAndGet(n), total) }
                val secs = ((System.currentTimeMillis() - t0) / 1000.0).coerceAtLeast(0.001)
                log(tr("Zapis %.1f MB/s, sumy SHA-256 w locie".format(total / secs / (1 shl 20)) + (if (reread.get() > 0) " (z pliku: ${reread.get()})" else ""),
                    "Write %.1f MB/s, SHA-256 on the fly".format(total / secs / (1 shl 20)) + (if (reread.get() > 0) " (from file: ${reread.get()})" else ""),
                    "Запись %.1f МБ/с, SHA-256 на лету".format(total / secs / (1 shl 20)) + (if (reread.get() > 0) " (из файла: ${reread.get()})" else "")))
                log(tr("Pomiar: ", "Profile: ", "Профиль: ") + stats.summary())
            } finally {
                synchronized(opened) { for (f in opened) try { f.close() } catch (_: Exception) {} }
            }
            if (bad.isNotEmpty()) throw IllegalStateException(tr("Bledne sumy: ${bad.joinToString()} - NIE flashuj, rozpakuj ponownie", "Bad checksums: ${bad.joinToString()} - DO NOT flash, extract again", "Неверные контрольные суммы: ${bad.joinToString()} - НЕ прошивайте, распакуйте заново"))
            if (full && superDef != null) try { outDir.write("super_def.json", superDef.second) } catch (_: Exception) {}
            // uklad super z OTA (grupy i rozmiary) - dla budowania super flashera (tylko pelny firmware)
            if (full && info.groups.isNotEmpty()) try {
                val txt = info.groups.joinToString("\n") { g -> "${g.name} ${g.size} ${g.partitions.joinToString(",")}" } + "\n"
                outDir.write("super_groups.txt", txt.toByteArray())
            } catch (_: Exception) {}
            val manifest = info.parts.joinToString("\n") { p ->
                val digest = p.hash?.joinToString("") { b -> "%02x".format(b) } ?: "-"
                "${p.name} $digest"
            }
            outDir.write(FirmwareFolder.MANIFEST, ("$manifest\n" + if (full) "COMPLETE\n" else "PARTIAL\n").toByteArray())
            if (full) outDir.write("extract_ok.txt", "$inputName\n".toByteArray())
            val noHash = parts.filter { it.hash == null }.map { it.name }
            log(tr("Rozpakowano ${parts.size}/${info.parts.size} do $outName. SHA-256 zgodne: ${parts.size - noHash.size}. Niesprawdzone: ${noHash.size}",
                "Extracted ${parts.size}/${info.parts.size} to $outName. SHA-256 verified: ${parts.size - noHash.size}. Unverified: ${noHash.size}"))
            if (noHash.isNotEmpty()) log(noHash.joinToString())
            if (!full) log(tr("To nie jest pełny firmware.", "This firmware is incomplete."))
        }
    }

    private fun sha256(input: InputStream): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        input.use { i -> while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest()
    }

    /** Nazwa wersji oprogramowania z META-INF/com/android/metadata (OTA zip) - do nazwy folderu. */
    fun versionName(input: Uri, inputName: String): String {
        val fallback = inputName.substringBeforeLast('.').ifEmpty { "firmware" }
        val props = HashMap<String, String>()
        try {
            ctx.contentResolver.openFileDescriptor(input, "r")?.use { pfd ->
                val ch = FileInputStream(pfd.fileDescriptor).channel
                ZipLocator.readEntry(ch) { n -> n == "META-INF/com/android/metadata" }?.second?.let { b ->
                    String(b).lines().forEach { l -> val k = l.substringBefore('=', ""); if (k.isNotEmpty()) props[k.trim()] = l.substringAfter('=').trim() }
                }
            }
        } catch (_: Exception) {}
        val cands = listOf("version_name", "ota_target_version", "display_id", "version_name_show")
        var v = cands.firstNotNullOfOrNull { props[it]?.takeIf { s -> s.isNotBlank() } }
        if (v == null) {
            val dev = props["pre-device"]?.substringBefore(',') ?: props["post-build"]?.split('/')?.getOrNull(1)
            val inc = props["post-build-incremental"]
            v = if (dev != null && inc != null) "${dev}_$inc" else null
        }
        // nazwa pliku wyglada jak nazwa wersji (nie hash) - zostaw
        val looksHash = Regex("^[0-9a-fA-F]{24,}$").matches(fallback)
        val name = if (!looksHash || v == null) fallback else v
        return name.replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
    }
}
