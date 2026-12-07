package pl.luki.frankenflasher

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Test czujnikow swiatla w miksie Franken (automatyczna jasnosc pod systemem AOSP).
 *
 * Na RMX8899 z PenguinOS czujnik z pliku displayconfig (qti.sensor.high_pwm_rgb, pod ekranem) daje odczyt tylko przy
 * wlaczeniu (2026-12-02: jeden odczyt po wlaczeniu ekranu, potem cisza mimo zakrycia i silnego swiatla). DerpFest
 * obchodzil to w frameworku: co 3 s bez zdarzen rejestrowal czujnik od nowa. Test sprawdza:
 *  - wszystkie czujniki swiatla Oplusa (nazwa, tryb raportowania, zdarzenia w fazach: normalnie / zakryty / swiatlo),
 *    ktory nadaje strumieniem i ktora wartosc idzie za swiatlem (kandydat zamiast high_pwm_rgb),
 *  - czy high_pwm_rgb daje NOWY odczyt (nowy znacznik czasu z HAL - trafia do wszystkich klientow, takze do systemu)
 *    po: flush, zmianie czestotliwosci (drugi klient na chwile szybciej), ponownej rejestracji przy wlaczonej
 *    automatycznej jasnosci i - na koniec - ponownej rejestracji przy wylaczonej (wtedy HAL wlacza czujnik od nowa).
 * Wynik: /sdcard/FrankenFlasher/czujniki_swiatla_<czas>.txt. Wibracje mowia uzytkownikowi, co robic.
 */
internal class LightProbe(private val ctx: Context, private val log: (String) -> Unit) {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("LightProbe").apply { start() }
    private val handler = Handler(thread.looper)
    private val t0 = SystemClock.elapsedRealtimeNanos()
    private val lock = Any()
    @Volatile private var phase = "start"

    private class Ev(val at: Long, val ts: Long, val v: FloatArray, val phase: String, val fresh: Boolean)

    private inner class Rec(val s: Sensor) : SensorEventListener2 {
        val ev = ArrayList<Ev>()
        var flushes = 0
        var lastTs = Long.MIN_VALUE
        var regAt = 0L
        val regs = ArrayList<Long>()
        override fun onSensorChanged(e: SensorEvent) {
            val now = SystemClock.elapsedRealtimeNanos()
            synchronized(lock) {
                // nowy odczyt z HAL: znacznik czasu nowszy od wszystkich dotychczasowych i od chwili rejestracji
                // (przy rejestracji SensorService odsyla ostatnie zdarzenie z pamieci - to nie jest nowy odczyt)
                val fresh = e.timestamp > lastTs && e.timestamp >= regAt - 20_000_000L
                if (e.timestamp > lastTs) lastTs = e.timestamp
                ev += Ev(now, e.timestamp, e.values.copyOf(), phase, fresh)
            }
        }
        override fun onAccuracyChanged(s: Sensor, a: Int) {}
        override fun onFlushCompleted(s: Sensor) { synchronized(lock) { flushes++ } }
        fun register(periodUs: Int) {
            regAt = SystemClock.elapsedRealtimeNanos()
            synchronized(lock) { regs += regAt }
            sm.registerListener(this, s, periodUs, 0, handler)
        }
        fun unregister() = sm.unregisterListener(this)
    }

    private val recs = ArrayList<Rec>()
    private val phases = ArrayList<Triple<String, Long, Long>>()   // nazwa, poczatek, koniec (elapsedRealtimeNanos)

    private fun sec(t: Long) = String.format(Locale.ROOT, "%.2f", (t - t0) / 1e9)
    private fun num(x: Float) = if (x == x.toLong().toFloat() && kotlin.math.abs(x) < 1e7) x.toLong().toString() else String.format(Locale.ROOT, "%.3f", x)

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    private fun vibrate(times: Int, ms: Long = 180) {
        try {
            val v = vibrator()
            repeat(times) {
                v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                Thread.sleep(ms + 350)
            }
        } catch (_: Exception) {}
    }

    /** Faza [name] przez [seconds] s; [body] (opcjonalnie) wykonywane w trakcie. */
    private fun runPhase(name: String, seconds: Int, body: ((Long) -> Unit)? = null) {
        val start = SystemClock.elapsedRealtimeNanos()
        phase = name
        val end = start + seconds * 1_000_000_000L
        if (body == null) Thread.sleep(seconds * 1000L) else body(end)
        while (SystemClock.elapsedRealtimeNanos() < end) Thread.sleep(50)
        phases += Triple(name, start, SystemClock.elapsedRealtimeNanos())
        phase = "przerwa"
    }

    private fun autoOn(): Boolean = try {
        Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    } catch (_: Exception) { false }

