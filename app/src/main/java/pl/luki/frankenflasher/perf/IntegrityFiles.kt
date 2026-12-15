package pl.luki.frankenflasher.perf

import pl.luki.frankenflasher.tr
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Pliki podawane przez uzytkownika dla integralnosci Play: keybox.xml (TrickyStore / TEESimulator) i pif.json
 * (Play Integrity Fork / PIF Inject). Tylko sprawdzanie i przeksztalcanie - bez Androida i bez roota (testowalne).
 * Aplikacja niczego nie pobiera: pliki pochodza od uzytkownika.
 */
object IntegrityFiles {
    const val MAX_SIZE = 512 * 1024

    /** Pakiety, ktore TrickyStore musi obejmowac, zeby keybox dzialal dla Play Integrity. */
    val GMS_TARGETS = listOf("com.google.android.gms", "com.android.vending")

    class KeyInfo(val algorithm: String, val certs: Int, val software: Boolean, val leafSerial: String, val leafNotAfter: Date?)

    class KeyboxInfo(val keyboxes: Int, val keys: List<KeyInfo>) {
        /** Lancuch konczy sie programowym korzeniem AOSP - STRONG nie przejdzie. */
        val software get() = keys.any { it.software }
        fun summary(): String {
            val k = keys.joinToString { "${it.algorithm.uppercase()} (${it.certs} cert.)" }
            val chain = if (software) tr("lancuch programowy (AOSP) - STRONG nie przejdzie", "software (AOSP) chain - STRONG will not pass", "программная цепочка (AOSP) - STRONG не пройдёт")
                else tr("lancuch sprzetowy", "hardware chain", "аппаратная цепочка")
            return tr("keybox: $keyboxes, klucze: $k - $chain", "keybox: $keyboxes, keys: $k - $chain", "keybox: $keyboxes, ключи: $k - $chain")
        }
    }

    private val DOT = setOf(RegexOption.DOT_MATCHES_ALL)

    private fun bad(pl: String, en: String): Nothing = throw IOException(tr(pl, en, en))

