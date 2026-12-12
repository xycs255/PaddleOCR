#!/bin/bash
# 云端 KernelSU 清单（tools/c3-ksu.sh）要用的东西一次备齐，放进 <工具箱目录>（默认 android/.work/ksu-testkit）：
#   share/    客户机里用的（c3-ksu.sh 的 SHARE，客户机里 mount -t hostfs none /mnt/vmshare 看到）：
#             ksutest、kpmtest              build-guest-tools.sh
#             ksud-official、ksud-nova      build-ksud.sh（aarch64-linux-android，bionic 动态）
#             kernelsu-<家族>.ko            LKM 内核（KSU=lkm kernel/build.sh glibc）的产物 android/.work/ksu-glibc/
#             demo-*.kpm                    ../kp/build-demos.sh
#             ksu-test-meta.zip、ksu-test-mod.zip  make-test-modules.sh
#   initboot/ init_boot-official.img、init_boot-nova.img   make-initboot.sh（用上面这批 .ko 和 android/.work/ksuinit/）
# 用法：make-testkit.sh [工具箱目录]
#   环境变量 KO_DIR=<目录> 换一个放 kernelsu-*.ko 的地方（默认 android/.work/ksu-glibc）；SKIP_KSUD=1 不重编 ksud（已经有就跳过）
# .ko 和内核要是同一次编的：重编 LKM 内核后要重跑这个脚本（init_boot 里嵌着 .ko）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
A="$HERE/../.."
KIT=$(realpath -m "${1:-$A/.work/ksu-testkit}")
KO="${KO_DIR:-$A/.work/ksu-glibc}"
for f in official nova; do [ -f "$KO/kernelsu-$f.ko" ] || { echo "没有 $KO/kernelsu-$f.ko（先 KSU=lkm kernel/build.sh glibc）"; exit 1; }; done
mkdir -p "$KIT/share" "$KIT/initboot"
"$HERE/build-guest-tools.sh" "$KIT/share"
# ksud：每家一个，编一次要几分钟（有缓存就快），已经在就不重编
for fam in official nova; do
  [ -n "${SKIP_KSUD:-}" ] && [ -x "$KIT/share/ksud-$fam" ] && continue
  FAMILIES=$fam "$HERE/build-ksud.sh" "$KIT/share"
done
"$A/kernel/kp/build-demos.sh" "$KIT/share"
"$HERE/make-test-modules.sh" "$KIT/share"
cp "$KO"/kernelsu-official.ko "$KO"/kernelsu-nova.ko "$KIT/share/"
"$HERE/make-initboot.sh" "$KO" "$KIT/initboot"
( cd "$KIT" && md5sum share/* initboot/* > MD5SUMS )
echo "工具箱 $KIT"; du -sh "$KIT/share" "$KIT/initboot"
