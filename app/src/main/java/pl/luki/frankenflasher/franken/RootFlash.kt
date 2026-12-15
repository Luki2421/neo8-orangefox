package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr

/**
 * Wgrywanie obrazu na TEN telefon (root) - skrypty dla su.
 *
 *  - [bootChain]: lancuch startowy i TrustZone Qualcomma - na dzialajacym telefonie nie wgrywamy nigdy (zly obraz
 *    = brak startu, czesto tylko EDL z autoryzacja); te partycje ida wylacznie kompletem przez fastboot z drugiego telefonu;
 *  - [probeScript]: tylko odczyt - prawdziwe urzadzenie za dowiazaniem by-name, PARTNAME z sysfs, montowanie (po maj:min,
 *    nie po nazwie sciezki), uzycie przez dm/swap (holders), rozmiar;
 *  - [writeScript]: JEDNO uruchomienie su: te same kontrole tuz przed zapisem, plik obrazu i partycja bez zmian od kopii,
 *    dd z pliku (nie z potoku), fsync, oproznienie cache urzadzenia i SHA-256 odczytane z nosnika.
 */
object RootFlash {
    private val BOOT_CHAIN = listOf("xbl*", "abl", "tz", "hyp", "devcfg", "keymaster", "aop*", "shrm", "cpucp*", "qupfw",
        "uefi", "uefisecapp", "imagefv", "multiimg*", "featenabler", "tzsc", "storsec", "apdp", "rtice", "pdp*", "soccp*", "secretkeeper")

    /** Partycja lancucha startowego / TrustZone (nazwa z _a/_b albo bez). */
    fun bootChain(name: String): Boolean {
        val n = name.lowercase().removeSuffix("_a").removeSuffix("_b")
        return BOOT_CHAIN.any { if (it.endsWith("*")) n.startsWith(it.dropLast(1)) else n == it }
    }

