package pl.luki.frankenflasher.franken

/**
 * flash_all.sh i flash_all.bat (hybrid ZIP i Super flasher), telefon w bootloaderze. Kolejnosc:
 *  1. same kontrole: tryb, telefon, stan OTA, rozmiar super i KAZDA partycja (istnieje w obu slotach i miesci obraz) -
 *     brak jednej z nich konczy skrypt, zanim cokolwiek zostanie zapisane;
 *  2. firmware: najpierw slot nieaktywny, potem aktywny (jawne nazwy z _a/_b zamiast --slot=all). Przy lancuchu startowym
 *     telefon na czas zapisu slotu aktywnego wskazuje na slot juz zapisany;
 *  3. super, partycje logiczne w fastbootd, na koncu slot A.
 * fastboot nie potrafi odczytac tego, co zapisal - kontrole z odczytem ma tylko instalator w recovery.
 */
internal class PcScripts(
    private val phys: List<Img>,
    private val superSize: Long,
    /** Caly super (sparse) wgrywany w fastbootd. */
    private val superImage: String? = null,
    /** Naglowek super (metadane) wgrywany w bootloaderze; partycje [logical] potem w fastbootd. */
    private val superMeta: String? = null,
    private val logical: List<Pair<String, String>> = emptyList(),
    /** Opis lancucha startowego w paczce, null = nie ma go tam. */
    private val chain: String? = null,
    private val phone: PhoneId? = null,
    private val notes: List<String> = emptyList(),
) {
    /** [path] wzgledem folderu skryptu, z "/"; [options] - opcje fastboot przed "flash". */
    class Img(val name: String, val path: String, val size: Long, val options: String = "")

    private val hex = java.lang.Long.toHexString(superSize)
    private val label = phone?.label ?: "?"
    private val ids = listOfNotNull(phone?.device, phone?.platform, phone?.model)

    fun sh(): String {
        fun q(t: String) = "'" + t.replace("'", "") + "'"
        val b = StringBuilder(SH_HEAD.replace('§', '$'))
        fun line(l: String) { b.append(l.replace('§', '$')).append('\n') }
        notes.forEach { line("echo ${q(it)}") }
        line("§FB devices")
        line("echo '1/3 Kontrola - nic nie jest zapisywane / checks - nothing is written'")
        line("[ \"§(var is-userspace)\" != yes ] || stop 'telefon jest w fastbootd - uruchom go w trybie BOOTLOADER / reboot to the bootloader'")
        line("S=§(size super)")
        line("[ -n \"§S\" ] || stop 'nie odczytano rozmiaru super / cannot read the super size'")
        line("[ \"§S\" = $superSize ] || stop \"rozmiar super w telefonie: §S B, w paczce: $superSize B - inny model? / wrong model?\"")
        line("[ \"§(var snapshot-update-status)\" = none ] || stop 'niedokonczona aktualizacja OTA albo nieznany jej stan / OTA active or unknown'")
        line("CUR=§(var current-slot); CUR=§{CUR#_}")
        line("case \"§CUR\" in a) OTHER=b ;; b) OTHER=a ;; *) stop 'nie odczytano aktywnego slotu / cannot read the active slot' ;; esac")
        line("P=§(var product)")
        line("echo \"Telefon: product=§P, aktywny slot: §CUR. Paczka jest dla: $label\"")
        if (ids.isNotEmpty()) line("case \"§P\" in ${ids.joinToString("|") { "'$it'" }}) ;; *) sure 'Bootloader podaje inna nazwe niz paczka. Czy to na pewno ten telefon? / is this the right phone?' ;; esac")
        line("[ -n \"§(size boot_a)§(size boot)\" ] || { sure 'Bootloader nie podaje rozmiarow partycji - nie sprawdze, czy wszystkie istnieja. Kontynuowac bez tej kontroli? / continue without the partition check?'; BLIND=1; }")
        for (e in phys) line("need ${e.name} ${e.size}")
        line("[ -n \"§BLIND\" ] || echo '  partycje: ok'")
        if (chain != null) {
            line("echo '! Paczka zawiera LANCUCH STARTOWY ($chain).'")
            line("echo '! fastboot nie pokazuje ARB telefonu. Jesli jest wyzszy niz w paczce, telefon nie wstanie (tryb 9008).'")
            line("sure 'Wgrac lancuch startowy? / flash the boot chain?'")
        }
        line("echo \"2/3 Firmware: najpierw slot §OTHER (nieaktywny), potem §CUR\"")
        line("slot() {")
        for (e in phys) line("put \"§1\" ${e.name} '${e.path}'" + (if (e.options.isEmpty()) "" else " ${e.options}"))
        line("return 0")
        line("}")
        line("STAGE=1")
        line("slot §OTHER")
        if (chain != null) line("§FB --set-active=§OTHER || bad \"set-active=§OTHER\"")
        line("STAGE=2")
        line("slot §CUR")
        if (chain != null) line("§FB --set-active=§CUR || bad \"set-active=§CUR\"")
        line("STAGE=3")
        if (superMeta != null) line("§FB flash super '$superMeta' || bad super")
        line("echo '3/3 System w fastbootd / system in fastbootd'")
        line("§FB reboot fastboot || bad 'reboot fastboot'")
        line("[ \"§(var snapshot-update-status)\" = none ] || bad 'OTA active or unknown'")
        if (superImage != null) line("§FB flash super '$superImage' || bad super")
        for ((n, p) in logical) line("§FB flash ${n}_a '$p' || bad ${n}_a")
        line("printf 'Wyczyscic dane? / wipe data? (t/n): '; read W || W=n")
        line("case \"§W\" in t|T|y|Y) §FB -w || bad wipe ;; esac")
        line("§FB --set-active=a || bad 'set-active=a'")
        line("§FB reboot || bad reboot")
        line("echo OK")
        return b.toString()
    }

    fun bat(): String {
        // ASCII, bez znakow specjalnych cmd; bez "setlocal enabledelayedexpansion" (psuje nazwy folderow z "!")
        fun t(x: String) = x.replace(Regex("[%&|<>^()\"!]"), "")
        val b = StringBuilder()
        fun line(l: String) { b.append(l).append("\r\n") }
        // zamiast "||": osobna linia ze sprawdzeniem kodu - dziala tak samo w kazdej wersji cmd (i w Wine, gdzie sa testy)
        fun call(l: String, onError: String) { line("call $l"); line("if errorlevel 1 $onError") }
        fun fb(l: String, onError: String) { line("%FB% $l"); line("if not \"%errorlevel%\"==\"0\" $onError") }
        line("@echo off")
        line("setlocal")
        line("cd /d \"%~dp0\"")
        line("set \"FB=fastboot\"")
        line("if exist platform-tools\\fastboot.exe set \"FB=platform-tools\\fastboot.exe\"")
        line("echo Franken Flasher - telefon w trybie BOOTLOADER, nie fastbootd")
        notes.forEach { line("echo ${t(it)}") }
        fb("devices", "goto nic")
        line("pause")
        line("echo 1/3 Kontrola - nic nie jest zapisywane / checks - nothing is written")
        line("call :var is-userspace")
        line("if /i \"%V%\"==\"yes\" goto fbd")
        line("call :size super")
        line("if not defined V goto nosuper")
        line("if /i not \"%V%\"==\"0x$hex\" goto badsize")
        line("call :var snapshot-update-status")
        line("if /i not \"%V%\"==\"none\" goto ota")
        line("set \"CUR=\"")
        line("call :var current-slot")
        line("if /i \"%V%\"==\"a\" set \"CUR=a\"")
        line("if /i \"%V%\"==\"b\" set \"CUR=b\"")
        line("if not defined CUR goto noslot")
        line("set \"OTHER=a\"")
        line("if \"%CUR%\"==\"a\" set \"OTHER=b\"")
        line("call :var product")
        line("echo Telefon: product=%V%, aktywny slot: %CUR%. Paczka jest dla: ${t(label)}")
        if (ids.isNotEmpty()) {
            for (i in ids) line("if /i \"%V%\"==\"${t(i)}\" goto model")
            line("echo Bootloader podaje inna nazwe niz paczka. Czy to na pewno ten telefon? / is this the right phone?")
            call(":sure", "goto nic")
            line(":model")
        }
        line("set \"BLIND=\"")
        line("call :size boot_a")
        line("if defined V goto sizes")
        line("call :size boot")
        line("if defined V goto sizes")
        line("echo Bootloader nie podaje rozmiarow partycji - nie sprawdze, czy wszystkie istnieja. Kontynuowac bez tej kontroli? / continue without the partition check?")
        call(":sure", "goto nic")
        line("set \"BLIND=1\"")
        line(":sizes")
        for (e in phys) call(":need ${e.name} ${minOf(e.size, Int.MAX_VALUE.toLong())}", "goto nic")
        line("if not defined BLIND echo   partycje: ok")
        if (chain != null) {
            line("echo UWAGA: paczka zawiera LANCUCH STARTOWY - ${t(chain)}")
            line("echo fastboot nie pokazuje ARB telefonu. Jesli jest wyzszy niz w paczce, telefon nie wstanie - tryb 9008.")
            call(":sure", "goto nic")
        }
        line("echo 2/3 Firmware: najpierw slot %OTHER% - nieaktywny, potem %CUR%")
        call(":slot %OTHER%", "goto zly1")
        if (chain != null) fb("--set-active=%OTHER%", "goto zly1")
        call(":slot %CUR%", "goto zly2")
        if (chain != null) fb("--set-active=%CUR%", "goto zly2")
        if (superMeta != null) fb("flash super \"${superMeta.replace('/', '\\')}\"", "goto zly3")
        line("echo 3/3 System w fastbootd / system in fastbootd")
        fb("reboot fastboot", "goto zly3")
        line("call :var snapshot-update-status")
        line("if /i not \"%V%\"==\"none\" goto zly3")
        if (superImage != null) fb("flash super \"${superImage.replace('/', '\\')}\"", "goto zly3")
        for ((n, p) in logical) fb("flash ${n}_a \"${p.replace('/', '\\')}\"", "goto zly3")
        line("set \"W=\"")
        line("set /p W=Wyczyscic dane / wipe data? [t/n]: ")
        line("if /i \"%W%\"==\"t\" set \"W=y\"")
        line("if /i not \"%W%\"==\"y\" goto nowipe")
        fb("-w", "goto zly3")
        line(":nowipe")
        fb("--set-active=a", "goto zly3")
        fb("reboot", "goto zly3")
        line("echo OK")
        line("pause")
        line("exit /b 0")
        line("")
        line(":slot")
        for (e in phys) call(":put %1 ${e.name} \"${e.path.replace('/', '\\')}\" \"${e.options}\"", "exit /b 1")
        line("exit /b 0")
        b.append(BAT_TAIL.replace("@SUPER@", superSize.toString()).replace("@SPACE@", " ").lines().joinToString("\r\n"))
        return b.toString()
    }
}

