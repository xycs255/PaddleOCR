#!/bin/bash
# 给合成服务多留一个周期（sftiming.h）的离线测试：照原版、谷歌 GSI、厂商系统的样子摆目录，跑 vinit 的 rom_run() 和 setup_root()，
# 看写出来的几份 build.prop。没有参数时要和去掉这一项的 vinit 逐字节一样；有参数时只多这七条。最后把代码故意写坏，每处都要被抓到。
# 要 root（独立的挂载命名空间）。不启动虚拟机，不影响主机的挂载，一分钟左右。
#
# 用法：sftiming-test.sh [真的 surfaceflinger…]     给了就再看一遍它们里面有没有那七个名字
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
CF=(-std=gnu11 -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all)
src() { mkdir -p "$1/x/y" "$1/x/gpu" "$1/bench/native"; cp "$HERE"/*.h "$HERE"/vinit.c "$HERE"/sftiming-test.c "$1/x/y/"; cp -r "$HERE/../gpu/include" "$1/x/gpu/"; cp "$HERE/../../bench/native/kgsl_uapi_min.h" "$1/bench/native/"; }

put() { mkdir -p "$(dirname "$1")"; printf "$2" > "$1"; }
SEVEN=(debug.sf.use_phase_offsets_as_durations debug.sf.late.sf.duration debug.sf.late.app.duration debug.sf.early.sf.duration debug.sf.early.app.duration debug.sf.earlyGl.sf.duration debug.sf.earlyGl.app.duration)
sfbin() { local f="$1"; shift; mkdir -p "$(dirname "$f")"; { head -c 70000 /dev/zero; printf 'debug.sf.late.sf.duration.experimental\0'; printf '%s\0' "$@"; head -c 70000 /dev/zero; } > "$f"; }
root() {  # 名字 system 的 sdk vendor 的 sdk
    local d="$T/r/$1"
    mkdir -p "$d"/{system/bin,vendor/etc,product/etc,system_ext/etc,odm/etc,debug_ramdisk,second_stage_resources,apex,mnt/vendor,dev/block,proc}
    put "$d/system/build.prop" "ro.build.version.sdk=$2\nro.build.id=X\n"
    put "$d/vendor/build.prop" "ro.vendor.build.version.sdk=$3\nro.surface_flinger.max_frame_buffer_acquired_buffers=3\n# debug.sf.early_phase_offset_ns=1\n"
    put "$d/product/etc/build.prop" "ro.product.x=1"
    put "$d/system_ext/etc/build.prop" ""
    put "$d/system/bin/init" x
    put "$d/system/etc/init/hw/init.rc" 'on init\n    setprop sys.use_memfd false\n\non init && property:ro.debuggable=1\n    start console\n'
    put "$d/system/etc/mkshrc" '# sh\n'
    put "$d/vendor/etc/fstab.ranchu" super
    put "$d/vendor/etc/vintf/manifest.xml" '<manifest version="1.0" type="device" target-level="7">\n</manifest>\n'
    sfbin "$d/system/bin/surfaceflinger" "${SEVEN[@]}"
}
maker() {  # 名字 [my_company 的 build.prop]：没给就是空目录
    root "$1" 36 34; mkdir "$T/r/$1/"{my_company,my_product}
    put "$T/r/$1-my_product/build.prop" 'import /my_product/more.prop\nimport /my_product/${ro.boot.prjname}/x.prop\np=1\n'; put "$T/r/$1-my_product/more.prop" 'q=1\n'
    [ -z "${2:-}" ] || put "$T/r/$1-my_company/build.prop" "$2"
    { printf 'vmrom 1\n'; [ -n "${2:-}" ] || echo 'empty /mnt/vendor/my_company'
      printf 'bind /mnt/vendor/my_company /my_company\nbind /mnt/vendor/my_product /my_product\nprop ro.soc.model=vsoc_arm64\nprop ro.two=a b\nend\n'; } > "$T/r/$1.plan"
}
standard() {  # 标准布局的厂商系统：属性接在 product 的后面
    root "$1" 36 34; printf 'vmrom 1\nlayout standard\nprop ro.two=a b\n%send\n' "${2:-}" > "$T/r/$1.plan"
}
CMD="androidboot.hardware=ranchu vm.prop.ro.sf.lcd_density=320"
go() {  # 程序 目录 输出放哪 命令行
    rm -rf "$3"; mkdir -p "$3"
    ASAN_OPTIONS=detect_leaks=0 timeout -k 2 20 unshare -m sh -ec '
        mount --make-rprivate /
        exec 3<"$1"
        mount --bind "$2" /mnt; mount -t tmpfs tmpfs /mnt/debug_ramdisk; mount -t tmpfs tmpfs /mnt/mnt; mkdir /mnt/mnt/vendor
        for d in my_company my_product; do if [ -d "$2-$d" ]; then mkdir /mnt/mnt/vendor/$d; mount --bind "$2-$d" /mnt/mnt/vendor/$d; mount -o remount,ro,bind /mnt/mnt/vendor/$d; fi; done
        w="$5"; mount -t tmpfs tmpfs "$w"; mkdir -p "$w/x/disk" "$w/x/out"; mount --bind "$3" "$w/x/out"; echo "$4" > "$w/x/cmdline"
        [ ! -e "$2.plan" ] || cp "$2.plan" "$w/x/plan"
        [ ! -d "$2-my_company" ] || touch "$w/x/company-disk"
        printf FUSE > "$w/x/sdcard"; mknod "$w/null" c 1 3
        mount --move "$w" /dev
        exec /proc/self/fd/3 run' sh "$1" "$2" "$3" "$4" "$T/w" > "$3.log" 2>&1
}
mkdir "$T/w"

group() { printf '%s\n' "${SEVEN[0]}=1" "${SEVEN[1]}=$1" "${SEVEN[2]}=$2" "${SEVEN[3]}=$1" "${SEVEN[4]}=$2" "${SEVEN[5]}=$1" "${SEVEN[6]}=$2"; }
line() { grep -h '^vinit: sf timing' "$1.log" | sed 's/^vinit: //' || true; }
same() { diff -r "$1" "$2" > "$T/diff" || { head -20 "$T/diff"; return 1; }; }
# 不写：和去掉这一项的 vinit 一样，日志有这一行
no() {  # 名字 目录 参数 日志
    go "$P" "$T/r/$2" "$O/$1" "$CMD $3" || { echo "[$1] 跑不完"; tail -5 "$O/$1.log"; return 1; }
    go "$T/base" "$T/r/$2" "$O/$1.base" "$CMD $3" || { echo "[$1] 对照的跑不完"; tail -5 "$O/$1.base.log"; return 1; }
    same "$O/$1.base" "$O/$1" || { echo "[$1] 不该写却和原来不一样"; return 1; }
    [ "$(line "$O/$1")" = "$4" ] || { echo "[$1] 日志是：$(line "$O/$1")"; return 1; }
    diff <(grep -v '^vinit: sf timing' "$O/$1.log") "$O/$1.base.log" > /dev/null || { echo "[$1] 别的日志变了"; return 1; }
}
# 写：每一份都只在最后多这七条（厂商系统 my_company 的也要有，标准布局是 product 的）
yes() {  # 名字 目录 参数 sf app 日志 该有几份
    local n=0 f std=""
    ! grep -qs '^layout standard$' "$T/r/$2.plan" || std=product
    go "$P" "$T/r/$2" "$O/$1" "$CMD $3" || { echo "[$1] 跑不完"; tail -5 "$O/$1.log"; return 1; }
    go "$T/base" "$T/r/$2" "$O/$1.base" "$CMD $3" || { echo "[$1] 对照的跑不完"; return 1; }
    [ "$(line "$O/$1")" = "$6" ] || { echo "[$1] 日志是：$(line "$O/$1")"; return 1; }
    for f in system vendor company company2 $std; do
        [ -e "$O/$1.base/$f" ] || continue
        cmp -s "$O/$1/$f" <(cat "$O/$1.base/$f"; group "$4" "$5") || { echo "[$1] $f 不对"; diff "$O/$1.base/$f" "$O/$1/$f"; return 1; }
        n=$((n + 1))
    done
    [ $n = "$7" ] || { echo "[$1] 只有 $n 份"; return 1; }
    [ -n "$std" ] || cmp "$O/$1/product" "$O/$1.base/product" || return 1
    # 再开一次机：副本都在内存盘里，写出来的一样
    go "$P" "$T/r/$2" "$O/$1.again" "$CMD $3" && same "$O/$1" "$O/$1.again" || { echo "[$1] 第二次开机不一样"; return 1; }
}

# ---- 目录 ----
root s14 34 34; root s17 37 34; root s13 33 33; root gsi13 33 34; maker mk; maker mkd 'c=1'
standard std; standard std-plan 'prop debug.sf.early_app_phase_offset_ns=5
'
root off-ro 34 34; echo 'ro.surface_flinger.vsync_event_phase_offset_ns=2000000' >> "$T/r/off-ro/vendor/build.prop"
root off-sf 34 34; printf '\n ro.surface_flinger.vsync_sf_event_phase_offset_ns = 1' >> "$T/r/off-sf/product/etc/build.prop"
root off-hi 34 34; put "$T/r/off-hi/odm/etc/build.prop" 'a=1\ndebug.sf.high_fps_late_sf_phase_offset_ns=-4000000'
root off-odd 34 34; put "$T/r/off-odd/new_part/build.prop" 'debug.sf.region_sampling_phase_offset_x_ns=1\n'; put "$T/r/off-odd/vendor/odm/etc/build.prop" 'a=1\n'
root dur 34 34; echo 'debug.sf.hwc.min.duration=17000000' >> "$T/r/dur/system/build.prop"
root exp 37 34; echo 'debug.sf.late.sf.duration.experimental=1' >> "$T/r/exp/vendor/build.prop"
root had 34 34; echo 'debug.sf.use_phase_offsets_as_durations=0' >> "$T/r/had/vendor/build.prop"
root lack 34 34; sfbin "$T/r/lack/system/bin/surfaceflinger" "${SEVEN[@]:0:6}" "${SEVEN[6]}x"
root nobin 34 34; rm "$T/r/nobin/system/bin/surfaceflinger"
root pipe 34 34; mkdir "$T/r/pipe/my_x"; mkfifo "$T/r/pipe/my_x/build.prop"
maker mk-comp 'debug.sf.early.app.duration=1'
maker mk-imp; echo 'debug.sf.early_gl_phase_offset_ns=1' >> "$T/r/mk-imp-my_product/more.prop"
maker mk-plan; sed -i 's/^prop ro.two=.*/prop debug.sf.early_app_phase_offset_ns=5/' "$T/r/mk-plan.plan"
maker mk-loop; echo 'import /my_product/more.prop' >> "$T/r/mk-loop-my_product/more.prop"
D=vm.sf.depth
# 刚好放得下、差一个字放不下：别的属性占到 2048 - 这一组。前面固定的是 49 + 23（lcd_density 那条）+ 一个换行一条
G=$(group 12500000 15666666 | wc -c)
fill() { local n=$((2048 - $(printf 'sys.use_memfd=true\nro.hw_timeout_multiplier=5\nro.sf.lcd_density=320\n' | wc -c) - G - 1 + $1)) s=""; while [ $n -gt 0 ]; do local k=$((n > 91 + 12 ? 91 : n)); s+=" vm.prop.a.b=$(printf 'x%.0s' $(seq $((k - 5))))"; n=$((n - k)); done; echo "$s"; }

miss() { bad=1; [ -z "${FAST:-}" ]; }   # 故意写坏的那些，有一处不对就够了
cases() {
    local bad=0 why
    "$P" fuzz || miss || return 1
    no none s14 "" "" || miss || return 1
    no none-mk mk "" "" || miss || return 1
    no none-tight s14 "vm.sf.tight=1" "" || miss || return 1
    no zero s14 $D=0 "sf timing off" || miss || return 1
    no zero-mk mk $D=0 "sf timing off" || miss || return 1
    yes stock14 s14 $D=8333333 12500000 15666666 "sf timing ok period=8333333 sf=12500000 app=15666666 tight=0" 2 || miss || return 1
    yes stock17 s17 $D=11111111 16666667 21222222 "sf timing ok period=11111111 sf=16666667 app=21222222 tight=0" 2 || miss || return 1
    yes tight s14 "$D=8333333 vm.sf.tight=1" 10833332 13966666 "sf timing ok period=8333333 sf=10833332 app=13966666 tight=1" 2 || miss || return 1
    yes tight0 s14 "$D=6060606 vm.sf.tight=0" 9090909 11121212 "sf timing ok period=6060606 sf=9090909 app=11121212 tight=0" 2 || miss || return 1
    yes maker mk $D=8333333 12500000 15666666 "sf timing ok period=8333333 sf=12500000 app=15666666 tight=0" 4 || miss || return 1
    yes maker-disk mkd "$D=6944444 vm.sf.tight=1" 9027777 11605554 "sf timing ok period=6944444 sf=9027777 app=11605554 tight=1" 4 || miss || return 1
    yes std std $D=8333333 12500000 15666666 "sf timing ok period=8333333 sf=12500000 app=15666666 tight=0" 3 || miss || return 1
    yes full s14 "$D=8333333$(fill 0)" 12500000 15666666 "sf timing ok period=8333333 sf=12500000 app=15666666 tight=0" 2 || miss || return 1
    no over s14 "$D=8333333$(fill 1)" "sf timing skipped（别的属性太多，放不下）" || miss || return 1
    while IFS='|' read -r n d a why; do no "$n" "$d" "$a" "sf timing skipped（$why）" || miss || return 1; done <<C
old|s13|$D=8333333|安卓 14 以上才行，这个是 33
gsi-old|gsi13|$D=8333333|安卓 14 以上才行，这个是 33
off-ro|off-ro|$D=8333333|/vendor/build.prop 里有 ro.surface_flinger.vsync_event_phase_offset_ns
off-sf|off-sf|$D=8333333|/product/etc/build.prop 里有 ro.surface_flinger.vsync_sf_event_phase_offset_ns
off-hi|off-hi|$D=8333333|/odm/etc/build.prop 里有 debug.sf.high_fps_late_sf_phase_offset_ns
off-odd|off-odd|$D=8333333|/new_part/build.prop 里有 debug.sf.region_sampling_phase_offset_x_ns
off-user|s14|$D=8333333 vm.prop.debug.sf.early_phase_offset_ns=1|启动参数 里有 debug.sf.early_phase_offset_ns
dur-user|s14|$D=8333333 vm.prop.debug.sf.late.sf.duration=9000000|启动参数 里有 debug.sf.late.sf.duration
dur|dur|$D=8333333|/system/build.prop 里有 debug.sf.hwc.min.duration
exp|exp|$D=8333333|/vendor/build.prop 里有 debug.sf.late.sf.duration.experimental
had|had|$D=8333333|/vendor/build.prop 里有 debug.sf.use_phase_offsets_as_durations
lack|lack|$D=8333333|/system/bin/surfaceflinger 里没有 debug.sf.earlyGl.app.duration
nobin|nobin|$D=8333333|读不了 /system/bin/surfaceflinger
pipe|pipe|$D=8333333|读不了 /my_x/build.prop
mk-imp|mk-imp|$D=8333333|/my_product/more.prop 里有 debug.sf.early_gl_phase_offset_ns
std-plan|std-plan|$D=8333333|厂商计划 里有 debug.sf.early_app_phase_offset_ns
mk-plan|mk-plan|$D=8333333|厂商计划 里有 debug.sf.early_app_phase_offset_ns
hz75|s14|$D=13333333|周期 13333333 不对
fast|s14|$D=3999999|周期 3999999 不对
minus|s14|$D=-8333333|周期 -8333333 不对
junk|s14|$D=8333333x|周期 8333333x 不对
empty|s14|$D=|周期  不对
C
    # 两个路径先看到哪个不一定
    no mk-comp mk-comp $D=8333333 "$(go "$P" "$T/r/mk-comp" "$O/peek" "$CMD $D=8333333"; line "$O/peek" | grep 'my_company/build.prop 里有 debug.sf.early.app.duration）')" || miss || return 1
    no mk-loop mk-loop $D=8333333 "sf timing skipped（读不了 /my_product/more.prop）" || miss || return 1
    return $bad
}

src "$T/real"
gcc "${CF[@]}" -o "$T/real/t" "$T/real/x/y/sftiming-test.c"
grep -vE '\bsf_timing\b|sftiming\.h' "$HERE/vinit.c" > "$T/real/x/y/base.c"
gcc "${CF[@]}" -DBASE -DVINIT='"base.c"' -o "$T/base" "$T/real/x/y/sftiming-test.c"
P="$T/real/t" O="$T/o"; mkdir "$O"
cases || { echo "没通过"; exit 1; }
echo "照原样：都对"

for f in "$@"; do
    root real 34 34; cp "$f" "$T/r/real/system/bin/surfaceflinger"
    yes real real $D=8333333 12500000 15666666 "sf timing ok period=8333333 sf=12500000 app=15666666 tight=0" 2 && echo "真的程序认得：$f" || { echo "真的程序不行：$f"; exit 1; }
done

bad=0
mut() {  # 名字 文件 原来 换成
    local w="$T/m"
    rm -rf "$w"; src "$w"; mkdir "$w/o"
    python3 -I - "$w/x/y/$2" "$3" "$4" <<'M'
import sys
f, a, b = sys.argv[1:]; s = open(f, encoding="utf-8").read(); assert s.count(a) == 1, (a, s.count(a)); open(f, "w", encoding="utf-8").write(s.replace(a, b))
M
    gcc "${CF[@]}" -Wno-unused-variable -Wno-unused-but-set-variable -Wno-unused-parameter -o "$w/t" "$w/x/y/sftiming-test.c" || { echo "编不过：$1"; bad=1; return; }
    if FAST=1 P="$w/t" O="$w/o" cases > "$w/log" 2>&1; then echo "没抓到：$1"; bad=1; else echo "抓到：$1（$(grep -m 1 -E '^\[|FAIL' "$w/log" | cut -c1-90)）"; fi
}
H=sftiming.h
mut one-short $H 'for (int i = 0; i < 3; i++) n += snprintf(add' 'for (int i = 0; i < 2; i++) n += snprintf(add'
mut no-on $H 'n = snprintf(add, sizeof add, SFT_ON "=1\n");' 'n = 0;'
mut no-offset $H '(memmem(k, n, OFF, sizeof OFF - 1) && ENDS(NS)) || ' ''
mut no-ro $H 'for (int i = 0; i < 2; i++) if (n == strlen(FATAL[i])' 'for (int i = 0; i < 1; i++) if (n == strlen(FATAL[i])'
mut no-dur $H 'ENDS(DUR) || ENDS(EXP)' 'ENDS(EXP)'
mut no-exp $H 'ENDS(DUR) || ENDS(EXP)' 'ENDS(DUR)'
mut no-user $H 'if (sft_text(-1, "启动参数", b, 0) < 0) return -1;' ''
mut no-plan $H 'if (sft_text(-1, "厂商计划", b, 0) < 0) return -1;' ''
mut no-import $H 'if (*p == '"'/'"' && !strchr' 'if (0 && !strchr'
mut no-parts $H 'sft_props(root) < 0 || ' ''
mut no-mnt $H '"/", "/system", "/vendor", "/mnt/vendor"' '"/system", "/vendor", "/mnt/vendor"'
mut no-bin $H ' || sft_known(root) < 0' ''
mut chunk $H 'have < 63 ? have : 63' 'have < 20 ? have : 20'
mut no-sdk $H 'if (sdk < 34 || old_api)' 'if (0)'
mut no-range $H ' || p < 4000000 || p >= 13333333' ''
mut no-room $H 'if ((size_t)n >= sz - used) ' 'if ((size_t)n >= sz - used + 1) '
mut zero $H 'if (!strcmp(v, "0")) { say("sf timing off"); return used; }' ''
mut formula $H '(p * 3 + 1) / 2' 'p'
mut late vinit.c '    rom_props(extra, used);
' '    rom_props(extra, used > 300 ? used - 300 : used);
'
mut uncalled vinit.c '    used = sf_timing(extra, sizeof extra, used);
' ''
[ $bad = 0 ] && echo "全部通过" || { echo "有没抓到的"; exit 1; }
