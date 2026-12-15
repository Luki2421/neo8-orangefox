#!/usr/bin/env bash
# Buduje mkfs.erofs i fsck.erofs (z --extract) ze zrodel dla Androida arm64 (NDK, statycznie, z lz4).
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$HERE/git-pinned.sh"
API=34
NDK="${ANDROID_NDK_LATEST_HOME:-$ANDROID_NDK_HOME}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CC="$TC/aarch64-linux-android$API-clang"
export AR="$TC/llvm-ar" RANLIB="$TC/llvm-ranlib" STRIP="$TC/llvm-strip"
W=/tmp/erofsbuild; rm -rf $W; mkdir -p $W; cd $W

clone_pinned https://github.com/lz4/lz4.git v1.10.0 ebb370ca83af193212df4dcbadcc5d87bc0de2f0 lz4
make -s -C lz4/lib CC="$CC" AR="$AR" liblz4.a

EROFS_COMMIT=51b5939b5f783221310d25146e6a2019ba8129b6   # v1.8.10 (ten sam commit w kopii GitHub i na kernel.org)
clone_pinned https://github.com/erofs/erofs-utils.git v1.8.10 $EROFS_COMMIT erofs-utils \
  || clone_pinned https://git.kernel.org/pub/scm/linux/kernel/git/xiang/erofs-utils.git v1.8.10 $EROFS_COMMIT erofs-utils
cd erofs-utils
./autogen.sh >/dev/null
export PKG_CONFIG_LIBDIR=/nonexistent PKG_CONFIG_PATH=
./configure --host=aarch64-linux-android --disable-fuse --disable-multithreading \
  --without-uuid --without-selinux --without-zlib --without-libdeflate --without-libzstd --without-qpl --without-xxhash \
  --enable-lz4 liblz4_CFLAGS="-I$W/lz4/lib" liblz4_LIBS="-L$W/lz4/lib -llz4" \
  CPPFLAGS="-I$W/lz4/lib" LDFLAGS="-static -L$W/lz4/lib" | grep -i "lz4" || true
grep -n "LZ4" config.h || true
make -s -j"$(nproc)"
$STRIP mkfs/mkfs.erofs fsck/fsck.erofs dump/dump.erofs

DST="$GITHUB_WORKSPACE/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DST"
cp mkfs/mkfs.erofs "$DST/libmkfs_erofs.so"
cp fsck/fsck.erofs "$DST/libfsck_erofs.so"
cp dump/dump.erofs "$DST/libdump_erofs.so"
file "$DST"/*
