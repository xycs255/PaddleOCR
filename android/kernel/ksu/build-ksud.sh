#!/bin/bash
# 各家 KernelSU 的 ksud（源码里的 userspace/ksud，Rust）编成客户机（安卓 arm64）里能跑的程序，云端回归（tools/c3-ksu.sh）用：
# 模块安装（ksud module install）、直接安装（ksud boot-patch --flash）、后加载（ksud insmod）、ksud debug …
# 目标是 aarch64-linux-android（bionic，动态链接，用 NDK 链接），和管理器 APK 里带的 ksud 同一个目标，
# 放进虚拟机的安卓里直接跑（/data/local/tmp）。为什么不做成 musl 静态的（ksuinit 是那样编的，见 build-ksuinit.sh）：
# ksud 的 main.rs 把 cli、module、metamodule、su、late_load 等都放在 cfg(target_os = "android") 里，
# 非安卓目标只剩 cli_non_android（修补 boot 镜像之类），没有模块和后加载，测不了清单里的大部分项。
# 源码用 family.sh 钉住的同一份（编 kernelsu.ko 时检出的 ksu-src-<家族>），依赖在 ~/.cargo 里缓存过的话可以离线编。
# 用法：build-ksud.sh <输出目录>  → <输出目录>/ksud-official、ksud-nova（FAMILIES="official" 只编一家）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=$(realpath -m "$1")
UML_WORK="${UML_WORK:-$HERE/../../../bench/uml/.work}"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
T=aarch64-linux-android
rustup target add $T >/dev/null 2>&1 || true
export ANDROID_NDK_HOME="$NDK" ANDROID_NDK_ROOT="$NDK"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NB/${T}30-clang"
export CC_aarch64_linux_android="$NB/${T}30-clang" AR_aarch64_linux_android="$NB/llvm-ar"
# bindgen（build.rs 把 ksu_uapi.h 转成 Rust）按目标的 NDK sysroot 找头文件
export BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android="--sysroot=$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot --target=${T}30"
mkdir -p "$OUT"
for fam in ${FAMILIES:-official nova}; do
  K="$UML_WORK/ksu-src-$fam"
  [ -d "$K/userspace/ksud" ] || { echo "没有 $K（先跑 KSU=lkm kernel/build.sh）"; exit 1; }
  # 版本号：build.rs 用 git rev-list --count，源码是浅克隆（--depth 1）时数出来是 1，
  # 所以 ksud 报的版本不是管理器那个（官方 32680、Nova 30000），只影响 ksud 的 -V 输出，和内核无关
  (cd "$K" && cargo build -q --release -p ksud --target $T ${CARGO_ARGS:-})
  cp "$K/target/$T/release/ksud" "$OUT/ksud-$fam"
  ls -l "$OUT/ksud-$fam"
done
