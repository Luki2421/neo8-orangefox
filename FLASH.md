# Flashowanie (realme Neo 8 CN, RMX8899, DerpFest v17 mix 15R)

> **NIETESTOWANE na telefonie.** Kernel zbudowany ze źródeł LineageOS `lineage-24.0`
> (`android_kernel_oneplus_sm8850`, cel `canoe_perf`) z dodanym DTS płyty u9 (project-id 25602).

## Wymagania

- Odblokowany bootloader, działający `fastboot` i `fastbootd`.
- `vbmeta` z wyłączoną weryfikacją (tak jak przy Twoim mixie):
  `fastboot --disable-verity --disable-verification flash vbmeta vbmeta.img`
  (jeśli masz `vbmeta_system` / `vbmeta_vendor`, to samo dla nich).
  Bez tego vendor_dlkm/system_dlkm nie przejdą dm-verity i telefon się nie uruchomi.
- **Kopia zapasowa** obecnych obrazów (to te same pliki, które wrzuciłeś do release `neo8-kernel-base`):
  `boot`, `vendor_boot`, `dtbo`, `vendor_dlkm`, `system_dlkm`.

## Opcja A: recovery (AERA / OrangeFox), jeden zip

1. Skopiuj na telefon `neo8-lineage-kernel-N-recovery.zip` i `neo8-stock-kernel-restore.zip`.
2. W recovery: Instaluj, wybierz `neo8-lineage-kernel-N-recovery.zip`, potem uruchom system.

Zip sam ustala aktywny slot. Zanim cokolwiek zapisze, sprawdza: SoC (685/727), projekt 25602,
czy istnieją wszystkie partycje (dlkm w `/dev/block/mapper`), czy obrazy się mieszczą i czy
zgadzają się sumy SHA-256. Jeśli coś się nie zgadza, przerywa i nic nie zapisuje.
Kolejność zapisu: `vendor_dlkm`, `system_dlkm`, `dtbo`, `vendor_boot`, `boot`.

**Powrót:** w recovery zainstaluj `neo8-stock-kernel-restore.zip`, czyli Twoje obecne obrazy
(boot, vendor_boot, dtbo, vendor_dlkm, system_dlkm). Recovery nie zależy od nowego kernela,
o ile sama ma własny kernel; jeśli nie startuje, użyj opcji B z kopii.

Jeśli zip zgłosi brak `vendor_dlkm`/`system_dlkm`: zamontuj partycje w menu Montowanie
albo użyj opcji B.

## Opcja B: fastboot

### Kolejność

1. **fastbootd, jeszcze na starym kernelu** (sprawdzony, więc fastbootd na pewno działa):

   ```
   fastboot reboot fastboot
   fastboot flash vendor_dlkm vendor_dlkm.img
   fastboot flash system_dlkm system_dlkm.img
   ```

2. **bootloader:**

   ```
   fastboot reboot bootloader
   fastboot flash boot boot.img
   fastboot flash vendor_boot vendor_boot.img
   fastboot flash dtbo dtbo.img
   fastboot reboot
   ```

Wszystko idzie na bieżący slot, bez `--slot`.

## Sprawdzenie po starcie

```
uname -r                                   # 6.12.x-android16-... (LineageOS / ACK)
cat /proc/device-tree/model                # ... Panderio,u9
su -c 'dmesg | grep -iE "unknown symbol|disagrees about version|failed to load"'
su -c 'lsmod | wc -l'
```

## Powrót do poprzedniego stanu

1. `fastboot reboot bootloader`, potem `fastboot flash boot|vendor_boot|dtbo` ze swoich kopii.
2. `fastboot reboot fastboot`, potem `fastboot flash vendor_dlkm|system_dlkm` ze swoich kopii.
3. `fastboot reboot`

Jeśli telefon wisi na logo: wymuś bootloader (Vol− + Power) i zacznij od punktu 1.

## Co jeszcze warto wiedzieć

- **Root:** APatch łata kernel w `boot.img`, więc po flashu roota nie będzie. Załataj nowy
  `boot.img` w APatch i wgraj go. Magisk (`init_boot`) działa bez zmian.
- **AERA:** jeśli recovery korzysta z kernela z `boot` i ma własne moduły, dotyk/odszyfrowanie
  w recovery może przestać działać, dopóki AERA nie dostanie modułów z tego builda.
  `fastbootd` z kroku 1 działa jeszcze na starym kernelu, dlatego dlkm flashujemy najpierw.
- `boot.img` ma Twoje `os_version` / `os_patch_level` i właściwości AVB (`security_patch`).
  Patch level nie cofa się, więc klucze KeyMint i odszyfrowanie danych zostają nienaruszone.
- Szczegóły (które moduły odpadły, a które doszły jako zależności) są w `report.md` w release.