/** § = $. Dziala w dash, bash 3.2 (macOS) i busybox. */
private const val SH_HEAD = """#!/bin/sh
# Franken Flasher - flash_all (PC): 1) kontrole, 2) slot nieaktywny, potem aktywny, 3) system
cd "§(dirname "§0")" || exit 1
FB=fastboot
[ -x platform-tools/fastboot ] && FB=platform-tools/fastboot
STAGE=0; CUR=; OTHER=
stop() { echo "! §1"; echo '! Nic nie zapisano / nothing was written'; exit 1; }
bad() {
  echo "! BLAD / ERROR: §1"
  case "§STAGE" in
    1) echo "! Aktywny slot §CUR i system bez zmian / active slot §CUR and the system are untouched" ;;
    2) echo "! Slot §OTHER kompletny, slot §CUR zapisany czesciowo. NIE restartuj telefonu - uruchom skrypt jeszcze raz"
       echo "! Slot §CUR is partly written. Do NOT reboot the phone - run this script again" ;;
    *) echo '! Firmware kompletne, system NIE. Uruchom telefon w bootloaderze i skrypt jeszcze raz'
       echo '! The system is incomplete. Reboot to the bootloader and run this script again' ;;
  esac
  exit 1
}
sure() { echo "§1"; printf 'Wpisz TAK, zeby kontynuowac / type TAK to continue: '; read W || W=; [ "§W" = TAK ] || stop 'przerwane / cancelled'; }
# var NAZWA - zmienna bootloadera; pusto = telefon jej nie zna
var() { §FB getvar "§1" 2>&1 | tr -d '\r' | sed -n "s/^§1: *//p" | head -n 1; }
# size PARTYCJA - rozmiar w bajtach; pusto = telefon nie ma takiej partycji
size() {
  v=§(var "partition-size:§1")
  case "§v" in 0[xX]*) v=§{v#0?} ;; *) return 0 ;; esac
  case "§v" in ''|*[!0-9a-fA-F]*) return 0 ;; esac
  echo §((0x§v))
}
ONE=' '; BLIND=
# need PARTYCJA BAJTY - istnieje w obu slotach (albo jest pojedyncza) i miesci obraz
need() {
  [ -z "§BLIND" ] || return 0
  a=§(size "§1_a"); b=§(size "§1_b")
  if [ -z "§a§b" ]; then a=§(size "§1"); b=§a; ONE="§ONE§1 "; fi
  [ -n "§a" ] && [ -n "§b" ] || stop "telefon nie ma partycji §1 (albo jednego jej slotu) / the phone has no partition §1"
  [ "§a" -ge "§2" ] && [ "§b" -ge "§2" ] || stop "§1: obraz (§2 B) nie miesci sie w partycji / the image does not fit"
}
# put SLOT PARTYCJA PLIK [opcje] - pojedyncza partycja tylko razem ze slotem aktywnym
put() {
  p=§2; f=§3
  case "§ONE" in *" §p "*) [ "§1" = "§CUR" ] || return 0 ;; *) p=§{p}_§1 ;; esac
  shift 3
  §FB "§@" flash "§p" "§f" || bad "§p"
}
echo 'Franken Flasher - telefon w trybie BOOTLOADER, nie fastbootd'
"""

