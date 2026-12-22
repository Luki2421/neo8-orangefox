package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.InputStream

/**
 * Lancuch startowy telefonu: wszystko, co dziala przed bootloaderem (ABL) i razem z nim - xbl, tz, hyp, aop, tme, abl...
 * Zly albo niepasujacy obraz = brak startu i brak fastboota, zostaje tylko tryb 9008 (EDL).
 *
 * Miks go nie potrzebuje: system z dawcy i vendor z bazy wczytuje juz jadro. Dlatego domyslnie zaden instalator
 * (hybrid ZIP, flash OTG, flash_all na PC) go nie wgrywa - zostaje ten, z ktorym telefon dziala. Na zyczenie wchodzi
 * tylko w komplecie ([problem]) i po kontroli ARB: recovery porownuje indeks kazdego obrazu z telefonem.
 *
 * 2026-12-17: baza z pakietu EDL (16.0.9.410) miala czesc podpisanych obrazow odlozona do _POMINIETE_ARB, a 32-bitowe
 * i niepodpisane zostaly - miks wgralby na oba sloty mieszanke dwoch wersji.
 */
object BootChain {
    /** Firmware czytane dopiero po ABL (przez jadro albo jako dane): zly obraz = system nie wstaje, fastboot dziala. */
    private val AFTER_ABL = setOf("dsp", "bluetooth", "splash", "logo", "vm-bootsys", "qtvm_dtbo", "pvmfw", "modem", "md1img",
        "boot", "init_boot", "vendor_boot", "vendor_kernel_boot", "dtbo", "recovery", "vbmeta", "vbmeta_system", "vbmeta_vendor")

    /** To nie firmware: obraz plyty ze sterownikami USB (DRIVER.ISO) z pakietu EDL. Nie wgrywany nigdy. */
    private val NOT_FIRMWARE = setOf("driver")

    /** Znane nazwy ("*" = poczatek nazwy) - tam, gdzie nie wiadomo, z ktorej grupy pochodzi partycja. */
    private val KNOWN = listOf("xbl*", "abl", "tz*", "hyp*", "devcfg", "keymaster", "aop*", "shrm", "cpucp*", "qupfw", "uefi*",
        "imagefv", "multiimg*", "featenabler", "storsec", "apdp", "rtice", "pdp*", "soccp*", "secretkeeper", "tme*", "dcp",
        "spuservice", "oplus_sec", "engineering_cdt", "cdt", "ddr", "quantumsdk", "toolsfv", "preloader*", "lk", "tee", "gz")

    /** Bez nich komplet nie jest kompletem (Qualcomm). */
    private val CORE = listOf("xbl", "xbl_config", "abl", "tz", "hyp")

    /** Nazwa partycji bez .img i bez sufiksu slotu. */
    fun plain(name: String) = name.lowercase().removeSuffix(".img").removeSuffix("_a").removeSuffix("_b")

    /** Partycja lancucha startowego po samej nazwie (z _a/_b albo bez). */
    fun known(name: String): Boolean {
        val n = plain(name)
        return KNOWN.any { if (it.endsWith("*")) n.startsWith(it.dropLast(1)) else n == it }
    }

    /** Obraz z grupy [group] nalezy do lancucha startowego; nieznane z CRITICAL/EXTRA tez - lepiej pominac niz zablokowac telefon. */
    fun contains(group: String, name: String): Boolean {
        val n = plain(name)
        if (n in NOT_FIRMWARE || n in AFTER_ABL) return false
        return known(n) || group == "CRITICAL" || group == "EXTRA"
    }

    fun ignored(name: String) = plain(name) in NOT_FIRMWARE

