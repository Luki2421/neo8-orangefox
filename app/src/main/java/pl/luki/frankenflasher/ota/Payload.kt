package pl.luki.frankenflasher.ota

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class Extent(val start: Long, val num: Long)
class Op(val type: Int, val dataOffset: Long, val dataLength: Long, val dst: List<Extent>)
class PartUpdate(val name: String, val size: Long, val ops: List<Op>, val hash: ByteArray?)
class DynGroup(val name: String, val size: Long, val partitions: List<String>)

class PayloadInfo(val blockSize: Int, val parts: List<PartUpdate>, val dataStart: Long, val dynamic: Set<String>, val groups: List<DynGroup> = emptyList())

object OpType {
    const val REPLACE = 0
    const val REPLACE_BZ = 1
    const val ZERO = 6
    const val DISCARD = 7
    const val REPLACE_XZ = 8
    const val ZSTD = 14
}

/** Strumien z fragmentu pliku (odczyty pozycyjne - bezpieczne dla wielu watkow). */
class RegionInputStream(private val ch: FileChannel, private var pos: Long, len: Long) : InputStream() {
    private var left = len
    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = ch.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), left).toInt()), pos)
        if (n <= 0) return -1
        pos += n; left -= n
        return n
    }
}

object PayloadParser {
    fun readAt(ch: FileChannel, pos: Long, len: Int): ByteArray {
        val bb = ByteBuffer.allocate(len)
        var p = pos
        while (bb.hasRemaining()) { val n = ch.read(bb, p); if (n < 0) throw EOFException(); p += n }
        return bb.array()
    }

    /** [base] = przesuniecie payload.bin w pliku (0 dla samego payload.bin, >0 wewnatrz ZIP). */
    fun parse(ch: FileChannel, base: Long): PayloadInfo {
        val h = ByteBuffer.wrap(readAt(ch, base, 24)).order(ByteOrder.BIG_ENDIAN)
        if (String(h.array(), 0, 4, Charsets.US_ASCII) != "CrAU") throw IllegalArgumentException("To nie jest payload.bin (brak CrAU)")
        val ver = h.getLong(4)
        val manSize = h.getLong(12)
        val sigSize = if (ver >= 2) h.getInt(20).toLong() and 0xFFFFFFFFL else 0L
        val hdr = if (ver >= 2) 24L else 20L
        val man = Pb(readAt(ch, base + hdr, manSize.toInt()))
        var blockSize = 4096
        val parts = ArrayList<PartUpdate>()
        val dynamic = HashSet<String>()
        val groups = ArrayList<DynGroup>()
        while (man.more()) {
            val (f, wt) = man.tag()
            when {
                f == 3 && wt == 0 -> blockSize = man.varint().toInt()
                f == 13 && wt == 2 -> parts += parsePart(man.sub())
                f == 15 && wt == 2 -> parseDynamic(man.sub(), dynamic, groups)
                else -> man.skip(wt)
            }
        }
        return PayloadInfo(blockSize, parts, base + hdr + manSize + sigSize, dynamic, groups)
    }

    private fun parsePart(m: Pb): PartUpdate {
        var name = ""
        var size = 0L
        var hash: ByteArray? = null
        val ops = ArrayList<Op>()
        while (m.more()) {
            val (f, wt) = m.tag()
            when {
                f == 1 && wt == 2 -> name = m.string()
                f == 7 && wt == 2 -> {
                    val pi = m.sub()
                    while (pi.more()) {
                        val (g, w) = pi.tag()
                        when {
                            g == 1 && w == 0 -> size = pi.varint()
                            g == 2 && w == 2 -> hash = pi.bytes()
                            else -> pi.skip(w)
                        }
                    }
                }
                f == 8 && wt == 2 -> ops += parseOp(m.sub())
                else -> m.skip(wt)
            }
        }
        return PartUpdate(name, size, ops, hash)
    }