    private fun setAuto(on: Boolean): Boolean = try {
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            if (on) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
    } catch (_: Exception) { false }

    private fun describe(s: Sensor): String {
        val mode = when (s.reportingMode) {
            Sensor.REPORTING_MODE_CONTINUOUS -> "ciagly"
            Sensor.REPORTING_MODE_ON_CHANGE -> "przy zmianie"
            Sensor.REPORTING_MODE_ONE_SHOT -> "jednorazowy"
            Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "specjalny"
            else -> "?"
        }
        return "${s.stringType} | \"${s.name}\" (${s.vendor}) typ ${s.type}, tryb: $mode, minDelay ${s.minDelay} us, maxDelay ${s.maxDelay} us, " +
            "zakres ${num(s.maximumRange)}, rozdz. ${num(s.resolution)}, fifo ${s.fifoMaxEventCount}${if (s.isWakeUpSensor) ", wake-up" else ""}"
    }

    fun run(): File {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        val out = File(Environment.getExternalStorageDirectory(), "FrankenFlasher/czujniki_swiatla_$ts.txt")
        out.parentFile?.mkdirs()
        val sb = StringBuilder()
        val all = sm.getSensorList(Sensor.TYPE_ALL)
        // czujniki swiatla Oplusa; z par budzacy/zwykly tylko zwykly (test idzie przy wlaczonym ekranie)
        val cand = all.filter { s -> RX.containsMatchIn(s.stringType ?: "") || RX.containsMatchIn(s.name ?: "") }
            .filter { it.type != Sensor.TYPE_PROXIMITY }
            .groupBy { "${it.stringType}|${it.name}" }.values.map { g -> g.firstOrNull { !it.isWakeUpSensor } ?: g.first() }
        val hpSensor = cand.firstOrNull { it.stringType == HIGH_PWM && !it.isWakeUpSensor } ?: cand.firstOrNull { it.stringType == HIGH_PWM }
        val autoStart = autoOn()
        sb.appendLine("Franken - test czujnikow swiatla ($ts)")
        sb.appendLine("model ${Build.MODEL} (${Build.DEVICE}), system ${Build.DISPLAY}, Android ${Build.VERSION.RELEASE}")
        sb.appendLine("automatyczna jasnosc na starcie: ${if (autoStart) "wlaczona (system trzyma $HIGH_PWM)" else "wylaczona"}; zapis ustawien: ${Settings.System.canWrite(ctx)}")
        sb.appendLine("czasy: sekundy od startu testu; NOWY = nowy odczyt z HAL (nowy znacznik czasu), pamiec = ostatni odczyt odeslany przy rejestracji")
        sb.appendLine()
        sb.appendLine("== czujniki swiatla (${cand.size})")
        cand.forEach { sb.appendLine(describe(it)) }
        if (hpSensor == null) sb.appendLine("UWAGA: brak $HIGH_PWM")
        log(tr("Test czujnika swiatla: ${cand.size} czujnikow, automatyczna jasnosc ${if (autoStart) "wlaczona" else "wylaczona"}",
            "Light sensor test: ${cand.size} sensors, auto brightness ${if (autoStart) "on" else "off"}",
            "Тест датчика света: ${cand.size} датчиков, автояркость ${if (autoStart) "вкл" else "выкл"}"))

        // podtrzymanie czujnika (LuxKeepalive) zmienialoby wyniki - wstrzymane na czas testu
        val kaWasPaused = LuxKeepalive.paused
        LuxKeepalive.paused = true
        try {
            Thread.sleep(400)
            for (s in cand) {
                val r = Rec(s)
                recs += r
                // high_pwm z ta sama czestotliwoscia co system (250 ms) - bez zmiany konfiguracji w HAL
                r.register(if (s == hpSensor) 250_000 else 200_000)
            }
        } catch (e: Throwable) {
            // bez tego podtrzymanie zostaloby wstrzymane do restartu aplikacji
            recs.forEach { it.unregister() }
            thread.quitSafely()
            LuxKeepalive.paused = kaWasPaused
            throw e
        }
        val hp = recs.firstOrNull { it.s == hpSensor }
        try {
            fun step(msgPl: String, msgEn: String, vib: Int, vibMs: Long = 180) {
                log(tr("Test czujnika swiatla: $msgPl", "Light sensor test: $msgEn", "Тест датчика света: $msgEn"))
                vibrate(vib, vibMs)
            }
            step("1 wibracja - trzymaj normalnie (10 s)", "1 vibration - hold normally (10 s)", 1)
            runPhase("normalnie", 10)
            step("2 wibracje - zakryj dlonia gore ekranu (10 s)", "2 vibrations - cover the top of the screen (10 s)", 2)
            runPhase("zakryty", 10)
            step("3 wibracje - poswiec mocno w gore ekranu (10 s)", "3 vibrations - shine a bright light on the top of the screen (10 s)", 3)
            runPhase("swiatlo", 10)
            step("dluga wibracja - normalnie (10 s)", "long vibration - normal (10 s)", 1, 800)
            runPhase("normalnie2", 10)
            if (hp != null) {
                step("4 wibracje - machaj dlonia nad gora ekranu (zakrywaj i odkrywaj co sekunde) az do 2 dlugich wibracji",
                    "4 vibrations - wave your hand over the top of the screen (cover/uncover every second) until 2 long vibrations", 4)
                // flush co 1 s
                runPhase("flush", 8) { end ->
                    while (SystemClock.elapsedRealtimeNanos() < end - 500_000_000L) { sm.flush(hp); Thread.sleep(1000) }
                }
                // drugi klient na 0,3 s z czestotliwoscia 20 Hz - HAL dostaje nowa konfiguracje (batch) i wraca do 250 ms
                val hp2 = Rec(hp.s)
                runPhase("czestotliwosc", 8) { end ->
                    while (SystemClock.elapsedRealtimeNanos() < end - 500_000_000L) {
                        hp2.register(50_000); Thread.sleep(300); hp2.unregister(); Thread.sleep(700)
                    }
                }
                // ponowna rejestracja przy wlaczonym systemie (HAL nie wylacza czujnika, gdy system go trzyma)
                runPhase("ponowna_rejestracja", 8) { end ->
                    while (SystemClock.elapsedRealtimeNanos() < end - 500_000_000L) {
                        hp.unregister(); Thread.sleep(80); hp.register(250_000); Thread.sleep(920)
                    }
                }
                // bez automatycznej jasnosci: system zwalnia czujnik, kazda rejestracja wlacza go w HAL od nowa
                if (autoStart && Settings.System.canWrite(ctx) && setAuto(false)) {
                    log(tr("Test czujnika swiatla: na chwile wylaczam automatyczna jasnosc", "Light sensor test: auto brightness off for a moment",
                        "Тест датчика света: автояркость ненадолго выключена"))
                    hp.unregister()
                    Thread.sleep(1500)
                    runPhase("bez_auto_jasnosci", 9) { end ->
                        while (SystemClock.elapsedRealtimeNanos() < end - 600_000_000L) {
                            hp.register(250_000); Thread.sleep(1200); hp.unregister(); Thread.sleep(300)
                        }
                    }
                    setAuto(true)
                    hp.register(250_000)
                } else sb.appendLine("(proba bez automatycznej jasnosci pominieta: ${if (!autoStart) "automatyczna jasnosc byla wylaczona" else "brak zapisu ustawien"})")
            }
            vibrate(2, 800)
        } finally {
            recs.forEach { it.unregister() }
            if (autoStart && !autoOn()) setAuto(true)
            thread.quitSafely()
            LuxKeepalive.paused = kaWasPaused
        }
        report(sb, hp)
        out.writeText(sb.toString())
        return out
    }

