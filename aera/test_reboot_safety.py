#!/usr/bin/env python3
"""Checks for the Neo8 reboot-safety files and patch 0012.

Without arguments: shell syntax, a run of beforereboot.sh with host stand-ins
for the Android tools (a task that ignores SIGTERM must be killed and the hook
must finish within its deadline), the crypto HAL start order, and rc generation
on a synthetic device tree. --device checks the prepared device tree;
--recovery-root compiles the patched RestartDynamicServices with host doubles.
Real shutdown behaviour and HAL start timing require device tests.
"""
import argparse
import os
from pathlib import Path
import shutil
import stat
import subprocess
import tempfile
import threading
import time

import reboot_safety as rs
from test_mtp_readiness import function

HERE = Path(__file__).resolve().parent
SAMPLE = {
    'vendor/odm/etc/init/nfc-service-tms.rc':
        'service nfc_hal_service.tms.aidl /odm/bin/hw/android.hardware.nfc-service-tms\n'
        '    class hal\n    user root\n    group nfc\n    seclabel u:r:recovery:s0\n',
    'vendor/odm/etc/init/secure_element-service-tms.rc':
        '# comment\nservice secure_element_hal_service.aidl /odm/bin/hw/neo8-secure-element-launcher.sh\n'
        '    class hal\n    user root\n    # inner comment\n    group secure_element readproc\n'
        '    seclabel u:r:recovery:s0\n\non post-fs-data\n    mkdir /data/vendor/x\n',
    'vendor/odm/etc/init/android.hardware.weaver-service-tms.rc':
        'service vendor.weaver_tms /odm/bin/hw/android.hardware.weaver-service-tms\r\n'
        '    class hal\r\n    user root\r\n    group system drmrpc\r\n'
        '    capabilities SYS_ADMIN SYS_NICE WAKE_ALARM\r\n    seclabel u:r:recovery:s0\r\n',
}


def expect_error(callable_, text):
    try:
        callable_()
    except ValueError as error:
        assert text in str(error), error
        return
    raise AssertionError('expected ValueError: ' + text)


def stand_ins(directory, pgrep_target, pattern='wpa_supplicant'):
    """Host doubles for toybox pgrep/tac/ifconfig and the Android commands."""
    calls = directory / 'calls'
    tools = {
        'toybox': '#!/bin/sh\necho "toybox $*" >> "%s"\ncase "$1" in\n'
                  '  pgrep) [ "$3" = %s ] && echo %s ;;\n'
                  '  tac) shift; tac "$@" ;;\nesac\nexit 0\n' % (calls, pattern, pgrep_target),
        'setprop': '#!/bin/sh\necho "setprop $*" >> "%s"\n' % calls,
        'getprop': '#!/bin/sh\ncase "$1" in "init.svc.$FAKE_STOPPED") echo stopped ;; *) echo running ;; esac\n',
    }
    for name in ('umount', 'dmesg', 'sync'):
        tools[name] = '#!/bin/sh\necho "%s $*" >> "%s"\n' % (name, calls)
    for name, text in tools.items():
        (directory / name).write_text(text)
        (directory / name).chmod(0o755)
    return calls


def run_hook():
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        stubborn = subprocess.Popen(['sh', '-c', 'trap "" TERM; while :; do sleep 1; done'])
        try:
            calls = stand_ins(tmp, stubborn.pid)
            (tmp / 'media').mkdir()
            env = dict(os.environ, NEO8_BEFORE_REBOOT_PATH='%s:/usr/bin:/bin' % tmp,
                       NEO8_BEFORE_REBOOT_TOYBOX=str(tmp / 'toybox'),
                       NEO8_BEFORE_REBOOT_LOG=str(tmp / 'hook.log'),
                       NEO8_BEFORE_REBOOT_MEDIA=str(tmp / 'media'),
                       NEO8_BEFORE_REBOOT_NET=str(tmp / 'media'),
                       NEO8_WIFI_START_MARK=str(tmp / 'no-mark'))
            start = time.monotonic()
            subprocess.run(['sh', str(HERE / 'reboot/beforereboot.sh')], env=env,
                           check=True, timeout=30, stdout=subprocess.DEVNULL)
            elapsed = time.monotonic() - start
            stubborn.wait(timeout=5)  # SIGKILL ends it
        finally:
            if stubborn.poll() is None:
                stubborn.kill()
        log = (tmp / 'hook.log').read_text()
        assert elapsed < 12, elapsed
        assert 'Wi-Fi: SIGTERM %d' % stubborn.pid in log and 'Wi-Fi: SIGKILL %d' % stubborn.pid in log, log
        assert 'Browser/games: nothing running' in log and 'Neo8 before-reboot: done' in log, log
        assert (tmp / 'media/AERA/logs/neo8-before-reboot.log').read_text() == log
        text = calls.read_text()
        assert 'setprop ctl.stop wpa_supplicant' in text and 'sync' in text, text
        assert text.index('setprop ctl.stop neo8-wifi-prewarm') < text.index('setprop ctl.stop wpa_supplicant')
        # A second run keeps the previous log.
        subprocess.run(['sh', str(HERE / 'reboot/beforereboot.sh')], env=env, check=True, timeout=30)
        assert (tmp / 'media/AERA/logs/neo8-before-reboot.prev.log').read_text() == log
    return round(elapsed, 1)