    private fun parseOp(m: Pb): Op {
        var type = 0; var off = 0L; var len = 0L
        val dst = ArrayList<Extent>()
        while (m.more()) {
            val (f, wt) = m.tag()
            when {
                f == 1 && wt == 0 -> type = m.varint().toInt()
                f == 2 && wt == 0 -> off = m.varint()
                f == 3 && wt == 0 -> len = m.varint()
                f == 6 && wt == 2 -> {
                    val e = m.sub(); var s = 0L; var n = 0L
                    while (e.more()) { val (g, w) = e.tag(); when { g == 1 && w == 0 -> s = e.varint(); g == 2 && w == 0 -> n = e.varint(); else -> e.skip(w) } }
                    dst += Extent(s, n)
                }
                else -> m.skip(wt)
            }
        }
        return Op(type, off, len, dst)
    }

    private fun parseDynamic(m: Pb, out: MutableSet<String>, groups: MutableList<DynGroup>) {
        while (m.more()) {
            val (f, wt) = m.tag()
            if (f == 1 && wt == 2) {
                val g = m.sub()
                var name = ""; var size = 0L; val names = ArrayList<String>()
                while (g.more()) {
                    val (h, w) = g.tag()
                    when {
                        h == 1 && w == 2 -> name = g.string()
                        h == 2 && w == 0 -> size = g.varint()
                        h == 3 && w == 2 -> { val n = g.string(); out += n; names += n }
                        else -> g.skip(w)
                    }
                }
                groups += DynGroup(name, size, names)
            } else m.skip(wt)
        }
    }
}

/** Znajduje payload.bin w ZIP (musi byc STORED); obsluguje ZIP64. Zwraca przesuniecie danych lub null. */
object ZipLocator {
    private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    /** Wpis katalogu centralnego (rozmiary i przesuniecie z ZIP64, jesli sa). */
    class Entry(val name: String, val method: Int, val flags: Int, val comp: Long, val uncomp: Long, val lho: Long) {
        val encrypted get() = flags and 1 != 0
        val isDir get() = name.endsWith("/") || name.endsWith("\\")
    }

    /** Plik z ZIP (STORED albo DEFLATE) po nazwie - dla malych plikow typu META/super_def.json. */
    fun readEntry(ch: FileChannel, match: (String) -> Boolean): Pair<String, ByteArray>? {
        var found: Pair<String, ByteArray>? = null
        scan(ch) { e ->
            if (!match(e.name) || e.uncomp > (16 shl 20) || e.comp > (16 shl 20) || e.encrypted) return@scan false
            val data = try { dataOffset(ch, e) } catch (_: Exception) { return@scan false }
            val raw = PayloadParser.readAt(ch, data, e.comp.toInt())
            val bytes = when (e.method) {
                0 -> raw
                8 -> {
                    val inf = java.util.zip.Inflater(true)
                    inf.setInput(raw)
                    val out = ByteArray(e.uncomp.toInt())
                    var n = 0
                    while (n < out.size && !inf.finished()) { val r = inf.inflate(out, n, out.size - n); if (r == 0 && inf.needsInput()) break; n += r }
                    inf.end(); out
                }
                else -> return@scan false
            }
            found = e.name to bytes
            true
        }
        return found
    }

    fun findStored(ch: FileChannel, entry: String): Long? {
        var res: Long? = null
        scan(ch) { e ->
            if (e.name != entry) return@scan false
            if (e.method != 0) throw IllegalArgumentException("$entry w ZIP jest skompresowany - rozpakuj ZIP i wybierz sam payload.bin")
            res = dataOffset(ch, e)
            true
        }
        return res
    }

    /** Wszystkie wpisy ZIP (bez czytania danych). */
    fun entries(ch: FileChannel): List<Entry> {
        val all = ArrayList<Entry>()
        scan(ch) { all += it; false }
        return all
    }

