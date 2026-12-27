#!/bin/bash
# 原版系统「后台只用一半的核」（vinit.c 的 bg_half）的离线测试：不用 root、不启动虚拟机，几秒。
# 用法：bg-test.sh [init.rc…]     后面可以跟真镜像里取出来的 init.rc（安卓 10–17 的都该认得），一个个都试
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
gcc -std=gnu11 -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all -o "$T/t" "$HERE/bg-test.c"
bad=0
run() {  # 名字 init.rc yes（该加）/no（对不上，不该加）
    echo "== $1"
    rm -rf "$T/w"; mkdir -p "$T/w/root/system/etc/init/hw" "$T/w/root/debug_ramdisk"
    cp "$2" "$T/w/root/system/etc/init/hw/init.rc"
    (cd "$T/w" && ASAN_OPTIONS=detect_leaks=0 "$T/t" 0 "$3" 2>&1) || bad=1
}
G='    mkdir /dev/cpuset/background\n    copy /dev/cpuset/cpus /dev/cpuset/background/cpus\n    mkdir /dev/cpuset/restricted\n    copy /dev/cpuset/cpus /dev/cpuset/restricted/cpus\n'
printf "on early-init\n    start ueventd\n\non init\n    # 组\n$G\non boot\n    class_start core\n" > "$T/good.rc"; run 平常的 "$T/good.rc" yes
printf "on init\n    mkdir /a\n\non init\n$G" > "$T/two.rc"; run "分成两段 on init，文件末尾没有别的" "$T/two.rc" yes
printf "on post-fs\n$G\non init\n    mkdir /a\n" > "$T/late.rc"; run "建得晚" "$T/late.rc" no
printf "on init && property:a=1\n$G" > "$T/cond.rc"; run "带条件的 on init 不算" "$T/cond.rc" no
printf "on init\n${G/background\/cpus/background\/cpuset.cpus}" > "$T/name.rc"; run "文件名对不上" "$T/name.rc" no
printf "on init\n$(echo "$G" | sed 's/    mkdir/    # mkdir/')" > "$T/off.rc"; run "注释掉的" "$T/off.rc" no
for f in "$@"; do run "$f" "$f" yes; done
exit $bad
