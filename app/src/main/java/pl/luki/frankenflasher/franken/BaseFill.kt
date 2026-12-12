package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File

/**
 * Niepelna baza z pakietu EDL (pobieranie bez kilku kawalkow, franken_service.txt: incomplete=...).
 * Brakujace partycje logiczne bazy (my_product: konfiguracja sprzetowa dla poprawek miksu z dawca ColorOS;
 * my_*: zostaja z bazy przy dawcy AOSP, a vendor ColorOS je montuje) kopiowane z innej, pelnej bazy tego samego
 * telefonu. system/system_ext/product w miksie zawsze daje dawca - tych nie trzeba. Firmware (partycje fizyczne)
 * nigdy nie jest brane z innej wersji.
 */
object BaseFill {
    val DONOR_SIDE = setOf("system", "system_ext", "product")

    class Result(val filled: List<String>, val donorSide: List<String>, val left: List<String>)

    fun lost(base: File): List<String> = File(base, "franken_service.txt").takeIf { it.isFile }?.readLines()
        ?.firstOrNull { it.startsWith("incomplete=") }?.substringAfter('=')?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    /** Partycje nadal bez obrazu (po uzupelnieniu): baza nie nadaje sie do samodzielnego wgrania. */
    fun stillMissing(base: File): List<String> = lost(base).filter { n ->
        listOf("SYSTEM", "CRITICAL", "EXTRA", "MODEM", "BOOTLOADER").none { File(base, "$it/$n.img").isFile }
    }

    fun fill(base: File, candidates: List<File>, log: (String) -> Unit, progress: (Long, Long) -> Unit): Result? {
        val lost = lost(base)
        if (lost.isEmpty()) return null
        val full = candidates.filter { c -> c.absolutePath != base.absolutePath && lost(c).isEmpty() }
        fun source(n: String) = full.firstNotNullOfOrNull { c -> File(c, "SYSTEM/$n.img").takeIf { it.isFile && it.length() > 0 }?.let { c to it } }
        val want = lost.filter { it !in DONOR_SIDE && !File(base, "SYSTEM/$it.img").isFile }
        val total = want.sumOf { source(it)?.second?.length() ?: 0L }
        var done = 0L
        val filled = ArrayList<String>(); val left = ArrayList<String>()
        for (n in want) {
            val (c, f) = source(n) ?: run { left += n; null } ?: continue
            val dst = File(base, "SYSTEM/$n.img")
            val tmp = File(base, "SYSTEM/$n.img.tmp")
            f.inputStream().use { i -> tmp.outputStream().use { o ->
                val b = ByteArray(1 shl 20); var w = 0L
                while (true) { val r = i.read(b); if (r < 0) break; o.write(b, 0, r); w += r; progress(done + w, total) }
            } }
            if (!tmp.renameTo(dst)) { tmp.copyTo(dst, overwrite = true); tmp.delete() }
            done += f.length()
            filled += "$n (${c.name})"
        }
        val donor = lost.filter { it in DONOR_SIDE }
        if (filled.isNotEmpty()) {
            File(base, "franken_service.txt").appendText("filled=${filled.joinToString(",")}\n")
            File(base, "_NIEPELNE.txt").appendText(tr("Uzupelnione z innej bazy tego telefonu: ", "Filled from another base of this phone: ",
                "Дополнено из другой базы этого телефона: ") + filled.joinToString(", ") + "\n")
        }
        return Result(filled, donor, left)
    }
}