    /**
     * Poczatek danych wpisu (za naglowkiem lokalnym). Gdy pod przesunieciem z katalogu nie ma naglowka (ZIP > 4 GB bez
     * ZIP64 - przesuniecie obciete do 32 bitow), szuka go o wielokrotnosci 4 GB dalej, sprawdzajac nazwe pliku.
     */
    fun dataOffset(ch: FileChannel, e: Entry): Long {
        val size = ch.size()
        val want = e.name.toByteArray(Charsets.UTF_8)
        for (k in 0..15) {
            val lho = e.lho + k * (1L shl 32)
            if (lho + 30 > size) break
            val lh = le(PayloadParser.readAt(ch, lho, 30))
            if (lh.getInt(0) != 0x04034b50) continue
            val n = lh.getShort(26).toInt() and 0xFFFF
            val x = lh.getShort(28).toInt() and 0xFFFF
            if (k > 0 && (n != want.size || !PayloadParser.readAt(ch, lho + 30, n).contentEquals(want))) continue
            return lho + 30 + n + x
        }
        throw IllegalArgumentException("Uszkodzony naglowek ZIP (${e.name})")
    }

    /** Ostatni powod, dla ktorego nie znaleziono katalogu centralnego (do komunikatow). */
    @Volatile var lastProblem: String? = null
        private set

    /** [shift] - dane doklejone przed ZIP (np. naglowek SFX): o tyle przesuniete sa wszystkie przesuniecia z katalogu. */
    private class Cd(val off: Long, val size: Long, val zip64: Boolean, val shift: Long) {
        /** ZIP > 4 GB bez ZIP64: przesuniecia i rozmiary w katalogu obciete do 32 bitow - poprawiane w [scan]. */
        var wrapped = false
        /** Katalog juz wczytany z konca pliku (bez ponownego odczytu - wazne dla [HttpChannel]). */
        var bytes: ByteArray? = null
    }

    /** Wczytany koniec pliku: odczyty, ktore sie w nim mieszcza, ida z pamieci (HttpChannel - kazdy skok to nowe polaczenie). */
    private class Tail(val ch: FileChannel, val start: Long, val b: ByteArray) {
        fun has(pos: Long, len: Long) = pos >= start && pos + len <= start + b.size
        fun get(pos: Long, len: Int): ByteArray =
            if (has(pos, len.toLong())) b.copyOfRange((pos - start).toInt(), (pos - start).toInt() + len) else PayloadParser.readAt(ch, pos, len)
    }

    private fun u16(b: ByteBuffer, o: Int) = b.getShort(o).toInt() and 0xFFFF
    private fun u32(b: ByteBuffer, o: Int) = b.getInt(o).toLong() and 0xFFFFFFFFL

    /** Szuka wstecz od [from] (max [range] B) sygnatury [sig]; zwraca jej pozycje. */
    private fun searchBack(t: Tail, from: Long, sig: Int, range: Int): Long? {
        val start = maxOf(0L, from - range)
        val len = (from - start).toInt()
        if (len < 4) return null
        val b = le(t.get(start, len))
        for (i in len - 4 downTo 0) if (b.getInt(i) == sig) return start + i
        return null
    }

