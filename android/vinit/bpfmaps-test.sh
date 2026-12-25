#!/bin/bash
# 补空 BPF 表（bpfmaps.c）和 vinit 里接它的那段（bpf_maps_rc）的离线测试。要 root，不启动虚拟机：
# 在这台机器自己的内核上、独立的挂载命名空间里挂一个新的 bpffs，建表、照反汇编出来的读法读，完了整个丢掉。
#
# 用法：bpfmaps-test.sh [真的 system 目录…]      目录里要有 build.prop 和 etc/init/（从镜像里取，不给就只跑自己写的几份 rc）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
if [ "${1:-}" != --inside ]; then
    T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
    CF=(-std=gnu11 -Wall -Wextra -Werror)
    SAN=(-g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all)
    gcc "${CF[@]}" -O2 -static -o "$T/bpfmaps" "$HERE/bpfmaps.c"
    gcc "${CF[@]}" "${SAN[@]}" -o "$T/bpfmaps-asan" "$HERE/bpfmaps.c"
    gcc "${CF[@]}" "${SAN[@]}" -Wno-return-type -Wno-unused-function -DNEWROOT='"/mnt"' -DBPF_DIR='"/mnt/tmp/bpf"' \
        -DCMDLINE_PATH='"/mnt/tmp/cmdline"' -o "$T/t" "$HERE/bpfmaps-test.c"
    D=(); for d; do D+=("$(realpath "$d")"); done
    ASAN_OPTIONS=detect_leaks=0 unshare -m bash "$HERE/$(basename "$0")" --inside "$T" ${D[@]+"${D[@]}"}
    NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | tail -1)}"
    CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
    if [ -x "$CC" ]; then
        "$CC" -static -O2 "${CF[@]}" -s -o "$T/arm64" "$HERE/bpfmaps.c"
        file "$T/arm64" | grep -q 'ARM aarch64.*statically linked' || { echo "FAIL arm64 的不是静态程序"; exit 1; }
        echo "ok   手机用的能编（只编不跑），$(stat -c %s "$T/arm64") 字节"
    else
        echo "没有 NDK：手机用的没编"
    fi
    exit
fi

T=$2; shift 2
trap 'echo "FAIL 第 $LINENO 行"' ERR
fail() { echo "FAIL $*"; exit 1; }
B=$T/b; mkdir -p "$B"
fresh() { umount "$B" 2>/dev/null || true; mount -t bpf bpf "$B"; }
ents() { ls "$B" -I '*.debug'; }   # 有的内核会预放 maps.debug、progs.debug，删不掉
GM=map_gpuMem_gpu_mem_total_map; GW=map_gpuWork_gpu_work_map; GD=map_gpuWork_gpu_work_global_data
rd() { "$T/t" read "$B/$1" "$2" "$3" "$4"; }
perm() { stat -c '%u:%g %a' "$B/$1"; }
has() { grep -qF -- "$2" <<< "$1" || fail "$3：$1"; }

# 反例：没有表时，读者会 abort（就是手机上那次）；键值大小、标志、权限不对也要看得出来
fresh
rd $GM 8 8 8 > "$T/o" && fail "没有表也说能读"; has "$(cat "$T/o")" "打不开（errno 2" "没有表"

