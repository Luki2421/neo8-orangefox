#!/usr/bin/env python3
"""Host checks for Neo8 WLAN assembly and real shell dependency traversal.

insmod is mocked. These tests do not assert that the phone's radio works.
"""
import argparse
from copy import deepcopy
from pathlib import Path
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'scripts'))
from boot_ramdisk import read_recovery
from secure_element_bundle import verified_reference
from wifi_config import (expected_files, make_loader, validate_wifi_image, validate_mac_helper,
                         FIRMWARE_DIRS, BUILT_BINARIES, MAC_MARKER, MAC_MODULE)

WIFI = Path(__file__).resolve().parent / 'wifi'


def check_module_traversal(loader):
    begin = loader.index('module_loaded() {')
    end = loader.index('\nload_with_dependencies /', begin)
    functions = loader[begin:end]
    for label, dep, files, fail, success, order in (
        ('bare names', 'main.ko: dep.ko\ndep.ko:\n', ('main', 'dep'), '', True, ['dep.ko', 'main.ko']),
        ('path names', 'kernel/main.ko: kernel/dep.ko\nkernel/dep.ko:\n', ('main', 'dep'), '', True, ['dep.ko', 'main.ko']),
        ('nested dependency', 'main.ko: kernel/dep.ko\nkernel/dep.ko:\n', ('main', 'kernel/dep'), '', True, ['dep.ko', 'main.ko']),
        ('missing dependency', 'main.ko: missing.ko\n', ('main',), '', False, []),
        ('failed dependency', 'main.ko: dep.ko\n', ('main', 'dep'), 'dep.ko', False, ['dep.ko']),
        ('cycle', 'main.ko: dep.ko\ndep.ko: main.ko\n', ('main', 'dep'), '', False, []),
        ('shared dependency', 'main.ko: a.ko b.ko\na.ko: dep.ko\nb.ko: dep.ko\ndep.ko:\n',
         ('main', 'a', 'b', 'dep'), '', True, ['dep.ko', 'a.ko', 'b.ko', 'main.ko']),
    ):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            modules = root / 'vendor_dlkm/lib/modules'
            modules.mkdir(parents=True)
            (root / 'loaded').write_text('')
            (root / 'seen').mkdir()
            (modules / 'modules.dep').write_text(dep)
            for name in files:
                (modules / (name + '.ko')).parent.mkdir(parents=True, exist_ok=True)
                (modules / (name + '.ko')).touch()
            script = functions.replace('/tmp/aera-wifi', str(root)).replace('/proc/modules', str(root / 'loaded'))
            mock = '''
insmod() {
    name=$(basename "$1")
    echo "$name" >> "$TEST_ROOT/order"
    [ "$name" != "$FAIL_MODULE" ] || return 1
    echo "${name%.ko} 1 0 - Live 0" >> "$TEST_ROOT/loaded"
}
'''
            result = subprocess.run(['sh', '-c', mock + script + '\nload_with_dependencies main.ko'],
                env={'PATH': '/usr/bin:/bin', 'SEEN_DIR': str(root / 'seen'),
                     'TEST_ROOT': tmp, 'FAIL_MODULE': fail}, capture_output=True, text=True, timeout=5)
            assert (result.returncode == 0) == success, (label, result.stdout, result.stderr)
            actual = (root / 'order').read_text().splitlines() if (root / 'order').exists() else []
            assert actual == order, (label, actual)
    # Re-enabling WLAN must not insert an already loaded qcacld under its alias.
    with tempfile.TemporaryDirectory() as tmp:
        loaded = Path(tmp) / 'loaded'
        loaded.write_text('wlan 1 0 - Live 0\n')
        subprocess.run(['sh', '-c', functions.replace('/proc/modules', str(loaded)) +
                        '\nmodule_loaded qca_cld3_wcn7750.ko'], check=True)
    print('PASS: 7 shell dependency scenarios and qcacld loaded-name alias')