    /** Katalog centralny wg rekordu EOCD w [pos]; kilka prob, gdy przesuniecie nie pasuje (ZIP64, obciete 32 bity, SFX). */
    private fun parseEocd(t: Tail, pos: Long, size: Long): Cd? {
        val e = le(t.get(pos, 22))
        var disk = u16(e, 4).toLong(); var cdDisk = u16(e, 6).toLong()
        var count = u16(e, 10).toLong(); var cdSize = u32(e, 12); var cdOff = u32(e, 16)
        var end = pos
        var zip64 = false
        if (count == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL || disk == 0xFFFFL || cdDisk == 0xFFFFL) {
            var z64: Long? = null
            if (pos >= 20) {
                val loc = le(t.get(pos - 20, 20))
                if (loc.getInt(0) == 0x07064b50) z64 = loc.getLong(8)
            }
            if (z64 == null || z64 < 0 || z64 + 56 > size || le(t.get(z64, 4)).getInt(0) != 0x06064b50)
                z64 = searchBack(t, pos, 0x06064b50, 1 shl 16)
            if (z64 != null) {
                val z = le(t.get(z64, 56))
                disk = u32(z, 16); cdDisk = u32(z, 20); count = z.getLong(32); cdSize = z.getLong(40); cdOff = z.getLong(48)
                end = z64; zip64 = true
            } else if (disk == 0xFFFFL && cdDisk == 0xFFFFL) { disk = 0; cdDisk = 0 }
        }
        if (disk != 0L || cdDisk != 0L) {
            lastProblem = pl.luki.frankenflasher.tr("archiwum wieloczesciowe (czesc ${disk + 1}) - potrzebne wszystkie czesci; polacz je albo rozpakuj na komputerze",
                "multi-part archive (part ${disk + 1}) - all parts needed; join them or extract on a PC",
                "многотомный архив (часть ${disk + 1}) - нужны все части")
            return null
        }
        val cands = LinkedHashSet<Long>()
        cands += cdOff
        if (cdSize in 1..end) cands += end - cdSize
        var k = cdOff + (1L shl 32)
        while (k < size && cands.size < 20) { cands += k; k += 1L shl 32 }
        for (c in cands) {
            if (c < 0 || c + 46 > size) continue
            if (le(t.get(c, 4)).getInt(0) != 0x02014b50) continue
            val len = if (c < end) end - c else cdSize
            if (len < 46 || len > (1L shl 30)) continue
            val shift = if ((c - cdOff) % (1L shl 32) != 0L) c - cdOff else 0L
            return Cd(c, len, zip64, shift).also {
                it.wrapped = !zip64 && shift == 0L && c != cdOff
                if (t.has(c, len)) it.bytes = t.get(c, len.toInt())
            }
        }
        lastProblem = pl.luki.frankenflasher.tr("jest koniec ZIP (EOCD), ale katalog centralny nie pasuje (wpisow $count, przesuniecie $cdOff)",
            "the ZIP end record (EOCD) is there but the central directory doesn't match (entries $count, offset $cdOff)",
            "есть конец ZIP (EOCD), но центральный каталог не совпадает (записей $count, смещение $cdOff)")
        return null
    }

    /** Katalog centralny: EOCD w ostatnich 64 KB, a gdy go nie ma (dane doklejone za ZIP) - dalej wstecz, do 16 MB. */
    private fun locate(ch: FileChannel): Cd? {
        val size = ch.size()
        if (size < 22) {
            lastProblem = pl.luki.frankenflasher.tr("rozmiar $size B - plik pusty albo niedostepny do odczytu losowego (skopiuj go do pamieci telefonu i wybierz stamtad)",
                "size $size B - empty file or no random access (copy it to the phone storage and pick it there)",
                "размер $size Б - пустой файл или нет произвольного доступа (скопируйте его в память телефона)")
            return null
        }
        var window = minOf(size, 65_557L)
        var done = size          // od tej pozycji w gore juz przeszukane
        var problem: String? = null
        while (true) {
            val start = size - window
            val t = Tail(ch, start, PayloadParser.readAt(ch, start, (minOf(done + 3, size) - start).toInt()))
            val buf = t.b
            // pierwsze okno: EOCD (22 B) musi sie zmiescic przed koncem pliku; kolejne - tylko pozycje ponizej juz przeszukanych
            for (i in (if (done == size) buf.size - 22 else (done - start).toInt() - 1) downTo 0) {
                if (buf[i] == 0x50.toByte() && buf[i + 1] == 0x4b.toByte() && buf[i + 2] == 0x05.toByte() && buf[i + 3] == 0x06.toByte()) {
                    lastProblem = null
                    parseEocd(t, start + i, size)?.let { return it }
                    if (problem == null) problem = lastProblem   // najblizszy konca EOCD jest najpewniej prawdziwy
                }
            }
            done = start
            if (window >= size || window >= (16L shl 20)) break
            window = minOf(size, if (window < (1L shl 20)) 1L shl 20 else 16L shl 20)
        }
        lastProblem = problem ?: (pl.luki.frankenflasher.tr("brak konca ZIP (EOCD) w ostatnich ${(minOf(size, 16L shl 20) + 1023) shr 10} KB - plik niepelny (przerwane pobieranie/kopiowanie?) albo to nie ZIP",
            "no ZIP end record (EOCD) in the last ${(minOf(size, 16L shl 20) + 1023) shr 10} KB - incomplete file (interrupted download/copy?) or not a ZIP",
            "нет конца ZIP (EOCD) в последних ${(minOf(size, 16L shl 20) + 1023) shr 10} КБ - файл неполный (прерванная загрузка/копирование?) или это не ZIP") + sizeHint(size))
        return null
    }