    /**
     * Dlaczego lancucha [names] nie wolno wgrac (null = komplet). [aside]: podpisane obrazy tej bazy odlozone przy
     * rozpakowaniu pakietu EDL; [arb]: odczytany indeks ARB obrazu.
     */
    fun problem(names: Collection<String>, aside: Collection<String>, arb: (String) -> Int?): String? {
        val have = names.map { plain(it) }.toSet()
        val missing = CORE.filter { it !in have }
        if (aside.isNotEmpty()) return tr(
            "Łańcuch startowy tej bazy jest niekompletny: ${aside.size} obrazów odłożonych (${short(aside)}). Weź bazę z pełnego OTA albo porównaj ARB (Narzędzia → ARB).",
            "The boot chain of this base is incomplete: ${aside.size} images set aside (${short(aside)}). Use a base from a full OTA or compare ARB (Tools → ARB).",
            "Цепочка загрузки этой базы неполная: отложено образов: ${aside.size} (${short(aside)}). Возьмите базу из полной OTA или сравните ARB (Инструменты → ARB).")
        if (missing.isNotEmpty()) return tr("Łańcuch startowy jest niekompletny, brak: ${missing.joinToString()}.",
            "The boot chain is incomplete, missing: ${missing.joinToString()}.", "Цепочка загрузки неполная, нет: ${missing.joinToString()}.")
        val unread = CORE.filter { arb(it) == null }
        if (unread.isNotEmpty()) return tr("Nie odczytano ARB obrazów: ${unread.joinToString()}. Bez tego nie wgrywam łańcucha startowego.",
            "Could not read the ARB of: ${unread.joinToString()}. The boot chain is not flashed without it.",
            "Не прочитан ARB образов: ${unread.joinToString()}. Без этого цепочка загрузки не прошивается.")
        return null
    }

    /**
     * Firmware do wgrania: [write] w kolejnosci wejsciowej, [chain] - lancuch startowy (w [write] tylko przy [flash]),
     * [arb] - odczytane indeksy, [problem] - dlaczego lancucha nie wolno wgrac.
     */
    class Split(val flash: Boolean, val write: List<Pair<String, File>>, val chain: List<Pair<String, File>>, val ignored: List<String>,
                val arb: Map<String, Int>, val problem: String?) {
        private val names get() = chain.map { plain(it.second.name) }
        /** Dla skryptow PC: ile obrazow i jaki ARB, null = lancuch nie jest wgrywany. */
        val chainInfo: String? get() = if (!flash || chain.isEmpty()) null else "${chain.size}: ${short(names)}; ARB ${arb["xbl_config"]}"
        fun describe(): List<String> = buildList {
            if (ignored.isNotEmpty()) add(tr("Pominięte (to nie firmware): ${ignored.joinToString()}", "Skipped (not firmware): ${ignored.joinToString()}", "Пропущено (не прошивка): ${ignored.joinToString()}"))
            if (chain.isEmpty()) return@buildList
            if (flash) add(tr("Łańcuch startowy: WGRYWANY, ${chain.size} obrazów (${short(names)}), ARB ${arb["xbl_config"]}",
                "Boot chain: FLASHED, ${chain.size} images (${short(names)}), ARB ${arb["xbl_config"]}", "Цепочка загрузки: ПРОШИВАЕТСЯ, образов: ${chain.size} (${short(names)}), ARB ${arb["xbl_config"]}"))
            else add(tr("Łańcuch startowy (${chain.size}: ${short(names)}): zostaje z telefonu, który powinien mieć już firmware tej samej wersji co baza. Zmiana: Firmware → Opcje.",
                "Boot chain (${chain.size}: ${short(names)}): the phone keeps its own and should already run the base's firmware version. Change: Firmware → Options.",
                "Цепочка загрузки (${chain.size}: ${short(names)}): остаётся из телефона, где уже должна быть прошивка версии базы. Изменить: Firmware → Параметры."))
        }
    }

