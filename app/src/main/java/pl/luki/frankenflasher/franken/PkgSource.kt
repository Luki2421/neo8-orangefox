package pl.luki.frankenflasher.franken

import android.os.ParcelFileDescriptor
import pl.luki.frankenflasher.ota.ZipLocator
import pl.luki.frankenflasher.tr
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Zrodlo pakietu EDL OPLUS (uklad IMAGES/ + META/ + version_info.txt): rozpakowany folder albo ZIP czytany bez
 * rozpakowywania calosci. Sciezki wzgledne wzgledem korzenia pakietu, z separatorem '/'.
 */
interface PkgSource : Closeable {
    val label: String
    fun files(): List<String>
    fun has(path: String): Boolean
    fun size(path: String): Long
    fun open(path: String): InputStream
    fun text(path: String): String = open(path).use { String(it.readBytes()) }
    override fun close() {}
}

class FolderSource(private val root: File) : PkgSource {
    override val label: String get() = root.path
    private val all: List<String> by lazy {
        root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
    }
    override fun files() = all
    override fun has(path: String) = File(root, path).isFile
    override fun size(path: String) = File(root, path).length()
    override fun open(path: String): InputStream = File(root, path).inputStream()
}

/** Pakiet EDL w ZIP (takze ZIP64, z folderem nadrzednym w srodku albo bez). Wielkosc liter w sciezkach bez znaczenia. */
class ZipSource private constructor(
    private val pfd: ParcelFileDescriptor?,
    private val ch: FileChannel,
    override val label: String,
    entries: List<ZipLocator.Entry>,
    /** Folder nadrzedny pakietu w ZIP ("" albo np. "RMX8899domestic_11_.../"). */
    val prefix: String,
) : PkgSource {
    private val byPath = LinkedHashMap<String, ZipLocator.Entry>()
    private val names = ArrayList<String>()

    init {
        for (e in entries) {
            val p = e.name.replace('\\', '/')
            if (e.isDir || !p.startsWith(prefix)) continue
            val r = p.removePrefix(prefix)
            if (r.isEmpty()) continue
            if (byPath.putIfAbsent(r.lowercase(), e) == null) names += r
        }
    }

    private fun entry(path: String) = byPath[path.replace('\\', '/').lowercase()] ?: throw FileNotFoundException(path)
    override fun files(): List<String> = names
    override fun has(path: String) = byPath.containsKey(path.replace('\\', '/').lowercase())
    override fun size(path: String) = entry(path).uncomp
    override fun open(path: String): InputStream = ZipLocator.open(ch, entry(path))
    override fun close() { try { pfd?.close() } catch (_: Exception) {} }

    companion object {
        private val RAWPROG = Regex("^(.*?)IMAGES/rawprogram\\d+\\.xml$", RegexOption.IGNORE_CASE)

        /** Folder pakietu w ZIP: tam, gdzie jest IMAGES/rawprogramN.xml i obok META/. */
        fun prefixOf(entries: List<ZipLocator.Entry>): String? {
            val names = entries.map { it.name.replace('\\', '/') }
            return names.firstNotNullOfOrNull { n ->
                RAWPROG.find(n)?.groupValues?.get(1)?.takeIf { pre -> names.any { it.startsWith(pre + "META/", ignoreCase = true) } }
            }
        }

        /** Co jest w ZIP bez payload.bin: "edl" (rozpakowany pakiet IMAGES/META), "ofp" (zaszyfrowany pakiet) albo null. */
        fun kind(entries: List<ZipLocator.Entry>): String? = when {
            prefixOf(entries) != null -> "edl"
            entries.any { it.name.endsWith(".ofp", true) || it.name.endsWith(".ops", true) } -> "ofp"
            else -> null
        }

        /** Otwiera ZIP z pakietem EDL; [pfd] zamyka [ZipSource.close]. */
        fun open(pfd: ParcelFileDescriptor, label: String): ZipSource {
            val ch = FileInputStream(pfd.fileDescriptor).channel
            val all = ZipLocator.entries(ch)
            val pre = prefixOf(all) ?: run {
                pfd.close()
                throw IOException(tr("$label: w ZIP nie ma pakietu EDL (IMAGES/rawprogram*.xml i META/)",
                    "$label: no EDL package in the ZIP (IMAGES/rawprogram*.xml and META/)",
                    "$label: в ZIP нет пакета EDL (IMAGES/rawprogram*.xml и META/)"))
            }
            return ZipSource(pfd, ch, label, all, pre)
        }
    }
}

/** Strumien liczacy sume przeczytanych bajtow (takze tych pominietych przez skip). */
class DigestStream(private val inner: InputStream, val md: MessageDigest) : InputStream() {
    var count = 0L
        private set
    override fun read(): Int {
        val b = inner.read()
        if (b >= 0) { md.update(b.toByte()); count++ }
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = inner.read(b, off, len)
        if (n > 0) { md.update(b, off, n); count += n }
        return n
    }
    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buf = ByteArray(minOf(n, 1L shl 16).toInt())
        var left = n
        while (left > 0) {
            val k = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (k < 0) break
            left -= k
        }
        return n - left
    }
    override fun available() = inner.available()
    override fun close() = inner.close()
}
