#!/bin/sh
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
src="${1:-.}/app/src/main/java/pl/luki/frankenflasher"
test -f "$src/firmware/FlashPlan.kt" || { echo "Podaj katalog projektu jako pierwszy argument." >&2; exit 2; }
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
kotlinc -J-Djava.io.tmpdir="$out" -jvm-target 17 -nowarn "$src/I18n.kt" "$src/fastboot/Fastboot.kt" "$src/fastboot/Sparse.kt" \
    "$src/firmware/FlashPlan.kt" "$src/firmware/SingleImagePlan.kt" "$src/firmware/FirmwareFolder.kt" "$src/firmware/FirmwareFlasher.kt" \
    "$src/franken/HybridZip.kt" "$src/franken/SuperFlasher.kt" "$src/franken/SparseRaw.kt" "$src/franken/SuperBuilder.kt" "$src/franken/CilGenfs.kt" \
    "$src/franken/BootChain.kt" "$src/franken/RecoveryScript.kt" "$src/franken/PcScripts.kt" "$here"/stubs/*.kt \
    "$here/Checks.kt" "$here/../installers/Samples.kt" -d "$out/checks.jar"
kotlin -J-Djava.io.tmpdir="$out" -classpath "$out/checks.jar" ChecksKt
# instalatory z gotowych paczek na atrapach telefonu: skrypt recovery i flash_all
command -v python3 >/dev/null 2>&1 || exit 0
mkdir "$out/pkg"
kotlin -J-Djava.io.tmpdir="$out" -classpath "$out/checks.jar" SamplesKt "$out/pkg" > "$out/samples.log" || { cat "$out/samples.log"; exit 1; }
python3 "$here/../installers/recovery.py" "$out/pkg"
python3 "$here/../installers/pc.py" "$out/pkg"
