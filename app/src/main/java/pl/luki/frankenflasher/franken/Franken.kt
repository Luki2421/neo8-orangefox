package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException

/**
 * Franken jak w FastbootFirmwareFlasher (z poprawkami v6):
 *  - partycje fizyczne (CRITICAL/EXTRA/MODEM/BOOTLOADER) i sprzetowe logiczne z BAZY,
 *  - system z DAWCY,
 *  - my_product dawcy poprawiony konfiguracja sprzetowa bazy,
 *  - my_manifest bazy z wersja dawcy,
 *  - app_v2 (Telefon, Kontakty, ...) odblokowane w my_stock / my_region dawcy.
 * Obrazy sa edytowane przez [ErofsPatcher] (etykiety SELinux zostaja).
 */
class Franken(
    private val baseDir: File,
    private val donorDir: File,
    private val outDir: File,
    /** Katalog roboczy na wypakowane drzewa - pamiec wewnetrzna aplikacji (obsluguje symlinki). */
    private val work: File,
    private val tools: ErofsTools,
    private val log: (String) -> Unit,
    private val stepCb: (String) -> Unit = {},
) {
    // ---- krok budowy: licznik czasu na pasku stanu, czas dlugich krokow w logu, diagnostyka zawieszenia ----
    @Volatile private var stepName: String? = null
    @Volatile private var stepT0 = 0L

    @Volatile private var stepQuiet = false

    private fun step(s: String) {
        endStep()
        stepT0 = System.currentTimeMillis(); stepQuiet = false; stepName = s
        stepCb(s)
    }

    /** Etap wewnatrz kroku (np. runda secilc): wlasny licznik na pasku stanu, czas loguje sam wywolujacy. */
    private fun phase(s: String) {
        stepT0 = System.currentTimeMillis(); stepQuiet = true; stepName = s
        stepCb(s)
    }

    private fun endStep() {
        val n = stepName ?: return
        stepName = null
        if (stepQuiet) return
        val el = System.currentTimeMillis() - stepT0
        if (el >= 15_000) log(tr("  (krok \"$n\": ${mmss(el)})", "  (step \"$n\": ${mmss(el)})", "  (шаг «$n»: ${mmss(el)})"))
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

    /** Co sekunde czas biezacego kroku na pasku stanu; gdy krok trwa dlugo - co 2 min, w ktorym miejscu kodu stoi watek budowy. */
    private inner class Ticker(private val worker: Thread) : Thread("franken-ticker") {
        init { isDaemon = true }
        override fun run() {
            var seenT0 = 0L
            var nextDump = 0L
            try {
                while (true) {
                    sleep(1000)
                    val name = stepName ?: continue
                    val t0 = stepT0
                    if (t0 != seenT0) { seenT0 = t0; nextDump = DIAG_FIRST_MS }
                    val el = System.currentTimeMillis() - t0
                    if (el >= 3000) stepCb("$name · ${mmss(el)}")
                    if (el >= nextDump) {
                        nextDump += DIAG_EVERY_MS
                        // wierzcholek stosu + najblizsze ramki z kodu aplikacji (tam widac, ktora funkcja Frankena)
                        val all = worker.stackTrace
                        val frames = all.take(4) + all.drop(4).filter { it.className.startsWith("pl.luki.") }.take(6)
                        val st = frames.joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        log(tr("  [diagnostyka] \"$name\" trwa ${mmss(el)}, watek budowy (${worker.state}): $st",
                            "  [diagnostics] \"$name\" running for ${mmss(el)}, build thread (${worker.state}): $st",
                            "  [диагностика] «$name» идёт ${mmss(el)}, поток сборки (${worker.state}): $st"))
                    }
                }
            } catch (_: InterruptedException) {}
        }
    }

    fun build(opt: Options = Options()): Result {
        val ticker = Ticker(Thread.currentThread()).apply { start() }
        try { return buildSteps(opt) } finally {
            ticker.interrupt()
            try { ticker.join(2000) } catch (_: InterruptedException) {}
            endStep()
        }
    }

    class Options(
        var patchMyProduct: Boolean = true,
        var patchMyManifest: Boolean = true,
        var patchOdmIdentity: Boolean = true,
        var unlockAppV2: Boolean = true,
        var fixVibration: Boolean = true,
        var displayOverlayFromBase: Boolean = true,
        var skipMyPreload: Boolean = false,
        /** Dzwonki z my_product/res/audio/haptic_ringtone do product/media/audio (jak modul franken_ringtones). */
        var ringtones: Boolean = true,
        /** Biblioteki my_product/lib64 (aparat, efekty) do product/lib64 - w dawcy widoczne przez nakladke z jego fstab,
         *  ktorej vendor bazy nie ma (Aparat: libCombineLutJni.so not found). */
        var productLibs: Boolean = true,
        /** APK tej aplikacji jako uprzywilejowana aplikacja systemowa (product/priv-app) z REBOOT/RECOVERY -
         *  restart do recovery/bootloader/fastbootd bez roota, jak w custom ROM. Przy dawcy AOSP i panelu dotyku
         *  Oplusa (IOplusTouch) aplikacja wlacza tez gest "dotknij dwukrotnie, by wybudzic" (Dt2w.kt). product dawcy
         *  w ext4 (DerpFest) jest do tego przepisywany na EROFS ([Ext4ToErofs]). */
        var appApk: File? = null,
        /** Nagrywanie rozmow (jak modul "Mms + call recording lite" / or965): flagi regionu w my_region, my_stock
         *  i my_product (etc/extension), ktore ukrywaja nagrywanie; Wiadomosci (com.android.mms) odblokowuje app_v2. */
        var callRecording: Boolean = true,
        /** Ekrany Wydajnosc wbudowanej aplikacji (optymalizacja aplikacji, limity CPU/GPU, czas w czestotliwosciach,
         *  aplikacje w tle): usluga init, skrypt i reguly SELinux. Wylaczone: aplikacja bez tych ekranow (np. AxionOS ma wlasne). */
        var perf: Boolean = true,
        /** Dodatkowe aplikacje (APK, nazwa pakietu) - do product/app jako aplikacje systemowe (FrankenFlasher/apps). */
        var extraApks: List<Pair<File, String>> = emptyList(),
        /** Partycje logiczne brane z bazy (domyslnie jak FFF: odm, odm_dlkm, vendor, vendor_dlkm, system_dlkm). */
        var fromBase: MutableSet<String> = HW_FROM_BASE.toMutableSet(),
        /** Diagnoza startu: adb od poczatku uruchamiania i bez autoryzacji (ro.adb.secure=0), wieksze bufory logcat -
         *  "adb logcat" z komputera, gdy system wisi na animacji. Tylko do diagnozy: kazdy z kablem ma powloke. */
        var bootDebug: Boolean = false,
        /** Przy [bootDebug]: klucze publiczne adb komputera (linie adbkey.pub) -> product/etc/security/adb_keys.
         *  adbd czyta je zawsze (/adb_keys -> /product/etc/security/adb_keys), takze gdy init dawcy wymusza
         *  ro.adb.secure=1 (PenguinOS: SetSafetyNetProps) - ten komputer wchodzi bez pytania. */
        var adbKeys: String? = null,
    )

    /** Wynik: obraz -> plik (SYSTEM z bazy/dawcy/poprawiony), grupy fizyczne z bazy. */
    class Result(val groups: Map<String, List<File>>)

    private fun buildSteps(opt: Options): Result {
        val baseSys = File(baseDir, "SYSTEM")
        val donorSys = File(donorDir, "SYSTEM")
        if (!baseSys.isDirectory) throw IOException(tr("Brak folderu SYSTEM w bazie: $baseSys", "No SYSTEM folder in base: $baseSys", "Нет папки SYSTEM в базе: $baseSys"))
        if (!donorSys.isDirectory) throw IOException(tr("Brak folderu SYSTEM w dawcy: $donorSys", "No SYSTEM folder in donor: $donorSys", "Нет папки SYSTEM в доноре: $donorSys"))
        outDir.mkdirs(); work.deleteRecursively(); work.mkdirs()
        featuresReady.clear()
        luxSensorDdc = false
        fstabTypes = emptyMap()
        val outSys = File(outDir, "SYSTEM").apply { mkdirs() }

        // --- wybor partycji (FrankenBaseHardwareSystem) ---
        val donorImgs = donorSys.listFiles { f -> f.name.endsWith(".img", true) }.orEmpty().associateBy { it.name.removeSuffix(".img") }
        val baseImgs = baseSys.listFiles { f -> f.name.endsWith(".img", true) }.orEmpty().associateBy { it.name.removeSuffix(".img") }
        val chosen = LinkedHashMap<String, File>()
        val hw = opt.fromBase
        for ((n, f) in donorImgs.toSortedMap()) {
            if (n in hw) continue
            if (opt.skipMyPreload && n == "my_preload") continue
            chosen[n] = f
        }
        val missing = ArrayList<String>()
        for (n in hw.sorted()) {
            val b = baseImgs[n]
            if (b != null) chosen[n] = b else if (donorImgs.containsKey(n)) missing += n
        }
        log(tr("Franken: z BAZY: ", "Franken: from BASE: ", "Franken: из БАЗЫ: ") + hw.sorted().filter { baseImgs.containsKey(it) }.joinToString() + tr(", z DAWCY: ", ", from DONOR: ", ", от ДОНОРА: ") + donorImgs.keys.count { it !in hw })
        if (missing.isNotEmpty()) log(tr("Franken: UWAGA - brak w bazie: ${missing.joinToString()} (nie beda wgrane)", "Franken: WARNING - missing in base: ${missing.joinToString()} (will not be flashed)", "Franken: ВНИМАНИЕ - нет в базе: ${missing.joinToString()} (не будут прошиты)"))
        baseImgs["my_manifest"]?.let { chosen["my_manifest"] = it }
        // Jak "Flash base firmware first" w FFF: partycje, ktorych dawca nie ma, zostaja z bazy
        val baseOnly = baseImgs.keys.filter { it !in chosen && !(opt.skipMyPreload && it == "my_preload") }.sorted()
        for (n in baseOnly) chosen[n] = baseImgs.getValue(n)
        if (baseOnly.isNotEmpty()) log(tr("Franken: tylko w bazie (zostaja z bazy): ${baseOnly.joinToString()}", "Franken: base only (kept from base): ${baseOnly.joinToString()}", "Franken: только в базе (остаются из базы): ${baseOnly.joinToString()}"))

        checkAndroidVersions(chosen["system"], baseImgs["system"], chosen["vendor"])

        // --- dawca AOSP (LineageOS/DerpFest...): bez partycji my_* ---
        val aosp = "my_product" !in donorImgs && "my_stock" !in donorImgs
        // dawca vivo/iQOO (OriginOS): tez bez my_* - sciezka AOSP + poprawki vivo
        val vivo = aosp && isVivo(chosen["system"])
        if (aosp) {
            log(tr("Franken: dawca AOSP (brak my_*) - system/system_ext/product z dawcy, vendor/odm/boot/firmware z bazy; " +
                "my_* zostaja z bazy (vendor ColorOS je montuje, system AOSP ich nie czyta); poprawki ColorOS pominiete",
                "Franken: AOSP donor (no my_*) - system/system_ext/product from donor, vendor/odm/boot/firmware from base; " +
                "my_* kept from base (ColorOS vendor mounts them, AOSP system ignores them); ColorOS fixes skipped",
                "Franken: донор AOSP (нет my_*) - system/system_ext/product от донора, vendor/odm/boot/прошивка из базы; " +
                "my_* остаются из базы (vendor ColorOS их монтирует, система AOSP их не читает); исправления ColorOS пропущены"))
            checkFstab(chosen)
            if (vivo) vivoFixes(chosen, outSys, opt.bootDebug)
            // "Dotknij dwukrotnie, by wybudzic": przelacznik AOSP nie dociera do panelu Oplusa - gest wlacza wbudowana aplikacja
            val features = HashSet<String>()
            if (hasOplusTouch(chosen)) {
                if (opt.appApk?.isFile == true) features += FEATURE_DT2W
                else log(tr("dotknij dwukrotnie: panel dotyku Oplusa (IOplusTouch) - gest wlacza wbudowany Franken Flasher, a ta opcja jest wylaczona - pomijam (dwukrotne stukniecie nie obudzi ekranu)",
                    "double tap to wake: Oplus touch panel (IOplusTouch) - the gesture is enabled by the embedded Franken Flasher, which is off - skipped (double tap will not wake the screen)",
                    "двойное касание для пробуждения: сенсорная панель Oplus (IOplusTouch) - жест включает встроенный Franken Flasher, а эта опция выключена - пропускаю (двойное касание не будет будить экран)"))
                // jasnosc AOD panelu Oplusa (50/10 nitow wedlug swiatla) - przelacza wbudowana aplikacja przez init
                if (opt.appApk?.isFile == true) features += FEATURE_AOD
            }
            // ekrany Wydajnosc wbudowanej aplikacji (optymalizacja aplikacji, limity CPU/GPU, aplikacje w tle) - opcja
            if (opt.appApk?.isFile == true && opt.perf) features += FEATURE_PERF
            // PowerInsight -> Bateria: odczyt wezlow baterii (niezaleznie od Wydajnosci)
            if (opt.appApk?.isFile == true) features += FEATURE_BATT
            // Dolby dawcy (vendor/sony/dolby w Evolution X): usluga i efekt w vendorze dawcy, ktorego miks nie bierze
            val port = try { planDonorDolby(chosen, donorImgs) } catch (e: Exception) {
                log(tr("Dolby: nie sprawdzono vendora dawcy (${e.message}) - pomijam", "Dolby: donor vendor not checked (${e.message}) - skipped", "Dolby: vendor донора не проверен (${e.message}) - пропущено")); null
            }
            checkSepolicy(chosen, outSys, donorImgs, features, port)
            checkContexts(chosen, outSys)
            if (port != null) portDonorHal(chosen, outSys, port)
            fixAudioVolumes(chosen, outSys)
            addDonorVendorProps(chosen, donorImgs, outSys)
            fixPrivappPermissions(chosen, donorImgs, outSys)
            copyDonorOverlays(chosen, donorImgs, outSys)
            fixDonorLibs(chosen, outSys)
            disableRearLeds(chosen, outSys)
            addLightSensorConfig(chosen, outSys)
        }

        // --- dawca ColorOS: tylko reguly SELinux dla ekranow Wydajnosc wbudowanej aplikacji ---
        if (opt.appApk?.isFile == true && !opt.perf) log(tr("Wydajnosc: wylaczona w opcjach - aplikacja bez ekranow optymalizacji, limitow CPU/GPU i aplikacji w tle",
            "Performance: off in options - the app has no optimisation, CPU/GPU limits and background screens",
            "Производительность: выключена в опциях - приложение без экранов оптимизации, лимитов CPU/GPU и фоновых приложений"))
        if (!aosp && opt.appApk?.isFile == true) {
            try { checkSepolicy(chosen, outSys, donorImgs, if (opt.perf) setOf(FEATURE_PERF, FEATURE_BATT) else setOf(FEATURE_BATT), minimal = true) }
            catch (e: IOException) {
                log(tr("Wydajnosc (wbudowana aplikacja): SELinux nie sprawdzony (${e.message}) - ekrany optymalizacji, limitow CPU/GPU i aplikacji w tle pominiete",
                    "Performance (embedded app): SELinux not checked (${e.message}) - app optimisation, CPU/GPU limits and background screens skipped",
                    "Производительность (встроенное приложение): SELinux не проверен (${e.message}) - экраны оптимизации, лимитов CPU/GPU и фоновых приложений пропущены"))
            }
        }

        // --- my_product (dawca + konfiguracja bazy) ---
        if (opt.patchMyProduct) {
            val d = donorImgs["my_product"]; val b = baseImgs["my_product"]
            if (d != null && b != null) chosen["my_product"] = patchMyProduct(d, b, File(outSys, "my_product.img"), opt)
            else log(tr("my_product: brak obrazu w bazie lub dawcy - pomijam poprawki", "my_product: image missing in base or donor - skipping fixes", "my_product: нет образа в базе или доноре - пропускаю исправления"))
        }
        // --- dzwonki ---
        if (opt.ringtones) {
            val prod = chosen["product"]
            val src = File(work, "donor_my_product")
            if (prod != null && src.isDirectory) addRingtones(prod, src, File(outSys, "product.img"))?.let { chosen["product"] = it }
            else log(tr("dzwonki: brak product.img albo wypakowanego my_product - pomijam", "ringtones: no product.img or extracted my_product - skipping", "рингтоны: нет product.img или распакованного my_product - пропускаю"))
        }
        // --- biblioteki my_product -> product/lib64 ---
        if (opt.productLibs) {
            val prod = chosen["product"]
            val src = File(work, "donor_my_product")
            if (prod != null && src.isDirectory) addProductLibs(prod, src, File(outSys, "product.img"))?.let { chosen["product"] = it }
            else log(tr("biblioteki: brak product.img albo wypakowanego my_product - pomijam", "libraries: no product.img or extracted my_product - skipping", "библиотеки: нет product.img или распакованного my_product - пропускаю"))
        }
        // --- Franken Flasher jako aplikacja systemowa ---
        opt.appApk?.takeIf { it.isFile }?.let { apk ->
            // dawca AOSP z product w ext4 (DerpFest): do ext4 nie da sie dopisac plikow - przepisanie na EROFS
            chosen["product"]?.takeIf { fsType(it) == "ext4" }?.let { src -> productToErofs(src, outSys)?.let { chosen["product"] = it } }
            val prod = chosen["product"]
            if (prod != null && fsType(prod) != "erofs") log(tr("Franken Flasher nie zostanie wbudowany: product dawcy to ${fsType(prod) ?: "nieznany system plikow"}, nie EROFS" +
                    (if (FEATURE_DT2W in featuresReady) " - bez niego nie bedzie tez \"dotknij dwukrotnie, by wybudzic\"" else ""),
                "Franken Flasher not embedded: donor product is ${fsType(prod) ?: "an unknown filesystem"}, not EROFS" +
                    (if (FEATURE_DT2W in featuresReady) " - so no \"double tap to wake\" either" else ""),
                "Franken Flasher не будет встроен: product донора - ${fsType(prod) ?: "неизвестная файловая система"}, не EROFS" +
                    (if (FEATURE_DT2W in featuresReady) " - значит, не будет и «двойного касания для пробуждения»" else "")))
            else if (prod != null) {
                val perfHal = if (FEATURE_PERF in featuresReady) perfHalServices(chosen["vendor"]) else emptyList()
                if (FEATURE_PERF in featuresReady) log(if (perfHal.isNotEmpty())
                    tr("Wydajnosc: perf HAL Qualcomma w vendorze bazy (${perfHal.joinToString()}) - Franken ustawia mu domyslne minimum CPU ($PERFD_FILE), inaczej po blokadach wraca minimum ze skryptu vendora (np. 556 MHz)",
                        "Performance: Qualcomm perf HAL in base vendor (${perfHal.joinToString()}) - Franken sets its default CPU minimum ($PERFD_FILE), otherwise the vendor script minimum (e.g. 556 MHz) comes back after locks",
                        "Производительность: perf HAL Qualcomm в vendor базы (${perfHal.joinToString()}) - Franken задаёт ему минимум CPU по умолчанию ($PERFD_FILE), иначе после блокировок возвращается минимум из скрипта vendor (напр. 556 МГц)")
                else tr("Wydajnosc: nie znaleziono uslugi perf HAL Qualcomma w vendorze bazy - przeladowanie po nazwach typowych (${PERF_HAL_FALLBACK.joinToString()})",
                        "Performance: no Qualcomm perf HAL service found in base vendor - reload by typical names (${PERF_HAL_FALLBACK.joinToString()})",
                        "Производительность: служба perf HAL Qualcomm в vendor базы не найдена - перезапуск по типичным именам (${PERF_HAL_FALLBACK.joinToString()})"))
                embedApp(prod, apk, File(outSys, "product.img"), dt2w = FEATURE_DT2W in featuresReady,
                    overlay = if (aosp) frameworkOverlay(apk) else null, torchFix = aosp, luxKeepalive = aosp && luxSensorDdc,
                    aodLight = aosp && FEATURE_AOD in featuresReady, perf = FEATURE_PERF in featuresReady, perfHal = perfHal)?.let { chosen["product"] = it }
            }
        }
        // --- dodatkowe aplikacje (FrankenFlasher/apps) ---
        if (opt.extraApks.isNotEmpty()) {
            chosen["product"]?.takeIf { fsType(it) == "ext4" }?.let { src -> productToErofs(src, outSys)?.let { chosen["product"] = it } }
            val prod = chosen["product"]
            if (prod == null || fsType(prod) != "erofs") log(tr("dodatkowe aplikacje: pominiete - product dawcy to ${prod?.let { fsType(it) } ?: "brak"}, nie EROFS",
                "extra apps: skipped - donor product is ${prod?.let { fsType(it) } ?: "missing"}, not EROFS",
                "дополнительные приложения: пропущены - product донора ${prod?.let { fsType(it) } ?: "нет"}, не EROFS"))
            else addExtraApps(prod, opt.extraApks, File(outSys, "product.img"))?.let { chosen["product"] = it }
        }
        if (aosp && hasOplusTouch(chosen) && opt.appApk?.isFile == true && FEATURE_DT2W !in featuresReady)
            log(tr("dotknij dwukrotnie: reguly SELinux dla aplikacji nie weszly do polityki (patrz SELinux wyzej) - pomijam",
                "double tap to wake: SELinux rules for the app did not make it into the policy (see SELinux above) - skipped",
                "двойное касание для пробуждения: правила SELinux для приложения не попали в политику (см. SELinux выше) - пропускаю"))
        // --- diagnoza startu: po wszystkich zmianach product (tu trafiaja wlasciwosci) ---
        if (opt.bootDebug) addBootDebugProps(chosen, outSys, opt)
        // --- my_manifest (baza + wersja dawcy) ---
        if (opt.patchMyManifest && !aosp) {
            val b = baseImgs["my_manifest"]; val d = donorImgs["my_manifest"]
            if (b != null && d != null) patchMyManifest(b, d, File(outSys, "my_manifest.img"))?.let { chosen["my_manifest"] = it }
        }
        // --- odm (baza, tozsamosc dawcy) ---
        if (opt.patchOdmIdentity && !aosp) {
            val b = chosen["odm"] ?: baseImgs["odm"]; val d = donorImgs["odm"]
            if (b != null && d != null) patchOdmIdentity(b, d, File(outSys, "odm.img"))?.let { chosen["odm"] = it }
        }
        // --- app_v2 ---
        if (opt.unlockAppV2 && !aosp) {
            for (n in listOf("my_stock", "my_region")) {
                val src = chosen[n] ?: continue
                unlockAppV2(src, File(outSys, "$n.img"))?.let { chosen[n] = it }
            }
        }
        // --- nagrywanie rozmow ---
        if (opt.callRecording && !aosp) {
            for (n in listOf("my_region", "my_stock", "my_product")) {
                val src = chosen[n] ?: continue
                enableCallRecording(n, src, File(outSys, "$n.img"))?.let { chosen[n] = it }
            }
        }

        val groups = LinkedHashMap<String, List<File>>()
        for (g in listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER")) {
            groups[g] = File(baseDir, g).listFiles { f -> f.name.endsWith(".img", true) && f.length() > 0 }.orEmpty().sortedBy { it.name }
        }
        groups["SYSTEM"] = chosen.values.sortedBy { it.name }
        log("Franken: SYSTEM = " + chosen.entries.joinToString { (n, f) ->
            n + when {
                f.parentFile == outSys -> "*"
                f.parentFile == baseSys -> "(B)"
                else -> ""
            }
        })
        log(tr("  * = poprawiony, (B) = z bazy, reszta z dawcy", "  * = patched, (B) = from base, rest from donor", "  * = исправлен, (B) = из базы, остальное от донора"))
        work.deleteRecursively()
        return Result(groups)
    }

    /** Telefon, dla ktorego jest firmware bazy - instalatory porownuja go z telefonem przed zapisem. */
    fun phoneId(): PhoneId? {
        val paths = listOf("build.prop", "etc/build.prop")
        return PhoneId.of(readProps(File(baseDir, "SYSTEM/my_manifest.img"), paths), readProps(File(baseDir, "SYSTEM/vendor.img"), paths))
    }

    /** Wlasciwosci z pierwszego istniejacego build.prop w obrazie (bez wypakowania). */
    private fun readProps(img: File?, paths: List<String>): Map<String, String> {
        if (img == null || !img.isFile) return emptyMap()
        return try {
            for (path in paths) imgCat(img, path)?.let { return props(mapOf(path to it)) }
            emptyMap()
        } catch (_: Exception) { emptyMap() }
    }

    /** Dawca vivo/iQOO (OriginOS, Funtouch OS): wlasciwosci vivo w build.prop systemu. */
    private fun isVivo(system: File?): Boolean {
        val p = readProps(system, listOf("system/build.prop", "build.prop"))
        return p["ro.build.version.bbk"] != null || p.keys.any { it.startsWith("ro.vivo.") } ||
            (p["ro.product.system.brand"]?.lowercase() ?: "") in setOf("vivo", "iqoo")
    }

    /**
     * Dawca vivo (OriginOS, np. iQOO 15R) na vendorze realme: init i uslugi vivo zakladaja partycje vivo, ktorych
     * baza nie ma. Tylko poprawki konfiguracji (jak w porcie OriginOS 6 na Xiaomi Pad 6, Imtiaz-Official/Pipa-MultiROM-Port):
     *  - system/etc/init/hw/init.rc: "mount_cota" i "start cotamnt" wylaczone, gdy fstab bazy nie montuje cota,
     *  - product/etc/build.prop: COTA, dynamiczne dostosowania i postinstall OTA vivo wylaczone.
     */
    private fun vivoFixes(chosen: MutableMap<String, File>, outSys: File, bootDebug: Boolean) {
        step(tr("vivo: poprawki dawcy OriginOS", "vivo: OriginOS donor fixes", "vivo: исправления донора OriginOS"))
        log(tr("Franken: dawca vivo (OriginOS) - system vivo na vendorze realme: uslugi vivo bez HAL-i vivo (np. aparat vivo, czesc ustawien) moga nie dzialac",
            "Franken: vivo donor (OriginOS) - vivo system on realme vendor: vivo services without vivo HALs (e.g. vivo camera, some settings) may not work",
            "Franken: донор vivo (OriginOS) - система vivo на vendor realme: службы vivo без HAL vivo (напр. камера vivo, часть настроек) могут не работать"))
        // --- init.rc: partycja cota (vivo) ---
        val sys = chosen["system"]
        if (fstabTypes.keys.any { it.contains("cota", true) })
            log(tr("vivo: fstab bazy montuje cota - init.rc bez zmian", "vivo: base fstab mounts cota - init.rc unchanged", "vivo: fstab базы монтирует cota - init.rc без изменений"))
        else if (sys != null && fsType(sys) == "erofs") {
            val path = "system/etc/init/hw/init.rc"
            val old = try { imgCat(sys, path)?.let { String(it) } } catch (_: Exception) { null }
            var n = 0
            val txt = old?.lines()?.joinToString("\n") { l ->
                val t = l.trim()
                if (t == "mount_cota" || t.startsWith("mount_cota ") || t == "start cotamnt") {
                    n++; l.substring(0, l.length - l.trimStart().length) + "# Franken (brak partycji cota w bazie): $t"
                } else l
            }
            if (txt != null && n > 0) {
                val out = File(outSys, "system.img")
                if (sys.canonicalPath != out.canonicalPath) copyImage(sys, out)
                ErofsPatcher(out).use { p -> p.putFile(path, txt.toByteArray()); p.commit() }
                checkImage(out)
                chosen["system"] = out
                log(tr("vivo: init.rc - wylaczone montowanie cota ($n linii): telefon realme nie ma partycji cota",
                    "vivo: init.rc - cota mounting disabled ($n lines): the realme phone has no cota partition",
                    "vivo: init.rc - монтирование cota отключено ($n строк): у телефона realme нет раздела cota"))
            } else log(tr("vivo: init.rc bez mount_cota - bez zmian", "vivo: init.rc without mount_cota - unchanged", "vivo: init.rc без mount_cota - без изменений"))
        }
        // --- product/etc/build.prop: COTA / OTA vivo ---
        val props = linkedMapOf("ro.vivo.cota.enable" to "0", "ro.vivo.dyn.support" to "no",
            "ro.sys.vivo.otaEnablePostinstall" to "false", "ro.sys.vivo.otaPackageEnablePostinstall" to "false")
        // diagnoza startu: usluga USB vivo (vusbd) ustawia gadzet USB po swojemu i gryzie sie z adb ze standardowych wyzwalaczy init
        if (bootDebug) {
            props["ro.vivo.disable.vusbd"] = "1"
            log(tr("vivo: diagnoza startu - usluga USB vivo (vusbd) wylaczona, zeby adb wstalo ze standardowej konfiguracji USB",
                "vivo: boot diagnosis - vivo USB service (vusbd) disabled so adb comes up from the standard USB configuration",
                "vivo: диагностика загрузки - служба USB vivo (vusbd) отключена, чтобы adb поднялся из стандартной конфигурации USB"))
        }
        val prod = chosen["product"]
        if (prod == null || fsType(prod) != "erofs") {
            log(tr("vivo: product nie jest EROFS - wlasciwosci COTA/OTA pominiete", "vivo: product is not EROFS - COTA/OTA props skipped", "vivo: product не EROFS - свойства COTA/OTA пропущены")); return
        }
        val path = "etc/build.prop"
        val old = try { imgCat(prod, path)?.let { String(it) } } catch (_: Exception) { null }
        if (old == null) { log(tr("vivo: brak product/etc/build.prop - pomijam", "vivo: no product/etc/build.prop - skipped", "vivo: нет product/etc/build.prop - пропущено")); return }
        val txt = old.lines().joinToString("\n") { l ->
            val t = l.trim()
            if (!t.startsWith("#") && '=' in t && t.substringBefore('=').trim() in props.keys) "# Franken (vivo): $t" else l
        }.trimEnd('\n') + "\n\n# Franken: dawca vivo na telefonie realme - bez partycji cota i bez OTA vivo\n" +
            props.entries.joinToString("") { (k, v) -> "$k=$v\n" }
        val out = File(outSys, "product.img")
        if (prod.canonicalPath != out.canonicalPath) copyImage(prod, out)
        ErofsPatcher(out).use { p -> p.putFile(path, txt.toByteArray()); p.commit() }
        checkImage(out)
        chosen["product"] = out
        log(tr("vivo: product/etc/build.prop - ${props.keys.joinToString()}", "vivo: product/etc/build.prop - ${props.keys.joinToString()}", "vivo: product/etc/build.prop - ${props.keys.joinToString()}"))
    }

    /** "erofs", "ext4" albo null. ROM-y AOSP (LineageOS, DerpFest) czesto maja ext4. */
    private fun fsType(img: File?): String? = when {
        img == null || !img.isFile -> null
        Ext4Reader.isExt4(img) -> "ext4"
        try { ErofsPatcher(img, readOnly = true).use { true } } catch (_: Exception) { false } -> "erofs"
        else -> null
    }

    /** Plik z obrazu EROFS (dump.erofs) albo ext4 (Ext4Reader); null gdy brak. */
    private fun imgCat(img: File, path: String): ByteArray? = when (fsType(img)) {
        "ext4" -> Ext4Reader(img).use { it.cat(path) }
        "erofs" -> {
            val p = path.trimStart('/')
            if (ErofsPatcher(img, readOnly = true).use { it.lookup(p) } == null) null else tools.cat(img, p)
        }
        else -> null
    }

    /** Typy systemow plikow z fstab vendora bazy: punkt montowania -> typy (checkFstab). */
    private var fstabTypes: Map<String, Set<String>> = emptyMap()

    /**
     * Czy fstab vendora bazy zamontuje partycje dawcy w ich systemie plikow (dawca AOSP: czesto ext4,
     * ColorOS: tylko EROFS). Gdy fstab nie ma wpisu z typem obrazu dawcy - system sie nie uruchomi, wiec przerywa.
     */
    private fun checkFstab(chosen: Map<String, File>) {
        val vendor = chosen["vendor"] ?: return
        val names = try { ErofsPatcher(vendor, readOnly = true).use { p -> p.list("etc")?.map { it.name }.orEmpty() } } catch (_: Exception) { emptyList() }
        val fstabs = names.filter { it.startsWith("fstab.") }
        if (fstabs.isEmpty()) { log(tr("fstab: brak vendor/etc/fstab.* w bazie - nie sprawdzam", "fstab: no vendor/etc/fstab.* in base - not checked", "fstab: нет vendor/etc/fstab.* в базе - не проверено")); return }
        val types = HashMap<String, MutableSet<String>>()
        for (f in fstabs) {
            val txt = imgCat(vendor, "etc/$f")?.let { String(it) } ?: continue
            for (l in txt.lines()) {
                val c = l.trim().split(WS)
                if (c.size < 3 || c[0].startsWith("#")) continue
                types.getOrPut(c[1]) { HashSet() } += c[2]
            }
        }
        fstabTypes = types
        val bad = ArrayList<String>()
        for ((part, mnt) in listOf("system" to "/system", "system_ext" to "/system_ext", "product" to "/product")) {
            val t = fsType(chosen[part]) ?: continue
            val ok = types[mnt]
            log(tr("fstab: $part ($t) -> $mnt: ${ok?.joinToString() ?: "brak wpisu"}", "fstab: $part ($t) -> $mnt: ${ok?.joinToString() ?: "no entry"}", "fstab: $part ($t) -> $mnt: ${ok?.joinToString() ?: "нет записи"}"))
            if (ok != null && t !in ok) bad += "$part ($t, fstab: ${ok.joinToString()})"
        }
        if (bad.isNotEmpty()) throw IOException(tr("fstab bazy nie zamontuje: ${bad.joinToString()} - system by sie nie uruchomil. Przerywam.",
            "base fstab will not mount: ${bad.joinToString()} - the system would not boot. Stopping.",
            "fstab базы не смонтирует: ${bad.joinToString()} - система не загрузится. Останавливаюсь."))
    }

    /**
     * Porownuje Androida systemu dawcy z systemem BAZY. Vendor bazy moze byc starszy od jej systemu
     * (zamrozony vendor / GRF, np. ColorOS 17 z vendorem Android 16) - to normalne, bo baza sama tak dziala;
     * ryzyko jest wtedy, gdy system dawcy rozni sie od systemu, z ktorym ten vendor dziala w bazie.
     */
    private fun checkAndroidVersions(donorSystem: File?, baseSystem: File?, vendor: File?) {
        fun sys(img: File?): Pair<String?, Int?> {
            val p = readProps(img, listOf("system/build.prop", "build.prop"))
            return (p["ro.system.build.version.release"] ?: p["ro.build.version.release"]) to (p["ro.system.build.version.sdk"] ?: p["ro.build.version.sdk"])?.toIntOrNull()
        }
        val (dRel, dSdk) = sys(donorSystem)
        val (bRel, bSdk) = sys(baseSystem)
        val vp = readProps(vendor, listOf("build.prop", "etc/build.prop"))
        val vRel = vp["ro.vendor.build.version.release"]
        val vSdk = vp["ro.vendor.build.version.sdk"]?.toIntOrNull()
        if (dSdk == null || (bSdk == null && vSdk == null)) { log(tr("Franken: nie udalo sie odczytac wersji Androida (system/vendor) - sprawdz recznie", "Franken: could not read Android versions (system/vendor) - check manually", "Franken: не удалось прочитать версии Android (system/vendor) - проверьте вручную")); return }
        log(tr("Franken: system dawcy Android $dRel (SDK $dSdk), system bazy Android ${bRel ?: "?"} (SDK ${bSdk ?: "?"}), vendor bazy Android ${vRel ?: "?"} (SDK ${vSdk ?: "?"})",
            "Franken: donor system Android $dRel (SDK $dSdk), base system Android ${bRel ?: "?"} (SDK ${bSdk ?: "?"}), base vendor Android ${vRel ?: "?"} (SDK ${vSdk ?: "?"})",
            "Franken: система донора Android $dRel (SDK $dSdk), система базы Android ${bRel ?: "?"} (SDK ${bSdk ?: "?"}), vendor базы Android ${vRel ?: "?"} (SDK ${vSdk ?: "?"})"))
        val ref = bSdk ?: vSdk!!
        val refRel = if (bSdk != null) bRel else vRel
        if (dSdk != ref) log(tr("Franken: UWAGA - rozne wersje Androida dawcy ($dRel) i bazy ($refRel). Duze ryzyko bootloopa - uzyj bazy i dawcy z tym samym Androidem.",
            "Franken: WARNING - donor ($dRel) and base ($refRel) Android versions differ. High bootloop risk - use base and donor with the same Android.",
            "Franken: ВНИМАНИЕ - версии Android донора ($dRel) и базы ($refRel) различаются. Высокий риск бутлупа - используйте базу и донора с одинаковым Android."))
        else if (vSdk != null && vSdk < dSdk) log(tr("Franken: vendor bazy starszy od systemu (zamrozony vendor/GRF) - tak samo jak w samej bazie, to normalne",
            "Franken: base vendor older than system (frozen vendor/GRF) - same as in the base itself, this is normal",
            "Franken: vendor базы старше системы (замороженный vendor/GRF) - так же, как в самой базе, это нормально"))
    }

    // =====================================================================================
    // my_product
    // =====================================================================================

    private fun copyImage(src: File, dst: File) {
        step(tr("Kopiowanie ${src.name}", "Copying ${src.name}", "Копирование ${src.name}"))
        dst.parentFile?.mkdirs()
        src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 4 shl 20) } }
    }

    private fun patchMyProduct(donorImg: File, baseImg: File, out: File, opt: Options): File {
        step(tr("my_product: wypakowanie", "my_product: extracting", "my_product: распаковка"))
        val baseRoot = File(work, "base_my_product")
        val donorRoot = File(work, "donor_my_product")
        tools.extractOrThrow(baseImg, baseRoot)
        tools.extractOrThrow(donorImg, donorRoot)
        copyImage(donorImg, out)
        step(tr("my_product: poprawki", "my_product: patching", "my_product: исправление"))
        ErofsPatcher(baseImg, readOnly = true).use { baseP ->
            ErofsPatcher(out).use { p ->
                val t = Tree(p, donorRoot, baseP, baseRoot, "my_product")
                // ReplaceSubtreeFromBase (ostatni argument: usun u dawcy, gdy brak w bazie)
                t.replaceSubtreeFromBase("vendor/etc", false)
                t.replaceSubtreeFromBase("etc/fusionlight_profile", false)
                t.replaceSubtreeFromBase("etc/camera", false)
                t.replaceSubtreeFromBase("etc/vibrator_service_config", true)
                t.replaceSubtreeFromBase("etc/vibrator", true)
                t.replaceSubtreeFromBase("etc/AILightPerceptionConfig", false) // v6: czujnik pod ekranem
                for (f in REPLACE_FILES) t.replaceFileFromBase(f)
                t.mergeNamedElementsFromBase("etc/extension/feature_com.android.battery.xml", "app_feature")
                t.mergeNamedElementsFromBase("etc/extension/config_product_com.android.providers.settings.xml", "settings_item")
                // build.prop
                var forced = 0
                donorRoot.walkTopDown().filter { it.isFile && it.name == "build.prop" }.forEach { f ->
                    val rel = f.relativeTo(donorRoot).invariantSeparatorsPath
                    val bf = File(baseRoot, rel)
                    var lines = f.readLines().toMutableList()
                    var changed = false
                    if (bf.isFile) {
                        val bl = bf.readLines()
                        val n = PropPatches.patchDisplayProps(lines, bl)
                        if (n > 0) { changed = true; log(tr("my_product: $rel - wlasciwosci wyswietlacza/BT/audio z bazy: $n", "my_product: $rel - display/BT/audio props from base: $n", "my_product: $rel - свойства дисплея/BT/аудио из базы: $n")) }
                        if (PropPatches.syncActionButton(lines, bl, log)) changed = true
                    }
                    if (PropPatches.forceProductBuildProps(lines) {}) { changed = true; forced++ }
                    val dups = PropPatches.dedupKeys(lines)
                    if (dups > 0) { changed = true; log(tr("my_product: $rel - usunieto duplikaty: $dups", "my_product: $rel - duplicates removed: $dups", "my_product: $rel - удалено дубликатов: $dups")) }
                    if (changed) t.writeText(rel, lines.joinToString("\n") + "\n")
                }
                if (forced > 0) log(tr("my_product: speaker_geq=false / fusionlight=true w $forced plikach build.prop", "my_product: speaker_geq=false / fusionlight=true in $forced build.prop files", "my_product: speaker_geq=false / fusionlight=true в файлах build.prop: $forced"))
                Features.transferDeviceFeatures(t, opt.fixVibration, log)
                Features.removeBlacklisted(t)
                val added = Features.ensureAppFeatures(t)
                if (added > 0) log(tr("my_product: app-features - dodano $added", "my_product: app-features - added $added", "my_product: app-features - добавлено $added"))
                Features.removeAppFeaturesMissingInBase(t, log)
                if (opt.displayOverlayFromBase) displayOverlay(t)
                val n = p.commit()
                log(tr("my_product: zapisano zmiany (+${n / 1024} KB)", "my_product: changes written (+${n / 1024} KB)", "my_product: изменения записаны (+${n / 1024} КБ)"))
            }
        }
        checkImage(out)
        return out
    }

    /** Zamiast przebudowy APK (apktool w FFF): nakladka wyswietlacza dawcy dostaje zawartosc nakladki bazy. */
    private fun displayOverlay(t: Tree) {
        val rx = Regex("""android_framework_res_overlay\.display\.product\..*\.apk""")
        val donor = t.donorRoot.walkTopDown().filter { it.isFile && rx.matches(it.name) }.toList()
        val base = t.baseRoot.walkTopDown().filter { it.isFile && rx.matches(it.name) }.toList()
        if (donor.isEmpty()) { log(tr("nakladka wyswietlacza: brak u dawcy - pomijam", "display overlay: none in donor - skipping", "оверлей дисплея: нет у донора - пропускаю")); return }
        if (base.isEmpty()) { log(tr("nakladka wyswietlacza: brak w bazie - pomijam", "display overlay: none in base - skipping", "оверлей дисплея: нет в базе - пропускаю")); return }
        for (d in donor) {
            val b = base.firstOrNull { it.name == d.name } ?: base.singleOrNull()
            if (b == null) { log(tr("nakladka wyswietlacza: brak pary dla ${d.name}", "display overlay: no match for ${d.name}", "оверлей дисплея: нет соответствия для ${d.name}")); continue }
            val rel = d.relativeTo(t.donorRoot).invariantSeparatorsPath
            t.writeBytes(rel, b.readBytes())
            log(tr("nakladka wyswietlacza: $rel <- baza ${b.name}", "display overlay: $rel <- base ${b.name}", "оверлей дисплея: $rel <- база ${b.name}"))
        }
    }

    /** Funkcje z [HalRules.feature], ktorych reguly weszly w calosci do vendor_sepolicy.cil (checkSepolicy). */
    private val featuresReady = HashSet<String>()

    /** Plik displayconfig z czujnikiem [LIGHT_SENSOR_TYPE] (addLightSensorConfig) - wbudowana aplikacja podtrzymuje czujnik. */
    private var luxSensorDdc = false

    /**
     * Domeny SELinux, w ktorych dawca uruchamia zwykle aplikacje uprzywilejowane (jak wbudowany Franken Flasher):
     * wpisy seapp_contexts "user=_app isPrivApp=true" bez name= i seinfo= (np. priv_app, a w Androidzie 17 tez
     * priv_app_36 dla targetSdk do 36) oraz zadeklarowane typy priv_app / priv_app_<sdk>. Tylko istniejace w polityce.
     */
    private fun privAppDomains(seapp: String, declared: Set<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (l in seapp.lines()) {
            val s = l.substringBefore('#').trim()
            if (s.isEmpty() || s.startsWith("neverallow", true)) continue
            val kv = s.split(WS).mapNotNull { t -> t.indexOf('=').takeIf { it > 0 }?.let { t.substring(0, it).lowercase() to t.substring(it + 1) } }.toMap()
            if (kv["user"] == "_app" && kv["isprivapp"].equals("true", true) && "name" !in kv && "seinfo" !in kv) kv["domain"]?.let { out += it }
        }
        declared.filter { PRIV_APP_TYPE.matches(it) }.sorted().forEach { out += it }
        return out.filter { it in declared }
    }

    /** Usluga dotyku Oplusa [DT2W_SERVICE] w service_contexts odm/vendor bazy. */
    private fun hasOplusTouch(chosen: Map<String, File>): Boolean =
        listOf("odm" to "etc/selinux/odm_service_contexts", "vendor" to "etc/selinux/vendor_service_contexts").any { (n, p) ->
            partFile(chosen, n, p)?.let { b -> String(b).lineSequence().any { it.trim().split(WS).firstOrNull() == DT2W_SERVICE } } == true
        }

    /**
     * SELinux dawcy AOSP + vendor bazy: kompilacja polityki dokladnie tak jak init przy starcie
     * (precompiled_sepolicy vendora nie pasuje do systemu dawcy, wiec init kompiluje sam):
     *   secilc plat_sepolicy.cil -m -M true -G -N -c 30 mapping/<ver>.cil [<ver>.compat.cil] [genfs]
     *          [system_ext_sepolicy.cil + mapping + compat] [product_sepolicy.cil + mapping]
     *          plat_pub_versioned.cil vendor_sepolicy.cil [odm_sepolicy.cil]
     * secilc z aplikacji (libsepol, budowany w CI; /system/bin/secilc jest dla aplikacji zablokowany - error=13).
     *  - "-m": te same typy w dawcy i w vendorze sa dozwolone (to nie blad)
     *  - atrybuty wersjonowane (np. sh_exec_202504), ktore vendor ColorOS bierze z systemu ColorOS, a ktorych dawca
     *    nie ma -> "Failed to resolve" -> bootloop. Poprawka: puste deklaracje dopisane do plat_pub_versioned.cil
     *    vendora bazy (reguly vendora dla typow, ktorych w AOSP nie ma, po prostu nic nie robia)
     *  - inny blad rozwiazywania nazw -> przerwanie (system by nie wstal)
     * Gdy secilc nie da sie uruchomic - sprawdzenie przyblizone (tylko wersjonowane nazwy).
     */
    /**
     * [minimal] (dawca ColorOS, system i vendor z jednej rodziny): tylko reguly funkcji z [features] (Wydajnosc
     * wbudowanej aplikacji) - bez regul aplikacji dawcy i HAL-i bazy pod AOSP; gdy polityka nie kompiluje sie bez
     * zmian albo z nimi, nic nie jest zmieniane i budowa trwa dalej.
     */
    private fun checkSepolicy(chosen: MutableMap<String, File>, outSys: File, donorImgs: Map<String, File> = emptyMap(), features: Set<String> = emptySet(),
                              port: HalPort? = null, minimal: Boolean = false) {
        step(tr("SELinux: kompilacja polityki (dawca + vendor bazy)", "SELinux: compiling policy (donor + base vendor)", "SELinux: компиляция политики (донор + vendor базы)"))
        val tSel = System.currentTimeMillis()
        fun cat(n: String, vararg paths: String): ByteArray? {
            val img = chosen[n] ?: return null
            for (p in paths) try { imgCat(img, p)?.let { return it } } catch (_: Exception) {}
            return null
        }
        fun sys(p: String) = cat("system", "system/$p", p)
        fun part(n: String, p: String) = cat(n, p) ?: sys("$n/$p")
        val ver = cat("vendor", "etc/selinux/plat_sepolicy_vers.txt")?.let { String(it).trim() }
        if (ver.isNullOrEmpty()) { log(tr("SELinux: brak vendor/etc/selinux/plat_sepolicy_vers.txt - pomijam sprawdzenie", "SELinux: no plat_sepolicy_vers.txt - check skipped", "SELinux: нет plat_sepolicy_vers.txt - проверка пропущена")); return }
        val plat = sys("etc/selinux/plat_sepolicy.cil")
        val pub = cat("vendor", "etc/selinux/plat_pub_versioned.cil")
        val vend = cat("vendor", "etc/selinux/vendor_sepolicy.cil")
        if (plat == null || pub == null || vend == null) {
            log(tr("SELinux: nie odczytano plikow polityki (plat_sepolicy: ${plat != null}, plat_pub_versioned: ${pub != null}, vendor_sepolicy: ${vend != null}) - pomijam sprawdzenie",
                "SELinux: policy files not read (plat_sepolicy: ${plat != null}, plat_pub_versioned: ${pub != null}, vendor_sepolicy: ${vend != null}) - check skipped",
                "SELinux: файлы политики не прочитаны (plat_sepolicy: ${plat != null}, plat_pub_versioned: ${pub != null}, vendor_sepolicy: ${vend != null}) - проверка пропущена"))
            return
        }
        val map = sys("etc/selinux/mapping/$ver.cil") ?: run {
            val have = chosen["system"]?.let { imgList(it, "system/etc/selinux/mapping") }?.filter { !it.contains("compat") }?.map { it.removeSuffix(".cil") }?.sorted()
            throw IOException(tr("SELinux: system dawcy nie ma mapping/$ver.cil - nie obsluguje vendora $ver bazy (ma: ${have?.joinToString() ?: "?"}). Init nie zaladuje polityki - bootloop. Przerywam.",
                "SELinux: donor system has no mapping/$ver.cil - it does not support base vendor $ver (has: ${have?.joinToString() ?: "?"}). Init cannot load the policy - bootloop. Stopping.",
                "SELinux: в системе донора нет mapping/$ver.cil - она не поддерживает vendor базы $ver (есть: ${have?.joinToString() ?: "?"}). Init не загрузит политику - бутлуп. Останавливаюсь."))
        }
        val gv = cat("vendor", "etc/selinux/genfs_labels_version.txt")?.let { String(it).trim() }
        // kolejnosc i zestaw jak w init (selinux.cpp, OpenSplitPolicy)
        val inputs = ArrayList<Pair<String, ByteArray>>()
        fun add(name: String, data: ByteArray?) { if (data != null) inputs += name to data }
        add("plat_sepolicy.cil", plat)
        add("plat_mapping_$ver.cil", map)
        add("plat_$ver.compat.cil", sys("etc/selinux/mapping/$ver.compat.cil"))
        if (!gv.isNullOrEmpty()) add("plat_sepolicy_genfs_$gv.cil", sys("etc/selinux/plat_sepolicy_genfs_$gv.cil"))
        add("system_ext_sepolicy.cil", part("system_ext", "etc/selinux/system_ext_sepolicy.cil"))
        add("system_ext_mapping_$ver.cil", part("system_ext", "etc/selinux/mapping/$ver.cil"))
        add("system_ext_$ver.compat.cil", part("system_ext", "etc/selinux/mapping/$ver.compat.cil"))
        add("product_sepolicy.cil", part("product", "etc/selinux/product_sepolicy.cil"))
        add("product_mapping_$ver.cil", part("product", "etc/selinux/mapping/$ver.cil"))
        add(PUB_CIL, pub)
        add("vendor_sepolicy.cil", vend)
        add("odm_sepolicy.cil", cat("odm", "etc/selinux/odm_sepolicy.cil"))
        val readT = mmss(System.currentTimeMillis() - tSel)
        val readKb = inputs.sumOf { it.second.size } / 1024
        log(tr("SELinux: pliki polityki: ${inputs.size} ($readKb KB) - $readT", "SELinux: policy files: ${inputs.size} ($readKb KB) - $readT", "SELinux: файлы политики: ${inputs.size} ($readKb КБ) - $readT"))

        // genfscon: ta sama sciezka z roznymi etykietami w dawcy i bazie -> init przerywa kompilacje polityki ("Problems
        // processing genfscon rules") i telefon restartuje sie na ekranie ostrzezenia. Zostaje etykieta vendora/odm bazy
        // (albo platformy), wpisy dawcy z inna etykieta wylaczone - w danych do secilc tutaj, w obrazach dawcy po kompilacji
        val genfs = CilGenfs.resolve(inputs.flatMap { (n, d) -> CilGenfs.parse(n, String(d)) }) { n ->
            when { n.startsWith("vendor_") || n.startsWith("odm_") || n == PUB_CIL -> 3; n.startsWith("plat_") -> 2; else -> 1 }
        }
        val genfsOrig = HashMap<String, ByteArray>()
        val genfsPatches = LinkedHashMap<String, List<Pair<Int, ByteArray>>>()
        for ((name, lines) in genfs.lines) {
            val i = inputs.indexOfFirst { it.first == name }
            if (i < 0) continue
            val (nd, patches) = CilGenfs.blank(inputs[i].second, lines)
            genfsOrig[name] = inputs[i].second
            genfsPatches[name] = patches
            inputs[i] = name to nd
        }
        if (genfs.conflicts.isNotEmpty()) {
            val n = genfs.conflicts.size
            fun desc(w: String) = genfs.conflicts.take(6).joinToString("; ") { c ->
                "${c.fs} ${c.path}: ${c.kept.type} (${c.kept.file.removeSuffix(".cil")}) $w ${c.dropped.joinToString { "${it.type} (${it.file.removeSuffix(".cil")})" }}"
            } + if (n > 6) " ... (+${n - 6})" else ""
            log(tr("SELinux: genfscon - $n sciezek z roznymi etykietami w dawcy i bazie (init przerwalby kompilacje polityki - restart na ekranie ostrzezenia): ${desc("zamiast")} - zostaja etykiety bazy, wpisy dawcy wylaczone",
                "SELinux: genfscon - $n paths with different labels in donor and base (init would abort compiling the policy - reboot at the warning screen): ${desc("instead of")} - base labels kept, donor entries disabled",
                "SELinux: genfscon - путей с разными метками у донора и базы: $n (init прервал бы компиляцию политики - перезагрузка на экране предупреждения): ${desc("вместо")} - метки базы оставлены, записи донора отключены"))
        }
        if (genfs.unresolved.isNotEmpty()) log(tr("SELinux: genfscon - rozne etykiety w samej bazie, nie poprawiam: ${genfs.unresolved.take(6).joinToString { "${it.first} ${it.second}" }}",
            "SELinux: genfscon - different labels within the base itself, not fixed: ${genfs.unresolved.take(6).joinToString { "${it.first} ${it.second}" }}",
            "SELinux: genfscon - разные метки внутри самой базы, не исправляю: ${genfs.unresolved.take(6).joinToString { "${it.first} ${it.second}" }}"))

        val suffix = "_" + ver.replace('.', '_')
        // bez komentarzy CIL (';' do konca linii)
        val texts = inputs.associate { (n, d) -> n to String(d).lineSequence().joinToString("\n") { it.substringBefore(';') } }
        val declared = texts.values.flatMapTo(HashSet()) { t -> CIL_DECL.groups(t) }
        val vendorSide = listOfNotNull(texts["vendor_sepolicy.cil"], texts["odm_sepolicy.cil"])
        val dup = run {
            val donorSide = listOfNotNull(texts["system_ext_sepolicy.cil"], texts["product_sepolicy.cil"]).flatMapTo(HashSet()) { t -> CIL_TYPE.groups(t) }
            vendorSide.flatMapTo(HashSet()) { t -> CIL_TYPE.groups(t) }.intersect(donorSide)
        }
        // wersjonowane nazwy uzyte przez vendor/odm, ktorych nikt nie deklaruje (z systemu ColorOS)
        val extra = LinkedHashSet<String>()
        val versioned = Regex("""\b([A-Za-z0-9_]+$suffix)\b""")
        vendorSide.forEach { t -> versioned.groups(t).forEach { name -> if (name !in declared) extra += name } }
        fun short(l: Collection<String>) = l.take(12).joinToString() + if (l.size > 12) " ... (+${l.size - 12})" else ""
        fun pubWithExtra(): ByteArray = if (extra.isEmpty()) pub else (String(pub).trimEnd() + "\n; Franken: atrybuty z systemu ColorOS, ktorych nie ma dawca AOSP (puste)\n" +
            extra.joinToString("") { "(typeattribute $it)\n" }).toByteArray()

        // aplikacje dawcy z domenami, dla ktorych reguly byly w vendorze dawcy (np. aparat OnePlus: opluscamera_app)
        val app = if (minimal) null else try {
            fun dcat(n: String, p: String) = donorImgs[n]?.let { img -> try { imgCat(img, p) } catch (_: Exception) { null } }?.let { String(it) }
            val donorCil = listOfNotNull(dcat("vendor", "etc/selinux/vendor_sepolicy.cil"), dcat("odm", "etc/selinux/odm_sepolicy.cil")).joinToString("\n").ifEmpty { null }
            // konteksty (sciezki, wlasciwosci, uslugi) - do tlumaczenia typow vendora dawcy na typy bazy
            fun dctx(kind: String) = listOfNotNull(dcat("vendor", "etc/selinux/vendor_$kind"), dcat("odm", "etc/selinux/odm_$kind")).joinToString("\n")
            fun bctx(kind: String) = listOfNotNull(sys("etc/selinux/plat_$kind"), part("system_ext", "etc/selinux/system_ext_$kind"), part("product", "etc/selinux/product_$kind"),
                cat("vendor", "etc/selinux/vendor_$kind"), cat("odm", "etc/selinux/odm_$kind")).joinToString("\n") { String(it) }
            val kinds = listOf("file_contexts", "property_contexts", "service_contexts", "hwservice_contexts")
            val dc = if (donorCil == null) CilApps.Ctx() else kinds.map { dctx(it) }.let { CilApps.Ctx(it[0], it[1], it[2], it[3]) }
            val bc = if (donorCil == null) CilApps.Ctx() else kinds.map { bctx(it) }.let { CilApps.Ctx(it[0], it[1], it[2], it[3]) }
            CilApps.build(texts, declared + extra, ver,
                listOfNotNull(part("system_ext", "etc/selinux/system_ext_seapp_contexts"), part("product", "etc/selinux/product_seapp_contexts")).joinToString("\n") { String(it) },
                listOfNotNull(cat("vendor", "etc/selinux/vendor_seapp_contexts"), cat("odm", "etc/selinux/odm_seapp_contexts")).joinToString("\n") { String(it) },
                donorCil, dcat("vendor", "etc/selinux/plat_sepolicy_vers.txt")?.trim(), dc, bc)
        } catch (e: Exception) {
            log(tr("SELinux: aplikacje dawcy - nie odczytano regul (${e.message}) - pomijam", "SELinux: donor apps - rules not read (${e.message}) - skipped", "SELinux: приложения донора - правила не прочитаны (${e.message}) - пропущено")); null
        }
        val appRules = app?.rules.orEmpty().toMutableList()
        // HAL-e vendora/odm bazy pod systemem AOSP (BASE_HAL_RULES) - tylko gdy domena i wszystkie typy istnieja
        val privApps = privAppDomains(listOfNotNull(sys("etc/selinux/plat_seapp_contexts"), part("system_ext", "etc/selinux/system_ext_seapp_contexts"),
            part("product", "etc/selinux/product_seapp_contexts")).joinToString("\n") { String(it) }, declared)
        fun expand(r: String): List<String> = if (PRIV_APP in r) privApps.map { r.replace(PRIV_APP, it) } else listOf(r)
        val halRules = ArrayList<String>()
        val halSets = ArrayList<HalRules>()
        val halAll = HashMap<HalRules, List<String>>()
        val propCtx = listOfNotNull(sys("etc/selinux/plat_property_contexts"), cat("vendor", "etc/selinux/vendor_property_contexts"),
            cat("odm", "etc/selinux/odm_property_contexts")).joinToString("\n") { String(it) }
        val aodSet = if (FEATURE_AOD !in features) null else aodRules(vendorSide, propCtx)
        val perfSet = if (FEATURE_PERF !in features) null else perfRules(texts.values.toList(), propCtx)
        val battSet = if (FEATURE_BATT !in features) null else battRules(texts.values.toList(), perfSet != null)
        for (h in (if (minimal) emptyList() else BASE_HAL_RULES) + listOfNotNull(aodSet, perfSet, battSet)) {
            if (h.feature != null && h.feature !in features) continue
            if (h.domain !in declared) continue
            val all = h.rules.flatMap(::expand)
            val ok = all.filter { r -> typeTokens(r).all { it in declared } }
            if (ok.isEmpty()) continue
            halRules += ok; halSets += h; halAll[h] = all
        }
        val halDoms = halSets.map { it.domain }
        // usluga HAL przenoszona z vendora dawcy (Dolby) - jej typy i reguly z vendor_sepolicy.cil dawcy
        val portRes = port?.let { pt ->
            try {
                val dCil = listOfNotNull(donorImgs["vendor"], donorImgs["odm"]).mapNotNull { img ->
                    val n = if (img == donorImgs["vendor"]) "vendor" else "odm"
                    try { imgCat(img, "etc/selinux/${n}_sepolicy.cil")?.let { String(it) } } catch (_: Exception) { null }
                }.joinToString("\n")
                val dVer = donorImgs["vendor"]?.let { try { imgCat(it, "etc/selinux/plat_sepolicy_vers.txt")?.let { b -> String(b).trim() } } catch (_: Exception) { null } }
                if (dCil.isBlank()) null
                else CilHal.build(dCil, dVer, pt.seeds, declared + extra, texts.values.flatMapTo(HashSet()) { t -> CIL_TYPE.groups(t) },
                    CilApps.classPerms(texts.getValue("plat_sepolicy.cil")))
            } catch (e: Exception) {
                log(tr("SELinux: ${pt.name} - nie odczytano regul dawcy (${e.message})", "SELinux: ${pt.name} - donor rules not read (${e.message})", "SELinux: ${pt.name} - правила донора не прочитаны (${e.message})")); null
            }
        }
        val portRules = portRes?.rules.orEmpty().toMutableList()
        var portFallback: String? = null
        if (halSets.any { s -> s.rules.any { PRIV_APP in it } })
            log(tr("SELinux: domeny aplikacji uprzywilejowanych dawcy (seapp_contexts): ${privApps.joinToString()} - reguly dla wbudowanego Franken Flashera dla kazdej",
                "SELinux: donor privileged app domains (seapp_contexts): ${privApps.joinToString()} - rules for the embedded Franken Flasher for each",
                "SELinux: домены привилегированных приложений донора (seapp_contexts): ${privApps.joinToString()} - правила для встроенного Franken Flasher для каждого"))
        val prepT = mmss(System.currentTimeMillis() - tSel)
        log(tr("SELinux: reguly przygotowane (aplikacje dawcy: ${appRules.size}, HAL-e bazy: ${halRules.size}${if (port != null) ", ${port.name} z dawcy: ${portRules.size}" else ""}) - $prepT",
            "SELinux: rules prepared (donor apps: ${appRules.size}, base HALs: ${halRules.size}${if (port != null) ", ${port.name} from donor: ${portRules.size}" else ""}) - $prepT",
            "SELinux: правила подготовлены (приложения донора: ${appRules.size}, HAL базы: ${halRules.size}${if (port != null) ", ${port.name} от донора: ${portRules.size}" else ""}) - $prepT"))
        val vendBase = String(vend).trimEnd() + "\n"
        val vendLines = vendBase.count { it == '\n' }
        // numer (od 1) pierwszej reguly kazdego dopisanego bloku w ostatnio zapisanym pliku (-1 = brak bloku)
        var halFirst = -1
        var appFirst = -1
        var portFirst = -1
        fun vendWithApp(): ByteArray {
            halFirst = -1; appFirst = -1; portFirst = -1
            if (appRules.isEmpty() && halRules.isEmpty() && portRules.isEmpty()) return vend
            val sb = StringBuilder(vendBase)
            var next = vendLines + 1
            fun block(header: String, rules: List<String>): Int {
                if (rules.isEmpty()) return -1
                sb.append(header).append('\n'); next++
                val first = next
                rules.forEach { sb.append(it).append('\n') }
                next += rules.size
                return first
            }
            halFirst = block("; Franken: HAL-e bazy pod systemem AOSP (${halDoms.joinToString()})", halRules)
            appFirst = block("; Franken: reguly vendora dla aplikacji dawcy (${app?.domains?.keys?.joinToString()})", appRules)
            portFirst = block("; Franken: ${port?.name} z vendora dawcy (${portRes?.domain})", portRules)
            return sb.toString().toByteArray()
        }
        var appDropped = 0
        var appFallback: String? = null
        var halDropped = 0
        var halFallback: String? = null

        val dir = File(work, "selinux").apply { deleteRecursively(); mkdirs() }
        val files = inputs.map { (n, d) -> File(dir, n).apply { writeBytes(d) } }
        var verdict: String? = null    // null = OK
        var rounds = 0
        val compiled: Boolean = try {
            while (true) {
                val n = rounds + 1
                phase(tr("SELinux: secilc - runda $n", "SELinux: secilc - round $n", "SELinux: secilc - проход $n"))
                val tR = System.currentTimeMillis()
                File(dir, PUB_CIL).writeBytes(pubWithExtra())
                File(dir, "vendor_sepolicy.cil").writeBytes(vendWithApp())
                val err = secilc(files, dir)
                val rT = mmss(System.currentTimeMillis() - tR)
                log(tr("SELinux: secilc runda $n: ${if (err == null) "OK" else "blad"} - $rT", "SELinux: secilc round $n: ${if (err == null) "OK" else "error"} - $rT", "SELinux: secilc проход $n: ${if (err == null) "OK" else "ошибка"} - $rT"))
                if (err == null) { verdict = null; break }
                rounds++
                if (appRules.isNotEmpty() || halRules.isNotEmpty() || portRules.isNotEmpty()) {
                    // blad w dopisanych regulach (HAL-e bazy, aplikacje) -> ta regula wylatuje; w przenoszonej usludze -> cala
                    val lines = Regex("""vendor_sepolicy\.cil:(\d+)""").groups(err).map { it.toInt() }
                    if (portFirst > 0 && lines.any { it - portFirst in portRules.indices } && rounds <= 60) {
                        portFallback = err.lines().firstOrNull { it.isNotBlank() }
                        portRules.clear()
                        continue
                    }
                    val badHal = if (halFirst < 0) sortedSetOf<Int>() else lines.map { it - halFirst }.filter { it in halRules.indices }.toSortedSet()
                    val bad = if (appFirst < 0) sortedSetOf<Int>() else lines.map { it - appFirst }.filter { it in appRules.indices }.toSortedSet()
                    if ((bad.isNotEmpty() || badHal.isNotEmpty()) && appDropped + halDropped < 25 && rounds <= 60) {
                        bad.sortedDescending().forEach { appRules.removeAt(it); appDropped++ }
                        badHal.sortedDescending().forEach { halRules.removeAt(it); halDropped++ }
                        continue
                    }
                }
                val m = Regex("""Failed to resolve \S+ statement at (\S+?):(\d+)""").find(err)
                val src = m?.groupValues?.get(1)?.let { File(it).let { f -> if (f.isAbsolute) f else File(dir, it) } }?.takeIf { it.isFile }
                val stmt = src?.useLines { s -> s.drop(m!!.groupValues[2].toInt() - 1).firstOrNull() }?.trim()
                val cand = stmt?.let { s -> Regex("""[A-Za-z0-9_]+""").values(s).filter { it.endsWith(suffix) }.toSet() + typeTokens(s) }.orEmpty()
                val missing = cand.filter { it !in declared && it !in extra }.toSet()
                if ((missing.isEmpty() || rounds > 40) && portRules.isNotEmpty() && rounds <= 62) {
                    // nie wiadomo, ktora regula - najpierw wylatuje przenoszona usluga (najnowsze reguly)
                    portFallback = err.lines().firstOrNull { it.isNotBlank() }
                    portRules.clear()
                    continue
                }
                if ((missing.isEmpty() || rounds > 40) && appRules.isNotEmpty() && rounds <= 62) {
                    // nie wiadomo, ktora regula - najpierw zostaja tylko podstawowe, potem zadne
                    appFallback = err.lines().firstOrNull { it.isNotBlank() }
                    val ess = appRules.filter { it in app!!.essential }
                    appDropped += appRules.size - (if (ess.size < appRules.size) ess.size else 0)
                    if (ess.size < appRules.size) { appRules.clear(); appRules += ess } else appRules.clear()
                    continue
                }
                if ((missing.isEmpty() || rounds > 40) && halRules.isNotEmpty() && rounds <= 62) {
                    halFallback = err.lines().firstOrNull { it.isNotBlank() }
                    halDropped += halRules.size; halRules.clear()
                    continue
                }
                if (missing.isEmpty() || rounds > 40) {
                    verdict = err.lines().filter { it.isNotBlank() }.take(4).joinToString(" | ") + (if (src != null && stmt != null) " | ${src.name}: ${stmt.take(200)}" else "")
                    break
                }
                extra += missing
            }
            true
        } catch (e: Exception) {
            if (e is SecilcTimeout || e is InterruptedException) throw e
            log(tr("SELinux: secilc niedostepny (${e.message}) - sprawdzenie przyblizone", "SELinux: secilc unavailable (${e.message}) - approximate check", "SELinux: secilc недоступен (${e.message}) - приблизительная проверка"))
            false
        } finally { dir.deleteRecursively() }

        // wylaczone wpisy genfscon dawcy - do obrazow (niezaleznie od wyniku secilc: konflikt i tak zatrzymalby init)
        if (genfsPatches.isNotEmpty()) {
            phase(tr("SELinux: genfscon - zapis do obrazow dawcy", "SELinux: genfscon - writing donor images", "SELinux: genfscon - запись в образы донора"))
            fun has(n: String, p: String) = chosen[n]?.let { img -> try { imgCat(img, p) != null } catch (_: Exception) { false } } == true
            fun sysLoc(p: String) = when { has("system", "system/$p") -> "system" to "system/$p"; has("system", p) -> "system" to p; else -> null }
            val done = ArrayList<String>()
            for ((name, patches) in genfsPatches) {
                val loc = when {
                    name == "plat_sepolicy.cil" || name.startsWith("plat_sepolicy_genfs_") -> sysLoc("etc/selinux/$name")
                    name == "system_ext_sepolicy.cil" || name == "product_sepolicy.cil" -> {
                        val part = name.removeSuffix("_sepolicy.cil")
                        if (has(part, "etc/selinux/$name")) part to "etc/selinux/$name" else sysLoc("$part/etc/selinux/$name")
                    }
                    else -> null
                } ?: throw IOException(tr("SELinux: genfscon - nie wiem, gdzie lezy $name w obrazach dawcy. Przerywam (bez poprawki system by nie wstal).",
                    "SELinux: genfscon - $name not found in the donor images. Stopping (the system would not boot without the fix).",
                    "SELinux: genfscon - не найдено, где лежит $name в образах донора. Останавливаюсь (без исправления система не загрузится)."))
                patchSameSize(chosen, outSys, loc.first, loc.second, genfsOrig.getValue(name), patches)
                done += "${loc.first}/${loc.second.removePrefix("system/")} (${patches.size})"
            }
            log(tr("SELinux: genfscon - wylaczone wpisy dawcy zapisane: ${done.joinToString()}",
                "SELinux: genfscon - disabled donor entries written: ${done.joinToString()}",
                "SELinux: genfscon - отключённые записи донора записаны: ${done.joinToString()}"))
        }

        // puste atrybuty dla nazw z systemu ColorOS bazy (server_202504, sh_202504...) sa bezpieczne - init kompiluje z -m,
        // a miksy AOSP na tym samym vendorze wstaja z nimi (RMX8899 GT 8 Pro EX01 na bazie CN01, 2026-12-06: tylko przez nie
        // Wydajnosc byla pomijana); zmieniamy vendor tylko wtedy, gdy cala polityka z nimi sie skompilowala
        if (minimal && (!compiled || verdict != null || halRules.isEmpty())) {
            log(tr("SELinux (Wydajnosc, dawca ColorOS): reguly NIE dopisane (${when { !compiled -> "brak secilc - nie da sie sprawdzic"; verdict != null -> "polityka sie nie kompiluje: $verdict"; else -> "nie kompiluja sie${halFallback?.let { ": $it" } ?: ""}" }}) - vendor bez zmian, ekrany Wydajnosc pominiete",
                "SELinux (Performance, ColorOS donor): rules NOT added (${when { !compiled -> "no secilc - cannot verify"; verdict != null -> "the policy does not compile: $verdict"; else -> "they do not compile${halFallback?.let { ": $it" } ?: ""}" }}) - vendor unchanged, Performance screens skipped",
                "SELinux (Производительность, донор ColorOS): правила НЕ добавлены (${when { !compiled -> "нет secilc - проверить нельзя"; verdict != null -> "политика не компилируется: $verdict"; else -> "не компилируются${halFallback?.let { ": $it" } ?: ""}" }}) - vendor без изменений, экраны Производительность пропущены"))
            return
        }
        if (dup.isNotEmpty()) log(tr("SELinux: te same typy w dawcy i vendorze (${dup.size}): ${short(dup.sorted())} - dozwolone (init kompiluje z -m)",
            "SELinux: same types in donor and vendor (${dup.size}): ${short(dup.sorted())} - allowed (init compiles with -m)",
            "SELinux: одинаковые типы у донора и в vendor (${dup.size}): ${short(dup.sorted())} - допустимо (init компилирует с -m)"))
        verdict?.let { v ->
            // "Problems processing <genfscon|portcon|...> rules": sprzeczne konteksty - ta sama kontrola w libsepol init (od 3.4)
            val fatal = v.contains("Failed to resolve") || v.contains("Re-declaration") || v.contains("Problems processing")
            if (fatal) throw IOException(tr("SELinux: polityka sie nie skompiluje przy starcie: $v - system by nie wstal. Przerywam.",
                "SELinux: the policy will not compile at boot: $v - the system would not boot. Stopping.",
                "SELinux: политика не скомпилируется при загрузке: $v - система не загрузится. Останавливаюсь."))
            log(tr("SELinux: UWAGA - secilc ($secilcUsed) zglosil blad (moze inna wersja libsepol niz w dawcy): $v - ryzyko bootloopa",
                "SELinux: WARNING - secilc ($secilcUsed) reported an error (maybe a different libsepol than the donor): $v - bootloop risk",
                "SELinux: ВНИМАНИЕ - secilc ($secilcUsed) сообщил об ошибке (возможно, другая libsepol, чем у донора): $v - риск бутлупа"))
        }
        // reguly aplikacji tylko gdy cala polityka z nimi sie skompilowala
        val appOk = compiled && verdict == null && appRules.isNotEmpty()
        if (app != null) {
            val doms = app.domains.entries.joinToString { (d, p) -> if (p.isEmpty()) d else "$d (${p.joinToString()})" }
            if (appOk) log(tr("SELinux: aplikacje dawcy bez regul w vendorze bazy: $doms - dopisano ${appRules.size} regul do vendor_sepolicy.cil " +
                    "(podstawowe app_domain: ${app.essential.count { it in appRules }}, z vendora dawcy: ${app.fromDonor}, z vendora bazy: ${app.fromBase.entries.filter { it.value > 0 }.joinToString { "${it.key} ${it.value}" }.ifEmpty { "0" }}; " +
                    "odrzucone przed kompilacja: ${app.rejected}, przez secilc: $appDropped${appFallback?.let { " ($it)" } ?: ""})" +
                    (if (app.translated.isEmpty()) "" else "; typy dawcy -> bazy (te same sciezki/uslugi): " + app.translated.entries.joinToString { "${it.key}->${it.value}" }),
                "SELinux: donor apps without base vendor rules: $doms - added ${appRules.size} rules to vendor_sepolicy.cil " +
                    "(app_domain basics: ${app.essential.count { it in appRules }}, from donor vendor: ${app.fromDonor}, from base vendor: ${app.fromBase.entries.filter { it.value > 0 }.joinToString { "${it.key} ${it.value}" }.ifEmpty { "0" }}; " +
                    "rejected before compiling: ${app.rejected}, by secilc: $appDropped${appFallback?.let { " ($it)" } ?: ""})" +
                    (if (app.translated.isEmpty()) "" else "; donor -> base types (same paths/services): " + app.translated.entries.joinToString { "${it.key}->${it.value}" }),
                "SELinux: приложения донора без правил в vendor базы: $doms - добавлено ${appRules.size} правил в vendor_sepolicy.cil " +
                    "(основа app_domain: ${app.essential.count { it in appRules }}, из vendor донора: ${app.fromDonor}, из vendor базы: ${app.fromBase.entries.filter { it.value > 0 }.joinToString { "${it.key} ${it.value}" }.ifEmpty { "0" }}; " +
                    "отклонено до компиляции: ${app.rejected}, secilc: $appDropped${appFallback?.let { " ($it)" } ?: ""})" +
                    (if (app.translated.isEmpty()) "" else "; типы донора -> базы (те же пути/службы): " + app.translated.entries.joinToString { "${it.key}->${it.value}" })))
            else log(tr("SELinux: aplikacje dawcy bez regul w vendorze bazy: $doms - reguly NIE dopisane (${if (!compiled) "brak secilc - nie da sie sprawdzic" else "nie kompiluja sie${appFallback?.let { ": $it" } ?: ""}"}) - te aplikacje moga sie wylaczac",
                "SELinux: donor apps without base vendor rules: $doms - rules NOT added (${if (!compiled) "no secilc - cannot verify" else "they do not compile${appFallback?.let { ": $it" } ?: ""}"}) - these apps may crash",
                "SELinux: приложения донора без правил в vendor базы: $doms - правила НЕ добавлены (${if (!compiled) "нет secilc - проверить нельзя" else "не компилируются${appFallback?.let { ": $it" } ?: ""}"}) - эти приложения могут падать"))
        }
        // reguly HAL-i bazy - tak samo: tylko gdy cala polityka z nimi sie skompilowala
        val halOk = compiled && verdict == null && halRules.isNotEmpty()
        if (halDoms.isNotEmpty()) {
            val kept = halSets.filter { s -> halAll.getValue(s).any { it in halRules } }
            if (halOk) log(tr("SELinux: HAL-e bazy pod systemem AOSP: ${halDoms.joinToString()} - dopisano ${halRules.size} regul do vendor_sepolicy.cil (" +
                    kept.joinToString("; ") { "${it.namePl}: ${it.whyPl}" } + ")" +
                    (if (halDropped > 0) "; odrzucone przez secilc: $halDropped${halFallback?.let { " ($it)" } ?: ""}" else ""),
                "SELinux: base HALs under the AOSP system: ${halDoms.joinToString()} - added ${halRules.size} rules to vendor_sepolicy.cil (" +
                    kept.joinToString("; ") { "${it.nameEn}: ${it.whyEn}" } + ")" +
                    (if (halDropped > 0) "; rejected by secilc: $halDropped${halFallback?.let { " ($it)" } ?: ""}" else ""),
                "SELinux: HAL базы под системой AOSP: ${halDoms.joinToString()} - добавлено ${halRules.size} правил в vendor_sepolicy.cil (" +
                    kept.joinToString("; ") { "${it.nameEn}: ${it.whyEn}" } + ")" +
                    (if (halDropped > 0) "; отклонено secilc: $halDropped${halFallback?.let { " ($it)" } ?: ""}" else "")))
            else log(tr("SELinux: HAL-e bazy pod systemem AOSP: ${halDoms.joinToString()} - reguly NIE dopisane (${if (!compiled) "brak secilc - nie da sie sprawdzic" else "nie kompiluja sie${halFallback?.let { ": $it" } ?: ""}"}) - " +
                    halSets.joinToString { it.namePl } + " bez trybu permissive nie zadziala",
                "SELinux: base HALs under the AOSP system: ${halDoms.joinToString()} - rules NOT added (${if (!compiled) "no secilc - cannot verify" else "they do not compile${halFallback?.let { ": $it" } ?: ""}"}) - " +
                    halSets.joinToString { it.nameEn } + " will not work without permissive mode",
                "SELinux: HAL базы под системой AOSP: ${halDoms.joinToString()} - правила НЕ добавлены (${if (!compiled) "нет secilc - проверить нельзя" else "не компилируются${halFallback?.let { ": $it" } ?: ""}"}) - " +
                    halSets.joinToString { it.nameEn } + " не будут работать без режима permissive"))
        }
        val portOk = compiled && verdict == null && portRules.isNotEmpty()
        if (port != null) {
            port.policyOk = portOk
            if (portOk) log(tr("SELinux: ${port.name} z vendora dawcy - dopisano ${portRules.size} regul do vendor_sepolicy.cil (domena ${portRes?.domain}, " +
                    "nowe typy i atrybuty: ${portRes?.own?.filter { it !in declared }?.joinToString()}; z dawcy: ${portRes?.fromDonor}, odrzucone: ${portRes?.rejected})",
                "SELinux: ${port.name} from donor vendor - added ${portRules.size} rules to vendor_sepolicy.cil (domain ${portRes?.domain}, " +
                    "new types and attributes: ${portRes?.own?.filter { it !in declared }?.joinToString()}; from donor: ${portRes?.fromDonor}, rejected: ${portRes?.rejected})",
                "SELinux: ${port.name} из vendor донора - добавлено ${portRules.size} правил в vendor_sepolicy.cil (домен ${portRes?.domain}, " +
                    "новые типы и атрибуты: ${portRes?.own?.filter { it !in declared }?.joinToString()}; от донора: ${portRes?.fromDonor}, отклонено: ${portRes?.rejected})"))
            else log(tr("SELinux: ${port.name} z vendora dawcy - reguly NIE dopisane (${when { portRes == null -> "brak domeny uslugi w polityce dawcy"; !compiled -> "brak secilc - nie da sie sprawdzic"; else -> "nie kompiluja sie${portFallback?.let { ": $it" } ?: ""}" }}) - ${port.name} nie zostanie przeniesiony",
                "SELinux: ${port.name} from donor vendor - rules NOT added (${when { portRes == null -> "service domain not found in donor policy"; !compiled -> "no secilc - cannot verify"; else -> "they do not compile${portFallback?.let { ": $it" } ?: ""}" }}) - ${port.name} will not be ported",
                "SELinux: ${port.name} из vendor донора - правила НЕ добавлены (${when { portRes == null -> "домен службы не найден в политике донора"; !compiled -> "нет secilc - проверить нельзя"; else -> "не компилируются${portFallback?.let { ": $it" } ?: ""}" }}) - ${port.name} не будет перенесён"))
        }
        if (extra.isNotEmpty() || appOk || halOk || portOk) {
            val v = chosen.getValue("vendor")
            if (fsType(v) != "erofs") {
                if (extra.isNotEmpty()) throw IOException(tr("SELinux: vendor bazy wymaga ${extra.size} atrybutow (${short(extra)}), ale nie jest EROFS - nie moge go poprawic. Przerywam.",
                    "SELinux: base vendor needs ${extra.size} attributes (${short(extra)}) but is not EROFS - cannot patch it. Stopping.",
                    "SELinux: vendor базы нужны атрибуты (${extra.size}: ${short(extra)}), но он не EROFS - исправить нельзя. Останавливаюсь."))
                log(tr("SELinux: vendor bazy nie jest EROFS - reguly aplikacji dawcy i HAL-i bazy pominiete", "SELinux: base vendor is not EROFS - donor app and base HAL rules skipped", "SELinux: vendor базы не EROFS - правила для приложений донора и HAL базы пропущены"))
                port?.policyOk = false
            } else {
                phase(tr("SELinux: zapis vendor.img", "SELinux: writing vendor.img", "SELinux: запись vendor.img"))
                val out = File(outSys, "vendor.img")
                if (v.canonicalPath != out.canonicalPath) copyImage(v, out)
                ErofsPatcher(out).use { p ->
                    if (extra.isNotEmpty()) p.putFile("etc/selinux/$PUB_CIL", pubWithExtra())
                    if (appOk || halOk || portOk) p.putFile("etc/selinux/vendor_sepolicy.cil", vendWithApp())
                    p.commit()
                }
                checkImage(out)
                chosen["vendor"] = out
                if (appOk || halOk || portOk || extra.isNotEmpty()) disablePrecompiled(chosen, outSys, sys("etc/selinux/plat_sepolicy_and_mapping.sha256"))
                // funkcje, ktore potrzebuja swoich regul w calosci (np. dotknij dwukrotnie -> wbudowana aplikacja)
                if (halOk) halSets.filter { s -> s.feature != null && halAll.getValue(s).all { it in halRules } }.forEach { featuresReady += it.feature!! }
                if (extra.isNotEmpty()) log(tr("SELinux: vendor - dopisano ${extra.size} pustych atrybutow do etc/selinux/$PUB_CIL: ${short(extra)} (nazwy z systemu ColorOS, ktorych nie ma dawca - reguly vendora dla nich nic nie robia)",
                    "SELinux: vendor - added ${extra.size} empty attributes to etc/selinux/$PUB_CIL: ${short(extra)} (ColorOS system names the donor lacks - vendor rules for them do nothing)",
                    "SELinux: vendor - добавлено ${extra.size} пустых атрибутов в etc/selinux/$PUB_CIL: ${short(extra)} (имена из системы ColorOS, которых нет у донора - правила vendor для них ничего не делают)"))
            }
        }
        if (compiled && verdict == null) log(tr("SELinux: OK - polityka kompiluje sie jak przy starcie ($secilcUsed, ${inputs.size} plikow${if (extra.isEmpty() && !appOk && !halOk && !portOk) "" else ", z poprawka vendora"})",
            "SELinux: OK - the policy compiles as at boot ($secilcUsed, ${inputs.size} files${if (extra.isEmpty() && !appOk && !halOk && !portOk) "" else ", with the vendor fix"})",
            "SELinux: OK - политика компилируется как при загрузке ($secilcUsed, ${inputs.size} файлов${if (extra.isEmpty() && !appOk && !halOk && !portOk) "" else ", с исправлением vendor"})"))
        if (!compiled) log(tr("SELinux: przyblizone - bez kompilacji nie da sie wykluczyc bootloopa", "SELinux: approximate - without compiling a bootloop cannot be ruled out", "SELinux: приблизительно - без компиляции бутлуп нельзя исключить"))
    }

    /**
     * Nazwy w miejscu typu/atrybutu w regule CIL: zrodlo i cel allow/typetransition, atrybut i wyrazenie
     * typeattributeset. Wynik typetransition (musi byc typem) - nie, tego nie da sie zastapic pustym atrybutem.
     */
    /**
     * Reguly dla jasnosci AOD ([FEATURE_AOD]): wbudowany Franken Flasher ustawia wlasciwosc [AOD_PROP], a init (skrypt
     * [AOD_RC_PATH] w product) zapisuje ja do [AOD_NODE]. Typ wlasciwosci i typ pliku sysfs z polityki bazy: najdluzszy
     * pasujacy wpis property_contexts i genfscon sysfs (bez wpisu - "sysfs").
     */
    private fun aodRules(vendorSide: List<String>, propContexts: String): HalRules {
        var best = -1
        var prop: String? = null
        for (l in propContexts.lines()) {
            val c = l.substringBefore('#').trim().split(WS)
            if (c.size < 2) continue
            val exact = c.getOrNull(2) == "exact"
            val ok = if (exact) c[0] == AOD_PROP else c[0] == "*" || AOD_PROP.startsWith(c[0])
            val len = if (c[0] == "*") 0 else c[0].length
            if (ok && len > best) { best = len; prop = c[1].split(':').getOrNull(2) }
        }
        // bez pasujacego wpisu property_service nadaje kontekst domyslny
        if (prop == null) prop = "default_prop"
        val rel = AOD_NODE.removePrefix("/sys")
        var sysfs = "sysfs"
        var bestPath = -1
        for (t in vendorSide) for (m in GENFS_SYSFS.findAll(t)) {
            val path = m.groupValues[1]
            if ((rel == path || rel.startsWith(path.trimEnd('/') + "/")) && path.length > bestPath) { bestPath = path.length; sysfs = m.groupValues[2] }
        }
        return HalRules("init", "jasnosc AOD", "AOD brightness",
            "wbudowany Franken Flasher ustawia $AOD_PROP ($prop), init zapisuje $AOD_NODE ($sysfs)",
            "the embedded Franken Flasher sets $AOD_PROP ($prop), init writes $AOD_NODE ($sysfs)", listOf(
            "(allow $PRIV_APP $prop (property_service (set)))",
            "(allow $PRIV_APP $prop (file (read getattr map open)))",
            "(allow $PRIV_APP property_socket (sock_file (write)))",
            "(allow $PRIV_APP init (unix_stream_socket (connectto)))",
            "(allow $PRIV_APP $sysfs (file (read getattr open)))",
            "(allow init $sysfs (file (write open getattr)))",
        ), feature = FEATURE_AOD)
    }

    /**
     * precompiled_sepolicy w odm/vendor: init laduje go zamiast kompilowac polityke, gdy jego sumy (plat, system_ext,
     * product) zgadzaja sie z systemem - wtedy zmiany w vendor_sepolicy.cil nic nie daja. Miks GT 8 Pro EX01 na bazie
     * RMX8899 CN01 (2026-12-06): ta sama polityka systemu, sumy zgodne - reguly Wydajnosc nie dzialaly ("Permission denied"
     * przy ustawianiu vendor.franken.*). Inna suma plat = init kompiluje polityke przy starcie (sprawdzona przez secilc).
     */
    private fun disablePrecompiled(chosen: MutableMap<String, File>, outSys: File, systemSha: ByteArray?) {
        val f = "etc/selinux/precompiled_sepolicy.plat_sepolicy_and_mapping.sha256"
        val sys = systemSha?.let { String(it).trim() }
        val marker = "franken: polityka kompilowana przy starcie (zmieniony vendor_sepolicy.cil)\n".toByteArray()
        for (part in listOf("odm", "vendor")) {
            val img = chosen[part] ?: continue
            if (fsType(img) != "erofs") continue
            val old = try { imgCat(img, f)?.let { String(it).trim() } } catch (_: Exception) { null } ?: continue
            val out = File(outSys, "$part.img")
            if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
            ErofsPatcher(out).use { p -> p.putFile(f, marker); p.commit() }
            checkImage(out)
            chosen[part] = out
            val same = sys != null && old == sys
            log(tr("SELinux: $part/etc/selinux/precompiled_sepolicy ${if (same) "pasowal do systemu dawcy - init ladowal go i pomijal zmiany vendora" else "nie pasowal do systemu dawcy"}; " +
                    "suma zmieniona - init skompiluje polityke przy starcie (z regulami Frankena)",
                "SELinux: $part/etc/selinux/precompiled_sepolicy ${if (same) "matched the donor system - init loaded it and ignored the vendor changes" else "did not match the donor system"}; " +
                    "hash changed - init compiles the policy at boot (with Franken rules)",
                "SELinux: $part/etc/selinux/precompiled_sepolicy ${if (same) "совпадал с системой донора - init загружал его и пропускал изменения vendor" else "не совпадал с системой донора"}; " +
                    "сумма изменена - init скомпилирует политику при загрузке (с правилами Franken)"))
        }
    }

    /** Typ SELinux wlasciwosci [name] wedlug property_contexts (najdluzszy pasujacy wpis; bez wpisu default_prop). */
    private fun propType(name: String, propContexts: String): String {
        var best = -1
        var prop: String? = null
        for (l in propContexts.lines()) {
            val c = l.substringBefore('#').trim().split(WS)
            if (c.size < 2) continue
            val exact = c.getOrNull(2) == "exact"
            val ok = if (exact) c[0] == name else c[0] == "*" || name.startsWith(c[0])
            val len = if (c[0] == "*") 0 else c[0].length
            if (ok && len > best) { best = len; prop = c[1].split(':').getOrNull(2) }
        }
        return prop ?: "default_prop"
    }

    /** Typy genfscon sysfs: dla sciezki [rel] (wzgledem /sys) najdluzszy pasujacy wpis; bez wpisu "sysfs". */
    private fun sysfsType(cil: List<String>, rel: String): String {
        var t = "sysfs"
        var bestPath = -1
        for (x in cil) for (m in GENFS_SYSFS.findAll(x)) {
            val path = m.groupValues[1]
            if ((rel == path || rel.startsWith(path.trimEnd('/') + "/")) && path.length > bestPath) { bestPath = path.length; t = m.groupValues[2] }
        }
        return t
    }

    /**
     * Reguly ekranow Wydajnosc ([FEATURE_PERF]): wbudowany Franken Flasher ustawia wlasciwosci vendor.franken.*,
     * a init (product/[PERF_RC_PATH]) zapisuje limity CPU (cpufreq) i GPU (kgsl) albo uruchamia [PERF_SH_PATH] jako shell
     * (cmd package compile, cmd appops, am set-standby-bucket - te polecenia wymagaja uid shell albo system).
     */
    private fun perfRules(cil: List<String>, propContexts: String): HalRules {
        val prop = propType(PERF_REQ_PROP, propContexts)
        val cpu = sysfsType(cil, "/devices/system/cpu/cpufreq/policy0/scaling_max_freq")
        val gpu = LinkedHashSet<String>()
        for (x in cil) for (m in GENFS_SYSFS.findAll(x)) if (m.groupValues[1].contains("kgsl")) gpu += m.groupValues[2]
        if (gpu.isEmpty()) gpu += "sysfs"
        val nodes = (listOf(cpu) + gpu).distinct()
        return HalRules("init", "Wydajnosc", "Performance",
            "wbudowany Franken Flasher ustawia vendor.franken.* ($prop), init zapisuje limity CPU ($cpu) i GPU (${gpu.joinToString()}) i uruchamia polecenia jako shell",
            "the embedded Franken Flasher sets vendor.franken.* ($prop), init writes CPU ($cpu) and GPU (${gpu.joinToString()}) limits and runs commands as shell",
            listOf(
                "(allow $PRIV_APP $prop (property_service (set)))",
                "(allow $PRIV_APP $prop (file (read getattr map open)))",
                "(allow $PRIV_APP property_socket (sock_file (write)))",
                "(allow $PRIV_APP init (unix_stream_socket (connectto)))",
                "(allow init shell (process (transition rlimitinh siginh noatsecure)))",
                "(allow shell init (process (sigchld)))",
                "(allow shell shell_exec (file (entrypoint read execute open getattr map)))",
                "(allow shell $prop (property_service (set)))",
                "(allow shell $prop (file (read getattr map open)))",
                // /sys/class/kgsl/kgsl-3d0 to dowiazanie w katalogach o typie sysfs
                "(allow $PRIV_APP sysfs (dir (search getattr)))",
                "(allow $PRIV_APP sysfs (lnk_file (read getattr)))",
            ) + nodes.flatMap { t -> listOf(
                "(allow init $t (file (write open getattr)))",
                "(allow $PRIV_APP $t (file (read open getattr)))",
                "(allow $PRIV_APP $t (dir (search read open getattr)))",
            ) }, feature = FEATURE_PERF)
    }

    /**
     * Reguly odczytu dla PowerInsight ([FEATURE_BATT], niezaleznie od Wydajnosci): wezly sterownika ladowania Oplus,
     * power_supply, strefy termiczne, drzewo urzadzen (karta Bateria) oraz cpufreq/kgsl (czas w czestotliwosciach,
     * podglad zegarow) - te ostatnie tylko gdy nie daje ich juz zestaw Wydajnosc ([withPerf]).
     */
    private fun battRules(cil: List<String>, withPerf: Boolean): HalRules {
        val batt = LinkedHashSet<String>()
        for (x in cil) for (m in GENFS_SYSFS.findAll(x)) {
            val path = m.groupValues[1]
            if (BATT_GENFS.any { path.contains(it) } || (!withPerf && path.contains("kgsl"))) batt += m.groupValues[2]
        }
        batt += listOf("sysfs_batteryinfo", "sysfs_thermal").filter { t -> cil.any { it.contains("(type $t)") } }
        if (!withPerf) batt += sysfsType(cil, "/devices/system/cpu/cpufreq/policy0/scaling_max_freq")
        return HalRules("init", "Bateria", "Battery",
            "PowerInsight w wbudowanym Franken Flasherze czyta wezly baterii, temperatur i zegarow (${batt.size} typow)",
            "PowerInsight in the embedded Franken Flasher reads battery, thermal and clock nodes (${batt.size} types)",
            listOf(
                "(allow $PRIV_APP sysfs (dir (search getattr)))",
                "(allow $PRIV_APP sysfs (lnk_file (read getattr)))",
                // drzewo urzadzen (/sys/firmware/devicetree) ma zwykle ogolny typ sysfs
                "(allow $PRIV_APP sysfs (file (read open getattr)))",
            ) + batt.flatMap { t -> listOf(
                "(allow $PRIV_APP $t (file (read open getattr)))",
                "(allow $PRIV_APP $t (dir (search read open getattr)))",
                "(allow $PRIV_APP $t (lnk_file (read getattr)))",
            ) }, feature = FEATURE_BATT)
    }

    private fun typeTokens(stmt: String): Set<String> {
        val tok = CIL_TOKEN.values(stmt)
        var i = 0
        fun parse(): Any {
            if (i >= tok.size) throw IOException("cil")
            if (tok[i] != "(") return tok[i++]
            i++
            val l = ArrayList<Any>()
            while (i < tok.size && tok[i] != ")") l += parse()
            i++
            return l
        }
        val e = (try { parse() } catch (_: Exception) { null }) as? List<*> ?: return emptySet()
        fun flat(x: Any?): List<String> = when (x) { is String -> listOf(x); is List<*> -> x.flatMap { flat(it) }; else -> emptyList() }
        val names = when (e.firstOrNull()) {
            "allow", "auditallow", "dontaudit", "neverallow", "allowx", "auditallowx", "dontauditx", "neverallowx",
            "typetransition", "typechange", "typemember" -> flat(e.getOrNull(1)) + flat(e.getOrNull(2))
            "typeattributeset" -> flat(e.getOrNull(1)) + flat(e.getOrNull(2))
            else -> emptyList()
        }
        return names.filter { it !in CIL_OPS && CIL_NAME.matches(it) }.toSet()
    }

    /**
     * *_contexts dawcy AOSP + vendora/odm bazy - init i servicemanager lacza je w jedno:
     *  - property_contexts: ta sama nazwa (exact / prefix / prefix z kropka) w dwoch plikach -> BuildTrie
     *    "Duplicate ... match" -> init: "Failed to load serialized property info file" (FATAL) -> restart
     *    zaraz po starcie jadra (log 2.5.3: persist.sys.theme, ro.vendor.dolby.dax.version)
     *  - service_contexts / hwservice_contexts: ta sama nazwa -> selabel_open sie nie udaje ->
     *    servicemanager/hwservicemanager (critical) padaja -> restart
     * Poprawka: duplikaty z vendor/odm bazy zakomentowane, zostaje wpis dawcy (typy dawcy i vendora sa
     * laczone przez secilc -m, wiec przy tym samym kontekscie nic sie nie zmienia).
     */
    private fun checkContexts(chosen: MutableMap<String, File>, outSys: File) {
        step(tr("SELinux: *_contexts dawcy i vendora bazy", "SELinux: donor and base vendor *_contexts", "SELinux: *_contexts донора и vendor базы"))
        val parts = listOf("system" to "plat", "system_ext" to "system_ext", "product" to "product", "vendor" to "vendor", "odm" to "odm")
        val base = setOf("vendor", "odm")
        val edits = LinkedHashMap<Pair<String, String>, MutableList<String>>()   // (partycja, sciezka) -> linie
        for (kind in listOf("property", "service", "hwservice")) {
            val first = HashMap<String, Pair<String, String>>()   // klucz -> (partycja, kontekst)
            val found = ArrayList<String>()
            val donorDup = ArrayList<String>()
            for ((part, prefix) in parts) {
                val path = "etc/selinux/${prefix}_${kind}_contexts"
                val text = partFile(chosen, part, path)?.let { String(it) } ?: continue
                val lines = text.split('\n').toMutableList()
                var changed = false
                for ((i, raw) in lines.withIndex()) {
                    val l = raw.trim()
                    if (l.isEmpty() || l.startsWith("#")) continue
                    val t = l.split(WS)
                    if (t.size < 2) continue
                    val name = t[0]
                    val key = if (kind != "property") name else when {
                        t.getOrNull(2) == "exact" -> "exact $name"
                        name.endsWith(".") -> "dot ${name.dropLast(1)}"
                        else -> "prefix $name"
                    }
                    val prev = first[key]
                    if (prev == null) { first[key] = part to t[1]; continue }
                    val desc = "$name (${prev.first}: ${prev.second}${if (prev.second == t[1]) "" else ", $part: ${t[1]}"})"
                    if (part in base && prev.first !in base) {
                        lines[i] = "# Franken: duplikat z ${prev.first} - $raw"
                        changed = true
                        found += desc
                    } else if (part !in base) donorDup += desc
                }
                if (changed) edits[part to path] = lines
            }
            fun short(l: List<String>) = l.take(8).joinToString("; ") + if (l.size > 8) " ... (+${l.size - 8})" else ""
            if (found.isNotEmpty()) log(tr("SELinux: ${kind}_contexts - ${found.size} duplikatow dawcy i bazy (init/servicemanager by padl): ${short(found)} - usuwam z bazy",
                "SELinux: ${kind}_contexts - ${found.size} donor/base duplicates (init/servicemanager would fail): ${short(found)} - removing from base",
                "SELinux: ${kind}_contexts - ${found.size} дубликатов донор/база (init/servicemanager выдали бы ошибку): ${short(found)} - удаляю из базы"))
            if (donorDup.isNotEmpty()) log(tr("SELinux: UWAGA - ${kind}_contexts - duplikaty w samym dawcy: ${short(donorDup)}",
                "SELinux: WARNING - ${kind}_contexts - duplicates within the donor: ${short(donorDup)}",
                "SELinux: ВНИМАНИЕ - ${kind}_contexts - дубликаты внутри донора: ${short(donorDup)}"))
            if (found.isEmpty() && donorDup.isEmpty()) log(tr("SELinux: ${kind}_contexts - bez duplikatow", "SELinux: ${kind}_contexts - no duplicates", "SELinux: ${kind}_contexts - дубликатов нет"))
        }
        for (part in base) {
            val files = edits.filterKeys { it.first == part }
            if (files.isEmpty()) continue
            val src = chosen.getValue(part)
            if (fsType(src) != "erofs") throw IOException(tr("SELinux: $part bazy wymaga poprawki *_contexts, ale nie jest EROFS. Przerywam.",
                "SELinux: base $part needs a *_contexts fix but is not EROFS. Stopping.",
                "SELinux: $part базы требует исправления *_contexts, но это не EROFS. Останавливаюсь."))
            val out = File(outSys, "$part.img")
            if (src.canonicalPath != out.canonicalPath) copyImage(src, out)
            ErofsPatcher(out).use { p -> files.forEach { (k, lines) -> p.putFile(k.second, lines.joinToString("\n").toByteArray()) }; p.commit() }
            checkImage(out)
            chosen[part] = out
            log(tr("SELinux: $part - poprawiono ${files.keys.joinToString { it.second.substringAfterLast('/') }}", "SELinux: $part - fixed ${files.keys.joinToString { it.second.substringAfterLast('/') }}", "SELinux: $part - исправлены ${files.keys.joinToString { it.second.substringAfterLast('/') }}"))
        }
    }

    /**
     * Glosnosc z vendora/odm ColorOS dla systemu AOSP: audio_policy_volumes.xml ColorOS ma krzywe dla kategorii
     * urzadzen, ktorych AOSP nie zna (DEVICE_CATEGORY_A2DP, DEVICE_CATEGORY_USB_HEADSET). HAL audio (AIDL) przekazuje
     * je audioserverowi, a ten na nieznanej kategorii odrzuca CALA konfiguracje glosnosci i bierze domyslna - bez
     * krzywych i z zakresem 0-0: "APM::VolumeCurve: Invalid device category", "rescaleIndex: index range should
     * not be zero", glosnosc rozmowy NaN -> cisza w sluchawce (log DerpFest na RMX8899). Framework ColorOS te
     * kategorie zna (ro.oplus.audio.aidl_volume). Poprawka: usuniecie krzywych z nieznanymi kategoriami (urzadzenia
     * A2DP/USB i tak dostaja krzywa HEADSET).
     */
    private fun fixAudioVolumes(chosen: MutableMap<String, File>, outSys: File) {
        step(tr("audio: konfiguracja glosnosci ColorOS dla AOSP", "audio: ColorOS volume config for AOSP", "аудио: конфигурация громкости ColorOS для AOSP"))
        for (part in listOf("vendor", "odm")) {
            val img = chosen[part] ?: continue
            if (fsType(img) != "erofs") continue
            val files = try { listOf("audio_policy_volumes.xml", "audio_policy_engine_stream_volumes.xml").flatMap { catAll(img, it).entries } }
                catch (e: Exception) { log(tr("audio: $part - nie odczytano (${e.message})", "audio: $part - read failed (${e.message})", "аудио: $part - ошибка чтения (${e.message})")); continue }
            val edits = LinkedHashMap<String, ByteArray>()
            for ((path, bytes) in files) {
                val (fixed, removed) = stripUnknownVolumeCategories(String(bytes))
                if (removed.isEmpty()) continue
                edits[path] = fixed.toByteArray()
                log(tr("audio: $part $path - usunieto ${removed.values.sum()} krzywych z kategoriami ColorOS (${removed.keys.joinToString { it.removePrefix("DEVICE_CATEGORY_") }}), ktorych AOSP nie zna - bez tego glosnosc rozmowy = NaN (cisza w sluchawce)",
                    "audio: $part $path - removed ${removed.values.sum()} curves with ColorOS categories (${removed.keys.joinToString { it.removePrefix("DEVICE_CATEGORY_") }}) unknown to AOSP - otherwise call volume = NaN (silent earpiece)",
                    "аудио: $part $path - удалено ${removed.values.sum()} кривых с категориями ColorOS (${removed.keys.joinToString { it.removePrefix("DEVICE_CATEGORY_") }}), неизвестными AOSP - иначе громкость разговора = NaN (разговорный динамик молчит)"))
            }
            if (edits.isEmpty()) continue
            val out = File(outSys, "$part.img")
            if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
            ErofsPatcher(out).use { p -> edits.forEach { (path, data) -> p.putFile(path, data) }; p.commit() }
            checkImage(out)
            chosen[part] = out
        }
    }

    /**
     * Diagnoza startu ([Options.bootDebug]): adb od poczatku uruchamiania, dmesg w logcat, bufory 16 MB.
     *  - [BOOT_DEBUG_PROPS] -> product/etc/build.prop. Nie vendor/odm: te init czyta w kontekscie vendor_init, ktoremu
     *    SELinux nie pozwala ustawic build_prop (ro.adb.secure) ani system_prop (persist.sys.usb.config) - init je
     *    odrzucal ("Do not have permissions to set"). product init czyta w swoim kontekscie i jako ostatni plik.
     *  - klucze adb komputera ([Options.adbKeys]) -> product/etc/security/adb_keys (etykieta adb_keys_file): adbd
     *    zawsze czyta /adb_keys, w systemie AOSP symlink do tego pliku. Bez tego nie da sie, gdy init dawcy po
     *    wczytaniu build.prop sam wymusza ro.adb.secure=1, ro.debuggable=0 i stan "green" (PenguinOS:
     *    SetSafetyNetProps; RMX8899 2026-12-01: "unauthorized" mimo ro.adb.secure=0 i ro.debuggable=1 w product).
     */
    private fun addBootDebugProps(chosen: MutableMap<String, File>, outSys: File, opt: Options) {
        step(tr("debugowanie startu: product/etc/build.prop", "boot debugging: product/etc/build.prop", "отладка загрузки: product/etc/build.prop"))
        var prod = chosen["product"]
        // dawca AOSP z product w ext4, bez wbudowanej aplikacji: do ext4 nie da sie dopisac - przepisanie na EROFS
        if (prod != null && fsType(prod) == "ext4") {
            val conv = productToErofs(prod, outSys)
            if (conv != null) { prod = conv; chosen["product"] = conv }
        }
        val src = prod
        if (src == null || fsType(src) != "erofs") {
            log(tr("debugowanie startu: NIE DODANE - product ${if (src == null) "nie istnieje" else "nie jest EROFS (${fsType(src) ?: "?"})"}; vendor sie nie nadaje (init odrzuca z niego ro.adb.secure)",
                "boot debugging: NOT ADDED - product ${if (src == null) "is missing" else "is not EROFS (${fsType(src) ?: "?"})"}; vendor is no use (init rejects ro.adb.secure from it)",
                "отладка загрузки: НЕ ДОБАВЛЕНО - product ${if (src == null) "отсутствует" else "не EROFS (${fsType(src) ?: "?"})"}; vendor не подходит (init отклоняет из него ro.adb.secure)"))
            return
        }
        val path = listOf("etc/build.prop", "build.prop").firstOrNull { p -> try { imgCat(src, p) != null } catch (_: IOException) { false } } ?: "etc/build.prop"
        val old = try { imgCat(src, path)?.let { String(it) } ?: "" } catch (e: IOException) {
            log(tr("debugowanie startu: NIE DODANE - nie odczytano product/$path (${e.message})", "boot debugging: NOT ADDED - could not read product/$path (${e.message})", "отладка загрузки: НЕ ДОБАВЛЕНО - не прочитан product/$path (${e.message})"))
            return
        }
        // te same klucze wczesniej w pliku - wylaczone, zeby bylo widac, co nadpisano
        val replaced = ArrayList<String>()
        val lines = old.lines().map { l ->
            val t = l.trim()
            val k = t.substringBefore('=').trim()
            if (!t.startsWith("#") && '=' in t && k in BOOT_DEBUG_PROPS) { replaced += t; "# Franken (diagnoza startu): $t" } else l
        }
        val text = lines.joinToString("\n").trimEnd('\n') + "\n\n# Franken: diagnoza startu (adb bez autoryzacji) - tylko do testow\n" +
            BOOT_DEBUG_PROPS.entries.joinToString("") { (k, v) -> "$k=$v\n" }
        // system dawcy: symlink /adb_keys i init, ktory sam wymusza ro.adb.secure (w AOSP init tej nazwy nie zna)
        val sys = chosen["system"]
        val adbLink = try { sys?.let { rootLink(it, "adb_keys") } } catch (_: IOException) { null }
        val forced = try { sys?.let { imgCat(it, "system/bin/init") }?.let { indexOf(it, "ro.adb.secure".toByteArray()) >= 0 } ?: false } catch (_: IOException) { false }
        val keys = opt.adbKeys?.takeIf { it.isNotBlank() }
        // zapis jak przy innych poprawkach: blad przerywa budowe (product moze byc juz poprawianym obrazem z outSys)
        val out = File(outSys, "product.img")
        if (src.canonicalPath != out.canonicalPath) copyImage(src, out)
        ErofsPatcher(out).use { p ->
            p.putFile(path, text.toByteArray())
            if (keys != null) {
                val dirTpl = p.templateOf("etc") ?: p.attrsOf(p.rootNid)
                for (d in listOf("etc", "etc/security")) if (!p.exists(d)) p.mkdir(d, dirTpl)
                p.putFile(ADB_KEYS_PATH, keys.toByteArray(), ErofsPatcher.NewFile(0x81A4, 0, 0, labelLike(dirTpl.xattrs, ADB_KEYS_CONTEXT), ByteArray(0)))
            }
            p.commit()
        }
        checkImage(out)
        chosen["product"] = out
        val list = BOOT_DEBUG_PROPS.entries.joinToString { (k, v) -> "$k=$v" }
        val was = if (replaced.isEmpty()) "" else tr(" (zastapione: ${replaced.joinToString()})", " (replaced: ${replaced.joinToString()})", " (заменены: ${replaced.joinToString()})")
        log(tr("debugowanie startu: product/$path + $list$was - adb od poczatku startu, dmesg w \"logcat -b kernel\": \"adb logcat\" z komputera, gdy system wisi. TYLKO DO DIAGNOZY - potem zbuduj bez tej opcji",
            "boot debugging: product/$path + $list$was - adb from the start of boot, dmesg in \"logcat -b kernel\": \"adb logcat\" from a PC while the system hangs. DIAGNOSIS ONLY - rebuild without this option afterwards",
            "отладка загрузки: product/$path + $list$was - adb с начала загрузки, dmesg в «logcat -b kernel»: «adb logcat» с компьютера, пока система висит. ТОЛЬКО ДЛЯ ДИАГНОСТИКИ - потом пересоберите без этой опции"))
        if (forced) log(tr("debugowanie startu: init dawcy (system/bin/init) po wczytaniu build.prop sam ustawia ro.adb.secure=1, ro.debuggable=0 i stan \"green\" (ochrona SafetyNet/Play Integrity) - wlasciwosci nie wylacza tu autoryzacji, adb wpusci tylko komputer z kluczem w adb_keys",
            "boot debugging: the donor init (system/bin/init) forces ro.adb.secure=1, ro.debuggable=0 and state \"green\" after reading build.prop (SafetyNet/Play Integrity spoof) - properties cannot disable authorization here, adb only lets in a PC whose key is in adb_keys",
            "отладка загрузки: init донора (system/bin/init) после чтения build.prop сам ставит ro.adb.secure=1, ro.debuggable=0 и состояние «green» (защита SafetyNet/Play Integrity) - свойства здесь не отключат авторизацию, adb пустит только ПК с ключом в adb_keys"))
        if (keys != null) {
            val who = keys.lines().filter { it.isNotBlank() }.map { it.substringAfter(' ', "?") }
            val link = when (adbLink) {
                ADB_KEYS_LINK -> tr("; system dawcy: /adb_keys -> $ADB_KEYS_LINK", "; donor system: /adb_keys -> $ADB_KEYS_LINK", "; система донора: /adb_keys -> $ADB_KEYS_LINK")
                null -> tr("; UWAGA: system dawcy nie ma symlinka /adb_keys - adbd moze nie przeczytac klucza", "; WARNING: the donor system has no /adb_keys symlink - adbd may not read the key", "; ВНИМАНИЕ: в системе донора нет симлинка /adb_keys - adbd может не прочитать ключ")
                else -> tr("; UWAGA: /adb_keys w systemie dawcy wskazuje na $adbLink", "; WARNING: /adb_keys in the donor system points to $adbLink", "; ВНИМАНИЕ: /adb_keys в системе донора указывает на $adbLink")
            }
            log(tr("debugowanie startu: product/$ADB_KEYS_PATH - kluczy komputera: ${who.size} (${who.joinToString()}) - ten komputer wchodzi przez adb bez pytania$link",
                "boot debugging: product/$ADB_KEYS_PATH - PC keys: ${who.size} (${who.joinToString()}) - this PC gets adb without a prompt$link",
                "отладка загрузки: product/$ADB_KEYS_PATH - ключей ПК: ${who.size} (${who.joinToString()}) - этот ПК получает adb без запроса$link"))
        } else log(tr("debugowanie startu: brak klucza adb komputera - skopiuj z komputera %USERPROFILE%\\.android\\adbkey.pub do FrankenFlasher/ na tym telefonie i zbuduj ponownie" +
                if (forced) " - przy tym dawcy BEZ KLUCZA adb zostanie \"unauthorized\"" else " (bez klucza adb dziala tylko, gdy init dawcy nie wymusza ro.adb.secure)",
            "boot debugging: no PC adb key - copy %USERPROFILE%\\.android\\adbkey.pub from the PC to FrankenFlasher/ on this phone and build again" +
                if (forced) " - with this donor adb stays \"unauthorized\" WITHOUT A KEY" else " (without a key adb works only if the donor init does not force ro.adb.secure)",
            "отладка загрузки: нет ключа adb ПК - скопируйте с ПК %USERPROFILE%\\.android\\adbkey.pub в FrankenFlasher/ на этом телефоне и соберите заново" +
                if (forced) " - с этим донором БЕЗ КЛЮЧА adb останется «unauthorized»" else " (без ключа adb работает, только если init донора не навязывает ro.adb.secure)"))
    }

    /**
     * ro.control_privapp_permissions jak u dawcy na jego wlasnym vendorze. Vendor ColorOS ustawia "enforce", a aplikacje
     * uprzywilejowane dawcy AOSP nie zawsze maja wpisy w privapp-permissions (PenguinOS gms: Launcher3QuickStep,
     * PixelAIPrebuilt, Velvet, PenguinSetupWizard). Przy "enforce" PackageManagerService.systemReady rzuca
     * IllegalStateException "Signature|privileged permissions not in privileged permission allowlist" - system_server
     * pada przy kazdym starcie, telefon wisi na animacji (RMX8899 2026-12-01: 69 restartow). Dawca bez tej wlasciwosci
     * -> "log": uprawnienia przyznane jak bez ustawienia, naruszenia tylko w logu. Wlasciwosc ma kontekst
     * packagemanager_config_prop - vendor_init moze ja ustawic, wiec poprawka w build.prop vendora/odm bazy.
     */
    private fun fixPrivappPermissions(chosen: MutableMap<String, File>, donorImgs: Map<String, File>, outSys: File) {
        val key = "ro.control_privapp_permissions"
        val vPaths = listOf("build.prop", "etc/build.prop")
        val oPaths = listOf("etc/build.prop", "build.prop")
        val sys = readProps(chosen["system"], listOf("system/build.prop", "build.prop")) + readProps(chosen["system_ext"], oPaths)
        val prod = readProps(chosen["product"], oPaths)
        val baseV = readProps(chosen["vendor"], vPaths)
        val baseO = readProps(chosen["odm"], oPaths)
        // kolejnosc jak w init: system, system_ext, vendor, odm, product
        val mix = (sys + baseV + baseO + prod)[key]
        if (mix != "enforce") return
        val donor = (sys + readProps(donorImgs["vendor"], vPaths) + readProps(donorImgs["odm"], oPaths) + prod)[key]
        if (donor == "enforce") {
            log(tr("uprawnienia aplikacji: $key=enforce, tak samo u dawcy na jego vendorze - zostaje",
                "app permissions: $key=enforce, same as the donor on its own vendor - kept",
                "разрешения приложений: $key=enforce, как у донора на его vendor - оставлено"))
            return
        }
        val want = donor?.takeIf { it == "log" || it == "disable" } ?: "log"
        val why = "jak u dawcy na jego vendorze - aplikacje dawcy bez wpisow w privapp-permissions"
        val edited = ArrayList<String>()
        if (key in baseV) setPropIn(chosen, "vendor", vPaths, outSys, key, want, why, append = false)?.let { edited += "vendor/$it" }
        if (key in baseO) setPropIn(chosen, "odm", oPaths, outSys, key, want, why, append = false)?.let { edited += "odm/$it" }
        if (edited.isEmpty()) setPropIn(chosen, "vendor", vPaths, outSys, key, want, why, append = true)?.let { edited += "vendor/$it" }
        if (edited.isEmpty()) {
            log(tr("uprawnienia aplikacji: UWAGA - $key=enforce, a vendor/odm bazy nie sa EROFS - nie zmienione. System dawcy moze padac przy starcie (privapp-permissions)",
                "app permissions: WARNING - $key=enforce and base vendor/odm are not EROFS - not changed. The donor system may crash at boot (privapp-permissions)",
                "разрешения приложений: ВНИМАНИЕ - $key=enforce, а vendor/odm базы не EROFS - не изменено. Система донора может падать при загрузке (privapp-permissions)"))
            return
        }
        log(tr("uprawnienia aplikacji: $key enforce -> $want (dawca na swoim vendorze: ${donor ?: "nie ustawia"}) w ${edited.joinToString()} - przy enforce system_server padal przy kazdym starcie, gdy aplikacja uprzywilejowana dawcy ma uprawnienie spoza listy privapp-permissions (wieczna animacja startu)",
            "app permissions: $key enforce -> $want (donor on its own vendor: ${donor ?: "not set"}) in ${edited.joinToString()} - with enforce system_server crashed on every boot when a donor privileged app has a permission missing from privapp-permissions (endless boot animation)",
            "разрешения приложений: $key enforce -> $want (донор на своём vendor: ${donor ?: "не задано"}) в ${edited.joinToString()} - при enforce system_server падал при каждой загрузке, если у привилегированного приложения донора есть разрешение вне списка privapp-permissions (бесконечная анимация загрузки)"))
    }

    /**
     * Ustawia [key]=[value] w build.prop obrazu EROFS [part]: istniejace linie z kluczem zostaja jako komentarz i dostaja
     * nowa wartosc; gdy klucza nie ma - dopisanie na koncu ([append]) albo nic. Zwraca sciezke pliku albo null.
     */
    private fun setPropIn(chosen: MutableMap<String, File>, part: String, paths: List<String>, outSys: File,
                          key: String, value: String, why: String, append: Boolean): String? {
        val img = chosen[part] ?: return null
        if (fsType(img) != "erofs") return null
        val path = paths.firstOrNull { p -> try { imgCat(img, p) != null } catch (_: IOException) { false } } ?: return null
        val old = String(imgCat(img, path) ?: return null)
        var found = false
        val lines = old.lines().map { l ->
            val t = l.trim()
            if (!t.startsWith("#") && '=' in t && t.substringBefore('=').trim() == key) { found = true; "# Franken ($why): $t\n$key=$value" } else l
        }
        if (!found && !append) return null
        val text = if (found) lines.joinToString("\n") else old.trimEnd('\n') + "\n\n# Franken: $why\n$key=$value\n"
        val out = File(outSys, "$part.img")
        if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
        ErofsPatcher(out).use { p -> p.putFile(path, text.toByteArray()); p.commit() }
        checkImage(out)
        chosen[part] = out
        return path
    }

    /** Cel symlinka [name] w korzeniu obrazu (ext4 albo EROFS) albo null. */
    private fun rootLink(img: File, name: String): String? = when (fsType(img)) {
        "ext4" -> Ext4Reader(img).use { it.rootLink(name) }
        "erofs" -> ErofsPatcher(img, readOnly = true).use { p -> p.lookup(name)?.let { p.inode(it) }?.takeIf { it.isLink }?.let { String(p.readFlat(it), Charsets.UTF_8) } }
        else -> null
    }

    /** Etykieta SELinux [ctx] w tym samym zapisie co we wzorze (z koncowym \0 albo bez - mkfs.erofs i e2fsdroid roznia sie). */
    private fun labelLike(tpl: List<ErofsPatcher.Xattr>, ctx: String): List<ErofsPatcher.Xattr> {
        val sel = "selinux".toByteArray()
        val old = tpl.firstOrNull { it.index == 6 && it.name.contentEquals(sel) }
        val nul = old != null && old.value.isNotEmpty() && old.value.last() == 0.toByte()
        return listOf(ErofsPatcher.Xattr(6, sel, (if (nul) ctx + "\u0000" else ctx).toByteArray()))
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /**
     * Wlasciwosci, ktore system AOSP dawcy dostaje od SWOJEGO vendora, a vendor ColorOS ich nie ma (ColorOS ustawia
     * to swoim frameworkiem):
     *  - ro.telephony.default_network - bez niej domyslny tryb sieci to WCDMA_PREF (tylko 3G/2G), karta zostaje
     *    na 2G (DerpFest na RMX8899: karta 1 na 2G/3G);
     *  - bluetooth.profile.*.enabled (+ bluetooth.device.class_of_device) - stos Bluetooth AOSP uruchamia tylko
     *    profile z wlasciwoscia =true. LineageOS ustawia je w vendor.prop (sm8850-common), vendor ColorOS same
     *    LE Audio - w mieszance nie bylo A2DP/HFP/AVRCP: sluchawki sie parowaly, ale nie laczyly ("No profiles",
     *    RMX8899 2026-12-01). Gdy dawca ich nie ma - standardowy zestaw profili telefonu.
     * Dopisywane do vendor/build.prop bazy tylko te, ktorych nie ustawia ani vendor/odm bazy, ani system dawcy.
     */
    private fun addDonorVendorProps(chosen: MutableMap<String, File>, donorImgs: Map<String, File>, outSys: File) {
        val vendor = chosen["vendor"] ?: return
        val base = readProps(vendor, listOf("build.prop", "etc/build.prop")) + readProps(chosen["odm"], listOf("etc/build.prop", "build.prop"))
        val sys = readProps(chosen["system"], listOf("system/build.prop", "build.prop")) +
            readProps(chosen["system_ext"], listOf("etc/build.prop", "build.prop")) +
            readProps(chosen["product"], listOf("etc/build.prop", "build.prop"))
        val donor = readProps(donorImgs["vendor"], listOf("build.prop", "etc/build.prop")) + readProps(donorImgs["odm"], listOf("etc/build.prop", "build.prop"))
        val present = base.keys + sys.keys
        val tel = DONOR_VENDOR_PROPS.filter { it !in present && !donor[it].isNullOrBlank() }.associateWith { donor.getValue(it) }
        val missing = DONOR_VENDOR_PROPS.filter { it !in present && donor[it].isNullOrBlank() }
        if (missing.isNotEmpty()) log(tr("wlasciwosci: brak ${missing.joinToString()} w vendorze bazy i dawcy - Android uzyje domyslnych (siec: tylko 3G/2G - zmien tryb sieci w Ustawieniach)",
            "props: ${missing.joinToString()} missing in base and donor vendor - Android defaults apply (network: 3G/2G only - change network type in Settings)",
            "props: ${missing.joinToString()} нет в vendor базы и донора - действуют значения Android по умолчанию (сеть: только 3G/2G - смените тип сети в Настройках)"))
        // Bluetooth: profile z vendora dawcy, brakujace ze standardowego zestawu telefonu
        val btAll = LinkedHashMap<String, String>()
        donor.filterKeys { k -> BT_VENDOR_PROP_PREFIXES.any { k.startsWith(it) } }.forEach { (k, v) -> if (v.isNotBlank()) btAll[k] = v }
        val fromDonor = btAll.keys.toSet()
        BT_VENDOR_PROP_DEFAULTS.forEach { (k, v) -> btAll.putIfAbsent(k, v) }
        val bt = btAll.filterKeys { it !in present }.toSortedMap()
        val add = tel + bt
        if (add.isEmpty()) return
        if (fsType(vendor) != "erofs") { log(tr("wlasciwosci: vendor bazy nie jest EROFS - nie dopisuje ${add.keys.joinToString()}", "props: base vendor is not EROFS - not adding ${add.keys.joinToString()}", "props: vendor базы не EROFS - не добавляю ${add.keys.joinToString()}")); return }
        val path = listOf("build.prop", "etc/build.prop").first { p -> try { imgCat(vendor, p) != null } catch (_: Exception) { false } }
        val old = String(imgCat(vendor, path)!!)
        val text = old.trimEnd('\n') + "\n\n# Franken: z vendora dawcy AOSP (vendor ColorOS ich nie ma)\n" + add.entries.joinToString("") { (k, v) -> "$k=$v\n" }
        val out = File(outSys, "vendor.img")
        if (vendor.canonicalPath != out.canonicalPath) copyImage(vendor, out)
        ErofsPatcher(out).use { p -> p.putFile(path, text.toByteArray()); p.commit() }
        checkImage(out)
        chosen["vendor"] = out
        if (tel.isNotEmpty()) log(tr("wlasciwosci: vendor/$path + ${tel.entries.joinToString { "${it.key}=${it.value}" }} (bez tego karta SIM tylko na 3G/2G)",
            "props: vendor/$path + ${tel.entries.joinToString { "${it.key}=${it.value}" }} (otherwise the SIM stays on 3G/2G)",
            "props: vendor/$path + ${tel.entries.joinToString { "${it.key}=${it.value}" }} (иначе SIM остаётся на 3G/2G)"))
        if (bt.isNotEmpty()) {
            val names = bt.entries.joinToString { (k, v) ->
                val n = k.removePrefix("bluetooth.profile.").removePrefix("bluetooth.").removeSuffix(".enabled")
                if (v == "true") n else "$n=$v"
            }
            val src = bt.keys.count { it in fromDonor }
            val def = bt.size - src
            log(tr("Bluetooth: vendor/$path + ${bt.size} wlasciwosci (vendor dawcy: $src, standardowe: $def): $names - bez nich stos Bluetooth dawcy wlacza tylko LE Audio, a sluchawki klasyczne (A2DP/HFP/AVRCP) paruja sie, ale nie lacza",
                "Bluetooth: vendor/$path + ${bt.size} props (donor vendor: $src, standard: $def): $names - without them the donor Bluetooth stack enables only LE Audio, and classic headphones (A2DP/HFP/AVRCP) pair but do not connect",
                "Bluetooth: vendor/$path + ${bt.size} свойств (vendor донора: $src, стандартные: $def): $names - без них стек Bluetooth донора включает только LE Audio, а классические наушники (A2DP/HFP/AVRCP) сопрягаются, но не подключаются"))
        }
    }

    /**
     * Tylne diody Oplusa (sterownik aw210xx: /sys/class/leds/red|green|blue) przy systemie AOSP. Lights HAL vendora
     * (vendor.qti.hardware.lights.service + odm/etc/misc/oplusLights.xml) podpina je pod typ BUTTONS, a
     * DerpFest/LineageOS steruje nim jak podswietleniem przyciskow (zapala przy dotyku). HAL bierze jasnosc z kanalu
     * alfa koloru, a framework AOSP zawsze wysyla alfa=FF, takze przy "wylacz" (FF000000) - HAL wlacza wtedy efekt
     * "always on" w kolorze z XML (1111ff), wiec diody swieca bez przerwy, a w Ustawieniach nie ma opcji (dawca nie
     * ma przyciskow). Log RMX8899 2026-11-29: "Lights setting state for id=2, color=ff000000" -> brightness 255.
     * Poprawka: odm/etc/ueventd.rc (importowany przez ueventd.rc systemu, czytany po vendorze) ustawia pliki
     * sterownika, do ktorych pisze HAL, tylko do odczytu. HAL dziala jako system, wiec nie moze ich zapalic, a po
     * starcie sterownik ma je zgaszone. ueventd stosuje to tez przy kazdym "change" urzadzenia (inaczej by
     * przywrocil 0664). HAL tylko loguje nieudany zapis (sprawdzone recznie chmod 0444 - diody zgasly).
     */
    private fun disableRearLeds(chosen: MutableMap<String, File>, outSys: File) {
        val vendor = chosen["vendor"] ?: return
        val odm = chosen["odm"] ?: return
        fun has(img: File, p: String) = try { imgCat(img, p) != null } catch (_: Exception) { false }
        if (!has(vendor, "bin/hw/vendor.qti.hardware.lights.service") || !has(odm, "etc/misc/oplusLights.xml")) return
        step(tr("diody: tylne diody Oplusa", "LEDs: Oplus rear LEDs", "светодиоды: задние светодиоды Oplus"))
        if (fsType(odm) != "erofs") {
            log(tr("diody: odm bazy nie jest EROFS - nie wylaczam tylnych diod", "LEDs: base odm is not EROFS - rear LEDs left as is", "светодиоды: odm базы не EROFS - задние светодиоды без изменений"))
            return
        }
        val path = "etc/ueventd.rc"
        val mark = "# Franken: tylne diody"
        val old = try { imgCat(odm, path)?.let { String(it) } } catch (_: Exception) { null }
        if (old != null && old.contains(mark)) return
        val add = buildString {
            append("\n$mark (aw210xx) tylko do odczytu - Lights HAL Oplusa zapala je przy kazdym zadaniu systemu AOSP\n")
            for (led in listOf("red", "green", "blue")) {
                append("/sys/class/leds/$led brightness 0444 system system\n")
                append("/sys/class/leds/$led trigger 0440 system system\n")
                append("/sys/class/leds/$led effectdata 0444 system system\n")
                append("/sys/class/leds/$led l_type 0444 system system\n")
            }
        }
        val text = (old?.trimEnd('\n')?.plus("\n") ?: "") + add
        val out = File(outSys, "odm.img")
        if (odm.canonicalPath != out.canonicalPath) copyImage(odm, out)
        ErofsPatcher(out).use { p ->
            val tpl = if (old != null) null
                else p.list("etc/init")?.firstOrNull { it.type == ErofsPatcher.FT_REG && it.name.endsWith(".rc") }?.let { p.templateOf("etc/init/${it.name}") }
            p.putFile(path, text.toByteArray(), tpl)
            p.commit()
        }
        checkImage(out)
        chosen["odm"] = out
        log(tr("diody: odm/$path ${if (old != null) "+ wpisy" else "(nowy)"} - tylne diody wylaczone (brightness/trigger/effectdata/l_type tylko do odczytu). Bez tego Lights HAL Oplusa zapala je przy kazdym dotyku i juz nie gasi",
            "LEDs: odm/$path ${if (old != null) "+ entries" else "(new)"} - rear LEDs off (brightness/trigger/effectdata/l_type read-only). Otherwise the Oplus Lights HAL turns them on at every touch and never off",
            "светодиоды: odm/$path ${if (old != null) "+ записи" else "(новый)"} - задние светодиоды выключены (brightness/trigger/effectdata/l_type только для чтения). Иначе HAL Oplus Lights включает их при каждом касании и никогда не выключает"))
    }

    /**
     * Automatyczna jasnosc pod systemem AOSP. Vendor ColorOS nie ma czujnika android.sensor.light, ktorego szuka
     * DerpFest (na OnePlusie robi go modul LineageOS fusionlight), tylko czujniki Oplusa. Pliki displayconfig ColorOS
     * (display_id_<id>.xml) sa dla innych identyfikatorow ekranu, niz liczy system AOSP (RMX8899: 4630947144591310483,
     * w vendorze inne skroty modelu), wiec DisplayManager bierze config.xml i zostaje bez czujnika
     * (mLightSensor=null). AOSP szuka tez display_port_<port>.xml - z tym portem (najczestszy w plikach ColorOS,
     * RMX8899: 147) Franken dopisuje plik z mapa jasnosci panelu z pliku ColorOS i czujnikiem tcs3720 High_pwm Light
     * (qti.sensor.high_pwm_rgb: values[0] = luksy - LineageOS bierze z niego surowe luksy, gdy w odm nie ma profili
     * fusionlight, jak tu). Sprawdzone na RMX8899 2026-11-29 (podpiety plik: 0 lx -> 5,9 nita, 9 lx -> 89, 590 lx -> 329).
     * Od 2.8.1 w pliku sa tez krzywa luksy -> jasnosc, progi i zwloka ([autoBrightnessXml]) - wczesniej zostawaly
     * z config.xml dawcy, strojone pod jego czujnik (PenguinOS: ciemna krzywa i progi +500%, jasnosc stala w miejscu).
     */
    private fun addLightSensorConfig(chosen: MutableMap<String, File>, outSys: File) {
        val vendor = chosen["vendor"] ?: return
        if (fsType(vendor) != "erofs") return
        val names = imgList(vendor, "etc/displayconfig") ?: return
        val ids = names.mapNotNull { n -> Regex("""display_id_(\d+)\.xml""").matchEntire(n)?.groupValues?.get(1)?.toLongOrNull()?.let { n to it } }
        if (ids.isEmpty()) return
        step(tr("automatyczna jasnosc: czujnik swiatla Oplusa", "auto brightness: Oplus light sensor", "автояркость: датчик освещённости Oplus"))
        val port = ids.groupingBy { (it.second and 0xFF).toInt() }.eachCount().maxByOrNull { it.value }!!.key
        val name = "display_port_$port.xml"
        if (name in names) {
            luxSensorDdc = try { imgCat(vendor, "etc/displayconfig/$name")?.let { String(it).contains(LIGHT_SENSOR_TYPE) } } catch (_: Exception) { null } == true
            log(tr("automatyczna jasnosc: vendor ma juz etc/displayconfig/$name - bez zmian", "auto brightness: vendor already has etc/displayconfig/$name - unchanged", "автояркость: в vendor уже есть etc/displayconfig/$name - без изменений"))
            return
        }
        var src: String? = null
        var map: String? = null
        for ((n, _) in ids) {
            val t = try { imgCat(vendor, "etc/displayconfig/$n")?.let { String(it) } } catch (_: Exception) { null } ?: continue
            map = Regex("""<screenBrightnessMap\b.*?</screenBrightnessMap>""", RegexOption.DOT_MATCHES_ALL).find(t)?.value ?: continue
            src = n
            break
        }
        if (map == null || src == null) { log(tr("automatyczna jasnosc: brak mapy jasnosci w plikach displayconfig ColorOS - pomijam", "auto brightness: no brightness map in ColorOS displayconfig files - skipped", "автояркость: в файлах displayconfig ColorOS нет карты яркости - пропущено")); return }
        val prop = listOf("vendor", "odm", "my_product").firstOrNull { readProps(chosen[it], listOf("build.prop", "etc/build.prop"))["ro.vendor.oplus.sensor.high_pwm_rgb"] == "true" }
        val auto = autoBrightnessXml(map)
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<!-- Franken: automatyczna jasnosc pod systemem AOSP - czujnik swiatla Oplusa (tcs3720 High_pwm Light) i mapa jasnosci
     panelu z $src. AOSP czyta ten plik, gdy nie ma display_id_<id>.xml dla identyfikatora ekranu (inny niz w ColorOS). -->
<displayConfiguration>
  $map
  <lightSensor>
    <type>$LIGHT_SENSOR_TYPE</type>
  </lightSensor>
${auto ?: ""}${dozeXml(map) ?: ""}</displayConfiguration>
"""
        val out = File(outSys, "vendor.img")
        if (vendor.canonicalPath != out.canonicalPath) copyImage(vendor, out)
        ErofsPatcher(out).use { p ->
            p.putFile("etc/displayconfig/$name", xml.toByteArray(), p.templateOf("etc/displayconfig/$src"))
            p.commit()
        }
        checkImage(out)
        chosen["vendor"] = out
        luxSensorDdc = true
        // DisplayDeviceConfig szuka pliku najpierw w product, potem w vendor: plik dawcy z tym samym portem zaslonilby
        // plik Frankena (czujnik, krzywa, AOD) - podmiana tresci tez w product
        chosen["product"]?.takeIf { fsType(it) == "erofs" && imgList(it, "etc/displayconfig")?.contains(name) == true }?.let { prod ->
            val outP = File(outSys, "product.img")
            if (prod.canonicalPath != outP.canonicalPath) copyImage(prod, outP)
            ErofsPatcher(outP).use { p ->
                p.putFile("etc/displayconfig/$name", xml.toByteArray(), p.templateOf("etc/displayconfig/$name"))
                p.commit()
            }
            checkImage(outP)
            chosen["product"] = outP
            log(tr("automatyczna jasnosc: product dawcy mial etc/displayconfig/$name (system czyta go przed vendorem) - podmieniony na plik Frankena",
                "auto brightness: the donor product had etc/displayconfig/$name (read before vendor) - replaced with the Franken file",
                "автояркость: в product донора был etc/displayconfig/$name (читается раньше vendor) - заменён файлом Franken"))
        }
        val points = Regex("<point>").countIn(map)
        log(tr("automatyczna jasnosc: vendor/etc/displayconfig/$name (port ekranu $port) - czujnik $LIGHT_SENSOR_TYPE i mapa jasnosci z $src " +
                "($points punktow); bez tego system AOSP nie ma czujnika swiatla" +
                (if (prop != null) "; ro.vendor.oplus.sensor.high_pwm_rgb=true w $prop" else ""),
            "auto brightness: vendor/etc/displayconfig/$name (display port $port) - sensor $LIGHT_SENSOR_TYPE and brightness map from $src " +
                "($points points); without it the AOSP system has no light sensor" +
                (if (prop != null) "; ro.vendor.oplus.sensor.high_pwm_rgb=true in $prop" else ""),
            "автояркость: vendor/etc/displayconfig/$name (порт дисплея $port) - датчик $LIGHT_SENSOR_TYPE и карта яркости из $src " +
                "($points точек); без этого у системы AOSP нет датчика освещённости" +
                (if (prop != null) "; ro.vendor.oplus.sensor.high_pwm_rgb=true в $prop" else "")))
        val curve = AUTO_BRIGHTNESS_NITS.filter { it.first in setOf(0f, 10f, 100f, 1000f) }.joinToString { "${num(it.first)} lx -> ${num(it.second)}" }
        val br = AMBIENT_BRIGHTENING.joinToString("/") { num(it.second) }
        val dk = AMBIENT_DARKENING.joinToString("/") { num(it.second) }
        val deb = "${BRIGHTENING_DEBOUNCE_MS / 1000.0}/${DARKENING_DEBOUNCE_MS / 1000.0} s".replace('.', ',')
        if (auto != null) log(tr("automatyczna jasnosc: krzywa i progi Frankena zamiast dawcy (dawca stroi je pod swoj czujnik) - $curve nitow, " +
                "progi rozjasniania +$br %, sciemniania -$dk %, zwloka $deb",
            "auto brightness: Franken curve and thresholds instead of the donor's (tuned for its own sensor) - $curve nits, " +
                "brightening thresholds +$br %, darkening -$dk %, debounce $deb",
            "автояркость: кривая и пороги Frankena вместо донорских (донор настраивает их под свой датчик) - $curve нит, " +
                "пороги осветления +$br %, затемнения -$dk %, задержка $deb"))
        else log(tr("automatyczna jasnosc: mapa panelu nieczytelna - krzywa i progi zostaja z config.xml dawcy",
            "auto brightness: panel map unreadable - curve and thresholds stay from the donor's config.xml",
            "автояркость: карта панели не читается - кривая и пороги остаются из config.xml донора"))
    }

    /**
     * Poprawki binarne bibliotek dla systemu AOSP - dawcy i vendora bazy (ta sama dlugosc, tylko gdy kod
     * pasuje do wzorca).
     *
     * libcsextimpl.so (rozszerzenie cameraserver OnePlus w system_ext DerpFesta): transakcja 10014
     * (preOpenCamera, aplikacja aparatu wysyla ja przy kolejnym uruchomieniu) wola
     * CameraServiceExtFactory::getInstance()->[vtable 0]() z cameraservera. Zamiennik w cameraserver
     * DerpFesta zwraca tablice funkcji zamiast obiektu z vtable -> skok pod bajty kodu -> SIGBUS,
     * cameraserver i aparat padaja (log 2026-11-27 20:15). Poprawka: 10014 od razu zwraca 0
     * (bez wstepnego otwarcia - aparat otwiera sie normalnie, jak przy pierwszym uruchomieniu).
     *
     * libqcrilNr.so (vendor bazy): baza qcril (qcrilNr.db) ma persist.vendor.radio.poweron_opt = 1
     * ("power-on optimization"). Wtedy SmsModule::qcril_sms_mt_sms_ind_hdlr nie oddaje przychodzacych SMS,
     * tylko trzyma je w buforze (bez potwierdzenia dla sieci), dopoki framework nie wysle "UI ready"
     * (setUiStatus przez qcrilhook). Wysyla to tylko ColorOS - na DerpFest zaden SMS nie dochodzil (wysylanie
     * dzialalo), po powrocie na ColorOS przychodzily wszystkie naraz. qcril czyta ustawienie tylko z bazy
     * (setprop nic nie daje), a baza w /data przezywa flashowanie. Poprawka: w NasModule::qcril_qmi_nas_pre_init
     * flaga dostaje zawsze 0 (jak przy poweron_opt = 0 - sprawdzone na RMX8899 2026-11-29: SMS dochodza).
     * Numer wlasciwosci z mapy nazw w tej samej bibliotece; wzorzec: mov w0,#id; strb wzr,[Xn,#o]; bl
     * qcril_config_get; cbnz w0; ldrb wT,[sp]; strb wT,[Xn,#o] i zaraz potem drugie zerowanie flagi
     * (tryb ftm_at) - strb wT zamieniane na strb wzr.
     *
     * HAL odcisku palca (odm bazy, [FpHal]): dodawanie odcisku bez odrzucania dotyku (TOO_FAST) oraz - dla znanego
     * modelu bazy - czytnik pod ekranem z polozeniem (ikona na ekranie blokady i przy dodawaniu odcisku).
     * Sprawdzone na RMX8899 2026-11-29 (kopia HAL-a z tymi poprawkami: ikona, odblokowanie i nowy odcisk dzialaja).
     */
    private fun fixDonorLibs(chosen: MutableMap<String, File>, outSys: File) {
        fun u32(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
            ((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 3].toInt() and 0xFF) shl 24)
        fun u16(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
        fun u64(d: ByteArray, i: Int) = (u32(d, i).toLong() and 0xFFFFFFFFL) or (u32(d, i + 4).toLong() shl 32)
        fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        fun find(d: ByteArray, pat: ByteArray, from: Int): Int {
            var i = from
            outer@ while (i <= d.size - pat.size) {
                for (k in pat.indices) if (d[i + k] != pat[k]) { i++; continue@outer }
                return i
            }
            return -1
        }
        /** null = nie ten kod; pusta lista = juz poprawione */
        fun csextPreOpen(d: ByteArray): List<Pair<Int, ByteArray>>? {
            if (find(d, "_ZN7android23CameraServiceExtFactory11getInstanceEv".toByteArray(), 0) < 0) return null
            // ldr x8,[x0]; ldr x8,[x8]; blr x8; ldr x8,[x0]
            val pat = byteArrayOf(0x08, 0x00, 0x40, 0xF9.toByte(), 0x08, 0x01, 0x40, 0xF9.toByte(), 0x00, 0x01, 0x3F, 0xD6.toByte(), 0x08, 0x00, 0x40, 0xF9.toByte())
            val hits = ArrayList<Pair<Int, ByteArray>>()
            var already = 0
            var i = find(d, pat, 0)
            while (i >= 0) {
                if (i % 4 == 0 && i >= 4 && i + 24 <= d.size) {
                    val bl = u32(d, i - 4); val ld = u32(d, i + 16); val b = u32(d, i + 20)
                    // ldr x8,[x8,#imm]; b <blr x8; mov w0,wzr>
                    if ((ld and 0xFFC003FF.toInt()) == 0xF9400108.toInt() && (b ushr 26) == 0x05) {
                        val t = i + 20 + ((b shl 6) shr 4)
                        if (t >= 0 && t + 8 <= d.size && u32(d, t) == 0xD63F0100.toInt() && u32(d, t + 4) == 0x2A1F03E0) {
                            val want = 0x14000000 or (((t + 4 - (i - 4)) shr 2) and 0x3FFFFFF)
                            when {
                                bl == want -> already++
                                (bl ushr 26) == 0x25 -> hits += (i - 4) to le(want)
                            }
                        }
                    }
                }
                i = find(d, pat, i + 1)
            }
            return if (hits.size + already == 1) hits else null
        }
        /** null = nie ten kod; pusta lista = juz poprawione */
        fun qcrilPowerOpt(d: ByteArray): List<Pair<Int, ByteArray>>? {
            val ks = find(d, "persist.vendor.radio.poweron_opt\u0000".toByteArray(), 0)
            if (ks < 0 || find(d, "_ZN9NasModule22qcril_qmi_nas_pre_initEv".toByteArray(), 0) < 0) return null
            if (d.size < 0x40 || u32(d, 0) != 0x464C457F || d[4].toInt() != 2) return null
            // segmenty PT_LOAD: offset w pliku, adres, rozmiar, wykonywalny
            class Seg(val off: Long, val va: Long, val size: Long, val exec: Boolean)
            val phoff = u64(d, 0x20); val phent = u16(d, 0x36); val phnum = u16(d, 0x38)
            val segs = (0 until phnum).mapNotNull { k ->
                val o = phoff + k.toLong() * phent
                if (o < 0 || o + 56 > d.size || u32(d, o.toInt()) != 1) null
                else Seg(u64(d, o.toInt() + 8), u64(d, o.toInt() + 16), u64(d, o.toInt() + 32), (u32(d, o.toInt() + 4) and 1) != 0)
            }
            val kv = segs.firstOrNull { ks >= it.off && ks < it.off + it.size }?.let { ks - it.off + it.va } ?: return null
            val code = segs.filter { it.exec }.map { it.off.toInt().coerceIn(0, d.size) to (it.off + it.size).coerceAtMost(d.size.toLong()).toInt() to it }
            // numer wlasciwosci: adrp+add na nazwe, potem pierwszy mov wX,#id
            val ids = HashSet<Int>()
            for ((r, s) in code) {
                var i = r.first
                while (i + 8 <= r.second) {
                    val w = u32(d, i)
                    if ((w and 0x9F000000.toInt()) == 0x90000000.toInt()) {
                        val rd = w and 31
                        var imm = (((w ushr 5) and 0x7FFFF) shl 2) or ((w ushr 29) and 3)
                        if ((imm and (1 shl 20)) != 0) imm -= 1 shl 21
                        val page = ((s.va + (i - s.off)) and 0xFFF.inv().toLong()) + (imm.toLong() shl 12)
                        val w2 = u32(d, i + 4)
                        if ((w2 and 0xFFC00000.toInt()) == 0x91000000.toInt() && (w2 and 31) == rd && ((w2 ushr 5) and 31) == rd &&
                            page + ((w2 ushr 10) and 0xFFF) == kv) {
                            for (k in 2..9) {
                                if (i + 4 * k + 4 > r.second) break
                                val w3 = u32(d, i + 4 * k)
                                if ((w3 and 0xFFE00000.toInt()) == 0x52800000) { ids += (w3 ushr 5) and 0xFFFF; break }
                            }
                        }
                    }
                    i += 4
                }
            }
            if (ids.size != 1) return null
            val movId = 0x52800000 or (ids.first() shl 5)
            val hits = ArrayList<Pair<Int, ByteArray>>()
            var already = 0
            for ((r, _) in code) {
                var i = r.first
                while (i + 24 <= r.second) {
                    if (u32(d, i) == movId) {
                        val zero = u32(d, i + 4); val ld = u32(d, i + 16); val st = u32(d, i + 20)
                        // strb wzr,[Xn,#o]; bl; cbnz w0,+12; ldrb wT,[sp,#s]; strb wT,[Xn,#o]
                        if ((zero and 0xFFC0001F.toInt()) == 0x3900001F && (u32(d, i + 8) ushr 26) == 0x25 &&
                            u32(d, i + 12) == 0x35000060 && (ld and 0xFFC003E0.toInt()) == 0x394003E0) {
                            val store = (zero and 0x1F.inv()) or (ld and 31)
                            val reset = (i + 24 until minOf(i + 24 + 32 * 4, r.second - 3) step 4).any { u32(d, it) == zero }
                            if (reset) when (st) {
                                store -> hits += (i + 20) to le(zero)
                                zero -> already++
                            }
                        }
                    }
                    i += 4
                }
            }
            return if (hits.size + already == 1) hits else null
        }

        // odcisk palca (FpHal): polozenie czytnika zalezy od modelu bazy - HAL podaje je ColorOS-owi dopiero przy starcie
        val model = readProps(chosen["my_manifest"], listOf("build.prop", "etc/build.prop")).let { p ->
            p["ro.product.model"] ?: p["ro.build.display.id"]?.substringBefore('_') }
        val fpLoc = model?.let { FpHal.LOCATIONS[it] }
        if (fpLoc == null && chosen["odm"]?.let { img -> try { imgCat(img, FpHal.PATH) != null } catch (_: Exception) { false } } == true)
            log(tr("odcisk palca: model bazy ${model ?: "?"} - nie znam polozenia czytnika, bez ikony na ekranie (Android widzi czytnik boczny)",
                "fingerprint: base model ${model ?: "?"} - sensor location unknown, no on-screen icon (Android sees a side sensor)",
                "отпечаток: модель базы ${model ?: "?"} - расположение сенсора неизвестно, значка на экране нет (Android видит боковой сенсор)"))

        data class Fix(val part: String, val path: String, val what: String, val make: (ByteArray) -> List<Pair<Int, ByteArray>>?)
        val fixes = listOf(
            Fix("system_ext", "lib64/libcsextimpl.so",
                tr("aparat OnePlus: transakcja preOpenCamera (10014) wylaczona - zamiennik w cameraserver DerpFesta powodowal SIGBUS przy kolejnym uruchomieniu aparatu",
                    "OnePlus camera: preOpenCamera transaction (10014) disabled - the DerpFest cameraserver shim caused SIGBUS on the next camera launch",
                    "камера OnePlus: транзакция preOpenCamera (10014) отключена - шим cameraserver DerpFest вызывал SIGBUS при следующем запуске камеры"),
                ::csextPreOpen),
            Fix("vendor", "lib64/libqcrilNr.so",
                tr("SMS przychodzace: qcril bez \"power-on optimization\" (poweron_opt) - z nia SMS-y czekaly w buforze na \"UI ready\", ktore wysyla tylko ColorOS",
                    "incoming SMS: qcril without \"power-on optimization\" (poweron_opt) - with it SMS waited in a buffer for \"UI ready\", which only ColorOS sends",
                    "входящие SMS: qcril без «оптимизации включения» (poweron_opt) - с ней SMS ждали в буфере сигнала «UI готов», который отправляет только ColorOS"),
                ::qcrilPowerOpt),
            Fix("odm", FpHal.PATH,
                tr("odcisk palca: dodawanie odcisku - HAL Oplusa odrzucal kazdy dotyk przy rejestracji (\"Mocno nacisnij czytnik\" = TOO_FAST, w kolejce czekalo juz \"palec podniesiony\" z panelu); teraz jak przy odblokowaniu, bez tego sprawdzenia",
                    "fingerprint: enrolment - the Oplus HAL rejected every touch while enrolling (\"Press firmly on the sensor\" = TOO_FAST, a \"finger up\" from the touch panel was already queued); now like unlocking, without that check",
                    "отпечаток: регистрация - HAL Oplus отклонял каждое касание при регистрации («Плотнее прижмите палец к сканеру» = TOO_FAST, «палец поднят» от сенсорной панели уже стоял в очереди); теперь как при разблокировке, без этой проверки"),
                FpHal::enrollTooFast),
        ) + listOfNotNull(fpLoc?.let { l ->
            Fix("odm", FpHal.PATH,
                tr("odcisk palca: ikona czytnika na ekranie - HAL podawal Androidowi czytnik boczny (POWER_BUTTON) bez polozenia; teraz pod ekranem (ultradzwiekowy), x=${l[0]} y=${l[1]} promien ${l[2]} ($model)",
                    "fingerprint: on-screen sensor icon - the HAL reported a side sensor (POWER_BUTTON) without a location; now under-display (ultrasonic), x=${l[0]} y=${l[1]} radius ${l[2]} ($model)",
                    "отпечаток: значок сенсора на экране - HAL сообщал о боковом сенсоре (POWER_BUTTON) без расположения; теперь подэкранный (ультразвуковой), x=${l[0]} y=${l[1]} радиус ${l[2]} ($model)"),
                { d -> FpHal.udfpsProps(d, l) })
        })

        for (f in fixes) {
            // system_ext osobno albo w system (system/system_ext/...)
            val (n, path) = when {
                chosen[f.part]?.let { img -> try { imgCat(img, f.path) } catch (_: Exception) { null } } != null -> f.part to f.path
                chosen["system"]?.let { img -> try { imgCat(img, "system/${f.part}/${f.path}") } catch (_: Exception) { null } } != null -> "system" to "system/${f.part}/${f.path}"
                else -> continue
            }
            val img = chosen.getValue(n)
            val data = imgCat(img, path) ?: continue
            val patches = f.make(data)
            if (patches == null) { log(tr("biblioteki: $path - kod nie pasuje do wzorca (inna wersja), pomijam: ${f.what}", "libraries: $path - code does not match (other version), skipped: ${f.what}", "библиотеки: $path - код не совпадает (другая версия), пропущено: ${f.what}")); continue }
            if (patches.isEmpty()) continue
            val out = File(outSys, "$n.img")
            when (fsType(img)) {
                "ext4" -> {
                    if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
                    val offs = Ext4Reader(out).use { r -> patches.map { (o, b) -> r.physicalOffset(path, o.toLong()) to b } }
                    if (offs.any { it.first == null }) { log(tr("biblioteki: $path - nie znaleziono danych w obrazie, pomijam", "libraries: $path - data not found in image, skipped", "библиотеки: $path - данные не найдены в образе, пропущено")); continue }
                    java.io.RandomAccessFile(out, "rw").use { raf -> for ((o, b) in offs) { raf.seek(o!!); raf.write(b) } }
                }
                "erofs" -> {
                    if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
                    val nd = data.copyOf(); for ((o, b) in patches) System.arraycopy(b, 0, nd, o, b.size)
                    ErofsPatcher(out).use { p -> p.putFile(path, nd); p.commit() }
                    checkImage(out)
                }
                else -> continue
            }
            val check = imgCat(out, path)
            if (check == null || patches.any { (o, b) -> !check.copyOfRange(o, o + b.size).contentEquals(b) } || check.size != data.size)
                throw IOException(tr("biblioteki: $path - poprawka sie nie zapisala", "libraries: $path - patch was not written", "библиотеки: $path - патч не записан"))
            chosen[n] = out
            log(tr("biblioteki: $n/${f.path} - ${f.what}", "libraries: $n/${f.path} - ${f.what}", "библиотеки: $n/${f.path} - ${f.what}"))
        }
    }

    /**
     * Zmiana bajtow pliku [path] w obrazie partycji [n] bez zmiany jego rozmiaru: ext4 w miejscu (kawalkami w obrebie
     * 1 KiB - kolejne bloki pliku nie musza lezec obok siebie), EROFS przez [ErofsPatcher]. [orig] - dane, do ktorych
     * odnosza sie zmiany (plik w obrazie musi byc identyczny). Kopia obrazu w [outSys], na koniec sprawdzenie odczytem.
     */
    private fun patchSameSize(chosen: MutableMap<String, File>, outSys: File, n: String, path: String, orig: ByteArray, patches: List<Pair<Int, ByteArray>>) {
        val img = chosen.getValue(n)
        val data = imgCat(img, path)
        if (data == null || !data.contentEquals(orig)) throw IOException(tr("$n/$path - plik w obrazie inny niz sprawdzany, nie poprawiam",
            "$n/$path - the file in the image differs from the checked one, not patching", "$n/$path - файл в образе отличается от проверенного, не исправляю"))
        val nd = data.copyOf()
        for ((o, b) in patches) System.arraycopy(b, 0, nd, o, b.size)
        val out = File(outSys, "$n.img")
        when (fsType(img)) {
            "ext4" -> {
                if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
                val chunks = ArrayList<Pair<Long, ByteArray>>()
                Ext4Reader(out).use { r ->
                    for ((o, b) in patches) {
                        var p = 0
                        while (p < b.size) {
                            val fo = o + p
                            val len = minOf(b.size - p, 1024 - fo % 1024)
                            val ph = r.physicalOffset(path, fo.toLong()) ?: throw IOException(tr("$n/$path - nie znaleziono danych w obrazie ext4",
                                "$n/$path - data not found in the ext4 image", "$n/$path - данные не найдены в образе ext4"))
                            chunks += ph to b.copyOfRange(p, p + len)
                            p += len
                        }
                    }
                }
                java.io.RandomAccessFile(out, "rw").use { raf -> for ((o, b) in chunks) { raf.seek(o); raf.write(b) } }
            }
            "erofs" -> {
                if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
                ErofsPatcher(out).use { p -> p.putFile(path, nd); p.commit() }
                checkImage(out)
            }
            else -> throw IOException(tr("$n/$path - obraz ${fsType(img)}, nie ext4 ani EROFS", "$n/$path - the image is ${fsType(img)}, not ext4 or EROFS", "$n/$path - образ ${fsType(img)}, не ext4 и не EROFS"))
        }
        if (imgCat(out, path)?.contentEquals(nd) != true) throw IOException(tr("$n/$path - poprawka sie nie zapisala", "$n/$path - the patch was not written", "$n/$path - исправление не записано"))
        chosen[n] = out
    }

    /**
     * Nakladki (RRO) z vendor/overlay i odm/overlay dawcy AOSP: drzewa LineageOS instaluja tam konfiguracje, ktorej
     * system dawcy potrzebuje, a vendor/odm ColorOS jej nie maja:
     *  - vendor: hardware/oplus TelephonyResCommon (config_ims_mmtel_package=org.codeaurora.ims) - bez niej
     *    "NO_IMS_SERVICE_CONFIGURED", polaczenia przychodzace przez VoLTE gina ("Null mTracker"); Wifi, NFC...
     *  - odm (device_specific): OPlusFrameworksResTarget / OPlusSystemUIResTarget - wyciecie ekranu, promien rogow,
     *    wysokosc i margines paska stanu (bez nich zegar wchodzi pod zaokraglony rog), krzywe jasnosci
     * Kopiowane sa nakladki, ktorych baza nie ma. Atrybuty i etykieta SELinux (vendor_overlay_file) - jak sasiednie
     * pliki; gdy odm bazy nie ma katalogu overlay - wzor z vendor/overlay.
     */
    private fun copyDonorOverlays(chosen: MutableMap<String, File>, donorImgs: Map<String, File>, outSys: File) {
        // wzor atrybutow nakladki (katalog i plik) z vendor/overlay bazy
        val tpl: Pair<ErofsPatcher.Node?, ErofsPatcher.Node?> = chosen["vendor"]?.takeIf { fsType(it) == "erofs" }?.let { v ->
            try { ErofsPatcher(v, readOnly = true).use { p ->
                p.templateOf("overlay") to p.list("overlay")?.firstOrNull { it.name.endsWith(".apk") }?.let { p.templateOf("overlay/${it.name}") }
            } } catch (_: Exception) { null }
        } ?: (null to null)
        for (part in listOf("vendor", "odm")) {
            val dimg = donorImgs[part] ?: continue
            val img = chosen[part] ?: continue
            val donor = imgList(dimg, "overlay")?.filter { it.endsWith(".apk") }.orEmpty()
            if (donor.isEmpty()) continue
            if (fsType(img) != "erofs") { log(tr("nakladki: $part bazy nie jest EROFS - pomijam", "overlays: base $part is not EROFS - skipping", "оверлеи: $part базы не EROFS - пропускаю")); continue }
            val base = imgList(img, "overlay")?.toSet()
            if (base == null && (tpl.first == null || tpl.second == null)) { log(tr("nakladki: brak $part/overlay w bazie i wzoru z vendora - pomijam", "overlays: no $part/overlay in base and no vendor template - skipping", "оверлеи: нет $part/overlay в базе и нет шаблона vendor - пропускаю")); continue }
            val add = LinkedHashMap<String, ByteArray>()
            for (n in donor.sorted()) {
                if (base != null && n in base) continue
                val data = try { imgCat(dimg, "overlay/$n") } catch (_: Exception) { null } ?: continue
                if (data.size < 4 || data[0] != 'P'.code.toByte() || data[1] != 'K'.code.toByte()) continue
                add[n] = data
            }
            if (add.isEmpty()) { log(tr("nakladki: $part bazy ma juz wszystkie nakladki dawcy (${donor.size})", "overlays: base $part already has all donor overlays (${donor.size})", "оверлеи: в $part базы уже есть все оверлеи донора (${donor.size})")); continue }
            val out = File(outSys, "$part.img")
            if (img.canonicalPath != out.canonicalPath) copyImage(img, out)
            ErofsPatcher(out).use { p ->
                if (base == null) p.mkdir("overlay", tpl.first!!)
                add.forEach { (n, d) -> p.putFile("overlay/$n", d, if (base == null) tpl.second else null) }
                p.commit()
            }
            checkImage(out)
            chosen[part] = out
            log(tr("nakladki: $part/overlay + ${add.size} z dawcy (${add.keys.joinToString { it.removeSuffix(".apk") }})",
                "overlays: $part/overlay + ${add.size} from donor (${add.keys.joinToString { it.removeSuffix(".apk") }})",
                "оверлеи: $part/overlay + ${add.size} от донора (${add.keys.joinToString { it.removeSuffix(".apk") }})"))
        }
    }

    // =====================================================================================
    // Dolby z vendora dawcy AOSP
    // =====================================================================================

    /**
     * Usluga HAL z vendora dawcy AOSP, ktorej vendor bazy nie ma. Dolby w Evolution X (vendor/sony/dolby): aplikacja
     * org.lunaris.dolby jest w system_ext dawcy, ale usluga vendor.dolby.dms.service, efekty soundfx (DAP,
     * poziomowanie glosnosci, gry), dax-default.xml, init, VINTF i reguly SELinux - w vendorze dawcy, ktorego miks nie
     * bierze. Vendor ColorOS nie ma efektu o tym UUID: "EffectsFactoryHalAidl: UUID not found 9d4921da-..." ->
     * AudioEffect -3 -> aplikacja (persistent, UID system) pada w kolko (RMX8899, Evolution X 12.4, 2026-12-05).
     */
    private class HalPort(
        val name: String,
        val files: LinkedHashMap<String, ByteArray>,   // sciezka w vendor -> zawartosc
        val exec: String,
        val execCtx: String,
        val seeds: Set<String>,                        // typy z kontekstow dawcy
        val fileCtx: List<String>,
        val svcCtx: List<String>,
        val effLibs: List<String>,                     // <library .../> z konfiguracji efektow dawcy
        val effects: List<String>,                     // <effect .../>
        val fromSystem: List<String>,                  // zaleznosci spoza vendora (system/LLNDK)
        val vintfMade: Boolean,
    ) { var policyOk = false }

    private fun ctxLines(t: String) = t.lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    /** Plan przeniesienia Dolby (null = nie dotyczy albo sie nie da - powod w logu). */
    private fun planDonorDolby(chosen: Map<String, File>, donorImgs: Map<String, File>): HalPort? {
        val dv = donorImgs["vendor"] ?: return null
        val bv = chosen["vendor"] ?: return null
        val exec = "bin/hw/vendor.dolby.dms.service"
        val execData = (try { imgCat(dv, exec) } catch (_: Exception) { null }) ?: return null
        step(tr("Dolby z vendora dawcy", "Dolby from the donor vendor", "Dolby из vendor донора"))
        fun skip(pl: String, en: String, ru: String): HalPort? { log(tr("Dolby: $pl - pomijam", "Dolby: $en - skipped", "Dolby: $ru - пропущено")); return null }
        if (fsType(bv) != "erofs") return skip("vendor bazy nie jest EROFS", "base vendor is not EROFS", "vendor базы не EROFS")
        if (imgList(bv, "bin/hw")?.contains("vendor.dolby.dms.service") == true) return skip("vendor bazy ma juz usluge Dolby", "base vendor already has the Dolby service", "в vendor базы уже есть служба Dolby")
        val baseCfg = listOfNotNull(bv, chosen["odm"]).flatMap { img -> try { catAll(img, "audio_effects_config.xml").values } catch (_: Exception) { emptyList() } }
        if (baseCfg.any { String(it).contains(DOLBY_DAP_UUID) }) return skip("baza ma juz efekt Dolby ($DOLBY_DAP_UUID)", "base already has the Dolby effect ($DOLBY_DAP_UUID)", "в базе уже есть эффект Dolby ($DOLBY_DAP_UUID)")

        // konfiguracja efektow dawcy z Dolby
        val cfgPaths = listOf("etc/audio_effects_config.xml", "etc/audio/audio_effects_config.xml") +
            imgList(dv, "etc/audio").orEmpty().filter { it.startsWith("sku_") }.map { "etc/audio/$it/audio_effects_config.xml" }
        val dCfg = cfgPaths.firstNotNullOfOrNull { pth -> (try { imgCat(dv, pth) } catch (_: Exception) { null })?.let { String(it) }?.takeIf { DOLBY_DAP_UUID in it } }
            ?: return skip("brak efektu $DOLBY_DAP_UUID w konfiguracji efektow dawcy", "no $DOLBY_DAP_UUID effect in the donor effects config", "нет эффекта $DOLBY_DAP_UUID в конфигурации эффектов донора")
        val cfg = dCfg.replace(Regex("""<!--[\s\S]*?-->"""), "")
        val libs = Regex("""<library\s+name="([^"]+)"\s+path="([^"]+)"\s*/>""").findAll(cfg).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val effs = Regex("""<effect\s[^>]*/>""").findAll(cfg).map { it.value.replace(Regex("""\s+"""), " ") }.toList()
        fun attr(tag: String, a: String) = Regex("""\b$a="([^"]+)"""").find(tag)?.groupValues?.get(1)
        val baseFx = (imgList(bv, "lib64/soundfx").orEmpty() + chosen["odm"]?.let { imgList(it, "lib64/soundfx") }.orEmpty()).toSet()
        val donorFx = imgList(dv, "lib64/soundfx").orEmpty().toSet()
        val newLibs = libs.filter { (_, pth) -> pth in donorFx && pth !in baseFx }
        val newNames = newLibs.map { it.first }.toSet()
        val dapLib = effs.firstOrNull { attr(it, "uuid") == DOLBY_DAP_UUID }?.let { attr(it, "library") }
        if (dapLib == null || dapLib !in newNames) return skip("efekt Dolby dawcy nie ma wlasnej biblioteki w soundfx", "the donor Dolby effect has no own soundfx library", "у эффекта Dolby донора нет своей библиотеки в soundfx")
        val effects = effs.filter { attr(it, "library") in newNames }
        val effLibs = newLibs.map { (n, pth) -> "<library name=\"$n\" path=\"$pth\"/>" }

        val files = LinkedHashMap<String, ByteArray>()
        files[exec] = execData
        for ((_, pth) in newLibs) files["lib64/soundfx/$pth"] = (try { imgCat(dv, "lib64/soundfx/$pth") } catch (_: Exception) { null })
            ?: return skip("nie odczytano lib64/soundfx/$pth z dawcy", "could not read lib64/soundfx/$pth from the donor", "не прочитан lib64/soundfx/$pth из донора")
        // init: plik .rc z usluga
        val baseRc = imgList(bv, "etc/init").orEmpty().toSet()
        val rcs = imgList(dv, "etc/init").orEmpty().filter { it.endsWith(".rc") }.mapNotNull { n ->
            (try { imgCat(dv, "etc/init/$n") } catch (_: Exception) { null })?.takeIf { String(it).contains("vendor.dolby.dms.service") }?.let { n to it }
        }
        if (rcs.isEmpty()) return skip("brak pliku init z vendor.dolby.dms.service w dawcy", "no init file with vendor.dolby.dms.service in the donor", "нет init-файла с vendor.dolby.dms.service у донора")
        rcs.forEach { (n, d) -> files["etc/init/" + (if (n in baseRc) "franken_dolby_$n" else n)] = d }
        // VINTF: fragment z vendor.dolby.dms albo blok <hal> wyciety z manifest.xml dawcy
        var vintfMade = false
        val frags = imgList(dv, "etc/vintf/manifest").orEmpty().filter { it.endsWith(".xml") }.mapNotNull { n ->
            (try { imgCat(dv, "etc/vintf/manifest/$n") } catch (_: Exception) { null })?.takeIf { String(it).contains("vendor.dolby.dms") }?.let { n to it }
        }
        if (frags.isNotEmpty()) frags.forEach { (n, d) -> files["etc/vintf/manifest/$n"] = d }
        else {
            val man = (try { imgCat(dv, "etc/vintf/manifest.xml") } catch (_: Exception) { null })?.let { String(it) }
            val at = man?.indexOf("vendor.dolby.dms") ?: -1
            val st = if (at < 0) -1 else man!!.lastIndexOf("<hal", at)
            val en = if (at < 0) -1 else man!!.indexOf("</hal>", at)
            if (st < 0 || en < 0) return skip("brak vendor.dolby.dms w VINTF dawcy", "no vendor.dolby.dms in the donor VINTF", "нет vendor.dolby.dms в VINTF донора")
            files["etc/vintf/manifest/franken-dolby-dms.xml"] = ("<manifest version=\"1.0\" type=\"device\">\n    " + man!!.substring(st, en + 6) + "\n</manifest>\n").toByteArray()
            vintfMade = true
        }
        // etc/dolby (dax-default.xml)
        for (n in imgList(dv, "etc/dolby").orEmpty()) {
            (try { imgCat(dv, "etc/dolby/$n") } catch (_: Exception) { null })?.let { files["etc/dolby/$n"] = it }
        }
        // biblioteki, ktorych vendor/odm bazy nie maja - z vendora dawcy (z ich zaleznosciami)
        val baseLibs = (imgList(bv, "lib64").orEmpty() + chosen["odm"]?.let { imgList(it, "lib64") }.orEmpty()).toHashSet()
        val donorLibs = imgList(dv, "lib64").orEmpty().toHashSet()
        val fromSystem = java.util.TreeSet<String>()
        val queue = ArrayDeque(files.filterKeys { it == exec || it.startsWith("lib64/soundfx/") }.values)
        val seen = HashSet<String>()
        while (queue.isNotEmpty()) {
            for (n in ElfDeps.needed(queue.removeFirst())) {
                if (!seen.add(n) || n in baseLibs) continue
                if (n in donorLibs) {
                    val d = (try { imgCat(dv, "lib64/$n") } catch (_: Exception) { null }) ?: return skip("nie odczytano lib64/$n z dawcy", "could not read lib64/$n from the donor", "не прочитан lib64/$n из донора")
                    files["lib64/$n"] = d; queue += d
                } else fromSystem += n
            }
        }
        // konteksty SELinux dawcy: plik wykonywalny, dane (/data/vendor/dolby), usluga
        val dFc = (try { imgCat(dv, "etc/selinux/vendor_file_contexts") } catch (_: Exception) { null })?.let { String(it) }
            ?: return skip("brak vendor_file_contexts dawcy", "no donor vendor_file_contexts", "нет vendor_file_contexts донора")
        val dSc = (try { imgCat(dv, "etc/selinux/vendor_service_contexts") } catch (_: Exception) { null })?.let { String(it) }.orEmpty()
        val ws = Regex("""\s+""")
        val execLine = ctxLines(dFc).lastOrNull { l -> try { Regex(l.split(ws).first()).matches("/vendor/$exec") } catch (_: Exception) { false } }
        val execCtx = execLine?.split(ws)?.last()
        val execType = execCtx?.split(':')?.getOrNull(2)
        if (execLine == null || execCtx == null || execType == null || execType == "vendor_file")
            return skip("plik wykonywalny uslugi bez wlasnej etykiety w kontekstach dawcy", "the service binary has no own label in the donor contexts", "у исполняемого файла службы нет своей метки в контекстах донора")
        val dataLines = ctxLines(dFc).filter { it.startsWith("/data/vendor/dolby") }
        val svcLines = ctxLines(dSc).filter { it.startsWith("vendor.dolby.dms.") }
        val seeds = (listOf(execType) + (dataLines + svcLines).mapNotNull { it.split(ws).last().split(':').getOrNull(2) }).toSet()
        val size = files.values.sumOf { it.size } / 1024
        log(tr("Dolby: vendor dawcy ma usluge i efekt Dolby, vendor bazy nie - plan: ${files.size} plikow ($size KB): ${files.keys.joinToString { it.substringAfterLast('/') }}; " +
                "efekty: ${effects.mapNotNull { attr(it, "name") }.joinToString()}; z systemu: ${fromSystem.joinToString()}",
            "Dolby: the donor vendor has the Dolby service and effect, the base vendor does not - plan: ${files.size} files ($size KB): ${files.keys.joinToString { it.substringAfterLast('/') }}; " +
                "effects: ${effects.mapNotNull { attr(it, "name") }.joinToString()}; from system: ${fromSystem.joinToString()}",
            "Dolby: в vendor донора есть служба и эффект Dolby, в vendor базы нет - план: ${files.size} файлов ($size КБ): ${files.keys.joinToString { it.substringAfterLast('/') }}; " +
                "эффекты: ${effects.mapNotNull { attr(it, "name") }.joinToString()}; из system: ${fromSystem.joinToString()}"))
        return HalPort("Dolby", files, exec, execCtx, seeds, listOf(execLine) + dataLines, svcLines, effLibs, effects, fromSystem.toList(), vintfMade)
    }

    /** Konfiguracja efektow z dopisanymi bibliotekami i efektami Dolby (null = bez zmian). */
    private fun addDolbyEffects(xml: String, port: HalPort): String? {
        if (DOLBY_DAP_UUID in xml) return null
        val ei = xml.lastIndexOf("</effects>")
        val li = xml.lastIndexOf("</libraries>")
        if (ei < 0 || li < 0 || li > ei) return null
        fun lineStart(i: Int) = xml.lastIndexOf('\n', i) + 1
        val e0 = lineStart(ei); val l0 = lineStart(li)
        return xml.substring(0, l0) + "        <!-- Franken: Dolby z vendora dawcy -->\n" + port.effLibs.joinToString("") { "        $it\n" } +
            xml.substring(l0, e0) + "        <!-- Franken: Dolby z vendora dawcy -->\n" + port.effects.joinToString("") { "        $it\n" } + xml.substring(e0)
    }

    /** Pliki Dolby do vendora bazy, konteksty SELinux, efekty w konfiguracji vendora i odm (po regulach w checkSepolicy). */
    private fun portDonorHal(chosen: MutableMap<String, File>, outSys: File, port: HalPort) {
        if (!port.policyOk) {
            log(tr("${port.name}: NIE przeniesiony (reguly SELinux sie nie kompiluja) - aplikacja ${port.name} dawcy bedzie sie wylaczac; mozna ja wylaczyc: pm disable-user org.lunaris.dolby",
                "${port.name}: NOT ported (SELinux rules do not compile) - the donor ${port.name} app will keep crashing; it can be disabled: pm disable-user org.lunaris.dolby",
                "${port.name}: НЕ перенесён (правила SELinux не компилируются) - приложение ${port.name} донора будет падать; его можно отключить: pm disable-user org.lunaris.dolby"))
            return
        }
        step(tr("${port.name}: pliki do vendora bazy", "${port.name}: files into the base vendor", "${port.name}: файлы в vendor базы"))
        val v = chosen.getValue("vendor")
        val out = File(outSys, "vendor.img")
        if (v.canonicalPath != out.canonicalPath) copyImage(v, out)
        val fc = imgCat(out, "etc/selinux/vendor_file_contexts")?.let { String(it) }
        val sc = imgCat(out, "etc/selinux/vendor_service_contexts")?.let { String(it) }
        val vCfg = try { catAll(out, "audio_effects_config.xml") } catch (_: Exception) { emptyMap() }
        val cfgDone = ArrayList<String>()
        ErofsPatcher(out).use { p ->
            fun regTemplate(dir: String): ErofsPatcher.Node? = p.list(dir)?.firstNotNullOfOrNull { d ->
                if (d.type != ErofsPatcher.FT_REG) null else p.templateOf("$dir/${d.name}")
            }
            fun ensureDir(path: String) {
                if (path.isEmpty() || p.exists(path)) return
                val parent = path.substringBeforeLast('/', "")
                ensureDir(parent)
                var a = parent
                var tpl = if (a.isEmpty()) null else p.templateOf(a)
                while (tpl == null && a.isNotEmpty()) { a = a.substringBeforeLast('/', ""); tpl = if (a.isEmpty()) null else p.templateOf(a) }
                p.mkdir(path, tpl ?: p.templateOf("etc") ?: throw IOException("brak wzoru katalogu dla $path"))
            }
            for ((path, data) in port.files) {
                val dir = path.substringBeforeLast('/')
                ensureDir(dir)
                val ctx = when {
                    path == port.exec -> port.execCtx
                    path.startsWith("lib64/") -> "u:object_r:vendor_file:s0"
                    else -> null
                }
                val base = regTemplate(dir) ?: regTemplate(if (path.startsWith("lib64/")) "lib64" else if (path.startsWith("bin/")) "bin/hw" else "etc/init")
                val t = base?.let { if (ctx == null) it else ErofsPatcher.NewFile(it.mode, it.uid, it.gid, labelLike(it.xattrs, ctx), ByteArray(0)) }
                p.putFile(path, data, t)
            }
            fun append(path: String, old: String?, lines: List<String>) {
                if (old == null || lines.isEmpty()) return
                val have = ctxLines(old).toSet()
                val add = lines.filter { it !in have }
                if (add.isEmpty()) return
                p.putFile(path, (old.trimEnd() + "\n# Franken: ${port.name} z vendora dawcy\n" + add.joinToString("\n") + "\n").toByteArray())
            }
            append("etc/selinux/vendor_file_contexts", fc, port.fileCtx)
            append("etc/selinux/vendor_service_contexts", sc, port.svcCtx)
            for ((path, data) in vCfg) addDolbyEffects(String(data), port)?.let { p.putFile(path, it.toByteArray()); cfgDone += "vendor/$path" }
            p.commit()
        }
        checkImage(out)
        chosen["vendor"] = out
        // odm: konfiguracja efektow (pierwsza w kolejnosci wyszukiwania: /odm/etc, /vendor/etc/audio/sku_*, /vendor/etc)
        chosen["odm"]?.takeIf { fsType(it) == "erofs" }?.let { odm ->
            val oCfg = try { catAll(odm, "audio_effects_config.xml") } catch (_: Exception) { emptyMap() }
            val edits = oCfg.mapNotNull { (path, data) -> addDolbyEffects(String(data), port)?.let { path to it } }
            if (edits.isNotEmpty()) {
                val o = File(outSys, "odm.img")
                if (odm.canonicalPath != o.canonicalPath) copyImage(odm, o)
                ErofsPatcher(o).use { p -> edits.forEach { (path, x) -> p.putFile(path, x.toByteArray()); cfgDone += "odm/$path" }; p.commit() }
                checkImage(o)
                chosen["odm"] = o
            }
        }
        log(tr("${port.name}: vendor + ${port.files.size} plikow z dawcy (usluga ${port.exec.substringAfterLast('/')}, efekty ${port.effLibs.size} bibliotek, " +
                "${if (port.vintfMade) "VINTF wyciety z manifest.xml dawcy" else "VINTF"}, konteksty: ${port.fileCtx.size + port.svcCtx.size}); efekty dopisane do: ${cfgDone.joinToString().ifEmpty { "-" }}" +
                (if (cfgDone.isEmpty()) " - UWAGA: zadna konfiguracja efektow bazy nie zostala zmieniona, ${port.name} nie zadziala" else ""),
            "${port.name}: vendor + ${port.files.size} files from the donor (service ${port.exec.substringAfterLast('/')}, effects ${port.effLibs.size} libraries, " +
                "${if (port.vintfMade) "VINTF cut from the donor manifest.xml" else "VINTF"}, contexts: ${port.fileCtx.size + port.svcCtx.size}); effects added to: ${cfgDone.joinToString().ifEmpty { "-" }}" +
                (if (cfgDone.isEmpty()) " - WARNING: no base effects config was changed, ${port.name} will not work" else ""),
            "${port.name}: vendor + ${port.files.size} файлов от донора (служба ${port.exec.substringAfterLast('/')}, эффекты ${port.effLibs.size} библиотек, " +
                "${if (port.vintfMade) "VINTF вырезан из manifest.xml донора" else "VINTF"}, контексты: ${port.fileCtx.size + port.svcCtx.size}); эффекты добавлены в: ${cfgDone.joinToString().ifEmpty { "-" }}" +
                (if (cfgDone.isEmpty()) " - ВНИМАНИЕ: ни одна конфигурация эффектов базы не изменена, ${port.name} не заработает" else "")))
    }

    /** Plik z partycji: osobny obraz albo (system_ext/product) wewnatrz system; system jako root ("system/...") albo nie. */
    private fun partFile(chosen: Map<String, File>, n: String, p: String): ByteArray? {
        fun cat(img: File?, path: String) = img?.let { try { imgCat(it, path) } catch (_: Exception) { null } }
        return when (n) {
            "system" -> cat(chosen["system"], "system/$p") ?: cat(chosen["system"], p)
            "system_ext", "product" -> cat(chosen[n], p) ?: cat(chosen["system"], "system/$n/$p")
            else -> cat(chosen[n], p)
        }
    }

    private var secilcUsed = "secilc"

    /** secilc wisi - przerwanie budowy zamiast cichego "sprawdzenia przyblizonego". */
    private class SecilcTimeout(msg: String) : IOException(msg)

    /** Kompilacja jak w init. null = OK, tekst = blad. Wyjatek, gdy secilc nie da sie uruchomic. */
    private fun secilc(files: List<File>, dir: File): String? {
        // wlasny (jniLibs, wykonywalny dla aplikacji), potem systemowy (zwykle zablokowany: error=13)
        val bin = tools.secilc?.takeIf { it.canExecute() } ?: File(SECILC).takeIf { it.isFile }
            ?: throw IOException(tr("brak secilc (libsecilc.so i $SECILC)", "no secilc (libsecilc.so and $SECILC)", "нет secilc (libsecilc.so и $SECILC)"))
        secilcUsed = if (bin == tools.secilc) tr("secilc aplikacji", "app secilc", "secilc приложения") else bin.path
        val out = File(dir, "policy.out")
        val outLog = File(dir, "secilc.log")
        val cmd = listOf(bin.path, files[0].absolutePath, "-m", "-M", "true", "-G", "-N", "-c", "30", files[1].absolutePath, "-o", out.absolutePath, "-f", "/dev/null") +
            files.drop(2).map { it.absolutePath }
        // wyjscie do pliku: odczyt potoku blokowal przed waitFor, wiec limit czasu nigdy nie dzialal
        val p = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).redirectOutput(outLog).start()
        if (!p.waitFor(SECILC_TIMEOUT_MIN, java.util.concurrent.TimeUnit.MINUTES)) {
            p.destroyForcibly()
            throw SecilcTimeout(tr("SELinux: secilc nie skonczyl w $SECILC_TIMEOUT_MIN min - przerywam (wyslij log)",
                "SELinux: secilc did not finish in $SECILC_TIMEOUT_MIN min - stopping (send the log)",
                "SELinux: secilc не завершился за $SECILC_TIMEOUT_MIN мин - останавливаюсь (пришлите лог)"))
        }
        val text = try { outLog.readText() } catch (_: Exception) { "" }
        out.delete(); outLog.delete()
        return if (p.exitValue() == 0) null else text.trim().ifEmpty { "secilc: kod ${p.exitValue()}" }
    }

    /**
     * Uslugi init perf HAL Qualcomma w vendorze bazy (binarka /vendor/bin/hw/vendor.qti.hardware.perf*) - przeladowanie po zmianie
     * [PERFD_FILE]. Najpierw pliki .rc z "perf" w nazwie, gdy w nich nic - wszystkie.
     */
    private fun perfHalServices(vendor: File?): List<String> {
        if (vendor == null) return emptyList()
        val re = Regex("""(?m)^\s*service\s+(\S+)\s+/vendor/bin/hw/vendor\.qti\.hardware\.perf\S*""")
        val rcs = listOf("etc/init", "etc/init/hw").flatMap { d -> imgList(vendor, d).orEmpty().filter { it.endsWith(".rc") }.map { "$d/$it" } }
        val out = LinkedHashSet<String>()
        for (pass in listOf(rcs.filter { it.substringAfterLast('/').contains("perf") }, rcs.filter { !it.substringAfterLast('/').contains("perf") })) {
            for (rc in pass) {
                val txt = try { imgCat(vendor, rc) } catch (_: Exception) { null } ?: continue
                re.findAll(String(txt)).forEach { out += it.groupValues[1] }
            }
            if (out.isNotEmpty()) break
        }
        return out.toList()
    }

    /** Nazwy w katalogu obrazu EROFS albo ext4. */
    private fun imgList(img: File, path: String): List<String>? = try {
        when (fsType(img)) {
            "ext4" -> Ext4Reader(img).use { it.list(path) }
            "erofs" -> ErofsPatcher(img, readOnly = true).use { p -> p.list(path.trimStart('/'))?.map { it.name } }
            else -> null
        }?.filter { it != "." && it != ".." }
    } catch (_: Exception) { null }

    /** Pliki o danej nazwie w obrazie -> zawartosc (dump.erofs --cat, bez wypakowania). */
    private fun catAll(img: File, name: String): Map<String, ByteArray> {
        val paths = ErofsPatcher(img, readOnly = true).use { findFiles(it, name) }
        return paths.associateWith { tools.cat(img, it) }
    }

    // =====================================================================================
    // dzwonki
    // =====================================================================================

    private fun addRingtones(productImg: File, myProductRoot: File, out: File): File? {
        step(tr("dzwonki", "ringtones", "рингтоны"))
        // zrodla po kolei: my_product dawcy, potem my_product bazy (np. OPPO nie ma haptic_ringtone)
        val roots = listOf(myProductRoot, File(work, "base_my_product")).filter { it.isDirectory }
        val plan = LinkedHashMap<String, File>()
        var srcName = ""
        for (root in roots) {
            ringtonePlan(root).takeIf { it.isNotEmpty() }?.let { plan.putAll(it); srcName = if (root == myProductRoot) tr("dawcy", "donor", "донора") else tr("bazy", "base", "базы"); }
            if (plan.isNotEmpty()) break
        }
        if (plan.isEmpty()) { log(tr("dzwonki: brak plikow dzwonkow w my_product dawcy i bazy - pomijam", "ringtones: no ringtone files in donor or base my_product - skipping", "рингтоны: нет файлов рингтонов в my_product донора и базы - пропускаю")); return null }
        val nRing = plan.keys.count { it.startsWith("media/audio/ringtones/") }
        val nNotif = plan.keys.count { it.startsWith("media/audio/notifications/") }
        val todo = ErofsPatcher(productImg, readOnly = true).use { p -> plan.filterKeys { !p.exists(it) } }
        if (todo.isEmpty()) { log(tr("dzwonki: product ma juz wszystkie pliki - bez zmian", "ringtones: product already has all files - unchanged", "рингтоны: в product уже есть все файлы - без изменений")); return null }
        copyImage(productImg, out)
        ErofsPatcher(out).use { p ->
            fun ensureDir(path: String) {
                if (path.isEmpty() || p.exists(path)) return
                val parent = path.substringBeforeLast('/', "")
                ensureDir(parent)
                val t = p.templateOf(parent) ?: p.attrsOf(p.rootNid)
                p.mkdir(path, t)
            }
            for ((rel, f) in todo) {
                val dir = rel.substringBeforeLast('/')
                ensureDir(dir)
                val d = p.templateOf(dir) ?: p.attrsOf(p.rootNid)
                p.putFile(rel, f.readBytes(), ErofsPatcher.NewFile(0x81A4, d.uid, d.gid, d.xattrs, ByteArray(0)))
            }
            p.commit()
        }
        log(tr("dzwonki: dodano ${todo.size} plikow z my_product $srcName (dzwonki: $nRing, powiadomienia: $nNotif)", "ringtones: added ${todo.size} files from $srcName my_product (ringtones: $nRing, notifications: $nNotif)", "рингтоны: добавлено ${todo.size} файлов из my_product $srcName (рингтоны: $nRing, уведомления: $nNotif)"))
        checkImage(out)
        return out
    }

    /** Pliki dzwonkow w wypakowanym my_product: haptic_ringtone (ringtone_/notification_/alarm_*.ogg)
     *  albo katalogi ringtones/notifications/alarms z plikami audio. */
    private fun ringtonePlan(root: File): Map<String, File> {
        val audio = setOf("ogg", "mp3", "flac", "wav", "m4a")
        fun files(d: File) = d.listFiles { f -> f.isFile && f.extension.lowercase() in audio }.orEmpty().sortedBy { it.name }
        val plan = LinkedHashMap<String, File>()
        val hr = File(root, "res/audio/haptic_ringtone")
        val hdirs = listOf(File(hr, "output122HZ")) + hr.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
        hdirs.firstOrNull { d -> d.isDirectory && files(d).any { it.name.startsWith("ringtone_") || it.name.startsWith("notification_") } }?.let { d ->
            files(d).forEach { f ->
                when {
                    f.name.startsWith("ringtone_") -> { plan["media/audio/ringtones/${f.name}"] = f; plan["media/audio/alarms/${f.name}"] = f }
                    f.name.startsWith("notification_") -> plan["media/audio/notifications/${f.name}"] = f
                    f.name.startsWith("alarm_") -> plan["media/audio/alarms/${f.name}"] = f
                }
            }
            return plan
        }
        // katalogi ringtones / notifications / alarms (np. media/audio/... w my_product)
        root.walkTopDown().maxDepth(5).filter { it.isDirectory }.forEach { d ->
            val cat = when (d.name.lowercase()) { "ringtones", "ringtone" -> "ringtones"; "notifications", "notification" -> "notifications"; "alarms", "alarm" -> "alarms"; else -> null }
            if (cat != null) files(d).forEach { f -> plan.putIfAbsent("media/audio/$cat/${f.name}", f) }
        }
        return plan
    }

    /** my_product/lib64 i lib dawcy -> product/lib64 i lib (jak nakladka lowerdir=/my_product/lib64:/product/lib64). */
    private fun addProductLibs(productImg: File, myProductRoot: File, out: File): File? {
        step(tr("biblioteki my_product", "my_product libraries", "библиотеки my_product"))
        val plan = LinkedHashMap<String, File>()
        for (d in listOf("lib64", "lib")) {
            File(myProductRoot, d).listFiles { f -> f.name.endsWith(".so") && !java.nio.file.Files.isSymbolicLink(f.toPath()) && f.isFile }.orEmpty()
                .sortedBy { it.name }.forEach { plan["$d/${it.name}"] = it }
        }
        if (plan.isEmpty()) { log(tr("biblioteki: my_product nie ma lib64 - pomijam", "libraries: my_product has no lib64 - skipping", "библиотеки: в my_product нет lib64 - пропускаю")); return null }
        if (productImg.canonicalPath != out.canonicalPath) copyImage(productImg, out)
        var added = 0; var replaced = 0; var bytes = 0L
        ErofsPatcher(out).use { p ->
            for (d in plan.keys.map { it.substringBefore('/') }.distinct()) {
                if (!p.exists(d)) p.mkdir(d, p.templateOf("lib64") ?: p.templateOf("etc") ?: p.attrsOf(p.rootNid))
            }
            val fileTpl = p.list("lib64")?.firstOrNull { it.name.endsWith(".so") }?.let { p.templateOf("lib64/${it.name}") }
            for ((rel, f) in plan) {
                if (p.exists(rel)) replaced++ else added++
                p.putFile(rel, f, fileTpl)
                bytes += f.length()
            }
            p.commit()
        }
        log(tr("biblioteki: my_product/lib64 -> product/lib64: dodano $added, podmieniono $replaced (${bytes / (1 shl 20)} MB) - Aparat i efekty dawcy",
            "libraries: my_product/lib64 -> product/lib64: added $added, replaced $replaced (${bytes / (1 shl 20)} MB) - donor Camera and effects",
            "библиотеки: my_product/lib64 -> product/lib64: добавлено $added, заменено $replaced (${bytes / (1 shl 20)} МБ) - Камера и эффекты донора"))
        checkImage(out)
        return out
    }

    /**
     * product dawcy AOSP w ext4 -> EROFS ([Ext4ToErofs]: kazdy plik sprawdzony), zeby dalo sie do niego dopisac
     * aplikacje (i pliki dotknij dwukrotnie). Tylko gdy fstab bazy montuje /product takze jako erofs (RMX8899:
     * "erofs, ext4"). Przy bledzie albo roznicy zostaje ext4 dawcy (aplikacja nie zostanie wbudowana).
     */
    private fun productToErofs(src: File, outSys: File): File? {
        val types = fstabTypes["/product"]
        if (types == null || "erofs" !in types) {
            log(tr("product: ext4 - fstab bazy montuje /product jako ${types?.joinToString() ?: "(brak wpisu)"}, nie erofs - zostaje ext4",
                "product: ext4 - the base fstab mounts /product as ${types?.joinToString() ?: "(no entry)"}, not erofs - kept as ext4",
                "product: ext4 - fstab базы монтирует /product как ${types?.joinToString() ?: "(нет записи)"}, не erofs - остаётся ext4"))
            return null
        }
        step(tr("product: ext4 -> EROFS", "product: ext4 -> EROFS", "product: ext4 -> EROFS"))
        val out = File(outSys, "product.img")
        val t0 = System.currentTimeMillis()
        // product poprawiony juz w miejscu (ext4, np. wylaczone wpisy genfscon) lezy pod nazwa wyniku - zrodlo na bok
        val inPlace = src.canonicalPath == out.canonicalPath
        val from = if (!inPlace) src else File(outSys, "product.ext4.tmp").also { tmp ->
            tmp.delete()
            if (!src.renameTo(tmp)) {
                log(tr("product: ext4 -> EROFS - nie da sie odlozyc poprawionego ext4 - zostaje ext4", "product: ext4 -> EROFS - cannot move the patched ext4 aside - kept as ext4",
                    "product: ext4 -> EROFS - не удаётся отложить исправленный ext4 - остаётся ext4"))
                return null
            }
        }
        val srcLen = from.length()
        return try {
            val s = Ext4ToErofs.convert(from, out, tools.mkfs)
            checkImage(out)
            if (inPlace) from.delete()
            log(tr("product: ext4 -> EROFS (${s.entries} wpisow, ${s.bytes / (1 shl 20)} MB danych; obraz ${srcLen / (1 shl 20)} -> ${out.length() / (1 shl 20)} MB; " +
                    "${(System.currentTimeMillis() - t0) / 1000} s) - kazdy wpis zgodny ze zrodlem (tryb, wlasciciel, etykieta SELinux, dane CRC32); fstab bazy montuje /product jako ${types.joinToString()}",
                "product: ext4 -> EROFS (${s.entries} entries, ${s.bytes / (1 shl 20)} MB of data; image ${srcLen / (1 shl 20)} -> ${out.length() / (1 shl 20)} MB; " +
                    "${(System.currentTimeMillis() - t0) / 1000} s) - every entry matches the source (mode, owner, SELinux label, data CRC32); the base fstab mounts /product as ${types.joinToString()}",
                "product: ext4 -> EROFS (${s.entries} записей, ${s.bytes / (1 shl 20)} МБ данных; образ ${srcLen / (1 shl 20)} -> ${out.length() / (1 shl 20)} МБ; " +
                    "${(System.currentTimeMillis() - t0) / 1000} с) - каждая запись совпадает с исходной (режим, владелец, метка SELinux, CRC32 данных); fstab базы монтирует /product как ${types.joinToString()}"))
            out
        } catch (e: Exception) {
            out.delete()
            if (inPlace) from.renameTo(out)   // poprawiony ext4 wraca pod nazwe product.img
            log(tr("product: ext4 -> EROFS nie wyszlo (${e.message}) - zostaje ext4 dawcy", "product: ext4 -> EROFS failed (${e.message}) - donor ext4 kept", "product: ошибка ext4 -> EROFS (${e.message}) - оставлен ext4 донора"))
            null
        }
    }

    /**
     * product/priv-app/FrankenFlasher_<crc32 APK> (APK + lib/arm64) i privapp-permissions z REBOOT, RECOVERY, WRITE_SECURE_SETTINGS
     * i BATTERY_STATS (PowerInsight: zuzycie aplikacji i stan zdrowia baterii). Plik musi wymieniac kazde uprawnienie
     * uprzywilejowane z manifestu: przy ro.control_privapp_permissions=enforce (ColorOS) brak wpisu = system_server pada
     * przy starcie. etc/sysconfig zawsze (miks stock tez): bez ograniczen oszczedzania baterii (usluga PowerInsight i start
     * uslugi pierwszoplanowej z tla), niezatrzymana od pierwszego startu (zdarzenia startu systemu), ukryte API.
     * [dt2w] (dawca AOSP, panel Oplusa, reguly SELinux w polityce): "Dotknij dwukrotnie, by wybudzic" -
     * etc/franken.prop z dt2w=1 (aplikacja wlacza gest w panelu wedlug przelacznika, Dt2w.kt), usr/keylayout/touchpanel.kl
     * (KEY_F4 -> F4 z flaga WAKE; /product/usr jest przeszukiwane pierwsze) i etc/sysconfig: bez ograniczen oszczedzania
     * baterii (zadanie po zmianie przelacznika nie czeka) i niezatrzymana od pierwszego startu (zdarzenia startu systemu).
     */
    /**
     * Nakladka frameworka (RRO, budowana w CI z app/src/frankenOverlay) z assets aplikacji - dla dawcy AOSP.
     * Null (z wpisem w logu), gdy APK jej nie ma.
     */
    private fun frameworkOverlay(apk: File): ByteArray? {
        val b = try {
            java.util.zip.ZipFile(apk).use { z -> z.getEntry(OVERLAY_ASSET)?.let { e -> z.getInputStream(e).use { it.readBytes() } } }
        } catch (_: Exception) { null }
        if (b == null) log(tr("nakladka frameworka: brak $OVERLAY_ASSET w Franken Flasherze - pomijam",
            "framework overlay: no $OVERLAY_ASSET in Franken Flasher - skipping",
            "наложение фреймворка: нет $OVERLAY_ASSET во Franken Flasher - пропускаю"))
        return b
    }

    /**
     * [overlay] - nakladka frameworka do product/overlay (z [frameworkOverlay]), null = bez niej.
     * [torchFix] - skrypt init [TORCH_RC] w product/etc/init (dawca AOSP): latarka dostepna od razu po starcie.
     * [luxKeepalive] - lux_keepalive=1 w etc/franken.prop: aplikacja co 1,5 s wymusza nowy odczyt czujnika swiatla
     * (LuxKeepalive.kt; czujnik z pliku displayconfig daje pod AOSP odczyt tylko przy wlaczeniu).
     */
    /**
     * Dodatkowe aplikacje uzytkownika do product/app (aplikacje systemowe bez uprawnien uprzywilejowanych): kazda w katalogu
     * z suma kontrolna w nazwie (pamiec podreczna PackageManagera, jak przy Franken Flasherze), biblioteki arm64 rozpakowane
     * do lib/arm64 (aplikacje systemowe nie rozpakowuja ich przy instalacji). Aktualizacje instaluja sie normalnie (ten sam
     * podpis), odinstalowanie zostawia wersje z obrazu (mozna ja wylaczyc).
     */
    private fun addExtraApps(productImg: File, apks: List<Pair<File, String>>, out: File): File? {
        step(tr("Dodatkowe aplikacje", "Extra apps", "Дополнительные приложения"))
        // APK i biblioteki trafiaja do obrazu z plikow na dysku dopiero przy zapisie (commit), kawalkami - wczesniej wszystkie
        // naraz w pamieci: 4 aplikacje (CoolApk 140 MB, KonaBess 82 MB, Nagram...) = brak pamieci i zamkniecie aplikacji (2026-12-13)
        val libDir = File(work, "extra_libs").apply { deleteRecursively(); mkdirs() }
        return try {
            if (productImg.canonicalPath != out.canonicalPath) copyImage(productImg, out)
            val done = ArrayList<String>()
            var total = 0L
            ErofsPatcher(out).use { p ->
                fun firstFile(dir: String, depth: Int = 2): String? {
                    val l = p.list(dir) ?: return null
                    l.firstOrNull { it.type == 1 }?.let { return "$dir/${it.name}" }
                    if (depth > 0) for (d in l.filter { it.type == 2 }) firstFile("$dir/${d.name}", depth - 1)?.let { return it }
                    return null
                }
                val dirTpl = p.templateOf("app") ?: p.templateOf("priv-app") ?: p.templateOf("etc") ?: p.attrsOf(p.rootNid)
                val apkTpl = (firstFile("app") ?: firstFile("priv-app") ?: firstFile("etc"))?.let { p.templateOf(it) }
                    ?: ErofsPatcher.NewFile(0x81A4, dirTpl.uid, dirTpl.gid, dirTpl.xattrs, ByteArray(0))
                val libTpl = ErofsPatcher.NewFile(0x81ED, apkTpl.uid, apkTpl.gid, apkTpl.xattrs, ByteArray(0))
                if (!p.exists("app")) p.mkdir("app", dirTpl)
                for ((apk, pkg) in apks) {
                    val crc = java.util.zip.CRC32().also { c ->
                        apk.inputStream().use { i -> val b = ByteArray(1 shl 20); while (true) { val k = i.read(b); if (k < 0) break; c.update(b, 0, k) } }
                    }.value
                    val safe = pkg.replace(Regex("[^A-Za-z0-9_.]"), "_")
                    p.list("app")?.filter { it.name.startsWith("FrankenExtra_${safe}_") }?.forEach { p.delete("app/${it.name}") }
                    val base = "app/FrankenExtra_${safe}_" + String.format(java.util.Locale.ROOT, "%08x", crc)
                    val libs = LinkedHashMap<String, File>()
                    val abis = HashSet<String>()
                    java.util.zip.ZipFile(apk).use { z ->
                        z.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("lib/") && it.name.endsWith(".so") }.forEach { e ->
                            val abi = e.name.removePrefix("lib/").substringBefore('/')
                            abis += abi
                            if (abi == "arm64-v8a") {
                                val n = e.name.substringAfterLast('/')
                                val f = File(libDir, "$safe/$n").apply { parentFile?.mkdirs() }
                                z.getInputStream(e).use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                                libs[n] = f
                            }
                        }
                    }
                    p.mkdir(base, dirTpl)
                    p.putFile("$base/base.apk", apk, apkTpl)
                    if (libs.isNotEmpty()) {
                        p.mkdir("$base/lib", dirTpl); p.mkdir("$base/lib/arm64", dirTpl)
                        for ((n, f) in libs) p.putFile("$base/lib/arm64/$n", f, libTpl)
                    }
                    total += apk.length() + libs.values.sumOf { it.length() }
                    done += pkg + (if (libs.isNotEmpty()) " (+${libs.size} lib)" else "") +
                        (if (abis.isNotEmpty() && "arm64-v8a" !in abis) tr(" - UWAGA: brak bibliotek arm64 (${abis.joinToString()}), moze nie dzialac",
                            " - WARNING: no arm64 libraries (${abis.joinToString()}), may not work", " - ВНИМАНИЕ: нет библиотек arm64 (${abis.joinToString()})") else "")
                }
                p.commit()
            }
            checkImage(out)
            log(tr("dodatkowe aplikacje: product/app - ${done.size} (${total / (1 shl 20) + 1} MB): ${done.joinToString()}; " +
                    "aplikacje systemowe - aktualizacja tym samym podpisem dziala normalnie, odinstalowanie zostawia wersje z obrazu",
                "extra apps: product/app - ${done.size} (${total / (1 shl 20) + 1} MB): ${done.joinToString()}; " +
                    "system apps - updates signed with the same key install normally, uninstalling leaves the image version",
                "дополнительные приложения: product/app - ${done.size} (${total / (1 shl 20) + 1} МБ): ${done.joinToString()}; " +
                    "системные приложения - обновления с той же подписью ставятся обычно, удаление оставляет версию из образа"))
            out
        } catch (e: Exception) {
            log(tr("dodatkowe aplikacje: blad (${e.message}) - pominiete", "extra apps: error (${e.message}) - skipped",
                "дополнительные приложения: ошибка (${e.message}) - пропущены"))
            null
        } catch (e: OutOfMemoryError) {
            log(tr("dodatkowe aplikacje: za malo pamieci - pominiete (usun najwieksze APK z FrankenFlasher/apps)", "extra apps: out of memory - skipped (remove the largest APKs from FrankenFlasher/apps)",
                "дополнительные приложения: не хватает памяти - пропущены (удалите самые большие APK из FrankenFlasher/apps)"))
            null
        } finally { libDir.deleteRecursively() }
    }

    private fun embedApp(productImg: File, apk: File, out: File, dt2w: Boolean = false, overlay: ByteArray? = null,
                         torchFix: Boolean = false, luxKeepalive: Boolean = false, aodLight: Boolean = false, perf: Boolean = false,
                         perfHal: List<String> = emptyList()): File? {
        step(tr("Franken Flasher -> aplikacja systemowa", "Franken Flasher -> system app", "Franken Flasher -> системное приложение"))
        val pkg = "pl.luki.frankenflasher"
        // Plik konfiguracji nakladek w product: wtedy liczy sie tylko to, co w nim wpisane - dopisujemy swoja
        val ovConfig = if (overlay == null) null else try {
            if (ErofsPatcher(productImg, readOnly = true).use { it.exists(OVERLAY_CONFIG) }) String(tools.cat(productImg, OVERLAY_CONFIG)) else null
        } catch (_: Exception) { null }
        val libs = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipFile(apk).use { z ->
            z.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("lib/arm64-v8a/") && it.name.endsWith(".so") }
                .forEach { e -> libs[e.name.substringAfterLast('/')] = z.getInputStream(e).use { it.readBytes() } }
        }
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="$pkg">
        <permission name="android.permission.REBOOT"/>
        <permission name="android.permission.RECOVERY"/>
        <permission name="android.permission.WRITE_SECURE_SETTINGS"/>
        <permission name="android.permission.BATTERY_STATS"/>
        <permission name="android.permission.CHANGE_COMPONENT_ENABLED_STATE"/>
        <permission name="android.permission.DUMP"/>
        <permission name="android.permission.FORCE_STOP_PACKAGES"/>
        <permission name="android.permission.GET_APP_OPS_STATS"/>
        <permission name="android.permission.MEDIA_CONTENT_CONTROL"/>
        <permission name="android.permission.PACKAGE_USAGE_STATS"/>
        <permission name="android.permission.REAL_GET_TASKS"/>
    </privapp-permissions>
</permissions>
"""
        if (productImg.canonicalPath != out.canonicalPath) copyImage(productImg, out)
        ErofsPatcher(out).use { p ->
            // wzory atrybutow (etykiety SELinux) z istniejacych wpisow product
            fun firstFile(dir: String, depth: Int = 2): String? {
                val l = p.list(dir) ?: return null
                l.firstOrNull { it.type == 1 }?.let { return "$dir/${it.name}" }
                if (depth > 0) for (d in l.filter { it.type == 2 }) firstFile("$dir/${d.name}", depth - 1)?.let { return it }
                return null
            }
            val dirTpl = p.templateOf("priv-app") ?: p.templateOf("app") ?: p.templateOf("etc") ?: p.attrsOf(p.rootNid)
            val apkTpl = (firstFile("priv-app") ?: firstFile("app") ?: firstFile("etc"))?.let { p.templateOf(it) }
                ?: ErofsPatcher.NewFile(0x81A4, dirTpl.uid, dirTpl.gid, dirTpl.xattrs, ByteArray(0))
            fun ensureDir(path: String) {
                if (path.isEmpty() || p.exists(path)) return
                ensureDir(path.substringBeforeLast('/', ""))
                p.mkdir(path, dirTpl)
            }
            // Katalog z suma kontrolna APK: PackageManager trzyma wynik analizy aplikacji systemowych w
            // /data/system/package_cache pod nazwa katalogu i uznaje go za aktualny, gdy plik jest starszy od wpisu (EROFS:
            // staly czas 2009) i nie zmienil sie odcisk partycji (nowy miks z tym samym dawca/baza - ten sam). Pod stala nazwa
            // system widzial wiec manifest pierwszej wbudowanej wersji: RMX8899 2026-12-02 - w product kod 2.8.7, a
            // PackageManager podawal 2.7.9 (z pierwszego miksu PenguinOS). Nowa zawartosc = nowa nazwa = nowa analiza.
            val apkBytes = apk.readBytes()
            val crc = java.util.zip.CRC32().apply { update(apkBytes) }.value
            p.list("priv-app")?.filter { it.name.startsWith("FrankenFlasher") }?.forEach { p.delete("priv-app/${it.name}") }
            val base = "priv-app/FrankenFlasher_" + String.format(java.util.Locale.ROOT, "%08x", crc)
            ensureDir("$base/lib/arm64")
            p.putFile("$base/FrankenFlasher.apk", apkBytes, apkTpl)
            // Narzedzia erofs (libmkfs_erofs.so itd.) sa uruchamiane jako programy - musza miec prawo wykonania (0755),
            // inaczej wbudowana aplikacja dostaje "error=13, Permission denied".
            val libTpl = ErofsPatcher.NewFile(0x81ED, apkTpl.uid, apkTpl.gid, apkTpl.xattrs, ByteArray(0))
            for ((n, b) in libs) p.putFile("$base/lib/arm64/$n", b, libTpl)
            ensureDir("etc/permissions")
            val xmlTpl = firstFile("etc/permissions", 0)?.let { p.templateOf(it) } ?: apkTpl
            p.putFile("etc/permissions/privapp-permissions-$pkg.xml", xml.toByteArray(), xmlTpl)
            if (dt2w || luxKeepalive || aodLight || perf) {
                p.putFile("etc/franken.prop", ("# Franken: ustawienia miksu dla wbudowanego Franken Flashera\n" +
                    "# dt2w=1 - \"Dotknij dwukrotnie, by wybudzic\": aplikacja wlacza gest w panelu dotyku (IOplusTouch) wedlug przelacznika\n" +
                    "# lux_keepalive=1 - automatyczna jasnosc: aplikacja co 1,5 s wymusza nowy odczyt czujnika swiatla (LuxKeepalive)\n" +
                    "# aod_light=1 - jasnosc AOD panelu: aplikacja wedlug czujnika lux_aod ustawia $AOD_PROP (AodLight), init zapisuje panel\n" +
                    "dt2w=${if (dt2w) 1 else 0}\n" +
                    "lux_keepalive=${if (luxKeepalive) 1 else 0}\n" +
                    "# perf=1 - ekrany Wydajnosc: optymalizacja aplikacji, limity CPU/GPU, aplikacje w tle ($PERF_RC_PATH)\n" +
                    "aod_light=${if (aodLight) 1 else 0}\n" +
                    "perf=${if (perf) 1 else 0}\n" +
                    "# perf_dex=1 - kompilacja aplikacji przez osobna usluge jako uid shell ($PERF_DEX_PROP)\n" +
                    "perf_dex=${if (perf) 1 else 0}\n" +
                    "# apps=1 - odinstalowanie aplikacji (takze systemowych) dla uzytkownika i przywracanie, jak adb ($PERF_DEX_PROP)\n" +
                    "apps=${if (perf) 1 else 0}\n").toByteArray(), xmlTpl)
            }
            // zawsze (takze miks stock): usluga PowerInsight dziala caly czas
            ensureDir("etc/sysconfig")
            p.putFile("etc/sysconfig/franken-flasher.xml", ("""<?xml version="1.0" encoding="utf-8"?>
<!-- Franken: Franken Flasher bez ograniczen oszczedzania baterii (usluga PowerInsight zbiera statystyki baterii caly
     czas, przelacznik "Dotknij dwukrotnie" przez JobScheduler, podtrzymanie czujnika swiatla), dostaje zdarzenia startu
     systemu bez wczesniejszego otwierania i moze uzyc ukrytego API (android.os.ServiceManager - usluga dotyku Oplusa,
     PowerProfile - pojemnosc baterii) -->
<config>
    <allow-in-power-save package="$pkg" />
    <initial-package-state package="$pkg" stopped="false" />
    <hidden-api-whitelisted-app package="$pkg" />
</config>
""").toByteArray(), xmlTpl)
            if (dt2w) {
                ensureDir("usr/keylayout")
                p.putFile("usr/keylayout/touchpanel.kl", DT2W_KL.toByteArray(), xmlTpl)
            }
            if (overlay != null) {
                ensureDir("overlay")
                val ovTpl = firstFile("overlay", 0)?.let { p.templateOf(it) } ?: apkTpl
                p.putFile(OVERLAY_PATH, overlay, ovTpl)
                if (ovConfig != null && !ovConfig.contains("\"$OVERLAY_PKG\"")) {
                    val entry = "    <overlay package=\"$OVERLAY_PKG\" enabled=\"true\" mutable=\"false\" />\n"
                    val i = ovConfig.lastIndexOf("</config>")
                    if (i >= 0) p.putFile(OVERLAY_CONFIG, (ovConfig.substring(0, i) + entry + ovConfig.substring(i)).toByteArray(),
                        p.templateOf(OVERLAY_CONFIG) ?: xmlTpl)
                }
            }
            if (torchFix) {
                ensureDir("etc/init")
                p.putFile(TORCH_RC_PATH, TORCH_RC.toByteArray(), firstFile("etc/init", 0)?.let { p.templateOf(it) } ?: xmlTpl)
            }
            if (aodLight) {
                ensureDir("etc/init")
                p.putFile(AOD_RC_PATH, AOD_RC.toByteArray(), firstFile("etc/init", 0)?.let { p.templateOf(it) } ?: xmlTpl)
            }
            if (perf) {
                ensureDir("etc/init")
                ensureDir("etc/franken")
                p.putFile(PERF_RC_PATH, perfRc(perfHal).toByteArray(), firstFile("etc/init", 0)?.let { p.templateOf(it) } ?: xmlTpl)
                p.putFile(PERF_SH_PATH, PERF_SH.toByteArray(), xmlTpl)
            }
            p.commit()
        }
        if (overlay != null) log(tr("nakladka frameworka: product/$OVERLAY_PATH (${overlay.size / 1024 + 1} KB) - suwak jasnosci przy automatycznej " +
                "jasnosci przesuwa krzywa zamiast ja splaszczac (config_autoBrightnessAdjustmentMaxGamma 300%, jak AOSP); " +
                "AOD od pierwszej chwili z jasnoscia panelu (config_screenBrightnessDoze 14 = ok. 10 nitow zamiast 1 = 0,65 nita przez pierwsze 4 s); " +
                "krzywa automatycznej jasnosci Frankena tez w config_autoBrightnessLevels/DisplayValuesNits (system bez flagi auto_brightness_modes nie czyta jej z displayconfig)" +
                (if (ovConfig != null) "; wpis w product/$OVERLAY_CONFIG" else ""),
            "framework overlay: product/$OVERLAY_PATH (${overlay.size / 1024 + 1} KB) - the brightness slider with auto brightness " +
                "shifts the curve instead of flattening it (config_autoBrightnessAdjustmentMaxGamma 300%, as in AOSP); " +
                "AOD matches the panel from the first moment (config_screenBrightnessDoze 14 = about 10 nits instead of 1 = 0.65 nits for the first 4 s); " +
                "the Franken auto-brightness curve also in config_autoBrightnessLevels/DisplayValuesNits (without the auto_brightness_modes flag the system does not read it from displayconfig)" +
                (if (ovConfig != null) "; entry in product/$OVERLAY_CONFIG" else ""),
            "наложение фреймворка: product/$OVERLAY_PATH (${overlay.size / 1024 + 1} КБ) - ползунок яркости при автояркости " +
                "сдвигает кривую, а не выравнивает её (config_autoBrightnessAdjustmentMaxGamma 300%, как в AOSP); " +
                "AOD с первой секунды с яркостью панели (config_screenBrightnessDoze 14 = около 10 нит вместо 1 = 0,65 нит первые 4 с); " +
                "кривая автояркости Franken также в config_autoBrightnessLevels/DisplayValuesNits (без флага auto_brightness_modes система не читает её из displayconfig)" +
                (if (ovConfig != null) "; запись в product/$OVERLAY_CONFIG" else "")))
        if (luxKeepalive) log(tr("automatyczna jasnosc: etc/franken.prop lux_keepalive=1 - wbudowany Franken Flasher (usluga pierwszoplanowa) przy wlaczonym ekranie " +
                "co 1,5 s wymusza nowy odczyt $LIGHT_SENSOR_TYPE (pod AOSP czujnik mierzy tylko przy wlaczeniu, wiec jasnosc stala w miejscu)",
            "auto brightness: etc/franken.prop lux_keepalive=1 - the embedded Franken Flasher (foreground service) forces a new $LIGHT_SENSOR_TYPE reading " +
                "every 1.5 s while the screen is on (under AOSP the sensor only measures when enabled, so brightness stayed put)",
            "автояркость: etc/franken.prop lux_keepalive=1 - встроенный Franken Flasher (служба переднего плана) при включённом экране каждые 1,5 с " +
                "запрашивает новое значение $LIGHT_SENSOR_TYPE (под AOSP датчик измеряет только при включении, яркость стояла на месте)"))
        if (perf) log(tr("Wydajnosc: product/$PERF_RC_PATH, $PERF_SH_PATH i etc/franken.prop perf=1 - w Franken Flasherze ekrany optymalizacji aplikacji, " +
                "limitow CPU/GPU, aplikacji w tle (autostart, aktywnosc w tle, zamrazanie) i odinstalowania aplikacji (takze systemowych, z przywracaniem); bez roota - polecenia wykonuje init",
            "Performance: product/$PERF_RC_PATH, $PERF_SH_PATH and etc/franken.prop perf=1 - Franken Flasher screens for app optimisation, " +
                "CPU/GPU limits, background apps (autostart, background activity, freezing) and uninstalling apps (system ones too, with restore); no root - init runs the commands",
            "Производительность: product/$PERF_RC_PATH, $PERF_SH_PATH и etc/franken.prop perf=1 - экраны Franken Flasher для оптимизации приложений, " +
                "лимитов CPU/GPU, фоновых приложений (автозапуск, фон, заморозка) и удаления приложений (и системных, с восстановлением); без root - команды выполняет init"))
        if (aodLight) log(tr("jasnosc AOD: product/$AOD_RC_PATH i etc/franken.prop aod_light=1 - wbudowany Franken Flasher przy wylaczonym ekranie " +
                "czyta czujnik qti.sensor.lux_aod i ustawia panel na ${AOD_NITS_HIGH.toInt()} nitow (jasno) albo ${AOD_NITS_LOW.toInt()} nitow (ciemno), jak ColorOS; bez tego AOD zawsze ${AOD_NITS_HIGH.toInt()} nitow",
            "AOD brightness: product/$AOD_RC_PATH and etc/franken.prop aod_light=1 - with the screen off the embedded Franken Flasher " +
                "reads qti.sensor.lux_aod and sets the panel to ${AOD_NITS_HIGH.toInt()} nits (bright) or ${AOD_NITS_LOW.toInt()} nits (dark), like ColorOS; without it AOD is always ${AOD_NITS_HIGH.toInt()} nits",
            "яркость AOD: product/$AOD_RC_PATH и etc/franken.prop aod_light=1 - при выключенном экране встроенный Franken Flasher " +
                "читает qti.sensor.lux_aod и ставит панель на ${AOD_NITS_HIGH.toInt()} нит (светло) или ${AOD_NITS_LOW.toInt()} нит (темно), как ColorOS; без этого AOD всегда ${AOD_NITS_HIGH.toInt()} нит"))
        if (torchFix) log(tr("latarka: product/$TORCH_RC_PATH - restart cameraserver 35 s po starcie systemu. SystemUI szuka aparatu z lampa " +
                "tylko raz, zanim HAL aparatu Oplusa zglosi aparaty, i przez 30 s nie ponawia - bez tego kafelek latarki jest szary do pierwszego otwarcia aparatu",
            "torch: product/$TORCH_RC_PATH - cameraserver restart 35 s after boot. SystemUI looks for the flash camera " +
                "only once, before the Oplus camera HAL reports the cameras, and does not retry for 30 s - without it the torch tile stays grey until the camera is opened",
            "фонарик: product/$TORCH_RC_PATH - перезапуск cameraserver через 35 с после загрузки. SystemUI ищет камеру со вспышкой " +
                "только один раз, до того как HAL камеры Oplus сообщит о камерах, и 30 с не повторяет - без этого плитка фонарика серая до первого открытия камеры"))
        log(tr("Franken Flasher wbudowany w product/priv-app (${apk.length() / 1024} KB, bibliotek: ${libs.size}) - restart do recovery/bootloader/fastbootd bez roota; " +
                "PowerInsight (bateria) z BATTERY_STATS - zuzycie aplikacji i kondycja baterii, usluga bez ograniczen oszczedzania (etc/sysconfig/franken-flasher.xml)",
            "Franken Flasher embedded in product/priv-app (${apk.length() / 1024} KB, libraries: ${libs.size}) - reboot to recovery/bootloader/fastbootd without root; " +
                "PowerInsight (battery) with BATTERY_STATS - per-app usage and battery health, service exempt from battery saving (etc/sysconfig/franken-flasher.xml)",
            "Franken Flasher встроен в product/priv-app (${apk.length() / 1024} КБ, библиотек: ${libs.size}) - перезагрузка в recovery/bootloader/fastbootd без root; " +
                "PowerInsight (батарея) с BATTERY_STATS - расход приложений и состояние батареи, служба без ограничений энергосбережения (etc/sysconfig/franken-flasher.xml)"))
        if (dt2w) log(tr("dotknij dwukrotnie: product/usr/keylayout/touchpanel.kl (KEY_F4 -> F4 + WAKE), etc/franken.prop (dt2w=1), etc/sysconfig/franken-flasher.xml - " +
                "wbudowany Franken Flasher wlacza gest w panelu przy starcie i po kazdej zmianie przelacznika w Ustawieniach",
            "double tap to wake: product/usr/keylayout/touchpanel.kl (KEY_F4 -> F4 + WAKE), etc/franken.prop (dt2w=1), etc/sysconfig/franken-flasher.xml - " +
                "the embedded Franken Flasher enables the panel gesture at boot and on every change of the switch in Settings",
            "двойное касание для пробуждения: product/usr/keylayout/touchpanel.kl (KEY_F4 -> F4 + WAKE), etc/franken.prop (dt2w=1), etc/sysconfig/franken-flasher.xml - " +
                "встроенный Franken Flasher включает жест панели при загрузке и при каждом изменении переключателя в Настройках"))
        checkImage(out)
        return out
    }

    // =====================================================================================
    // my_manifest
    // =====================================================================================

    private fun patchMyManifest(baseImg: File, donorImg: File, out: File): File? {
        step("my_manifest")
        val donorProps = HashMap<String, String>()
        catAll(donorImg, "build.prop").values.forEach { b ->
            String(b).lines().forEach { l ->
                val s = l.trim(); val i = s.indexOf('=')
                if (s.isNotEmpty() && !s.startsWith("#") && i > 0) {
                    val k = s.substring(0, i).trim()
                    if (isManifestVersionKey(k)) donorProps[k] = s.substring(i + 1).trim()
                }
            }
        }
        log(tr("my_manifest: klucze wersji z dawcy: ", "my_manifest: version keys from donor: ", "my_manifest: ключи версии от донора: ") + (donorProps.keys.sorted().joinToString().ifEmpty { tr("(brak)", "(none)", "(нет)") }))
        if (donorProps.isEmpty()) return null
        val edits = LinkedHashMap<String, String>()
        catAll(baseImg, "build.prop").forEach { (rel, b) ->
            val lines = String(b).lines().toMutableList()
            if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
            var changed = false
            for (i in lines.indices) {
                val s = lines[i].trim(); val eq = s.indexOf('=')
                if (s.isEmpty() || s.startsWith("#") || eq <= 0) continue
                val k = s.substring(0, eq).trim()
                val dv = donorProps[k] ?: continue
                val v = mergeVersion(k, s.substring(eq + 1).trim(), dv)
                val nl = "$k=$v"
                if (lines[i] != nl) { lines[i] = nl; changed = true }
            }
            if (changed) edits[rel] = lines.joinToString("\n") + "\n"
        }
        if (edits.isEmpty()) { log(tr("my_manifest: bez zmian", "my_manifest: unchanged", "my_manifest: без изменений")); return null }
        copyImage(baseImg, out)
        ErofsPatcher(out).use { p ->
            edits.forEach { (rel, txt) -> p.putFile(rel, txt.toByteArray()) }
            p.commit()
        }
        log(tr("my_manifest: wersja z dawcy w ${edits.keys.joinToString()}", "my_manifest: donor version in ${edits.keys.joinToString()}", "my_manifest: версия донора в ${edits.keys.joinToString()}"))
        checkImage(out)
        return out
    }

    private fun isManifestVersionKey(k: String) = k in MANIFEST_WHOLE || k in MANIFEST_PREFIXED || k == "ro.build.display.full_id"

    /** Dla ro.build.display.id*: prefiks modelu z bazy (do pierwszego '_'), reszta z dawcy - jak MergeAfterFirstUnderscore w FFF. */
    private fun mergeVersion(k: String, baseV: String, donorV: String): String {
        if (k in MANIFEST_WHOLE) return donorV
        val bi = baseV.indexOf('_'); val di = donorV.indexOf('_')
        return if (bi > 0 && di > 0) baseV.substring(0, bi) + donorV.substring(di) else donorV
    }

    // =====================================================================================
    // odm: producent/marka jak u dawcy
    // =====================================================================================

    private fun props(files: Map<String, ByteArray>): Map<String, String> {
        val m = HashMap<String, String>()
        files.values.forEach { b ->
            String(b).lines().forEach { l ->
                val s = l.trim(); val i = s.indexOf('=')
                if (s.isNotEmpty() && !s.startsWith("#") && i > 0) m[s.substring(0, i).trim()] = s.substring(i + 1).trim()
            }
        }
        return m
    }

    private fun patchOdmIdentity(baseImg: File, donorImg: File, out: File): File? {
        step(tr("odm: tozsamosc", "odm: identity", "odm: идентификация устройства"))
        val baseFiles = catAll(baseImg, "build.prop")
        val bp = props(baseFiles); val dp = props(catAll(donorImg, "build.prop"))
        fun pick(m: Map<String, String>, what: String) =
            m["ro.product.odm.$what"] ?: m["ro.product.vendor.$what"] ?: m["ro.product.$what"]
        val dMan = pick(dp, "manufacturer"); val dBrand = pick(dp, "brand")
        val bMan = pick(bp, "manufacturer"); val bBrand = pick(bp, "brand")
        if (dMan == null || dBrand == null) { log(tr("odm: brak manufacturer/brand u dawcy - pomijam", "odm: no manufacturer/brand in donor - skipping", "odm: у донора нет производителя/бренда - пропускаю")); return null }
        if (dMan == bMan && dBrand == bBrand) { log(tr("odm: producent/marka zgodne ($bMan/$bBrand) - bez zmian", "odm: manufacturer/brand match ($bMan/$bBrand) - unchanged", "odm: производитель/бренд совпадают ($bMan/$bBrand) - без изменений")); return null }
        log("odm: manufacturer '$bMan'->'$dMan', brand '$bBrand'->'$dBrand'")
        val edits = LinkedHashMap<String, String>()
        baseFiles.forEach { (rel, b) ->
            val lines = String(b).lines().toMutableList()
            if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
            var changed = false
            for (i in lines.indices) {
                val s = lines[i].trim(); val eq = s.indexOf('=')
                if (s.startsWith("#") || eq <= 0) continue
                val k = s.substring(0, eq).trim()
                val nv = when {
                    k.startsWith("ro.product.") && k.endsWith(".manufacturer") || k == "ro.product.manufacturer" -> dMan
                    k.startsWith("ro.product.") && k.endsWith(".brand") || k == "ro.product.brand" -> dBrand
                    else -> null
                } ?: continue
                if (s.substring(eq + 1).trim() != nv) { lines[i] = "$k=$nv"; changed = true }
            }
            if (changed) edits[rel] = lines.joinToString("\n") + "\n"
        }
        if (edits.isEmpty()) return null
        if (baseImg.canonicalPath != out.canonicalPath) copyImage(baseImg, out)
        ErofsPatcher(out).use { p -> edits.forEach { (rel, txt) -> p.putFile(rel, txt.toByteArray()) }; p.commit() }
        checkImage(out)
        return out
    }

    // =====================================================================================
    // app_v2: <disable pkg="com.android.contacts" .../> -> <enable .../>
    // =====================================================================================

    private fun findFiles(p: ErofsPatcher, name: String): List<String> {
        val out = ArrayList<String>()
        fun walk(path: String, nid: Long, depth: Int) {
            if (depth > 12) return
            for (e in p.readDir(nid)) {
                if (e.name == "." || e.name == "..") continue
                val child = if (path.isEmpty()) e.name else "$path/${e.name}"
                if (e.type == ErofsPatcher.FT_DIR) walk(child, e.nid, depth + 1)
                else if (e.name == name) out += child
            }
        }
        walk("", p.rootNid, 0)
        return out
    }

    private fun unlockAppV2(src: File, out: File): File? {
        step("app_v2: ${src.name}")
        val files = catAll(src, "app_v2.xml")
        if (files.isEmpty()) return null
        val edits = LinkedHashMap<String, String>()
        for ((rel, bytes) in files) {
            val txt = String(bytes)
            var nt = txt
            for (pkg in APP_V2_ENABLE) nt = Regex("""<disable(\s+pkg="${Regex.escape(pkg)}"[^>]*?)/>""").replace(nt, "<enable$1/>")
            if (nt != txt) edits[rel] = nt
        }
        if (edits.isEmpty()) { log(tr("app_v2: ${src.name} - nic do odblokowania", "app_v2: ${src.name} - nothing to unlock", "app_v2: ${src.name} - нечего разблокировать")); return null }
        copyImage(src, out)
        ErofsPatcher(out).use { p -> edits.forEach { (rel, txt) -> p.putFile(rel, txt.toByteArray()) }; p.commit() }
        log(tr("app_v2: ${src.name} - odblokowano pakiety w ${edits.keys.joinToString()}", "app_v2: ${src.name} - packages unlocked in ${edits.keys.joinToString()}", "app_v2: ${src.name} - пакеты разблокированы в ${edits.keys.joinToString()}"))
        checkImage(out)
        return out
    }

    /**
     * Nagrywanie rozmow - te same zmiany co customize.sh modulu "Enable Mms + call recording (lite)":
     *  - my_region etc/extension/com.oplus.app-features.xml: + oplus_dialer_enable (phone, telecom), - no_display_record
     *  - my_product etc/extension/<kraj>/appfeature.country.dynamic_features.xml: - no_display_record,
     *    - incallui.not_support_record, - incallui.support_record_prompt
     *  - my_stock etc/extension/com.oplus.app-features.xml: - bloki hide_call_record_mcc i support_call_record_prompt_mcc
     */
    private fun enableCallRecording(name: String, src: File, out: File): File? {
        step(tr("nagrywanie rozmow: $name", "call recording: $name", "запись звонков: $name"))
        val target = when (name) {
            "my_product" -> "appfeature.country.dynamic_features.xml"
            else -> "com.oplus.app-features.xml"
        }
        val files = catAll(src, target).filterKeys { it.startsWith("etc/extension/") }
        val edits = LinkedHashMap<String, String>()
        for ((rel, bytes) in files) {
            val txt = String(bytes)
            val nt = callRecordingEdit(name, txt)
            if (nt != txt) edits[rel] = nt
        }
        if (edits.isEmpty()) { log(tr("nagrywanie rozmow: $name - bez zmian (brak blokad)", "call recording: $name - unchanged (no blocks)", "запись звонков: $name - без изменений (нет блокировок)")); return null }
        if (src.canonicalPath != out.canonicalPath) copyImage(src, out)
        ErofsPatcher(out).use { p -> edits.forEach { (rel, txt) -> p.putFile(rel, txt.toByteArray()) }; p.commit() }
        log(tr("nagrywanie rozmow: $name - ${edits.keys.joinToString()}", "call recording: $name - ${edits.keys.joinToString()}", "запись звонков: $name - ${edits.keys.joinToString()}"))
        checkImage(out)
        return out
    }

    private fun checkImage(img: File) {
        val rc = tools.check(img)
        if (rc != 0) throw IOException(tr("fsck.erofs ${img.name}: kod $rc - obraz niepoprawny, przerwano", "fsck.erofs ${img.name}: code $rc - invalid image, aborted", "fsck.erofs ${img.name}: код $rc - образ некорректен, прервано"))
        log("fsck ${img.name}: OK")
    }

    // =====================================================================================

    /**
     * Drzewo dawcy: zawartosc z wypakowanego katalogu, zapis przez ErofsPatcher,
     * atrybuty (SELinux, uid/gid, tryb) nowych wpisow - z obrazu bazy.
     */
    class Tree(
        val p: ErofsPatcher, val donorRoot: File,
        val baseP: ErofsPatcher, val baseRoot: File, val label: String,
    ) {
        fun donorFile(rel: String) = File(donorRoot, rel)
        fun baseFile(rel: String) = File(baseRoot, rel)

        fun writeText(rel: String, text: String) = writeBytes(rel, text.toByteArray())

        fun writeBytes(rel: String, data: ByteArray) {
            val f = donorFile(rel)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
            ensureParents(rel)
            if (p.exists(rel)) p.putFile(rel, data)
            else p.putFile(rel, data, baseP.templateOf(rel))
        }

        /** Tworzy brakujace katalogi nadrzedne (atrybuty z bazy). */
        private fun ensureParents(rel: String) {
            val parts = rel.split('/').dropLast(1)
            var cur = ""
            for (part in parts) {
                cur = if (cur.isEmpty()) part else "$cur/$part"
                if (!p.exists(cur)) {
                    val t = baseP.templateOf(cur) ?: throw IOException(tr("$label: brak katalogu $cur w bazie i dawcy", "$label: directory $cur missing in base and donor", "$label: каталог $cur отсутствует в базе и доноре"))
                    p.mkdir(cur, t)
                }
            }
        }

        fun replaceFileFromBase(rel: String) {
            val bf = baseFile(rel)
            val nid = baseP.lookup(rel)
            if (!bf.isFile || nid == null) return
            val data = bf.readBytes()
            donorFile(rel).apply { parentFile?.mkdirs(); writeBytes(data) }
            ensureParents(rel)
            if (p.exists(rel)) p.delete(rel)
            p.putFile(rel, data, baseP.attrsOf(nid))
        }

        fun replaceSubtreeFromBase(rel: String, removeIfMissingInBase: Boolean) {
            val nid = baseP.lookup(rel)
            if (nid == null || !baseP.inode(nid).isDir) {
                if (removeIfMissingInBase && p.exists(rel)) {
                    p.delete(rel); donorFile(rel).deleteRecursively()
                }
                return
            }
            if (baseP.list(rel).isNullOrEmpty()) return // pusty w bazie - dawca zostaje
            ensureParents(rel)
            if (p.exists(rel)) p.delete(rel)
            donorFile(rel).deleteRecursively()
            copyDir(rel, nid)
        }

        private fun copyDir(rel: String, nid: Long) {
            p.mkdir(rel, baseP.attrsOf(nid))
            donorFile(rel).mkdirs()
            for (e in baseP.readDir(nid)) {
                if (e.name == "." || e.name == "..") continue
                val child = "$rel/${e.name}"
                val ino = baseP.inode(e.nid)
                when {
                    ino.isDir -> copyDir(child, e.nid)
                    ino.isLink -> p.putFile(child, baseP.readFlat(ino), baseP.attrsOf(e.nid))
                    ino.isReg -> {
                        val data = baseFile(child).readBytes()
                        donorFile(child).writeBytes(data)
                        p.putFile(child, data, baseP.attrsOf(e.nid))
                    }
                }
            }
        }

        fun mergeNamedElementsFromBase(rel: String, tag: String) {
            val bf = baseFile(rel)
            if (!bf.isFile) return
            val df = donorFile(rel)
            if (!df.isFile) { replaceFileFromBase(rel); return }
            val rx = Regex("<" + Regex.escape(tag) + """\b[^>]*\bname\s*=\s*"([^"]+)"[^>]*/?>""", RegexOption.IGNORE_CASE)
            val have = rx.groups(df.readText()).toHashSet()
            val add = ArrayList<String>()
            rx.eachMatch(bf.readText()) { m -> if (have.add(m.group(1))) add += m.group().trim() }
            if (add.isEmpty()) return
            val lines = df.readLines().toMutableList()
            var idx = lines.indexOfLast { it.trimStart().startsWith("</") }
            if (idx < 0) idx = lines.size
            lines.addAll(idx, add.map { "    $it" })
            writeText(rel, lines.joinToString("\n") + "\n")
        }
    }

    companion object {
        /** secilc telefonu - ten sam program, ktorym init kompiluje polityke przy starcie. */
        const val SECILC = "/system/bin/secilc"
        const val SECILC_TIMEOUT_MIN = 20L
        /** Diagnostyka dlugiego kroku: pierwszy zrzut miejsca w kodzie po 2 min, potem co 2 min. */
        const val DIAG_FIRST_MS = 120_000L
        const val DIAG_EVERY_MS = 120_000L
        const val PUB_CIL = "plat_pub_versioned.cil"
        /** Efekt Dolby DAP (vendor/sony/dolby, DAX3) - jego brak w HAL-u audio = awaria aplikacji Dolby dawcy. */
        const val DOLBY_DAP_UUID = "9d4921da-8225-4f29-aefa-39537a04bcaa"
        /** Deklaracje nazw, ktore moga stac w miejscu typu (i kilka innych, zeby nie dublowac). */
        val CIL_DECL = Regex("""\((?:type|typeattribute|typealias|role|roleattribute|boolean|tunable)\s+([A-Za-z0-9_.]+)[\s)]""")
        val CIL_TYPE = Regex("""\(type\s+([A-Za-z0-9_.]+)\)""")
        val CIL_NAME = Regex("""[A-Za-z_][A-Za-z0-9_.]*""")

        /** Wlasciwosci vendora dawcy AOSP potrzebne jego systemowi, ktorych vendor ColorOS nie ustawia. */
        val DONOR_VENDOR_PROPS = listOf("ro.telephony.default_network")
        /** Bluetooth z vendora dawcy: wszystkie bluetooth.profile.* i klasa urzadzenia. */
        val BT_VENDOR_PROP_PREFIXES = listOf("bluetooth.profile.", "bluetooth.device.class_of_device")
        /** Gdy vendor dawcy ich nie ma: profile telefonu (LineageOS sm8850-common/properties/vendor.prop). */
        val BT_VENDOR_PROP_DEFAULTS = linkedMapOf(
            "bluetooth.profile.a2dp.source.enabled" to "true",
            "bluetooth.profile.avrcp.target.enabled" to "true",
            "bluetooth.profile.hfp.ag.enabled" to "true",
            "bluetooth.profile.gatt.enabled" to "true",
            "bluetooth.profile.bas.client.enabled" to "true",
            "bluetooth.profile.hid.device.enabled" to "true",
            "bluetooth.profile.hid.host.enabled" to "true",
            "bluetooth.profile.map.server.enabled" to "true",
            "bluetooth.profile.opp.enabled" to "true",
            "bluetooth.profile.pan.nap.enabled" to "true",
            "bluetooth.profile.pan.panu.enabled" to "true",
            "bluetooth.profile.pbap.server.enabled" to "true",
        )

        /**
         * Diagnoza startu ([Options.bootDebug]) - do product/etc/build.prop (kontekst init, plik czytany jako ostatni):
         * ro.adb.secure=0 bez autoryzacji klucza; ro.debuggable=1, bo adbd czyta ro.adb.secure tylko w systemie
         * debuggable albo przy stanie weryfikacji "orange"; ro.force.debuggable=1 - init po wczytaniu persist.* z /data
         * jeszcze raz dopisuje adb do trybu USB (dane bez czyszczenia: zapisany tryb bez adb); ro.logd.kernel - dmesg
         * (komunikaty init, odmowy SELinux) w "logcat -b kernel"; bufory 16 MB, zeby nie zginal poczatek startu.
         */
        val BOOT_DEBUG_PROPS = linkedMapOf(
            "ro.adb.secure" to "0",
            "ro.debuggable" to "1",
            "ro.force.debuggable" to "1",
            "ro.logd.kernel" to "true",
            "persist.sys.usb.config" to "adb",
            "persist.logd.size" to "16777216",
        )
        /** Klucze adb komputera w product (symlink /adb_keys w korzeniu systemu AOSP) i ich etykieta z file_contexts. */
        const val ADB_KEYS_PATH = "etc/security/adb_keys"
        const val ADB_KEYS_LINK = "/product/etc/security/adb_keys"
        const val ADB_KEYS_CONTEXT = "u:object_r:adb_keys_file:s0"
        /** Klucz publiczny adb po base64: RSA 2048 w formacie Androida (rozmiar, n0inv, modul, rr, wykladnik). */
        const val ADB_PUBKEY_SIZE = 524

        /** Linia klucza adb (adbkey.pub: "base64 user@host") po sprawdzeniu albo null. */
        fun adbKeyLine(line: String): String? {
            val parts = line.trim().split(WS, limit = 2)
            val b64 = parts[0].takeIf { it.isNotEmpty() } ?: return null
            val raw = try { java.util.Base64.getDecoder().decode(b64) } catch (_: IllegalArgumentException) { return null }
            if (raw.size != ADB_PUBKEY_SIZE) return null
            val who = parts.getOrNull(1)?.trim().orEmpty()
            return if (who.isEmpty()) b64 else "$b64 $who"
        }

        /** Reguly SELinux dla HAL-a bazy ([domain]) pod systemem AOSP; [feature] != null - tylko gdy Franken dodaje te funkcje. */
        class HalRules(val domain: String, val namePl: String, val nameEn: String, val whyPl: String, val whyEn: String,
                       val rules: List<String>, val feature: String? = null)

        const val FEATURE_DT2W = "dt2w"
        const val FEATURE_AOD = "aod"
        const val FEATURE_PERF = "perf"
        const val FEATURE_BATT = "batt"
        val GENFS_SYSFS = Regex("""\(genfscon\s+sysfs\s+"?([^"\s()]+)"?\s+\(\s*\S+\s+\S+\s+([A-Za-z0-9_]+)""")

        /**
         * Ekrany Wydajnosc wbudowanego Franken Flashera (pakiet perf) bez roota: aplikacja ustawia wlasciwosci vendor.franken.*,
         * init zapisuje limity CPU/GPU ("kapply") albo uruchamia [PERF_SH] jako uid system w domenie shell ("perf_req": id|polecenie|pakiet|arg,
         * wynik w perf_res: id|kod|ostatnia linia). Polecenia i argumenty sprawdzane w skrypcie (bez dowolnych komend).
         */
        const val PERF_REQ_PROP = "vendor.franken.perf_req"
        /** Kompilacja ART: usluga ART przyjmuje polecenia tylko od uid shell albo root - osobna usluga init jako shell. */
        const val PERF_DEX_PROP = "vendor.franken.dex_req"
        const val PERF_RC_PATH = "etc/init/franken-perf.rc"
        const val PERF_SH_PATH = "etc/franken/franken-perf.sh"
        const val PERF_POLICIES = 8
        /**
         * Domyslne minimum CPU perf HAL Qualcomma. Skrypt vendora init.kernel.post_boot-<soc>.sh przy starcie ustawia minimum
         * (SM8845 alor: rdzenie 0-5 556 MHz, 6-7 806 MHz) i zapisuje je do [PERFD_FILE]. perf HAL czyta ten plik raz, przy starcie
         * uslugi, i po kazdej blokadzie obnizajacej minimum przywraca te wartosci zapisem do scaling_min_freq - minimum z Frankena
         * wracalo do 556 MHz (RMX8899 2026-12-13: watek PERFLOCKSD z vendor.qti.hardware.perf2-hal-service, 556800, co kilka s).
         * Aplikacja ustawia [PERFD_PROP] na "cpu:kHz ..." (pierwszy rdzen klastra = numer policy), init zapisuje plik
         * i przeladowuje perf HAL (zmiana wlasciwosci = raz po starcie i przy zmianie minimum).
         */
        const val PERFD_PROP = "vendor.franken.perfd"
        const val PERFD_FILE = "/data/vendor/perfd/default_scaling_min_freq"
        /** Uslugi perf HAL, gdy nie da sie ich odczytac z vendora bazy (restart nieistniejacej uslugi init tylko loguje). */
        val PERF_HAL_FALLBACK = listOf("perf2-hal-1-0", "vendor.perf-hal-2-3", "perf-hal-2-3", "vendor.perf-hal-2-2", "perf-hal-2-2")
        /** Sciezki genfscon z wezlami baterii czytanymi przez PowerInsight -> Bateria. */
        val BATT_GENFS = listOf("oplus_chg", "power_supply", "mms_gauge", "battery", "thermal", "devicetree", "/firmware")
        val PERF_SH = """#!/system/bin/sh
# Franken: polecenia ekranow Wydajnosc wbudowanego Franken Flashera (uruchamia init jako shell, $PERF_RC_PATH)
# zadanie: $PERF_REQ_PROP = <id>|<polecenie>|<pakiet>|<argument>; wynik: vendor.franken.perf_res = <id>|<kod>|<komunikat>
# argument: wlasciwosc z zadaniem (franken_dex jako uid shell: $PERF_DEX_PROP), domyslnie $PERF_REQ_PROP (uid system)
req=${'$'}(getprop ${'$'}{1:-$PERF_REQ_PROP})
# mksh traktuje "|" we wzorcu ${'$'}{x%%|*} jako alternatywe - podzial przez IFS (bez here-doc: nie potrzeba pliku tymczasowego)
set -f; oifs=${'$'}IFS; IFS='|'; set -- ${'$'}req; IFS=${'$'}oifs; set +f
id=${'$'}1; cmd=${'$'}2; pkg=${'$'}3; arg=${'$'}4
# komunikat: pierwsza linia z bledem (nie ostatnia linia stosu wyjatku), inaczej ostatnia; wartosc wlasciwosci max 91 znakow
res() {
    m=${'$'}(echo "${'$'}2" | grep -v "Exception occurred" | grep -m 1 -iE "exception|error|denied|not allowed")
    [ -n "${'$'}m" ] || m=${'$'}(echo "${'$'}2" | tail -n 1)
    setprop vendor.franken.perf_res "${'$'}id|${'$'}1|${'$'}(echo "${'$'}m" | tr -d '|' | cut -c1-72)"; exit 0
}
case "${'$'}pkg" in ""|*[!A-Za-z0-9_.]*) res 2 "zly pakiet" ;; esac
case "${'$'}cmd" in
    dexopt)
        case "${'$'}arg" in speed-profile|speed|verify) ;; *) res 2 "zly tryb" ;; esac
        out=${'$'}(cmd package compile -m "${'$'}arg" -f "${'$'}pkg" 2>&1); rc=${'$'}?
        echo "${'$'}out" | grep -q "Success" && rc=0
        res ${'$'}rc "${'$'}out" ;;
    bg)
        case "${'$'}arg" in ignore) b=restricted ;; allow) b=active ;; *) res 2 "zly tryb" ;; esac
        out=${'$'}(cmd appops set --user 0 "${'$'}pkg" RUN_ANY_IN_BACKGROUND "${'$'}arg" 2>&1); rc=${'$'}?
        am set-standby-bucket "${'$'}pkg" "${'$'}b" >/dev/null 2>&1
        res ${'$'}rc "${'$'}{out:-OK}" ;;
    uninstall)
        # tylko dla uzytkownika 0, jak adb/UAD (pm uninstall -k --user 0): aplikacja systemowa zostaje w obrazie i wraca przez restore
        out=${'$'}(pm uninstall -k --user 0 "${'$'}pkg" 2>&1); rc=1
        echo "${'$'}out" | grep -q "^Success" && rc=0
        res ${'$'}rc "${'$'}out" ;;
    restore)
        out=${'$'}(cmd package install-existing --user 0 "${'$'}pkg" 2>&1); rc=1
        echo "${'$'}out" | grep -qi "installed for user" && rc=0
        res ${'$'}rc "${'$'}out" ;;
    *) res 2 "zle polecenie" ;;
esac
"""
        fun perfRc(perfHal: List<String>): String = buildString {
            append("# Franken: ekrany Wydajnosc wbudowanego Franken Flashera (bez roota)\n")
            append("service franken_perf /system/bin/sh /product/$PERF_SH_PATH\n")
            // uid system: ColorOS ("monitorowanie uprawnien") odrzuca cmd appops set od uid shell; domena SELinux nadal shell
            append("    user system\n    group system\n    seclabel u:r:shell:s0\n    disabled\n    oneshot\n\n")
            append("on property:$PERF_REQ_PROP=*\n    start franken_perf\n\n")
            // ART (cmd package compile) odrzuca uid system: "ART service shell commands need root or shell"
            append("service franken_dex /system/bin/sh /product/$PERF_SH_PATH $PERF_DEX_PROP\n")
            append("    user shell\n    group shell\n    seclabel u:r:shell:s0\n    disabled\n    oneshot\n\n")
            append("on property:$PERF_DEX_PROP=*\n    start franken_dex\n\n")
            append("# limity CPU/GPU: aplikacja ustawia wartosci, potem vendor.franken.kapply (brak wartosci = bez zmian)\n")
            append("on property:vendor.franken.kapply=*\n")
            for (i in 0 until PERF_POLICIES) {
                val d = "/sys/devices/system/cpu/cpufreq/policy$i"
                append("    write $d/scaling_max_freq \${vendor.franken.p${i}_max}\n")
                append("    write $d/scaling_min_freq \${vendor.franken.p${i}_min}\n")
                append("    write $d/scaling_max_freq \${vendor.franken.p${i}_max}\n")
                append("    write $d/scaling_governor \${vendor.franken.p${i}_gov}\n")
            }
            append("    write /sys/class/kgsl/kgsl-3d0/max_clock_mhz \${vendor.franken.gpu_max}\n")
            append("    write /sys/class/kgsl/kgsl-3d0/min_clock_mhz \${vendor.franken.gpu_min}\n")
            append("    write /sys/class/kgsl/kgsl-3d0/max_clock_mhz \${vendor.franken.gpu_max}\n")
            append("\n# domyslne minimum CPU perf HAL Qualcomma (przywraca je po blokadach obnizajacych minimum - bez tego wraca np. 556 MHz\n")
            append("# ze skryptu vendora init.kernel.post_boot): aplikacja ustawia $PERFD_PROP na \"cpu:kHz ...\", perf HAL czyta plik przy starcie\n")
            append("on property:$PERFD_PROP=*\n")
            append("    write $PERFD_FILE \${$PERFD_PROP}\n")
            for (svc in perfHal.ifEmpty { PERF_HAL_FALLBACK }) append("    restart $svc\n")
        }

        /**
         * Jasnosc AOD panelu Oplusa pod systemem AOSP. W AOD (LP1) panel swieci wlasna jasnoscia: aod_light_mode 0 = 50 nitow,
         * 1 = 10 nitow; kernel pomija wtedy jasnosc od systemu ("aod state is true, filter backlight"). ColorOS i Evolution X
         * na Ace 6T (sterownik czujnikow) przelaczaja tryb wedlug czujnika qti.sensor.lux_aod (0 = ciemno, 1 = jasno); w miksie
         * vendor jest z ColorOS i nikt tego nie robil - AOD zawsze 50 nitow (RMX8899 2026-12-06). Teraz: wbudowany Franken
         * Flasher czyta lux_aod przy wylaczonym ekranie i ustawia [AOD_PROP], init zapisuje go do [AOD_NODE]. Pierwsze 4 s AOD
         * (ekran jeszcze ON) ustawia SystemUI z tego samego czujnika - tabela dozeBrightnessSensorValueToBrightness w displayconfig.
         */
        const val AOD_PROP = "vendor.franken.aod_light"
        const val AOD_NODE = "/sys/kernel/oplus_display/aod_light_mode_set"
        const val AOD_RC_PATH = "etc/init/franken-aod.rc"
        const val AOD_NITS_LOW = 10f
        const val AOD_NITS_HIGH = 50f
        val AOD_RC = """# Franken: jasnosc AOD panelu Oplusa - tryb ustawia wbudowany Franken Flasher wedlug czujnika lux_aod
# 0 = 50 nitow (jasno), 1 = 10 nitow (ciemno)
on property:$AOD_PROP=0
    write $AOD_NODE 0

on property:$AOD_PROP=1
    write $AOD_NODE 1
"""

        /**
         * Reguly SELinux dla HAL-i vendora/odm bazy pod systemem AOSP: reguly CIL dopisywane do vendor_sepolicy.cil
         * (tylko gdy domena i wszystkie typy istnieja i cala polityka sie z nimi kompiluje).
         * hal_fingerprint_oppo (odcisk palca Oplusa): HAL przy starcie ustawia persist.vendor.fingerprint.*,
         * vendor.fingerprint.cali i oplus.fingerprint.*; pod DerpFestem maja one etykiety system_fingerprint_prop
         * (system_ext dawcy) i vendor_default_prop, na ktore vendor ColorOS nie daje mu zgody - "Unable to set
         * property 'persist.vendor.fingerprint.sensor_type' ... SELinux permission check failed" (RMX8899 2026-11-29),
         * odcisk dzialal tylko z domena permissive (modul Magiska). Do tego ioctl 0x6200 na wlasnym gniezdzie.
         * hal_oplus_touch_aidl_default (usluga IOplusTouch panelu dotyku): wbudowany Franken Flasher (domena priv_app)
         * wlacza nia gest "dotknij dwukrotnie, by wybudzic" (Dt2w.kt) - jak binder_call(priv_app, HAL) + find uslugi.
         */
        val BASE_HAL_RULES: List<HalRules> = listOf(
            HalRules("hal_fingerprint_oppo", "odcisk palca", "fingerprint",
                "wlasciwosci persist.vendor.fingerprint.* / oplus.fingerprint.* - bez nich HAL dzialal tylko w trybie permissive",
                "persist.vendor.fingerprint.* / oplus.fingerprint.* properties - without them the HAL only worked in permissive mode", listOf(
                "(allow hal_fingerprint_oppo system_fingerprint_prop (property_service (set)))",
                "(allow hal_fingerprint_oppo system_fingerprint_prop (file (read getattr map open)))",
                "(allow hal_fingerprint_oppo vendor_default_prop (property_service (set)))",
                "(allow hal_fingerprint_oppo vendor_default_prop (file (read getattr map open)))",
                "(allow hal_fingerprint_oppo property_socket (sock_file (write)))",
                "(allow hal_fingerprint_oppo init (unix_stream_socket (connectto)))",
                "(allow hal_fingerprint_oppo self (unix_stream_socket (ioctl)))",
                "(allowx hal_fingerprint_oppo self (ioctl unix_stream_socket (0x6200)))",
            )),
            HalRules("hal_oplus_touch_aidl_default", "dotknij dwukrotnie", "double tap to wake",
                "wbudowany Franken Flasher (aplikacja uprzywilejowana) wlacza gest w panelu przez IOplusTouch",
                "the embedded Franken Flasher (privileged app) enables the panel gesture via IOplusTouch", listOf(
                "(allow $PRIV_APP hal_oplus_touch_aidl_service (service_manager (find)))",
                "(allow $PRIV_APP hal_oplus_touch_aidl_default (binder (call transfer)))",
                "(allow hal_oplus_touch_aidl_default $PRIV_APP (binder (transfer)))",
                "(allow $PRIV_APP hal_oplus_touch_aidl_default (fd (use)))",
            ), feature = FEATURE_DT2W),
        )

        /**
         * W regule: kazda domena aplikacji uprzywilejowanych z seapp_contexts dawcy. Android 17 (DerpFest) ma ich dwie:
         * priv_app (targetSdk 37+) i priv_app_36 (starsze - tu Franken Flasher, targetSdk 35); reguly tylko dla priv_app
         * nic nie dawaly (RMX8899 2026-11-29: proces u:r:priv_app_36, usluga dotyku niewidoczna).
         */
        const val PRIV_APP = "%PRIV_APP%"
        /** priv_app albo priv_app_<sdk> (1-3 cyfry; nie atrybuty wersji vendora jak priv_app_202504). */
        private val PRIV_APP_TYPE = Regex("""priv_app(_\d{1,3})?""")

        /** Czujnik swiatla Oplusa dla automatycznej jasnosci (tcs3720 High_pwm Light, pod ekranem). */
        const val LIGHT_SENSOR_TYPE = "qti.sensor.high_pwm_rgb"

        /** Nakladka frameworka (RRO): plik w assets aplikacji, miejsce w product, pakiet, plik konfiguracji nakladek. */
        const val OVERLAY_ASSET = "assets/franken_overlay.apk"
        const val OVERLAY_PATH = "overlay/FrankenOverlay.apk"
        const val OVERLAY_PKG = "pl.luki.frankenflasher.overlay.android"
        const val OVERLAY_CONFIG = "overlay/config/config.xml"

        /**
         * Latarka po starcie (dawca AOSP): skrypt init w product. SystemUI AOSP 16+ (FlashlightRepositoryImpl) szuka
         * aparatu z lampa raz, przy swoim starcie, i ponawia tylko po zmianie stanu latarki, nie wczesniej niz 30 s po
         * poprzedniej probie. Miks startuje szybciej, niz HAL aparatu Oplusa zglasza aparaty (RMX8899 2026-12-02:
         * SystemUI 12,3 s "state=NotFound", aparaty 13,2 s, w dzienniku SystemUI 4x "Need to wait for 30 seconds"),
         * wiec jedyna zmiana przepada i kafelek zostaje szary, dopoki cos nie otworzy aparatu. Restart cameraserver
         * 35 s po starcie systemu: SystemUI laczy sie od nowa, dostaje stan latarki i znajduje lampe.
         * toybox z init dziala w domenie toolbox (init_daemon_domain w polityce AOSP) - bez nowych regul SELinux.
         */
        const val TORCH_RC_PATH = "etc/init/franken-torch.rc"
        const val TORCH_RC = "# Franken: latarka w szybkich ustawieniach od razu po starcie telefonu.\n" +
            "# SystemUI (AOSP 16+) szuka aparatu z lampa tylko raz, przy swoim starcie - na tym miksie zanim HAL aparatu\n" +
            "# Oplusa zglosi aparaty. Ponawia tylko po zmianie stanu latarki i nie wczesniej niz 30 s po poprzedniej probie,\n" +
            "# wiec kafelek zostaje szary, dopoki cos nie otworzy aparatu. Restart cameraserver 35 s po starcie systemu:\n" +
            "# SystemUI laczy sie od nowa, dostaje stan latarki i znajduje lampe. Gdyby akurat dzialal aparat, jego\n" +
            "# aplikacja straci polaczenie - wystarczy ja otworzyc ponownie.\n" +
            "service franken_torch_wait /system/bin/toybox sleep 35\n" +
            "    user nobody\n" +
            "    group nobody\n" +
            "    disabled\n" +
            "    oneshot\n" +
            "\n" +
            "on property:sys.boot_completed=1\n" +
            "    start franken_torch_wait\n" +
            "\n" +
            "on property:init.svc.franken_torch_wait=stopped\n" +
            "    restart cameraserver\n"

        /**
         * Krzywa automatycznej jasnosci dla [LIGHT_SENSOR_TYPE]: luksy -> nity panelu (w pliku jako podswietlenie z mapy
         * panelu). Krzywa i progi z config.xml dawcy sa strojone pod jego czujnik (OnePlus: fusionlight z korekta
         * zawartosci ekranu), a tu sa surowe luksy. PenguinOS (macan) dawal 100 lx -> 82 nity i progi rozjasniania
         * +500% (< 50 lx) / +150% (50-150 lx): jasnosc stala, a reczna korekta przy 0 lx (krotki model, maxGamma 1)
         * podnosila cala krzywa do 479 nitow. Punkty blisko DerpFest (RMX8899 2026-11-29: 9 lx -> 89 nitow,
         * 590 lx -> 329), lagodniej przy 2-10 lx (szum czujnika pod ekranem). Nity powyzej mapy panelu - jej maksimum.
         */
        // TA SAMA krzywa jest w nakladce frameworka (src/frankenOverlay/res/values/config.xml) - zmieniac razem
        val AUTO_BRIGHTNESS_NITS = listOf(0f to 5f, 2f to 14f, 5f to 35f, 10f to 70f, 20f to 105f, 40f to 150f,
            70f to 195f, 100f to 230f, 200f to 275f, 400f to 310f, 700f to 355f, 1000f to 420f, 2000f to 600f,
            4000f to 700f, 8000f to 750f, 15000f to 800f)

        /** Progi zmiany swiatla otoczenia (od luksow -> procent): AOSP ma +10/-20 %, przy slabym swietle wiecej (szum). */
        val AMBIENT_BRIGHTENING = listOf(0f to 50f, 10f to 30f, 100f to 20f, 1000f to 10f)
        val AMBIENT_DARKENING = listOf(0f to 40f, 10f to 30f, 100f to 25f, 1000f to 20f)

        /** Najmniejsza zmiana w luksach, na ktora reaguje jasnosc (po ciemku czujnik skacze o ulamki luksa). */
        const val AMBIENT_MIN_LUX = 1f

        /**
         * Zwloka [ms]: rozjasnianie szybko, sciemnianie wolniej (cien dloni nad czujnikiem nie gasi ekranu). Rozjasnianie
         * dluzej niz okres podtrzymania czujnika (LuxKeepalive, 1,5 s): system rozjasnia dopiero po drugim kolejnym
         * jasnym odczycie, a nie po jednym (palec nad czujnikiem przy zsuwaniu powiadomien, po ciemku odbicie ekranu od
         * dloni daje 120-210 lx - RMX8899 2026-12-02 21:32). Przy 1,5 s system liczyl zmiane, zanim doszedl nastepny odczyt.
         */
        const val BRIGHTENING_DEBOUNCE_MS = 2000
        const val DARKENING_DEBOUNCE_MS = 4000

        /** Liczba do XML-a i logu: kropka dziesietna niezaleznie od jezyka telefonu, bez zbednego ".0". */
        fun num(x: Float, digits: Int = 4): String =
            if (x == Math.rint(x.toDouble()).toFloat() && kotlin.math.abs(x) < 1e7f) x.toLong().toString()
            else String.format(java.util.Locale.ROOT, "%.${digits}f", x).trimEnd('0').trimEnd('.')

        /** Punkty (podswietlenie, nity) z <screenBrightnessMap>, rosnaco po podswietleniu. */
        fun brightnessMapPoints(map: String): List<Pair<Float, Float>> =
            Regex("""<point>(.*?)</point>""", RegexOption.DOT_MATCHES_ALL).findAll(map).mapNotNull { m ->
                val v = Regex("""<value>\s*([0-9.]+)\s*</value>""").find(m.groupValues[1])?.groupValues?.get(1)?.toFloatOrNull()
                val n = Regex("""<nits>\s*([0-9.]+)\s*</nits>""").find(m.groupValues[1])?.groupValues?.get(1)?.toFloatOrNull()
                if (v == null || n == null) null else v to n
            }.sortedBy { it.first }.toList()

        /** Podswietlenie (kolumna value mapy panelu) dla jasnosci w nitach - interpolacja liniowa, w zakresie mapy. */
        fun backlightForNits(points: List<Pair<Float, Float>>, nits: Float): Float {
            if (nits <= points.first().second) return points.first().first
            for (i in 0 until points.size - 1) {
                val (v0, n0) = points[i]
                val (v1, n1) = points[i + 1]
                if (nits <= n1) return if (n1 <= n0) v1 else v0 + (nits - n0) * (v1 - v0) / (n1 - n0)
            }
            return points.last().first
        }

        /**
         * Bloki do display_port_<port>.xml (schemat display-device-config, AOSP 15+): <autoBrightness> ze zwloka i krzywa
         * (luxToBrightnessMapping - druga liczba to podswietlenie w zakresie mapy panelu; DDC ma pierwszenstwo przed
         * config_autoBrightnessLevels/DisplayValuesNits, wtedy SimpleMappingStrategy) i progi zmiany swiatla otoczenia
         * (zwykle i w trybie bezczynnosci). Null, gdy mapa panelu jest nieczytelna albo nie rosnie.
         */
        /**
         * Jasnosc pierwszych 4 s AOD (ekran jeszcze ON) wedlug czujnika lux_aod SystemUI: 0 (ciemno) -> [AOD_NITS_LOW],
         * 1 (jasno) -> [AOD_NITS_HIGH] - tyle co panel w trybie AOD. Wartosci w skali podswietlenia mapy panelu.
         */
        fun dozeXml(map: String): String? {
            val pts = brightnessMapPoints(map)
            if (pts.size < 2) return null
            fun f(v: Float) = String.format(java.util.Locale.ROOT, "%.5f", v)
            val lo = backlightForNits(pts, AOD_NITS_LOW)
            val hi = backlightForNits(pts, AOD_NITS_HIGH)
            return "  <dozeBrightnessSensorValueToBrightness>\n    <item>${f(lo)}</item>\n    <item>${f(hi)}</item>\n" +
                "  </dozeBrightnessSensorValueToBrightness>\n  <defaultDozeBrightness>${f(lo)}</defaultDozeBrightness>\n"
        }

        fun autoBrightnessXml(map: String): String? {
            val pts = brightnessMapPoints(map)
            if (pts.size < 2 || pts.zipWithNext().any { (a, b) -> b.second < a.second || b.first <= a.first }) return null
            val sb = StringBuilder()
            sb.append("  <autoBrightness enabled=\"true\">\n")
            sb.append("    <brighteningLightDebounceMillis>$BRIGHTENING_DEBOUNCE_MS</brighteningLightDebounceMillis>\n")
            sb.append("    <darkeningLightDebounceMillis>$DARKENING_DEBOUNCE_MS</darkeningLightDebounceMillis>\n")
            sb.append("    <luxToBrightnessMapping>\n      <map>\n")
            var prev = -1f
            for ((lux, nits) in AUTO_BRIGHTNESS_NITS) {
                val bl = maxOf(backlightForNits(pts, nits), prev)
                prev = bl
                sb.append("        <point><first>${num(lux)}</first><second>${num(bl)}</second></point>\n")
            }
            sb.append("      </map>\n    </luxToBrightnessMapping>\n  </autoBrightness>\n")
            for (tag in listOf("ambientBrightnessChangeThresholds", "ambientBrightnessChangeThresholdsIdle")) {
                sb.append("  <$tag>\n")
                for ((side, list) in listOf("brighteningThresholds" to AMBIENT_BRIGHTENING, "darkeningThresholds" to AMBIENT_DARKENING)) {
                    sb.append("    <$side>\n      <minimum>${num(AMBIENT_MIN_LUX)}</minimum>\n      <brightnessThresholdPoints>\n")
                    for ((lux, pct) in list) sb.append("        <brightnessThresholdPoint><threshold>${num(lux)}</threshold><percentage>${num(pct)}</percentage></brightnessThresholdPoint>\n")
                    sb.append("      </brightnessThresholdPoints>\n    </$side>\n")
                }
                sb.append("  </$tag>\n")
            }
            return sb.toString()
        }

        /** Usluga dotyku Oplusa (AIDL) - przez nia wlacza sie gesty panelu hbp (nie ma /proc/touchpanel). */
        const val DT2W_SERVICE = "vendor.oplus.hardware.touch.IOplusTouch/default"

        /**
         * Panel dotyku Oplusa (urzadzenie wejscia "touchpanel") zglasza gest klawiszem KEY_F4 (62); ColorOS obsluguje go
         * we frameworku, system AOSP na F4 ekranu nie budzi. Budzi flaga WAKE (POLICY_FLAG_WAKE: PhoneWindowManager
         * interceptKeyBeforeQueueing -> wakeUpFromWakeKey), a nie kod WAKEUP: PenguinOS/AOSPA zeruje isWakeKey dla
         * KEYCODE_WAKEUP ("We handle this in KeyHandler"), a KeyHandler dziala tylko z config_enableKeyHandler i kodem
         * gestu z nakladki urzadzenia - w miksie go nie ma. F4 z WAKE budzi w kazdym AOSP (LineageOS, DerpFest, AOSPA).
         * Plik dla tego urzadzenia zastepuje Generic.kl, wiec SLEEP (142, drugi klawisz panelu) jak w Generic.kl.
         * RMX8899: WAKEUP budzil na DerpFest (2026-11-29), na PenguinOS nie (2026-12-02: 26x KEY_F4, ekran zgaszony).
         */
        const val DT2W_KL = "# Franken: \"Dotknij dwukrotnie, by wybudzic\" - panel dotyku Oplusa zglasza gest klawiszem KEY_F4.\n" +
            "# Flaga WAKE budzi ekran w kazdym systemie AOSP (kod WAKEUP w PenguinOS/AOSPA obsluguje tylko KeyHandler).\n" +
            "# Gest w panelu wlacza wbudowany Franken Flasher wedlug przelacznika.\n" +
            "key 62    F4    WAKE\n" +
            "key 142   SLEEP\n"

        /** Kategorie urzadzen w krzywych glosnosci, ktore zna AOSP (AudioHalVolumeCurve.DeviceCategory). */
        val AOSP_VOLUME_CATEGORIES = setOf("DEVICE_CATEGORY_HEADSET", "DEVICE_CATEGORY_SPEAKER", "DEVICE_CATEGORY_EARPIECE",
            "DEVICE_CATEGORY_EXT_MEDIA", "DEVICE_CATEGORY_HEARING_AID")
        private val VOLUME_ELEM = Regex("""\n?[ \t]*<volume\b[^>]*?deviceCategory="([A-Z0-9_]+)"[^>]*?(?:/>|>.*?</volume>)""", RegexOption.DOT_MATCHES_ALL)
        private val XML_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)

        /** Usuwa elementy <volume> z kategoria spoza AOSP (poza komentarzami). Zwraca tekst i liczbe usunietych na kategorie. */
        fun stripUnknownVolumeCategories(xml: String): Pair<String, Map<String, Int>> {
            val removed = LinkedHashMap<String, Int>()
            val out = StringBuilder()
            var pos = 0
            fun plain(seg: String) = VOLUME_ELEM.replace(seg) { m ->
                val cat = m.groupValues[1]
                if (cat in AOSP_VOLUME_CATEGORIES) m.value else { removed[cat] = (removed[cat] ?: 0) + 1; "" }
            }
            XML_COMMENT.eachMatch(xml) { c ->
                out.append(plain(xml.substring(pos, c.start()))).append(c.group())
                pos = c.end()
            }
            out.append(plain(xml.substring(pos)))
            return out.toString() to removed
        }
        val CIL_OPS = setOf("and", "or", "not", "xor", "all", "self")
        val CIL_TOKEN = Regex("""\(|\)|[^\s()]+""")
        val WS = Regex("""\s+""")

        val HW_FROM_BASE = listOf("odm", "odm_dlkm", "vendor", "vendor_dlkm", "system_dlkm")

        val REPLACE_FILES = listOf(
            "etc/hw/usb_params.json", "etc/oplus_vrr_config.json", "etc/refresh_rate_config.xml",
            "etc/sys_perf_config.json", "etc/sys_resolution_switch_config.xml", "etc/dolby_vision.cfg",
            "etc/sar_config.xml", "etc/wifi_product_config.xml", "etc/wifiedccaconfig.xml", "etc/wifisarconfig.xml",
            "etc/permissions/oplus.features.connectivity.xml", "etc/extension/com.oplus.oplus-feature.xml",
            "etc/permissions/oplus.product.display_features.xml", "etc/permissions/oplus.product.feature_multimedia_unique.xml",
            "etc/extension/camera_enhance_curve_config.xml",
            "etc/audio_policy_configuration.xml", "etc/audio_policy_volumes.xml", "etc/default_volume_tables.xml",
            "etc/Multimedia_Feedback_List.xml",
        )

        val MANIFEST_WHOLE = setOf("ro.build.version.oplusrom", "ro.build.version.oplusrom.confidential", "ro.build.version.oplusrom.display")
        val MANIFEST_PREFIXED = listOf("ro.build.display.id", "ro.build.display.id.show")

        private val NO_RECORD_LINE = Regex("""(no_display_record|incallui\.not_support_record|incallui\.support_record_prompt)"\s*/>""")
        private val DIALER_FEATURES = listOf("com.android.phone.oplus_dialer_enable", "com.android.server.telecom.oplus_dialer_enable")
        private val MCC_BLOCKS = listOf("com.android.incallui.hide_call_record_mcc", "com.android.incallui.support_call_record_prompt_mcc")

        /** Zmiany tekstu pliku cech (linia po linii, jak sed w module); [name] = partycja. */
        fun callRecordingEdit(name: String, txt: String): String {
            val nl = if (txt.contains("\r\n")) "\r\n" else "\n"
            val lines = txt.split(nl)
            val out = ArrayList<String>(lines.size + 2)
            var skipBlock = false
            for (l in lines) {
                if (skipBlock) { if (l.contains("</app_feature>")) skipBlock = false; continue }
                when (name) {
                    "my_region" -> {
                        if (l.contains("no_display_record\"/>")) continue
                        out += l
                        if (Regex("""<extend_features>\s*$""").containsMatchIn(l))
                            for (f in DIALER_FEATURES) if (!txt.contains("\"$f\"")) out += "\t<app_feature name=\"$f\"/>"
                    }
                    "my_product" -> if (!NO_RECORD_LINE.containsMatchIn(l)) out += l
                    "my_stock" -> {
                        if (MCC_BLOCKS.any { l.contains("<app_feature name=\"$it\">") }) { skipBlock = !l.contains("</app_feature>"); continue }
                        out += l
                    }
                    else -> out += l
                }
            }
            return out.joinToString(nl)
        }

        val APP_V2_ENABLE = listOf(
            "com.android.contacts", "com.android.incallui", "com.android.mms", "com.oplus.blacklistapp",
            "com.oplus.aiassistant", "com.oplus.aimemory", "com.oplus.aipaint", "com.oplus.aiwidgets",
        )
    }
}
