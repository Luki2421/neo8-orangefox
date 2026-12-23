#!/usr/bin/env python3
"""Neo8 reboot safety: shutdown hook and ordered crypto HAL start.

AERA runs /system/bin/beforereboot.sh (AERA_BEFORE_REBOOT_SCRIPT) from
TWFunc::Run_Before_Reboot. The Neo8 hook stops the browser, the audio chroot
and the Wi-Fi stack with deadlines before init shuts down.

AERA's tree for the Realme GT8 Pro (lafa) starts the NFC, Secure Element and
Weaver/StrongBox HALs one second apart (vendor.crypto-hal-delay). The Neo8
adaptation orders the TMS NFC, Secure Element and Weaver HALs the same way from
an rc file that overrides their class-hal autostart. It is generated from the
final service definitions, adding only `disabled` and `override`.

Patch 0012 (probe size without covering /vendor or /odm, no automatic Wi-Fi
restart after partition operations) is checked through its strings here.
"""
from pathlib import Path
import stat

HERE = Path(__file__).resolve().parent / 'reboot'
BEFORE_REBOOT = 'system/bin/beforereboot.sh'
CRYPTO_SCRIPT = 'system/bin/neo8-crypto-hal-order.sh'
CRYPTO_RC = 'vendor/odm/etc/init/zz-neo8-crypto-order.rc'
ORDER_SERVICE = 'neo8-crypto-hal-order'
SCRIPTS = {BEFORE_REBOOT: 'beforereboot.sh', CRYPTO_SCRIPT: 'neo8-crypto-hal-order.sh'}
# (definition file, service, property that starts it)
ORDERED = (
    ('vendor/odm/etc/init/nfc-service-tms.rc', 'nfc_hal_service.tms.aidl',
     'vendor.crypto_hal.start_nfc'),
    ('vendor/odm/etc/init/secure_element-service-tms.rc', 'secure_element_hal_service.aidl',
     'vendor.crypto_hal.start_se'),
    ('vendor/odm/etc/init/android.hardware.weaver-service-tms.rc', 'vendor.weaver_tms',
     'vendor.crypto_hal.start_clients'),
)
PATCH_MARKERS = (b'Neo8: not restarting Wi-Fi after the partition operation',
                 b'Wi-Fi was turned off for this operation',
                 # Patch 0013: Format Data after a ZIP that rewrote Super.
                 b'is no longer mapped; nothing to remove',
                 # Patch 0014: Format Data forgets the services it stopped.
                 b'Stopped for Format Data until recovery restarts',
                 # Patch 0015: Format Data although something still uses /data.
                 b'the old /data is stopped; formatting through ')


def script_files():
    files = {path: (HERE / name).read_bytes() for path, name in SCRIPTS.items()}
    hook = files[BEFORE_REBOOT].decode()
    for needle in ('exec >>"$LOG" 2>&1 </dev/null', 'setprop ctl.stop wpa_supplicant',
                   'kill -KILL', 'bounded 15 sync', 'exit 0', '$PROC/$pid/stack',
                   'AERA/logs/neo8-before-reboot.log', 'in_wlan_driver', 'WLAN_WAIT:-250',
                   'NEO8_WIFI_START_MARK:-/tmp/neo8-wifi-start'):
        if needle not in hook:
            raise ValueError('Before-reboot hook lacks ' + needle)
    # The hook must never trigger a reboot itself, delete files, or wait for
    # background tasks without a deadline (a bare `wait` would hang on a task
    # blocked in a driver).
    code = [line.split('#', 1)[0].strip() for line in hook.splitlines()]
    for line in code:
        words = line.split()
        if words[:1] in (['reboot'], ['rm'], ['svc'], ['wait']) and words[:2] != ['wait', '"$pid"']:
            raise ValueError('Before-reboot hook must not run: ' + line)
        if 'sys.powerctl' in line or 'while true' in line or ('umount' in line and '-l' not in words):
            raise ValueError('Before-reboot hook must not run: ' + line)
    order = files[CRYPTO_SCRIPT].decode()
    calls = ['start_in_order %s %s\n' % (prop, service) for _, service, prop in ORDERED]
    if any(order.count(call) != 1 for call in calls) or \
            [order.index(call) for call in calls] != sorted(order.index(call) for call in calls):
        raise ValueError('Crypto HAL order script must start NFC, SE and Weaver in this order')
    for needle in ('setprop "$property" 1', 'sleep 1\n', 'setprop vendor.crypto_hal.ready 1',
                   'setprop vendor.crypto_hal.ready 0', '[ "$n" -lt 30 ]'):
        if needle not in order:
            raise ValueError('Crypto HAL order script lacks ' + needle.strip())
    if 'umount' in order:
        raise ValueError('Crypto HAL order script must not unmount')
    return files


