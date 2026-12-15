#!/system/bin/sh
# Neo8: AERA runs /system/bin/beforereboot.sh from TWFunc::Run_Before_Reboot,
# before /data is unmounted and before the reboot is requested from init.
# Stop the Neo8 hardware stacks while the recovery is still in control, so the
# init shutdown and the kernel's driver shutdown do not run into a Wi-Fi driver
# start, a playing audio DSP session or a GPU client of the browser.
#
# Nothing here may block the reboot: anything that can sleep in the kernel runs
# in the background with a deadline, every loop is bounded, and all waits share
# one budget (55 s; then only the bounded log copy and sync follow, about 5 s).
# Usually about 2 s; up to about 45 s when the reboot comes while the WLAN
# driver is starting (it waits about 20 s for the modem's MAC service, which
# recovery lacks).
# The start is seen from a task blocked in the driver or from the Wi-Fi
# loader's marker (between IWifi.start attempts the kernel works alone).
# The script always exits 0. Each step is logged with the uptime; the log is
# copied to AERA/logs/neo8-before-reboot.log (previous one: .prev.log).
export PATH=${NEO8_BEFORE_REBOOT_PATH:-/system/bin:/sbin}
TB=${NEO8_BEFORE_REBOOT_TOYBOX:-/system/bin/toybox}
LOG=${NEO8_BEFORE_REBOOT_LOG:-/tmp/neo8-before-reboot.log}
MEDIA=${NEO8_BEFORE_REBOOT_MEDIA:-/data/media/0}
PROC=${NEO8_BEFORE_REBOOT_PROC:-/proc}
NET=${NEO8_BEFORE_REBOOT_NET:-/sys/class/net}
WLAN_WAIT=${NEO8_BEFORE_REBOOT_WLAN_WAIT:-250}      # tenths of a second
WLAN_SETTLE=${NEO8_BEFORE_REBOOT_WLAN_SETTLE:-80}   # tenths of a second
# Written by the Wi-Fi loader (hal-retry.sh) with the uptime of its last
# IWifi.start; present while a WLAN driver start may still be running.
WLAN_MARK=${NEO8_WIFI_START_MARK:-/tmp/neo8-wifi-start}
BUDGET=${NEO8_BEFORE_REBOOT_BUDGET:-550}            # tenths of a second, all waits
exec >>"$LOG" 2>&1 </dev/null

