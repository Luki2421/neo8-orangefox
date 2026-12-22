package pl.luki.frankenflasher.firmware

import pl.luki.frankenflasher.tr
import pl.luki.frankenflasher.franken.LpMetadata
import pl.luki.frankenflasher.fastboot.RemoteFailure
import pl.luki.frankenflasher.fastboot.Sparse
import pl.luki.frankenflasher.fastboot.SparseResplitter
import pl.luki.frankenflasher.fastboot.TransportFailure
import pl.luki.frankenflasher.fastboot.Fastboot
import pl.luki.frankenflasher.fastboot.FastbootException
import pl.luki.frankenflasher.fastboot.ImageSource

data class FlashOptions(
    var disableVbmeta: Boolean = true,
    var flashCritical: Boolean = true,
    var flashModem: Boolean = true,
    var flashExtra: Boolean = true,
    var useSuperEmpty: Boolean = false,
    var deleteOtherSlot: Boolean = false,
    var rebootAtEnd: Boolean = true,
    var wipeData: Boolean = false,
    var bothSlots: Boolean = true,
    /** Przy zmianie slotu aktywacja nastepuje po wszystkich zapisach. */
    var switchSlot: Boolean = true,
    /** Przy przelaczaniu: zezwol na zaplanowane usuniecie starego slotu (super nie miesci dwoch systemow). */
    var freeOldSlotFirst: Boolean = false,
    /** Super flasher: jesli w SUPER jest super.img - zapis w fastbootd, super jednym obrazem. */
    var useSuperImage: Boolean = true,
    /** Hybrid ZIP i flash_all: recovery.img pomijany przez wszystkie instalatory (zostaje obecne recovery). */
    var keepRecovery: Boolean = true,
    /** Takze lancuch startowy (xbl, tz, abl...): tylko komplet, wymaga CRITICAL + EXTRA. Domyslnie zostaje z telefonu. */
    var flashBootChain: Boolean = false,
)

/** Drugi telefon przestal odpowiadac - dalsze flashowanie nie ma sensu. */
class DeviceHungException(msg: String) : Exception(msg)

