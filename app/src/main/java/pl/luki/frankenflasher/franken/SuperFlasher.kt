package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException

/**
 * Super flasher z rozpakowanego OTA (folder BOOTLOADER/CRITICAL/EXTRA/MODEM/SYSTEM):
 * obrazy z SYSTEM -> SUPER/super.img (sparse, liblp) + skrypty flash_all dla PC (Windows/Linux).
 */
class SuperFlasher(private val log: (String) -> Unit, private val progress: (Long, Long) -> Unit = { _, _ -> }) {

    /** [groups]: nazwy grup partycji dynamicznych bez sufiksu slotu i bez "default". */
    class Def(val superSize: Long, val group: String, val groupMax: Long, val groups: List<String>)

    companion object {
        /** META/super_def.json z OTA (jak "Parse" w Super Builderze FFF): rozmiar super i grupa. */
        fun parseDef(json: String): Def? {
            fun objects(arrayKey: String): List<String> {
                val i = json.indexOf("\"$arrayKey\"")
                if (i < 0) return emptyList()
                val a = json.indexOf('[', i); if (a < 0) return emptyList()
                val out = ArrayList<String>(); var depth = 0; var start = -1
                for (k in a + 1 until json.length) {
                    when (json[k]) {
                        '{' -> { if (depth == 0) start = k; depth++ }
                        '}' -> { depth--; if (depth == 0 && start >= 0) out += json.substring(start, k + 1) }
                        ']' -> if (depth == 0) return out
                    }
                }
                return out
            }
            fun field(o: String, k: String) = Regex("\"$k\"\\s*:\\s*\"?([^\",}]+)").find(o)?.groupValues?.get(1)?.trim()
            val size = objects("block_devices").firstOrNull { field(it, "name") == "super" }?.let { field(it, "size")?.toLongOrNull() }
                ?: return null
            val g = objects("groups").map { (field(it, "name") ?: "") to (field(it, "maximum_size")?.toLongOrNull() ?: 0L) }
                .filter { it.first.isNotEmpty() && it.first != "default" }.maxByOrNull { it.second }
            val name = (g?.first ?: "qti_dynamic_partitions").removeSuffix("_a").removeSuffix("_b")
            return Def(size, name, g?.second?.takeIf { it > 0 } ?: (size - (4L shl 20)), groupNames(objects("groups").mapNotNull { field(it, "name") }))
        }

        private val SLOT_SFX = Regex("_[ab]$")
        /** Grupy partycji dynamicznych bez sufiksu slotu (_a/_b) i bez "default". */
        fun groupNames(names: List<String>) = names.map { it.trim().replace(SLOT_SFX, "") }.filter { it.isNotEmpty() && it != "default" }.distinct()

        /** Ta sama lista partycji fizycznych dla recovery, flash_all.sh i flash_all.bat: recovery.img wg opcji. */
        fun skipRecovery(partition: String, keepRecovery: Boolean) = keepRecovery && partition == "recovery"

        /** PC, przed pierwszym zapisem: rozmiar super w telefonie musi byc taki jak w paczce. */
        fun pcSuperCheckSh(superSize: Long): String {
            val hex = java.lang.Long.toHexString(superSize)
            return "# rozmiar super w telefonie musi byc taki jak w paczce (inny model = koniec, nic nie zapisano)\n" +
                "if ! \$FB getvar partition-size:super 2>&1 | grep -qiE 'partition-size:super: *0x0*$hex([^0-9a-f]|\$)'; then\n" +
                "  echo 'BLAD: rozmiar super w telefonie inny niz w paczce ($superSize B = 0x$hex) - inny model? Nic nie zapisano.'\n" +
                "  echo 'ERROR: phone super size differs from the package - wrong model? Nothing was written.'\n" +
                "  exit 1\nfi\n"
        }

        fun pcSuperCheckBat(superSize: Long): String {
            val hex = java.lang.Long.toHexString(superSize)
            return "%FB% getvar partition-size:super 2>&1 | findstr /i /r /c:\"partition-size:super: *0x0*$hex[^0-9a-f]\" /c:\"partition-size:super: *0x0*$hex\$\" >nul || goto badsize\r\n"
        }

        // A PC installer never cancels an OTA. Check before the first write and after rebooting.
        const val PC_OTA_BAT = "%FB% getvar snapshot-update-status 2>&1 | findstr /i /r /c:\"snapshot-update-status: *none *\$\" >nul || goto err\r\n"
        const val PC_OTA_SH = "\$FB getvar snapshot-update-status 2>&1 | grep -qiE 'snapshot-update-status: *none[[:space:]]*\$' || { echo 'OTA active or unknown'; exit 1; }\n"

        const val PC_BADSIZE_BAT = ":badsize\r\necho BLAD: rozmiar super w telefonie inny niz w paczce - inny model? Nic nie zapisano.\r\n" +
            "echo ERROR: phone super size differs from the package - wrong model? Nothing was written.\r\npause\r\nexit /b 1\r\n"
    }

