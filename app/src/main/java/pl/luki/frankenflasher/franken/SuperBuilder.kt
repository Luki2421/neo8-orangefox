package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Odpowiednik "lpmake --metadata-size 65536 --metadata-slots 3 --virtual-ab --sparse":
 * buduje super.img (format liblp v10.2) z obrazow partycji logicznych - od razu jako sparse,
 * bez tworzenia pelnego pliku wielkosci partycji super.
 */
class SuperBuilder(private val log: (String) -> Unit, private val progress: (Long, Long) -> Unit = { _, _ -> }) {

    class Group(val name: String, val maxSize: Long)
    class Part(val name: String, val image: File?, val size: Long, val group: String)

    companion object {
        const val SECTOR = 512L
        const val BLOCK = 4096
        const val RESERVED = 4096L
        const val GEOMETRY_SIZE = 4096L
        const val METADATA_MAX = 65536
        const val SLOTS = 3
        const val ALIGN = 1L shl 20
        private const val GEO_MAGIC = 0x616c4467
        private const val HDR_MAGIC = 0x414C5030
        private const val ATTR_READONLY = 1
        private const val HDR_FLAG_VIRTUAL_AB = 1
        private const val SPARSE_MAGIC = 0xED26FF3A.toInt()

        fun alignUp(v: Long, a: Long) = (v + a - 1) / a * a
    }

