#!/usr/bin/env python3
"""Compile the patched TWPartitionManager::Unmap_Super_Devices with host doubles.

Device report 15.12.2026: after a ZIP rewrote Super, Format Data stopped with
"Unable to unmap dynamic partitions": the ZIP had removed the old mappings and
DestroyLogicalPartition (libdm DM_DEV_REMOVE) fails on a name that is gone.
Patch 0013 skips mappings that no longer exist; a mapping that exists but
cannot be removed must still stop the operation. libdm, the mapper directory
and the partition objects are doubles; real Format Data needs a device test.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

from test_mtp_readiness import function

HARNESS = r'''
#include <cassert>
#include <cstring>
#include <set>
#include <string>
#include <vector>
#include <dirent.h>
#include <sys/stat.h>
#define TW_EXCLUDE_APEX 1
#define LOGINFO(...) ((void)0)
static std::set<std::string> mapped, busy, removed;
static bool DestroyLogicalPartition(const std::string& name) {
    if (!mapped.count(name) || busy.count(name)) return false;  // DM_DEV_REMOVE fails
    mapped.erase(name);
    removed.insert(name);
    return true;
}
namespace android { namespace dm {
struct DeviceMapper {
    static DeviceMapper& Instance() { static DeviceMapper dm; return dm; }
    bool GetDmDevicePathByName(const std::string& name, std::string* path) {
        if (!mapped.count(name)) return false;
        *path = "/dev/block/dm-0";
        return true;
    }
};
}}
struct DataManager {
    static int GetIntValue(const std::string&) { return 1; }
    static std::string GetStrValue(const std::string&) { return "1"; }
};
static bool QuiesceDynamicPartitionUsers() { return true; }
struct TWPartition {
    std::string mount_point;
    bool Is_Super;
    const std::string& Get_Mount_Point() const { return mount_point; }
    bool UnMount(bool) { return true; }
};
struct TWPartitionManager {
    std::vector<TWPartition*> Partitions;
    bool Unmap_Super_Devices(bool preserve_partitions = false);
    std::string Get_Bare_Partition_Name(const std::string& mount_point) {
        return mount_point == "/system_root" ? "system" : mount_point.substr(1);
    }
    std::string Get_Active_Slot_Suffix() { return "_a"; }
};
static TWPartitionManager PartitionManager;
'''

MAIN = r'''
static void load(TWPartitionManager& manager) {
    for (auto* part : manager.Partitions) delete part;
    manager.Partitions = {new TWPartition{"/system_root", true}, new TWPartition{"/vendor", true},
                          new TWPartition{"/data", false}};
    removed.clear(); busy.clear();
}

int main() {
    TWPartitionManager manager;
    // Super rewritten by a ZIP: the old mappings are gone; Format Data may go on.
    load(manager); mapped = {};
    assert(manager.Unmap_Super_Devices());
    assert(manager.Partitions.size() == 1 && manager.Partitions[0]->mount_point == "/data");
    // Normal case: both mappings removed.
    load(manager); mapped = {"system_a", "vendor_a"};
    assert(manager.Unmap_Super_Devices());
    assert(mapped.empty() && removed == std::set<std::string>({"system_a", "vendor_a"}));
    // One gone, one still mapped: the mapped one is removed.
    load(manager); mapped = {"vendor_a"};
    assert(manager.Unmap_Super_Devices() && mapped.empty() && removed == std::set<std::string>({"vendor_a"}));
    // A mapping that exists but cannot be removed still stops the operation.
    load(manager); mapped = {"system_a", "vendor_a"}; busy = {"system_a"};
    assert(!manager.Unmap_Super_Devices() && mapped.count("system_a"));
    // fastbootd keeps the partition objects.
    load(manager); mapped = {};
    assert(manager.Unmap_Super_Devices(true) && manager.Partitions.size() == 3);
    return 0;
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--recovery-root', type=Path, required=True)
    args = parser.parse_args()
    text = (args.recovery_root / 'partitionmanager.cpp').read_text()
    code = function(text, 'bool TWPartitionManager::Unmap_Super_Devices(')
    assert 'GetDmDevicePathByName(blk_device_partition, &mapped)' in code, 'patch 0013 is missing'
    compiler = shutil.which('clang++') or shutil.which('g++')
    with tempfile.TemporaryDirectory() as tmp:
        source, binary = Path(tmp) / 'test.cpp', Path(tmp) / 'test'
        source.write_text(HARNESS + code + MAIN)
        subprocess.run([compiler, '-std=c++17', '-Wall', '-Werror', '-Wno-unused-function',
                        str(source), '-o', str(binary)], check=True)
        subprocess.run([str(binary)], check=True)
    print('Super unmap checks passed (actual function, host doubles)')


if __name__ == '__main__':
    main()
