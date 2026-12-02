package pl.luki.frankenflasher

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import java.io.File

/** /product/etc/franken.prop - ustawienia miksu Franken dla wbudowanego Franken Flashera (klucz=wartosc). */
internal object FrankenConf {
    private const val CONF = "/product/etc/franken.prop"

    fun isSystem(ctx: Context): Boolean = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

    /** Aplikacja systemowa w miksie Franken (Franken zapisal franken.prop). */
    fun present(ctx: Context): Boolean = isSystem(ctx) && File(CONF).isFile

    fun read(): Map<String, String> = try {
        File(CONF).readLines().mapNotNull { l ->
            val s = l.trim()
            if (s.isEmpty() || s.startsWith("#") || '=' !in s) null else s.substringBefore('=').trim() to s.substringAfter('=').trim()
        }.toMap()
    } catch (_: Exception) { emptyMap() }
}

/**
 * Automatyczna jasnosc w miksie Franken (system AOSP + vendor ColorOS): podtrzymanie czujnika swiatla.
 *
 * Czujnik z pliku displayconfig (qti.sensor.high_pwm_rgb, tcs3720 pod ekranem) daje odczyt tylko przy wlaczeniu, a potem
 * milczy mimo zmian swiatla - jasnosc ustawia sie raz po wlaczeniu ekranu i stoi (RMX8899 z PenguinOS, 2026-12-02).
 * Test czujnikow (LightProbe, 2026-12-02 19:19): flush i ponowna rejestracja nic nie daja, natomiast zmiana
 * czestotliwosci przez drugiego klienta (rejestracja z 50 ms na 0,3 s obok systemu z 250 ms) daje za kazdym razem nowy
 * pomiar - 12 nowych odczytow w 8 s, lux zgodne z machaniem dlonia (7,5 <-> 60). HAL rozsyla go wszystkim klientom
 * czujnika, wiec dostaje go tez AutomaticBrightnessController systemu. DerpFest robil podobnie w frameworku (co 3 s bez
 * zdarzen rejestrowal czujnik od nowa); PenguinOS tego nie ma.
 *
 * Gdy ekran jest wlaczony i automatyczna jasnosc wlaczona: co [PERIOD_MS] krotka rejestracja ([BURST_MS], [FAST_US]).
 * Przy wylaczonym ekranie albo recznej jasnosci nic nie robi (system wtedy nie trzyma czujnika - samo nasze wlaczanie
 * tylko mierzyloby na prozno). "Wlaczony ekran" = stan wyswietlacza ON (DisplayManager), nie tylko isInteractive:
 * przy rozmowie ekran gasi czujnik zblizeniowy, a telefon zostaje interaktywny - wtedy tez nic nie robi. Proces aplikacji jest staly (android:persistent - aplikacja systemowa w miksie),
 * start w [FrankenApp]. Dziala tylko w miksie Franken z czujnikiem i lux_keepalive != 0 w franken.prop.
 */
internal object LuxKeepalive {
    private const val TAG = "FrankenLux"
    const val SENSOR = "qti.sensor.high_pwm_rgb"
    const val PERIOD_MS = 1500L
    private const val BURST_MS = 250L
    private const val FAST_US = 50_000
    private const val PREF = "luxKeepalive"

    @Volatile private var started = false
    @Volatile var paused = false
        set(v) { field = v; refresh() }
    @Volatile var cycles = 0L
        private set
    @Volatile var events = 0L
        private set
    private var app: Context? = null
    private var sm: SensorManager? = null
    private var hp: Sensor? = null
    private var handler: Handler? = null
    private var dm: DisplayManager? = null
    private var running = false   // tylko na watku handlera

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) update() }
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) { events++ }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun sensor(ctx: Context): Sensor? = try {
        ctx.getSystemService(SensorManager::class.java)?.getSensorList(Sensor.TYPE_ALL)
            ?.filter { it.stringType == SENSOR }?.let { l -> l.firstOrNull { !it.isWakeUpSensor } ?: l.firstOrNull() }
    } catch (_: Exception) { null }

    /** Miks Franken z czujnikiem high_pwm_rgb w pliku displayconfig (franken.prop: lux_keepalive != 0). */
    fun available(ctx: Context): Boolean =
        FrankenConf.present(ctx) && FrankenConf.read()["lux_keepalive"] != "0" && sensor(ctx) != null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("franken_lux", Context.MODE_PRIVATE)
    fun isOn(ctx: Context): Boolean = try { prefs(ctx).getBoolean(PREF, true) } catch (_: Exception) { true }
    fun set(ctx: Context, on: Boolean) {
        try { prefs(ctx).edit().putBoolean(PREF, on).apply() } catch (_: Exception) {}
        start(ctx)
        refresh()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        val c = ctx.applicationContext ?: return
        if (!available(c)) return
        started = true
        try {
            app = c
            sm = c.getSystemService(SensorManager::class.java)
            hp = sensor(c)
            val t = HandlerThread("FrankenLux").apply { start() }
            val h = Handler(t.looper)
            handler = h
            dm = c.getSystemService(DisplayManager::class.java)
            dm?.registerDisplayListener(displayListener, h)
            val f = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(receiver, f, null, h, Context.RECEIVER_NOT_EXPORTED)
            else c.registerReceiver(receiver, f, null, h)
            c.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false,
                object : ContentObserver(h) { override fun onChange(selfChange: Boolean) { update() } })
            h.post { update() }
            Log.i(TAG, "start: $SENSOR, co $PERIOD_MS ms przy wlaczonym ekranie i automatycznej jasnosci")
        } catch (e: Exception) {
            Log.w(TAG, "start: $e")
        }
    }

    fun refresh() { handler?.post { update() } }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { update() }
    }

    private fun update() {
        val c = app ?: return
        val h = handler ?: return
        val want = try {
            val st = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state
            val screenOn = if (st != null) st == Display.STATE_ON || st == Display.STATE_VR
                else c.getSystemService(PowerManager::class.java)?.isInteractive == true
            !paused && isOn(c) && screenOn &&
                Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } catch (_: Exception) { false }
        if (want && !running) {
            running = true
            h.removeCallbacks(tick)
            h.post(tick)
            Log.i(TAG, "wlaczone (ekran wlaczony, automatyczna jasnosc) - cykli $cycles, odczytow $events")
        } else if (!want && running) {
            running = false
            h.removeCallbacks(tick)
            h.removeCallbacks(release)
            release.run()
            Log.i(TAG, "wstrzymane (ekran/jasnosc reczna/przelacznik/test) - cykli $cycles, odczytow $events")
        }
    }

    private val release = Runnable { try { sm?.unregisterListener(listener) } catch (_: Exception) {} }

    private val tick = object : Runnable {
        override fun run() {
            val h = handler ?: return
            if (!running) return
            try {
                val s = hp
                if (s != null && sm?.registerListener(listener, s, FAST_US, 0, h) == true) cycles++
            } catch (e: Exception) {
                Log.w(TAG, "rejestracja: $e")
            }
            h.postDelayed(release, BURST_MS)
            h.postDelayed(this, PERIOD_MS)
        }
    }

    /** Opis stanu do logu aplikacji. */
    fun status(ctx: Context): String = "przelacznik ${if (isOn(ctx)) "wlaczony" else "wylaczony"}, cykli $cycles, odczytow $events" +
        (if (paused) ", wstrzymane (test czujnika)" else "")
}

/** Proces aplikacji (staly w miksie Franken - android:persistent): start podtrzymania czujnika swiatla. */
class FrankenApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try { LuxKeepalive.start(this) } catch (_: Throwable) {}
    }
}