    private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun name36(b: ByteBuffer, s: String) {
        val a = s.toByteArray(Charsets.US_ASCII)
        if (a.size > 35) throw IOException("Za dluga nazwa: $s")
        b.put(a); repeat(36 - a.size) { b.put(0) }
    }
    private fun sha256(a: ByteArray, off: Int = 0, len: Int = a.size): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update(a, off, len) }.digest()

    /** Ulozenie partycji: (partycja -> pierwszy sektor). */
    private class Layout(val firstLogicalSector: Long, val starts: Map<Part, Long>)

    private fun layout(parts: List<Part>, superSize: Long): Layout {
        val metaEnd = RESERVED + GEOMETRY_SIZE * 2 + METADATA_MAX.toLong() * SLOTS * 2
        val first = alignUp(metaEnd, ALIGN)
        var pos = first
        val starts = LinkedHashMap<Part, Long>()
        for (p in parts) {
            if (p.size == 0L) continue
            pos = alignUp(pos, ALIGN)
            starts[p] = pos / SECTOR
            pos += alignUp(p.size, BLOCK.toLong())
        }
        if (pos > superSize) throw IOException(tr(
            "Partycje (${pos / (1 shl 20)} MB) nie mieszcza sie w super (${superSize / (1 shl 20)} MB)",
            "Partitions (${pos / (1 shl 20)} MB) do not fit in super (${superSize / (1 shl 20)} MB)",
            "Разделы (${pos / (1 shl 20)} МБ) не помещаются в super (${superSize / (1 shl 20)} МБ)"))
        return Layout(first / SECTOR, starts)
    }

    private fun geometry(): ByteArray {
        val b = le(GEOMETRY_SIZE.toInt())
        b.putInt(GEO_MAGIC).putInt(52)
        b.position(40)
        b.putInt(METADATA_MAX).putInt(SLOTS).putInt(BLOCK)
        val a = b.array()
        System.arraycopy(sha256(a, 0, 52), 0, a, 8, 32)
        return a
    }

    private fun metadata(parts: List<Part>, groups: List<Group>, superSize: Long, lay: Layout): ByteArray {
        val allGroups = listOf(Group("default", 0)) + groups
        // tabele
        val pt = le(52 * parts.size); val et = le(24 * lay.starts.size)
        var extIdx = 0
        for (p in parts) {
            name36(pt, p.name)
            pt.putInt(ATTR_READONLY)
            val start = lay.starts[p]
            if (start != null) {
                pt.putInt(extIdx).putInt(1)
                et.putLong(alignUp(p.size, BLOCK.toLong()) / SECTOR).putInt(0).putLong(start).putInt(0)
                extIdx++
            } else pt.putInt(0).putInt(0)
            val gi = allGroups.indexOfFirst { it.name == p.group }
            if (gi < 0) throw IOException("Brak grupy ${p.group}")
            pt.putInt(gi)
        }
        val gt = le(48 * allGroups.size)
        for (g in allGroups) { name36(gt, g.name); gt.putInt(0).putLong(g.maxSize) }
        val bt = le(64)
        bt.putLong(lay.firstLogicalSector).putInt(ALIGN.toInt()).putInt(0).putLong(superSize)
        name36(bt, "super"); bt.putInt(0)
        val tables = pt.array() + et.array() + gt.array() + bt.array()
        // naglowek v10.2 (256 B)
        val h = le(256)
        h.putInt(HDR_MAGIC).putShort(10).putShort(2).putInt(256)
        h.position(44)
        h.putInt(tables.size)
        h.position(80)
        var off = 0
        fun desc(n: Int, sz: Int) { h.putInt(off).putInt(n).putInt(sz); off += n * sz }
        desc(parts.size, 52); desc(lay.starts.size, 24); desc(allGroups.size, 48); desc(1, 64)
        h.putInt(HDR_FLAG_VIRTUAL_AB)
        val ha = h.array()
        System.arraycopy(sha256(tables), 0, ha, 48, 32)
        System.arraycopy(sha256(ha), 0, ha, 12, 32)
        val m = ha + tables
        if (m.size > METADATA_MAX) throw IOException("Metadane za duze: ${m.size}")
        return m
    }

    /**
     * Buduje sparse super.img. [parts] - partycje slotu A z obrazami, slot B tworzony pusty.
     * Zwraca liczbe zapisanych bajtow.
     */
    /** Uklad super: naglowek (geometria + metadane, pierwszy 1 MB) i przesuniecia partycji slotu A w bajtach. */
    class Plan(val head: ByteArray, val offsets: Map<String, Long>, internal val starts: Map<Part, Long>, val used: Long)

    fun plan(images: Map<String, File>, groupName: String, groupMax: Long, superSize: Long): Plan {
        if (superSize % BLOCK != 0L) throw IOException("Rozmiar super nie jest wielokrotnoscia 4096")
        val names = images.keys.sorted()
        val ga = "${groupName}_a"; val gb = "${groupName}_b"
        val parts = names.map { Part("${it}_a", images.getValue(it), images.getValue(it).length(), ga) } +
            names.map { Part("${it}_b", null, 0L, gb) }
        val groups = listOf(Group(ga, groupMax), Group(gb, groupMax))
        val used = parts.sumOf { it.size }
        if (used > groupMax) throw IOException(tr(
            "Obrazy (${used / (1 shl 20)} MB) przekraczaja grupe $ga (${groupMax / (1 shl 20)} MB)",
            "Images (${used / (1 shl 20)} MB) exceed group $ga (${groupMax / (1 shl 20)} MB)",
            "Образы (${used / (1 shl 20)} МБ) превышают группу $ga (${groupMax / (1 shl 20)} МБ)"))
        val lay = layout(parts, superSize)
        val meta = metadata(parts, groups, superSize, lay)
        val geo = geometry()
        // blok poczatkowy: reserved + 2x geometria + 3 sloty glowne + 3 zapasowe
        val head = ByteArray((lay.firstLogicalSector * SECTOR).toInt())
        System.arraycopy(geo, 0, head, RESERVED.toInt(), geo.size)
        System.arraycopy(geo, 0, head, (RESERVED + GEOMETRY_SIZE).toInt(), geo.size)
        for (s in 0 until SLOTS) {
            val prim = RESERVED + GEOMETRY_SIZE * 2 + METADATA_MAX.toLong() * s
            val back = RESERVED + GEOMETRY_SIZE * 2 + METADATA_MAX.toLong() * SLOTS + METADATA_MAX.toLong() * s
            System.arraycopy(meta, 0, head, prim.toInt(), meta.size)
            System.arraycopy(meta, 0, head, back.toInt(), meta.size)
        }
        val offsets = lay.starts.entries.associate { (p, sec) -> p.name.removeSuffix("_a") to sec * SECTOR }
        log(tr("super: ${names.size} partycji, ${used / (1 shl 20)} MB, super ${superSize / (1 shl 20)} MB, grupa $groupName ${groupMax / (1 shl 20)} MB",
            "super: ${names.size} partitions, ${used / (1 shl 20)} MB, super ${superSize / (1 shl 20)} MB, group $groupName ${groupMax / (1 shl 20)} MB",
            "super: разделов: ${names.size}, ${used / (1 shl 20)} МБ, super ${superSize / (1 shl 20)} МБ, группа $groupName ${groupMax / (1 shl 20)} МБ"))
        return Plan(head, offsets, lay.starts, used)
    }

    fun build(images: Map<String, File>, groupName: String, groupMax: Long, superSize: Long, out: File): Long {
        val pl = plan(images, groupName, groupMax, superSize)
        val head = pl.head
        val lay = Layout(head.size / SECTOR, pl.starts)
        // plan chunkow sparse
        class Chunk(val raw: File?, val bytes: ByteArray?, val blocks: Long, val rawOffset: Long = 0, val rawLength: Long = 0)
        val chunks = ArrayList<Chunk>()
        chunks += Chunk(null, head, head.size / BLOCK.toLong())
        var cur = head.size.toLong()
        for ((p, startSector) in lay.starts) {
            val start = startSector * SECTOR
            if (start > cur) chunks += Chunk(null, null, (start - cur) / BLOCK)
            val blocks = alignUp(p.size, BLOCK.toLong()) / BLOCK
            val maxBlocks = (512L shl 20) / BLOCK // chunk RAW <= 512 MB (pole total_sz to u32)
            var b = 0L
            while (b < blocks) { val n = minOf(maxBlocks, blocks - b); chunks += Chunk(p.image, null, n, b * BLOCK, p.size); b += n }
            cur = start + blocks * BLOCK
        }
        if (superSize > cur) chunks += Chunk(null, null, (superSize - cur) / BLOCK)

        val total = images.values.sumOf { it.length() }
        var done = 0L
        out.parentFile?.mkdirs()
        BufferedOutputStream(out.outputStream(), 4 shl 20).use { o ->
            val fh = le(28)
            fh.putInt(SPARSE_MAGIC).putShort(1).putShort(0).putShort(28).putShort(12)
                .putInt(BLOCK).putInt((superSize / BLOCK).toInt()).putInt(chunks.size).putInt(0)
            o.write(fh.array())
            val buf = ByteArray(4 shl 20)
            for (c in chunks) {
                val ch = le(12)
                when {
                    c.bytes != null -> {
                        ch.putShort(0xCAC1.toShort()).putShort(0).putInt(c.blocks.toInt()).putInt((12 + c.blocks * BLOCK).toInt())
                        o.write(ch.array()); o.write(c.bytes)
                    }
                    c.raw != null -> {
                        ch.putShort(0xCAC1.toShort()).putShort(0).putInt(c.blocks.toInt()).putInt((12 + c.blocks * BLOCK).toInt())
                        o.write(ch.array())
                        var left = c.blocks * BLOCK
                        java.io.RandomAccessFile(c.raw, "r").use { raf ->
                            if (raf.length() != c.rawLength) throw IOException("${c.raw.name}: length changed")
                            raf.seek(c.rawOffset)
                            val i = java.io.FileInputStream(raf.fd)
                            while (left > 0) {
                                val want = minOf(left, buf.size.toLong()).toInt()
                                var got = 0
                                while (got < want) { val r = i.read(buf, got, want - got); if (r < 0) break; got += r }
                                if (got < want) {
                                    val position = c.rawOffset + c.blocks * BLOCK - left + got
                                    if (position != c.rawLength || left - got >= BLOCK)
                                        throw IOException("${c.raw.name}: unexpected EOF")
                                    java.util.Arrays.fill(buf, got, want, 0)
                                }
                                o.write(buf, 0, want)
                                left -= want; done += got.toLong()
                                progress(done, total)
                            }
                        }
                    }
                    else -> {
                        ch.putShort(0xCAC3.toShort()).putShort(0).putInt(c.blocks.toInt()).putInt(12)
                        o.write(ch.array())
                    }
                }
            }
        }
        return out.length()
    }
}