    private fun text(bytes: ByteArray, what: String): String {
        if (bytes.isEmpty()) bad("$what: plik jest pusty", "$what: the file is empty")
        if (bytes.size > MAX_SIZE) bad("$what: plik za duzy (${bytes.size / 1024} KB) - to nie ten plik?", "$what: file too large (${bytes.size / 1024} KB) - wrong file?")
        return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    /** PEM z wcieciami z XML-a -> czyste linie (czytniki PEM bywaja wrazliwe na spacje na poczatku linii). */
    private fun pem(p: String) = (p.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n") + "\n").toByteArray()

    /** Struktura keybox.xml jak w README TrickyStore + kazdy certyfikat musi sie dac odczytac. Klucze prywatne nie sa logowane. */
    fun parseKeybox(bytes: ByteArray): KeyboxInfo {
        val xml = text(bytes, "keybox.xml")
        if (!xml.contains("<AndroidAttestation")) bad("To nie jest keybox.xml (brak <AndroidAttestation>)", "Not a keybox.xml (no <AndroidAttestation>)")
        val boxes = Regex("<Keybox\\b[^>]*>(.*?)</Keybox>", DOT).findAll(xml).toList()
        if (boxes.isEmpty()) bad("keybox.xml: brak elementu <Keybox>", "keybox.xml: no <Keybox> element")
        val cf = CertificateFactory.getInstance("X.509")
        val keys = ArrayList<KeyInfo>()
        for (b in boxes) for (k in Regex("<Key\\s+algorithm=\"([^\"]+)\"\\s*>(.*?)</Key>", DOT).findAll(b.groupValues[1])) {
            val alg = k.groupValues[1].lowercase()
            if (alg != "ecdsa" && alg != "rsa") bad("keybox.xml: nieznany algorytm '$alg' (ecdsa/rsa)", "keybox.xml: unknown algorithm '$alg' (ecdsa/rsa)")
            val body = k.groupValues[2]
            val priv = Regex("<PrivateKey\\b[^>]*>(.*?)</PrivateKey>", DOT).find(body)?.groupValues?.get(1)
            if (priv == null || !Regex("-----BEGIN (EC |RSA )?PRIVATE KEY-----").containsMatchIn(priv) || !priv.contains("-----END"))
                bad("keybox.xml: klucz $alg bez klucza prywatnego PEM", "keybox.xml: $alg key without a PEM private key")
            val pems = Regex("-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", DOT).findAll(body).map { it.value }.toList()
            if (pems.isEmpty()) bad("keybox.xml: klucz $alg bez certyfikatow", "keybox.xml: $alg key without certificates")
            val certs = pems.mapIndexed { i, p ->
                try { cf.generateCertificate(ByteArrayInputStream(pem(p))) as X509Certificate }
                catch (e: Exception) { bad("keybox.xml: klucz $alg - certyfikat ${i + 1} nieczytelny", "keybox.xml: $alg key - certificate ${i + 1} unreadable") }
            }
            val software = certs.any { it.subjectX500Principal.name.contains("Software Attestation", true) }
            keys += KeyInfo(alg, certs.size, software, certs.first().serialNumber.toString(16), certs.first().notAfter)
        }
        if (keys.isEmpty()) bad("keybox.xml: brak <Key algorithm=\"ecdsa|rsa\">", "keybox.xml: no <Key algorithm=\"ecdsa|rsa\">")
        val n = Regex("<NumberOfKeyboxes>\\s*(\\d+)\\s*</NumberOfKeyboxes>").find(xml)?.groupValues?.get(1)?.toIntOrNull() ?: boxes.size
        return KeyboxInfo(n, keys)
    }

    /** Brakujace w target.txt pakiety Play (z sufiksem !/? tez sie licza). null = brak pliku. */
    fun missingTargets(target: String?): List<String> {
        val have = target.orEmpty().lines().map { it.substringBefore('#').trim().trimEnd('!', '?') }.toSet()
        return GMS_TARGETS.filter { it !in have }
    }

    /** Linia dla target.txt: GMS z '!' - wymusza generowanie certyfikatu z keyboxa (bez '!' TrickyStore robi tylko
     *  leaf-hack i keybox nie jest uzywany, wiec STRONG nie przejdzie). Sklep zwykla nazwa. */
    fun targetLine(pkg: String) = if (pkg == "com.google.android.gms") "$pkg!" else pkg

    // ---------------------------------------------------------------------------------- wybor modulu PIF

    /** Moduł roota z /data/adb/modules: [idName] = "id nazwa" (do dopasowań), [files] = obecne pliki PIF. */
    class ModInfo(val dir: String, val id: String, val name: String, val version: String, val author: String,
                  val disabled: Boolean, val files: Set<String>) {
        val idName get() = "$id $name".lowercase()
        val tricky get() = Regex("tricky|teesim|always.?strong").containsMatchIn(idName)
    }

    /** [kind]: FORK/PROP/LEGACY/GENERIC/NONE (tekstem - mapowane na enum w Integrity). [dir] = katalog modułu ("" dla samego /data/adb/pif.json). */
    class PifPick(val kind: String, val dir: String, val name: String, val version: String, val author: String, val disabled: Boolean, val files: Set<String>)

    private val PIF_FILES = setOf("custom.pif.json", "custom.pif.prop", "pif.prop", "pif.json", "killpi.sh", "autopif2.sh", "example.pif.json", "example.pif.prop")
    private val DEDICATED = setOf("custom.pif.json", "custom.pif.prop", "killpi.sh", "autopif2.sh", "example.pif.json", "example.pif.prop")
    private val PIF_NAME = Regex("playintegrity|integrityfix|(^|[ ._-])pif([ ._-]|$)")
    private val INJECT_NAME = Regex("inject|strong")

    /**
     * Wybiera moduł PIF niezależnie od nazwy katalogu:
     *  - dedykowany moduł PIF (pliki custom.pif.json / custom.pif.prop / killpi.sh / example.pif.json albo nazwa playintegrity, pif) -> FORK/PROP/LEGACY wg plików;
     *  - sam TrickyStore z wstrzykiwaniem (np. AlwaysStrong [Inject]) albo istniejący /data/adb/pif.json -> GENERIC (zapis do /data/adb/pif.json);
     *  - nic z powyższego -> NONE.
     */
    fun pickPif(mods: List<ModInfo>, globalPif: Boolean): PifPick {
        val dedicated = mods.filter { m -> m.files.any { it in PIF_FILES } || PIF_NAME.containsMatchIn(m.idName) }
            .sortedWith(compareBy({ it.disabled }, { it.files.none { f -> f in DEDICATED } }))
        dedicated.firstOrNull()?.let { d ->
            val kind = when {
                d.files.any { it in DEDICATED } || d.author.contains("osm0sis", true) || d.name.contains("Fork", true) -> "FORK"
                "pif.prop" in d.files && "pif.json" !in d.files -> "PROP"
                else -> "LEGACY"
            }
            return PifPick(kind, d.dir, d.name, d.version, d.author, d.disabled, d.files)
        }
        val inject = mods.firstOrNull { it.tricky && INJECT_NAME.containsMatchIn(it.idName) }
        if (globalPif || inject != null)
            return PifPick("GENERIC", inject?.dir ?: "", inject?.name ?: "", inject?.version ?: "", inject?.author ?: "", inject?.disabled ?: false, inject?.files ?: emptySet())
        return PifPick("NONE", "", "", "", "", false, emptySet())
    }

    // ------------------------------------------------------------------------------------------------ pif.json

    class PifInfo(val fields: LinkedHashMap<String, Any?>) {
        val fingerprint get() = fields["FINGERPRINT"] as String
        fun field(k: String) = fields[k]?.toString()?.takeIf { it.isNotBlank() }
        fun summary(): String = listOfNotNull(
            listOfNotNull(field("MANUFACTURER"), field("MODEL")).joinToString(" ").ifBlank { null },
            field("SECURITY_PATCH")?.let { tr("poprawki $it", "patch $it", "патч $it") }).joinToString(", ")
    }

    /** marka/produkt/urzadzenie:wersja/ID/inkrement:typ/tagi */
    private val FP = Regex("""[^/\s]+/[^/\s]+/[^:/\s]+:[^/\s]+/[^/\s]+/[^:/\s]+:[^/\s]+/[^/\s]+""")

    fun parsePif(bytes: ByteArray): PifInfo {
        @Suppress("UNCHECKED_CAST")
        val v = Json(text(bytes, "pif.json")).parse() as? LinkedHashMap<String, Any?>
            ?: bad("pif.json musi byc obiektem JSON { ... }", "pif.json must be a JSON object { ... }")
        val fp = v["FINGERPRINT"] as? String ?: bad("pif.json: brak pola FINGERPRINT - to nie wyglada na pif.json", "pif.json: no FINGERPRINT field - does not look like a pif.json")
        if (!FP.matches(fp)) bad("pif.json: FINGERPRINT ma zly format: $fp (marka/produkt/urzadzenie:wersja/ID/inkrement:typ/tagi)",
            "pif.json: bad FINGERPRINT format: $fp (brand/product/device:release/id/incremental:type/tags)")
        return PifInfo(v)
    }

    /** Wartosci pif.json jako pary do pif.prop: tylko proste wartosci, bez komentarzy "//..." i bez wieloliniowych. */
    fun propValues(p: PifInfo): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in p.fields) {
            if (k.startsWith("//") || k.startsWith("#") || k.isBlank() || k.contains('=') || k.any { it.isWhitespace() }) continue
            val s = when (v) { true -> "1"; false -> "0"; is String -> v; is Number -> v.toString(); else -> continue }
            if (s.contains('\n') || s.contains('\r')) continue
            out[k] = s
        }
        return out
    }

