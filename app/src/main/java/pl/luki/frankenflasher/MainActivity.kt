package pl.luki.frankenflasher

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import java.io.File
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import pl.luki.frankenflasher.fastboot.Fastboot
import pl.luki.frankenflasher.fastboot.FastbootException
import pl.luki.frankenflasher.firmware.FirmwareFlasher
import pl.luki.frankenflasher.firmware.FirmwareFolder
import pl.luki.frankenflasher.firmware.FlashOptions
import pl.luki.frankenflasher.firmware.FlashPlan
import pl.luki.frankenflasher.firmware.SingleImagePlan
import androidx.core.content.ContextCompat
import pl.luki.frankenflasher.ota.OtaExtractor
import pl.luki.frankenflasher.fastboot.ImageSource
import pl.luki.frankenflasher.usb.UsbFastbootTransport
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    companion object {
        /** Plik logu dla obslugi awarii (stos wywolan po zamknieciu aplikacji) - ustawiany w onCreate. */
        @Volatile private var crashLog: java.io.File? = null
        private var crashHandlerSet = false
        private const val ACTION_PERM = "pl.luki.frankenflasher.USB_PERMISSION"
        private const val REQ_IMAGE = 10
        private const val REQ_FIRMWARE = 11
        private const val REQ_OTA = 12
        private const val REQ_OTA_OUT = 13
        private const val REQ_SAVE_LOG = 14
        private const val REQ_EROFS_TEST = 15
        private const val REQ_FR_BASE = 16
        private const val REQ_FR_DONOR = 17
        private const val REQ_SUPER_OTA = 18
        private const val REQ_APK_IMG = 19
        private const val REQ_EXTRA_APK = 20
        private const val REQ_SERVICE = 21
        private const val REQ_EDL_DIR = 22
        private const val REQ_ARB_REF = 23
        private const val REQ_ARB_ZIP = 24
        private const val REQ_FLASH_IMG = 25
    }

    private val usb by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var transport: UsbFastbootTransport? = null
    @Volatile private var fb: Fastboot? = null

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private var pTotal = 0L; private var pLastDone = 0L; private var pWinT = 0L; private var pWinDone = 0L; private var pSpeed = 0.0
    private lateinit var partEdit: EditText
    private lateinit var status: TextView
    private lateinit var stepView: TextView
    private lateinit var fwSummary: TextView
    @Volatile private var firmware: FirmwareFolder? = null
    private var otaUri: Uri? = null
    private var otaName: String = ""
    private var otaOut: Uri? = null
    private lateinit var otaView: TextView
    private val opt = FlashOptions()
    private val flashSwitches = mutableListOf<android.view.View>()
    private fun lockOptions(locked: Boolean) = runOnUiThread {
        flashSwitches.forEach { it.isEnabled = !locked }
    }
    @Volatile private var permLatch: CountDownLatch? = null
    @Volatile private var busy = false
    @Volatile private var dlCancel = false
    @Volatile private var probeRunning = false
    private var otaRes: pl.luki.frankenflasher.ota.OplusOta.Result? = null
    private lateinit var otaModelEdit: EditText
    private lateinit var otaRegionBtn: TextView
    private lateinit var otaFound: TextView
    /** Jak ponownie zapytac serwer o pakiet z otaRes (odswiezenie wygaslego linku w trakcie pobierania). */
    private var otaRequery: (() -> pl.luki.frankenflasher.ota.OplusOta.Result?)? = null
    private lateinit var otaLinkEdit: EditText
    private lateinit var otaLinkFound: TextView
    private var logFile: java.io.File? = null
    private val logLock = Any()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val dev = intent.usbDevice()
            when (intent.action) {
                ACTION_PERM -> {
                    val l = permLatch
                    if (l != null) l.countDown()
                    else if (busy) Unit
                    else if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) openDevice(dev)
                    else log(tr("Brak zgody na dostep USB", "USB permission denied", "Нет разрешения USB"))
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev != null && dev.deviceName == transport?.device?.deviceName && !busy) {
                        log(tr("Urzadzenie odlaczone", "Device disconnected", "Устройство отключено"))
                        closeDevice()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs.getString("lang", null)?.let { I18n.lang = it }
        UsbFastbootTransport.onAsyncDisabled = { log(tr("USB: szybki zapis wylaczony ($it) - zwykly tryb", "USB: fast write disabled ($it) - normal mode", "USB: быстрая запись отключена ($it) - обычный режим")) }
        UsbFastbootTransport.onChunkDowngrade = { log(tr("USB: kontroler odrzucil duza paczke, przechodze na ${it / 1024} KB", "USB: controller rejected large packet, switching to ${it / 1024} KB", "USB: контроллер отклонил большой пакет, переключаюсь на ${it / 1024} КБ")) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        logFile = try {
            val dir = java.io.File(getExternalFilesDir(null), "logs").apply { mkdirs() }
            java.io.File(dir, "log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".txt")
        } catch (_: Exception) { null }
        // awaria aplikacji: pelny stos wywolan na koniec pliku logu (Android zamyka aplikacje bez komunikatu)
        crashLog = logFile
        if (!crashHandlerSet) {
            crashHandlerSet = true
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { th, e ->
                try { crashLog?.appendText("${SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())} AWARIA aplikacji (watek ${th.name}):\n${android.util.Log.getStackTraceString(e)}\n") } catch (_: Throwable) {}
                prev?.uncaughtException(th, e)
            }
        }
        buildUi()
        val f = IntentFilter().apply {
            addAction(ACTION_PERM)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        log("Franken Flasher ${BuildConfigCompat.version(this)} - fastboot + firmware + OTA + Franken")
        // PowerInsight (statystyki baterii, z PenguinOS): usluga zbiera dane caly czas, ekran - osobna ikona
        pl.luki.frankenflasher.powerinsight.PowerInsightService.ensure(this, "aplikacja")
        if (LuxKeepalive.available(this)) {
            // miks Franken z systemem AOSP: czujnik swiatla podtrzymywany przy wlaczonym ekranie (usluga LuxService)
            LuxKeepalive.ensureService(this, "aplikacja")
            log(tr("Automatyczna jasnosc (ten telefon): podtrzymanie czujnika ${LuxKeepalive.SENSOR} co ${LuxKeepalive.PERIOD_MS} ms - ${LuxKeepalive.status(this)}",
                "Auto brightness (this phone): ${LuxKeepalive.SENSOR} keepalive every ${LuxKeepalive.PERIOD_MS} ms - ${LuxKeepalive.status(this)}",
                "Автояркость (этот телефон): поддержка ${LuxKeepalive.SENSOR} каждые ${LuxKeepalive.PERIOD_MS} мс - ${LuxKeepalive.status(this)}"))
        }
        if (AodLight.available(this)) {
            // miks Franken z systemem AOSP: jasnosc AOD panelu Oplusa (50/10 nitow) wedlug czujnika lux_aod - w procesie uslugi PowerInsight
            AodLight.start(this)
            log(tr("Jasnosc AOD (ten telefon): ${AodLight.status()}", "AOD brightness (this phone): ${AodLight.status()}", "Яркость AOD (этот телефон): ${AodLight.status()}"))
        }
        if (Dt2w.enabled(this)) {
            // miks Franken z systemem AOSP: gest w panelu Oplusa wedlug przelacznika (gdyby zadanie zniknelo, np. po wymuszonym zatrzymaniu)
            val r = Dt2w.apply(this)
            Dt2w.watch(this)
            log(tr("Dotknij dwukrotnie, by wybudzic (ten telefon): przelacznik ${if (r.on) "wlaczony" else "wylaczony"}, panel: ${if (r.ok) "ustawiony" else "BLAD"} (${r.detail}; domena ${Dt2w.domain()})",
                "Double tap to wake (this phone): switch ${if (r.on) "on" else "off"}, panel: ${if (r.ok) "set" else "ERROR"} (${r.detail}; domain ${Dt2w.domain()})",
                "Двойное касание для пробуждения (этот телефон): переключатель ${if (r.on) "включён" else "выключен"}, панель: ${if (r.ok) "настроена" else "ОШИБКА"} (${r.detail}; домен ${Dt2w.domain()})"))
        }
        log(tr("Podlacz drugi telefon w trybie fastboot (lub fastbootd) i nacisnij Polacz.", "Connect the second phone in fastboot (or fastbootd) mode and tap Connect.", "Подключите второй телефон в режиме fastboot (или fastbootd) и нажмите «Подключить»."))
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (busy) return // w trakcie operacji polaczeniem zarzadza sama operacja
        i.usbDevice()?.let { requestOrOpen(it) }
    }

    @Deprecated("Framework back callback")
    override fun onBackPressed() {
        if (busy) {
            log(tr("Poczekaj na zakończenie operacji.", "Wait for the operation to finish."))
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        exec.shutdownNow()
        closeDevice()
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private lateinit var slotChip: TextView
    private lateinit var superEdit: EditText
    private lateinit var stateChip: TextView
    private lateinit var connDot: android.view.View

    private fun setConn(connected: Boolean, name: String? = null) = runOnUiThread {
        status.text = if (connected) (name ?: tr("Polaczono", "Connected", "Подключено")) else tr("Nie polaczono", "Not connected", "Не подключено")
        (connDot.background as android.graphics.drawable.GradientDrawable).setColor(if (connected) Ui.OK else Ui.MUTED)
        if (!connected) slotChip.text = tr("Slot -", "Slot -", "Слот -")
    }

    private fun buildUi() {
        val ui = Ui(this)
        val bg = ui.background()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bg.addView(root, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // --- naglowek ---
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(14)) }
        val logo = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_nav_franken)
            imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            setPadding(ui.dp(11), ui.dp(11), ui.dp(11), ui.dp(11))
            background = ui.glass(14f, tint = Ui.ACCENT, alphaTop = 30, alphaBottom = 8, stroke = 0).also {
                (it.getDrawable(0) as android.graphics.drawable.GradientDrawable).setStroke(ui.dp(1.5f), Ui.ACCENT)
            }
        }
        head.addView(logo, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
        head.addView(TextView(this).apply {
            text = "FRANKEN FLASHER"; textSize = 19f; letterSpacing = 0.04f; setTextColor(Ui.TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); setPadding(ui.dp(14), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = BuildConfigCompat.version(this@MainActivity) + "  ·  " + I18n.lang.uppercase()
            textSize = 13f; setTextColor(Ui.TEXT2); setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
            background = ui.glass(14f, alphaTop = 20, alphaBottom = 8)
            setOnClickListener {
                // zmiana jezyka odtwarza ekran (recreate -> onDestroy -> exec.shutdownNow) i przerwalaby trwajaca operacje
                if (busy) log(tr("Jezyk zmienisz po zakonczeniu biezacej operacji (zmiana odtwarza ekran i przerwalaby ja)",
                    "Change the language after the current operation finishes (it rebuilds the screen and would interrupt it)",
                    "Язык можно сменить после завершения текущей операции (смена перестраивает экран и прервала бы её)"))
                else {
                    I18n.lang = I18n.next()
                    prefs.edit().putString("lang", I18n.lang).apply()
                    recreate()
                }
            }
        })
        root.addView(head)

        // --- pasek stanu: polaczenie | slot | stan ---
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            background = ui.glass(18f); setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        fun divider() = android.view.View(this).apply { setBackgroundColor(android.graphics.Color.argb(40, 255, 255, 255)) }
        val c1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        connDot = android.view.View(this).apply { background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Ui.MUTED) } }
        c1.addView(connDot, LinearLayout.LayoutParams(ui.dp(9), ui.dp(9)))
        status = TextView(this).apply { textSize = 13.5f; setTextColor(Ui.TEXT); setPadding(ui.dp(8), 0, 0, 0); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }
        c1.addView(status)
        strip.addView(c1, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.3f))
        strip.addView(divider(), LinearLayout.LayoutParams(ui.dp(1), ui.dp(22)).apply { marginEnd = ui.dp(12) })
        slotChip = TextView(this).apply { textSize = 13.5f; setTextColor(Ui.TEXT2); isSingleLine = true; text = "Slot -" }
        strip.addView(slotChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.8f))
        strip.addView(divider(), LinearLayout.LayoutParams(ui.dp(1), ui.dp(22)).apply { marginEnd = ui.dp(12) })
        stateChip = TextView(this).apply { textSize = 13.5f; setTextColor(Ui.TEXT2); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; text = tr("Gotowy", "Ready", "Готово") }
        strip.addView(stateChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(strip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(4)) })
        setConn(false)

        // --- strony ---
        val pages = List(5) { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(16)) } }
        val pageScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = android.view.View.OVER_SCROLL_NEVER }
        root.addView(pageScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val B = Ui.Kind.PRIMARY; val G = Ui.Kind.GLASS; val D = Ui.Kind.DANGER

        // Strona 1: Fastboot
        val p1 = pages[0]
        p1.addView(ui.title("Fastboot", tr("Drugi telefon przez kabel OTG", "Second phone over OTG cable", "Второй телефон по кабелю OTG")))
        val cConn = ui.card(p1, tr("Polaczenie", "Connection", "Подключение"))
        ui.row(cConn, ui.button(tr("Polacz", "Connect", "Подключить"), B, ::connect))
        ui.row(cConn, ui.button("Info", G, ::info), ui.button("getvar all", G, ::getvarAll))
        val cReb = ui.card(p1, tr("Restart", "Reboot", "Перезагрузка"))
        ui.row(cReb, ui.button("fastbootd", G) { simple("reboot-fastboot", true) }, ui.button("bootloader", G) { simple("reboot-bootloader", true) })
        ui.row(cReb, ui.button("system", G) { simple("reboot", true) }, ui.button("recovery", G) { simple("reboot-recovery", true) })
        val cSelf = ui.card(p1, tr("Restart tego telefonu (root)", "Reboot this phone (root)", "Перезагрузить этот телефон (root)"))
        ui.row(cSelf, ui.button("recovery", G) { selfReboot("recovery") }, ui.button("bootloader", G) { selfReboot("bootloader") })
        ui.row(cSelf, ui.button("fastbootd", G) { selfReboot("fastboot") }, ui.button("system", G) { selfReboot("") })
        val cBat = ui.card(p1, tr("Bateria tego telefonu", "This phone's battery", "Батарея этого телефона"))
        ui.row(cBat, ui.button(tr("PowerInsight: prad, kondycja, zuzycie", "PowerInsight: current, health, usage", "PowerInsight: ток, состояние, расход"), G) {
            startActivity(Intent(this, pl.luki.frankenflasher.powerinsight.PowerInsightActivity::class.java))
        })
        pl.luki.frankenflasher.perf.Perf.syncLauncher(this)
        // tylko w miksie z Wydajnoscia (opcja przy budowie: franken.prop perf=1)
        if (pl.luki.frankenflasher.perf.Perf.available(this)) {
            val cPerf = ui.card(p1, tr("Wydajnosc tego telefonu", "This phone's performance", "Производительность этого телефона"))
            ui.row(cPerf, ui.button(tr("Optymalizacja aplikacji, limity CPU/GPU, aplikacje w tle", "App optimisation, CPU/GPU limits, background apps", "Оптимизация приложений, лимиты CPU/GPU, фоновые приложения"), G) {
                startActivity(Intent(this, pl.luki.frankenflasher.perf.PerfActivity::class.java))
            })
        }
        if (FrankenConf.present(this)) {
            // miks Franken: przelaczniki takze tutaj - niektore systemy (PenguinOS) nie maja ich w Ustawieniach
            val cPhone = ui.card(p1, tr("Ten telefon (miks Franken)", "This phone (Franken mix)", "Этот телефон (сборка Franken)"))
            if (Dt2w.enabled(this)) ui.toggle(cPhone, tr("Dotknij dwukrotnie, by wybudzic", "Double tap to wake", "Двойное касание для пробуждения"), { Dt2w.isOn(this) }, { on ->
                Thread {
                    val r = Dt2w.set(this, on)
                    log(tr("Dotknij dwukrotnie, by wybudzic: ${if (r.on) "wlaczone" else "wylaczone"}, panel: ${if (r.ok) "ustawiony" else "BLAD"} (${r.detail})",
                        "Double tap to wake: ${if (r.on) "on" else "off"}, panel: ${if (r.ok) "set" else "ERROR"} (${r.detail})",
                        "Двойное касание для пробуждения: ${if (r.on) "включено" else "выключено"}, панель: ${if (r.ok) "настроена" else "ОШИБКА"} (${r.detail})"))
                }.start()
            })
            if (LuxKeepalive.available(this)) ui.toggle(cPhone, tr("Automatyczna jasnosc: czujnik co 1,5 s", "Auto brightness: sensor every 1.5 s", "Автояркость: датчик каждые 1,5 с"),
                { LuxKeepalive.isOn(this) }, { on ->
                    LuxKeepalive.set(this, on)
                    log(tr("Automatyczna jasnosc: podtrzymanie czujnika ${if (on) "wlaczone" else "wylaczone"} (${LuxKeepalive.status(this)})",
                        "Auto brightness: sensor keepalive ${if (on) "on" else "off"} (${LuxKeepalive.status(this)})",
                        "Автояркость: поддержка датчика ${if (on) "включена" else "выключена"} (${LuxKeepalive.status(this)})"))
                })
            ui.row(cPhone, ui.button(tr("Test czujnika swiatla (ok. 80 s)", "Light sensor test (~80 s)", "Тест датчика света (~80 с)"), G) { lightProbe() }, top = 4)
        }
        val cSlot = ui.card(p1, tr("Aktywny slot", "Active slot", "Активный слот"))
        ui.row(cSlot, ui.button("Slot A", G) { simple("set_active:a", false) }, ui.button("Slot B", G) { simple("set_active:b", false) })
        val cImg = ui.card(p1, tr("Pojedynczy obraz", "Single image", "Один образ"))
        cImg.addView(ui.sectionLabel(tr("1. Partycja", "1. Partition", "1. Раздел")).apply { setPadding(0, 0, 0, ui.dp(4)) })
        partEdit = ui.input(tr("np. boot_a - wybierz z listy albo wpisz", "e.g. boot_a - pick from list or type", "напр. boot_a - выберите из списка или введите"))
        cImg.addView(partEdit, ui.lp(bottom = 10))
        ui.row(cImg, ui.button(tr("Lista partycji", "Partition list", "Список разделов"), G, ::pickPartition))
        cImg.addView(ui.sectionLabel(tr("2. Plik obrazu", "2. Image file", "2. Файл образа")).apply { setPadding(0, ui.dp(4), 0, ui.dp(4)) })
        imgLabel = ui.value("-")
        cImg.addView(imgLabel, ui.lp(bottom = 10))
        ui.row(cImg, ui.button(tr("Wybierz plik", "Pick file", "Выбрать файл"), G, ::pickImage))
        ui.row(cImg, ui.button(tr("3. Flashuj", "3. Flash", "3. Прошить"), B, ::flashSingle), top = 4)
        val cWipe = ui.card(p1, tr("Dane", "Data", "Данные"))
        ui.row(cWipe, ui.button(tr("Wyczysc dane (format)", "Wipe data (format)", "Стереть данные (форматировать)"), D) { confirmWipe() })

        // Strona: Pobieranie OTA
        val pDl = pages[4]
        pDl.addView(ui.title(tr("Pobierz", "Download", "Скачать"), tr("Pelne OTA z serwerow realme / OPPO / OnePlus", "Full OTA from realme / OPPO / OnePlus servers", "Полная OTA с серверов realme / OPPO / OnePlus")))
        val cDl = ui.card(pDl, tr("Szukaj i pobierz OTA (serwery OPlus)", "Search and download OTA (OPlus servers)", "Поиск и скачивание OTA (серверы OPlus)"))
        otaModelEdit = ui.input(tr("model, np. RMX8899 albo RMX5210_11.A", "model, e.g. RMX8899 or RMX5210_11.A", "модель, напр. RMX8899 или RMX5210_11.A")).apply { setText(prefs.getString("dlModel", "RMX8899")) }
        cDl.addView(otaModelEdit, ui.lp(bottom = 8))
        otaRegionBtn = ui.button(tr("Region: ", "Region: ", "Регион: ") + prefs.getString("dlRegion", "CN"), G) { pickOtaRegion() }
        ui.row(cDl, otaRegionBtn)
        ui.toggle(cDl, tr("wersje beta (taste)", "beta versions (taste)", "бета-версии (taste)"), { prefs.getBoolean("dlTaste", false) }, { prefs.edit().putBoolean("dlTaste", it).apply() })
        otaFound = ui.body(tr("Wpisz model i region, potem Szukaj. Wynik: najnowsze pelne OTA.", "Enter model and region, then Search. Result: latest full OTA.", "Введите модель и регион, затем «Искать». Результат: последняя полная OTA."))
        cDl.addView(otaFound, ui.lp(bottom = 10))
        ui.row(cDl, ui.button(tr("Szukaj", "Search", "Искать"), B) { searchOta() }, ui.button(tr("Pobierz", "Download", "Скачать"), B) { downloadOta() })
        ui.row(cDl, ui.button(tr("Szukaj we wszystkich regionach", "Search all regions", "Искать во всех регионах"), G) { searchAllOta() })
        ui.row(cDl, ui.button(tr("Historia wersji (archiwum)", "Version history (archive)", "История версий (архив)"), G) { showOtaArchive() })
        ui.row(cDl, ui.button(tr("Pakiet EDL realme do znalezionej wersji", "realme EDL package for the found version", "Пакет EDL realme для найденной версии"), G) { searchRealmeEdl() })
        ui.row(cDl, ui.button(tr("Pobierz wybrane partycje (bez calego OTA)", "Download selected partitions (no full OTA)", "Скачать выбранные разделы (без полной OTA)"), B) { remotePartitions() })
        ui.row(cDl, ui.button(tr("Przerwij pobieranie", "Stop download", "Остановить загрузку"), G) { dlCancel = true }, ui.button(tr("Usun niedokonczone", "Delete unfinished", "Удалить незавершённые"), D) { deletePartialDownloads() })
        val cLink = ui.card(pDl, tr("Link do OTA (jak w OMT)", "OTA link (like OMT)", "Ссылка OTA (как в OMT)"))
        otaLinkEdit = ui.input(tr("wklej link do OTA (ZIP albo downloadCheck)", "paste an OTA link (ZIP or downloadCheck)", "вставьте ссылку OTA (ZIP или downloadCheck)")).apply { setText(prefs.getString("dlLink", "")) }
        cLink.addView(otaLinkEdit, ui.lp(bottom = 8))
        otaLinkFound = ui.body(tr("Wklej link i Wczytaj - wersja i rozmiar sa czytane z serwera bez pobierania calosci. Potem Pobierz albo Wybrane partycje.",
            "Paste a link and Load - version and size are read from the server without downloading it all. Then Download or Selected partitions.",
            "Вставьте ссылку и нажмите «Загрузить» - версия и размер читаются с сервера без скачивания всего файла. Затем «Скачать» или «Выбранные разделы»."))
        cLink.addView(otaLinkFound, ui.lp(bottom = 10))
        ui.row(cLink, ui.button(tr("Wklej", "Paste", "Вставить"), G) { pasteOtaLink() }, ui.button(tr("Wczytaj link", "Load link", "Загрузить ссылку"), B) { loadOtaLink() })
        ui.row(cLink, ui.button(tr("Pobierz cale OTA", "Download full OTA", "Скачать полную OTA"), B) { downloadOta() }, ui.button(tr("Wybrane partycje", "Selected partitions", "Выбранные разделы"), B) { remotePartitions() })
        ui.row(cLink, ui.button(tr("Przerwij", "Stop", "Стоп"), G) { dlCancel = true }, ui.button(tr("Usun niedokonczone", "Delete unfinished", "Удалить незавершённые"), D) { deletePartialDownloads() })
        val cDlNext = ui.card(pDl, tr("Dalej", "Next", "Далее"))
        cDlNext.addView(ui.body(tr("Pobrany plik trafia do FrankenFlasher/OTA i jest od razu ustawiony w zakladce OTA - tam Rozpakuj jako BAZA albo DAWCA.",
            "The file goes to FrankenFlasher/OTA and is set in the OTA tab right away - there Extract as BASE or DONOR.",
            "Файл сохраняется в FrankenFlasher/OTA и сразу выбирается во вкладке OTA - там распакуйте его как БАЗУ или ДОНОРА.")), ui.lp())

        // Strona 2: OTA
        val p2 = pages[1]
        p2.addView(ui.title("OTA", tr("Rozpakowanie payload.bin z sumami SHA-256", "Extract payload.bin with SHA-256 checks", "Распаковка payload.bin с проверкой SHA-256")))
        val cOta = ui.card(p2, tr("Zrodlo i cel", "Source and target", "Источник и цель"))
        otaView = ui.value("OTA: -   " + tr("cel", "target", "цель") + ": -")
        cOta.addView(otaView, ui.lp(bottom = 12))
        ui.row(cOta, ui.button(tr("Wybierz OTA", "Pick OTA", "Выбрать OTA"), G, ::pickOta), ui.button(tr("Cel", "Target", "Цель"), G, ::pickOtaOut))
        val cOta2 = ui.card(p2, tr("Akcja", "Action", "Действие"))
        ui.row(cOta2, ui.button(tr("Rozpakuj jako BAZA", "Extract as BASE", "Распаковать как БАЗУ"), B) { extractRole(true) }, ui.button(tr("Rozpakuj jako DAWCA", "Extract as DONOR", "Распаковать как ДОНОРА"), B) { extractRole(false) })
        cOta2.addView(ui.body(tr("Bez wybierania celu: FrankenFlasher/Baza|Dawca/<wersja oprogramowania>, ustawia od razu baze/dawce Frankena. " +
                "Pelne OTA (payload.bin) albo pakiet EDL OPLUS w ZIP (IMAGES/ + META/, np. RMX8899domestic_...zip). " +
                "Pakiet EDL rozpakowany wczesniej (np. ZArchiverem): Narzedzia -> Pakiet EDL - rozpakowany folder.",
            "No target needed: FrankenFlasher/Baza|Dawca/<firmware version>, sets the Franken base/donor right away. " +
                "A full OTA (payload.bin) or an OPLUS EDL package in a ZIP (IMAGES/ + META/, e.g. RMX8899domestic_...zip). " +
                "An EDL package extracted earlier (e.g. with ZArchiver): Tools -> EDL package - extracted folder.",
            "Цель не нужна: FrankenFlasher/Baza|Dawca/<версия прошивки>, сразу задаёт базу/донора для Franken. " +
                "Полная OTA (payload.bin) или пакет EDL OPLUS в ZIP (IMAGES/ + META/, напр. RMX8899domestic_...zip). " +
                "Пакет EDL, распакованный заранее (напр. ZArchiver): Инструменты -> Пакет EDL - распакованная папка.")), ui.lp(bottom = 10))
        ui.row(cOta2, ui.button(tr("Rozpakuj do wybranego folderu", "Extract to chosen folder", "Распаковать в выбранную папку"), G) { extractOta(false) })
        ui.row(cOta2, ui.button(tr("OTA zip -> hybrid ZIP (super flasher)", "OTA zip -> hybrid ZIP (super flasher)", "OTA zip -> гибридный ZIP (super flasher)"), G) { extractOta(true) })
        ui.row(cOta2, ui.button(tr("Sprawdz sumy folderu z OTA", "Verify folder checksums against OTA", "Сверить контрольные суммы папки с OTA"), G, ::verifyOta))

        // Strona 3: Firmware
        val p3 = pages[2]
        p3.addView(ui.title("Firmware", tr("Folder jak w FFF, wszystko w fastbootd", "FFF-style folder, everything in fastbootd", "Папка в стиле FFF, всё в fastbootd")))
        val cFw = ui.card(p3, tr("Folder", "Folder", "Папка"))
        fwSummary = ui.body(tr("Nie wybrano folderu", "No folder selected", "Папка не выбрана"), 14f, Ui.TEXT)
        fwSummary.typeface = Typeface.MONOSPACE
        cFw.addView(fwSummary, ui.lp(bottom = 12))
        ui.row(cFw, ui.button(tr("Wybierz folder", "Pick folder", "Выбрать папку"), G, ::pickFirmware))
        val cOpt = ui.card(p3, tr("Opcje", "Options", "Параметры"))
        ui.toggle(cOpt, tr("przelacz na drugi slot i wgraj na niego (jak FFF)", "switch to the other slot and flash it (like FFF)", "переключиться на другой слот и прошить его (как FFF)"), { opt.switchSlot }, { opt.switchSlot = it })
        ui.toggle(cOpt, tr("zezwól na usunięcie starego systemu przy braku miejsca", "allow planned old slot deletion if space is insufficient", "разрешить удаление старой системы при нехватке места"), { opt.freeOldSlotFirst }, { opt.freeOldSlotFirst = it }, danger = true)
        ui.toggle(cOpt, tr("bez przelaczania: oba sloty (fizyczne a+b, logiczne a)", "no switching: both slots (physical a+b, logical a)", "без переключения: оба слота (физические a+b, логические a)"), { opt.bothSlots }, { opt.bothSlots = it })
        ui.toggle(cOpt, tr("vbmeta off (wylacz weryfikacje)", "vbmeta off (disable verification)", "vbmeta выкл. (отключить проверку)"), { opt.disableVbmeta }, { opt.disableVbmeta = it })
        ui.toggle(cOpt, "CRITICAL + EXTRA", { opt.flashCritical }, { opt.flashCritical = it; opt.flashExtra = it })
        ui.toggle(cOpt, tr("także łańcuch startowy (xbl, tz, abl…) - ryzyko 9008", "also the boot chain (xbl, tz, abl…) - 9008 risk", "также цепочка загрузки (xbl, tz, abl…) - риск 9008"),
            { opt.flashBootChain }, { opt.flashBootChain = it; if (it) confirmBootChain() }, danger = true)
        bootChainSwitch = cOpt.getChildAt(cOpt.childCount - 1) as android.widget.Switch
        ui.toggle(cOpt, "MODEM", { opt.flashModem }, { opt.flashModem = it })
        ui.toggle(cOpt, tr("super_empty.img (jesli jest)", "super_empty.img (if present)", "super_empty.img (если есть)"), { opt.useSuperEmpty }, { opt.useSuperEmpty = it }, danger = true)
        ui.toggle(cOpt, tr("bez przełączania: usuń slot przeciwny do docelowego", "delete other-slot partitions from super", "удалить разделы другого слота из super"), { opt.deleteOtherSlot }, { opt.deleteOtherSlot = it }, danger = true)
        ui.toggle(cOpt, tr("restart do systemu na koniec", "reboot to system at the end", "в конце перезагрузить в систему"), { opt.rebootAtEnd }, { opt.rebootAtEnd = it })
        ui.toggle(cOpt, tr("wyczysc dane (userdata + metadata)", "wipe data (userdata + metadata)", "стереть данные (userdata + metadata)"), { opt.wipeData }, { opt.wipeData = it }, danger = true)
        ui.row(p3, ui.button(tr("Sprawdź bez zapisu", "Dry run", "Проверить без записи"), G) {
            firmware?.let { flashFolder(it, "Dry run", dryRun = true) }
                ?: log(tr("Wybierz folder firmware", "Choose a firmware folder"))
        })
        ui.row(p3, ui.button(tr("Flashuj firmware", "Flash firmware", "Прошить прошивку"), B, ::flashFirmware))

        val cSup = ui.card(p3, "Super flasher")
        cSup.addView(ui.body(tr("Z rozpakowanego OTA: SYSTEM -> SUPER/super.img + skrypty flash_all.bat/.sh na PC. Rozmiar super z OTA - telefon niepotrzebny.",
            "From an extracted OTA: SYSTEM -> SUPER/super.img + flash_all.bat/.sh scripts for PC. Super size from the OTA - no phone needed.",
            "Из распакованной OTA: SYSTEM -> SUPER/super.img + скрипты flash_all.bat/.sh для ПК. Размер super из OTA - телефон не нужен.")), ui.lp(bottom = 10))
        superEdit = ui.input(tr("rozmiar super (puste = z OTA, META/super_def.json)", "super size (empty = from OTA, META/super_def.json)", "размер super (пусто = из OTA, META/super_def.json)"))
        superEdit.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        cSup.addView(superEdit, ui.lp(bottom = 10))
        ui.row(cSup, ui.button(tr("Aplikacje do usuniecia (debloat)", "Apps to remove (debloat)", "Удаляемые приложения (debloat)"), G) { superImages()?.let { chooseDebloat(it) } })
        ui.row(cSup, ui.button(tr("Zbuduj super.img", "Build super.img", "Собрать super.img"), G) { buildSuperFlasher(false) })
        ui.row(cSup, ui.button(tr("Zbuduj hybrid ZIP (recovery + PC)", "Build hybrid ZIP (recovery + PC)", "Собрать гибридный ZIP (recovery + ПК)"), G) { buildSuperFlasher(true) })
        ui.toggle(cSup, tr("flashuj przez super.img, jesli jest w folderze", "flash via super.img if present in the folder", "прошивать через super.img, если он есть в папке"), { opt.useSuperImage }, { opt.useSuperImage = it })
        ui.toggle(cSup, tr("hybrid ZIP / flash_all: zachowaj obecne recovery (bez recovery.img)", "hybrid ZIP / flash_all: keep current recovery (no recovery.img)", "hybrid ZIP / flash_all: сохранить текущий recovery (без recovery.img)"), { opt.keepRecovery }, { opt.keepRecovery = it })

        for (box in listOf(cOpt, cSup)) for (i in 0 until box.childCount) {
            val child = box.getChildAt(i)
            if (child is android.widget.Switch) flashSwitches += child
        }

        // Strona 4: Franken
        val p4 = pages[3]
        p4.addView(ui.title("Franken", tr("Sprzet z bazy, system z dawcy", "Hardware from base, system from donor", "Железо из базы, система от донора")))
        val steps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
        steps.addView(ui.step(1, tr("Zbuduj", "Build", "Собрать"), true, ::buildFranken), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        steps.addView(ui.step(2, tr("Flashuj", "Flash", "Прошить"), false, ::flashFranken), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = ui.dp(10) })
        p4.addView(steps, ui.lp(bottom = 14))
        val cSrc = ui.card(p4, tr("Firmware", "Firmware", "Прошивка"))
        cSrc.addView(ui.sectionLabel(tr("Baza (sprzet)", "Base (hardware)", "База (железо)")).apply { setPadding(0, 0, 0, ui.dp(2)) })
        frBaseView = ui.value("-")
        cSrc.addView(frBaseView, ui.lp(bottom = 10))
        cSrc.addView(ui.sectionLabel(tr("Dawca (system)", "Donor (system)", "Донор (система)")).apply { setPadding(0, 0, 0, ui.dp(2)) })
        frDonorView = ui.value("-")
        cSrc.addView(frDonorView, ui.lp(bottom = 12))
        ui.row(cSrc, ui.button(tr("Baza (Neo 8)", "Base (Neo 8)", "База (Neo 8)"), G) { pickTree(REQ_FR_BASE) }, ui.button(tr("Dawca (GT 8 Pro)", "Donor (GT 8 Pro)", "Донор (GT 8 Pro)"), G) { pickTree(REQ_FR_DONOR) })
        ui.row(cSrc, ui.button(tr("Partycje: baza / dawca", "Partitions: base / donor", "Разделы: база / донор"), G, ::choosePartitions))
        ui.row(cSrc, ui.button(tr("Aplikacje do usuniecia (debloat)", "Apps to remove (debloat)", "Удаляемые приложения (debloat)"), G) { frankenGroups()?.get("SYSTEM")?.let { l -> chooseDebloat(l.associateBy { it.name.removeSuffix(".img") }) } })
        ui.row(cSrc, ui.button(tr("Franken -> hybrid ZIP (recovery, bez OTG)", "Franken -> hybrid ZIP (recovery, no OTG)", "Franken -> гибридный ZIP (recovery, без OTG)"), B, ::frankenHybrid))
        val cFr = ui.card(p4, tr("Poprawki", "Fixes", "Исправления"))
        ui.toggle(cFr, tr("my_product: konfiguracja sprzetu z bazy", "my_product: hardware config from base", "my_product: конфигурация железа из базы"), { frOpt.patchMyProduct }, { frOpt.patchMyProduct = it })
        ui.toggle(cFr, tr("wibracje z bazy (bez qcom_lmvibrator)", "vibration from base (no qcom_lmvibrator)", "вибрация из базы (без qcom_lmvibrator)"), { frOpt.fixVibration }, { frOpt.fixVibration = it })
        ui.toggle(cFr, tr("nakladka wyswietlacza z bazy", "display overlay from base", "оверлей дисплея из базы"), { frOpt.displayOverlayFromBase }, { frOpt.displayOverlayFromBase = it })
        ui.toggle(cFr, tr("my_manifest: wersja dawcy", "my_manifest: donor version", "my_manifest: версия донора"), { frOpt.patchMyManifest }, { frOpt.patchMyManifest = it })
        ui.toggle(cFr, tr("odm: producent/marka dawcy", "odm: donor manufacturer/brand", "odm: производитель/бренд донора"), { frOpt.patchOdmIdentity }, { frOpt.patchOdmIdentity = it })
        ui.toggle(cFr, tr("app_v2: odblokuj Telefon/Kontakty/SMS", "app_v2: unlock Phone/Contacts/SMS", "app_v2: разблокировать Телефон/Контакты/SMS"), { frOpt.unlockAppV2 }, { frOpt.unlockAppV2 = it })
        ui.toggle(cFr, tr("dzwonki z haptic_ringtone do product", "ringtones from haptic_ringtone to product", "рингтоны из haptic_ringtone в product"), { frOpt.ringtones }, { frOpt.ringtones = it })
        ui.toggle(cFr, tr("Franken Flasher jako aplikacja systemowa (restart bez roota; dawca AOSP: dotknij dwukrotnie, by wybudzic)",
            "Franken Flasher as system app (reboot without root; AOSP donor: double tap to wake)",
            "Franken Flasher как системное приложение (перезагрузка без root; донор AOSP: двойное касание для пробуждения)"), { frEmbed }, { frEmbed = it })
        // zapamietywane - np. wylaczone dla miksu AxionOS (ma wlasne), wlaczone dla miksu z GT 8 Pro
        ui.toggle(cFr, tr("  + Wydajnosc w aplikacji: optymalizacja aplikacji, limity CPU/GPU, czas w czestotliwosciach, aplikacje w tle",
            "  + Performance in the app: app optimisation, CPU/GPU limits, time in frequencies, background apps",
            "  + Производительность в приложении: оптимизация приложений, лимиты CPU/GPU, время на частотах, фоновые приложения"),
            { prefs.getBoolean("frPerf", true) }, { prefs.edit().putBoolean("frPerf", it).apply() })
        // dodatkowe aplikacje: wszystkie .apk z FrankenFlasher/apps -> product/app (np. menedzer APatch / KernelSU)
        ui.toggle(cFr, tr("dodatkowe aplikacje z FrankenFlasher/apps (aplikacje systemowe w product/app)",
            "extra apps from FrankenFlasher/apps (system apps in product/app)",
            "дополнительные приложения из FrankenFlasher/apps (системные в product/app)"),
            { prefs.getBoolean("frApps", true) }, { prefs.edit().putBoolean("frApps", it).apply() })
        ui.row(cFr, ui.button(tr("Dodaj APK do miksu", "Add APK to the mix", "Добавить APK в сборку"), G) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_EXTRA_APK)
        }, ui.button(tr("Lista", "List", "Список"), G) { extraApks(log = true) })
        ui.toggle(cFr, tr("biblioteki my_product/lib64 do product (Aparat)", "my_product/lib64 libraries to product (Camera)", "библиотеки my_product/lib64 в product (Камера)"), { frOpt.productLibs }, { frOpt.productLibs = it })
        ui.toggle(cFr, tr("nagrywanie rozmow (flagi regionu, jak modul Callrec)", "call recording (region flags, like the Callrec module)", "запись звонков (флаги региона, как модуль Callrec)"), { frOpt.callRecording }, { frOpt.callRecording = it })
        ui.toggle(cFr, tr("pomin my_preload", "skip my_preload", "пропустить my_preload"), { frOpt.skipMyPreload }, { frOpt.skipMyPreload = it })
        ui.toggle(cFr, tr("diagnoza startu: adb od startu, klucz komputera z FrankenFlasher/adbkey.pub (tylko do testow)", "boot diagnosis: adb from boot, PC key from FrankenFlasher/adbkey.pub (testing only)", "диагностика загрузки: adb с начала загрузки, ключ ПК из FrankenFlasher/adbkey.pub (только для тестов)"), { frOpt.bootDebug }, { frOpt.bootDebug = it })
        val cTools = ui.card(p4, tr("Narzedzia / testy", "Tools / tests", "Инструменты / тесты"))
        // pakiet serwisowy OPLUS (rozpakowany OFP: IMAGES/META) -> folder Frankena -> hybrid ZIP do recovery
        ui.row(cTools, ui.button(tr("Pakiet serwisowy OPLUS (IMAGES/META) -> hybrid ZIP do recovery", "OPLUS service package (IMAGES/META) -> hybrid ZIP for recovery",
            "Сервисный пакет OPLUS (IMAGES/META) -> гибридный ZIP для recovery"), G) {
            if (!hasAllFiles()) requestAllFiles()
            else {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_SERVICE)
            }
        })
        ui.row(cTools, ui.button(tr("ARB: porownaj odlozone obrazy bazy z firmware z telefonu (baza, pakiet EDL ZIP albo pobrane partycje)",
            "ARB: compare the base's set-aside images with the phone's firmware (base, EDL package ZIP or downloaded partitions)",
            "ARB: сравнить отложенные образы базы с прошивкой телефона (папка базы или скачанные разделы)"), G) { arbTool() })
        ui.row(cTools, ui.button(tr("Pakiet EDL - rozpakowany folder (IMAGES/META) -> BAZA Frankena", "EDL package - extracted folder (IMAGES/META) -> Franken BASE",
            "Пакет EDL - распакованная папка (IMAGES/META) -> БАЗА Franken"), G) {
            if (!hasAllFiles()) requestAllFiles()
            else {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_EDL_DIR)
            }
        })
        ui.row(cTools, ui.button(tr("Wyciagnij APK z obrazu (system.img, product.img...)", "Extract APKs from an image (system.img, product.img...)", "Извлечь APK из образа (system.img, product.img...)"), G) {
            if (!hasAllFiles()) requestAllFiles()
            else {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_APK_IMG)
            }
        })
        // root (APatch/Magisk/KernelSU): zapis obrazu na partycje TEGO telefonu, z kopia i sprawdzeniem sumy
        ui.row(cTools, ui.button(tr("Wgraj obraz .img na TEN telefon (root) - z kopia partycji", "Flash an .img to THIS phone (root) - with a partition backup",
            "Прошить образ .img на ЭТОТ телефон (root) - с копией раздела"), G) {
            if (!hasAllFiles()) requestAllFiles()
            else {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_FLASH_IMG)
            }
        })
        ui.row(cTools, ui.button(tr("Dostep do plikow", "File access", "Доступ к файлам"), G, ::requestAllFiles), ui.button(tr("Test narzedzi EROFS", "Test EROFS tools", "Тест утилит EROFS"), G, ::testErofsTools))
        ui.row(cTools, ui.button(tr("Test: wypakuj obraz EROFS", "Test: extract EROFS image", "Тест: распаковать образ EROFS"), G) {
            erofsWriteTest = false
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_EROFS_TEST)
        })
        ui.row(cTools, ui.button(tr("Test: zapis do kopii obrazu", "Test: write to image copy", "Тест: запись в копию образа"), G) {
            erofsWriteTest = true
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_EROFS_TEST)
        })

        // --- panel postepu i logu (szklo) ---
        val act = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = ui.glass(20f); setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10)) }
        stepView = TextView(this).apply { textSize = 13.5f; setTextColor(Ui.TEXT); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        act.addView(stepView)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.argb(60, 255, 255, 255))
        }
        act.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(8)).apply { topMargin = ui.dp(4); bottomMargin = ui.dp(2) })
        progressText = TextView(this).apply { textSize = 12f; setTextColor(Ui.TEXT2); isSingleLine = true; visibility = android.view.View.GONE }
        act.addView(progressText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = ui.dp(4) })
        val logBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        var expanded = false
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 10.5f; setTextColor(Ui.TEXT2); setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(logView) }
        logBar.addView(ui.sectionLabel("Log  ⌃").apply {
            setPadding(0, ui.dp(4), 0, ui.dp(4))
            setOnClickListener {
                expanded = !expanded
                scroll.layoutParams = scroll.layoutParams.apply { height = ui.dp(if (expanded) 420 else 120) }
                text = if (expanded) "LOG  ⌄" else "LOG  ⌃"
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        fun small(t: String, a: () -> Unit) = TextView(this).apply {
            text = t; textSize = 12.5f; setTextColor(Ui.ACCENT); setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4)); setOnClickListener { a() }
        }
        logBar.addView(small(tr("Zapisz", "Save", "Сохранить")) { saveLog() })
        logBar.addView(small(tr("Udostepnij", "Share", "Поделиться")) { shareLog() })
        logBar.addView(small(tr("Wyczysc", "Clear", "Очистить")) { logView.text = "" })
        act.addView(logBar)
        act.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(120)))
        root.addView(act, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(8)) })

        // --- dolna nawigacja ---
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = ui.glass(26f, alphaTop = 30, alphaBottom = 14); setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6)) }
        val items = listOf(
            ui.navItem(R.drawable.ic_nav_fastboot, "Fastboot"), ui.navItem(R.drawable.ic_nav_download, tr("Pobierz", "Get", "Получить")),
            ui.navItem(R.drawable.ic_nav_ota, "OTA"), ui.navItem(R.drawable.ic_nav_firmware, "Firmware"), ui.navItem(R.drawable.ic_nav_franken, "Franken"),
        )
        val order = listOf(0, 4, 1, 2, 3) // pozycja w nawigacji -> strona
        fun showTab(i: Int) {
            pageScroll.removeAllViews()
            pageScroll.addView(pages[order[i]])
            pageScroll.scrollTo(0, 0)
            items.forEachIndexed { k, it -> ui.setNavSelected(it, k == i) }
            prefs.edit().putInt("tab", i).apply()
        }
        items.forEachIndexed { i, it ->
            it.view.setOnClickListener { showTab(i) }
            nav.addView(it.view, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = ui.dp(4) })
        }
        root.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(10)) })

        showTab(prefs.getInt("tab", 0).coerceIn(0, 4))
        restoreState()
        // Android 15+ rysuje pod paskami systemowymi - odsun tresc o ich wysokosc
        @Suppress("DEPRECATION")
        root.setOnApplyWindowInsetsListener { v, ins ->
            v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom)
            // klawiatura: chowaj log i dolny pasek, zeby pole tekstowe mialo miejsce
            val ime = if (android.os.Build.VERSION.SDK_INT >= 30) ins.isVisible(android.view.WindowInsets.Type.ime())
                else ins.systemWindowInsetBottom > ui.dp(200)
            val vis = if (ime) android.view.View.GONE else android.view.View.VISIBLE
            if (act.visibility != vis) {
                act.visibility = vis; nav.visibility = vis
                if (ime) pageScroll.post { currentFocus?.let { f -> val r = android.graphics.Rect(); f.getDrawingRect(r); f.requestRectangleOnScreen(r, false) } }
            }
            ins
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        setContentView(bg)
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    /** Test czujnikow swiatla (LightProbe) - automatyczna jasnosc w miksie Franken; ekran wlaczony do konca. */
    private fun lightProbe() {
        if (probeRunning) { log(tr("Test czujnika swiatla juz trwa", "Light sensor test already running", "Тест датчика света уже идёт")); return }
        probeRunning = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        log(tr("Test czujnika swiatla: ok. 80 s, nie wychodz z aplikacji. Wibracje: 1 - normalnie, 2 - zakryj dlonia gore ekranu, " +
                "3 - poswiec mocno w gore ekranu, dluga - normalnie, 4 - machaj dlonia nad gora ekranu az do 2 dlugich (koniec). " +
                "Pod koniec automatyczna jasnosc wylaczy sie na kilka sekund.",
            "Light sensor test: ~80 s, stay in the app. Vibrations: 1 - normal, 2 - cover the top of the screen, " +
                "3 - shine a bright light on the top of the screen, long - normal, 4 - wave your hand over the top of the screen until 2 long ones (end). " +
                "Near the end auto brightness turns off for a few seconds.",
            "Тест датчика света: ~80 с, не выходите из приложения. Вибрации: 1 - как обычно, 2 - закройте верх экрана ладонью, " +
                "3 - посветите ярко на верх экрана, длинная - как обычно, 4 - водите ладонью над верхом экрана до 2 длинных (конец). " +
                "В конце автояркость выключится на несколько секунд."))
        Thread {
            try {
                val f = LightProbe(this, ::log).run()
                log(tr("Test czujnika swiatla: gotowe - wynik w $f", "Light sensor test: done - result in $f", "Тест датчика света: готово - результат в $f"))
            } catch (e: Exception) {
                log(tr("Test czujnika swiatla: blad $e", "Light sensor test: error $e", "Тест датчика света: ошибка $e"))
            } finally {
                probeRunning = false
                runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        }.start()
    }

    fun log(msg: String) {
        val line = synchronized(logLock) {
            val l = "${timeFmt.format(Date())} $msg\n"
            try { logFile?.appendText(l) } catch (_: Exception) {}
            l
        }
        runOnUiThread { appendLogLine(line) }
    }

    private fun appendLogLine(line: String) {
        logView.append(line)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    @Suppress("DEPRECATION")
    private fun saveLog() {
        val name = logFile?.name ?: "franken-flasher-log.txt"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE, name), REQ_SAVE_LOG)
    }

    private fun shareLog() {
        val text = logView.text.toString().takeLast(400_000)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Franken Flasher log").putExtra(Intent.EXTRA_TEXT, text), tr("Udostepnij log", "Share log", "Поделиться логом")))
    }

    /** Pasek + tekst: ile z ilu, procent, predkosc (srednia z ostatnich sekund) i pozostaly czas. */
    private fun setProgress(done: Long, total: Long) = runOnUiThread {
        progress.progress = if (total > 0) (done * 1000 / total).toInt() else 0
        if (total <= 0) { progressText.visibility = android.view.View.GONE; pTotal = 0; return@runOnUiThread }
        val now = android.os.SystemClock.elapsedRealtime()
        if (total != pTotal || done < pLastDone) { pTotal = total; pWinT = now; pWinDone = done; pSpeed = 0.0 }
        pLastDone = done
        val dt = now - pWinT
        if (dt >= 2000) {
            val inst = (done - pWinDone) * 1000.0 / dt
            pSpeed = if (pSpeed == 0.0) inst else pSpeed * 0.6 + inst * 0.4
            pWinT = now; pWinDone = done
        }
        fun size(b: Long) = if (total >= (1L shl 30)) "%.2f GB".format(b / 1073741824.0) else "${b / (1 shl 20)} MB"
        val sb = StringBuilder("${size(done)} / ${size(total)}  ·  %.1f%%".format(done * 100.0 / total))
        if (pSpeed > 0) {
            sb.append("  ·  %.1f MB/s".format(pSpeed / (1 shl 20)))
            val eta = ((total - done) / pSpeed).toLong()
            if (eta > 0) sb.append("  ·  " + tr("zostalo ", "left ", "осталось ") + (if (eta >= 60) "${eta / 60} min ${eta % 60} s" else "$eta s"))
        }
        progressText.text = sb
        progressText.visibility = android.view.View.VISIBLE
    }

    // ---------------- USB ----------------

    private fun connect() {
        if (busy) return
        if (fb != null) { log(tr("Juz polaczono: ${transport?.device?.productName}", "Already connected: ${transport?.device?.productName}", "Уже подключено: ${transport?.device?.productName}")); return }
        val candidates = usb.deviceList.values.filter { UsbFastbootTransport.findInterface(it) != null }
        if (candidates.size > 1) { log(tr("Podłącz tylko jeden telefon fastboot.", "Connect only one fastboot device.")); return }
        val dev = candidates.singleOrNull()
        if (dev == null) { log(tr("Nie znaleziono urzadzenia fastboot. Sprawdz kabel OTG i tryb fastboot.", "No fastboot device found. Check the OTG cable and fastboot mode.", "Устройство fastboot не найдено. Проверьте кабель OTG и режим fastboot.")); return }
        requestOrOpen(dev)
    }

    private fun requestOrOpen(dev: UsbDevice) {
        if (usb.hasPermission(dev)) { openDevice(dev); return }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), flags)
        usb.requestPermission(dev, pi)
        log(tr("Prosba o dostep do USB...", "Requesting USB access...", "Запрос доступа к USB..."))
    }

    private fun openDevice(dev: UsbDevice, showInfo: Boolean = true) {
        closeDevice()
        try {
            val t = UsbFastbootTransport.open(usb, dev)
            transport = t
            fb = Fastboot(t, ::log)
            log(tr("Polaczono: ${dev.manufacturerName ?: ""} ${dev.productName ?: ""} (${dev.deviceName})", "Connected: ${dev.manufacturerName ?: ""} ${dev.productName ?: ""} (${dev.deviceName})", "Подключено: ${dev.manufacturerName ?: ""} ${dev.productName ?: ""} (${dev.deviceName})"))
            setConn(true, dev.productName ?: dev.deviceName)
            if (showInfo) info()
        } catch (e: Exception) {
            log(tr("Blad polaczenia: ${e.message}", "Connection error: ${e.message}", "Ошибка подключения: ${e.message}"))
        }
    }

    private fun closeDevice() {
        try { transport?.close() } catch (_: Exception) {}
        transport = null
        fb = null
        setConn(false)
    }

    /** Operacja na drugim telefonie: odrzucona (nie kolejkowana), gdy trwa inna - zeby np. czyszczenie stukniete w trakcie
     *  flasha nie wykonalo sie po nim bez ponownego pytania. busy ustawiane przed kolejka (dwa szybkie stukniecia = jedno). */
    private fun withFb(afterSuccess: (() -> Unit)? = null, block: (Fastboot) -> Unit) {
        val f = fb ?: run { log(tr("Najpierw nacisnij Polacz", "Tap Connect first", "Сначала нажмите «Подключить»")); return }
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        busy = true
        exec.execute {
            try { block(f) } catch (e: Exception) {
                log("BLAD: ${e.message}")
                return@execute
            } finally { busy = false }
            if (afterSuccess != null) runOnUiThread {
                if (!isFinishing && !isDestroyed) afterSuccess()
            }
        }
    }

    /** Czeka, az urzadzenie wroci po restarcie (fastboot/fastbootd) i laczy sie ponownie. Wywolywac z watku roboczego. */
    private fun reconnectBlocking(timeoutMs: Long): Fastboot {
        closeDevice()
        log(tr("Czekam na ponowne polaczenie...", "Waiting for reconnection...", "Ожидание повторного подключения..."))
        Thread.sleep(4000)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val candidates = usb.deviceList.values.filter { UsbFastbootTransport.findInterface(it) != null }
            if (candidates.size > 1) throw FastbootException(tr("Podłącz tylko jeden telefon fastboot.", "Connect only one fastboot device."))
            val dev = candidates.singleOrNull()
            if (dev != null) {
                if (!usb.hasPermission(dev)) {
                    val l = CountDownLatch(1)
                    permLatch = l
                    runOnUiThread { requestOrOpen(dev) }
                    try {
                        if (!l.await(90, TimeUnit.SECONDS) || !usb.hasPermission(dev))
                            throw FastbootException(tr("Brak dostępu USB.", "USB permission unavailable."))
                    } finally { permLatch = null }
                }
                if (usb.hasPermission(dev)) {
                    openDevice(dev, false)
                    fb?.let { return it }
                }
            }
            Thread.sleep(1500)
        }
        throw FastbootException(tr("Urzadzenie nie wrocilo po restarcie", "Device did not come back after reboot", "Устройство не вернулось после перезагрузки"))
    }

    private fun setStep(s: String) = runOnUiThread { stepView.text = s; stateChip.text = s.substringBefore(':').take(24) }

    @Suppress("DEPRECATION")
    private fun pickFirmware() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FIRMWARE)
    }

    private val prefs by lazy { getSharedPreferences("ff", MODE_PRIVATE) }

    /** Przywraca foldery i ostatni zbudowany Franken z poprzedniego uruchomienia. */
    private fun restoreState() {
        val perms = contentResolver.persistedUriPermissions.map { it.uri }
        prefs.getString("otaUri", null)?.let { Uri.parse(it) }?.takeIf { it in perms || (it.scheme == "file" && File(it.path ?: "").isFile) }?.let { otaUri = it; otaName = prefs.getString("otaName", "") ?: "" }
        prefs.getString("otaOut", null)?.let { Uri.parse(it) }?.takeIf { it in perms }?.let { otaOut = it }
        if (otaUri != null || otaOut != null) updateOtaView()
        prefs.getString("fwTree", null)?.let { u ->
            val uri = Uri.parse(u)
            if (contentResolver.persistedUriPermissions.any { it.uri == uri }) loadFirmware(uri, save = false)
        }
        prefs.getString("frBase", null)?.let { File(it) }?.takeIf { it.isDirectory }?.let { frBase = it; frBaseView.text = it.path.removePrefix("/storage/emulated/0/") }
        prefs.getString("frDonor", null)?.let { File(it) }?.takeIf { it.isDirectory }?.let { frDonor = it; frDonorView.text = it.path.removePrefix("/storage/emulated/0/") }
        prefs.getString("frFromBase", null)?.let { v -> frOpt.fromBase = v.split(',').filter { it.isNotBlank() }.toMutableSet() }
        prefs.getString("frResult", null)?.let { txt ->
            val groups = LinkedHashMap<String, MutableList<pl.luki.frankenflasher.firmware.DocImage>>()
            val aside = HashSet<String>(); val bases = LinkedHashSet<File>()
            var ok = true
            txt.lines().filter { it.contains('|') }.forEach { l ->
                val (g, path) = l.split('|', limit = 2)
                val f = File(path)
                if (!f.isFile) ok = false else groups.getOrPut(g) { ArrayList() } += pl.luki.frankenflasher.firmware.DocImage(f)
                if (g != "SYSTEM") f.parentFile?.parentFile?.let { bases += it }
            }
            bases.forEach { aside += pl.luki.frankenflasher.franken.BootChain.aside(it) }
            if (ok && groups.isNotEmpty()) {
                frResult = FirmwareFolder(groups, aside = aside)
                log(tr("Ostatni Franken gotowy do flashowania (bez ponownego budowania):\n", "Last Franken ready to flash (no rebuild needed):\n", "Последний Franken готов к прошивке (без повторной сборки):\n") + frResult!!.summary())
            }
        }
    }

    private fun saveFranken(r: pl.luki.frankenflasher.franken.Franken.Result?) {
        val e = prefs.edit()
        frBase?.let { e.putString("frBase", it.path) }
        frDonor?.let { e.putString("frDonor", it.path) }
        e.putString("frFromBase", frOpt.fromBase.joinToString(","))
        if (r != null) e.putString("frResult", r.groups.flatMap { (g, l) -> l.map { "$g|${it.path}" } }.joinToString("\n"))
        else e.remove("frResult")
        e.apply()
    }

    private fun loadFirmware(tree: Uri, save: Boolean = true) {
        firmware = null
        if (save) { prefs.edit().putString("fwTree", tree.toString()).apply(); superFolder = null }
        try { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        exec.execute {
            try {
                val fw = FirmwareFolder.scan(this, tree)
                firmware = fw.takeIf { f -> f.groups.values.any { it.isNotEmpty() } }
                runOnUiThread { fwSummary.text = fw.summary() }
                log(tr("Folder firmware:\n", "Firmware folder:\n", "Папка прошивки:\n") + fw.summary())
                if (fw.groups.isEmpty()) log(tr("Brak podfolderow BOOTLOADER/CRITICAL/SYSTEM... - wybierz glowny folder firmware", "No BOOTLOADER/CRITICAL/SYSTEM... subfolders - pick the main firmware folder", "Нет подпапок BOOTLOADER/CRITICAL/SYSTEM... - выберите основную папку прошивки"))
            } catch (e: Exception) { log(tr("Blad odczytu folderu: ${e.message}", "Folder read error: ${e.message}", "Ошибка чтения папки: ${e.message}")) }
        }
    }

    @Suppress("DEPRECATION")
    private fun pickOta() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_OTA)
    }

    @Suppress("DEPRECATION")
    private fun pickOtaOut() { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_OTA_OUT) }

    private fun updateOtaView() = runOnUiThread {
        otaView.text = "OTA: ${otaName.ifEmpty { "-" }}\n" + tr("cel", "target", "цель") + ": ${otaOut?.lastPathSegment?.substringAfterLast(':') ?: "-"}"
    }

    private fun docIdToFile(id: String): File? {
        val i = id.indexOf(':'); if (i < 0) return null
        val vol = id.substring(0, i); val path = id.substring(i + 1)
        val root = if (vol.equals("primary", true)) android.os.Environment.getExternalStorageDirectory() else File("/storage/$vol")
        return if (path.isEmpty()) root else File(root, path)
    }

    private fun isExtracted(d: File?) = d != null && File(d, "SYSTEM").isDirectory &&
        (File(d, "extract_ok.txt").isFile || File(d, "super_groups.txt").isFile || File(d, "super_def.json").isFile)

    /** Wczesniej rozpakowany folder tego OTA: zapamietany po rozpakowaniu albo w folderze docelowym (takze "nazwa (1)" itd.). */
    private fun findExtracted(): File? {
        val base = otaName.substringBeforeLast('.').ifEmpty { "firmware" }
        val c = ArrayList<File?>()
        if (otaName.isEmpty() || prefs.getString("lastExtractOta", null) == otaName) c += prefs.getString("lastExtract", null)?.let { File(it) }
        treeToFile(otaOut ?: Uri.EMPTY)?.let { o ->
            if (otaName.isNotEmpty()) { c += File(o, base); (1..5).forEach { c += File(o, "$base ($it)") } }
            c += o
        }
        return c.firstOrNull { isExtracted(it) }
    }

    private fun extractOta(thenHybrid: Boolean = false) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        // juz rozpakowane wczesniej - od razu buduj hybrid ZIP (bez ponownego rozpakowania)
        if (thenHybrid) findExtracted()?.let { prev ->
            log(tr("OTA juz rozpakowane: ${prev.path.removePrefix("/storage/emulated/0/")} - pomijam rozpakowanie, buduje hybrid ZIP",
                "OTA already extracted: ${prev.path.removePrefix("/storage/emulated/0/")} - skipping extraction, building hybrid ZIP",
                "OTA уже распакована: ${prev.path.removePrefix("/storage/emulated/0/")} - пропускаю распаковку, собираю гибридный ZIP"))
            superFolder = prev
            buildSuperFlasher(true)
            return
        }
        val inUri = otaUri ?: run { log(tr("Najpierw wybierz plik OTA", "Pick an OTA file first", "Сначала выберите файл OTA")); return }
        val out = otaOut ?: run { log(tr("Najpierw wybierz folder docelowy", "Pick a target folder first", "Сначала выберите целевую папку")); return }
        busy = true
        exec.execute {
            var dir: File? = null
            try {
                setStep(tr("Rozpakowywanie $otaName...", "Extracting $otaName...", "Распаковка $otaName..."))
                log(tr("Rozpakowywanie $otaName", "Extracting $otaName", "Распаковка $otaName"))
                val t0 = System.currentTimeMillis()
                val r = OtaExtractor(this, ::log, ::setProgress).extract(inUri, otaName, out)
                val fw = FirmwareFolder.scan(this, r.tree, r.folderDocId)
                firmware = fw.takeIf { f -> f.groups.values.any { it.isNotEmpty() } }
                runOnUiThread { fwSummary.text = fw.summary() }
                log(tr("Gotowe w ${(System.currentTimeMillis() - t0) / 1000} s. Folder ustawiony do flashowania:\n", "Done in ${(System.currentTimeMillis() - t0) / 1000} s. Folder set for flashing:\n", "Готово за ${(System.currentTimeMillis() - t0) / 1000} с. Папка задана для прошивки:\n") + fw.summary())
                setStep(tr("Rozpakowano - mozna flashowac", "Extracted - ready to flash", "Распаковано - готово к прошивке"))
                docIdToFile(r.folderDocId)?.takeIf { it.isDirectory }?.let { prefs.edit().putString("lastExtract", it.path).putString("lastExtractOta", otaName).apply() }
                if (thenHybrid) {
                    dir = docIdToFile(r.folderDocId)
                    if (dir == null || !dir.isDirectory) { dir = null; log(tr("Nie moge znalezc rozpakowanego folderu jako sciezki - wybierz go w zakladce Firmware", "Cannot map the extracted folder to a path - pick it in the Firmware tab", "Не удаётся определить путь распакованной папки - выберите её во вкладке «Прошивка»")) }
                }
            } catch (e: Exception) {
                log(tr("BLAD rozpakowania: ${e.message ?: e}", "EXTRACTION ERROR: ${e.message ?: e}", "ОШИБКА РАСПАКОВКИ: ${e.message ?: e}"))
                setStep(tr("BLAD rozpakowania", "EXTRACTION ERROR", "ОШИБКА РАСПАКОВКИ"))
            } finally { setProgress(0, 0); busy = false }
            dir?.let { d -> superFolder = d; runOnUiThread { buildSuperFlasher(true) } }
        }
    }

    private fun dirFirmware(dir: File) = FirmwareFolder.fromDirectory(dir)

    /** Rozpakowanie OTA do FrankenFlasher/Baza|Dawca/<wersja> (dostep do wszystkich plikow, bez wyboru folderu). */
    private fun extractRole(base: Boolean) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val inUri = otaUri ?: run { log(tr("Najpierw wybierz plik OTA", "Pick an OTA file first", "Сначала выберите файл OTA")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        busy = true
        exec.execute {
            var dir: File? = null
            try {
                val ex = OtaExtractor(this, ::log, ::setProgress)
                // niedokonczone pobieranie pakietu EDL (.zip.part + mapa) - rozpakowanie tego, co cale
                val partial = otaName.endsWith(".zip.part", true)
                // gzip (.tar.gz, .gz) - takze z mylaca nazwa .zip (naglowek 1F 8B 08)
                val gz = !partial && isGzipUri(inUri)
                // pakiet EDL: nazwa z version_info.txt (pliki z serwerow z plikami bywaja nazwane losowo, np. c1ffabcd...zip)
                val name = (if (gz) gzVersionName(inUri) else if (otaName.endsWith(".zip", true) || partial) edlVersionName(inUri) else null)
                    ?.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")?.take(80)
                    ?: ex.versionName(inUri, otaName.removeSuffix(".part"))
                val role = if (base) "Baza" else "Dawca"
                val d = File(File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/$role"), name)
                if (isExtracted(d) && File(d, "extract_ok.txt").takeIf { it.isFile }?.readText()?.trim().let { it == null || it == otaName }) {
                    log(tr("$role: $name juz rozpakowane - pomijam rozpakowanie", "$role: $name already extracted - skipping extraction", "$role: $name уже распакована - пропускаю распаковку"))
                } else {
                    if (d.exists()) d.deleteRecursively()
                    val free = android.os.Environment.getExternalStorageDirectory().usableSpace
                    log(tr("Rozpakowywanie $otaName -> FrankenFlasher/$role/$name (wolne ${free / (1 shl 30)} GB)", "Extracting $otaName -> FrankenFlasher/$role/$name (free ${free / (1 shl 30)} GB)", "Распаковка $otaName -> FrankenFlasher/$role/$name (свободно ${free / (1 shl 30)} ГБ)"))
                    setStep(tr("Rozpakowywanie ($role)...", "Extracting ($role)...", "Распаковка ($role)..."))
                    val t0 = System.currentTimeMillis()
                    if (partial) {
                        val f = inUri.path?.let { File(it) }?.takeIf { it.isFile }
                            ?: throw java.io.IOException(tr("Niepelny plik: brak dostepu do ${otaName}", "Incomplete file: cannot access $otaName", "Неполный файл: нет доступа к $otaName"))
                        val miss = pl.luki.frankenflasher.ota.FastDownload.missingChunks(f, f.length()) ?: emptyList()
                        val dmg = pl.luki.frankenflasher.ota.PartialZip.damaged(f, miss)
                            ?: throw java.io.IOException(tr("Niepelny plik: spis ZIP lezy w brakujacym kawalku - dokoncz pobieranie", "Incomplete file: the ZIP directory is in a missing chunk - finish the download", "Неполный файл: каталог ZIP в недостающей части - докачайте"))
                        if (!isEdlZip(inUri)) throw java.io.IOException(tr("Niepelny plik da sie rozpakowac tylko jako pakiet EDL (IMAGES/ + META/) - OTA trzeba pobrac do konca",
                            "Only an EDL package (IMAGES/ + META/) can be extracted from an incomplete file - an OTA must be fully downloaded",
                            "Из неполного файла можно распаковать только пакет EDL - OTA нужно скачать полностью"))
                        log(tr("Niepelne pobieranie: brakuje ${miss.size} kawalkow - pomijam ${dmg.size} plikow, ktore w nich leza",
                            "Incomplete download: ${miss.size} chunks missing - skipping ${dmg.size} files inside them",
                            "Неполная загрузка: не хватает ${miss.size} частей - пропускаю файлов: ${dmg.size}"))
                        extractEdl(inUri, d, base, dmg.map { it.name.replace('\\', '/') }.toSet())
                        if (base) fillPartialBase(d, otaName)
                        else if (pl.luki.frankenflasher.franken.BaseFill.lost(d).isNotEmpty()) log(tr(
                            "UWAGA: niepelny pakiet jako DAWCA - brakujace partycje (${pl.luki.frankenflasher.franken.BaseFill.lost(d).joinToString()}) w miksie wzialby z bazy (inna wersja). Lepiej uzyj go jako BAZY",
                            "WARNING: incomplete package as DONOR - the missing partitions (${pl.luki.frankenflasher.franken.BaseFill.lost(d).joinToString()}) would come from the base in a mix (another version). Better use it as the BASE",
                            "ВНИМАНИЕ: неполный пакет как ДОНОР - недостающие разделы (${pl.luki.frankenflasher.franken.BaseFill.lost(d).joinToString()}) в миксе возьмутся из базы. Лучше используйте его как БАЗУ"))
                    } else if (gz) extractGz(inUri, d, base)
                    else if (otaName.endsWith(".zip", true) && isEdlZip(inUri)) extractEdl(inUri, d, base)
                    else if (otaName.endsWith(".zip", true) && isQfilZip(inUri)) extractQfilZip(inUri, d, base)
                    else ex.extractToDir(inUri, otaName, d)
                    log(tr("Gotowe w ${(System.currentTimeMillis() - t0) / 1000} s", "Done in ${(System.currentTimeMillis() - t0) / 1000} s", "Готово за ${(System.currentTimeMillis() - t0) / 1000} с"))
                }
                dir = d
                val fw = dirFirmware(d)
                firmware = fw.takeIf { f -> f.groups.values.any { it.isNotEmpty() } }
                runOnUiThread { fwSummary.text = fw.summary() }
                prefs.edit().putString("lastExtract", d.path).putString("lastExtractOta", otaName).apply()
                superFolder = d
                runOnUiThread {
                    if (base) { frBase = d; frBaseView.text = d.path.removePrefix("/storage/emulated/0/") }
                    else { frDonor = d; frDonorView.text = d.path.removePrefix("/storage/emulated/0/") }
                    frResult = null
                    saveFranken(null)
                }
                log(tr("Franken: ${if (base) "BAZA" else "DAWCA"} = FrankenFlasher/$role/$name\n", "Franken: ${if (base) "BASE" else "DONOR"} = FrankenFlasher/$role/$name\n", "Franken: ${if (base) "БАЗА" else "ДОНОР"} = FrankenFlasher/$role/$name\n") + fw.summary())
                setStep(tr("Rozpakowano ($role: $name)", "Extracted ($role: $name)", "Распаковано ($role: $name)"))
            } catch (e: Exception) {
                log(tr("BLAD rozpakowania: ${e.message ?: e}", "EXTRACTION ERROR: ${e.message ?: e}", "ОШИБКА РАСПАКОВКИ: ${e.message ?: e}")); setStep(tr("BLAD rozpakowania", "EXTRACTION ERROR", "ОШИБКА РАСПАКОВКИ"))
            } finally { busy = false; setProgress(0, 0) }
        }
    }

    /** Plik zaczyna sie naglowkiem gzip (1F 8B 08): .gz / .tar.gz, takze z nazwa .zip (serwery nazywaja pliki skrotem). */
    private fun isGzipUri(uri: Uri): Boolean = try {
        contentResolver.openInputStream(uri)?.use { i ->
            val h = ByteArray(3); var n = 0
            while (n < 3) { val k = i.read(h, n, 3 - n); if (k < 0) break; n += k }
            n == 3 && pl.luki.frankenflasher.franken.TarGz.isGzip(h)
        } ?: false
    } catch (_: Exception) { false }

    /** Nazwa wersji z pierwszego folderu archiwum .tar.gz (np. PD2536F_EX_A_16.0.8.17.W30) albo null. */
    private fun gzVersionName(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { i ->
            pl.luki.frankenflasher.franken.TarGz.firstTarPath(i)?.takeIf { '/' in it }?.substringBefore('/')
                ?.takeIf { it.length >= 6 && it.any(Char::isDigit) }
        }
    } catch (_: Exception) { null }

    private fun uriSize(uri: Uri): Long = try { contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L } catch (_: Exception) { -1L }

    /** .tar.gz / .gz -> FrankenFlasher/Rozpakowane/<nazwa>, potem jak pakiet (QFIL - dawca, EDL OPLUS, OTA). */
    private fun extractGz(inUri: Uri, d: File, base: Boolean) {
        val total = uriSize(inUri)
        val tmp = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/Rozpakowane/${d.name}")
        val stamp = "$otaName $total"
        val ok = File(tmp, ".franken_rozpakowane")
        if (ok.isFile && ok.readText().trim() == stamp) {
            log(tr("gzip: FrankenFlasher/Rozpakowane/${d.name} juz rozpakowane - pomijam", "gzip: FrankenFlasher/Rozpakowane/${d.name} already unpacked - skipping",
                "gzip: FrankenFlasher/Rozpakowane/${d.name} уже распаковано - пропускаю"))
        } else {
            tmp.deleteRecursively(); tmp.mkdirs()
            log(tr("Plik gzip (${total shr 20} MB, nie ZIP mimo nazwy): $otaName -> FrankenFlasher/Rozpakowane/${d.name}",
                "gzip file (${total shr 20} MB, not a ZIP despite the name): $otaName -> FrankenFlasher/Rozpakowane/${d.name}",
                "Файл gzip (${total shr 20} МБ, не ZIP вопреки имени): $otaName -> FrankenFlasher/Rozpakowane/${d.name}"))
            setStep(tr("Rozpakowywanie gzip...", "Unpacking gzip...", "Распаковка gzip..."))
            val t0 = System.currentTimeMillis()
            // serwery vivo: nazwa = czas (14 cyfr) + MD5 pliku - sprawdzane w tym samym przebiegu
            val md5 = Regex("^\\d{14}([0-9a-fA-F]{32})(?: \\(\\d+\\))?\\.").find(otaName)?.groupValues?.get(1)?.lowercase()
            if (md5 != null) log(tr("  w nazwie pliku jest suma $md5 (MD5?) - sprawdzam ja przy rozpakowaniu", "  the file name contains $md5 (MD5?) - checked while unpacking",
                "  в имени файла есть сумма $md5 (MD5?) - проверяю при распаковке"))
            val r = (contentResolver.openInputStream(inUri) ?: throw java.io.IOException(tr("Nie mozna otworzyc $otaName", "Cannot open $otaName", "Не удаётся открыть $otaName"))).use { i ->
                pl.luki.frankenflasher.franken.TarGz.unpack(i, total, tmp, d.name, md5, ::log) { a, t -> setProgress(a, t) }
            }
            val s = (System.currentTimeMillis() - t0) / 1000
            log(tr("gzip: ${if (r.tar) "tar, plikow: ${r.files.size}" else "jeden plik: ${r.files.firstOrNull()?.name}"}, ${r.bytes shr 20} MB w $s s" +
                    (if (r.skippedLinks > 0) ", pominiete dowiazania: ${r.skippedLinks}" else "") + " - suma CRC gzip zgodna",
                "gzip: ${if (r.tar) "tar, files: ${r.files.size}" else "single file: ${r.files.firstOrNull()?.name}"}, ${r.bytes shr 20} MB in $s s" +
                    (if (r.skippedLinks > 0) ", links skipped: ${r.skippedLinks}" else "") + " - gzip CRC OK",
                "gzip: ${if (r.tar) "tar, файлов: ${r.files.size}" else "один файл: ${r.files.firstOrNull()?.name}"}, ${r.bytes shr 20} МБ за $s с" +
                    (if (r.skippedLinks > 0) ", пропущено ссылок: ${r.skippedLinks}" else "") + " - CRC gzip в порядке"))
            ok.writeText(stamp)
        }
        unpackedToRole(tmp, d, base)
        log(tr("Rozpakowane archiwum zostaje w FrankenFlasher/Rozpakowane/${d.name} - mozesz je usunac (oryginal $otaName wystarczy)",
            "The unpacked archive stays in FrankenFlasher/Rozpakowane/${d.name} - you can delete it (the original $otaName is enough)",
            "Распакованный архив остаётся в FrankenFlasher/Rozpakowane/${d.name} - его можно удалить (оригинала $otaName достаточно)"))
    }

    /** Rozpakowane archiwum -> baza/dawca: pakiet QFIL z super (tylko dawca), pakiet EDL OPLUS albo OTA (zip z payload.bin, payload.bin). */
    private fun unpackedToRole(root: File, d: File, base: Boolean) {
        val src = pl.luki.frankenflasher.franken.FolderSource(root)
        if (pl.luki.frankenflasher.franken.QfilPackage.superChunks(src) != null) { qfilToDonor(src, d, base); return }
        root.walkTopDown().maxDepth(3).firstOrNull { it.isDirectory && pl.luki.frankenflasher.franken.ServicePackage.looksLike(it) }?.let { edl ->
            convertEdl(pl.luki.frankenflasher.franken.FolderSource(edl), d, base, otaName); return
        }
        val ota = root.walkTopDown().maxDepth(3).filter { it.isFile }.firstOrNull { f ->
            f.name.equals("payload.bin", true) || (f.name.endsWith(".zip", true) && try {
                java.io.FileInputStream(f).use { pl.luki.frankenflasher.ota.ZipLocator.findStored(it.channel, "payload.bin") != null }
            } catch (_: Exception) { false })
        }
        if (ota != null) {
            log(tr("OTA w archiwum: ${ota.relativeTo(root).path}", "OTA in the archive: ${ota.relativeTo(root).path}", "OTA в архиве: ${ota.relativeTo(root).path}"))
            OtaExtractor(this, ::log, ::setProgress).extractToDir(Uri.fromFile(ota), ota.name, d)
            File(d, "extract_ok.txt").writeText("$otaName\n")
            return
        }
        // ZIP z pakietem QFIL w srodku (np. gzip calego ..._Split_QFIL.zip)
        for (z in root.walkTopDown().maxDepth(3).filter { it.isFile && it.name.endsWith(".zip", true) }) {
            val pfd = try { android.os.ParcelFileDescriptor.open(z, android.os.ParcelFileDescriptor.MODE_READ_ONLY) } catch (_: Exception) { continue }
            val zs = try { pl.luki.frankenflasher.franken.ZipSource.openAll(pfd, z.name) } catch (_: Exception) { try { pfd.close() } catch (_: Exception) {}; continue }
            zs.use { s -> if (pl.luki.frankenflasher.franken.QfilPackage.superChunks(s) != null) { qfilToDonor(s, d, base); return } }
        }
        val top = root.listFiles().orEmpty().sortedBy { it.name }.take(15).joinToString { it.name + if (it.isDirectory) "/" else "" }
        throw java.io.IOException(tr("W archiwum nie ma pakietu, ktory Franken zna (QFIL z super, EDL OPLUS, OTA z payload.bin). Zawartosc: $top",
            "The archive has no package Franken knows (QFIL with super, OPLUS EDL, OTA with payload.bin). Contents: $top",
            "В архиве нет пакета, известного Franken (QFIL с super, EDL OPLUS, OTA с payload.bin). Содержимое: $top"))
    }

    /** Pakiet QFIL (vivo/iQOO "..._Split_QFIL") -> dawca: partycje logiczne z kawalkow super wedlug metadanych LP. */
    private fun qfilToDonor(src: pl.luki.frankenflasher.franken.PkgSource, d: File, base: Boolean) {
        if (base) throw java.io.IOException(tr("Pakiet QFIL (np. vivo/iQOO) jest obslugiwany tylko jako DAWCA - baza to firmware telefonu, ktory flashujesz (RMX8899)",
            "A QFIL package (e.g. vivo/iQOO) is supported only as the DONOR - the base is the firmware of the phone you flash (RMX8899)",
            "Пакет QFIL (напр. vivo/iQOO) поддерживается только как ДОНОР - база это прошивка прошиваемого телефона (RMX8899)"))
        setStep(tr("Pakiet QFIL -> dawca...", "QFIL package -> donor...", "Пакет QFIL -> донор..."))
        val parts = pl.luki.frankenflasher.franken.QfilPackage(::log) { a, t -> setProgress(a, t) }.convert(src, d, otaName)
        log(tr("Dawca z pakietu QFIL: ${parts.joinToString()}", "Donor from the QFIL package: ${parts.joinToString()}", "Донор из пакета QFIL: ${parts.joinToString()}"))
    }

    /** ZIP bez payload.bin i bez ukladu EDL OPLUS, ale z rawprogram*.xml (pakiet QFIL, np. vivo "..._Split_QFIL.zip"). */
    private fun isQfilZip(uri: Uri): Boolean = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
            val es = pl.luki.frankenflasher.ota.ZipLocator.entries(ch)
            es.none { it.name.substringAfterLast('/').equals("payload.bin", true) } &&
                pl.luki.frankenflasher.franken.ZipSource.kind(es) == null && pl.luki.frankenflasher.franken.ZipSource.hasRawprogram(es)
        } ?: false
    } catch (_: Exception) { false }

    private fun extractQfilZip(inUri: Uri, d: File, base: Boolean) {
        val pfd = contentResolver.openFileDescriptor(inUri, "r") ?: throw java.io.IOException(tr("Nie mozna otworzyc $otaName", "Cannot open $otaName", "Не удаётся открыть $otaName"))
        pl.luki.frankenflasher.franken.ZipSource.openAll(pfd, otaName).use { src -> qfilToDonor(src, d, base) }
    }

    /** ZIP bez payload.bin, w ktorym jest rozpakowany pakiet EDL OPLUS (IMAGES/rawprogram*.xml + META/). */
    private fun isEdlZip(uri: Uri): Boolean = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
            pl.luki.frankenflasher.ota.ZipLocator.findStored(ch, "payload.bin") == null &&
                pl.luki.frankenflasher.franken.ZipSource.kind(pl.luki.frankenflasher.ota.ZipLocator.entries(ch)) == "edl"
        } ?: false
    } catch (_: Exception) { false }

    /** Rozpakowane bazy do porownan: obecna baza Frankena, potem FrankenFlasher/Baza od najnowszej; [model] (np. RMX8899) - tylko ten telefon. */
    private fun baseCandidates(skip: File, model: String?): List<File> {
        val all = listOfNotNull(frBase) + File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/Baza")
            .listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.lastModified() }
        return all.distinctBy { it.absolutePath }.filter { it.absolutePath != skip.absolutePath && isExtracted(it) }
            .filter { model == null || it.name.contains(model, true) }
    }

    /** Partycje fizyczne pelnego OTA tego telefonu - z bazy rozpakowanej z OTA (nie z pakietu EDL/serwisowego). */
    private fun otaPartitionNames(skip: File, model: String?): Pair<File, Set<String>>? {
        for (d in baseCandidates(skip, model)) {
            if (!File(d, "extract_ok.txt").isFile || File(d, "franken_service.txt").isFile) continue
            val names = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER").flatMap { g ->
                File(d, g).listFiles { f -> f.isFile && f.name.endsWith(".img") }.orEmpty()
                    .map { it.name.removeSuffix(".img").removeSuffix("_a").removeSuffix("_b").lowercase() }
            }.toSet()
            if (names.size >= 10) return d to names
        }
        return null
    }

    /** Pakiet EDL OPLUS w ZIP -> FrankenFlasher/Baza|Dawca/<nazwa> w ukladzie Frankena (bez rozpakowywania ZIP na dysk). */
    private fun extractEdl(inUri: Uri, d: File, base: Boolean, damaged: Set<String> = emptySet()) {
        val pfd = contentResolver.openFileDescriptor(inUri, "r") ?: throw java.io.IOException(tr("Nie mozna otworzyc $otaName", "Cannot open $otaName", "Не удаётся открыть $otaName"))
        // drugi, systemowy czytnik ZIP tego samego pliku (sciezka deskryptora) - ponowienie, gdy pierwszy da zle dane
        pl.luki.frankenflasher.franken.ZipSource.open(pfd, otaName, File("/proc/self/fd/${pfd.fd}")).use { src ->
            log(tr("Pakiet EDL OPLUS w ZIP (bez payload.bin): partycje fizyczne z rawprogram*.xml, logiczne z META/super_def" +
                    (if (src.prefix.isNotEmpty()) ", folder ${src.prefix.trimEnd('/')}" else ""),
                "OPLUS EDL package in a ZIP (no payload.bin): physical partitions from rawprogram*.xml, logical from META/super_def" +
                    (if (src.prefix.isNotEmpty()) ", folder ${src.prefix.trimEnd('/')}" else ""),
                "Пакет EDL OPLUS в ZIP (без payload.bin): физические разделы из rawprogram*.xml, логические из META/super_def" +
                    (if (src.prefix.isNotEmpty()) ", папка ${src.prefix.trimEnd('/')}" else "")))
            convertEdl(src, d, base, otaName, damaged.map { it.removePrefix(src.prefix) }.toSet())
        }
    }

    /** Wspolna czesc: pakiet EDL (ZIP albo folder) -> folder bazy/dawcy; [name] - nazwa zrodla (model telefonu, extract_ok.txt). */
    private fun convertEdl(src: pl.luki.frankenflasher.franken.PkgSource, d: File, base: Boolean, name: String, skip: Set<String> = emptySet()) {
        val model = (Regex("^([A-Za-z]{2,5}\\d{3,5})").find(d.name) ?: Regex("^([A-Za-z]{2,5}\\d{3,5})").find(name))?.value
        val ref = if (base) baseCandidates(d, model).firstOrNull() else null
        val ota = if (base) otaPartitionNames(d, model) else null
        if (base) {
            log(tr("  ARB: porownanie z ", "  ARB: compared with ", "  ARB: сравнение с ") +
                (ref?.path?.removePrefix("/storage/emulated/0/") ?: tr("- (brak rozpakowanej bazy tego telefonu)", "- (no extracted base of this phone)", "- (нет распакованной базы этого телефона)")))
            log(ota?.let { tr("  partycje jak w OTA: ${it.first.name} (${it.second.size})", "  partitions as in the OTA: ${it.first.name} (${it.second.size})", "  разделы как в OTA: ${it.first.name} (${it.second.size})") }
                ?: tr("  brak bazy z OTA do porownania - do _TYLKO_EDL ida: ${pl.luki.frankenflasher.franken.ServicePackage.EDL_ONLY.joinToString()}",
                    "  no OTA base to compare - set aside in _TYLKO_EDL: ${pl.luki.frankenflasher.franken.ServicePackage.EDL_ONLY.joinToString()}",
                    "  нет базы из OTA для сравнения - в _TYLKO_EDL: ${pl.luki.frankenflasher.franken.ServicePackage.EDL_ONLY.joinToString()}"))
        }
        pl.luki.frankenflasher.franken.ServicePackage(::log, ::setStep) { a, t -> setProgress(a, t) }.convert(src, d.parentFile ?: d, ref,
            pl.luki.frankenflasher.franken.ServicePackage.Options(outDir = d, checkArb = base, asBase = base, otaNames = ota?.second,
                marker = name, kind = tr("Pakiet EDL", "EDL package", "Пакет EDL"), skip = skip))
    }

    /** Rozpakowany pakiet EDL (folder z IMAGES/META, np. po ZArchiverze) -> FrankenFlasher/Baza/<wersja>, ustawiony jako baza. */
    private fun edlFolderToBase(picked: File) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        fun looks(f: File) = pl.luki.frankenflasher.franken.ServicePackage.looksLike(f)
        // po rozpakowaniu ZIP czesto jest jeszcze jeden folder posrodku - wtedy wchodzimy do niego sami
        val root = if (looks(picked)) picked else picked.listFiles { f -> f.isDirectory }?.singleOrNull { looks(it) }
        if (root == null) {
            log(tr("${picked.path}: to nie jest pakiet EDL OPLUS - wybierz folder z IMAGES i META (tam, gdzie version_info.txt)",
                "${picked.path}: not an OPLUS EDL package - pick the folder with IMAGES and META (where version_info.txt is)",
                "${picked.path}: это не пакет EDL OPLUS - выберите папку с IMAGES и META (где version_info.txt)"))
            return
        }
        busy = true
        exec.execute {
            try {
                val vi = File(root, "version_info.txt").takeIf { it.isFile }?.readText()
                val ver = vi?.let { Regex("\"version_name\"\\s*:\\s*\"([^\"]*)\"").find(it)?.groupValues?.get(1) } ?: root.name
                val name = ver.replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
                val d = File(File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/Baza"), name)
                val rc = root.canonicalPath; val dc = d.canonicalPath
                if (rc == dc || rc.startsWith(dc + File.separator)) throw java.io.IOException(tr(
                    "Rozpakowany pakiet lezy w FrankenFlasher/Baza/$name, ktory zostalby nadpisany - przenies go gdzie indziej (np. do Download)",
                    "The extracted package is inside FrankenFlasher/Baza/$name, which would be overwritten - move it elsewhere (e.g. Download)",
                    "Распакованный пакет лежит в FrankenFlasher/Baza/$name, которая будет перезаписана - перенесите его (напр. в Download)"))
                if (isExtracted(d) && File(d, "extract_ok.txt").takeIf { it.isFile }?.readText()?.trim() == name) {
                    log(tr("Baza: $name juz przygotowana - pomijam", "Base: $name already prepared - skipping", "База: $name уже подготовлена - пропускаю"))
                } else {
                    log(tr("Pakiet EDL (folder) ${root.path.removePrefix("/storage/emulated/0/")} -> FrankenFlasher/Baza/$name",
                        "EDL package (folder) ${root.path.removePrefix("/storage/emulated/0/")} -> FrankenFlasher/Baza/$name",
                        "Пакет EDL (папка) ${root.path.removePrefix("/storage/emulated/0/")} -> FrankenFlasher/Baza/$name"))
                    setStep(tr("Pakiet EDL -> baza...", "EDL package -> base...", "Пакет EDL -> база..."))
                    val t0 = System.currentTimeMillis()
                    pl.luki.frankenflasher.franken.FolderSource(root).use { convertEdl(it, d, true, name) }
                    log(tr("Gotowe w ${(System.currentTimeMillis() - t0) / 1000} s", "Done in ${(System.currentTimeMillis() - t0) / 1000} s", "Готово за ${(System.currentTimeMillis() - t0) / 1000} с"))
                }
                val fw = dirFirmware(d)
                firmware = fw.takeIf { f -> f.groups.values.any { it.isNotEmpty() } }
                runOnUiThread { fwSummary.text = fw.summary() }
                prefs.edit().putString("lastExtract", d.path).putString("lastExtractOta", name).apply()
                superFolder = d
                runOnUiThread {
                    frBase = d; frBaseView.text = d.path.removePrefix("/storage/emulated/0/")
                    frResult = null
                    saveFranken(null)
                }
                log(tr("Franken: BAZA = FrankenFlasher/Baza/$name\n", "Franken: BASE = FrankenFlasher/Baza/$name\n", "Franken: БАЗА = FrankenFlasher/Baza/$name\n") + fw.summary())
                setStep(tr("Gotowe (baza: $name)", "Done (base: $name)", "Готово (база: $name)"))
            } catch (e: Exception) {
                log(tr("Pakiet EDL: blad ${e.message ?: e}", "EDL package: error ${e.message ?: e}", "Пакет EDL: ошибка ${e.message ?: e}"))
                setStep(tr("BLAD", "ERROR", "ОШИБКА"))
            } finally { busy = false; setProgress(0, 0) }
        }
    }

    // ---------------- Wyszukiwanie / pobieranie OTA ----------------

    private fun pickOtaRegion() {
        val regs = pl.luki.frankenflasher.ota.OplusOta.REGIONS
        val names = mapOf("CN" to tr("Chiny", "China", "Китай"), "EU" to tr("Europa (EEA)", "Europe (EEA)", "Европа (EEA)"), "IN" to tr("Indie", "India", "Индия"),
            "GL" to "Global", "SG" to "Singapur / Global", "RU" to tr("Rosja", "Russia", "Россия"), "TR" to tr("Turcja", "Turkey", "Турция"),
            "TH" to "Tajlandia", "ID" to "Indonezja", "TW" to "Tajwan", "MY" to "Malezja", "VN" to "Wietnam",
            "CN_CMCC" to tr("Chiny (China Mobile)", "China (China Mobile)", "Китай (China Mobile)"), "SA" to tr("Arabia Saudyjska", "Saudi Arabia", "Саудовская Аравия"),
            "MEA" to tr("Bliski Wschod i Afryka", "Middle East & Africa", "Ближний Восток и Африка"), "PH" to tr("Filipiny", "Philippines", "Филиппины"),
            "ROE" to tr("Europa (poza EEA)", "Europe (non-EEA)", "Европа (вне EEA)"), "LA" to tr("Ameryka Lacinska", "Latin America", "Латинская Америка"),
            "BR" to tr("Brazylia", "Brazil", "Бразилия"))
        searchableSingle(tr("Region OTA", "OTA region", "Регион OTA"), regs.map { "${it.id}  ·  ${names[it.id] ?: it.id}" }) { i ->
            prefs.edit().putString("dlRegion", regs[i].id).apply()
            otaRegionBtn.text = tr("Region: ", "Region: ", "Регион: ") + regs[i].id
        }
    }

    private fun searchOta() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val input = otaModelEdit.text.toString().trim()
        if (input.isEmpty()) { log(tr("Wpisz model, np. RMX8899", "Enter a model, e.g. RMX8899", "Введите модель, напр. RMX8899")); return }
        val region = prefs.getString("dlRegion", "CN")!!
        val taste = prefs.getBoolean("dlTaste", false)
        prefs.edit().putString("dlModel", input).apply()
        busy = true
        exec.execute {
            try {
                // wszystkie serie (A, C, F, H, J...) naraz - serwer podaje najnowsza wersje tylko w obrebie serii
                setStep(tr("Szukanie OTA (wszystkie serie)...", "Searching OTA (all series)...", "Поиск OTA (все серии)..."))
                val hits = try {
                    pl.luki.frankenflasher.ota.OtaSearch(::log).latest(input, region, taste) { d, t -> setProgress(d.toLong(), t.toLong()) }
                } finally { setProgress(0, 0) }
                if (hits.isEmpty()) {
                    val r = pl.luki.frankenflasher.ota.OplusOta { }.query(input, region, null, taste)
                    otaRes = r; otaRequery = null
                    val txt = otaText(r)
                    runOnUiThread { otaFound.text = txt }
                    log("OTA: " + txt.replace('\n', ' ').take(400))
                    setStep(tr("Nie znaleziono OTA", "No OTA found", "OTA не найдена")); return@execute
                }
                archiveResults(input, hits.map { Triple(it.region, it.taste, it.r) })
                val best = hits.first()
                otaRes = best.r
                otaRequery = seriesRequery(input.substringBefore('_'), best.r.otaVersion, best.region, best.taste)
                    ?: { pl.luki.frankenflasher.ota.OplusOta { }.query(input, region, null, best.taste) }
                val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                hits.forEach { h ->
                    log("OTA: [${h.region}${if (h.taste) " beta" else ""}] ${h.r.versionName ?: h.r.otaVersion}  ·  " + tr("seria ", "series ", "серия ") + (h.series ?: "?") +
                        "  ·  ${h.r.published?.let { df.format(java.util.Date(it)) } ?: "?"}  ·  ${"%.2f".format((h.r.best()?.size ?: 0L) / 1073741824.0)} GB" +
                        (if (h.source != "OPlus") "  ·  ${h.source}" else ""))
                }
                val others = hits.drop(1).joinToString("\n") { "· ${it.r.versionName ?: it.r.otaVersion}${if (it.taste) " beta" else ""}" }
                val txt = otaText(best.r, best.region + if (best.taste) " beta" else "") +
                    (if (others.isNotEmpty()) "\n" + tr("Inne serie:", "Other series:", "Другие серии:") + "\n" + others else "")
                runOnUiThread { otaFound.text = txt }
                best.r.best()?.let { log(tr("Adres: ${it.url}", "URL: ${it.url}", "URL: ${it.url}")) }
                best.r.changelog?.let { log(tr("Lista zmian: $it", "Changelog: $it", "Список изменений: $it")) }
                setStep(tr("Najnowsze: ${best.r.versionName ?: best.r.otaVersion} - Pobierz", "Newest: ${best.r.versionName ?: best.r.otaVersion} - Download", "Новейшая: ${best.r.versionName ?: best.r.otaVersion} - «Скачать»"))
            } catch (e: Exception) {
                log(tr("BLAD wyszukiwania OTA: ${e.message ?: e}", "OTA search ERROR: ${e.message ?: e}", "ОШИБКА поиска OTA: ${e.message ?: e}")); setStep(tr("BLAD wyszukiwania", "Search ERROR", "ОШИБКА поиска"))
            } finally { busy = false }
        }
    }

    /** Pakiet EDL realme (serwis, z firmware) do wersji z wyniku Szukaj - po znalezieniu wczytany jak link. */
    private fun searchRealmeEdl() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val r = otaRes
        val ver = r?.versionName; val ota = r?.otaVersion
        if (r == null || ver == null || ota == null || !ver.startsWith("RMX")) {
            log(tr("Najpierw Szukaj (albo wybierz z historii) wersje realme RMX... - pakiet EDL szukam do jej wersji i daty kompilacji",
                "First Search (or pick from history) a realme RMX... version - the EDL package is searched for its version and build date",
                "Сначала найдите (или выберите из истории) версию realme RMX... - пакет EDL ищется по её версии и дате сборки")); return
        }
        val region = otaFound.text.toString().let { Regex("""^\[([A-Z_]+)""").find(it)?.groupValues?.get(1) } ?: prefs.getString("dlRegion", "CN")!!
        busy = true; dlCancel = false
        exec.execute {
            var link: String? = null
            try {
                setStep(tr("Szukanie pakietu EDL realme...", "Searching realme EDL package...", "Поиск пакета EDL realme..."))
                log(tr("EDL: $ver ($ota, region $region) - sprawdzam nazwy plikow na serwerze realme (do 12000 zapytan HEAD, Przerwij zatrzymuje)",
                    "EDL: $ver ($ota, region $region) - checking file names on the realme server (up to 12000 HEAD requests, Stop cancels)",
                    "EDL: $ver ($ota, регион $region) - проверяю имена файлов на сервере realme (до 12000 запросов HEAD, «Стоп» прерывает)"))
                val t0 = System.currentTimeMillis()
                link = pl.luki.frankenflasher.ota.OtaSearch(::log).realmeEdl(ver, ota, region, { dlCancel }, ::setProgress)
                val s = (System.currentTimeMillis() - t0) / 1000
                when {
                    link != null -> { log(tr("EDL: znaleziono w $s s: $link", "EDL: found in $s s: $link", "EDL: найдено за $s с: $link")); setStep(tr("Pakiet EDL znaleziony - wczytuje link", "EDL package found - loading link", "Пакет EDL найден - загружаю ссылку")) }
                    dlCancel -> { log(tr("EDL: przerwano", "EDL: stopped", "EDL: прервано")); setStep(tr("Przerwano", "Stopped", "Прервано")) }
                    else -> { log(tr("EDL: brak pakietu dla $ver na serwerze realme ($s s) - nie kazda wersja ma pakiet serwisowy", "EDL: no package for $ver on the realme server ($s s) - not every version has a service package", "EDL: нет пакета для $ver на сервере realme ($s с) - не у каждой версии есть сервисный пакет")); setStep(tr("Nie znaleziono pakietu EDL", "No EDL package found", "Пакет EDL не найден")) }
                }
            } catch (e: Exception) {
                log(tr("BLAD EDL: ${e.message ?: e}", "EDL ERROR: ${e.message ?: e}", "ОШИБКА EDL: ${e.message ?: e}")); setStep(tr("BLAD EDL", "EDL ERROR", "ОШИБКА EDL"))
            } finally { busy = false }
            link?.let { l -> runOnUiThread { otaLinkEdit.setText(l); loadOtaLink() } }
        }
    }

    private fun otaText(r: pl.luki.frankenflasher.ota.OplusOta.Result, region: String? = null): String {
        val best = r.best() ?: return tr("Brak wyniku (kod ${r.code}${r.err?.let { ": $it" } ?: ""}). Sprawdz model i region - np. modele EU maja sufiks EEA.",
            "No result (code ${r.code}${r.err?.let { ": $it" } ?: ""}). Check model and region - e.g. EU models use the EEA suffix.",
            "Нет результата (код ${r.code}${r.err?.let { ": $it" } ?: ""}). Проверьте модель и регион - напр. модели для ЕС используют суффикс EEA.")
        return buildString {
            region?.let { append("[$it] ") }
            append(r.versionName ?: r.otaVersion ?: "?").append('\n')
            r.otaVersion?.let { append(it).append('\n') }
            append("Android ${r.android ?: "?"} · ${r.os ?: ""}").append('\n')
            r.patch?.let { append(tr("Poprawki: ", "Patch: ", "Патч: ")).append(it).append('\n') }
            r.published?.let { append(tr("Wydano: ", "Published: ", "Опубликовано: ")).append(java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date(it))).append('\n') }
            append(tr("Rozmiar: ", "Size: ", "Размер: ")).append("%.2f GB".format(best.size / 1073741824.0))
            if (best.md5 != null) append(" · MD5")
        }
    }

    /** Zapytanie o serie wersji (np. RMX8899_11.C) w regionie - zwraca najnowsza wersje tej serii. */
    private fun seriesRequery(model: String, otaVersion: String?, region: String, taste: Boolean): (() -> pl.luki.frankenflasher.ota.OplusOta.Result?)? {
        val series = otaVersion?.let { Regex("""^(.+?_11\.[A-Z])""").find(it)?.groupValues?.get(1) } ?: return null
        // wynik z katalogu danielspringer (DS-...) - ponownie rozwijany jest jego adres downloadCheck, nie zapytanie OPlus
        val reg = region.split('/').firstOrNull { it.isNotEmpty() && !it.startsWith("DS-") } ?: return null
        return { pl.luki.frankenflasher.ota.OplusOta { }.query(series, reg, null, taste) }
    }

    private fun otaArchive(): pl.luki.frankenflasher.ota.OtaArchive {
        val ext = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/ota_archive.json")
        return pl.luki.frankenflasher.ota.OtaArchive(if (hasAllFiles()) ext else File(filesDir, "ota_archive.json"))
    }

    private fun archiveResults(model: String, res: List<Triple<String, Boolean, pl.luki.frankenflasher.ota.OplusOta.Result>>) {
        try {
            val n = otaArchive().add(model, res.filter { it.third.best() != null })
            if (n > 0) log(tr("Archiwum: dopisano $n nowych wersji", "Archive: added $n new versions", "Архив: добавлено новых версий: $n"))
        } catch (e: Exception) { log(tr("Archiwum: ${e.message}", "Archive: ${e.message}", "Архив: ${e.message}")) }
    }

    private fun showOtaArchive() {
        val model = otaModelEdit.text.toString().trim()
        exec.execute {
            val list = otaArchive().forModel(model)
            if (list.isEmpty()) {
                log(tr("Archiwum puste dla ${model.ifEmpty { "wszystkich modeli" }} - kazde Szukaj dopisuje znalezione wersje",
                    "Archive empty for ${model.ifEmpty { "all models" }} - every Search adds found versions",
                    "Архив пуст для ${model.ifEmpty { "всех моделей" }} - каждый поиск добавляет найденные версии")); return@execute
            }
            val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
            val labels = list.map { e ->
                "${e.versionName}${if (e.taste) " beta" else ""}  ·  ${e.region}  ·  ${e.published?.let { df.format(java.util.Date(it)) } ?: "?"}  ·  ${"%.1f".format(e.size / 1073741824.0)} GB" +
                    (if (model.isEmpty()) "  ·  ${e.model}" else "")
            }
            runOnUiThread {
                searchableSingle(tr("Historia wersji ${model.ifEmpty { "" }} (${list.size})", "Version history ${model.ifEmpty { "" }} (${list.size})", "История версий ${model.ifEmpty { "" }} (${list.size})"), labels) { i ->
                    val e = list[i]
                    otaRes = e.toResult()
                    otaRequery = seriesRequery(e.model, e.otaVersion, e.region, e.taste)
                    otaFound.text = otaText(otaRes!!, e.region + if (e.taste) " beta" else "") +
                        tr("\nZ archiwum (znalezione ${df.format(java.util.Date(e.found))})", "\nFrom archive (found ${df.format(java.util.Date(e.found))})", "\nИз архива (найдено ${df.format(java.util.Date(e.found))})")
                    log(tr("Wybrano z archiwum: ${labels[i]} - nacisnij Pobierz (stary adres moze wygasnac - wtedy Szukaj)",
                        "Selected from archive: ${labels[i]} - tap Download (old URL may expire - then Search)",
                        "Выбрано из архива: ${labels[i]} - нажмите «Скачать» (старый URL может устареть - тогда «Искать»)"))
                }
            }
        }
    }

    /** Wszystkie regiony x (stabilne, beta) - serwer podaje tylko najnowsza wersje, wiec to sa wszystkie aktualnie dostepne pelne OTA. */
    private fun searchAllOta() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val input = otaModelEdit.text.toString().trim()
        if (input.isEmpty()) { log(tr("Wpisz model, np. RMX8899", "Enter a model, e.g. RMX8899", "Введите модель, напр. RMX8899")); return }
        prefs.edit().putString("dlModel", input).apply()
        busy = true
        exec.execute {
            try {
                // najpierw serie w regionie domowym (ktore litery istnieja), potem tylko one w pozostalych regionach,
                // stabilne i beta; do tego katalog danielspringer - zamiast wszystkich serii wszedzie
                val base = input.substringBefore('_')
                val home = prefs.getString("dlRegion", "CN")!!
                setStep(tr("Szukanie we wszystkich regionach...", "Searching all regions...", "Поиск во всех регионах..."))
                val found = try {
                    pl.luki.frankenflasher.ota.OtaSearch(::log).allRegions(input, home) { d, t -> setProgress(d.toLong(), t.toLong()) }
                        .map { Triple(it.region, it.taste, it.r as pl.luki.frankenflasher.ota.OplusOta.Result?) }
                } finally { setProgress(0, 0) }
                archiveResults(base, found.mapNotNull { (rg, t, r) -> r?.let { Triple(rg, t, it) } })
                // ten sam pakiet (adres) w kilku regionach pokazany raz
                // ten sam pakiet (MD5 albo wersja) z kilku regionow/serii - raz, z lista regionow
                // (adresy downloadCheck maja wspolny poczatek, wiec nie nadaja sie do porownania)
                val groups = found.filter { it.third?.best() != null }.groupBy { (_, taste, r) ->
                    r!!.best()!!.md5?.lowercase() ?: ((r.otaVersion ?: r.versionName ?: "") + taste)
                }
                val hits = groups.values.map { g ->
                    Triple(g.map { it.first }.distinct().joinToString("/"), g.first().second, g.first().third)
                }.sortedWith { a, b ->
                    var d = pl.luki.frankenflasher.ota.OtaSearch.compareVersion(b.third!!.versionName, a.third!!.versionName)
                    if (d == 0) d = (b.third!!.published ?: 0L).compareTo(a.third!!.published ?: 0L)
                    d
                }
                if (hits.isEmpty()) {
                    log(tr("Nie znaleziono OTA dla $input w zadnym regionie", "No OTA for $input in any region", "Нет OTA для $input ни в одном регионе")); setStep(tr("Nie znaleziono OTA", "No OTA found", "OTA не найдена")); return@execute
                }
                val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                val labels = hits.map { (reg, taste, r) ->
                    "$reg${if (taste) " beta" else ""}  ·  ${r!!.versionName ?: r.otaVersion}  ·  ${r.published?.let { df.format(java.util.Date(it)) } ?: "?"}  ·  ${"%.1f".format(r.best()!!.size / 1073741824.0)} GB"
                }
                labels.forEach { log("OTA: $it") }
                setStep(tr("Znaleziono ${hits.size} wersji", "Found ${hits.size} versions", "Найдено версий: ${hits.size}"))
                runOnUiThread {
                    searchableSingle(tr("Wersje $input (${hits.size}) - wybierz do pobrania", "$input versions (${hits.size}) - pick to download", "$input: версии (${hits.size}) - выберите для скачивания"), labels) { i ->
                        val (reg, taste, r) = hits[i]
                        otaRes = r
                        otaRequery = seriesRequery(base, r!!.otaVersion, reg, taste)
                        otaFound.text = otaText(r!!, reg + if (taste) " beta" else "")
                        log(tr("Wybrano: ${labels[i]} - nacisnij Pobierz", "Selected: ${labels[i]} - tap Download", "Выбрано: ${labels[i]} - нажмите «Скачать»"))
                    }
                }
            } catch (e: Exception) {
                log(tr("BLAD wyszukiwania OTA: ${e.message ?: e}", "OTA search ERROR: ${e.message ?: e}", "ОШИБКА поиска OTA: ${e.message ?: e}")); setStep(tr("BLAD wyszukiwania", "Search ERROR", "ОШИБКА поиска"))
            } finally { busy = false }
        }
    }

    private fun pasteOtaLink() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (t.isNullOrBlank()) { log(tr("Schowek jest pusty", "Clipboard is empty", "Буфер обмена пуст")); return }
        otaLinkEdit.setText(pl.luki.frankenflasher.ota.OtaLink.extract(t) ?: t.trim())
        loadOtaLink()
    }

    /** Niedokonczone pobierania (pliki .part w FrankenFlasher/OTA) - wybor i usuniecie. */
    private fun deletePartialDownloads() {
        if (busy) { log(tr("Trwa operacja - najpierw Przerwij pobieranie i poczekaj, az sie zatrzyma", "An operation is running - Stop the download first and wait until it stops", "Выполняется операция - сначала остановите загрузку и дождитесь остановки")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        val dir = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/OTA")
        val parts = dir.listFiles { f -> f.isFile && f.name.endsWith(".part") }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (parts.isEmpty()) { log(tr("Brak niedokonczonych pobieran w FrankenFlasher/OTA", "No unfinished downloads in FrankenFlasher/OTA", "Нет незавершённых загрузок в FrankenFlasher/OTA")); return }
        fun sz(b: Long) = if (b >= (1L shl 30)) "%.2f GB".format(b / 1073741824.0) else "${b / (1 shl 20)} MB"
        val labels = parts.map { f ->
            val got = pl.luki.frankenflasher.ota.FastDownload.downloadedBytes(f)
            f.name.removeSuffix(".part") + "  ·  " + (if (got != f.length()) tr("pobrano ${sz(got)} z ${sz(f.length())}", "${sz(got)} of ${sz(f.length())}", "${sz(got)} из ${sz(f.length())}") else sz(got))
        }
        val checked = BooleanArray(parts.size) { true }
        searchableMulti(tr("Usun niedokonczone (${parts.size})", "Delete unfinished (${parts.size})", "Удалить незавершённые (${parts.size})"), labels, checked, {
            val sel = parts.filterIndexed { i, _ -> checked[i] }
            if (sel.isEmpty()) { log(tr("Nic nie zaznaczono", "Nothing selected", "Ничего не выбрано")); return@searchableMulti }
            if (busy) { log(tr("Trwa inna operacja", "Another operation is running", "Выполняется другая операция")); return@searchableMulti }
            var freed = 0L; var n = 0
            for (f in sel) { val len = pl.luki.frankenflasher.ota.FastDownload.downloadedBytes(f); if (f.delete()) { pl.luki.frankenflasher.ota.FastDownload.mapFile(f).delete(); freed += len; n++ } else log(tr("Nie mozna usunac ${f.name}", "Cannot delete ${f.name}", "Не удаётся удалить ${f.name}")) }
            log(tr("Usunieto $n niedokonczonych pobieran, zwolniono ${freed / (1 shl 20)} MB", "Deleted $n unfinished downloads, freed ${freed / (1 shl 20)} MB", "Удалено незавершённых загрузок: $n, освобождено ${freed / (1 shl 20)} МБ"))
            setStep(tr("Usunieto niedokonczone pobierania", "Unfinished downloads deleted", "Незавершённые загрузки удалены"))
        })
    }

    /** Link do OTA -> otaRes, wiec dzialaja zwykle Pobierz i Pobierz wybrane partycje. */
    private fun loadOtaLink() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val text = otaLinkEdit.text.toString()
        if (pl.luki.frankenflasher.ota.OtaLink.extract(text) == null) { log(tr("Wklej link http(s) do OTA", "Paste an http(s) OTA link", "Вставьте ссылку OTA http(s)")); return }
        prefs.edit().putString("dlLink", text.trim()).apply()
        otaLinkEdit.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(otaLinkEdit.windowToken, 0)
        busy = true
        exec.execute {
            try {
                setStep(tr("Wczytywanie linku...", "Loading link...", "Загрузка ссылки..."))
                val l = pl.luki.frankenflasher.ota.OtaLink.load(text, ::log)
                otaRes = l.result
                otaRequery = null
                val txt = otaText(l.result, "link") + l.warnings.joinToString("") { "\n" + tr("Uwaga: ", "Note: ", "Примечание: ") + it }
                runOnUiThread { otaLinkFound.text = txt; otaFound.text = txt }
                val lhost = try { java.net.URL(l.result.best()!!.url).host } catch (_: Exception) { "?" }
                log(tr("Link: ${l.result.versionName} (${l.result.best()!!.size / (1 shl 20)} MB, $lhost)", "Link: ${l.result.versionName} (${l.result.best()!!.size / (1 shl 20)} MB, $lhost)", "Ссылка: ${l.result.versionName} (${l.result.best()!!.size / (1 shl 20)} МБ, $lhost)"))
                l.expires?.takeIf { it > System.currentTimeMillis() }?.let { log(tr("Link ", "Link ", "Ссылка ") + pl.luki.frankenflasher.ota.LinkExpiry.describe(it)) }
                // niedokonczone pobieranie tego pliku - Pobierz je dokonczy (nie usuwac)
                run {
                    val pkg = l.result.best()!!
                    val nm = (l.result.versionName ?: l.result.otaVersion ?: "ota").replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
                    val part = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/OTA/$nm.zip.part")
                    if (part.isFile && pkg.size > 0) {
                        val have = pl.luki.frankenflasher.ota.FastDownload.downloadedBytes(part, pkg.size)
                        log(tr("Niedokonczone pobieranie tego pliku: ${have / (1 shl 20)} z ${pkg.size / (1 shl 20)} MB - Pobierz dociagnie tylko brakujace kawalki",
                            "Unfinished download of this file: ${have / (1 shl 20)} of ${pkg.size / (1 shl 20)} MB - Download fetches only the missing chunks",
                            "Незавершённая загрузка этого файла: ${have / (1 shl 20)} из ${pkg.size / (1 shl 20)} МБ - «Скачать» докачает только недостающие части"))
                    }
                }
                l.warnings.forEach { log(tr("Uwaga: ", "Note: ", "Примечание: ") + it) }
                setStep(tr("Link wczytany - Pobierz cale OTA albo Wybrane partycje", "Link loaded - Download full OTA or Selected partitions", "Ссылка загружена - «Скачать полную OTA» или «Выбранные разделы»"))
            } catch (e: Exception) {
                log(tr("BLAD linku: ${e.message ?: e}", "Link ERROR: ${e.message ?: e}", "ОШИБКА ссылки: ${e.message ?: e}")); setStep(tr("BLAD linku", "Link ERROR", "ОШИБКА ссылки"))
                runOnUiThread { otaLinkFound.text = tr("Blad: ", "Error: ", "Ошибка: ") + (e.message ?: e.toString()) }
            } finally { busy = false }
        }
    }

    /** Wybrane partycje prosto z serwera (HTTP Range na payload.bin w ZIP) - bez pobierania calego OTA. */
    private fun remotePartitions() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val r = otaRes; val pkg = r?.best()
        if (pkg == null) { log(tr("Najpierw Szukaj, wybierz wersje z historii albo Wczytaj link", "Search, pick a version from history or Load link first", "Сначала выполните поиск, выберите версию из истории или загрузите ссылку")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        busy = true
        exec.execute {
            var ok = false
            try {
                setStep(tr("Czytanie listy partycji z serwera...", "Reading partition list from server...", "Чтение списка разделов с сервера..."))
                val url = pl.luki.frankenflasher.ota.OplusOta(::log).resolve(pkg.url)
                val ex = OtaExtractor(this, ::log, ::setProgress)
                val (ch, info) = ex.remoteInfo(url)
                val parts = info.parts.sortedBy { it.name }
                log(tr("Serwer: ${parts.size} partycji (odczytano ${ch.bytesRead / 1024} KB)", "Server: ${parts.size} partitions (read ${ch.bytesRead / 1024} KB)", "Сервер: разделов ${parts.size} (прочитано ${ch.bytesRead / 1024} КБ)"))
                val labels = parts.map { p ->
                    "${p.name}  ·  ${pl.luki.frankenflasher.ota.Classifier.folder(p.name, info.dynamic)}  ·  " +
                        (if (p.size >= (1L shl 20)) "${p.size / (1 shl 20)} MB" else "${p.size / 1024} KB")
                }
                val checked = BooleanArray(parts.size)
                ok = true
                runOnUiThread {
                    busy = false
                    searchableMulti(tr("Partycje do pobrania (${parts.size})", "Partitions to download (${parts.size})", "Разделы для скачивания (${parts.size})"), labels, checked, {
                        val sel = parts.filterIndexed { i, _ -> checked[i] }
                        if (sel.isEmpty()) { log(tr("Nic nie zaznaczono", "Nothing selected", "Ничего не выбрано")); ch.close(); return@searchableMulti }
                        if (busy) { log(tr("Trwa inna operacja", "Another operation is running", "Выполняется другая операция")); ch.close(); return@searchableMulti }
                        busy = true
                        exec.execute {
                            try {
                                val name = (r.versionName ?: r.otaVersion ?: "ota").replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
                                val dir = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/Partycje/$name")
                                val total = sel.sumOf { it.size }
                                log(tr("Pobieranie ${sel.size} partycji (${total / (1 shl 20)} MB po rozpakowaniu) -> FrankenFlasher/Partycje/$name",
                                    "Downloading ${sel.size} partitions (${total / (1 shl 20)} MB unpacked) -> FrankenFlasher/Partycje/$name",
                                    "Скачивание разделов: ${sel.size} (${total / (1 shl 20)} МБ в распакованном виде) -> FrankenFlasher/Partycje/$name"))
                                setStep(tr("Pobieranie partycji...", "Downloading partitions...", "Скачивание разделов..."))
                                val t0 = System.currentTimeMillis()
                                ex.extractRemote(ch, name, dir, sel.map { it.name }.toSet())
                                log(tr("Gotowe w ${(System.currentTimeMillis() - t0) / 1000} s, pobrano z sieci ${ch.bytesRead / (1 shl 20)} MB (zamiast ${pkg.size / (1 shl 20)} MB calego OTA)",
                                    "Done in ${(System.currentTimeMillis() - t0) / 1000} s, downloaded ${ch.bytesRead / (1 shl 20)} MB (instead of ${pkg.size / (1 shl 20)} MB full OTA)",
                                    "Готово за ${(System.currentTimeMillis() - t0) / 1000} с, скачано ${ch.bytesRead / (1 shl 20)} МБ (вместо ${pkg.size / (1 shl 20)} МБ полной OTA)"))
                                setStep(tr("Partycje pobrane: FrankenFlasher/Partycje/$name", "Partitions downloaded: FrankenFlasher/Partycje/$name", "Разделы скачаны: FrankenFlasher/Partycje/$name"))
                            } catch (e: Exception) {
                                log(tr("BLAD pobierania partycji: ${e.message ?: e}", "Partition download ERROR: ${e.message ?: e}", "ОШИБКА скачивания разделов: ${e.message ?: e}")); setStep(tr("BLAD pobierania partycji", "Partition download ERROR", "ОШИБКА скачивания разделов"))
                            } finally { try { ch.close() } catch (_: Exception) {}; busy = false; setProgress(0, 0) }
                        }
                    })
                }
            } catch (e: Exception) {
                log(tr("BLAD odczytu OTA z serwera: ${e.message ?: e} (stary adres z archiwum? - Szukaj ponownie)", "Server OTA read ERROR: ${e.message ?: e} (old archive URL? - Search again)", "ОШИБКА чтения OTA с сервера: ${e.message ?: e} (старый URL из архива? - выполните поиск заново)"))
                setStep(tr("BLAD odczytu z serwera", "Server read ERROR", "ОШИБКА чтения с сервера"))
            } finally { if (!ok) busy = false }
        }
    }

    private fun downloadOta() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val r = otaRes; val pkg = r?.best()
        if (pkg == null) { log(tr("Najpierw Szukaj albo Wczytaj link", "Search or Load link first", "Сначала выполните поиск или загрузите ссылку")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        val name = (r.versionName ?: r.otaVersion ?: "ota").replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(80)
        val out = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/OTA/$name.zip")
        val free = android.os.Environment.getExternalStorageDirectory().usableSpace
        if (!out.isFile && free < pkg.size - pl.luki.frankenflasher.ota.FastDownload.downloadedBytes(File(out.path + ".part"), pkg.size) + (512L shl 20)) {
            log(tr("Za malo miejsca: potrzeba ${pkg.size / (1 shl 30)} GB, wolne ${free / (1 shl 30)} GB", "Not enough space: need ${pkg.size / (1 shl 30)} GB, free ${free / (1 shl 30)} GB", "Недостаточно места: нужно ${pkg.size / (1 shl 30)} ГБ, свободно ${free / (1 shl 30)} ГБ")); return
        }
        busy = true; dlCancel = false
        exec.execute {
            try {
                if (out.isFile && out.length() == pkg.size) log(tr("Juz pobrane: FrankenFlasher/OTA/${out.name}", "Already downloaded: FrankenFlasher/OTA/${out.name}", "Уже скачано: FrankenFlasher/OTA/${out.name}"))
                else {
                    setStep(tr("Pobieranie $name...", "Downloading $name...", "Скачивание $name..."))
                    log(tr("Pobieranie -> FrankenFlasher/OTA/${out.name} (${pkg.size / (1 shl 20)} MB)", "Downloading -> FrankenFlasher/OTA/${out.name} (${pkg.size / (1 shl 20)} MB)", "Скачивание -> FrankenFlasher/OTA/${out.name} (${pkg.size / (1 shl 20)} МБ)"))
                    val t0 = System.currentTimeMillis()
                    pl.luki.frankenflasher.ota.OplusOta(::log).download(pkg, out, { dlCancel }, ::setProgress, otaRequery)
                    val s = (System.currentTimeMillis() - t0) / 1000
                    log(tr("Pobrano w ${s / 60} min ${s % 60} s", "Downloaded in ${s / 60} min ${s % 60} s", "Скачано за ${s / 60} мин ${s % 60} с"))
                }
                otaUri = Uri.fromFile(out); otaName = out.name
                prefs.edit().putString("otaUri", otaUri.toString()).putString("otaName", otaName).apply()
                updateOtaView()
                log(tr("OTA ustawione: ${out.name} - teraz Rozpakuj jako BAZA albo DAWCA", "OTA set: ${out.name} - now Extract as BASE or DONOR", "OTA выбрана: ${out.name} - теперь распакуйте как БАЗУ или ДОНОРА"))
                setStep(tr("Pobrano - Rozpakuj jako BAZA/DAWCA", "Downloaded - Extract as BASE/DONOR", "Скачано - распакуйте как БАЗУ/ДОНОРА"))
            } catch (e: InterruptedException) {
                log(e.message ?: "stop"); setStep(tr("Pobieranie przerwane", "Download stopped", "Загрузка остановлена"))
            } catch (e: Exception) {
                log(tr("BLAD pobierania: ${e.message ?: e} - Pobierz wznowi od miejsca przerwania (po bledzie adresu: najpierw Szukaj)",
                    "Download ERROR: ${e.message ?: e} - Download resumes where it stopped (after a URL error: Search first)",
                    "ОШИБКА загрузки: ${e.message ?: e} - «Скачать» продолжит с места остановки (после ошибки URL: сначала «Искать»)"))
                setStep(tr("BLAD pobierania", "Download ERROR", "ОШИБКА загрузки"))
                try { offerPartial(out, pkg.size) } catch (_: Exception) {}
            } finally { busy = false; setProgress(0, 0) }
        }
    }

    /** Wersja pakietu EDL z version_info.txt (version_name) albo null. */
    private fun edlVersionName(uri: Uri): String? = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
            val es = pl.luki.frankenflasher.ota.ZipLocator.entries(ch)
            if (pl.luki.frankenflasher.franken.ZipSource.kind(es) != "edl") null
            else {
                val pre = pl.luki.frankenflasher.franken.ZipSource.prefixOf(es) ?: ""
                pl.luki.frankenflasher.ota.ZipLocator.readEntry(ch) { it.replace('\\', '/').equals(pre + "version_info.txt", true) }?.second
                    ?.let { Regex("\"version_name\"\\s*:\\s*\"([^\"]+)\"").find(String(it))?.groupValues?.get(1) }
            }
        }
    } catch (_: Exception) { null }

    /** Baza, dla ktorej wybierane jest odniesienie ARB (folder / ZIP z wyborem pliku). */
    private var arbTarget: File? = null

    private fun asideCount(d: File) = File(d, "_POMINIETE_ARB").walkTopDown().count { it.isFile && it.name.endsWith(".img") }

    /** Folder z podpisanymi obrazami firmware (baza, dawca, pobrane partycje). */
    private fun hasSigned(d: File) = d.walkTopDown().maxDepth(3).any {
        it.isFile && it.name.substringBeforeLast('.').removeSuffix("_a").lowercase() in setOf("xbl_config", "xbl", "tz", "abl", "hyp")
    }

    /** Narzedzia -> ARB: ktora baza (ma odlozone obrazy), potem odniesienie = firmware, ktore jest teraz w telefonie. */
    private fun arbTool() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        val root = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher")
        val targets = (listOfNotNull(frBase) + File(root, "Baza").listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.lastModified() })
            .distinctBy { it.absolutePath }.filter { asideCount(it) > 0 }
        when (targets.size) {
            0 -> log(tr("Zadna baza nie ma obrazow odlozonych do _POMINIETE_ARB - nie ma czego porownywac", "No base has images set aside in _POMINIETE_ARB - nothing to compare",
                "Ни в одной базе нет образов в _POMINIETE_ARB - сравнивать нечего"))
            1 -> arbPickRef(targets[0])
            else -> AlertDialog.Builder(this).setTitle(tr("Ktora baza? (odlozone obrazy)", "Which base? (set-aside images)", "Какая база? (отложенные образы)"))
                .setItems(targets.map { "${it.name}  ·  ${asideCount(it)}" + (if (it.absolutePath == frBase?.absolutePath) tr("  (obecna)", "  (current)", "  (текущая)") else "") }.toTypedArray()) { _, i -> arbPickRef(targets[i]) }
                .setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null).show()
        }
    }

    private fun arbPickRef(target: File) {
        arbTarget = target
        val root = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher")
        val refs = listOf("Baza", "Dawca", "Partycje").flatMap { g -> File(root, g).listFiles { f -> f.isDirectory }.orEmpty().toList() }
            .filter { it.absolutePath != target.absolutePath && hasSigned(it) }.sortedByDescending { it.lastModified() }
        val items = refs.map { "${it.parentFile?.name}/${it.name}" } +
            listOf(tr("Wybierz pakiet EDL (ZIP)...", "Pick an EDL package (ZIP)...", "Выбрать пакет EDL (ZIP)..."), tr("Wybierz folder...", "Pick a folder...", "Выбрать папку..."))
        AlertDialog.Builder(this).setTitle(tr("Firmware, ktore jest TERAZ w telefonie (odniesienie dla ${target.name})", "Firmware NOW on the phone (reference for ${target.name})",
            "Прошивка, которая СЕЙЧАС в телефоне (эталон для ${target.name})"))
            .setItems(items.toTypedArray()) { _, i ->
                @Suppress("DEPRECATION")
                when {
                    i < refs.size -> arbRecheck(target, refs[i], null)
                    i == refs.size -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_ARB_ZIP)
                    else -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_ARB_REF)
                }
            }
            .setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null).show()
    }

    /** Porownanie odlozonych obrazow bazy [target] z odniesieniem: folder [ref] albo pakiet EDL [zip]. */
    private fun arbRecheck(target: File, ref: File?, zip: Uri?) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        busy = true
        exec.execute {
            try {
                val (back, _) = if (zip != null) {
                    val nm = contentResolver.query(zip, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "pakiet.zip"
                    log(tr("ARB: baza ${target.name}, odniesienie (firmware w telefonie): pakiet $nm", "ARB: base ${target.name}, reference (firmware on the phone): package $nm",
                        "ARB: база ${target.name}, эталон (прошивка в телефоне): пакет $nm"))
                    setStep(tr("ARB: czytanie pakietu...", "ARB: reading the package...", "ARB: чтение пакета..."))
                    val pfd = contentResolver.openFileDescriptor(zip, "r") ?: throw java.io.IOException(tr("Nie mozna otworzyc $nm", "Cannot open $nm", "Не удаётся открыть $nm"))
                    val tmp = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/tmp/arb")
                    try {
                        pl.luki.frankenflasher.franken.ZipSource.open(pfd, nm, File("/proc/self/fd/${pfd.fd}")).use { src ->
                            pl.luki.frankenflasher.franken.ServicePackage.recheckArb(target, src, tmp, ::log)
                        }
                    } finally { tmp.deleteRecursively() }
                } else {
                    log(tr("ARB: baza ${target.name}, odniesienie (firmware w telefonie): ${ref!!.path.removePrefix("/storage/emulated/0/")}",
                        "ARB: base ${target.name}, reference (firmware on the phone): ${ref!!.path.removePrefix("/storage/emulated/0/")}",
                        "ARB: база ${target.name}, эталон (прошивка в телефоне): ${ref!!.path.removePrefix("/storage/emulated/0/")}"))
                    pl.luki.frankenflasher.franken.ServicePackage.recheckArb(target, ref, ::log)
                }
                // poprawiana baza staje sie baza Frankena (do miksu)
                if (frBase?.absolutePath != target.absolutePath) runOnUiThread {
                    frBase = target; frBaseView.text = target.path.removePrefix("/storage/emulated/0/")
                    frResult = null
                    saveFranken(null)
                }
                val fw = dirFirmware(target)
                firmware = fw
                superFolder = target
                runOnUiThread { fwSummary.text = fw.summary() }
                log(tr("Franken: BAZA = ${target.path.removePrefix("/storage/emulated/0/")}\n", "Franken: BASE = ${target.path.removePrefix("/storage/emulated/0/")}\n",
                    "Franken: БАЗА = ${target.path.removePrefix("/storage/emulated/0/")}\n") + fw.summary())
                setStep(tr("ARB sprawdzone - przywrocono ${back.size}", "ARB checked - restored ${back.size}", "ARB проверен - возвращено ${back.size}"))
            } catch (e: Exception) {
                log(tr("ARB: ${e.message ?: e}", "ARB: ${e.message ?: e}", "ARB: ${e.message ?: e}")); setStep(tr("BLAD", "ERROR", "ОШИБКА"))
            } finally { busy = false }
        }
    }

    /** Niepelna baza z pakietu EDL: brakujace my_* z innej pelnej bazy tego telefonu; co zostaje - komunikat. */
    private fun fillPartialBase(d: File, name: String) {
        val model = Regex("^([A-Za-z]{2,5}\\d{3,5})").find(name)?.value
        setStep(tr("Uzupelnianie bazy...", "Filling the base...", "Дополнение базы..."))
        val r = pl.luki.frankenflasher.franken.BaseFill.fill(d, baseCandidates(d, model), ::log) { a, t -> setProgress(a, t) } ?: return
        if (r.filled.isNotEmpty()) log(tr("Baza uzupelniona z innej bazy tego telefonu (inna wersja - to tylko my_*, firmware i vendor sa z pakietu): ${r.filled.joinToString()}",
            "Base filled from another base of this phone (another version - my_* only, firmware and vendor are from the package): ${r.filled.joinToString()}",
            "База дополнена из другой базы этого телефона (другая версия - только my_*, прошивка и vendor из пакета): ${r.filled.joinToString()}"))
        if (r.left.isNotEmpty()) log(tr("UWAGA: brak innej pelnej bazy ${model ?: ""} z: ${r.left.joinToString()} - z dawca ColorOS miks pominie poprawke konfiguracji sprzetowej (my_product), z dawca AOSP tych partycji nie bedzie. Rozpakuj jako BAZE dowolne OTA tego telefonu i powtorz Rozpakuj jako BAZA z tego pliku",
            "WARNING: no other complete ${model ?: ""} base with: ${r.left.joinToString()} - with a ColorOS donor the mix skips the hardware config fix (my_product), with an AOSP donor these partitions will be missing. Extract any OTA of this phone as BASE and repeat Extract as BASE from this file",
            "ВНИМАНИЕ: нет другой полной базы ${model ?: ""} с: ${r.left.joinToString()} - распакуйте как БАЗУ любую OTA этого телефона и повторите"))
        if (r.donorSide.isNotEmpty()) log(tr("${r.donorSide.joinToString()}: w miksie zawsze od dawcy - baza jest dobra do miksu, ale NIE do samodzielnego wgrania (flasher z samej bazy zablokowany)",
            "${r.donorSide.joinToString()}: always from the donor in a mix - the base is fine for a mix, but NOT for flashing on its own (a flasher from the base alone is blocked)",
            "${r.donorSide.joinToString()}: в миксе всегда от донора - база годится для микса, но НЕ для самостоятельной прошивки"))
    }

    /**
     * Pobieranie stanelo z kilkoma brakujacymi kawalkami: w ktorych plikach ZIP leza; pakiet EDL - ustawia niepelny
     * plik do rozpakowania (Rozpakuj jako BAZA/DAWCA wezmie wszystko, co cale).
     */
    private fun offerPartial(out: File, size: Long) {
        val part = File(out.path + ".part")
        val miss = pl.luki.frankenflasher.ota.FastDownload.missingChunks(part, size) ?: return
        if (miss.isEmpty() || miss.size > 32) return
        val dmg = pl.luki.frankenflasher.ota.PartialZip.damaged(part, miss) ?: return
        val edl = try {
            java.nio.channels.FileChannel.open(part.toPath()).use { ch ->
                pl.luki.frankenflasher.franken.ZipSource.kind(pl.luki.frankenflasher.ota.ZipLocator.entries(ch)) == "edl"
            }
        } catch (_: Exception) { false }
        log(tr("Brakujace kawalki (${miss.joinToString { "#$it" }}) leza w plikach: ", "The missing chunks (${miss.joinToString { "#$it" }}) are inside: ",
            "Недостающие части (${miss.joinToString { "#$it" }}) находятся в файлах: ") +
            dmg.joinToString { "${it.name.substringAfterLast('/')} (${it.uncomp shr 20} MB)" })
        if (!edl) return
        otaUri = Uri.fromFile(part); otaName = part.name
        prefs.edit().putString("otaUri", otaUri.toString()).putString("otaName", otaName).apply()
        updateOtaView()
        log(tr("Ustawiono niepelny plik: Rozpakuj jako BAZA albo DAWCA wezmie wszystko, co cale (sprawdzane sumami MD5), bez tych ${dmg.size} plikow. Pobierz i tak dokonczy plik, gdy serwer zacznie oddawac brakujace kawalki",
            "Incomplete file set: Extract as BASE or DONOR takes everything complete (MD5-checked), without those ${dmg.size} files. Download still finishes the file once the server serves the missing chunks",
            "Выбран неполный файл: «Распаковать как БАЗУ/ДОНОРА» возьмёт всё целое (проверка MD5), без этих файлов (${dmg.size}). «Скачать» докачает файл, когда сервер начнёт отдавать недостающие части"))
    }

    private fun verifyOta() {
        val inUri = otaUri ?: run { log(tr("Najpierw wybierz plik OTA", "Pick an OTA file first", "Сначала выберите файл OTA")); return }
        val fw = firmware ?: run { log(tr("Najpierw wybierz folder firmware (sekcja Firmware)", "Pick a firmware folder first (Firmware tab)", "Сначала выберите папку прошивки (вкладка «Прошивка»)")); return }
        exec.execute {
            try {
                setStep(tr("Sprawdzanie sum...", "Verifying checksums...", "Проверка контрольных сумм..."))
                val images = fw.groups.values.flatten().filter { it.uri != null }.associate { it.base to it.uri!! }
                val ex = OtaExtractor(this, ::log, ::setProgress)
                val bad = ex.verify(inUri, otaName, images)
                val unv = ex.unverified
                if (bad.isEmpty() && unv.isEmpty()) { log(tr("Wszystkie sumy SHA-256 zgodne", "All SHA-256 checksums match", "Все контрольные суммы SHA-256 совпадают")); setStep(tr("Sumy OK - mozna flashowac", "Checksums OK - ready to flash", "Контрольные суммы в порядке - готово к прошивке")) }
                else if (bad.isEmpty()) { log(tr("Sumy zgodne, ale NIESPRAWDZONE (brak sumy w OTA): ${unv.joinToString()}", "Checksums match, but NOT VERIFIED (no checksum in OTA): ${unv.joinToString()}", "Суммы совпадают, но НЕ ПРОВЕРЕНЫ (нет суммы в OTA): ${unv.joinToString()}")); setStep(tr("Sumy zgodne, ${unv.size} niesprawdzonych", "Checksums match, ${unv.size} not verified", "Суммы совпадают, не проверено: ${unv.size}")) }
                else { bad.forEach { log("BLAD: $it") }; setStep(tr("BLEDNE SUMY (${bad.size}) - nie flashuj", "BAD CHECKSUMS (${bad.size}) - do not flash", "НЕВЕРНЫЕ КОНТРОЛЬНЫЕ СУММЫ (${bad.size}) - не прошивайте")) }
            } catch (e: Exception) {
                log(tr("BLAD sprawdzania: ${e.message ?: e}", "VERIFY ERROR: ${e.message ?: e}", "ОШИБКА ПРОВЕРКИ: ${e.message ?: e}")); setStep(tr("BLAD sprawdzania", "VERIFY ERROR", "ОШИБКА ПРОВЕРКИ"))
            } finally { setProgress(0, 0) }
        }
    }

    private fun flashFirmware() {
        val fw = firmware ?: run { log(tr("Najpierw wybierz folder firmware", "Pick a firmware folder first", "Сначала выберите папку прошивки")); return }
        flashFolder(fw, "Flash firmware")
    }

    /**
     * Okno potwierdzenia pokazuje PLAN wyliczony z telefonu (tryb, sloty, co zostanie usuniete, AVB, dane, restart) -
     * ten sam, ktory potem wykonuje FirmwareFlasher; inny stan telefonu przy flashu = przerwanie przed zapisem.
     */
    private fun flashFolder(fw: FirmwareFolder, title: String, dryRun: Boolean = false, settings: FlashOptions = opt.copy()) {
        val options = settings.copy()
        withFb { f ->
            try {
                setStep(tr("Plan flashu – odczyt telefonu…", "Reading device…"))
                if (f.getVar("is-userspace").trim() != "yes") {
                    setStep(tr("Plan wymaga fastbootd.", "Planning requires fastbootd."))
                    if (!dryRun) runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        AlertDialog.Builder(this).setTitle("fastbootd")
                            .setMessage(tr("Uruchomić fastbootd i odczytać plan? Zapis wymaga osobnego potwierdzenia.",
                                "Reboot to fastbootd and read the plan? Writing requires a separate confirmation."))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton("fastbootd") { _, _ ->
                                withFb(afterSuccess = { flashFolder(fw, title, settings = options) }) { old ->
                                    if (old !== f) throw FastbootException(tr("Zmieniono połączenie.", "Connection changed."))
                                    val serial = old.getVar("serialno").trim()
                                    if (serial.isBlank()) throw FastbootException("Missing serialno")
                                    old.command("reboot-fastboot", 30_000)
                                    val next = reconnectBlocking(180_000)
                                    if (next.getVar("serialno").trim() != serial || next.getVar("is-userspace").trim() != "yes") {
                                        closeDevice()
                                        throw FastbootException(tr("Inny telefon lub tryb.", "Device or mode changed."))
                                    }
                                }
                            }.show()
                    }
                    return@withFb
                }
                val plan = FlashPlan.read(f, fw, options)
                val details = plan.describe()
                if (dryRun && plan.blocker == null) {
                    try {
                        FirmwareFlasher(fw, options, ::log, ::setStep, ::setProgress, ::reconnectBlocking)
                            .run(f, plan, dryRun = true)
                    } finally { setProgress(0, 0) }
                }
                val label = when {
                    plan.blocker != null -> tr("Zablokowano", "Blocked")
                    dryRun -> tr("Kontrola zakończona bez zapisu", "Dry run complete")
                    else -> tr("Sprawdź plan i potwierdź", "Review the plan")
                }
                setStep(label)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val dialog = AlertDialog.Builder(this).setTitle("$title • $label").setMessage(details)
                        .setNegativeButton(android.R.string.cancel, null)
                    if (!dryRun && plan.blocker == null) {
                        val action = when {
                            plan.cancelSnapshot -> tr("Anuluj OTA", "Cancel OTA")
                            plan.wipeData -> tr("Flash i usuń dane", "Flash and erase data")
                            plan.chainWritten -> tr("Flash z łańcuchem startowym", "Flash with the boot chain", "Прошить с цепочкой загрузки")
                            else -> "Flash"
                        }
                        dialog.setPositiveButton(action) { _, _ ->
                            withFb { connected ->
                                lockOptions(true)
                                try {
                                    if (connected !== f) throw FastbootException(tr("Zmieniono połączenie.", "Connection changed."))
                                    FirmwareFlasher(fw, options, ::log, ::setStep, ::setProgress, ::reconnectBlocking)
                                        .run(connected, plan)
                                    if (plan.rebootAtEnd && !plan.cancelSnapshot) closeDevice()
                                } catch (e: Exception) {
                                    setStep(tr("BŁĄD: ${e.message}", "ERROR: ${e.message}"))
                                    closeDevice()
                                    throw e
                                } finally { lockOptions(false); setProgress(0, 0) }
                            }
                        }
                    }
                    dialog.show()
                }
            } catch (e: Exception) {
                setStep(tr("Błąd kontroli: ${e.message}", "Check failed: ${e.message}"))
                throw e
            }
        }
    }

    // ---------------- Komendy ----------------

    private fun info() = withFb { f ->
        for (v in listOf("product", "current-slot", "is-userspace", "unlocked", "secure", "max-download-size", "version-bootloader", "partition-size:super")) {
            val r = try { f.getVar(v) } catch (e: Exception) { "-" }
            if (v == "current-slot") runOnUiThread { slotChip.text = "Slot " + r.trim().removePrefix("_").uppercase() }
            if (v == "partition-size:super") r.trim().let { t ->
                (if (t.startsWith("0x", true)) t.substring(2).toLongOrNull(16) else t.toLongOrNull())?.takeIf { it > 0 }?.let { sz ->
                    prefs.edit().putLong("superSize", sz).apply()
                }
            }
            log("  $v: $r")
        }
    }

    private fun getvarAll() = withFb { f -> f.getVarAll().forEach { log("  $it") } }

    /** Restart telefonu, na ktorym dziala aplikacja - wymaga roota (Magisk/KernelSU/APatch). */
    private fun selfReboot(mode: String) {
        if (busy) { log(tr("Trwa inna operacja.", "Another operation is running.")); return }
        val label = mode.ifEmpty { "system" }
        AlertDialog.Builder(this)
            .setTitle(tr("Restart tego telefonu", "Reboot this phone", "Перезагрузить этот телефон"))
            .setMessage(tr("Uruchomic ten telefon ponownie do: $label?", "Reboot this phone to: $label?", "Перезагрузить этот телефон в: $label?"))
            .setPositiveButton(tr("Restart", "Reboot", "Перезагрузить")) { _, _ ->
                // aplikacja systemowa (wbudowana przez Franken): uprawnienia REBOOT/RECOVERY, bez roota
                if (checkSelfPermission("android.permission.REBOOT") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    try {
                        log(tr("Restart do: $label (aplikacja systemowa)", "Rebooting to: $label (system app)", "Перезагрузка в: $label (системное приложение)"))
                        (getSystemService(POWER_SERVICE) as android.os.PowerManager).reboot(mode.ifEmpty { null })
                        return@setPositiveButton
                    } catch (e: Exception) { log(tr("Restart systemowy nieudany: ${e.message} - probuje przez root", "System reboot failed: ${e.message} - trying root", "Системная перезагрузка не удалась: ${e.message} - пробую через root")) }
                }
                Thread {
                    try {
                        val p = ProcessBuilder("su", "-c", if (mode.isEmpty()) "reboot" else "reboot $mode").redirectErrorStream(true).start()
                        val out = p.inputStream.bufferedReader().readText().trim()
                        val rc = p.waitFor()
                        if (rc != 0) log(tr("Restart nieudany (kod $rc): $out - brak roota albo odmowa w menedzerze roota", "Reboot failed (code $rc): $out - no root or denied in the root manager", "Перезагрузка не удалась (код $rc): $out - нет root или отказано в менеджере root"))
                    } catch (e: Exception) {
                        log(tr("Brak roota (su): ${e.message} - restart tego telefonu wymaga Magisk/KernelSU/APatch", "No root (su): ${e.message} - rebooting this phone needs Magisk/KernelSU/APatch", "Нет root (su): ${e.message} - для перезагрузки этого телефона нужен Magisk/KernelSU/APatch"))
                    }
                }.start()
            }
            .setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null)
            .show()
    }

    private fun simple(cmd: String, reboot: Boolean) = withFb { f ->
        log("> $cmd")
        val r = f.command(cmd, 30_000)
        log("OKAY $r")
        if (reboot) {
            log(tr("Urzadzenie sie restartuje - po uruchomieniu nacisnij Polacz.", "Device is rebooting - tap Connect when it is back.", "Устройство перезагружается - нажмите «Подключить», когда оно вернётся."))
            closeDevice()
        }
    }

    /** Odpowiednik "fastboot -w": erase userdata + metadata. System sformatuje je przy starcie. */
    private fun confirmWipe() {
        if (fb == null) { log(tr("Najpierw nacisnij Polacz", "Tap Connect first", "Сначала нажмите «Подключить»")); return }
        AlertDialog.Builder(this)
            .setTitle(tr("Wyczysc dane", "Wipe data", "Стереть данные"))
            .setMessage(tr("Usunac WSZYSTKIE dane z drugiego telefonu (userdata + metadata, jak fastboot -w)?\n\nAplikacje, zdjecia, konta i pamiec wewnetrzna zostana skasowane. Tego nie da sie cofnac.", "Erase ALL data on the second phone (userdata + metadata, like fastboot -w)?\n\nApps, photos, accounts and internal storage will be wiped. This cannot be undone.", "Стереть ВСЕ данные на втором телефоне (userdata + metadata, как fastboot -w)?\n\nПриложения, фото, аккаунты и внутренняя память будут удалены. Это нельзя отменить."))
            .setPositiveButton(tr("Wyczysc", "Clear", "Стереть")) { _, _ ->
                withFb { f ->
                    for (p in listOf("metadata", "userdata")) {
                        log("> erase:$p")
                        try { f.command("erase:$p", 10 * 60_000); log(tr("wyczyszczono $p", "wiped $p", "стёрт $p")) }
                        catch (e: Exception) { log(tr("BLAD erase:$p - ${e.message}", "ERROR erase:$p - ${e.message}", "ОШИБКА erase:$p - ${e.message}")); throw e }
                    }
                    log(tr("Gotowe. Pierwsze uruchomienie systemu potrwa dluzej (formatowanie).", "Done. First boot will take longer (formatting).", "Готово. Первая загрузка займёт больше времени (форматирование)."))
                }
            }
            .setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null)
            .show()
    }

    // ---------------- Franken ----------------

    private fun testErofsTools() {
        val t = pl.luki.frankenflasher.franken.erofsTools(this, ::log)
        log("mkfs.erofs: ${t.mkfs.path} (wykonywalny: ${t.mkfs.canExecute()})")
        log("fsck.erofs: ${t.fsck.path} (wykonywalny: ${t.fsck.canExecute()})")
        Thread {
            try {
                log("kod: " + t.run(t.mkfs.path, "--version"))
                log("kod: " + t.run(t.fsck.path, "--version"))
            } catch (e: Exception) { log("BLAD: ${e.message}") }
        }.start()
    }

    private var erofsWriteTest = false
    private lateinit var frBaseView: TextView
    private lateinit var frDonorView: TextView
    private var frBase: File? = null
    private var frDonor: File? = null
    private val frOpt = pl.luki.frankenflasher.franken.Franken.Options()
    private var frResult: FirmwareFolder? = null
    private var frEmbed = true

    @Suppress("DEPRECATION")
    private fun pickTree(req: Int) {
        if (!hasAllFiles()) { requestAllFiles(); return }
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), req)
    }

    private fun hasAllFiles() = Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()

    private fun requestAllFiles() {
        if (hasAllFiles()) { log(tr("Dostep do wszystkich plikow: jest", "All files access: granted", "Доступ ко всем файлам: предоставлен")); return }
        log(tr("Franken potrzebuje dostepu do wszystkich plikow (narzedzia EROFS czytaja obrazy bezposrednio). Wlacz go i wroc.", "Franken needs All files access (EROFS tools read images directly). Enable it and come back.", "Franken нужен доступ ко всем файлам (утилиты EROFS читают образы напрямую). Включите его и вернитесь."))
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    /** content://...tree/primary%3ADownload%2Ffw -> /storage/emulated/0/Download/fw */
    private fun treeToFile(u: Uri): File? {
        val id = try { android.provider.DocumentsContract.getTreeDocumentId(u) } catch (_: Exception) { return null }
        val i = id.indexOf(':')
        if (i < 0) return null
        val vol = id.substring(0, i); val path = id.substring(i + 1)
        val root = if (vol.equals("primary", true)) android.os.Environment.getExternalStorageDirectory() else File("/storage/$vol")
        return if (path.isEmpty()) root else File(root, path)
    }

    private fun buildFranken() {
        val b = frBase ?: run { log(tr("Wybierz folder bazy (Neo 8)", "Pick the base folder (Neo 8)", "Выберите папку базы (Neo 8)")); return }
        val d = frDonor ?: run { log(tr("Wybierz folder dawcy (GT 8 Pro)", "Pick the donor folder (GT 8 Pro)", "Выберите папку донора (GT 8 Pro)")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        busy = true
        val out = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/franken")
        exec.execute {
            try {
                val need = listOf("my_product", "my_stock", "my_region").sumOf { File(File(d, "SYSTEM"), "$it.img").length() } +
                    File(File(b, "SYSTEM"), "my_product.img").length() * 3 +
                    // wbudowanie aplikacji: kopia product dawcy (dawca AOSP z ext4 - przepisany na EROFS)
                    (if (frEmbed) File(File(d, "SYSTEM"), "product.img").length() else 0L)
                val free = android.os.Environment.getExternalStorageDirectory().usableSpace
                log(tr("Franken: wolne miejsce ${free / (1 shl 30)} GB, potrzeba ok. ${need / (1 shl 30) + 1} GB", "Franken: free space ${free / (1 shl 30)} GB, need about ${need / (1 shl 30) + 1} GB", "Franken: свободно ${free / (1 shl 30)} ГБ, нужно около ${need / (1 shl 30) + 1} ГБ"))
                if (free < need) throw java.io.IOException(tr("Za malo miejsca", "Not enough storage", "Недостаточно памяти"))
                out.deleteRecursively()
                val t0 = System.currentTimeMillis()
                val tools = pl.luki.frankenflasher.franken.erofsTools(this, ::log)
                frOpt.appApk = if (frEmbed) File(applicationInfo.sourceDir) else null
                frOpt.perf = prefs.getBoolean("frPerf", true)
                frOpt.extraApks = if (prefs.getBoolean("frApps", true)) extraApks(log = true) else emptyList()
                frOpt.adbKeys = if (frOpt.bootDebug) readAdbKeys() else null
                val r = pl.luki.frankenflasher.franken.Franken(b, d, out, File(filesDir, "franken_work"), tools, ::log, ::setStep).build(frOpt)
                val fw = FirmwareFolder(r.groups.mapValues { (_, l) -> l.map { pl.luki.frankenflasher.firmware.DocImage(it) } }, aside = pl.luki.frankenflasher.franken.BootChain.aside(b))
                frResult = fw
                saveFranken(r)
                log(tr("== FRANKEN GOTOWY (${(System.currentTimeMillis() - t0) / 1000} s) ==\n", "== FRANKEN READY (${(System.currentTimeMillis() - t0) / 1000} s) ==\n", "== FRANKEN ГОТОВ (${(System.currentTimeMillis() - t0) / 1000} с) ==\n") + fw.summary())
                setStep(tr("Franken gotowy - podlacz drugi telefon i nacisnij Flashuj Franken", "Franken ready - connect the second phone and tap Flash Franken", "Franken готов - подключите второй телефон и нажмите «Прошить Franken»"))
            } catch (e: Exception) {
                log(tr("BLAD Franken: $e", "Franken ERROR: $e", "ОШИБКА Franken: $e")); e.stackTrace.take(6).forEach { log("    at $it") }
                setStep("BLAD: ${e.message}")
            } catch (e: OutOfMemoryError) {
                // bez tego Android zamyka aplikacje bez slowa (2026-12-13: dodatkowe aplikacje wczytywane naraz do pamieci)
                log(tr("BLAD Franken: za malo pamieci ($e)", "Franken ERROR: out of memory ($e)", "ОШИБКА Franken: не хватает памяти ($e)")); e.stackTrace.take(8).forEach { log("    at $it") }
                setStep(tr("BLAD: za malo pamieci", "ERROR: out of memory", "ОШИБКА: не хватает памяти"))
            } finally { busy = false }
        }
    }

    /**
     * Klucze publiczne adb komputera do diagnozy startu: FrankenFlasher/ *.pub (adbkey.pub z %USERPROFILE%\.android
     * albo ~/.android) i FrankenFlasher/adb_keys. Trafiaja do product/etc/security/adb_keys - ten komputer dostaje adb
     * bez pytania nawet wtedy, gdy init dawcy wymusza ro.adb.secure=1.
     */
    private fun readAdbKeys(): String? {
        val dir = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher")
        val files = dir.listFiles { f -> f.isFile && (f.name.endsWith(".pub", true) || f.name == "adb_keys") }.orEmpty().sortedBy { it.name }
        val keys = LinkedHashSet<String>()
        for (f in files) {
            val ok = try { f.readText().lines().mapNotNull { pl.luki.frankenflasher.franken.Franken.adbKeyLine(it) } }
                catch (e: Exception) { log(tr("diagnoza startu: nie odczytano FrankenFlasher/${f.name} (${e.message})", "boot diagnosis: could not read FrankenFlasher/${f.name} (${e.message})", "диагностика загрузки: не прочитан FrankenFlasher/${f.name} (${e.message})")); emptyList() }
            if (ok.isEmpty()) log(tr("diagnoza startu: FrankenFlasher/${f.name} - brak poprawnego klucza adb (potrzebny adbkey.pub z komputera)",
                "boot diagnosis: FrankenFlasher/${f.name} - no valid adb key (adbkey.pub from the PC is needed)",
                "диагностика загрузки: FrankenFlasher/${f.name} - нет корректного ключа adb (нужен adbkey.pub с ПК)"))
            keys += ok
        }
        return if (keys.isEmpty()) null else keys.joinToString("\n", postfix = "\n")
    }

    /** Jak okno Franken w FFF: ktore partycje logiczne z bazy (zaznaczone), reszta z dawcy. */
    private fun choosePartitions() {
        val b = frBase; val d = frDonor
        if (b == null || d == null) { log(tr("Najpierw wybierz baze i dawce", "Pick base and donor first", "Сначала выберите базу и донора")); return }
        fun names(dir: File) = File(dir, "SYSTEM").listFiles { f -> f.name.endsWith(".img") }.orEmpty().map { it.name.removeSuffix(".img") }.toSet()
        val nb = names(b); val nd = names(d)
        val all = (nb + nd).filter { it != "my_manifest" && it != "my_product" }.sorted()
        val labels = all.map { n -> n + when { n !in nb -> tr("  (tylko dawca)", "  (donor only)", "  (только донор)"); n !in nd -> tr("  (tylko baza)", "  (base only)", "  (только база)"); else -> "" } }.toTypedArray()
        val checked = all.map { it in frOpt.fromBase }.toBooleanArray()
        searchableMulti(tr("Zaznaczone = z BAZY, reszta z dawcy", "Checked = from BASE, rest from donor", "Отмечено = из БАЗЫ, остальное от донора"), labels.toList(), checked, {
                frOpt.fromBase = all.filterIndexed { i, _ -> checked[i] }.toMutableSet()
                frResult = null
                saveFranken(null)
                log(tr("Franken: z bazy: ${frOpt.fromBase.sorted().joinToString().ifEmpty { "(nic)" }}; z dawcy: ${all.count { it !in frOpt.fromBase && it in nd } + 2} (z my_product i my_manifest*)", "Franken: from base: ${frOpt.fromBase.sorted().joinToString().ifEmpty { "(none)" }}; from donor: ${all.count { it !in frOpt.fromBase && it in nd } + 2} (incl. my_product and my_manifest*)", "Franken: из базы: ${frOpt.fromBase.sorted().joinToString().ifEmpty { "(нет)" }}; от донора: ${all.count { it !in frOpt.fromBase && it in nd } + 2} (вкл. my_product и my_manifest*)"))
            })
    }

    private var superHybrid = false
    private var superFolder: File? = null

    private fun buildSuperFlasher(hybrid: Boolean = superHybrid) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        superHybrid = hybrid
        val u = prefs.getString("fwTree", null)?.let { Uri.parse(it) }
        val folder = superFolder ?: u?.let { treeToFile(it) }
        if (folder == null || !File(folder, "SYSTEM").isDirectory) { log(tr("Najpierw wybierz folder firmware z podfolderem SYSTEM (rozpakowane OTA) albo uzyj 'OTA zip -> hybrid ZIP' w zakladce OTA",
            "Pick a firmware folder with a SYSTEM subfolder (extracted OTA) or use 'OTA zip -> hybrid ZIP' in the OTA tab",
            "Выберите папку прошивки с подпапкой SYSTEM (распакованная OTA) или используйте «OTA zip -> гибридный ZIP» во вкладке OTA")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        pl.luki.frankenflasher.franken.BaseFill.stillMissing(folder).takeIf { it.isNotEmpty() }?.let { miss ->
            log(tr("Ta baza jest niepelna (brak: ${miss.joinToString()}) - nadaje sie tylko jako BAZA miksu Franken, nie do samodzielnego wgrania",
                "This base is incomplete (missing: ${miss.joinToString()}) - it works only as a Franken mix BASE, not for flashing on its own",
                "Эта база неполная (нет: ${miss.joinToString()}) - годится только как БАЗА микса Franken, не для самостоятельной прошивки"))
            return
        }
        busy = true
        // rozmiar super: z OTA (super_def.json) > wpisany > zapamietany z telefonu (Polacz) > oszacowany z grupy w payload
        val typed = superEdit.text.toString().trim().toLongOrNull()?.takeIf { it > 0 }
        val size = typed
            ?: prefs.getLong("superSize", 0L).takeIf { it > 0 && !File(folder, "super_def.json").isFile }?.also {
                log(tr("super: rozmiar zapamietany z telefonu: $it B", "super: size remembered from the phone: $it B", "super: размер запомнен с телефона: $it Б"))
            }
        val sizeFrom = if (typed != null) tr("wpisany recznie", "entered manually", "введён вручную")
            else tr("odczytany z telefonu (getvar partition-size:super)", "read from the phone (getvar partition-size:super)", "прочитан с телефона (getvar partition-size:super)")
        val keepRec = opt.keepRecovery
        val chain = opt.flashBootChain
        exec.execute {
            busy = true
            try {
                // rozmiar super z OTA: META/super_def.json (zapisany przy rozpakowaniu albo z wybranego ZIP)
                val defFile = File(folder, "super_def.json")
                if (!defFile.isFile) otaUri?.takeIf { otaName.endsWith(".zip", true) }?.let { zu ->
                    contentResolver.openFileDescriptor(zu, "r")?.use { pfd ->
                        val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
                        pl.luki.frankenflasher.ota.ZipLocator.readEntry(ch) { n -> n.contains("META/") && n.substringAfterLast('/').startsWith("super_def") && n.endsWith(".json") }
                            ?.let { (n, b) -> defFile.writeBytes(b); log(tr("super_def.json z $otaName ($n)", "super_def.json from $otaName ($n)", "super_def.json из $otaName ($n)")) }
                    }
                }
                if (!defFile.isFile && size == null && File(folder, "super_groups.txt").isFile) {
                    log(tr("super: brak super_def.json - rozmiar wyliczony z grupy w payload (grupa + 4 MB, jak w konfiguracjach Qualcomm Virtual A/B)",
                        "super: no super_def.json - size derived from the payload group (group + 4 MB, as in Qualcomm Virtual A/B configs)",
                        "super: нет super_def.json - размер вычислен из группы payload (группа + 4 МБ, как в конфигурациях Qualcomm Virtual A/B)"))
                } else if (!defFile.isFile && size == null) {
                    log(tr("Brak super_def.json w folderze - wybierz plik OTA zip tego firmware (wystarczy odczyt, bez rozpakowania)",
                        "No super_def.json in the folder - pick the OTA zip of this firmware (read only, no extraction)",
                        "В папке нет super_def.json - выберите OTA zip этой прошивки (только чтение, без распаковки)"))
                    runOnUiThread {
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_SUPER_OTA)
                    }
                    return@execute
                }
                val t0 = System.currentTimeMillis()
                if (hybrid) {
                    setStep(tr("Budowanie hybrid ZIP", "Building hybrid ZIP", "Сборка гибридного ZIP"))
                    val zip = File(folder.parentFile, folder.name + "_hybrid.zip")
                    val groups = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER", "SYSTEM").associateWith { g ->
                        File(folder, g).listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty().sortedBy { it.name }
                    }.toMutableMap()
                    val sys = groups["SYSTEM"].orEmpty().associateBy { it.name.removeSuffix(".img") }
                    val deb = debloatTool().apply(sys, debloatSet(), debloatWork(), ::setStep)
                    groups["SYSTEM"] = deb.values.toList()
                    pl.luki.frankenflasher.franken.HybridZip(::log, ::setProgress).build(groups, folder, size, vbmetaOff(deb != sys), zip, keepRec, sizeFrom, chain, phoneOf(folder))
                    log(tr("Recovery (OrangeFox/AERA/TWRP): Install -> ${zip.name}. PC: rozpakuj ZIP i uruchom flash_all.bat w bootloaderze.",
                        "Recovery (OrangeFox/AERA/TWRP): Install -> ${zip.name}. PC: extract the ZIP and run flash_all.bat in bootloader.",
                        "Recovery (OrangeFox/AERA/TWRP): Install -> ${zip.name}. ПК: распакуйте ZIP и запустите flash_all.bat в режиме bootloader."))
                } else {
                    setStep(tr("Budowanie super.img", "Building super.img", "Сборка super.img"))
                    val sys = File(folder, "SYSTEM").listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty().associateBy { it.name.removeSuffix(".img") }
                    val imgs = debloatTool().apply(sys, debloatSet(), debloatWork(), ::setStep)
                    pl.luki.frankenflasher.franken.SuperFlasher(::log, ::setProgress).build(folder, size, imgs, vbmetaOff(imgs != sys), keepRec, sizeFrom, chain, phoneOf(folder))
                }
                log(tr("Super flasher gotowy w ${(System.currentTimeMillis() - t0) / 1000} s: ${folder.path}", "Super flasher ready in ${(System.currentTimeMillis() - t0) / 1000} s: ${folder.path}", "Super flasher готов за ${(System.currentTimeMillis() - t0) / 1000} с: ${folder.path}"))
                setStep(tr("Super flasher gotowy", "Super flasher ready", "Super flasher готов"))
                if (superFolder == null) u?.let { loadFirmware(it, save = false) }
                else if (!hybrid) {
                    val refreshed = dirFirmware(folder)
                    firmware = refreshed
                    runOnUiThread { fwSummary.text = refreshed.summary() }
                }
            } catch (e: Exception) {
                log(tr("BLAD super: $e", "super ERROR: $e", "ОШИБКА super: $e")); setStep(tr("BLAD super", "super ERROR", "ОШИБКА super"))
            } finally { debloatWork().deleteRecursively(); busy = false; setProgress(0, 0) }
        }
    }

    // ---------------- Listy z wyszukiwarka ----------------

    private fun dpx(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun searchBox(): EditText = EditText(this).apply {
        hint = tr("Szukaj...", "Search...", "Поиск...")
        isSingleLine = true
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    private fun matches(label: String, q: String): Boolean {
        if (q.isBlank()) return true
        val l = label.lowercase()
        return q.lowercase().split(' ').filter { it.isNotBlank() }.all { l.contains(it) }
    }

    /** Lista wielokrotnego wyboru z polem wyszukiwania; [checked] zmieniane na miejscu. */
    private fun searchableMulti(title: String, labels: List<String>, checked: BooleanArray, onOk: () -> Unit,
                                neutral: Pair<String, () -> Unit>? = null, actions: List<Pair<String, () -> Unit>> = emptyList()) {
        val box = searchBox()
        val list = android.widget.ListView(this).apply { choiceMode = android.widget.ListView.CHOICE_MODE_MULTIPLE }
        var shown = labels.indices.toList()
        val count = TextView(this).apply { setPadding(dpx(4), dpx(4), 0, dpx(4)) }
        // Przeglad wyboru: tylko zaznaczone (np. po "Zaznacz zalecane"); odznaczony wpis znika przy nastepnym odswiezeniu.
        val onlyChecked = android.widget.CheckBox(this).apply { text = tr("Pokaz tylko zaznaczone", "Show checked only", "Показывать только отмеченные") }
        fun refresh() {
            shown = labels.indices.filter { (!onlyChecked.isChecked || checked[it]) && matches(labels[it], box.text.toString()) }
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, shown.map { labels[it] })
            shown.forEachIndexed { pos, i -> list.setItemChecked(pos, checked[i]) }
            count.text = tr("zaznaczone: ${checked.count { it }}  ·  widoczne: ${shown.size}/${labels.size}", "checked: ${checked.count { it }}  ·  shown: ${shown.size}/${labels.size}", "отмечено: ${checked.count { it }}  ·  показано: ${shown.size}/${labels.size}")
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val i = shown[pos]; checked[i] = list.isItemChecked(pos)
            count.text = tr("zaznaczone: ${checked.count { it }}  ·  widoczne: ${shown.size}/${labels.size}", "checked: ${checked.count { it }}  ·  shown: ${shown.size}/${labels.size}", "отмечено: ${checked.count { it }}  ·  показано: ${shown.size}/${labels.size}")
        }
        box.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = refresh()
        })
        onlyChecked.setOnCheckedChangeListener { _, _ -> refresh() }
        refresh()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dpx(16), dpx(8), dpx(16), 0)
            addView(box)
            addView(onlyChecked)
            // przyciski po 2 w wierszu (waski ekran)
            for (row in actions.chunked(2)) addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                for ((t, f) in row) addView(android.widget.Button(this@MainActivity).apply {
                    text = t; isAllCaps = false; textSize = 13f
                    setOnClickListener { f(); refresh() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(count)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val b = AlertDialog.Builder(this).setTitle(title).setView(root)
            .setPositiveButton("OK") { _, _ -> onOk() }
            .setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null)
        neutral?.let { (t, f) -> b.setNeutralButton(t) { _, _ -> f() } }
        fitDialog(b.show())
    }

    /** Okno listy: 90% wysokosci ekranu, lista bierze reszte miejsca - ostatnia pozycja zawsze da sie przewinac. */
    private fun fitDialog(d: AlertDialog) {
        d.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.9).toInt())
    }

    /** Lista pojedynczego wyboru z polem wyszukiwania. */
    private fun searchableSingle(title: String, labels: List<String>, onPick: (Int) -> Unit) {
        val box = searchBox()
        val list = android.widget.ListView(this)
        var shown = labels.indices.toList()
        lateinit var dlg: AlertDialog
        fun refresh() {
            shown = labels.indices.filter { matches(labels[it], box.text.toString()) }
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, shown.map { labels[it] })
        }
        list.setOnItemClickListener { _, _, pos, _ -> onPick(shown[pos]); dlg.dismiss() }
        box.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = refresh()
        })
        refresh()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dpx(16), dpx(8), dpx(16), 0)
            addView(box)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        dlg = AlertDialog.Builder(this).setTitle(title).setView(root).setNegativeButton(tr("Anuluj", "Cancel", "Отмена"), null).create()
        dlg.show()
        fitDialog(dlg)
    }

    // ---------------- Debloat ----------------

    private fun debloatSet(): Set<String> = prefs.getString("debloat", "")!!.lines().filter { it.contains(':') }.toSet()

    private fun debloatWork() = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/debloat")

    private fun debloatTool(): pl.luki.frankenflasher.franken.Debloat {
        val t by lazy { pl.luki.frankenflasher.franken.erofsTools(this, ::log) }
        // obrazy ext4 dawcy AOSP (system, system_ext): usuwanie po przepisaniu na EROFS, gdy fstab bazy na to pozwala
        return pl.luki.frankenflasher.franken.Debloat(::log, { f -> t.check(f) },
            { src, out -> pl.luki.frankenflasher.franken.Ext4ToErofs.convert(src, out, t.mkfs) }, { img, path -> t.cat(img, path) })
    }

    /** Nazwa pakietu APK z obrazu EROFS (dump.erofs) albo ext4 (Ext4Reader, APK do 96 MB). */
    private fun apkPackageOf(tools: pl.luki.frankenflasher.franken.ErofsTools, img: File, apk: String): String? =
        if (pl.luki.frankenflasher.franken.Ext4Reader.isExt4(img)) pl.luki.frankenflasher.franken.Ext4Reader(img).use { r ->
            r.fileSize(apk)?.takeIf { it < (96L shl 20) }?.let { r.cat(apk) }?.let { pl.luki.frankenflasher.franken.ApkPackage.fromApkStream(it.inputStream()) }
        } else tools.apkPackage(img, apk)

    /** Obrazy SYSTEM folderu super flashera (rozpakowane OTA). */
    private fun superImages(): Map<String, File>? {
        val folder = superFolder ?: prefs.getString("fwTree", null)?.let { treeToFile(Uri.parse(it)) }
        val sys = folder?.let { File(it, "SYSTEM") }
        if (sys == null || !sys.isDirectory) { log(tr("Najpierw wybierz folder firmware z podfolderem SYSTEM (rozpakowane OTA)", "Pick a firmware folder with a SYSTEM subfolder (extracted OTA) first", "Сначала выберите папку прошивки с подпапкой SYSTEM (распакованная OTA)")); return null }
        return sys.listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty().associateBy { it.name.removeSuffix(".img") }
    }

    /** Grupy ostatniego Frankena (sciezki z prefs). */
    private fun frankenGroups(): Map<String, List<File>>? {
        val txt = prefs.getString("frResult", null)
        if (frResult == null || txt == null) { log(tr("Najpierw nacisnij Zbuduj Franken", "Tap Build Franken first", "Сначала нажмите «Собрать Franken»")); return null }
        val groups = LinkedHashMap<String, MutableList<File>>()
        txt.lines().filter { it.contains('|') }.forEach { l -> val (g, p) = l.split('|', limit = 2); groups.getOrPut(g) { ArrayList() } += File(p) }
        return groups
    }

    private fun chooseDebloat(images: Map<String, File>) {
        if (!hasAllFiles()) { requestAllFiles(); return }
        exec.execute {
            setStep(tr("Szukanie aplikacji w obrazach i odczyt nazw pakietow...", "Scanning images for apps and reading package names...", "Сканирование образов на приложения и чтение имён пакетов..."))
            val tools = pl.luki.frankenflasher.franken.erofsTools(this, ::log)
            val apps = debloatTool().scan(images) { img, apk -> apkPackageOf(tools, img, apk) }
            if (apps.isEmpty()) { setStep(tr("Gotowe", "Done", "Готово")); log(tr("debloat: nie znaleziono aplikacji", "debloat: no apps found", "debloat: приложения не найдены")); return@execute }
            setStep(tr("Lista UAD-ng...", "UAD-ng list...", "Список UAD-ng..."))
            val uad = pl.luki.frankenflasher.franken.UadList(File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/uad_lists.json"), ::log).load()
            setStep(tr("Gotowe", "Done", "Готово"))
            val lvl = apps.map { a -> a.pkg?.let { uad[it] } }
            if (uad.isNotEmpty()) log(tr("UAD-ng: ", "UAD-ng: ", "UAD-ng: ") + pl.luki.frankenflasher.franken.UadList.LEVELS.joinToString(" · ") { l ->
                "${pl.luki.frankenflasher.franken.UadList.short(l)} ${lvl.count { it?.removal == l }}" } + tr(" · brak w UAD ${lvl.count { it == null }}", " · not in UAD ${lvl.count { it == null }}", " · нет в UAD ${lvl.count { it == null }}"))
            val sel = debloatSet().toMutableSet()
            runOnUiThread {
                val labels = apps.mapIndexed { i, a ->
                    val e = lvl[i]
                    val desc = e?.description?.lineSequence()?.firstOrNull { it.isNotBlank() }?.let { if (it.length > 110) it.take(107) + "..." else it }
                    val trk = if (a.pkg?.let { it in pl.luki.frankenflasher.franken.UadList.TRACKING } == true) tr("  ·  logi/sledzenie", "  ·  logs/tracking", "  ·  логи/трекинг") else ""
                    "${a.name}  ·  [${pl.luki.frankenflasher.franken.UadList.short(e?.removal)}]$trk  ·  ${"%.1f".format(a.size / 1048576.0)} MB\n" +
                        "${a.pkg ?: "?"}  ·  ${a.image}/${a.path.substringBeforeLast('/')}" + (desc?.let { "\n$it" } ?: "")
                }
                val checked = apps.map { it.key in sel }.toBooleanArray()
                val recommended = apps.indices.filter { lvl[it]?.removal == "Recommended" }
                // pakiet logi/sledzenie dziala tez bez listy UAD (nazwy pakietow sa wbudowane)
                val tracking = apps.indices.filter { i -> apps[i].pkg?.let { it in pl.luki.frankenflasher.franken.UadList.TRACKING } == true }
                val mineFile = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/debloat_moje.txt")
                val mineSet = pl.luki.frankenflasher.franken.UadList.mine(mineFile)
                // "Moje": nazwa pakietu albo nazwa katalogu aplikacji
                val mine = apps.indices.filter { i -> apps[i].name in mineSet || apps[i].pkg?.let { it in mineSet } == true }
                val missing = mineSet.filter { e -> apps.none { it.name == e || it.pkg == e } }
                if (missing.isNotEmpty()) log(tr("debloat: z listy Moje nie ma w obrazach (${missing.size}): ", "debloat: Mine entries not in the images (${missing.size}): ", "debloat: записи «Мои», которых нет в образах (${missing.size}): ") + missing.joinToString())
                val actions = listOfNotNull(
                    if (uad.isEmpty()) null else tr("Zalecane (${recommended.size})", "Recommended (${recommended.size})", "Рекомендуемые (${recommended.size})") to { recommended.forEach { checked[it] = true } },
                    tr("Logi i sledzenie (${tracking.size})", "Logs & tracking (${tracking.size})", "Логи и трекинг (${tracking.size})") to { tracking.forEach { checked[it] = true } },
                    tr("Moje (${mine.size})", "Mine (${mine.size})", "Мои (${mine.size})") to { mine.forEach { checked[it] = true } },
                    tr("Zapisz zaznaczone jako Moje", "Save checked as Mine", "Сохранить отмеченные как «Мои»") to {
                        val sel = apps.indices.filter { checked[it] }.map { apps[it].pkg ?: apps[it].name }
                        // pozycje Moje, ktorych nie ma w tych obrazach (inny dawca), nie dalo sie odznaczyc - zostaja na liscie
                        val keep = missing.filter { it !in sel }
                        try { pl.luki.frankenflasher.franken.UadList.save(mineFile, sel + keep); log(tr("debloat: zapisano ${sel.size} pozycji jako Moje (FrankenFlasher/debloat_moje.txt)", "debloat: saved ${sel.size} entries as Mine (FrankenFlasher/debloat_moje.txt)", "debloat: сохранено записей как «Мои»: ${sel.size} (FrankenFlasher/debloat_moje.txt)") +
                            if (keep.isEmpty()) "" else tr(" + ${keep.size} spoza tych obrazow zostaje: ${keep.joinToString()}", " + ${keep.size} not in these images kept: ${keep.joinToString()}", " + ${keep.size} вне этих образов сохранено: ${keep.joinToString()}")) }
                        catch (e: Exception) { log(tr("debloat: nie udalo sie zapisac Moje: ${e.message}", "debloat: could not save Mine: ${e.message}", "debloat: не удалось сохранить «Мои»: ${e.message}")) }
                    },
                    tr("Odznacz wszystko", "Uncheck all", "Снять все отметки") to { checked.fill(false) })
                searchableMulti(tr("Zaznacz aplikacje do USUNIECIA (${apps.size})", "Check apps to REMOVE (${apps.size})", "Отметьте приложения для УДАЛЕНИЯ (${apps.size})"), labels, checked, {
                        apps.forEachIndexed { i, a -> if (checked[i]) sel += a.key else sel -= a.key }
                        prefs.edit().putString("debloat", sel.joinToString("\n")).apply()
                        val risky = apps.indices.filter { checked[it] && lvl[it]?.removal.let { r -> r == "Expert" || r == "Unsafe" } }
                        if (risky.isNotEmpty()) log(tr("UWAGA UAD-ng: zaznaczone Ekspert/NIEBEZPIECZNE: ", "WARNING UAD-ng: checked Expert/UNSAFE: ", "ВНИМАНИЕ UAD-ng: отмечены Expert/UNSAFE: ") +
                            risky.joinToString { "${apps[it].name} (${pl.luki.frankenflasher.franken.UadList.short(lvl[it]?.removal)})" } +
                            tr(" - mozliwy bootloop albo niedzialajace funkcje", " - possible bootloop or broken features", " - возможен бутлуп или неработающие функции"))
                        log(tr("debloat: do usuniecia ${apps.count { it.key in sel }}: ", "debloat: to remove ${apps.count { it.key in sel }}: ", "debloat: к удалению ${apps.count { it.key in sel }}: ") + apps.filter { it.key in sel }.joinToString { it.name } +
                            tr("\nUWAGA: nie usuwaj uslug systemowych (np. GmsCore, Phonesky, SystemUI, Launcher) - system moze sie nie uruchomic.",
                                "\nWARNING: do not remove system services (e.g. GmsCore, Phonesky, SystemUI, Launcher) - the system may not boot.",
                                "\nВНИМАНИЕ: не удаляйте системные службы (напр. GmsCore, Phonesky, SystemUI, Launcher) - система может не загрузиться."))
                    }, tr("Wyczysc wybor", "Clear selection", "Очистить выбор") to {
                        apps.forEach { sel -= it.key }
                        prefs.edit().putString("debloat", sel.joinToString("\n")).apply()
                        log(tr("debloat: wybor wyczyszczony", "debloat: selection cleared", "debloat: выбор очищен"))
                    }, actions)
            }
        }
    }

    /** Plik wybrany w selektorze jako zwykla sciezka (do odczytu w dowolnym miejscu) albo null. */
    private fun uriPath(uri: Uri): File? = try {
        val id = android.provider.DocumentsContract.getDocumentId(uri)
        val f = if (id.startsWith("raw:")) File(id.removePrefix("raw:")) else docIdToFile(id)
        f?.takeIf { it.isFile && it.canRead() }
    } catch (_: Exception) { null }

    /**
     * Wyciaganie aplikacji z pobranego obrazu partycji (system/system_ext/product/my_*.img; ext4, EROFS, takze sparse).
     * Lista jak przy debloacie (katalogi app/priv-app...), zaznaczone APK (z podzielonymi) do FrankenFlasher/apk/<obraz>/.
     */
    private fun apkFromImage(uri: Uri) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val src = uriSource(uri) ?: run { log(tr("Nie mozna odczytac pliku", "Cannot read file", "Не удаётся прочитать файл")); return }
        val label = src.name.substringBeforeLast('.').ifEmpty { "obraz" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val root = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/apk")
        val tmp = File(root, ".tmp")
        busy = true
        exec.execute {
            try {
                tmp.deleteRecursively(); tmp.mkdirs()
                var img = uriPath(uri)
                if (img == null) {
                    if (tmp.usableSpace < src.size + (256L shl 20)) throw java.io.IOException(tr("za malo miejsca na kopie obrazu", "not enough space to copy the image", "недостаточно места для копии образа"))
                    setStep(tr("Kopiowanie obrazu", "Copying image", "Копирование образа"))
                    val c = File(tmp, "in.img")
                    contentResolver.openInputStream(uri)!!.use { i -> c.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                    img = c
                }
                if (pl.luki.frankenflasher.franken.SparseRaw.isSparse(img)) {
                    val raw = File(tmp, "raw.img")
                    val need = pl.luki.frankenflasher.franken.SparseRaw.rawSize(img)
                    if (tmp.usableSpace < need + (256L shl 20)) throw java.io.IOException(tr("za malo miejsca na rozpakowanie sparse (${need shr 20} MB)", "not enough space to unpack sparse (${need shr 20} MB)", "недостаточно места для распаковки sparse (${need shr 20} МБ)"))
                    setStep(tr("Obraz sparse -> zwykly", "Sparse image -> raw", "Образ sparse -> обычный"))
                    pl.luki.frankenflasher.franken.SparseRaw.toRaw(img, raw) { d, t -> setProgress(d, t) }
                    log(tr("${src.name}: sparse -> zwykly obraz (${raw.length() shr 20} MB)", "${src.name}: sparse -> raw image (${raw.length() shr 20} MB)", "${src.name}: sparse -> обычный образ (${raw.length() shr 20} МБ)"))
                    img = raw
                }
                val ext4 = pl.luki.frankenflasher.franken.Ext4Reader.isExt4(img)
                val erofs = !ext4 && try { pl.luki.frankenflasher.franken.ErofsPatcher(img, readOnly = true).use { true } } catch (_: Exception) { false }
                if (!ext4 && !erofs) {
                    log(tr("${src.name}: to nie jest obraz ext4 ani EROFS. super.img i payload.bin najpierw rozpakuj (Franken: Rozpakuj OTA), potem wybierz system.img/product.img",
                        "${src.name}: not an ext4 or EROFS image. Unpack super.img / payload.bin first (Franken: Extract OTA), then pick system.img/product.img",
                        "${src.name}: это не образ ext4 и не EROFS. Сначала распакуйте super.img / payload.bin (Franken: Распаковать OTA), затем выберите system.img/product.img"))
                    tmp.deleteRecursively(); return@execute
                }
                setStep(tr("Szukanie aplikacji w obrazie...", "Scanning the image for apps...", "Поиск приложений в образе..."))
                val tools = pl.luki.frankenflasher.franken.erofsTools(this, ::log)
                val apps = pl.luki.frankenflasher.franken.Debloat(::log).scan(mapOf(label to img)) { i, apk -> apkPackageOf(tools, i, apk) }
                setStep(tr("Gotowe", "Done", "Готово"))
                log(tr("${src.name} (${if (ext4) "ext4" else "EROFS"}): aplikacji ${apps.size}", "${src.name} (${if (ext4) "ext4" else "EROFS"}): ${apps.size} apps", "${src.name} (${if (ext4) "ext4" else "EROFS"}): приложений ${apps.size}"))
                if (apps.isEmpty()) { tmp.deleteRecursively(); return@execute }
                val image = img
                runOnUiThread {
                    val labels = apps.map { a -> "${a.name}  ·  ${"%.1f".format(a.size / 1048576.0)} MB\n${a.pkg ?: "?"}  ·  ${a.path.substringBeforeLast('/')}" }
                    val checked = BooleanArray(apps.size)
                    searchableMulti(tr("Zaznacz aplikacje do wyciagniecia (${apps.size})", "Check apps to extract (${apps.size})", "Отметьте приложения для извлечения (${apps.size})"), labels, checked, {
                        val pick = apps.filterIndexed { i, _ -> checked[i] }
                        if (pick.isEmpty()) { tmp.deleteRecursively(); return@searchableMulti }
                        busy = true
                        exec.execute {
                            try { extractApks(image, ext4, pick, File(root, label)) }
                            catch (e: Exception) { log(tr("BLAD wyciagania APK: $e", "ERROR extracting APKs: $e", "ОШИБКА извлечения APK: $e")) }
                            finally { tmp.deleteRecursively(); busy = false; setStep(tr("Gotowe", "Done", "Готово")) }
                        }
                    })
                }
            } catch (e: Exception) {
                log(tr("BLAD wyciagania APK: $e", "ERROR extracting APKs: $e", "ОШИБКА извлечения APK: $e"))
                tmp.deleteRecursively()
            } finally { busy = false }
        }
    }

    private fun extractApks(img: File, ext4: Boolean, apps: List<pl.luki.frankenflasher.franken.Debloat.App>, outDir: File) {
        outDir.mkdirs()
        val tools = if (ext4) null else pl.luki.frankenflasher.franken.erofsTools(this, ::log)
        val reader = if (ext4) pl.luki.frankenflasher.franken.Ext4Reader(img) else null
        try {
            apps.forEachIndexed { k, a ->
                setStep(tr("APK ${k + 1}/${apps.size}: ${a.name}", "APK ${k + 1}/${apps.size}: ${a.name}", "APK ${k + 1}/${apps.size}: ${a.name}"))
                setProgress(k.toLong(), apps.size.toLong())
                val names = if (reader != null) reader.list(a.path).orEmpty().filter { it.endsWith(".apk") }
                    else pl.luki.frankenflasher.franken.ErofsPatcher(img, readOnly = true).use { p -> p.list(a.path).orEmpty().filter { it.type == 1 && it.name.endsWith(".apk") }.map { it.name } }
                if (names.isEmpty()) { log(tr("  ${a.name}: brak plikow APK", "  ${a.name}: no APK files", "  ${a.name}: нет файлов APK")); return@forEachIndexed }
                val split = names.size > 1
                val dir = if (split) File(outDir, a.name).apply { mkdirs() } else outDir
                val done = ArrayList<String>()
                for (n in names.sorted()) {
                    val dst = File(dir, if (split) n else "${a.name}.apk")
                    val ok = if (reader != null) dst.outputStream().buffered(1 shl 20).use { o -> reader.copyFile("${a.path}/$n", o) != null }
                        else tools!!.catTo(img, "${a.path}/$n", dst)
                    // sprawdzenie: APK to ZIP
                    val valid = ok && try { java.util.zip.ZipFile(dst).use { it.size() > 0 } } catch (_: Exception) { false }
                    if (valid) done += "${dst.name} (${"%.1f".format(dst.length() / 1048576.0)} MB)"
                    else { dst.delete(); log(tr("  ${a.name}/$n: BLAD odczytu", "  ${a.name}/$n: read ERROR", "  ${a.name}/$n: ОШИБКА чтения")) }
                }
                if (done.isNotEmpty()) log("  ${a.name}${a.pkg?.let { " ($it)" } ?: ""}: " + done.joinToString())
            }
            setProgress(apps.size.toLong(), apps.size.toLong())
            log(tr("APK zapisane w ${outDir.path}", "APKs saved to ${outDir.path}", "APK сохранены в ${outDir.path}"))
        } finally { reader?.close() }
    }

    /** Zbudowany Franken jako hybrid ZIP: firmware bazy + SYSTEM z wyniku, rozmiar super z folderu bazy. */
    private fun frankenHybrid() {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        val groups = (frankenGroups() ?: return).mapValues { it.value.toMutableList() }.toMutableMap()
        groups.values.flatten().firstOrNull { !it.isFile }?.let { log(tr("Brak pliku ${it.path} - zbuduj Franken ponownie", "Missing ${it.path} - build Franken again", "Отсутствует ${it.path} - соберите Franken заново")); return }
        // firmware miksu lezy w folderze bazy, z ktorej go zbudowano - to z niego bierzemy uklad, model i ARB
        val base = listOf("BOOTLOADER", "CRITICAL", "MODEM", "EXTRA").firstNotNullOfOrNull { groups[it]?.firstOrNull()?.parentFile?.parentFile } ?: frBase
        if (base == null) { log(tr("Wybierz folder bazy (Neo 8)", "Pick the base folder (Neo 8)", "Выберите папку базы (Neo 8)")); return }
        if (!hasAllFiles()) { requestAllFiles(); return }
        val typed = superEdit.text.toString().trim().toLongOrNull()?.takeIf { it > 0 }
        val size = typed
            ?: prefs.getLong("superSize", 0L).takeIf { it > 0 && !File(base, "super_def.json").isFile && !File(base, "super_groups.txt").isFile }?.also {
                log(tr("super: rozmiar zapamietany z telefonu: $it B", "super: size remembered from the phone: $it B", "super: размер запомнен с телефона: $it Б"))
            }
        val sizeFrom = if (typed != null) tr("wpisany recznie", "entered manually", "введён вручную")
            else tr("odczytany z telefonu (getvar partition-size:super)", "read from the phone (getvar partition-size:super)", "прочитан с телефона (getvar partition-size:super)")
        val keepRec = opt.keepRecovery
        val chain = opt.flashBootChain
        if (size == null && !File(base, "super_def.json").isFile && !File(base, "super_groups.txt").isFile) {
            log(tr("Folder bazy nie ma super_groups.txt ani super_def.json - rozpakuj baze w tej aplikacji (zakladka OTA), wpisz rozmiar super (Neo 8: 18790481920) albo raz podlacz telefon (Polacz)",
                "Base folder has no super_groups.txt or super_def.json - extract the base in this app (OTA tab), enter the super size (Neo 8: 18790481920) or connect the phone once (Connect)",
                "В папке базы нет super_groups.txt или super_def.json - распакуйте базу в этом приложении (вкладка OTA), введите размер super (Neo 8: 18790481920) или один раз подключите телефон («Подключить»)"))
            return
        }
        busy = true
        exec.execute {
            try {
                setStep(tr("Budowanie Franken hybrid ZIP", "Building Franken hybrid ZIP", "Сборка гибридного ZIP Franken"))
                val t0 = System.currentTimeMillis()
                val zip = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/Franken_hybrid.zip")
                val sys = groups["SYSTEM"].orEmpty().associateBy { it.name.removeSuffix(".img") }
                groups["SYSTEM"] = debloatTool().apply(sys, debloatSet(), debloatWork(), ::setStep).values.toMutableList()
                // Franken zawsze wymaga wylaczonej weryfikacji: obrazy dawcy i poprawione nie pasuja do vbmeta bazy
                pl.luki.frankenflasher.franken.HybridZip(::log, ::setProgress).build(groups, base, size, vbmetaOff(true), zip, keepRec, sizeFrom, chain, phoneOf(base), mix = true)
                log(tr("Recovery (TWRP/AERA/OrangeFox): Install -> FrankenFlasher/${zip.name}, potem Format Data (zmiana systemu). Gotowe w ${(System.currentTimeMillis() - t0) / 1000} s",
                    "Recovery (TWRP/AERA/OrangeFox): Install -> FrankenFlasher/${zip.name}, then Format Data (system change). Done in ${(System.currentTimeMillis() - t0) / 1000} s",
                    "Recovery (TWRP/AERA/OrangeFox): Install -> FrankenFlasher/${zip.name}, затем Format Data (смена системы). Готово за ${(System.currentTimeMillis() - t0) / 1000} с"))
                setStep(tr("Franken hybrid ZIP gotowy", "Franken hybrid ZIP ready", "Гибридный ZIP Franken готов"))
            } catch (e: Exception) {
                log(tr("BLAD Franken hybrid: $e", "Franken hybrid ERROR: $e", "ОШИБКА гибридного Franken: $e")); setStep(tr("BLAD Franken hybrid", "Franken hybrid ERROR", "ОШИБКА гибридного Franken"))
            } finally { debloatWork().deleteRecursively(); busy = false; setProgress(0, 0) }
        }
    }

    private var bootChainSwitch: android.widget.Switch? = null

    /** Wlaczenie lancucha startowego: co to znaczy i kiedy konczy sie trybem 9008. Bez zgody przelacznik wraca. */
    private fun confirmBootChain() {
        fun off() { bootChainSwitch?.isChecked = false }
        AlertDialog.Builder(this).setTitle(tr("Wgrywać łańcuch startowy?", "Flash the boot chain?", "Прошивать цепочку загрузки?"))
            .setMessage(tr(
                "To część firmware, z której startuje sam bootloader: xbl, tz, hyp, abl i podobne. Miks jej nie potrzebuje.\n\n" +
                    "Zły obraz albo niższy ARB niż w telefonie kończy się trybem 9008, bez fastboota. Wyższy ARB zostaje w telefonie na stałe.\n\n" +
                    "Aplikacja wgra ją tylko w komplecie. Hybrid ZIP porówna ARB z telefonem w recovery; przez OTG i na PC tego sprawdzić się nie da.",
                "This is the firmware the bootloader itself starts from: xbl, tz, hyp, abl and similar. A mix does not need it.\n\n" +
                    "A wrong image, or an ARB lower than the phone's, ends in 9008 mode without fastboot. A higher ARB stays in the phone for good.\n\n" +
                    "The app flashes it only as a full set. The hybrid ZIP compares ARB with the phone in recovery; over OTG and on a PC this cannot be checked.",
                "Это часть прошивки, с которой запускается сам загрузчик: xbl, tz, hyp, abl и подобные. Миксу она не нужна.\n\n" +
                    "Неверный образ или ARB ниже, чем в телефоне, - это режим 9008 без fastboot. Более высокий ARB останется навсегда.\n\n" +
                    "Приложение прошивает её только целиком. Гибридный ZIP сравнит ARB с телефоном в recovery; через OTG и на ПК это проверить нельзя."))
            .setPositiveButton(tr("Włącz", "Enable", "Включить"), null)
            .setNegativeButton(tr("Zostaw z telefonu", "Keep the phone's", "Оставить как в телефоне")) { _, _ -> off() }
            .setOnCancelListener { off() }.show()
    }

    /** Telefon, dla ktorego jest firmware w [base]; null = nie odczytano (instalator tylko ostrzeze). */
    private fun phoneOf(base: File): pl.luki.frankenflasher.franken.PhoneId? {
        val id = try {
            pl.luki.frankenflasher.franken.Franken(base, base, base, File(filesDir, "franken_work"), pl.luki.frankenflasher.franken.erofsTools(this, ::log), ::log).phoneId()
        } catch (e: Exception) { log("${base.name}: $e"); null }
        log(if (id != null) tr("Instalator sprawdzi telefon: ${id.label}", "The installer will check the phone: ${id.label}", "Установщик проверит телефон: ${id.label}")
            else tr("Nie odczytano modelu telefonu z bazy - instalator go nie sprawdzi", "Phone model not found in the base - the installer cannot check it", "Модель телефона в базе не найдена - установщик её не проверит"))
        return id
    }

    /** vbmeta: wylaczona weryfikacja, gdy uzytkownik tak ustawil albo obrazy sa zmienione (Franken, debloat). */
    private fun vbmetaOff(modified: Boolean): Boolean {
        if (modified && !opt.disableVbmeta) log(tr("vbmeta: obrazy zmienione (Franken/debloat) - weryfikacja wylaczona mimo ustawienia, inaczej telefon by sie nie uruchomil",
            "vbmeta: images modified (Franken/debloat) - verification disabled despite the setting, otherwise the phone would not boot",
            "vbmeta: образы изменены (Franken/debloat) - проверка отключена вопреки настройке, иначе телефон не загрузится"))
        return opt.disableVbmeta || modified
    }

    private fun flashFranken() {
        val fw = frResult ?: run { log(tr("Najpierw nacisnij Zbuduj Franken", "Tap Build Franken first", "Сначала нажмите «Собрать Franken»")); return }
        flashFolder(fw, "Flash Franken", settings = opt.copy(disableVbmeta = vbmetaOff(true)))
    }

    private fun erofsExtractTest(uri: Uri) {
        val write = erofsWriteTest
        Thread {
            try {
                val t = pl.luki.frankenflasher.franken.erofsTools(this, ::log)
                val work = File(getExternalFilesDir(null), "franken_test").apply { deleteRecursively(); mkdirs() }
                val img = File(work, "in.img")
                setStep(tr("Kopiowanie obrazu", "Copying image", "Копирование образа"))
                contentResolver.openInputStream(uri)!!.use { i -> img.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                if (write) {
                    setStep(tr("Zapis testowy do kopii", "Test write to copy", "Тест записи в копию"))
                    val before = img.length()
                    pl.luki.frankenflasher.franken.ErofsPatcher(img).use { p ->
                        val dir = listOf("etc", "").first { it.isEmpty() || p.lookup(it) != null }
                        val path = (if (dir.isEmpty()) "" else "$dir/") + "franken_test.txt"
                        p.putFile(path, "Franken Flasher test\n".toByteArray())
                        log(tr("Dodano /$path, dopisano ${p.commit()} B (obraz ${before / 1024} KB -> ${img.length() / 1024} KB)", "Added /$path, appended ${p.commit()} B (image ${before / 1024} KB -> ${img.length() / 1024} KB)", "Добавлен /$path, дописано ${p.commit()} Б (образ ${before / 1024} КБ -> ${img.length() / 1024} КБ)"))
                    }
                    pl.luki.frankenflasher.franken.ErofsPatcher(img).use { p ->
                        val n = p.lookup("etc/franken_test.txt") ?: p.lookup("franken_test.txt")
                        if (n != null) log(tr("Etykieta nowego pliku: ", "New file label: ", "Метка нового файла: ") + p.xattrs(p.inode(n)).joinToString())
                    }
                    log(tr("fsck.erofs zmienionego obrazu:", "fsck.erofs of modified image:", "fsck.erofs изменённого образа:"))
                    log("kod fsck: " + t.run(t.fsck.path, img.path))
                }
                log(tr("Obraz: ${img.length() / (1 shl 20)} MB -> wypakowanie", "Image: ${img.length() / (1 shl 20)} MB -> extracting", "Образ: ${img.length() / (1 shl 20)} МБ -> распаковка"))
                setStep(tr("Wypakowanie EROFS", "Extracting EROFS", "Распаковка EROFS"))
                val t0 = System.currentTimeMillis()
                val out = File(work, "out")
                val rc = t.extract(img, out)
                var files = 0; var bytes = 0L
                out.walkTopDown().forEach { if (it.isFile) { files++; bytes += it.length() } }
                log(tr("kod $rc, plikow: $files, ${bytes / (1 shl 20)} MB, ${(System.currentTimeMillis() - t0) / 1000} s", "code $rc, files: $files, ${bytes / (1 shl 20)} MB, ${(System.currentTimeMillis() - t0) / 1000} s", "код $rc, файлов: $files, ${bytes / (1 shl 20)} МБ, ${(System.currentTimeMillis() - t0) / 1000} с"))
                log("Folder: ${out.path}")
                setStep(tr("Gotowe", "Done", "Готово"))
            } catch (e: Exception) { log("BLAD: ${e.message}") }
        }.start()
    }

    // ---------------- Flash ----------------

    @Suppress("DEPRECATION")
    private fun pickImage() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(i, REQ_IMAGE)
    }

    @Deprecated("Activity API")
    // ---------------------------------------------------------------- obraz .img na TEN telefon (root)

    /** Polecenie przez su: kod wyjscia i wyjscie (stdout+stderr). */
    private fun su(cmd: String, timeoutSec: Long = 120): Pair<Int, String> {
        val p = try { ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start() } catch (e: Exception) { return -1 to (e.message ?: "su") }
        val out = StringBuilder()
        val t = Thread { try { p.inputStream.bufferedReader().forEachLine { synchronized(out) { out.appendLine(it) } } } catch (_: Exception) {} }.apply { start() }
        try { p.outputStream.close() } catch (_: Exception) {}
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroy(); return -2 to "timeout" }
        t.join(3000)
        return p.exitValue() to synchronized(out) { out.toString().trim() }
    }

    /** Odczyt przez su (np. cat partycji) prosto do pliku i/lub sumy, bez plikow roota po drodze. */
    private fun suRead(cmd: String, to: File?, md: java.security.MessageDigest?, expect: Long, what: String): Long {
        val p = ProcessBuilder("su", "-c", cmd).start()
        val err = StringBuilder()
        val t = Thread { try { p.errorStream.bufferedReader().forEachLine { synchronized(err) { err.appendLine(it) } } } catch (_: Exception) {} }.apply { start() }
        try { p.outputStream.close() } catch (_: Exception) {}
        var n = 0L; var shown = -1L
        val o = to?.outputStream()
        try {
            p.inputStream.use { i ->
                val b = ByteArray(1 shl 20)
                while (true) {
                    val k = i.read(b); if (k < 0) break
                    o?.write(b, 0, k); md?.update(b, 0, k); n += k
                    if (expect > 0) { val pc = n * 100 / expect; if (pc != shown) { shown = pc; setStep("$what: $pc%") } }
                }
            }
        } finally { o?.close() }
        p.waitFor(); t.join(3000)
        if (p.exitValue() != 0) throw java.io.IOException("$what: su ${p.exitValue()} ${synchronized(err) { err.toString().trim() }}")
        return n
    }

    private fun flashImgPicked(uri: Uri) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        busy = true
        exec.execute {
            try {
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "obraz.img"
                setStep(tr("Obraz: sprawdzanie roota...", "Image: checking root...", "Образ: проверка root..."))
                val (rc, id) = su("id", 30)
                if (rc != 0 || !id.contains("uid=0")) throw java.io.IOException(tr(
                    "brak roota (su: $rc ${id.take(80)}) - w APatch/Magisk/KernelSU zezwol Franken Flasherowi na root. Bez roota obraz wgrasz z recovery albo fastboot (Franken na drugim telefonie)",
                    "no root (su: $rc ${id.take(80)}) - allow Franken Flasher in APatch/Magisk/KernelSU. Without root flash the image from recovery or fastboot (Franken on a second phone)",
                    "нет root (su: $rc ${id.take(80)}) - разрешите Franken Flasher в APatch/Magisk/KernelSU. Без root прошейте образ из recovery или fastboot (Franken на втором телефоне)"))
                val img = File(cacheDir, "flash_img.bin")
                setStep(tr("Obraz: kopiowanie $name...", "Image: copying $name...", "Образ: копирование $name..."))
                val md = java.security.MessageDigest.getInstance("SHA-256")
                contentResolver.openInputStream(uri)!!.use { i -> img.outputStream().use { o ->
                    val b = ByteArray(1 shl 20); while (true) { val k = i.read(b); if (k < 0) break; o.write(b, 0, k); md.update(b, 0, k) } } }
                val sha = md.digest().joinToString("") { "%02x".format(it) }
                val dir = listOf("/dev/block/by-name", "/dev/block/bootdevice/by-name").firstOrNull { su("[ -d $it ]", 20).first == 0 }
                    ?: throw java.io.IOException(tr("brak /dev/block/by-name", "no /dev/block/by-name", "нет /dev/block/by-name"))
                val parts = su("cd $dir && for p in *; do echo \"${'$'}p ${'$'}(blockdev --getsize64 ${'$'}p 2>/dev/null)\"; done", 60).second.lines()
                    .mapNotNull { l -> l.trim().split(' ').takeIf { it.size == 2 }?.let { it[0] to (it[1].toLongOrNull() ?: 0L) } }.toMap()
                val slot = pl.luki.frankenflasher.perf.Perf.getProp("ro.boot.slot_suffix")
                log(tr("Obraz: $name (${img.length() / 1024} KB, sha256 ${sha.take(16)}...), partycji: ${parts.size}, aktywny slot: ${slot.ifEmpty { "brak (bez A/B)" }}",
                    "Image: $name (${img.length() / 1024} KB, sha256 ${sha.take(16)}...), partitions: ${parts.size}, active slot: ${slot.ifEmpty { "none (no A/B)" }}",
                    "Образ: $name (${img.length() / 1024} КБ, sha256 ${sha.take(16)}...), разделов: ${parts.size}, активный слот: ${slot.ifEmpty { "нет (без A/B)" }}"))
                // grupy bez _a/_b; bez partycji z danymi egzemplarza (persist, modemst, userdata, super...)
                // i bez lancucha startowego (xbl, abl, tz...) - na dzialajacym telefonie zly obraz = brak startu, czesto tylko EDL
                val all = parts.keys.filter { pl.luki.frankenflasher.franken.RootFlash.safeName(it) }
                    .groupBy { it.removeSuffix("_a").removeSuffix("_b") }
                    .filterKeys { !pl.luki.frankenflasher.franken.ServicePackage.neverFlash(it) }
                val chain = all.keys.filter { pl.luki.frankenflasher.franken.RootFlash.bootChain(it) }.sorted()
                val groups = all.filterKeys { it !in chain }
                if (chain.isNotEmpty()) log(tr("Obraz: lancuch startowy pominiety (${chain.joinToString()}) - na tym telefonie nie wgrywam, tylko kompletem przez fastboot z drugiego telefonu",
                    "Image: boot chain hidden (${chain.joinToString()}) - never flashed on this phone, only as a full set via fastboot from a second phone",
                    "Образ: цепочка загрузки скрыта (${chain.joinToString()}) - на этом телефоне не прошивается, только комплектом через fastboot со второго телефона"))
                val fb = name.substringBeforeLast('.').lowercase()
                val order = groups.keys.sortedWith(compareBy<String>({ b -> when { fb == b -> 0; fb.startsWith(b) || fb.contains(b) -> 1; else -> 2 } }, { it.length * -1 }, { it }))
                runOnUiThread { flashChoosePart(img, name, sha, dir, parts, groups, order, slot) }
            } catch (e: Exception) {
                log(tr("Obraz: ${e.message ?: e}", "Image: ${e.message ?: e}", "Образ: ${e.message ?: e}")); setStep(tr("BLAD", "ERROR", "ОШИБКА"))
                busy = false
            }
        }
    }

    private fun flashChoosePart(img: File, name: String, sha: String, dir: String, parts: Map<String, Long>, groups: Map<String, List<String>>, order: List<String>, slot: String) {
        val labels = order.map { b ->
            val ab = groups[b]!!.filter { it != b }.map { it.takeLast(2) }.sorted()
            val sz = parts[groups[b]!!.first()] ?: 0
            b + (if (ab.isNotEmpty()) " (${ab.joinToString("/")})" else "") + " · " + (if (sz >= 1 shl 20) "${sz shr 20} MB" else "${sz shr 10} KB") +
                (if (sz in 1 until img.length()) " · " + tr("ZA MALA", "TOO SMALL", "МАЛ") else "")
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle(tr("Gdzie wgrac $name (${img.length() / 1024} KB)?", "Where to flash $name (${img.length() / 1024} KB)?", "Куда прошить $name (${img.length() / 1024} КБ)?"))
            .setItems(labels) { _, i ->
                val b = order[i]; val g = groups[b]!!
                val a = "${b}_a"; val bb = "${b}_b"
                if (a in g && bb in g) {
                    val other = if (slot == "_b") "_a" else "_b"; val cur = slot.ifEmpty { "_a" }
                    AlertDialog.Builder(this).setTitle(tr("Slot dla $b (aktywny: $cur)", "Slot for $b (active: $cur)", "Слот для $b (активный: $cur)"))
                        .setItems(arrayOf(tr("aktywny ($b$cur) - zadziala po restarcie", "active ($b$cur) - takes effect after reboot", "активный ($b$cur) - после перезагрузки"),
                            tr("drugi ($b$other)", "other ($b$other)", "другой ($b$other)"), tr("oba", "both", "оба"))) { _, k ->
                            flashCheck(img, name, sha, dir, parts, when (k) { 0 -> listOf(b + cur); 1 -> listOf(b + other); else -> listOf(b + cur, b + other) })
                        }.setNegativeButton(tr("Anuluj", "Cancel", "Отмена")) { _, _ -> busy = false }.setOnCancelListener { busy = false }.show()
                } else flashCheck(img, name, sha, dir, parts, listOf(g.first()))
            }
            .setNegativeButton(tr("Anuluj", "Cancel", "Отмена")) { _, _ -> busy = false }.setOnCancelListener { busy = false }.show()
    }

    /** Sprawdzenia przed zapisem (rozmiar, zamontowanie, ARB) w tle, potem potwierdzenie. */
    /** Prawdziwe urzadzenie partycji [t] po sprawdzeniu tozsamosci (PARTNAME, nie zamontowana, nie w uzyciu, rozmiar). */
    private fun rootTarget(dir: String, t: String, size: Long): String {
        val rf = pl.luki.frankenflasher.franken.RootFlash
        if (!rf.safeName(t) || pl.luki.frankenflasher.franken.ServicePackage.neverFlash(t) || rf.bootChain(t))
            throw java.io.IOException(tr("$t: tej partycji nie wgrywam na dzialajacym telefonie", "$t: this partition is never flashed on the running phone", "$t: этот раздел не прошивается на работающем телефоне"))
        val p = rf.parseProbe(su(rf.probeScript("$dir/$t"), 30).second)
        rf.problems(p, t, size).firstOrNull()?.let { throw java.io.IOException(it) }
        return p.real
    }

    private fun flashCheck(img: File, name: String, sha: String, dir: String, parts: Map<String, Long>, targets: List<String>) {
        exec.execute {
            try {
                val reals = LinkedHashMap<String, String>()
                for (t in targets) {
                    val sz = parts[t] ?: 0L
                    if (sz <= 0) throw java.io.IOException(tr("$t: nieznany rozmiar partycji", "$t: unknown partition size", "$t: неизвестный размер раздела"))
                    if (img.length() > sz) throw java.io.IOException(tr("$name (${img.length()} B) jest wiekszy niz $t ($sz B)", "$name (${img.length()} B) is larger than $t ($sz B)", "$name (${img.length()} Б) больше, чем $t ($sz Б)"))
                    reals[t] = rootTarget(dir, t, sz)
                }
                // podpisany obraz Qualcomma: ARB nizszy niz w telefonie = zablokowany telefon
                val arbNew = pl.luki.frankenflasher.franken.ServicePackage.arbIndex(img)
                var arbNote = ""
                if (arbNew != null) {
                    val cur = File(cacheDir, "flash_cur.bin")
                    try {
                        suRead("cat ${reals.getValue(targets.first())}", cur, null, parts[targets.first()] ?: 0, tr("ARB: odczyt ${targets.first()}", "ARB: reading ${targets.first()}", "ARB: чтение ${targets.first()}"))
                        val arbCur = pl.luki.frankenflasher.franken.ServicePackage.arbIndex(cur)
                        if (arbCur == null) throw java.io.IOException(tr("${targets.first()}: nie odczytano ARB obrazu w telefonie - nie wgrywam podpisanego obrazu (ARB $arbNew) w ciemno",
                            "${targets.first()}: could not read the phone's ARB - not flashing a signed image (ARB $arbNew) blindly", "${targets.first()}: не прочитан ARB в телефоне - подписанный образ (ARB $arbNew) не прошиваю вслепую"))
                        if (arbNew < arbCur) throw java.io.IOException(tr("ARB obrazu $arbNew < $arbCur w telefonie - zablokowalby telefon, nie wgrywam", "image ARB $arbNew < phone $arbCur - would brick the phone, not flashing", "ARB образа $arbNew < $arbCur в телефоне - окирпичит телефон, не прошиваю"))
                        arbNote = "\nARB: $arbNew (" + tr("w telefonie", "on the phone", "в телефоне") + " $arbCur)"
                    } finally { cur.delete() }
                }
                runOnUiThread {
                    AlertDialog.Builder(this).setTitle(tr("Wgrac obraz?", "Flash the image?", "Прошить образ?"))
                        .setMessage(tr("$name (${img.length() / 1024} KB, sha256 ${sha.take(16)}...)\n-> ${targets.joinToString { "$dir/$it (${reals[it]})" }}$arbNote\n\n" +
                            "Najpierw kopia partycji do FrankenFlasher/backup. Zapis jednym poleceniem roota: tuz przed nim ponowne sprawdzenie partycji i obrazu, po nim suma odczytana z nosnika. Zly obraz na aktywnym slocie moze zatrzymac start telefonu - " +
                            "kopie wgrasz tym samym przyciskiem (z rootem) albo fastbootem z drugiego telefonu.",
                            "$name (${img.length() / 1024} KB, sha256 ${sha.take(16)}...)\n-> ${targets.joinToString { "$dir/$it (${reals[it]})" }}$arbNote\n\n" +
                            "First a partition backup to FrankenFlasher/backup. Written in one root command: the partition and image are re-checked right before, the checksum is read back from the storage after. A bad image on the active slot may stop the phone from booting - " +
                            "flash the backup with the same button (with root) or with fastboot from a second phone.",
                            "$name (${img.length() / 1024} КБ, sha256 ${sha.take(16)}...)\n-> ${targets.joinToString { "$dir/$it (${reals[it]})" }}$arbNote\n\n" +
                            "Сначала копия раздела в FrankenFlasher/backup. Запись одной командой root: прямо перед ней повторная проверка раздела и образа, после - сумма, прочитанная с носителя. Плохой образ в активном слоте может помешать загрузке - " +
                            "копию прошейте этой же кнопкой (с root) или fastboot со второго телефона."))
                        .setPositiveButton(tr("Wgraj", "Flash", "Прошить")) { _, _ -> flashDo(img, name, sha, dir, parts, targets) }
                        .setNegativeButton(tr("Anuluj", "Cancel", "Отмена")) { _, _ -> busy = false }.setOnCancelListener { busy = false }.show()
                }
            } catch (e: Exception) {
                log(tr("Obraz: ${e.message ?: e}", "Image: ${e.message ?: e}", "Образ: ${e.message ?: e}")); setStep(tr("BLAD", "ERROR", "ОШИБКА"))
                busy = false
            }
        }
    }

    private fun flashDo(img: File, name: String, sha: String, dir: String, parts: Map<String, Long>, targets: List<String>) {
        exec.execute {
            try {
                val bdir = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/backup").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
                for (t in targets) {
                    val size = parts[t] ?: throw java.io.IOException(tr("$t: nieznany rozmiar partycji", "$t: unknown partition size", "$t: неизвестный размер раздела"))
                    val real = rootTarget(dir, t, size)
                    val bak = File(bdir, "$t-$ts.img")
                    val bmd = java.security.MessageDigest.getInstance("SHA-256")
                    val n = suRead("cat $real", bak, bmd, size, tr("Kopia $t", "Backup $t", "Копия $t"))
                    if (n != size) throw java.io.IOException(tr("kopia $t niepelna ($n z $size B) - nie zapisuje", "backup of $t incomplete ($n of $size B) - not writing", "копия $t неполная ($n из $size Б) - не записываю"))
                    val bakSha = bmd.digest().joinToString("") { "%02x".format(it) }
                    log(tr("Obraz: kopia $t -> FrankenFlasher/backup/${bak.name} (${n / 1024} KB)", "Image: backup $t -> FrankenFlasher/backup/${bak.name} (${n / 1024} KB)", "Образ: копия $t -> FrankenFlasher/backup/${bak.name} (${n / 1024} КБ)"))
                    setStep(tr("Zapis $t: kontrola, zapis, suma z nosnika...", "Writing $t: check, write, read-back checksum...", "Запись $t: проверка, запись, сумма с носителя..."))
                    // jedno uruchomienie su: tozsamosc i stan partycji, plik obrazu, partycja bez zmian od kopii, dd, SHA-256 z nosnika
                    val (rc, out) = su(pl.luki.frankenflasher.franken.RootFlash.writeScript(img.absolutePath, "$dir/$t", t, size, img.length(), sha, bakSha), 900)
                    val ok = out.lines().lastOrNull { it.startsWith("OK ") }
                    if (rc != 0 || ok == null) {
                        val err = out.lines().lastOrNull { it.startsWith("ERR ") }
                        if (err != null && err.startsWith("ERR PRZED ")) throw java.io.IOException(tr("$t: ${err.removePrefix("ERR PRZED ")} - nic nie zapisano",
                            "$t: ${err.removePrefix("ERR PRZED ")} - nothing written", "$t: ${err.removePrefix("ERR PRZED ")} - ничего не записано"))
                        val why = err?.removePrefix("ERR ZAPIS ")?.removePrefix("ERR PO ") ?: "su $rc: ${out.takeLast(300)}"
                        throw java.io.IOException(tr("$t: $why - partycja mogla zostac zmieniona, wgraj kopie ${bak.name}",
                            "$t: $why - the partition may have changed, flash the backup ${bak.name}", "$t: $why - раздел мог измениться, прошейте копию ${bak.name}"))
                    }
                    log(tr("Obraz: $name -> $t OK (SHA-256 odczytane z nosnika zgodne)", "Image: $name -> $t OK (SHA-256 read back from storage matches)", "Образ: $name -> $t OK (SHA-256, прочитанный с носителя, совпадает)"))
                }
                setStep(tr("Obraz wgrany - zadziala po restarcie", "Image flashed - takes effect after reboot", "Образ прошит - после перезагрузки"))
            } catch (e: Exception) {
                log(tr("Obraz: ${e.message ?: e}", "Image: ${e.message ?: e}", "Образ: ${e.message ?: e}")); setStep(tr("BLAD", "ERROR", "ОШИБКА"))
            } finally { img.delete(); busy = false }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SAVE_LOG && resultCode == RESULT_OK) {
            data?.data?.let { u ->
                try {
                    contentResolver.openOutputStream(u)?.use { it.write(logView.text.toString().toByteArray()) }
                    log(tr("Log zapisany", "Log saved", "Лог сохранён"))
                } catch (e: Exception) { log(tr("Nie zapisano logu: ${e.message}", "Log not saved: ${e.message}", "Лог не сохранён: ${e.message}")) }
            }
            return
        }
        if (requestCode == REQ_FIRMWARE && resultCode == RESULT_OK) { data?.data?.let { loadFirmware(it) }; return }
        if (requestCode == REQ_FLASH_IMG && resultCode == RESULT_OK) { data?.data?.let { flashImgPicked(it) }; return }
        if (requestCode == REQ_OTA && resultCode == RESULT_OK) {
            data?.data?.let { u ->
                otaUri = u
                otaName = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "payload.bin"
                try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                prefs.edit().putString("otaUri", u.toString()).putString("otaName", otaName).apply()
                updateOtaView()
            }
            return
        }
        if (requestCode == REQ_OTA_OUT && resultCode == RESULT_OK) {
            data?.data?.let { u ->
                try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
                otaOut = u
                prefs.edit().putString("otaOut", u.toString()).apply()
                updateOtaView()
            }
            return
        }
        if ((requestCode == REQ_FR_BASE || requestCode == REQ_FR_DONOR) && resultCode == RESULT_OK) {
            val u = data?.data ?: return
            val f = treeToFile(u)
            if (f == null || !f.isDirectory) { log(tr("Nie moge zamienic folderu na sciezke - wybierz folder w pamieci wewnetrznej", "Cannot map folder to a path - pick a folder in internal storage", "Не удаётся определить путь папки - выберите папку во внутренней памяти")); return }
            if (!File(f, "SYSTEM").isDirectory) log(tr("UWAGA: brak podfolderu SYSTEM w ${f.path}", "WARNING: no SYSTEM subfolder in ${f.path}", "ВНИМАНИЕ: нет подпапки SYSTEM в ${f.path}"))
            if (requestCode == REQ_FR_BASE) { frBase = f; frBaseView.text = f.path.removePrefix("/storage/emulated/0/") } else { frDonor = f; frDonorView.text = f.path.removePrefix("/storage/emulated/0/") }
            frResult = null
            saveFranken(null)
            return
        }
        if (requestCode == REQ_SUPER_OTA && resultCode == RESULT_OK) {
            val zu = data?.data ?: return
            val folder = superFolder ?: prefs.getString("fwTree", null)?.let { treeToFile(Uri.parse(it)) } ?: return
            exec.execute {
                try {
                    val found = contentResolver.openFileDescriptor(zu, "r")?.use { pfd ->
                        val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
                        pl.luki.frankenflasher.ota.ZipLocator.readEntry(ch) { n -> n.contains("META/") && n.substringAfterLast('/').startsWith("super_def") && n.endsWith(".json") }
                    }
                    if (found != null) {
                        File(folder, "super_def.json").writeBytes(found.second)
                        log(tr("Zapisano super_def.json z OTA (${found.first})", "Saved super_def.json from OTA (${found.first})", "super_def.json сохранён из OTA (${found.first})"))
                    } else {
                        // brak META/super_def.json (OTA OPPO/realme) - grupy partycji z naglowka payload.bin
                        val groups = contentResolver.openFileDescriptor(zu, "r")?.use { pfd ->
                            val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
                            val base = pl.luki.frankenflasher.ota.ZipLocator.findStored(ch, "payload.bin") ?: 0L
                            pl.luki.frankenflasher.ota.PayloadParser.parse(ch, base).groups
                        }.orEmpty()
                        if (groups.isEmpty()) { log(tr("W tym pliku nie ma ukladu super (ani META/super_def.json, ani grup w payload)", "No super layout in this file (no META/super_def.json, no payload groups)", "В этом файле нет разметки super (нет META/super_def.json, нет групп payload)")); return@execute }
                        File(folder, "super_groups.txt").writeText(groups.joinToString("\n") { g -> "${g.name} ${g.size} ${g.partitions.joinToString(",")}" } + "\n")
                        log(tr("Uklad super z payload.bin: ${groups.joinToString { "${it.name} ${it.size / (1 shl 20)} MB" }}", "Super layout from payload.bin: ${groups.joinToString { "${it.name} ${it.size / (1 shl 20)} MB" }}", "Разметка super из payload.bin: ${groups.joinToString { "${it.name} ${it.size / (1 shl 20)} МБ" }}"))
                    }
                    runOnUiThread { buildSuperFlasher(superHybrid) }
                } catch (e: Exception) { log("super_def: $e") }
            }
            return
        }
        if (requestCode == REQ_EROFS_TEST && resultCode == RESULT_OK) {
            data?.data?.let { erofsExtractTest(it) }
            return
        }
        if (requestCode == REQ_ARB_REF) {
            val t = arbTarget
            if (resultCode == RESULT_OK && t != null) data?.data?.let { u ->
                val f = treeToFile(u)
                if (f == null || !f.isDirectory) log(tr("Nie moge zamienic folderu na sciezke - wybierz folder w pamieci wewnetrznej", "Cannot map folder to a path - pick a folder in internal storage", "Не удаётся определить путь папки - выберите папку во внутренней памяти"))
                else arbRecheck(t, f, null)
            }
            return
        }
        if (requestCode == REQ_ARB_ZIP) {
            val t = arbTarget
            if (resultCode == RESULT_OK && t != null) data?.data?.let { u -> arbRecheck(t, null, u) }
            return
        }
        if (requestCode == REQ_EDL_DIR) {
            if (resultCode == RESULT_OK) data?.data?.let { u ->
                val f = treeToFile(u)
                if (f == null || !f.isDirectory) log(tr("Nie moge zamienic folderu na sciezke - wybierz folder w pamieci wewnetrznej", "Cannot map folder to a path - pick a folder in internal storage", "Не удаётся определить путь папки - выберите папку во внутренней памяти"))
                else edlFolderToBase(f)
            }
            return
        }
        if (requestCode == REQ_SERVICE) {
            if (resultCode == RESULT_OK) data?.data?.let { u ->
                val f = treeToFile(u)
                if (f == null || !f.isDirectory) log(tr("Nie moge zamienic folderu na sciezke - wybierz folder w pamieci wewnetrznej", "Cannot map folder to a path - pick a folder in internal storage", "Не удаётся определить путь папки - выберите папку во внутренней памяти"))
                else servicePackage(f)
            }
            return
        }
        if (requestCode == REQ_EXTRA_APK) {
            if (resultCode == RESULT_OK && data != null) {
                val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
                Thread { addExtraApks(uris) }.start()
            }
            return
        }
        if (requestCode == REQ_APK_IMG) {
            if (resultCode == RESULT_OK) data?.data?.let { apkFromImage(it) }
            return
        }
        if (requestCode != REQ_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val src = uriSource(uri) ?: run { log(tr("Nie mozna odczytac pliku", "Cannot read file", "Не удаётся прочитать файл")); return }
        imgUri = uri
        imgLabel.text = "${src.name}  (${src.size / (1 shl 20)} MB)"
        if (partEdit.text.isBlank()) log(tr("Plik: ${src.name} - teraz wybierz partycje", "File: ${src.name} - now pick the partition", "Файл: ${src.name} - теперь выберите раздел"))
    }

    /** Pakiet serwisowy OPLUS -> FrankenFlasher/serwis/<wersja> (uklad Frankena), potem od razu hybrid ZIP do recovery. */
    private fun servicePackage(root: File) {
        if (busy) { log(tr("Trwa inna operacja - poczekaj az sie skonczy", "Another operation is running - wait until it finishes", "Выполняется другая операция - дождитесь её окончания")); return }
        if (!pl.luki.frankenflasher.franken.ServicePackage.looksLike(root)) {
            log(tr("${root.path}: to nie jest pakiet serwisowy OPLUS - wybierz folder z IMAGES i META (tam, gdzie version_info.txt)",
                "${root.path}: not an OPLUS service package - pick the folder with IMAGES and META (where version_info.txt is)",
                "${root.path}: это не сервисный пакет OPLUS - выберите папку с IMAGES и META (где version_info.txt)"))
            return
        }
        busy = true
        exec.execute {
            var out: File? = null
            try {
                val t0 = System.currentTimeMillis()
                val r = pl.luki.frankenflasher.franken.ServicePackage(::log, ::setStep) { d, t -> setProgress(d, t) }
                    .convert(root, File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/serwis"), frBase)
                out = r.out
                log(tr("Pakiet serwisowy -> ${r.out.path.removePrefix("/storage/emulated/0/")} (${(System.currentTimeMillis() - t0) / 1000} s)",
                    "Service package -> ${r.out.path.removePrefix("/storage/emulated/0/")} (${(System.currentTimeMillis() - t0) / 1000} s)",
                    "Сервисный пакет -> ${r.out.path.removePrefix("/storage/emulated/0/")} (${(System.currentTimeMillis() - t0) / 1000} с)"))
            } catch (e: Exception) {
                log(tr("Pakiet serwisowy: blad ${e.message}", "Service package: error ${e.message}", "Сервисный пакет: ошибка ${e.message}"))
            } finally {
                busy = false
            }
            out?.let { d -> runOnUiThread { superFolder = d; buildSuperFlasher(true) } }
        }
    }

    private fun extraDir() = File(android.os.Environment.getExternalStorageDirectory(), "FrankenFlasher/apps")

    /** APK z FrankenFlasher/apps z nazwami pakietow (pliki, ktore nie sa poprawnym APK, sa pomijane). */
    private fun extraApks(log: Boolean): List<Pair<File, String>> {
        val files = extraDir().listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }.orEmpty().sortedBy { it.name.lowercase() }
        val r = ArrayList<Pair<File, String>>()
        val lines = ArrayList<String>()
        for (f in files) {
            val info = try { packageManager.getPackageArchiveInfo(f.path, 0) } catch (_: Exception) { null }
            if (info == null) { lines += "${f.name}: " + tr("to nie jest poprawny APK - pominiety", "not a valid APK - skipped", "не корректный APK - пропущен"); continue }
            if (r.any { it.second == info.packageName }) { lines += "${f.name}: ${info.packageName} " + tr("drugi raz - pominiety", "duplicate - skipped", "повтор - пропущен"); continue }
            r += f to info.packageName
            lines += "${f.name}: ${info.packageName} ${info.versionName ?: ""} (${f.length() / 1024} KB)"
        }
        if (log) log(tr("dodatkowe aplikacje (FrankenFlasher/apps): ${r.size}", "extra apps (FrankenFlasher/apps): ${r.size}", "дополнительные приложения (FrankenFlasher/apps): ${r.size}") +
            (if (lines.isEmpty()) tr(" - folder pusty, dodaj APK przyciskiem albo skopiuj pliki", " - folder empty, add APKs with the button or copy files", " - папка пуста") else "\n  " + lines.joinToString("\n  ")))
        return r
    }

    /** Kopiuje wybrane APK do FrankenFlasher/apps (nazwa pliku z nazwy pakietu - nowsza wersja zastepuje starsza). */
    private fun addExtraApks(uris: List<Uri>) {
        val dir = extraDir().apply { mkdirs() }
        for (u in uris) {
            val tmp = File(cacheDir, "extra_${System.nanoTime()}.apk")
            try {
                contentResolver.openInputStream(u)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: continue
                val info = packageManager.getPackageArchiveInfo(tmp.path, 0)
                if (info == null) {
                    log(tr("Dodaj APK: to nie jest pojedynczy APK (pakiety .apks/.xapk/.apkm trzeba najpierw rozpakowac) - pominiety",
                        "Add APK: not a single APK (.apks/.xapk/.apkm bundles must be unpacked first) - skipped",
                        "Добавить APK: это не одиночный APK (.apks/.xapk/.apkm нужно распаковать) - пропущен"))
                    continue
                }
                val dst = File(dir, info.packageName + ".apk")
                tmp.copyTo(dst, overwrite = true)
                log(tr("Dodaj APK: ${info.packageName} ${info.versionName ?: ""} -> FrankenFlasher/apps/${dst.name}",
                    "Add APK: ${info.packageName} ${info.versionName ?: ""} -> FrankenFlasher/apps/${dst.name}",
                    "Добавить APK: ${info.packageName} ${info.versionName ?: ""} -> FrankenFlasher/apps/${dst.name}"))
            } catch (e: Exception) {
                log(tr("Dodaj APK: blad ${e.message}", "Add APK: error ${e.message}", "Добавить APK: ошибка ${e.message}"))
            } finally { tmp.delete() }
        }
        extraApks(log = true)
    }

    private var imgUri: Uri? = null
    private lateinit var imgLabel: TextView

    /** Lista partycji z telefonu (getvar all: partition-size:*), jak w FFF. Bez polaczenia - typowe nazwy. */
    private fun pickPartition() {
        val common = listOf("boot", "init_boot", "vendor_boot", "recovery", "dtbo", "vbmeta", "vbmeta_system", "vbmeta_vendor", "modem", "abl", "xbl", "super")
        fun show(items: List<String>, fromDevice: Boolean) = runOnUiThread {
            searchableSingle(if (fromDevice) tr("Partycje w telefonie (${items.size})", "Partitions on phone (${items.size})", "Разделы на телефоне (${items.size})") else tr("Typowe partycje (polacz telefon, by zobaczyc wszystkie)", "Common partitions (connect phone to see all)", "Типичные разделы (подключите телефон, чтобы увидеть все)"), items) { i ->
                partEdit.setText(items[i].substringBefore("  "))
            }
        }
        val f = fb ?: run { show(common, false); return }
        exec.execute {
            busy = true
            try {
                val sizes = LinkedHashMap<String, Long>()
                val logical = HashSet<String>()
                for (l in f.getVarAll()) {
                    Regex("""partition-size:([^:]+):\s*(0x[0-9a-fA-F]+|\d+)""").find(l)?.let { m ->
                        val v = m.groupValues[2]
                        sizes[m.groupValues[1]] = if (v.startsWith("0x", true)) v.substring(2).toLong(16) else v.toLong()
                    }
                    Regex("""is-logical:([^:]+):\s*yes""").find(l)?.let { logical += it.groupValues[1] }
                }
                if (sizes.isEmpty()) show(common, false)
                else show(sizes.keys.sorted().map { n ->
                    val sz = sizes.getValue(n)
                    n + "  " + (if (sz >= (1 shl 20)) "${sz / (1 shl 20)} MB" else "${sz / 1024} KB") + (if (n in logical) tr("  (logiczna)", "  (logical)", "  (логический)") else "")
                }, true)
            } catch (e: Exception) { log("getvar all: ${e.message}"); show(common, false) }
            finally { busy = false }
        }
    }

    private fun flashSingle() {
        val uri = imgUri ?: run { log(tr("Wybierz plik obrazu", "Pick an image file", "Выберите файл образа")); return }
        val part = partEdit.text.toString().trim()
        if (part.isEmpty()) { log(tr("Wybierz partycje z listy albo wpisz nazwe", "Pick a partition from the list or type its name", "Выберите раздел из списка или введите его имя")); return }
        if (fb == null) { log(tr("Najpierw nacisnij Polacz", "Tap Connect first", "Сначала нажмите «Подключить»")); return }
        val src = uriSource(uri) ?: run { log(tr("Nie mozna odczytac pliku", "Cannot read file", "Не удаётся прочитать файл")); return }
        withFb { connected ->
            val plan = SingleImagePlan.read(connected, part, src)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Flash")
                    .setMessage(plan.describe())
                    .setPositiveButton("Flash") { _, _ ->
                        withFb { current ->
                            if (connected !== current) throw FastbootException(tr("Zmieniono połączenie.", "Connection changed."))
                            try {
                                setStep("${plan.target} <- ${src.name}")
                                plan.run(current, ::setProgress)
                                setStep(tr("Gotowe: ${plan.target}", "Done: ${plan.target}", "Готово: ${plan.target}"))
                            } catch (e: Exception) {
                                setStep(tr("BŁĄD: ${e.message}", "ERROR: ${e.message}"))
                                closeDevice()
                                throw e
                            } finally { setProgress(0, 0) }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun uriSource(uri: Uri): ImageSource? {
        var name = "obraz.img"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: name
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (size <= 0) return null
        val n = name
        val s = size
        return object : ImageSource {
            override val name = n
            override val size = s
            override fun open(): InputStream = contentResolver.openInputStream(uri) ?: throw java.io.IOException("open failed")
        }
    }
}

@Suppress("DEPRECATION")
private fun Intent.usbDevice(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    else getParcelableExtra(UsbManager.EXTRA_DEVICE)

private object BuildConfigCompat {
    fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }
}
