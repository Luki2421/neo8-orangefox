package pl.luki.frankenflasher.franken

import java.io.IOException

/**
 * Skrypt recovery (update-binary) hybrid ZIP-a. Kolejnosc:
 *  1. kontrola, nic nie jest zapisywane: telefon (projekt / kod / platforma), aktywny slot, rozmiar super, kazda partycja
 *     istnieje i miesci obraz, pliki leza w ZIP-ie tam, gdzie zapisal je builder, SHA-256 kazdego obrazu; gdy ZIP zawiera
 *     lancuch startowy - ARB kazdego podpisanego obrazu nie moze byc nizszy niz w telefonie;
 *  2. slot NIEAKTYWNY: zapis, odczyt z nosnika, porownanie SHA-256. Blad = aktywny slot i system bez zmian;
 *  3. slot aktywny, tak samo. Przy lancuchu startowym telefon w tym czasie wskazuje na slot juz sprawdzony - przerwany
 *     zapis (zasilanie, blad) zostawia kompletny lancuch, czyli dzialajacy fastboot;
 *  4. super: metadane i partycje logiczne, tez z odczytem; na koncu slot A.
 * Pierwszy blad konczy instalacje.
 */
internal class RecoveryScript(
    private val phys: List<Img>,
    private val meta: Img,
    /** Partycje logiczne slotu A i ich poczatek w super (bajty). */
    private val logical: List<Pair<Img, Long>>,
    private val superSize: Long,
    /** Lancuch startowy bazy, ktorego nie ma w ZIP-ie: porownanie z telefonem. */
    private val kept: List<Img>,
    /** ZIP zawiera lancuch startowy. */
    private val chain: Boolean,
    private val phone: PhoneId?,
    private val notes: List<String>,
) {
    /** Obraz: [name] - partycja, [path] - plik w ZIP-ie, [header]/[data] - pozycje w ZIP-ie, [arb] - indeks anti-rollback. */
    class Img(val name: String, val path: String, val header: Long, val data: Long, val size: Long, val sha: String, val arb: Int? = null)

    /** Odcinek kopiowania dd: bloki [bs] B; [skip], [seek], [count] w blokach. */
    private class Seg(val bs: Long, val skip: Long, val seek: Long, val count: Long)

    companion object {
        private const val MB = 1L shl 20
        /** Numer projektu OPLUS (androidboot.prjname, oplus,project-id w DTS) - nie zalezy od nazwy wpisanej w recovery. */
        private val PROJECT = mapOf("RE6402L1" to "25602")

        /** Dokladnie [size] bajtow od [src] do celu od [dst]: bloki 1 MB, potem 4 KB, reszta po 1 B. */
        private fun segs(src: Long, dst: Long, size: Long): List<Seg> {
            if (src % MB != 0L || dst % MB != 0L) throw IOException("Wyrownanie: $src $dst $size")
            val out = ArrayList<Seg>()
            val mb = size / MB
            if (mb > 0) out += Seg(MB, src / MB, dst / MB, mb)
            var done = mb * MB
            val k4 = (size - done) / 4096
            if (k4 > 0) out += Seg(4096, (src + done) / 4096, (dst + done) / 4096, k4)
            done += k4 * 4096
            if (size > done) out += Seg(1, src + done, dst + done, size - done)
            return out
        }
        private fun wrArgs(src: Long, dst: Long, size: Long) = segs(src, dst, size).joinToString(" ") { "${it.bs} ${it.skip} ${it.seek} ${it.count}" }
        private fun rdArgs(src: Long, size: Long) = segs(src, 0, size).joinToString(" ") { "${it.bs} ${it.skip} ${it.count}" }
    }

    private val s = StringBuilder(SCRIPT_HEAD.replace('§', '$'))
    private fun line(l: String) { s.append(l.replace('§', '$')).append('\n') }
    private fun q(t: String) = t.replace("\"", "'").replace("$", "").replace("`", "'").replace("\\", "/")

    fun text(): String {
        val images = phys + meta + logical.map { it.first }
        notes.forEach { line("ui \"- ${q(it)}\"") }
        line("ui \"- 1/3 Kontrola - nic nie jest zapisywane / checks - nothing is written\"")
        line("command -v dd >/dev/null 2>&1 || die \"brak dd w recovery / no dd in recovery\"")
        phone.let { p -> line("who ${p?.device?.let { PROJECT[it] } ?: "-"} ${p?.device ?: "-"} ${p?.platform ?: "-"} \"${q(p?.model ?: p?.device ?: p?.platform ?: "-")}\"") }
        line("ui \"- Aktywny slot / active slot: §CUR\"")
        line("[ -e \"§BD/super\" ] || die \"brak partycji super / no super partition\"")
        line("wok \"§BD/super\" super")
        line("v=§(secs \"§BD/super\")")
        line("[ -n \"§v\" ] || die \"nie mozna odczytac rozmiaru super - nie wiadomo, czy ZIP pasuje do telefonu / cannot read super size\"")
        line("[ \"§v\" = ${superSize / 512} ] || die \"super w telefonie: §v sektorow, w ZIP: ${superSize / 512} - inny model? / super size differs - wrong model?\"")
        for (e in phys) line("need ${e.name} ${(e.size + 511) / 512}")
        for (e in images) line("hdr ${e.header} ${e.header + 30} ${e.path.toByteArray(Charsets.UTF_8).size} \"${e.path}\"")
        line("lg \"  partycje i uklad ZIP: ok\"")
        line("SHA=")
        line("for c in \"toybox sha256sum\" sha256sum \"busybox sha256sum\"; do")
        line("  h=§(printf abc | §c 2>/dev/null); h=§{h%% *}")
        line("  [ \"§h\" = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad ] && { SHA=§c; break; }")
        line("done")
        line("[ -n \"§SHA\" ] || die \"brak sha256sum w recovery - nie mozna sprawdzic obrazow / no sha256sum in recovery\"")
        bootChain()
        line("ui \"- SHA-256: ${images.size} obrazow, ${images.sumOf { it.size } / MB} MB...\"")
        for (e in images) line("chk \"${e.path}\" ${e.sha} ${rdArgs(e.data, e.size)}")
        line("ui \"- Kontrola OK / checks OK\"")

        line("ui \"- 2/3 Firmware: ${phys.size} partycji na slot / partitions per slot\"")
        line("for m in /system_root /system /vendor /product /odm /system_ext; do umount -l §m 2>/dev/null; done")
        line("slot_write() {")
        line(":")
        for (e in phys) line("pw \"§1\" ${e.name} ${wrArgs(e.data, 0, e.size)}")
        line("}")
        line("slot_check() {")
        line("flush")
        for (e in phys) line("pc \"§1\" ${e.name} ${e.sha} ${rdArgs(0, e.size)}")
        line("}")
        line("STAGE=1")
        line("ui \"- Slot §OTHER (nieaktywny / inactive)\"")
        line("slot_write §OTHER")
        line("slot_check §OTHER")
        line("ui \"  slot §OTHER: odczyt zgodny / read-back OK\"")
        if (chain) {
            line("ui \"  lancuch startowy: na czas zapisu slotu §CUR telefon startuje ze slotu §OTHER\"")
            line("bootctl set-active-boot-slot §(num §OTHER) >/dev/null 2>&1 || fail \"bootctl nie przelaczyl slotu na §OTHER / bootctl failed\"")
        }
        line("STAGE=2")
        line("ui \"- Slot §CUR (aktywny / active)\"")
        line("slot_write §CUR")
        line("slot_check §CUR")
        line("ui \"  slot §CUR: odczyt zgodny / read-back OK\"")

        line("ui \"- 3/3 System: ${logical.size} partycji w super / partitions in super\"")
        // stare mapowania partycji logicznych (dm) - recovery (AERA) mogl je miec otwarte; po zmianie tablicy super
        // zostalyby nieaktualne i odswiezanie partycji w recovery sie zawiesza
        line("ui \"- super: odmapowanie starych partycji / unmapping old partitions\"")
        line("for n in ${logical.joinToString(" ") { it.first.name }}; do for x in _a _b; do d=/dev/block/mapper/§n§x; [ -e §d ] || continue; " +
            "umount -l §(grep \"§(readlink -f §d) \" /proc/mounts | cut -d' ' -f2) 2>/dev/null; " +
            "dmctl delete §n§x >/dev/null 2>&1 || dmsetup remove §n§x >/dev/null 2>&1; lg \"  unmap §n§x\"; done; done")
        line("STAGE=3")
        // Virtual A/B: niedokonczona aktualizacja OTA (snapshoty) w /metadata zablokowalaby start z nowym super
        // (to samo robi "fastboot snapshot-update cancel")
        line("ui \"- Virtual A/B: czyszczenie stanu aktualizacji OTA / clearing OTA update state\"")
        line("MNT=0; grep -q \" /metadata \" /proc/mounts || { mount /metadata 2>/dev/null && MNT=1; }")
        line("if [ -d /metadata/ota ]; then rm -f /metadata/ota/state /metadata/ota/snapshot-boot 2>/dev/null; rm -rf /metadata/ota/snapshots/* 2>/dev/null; lg \"  /metadata/ota: stan wyczyszczony\"; fi")
        line("[ §MNT = 1 ] && umount /metadata 2>/dev/null")
        line("ui \"- super: metadane / metadata\"")
        line("wr \"§BD/super\" super_meta ${wrArgs(meta.data, 0, meta.size)}")
        line("ui \"- super: partycje logiczne / logical partitions (slot a)\"")
        for ((e, off) in logical) {
            line("ui \"  ${e.name}_a\"")
            line("wr \"§BD/super\" ${e.name}_a ${wrArgs(e.data, off, e.size)}")
            val pad = (4096 - e.size % 4096) % 4096
            if (pad > 0) line("zf \"§BD/super\" ${e.name}_a ${off + e.size} $pad")
        }
        line("ui \"- super: odczyt kontrolny / read-back\"")
        line("flush")
        line("vs \"§BD/super\" super_meta ${meta.sha} ${rdArgs(0, meta.size)}")
        for ((e, off) in logical) line("vs \"§BD/super\" ${e.name}_a ${e.sha} ${rdArgs(off, e.size)}")
        line("ui \"- Zapisano i sprawdzono: ${phys.size} x 2 sloty + super (${logical.size}) / all written and verified\"")
        line("if command -v bootctl >/dev/null 2>&1; then")
        line("  bootctl set-active-boot-slot 0 || { ui \"! Wszystko zapisane, ale bootctl nie ustawil slotu A - ustaw recznie: Reboot > Slot A\"; ui \"! All written, but bootctl failed - set slot A manually\"; exit 1; }")
        line("  ui \"- Aktywny slot / active slot: a\"")
        line("else ui \"- Ustaw slot A w recovery (Reboot > Slot A) / set slot A in recovery\"; fi")
        line("ui \"- GOTOWE / DONE. Przy zmianie systemu zrob Format Data / Format Data when changing system\"")
        line("exit 0")
        return s.toString()
    }

    private fun bootChain() {
        if (chain) {
            val signed = phys.filter { it.arb != null }
            line("[ \"§(printf AB | od -An -v -tu1 2>/dev/null | tr -d ' \\n')\" = 6566 ] || die \"brak od w recovery - nie sprawdze ARB / no od in recovery, cannot check ARB\"")
            line("[ \"§(bootctl get-current-slot 2>/dev/null)\" = \"§(num §CUR)\" ] || die \"bootctl w recovery nie dziala - lancucha startowego nie wgram / bootctl does not work, boot chain not flashed\"")
            line("ui \"- ARB: ${signed.size} podpisanych obrazow lancucha startowego / signed boot chain images\"")
            line("ARBX=§(arb \"§(cur xbl_config)\")")
            line("[ -n \"§ARBX\" ] || die \"nie odczytano ARB telefonu (xbl_config) / cannot read the phone ARB\"")
            for (e in signed) line("roll ${e.name} ${e.arb}")
            line("[ -z \"§UP\" ] || ui \"  UWAGA: ARB telefonu wzrosnie na stale (§ARBX ->§UP) - starszego firmware juz nie wgrasz / ARB will be raised for good\"")
            line("[ -n \"§UP\" ] || ui \"  ARB bez zmian: §ARBX / ARB unchanged\"")
        } else if (kept.isNotEmpty()) {
            line("SAME=0; DIFF=")
            for (e in kept) line("same ${e.name} ${e.sha} ${rdArgs(0, e.size)}")
            line("ui \"- Lancuch startowy (xbl, tz, abl...): zostaje z telefonu / boot chain: kept\"")
            line("if [ -z \"§DIFF\" ]; then ui \"  taki sam jak w bazie: §SAME obrazow / same as in the base\"")
            line("else ui \"  INNY niz w bazie:§DIFF (zgodne: §SAME) / differs from the base\"")
            line("  ui \"  Jesli system nie wstanie: wgraj najpierw pelne OTA wersji z bazy / if it does not boot, flash the full OTA of the base first\"; fi")
        }
    }
}

