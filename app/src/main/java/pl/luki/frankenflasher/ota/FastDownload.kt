package pl.luki.frankenflasher.ota

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Pobieranie wieloma polaczeniami naraz (jak IDM / aria2): plik dzielony na kawalki po 16 MB, zapisywane na swoje
 * miejsce w pliku .part. Ukonczone kawalki sa dopisywane do pliku .part.map, wiec przerwanie (albo wygasly link)
 * nie traci pobranych danych - wznowienie pobiera tylko brakujace kawalki.
 *
 * Kazde polaczenie pobiera ciagly zakres wielu kawalkow JEDNYM zapytaniem (a nie zapytanie na kazde 16 MB), a gdy
 * skonczy, przejmuje polowe najwiekszego pozostalego zakresu innego polaczenia. Malo zapytan = serwery z limitem
 * zapytan nie blokuja.
 *
 * Odmowa serwera w trakcie (403/404/410/429/503) przy linku, ktory juz dawal dane, to zwykle chwilowy limit
 * (zapytan, polaczen albo transferu), a nie wygasniecie: czekanie (rosnace, dopasowane do serwera, Retry-After),
 * mniej polaczen, gdy limit dotyczy liczby polaczen, i dalej to samo - bez udzialu uzytkownika. Podpisany link
 * z downloadCheck jest najpierw odswiezany. Blad dopiero po [STALL_MS] bez zadnego postepu.
 */
object FastDownload {
    const val CHUNK = 16L shl 20
    const val THREADS = 8
    /** Serwery w Chinach: duze opoznienie i gubione pakiety z Europy - jedno polaczenie ~0.45 MB/s, wiec wiecej polaczen. */
    const val THREADS_CN = 16
    /** Bez zadnego postepu tak dlugo (mimo ponawiania) - koniec z bledem. */
    const val STALL_MS = 10 * 60_000L
    const val MAX_REFRESH = 30

    /** Skala czasu oczekiwania (testy na komputerze: < 1). */
    @Volatile internal var timeScale = 1.0

    private val CN_HOST = Regex("""(^|[.-])cn([.-]|$)""")
    /** Kody chwilowej odmowy albo wygaslego linku. */
    private val REFUSED = setOf(403, 404, 410, 429, 503, 509)

    fun isChinaHost(url: String): Boolean = try {
        val h = java.net.URL(url).host.lowercase()
        h.endsWith("allawntech.com") || CN_HOST.containsMatchIn(h)
    } catch (_: Exception) { false }

    /** Liczba polaczen dla pakietu: 16 dla serwerow CN, 8 dla pozostalych. */
    fun threadsFor(vararg urls: String): Int = if (urls.any { isChinaHost(it) }) THREADS_CN else THREADS

    fun mapFile(part: File) = File(part.path + ".map")

    /** Ile bajtow juz pobrano (z mapy kawalkow albo z dlugosci starego pliku pobieranego jednym polaczeniem). */
    fun downloadedBytes(part: File, size: Long = -1): Long {
        val map = mapFile(part)
        if (!map.isFile) return if (part.isFile) part.length() else 0L
        val total = if (size > 0) size else part.length()
        return readMap(map).sumOf { i -> minOf(CHUNK, total - i * CHUNK).coerceAtLeast(0) }
    }

    /** Brakujace kawalki niedokonczonego pobierania [part] (wg mapy) albo null, gdy mapy nie ma. */
    fun missingChunks(part: File, size: Long): List<Int>? {
        val map = mapFile(part)
        if (!map.isFile || size <= 0) return null
        val have = readMap(map)
        return (0 until ((size + CHUNK - 1) / CHUNK).toInt()).filter { it !in have }
    }

    private fun readMap(map: File): Set<Int> =
        try { map.readLines().mapNotNull { it.trim().toIntOrNull() }.toSet() } catch (_: Exception) { emptySet() }

    private fun now() = System.currentTimeMillis()