# Uptime in hundredths of a second (/proc/uptime has two decimals).
now_cs() {
    local t
    t=$(cut -d' ' -f1 /proc/uptime)
    echo $(( ${t%.*} * 100 + 1${t#*.} - 100 ))
}
START_CS=$(now_cs)
in_budget() { [ $(( $(now_cs) - START_CS )) -lt $(( BUDGET * 10 )) ]; }

up() { cut -d' ' -f1 /proc/uptime; }
say() { echo "[$(up)] $*"; }
secs() { echo "$(($1 / 10)).$(($1 % 10)) s"; }

# Scheduler state of a task ("D" = blocked inside the kernel, "Z" = exited).
# $PROC is for the tasks this hook stops; its own children are always in /proc.
state_in() { sed 's/.*) //' "$1/$2/stat" 2>/dev/null | cut -d' ' -f1; }
state_of() { state_in "$PROC" "$1"; }
running_state() { [ -n "$1" ] && [ "$1" != Z ] && [ "$1" != X ]; }
alive() { running_state "$(state_of "$1")"; }
child_alive() { running_state "$(state_in /proc "$1")"; }
describe() {
    local pid="$1" s
    alive "$pid" || return 0
    s=$(state_of "$pid")
    say "  pid $pid ($(cat "$PROC/$pid/comm" 2>/dev/null)) state $s wchan $(cat "$PROC/$pid/wchan" 2>/dev/null)"
    [ "$s" = D ] && head -n 12 "$PROC/$pid/stack" 2>/dev/null | sed 's/^/      /'
}
# Blocked inside the WLAN driver (qca_cld3, icnss2/cnss), e.g. the vendor HAL's
# /dev/wlan write while the driver starts.
in_wlan_driver() {
    [ "$(state_of "$1")" = D ] || return 1
    case "$(cat "$PROC/$1/wchan" 2>/dev/null)" in
        *wlan*|*hdd*|*icnss*|*cnss*) return 0 ;;
    esac
    grep -q -E 'qca_cld3|icnss|cnss|wlan_hdd' "$PROC/$1/stack" 2>/dev/null
}

# Run "$@" in the background and wait at most $1 tenths of a second for it.
bounded() {
    local limit="$1" pid n=0
    shift
    "$@" &
    pid=$!
    while child_alive "$pid" && [ "$n" -lt "$limit" ] && in_budget; do
        sleep 0.1
        n=$((n + 1))
    done
    if child_alive "$pid"; then
        say "still running after $(secs $n), left behind: $* (state $(state_in /proc "$pid"))"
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
# here, only record it for step 4.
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
        [ -n "$live" ] && [ "$n" -lt "$limit" ] && in_budget || break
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

# A WLAN driver start may run in the kernel with no process blocked in it (the
# loader's 8 s settle between IWifi.start attempts). The loader's marker shows
# it: fresh (last attempt within 60 s) and no wlan0 yet means a start in progress.
wlan_mark=""
if [ -f "$WLAN_MARK" ] && [ ! -d "$NET/wlan0" ]; then
    now=$(up)
    started=$(cat "$WLAN_MARK" 2>/dev/null)
    case "$started" in
        ''|*[!0-9.]*) started=0 ;;
    esac
    age=$((${now%.*} - ${started%.*}))
    if [ "$age" -ge 0 ] && [ "$age" -lt 60 ]; then
        wlan_mark=$age
        say "WLAN driver start in progress (Wi-Fi loader marker, last attempt ${age} s ago)"
    fi
fi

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
if [ -d "$NET/wlan0" ]; then
    bounded 20 $TB ifconfig wlan0 down && say "wlan0 is down"
fi

# 4. Tasks that ignored SIGKILL are inside a driver call: give them 2 s. One
#    inside the WLAN driver means the driver is starting; a kernel shutdown in
#    the middle of that start can hang. Wait for that call (up to 25 s), then
#    up to 8 s for wlan0, which appears when the start has finished, and take
#    wlan0 down. With only the loader's marker, wait up to 25 s for wlan0.
#    Report whatever stays blocked and go on with the reboot.
limit=20
n=0
wlan_start=""
while [ "$n" -lt "$limit" ] && in_budget; do
    still=""
    for pid in $LEFT; do alive "$pid" && still="$still $pid"; done
    [ -n "$still" ] || break
    if [ -z "$wlan_start" ]; then
        for pid in $still; do
            in_wlan_driver "$pid" || continue
            wlan_start=$pid
            limit=$((n + WLAN_WAIT))
            say "WLAN driver start in progress (pid $pid); waiting up to $(secs "$WLAN_WAIT") before the reboot"
            describe "$pid"
            break
        done
    fi
    sleep 0.1
    n=$((n + 1))
done
if [ -n "$still" ]; then
    say "Still blocked in the kernel after $(secs $n):"
    for pid in $still; do describe "$pid"; done
elif [ -n "$wlan_start$wlan_mark" ]; then
    settle=$WLAN_SETTLE
    if [ -n "$wlan_start" ]; then
        say "WLAN driver call returned after $(secs $n)"
    else
        # Only the marker: the start runs in the kernel; wait for its end.
        settle=$WLAN_WAIT
        say "Waiting up to $(secs "$settle") for wlan0 (end of the WLAN driver start)"
    fi
    n=0
    while [ ! -d "$NET/wlan0" ] && [ "$n" -lt "$settle" ] && in_budget; do
        sleep 0.1
        n=$((n + 1))
    done
    if [ -d "$NET/wlan0" ]; then
        say "WLAN driver start finished (wlan0 after $(secs $n)); taking wlan0 down"
        bounded 20 $TB ifconfig wlan0 down
    else
        say "wlan0 did not appear within $(secs $n); going on"
    fi
fi

# 5. Detach the read-only mounts these stacks own (newest first), so the init
#    shutdown does not wait for them. The Neo8 audio chroot and Wi-Fi only.
for mount_point in $(cut -d' ' -f2 /proc/mounts | grep -E \
        '^(/tmp/neo8-audio-root|/tmp/aera-wifi)(/|$)|^(/vendor|/vendor/odm|/odm)/etc/wifi$' | $TB tac); do
    bounded 5 umount -l "$mount_point" || say "cannot detach $mount_point"
done

in_budget || say "Time budget of $(secs "$BUDGET") used up; going on with the reboot"
say "Kernel log (last 40 lines):"
dmesg 2>/dev/null | tail -n 40 | sed 's/^/    /'
say "Neo8 before-reboot: done"

# Every /data access of the copy runs in one background step with a deadline:
# a stuck /data must not hold the reboot here. (START_CS is reset so that the
# copy and sync get their own few seconds even after a used-up budget.)
save_log() {
    [ -d "$MEDIA" ] || return 0
    mkdir -p "$MEDIA/AERA/logs" || return 1
    if [ -f "$MEDIA/AERA/logs/neo8-before-reboot.log" ]; then
        mv -f "$MEDIA/AERA/logs/neo8-before-reboot.log" "$MEDIA/AERA/logs/neo8-before-reboot.prev.log"
    fi
    cp "$LOG" "$MEDIA/AERA/logs/neo8-before-reboot.log"
}
START_CS=$(now_cs)
bounded 30 save_log || say "log copy to $MEDIA/AERA/logs not finished in 3 s"
bounded 15 sync
exit 0