    /** [sizeSource]: skad rozmiar super; [estimated]: nie odczytany, tylko wyliczony (grupa + 4 MB). */
    class Setup(val images: Map<String, File>, val superSize: Long, val group: String, val groupMax: Long,
                val sizeSource: String, val estimated: Boolean)

    /** [sizeFrom]: opis [superSizeIn] (wpisany / odczytany z telefonu). */
    fun setup(folder: File, superSizeIn: Long?, imagesOverride: Map<String, File>? = null, sizeFrom: String? = null): Setup {
        val def = File(folder, "super_def.json").takeIf { it.isFile }?.let { parseDef(it.readText()) }
        val gfile = File(folder, "super_groups.txt")
        val gLines = if (gfile.isFile) gfile.readLines().map { it.trim().split(' ') }.filter { it.size >= 2 && groupNames(listOf(it[0])).isNotEmpty() } else emptyList()
        // jedna grupa partycji dynamicznych: przy kilku builder musialby zgadywac, co do ktorej nalezy
        val names = def?.groups?.takeIf { it.isNotEmpty() } ?: groupNames(gLines.map { it[0] })
        if (names.size > 1) throw IOException(tr(
            "Super ma kilka grup partycji (${names.joinToString()}) - builder obsluguje jedna grupe i nie bedzie zgadywal ukladu. Nic nie zbudowano.",
            "Super has several partition groups (${names.joinToString()}) - the builder supports one group and will not guess the layout. Nothing was built.",
            "В super несколько групп разделов (${names.joinToString()}) - сборщик поддерживает одну группу и не будет угадывать схему. Ничего не собрано."))
        val payloadGroup = gLines.maxByOrNull { it[1].toLongOrNull() ?: 0 }?.let { it[0] to (it[1].toLongOrNull() ?: 0L) }
        var estimated = false
        val (superSize, source) = when {
            def != null -> {
                if (superSizeIn != null && superSizeIn != def.superSize) log(tr(
                    "super: podany rozmiar $superSizeIn B rozni sie od super_def.json (${def.superSize} B) - uzyto super_def.json",
                    "super: given size $superSizeIn B differs from super_def.json (${def.superSize} B) - using super_def.json",
                    "super: указанный размер $superSizeIn Б отличается от super_def.json (${def.superSize} Б) - используется super_def.json"))
                def.superSize to tr("super_def.json z OTA", "super_def.json from OTA", "super_def.json из OTA")
            }
            superSizeIn != null -> superSizeIn to (sizeFrom ?: tr("podany", "given", "указан"))
            payloadGroup != null && payloadGroup.second > 0 -> {
                estimated = true
                (payloadGroup.second + (4L shl 20)) to payloadGroup.first.replace(SLOT_SFX, "").let { g -> tr("OSZACOWANY: grupa $g + 4 MB", "ESTIMATED: group $g + 4 MB", "ОЦЕНКА: группа $g + 4 МБ") }
            }
            else -> throw IOException(tr("Brak super_def.json/super_groups.txt w folderze i nie podano rozmiaru super", "No super_def.json/super_groups.txt in the folder and no super size given", "В папке нет super_def.json/super_groups.txt и не указан размер super"))
        }
        log(tr("super: rozmiar $superSize B - zrodlo: $source", "super: size $superSize B - source: $source", "super: размер $superSize Б - источник: $source"))
        if (estimated) log(tr("super: rozmiar NIE zostal odczytany, tylko oszacowany. Recovery i flash_all sprawdza go w telefonie przed zapisem - jesli sie nie zgodzi, nic nie zapisza. Pewniej: raz podlacz telefon (Polacz) albo wpisz rozmiar.",
            "super: the size was NOT read, only estimated. Recovery and flash_all check it on the phone before writing - on mismatch they write nothing. Safer: connect the phone once (Connect) or enter the size.",
            "super: размер НЕ прочитан, а только оценён. Recovery и flash_all проверят его на телефоне до записи - при несовпадении ничего не запишут. Надёжнее: один раз подключите телефон («Подключить») или введите размер."))
        if (def != null) log(tr("super_def.json: super ${def.superSize} B, grupa ${def.group} ${def.groupMax} B", "super_def.json: super ${def.superSize} B, group ${def.group} ${def.groupMax} B", "super_def.json: super ${def.superSize} Б, группа ${def.group} ${def.groupMax} Б"))
        val sys = File(folder, "SYSTEM")
        val images = imagesOverride ?: sys.listFiles { f -> f.isFile && f.name.endsWith(".img") && f.length() > 0 }.orEmpty()
            .associateBy { it.name.removeSuffix(".img") }
        if (images.isEmpty()) throw IOException(tr("Brak obrazow w ${sys.path}", "No images in ${sys.path}", "Нет образов в ${sys.path}"))
        if ("system" !in images) throw IOException("Missing SYSTEM/system.img")
        val missing = pl.luki.frankenflasher.firmware.FirmwareFolder.fromDirectory(folder).missing
        if (missing.isNotEmpty()) throw IOException("Incomplete package: ${missing.joinToString()}")
        // obrazy musza byc surowe (RAW) - sparse zapisany wprost do super zepsulby system
        images.forEach { (n, f) ->
            val magic = f.inputStream().use { i -> ByteArray(4).also { i.read(it) } }
            if (magic.contentEquals(byteArrayOf(0x3A, 0xFF.toByte(), 0x26, 0xED.toByte())))
                throw IOException(tr("$n.img jest w formacie sparse - potrzebny surowy obraz (rozpakuj OTA w tej aplikacji albo simg2img)",
                    "$n.img is a sparse image - a raw image is required (extract the OTA in this app or use simg2img)",
                    "$n.img - sparse-образ, нужен raw-образ (распакуйте OTA в этом приложении или используйте simg2img)"))
        }
        var group = def?.group ?: "qti_dynamic_partitions"
        var groupMax = def?.groupMax ?: (superSize - (4L shl 20))
        if (def == null && payloadGroup != null) {
            group = payloadGroup.first.removeSuffix("_a").removeSuffix("_b")
            payloadGroup.second.takeIf { it > 0 }?.let { groupMax = it }
        }
        if (groupMax > superSize) groupMax = superSize - (4L shl 20)
        return Setup(images, superSize, group, groupMax, source, estimated)
    }

