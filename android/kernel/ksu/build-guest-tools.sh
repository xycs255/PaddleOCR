#!/bin/bash
# 云端回归用的两个客户机小程序，都不依赖 libc（直接发系统调用），编出来几 KB：
#   ksutest   kernel/ksu/ksutest.c      读 KSU 版本；ksutest su 以 shell（uid 2000）身份 ioctl GRANT_ROOT
#   kpmtest   kernel/kp/test/kpmtest.c  KPM 加载、卸载、查询（走和 SukiSU 管理器同一个 ioctl）
# 用法：build-guest-tools.sh <输出目录>  → <输出目录>/ksutest、kpmtest
# 开机后经 SHARE=<目录>（虚拟机里 mount -t hostfs none /mnt/vmshare）拿进去，tools/c3-ksu.sh 就是这么做的。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=$1
mkdir -p "$OUT"
for t in "$HERE/ksutest.c" "$HERE/../kp/test/kpmtest.c"; do
  n=$(basename "$t" .c)
  clang --target=aarch64-linux-gnu -nostdlib -static -Os -fno-stack-protector -fuse-ld=lld -Wall -o "$OUT/$n" "$t"
  llvm-strip "$OUT/$n" 2>/dev/null || true
done
ls -l "$OUT/ksutest" "$OUT/kpmtest"
