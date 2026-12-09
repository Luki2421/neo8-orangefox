# Neo8 ADIOS: shared functions (sourced by service.sh and action.sh)
ST=/data/adb/neo8-adios
mkdir -p "$ST"

log() { echo "$(date '+%F %T') $*" >> "$ST/log.txt"; }

desc() {
  sed -i "s|^description=.*|description=$*|" "$MODDIR/module.prop" 2>/dev/null
}

# block devices of UFS (sda, sdb, ...) that have an I/O scheduler
queues() {
  for q in /sys/block/sd*/queue/scheduler; do
    [ -f "$q" ] && echo "$q"
  done
}

dev_of() { basename "$(dirname "$(dirname "$1")")"; }
cur_of() { sed -n 's/.*\[\([^]]*\)\].*/\1/p' "$1"; }

load_adios() {
  grep -q '^adios ' /proc/modules && return 0
  ko="$MODDIR/ko/$(uname -r).ko"
  if [ ! -f "$ko" ]; then
    log "brak adios.ko dla kernela $(uname -r)"
    desc "Brak adios.ko dla kernela $(uname -r). Ten moduł pasuje tylko do RMX8899 A16 (6.12.38)."
    return 1
  fi
  if ! insmod "$ko" 2>> "$ST/log.txt"; then
    log "insmod nieudany (dmesg | grep -i adios)"
    desc "insmod nieudany, szczegóły w /data/adb/neo8-adios/log.txt"
    return 1
  fi
  log "załadowano $(basename "$ko")"
}

enable_adios() {
  load_adios || return 1
  n=0; list=""
  for q in $(queues); do
    grep -qw adios "$q" || continue
    d=$(dev_of "$q"); c=$(cur_of "$q")
    if [ "$c" != adios ] && ! grep -q "^$d " "$ST/orig" 2>/dev/null; then
      echo "$d $c" >> "$ST/orig"
    fi
    if echo adios > "$q" 2>/dev/null; then
      n=$((n + 1)); list="$list $d"
    fi
  done
  if [ "$n" -eq 0 ]; then
    log "żaden dysk nie przyjął ADIOS"
    desc "ADIOS załadowany, ale żaden dysk go nie przyjął (log)"
    return 1
  fi
  log "ADIOS włączony:$list"
  desc "ADIOS włączony na $n dyskach:$list. Akcja = wyłącz."
}

disable_adios() {
  list=""
  for q in $(queues); do
    d=$(dev_of "$q")
    o=$(grep "^$d " "$ST/orig" 2>/dev/null | cut -d' ' -f2)
    [ -n "$o" ] || continue
    [ "$(cur_of "$q")" = adios ] || continue
    echo "$o" > "$q" 2>/dev/null && list="$list $d=$o"
  done
  log "ADIOS wyłączony:$list"
  desc "Wyłączony, przywrócono stockowy scheduler. Akcja = włącz."
}

status() {
  for q in $(queues); do
    echo "  $(dev_of "$q"): $(cat "$q")"
  done
  v=$(cat /sys/block/sda/queue/iosched/adios_version 2>/dev/null)
  [ -n "$v" ] && echo "  wersja ADIOS: $v"
}
