#!/bin/bash
# 把「虚拟安卓」需要的东西放进测试 App（bench/android，都不进 git）：
#   app/src/uml/jniLibs/arm64-v8a/libumlandroid.so   手机版安卓内核（bionic 静态链接，android.config）
#   app/src/uml/jniLibs/arm64-v8a/libvmgfx.so        图形渲染器（gfxstream，用手机 GPU，见 gfx/）
#   app/src/uml/jniLibs/arm64-v8a/libvmnet.so        网络（用户态 NAT，子进程运行，见 net/）
#   app/src/uml/assets/vinit.cpio                    第一阶段启动程序（initramfs）
# 系统镜像不打包：App 里从 Google 官方地址下载后在手机上拆。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../bench/android/app/src/uml"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p "$APP/jniLibs/arm64-v8a" "$APP/assets" "$HERE/.work"

"$HERE/kernel/build.sh" bionic
cp "$HERE/.work/linux-android-bionic" "$APP/jniLibs/arm64-v8a/libumlandroid.so"

"$HERE/gfx/build.sh" android
cp "$HERE/.work/gfx/libvmgfx.so" "$APP/jniLibs/arm64-v8a/libvmgfx.so"

"$HERE/net/build.sh"
cp "$HERE/.work/vmnet" "$APP/jniLibs/arm64-v8a/libvmnet.so"

R="$HERE/.work/vinitroot-bionic"; rm -rf "$R" && mkdir -p "$R"
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -s -o "$R/init" "$HERE/vinit/vinit.c"
(cd "$R" && find . | cpio -o -H newc 2>/dev/null) > "$APP/assets/vinit.cpio"
ls -l "$APP/jniLibs/arm64-v8a/libumlandroid.so" "$APP/jniLibs/arm64-v8a/libvmgfx.so" "$APP/jniLibs/arm64-v8a/libvmnet.so" "$APP/assets/vinit.cpio"
