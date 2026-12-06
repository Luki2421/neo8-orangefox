package pl.luki.frankenflasher.franken

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Odczyt plikow z obrazu ext4 (tylko odczyt): ROM-y AOSP (LineageOS, DerpFest...) czesto maja system,
 * system_ext i product w ext4, a nie w EROFS. Obsluga: drzewa extentow (dowolna glebokosc), extenty
 * niezainicjowane (zera), katalogi liniowe i htree (bloki czytane liniowo), dane inline w i_block,
 * symlinki w sciezce (wzgledne i bezwzgledne wzgledem korzenia obrazu).
 */
class Ext4Reader(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    private val blockSize: Int
    private val inodesPerGroup: Int
    private val inodeSize: Int
    private val descSize: Int
    private val is64: Boolean
    private val firstDataBlock: Long

    init {
        val sb = read(1024, 1024)
        if ((sb.getShort(0x38).toInt() and 0xFFFF) != 0xEF53) throw IOException("To nie jest obraz ext4")
        firstDataBlock = sb.getInt(0x14).toLong() and 0xFFFFFFFFL
        blockSize = 1024 shl sb.getInt(0x18)
        inodesPerGroup = sb.getInt(0x28)
        inodeSize = if (sb.getInt(0x4C) == 0) 128 else sb.getShort(0x58).toInt() and 0xFFFF
        val incompat = sb.getInt(0x60)
        is64 = incompat and 0x80 != 0
        descSize = if (is64) (sb.getShort(0xFE).toInt() and 0xFFFF).coerceAtLeast(32) else 32
    }

    companion object {
        /** Prefiksy nazw xattr ext4 (e_name_index). */
        private val XATTR_PREFIX = mapOf(1 to "user.", 2 to "system.posix_acl_access", 3 to "system.posix_acl_default",
            4 to "trusted.", 6 to "security.", 7 to "system.", 8 to "system.richacl")

        fun isExt4(f: File): Boolean = try {
            RandomAccessFile(f, "r").use { r ->
                if (r.length() < 2048) return false
                r.seek(1024 + 0x38L); (r.read() or (r.read() shl 8)) == 0xEF53
            }
        } catch (_: Exception) { false }
    }

    private fun read(off: Long, len: Int): ByteBuffer {
        val b = ByteArray(len)
        raf.seek(off); raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    }

    private class Inode(val mode: Int, val size: Long, val flags: Int, val iblock: ByteArray, val inlineMore: ByteArray)

    private fun inodeBuf(n: Long): ByteBuffer {
        val g = (n - 1) / inodesPerGroup
        val idx = (n - 1) % inodesPerGroup
        val gd = read((firstDataBlock + 1) * blockSize + g * descSize, descSize)
        var table = gd.getInt(0x08).toLong() and 0xFFFFFFFFL
        if (is64 && descSize >= 64) table = table or ((gd.getInt(0x28).toLong() and 0xFFFFFFFFL) shl 32)
        return read(table * blockSize + idx * inodeSize, inodeSize)
    }

    private fun inode(n: Long): Inode {
        val b = inodeBuf(n)
        val size = (b.getInt(0x04).toLong() and 0xFFFFFFFFL) or ((b.getInt(0x6C).toLong() and 0xFFFFFFFFL) shl 32)
        val ib = ByteArray(60); b.position(0x28); b.get(ib)
        val flags = b.getInt(0x20)
        return Inode(b.getShort(0).toInt() and 0xFFFF, size, flags, ib, if (flags and 0x10000000 != 0) systemData(b) else ByteArray(0))
    }

    /** Wpis drzewa do przepisania obrazu: [path] wzgledem korzenia ("" = korzen), atrybuty i xattry (nazwa -> wartosc). */
    class Entry(val path: String, val ino: Long, val mode: Int, val uid: Int, val gid: Int, val size: Long,
                val mtime: Long, val links: Int, val xattrs: List<Pair<String, ByteArray>>) {
        val type get() = mode and 0xF000
    }

    private fun entry(path: String, n: Long): Entry {
        val b = inodeBuf(n)
        val uid = (b.getShort(0x02).toInt() and 0xFFFF) or ((b.getShort(0x78).toInt() and 0xFFFF) shl 16)
        val gid = (b.getShort(0x18).toInt() and 0xFFFF) or ((b.getShort(0x7A).toInt() and 0xFFFF) shl 16)
        val size = (b.getInt(0x04).toLong() and 0xFFFFFFFFL) or ((b.getInt(0x6C).toLong() and 0xFFFFFFFFL) shl 32)
        return Entry(path, n, b.getShort(0).toInt() and 0xFFFF, uid, gid, size, b.getInt(0x10).toLong() and 0xFFFFFFFFL,
            b.getShort(0x1A).toInt() and 0xFFFF, xattrs(b))
    }

    /** Xattry i-wezla: w samym i-wezle (za i_extra_isize) i w osobnym bloku (i_file_acl); bez "system.data" (dane inline). */
    private fun xattrs(b: ByteBuffer): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        if (inodeSize > 128) {
            val start = 128 + (b.getShort(0x80).toInt() and 0xFFFF)
            if (start + 4 <= inodeSize && b.getInt(start) == 0xEA020000.toInt()) parseXattrs(b.array(), start + 4, inodeSize, start + 4, out)
        }
        val acl = (b.getInt(0x68).toLong() and 0xFFFFFFFFL) or ((b.getShort(0x76).toLong() and 0xFFFF) shl 32)
        if (acl != 0L) {
            val blk = read(acl * blockSize, blockSize)
            if (blk.getInt(0) != 0xEA020000.toInt()) throw IOException("ext4: zly blok xattr $acl")
            parseXattrs(blk.array(), 32, blockSize, 0, out)
        }
        return out
    }

    private fun parseXattrs(a: ByteArray, first: Int, end: Int, valueBase: Int, out: MutableList<Pair<String, ByteArray>>) {
        val b = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
        var p = first
        while (p + 16 <= end && b.getInt(p) != 0) {
            val nameLen = a[p].toInt() and 0xFF
            val idx = a[p + 1].toInt() and 0xFF
            val off = b.getShort(p + 2).toInt() and 0xFFFF
            val size = b.getInt(p + 8)
            if (p + 16 + nameLen > end) throw IOException("ext4: zly wpis xattr")
            val name = String(a, p + 16, nameLen, Charsets.ISO_8859_1)
            val prefix = XATTR_PREFIX[idx] ?: throw IOException("ext4: nieznany prefiks xattr $idx ($name)")
            if (!(idx == 7 && name == "data")) {
                if (b.getInt(p + 4) != 0) throw IOException("ext4: xattr $prefix$name w osobnym i-wezle (ea_inode) - nieobslugiwany")
                val vs = valueBase + off
                if (size < 0 || vs < 0 || vs + size > a.size) throw IOException("ext4: zly xattr $prefix$name")
                out += (prefix + name) to a.copyOfRange(vs, vs + size)
            }
            p += (16 + nameLen + 3) and 3.inv()
        }
    }

    /** Cale drzewo od korzenia (bez lost+found), katalog przed swoja zawartoscia. */
    fun walk(visit: (Entry) -> Unit) {
        fun rec(path: String, n: Long, depth: Int) {
            if (depth > 64) throw IOException("ext4: za gleboko: $path")
            val e = entry(path, n)
            visit(e)
            if (e.type == 0x4000) for ((name, child) in dir(inode(n))) {
                if (name == "." || name == ".." || (path.isEmpty() && name == "lost+found")) continue
                rec(if (path.isEmpty()) name else "$path/$name", child, depth + 1)
            }
        }
        rec("", 2, 0)
    }

    /** Cel symlinka (i-wezel [n]). */
    fun readLink(n: Long): String = String(data(inode(n)), Charsets.UTF_8)

    /** Dane zwyklego pliku (i-wezel [n]) strumieniowo do [out] (dziury i extenty niezainicjowane = zera); zwraca rozmiar. */
    fun copyData(n: Long, out: java.io.OutputStream, crc: java.util.zip.CRC32? = null): Long = copyInode(inode(n), out, crc)

    /** Zwykly plik [path] strumieniowo do [out] (symlinki rozwiazywane); null, gdy go nie ma. */
    fun copyFile(path: String, out: java.io.OutputStream): Long? = resolve(path)?.let { copyInode(it, out, null) }

    private fun copyInode(ino: Inode, out: java.io.OutputStream, crc: java.util.zip.CRC32?): Long {
        fun put(a: ByteArray, off: Int, len: Int) { out.write(a, off, len); crc?.update(a, off, len) }
        val zeros = ByteArray(1 shl 16)
        fun zero(len: Long) { var r = len; while (r > 0) { val k = minOf(r, zeros.size.toLong()).toInt(); put(zeros, 0, k); r -= k } }
        if (ino.flags and 0x10000000 != 0) {
            val all = ino.iblock + ino.inlineMore
            val k = minOf(ino.size, all.size.toLong()).toInt()
            put(all, 0, k); zero(ino.size - k)
            return ino.size
        }
        if (ino.flags and 0x80000 == 0) {
            if (ino.size == 0L) return 0
            throw IOException("ext4: plik bez extentow (stary format) - nieobslugiwany")
        }
        val ext = ArrayList<LongArray>()
        extents(ByteBuffer.wrap(ino.iblock).order(ByteOrder.LITTLE_ENDIAN), ext)
        ext.sortBy { it[0] }
        val buf = ByteArray(1 shl 20)
        var pos = 0L
        for (e in ext) {
            val start = e[0] * blockSize
            if (start >= ino.size) break
            if (start < pos) throw IOException("ext4: nakladajace sie extenty")
            zero(start - pos)
            val len = minOf(e[2] * blockSize, ino.size - start)
            if (e[3] == 1L) zero(len) else {
                raf.seek(e[1] * blockSize)
                var done = 0L
                while (done < len) {
                    val k = minOf(buf.size.toLong(), len - done).toInt()
                    raf.readFully(buf, 0, k); put(buf, 0, k); done += k
                }
            }
            pos = start + len
        }
        zero(ino.size - pos)
        return ino.size
    }

    /** Dane inline ponad 60 B: atrybut "system.data" w przestrzeni xattr wewnatrz i-wezla. */
    private fun systemData(b: ByteBuffer): ByteArray {
        if (inodeSize <= 128) return ByteArray(0)
        val start = 128 + (b.getShort(0x80).toInt() and 0xFFFF)
        if (start + 4 > inodeSize || b.getInt(start) != 0xEA020000.toInt()) return ByteArray(0)
        val first = start + 4
        var p = first
        while (p + 16 <= inodeSize) {
            val nameLen = b.get(p).toInt() and 0xFF
            val nameIdx = b.get(p + 1).toInt() and 0xFF
            if (nameLen == 0 && nameIdx == 0) break
            val off = b.getShort(p + 2).toInt() and 0xFFFF
            val vsize = b.getInt(p + 8)
            val name = String(b.array(), p + 16, nameLen)
            if (nameIdx == 7 && name == "data" && first + off + vsize <= inodeSize) return b.array().copyOfRange(first + off, first + off + vsize)
            p += (16 + nameLen + 3) and 3.inv()
        }
        return ByteArray(0)
    }

    /** Lista (blok logiczny, blok fizyczny, dlugosc, niezainicjowany) z drzewa extentow. */
    private fun extents(node: ByteBuffer, out: MutableList<LongArray>) {
        if ((node.getShort(0).toInt() and 0xFFFF) != 0xF30A) throw IOException("ext4: zly naglowek extentow")
        val entries = node.getShort(2).toInt() and 0xFFFF
        val depth = node.getShort(6).toInt() and 0xFFFF
        for (i in 0 until entries) {
            val e = 12 + i * 12
            if (depth == 0) {
                var len = node.getShort(e + 4).toInt() and 0xFFFF
                val uninit = len > 32768
                if (uninit) len -= 32768
                val start = ((node.getShort(e + 6).toLong() and 0xFFFF) shl 32) or (node.getInt(e + 8).toLong() and 0xFFFFFFFFL)
                out += longArrayOf(node.getInt(e).toLong() and 0xFFFFFFFFL, start, len.toLong(), if (uninit) 1 else 0)
            } else {
                val leaf = (node.getInt(e + 4).toLong() and 0xFFFFFFFFL) or ((node.getShort(e + 8).toLong() and 0xFFFF) shl 32)
                extents(read(leaf * blockSize, blockSize), out)
            }
        }
    }

    private fun data(ino: Inode): ByteArray {
        if (ino.size > Int.MAX_VALUE) throw IOException("ext4: plik za duzy")
        val out = ByteArray(ino.size.toInt())
        if (ino.flags and 0x10000000 != 0) { // INLINE_DATA: 60 B w i_block + reszta w xattr system.data
            val all = ino.iblock + ino.inlineMore
            System.arraycopy(all, 0, out, 0, minOf(out.size, all.size)); return out
        }
        if (ino.flags and 0x80000 == 0) {
            if ((ino.mode and 0xF000) == 0xA000 && ino.size < 60) { System.arraycopy(ino.iblock, 0, out, 0, out.size); return out } // szybki symlink
            throw IOException("ext4: plik bez extentow (stary format) - nieobslugiwany")
        }
        val ext = ArrayList<LongArray>()
        extents(ByteBuffer.wrap(ino.iblock).order(ByteOrder.LITTLE_ENDIAN), ext)
        for ((lblk, pblk, len, uninit) in ext.map { listOf(it[0], it[1], it[2], it[3]) }) {
            if (uninit == 1L) continue
            for (k in 0 until len) {
                val pos = (lblk + k) * blockSize
                if (pos >= out.size) break
                val n = minOf(blockSize.toLong(), out.size - pos).toInt()
                raf.seek((pblk + k) * blockSize); raf.readFully(out, pos.toInt(), n)
            }
        }
        return out
    }

    /** Wpisy katalogu: nazwa -> numer i-wezla. */
    private fun dir(ino: Inode): Map<String, Long> {
        if (ino.flags and 0x10000000 != 0) { // katalog inline: 4 B rodzica, potem wpisy (bez "." i "..")
            val out = LinkedHashMap<String, Long>()
            for (part in listOf(ino.iblock.copyOfRange(4, 60), ino.inlineMore)) parseDir(part, out, part.size)
            return out
        }
        val d = data(ino)
        val out = LinkedHashMap<String, Long>()
        parseDir(d, out, blockSize)
        return out
    }

    private fun parseDir(d: ByteArray, out: MutableMap<String, Long>, unit: Int) {
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var p = 0
        while (p + 8 <= d.size) {
            val n = b.getInt(p).toLong() and 0xFFFFFFFFL
            val rec = b.getShort(p + 4).toInt() and 0xFFFF
            val nameLen = b.get(p + 6).toInt() and 0xFF
            if (rec < 8) { if (unit <= 0) break; p = (p / unit + 1) * unit; continue }
            if (n != 0L && nameLen > 0 && p + 8 + nameLen <= d.size) out[String(d, p + 8, nameLen)] = n
            p += rec
        }
    }

    /** Zawartosc pliku [path] (wzgledem korzenia obrazu) albo null, gdy go nie ma. */
    fun cat(path: String): ByteArray? = resolve(path)?.let { data(it) }

    /**
     * Polozenie w obrazie bajtu [off] pliku [path] (do poprawek tej samej dlugosci w miejscu: dane
     * plikow ext4 nie maja sum kontrolnych). null: brak pliku, dane inline albo extent niezainicjowany.
     */
    fun physicalOffset(path: String, off: Long): Long? {
        val ino = resolve(path) ?: return null
        if (off < 0 || off >= ino.size || ino.flags and 0x10000000 != 0 || ino.flags and 0x80000 == 0) return null
        val ext = ArrayList<LongArray>()
        extents(ByteBuffer.wrap(ino.iblock).order(ByteOrder.LITTLE_ENDIAN), ext)
        val lblk = off / blockSize
        val e = ext.firstOrNull { lblk >= it[0] && lblk < it[0] + it[2] } ?: return null
        if (e[3] == 1L) return null
        return (e[1] + (lblk - e[0])) * blockSize + off % blockSize
    }

    /** I-wezel zwyklego pliku [path] (symlinki po drodze rozwiazywane) albo null. */
    private fun resolve(path: String): Inode? {
        var parts = path.trim('/').split('/').filter { it.isNotEmpty() && it != "." }
        var cur = inode(2)
        var i = 0
        var hops = 0
        val stack = ArrayList<Inode>()
        while (i < parts.size) {
            if ((cur.mode and 0xF000) != 0x4000) return null
            val name = parts[i]
            if (name == "..") { cur = if (stack.isEmpty()) inode(2) else stack.removeAt(stack.size - 1); i++; continue }
            val n = dir(cur)[name] ?: return null
            val next = inode(n)
            if ((next.mode and 0xF000) == 0xA000) { // symlink
                if (++hops > 16) return null
                val target = String(data(next))
                val rest = parts.drop(i + 1)
                parts = if (target.startsWith("/")) target.trim('/').split('/') + rest else parts.take(i) + target.split('/') + rest
                if (target.startsWith("/")) { cur = inode(2); stack.clear(); i = 0 }
                parts = parts.filter { it.isNotEmpty() && it != "." }
                continue
            }
            stack += cur
            cur = next
            i++
        }
        return if ((cur.mode and 0xF000) == 0x8000) cur else null
    }

    /** Cel symlinka [name] w korzeniu obrazu (bez rozwiazywania) albo null, gdy brak albo to nie symlink. */
    fun rootLink(name: String): String? {
        val n = dir(inode(2))[name] ?: return null
        val ino = inode(n)
        return if ((ino.mode and 0xF000) == 0xA000) String(data(ino), Charsets.UTF_8) else null
    }

    /** Rozmiar zwyklego pliku [path] (symlinki rozwiazywane) albo null. */
    fun fileSize(path: String): Long? = resolve(path)?.size

    /** Nazwy w katalogu [path] (null gdy brak). */
    fun list(path: String): List<String>? {
        var cur = inode(2)
        for (part in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            if ((cur.mode and 0xF000) != 0x4000) return null
            cur = inode(dir(cur)[part] ?: return null)
        }
        return if ((cur.mode and 0xF000) == 0x4000) dir(cur).keys.filter { it != "." && it != ".." } else null
    }

    override fun close() = raf.close()
}