def unused_pid():
    pid = 4190000
    while Path('/proc/%d' % pid).exists():
        pid += 1
    return pid


def fake_task(proc, pid, wchan):
    """A /proc entry of a task blocked in a driver call (state D)."""
    task = proc / str(pid)
    task.mkdir(parents=True)
    (task / 'stat').write_text('%d (binder:%d_2) D 1 1 1 0 -1 4194560\n' % (pid, pid))
    (task / 'comm').write_text('binder:%d_2\n' % pid)
    (task / 'wchan').write_text(wchan)
    (task / 'stack').write_text('[<0>] %s+0x304/0xbcc [qca_cld3_wcn7750]\n[<0>] vfs_write+0x1a4/0x45c\n' % wchan)
    return task


def run_hook_wlan_start():
    """The vendor Wi-Fi HAL stuck in the WLAN driver start (device log 12.12):
    the hook waits for the driver call, then for wlan0, and takes wlan0 down;
    a call that never returns is reported after the (shortened) deadline."""
    timings = {}
    for case in ('released', 'blocked'):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            pid = unused_pid()
            task = fake_task(tmp / 'proc', pid, 'wlan_hdd_state_ctrl_param_write')
            calls = stand_ins(tmp, pid, 'android.hardware.wifi-service')
            (tmp / 'net').mkdir()
            env = dict(os.environ, NEO8_BEFORE_REBOOT_PATH='%s:/usr/bin:/bin' % tmp,
                       NEO8_BEFORE_REBOOT_TOYBOX=str(tmp / 'toybox'),
                       NEO8_BEFORE_REBOOT_LOG=str(tmp / 'hook.log'),
                       NEO8_BEFORE_REBOOT_MEDIA=str(tmp / 'none'),
                       NEO8_BEFORE_REBOOT_PROC=str(tmp / 'proc'),
                       NEO8_BEFORE_REBOOT_NET=str(tmp / 'net'),
                       NEO8_BEFORE_REBOOT_WLAN_WAIT='250' if case == 'released' else '30',
                       NEO8_BEFORE_REBOOT_WLAN_SETTLE='30',
                       NEO8_WIFI_START_MARK=str(tmp / 'no-mark'))
            timers = []
            if case == 'released':
                timers = [threading.Timer(3.0, shutil.rmtree, [task]),
                          threading.Timer(3.6, (tmp / 'net' / 'wlan0').mkdir)]
            start = time.monotonic()
            for timer in timers:
                timer.start()
            subprocess.run(['sh', str(HERE / 'reboot/beforereboot.sh')], env=env, check=True, timeout=60)
            elapsed = time.monotonic() - start
            for timer in timers:
                timer.join()
            log = (tmp / 'hook.log').read_text()
            assert 'Wi-Fi: SIGKILL %d' % pid in log, log
            assert 'WLAN driver start in progress (pid %d)' % pid in log, log
            assert 'wchan wlan_hdd_state_ctrl_param_write' in log and '[qca_cld3_wcn7750]' in log, log
            if case == 'released':
                assert 'WLAN driver call returned after' in log, log
                assert 'WLAN driver start finished (wlan0 after' in log, log
                assert 'toybox ifconfig wlan0 down' in calls.read_text()
                assert 3.5 < elapsed < 9, elapsed
            else:
                assert 'Still blocked in the kernel after' in log and 'returned' not in log, log
                assert 4 < elapsed < 10, elapsed
            assert log.rstrip().endswith('Neo8 before-reboot: done'), log
            timings[case] = round(elapsed, 1)
    return timings


