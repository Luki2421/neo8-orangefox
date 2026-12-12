#!/usr/bin/env python3
"""Host checks for the features ported from AERA's lafa tree (thermal guard, no APEX).

Configures a synthetic device tree, validates synthetic image entries, and compiles
the unchanged ThermalGuard.cpp against a stub libbase header with -Werror. With
--device it also validates a prepared Neo8 device tree.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import lafa_ports
from lafa_ports import (APEX_LINE, BINARY_PATH, MODULE, PACKAGES_LINE, RC_PATH,
                        configure_lafa_ports, thermal_rc, validate_lafa_ports,
                        validate_lafa_ports_image)

BOARD = 'TW_BRIGHTNESS_PATH := "/x"\nTW_NO_SCREEN_BLANK := true\n'
DEVICE_MK = 'DEVICE_PATH := device/realme/RE6402L1\nPRODUCT_PACKAGES += \\\n    fastbootd\n'
STUB = '''#pragma once
#include <string>
namespace android { namespace base {
bool SetProperty(const std::string& key, const std::string& value);
} }
'''


def expect_error(action, text=''):
    try:
        action()
    except ValueError as error:
        if text not in str(error):
            raise SystemExit('Unexpected error: %s' % error)
        return
    raise SystemExit('Expected ValueError ' + text)


def make_device(root, board=BOARD):
    device = Path(root) / 'RE6402L1'
    (device / 'prebuilt/system/etc/init').mkdir(parents=True)
    (device / 'wifi_hal_client').mkdir()
    (device / 'wifi_hal_client/Android.bp').write_text('cc_binary {\n    name: "neo8_wifi_hal_client",\n}\n')
    (device / 'BoardConfig.mk').write_text(board)
    (device / 'device.mk').write_text(DEVICE_MK)
    return device


def check_device_tree():
    with tempfile.TemporaryDirectory() as tmp:
        device = make_device(tmp)
        expect_error(lambda: validate_lafa_ports(device))
        report = configure_lafa_ports(device)
        assert report['thermal_guard']['module'] == MODULE, report
        validate_lafa_ports(device)
        assert (device / 'device.mk').read_text().endswith(PACKAGES_LINE + '\n')
        board = (device / 'BoardConfig.mk').read_text()
        assert board.startswith(BOARD) and board.endswith(APEX_LINE + '\n'), board
        assert (device / 'prebuilt' / RC_PATH).stat().st_mode & 0o777 == 0o644
        expect_error(lambda: configure_lafa_ports(device), 'already exists')
        # A second module with the same name anywhere in the tree is rejected.
        extra = device / 'other'
        extra.mkdir()
        (extra / 'Android.bp').write_text('cc_binary {\n    name: "%s",\n}\n' % MODULE)
        expect_error(lambda: validate_lafa_ports(device), 'exactly one')
    for existing in ('TW_EXCLUDE_APEX := false\n', 'AERA_EXCLUDE_APEX := true\n', '  TW_EXCLUDE_APEX=true\n'):
        with tempfile.TemporaryDirectory() as tmp:
            device = make_device(tmp, BOARD + existing)
            expect_error(lambda: configure_lafa_ports(device), 'EXCLUDE_APEX')
    with tempfile.TemporaryDirectory() as tmp:
        device = make_device(tmp)
        (device / 'device.mk').write_text(DEVICE_MK + 'PRODUCT_PACKAGES += %s\n' % MODULE)
        expect_error(lambda: configure_lafa_ports(device), 'device.mk')


def elf(*needles):
    header = bytearray(b'\x7fELF' + b'\x00' * 60)
    header[4] = 2
    header[18] = 0xb7
    return bytes(header) + b'\x00'.join(needles)


def entry(data, mode=0o100644):
    return {'mode': mode, 'data': data}


def good_entries():
    return {
        RC_PATH: entry(thermal_rc()),
        BINARY_PATH: entry(elf(b'[aera-thermal-guard] ', b'aera.thermal.status',
                               b'/sys/class/thermal/thermal_zone*'), 0o100755),
        'system/bin/recovery': entry(elf(b'Apex is disabled in this build\n'), 0o100755),
        'init.recovery.qcom.rc': entry(b'service vendor.keymint /x\n    class hal\n'),
    }


def check_image():
    validate_lafa_ports_image(good_entries())
    cases = []
    broken = good_entries(); broken[RC_PATH] = entry(thermal_rc() + b'\n# edited\n')
    cases.append((broken, RC_PATH))
    broken = good_entries(); del broken[BINARY_PATH]
    cases.append((broken, BINARY_PATH))
    broken = good_entries(); broken[BINARY_PATH]['mode'] = 0o100644
    cases.append((broken, BINARY_PATH))
    broken = good_entries(); broken[BINARY_PATH] = entry(elf(b'aera.thermal.status'), 0o100755)
    cases.append((broken, 'lacks'))
    broken = good_entries(); broken['vendor/etc/init/x.rc'] = entry(b'service aera-thermal-guard /system/bin/aera_thermal_guard\n')
    cases.append((broken, 'exactly one thermal'))
    broken = good_entries(); broken['system/etc/init/y.rc'] = entry(b'service neo8-thermal-guard /system/bin/x\n')
    cases.append((broken, 'exactly one thermal'))
    for marker in (b'Unable to load apex images from %s\n', b'twrp.apex.loaded'):
        broken = good_entries()
        broken['system/bin/recovery'] = entry(elf(b'Apex is disabled in this build\n', marker), 0o100755)
        cases.append((broken, 'APEX'))
    broken = good_entries(); broken['system/bin/recovery'] = entry(elf(b'other'), 0o100755)
    cases.append((broken, 'APEX'))
    for entries, text in cases:
        expect_error(lambda: validate_lafa_ports_image(entries), text)


def check_compiles():
    for compiler, extra in (('clang++', []), ('g++', ['-Wno-return-type'])):
        path = shutil.which(compiler)
        if not path:
            continue
        with tempfile.TemporaryDirectory() as tmp:
            include = Path(tmp) / 'android-base'
            include.mkdir()
            (include / 'properties.h').write_text(STUB)
            source = lafa_ports.HERE / 'ThermalGuard.cpp'
            subprocess.run([path, '-std=c++17', '-Wall', '-Wextra', '-Werror', *extra,
                            '-fsyntax-only', '-I', tmp, str(source)], check=True)
        return compiler
    print('No C++ compiler found; skipping the ThermalGuard.cpp compile check')
    return None


if __name__ == '__main__':
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--device', type=Path, help='prepared Neo8 device tree to validate')
    args = ap.parse_args()
    lafa_ports.thermal_source()
    check_device_tree()
    check_image()
    compiler = check_compiles()
    if args.device:
        print(validate_lafa_ports(args.device))
    print('lafa port checks passed' + (' (compiled with %s)' % compiler if compiler else ''))
