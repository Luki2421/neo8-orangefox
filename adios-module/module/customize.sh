SKIPUNZIP=0
KREL=$(uname -r)
ui_print "- Neo8 ADIOS v1 (ADIOS 4.0.0-rc1 jako moduł jądra)"
ui_print "  kernel: $KREL"
if [ ! -f "$MODPATH/ko/$KREL.ko" ]; then
  ui_print "! Brak adios.ko dla tego kernela. Dostępne:"
  for k in "$MODPATH"/ko/*.ko; do ui_print "    $(basename "$k" .ko)"; done
  abort "! Instalacja przerwana, nic nie zostało zmienione."
fi
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Po restarcie ADIOS włączy się na dyskach sda, sdb, ..."
ui_print "- Akcja w menedżerze = włącz/wyłącz od razu"
ui_print "- Log: /data/adb/neo8-adios/log.txt"