    private val SAFE_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9_.\\-]*")
    private val SAFE_PATH = Regex("/[A-Za-z0-9_./\\-]+")
    private val HEX64 = Regex("[0-9a-f]{64}")

    /** Nazwy i sciezki trafiaja do skryptu powloki - tylko bezpieczne znaki. */
    fun safeName(n: String) = SAFE_NAME.matches(n)
    private fun path(p: String): String { require(SAFE_PATH.matches(p)) { "sciezka: $p" }; return p }

    class Probe(val real: String, val block: Boolean, val part: Boolean, val partName: String, val mounted: Boolean,
                val holders: Int, val size: Long, val ro: String)

    fun probeScript(dev: String): String = """
d='${path(dev)}'
r=${'$'}(readlink -f "${'$'}d")
echo "REAL=${'$'}r"
[ -b "${'$'}r" ] && echo "BLOCK=1"
s=/sys/class/block/${'$'}(basename "${'$'}r")
[ -e "${'$'}s/partition" ] && echo "PART=1"
echo "PARTNAME=${'$'}(sed -n 's/^PARTNAME=//p' "${'$'}s/uevent" 2>/dev/null)"
m=${'$'}(cat "${'$'}s/dev" 2>/dev/null)
[ -n "${'$'}m" ] && grep -q "^[0-9]* [0-9]* ${'$'}m " /proc/self/mountinfo && echo "MOUNTED=1"
set -- ${'$'}(ls "${'$'}s/holders" 2>/dev/null); echo "HOLDERS=${'$'}#"
echo "SIZE=${'$'}(blockdev --getsize64 "${'$'}r" 2>/dev/null)"
echo "RO=${'$'}(cat "${'$'}s/ro" 2>/dev/null)"
""".trimStart()

    fun parseProbe(out: String): Probe {
        val m = out.lines().mapNotNull { l -> l.trim().split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        return Probe(m["REAL"].orEmpty(), m["BLOCK"] == "1", m["PART"] == "1", m["PARTNAME"].orEmpty(), m["MOUNTED"] == "1",
            m["HOLDERS"]?.toIntOrNull() ?: -1, m["SIZE"]?.toLongOrNull() ?: -1L, m["RO"].orEmpty())
    }

    /** Powody, dla ktorych [name] nie wolno zapisac ([expectSize] - rozmiar z listy partycji). Pusta lista = mozna. */
    fun problems(p: Probe, name: String, expectSize: Long): List<String> = buildList {
        if (!p.block) add(tr("$name: ${p.real.ifEmpty { "?" }} to nie urzadzenie blokowe", "$name: ${p.real.ifEmpty { "?" }} is not a block device", "$name: ${p.real.ifEmpty { "?" }} не блочное устройство"))
        else if (!p.part) add(tr("$name: ${p.real} to nie partycja (caly dysk?) - nie wgrywam", "$name: ${p.real} is not a partition (whole disk?) - not flashing", "$name: ${p.real} не раздел (весь диск?) - не прошиваю"))
        else if (p.partName != name) add(tr("$name: ${p.real} to partycja '${p.partName}', nie $name - nietypowy uklad by-name, nie wgrywam",
            "$name: ${p.real} is partition '${p.partName}', not $name - unusual by-name layout, not flashing",
            "$name: ${p.real} - это раздел '${p.partName}', а не $name - необычная схема by-name, не прошиваю"))
        if (p.mounted) add(tr("$name jest zamontowana (${p.real}) - wgraj ja z recovery albo fastboot", "$name is mounted (${p.real}) - flash it from recovery or fastboot", "$name смонтирован (${p.real}) - прошейте из recovery или fastboot"))
        if (p.holders != 0) add(tr("$name jest w uzyciu (dm/swap: ${p.holders}) - nie wgrywam", "$name is in use (dm/swap: ${p.holders}) - not flashing", "$name используется (dm/swap: ${p.holders}) - не прошиваю"))
        if (p.size != expectSize) add(tr("$name: rozmiar ${p.size} B zamiast $expectSize B", "$name: size ${p.size} B instead of $expectSize B", "$name: размер ${p.size} Б вместо $expectSize Б"))
    }

    /**
     * Jedno uruchomienie su: kontrole -> dd -> SHA-256 z nosnika. Wyjscie: "OK <sha>" albo "ERR PRZED|ZAPIS|PO <powod>"
     * (PRZED = nic nie zapisano; ZAPIS/PO = partycja mogla zostac zmieniona - wgrac kopie).
     */
    fun writeScript(img: String, dev: String, name: String, size: Long, imgLen: Long, imgSha: String, bakSha: String): String {
        require(safeName(name) && HEX64.matches(imgSha) && HEX64.matches(bakSha) && size > 0 && imgLen in 1..size)
        return """
IMG='${path(img)}'; DEV='${path(dev)}'; NAME='$name'; SIZE=$size; N=$imgLen; SHA=$imgSha; BAK=$bakSha
pre() { echo "ERR PRZED ${'$'}1"; exit 1; }
H=
for c in "toybox sha256sum" sha256sum "/data/adb/magisk/busybox sha256sum" "/data/adb/ksu/bin/busybox sha256sum" "/data/adb/ap/bin/busybox sha256sum"; do
  h=${'$'}(printf abc | ${'$'}c 2>/dev/null); h=${'$'}{h%% *}
  [ "${'$'}h" = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad ] && { H=${'$'}c; break; }
done
[ -n "${'$'}H" ] || pre "brak sha256sum (toybox/busybox) - bez sprawdzenia nie wgrywam"
sum() { x=${'$'}(${'$'}H 2>/dev/null); echo "${'$'}{x%% *}"; }
r=${'$'}(readlink -f "${'$'}DEV")
[ -b "${'$'}r" ] || pre "${'$'}DEV nie wskazuje urzadzenia blokowego (${'$'}r)"
s=/sys/class/block/${'$'}(basename "${'$'}r")
[ -e "${'$'}s/partition" ] || pre "${'$'}r to nie partycja"
pn=${'$'}(sed -n 's/^PARTNAME=//p' "${'$'}s/uevent" 2>/dev/null)
[ "${'$'}pn" = "${'$'}NAME" ] || pre "${'$'}r to partycja '${'$'}pn', nie ${'$'}NAME"
m=${'$'}(cat "${'$'}s/dev" 2>/dev/null)
[ -n "${'$'}m" ] || pre "brak ${'$'}s/dev"
grep -q "^[0-9]* [0-9]* ${'$'}m " /proc/self/mountinfo && pre "${'$'}NAME jest zamontowana"
set -- ${'$'}(ls "${'$'}s/holders" 2>/dev/null); [ ${'$'}# = 0 ] || pre "${'$'}NAME w uzyciu: ${'$'}*"
z=${'$'}(blockdev --getsize64 "${'$'}r" 2>/dev/null)
[ "${'$'}z" = "${'$'}SIZE" ] || pre "rozmiar ${'$'}NAME: ${'$'}z zamiast ${'$'}SIZE"
[ -r "${'$'}IMG" ] || pre "root nie widzi pliku obrazu ${'$'}IMG"
[ "${'$'}(sum < "${'$'}IMG")" = "${'$'}SHA" ] || pre "plik obrazu zmienil sie od wybrania"
[ "${'$'}(sum < "${'$'}r")" = "${'$'}BAK" ] || pre "${'$'}NAME zmienila sie od zrobienia kopii - nie nadpisuje"
blockdev --setrw "${'$'}r" 2>/dev/null
dd if="${'$'}IMG" of="${'$'}r" bs=4194304 conv=notrunc,fsync 2>&1 || { echo "ERR ZAPIS dd zakonczyl sie bledem"; exit 1; }
sync
blockdev --flushbufs "${'$'}r" 2>/dev/null
g=${'$'}(head -c ${'$'}N "${'$'}r" | sum)
[ "${'$'}g" = "${'$'}SHA" ] || { echo "ERR PO suma odczytana z nosnika ${'$'}g zamiast ${'$'}SHA"; exit 1; }
echo "OK ${'$'}g"
""".trimStart()
    }
}
