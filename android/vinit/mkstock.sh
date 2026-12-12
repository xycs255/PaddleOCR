#!/bin/bash
# 做「原厂」init_boot.img：安卓 boot 镜像 v4，ramdisk（lz4 legacy）里只有一个 /init → vinit 的符号链接。
#
# vinit 本体不放在这里，而是每次开机由 App（bootloader）从 APK 里取出来，拼在 init_boot 的 ramdisk 前面
# 交给内核。这样：
#   - App 升级后 vinit 跟着更新，不管 init_boot 有没有被 KernelSU 修补过；
#   - KernelSU 的 ksud 修补时把 /init 改名 /init.real（还是指向 vinit 的链接），换上 ksuinit + kernelsu.ko，
#     ksuinit 加载完模块再执行 /init.real，就到了 vinit。
#
# 用法：mkstock.sh <输出 init_boot.img>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir "$T/root" && ln -s vinit "$T/root/init"
(cd "$T/root" && find . -mindepth 1 | cpio -o -H newc --owner=0:0 2>/dev/null) > "$T/ramdisk.cpio"
python3 "$HERE/../tools/mkinitboot.py" "$T/ramdisk.cpio" "$1"
