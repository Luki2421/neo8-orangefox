#!/usr/bin/env python3
"""flash_all.sh i flash_all.bat uruchomione z atrapa programu fastboot (fastboot.c).
Uzycie: pc.py FOLDER_Z_PACZKAMI [dash,bash,bat]. flash_all.bat wymaga wine i mingw (x86_64-w64-mingw32-gcc) - bez nich jest pomijany."""
import os, re, select, shutil, subprocess, sys, tempfile, zipfile

PKG = sys.argv[1]
HERE = os.path.dirname(os.path.abspath(__file__))
CHAIN = ['xbl', 'xbl_config', 'tz', 'hyp', 'abl', 'aop', 'devcfg', 'qupfw', 'multiimgqti']
REST = ['dsp', 'vm-bootsys', 'modem', 'boot', 'vbmeta']
W = tempfile.mkdtemp(prefix='franken-pc-')
subprocess.run(['cc', '-O1', '-w', '-o', W + '/fastboot', HERE + '/fastboot.c'], check=True)
RUN = {n: [shutil.which(n)] for n in ('dash', 'bash') if shutil.which(n)}
mingw = shutil.which('x86_64-w64-mingw32-gcc')
wine = next((p for p in ('/usr/lib/wine/wine64', shutil.which('wine64'), shutil.which('wine')) if p and os.path.exists(p)), None)
WENV = {'PATH': '/usr/bin:/bin', 'HOME': W, 'WINEPREFIX': W + '/wine', 'WINEDEBUG': '-all', 'WINEARCH': 'win64'}
if wine and mingw:
    subprocess.run([mingw, '-O1', '-w', '-o', W + '/fastboot.exe', HERE + '/fastboot.c'], check=True)
    RUN['bat'] = [wine, 'cmd', '/c', 'flash_all.bat']
if len(sys.argv) > 2: RUN = {k: v for k, v in RUN.items() if k in sys.argv[2].split(',')}
results = []


def check(name, ok, info=''):
    results.append(ok)
    print(('OK   ' if ok else 'FAIL ') + name + (' | ' + info if info else ''))


def phone(slot='a', product='canoe', userspace='no', ota='none', super_size=64 << 20, drop=(), single=(), small=(), fmt='0x%x', sizes=True):
    v = {'product': product, 'is-userspace': userspace, 'current-slot': slot, 'snapshot-update-status': ota, 'serialno': 'SIM123',
         'partition-size:super': '0x%X' % super_size, 'partition-size:userdata': '0x3b9aca0000', 'hidden': None if sizes else 'yes'}
    for n in CHAIN + REST + ['recovery']:
        size = 4096 if n in small else (4 << 20 if n == 'modem' else 65536)
        for s in ([''] if n in single else ['_a', '_b']):
            if n + s not in drop and sizes: v['partition-size:' + n + s] = fmt % size
    return {k: x for k, x in v.items() if x is not None}


def talk(cmd, answers, **kw):
    """Odpowiada na pytania skryptu dopiero, gdy sie pojawia (pause w cmd zjada cala przygotowana odpowiedz)."""
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kw)
    text = b''; seen = 0; left = list(answers)
    while True:
        if not select.select([p.stdout], [], [], 40)[0]:
            p.kill(); text += b'\n[test: skrypt czeka na odpowiedz]'; break
        chunk = os.read(p.stdout.fileno(), 65536)
        if not chunk: break
        text += chunk
        while True:
            m = re.compile(rb'Press any key to continue|type TAK to continue: |wipe data\? [\[(]t/n[\])]: ').search(text, seen)
            if not m: break
            seen = m.end()
            p.stdin.write(b'x' if m.group().startswith(b'Press') else (left.pop(0) if left else 'n').encode() + (b'\r\n' if 'cmd' in cmd else b'\n'))
            p.stdin.flush()
    p.stdin.close(); p.wait(timeout=60)
    return p.returncode, text.decode('utf-8', 'replace').replace('\r', '')