    /** Podpowiedz z samego rozmiaru: obciecie FAT32 albo okragly rozmiar czesci archiwum dzielonego. */
    private fun sizeHint(size: Long): String = when {
        size == 0xFFFFFFFFL || size == 1L shl 32 -> pl.luki.frankenflasher.tr("; rozmiar = dokladnie 4 GB - obciety przy kopiowaniu przez FAT32 (karta SD/pendrive)?",
            "; size = exactly 4 GB - cut when copied via FAT32 (SD card/USB stick)?", "; размер = ровно 4 ГБ - обрезан при копировании через FAT32?")
        size % (1L shl 20) == 0L || size % 1_000_000L == 0L -> pl.luki.frankenflasher.tr("; rozmiar okragly (${size / 1_000_000} MB) - to wyglada na czesc archiwum dzielonego (.001/.z01/.part1), potrzebne wszystkie czesci",
            "; round size (${size / 1_000_000} MB) - looks like one part of a split archive (.001/.z01/.part1), all parts needed",
            "; круглый размер (${size / 1_000_000} МБ) - похоже на часть разделённого архива (.001/.z01/.part1)")
        else -> ""
    }

    /** Opis pliku do komunikatu o bledzie: rozmiar, format z naglowka, pierwszy wpis, katalog centralny. */
    fun describe(ch: FileChannel): String = try {
        val size = ch.size()
        val head = if (size >= 8) PayloadParser.readAt(ch, 0, 8) else ByteArray(0)
        fun at(i: Int, v: Int) = head.size > i && (head[i].toInt() and 0xFF) == v
        val fmt = when {
            at(0, 0x50) && at(1, 0x4B) && at(2, 3) && at(3, 4) -> "ZIP"
            at(0, 0x50) && at(1, 0x4B) && at(2, 7) && at(3, 8) -> pl.luki.frankenflasher.tr("ZIP dzielony (czesc 1)", "split ZIP (part 1)", "разделённый ZIP (часть 1)")
            at(0, 0x37) && at(1, 0x7A) && at(2, 0xBC) && at(3, 0xAF) -> pl.luki.frankenflasher.tr("7z - to nie ZIP, mimo nazwy", "7z - not a ZIP despite the name", "7z - это не ZIP")
            at(0, 0x52) && at(1, 0x61) && at(2, 0x72) && at(3, 0x21) -> pl.luki.frankenflasher.tr("RAR - to nie ZIP, mimo nazwy", "RAR - not a ZIP despite the name", "RAR - это не ZIP")
            head.isEmpty() -> "-"
            else -> pl.luki.frankenflasher.tr("nieznany naglowek ", "unknown header ", "неизвестный заголовок ") + head.joinToString(" ") { "%02X".format(it) }
        }
        val first = if (fmt == "ZIP" && size >= 30) {
            val lh = le(PayloadParser.readAt(ch, 0, 30))
            val n = minOf(lh.getShort(26).toInt() and 0xFFFF, 200)
            ", " + pl.luki.frankenflasher.tr("pierwszy plik", "first file", "первый файл") + ": " + String(PayloadParser.readAt(ch, 30, n), Charsets.UTF_8)
        } else ""
        val cd = locate(ch)
        val cdTxt = if (cd != null) ", " + pl.luki.frankenflasher.tr("katalog centralny", "central directory", "центральный каталог") +
            " @${cd.off} (${cd.size} B${if (cd.zip64) ", ZIP64" else ""}${if (cd.shift != 0L) ", +${cd.shift} B" else ""})" else ", " + (lastProblem ?: "?")
        "%d B (%.2f GB), %s%s%s".format(size, size / 1073741824.0, fmt, first, cdTxt)
    } catch (e: Exception) { e.toString() }

