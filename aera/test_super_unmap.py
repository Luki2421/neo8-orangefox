#!/usr/bin/env python3
"""Compile the patched Format Data Super unmap path with host doubles.

Device report 15.12.2026: after a ZIP rewrote Super, Format Data stopped with
"Unable to unmap dynamic partitions": the ZIP had removed the old mappings and
DestroyLogicalPartition (libdm DM_DEV_REMOVE) fails on a name that is gone.
Patch 0013 skips mappings that no longer exist; a mapping that exists but
cannot be removed must still stop the operation.

Patch 0014: Format Data (Check_Pending_Merges) never restarted the services
that the unmap stopped, and the saved list made every later ZIP install in
the session fail with "Another partition operation is still active". The list
is now cleared after the unmap, also when it fails, with a message on screen.

libdm, the snapshot manager, the mapper directory and the partition objects
are doubles; real Format Data needs a device test.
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


FORMAT_HARNESS = r'''
#include <algorithm>
#include <cassert>
#include <cstdarg>
#include <cstdio>
#include <functional>
#include <memory>
#include <string>
#include <vector>
static std::string printed, logged;
static void capture(std::string* out, const char* format, ...) {
    char text[512];
    va_list args;
    va_start(args, format);
    vsnprintf(text, sizeof(text), format, args);
    va_end(args);
    *out += text;
}
#define LOGINFO(...) capture(&logged, __VA_ARGS__)
#define LOGERR(...) capture(&logged, __VA_ARGS__)
#define gui_print(...) capture(&printed, __VA_ARGS__)
static std::vector<std::string> gQuiescedDynamicServices;
namespace android { namespace base {
static std::string Join(const std::vector<std::string>& items, const char* separator) {
    std::string out;
    for (const auto& item : items) out += (out.empty() ? "" : separator) + item;
    return out;
}
}}
static bool have_snapshot_manager, wiped;
namespace android { namespace snapshot {
struct SnapshotManager {
    static std::unique_ptr<SnapshotManager> NewForFirstStageMount() {
        return have_snapshot_manager ? std::make_unique<SnapshotManager>() : nullptr;
    }
    int GetUpdateState(double* progress) { *progress = 1.0; return 0; }
    bool HandleImminentDataWipe(const std::function<void()>& callback) { callback(); wiped = true; return true; }
};
}}
static bool unmap_result;
static int unmap_calls;
static std::vector<std::string> unmap_stops;
struct TWPartitionManager {
    bool Check_Pending_Merges();
    // Like QuiesceDynamicPartitionUsers: start a fresh list, then record each stop.
    bool Unmap_Super_Devices(bool = false) {
        ++unmap_calls;
        gQuiescedDynamicServices = unmap_stops;
        return unmap_result;
    }
};
'''

FORMAT_MAIN = r'''
// The ZIP install guard (Run_Zip_Install, checked in the source below).
static bool zip_install_allowed() { return gQuiescedDynamicServices.empty(); }

static bool run(bool result, std::vector<std::string> stops, bool snapshot_manager = true) {
    printed.clear(); logged.clear(); wiped = false; unmap_calls = 0;
    unmap_result = result; unmap_stops = std::move(stops); have_snapshot_manager = snapshot_manager;
    TWPartitionManager manager;
    return manager.Check_Pending_Merges();
}

int main() {
    // Wi-Fi was on: Format Data goes on, the list is gone, a ZIP may follow.
    assert(run(true, {"wpa_supplicant"}) && wiped && zip_install_allowed());
    assert(printed == "Stopped for Format Data until recovery restarts: Wi-Fi\n");
    assert(logged.find("Format Data stopped wpa_supplicant;") != std::string::npos);
    // Several services: Wi-Fi named once, others by service name.
    assert(run(true, {"wpa_supplicant", "neo8-wifi-prewarm", "vendor.audio-hal"}) && zip_install_allowed());
    assert(printed == "Stopped for Format Data until recovery restarts: Wi-Fi, vendor.audio-hal\n");
    // A failed unmap still forgets the list, but stops before the wipe.
    assert(!run(false, {"wpa_supplicant"}) && !wiped && zip_install_allowed());
    assert(printed == "Stopped for Format Data until recovery restarts: Wi-Fi\n");
    assert(logged.find("Unable to unmap dynamic partitions.") != std::string::npos);
    // Nothing stopped: no message.
    assert(run(true, {}) && wiped && printed.empty() && zip_install_allowed());
    // No snapshot manager: nothing is unmapped or stopped.
    assert(!run(true, {"wpa_supplicant"}, false) && unmap_calls == 0 && printed.empty());
    return 0;
}
'''


def compile_and_run(compiler, tmp, name, code):
    source, binary = Path(tmp) / (name + '.cpp'), Path(tmp) / name
    source.write_text(code)
    subprocess.run([compiler, '-std=c++17', '-Wall', '-Werror', '-Wno-unused-function',
                    str(source), '-o', str(binary)], check=True)
    subprocess.run([str(binary)], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--recovery-root', type=Path, required=True)
    args = parser.parse_args()
    text = (args.recovery_root / 'partitionmanager.cpp').read_text()
    code = function(text, 'bool TWPartitionManager::Unmap_Super_Devices(')
    assert 'GetDmDevicePathByName(blk_device_partition, &mapped)' in code, 'patch 0013 is missing'
    merges = function(text, 'bool TWPartitionManager::Check_Pending_Merges(')
    assert 'gQuiescedDynamicServices.clear();' in merges, 'patch 0014 is missing'
    guard = function(text, 'int TWPartitionManager::Run_Zip_Install(')
    assert '!gQuiescedDynamicServices.empty()' in guard, 'ZIP install guard changed; update this test'
    compiler = shutil.which('clang++') or shutil.which('g++')
    with tempfile.TemporaryDirectory() as tmp:
        compile_and_run(compiler, tmp, 'unmap', HARNESS + code + MAIN)
        compile_and_run(compiler, tmp, 'format', FORMAT_HARNESS + merges + FORMAT_MAIN)
    print('Super unmap and Format Data service checks passed (actual functions, host doubles)')


if __name__ == '__main__':
    main()
