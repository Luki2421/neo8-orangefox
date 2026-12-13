package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Pakiet QFIL (Qualcomm "flat build": rawprogram*.xml + obrazy; np. vivo/iQOO "..._Split_QFIL") jako DAWCA.
 * Partycja super jest w nim pocieta na kawalki sparse (super_1.img, super_2.img...), ktore QFIL zapisuje od
 * sektorow start_sector. Partycje logiczne (system, system_ext, product, vendor, odm...) sa czytane z metadanych
 * LP (liblp: geometria @4096, naglowek @12288, sumy SHA-256) z poczatku super i wycinane strumieniowo z kawalkow -
 * bez skladania calego super na dysku. Wynik: SYSTEM/<partycja>.img jak po rozpakowaniu OTA.
 */
class QfilPackage(private val log: (String) -> Unit, private val progress: (Long, Long) -> Unit) {

    class Chunk(val path: String, val start: Long, val sector: Int, val fileSectorOffset: Long)

    /** Partycja logiczna: odcinki [poczatek w super (B), dlugosc (B), typ 0 = LINEAR, 1 = ZERO]. */
    class LpPart(val name: String, val group: String, val extents: List<LongArray>) {
        val size: Long get() = extents.sumOf { it[1] }
    }

    class Lp(val parts: List<LpPart>, val groups: List<Pair<String, Long>>, val superSize: Long, val version: String)

    private interface Sink {
        fun data(off: Long, b: ByteArray, o: Int, n: Int)
        fun fill(off: Long, len: Long, v: ByteArray)
    }

    private class Seg(val superOff: Long, val len: Long, val fileOff: Long, val out: Int)

    /** Rozdziela dane super na pliki partycji (odcinki LINEAR posortowane wg polozenia w super). */
    private class Router(private val segs: List<Seg>, private val chans: List<FileChannel>) : Sink {
        private val ends = LongArray(segs.size) { segs[it].superOff + segs[it].len }
        private fun first(off: Long): Int {
            var lo = 0; var hi = segs.size
            while (lo < hi) { val m = (lo + hi) ushr 1; if (ends[m] <= off) lo = m + 1 else hi = m }
            return lo
        }
        override fun data(off: Long, b: ByteArray, o: Int, n: Int) {
            val end = off + n
            var i = first(off)
            while (i < segs.size && segs[i].superOff < end) {
                val s = segs[i]
                val a = maxOf(off, s.superOff); val z = minOf(end, s.superOff + s.len)
                if (z > a) {
                    val bb = ByteBuffer.wrap(b, o + (a - off).toInt(), (z - a).toInt())
                    var pos = s.fileOff + (a - s.superOff)
                    while (bb.hasRemaining()) pos += chans[s.out].write(bb, pos)
                }
                i++
            }
        }
        override fun fill(off: Long, len: Long, v: ByteArray) {
            val pat = ByteArray(1 shl 20) { v[it and 3] }
            var p = off; var r = len
            while (r > 0) { val k = minOf(r, pat.size.toLong()).toInt(); data(p, pat, 0, k); p += k; r -= k }
        }
    }

