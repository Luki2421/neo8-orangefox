# neo8-kernel: kernel LineageOS dla realme Neo 8 (RMX8899)

Kernel z [LineageOS/android_kernel_oneplus_sm8850](https://github.com/LineageOS/android_kernel_oneplus_sm8850)
(`lineage-24.0`, Android 17, GKI `android16-6.12`) dla **realme Neo 8 CN**, budowany na
GitHub Actions i przepakowywany do obrazów pod **DerpFest v17 (build 15R/Ace 6T) na Neo 8**.

| | |
|---|---|
| SoC | Snapdragon 8 Gen 5, platforma `alor` (SM8845); w drzewie LineageOS buduje się w celu `canoe_perf` |
| Płyta | `u9`, `oplus,project-id = 25602` (DTS z oficjalnych źródeł realme `RMX8899_16.0.3.542(CN01)`) |
| Najbliższe urządzenie w LineageOS | OnePlus 15R / Ace 6T (`macan`), ten sam SoC |
| Status | **nietestowany na telefonie** |

## Jak to działa

1. **build**: `repo sync` grupy `kernel-platform-612` z manifestu LineageOS i 3 repo kernela
   ([manifest](manifest/neo8_kernel.xml)), nałożenie
   [patcha u9](patches/sm8850-devicetrees/), potem
   `bazel run //vendor/oneplus/sm8850:canoe_perf_dist` z `dtbo_config` = u9.
   Wynik: artefakt `kernel-dist` (Image, DTB, `dtbo.img` z jednym wpisem u9, moduły).
2. **repack**: [`scripts/repack.py`](scripts/repack.py) bierze **Twoje obecne** obrazy z release
   `neo8-kernel-base` i podmienia w nich tylko kernel, DTB i moduły. Nagłówki, cmdline, bootconfig, fragmenty
   ramdysku, właściwości AVB i etykiety SELinux zostają. Każda lokalizacja modułów zachowuje swój
   zestaw nazw i `modules.load*`, a `modules.dep` jest generowany na nowo w formacie stocku.
   Wynik: release `neo8-kernel-N` z obrazami do flashowania i `report.md`.

## Obrazy bazowe (release `neo8-kernel-base`)

Zrzut z telefonu (root, Termux):

```
su -c 'S=$(getprop ro.boot.slot_suffix); D=/sdcard/neo8-base; mkdir -p $D
for p in boot vendor_boot dtbo; do dd if=/dev/block/by-name/$p$S of=$D/$p.img bs=4M; done
for p in vendor_dlkm system_dlkm; do dd if=/dev/block/mapper/$p$S of=$D/$p.img bs=4M; done'
```

Utwórz release z tagiem **`neo8-kernel-base`** i dołącz `boot.img`, `vendor_boot.img`, `vendor_dlkm.img`,
`system_dlkm.img` (opcjonalnie `dtbo.img`), mogą być spakowane w `.zip`. Potem uruchom workflow
**Neo8 LineageOS kernel** z zaznaczonym `skip_build`, żeby tylko przepakować, bez ponownego builda.

## Flashowanie

Najprościej: zip do recovery `neo8-lineage-kernel-N-recovery.zip` z release (AERA/OrangeFox);
powrót: `neo8-stock-kernel-restore.zip`. Fastboot i szczegóły: [FLASH.md](FLASH.md).

## Opcje

- `extra_vendor_modules.txt`: dodatkowe moduły (nazwy `.ko`, po jednej w linii) do vendor_dlkm
  i jego `modules.load`.
- `stock_modules.txt`: moduły brane z Twoich obecnych obrazów zamiast z nowego builda
  (kamera, dotyk HBP i stockowy, zmodyfikowany przez OPLUS scheduler WALT z modułami
  OPLUS; `?nazwa` = opcjonalny, pomijany automatycznie, jeśli się nie zgadza). `repack.py` sprawdza CRC (modversions) każdego importu względem nowego
  kernela i pozostałych modułów, dobiera potrzebne moduły stockowe i zatrzymuje build, jeśli
  coś się nie zgadza. Wynik jest w `report.md` i w adnotacjach joba.
- `dt_fixups.txt`: poprawki device tree nakładane na DTB/DTBO z builda (ścieżka węzła w
  scalonym drzewie u9, właściwość, wartość), sprawdzane po scaleniu. Teraz: regulator L5M
  (`cam_vio` wszystkich aparatów) włączony i stockowa tabela GPU (bez binu 1300 MHz z 15R,
  start 195 MHz) i parametry ładowania z Twojego obecnego DTBO, jak w stockowym DT.
- `cmdline_extra.txt`: parametry kernela dopisywane do cmdline w vendor_boot (parametr z tym
  samym kluczem jest podmieniany). Teraz: `workqueue.power_efficient=1`. Sprawdzenie na
  telefonie: `cat /sys/module/workqueue/parameters/power_efficient` → `Y`.

## Stockowy kernel: tylko cmdline w vendor_boot

`scripts/vendor_boot_cmdline.py` dopisuje parametry do cmdline stockowego `vendor_boot.img`
bez zmiany kernela: zmienia się tylko pole cmdline w nagłówku, ramdysk, DTB i bootconfig
zostają bajt w bajt, a stopka AVB wraca z tym samym rozmiarem, solą i właściwościami.

    python3 scripts/vendor_boot_cmdline.py vendor_boot.img vendor_boot.smooth.img \
      --avbtool avbtool.py workqueue.power_efficient=1 kfence.deferrable=1
    PARTIAL=1 scripts/make_recovery_zip.sh DIR_Z_VENDOR_BOOT out.zip "tytuł"

Zip z recovery wgrywa tylko obrazy, które zawiera (tu: sam vendor_boot do aktywnego slotu).

## Stock + oficjalny GKI od Google (`.github/workflows/gki-stock.yml`)

Na stockowe obrazy (release `neo8-kernel-base`) trafia certyfikowany GKI z `gki_stock.env`
(teraz `android16-6.12-2026-09_r6`, 6.12.92): nowy kernel w boot i podpisane moduły Google
w system_dlkm. Wszystkie moduły OPLUS/Qualcomm zostają stockowe; vendor_boot dostaje tylko
parametry z `stock_cmdline_extra.txt`, vendor_dlkm się nie zmienia. `scripts/gki_update.py`
sprawdza CRC każdego modułu względem nowego kernela (bazą porównania jest stockowy kernel)
i listę symboli dostępnych dla niepodpisanych modułów (`abi_symbollist.raw` z wydania).
Boot zachowuje stockowe właściwości AVB (`security_patch`), więc KeyMint widzi ten sam poziom.
Nowsze wydanie: zmień `gki_stock.env` i wypchnij.
