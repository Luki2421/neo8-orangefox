#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Add kernel parameters to the cmdline of a vendor_boot image (header v3/v4) in place.

Only the 2048-byte cmdline field of the header changes: ramdisks, DTB and bootconfig
stay byte-identical. The AVB hash footer is re-added with the same partition size,
partition name, salt, rollback index and properties (unsigned footers only, which is
what the Neo 8 firmware uses).

usage: vendor_boot_cmdline.py IN.img OUT.img --avbtool avbtool.py PARAM [PARAM ...]
       (a PARAM whose key is already in the cmdline replaces it)
"""
import argparse
import os
import re
import shutil
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from repack import VENDOR_CMDLINE_SIZE, avb_info, merge_cmdline  # noqa: E402

CMDLINE_OFF = 28  # vendor_boot header: magic[8], version, page_size, kernel_addr,
#                   ramdisk_addr, vendor_ramdisk_size, cmdline[2048]


def run(cmd):
    print("+ " + " ".join(str(c) for c in cmd), flush=True)
    subprocess.run([str(c) for c in cmd], check=True)


def avb_salt(avbtool, img):
    out = subprocess.run([sys.executable, avbtool, "info_image", "--image", img],
                         capture_output=True, text=True).stdout
    m = re.search(r"^\s+Salt:\s+([0-9a-f]*)$", out, re.M)
    return m.group(1) if m else None


def original_size(avbtool, img):
    out = subprocess.run([sys.executable, avbtool, "info_image", "--image", img],
                         capture_output=True, text=True).stdout
    m = re.search(r"^Original image size:\s+(\d+) bytes", out, re.M)
    return int(m.group(1)) if m else os.path.getsize(img)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--avbtool", required=True)
    ap.add_argument("params", nargs="+")
    a = ap.parse_args()

    with open(a.src, "rb") as f:
        hdr = f.read(CMDLINE_OFF + VENDOR_CMDLINE_SIZE)
    if hdr[:8] != b"VNDRBOOT":
        raise SystemExit("not a vendor_boot image")
    version = int.from_bytes(hdr[8:12], "little")
    if version < 3:
        raise SystemExit(f"vendor_boot header v{version} not supported")
    old = hdr[CMDLINE_OFF:].split(b"\0")[0].decode()
    new, changes = merge_cmdline(old, a.params)
    if len(new.encode()) >= VENDOR_CMDLINE_SIZE:
        raise SystemExit(f"cmdline too long ({len(new)} bytes)")

    info = avb_info(a.avbtool, a.src)
    if info and info["algorithm"] != "NONE":
        raise SystemExit(f"signed footer ({info['algorithm']}): not handled here")
    salt = avb_salt(a.avbtool, a.src) if info else None
    orig_size = original_size(a.avbtool, a.src) if info else os.path.getsize(a.src)

    shutil.copyfile(a.src, a.dst)
    if info:
        run([sys.executable, a.avbtool, "erase_footer", "--image", a.dst])
    field = new.encode().ljust(VENDOR_CMDLINE_SIZE, b"\0")
    with open(a.dst, "r+b") as f:
        f.seek(CMDLINE_OFF)
        f.write(field)
    if info:
        cmd = [sys.executable, a.avbtool, "add_hash_footer", "--image", a.dst,
               "--partition_size", info["partition_size"],
               "--partition_name", info["partition_name"] or "vendor_boot",
               "--hash_algorithm", info["hash_algorithm"],
               "--rollback_index", info["rollback_index"]]
        if info["rollback_index_location"]:
            cmd += ["--rollback_index_location", info["rollback_index_location"]]
        if salt:
            cmd += ["--salt", salt]
        for k, v in info["props"]:
            cmd += ["--prop", f"{k}:{v}"]
        run(cmd)

    # ---- verify: only the cmdline field (and the footer) may differ
    with open(a.src, "rb") as f1, open(a.dst, "rb") as f2:
        s, d = f1.read(orig_size), f2.read(orig_size)
    diff = [i for i in range(0, orig_size, 4096) if s[i:i + 4096] != d[i:i + 4096]]
    if diff != [0] and diff != []:
        raise SystemExit(f"unexpected changes outside the header: pages {diff[:5]}")
    for i in range(len(s[:4096])):
        if s[i] != d[i] and not CMDLINE_OFF <= i < CMDLINE_OFF + VENDOR_CMDLINE_SIZE:
            raise SystemExit(f"unexpected header change at offset {i}")
    got = d[CMDLINE_OFF:CMDLINE_OFF + VENDOR_CMDLINE_SIZE].split(b"\0")[0].decode()
    if got != new:
        raise SystemExit("cmdline check failed")
    if info:
        ni = avb_info(a.avbtool, a.dst)
        for k in ("partition_size", "algorithm", "rollback_index", "partition_name",
                  "hash_algorithm", "props"):
            if ni[k] != info[k]:
                raise SystemExit(f"AVB {k} differs: {ni[k]} != {info[k]}")
        if salt and avb_salt(a.avbtool, a.dst) != salt:
            raise SystemExit("AVB salt differs")
    print(f"changes: {', '.join(changes) or 'none'}")
    print(f"cmdline: {new}")
    print("verified: only the cmdline field and the AVB digest differ")


if __name__ == "__main__":
    main()
