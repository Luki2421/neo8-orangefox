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
 *  - recovery najpierw tylko sprawdza: rozmiar super (musi dac sie odczytac i byc rowny), kazda partycja
 *    istnieje i miesci obraz, naglowki plikow ZIP leza tam, gdzie zapisal je builder, SHA-256 kazdego obrazu;
 *    dopiero potem zapisuje - dokladnie [size] bajtow obrazu (partycje logiczne + zera do konca bloku 4 KB,
 *    jak w super.img), pierwszy blad konczy instalacje, slot A ustawiany dopiero po zapisaniu wszystkiego;
 *  - recovery, flash_all.sh i flash_all.bat wgrywaja te same partycje (recovery.img wg opcji keepRecovery)
 *    i wszystkie sprawdzaja rozmiar super w telefonie przed pierwszym zapisem;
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

    /** Odcinek kopiowania dd: bloki [bs] B; [skip], [seek], [count] w blokach. */
    private class Seg(val bs: Long, val skip: Long, val seek: Long, val count: Long)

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
              keepRecovery: Boolean = true, sizeFrom: String? = null): File {
        val groups = (PHYS_GROUPS + "SYSTEM").associateWith { g ->
            File(folder, g).listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty().sortedBy { it.name }
        }
        return build(groups, folder, superSizeIn, disableVbmeta, out, keepRecovery, sizeFrom)
    }

    /** [groups]: CRITICAL/EXTRA/MODEM/BOOTLOADER/SYSTEM -> obrazy (np. wynik Frankena), [layoutFolder]: skad rozmiar super
     *  (super_def.json / super_groups.txt). [keepRecovery]: recovery.img nie trafia do zadnego instalatora. */
    fun build(groups: Map<String, List<File>>, layoutFolder: File, superSizeIn: Long?, disableVbmeta: Boolean, out: File,
              keepRecovery: Boolean = true, sizeFrom: String? = null): File {
        val sysImgs = groups["SYSTEM"].orEmpty().filter { it.length() > 0 }.associateBy { it.name.removeSuffix(".img") }
        val st = SuperFlasher(log).setup(layoutFolder, superSizeIn, sysImgs, sizeFrom)
        val plan = SuperBuilder(log).plan(st.images, st.group, st.groupMax, st.superSize)
        val physAll = PHYS_GROUPS.flatMap { g -> groups[g].orEmpty().filter { it.length() > 0 }.sortedBy { it.name }.map { g to it } }
            .sortedBy { (g, f) -> if (g == "BOOTLOADER" && f.name.startsWith("vbmeta")) 1 else 0 }
        val recImg = physAll.firstOrNull { it.second.name == "recovery.img" }
        val phys = physAll.filter { !SuperFlasher.skipRecovery(it.second.name.removeSuffix(".img"), keepRecovery) }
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
        entries += Entry("flash_all.bat", null, pcScriptBat(phys, st.images.keys.sorted(), st.superSize, recoveryNote).toByteArray(), 0)
        entries += Entry("flash_all.sh", null, pcScriptSh(phys, st.images.keys.sorted(), st.superSize, recoveryNote).toByteArray(), 0)
        entries += Entry("META-INF/com/google/android/updater-script", null, "#FRANKEN-HYBRID\n".toByteArray(), 0)
        val binEntry = Entry("META-INF/com/google/android/update-binary", null, ByteArray(0), 0)
        entries += binEntry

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
                    if (e === binEntry) e.bytes = recoveryScript(physEntries, metaEntry, logical, plan, st.superSize, recoveryNote).toByteArray()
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

    // ------------------------------------------------------------ skrypty

    /** Dokladnie [size] bajtow z ZIP-a (dane @ [src]) do celu od [dst]: bloki 1 MB, potem 4 KB, reszta po 1 B. */
    private fun segs(src: Long, dst: Long, size: Long): List<Seg> {
        if (src % MB != 0L || dst % MB != 0L) throw IOException("Wyrownanie: $src $dst $size")
        val out = ArrayList<Seg>()
        val mb = size / MB
        if (mb > 0) out += Seg(MB, src / MB, dst / MB, mb)
        var done = mb * MB
        val k4 = (size - done) / 4096
        if (k4 > 0) out += Seg(4096, (src + done) / 4096, (dst + done) / 4096, k4)
        done += k4 * 4096
        if (size > done) out += Seg(1, src + done, dst + done, size - done)
        return out
    }

    private fun wrArgs(s: List<Seg>) = s.joinToString(" ") { "${it.bs} ${it.skip} ${it.seek} ${it.count}" }
    private fun rdArgs(s: List<Seg>) = s.joinToString(" ") { "${it.bs} ${it.skip} ${it.count}" }

    private fun recoveryScript(phys: List<Pair<String, Entry>>, meta: Entry, logical: List<Pair<String, Entry>>,
                               plan: SuperBuilder.Plan, superSize: Long, recoveryNote: String): String {
        val images = phys.map { it.second } + meta + logical.map { it.second }
        val s = StringBuilder(SCRIPT_HEAD.replace('§', '$'))
        fun line(l: String) { s.append(l).append('\n') }
        fun q(t: String) = t.replace("\"", "'").replace("$", "").replace("`", "'")
        line("ui \"- Firmware: ${phys.size} partycji fizycznych na oba sloty; system: ${logical.size} partycji logicznych na slot A\"")
        line("ui \"- Slot B w super zostaje pusty - to NIE jest kopia zapasowa / slot B stays empty - NOT a backup\"")
        line("ui \"- ${q(recoveryNote)}\"")
        line("ui \"- 1/2 Kontrola przed zapisem - nic nie jest zapisywane / pre-flight check - nothing is written\"")
        line("command -v dd >/dev/null 2>&1 || die \"brak dd w recovery / no dd in recovery\"")
        line("[ -e \"\$BD/super\" ] || die \"brak partycji super / no super partition\"")
        line("wok \"\$BD/super\" super")
        line("v=\$(secs \"\$BD/super\")")
        line("[ -n \"\$v\" ] || die \"nie mozna odczytac rozmiaru super - nie wiadomo, czy ZIP pasuje do telefonu / cannot read super size\"")
        line("[ \"\$v\" = ${superSize / 512} ] || die \"super w telefonie: \$v sektorow, w ZIP: ${superSize / 512} - inny model? / super size differs - wrong model?\"")
        for ((n, e) in phys) line("need $n ${(e.size + 511) / 512}")
        for (e in images) line("hdr ${e.headerOffset} ${e.headerOffset + 30} ${e.name.toByteArray(Charsets.UTF_8).size} \"${e.name}\"")
        line("lg \"  partycje i uklad ZIP: ok\"")
        line("SHA=")
        line("for c in \"toybox sha256sum\" sha256sum \"busybox sha256sum\"; do")
        line("  h=\$(printf abc | \$c 2>/dev/null); h=\${h%% *}")
        line("  [ \"\$h\" = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad ] && { SHA=\$c; break; }")
        line("done")
        line("[ -n \"\$SHA\" ] || die \"brak sha256sum w recovery - nie mozna sprawdzic obrazow / no sha256sum in recovery\"")
        line("ui \"- SHA-256: ${images.size} obrazow, ${images.sumOf { it.size } / MB} MB...\"")
        for (e in images) line("chk \"${e.name}\" ${e.sha} ${rdArgs(segs(e.dataOffset, 0, e.size))}")
        line("ui \"- Kontrola OK / check OK\"")
        line("ui \"- 2/2 Zapis / writing\"")
        line("for m in /system_root /system /vendor /product /odm /system_ext; do umount -l \$m 2>/dev/null; done")
        line("ui \"- Partycje fizyczne slot A / physical partitions slot A\"")
        for ((n, e) in phys) line("pw a $n ${wrArgs(segs(e.dataOffset, 0, e.size))}")
        line("ui \"- Partycje fizyczne slot B / physical partitions slot B\"")
        for ((n, e) in phys) line("pw b $n ${wrArgs(segs(e.dataOffset, 0, e.size))}")
        // stare mapowania partycji logicznych (dm) - recovery (AERA) mogl je miec otwarte; po zmianie tablicy super
        // zostalyby nieaktualne i odswiezanie partycji w recovery sie zawiesza
        line("ui \"- super: odmapowanie starych partycji / unmapping old partitions\"")
        line("for n in ${logical.joinToString(" ") { it.first }}; do for x in _a _b; do d=/dev/block/mapper/\$n\$x; [ -e \$d ] || continue; " +
            "umount -l \$(grep \"\$(readlink -f \$d) \" /proc/mounts | cut -d' ' -f2) 2>/dev/null; " +
            "dmctl delete \$n\$x >/dev/null 2>&1 || dmsetup remove \$n\$x >/dev/null 2>&1; lg \"  unmap \$n\$x\"; done; done")
        // Virtual A/B: niedokonczona aktualizacja OTA (snapshoty) w /metadata zablokowalaby start z nowym super
        // (to samo robi "fastboot snapshot-update cancel")
        line("ui \"- Virtual A/B: czyszczenie stanu aktualizacji OTA / clearing OTA update state\"")
        line("MNT=0; grep -q \" /metadata \" /proc/mounts || { mount /metadata 2>/dev/null && MNT=1; }")
        line("if [ -d /metadata/ota ]; then rm -f /metadata/ota/state /metadata/ota/snapshot-boot 2>/dev/null; rm -rf /metadata/ota/snapshots/* 2>/dev/null; lg \"  /metadata/ota: stan wyczyszczony\"; fi")
        line("[ \$MNT = 1 ] && umount /metadata 2>/dev/null")
        line("ui \"- super: metadane / metadata\"")
        line("wr \"\$BD/super\" super_meta ${wrArgs(segs(meta.dataOffset, 0, meta.size))}")
        line("ui \"- super: partycje logiczne / logical partitions (slot a)\"")
        for ((n, e) in logical) {
            val off = plan.offsets.getValue(n)
            line("ui \"  ${n}_a\"")
            line("wr \"\$BD/super\" ${n}_a ${wrArgs(segs(e.dataOffset, off, e.size))}")
            val pad = (4096 - e.size % 4096) % 4096
            if (pad > 0) line("zf \"\$BD/super\" ${n}_a ${off + e.size} $pad")
        }
        line("sync")
        line("echo 3 > /proc/sys/vm/drop_caches 2>/dev/null")
        line("ui \"- Zapisano wszystko: ${phys.size} x 2 sloty + super (${logical.size}) / all written\"")
        line("if command -v bootctl >/dev/null 2>&1; then")
        line("  bootctl set-active-boot-slot 0 || { ui \"! Wszystko zapisane, ale bootctl nie ustawil slotu A - ustaw recznie: Reboot > Slot A\"; ui \"! All written, but bootctl failed - set slot A manually\"; exit 1; }")
        line("  ui \"- Aktywny slot / active slot: a\"")
        line("else ui \"- Ustaw slot A w recovery (Reboot > Slot A) / set slot A in recovery\"; fi")
        line("ui \"- GOTOWE / DONE. Przy zmianie systemu zrob Format Data / Format Data when changing system\"")
        line("exit 0")
        return s.toString()
    }

    private fun pcScriptBat(phys: List<Pair<String, File>>, logical: List<String>, superSize: Long, recoveryNote: String): String {
        val b = StringBuilder("@echo off\r\ncd /d \"%~dp0\"\r\nset FB=fastboot\r\nif exist platform-tools\\fastboot.exe set FB=platform-tools\\fastboot.exe\r\n")
        b.append("echo Hybrid super flasher - telefon w BOOTLOADER (fastboot)\r\n")
        b.append("echo Firmware na oba sloty, system na slot A. Slot B zostaje pusty - to NIE jest kopia zapasowa.\r\n")
        b.append("echo ${recoveryNote.replace(Regex("[%&|<>^()\"]"), "")}\r\n%FB% devices || goto err\r\npause\r\n")
        b.append(SuperFlasher.pcSuperCheckBat(superSize))
        b.append(SuperFlasher.PC_OTA_BAT)
        for ((g, f) in phys) b.append("%FB% flash --slot=all ${f.name.removeSuffix(".img")} \"$g\\${f.name}\" || goto err\r\n")
        b.append("%FB% flash super \"SUPER\\super_meta.img\" || goto err\r\necho Ostatni etap w fastbootd / last stage in fastbootd\r\n%FB% reboot fastboot || goto err\r\n").append(SuperFlasher.PC_OTA_BAT)
        for (n in logical) b.append("%FB% flash ${n}_a \"SYSTEM\\$n.img\" || goto err\r\n")
        b.append("set \"W=\"\r\nset /p W=Wyczyscic dane / wipe data? (t/n): \r\nif /i \"%W%\"==\"t\" (%FB% -w || goto err)\r\nif /i \"%W%\"==\"y\" (%FB% -w || goto err)\r\n")
        b.append("%FB% --set-active=a || goto err\r\n%FB% reboot || goto err\r\necho OK\r\npause\r\nexit /b 0\r\n:err\r\necho BLAD - sprawdz stan partycji i slotow / ERROR - check partitions and active slot\r\npause\r\nexit /b 1\r\n")
        b.append(SuperFlasher.PC_BADSIZE_BAT)
        return b.toString()
    }

    private fun pcScriptSh(phys: List<Pair<String, File>>, logical: List<String>, superSize: Long, recoveryNote: String): String {
        val b = StringBuilder("#!/bin/sh\nset -e\ncd \"$(dirname \"$0\")\"\nFB=fastboot\n[ -x platform-tools/fastboot ] && FB=platform-tools/fastboot\n")
        b.append("echo 'Hybrid super flasher - telefon w BOOTLOADER (fastboot)'\n")
        b.append("echo 'Firmware na oba sloty, system na slot A. Slot B zostaje pusty - to NIE jest kopia zapasowa.'\n")
        b.append("echo '${recoveryNote.replace("'", "")}'\n\$FB devices\n")
        b.append(SuperFlasher.pcSuperCheckSh(superSize))
        b.append(SuperFlasher.PC_OTA_SH)
        for ((g, f) in phys) b.append("\$FB flash --slot=all ${f.name.removeSuffix(".img")} \"$g/${f.name}\"\n")
        b.append("\$FB flash super SUPER/super_meta.img\necho 'Ostatni etap w fastbootd / last stage in fastbootd'\n\$FB reboot fastboot\n").append(SuperFlasher.PC_OTA_SH)
        for (n in logical) b.append("\$FB flash ${n}_a \"SYSTEM/$n.img\"\n")
        b.append("printf 'Wipe data? (y/n): '; read W\ncase \"\$W\" in y|Y|t|T) \$FB -w ;; esac\n\$FB --set-active=a\n\$FB reboot\necho OK\n")
        return b.toString()
    }
}

