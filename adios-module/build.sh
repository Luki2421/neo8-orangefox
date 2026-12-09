#!/bin/bash
# Build adios.ko for a stock GKI kernel (out-of-tree, against the exact ACK commit).
# usage: build.sh ACK_SRC_DIR GKI_ARTIFACTS_DIR KERNELRELEASE
#   ACK_SRC_DIR       kernel/common checked out at the commit from manifest.xml
#   GKI_ARTIFACTS_DIR Image, System.map, vmlinux.symvers (release gki-artifacts)
#   KERNELRELEASE     e.g. 6.12.38-android16-5-g8c67d4274c0a-ab14275539-4k
# adios.c: Bouteillepleine/kernel_patches@e04020708893ecda48c033ffe8fb96c33d5a6956 experimental/adios_ioscheduler_6.12.patch,
# with bio_blkcg_css() inlined for module builds (it is not in the GKI KMI).
# Needs clang/lld 19, pahole, libelf-dev, libdw-dev.
set -euo pipefail
SRC=$(realpath "$1"); ART=$(realpath "$2"); KREL=$3
HERE=$(cd "$(dirname "$0")" && pwd)
M=(make -C "$SRC" O=out ARCH=arm64 LLVM=1 LLVM_IAS=1 -j"$(nproc)" KERNELRELEASE="$KREL")
"${M[@]}" gki_defconfig
# match the stock build: config from the stock Image (IKCONFIG), Rust off locally
python3 - "$ART/Image" > "$SRC/out/.config" <<'PY'
import sys, zlib
d = open(sys.argv[1], "rb").read(); i = d.find(b"IKCFG_ST")
sys.stdout.write(zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(d[i + 8:]).decode())
PY
"${M[@]}" olddefconfig
# Rust needs the Android toolchain; keep what it selects. SIG_PROTECT/TRIM are
# vmlinux-only and need kleaf's lists, so they go off for the module build.
"$SRC/scripts/config" --file "$SRC/out/.config" -e CFI_ICALL_NORMALIZE_INTEGERS -e EXTENDED_MODVERSIONS \
  -d MODULE_SIG_PROTECT -d TRIM_UNUSED_KSYMS --set-str MODULE_SIG_PROTECT_LIST ""
"${M[@]}" olddefconfig modules_prepare
cp "$ART/vmlinux.symvers" "$SRC/out/Module.symvers"   # stock KMI exports + CRCs
B=$(mktemp -d); cp "$HERE/adios.c" "$HERE/Kbuild" "$B/"
"${M[@]}" M="$B" modules   # modpost fails on any symbol outside the stock KMI
llvm-strip --strip-debug "$B/adios.ko" -o "$HERE/$KREL.ko"
modinfo "$HERE/$KREL.ko" | grep vermagic
