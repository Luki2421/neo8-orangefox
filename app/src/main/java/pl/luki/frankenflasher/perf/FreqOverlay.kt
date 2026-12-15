package pl.luki.frankenflasher.perf

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.util.Locale

/**
 * Plywajace okienko z zegarami CPU (klastry), GPU (zegar i obciazenie) i temperatura baterii - nad innymi aplikacjami,
 * np. w grach. Okno aplikacji (TYPE_APPLICATION_OVERLAY, zgoda "Wyswietlanie nad innymi aplikacjami"), przesuwane
 * palcem, odswiezane co 1 s; proces trzyma usluga PowerInsight, ktora po restarcie przywraca okienko (prefs ov_on).
 */
internal object FreqOverlay {
    private val h = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var wm: WindowManager? = null
    private var lp: WindowManager.LayoutParams? = null
    private var app: Context? = null
    private var labels: List<Pair<Int, String>> = emptyList()
    private var gpuOk = true

    val on: Boolean get() = view != null

    fun allowed(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /** Po starcie uslugi PowerInsight: okienko, jesli bylo wlaczone. */
    fun restore(ctx: Context) {
        if (Perf.prefs(ctx).getBoolean("ov_on", false)) h.post { start(ctx) }
    }

    fun setOn(ctx: Context, enable: Boolean) {
        Perf.prefs(ctx).edit().putBoolean("ov_on", enable).apply()
        if (enable) start(ctx) else stop()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun start(ctx: Context) {
        if (view != null || !allowed(ctx)) return
        val c = ctx.applicationContext ?: ctx
        app = c
        try {
            val dp = c.resources.displayMetrics.density
            val tv = TextView(c).apply {
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextColor(Color.WHITE)
                setShadowLayer(2f, 0f, 0f, Color.BLACK)
                setPadding((8 * dp).toInt(), (5 * dp).toInt(), (8 * dp).toInt(), (5 * dp).toInt())
                background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(0x99000000.toInt()) }
            }
            val p = Perf.prefs(c)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = p.getInt("ov_x", (12 * dp).toInt())
                y = p.getInt("ov_y", (120 * dp).toInt())
            }
            val w = c.getSystemService(WindowManager::class.java) ?: return
            tv.setOnTouchListener(Drag)
            labels = Perf.clusters().map { k ->
                val cpus = k.cpus.split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
                k.policy to (if (cpus.size > 1) "CPU${cpus.first()}-${cpus.last()}" else "CPU${cpus.firstOrNull() ?: k.policy}")
            }
            gpuOk = true
            w.addView(tv, params)
            view = tv; wm = w; lp = params
            h.post(tick)
        } catch (e: Exception) {
            Log.w(Perf.TAG, "okienko: $e")
            view = null
        }
    }

    fun stop() {
        h.removeCallbacks(tick)
        val v = view ?: return
        try { wm?.removeView(v) } catch (_: Exception) {}
        view = null
    }

    private val tick = object : Runnable {
        override fun run() {
            val v = view ?: return
            // zgaszony ekran: okienka nie widac - bez odczytow sysfs i baterii (petla i tak stoi, gdy procesor spi)
            if (app?.getSystemService(PowerManager::class.java)?.isInteractive != false) v.text = text()
            h.postDelayed(this, 1000)
        }
    }

    private fun text(): String {
        val sb = StringBuilder()
        val w = (labels.maxOfOrNull { it.second.length } ?: 6).coerceAtLeast(4)
        for ((pol, name) in labels) sb.append(String.format(Locale.ROOT, "%-${w}s %5d\n", name, Perf.curFreq(pol) / 1000))
        if (gpuOk) {
            val g = Perf.gpuCur()
            if (g > 0) {
                val busy = Perf.gpuBusy()
                sb.append(String.format(Locale.ROOT, "%-${w}s %5d%s\n", "GPU", g, busy?.let { " ${it}%" } ?: ""))
            } else gpuOk = false
        }
        val t = app?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (t != null && t != Int.MIN_VALUE) sb.append(String.format(Locale.ROOT, "%-${w}s %5.1f°", "BAT", t / 10f))
        return sb.toString().trimEnd()
    }

    private object Drag : View.OnTouchListener {
        private var sx = 0f; private var sy = 0f; private var ox = 0; private var oy = 0
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = lp ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y }
                MotionEvent.ACTION_MOVE -> {
                    p.x = ox + (e.rawX - sx).toInt(); p.y = oy + (e.rawY - sy).toInt()
                    try { wm?.updateViewLayout(v, p) } catch (_: Exception) {}
                }
                MotionEvent.ACTION_UP -> app?.let { Perf.prefs(it).edit().putInt("ov_x", p.x).putInt("ov_y", p.y).apply() }
            }
            return true
        }
    }
}