    /** Strumien rozpakowanego wpisu (STORED albo DEFLATE) - czytany prosto z ZIP, bez plikow tymczasowych. */
    fun open(ch: FileChannel, e: Entry): InputStream {
        if (e.encrypted) throw java.io.IOException(pl.luki.frankenflasher.tr("${e.name}: ZIP zabezpieczony haslem - nieobslugiwany",
            "${e.name}: password-protected ZIP - not supported", "${e.name}: ZIP с паролем - не поддерживается"))
        val off = dataOffset(ch, e)
        return when (e.method) {
            0 -> RegionInputStream(ch, off, e.uncomp)
            8 -> {
                val inf = java.util.zip.Inflater(true)
                // Inflater w trybie "nowrap" potrzebuje jednego dodatkowego bajtu na koncu danych (jak java.util.zip.ZipFile)
                val raw = java.io.SequenceInputStream(RegionInputStream(ch, off, e.comp), java.io.ByteArrayInputStream(ByteArray(1)))
                object : java.util.zip.InflaterInputStream(raw, inf, 1 shl 16) {
                    override fun close() { try { super.close() } finally { inf.end() } }
                }
            }
            else -> {
                val m = mapOf(9 to "Deflate64", 12 to "BZip2", 14 to "LZMA", 93 to "Zstandard", 95 to "XZ", 98 to "PPMd")[e.method] ?: "#${e.method}"
                throw java.io.IOException(pl.luki.frankenflasher.tr(
                    "${e.name}: kompresja $m (np. z 7-Zip) - nieobslugiwana. Spakuj ponownie zwyklym ZIP (Deflate) albo rozpakuj (np. ZArchiver) i uzyj Narzedzia -> Pakiet EDL - rozpakowany folder",
                    "${e.name}: $m compression (e.g. from 7-Zip) - not supported. Re-pack as a plain ZIP (Deflate) or extract it (e.g. ZArchiver) and use Tools -> EDL package - extracted folder",
                    "${e.name}: сжатие $m (напр. из 7-Zip) - не поддерживается. Перепакуйте обычным ZIP (Deflate) или распакуйте (напр. ZArchiver) и используйте Инструменты -> Пакет EDL - распакованная папка"))
            }
        }
    }

    /** Przechodzi katalog centralny; visit zwraca true, aby zakonczyc. */
    private fun scan(ch: FileChannel, visit: (Entry) -> Boolean) {
        val loc = locate(ch) ?: return
        if (loc.wrapped) {
            val all = ArrayList<Entry>()
            scanCd(ch, loc) { all += it; false }
            for (e in unwrap(ch, all, loc.off)) if (visit(e)) return
            return
        }
        scanCd(ch, loc, visit)
    }

