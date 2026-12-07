package pl.luki.frankenflasher.powerinsight

import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.math.abs

/**
 * Szczegoly baterii telefonow Oplus (OPPO / OnePlus / realme) - zakres danych jak w Battery Check (shellterm), bez roota:
 *  - wezly sterownika ladowania /sys/class/oplus_chg/battery (SOH, FCC, QMAX, RM, cykle, numer seryjny, daty, protokol),
 *  - /sys/class/power_supply (napiecie, OCV, prad, USB), strefy termiczne (port ladowania, VOOC MOS),
 *  - drzewo urzadzen oplus,mms_gauge (pojemnosc znamionowa, uklad pomiarowy, deep_spec,uv_thr / term_coeff),
 *  - oficjalne API ColorOS android.os.OplusBatteryManager (kondycja z Ustawien, cykle, daty).
 * Odczyt sysfs w miksie Franken umozliwiaja reguly SELinux dla priv_app (Franken.perfRules, 2.9.19+).
 */
object BatteryDetails {
    private const val OC = "/sys/class/oplus_chg/battery"
    private const val PS = "/sys/class/power_supply"
    private const val DT_SOC = "/sys/firmware/devicetree/base/soc"

    data class Row(val label: String, val value: String, val source: String)
    data class Section(val title: String, val rows: List<Row>)
    data class Snapshot(
        val sections: List<Section>,
        val unreadable: List<Pair<String, String>>,
        val roots: List<Pair<String, Boolean>>,
        val api: String,
        val log: List<Pair<String, String>>,
    )

    private fun tr(pl: String, en: String) = if (PiLocale.polish) pl else en

    // ---------- oficjalne API (raz na uruchomienie procesu) ----------
    @Volatile private var apiData: Map<String, String>? = null
    @Volatile private var apiStatus = ""

