package pl.luki.frankenflasher.powerinsight

import android.content.Context
import android.content.res.Configuration
import pl.luki.frankenflasher.I18n
import java.util.Locale

/**
 * Jezyk PowerInsight = jezyk Franken Flashera (przycisk PL/EN/RU w aplikacji albo PL/EN na ekranie PowerInsight, zapis
 * "lang" w preferencjach "ff"), domyslnie jezyk systemu. Teksty sa po polsku (values-pl) i angielsku (values); rosyjski
 * Franken Flashera pokazuje PowerInsight po angielsku. Jezyk ustawiany tylko w kontekstach PowerInsight - domyslny
 * Locale procesu zostaje (Franken zapisuje liczby do plikow miksu).
 */
object PiLocale {
    private const val PREFS = "ff"
    private const val KEY = "lang"

    /** Locale do formatowania liczb, czasu i dat na ekranie PowerInsight (ustawia PowerInsightActivity). */
    @Volatile
    @JvmStatic
    var locale: Locale = Locale.getDefault()

    val polish: Boolean get() = locale.language == "pl"

    /** Jezyk zapisany w Franken Flasherze; null przed odblokowaniem telefonu (pamiec CE niedostepna) albo gdy brak. */
    private fun saved(ctx: Context): String? = try {
        (ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
    } catch (e: Exception) {
        null
    }

    /** "pl" albo "en". */
    @JvmStatic
    fun lang(ctx: Context): String = if ((saved(ctx) ?: I18n.lang) == "pl") "pl" else "en"

    /** Zapis jezyka wspolnego z Franken Flasherem (glowny ekran przyjmie go przy nastepnym otwarciu). */
    @JvmStatic
    fun save(ctx: Context, lang: String) {
        I18n.lang = lang
        (ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, lang).apply()
    }

    /** Jezyk dla tr() (komunikaty roota) - jak w MainActivity. */
    @JvmStatic
    fun syncI18n(ctx: Context) {
        saved(ctx)?.let { I18n.lang = it }
    }

    @JvmStatic
    fun localeFor(lang: String, ctx: Context): Locale {
        val sys = ctx.resources.configuration.locales[0]
        return when {
            sys.language == lang -> sys
            lang == "pl" -> Locale("pl", "PL")
            else -> Locale.ENGLISH
        }
    }

    /** Kontekst z zasobami w jezyku PowerInsight. */
    @JvmStatic
    fun wrap(ctx: Context, lang: String): Context {
        val conf = Configuration(ctx.resources.configuration)
        conf.setLocale(localeFor(lang, ctx))
        return ctx.createConfigurationContext(conf)
    }
}