    private fun report(sb: StringBuilder, hp: Rec?) {
        val evs = synchronized(lock) { recs.associateWith { r -> r.ev.toList() } }
        sb.appendLine()
        sb.appendLine("== fazy")
        phases.forEach { (n, a, b) -> sb.appendLine("$n: ${sec(a)} - ${sec(b)} s") }
        // podsumowanie: nowe odczyty na faze i srednie wartosci (tylko nowe odczyty)
        sb.appendLine()
        sb.appendLine("== podsumowanie (nowe odczyty z HAL w fazie; srednia wartosci [0..9])")
        for (r in recs) {
            val e = evs[r] ?: emptyList()
            sb.appendLine("-- ${r.s.stringType} \"${r.s.name}\": zdarzen ${e.size}, nowych ${e.count { it.fresh }}, flush ${r.flushes}")
            for ((n, a, b) in phases) {
                val f = e.filter { it.phase == n && it.fresh }
                val dur = (b - a) / 1e9
                if (f.isEmpty()) { sb.appendLine("   $n: 0 nowych"); continue }
                val k = minOf(10, f.minOf { it.v.size })
                val means = (0 until k).joinToString(" ") { i -> num(f.map { it.v[i] }.average().toFloat()) }
                sb.appendLine("   $n: ${f.size} nowych (${String.format(Locale.ROOT, "%.1f", f.size / dur)}/s), srednie: $means")
            }
            // ktora wartosc idzie za swiatlem: stosunek sredniej "swiatlo" do "zakryty"
            val cov = e.filter { it.phase == "zakryty" && it.fresh }
            val lit = e.filter { it.phase == "swiatlo" && it.fresh }
            if (cov.isNotEmpty() && lit.isNotEmpty()) {
                val k = minOf(cov.minOf { it.v.size }, lit.minOf { it.v.size })
                val ranked = (0 until k).map { i ->
                    val c = cov.map { it.v[i] }.average(); val l = lit.map { it.v[i] }.average()
                    Triple(i, c, l)
                }.filter { it.third > 0 }.sortedByDescending { it.third / maxOf(it.second, 0.01) }.take(3)
                sb.appendLine("   za swiatlem (swiatlo/zakryty): " + ranked.joinToString("; ") { (i, c, l) ->
                    "[$i] ${num(c.toFloat())} -> ${num(l.toFloat())}" })
            }
        }
        // high_pwm: wszystkie zdarzenia
        if (hp != null) {
            sb.appendLine()
            sb.appendLine("== $HIGH_PWM - wszystkie zdarzenia (czas | faza | NOWY/pamiec | znacznik HAL s | lux, ?, flagi, DBV, R, G, B, C)")
            for (e in evs[hp] ?: emptyList()) sb.appendLine("${sec(e.at)} | ${e.phase} | ${if (e.fresh) "NOWY" else "pamiec"} | " +
                "${String.format(Locale.ROOT, "%.3f", e.ts / 1e9)} | ${e.v.take(8).joinToString(", ") { num(it) }}")
        }
        // pozostale: do 12 zdarzen na faze
        for (r in recs) {
            if (r === hp) continue
            val e = evs[r] ?: continue
            if (e.isEmpty()) continue
            sb.appendLine()
            sb.appendLine("== ${r.s.stringType} \"${r.s.name}\" - probka zdarzen (do 12 na faze; wartosci [0..15])")
            for (n in phases.map { it.first }) {
                val f = e.filter { it.phase == n }
                if (f.isEmpty()) continue
                val step = maxOf(1, f.size / 12)
                f.filterIndexed { i, _ -> i % step == 0 }.take(12).forEach { x ->
                    sb.appendLine("${sec(x.at)} | $n | ${if (x.fresh) "NOWY" else "pamiec"} | ${x.v.take(16).joinToString(", ") { num(it) }}")
                }
            }
        }
        // wynik
        sb.appendLine()
        sb.appendLine("================ WYNIK ================")
        if (hp != null) {
            val e = evs[hp] ?: emptyList()
            for (n in listOf("normalnie", "zakryty", "swiatlo", "normalnie2", "flush", "czestotliwosc", "ponowna_rejestracja", "bez_auto_jasnosci")) {
                if (phases.none { it.first == n }) continue
                val f = e.filter { it.phase == n && it.fresh }
                sb.appendLine("$HIGH_PWM, $n: nowych odczytow ${f.size}" +
                    (if (f.isNotEmpty()) ", lux: " + f.take(10).joinToString(" ") { num(it.v[0]) } else ""))
            }
            // opoznienie pierwszego nowego odczytu po kazdej rejestracji bez automatycznej jasnosci (HAL wlacza czujnik)
            val ph = phases.firstOrNull { it.first == "bez_auto_jasnosci" }
            if (ph != null) {
                val regs = synchronized(lock) { hp.regs.filter { it in ph.second..ph.third } }
                val lat = regs.mapIndexedNotNull { i, r ->
                    val next = regs.getOrNull(i + 1) ?: ph.third
                    e.firstOrNull { it.fresh && it.at in r..next }?.let { (it.at - r) / 1_000_000 }
                }
                sb.appendLine("bez automatycznej jasnosci: rejestracji ${regs.size}, z nowym odczytem ${lat.size}" +
                    (if (lat.isNotEmpty()) ", opoznienie ${lat.minOrNull()}-${lat.maxOrNull()} ms (mediana ${lat.sorted()[lat.size / 2]} ms)" else ""))
            }
        }
        for (r in recs) {
            if (r === hp) continue
            val f = (evs[r] ?: emptyList()).filter { it.phase in setOf("normalnie", "normalnie2") && it.fresh }
            val dur = phases.filter { it.first in setOf("normalnie", "normalnie2") }.sumOf { (it.third - it.second) / 1e9 }
            if (dur > 0 && f.size / dur >= 1.0) sb.appendLine("nadaje strumieniem: ${r.s.stringType} \"${r.s.name}\" ~${String.format(Locale.ROOT, "%.1f", f.size / dur)}/s")
        }
    }

    companion object {
        const val HIGH_PWM = "qti.sensor.high_pwm_rgb"
        private val RX = Regex("(?i)light|lux|als|rgb|cct|pwm|wise|flicker")
    }
}
