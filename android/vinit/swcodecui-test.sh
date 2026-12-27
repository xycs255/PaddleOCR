#!/bin/bash
# 安卓 17 放视频：改媒体模块里 libui 的小程序（swcodecui.c）和 vinit 里接它的那段（swcodec_ui_rc）的离线测试。
# 要 root，不启动虚拟机：在独立的挂载命名空间里，把真的 libui.so 做成一个只读的 ext4 小模块，照 apexd 的样子挂上再改。
# 改得对不对（反汇编）由 libui-test.sh 看，两边用的是同一个 libui.h。
#
# 用法：swcodecui-test.sh <安卓 17 模块里的 libui.so> [没有这个判断的 libui.so…]
#   模块是 /system/apex/com.android.media.swcodec.capex（谷歌套件的叫 com.google.android.media.swcodec.apex，也是压缩的）：
#   解压出 original_apex，再解压出 apex_payload.img，debugfs -R "dump /lib64/libui.so libui.so" apex_payload.img
#   INITRC="文件…"  真的 init.rc：查加的那段排在「模块挂好」之后
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
if [ "${1:-}" != --inside ]; then
    [ -s "${1:-}" ] || { sed -n 2,10p "$0"; exit 2; }
    T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
    F=(); for f; do F+=("$(realpath "$f")"); done
    CF=(-std=gnu11 -Wall -Wextra -Werror -DROOT='"/mnt"')
    # 程序：正常的一份、带检查的一份；再改坏几处，下面的测试每一处都要红
    build() {   # 目录：里面有 swcodecui.c、vinit.c 等
        gcc "${CF[@]}" -O2 -static -o "$1/swcodecui" "$1/swcodecui.c" || return 1   # 在 || 前面调用时 set -e 不管用
        gcc -std=gnu11 -iquote "$HERE" -Wall -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
            -DNEWROOT='"/mnt"' -DBPF_DIR='"/mnt/tmp/bpf"' -DCMDLINE_PATH='"/mnt/tmp/cmdline"' -o "$1/t" "$1/swcodecui-test.c"
    }
    src() { mkdir "$T/$1"; cp "$HERE"/*.[ch] "$T/$1/"; }
    src good; build "$T/good"
    run() { ASAN_OPTIONS=detect_leaks=0 INITRC="${INITRC:-}" unshare -m bash "$HERE/swcodecui-test.sh" --inside "$T/$1" "${F[@]}"; }
    run good
    src asan; build "$T/asan"; gcc "${CF[@]}" -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all -o "$T/asan/swcodecui" "$T/asan/swcodecui.c"
    run asan > "$T/log" 2>&1 || { tail -5 "$T/log"; echo "FAIL 带 ASan 的"; exit 1; }
    echo "ok   带 ASan 的程序也全过"
    n=0
    bad() {   # 文件 sed式子 说明
        n=$((n + 1)); src "bad$n"
        sed -i "$2" "$T/bad$n/$1"
        ! cmp -s "$HERE/$1" "$T/bad$n/$1" || { echo "FAIL 改坏的式子没改到东西：$3"; exit 1; }
        build "$T/bad$n" 2>"$T/log" || { cat "$T/log"; echo "FAIL 改坏的编不过：$3"; exit 1; }
        if run "bad$n" > "$T/log" 2>&1; then echo "FAIL 改坏了却没红：$3"; exit 1; fi
        grep -q '^FAIL' "$T/log" || { cat "$T/log"; echo "FAIL 改坏了，红得不对：$3"; exit 1; }
        echo "     $3：$(grep -m1 '^FAIL' "$T/log" | cut -c6-90 | head -1)"
        rm -rf "$T/bad$n"
    }
    bad libui.h 's/NOP = 0xd503201f/NOP = 0xd503203f/' "写成别的指令"
    bad libui.h 's/hits \&\& to != callee/hits \&\& to == 0 \&\& to != callee/' "不核对调的是同一个函数"
    bad swcodecui.c 's/fchmod(out, st->st_mode & 07777) == 0/1/' "不抄权限"
    bad swcodecui.c 's/fchown(out, st->st_uid, st->st_gid) == 0/1/' "不抄属主"
    bad swcodecui.c 's/if (l > 0) ok = /if (0) ok = /' "不抄标签"
    bad swcodecui.c 's/^        umount2(TMP, MNT_DETACH);/        ;/' "临时目录不摘"
    bad swcodecui.c 's/sdk > 36 && memmem/sdk > 99 \&\& memmem/' "17 上找不到判断也不说"
    bad swcodecui.c 's/^    umount2(LIB, MNT_DETACH.*/    ;/' "关机时不摘"
    bad swcodecui.c 's/umount2(LIB, MNT_DETACH | UMOUNT_NOFOLLOW)/umount2(MODULE, MNT_DETACH)/' "关机时摘错了"
    bad vinit.c 's/if (sdk < 36 || !old_gralloc_only()) return 0;/if (!old_gralloc_only()) return 0;/' "老系统也加"
    bad vinit.c 's/if (sdk < 36 || !old_gralloc_only()) return 0;/if (sdk < 36) return 0;/' "vendor 自己有新 gralloc 也加"
    bad vinit.c 's/cmdline_get("vm.swcodec.ui", v/cmdline_get("vm.swcodec.xx", v/' "关不掉"
    bad vinit.c 's/\\non post-fs-data\\n    exec u:r/\\non post-fs\\n    exec u:r/' "模块还没挂就去改"
    bad vinit.c '/swcodecui %d/,/undo/s/exec u:r/exec_background u:r/' "不等它做完"
    echo "ok   改坏 $n 处都抓到"
    NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | tail -1)}"
    CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
    if [ -x "$CC" ]; then
        "$CC" -static -O2 -Wall -Wextra -Werror -s -o "$T/arm64" "$HERE/swcodecui.c"
        file "$T/arm64" | grep -q 'ARM aarch64.*statically linked' || { echo "FAIL arm64 的不是静态程序"; exit 1; }
        echo "ok   手机用的能编（只编不跑），$(stat -c %s "$T/arm64") 字节"
    else
        echo "没有 NDK：手机用的没编"
    fi
    exit
