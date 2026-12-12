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
# Every service is started at the end in any case; vold waits for Weaver.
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

setprop vendor.crypto_hal.start_nfc 1
sleep 1
setprop vendor.crypto_hal.start_se 1
sleep 1
setprop vendor.crypto_hal.start_clients 1
sleep 1
setprop vendor.crypto_hal.ready 1
echo "NFC, Secure Element and Weaver HALs started in order (uptime $(up)s)"
exit 0
