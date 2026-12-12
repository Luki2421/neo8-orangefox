#!/system/bin/sh
# Neo8: AERA runs /system/bin/beforereboot.sh from TWFunc::Run_Before_Reboot,
# before /data is unmounted and before the reboot is requested from init.
# Stop the Neo8 hardware stacks while the recovery is still in control, so the
# init shutdown and the kernel's driver shutdown do not run into a Wi-Fi driver
# start, a playing audio DSP session or a GPU client of the browser.
#
# Nothing here may block the reboot: anything that can sleep in the kernel runs
# in the background with a deadline, and every loop is bounded (worst case about
# 10 s). The script always exits 0. Each step is logged with the uptime; the log
# is copied to AERA/logs/neo8-before-reboot.log (previous one: .prev.log).
export PATH=${NEO8_BEFORE_REBOOT_PATH:-/system/bin:/sbin}
TB=${NEO8_BEFORE_REBOOT_TOYBOX:-/system/bin/toybox}
LOG=${NEO8_BEFORE_REBOOT_LOG:-/tmp/neo8-before-reboot.log}
MEDIA=${NEO8_BEFORE_REBOOT_MEDIA:-/data/media/0}
exec >>"$LOG" 2>&1 </dev/null

up() { cut -d' ' -f1 /proc/uptime; }
say() { echo "[$(up)] $*"; }

# Scheduler state of a task ("D" = blocked inside the kernel, "Z" = exited).
state_of() { sed 's/.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f1; }
alive() {
    local s
    s=$(state_of "$1")
    [ -n "$s" ] && [ "$s" != Z ] && [ "$s" != X ]
}
describe() {
    local pid="$1" s
    alive "$pid" || return 0
    s=$(state_of "$pid")
    say "  pid $pid ($(cat "/proc/$pid/comm" 2>/dev/null)) state $s wchan $(cat "/proc/$pid/wchan" 2>/dev/null)"
    [ "$s" = D ] && head -n 12 "/proc/$pid/stack" 2>/dev/null | sed 's/^/      /'
}

# Run "$@" in the background and wait at most $1 tenths of a second for it.
bounded() {
    local limit="$1" pid n=0
    shift
    "$@" &
    pid=$!
    while alive "$pid" && [ "$n" -lt "$limit" ]; do
        sleep 0.1
        n=$((n + 1))
    done
    if alive "$pid"; then
        say "still running after $n/10 s, left behind: $*"
        describe "$pid"
        return 1
    fi
    wait "$pid" 2>/dev/null
}

# PIDs whose command line contains one of the patterns.
pids_of() {
    local pattern
    for pattern in "$@"; do
        $TB pgrep -f "$pattern" 2>/dev/null
    done | sort -u
}

# SIGTERM, wait up to $2 tenths of a second, then SIGKILL. A killed task that
# sits in the kernel ends only when it leaves the driver call: never wait for it
# here, only record it for the report at the end.
LEFT=""
stop_group() {
    local label="$1" limit="$2" pids pid live n=0
    shift 2
    pids=$(pids_of "$@")
    if [ -z "$pids" ]; then
        say "$label: nothing running"
        return 0
    fi
    say "$label: SIGTERM" $pids
    kill -TERM $pids 2>/dev/null
    while :; do
        live=""
        for pid in $pids; do alive "$pid" && live="$live $pid"; done
        [ -n "$live" ] && [ "$n" -lt "$limit" ] || break
        sleep 0.1
        n=$((n + 1))
    done
    if [ -n "$live" ]; then
        say "$label: SIGKILL$live"
        kill -KILL $live 2>/dev/null
        LEFT="$LEFT$live"
    fi
    say "$label: done"
}

say "Neo8 before-reboot: start (Wi-Fi service: $(getprop init.svc.wpa_supplicant), load $(cat /proc/loadavg 2>/dev/null))"

# 1. GPU clients: AERA's browser and games (the AERA UI renders in software).
stop_group "Browser/games" 10 aera-browser retroarch aera-doom

# 2. Audio: the stream first, then the stock DSP daemons of the audio chroot.
stop_group "Audio" 10 aera-audio-bridge agmplay /vendor/bin/pd-mapper audioadsprpcd /vendor/bin/adsprpcd

# 3. Wi-Fi: init stops the service tree; then the stock helpers the loader
#    started (cnss-daemon, vendor Wi-Fi HAL) and anything of the loader left.
setprop ctl.stop neo8-wifi-prewarm
setprop ctl.stop wpa_supplicant
sleep 0.3
stop_group "Wi-Fi" 15 neo8-wifi-prewarm.sh neo8-wifi-service.sh neo8-wifi-loader.sh \
    hal-retry.sh wpa_supplicant cnss-daemon android.hardware.wifi-service neo8_wifi_hal_client
if [ -d /sys/class/net/wlan0 ]; then
    bounded 20 $TB ifconfig wlan0 down && say "wlan0 is down"
fi

# 4. Tasks that ignored SIGKILL are inside a driver call: give them 2 s, then
#    report where they are blocked (kernel stack) and go on with the reboot.
n=0
while [ "$n" -lt 20 ]; do
    still=""
    for pid in $LEFT; do alive "$pid" && still="$still $pid"; done
    [ -n "$still" ] || break
    sleep 0.1
    n=$((n + 1))
done
if [ -n "$still" ]; then
    say "Still blocked in the kernel:"
    for pid in $still; do describe "$pid"; done
fi

# 5. Detach the read-only mounts these stacks own (newest first), so the init
#    shutdown does not wait for them. The Neo8 audio chroot and Wi-Fi only.
for mount_point in $(cut -d' ' -f2 /proc/mounts | grep -E \
        '^(/tmp/neo8-audio-root|/tmp/aera-wifi)(/|$)|^(/vendor|/vendor/odm|/odm)/etc/wifi$' | $TB tac); do
    bounded 5 umount -l "$mount_point" || say "cannot detach $mount_point"
done

say "Kernel log (last 40 lines):"
dmesg 2>/dev/null | tail -n 40 | sed 's/^/    /'
say "Neo8 before-reboot: done"

if [ -d "$MEDIA" ]; then
    mkdir -p "$MEDIA/AERA/logs"
    [ -f "$MEDIA/AERA/logs/neo8-before-reboot.log" ] &&
        mv -f "$MEDIA/AERA/logs/neo8-before-reboot.log" "$MEDIA/AERA/logs/neo8-before-reboot.prev.log"
    bounded 10 cp "$LOG" "$MEDIA/AERA/logs/neo8-before-reboot.log"
fi
bounded 15 sync
exit 0