fi

B=$2; NEW=$3; shift 3
fail() { echo "FAIL $*"; exit 1; }
trap 'echo "FAIL 第 $LINENO 行"' ERR
W=$(mktemp -d -p /var/tmp); PID=
trap '[ -z "$PID" ] || kill $PID 2>/dev/null; rm -rf "$W"' EXIT
mount --make-rprivate /
mount -t tmpfs tmpfs /mnt
mkdir -p /mnt/dev /mnt/tmp/bpf; mount -t tmpfs tmpfs /mnt/dev
A=/mnt/apex; mkdir $A; mount -t tmpfs tmpfs $A
M=$A/com.android.media.swcodec; L=$M/lib64/libui.so
LABEL=u:object_r:system_lib_file:s0
undo() { "$B/swcodecui" undo || fail "undo 退出 $?"; }
gone() {   # 照 apexd --unmount-all：先摘绑定的那一层，再摘带版本号的
    if mountpoint -q $M; then umount $M || return 1; fi
    if mountpoint -q "$M@1"; then umount "$M@1" || return 1; fi
    return 0
}
module() {   # libui 文件（空 = 模块里没有它）：做一个只读模块挂上
    undo; gone || fail "上一个模块卸不掉"
    rm -rf "$W/tree" "$W/m.img"; mkdir -p "$W/tree/lib64"
    if [ -n "$1" ]; then
        cp "$1" "$W/tree/lib64/libui.so"; chown 0:2000 "$W/tree/lib64/libui.so"; chmod 0604 "$W/tree/lib64/libui.so"
        python3 -I -c 'import os, sys; os.setxattr(sys.argv[1], "security.selinux", sys.argv[2].encode())' "$W/tree/lib64/libui.so" "$LABEL"
    fi
    mke2fs -q -t ext4 -d "$W/tree" "$W/m.img" 8m > /dev/null
    mkdir -p "$M@1" "$M"
    mount -o ro,loop "$W/m.img" "$M@1"; mount --bind "$M@1" "$M"
}
log() { : > /mnt/dev/kmsg; "$B/swcodecui" "$1" || fail "退出 $?"; cat /mnt/dev/kmsg; }
same() { cmp -s "$1" $L || fail "$2"; mountpoint -q $L && fail "$2：盖了东西"; return 0; }
is() { [ "$1" = "$2" ] || fail "$3：$1"; }

