package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Natywne erofs-utils (budowane w CI ze zrodel) - na telefonie jako lib*.so w nativeLibraryDir. */
class ErofsTools(
    val mkfs: File, val fsck: File, val dump: File, private val log: (String) -> Unit,
    /** secilc (libsepol, budowany w CI) - kompilacja polityki SELinux jak init; systemowy jest dla aplikacji zablokowany. */
    val secilc: File? = null,
) {

    fun available() = mkfs.canExecute() && fsck.canExecute()

    /** Uruchamia narzedzie, przekazuje wyjscie do logu (max [maxLines] linii), zwraca kod wyjscia. */
    fun run(vararg args: String, maxLines: Int = 40): Int {
        val p = ProcessBuilder(*args).redirectErrorStream(true).start()
        var n = 0
        p.inputStream.bufferedReader().forEachLine { if (n++ < maxLines) log("  $it") }
        if (n > maxLines) log("  ... (${n - maxLines} linii pominieto)")
        return p.waitFor()
    }

    /** Wypakowuje obraz EROFS do katalogu (bez wlascicieli - aplikacja nie jest rootem). */
    fun extract(img: File, out: File): Int {
        out.deleteRecursively()
        out.mkdirs()
        return run(fsck.path, "--extract=${out.path}", "--no-preserve", "--force", "--overwrite", img.path)
    }

    fun extractOrThrow(img: File, out: File) {
        val rc = extract(img, out)
        if (rc != 0) throw IOException("fsck.erofs --extract ${img.name}: kod $rc")
    }

    /** Zawartosc jednego pliku z obrazu (dump.erofs --cat) - bez wypakowania calego obrazu. */
    fun cat(img: File, path: String): ByteArray {
        val p = ProcessBuilder(dump.path, "--cat", "--path=/" + path.trimStart('/'), img.path)
            .redirectError(File("/dev/null")).start()
        // straznik: zawieszony dump.erofs nie moze zatrzymac budowy na zawsze
        val timedOut = AtomicBoolean(false)
        val guard = Thread {
            try { Thread.sleep(CAT_TIMEOUT_MS); timedOut.set(true); p.destroyForcibly() } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        try {
            val out = p.inputStream.readBytes()
            val rc = p.waitFor()
            if (timedOut.get()) {
                val sec = CAT_TIMEOUT_MS / 1000
                log(tr("dump.erofs --cat $path (${img.name}): brak odpowiedzi po $sec s - przerwany", "dump.erofs --cat $path (${img.name}): no response after $sec s - killed", "dump.erofs --cat $path (${img.name}): нет ответа за $sec с - прерван"))
                throw IOException("dump.erofs --cat $path: timeout")
            }
            if (rc != 0) throw IOException("dump.erofs --cat $path: kod $rc")
            return out
        } finally { guard.interrupt() }
    }

    companion object {
        const val CAT_TIMEOUT_MS = 180_000L
    }

    /** Nazwa pakietu APK z obrazu: strumien dump.erofs --cat czytany tylko do AndroidManifest.xml. */
    fun apkPackage(img: File, path: String): String? {
        val p = ProcessBuilder(dump.path, "--cat", "--path=/" + path.trimStart('/'), img.path)
            .redirectError(File("/dev/null")).start()
        return try { ApkPackage.fromApkStream(p.inputStream.buffered(1 shl 16)) } finally { p.destroy(); try { p.waitFor() } catch (_: Exception) {} }
    }

    /** Jeden plik z obrazu prosto do pliku [out] (dump.erofs --cat, bez trzymania w pamieci); true = kod 0. */
    fun catTo(img: File, path: String, out: File): Boolean {
        val p = ProcessBuilder(dump.path, "--cat", "--path=/" + path.trimStart('/'), img.path)
            .redirectError(File("/dev/null")).redirectOutput(out).start()
        val guard = Thread {
            try { Thread.sleep(3 * CAT_TIMEOUT_MS); p.destroyForcibly() } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        return try { p.waitFor() == 0 } finally { guard.interrupt() }
    }

    /** fsck obrazu: 0 = OK. */
    fun check(img: File): Int = run(fsck.path, img.path)
}
