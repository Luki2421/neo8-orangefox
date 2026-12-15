package pl.luki.frankenflasher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Jasnosc AOD panelu Oplusa w miksie Franken (system AOSP + vendor ColorOS).
 *
 * W AOD (tryb LP1) panel swieci wlasna jasnoscia: aod_light_mode 0 = 50 nitow, 1 = 10 nitow, a kernel pomija wtedy
 * jasnosc od systemu ("aod state is true, filter backlight"). ColorOS i Evolution X na Ace 6T (sterownik czujnikow)
 * ustawiaja tryb wedlug czujnika qti.sensor.lux_aod (0 = ciemno, 1 = jasno). W miksie vendor jest z ColorOS i nikt tego
 * nie robil - AOD zawsze 50 nitow, takze w ciemnym pokoju (RMX8899, 2026-12-06).
 *
 * Przy wylaczonym ekranie (telefon nieinteraktywny, AOD wlaczone) aplikacja slucha lux_aod i ustawia wlasciwosc
 * [PROP] na 0/1; init (product/etc/init/franken-aod.rc) zapisuje ja do [NODE]. Ten sam czujnik czyta SystemUI dla
 * pierwszych 4 s AOD (ekran jeszcze ON) - tabela dozeBrightnessSensorValueToBrightness w displayconfig Frankena - wiec
 * obie fazy maja te sama jasnosc. Brak odczytu w [FALLBACK_MS] = 10 nitow (jak domyslna jasnosc AOD w nakladce).
 * Dziala w procesie uslugi PowerInsight (dziala zawsze), tylko gdy franken.prop ma aod_light=1.
 */
internal object AodLight {
    private const val TAG = "FrankenAod"
    const val SENSOR = "qti.sensor.lux_aod"
    const val PROP = "vendor.franken.aod_light"
    const val NODE = "/sys/kernel/oplus_display/aod_light_mode_set"
    private const val FALLBACK_MS = 1500L
    private const val FLUSH_MS = 1200L
    private const val SLOW_US = 1_000_000          // czujnik ciagly wake-up: probka co 1 s
    private const val BATCH_US = 10_000_000        // ... i wybudzenie najwyzej co 10 s
    const val MODE_HIGH = 0   // 50 nitow
    const val MODE_LOW = 1    // 10 nitow

    @Volatile private var started = false
    private var app: Context? = null
    private var sm: SensorManager? = null
    private var sensor: Sensor? = null
    private var pm: PowerManager? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var registered = false   // tylko na watku handlera
    private var regAt = 0L
    @Volatile private var events = 0L
    @Volatile private var sets = 0L
    @Volatile private var lastValue = Float.NaN
    @Volatile private var lastAt = 0L
    @Volatile private var lastMode = -1
    @Volatile private var lastSetAt = 0L
    @Volatile private var lastError: String? = null

