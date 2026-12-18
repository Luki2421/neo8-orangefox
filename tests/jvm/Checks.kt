import pl.luki.frankenflasher.I18n
import pl.luki.frankenflasher.firmware.*
import pl.luki.frankenflasher.fastboot.*
import pl.luki.frankenflasher.usb.UsbFastbootTransport
import pl.luki.frankenflasher.franken.CilGenfs
import pl.luki.frankenflasher.franken.HybridZip
import pl.luki.frankenflasher.franken.SuperBuilder
import pl.luki.frankenflasher.franken.SuperFlasher
import pl.luki.frankenflasher.franken.SparseRaw
import java.nio.file.Files
import kotlin.system.exitProcess

private fun image(name: String, data: ByteArray = ByteArray(4096) { 41 }, size: Long = data.size.toLong()) =
    DocImage("$name.img", size, null) { data.inputStream() }
private fun folder(vararg entries: Pair<String, DocImage>) =
    FirmwareFolder(entries.groupBy({ it.first }, { it.second }))
private fun vars(slot: String = "a") = mutableMapOf(
    "product" to "test", "serialno" to "sim-1", "current-slot" to slot, "slot-count" to "2",
    "is-userspace" to "yes", "max-download-size" to "0x1000000", "has-slot:boot" to "yes",
    "has-slot:modem" to "yes", "partition-size:boot_a" to "8192", "partition-size:boot_b" to "8192",
    "partition-size:modem_a" to "8192", "partition-size:modem_b" to "8192",
    "partition-size:super" to "67108864", "is-logical:system_$slot" to "yes",
    "partition-size:system_$slot" to "16777216", "snapshot-update-status" to "none")
// Build small synthetic super images using the project’s own LP metadata and sparse tools.
private fun superImages(): Pair<DocImage, DocImage> {
    val tmp = Files.createTempDirectory("franken-jvm-").toFile()
    try {
        val sys = tmp.resolve("system.img").apply { writeBytes(ByteArray(4096) { 42 }) }
        val sparse = tmp.resolve("super.img")
        val raw = tmp.resolve("raw.img")
        SuperBuilder({}).build(mapOf("system" to sys), "test_group", 4L shl 20, 8L shl 20, sparse)
        SparseRaw.toRaw(sparse, raw)
        require(raw.length() == 8L shl 20)
        return image("super", sparse.readBytes()) to image("super", raw.readBytes())
    } finally { tmp.deleteRecursively() }
}
private fun superVars(slot: String = "a") = vars(slot).apply { this["partition-size:super"] = "8388608" }

