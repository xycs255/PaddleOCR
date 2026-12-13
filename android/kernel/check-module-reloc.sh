#!/bin/bash
# 静态检查：每个 kernelsu-*.ko（和示例 .kpm）的每条重定位，在 UML 内核给它的模块地址上放不放得下。
# 不启动 UML/QEMU，不加载任何东西，也不重新编内核：读已有的编译产物。
#
#   check-module-reloc.sh [选项]
#     --layout auto|patched|classic|unpatched|both   auto（默认）：看内核本身带不带补丁 0073（System.map 里有没有 um_modwin_start），带了就查「同址布局」和「经典布局」两行（经典布局：内存 > 4000 MB 才有窗口）；
#                                            both：补丁后的两个布局当「闸门」，补丁前的布局当「对照」（大内存必须失败，否则检查器看不见这个 bug）
#     --mem "2048 3776 10240"                客户内存（MiB，可带 M）；默认 2048 3776 4000 4088 10240 11776 15360 32768 61440
#     --map FILE  --image FILE  --ko "a.ko b.ko"  --kpm "a.kpm"  --src DIR   覆盖默认位置
#     -v                                     每个模块多打一行（重定位类型计数、PLT 数）
#     其余参数原样交给 check-module-relocs.py（--base 0x… / --find-limit / --min-slack N / --slack N）
#
# 默认位置（和 build.sh 一致，KSU=lkm build.sh bionic 的产物）：
#   System.map   bench/uml/.work/android-bionic-lkm/System.map
#   内核镜像      bench/uml/.work/android-bionic-lkm/linux        （校验它和 System.map 是同一次编译）
#   .ko          android/.work/ksu-bionic/kernelsu-*.ko  和  bench/android/app/src/uml/assets/ksu/*.{ko,kpm}（内容相同的只查一份）
#   内核源码      bench/uml/.work/src                              （校验检查器里的布局常数没和源码脱节）
# 退出码：0 全部放得下；1 有溢出；2 输入不对/常数脱节/System.map 和源码不是同一个补丁状态；3 对照没失败。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
UML="$HERE/../../bench/uml"
W="${UML_WORK:-$UML/.work}"
OUT="$HERE/../.work"
B="$W/android-bionic-lkm"
MAP="$B/System.map"; IMAGE=""; SRC="$W/src"
[ -f "$B/linux" ] && IMAGE="$B/linux"
KOS=""; KPMS=""; MEM="2048 3776 4000 4088 10240 11776 15360 32768 61440"; LAYOUT=auto; EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --layout) LAYOUT="$2"; shift 2 ;;
    --mem)    MEM="$2"; shift 2 ;;
    --map)    MAP="$2"; shift 2 ;;
    --image)  IMAGE="$2"; shift 2 ;;
    --ko)     KOS="$2"; shift 2 ;;
    --kpm)    KPMS="$2"; shift 2 ;;
    --src)    SRC="$2"; shift 2 ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    *) EXTRA+=("$1"); shift ;;
  esac
done
[ -f "$MAP" ] || { echo "没有 $MAP（先 KSU=lkm $HERE/build.sh bionic，或 --map 指一个）"; exit 2; }
if [ -z "$KOS$KPMS" ]; then
  # 内容相同的只留一份（App assets 里的是同一次编译拷过去的）
  declare -A seen=()
  for f in "$OUT"/ksu-bionic/kernelsu-*.ko "$HERE"/../../bench/android/app/src/uml/assets/ksu/*.ko \
           "$HERE"/../../bench/android/app/src/uml/assets/ksu/*.kpm; do
    [ -f "$f" ] || continue
    h=$(sha256sum "$f" | cut -d' ' -f1)
    [ -z "${seen[$h]:-}" ] || continue
    seen[$h]=1
    case "$f" in *.kpm) KPMS="$KPMS $f" ;; *) KOS="$KOS $f" ;; esac
  done
fi
[ -n "$KOS$KPMS" ] || { echo "找不到 kernelsu-*.ko（android/.work/ksu-bionic/），用 --ko 指定"; exit 2; }
MEMS=""; for m in $MEM; do MEMS="$MEMS ${m%[Mm]}"; done
args=(--map "$MAP" --layout "$LAYOUT")
[ -d "$SRC/arch/um" ] && args+=(--src "$SRC")
[ -n "$IMAGE" ] && [ -f "$IMAGE" ] && args+=(--image "$IMAGE")
[ -n "$KOS" ]  && args+=(--ko $KOS)
[ -n "$KPMS" ] && args+=(--kpm $KPMS)
args+=(--mem $MEMS)
exec python3 -I "$HERE/check-module-relocs.py" "${args[@]}" ${EXTRA[@]+"${EXTRA[@]}"}