    /** Miks Franken z jasnoscia AOD (franken.prop: aod_light=1). */
    fun available(ctx: Context): Boolean = FrankenConf.present(ctx) && FrankenConf.read()["aod_light"] == "1"

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            events++
            val v = e.values.firstOrNull() ?: return
            lastValue = v
            lastAt = System.currentTimeMillis()
            setMode(if (v >= 0.5f) MODE_HIGH else MODE_LOW, "czujnik $v")
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { update() }
    }

    private val fallback = Runnable {
        if (registered && lastAt < regAt) setMode(MODE_LOW, "brak odczytu czujnika")
    }

    private val flush = Runnable { if (registered) try { sm?.flush(listener) } catch (_: Exception) {} }

    /** Tryb raportowania czujnika do dumpsys: ciagly wake-up to stale wybudzenia (wtedy paczki). */
    private fun sensorKind(s: Sensor?): String = if (s == null) "-" else when (s.reportingMode) {
        Sensor.REPORTING_MODE_CONTINUOUS -> "ciagly"
        Sensor.REPORTING_MODE_ON_CHANGE -> "przy_zmianie"
        Sensor.REPORTING_MODE_ONE_SHOT -> "jednorazowy"
        else -> "specjalny"
    } + if (s.isWakeUpSensor) "+wakeup" else ""

    /** Z uslugi PowerInsight: watek i nasluch ekranu. */
    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        val c = ctx.applicationContext ?: return
        if (!available(c)) return
        started = true
        try {
            app = c
            sm = c.getSystemService(SensorManager::class.java)
            pm = c.getSystemService(PowerManager::class.java)
            sensor = sm?.getSensorList(Sensor.TYPE_ALL)?.filter { it.stringType == SENSOR }
                ?.let { l -> l.firstOrNull { it.isWakeUpSensor } ?: l.firstOrNull() }
            val t = HandlerThread("FrankenAod").apply { start() }
            thread = t
            val h = Handler(t.looper)
            handler = h
            val f = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(receiver, f, null, h, Context.RECEIVER_NOT_EXPORTED)
            else c.registerReceiver(receiver, f, null, h)
            h.post { update() }
            Log.i(TAG, "start: czujnik ${sensor?.name ?: "brak"}, $PROP -> $NODE")
        } catch (e: Exception) {
            Log.w(TAG, "start: $e")
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        try { app?.unregisterReceiver(receiver) } catch (_: Exception) {}
        val h = handler
        if (h != null) h.post {
            h.removeCallbacks(flush)
            h.removeCallbacks(fallback)
            if (registered) try { sm?.unregisterListener(listener) } catch (_: Exception) {}
            registered = false
        }
        thread?.quitSafely()
        handler = null
        thread = null
    }

    /** AOD wlaczone w ustawieniach; brak wpisu = domyslna wartosc systemu (config_dozeAlwaysOnEnabled), jak w AOSP. */
    private fun aodOn(c: Context): Boolean = try {
        Settings.Secure.getInt(c.contentResolver, "doze_always_on", if (aodDefault()) 1 else 0) != 0
    } catch (_: Exception) { aodDefault() }

    private fun aodDefault(): Boolean = try {
        val r = android.content.res.Resources.getSystem()
        val id = r.getIdentifier("config_dozeAlwaysOnEnabled", "bool", "android")
        id == 0 || r.getBoolean(id)
    } catch (_: Exception) { true }

    private fun update() {
        val c = app ?: return
        val h = handler ?: return
        val dozing = pm?.isInteractive == false && aodOn(c)
        if (dozing && !registered) {
            val s = sensor
            // czujnik wake-up budzi procesor przy kazdym zdarzeniu. "Przy zmianie" (0/1 jak w ColorOS) budzi tylko przy
            // przejsciu ciemno/jasno - bez zmian. Gdyby byl ciagly, budzilby co 200 ms: wtedy probka co 1 s w paczkach
            // co najwyzej co BATCH_US, a pierwszy odczyt przez flush przed FALLBACK_MS
            val batch = s != null && s.isWakeUpSensor && s.reportingMode == Sensor.REPORTING_MODE_CONTINUOUS
            registered = s != null && try {
                if (batch) sm?.registerListener(listener, s, SLOW_US, BATCH_US, h) == true
                else sm?.registerListener(listener, s, SensorManager.SENSOR_DELAY_NORMAL, h) == true
            } catch (e: Exception) {
                Log.w(TAG, "rejestracja: $e"); false
            }
            regAt = System.currentTimeMillis()
            if (registered && batch) h.postDelayed(flush, FLUSH_MS)
            if (registered) h.postDelayed(fallback, FALLBACK_MS) else setMode(MODE_LOW, "brak czujnika $SENSOR")
        } else if (!dozing && registered) {
            h.removeCallbacks(flush)
            h.removeCallbacks(fallback)
            try { sm?.unregisterListener(listener) } catch (_: Exception) {}
            registered = false
        }
    }

    private fun setMode(mode: Int, why: String) {
        if (mode == lastMode && lastError == null) return
        try {
            Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java)
                .invoke(null, PROP, mode.toString())
            lastMode = mode
            lastSetAt = System.currentTimeMillis()
            lastError = null
            sets++
            Log.i(TAG, "AOD ${if (mode == MODE_HIGH) "50" else "10"} nitow ($why)")
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            lastError = cause.toString()
            Log.w(TAG, "ustawienie $PROP=$mode: $cause")
        }
    }

    private fun node(): String = try { File(NODE).readText().trim() } catch (_: Exception) { "?" }

    private fun time(t: Long): String = if (t <= 0) "-" else SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(t))

    private fun nits(mode: String?): String = when (mode) { "0" -> "50 nitow"; "1" -> "10 nitow"; else -> "?" }

    /** Opis stanu do logu aplikacji. */
    fun status(): String = "czujnik ${sensor?.name ?: "brak"}, ostatni odczyt ${if (lastAt > 0) "${if (lastValue >= 0.5f) "jasno" else "ciemno"} o ${time(lastAt)}" else "-"}, " +
        "ustawien $sets${if (lastSetAt > 0) " (ostatnie ${time(lastSetAt)})" else ""}, panel: ${nits(node())}" +
        (lastError?.let { ", BLAD: $it" } ?: "")

    /** Do dumpsys uslugi PowerInsight (skrypty diagnozy). */
    fun dumpState(pw: PrintWriter) {
        pw.println("FrankenAod watek=$started czujnik=${sensor?.name ?: "-"} raport=${sensorKind(sensor)} nasluch=$registered odczytow=$events " +
            "ostatni=${if (lastAt > 0) "$lastValue o ${time(lastAt)}" else "-"} tryb=$lastMode ustawien=$sets " +
            "panel=${node()} blad=${lastError ?: "-"}")
    }
}