# ---- 程序 ----
module "$NEW"
sum=$(sha256sum < "$W/m.img")
o=$(log 37); k=$(sed -n 's/^vinit: swcodec libui patch ok (\([2-4]\))$/\1/p' <<< "$o")
[ -n "$k" ] || fail "17 的模块：$o"
is "$(cmp -l "$NEW" $L | awk '{print int(($1 - 1) / 4)}' | sort -u | wc -l)" "$k" "改的不是 $k 条指令"
is "$(cmp -l "$NEW" $L | awk '{print ($1 - 1) % 4 ":" $3}' | sort | uniq -c | awk '{print $2}' | tr '\n' ' ')" "0:37 1:40 2:3 3:325 " "不是全改成 nop"
is "$(stat -c '%u:%g %a' $L)" "0:2000 604" "属主、权限"
is "$(python3 -I -c 'import os, sys; print(os.getxattr(sys.argv[1], "security.selinux").decode())' $L 2>&1 | tail -1)" "$LABEL" "标签"
is "$(ls -A /mnt/dev)" kmsg "/dev 里留了东西"
# 链接器按打开的文件反查出来的路径判断准不准加载（模块的命名空间只认 /apex/…/lib64）：临时盘摘掉以后也得还是原来的路径
exec 3< $L; is "$(readlink /proc/self/fd/3)" "$L" "链接器看到的路径"; exec 3<&-
cmp -s "$NEW" "$M@1/lib64/libui.so" && [ "$sum" = "$(sha256sum < "$W/m.img")" ] || fail "模块自己被改了"
unshare -m cmp -s "$NEW" $L && fail "后来抄过去的命名空间（应用）看到的还是旧的"
echo "ok   17 的模块：改了 $k 条，属主、权限、标签照抄，模块本身没动，/dev 里不留东西"

"$B/t" map $L > "$W/out" & PID=$!
for _ in $(seq 50); do grep -q mapped "$W/out" && break; sleep 0.1; done
grep -q mapped "$W/out" || fail "不能按可执行映射"
umount $M 2>/dev/null && fail "没摘也卸得掉：那 undo 就是多余的"
undo; cmp -s "$NEW" $L || fail "摘掉后不是原来的"
undo   # 没有可摘的也不出错，也不多摘一层
mountpoint -q $M || fail "把模块自己摘了"
gone || fail "摘掉以后模块还卸不掉"
kill $PID; wait $PID 2>/dev/null || true; PID=
echo "ok   关机：不摘卸不掉模块，摘了以后有服务还在用也卸得掉"

rmdir $M
is "$(log 37)" "vinit: swcodec libui patch skipped (no module, errno 2)" "没有模块"
module ""; is "$(log 37)" "vinit: swcodec libui patch skipped (no libui, errno 2)" "模块里没有 libui"
# 写坏的：第一处判断前面的 bl 换个目标；把判断都抹掉只留开关名
python3 -I - "$NEW" "$W/other" "$W/none" <<'P'
import struct, sys
b = bytearray(open(sys.argv[1], 'rb').read())
at = [i for i in range(4, len(b) - 8, 4) if b[i:i+4] == b'\x1f\x8c\x00\x71' and b[i-1] >> 2 == 0x25 and b[i+7] == 0x54 and b[i+4] & 31 == 12]
c = bytearray(b); w, = struct.unpack_from('<I', c, at[0] - 4); struct.pack_into('<I', c, at[0] - 4, w + 1)
open(sys.argv[2], 'wb').write(c)
for i in at: struct.pack_into('<I', b, i, 0x7100901f)
open(sys.argv[3], 'wb').write(b)
P
for f in other none; do
    module "$W/$f"; is "$(log 37)" "vinit: swcodec libui patch skipped (unknown code)" "不认识的（$f）"; same "$W/$f" "不认识的（$f）也改了"
