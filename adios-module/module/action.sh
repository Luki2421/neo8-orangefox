#!/system/bin/sh
# Neo8 ADIOS: Action button toggles ADIOS on/off (takes effect at once)
MODDIR=${0%/*}
. "$MODDIR/common.sh"

if [ "$(cat "$ST/mode" 2>/dev/null)" = off ]; then
  echo on > "$ST/mode"
  echo "- Włączam ADIOS"
  enable_adios || echo "! Nie udało się, szczegóły: $ST/log.txt"
else
  echo off > "$ST/mode"
  echo "- Wyłączam ADIOS (powrót do stockowego schedulera)"
  disable_adios
fi
echo "- Stan dysków:"
status
