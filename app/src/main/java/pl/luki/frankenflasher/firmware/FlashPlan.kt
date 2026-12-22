package pl.luki.frankenflasher.firmware

import pl.luki.frankenflasher.fastboot.Fastboot
import pl.luki.frankenflasher.fastboot.FastbootException
import pl.luki.frankenflasher.fastboot.RemoteFailure
import pl.luki.frankenflasher.fastboot.Sparse
import pl.luki.frankenflasher.franken.BootChain
import pl.luki.frankenflasher.tr

/** All choices, targets and removals are resolved before showing the dialog. */
class FlashPlan private constructor(
    private val source: FirmwareFolder,
    private val options: FlashOptions,
    private val device: Device,
    val slot: String,
    val fitsBeside: Boolean,
    val physical: List<Write>,
    val logical: List<Write>,
    val superFile: DocImage?,
    val emptyFile: DocImage?,
    val delete: List<String>,
    val cancelSnapshot: Boolean,
    val blocker: String?,
    /** Lancuch startowy pakietu; [chainWritten] - jest w [physical], inaczej zostaje ten z telefonu. */
    private val chain: List<String>,
    val chainWritten: Boolean,
    private val chainArb: Int?,
) {
    data class Write(val file: DocImage, val target: String, val size: Long, val capacity: Long = 0, val chain: Boolean = false)
    private data class Device(
        val product: String, val serial: String, val current: String?, val ab: Boolean,
        val superSize: Long, val logicalSizes: Map<String, Long>, val snapshot: String,
    )
    val current get() = device.current
    val hasSlots get() = device.ab
    val wipeData get() = options.wipeData
    val rebootAtEnd get() = options.rebootAtEnd
    val disableVbmeta get() = options.disableVbmeta
    /** Slot, z ktorego telefon teraz nie korzysta; [firstPass] - ile pierwszych zapisow [physical] go dotyczy. */
    val inactive get() = when (current) { "a" -> "b"; "b" -> "a"; else -> null }
    val firstPass get() = if (inactive == null) 0 else physical.count { it.target.endsWith("_$inactive") }
    val images get() = (physical.map { it.file } + logical.map { it.file } + listOfNotNull(superFile, emptyFile)).distinct()

    fun sameAs(other: FlashPlan) =
        source === other.source && options == other.options && device == other.device &&
        slot == other.slot && physical == other.physical && logical == other.logical &&
        superFile === other.superFile && emptyFile === other.emptyFile && delete == other.delete &&
        cancelSnapshot == other.cancelSnapshot && blocker == other.blocker && chainWritten == other.chainWritten

    /**
     * Ten sam telefon, tryb i [active] slot po ponownym polaczeniu. Telefon rozpoznaje numer seryjny: "product" w
     * bootloaderze to nazwa z kompilacji ABL (np. canoe), a w fastbootd kod urzadzenia (RE6402L1) - tych dwoch
     * nie wolno porownywac ze soba.
     */
    fun requireConnection(fb: Fastboot, userspace: Boolean, active: String? = current) {
        val mode = if (userspace) "yes" else "no"
        if (fb.getVar("serialno").trim() != device.serial || fb.getVar("is-userspace").trim() != mode ||
            (userspace && fb.getVar("product").trim() != device.product) ||
            (hasSlots && normalize(fb.getVar("current-slot")) != active))
            throw DeviceHungException(tr("Zmieniono telefon, slot lub tryb. Przerwano.", "Device, slot or mode changed. Stopped."))
    }

    fun describe() = buildString {
        appendLine("${device.product} • …${device.serial.takeLast(4)} • fastbootd")
        if (blocker != null) {
            append(blocker)
            return@buildString
        }
        if (cancelSnapshot) {
            appendLine(tr("Wykryto aktualizację OTA. Ten krok wyłącznie anuluje OTA. Następnie ponownie otwórz plan.",
                "Pending OTA. This step only cancels it. Reopen the plan before flashing."))
            return@buildString
        }
        if (hasSlots) appendLine(tr("Slot aktywny: $current → docelowy: $slot", "Active slot: $current → target: $slot"))
        if (superFile != null || emptyFile != null) appendLine(tr(
            "Nadpisanie układu super. Obecny system zostanie usunięty.",
            "Replace the super layout. The current OS will be deleted.",
            "Замена разметки super. Текущая система будет удалена."))
        if (delete.isNotEmpty()) appendLine(tr("USUWANE: ", "DELETE: ", "УДАЛЕНИЕ: ") + delete.joinToString())
        if (hasSlots && delete.any { it.endsWith("_$current") })
            appendLine(tr("Usunięcie obejmuje aktywny slot. Powrót może być niemożliwy.",
                "Includes the active slot. Rollback may be impossible."))
        if (fitsBeside) appendLine(tr("Zachowaj partycje logiczne slotu $current. Przy braku miejsca przerwij.",
            "Keep logical partitions on $current. Stop if space runs out."))
        if (chainWritten) {
            appendLine(tr("ŁAŃCUCH STARTOWY: ${chain.size} obrazów (${BootChain.short(chain)}), ARB $chainArb",
                "BOOT CHAIN: ${chain.size} images (${BootChain.short(chain)}), ARB $chainArb",
                "ЦЕПОЧКА ЗАГРУЗКИ: образов: ${chain.size} (${BootChain.short(chain)}), ARB $chainArb"))
            appendLine(tr("Fastboot nie pokazuje ARB telefonu. Jeśli jest wyższy niż $chainArb, telefon nie wstanie (tryb 9008). Jeśli niższy, wzrośnie na stałe.",
                "Fastboot does not show the phone's ARB. If it is higher than $chainArb, the phone will not boot (9008 mode). If lower, it is raised for good.",
                "Fastboot не показывает ARB телефона. Если он выше $chainArb, телефон не загрузится (режим 9008). Если ниже - повысится навсегда."))
        } else if (chain.isNotEmpty()) appendLine(tr("Łańcuch startowy (${chain.size}: ${BootChain.short(chain, 3)}): bez zmian. Telefon powinien mieć już firmware tej samej wersji.",
            "Boot chain (${chain.size}: ${BootChain.short(chain, 3)}): unchanged. The phone should already run firmware of the same version.",
            "Цепочка загрузки (${chain.size}: ${BootChain.short(chain, 3)}): без изменений. В телефоне уже должна быть прошивка той же версии."))
        if (firstPass in 1 until physical.size) appendLine(tr("Kolejność: najpierw slot $inactive (nieaktywny), potem $current",
            "Order: slot $inactive (inactive) first, then $current", "Порядок: сначала слот $inactive (неактивный), затем $current"))
        if (disableVbmeta && physical.any { it.file.base.startsWith("vbmeta") })
            appendLine(tr("Wyłączenie weryfikacji AVB", "Disable AVB verification", "Отключить проверку AVB"))
        appendLine(if (wipeData) tr("KASOWANIE WSZYSTKICH DANYCH (metadata + userdata)", "ERASE ALL DATA (metadata + userdata)", "УДАЛИТЬ ВСЕ ДАННЫЕ (metadata + userdata)")
            else tr("Dane użytkownika: bez czyszczenia", "User data: no wipe", "Данные пользователя: без очистки"))
        appendLine(if (rebootAtEnd) tr("Restart po sukcesie", "Reboot after success", "Перезагрузка после успеха")
            else tr("Bez restartu", "No reboot", "Без перезагрузки"))
        appendLine(tr("Źródła z sumą SHA-256: ", "Sources with SHA-256: ") + "${images.count { it.base in source.hashes }}/${images.size}")
        appendLine(tr("Zapis:", "Write:", "Запись:"))
        physical.forEach { appendLine("${it.file.name} → ${it.target}") }
        superFile?.let { appendLine("${it.name} → super") }
        emptyFile?.let { appendLine("${it.name} → super (wipe)") }
        logical.forEach { appendLine("${it.file.name} → ${it.target}") }
    }

    companion object {
        const val RESERVE = 8L shl 20
        private val slotSuffix = Regex("_[ab]$")
        private val validName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")
        private fun normalize(value: String?) = value?.trim()?.removePrefix("_")?.lowercase()?.takeIf { it == "a" || it == "b" }
        internal fun validId(value: String) = value.isNotBlank() && value.lowercase() !in setOf("unknown", "none", "null", "-") && value.any { it != '0' }

        fun vars(lines: List<String>) = lines.mapNotNull { line ->
            val i = line.lastIndexOf(':')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
        }.toMap()
        fun hex(v: String?) = v?.trim()?.let { if (it.startsWith("0x", true)) it.drop(2).toLongOrNull(16) else it.toLongOrNull() } ?: 0L

        private fun firmware(fw: FirmwareFolder, opt: FlashOptions) = buildList {
            fun group(g: String, l: List<DocImage> = fw[g]) = l.forEach { add(g to it) }
            if (opt.flashCritical) group("CRITICAL")
            if (opt.flashExtra) group("EXTRA")
            if (opt.flashModem) group("MODEM")
            group("BOOTLOADER", fw["BOOTLOADER"].sortedBy { it.base.startsWith("vbmeta") })
        }.filter { !BootChain.ignored(it.second.base) }

        /** Lancuch startowy tylko na zyczenie i tylko razem z cala reszta firmware. */
        private fun withChain(opt: FlashOptions) = opt.flashBootChain && opt.flashCritical && opt.flashExtra
        private fun selected(fw: FirmwareFolder, opt: FlashOptions) =
            firmware(fw, opt).filter { (g, f) -> withChain(opt) || !BootChain.contains(g, f.base) }

        /** Both the dialog and executor use the same read-only inventory. */
        fun read(fb: Fastboot, fw: FirmwareFolder, opt: FlashOptions): FlashPlan {
            val v = vars(fb.getVarAll()).toMutableMap()
            fun query(k: String) {
                if (v[k].isNullOrBlank()) try { v[k] = fb.getVar(k).trim() } catch (_: RemoteFailure) { /* unavailable */ }
            }
            listOf("serialno", "product", "current-slot", "has-slot:boot", "slot-count", "is-userspace",
                "partition-size:super", "snapshot-update-status").forEach(::query)
            val ab = normalize(v["current-slot"]) != null
            for ((_, file) in selected(fw, opt)) {
                val b = file.base
                if (!validName.matches(b)) throw FastbootException("Invalid partition: $b")
                if (ab && !slotSuffix.containsMatchIn(b)) query("has-slot:$b")
                if (ab && v["has-slot:$b"] == "yes") {
                    query("partition-size:${b}_a")
                    query("partition-size:${b}_b")
                } else query("partition-size:$b")
            }
            v.filter { it.key.startsWith("is-logical:") && it.value == "yes" }.keys.forEach {
                query("partition-size:" + it.substringAfter(':'))
            }
            return make(fw, opt, v)
        }

        fun make(fw: FirmwareFolder, opt: FlashOptions, v: Map<String, String>): FlashPlan {
            val o = opt.copy()
            val cur = normalize(v["current-slot"])
            val ab = cur != null || v["has-slot:boot"] == "yes" || (v["slot-count"]?.toIntOrNull() ?: 0) >= 2
            val superFile = fw["SUPER"].firstOrNull { o.useSuperImage && it.name.equals("super.img", true) }
            val switching = superFile == null && ab && o.switchSlot && cur != null
            val slot = when {
                superFile != null -> "a"
                switching -> if (cur == "a") "b" else "a"
                ab && o.bothSlots -> "a"
                else -> cur ?: "a"
            }
            val other = if (slot == "a") "b" else "a"
            val both = ab && o.bothSlots && !switching
            val empty = fw["SUPER"].firstOrNull { superFile == null && !switching && o.useSuperEmpty && it.name.equals("super_empty.img", true) }
            val live = v.filter { it.key.startsWith("is-logical:") && it.value == "yes" }.keys
                .map { it.substringAfter(':') }.filterNot { it.endsWith("-cow") }
                .associateWith { v["partition-size:$it"]?.let { n ->
                    if (n.startsWith("0x", true)) n.drop(2).toLongOrNull(16) else n.toLongOrNull()
                } ?: -1L }
            val d = Device(v["product"].orEmpty().trim(), v["serialno"].orEmpty().trim(), cur, ab,
                hex(v["partition-size:super"]), live, v["snapshot-update-status"].orEmpty().lowercase())
            val physical = mutableListOf<Write>()
            val logical = mutableListOf<Write>()
            var problem: String? = null
            fun reject(reason: String) { if (problem == null) problem = reason }
            val chainOn = withChain(o)
            val chain = firmware(fw, o).filter { (g, f) -> BootChain.contains(g, f.base) }.map { it.second }
            val missing = fw.missing.filterNot { BootChain.optional(it, chainOn) }
            if (missing.isNotEmpty()) reject(tr("Niepełny pakiet: ", "Incomplete package: ") + missing.joinToString())
            if (chainOn) BootChain.problem(chain.map { it.base }, fw.aside) { n -> chain.firstOrNull { BootChain.plain(it.base) == n }?.let { fw.arb(it) } }
                ?.let { reject(it) }
            if (!validId(d.product) || !validId(d.serial)) reject(tr("Nie można rozpoznać telefonu.", "Cannot identify device."))
            if (v["is-userspace"] != "yes") reject(tr("Wymagany fastbootd", "fastbootd required"))
            if (ab && cur == null || !ab && v["has-slot:boot"] != "no" && v["slot-count"] != "0")
                reject(tr("Nieznany układ slotów lub aktywny slot.", "Unknown slot layout or active slot."))
            if (d.superSize <= 0L) reject(tr("Nieznany rozmiar super.", "Unknown super size."))
            if (ab && d.snapshot !in setOf("none", "merging", "snapshotted"))
                reject(tr("Nieznany stan aktualizacji OTA.", "Unknown snapshot update status."))
            if (fw["SUPER"].groupBy { it.name.lowercase() }.any { it.value.size > 1 }) reject("Duplicate SUPER image")
            val targets = mutableSetOf<String>()
            fun checkName(b: String) {
                val plain = b.replace(slotSuffix, "")
                if (!validName.matches(b) || plain.lowercase() in setOf("userdata", "metadata", "super", "super_empty"))
                    reject("Invalid firmware target: $b")
                if (slotSuffix.containsMatchIn(b) && (!ab || !b.endsWith("_$slot")))
                    reject(tr("Sufiks nie pasuje do slotu: $b", "Conflicting slot suffix: $b"))
            }
            for ((g, img) in selected(fw, o)) {
                val b = img.base
                checkName(b)
                val names = when {
                    !ab || slotSuffix.containsMatchIn(b) || v["has-slot:$b"] == "no" -> listOf(b)
                    v["has-slot:$b"] == "yes" -> if (both) listOf("${b}_a", "${b}_b") else listOf("${b}_$slot")
                    else -> { reject("Unknown has-slot:$b"); emptyList() }
                }
                val bytes = Sparse.imageSize(img)
                for (name in names) {
                    if (!targets.add(name) || name in live) reject("Ambiguous target: $name")
                    val capacity = hex(v["partition-size:$name"])
                    if (capacity <= 0) reject(tr("Telefon nie ma partycji $name (obraz ${img.name}). Usuń ten plik z folderu firmware albo wybierz firmware tego telefonu.",
                        "The phone has no partition $name (image ${img.name}). Remove the file from the firmware folder or pick firmware for this phone.",
                        "В телефоне нет раздела $name (образ ${img.name}). Удалите файл из папки прошивки или выберите прошивку для этого телефона."))
                    else if (bytes > capacity) reject(tr("$name: obraz ma $bytes B, partycja $capacity B", "$name: image is $bytes B, partition $capacity B", "$name: образ $bytes Б, раздел $capacity Б"))
                    physical += Write(img, name, bytes, capacity, BootChain.contains(g, b))
                }
            }
            // oba sloty: caly nieaktywny przed pierwszym zapisem do aktywnego (partycje bez slotow razem z aktywnym)
            if (ab && cur != null) physical.sortBy { if (it.target.endsWith(if (cur == "a") "_b" else "_a")) 0 else 1 }
            if (superFile != null) {
                val bytes = Sparse.imageSize(superFile)
                if (bytes != d.superSize) reject("super.img: $bytes B ≠ ${d.superSize} B")
            } else {
                for (img in fw["SYSTEM"]) {
                    val b = img.base
                    checkName(b)
                    val target = if (!ab || slotSuffix.containsMatchIn(b)) b else "${b}_$slot"
                    if (!targets.add(target)) reject("Duplicate target: $target")
                    logical += Write(img, target, Sparse.imageSize(img))
                }
                val baseNames = logical.map { it.target.replace(slotSuffix, "") }.toSet()
                if ("system" !in baseNames) reject(tr("Brak system.img lub super.img. Użyj trybu pojedynczego obrazu.",
                    "Missing system.img or super.img. Use single-image mode."))
                val required = live.filter { (name, size) -> size != 0L && (!ab || name.endsWith("_$cur")) }
                    .keys.map { it.replace(slotSuffix, "") }.filter { it in setOf("system", "system_ext", "vendor", "product", "odm", "vendor_dlkm", "odm_dlkm", "system_dlkm") }
                if (!baseNames.containsAll(required)) reject("Missing SYSTEM: ${(required - baseNames).joinToString()}")
            }
            if (superFile == null && live.values.any { it < 0L })
                reject(tr("Nieznany rozmiar partycji logicznej.", "Unknown logical partition size."))
            val old = live.filterKeys { it.endsWith("_$cur") }
            val known = old.isNotEmpty() && old.values.all { it >= 0L }
            fun sum(sizes: Collection<Long>) = sizes.fold(0L) { total, n -> Math.addExact(total, n) }
            val need = sum(logical.map { it.size })
            if (superFile == null && need > d.superSize - RESERVE) reject("SYSTEM: $need B / super: ${d.superSize} B")
            val room = d.superSize - RESERVE - (logical.size + old.size) * (1L shl 20)
            val fits = switching && known && need <= room - sum(old.values)
            val clearOld = switching && known && !fits && o.freeOldSlotFirst
            if (switching && !known) reject(tr("Brak pełnego odczytu starego slotu.", "Cannot measure the current slot."))
            if (switching && known && !fits && !clearOld) reject(tr(
                "Za mało miejsca na oba systemy. Sprawdź opcję usunięcia starego slotu.",
                "Not enough space for both systems. Review the old slot removal option."))
            val clearOther = !switching && ab && o.deleteOtherSlot
            val delete = if (superFile != null || empty != null) emptyList() else live.keys.filter { name ->
                logical.any { it.target == name } ||
                    ((clearOld || clearOther) && name.endsWith("_$other"))
            }.sorted()
            if (delete.any { !validName.matches(it) }) reject("Invalid logical partition name")
            return FlashPlan(fw, o, d, slot, fits, physical.toList(), logical.toList(), superFile, empty, delete,
                d.snapshot == "merging" || d.snapshot == "snapshotted", problem, chain.map { it.base }, chainOn && chain.isNotEmpty(),
                if (chainOn) chain.firstOrNull { BootChain.plain(it.base) == "xbl_config" }?.let { fw.arb(it) } else null)
        }
    }
}
