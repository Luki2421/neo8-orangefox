#!/usr/bin/env python3
# Same as LineageOS vendor/lineage/build/tools/kernel_kleaf_manifest.py:
# list the kernel platform projects for Kleaf's --repo_manifest (needed by --config=stamp).
# Run from the top of the repo checkout:  kleaf_manifest.py 6.12 > manifest.xml
import sys

REPO_PREFIX = f"kernel/platform/kernel-{sys.argv[1]}/"

print("<manifest>")
with open(".repo/project.list") as f:
    for line in f:
        if line.startswith(REPO_PREFIX):
            print(f'  <project path="{line[len(REPO_PREFIX):].strip()}" />')
print("</manifest>")
