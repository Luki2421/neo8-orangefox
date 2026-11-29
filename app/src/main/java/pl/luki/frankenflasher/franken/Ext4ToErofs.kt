package pl.luki.frankenflasher.franken

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.CRC32

/**
 * Obraz ext4 -> EROFS (bez kompresji). Dawcy AOSP (DerpFest, LineageOS) maja system/system_ext/product w ext4,
 * do ktorego Franken nie umie dopisywac plikow (tylko poprawki tej samej dlugosci w miejscu). EROFS - tak, przez
 * [ErofsPatcher]. Drzewo z [Ext4Reader] idzie jako tar (sciezka, tryb, uid/gid, czas, xattry: etykiety SELinux,
 * capabilities; symlinki i twarde dowiazania) potokiem do mkfs.erofs --tar=f. Potem kazdy wpis obrazu EROFS jest
 * porownywany ze zrodlem: typ i tryb, uid/gid, rozmiar, xattry, cel symlinka i CRC32 danych - przy jakiejkolwiek
 * roznicy wyjatek (Franken zostaje wtedy przy ext4 dawcy).
 */
object Ext4ToErofs {
    class Stats(val entries: Int, val bytes: Long)

    private class Meta(val path: String, val mode: Int, val uid: Int, val gid: Int, val size: Long, val link: String?,
                       val xattrs: Map<String, ByteArray>, val crc: Long)

