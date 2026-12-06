package pl.luki.frankenflasher.powerinsight

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * Usluga pierwszoplanowa PowerInsight: trzyma proces aplikacji przy zyciu, zeby silnik (PowerInsightEngine) liczyl czas
 * ekranu, gleboki sen i zuzycie z rozglaszanych zdarzen ekranu i baterii - w PenguinOS robil to system_server, ktory
 * zyje zawsze. Startuje przy starcie systemu (FrankenBoot, takze przed odblokowaniem), z aplikacji i z ekranu
 * PowerInsight, na kazdym systemie (miks stock, AOSP, zwykla instalacja). START_STICKY: po zabiciu procesu system
 * uruchamia ja ponownie. Powiadomienie: pelne PowerInsight, gdy wlaczone w ustawieniach, inaczej male (kanal MIN).
 *
 * Stan: adb shell dumpsys activity service pl.luki.frankenflasher/.powerinsight.PowerInsightService
 */
class PowerInsightService : Service() {

    override fun onCreate() {
        super.onCreate()
        val engine = PowerInsightEngine.get(this)
        if (!foreground(engine)) {
            stopSelf()
            return
        }
        engine.setServiceRunning(true)
        // miks Franken: jasnosc AOD panelu Oplusa wedlug czujnika lux_aod (proces tej uslugi dziala zawsze)
        pl.luki.frankenflasher.AodLight.start(this)
        // miks Franken: zamrazanie aplikacji w tle (ekran Wydajnosc)
        pl.luki.frankenflasher.perf.Perf.Freezer.start(this)
        pl.luki.frankenflasher.perf.Perf.syncLauncher(this)
        pl.luki.frankenflasher.perf.FreqOverlay.restore(this)
        Log.i(TAG, "usluga uruchomiona")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // kolejne starty (BOOT_COMPLETED po odblokowaniu, otwarcie aplikacji, zmiana jezyka): powiadomienie w jezyku
        // Franken Flashera - przy starcie przed odblokowaniem jego ustawienia nie byly jeszcze dostepne
        PowerInsightEngine.get(this).refreshNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        pl.luki.frankenflasher.AodLight.stop()
        val engine = PowerInsightEngine.get(this)
        engine.setServiceRunning(false)
        engine.save()
        Log.i(TAG, "usluga zatrzymana")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        writer?.let { PowerInsightEngine.get(this).dump(it); pl.luki.frankenflasher.AodLight.dumpState(it) }
    }

    private fun foreground(engine: PowerInsightEngine): Boolean = try {
        val n = engine.buildNotification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(PowerInsightEngine.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(PowerInsightEngine.NOTIF_ID, n)
        true
    } catch (e: Exception) {
        Log.w(TAG, "startForeground: $e")
        false
    }

    companion object {
        private const val TAG = "PowerInsight"

        /** Uruchamia usluge (bez skutku, gdy juz dziala). Bez zgody systemu na start z tla - silnik w procesie i tak rusza. */
        fun ensure(ctx: Context, reason: String) {
            val c = ctx.applicationContext ?: ctx
            try {
                c.startForegroundService(Intent(c, PowerInsightService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "usluga ($reason): $e")
                try {
                    PowerInsightEngine.get(c)
                } catch (t: Throwable) {
                    Log.w(TAG, "silnik ($reason): $t")
                }
            }
        }
    }
}