/** Shared liblp reader for unpacking QFIL and preflighting full OTG super images. */
object LpMetadata {
    private const val GEOMETRY_MAGIC = 0x616c4467
    private const val HEADER_MAGIC = 0x414C5030

    /** Partycja logiczna: odcinki [poczatek w super (B), dlugosc (B), typ 0 = LINEAR, 1 = ZERO]. */
    class LpPart(val name: String, val group: String, val extents: List<LongArray>) {
        val size: Long get() = extents.sumOf { it[1] }
    }

    class Lp(val parts: List<LpPart>, val groups: List<Pair<String, Long>>, val superSize: Long, val version: String)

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
        if (b.size < 12288 + 128 || bb.getInt(g) != GEOMETRY_MAGIC) throw IOException(tr(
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
            if (t[0] < 0 || t[1] < 0 || t[2] <= 0 || t[0].toLong() + t[1].toLong() * t[2] > ts) throw IOException("super: tabela LP poza obszarem tabel")
            return t
        }
        val pt = table(80); val et = table(92); val gt = table(104); val dt = table(116)
        if (pt[2] < 52 || et[2] < 24 || gt[2] < 48 || dt[2] < 64)
            throw IOException("super: invalid LP table entry size")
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
            if (first < 0 || num < 0 || first > ext.size - num) throw IOException("super: $n - odcinki poza tabela")
            LpPart(n, groups.getOrNull(gi)?.first ?: "", (first until first + num).map { e ->
                val x = ext[e]
                if (x[1] == 0L && x[3] != 0L) throw IOException(tr("super: $n lezy na innym urzadzeniu blokowym (${x[3]}) - nieobslugiwane",
                    "super: $n is on another block device (${x[3]}) - unsupported", "super: $n на другом блочном устройстве (${x[3]}) - не поддерживается"))
                if (x[1] !in 0L..1L || x[0] < 0 || x[0] > Long.MAX_VALUE / 512 ||
                    (x[1] == 0L && (x[2] < 0 || x[2] > Long.MAX_VALUE / 512)))
                    throw IOException("super: invalid LP extent")
                longArrayOf(if (x[1] == 0L) x[2] * 512 else 0L, x[0] * 512, x[1])
            })
        }
        return Lp(parts, groups, superSize, "$major.$minor")
    }

    fun validateSuper(prefix: ByteArray, expectedSize: Long, target: String?) {
        val lp = parseLp(prefix)
        if (lp.superSize != expectedSize) throw IOException("super: LP size ${lp.superSize} != $expectedSize")
        val candidates = if (target == null) setOf("system", "system_a", "system_b") else setOf(target)
        if (lp.parts.none { it.name in candidates && it.extents.any { x -> x[2] == 0L && x[1] > 0L } })
            throw IOException("super: missing ${candidates.joinToString("/")}")
        for (part in lp.parts) for (x in part.extents) {
            if (x[2] == 0L && x[0] > expectedSize - x[1])
                throw IOException("super: ${part.name} outside partition")
        }
    }
}
