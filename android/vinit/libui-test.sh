#!/bin/bash
# vinit 的 libui 补丁离线测试：用真的 libui.so 跑 vinit.c 里的函数，再反汇编看改得对不对。不启动虚拟机。
# 用法：libui-test.sh <安卓 17 的 libui.so…> [-- 没有这个判断的 libui.so…]
#   取文件：debugfs -R "dump /system/lib64/libui.so libui.so" system.img
#   媒体模块（com.android.media.swcodec）里的那份也一样测，怎么取见 swcodecui-test.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NEW=(); OLD=(); K=0
for f; do if [ "$f" = -- ]; then K=1; elif [ $K = 0 ]; then NEW+=("$(realpath "$f")"); else OLD+=("$(realpath "$f")"); fi; done
[ -s "${NEW[0]:-}" ] || { sed -n 2,5p "$0"; exit 2; }
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* | tail -1)}"
D="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objdump"
build() { gcc -iquote "$HERE" -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/mnt"' -o "$1/t" "$1/libui-test.c"; }
one() {   # 目录（里面有编好的 t） 17 的 libui
    local R=$1/newroot
    rm -rf "$R"; mkdir -p "$R"/system/{lib64,etc/init/hw} "$R/vendor/lib64/hw" "$R/debug_ramdisk"
    ASAN_OPTIONS=detect_leaks=0 unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && shift && exec "$@"' sh "$R" "$1/t" "$2" ${OLD[@]+"${OLD[@]}"} || return 1
    "$D" -d --no-show-raw-insn "$2" | sed 1,3d > "$T/a"; "$D" -d --no-show-raw-insn "$R/out.so" | sed 1,3d > "$T/b"
    diff "$T/a" "$T/b" > "$T/d" || true
    local K; K=$(grep -c '^>.*nop' "$T/d")
    [ "$K" -ge 2 ] && [ "$(grep -c '^<.*b\.gt.*GraphicBuffer' "$T/d")" = "$K" ] && [ "$(grep -c '^[<>]' "$T/d")" = $((2 * K)) ] &&
        [ "$K" = "$(grep -A1 'cmp.*w0, #0x23' "$T/a" | grep -c 'b\.gt.*GraphicBuffer')" ] || { echo "失败 反汇编对不上"; return 1; }
    echo "反汇编：$K 条 b.gt 变成 nop，这个判断没有剩下的"
}
mkdir "$T/good"; cp "$HERE"/*.[ch] "$T/good/"; build "$T/good"
for f in "${NEW[@]}"; do echo "== $f"; one "$T/good" "$f"; done
# 改坏的要红
n=0
bad() {   # sed式子 说明
    n=$((n + 1)); local X=$T/bad$n; mkdir "$X"; cp "$HERE"/*.[ch] "$X/"; sed -i "$1" "$X/libui.h"
    ! cmp -s "$HERE/libui.h" "$X/libui.h" || { echo "失败 改坏的式子没改到东西：$2"; exit 1; }
    build "$X"; if one "$X" "${NEW[0]}" > "$T/log" 2>&1; then echo "失败 改坏了却没红：$2"; exit 1; fi
    grep -qE '^失败|AddressSanitizer' "$T/log" || { cat "$T/log"; echo "失败 改坏了，红得不对：$2"; exit 1; }
}
bad 's/hits || at\[/hits || at[/; s/for (int k = 0; k < hits; k++)/for (int k = 1; k < hits; k++)/' "漏改一处"
bad 's/at\[hits++\] = i + 4/at[hits++] = i + 8/' "改错一条"
bad 's/to != callee/to + 1 == callee/' "不核对调的是同一个函数"
bad 's/else return -1;/else pres += 0;/' "后面的指令不认识也改"
bad 's/CMP = 0x71008c1f/CMP = 0x7100901f/' "找的比较不对"
echo "改坏 $n 处都抓到"
