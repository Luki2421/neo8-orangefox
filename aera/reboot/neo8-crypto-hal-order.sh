#!/system/bin/sh
# Neo8 adaptation of vendor.crypto-hal-delay from AERA's tree for the Realme
# GT8 Pro (lafa): start the TMS NFC HAL, then the Secure Element HAL, then the
# Weaver client, one second apart, instead of all at once with class hal.
# The HALs live under /odm/bin/hw, which links into the recovery's own
# /vendor/odm tree. While a stock /vendor or /odm partition is mounted over it,
# they would run from the stock partition, so wait (at most 5 s) for such a
# transient mount to go away. Unlike lafa, never force an unmount: AERA, vold or
# prepdecrypt may be reading the stock partition at that moment.
# StrongBox keeps its own start: it runs from /system and keystore2 waits for it.
# Every service is started in any case: vold waits for Weaver without a limit,
# so holding it back would freeze decryption. Each start is checked against
# init's state (running within 3 s, still running 1 s later); Binder
# registration cannot be checked here (no "service" tool), vold waits for it.
# vendor.crypto_hal.ready is 1 only when all three run, otherwise 0 and the log
# names the service that did not.
export PATH=${NEO8_CRYPTO_ORDER_PATH:-/system/bin:/sbin}
exec >>"${NEO8_CRYPTO_ORDER_LOG:-/tmp/neo8-crypto-hal.log}" 2>&1 </dev/null
up() { cut -d' ' -f1 /proc/uptime; }
stock_mounted() { grep -q -E "^/dev/block/[^ ]+ $1 " /proc/mounts; }

echo "Ordered crypto HAL start (uptime $(up)s)"
n=0
while { stock_mounted /vendor || stock_mounted /odm; } && [ "$n" -lt 50 ]; do
    [ "$n" -eq 0 ] && echo "A stock /vendor or /odm is mounted; waiting up to 5 s"
    sleep 0.1
    n=$((n + 1))
done
if stock_mounted /vendor || stock_mounted /odm; then
    echo "Stock /vendor or /odm still mounted (uptime $(up)s); starting anyway"
fi

failed=""
start_in_order() {
    local property="$1" service="$2" n=0
    setprop "$property" 1
    while [ "$(getprop "init.svc.$service")" != running ] && [ "$n" -lt 30 ]; do
        sleep 0.1
        n=$((n + 1))
    done
    # Give the HAL a second to initialise (and to show a crash) before the next.
    sleep 1
    if [ "$(getprop "init.svc.$service")" = running ]; then
        echo "$service running (uptime $(up)s)"
    else
        echo "$service is not running (state '$(getprop "init.svc.$service")', uptime $(up)s)"
        failed="$failed $service"
    fi
}

start_in_order vendor.crypto_hal.start_nfc nfc_hal_service.tms.aidl
start_in_order vendor.crypto_hal.start_se secure_element_hal_service.aidl
start_in_order vendor.crypto_hal.start_clients vendor.weaver_tms
if [ -z "$failed" ]; then
    setprop vendor.crypto_hal.ready 1
    echo "NFC, Secure Element and Weaver HALs running, started in order (uptime $(up)s)"
else
    setprop vendor.crypto_hal.ready 0
    echo "Crypto HAL start incomplete, not running:$failed (uptime $(up)s)"
fi
exit 0
