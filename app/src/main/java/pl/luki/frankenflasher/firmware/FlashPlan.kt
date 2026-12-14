package pl.luki.frankenflasher.firmware

import pl.luki.frankenflasher.fastboot.ImageSource
import pl.luki.frankenflasher.fastboot.Sparse
import pl.luki.frankenflasher.tr

/**
 * Plan flashu - jedno zrodlo prawdy: okno potwierdzenia pokazuje dokladnie to, co potem wykonuje
 * [FirmwareFlasher.run] (tryb, sloty, co zostanie USUNIETE, AVB, dane, restart). Flasher liczy plan jeszcze raz
 * z telefonu i przerywa, gdy cos sie zmienilo od potwierdzenia (inny slot, inny tryb).
 */
class FlashPlan private constructor(
    val superImage: Boolean,
    /** Telefon A/B (ma sloty). */
    val hasSlots: Boolean,
    /** Aktywny slot "a"/"b"; null - telefon bez slotow albo slotu nie da sie odczytac. */
    val current: String?,
    val switching: Boolean,
    /** Slot docelowy partycji logicznych (i fizycznych, gdy nie oba). */
    val slot: String,
    val physBoth: Boolean,
    val counts: Map<String, Int>,
    val logicalNeed: Long,
    val superSize: Long,
    /** Zajetosc super przez partycje logiczne starego slotu; -1 = nieznana (bootloader ich nie widzi). */
    val oldSlotUse: Long,
    val superEmptyWipe: Boolean,
    val vbmetaOff: Boolean,
    private val opt: FlashOptions,
) {
    /** Powod, dla ktorego flash jest zablokowany (null = mozna). */
    val blocker: String? = if (hasSlots && current == null) tr(
        "Nie moge odczytac aktywnego slotu (current-slot) z telefonu A/B - nie zgaduje slotu. Polacz ponownie i sprawdz Info.",
        "Cannot read the active slot (current-slot) from an A/B phone - not guessing the slot. Reconnect and check Info.",
        "Не удаётся прочитать активный слот (current-slot) телефона A/B - слот не угадываю. Переподключите и проверьте Info.") else null

    /** Stary system (partycje logiczne starego slotu) usuwany na starcie - bez powrotu, jesli flash sie nie uda. */
    val deleteOldNow get() = !superImage && switching && opt.freeOldSlotFirst
    /** Stary slot zostaje, chyba ze nowy system sie obok niego nie zmiesci. */
    val deleteOldIfNoSpace get() = !superImage && switching && !opt.freeOldSlotFirst
    /** Bez przelaczania: partycje logiczne drugiego slotu usuwane (opcja). */
    val deleteOtherSlot get() = !superImage && !switching && hasSlots && opt.deleteOtherSlot && !superEmptyWipe

    fun sameAs(o: FlashPlan) = superImage == o.superImage && hasSlots == o.hasSlots && current == o.current && slot == o.slot

    private fun mb(b: Long) = "%,d MB".format(b shr 20).replace(',', ' ')
    private fun up(s: String?) = s?.uppercase() ?: "-"

    fun describe(): String = buildString {
        val other = if (current == "a") "b" else "a"
        append(tr("PLAN:", "PLAN:", "ПЛАН:"))
        if (blocker != null) {
            append("\n• ").append(tr("Telefon A/B, aktywny slot: nieznany", "A/B phone, active slot: unknown", "Телефон A/B, активный слот: неизвестен"))
            append("\n\n").append(blocker)
            return@buildString
        }
        append("\n• ").append(if (!hasSlots) tr("Telefon bez slotow A/B", "Phone without A/B slots", "Телефон без слотов A/B")
            else tr("Telefon A/B, aktywny slot: ${up(current)}", "A/B phone, active slot: ${up(current)}", "Телефон A/B, активный слот: ${up(current)}"))
        val phys = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER").filter { (counts[it] ?: 0) > 0 && (it == "BOOTLOADER" || when (it) {
            "CRITICAL" -> opt.flashCritical; "EXTRA" -> opt.flashExtra; else -> opt.flashModem }) }.joinToString { "$it ${counts[it]}" }
        val physTo = if (!hasSlots) "" else if (physBoth) tr(" -> OBA sloty (A i B)", " -> BOTH slots (A and B)", " -> ОБА слота (A и B)") else " -> slot ${up(slot)}"
        if (superImage) {
            append("\n• ").append(tr("Tryb: super flasher (SUPER/super.img)", "Mode: super flasher (SUPER/super.img)", "Режим: super flasher (SUPER/super.img)"))
            if (phys.isNotEmpty()) append("\n• ").append(tr("Fizyczne ($phys)$physTo", "Physical ($phys)$physTo", "Физические ($phys)$physTo"))
            append("\n• ").append(tr("super.img NADPISUJE CALY super - partycje logiczne OBU slotow (obecny system znika)",
                "super.img OVERWRITES THE WHOLE super - logical partitions of BOTH slots (the current system is gone)",
                "super.img ПЕРЕЗАПИСЫВАЕТ ВЕСЬ super - логические разделы ОБОИХ слотов (текущая система исчезнет)"))
            if (hasSlots) append("\n• ").append(tr("Aktywny slot po flashu: A", "Active slot after flash: A", "Активный слот после прошивки: A"))
        } else {
            if (switching) append("\n• ").append(tr("Tryb: przelaczenie slotu ${up(current)} -> ${up(slot)}", "Mode: slot switch ${up(current)} -> ${up(slot)}", "Режим: переключение слота ${up(current)} -> ${up(slot)}"))
            else if (hasSlots) append("\n• ").append(tr("Tryb: bez przelaczania, logiczne na slot ${up(slot)}", "Mode: no switch, logical to slot ${up(slot)}", "Режим: без переключения, логические в слот ${up(slot)}"))
            if (phys.isNotEmpty()) append("\n• ").append(tr("Fizyczne ($phys)$physTo", "Physical ($phys)$physTo", "Физические ($phys)$physTo"))
            val n = counts["SYSTEM"] ?: 0
            if (n > 0) {
                append("\n• ").append(tr("Logiczne (SYSTEM $n, ${mb(logicalNeed)})", "Logical (SYSTEM $n, ${mb(logicalNeed)})", "Логические (SYSTEM $n, ${mb(logicalNeed)})"))
                if (hasSlots) append(" -> slot ${up(slot)}")
                if (superSize > 0) append(tr("; super ${mb(superSize)}", "; super ${mb(superSize)}", "; super ${mb(superSize)}"))
                if (superSize > 0 && logicalNeed > superSize - RESERVE) append("\n• ").append(tr("NIE ZMIESCI SIE w super - flash przerwie sie przed zapisem",
                    "WILL NOT FIT in super - the flash stops before writing", "НЕ ПОМЕСТИТСЯ в super - прошивка остановится до записи"))
            }
            if (superEmptyWipe) append("\n• ").append(tr("super_empty.img: CALY uklad super wyczyszczony - partycje logiczne OBU slotow USUNIETE",
                "super_empty.img: the WHOLE super layout wiped - logical partitions of BOTH slots DELETED",
                "super_empty.img: ВСЯ разметка super стёрта - логические разделы ОБОИХ слотов УДАЛЕНЫ"))
            if (deleteOldNow) append("\n• ").append(tr("USUWANE NA STARCIE: partycje logiczne slotu ${up(current)} (obecny system${if (oldSlotUse > 0) ", ${mb(oldSlotUse)}" else ""}) - jesli flash sie nie uda, nie ma do czego wrocic",
                "DELETED AT START: logical partitions of slot ${up(current)} (the current system${if (oldSlotUse > 0) ", ${mb(oldSlotUse)}" else ""}) - if the flash fails there is nothing to go back to",
                "УДАЛЯЮТСЯ В НАЧАЛЕ: логические разделы слота ${up(current)} (текущая система${if (oldSlotUse > 0) ", ${mb(oldSlotUse)}" else ""}) - если прошивка не удастся, возвращаться некуда"))
            if (deleteOldIfNoSpace) {
                val fits = superSize > 0 && oldSlotUse >= 0 && logicalNeed <= superSize - oldSlotUse - RESERVE
                append("\n• ").append(when {
                    fits -> tr("Slot ${up(current)} (obecny system) ZOSTAJE - nowy miesci sie obok", "Slot ${up(current)} (current system) STAYS - the new one fits beside it", "Слот ${up(current)} (текущая система) ОСТАЁТСЯ - новая помещается рядом")
                    oldSlotUse >= 0 && superSize > 0 -> tr("Slot ${up(current)} (obecny system, ${mb(oldSlotUse)}) ZOSTANIE USUNIETY - nowy sie obok nie zmiesci",
                        "Slot ${up(current)} (current system, ${mb(oldSlotUse)}) WILL BE DELETED - the new one does not fit beside it",
                        "Слот ${up(current)} (текущая система, ${mb(oldSlotUse)}) БУДЕТ УДАЛЁН - новая рядом не поместится")
                    else -> tr("Slot ${up(current)} (obecny system) zostaje, chyba ze zabraknie miejsca w super - wtedy zostanie USUNIETY",
                        "Slot ${up(current)} (current system) stays unless super runs out of space - then it is DELETED",
                        "Слот ${up(current)} (текущая система) остаётся, если хватит места в super - иначе будет УДАЛЁН")
                })
            }
            if (deleteOtherSlot) append("\n• ").append(tr("USUWANE: partycje logiczne slotu ${up(other)}", "DELETED: logical partitions of slot ${up(other)}", "УДАЛЯЮТСЯ: логические разделы слота ${up(other)}"))
            if (!switching && hasSlots && physBoth && slot == "a" && current == "b") append("\n• ").append(tr("Aktywny slot po flashu: A", "Active slot after flash: A", "Активный слот после прошивки: A"))
        }
        if (vbmetaOff) append("\n• ").append(tr("vbmeta: weryfikacja AVB wylaczona (flagi 3) - potrzebne dla miksow Franken", "vbmeta: AVB verification disabled (flags 3) - needed for Franken mixes", "vbmeta: проверка AVB отключена (флаги 3) - нужно для миксов Franken"))
        append("\n• ").append(if (opt.wipeData) tr("DANE: WSZYSTKIE DANE na telefonie (zdjecia, aplikacje, konta) zostana USUNIETE", "DATA: ALL DATA on the phone (photos, apps, accounts) will be ERASED", "ДАННЫЕ: ВСЕ ДАННЫЕ на телефоне (фото, приложения, аккаунты) будут СТЁРТЫ")
            else tr("Dane uzytkownika: zostaja", "User data: kept", "Данные пользователя: сохраняются"))
        append("\n• ").append(if (opt.rebootAtEnd) tr("Na koniec restart do systemu - tylko gdy WSZYSTKO sie wgra; przy bledzie telefon zostaje w fastboot",
            "Reboot to system at the end - only if EVERYTHING is flashed; on an error the phone stays in fastboot",
            "В конце перезагрузка в систему - только если прошито ВСЁ; при ошибке телефон остаётся в fastboot")
            else tr("Bez restartu na koniec", "No reboot at the end", "Без перезагрузки в конце"))
    }

    companion object {
        /** Zapas w super na metadane i wyrownanie. */
        const val RESERVE = 8L shl 20

        /** Linie "getvar all" ("partition-size:boot_a: 0x6000000") -> mapa. */
        fun vars(lines: List<String>): Map<String, String> = lines.mapNotNull { l ->
            val i = l.lastIndexOf(':')
            if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
        }.toMap()

        fun hex(v: String?): Long = v?.trim()?.let { t -> if (t.startsWith("0x", true)) t.substring(2).toLongOrNull(16) else t.toLongOrNull() } ?: 0L

        /** Rozmiar po rozwinieciu (sparse -> calkowity rozmiar obrazu). */
        fun imageSize(src: ImageSource): Long = try {
            src.open().use { i ->
                val h = ByteArray(28); var n = 0
                while (n < 28) { val r = i.read(h, n, 28 - n); if (r < 0) break; n += r }
                val bb = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                if (n == 28 && bb.getInt(0) == Sparse.MAGIC) (bb.getInt(16).toLong() and 0xFFFFFFFFL) * bb.getInt(12) else src.size
            }
        } catch (_: Exception) { src.size }

        fun make(fw: FirmwareFolder, opt: FlashOptions, v: Map<String, String>): FlashPlan {
            val cur = v["current-slot"]?.trim()?.removePrefix("_")?.lowercase()?.takeIf { it == "a" || it == "b" }
            val hasSlots = cur != null || v["has-slot:boot"]?.trim() == "yes" || (v["slot-count"]?.trim()?.toIntOrNull() ?: 0) >= 2
            val superImage = opt.useSuperImage && fw["SUPER"].any { it.name.equals("super.img", true) }
            val switching = !superImage && hasSlots && opt.switchSlot && cur != null
            val slot = when {
                superImage -> "a"
                switching -> if (cur == "a") "b" else "a"
                hasSlots && opt.bothSlots -> "a"
                else -> cur ?: "a"
            }
            val physBoth = hasSlots && opt.bothSlots && !switching
            val counts = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER", "SYSTEM").associateWith { fw[it].size }
            val need = if (superImage) 0L else fw["SYSTEM"].sumOf { imageSize(it) }
            val superSize = hex(v["partition-size:super"])
            val logical = v.filter { (k, x) -> k.startsWith("is-logical:") && x == "yes" }.keys.map { it.removePrefix("is-logical:") }
            val oldUse = if (cur == null || logical.isEmpty()) -1L
                else logical.filter { it.endsWith("_$cur") }.sumOf { hex(v["partition-size:$it"]) }
            val superEmpty = !superImage && !switching && opt.useSuperEmpty && fw["SUPER"].any { it.name.equals("super_empty.img", true) }
            val vbmetaOff = opt.disableVbmeta && fw["BOOTLOADER"].any { it.base.startsWith("vbmeta") }
            return FlashPlan(superImage, hasSlots, cur, switching, slot, physBoth, counts, need, superSize, oldUse, superEmpty, vbmetaOff, opt)
        }
    }
}
