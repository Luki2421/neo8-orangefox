#!/bin/bash
# Build a TWRP/OrangeFox/AERA flashable zip that writes the five kernel partitions.
# usage: make_recovery_zip.sh IMAGES_DIR OUT.zip "TITLE"
# PARTIAL=1: only the images present in IMAGES_DIR (at least one), e.g. vendor_boot alone
set -euo pipefail
SRC=$(cd "$1" && pwd)
OUT=$(realpath -m "$2")
TITLE=$3
HERE=$(cd "$(dirname "$0")/.." && pwd)
ST=$(mktemp -d)
trap 'rm -rf "$ST"' EXIT

mkdir -p "$ST/META-INF/com/google/android"
cp "$HERE/recovery/update-binary" "$ST/META-INF/com/google/android/update-binary"
echo "# dummy: the installer is update-binary" > "$ST/META-INF/com/google/android/updater-script"
n=0
for p in vendor_dlkm system_dlkm dtbo vendor_boot boot; do
  if [ ! -f "$SRC/$p.img" ]; then
    [ "${PARTIAL:-0}" = 1 ] && continue
    echo "missing $SRC/$p.img" >&2; exit 1
  fi
  cp "$SRC/$p.img" "$ST/$p.img"; n=$((n + 1))
done
[ "$n" -gt 0 ] || { echo "no images in $SRC" >&2; exit 1; }
cd "$ST"
sha256sum ./*.img | sed 's# \./# #' > SHA256SUMS
for f in *.img; do echo "${f%.img} $(stat -c %s "$f")"; done > SIZES
printf '%s\n' "$TITLE" > TITLE
rm -f "$OUT"
zip -q -9 -r "$OUT" META-INF TITLE SIZES SHA256SUMS ./*.img
ls -la "$OUT"
