#!/bin/bash
# vinit 的 libui 补丁离线测试：用真的 libui.so 跑 vinit.c 里的函数，再反汇编看改得对不对。不启动虚拟机。
# 用法：libui-test.sh <安卓 17 的 libui.so> [没有这个判断的 libui.so…]
#   取文件：debugfs -R "dump /system/lib64/libui.so libui.so" system.img
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
[ -s "${1:-}" ] || { sed -n 2,4p "$0"; exit 2; }
T=$(mktemp -d); R=$T/newroot
mkdir -p $R/system/{lib64,etc/init/hw} $R/vendor/lib64/hw $R/debug_ramdisk
gcc -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/mnt"' -o $T/t "$HERE/libui-test.c"
F=(); for f; do F+=("$(realpath "$f")"); done
ASAN_OPTIONS=detect_leaks=0 unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && shift && exec "$@"' sh $R $T/t "${F[@]}"
NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* | tail -1)}"
D="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objdump"
"$D" -d --no-show-raw-insn "${F[0]}" | sed 1,3d > $T/a; "$D" -d --no-show-raw-insn $R/out.so | sed 1,3d > $T/b
diff $T/a $T/b | tee $T/d || true
K=$(grep -c '^>.*nop' $T/d)
[ "$K" -ge 2 ] && [ "$(grep -c '^<.*b\.gt.*GraphicBuffer' $T/d)" = "$K" ] && [ "$(grep -c '^[<>]' $T/d)" = $((2 * K)) ] &&
    [ "$K" = "$(grep -A1 'cmp.*w0, #0x23' $T/a | grep -c 'b\.gt.*GraphicBuffer')" ] || { echo "失败 反汇编对不上"; exit 1; }
echo "反汇编：$K 条 b.gt 变成 nop，这个判断没有剩下的"
