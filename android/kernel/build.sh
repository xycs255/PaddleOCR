#!/bin/bash
# 编译「能跑安卓」的用户态内核：UML arm64 默认配置 + android.config（binder、SELinux、4K 页……）。
#
#   build.sh glibc    普通 arm64 Linux 版（云端 QEMU 模拟机里测）→ ../.work/linux-android-glibc
#   build.sh bionic   手机版（NDK + bionic 静态链接）            → ../.work/linux-android-bionic
#   KSU=lkm build.sh …  内核开模块支持（linux-android-<flavor>-lkm），各家 KernelSU 编成 kernelsu.ko（ksu-<flavor>/）；
#                       KSU=0 不要 KernelSU；默认 KSU=1 是编进内核
#   build.sh test     云端测试版：glibc + cloud-test.config（单核、时间旅行）→ ../.work/linux-android-test
#
# 源码和补丁与 bench/uml/build.sh 共用（同一个钉住的提交、同一组 patches/*.patch）。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UML="$HERE/../../bench/uml"
SRC="${UML_WORK:-$UML/.work}/src"
OUT="$HERE/../.work"
REPO=https://github.com/zalexdev/linux-um-arm64.git
COMMIT=32e5e10b81d8
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
STUB="STUB_EXE_LDFLAGS=-fuse-ld=lld -Wl,-n -Wl,--no-rosegment -static"
flavor="${1:-glibc}"
mkdir -p "$OUT"

if [ ! -d "$SRC/.git" ]; then
  git init -q "$SRC"
  git -C "$SRC" remote add origin "$REPO"
fi
if [ "$(git -C "$SRC" rev-parse --short=12 HEAD 2>/dev/null)" != "$COMMIT" ]; then
  git -C "$SRC" fetch -q --depth 1 origin um-arm64
  git -C "$SRC" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$SRC" rev-parse --short=12 HEAD)" = "$COMMIT" || { echo "分支已更新，和钉住的提交不同"; exit 1; }
git -C "$SRC" checkout -q -- . && git -C "$SRC" clean -fdq  # 补丁会新建文件，先清掉上次的
for p in "$UML"/patches/*.patch; do git -C "$SRC" apply "$p"; done
# KernelSU（KSU=0 不要）：拷进 drivers/kernelsu 并打 UML 移植补丁，见 ksu/setup.sh
KSUVER=()
if [ "${KSU:-1}" = 1 ]; then
  KSUVER=("$("$HERE/ksu/setup.sh" "$SRC" "${UML_WORK:-$UML/.work}")")
fi

frags="$HERE/android.config"
case "$flavor" in
  glibc)  triple=aarch64-linux-gnu; llvm=1; strip=llvm-strip ;;
  test)   triple=aarch64-linux-gnu; llvm=1; strip=llvm-strip; frags="$frags $HERE/cloud-test.config" ;;
  bionic) triple=aarch64-linux-android30; llvm="$NB/"; strip="$NB/llvm-strip" ;;
  *) echo "用法：$0 glibc|bionic|test"; exit 1 ;;
esac
case "${KSU:-1}" in
  1)   frags="$frags $HERE/ksu/ksu.config" ;;   # 编进内核
  lkm) frags="$frags $HERE/ksu/lkm.config" ;;   # 编成 kernelsu.ko
esac
sfx=""; [ "${KSU:-1}" = lkm ] && sfx=-lkm
B="${UML_WORK:-$UML/.work}/android-$flavor$sfx"
kmake() { make -C "$SRC" O="$B" ARCH=um SUBARCH=arm64 LLVM="$llvm" CLANG_TARGET_FLAGS_arm64="$triple" "$STUB" "${KSUVER[@]}" "$@"; }

kmake defconfig >/dev/null
"$SRC/scripts/kconfig/merge_config.sh" -m -O "$B" "$B/.config" $frags >/dev/null
[ "$flavor" = bionic ] && "$SRC/scripts/config" --file "$B/.config" -e STATIC_LINK
kmake olddefconfig >/dev/null

# 片段里要的选项，olddefconfig 之后还在不在（依赖不满足会被悄悄丢掉）
missing=0
while IFS= read -r line; do
  case "$line" in CONFIG_*=*) ;; *) continue ;; esac
  grep -qxF "$line" "$B/.config" || { echo "未生效：$line"; missing=1; }
done < <(cat $frags)
[ $missing = 0 ] || echo "（以上选项在 UML 上不可用或依赖不满足，见 android.config 注释）"

kmake -j"$(nproc)"
"$strip" -o "$OUT/linux-android-$flavor$sfx" "$B/linux"
ls -l "$OUT/linux-android-$flavor$sfx"
# LKM：各家 KernelSU 的 kernelsu.ko（树外模块，见 ksu/family.sh）→ ../.work/ksu-<flavor>/kernelsu-<家族>.ko
if [ "${KSU:-1}" = lkm ]; then
  mkdir -p "$OUT/ksu-$flavor"
  for fam in ${KSU_FAMILIES:-official nova}; do
    "$HERE/ksu/family.sh" "$fam" "$SRC" "$B" "${UML_WORK:-$UML/.work}" "$OUT/ksu-$flavor/kernelsu-$fam.ko" \
      ARCH=um SUBARCH=arm64 LLVM="$llvm" CLANG_TARGET_FLAGS_arm64="$triple" "$STUB" -j"$(nproc)"
    "$strip" --strip-debug "$OUT/ksu-$flavor/kernelsu-$fam.ko"
  done
  ls -l "$OUT/ksu-$flavor"
fi