def flash(shell, pkg, answers=('n',), fail=(), **kw):
    """[answers]: odpowiedzi na kolejne pytania skryptu."""
    d = tempfile.mkdtemp(prefix='pc!%s ' % pkg.split('.')[0], dir=W)      # spacja i "!" w nazwie folderu
    if pkg.endswith('.zip'): zipfile.ZipFile(PKG + '/' + pkg).extractall(d)
    else: shutil.copytree(PKG + '/' + pkg, d, dirs_exist_ok=True)
    os.makedirs(d + '/phone/parts'); os.makedirs(d + '/platform-tools')
    for f in ('fastboot', 'fastboot.exe'):
        if os.path.exists(W + '/' + f): shutil.copy(W + '/' + f, d + '/platform-tools/' + f)
    open(d + '/phone/vars', 'w').write(''.join('%s: %s\n' % kv for kv in phone(**kw).items()))
    open(d + '/phone/fail', 'w').write(''.join(f + '\n' for f in fail))
    open(d + '/phone/log', 'w').close()
    if shell == 'bat':
        assert open(d + '/flash_all.bat', 'rb').read().isascii() and b'\n' not in open(d + '/flash_all.bat', 'rb').read().replace(b'\r\n', b'')
        rc, text = talk(RUN[shell], answers, cwd=d, env=WENV)
    else:
        rc, text = talk(RUN[shell] + [d + '/flash_all.sh'], answers, cwd='/', env={'PATH': '/usr/bin:/bin'})
    res = lambda: None
    res.rc = rc; res.text = text
    res.log = [l.replace('\\', '/').replace('"', '') for l in open(d + '/phone/log').read().splitlines()]
    res.flash = [m.group(1) for l in res.log for m in [re.search(r'(?:^|\s)flash (\S+)', l)] if m]
    res.rest = [l for l in res.log if ' flash ' not in ' ' + l]
    res.good = True
    for l in res.log:
        m = re.search(r'flash (\S+) (.+)$', l)
        if m and m.group(1) not in fail:
            part = '%s/phone/parts/%s' % (d, m.group(1))
            res.good = res.good and os.path.exists(part) and open(part, 'rb').read() == open(d + '/' + m.group(2), 'rb').read()
    shutil.rmtree(d)
    return res


def slots(names, *order): return ['%s_%s' % (n, s) for s in order for n in names]
def tail(r): return r.text.strip().split('\n')[-1][:150] if r.text.strip() else '-'


