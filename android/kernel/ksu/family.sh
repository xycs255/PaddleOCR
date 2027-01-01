#!/bin/bash
# 编某个 KernelSU 家族的 kernelsu.ko（树外模块），对着已经编好的 LKM 内核（KSU=lkm build.sh 的编译目录）。
#
#   family.sh <家族> <内核源码> <内核编译目录> <工作目录> <输出 .ko> [make 参数…]
#
# 每个家族的内核模块只认自己的管理器（包名 + 签名写死在模块里），所以每家一个 .ko：
#   official  tiann/KernelSU v3.3.2        管理器 me.weishu.kernelsu（官方 KernelSU）
#   nova      SukiSU-Nova/SukiSU-Nova 主线 5a84fe4（v3.0.0，版本号 35000）  管理器 com.sukisu.nova（SukiSU Nova）
# 往上升之前先看两件事：
#   1. uapi/supercall.h 的 KERNEL_SU_UAPI_VERSION 必须和用户下载得到的正式版管理器相等，差一个管理器就只剩部分功能。
#      管理器首页显示「版本号-接口号」。
#      官方 v3.3.2 是 32767-7；Nova 是 35000-6（用户指定的版本），它的主线从 61ccef57 起接口号是 7。
#   2. 「Separate KSU marks from TIF_SYSCALL_TRACEPOINT」（tiann/KernelSU#4099：官方 v3.3.2 之后，Nova 86be1f15）
#      靠 kretprobe 判断要不要跟踪；UML 没有 kretprobe，照搬的话所有进程的每次系统调用都走跟踪，整台虚拟机变慢。
# 两家源码结构相同（Nova 跟着官方合并），UML 移植改的是同样的地方：uml.patch / uml-nova.patch。
# Nova 另加 uml-nova-kpm.patch 并开 CONFIG_KPM：KPM 走内核里编好的 KernelPatch（../kp，CONFIG_KPUML），
# 内核没带 KP 时 KPM 功能报「不支持」，和真机没刷 KP 一样。
set -euo pipefail
FAM=$1 SRC=$2 B=$3 WORK=$4 OUT=$5; shift 5
HERE="$(cd "$(dirname "$0")" && pwd)"
case "$FAM" in
  official) REPO=https://github.com/tiann/KernelSU.git TAG=v3.3.2 COMMIT=fdd2012 PATCH=uml.patch
            # GIT= 关掉 Kbuild 的 git 探测：工作目录在本项目仓库里，不关的话会拿本仓库的提交数当版本号
            MK=(KSU_VERSION_PINNED=32767 GIT=) ;;                # 30000 + git rev-list --count v3.3.2
  nova)     REPO=https://github.com/SukiSU-Nova/SukiSU-Nova.git TAG=5a84fe4de45688e4eac0d50e518202ad9f1d94b5 COMMIT=5a84fe4 PATCH=uml-nova.patch
            # Kbuild：30000 + 提交数（4004）+ 996
            MK=(KSU_VERSION_PINNED=35000 KSU_VERSION_FULL_PINNED=v3.0.0-5a84fe4d@main CONFIG_KPM=y)
            EXTRA=uml-nova-kpm.patch ;;
  *) echo "不认识的家族：$FAM（official / nova）"; exit 1 ;;
esac
K="$WORK/ksu-src-$FAM"
if [ "$(git -C "$K" rev-parse --short=7 HEAD 2>/dev/null)" != "$COMMIT" ]; then
  rm -rf "$K"
  git init -q "$K"   # TAG 可以是标签，也可以是完整的提交号（clone --branch 只认前一种）
  git -C "$K" fetch -q --depth 1 "$REPO" "$TAG"
  git -C "$K" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$K" rev-parse --short=7 HEAD)" = "$COMMIT" || { echo "$FAM $TAG 不是钉住的提交 $COMMIT"; exit 1; }

M="$WORK/ksu-mod-$FAM"
rm -rf "$M"
cp -r "$K/kernel" "$M"
rm -rf "$M/tools" "$M/include/uapi"
cp -r "$K/uapi" "$M/include/uapi"          # 原来是指向 ../../uapi 的软链接
mv "$M/include/arch.h" "$M/include/ksu_arch.h"
grep -rl --exclude-dir=nolibc '"arch.h"' "$M" | xargs sed -i 's/"arch.h"/"ksu_arch.h"/'
patch -s -p1 -d "$M" < "$HERE/$PATCH"
if [ -n "${EXTRA:-}" ]; then patch -s -p1 -d "$M" < "$HERE/$EXTRA"; fi

make -C "$SRC" O="$B" M="$M" "$@" CONFIG_KSU=m KBUILD_MODPOST_WARN=1 "${MK[@]}" modules
cp "$M/kernelsu.ko" "$OUT"