    fun build(folder: File, superSizeIn: Long?, imagesOverride: Map<String, File>? = null, disableVbmeta: Boolean = false,
              keepRecovery: Boolean = true, sizeFrom: String? = null): File {
        val st = setup(folder, superSizeIn, imagesOverride, sizeFrom)
        val images = st.images; val group = st.group; val groupMax = st.groupMax; val superSize = st.superSize
        val free = folder.usableSpace
        val need = images.values.sumOf { it.length() } + (64L shl 20)
        if (free < need) throw IOException(tr("Za malo miejsca: wolne ${free / (1 shl 30)} GB, potrzeba ${need / (1 shl 30) + 1} GB",
            "Not enough storage: free ${free / (1 shl 30)} GB, need ${need / (1 shl 30) + 1} GB",
            "Недостаточно места: свободно ${free / (1 shl 30)} ГБ, нужно ${need / (1 shl 30) + 1} ГБ"))
        val out = File(File(folder, "SUPER"), "super.img")
        val tmp = File(out.parentFile, "super.img.part")
        SuperBuilder(log, progress).build(images, group, groupMax, superSize, tmp)
        out.delete(); if (!tmp.renameTo(out)) throw IOException("rename ${tmp.name}")
        writeScripts(folder, disableVbmeta, superSize, keepRecovery)
        log(tr("super.img gotowy: ${out.length() / (1 shl 20)} MB (sparse) + skrypty flash_all.bat / flash_all.sh",
            "super.img ready: ${out.length() / (1 shl 20)} MB (sparse) + scripts flash_all.bat / flash_all.sh",
            "super.img готов: ${out.length() / (1 shl 20)} МБ (sparse) + скрипты flash_all.bat / flash_all.sh"))
        return out
    }

