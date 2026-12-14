package pl.luki.frankenflasher.firmware

import pl.luki.frankenflasher.tr
import pl.luki.frankenflasher.fastboot.Fastboot
import pl.luki.frankenflasher.fastboot.FastbootException
import pl.luki.frankenflasher.fastboot.ImageSource

class FlashOptions(
    var disableVbmeta: Boolean = true,
    var flashCritical: Boolean = true,
    var flashModem: Boolean = true,
    var flashExtra: Boolean = true,
    var useSuperEmpty: Boolean = true,
    var deleteOtherSlot: Boolean = true,
    var rebootAtEnd: Boolean = true,
    var wipeData: Boolean = false,
    var bothSlots: Boolean = true,
    /** Jak FFF "SwitchSlot": set_active na drugi slot na poczatku i wszystko na ten slot. */
    var switchSlot: Boolean = true,
    /** Przy przelaczaniu: od razu usun partycje logiczne starego slotu (super nie miesci dwoch systemow). */
    var freeOldSlotFirst: Boolean = true,
    /** Super flasher: jesli w SUPER jest super.img - wszystko w bootloaderze, super jednym obrazem. */
    var useSuperImage: Boolean = true,
    /** Hybrid ZIP i flash_all: recovery.img pomijany przez wszystkie instalatory (zostaje obecne recovery). */
    var keepRecovery: Boolean = true,
)

/** Flash calego folderu firmware: fizyczne w bootloaderze, logiczne w fastbootd. */
/** Drugi telefon przestal odpowiadac - dalsze flashowanie nie ma sensu. */
class DeviceHungException(msg: String) : Exception(msg)