    fun convert(src: File, out: File, mkfs: File): Stats {
        out.delete()
        val metas = ArrayList<Meta>()
        val p = ProcessBuilder(mkfs.path, "--tar=f", out.path).redirectErrorStream(true).start()
        val text = StringBuilder()
        val reader = Thread {
            try { p.inputStream.bufferedReader().forEachLine { synchronized(text) { if (text.length < 16000) text.appendLine(it) } } } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        var bytes = 0L
        try {
            BufferedOutputStream(p.outputStream, 1 shl 20).use { os ->
                val tw = TarWriter(os)
                val first = HashMap<Long, Meta>()   // i-wezel -> pierwszy wpis (twarde dowiazania)
                Ext4Reader(src).use { r ->
                    r.walk { e ->
                        val path = e.path.ifEmpty { "." }
                        val x = e.xattrs.toMap()
                        when (e.type) {
                            0x4000 -> {
                                tw.entry(path, '5', e.mode, e.uid, e.gid, 0, e.mtime, null, e.xattrs)
                                metas += Meta(path, e.mode, e.uid, e.gid, 0, null, x, 0)
                            }
                            0xA000 -> {
                                val t = r.readLink(e.ino)
                                tw.entry(path, '2', e.mode, e.uid, e.gid, 0, e.mtime, t, e.xattrs)
                                metas += Meta(path, e.mode, e.uid, e.gid, t.toByteArray().size.toLong(), t, x, 0)
                            }
                            0x8000 -> {
                                val prev = if (e.links > 1) first[e.ino] else null
                                if (prev != null) {
                                    tw.entry(path, '1', e.mode, e.uid, e.gid, 0, e.mtime, prev.path, emptyList())
                                    metas += Meta(path, prev.mode, prev.uid, prev.gid, prev.size, null, prev.xattrs, prev.crc)
                                } else {
                                    tw.entry(path, '0', e.mode, e.uid, e.gid, e.size, e.mtime, null, e.xattrs)
                                    val crc = CRC32()
                                    val n = r.copyData(e.ino, os, crc)
                                    if (n != e.size) throw IOException("ext4: $path - ${n} zamiast ${e.size} B")
                                    tw.pad(n)
                                    bytes += n
                                    val m = Meta(path, e.mode, e.uid, e.gid, e.size, null, x, crc.value)
                                    metas += m
                                    if (e.links > 1) first[e.ino] = m
                                }
                            }
                            else -> throw IOException("ext4: nieobslugiwany typ pliku $path (tryb ${Integer.toOctalString(e.mode)})")
                        }
                    }
                }
                tw.finish()
            }
        } catch (ex: Exception) {
            p.destroy(); reader.join(3000)
            val t = synchronized(text) { text.lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | ") }
            throw IOException("${ex.message}${if (t.isNotEmpty()) " (mkfs.erofs: $t)" else ""}", ex)
        }
        val rc = p.waitFor()
        reader.join(5000)
        if (rc != 0) throw IOException("mkfs.erofs --tar: kod $rc: " + synchronized(text) { text.lines().filter { it.isNotBlank() }.takeLast(5).joinToString(" | ") })
        verify(out, metas)
        return Stats(metas.size, bytes)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Kazdy wpis obrazu EROFS = wpis zrodla (i nic ponad). */
    private fun verify(img: File, metas: List<Meta>) {
        ErofsPatcher(img, readOnly = true).use { p ->
            val found = HashMap<String, ErofsPatcher.Inode>()
            fun rec(path: String, nid: Long, depth: Int) {
                if (depth > 64) throw IOException("EROFS: za gleboko: $path")
                val ino = p.inode(nid)
                found[path] = ino
                if (ino.isDir) for (d in p.readDir(nid)) {
                    if (d.name == "." || d.name == "..") continue
                    rec(if (path == ".") d.name else "$path/${d.name}", d.nid, depth + 1)
                }
            }
            rec(".", p.rootNid, 0)
            if (found.size != metas.size) {
                val extra = (found.keys - metas.map { it.path }.toSet()).take(5)
                throw IOException("EROFS: ${found.size} wpisow zamiast ${metas.size}${if (extra.isNotEmpty()) " (np. ${extra.joinToString()})" else ""}")
            }
            for (m in metas) {
                val ino = found[m.path] ?: throw IOException("EROFS: brak ${m.path}")
                if (ino.mode != m.mode || ino.uid != m.uid || ino.gid != m.gid)
                    throw IOException("EROFS: ${m.path} - tryb/wlasciciel ${Integer.toOctalString(ino.mode)} ${ino.uid}:${ino.gid} zamiast ${Integer.toOctalString(m.mode)} ${m.uid}:${m.gid}")
                val x = p.xattrs(ino).associate { (ErofsPatcher.Xattr.PREFIX[it.index] ?: "[${it.index}]") + String(it.name, Charsets.ISO_8859_1) to it.value }
                if (x.keys != m.xattrs.keys || m.xattrs.any { (k, v) -> !x.getValue(k).contentEquals(v) })
                    throw IOException("EROFS: ${m.path} - xattry ${x.mapValues { hex(it.value) }} zamiast ${m.xattrs.mapValues { hex(it.value) }}")
                when {
                    ino.isReg -> {
                        if (ino.size != m.size) throw IOException("EROFS: ${m.path} - ${ino.size} B zamiast ${m.size}")
                        if (p.crc32(ino) != m.crc) throw IOException("EROFS: ${m.path} - inne dane (CRC32)")
                    }
                    ino.isLink -> {
                        val t = String(p.readFlat(ino), Charsets.UTF_8)
                        if (t != m.link) throw IOException("EROFS: ${m.path} - symlink do $t zamiast ${m.link}")
                    }
                }
            }
        }
    }
}

/** Strumien tar: przed kazdym wpisem naglowek PAX (sciezka, cel dowiazania, xattry SCHILY.xattr.*), potem ustar. */
class TarWriter(private val out: OutputStream) {
    private val zero = ByteArray(512)

    private fun octal(h: ByteArray, off: Int, len: Int, v: Long) {
        val s = java.lang.Long.toOctalString(v).padStart(len - 1, '0')
        if (s.length > len - 1) throw IOException("tar: $v nie miesci sie w polu")
        for (i in s.indices) h[off + i] = s[i].code.toByte()
        h[off + len - 1] = 0
    }

    private fun header(name: ByteArray, type: Char, mode: Int, uid: Int, gid: Int, size: Long, mtime: Long, link: ByteArray?) {
        val h = ByteArray(512)
        System.arraycopy(name, 0, h, 0, minOf(name.size, 100))
        octal(h, 100, 8, (mode and 0xFFF).toLong())
        octal(h, 108, 8, uid.toLong())
        octal(h, 116, 8, gid.toLong())
        octal(h, 124, 12, size)
        octal(h, 136, 12, mtime)
        h[156] = type.code.toByte()
        if (link != null) System.arraycopy(link, 0, h, 157, minOf(link.size, 100))
        "ustar\u000000".toByteArray(Charsets.ISO_8859_1).copyInto(h, 257)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        val cs = java.lang.Integer.toOctalString(h.sumOf { it.toInt() and 0xFF }).padStart(6, '0')
        for (i in 0 until 6) h[148 + i] = cs[i].code.toByte()
        h[154] = 0
        h[155] = ' '.code.toByte()
        out.write(h)
    }

    /** Rekord PAX "<dlugosc> <klucz>=<wartosc>\n" (dlugosc liczona razem z soba). */
    private fun record(o: ByteArrayOutputStream, key: String, value: ByteArray) {
        val k = key.toByteArray(Charsets.UTF_8)
        val base = 1 + k.size + 1 + value.size + 1
        var len = base + base.toString().length
        while (len != base + len.toString().length) len = base + len.toString().length
        o.write(len.toString().toByteArray()); o.write(' '.code); o.write(k); o.write('='.code); o.write(value); o.write('\n'.code)
    }

    /** Naglowki wpisu; dla '0' (zwykly plik) potem dokladnie [size] bajtow danych i [pad]. */
    fun entry(path: String, type: Char, mode: Int, uid: Int, gid: Int, size: Long, mtime: Long, link: String?, xattrs: List<Pair<String, ByteArray>>) {
        val pb = path.toByteArray(Charsets.UTF_8)
        val lb = link?.toByteArray(Charsets.UTF_8)
        val pax = ByteArrayOutputStream()
        record(pax, "path", pb)
        if (lb != null) record(pax, "linkpath", lb)
        val bigId = (uid.toLong() and 0xFFFFFFFFL) > 0x1FFFFF || (gid.toLong() and 0xFFFFFFFFL) > 0x1FFFFF
        if (bigId) { record(pax, "uid", (uid.toLong() and 0xFFFFFFFFL).toString().toByteArray()); record(pax, "gid", (gid.toLong() and 0xFFFFFFFFL).toString().toByteArray()) }
        for ((k, v) in xattrs) record(pax, "SCHILY.xattr.$k", v)
        val pd = pax.toByteArray()
        header("././@PaxHeader".toByteArray(), 'x', 0x1A4, 0, 0, pd.size.toLong(), mtime, null)
        out.write(pd)
        pad(pd.size.toLong())
        header(pb, type, mode, if (bigId) 0 else uid, if (bigId) 0 else gid, if (type == '0') size else 0, mtime, lb)
    }

    fun pad(n: Long) {
        val r = ((512 - (n % 512)) % 512).toInt()
        if (r > 0) out.write(zero, 0, r)
    }

    fun finish() {
        out.write(zero); out.write(zero)
        out.flush()
    }
}
