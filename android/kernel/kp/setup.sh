#!/bin/bash
# 把 KernelPatch（SukiSU 分支，给 SukiSU 管理器提供 KPM）放进 UML 内核源码树：drivers/kpuml。
#
#   setup.sh <内核源码目录> <工作目录>
#
# KP 本体用它自己的头文件单独编译（build-blob.sh → kp_blob.o_shipped），内核这边只有 kpuml.c 一个文件。
set -euo pipefail
SRC=$1 WORK=$2
HERE="$(cd "$(dirname "$0")" && pwd)"
D="$SRC/drivers/kpuml"
rm -rf "$D"
mkdir -p "$D"
"$HERE/build-blob.sh" "$WORK" "$D/kp_blob.o_shipped" >&2
cp "$HERE/kernel/kpuml.c" "$HERE/kernel/Makefile" "$HERE/kernel/Kconfig" "$HERE/kpuml_abi.h" "$D/"
grep -q kpuml "$SRC/drivers/Makefile" || printf '\nobj-$(CONFIG_KPUML) += kpuml/\n' >> "$SRC/drivers/Makefile"
grep -q 'drivers/kpuml/Kconfig' "$SRC/drivers/Kconfig" || sed -i '/^endmenu/i source "drivers/kpuml/Kconfig"' "$SRC/drivers/Kconfig"
# KP 的内存池要紧挨内核（KPM 用 BL 直接调 KP），只能在 setup_arch 里物理内存刚建好时从 memblock 预留，见 kpuml.c
U="$SRC/arch/um/kernel/um_arch.c"
grep -q kpuml_reserve_pool "$U" || sed -i '/^\tsetup_physmem(uml_physmem, uml_reserved, physmem_size);$/a\
#ifdef CONFIG_KPUML\
\t{ extern void kpuml_reserve_pool(void); kpuml_reserve_pool(); }\
#endif' "$U"
grep -q kpuml_reserve_pool "$U" || { echo "um_arch.c 里没找到 setup_physmem，没法挂 kpuml_reserve_pool"; exit 1; }
