package pl.luki.frankenflasher.firmware

import pl.luki.frankenflasher.fastboot.Fastboot
import pl.luki.frankenflasher.fastboot.FastbootException
import pl.luki.frankenflasher.fastboot.ImageSource
import pl.luki.frankenflasher.fastboot.Sparse
import pl.luki.frankenflasher.tr

/** Single-image mode has no implicit erase, slot switch, reboot or USB retry. */
data class SingleImagePlan private constructor(
    private val source: ImageSource,
    private val requested: String,
    private val serial: String,
    private val product: String,
    private val mode: String,
    private val capacity: Long,
    val target: String,
    val size: Long,
    val logical: Boolean,
) {
    fun describe() = buildString {
        appendLine("$product • …${serial.takeLast(4)} • " + if (mode == "yes") "fastbootd" else "bootloader")
        appendLine("${source.name} → $target")
        if (logical && size != capacity) appendLine("resize: $capacity B → $size B")
        else appendLine("$size B")
        if (target == "super") appendLine(tr("Zastąpienie całego układu super.", "Replaces the entire super layout."))
    }

    fun run(fb: Fastboot, progress: (Long, Long) -> Unit) {
        val sparse = Sparse.verify(source, null, minOf(fb.maxDownloadSize(), Fastboot.PIECE_LIMIT), progress)
        if (target == "super") verifySuperImage(source, sparse, null)
        if (read(fb, requested, source) != this)
            throw FastbootException(tr("Zmieniono urządzenie lub cel. Sprawdź plan ponownie.", "Device or target changed. Review again."))
        if (logical && size != capacity) fb.command("resize-logical-partition:$target:$size", 180_000)
        fb.flash(target, source, progress)
    }

    companion object {
        fun read(fb: Fastboot, requested: String, source: ImageSource): SingleImagePlan {
            if (!Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*").matches(requested))
                throw FastbootException("Invalid partition name")
            val serial = fb.getVar("serialno").trim()
            val product = fb.getVar("product").trim()
            val mode = fb.getVar("is-userspace").trim()
            if (!FlashPlan.validId(serial) || !FlashPlan.validId(product) || mode !in setOf("yes", "no"))
                throw FastbootException("Unknown device or mode")
            val target = if (requested.endsWith("_a") || requested.endsWith("_b")) requested
            else when (fb.getVar("has-slot:$requested").trim()) {
                "yes" -> {
                    val slot = fb.getVar("current-slot").trim().removePrefix("_")
                    if (slot != "a" && slot != "b") throw FastbootException("Unknown slot")
                    "${requested}_$slot"
                }
                "no" -> requested
                else -> throw FastbootException("Unknown has-slot:$requested")
            }
            val logical = mode == "yes" && fb.isLogical(target)
            val capacity = FlashPlan.hex(fb.getVar("partition-size:$target"))
            val size = Sparse.imageSize(source)
            if (capacity <= 0L || (!logical && size > capacity) || (target == "super" && size != capacity))
                throw FastbootException("$target: $size B / $capacity B")
            return SingleImagePlan(source, requested, serial, product, mode, capacity, target, size, logical)
        }
    }
}