    /** pif.prop: klucze z pif.json podmienione, brakujace dopisane, reszta (opcje modulu, komentarze) bez zmian. */
    fun mergeProp(old: String, values: Map<String, String>): String {
        val left = LinkedHashMap(values)
        val out = old.lines().map { l ->
            val t = l.trim()
            val k = t.substringBefore('=', "").trim()
            if (!t.startsWith("#") && k.isNotEmpty() && left.containsKey(k)) "$k=${left.remove(k)}" else l
        }.toMutableList()
        while (out.isNotEmpty() && out.last().isBlank()) out.removeAt(out.size - 1)
        if (left.isNotEmpty()) { out += "# Franken Flasher: z pif.json"; left.forEach { (k, v) -> out += "$k=$v" } }
        return out.joinToString("\n") + "\n"
    }

    // ------------------------------------------------------------------- fingerprint do build.prop (bez modulow)

    class FpParts(val brand: String, val product: String, val device: String, val release: String,
                  val id: String, val incremental: String, val type: String, val tags: String)

    /** marka/produkt/urzadzenie:wersja/ID/inkrement:typ/tagi -> czesci; null gdy format sie nie zgadza. */
    fun parseFingerprint(fp: String): FpParts? {
        val c = fp.split(':'); if (c.size != 3) return null
        val a = c[0].split('/'); val b = c[1].split('/'); val d = c[2].split('/')
        if (a.size != 3 || b.size != 3 || d.size != 2) return null
        if ((a + b + d).any { it.isEmpty() }) return null
        return FpParts(a[0], a[1], a[2], b[0], b[1], b[2], d[0], d[1])
    }

