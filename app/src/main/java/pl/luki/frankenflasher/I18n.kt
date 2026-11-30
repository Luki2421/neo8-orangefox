package pl.luki.frankenflasher

/** Wybor jezyka: PL / EN / RU (domyslnie wg jezyka systemu, zmiana przyciskiem w aplikacji: PL -> EN -> RU -> PL). */
object I18n {
    val LANGS = arrayOf("pl", "en", "ru")

    @Volatile var lang: String = java.util.Locale.getDefault().language.let { if (it in LANGS) it else "en" }
        set(v) { field = if (v in LANGS) v else "en" }

    /** Nastepny jezyk w cyklu przycisku. */
    fun next(): String = LANGS[(LANGS.indexOf(lang) + 1) % LANGS.size]
}

/** Tekst w biezacym jezyku; brak rosyjskiego = angielski. */
fun tr(pl: String, en: String, ru: String = en): String = when (I18n.lang) {
    "pl" -> pl
    "ru" -> ru
    else -> en
}
