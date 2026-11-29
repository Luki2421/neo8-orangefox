package pl.luki.frankenflasher.franken

/**
 * HAL odcisku palca Oplusa (odm/bin/hw/vendor.oplus.hardware.biometrics.fingerprint@2.1-service_uff, czytnik
 * ultradzwiekowy Goodix) pod systemem AOSP. Poprawki binarne tej samej dlugosci, tylko gdy kod pasuje do wzorca.
 * Funkcje zwracaja liste (offset w pliku, nowe bajty): null = nie ten kod, pusta lista = juz poprawione.
 */
internal object FpHal {
    const val PATH = "bin/hw/vendor.oplus.hardware.biometrics.fingerprint@2.1-service_uff"

    /** Polozenie czytnika (x, y, promien w px panelu) wg modelu bazy - HAL podaje je ColorOS-owi dopiero przy starcie. */
    val LOCATIONS = mapOf("RMX8899" to intArrayOf(636, 2058, 97))

    private fun u32(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
        ((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 3].toInt() and 0xFF) shl 24)
    private fun u16(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
    private fun u64(d: ByteArray, i: Int) = (u32(d, i).toLong() and 0xFFFFFFFFL) or (u32(d, i + 4).toLong() shl 32)
    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun has(d: ByteArray, s: String): Boolean {
        val p = s.toByteArray()
        var i = 0
        outer@ while (i <= d.size - p.size) {
            for (k in p.indices) if (d[i + k] != p[k]) { i++; continue@outer }
            return true
        }
        return false
    }
    /** imm19 (b.cond, cbz, ldr literal) / imm26 (b) ze znakiem, w bajtach */
    private fun imm19(w: Int) = ((w shl 8) shr 13) shl 2
    private fun imm26(w: Int) = ((w shl 6) shr 6) shl 2

    private class Seg(val off: Int, val va: Long, val size: Int, val exec: Boolean, val write: Boolean) { val end get() = off + size }
    private fun segs(d: ByteArray): List<Seg>? {
        if (d.size < 0x40 || u32(d, 0) != 0x464C457F || d[4].toInt() != 2) return null
        val phoff = u64(d, 0x20); val phent = u16(d, 0x36); val phnum = u16(d, 0x38)
        return (0 until phnum).mapNotNull { k ->
            val o = phoff + k.toLong() * phent
            if (o < 0 || o + 56 > d.size || u32(d, o.toInt()) != 1) return@mapNotNull null
            val off = u64(d, o.toInt() + 8); val fsz = u64(d, o.toInt() + 32); val fl = u32(d, o.toInt() + 4)
            if (off < 0 || fsz < 0 || off + fsz > d.size) null
            else Seg(off.toInt(), u64(d, o.toInt() + 16), fsz.toInt(), (fl and 1) != 0, (fl and 2) != 0)
        }
    }

    /**
     * Dodawanie odcisku: UltraSonicCore::doTouchDownEvent -> enrollDown (i enrollDownSlideSupport) po kazdym dotyku
     * wola checkFingerUpTooFast(), ktore szuka w kolejce zdarzenia "palec podniesiony" z panelu dotyku; gdy jest -
     * acquired TOO_FAST ("Mocno nacisnij czytnik") i brak zdjecia odcisku. Pod AOSP to zdarzenie juz czeka przy
     * kazdym dotyku (RMX8899: nie dalo sie dodac odcisku, odblokowanie dzialalo - authenticateDown dla czytnika
     * ultradzwiekowego tego sprawdzenia nie robi). Wzorzec:
     *   cmp wR,#5; b.eq T1 (tryb testowy "auto smoking" - bez sprawdzania); ... b.ne X
     *   X: ...; ldr x8,[x8,#vt]; blr x8 (checkFingerUpTooFast); cbz w0,T2 - T2 tuz za T1 (obie drogi sie lacza)
     * Poprawka: b.eq T1 -> b T1 (zawsze jak w trybie testowym). OpticalCore ma ten sam poczatek, ale po
     * sprawdzeniu czeka na "UI ready" (T2 daleko od T1) - zostaje bez zmian.
     */
    fun enrollTooFast(d: ByteArray): List<Pair<Int, ByteArray>>? {
        if (!has(d, "checkFingerUpTooFast\u0000") || !has(d, "enrollDown\u0000") || !has(d, "UltraSonic")) return null
        val code = segs(d)?.filter { it.exec } ?: return null
        val hits = ArrayList<Pair<Int, ByteArray>>()
        var already = 0
        for (s in code) {
            var i = s.off
            while (i + 48 <= s.end) {
                val c = u32(d, i)
                if ((c and 0xFFFFFC1F.toInt()) == 0x7100141F) {                 // cmp wR,#5
                    val br = u32(d, i + 4)
                    val beq = (br and 0xFF00001F.toInt()) == 0x54000000           // b.eq
                    val b = (br ushr 26) == 0x05                                   // b (po poprawce)
                    if (beq || b) {
                        val t1 = i + 4 + if (beq) imm19(br) else imm26(br)
                        var x = -1
                        for (k in 2..9) {
                            val w = u32(d, i + 4 * k)
                            if ((w and 0xFF00001F.toInt()) == 0x54000001) { x = i + 4 * k + imm19(w); break }   // b.ne
                        }
                        if (x >= s.off && x + 40 <= s.end && t1 >= s.off && t1 < s.end) {
                            for (k in 1..7) {
                                if (u32(d, x + 4 * k) != 0xD63F0100.toInt()) continue        // blr x8
                                val ld = u32(d, x + 4 * k - 4); val cb = u32(d, x + 4 * k + 4)
                                if ((ld and 0xFFC003FF.toInt()) == 0xF9400108.toInt() && (cb and 0xFF00001F.toInt()) == 0x34000000) {
                                    val t2 = x + 4 * k + 4 + imm19(cb)
                                    if (t2 >= t1 && t2 - t1 <= 0x60) {
                                        if (b) already++ else hits += (i + 4) to le(0x14000000 or (((t1 - (i + 4)) shr 2) and 0x3FFFFFF))
                                    }
                                }
                                break
                            }
                        }
                    }
                }
                i += 4
            }
        }
        return if (hits.size + already in 1..4) hits else null
    }

    /**
     * Ikona czytnika: IFingerprint::getSensorProps() ma na sztywno sensorType = POWER_BUTTON (4) i polozenie (0,0,0)
     * - ColorOS rysuje ikone sam, z wlasciwosci persist.vendor.fingerprint.optical.*; AOSP bierze z SensorProps,
     * wiec widzial czytnik boczny: bez ikony, bez obszaru do dotkniecia przy dodawaniu odcisku. Wzorzec:
     *   ldr qT,[sp,#a] (SensorLocation: displayId, x, y, promien - zera); mov wN,#4; strb wN,[sp,#b] (sensorType);
     *   str qT,[sp,#c]
     * Poprawka: mov wN,#2 (UNDER_DISPLAY_ULTRASONIC), ldr qT,=(0, x, y, r) - 16 bajtow tuz za koncem pierwszego
     * segmentu (tylko odczyt, zera do konca strony - sa w pamieci). Sprawdzone na RMX8899 2026-11-29: ikona na
     * ekranie blokady i przy dodawaniu odcisku w miejscu czytnika.
     */
    fun udfpsProps(d: ByteArray, loc: IntArray): List<Pair<Int, ByteArray>>? {
        if (loc.size != 3 || !has(d, "fingerprint11SensorProps") || !has(d, "UltraSonic")) return null
        val all = segs(d) ?: return null
        val code = all.filter { it.exec }
        class Hit(val ldr: Int, val mov: Int, val n: Int, val t: Int, val seg: Seg)
        val fresh = ArrayList<Hit>(); val done = ArrayList<Hit>()
        for (s in code) {
            var i = s.off
            while (i + 40 <= s.end) {
                val w = u32(d, i)
                val sp = (w and 0xFFC003E0.toInt()) == 0x3DC003E0                  // ldr qT,[sp,#a]
                val lit = (w and 0xFF000000.toInt()) == 0x9C000000.toInt()         // ldr qT,=literal (po poprawce)
                if (sp || lit) {
                    val t = w and 31
                    for (k in 1..3) {
                        val m = u32(d, i + 4 * k)
                        val four = (m and 0xFFFFFFE0.toInt()) == 0x52800080           // mov wN,#4
                        val two = (m and 0xFFFFFFE0.toInt()) == 0x52800040            // mov wN,#2
                        if (!four && !two) continue
                        val n = m and 31
                        val st = (k + 1..k + 4).any { (u32(d, i + 4 * it) and 0xFFC003FF.toInt()) == (0x390003E0 or n) }   // strb wN,[sp,#b]
                        val sq = (k + 1..k + 6).any { (u32(d, i + 4 * it) and 0xFFC003FF.toInt()) == (0x3D8003E0 or t) }   // str qT,[sp,#c]
                        if (st && sq) {
                            if (sp && four) fresh += Hit(i, i + 4 * k, n, t, s)
                            else if (lit && two) done += Hit(i, i + 4 * k, n, t, s)
                        }
                        break
                    }
                }
                i += 4
            }
        }
        val want = ByteArray(16).also { b -> intArrayOf(0, loc[0], loc[1], loc[2]).forEachIndexed { k, v -> System.arraycopy(le(v), 0, b, 4 * k, 4) } }
        if (fresh.isEmpty() && done.size == 1) {
            val h = done[0]
            // adres literalu w pamieci -> offset w pliku
            val va = h.seg.va + (h.ldr - h.seg.off) + imm19(u32(d, h.ldr))
            val ls = all.firstOrNull { va >= it.va && va + 16 <= it.va + ((it.size + 0xFFF) and 0xFFF.inv()) } ?: return null
            val lo = (ls.off + (va - ls.va)).toInt()
            if (lo < 0 || lo + 16 > d.size) return null
            return if (d.copyOfRange(lo, lo + 16).contentEquals(want)) emptyList() else listOf(lo to want)
        }
        if (fresh.size != 1 || done.isNotEmpty()) return null
        val h = fresh[0]
        // miejsce na literal: za koncem pierwszego segmentu (tylko odczyt), przed nastepnym, w tej samej stronie 4 KB
        val ro = all.firstOrNull { it.off == 0 && !it.exec && !it.write } ?: return null
        val lo = (ro.end + 15) and 15.inv()
        val next = all.filter { it.off > ro.off }.minOfOrNull { it.off } ?: return null
        if (lo + 16 > next || lo + 16 > ((ro.end + 0xFFF) and 0xFFF.inv()) || lo + 16 > d.size) return null
        if ((lo until lo + 16).any { d[it].toInt() != 0 }) return null
        val delta = (ro.va + (lo - ro.off)) - (h.seg.va + (h.ldr - h.seg.off))
        if (delta % 4 != 0L || delta < -(1L shl 20) || delta >= (1L shl 20)) return null
        val ldr = 0x9C000000.toInt() or ((((delta shr 2).toInt()) and 0x7FFFF) shl 5) or h.t
        return listOf(h.ldr to le(ldr), h.mov to le(0x52800040 or h.n), lo to want)
    }
}
