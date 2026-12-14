#!/system/bin/sh
# Start the cold WLAN bring-up in the background once data has been decrypted,
# so the firmware wait is over before the user opens Wi-Fi. Runs only after the
# Secure Element, Weaver and KeyMint work for decryption has finished.
# Opt in (off by default since 14.12.2026): create an empty file
# AERA/wifi-prewarm in internal storage. Every start loads the WLAN driver,
# which waits about 20 s for the modem's MAC service, and the GPU module; a
# reboot during that start is the risky window the reboot hook has to cover.
export PATH=/system/bin:/sbin:/vendor/bin
exec >>/tmp/neo8-wifi-service.log 2>&1
MEDIA=/data/media/0
uptime_s() { cut -d' ' -f1 /proc/uptime; }

# The property can be set shortly before user storage is readable.
waited=0
while [ ! -d "$MEDIA" ] && [ "$waited" -lt 5 ]; do
    sleep 1
    waited=$((waited + 1))
done
if [ ! -e "$MEDIA/AERA/wifi-prewarm" ]; then
    echo "Wi-Fi pre-warm is off (opt in: create $MEDIA/AERA/wifi-prewarm)"
    exit 0
fi
case "$(getprop init.svc.wpa_supplicant)" in
    running|restarting)
        echo "Wi-Fi pre-warm skipped: service already active"
        exit 0 ;;
esac
echo "Pre-warming Neo8 Wi-Fi after data decryption (uptime $(uptime_s)s)"
# Same request the UI makes; init then starts the on-demand service.
setprop sys.aera.wlan.up 1