    private fun writeScripts(folder: File, disableVbmeta: Boolean, superSize: Long, keepRecovery: Boolean) {
        fun vf(n: String) = if (disableVbmeta && n == "vbmeta.img") "--disable-verity --disable-verification " else ""
        val groups = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER")
        val imgs = groups.flatMap { g -> File(folder, g).listFiles { f -> f.name.endsWith(".img") && f.length() > 0 }.orEmpty().sortedBy { it.name }.map { g to it.name } }
            .filter { (_, n) -> !skipRecovery(n.removeSuffix(".img"), keepRecovery) }
            .sortedBy { (g, n) -> if (g == "BOOTLOADER" && n.startsWith("vbmeta")) 1 else 0 }
        val parts = imgs.map { it.second.removeSuffix(".img") } + folder.resolve("SYSTEM").listFiles().orEmpty()
            .filter { it.name.endsWith(".img") }.map { it.name.removeSuffix(".img") }
        if (parts.any { !Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*").matches(it) } || parts.distinct().size != parts.size)
            throw IOException("Invalid or duplicate partition name")
        if (keepRecovery && groups.any { File(File(folder, it), "recovery.img").isFile }) log(tr("flash_all: recovery.img pominiety - zostaje obecne recovery",
            "flash_all: recovery.img skipped - current recovery stays", "flash_all: recovery.img пропущен - текущий recovery остаётся"))
        val bat = StringBuilder()
        bat.append("@echo off\r\ncd /d \"%~dp0\"\r\nset FB=fastboot\r\nif exist platform-tools\\fastboot.exe set FB=platform-tools\\fastboot.exe\r\n")
        bat.append("echo Super flasher - telefon w trybie BOOTLOADER (fastboot), nie fastbootd\r\n%FB% devices || goto err\r\npause\r\n")
        bat.append(pcSuperCheckBat(superSize))
        bat.append(PC_OTA_BAT)
        for ((g, n) in imgs) bat.append("%FB% ${vf(n)}flash --slot=all ${n.removeSuffix(".img")} \"$g\\$n\" || goto err\r\n")
        bat.append("echo Ostatni etap w fastbootd / last stage in fastbootd\r\n%FB% reboot fastboot || goto err\r\n").append(PC_OTA_BAT)
        bat.append("%FB% flash super \"SUPER\\super.img\" || goto err\r\n")
        bat.append("set \"W=\"\r\nset /p W=Wyczyscic dane / wipe data? (t/n): \r\nif /i \"%W%\"==\"t\" (%FB% -w || goto err)\r\nif /i \"%W%\"==\"y\" (%FB% -w || goto err)\r\n")
        bat.append("%FB% --set-active=a || goto err\r\n%FB% reboot || goto err\r\necho OK\r\npause\r\nexit /b 0\r\n:err\r\necho BLAD / ERROR - check partitions and active slot\r\npause\r\nexit /b 1\r\n")
        bat.append(PC_BADSIZE_BAT)
        File(folder, "flash_all.bat").writeText(bat.toString())
        val sh = StringBuilder("#!/bin/sh\nset -e\ncd \"$(dirname \"$0\")\"\nFB=fastboot\n[ -x platform-tools/fastboot ] && FB=platform-tools/fastboot\n")
        sh.append("echo 'Super flasher - telefon w trybie BOOTLOADER (fastboot), nie fastbootd'\n\$FB devices\n")
        sh.append(pcSuperCheckSh(superSize))
        sh.append(PC_OTA_SH)
        for ((g, n) in imgs) sh.append("\$FB ${vf(n)}flash --slot=all ${n.removeSuffix(".img")} \"$g/$n\"\n")
        sh.append("echo 'Ostatni etap w fastbootd / last stage in fastbootd'\n\$FB reboot fastboot\n").append(PC_OTA_SH)
        sh.append("\$FB flash super SUPER/super.img\nprintf 'Wipe data? (y/n): '; read W\ncase \"\$W\" in y|Y|t|T) \$FB -w ;; esac\n\$FB --set-active=a\n\$FB reboot\necho OK\n")
        File(folder, "flash_all.sh").apply { writeText(sh.toString()); setExecutable(true) }
    }
}