    /**
     * ZIP > 4 GB zapisany bez ZIP64: przesuniecia i rozmiary w katalogu sa modulo 4 GB. Prawdziwe przesuniecie to
     * najmniejsze takie samo modulo 4 GB nie mniejsze niz koniec poprzedniego wpisu (z naglowkiem lokalnym o tej nazwie),
     * a rozmiar spakowany - najwiekszy mieszczacy sie do poczatku nastepnego wpisu.
     */
    private fun unwrap(ch: FileChannel, es: List<Entry>, cdStart: Long): List<Entry> {
        val g = 1L shl 32
        val lhos = LongArray(es.size)
        val datas = LongArray(es.size)
        var prev = 0L
        for ((i, e) in es.withIndex()) {
            val want = e.name.toByteArray(Charsets.UTF_8)
            var p = e.lho + ((maxOf(0L, prev - e.lho) + g - 1) / g) * g
            var found = -1L
            while (p + 30 <= cdStart) {
                val lh = le(PayloadParser.readAt(ch, p, 30))
                val n = lh.getShort(26).toInt() and 0xFFFF
                if (lh.getInt(0) == 0x04034b50 && n == want.size && PayloadParser.readAt(ch, p + 30, n).contentEquals(want)) {
                    found = p; datas[i] = p + 30 + n + (lh.getShort(28).toInt() and 0xFFFF); break
                }
                p += g
            }
            if (found < 0) return es              // uklad nie pasuje - zostaw jak w katalogu (dataOffset sprobuje sam)
            lhos[i] = found
            prev = datas[i]
        }
        return es.mapIndexed { i, e ->
            val room = (if (i + 1 < es.size) lhos[i + 1] else cdStart) - datas[i]
            var comp = e.comp
            while (comp + g <= room) comp += g
            val uncomp = if (e.method == 0) comp else {
                var u = e.uncomp
                while (u + g <= comp - comp / 1000 - 4096) u += g
                u
            }
            Entry(e.name, e.method, e.flags, comp, uncomp, lhos[i])
        }
    }

    private fun scanCd(ch: FileChannel, loc: Cd, visit: (Entry) -> Boolean) {
        val cd = le(loc.bytes ?: PayloadParser.readAt(ch, loc.off, loc.size.toInt()))
        var p = 0
        while (p + 46 <= cd.capacity() && cd.getInt(p) == 0x02014b50) {
            val flags = cd.getShort(p + 8).toInt() and 0xFFFF
            val method = cd.getShort(p + 10).toInt() and 0xFFFF
            var comp = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
            var uncomp = cd.getInt(p + 24).toLong() and 0xFFFFFFFFL
            val nameLen = cd.getShort(p + 28).toInt() and 0xFFFF
            val extraLen = cd.getShort(p + 30).toInt() and 0xFFFF
            val commLen = cd.getShort(p + 32).toInt() and 0xFFFF
            var lho = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
            if (p + 46 + nameLen + extraLen + commLen > cd.capacity()) break
            // bit 11 = nazwa w UTF-8; bez niego CP437 (nazwy ASCII z pakietow OPLUS czytaja sie tak samo)
            val name = String(cd.array(), p + 46, nameLen, Charsets.UTF_8)
            var x = p + 46 + nameLen
            val xEnd = x + extraLen
            while (x + 4 <= xEnd) {
                val id = cd.getShort(x).toInt() and 0xFFFF
                val sz = cd.getShort(x + 2).toInt() and 0xFFFF
                if (id == 1) {
                    var q = x + 4
                    if (uncomp == 0xFFFFFFFFL) { uncomp = cd.getLong(q); q += 8 }
                    if (comp == 0xFFFFFFFFL) { comp = cd.getLong(q); q += 8 }
                    if (lho == 0xFFFFFFFFL) { lho = cd.getLong(q) }
                }
                x += 4 + sz
            }
            if (visit(Entry(name, method, flags, comp, uncomp, lho + loc.shift))) return
            p += 46 + nameLen + extraLen + commLen
        }
    }
}
