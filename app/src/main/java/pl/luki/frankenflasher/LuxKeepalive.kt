package pl.luki.frankenflasher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
 * przy rozmowie ekran gasi czujnik zblizeniowy, a telefon zostaje interaktywny - wtedy tez nic nie robi.
 *
 * Dziala w usludze pierwszoplanowej [LuxService] (od 2.8.7). Wczesniej (2.8.5-2.8.6) proces trzymal android:persistent,
 * ale Android nie pozwala aktualizowac aplikacji stalej ("Persistent apps are not updateable"). Proces w tle bez uslugi
 * nie wystarcza: po minucie w tle UID jest "bezczynny" i SensorService odcina mu czujniki (od Androida 9), a zamrazarka
 * zatrzymuje proces. Dziala tylko w miksie Franken z czujnikiem i lux_keepalive != 0 w franken.prop.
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
    @Volatile var serviceRunning = false
    @Volatile private var lastLux = Float.NaN
    @Volatile private var lastAt = 0L
    @Volatile private var lastChange = ""
    private var app: Context? = null
    private var sm: SensorManager? = null
    private var hp: Sensor? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var dm: DisplayManager? = null
    private var observer: ContentObserver? = null
    private var running = false   // tylko na watku handlera

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) update() }
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            events++
            lastLux = e.values.firstOrNull() ?: Float.NaN
            lastAt = System.currentTimeMillis()
        }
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
    /** Przed pierwszym odblokowaniem ustawienia aplikacji sa niedostepne - wtedy domyslnie wlaczone. */
    fun isOn(ctx: Context): Boolean = try { prefs(ctx).getBoolean(PREF, true) } catch (_: Exception) { true }

    /** Przelacznik w aplikacji: zapis i od razu uruchomienie albo zatrzymanie uslugi. */
    fun set(ctx: Context, on: Boolean) {
        try { prefs(ctx).edit().putBoolean(PREF, on).apply() } catch (_: Exception) {}
        if (on) ensureService(ctx, "przelacznik") else stopService(ctx)
    }

    /**
     * Uruchamia [LuxService], gdy podtrzymanie jest dostepne i wlaczone. Wolane tam, gdzie Android pozwala uruchomic
     * usluge pierwszoplanowa: start systemu (takze przed odblokowaniem), aktualizacja aplikacji, otwarta aplikacja,
     * przelacznik (a wbudowana aplikacja ma tez wpis allow-in-power-save z etc/sysconfig miksu).
     */
    fun ensureService(ctx: Context, reason: String) {
        val c = ctx.applicationContext ?: ctx
        if (!available(c)) return
        // przed odblokowaniem przelacznik jest nieczytelny (domyslnie wlaczony) - po odblokowaniu (BOOT_COMPLETED)
        // wylaczony przelacznik zatrzymuje usluge uruchomiona przy LOCKED_BOOT_COMPLETED
        if (!isOn(c)) { if (serviceRunning) stopService(c); return }
        try {
            c.startForegroundService(Intent(c, LuxService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "usluga ($reason): $e")
        }
    }

    fun stopService(ctx: Context) {
        try { ctx.stopService(Intent(ctx, LuxService::class.java)) } catch (e: Exception) { Log.w(TAG, "zatrzymanie uslugi: $e") }
    }

    /** Z [LuxService.onCreate]: watek, czujnik i nasluch ekranu/trybu jasnosci. */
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
            thread = t
            val h = Handler(t.looper)
            handler = h
            dm = c.getSystemService(DisplayManager::class.java)
            dm?.registerDisplayListener(displayListener, h)
            val f = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(receiver, f, null, h, Context.RECEIVER_NOT_EXPORTED)
            else c.registerReceiver(receiver, f, null, h)
            val o = object : ContentObserver(h) { override fun onChange(selfChange: Boolean) { update() } }
            c.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, o)
            observer = o
            h.post { update() }
            Log.i(TAG, "start: $SENSOR, co $PERIOD_MS ms przy wlaczonym ekranie i automatycznej jasnosci")
        } catch (e: Exception) {
            Log.w(TAG, "start: $e")
        }
    }

    /** Z [LuxService.onDestroy]: wyrejestrowanie wszystkiego i koniec watku. */
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        val c = app
        try { dm?.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        try { c?.unregisterReceiver(receiver) } catch (_: Exception) {}
        try { observer?.let { c?.contentResolver?.unregisterContentObserver(it) } } catch (_: Exception) {}
        val h = handler
        if (h != null) h.post {
            running = false
            h.removeCallbacks(tick)
            h.removeCallbacks(release)
            release.run()
        }
        thread?.quitSafely()
        handler = null
        thread = null
        observer = null
        dm = null
        Log.i(TAG, "stop - cykli $cycles, odczytow $events")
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
            lastChange = "wlaczone ${time(System.currentTimeMillis())}"
            Log.i(TAG, "wlaczone (ekran wlaczony, automatyczna jasnosc) - cykli $cycles, odczytow $events")
        } else if (!want && running) {
            running = false
            h.removeCallbacks(tick)
            h.removeCallbacks(release)
            release.run()
            lastChange = "wstrzymane ${time(System.currentTimeMillis())}"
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

    private fun time(t: Long): String = if (t <= 0) "-" else SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(t))

    /**
     * Stan dla "dumpsys activity service pl.luki.frankenflasher/.LuxService" (skrypt diagnozy) - niezalezny od logcat,
     * ktory po starcie systemu szybko sie przepelnia. Kazda linia zaczyna sie od "FrankenLux".
     */
    fun dumpState(ctx: Context, pw: PrintWriter) {
        val c = ctx.applicationContext ?: ctx
        val st = try { c.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state } catch (_: Exception) { null }
        val mode = try { Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1) } catch (_: Exception) { -1 }
        pw.println("FrankenLux czujnik=${hp?.name ?: "-"} dostepne=${available(c)} przelacznik=${isOn(c)} usluga=$serviceRunning " +
            "watek=$started aktywne=$running wstrzymane=$paused")
        pw.println("FrankenLux ekran=${when (st) { Display.STATE_OFF -> "OFF"; Display.STATE_ON -> "ON"; Display.STATE_DOZE -> "DOZE"; Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"; Display.STATE_VR -> "VR"; Display.STATE_ON_SUSPEND -> "ON_SUSPEND"; null -> "?"; else -> st.toString() }} tryb_jasnosci=${if (mode == 1) "automatyczny" else if (mode == 0) "reczny" else "?"} " +
            "ostatnia_zmiana=${lastChange.ifEmpty { "-" }}")
        pw.println("FrankenLux cykli=$cycles odczytow=$events ostatni_odczyt=${if (lastAt > 0) "${lastLux} lx o ${time(lastAt)}" else "-"} " +
            "okres=${PERIOD_MS} ms impuls=${BURST_MS} ms/${FAST_US / 1000} ms")
    }

    /** Opis stanu do logu aplikacji. */
    fun status(ctx: Context): String = "przelacznik ${if (isOn(ctx)) "wlaczony" else "wylaczony"}, " +
        "usluga ${if (serviceRunning) "dziala" else "nie dziala"}, cykli $cycles, odczytow $events" +
        (if (paused) ", wstrzymane (test czujnika)" else "")
}