    /** [phys]: grupa -> obraz; [folder]: gdy obrazow nie ma, skad czytac franken_service.txt. */
    fun split(phys: List<Pair<String, File>>, flash: Boolean, folder: File): Split {
        val (ignored, used) = phys.partition { ignored(it.second.name) }
        val chain = used.filter { contains(it.first, it.second.name) }
        if (!flash) return Split(false, used - chain.toSet(), chain, ignored.map { it.second.name }, emptyMap(), null)
        val arb = chain.mapNotNull { (_, f) -> arbIndex(f)?.let { plain(f.name) to it } }.toMap()
        // metadane bazy, z ktorej naprawde sa obrazy (folder bazy mogl sie zmienic po zbudowaniu miksu)
        val aside = (chain.mapNotNull { it.second.parentFile?.parentFile } + folder).distinct().flatMap { aside(it) }.toSet()
        return Split(true, used, chain, ignored.map { it.second.name }, arb, problem(chain.map { it.second.name }, aside) { arb[it] })
    }

    /** Podpisane obrazy odlozone przy rozpakowaniu pakietu EDL (franken_service.txt) i nieprzywrocone po porownaniu ARB. */
    fun aside(service: String?): Set<String> {
        fun list(k: String) = service.orEmpty().lineSequence().filter { it.startsWith("$k=") }
            .flatMap { it.substringAfter('=').splitToSequence(',') }.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return list("arb_skipped") - list("arb_restored")
    }

    fun aside(base: File): Set<String> = aside(File(base, "franken_service.txt").takeIf { it.isFile }?.readText())

    /** Brakujace partycje pakietu, bez ktorych i tak da sie wgrac to, co jest w planie. */
    fun optional(name: String, flash: Boolean) = ignored(name) || (!flash && known(name))

    /** Skrot listy: najpierw nazwy, ktore cos mowia (xbl, abl, tz...). */
    fun short(l: Collection<String>, n: Int = 6): String {
        fun rank(x: String) = KNOWN.indexOfFirst { if (it.endsWith("*")) x.startsWith(it.dropLast(1)) else x == it }.let { if (it < 0) KNOWN.size else it }
        val s = l.sortedWith(compareBy({ rank(it) }, { it }))
        return s.take(n).joinToString() + if (s.size > n) " +${s.size - n}" else ""
    }

    // ------------------------------------------------------------ ARB (anti-rollback)

    /** Wiekszy indeks to blad odczytu, nie prawdziwy bezpiecznik. */
    private const val MAX_ARB = 255L

    /**
     * Indeks anti-rollback podpisanego obrazu Qualcomma, ELF 64- i 32-bitowy (abl, aop, cpucp, qupfw... sa 32-bitowe).
     * Segment HASH: PT_NULL z typem 2 w p_flags (bity 24-26), a gdy flag brak - ostatni niepusty PT_NULL; w nim naglowek
     * {version, common, qti, oem, hash_table, ...} (36 B) i metadane OEM: major, minor, anti_rollback.
     * null = obraz bez podpisu ELF albo nieczytelny. Ten sam algorytm ma funkcja arb w skrypcie recovery (HybridZip).
     */
    fun arbIndex(read: (Long, Int) -> ByteArray?): Int? {
        fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff
        fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
        fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
        val h = read(0, 64) ?: return null
        if (u8(h, 0) != 0x7F || h[1] != 'E'.code.toByte() || h[2] != 'L'.code.toByte() || h[3] != 'F'.code.toByte() || u8(h, 5) != 1) return null
        val w = when (u8(h, 4)) { 2 -> true; 1 -> false; else -> return null }
        if (w && u32(h, 0x24) != 0L) return null
        val phOff = u32(h, if (w) 0x20 else 0x1C)
        val phSize = u16(h, if (w) 0x36 else 0x2A)
        val phNum = u16(h, if (w) 0x38 else 0x2C)
        if (phSize !in (if (w) 56 else 32)..256 || phNum !in 1..128) return null
        var off = -1L
        for (i in phNum - 1 downTo 0) {
            val ph = read(phOff + i.toLong() * phSize, phSize) ?: return null
            val type = u32(ph, 0)
            val flags = u32(ph, if (w) 4 else 24)
            val o = u32(ph, if (w) 8 else 4)
            val size = u32(ph, if (w) 32 else 16)
            if (type != 0L || size == 0L || (w && (u32(ph, 12) != 0L || u32(ph, 36) != 0L))) continue
            if ((flags shr 24) and 7L == 2L) { off = o; break }
            if (off < 0) off = o
        }
        if (off < 0) return null
        val s = read(off, 256) ?: return null
        var o = 0
        while (o + 36 <= s.size) {
            val ver = u32(s, o); val common = u32(s, o + 4); val qti = u32(s, o + 8); val oem = u32(s, o + 12); val table = u32(s, o + 16)
            if (ver in 1..10 && common <= 0x1000 && qti <= 0x4000 && oem in 12..0x4000 && table <= 0x4000) {
                val m = read(off + o + 36 + common + qti, 12) ?: return null
                return u32(m, 8).takeIf { it <= MAX_ARB }?.toInt()
            }
            o += 4
        }
        return null
    }