    /**
     * Rodziny wlasciwosci build.prop z pif.json (klucz bez "ro." i bez partycji -> wartosc). Pojedyncze pola rozbite z
     * fingerprintu, zeby byly spojne (Play Integrity sprawdza zgodnosc fingerprintu z osobnymi polami); MODEL/MANUFACTURER/
     * SECURITY_PATCH z jawnych kluczy pif.json, jesli sa.
     */
    fun fingerprintProps(p: PifInfo): LinkedHashMap<String, String> {
        val fp = p.fingerprint
        val f = parseFingerprint(fp) ?: bad("pif.json: FINGERPRINT ma zly format: $fp", "pif.json: bad FINGERPRINT format: $fp")
        val out = LinkedHashMap<String, String>()
        out["build.fingerprint"] = fp
        out["build.id"] = p.field("ID") ?: f.id
        out["build.version.incremental"] = p.field("INCREMENTAL") ?: f.incremental
        out["build.version.release"] = p.field("RELEASE") ?: f.release
        out["build.version.release_or_codename"] = p.field("RELEASE") ?: f.release
        out["build.type"] = f.type
        out["build.tags"] = f.tags
        out["product.brand"] = p.field("BRAND") ?: f.brand
        out["product.name"] = p.field("PRODUCT") ?: f.product
        out["product.device"] = p.field("DEVICE") ?: f.device
        p.field("MODEL")?.let { out["product.model"] = it }
        p.field("MANUFACTURER")?.let { out["product.manufacturer"] = it }
        p.field("SECURITY_PATCH")?.let { out["build.version.security_patch"] = it }
        return out
    }

    private fun famRegex(fam: String) =
        if (fam.startsWith("product."))
            Regex("^ro\\.product\\.(?:[A-Za-z0-9_]+\\.)?" + Regex.escape(fam.removePrefix("product.")) + "\\s*=")
        else
            Regex("^ro\\.(?:[A-Za-z0-9_]+\\.)?" + Regex.escape(fam) + "\\s*=")

