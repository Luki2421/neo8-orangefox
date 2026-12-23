#!/usr/bin/env python3
"""Compile the patched F2FS format of /data with host doubles.

Found in the code, not reported from the phone: when something still uses the
old /data after it was detached, the "userdata" mapping cannot be deleted and
make_f2fs refuses the partition ("In use by the system!"). Patch 0015 then stops
the old filesystem (F2FS shutdown) and formats through a second mapping of the
same partition. It must never format while the old filesystem can still write,
and never touch a partition that is in use for another reason.

The real TWPartition::Wipe_F2FS and aera_userdata_format.hpp run here against a
small model of the kernel's claims, dmctl and make_f2fs. The model was compared
with a real kernel (6.11, F2FS, inline-encryption capabilities) in a VM when the
patch was written; dmctl and /data on the phone need a device test.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

from test_mtp_readiness import function

WRAPPED = ('open', 'close', 'ioctl', 'stat', 'mount', 'umount2', 'usleep')

HARNESS = r'''
#include <cassert>
#include <cstdarg>
#include <iostream>
#include "aera_userdata_format.hpp"

static const std::string kRaw = "/dev/block/bootdevice/by-name/userdata";
static const std::string kOld = "/dev/block/mapper/userdata", kNew = "/dev/block/mapper/neo8-format-data";
static const uint64_t kBytes = 489626271744ull;

struct World {
    bool old_mapping = true;       // the "userdata" mapping exists
    int old_users = 0;             // what keeps the detached /data open
    int users_leave_after = -1;    // ... until this many dmctl deletes
    bool raw_mounted = false;      // the partition is mounted without a mapping
    bool stopped = false;          // the old F2FS was shut down
    int shutdown_error = 0;        // F2FS_IOC_SHUTDOWN fails with this errno
    int mount_error = 0;
    bool create_fails = false, node_missing = false, make_f2fs_fails = false;
    bool new_mapping = false;
    int new_users = 0;             // failed deletes of the new mapping (ueventd still reads it)
    int node_delay = 0;            // polls until ueventd has made the new node
    int waited_ms = 0;
    std::vector<std::string> events;
    std::string printed, logged;
} w;

extern "C" {
int __real_open(const char*, int, ...);
int __real_close(int);
int __real_stat(const char*, struct stat*);
int __wrap_open(const char* path, int flags, ...) {
    const std::string name = path;
    if (name.rfind("/tmp/neo8-old-data-", 0) == 0) return 1003;
    if (name == kRaw) {
        // Device mapper devices and mounts claim the partition; O_EXCL then fails.
        if ((flags & O_EXCL) && (w.old_mapping || w.new_mapping || w.raw_mounted)) { errno = EBUSY; return -1; }
        return 1000;
    }
    if (name == kOld) {
        if (!w.old_mapping) { errno = ENOENT; return -1; }
        if ((flags & O_EXCL) && w.old_users) { errno = EBUSY; return -1; }
        return 1001;
    }
    if (name == kNew) {
        if (!w.new_mapping || w.node_missing || w.node_delay > 0) { --w.node_delay; errno = ENOENT; return -1; }
        return 1002;
    }
    return __real_open(path, flags);
}
int __wrap_close(int fd) { return fd >= 1000 ? 0 : __real_close(fd); }
int __wrap_ioctl(int fd, unsigned long request, ...) {
    va_list args;
    va_start(args, request);
    void* argument = va_arg(args, void*);
    va_end(args);
    if (request == BLKGETSIZE64) {
        assert(fd >= 1000 && fd <= 1002);
        *static_cast<uint64_t*>(argument) = kBytes;
        return 0;
    }
    assert(fd == 1003 && request == _IOR('X', 125, uint32_t));
    const uint32_t mode = *static_cast<uint32_t*>(argument);
    assert(mode == 0 || mode == 2);
    if (w.stopped) { errno = EIO; return -1; }  // f2fs_ioctl on a stopped filesystem
    if (w.shutdown_error) { errno = w.shutdown_error; return -1; }
    w.stopped = true;
    w.events.push_back("shutdown");
    return 0;
}
int __wrap_stat(const char* path, struct stat* status) {
    const std::string name = path;
    if (name != kRaw && name != kOld && name != kNew) return __real_stat(path, status);
    if ((name == kOld && !w.old_mapping) || (name == kNew && !w.new_mapping)) { errno = ENOENT; return -1; }
    memset(status, 0, sizeof(*status));
    status->st_mode = S_IFBLK;
    // Numbers that no mount of the test host uses.
    status->st_rdev = name == kRaw ? makedev(8, 4015) : makedev(253, name == kOld ? 4015 : 4016);
    return 0;
}
int __wrap_mount(const char* device, const char* target, const char* type, unsigned long flags, const void*) {
    assert(device == kOld && !strcmp(type, "f2fs") && !(flags & MS_RDONLY));
    assert(std::string(target).rfind("/tmp/neo8-old-data-", 0) == 0);
    if (w.mount_error) { errno = w.mount_error; return -1; }
    ++w.old_users;
    return 0;
}
int __wrap_umount2(const char* target, int flags) {
    assert(flags == MNT_DETACH);
    if (std::string(target).rfind("/tmp/neo8-old-data-", 0) != 0) { w.events.push_back(std::string("detach ") + target); return 0; }
    --w.old_users;
    return 0;
}
int __wrap_usleep(useconds_t us) { w.waited_ms += us / 1000; return 0; }
}

static void capture(std::string* out, const char* format, ...) {
    char text[2048];
    va_list args;
    va_start(args, format);
    vsnprintf(text, sizeof(text), format, args);
    va_end(args);
    *out += text;
}
#define LOGINFO(...) capture(&w.logged, __VA_ARGS__)
#define LOGERR(...) capture(&w.printed, "E:" __VA_ARGS__)
#define gui_print_color(color, ...) capture(&w.printed, __VA_ARGS__)
#define TW_USE_DMCTL
#define CRYPT_FOOTER_OFFSET 0x4000
namespace msg { enum Kind { kError }; }
struct Msg {
    std::string text;
    Msg(const char* value) : text(value) {}
    Msg(msg::Kind, const char* value) : text(value) {}
    Msg operator()(const std::string&) const { return *this; }
};
static void gui_msg(const Msg& message) { w.printed += message.text + "\n"; }
namespace android { namespace base {
static bool GetBoolProperty(const std::string&, bool fallback) { return fallback; }
}}

struct TWFunc {
    static bool Path_Exists(const std::string& path) {
        return path == "/system/bin/make_f2fs" || path == "/system/bin/sload_f2fs" || (path == kOld && w.old_mapping);
    }
    static unsigned long long IOCTL_Get_Block_Size(const char*) { return kBytes; }
    static bool Delete_Old() {
        if (!w.old_mapping) return false;
        if (w.users_leave_after == 0) w.old_users = 0;
        if (w.users_leave_after > 0) --w.users_leave_after;
        if (w.old_users) return false;
        w.old_mapping = false;
        return true;
    }
    static int Exec_Cmd(const std::string& command, bool = true) {
        if (command == "dmctl delete userdata") return Delete_Old() ? 0 : -1;
        assert(command.rfind("/system/bin/make_f2fs ", 0) == 0);
        // make_f2fs opens its device with O_EXCL and refuses a claimed one.
        const std::string device = command.find(kNew) != std::string::npos ? kNew : kRaw;
        assert((device == kRaw) == (command.find(kNew) == std::string::npos));
        if (device == kNew) assert(command.find(kRaw) == std::string::npos && w.new_mapping);
        if (aera::DeviceIsClaimed(device)) { w.events.push_back("in use"); return -1; }
        // Nothing may still write to the partition below the new filesystem.
        assert(!w.old_mapping || w.stopped);
        w.events.push_back(command);
        return w.make_f2fs_fails ? -1 : 0;
    }
    static int Exec_Cmd(const std::string& command, std::string& output, bool combine_stderr) {
        assert(combine_stderr);
        if (command == "dmctl delete userdata") {
            if (Delete_Old()) return 0;
            output += "Failed to delete [userdata]\n";
            return 1;
        }
        if (command == "dmctl delete neo8-format-data") {
            if (w.new_users > 0) { --w.new_users; return 1; }
            w.events.push_back("remove new mapping");
            if (!w.new_mapping) return 1;
            w.new_mapping = false;
            return 0;
        }
        assert(command == "dmctl create neo8-format-data linear 0 " + std::to_string(kBytes / 512) + " " + kRaw + " 0");
        assert(!w.new_mapping && w.stopped);
        w.events.push_back("create new mapping");
        if (w.create_fails) { output += "Failed to load table\nfor dm device\n"; return 1; }
        w.new_mapping = true;
        return 0;
    }
};
struct TWPartition {
    std::string Mount_Point = "/data", Display_Name = "Data", Actual_Block_Device = kRaw;
    std::string Decrypted_Block_Device, Crypto_Key_Location = "footer";
    bool Is_Present = true, Is_Decrypted = false, Needs_Fs_Compress = false;
    long long Length = 0;
    bool UnMount(bool) { return true; }
    bool Wipe_RMRF() { assert(false); return false; }
    void Find_Actual_Block_Device() {}
    void Wipe_Crypto_Key() {}
    void Recreate_AndSec_Folder() {}
    bool Wipe_F2FS();
};
'''

MAIN = r'''
static bool format(const World& world, const char* mount_point = "/data", const std::string& device = kRaw) {
    w = world;
    TWPartition partition;
    partition.Mount_Point = mount_point;
    partition.Actual_Block_Device = device;
    return partition.Wipe_F2FS();
}
static const std::string kRawFormat = "/system/bin/make_f2fs -g android -O project_quota,extra_attr " + kRaw +
    " 119537660 && sload_f2fs -t /data " + kRaw;
static const std::string kNewFormat = "/system/bin/make_f2fs -g android -O project_quota,extra_attr " + kNew +
    " 119537660 && sload_f2fs -t /data " + kNew;
using Events = std::vector<std::string>;

int main() {
    World world;
    // Nothing uses /data: the plain delete is enough, nothing else happens.
    assert(format(world) && w.events == Events{kRawFormat} && w.waited_ms < 100);
    assert(w.printed == "done=Done." "\n" && w.logged.find("Neo8") == std::string::npos);
    // No mapping at all (data was never decrypted).
    world = {}; world.old_mapping = false;
    assert(format(world) && w.events == Events{kRawFormat});

    // The browser is just closing: wait for it and format normally.
    world = {}; world.old_users = 2; world.users_leave_after = 2;
    assert(format(world) && w.events == Events{kRawFormat} && !w.stopped && w.waited_ms < 2200);

    // A terminal stays in /data: stop the old filesystem, format through the new mapping.
    world = {}; world.old_users = 1;
    assert(format(world));
    assert((w.events == Events{"shutdown", "create new mapping", kNewFormat, "remove new mapping"}));
    assert(!w.new_mapping && w.old_mapping && w.old_users == 1);
    assert(w.printed.find("Restart recovery before using Data again.") != std::string::npos);
    assert(w.logged.find("Neo8: the old /data is still open: ") != std::string::npos);
    // The device node appears only after a while.
    world.node_delay = 20;
    assert(format(world) && w.events.back() == "remove new mapping");
    // Format Data once more in this session: the old filesystem is already stopped.
    world = {}; world.old_users = 1; world.stopped = true;
    assert(format(world) && (w.events == Events{"create new mapping", kNewFormat, "remove new mapping"}));
    // A mapping left by an earlier attempt is removed first, with or without the old one.
    world = {}; world.old_users = 1; world.new_mapping = true;
    assert(format(world) && (w.events == Events{"remove new mapping", "shutdown", "create new mapping",
                                              kNewFormat, "remove new mapping"}));
    world = {}; world.old_mapping = false; world.new_mapping = true;
    assert(format(world) && (w.events == Events{"remove new mapping", kRawFormat}));
    // The new mapping is briefly busy after the format.
    world = {}; world.old_users = 1; world.new_users = 3;
    assert(format(world) && w.events.back() == "remove new mapping" && !w.new_mapping);
    // The last user leaves while the old filesystem is stopped.
    world = {}; world.old_users = 1; world.users_leave_after = 5;
    assert(format(world) && (w.events == Events{"shutdown", kRawFormat}));

    // Never format while the old filesystem might still write.
    for (int error : {EPERM, ENOTTY}) {
        world = {}; world.old_users = 1; world.shutdown_error = error;
        assert(!format(world) && w.events.empty() && w.old_users == 1);
        assert(w.printed.find("E:Data is still in use and was not formatted.") == 0);
        assert(w.logged.find("cannot stop the old /data: ") != std::string::npos);
    }
    world = {}; world.old_users = 1; world.mount_error = EINVAL;
    assert(!format(world) && w.events.empty() && w.old_users == 1);

    // The new mapping fails or its node never appears: no format, nothing left behind.
    world = {}; world.old_users = 1; world.create_fails = true;
    assert(!format(world) && (w.events == Events{"shutdown", "create new mapping", "remove new mapping"}));
    assert(w.logged.find("for formatting: Failed to load table for dm device") != std::string::npos);
    world = {}; world.old_users = 1; world.node_missing = true;
    assert(!format(world) && !w.new_mapping && w.events.back() == "remove new mapping" && w.waited_ms < 8000);

    // The partition itself is mounted: not ours to stop.
    world = {}; world.old_mapping = false; world.raw_mounted = true;
    assert(!format(world) && w.events.empty() && w.logged.find(kRaw + " is in use: ") != std::string::npos);

    // The device to format is the mapping of a /data in use: do not stop it either.
    world = {}; world.old_users = 1;
    assert(!format(world, "/data", kOld) && w.events.empty() && !w.stopped);

    // make_f2fs fails: the error is reported and the new mapping is still removed.
    world = {}; world.old_users = 1; world.make_f2fs_fails = true;
    assert(!format(world) && w.events.back() == "remove new mapping" && !w.new_mapping);
    assert(w.printed.find("unable_to_wipe") != std::string::npos);

    // Binds of the old /data are detached, last mounted first; nothing else is.
    char table[] = "/tmp/neo8-mountinfo-XXXXXX";
    const int file = mkstemp(table);
    const std::string rows = "21 1 0:20 / / rw shared:1 - rootfs rootfs rw\n"
        "40 21 253:4015 / /data rw - f2fs /dev/block/dm-15 rw\n"
        "41 40 253:4015 /data /data/user/0 rw - f2fs /dev/block/dm-15 rw\n"
        "42 21 253:4013 / /vendor ro - erofs /dev/block/dm-13 ro\n"
        "43 21 253:4015 /media/0 /sd\\040card rw - f2fs /dev/block/dm-15 rw\n";
    assert(write(file, rows.data(), rows.size()) == static_cast<ssize_t>(rows.size()) && close(file) == 0);
    w = {};
    aera::DetachMounts(makedev(253, 4015), table);
    assert((w.events == Events{"detach /sd card", "detach /data/user/0", "detach /data"}));
    unlink(table);

    // Other F2FS partitions are formatted as before.
    world = {}; world.raw_mounted = true; world.old_mapping = false;
    assert(!format(world, "/cache") && w.events == Events{"in use"} && w.waited_ms == 0);
    std::cout << "PASS: Format Data with /data in use (actual functions, modelled kernel claims)\n";
    return 0;
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--recovery-root', type=Path, required=True)
    args = parser.parse_args()
    code = function((args.recovery_root / 'partition.cpp').read_text(), 'bool TWPartition::Wipe_F2FS(')
    assert 'aera::PrepareUserdataFormat(format_device' in code, 'patch 0015 is missing'
    compiler = shutil.which('clang++') or shutil.which('g++')
    with tempfile.TemporaryDirectory() as tmp:
        source, binary = Path(tmp) / 'format.cpp', Path(tmp) / 'format'
        source.write_text(HARNESS + code + MAIN)
        subprocess.run([compiler, '-std=c++20', '-Wall', '-Werror', '-Wno-unused-function',
                        '-I', str(args.recovery_root), *('-Wl,--wrap=' + name for name in WRAPPED),
                        str(source), '-o', str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=60)


if __name__ == '__main__':
    main()