/**
 * Usluga pierwszoplanowa (specialUse) z podtrzymaniem czujnika swiatla - utrzymuje proces aplikacji aktywny (UID nie
 * jest "bezczynny", wiec SensorService nie odcina czujnika, a proces nie jest zamrazany). Aplikacja nie prosi o
 * uprawnienie do powiadomien, wiec Android nie pokazuje powiadomienia uslugi (jest tylko na liscie aktywnych aplikacji
 * w szybkich ustawieniach). START_STICKY: po zabiciu procesu system uruchamia ja ponownie.
 */
class LuxService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (!foreground()) {
            stopSelf()
            return
        }
        LuxKeepalive.serviceRunning = true
        LuxKeepalive.start(this)
        Log.i(TAG, "usluga uruchomiona")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!LuxKeepalive.available(this) || !LuxKeepalive.isOn(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        LuxKeepalive.stop()
        LuxKeepalive.serviceRunning = false
        Log.i(TAG, "usluga zatrzymana")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        writer?.let { LuxKeepalive.dumpState(this, it) }
    }

    private fun foreground(): Boolean = try {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Automatyczna jasnosc (Franken)", NotificationManager.IMPORTANCE_MIN)
            .apply { setShowBadge(false) })
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_lux)
            .setContentTitle("Automatyczna jasnosc")
            .setContentText("Podtrzymanie czujnika swiatla co 1,5 s przy wlaczonym ekranie")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
        true
    } catch (e: Exception) {
        Log.w(TAG, "startForeground: $e")
        false
    }

    private companion object {
        const val TAG = "FrankenLux"
        const val CHANNEL = "franken_lux"
        const val NOTIF_ID = 0x46D7
    }
}
