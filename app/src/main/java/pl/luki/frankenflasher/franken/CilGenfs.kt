package pl.luki.frankenflasher.franken

/**
 * Konflikty genfscon w polityce miksu: ta sama sciezka (system plikow + sciezka) z roznymi etykietami w plikach dawcy
 * i bazy. libsepol (cil_post.c, __cil_post_process_context_rules) przy "-m" przepuszcza powtorzenia o tym samym
 * kontekscie, a przy roznych konczy kompilacje bledem "Problems processing genfscon rules". Init nie laduje wtedy
 * polityki i telefon restartuje sie jeszcze na ekranie ostrzezenia o odblokowanym bootloaderze (PenguinOS 17.1 z
 * OnePlus 13 na bazie RMX8899 17.0.2.300, 2026-12-16).
 *
 * Zostaje etykieta z pliku o najwyzszym priorytecie: vendor/odm bazy (zna swoj sprzet) > platforma > system_ext/product.
 * Pozostale wpisy z inna etykieta sa wylaczane: linia zamieniona na komentarz ';' tej samej dlugosci, wiec rozmiar
 * pliku sie nie zmienia i da sie go poprawic w obrazie ext4 w miejscu.
 */
object CilGenfs {
    /** Wpis genfscon: plik, linia (od 0), system plikow, sciezka, kontekst (znormalizowany), typ. */
    data class Stmt(val file: String, val line: Int, val fs: String, val path: String, val ctx: String, val type: String)

    /** Sciezka z roznymi etykietami: [kept] zostaje, [dropped] (inna etykieta) wylaczone. */
    data class Conflict(val fs: String, val path: String, val kept: Stmt, val dropped: List<Stmt>)

    /** [unresolved]: rozne etykiety juz w plikach o najwyzszym priorytecie - nie wiadomo, ktora wybrac. */
    data class Result(val conflicts: List<Conflict>, val unresolved: List<Pair<String, String>>) {
        /** plik -> numery linii (od 0) do wylaczenia */
        val lines: Map<String, Set<Int>>
            get() = conflicts.flatMap { it.dropped }.groupBy({ it.file }, { it.line }).mapValues { it.value.toSortedSet() }
    }

    private val FILE_TYPES = setOf("file", "dir", "char", "block", "socket", "pipe", "symlink", "any")
    private val WS = Regex("""\s+""")

    /** Elementy listy CIL na najwyzszym poziomie (atomy, "napisy", (listy)); null przy niedomknietym nawiasie/napisie. */
    internal fun splitTop(s: String): List<String>? {
        val out = ArrayList<String>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isWhitespace()) { i++; continue }
            val start = i
            when (c) {
                '(' -> {
                    var depth = 0
                    var quoted = false
                    while (i < s.length) {
                        val ch = s[i]
                        if (quoted) { if (ch == '\\') i++ else if (ch == '"') quoted = false }
                        else if (ch == '"') quoted = true
                        else if (ch == '(') depth++
                        else if (ch == ')') { depth--; if (depth == 0) { i++; break } }
                        i++
                    }
                    if (depth != 0) return null
                }
                '"' -> {
                    i++
                    while (i < s.length && s[i] != '"') { if (s[i] == '\\') i++; i++ }
                    if (i >= s.length) return null
                    i++
                }
                ')' -> return null
                else -> while (i < s.length && !s[i].isWhitespace() && s[i] != '(' && s[i] != ')' && s[i] != '"') i++
            }
            out += s.substring(start, i)
        }
        return out
    }

    private fun unquote(s: String) = if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else s

    /** Kontekst bez roznic w odstepach: "(u object_r t ((s0) (s0)))". */
    private fun norm(ctx: String) = ctx.replace(WS, " ").replace("( ", "(").replace(" )", ")").trim()

    /** Wpisy genfscon z tekstu CIL - jeden wpis w linii (jak w politykach Androida); komentarze ';' pomijane. */
    fun parse(file: String, text: String): List<Stmt> {
        val out = ArrayList<Stmt>()
        text.split('\n').forEachIndexed { n, raw ->
            val s = raw.substringBefore(';').trim()
            if (!s.startsWith("(") || !s.substring(1).trimStart().startsWith("genfscon")) return@forEachIndexed
            val top = splitTop(s) ?: return@forEachIndexed
            if (top.size != 1 || !top[0].endsWith(")")) return@forEachIndexed
            val items = splitTop(top[0].substring(1, top[0].length - 1)) ?: return@forEachIndexed
            if (items.firstOrNull() != "genfscon") return@forEachIndexed
            val ctx = when {
                items.size == 4 -> items[3]
                items.size == 5 && items[3] in FILE_TYPES -> items[4]
                else -> return@forEachIndexed
            }
            val type = if (ctx.startsWith("(")) splitTop(ctx.substring(1, ctx.length - 1))?.getOrNull(2) ?: return@forEachIndexed else ctx
            out += Stmt(file, n, items[1], unquote(items[2]), norm(ctx), type)
        }
        return out
    }

    /** Sciezki z roznymi etykietami; [prio]: wyzszy wygrywa (vendor/odm bazy > platforma > system_ext/product). */
    fun resolve(stmts: List<Stmt>, prio: (String) -> Int): Result {
        val conflicts = ArrayList<Conflict>()
        val unresolved = ArrayList<Pair<String, String>>()
        for ((key, group) in stmts.groupBy { it.fs to it.path }) {
            if (group.map { it.ctx }.distinct().size < 2) continue
            val top = group.maxOf { prio(it.file) }
            val topCtx = group.filter { prio(it.file) == top }.map { it.ctx }.distinct()
            if (topCtx.size != 1) { unresolved += key; continue }
            conflicts += Conflict(key.first, key.second, group.first { prio(it.file) == top }, group.filter { it.ctx != topCtx[0] })
        }
        return Result(conflicts, unresolved)
    }

    /**
     * Linie [lines] (od 0) zamienione na komentarz tej samej dlugosci (';' + spacje); konce linii bez zmian.
     * Zwraca nowe dane i zmiany (przesuniecie, bajty) do zapisu w obrazie w miejscu.
     */
    fun blank(data: ByteArray, lines: Set<Int>): Pair<ByteArray, List<Pair<Int, ByteArray>>> {
        val out = data.copyOf()
        val patches = ArrayList<Pair<Int, ByteArray>>()
        var line = 0
        var start = 0
        for (i in 0..data.size) {
            if (i < data.size && data[i] != '\n'.code.toByte()) continue
            if (line in lines) {
                var end = i
                if (end > start && data[end - 1] == '\r'.code.toByte()) end--
                if (end > start) {
                    val rep = ByteArray(end - start) { ' '.code.toByte() }
                    rep[0] = ';'.code.toByte()
                    System.arraycopy(rep, 0, out, start, rep.size)
                    patches += start to rep
                }
            }
            line++
            start = i + 1
        }
        return out to patches
    }
}