    companion object {
        private const val GEOMETRY_MAGIC = 0x616c4467
        private const val HEADER_MAGIC = 0x414C5030
        private const val SPARSE_MAGIC = 0xED26FF3A.toInt()
        private const val RAW = 0xCAC1
        private const val FILL = 0xCAC2
        private const val DONT_CARE = 0xCAC3
        private const val CRC = 0xCAC4
        private val RAWPROG = Regex("(?i)(?:^|/)rawprogram[^/]*\\.xml$")
        private val PROGRAM = Regex("(?is)<program\\b([^>]*)>")
        private val ATTR = Regex("([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*\"([^\"]*)\"")

        /** Partycje, ktore Franken bierze z dawcy albo zna (reszta idzie do SYSTEM_INNE i nie trafia do miksu). */
        val STANDARD = setOf("system", "system_ext", "product", "vendor", "odm", "vendor_dlkm", "system_dlkm", "odm_dlkm")

        private fun readFully(i: InputStream, b: ByteArray, off: Int = 0, len: Int = b.size - off): Int {
            var n = 0
            while (n < len) { val k = i.read(b, off + n, len - n); if (k < 0) break; n += k }
            return n
        }

        private fun skipFully(i: InputStream, n: Long) {
            var r = n
            val buf = ByteArray(1 shl 16)
            while (r > 0) {
                val k = i.read(buf, 0, minOf(r, buf.size.toLong()).toInt())
                if (k < 0) throw EOFException("sparse: koniec pliku")
                r -= k
            }
        }

        /**
         * Kawalki super z pierwszego rawprogram*.xml, w ktorym super ma pliki i wszystkie sa w pakiecie
         * (sciezki wzgledem folderu XML). null = to nie pakiet QFIL z super.
         */
        fun superChunks(src: PkgSource): Pair<String, List<Chunk>>? {
            val xmls = src.files().filter { RAWPROG.containsMatchIn(it) }
                .sortedWith(compareBy<String>({ it.count { c -> c == '/' } }, { it.lowercase() }))
            for (x in xmls) {
                val dir = x.substringBeforeLast('/', "")
                val txt = try { src.text(x) } catch (_: Exception) { continue }
                val list = PROGRAM.findAll(txt).mapNotNull { m ->
                    val a = ATTR.findAll(m.groupValues[1]).associate { it.groupValues[1].lowercase() to it.groupValues[2].trim() }
                    val fn = a["filename"].orEmpty().replace('\\', '/').trimStart('/')
                    if (!a["label"].equals("super", true) || fn.isEmpty()) return@mapNotNull null
                    val start = a["start_sector"]?.trimEnd('.')?.toLongOrNull() ?: return@mapNotNull null
                    Chunk(if (dir.isEmpty()) fn else "$dir/$fn", start, a["sector_size_in_bytes"]?.toIntOrNull() ?: 4096,
                        a["file_sector_offset"]?.toLongOrNull() ?: 0L)
                }.distinctBy { it.path.lowercase() to it.start }.sortedBy { it.start }.toList()
                if (list.isEmpty() || !list.all { src.has(it.path) }) continue
                return x to list
            }
            return null
        }

        /** Metadane LP (slot 0) z poczatku super; sprawdza sumy SHA-256 geometrii, naglowka i tabel. */
        fun parseLp(b: ByteArray): Lp {
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            fun u32(o: Int) = bb.getInt(o).toLong() and 0xffffffffL
            fun name(o: Int): String { var e = o; while (e < o + 36 && b[e].toInt() != 0) e++; return String(b, o, e - o, Charsets.US_ASCII) }
            fun sha(o: Int, n: Int, zeroAt: Int = -1): ByteArray {
                val c = b.copyOfRange(o, o + n)
                if (zeroAt >= 0) java.util.Arrays.fill(c, zeroAt - o, zeroAt - o + 32, 0)
                return MessageDigest.getInstance("SHA-256").digest(c)
            }
            val g = 4096
            if (b.size < g + 52 || bb.getInt(g) != GEOMETRY_MAGIC) throw IOException(tr(
                "super: brak geometrii LP na poczatku (offset 4096) - pierwszy kawalek nie zaczyna partycji super albo to nie super z partycjami logicznymi",
                "super: no LP geometry at the start (offset 4096) - the first chunk does not start the super partition or it is not a super with logical partitions",
                "super: нет геометрии LP в начале (смещение 4096) - первый кусок не начинает раздел super или это не super с логическими разделами"))
            val gs = u32(g + 4).toInt()
            if (gs !in 52..4096 || !sha(g, gs, g + 8).contentEquals(b.copyOfRange(g + 8, g + 40)))
                throw IOException(tr("super: geometria LP ma zla sume SHA-256", "super: LP geometry has a bad SHA-256", "super: у геометрии LP неверная сумма SHA-256"))
            val h = g + 2 * 4096
            if (bb.getInt(h) != HEADER_MAGIC) throw IOException(tr("super: brak naglowka metadanych LP (offset 12288)", "super: no LP metadata header (offset 12288)", "super: нет заголовка метаданных LP (смещение 12288)"))
            val major = bb.getShort(h + 4).toInt() and 0xffff
            val minor = bb.getShort(h + 6).toInt() and 0xffff
            val hs = u32(h + 8).toInt(); val ts = u32(h + 44).toInt()
            if (hs < 128 || hs > 4096 || ts < 0 || h.toLong() + hs + ts > b.size) throw IOException("super: metadane LP - zle rozmiary (naglowek $hs, tabele $ts)")
            if (!sha(h, hs, h + 12).contentEquals(b.copyOfRange(h + 12, h + 44)))
                throw IOException(tr("super: naglowek LP ma zla sume SHA-256 - kawalki super zle odczytane?", "super: LP header has a bad SHA-256 - super chunks read wrong?", "super: у заголовка LP неверная SHA-256 - куски super прочитаны неверно?"))
            val t0 = h + hs
            if (!sha(t0, ts).contentEquals(b.copyOfRange(h + 48, h + 80)))
                throw IOException(tr("super: tabele LP maja zla sume SHA-256", "super: LP tables have a bad SHA-256", "super: у таблиц LP неверная сумма SHA-256"))
            fun table(o: Int): IntArray {
                val t = intArrayOf(u32(h + o).toInt(), u32(h + o + 4).toInt(), u32(h + o + 8).toInt())
                if (t[1] < 0 || t[2] <= 0 || t[0].toLong() + t[1].toLong() * t[2] > ts) throw IOException("super: tabela LP poza obszarem tabel")
                return t
            }
            val pt = table(80); val et = table(92); val gt = table(104); val dt = table(116)
            val groups = (0 until gt[1]).map { i -> val o = t0 + gt[0] + i * gt[2]; name(o) to bb.getLong(o + 40) }
            val ext = (0 until et[1]).map { i ->
                val o = t0 + et[0] + i * et[2]
                longArrayOf(bb.getLong(o), u32(o + 8), bb.getLong(o + 12), u32(o + 20))
            }
            val superSize = if (dt[1] > 0) bb.getLong(t0 + dt[0] + 16) else 0L
            val parts = (0 until pt[1]).map { i ->
                val o = t0 + pt[0] + i * pt[2]
                val n = name(o)
                val first = u32(o + 40).toInt(); val num = u32(o + 44).toInt(); val gi = u32(o + 48).toInt()
                if (first < 0 || num < 0 || first + num > ext.size) throw IOException("super: $n - odcinki poza tabela")
                LpPart(n, groups.getOrNull(gi)?.first ?: "", (first until first + num).map { e ->
                    val x = ext[e]
                    if (x[1] == 0L && x[3] != 0L) throw IOException(tr("super: $n lezy na innym urzadzeniu blokowym (${x[3]}) - nieobslugiwane",
                        "super: $n is on another block device (${x[3]}) - unsupported", "super: $n на другом блочном устройстве (${x[3]}) - не поддерживается"))
                    longArrayOf(x[2] * 512, x[0] * 512, x[1])
                })
            }
            return Lp(parts, groups, superSize, "$major.$minor")
        }

        /** Partycje jednego slotu (A/B: _a, a gdy _a puste - _b), nazwy bez przyrostka; puste i *-cow pominiete. */
        fun pickSlot(lp: Lp): List<Pair<String, LpPart>> {
            val full = lp.parts.filter { it.extents.isNotEmpty() && !it.name.endsWith("-cow") }
            val sfx = when {
                full.any { it.name.endsWith("_a") } -> "_a"
                full.any { it.name.endsWith("_b") } -> "_b"
                else -> ""
            }
            return full.filter { sfx.isEmpty() || it.name.endsWith(sfx) || !(it.name.endsWith("_a") || it.name.endsWith("_b")) }
                .map { it.name.removeSuffix(sfx) to it }
        }

        /** "erofs", "ext4", "f2fs" albo null - po magii superbloku. */
        fun fsMagic(f: File): String? = try {
            RandomAccessFile(f, "r").use { r ->
                if (r.length() < 2048) return null
                val b = ByteArray(2048); r.readFully(b)
                val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                when {
                    bb.getInt(1024) == 0xE0F5E1E2.toInt() -> "erofs"
                    bb.getShort(1080).toInt() and 0xffff == 0xEF53 -> "ext4"
                    bb.getInt(1024) == 0xF2F52010.toInt() -> "f2fs"
                    else -> null
                }
            }
        } catch (_: Exception) { null }
    }