    fun arbIndex(b: ByteArray): Int? = arbIndex { off, n -> if (off < 0 || off + n > b.size) null else b.copyOfRange(off.toInt(), off.toInt() + n) }

    fun arbIndex(f: File): Int? = try {
        java.io.RandomAccessFile(f, "r").use { r ->
            arbIndex { off, n -> if (off < 0 || off + n > r.length()) null else ByteArray(n).also { r.seek(off); r.readFully(it) } }
        }
    } catch (_: java.io.IOException) { null }

    fun isElf(f: File): Boolean = try {
        f.inputStream().use { i -> i.read() == 0x7F && i.read() == 'E'.code && i.read() == 'L'.code && i.read() == 'F'.code }
    } catch (_: java.io.IOException) { false }

    /** Obrazy lancucha startowego maja po kilka MB; wieksze nie sa podpisanym ELF-em do porownania. */
    fun arbIndex(size: Long, open: () -> InputStream): Int? =
        if (size !in 64..(32L shl 20)) null else try { arbIndex(open().use { it.readBytes() }) } catch (_: java.io.IOException) { null }
}

/** Tozsamosc telefonu, dla ktorego jest firmware bazy: kod urzadzenia (RE6402L1), platforma (canoe), nazwa (RMX8899). */
class PhoneId(device: String?, platform: String?, model: String?) {
    /** Tylko kody OPLUS (RE.../OP...): inna wartosc nie nadaje sie do porownania z recovery. */
    val device = device?.trim()?.takeIf { CODE.matches(it) }
    val platform = platform?.trim()?.takeIf { Regex("[a-z0-9_]{2,32}").matches(it) }
    val model = model?.trim()?.takeIf { Regex("[A-Za-z0-9_-]{2,32}").matches(it) }
    val label get() = listOfNotNull(model, device).joinToString(" ").ifEmpty { platform ?: "?" }

    companion object {
        private val CODE = Regex("(RE|OP)[0-9][0-9A-Z]{3,12}")

        /** Z wlasciwosci bazy: my_manifest/build.prop (tozsamosc) i vendor/build.prop (platforma). */
        fun of(manifest: Map<String, String>, vendor: Map<String, String>): PhoneId? {
            val fp = manifest["ro.build.fingerprint"] ?: manifest["ro.product.build.fingerprint"]
            val dev = listOf(manifest["ro.product.device"], manifest["ro.build.product"], vendor["ro.product.vendor.device"])
                .firstOrNull { it != null && CODE.matches(it.trim()) }
                ?: fp?.split('/')?.getOrNull(2)?.substringBefore(':')
            val model = manifest["ro.product.model"] ?: manifest["ro.build.display.id"]?.substringBefore('_')
            return PhoneId(dev, vendor["ro.board.platform"], model).takeIf { it.device != null || it.platform != null }
        }
    }
}