def run_hook_budget():
    """Everything stuck at once: a WLAN driver call that never returns and a
    /data that hangs on mkdir. The shared budget (3 s here) ends the waits and
    the log copy has its own 3 s; the hook still exits."""
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        pid = unused_pid()
        fake_task(tmp / 'proc', pid, 'wlan_hdd_state_ctrl_param_write')
        stand_ins(tmp, pid, 'android.hardware.wifi-service')
        (tmp / 'mkdir').write_text('#!/bin/sh\nexec sleep 8\n')
        (tmp / 'mkdir').chmod(0o755)
        (tmp / 'net').mkdir()
        (tmp / 'media').mkdir()
        env = dict(os.environ, NEO8_BEFORE_REBOOT_PATH='%s:/usr/bin:/bin' % tmp,
                   NEO8_BEFORE_REBOOT_TOYBOX=str(tmp / 'toybox'),
                   NEO8_BEFORE_REBOOT_LOG=str(tmp / 'hook.log'),
                   NEO8_BEFORE_REBOOT_MEDIA=str(tmp / 'media'),
                   NEO8_BEFORE_REBOOT_PROC=str(tmp / 'proc'),
                   NEO8_BEFORE_REBOOT_NET=str(tmp / 'net'),
                   NEO8_BEFORE_REBOOT_BUDGET='30',
                   NEO8_WIFI_START_MARK=str(tmp / 'no-mark'))
        start = time.monotonic()
        subprocess.run(['sh', str(HERE / 'reboot/beforereboot.sh')], env=env, check=True,
                       timeout=60, stdout=subprocess.DEVNULL)
        elapsed = time.monotonic() - start
        log = (tmp / 'hook.log').read_text()
        assert 'WLAN driver start in progress' in log and 'Still blocked in the kernel after' in log, log
        assert 'Time budget of 3.0 s used up' in log, log
        assert 'not finished in 3 s' in log, log
        assert elapsed < 10, elapsed
        return round(elapsed, 1)


def host_uptime():
    return float(Path('/proc/uptime').read_text().split()[0])


def run_hook_marker():
    """No task blocked in the driver, but the Wi-Fi loader's marker says a WLAN
    start is in progress (its 8 s settle): wait for wlan0. Ignore a stale
    marker and one that is obsolete because wlan0 already exists."""
    results = {}
    for case, age, wlan0_at in (('fresh', 5, 2.0), ('stale', 120, None), ('done', 5, 0)):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            calls = stand_ins(tmp, 0, 'nothing-matches')
            (tmp / 'net').mkdir()
            (tmp / 'proc').mkdir()
            if wlan0_at == 0:
                (tmp / 'net' / 'wlan0').mkdir()
            mark = tmp / 'mark'
            mark.write_text('%.2f\n' % (host_uptime() - age))
            env = dict(os.environ, NEO8_BEFORE_REBOOT_PATH='%s:/usr/bin:/bin' % tmp,
                       NEO8_BEFORE_REBOOT_TOYBOX=str(tmp / 'toybox'),
                       NEO8_BEFORE_REBOOT_LOG=str(tmp / 'hook.log'),
                       NEO8_BEFORE_REBOOT_MEDIA=str(tmp / 'none'),
                       NEO8_BEFORE_REBOOT_PROC=str(tmp / 'proc'),
                       NEO8_BEFORE_REBOOT_NET=str(tmp / 'net'),
                       NEO8_WIFI_START_MARK=str(mark))
            timer = threading.Timer(wlan0_at, (tmp / 'net' / 'wlan0').mkdir) if wlan0_at else None
            start = time.monotonic()
            if timer:
                timer.start()
            subprocess.run(['sh', str(HERE / 'reboot/beforereboot.sh')], env=env, check=True, timeout=60)
            elapsed = time.monotonic() - start
            if timer:
                timer.join()
            log = (tmp / 'hook.log').read_text()
            if case == 'fresh':
                assert 'Wi-Fi loader marker, last attempt' in log, log
                assert 'Waiting up to 25.0 s for wlan0' in log, log
                assert 'WLAN driver start finished (wlan0 after' in log, log
                assert 'toybox ifconfig wlan0 down' in calls.read_text()
                assert 2.0 < elapsed < 6, elapsed
            else:
                assert 'marker' not in log and 'Waiting up to' not in log, log
                assert elapsed < 4, elapsed
            results[case] = round(elapsed, 1)
    return results


