package pl.luki.frankenflasher.franken

import java.util.regex.Matcher

/*
 * Regex.findAll (Kotlin) na Androidzie: kazde kolejne dopasowanie to nowy Matcher, a Matcher kopiuje CALY tekst
 * do ICU (Matcher.reset -> MatcherNative.setInput). Na wielomegabajtowej polityce CIL z setkami tysiecy dopasowan
 * daje to dziesiatki minut (2.7.3, diagnostyka: "SELinux: kompilacja polityki" > 11 min w Regex.findAll).
 * Na komputerze (JVM) tego nie widac - tam Matcher nie kopiuje tekstu.
 * Tu: jeden Matcher i find() bez argumentu = jedno kopiowanie tekstu, dalej liniowo.
 */
internal inline fun Regex.eachMatch(text: CharSequence, f: (Matcher) -> Unit) {
    val m = toPattern().matcher(text)
    while (m.find()) f(m)
}

/** Grupa [g] kazdego dopasowania - jak findAll(text).map { it.groupValues[g] }. */
internal fun Regex.groups(text: CharSequence, g: Int = 1): List<String> {
    val out = ArrayList<String>()
    eachMatch(text) { out += it.group(g) ?: "" }
    return out
}

/** Cale dopasowania - jak findAll(text).map { it.value }. */
internal fun Regex.values(text: CharSequence): List<String> = groups(text, 0)

/** Liczba dopasowan - jak findAll(text).count(). */
internal fun Regex.countIn(text: CharSequence): Int {
    var n = 0
    eachMatch(text) { n++ }
    return n
}