for p in bpfmaps bpfmaps-asan; do
    fresh
    o=$("$T/$p" 37 "$B")
    [ "$o" = "vinit: bpf 空表：补了 $GM；它的 bpf 程序没加载成，这项统计是空的" ] || fail "17：$o"
    [ "$(ents)" = $GM ] || fail "17 只该补一张：$(ents)"
    o=$(rd $GM 8 8 8); has "$o" "type=1 key=8 value=8 max=1024 flags=0 没有键 0 空" "17 的读者"
    [ "$(perm $GM)" = "0:1003 640" ] || fail "权限 $(perm $GM)"
    id=${o%% *}
    o=$("$T/$p" 37 "$B"); [ "$o" = "vinit: bpf 空表：本来就有，不用补" ] || fail "再跑一次：$o"
    o=$(rd $GM 8 8 8); [ "${o%% *}" = "$id" ] || fail "已有的表被换掉了"

    # 16：gpuWork 的两张也要；已经有的一张不碰
    o=$("$T/$p" 36 "$B"); [ "$o" = "vinit: bpf 空表：补了 $GW；补了 $GD；它的 bpf 程序没加载成，这项统计是空的" ] || fail "16：$o"
    has "$(rd $GW 8 32 0)" "type=1 key=8 value=32 max=512 flags=0 没有键 0 空" gpu_work_map
    has "$(rd $GD 4 8 0)" "type=2 key=4 value=8 max=1 flags=0 有键 0" gpu_work_global_data
    [ "$(perm $GW) $(perm $GD)" = "0:1003 660 0:1003 660" ] || fail "权限"
    o=$(rd $GM 8 8 8); [ "${o%% *}" = "$id" ] || fail "已有的表被换掉了"
    rd $GW 8 8 0 > "$T/o" && fail "大小不对也说能读"; has "$(cat "$T/o")" "大小" "大小不对"
    # 不是我们建的东西（哪怕不是表）也不碰
    fresh; mkdir "$B/$GM"; o=$("$T/$p" 37 "$B"); has "$o" "本来就有" "已有别的东西"; [ -d "$B/$GM" ] || fail "动了别人的"

    # 14 和更老的、没传版本：不该做任何事
    fresh; for a in "" 0 29 34; do o=$("$T/$p" "$a" "$B"); has "$o" "这个系统不用补" "API '$a'"; done
    [ -z "$(ents)" ] || fail "14 也建了表"
    # 没挂 bpffs、目录不存在、没有权限、改不了属主：都退出 0，说清楚，不留半成品
    umount "$B"; o=$("$T/$p" 37 "$B"); has "$o" "$GM 没补上（errno 1）；没补上的，读它的程序会崩" "没挂 bpffs"; [ -z "$(ents)" ] || fail "没挂 bpffs 却留了东西"
    o=$("$T/$p" 37 "$B/none"); has "$o" "没补上（errno 2）" "目录不存在"
    fresh; if command -v setpriv > /dev/null; then
        o=$(setpriv --bounding-set -chown --inh-caps -chown "$T/$p" 37 "$B"); has "$o" "没补上（errno 1）" "改不了属主"
        [ -z "$(ents)" ] || fail "改不了属主却留下了表"
    fi
    echo "ok   $p：缺的补上，读者能读，已有的不碰，补不了也退出 0"
done
# 两个同时跑：只有一张，都正常退出
for i in 1 2 3 4 5 6 7 8; do fresh; for j in 1 2 3 4; do "$T/bpfmaps" 36 "$B" > "$T/c$j" & done; wait
    [ "$(cat "$T"/c? | grep -o '补了' | wc -l)" = 3 ] && ! grep -q 没补上 "$T"/c? || { cat "$T"/c?; fail "同时跑"; }; done
echo "ok   同时跑也只有一张"

# ---- vinit：接在 bpfloader 后面 ----
W=/mnt; mount -t tmpfs tmpfs $W
mount -t tmpfs tmpfs /dev   # say() 打不开 /dev/kmsg 就写标准输出，不往主机内核日志里写
newroot() { # API
    umount -l $W/system/etc/init/hw/init.rc $W/system/etc/init/netbpfload.rc $W/system/etc/init/bpfloader.rc $W/postinstall 2>/dev/null || true
    mount -t tmpfs tmpfs $W; mkdir -p $W/system/etc/init/hw $W/postinstall $W/debug_ramdisk $W/tmp/bpf
    cp "$T/bpfmaps" $W/tmp/bpf/; : > $W/tmp/cmdline
    printf 'ro.system.build.version.sdk=1\nro.build.version.sdk_full=2\nro.build.version.sdk=%s\n' "$1" > $W/system/build.prop
    printf 'on early-init\n    start ueventd\n\non late-init\n    trigger load-bpf-programs\n    trigger zygote-start\n' > $W/system/etc/init/hw/init.rc
}
# 照 init 的规矩把 rc 里同一个触发条件的动作按先后排开，看 bpfmaps 是不是紧接在有 bpfloader 的那段后面
order() { python3 -I - "$1" "$2" "$3" <<'PY'
import sys
acts = []; cur = None
for l in open(sys.argv[1], encoding="utf-8"):
    w = l.split()
    if not w or w[0].startswith("#"): continue
    if w[0] in ("on", "service", "import"): cur = (" ".join(w[1:]), []) if w[0] == "on" else None; acts += [cur] if cur else []
    elif cur: cur[1].append(" ".join(w))
want = sys.argv[2]
run = [c for t, cs in acts if t == want for c in cs]
me = [t for t, cs in acts for c in cs if "bpfmaps" in c]
assert me == [want], me
i, j = run.index("exec_start bpfloader") if "exec_start bpfloader" in run else run.index("setprop bpf.progs_loaded 1"), \
    run.index("exec u:r:bpfloader:s0 root root -- /postinstall/bpfmaps " + sys.argv[3])
assert i < j == len(run) - 1, run
PY
}
rc() { cat > "$W/system/etc/init/$1"; }
run() { "$T/t" rc > "$T/o" 2>&1 || { cat "$T/o"; fail "bpf_maps_rc 出错"; }; }
SHAPE='# 1 2 3 第一行要留着\nservice x /bin/x\n    disabled\n\non load-bpf-programs\n    # exec_start bpfloader 写在注释里\n    write /proc/x 1\n\n    exec_start bpfloader\n    wait_for_prop bpf.progs_loaded 1\n    start netd'