/** Funkcje skryptu recovery (§ = $). Zmienne bez "local" - zgodne z mksh, ash i dash. */
private const val SCRIPT_HEAD = """#!/sbin/sh
# Franken Flasher - hybrid super flasher (recovery)
# 1) kontrola, nic nie jest zapisywane: telefon, super, partycje, uklad ZIP (przepakowany = odmowa), SHA-256, ARB
# 2) slot nieaktywny: zapis, odczyt z nosnika i SHA-256; dopiero potem slot aktywny, tak samo
# 3) super: metadane i partycje logiczne, tez z odczytem; slot A na koncu. Pierwszy blad konczy instalacje
OUTFD=/proc/self/fd/§2
ZIP="§3"
LOG="§{ZIP%.*}.log"
echo "Franken hybrid §(date)" > "§LOG" 2>/dev/null || LOG=/tmp/franken_hybrid.log
ui() { echo "ui_print §1" >> §OUTFD; echo "ui_print" >> §OUTFD; echo "§1" >> "§LOG"; }
lg() { echo "§1" >> "§LOG"; }
STAGE=0; CUR=; OTHER=; UP=
die() {
  ui "! §1"
  ui "! PRZERWANO PRZED ZAPISEM - nic nie zostalo zapisane"
  ui "! ABORTED BEFORE WRITING - nothing was written"
  exit 1
}
fail() {
  sync
  ui "! BLAD / ERROR: §1"
  case "§STAGE" in
    1) ui "! Zapis zatrzymany. Aktywny slot §CUR i system bez zmian - telefon uruchomi sie jak przed instalacja"
       ui "! Stopped. Active slot §CUR and the system are untouched - the phone boots as before" ;;
    2) ui "! Zapis zatrzymany: slot §OTHER kompletny, slot §CUR zapisany czesciowo"
       ui "! NIE uruchamiaj ponownie telefonu - wgraj ten ZIP jeszcze raz"
       ui "! Do NOT reboot - slot §CUR is partly written, flash this ZIP again" ;;
    *) ui "! Firmware w obu slotach kompletne, system w super NIE - nie uruchamiaj systemu"
       ui "! Wgraj ZIP ponownie albo flash_all na PC / flash the ZIP again or use flash_all on PC" ;;
  esac
  exit 1
}
BD=/dev/block/bootdevice/by-name
[ -d "§BD" ] || BD=/dev/block/by-name
prop() { getprop "§1" 2>/dev/null; }
# bootarg NAZWA - androidboot.NAZWA od bootloadera
bootarg() {
  v=§(sed -n "s/^androidboot[.]§1 *= *\"*\([^\", ]*\).*/\1/p" /proc/bootconfig 2>/dev/null | head -n 1)
  [ -n "§v" ] || v=§(tr ' ' '\n' < /proc/cmdline 2>/dev/null | sed -n "s/^androidboot[.]§1=//p" | head -n 1)
  echo "§v"
}
num() { case "§1" in a) echo 0 ;; *) echo 1 ;; esac; }
v=§(prop ro.boot.slot_suffix); [ -n "§v" ] || v=§(bootarg slot_suffix)
[ -n "§v" ] || case "§(bootctl get-current-slot 2>/dev/null)" in 0) v=_a ;; 1) v=_b ;; esac
case "§v" in _a|a) CUR=a; OTHER=b ;; _b|b) CUR=b; OTHER=a ;; esac
# who PROJEKT KOD PLATFORMA NAZWA ("-" = nieznane) - czy to telefon, dla ktorego jest ZIP: wystarczy zgodny projekt albo kod;
# odmowa, gdy nic sie nie zgadza, a telefon podaje cos innego
who() {
  prj=§(prop ro.boot.prjname); [ -n "§prj" ] || prj=§(bootarg prjname)
  [ -n "§prj" ] || prj=§(cat /proc/oplusVersion/prjName 2>/dev/null)
  plat=§(prop ro.board.platform)
  ids=
  for p in ro.product.device ro.build.product ro.product.vendor.device ro.product.odm.device ro.product.system.device \
    ro.product.model ro.product.vendor.model ro.product.odm.model; do ids="§ids §(prop §p)"; done
  lg "  telefon: projekt §{prj:--}, platforma §{plat:--}, recovery:§ids"
  [ -n "§CUR" ] || die "nie znam aktywnego slotu / unknown active slot"
  if [ "§1" != - ] && [ "§prj" = "§1" ]; then ui "- Telefon / phone: §4 (§prj)"; return 0; fi
  for v in §ids; do case "§v" in -) ;; "§2"|"§4") ui "- Telefon / phone: §4"; return 0 ;; esac; done
  [ "§1" = - ] || [ -z "§prj" ] || die "to inny telefon (projekt §prj), ZIP jest dla §4 (§1) / wrong phone"
  if [ "§2" != - ]; then
    for v in §ids; do case "§v" in RE[0-9]???*|OP[0-9]???*) die "to inny telefon (§v), ZIP jest dla §4 (§2) / wrong phone" ;; esac; done
  fi
  [ "§3" = - ] || [ -z "§plat" ] || [ "§plat" = "§3" ] || die "inna platforma (§plat), ZIP jest dla §4 (§3) / wrong platform"
  ui "- UWAGA: recovery nie podaje modelu telefonu; ZIP jest dla: §4 / phone model not confirmed"
}
# rozmiar w sektorach 512 B; liczby porownywane jako tekst albo male (powloka recovery bywa 32-bitowa)
secs() {
  v=§(blockdev --getsz "§1" 2>/dev/null)
  case "§v" in ''|*[!0-9]*) v=§(cat "/sys/class/block/§(basename "§(readlink -f "§1")")/size" 2>/dev/null) ;; esac
  case "§v" in ''|*[!0-9]*) v= ;; esac
  echo "§v"
}
# wok SCIEZKA NAZWA - partycja zapisywalna (nie zablokowana flaga ro)
wok() {
  [ -w "§1" ] || die "§2: brak prawa zapisu / not writable"
  [ "§(cat "/sys/class/block/§(basename "§(readlink -f "§1")")/ro" 2>/dev/null)" = 1 ] && die "§2: partycja tylko do odczytu (ro) / read-only partition"
  return 0
}
# need NAZWA SEKTORY - partycja fizyczna (para _a/_b albo pojedyncza) istnieje, jest zapisywalna i miesci obraz
need() {
  if [ -e "§BD/§{1}_a" ] || [ -e "§BD/§{1}_b" ]; then l="§{1}_a §{1}_b"; else l=§1; fi
  for p in §l; do
    [ -e "§BD/§p" ] || die "telefon nie ma partycji §p / partition §p not found"
    wok "§BD/§p" §p
    v=§(secs "§BD/§p")
    [ -n "§v" ] || die "nie mozna odczytac rozmiaru §p / cannot read size of §p"
    [ "§v" -ge "§2" ] || die "§p za mala: §v sektorow, obraz potrzebuje §2 / §p too small"
  done
}
# hdr NAGLOWEK POZ_NAZWY DL_NAZWY NAZWA - plik lezy tam, gdzie zapisal go builder
SIG=§(printf 'PK\003\004')
hdr() {
  [ "§(dd if="§ZIP" bs=1 skip=§1 count=4 2>/dev/null)" = "§SIG" ] &&
  [ "§(dd if="§ZIP" bs=1 skip=§2 count=§3 2>/dev/null)" = "§4" ] ||
    die "ZIP zmieniony (przepakowany albo uszkodzony): §4 nie lezy tam, gdzie zapisal go Franken / ZIP repacked or damaged"
}
# rd PLIK bs skip count ... - wskazane bajty na stdout
rd() { f=§1; shift; while [ §# -ge 3 ]; do dd if="§f" bs=§1 skip=§2 count=§3 2>/dev/null; shift 3; done; }
# chk NAZWA SHA256 bs skip count ... - obraz w ZIP-ie
chk() {
  n=§1; h0=§2; shift 2
  h=§(rd "§ZIP" "§@" | §SHA); h=§{h%% *}
  [ "§h" = "§h0" ] || die "§n: SHA-256 niezgodne - ZIP uszkodzony / checksum mismatch, damaged ZIP"
  lg "  sha256 ok §n"
}
# zapis z oproznieniem pamieci podrecznej nosnika, jesli dd w recovery to potrafi
SYNC=notrunc
dd if=/dev/zero of=/tmp/.franken_dd bs=1 count=1 conv=notrunc,fsync 2>/dev/null && SYNC=notrunc,fsync
rm -f /tmp/.franken_dd
flush() { sync; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null; return 0; }
# wr CEL NAZWA bs skip seek count ... - zapis dokladnie tych bajtow; blad = koniec
wr() {
  t=§1; n=§2; shift 2
  while [ §# -ge 4 ]; do
    dd if="§ZIP" of="§t" bs=§1 skip=§2 seek=§3 count=§4 conv=§SYNC 2>>"§LOG" || fail "§n: zapis / write"
    shift 4
  done
  lg "  ok §n"
}
# vs CEL NAZWA SHA256 bs skip count ... - odczyt zapisanych bajtow z nosnika
vs() {
  t=§1; n=§2; h0=§3; shift 3
  blockdev --flushbufs "§t" 2>/dev/null
  h=§(rd "§t" "§@" | §SHA); h=§{h%% *}
  [ "§h" = "§h0" ] || fail "§n: odczyt po zapisie inny niz obraz / read-back mismatch"
  lg "  odczyt ok §n"
}
# zf CEL NAZWA OD ILE - zera do konca ostatniego bloku 4 KB partycji logicznej (jak w super.img)
zf() { dd if=/dev/zero of="§1" bs=1 seek=§3 count=§4 conv=§SYNC 2>>"§LOG" || fail "§2: zapis / write"; }
# tgt a|b NAZWA - partycja fizyczna w slocie; pojedyncza (bez _a/_b) tylko razem ze slotem aktywnym
tgt() {
  if [ -e "§BD/§{2}_a" ] || [ -e "§BD/§{2}_b" ]; then T=§{2}_§1; else [ "§1" = "§CUR" ] || return 1; T=§2; fi
}
pw() { tgt "§1" "§2" || return 0; shift 2; ui "  §T"; wr "§BD/§T" "§T" "§@"; }
pc() { tgt "§1" "§2" || return 0; shift 2; vs "§BD/§T" "§T" "§@"; }
# cur NAZWA - partycja, z ktorej telefon teraz startuje
cur() { if [ -e "§BD/§{1}_§CUR" ]; then echo "§BD/§{1}_§CUR"; else echo "§BD/§1"; fi; }
# same NAZWA SHA256 bs skip count ... - czy obraz lancucha startowego w telefonie jest taki jak w bazie
same() {
  n=§1; h0=§2; shift 2
  f=§(cur "§n"); [ -e "§f" ] || return 0
  h=§(rd "§f" "§@" | §SHA); h=§{h%% *}
  if [ "§h" = "§h0" ]; then SAME=§((SAME+1)); else DIFF="§DIFF §n"; fi
}
# by PLIK OD ILE - bajty jako liczby dziesietne
by() { dd if="§1" bs=1 skip=§2 count=§3 2>/dev/null | od -An -v -tu1; }
# arb PLIK - indeks anti-rollback podpisanego obrazu (ELF 32/64), pusto = nie odczytano; ten sam algorytm co BootChain.arbIndex
arb() {
  f=§1
  set -- §(by "§f" 0 64)
  [ §# = 64 ] && [ "§1 §2 §3 §4 §6" = "127 69 76 70 1" ] || return 0
  case "§5" in
    2) w=64; shift 32; [ "§5§6§7§8" = 0000 ] || return 0; po="§1 §2 §3 §4"; shift 22 ;;
    1) w=32; shift 28; po="§1 §2 §3 §4"; shift 14 ;;
    *) return 0 ;;
  esac
  ps=§((§1+§2*256)); pn=§((§3+§4*256))
  [ §pn -ge 1 ] && [ §pn -le 128 ] && [ §ps -ge §((w == 64 ? 56 : 32)) ] && [ §ps -le 256 ] || return 0
  set -- §po; [ §4 -lt 64 ] || return 0
  po=§((§1+§2*256+§3*65536+§4*16777216))
  last=; hash=
  set -- §(by "§f" §po §((ps*pn)))
  [ §# = §((ps*pn)) ] || return 0
  while [ §# -ge §ps ]; do
    if [ §w = 64 ]; then fl=§8; o="§9 §{10} §{11} §{12}"; hi="§{13}§{14}§{15}§{16}§{37}§{38}§{39}§{40}"; sz="§{33}§{34}§{35}§{36}"
    else fl=§{28}; o="§5 §6 §7 §8"; hi=00000000; sz="§{17}§{18}§{19}§{20}"; fi
    if [ "§1§2§3§4" = 0000 ] && [ "§sz" != 0000 ] && [ "§hi" = 00000000 ]; then
      last=§o; [ §((fl & 7)) = 2 ] && hash=§o
    fi
    shift §ps
  done
  [ -n "§hash" ] || hash=§last
  [ -n "§hash" ] || return 0
  set -- §hash; [ §4 -lt 64 ] || return 0
  so=§((§1+§2*256+§3*65536+§4*16777216)); k=0
  set -- §(by "§f" §so 256)
  while [ §# -ge 36 ]; do
    if [ "§2§3§4§7§8§{11}§{12}§{15}§{16}§{19}§{20}" = 00000000000 ] && [ §1 -ge 1 ] && [ §1 -le 10 ]; then
      c=§((§5+§6*256)); q=§((§9+§{10}*256)); e=§((§{13}+§{14}*256)); h=§((§{17}+§{18}*256))
      if [ §c -le 4096 ] && [ §q -le 16384 ] && [ §e -ge 12 ] && [ §e -le 16384 ] && [ §h -le 16384 ]; then
        set -- §(by "§f" §((so+k+36+c+q+8)) 4)
        [ "§2§3§4" = 000 ] && echo §1
        return 0
      fi
    fi
    shift 4; k=§((k+4))
  done
  return 0
}
# roll NAZWA ARB - indeks obrazu w ZIP-ie nie moze byc nizszy niz tego, z ktorego telefon teraz startuje
roll() {
  a=§(arb "§(cur "§1")"); [ -n "§a" ] || a=§ARBX
  lg "  ARB §1: telefon §a, ZIP §2"
  [ "§2" -ge "§a" ] || die "§1: ARB w ZIP-ie §2, w telefonie §a - telefon by nie wystartowal (9008) / ARB too low, the phone would not boot"
  [ "§2" = "§a" ] || case " §UP " in *" §2 "*) ;; *) UP="§UP §2" ;; esac
}
ui "- Log: §LOG"
ui "**************************************"
ui " Franken Flasher - hybrid super flasher"
ui "**************************************"
"""
