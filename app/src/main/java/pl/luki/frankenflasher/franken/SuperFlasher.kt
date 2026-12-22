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
    }

    /** [sizeSource]: skad rozmiar super; [estimated]: nie odczytany, tylko wyliczony (grupa + 4 MB). */
    class Setup(val images: Map<String, File>, val superSize: Long, val group: String, val groupMax: Long,
                val sizeSource: String, val estimated: Boolean)

    /**
     * [sizeFrom]: opis [superSizeIn] (wpisany / odczytany z telefonu); [flashChain]: potrzebny tez lancuch startowy;
     * [mix]: [imagesOverride] to gotowy miks - sklad systemu ustalil Franken, z folderu bazy liczy sie tylko firmware.
     */
    fun setup(folder: File, superSizeIn: Long?, imagesOverride: Map<String, File>? = null, sizeFrom: String? = null, flashChain: Boolean = false, mix: Boolean = false): Setup {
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
        val logical = if (!mix) emptySet() else (gLines.flatMap { it.drop(2) }.flatMap { it.split(',') } +
            (File(folder, "super_def.json").takeIf { it.isFile }?.let { f -> Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(f.readText()).map { it.groupValues[1] }.toList() } ?: emptyList()))
            .map { it.trim().replace(SLOT_SFX, "") }.toSet()
        // lancuch startowy liczy sie tylko, gdy ma byc wgrany
        val missing = pl.luki.frankenflasher.firmware.FirmwareFolder.fromDirectory(folder).missing
            .filter { it !in images && it !in logical && !BootChain.optional(it, flashChain) }
        if (missing.isNotEmpty()) throw IOException(tr("Niepełny pakiet, brak: ${missing.joinToString()}", "Incomplete package, missing: ${missing.joinToString()}", "Неполный пакет, нет: ${missing.joinToString()}"))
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
              keepRecovery: Boolean = true, sizeFrom: String? = null, flashChain: Boolean = false, phone: PhoneId? = null): File {
        val st = setup(folder, superSizeIn, imagesOverride, sizeFrom, flashChain)
        val split = physical(folder, flashChain)
        split.problem?.let { throw IOException(it) }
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
        writeScripts(folder, split, disableVbmeta, superSize, keepRecovery, phone)
        log(tr("super.img gotowy: ${out.length() / (1 shl 20)} MB (sparse) + skrypty flash_all.bat / flash_all.sh",
            "super.img ready: ${out.length() / (1 shl 20)} MB (sparse) + scripts flash_all.bat / flash_all.sh",
            "super.img готов: ${out.length() / (1 shl 20)} МБ (sparse) + скрипты flash_all.bat / flash_all.sh"))
        return out
    }

    private fun physical(folder: File, flashChain: Boolean): BootChain.Split {
        val all = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER").flatMap { g ->
            File(folder, g).listFiles { f -> f.name.endsWith(".img") && f.length() > 0 }.orEmpty().sortedBy { it.name }.map { g to it }
        }.sortedBy { (g, f) -> if (g == "BOOTLOADER" && f.name.startsWith("vbmeta")) 1 else 0 }
        return BootChain.split(all, flashChain, folder)
    }

    private fun writeScripts(folder: File, split: BootChain.Split, disableVbmeta: Boolean, superSize: Long, keepRecovery: Boolean, phone: PhoneId?) {
        fun plain(f: File) = f.name.removeSuffix(".img")
        val (skipped, imgs) = split.write.partition { skipRecovery(plain(it.second), keepRecovery) }
        val parts = imgs.map { plain(it.second) } + folder.resolve("SYSTEM").listFiles().orEmpty()
            .filter { it.name.endsWith(".img") }.map { plain(it) }
        if (parts.any { !Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*").matches(it) } || parts.distinct().size != parts.size)
            throw IOException("Invalid or duplicate partition name")
        split.describe().forEach(log)
        if (skipped.isNotEmpty()) log(tr("flash_all: recovery.img pominiety - zostaje obecne recovery",
            "flash_all: recovery.img skipped - current recovery stays", "flash_all: recovery.img пропущен - текущий recovery остаётся"))
        val pc = PcScripts(imgs.map { (g, f) ->
            PcScripts.Img(plain(f), "$g/${f.name}", f.length(), if (disableVbmeta && f.name == "vbmeta.img") "--disable-verity --disable-verification" else "")
        }, superSize, superImage = "SUPER/super.img", chain = split.chainInfo, phone = phone,
            notes = listOf("Super flasher: firmware na oba sloty, system na slot A"))
        File(folder, "flash_all.bat").writeText(pc.bat())
        File(folder, "flash_all.sh").apply { writeText(pc.sh()); setExecutable(true) }
    }
}
