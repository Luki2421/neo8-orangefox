#!/usr/bin/env python3
# Print every entry of a dtbo.img (Android DT table) with model / oplus,project-id / msm-id
# and fail unless one entry is the realme Neo8 board (oplus,project-id 25602).
import struct
import subprocess
import sys
import tempfile

data = open(sys.argv[1], "rb").read()
magic, total, hdr_size, entry_size, count, entries_off = struct.unpack(">IIIIII", data[:24])
if magic != 0xD7B7AB1E:
    sys.exit("not a dtbo.img (DT table magic missing)")
found = False
for i in range(count):
    off = entries_off + i * entry_size
    dt_size, dt_off = struct.unpack(">II", data[off:off + 8])
    with tempfile.NamedTemporaryFile(suffix=".dtbo") as f:
        f.write(data[dt_off:dt_off + dt_size])
        f.flush()

        def get(prop, t="s"):
            r = subprocess.run(["fdtget", "-t", t, f.name, "/", prop],
                               capture_output=True, text=True)
            return r.stdout.strip() if r.returncode == 0 else "-"

        model, pid, msm = get("model"), get("oplus,project-id", "i"), get("qcom,msm-id", "i")
    print(f"entry {i}: project-id {pid} | msm-id {msm} | {model}")
    found |= pid.split() == ["25602"]
if not found:
    sys.exit("no entry with oplus,project-id 25602 (realme Neo8 CN)")
print("OK: realme Neo8 (u9 / 25602) entry present")
