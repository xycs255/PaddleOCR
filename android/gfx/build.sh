#!/bin/bash
# 编 vmgfx（gfxstream 主机端渲染器 + goldfish pipe 服务）。
#   build.sh host      云端测试用的独立程序 → ../.work/gfx/build-host/vmgfx（要 Mesa：libegl1 libgles2）
#   build.sh android   手机用的 libvmgfx.so → ../.work/gfx/libvmgfx.so
# gfxstream 源码钉在下面的提交，打上 gfxstream-android.patch（CMake 支持「安卓做主机」：不用 X11）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
W="$HERE/../.work/gfx"
SRC="$W/gfxstream"
COMMIT=95b2b38aaa180475147dc07344eb378adb21874a
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
mode="${1:-android}"
mkdir -p "$W"

if [ ! -d "$SRC/.git" ]; then
  git init -q "$SRC"
  git -C "$SRC" remote add origin https://github.com/google/gfxstream.git
fi
if [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null)" != "$COMMIT" ]; then
  git -C "$SRC" fetch -q --depth 1 origin "$COMMIT"
  git -C "$SRC" checkout -q --detach FETCH_HEAD
fi
git -C "$SRC" checkout -q -- . && git -C "$SRC" clean -fdq
git -C "$SRC" apply "$HERE/gfxstream-android.patch"

case "$mode" in
  host)
    cmake -S "$HERE" -B "$W/build-host" -G Ninja -DCMAKE_BUILD_TYPE=Release -DGFXSTREAM_SRC="$SRC" -DVMGFX_MAIN=ON -Wno-dev >/dev/null
    ninja -C "$W/build-host" vmgfx
    ls -l "$W/build-host/vmgfx" ;;
  android)
    cmake -S "$HERE" -B "$W/build-android" -G Ninja -DCMAKE_BUILD_TYPE=Release -DGFXSTREAM_SRC="$SRC" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -Wno-dev >/dev/null
    ninja -C "$W/build-android" vmgfx
    "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" -o "$W/libvmgfx.so" "$W/build-android/libvmgfx.so"
    ls -l "$W/libvmgfx.so" ;;
  *) echo "用法：$0 host|android"; exit 1 ;;
esac
