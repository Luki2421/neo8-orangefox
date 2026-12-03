#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Put an official Google GKI release on top of the stock Neo 8 images.

What changes (a partition with nothing to change is left out of --out):
  boot.img         kernel Image of the GKI release; stock header and stock AVB properties
                   (security_patch, fingerprint), so KeyMint sees the same patch level
  system_dlkm.img  the release's signed GKI modules (stock modules.load kept)
  vendor_boot.img  only the signed (Google) module copies in the ramdisk are replaced by the
                   release's ones, + optional --cmdline-extra params; DTB, bootconfig and
                   every OPLUS/Qualcomm module stay stock (no Google copies: only the
                   cmdline field is patched, byte-identical otherwise)
  vendor_dlkm.img  only the signed (Google) module copies are replaced; OPLUS modules stock
dtbo is not touched.

Checks (a failure stops the build):
  - every module of the release is signed and built for the release kernel (vermagic)
  - every signed (= Google) module copy in the stock images has a replacement
  - CRC of every import of every module (ramdisk, vendor_dlkm, system_dlkm) against the new
    kernel and the other modules; with --old-system-map only problems the stock kernel
    did not have count (the KMI is frozen within a GKI branch)
  - CONFIG_MODULE_SIG_PROTECT: every kernel/GKI symbol an unsigned stock module uses is on
    the release's unprotected list (abi_symbollist.raw of the release)

--gki DIR: Image (or boot.img), System.map, system_dlkm_staging_archive.tar.gz
           (or the *.ko files + system_dlkm.modules.load), abi_symbollist.raw (optional)
