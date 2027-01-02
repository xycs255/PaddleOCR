#!/bin/bash
# SELinux 严格模式的离线测试：不启动虚拟机，不改镜像，不影响主机的挂载。要 root，要 secilc 和 python3-selinux（apt 里都有）。
#
# 用法：sel-test.sh 目录…            每个目录里要有 system.img 和 vendor.img（tools/lpunpack.py 解出来的），可以有 system_ext.img、product.img
#       SYSTEM_ONLY="目录…"          只有 system（可以有 system_ext、product）的：GSI、厂商系统。配第一个参数的 vendor
#       FULL=1                       再编一次带 neverallow 的（真机的系统在出厂时查，开机时不查；每个约 40 秒）
# 每套：1. 跑 setup_root + sel_setup，查换过的文件和标签；2. 照 init 的参数现编一次；3. sel-check.py 逐条查放行和拒绝；
#       4. 故意写坏五种规则，每种都要抓到（第四种要 FULL=1，第五种改的是系统的策略，不是 vendor 的）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PY="${PY:-/usr/bin/python3}"
"$PY" -I -c 'import sys; sys.path.insert(0, "/usr/lib/python3/dist-packages"); import selinux.audit2why' 2>/dev/null || PY="$(ls /usr/bin/python3.* | grep -v config | while read -r p; do "$p" -I -c 'import sys; sys.path.insert(0, "/usr/lib/python3/dist-packages"); import selinux.audit2why' 2>/dev/null && echo "$p" && break; done)"
[ -n "$PY" ] && command -v secilc >/dev/null || { echo "缺 secilc 或 python3-selinux"; exit 2; }
T="$(mktemp -d -p /var/tmp)"   # 不放 /tmp：下面会把它盖掉
trap 'rm -rf "$T"' EXIT
bad=0
for g in "" 29; do
    cmp <(python3 -I "$HERE/sel/gen.py" $g) "$HERE/sel/vm$g.cil" || { echo "  FAIL sel/vm$g.cil 不是 gen.py 生成的"; bad=1; }
