package pl.luki.frankenflasher

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.IBinder
import android.os.Parcel
import android.provider.Settings
import android.util.Log
import java.io.File

/**
 * "Dotknij dwukrotnie, by wybudzic" w miksie Franken (system AOSP + vendor/odm Oplusa).
 *
 * W AOSP przelacznik (Settings.Secure double_tap_to_wake) trafia do HAL-a zasilania (setMode DOUBLE_TAP_TO_WAKE),
 * ale HAL zasilania z vendora ColorOS tego trybu nie obsluguje (isModeSupported = false, framework nawet nie
 * wola setMode). Gest w panelu dotyku Oplusa (hbp, bez /proc/touchpanel) wlacza sie przez usluge
 * vendor.oplus.hardware.touch.IOplusTouch - tak jak robi to HAL zasilania LineageOS (hardware/oplus
 * power/power-mode.cpp): wezel 1 (double_tap_enable) = "1" i bit 1 w wezle 21 (double_tap_enable_indep, maska
 * gestow). Panel zglasza gest klawiszem KEY_F4, ktory /product/usr/keylayout/touchpanel.kl oznacza flaga WAKE.
 * Sprawdzone recznie na RMX8899 2026-11-29 (service call ... 4 i32 0 i32 1 s16 1 / 4 i32 0 i32 21 s16 2).
 *
 * Wbudowany Franken Flasher robi to przy starcie (takze przed pierwszym odblokowaniem) i po kazdej zmianie
 * przelacznika: JobScheduler z wyzwalaczem na adres ustawienia, bez stale dzialajacego procesu. Dziala tylko jako
 * aplikacja systemowa i tylko gdy Franken zapisal dt2w=1 w /product/etc/franken.prop (z regulami SELinux dla domen
 * aplikacji uprzywilejowanych - w Androidzie 17 priv_app_36) - na ColorOS i bez Frankena nic nie robi.
 * Sprawdzone na RMX8899 2026-11-29: maska 0x80 -> zapis "130" -> odczyt 0x82, panel wysyla F4, ekran sie budzi.
 */
internal object Dt2w {
    private const val TAG = "FrankenDT2W"
    private const val KEY = "double_tap_to_wake"
    private const val SERVICE = "vendor.oplus.hardware.touch.IOplusTouch/default"
    private const val DESCRIPTOR = "vendor.oplus.hardware.touch.IOplusTouch"
    // kolejnosc metod w IOplusTouch.aidl: initialize, isTouchNodeSupport, touchReadNodeFile, touchWriteNodeFile, ...
    private const val TX_READ = IBinder.FIRST_CALL_TRANSACTION + 2   // String touchReadNodeFile(int deviceId, int nodeFlag)
    private const val TX_WRITE = IBinder.FIRST_CALL_TRANSACTION + 3  // int touchWriteNodeFile(int deviceId, int nodeFlag, String info)
    private const val TP_IC = 0          // OplusTouchConstants.DEFAULT_TP_IC_ID
    private const val NODE_ENABLE = 1    // DOUBLE_TAP_ENABLE_NODE
    private const val NODE_MASK = 21     // DOUBLE_TAP_INDEP_NODE
    private const val GESTURE = 1 shl 1  // DOUBLE_TAP_GESTURE
    // dwa numery na zmiane: nowe zadanie planowane z biezacego nie przerywa go
    private val JOBS = intArrayOf(0x46D701, 0x46D702)

    class Result(val on: Boolean, val ok: Boolean, val detail: String)

    fun enabled(ctx: Context): Boolean = FrankenConf.isSystem(ctx) && FrankenConf.read()["dt2w"] == "1"


    /** Usluga dotyku; null gdy jej nie ma albo SELinux nie pozwala jej znalezc (servicemanager zwraca wtedy null). */
    private fun touch(): IBinder? {
        val sm = try { Class.forName("android.os.ServiceManager") } catch (t: Throwable) { Log.w(TAG, "ServiceManager: $t"); return null }
        for (m in listOf("checkService", "getService")) {
            try {
                val b = sm.getMethod(m, String::class.java).invoke(null, SERVICE) as? IBinder
                if (b != null) return b
                Log.w(TAG, "ServiceManager.$m($SERVICE) = null (brak uslugi albo SELinux: domena ${domain()})")
            } catch (t: Throwable) { Log.w(TAG, "ServiceManager.$m: $t") }
        }
        return null
    }

    /** Domena SELinux tego procesu (np. priv_app_36). */
    fun domain(): String = try { File("/proc/self/attr/current").readText().trim('\u0000', ' ', '\n').split(':').getOrElse(2) { "?" } } catch (_: Exception) { "?" }

    private fun read(b: IBinder, node: Int): Int? =
        (call(b, TX_READ, node, null) { it.readString() } as String?)?.trim()?.toIntOrNull(16)

