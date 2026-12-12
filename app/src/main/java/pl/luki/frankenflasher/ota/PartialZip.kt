package pl.luki.frankenflasher.ota

import java.io.File
import java.nio.channels.FileChannel

/**
 * Niedokonczone pobieranie ZIP (plik .part + mapa kawalkow): ktore pliki w ZIP leza w brakujacych kawalkach.
 * Reszta jest cala (i sprawdzana sumami MD5 przy rozpakowaniu), wiec z pakietu EDL mozna wziac wszystko poza nimi.
 */
object PartialZip {
    /** Wpisy ZIP zachodzace na brakujace kawalki [missing]; null, gdy spisu ZIP nie da sie odczytac (np. sam jest w dziurze). */
    fun damaged(part: File, missing: List<Int>): List<ZipLocator.Entry>? {
        FileChannel.open(part.toPath()).use { ch ->
            val size = ch.size()
            val holes = missing.map { it * FastDownload.CHUNK to minOf(size, (it + 1) * FastDownload.CHUNK) }
            val es = try { ZipLocator.entries(ch) } catch (_: Exception) { return null }
            if (es.isEmpty()) return null
            if (holes.isEmpty()) return emptyList()
            return es.filter { e ->
                if (e.isDir) return@filter false
                // naglowek lokalny w dziurze = brak sygnatury = wpis uszkodzony
                val end = try { ZipLocator.dataOffset(ch, e) + e.comp + (if (e.flags and 8 != 0) 24 else 0) } catch (_: Exception) { return@filter true }
                holes.any { (a, b) -> e.lho < b && a < end }
            }
        }
    }
}
