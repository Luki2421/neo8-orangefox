#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Repack the kernel partitions of an AOSP-based ROM (here: DerpFest v17, OnePlus 15R
"macan" build mixed onto a realme Neo8 RMX8899) with a LineageOS
android_kernel_oneplus_sm8850 Kleaf build (//vendor/oneplus/sm8850:canoe_perf_dist).

  --base DIR   your CURRENT images: boot.img vendor_boot.img vendor_dlkm.img
               system_dlkm.img (+ optional dtbo.img, only used for its AVB footer)
  --dist DIR   Kleaf dist directory (Image, *.ko, *.dtb / dtb.img, dtbo.img, lists)
  --out DIR    boot.img vendor_boot.img dtbo.img vendor_dlkm.img system_dlkm.img
               report.md SHA256SUMS

What changes and what does not:
  * boot.img / vendor_boot.img are rebuilt from YOUR headers: os_version,
    os_patch_level, cmdline, bootconfig and every ramdisk fragment are kept.
    Only the kernel, the DTB and the kernel modules are replaced, plus the
    kernel params from --cmdline-extra (added to the vendor_boot cmdline).
  * AVB hash footers are re-added with the same partition size, rollback index
    and properties (boot security_patch must not go backwards: KeyMint).
  * Every module location keeps the module NAMES it had before (when the new
    build has them) plus any missing dependencies. modules.dep/alias/softdep
    are regenerated with depmod using the path prefixes found in the old
    modules.dep. modules.load* lists keep their order, minus modules that the
    new build does not have (all of that is listed in report.md).
"""
import argparse
import collections
import gzip
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile

SPARSE_MAGIC = 0xED26FF3A
EROFS_MAGIC = 0xE0F5E1E2
SIG_MARKER = b"~Module signature appended~\n"
LZ4_LEGACY_MAGIC = b"\x02\x21\x4c\x18"
TESTKEY_SHA1 = {  # public key sha1 of external/avb/test/data/testkey_rsa*.pem
    "SHA256_RSA4096": "2597c218aae470a130f61162feaae70afd97f011",
}
FALLBACK_FC = {  # system/sepolicy/private/file_contexts (lineage-24.0)
    "vendor_dlkm": "/vendor_dlkm(/.*)?  u:object_r:vendor_file:s0\n"
                   "/vendor_dlkm/etc(/.*)?  u:object_r:vendor_configs_file:s0\n",
    "system_dlkm": "/system_dlkm(/.*)?  u:object_r:system_dlkm_file:s0\n",
}
LIST_FILES = ("modules.load", "modules.load.recovery", "modules.load.charger",
              "modules.blocklist")
GENERATED = ("modules.dep", "modules.alias", "modules.softdep")

REPORT = []


def log(msg):
    print(msg, flush=True)


def note(msg):
    log("  " + msg)
    REPORT.append(msg)


def write_report(out):
    with open(os.path.join(out, "report.md"), "w") as r:
        r.write("# Repack report\n\n" + "\n".join(f"- {m}" for m in REPORT) + "\n")


def sh(cmd, sudo=False, **kw):
    cmd = [str(c) for c in cmd]
    if sudo and os.geteuid() != 0:
        cmd = ["sudo"] + cmd
    log("+ " + " ".join(cmd))
    return subprocess.run(cmd, check=True, **kw)


def capture(cmd, **kw):
    return subprocess.run([str(c) for c in cmd], check=True,
                          capture_output=True, **kw).stdout


# --------------------------------------------------------------------------- images

def unsparse(path, work):
    with open(path, "rb") as f:
        magic = struct.unpack("<I", f.read(4))[0]
    if magic != SPARSE_MAGIC:
        return path
    raw = os.path.join(work, os.path.basename(path) + ".raw")
    sh(["simg2img", path, raw])
    return raw


def fs_type(img):
    with open(img, "rb") as f:
        f.seek(1024)
        sb = f.read(64)
    if struct.unpack_from("<I", sb, 0)[0] == EROFS_MAGIC:
        return "erofs"
    if struct.unpack_from("<H", sb, 0x38)[0] == 0xEF53:
        return "ext4"
    raise SystemExit(f"{img}: unknown filesystem (not erofs/ext4)")


def avb_info(avbtool, img):
    r = subprocess.run([sys.executable, avbtool, "info_image", "--image", img],
                       capture_output=True, text=True)
    if r.returncode != 0 or "Footer version" not in r.stdout:
        return None
    t = r.stdout

    def grab(pattern, cast=str, default=None):
        m = re.search(pattern, t, re.M)
        return cast(m.group(1)) if m else default

    return {
        "partition_size": grab(r"^Image size:\s+(\d+) bytes", int),
        "algorithm": grab(r"^Algorithm:\s+(\S+)", str, "NONE"),
        "pubkey_sha1": grab(r"^Public key \(sha1\):\s+(\S+)"),
        "rollback_index": grab(r"^Rollback Index:\s+(\d+)", int, 0),
        "rollback_index_location": grab(r"^Rollback Index Location:\s+(\d+)", int, 0),
        "partition_name": grab(r"Partition Name:\s+(\S+)"),
        "hash_algorithm": grab(r"Hash Algorithm:\s+(\S+)", str, "sha256"),
        "props": re.findall(r"Prop: (\S+) -> '(.*)'", t),
    }


def avb_reapply(args, info, img, name):
    if not info:
        note(f"{name}: base image has no AVB footer, new image left without one")
        return
    if os.path.getsize(img) > info["partition_size"]:
        raise SystemExit(f"{name}: new image ({os.path.getsize(img)} B) is bigger "
                         f"than the partition ({info['partition_size']} B)")
    cmd = [sys.executable, args.avbtool, "add_hash_footer", "--image", img,
           "--partition_size", info["partition_size"],
           "--partition_name", info["partition_name"] or name,
           "--hash_algorithm", info["hash_algorithm"],
           "--rollback_index", info["rollback_index"]]
    if info["rollback_index_location"]:
        cmd += ["--rollback_index_location", info["rollback_index_location"]]
    alg = info["algorithm"]
    if alg != "NONE":
        key = os.path.join(args.avb_keys, "testkey_rsa%s.pem" % alg.split("RSA")[-1])
        cmd += ["--algorithm", alg, "--key", key]
        if info["pubkey_sha1"] != TESTKEY_SHA1.get(alg):
            note(f"{name}: base was signed with a non-test key ({info['pubkey_sha1']}); "
                 f"re-signed with the AOSP test key -> vbmeta verification must be disabled")
    for k, v in info["props"]:
        cmd += ["--prop", f"{k}:{v}"]
    sh(cmd)
    note(f"{name}: AVB footer re-added (size {info['partition_size']}, rollback "
         f"{info['rollback_index']}, {len(info['props'])} props, {alg})")


def unpack_args(args, img, outdir):
    raw = capture([sys.executable, os.path.join(args.mkbootimg_dir, "unpack_bootimg.py"),
                   "--boot_img", img, "--out", outdir, "--format=mkbootimg", "-0"])
    parts = raw.split(b"\0")
    if parts and parts[-1] == b"":
        parts = parts[:-1]  # trailing terminator; empty values (--board "") stay
    return [a.decode() for a in parts]


def replace_arg(argv, flag, value):
    i = argv.index(flag)
    argv[i + 1] = value


# --------------------------------------------------------------------------- cpio

def cpio_parse(data):
    """newc cpio (possibly several concatenated archives) -> ordered entries."""
    entries = collections.OrderedDict()
    off, n = 0, len(data)
    while off + 110 <= n:
        magic = data[off:off + 6]
        if magic not in (b"070701", b"070702"):
            if data[off] == 0:
                off += 1
                continue
            raise SystemExit(f"cpio: bad magic at offset {off}")
        f = [int(data[off + 6 + i * 8: off + 14 + i * 8], 16) for i in range(13)]
        ino, mode, uid, gid, nlink, mtime, size, dmaj, dmin, rmaj, rmin, nsz, _ = f
        name = data[off + 110: off + 110 + nsz - 1].decode()
        off = (off + 110 + nsz + 3) & ~3
        body = data[off: off + size]
        off = (off + size + 3) & ~3
        if name == "TRAILER!!!":
            continue
        entries[name] = dict(ino=(ino, dmaj, dmin), mode=mode, uid=uid, gid=gid,
                             nlink=nlink, mtime=mtime, rmaj=rmaj, rmin=rmin, data=body)
    # resolve hard links: give every link its data, store as separate files
    by_ino = collections.defaultdict(list)
    for name, e in entries.items():
        if (e["mode"] & 0o170000) == 0o100000 and e["nlink"] > 1:
            by_ino[e["ino"]].append(e)
    for group in by_ino.values():
        data = next((e["data"] for e in group if e["data"]), b"")
        for e in group:
            e["data"], e["nlink"] = data, 1
    return entries


def cpio_write(entries):
    out = bytearray()

    def rec(ino, name, e, data):
        nb = name.encode() + b"\0"
        hdr = "070701" + "".join("%08x" % v for v in (
            ino, e["mode"], e["uid"], e["gid"], e["nlink"], e["mtime"], len(data),
            0, 0, e["rmaj"], e["rmin"], len(nb), 0))
        out.extend(hdr.encode())
        out.extend(nb)
        out.extend(b"\0" * ((4 - (110 + len(nb)) % 4) % 4))
        out.extend(data)
        out.extend(b"\0" * ((4 - len(data) % 4) % 4))

    ino = 300000
    for name, e in entries.items():
        ino += 1
        rec(ino, name, e, e["data"])
    rec(0, "TRAILER!!!", dict(mode=0, uid=0, gid=0, nlink=1, mtime=0, rmaj=0, rmin=0), b"")
    out.extend(b"\0" * ((512 - len(out) % 512) % 512))
    return bytes(out)


def decompress(data):
    if data[:4] == LZ4_LEGACY_MAGIC:
        return "lz4", capture(["lz4", "-d", "-c"], input=data)
    if data[:2] == b"\x1f\x8b":
        return "gzip", gzip.decompress(data)
    if data[:6] in (b"070701", b"070702"):
        return "none", data
    raise SystemExit("ramdisk: unknown compression")


def compress(kind, data):
    if kind == "lz4":
        return capture(["lz4", "-l", "-12", "--favor-decSpeed", "-c"], input=data)
    if kind == "gzip":
        return gzip.compress(data, 9, mtime=0)
    return data


# --------------------------------------------------------------------------- modules

class ModDir:
    """One place that holds kernel modules (ramdisk lib/modules, vendor_dlkm, ...)."""

    def __init__(self, label, files):
        # files: relative name -> bytes (only modules.* lists and .ko basenames)
        self.label = label
        self.names = sorted(n for n in files if n.endswith(".ko"))
        self.lists = {n: files[n].decode() for n in files
                      if n.startswith("modules.") and not n.endswith(".bin")}
        self.dep_prefix = self._prefixes()

    def _prefixes(self):
        """basename -> directory as written in the old modules.dep."""
        pref = {}
        for line in self.lists.get("modules.dep", "").splitlines():
            for path in line.replace(":", " ").split():
                pref.setdefault(os.path.basename(path), os.path.dirname(path))
        return pref

    def common_prefix(self, names, default):
        c = collections.Counter(self.dep_prefix[n] for n in names if n in self.dep_prefix)
        return c.most_common(1)[0][0] if c else default


def is_signed(path):
    with open(path, "rb") as f:
        f.seek(max(0, os.path.getsize(path) - len(SIG_MARKER)))
        return f.read() == SIG_MARKER


def full_dependencies(dist_mods, work):
    """depmod over every module of the new build -> name -> [deps in load order]."""
    stage = os.path.join(work, "depmod-all")
    shutil.rmtree(stage, ignore_errors=True)
    mdir = os.path.join(stage, "lib/modules/0.0/m")
    os.makedirs(mdir, exist_ok=True)
    for n, p in dist_mods.items():
        os.symlink(os.path.abspath(p), os.path.join(mdir, n))
    sh(["depmod", "-b", stage, "0.0"])
    deps = {}
    with open(os.path.join(stage, "lib/modules/0.0/modules.dep")) as f:
        for line in f:
            k, _, v = line.partition(":")
            deps[os.path.basename(k)] = [os.path.basename(x) for x in v.split()]
    return deps


def absolutize_dep(txt):
    """depmod writes paths relative to lib/modules/<ver>; Android wants '/' + path."""
    out = []
    for line in txt.splitlines():
        k, sep, v = line.partition(":")
        if not sep:
            out.append(line)
            continue
        out.append("/" + k.strip().lstrip("/") + ":"
                   + "".join(" /" + x.lstrip("/") for x in v.split()))
    return "\n".join(out) + "\n"


def depmod_lines(groups, work, tag):
    """groups: [(prefix like '/vendor/lib/modules', {name: path})] -> dep/alias/softdep text."""
    stage = os.path.join(work, "depmod-" + tag)
    shutil.rmtree(stage, ignore_errors=True)
    base = os.path.join(stage, "lib/modules/0.0")
    for prefix, mods in groups:
        d = os.path.join(base, prefix.strip("/"))
        os.makedirs(d, exist_ok=True)
        for n, p in mods.items():
            os.symlink(os.path.abspath(p), os.path.join(d, n))
    sh(["depmod", "-b", stage, "0.0"])
    res = {}
    for g in GENERATED:
        with open(os.path.join(base, g)) as f:
            txt = f.read()
        if g == "modules.dep":
            txt = absolutize_dep(txt)
        res[g] = txt
    return res


_MV_CACHE = {}


def modversions(path):
    """(exports {sym: crc}, imports {sym: crc}) of a .ko built with CONFIG_MODVERSIONS."""
    if path in _MV_CACHE:
        return _MV_CACHE[path]
    _MV_CACHE[path] = _modversions(path)
    return _MV_CACHE[path]


def _modversions(path):
    from elftools.elf.elffile import ELFFile
    exports, imports, weak = {}, {}, set()
    with open(path, "rb") as f:
        e = ELFFile(f)
        st = e.get_section_by_name(".symtab")
        cache = {}
        for sym in st.iter_symbols() if st else []:
            if sym.name.startswith("__crc_") and isinstance(sym["st_shndx"], int):
                sec = e.get_section(sym["st_shndx"])
                data = cache.setdefault(sec.name, sec.data())
                exports[sym.name[6:]] = struct.unpack_from("<I", data, sym["st_value"])[0]
            elif sym["st_shndx"] == "SHN_UNDEF" and sym["st_info"]["bind"] == "STB_WEAK":
                weak.add(sym.name)
        v = e.get_section_by_name("__versions")
        if v:
            d = v.data()  # struct modversion_info { unsigned long crc; char name[56]; }
            for off in range(0, len(d) - 63, 64):
                crc = struct.unpack_from("<Q", d, off)[0] & 0xFFFFFFFF
                imports[d[off + 8:off + 64].split(b"\0", 1)[0].decode()] = crc
    return exports, imports, weak


def image_exports(dist):
    """vmlinux exports with their CRCs, read from the Image itself (System.map gives
    the __ksymtab/__kcrctab tables; arm64 Image file offset 0 is _text)."""
    img, smap = os.path.join(dist, "Image"), os.path.join(dist, "System.map")
    if not (os.path.exists(img) and os.path.exists(smap)):
        return {}
    want = {"_text"} | {f"__{e}___{t}{g}" for e in ("start", "stop")
                        for t in ("ksymtab", "kcrctab") for g in ("", "_gpl")}
    addr = {}
    for line in open(smap):
        f = line.split()
        if len(f) >= 3 and f[2] in want:
            addr[f[2]] = int(f[0], 16)
    if len(addr) != len(want):
        return {}
    data = open(img, "rb").read()
    base = addr["_text"]
    res = {}
    for g in ("", "_gpl"):
        s0, s1 = addr[f"__start___ksymtab{g}"], addr[f"__stop___ksymtab{g}"]
        c0, c1 = addr[f"__start___kcrctab{g}"], addr[f"__stop___kcrctab{g}"]
        n = (s1 - s0) // 12  # struct kernel_symbol {int value, name, namespace offsets}
        if (c1 - c0) // 4 != n:
            raise SystemExit(f"Image: __ksymtab{g} has {n} entries, __kcrctab{g} {(c1 - c0) // 4}")
        for i in range(n):
            ea = s0 + 12 * i
            name_off = struct.unpack_from("<i", data, ea - base + 4)[0]
            na = ea + 4 + name_off - base
            name = data[na:data.index(b"\0", na)].decode()
            res[name] = (struct.unpack_from("<I", data, c0 - base + 4 * i)[0], "vmlinux")
    return res


def symvers(dist):
    """vmlinux exports {sym: (crc, owner)}: from the Image (+System.map) if possible,
    else from vmlinux.symvers / Module.symvers."""
    res = image_exports(dist)
    if res:
        return res
    for n in ("vmlinux.symvers", "Module.symvers"):
        p = os.path.join(dist, n)
        if os.path.exists(p):
            for line in open(p):
                f = line.split("\t")
                if len(f) >= 3:
                    res.setdefault(f[1], (int(f[0], 16), f[2]))
    return res


def crc_check(placed_paths, kernel_syms, stock_pool, stock_used, frozen):
    """Check every import of every placed module against its exporter.

    Returns (problems, swaps {module: reason}). A swap takes the stock module
    instead of the new build's one (or adds it if the new build lacks it):
      - a stock module needs a symbol that no placed module exports with its
        CRC, but a stock module does;
      - a new-build module imports from a module that is now stock and the
        CRC differs (its stock version is taken too).
    Modules in `frozen` (first-stage ramdisk) are never swapped."""
    exp, owners = {}, collections.defaultdict(set)
    for s, (c, o) in kernel_syms.items():
        exp[s] = (c, "vmlinux" if o == "vmlinux" else os.path.basename(o) + ".ko")
        if o == "vmlinux":
            owners[s].add("vmlinux")
    for n, p in placed_paths.items():
        for s, c in modversions(p)[0].items():
            exp[s] = (c, n)
            owners[s].add(n)
    stock_exp = collections.defaultdict(list)
    for n, p in stock_pool.items():
        for s, c in modversions(p)[0].items():
            stock_exp[s].append((c, n))
    problems, swaps, pre, stats = [], {}, [], collections.Counter()
    for s, who in sorted(owners.items()):
        if len(who) > 1 and who & stock_used:
            problems.append(f"{s} is exported twice: {', '.join(sorted(who))}")
    for n, p in sorted(placed_paths.items()):
        _, imports, weak = modversions(p)
        stock = n in stock_used
        for s, c in imports.items():
            e = exp.get(s)
            if not stock and e and e[1] == "vmlinux":
                stats["new-build imports from vmlinux, CRC ok" if e[0] == c else
                      "new-build imports from vmlinux, CRC differs"] += 1
            if e and e[0] == c:
                continue
            if stock:
                fix = [m for cc, m in stock_exp.get(s, []) if cc == c and m not in frozen
                       and (e is None or e[1] != "vmlinux")]
                if fix:
                    swaps.setdefault(fix[0], f"{n} needs {s} ({c:#010x})")
                    continue
            elif e and e[1] in stock_used and n in stock_pool and n not in frozen:
                swaps.setdefault(n, f"imports {s} from stock {e[1]}")
                continue
            if e is None and (s in weak or not kernel_syms):
                continue  # weak, or maybe a kernel symbol (no kernel CRCs)
            msg = f"{n}: {s} {c:#010x} " + (f"!= {e[0]:#010x} ({e[1]})" if e
                                            else "is exported by nothing")
            if stock or (e and e[1] in ("vmlinux",) + tuple(stock_used)):
                problems.append(msg)  # ours, or the check itself is off (new build vs its kernel)
            else:
                pre.append(msg)  # new build only: not caused by the stock modules
    return problems, swaps, pre, stats


def gki_symbol_lists(path):
    """Union of the ACK GKI symbol lists (gki/aarch64/symbols/* in android16-6.12,
    android/abi_gki_aarch64* before) = what the kernel treats as 'unprotected'
    (usable by unsigned modules)."""
    out = set()
    files = sorted(os.listdir(path)) if path and os.path.isdir(path) else []
    if any(f.startswith("abi_gki_aarch64") for f in files):
        files = [f for f in files if f.startswith("abi_gki_aarch64")]
    for fn in files:
        if not fn.endswith((".stg", ".xml", ".md")) and fn != "OWNERS" \
                and os.path.isfile(os.path.join(path, fn)):
            for l in open(os.path.join(path, fn), errors="replace"):
                l = l.strip()
                if l and not l.startswith(("[", "#")):
                    out.add(l)
    return out or None


def sig_report(image, placed_paths, kernel_syms, stock_used, replaced=(), lists=None):
    """GKI CONFIG_MODULE_SIG_PROTECT: an unsigned module only gets kernel (and
    signed-module) symbols that are on the GKI 'unprotected' list. Stock modules
    are unsigned, so list what they take that no unsigned new-build module takes
    (that list cannot be read back from the Image)."""
    with open(image, "rb") as f:
        protect = b"Protected symbol: %s" in f.read()
    unprotected = lists  # the GKI symbol list(s), if the dist / ACK checkout has them
    for fn in () if lists else ("abi_symbollist.raw", "abi_symbollist"):
        fp = os.path.join(os.path.dirname(image), fn)
        if os.path.exists(fp):
            unprotected = {l.strip() for l in open(fp)
                           if l.strip() and not l.lstrip().startswith(("[", "#"))}
            break
    signed = {n for n, p in placed_paths.items() if is_signed(p)}
    exp = {s: "vmlinux" for s, (c, o) in kernel_syms.items() if o == "vmlinux"}
    for n, p in placed_paths.items():
        for s in modversions(p)[0]:
            exp[s] = n
    used_by_unsigned = set()
    for n, p in placed_paths.items():
        if n not in signed and n not in stock_used:
            used_by_unsigned |= set(modversions(p)[1])
    for p in replaced:  # new-build versions of the stock-replaced modules (same kernel)
        if not is_signed(p):
            used_by_unsigned |= set(modversions(p)[1])
    risky = []
    for n in sorted(stock_used & set(placed_paths)):
        if n in signed:
            continue
        for s in sorted(modversions(placed_paths[n])[1]):
            o = exp.get(s)
            if o and (o == "vmlinux" or (o in signed and o not in stock_used)) \
                    and s not in used_by_unsigned and s != "module_layout":
                tag = "" if unprotected is None else \
                    (" [on list]" if s in unprotected else " [NOT on list]")
                risky.append(f"{n}: {s} ({o}){tag}")
    vm_used = {s for s in used_by_unsigned if exp.get(s) == "vmlinux"}
    cov = None if unprotected is None else (len(vm_used & unprotected), len(vm_used))
    return protect, signed, risky, unprotected, cov


def norm_mod(name):
    """'qcom-spmi-wled.ko' / 'qcom_spmi_wled' -> 'qcom_spmi_wled' (kernel module name)."""
    return os.path.basename(name).removesuffix(".ko").replace("-", "_")


def of_aliases(text):
    """modules.alias text -> {key: {module names}}.

    'of:' aliases are keyed by the compatible string; 'i2c:'/'spi:' device ids
    by 'id:<name>' (DT-created I2C/SPI clients also match on the compatible's
    part after the comma, e.g. awinic,aw210xx_led -> i2c:aw210xx_led)."""
    res = collections.defaultdict(set)
    for line in text.splitlines():
        p = line.split()
        if len(p) != 3 or p[0] != "alias":
            continue
        if p[1].startswith("of:"):
            m = re.match(r"of:N\*T\*C(.+?)(?:C\*)?$", p[1])
            if m:
                res[m.group(1)].add(norm_mod(p[2]))
        elif p[1].startswith(("i2c:", "spi:")):
            res["id:" + p[1].split(":", 1)[1]].add(norm_mod(p[2]))
    return res


def mods_for(alias_map, compat):
    return alias_map.get(compat, set()) | alias_map.get("id:" + compat.split(",", 1)[-1], set())


def enabled_compatibles(dtb_path):
    """compatible strings of nodes whose status is not disabled (dtc text parse)."""
    txt = capture(["dtc", "-q", "-I", "dtb", "-O", "dts", dtb_path], text=True)
    out, stack = set(), []
    for line in txt.splitlines():
        s = line.strip()
        if s.endswith("{"):
            stack.append({"compat": [], "status": "okay"})
        elif s.startswith("};") and stack:
            n = stack.pop()
            if n["status"] not in ("disabled", "fail"):
                out.update(n["compat"])
        elif stack and s.startswith("compatible = "):
            stack[-1]["compat"] = re.findall(r'"([^"]*)"', s)
        elif stack and s.startswith("status = "):
            m = re.search(r'"([^"]*)"', s)
            stack[-1]["status"] = m.group(1) if m else "okay"
    return out


# --------------------------------------------------------------------------- DT fixups

def fdt_split(data):
    """concatenated FDT blobs (dtb.img) -> ([blobs], trailing bytes)"""
    out, off = [], 0
    while off + 8 <= len(data) and data[off:off + 4] == b"\xd0\x0d\xfe\xed":
        size = struct.unpack(">I", data[off + 4:off + 8])[0]
        out.append(data[off:off + size])
        off += size
    return out, data[off:]


def fdt_node(path, node):
    return subprocess.run(["fdtget", "-l", path, node], capture_output=True).returncode == 0


def fdt_str(path, node, prop):
    r = subprocess.run(["fdtget", "-t", "s", path, node, prop], capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else None


def overlay_paths(ov, base, target):
    """Paths inside overlay `ov` that land on `target` (a path of the merged tree);
    fragment targets are resolved through __fixups__ and the base's __symbols__."""
    r = subprocess.run(["fdtget", "-l", ov, "/"], capture_output=True, text=True)
    frags = [n for n in r.stdout.split() if n.startswith("fragment@")]
    by_frag = {}
    r = subprocess.run(["fdtget", "-p", ov, "/__fixups__"], capture_output=True, text=True)
    for label in r.stdout.split() if r.returncode == 0 else []:
        for ref in (fdt_str(ov, "/__fixups__", label) or "").split():
            node, _, rest = ref.partition(":")
            if rest.startswith("target:"):
                by_frag[node.strip("/")] = label
    out = []
    for fr in frags:
        tp = fdt_str(ov, "/" + fr, "target-path")
        if tp is None and fr in by_frag:
            tp = fdt_str(base, "/__symbols__", by_frag[fr])
        if not tp:
            continue
        tp = tp.rstrip("/")
        if target != tp and not target.startswith(tp + "/"):
            continue
        cand = f"/{fr}/__overlay__{target[len(tp):]}"
        if fdt_node(ov, cand):
            out.append(cand)
    return out


# --------------------------------------------------------------------------- cmdline

VENDOR_CMDLINE_SIZE = 2048  # vendor_boot header field, NUL included


def read_cmdline_extra(path):
    """Kernel parameters, whitespace separated, '#' starts a comment. No quoting:
    a value cannot contain spaces."""
    toks = []
    with open(path, encoding="utf-8") as f:
        for raw in f:
            toks += raw.split("#", 1)[0].split()
    return toks


def merge_cmdline(cmdline, extra):
    """Add each param to the cmdline. A param whose key is already there replaces
    it in place (later duplicates of that key are dropped); a new key is appended."""
    toks = cmdline.split()
    changes = []
    for t in extra:
        key = t.split("=", 1)[0]
        idx = [i for i, x in enumerate(toks) if x.split("=", 1)[0] == key]
        if not idx:
            toks.append(t)
            changes.append(f"+{t}")
        elif [toks[i] for i in idx] != [t]:
            changes.append(f"{' '.join(toks[i] for i in idx)} -> {t}")
            toks[idx[0]] = t
            for i in reversed(idx[1:]):
                del toks[i]
    return " ".join(toks), changes


def apply_dt_fixups(args, work):
    """Copy the new build's DT files (dtb.img, *.dtb, dtbo.img, *.dtbo) to work/dt and
    set the properties listed in --dt-fixups (paths of the final merged tree) in the
    alor-family base DTBs and in the overlays. Returns that directory."""
    fixes = []
    for l in open(args.dt_fixups):
        f = l.split("#", 1)[0].split()
        if not f:
            continue
        if len(f) == 2 and f[1] == "!delete-node":
            fixes.append((f[0], "!delete-node", ""))
        elif len(f) == 3:
            fixes.append(tuple(f))
        else:
            raise SystemExit(f"dt fixups: bad line: {l.strip()}")

    def fdtput(path, node, prop, val):
        if prop == "!delete-node":
            sh(["fdtput", "-r", path, node])
        elif val == "bool":  # empty (boolean) property
            sh(["fdtput", path, node, prop])
        elif val.startswith("u32:"):
            sh(["fdtput", "-t", "u", path, node, prop] + val[4:].split(","))
        else:
            sh(["fdtput", "-t", "s", path, node, prop, val])

    def check(path, node, prop, val):
        if prop == "!delete-node":
            return not fdt_node(path, node)
        if val == "bool":
            r = subprocess.run(["fdtget", "-t", "x", path, node, prop], capture_output=True, text=True)
            return r.returncode == 0 and not r.stdout.strip()
        if val.startswith("u32:"):
            r = subprocess.run(["fdtget", "-t", "u", path, node, prop], capture_output=True, text=True)
            return r.returncode == 0 and r.stdout.split() == val[4:].split(",")
        return fdt_str(path, node, prop) == val
    out = os.path.join(work, "dt")
    shutil.rmtree(out, ignore_errors=True)
    os.makedirs(out)
    done = collections.defaultdict(list)
    names = sorted(os.listdir(args.dist))
    for fn in [n for n in names if n.endswith(".dtb") or n == "dtb.img"]:
        parts, tail = fdt_split(open(os.path.join(args.dist, fn), "rb").read())
        new = []
        for i, blob in enumerate(parts):
            tmp = os.path.join(out, f".{fn}.{i}")
            with open(tmp, "wb") as f:
                f.write(blob)
            if "alor" in (fdt_str(tmp, "/", "model") or "").lower():
                for node, prop, val in fixes:
                    if fdt_node(tmp, node):
                        fdtput(tmp, node, prop, val)
                        done[(node, prop, val)].append(f"{fn}#{i}")
            new.append(open(tmp, "rb").read())
            os.remove(tmp)
        with open(os.path.join(out, fn), "wb") as f:
            f.write(b"".join(new) + tail)
    base = os.path.join(out, "alor.dtb")

    def fix_overlay(path, tag):
        for node, prop, val in fixes:
            for p in overlay_paths(path, base, node):
                fdtput(path, p, prop, val)
                done[(node, prop, val)].append(tag)

    for fn in [n for n in names if n.endswith(".dtbo")]:
        shutil.copy(os.path.join(args.dist, fn), os.path.join(out, fn))
        fix_overlay(os.path.join(out, fn), fn)
    if "dtbo.img" in names:
        data = open(os.path.join(args.dist, "dtbo.img"), "rb").read()
        _, _, hsize, esize, count, eoff, page, _ = struct.unpack(">8I", data[:32])
        ents, blobs = [], []
        for i in range(count):
            e = list(struct.unpack(">8I", data[eoff + i * esize:eoff + i * esize + 32]))
            tmp = os.path.join(out, f".dtbo.{i}")
            with open(tmp, "wb") as f:
                f.write(data[e[1]:e[1] + e[0]])
            fix_overlay(tmp, f"dtbo.img#{i}")
            blobs.append(open(tmp, "rb").read())
            ents.append(e)
            if "25602" in (fdt_str(tmp, "/", "oplus,project-id") or "").split() \
                    or subprocess.run(["fdtget", "-t", "i", tmp, "/", "oplus,project-id"],
                                      capture_output=True, text=True).stdout.split().count("25602"):
                merged = os.path.join(out, ".u9-merged.dtb")
                sh(["fdtoverlay", "-i", base, "-o", merged, tmp])
                for node, prop, val in fixes:
                    if not check(merged, node, prop, val):
                        raise SystemExit(f"dt fixup: merged u9 tree does not have {node} "
                                         f"{prop} {val}")
                note("DT fixups verified in the merged u9 tree (alor.dtb + dtbo.img#%d)" % i)
                os.remove(merged)
            os.remove(tmp)
        img = bytearray(data[:eoff + count * esize])
        off = len(img)
        for i, b in enumerate(blobs):
            ents[i][0], ents[i][1] = len(b), off
            off += len(b)
            struct.pack_into(">8I", img, eoff + i * esize, *ents[i])
        struct.pack_into(">I", img, 4, off)  # total_size (without page padding)
        img += b"".join(blobs)
        img += b"\0" * (-len(img) % (page or 1))
        with open(os.path.join(out, "dtbo.img"), "wb") as f:
            f.write(bytes(img))
    for fx in fixes:
        if not done.get(fx):
            raise SystemExit(f"dt fixup: node not found in any alor DTB or overlay: {fx[0]}")
        note(f"DT fixup: {fx[0]} {fx[1]} {fx[2]} ({', '.join(done[fx])})")
    return out


def board_dt(args, work):
    """Merge the base alor DTB with the u9 (25602) entry of the new dtbo.img."""
    data = open(os.path.join(args.dt_src, "dtbo.img"), "rb").read()
    _, _, _, esize, count, eoff = struct.unpack(">IIIIII", data[:24])
    base = os.path.join(args.dt_src, "alor.dtb")
    for i in range(count):
        sz, off = struct.unpack(">II", data[eoff + i * esize: eoff + i * esize + 8])
        ov = os.path.join(work, f"dtbo-entry{i}.dtbo")
        with open(ov, "wb") as f:
            f.write(data[off:off + sz])
        pid = subprocess.run(["fdtget", "-t", "i", ov, "/", "oplus,project-id"],
                             capture_output=True, text=True).stdout.split()
        if "25602" in pid and os.path.exists(base):
            merged = os.path.join(work, "u9-merged.dtb")
            sh(["fdtoverlay", "-i", base, "-o", merged, ov])
            return merged
    return None


def driver_coverage(args, work, old_alias_texts, old_loaded, placed, all_new):
    """Compare which module drove each enabled u9 DT node before and after.

    Returns modules to add (renamed drivers), and notes lost drivers."""
    merged = board_dt(args, work)
    if not merged:
        note("driver check: skipped (no alor.dtb or no u9 entry in dtbo.img)")
        return set()
    compat = enabled_compatibles(merged)
    old = collections.defaultdict(set)
    for t in old_alias_texts:
        for c, mods in of_aliases(t).items():
            old[c] |= mods
    with open(os.path.join(work, "depmod-all/lib/modules/0.0/modules.alias")) as f:
        new = of_aliases(f.read())
    by_norm = {norm_mod(n): n for n in all_new}
    placed_n = {norm_mod(n) for n in placed}
    loaded_n = {norm_mod(n) for n in old_loaded}
    add, lost, ok = set(), [], 0
    for c in sorted(compat):
        was = {m for m in mods_for(old, c) if m in loaded_n}
        if not was:
            continue
        now = mods_for(new, c)
        if now & placed_n:
            ok += 1
        elif now:
            cand = sorted(by_norm[m] for m in now if m in by_norm)
            add.update(cand)
            note(f"driver check: {c} was {sorted(was)}, now provided by {cand} -> added")
        else:
            lost.append(f"{c} ({', '.join(sorted(was))})")
    note(f"driver check: {len(compat)} enabled compatibles in u9 DT; {ok} keep a loaded "
         f"driver; {len(add)} module(s) added; {len(lost)} lost: "
         + ("; ".join(lost) if lost else "none"))
    return add


def filtered_list(text, keep):
    out, dropped = [], []
    for line in text.splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            out.append(line)
        elif os.path.basename(s) in keep:
            out.append(line)
        else:
            dropped.append(os.path.basename(s))
    return "\n".join(out) + "\n", dropped


def prepare_module(args, src, work):
    """Strip debug info from unsigned modules (signed ones are left untouched)."""
    dst = os.path.join(work, "ko", os.path.basename(src))
    if os.path.exists(dst):
        return dst
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if args.strip and not is_signed(src):
        sh([args.strip, "--strip-debug", "-o", dst, src])
    else:
        shutil.copy2(src, dst)
    return dst


# --------------------------------------------------------------------------- filesystems

def read_labels(top):
    """relative path ('' = root) -> security.selinux of every node under top."""
    labels = {}
    for root, dirs, files in os.walk(top):
        for p in [root] + [os.path.join(root, x) for x in dirs + files]:
            rel = os.path.relpath(p, top)
            rel = "" if rel == "." else rel
            if rel in labels:
                continue
            try:
                v = os.getxattr(p, "security.selinux", follow_symlinks=False)
                labels[rel] = v.rstrip(b"\0").decode()
            except OSError:
                pass
    return labels


def fs_extract(args, img, dst, part):
    """Extract an erofs/ext4 image (run as root). Returns (fs type, labels)."""
    t = fs_type(img)
    os.makedirs(dst, exist_ok=True)
    labels = {}
    if args.extract == "mount":
        mnt = tempfile.mkdtemp(prefix="mnt-" + part)
        sh(["mount", "-o", "loop,ro", img, mnt])
        try:
            labels = read_labels(mnt)
            # content only; labels go back in through --file-contexts
            sh(["cp", "-dR", "--preserve=mode,ownership,timestamps", mnt + "/.", dst + "/"])
        finally:
            sh(["umount", mnt])
        if not labels:
            raise SystemExit(f"{part}: mounted, but no security.selinux labels readable")
    elif t == "erofs":
        sh(["fsck.erofs", f"--extract={dst}", "--preserve", "--overwrite", img])
    else:
        sh(["debugfs", "-R", f"rdump / {dst}", img])
    return t, labels


def fc_escape(path):
    return re.sub(r"([.^$*+?{}\[\]\\|()])", r"\\\1", path)


def fs_build(args, tr, out, part):
    if tr["type"] != "erofs":
        raise SystemExit(f"{part}: ext4 rebuild is not implemented (base was {tr['type']})")
    src, labels = tr["root"], tr["labels"]
    fc = os.path.join(os.path.dirname(os.path.abspath(out)), part + ".file_contexts")
    with open(fc, "w") as f:
        if labels:
            ko_label = next((v for k, v in labels.items() if k.endswith(".ko")), labels[""])
            mdir_rel = os.path.relpath(tr["mdir"], src)
            f.write(f"/{part}(/.*)?  {labels['']}\n")
            f.write(f"/{part}/{fc_escape(mdir_rel)}(/.*)?  {ko_label}\n")
            for root, dirs, files in os.walk(src):
                for p in [root] + [os.path.join(root, x) for x in dirs + files]:
                    rel = os.path.relpath(p, src)
                    rel = "" if rel == "." else rel
                    if rel in labels:
                        path = f"/{part}" + (f"/{rel}" if rel else "")
                        f.write(f"{fc_escape(path)}  {labels[rel]}\n")
            new_files = sum(1 for r, _, fs in os.walk(src) for x in fs
                            if os.path.relpath(os.path.join(r, x), src) not in labels)
            note(f"{part}: SELinux labels copied from the base image "
                 f"({len(labels)} paths; {new_files} new files get {ko_label})")
        else:
            f.write(FALLBACK_FC[part])
            note(f"{part}: no loop mount -> SELinux labels from AOSP file_contexts")
    # big pclusters (256 KiB) like the original OPLUS images use (big_pcluster):
    # ~16% smaller than the 4 KiB default, so a recovery dd still fits the partition
    sh(["mkfs.erofs", "--quiet", "-z", "lz4hc,9", "-C", "262144", "-T", "1230768000",
        f"--mount-point=/{part}",
        f"--file-contexts={fc}", out, src])
    sh(["fsck.erofs", out])


# --------------------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--dist", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--mkbootimg-dir", required=True)
    ap.add_argument("--avbtool", required=True)
    ap.add_argument("--avb-keys", required=True, help="dir with testkey_rsa*.pem")
    ap.add_argument("--extract", choices=["mount", "fsck"], default="mount")
    ap.add_argument("--strip", help="llvm-strip binary (strip unsigned modules)")
    ap.add_argument("--extra-vendor-modules", help="file: extra module names for vendor_dlkm")
    ap.add_argument("--mkdtboimg", help="mkdtboimg.py (only if dist has no dtbo.img)")
    ap.add_argument("--stock-modules", help="file: module names taken from your images")
    ap.add_argument("--gki-symbol-lists", help="dir with ACK android/abi_gki_aarch64* lists")
    ap.add_argument("--dt-fixups", help="file: '<merged-tree node path> <property> <string>'")
    ap.add_argument("--cmdline-extra", help="file: kernel params added to vendor_boot cmdline")
    ap.add_argument("--work")
    args = ap.parse_args()
    if os.geteuid() != 0:
        raise SystemExit("run as root (sudo -E): images are extracted with owners/labels")

    os.makedirs(args.out, exist_ok=True)
    work = args.work or tempfile.mkdtemp(prefix="neo8-repack-")
    os.makedirs(work, exist_ok=True)
    base = {n: os.path.join(args.base, n + ".img") for n in
            ("boot", "vendor_boot", "vendor_dlkm", "system_dlkm", "dtbo")}
    for n in ("boot", "vendor_boot", "vendor_dlkm", "system_dlkm"):
        if not os.path.exists(base[n]):
            raise SystemExit(f"missing base image: {base[n]}")
        base[n] = unsparse(base[n], work)

    # ---- new build
    dist_mods = {}
    for root, _, files in os.walk(args.dist):
        for fn in files:
            if fn.endswith(".ko"):
                dist_mods.setdefault(fn, os.path.join(root, fn))
    image = os.path.join(args.dist, "Image")
    if not os.path.exists(image):
        raise SystemExit("dist: no Image")
    log(f"dist: {len(dist_mods)} modules")
    others = sorted(f for f in os.listdir(args.dist) if not f.endswith(".ko"))
    note(f"dist: {len(dist_mods)} modules; other files: " + ", ".join(others[:60]))
    args.dt_src = apply_dt_fixups(args, work) if args.dt_fixups else args.dist

    # ---- old module locations
    log("== reading base images")
    vb_dir = os.path.join(work, "vendor_boot")
    vb_args = unpack_args(args, base["vendor_boot"], vb_dir)
    frag_paths = [vb_args[i + 1] for i, a in enumerate(vb_args)
                  if a in ("--vendor_ramdisk_fragment", "--vendor_ramdisk")]
    frags = []
    for p in frag_paths:
        with open(p, "rb") as f:
            kind, cpio = decompress(f.read())
        ents = cpio_parse(cpio)
        mdirs = sorted({os.path.dirname(n) for n in ents
                        if n.endswith(".ko") and "/modules" in "/" + n})
        frags.append(dict(path=p, kind=kind, entries=ents, mdirs=mdirs))
        log(f"  {os.path.basename(p)}: {kind}, {len(ents)} entries, module dirs {mdirs}")

    ramdisk_dirs = []
    for fr in frags:
        for d in fr["mdirs"]:
            files = {os.path.relpath(n, d): e["data"] for n, e in fr["entries"].items()
                     if os.path.dirname(n) == d}
            ramdisk_dirs.append((fr, d, ModDir(f"vendor_boot:{d}", files)))

    trees = {}
    for part in ("vendor_dlkm", "system_dlkm"):
        dst = os.path.join(work, part + ".tree")
        shutil.rmtree(dst, ignore_errors=True)
        t, labels = fs_extract(args, base[part], dst, part)
        kos = [os.path.join(r, f) for r, _, fs in os.walk(dst) for f in fs if f.endswith(".ko")]
        mdir = collections.Counter(os.path.dirname(k) for k in kos).most_common(1)[0][0]
        files = {f: open(os.path.join(mdir, f), "rb").read() for f in os.listdir(mdir)
                 if f.endswith(".ko") or f.startswith("modules.")}
        trees[part] = dict(type=t, root=dst, mdir=mdir, mods=ModDir(part, files),
                           labels=labels)
        log(f"  {part}: {t}, {len(trees[part]['mods'].names)} modules in "
            f"/{os.path.relpath(mdir, dst)}, {len(labels)} SELinux labels read")

    # ---- plan module sets
    # Model of the stock/AOSP layout: first-stage (ramdisk) modules are loaded
    # first; vendor_dlkm modules.dep covers vendor_dlkm + system_dlkm only and
    # symbols from already-loaded ramdisk modules resolve at load time.
    log("== planning module sets")
    # old (stock) modules as files: for --stock-modules and for symbols that only
    # a stock module dropped from the new build exports
    stock_pool = {}
    sdir = os.path.join(work, "stock")
    os.makedirs(sdir, exist_ok=True)
    for part in ("system_dlkm", "vendor_dlkm"):  # vendor_dlkm copy wins
        for n in trees[part]["mods"].names:
            dst = os.path.join(sdir, n)
            shutil.copy2(os.path.join(trees[part]["mdir"], n), dst)
            stock_pool[n] = dst
    for fr, d, md in ramdisk_dirs:
        for n in md.names:
            if n not in stock_pool:
                dst = os.path.join(sdir, n)
                with open(dst, "wb") as f:
                    f.write(fr["entries"][f"{d}/{n}"]["data"])
                stock_pool[n] = dst
    orig_dist = dict(dist_mods)  # new-build versions of modules later replaced by stock
    required, optional = [], []  # "?name" in the list = optional (dropped if it does not fit)
    if args.stock_modules:
        for l in open(args.stock_modules):
            n = l.split("#", 1)[0].strip()
            if not n:
                continue
            (optional if n.startswith("?") else required).append(n.lstrip("?"))
        for n in required + optional:
            if n not in stock_pool:
                note(f"stock module {n}: not in your images")
        required = [n for n in required if n in stock_pool]
        optional = [n for n in optional if n in stock_pool]
    kernel_syms = symvers(args.dist)
    ms = os.path.join(args.dist, "Module.symvers")
    if os.path.lexists(ms):
        head = open(ms, errors="replace").read(200).splitlines()[:2] if os.path.exists(ms) else []
        note(f"dist Module.symvers: {'symlink -> ' + os.readlink(ms) if os.path.islink(ms) else 'file'}"
             f", {os.path.getsize(ms) if os.path.exists(ms) else 'dangling'} bytes, head {head}")
    note(f"kernel exports with CRC: {len(kernel_syms)}"
         + (f" (module_layout {kernel_syms['module_layout'][0]:#010x})"
            if "module_layout" in kernel_syms else ""))
    if (required or optional) and not kernel_syms:
        note("CRC check: no kernel export CRCs (Image+System.map or symvers) -> stock modules "
             "cannot be verified")
        write_report(args.out)
        raise SystemExit("no kernel export CRCs for the stock-module check")

    dropped, persist = set(), []
    mark0 = len(REPORT)
    for _outer in range(len(optional) + 2):
        del REPORT[mark0:]
        REPORT.extend(persist)
        dist_mods = dict(orig_dist)
        stock_used = set(required) | (set(optional) - dropped)
        for n in stock_used:
            dist_mods[n] = stock_pool[n]
        problems, swapped, pre, stats = [], {}, [], {}
        sig = None
        mark = len(REPORT)  # notes of a planning pass; only the last pass is kept
        for _attempt in range(10):
            del REPORT[mark:]
            deps = full_dependencies(dist_mods, work)
            have = set(dist_mods)

            def listed(md, names=LIST_FILES[:3]):
                out = set()
                for lf in names:
                    for l in md.lists.get(lf, "").splitlines():
                        if l.strip() and not l.startswith("#"):
                            out.add(os.path.basename(l.strip()))
                return out

            def close(required, pool, available, where):
                """add every dependency of `required` that is not available to `pool`."""
                for m in sorted(required):
                    for d in deps.get(m, []):
                        if d not in pool and d not in available:
                            pool.add(d)
                            note(f"{where}: added dependency {d} (needed by {m})")

            ram = {}          # (fragment index, dir) -> set of modules in that dir
            ram_loaded = set()  # modules really loaded in first stage (normal boot)
            for fr, d, md in ramdisk_dirs:
                key = (frags.index(fr), d)
                ram[key] = set(md.names) & have
                close(listed(md) & have, ram[key], set(), f"vendor_boot:{d}")
                boot_list = listed(md, ("modules.load",)) & have
                loaded = set(boot_list)
                for m in boot_list:
                    loaded.update(deps.get(m, []))
                ram_loaded |= loaded & ram[key]

            old_sys = set(trees["system_dlkm"]["mods"].names)
            sys_list = os.path.join(args.dist, "system_dlkm.modules.load")
            dist_sys = set()
            if os.path.exists(sys_list):
                dist_sys = {os.path.basename(l.strip()) for l in open(sys_list) if l.strip()}
            new_sys = (old_sys | dist_sys) & have
            old_ven = set(trees["vendor_dlkm"]["mods"].names)
            new_ven = old_ven & have  # stock keeps e.g. zram/zsmalloc in BOTH dlkm partitions
            ven_listed = listed(trees["vendor_dlkm"]["mods"]) & have
            append_ven = []  # appended to vendor_dlkm modules.load, in this order
            if args.extra_vendor_modules:
                extra = {l.strip() for l in open(args.extra_vendor_modules)
                         if l.strip() and not l.startswith("#")}
                note(f"extra vendor modules requested: {sorted(extra)}; "
                     f"missing in build: {sorted(extra - have)}")
                append_ven += sorted(extra & have)
            # drivers renamed between the old and the new build (same DT compatible)
            old_loaded = set(listed(trees["vendor_dlkm"]["mods"])) | set(listed(trees["system_dlkm"]["mods"]))
            old_alias = [trees[p]["mods"].lists.get("modules.alias", "") for p in ("vendor_dlkm", "system_dlkm")]
            for _, _, md in ramdisk_dirs:
                old_loaded |= listed(md)
                old_alias.append(md.lists.get("modules.alias", ""))
            placed = new_sys | new_ven | set().union(*ram.values()) if ram else new_sys | new_ven
            append_ven += sorted(driver_coverage(args, work, old_alias, old_loaded, placed, have)
                                 - set(append_ven))
            for m in append_ven:
                if m not in new_sys:
                    new_ven.add(m)
                ven_listed.add(m)
            close(ven_listed | listed(trees["system_dlkm"]["mods"]) & have, new_ven,
                  new_sys | ram_loaded, "vendor_dlkm")
            placed_all = new_sys | new_ven | (set().union(*ram.values()) if ram else set())
            if not stock_used:
                break
            problems, swaps, pre, stats = crc_check({n: dist_mods[n] for n in placed_all},
                                                    kernel_syms, stock_pool, stock_used, ram_loaded)
            swaps = {m: why for m, why in swaps.items() if m not in stock_used}
            if not swaps:
                break
            for m, why in swaps.items():
                dist_mods[m] = stock_pool[m]
                stock_used.add(m)
                swapped[m] = why
        else:
            problems.append("stock module swaps did not converge")
        if stock_used and not problems:
            sig = sig_report(
                image, {n: dist_mods[n] for n in placed_all}, kernel_syms, stock_used,
                [orig_dist[n] for n in stock_used if n in orig_dist and orig_dist[n] != dist_mods[n]],
                gki_symbol_lists(args.gki_symbol_lists))
            protect, _, risky, unprot, cov = sig
            if protect and unprot is not None and cov[0] >= cov[1] * 0.995:
                problems += ["SIG_PROTECT " + r for r in risky if "NOT on list" in r]
        if not problems:
            break
        # which optional stock module (directly, or through the swaps it caused) is involved?
        def root(m, seen=()):
            why = swapped.get(m)
            if not why or m in seen:
                return m
            parent = why.split(" needs ")[0] if " needs " in why else why.rsplit(" ", 1)[-1]
            return root(parent, seen + (m,))
        named = set()
        for pr in problems:
            named |= set(re.findall(r"[\w.+-]+\.ko", pr))
        culprits = {root(m) for m in named} & (set(optional) - dropped)
        if not culprits:
            culprits = set(optional) - dropped  # cannot tell: fall back to the required set
        if not culprits:
            break
        dropped |= culprits
        persist.append(f"optional stock module(s) left out ({len(problems)} problem(s), e.g. "
                       f"{problems[0]}): {', '.join(sorted(culprits))}")
    for m, why in sorted(swapped.items()):
        note(f"stock module {m} also taken from your images: {why}")
    if stock_used:
        note("stock modules from your images (listed): " + ", ".join(
            sorted(stock_used - set(swapped))))
        note("CRC check: " + ", ".join(f"{k}: {v}" for k, v in sorted(stats.items())))
        if pre:
            note(f"CRC check: {len(pre)} unresolved import(s) inside the new build itself "
                 "(not caused by stock modules): " + "; ".join(pre[:30]))
    if problems:
        for pr in problems[:60]:
            note("CRC check: " + pr)
        if len(problems) > 60:
            note(f"CRC check: ... {len(problems) - 60} more")
        write_report(args.out)
        raise SystemExit(f"stock module check failed: {len(problems)} problem(s), see report.md")
    if stock_used:
        note(f"CRC check: all imports of the {len(placed_all)} placed modules match "
             + "the kernel's export CRCs and the placed modules")
        protect, signed, risky, unprot, cov = sig
        if unprot is not None:
            note(f"GKI symbol lists: {len(unprot)} symbols; kernel symbols used by unsigned "
                 f"new-build modules found on them: {cov[0]} of {cov[1]}; stock imports not "
                 f"on them: {sum('NOT on list' in r for r in risky)}"
                 + ("" if cov[0] >= cov[1] * 0.995 else " (lists do not match this kernel: "
                    "not used)"))
        note(f"kernel: CONFIG_MODULE_SIG_PROTECT {'on' if protect else 'off'}; signed modules "
             f"placed: {len(signed)} of {len(placed_all)} (stock: "
             f"{len(signed & stock_used)} of {len(stock_used)})")
        note(f"stock modules: {len(risky)} imported symbol(s) no unsigned new-build module "
             "uses" + (" (must be on the GKI unprotected list): " + ", ".join(
                 sorted(risky, key=lambda r: "NOT on list" not in r)[:80]) if risky else ""))
    unused = sorted(have - new_sys - new_ven - set().union(*ram.values()) if ram else set())
    note(f"new build: {len(have)} modules; not placed anywhere ({len(unused)}): "
         + (", ".join(unused) if unused else "none"))
    for part, old, new in (("system_dlkm", old_sys, new_sys), ("vendor_dlkm", old_ven, new_ven)):
        gone = sorted(old - have)
        note(f"{part}: {len(old)} -> {len(new)} modules; not in new build ({len(gone)}): "
             + (", ".join(gone) if gone else "none"))

    ko = {n: prepare_module(args, dist_mods[n], work) for n in dist_mods}

    # ---- vendor_boot ramdisk(s)
    log("== vendor_boot")
    for fr, d, md in ramdisk_dirs:
        old = set(md.names)
        new = ram[(frags.index(fr), d)]
        fr["changed"] = True
        gone = sorted(old - have)
        note(f"vendor_boot:{d}: {len(old)} -> {len(new)} modules; not in new build "
             f"({len(gone)}): " + (", ".join(gone) if gone else "none"))
        prefix = md.common_prefix(md.names, "/" + d)
        gen = depmod_lines([(prefix, {n: ko[n] for n in new})], work, "ramdisk")
        ents = fr["entries"]
        tmpl = next(e for n, e in ents.items() if n.startswith(d + "/") and n.endswith(".ko"))
        for n in [n for n in ents if os.path.dirname(n) == d and
                  (n.endswith(".ko") or os.path.basename(n) in GENERATED)]:
            del ents[n]
        for n in sorted(new):
            e = dict(tmpl)
            e["data"] = open(ko[n], "rb").read()
            ents[f"{d}/{n}"] = e
        for g in GENERATED:
            e = dict(tmpl)
            e["data"] = gen[g].encode()
            ents[f"{d}/{g}"] = e
        for lf in LIST_FILES:
            if f"{d}/{lf}" in ents and lf != "modules.blocklist":
                txt, dropped = filtered_list(ents[f"{d}/{lf}"]["data"].decode(), new)
                ents[f"{d}/{lf}"]["data"] = txt.encode()
                if dropped:
                    note(f"vendor_boot:{d}/{lf}: removed {len(dropped)} entries")
    for fr in frags:
        if fr.get("changed"):  # untouched fragments stay byte-identical
            with open(fr["path"], "wb") as f:
                f.write(compress(fr["kind"], cpio_write(fr["entries"])))

    dtb = os.path.join(args.dt_src, "dtb.img")
    if not os.path.exists(dtb):
        dtb = os.path.join(work, "dtb.cat")
        parts = sorted(p for p in os.listdir(args.dt_src)
                       if p.endswith(".dtb") and p.startswith(("alor", "canoe")))
        with open(dtb, "wb") as f:
            for p in parts:
                f.write(open(os.path.join(args.dt_src, p), "rb").read())
        note(f"vendor_boot: dtb = concatenation of {', '.join(parts)}")
    replace_arg(vb_args, "--dtb", dtb)
    want_cmdline = None
    if args.cmdline_extra:
        if "--vendor_cmdline" not in vb_args:
            vb_args += ["--vendor_cmdline", ""]
        i = vb_args.index("--vendor_cmdline")
        want_cmdline, changes = merge_cmdline(vb_args[i + 1],
                                              read_cmdline_extra(args.cmdline_extra))
        if len(want_cmdline.encode()) >= VENDOR_CMDLINE_SIZE:
            raise SystemExit(f"vendor_boot cmdline too long ({len(want_cmdline)} bytes)")
        vb_args[i + 1] = want_cmdline
        note(f"cmdline: {', '.join(changes) or 'no change'}; vendor_boot cmdline = "
             f"'{want_cmdline}'")
    out_vb = os.path.join(args.out, "vendor_boot.img")
    sh([sys.executable, os.path.join(args.mkbootimg_dir, "mkbootimg.py")] + vb_args
       + ["--vendor_boot", out_vb])
    avb_reapply(args, avb_info(args.avbtool, base["vendor_boot"]), out_vb, "vendor_boot")
    if want_cmdline is not None:
        with open(out_vb, "rb") as f:
            hdr = f.read(28 + VENDOR_CMDLINE_SIZE)
        got = hdr[28:].split(b"\0")[0].decode()
        if hdr[:8] != b"VNDRBOOT" or got != want_cmdline:
            raise SystemExit(f"vendor_boot cmdline check failed: '{got}'")

    # ---- boot
    log("== boot")
    b_args = unpack_args(args, base["boot"], os.path.join(work, "boot"))
    replace_arg(b_args, "--kernel", image)
    out_boot = os.path.join(args.out, "boot.img")
    sh([sys.executable, os.path.join(args.mkbootimg_dir, "mkbootimg.py")] + b_args
       + ["--output", out_boot])
    keep = [b_args[i + 1] for i, a in enumerate(b_args) if a in ("--os_version", "--os_patch_level")]
    note(f"boot: header os_version/os_patch_level kept: {' / '.join(keep) or 'n/a'}")
    avb_reapply(args, avb_info(args.avbtool, base["boot"]), out_boot, "boot")

    # ---- dtbo
    out_dtbo = os.path.join(args.out, "dtbo.img")
    if os.path.exists(os.path.join(args.dt_src, "dtbo.img")):
        shutil.copy(os.path.join(args.dt_src, "dtbo.img"), out_dtbo)
    else:
        u9 = os.path.join(args.dt_src, "u9-25602-alor-overlay.dtbo")
        if not (args.mkdtboimg and os.path.exists(u9)):
            raise SystemExit("dist: no dtbo.img and no u9-25602-alor-overlay.dtbo")
        sh([sys.executable, args.mkdtboimg, "create", out_dtbo, "--page_size=4096", u9])
        note("dtbo: built from u9-25602-alor-overlay.dtbo with mkdtboimg")
    if os.path.exists(base["dtbo"]):
        info = avb_info(args.avbtool, unsparse(base["dtbo"], work))
        if info and os.path.getsize(out_dtbo) <= info["partition_size"]:
            avb_reapply(args, info, out_dtbo, "dtbo")

    # ---- vendor_dlkm / system_dlkm
    sys_mods = trees["system_dlkm"]["mods"]
    sys_prefix = sys_mods.common_prefix(sys_mods.names, "/system/lib/modules")
    for part, new in (("system_dlkm", new_sys), ("vendor_dlkm", new_ven)):
        log(f"== {part}")
        tr = trees[part]
        md = tr["mods"]
        if part == "system_dlkm":
            groups = [(sys_prefix, {n: ko[n] for n in new_sys})]
        else:
            ven_prefix = md.common_prefix(md.names, "/vendor/lib/modules")
            groups = [(ven_prefix, {n: ko[n] for n in new_ven})]
            old_sys_in_dep = md.common_prefix(set(sys_mods.names) - set(md.names), None)
            groups.append((old_sys_in_dep or sys_prefix,
                           {n: ko[n] for n in new_sys - new_ven}))
            if not old_sys_in_dep:
                note("vendor_dlkm: old modules.dep had no system_dlkm entries; "
                     "new one includes them")
        gen = depmod_lines(groups, work, part)
        mdir = tr["mdir"]
        for f in os.listdir(mdir):
            if f.endswith(".ko") or f in GENERATED:
                os.remove(os.path.join(mdir, f))
        for n in sorted(new):
            shutil.copy(ko[n], os.path.join(mdir, n))
        for g in GENERATED:
            with open(os.path.join(mdir, g), "w") as f:
                f.write(gen[g])
        for lf in LIST_FILES:
            p = os.path.join(mdir, lf)
            if os.path.exists(p) and lf != "modules.blocklist":
                keep = new | (new_sys if part == "vendor_dlkm" else set())
                txt, dropped = filtered_list(open(p).read(), keep)
                if part == "vendor_dlkm" and lf == "modules.load" and append_ven:
                    present = {os.path.basename(l.strip()) for l in txt.splitlines()}
                    add = [m for m in append_ven if m not in present]
                    txt += "".join(m + "\n" for m in add)
                    if add:
                        note(f"vendor_dlkm/modules.load: appended {', '.join(add)}")
                with open(p, "w") as f:
                    f.write(txt)
                if dropped:
                    note(f"{part}/{lf}: removed {len(dropped)} entries: "
                         + ", ".join(sorted(set(dropped))))
        out = os.path.join(args.out, part + ".img")
        if os.path.exists(out):
            os.remove(out)
        fs_build(args, tr, out, part)

    # ---- summary
    with open(os.path.join(args.out, "SHA256SUMS"), "w") as s:
        for n in ("boot", "vendor_boot", "dtbo", "vendor_dlkm", "system_dlkm"):
            p = os.path.join(args.out, n + ".img")
            s.write(f"{hashlib.sha256(open(p, 'rb').read()).hexdigest()}  {n}.img\n")
    write_report(args.out)
    log("done -> " + args.out)


if __name__ == "__main__":
    main()
