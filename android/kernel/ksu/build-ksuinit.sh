#!/bin/bash
# 各家 KernelSU 的 ksuinit（源码里的 userspace/ksuinit，Rust）静态编成 arm64 程序，给 App「一键修补」用：
# App 自己把 init_boot 改成 /init = ksuinit、/init.real → vinit、/kernelsu.ko（见 BootLoader.patchKsu），不用进管理器。
# 源码用 family.sh 钉住的同一份（编 kernelsu.ko 时检出的 ksu-src-<家族>）。musl 目标 + rust 自带的 lld 和 musl，
# 不用 NDK（NDK 30 的 libc.a 里带了一份 Rust std，静态链接时符号冲突）。
# 用法：build-ksuinit.sh <输出目录>  → <输出目录>/ksuinit-official、ksuinit-nova
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=$1
UML_WORK="${UML_WORK:-$HERE/../../../bench/uml/.work}"
rustup target add aarch64-unknown-linux-musl >/dev/null 2>&1 || true
export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER=rust-lld
export RUSTFLAGS="-C linker-flavor=ld.lld -C link-self-contained=yes -C target-feature=+crt-static"
mkdir -p "$OUT"
for fam in official nova; do
  K="$UML_WORK/ksu-src-$fam"
  [ -d "$K/userspace/ksuinit" ] || { echo "没有 $K（先跑 KSU=lkm kernel/build.sh）"; exit 1; }
  (cd "$K" && cargo build -q --release -p ksuinit --target aarch64-unknown-linux-musl)
  cp "$K/target/aarch64-unknown-linux-musl/release/ksuinit" "$OUT/ksuinit-$fam"
done
