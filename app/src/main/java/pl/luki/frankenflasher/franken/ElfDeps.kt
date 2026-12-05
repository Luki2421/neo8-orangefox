package pl.luki.frankenflasher.franken

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Zaleznosci (DT_NEEDED) bibliotek i programow ELF64 little-endian (arm64) - do przenoszenia blobow z vendora dawcy. */
internal object ElfDeps {

    fun needed(b: ByteArray): List<String> = try {
        if (b.size < 64 || b[0] != 0x7F.toByte() || b[1] != 'E'.code.toByte() || b[2] != 'L'.code.toByte() || b[3] != 'F'.code.toByte() ||
            b[4].toInt() != 2 || b[5].toInt() != 1) emptyList()
        else fromSections(b) ?: fromSegments(b) ?: emptyList()
    } catch (_: Exception) { emptyList() }

    private fun str(b: ByteArray, off: Long): String? {
        if (off < 0 || off >= b.size) return null
        var e = off.toInt()
        while (e < b.size && b[e] != 0.toByte()) e++
        return String(b, off.toInt(), e - off.toInt(), Charsets.UTF_8)
    }

    /** Przesuniecia nazw DT_NEEDED w tablicy napisow. */
    private fun dyn(bb: ByteBuffer, off: Long, size: Long): List<Long> {
        val needed = ArrayList<Long>()
        var p = off
        while (p + 16 <= off + size && p + 16 <= bb.limit()) {
            val tag = bb.getLong(p.toInt()); val v = bb.getLong(p.toInt() + 8)
            if (tag == 0L) break
            if (tag == 1L) needed += v
            p += 16
        }
        return needed
    }

    /** .dynamic + .dynstr z naglowkow sekcji (zwykle zostaja po strip). */
    private fun fromSections(b: ByteArray): List<String>? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val shoff = bb.getLong(0x28)
        val shent = bb.getShort(0x3A).toInt() and 0xFFFF
        val shnum = bb.getShort(0x3C).toInt() and 0xFFFF
        if (shoff <= 0 || shnum == 0 || shent < 64 || shoff + shnum.toLong() * shent > b.size) return null
        for (i in 0 until shnum) {
            val o = (shoff + i.toLong() * shent).toInt()
            if (bb.getInt(o + 4) != 6) continue          // SHT_DYNAMIC
            val dOff = bb.getLong(o + 0x18); val dSize = bb.getLong(o + 0x20)
            val link = bb.getInt(o + 0x28)
            if (link <= 0 || link >= shnum) return null
            val strOff = bb.getLong((shoff + link.toLong() * shent).toInt() + 0x18)
            val idx = dyn(bb, dOff, dSize)
            return idx.mapNotNull { str(b, strOff + it) }
        }
        return null
    }

    /** PT_DYNAMIC + DT_STRTAB (adres -> przesuniecie przez PT_LOAD), gdy brak naglowkow sekcji. */
    private fun fromSegments(b: ByteArray): List<String>? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = bb.getLong(0x20)
        val phent = bb.getShort(0x36).toInt() and 0xFFFF
        val phnum = bb.getShort(0x38).toInt() and 0xFFFF
        if (phoff <= 0 || phnum == 0 || phoff + phnum.toLong() * phent > b.size) return null
        val loads = ArrayList<Triple<Long, Long, Long>>()   // vaddr, offset, filesz
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val o = (phoff + i.toLong() * phent).toInt()
            val type = bb.getInt(o)
            val off = bb.getLong(o + 8); val vaddr = bb.getLong(o + 0x10); val filesz = bb.getLong(o + 0x20)
            if (type == 1) loads += Triple(vaddr, off, filesz)
            if (type == 2) { dynOff = off; dynSize = filesz }
        }
        if (dynOff < 0) return null
        var strVaddr: Long? = null
        val idx = ArrayList<Long>()
        var p = dynOff
        while (p + 16 <= dynOff + dynSize && p + 16 <= b.size) {
            val tag = bb.getLong(p.toInt()); val v = bb.getLong(p.toInt() + 8)
            if (tag == 0L) break
            if (tag == 1L) idx += v
            if (tag == 5L) strVaddr = v
            p += 16
        }
        val sv = strVaddr ?: return null
        val seg = loads.firstOrNull { sv >= it.first && sv < it.first + it.third } ?: return null
        val strOff = sv - seg.first + seg.second
        return idx.mapNotNull { str(b, strOff + it) }
    }
}
