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
 * gestow). Panel zglasza gest klawiszem KEY_F4, ktory /product/usr/keylayout/touchpanel.kl zamienia na WAKEUP.
 * Sprawdzone recznie na RMX8899 2026-11-29 (service call ... 4 i32 0 i32 1 s16 1 / 4 i32 0 i32 21 s16 2).
 *
 * Wbudowany Franken Flasher robi to przy starcie (takze przed pierwszym odblokowaniem) i po kazdej zmianie
 * przelacznika: JobScheduler z wyzwalaczem na adres ustawienia, bez stale dzialajacego procesu. Dziala tylko jako
 * aplikacja systemowa i tylko gdy Franken zapisal dt2w=1 w /product/etc/franken.prop (z regulami SELinux dla
 * priv_app) - na ColorOS i bez Frankena nic nie robi.
 */
internal object Dt2w {
    private const val TAG = "FrankenDT2W"
    private const val CONF = "/product/etc/franken.prop"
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

    fun enabled(ctx: Context): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 && conf()["dt2w"] == "1"

    private fun conf(): Map<String, String> = try {
        File(CONF).readLines().mapNotNull { l ->
            val s = l.trim()
            if (s.isEmpty() || s.startsWith("#") || '=' !in s) null else s.substringBefore('=').trim() to s.substringAfter('=').trim()
        }.toMap()
    } catch (_: Exception) { emptyMap() }

    private fun touch(): IBinder? {
        val sm = try { Class.forName("android.os.ServiceManager") } catch (_: Throwable) { return null }
        for (m in listOf("checkService", "getService")) {
            try { (sm.getMethod(m, String::class.java).invoke(null, SERVICE) as? IBinder)?.let { return it } }
            catch (t: Throwable) { Log.w(TAG, "ServiceManager.$m: $t") }
        }
        return null
    }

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

    /** Ustawia gest w panelu wedlug przelacznika (jak setDeviceSpecificMode w LineageOS). */
    fun apply(ctx: Context): Result {
        val on = try { Settings.Secure.getInt(ctx.contentResolver, KEY, 0) != 0 }
            catch (e: Exception) { return Result(false, false, "$KEY: ${e.message}") }
        val b = touch() ?: return Result(on, false, "brak uslugi $SERVICE")
        return try {
            val old = call(b, TX_READ, NODE_MASK, null) { it.readString() } as String?
            val cur = old?.trim()?.toIntOrNull(16) ?: 0
            val mask = if (on) cur or GESTURE else cur and GESTURE.inv()
            val r1 = call(b, TX_WRITE, NODE_ENABLE, "1") { it.readInt() }
            val r2 = call(b, TX_WRITE, NODE_MASK, mask.toString()) { it.readInt() }
            Result(on, true, "maska $cur -> $mask, zapis $r1/$r2").also { Log.i(TAG, "$KEY=${if (on) 1 else 0}: ${it.detail}") }
        } catch (e: Exception) {
            Log.w(TAG, "IOplusTouch: $e")
            Result(on, false, "IOplusTouch: $e")
        }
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

/** Start systemu (takze przed odblokowaniem) i aktualizacja aplikacji: gest wedlug przelacznika + czuwanie nad zmianami. */
class Dt2wBoot : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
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
            Dt2w.apply(this)
            Dt2w.rearm(this, params.jobId)
        }
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
