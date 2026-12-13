package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/**
 * Archiwa gzip (.gz, .tgz, .tar.gz) - takze z mylaca nazwa .zip (pliki z serwerow nazwane skrotem, np.
 * 202608240149284489a4...zip, ktore w srodku sa gzipem: naglowek 1F 8B 08). Rozpakowanie strumieniowe:
 * tar -> drzewo plikow, inny gzip -> jeden plik. Tar: ustar, GNU (dlugie nazwy 'L', rozmiary > 8 GB w base-256)
 * i pax (path, size). Dowiazania sa pomijane, sciezki nie moga wyjsc poza folder docelowy.
 */
object TarGz {
    fun isGzip(head: ByteArray) = head.size >= 3 && (head[0].toInt() and 0xff) == 0x1f &&
        (head[1].toInt() and 0xff) == 0x8b && head[2].toInt() == 8

    class Entry(val path: String, val type: Char, val size: Long)

    /** Strumien liczacy przeczytane bajty (postep wzgledem rozmiaru pliku .gz). */
    class Counting(inner: InputStream) : FilterInputStream(inner) {
        @Volatile var count = 0L
            private set
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
        override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) count += it }
        override fun markSupported() = false
    }

    private fun readFully(i: InputStream, b: ByteArray, off: Int = 0, len: Int = b.size - off): Int {
        var n = 0
        while (n < len) { val k = i.read(b, off + n, len - n); if (k < 0) break; n += k }
        return n
    }

    private fun cstr(b: ByteArray, off: Int, len: Int): String {
        var e = off
        while (e < off + len && b[e].toInt() != 0) e++
        return String(b, off, e - off, Charsets.UTF_8)
    }

    private fun octal(b: ByteArray, off: Int, len: Int): Long {
        var i = off
        val end = off + len
        while (i < end && (b[i].toInt() == ' '.code || b[i].toInt() == 0)) i++
        var v = 0L
        while (i < end) {
            val c = b[i].toInt()
            if (c < '0'.code || c > '7'.code) break
            v = v * 8 + (c - '0'.code); i++
        }
        return v
    }

    /** Rozmiar: osemkowo albo (GNU, pliki > 8 GB) binarnie big-endian, gdy najstarszy bit pierwszego bajtu = 1. */
    internal fun parseSize(b: ByteArray, off: Int, len: Int): Long {
        if (b[off].toInt() and 0x80 == 0) return octal(b, off, len)
        if (b[off].toInt() and 0xff == 0xff) throw IOException("tar: ujemny rozmiar")
        var v = (b[off].toInt() and 0x7f).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xff)
        return v
    }

    /** Suma kontrolna naglowka (pole sumy liczone jako spacje); bez znaku albo ze znakiem (stare tary). */
    internal fun checksumOk(h: ByteArray): Boolean {
        if (h.size < 512) return false
        val want = octal(h, 148, 8)
        var u = 0L; var s = 0L
        for (i in 0 until 512) {
            val v = if (i in 148 until 156) ' '.code else h[i].toInt()
            u += v and 0xff; s += v.toByte().toLong()
        }
        return want == u || want == s
    }

    fun isTarHeader(h: ByteArray) = h.size >= 512 && (String(h, 257, 5, Charsets.US_ASCII) == "ustar" || checksumOk(h)) &&
        !h.all { it.toInt() == 0 }

    private fun parsePax(d: ByteArray): Map<String, String> {
        val m = HashMap<String, String>()
        var p = 0
        while (p < d.size) {
            var sp = p
            while (sp < d.size && d[sp].toInt() != ' '.code) sp++
            val len = String(d, p, sp - p, Charsets.US_ASCII).trim().toIntOrNull() ?: break
            if (len <= 0 || p + len > d.size) break
            val rec = String(d, sp + 1, p + len - sp - 1, Charsets.UTF_8).trimEnd('\n')
            val eq = rec.indexOf('=')
            if (eq > 0) m[rec.substring(0, eq)] = rec.substring(eq + 1)
            p += len
        }
        return m
    }

    /** Czytnik tar: [next] daje kolejny wpis, jego dane czyta [data] (reszta jest pomijana przy nastepnym [next]). */
    class Reader(private val inp: InputStream) {
        private val hdr = ByteArray(512)
        private var left = 0L
        private var pad = 0L
        private val global = HashMap<String, String>()

        private fun block(): Boolean {
            val n = readFully(inp, hdr)
            if (n == 0) return false
            if (n < 512) throw EOFException("tar: uciety naglowek")
            return true
        }

        private fun skip(n: Long) {
            var r = n
            val buf = ByteArray(1 shl 16)
            while (r > 0) {
                val k = inp.read(buf, 0, minOf(r, buf.size.toLong()).toInt())
                if (k < 0) throw EOFException("tar: uciete dane")
                r -= k
            }
        }

        private fun readAll(size: Long): ByteArray {
            if (size > (16 shl 20)) throw IOException("tar: za duzy naglowek rozszerzony ($size B)")
            val b = ByteArray(size.toInt())
            if (readFully(inp, b) < b.size) throw EOFException("tar: uciety naglowek rozszerzony")
            skip((512 - size % 512) % 512)
            return b
        }

        fun next(): Entry? {
            skip(left + pad); left = 0; pad = 0
            var longName: String? = null
            var pax: Map<String, String> = emptyMap()
            while (true) {
                if (!block()) return null
                if (hdr.all { it.toInt() == 0 }) return null
                if (!checksumOk(hdr)) throw IOException(tr("tar: zla suma kontrolna naglowka - archiwum uszkodzone", "tar: bad header checksum - damaged archive", "tar: неверная контрольная сумма заголовка - архив повреждён"))
                val t = (hdr[156].toInt() and 0xff).let { if (it == 0) '0' else it.toChar() }
                val size = parseSize(hdr, 124, 12)
                when (t) {
                    'L' -> { longName = readAll(size).let { d -> cstr(d, 0, d.size) }; continue }
                    'K' -> { readAll(size); continue }
                    'x' -> { pax = parsePax(readAll(size)); continue }
                    'g' -> { global.putAll(parsePax(readAll(size))); continue }
                }
                val name = longName ?: pax["path"] ?: run {
                    val n = cstr(hdr, 0, 100)
                    val pre = if (String(hdr, 257, 5, Charsets.US_ASCII) == "ustar") cstr(hdr, 345, 155) else ""
                    if (pre.isNotEmpty()) "$pre/$n" else n
                }
                val sz = pax["size"]?.toLongOrNull() ?: size
                val data = if (t in "123456") 0L else sz
                left = data; pad = (512 - data % 512) % 512
                return Entry(name, t, data)
            }
        }

        /** Dane biezacego wpisu. */
        fun data(): InputStream = object : InputStream() {
            override fun read(): Int {
                if (left <= 0) return -1
                val c = inp.read(); if (c < 0) throw EOFException("tar: uciete dane"); left--; return c
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val k = inp.read(b, off, minOf(len.toLong(), left).toInt())
                if (k < 0) throw EOFException("tar: uciete dane")
                left -= k; return k
            }
        }
    }

    /** Bezpieczna sciezka wzgledna (bez "..", bez absolutnej) albo null. */
    internal fun safePath(p: String): String? {
        val parts = p.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    /** Pierwszy wpis archiwum tar w gzipie (folder konczy sie "/") albo null, gdy to nie tar. */
    fun firstTarPath(input: InputStream): String? {
        val gz = GZIPInputStream(input, 1 shl 16)
        val b = BufferedInputStream(gz, 1 shl 16)
        b.mark(1024)
        val h = ByteArray(512)
        if (readFully(b, h) < 512 || !isTarHeader(h)) return null
        b.reset()
        val r = Reader(b)
        while (true) {
            val e = r.next() ?: return null
            safePath(e.path)?.let { return if (e.type == '5') "$it/" else it }
        }
    }

    class Result(val files: List<File>, val tar: Boolean, val bytes: Long, val skippedLinks: Int)

    /**
     * Rozpakowuje gzip z [input] do [outDir] (tar -> pliki; inny gzip -> jeden plik [singleName] z rozszerzeniem
     * wedlug zawartosci). [total] - rozmiar pliku .gz do paska postepu. Konczy sie sprawdzeniem CRC gzip.
     */
    fun unpack(input: InputStream, total: Long, outDir: File, singleName: String, md5Expected: String?,
               log: (String) -> Unit, progress: (Long, Long) -> Unit): Result {
        // MD5 calego pliku w tym samym przebiegu (serwery vivo: nazwa = czas + MD5, np. 20260824014928<32 hex>.zip)
        val md = if (md5Expected != null) MessageDigest.getInstance("MD5") else null
        val cnt = Counting(if (md != null) DigestInputStream(input, md) else input)
        val gz = GZIPInputStream(BufferedInputStream(cnt, 1 shl 20), 1 shl 16)
        val inp = BufferedInputStream(gz, 1 shl 20)
        inp.mark(1024)
        val h = ByteArray(512)
        val hn = readFully(inp, h)
        inp.reset()
        val tar = hn == 512 && isTarHeader(h)
        val out = ArrayList<File>()
        val root = outDir.canonicalFile
        val buf = ByteArray(1 shl 20)
        var bytes = 0L
        var links = 0
        var lastP = 0L
        var current = ""
        /** Reszta pliku tylko do MD5 (bez rozpakowywania) i wynik porownania z suma z nazwy. */
        fun md5Verdict(): Pair<Boolean, String>? {
            if (md == null || md5Expected == null) return null
            while (true) { val k = cnt.read(buf); if (k < 0) break; if (cnt.count - lastP >= (64 shl 20)) { lastP = cnt.count; progress(cnt.count, total) } }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            val ok = got.equals(md5Expected, true)
            return ok to if (ok) tr("MD5 pliku = MD5 z nazwy ($got): plik jest taki sam jak na serwerze - uszkodzony juz u zrodla, ponowne pobranie tego samego nie pomoze",
                "file MD5 = MD5 from the name ($got): the file is identical to the server copy - damaged at the source, downloading it again will not help",
                "MD5 файла = MD5 из имени ($got): файл такой же, как на сервере - повреждён уже в источнике, повторная загрузка не поможет")
            else tr("MD5 pliku $got, w nazwie $md5Expected - NIEZGODNE: plik uszkodzony przy pobieraniu/kopiowaniu, pobierz go ponownie",
                "file MD5 $got, in the name $md5Expected - MISMATCH: the file was damaged while downloading/copying, download it again",
                "MD5 файла $got, в имени $md5Expected - НЕ СОВПАДАЕТ: файл повреждён при загрузке/копировании, скачайте заново")
        }
        fun where() = (if (current.isNotEmpty()) tr(" w $current", " in $current", " в $current") else "") +
            tr(", ok. ${cnt.count shr 20} MB od poczatku pliku .gz", ", about ${cnt.count shr 20} MB from the start of the .gz file", ", ок. ${cnt.count shr 20} МБ от начала файла .gz")
        fun copy(src: InputStream, dst: File) {
            dst.parentFile?.mkdirs()
            dst.outputStream().use { o ->
                while (true) {
                    val k = src.read(buf); if (k < 0) break
                    o.write(buf, 0, k); bytes += k
                    if (bytes - lastP >= (8 shl 20)) { lastP = bytes; progress(cnt.count, total) }
                }
            }
        }
        try {
            if (tar) {
                val r = Reader(inp)
                while (true) {
                    val e = r.next() ?: break
                    val rel = safePath(e.path)
                    if (rel == null) { log(tr("  tar: pomijam niebezpieczna sciezke ${e.path}", "  tar: skipping unsafe path ${e.path}", "  tar: пропускаю небезопасный путь ${e.path}")); continue }
                    val f = File(root, rel)
                    if (!f.canonicalPath.startsWith(root.path + File.separator)) { log(tr("  tar: pomijam ${e.path} (poza folderem)", "  tar: skipping ${e.path} (outside the folder)", "  tar: пропускаю ${e.path} (вне папки)")); continue }
                    when (e.type) {
                        '5' -> f.mkdirs()
                        '0', '7' -> { current = rel; copy(r.data(), f); out += f }
                        '1', '2' -> links++
                        else -> log(tr("  tar: pomijam ${e.path} (typ '${e.type}')", "  tar: skipping ${e.path} (type '${e.type}')", "  tar: пропускаю ${e.path} (тип '${e.type}')"))
                    }
                }
            } else {
                val f = File(root, singleName + ".tmp")
                copy(inp, f)
                val head = ByteArray(4)
                f.inputStream().use { readFully(it, head) }
                val ext = when {
                    head[0].toInt() == 'P'.code && head[1].toInt() == 'K'.code && head[2].toInt() == 3 && head[3].toInt() == 4 -> ".zip"
                    String(head, Charsets.ISO_8859_1) == "CrAU" -> ".payload.bin"
                    SparseRaw.isSparseHeader(head) -> ".img"
                    else -> ".bin"
                }
                val dst = File(root, if (ext == ".payload.bin") "payload.bin" else singleName + ext)
                if (!f.renameTo(dst)) throw IOException("rename ${f.name}")
                out += dst
            }
            // reszta strumienia (dopelnienie tar) - do konca, zeby GZIPInputStream sprawdzil CRC i dlugosc
            while (inp.read(buf) >= 0) {}
        } catch (e: EOFException) {
            val w = where()
            if (md != null) log(tr("Blad - licze MD5 reszty pliku, zeby sprawdzic, czy plik jest caly...", "Error - computing MD5 of the rest of the file to check whether it is intact...", "Ошибка - считаю MD5 остатка файла, чтобы проверить его целостность..."))
            val v = md5Verdict()
            throw IOException(tr("gzip/tar uciety po ${bytes shr 20} MB$w - plik niepelny (przerwane pobieranie/kopiowanie?)",
                "gzip/tar truncated after ${bytes shr 20} MB$w - incomplete file (interrupted download/copy?)",
                "gzip/tar обрезан после ${bytes shr 20} МБ$w - файл неполный (прерванная загрузка/копирование?)") + (v?.let { "\n  ${it.second}" } ?: ""))
        } catch (e: ZipException) {
            val w = where()
            if (md != null) log(tr("Blad - licze MD5 reszty pliku, zeby sprawdzic, czy plik jest caly...", "Error - computing MD5 of the rest of the file to check whether it is intact...", "Ошибка - считаю MD5 остатка файла, чтобы проверить его целостность..."))
            val v = md5Verdict()
            throw IOException(tr("gzip uszkodzony po ${bytes shr 20} MB rozpakowanych$w (${e.message})",
                "gzip damaged after ${bytes shr 20} MB unpacked$w (${e.message})",
                "gzip повреждён после ${bytes shr 20} МБ распакованных$w (${e.message})") +
                (v?.let { "\n  ${it.second}" } ?: tr(" - pobierz plik ponownie", " - download the file again", " - скачайте файл заново")))
        }
        md5Verdict()?.let { (ok, _) ->
            log(if (ok) tr("  MD5 zgodne z nazwa pliku", "  MD5 matches the file name", "  MD5 совпадает с именем файла")
                else tr("  MD5 pliku inne niz ciag w nazwie - nazwa moze nie byc suma (archiwum rozpakowane poprawnie, CRC gzip zgodne)",
                    "  file MD5 differs from the string in the name - the name may not be a checksum (archive unpacked fine, gzip CRC OK)",
                    "  MD5 файла отличается от строки в имени - имя может не быть суммой (архив распакован, CRC gzip в порядке)"))
        }
        progress(total, total)
        return Result(out, tar, bytes, links)
    }
}
