#!/bin/bash
# 离线测试 vinit 对安卓 10–13 官方模拟器镜像的处理：只读挂上真实的 system 和 vendor，跑 setup_root，检查改过的文件。
# 要 root（循环设备、独立的挂载命名空间），不启动虚拟机，不改镜像，不影响主机的挂载。
#
# 用法：KCONFIG=内核的.config old-test.sh 目录…
#   每个目录里要有 system.img 和 vendor.img（tools/lpunpack.py 解出来的），14 的也可以拿来对照。
#   KCONFIG 是编好的手机内核的 .config：核对 init 写不成就重启的那几个 /proc/sys、/sys 文件。不给就不查这一项，最后会说。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
gcc -Wall -Wextra -Werror -Wno-return-type -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/mnt"' -o "$T/old-test" "$HERE/old-test.c"
echo "vm.prop.qemu.hw.mainkeys=0 androidboot.hardware=ranchu androidboot.opengles.version=196608 vm.rom.bt=1" > "$T/cmdline"
bad=0

# old-test 自己调 char_nodes()，测不出 main() 里漏了那一句。漏了的话所有版本的 /dev/null、/dev/urandom 都会出错，所以看一眼源码：
# main() 里要依次是：给新 /dev 挂 tmpfs、char_nodes()、别的 node()（排在前面会按没清的 umask 建）、setup_root()
order="$(awk '
    /^int main\(/ { on = 1 }
    on && /^    must_mount\("tmpfs", NEWROOT "\/dev",/ { printf "tmpfs " }
    on && /^    char_nodes\(\);/ { printf "char_nodes " }
    on && /^ *node\(/ && !seen++ { printf "node " }
    on && /^    setup_root\(/ { printf "setup_root " }
    on && /^}/ { exit }' "$HERE/vinit.c")"
if [ "$order" = "tmpfs char_nodes node setup_root " ]; then echo "  ok   main() 建 /dev 的顺序"
else echo "  FAIL main() 建 /dev 的顺序：$order"; bad=1; fi

# init 见到下面这些文件写不成、读回来不对就重启（LOG(FATAL)）。名字从镜像的 init 里找，内核给不给看 .config
check_fatal() {
    local init="$T/init" n=0 f
    has() { grep -aqF "$1" "$init"; }
    cfg() { grep -qx "$1" "$KCONFIG"; }
    num() { sed -n "s/^$1=//p" "$KCONFIG"; }
    say() { if [ "$1" = 0 ]; then echo "  ok   $2"; else echo "  FAIL $2"; n=1; fi; }
    range() {  # 文件 配置名 init 能接受的最小值 最大值：从最大的往下试，要有一个落在内核允许的范围里
        local lo hi
        lo="$(num "CONFIG_ARCH_$2_MIN")"; hi="$(num "CONFIG_ARCH_$2_MAX")"
        cfg "CONFIG_HAVE_ARCH_$2=y" && [ "${lo:-99}" -le "$4" ] && [ "${hi:-0}" -ge "$3" ]
        say $? "$1（init 要 $3–$4，内核给 ${lo:-无}–${hi:-无}）"
    }
    debugfs -R "dump /system/bin/init $init" "$1/system.img" 2>/dev/null
    [ -s "$init" ] || { echo "  FAIL 取不出 /system/bin/init"; return 1; }
    has /proc/sys/vm/mmap_rnd_bits && range /proc/sys/vm/mmap_rnd_bits MMAP_RND_BITS 24 33
    # 14 起没有 32 位支持就不碰它，字符串还在
    [ "$2" -ge 34 ] || { has /proc/sys/vm/mmap_rnd_compat_bits && range /proc/sys/vm/mmap_rnd_compat_bits MMAP_RND_COMPAT_BITS 16 16; }
    if has /proc/sys/kernel/kptr_restrict; then cfg CONFIG_PROC_SYSCTL=y && cfg CONFIG_PRINTK=y; say $? /proc/sys/kernel/kptr_restrict; fi
    if has /sys/fs/selinux/checkreqprot; then cfg CONFIG_SECURITY_SELINUX=y; say $? /sys/fs/selinux/checkreqprot; fi
    # 没见过的 /proc/sys 文件：要看一眼它写不成会怎样，再加到这里
    for f in $(grep -aoE '/proc/sys/[a-z_/]+' "$init" | sort -u); do
        case "$f" in
            /proc/sys/vm/mmap_rnd_bits|/proc/sys/vm/mmap_rnd_compat_bits|/proc/sys/kernel/kptr_restrict) ;;
            /proc/sys/kernel/hostname|/proc/sys/kernel/domainname|/proc/sys/kernel/random/boot_id|/proc/sys/fs/verity*) ;;  # 失败只记日志
            *) say 1 "没核对过的 $f" ;;
        esac
    done
    return $n
}
for d in "$@"; do
    d="$(cd "$d" && pwd)"
    api="$(debugfs -R 'cat /build.prop' "$d/vendor.img" 2>/dev/null | sed -n 's/^ro.vendor.build.version.sdk=//p')"
    echo "==== $d（API $api）"
    # /dev 盖掉：vinit 的 say() 打不开 /dev/kmsg 就打到标准输出，不写主机的内核日志
    unshare -m sh -ec '
        mount -o ro,loop "$1/system.img" /mnt
        mount -o ro,loop "$1/vendor.img" /mnt/vendor
        mount -t tmpfs tmpfs /mnt/debug_ramdisk
        mount -t tmpfs tmpfs /tmp && cat <&3 > /tmp/cmdline && echo FUSE > /tmp/sdcard-fuse && chmod 755 /tmp/sdcard-fuse
        cp -a /dev/null /tmp/null && mount -t tmpfs tmpfs /dev && cp -a /tmp/null /dev/null
        exec /proc/self/fd/4 "$2"' sh "$d" "$api" 3<"$T/cmdline" 4<"$T/old-test" || bad=1
    if [ -n "${KCONFIG:-}" ]; then check_fatal "$d" "$api" || bad=1; fi
done
[ -n "${KCONFIG:-}" ] || echo "没给 KCONFIG：init 写不成就重启的那几个文件没有核对"
exit $bad
