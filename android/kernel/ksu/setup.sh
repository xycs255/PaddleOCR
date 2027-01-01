#!/bin/bash
# 把 KernelSU 放进 UML 内核源码树：drivers/kernelsu，再打上 UML 移植补丁。
#
#   setup.sh <内核源码目录> <工作目录>
#
# KernelSU 钉在正式版 v3.3.2（和 GitHub Releases 上的管理器 App 同一版），
# 内核里报的版本号 = 30000 + 这个提交的提交数（和官方 Kbuild 的算法一样）。
#
# uml.patch 做的事（详见补丁里的注释）：
#   - Kconfig：UML 没有 kprobes，改成 depends on (KPROBES || UML)
#   - hook/um/：UML 的系统调用表是六参数的 sys_*，不是 pt_regs 包装；
#     这里做一层转接，KSU 其余代码照旧按 pt_regs 写
#   - include/ksu_arch.h：UML 的寄存器在 regs.gp[HOST_*]
#   - reboot 的 kprobe 改成直接挂 reboot 系统调用；开机按音量键进安全模式的 kprobe 先不要
#   - runtime/boot_event.c、supercall/dispatch.c：到桌面后，模块的脚本和 ksud 进后台组（内核的 um_fifo_ui=1 才做）
#   - include/util.h：内核里直接调系统调用，UML 版直接传参数
# 另外 include/arch.h 改名 ksu_arch.h：UML 自己有个 arch.h（arch/um/include/shared），
# 头文件搜索路径排在前面，会被它顶掉。
set -euo pipefail
SRC=$1 WORK=$2
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO=https://github.com/tiann/KernelSU.git
TAG=v3.3.2
COMMIT=fdd2012
VERSION=32767   # 30000 + git rev-list --count v3.3.2
K="$WORK/KernelSU"

if [ "$(git -C "$K" rev-parse --short=7 HEAD 2>/dev/null)" != "$COMMIT" ]; then
  rm -rf "$K"
  git clone -q --depth 1 --branch "$TAG" "$REPO" "$K"
fi
test "$(git -C "$K" rev-parse --short=7 HEAD)" = "$COMMIT" || { echo "KernelSU $TAG 不是钉住的提交 $COMMIT"; exit 1; }

D="$SRC/drivers/kernelsu"
rm -rf "$D"
cp -r "$K/kernel" "$D"
rm -rf "$D/tools" "$D/include/uapi"
cp -r "$K/uapi" "$D/include/uapi"          # 原来是指向 ../../uapi 的软链接
mv "$D/include/arch.h" "$D/include/ksu_arch.h"
grep -rl '"arch.h"' "$D" | xargs sed -i 's/"arch.h"/"ksu_arch.h"/'
patch -s -p1 -d "$D" < "$HERE/uml.patch"

grep -q kernelsu "$SRC/drivers/Makefile" || printf '\nobj-$(CONFIG_KSU) += kernelsu/\n' >> "$SRC/drivers/Makefile"
grep -q 'drivers/kernelsu/Kconfig' "$SRC/drivers/Kconfig" || sed -i '/^endmenu/i source "drivers/kernelsu/Kconfig"' "$SRC/drivers/Kconfig"
echo "KSU_VERSION_PINNED=$VERSION"
