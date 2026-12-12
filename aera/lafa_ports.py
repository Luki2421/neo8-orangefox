#!/usr/bin/env python3
"""Features ported from the official AERA tree for the Realme GT8 Pro (lafa).

lafa runs on the same Qualcomm canoe platform (SM8850; the Neo8 is SM8845), but its
graphics, audio, Wi-Fi and secure-element files belong to other hardware or another
kernel build. Only parts that do not depend on those files are ported:

- The thermal guard. thermal/ThermalGuard.cpp is a byte-for-byte copy of
  thermalguard/ThermalGuard.cpp from AERA's lafa (d4d1645) and infiniti (f7fca59)
  trees, which are identical. It is built here as neo8_thermal_guard, a name that
  cannot collide with infiniti's aera_thermal_guard, which the AERA manifest also syncs.
  Like lafa, init starts it only after decryption; unlike lafa it is oneshot, so a
  missing sensor set makes it exit once instead of restarting every 5 seconds.
- TW_EXCLUDE_APEX. lafa builds without APEX support. On the Neo8 ROM AERA found only
  the CTS shim APEX; tzdata, ART and swcodec are not there in a form it can load.
"""
from pathlib import Path
import hashlib
import re
import stat

HERE = Path(__file__).resolve().parent / 'thermal'
MODULE = 'neo8_thermal_guard'
SERVICE = 'neo8-thermal-guard'
SOURCE_SHA256 = '2d81bf70651631559d1cc3709a63b2db8bfa7455a7e04269c7e4837a5ef54827'
RC_PATH = 'system/etc/init/init.neo8-thermal.rc'
BINARY_PATH = 'system/bin/' + MODULE
PACKAGES_LINE = 'PRODUCT_PACKAGES += ' + MODULE
APEX_LINE = 'TW_EXCLUDE_APEX := true'
ANDROID_BP = '''// AERA thermal guard from the official lafa/infiniti trees (GPL-3.0-or-later).
cc_binary {
    name: "%s",
    recovery: true,
    srcs: ["ThermalGuard.cpp"],
    shared_libs: ["libbase"],
    cflags: [
        "-Wall",
        "-Wextra",
        "-Werror",
    ],
}
''' % MODULE
# Present only when TW_EXCLUDE_APEX compiled the APEX loader out of partitionmanager.cpp.
APEX_DISABLED = b'Apex is disabled in this build'
APEX_ENABLED = (b'Unable to load apex images from', b'twrp.apex.loaded')


def thermal_source():
    data = (HERE / 'ThermalGuard.cpp').read_bytes()
    if hashlib.sha256(data).hexdigest() != SOURCE_SHA256:
        raise ValueError('ThermalGuard.cpp differs from the AERA lafa/infiniti source')
    return data


def thermal_rc():
    data = (HERE / 'init.neo8-thermal.rc').read_bytes()
    text = data.decode()
    if len(re.findall(r'^service \S+ ', text, re.M)) != 1 or \
            ('\nservice %s /system/bin/%s\n' % (SERVICE, MODULE)) not in '\n' + text:
        raise ValueError('The thermal rc must define exactly the %s service' % SERVICE)
    for needle in ('    disabled\n', '    oneshot\n', 'on property:twrp.decrypt.done=true\n    start %s\n' % SERVICE,
                   'on property:ro.crypto.state=unencrypted\n    start %s\n' % SERVICE):
        if needle not in text:
            raise ValueError('The thermal rc lacks: ' + needle.strip())
    return data


def _apex_lines(text):
    return [line for line in text.splitlines()
            if re.match(r'\s*(TW|AERA)_EXCLUDE_APEX\s*[:+?]?=', line)]


