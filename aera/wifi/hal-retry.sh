# The pinned helper returns 3 only when IWifi.start() fails. The kernel can
# still finish asynchronous driver startup after that call times out. Keep
# the init service (and its HAL/CNSS children) alive for a bounded retry.
# The service wrapper also enforces a 100-second overall loader timeout.
# While a WLAN driver start may be running, a marker holds the uptime of the
# last IWifi.start. /system/bin/beforereboot.sh waits for wlan0 when it is
# fresh: during the settle below no process is blocked in the driver, yet the
# kernel is still finishing the start. A kill of this loader leaves it behind
# on purpose; success or a fatal error removes it.
start_wifi_hal_with_retry() {
    local attempt=1 status mark="${NEO8_WIFI_START_MARK:-/tmp/neo8-wifi-start}"
    while [ "$attempt" -le 3 ]; do
        echo "Wi-Fi HAL start attempt $attempt/3 (uptime $(cut -d' ' -f1 /proc/uptime)s)"
        cut -d' ' -f1 /proc/uptime > "$mark"
        if start_wifi_hal; then
            rm -f "$mark"
            return 0
        else
            status=$?
        fi
        if [ "$status" -ne 3 ] || [ "$attempt" -eq 3 ]; then
            echo "Wi-Fi HAL startup failed: status=$status, attempt=$attempt"
            # Status 3: IWifi.start timed out, the driver may still be starting.
            [ "$status" -eq 3 ] || rm -f "$mark"
            return "$status"
        fi
        echo "IWifi.start failed; allowing driver startup to settle for 8 seconds"
        sleep 8
        attempt=$((attempt + 1))
    done
}