private const val BAT_TAIL = """
:var
rem zmienna bootloadera do V; brak = V puste
set "V="
for /f "tokens=1,2 delims=: " %%a in ('%FB% getvar %1 2^>^&1') do if /i "%%a"=="%~1" set "V=%%b"
exit /b 0

:size
rem rozmiar partycji do V, 0x... bez zer na poczatku; V puste = telefon nie ma takiej partycji
set "V="
for /f "tokens=1,2,3 delims=: " %%a in ('%FB% getvar partition-size:%1 2^>^&1') do if /i "%%a"=="partition-size" if /i "%%b"=="%~1" set "V=%%c"
if not defined V exit /b 0
if /i "%V:~0,2%"=="0x" goto zera
set "V="
exit /b 0
:zera
if not "%V:~2,1%"=="0" exit /b 0
if "%V:~3%"=="" exit /b 0
set "V=0x%V:~3%"
goto zera

:need
rem need PARTYCJA BAJTY - istnieje w obu slotach albo jest pojedyncza i miesci obraz
if defined BLIND exit /b 0
call :size %1_a
set "NA=%V%"
call :size %1_b
set "NB=%V%"
if defined NA if defined NB goto need2
if defined NA goto brak
if defined NB goto brak
call :size %1
if not defined V goto brak
set "NA=%V%"
set "NB=%V%"
set "ONE_%~1=1"
:need2
call :less %NA% %2
if not errorlevel 1 goto mala
call :less %NB% %2
if not errorlevel 1 goto mala
exit /b 0
:brak
echo BLAD: telefon nie ma partycji %~1 / the phone has no partition %~1
exit /b 1
:mala
echo BLAD: %~1 - obraz %2 B nie miesci sie w partycji / the image does not fit
exit /b 1

:less
rem partycja %1, szesnastkowo, mniejsza niz %2 B? set /a liczy do 2 GB, wieksza partycja zawsze wystarcza
set "H=%~1zzzzzzzzzz"
if not "%H:~10,1%"=="z" exit /b 1
if "%H:~9,1%"=="z" goto less2
for %%d in (8 9 a b c d e f) do if /i "%H:~2,1%"=="%%d" exit /b 1
:less2
set "N=0"
set /a N=%~1
if %N% LSS %2 exit /b 0
exit /b 1

:put
rem put SLOT PARTYCJA PLIK OPCJE - pojedyncza partycja tylko razem ze slotem aktywnym
set "T=%~2_%~1"
if not defined ONE_%~2 goto put2
if /i not "%~1"=="%CUR%" exit /b 0
set "T=%~2"
:put2
%FB% %~4 flash %T% "%~3"
if "%errorlevel%"=="0" exit /b 0
echo BLAD zapisu / write error: %T%
exit /b 1

:sure
set "W="
set /p W=Wpisz TAK, zeby kontynuowac / type TAK to continue:@SPACE@
if "%W%"=="TAK" exit /b 0
exit /b 1

:fbd
echo BLAD: telefon jest w fastbootd - uruchom go w trybie BOOTLOADER / reboot to the bootloader
goto nic
:nosuper
echo BLAD: nie odczytano rozmiaru super / cannot read the super size
goto nic
:badsize
echo BLAD: rozmiar super w telefonie %V%, w paczce @SUPER@ B - inny model? / wrong model?
goto nic
:ota
echo BLAD: niedokonczona aktualizacja OTA albo nieznany jej stan / OTA active or unknown
goto nic
:noslot
echo BLAD: nie odczytano aktywnego slotu / cannot read the active slot
goto nic
:nic
echo Nic nie zapisano / nothing was written
pause
exit /b 1
:zly1
echo Aktywny slot %CUR% i system bez zmian / active slot %CUR% and the system are untouched
pause
exit /b 1
:zly2
echo Slot %OTHER% kompletny, slot %CUR% zapisany czesciowo. NIE restartuj telefonu - uruchom skrypt jeszcze raz
echo Slot %CUR% is partly written. Do NOT reboot the phone - run this script again
pause
exit /b 1
:zly3
echo Firmware kompletne, system NIE. Uruchom telefon w bootloaderze i skrypt jeszcze raz
echo The system is incomplete. Reboot to the bootloader and run this script again
pause
exit /b 1
"""