def run_order():
    for stopped in ('', 'secure_element_hal_service.aidl'):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            calls = stand_ins(tmp, 0)
            env = dict(os.environ, NEO8_CRYPTO_ORDER_PATH='%s:/usr/bin:/bin' % tmp,
                       NEO8_CRYPTO_ORDER_LOG=str(tmp / 'order.log'), FAKE_STOPPED=stopped)
            start = time.monotonic()
            subprocess.run(['sh', str(HERE / 'reboot/neo8-crypto-hal-order.sh')], env=env, check=True, timeout=30)
            elapsed = time.monotonic() - start
            props = [line.split()[1:3] for line in calls.read_text().splitlines() if line.startswith('setprop')]
            log = (tmp / 'order.log').read_text()
            # Every service is requested in order, even after one failed.
            assert [name for name, _ in props] == [prop for _, _, prop in rs.ORDERED] + ['vendor.crypto_hal.ready']
            if stopped:
                assert props[-1] == ['vendor.crypto_hal.ready', '0'], props
                assert "secure_element_hal_service.aidl is not running (state 'stopped'" in log, log
                assert 'not running: secure_element_hal_service.aidl' in log, log
                assert 5.9 < elapsed < 12, elapsed   # 3 s wait for the stopped one
            else:
                assert props[-1] == ['vendor.crypto_hal.ready', '1'], props
                assert 'HALs running, started in order' in log, log
                assert 2.9 < elapsed < 9, elapsed


def synthetic_tree():
    with tempfile.TemporaryDirectory() as tmp:
        device = Path(tmp)
        expect_error(lambda: rs.validate_reboot_safety(device), 'Missing')
        for path, text in SAMPLE.items():
            target = device / 'prebuilt' / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
        report = rs.configure_reboot_safety(device)
        assert report['ordered_crypto_hals'] == [s for _, s, _ in rs.ORDERED]
        rs.validate_reboot_safety(device)
        expect_error(lambda: rs.configure_reboot_safety(device), 'Refusing to replace')
        rc = (device / 'prebuilt' / rs.CRYPTO_RC).read_text()
        for _, service, prop in rs.ORDERED:
            block = rc[rc.index('service ' + service):].split('\n\n')[0]
            assert block.endswith('    disabled\n    override') or block.endswith('    disabled\n    override\n'), block
            assert 'on property:%s=1\n    start %s' % (prop, service) in rc
        assert 'inner comment' not in rc and 'mkdir' not in rc and '\r' not in rc
        assert '    capabilities SYS_ADMIN SYS_NICE WAKE_ALARM' in rc
        assert 'on boot\n    start neo8-crypto-hal-order' in rc and 'strongbox' not in rc
        # A changed definition must be picked up, never silently reverted.
        nfc = device / 'prebuilt' / rs.ORDERED[0][0]
        nfc.write_text(nfc.read_text().replace('group nfc', 'group nfc system'))
        expect_error(lambda: rs.validate_reboot_safety(device), 'Unexpected content')
        for path in rs.SCRIPTS:
            (device / 'prebuilt' / path).chmod(0o644)
        nfc.write_text(SAMPLE[rs.ORDERED[0][0]])
        expect_error(lambda: rs.validate_reboot_safety(device), 'Not executable')

        def image(**changes):
            entries = {path: {'data': (device / 'prebuilt' / path).read_bytes(), 'mode': stat.S_IFREG | 0o755}
                       for path in list(SAMPLE) + [rs.CRYPTO_RC] + list(rs.SCRIPTS)}
            entries['system/bin/recovery'] = {'data': b'\x7fELF' + b'\0'.join(rs.PATCH_MARKERS),
                                              'mode': stat.S_IFREG | 0o755}
            entries.update(changes)
            return entries
        assert rs.validate_reboot_safety_image(image())['wifi_restart_after_install'] == 'disabled'
        expect_error(lambda: rs.validate_reboot_safety_image(image(**{
            'system/bin/recovery': {'data': b'\x7fELF', 'mode': stat.S_IFREG | 0o755}})), 'patch 0012/0013')
        expect_error(lambda: rs.validate_reboot_safety_image(image(**{
            'init.recovery.qcom.rc': {'data': b'on boot\n    start vendor.weaver_tms\n',
                                      'mode': stat.S_IFREG | 0o644}})), 'outside the ordered chain')
        expect_error(lambda: rs.validate_reboot_safety_image(image(**{
            rs.BEFORE_REBOOT: {'data': b'#!/system/bin/sh\n', 'mode': stat.S_IFREG | 0o755}})), 'unexpected')
        expect_error(lambda: rs.validate_reboot_safety_image(image(**{
            rs.ORDERED[1][0]: {'data': b'service other /x\n', 'mode': stat.S_IFREG | 0o644}})), 'Missing service')
        expect_error(lambda: rs.service_block('service a /x\n    override\n', 'a'), 'already an override')
        expect_error(lambda: rs.service_block('service a /x\nservice a /y\n', 'a'), 'repeated')


