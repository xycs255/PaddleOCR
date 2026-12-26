#!/bin/bash
# 压缩内存（zram.h）的离线测试：假的 /sys/block/zram0、普通文件当设备、假的 swapon，不动这台机器的交换区。不用 root，几秒。
# 文件头再让 blkid 认一遍，并和 mkswap 写的逐字节比（除了 UUID）。最后把代码故意写坏几处，每处都要被抓到。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
one() {  # 源码目录 工作目录
    mkdir -p "$2/w/sys" "$2/w/proc/"{1,75,76,77,760,self}
    for p in 1:init 75:kcompactd0 76:kswapd0 77:kswapd1 760:kswapd0x self:kswapd0; do echo "${p#*:}" > "$2/w/proc/${p%%:*}/comm"; done
    gcc -std=gnu11 -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all -I"$1/x/y" -o "$2/t" "$1/x/y/zram-test.c" || return 3
    ASAN_OPTIONS=detect_leaks=0 timeout 20 "$2/t" "$2/w" 2> "$2/err" > "$2/out" || return 1
    [ "$(blkid -p -s TYPE -o value "$2/w/dev")" = swap ] || return 1
    truncate -s 64M "$2/ref"; mkswap -p 4096 "$2/ref" > /dev/null 2>&1
    cmp <(head -c 4096 "$2/ref" | python3 -Ic 'import sys; b = bytearray(sys.stdin.buffer.read()); b[1036:1052] = bytes(16); sys.stdout.buffer.write(b)') <(head -c 4096 "$2/w/dev") > "$2/err" 2>&1 || return 1
}
src() { mkdir -p "$1/x/y" "$1/bench" "$1/x/gpu"; cp "$HERE"/*.h "$HERE"/vinit.c "$HERE"/zram-test.c "$1/x/y/"; cp -r "$HERE/../gpu/include" "$1/x/gpu/"; mkdir -p "$1/bench/native"; cp "$HERE/../../bench/native/kgsl_uapi_min.h" "$1/bench/native/"; }
src "$T/real"; one "$T/real" "$T/real/o" || { cat "$T/real/o/err"; echo "没通过"; exit 1; }
cat "$T/real/o/out"
bad=0
mut() {  # 名字 原来 换成
    src "$T/$1"
    python3 -I - "$T/$1/x/y/zram.h" "$2" "$3" <<'P'
import sys
f, a, b = sys.argv[1:]; s = open(f, encoding="utf-8").read(); assert s.count(a) == 1, (a, s.count(a)); open(f, "w", encoding="utf-8").write(s.replace(a, b))
P
    local r=0; one "$T/$1" "$T/$1/o" || r=$?
    case $r in 1) echo "抓到：$1";; 0) echo "没抓到：$1"; bad=1;; *) echo "编不过：$1"; bad=1;; esac
}
mut last-page 'pages - 1, 0}' 'pages, 0}'
mut magic 'b + page - 10' 'b + page - 12'
mut unit '"%ldM", mb' '"%ld", mb'
mut order-off 'if (mb == 0 && end != v && !*end) return;' ''
mut junk '|| *end || mb < 0' '|| mb < 0'
mut limit '|| mb > ZRAM_MAX_MB' ''
mut no-reset 'zram_set("reset", "1");' ';'
mut no-dev '!= 2) {' '!= 2 && (maj = min = 0)) {'
mut kswapd-off '    zram_kswapd();' '    ;'
mut kswapd-all 'i < n / 2; i++' 'i < n; i++'
mut kswapd-name 'r == 8 && !memcmp(comm, "kswapd0\n", 8)' 'r > 0 && !memcmp(comm, "kswapd", 6)'
mut kswapd-few 'if (n < 4) return;' ''
mut kswapd-word 'set[i / (8 * sizeof(long))]' 'set[0]'
mut skip-swapon 'else if (ZRAM_SWAPON(ZRAM_DEV) < 0)' 'else if (0)'
[ $bad = 0 ] && echo "全部通过" || { echo "有没抓到的"; exit 1; }