/** Funkcje skryptu recovery (§ = $). Zmienne bez "local" - zgodne z mksh, ash i dash. */
private const val SCRIPT_HEAD = """#!/sbin/sh
# Franken Flasher - hybrid super flasher (recovery)
# 1) kontrola - nic nie jest zapisywane: rozmiar super, kazda partycja istnieje i miesci obraz,
#    pliki ZIP leza tam, gdzie zapisal je builder (przepakowany ZIP = odmowa), SHA-256 kazdego obrazu
# 2) zapis dokladnie tych bajtow; pierwszy blad konczy instalacje; slot A dopiero po zapisaniu wszystkiego
OUTFD=/proc/self/fd/§2
ZIP="§3"
LOG="§{ZIP%.*}.log"
echo "Franken hybrid §(date)" > "§LOG" 2>/dev/null || LOG=/tmp/franken_hybrid.log
ui() { echo "ui_print §1" >> §OUTFD; echo "ui_print" >> §OUTFD; echo "§1" >> "§LOG"; }
lg() { echo "§1" >> "§LOG"; }
die() {
  ui "! §1"
  ui "! PRZERWANO PRZED ZAPISEM - nic nie zostalo zapisane"
  ui "! ABORTED BEFORE WRITING - nothing was written"
  exit 1
}
fail() {
  sync
  ui "! BLAD ZAPISU / WRITE ERROR: §1"
  ui "! Zapis zatrzymany, slot NIE zostal przelaczony / stopped, slot NOT switched"
  ui "! Nie uruchamiaj systemu - wgraj ZIP ponownie albo flash_all na PC"
  ui "! Do not boot - flash the ZIP again or use flash_all on PC"
  exit 1
}
BD=/dev/block/bootdevice/by-name
[ -d "§BD" ] || BD=/dev/block/by-name
# rozmiar w sektorach 512 B; liczby porownywane jako tekst albo male (powloka recovery bywa 32-bitowa)
secs() {
  v=§(blockdev --getsz "§1" 2>/dev/null)
  case "§v" in ''|*[!0-9]*) v=§(cat "/sys/class/block/§(basename "§(readlink -f "§1")")/size" 2>/dev/null) ;; esac
  case "§v" in ''|*[!0-9]*) v= ;; esac
  echo "§v"
}
# wok SCIEZKA NAZWA - partycja zapisywalna (nie zablokowana flaga ro)
wok() {
  [ -w "§1" ] || die "§2: brak prawa zapisu / not writable"
  [ "§(cat "/sys/class/block/§(basename "§(readlink -f "§1")")/ro" 2>/dev/null)" = 1 ] && die "§2: partycja tylko do odczytu (ro) / read-only partition"
  return 0
}
# need NAZWA SEKTORY - partycja fizyczna (para _a/_b albo pojedyncza) istnieje, jest zapisywalna i miesci obraz
need() {
  if [ -e "§BD/§{1}_a" ] || [ -e "§BD/§{1}_b" ]; then l="§{1}_a §{1}_b"; else l=§1; fi
  for p in §l; do
    [ -e "§BD/§p" ] || die "brak partycji §p / partition §p not found"
    wok "§BD/§p" §p
    v=§(secs "§BD/§p")
    [ -n "§v" ] || die "nie mozna odczytac rozmiaru §p / cannot read size of §p"
    [ "§v" -ge "§2" ] || die "§p za mala: §v sektorow, obraz potrzebuje §2 / §p too small"
  done
}
# hdr NAGLOWEK POZ_NAZWY DL_NAZWY NAZWA - plik lezy tam, gdzie zapisal go builder
SIG=§(printf 'PK\003\004')
hdr() {
  [ "§(dd if="§ZIP" bs=1 skip=§1 count=4 2>/dev/null)" = "§SIG" ] &&
  [ "§(dd if="§ZIP" bs=1 skip=§2 count=§3 2>/dev/null)" = "§4" ] ||
    die "ZIP zmieniony (przepakowany albo uszkodzony): §4 nie lezy tam, gdzie zapisal go Franken / ZIP repacked or damaged"
}
# rd bs skip count ... - dane obrazu z ZIP-a na stdout
rd() { while [ §# -ge 3 ]; do dd if="§ZIP" bs=§1 skip=§2 count=§3 2>/dev/null; shift 3; done; }
# chk NAZWA SHA256 bs skip count ...
chk() {
  n=§1; h0=§2; shift 2
  h=§(rd "§@" | §SHA); h=§{h%% *}
  [ "§h" = "§h0" ] || die "§n: SHA-256 niezgodne - ZIP uszkodzony / checksum mismatch, damaged ZIP"
  lg "  sha256 ok §n"
}
# wr CEL NAZWA bs skip seek count ... - zapis dokladnie tych bajtow; blad = koniec
wr() {
  t=§1; n=§2; shift 2
  while [ §# -ge 4 ]; do
    dd if="§ZIP" of="§t" bs=§1 skip=§2 seek=§3 count=§4 conv=notrunc 2>>"§LOG" || fail "§n"
    shift 4
  done
  lg "  ok §n"
}
# zf CEL NAZWA OD ILE - zera do konca ostatniego bloku 4 KB partycji logicznej (jak w super.img)
zf() { dd if=/dev/zero of="§1" bs=1 seek=§3 count=§4 conv=notrunc 2>>"§LOG" || fail "§2"; }
# pw a|b NAZWA bs skip seek count ... - partycja fizyczna w slocie a/b (pojedyncza tylko przy a)
pw() {
  s=§1; n=§2; shift 2
  if [ -e "§BD/§{n}_a" ] || [ -e "§BD/§{n}_b" ]; then t=§{n}_§s; else [ "§s" = a ] || return 0; t=§n; fi
  ui "  §t"
  wr "§BD/§t" "§t" "§@"
}
ui "- Log: §LOG"
ui "**************************************"
ui " Franken Flasher - hybrid super flasher"
ui "**************************************"
"""