    /**
     * Nanosi [fams] na jeden build.prop: dla kazdej rodziny podmienia wszystkie warianty partycji, ktore sa w pliku
     * (ro.build.fingerprint, ro.system.build.fingerprint, ro.product.<part>.model...). Gdy rodziny nie ma - dopisuje
     * kanoniczne ro.<rodzina>. Zwraca nowy tekst i liczbe zmienionych/dopisanych linii.
     */
    fun applyFingerprint(buildProp: String, fams: Map<String, String>): Pair<String, Int> {
        val nl = if (buildProp.contains("\r\n")) "\r\n" else "\n"
        val endsNl = buildProp.endsWith("\n")
        val lines = buildProp.split(Regex("\r\n|\n")).toMutableList()
        if (endsNl && lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
        var changed = 0
        for ((fam, value) in fams) {
            val rx = famRegex(fam)
            var matched = false
            for (i in lines.indices) {
                val l = lines[i]
                if (l.startsWith("#")) continue
                if (rx.containsMatchIn(l.trimStart())) {
                    val key = l.substringBefore('=')
                    val repl = "$key=$value"
                    if (lines[i] != repl) { lines[i] = repl; changed++ }
                    matched = true
                }
            }
            if (!matched) { lines.add("ro.$fam=$value"); changed++ }
        }
        return (lines.joinToString(nl) + if (endsNl) nl else "") to changed
    }
    private class Json(val s: String) {
        var i = 0
        fun parse(): Any? { val v = value(); ws(); if (i != s.length) err("nadmiarowe znaki za koncem", "extra characters after the end"); return v }
        fun err(pl: String, en: String): Nothing {
            val line = s.substring(0, minOf(i, s.length)).count { it == '\n' } + 1
            throw IOException(tr("pif.json: blad JSON w linii $line: $pl", "pif.json: JSON error on line $line: $en", "pif.json: ошибка JSON в строке $line: $en"))
        }
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun peek(c: Char) = i < s.length && s[i] == c
        fun expect(c: Char) { ws(); if (!peek(c)) err("oczekiwano '$c'", "expected '$c'"); i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) err("nieoczekiwany koniec pliku", "unexpected end of file")
            return when (s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> num()
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) err("oczekiwano wartosci", "expected a value"); i += w.length; return v }
        fun obj(): LinkedHashMap<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws(); if (peek('}')) { i++; return m }
            while (true) {
                ws(); if (!peek('"')) err("oczekiwano klucza w cudzyslowie", "expected a quoted key")
                val k = str()
                expect(':')
                m[k] = value()
                ws()
                if (peek(',')) { i++; ws(); if (peek('}')) err("przecinek przed '}'", "comma before '}'"); continue }
                if (peek('}')) { i++; return m }
                err("oczekiwano ',' albo '}'", "expected ',' or '}'")
            }
        }
        fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws(); if (peek(']')) { i++; return l }
            while (true) {
                l += value(); ws()
                if (peek(',')) { i++; ws(); if (peek(']')) err("przecinek przed ']'", "comma before ']'"); continue }
                if (peek(']')) { i++; return l }
                err("oczekiwano ',' albo ']'", "expected ',' or ']'")
            }
        }
        fun str(): String {
            i++
            val b = StringBuilder()
            while (true) {
                if (i >= s.length) err("niezamkniety tekst", "unterminated string")
                when (val c = s[i++]) {
                    '"' -> return b.toString()
                    '\\' -> {
                        if (i >= s.length) err("niezamkniety tekst", "unterminated string")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> b.append(e)
                            'b' -> b.append('\b'); 'f' -> b.append('\u000C'); 'n' -> b.append('\n'); 'r' -> b.append('\r'); 't' -> b.append('\t')
                            'u' -> {
                                val h = (if (i + 4 <= s.length) s.substring(i, i + 4).toIntOrNull(16) else null)
                                    ?: err("zla sekwencja \\u", "bad \\u escape")
                                b.append(h.toChar()); i += 4
                            }
                            else -> err("zla sekwencja \\$e", "bad escape \\$e")
                        }
                    }
                    else -> { if (c < ' ') err("znak sterujacy w tekscie (np. nowa linia w cudzyslowie)", "control character in a string"); b.append(c) }
                }
            }
        }
        fun num(): Any {
            val st = i
            if (peek('-')) i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            if (t.isEmpty() || t == "-") err("oczekiwano wartosci (tekst musi byc w cudzyslowie)", "expected a value (text must be quoted)")
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: err("zla liczba '$t'", "bad number '$t'")
        }
    }
}
