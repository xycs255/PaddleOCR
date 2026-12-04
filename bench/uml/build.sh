#!/bin/bash
# 编译「用户态内核」（Linux 当普通进程跑，arm64）和一个最小的虚拟机系统，放进测试 App。
#
# 内核暂时用第三方的 arm64 UML 移植（zalexdev/linux-um-arm64，基于 Linux 7.2-rc4），钉在验证过的提交上。
# 输出（都不进 git）：
#   ../android/app/src/uml/jniLibs/arm64-v8a/libuml.so   安卓版内核（bionic 静态链接）
#   ../android/app/src/uml/assets/guest.ext4.gz           虚拟机磁盘：busybox + vmbench + 启动脚本
#   out/linux-glibc                                       普通 arm64 Linux 版内核（云端模拟测试用）
#
# 需要：clang/lld、Android NDK、aarch64 glibc 交叉库（libc6-dev-arm64-cross）、busybox-static 的 arm64 包、mkfs.ext4。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-$HERE/.work}"
REPO=https://github.com/zalexdev/linux-um-arm64.git
COMMIT=32e5e10b81d8   # um-arm64 分支，2026-10-17
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
APP="$HERE/../android/app/src/uml"
STUB="STUB_EXE_LDFLAGS=-fuse-ld=lld -Wl,-n -Wl,--no-rosegment -static"  # 让 stub 也用 lld 链接
mkdir -p "$WORK" "$HERE/out" "$APP/jniLibs/arm64-v8a" "$APP/assets"

# 1. 源码（浅克隆到固定提交）
if [ ! -d "$WORK/src/.git" ]; then
  git init -q "$WORK/src"
  git -C "$WORK/src" remote add origin "$REPO"
fi
if [ "$(git -C "$WORK/src" rev-parse --short=12 HEAD 2>/dev/null)" != "$COMMIT" ]; then
  git -C "$WORK/src" fetch -q --depth 1 origin um-arm64
  git -C "$WORK/src" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$WORK/src" rev-parse --short=12 HEAD)" = "$COMMIT" || { echo "分支已更新，和钉住的提交不同，请核对后改 COMMIT"; exit 1; }

# 我们自己的补丁（patches/*.patch），每次从干净的源码重新打
git -C "$WORK/src" checkout -q -- . && git -C "$WORK/src" clean -fdq  # 补丁会新建文件，先清掉上次的
for p in "$HERE"/patches/*.patch; do git -C "$WORK/src" apply "$p"; done

kmake() {  # kmake <输出目录> <目标三元组> <LLVM 前缀> 参数…
  local out=$1 triple=$2 llvm=$3; shift 3
  make -C "$WORK/src" O="$out" ARCH=um SUBARCH=arm64 LLVM="$llvm" CLANG_TARGET_FLAGS_arm64="$triple" "$STUB" "$@"
}

# 2. glibc 版（云端 arm64 模拟机里测）
kmake "$WORK/glibc" aarch64-linux-gnu 1 defconfig >/dev/null
kmake "$WORK/glibc" aarch64-linux-gnu 1 -j"$(nproc)"
llvm-strip -o "$HERE/out/linux-glibc" "$WORK/glibc/linux"

# 3. 安卓版：NDK clang + bionic，静态链接（安卓没有 glibc 的动态链接器）。memfd_create 要 API 30 的头文件
kmake "$WORK/bionic" aarch64-linux-android30 "$NB/" defconfig >/dev/null
"$WORK/src/scripts/config" --file "$WORK/bionic/.config" -e STATIC_LINK
kmake "$WORK/bionic" aarch64-linux-android30 "$NB/" olddefconfig >/dev/null
kmake "$WORK/bionic" aarch64-linux-android30 "$NB/" -j"$(nproc)"
"$NB/llvm-strip" -o "$APP/jniLibs/arm64-v8a/libuml.so" "$WORK/bionic/linux"

# 4. 虚拟机磁盘：busybox（Ubuntu 的 busybox-static arm64 包）+ vmbench（glibc 静态）+ 启动脚本
BB="${BUSYBOX:-$WORK/busybox}"
if [ ! -x "$BB" ]; then
  curl -fsS -o "$WORK/Packages.gz" http://ports.ubuntu.com/ubuntu-ports/dists/noble-updates/main/binary-arm64/Packages.gz
  deb=$(gunzip -c "$WORK/Packages.gz" | awk '/^Package: busybox-static$/{f=1} f&&/^Filename:/&&!d{print $2; d=1}')
  curl -fsSL -o "$WORK/busybox.deb" "http://ports.ubuntu.com/ubuntu-ports/$deb"
  rm -rf "$WORK/bbx" && dpkg-deb -x "$WORK/busybox.deb" "$WORK/bbx" && cp "$WORK/bbx/usr/bin/busybox" "$BB"
fi
R="$WORK/guest"
rm -rf "$R" && mkdir -p "$R"/{bin,sbin,proc,sys,dev,tmp,etc,root}
cp "$BB" "$R/bin/busybox"
for a in sh mount umount echo cat ls uname poweroff sleep date dmesg ps free mkdir head; do ln -s busybox "$R/bin/$a"; done
clang --target=aarch64-linux-gnu --sysroot=/usr/aarch64-linux-gnu -fuse-ld=lld -static -O2 \
  -L/usr/lib/gcc-cross/aarch64-linux-gnu/13 -B/usr/lib/gcc-cross/aarch64-linux-gnu/13 \
  -Wno-missing-field-initializers -o "$R/bin/vmbench" "$HERE/../native/vmbench.c" -lpthread
install -m 755 "$HERE/ginit" "$R/sbin/ginit"
rm -f "$WORK/guest.ext4"
mkfs.ext4 -q -E lazy_itable_init=0,lazy_journal_init=0 -d "$R" "$WORK/guest.ext4" 32M
gzip -9 -c "$WORK/guest.ext4" > "$APP/assets/guest.ext4.gz"
cp "$WORK/guest.ext4" "$HERE/out/guest.ext4"
ls -la "$APP/jniLibs/arm64-v8a/libuml.so" "$APP/assets/guest.ext4.gz" "$HERE/out/linux-glibc"
