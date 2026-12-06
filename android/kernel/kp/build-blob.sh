#!/bin/bash
# 把 KernelPatch（SukiSU 的分支）编成一个独立的目标文件 kp_blob.o，链接进 UML 内核。
#
#   build-blob.sh <工作目录> <输出 kp_blob.o>
#
# KP 用自己的头文件（不是 Linux 的）、按自己的编译选项编译，所以不走内核的 Kbuild：这里直接用
# aarch64-linux-gnu-gcc（和 KP 官方 CI 一样是 gcc），部分链接（ld -r）成一个 .o，再给所有符号加 kpumlkp_
# 前缀，免得和内核同名（KP 里有 printk、kallsyms_lookup_name、memcpy……）。
# 内核那边只调两个入口：kpumlkp_kpuml_entry、kpumlkp_kpuml_sukisu_call（见 kpuml_abi.h）。
#
# 编完检查两件事：没有未定义符号；代码里没有 UML（宿主用户态）执行不了的特权指令。
set -euo pipefail
WORK=$1 OUT=$2
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO=https://github.com/SukiSU-Ultra/SukiSU_KernelPatch_patch.git
COMMIT=1c5b608916357ac86a94cc736e235db1fac4a29d
CROSS=${KP_CROSS:-aarch64-linux-gnu-}
K="$WORK/kp-sukisu-src"

if [ "$(git -C "$K" rev-parse HEAD 2>/dev/null)" != "$COMMIT" ]; then
  rm -rf "$K"
  git init -q "$K"
  git -C "$K" remote add origin "$REPO"
  git -C "$K" fetch -q --depth 1 origin "$COMMIT"
  git -C "$K" checkout -q --detach FETCH_HEAD
fi

B="$WORK/kp-build"
rm -rf "$B"
cp -r "$K/kernel" "$B"
cp "$K/version" "$WORK/kp-version"
patch -s -p2 -d "$B" < "$HERE/patches/kp-uml.patch"
cp "$HERE/kpside/"*.c "$B/"
cp "$HERE/kpuml_abi.h" "$B/include/"

# version 文件是 #define MAJOR 0 这种格式
MAJOR=$(awk '$2=="MAJOR"{print $3}' "$WORK/kp-version")
MINOR=$(awk '$2=="MINOR"{print $3}' "$WORK/kp-version")
PATCH=$(awk '$2=="PATCH"{print $3}' "$WORK/kp-version")
CFLAGS=(-Wall -Wno-unused-function -fno-builtin -std=gnu11 -nostdinc -mgeneral-regs-only -ffixed-x18 -O2
  -fno-pie -fno-pic -fno-stack-protector -fno-asynchronous-unwind-tables -fno-unwind-tables
  -mbranch-protection=none -fno-common -DANDROID -DKPUML
  -DKP_MAJOR="$MAJOR" -DKP_MINOR="$MINOR" -DKP_PATCH="$PATCH"
  -I"$B" -I"$B/include" -I"$B/patch/include" -I"$B/linux" -I"$B/linux/include"
  -I"$B/linux/arch/arm64/include" -I"$B/linux/tools/arch/arm64/include")

# 用到的 KP 源文件。不要的：start/setup/map/hotpatch/cache（真机开机和改页表，换成 uml_start.c）、
# patch.c（真机的初始化顺序）、android/ selinux_* accctl secpass sucompat user_event test（APatch 的 root、
# SELinux 改写，SukiSU 只用 KP 的 KPM 部分）、sukisu.c（被 uml_start.c 直接 include）
SRCS=(base/hook.c base/fphook.c base/hmem.c base/tlsf.c base/symbol.c base/baselib.c base/predata.c
  base/sha256.c base/log.c base/puff/puff.c base/puff/setjmp_aarch64.S
  patch/common/syscall.c patch/common/sysname.c patch/common/kstorage.c patch/common/taskob.c
  patch/common/kp_spinlock.c patch/common/utils.c
  patch/module/module.c patch/module/relo.c patch/module/insn.c
  patch/ksyms/libs.c patch/ksyms/misc.c patch/ksyms/task_cred.c patch/ksyms/execv.c
  uml_start.c uml_entry.c)
OBJS=()
for s in "${SRCS[@]}"; do
  o="$B/${s%.*}.o"
  extra=()
  case "$s" in
    base/sha256.c) extra=(-O0) ;;
    base/puff/puff.c) extra=(-DINFLATE_ALLOW_INVALID_DISTANCE_TOOFAR_ARRR) ;;
  esac
  "${CROSS}gcc" "${CFLAGS[@]}" "${extra[@]}" -c -o "$o" "$B/$s"
  OBJS+=("$o")
done

# ctype 之类的 inline 函数在好几个 .o 里各有一份（gnu11 的 inline 语义），内容相同，允许重复
"${CROSS}ld" -r -z muldefs -T "$HERE/blob.lds" -o "$B/kp-r.o" "${OBJS[@]}"

undef=$("${CROSS}nm" -u "$B/kp-r.o" | awk '{print $2}')
if [ -n "$undef" ]; then echo "kp_blob 有未定义符号：$undef"; exit 1; fi

# 特权指令检查：EL1 系统寄存器（op0=3、op1≠3、CRn≠0）的 mrs/msr、tlbi、ic iallu、msr daif*。
# 允许的：task_cred.c 里真机专用的几个函数（启发式找偏移、MTE 探测；UML 上不调用，偏移由内核直接给）
"${CROSS}objdump" -d --no-show-raw-insn "$B/kp-r.o" > "$B/kp-r.dis"
bad=$(awk '
  /^[0-9a-f]+ <.*>:$/ { fn=$2; next }
  /\t(mrs|msr)\t/ || /\ttlbi\t/ || /\tic\tiallu/ {
    if ($0 ~ /(sp_el0|daif|sctlr_el1|ttbr|tcr_el|currentel|pan|vbar|mair|tpidr_el1|elr_el|spsr_el|esr_el|far_el|id_aa64pfr1_el1)/ || $0 ~ /tlbi|iallu/) {
      if (fn !~ /<(resolve_current|resolve_cred_offset|live_cred_scan_len|mte_tag_access_enabled|mte_alloc_tag)>:/) print fn " " $0
    }
  }' "$B/kp-r.dis")
if [ -n "$bad" ]; then echo "kp_blob 里有 UML 执行不了的特权指令："; echo "$bad"; exit 1; fi

"${CROSS}objcopy" --prefix-symbols=kpumlkp_ "$B/kp-r.o" "$OUT"
echo "kp_blob：$(stat -c %s "$OUT") 字节，KP $MAJOR.$MINOR.$PATCH（$COMMIT）"