class FirmwareFlasher(
    private val fw: FirmwareFolder,
    opt: FlashOptions,
    private val log: (String) -> Unit,
    private val step: (String) -> Unit,
    private val progress: (Long, Long) -> Unit,
    private val reconnect: (Long) -> Fastboot,
) {
    private val options = opt.copy()
    private lateinit var fb: Fastboot
    private lateinit var plan: FlashPlan
    private var bootloader = false
    /** Zaczal sie zapis czegos, z czego telefon korzysta (aktywny slot, super). */
    private var activeTouched = false
    private var attempted = false
    /** Slot, z ktorego telefon wystartuje po restarcie (set_active). */
    private var active: String? = null
    private val saved = mutableListOf<String>()

    private fun reconnectChecked(timeout: Long): Fastboot {
        val next = reconnect(timeout)
        plan.requireConnection(next, userspace = !bootloader, active = active)
        return next
    }

    /** Retry data transfers only. An input read error is not a USB failure. */
    private fun transfer(target: String, image: ImageSource) {
        for (attempt in 1..3) {
            try {
                attempted = true
                fb.flash(target, image, progress)
                saved += target
                log("OK: $target")
                return
            } catch (e: TransportFailure) {
                if (attempt == 3) throw e
                log("USB: $target, ${attempt + 1}/3")
                fb = reconnectChecked(120_000L)
            }
        }
    }

    private fun change(cmd: String, timeout: Long = 60_000L) {
        attempted = true
        log("→ $cmd")
        fb.command(cmd, timeout)
        log("OK: $cmd")
    }

    private fun activate(slot: String) {
        change("set_active:$slot", 30_000L)
        active = slot
    }

    private fun validatePlan(confirmed: FlashPlan): FlashPlan {
        val actual = FlashPlan.read(fb, fw, options)
        actual.blocker?.let { throw FastbootException(it) }
        if (!actual.sameAs(confirmed)) throw FastbootException(tr(
            "Telefon, obrazy lub plan zmieniły się. Sprawdź plan ponownie.",
            "Device, images or options changed. Review the plan again."))
        return actual
    }

    /** No state-changing commands until all inputs and the approved plan have been checked. */
    fun run(initial: Fastboot, confirmed: FlashPlan, dryRun: Boolean = false) {
        check(!::plan.isInitialized) { "One flash per session" }
        fb = initial
        confirmed.blocker?.let { throw FastbootException(it) }
        plan = validatePlan(confirmed)
        active = plan.current
        val max = minOf(Fastboot.PIECE_LIMIT, fb.maxDownloadSize())
        val patched = mutableMapOf<DocImage, ImageSource>()
        for (file in plan.images) {
            step(tr("Sprawdzanie: ${file.name}", "Checking: ${file.name}"))
            val expected = fw.hashes[file.base]
            val sparse = Sparse.verify(file, expected, max, progress)
            if (file === plan.superFile)
                verifySuperImage(file, sparse, if (plan.hasSlots) "system_${plan.slot}" else "system")
            log("${file.name}: ${file.size} B, SHA-256 " + (if (expected != null) "OK" else "—"))
            if (plan.disableVbmeta && file.base.startsWith("vbmeta") && plan.physical.any { it.file === file })
                patched[file] = patchVbmeta(file)
        }
        plan.emptyFile?.let { if (it.size > max) throw FastbootException("super_empty.img > max-download-size") }
        validatePlan(confirmed)
        if (dryRun) return
        try {
            if (plan.cancelSnapshot) {
                activeTouched = true
                change("snapshot-update:cancel")
                if (fb.getVar("snapshot-update-status").trim() != "none")
                    throw FastbootException("OTA: snapshot-update-status != none")
                // Cancellation can change the logical layout. Require a fresh inventory and confirmation.
                step(tr("Anulowano aktualizację OTA. Sprawdź nowy plan przed zapisem.",
                    "OTA cancelled. Review the updated plan before writing."))
                return
            }
            val deferred = mutableListOf<Pair<String, ImageSource>>()
            val first = plan.firstPass
            for ((i, write) in plan.physical.withIndex()) {
                if (i == first) {
                    // przerwany zapis aktywnego slotu nie moze zostawic telefonu z niepelnym lancuchem startowym
                    if (plan.chainWritten && first > 0) plan.inactive?.let { activate(it) }
                    activeTouched = true
                }
                step("fastbootd: ${write.target}")
                val image = patched[write.file] ?: write.file
                try { transfer(write.target, image) }
                catch (e: RemoteFailure) {
                    if (e.cmd != "flash:${write.target}" || !e.reason.contains("not permitted", true)) throw e
                    // restart z czescia lancucha startowego moglby skonczyc sie w trybie 9008
                    if (write.chain) throw FastbootException(tr("fastbootd nie pozwala zapisać ${write.target}, a łańcuch startowy wgrywam tylko w całości.",
                        "fastbootd refuses ${write.target}; the boot chain is flashed only as a full set.",
                        "fastbootd не разрешает запись ${write.target}, а цепочка загрузки прошивается только целиком."))
                    deferred += write.target to image
                    log("${write.target} → bootloader")
                }
            }
            if (active != plan.current) plan.current?.let { activate(it) }
            activeTouched = true

            plan.superFile?.let {
                step("super.img")
                transfer("super", it)
            }
            plan.emptyFile?.let {
                step("super_empty.img")
                attempted = true
                fb.downloadThen(it, "update-super:super:wipe", 180_000, progress)
                log("OK: update-super:super:wipe")
            }
            // Never infer permission to erase a slot from an error message.
            for (name in plan.delete) change("delete-logical-partition:$name")
            for (write in plan.logical) {
                val name = write.target
                step("fastbootd: $name")
                val op = if (fb.isLogical(name)) "resize" else "create"
                change("$op-logical-partition:$name:${write.size}", 180_000L)
                transfer(name, write.file)
            }

            if (deferred.isNotEmpty()) {
                step(tr("Restart do bootloadera", "Rebooting to bootloader"))
                change("reboot-bootloader", 30_000L)
                bootloader = true
                fb = reconnectChecked(180_000L)
                for ((name, image) in deferred) {
                    step("bootloader: $name")
                    transfer(name, image)
                }
            }
            val count = plan.physical.size + plan.logical.size + (if (plan.superFile != null) 1 else 0)
            if (saved.isEmpty() || saved.size != count) throw FastbootException("Incomplete write: ${saved.size}/$count")
            if (plan.wipeData) {
                for (p in listOf("metadata", "userdata")) {
                    step(tr("Czyszczenie $p", "Wiping $p", "Очистка $p"))
                    change("erase:$p", 600_000L)
                }
            }
            if (plan.hasSlots && (plan.slot != plan.current || plan.superFile != null)) activate(plan.slot)
            if (plan.rebootAtEnd) change("reboot", 30_000L)
            step(tr("Gotowe. Zapisano $count partycji.", "Done. Flashed $count partitions.", "Готово. Записано разделов: $count."))
        } catch (e: Exception) {
            if (attempted) {
                log(tr("Przerwano. Potwierdzone zapisy: ", "Stopped. Confirmed writes: ") + saved.joinToString().ifEmpty { "—" })
                val done = plan.inactive
                log(when {
                    !activeTouched && plan.hasSlots -> tr("Aktywny slot ${plan.current} i system bez zmian - telefon uruchomi się jak wcześniej.",
                        "Active slot ${plan.current} and the system are untouched - the phone boots as before.",
                        "Активный слот ${plan.current} и система не изменены - телефон загрузится как раньше.")
                    active != null && active == done && active != plan.current -> tr(
                        "Slot $done kompletny i aktywny, slot ${plan.current} zapisany częściowo. Nie uruchamiaj systemu - podłącz telefon i wgraj jeszcze raz.",
                        "Slot $done is complete and active, slot ${plan.current} is partly written. Do not boot the system - connect the phone and flash again.",
                        "Слот $done полный и активный, слот ${plan.current} записан частично. Не запускайте систему - подключите телефон и прошейте снова.")
                    else -> tr("Sprawdź stan telefonu przed uruchomieniem systemu.", "Check device state before booting.")
                })
            }
            throw e
        }
    }

    /** Odpowiednik --disable-verity --disable-verification: flagi AVB (offset 120, big-endian) |= 3. */
    private fun patchVbmeta(img: DocImage): ImageSource {
        val data = img.open().use { it.readBytes() }
        if (data.size < 124 || String(data, 0, 4, Charsets.US_ASCII) != "AVB0") {
            throw FastbootException("${img.name}: invalid AVB0 header")
        }
        data[123] = (data[123].toInt() or 0x03).toByte()
        log(tr("${img.name}: weryfikacja wylaczona (flagi AVB = 3)", "${img.name}: verification disabled (AVB flags = 3)", "${img.name}: проверка отключена (флаги AVB = 3)"))
        return BytesImage(img.name, data)
    }
}

internal fun verifySuperImage(file: ImageSource, sparse: SparseResplitter?, target: String?) {
    val prefix = file.open().use { input ->
        sparse?.readPrefix(input, 1 shl 20) ?: ByteArray(minOf(file.size, 1L shl 20).toInt()).also {
            java.io.DataInputStream(input).readFully(it)
        }
    }
    LpMetadata.validateSuper(prefix, sparse?.rawSize ?: file.size, target)
}