    private fun call(b: IBinder, code: Int, node: Int, value: String?, out: (Parcel) -> Any?): Any? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(TP_IC)
            data.writeInt(node)
            if (value != null) data.writeString(value)
            if (!b.transact(code, data, reply, 0)) throw IllegalStateException("transact $code = false")
            reply.readException()
            return out(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * Ustawia gest w panelu wedlug przelacznika (jak setDeviceSpecificMode w LineageOS: maska czytana szesnastkowo,
     * zapisywana dziesietnie, pozostale bity bez zmian). Potem odczyt kontrolny; gdyby panel bral zapis szesnastkowo,
     * drugi zapis w tej postaci.
     */
    fun apply(ctx: Context): Result {
        val on = try { Settings.Secure.getInt(ctx.contentResolver, KEY, 0) != 0 }
            catch (e: Exception) { Log.w(TAG, "$KEY: $e"); return Result(false, false, "$KEY: ${e.message}") }
        val b = touch() ?: return Result(on, false, "usluga dotyku niedostepna (domena ${domain()})").also { Log.w(TAG, it.detail) }
        return try {
            val cur = read(b, NODE_MASK) ?: 0
            val mask = if (on) cur or GESTURE else cur and GESTURE.inv()
            val r1 = call(b, TX_WRITE, NODE_ENABLE, "1") { it.readInt() }
            var r2 = call(b, TX_WRITE, NODE_MASK, mask.toString()) { it.readInt() }
            var back = read(b, NODE_MASK)
            var how = "dziesietnie"
            if (back != mask) {
                r2 = call(b, TX_WRITE, NODE_MASK, Integer.toHexString(mask)) { it.readInt() }
                back = read(b, NODE_MASK)
                how = "szesnastkowo"
            }
            val ok = back != null && ((back and GESTURE) != 0) == on
            Result(on, ok, "maska 0x${Integer.toHexString(cur)} -> 0x${Integer.toHexString(mask)} ($how), odczyt 0x${back?.let { Integer.toHexString(it) } ?: "?"}, zapis $r1/$r2")
                .also { Log.i(TAG, "$KEY=${if (on) 1 else 0}: ${it.detail}") }
        } catch (e: Exception) {
            Log.w(TAG, "IOplusTouch: $e")
            Result(on, false, "IOplusTouch: $e")
        }
    }

    fun isOn(ctx: Context): Boolean = try { Settings.Secure.getInt(ctx.contentResolver, KEY, 0) != 0 } catch (_: Exception) { false }

    /**
     * Przelacznik z aplikacji - dla systemow bez "Dotknij, by wybudzic" w Ustawieniach (PenguinOS/AOSPA usunal
     * TapToWakePreferenceController; jego "Gesty przy wylaczonym ekranie" wymagaja config_enableKeyHandler urzadzenia).
     * Zapis do tego samego Settings.Secure double_tap_to_wake (WRITE_SECURE_SETTINGS z privapp-permissions) i od razu
     * ustawienie panelu; zadanie JobScheduler zrobi to jeszcze raz - bez szkody.
     */
    fun set(ctx: Context, on: Boolean): Result {
        try { Settings.Secure.putInt(ctx.contentResolver, KEY, if (on) 1 else 0) }
        catch (e: SecurityException) { return Result(isOn(ctx), false, "brak WRITE_SECURE_SETTINGS (${e.message})") }
        return apply(ctx)
    }

    /** Czuwanie nad przelacznikiem od nowa (start systemu, aplikacja): jedno zadanie z wyzwalaczem. */
    fun watch(ctx: Context) {
        try { ctx.getSystemService(JobScheduler::class.java)?.cancel(JOBS[1]) } catch (_: Exception) {}
        schedule(ctx, JOBS[0])
    }

    /** Z zadania [done], ktore wlasnie obsluzylo zmiane: nastepne pod drugim numerem (wyzwalacz dziala raz). */
    fun rearm(ctx: Context, done: Int) = schedule(ctx, if (done == JOBS[0]) JOBS[1] else JOBS[0])

    private fun schedule(ctx: Context, id: Int) {
        try {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val job = JobInfo.Builder(id, ComponentName(ctx, Dt2wJob::class.java))
                .addTriggerContentUri(JobInfo.TriggerContentUri(Settings.Secure.getUriFor(KEY), 0))
                .setTriggerContentUpdateDelay(500)
                .setTriggerContentMaxDelay(2000)
                .build()
            if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "JobScheduler: nie zaplanowano zadania $id")
        } catch (e: Exception) {
            Log.w(TAG, "JobScheduler: $e")
        }
    }
}

/**
 * Start systemu (takze przed odblokowaniem) i aktualizacja aplikacji: gest wedlug przelacznika + czuwanie nad zmianami
 * oraz usluga podtrzymania czujnika swiatla (LuxService). Te zdarzenia zwalniaja z zakazu uruchamiania uslug
 * pierwszoplanowych z tla.
 */
class FrankenBoot : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        LuxKeepalive.ensureService(ctx, intent.action ?: "start")
        // PowerInsight (bateria): na kazdym systemie, takze na miksie stock i bez wbudowania
        pl.luki.frankenflasher.powerinsight.PowerInsightService.ensure(ctx, intent.action ?: "start")
        // Wydajnosc: limity CPU/GPU po restarcie (pamiec CE - po odblokowaniu)
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) pl.luki.frankenflasher.perf.Perf.onBoot(ctx)
        if (!Dt2w.enabled(ctx)) return
        Log.i("FrankenDT2W", "${intent.action}")
        Dt2w.apply(ctx)
        Dt2w.watch(ctx)
    }
}

/** Uruchamiane przez JobScheduler po zmianie Settings.Secure double_tap_to_wake. */
class Dt2wJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (Dt2w.enabled(this)) {
            Log.i("FrankenDT2W", "zmiana przelacznika")
            Dt2w.apply(this)
            Dt2w.rearm(this, params.jobId)
        }
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