newroot 37; printf "$SHAPE" | rc netbpfload.rc; run   # 末尾没有换行
order $W/system/etc/init/netbpfload.rc load-bpf-programs 37 || fail "17 的写法"
[ "$(head -1 $W/system/etc/init/netbpfload.rc)" = "# 1 2 3 第一行要留着" ] || fail "第一行变了"
[ "$(head -c "$(printf "$SHAPE" | wc -c)" $W/system/etc/init/netbpfload.rc)" = "$(printf "$SHAPE")" ] || fail "原来的内容变了"
[ -x $W/postinstall/bpfmaps ] || fail "程序没放上"
has "$(cat "$T/o")" "netbpfload.rc 里接在 bpfloader 后面跑" "日志"

newroot 36; printf "$SHAPE\n" >> $W/system/etc/init/hw/init.rc; run
order $W/system/etc/init/hw/init.rc load-bpf-programs 36 || fail "16 的写法"
newroot 35; printf 'on load_bpf_programs\r\n\texec_start bpfloader \r\n' | rc netbpfload.rc; run
order $W/system/etc/init/netbpfload.rc load_bpf_programs 35 || fail "15 的写法"
newroot 37; printf "$SHAPE\n" | rc netbpfload.rc; echo 'a vm.bpf_skip=1' > $W/tmp/cmdline; run
order $W/system/etc/init/netbpfload.rc load-bpf-programs 37 || fail "跳过 bpfloader 时"
has "$(cat "$T/o")" "已跳过 exec_start bpfloader" "跳过 bpfloader 时"
echo "ok   vinit：接在 bpfloader 后面，三种写法、开着 vm.bpf_skip 都对"

same() { # 说明：什么都不该变
    find $W/system -type f | xargs md5sum > "$T/m1"; grep -c ' /mnt' /proc/self/mountinfo > "$T/n1"; run
    find $W/system -type f | xargs md5sum | cmp - "$T/m1" && grep -c ' /mnt' /proc/self/mountinfo | cmp - "$T/n1" || fail "$1：动了东西"; }
newroot 34; printf "$SHAPE\n" | rc bpfloader.rc; same 14; grep -q 空表 "$T/o" && fail "14 不该说话"
newroot 37; rm $W/system/build.prop; printf "$SHAPE\n" | rc netbpfload.rc; same "没有 build.prop"
newroot 37; printf 'on x\n    start y\nservice z /z\n    exec_start bpfloader\n# exec_start bpfloader\n' | rc netbpfload.rc; same "没有这一行"; has "$(cat "$T/o")" "没找到" "没有这一行"
newroot 37; printf "$SHAPE\n" | rc netbpfload.rc; rmdir $W/postinstall; same "没有 /postinstall"; has "$(cat "$T/o")" "放不了程序（errno 2）" "没有 /postinstall"
newroot 37; printf "$SHAPE\n" | rc netbpfload.rc; rm $W/tmp/bpf/bpfmaps; same "没打包程序"; has "$(cat "$T/o")" "放不了程序（errno 2）" "没打包程序"
echo "ok   vinit：14 原样不动，认不出、放不了也只说一声"

for d; do
    newroot 0; cp "$d/build.prop" $W/system/build.prop; rm -f $W/system/etc/init/hw/init.rc
    for f in hw/init.rc netbpfload.rc bpfloader.rc; do [ ! -f "$d/etc/init/$f" ] || cp "$d/etc/init/$f" $W/system/etc/init/$f; done
    sdk=$(sed -n 's/^ro.build.version.sdk=//p' "$d/build.prop")
    if [ "$sdk" -lt 35 ]; then same "$d"; grep -q 空表 "$T/o" && fail "$d"; echo "ok   真 rc $(basename "$d")：API $sdk，不动"; continue; fi
    run; f=$(grep -l bpfmaps $W/system/etc/init/hw/init.rc $W/system/etc/init/*.rc) || { cat "$T/o"; fail "$d"; }
    on=$(awk '$1=="on"{t=$2} $1=="exec_start"&&$2=="bpfloader"{print t}' "$f"); order "$f" "$on" "$sdk" || fail "$d"
    echo "ok   真 rc $(basename "$d")：API $sdk，${f#$W} 的 on $on"
done