def check_library_environments(loader):
    """Run the generated launch functions with stand-in HAL/CNSS programs.

    Verify the environment each child receives, not Android ABI compatibility.
    """
    begin = loader.index('start_cnss_daemon() {')
    end = loader.index('\nstart_wifi_hal_with_retry() {', begin)
    launches = loader[begin:end] + '\nstart_wifi_hal || exit 1\nwait\n'
    assignments = '\n'.join(line for line in loader.splitlines()
                            if line.startswith(('CNSS_LIBS=', 'WIFI_AIDL_LIBS=')))
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        paths = {
            '/tmp/aera-wifi/vendor/bin/cnss-daemon': root / 'cnss',
            '/tmp/aera-wifi/vendor/bin/hw/android.hardware.wifi-service': root / 'hal',
            '/system/bin/neo8_wifi_hal_client': root / 'client',
        }
        for original, path in paths.items():
            path.write_text('#!/bin/sh\nprintf "%s\\n" "$LD_LIBRARY_PATH" > "$0.env"\n')
            path.chmod(0o755)
            launches = launches.replace(original, str(path))
        launches = launches.replace('/system/bin/toybox', 'mock_toybox')
        mocks = '''
mock_toybox() {
    [ "$2" = cnss-daemon ] && [ -f "$TEST_ROOT/cnss.env" ]
}
sleep() { /bin/sleep 0.05; }
'''
        script = assignments + '\n' + mocks + launches
        script += '\n[ "$LD_LIBRARY_PATH" = parent-sentinel ]\n'
        subprocess.run(['sh', '-c', script], check=True, capture_output=True,
                       env={'PATH': '/usr/bin:/bin', 'STOCK': '/tmp/aera-wifi',
                            'TEST_ROOT': tmp, 'LOG': str(root / 'log'),
                            'LD_LIBRARY_PATH': 'parent-sentinel'}, timeout=5)
        for name in ('hal', 'client'):
            search = (root / (name + '.env')).read_text().strip().split(':')
            assert search[:2] == ['/system/lib64', '/system_ext/lib64'], (name, search)
            assert search.index('/tmp/aera-wifi/vendor/lib64') > 1, (name, search)
        assert (root / 'cnss.env').read_text().startswith('/tmp/aera-wifi/vendor/lib64:')
    print('PASS: HAL/client system libraries first, CNSS vendor first, parent unchanged')


def check_hal_start_retry(loader):
    """Exercise delayed readiness and ensure unrelated failures stay fatal."""
    begin = loader.index('start_wifi_hal_with_retry() {')
    end = loader.index('\nstart_wifi_hal_with_retry || exit 1', begin)
    retry = loader[begin:end]
    cases = [((0,), 0), ((3, 0), 0), ((3, 3, 0), 0), ((3, 3, 3), 3)]
    for status in (1, 2, 4, 5, 6, 7, 8, 9, 10, 126, 127):
        cases.extend([((status,), status), ((3, status), status)])
    for statuses, expected in cases:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'statuses').write_text('\n'.join(map(str, statuses)) + '\n')
            mocks = '''
start_wifi_hal() {
    local status
    status=$(head -n 1 "$TEST_ROOT/statuses")
    sed '1d' "$TEST_ROOT/statuses" > "$TEST_ROOT/next"
    mv "$TEST_ROOT/next" "$TEST_ROOT/statuses"
    echo call >> "$TEST_ROOT/calls"
    return "${status:-99}"
}
sleep() { echo "$1" >> "$TEST_ROOT/sleeps"; }
'''
            mark = root / 'mark'
            result = subprocess.run(['sh', '-c', mocks + retry + '\nstart_wifi_hal_with_retry'],
                env={'PATH': '/usr/bin:/bin', 'TEST_ROOT': tmp, 'NEO8_WIFI_START_MARK': str(mark)},
                capture_output=True, text=True, timeout=5)
            assert result.returncode == expected, (statuses, result.stdout, result.stderr)
            # The reboot hook's marker stays only while the driver may still be starting.
            assert mark.exists() == (expected == 3), (statuses, mark.exists())
            if expected == 3:
                float(mark.read_text())
            assert (root / 'calls').read_text().splitlines() == ['call'] * len(statuses)
            pauses = (root / 'sleeps').read_text().splitlines() if (root / 'sleeps').exists() else []
            assert pauses == ['8'] * (len(statuses) - 1), (statuses, pauses)
    print(f'PASS: {len(cases)} HAL startup retry and fatal-error scenarios')


