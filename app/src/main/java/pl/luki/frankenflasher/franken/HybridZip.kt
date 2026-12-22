package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Hybrid super flasher: jeden ZIP do flashowania w recovery (OrangeFox / AERA / TWRP)
 * i - po rozpakowaniu - skryptami fastboot na PC.
 *
 * W recovery update-binary zapisuje obrazy prosto z ZIP-a przez dd (obrazy sa STORED
 * i wyrownane do 1 MB): partycje fizyczne na oba sloty, naglowek super (metadane liblp)
 * i partycje logiczne w ich miejsca w super. Bez simg2img i bez 16 GB pliku super.img.
 *
 * Zasady:
 *  - lancuch startowy (xbl, tz, abl... - [BootChain]) domyslnie NIE trafia do ZIP-a: zostaje ten z telefonu, recovery
 *    porownuje go tylko z baza. Na zyczenie wchodzi w komplecie, a recovery sprawdza ARB kazdego podpisanego obrazu;
 *  - recovery ([RecoveryScript]) i flash_all ([PcScripts]) najpierw tylko sprawdzaja telefon, rozmiar super i wszystkie
 *    partycje, potem zapisuja slot nieaktywny, a dopiero po nim aktywny; recovery kazdy zapis odczytuje z nosnika;
 *  - recovery, flash_all.sh i flash_all.bat wgrywaja te same partycje (recovery.img wg opcji keepRecovery);
 *  - builder po zapisaniu czyta ZIP ponownie (wlasny odczyt katalogu centralnego + java.util.zip) i sprawdza
 *    pozycje, dlugosci i SHA-256 obrazow; dopiero wtedy plik dostaje docelowa nazwe.
 */
class HybridZip(private val log: (String) -> Unit, private val progress: (Long, Long) -> Unit = { _, _ -> }) {

    private class Entry(val name: String, val file: File?, var bytes: ByteArray?, val align: Long) {
        var padSize = -1L
        private val fileLen = file?.length()
        val size: Long get() = if (padSize >= 0) padSize else fileLen ?: bytes!!.size.toLong()
        var headerOffset = 0L
        var dataOffset = 0L
        var crc = 0L
        var sha = ""
        val zip64 get() = size >= 0xFFFFFFFFL
    }

