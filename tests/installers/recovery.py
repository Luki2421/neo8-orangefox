#!/usr/bin/env python3
"""Skrypt recovery z gotowego hybrid ZIP-a uruchomiony na atrapie telefonu (partycje = zwykle pliki).
Uzycie: recovery.py FOLDER_Z_PACZKAMI (z Samples.kt). Powloki: mksh+toybox, ash+busybox, dash - te, ktore sa w systemie."""
import os, re, shutil, stat, subprocess, sys, tempfile, zipfile

PKG = sys.argv[1]
KB, MB = 1 << 10, 1 << 20
SUPER = 64 * MB
FILL = b'\xaa'
CHAIN = ['xbl', 'xbl_config', 'tz', 'hyp', 'abl', 'aop', 'devcfg', 'qupfw', 'multiimgqti']
SIGNED = CHAIN[:-1]
REST = ['dsp', 'vm-bootsys', 'modem', 'boot', 'vbmeta']
ARB_AT = 4096 + 36 + 24 + 8          # polozenie indeksu ARB w obrazach z Samples.kt
APPLETS = ['dd', 'stat', 'sha256sum', 'basename', 'readlink', 'cat', 'sync', 'grep', 'cut', 'date', 'rm', 'printf', 'head',
           'sed', 'tr', 'od', 'ls', 'test', '[', 'true', 'false']
box = shutil.which('busybox'); toy = shutil.which('toybox'); mksh = shutil.which('mksh'); dash = shutil.which('dash')
SHELLS = {}
if mksh and toy and box: SHELLS['mksh+toybox'] = ([mksh], toy)
if box: SHELLS['ash+busybox'] = ([box, 'sh'], box)
if dash: SHELLS['dash+gnu'] = ([dash], None)
results = []


def check(name, ok, info=''):
    results.append(ok)
    print(('OK   ' if ok else 'FAIL ') + name + (' | ' + info if info else ''))


def image(name):
    for g in ('CRITICAL', 'EXTRA', 'MODEM', 'BOOTLOADER', 'SYSTEM'):
        p = '%s/base/%s/%s.img' % (PKG, g, name)
        if os.path.exists(p): return open(p, 'rb').read()
    raise KeyError(name)


class Phone:
    """[arb]: indeks w obrazach lancucha startowego telefonu (None = nieczytelny); [other]: inna wersja firmware niz w bazie;
    [slot]: aktywny; [single]: partycje bez slotow."""
    def __init__(self, arb=1, other=False, slot='a', single=(), drop=(), props=None, super_size=SUPER, small=(), bad=None, broken=None,
                 bootctl='ok', cmdline='', zipfix=None):
        self.__dict__.update(locals())
        self.props = {'ro.boot.slot_suffix': '_' + slot, 'ro.boot.prjname': '25602', 'ro.board.platform': 'canoe',
                      'ro.product.device': 'RE6402L1'} if props is None else props

    def parts(self):
        out = {}
        for n in CHAIN + REST + ['recovery', 'oplusreserve1']:
            size = 4 * MB if n == 'modem' else 64 * KB
            if n in self.small: size = 4 * KB
            old = FILL * size
            if n in CHAIN and n != 'multiimgqti':
                img = bytearray(image(n))
                img[ARB_AT:ARB_AT + 4] = b'\xff' * 4 if self.arb is None else self.arb.to_bytes(4, 'little')
                if self.other: img[9000:9004] = b'INNY'
                old = (bytes(img) + FILL * size)[:size]
            elif n == 'multiimgqti':
                old = (image(n) + FILL * size)[:size]
            for s in ([''] if n in self.single or n == 'oplusreserve1' else ['_a', '_b']):
                if n + s not in self.drop: out[n + s] = old
        out['super'] = None
        return out


