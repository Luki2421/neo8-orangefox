#!/bin/sh
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
src="${1:-.}/app/src/main/java/pl/luki/frankenflasher"
test -f "$src/firmware/FlashPlan.kt" || { echo "Podaj katalog projektu jako pierwszy argument." >&2; exit 2; }
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
kotlinc -J-Djava.io.tmpdir="$out" -jvm-target 17 -nowarn "$src/I18n.kt" "$src/fastboot/Fastboot.kt" "$src/fastboot/Sparse.kt" \
    "$src/firmware/FlashPlan.kt" "$src/firmware/SingleImagePlan.kt" "$src/firmware/FirmwareFolder.kt" "$src/firmware/FirmwareFlasher.kt" \
    "$src/franken/HybridZip.kt" "$src/franken/SuperFlasher.kt" "$src/franken/SparseRaw.kt" "$src/franken/SuperBuilder.kt" "$src/franken/CilGenfs.kt" "$here"/stubs/*.kt "$here/Checks.kt" -d "$out/checks.jar"
kotlin -J-Djava.io.tmpdir="$out" -classpath "$out/checks.jar" ChecksKt