    companion object {
        private const val MB = 1L shl 20
        private val PHYS_GROUPS = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER")
        /** Nazwy partycji trafiaja do skryptow powloki - tylko bezpieczne znaki (np. vm-bootsys); bez "-" na poczatku. */
        private val NAME = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")

        /** --disable-verity --disable-verification: flagi AVB (offset 120, big-endian) |= 3. */
        fun patchVbmeta(d: ByteArray): ByteArray {
            if (d.size < 124 || String(d, 0, 4, Charsets.US_ASCII) != "AVB0") return d
            val c = d.copyOf()
            val bb = ByteBuffer.wrap(c).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(120, bb.getInt(120) or 3)
            return c
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    fun build(folder: File, superSizeIn: Long?, disableVbmeta: Boolean, out: File,
              keepRecovery: Boolean = true, sizeFrom: String? = null, flashChain: Boolean = false, phone: PhoneId? = null): File {
        val groups = (PHYS_GROUPS + "SYSTEM").associateWith { g ->
            File(folder, g).listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty().sortedBy { it.name }
        }
        return build(groups, folder, superSizeIn, disableVbmeta, out, keepRecovery, sizeFrom, flashChain, phone)
    }

    /** [groups]: CRITICAL/EXTRA/MODEM/BOOTLOADER/SYSTEM -> obrazy (np. wynik Frankena), [layoutFolder]: skad rozmiar super
     *  (super_def.json / super_groups.txt). [keepRecovery]: recovery.img nie trafia do zadnego instalatora.
     *  [flashChain]: takze lancuch startowy, tylko kompletny; [phone]: telefon, dla ktorego jest firmware;
     *  [mix]: [groups] to wynik Frankena, [layoutFolder] to folder bazy. */
    fun build(groups: Map<String, List<File>>, layoutFolder: File, superSizeIn: Long?, disableVbmeta: Boolean, out: File,
              keepRecovery: Boolean = true, sizeFrom: String? = null, flashChain: Boolean = false, phone: PhoneId? = null, mix: Boolean = false): File {
        val sysImgs = groups["SYSTEM"].orEmpty().filter { it.length() > 0 }.associateBy { it.name.removeSuffix(".img") }
        val st = SuperFlasher(log).setup(layoutFolder, superSizeIn, sysImgs, sizeFrom, flashChain, mix)
        val plan = SuperBuilder(log).plan(st.images, st.group, st.groupMax, st.superSize)
        val physAll = PHYS_GROUPS.flatMap { g -> groups[g].orEmpty().filter { it.length() > 0 }.sortedBy { it.name }.map { g to it } }
            .sortedBy { (g, f) -> if (g == "BOOTLOADER" && f.name.startsWith("vbmeta")) 1 else 0 }
        val recImg = physAll.firstOrNull { it.second.name == "recovery.img" }
        val split = BootChain.split(physAll, flashChain, layoutFolder)
        split.problem?.let { throw IOException(it) }
        split.describe().forEach(log)
        val phys = split.write.filter { !SuperFlasher.skipRecovery(it.second.name.removeSuffix(".img"), keepRecovery) }
        val recoveryNote = when {
            recImg == null -> tr("recovery: brak recovery.img w paczce - zostaje obecne", "recovery: no recovery.img in the package - current one stays", "recovery: в пакете нет recovery.img - остаётся текущий")
            keepRecovery -> tr("recovery: zachowane obecne (recovery.img pominiety we wszystkich instalatorach)", "recovery: current one kept (recovery.img skipped by all installers)", "recovery: текущий сохранён (recovery.img пропущен всеми установщиками)")
            else -> tr("recovery: ZOSTANIE ZASTAPIONE recovery.img z paczki (recovery i PC)", "recovery: WILL BE REPLACED by recovery.img from the package (recovery and PC)", "recovery: БУДЕТ ЗАМЕНЁН recovery.img из пакета (recovery и ПК)")
        }
        log(recoveryNote)
        (phys.map { it.second.name.removeSuffix(".img") } + st.images.keys).forEach { n ->
            if (!NAME.matches(n)) throw IOException(tr("Nieobslugiwana nazwa partycji '$n' (dozwolone litery, cyfry, _ . -, bez - na poczatku)",
                "Unsupported partition name '$n' (letters, digits, _ . - only, no leading -)", "Неподдерживаемое имя раздела '$n' (только буквы, цифры, _ . -, без - в начале)"))
        }
        phys.groupBy { it.second.name }.entries.firstOrNull { it.value.size > 1 }?.let { (n, l) ->
            throw IOException(tr("$n jest w kilku grupach (${l.joinToString { it.first }}) - nie wiadomo, ktory wgrac",
                "$n is in several groups (${l.joinToString { it.first }}) - ambiguous", "$n в нескольких группах (${l.joinToString { it.first }}) - неоднозначно"))
        }

        out.parentFile?.mkdirs()
        val need = phys.sumOf { it.second.length() } + st.images.values.sumOf { it.length() } + 256 * MB
        if (out.parentFile!!.usableSpace < need) throw IOException(tr(
            "Za malo miejsca na ZIP: wolne ${out.parentFile!!.usableSpace / (1 shl 30)} GB, potrzeba ${need / (1 shl 30) + 1} GB",
            "Not enough storage for ZIP: free ${out.parentFile!!.usableSpace / (1 shl 30)} GB, need ${need / (1 shl 30) + 1} GB",
            "Недостаточно места для ZIP: свободно ${out.parentFile!!.usableSpace / (1 shl 30)} ГБ, нужно ${need / (1 shl 30) + 1} ГБ"))

        // --- wpisy ---
        val entries = ArrayList<Entry>()
        val physEntries = ArrayList<Pair<String, Entry>>() // partycja -> wpis
        for ((g, f) in phys) {
            val name = f.name.removeSuffix(".img")
            val e = if (disableVbmeta && name.startsWith("vbmeta")) Entry("$g/${f.name}", null, patchVbmeta(f.readBytes()), MB)
            else Entry("$g/${f.name}", f, null, MB)
            entries += e; physEntries += name to e
        }
        val metaEntry = Entry("SUPER/super_meta.img", null, plan.head, MB)
        entries += metaEntry
        val logical = ArrayList<Pair<String, Entry>>()
        for (n in st.images.keys.sorted()) {
            val e = Entry("SYSTEM/$n.img", st.images.getValue(n), null, MB)
            entries += e; logical += n to e
        }
        val images = physEntries.map { it.second } + metaEntry + logical.map { it.second }
        val layoutTxt = plan.offsets.entries.sortedBy { it.value }.joinToString("\n") { (n, off) -> "${n}_a $off ${st.images.getValue(n).length()}" } + "\n"
        entries += Entry("SUPER/super_layout.txt", null, layoutTxt.toByteArray(), 0)
        val layoutNote = "Firmware na oba sloty, system na slot A. Slot B w super zostaje pusty - to NIE jest kopia zapasowa"
        val pc = PcScripts(phys.map { (g, f) -> PcScripts.Img(f.name.removeSuffix(".img"), "$g/${f.name}", f.length()) }, st.superSize,
            superMeta = metaEntry.name, logical = st.images.keys.sorted().map { it to "SYSTEM/$it.img" }, chain = split.chainInfo, phone = phone,
            notes = listOf(layoutNote, recoveryNote))
        entries += Entry("flash_all.bat", null, pc.bat().toByteArray(), 0)
        entries += Entry("flash_all.sh", null, pc.sh().toByteArray(), 0)
        entries += Entry("META-INF/com/google/android/updater-script", null, "#FRANKEN-HYBRID\n".toByteArray(), 0)
        val binEntry = Entry("META-INF/com/google/android/update-binary", null, ByteArray(0), 0)
        entries += binEntry

        // lancuch startowy bazy, ktorego nie wgrywamy: recovery porowna go z telefonem
        val kept = if (split.flash) emptyList() else split.chain.map { (_, f) ->
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val b = ByteArray(1 shl 20); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            RecoveryScript.Img(f.name.removeSuffix(".img"), f.name, 0, 0, f.length(), hex(md.digest()))
        }

        // --- zapis: najpierw obrazy (przesuniecia i SHA-256 znane), skrypt recovery na koncu ---
        val tmp = File(out.parentFile, out.name + ".part")
        tmp.delete()
        val total = entries.sumOf { it.file?.length() ?: 0L }
        var done = 0L
        val written = ArrayList<Entry>()
        padNo = 0
        try {
            RandomAccessFile(tmp, "rw").use { raf ->
                val buf = ByteArray(4 shl 20)
                for (e in entries) {
                    if (e === binEntry) {
                        fun img(n: String, x: Entry, arb: Int? = null) = RecoveryScript.Img(n, x.name, x.headerOffset, x.dataOffset, x.size, x.sha, arb)
                        e.bytes = RecoveryScript(physEntries.map { (n, x) -> img(n, x, split.arb[n]) }, img("super", metaEntry),
                            logical.map { (n, x) -> img(n, x) to plan.offsets.getValue(n) }, st.superSize, kept, split.flash && split.chain.isNotEmpty(),
                            phone, listOf(layoutNote, recoveryNote)).text().toByteArray()
                    }
                    writeLocal(raf, e, written)
                    val crc = CRC32()
                    val md = MessageDigest.getInstance("SHA-256")
                    if (e.file != null) {
                        e.file.inputStream().use { i ->
                            var left = e.size
                            while (left > 0) {
                                val n = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (n < 0) throw IOException(tr("${e.file.name}: plik skrocil sie w trakcie budowania", "${e.file.name}: file shrank during the build", "${e.file.name}: файл уменьшился во время сборки"))
                                raf.write(buf, 0, n); crc.update(buf, 0, n); md.update(buf, 0, n)
                                left -= n; done += n; progress(done, total)
                            }
                            if (i.read() >= 0) throw IOException(tr("${e.file.name}: plik urosl w trakcie budowania", "${e.file.name}: file grew during the build", "${e.file.name}: файл вырос во время сборки"))
                        }
                    } else { raf.write(e.bytes!!); crc.update(e.bytes!!); md.update(e.bytes!!) }
                    e.crc = crc.value
                    e.sha = hex(md.digest())
                    patchCrc(raf, e)
                }
                writeCentral(raf, written)
            }
            setStep(tr("Sprawdzanie gotowego ZIP-a", "Verifying the finished ZIP", "Проверка готового ZIP"))
            verify(tmp, written, images, binEntry)
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        out.delete()
        if (!tmp.renameTo(out)) throw IOException("rename ${tmp.name}")
        log(tr("Hybrid ZIP gotowy i sprawdzony: ${out.path} (${out.length() / MB} MB, ${images.size} obrazow - pozycje, dlugosci i SHA-256 zgodne)",
            "Hybrid ZIP ready and verified: ${out.path} (${out.length() / MB} MB, ${images.size} images - offsets, lengths and SHA-256 match)",
            "Гибридный ZIP готов и проверен: ${out.path} (${out.length() / MB} МБ, образов: ${images.size} - смещения, длины и SHA-256 совпадают)"))
        log(tr("Uklad: firmware (${physEntries.size} partycji fizycznych) na oba sloty, system (${logical.size} partycji logicznych) na slot A. Slot B w super zostaje pusty - to NIE jest kopia zapasowa.",
            "Layout: firmware (${physEntries.size} physical partitions) on both slots, system (${logical.size} logical partitions) on slot A. Slot B in super stays empty - it is NOT a backup.",
            "Схема: прошивка (${physEntries.size} физических разделов) на оба слота, система (${logical.size} логических разделов) на слот A. Слот B в super пуст - это НЕ резервная копия."))
        return out
    }

    /** Krok widoczny w aplikacji: progress(0,0) + log (HybridZip nie ma dostepu do UI). */
    private fun setStep(s: String) { progress(0, 0); log(s) }

    // ------------------------------------------------------------ ZIP (STORED, ZIP64, wyrownanie)

    private fun le32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

    private var padNo = 0

    /** Naglowek lokalny bez danych (dane dopisuje wywolujacy). Przed wpisem wyrownanym wstawia wpis-wypelniacz
     *  (prawdziwy plik ZIP z zerami), zeby nie bylo "dziur": libziparchive (AERA/recovery AOSP) wymaga naglowka
     *  na offsecie 0 i spojnego archiwum. */
    private fun writeLocal(raf: RandomAccessFile, e: Entry, written: MutableList<Entry>) {
        val name = e.name.toByteArray(Charsets.UTF_8)
        val z64 = if (e.zip64) 20 else 0
        if (e.align > 0) {
            val dataAt = raf.filePointer + 30 + name.size + z64
            var gap = (e.align - dataAt % e.align) % e.align
            if (gap > 0) {
                val pn = "META-INF/pad/%04d".format(padNo++)
                val hdr = 30L + pn.length
                if (gap < hdr) gap += e.align
                val pad = Entry(pn, null, ByteArray((gap - hdr).toInt()), 0)
                writeHeader(raf, pad)
                raf.write(pad.bytes!!)
                pad.crc = CRC32().apply { update(pad.bytes!!) }.value
                patchCrc(raf, pad)
                pad.bytes = null
                pad.padSize = gap - hdr
                written += pad
            }
        }
        writeHeader(raf, e)
        written += e
    }

    private fun patchCrc(raf: RandomAccessFile, e: Entry) {
        val end = raf.filePointer
        raf.seek(e.headerOffset + 14); raf.write(le32(e.crc))
        raf.seek(end)
    }

    private fun writeHeader(raf: RandomAccessFile, e: Entry) {
        val name = e.name.toByteArray(Charsets.UTF_8)
        val extra = if (e.zip64) 20 else 0
        e.headerOffset = raf.filePointer
        val b = ByteBuffer.allocate(30 + name.size + extra).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x04034b50).putShort((if (e.zip64) 45 else 20).toShort()).putShort(0x0800).putShort(0)
            .putShort(0).putShort(0x21) // czas/data DOS (1980-01-01)
            .putInt(0) // CRC uzupelniany po zapisie danych
        if (e.zip64) b.putInt(-1).putInt(-1) else b.putInt(e.size.toInt()).putInt(e.size.toInt())
        b.putShort(name.size.toShort()).putShort(extra.toShort()).put(name)
        if (e.zip64) b.putShort(1).putShort(16).putLong(e.size).putLong(e.size)
        raf.write(b.array())
        e.dataOffset = raf.filePointer
    }

    private fun writeCentral(raf: RandomAccessFile, entries: List<Entry>) {
        val cdStart = raf.filePointer
        for (e in entries) {
            val name = e.name.toByteArray(Charsets.UTF_8)
            val bigOff = e.headerOffset >= 0xFFFFFFFFL
            val z = ArrayList<Long>()
            if (e.zip64) { z += e.size; z += e.size }
            if (bigOff) z += e.headerOffset
            val extra = if (z.isEmpty()) 0 else 4 + 8 * z.size
            val b = ByteBuffer.allocate(46 + name.size + extra).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(0x02014b50).putShort(0x031E).putShort((if (z.isEmpty()) 20 else 45).toShort())
                .putShort(0x0800).putShort(0).putShort(0).putShort(0x21).putInt(e.crc.toInt())
            if (e.zip64) b.putInt(-1).putInt(-1) else b.putInt(e.size.toInt()).putInt(e.size.toInt())
            b.putShort(name.size.toShort()).putShort(extra.toShort()).putShort(0).putShort(0).putShort(0)
                .putInt((0x81A4 shl 16)) // atrybuty: plik 0644
                .putInt(if (bigOff) -1 else e.headerOffset.toInt())
                .put(name)
            if (z.isNotEmpty()) { b.putShort(1).putShort((8 * z.size).toShort()); z.forEach { b.putLong(it) } }
            raf.write(b.array())
        }
        val cdEnd = raf.filePointer
        val cdSize = cdEnd - cdStart
        // ZIP64 EOCD + lokator + EOCD
        val z = ByteBuffer.allocate(56 + 20 + 22).order(ByteOrder.LITTLE_ENDIAN)
        z.putInt(0x06064b50).putLong(44).putShort(45).putShort(45).putInt(0).putInt(0)
            .putLong(entries.size.toLong()).putLong(entries.size.toLong()).putLong(cdSize).putLong(cdStart)
        z.putInt(0x07064b50).putInt(0).putLong(cdEnd).putInt(1)
        z.putInt(0x06054b50).putShort(0).putShort(0).putShort(-1).putShort(-1).putInt(-1).putInt(-1).putShort(0)
        raf.write(z.array())
    }

    // ------------------------------------------------------------ kontrola gotowego pliku

    /**
     * Ponowny odczyt [file] z dysku, niezaleznie od zapisu: EOCD -> ZIP64 -> katalog centralny -> naglowki lokalne.
     * Kazdy obraz musi lezec dokladnie tam, skad skrypt recovery go czyta, miec te sama dlugosc i SHA-256;
     * skrypt w archiwum musi byc tym wygenerowanym. Na koniec standardowy czytnik ZIP musi otworzyc archiwum.
     */
    private fun verify(file: File, written: List<Entry>, images: List<Entry>, script: Entry) {
        class Cd(val method: Int, val csize: Long, val usize: Long, val local: Long)
        fun fail(msg: String): Nothing = throw IOException(tr("Kontrola ZIP nie przeszla: $msg - plik usuniety, NIE uzywaj",
            "ZIP verification failed: $msg - file deleted, DO NOT use", "Проверка ZIP не пройдена: $msg - файл удалён, НЕ используйте"))
        val cds = HashMap<String, Cd>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            fun read(at: Long, n: Int): ByteBuffer {
                if (at < 0 || at + n > len) fail("odczyt poza plikiem ($at+$n)")
                val a = ByteArray(n); raf.seek(at); raf.readFully(a)
                return ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
            }
            if (read(len - 22, 22).getInt(0) != 0x06054b50) fail("brak EOCD")
            val loc = read(len - 42, 20)
            if (loc.getInt(0) != 0x07064b50) fail("brak lokatora ZIP64")
            val z64 = read(loc.getLong(8), 56)
            if (z64.getInt(0) != 0x06064b50) fail("brak EOCD ZIP64")
            val count = z64.getLong(32); val cdSize = z64.getLong(40); val cdOff = z64.getLong(48)
            if (count != written.size.toLong()) fail("liczba plikow $count != ${written.size}")
            val cd = read(cdOff, cdSize.toInt())
            var p = 0
            repeat(count.toInt()) {
                if (cd.getInt(p) != 0x02014b50) fail("katalog centralny @${cdOff + p}")
                val method = cd.getShort(p + 10).toInt() and 0xFFFF
                var csize = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
                var usize = cd.getInt(p + 24).toLong() and 0xFFFFFFFFL
                val nl = cd.getShort(p + 28).toInt() and 0xFFFF
                val xl = cd.getShort(p + 30).toInt() and 0xFFFF
                val cl = cd.getShort(p + 32).toInt() and 0xFFFF
                var local = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val nb = ByteArray(nl); cd.position(p + 46); cd.get(nb)
                var x = p + 46 + nl
                while (x + 4 <= p + 46 + nl + xl) {
                    val id = cd.getShort(x).toInt() and 0xFFFF; val sz = cd.getShort(x + 2).toInt() and 0xFFFF
                    if (id == 1) {
                        var q = x + 4
                        if (usize == 0xFFFFFFFFL) { usize = cd.getLong(q); q += 8 }
                        if (csize == 0xFFFFFFFFL) { csize = cd.getLong(q); q += 8 }
                        if (local == 0xFFFFFFFFL) { local = cd.getLong(q) }
                    }
                    x += 4 + sz
                }
                cds[String(nb, Charsets.UTF_8)] = Cd(method, csize, usize, local)
                p += 46 + nl + xl + cl
            }
            val buf = ByteArray(4 shl 20)
            val total = images.sumOf { it.size }
            var done = 0L
            for (e in images + script) {
                val c = cds[e.name] ?: fail("brak ${e.name} w katalogu")
                if (c.method != 0 || c.csize != e.size || c.usize != e.size) fail("${e.name}: metoda/dlugosc")
                if (c.local != e.headerOffset) fail("${e.name}: naglowek @${c.local}, oczekiwano @${e.headerOffset}")
                val lh = read(c.local, 30)
                if (lh.getInt(0) != 0x04034b50) fail("${e.name}: brak naglowka lokalnego")
                val nl = lh.getShort(26).toInt() and 0xFFFF; val xl = lh.getShort(28).toInt() and 0xFFFF
                val nm = ByteArray(nl); raf.seek(c.local + 30); raf.readFully(nm)
                if (String(nm, Charsets.UTF_8) != e.name) fail("${e.name}: inna nazwa w naglowku")
                val data = c.local + 30 + nl + xl
                if (data != e.dataOffset) fail("${e.name}: dane @$data, skrypt czyta @${e.dataOffset}")
                if (data + e.size > len) fail("${e.name}: dane poza plikiem")
                val md = MessageDigest.getInstance("SHA-256")
                raf.seek(data)
                var left = e.size
                while (left > 0) {
                    val n = minOf(buf.size.toLong(), left).toInt()
                    raf.readFully(buf, 0, n); md.update(buf, 0, n)
                    left -= n
                    if (e !== script) { done += n; progress(done, total) }
                }
                if (hex(md.digest()) != e.sha) fail("${e.name}: SHA-256 inne niz przy zapisie")
                if (e === script) {
                    val got = ByteArray(e.size.toInt()); raf.seek(data); raf.readFully(got)
                    if (!got.contentEquals(e.bytes!!)) fail("update-binary rozni sie od wygenerowanego")
                }
            }
        }
        // standardowy czytnik (jak recovery): archiwum musi sie otworzyc i miec te same pliki
        val names = try {
            java.util.zip.ZipFile(file).use { z -> z.entries().toList().map { it.name }.toSet() }
        } catch (e: Exception) { fail("java.util.zip: $e") }
        if (names != written.map { it.name }.toSet()) fail("java.util.zip widzi inne pliki")
    }
}