done
gcc -Wall -Wextra -Werror -Wno-return-type -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/media"' -o "$T/sel-test" "$HERE/sel-test.c"
set +e   # 下面每一步自己看结果
FIRST=
[ $# -gt 0 ] && FIRST="$(cd "$1" && pwd)"

run() {   # 目录 vendor镜像 strict|std|none 输出目录。std = 严格，照标准布局的厂商系统换文件（rom.h 的 rom_std）
    mkdir -p "$4"
    printf 'androidboot.hardware=ranchu vm.sensors=1 vm.rkp=0 vm.vib=1,27,1:12 %s\n' "$([ "$3" != none ] && echo vm.selinux=strict)" > "$T/cmdline"
    D="$1" V="$2" S="$3" O="$4" SEL="$HERE/sel" X="$T" unshare -m bash -ec '
        mount -o ro,loop "$D/system.img" /media
        for p in system_ext product; do [ -f "$D/$p.img" ] && [ -d "/media/$p" ] && [ ! -L "/media/$p" ] && mount -o ro,loop "$D/$p.img" "/media/$p"; done
        mount -o ro,loop "$V" /media/vendor
        mount -t tmpfs tmpfs /media/debug_ramdisk
        mkdir "$X/r.$$"; mount -t tmpfs tmpfs "$X/r.$$"; r="$X/r.$$"
        mkdir "$r/rfs" "$r/sel"; mount -t ramfs ramfs "$r/rfs"; cp "$SEL"/* "$r/sel/"; cp "$X/cmdline" "$r/cmdline"
        mkdir "$r/rfs/gpu" "$r/rfs/bpf"; echo GPU > "$r/rfs/gpu/libvulkan_vm.so"; mkdir "$r/rfs/gpu/adreno"; for i in vulkan.ranchu.so vulkan.adreno.so; do echo "GP $i" > "$r/rfs/gpu/adreno/$i"; done; echo S > "$r/rfs/vmsens.so"; echo F > "$r/rfs/sdcard-fuse"; echo W > "$r/rfs/vmvib"; echo QPERF > "$r/rfs/vmqperf.so"
        echo B > "$r/rfs/bpf/bpfmaps"; echo M > "$r/rfs/bpf/romsoc"; echo U > "$r/rfs/bpf/swcodecui"; echo V > "$r/self"; chmod 755 "$r"/rfs/bpf/* "$r/rfs/sdcard-fuse" "$r/self"; cp "$X/sel-test" "$r/t"
        cp -a /dev/null "$r/null"; exec 5>&1; mount --move "$r" /tmp 2>/dev/null || mount --rbind "$r" /tmp
        mount -t tmpfs tmpfs /dev; cp -a /tmp/null /dev/null
        rc=0; /tmp/t x "$S" || rc=$?
        for i in system/etc/selinux vendor/etc/selinux system_ext/etc/selinux product/etc/selinux; do
            [ -d "/media/$i" ] && { mkdir -p "$O/$i"; cp -rL "/media/$i/." "$O/$i/"; }; done
        exit $rc'
}
compile() {   # 目录 输出 参数… ：照 init 的 OpenSplitPolicy
    local d="$1" o="$2" v f; shift 2
    v="$(cat "$d/vendor/etc/selinux/plat_sepolicy_vers.txt")"
    local a=("$d/system/etc/selinux/plat_sepolicy.cil" -m -M true -G -c 30 "$d/system/etc/selinux/mapping/$v.cil" -o "$o" -f /dev/null)
    for f in system/etc/selinux/mapping/$v.compat.cil system_ext/etc/selinux/{system_ext_sepolicy.cil,mapping/$v.cil,mapping/$v.compat.cil} \
             product/etc/selinux/{product_sepolicy.cil,mapping/$v.cil} vendor/etc/selinux/{plat_pub_versioned.cil,vendor_sepolicy.cil}; do
        [ -f "$d/$f" ] && a+=("$d/$f"); done
    secilc "${a[@]}" "$@"
}
ok() { if [ "$1" = 0 ]; then echo "  ok   $2"; else echo "  FAIL $2"; bad=1; fi; }

one() {   # 目录 vendor
    local o="$T/o" api
    rm -rf "$o"
    echo "==== $1"
    run "$1" "$2" none "$T/n" > "$T/none.log" 2>&1 && ok 0 "没开严格：什么也不多做" || { ok 1 "没开严格"; tail -5 "$T/none.log"; }
    cmp -s "$T/n/vendor/etc/selinux/vendor_sepolicy.cil" <(debugfs -R 'cat /etc/selinux/vendor_sepolicy.cil' "$2" 2>/dev/null); ok $? "没开严格：vendor 的策略一个字节没变"
    run "$1" "$2" strict "$o" > "$T/strict.log" 2>&1 && ok 0 "$(grep -a 'VMSEL on' "$T/strict.log" | sed 's/.*VMSEL/VMSEL/')，$(grep -a 'VMSEL labels' "$T/strict.log" | sed 's/.*VMSEL/VMSEL/')" ||
        { ok 1 "sel_setup"; grep -a 'FAIL\|漏了\|errno\|rror' "$T/strict.log" | head -20; }
    for f in "$o"/vendor/etc/selinux/precompiled_sepolicy.*.sha256; do [ -f "$f" ] && { [ "$(cat "$f")" = vinit ]; ok $? "${f##*/} 盖掉了，init 会现编"; }; done
    # 标准布局：product 是单独的分区才有这一说
    if [ -f "$1/product.img" ]; then
        run "$1" "$2" std "$T/std" > "$T/std.log" 2>&1 && ok 0 "标准布局的厂商系统：$(grep -a 'VMSEL labels' "$T/std.log" | sed 's/.*VMSEL/VMSEL/')" ||
            { ok 1 "标准布局的厂商系统"; grep -a 'FAIL\|漏了\|errno\|rror' "$T/std.log" | head -20; }
        grep -q 'vm_hidl' "$T/std/vendor/etc/selinux/vendor_sepolicy.cil" && ! grep -q 'vm_hidl' "$o/vendor/etc/selinux/vendor_sepolicy.cil" &&
            compile "$T/std" "$T/pol2" -N > "$T/c.log" 2>&1 && "$PY" -I "$HERE/sel-check.py" "$T/pol2" "$T/std" hidl; ok $? "补上 hwservicemanager 的：多的那一条有用，没补的没有"
        # 厂商系统：只记录不拦的域（sel_soft.h）。sel-check.py 上面已经照着 std 那份逐条查过名单和应用的域
        local sv="$T/std/vendor/etc/selinux/vendor_sepolicy.cil"
        grep -q 'vm_soft_' "$sv" && ! grep -q 'vm_soft_' "$o/vendor/etc/selinux/vendor_sepolicy.cil"; ok $? "$(grep -a 'VMSEL soft' "$T/std.log" | sed 's/.*VMSEL/VMSEL/')；不是厂商系统的没有这一段"
        echo '(optional vm_soft_x (typepermissive shell))' >> "$sv"
        "$PY" -I "$HERE/sel-check.py" "$T/pol2" "$T/std" hidl > "$T/w1" 2>&1 && ok 1 "故意写坏 6：shell 只记录不拦，没抓到" || { grep -q 'FAIL.*shell 不能只记录' "$T/w1"; ok $? "故意写坏 6：shell 只记录不拦，抓到了"; }
        rm -rf "$T/std"
    fi
    local t0=$(date +%s%N)
    compile "$o" "$T/pol" -N > "$T/c.log" 2>&1; ok $? "照 init 的参数编过（$((($(date +%s%N) - t0) / 1000000)) 毫秒，$(stat -c %s "$T/pol") 字节）"
    "$PY" -I "$HERE/sel-check.py" "$T/pol" "$o" || bad=1

    # 写坏的要抓得到
    local w="$o/vendor/etc/selinux/vendor_sepolicy.cil"
    cp "$w" "$T/good"
    echo '(allow untrusted_app vm_hostfs (file (read open)))' >> "$w"
    compile "$o" "$T/pol2" -N >/dev/null 2>&1 && "$PY" -I "$HERE/sel-check.py" "$T/pol2" "$o" > "$T/w1" 2>&1 && ok 1 "放开普通应用读共用目录：没抓到" || { grep -q 'FAIL.*vm_hostfs' "$T/w1"; ok $? "故意写坏 1：放开普通应用读共用目录，抓到了"; }
    cp "$T/good" "$w"; echo '(allow vm_ctl vm_no_such_type (file (read)))' >> "$w"
    compile "$o" "$T/pol2" -N >/dev/null 2>&1 && ok 1 "没有的类型：编过了" || ok 0 "故意写坏 2：提到没有的类型，编不过"
    cp "$T/good" "$w"
    echo '(typeattributeset vm_shm (zygote_tmpfs))' >> "$w"
    compile "$o" "$T/pol2" -N >/dev/null 2>&1 && "$PY" -I "$HERE/sel-check.py" "$T/pol2" "$o" > "$T/w1" 2>&1 && ok 1 "应用能写 zygote 的 JIT 代码：没抓到" || { grep -q 'FAIL.*zygote_tmpfs' "$T/w1"; ok $? "故意写坏 3：应用能写 zygote 的 JIT 代码，抓到了"; }
    cp "$T/good" "$w"
    # 第 5 种改的是另一个文件（系统的策略），单独存、单独恢复。删的是让 system_server 读得到 persist.sys.* 的两条
    local p="$o/system/etc/selinux/plat_sepolicy.cil" gone
    cp "$p" "$T/good-plat"
    sed -i -E '/^\(allow (system_server system_prop|coredomain core_property_type) \(file \([a-z ]*\)\)\)$/d' "$p"
    gone=$(($(wc -l < "$T/good-plat") - $(wc -l < "$p")))
    if [ "$gone" = 0 ]; then ok 1 "故意写坏 5：系统的策略里没找到要删的那两条，写法变了，没测成"
    elif ! compile "$o" "$T/pol2" -N >/dev/null 2>&1; then ok 1 "故意写坏 5：删掉 $gone 条以后编不过，没测成"
    elif "$PY" -I "$HERE/sel-check.py" "$T/pol2" "$o" > "$T/w1" 2>&1; then ok 1 "系统服务读不到 persist.sys. 的属性：没抓到（删了 $gone 条；要么还有别的规则放行，要么 sel-check.py 没查这一条）"
    else grep -q 'FAIL.*system_server system_prop file read' "$T/w1"; ok $? "故意写坏 5：系统服务读不到 persist.sys. 的属性，抓到了（删了 $gone 条）"; fi
    cp "$T/good-plat" "$p"
    if [ -n "${FULL:-}" ]; then
        echo '(allow shell system_file (file (write)))' >> "$w"
        compile "$o" "$T/pol2" > "$T/nv" 2>&1 || true
        local n0 n1; n1="$(grep -c "allow at .*vendor_sepolicy.cil:$(wc -l < "$w")\$" "$T/nv" || true)"
        [ "$n1" -gt 0 ]; ok $? "故意写坏 4：碰到 neverallow 的规则，查出来了"
        cp "$T/good" "$w"
        compile "$o" "$T/pol2" > "$T/nv" 2>&1 || true
        n0="$(grep -n '^; 虚拟安卓' "$w" | head -1 | cut -d: -f1)"
        n1="$(grep -o 'allow at .*vendor_sepolicy.cil:[0-9]*' "$T/nv" | sed 's/.*://' | awk -v n="$n0" '$1 >= n' | wc -l)"
        [ "$n1" = 0 ]; ok $? "我们的规则没有碰到 neverallow（这套系统自己带着 $(grep -c 'neverallow check failed' "$T/nv" || true) 处）"
    fi
}
for d in "$@"; do one "$(cd "$d" && pwd)" "$(cd "$d" && pwd)/vendor.img"; done
for d in ${SYSTEM_ONLY:-}; do one "$(cd "$d" && pwd)" "$FIRST/vendor.img"; done
[ $bad = 0 ] && echo "全部通过" || echo "有没通过的"
exit $bad