def install(pkg, shell, ph):
    T = tempfile.mkdtemp(prefix='franken-rec-'); os.chmod(T, 0o755)
    bd, stub, app = [T + '/' + d for d in ('bd', 'stub', 'app')]
    for d in (bd, stub, app, T + '/mapper', T + '/metadata/ota/snapshots', T + '/sys', T + '/proc'): os.makedirs(d)
    open(T + '/metadata/ota/state', 'w').write('merging')
    zp = T + '/hybrid.zip'; shutil.copy(PKG + '/' + pkg, zp)
    if ph.zipfix: ph.zipfix(zp)
    before = ph.parts()
    for n, d in before.items():
        with open(bd + '/' + n, 'wb') as f:
            if d is None: f.write(FILL * MB); f.truncate(ph.super_size)
            else: f.write(d)
        os.makedirs(T + '/sys/' + n)
        open(T + '/sys/%s/size' % n, 'w').write('%d\n' % (os.path.getsize(bd + '/' + n) // 512))
        open(T + '/sys/%s/ro' % n, 'w').write('0\n')
    if ph.broken:   # blad zapisu: katalog zamiast urzadzenia
        os.remove(bd + '/' + ph.broken); os.makedirs(bd + '/' + ph.broken)
    script = zipfile.ZipFile(PKG + '/' + pkg).read('META-INF/com/google/android/update-binary').decode()
    assert script.isascii(), 'skrypt recovery ma znaki spoza ASCII'
    for a, b in [('/tmp/', T + '/'), ('/dev/block/bootdevice/by-name', bd), ('/dev/block/by-name', bd), ('/dev/block/mapper', T + '/mapper'),
                 ('/proc/mounts', T + '/proc/mounts'), ('/proc/sys/vm/drop_caches', T + '/proc/drop_caches'),
                 ('/proc/bootconfig', T + '/proc/bootconfig'), ('/proc/cmdline', T + '/proc/cmdline'),
                 ('/proc/oplusVersion/prjName', T + '/proc/prjName'), ('/sys/class/block', T + '/sys'),
                 ('/metadata', T + '/metadata')]:
        script = script.replace(a, b)
    left = [m for m in re.findall(r'(?<![\w.$}])/(?:dev|sys|proc|metadata|data|mnt|tmp)[\w/.-]*', script)
            if not m.startswith(T) and m not in ('/dev/zero', '/dev/null', '/proc/self/fd/', '/system', '/system_root', '/system_ext')]
    assert not left, 'niepodmienione sciezki: %s' % sorted(set(left))
    open(T + '/proc/mounts', 'w').close(); open(T + '/proc/cmdline', 'w').write(ph.cmdline)
    open(T + '/update-binary', 'w').write(script)
    open(T + '/props', 'w').write(''.join('%s=%s\n' % kv for kv in ph.props.items()))
    slotno = {'a': 0, 'b': 1}[ph.slot]
    stubs = {
        'blockdev': '[ "$1" = --getsz ] || exit 0; [ -f "$2" ] || exit 1; s=$(stat -c %s "$2"); echo $((s/512))',
        'getprop': 'sed -n "s/^$1=//p" %s/props' % T,
        'dmctl': 'exit 0', 'dmsetup': 'exit 0', 'mount': 'exit 1', 'umount': 'exit 0',
        'bootctl': {'ok': 'echo "$@" >> %s/bootctl.log; [ "$1" = get-current-slot ] && echo %d; exit 0' % (T, slotno),
                    'dead': 'exit 1'}.get(ph.bootctl)}
    if ph.bad:      # ciche uszkodzenie: dd zglasza sukces, w partycji jest inny bajt
        real = box + ' dd' if box else '/usr/bin/dd'
        stubs['dd'] = '%s "$@"; r=$?; case "$*" in *of=%s/%s\\ *) printf X | %s of=%s/%s bs=1 seek=100 conv=notrunc 2>/dev/null ;; esac; exit $r' % (
            real, bd, ph.bad, real, bd, ph.bad)
    for n, body in stubs.items():
        if body is None: continue
        open(stub + '/' + n, 'w').write('#!/bin/sh\n' + body + '\n'); os.chmod(stub + '/' + n, 0o755)
    argv, applets = SHELLS[shell]
    path = stub + ':/usr/bin:/bin'
    if applets:
        for c in APPLETS:
            # toybox z Ubuntu nie ma tych polecen (w Androidzie sa)
            use = box if applets == toy and c in ('dd', 'grep', 'tr', 'false') else applets
            if not os.path.exists(stub + '/' + c): os.symlink(use, app + '/' + c)
        path = stub + ':' + app
    open(T + '/out', 'w').close()
    # nigdy jako root: skrypt ma dostep tylko do folderu testu
    user = []
    if os.geteuid() == 0:
        user = [shutil.which('setpriv'), '--reuid=65534', '--regid=65534', '--clear-groups', '--']
        for root, dirs, files in os.walk(T):
            for x in [root] + [root + '/' + f for f in dirs + files]: os.lchown(x, 65534, 65534)
    r = subprocess.run(user + argv + ['-c', 'f=$1; shift; "$@" 5>>"$f"', '_', T + '/out'] + argv + [T + '/update-binary', '3', '5', zp],
                       env={'PATH': path, 'HOME': T}, capture_output=True, text=True, timeout=300)
    res = lambda: None
    res.rc = r.returncode; res.err = r.stderr
    res.out = [l[9:] for l in open(T + '/out').read().splitlines() if l.startswith('ui_print ')]
    res.text = '\n'.join(res.out)
    res.log = open(T + '/hybrid.log').read()
    res.bootctl = [l for l in (open(T + '/bootctl.log').read().splitlines() if os.path.exists(T + '/bootctl.log') else []) if l.startswith('set-')]
    res.order = [l.strip() for l in res.out if re.fullmatch(r'  [\w-]+', l) and l.strip() in before]
    res.ota = os.path.exists(T + '/metadata/ota/state')
    z = zipfile.ZipFile(PKG + '/' + pkg)
    files = {os.path.basename(i)[:-4]: i for i in z.namelist() if i.endswith('.img')}

    def state(n):
        p = bd + '/' + n
        if os.path.isdir(p): return 'blad'
        d = open(p, 'rb').read(); b = re.sub('_[ab]$', '', n)
        if d == before[n]: 
            return 'stare'
        want = z.read(files[b]) if b in files else None
        return 'nowe' if want is not None and d[:len(want)] == want and d[len(want):] == before[n][len(want):] else 'ZLE'
    res.parts = {n: state(n) for n in before if n != 'super'}
    s = open(bd + '/super', 'rb').read(); meta = z.read('SUPER/super_meta.img')
    good = s[:len(meta)] == meta
    for l in z.read('SUPER/super_layout.txt').decode().split('\n'):
        if l.strip():
            n, off, size = l.split(); off, size = int(off), int(size)
            good = good and s[off:off + size] == z.read('SYSTEM/%s.img' % n[:-2]) and not any(s[off + size:(off + size + 4095) // 4096 * 4096])
    res.super = 'nowe' if good else 'stare' if s[:MB] == FILL * MB and not any(s[MB:]) else 'ZLE'
    shutil.rmtree(T)
    return res


def names(l, s): return ['%s_%s' % (n, s) for n in l]
def all_are(r, l, what): return all(r.parts[n] == what for n in l)
def untouched(r): return set(r.parts.values()) <= {'stare', 'blad'} and r.super == 'stare' and not r.bootctl and r.ota
def last(r): return next((l for l in r.out if l.startswith('! ')), r.out[-1] if r.out else r.err[-200:])


def repack(p):
    d = {i.filename: zipfile.ZipFile(p).read(i.filename) for i in zipfile.ZipFile(p).infolist()}
    with zipfile.ZipFile(p, 'w', zipfile.ZIP_DEFLATED) as z:
        for k, v in d.items(): z.writestr(k, v)


def damage(p):
    i = zipfile.ZipFile(p).getinfo('SYSTEM/system.img')
    with open(p, 'r+b') as f:
        f.seek(i.header_offset + 30 + len(i.filename) + 100); f.write(b'\x00\x01\x02\x03')


NOPROP = {'ro.boot.slot_suffix': '_a'}
for sh in SHELLS:
    def go(pkg, **kw): return install(pkg, sh, Phone(**kw))
    for slot, other in (('a', 'b'), ('b', 'a')):
        r = go('hybrid.zip', slot=slot)
        n = len(REST)
        check('%s: miks bez lancucha, aktywny %s' % (sh, slot), r.rc == 0 and all_are(r, names(REST, 'a') + names(REST, 'b'), 'nowe') and
              all_are(r, names(CHAIN + ['recovery'], 'a') + names(CHAIN + ['recovery'], 'b'), 'stare') and r.super == 'nowe' and not r.ota and
              [x[-1] for x in r.order[:2 * n]] == [other] * n + [slot] * n and r.bootctl == ['set-active-boot-slot 0'] and
              'taki sam jak w bazie: %d ' % len(CHAIN) in r.text and not r.err, last(r) + ' ' + r.err[:200])
    r = go('hybrid.zip', arb=2, other=True)
    check(sh + ': inny lancuch startowy w telefonie - informacja, miks wgrany', r.rc == 0 and 'INNY niz w bazie: abl aop devcfg hyp qupfw tz xbl xbl_config (zgodne: 1)' in r.text and
          r.super == 'nowe' and all_are(r, names(CHAIN, 'a') + names(CHAIN, 'b'), 'stare'), last(r))
    r = go('hybrid.zip', single=('dsp',))
    check(sh + ': partycja bez slotow razem z aktywnym', r.rc == 0 and r.parts['dsp'] == 'nowe' and r.order.index('dsp') >= len(REST) - 1, str(r.order[:9]))
    r = go('hybrid.zip', drop=('modem_b',))
    check(sh + ': brak modem_b', r.rc == 1 and 'telefon nie ma partycji modem_b' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', small=('vm-bootsys',))
    check(sh + ': za mala partycja', r.rc == 1 and 'vm-bootsys_a za mala' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', super_size=32 * MB)
    check(sh + ': inny rozmiar super', r.rc == 1 and 'inny model' in r.text and untouched(r), last(r))
    for what, props in (('projekt', {'ro.boot.prjname': '23893'}), ('kod', {'ro.product.device': 'OP611FL1'}), ('platforma', {'ro.board.platform': 'sun'})):
        r = go('hybrid.zip', props={**NOPROP, **props})
        check('%s: inny telefon (%s)' % (sh, what), r.rc == 1 and ('inny telefon' in r.text or 'inna platforma' in r.text) and untouched(r), last(r))
    r = go('hybrid.zip', props={**NOPROP, 'ro.boot.prjname': '25602', 'ro.product.device': 'OP611FL1'})
    check(sh + ': recovery z obca nazwa, zgodny projekt', r.rc == 0 and '- Telefon / phone: RMX8899 (25602)' in r.text, last(r))
    r = go('hybrid.zip', props={**NOPROP, 'ro.boot.prjname': '25673', 'ro.product.vendor.device': 'RE6402L1'})
    check(sh + ': inny numer projektu, zgodny kod telefonu', r.rc == 0 and '- Telefon / phone: RMX8899' in r.text, last(r))
    r = go('other.zip')
    check(sh + ': ZIP dla innego telefonu', r.rc == 1 and 'inny telefon (RE6402L1)' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', props=NOPROP)
    check(sh + ': telefon bez nazwy - ostrzezenie', r.rc == 0 and 'recovery nie podaje modelu' in r.text, last(r))
    r = go('nameless.zip')
    check(sh + ': ZIP bez nazwy telefonu', r.rc == 0 and 'recovery nie podaje modelu' in r.text, last(r))
    r = go('hybrid.zip', props={}, slot='b', cmdline='quiet androidboot.prjname=25602 androidboot.slot_suffix=_b x=1')
    check(sh + ': slot i projekt z cmdline', r.rc == 0 and 'active slot: b' in r.text and '(25602)' in r.text, last(r))
    r = go('hybrid.zip', props={}, bootctl='dead')
    check(sh + ': nieznany aktywny slot', r.rc == 1 and 'nie znam aktywnego slotu' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', zipfix=repack)
    check(sh + ': przepakowany ZIP', r.rc == 1 and 'przepakowany' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', zipfix=damage)
    check(sh + ': uszkodzony ZIP', r.rc == 1 and 'SHA-256 niezgodne' in r.text and untouched(r), last(r))
    r = go('hybrid.zip', broken='modem_b')
    check(sh + ': blad zapisu w slocie nieaktywnym', r.rc == 1 and 'Aktywny slot a i system bez zmian' in r.text and
          all_are(r, names(CHAIN + REST, 'a'), 'stare') and r.super == 'stare' and r.ota and not r.bootctl, last(r))
    if sh != 'ash+busybox':     # busybox sh ma wbudowane dd, atrapa nie dziala
        r = go('hybrid.zip', bad='boot_b')
        check(sh + ': ciche uszkodzenie w slocie nieaktywnym', r.rc == 1 and 'boot_b: odczyt po zapisie inny' in r.text and
              'Aktywny slot a i system bez zmian' in r.text and all_are(r, names(CHAIN + REST, 'a'), 'stare') and r.super == 'stare' and not r.bootctl, last(r))
        r = go('hybrid.zip', bad='boot_a')
        check(sh + ': ciche uszkodzenie w slocie aktywnym', r.rc == 1 and 'boot_a: odczyt po zapisie inny' in r.text and
              'NIE uruchamiaj ponownie' in r.text and all_are(r, names(REST, 'b'), 'nowe') and r.super == 'stare' and not r.bootctl, last(r))
        r = go('hybrid.zip', bad='super')
        check(sh + ': ciche uszkodzenie super', r.rc == 1 and 'odczyt po zapisie inny' in r.text and 'system w super NIE' in r.text and not r.bootctl, last(r))
        r = go('chain.zip', bad='tz_a', other=True)
        check(sh + ': lancuch, blad w slocie aktywnym - telefon wskazuje na sprawdzony slot', r.rc == 1 and r.bootctl == ['set-active-boot-slot 1'] and
              all_are(r, names(SIGNED + REST, 'b'), 'nowe') and r.super == 'stare', str(r.bootctl))
    for slot, seq in (('a', '1 0'), ('b', '0 0')):
        r = go('chain.zip', slot=slot, other=True)
        check('%s: lancuch na zyczenie, ARB zgodny, aktywny %s' % (sh, slot), r.rc == 0 and 'ARB bez zmian: 1' in r.text and r.super == 'nowe' and not r.err and
              all_are(r, names(SIGNED + REST, 'a') + names(SIGNED + REST, 'b'), 'nowe') and r.bootctl == ['set-active-boot-slot ' + x for x in seq.split()], last(r) + r.err[:200])
    r = go('chain.zip', arb=0)
    check(sh + ': lancuch podnosi ARB', r.rc == 0 and 'ARB telefonu wzrosnie na stale (0 -> 1)' in r.text and r.log.count('telefon 0, ZIP 1') == 8, last(r))
    r = go('chain.zip', arb=2)
    check(sh + ': ARB telefonu wyzszy niz w ZIP-ie', r.rc == 1 and 'ARB w ZIP-ie 1, w telefonie 2' in r.text and untouched(r), last(r))
    r = go('chain.zip', arb=None)
    check(sh + ': ARB telefonu nieczytelny', r.rc == 1 and 'nie odczytano ARB' in r.text and untouched(r), last(r))
    r = go('chain.zip', bootctl='dead')
    check(sh + ': lancuch bez dzialajacego bootctl', r.rc == 1 and 'bootctl w recovery nie dziala' in r.text and untouched(r), last(r))
print('Recovery: razem %d | OK %d | FAIL %d' % (len(results), sum(results), len(results) - sum(results)))
sys.exit(0 if results and all(results) else 1)
