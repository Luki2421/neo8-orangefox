package pl.luki.frankenflasher.franken

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Obraz Android sparse -> zwykly obraz (jak simg2img). Fragmenty DONT_CARE zostaja dziurami w pliku. */
object SparseRaw {
    private const val MAGIC = 0xED26FF3A.toInt()
    private const val RAW = 0xCAC1
    private const val FILL = 0xCAC2
    private const val DONT_CARE = 0xCAC3
    private const val CRC = 0xCAC4

    fun isSparse(f: File): Boolean = try {
        f.inputStream().use { i -> val b = ByteArray(4); i.read(b) == 4 && ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int == MAGIC }
    } catch (_: Exception) { false }

    /** Rozmiar obrazu po rozpakowaniu (z naglowka) albo -1. */
    fun rawSize(f: File): Long = try {
        f.inputStream().use { i -> val h = ByteArray(28); DataInputStream(i).readFully(h); headerRawSize(h) }
    } catch (_: Exception) { -1 }

    /** Rozmiar po rozpakowaniu z 28-bajtowego naglowka sparse albo -1 (to nie sparse). */
    fun headerRawSize(h: ByteArray): Long {
        if (h.size < 28) return -1
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        return if (b.getInt(0) != MAGIC) -1 else b.getInt(12).toLong() * (b.getInt(16).toLong() and 0xffffffffL)
    }

    /** Czy 4 bajty to poczatek obrazu sparse. */
    fun isSparseHeader(h: ByteArray) = h.size >= 4 && ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN).getInt(0) == MAGIC

    private fun skip(i: DataInputStream, n: Long) {
        var r = n
        while (r > 0) { val k = i.skip(r); if (k <= 0) { if (i.read() < 0) throw IOException("sparse: koniec pliku"); r-- } else r -= k }
    }

    fun toRaw(src: File, dst: File, progress: (Long, Long) -> Unit = { _, _ -> }) {
        src.inputStream().buffered(1 shl 20).use { toRaw(it, src.name, dst, progress) }
    }

    /** Wersja strumieniowa (np. obraz czytany prosto z ZIP); [input] zamyka wywolujacy. */
    fun toRaw(input: java.io.InputStream, name: String, dst: File, progress: (Long, Long) -> Unit = { _, _ -> }) {
        DataInputStream(input).let { inp ->
            val h = ByteArray(28); inp.readFully(h)
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            if (b.getInt(0) != MAGIC) throw IOException("$name: to nie jest obraz sparse")
            val fileHdr = b.getShort(8).toInt() and 0xffff
            val chunkHdr = b.getShort(10).toInt() and 0xffff
            val blk = b.getInt(12).toLong()
            val totalBlks = b.getInt(16).toLong() and 0xffffffffL
            val chunks = b.getInt(20).toLong() and 0xffffffffL
            if (fileHdr > 28) skip(inp, (fileHdr - 28).toLong())
            val total = blk * totalBlks
            var inPos = maxOf(28, fileHdr).toLong()     // miejsce w obrazie sparse (do komunikatow o bledach)
            RandomAccessFile(dst, "rw").use { out ->
                out.setLength(0)
                val buf = ByteArray(1 shl 20)
                var pos = 0L
                val ch = ByteArray(chunkHdr)
                for (c in 0 until chunks) {
                    val at = inPos
                    inp.readFully(ch)
                    val cb = ByteBuffer.wrap(ch).order(ByteOrder.LITTLE_ENDIAN)
                    val type = cb.getShort(0).toInt() and 0xffff
                    val len = (cb.getInt(4).toLong() and 0xffffffffL) * blk
                    val dataSz = (cb.getInt(8).toLong() and 0xffffffffL) - chunkHdr
                    inPos += chunkHdr + maxOf(0L, dataSz)
                    fun where() = " (fragment ${c + 1}/$chunks, bajt $at obrazu)"
                    when (type) {
                        RAW -> {
                            if (dataSz != len) throw IOException("sparse: zly rozmiar fragmentu RAW" + where())
                            out.seek(pos)
                            var r = len
                            while (r > 0) { val k = minOf(r, buf.size.toLong()).toInt(); inp.readFully(buf, 0, k); out.write(buf, 0, k); r -= k }
                        }
                        FILL -> {
                            val v = ByteArray(4); inp.readFully(v)
                            if (dataSz > 4) skip(inp, dataSz - 4)
                            if (v.any { it.toInt() != 0 }) {
                                for (i in buf.indices) buf[i] = v[i and 3]
                                out.seek(pos)
                                var r = len
                                while (r > 0) { val k = minOf(r, buf.size.toLong()).toInt(); out.write(buf, 0, k); r -= k }
                            }
                        }
                        DONT_CARE, CRC -> if (dataSz > 0) skip(inp, dataSz)
                        else -> throw IOException("sparse: nieznany typ fragmentu 0x${type.toString(16)}" + where())
                    }
                    if (type != CRC) pos += len
                    progress(pos, total)
                }
                out.setLength(total)
            }
        }
    }
}
