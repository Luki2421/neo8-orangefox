package pl.luki.frankenflasher.ota

import pl.luki.frankenflasher.tr
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * OTA z wklejonego linku (jak w OMT): bezposredni link do ZIP albo link downloadCheck z serwerow OPlus.
 * W pakiecie zostaje oryginalny link (downloadCheck): podpisany adres pliku wygasa po ~10 min,
 * a downloadCheck daje nowy - Pobierz rozwija go od nowa i odswieza w trakcie pobierania.
 * Wersja, Android i data sa czytane z META-INF/com/android/metadata zapytaniami Range (kilkadziesiat KB),
 * bez pobierania calosci. Wynik ma postac [OplusOta.Result], wiec dzialaja zwykle Pobierz
 * i Pobierz wybrane partycje.
 */
object OtaLink {
    private val URL_RE = Regex("""https?://[^\s"'<>]+""")

    /** Pierwszy link http(s) z wklejonego tekstu (np. z opisem albo w cudzyslowie). */
    fun extract(text: String): String? = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', ']', ';')

    /** [expires] - waznosc podpisanego linku z jego parametrow (ms od epoki) albo null. */
    class Loaded(val result: OplusOta.Result, val ranged: Boolean, val warnings: List<String>, val expires: Long? = null)

    fun load(text: String, log: (String) -> Unit): Loaded {
        val link = extract(text) ?: throw IllegalArgumentException(tr("Brak linku http(s) w wklejonym tekscie", "No http(s) link in the pasted text", "В вставленном тексте нет ссылки http(s)"))
        val url = OplusOta(log).resolve(link)
        if (url != link) log(tr("downloadCheck -> adres pliku", "downloadCheck -> file URL", "downloadCheck -> URL файла"))
        val fileName = try { URL(url).path.substringAfterLast('/') } catch (_: Exception) { "" }
        val warnings = ArrayList<String>()
        val props = HashMap<String, String>()
        var size = -1L
        var ranged = true
        try {
            HttpChannel(url).use { ch ->
                size = ch.size()
                try {
                    ZipLocator.readEntry(ch) { it == "META-INF/com/android/metadata" }?.second?.let { b ->
                        String(b).lines().forEach { l -> val k = l.substringBefore('=', ""); if (k.isNotEmpty()) props[k.trim()] = l.substringAfter('=').trim() }
                    }
                } catch (_: Exception) {}
                val payload = try { ZipLocator.findStored(ch, "payload.bin") != null } catch (_: Exception) { false }
                if (!payload) {
                    val es = try { ZipLocator.entries(ch) } catch (_: Exception) { emptyList() }
                    when (pl.luki.frankenflasher.franken.ZipSource.kind(es)) {
                        "edl" -> {
                            // nazwa pliku zostaje z adresu (wznawianie istniejacego .part), wersja z version_info.txt tylko do opisu
                            val pre = pl.luki.frankenflasher.franken.ZipSource.prefixOf(es) ?: ""
                            val vi = try { ZipLocator.readEntry(ch) { it.equals(pre + "version_info.txt", true) }?.second?.let { String(it) } } catch (_: Exception) { null }
                            fun field(k: String) = vi?.let { Regex("\"$k\"\\s*:\\s*\"?([^\",}]*)").find(it)?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotEmpty() }
                            val info = listOfNotNull(field("version_name"), field("platform"), field("nv_id")?.let { "nv $it" }).joinToString(", ")
                            warnings += tr("Pakiet EDL OPLUS (IMAGES/ + META/" + (if (info.isNotEmpty()) ": $info" else "") + ") - po pobraniu Rozpakuj jako BAZA albo DAWCA",
                                "OPLUS EDL package (IMAGES/ + META/" + (if (info.isNotEmpty()) ": $info" else "") + ") - after download Extract as BASE or DONOR",
                                "Пакет EDL OPLUS (IMAGES/ + META/" + (if (info.isNotEmpty()) ": $info" else "") + ") - после скачивания «Распаковать как БАЗУ» или «ДОНОРА»")
                        }
                        "ofp" -> warnings += tr("W ZIP jest zaszyfrowany pakiet .ofp/.ops - po pobraniu trzeba go odszyfrowac na komputerze (Franken czyta pakiety z IMAGES/ + META/)",
                            "The ZIP holds an encrypted .ofp/.ops package - it must be decrypted on a PC after download (Franken reads packages with IMAGES/ + META/)",
                            "В ZIP зашифрованный пакет .ofp/.ops - после скачивания его нужно расшифровать на ПК (Franken читает пакеты с IMAGES/ + META/)")
                        else -> warnings += tr("W ZIP nie ma payload.bin - to nie jest pelne OTA A/B; pobranie mozliwe, rozpakowanie nie",
                            "No payload.bin in the ZIP - not a full A/B OTA; download works, extraction does not",
                            "В ZIP нет payload.bin - это не полная A/B OTA; скачивание работает, распаковка - нет")
                    }
                }
                log(tr("Odczytano z serwera ${ch.bytesRead / 1024} KB (naglowek ZIP i metadata)", "Read ${ch.bytesRead / 1024} KB from server (ZIP header and metadata)", "Прочитано ${ch.bytesRead / 1024} КБ с сервера (заголовок ZIP и метаданные)"))
            }
        } catch (e: IOException) {
            // Serwer bez odczytu fragmentow: samo pobieranie calosci nadal dziala.
            ranged = false
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 20000; c.readTimeout = 20000
            try {
                val code = c.responseCode
                if (code == 403 || code == 404 || code == 410) throw IOException(tr("HTTP $code - link wygasl albo jest bledny (linki OTA wygasaja po kilku godzinach - wygeneruj nowy)",
                    "HTTP $code - link expired or wrong (OTA links expire after a few hours - get a new one)",
                    "HTTP $code - ссылка устарела или неверна (ссылки OTA истекают через несколько часов - получите новую)"))
                if (code !in 200..299) throw IOException("HTTP $code")
                size = c.contentLengthLong
            } finally { c.disconnect() }
            if (size <= 0) throw IOException(tr("Serwer nie podaje rozmiaru pliku", "Server does not report the file size", "Сервер не сообщает размер файла"))
            warnings += tr("Serwer nie obsluguje odczytu fragmentow - Wybrane partycje niedostepne, cale OTA mozna pobrac",
                "Server does not support range reads - Selected partitions unavailable, the full OTA can be downloaded",
                "Сервер не поддерживает чтение диапазонов - «Выбранные разделы» недоступны, полную OTA скачать можно")
        }
        if (!props["pre-build"].isNullOrEmpty() || !props["pre-build-incremental"].isNullOrEmpty())
            warnings += tr("To OTA przyrostowe (pre-build) - do rozpakowania potrzebne pelne OTA", "This is an incremental OTA (pre-build) - extraction needs a full OTA", "Это инкрементальная OTA (pre-build) - для распаковки нужна полная OTA")
        val version = listOf("version_name", "ota_target_version", "display_id", "version_name_show")
            .firstNotNullOfOrNull { props[it]?.takeIf { s -> s.isNotBlank() } }
            ?: fileName.removeSuffix(".zip").takeIf { it.isNotBlank() }?.let { if (Regex("^[0-9a-fA-F]{24,}$").matches(it)) "ota_" + it.take(12) else it }
        val sdk = props["post-sdk-level"]?.toIntOrNull()
        val android = props["android_version"] ?: sdk?.let { if (it >= 36) (it - 20).toString() else "SDK $it" }
        val published = props["post-timestamp"]?.toLongOrNull()?.let { it * 1000 }
        val name = (version ?: "ota_link").replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
        val r = OplusOta.Result(0, null, version ?: name, props["ota_target_version"], android, props["os_version"] ?: props["display_os_version"],
            props["post-security-patch-level"], published, null, listOf(OplusOta.Package("$name.zip", link, size, null)))
        val expires = LinkExpiry.of(url) ?: LinkExpiry.of(link)
        if (expires != null && expires < System.currentTimeMillis())
            warnings += tr("Link ${LinkExpiry.describe(expires)} - serwer moze oddac tylko czesc pliku (to, co ma w pamieci podrecznej); wez nowy link",
                "Link ${LinkExpiry.describe(expires)} - the server may serve only part of the file (what it has cached); get a new link",
                "Ссылка ${LinkExpiry.describe(expires)} - сервер может отдать только часть файла (что есть в кэше); получите новую ссылку")
        return Loaded(r, ranged, warnings, expires)
    }
}