def _blocks(text):
    """Map service name -> option lines of its rc block (comments dropped)."""
    blocks, current = {}, None
    for line in text.replace('\r\n', '\n').split('\n'):
        words = line.split()
        if line[:1].strip() and not line.startswith('#'):
            current = None
            if words[:1] == ['service']:
                if len(words) < 3 or words[1] in blocks:
                    raise ValueError('Bad or repeated service definition: ' + line)
                current = words[1]
                blocks[current] = [line.rstrip()]
            continue
        if current and words and not words[0].startswith('#'):
            blocks[current].append('    ' + ' '.join(words))
    return blocks


def service_block(text, name):
    block = _blocks(text).get(name)
    if not block:
        raise ValueError('Missing service definition: ' + name)
    if 'override' in [line.split()[0] for line in block[1:]]:
        raise ValueError('Service is already an override: ' + name)
    return block


def crypto_rc(sources):
    lines = [
        '# Neo8: ordered start of the TMS crypto HALs, adapted from',
        "# vendor.crypto-hal-delay in AERA's tree for the Realme GT8 Pro (lafa).",
        '# Generated from the definitions in this directory: the overrides below',
        '# only add "disabled" so that class hal no longer starts them at once.',
        '',
        'service %s /system/bin/sh /%s' % (ORDER_SERVICE, CRYPTO_SCRIPT),
        '    class core', '    user root', '    group root', '    disabled', '    oneshot',
        '    seclabel u:r:recovery:s0',
        '',
        '# Same stage as "class_start hal" in init.rc, right after it.',
        'on boot',
        '    start ' + ORDER_SERVICE,
    ]
    for path, service, prop in ORDERED:
        lines += ['', 'on property:%s=1' % prop, '    start ' + service]
    for path, service, prop in ORDERED:
        block = service_block(sources[path].decode(), service)
        lines += [''] + block
        if '    disabled' not in block:
            lines.append('    disabled')
        lines.append('    override')
    return ('\n'.join(lines) + '\n').encode()


def configure_reboot_safety(device):
    prebuilt = Path(device) / 'prebuilt'
    files = script_files()
    sources = {path: (prebuilt / path).read_bytes() for path, _, _ in ORDERED}
    files[CRYPTO_RC] = crypto_rc(sources)
    for path, data in files.items():
        target = prebuilt / path
        if target.exists():
            raise ValueError('Refusing to replace ' + path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        target.chmod(0o644 if path == CRYPTO_RC else 0o755)
    return {'before_reboot_hook': BEFORE_REBOOT,
            'ordered_crypto_hals': [service for _, service, _ in ORDERED]}


def validate_reboot_safety(device):
    prebuilt = Path(device) / 'prebuilt'

    def read(path):
        try:
            return (prebuilt / path).read_bytes()
        except FileNotFoundError:
            raise ValueError('Missing ' + path) from None

    expected = script_files()
    expected[CRYPTO_RC] = crypto_rc({path: read(path) for path, _, _ in ORDERED})
    for path, data in expected.items():
        if read(path) != data:
            raise ValueError('Unexpected content: ' + path)
    for path in SCRIPTS:
        if not (prebuilt / path).stat().st_mode & 0o111:
            raise ValueError('Not executable: ' + path)
    return sorted(expected)


def validate_reboot_safety_image(entries):
    def entry(path):
        found = entries.get(path)
        if found is None or not stat.S_ISREG(found['mode']):
            raise ValueError('Packed image lacks ' + path)
        return found

    for path, data in script_files().items():
        found = entry(path)
        if found['data'] != data or not found['mode'] & 0o111:
            raise ValueError('Packed image has an unexpected ' + path)
    sources = {path: entry(path)['data'] for path, _, _ in ORDERED}
    if entry(CRYPTO_RC)['data'] != crypto_rc(sources):
        raise ValueError('Packed crypto HAL order does not match the service definitions')
    # Only the ordered chain may start these services; StrongBox is not part of it.
    for path, found in entries.items():
        if path == CRYPTO_RC or not path.endswith('.rc') or not stat.S_ISREG(found['mode']):
            continue
        for line in found['data'].decode(errors='replace').splitlines():
            words = line.split()
            if words[:1] == ['start'] and words[1:2] and \
                    words[1] in [service for _, service, _ in ORDERED]:
                raise ValueError('%s starts %s outside the ordered chain' % (path, words[1]))
    recovery = entry('system/bin/recovery')['data']
    for marker in PATCH_MARKERS:
        if marker not in recovery:
            raise ValueError('Recovery lacks patch 0012-0015: ' + marker.decode())
    return {'before_reboot_hook': BEFORE_REBOOT, 'crypto_order': CRYPTO_RC,
            'wifi_restart_after_install': 'disabled'}
