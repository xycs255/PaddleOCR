#!/bin/bash
# 厂商整套系统的挂载计划（rom.h）的离线测试：现做几个小镜像，把 vinit 的 main() 从头跑到交给 init，检查挂载、改过的文件和日志。
# 要 root（循环设备、独立的挂载命名空间）、mkfs.erofs、mke2fs。不启动虚拟机，不影响主机的挂载，十几秒。
#
# 用法：rom-test.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
declare -A LOOP=()
trap 'for l in "${LOOP[@]}"; do losetup -d "$l" || true; done; rm -rf "$T"' EXIT
bad=()
ok() { echo "  ok   $*"; }
no() { echo "  FAIL $*"; bad+=("$*"); }

# ---- main() 里的先后：读计划 → 挂分区的循环（计划管的跳过）→ /debug_ramdisk → 照做 → setup_root ----
order="$(awk '
    /^int main\(/ { on = 1 }
    on && /^    rom_load\(\);/ { printf "load " }
    on && /^    for \(char \*name = strtok\(list/ { printf "loop " }
    on && /^        if \(rom_takes\(name\)\) continue;/ { printf "skip " }
    on && /^        const char \*type = detect_fs\(/ { printf "mount " }
    on && /^    must_mount\("tmpfs", NEWROOT "\/debug_ramdisk"/ { printf "debug_ramdisk " }
    on && /^    rom_run\(/ { printf "run " }
    on && /^    setup_root\(/ { printf "setup_root " }
    on && /^}/ { exit }' "$HERE/vinit.c")"
if [ "$order" = "load loop skip mount debug_ramdisk run setup_root " ]; then ok "main() 里的顺序"; else no "main() 里的顺序：$order"; fi

# ---- 叠加的来源名：以 overlay 开头的，安卓 16 QPR 的 init 会当成调试系统，当场中止（见 rom_do_overlay） ----
named="$(grep -nE 'mount\("overlay' "$HERE"/*.c "$HERE"/*.h || true)"
if [ -z "$named" ] && grep -q 'mount("vm", rom_fd' "$HERE/rom.h"; then ok "叠加的来源名"; else no "叠加的来源名：$named"; fi

# ---- 编译：现在的 vinit.c，和去掉带 rom、id、zram、sel、hapfile、parts 的那几行的（对照：没有计划时要一模一样） ----
CF=(-std=gnu11 -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all)
gcc "${CF[@]}" -o "$T/new" "$HERE/rom-test.c" & P=$!
grep -vE '\b(rom|id|zram|sel|sf|hapf|parts)_|\b(rom|id|zram|sel|sftiming|hapfile|parts)\.h' "$HERE/vinit.c" | sed "s#\"\.\./#\"$HERE/../#" > "$T/base.c"
gcc "${CF[@]}" -iquote "$HERE" -DBASE -DVINIT="\"$T/base.c\"" -o "$T/base" "$HERE/rom-test.c"
wait $P

# ---- 镜像 ----
put() { mkdir -p "$(dirname "$1")"; printf "$2" > "$1"; }
img() {  # 名字 类型：$T/i/<名字> 做成镜像，接上循环设备
    if [ "$2" = erofs ]; then mkfs.erofs "$T/$1.img" "$T/i/$1" > "$T/mkfs" 2>&1 || { cat "$T/mkfs"; exit 1; }
    else mke2fs -q -t ext4 -d "$T/i/$1" "$T/$1.img" 4M > "$T/mkfs" 2>&1 || { cat "$T/mkfs"; exit 1; }; fi
    attach "$1"
}
attach() { LOOP[$1]="$(losetup -r -f --show "$T/$1.img")"; }
I="$T/i"
mkdir -p "$T/r" "$I"/sys/{vendor,product,system_ext,metadata,dev,proc,sys,mnt,debug_ramdisk,postinstall,second_stage_resources,my_product,my_stock,my_company,my_preload}
ln -s /dev/r/canary "$I/sys/my_evil"
put "$I/sys/system/build.prop" 'ro.build.version.sdk=36\n'
put "$I/sys/system/bin/init" 'x'
put "$I/sys/system/bin/hwservicemanager" 'theirs\n'   # 系统自己有：别的用例里一个字都不该多
put "$I/sys/system/apex/com.sys.apex" 'S\n'
put "$I/sys/system/etc/init/hw/init.rc" 'on init\n    setprop sys.use_memfd false\n\non init && property:ro.debuggable=1\n    start console\n'
put "$I/vendor/build.prop" 'ro.vendor.build.version.sdk=34\n'
put "$I/vendor/etc/fstab.ranchu" 'super\n'
put "$I/vendor/etc/group" ''
put "$I/vendor/etc/passwd" 'vendor_old::2900:2900::/:/bin/sh'   # 末尾没有换行
put "$I/vendor/etc/permissions/android.hardware.fingerprint.xml" '<permissions/>\n'
put "$I/vendor/etc/permissions/android.hardware.bluetooth.xml" '<permissions><feature name="android.hardware.bluetooth" /></permissions>\n'
put "$I/vendor/etc/permissions/android.hardware.bluetooth_le.xml" '<permissions><feature name="android.hardware.bluetooth_le" /></permissions>\n'
put "$I/vendor/etc/vintf/manifest.xml" '<manifest version="1.0" type="device" target-level="7">\n    <hal format="aidl"><name>android.hardware.radio</name></hal>\n</manifest>\n'
put "$I/sys/system/lib64/lib_oplus_security.so" 'elf\n'
put "$I/sys/system/etc/mkshrc" '# sh\n'
put "$I/product/x" 'x'
put "$I/ext/apex/com.a.apex" 'A\n'; chmod 640 "$I/ext/apex/com.a.apex"; chown 1000 "$I/ext/apex/com.a.apex"
put "$I/ext/apex/com.android.vndk.v30.apex" '30\n'
put "$I/ext/apex/inner/x" 'X\n'
put "$I/ext/etc/vintf/blank.me" "content\n"
put "$I/ext/priv-app/PixelDisplayService/PixelDisplayService.apk" "apk\n"
put "$I/ext/bin/minidumpreader" 'elf\n'; put "$I/ext/bin/minidumpreader2" 'elf\n'
ln -s com.a.apex "$I/ext/apex/link"
put "$I/ext/etc/vintf/manifest.xml" '<!-- <vendor-ndk><version>34</version></vendor-ndk> -->\n<manifest version="1.0" type="framework">\n    <vendor-ndk>\n        <version>30</version>\n        <library>libbase.so</library>\n    </vendor-ndk>\n    <hal><version>34</version></hal>\n</manifest>\n'
put "$I/ext34/apex/com.android.vndk.v34.apex" 'maker 34\n'
put "$I/ext34/etc/vintf/manifest.xml" '<manifest version="1.0" type="framework">\n    <vendor-ndk><version>33</version></vendor-ndk>\n    <vendor-ndk>\n        <version> 34 </version>\n    </vendor-ndk>\n</manifest>\n'
put "$I/ext0/etc/x" 'x'
put "$I/my_product/build.prop" 'p=1\n'
put "$I/my_stock/app/s" 'stock\n'
put "$I/company/build.prop" 'c=1\nro.soc.model=maker'            # 末尾没有换行
put "$I/company/keep" 'K\n'
put "$I/company0/keep" 'K\n'
mkdir -p "$I/vndksrc/system/apex"
head -c 300000 /dev/urandom > "$I/vndksrc/system/apex/com.android.vndk.current.apex"
put "$I/vndksrc/system/bin/hwservicemanager" '14\n'; chmod 755 "$I/vndksrc/system/bin/hwservicemanager"
put "$I/vndksrc/system/lib64/libvintf.so" 'vintf 14\0/system/etc/vintf/manifest.xml\0x\0/system/manifest.xml\0y'; chmod 640 "$I/vndksrc/system/lib64/libvintf.so"; ln -s /apex/com.android.runtime/lib64/bionic/libc.so "$I/vndksrc/system/lib64/libc.so"
put "$I/vndksrc/system/etc/selinux/plat_hwservice_contexts" 'ctx 14\n'
ln -s /dev/r/want.apex "$I/vndksrc/system/apex/evil.apex"         # 外面真有这个文件
# 不怀好意的：绝对链接指着新根外面真有的东西；管道，打开会一直等
mkdir -p "$I/extevil/etc/vintf"; ln -s /dev/r/canary "$I/extevil/apex"; ln -s /dev/r/secret.xml "$I/extevil/etc/vintf/manifest.xml"
cp -a "$I/vendor" "$I/vendorevil"; rm "$I/vendorevil/etc/"{group,passwd}; ln -s /dev/r/secret "$I/vendorevil/etc/group"; mkfifo "$I/vendorevil/etc/passwd"
put "$I/compevil/keep" 'K\n'; ln -s /dev/r/secret "$I/compevil/build.prop"
# 叠加：product 和两个 my_* 里各有一份，看哪层在上面。Same 三处都有
O="$I/prodov"
put "$O/app/P/p" 'P\n'; put "$O/app/Same/v" 'product\n'; put "$O/priv-app/p" 'P\n'; put "$O/lib64/p" 'P\n'; put "$O/framework/p" 'P\n'
put "$O/etc/permissions/a.xml" 'product\n'; put "$O/etc/permissions/p.xml" 'P\n'; put "$O/media/p" 'P\n'; put "$O/media/audio/ui/u" 'product\n'; put "$O/media/audio/ui/p" 'P\n'
put "$O/etc/init/a.rc" '# service one /bin/no\non boot\n    start one\n  service one /bin/one \\\n   -a\n    class main\n    critical\nservice oneone /bin/x\nservice\ttwo /bin/two'
ln -s /dev/r/canary "$O/evil"; ln -s /dev/r/secret "$O/etc/init/evil.rc"
ln -s /vendor/etc "$O/vlink"; ln -s / "$O/rlink"; ln -s /my_company "$O/clink"; ln -s app "$O/applink"; ln -s /vendor/etc/init.rc "$O/etc/init/vlink.rc"
put "$I/vendor/etc/init.rc" 'service v /bin/v\n'
put "$I/ovreg/app/R/r" 'R\n'; put "$I/ovreg/app/Same/v" 'region\n'; put "$I/ovreg/media/r" 'R\n'; put "$I/ovreg/media/audio/ui/u" 'region\n'; put "$I/ovreg/perm/a.xml" 'region\n'; put "$I/ovreg/se/r" 'R\n'
put "$I/ovprod/app/M/m" 'M\n'; put "$I/ovprod/app/Same/v" 'my\n'; put "$I/ovprod/only/m" 'M\n'; put "$I/ovprod/file" 'x'; ln -s /dev/r/canary "$I/ovprod/evil"; ln -s /vendor/etc "$I/ovprod/vlink"
LONG=""; for i in $(seq 30); do d="long/$i$(printf 'x%.0s' $(seq 150))"; mkdir -p "$I/ovprod/$d"; LONG+="/my_product/$d:"; done
put "$I/ovprod/product_overlay/etc/permissions/a.xml" 'my\n'; put "$I/ovprod/product_overlay/media/audio/ui/u" 'my\n'
# 高通性能库的替身、画面合成的功能表：另备几份，别的用例里一个字都不多
cp -a "$I/sys" "$I/sysq"; put "$I/sysq/system/framework/QPerformance.jar" 'jar\n'; put "$I/sysq/system/lib64/libcompiler_rt.so" 'rt\n'
cp -a "$I/sysq" "$I/sysqnors"; put "$I/sysqnors/system/build.prop" 'ro.build.version.sdk=36\nconfig.disable_renderscript=true\n'
cp -a "$I/ext" "$I/extq"; put "$I/extq/lib64/libqti_performance.so" 'qti\n'
FX=vendor/etc/multimedia_display_feature_config.xml
mkdir -p "$I"/{feat,featoff,featodd}/vendor/etc
cat > "$I/feat/$FX" <<'X'
<?xml version="1.0" encoding="UTF-8"?>
<filter-conf><version>1</version>
    <!-- <feature name="Sharpness" enable="1"/> -->
    <features>
        <feature name="Sharpness2" enable="1"/>
        <feature myname="Sharpness" name="Other" enable="1"/>
        <feature name="Sharpness" enable="1">
            <scene name="Sharpness" enable="1"/>
        </feature>
        <feature name="curtain" enable="1">a</feature>
    </features>
</filter-conf>
X
sed 's/name="Sharpness" enable="1">/name="Sharpness" enable="0">/' "$I/feat/$FX" > "$I/featoff/$FX"
sed 's/name="Sharpness" enable="1">/name="Sharpness" enable="yes">/' "$I/feat/$FX" > "$I/featodd/$FX"
# 振动：底座的样品，和一加的波形表（编号重着、写坏的、注释里的各来一条）
VX=etc/vibrator/effect_waveform.xml
cp -a "$I/vendor" "$I/vibvendor"
put "$I/vibvendor/bin/hw/android.hardware.vibrator-service.example" 'SAMPLE\n'
put "$I/vibvendor/etc/init/vibrator-default.rc" 'service vendor.vibrator-default /vendor/bin/hw/android.hardware.vibrator-service.example\n    class hal\n    user nobody\n    group nobody\n'
mkdir -p "$I/vib/etc/vibrator" "$I/vib/etc/permissions"
cat > "$I/vib/$VX" <<'X'
<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<vibration_effect_map>
<!-- <effect effect_id="9" waveform_id="9" duration="9" type="RAM"/> -->
<effect effect_id="138" waveform_id="2" duration="1044" type="RTP" usage="NOTIFICATION" desc="b"/>
<effect effect_id="0" waveform_id="1" duration="35" type="RAM" usage="TOUCH" desc="a"/>
<effect effect_id="1" waveform_id="2" duration="45" type="RAM" usage="TOUCH" desc="b"/>
<effect effect_id="139" waveform_id="1" duration="1876" type="RTP" usage="NOTIFICATION" desc="b"/>
<effect effect_id="7" waveform_id="70000" duration="5" type="RAM"/>
<effect effect_id="7" waveform_id="8" duration="x" type="RAM"/>
<effect effect_id="7" waveform_id="8"/>
<effect effect_id="199" waveform_id="124" duration="16000" type="RTP" usage="RINGTONE" desc="c"/>
<ringtone_effect ringtone_name="Joyous" effect_id="199" waveform_id="3" duration="3"/>
</vibration_effect_map>
X
printf '<permissions>\n    <oplus-feature name="oplus.software.vibrator_qcom_lmvibrator" />\n</permissions>\n' > "$I/vib/etc/permissions/com.oppo.features_allnet_android.xml"
cp -a "$I/vib" "$I/vibnodecl"; sed -i 's/_lmvibrator"/_lmvibrator2"/' "$I/vibnodecl/etc/permissions/com.oppo.features_allnet_android.xml"
cp -a "$I/vib" "$I/vibnotable"; rm "$I/vibnotable/$VX"
cp -a "$I/vib" "$I/vibodd"; sed -i 's/duration/length/' "$I/vibodd/$VX"
cp -a "$I/vib" "$I/vibmore"; printf '<vibration_effect_map>\n<effect effect_id="500" waveform_id="501" duration="77" type="RTP"/>\n</vibration_effect_map>\n' > "$I/vibmore/etc/vibrator/effect_waveform_override.xml"
# 标准布局：product 里有 etc/build.prop 的（末尾没有换行）、只有老式两份的、那个文件是指到外面的链接的
put "$I/prodstd/etc/build.prop" 'p=1\nro.two=maker\nro.product.first_api_level=36'; put "$I/prodstd/etc/sysconfig/a.xml" '<config/>\n'; put "$I/prodstd/etc/x" 'X\n'; put "$I/prodstd/app/p" 'P\n'
put "$I/prodold/default.prop" 'd=1'; put "$I/prodold/build.prop" 'b=1\n'; put "$I/prodold/etc/sysconfig/a.xml" '<config/>\n'; put "$I/prodold/etc/x" 'X\n'
cp -a "$I/prodstd" "$I/prodlink"; ln -sf /dev/r/secret "$I/prodlink/etc/build.prop"
for i in prodstd prodold prodlink; do img $i erofs; done
# 相机配置：系统里 /odm 是真目录，里面是指到 /vendor/odm 的链接；底座的 /vendor/odm 里没有 etc、有别的、已经有一份
cp -a "$I/sys" "$I/sysodm"; mkdir "$I/sysodm/odm"; ln -s /vendor/odm/etc "$I/sysodm/odm/etc"; ln -s /vendor/odm/lib64 "$I/sysodm/odm/lib64"
cp -a "$I/vendor" "$I/vodm"; put "$I/vodm/odm/lib64/x" 'X\n'
cp -a "$I/vodm" "$I/vodmetc"; put "$I/vodmetc/odm/etc/y" 'Y\n'
cp -a "$I/vodm" "$I/vodmthere"; put "$I/vodmthere/odm/etc/camera/own" 'O\n'
img sysodm ext4; for i in vodm vodmetc vodmthere; do img $i erofs; done
for i in vibvendor vib vibnodecl vibnotable vibodd vibmore; do img $i erofs; done
img sysq ext4; img sysqnors ext4; img extq erofs; img feat erofs; img featoff erofs; img featodd erofs
img prodov erofs; img ovreg erofs; img ovprod erofs
img sys ext4; img vendor ext4; img vndksrc ext4; img my_stock ext4; img company ext4
for i in product ext ext34 ext0 my_product company0 extevil vendorevil compevil; do img $i erofs; done
head -c 65536 "$T/my_stock.img" > "$T/cut.img"; attach cut            # 认得出是 ext4，挂不上
head -c 65536 /dev/zero > "$T/junk.img"; attach junk                  # 认不出是什么

# ---- 跑 ----
# run <程序> <哪一种> "<名字>=<镜像> …"：ARGS 是另加的启动参数，计划在 $T/plan（没有就是没有计划），日志在 $T/log，返回程序的退出码
run() {
    local names="" nodes="" l
    for d in $3; do names+=",${d%%=*}"; l="${LOOP[${d#*=}]}"; nodes+=" ${l#/dev/loop}"; done
    echo "androidboot.hardware=ranchu vm.disks=${names#,} vm.prop.ro.sf.lcd_density=320 vm.prop.ro.soc.model=user${ARGS:+ $ARGS}" > "$T/cmdline"
    ASAN_OPTIONS=detect_leaks=0 timeout -k 2 10 unshare -mpf --mount-proc sh -ec '
        mount --make-rprivate /
        exec 3<"$1/$2"; T=$1; w=$3; shift 3
        mount -t tmpfs tmpfs "$T/r"; mkdir "$T/r/r" "$T/r/r/canary"
        cp "$T/cmdline" "$T/i/vndksrc/system/apex/com.android.vndk.current.apex" "$T/r/r/"; mv "$T/r/r/com.android.vndk.current.apex" "$T/r/r/want.apex"
        [ ! -e "$T/plan" ] || cp "$T/plan" "$T/r/r/"
        [ ! -e "$T/give" ] || cp -r "$T/give" "$T/r/r/"
        mkdir "$T/r/r/bpf"; [ "$w" = soc-none ] || { echo x > "$T/r/r/bpf/romsoc"; chmod 755 "$T/r/r/bpf/romsoc"; }
        [ "$w" = vib-noprog ] || echo OURS > "$T/r/r/vmvib"
        [ "$w" = perf-noshim ] || echo shim > "$T/r/r/vmqperf.so"
        echo secret > "$T/r/r/secret"; echo "<manifest type=\"framework\">
</manifest>" > "$T/r/r/secret.xml"
        mknod "$T/r/null" c 1 3
        for n; do i=$((${i:--1} + 1)); mknod "$T/r/ubd$(printf "\\$(printf %o $((97 + i)))")" b 7 $n; done
        mount --move "$T/r" /dev
        exec /proc/self/fd/3 "$w"' sh "$T" "$1" "$2" $nodes > "$T/log" 2>&1
}
# 日志里 rom 那几行要和标准输入一字不差
rom_log() { if diff <(cat) <(sed -n 's/^vinit: \(rom .*\|失败.*\)/\1/p' "$T/log") > "$T/diff"; then ok "[$1] 日志"; else no "[$1] 日志（< 应该有，> 实际）"; cat "$T/diff"; fi; }
expect() {  # 哪一种 该有的退出码 盘
    local st=0
    run new "$1" "$3" || st=$?
    grep -E '^  (ok  |FAIL)' "$T/log" || true
    if grep -q '^  FAIL' "$T/log" || [ $st != "$2" ]; then no "[$1] 退出码 $st（应该是 $2）"; sed 's/^/    | /' "$T/log" | tail -40; fi
}
MAIN="system=sys vendor=vendor system_ext=ext product=product"

echo "== 没有计划：和去掉 rom、id 那几行的一样"
rm -f "$T/plan"
for b in base new; do
    run $b plain "$MAIN userdata=junk init_boot=junk" || { no "[plain] $b 跑不完"; tail -20 "$T/log"; }
    mv "$T/log" "$T/log.$b"
done
if cmp "$T/log.base" "$T/log.new" && [ "$(grep -c '^M ' "$T/log.new")" -gt 15 ] && grep -q '交给 /system/bin/init' "$T/log.new" && ! grep -q '^vinit: rom' "$T/log.new"; then
    ok "日志 $(grep -c '^vinit' "$T/log.new") 行、挂载 $(grep -c '^M ' "$T/log.new") 个，一字不差"
else no "没有计划时和原来不一样"; diff "$T/log.base" "$T/log.new" || true; fi
ARGS=vm.rom.bt=1 expect plain-bt 0 "$MAIN userdata=junk init_boot=junk"   # 手工试：原版、GSI 也留着蓝牙

echo "== 正常的计划"
APEX="apex vndksrc /system/apex/com.android.vndk.current.apex /system_ext/apex com.android.vndk.v34.apex"
cat > "$T/plan" <<P
vmrom 1
# comment

disk my_product /mnt/vendor/my_product
disk my_stock /mnt/vendor/my_stock
empty /mnt/vendor/my_company
empty /mnt/vendor/my_preload
bind /mnt/vendor/my_product /my_product
bind /mnt/vendor/my_stock /my_stock
bind /mnt/vendor/my_company /my_company
bind /mnt/vendor/my_preload /my_preload
bind /mnt/vendor/my_stock /my_nowhere
bind /mnt/vendor/my_nothing /my_stock
$APEX
vendor-ndk 34
prop ro.soc.model=vsoc_arm64
prop ro.two=a b=c
file /mnt/vendor/my_company/etc/ext/a.b/vm.xml <a><b name="x.y"/> </a>
file /mnt/vendor/my_company/one 1
file /mnt/vendor/my_company/etc/ext/two 2
file /mnt/vendor/my_company/etc/config/com.vm.apps.xml <app><disable pkg="com.a.b" priority="1"/></app>
blank /system_ext/etc/vintf/blank.me
blank /system_ext/etc/none
blank /system_ext/etc/vintf
blank /system/lib64/lib_oplus_security.so
blank /system_ext/bin/minidumpreader
group vendor_launcher::2988:
group vendor_saures::2989:
passwd vendor_launcher::2988:2988::/:/bin/sh
end
P
ARGS=vm.rom.bt=1 expect full-bt 0 "$MAIN my_product=my_product my_stock=my_stock vndksrc=vndksrc userdata=junk init_boot=junk"   # 手工试：一加也留着蓝牙
expect full 0 "$MAIN my_product=my_product my_stock=my_stock vndksrc=vndksrc userdata=junk init_boot=junk"
# 从 main() 走到 hwc_patch() 时 rom_on 已经定了：厂商系统要打亮度补丁（这里的 vendor 没有 hwc3，所以说一声没打），没有计划的一个字都不提
if [ "$(grep 'brightness patch' "$T/log")" = "vinit: brightness patch skipped (nohwc)" ] && ! grep -q 'brightness patch' "$T/log.new"; then ok "只有厂商系统打 hwc3 的亮度补丁"
else no "hwc3 的亮度补丁：$(grep 'brightness patch' "$T/log" "$T/log.new")"; fi
rom_log full <<'L'
rom plan lines=26
rom ok disk /mnt/vendor/my_product erofs
rom ok disk /mnt/vendor/my_stock ext4
rom ok empty /mnt/vendor/my_company
rom ok empty /mnt/vendor/my_preload
rom ok bind /my_product
rom ok bind /my_stock
rom ok bind /my_company
rom ok bind /my_preload
rom warn bind /my_nowhere 没有这个目录（No such file or directory）
rom warn bind /my_stock 打不开来源（No such file or directory）
rom ok apex /system_ext/apex/com.android.vndk.v34.apex ext4
rom ok vendor-ndk /system_ext/etc/vintf/manifest.xml 加了 34
rom ok file /mnt/vendor/my_company/etc/ext/a.b/vm.xml
rom ok file /mnt/vendor/my_company/one
rom ok file /mnt/vendor/my_company/etc/ext/two
rom ok file /mnt/vendor/my_company/etc/config/com.vm.apps.xml
rom ok blank /system_ext/etc/vintf/blank.me
rom ok blank /system_ext/etc/none 没有，不用换
rom warn blank /system_ext/etc/vintf 打不开（Invalid argument）
rom ok blank /system/lib64/lib_oplus_security.so
rom ok blank /system_ext/bin/minidumpreader
rom bg cpus=0-3
rom soc on
rom ok prop /mnt/vendor/my_company/build.prop 2 条
rom ok group /vendor/etc/group 2 行
rom ok passwd /vendor/etc/passwd 1 行
rom done ok=21 warn=3 fail=0
L

echo "== 包里真的有 my_company"
printf 'vmrom 1\ndisk my_company /mnt/vendor/my_company\nbind /mnt/vendor/my_company /my_company\nprop ro.soc.model=vsoc_arm64\nprop ro.two=a b=c\nfile /mnt/vendor/my_company/x y\nend\n' > "$T/plan"
for w in company:company company-noprop:company0; do
    expect ${w%:*} 0 "$MAIN my_company=${w#*:}"
    rom_log ${w%:*} <<L
rom plan lines=5
rom ok disk /mnt/vendor/my_company $([ $w = company:company ] && echo ext4 || echo erofs)
rom ok bind /my_company
rom warn file /mnt/vendor/my_company/x 包里有 my_company，没有放
rom bg cpus=0-3
rom soc on
rom ok prop /mnt/vendor/my_company/build.prop 2 条
rom ok prop /my_company/build.prop 2 条
rom done ok=4 warn=1 fail=0
L
done

echo "== 后台用几个核"
printf 'vmrom 1\nend\n' > "$T/plan"
bg() {  # 哪一种 启动参数 日志里说的 交给 init 的（没有就是空）
    local ARGS="$2"
    expect "$1" 0 "$MAIN"
    if [ "$(sed -n 's/^vinit: rom bg //p' "$T/log")" = "$3" ]; then ok "[$1] $3"; else no "[$1] 日志：$(grep 'rom bg' "$T/log")"; fi
    if diff <(printf '%b' "${4:+\non boot\n$4}") <(sed -n '/^on property:oplus.opex.finish=1$/,$p' "$T/log" | tail -n +3) > "$T/diff"; then ok "[$1] init.rc"
    else no "[$1] init.rc（< 应该有，> 实际）"; cat "$T/diff"; fi
}
W="    write /dev/cpuset"
bg bg8 "" "cpus=0-3" "$W/background/cpus 0-3\n$W/restricted/cpus 0-3\n"
bg bg4 "test.ncpu=4" "cpus=0-1" "$W/background/cpus 0-1\n$W/restricted/cpus 0-1\n"
bg bg2 "test.ncpu=2" "cpus=all（2 个核）" ""
bg bg-off "vm.rom.bg=0" "cpus=all（8 个核）" ""
bg bg-shares "test.ncpu=7 vm.rom.bg=2" "cpus=0-2 shares=256" "$W/background/cpus 0-2\n$W/restricted/cpus 0-2\n    write /dev/cpuctl/background/cpu.shares 256\n"

echo "== 开完机后改 ro.soc.model"
soc() {  # 哪一种 启动参数 日志里说的 接进 init.rc 时用哪个域（空 = 不接）
    local ARGS="$2 vm.rom.bg=0"
    expect "$1" 0 "$MAIN"
    if [ "$(sed -n 's/^vinit: rom soc//p' "$T/log")" = "$3" ]; then ok "[$1]${3:- 不做，也不说}"; else no "[$1] 日志：$(grep 'rom soc' "$T/log")"; fi
    if diff <([ -z "$4" ] || printf '\non property:%s\n    exec_background u:r:'"$4"':s0 root root -- /postinstall/romsoc %s\n' sys.boot_completed=1 hide init.svc.zygote=restarting show 'sys.system_server.start_count=*' show init.svc.surfaceflinger=restarting show) \
        <(sed -n '/^on property:oplus.opex.finish=1$/,$p' "$T/log" | tail -n +3) > "$T/diff"; then ok "[$1] init.rc"
    else no "[$1] init.rc（< 应该有，> 实际）"; cat "$T/diff"; fi
}
soc soc-other "" "" ""                                  # 计划里没有这条属性
printf 'vmrom 1\nprop ro.soc.model=vsoc_arm64\nend\n' > "$T/plan"
soc soc "" " on" bpfloader
soc soc-off "vm.rom.soc=0" " off" ""
soc soc-none "" " 放不了程序（errno 2），没加" ""

echo "== 高通性能库的替身"
printf 'vmrom 1\nend\n' > "$T/plan"
perf() {  # 哪一种 启动参数 system system_ext 日志里说的
    local ARGS="$2"
    expect "$1" 0 "system=$3 vendor=vendor system_ext=$4 product=product"
    if [ "$(sed -n 's/^vinit: rom perf //p' "$T/log")" = "$5" ]; then ok "[$1] ${5:-一个字都不提}"; else no "[$1] 日志：$(grep 'rom perf' "$T/log")"; fi
}
NOPE="：没有性能库的替身，冷启动应用时系统服务可能崩"
perf perf "" sysq extq "ok"
perf perf-off "vm.rom.perf=0" sysq extq "off"
perf perf-noshim "" sysq extq "skipped（没带 vmqperf.so）$NOPE"
perf perf-noqti "" sysq ext "skipped（没有 libqti_performance.so）$NOPE"
perf perf-nors "" sysqnors extq "skipped（这个系统不载入 compiler_rt）$NOPE"
perf perf-fail "" sysq extq "skipped（Input/output error）$NOPE"

echo "== 画面合成的功能表"
FP=/my_product/$FX
printf 'vmrom 1\ndisk my_product /mnt/vendor/my_product\nbind /mnt/vendor/my_product /my_product\nfeature-off %s Sharpness\nend\n' "$FP" > "$T/plan"
feature() {  # 哪一种 启动参数 my_product 日志里说的
    local ARGS="$2" want="$I/$3/$FX"
    expect "$1" 0 "$MAIN my_product=$3"
    if [ "$(sed -n 's/^vinit: rom \([a-z]*\) feature-off /\1 /p' "$T/log")" = "$4" ]; then ok "[$1] $4"; else no "[$1] 日志：$(grep 'feature-off' "$T/log")"; fi
    [ "$1" != feature ] || want="$I/featoff/$FX"   # 只差那一个字符
    if diff "$want" <(sed '1,/^FEATURE$/d; /^  \(ok  \|FAIL\)/d' "$T/log") > "$T/diff"; then ok "[$1] 内容"; else no "[$1] 内容"; cat "$T/diff"; fi
}
feature feature "" feat "ok $FP Sharpness"
feature feature-keep "vm.rom.feature=0" feat "ok $FP Sharpness 启动参数说不关"
feature feature-was "" featoff "ok $FP Sharpness 本来就关着"
feature feature-odd "" featodd "warn $FP Sharpness 写法不认识，没有动"
sed -i 's/ Sharpness$/ Nobody/' "$T/plan"
feature feature-none "" feat "ok $FP Nobody 表里没有，不用关"
sed -i 's/ Nobody$/ Sharpness/' "$T/plan"
expect bg-nofeature 0 "$MAIN my_product=my_product"
if grep -q "rom ok feature-off $FP Sharpness 没有这份表，不用关" "$T/log"; then ok "[feature] 没有这份表"; else no "[feature] 没有这份表"; fi

echo "== 厂商的触感：换上 vmvib 才登记功能"
VP="haptics /my_product/$VX oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type"
SLOT="$HERE/../../bench/android/app/src/main/java/com/xycs/vmbench/rom/RomSlot.java"   # App 写的就是这一行
if grep -qF "WAVES = \"/my_product/$VX\"" "$SLOT" && grep -qF 'HAPTICS = {"oplus.software.vibrator_lmvibrator", "oplus.software.vibrator_qcom_lmvibrator", "oplus.hardware.vibrator_xlinear_type"}' "$SLOT"; then ok "和 App 写的一样"; else no "和 App 写的不一样"; fi
printf 'vmrom 1\ndisk my_product /mnt/vendor/my_product\nempty /mnt/vendor/my_company\nbind /mnt/vendor/my_product /my_product\nbind /mnt/vendor/my_company /my_company\n%s\nend\n' "$VP" > "$T/plan"
VC="1,27,1:12.7:5" VQ="：厂商自己的触感不会振"
FEAT='<oplus-config><oplus-feature name="oplus.software.vibrator_lmvibrator"/><oplus-feature name="oplus.software.vibrator_qcom_lmvibrator"/><oplus-feature name="oplus.hardware.vibrator_xlinear_type"/></oplus-config>'
vib() {  # 哪一种 启动参数 vendor my_product 日志里说的（几行用 | 隔开） 程序（OURS/SAMPLE）后面的参数，空 = 没换 [登记了没有]
    local ARGS="$2" own="$6" prog=SAMPLE xml=没有
    [ -z "$own" ] || prog=OURS
    [ -z "${7:-}" ] || xml="$FEAT"
    expect "$1" 0 "system=sys vendor=$3 system_ext=ext product=product my_product=$4"
    if [ "$(sed -n 's/^vinit: vmvib //p' "$T/log" | paste -sd'|')" = "$5" ]; then ok "[$1] ${5:-一个字都不提}"; else no "[$1] 日志：$(grep 'vmvib' "$T/log")"; fi
    if [ "$(sed -n 's/^VIB //p' "$T/log")" = "$prog" ] && [ "$(sed -n 's/^XML //p' "$T/log" | head -1)" = "$xml" ] &&
       grep -qxF "service vendor.vibrator-default /vendor/bin/hw/android.hardware.vibrator-service.example${own:+ $own}" "$T/log"; then ok "[$1] 程序、参数、功能"
    else no "[$1] 程序、参数、功能"; grep -A12 '^VIB' "$T/log" || true; fi
}
WV="1:35.2:45.124:16000"
vib vib "vm.vib=$VC" vibvendor vib "rom waves=3|ok $VC|rom ok" "$VC $WV" yes
vib vib-more "vm.vib=$VC" vibvendor vibmore "rom waves=4|ok $VC|rom ok" "$VC $WV.501:77" yes
vib vib-noarg "" vibvendor vib "" ""
vib vib-off "vm.vib=$VC vm.vib_rom=0" vibvendor vib "rom skipped（启动参数说不要）$VQ|ok $VC" "$VC"
vib vib-nodecl "vm.vib=$VC" vibvendor vibnodecl "rom skipped（系统没说是这一种马达）$VQ|ok $VC" "$VC"
vib vib-notable "vm.vib=$VC" vibvendor vibnotable "rom skipped（没有波形表，或者不认识）$VQ|ok $VC" "$VC"
vib vib-odd "vm.vib=$VC" vibvendor vibodd "rom skipped（波形表里没有最常用的两个）$VQ|ok $VC" "$VC"
vib vib-noprog "vm.vib=$VC" vibvendor vib "skipped（没带 vmvib）：虚拟机里不会振动" ""
sed -i '/^haptics/d' "$T/plan"
vib vib-plain "vm.vib=$VC" vibvendor vib "ok $VC" "$VC"

echo "== 已经有的、没有的"
printf 'vmrom 1\n%s\nvendor-ndk 34\nend\n' "$APEX" > "$T/plan"
expect there 0 "system=sys vendor=vendor system_ext=ext34 product=product vndksrc=vndksrc"
rom_log there <<'L'
rom plan lines=2
rom warn apex /system_ext/apex/com.android.vndk.v34.apex 本来就有同名的，没有动
rom ok vendor-ndk /system_ext/etc/vintf/manifest.xml 本来就有 34
rom bg cpus=0-3
rom done ok=1 warn=1 fail=0
L
printf 'vmrom 1\n%s\n%s\n%s\n%s\nvendor-ndk 34\nend\n' "$APEX" "apex vndksrc /system/apex/none.apex /system/apex a.apex" "apex nodisk /a.apex /system/apex a.apex" "${APEX/system_ext/system}" > "$T/plan"
expect nodir 0 "system=sys vendor=vendor system_ext=ext0 product=product vndksrc=vndksrc"
rom_log nodir <<'L'
rom plan lines=5
rom warn apex /system_ext/apex/com.android.vndk.v34.apex 添不进去（No such file or directory）
rom warn apex /system/apex/a.apex 盘里没有要的文件（No such file or directory）
rom warn apex /system/apex/a.apex vm.disks 里没有这块盘
rom ok apex /system/apex/com.android.vndk.v34.apex ext4
rom warn vendor-ndk /system_ext/etc/vintf/manifest.xml 打不开（No such file or directory）
rom bg cpus=0-3
rom done ok=1 warn=4 fail=0
L

echo "== 重做 apex 目录的中途出错"
printf 'vmrom 1\n%s\nend\n' "$APEX" > "$T/plan"
for w in "fail-bind:Input/output error" "fail-move:Operation not permitted"; do
    expect ${w%%:*} 0 "$MAIN vndksrc=vndksrc"
    printf 'rom plan lines=1\nrom warn apex /system_ext/apex/com.android.vndk.v34.apex 添不进去（%s）\nrom bg cpus=0-3\nrom done ok=0 warn=1 fail=0\n' "${w#*:}" | rom_log ${w%%:*}
done

echo "== 镜像里的链接指着外面"
cat > "$T/plan" <<P
vmrom 1
disk my_product /mnt/vendor/my_product
disk my_company /mnt/vendor/my_company
bind /mnt/vendor/my_product /my_evil
bind /mnt/vendor/my_company /my_company
$APEX
apex vndksrc /system/apex/evil.apex /system/apex b.apex
vendor-ndk 34
prop a=1
group g::1:
passwd p::1:1::/:/bin/sh
end
P
expect evil 0 "system=sys vendor=vendorevil system_ext=extevil product=product my_product=my_product my_company=compevil vndksrc=vndksrc"
rom_log evil <<'L'
rom plan lines=10
rom ok disk /mnt/vendor/my_product erofs
rom ok disk /mnt/vendor/my_company erofs
rom warn bind /my_evil 没有这个目录（No such file or directory）
rom ok bind /my_company
rom warn apex /system_ext/apex/com.android.vndk.v34.apex 添不进去（No such file or directory）
rom warn apex /system/apex/b.apex 盘里没有要的文件（No such file or directory）
rom warn vendor-ndk /system_ext/etc/vintf/manifest.xml 打不开（No such file or directory）
rom bg cpus=0-3
rom warn prop /mnt/vendor/my_company/build.prop 盖不上（File exists）
rom warn prop /my_company/build.prop 盖不上（File exists）
rom warn group /vendor/etc/group 打不开（No such file or directory）
rom warn passwd /vendor/etc/passwd 打不开（Invalid argument）
rom done ok=3 warn=8 fail=0
L

echo "== 开机广播少叫醒几个（App 的 RomCalm）"
# 名单从 RomCalm.java 里取，拼成 App 写的那一长行：vinit 要照单收下
JAVA="$HERE/../../bench/android/app/src/main/java/com/xycs/vmbench/rom/RomCalm.java"
CALM="$(sed -n 's/^      "\([a-zA-Z0-9._]*\) \([a-zA-Z0-9._]*\)".*/<component-override package="\1"><component class="\2" enabled="false"\/><\/component-override>/p' "$JAVA" | tr -d '\n')"
if [ "$(grep -o '<component ' <<<"$CALM" | wc -l)" -ge 5 ]; then ok "[calm] 名单"; else no "[calm] 从 RomCalm.java 里取不到名单"; fi
FEW="$(sed -n '/ FEW = /s/AM + "/\n/gp' "$JAVA" | sed -n 's/^\([a-z_]*=[0-9]*\)".*/prop persist.sys.activity_manager_native_boot.\1/p')"
if [ "$(wc -l <<<"$FEW")" = 2 ]; then ok "[calm] 两个属性"; else no "[calm] 从 RomCalm.java 里取不到属性"; fi
calm() {  # 哪一种 计划里 file 那一行。两个开关都打开的样子
    printf 'vmrom 1\nempty /mnt/vendor/my_company\nbind /mnt/vendor/my_company /my_company\n%s\n%s\nend\n' "$FEW" "$2" > "$T/plan"
    expect "$1" 0 "$MAIN"
}
calm calm "file /mnt/vendor/my_company/etc/sysconfig/com.vm.boot.xml <config>$CALM</config>"
if [ "$(sed -n 's/^CALM //p' "$T/log")" = "<config>$CALM</config>" ]; then ok "[calm] 内容"; else no "[calm] 内容不一样"; fi
rom_log calm <<'L'
rom plan lines=5
rom ok empty /mnt/vendor/my_company
rom ok bind /my_company
rom ok file /mnt/vendor/my_company/etc/sysconfig/com.vm.boot.xml
rom bg cpus=0-3
rom ok prop /mnt/vendor/my_company/build.prop 2 条
rom done ok=4 warn=0 fail=0
L

echo "== 标准布局：没有 my_*"
if grep -qF '"vmrom 1\nlayout standard\n"' "$SLOT"; then ok "[std] 和 App 写的一样"; else no "[std] App 不是这么写的"; fi
cat > "$T/plan" <<P
vmrom 1
layout standard
overlay /product/app /system_ext/apex:/product/app
vendor-ndk 34
prop ro.product.first_api_level=34
prop ro.two=a b=c
file /product/etc/sysconfig/com.vm.boot.xml <config>$CALM</config>
file /product/etc/sysconfig/com.vm.adapt.xml <config/>
group vendor_x::5001:
end
P
BT_LINE="rom bluetooth 标准布局：功能声明留着，状态是关"
# 有 QPerformance.jar、有高通性能库、vendor 没有 hwc3：替身和亮度补丁一个字都不提
for w in std:prodstd std-old:prodold std-link:prodlink; do
    expect ${w%:*} 0 "system=sysq vendor=vendor system_ext=extq product=${w#*:}"
    case $w in
        std:*) P="ok prop /product/etc/build.prop 2 条" E="ok=6 warn=0" O="ok overlay /product/app 2 层" ;;
        std-old:*) P="ok prop /product/etc/build.prop 2 条，本来没有这个文件" E="ok=6 warn=0" O="ok overlay /product/app 没有这个目录，不用挂" ;;
        *) P="warn prop /product/etc/build.prop 添不进去（File exists）" E="ok=5 warn=1" O="ok overlay /product/app 2 层" ;;
    esac
    rom_log ${w%:*} <<L
rom plan lines=7
rom layout standard（只给一加、OPPO、realme 的几处改动不做）
rom $O
rom ok vendor-ndk /system_ext/etc/vintf/manifest.xml 加了 34
rom ok file /product/etc/sysconfig/com.vm.boot.xml
rom ok file /product/etc/sysconfig/com.vm.adapt.xml
rom bg cpus=0-3
rom $P
rom ok group /vendor/etc/group 1 行
rom done $E fail=0
rom fingerprint 标准布局：功能声明留着（没有录入）
$BT_LINE
L
    if grep -qE 'brightness patch|rom perf|rom soc|vmvib' "$T/log"; then no "[${w%:*}] 给 OPLUS 的也做了"; else ok "[${w%:*}] 给 OPLUS 的都没做"; fi
done
if [ "$(sed -n 's/^CALM //p' "$T/log")" = "<config>$CALM</config>" ]; then ok "[std] 组件名单的内容"; else no "[std] 组件名单的内容不一样"; fi
expect std-none 0 "$MAIN"   # product 里连 etc 都没有
rom_log std-none <<L
rom plan lines=7
rom layout standard（只给一加、OPPO、realme 的几处改动不做）
rom ok overlay /product/app 没有这个目录，不用挂
rom ok vendor-ndk /system_ext/etc/vintf/manifest.xml 加了 34
rom warn file /product/etc/sysconfig/com.vm.boot.xml 添不进去（No such file or directory）
rom warn file /product/etc/sysconfig/com.vm.adapt.xml 添不进去（No such file or directory）
rom bg cpus=0-3
rom warn prop /product/etc/build.prop 添不进去（No such file or directory）
rom ok group /vendor/etc/group 1 行
rom done ok=3 warn=3 fail=0
rom fingerprint 标准布局：功能声明留着（没有录入）
$BT_LINE
L
# 系统里没有 hwservicemanager：从 14 原版里补上，只在真没有的时候
cp "$T/plan" "$T/plan.std"
printf 'vmrom 1\nlayout standard\nend\n' > "$T/plan"
cp -a "$I/sys" "$I/syslack"; rm "$I/syslack/system/bin/hwservicemanager"; put "$I/syslack/system/etc/selinux/x" 'x\n'; put "$I/syslack/system/etc/vintf/manifest.xml" 'theirs 9.0\n'; img syslack ext4
cp -a "$I/syslack" "$I/sysctx"; put "$I/sysctx/system/etc/selinux/plat_hwservice_contexts" 'theirs\n'
ln -s /system_ext/bin/hwservicemanager "$I/sysctx/system/bin/hwservicemanager"; img sysctx ext4   # 15 起原版留的那个链接，程序没带所以断着；syslack 连它也没有
cp -a "$I/vndksrc" "$I/vndktwo"; printf 'vintf old\0/system/etc/vintf/manifest.xml\0/system/manifest.xml\0/system/manifest.xml\0' > "$I/vndktwo/system/lib64/libvintf.so"; img vndktwo ext4   # 不是我们认识的那份：路径多了一处
mkdir "$I/vndkold"; put "$I/vndkold/system/x" 'x'; img vndkold ext4
cp -a "$I/ext" "$I/extsm"; ln -s /vendor/none "$I/extsm/bin/hwservicemanager"; img extsm ext4   # 链接断了也算有同名的，不盖
HW=/system_ext/bin/hwservicemanager; GOT="ok hidl $HW 系统里没有，用安卓 14 原版的，带了清单"; EXT0="system_ext=ext vndksrc=vndksrc"
hidl() {  # 哪一种 启动参数 盘 日志里说的
    ARGS="$2" expect "$1" 0 "${3%% *} vendor=vendor product=product ${3#* }"
    if [ "$(sed -n 's/^vinit: rom \(\(ok\|warn\) hidl .*\|lack .*\)/\1/p' "$T/log")" = "$4" ]; then ok "[$1] 日志"; else no "[$1] 日志：$(grep 'rom' "$T/log")"; fi
}
hidl hidl "" "system=syslack $EXT0" "$GOT"
# 清单是好好的 XML，列的就是这几样：多一样没人登记的，来找的人会一直等；少一样的后果见 rom.h 的 HIDL_XML
if python3 -I -c '
import sys, xml.etree.ElementTree as E
t = sys.stdin.read()
m = E.fromstring(t[t.index("<manifest"):t.index("</manifest>") + 11])
print(m.get("version"), m.get("type"), *[h.get("format") + ":" + h.findtext("transport")[0] + ":" + h.findtext("name") + h.findtext("fqname") for h in m], sep="\n")
' < <(sed -n '/^HIDLXML /,$p' "$T/log") | diff - <(printf '%s\n' 1.0 framework hidl:h:android.hidl.manager@1.2::IServiceManager/default hidl:h:android.hidl.token@1.0::ITokenManager/default \
    hidl:p:android.hidl.memory@1.0::IMapper/ashmem hidl:h:android.hardware.media.c2@1.2::IComponentStore/software hidl:h:android.system.wifi.keystore@1.0::IKeystore/default); then ok "[hidl] 清单"; else no "[hidl] 清单"; fi
hidl hidl-ctx "" "system=sysctx $EXT0" "$GOT"
hidl hidl-old "" "system=syslack system_ext=ext vndksrc=vndktwo" "${GOT%带了清单}清单在 /system"
hidl hidl-none-have "" "system=sys $EXT0" ""
hidl hidl-none-off vm.rom.lack=0 "system=syslack $EXT0" "lack off"
hidl hidl-none-disk "" "system=syslack system_ext=ext" "warn hidl $HW vm.disks 里没有这块盘"
hidl hidl-none-old "" "system=syslack system_ext=ext vndksrc=vndkold" "warn hidl $HW 盘里没有要的文件（No such file or directory）"
hidl hidl-none-dir "" "system=syslack system_ext=ext0 vndksrc=vndksrc" "warn hidl $HW 添不进去（No such file or directory）"
hidl hidl-none-name "" "system=syslack system_ext=extsm vndksrc=vndksrc" "warn hidl $HW 添不进去（File exists）"
# 反复 SIGILL 的服务：那段脚本换成假的 dmesg、setprop 真跑
ARGS="" expect hidl 0 "system=syslack vendor=vendor product=product $EXT0"
mkdir -p "$T/ill"/{ext,prod}; printf 'service edge.tpu /a\nservice  odd /b\n' > "$T/ill/ext/a.rc"; printf 'service prod@1.0 /a\n' > "$T/ill/prod/b.rc"
S() { echo "[    5.123456] init: Service '$1' (pid $2) received SIG$3"; }
{ S edge.tpu 1 ILL; S zygote 2 ILL; S prod@1.0 3 "ILL oneshot service took 0.1 seconds"; S other 4 ABRT; S zygote 5 ILL; S other 6 ABRT; echo "[ 6.0] x \$HOME * 'a' received SIGILL"
  S edge.tpu 7 ILL; S edge 8 ILL; S edge 9 ILL; S prod@1.0 10 ILL; S edge.tpu 11 ILL; } > "$T/ill/dmesg"
printf '#!/bin/sh\n[ "$*" = -w ] && cat "$F/dmesg"\n' > "$T/ill/dm"; printf '#!/bin/sh\necho "$*" >> "$F/args"\n' > "$T/ill/sp"; chmod 755 "$T/ill"/{dm,sp}
sed -n 's/^ILLSH //p' "$T/log" | sed "s/\\$\\$/\$/g; s#dmesg#$T/ill/dm#; s#setprop#$T/ill/sp#; s#/system_ext/etc/init#$T/ill/ext#; s#/product/etc/init#$T/ill/prod#; s#/dev/kmsg#\$F/kmsg#; s#> \$F#>> \$F#" > "$T/ill/play"
for sh in sh bash; do
    : > "$T/ill/args"; : > "$T/ill/kmsg"; F="$T/ill" $sh "$T/ill/play" || true
    if diff <(printf 'ctl.stop %s\n' edge.tpu prod@1.0 edge.tpu) "$T/ill/args" && [ "$(grep -c '^vinit: rom ok svc [a-z.@0-9]* 一直崩' "$T/ill/kmsg")" = 3 ]; then ok "[ill] $sh：第二次才停，只停厂商写的"; else no "[ill] $sh"; cat "$T/ill/play" "$T/ill/kmsg"; fi
done
mv "$T/plan.std" "$T/plan"
# 厂商自己读波形文件的触感：放一个目录，里面每个名字都是空目录
cp "$T/plan" "$T/plan.std"
sed -i '$i hapfiles /vendor/etc/awa .he 10_back,A_simple_password,D_click,D_click' "$T/plan"
hap() {  # 哪一种 启动参数 vendor 日志里说的 参数（空 = 没换）
    local ARGS="$2" prog=SAMPLE
    [ -z "$5" ] || prog=OURS
    expect "$1" 0 "system=sysq vendor=$3 system_ext=extq product=prodstd"
    if [ "$(sed -n 's/^vinit: vmvib //p' "$T/log" | paste -sd'|')" = "$4" ]; then ok "[$1] $4"; else no "[$1] 日志：$(grep 'vmvib' "$T/log")"; fi
    if [ "$(sed -n 's/^VIB //p' "$T/log")" = "$prog" ] && grep -qxF "service vendor.vibrator-default /vendor/bin/hw/android.hardware.vibrator-service.example${5:+ $5}" "$T/log" &&
       grep -q '^vinit: rom done ok=6 warn=0 fail=0$' "$T/log"; then ok "[$1] 程序、参数，别的照旧"; else no "[$1] 程序、参数"; grep -A6 '^VIB\|rom done' "$T/log" || true; fi
}
HQ="：厂商自己的触感不会振"
hap hap "vm.vib=$VC" vibvendor "files ok 3 /vendor/etc/awa|ok $VC" "$VC - /vendor/etc/awa"
hap hap-off "vm.vib=$VC vm.vib_files=0" vibvendor "files skipped（启动参数说不要）$HQ|ok $VC" "$VC"
hap hap-noarg "" vibvendor "" ""
cp -a "$I/vibvendor" "$I/hapvendor"; put "$I/hapvendor/etc/awa/10_back.he" 'maker\n'; img hapvendor ext4
hap hap-there "vm.vib=$VC" hapvendor "files skipped（底座里本来就有）$HQ|ok $VC" "$VC"
rm -rf "$I/hapvendor"; losetup -d "${LOOP[hapvendor]}"; unset 'LOOP[hapvendor]'
mv "$T/plan.std" "$T/plan"
hap hap-plain "vm.vib=$VC" vibvendor "ok $VC" "$VC"   # 没有这一行：和平常一样
ARGS=vm.rom.fp=0 expect std-nofp 0 "system=sysq vendor=vendor system_ext=extq product=prodstd"   # 退回 v171：照旧换掉
if grep -q '^vinit: rom fingerprint' "$T/log"; then no "[std-nofp] 日志"; else ok "[std-nofp] 日志"; fi
# 退回 v173：两份蓝牙的声明、init.rc 和一加、原版的一模一样，见 rom-test.c
ARGS=vm.rom.bt=0 expect std-nobt 0 "system=sysq vendor=vendor system_ext=extq product=prodstd"
if grep -q '^vinit: rom bluetooth' "$T/log"; then no "[std-nobt] 日志"; else ok "[std-nobt] 日志"; fi
# 放回去的：两种布局都认
sed -i 's/^end$/app-back com.a.b\napp-back com.c_d.E1\nend/' "$T/plan"
expect std-back 0 "system=sysq vendor=vendor system_ext=extq product=prodstd"
if [ "$(grep -c '^vinit: rom ok app-back com\.' "$T/log")" = 2 ]; then ok "[std-back] 日志"; else no "[std-back] 日志"; fi
# 那两段脚本换成假的 cmd、log、sleep 真跑：系统服务还没起来时接着试，成了就停
mkdir -p "$T/fake"
cat > "$T/fake/cmd" <<'X'
#!/bin/sh
echo "$*" >> "$F/args"
[ "$(wc -l < "$F/args")" -gt 3 ]
X
printf '#!/bin/sh\necho "log $*" >> "$F/args"\n' > "$T/fake/log"; printf '#!/bin/sh\n:\n' > "$T/fake/sleep"; chmod 755 "$T/fake"/*
play() { sed -n "s/^$1 //p" "$T/log" | sed "s#/system/bin/cmd#$T/fake/cmd#g" > "$T/play"; : > "$T/fake/args"; [ -s "$T/play" ] && F="$T/fake" PATH="$T/fake:$PATH" sh "$T/play"; cat "$T/fake/args"; }
R="-w package set-user-restriction --user 0 no_bluetooth 1"
if diff <(printf '%s\n' "$R" "$R" "$R" "$R" "log -t vmbt restrict ok") <(play BTOFF); then ok "[std-back] 限制蓝牙的脚本"; else no "[std-back] 限制蓝牙的脚本"; fi
R="-w settings put global bluetooth_on 0"
if diff <(printf '%s\n' "$R" "$R" "$R" "$R" "log -t vmbt setting ok") <(play BTSET); then ok "[std-back] 关蓝牙的脚本"; else no "[std-back] 关蓝牙的脚本"; fi
R="-w package install-existing --user 0"
if diff <(printf '%s\n' "$R com.a.b" "$R com.a.b" "$R com.a.b" "$R com.a.b" "log -t vmback com.a.b" "$R com.c_d.E1" "log -t vmback com.c_d.E1") <(play BACKSH); then ok "[std-back] 放回去的脚本"; else no "[std-back] 放回去的脚本"; fi

echo "== 叠加"
# 依次是：三层加一个不在的；只有它自己；只剩别处的一层；要叠的地方不在；来源都不在；整个 system_ext；外面套里面；
# 同一处再叠一次（后来的在上）；第三次叠内核不让；链接指着外面的来源、目标；来源是文件；同一个目录写了两次；
# 链接指着新根里面、但白名单不许碰的（/vendor/etc、/、/my_company），指着自己旁边的也不做；选项超过一页
cat > "$T/plan" <<P
vmrom 1
disk my_product /mnt/vendor/my_product
disk my_stock /mnt/vendor/my_stock
empty /mnt/vendor/my_preload
bind /mnt/vendor/my_product /my_product
bind /mnt/vendor/my_stock /my_stock
bind /mnt/vendor/my_preload /my_preload
overlay /product/app /my_stock/app:/my_preload/app:/my_product/app:/product/app
overlay /product/priv-app /my_stock/priv-app:/my_preload/priv-app:/product/priv-app
overlay /product/lib64 /my_stock/none:/my_product/only
overlay /product/nowhere /my_product/app:/product/nowhere
overlay /product/framework /my_stock/none:/my_none/none
overlay /system_ext /my_stock/se:/system_ext
overlay /product/media /my_stock/media:/product/media
overlay /product/media/audio/ui /mnt/vendor/my_product/product_overlay/media/audio/ui:/product/media/audio/ui
overlay /product/etc/permissions /my_product/product_overlay/etc/permissions:/product/etc/permissions
overlay /product/etc/permissions /my_stock/perm:/product/etc/permissions
overlay /product/etc/permissions /my_product/product_overlay/etc/permissions:/product/etc/permissions
overlay /product/priv-app /my_product/evil:/product/priv-app
overlay /product/evil /my_product/app:/my_stock/app
overlay /product/priv-app /my_product/file:/product/priv-app
overlay /my_product/only /my_stock/app:/mnt/vendor/my_stock/app:/my_product/only
overlay /product/vlink /my_product/app:/my_stock/app
overlay /product/vlink/permissions /my_product/app:/my_stock/app
overlay /product/rlink /my_product/app:/my_stock/app
overlay /product/clink /my_product/app:/my_stock/app
overlay /product/applink /my_product/app:/my_stock/app
overlay /product/priv-app /my_product/vlink:/product/priv-app
overlay /product/priv-app ${LONG}/product/priv-app
$APEX
disable /product/etc/init/a.rc one
disable /product/etc/init/a.rc two
disable /product/etc/init/a.rc on
disable /product/etc/init/none.rc x
disable /product/etc/init/evil.rc x
disable /product/etc/init/vlink.rc v
end
P
expect overlay 0 "system=sys vendor=vendor system_ext=ext product=prodov my_product=ovprod my_stock=ovreg vndksrc=vndksrc"
rom_log overlay <<'L'
rom plan lines=35
rom ok disk /mnt/vendor/my_product erofs
rom ok disk /mnt/vendor/my_stock erofs
rom ok empty /mnt/vendor/my_preload
rom ok bind /my_product
rom ok bind /my_stock
rom ok bind /my_preload
rom ok overlay /product/app 3 层，没有 /my_preload/app
rom ok overlay /product/priv-app 只有它自己，不用挂
rom ok overlay /product/lib64 1 层，没有 /my_stock/none
rom ok overlay /product/nowhere 没有这个目录，不用挂
rom ok overlay /product/framework 来源都没有，不用挂
rom ok overlay /system_ext 2 层
rom ok overlay /product/media 2 层
rom ok overlay /product/media/audio/ui 2 层
rom ok overlay /product/etc/permissions 2 层
rom ok overlay /product/etc/permissions 2 层
rom warn overlay /product/etc/permissions 叠不上（Invalid argument）
rom warn overlay /product/priv-app 打不开来源（Too many levels of symbolic links）
rom warn overlay /product/evil 打不开（Too many levels of symbolic links）
rom warn overlay /product/priv-app 打不开来源（Not a directory）
rom ok overlay /my_product/only 2 层
rom warn overlay /product/vlink 打不开（Too many levels of symbolic links）
rom warn overlay /product/vlink/permissions 打不开（Too many levels of symbolic links）
rom warn overlay /product/rlink 打不开（Too many levels of symbolic links）
rom warn overlay /product/clink 打不开（Too many levels of symbolic links）
rom warn overlay /product/applink 打不开（Too many levels of symbolic links）
rom warn overlay /product/priv-app 打不开来源（Too many levels of symbolic links）
rom warn overlay /product/priv-app 来源加起来太长
rom ok apex /system_ext/apex/com.android.vndk.v34.apex ext4
rom ok disable /product/etc/init/a.rc one
rom ok disable /product/etc/init/a.rc two
rom warn disable /product/etc/init/a.rc on 脚本里没有这个服务
rom ok disable /product/etc/init/none.rc x 没有，不用停
rom warn disable /product/etc/init/evil.rc x 打不开、是空的或太大
rom warn disable /product/etc/init/vlink.rc v 打不开、是空的或太大
rom bg cpus=0-3
rom done ok=21 warn=14 fail=0
L

echo "== 别的系统分区（小米 mi_ext、三星 prism、不认识的）"
# 根目录下留着几个空目录，还有一个是指到外面的链接；product 里有自己的一份，也有一份给 system 用的
cp -a "$I/sys" "$I/sysx"; mkdir -p "$I"/sysx/{mi_ext,prism,optics,odd}; ln -s /dev/r/canary "$I/sysx/evil"; put "$I/sysx/system/app/S/s" 'S\n'; put "$I/sysx/system/app/Same/v" 'system\n'; img sysx ext4
cp -a "$I/prodstd" "$I/prodmi"; put "$I/prodmi/app/Same/v" 'product\n'; put "$I/prodmi/pangu/system/app/G/g" 'G\n'; put "$I/prodmi/pangu/system/app/Same/v" 'pangu\n'; mkdir -p "$I/prodmi/inner"; ln -s /vendor/etc "$I/prodmi/vlink"; img prodmi erofs
put "$I/miext/product/app/M/m" 'M\n'; put "$I/miext/product/app/Same/v" 'mi\n'; put "$I/miext/system/app/E/e" 'E\n'; put "$I/miext/etc/build.prop" 'mi=1\n'; img miext erofs
cat > "$T/plan" <<P
vmrom 1
layout standard
part mi_ext /mnt/vendor/mi_ext must
part prism /prism may
part optics /optics may
part tr_x /product/inner may
part odd /nowhere may
part evil /evil may
part vlink /product/vlink may
part none /mnt/vendor/none may
link /mnt/vendor/mi_ext /mi_ext
link /mnt/vendor/none /odd
link /prism/app /odd
link /prism/app /evil
overlay /product/app /mnt/vendor/mi_ext/product/app/:/product/app
end
P
sed -i 's#app/:#app:#; /^overlay/a overlay /system/app /mi_ext/system/app:/product/pangu/system/app:/system/app\noverlay /system/app /mnt/vendor/none/app:/product/pangu/system/app:/system/app\noverlay /product/etc/sysconfig /mnt/vendor/none/a:/product/etc/sysconfig' "$T/plan"
MORE="mi_ext=miext prism=my_stock optics=junk tr_x=company0 odd=company0 evil=company0 vlink=company0"
expect more 0 "system=sysx vendor=vendor system_ext=ext product=prodmi $MORE"
rom_log more <<L
rom plan lines=16
rom layout standard（只给一加、OPPO、realme 的几处改动不做）
rom ok part /mnt/vendor/mi_ext erofs
rom ok part /prism ext4
rom warn part optics /dev/ubdg 不是 ext4、erofs 或 f2fs（开头 00000000，偏移 1024 处 00000000）
rom ok part /product/inner erofs
rom warn part odd 挂不到 /nowhere（No such file or directory）
rom warn part evil 挂不到 /evil（Too many levels of symbolic links）
rom warn part vlink 挂不到 /product/vlink（Too many levels of symbolic links）
rom warn part none vm.disks 里没有这块盘
rom ok link /mi_ext
rom warn link /odd 打不开来源（No such file or directory）
rom ok link /odd
rom warn link /evil 没有这个目录（Too many levels of symbolic links）
rom ok overlay /product/app 2 层
rom ok overlay /system/app 3 层
rom ok overlay /system/app 2 层，没有 /mnt/vendor/none/app
rom ok overlay /product/etc/sysconfig 只有它自己，不用挂
rom bg cpus=0-3
rom done ok=9 warn=7 fail=0
rom fingerprint 标准布局：功能声明留着（没有录入）
$BT_LINE
L
sed -i 's/^part optics .*/part optics \/optics must/' "$T/plan"
expect more-lost 4 "system=sysx vendor=vendor system_ext=ext product=prodmi $MORE"
if grep -q '^vinit: rom fail part optics /dev/ubdg 不是' "$T/log" && grep -q '^vinit: 失败：厂商系统有 1 个分区没挂上： optics' "$T/log"; then ok "[more-lost] 日志"; else no "[more-lost] 日志"; grep 'rom' "$T/log" || true; fi
# 有 my_* 的也认
printf 'vmrom 1\ndisk my_product /mnt/vendor/my_product\nbind /mnt/vendor/my_product /my_product\npart odd /odd may\noverlay /product/app /odd:/product/app\nend\n' > "$T/plan"
expect more-my 0 "system=sysx vendor=vendor system_ext=ext product=prodmi my_product=my_product odd=miext"
if grep -q '^vinit: rom done ok=4 warn=0 fail=0$' "$T/log"; then ok "[more-my] 日志"; else no "[more-my] 日志"; grep 'rom' "$T/log" || true; fi
# 两边的名单：App 认为能挂的，vinit 也要认
KEEP="$(sed -n '/ROOT_KEEP = /,/);/p' "$HERE/../../bench/android/app/src/main/java/com/xycs/vmbench/rom/RomKnow.java" | grep -o '"[^"]*"' | head -2 | tr -d '"' | tr ' ' '\n' | sed '/^$/d' | sort)"
if diff <(echo "$KEEP") <(sed -n '/KEEP\[\] = {/,/};/p' "$HERE/rom.h" | grep -o '"[^"]*"' | tr -d '"' | sort) > "$T/diff"; then ok "[more] 不能挂的名单和 App 一样"; else no "[more] 名单（< App，> vinit）"; cat "$T/diff"; fi

echo "== 相机配置"
printf 'vmrom 1\ngive /odm/etc/camera\nend\n' > "$T/plan"
G="$T/give/odm/etc/camera"
put "$G/config/oplus_camera_config" 'a=1\n'; put "$G/config/camera_unit_config" 'u\n'; chmod -R go= "$T/give"
give() {  # 哪一种 启动参数 系统 vendor 日志里说的
    local ARGS="$2"
    expect "$1" 0 "system=$3 vendor=$4 system_ext=ext product=product"
    if [ "$(sed -n 's/^vinit: rom \(.*\/odm\/etc\/camera.*\)/\1/p' "$T/log")" = "$5" ]; then ok "[$1] $5"; else no "[$1] 日志：$(grep 'rom .*give' "$T/log")"; fi
}
give give "vm.camera=both" sysodm vodm "ok give /odm/etc/camera 2 个文件"
give give-etc "vm.camera=back" sysodm vodmetc "ok give /odm/etc/camera 2 个文件"
give give-off "vm.camera=both vm.rom.give=0" sysodm vodm "ok give /odm/etc/camera 启动参数说不放"
give give-nocam "" sysodm vodm "ok give /odm/etc/camera 这次没开相机，不放"
give give-there "vm.camera=both" sysodm vodmthere "warn give /odm/etc/camera 本来就有，没有动"
give give-noodm "vm.camera=both" sys vendor "warn give /odm/etc/camera 添不进去（No such file or directory）"
rm -r "$T/give"
give give-gone "vm.camera=both" sysodm vodm "warn give /odm/etc/camera 没带来（No such file or directory）"

# 两边的名单：App 会取的目录，vinit 要认
if diff <(sed -n 's/.*DIRS = {\(.*\)};/\1/p' "$HERE/../../bench/android/app/src/main/java/com/xycs/vmbench/rom/RomGive.java" | grep -o '"[^"]*"' | sort) <(sed -n 's/^static int rom_gives(.*{\(.*\)}.*/\1/p' "$HERE/rom.h" | grep -o '"[^"]*"' | sort) > "$T/diff"; then ok "[give] 目录和 App 一样"; else no "[give] 目录（< App，> vinit）"; cat "$T/diff"; fi

echo "== 十六块盘"
{ printf 'vmrom 1\n'; for i in 1 2 3 4 5 6 7 8 9; do echo "disk my_$i /mnt/vendor/my_$i"; done; printf '%s\nend\n' "$APEX"; } > "$T/plan"
expect many 0 "$MAIN my_1=my_product my_2=my_stock my_3=my_product my_4=my_stock my_5=my_product my_6=my_stock my_7=my_product my_8=company my_9=my_stock vndksrc=vndksrc userdata=junk init_boot=junk"
if grep -q '^vinit: rom done ok=10 warn=0 fail=0$' "$T/log"; then ok "[many] 都挂上了"; else no "[many] 没有全挂上"; grep '^vinit: rom' "$T/log" || true; fi

echo "== 盘坏了、没有：别的照做，再停机"
cat > "$T/plan" <<P
vmrom 1
disk my_none /mnt/vendor/my_none
disk my_junk /mnt/vendor/my_junk
disk my_cut /mnt/vendor/my_cut
disk my_product /mnt/vendor/my_product
bind /mnt/vendor/my_junk /my_stock
bind /mnt/vendor/my_product /my_product
$APEX
vendor-ndk 34
prop a=1
end
P
expect lost 4 "$MAIN my_junk=junk my_cut=cut my_product=my_product vndksrc=vndksrc"
rom_log lost <<'L'
rom plan lines=9
rom fail disk my_none vm.disks 里没有这块盘
rom fail disk my_junk /dev/ubde 不是 ext4、erofs 或 f2fs（开头 00000000，偏移 1024 处 00000000）
rom fail disk my_cut 挂不上 /dev/ubdf（ext4，Invalid argument）
rom ok disk /mnt/vendor/my_product erofs
rom warn bind /my_stock 打不开来源（No such file or directory）
rom ok bind /my_product
rom ok apex /system_ext/apex/com.android.vndk.v34.apex ext4
rom ok vendor-ndk /system_ext/etc/vintf/manifest.xml 加了 34
rom done ok=4 warn=1 fail=3
失败：厂商系统有 3 个分区没挂上： my_none my_junk my_cut（errno 0 Success）
L

echo "== 写坏的计划"
expect bad 0 "$MAIN"

if [ ${#bad[@]} = 0 ]; then echo; echo "全部通过"; else echo; echo "失败 ${#bad[@]} 项："; printf '  %s\n' "${bad[@]}"; exit 1; fi