done
is "$(log 36)" "vinit: swcodec libui patch skipped (no check, nothing to do)" "16 上没有判断的"
head -c 8 "$NEW" > "$W/short"; module "$W/short"; is "$(log 37)" "vinit: swcodec libui patch skipped (odd file)" "太短的"
for f; do module "$f"; is "$(log 36)" "vinit: swcodec libui patch skipped (no check, nothing to do)" "$f"; same "$f" "$f 不该动"; done
echo "ok   没有模块、没有 libui、不认识、没有这个判断（$# 份）：一处也不改，说明原因"
undo; gone

# ---- vinit 接它的那段 ----
HW=/mnt/vendor/lib64/hw; RC=/mnt/system/etc/init/hw/init.rc
mkdir -p $HW /mnt/system/etc/init/hw /mnt/postinstall /mnt/debug_ramdisk
touch "$HW/android.hardware.graphics.mapper@3.0-impl-ranchu.so"
cp "$B/swcodecui" /mnt/tmp/bpf/
sys() { while umount /mnt/postinstall 2>/dev/null; do :; done; while umount $RC 2>/dev/null; do :; done
        printf 'ro.vendor.x=1\nro.build.version.sdk=%s\n' "$1" > /mnt/system/build.prop; echo "vm.a=1 ${2:-}" > /mnt/tmp/cmdline; cp "${3:-$W/rc}" $RC; }
printf 'on post-fs-data\n    wait_for_prop apexd.status activated\n    perform_apex_config\n' > "$W/rc"
none() { "$B/t" rc > "$W/out" 2>&1 && fail "$1：加了"; cmp -s "$W/rc" $RC || fail "$1：init.rc 变了"; mountpoint -q /mnt/postinstall && fail "$1：绑了目录"; return 0; }
text() { printf '\n# vinit 追加\n\non post-fs-data\n    exec u:r:%s:s0 root root -- /postinstall/swcodecui %s\n\non shutdown\n    exec u:r:%s:s0 root root -- /postinstall/swcodecui undo\n' $1 $2 $1; }
for s in 29 33 34 35; do sys $s; none "sdk $s"; done
for s in 36 37 38; do
    sys $s; "$B/t" rc > "$W/out" 2>&1 || fail "sdk $s 没加"
    cmp -s <(cat "$W/rc"; text bpfloader $s) $RC || { cat $RC; fail "sdk $s 加的不对"; }
    [ -x /mnt/postinstall/swcodecui ] || fail "程序没放上"
done
sys 37 vm.selinux=strict; "$B/t" rc > "$W/out" 2>&1 || fail "严格模式没加"; cmp -s <(cat "$W/rc"; text vm_ctl 37) $RC || fail "严格模式的域不对"
sys 37 vm.swcodec.ui=0; none "关掉"
sys 37 vm.swcodec.ui=1; "$B/t" rc > /dev/null 2>&1 || fail "=1 没加"
touch "$HW/mapper.ranchu.so"; sys 37; none "vendor 有 gralloc 5"; rm "$HW/mapper.ranchu.so"
mv /mnt/tmp/bpf/swcodecui "$W/"; sys 37; none "没有程序"; mv "$W/swcodecui" /mnt/tmp/bpf/
echo "ok   vinit：36 起才加，14、15 一个字节不变；=0 关得掉；严格模式用控制台的域"
for f in ${INITRC:-}; do
    sys 37 "" "$f"; "$B/t" rc > /dev/null 2>&1 || fail "$f"
    # 同名动作按先后跑：等模块挂好的那句要在我们前面、也在 post-fs-data 里；class_start main 只能在 nonencrypted / 解密触发里
    awk '/^on /{on=$0} /wait_for_prop apexd.status activated/{if (on == "on post-fs-data") w=NR} /postinstall\/swcodecui [0-9]/{if (on == "on post-fs-data") me=NR}
         /class_start main|start zygote$|start media.swcodec/{if (on ~ /post-fs|early|on init|on fs/) early=1} END{exit !(w && me > w && !early)}' $RC || fail "$f：排的先后不对"
    echo "ok   $f：排在模块挂好之后"
done
exit 0
