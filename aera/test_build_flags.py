#!/usr/bin/env python3
"""Check that the device settings reach the recovery's compiler flags.

BoardConfig.mk and vendorsetup.sh use AERA_* names. AERA's aera_config.mk and
aera_build.mk translate them, and a name that they do not know is ignored
without an error. This runs both real makefiles with the prepared settings.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile

# Setting in the device tree -> flag for the recovery sources.
EXPECTED = {
    'AERA_AB_DEVICE_WITH_RECOVERY_PARTITION': '-DOF_AB_DEVICE_WITH_RECOVERY_PARTITION=1',
    'AERA_ENABLE_WLAN': '-DOF_ENABLE_WLAN',
    'AERA_AB_DEVICE': '-DAERA_AB_DEVICE=1',
    'AERA_VIRTUAL_AB_DEVICE': '-DAERA_VIRTUAL_AB_DEVICE=1',
    'AERA_VANILLA_BUILD': '-DAERA_VANILLA_BUILD=1',
}
MAKEFILE = '''LOCAL_PATH := bootable/recovery
TARGET_ARCH := arm64
AB_OTA_UPDATER := true
include settings.mk
include $(LOCAL_PATH)/aera_config.mk
include $(LOCAL_PATH)/aera_build.mk
.PHONY: show
show: ; @printf '%s\\n' $(LOCAL_CFLAGS)
'''


def settings(device):
    """Plain assignments of the prepared BoardConfig.mk that AERA's makefiles read."""
    lines = (device / 'BoardConfig.mk').read_text().splitlines()
    found = [line for line in lines
             if re.match(r'(AERA|OF|TW)_\w+\s*:=', line) and '$(' not in line and not line.endswith('\\')]
    header = [line for line in lines if re.match(r'BOARD_BOOT_HEADER_VERSION\s*:=\s*\d+$', line)]
    return '\n'.join(found + header) + '\n'


def flags(recovery_root, device, board):
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / 'bootable').mkdir()
        (root / 'bootable/recovery').symlink_to(recovery_root.resolve())
        # aera_build.mk only checks that these projects were synced.
        text = (recovery_root / 'aera_build.mk').read_text()
        for project in set(re.findall(r'\bexternal/[\w.+-]+(?=/Android\.bp)', text)):
            (root / project).mkdir(parents=True)
            (root / project / 'Android.bp').touch()
        (root / 'settings.mk').write_text(board)
        (root / 'Makefile').write_text(MAKEFILE)
        environment = subprocess.run(
            ['sh', '-c', '. "$1" && env', 'sh', str(device / 'vendorsetup.sh')], check=True, text=True,
            capture_output=True, env={'PATH': os.environ['PATH'], 'AERA_BUILD_DEVICE': 'RE6402L1'}).stdout
        env = dict(line.split('=', 1) for line in environment.splitlines() if '=' in line)
        result = subprocess.run(['make', '-s', '-C', tmp, 'show'], env=env, text=True, capture_output=True)
        if result.returncode:
            raise AssertionError(result.stderr[-2000:])
        return set(result.stdout.replace('"', '').split())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', type=Path, required=True)
    parser.add_argument('--recovery-root', type=Path, required=True)
    args = parser.parse_args()
    board = settings(args.device)
    actual = flags(args.recovery_root, args.device, board)
    for name, flag in EXPECTED.items():
        assert any(value == flag or value.startswith(flag + '=') for value in actual), (name, flag)
    # The check notices a setting that is missing.
    name = 'AERA_AB_DEVICE_WITH_RECOVERY_PARTITION'
    without = ''.join(line + '\n' for line in board.splitlines() if not line.startswith(name))
    assert without != board, name + ' is not in BoardConfig.mk'
    assert EXPECTED[name] not in flags(args.recovery_root, args.device, without)
    print('PASS: %d device settings reach the recovery compiler flags' % len(EXPECTED))


if __name__ == '__main__':
    main()