    /** Strumieniuje jeden kawalek super (sparse albo surowy) do [sink]; konczy, gdy dane siegna [stopAt]. */
    private fun stream(src: PkgSource, c: Chunk, base: Long, sink: Sink, stopAt: Long = Long.MAX_VALUE, onRead: (Long) -> Unit = {}) {
        val start = (c.start - base) * c.sector
        src.open(c.path).use { raw ->
            val cnt = TarGz.Counting(raw)
            val inp = DataInputStream(BufferedInputStream(cnt, 1 shl 20))
            if (c.fileSectorOffset > 0) skipFully(inp, c.fileSectorOffset * c.sector)
            val h = ByteArray(28)
            val hn = readFully(inp, h)
            val buf = ByteArray(1 shl 20)
            var reported = 0L
            fun tick() { val n = cnt.count; if (n - reported >= (4 shl 20)) { onRead(n - reported); reported = n } }
            val hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            if (hn == 28 && hb.getInt(0) == SPARSE_MAGIC) {
                val fileHdr = hb.getShort(8).toInt() and 0xffff
                val chunkHdr = hb.getShort(10).toInt() and 0xffff
                val blk = hb.getInt(12).toLong()
                val chunks = hb.getInt(20).toLong() and 0xffffffffL
                if (fileHdr > 28) skipFully(inp, (fileHdr - 28).toLong())
                if (chunkHdr < 12 || blk <= 0 || blk % 4 != 0L) throw IOException("${c.path}: zly naglowek sparse")
                val ch = ByteArray(chunkHdr)
                var pos = start
                for (i in 0 until chunks) {
                    if (pos >= stopAt) break
                    inp.readFully(ch)
                    val cb = ByteBuffer.wrap(ch).order(ByteOrder.LITTLE_ENDIAN)
                    val type = cb.getShort(0).toInt() and 0xffff
                    val len = (cb.getInt(4).toLong() and 0xffffffffL) * blk
                    val dataSz = (cb.getInt(8).toLong() and 0xffffffffL) - chunkHdr
                    when (type) {
                        RAW -> {
                            if (dataSz != len) throw IOException("${c.path}: zly rozmiar fragmentu RAW (fragment ${i + 1}/$chunks)")
                            var r = len; var p = pos
                            while (r > 0) {
                                val k = minOf(r, buf.size.toLong()).toInt()
                                inp.readFully(buf, 0, k); sink.data(p, buf, 0, k); p += k; r -= k; tick()
                            }
                        }
                        FILL -> {
                            val v = ByteArray(4); inp.readFully(v)
                            if (dataSz > 4) skipFully(inp, dataSz - 4)
                            if (v.any { it.toInt() != 0 }) sink.fill(pos, len, v)
                        }
                        DONT_CARE, CRC -> if (dataSz > 0) skipFully(inp, dataSz)
                        else -> throw IOException("${c.path}: nieznany typ fragmentu sparse 0x${type.toString(16)} (fragment ${i + 1}/$chunks)")
                    }
                    if (type != CRC) pos += len
                    tick()
                }
            } else {
                var p = start
                if (hn > 0) { sink.data(p, h, 0, hn); p += hn }
                while (p < stopAt) { val k = inp.read(buf); if (k < 0) break; sink.data(p, buf, 0, k); p += k; tick() }
            }
            onRead(cnt.count - reported)
        }
    }

