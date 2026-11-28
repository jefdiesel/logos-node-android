#!/usr/bin/env bash
# Cross-compiles the Logos Storage node binary (storage.nim) for Android with the NDK.
# Run from the logos-storage-nim source tree after `make update`.
#
# usage: build-android.sh <nim cpu: arm64|amd64> <abi: arm64-v8a|x86_64> <triple: aarch64-linux-android|x86_64-linux-android>
# env: ANDROID_NDK_HOME, ANDROID_API (default 28)
#
# The flags mirror what upstream logos-delivery does for its Android library
# (--os:android -d:androidNDK, NDK clang, static libc++), plus what this tree needs:
#   -d:disableMarchNative   config.nims adds -march=native otherwise
#   -d:disable_libbacktrace libbacktrace builds its own C code with the host toolchain
#   LevelDbCMakeFlags       leveldbstatic runs a cmake configure at compile time; give it the NDK toolchain
set -euo pipefail
CPU=$1 ABI=$2 TRIPLE=$3
API=${ANDROID_API:-28}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
CC=$TRIPLE$API-clang
SYSROOT=$TC/sysroot

# leveldbstatic skips its configure step when build/Makefile exists; never reuse a host configure
rm -rf nimbledeps/pkgs2/leveldbstatic-*/build

LEVELDB_CMAKE="-DCMAKE_BUILD_TYPE=Release -DLEVELDB_BUILD_BENCHMARKS=OFF -DLEVELDB_BUILD_TESTS=OFF \
-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API"

mkdir -p build
set -x
nim c --out:build/storage \
  -d:release -d:disable_libbacktrace -d:disableMarchNative \
  --os:android -d:androidNDK --cpu:"$CPU" --cc:clang \
  --clang.path:"$TC/bin" --clang.exe:"$CC" --clang.linkerexe:"$CC" \
  --clang.cpp.exe:"$CC++" --clang.cpp.linkerexe:"$CC++" \
  --passC:--sysroot="$SYSROOT" --passL:--sysroot="$SYSROOT" \
  -d:chronosEventEngine=epoll \
  --passL:-lc++_static --passL:-lc++abi --passL:-llog \
  -d:"LevelDbCMakeFlags=$LEVELDB_CMAKE" \
  -d:chronicles_runtime_filtering -d:chronicles_log_level=TRACE \
  --hints:off \
  storage.nim
set +x
ls -la build/storage
file build/storage