private class Scenario(
    val fw: FirmwareFolder,
    val opt: FlashOptions = FlashOptions(),
    val v: MutableMap<String, String> = vars(),
    respond: (String) -> String? = { null }
) {
    val usb = UsbFastbootTransport(v, respond)
    val fb = Fastboot(usb) {}
    val plan = FlashPlan.make(fw, opt, v)
    val before = plan.describe()
    val ops get() = usb.commands.filterNot { it.startsWith("getvar:") || it.startsWith("download:") }
    val steps = mutableListOf<String>()
    var exception: Exception? = null
    fun run(reconnect: (Long) -> Fastboot = { error("Unexpected reconnect") }): Scenario {
        try {
            FirmwareFlasher(fw, opt, {}, { steps.add(it) }, { _, _ -> }, reconnect).run(fb, plan)
        } catch (e: FastbootException) { exception = e }
        catch (e: DeviceHungException) { exception = e }
        catch (e: java.io.IOException) { exception = e }
        return this
    }
    fun trace() = "ops=$ops | " + (exception?.message ?: steps.lastOrNull() ?: "-")
}
private var count = 0
private var fails = 0
private fun checkCase(id: String, ok: Boolean, info: String) {
    count++
    if (!ok) fails++
    println((if (ok) "OK   " else "FAIL ") + id + " | " + info)
}
fun main() {
    I18n.lang = "pl"
    val normal = folder("BOOTLOADER" to image("boot"), "SYSTEM" to image("system"))
    val modem = folder("MODEM" to image("modem"), "SYSTEM" to image("system"))
    val (compact, raw) = superImages()
    val sup = folder("MODEM" to image("modem"), "SUPER" to compact)
    run {
        val s = Scenario(normal).run()
        checkCase("A01 normalny A -> B", s.exception == null && s.ops.filter { it.startsWith("flash:") || it.startsWith("set_active:") || it == "reboot" } ==
            listOf("flash:boot_b", "flash:system_b", "set_active:b", "reboot") && s.usb.transfers.all { it.contentEquals(ByteArray(4096) { 41 }) }, s.trace())
    }
    run {
        val s = Scenario(normal, v = vars().apply { remove("current-slot") }).run()
        checkCase("A02 A/B bez odczytu slotu", s.plan.blocker != null && s.ops.none { it.startsWith("flash:") || it.startsWith("set_active:") }, s.trace())
    }
    run {
        val s = Scenario(normal, v = vars().apply { this["partition-size:boot_b"] = "1024" }).run()
        checkCase("A03 za duży boot, brak polecenia flash", s.exception != null && s.ops.none { it.startsWith("flash:") }, s.trace())
    }
    run {
        val s = Scenario(sup, v = superVars()).run()
        checkCase("A04 zgodny sparse super", s.exception == null && "flash:super" in s.ops && s.ops.lastOrNull() == "reboot", s.trace())
    }
    run {
        val s = Scenario(sup, v = vars()).run()
        checkCase("A05 niezgodny rozmiar super", s.exception != null && s.ops.none { it.startsWith("flash:") }, s.trace())
    }
    run {
        val s = Scenario(normal) { if (it == "flash:system_b") "FAILwrite error" else null }.run()
        checkCase("A06 błąd zapisu system_b przy zachowaniu A", s.exception != null && s.ops.none { it == "reboot" || it.startsWith("set_active:") || it.endsWith(":system_a") }, s.trace())
    }
    run {
        val s = Scenario(folder("SUPER" to compact), v = superVars().apply { this["max-download-size"] = "524288" }).run()
        val plan = s.usb.transfers
        checkCase("A07 podział sparse 512 KiB", s.exception == null && plan.size > 1 && plan.all { it.size <= 524288 && Sparse.isSparse(it.inputStream()) },
            "rozmiary=" + plan.map { it.size } + " | " + s.trace())
    }
    run {
        val opt = FlashOptions()
        val s = Scenario(normal, opt) { cmd ->
            if (cmd == "flash:system_b") opt.wipeData = true
            null
        }.run()
        checkCase("B01 zmiana wipe po zatwierdzeniu", s.exception == null && "reboot" in s.ops && s.ops.none { it.startsWith("erase:") },
            "przed=" + s.before.lineSequence().firstOrNull { "Dane" in it } + " | " + s.trace())
    }
    run {
        val s = Scenario(folder(), v = vars().apply { remove("partition-size:super") }).run()
        checkCase("B02 pusty folder, rozmiar super nieznany", s.ops.isEmpty() && (s.plan.blocker != null || s.exception != null), s.trace())
    }
    run {
        val s = Scenario(folder("BOOTLOADER" to image("boot")), v = vars().apply { remove("partition-size:super") }).run()
        checkCase("B03 tylko boot, bez SYSTEM", s.ops.none { it.startsWith("delete-") || it.startsWith("set_active:") }, s.trace())
    }
    run {
        val s = Scenario(normal) { if (it.startsWith("create-logical-partition:")) "FAILNot enough space" else null }
        require(s.plan.fitsBeside)
        s.run()
        checkCase("B04 plan zachowuje A, brak miejsca w trakcie", "delete-logical-partition:system_a" !in s.ops, s.trace())
    }
    run {
        val s = Scenario(normal, FlashOptions(switchSlot = false, bothSlots = true, useSuperEmpty = false, deleteOtherSlot = true), vars("b")).run()
        val announced = s.before.lineSequence().firstOrNull { "USUWANE:" in it } ?: "-"
        checkCase("B05 aktywny B, fizyczne A+B, logiczne A", s.exception == null && "system_b" in announced && s.ops.filter { it.startsWith("delete-") } == listOf("delete-logical-partition:system_b"), "przed=$announced | " + s.trace())
    }
    run {
        val s = Scenario(modem, FlashOptions(wipeData = true)) { if (it == "flash:modem_b") "FAILwrite error" else null }.run()
        checkCase("B06 błąd modemu, włączone czyszczenie", s.ops.none { it.startsWith("erase:") || it == "reboot" }, s.trace())
    }
    run {
        val s = Scenario(sup, FlashOptions(wipeData = true), superVars("b")) { if (it == "flash:modem_a") "FAILwrite error" else null }.run()
        checkCase("B07 błąd modemu w trybie super", s.ops.none { it.startsWith("set_active:") || it.startsWith("erase:") || it == "reboot" }, s.trace())
    }
    run {
        val s = Scenario(normal)
        s.v["current-slot"] = "b"
        s.run()
        checkCase("B08 zmiana slotu przed wykonaniem", s.exception != null && s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(normal)
        s.v["serialno"] = "sim-2"
        s.v["product"] = "other"
        s.run()
        checkCase("B09 zmiana urządzenia, ten sam układ partycji", s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(folder("BOOTLOADER" to image("boot_a"), "SYSTEM" to image("system"))).run()
        checkCase("B10 cel B, jawna nazwa boot_a.img", "flash:boot_a" !in s.ops, "cel=" + s.plan.slot + " | " + s.trace())
    }
    run {
        val replacement = UsbFastbootTransport(vars().apply { this["serialno"] = "sim-2"; this["product"] = "other" })
        val s = Scenario(normal) { if (it == "flash:boot_b") throw java.io.IOException("USB disconnected") else null }
        s.run { Fastboot(replacement) {} }
        val sent = replacement.commands.filterNot { it.startsWith("getvar:") }
        checkCase("B11 inny telefon po utracie USB", sent.isEmpty(), "drugi telefon=$sent | " + s.trace())
    }
    run {
        val s = Scenario(folder()).run()
        checkCase("B12 pusty folder, rozmiar super znany", s.ops.isEmpty() && (s.plan.blocker != null || s.exception != null), s.trace())
    }
    run {
        val s = Scenario(normal) { if (it.startsWith("create-logical-partition:")) "FAILOperation not supported in userspace" else null }.run()
        checkCase("B13 błąd z wyrazem userspace bez braku miejsca", "delete-logical-partition:system_a" !in s.ops, s.trace())
    }
    run {
        val s = Scenario(folder("BOOTLOADER" to image("boot"), "SYSTEM" to image("system", ByteArray(1024) { 42 }, 4096))).run()
        val t = s.usb.transfers.getOrNull(1)
        checkCase("C01 przedwczesny EOF, 1024 z 4096 B", "flash:system_b" !in s.ops && s.exception != null,
            "wysłano=" + t?.size + " B, zer=" + t?.count { it == 0.toByte() } + " | " + s.trace())
    }
    run {
        val s = Scenario(folder("BOOTLOADER" to image("boot"), "SYSTEM" to image("system", ByteArray(4096) { 42 }, 16384)),
            v = vars().apply { this["max-download-size"] = "12288" }).run()
        checkCase("C02 przedwczesny EOF, dzielenie raw", "flash:system_b" !in s.ops && s.exception != null, s.trace())
    }
    run {
        val s = Scenario(folder("SUPER" to raw), v = superVars()).run()
        checkCase("C03 rozmiar raw super, zgodny z urządzeniem", s.exception == null && "flash:super" in s.ops, s.trace())
    }
    run {
        val s = Scenario(sup, v = vars().apply { this["partition-size:super"] = "brak" }).run()
        checkCase("C04 błędny format rozmiaru super", s.ops.none { it.startsWith("flash:") }, s.trace())
    }
    run {
        val r = "(genfscon sysfs \"/example\" (u object_r label1 ((s0) (s0))))"
        val a = CilGenfs.parse("vendor", r)
        val b = CilGenfs.parse("product", r.replace("label1","label2"))
        val chosen = CilGenfs.resolve(a + b) { if (it == "vendor") 3 else 1 }
        checkCase("D01 priorytet reguł genfscon", chosen.lines == mapOf("product" to setOf(0)), "linie do wyłączenia=" + chosen.lines)
        val equal = CilGenfs.resolve(a + a) { 1 }
        checkCase("D03 powtórzona identyczna reguła", equal.lines.isEmpty() && equal.unresolved.isEmpty(), "do wyłączenia=" + equal.lines)
        val tied = CilGenfs.resolve(a + b) { 1 }
        checkCase("D04 konflikt równego priorytetu", tied.lines.isEmpty() && tied.unresolved.size == 1, "nierozstrzygnięte=" + tied.unresolved)
        val raw = "test\r\n$r\r\nkoniec".toByteArray()
        val (modified, patches) = CilGenfs.blank(raw, setOf(1))
        checkCase("D02 zachowanie rozmiaru i CRLF", modified.size == raw.size && String(modified).startsWith("test\r\n;") &&
            String(modified).endsWith("\r\nkoniec") && patches.single().first == 6, "rozmiar=" + modified.size + "/" + raw.size)
    }
    val folder = Files.createTempDirectory("hybrid-jvm-").toFile()
    try {
        fun input(name: String) = folder.resolve(name).apply { parentFile.mkdirs(); writeBytes(ByteArray(4096) { 43 }) }
        val sys = input("SYSTEM/system.img")
        input("BOOTLOADER/boot.img")
        input("BOOTLOADER/recovery.img")
        fun build(keep: Boolean) = HybridZip({}).build(folder, 8L shl 20, false, folder.resolve("test.zip"), keep)
        for (keep in listOf(true, false)) {
            java.util.zip.ZipFile(build(keep)).use { zip ->
                fun text(name: String) = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                val inZip = zip.getEntry("BOOTLOADER/recovery.img") != null
                val bat = "flash --slot=all recovery " in text("flash_all.bat")
                val sh = "flash --slot=all recovery " in text("flash_all.sh")
                val rec = "pw a recovery " in text("META-INF/com/google/android/update-binary")
                val id = if (keep) "E01" else "E02"
                checkCase("$id Hybrid ZIP, keepRecovery=$keep", listOf(inZip, bat, sh, rec).all { it == !keep } && zip.getEntry("SYSTEM/system.img") != null,
                    "obraz recovery w ZIP=$inZip, BAT=$bat, SH=$sh, recovery=$rec")
            }
        }
        fun checkScripts(id: String, bat: String, sh: String) {
            val checks = listOf("reboot fastboot", "--set-active=a", "-w", "reboot")
            checkCase(id, checks.all { "%FB% $it || goto err" in bat } &&
                bat.indexOf("%FB% -w") < bat.indexOf("%FB% --set-active=a") &&
                listOf(bat, sh).all { "snapshot-update cancel" !in it && "getvar snapshot-update-status" in it } &&
                sh.indexOf("$" + "FB -w") < sh.indexOf("--set-active=a"), "BAT / SH")
        }
        java.util.zip.ZipFile(build(true)).use { zip ->
            fun script(ext: String) = zip.getInputStream(zip.getEntry("flash_all.$ext")).bufferedReader().use { it.readText() }
            checkScripts("E05 kontrole Hybrid ZIP", script("bat"), script("sh"))
        }
        SuperFlasher({}).build(folder, 8L shl 20)
        checkScripts("E06 kontrole Super Flasher", folder.resolve("flash_all.bat").readText(), folder.resolve("flash_all.sh").readText())
        val dup = input("EXTRA/boot.img")
        val duplicate = runCatching { build(true) }.exceptionOrNull()
        checkCase("E03 powtórzone boot.img w Hybrid ZIP", duplicate is java.io.IOException && duplicate.message.orEmpty().contains("boot.img"), duplicate?.message ?: "-")
        require(dup.delete())
        sys.writeBytes(compact.open().use { it.readBytes() })
        val sparse = runCatching { build(true) }.exceptionOrNull()
        checkCase("E04 sparse w SYSTEM, Hybrid ZIP", sparse is java.io.IOException && sparse.message.orEmpty().contains("sparse"), sparse?.message ?: "-")
    } finally { folder.deleteRecursively() }
    run {
        val s = Scenario(normal, FlashOptions(wipeData = true))
        FirmwareFlasher(s.fw, s.opt, {}, {}, { _, _ -> }, { error("reconnect") }).run(s.fb, s.plan, dryRun = true)
        checkCase("F01 dry run wyłącznie getvar", s.usb.commands.isNotEmpty() &&
            s.usb.commands.all { it.startsWith("getvar:") } && s.usb.transfers.isEmpty(), s.trace())
    }
    run {
        val v = vars().apply { this["partition-size:system_a"] = "66060288" }
        val s = Scenario(normal, v = v).run()
        checkCase("F02 brak miejsca bez zgody", s.plan.blocker != null && s.ops.isEmpty(), s.trace())
        val t = Scenario(normal, FlashOptions(freeOldSlotFirst = true), v).run()
        val del = t.ops.indexOf("delete-logical-partition:system_a")
        checkCase("F03 jawna zgoda i konkretna lista usunięć", t.exception == null && "USUWANE: system_a" in t.before &&
            del >= 0 && del < t.ops.indexOf("flash:system_b") && t.ops.indexOf("flash:system_b") < t.ops.indexOf("set_active:b"), t.trace())
        val u = Scenario(normal, FlashOptions(freeOldSlotFirst = true, wipeData = true), v) {
            if (it.startsWith("delete-")) "FAILbusy" else null
        }.run()
        checkCase("F04 odrzucone usunięcie zatrzymuje plan", u.exception != null &&
            u.ops.lastOrNull() == "delete-logical-partition:system_a", u.trace())
    }
    run {
        val s = Scenario(FirmwareFolder(normal.groups, hashes = mapOf("system" to "0".repeat(64)))).run()
        checkCase("F05 niezgodność sumy przed zapisem boot", s.exception?.message?.contains("SHA-256") == true &&
            s.ops.isEmpty() && s.usb.transfers.isEmpty(), s.trace())
    }
    run {
        val v = vars().apply { this["snapshot-update-status"] = "merging" }
        val s = Scenario(normal, FlashOptions(wipeData = true), v) {
            if (it == "snapshot-update:cancel") v["snapshot-update-status"] = "none"
            null
        }.run()
        checkCase("F06 osobne anulowanie OTA", s.exception == null && s.ops == listOf("snapshot-update:cancel") &&
            s.usb.transfers.isEmpty() && "wyłącznie" in s.before, s.trace())
    }
    run {
        val other = UsbFastbootTransport(vars())
        val s = Scenario(normal) { if (it == "flash:boot_b") throw java.io.IOException("USB lost") else null }
        s.run { Fastboot(other) {} }
        val ops = other.commands.filterNot { it.startsWith("getvar:") || it.startsWith("download:") }
        checkCase("F07 wznowienie na tym samym urządzeniu", s.exception == null && ops.firstOrNull() == "flash:boot_b" &&
            ops.takeLast(3) == listOf("flash:system_b", "set_active:b", "reboot"), ops.toString())
    }
    run {
        val s = Scenario(normal, v = vars().apply { remove("serialno") }).run()
        checkCase("F08 brak tożsamości", s.plan.blocker != null && s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(normal)
        val exception = runCatching { s.fb.flash("boot_b", image("boot", ByteArray(1024), 4096)) { _, _ -> } }.exceptionOrNull()
        checkCase("F09 EOF w samym transporcie", exception is java.io.IOException &&
            s.ops.isEmpty() && s.usb.transfers.isEmpty(), exception.toString())
    }
    run {
        val b = compact.open().use { it.readBytes() }
        val s = Scenario(folder("SUPER" to image("super", b.copyOf(b.size - 1))), v = superVars()).run()
        checkCase("F10 urwany ostatni chunk sparse", s.exception != null && s.ops.isEmpty(), s.trace())
    }
    run {
        val dir = Files.createTempDirectory("franken-manifest-").toFile()
        try {
            val sys = dir.resolve("SYSTEM/system.img").apply { parentFile.mkdirs(); writeBytes(ByteArray(4096) { 41 }) }
            val mf = dir.resolve(FirmwareFolder.MANIFEST)
            mf.writeText("PARTIAL\n")
            val s = Scenario(FirmwareFolder.fromDirectory(dir)).run()
            checkCase("F11 przerwane rozpakowanie", s.plan.blocker != null && s.ops.isEmpty(), s.trace())
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(sys.readBytes()).joinToString("") { "%02x".format(it) }
            mf.writeText("system $digest\nCOMPLETE\n")
            val t = Scenario(FirmwareFolder.fromDirectory(dir)).run()
            checkCase("F12 pełny manifest i suma", t.fw.hashes["system"] == digest && t.exception == null && "flash:system_b" in t.ops, t.trace())
            dir.resolve("super_groups.txt").writeText("main 33554432 system,vendor\n")
            val u = Scenario(FirmwareFolder.fromDirectory(dir)).run()
            checkCase("F13 brak obrazu z grupy super", "vendor" in u.fw.missing && u.ops.isEmpty(), u.trace())
        } finally { dir.deleteRecursively() }
    }
    run {
        val s = Scenario(normal, FlashOptions(wipeData = true)) { if (it == "erase:metadata") "FAILdenied" else null }.run()
        checkCase("F14 błąd czyszczenia blokuje aktywację i restart", s.exception != null && s.ops.lastOrNull() == "erase:metadata", s.trace())
    }
    run {
        val s = Scenario(normal) { if (it == "set_active:b") "FAILdenied" else null }.run()
        checkCase("F15 błąd aktywacji blokuje restart", s.exception != null && s.ops.lastOrNull() == "set_active:b", s.trace())
    }
    run {
        val s = Scenario(normal, v = vars().apply { this["partition-size:system_a"] = "999999999999999999999" }).run()
        checkCase("F16 przepełnienie rozmiaru slotu", s.plan.blocker != null && s.ops.isEmpty(), s.trace())
    }
    run {
        val data = raw.open().use { it.readBytes() }
        data[4096 + 8] = (data[4096 + 8].toInt() xor 1).toByte()
        val s = Scenario(folder("SUPER" to image("super", data), "BOOTLOADER" to image("boot")), v = superVars()).run()
        checkCase("F17 raw super ze złą sumą geometrii LP", s.exception is java.io.IOException && s.ops.isEmpty(), s.trace())
    }
    run {
        val data = compact.open().use { it.readBytes() }
        data[28 + 12 + 12288 + 12] = (data[28 + 12 + 12288 + 12].toInt() xor 1).toByte()
        val s = Scenario(folder("SUPER" to image("super", data)), v = superVars()).run()
        checkCase("F18 sparse super ze złą sumą nagłówka LP", s.exception is java.io.IOException && s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(normal)
        val p = SingleImagePlan.read(s.fb, "boot", image("boot"))
        p.run(s.fb) { _, _ -> }
        checkCase("G01 pojedynczy obraz na ustalony aktywny slot", p.target == "boot_a" && s.ops == listOf("flash:boot_a"), s.trace())
    }
    run {
        val s = Scenario(normal)
        val p = SingleImagePlan.read(s.fb, "boot", image("boot"))
        s.v["current-slot"] = "b"
        val error = runCatching { p.run(s.fb) { _, _ -> } }.exceptionOrNull()
        checkCase("G02 zmiana slotu po potwierdzeniu", error is FastbootException && s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(normal)
        val p = SingleImagePlan.read(s.fb, "system_a", image("system"))
        s.v["serialno"] = "sim-2"
        val error = runCatching { p.run(s.fb) { _, _ -> } }.exceptionOrNull()
        checkCase("G03 zmiana telefonu przed resize", error is FastbootException && s.ops.isEmpty(), s.trace())
    }
    run {
        val s = Scenario(normal)
        val error = runCatching { SingleImagePlan.read(s.fb, "boot_b", image("boot", ByteArray(16384))) }.exceptionOrNull()
        checkCase("G04 za duży pojedynczy obraz", error is FastbootException && s.ops.isEmpty(), s.trace())
    }
    println("Razem $count | OK ${count - fails} | FAIL $fails")
    if (fails != 0) exitProcess(1)
}