def check_prewarm():
    """Run the real pre-warm script with mocked properties and storage."""
    script = (Path(__file__).resolve().parent / 'wifi/neo8-wifi-prewarm.sh').read_text()
    rc = (Path(__file__).resolve().parent / 'wifi/init.neo8-wifi.rc').read_text()
    assert rc.count('on property:twrp.decrypt.done=true\n    start neo8-wifi-prewarm\n') == 1
    assert rc.count('service neo8-wifi-prewarm ') == 1 and rc.count('service wpa_supplicant ') == 1
    # No boot, init or early-boot trigger may start the hardware loader.
    triggers = [line for line in rc.splitlines() if line.startswith('on ')]
    assert triggers == ['on property:sys.aera.wlan.up=1', 'on property:twrp.decrypt.done=true'], triggers
    cases = [  # (storage present, opt-in file, service state, expect request)
        (True, True, '', True), (True, True, 'stopped', True), (True, False, '', False),
        (True, True, 'running', False), (True, True, 'restarting', False),
        (False, False, '', False), (True, False, 'running', False), (True, False, 'stopped', False)]
    for storage, marker, state, expected in cases:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            if storage:
                (root / 'media/AERA').mkdir(parents=True)
            if marker:
                (root / 'media/AERA/wifi-prewarm').touch()
            body = script.replace('MEDIA=/data/media/0', f'MEDIA={root}/media')
            body = body.replace('exec >>/tmp/neo8-wifi-service.log 2>&1', f'exec >>{root}/log 2>&1')
            body = body.replace('export PATH=/system/bin:/sbin:/vendor/bin', '')
            assert str(root) in body and '/tmp/neo8' not in body
            mocks = f'''
getprop() {{ [ "$1" = init.svc.wpa_supplicant ] && echo "{state}"; }}
setprop() {{ echo "$1=$2" >> {root}/props; }}
sleep() {{ echo "$1" >> {root}/sleeps; }}
'''
            result = subprocess.run(['sh', '-c', mocks + body], env={'PATH': '/usr/bin:/bin'},
                                    capture_output=True, text=True, timeout=5)
            assert result.returncode == 0, (result.stdout, result.stderr)
            props = (root / 'props').read_text().splitlines() if (root / 'props').exists() else []
            assert props == (['sys.aera.wlan.up=1'] if expected else []), (storage, marker, state, props)
            sleeps = (root / 'sleeps').read_text().splitlines() if (root / 'sleeps').exists() else []
            assert sleeps == ([] if storage else ['1'] * 5), sleeps
    print(f'PASS: {len(cases)} Wi-Fi pre-warm scenarios')


def check_mac_helper():
    """Compile the real helper and check its replies and decisions on the host."""
    wrapped = ('qrtr_open', 'qrtr_new_lookup', 'qrtr_new_server', 'qrtr_remove_server',
               'qrtr_close', 'qrtr_poll', 'qrtr_sendto', 'recvfrom', 'getsockname', 'usleep')
    with tempfile.TemporaryDirectory() as tmp:
        program = Path(tmp) / 'mac_test'
        subprocess.run(['cc', '-D_GNU_SOURCE', '-Wall', '-Wextra', '-Werror', '-Wno-sign-compare',
                        '-Wno-missing-field-initializers', '-I', str(WIFI / 'mac/qrtr/include'),
                        str(WIFI / 'mac/mac_test.c'),
                        *(str(WIFI / 'mac/qrtr/lib' / n) for n in ('qrtr.c', 'qmi.c', 'logging.c')),
                        *('-Wl,--wrap=' + name for name in wrapped), '-o', str(program)], check=True)
        result = subprocess.run([str(program)], capture_output=True, text=True, timeout=30)
        assert result.returncode == 0, result.stderr
        print(result.stdout.strip())