    private fun api(): Map<String, String> {
        apiData?.let { return it }
        val m = LinkedHashMap<String, String>()
        val errs = ArrayList<String>()
        fun err(t: Throwable): String {
            val c = if (t is InvocationTargetException) t.targetException ?: t else t
            return c.javaClass.simpleName + (c.message?.let { ": " + it.take(80) } ?: "")
        }
        try {
            val c = Class.forName("android.os.OplusBatteryManager")
            val o = c.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            try {
                (c.getMethod("getUIsohValue").invoke(o) as? Number)?.toInt()?.takeIf { it in 1..100 }?.let { m["soh"] = it.toString() }
            } catch (t: Throwable) { errs += "getUIsohValue - " + err(t) }
            try {
                val g = c.getMethod("getChgConfig", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
                for ((k, key) in listOf(20 to "cc", 9 to "manu", 10 to "first")) {
                    try {
                        g.invoke(o, k, "", 2)?.toString()?.trim()
                            ?.takeIf { it.isNotEmpty() && it != "-1" && it != "NA" && it != "null" }?.let { m[key] = it }
                    } catch (t: Throwable) { errs += "getChgConfig($k) - " + err(t) }
                }
            } catch (t: Throwable) { errs += "getChgConfig - " + err(t) }
        } catch (t: Throwable) { errs += err(t) }
        apiStatus = when {
            m.isNotEmpty() && errs.isEmpty() -> tr("działa: ", "works: ") + m.keys.joinToString()
            m.isNotEmpty() -> tr("częściowo (", "partly (") + m.keys.joinToString() + "); " + errs.joinToString("; ")
            else -> tr("niedostępne: ", "unavailable: ") + errs.joinToString("; ").ifEmpty { tr("brak danych", "no data") }
        }
        apiData = m
        return m
    }

    // ---------- odczyt plikow ----------
    private class Reader {
        val bad = LinkedHashMap<String, String>()

        fun raw(path: String): String? {
            val f = File(path)
            return try {
                f.readText().trim().takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                // nie istnieje = brak wezla w tym telefonie, nie blad; istnieje a nie czyta sie = SELinux albo uprawnienia pliku
                if (f.exists()) bad[path] = e.message?.substringAfter("(")?.substringBefore(")")?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                null
            }
        }

        fun oc(n: String) = raw("$OC/$n")
        fun ps(n: String) = raw("$PS/$n")

        fun bytes(path: String): ByteArray? {
            val f = File(path)
            return try { f.readBytes().takeIf { it.isNotEmpty() } } catch (e: Exception) {
                if (f.exists()) bad[path] = e.javaClass.simpleName
                null
            }
        }
    }

    /** Wezel oplus,mms_gauge w drzewie urzadzen (na roznych SoC rozne miejsce). */
    private fun dtGauge(): File? {
        val d = File("$DT_SOC/oplus,mms_gauge")
        if (d.isDirectory) return d
        return File(DT_SOC).listFiles()?.firstOrNull { it.name.contains("mms_gauge") && it.isDirectory }
    }

    /** Wlasciwosc drzewa urzadzen: tekst albo liczby u32 (big-endian). */
    private fun dtValue(b: ByteArray): String {
        val trimmed = b.dropLastWhile { it == 0.toByte() }
        if (trimmed.isNotEmpty() && b.last() == 0.toByte() && trimmed.all { it in 32..126 || it == 0.toByte() })
            return String(trimmed.toByteArray()).replace('\u0000', ',')
        if (b.size % 4 == 0) return (0 until b.size / 4).joinToString(" ") { i ->
            (((b[4 * i].toInt() and 0xff) shl 24) or ((b[4 * i + 1].toInt() and 0xff) shl 16) or
                ((b[4 * i + 2].toInt() and 0xff) shl 8) or (b[4 * i + 3].toInt() and 0xff)).toUInt().toString()
        }
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun num(s: String?): Double? = s?.trim()?.split(Regex("[\\s,]+"))?.firstOrNull()?.toDoubleOrNull()

    private fun mah(s: String?): String? = num(s)?.let { v -> if (v <= 0) null else "${(if (v > 100_000) v / 1000 else v).toLong()} mAh" }
    private fun volt(s: String?): String? = num(s)?.let { v ->
        when { v > 100_000 -> v / 1_000_000; v > 1000 -> v / 1000; else -> v }.takeIf { it > 0 }?.let { "%.3f V".format(PiLocale.locale, it) }
    }
    private fun mvUv(s: String?): String? = num(s)?.let { v -> "${(if (v >= 100_000) v / 1000 else v).toLong()} mV" }
    private fun ma(s: String?): String? = num(s)?.let { v -> "${(if (abs(v) > 20_000) v / 1000 else v).toLong()} mA" }
    private fun pct(s: String?): String? = num(s)?.takeIf { it > 0 }?.let { "${it.toLong()} %" }
    private fun cTenth(s: String?): String? = num(s)?.let { "%.1f °C".format(PiLocale.locale, if (abs(it) > 200) it / 10 else it) }
    private fun cMilli(s: String?): String? = num(s)?.let { "%.1f °C".format(PiLocale.locale, if (abs(it) > 1000) it / 1000 else it) }
    private fun yesNo(s: String?): String? = s?.let { if (it == "1") tr("tak", "yes") else if (it == "0") tr("nie", "no") else it }
    private fun secs(s: String?): String? = num(s)?.takeIf { it > 0 }?.let { v -> val m = (v / 60).toInt(); if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }

    private class Rows {
        val l = ArrayList<Row>()
        /** Pierwsza dostepna wartosc z listy (wartosc, zrodlo). */
        fun add(label: String, vararg c: Pair<String?, String>) {
            c.firstOrNull { !it.first.isNullOrBlank() }?.let { l += Row(label, it.first!!, it.second) }
        }
    }

    fun read(): Snapshot {
        val r = Reader()
        val a = api()
        // dziennik baterii sterownika: naglowek CSV + wartosci (QMAX, FCC, SOH, RM... z ukladu pomiarowego)
        val head = r.oc("battery_log_head")?.split(',')?.map { it.trim().replace(Regex("[^A-Za-z0-9_]"), "") }
        val body = r.oc("battery_log_content")?.split(',')?.map { it.trim() }
        val log = if (head != null && body != null) head.zip(body).filter { it.first.isNotEmpty() } else emptyList()
        fun lg(k: String) = log.firstOrNull { it.first.equals(k, true) }?.second?.takeIf { it.isNotEmpty() && it != "-1" }

        val gauge = dtGauge()
        fun dt(rel: String) = gauge?.let { g -> r.bytes("${g.path}/$rel")?.let { dtValue(it) } }

        val bat = "battery"
        val health = Rows().apply {
            add(tr("Kondycja (oficjalna, jak w Ustawieniach)", "Health (official, as in Settings)"),
                a["soh"]?.let { "$it %" } to "OplusBatteryManager", pct(r.oc("battery_ui_soh")) to "battery_ui_soh")
            add(tr("SOH układu pomiarowego", "Gauge SOH"), pct(r.oc("battery_soh")) to "battery_soh", pct(lg("batt_soh")) to "battery_log")
            add(tr("Cykle ładowania", "Charge cycles"), a["cc"] to "OplusBatteryManager", r.oc("battery_cc") to "battery_cc",
                r.ps("$bat/cycle_count") to "power_supply")
            add(tr("Pojemność pełna (FCC)", "Full capacity (FCC)"), mah(r.oc("battery_fcc")) to "battery_fcc",
                mah(lg("batt_fcc")) to "battery_log", mah(r.ps("$bat/charge_full")) to "power_supply")
            add(tr("Maks. pojemność chemiczna (QMAX)", "Max chemical capacity (QMAX)"), mah(r.oc("battery_qmax")) to "battery_qmax",
                mah(lg("batt_qmax")) to "battery_log")
            add(tr("Pojemność bieżąca (RM)", "Remaining capacity (RM)"), mah(r.oc("battery_rm")) to "battery_rm", mah(lg("batt_rm")) to "battery_log")
            add(tr("Pojemność projektowa", "Design capacity"), mah(r.oc("design_capacity")) to "design_capacity",
                mah(r.ps("$bat/charge_full_design")) to "power_supply")
            add(tr("Pojemność znamionowa", "Rated capacity"), mah(dt("oplus,virtual_gauge/oplus,batt_capacity_mah")) to tr("drzewo urządzeń", "device tree"))
            val fcc = num(r.oc("battery_fcc"))?.let { if (it > 100_000) it / 1000 else it }
            val des = num(r.oc("design_capacity"))?.let { if (it > 100_000) it / 1000 else it }
            if (fcc != null && des != null && des > 0) l += Row(tr("FCC / projektowa", "FCC / design"), "%.1f %%".format(PiLocale.locale, fcc * 100 / des), tr("obliczone", "computed"))
            add(tr("Kondycja dwóch ogniw", "Dual-cell health"), r.oc("dual_cells_batt_health") to "dual_cells_batt_health")
        }.l

        val info = Rows().apply {
            add(tr("Numer seryjny", "Serial number"), r.oc("battery_sn") to "battery_sn", r.oc("batt_ic_sn") to "batt_ic_sn")
            add(tr("Data produkcji", "Manufacture date"), a["manu"] to "OplusBatteryManager", r.oc("battery_manu_date") to "battery_manu_date")
            add(tr("Pierwsze użycie", "First use"), a["first"] to "OplusBatteryManager", r.oc("battery_first_usage_date") to "battery_first_usage_date")
            add(tr("Typ baterii", "Battery type"), r.oc("battery_type") to "battery_type", r.ps("$bat/battery_type") to "power_supply")
            add(tr("Chemia (ID)", "Chemistry (ID)"), r.oc("battery_chem_id") to "battery_chem_id")
            add(tr("Układ pomiarowy", "Fuel gauge"), r.oc("gauge_type") to "gauge_type", dt("oplus,virtual_gauge/oplus,gauge_ic") to tr("drzewo urządzeń", "device tree"))
            add(tr("Typ układu (DT)", "IC type (DT)"), dt("oplus,virtual_gauge/oplus,ic_type") to tr("drzewo urządzeń", "device tree"))
            add(tr("Technologia", "Technology"), r.ps("$bat/technology") to "power_supply")
        }.l

        // strefy termiczne: port ladowania i tranzystor VOOC (jak Battery Check: *usb* / *svooc_mos*)
        var port: String? = null; var mos: String? = null; var chg: String? = null
        File("/sys/class/thermal").listFiles()?.filter { it.name.startsWith("thermal_zone") }?.sortedBy { it.name.removePrefix("thermal_zone").toIntOrNull() ?: 0 }
            ?.forEach { z ->
                val t = try { File(z, "type").readText().trim().lowercase() } catch (_: Exception) { return@forEach }
                when {
                    mos == null && t.contains("mos") -> mos = r.raw("${z.path}/temp")?.let { "${cMilli(it)} ($t)" }
                    port == null && t.contains("usb") -> port = r.raw("${z.path}/temp")?.let { "${cMilli(it)} ($t)" }
                    chg == null && (t.contains("charger") || t.startsWith("chg")) -> chg = r.raw("${z.path}/temp")?.let { "${cMilli(it)} ($t)" }
                }
            }

        val vNow = num(r.ps("$bat/voltage_now"))
        val iNow = num(r.ps("$bat/current_now"))
        val now = Rows().apply {
            add(tr("Poziom: system / układ", "Level: system / gauge"),
                listOfNotNull(r.ps("$bat/capacity"), r.oc("chip_soc")).joinToString(" / ") { "$it %" }.ifEmpty { null } to "capacity / chip_soc")
            add(tr("Napięcie baterii", "Battery voltage"), volt(r.ps("$bat/voltage_now")) to "power_supply")
            add(tr("Napięcie jałowe (OCV)", "Open-circuit voltage (OCV)"), volt(r.ps("$bat/voltage_ocv")) to "power_supply")
            add(tr("Prąd", "Current"), ma(r.ps("$bat/current_now")) to "power_supply", ma(r.oc("normal_current_now")) to "normal_current_now")
            if (vNow != null && iNow != null) {
                val v = when { vNow > 100_000 -> vNow / 1e6; vNow > 1000 -> vNow / 1000; else -> vNow }
                val i = if (abs(iNow) > 20_000) iNow / 1e6 else iNow / 1000
                l += Row(tr("Moc", "Power"), "%.2f W".format(PiLocale.locale, v * i), tr("obliczone", "computed"))
            }
            add(tr("Temperatura baterii", "Battery temperature"), cTenth(r.ps("$bat/temp")) to "power_supply")
            add(tr("Temperatura portu ładowania", "Charging port temperature"), port to "thermal_zone")
            add(tr("Temperatura VOOC MOS", "VOOC MOS temperature"), mos to "thermal_zone")
            add(tr("Temperatura ładowarki", "Charger temperature"), chg to "thermal_zone")
        }.l

        val charging = Rows().apply {
            add(tr("Technologia ładowania", "Charging technology"), r.oc("charge_technology") to "charge_technology")
            add(tr("Typ szybkiego ładowania", "Fast-charge type"), r.oc("fast_chg_type") to "fast_chg_type",
                r.oc("usb_fast_chg_type") to "usb_fast_chg_type")
            add(tr("VOOC aktywne", "VOOC active"), yesNo(r.oc("voocchg_ing")) to "voocchg_ing")
            add(tr("PPS aktywne", "PPS active"), yesNo(r.oc("ppschg_ing")) to "ppschg_ing")
            add(tr("Moc PPS", "PPS power"), r.oc("ppschg_power") to "ppschg_power")
            add(tr("Typ zasilacza", "Adapter type"), r.ps("usb/real_type") to "usb/real_type", r.ps("usb/usb_type") to "usb/usb_type")
            add(tr("Napięcie USB", "USB voltage"), volt(r.ps("usb/voltage_now")) to "usb")
            add(tr("Prąd wejściowy USB", "USB input current"), ma(r.ps("usb/input_current_now")) to "usb", ma(r.ps("usb/current_now")) to "usb")
            add("USB PD", yesNo(r.ps("usb/pd_active")) to "usb/pd_active")
            add(tr("Do pełna (wg systemu)", "To full (system)"), secs(r.ps("$bat/time_to_full_avg")) to "power_supply")
        }.l

        val thr = Rows().apply {
            add(tr("Próg niskiego napięcia (vbat_uv)", "Under-voltage threshold (vbat_uv)"), mvUv(r.oc("vbat_uv")) to "vbat_uv")
            add(tr("Progi odcięcia deep_spec,uv_thr", "Cut-off thresholds deep_spec,uv_thr"),
                dt("deep_spec,uv_thr")?.split(' ')?.joinToString(" / ") { "$it mV" } to tr("drzewo urządzeń", "device tree"))
            add("deep_spec,term_coeff", dt("deep_spec,term_coeff") to tr("drzewo urządzeń", "device tree"))
        }.l

        val sections = listOf(
            Section(tr("Kondycja", "Health"), health),
            Section(tr("Bateria", "Battery"), info),
            Section(tr("Teraz", "Now"), now),
            Section(tr("Ładowanie", "Charging"), charging),
            Section(tr("Progi", "Thresholds"), thr),
        ).filter { it.rows.isNotEmpty() }

        val roots = listOf(OC, "$PS/$bat", "$DT_SOC/…mms_gauge").map { p ->
            p to (if (p.endsWith("mms_gauge")) gauge != null else File(p).isDirectory)
        }
        return Snapshot(sections, r.bad.toList(), roots, apiStatus, log)
    }
}
