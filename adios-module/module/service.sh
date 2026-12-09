#!/system/bin/sh
# Neo8 ADIOS: enable ADIOS after boot, with a guard against a hang
MODDIR=${0%/*}
. "$MODDIR/common.sh"

until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
sleep 20

if [ -f "$ST/pending" ]; then
  # previous boot switched to ADIOS and did not survive the next minute
  rm -f "$ST/pending"
  echo off > "$ST/mode"
  log "poprzedni start z ADIOS nie został potwierdzony, wyłączam"
  desc "Wyłączony po niepotwierdzonym starcie. Akcja = włącz."
  exit 0
fi

if [ "$(cat "$ST/mode" 2>/dev/null)" = off ]; then
  desc "Wyłączony. Akcja = włącz."
  exit 0
fi

touch "$ST/pending"
if enable_adios; then
  sleep 60
fi
rm -f "$ST/pending"