"""
import argparse
import collections
import gzip
import hashlib
import os
import re
import shutil
import sys
import tarfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from repack import (GENERATED, LIST_FILES, VENDOR_CMDLINE_SIZE, avb_info,  # noqa: E402
                    avb_reapply, capture, compress, cpio_parse, cpio_write, decompress,
                    depmod_lines, filtered_list, fs_build, fs_extract, gki_symbol_lists,
                    image_exports, is_signed, log, merge_cmdline, modversions, note,
                    read_cmdline_extra, replace_arg, sh, sig_report, unpack_args, unsparse,
                    write_report)


def fresh(path):
    shutil.rmtree(path, ignore_errors=True)
    os.makedirs(path)
    return path


def kernel_release(image_path):
    with open(image_path, "rb") as f:
        m = re.search(rb"Linux version (\S+)", f.read())
    return m.group(1).decode() if m else None


def vermagic(path):
    from elftools.elf.elffile import ELFFile
    with open(path, "rb") as f:
        sec = ELFFile(f).get_section_by_name(".modinfo")
        data = sec.data() if sec else b""
    for kv in data.split(b"\0"):
        if kv.startswith(b"vermagic="):
            return kv[9:].decode(errors="replace").split()[0]
    return None


def kernel_from_boot(args, img, work, tag):
    d = fresh(os.path.join(work, tag))
    sh([sys.executable, os.path.join(args.mkbootimg_dir, "unpack_bootimg.py"),
        "--boot_img", img, "--out", d], stdout=open(os.devnull, "w"))
    data = open(os.path.join(d, "kernel"), "rb").read()
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)
    elif data[:4] == b"\x02\x21\x4c\x18":
        data = capture(["lz4", "-d", "-c"], input=data)
    out = os.path.join(work, tag + ".Image")
    with open(out, "wb") as f:
        f.write(data)
    return out


def dist_dir(work, tag, image, smap):
    d = fresh(os.path.join(work, tag))
    os.symlink(os.path.abspath(image), os.path.join(d, "Image"))
    os.symlink(os.path.abspath(smap), os.path.join(d, "System.map"))
    return d


def sane_exports(ex):
    return bool(ex) and "_printk" in ex and all(re.fullmatch(r"[\w.$]+", s) for s in ex)


def load_gki(args, work):
    g = args.gki
    image = os.path.join(g, "Image")
    if not os.path.exists(image):
        boots = [f for f in ("boot.img", "boot-6.12.img") if os.path.exists(os.path.join(g, f))]
        if not boots:
            raise SystemExit("--gki: neither Image nor boot.img")
        image = kernel_from_boot(args, os.path.join(g, boots[0]), work, "gki-boot")
    smap = os.path.join(g, "System.map")
    if not os.path.exists(smap):
        raise SystemExit("--gki: System.map missing (needed for the CRC check)")
    mods, load = {}, []
    arc = os.path.join(g, "system_dlkm_staging_archive.tar.gz")
    if os.path.exists(arc):
        st = fresh(os.path.join(work, "gki-staging"))
        with tarfile.open(arc) as t:
            t.extractall(st, filter="data")
        for r, _, fs in os.walk(st):
            for f in sorted(fs):
                p = os.path.join(r, f)
                if f.endswith(".ko"):
                    if f in mods and open(mods[f], "rb").read() != open(p, "rb").read():
                        raise SystemExit(f"GKI archive: two different {f}")
                    mods[f] = p
                elif f in ("modules.load", "system_dlkm.modules.load") and not load:
                    load = [os.path.basename(l.strip()) for l in open(p) if l.strip()]
    else:
        for f in sorted(os.listdir(g)):
            if f.endswith(".ko"):
                mods[f] = os.path.join(g, f)
        lp = os.path.join(g, "system_dlkm.modules.load")
        if os.path.exists(lp):
            load = [os.path.basename(l.strip()) for l in open(lp) if l.strip()]
            mods = {n: p for n, p in mods.items() if n in set(load)}
    if not mods:
        raise SystemExit("--gki: no GKI modules found")
    return image, smap, mods, load


def parse_dep(text):
    """modules.dep -> {basename: [basenames of deps]}"""
    out = {}
    for line in text.splitlines():
        k, sep, v = line.partition(":")
        if sep:
            out[os.path.basename(k.strip())] = [os.path.basename(x) for x in v.split()]
    return out


def dep_prefix(dep_text, default):
    c = collections.Counter(os.path.dirname(p) for line in dep_text.splitlines()
                            for p in line.replace(":", " ").split())
    return c.most_common(1)[0][0] if c else default


def regen_if_changed(where, files, groups, work, tag):
    """files: name -> bytes of modules.* in that dir. Regenerate dep/alias/softdep only if
    the dependency graph changed; returns {name: new text} (empty = keep stock files)."""
    gen = depmod_lines(groups, work, tag)
    old = parse_dep(files.get("modules.dep", b"").decode(errors="replace"))
    new = parse_dep(gen["modules.dep"])
    mine = {n for _, m in groups[:1] for n in m}
    diff = sorted(n for n in mine if old.get(n) != new.get(n))
    if not diff:
        note(f"{where}: dependencies unchanged, stock modules.dep/alias/softdep kept")
        return {}
    note(f"{where}: dependencies changed for {', '.join(diff[:12])}"
         + (f" (+{len(diff) - 12})" if len(diff) > 12 else "") + " -> regenerated")
    return gen


def crc_problems(kernel_syms, placed):
    table = collections.defaultdict(set)
    for s, (crc, _owner) in kernel_syms.items():
        table[s].add(crc)
    for p in placed.values():
        for s, c in modversions(p)[0].items():
            table[s].add(c)
    probs = set()
    for key, p in placed.items():
        _ex, im, weak = modversions(p)
        for s, c in im.items():
            if s not in table:
                if s not in weak:
                    probs.add((key, s, "unresolved"))
            elif c not in table[s]:
                probs.add((key, s, "CRC"))
    return probs


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base", required=True, help="stock boot/vendor_boot/vendor_dlkm/system_dlkm .img")
    ap.add_argument("--gki", required=True)
    ap.add_argument("--old-system-map", help="System.map of the stock kernel (CRC baseline)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--work", required=True)
    ap.add_argument("--mkbootimg-dir", required=True)
    ap.add_argument("--avbtool", required=True)
    ap.add_argument("--avb-keys", required=True)
    ap.add_argument("--extract", choices=("mount", "fsck"), default="mount")
    ap.add_argument("--gki-symbol-lists", help="ACK gki/aarch64/symbols (if the release has no abi_symbollist.raw)")
    ap.add_argument("--cmdline-extra", help="file: kernel params added to the vendor_boot cmdline")
    args = ap.parse_args()
    args.strip = None
    os.makedirs(args.out, exist_ok=True)
    work = fresh(args.work)
    base = {n: unsparse(os.path.join(args.base, n + ".img"), work)
            for n in ("boot", "vendor_boot", "vendor_dlkm", "system_dlkm")}
    for n, p in base.items():
        if not os.path.exists(p):
            raise SystemExit(f"base: {n}.img missing")

    # ---- the GKI release
    log("== GKI release")
    image, smap, gki_mods, gki_load = load_gki(args, work)
    rel = kernel_release(image)
    old_rel = kernel_release(kernel_from_boot(args, base["boot"], work, "stock-boot"))
    note(f"kernel: {old_rel} -> {rel}")
    bad_sig = sorted(n for n, p in gki_mods.items() if not is_signed(p))
    bad_vm = sorted(n for n, p in gki_mods.items() if vermagic(p) != rel)
    if bad_sig or bad_vm:
        raise SystemExit(f"GKI modules: unsigned {bad_sig[:5]}, wrong vermagic {bad_vm[:5]}")
    note(f"GKI modules: {len(gki_mods)}, all signed, all built for {rel}")
    kernel_syms = image_exports(dist_dir(work, "gki-dist", image, smap))
    if not sane_exports(kernel_syms):
        raise SystemExit("Image + System.map: cannot read the export table (mismatched files?)")
    note(f"new kernel exports with CRC: {len(kernel_syms)}")

    # ---- stock images
    log("== stock images")
    vb_args = unpack_args(args, base["vendor_boot"], os.path.join(work, "vendor_boot"))
    frag_idx = [i + 1 for i, a in enumerate(vb_args)
                if a in ("--vendor_ramdisk_fragment", "--vendor_ramdisk")]
    frags = []
    for i in frag_idx:
        kind, data = decompress(open(vb_args[i], "rb").read())
        ents = cpio_parse(data)
        mdirs = sorted({os.path.dirname(n) for n in ents if n.endswith(".ko")})
        frags.append(dict(argi=i, kind=kind, ents=ents, mdirs=mdirs))
    trees = {}
    for part in ("vendor_dlkm", "system_dlkm"):
        dst = os.path.join(work, part + ".tree")
        t, labels = fs_extract(args, base[part], dst, part)
        kos = [os.path.join(r, f) for r, _, fs in os.walk(dst) for f in fs if f.endswith(".ko")]
        mdir = collections.Counter(os.path.dirname(k) for k in kos).most_common(1)[0][0]
        trees[part] = dict(type=t, root=dst, mdir=mdir, labels=labels)

    # every module of the stock images, as files: key "place:name"
    kdir = fresh(os.path.join(work, "ko-old"))
    old_placed = {}
    for fi, fr in enumerate(frags):
        for n, e in fr["ents"].items():
            if n.endswith(".ko"):
                p = os.path.join(kdir, f"ram{fi}-" + n.replace("/", "_"))
                with open(p, "wb") as f:
                    f.write(e["data"])
                old_placed[f"vendor_boot:{n}"] = p
    for part, tr in trees.items():
        for f in sorted(os.listdir(tr["mdir"])):
            if f.endswith(".ko"):
                old_placed[f"{part}:{f}"] = os.path.join(tr["mdir"], f)
    google = sorted({k for k, p in old_placed.items() if is_signed(p)})
    unsigned = len(old_placed) - len(google)
    note(f"stock images: {len(old_placed)} module files; signed (Google GKI): {len(google)}, "
         f"unsigned (OPLUS/Qualcomm, kept): {unsigned}")
    missing = sorted({k.split(":", 1)[1].rsplit("/", 1)[-1] for k in google
                      if not k.startswith("system_dlkm:")} - set(gki_mods))
    if missing:
        raise SystemExit(f"signed stock modules without a replacement in the release: {missing}")

    # ---- new module layout
    log("== new module layout")
    new_placed = {}
    for k, p in old_placed.items():
        part, name = k.split(":", 1)
        base_name = name.rsplit("/", 1)[-1]
        if part == "system_dlkm":
            continue
        new_placed[k] = gki_mods[base_name] if k in google else p
    for n, p in gki_mods.items():
        new_placed[f"system_dlkm:{n}"] = p
    replaced = sorted(k for k in google if not k.startswith("system_dlkm:"))
    note("Google module copies replaced outside system_dlkm: " + (", ".join(replaced) or "none"))
    old_sys = {k.split(":", 1)[1] for k in old_placed if k.startswith("system_dlkm:")}
    gone, added = sorted(old_sys - set(gki_mods)), sorted(set(gki_mods) - old_sys)
    note(f"system_dlkm: {len(old_sys)} -> {len(gki_mods)} modules; dropped {gone or 'none'}; "
         f"new {added or 'none'}")

    # ---- CRC check
    log("== CRC check")
    new_probs = crc_problems(kernel_syms, new_placed)
    baseline = None
    if args.old_system_map and os.path.exists(args.old_system_map):
        old_img = os.path.join(work, "stock-boot.Image")
        try:
            old_syms = image_exports(dist_dir(work, "old-dist", old_img, args.old_system_map))
        except SystemExit as e:
            old_syms = {}
            note(f"old System.map: {e}")
        if sane_exports(old_syms):
            baseline = crc_problems(old_syms, old_placed)
            note(f"stock kernel exports with CRC: {len(old_syms)} (baseline)")
        else:
            note("old System.map does not match the stock kernel -> no baseline")
    crc_bad = sorted(p for p in new_probs if p[2] == "CRC")
    unres = sorted(p for p in new_probs if p[2] == "unresolved")
    if baseline is not None:
        fresh_probs = sorted(new_probs - baseline)
        note(f"CRC check: {len(new_placed)} module files; problems with the stock kernel "
             f"{len(baseline)}, with the new one {len(new_probs)}, new problems {len(fresh_probs)}")
        if fresh_probs:
            for p in fresh_probs[:40]:
                note(f"  NEW: {p[0]}: {p[1]} ({p[2]})")
            write_report(args.out)
            raise SystemExit("CRC check: new problems with the GKI release")
    else:
        note(f"CRC check: {len(new_placed)} module files; CRC mismatches {len(crc_bad)}, "
             f"unresolved symbols {len(unres)} (no stock baseline)")
        for p in (crc_bad + unres)[:40]:
            note(f"  {p[0]}: {p[1]} ({p[2]})")
        if crc_bad:
            write_report(args.out)
            raise SystemExit("CRC check: mismatches with the GKI release")

    # ---- CONFIG_MODULE_SIG_PROTECT
    by_name = {}
    for k in sorted(new_placed, key=lambda k: (k.startswith("system_dlkm:"), k)):
        by_name.setdefault(k.split(":", 1)[1].rsplit("/", 1)[-1], new_placed[k])
    stock_unsigned = {n for n, p in by_name.items() if not is_signed(p)}
    abi = os.path.join(args.gki, "abi_symbollist.raw")
    if os.path.exists(abi):
        lists, src = {l.strip() for l in open(abi) if l.strip() and not l.startswith(("[", "#"))}, \
            "abi_symbollist.raw of the release"
    else:
        lists, src = gki_symbol_lists(args.gki_symbol_lists), "ACK symbol lists"
    protect, _signed, risky, unprot, _cov = sig_report(image, by_name, kernel_syms,
                                                       stock_unsigned, (), lists)
    blocked = [r for r in risky if r.endswith("[NOT on list]")]
    note(f"SIG_PROTECT {'on' if protect else 'off'}: {len(stock_unsigned)} unsigned stock modules "
         f"use {len(risky)} kernel/GKI symbols; not on the unprotected list ({src}): "
         f"{len(blocked) if unprot is not None else '? (no list)'}")
    for r in blocked[:30]:
        note(f"  blocked: {r}")
    if protect and blocked and src.startswith("abi_symbollist.raw"):
        write_report(args.out)
        raise SystemExit("SIG_PROTECT: stock modules would lose symbols")

    # ---- boot
    log("== boot")
    b_args = unpack_args(args, base["boot"], os.path.join(work, "boot"))
    replace_arg(b_args, "--kernel", image)
    out_boot = os.path.join(args.out, "boot.img")
    sh([sys.executable, os.path.join(args.mkbootimg_dir, "mkbootimg.py")] + b_args
       + ["--output", out_boot])
    avb_reapply(args, avb_info(args.avbtool, base["boot"]), out_boot, "boot")

    # ---- vendor_boot: Google module copies in the ramdisk + cmdline
    log("== vendor_boot")
    any_frag = False
    for fi, fr in enumerate(frags):
        changed = False
        for d in fr["mdirs"]:
            names = [n for n in fr["ents"] if os.path.dirname(n) == d]
            kos = {}
            for n in names:
                if not n.endswith(".ko"):
                    continue
                if f"vendor_boot:{n}" in google:
                    fr["ents"][n] = dict(fr["ents"][n], data=open(gki_mods[os.path.basename(n)], "rb").read())
                    changed = True
                kos[os.path.basename(n)] = new_placed[f"vendor_boot:{n}"]
            files = {os.path.basename(n): fr["ents"][n]["data"] for n in names
                     if os.path.basename(n).startswith("modules.")}
            prefix = dep_prefix(files.get("modules.dep", b"").decode(errors="replace"), "/" + d)
            gen = regen_if_changed(f"vendor_boot:{d}", files, [(prefix, kos)], work, f"ram{fi}")
            for g, txt in gen.items():
                key = f"{d}/{g}"
                if key in fr["ents"]:
                    fr["ents"][key] = dict(fr["ents"][key], data=txt.encode())
                    changed = True
        if changed:
            p = os.path.join(work, f"vendor_ramdisk_new{fi}")
            with open(p, "wb") as f:
                f.write(compress(fr["kind"], cpio_write(fr["ents"])))
            vb_args[fr["argi"]] = p
            any_frag = True
            note(f"vendor_boot: ramdisk fragment {fi} rebuilt ({fr['kind']})")
    out_vb = os.path.join(args.out, "vendor_boot.img")
    if not any_frag:
        if args.cmdline_extra:
            sh([sys.executable, os.path.join(HERE, "vendor_boot_cmdline.py"), base["vendor_boot"],
                out_vb, "--avbtool", args.avbtool] + read_cmdline_extra(args.cmdline_extra))
            note("vendor_boot: ramdisk unchanged -> stock image with only the cmdline field "
                 "patched: " + ", ".join(read_cmdline_extra(args.cmdline_extra)))
        else:
            note("vendor_boot: unchanged (stock), not part of this update")
    if any_frag and args.cmdline_extra:
        i = vb_args.index("--vendor_cmdline")
        cmd, changes = merge_cmdline(vb_args[i + 1], read_cmdline_extra(args.cmdline_extra))
        if len(cmd.encode()) >= VENDOR_CMDLINE_SIZE:
            raise SystemExit("vendor_boot cmdline too long")
        vb_args[i + 1] = cmd
        note(f"cmdline: {', '.join(changes) or 'no change'}; vendor_boot cmdline = '{cmd}'")
    if any_frag:
        sh([sys.executable, os.path.join(args.mkbootimg_dir, "mkbootimg.py")] + vb_args
           + ["--vendor_boot", out_vb])
        avb_reapply(args, avb_info(args.avbtool, base["vendor_boot"]), out_vb, "vendor_boot")

    # ---- vendor_dlkm / system_dlkm
    sys_files = {f: open(os.path.join(trees["system_dlkm"]["mdir"], f), "rb").read()
                 for f in os.listdir(trees["system_dlkm"]["mdir"]) if f.startswith("modules.")}
    sys_prefix = dep_prefix(sys_files.get("modules.dep", b"").decode(errors="replace"),
                            "/system/lib/modules")
    for part in ("system_dlkm", "vendor_dlkm"):
        log(f"== {part}")
        tr = trees[part]
        mdir = tr["mdir"]
        files = {f: open(os.path.join(mdir, f), "rb").read()
                 for f in os.listdir(mdir) if f.startswith("modules.")}
        if part == "system_dlkm":
            for f in os.listdir(mdir):
                if f.endswith(".ko") or f in GENERATED:
                    os.remove(os.path.join(mdir, f))
            for n, p in gki_mods.items():
                shutil.copy(p, os.path.join(mdir, n))
            gen = depmod_lines([(sys_prefix, gki_mods)], work, part)
            for lf in LIST_FILES:
                if lf in files and lf != "modules.blocklist":
                    txt, dropped = filtered_list(files[lf].decode(), set(gki_mods))
                    with open(os.path.join(mdir, lf), "w") as f:
                        f.write(txt)
                    if dropped:
                        note(f"system_dlkm/{lf}: removed {', '.join(sorted(set(dropped)))}")
        else:
            ven = {}
            for f in os.listdir(mdir):
                if f.endswith(".ko"):
                    if f"vendor_dlkm:{f}" in google:
                        shutil.copy(gki_mods[f], os.path.join(mdir, f))
                    ven[f] = os.path.join(mdir, f)
            prefix = dep_prefix(files.get("modules.dep", b"").decode(errors="replace"),
                                "/vendor/lib/modules")
            others = {n: p for n, p in gki_mods.items() if n not in ven}
            gen = regen_if_changed(part, files, [(prefix, ven), (sys_prefix, others)], work, part)
            if not gen and not any(f"vendor_dlkm:{f}" in google for f in ven):
                note("vendor_dlkm: no Google module copies, dependencies unchanged -> stays "
                     "stock, not part of this update")
                continue
        for g, txt in gen.items():
            with open(os.path.join(mdir, g), "w") as f:
                f.write(txt)
        out = os.path.join(args.out, part + ".img")
        if os.path.exists(out):
            os.remove(out)
        fs_build(args, tr, out, part)
        note(f"{part}: {os.path.getsize(out)} B (stock {os.path.getsize(base[part])} B)")

    with open(os.path.join(args.out, "SHA256SUMS"), "w") as s:
        for n in ("boot", "vendor_boot", "vendor_dlkm", "system_dlkm"):
            p = os.path.join(args.out, n + ".img")
            if os.path.exists(p):
                s.write(f"{hashlib.sha256(open(p, 'rb').read()).hexdigest()}  {n}.img\n")
    write_report(args.out)
    log("done -> " + args.out)


if __name__ == "__main__":
    main()