def configure_lafa_ports(device):
    device = Path(device)
    source, rc = thermal_source(), thermal_rc()
    module_dir = device / 'thermalguard'
    if module_dir.exists():
        raise ValueError('thermalguard/ already exists in the Neo8 device tree')
    module_dir.mkdir()
    (module_dir / 'ThermalGuard.cpp').write_bytes(source)
    (module_dir / 'Android.bp').write_text(ANDROID_BP)
    rc_target = device / 'prebuilt' / RC_PATH
    if rc_target.exists():
        raise ValueError(RC_PATH + ' already exists in the Neo8 prebuilts')
    rc_target.parent.mkdir(parents=True, exist_ok=True)
    rc_target.write_bytes(rc)
    rc_target.chmod(0o644)
    mk = device / 'device.mk'
    text = mk.read_text()
    if MODULE in text:
        raise ValueError(MODULE + ' is already listed in device.mk')
    mk.write_text(text.rstrip('\n') + '\n\n# AERA thermal guard, ported from lafa\n' + PACKAGES_LINE + '\n')
    board = device / 'BoardConfig.mk'
    text = board.read_text()
    if _apex_lines(text):
        raise ValueError('BoardConfig.mk already sets EXCLUDE_APEX')
    board.write_text(text.rstrip('\n') + '\n\n# lafa builds without APEX; on Neo8 only the CTS shim APEX was found\n'
                     + APEX_LINE + '\n')
    return {'thermal_guard': {'module': MODULE, 'service': SERVICE, 'rc': RC_PATH,
                              'source_sha256': SOURCE_SHA256,
                              'started_on': ['twrp.decrypt.done=true', 'ro.crypto.state=unencrypted']},
            'apex': APEX_LINE}


def _read(path):
    try:
        return path.read_bytes()
    except FileNotFoundError:
        raise ValueError('Missing ' + str(path)) from None


def validate_lafa_ports(device):
    device = Path(device)
    if _read(device / 'thermalguard/ThermalGuard.cpp') != thermal_source():
        raise ValueError('Device tree thermal guard source differs from the ported source')
    if _read(device / 'thermalguard/Android.bp') != ANDROID_BP.encode():
        raise ValueError('Unexpected thermal guard Android.bp')
    if _read(device / 'prebuilt' / RC_PATH) != thermal_rc():
        raise ValueError('Unexpected thermal guard rc')
    names = []
    for bp in device.rglob('Android.bp'):
        names += re.findall(r'^\s*name:\s*"([^"]+)"', bp.read_text(), re.M)
    if names.count(MODULE) != 1:
        raise ValueError('Expected exactly one %s module in the device tree' % MODULE)
    if (device / 'device.mk').read_text().splitlines().count(PACKAGES_LINE) != 1:
        raise ValueError('device.mk must list %s exactly once' % MODULE)
    if _apex_lines((device / 'BoardConfig.mk').read_text()) != [APEX_LINE]:
        raise ValueError('BoardConfig.mk must contain exactly "%s"' % APEX_LINE)
    return {'thermal_guard': MODULE, 'apex': 'excluded'}


def validate_lafa_ports_image(entries):
    rc = entries.get(RC_PATH)
    if not rc or not stat.S_ISREG(rc['mode']) or rc['data'] != thermal_rc():
        raise ValueError('Missing or mismatched ' + RC_PATH)
    binary = entries.get(BINARY_PATH)
    if (not binary or not stat.S_ISREG(binary['mode']) or not binary['mode'] & 0o111
            or not binary['data'].startswith(b'\x7fELF') or binary['data'][4] != 2
            or binary['data'][18] != 0xb7):
        raise ValueError('Missing executable AArch64 ' + BINARY_PATH)
    for needle in (b'[aera-thermal-guard] ', b'aera.thermal.status', b'/sys/class/thermal/thermal_zone*'):
        if needle not in binary['data']:
            raise ValueError(BINARY_PATH + ' lacks ' + needle.decode())
    services = []
    for path, entry in entries.items():
        if path.endswith('.rc') and stat.S_ISREG(entry['mode']):
            services += re.findall(rb'^service (\S+) ', entry['data'], re.M)
    if services.count(SERVICE.encode()) != 1 or b'aera-thermal-guard' in services:
        raise ValueError('Expected exactly one thermal guard service')
    recovery = entries['system/bin/recovery']['data']
    if APEX_DISABLED not in recovery or any(marker in recovery for marker in APEX_ENABLED):
        raise ValueError('Recovery ELF was built with APEX support')
    return {'thermal_guard': BINARY_PATH, 'apex': 'excluded'}
