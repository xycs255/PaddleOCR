#!/bin/bash
# 底层分区（parts.h）的离线测试：现做一块盘，真的挂，查挂载、链接、规则和清掉的东西；盘坏了、分区没认出来都要退回去而不是停住。
# 最后把 parts.h 故意改坏几处，每处都要有一项不过。要 root（循环设备、独立的挂载命名空间）、e2fsprogs、python3。不启动虚拟机，不影响主机，十几秒。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
LOOPS=()
trap 'for l in "${LOOPS[@]}"; do losetup -d "$l" 2>/dev/null || true; done; rm -rf "$T"' EXIT
mkdir -p "$T/dev" "$T/root" "$T/h"
NODES=()

build() {   # parts.h 的路径 → $T/t
    sed "s#\"\.\./#\"$HERE/../#; s#\"parts\.h\"#\"$1\"#" "$HERE/vinit.c" > "$T/vinit.c"
    gcc -std=gnu11 -Wall -Wextra -Wno-return-type -Wno-unused-function -Wno-format-truncation -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
        -iquote "$HERE" -DVINIT="\"$T/vinit.c\"" -DNEWROOT="\"$T/root\"" -DDEV_DIR="\"$T/dev\"" -o "$T/t" "$HERE/parts-test.c"
}
# 盘：和 Parts.java 一样的布局。metadata 里先放一些上次留下的
python3 -I - "$T/parts.img" "$HERE/../../bench/android/app/src/main/assets/metadata.bin" <<'P'
import gzip, struct, sys
M = 1 << 20
d = bytearray(68 * M)
d[M:65 * M] = gzip.open(sys.argv[2]).read()
struct.pack_into('<8s', d, 512, b'EFI PART'); struct.pack_into('<Q', d, 512 + 72, 2); struct.pack_into('<II', d, 512 + 80, 128, 128)
for i, (n, a, s) in enumerate((('metadata', M, 64 * M), ('misc', 65 * M, M), ('frp', 66 * M, M // 2))):
    struct.pack_into('<QQ', d, 1024 + i * 128 + 32, a // 512, (a + s) // 512 - 1)
    d[1024 + i * 128 + 56:1024 + i * 128 + 56 + 2 * len(n)] = n.encode('utf-16le')
d[65 * M:65 * M + 4] = b'MISC'; d[66 * M:66 * M + 3] = b'FRP'
open(sys.argv[1], 'wb').write(d)
P
mkdir "$T/m"
mount -o loop,offset=1048576,sizelimit=67108864 "$T/parts.img" "$T/m"
mkdir -p "$T/m"/{vold,ota/snapshots,gsi/dsu,apex/sessions/1,aconfig,ksu}
echo keep > "$T/outside"
for f in vold/checkpoint vold/other ota/state ota/snapshots/a apex/sessions/1/x aconfig/pb ksu/modules.rc; do echo 1 > "$T/m/$f"; done
ln -s "$T" "$T/m/ota/out"
umount "$T/m"

node() { cp --remove-destination -a "$1" "$T/dev/$2"; }
attach() {   # 每次重新接：ubda = system（用不上），ubdb = userdata，ubdc = parts
    local l
    for l in "${LOOPS[@]}"; do losetup -d "$l"; done; LOOPS=()
    rm -rf "$T/dev"; mkdir "$T/dev"
    l="$(losetup -f --show "$T/data.img")"; LOOPS+=("$l"); node "$l" ubdb
    l="$(losetup -f --show "$T/p.img")"; LOOPS+=("$l"); node "$l" ubdc
    l="$(losetup -f --show -o 1048576 --sizelimit 67108864 "$T/p.img")"; LOOPS+=("$l"); node "$l" ubdc1
    l="$(losetup -f --show -o $((65 << 20)) --sizelimit 1048576 "$T/p.img")"; LOOPS+=("$l"); node "$l" ubdc2
    l="$(losetup -f --show -o $((66 << 20)) --sizelimit 524288 "$T/p.img")"; LOOPS+=("$l"); node "$l" ubdc3
}
go() {   # 盘名。输出在 $T/out；挂好以后的样子记在 $T/see
    rm -rf "$T/root"; mkdir -p "$T/root"/{metadata,dev/block/by-name,debug_ramdisk,mnt/vendor,vendor/etc}
    [ "${UE:-1}" = 1 ] && echo '/dev/null 0666 root root' > "$T/root/vendor/etc/ueventd.rc"
    : > "$T/see"
    timeout 20 unshare -m bash -c '
        cp -a /dev/null "$1/null"; mount -t tmpfs tmpfs /dev; cp -a "$1/null" /dev/null   # 没有 /dev/kmsg，日志就都在标准输出，也不会写进主机的
        "$1/t" "$2" > "$1/out" 2>&1 || exit 1
        r="$1/root"
        { grep " $r/metadata " /proc/mounts; (cd "$r/metadata" && find . | sort | sed "s/^/M /")
          for l in metadata misc frp; do echo "L $l $(readlink "$r/dev/block/by-name/$l")"; done
          stat -c "N %F %a %u %g %n" "$r"/dev/block/ubdc* ; grep ubdc "$r/vendor/etc/ueventd.rc"; } > "$1/see" 2>/dev/null; true' _ "$T" "$1" || echo "没跑完（停住了，或者出错）" >> "$T/out"
    sync
}
raw() { dd if="$T/p.img" bs=1 skip="$1" count="$2" status=none | tr '\0' .; }

checks() {   # 一项不过就写出来，返回 1
    local bad=0
    t() { local what="$1"; shift; if ! "$@" > /dev/null 2>&1; then echo "$what"; bad=1; fi; }
    nots() { ! "$@"; }
    fresh() { cp --sparse=always "$T/parts.img" "$T/p.img"; truncate -s 0 "$T/data.img"; truncate -s 8M "$T/data.img"; mke2fs -q -F -t ext4 "$T/data.img"; }

    fresh; attach; go system,userdata,parts
    t 挂上 grep -q "HAS 1" "$T/out"
    t 挂载选项 grep -Eq "metadata ext4 rw,nosuid,nodev,noatime,.*errors=remount-ro.*commit=1.*data=journal" "$T/see"
    t 来源 grep -q "^$T/dev/block/ubdc1 " "$T/see"
    t 检查点清掉 nots grep -q "vold/checkpoint" "$T/see"
    t 更新的进度清掉 nots grep -Eq "M ./(ota|apex|gsi)/" "$T/see"
    t 别的都留着 test "$(grep -cE "vold/other|aconfig/pb|ksu/modules.rc|M ./ota$" "$T/see")" = 4
    t 不跟着链接走 grep -q keep "$T/outside"
    t 链接 test "$(grep -cE "^L (metadata /dev/block/ubdc1|misc /dev/block/ubdc2|frp /dev/block/ubdc3)$" "$T/see")" = 3
    t "frp 的权限" grep -q "N block special file 660 1000 1000 .*ubdc3" "$T/see"
    t "misc 的权限" grep -q "N block special file 600 0 0 .*ubdc2" "$T/see"
    t 规则 grep -Eq "^/dev/block/ubdc3 +0660 +system +system" "$T/see"
    t 属性 grep -q "^ro.frp.pst=/dev/block/by-name/frp" "$T/out"
    t 挂载表 grep -q "^FSTAB /dev/block/by-name/misc /misc emmc" "$T/out"
    t 标签 grep -q "ubdc3 u:object_r:frp_block_device:s0" "$T/out"
    t "老 /data 的 frp 不动" test "$(raw $((66 << 20)) 4)" = FRP.
    t "misc 不动" test "$(raw $((65 << 20)) 4)" = MISC

    fresh; truncate -s 0 "$T/data.img"; truncate -s 8M "$T/data.img"; attach; go system,userdata,parts
    t "新 /data：frp 清空" test "$(raw $((66 << 20)) 4)$(raw $((65 << 20)) 4)" = ........
    t "新 /data：metadata 清空" test "$(grep -c "^M " "$T/see")" = 2
    t "新 /data：照样挂上" grep -q "VMPARTS on .* 新的" "$T/out"

    fresh; attach; UE=0 go system,userdata,parts
    t "没有 ueventd.rc 不给 frp" nots grep -q ro.frp.pst "$T/out"

    # 下面几种都要退回内存盘：HAS 0，写明原因，不留节点，不停住
    back() { t "$1：退回" grep -q "HAS 0" "$T/out"; t "$1：写明" grep -q "VMPARTS FAIL $2" "$T/out"; t "$1：不留东西" nots grep -Eq " ext4 |/dev/block/ubdc|ro.frp.pst|/misc emmc" "$T/see" "$T/out"; }
    fresh; printf '\0\0' | dd of="$T/p.img" bs=1 seek=$((1048576 + 1080)) conv=notrunc status=none; attach; go system,userdata,parts; back "不是 ext4" "metadata 不是 ext4"
    fresh; printf '\3' | dd of="$T/p.img" bs=1 seek=$((1048576 + 1082)) conv=notrunc status=none; attach; go system,userdata,parts; back "记着有错" "metadata 有错"
    fresh; dd if=/dev/urandom of="$T/p.img" bs=4096 seek=$((256 + 1)) count=1 conv=notrunc status=none; attach; go system,userdata,parts; back "组描述坏了" "metadata 挂不上"
    fresh; printf X | dd of="$T/p.img" bs=1 seek=512 conv=notrunc status=none; attach; go system,userdata,parts; back "没有分区表" "没有分区表"
    fresh; attach; rm "$T/dev/ubdc3"; go system,userdata,parts; back "内核没认出分区" "内核没有认出分区"
    fresh; attach; rm "$T"/dev/ubdc*; go system,userdata,parts; back "盘没接上" "盘打不开"
    go system,userdata
    t "没带这块盘：什么都不做" test "$(head -1 "$T/out")" = "HAS 0"
    return $bad
}

build "$HERE/parts.h"
if checks > "$T/bad"; then echo "  ok   parts.h"; else echo "  FAIL parts.h：$(tr '\n' ';' < "$T/bad")"; echo "--- 最后一次的输出"; cat "$T/out"; exit 1; fi

fail=0
mutant() {   # 名字 sed 表达式
    sed "$2" "$HERE/parts.h" > "$T/h/parts.h"
    cmp -s "$T/h/parts.h" "$HERE/parts.h" && { echo "  FAIL 改坏「$1」：没改到"; fail=1; return; }
    build "$T/h/parts.h"
    if checks > "$T/bad"; then echo "  FAIL 改坏「$1」没认出来"; fail=1; else echo "  ok   改坏「$1」→ $(head -1 "$T/bad")"; fi
}
mutant "总是清 frp" 's/if (fresh && (parts_zero/if ((parts_zero/'
mutant "新 /data 不清 frp" 's/if (fresh && (parts_zero/if (0 \&\& (parts_zero/'
mutant "检查点不清" 's/unlinkat(v, "checkpoint", 0);//'
mutant "不看出过错" 's/return b\[0x3a\] & 2 ? 1 : 0;/return 0;/'
mutant "挂不上就停住" 's/{ parts_fail("metadata 挂不上"); return 0; }/die("metadata 挂不上");/'
mutant "没规则也给 frp" 's/^    if (!parts_frp) return used;//'
mutant "跟着链接走" 's/ | O_NOFOLLOW//; s/unlinkat(dirfd(d), e->d_name, 0) == 0 ||/0 ||/; s/(errno != EISDIR \&\& errno != EPERM)/0/'
exit $fail