    /** Pakiet QFIL -> [out]/SYSTEM/<partycja>.img (+ super_groups.txt, extract_ok.txt z [marker]). Zwraca nazwy partycji. */
    fun convert(src: PkgSource, out: File, marker: String): List<String> {
        val (xml, chunks) = superChunks(src) ?: throw IOException(tr(
            "Pakiet QFIL: w rawprogram*.xml nie ma partycji super z plikami, ktore sa w pakiecie",
            "QFIL package: rawprogram*.xml has no super partition with files present in the package",
            "Пакет QFIL: в rawprogram*.xml нет раздела super с файлами из пакета"))
        val base = chunks.first().start
        val total = chunks.sumOf { try { src.size(it.path) } catch (_: Exception) { 0L } }
        log(tr("Pakiet QFIL: $xml - super w ${chunks.size} kawalkach (${total shr 20} MB, sektor ${chunks.first().sector} B)",
            "QFIL package: $xml - super in ${chunks.size} chunks (${total shr 20} MB, sector ${chunks.first().sector} B)",
            "Пакет QFIL: $xml - super в ${chunks.size} кусках (${total shr 20} МБ, сектор ${chunks.first().sector} Б)"))

        // --- metadane LP: pierwszy 1 MB super ---
        val head = ByteArray(1 shl 20)
        stream(src, chunks.first(), base, object : Sink {
            override fun data(off: Long, b: ByteArray, o: Int, n: Int) {
                if (off >= head.size) return
                System.arraycopy(b, o, head, off.toInt(), minOf(n.toLong(), head.size - off).toInt())
            }
            override fun fill(off: Long, len: Long, v: ByteArray) {
                var p = off
                while (p < minOf(off + len, head.size.toLong())) { head[p.toInt()] = v[((p - off) and 3).toInt()]; p++ }
            }
        }, head.size.toLong())
        val lp = parseLp(head)
        val picked = pickSlot(lp)
        if (picked.isEmpty()) throw IOException(tr("super: metadane LP bez partycji z danymi", "super: LP metadata without partitions with data", "super: метаданные LP без разделов с данными"))
        log(tr("  metadane LP ${lp.version}: super ${lp.superSize shr 20} MB, grupy: ${lp.groups.filter { it.first != "default" }.joinToString { "${it.first} (${it.second shr 20} MB)" }}",
            "  LP metadata ${lp.version}: super ${lp.superSize shr 20} MB, groups: ${lp.groups.filter { it.first != "default" }.joinToString { "${it.first} (${it.second shr 20} MB)" }}",
            "  метаданные LP ${lp.version}: super ${lp.superSize shr 20} МБ, группы: ${lp.groups.filter { it.first != "default" }.joinToString { "${it.first} (${it.second shr 20} МБ)" }}"))
        val other = picked.filter { it.first !in STANDARD }
        if (other.isNotEmpty()) log(tr("  partycje spoza miksu (do SYSTEM_INNE, Franken ich nie wgrywa): ${other.joinToString { it.first }}",
            "  partitions outside the mix (to SYSTEM_INNE, Franken does not flash them): ${other.joinToString { it.first }}",
            "  разделы вне микса (в SYSTEM_INNE, Franken их не прошивает): ${other.joinToString { it.first }}"))

        val need = picked.sumOf { it.second.size }
        out.mkdirs()
        val free = out.usableSpace
        if (free < need + (512L shl 20)) throw IOException(tr("Za malo miejsca: partycje ${need shr 20} MB, wolne ${free shr 20} MB",
            "Not enough space: partitions ${need shr 20} MB, free ${free shr 20} MB", "Недостаточно места: разделы ${need shr 20} МБ, свободно ${free shr 20} МБ"))

        // --- pliki wyjsciowe i odcinki ---
        val files = picked.map { (n, _) -> File(File(out, if (n in STANDARD) "SYSTEM" else "SYSTEM_INNE").apply { mkdirs() }, "$n.img") }
        val rafs = files.map { RandomAccessFile(it, "rw") }
        val t0 = System.currentTimeMillis()
        try {
            picked.forEachIndexed { i, (_, p) -> rafs[i].setLength(0); rafs[i].setLength(p.size) }
            val segs = ArrayList<Seg>()
            picked.forEachIndexed { i, (_, p) ->
                var fo = 0L
                for (e in p.extents) { if (e[2] == 0L && e[1] > 0) segs += Seg(e[0], e[1], fo, i); fo += e[1] }
            }
            segs.sortBy { it.superOff }
            for (k in 1 until segs.size) if (segs[k].superOff < segs[k - 1].superOff + segs[k - 1].len)
                throw IOException("super: nakladajace sie odcinki partycji logicznych")
            val router = Router(segs, rafs.map { it.channel })
            var done = 0L
            for ((ci, c) in chunks.withIndex()) {
                setStepLog(ci, chunks.size, c)
                stream(src, c, base, router) { n -> done += n; progress(done, total) }
            }
        } finally {
            rafs.forEach { try { it.close() } catch (_: Exception) {} }
        }
        val secs = ((System.currentTimeMillis() - t0) / 1000.0).coerceAtLeast(0.001)
        log(tr("  zapis partycji: ${need shr 20} MB, %.1f MB/s odczytu kawalkow".format(total / secs / (1 shl 20)),
            "  partitions written: ${need shr 20} MB, %.1f MB/s chunk read".format(total / secs / (1 shl 20)),
            "  записано разделов: ${need shr 20} МБ, %.1f МБ/с чтения кусков".format(total / secs / (1 shl 20))))
        var bad = 0
        picked.forEachIndexed { i, (n, p) ->
            val fs = fsMagic(files[i])
            if (fs == null && n in STANDARD) bad++
            log("  ${files[i].parentFile?.name}/$n.img (${p.size shr 20} MB, ${fs ?: tr("nieznany system plikow!", "unknown filesystem!", "неизвестная файловая система!")})")
        }
        if (bad > 0) throw IOException(tr("Partycje bez rozpoznanego systemu plikow: $bad - pakiet uszkodzony albo zle zlozony super. NIE uzywaj tego dawcy.",
            "Partitions without a recognised filesystem: $bad - damaged package or wrongly assembled super. DO NOT use this donor.",
            "Разделы без распознанной файловой системы: $bad - пакет повреждён или super собран неверно. НЕ используйте этого донора."))
        // uklad super z pakietu (informacyjnie, jak super_groups.txt z OTA)
        val sfxRe = Regex("_[ab]$")
        val byGroup = picked.groupBy { it.second.group.replace(sfxRe, "") }
        val gtxt = lp.groups.map { (g, sz) -> g.replace(sfxRe, "") to sz }.distinctBy { it.first }
            .filter { (g, _) -> byGroup.containsKey(g) && g != "default" }
            .joinToString("\n") { (g, sz) -> "$g $sz ${byGroup.getValue(g).joinToString(",") { it.first }}" }
        if (gtxt.isNotEmpty()) File(out, "super_groups.txt").writeText(gtxt + "\n")
        File(out, "qfil_source.txt").writeText("xml=$xml\n" + chunks.joinToString("\n") { "${it.path} start=${it.start} sector=${it.sector}" } + "\n")
        File(out, "extract_ok.txt").writeText("$marker\n")
        return picked.map { it.first }
    }

    private fun setStepLog(i: Int, n: Int, c: Chunk) {
        if (n <= 12 || i == 0 || i == n - 1 || (i + 1) % 5 == 0)
            log(tr("  kawalek ${i + 1}/$n: ${c.path.substringAfterLast('/')}", "  chunk ${i + 1}/$n: ${c.path.substringAfterLast('/')}", "  кусок ${i + 1}/$n: ${c.path.substringAfterLast('/')}"))
    }
}