for sh in RUN:
    def go(pkg='hybrid.zip', **kw): return flash(sh, pkg, **kw)
    L = ['system_a', 'vendor_a']
    r = go()
    ordered = [x for x in REST]
    check(sh + ': hybrid, aktywny a', r.rc == 0 and r.good and r.flash == slots(ordered, 'b', 'a') + ['super'] + L and
          r.rest == ['reboot fastboot', '--set-active=a', 'reboot'], tail(r))
    r = go(slot='b', answers=('t',))
    check(sh + ': hybrid, aktywny b, czyszczenie danych', r.rc == 0 and r.good and r.flash == slots(ordered, 'a', 'b') + ['super'] + L and
          r.rest == ['reboot fastboot', '-w', '--set-active=a', 'reboot'], tail(r))
    r = go('super')
    check(sh + ': super flasher', r.rc == 0 and r.good and r.flash == slots(ordered, 'b', 'a') + ['super'] and
          [l for l in r.log if 'vbmeta' in l][0].startswith('--disable-verity --disable-verification flash vbmeta_b ') and
          r.log.index('reboot fastboot') < [i for i, l in enumerate(r.log) if l.startswith('flash super ')][0], tail(r))
    for what, kw, msg in (('brak modem_b', dict(drop=('modem_b',)), 'nie ma partycji modem'),
                          ('brak vm-bootsys w obu slotach', dict(drop=('vm-bootsys_a', 'vm-bootsys_b')), 'nie ma partycji vm-bootsys'),
                          ('za mala partycja', dict(small=('vm-bootsys',)), 'nie miesci sie'),
                          ('inny rozmiar super', dict(super_size=32 << 20), 'inny model'),
                          ('nieznany rozmiar super', dict(super_size=0), 'inny model'),
                          ('niedokonczone OTA', dict(ota='merging'), 'aktualizacja OTA'),
                          ('nieznany stan OTA', dict(ota=None), 'aktualizacja OTA'),
                          ('fastbootd', dict(userspace='yes'), 'jest w fastbootd'),
                          ('nieznany slot', dict(slot='?'), 'aktywnego slotu')):
        r = go(**kw)
        check('%s: %s - nic nie zapisano' % (sh, what), r.rc != 0 and not r.log and msg in r.text and 'Nic nie zapisano' in r.text, tail(r))
    r = go(sizes=False, answers=('nie', 'n'))
    check(sh + ': bootloader bez listy partycji, bez zgody', r.rc != 0 and not r.log and 'nie podaje rozmiarow partycji' in r.text, tail(r))
    r = go(sizes=False, answers=('TAK', 'n'))
    check(sh + ': bootloader bez listy partycji, za zgoda', r.rc == 0 and r.good and len(r.flash) == 13 and 'partycje: ok' not in r.text, tail(r))
    r = go(product='sun', answers=('nie', 'n'))
    check(sh + ': inna nazwa telefonu bez potwierdzenia', r.rc != 0 and not r.log and 'na pewno ten telefon' in r.text, tail(r))
    r = go(product='sun', answers=('TAK', 'n'))
    check(sh + ': inna nazwa telefonu, potwierdzona', r.rc == 0 and r.good and len(r.flash) == 13, tail(r))
    for f in ('0x%016x', '0X%X', '0x%08X'):
        r = go(fmt=f)
        r2 = go(fmt=f, small=('modem',))
        check('%s: zapis rozmiaru %s' % (sh, f % 65536), r.rc == 0 and len(r.flash) == 13 and r2.rc != 0 and not r2.log, tail(r2))
    r = go(single=('dsp',))
    check(sh + ': partycja bez slotow razem z aktywnym', r.rc == 0 and r.good and r.flash[:len(REST)] == slots(REST[1:], 'b') + ['dsp'], str(r.flash[:6]))
    r = go(fail=('boot_b',))
    check(sh + ': blad w slocie nieaktywnym', r.rc != 0 and not [x for x in r.flash if x.endswith('_a')] and 'super' not in r.flash and
          'Aktywny slot a i system bez zmian' in r.text and not r.rest, tail(r))
    r = go(fail=('modem_a',))
    check(sh + ': blad w slocie aktywnym', r.rc != 0 and 'super' not in r.flash and 'NIE restartuj telefonu' in r.text and not r.rest, tail(r))
    r = go(fail=('vendor_a',))
    check(sh + ': blad w fastbootd', r.rc != 0 and 'system NIE' in r.text and r.rest == ['reboot fastboot'], tail(r))
    r = go('chain.zip', answers=('n', 'n'))
    check(sh + ': lancuch startowy bez potwierdzenia', r.rc != 0 and not r.log and 'LANCUCH STARTOWY' in r.text and 'ARB 1' in r.text, tail(r))
    for pkg, every in (('chain.zip', 19 * 2 - 7), ('superchain', 14 * 2 + 1)):
        for slot, other in (('a', 'b'), ('b', 'a')):
            r = go(pkg, slot=slot, answers=('TAK', 'n'))
            i = r.log.index('--set-active=' + other) if '--set-active=' + other in r.log else -1
            seen = [x[-1] for x in r.flash if x[:-2] in CHAIN + REST]
            before = [x for l in r.log[:i] for x in re.findall(r'flash (\S+)', l)]
            check('%s: %s na zyczenie, aktywny %s' % (sh, pkg, slot), r.rc == 0 and r.good and len(r.flash) == every and
                  sorted(before) == sorted(slots(CHAIN + REST, other)) and seen == [other] * 14 + [slot] * 14 and
                  r.log.index('--set-active=' + slot, 0 if slot != other else i) < r.log.index('reboot fastboot'), '%d zapisow' % len(r.flash))
    r = go('chain.zip', answers=('TAK', 'n'), fail=('tz_a',))
    check(sh + ': lancuch, blad w slocie aktywnym - telefon wskazuje na kompletny slot', r.rc != 0 and r.rest == ['--set-active=b'], str(r.rest))
shutil.rmtree(W, ignore_errors=True)
print('PC (%s): razem %d | OK %d | FAIL %d' % (', '.join(RUN), len(results), sum(results), len(results) - sum(results)))
sys.exit(0 if results and all(results) else 1)