    private fun open(url: String, from: Long, to: Long?): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 60000
        c.setRequestProperty("Range", "bytes=$from-${to ?: ""}")
        c.setRequestProperty("Accept-Encoding", "identity")
        return c
    }

    private fun host(url: String) = try { URL(url).host } catch (_: Exception) { "?" }

    /** Co serwer napisal przy odmowie: kod, naglowek Server, poczatek tresci (do logu - rozpoznanie limitu). */
    private fun describeRefusal(code: Int, c: HttpURLConnection): String {
        val server = c.getHeaderField("Server")?.take(40)
        val body = try {
            c.errorStream?.use { s ->
                val b = ByteArray(400); var n = 0
                while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }
                String(b, 0, n, Charsets.UTF_8)
            }?.replace(Regex("<[^>]*>"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
        } catch (_: Exception) { null }
        return "HTTP $code" + (server?.let { ", Server: $it" } ?: "") + (if (!body.isNullOrEmpty()) ", \"$body\"" else "")
    }

    private fun retryAfter(c: HttpURLConnection): Long? = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it in 0..3600 }

    private class Expired(msg: String) : IOException(msg)

    /** Te same czesci pliku ciagle odmawiane (AccessDenied), reszta pobrana - link nie daje juz do nich dostepu. */
    private class Stuck(val why: String) : IOException(why)

    /** Odmowa dostepu z magazynu (S3/OSS: AccessDenied, wygasly podpis), a nie limit zapytan. */
    private fun isDenied(why: String) = Regex("AccessDenied|Access Denied|SignatureDoesNotMatch|Request has expired|expired|InvalidAccessKeyId", RegexOption.IGNORE_CASE).containsMatchIn(why)

    /** Czy serwer oddaje fragmenty (206 na Range). Chwilowa odmowa: kilka prob z przerwa, potem nowy adres. */
    private fun probe(link: Link, cancel: () -> Boolean): Boolean {
        var tries = 0
        var errs = 0
        while (true) {
            val url = link.url
            val c = open(url, 0, 0)
            val code: Int
            var why = ""
            var wait: Long? = null
            try {
                code = try { c.responseCode } catch (e: IOException) {
                    if (++errs >= 3) throw e
                    sleep(3000L * errs, cancel); continue
                }
                if (code == 206) return true
                if (code in 200..299) return false
                if (code in REFUSED) { why = describeRefusal(code, c); wait = retryAfter(c) }
            } finally { c.disconnect() }
            if (code !in REFUSED) throw IOException(tr("Pobieranie: HTTP $code", "Download: HTTP $code", "Скачивание: HTTP $code"))
            tries++
            if (tries == 1) link.log(tr("Serwer odmowil ($why) - ponawiam", "Server refused ($why) - retrying", "Сервер отказал ($why) - повторяю"))
            if (tries >= 4) {
                if (link.renewOrSame(url) != url && tries < 6) continue
                throw Expired(tr("Pobieranie: $why - link wygasl albo serwer blokuje, Szukaj albo Wczytaj link ponownie",
                    "Download: $why - link expired or blocked by the server, Search or Load link again",
                    "Скачивание: $why - ссылка устарела или сервер блокирует, выполните поиск или загрузите ссылку заново"))
            }
            sleep(((wait ?: 0) * 1000).coerceAtLeast(5000L shl (tries - 1)), cancel)
        }
    }

    /** Czekanie [ms] w skali [timeScale]. */
    private fun sleep(ms: Long, cancel: () -> Boolean, check: (() -> Unit)? = null) = pause((ms * timeScale).toLong(), cancel, check)

    /** Czekanie [realMs] (juz w skali), z przerwaniem przez [cancel] i [check]. */
    private fun pause(realMs: Long, cancel: () -> Boolean, check: (() -> Unit)? = null) {
        val end = now() + realMs
        while (now() < end) {
            if (cancel()) throw InterruptedException()
            check?.invoke()
            Thread.sleep(minOf(250L, (end - now()).coerceAtLeast(1)))
        }
    }

    /**
     * Pobiera [url] do [part] (dokladnie [size] bajtow). Zwraca false, gdy serwer nie obsluguje Range
     * (nic nie zostalo zmienione - wtedy pobieranie jednym polaczeniem). [cancel] przerywa wyjatkiem
     * InterruptedException; pobrane kawalki zostaja.
     * [refresh] - nowy adres, gdy podpisany link wygasnie w trakcie (serwery OPlus: ~10 min).
     */
    fun run(url: String, part: File, size: Long, threads: Int, cancel: () -> Boolean,
            log: (String) -> Unit, progress: (Long, Long) -> Unit, refresh: ((Int) -> String)? = null): Boolean {
        require(size > 0)
        val link = Link(url, refresh, log)
        val ranged = try { probe(link, cancel) } catch (e: InterruptedException) {
            throw InterruptedException(tr("Pobieranie przerwane", "Download stopped", "Загрузка остановлена"))
        }
        if (!ranged) return false
        val n = ((size + CHUNK - 1) / CHUNK).toInt()
        val map = mapFile(part)
        val done = BooleanArray(n)
        if (map.isFile) {
            for (i in readMap(map)) if (i in 0 until n) done[i] = true
        } else if (part.isFile && part.length() in 1 until size) {
            // stare pobieranie jednym polaczeniem: ciagly poczatek pliku jest gotowy
            for (i in 0 until (part.length() / CHUNK).toInt()) done[i] = true
        } else if (part.isFile) part.delete()
        part.parentFile?.mkdirs()
        // Mapa powstaje przed powiekszeniem pliku: plik pelnej dlugosci bez mapy znaczy "pobrane".
        map.writeText((0 until n).filter { done[it] }.joinToString("") { "$it\n" })
        java.io.RandomAccessFile(part, "rw").use { if (it.length() != size) it.setLength(size) }

        val pending = (0 until n).filter { !done[it] }
        if (pending.isEmpty()) { map.delete(); return true }
        val job = Job(link, size, minOf(threads, pending.size).coerceAtLeast(1), cancel, progress)
        job.spans.init(pending, job.workers)
        val cn = if (threads >= THREADS_CN) tr(" (serwer w Chinach)", " (server in China)", " (сервер в Китае)") else ""
        log(tr("Pobieranie: ${job.workers} polaczen$cn, ${pending.size} z $n kawalkow po ${CHUNK shr 20} MB, serwer ${host(link.url)}",
            "Downloading: ${job.workers} connections$cn, ${pending.size} of $n chunks of ${CHUNK shr 20} MB, server ${host(link.url)}",
            "Скачивание: соединений ${job.workers}$cn, ${pending.size} из $n частей по ${CHUNK shr 20} МБ, сервер ${host(link.url)}"))
        val startBytes = downloadedBytes(part, size)
        job.got.set(startBytes); job.lastReport.set(startBytes)
        progress(startBytes, size)
        val t0 = now()
        FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { ch ->
            FileOutputStream(map, true).use { mapOut ->
                val pool = (0 until job.workers).map {
                    Thread {
                        val buf = ByteArray(256 shl 10)
                        try {
                            while (job.failed.get() == null && !cancel()) {
                                val s = job.spans.take() ?: break
                                job.download(s, ch, mapOut, buf)
                            }
                        } catch (e: InterruptedException) {
                            // przerwane przez uzytkownika
                        } catch (e: Throwable) { job.failed.compareAndSet(null, e) }
                    }.apply { name = "dl-$it"; start() }
                }
                pool.forEach { it.join() }
            }
            ch.force(false)
        }
        job.failed.get()?.let { e ->
            if (e is Stuck) {
                val left = (0 until n).count { it !in readMap(map) }
                val mb = (0 until n).filter { it !in readMap(map) }.sumOf { minOf(CHUNK, size - it * CHUNK) } shr 20
                val exp = link.expiredNote().isNotEmpty()
                throw IOException(tr("serwer nie oddaje $left z $n kawalkow ($mb MB): ${e.why}${link.expiredNote()}. Za kazdym razem odmawia tych samych czesci pliku, wiec ponawianie nic nie da. " +
                        (if (exp) "Wczytaj NOWY link do tego samego pliku i nacisnij Pobierz - dociagnie tylko brakujace kawalki. "
                        else "Sprobuj pozniej albo z innego zrodla tego samego pliku - Pobierz dociagnie tylko brakujace kawalki. ") +
                        "Nie usuwaj niedokonczonego pobierania",
                    "the server won't serve $left of $n chunks ($mb MB): ${e.why}${link.expiredNote()}. It refuses the same parts of the file every time, so retrying won't help. " +
                        (if (exp) "Load a NEW link to the same file and tap Download - it fetches only the missing chunks. "
                        else "Try later or another source of the same file - Download fetches only the missing chunks. ") +
                        "Don't delete the unfinished download",
                    "сервер не отдаёт $left из $n частей ($mb МБ): ${e.why}${link.expiredNote()}. Он каждый раз отказывает в одних и тех же частях файла, повторы не помогут. " +
                        (if (exp) "Загрузите НОВУЮ ссылку на тот же файл и нажмите «Скачать» - докачаются только недостающие части. "
                        else "Попробуйте позже или другой источник того же файла - «Скачать» докачает только недостающие части. ") +
                        "Не удаляйте незавершённую загрузку"))
            }
            throw e
        }
        val have = job.got.get()
        val secs = ((now() - t0) / 1000.0).coerceAtLeast(0.001)
        log(tr("Srednio %.1f MB/s".format((have - startBytes) / secs / (1 shl 20)), "Average %.1f MB/s".format((have - startBytes) / secs / (1 shl 20)), "В среднем %.1f МБ/с".format((have - startBytes) / secs / (1 shl 20))) +
            (if (job.refusals > 0) tr(", odmow serwera: ${job.refusals}", ", server refusals: ${job.refusals}", ", отказов сервера: ${job.refusals}") else ""))
        if (cancel()) throw InterruptedException(tr("Pobieranie przerwane - pobrano ${have / (1 shl 20)} z ${size / (1 shl 20)} MB, Pobierz wznowi brakujace kawalki",
            "Download stopped - ${have / (1 shl 20)} of ${size / (1 shl 20)} MB, Download resumes the missing chunks",
            "Загрузка остановлена - ${have / (1 shl 20)} из ${size / (1 shl 20)} МБ, «Скачать» докачает недостающие части"))
        val missing = (0 until n).toSet() - readMap(map)
        if (missing.isNotEmpty()) throw IOException(tr("Brakuje ${missing.size} kawalkow - nacisnij Pobierz, aby dokonczyc",
            "${missing.size} chunks missing - tap Download to finish",
            "${missing.size} частей не хватает - нажмите «Скачать», чтобы закончить"))
        map.delete()
        progress(size, size)
        return true
    }

    /** Wspolny dla watkow adres; odswiezany raz na wygasniecie. */
    private class Link(@Volatile var url: String, val refresh: ((Int) -> String)?, val log: (String) -> Unit) {
        /** Waznosc z parametrow podpisanego linku (Expires, X-Amz-Expires...) albo null. */
        @Volatile var expires: Long? = LinkExpiry.of(url)
        /** ", link wygasl o 12:05 (...)" - do komunikatow, gdy wiadomo, ze wygasl. */
        fun expiredNote(): String = expires?.takeIf { it < now() }?.let { ", link " + LinkExpiry.describe(it) } ?: ""
        var count = 0
        private var lastSame = 0L
        private var errors = 0
        /** Ten adres dal juz dane w tym pobieraniu - odmowa to raczej limit serwera niz wygasniecie. */
        @Volatile var worked = false

        /**
         * Nowy adres po odmowie [failed]; ten sam, gdy nie ma jak odswiezyc albo serwer daje ten sam (wtedy czekanie
         * i ponowienie - limit serwera). Wyjatek tylko, gdy odswiezanie dwa razy pod rzad sie wywala.
         */
        @Synchronized fun renewOrSame(failed: String): String {
            if (url != failed) return url
            if (refresh == null || count >= MAX_REFRESH || now() - lastSame < 60_000 * timeScale) return failed
            count++
            log(tr("Odmowa serwera - pobieram nowy adres ($count)...", "Server refused - getting a new URL ($count)...", "Отказ сервера - получаю новый URL ($count)..."))
            val fresh = try { refresh.invoke(count).also { errors = 0 } } catch (e: Exception) {
                if (++errors >= 2) throw Expired(tr("link wygasl i nie udalo sie go odswiezyc (${e.message}) - Szukaj albo Wczytaj link ponownie, Pobierz wznowi",
                    "link expired and could not be refreshed (${e.message}) - Search or Load link again, Download resumes",
                    "ссылка устарела и не удалось её обновить (${e.message}) - выполните поиск или загрузите ссылку заново, «Скачать» продолжит"))
                log(tr("  nie udalo sie (${e.message}) - czekam i ponawiam", "  failed (${e.message}) - waiting and retrying", "  не удалось (${e.message}) - жду и повторяю"))
                lastSame = now()
                return failed
            }
            if (fresh == failed) {
                lastSame = now()
                log(tr("  nowego adresu brak (ten sam link) - czekam i ponawiam",
                    "  no new URL (same link) - waiting and retrying",
                    "  нового адреса нет (та же ссылка) - жду и повторяю"))
                return failed
            }
            url = fresh
            expires = LinkExpiry.of(fresh)
            worked = false
            return fresh
        }
    }

    /** Ciagly zakres kawalkow [next, end); next = kawalek pobierany teraz przez wlasciciela. Pola pod blokada [Spans]. */
    private class Span(var next: Int, var end: Int)

    private class Spans {
        private val queue = ArrayDeque<Span>()
        private val active = ArrayList<Span>()

        /** Ciagi brakujacych kawalkow, podzielone tak, by kazde polaczenie dostalo swoj. */
        @Synchronized fun init(pending: List<Int>, workers: Int) {
            val per = ((pending.size + workers - 1) / workers).coerceAtLeast(1)
            var i = 0
            while (i < pending.size) {
                var j = i
                while (j + 1 < pending.size && pending[j + 1] == pending[j] + 1 && j + 1 - i < per) j++
                queue += Span(pending[i], pending[j] + 1)
                i = j + 1
            }
        }

        /** Nastepny zakres z kolejki albo polowa najwiekszego pozostalego (bez kawalka, ktory wlasciciel pobiera). */
        @Synchronized fun take(): Span? {
            queue.removeFirstOrNull()?.let { active += it; return it }
            val v = active.maxByOrNull { it.end - it.next } ?: return null
            val rest = v.end - v.next - 1
            if (rest < 1) return null
            val mid = v.next + 1 + rest / 2
            val s = Span(mid, v.end)
            v.end = mid
            active += s
            return s
        }

        @Synchronized fun next(s: Span) = s.next
        @Synchronized fun end(s: Span) = s.end

        /** Kawalek s.next gotowy; true = ten sam strumien pobiera dalej. */
        @Synchronized fun advance(s: Span): Boolean {
            s.next++
            if (s.next < s.end) return true
            active.remove(s)
            return false
        }
    }

    /**
     * Czekanie po odmowie, wspolne dla watkow (jedna odmowa wielu polaczen naraz = jedno zdarzenie): 5, 10, 20, 40,
     * 60 s; gdy poprzednie czekanie wystarczylo, nastepne jest takie samo (dopasowanie do okna limitu serwera).
     */
    private class Backoff {
        private var level = 0
        private var until = 0L
        private var okAfter = false
        private var okSince = 0L

        /** Zwraca (ile czekac, czy to nowe zdarzenie). */
        @Synchronized fun hit(retryAfterSec: Long?): Pair<Long, Boolean> {
            val t = now()
            if (t < until) return (until - t) to false
            level = when {
                !okAfter -> minOf(level + 1, 5)
                t - okSince > 60_000 * timeScale -> maxOf(1, level - 1)
                else -> maxOf(1, level)
            }
            okAfter = false
            val base = retryAfterSec?.let { (it * 1000).coerceIn(1000, 300_000) } ?: minOf(60_000L, 2500L shl level)
            val ms = ((base + (Math.random() * 1500).toLong()) * timeScale).toLong()
            until = t + ms
            return ms to true
        }

        @Synchronized fun success() {
            val t = now()
            if (t >= until && !okAfter) { okAfter = true; okSince = t }
        }
    }

    /**
     * Limit polaczen: odmowa, gdy inne polaczenia w tej chwili pobieraja, znaczy limit liczby polaczen - wtedy tyle,
     * ile ich dziala; po dluzszym czasie bez odmow +1. Odmowa wszystkich naraz (limit transferu/czasu) nie zmniejsza.
     */
    private class Gate(val max: Int) {
        private val lock = Object()
        @Volatile var limit = max
        private var active = 0
        @Volatile var streaming = 0
        private var lastCut = 0L
        private var lastRaise = 0L

        fun acquire(check: () -> Unit) {
            synchronized(lock) {
                while (active >= limit) { check(); lock.wait(250) }
                active++
            }
        }

        fun release() = synchronized(lock) { active--; lock.notifyAll() }
        fun streamStart() = synchronized(lock) { streaming++ }
        fun streamEnd() = synchronized(lock) { streaming-- }

        /**
         * Po odczekaniu odmowy: jesli w tym czasie inne polaczenia dalej pobieraja, serwer ogranicza liczbe polaczen -
         * limit = tyle, ile ich dziala. Zwraca nowy limit albo null, gdy bez zmian.
         */
        fun afterRefusal(progressed: Boolean): Int? = synchronized(lock) {
            if (progressed && streaming in 1 until limit) { limit = streaming; lastCut = now(); limit } else null
        }

        fun ok() = synchronized(lock) {
            val t = now()
            if (limit < max && t - lastCut > 90_000 * timeScale && t - lastRaise > 30_000 * timeScale) { limit++; lastRaise = t; lock.notifyAll() }
        }
    }

    private class Job(val link: Link, val size: Long, val workers: Int, val cancel: () -> Boolean, val progress: (Long, Long) -> Unit) {
        val spans = Spans()
        val gate = Gate(workers)
        val backoff = Backoff()
        val got = AtomicLong(0)
        val lastReport = AtomicLong(0)
        val lastProgress = AtomicLong(now())
        val failed = AtomicReference<Throwable>()
        @Volatile var refusals = 0
        @Volatile var lastWhy = ""

        private fun report() {
            val g = got.get(); val l = lastReport.get()
            if (g - l >= (2 shl 20) && lastReport.compareAndSet(l, g)) progress(g, size)
        }

        /** Przerwanie (uzytkownik, blad innego watku) albo za dlugo bez postepu. */
        fun check() {
            if (cancel()) throw InterruptedException()
            failed.get()?.let { throw InterruptedException() }
            if (now() - lastProgress.get() > STALL_MS * timeScale) throw IOException(tr(
                "serwer od ${STALL_MS / 60_000} min nie oddaje danych (ostatnio: $lastWhy) - sprobuj pozniej albo Szukaj/Wczytaj link ponownie, Pobierz wznowi",
                "the server has sent no data for ${STALL_MS / 60_000} min (last: $lastWhy) - try later or Search/Load link again, Download resumes",
                "сервер не отдаёт данные ${STALL_MS / 60_000} мин (последнее: $lastWhy) - попробуйте позже или выполните поиск/загрузите ссылку заново, «Скачать» продолжит"))
        }

        /** Pobiera zakres [s] jednym zapytaniem (ponawianym od miejsca przerwania), az do jego - byc moze skroconego - konca. */
        fun download(s: Span, ch: FileChannel, mapOut: FileOutputStream, buf: ByteArray) {
            var pos = spans.next(s) * CHUNK
            var errs = 0
            var refusedInRow = 0
            while (true) {
                check()
                val endByte = minOf(size, spans.end(s) * CHUNK)
                if (pos >= endByte) return
                gate.acquire(::check)
                val url = link.url
                var refused = 0
                var why = ""
                var ra: Long? = null
                var streamed = false
                var c: HttpURLConnection? = null
                try {
                    c = open(url, pos, endByte - 1)
                    val code = c.responseCode
                    if (code in REFUSED) { refused = code; why = describeRefusal(code, c); ra = retryAfter(c) }
                    else {
                        if (code != 206) throw IOException(tr("HTTP $code przy kawalku ${pos / CHUNK}", "HTTP $code for chunk ${pos / CHUNK}", "HTTP $code для части ${pos / CHUNK}") +
                            (if (code == 200) tr(" (serwer przestal obslugiwac fragmenty)", " (server stopped serving ranges)", " (сервер перестал отдавать диапазоны)") else ""))
                        val cr = c.getHeaderField("Content-Range")
                        if (cr != null && !cr.startsWith("bytes $pos-")) throw IOException("Content-Range: $cr")
                        gate.streamStart(); streamed = true
                        var first = true
                        c.inputStream.use { ins ->
                            while (true) {
                                if (cancel()) throw InterruptedException()
                                val chunkEnd = minOf(size, (pos / CHUNK + 1) * CHUNK)
                                val r = ins.read(buf, 0, minOf(buf.size.toLong(), chunkEnd - pos).toInt())
                                if (r < 0) break
                                val bb = ByteBuffer.wrap(buf, 0, r)
                                var at = pos
                                while (bb.hasRemaining()) at += ch.write(bb, at)
                                pos += r
                                got.addAndGet(r.toLong())
                                lastProgress.set(now())
                                link.worked = true
                                errs = 0; refusedInRow = 0
                                if (first) { first = false; backoff.success() }   // serwer znow daje dane - czekanie wystarczylo
                                report()
                                if (pos == chunkEnd) {
                                    val i = ((chunkEnd - 1) / CHUNK).toInt()
                                    synchronized(mapOut) { mapOut.write("$i\n".toByteArray()); mapOut.flush() }
                                    gate.ok()
                                    if (!spans.advance(s)) return
                                    if (pos >= endByte) break
                                }
                            }
                        }
                        if (pos < endByte) throw IOException(tr("Polaczenie zerwane", "Connection dropped", "Соединение прервано"))
                    }
                } catch (e: IOException) {
                    if (e is Expired) throw e
                    // Serwer CDN z adresu przestal istniec w DNS - po jednej nieudanej probie nowy adres (downloadCheck daje inny serwer).
                    if (e is java.net.UnknownHostException && errs >= 1 && link.refresh != null) link.renewOrSame(url)
                    errs++
                    lastWhy = e.message ?: e.toString()
                    if (errs >= 8 && !link.worked) throw e
                    sleep(minOf(30_000L, 1000L shl minOf(errs - 1, 5)), cancel, ::check)
                    continue
                } finally {
                    if (streamed) gate.streamEnd()
                    c?.disconnect()
                    gate.release()
                }
                if (refused != 0) handleRefusal(refused, why, ra, url, ++refusedInRow, (pos / CHUNK).toInt())
            }
        }

        private fun handleRefusal(code: Int, why: String, retryAfter: Long?, url: String, inRow: Int, chunk: Int) {
            refusals++
            lastWhy = why
            val denied = isDenied(why)
            // podpisany link (downloadCheck) mogl naprawde wygasnac - nowy adres i od razu dalej
            if (code == 403 || code == 404 || code == 410) {
                if (link.renewOrSame(url) != url) return
            }
            // adres jeszcze nic nie dal w tym pobieraniu i ciagle odmowa - wygasl
            if (!link.worked && inRow >= 4) throw Expired(tr("$why - link wygasl albo serwer blokuje, Szukaj albo Wczytaj link ponownie, Pobierz wznowi",
                "$why - link expired or blocked by the server, Search or Load link again, Download resumes",
                "$why - ссылка устарела или сервер блокирует, выполните поиск или загрузите ссылку заново, «Скачать» продолжит"))
            // ten sam kawalek ciagle odmawiany "brak dostepu", a od 2 min nikt nic nie pobral - wszystko, co sie dalo, jest;
            // dalsze czekanie nic nie da (wygasly link + pamiec podreczna serwera)
            if ((denied || link.expiredNote().isNotEmpty()) && inRow >= 3 && now() - lastProgress.get() > 120_000 * timeScale) throw Stuck(why)
            val (ms, fresh) = backoff.hit(retryAfter)
            val secs = ((ms / timeScale).toLong() + 999) / 1000
            if (fresh) link.log(if (denied) tr("Serwer odmawia dostepu do kawalka #$chunk ($why${link.expiredNote()}) - czekam $secs s i ponawiam",
                    "Server denies access to chunk #$chunk ($why${link.expiredNote()}) - waiting $secs s and retrying",
                    "Сервер запрещает доступ к части #$chunk ($why${link.expiredNote()}) - жду $secs с и повторяю")
                else tr("Serwer ogranicza pobieranie (kawalek #$chunk, $why) - czekam $secs s i pobieram dalej",
                    "Server is throttling (chunk #$chunk, $why) - waiting $secs s and continuing",
                    "Сервер ограничивает скачивание (часть #$chunk, $why) - жду $secs с и продолжаю"))
            val before = got.get()
            pause(ms, cancel, ::check)
            // drugi raz pod rzad odmowa, a inne polaczenia w tym czasie pobieraja - limit liczby polaczen (nie przy "brak dostepu")
            gate.afterRefusal(!denied && inRow >= 2 && got.get() > before)?.let { l ->
                link.log(tr("  serwer ogranicza liczbe polaczen - pobieram $l polaczeniami (z $workers)",
                    "  server limits connections - downloading with $l connections (of $workers)",
                    "  сервер ограничивает число соединений - качаю $l соединениями (из $workers)"))
            }
        }
    }
}