class FirmwareFlasher(
    private val fw: FirmwareFolder,
    private val opt: FlashOptions,
    private val log: (String) -> Unit,
    private val step: (String) -> Unit,
    private val progress: (Long, Long) -> Unit,
    private val reconnect: (Long) -> Fastboot,
) {
    private lateinit var fb: Fastboot
    /** Partycje zablokowane w fastbootd (np. modem aktywnego slotu) - wgrywane potem w bootloaderze. */
    private val deferred = ArrayList<Pair<ImageSource, String>>()

    /** Jak FFF: przy bledzie USB polacz ponownie (fastbootd) i powtorz. */
    private fun <T> retry(what: String, block: (Fastboot) -> T): T {
        var last: Exception? = null
        for (attempt in 1..3) {
            try { return block(fb) } catch (e: Exception) {
                last = e
                val usb = e is java.io.IOException || (e.message ?: "").contains("USB") || (e.message ?: "").contains("timeout")
                if (e is DeviceHungException || !usb || attempt == 3) throw e
                log(tr("$what: blad (${e.message}) - ponowne polaczenie i proba ${attempt + 1}/3", "$what: error (${e.message}) - reconnecting, attempt ${attempt + 1}/3", "$what: ошибка (${e.message}) - переподключение, попытка ${attempt + 1}/3"))
                fb = reconnect(120_000)
                ensureAlive(what)
            }
        }
        throw last!!
    }

    /** Po ponownym polaczeniu sprawdz, czy fastbootd w ogole odpowiada. */
    private fun ensureAlive(what: String) {
        try { fb.getVar("product") } catch (e: Exception) {
            throw DeviceHungException(
                tr("Drugi telefon nie odpowiada po bledzie przy $what (${e.message}). PRZERWANO. ", "Second phone not responding after error at $what (${e.message}). ABORTED. ", "Второй телефон не отвечает после ошибки на $what (${e.message}). ПРЕРВАНО. ") +
                tr("Przytrzymaj Vol- + Power, wejdz do bootloadera i uruchom flash od nowa (nie uruchamiaj systemu).", "Hold Vol- + Power, enter bootloader and start the flash again (do not boot the system).", "Зажмите Громкость- + Питание, войдите в bootloader и запустите прошивку заново (не загружайте систему).")
            )
        }
    }

    /** getvar all -> mapa (+ current-slot / has-slot:boot pojedynczo, gdy ich nie ma w liscie). */
    private fun readVars(): Map<String, String> {
        val v = FlashPlan.vars(try { fb.getVarAll() } catch (_: Exception) { emptyList() }).toMutableMap()
        if (v["current-slot"].isNullOrBlank()) try { v["current-slot"] = fb.getVar("current-slot").trim() } catch (_: Exception) {}
        if (v["has-slot:boot"].isNullOrBlank()) try { v["has-slot:boot"] = fb.getVar("has-slot:boot").trim() } catch (_: Exception) {}
        return v
    }

    private fun enterFastbootd() {
        if (fb.getVar("is-userspace").trim() != "yes") {
            step(tr("Restart do fastbootd", "Rebooting to fastbootd", "Перезагрузка в fastbootd"))
            fb.command("reboot-fastboot", 30_000)
            fb = reconnect(180_000)
            if (fb.getVar("is-userspace").trim() != "yes") throw FastbootException(tr("Urzadzenie nie jest w fastbootd", "Device is not in fastbootd", "Устройство не в fastbootd"))
        }
    }

    /** Partycje fizyczne w kolejnosci zapisu (obraz, czy blad przerywa) - wedlug opcji. */
    private fun physList(): List<Pair<DocImage, Boolean>> {
        val phys = ArrayList<Pair<DocImage, Boolean>>()
        if (opt.flashCritical) fw["CRITICAL"].forEach { phys += it to false }
        if (opt.flashExtra) fw["EXTRA"].forEach { phys += it to false }
        if (opt.flashModem) fw["MODEM"].forEach { phys += it to false }
        fw["BOOTLOADER"].sortedBy { if (it.base.startsWith("vbmeta")) 1 else 0 }.forEach { phys += it to true }
        return phys
    }

    private lateinit var vars: Map<String, String>
    private lateinit var plan: FlashPlan

    private fun hasSlotVar(b: String) = vars["has-slot:$b"]?.let { it == "yes" } ?: fb.hasSlot(b)

    /** Dokladne partycje docelowe obrazu fizycznego - te same w kontroli przed zapisem i przy zapisie. */
    private fun targetsFor(b: String): List<String> = when {
        b.endsWith("_a") || b.endsWith("_b") -> listOf(b)
        plan.hasSlots && hasSlotVar(b) -> if (plan.physBoth) listOf("${b}_a", "${b}_b") else listOf("${b}_${plan.slot}")
        else -> listOf(b)
    }

    private fun logicalTarget(base: String) = if (base.endsWith("_a") || base.endsWith("_b") || !plan.hasSlots) base else "${base}_${plan.slot}"

    /**
     * Kontrola przed jakimkolwiek zapisem: obrazy logiczne musza sie zmiescic w super, obrazy fizyczne w swoich
     * partycjach, a partycje rozruchowe z firmware musza istniec w telefonie (inaczej to firmware innego modelu).
     */
    private fun preflight() {
        if (!plan.superImage && plan.superSize > 0 && plan.logicalNeed > plan.superSize - FlashPlan.RESERVE)
            throw FastbootException(tr("Obrazy logiczne (${plan.logicalNeed shr 20} MB) nie zmieszcza sie w super (${plan.superSize shr 20} MB) - NIC NIE ZAPISANO",
                "Logical images (${plan.logicalNeed shr 20} MB) do not fit in super (${plan.superSize shr 20} MB) - NOTHING WRITTEN",
                "Логические образы (${plan.logicalNeed shr 20} МБ) не помещаются в super (${plan.superSize shr 20} МБ) - НИЧЕГО НЕ ЗАПИСАНО"))
        val tooBig = ArrayList<String>(); val missing = HashSet<String>()
        for ((img, _) in physList()) {
            val sz = FlashPlan.imageSize(img)
            for (t in targetsFor(img.base)) {
                val ps = FlashPlan.hex(vars["partition-size:$t"]).takeIf { it > 0 }
                    ?: try { FlashPlan.hex(fb.getVar("partition-size:$t")) } catch (_: Exception) { 0L }
                if (ps <= 0) missing += t else if (sz > ps) tooBig += "$t (${sz shr 20} > ${ps shr 20} MB)"
            }
        }
        if (tooBig.isNotEmpty()) throw FastbootException(tr("Obrazy wieksze niz partycje w telefonie: ${tooBig.joinToString()} - firmware innego modelu? NIC NIE ZAPISANO",
            "Images larger than the phone's partitions: ${tooBig.joinToString()} - firmware for another model? NOTHING WRITTEN",
            "Образы больше разделов телефона: ${tooBig.joinToString()} - прошивка другой модели? НИЧЕГО НЕ ЗАПИСАНО"))
        val core = physList().map { it.first.base }.filter { it in setOf("boot", "vendor_boot", "init_boot", "dtbo") }
            .filter { b -> targetsFor(b).all { it in missing } }
        if (core.isNotEmpty()) throw FastbootException(tr("Telefon nie ma partycji ${core.joinToString()} z tego firmware - inny model? NIC NIE ZAPISANO",
            "The phone has no ${core.joinToString()} partition from this firmware - another model? NOTHING WRITTEN",
            "У телефона нет раздела ${core.joinToString()} из этой прошивки - другая модель? НИЧЕГО НЕ ЗАПИСАНО"))
        if (missing.isNotEmpty()) log(tr("Brak w telefonie (zostana pominiete): ${missing.sorted().joinToString()}", "Not on the phone (will be skipped): ${missing.sorted().joinToString()}", "Нет на телефоне (будут пропущены): ${missing.sorted().joinToString()}"))
        log(tr("Kontrola przed zapisem: OK", "Pre-write check: OK", "Проверка перед записью: OK"))
    }

    /** Wynik kazdej zaplanowanej partycji - "Gotowe" tylko, gdy wszystko sie wgralo. */
    private var written = 0
    private val failed = ArrayList<String>()
    private val absent = ArrayList<String>()

    /** [confirmed] - plan z okna potwierdzenia; inny stan telefonu (slot, tryb) przerywa przed zapisem. */
    fun run(initial: Fastboot, confirmed: FlashPlan? = null) {
        fb = initial
        enterFastbootd()
        try { fb.command("snapshot-update:cancel", 60_000); log(tr("snapshot-update: anulowano", "snapshot-update: cancelled", "snapshot-update: отменено")) } catch (_: Exception) {}
        try { log("fastbootd max-download-size: ${fb.maxDownloadSize() / (1 shl 20)} MB (" + tr("czesci po", "pieces of", "части по") + " ${Fastboot.PIECE_LIMIT / (1 shl 20)} MB)") } catch (_: Exception) {}
        vars = readVars()
        plan = FlashPlan.make(fw, opt, vars)
        plan.blocker?.let { throw FastbootException(it) }
        if (confirmed != null && !plan.sameAs(confirmed)) throw FastbootException(tr(
            "Stan telefonu inny niz przy potwierdzeniu (slot ${confirmed.current ?: "-"} -> ${plan.current ?: "-"}) - NIC NIE ZAPISANO, nacisnij Flash ponownie i sprawdz plan",
            "Phone state differs from the confirmation (slot ${confirmed.current ?: "-"} -> ${plan.current ?: "-"}) - NOTHING WRITTEN, tap Flash again and check the plan",
            "Состояние телефона отличается от подтверждения (слот ${confirmed.current ?: "-"} -> ${plan.current ?: "-"}) - НИЧЕГО НЕ ЗАПИСАНО, нажмите Flash снова и проверьте план"))
        // odchylenie od potwierdzonego planu wolno tylko w strone mniej niszczaca
        if (confirmed != null && plan.deleteOldNow && !confirmed.deleteOldNow) throw FastbootException(tr(
            "Plan sie zmienil: stary slot ${plan.current ?: "-"} musialby byc usuniety na starcie, a w oknie zostawal - NIC NIE ZAPISANO, nacisnij Flash ponownie",
            "The plan changed: old slot ${plan.current ?: "-"} would have to be deleted at start, but the dialog kept it - NOTHING WRITTEN, tap Flash again",
            "План изменился: старый слот ${plan.current ?: "-"} пришлось бы удалить в начале, а в окне он оставался - НИЧЕГО НЕ ЗАПИСАНО, нажмите Flash снова"))
        preflight()
        if (plan.superImage) { runSuper(fw["SUPER"].first { it.name.equals("super.img", true) }); return }
        val current = plan.current ?: "a"
        switching = plan.switching
        val slot = plan.slot
        // Stary slot zostaje (nowy miesci sie obok albo opcja wylaczona): set_active dopiero po udanym zapisie - przy
        // bledzie telefon dalej startuje ze starego systemu. Usuwany na starcie tylko, gdy nowy sie obok nie zmiesci.
        val activateAtEnd = switching && !plan.deleteOldNow
        try { write(current, slot, activateAtEnd, confirmed) } catch (e: Exception) {
            // zerwany kabel / blad przed przelaczeniem: stary system nietkniety i nadal aktywny - powiedz to wprost
            if (!activateAtEnd || activated || freedOldSlot) throw e
            val note = tr(" Aktywny jest nadal slot $current - stary system nietkniety, mozna go uruchomic albo powtorzyc flash.",
                " Slot $current is still active - the old system is untouched, you can boot it or repeat the flash.",
                " Активен по-прежнему слот $current - старая система не тронута, её можно загрузить или повторить прошивку.")
            throw if (e is DeviceHungException) DeviceHungException((e.message ?: "") + note) else FastbootException((e.message ?: e.toString()) + note)
        }
    }

    /** set_active na slot docelowy juz wykonany (przy przelaczaniu). */
    private var activated = false

    private fun write(current: String, slot: String, activateAtEnd: Boolean, confirmed: FlashPlan?) {
        if (switching) {
            // Jak FFF TrySwitchToOppositeSlotAsync: usun -cow, set_active na drugi slot, wszystko na niego.
            step(tr("Przelaczanie slotu $current -> $slot", "Switching slot $current -> $slot", "Переключение слота $current -> $slot"))
            log(tr("== Przelaczanie slotu: $current -> $slot (jak FFF) ==", "== Switching slot: $current -> $slot (like FFF) ==", "== Переключение слота: $current -> $slot (как FFF) =="))
            try {
                val cows = fb.getVarAll().mapNotNull { Regex("""is-logical:([^:]+-cow):\s*yes""").find(it)?.groupValues?.get(1) }
                for (c in cows) try { fb.command("delete-logical-partition:$c", 60_000); log(tr("usunieto $c", "deleted $c", "удалён $c")) }
                    catch (e: Exception) { log(tr("nie usunieto $c: ${e.message}", "not deleted $c: ${e.message}", "не удалён $c: ${e.message}")) }
            } catch (e: Exception) { log(tr("lista partycji -cow nieodczytana: ${e.message}", "-cow partition list not read: ${e.message}", "список разделов -cow не прочитан: ${e.message}")) }
            if (!activateAtEnd) { fb.command("set_active:$slot", 30_000); activated = true }
            if (plan.deleteOldNow) {
                log(tr("aktywny slot: $slot - usuwam partycje logiczne slotu $current (nowy system sie obok nie zmiesci)", "active slot: $slot - deleting logical partitions of slot $current (the new system does not fit beside it)", "активный слот: $slot - удаляю логические разделы слота $current (новая система рядом не поместится)"))
                freeSlot(fb, current)
            } else {
                if (plan.fitsBeside) log(tr("slot $current (stary system, ${plan.oldSlotUse shr 20} MB) ZOSTAJE - nowy (${plan.logicalNeed shr 20} MB) miesci sie obok w super (${plan.superSize shr 20} MB)",
                    "slot $current (old system, ${plan.oldSlotUse shr 20} MB) STAYS - the new one (${plan.logicalNeed shr 20} MB) fits beside it in super (${plan.superSize shr 20} MB)",
                    "слот $current (старая система, ${plan.oldSlotUse shr 20} МБ) ОСТАЁТСЯ - новая (${plan.logicalNeed shr 20} МБ) помещается рядом в super (${plan.superSize shr 20} МБ)"))
                if (confirmed?.deleteOldNow == true) log(tr("(w oknie: usuwany na starcie - odczyt w fastbootd pokazal, ze nowy system miesci sie obok, wiec stary zostaje)",
                    "(dialog: deleted at start - fastbootd showed the new system fits beside it, so the old one stays)", "(в окне: удаляется в начале - fastbootd показал, что новая система помещается рядом, поэтому старая остаётся)"))
                log(tr("partycje wgrywane na slot $slot, slot $current zostaje i jest aktywny do konca zapisu", "flashing to slot $slot, slot $current stays and remains active until the write completes", "прошивка в слот $slot, слот $current остаётся активным до конца записи"))
            }
        } else {
            log(if (plan.physBoth) tr("== Fizyczne: oba sloty, logiczne: slot $slot ==", "== Physical: both slots, logical: slot $slot ==", "== Физические: оба слота, логические: слот $slot ==") else tr("== Slot docelowy: $slot ==", "== Target slot: $slot ==", "== Целевой слот: $slot =="))
        }

        // ---- partycje fizyczne ----
        val phys = physList()
        phys.forEachIndexed { i, (img, fatal) ->
            step(tr("Fizyczne ${i + 1}/${phys.size}: ${img.name}", "Physical ${i + 1}/${phys.size}: ${img.name}", "Физический ${i + 1}/${phys.size}: ${img.name}"))
            flashPhysical(img, fatal)
        }

        val superEmpty = fw["SUPER"].firstOrNull { it.name.equals("super_empty.img", true) }
        if (plan.superEmptyWipe && superEmpty != null) {
            step(tr("super_empty.img -> nowy uklad super", "super_empty.img -> new super layout", "super_empty.img -> новая разметка super"))
            retry("super_empty") { it.downloadThen(superEmpty, "update-super:super:wipe", 180_000, progress) }
            log(tr("super: uklad wyczyszczony z super_empty.img", "super: layout wiped with super_empty.img", "super: разметка стёрта через super_empty.img"))
        } else {
            val other = if (slot == "a") "b" else "a"
            val logical = fb.getVarAll().mapNotNull { Regex("""is-logical:([^:]+):\s*yes""").find(it)?.groupValues?.get(1) }.toSet()
            for (p in logical.sorted()) {
                if (p.endsWith("-cow") || (plan.deleteOtherSlot && p.endsWith("_$other"))) {
                    try { fb.command("delete-logical-partition:$p", 60_000); log(tr("usunieto $p", "deleted $p", "удалён $p")) }
                    catch (e: Exception) { log(tr("nie usunieto $p: ${e.message}", "not deleted $p: ${e.message}", "не удалён $p: ${e.message}")) }
                }
            }
            // Stare partycje logiczne slotu docelowego (z wczesniejszego flashu) zajmuja super: przy kolejnym
            // powiekszaniu (resize) jednej z nich nie ma miejsca, bo reszta jeszcze stoi ("Not enough space to resize
            // partition"). Przy zmianie slotu slot docelowy dostaje caly nowy system - usuwamy wszystkie jego partycje;
            // bez zmiany - tylko te, ktore i tak zaraz wgrywamy (powstana od nowa).
            val planned = fw["SYSTEM"].map { logicalTarget(it.base) }.toSet()
            val now = fb.getVarAll().mapNotNull { Regex("""is-logical:([^:]+):\s*yes""").find(it)?.groupValues?.get(1) }.toSet()
            val stale = now.filter { it.endsWith("_$slot") && (switching || it in planned) }.sorted()
            if (stale.isNotEmpty() && planned.isNotEmpty()) {
                val del = ArrayList<String>()
                for (p in stale) try { fb.command("delete-logical-partition:$p", 60_000); del += p }
                    catch (e: Exception) { log(tr("nie usunieto $p: ${e.message}", "not deleted $p: ${e.message}", "не удалён $p: ${e.message}")) }
                log(tr("slot $slot: usunieto ${del.size} starych partycji logicznych przed wgraniem (miejsce w super): ${del.joinToString()}",
                    "slot $slot: deleted ${del.size} old logical partitions before flashing (space in super): ${del.joinToString()}",
                    "слот $slot: удалено ${del.size} старых логических разделов перед прошивкой (место в super): ${del.joinToString()}"))
            }
        }

        val sys = fw["SYSTEM"]
        sys.forEachIndexed { i, img ->
            step("fastbootd ${i + 1}/${sys.size}: ${img.name}")
            val target = logicalTarget(img.base)
            val size = fb.logicalSize(img)
            retry(target) { f ->
                try { prepareLogical(f, target, size) } catch (e: FastbootException) {
                    // stary slot usuwany TYLKO, gdy serwer zglasza brak miejsca (inny blad - przerwij, stary system zostaje)
                    val noSpace = Regex("(?i)space|not enough|insufficient|no room").containsMatchIn(e.message ?: "")
                    if (!switching || freedOldSlot || !noSpace) throw e
                    // Brak miejsca w super na oba sloty - zwolnij stary slot i sprobuj jeszcze raz
                    log(tr("$target: ${e.message} - brak miejsca w super, usuwam partycje slotu $current", "$target: ${e.message} - no space in super, deleting slot $current partitions", "$target: ${e.message} - нет места в super, удаляю разделы слота $current"))
                    freeSlot(f, current)
                    prepareLogical(f, target, size)
                }
                f.flash(target, img, progress)
            }
            written++
        }

        wipe()
        flashDeferred()

        if (failed.isEmpty()) {
            if (activateAtEnd) {
                fb.command("set_active:$slot", 30_000); activated = true
                log(tr("wszystko wgrane - aktywny slot: $slot", "everything flashed - active slot: $slot", "всё прошито - активный слот: $slot"))
            } else if (!switching && plan.physBoth && current != "a") {
                try { fb.command("set_active:a", 30_000); log(tr("aktywny slot: a", "active slot: a", "активный слот: a")) } catch (e: Exception) { failed += "set_active:a (${e.message})" }
            }
        } else if (activateAtEnd && !freedOldSlot) log(tr("bledy zapisu - aktywny zostaje slot $current (stary system nietkniety)", "write errors - slot $current (old system, untouched) stays active", "ошибки записи - активным остаётся слот $current (старая система не тронута)"))
        else if (activateAtEnd) log(tr("bledy zapisu - stary slot $current usuniety z braku miejsca, nie ma systemu do uruchomienia: powtorz flash", "write errors - old slot $current was deleted for lack of space, no system to boot: repeat the flash", "ошибки записи - старый слот $current удалён из-за нехватки места, системы нет: повторите прошивку"))
        finish()
    }

    private fun wipe() {
        if (!opt.wipeData) return
        // odpowiednik fastboot -w: po pustym metadata/userdata system sam je sformatuje przy starcie
        for (p in listOf("metadata", "userdata")) {
            step(tr("Czyszczenie $p", "Wiping $p", "Стирание $p"))
            try { fb.command("erase:$p", 10 * 60_000); log(tr("wyczyszczono $p", "wiped $p", "стёрт $p")) }
            catch (e: Exception) { failed += "erase:$p"; log(tr("BLAD: nie wyczyszczono $p - ${e.message}", "ERROR: $p not wiped - ${e.message}", "ОШИБКА: $p не стёрт - ${e.message}")) }
        }
    }

    private fun flashDeferred() {
        if (deferred.isEmpty()) return
        step(tr("Restart do bootloadera (${deferred.size} partycji)", "Rebooting to bootloader (${deferred.size} partitions)", "Перезагрузка в bootloader (разделов: ${deferred.size})"))
        fb.command("reboot-bootloader", 30_000)
        fb = reconnect(180_000)
        log("== Bootloader: ${deferred.joinToString { it.second }} ==")
        for ((src, target) in deferred) {
            try { retry(target) { it.flash(target, src, progress) }; written++ }
            catch (e: Exception) {
                if (e is DeviceHungException) throw e
                failed += target
                log(tr("BLAD: nie wgrano $target - ${e.message}", "ERROR: $target not flashed - ${e.message}", "ОШИБКА: $target не прошит - ${e.message}"))
            }
        }
    }

    /** Koniec: restart i "Gotowe" tylko, gdy wszystko sie wgralo; inaczej ZAPIS CZESCIOWY i telefon zostaje w fastboot. */
    private fun finish() {
        if (absent.isNotEmpty()) log(tr("Pominiete (brak w telefonie): ${absent.joinToString()}", "Skipped (not on the phone): ${absent.joinToString()}", "Пропущены (нет на телефоне): ${absent.joinToString()}"))
        if (failed.isNotEmpty()) {
            step(tr("ZAPIS CZESCIOWY: wgrano $written, NIE wgrano ${failed.size}", "PARTIAL WRITE: flashed $written, NOT flashed ${failed.size}", "ЧАСТИЧНАЯ ЗАПИСЬ: прошито $written, НЕ прошито ${failed.size}"))
            log(tr("== ZAPIS CZESCIOWY: nie wgrano ${failed.joinToString()} - BEZ restartu, telefon zostaje w trybie fastboot. Uruchom flash ponownie (albo wgraj te partycje recznie), zanim go uruchomisz ==",
                "== PARTIAL WRITE: not flashed ${failed.joinToString()} - NO reboot, the phone stays in fastboot mode. Run the flash again (or flash these partitions manually) before booting it ==",
                "== ЧАСТИЧНАЯ ЗАПИСЬ: не прошито ${failed.joinToString()} - БЕЗ перезагрузки, телефон остаётся в fastboot. Запустите прошивку снова (или прошейте эти разделы вручную), прежде чем загружать его =="))
            return
        }
        if (opt.rebootAtEnd) {
            step(tr("Restart do systemu", "Rebooting to system", "Перезагрузка в систему"))
            fb.command("reboot", 30_000)
        }
        step(tr("Gotowe - wgrano wszystkie partycje ($written)", "Done - all partitions flashed ($written)", "Готово - прошиты все разделы ($written)"))
        log(tr("== FLASH ZAKONCZONY: wszystkie partycje wgrane ($written) ==", "== FLASH COMPLETE: all partitions flashed ($written) ==", "== ПРОШИВКА ЗАВЕРШЕНА: все разделы прошиты ($written) =="))
    }

    private var switching = false

    /**
     * Super flasher jak w FFF: wszystko w fastbootd - partycje fizyczne na oba sloty,
     * na koniec super.img (slot a). Zablokowane w fastbootd (np. modem aktywnego slotu) - w bootloaderze.
     */
    private fun runSuper(superImg: DocImage) {
        log(tr("== Super flasher (jak FFF): fastbootd, partycje fizyczne na oba sloty, na koniec super.img ==",
            "== Super flasher (like FFF): fastbootd, physical partitions to both slots, super.img last ==",
            "== Super flasher (как FFF): fastbootd, физические разделы в оба слота, super.img в конце =="))
        try {
            val dev = fb.getVar("partition-size:super").trim()
            val devSize = if (dev.startsWith("0x", true)) dev.substring(2).toLong(16) else dev.toLong()
            val imgSize = superImg.open().use { i ->
                val h = ByteArray(28); var n = 0
                while (n < 28) { val r = i.read(h, n, 28 - n); if (r < 0) break; n += r }
                val bb = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                (bb.getInt(16).toLong() and 0xFFFFFFFFL) * bb.getInt(12)
            }
            log("super: " + tr("telefon", "phone", "телефон") + " ${devSize / (1 shl 20)} MB, super.img ${imgSize / (1 shl 20)} MB")
            if (imgSize != devSize) throw FastbootException(tr(
                "Rozmiar super.img (${imgSize}) rozny od partycji super w telefonie (${devSize}) - to OTA innego modelu?",
                "super.img size (${imgSize}) differs from the phone's super partition (${devSize}) - OTA for another model?",
                "Размер super.img (${imgSize}) отличается от раздела super на телефоне (${devSize}) - OTA для другой модели?"))
        } catch (e: FastbootException) { throw e } catch (_: Exception) {}
        switching = false
        val phys = physList()
        phys.forEachIndexed { i, (img, fatal) ->
            step(tr("Fizyczne ${i + 1}/${phys.size}: ${img.name}", "Physical ${i + 1}/${phys.size}: ${img.name}", "Физический ${i + 1}/${phys.size}: ${img.name}"))
            flashPhysical(img, fatal)
        }
        step("super.img")
        retry("super") { it.flash("super", superImg, progress) }
        written++
        flashDeferred()
        if (plan.hasSlots) try { fb.command("set_active:a", 30_000); log(tr("aktywny slot: a", "active slot: a", "активный слот: a")) } catch (e: Exception) { failed += "set_active:a (${e.message})" }
        wipe()
        finish()
    }

    private var freedOldSlot = false

    private fun prepareLogical(f: Fastboot, target: String, size: Long) {
        if (f.isLogical(target)) f.command("resize-logical-partition:$target:$size", 180_000)
        else { f.command("create-logical-partition:$target:$size", 180_000); log(tr("utworzono $target", "created $target", "создан $target")) }
    }

    /** Usuwa partycje logiczne slotu [s] - tylko nazwy z sufiksem _[s] (slot "a"/"b"). */
    private fun freeSlot(f: Fastboot, s: String) {
        if (s != "a" && s != "b") throw FastbootException("freeSlot: slot '$s'")
        freedOldSlot = true
        val parts = f.getVarAll().mapNotNull { Regex("""is-logical:([^:]+):\s*yes""").find(it)?.groupValues?.get(1) }
        val del = ArrayList<String>()
        for (p in parts.filter { it.endsWith("_$s") }) {
            try { f.command("delete-logical-partition:$p", 60_000); del += p }
            catch (e: Exception) { log(tr("nie usunieto $p: ${e.message}", "not deleted $p: ${e.message}", "не удалён $p: ${e.message}")) }
        }
        log(tr("usunieto ${del.size} partycji slotu $s", "deleted ${del.size} partitions of slot $s", "удалено ${del.size} разделов слота $s") + if (del.isNotEmpty()) ": ${del.joinToString()}" else "")
    }

    private fun flashPhysical(img: DocImage, fatal: Boolean) {
        val b = img.base
        val targets = targetsFor(b)
        val src: ImageSource = if (opt.disableVbmeta && b.startsWith("vbmeta")) patchVbmeta(img) else img
        for (target in targets) {
            try {
                retry(target) { it.flash(target, src, progress) }
                written++
            } catch (e: Exception) {
                if (e is DeviceHungException) throw e
                val m = e.message ?: ""
                if (m.contains("not permitted", true)) {
                    deferred += src to target
                    log(tr("$target zablokowana w fastbootd - wgram ja na koncu w bootloaderze", "$target locked in fastbootd - will flash it in bootloader at the end", "$target заблокирован в fastbootd - будет прошит в bootloader в конце"))
                    continue
                }
                if (fatal) throw e
                // partycji nie ma w telefonie - nie ma czego zapisac; kazdy inny blad = partycja NIE wgrana
                if (Regex("(?i)not found|does ?n.t exist|no such|could not find|unknown partition").containsMatchIn(m)) {
                    absent += target
                    log(tr("pominieto $target - brak w telefonie", "skipped $target - not on the phone", "пропущен $target - нет на телефоне"))
                } else {
                    failed += target
                    log(tr("BLAD: nie wgrano $target - $m", "ERROR: $target not flashed - $m", "ОШИБКА: $target не прошит - $m"))
                }
            }
        }
    }

    /** Odpowiednik --disable-verity --disable-verification: flagi AVB (offset 120, big-endian) |= 3. */
    private fun patchVbmeta(img: DocImage): ImageSource {
        val data = img.open().use { it.readBytes() }
        if (data.size < 124 || String(data, 0, 4, Charsets.US_ASCII) != "AVB0") {
            log(tr("${img.name}: brak naglowka AVB0 - wgrywam bez zmian", "${img.name}: no AVB0 header - flashing unchanged", "${img.name}: нет заголовка AVB0 - прошиваю без изменений"))
            return img
        }
        data[123] = (data[123].toInt() or 0x03).toByte()
        log(tr("${img.name}: weryfikacja wylaczona (flagi AVB = 3)", "${img.name}: verification disabled (AVB flags = 3)", "${img.name}: проверка отключена (флаги AVB = 3)"))
        return BytesImage(img.name, data)
    }
}
