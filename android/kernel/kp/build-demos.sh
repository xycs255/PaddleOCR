#!/bin/bash
# 编 KernelPatch 自带的示例 KPM（kpms/demo-*），放到 <输出目录>/demo-<名字>.kpm。
# 用 build-blob.sh 拉下来的同一份源码（钉住的提交），按真机 arm64 编——KPM 本来就是这么编的，
# 加载时 KP（kpside/uml_entry.c）把里面 UML 执行不了的特权指令改成跳板。
#   build-demos.sh <输出目录>
set -euo pipefail
OUT=$1
HERE="$(cd "$(dirname "$0")" && pwd)"
UML="$HERE/../../../bench/uml"
K="${UML_WORK:-$UML/.work}/kp-sukisu-src"
CROSS=${KP_CROSS:-aarch64-linux-gnu-}
[ -d "$K/kpms" ] || { echo "没有 $K（先 KSU=lkm kernel/build.sh 一次）"; exit 1; }
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
mkdir -p "$OUT"
for d in hello syscallhook inlinehook kconfig; do
  cp -r "$K/kpms/demo-$d" "$T/"
  make -s -C "$T/demo-$d" TARGET_COMPILE="$CROSS" KP_DIR="$K" CFLAGS="-fno-pic -fno-pie" >/dev/null
  cp "$T/demo-$d/"*.kpm "$OUT/demo-$d.kpm"
done
ls -l "$OUT"/demo-*.kpm