RESTART_HARNESS = r'''
#include <cassert>
#include <map>
#include <string>
#include <vector>
static std::map<std::string, std::string> props;
static std::vector<std::string> started, printed;
#define LOGINFO(...) ((void)0)
static void gui_print(const char* text) { printed.push_back(text); }
static void property_set(const char* key, const char* value) {
    assert(std::string(key) == "ctl.start"); started.push_back(value);
}
namespace android { namespace base {
std::string GetProperty(const std::string& key, const std::string& fallback) {
    auto found = props.find(key); return found == props.end() ? fallback : found->second;
}
}}
'''
RESTART_MAIN = r'''
int main() {
    props["init.svc.vendor.keymint"] = "running";
    RestartDynamicServices({"vendor.weaver_tms", "wpa_supplicant", "vendor.keymint", "vendor.touch-aidl-1"});
    assert((started == std::vector<std::string>{"vendor.weaver_tms", "vendor.touch-aidl-1"}));
    assert(printed.size() == 1);
    return 0;
}
'''


def patched_source(root):
    manager = (root / 'partitionmanager.cpp').read_text()
    partition = (root / 'partition.cpp').read_text()
    probe = partition[partition.index('Neo8: always use the private probe'):]
    probe = probe[probe.index('if (Is_Super && Can_Be_Mounted'):]
    probe = probe[:probe.index('{')]
    assert 'aera-runtime-stage' not in probe and '!Is_Encrypted)' in probe, probe
    assert 'aera::ReadOnlyPartitionStats(Actual_Block_Device.c_str()' in partition
    code = function(manager, 'void RestartDynamicServices(')
    compiler = shutil.which('clang++') or shutil.which('g++')
    with tempfile.TemporaryDirectory() as tmp:
        source, binary = Path(tmp) / 'test.cpp', Path(tmp) / 'test'
        source.write_text(RESTART_HARNESS + code + RESTART_MAIN)
        subprocess.run([compiler, '-std=c++17', '-Wall', '-Werror', str(source), '-o', str(binary)], check=True)
        subprocess.run([str(binary)], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', type=Path)
    parser.add_argument('--recovery-root', type=Path)
    args = parser.parse_args()
    for script in rs.SCRIPTS.values():
        subprocess.run(['sh', '-n', str(HERE / 'reboot' / script)], check=True)
    rs.script_files()
    if args.device:
        print('reboot safety device tree OK:', rs.validate_reboot_safety(args.device))
    if args.recovery_root:
        patched_source(args.recovery_root)
        print('patch 0012 source checks passed')
    if not args.device and not args.recovery_root:
        elapsed = run_hook()
        wlan = run_hook_wlan_start()
        wlan.update(('marker ' + case, value) for case, value in run_hook_marker().items())
        wlan['all stuck, 3 s budget'] = run_hook_budget()
        run_order()
        synthetic_tree()
        print('reboot safety checks passed (hook: %s s with a stubborn task; WLAN driver start: %s)'
              % (elapsed, wlan))


if __name__ == '__main__':
    main()