def check_service_start():
    """Run the real service script up to the loader with stand-in programs."""
    source = (WIFI / 'neo8-wifi-service.sh').read_text()
    # The helper must be up before the loader inserts the WLAN driver.
    assert source.index('/system/bin/neo8-wlan-mac &') < source.index('/system/bin/neo8-wifi-loader.sh')
    for label, helper, expect_helper in (
            ('answering', '#!/bin/sh\ntouch "$TEST_ROOT/helper"\nexec sleep 3\n', True),
            ('failing', '#!/bin/sh\ntouch "$TEST_ROOT/helper"\nexit 1\n', True),
            ('missing', None, False)):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'bin').mkdir()
            programs = {
                'toybox': '#!/bin/sh\nshift 4\nexec "$@"\n',  # timeout -k 5 100 <command>
                'sh': '#!/bin/sh\nexec /bin/sh "$@"\n',
                # Fail on purpose: the script must stop here with status 1.
                'neo8-wifi-loader.sh': 'n=0\nwhile [ "$EXPECT_HELPER" = 1 ] && [ ! -e "$TEST_ROOT/helper" ]; do\n'
                                       '    n=$((n + 1)); [ "$n" -lt 50 ] || break; sleep 0.1\ndone\n'
                                       'touch "$TEST_ROOT/loader"\nexit 9\n'}
            if helper:
                programs['neo8-wlan-mac'] = helper
            for name, text in programs.items():
                (root / 'bin' / name).write_text(text)
                (root / 'bin' / name).chmod(0o755)
            script = source.replace('export PATH=/system/bin:/sbin:/vendor/bin', '')
            script = script.replace('/system/bin/', f'{root}/bin/').replace('/tmp/recovery', f'{root}/recovery')
            script = script.replace('/tmp/neo8-wifi-service.log', f'{root}/log')
            result = subprocess.run(['/bin/sh', '-c', script], timeout=20, env={
                'PATH': '/usr/bin:/bin', 'TEST_ROOT': tmp, 'EXPECT_HELPER': '1' if expect_helper else '0'})
            log = (root / 'log').read_text()
            assert result.returncode == 1 and (root / 'loader').exists(), (label, log)
            assert (root / 'helper').exists() == expect_helper, (label, log)
            assert 'Neo8 Wi-Fi setup failed' in (root / 'recovery.log').read_text()
    print('PASS: MAC helper starts before the loader and never blocks it (3 scenarios)')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True, type=Path)
    parser.add_argument('--reference', required=True)
    args = parser.parse_args()
    reference = verified_reference(*read_recovery(args.reference))
    expected = expected_files(reference)
    for path, data in expected.items():
        assert (args.device / 'prebuilt' / path).read_bytes() == data, path
        if path.endswith('.sh'):
            subprocess.run(['sh', '-n', str(args.device / 'prebuilt' / path)], check=True)
    board = (args.device / 'BoardConfig.mk').read_text()
    assert 'AERA_ENABLE_WLAN := 1' in board
    assert 'BOARD_WPA_SUPPLICANT_DRIVER := NL80211' in board
    loader = make_loader(reference)
    # Source regression checks for the specific decryption-clobber risk.
    assert '\nmount_partition /vendor' not in loader
    assert '\nmount_partition /odm' not in loader
    assert '/dev/block/sda2' not in loader
    assert 'chmod 0770 /data/vendor/wifi' not in loader
    check_module_traversal(loader)
    check_library_environments(loader)
    check_hal_start_retry(loader)
    check_prewarm()
    check_mac_helper()
    check_service_start()
    validate_mac_helper(args.device)
    fixture = {p: {'mode': 0o100755, 'data': data} for p, data in expected.items()}
    fixture['system/etc/ueventd.rc'] = {'mode': 0o100644, 'data': ' '.join(FIRMWARE_DIRS).encode()}
    fixture['system/bin/recovery'] = {'mode': 0o100755, 'data': b'WLAN: triggering supplicant bring-up'}
    for name in BUILT_BINARIES:
        fixture['system/bin/' + name] = {'mode': 0o100755, 'data': b'\x7fELFtest'}
    mac_elf = b'\x7fELF\x02' + bytes(13) + b'\xb7\x00' + MAC_MARKER
    fixture['system/bin/' + MAC_MODULE]['data'] = mac_elf
    validate_wifi_image(fixture, reference)
    cases = []
    for path in (*expected, *('system/bin/' + n for n in BUILT_BINARIES)):
        broken = deepcopy(fixture)
        del broken[path]
        cases.append(broken)
    broken = deepcopy(fixture)
    broken['system/bin/recovery']['data'] = b'Wi-Fi unavailable'
    cases.append(broken)
    broken = deepcopy(fixture)
    broken['vendor/etc/init/duplicate.rc'] = {'mode': 0o100644, 'data': b'service wpa_supplicant /other\n'}
    cases.append(broken)
    for data in (mac_elf.replace(MAC_MARKER, b'other'), mac_elf.replace(b'\xb7', b'\x3e')):
        broken = deepcopy(fixture)
        broken['system/bin/' + MAC_MODULE]['data'] = data
        cases.append(broken)
    for broken in cases:
        try:
            validate_wifi_image(broken, reference)
        except ValueError:
            pass
        else:
            raise AssertionError('Accepted broken Wi-Fi image fixture')
    print(f'PASS: source assembly and {len(cases)} rejected broken image fixtures')


if __name__ == '__main__':
    main()
