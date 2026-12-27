#!/bin/bash
# 手机信息（id.h）的离线测试：照各版本真实 build.prop 的样子摆几种目录，跑 vinit 的 setup_root()，再照 init 的次序合起来看结果。
# 要 root（独立的挂载命名空间）。不启动虚拟机，不影响主机的挂载，几秒。
#
# 用法：id-test.sh [目录…]
#   目录：真镜像，要有 system.img、vendor.img，有 product.img、system_ext.img 就一起挂。查改了品牌和代号以后指纹不变
#   MODEM_LIBS="文件 …"：真的 libril-modem-lib.so（安卓 14 的换一处，13 的不动）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
gcc -std=gnu11 -Wall -Wextra -Werror -Wno-return-type -Wno-unused-function -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -o "$T/t" "$HERE/id-test.c"
CMD="androidboot.hardware=ranchu vm.prop.ro.sf.lcd_density=320 vm.prop.ro.build.display.id=fromvmprop"   # vm.prop 给的要盖过身份
echo "$CMD" > "$T/cmdline"
mkdir "$T/w"
bad=0

put() { mkdir -p "$(dirname "$1")"; printf '%s\n' "$2" > "$1"; }
five() { echo "ro.product.$1brand=$2
ro.product.$1device=$3
ro.product.$1manufacturer=$4
ro.product.$1model=$5
ro.product.$1name=$6"; }
# 编译时间、版本这几行放在各份里都有的那一段。各份的写法照谷歌公开的镜像
part() {  # 分区 指纹 sdk
    echo "ro.$1.build.fingerprint=$2
ro.$1.build.id=${ID}
ro.$1.build.tags=$TAGS
ro.$1.build.type=$TYPE
ro.$1.build.version.incremental=$INC
ro.$1.build.version.release=$REL
ro.$1.build.version.sdk=$3"; }
RC='on init
    setprop sys.use_memfd false

on init && property:ro.debuggable=1
    start console'
# root <名字> <system 的 sdk> <vendor 的 sdk> <版本> <构建号> <数字> <类型> <签名> <device> <name> <system 的 model> <别的 model> <product、system_ext 的写法：etc 或 old>
root() {
    local d="$T/r/$1" S="$2" V="$3" DEV="$9" NAME="${10}" SM="${11}" M="${12}" w="${13}"
    REL="$4" ID="$5" INC="$6" TYPE="$7" TAGS="$8"
    local FP="Android/$NAME/$DEV:$REL/$ID/$INC:$TYPE/$TAGS" e=/etc; [ "$w" = etc ] || e=
    mkdir -p "$d"/{system/bin,vendor/etc,product/etc,system_ext/etc,debug_ramdisk,second_stage_resources,apex,mnt/vendor,dev/block,proc}
    { echo "# begin common build properties"; five system. Android generic Android "$SM" mainline; part system "Android/$NAME/$DEV:$REL/$ID/$INC:$TYPE/$TAGS" "$S"
      echo "# begin build properties
ro.build.id=$ID
ro.build.display.id=$NAME-$TYPE $REL $ID $INC $TAGS
ro.build.version.incremental=$INC
ro.build.version.sdk=$S
ro.build.version.preview_sdk_fingerprint=REL
ro.build.version.release=$REL"
      [ "$S" -lt 30 ] || echo "ro.build.version.release_or_codename=$REL"
      echo "ro.build.type=$TYPE
ro.build.tags=$TAGS
# ro.build.product is obsolete; use ro.product.device
ro.build.product=$DEV"; } > "$d/system/build.prop"
    { five system_ext. Android "$DEV" unknown "$M" "$NAME"; part system_ext "$FP" "$S"; } > "$d/system_ext$e/build.prop"
    { five vendor. Android "$DEV" unknown "$M" "$NAME"; part vendor "$FP" "$V"; echo "ro.product.board=goldfish_arm64
vendor.rild.libpath=/vendor/lib64/libgoldfish-ril.so"; } > "$d/vendor/build.prop"
    { five product. Android "$DEV" unknown "$M" "$NAME"; echo "ro.product.model_for_attestation="; part product "$FP" "$S"; printf 'ro.product.locale=en-US'; } > "$d/product$e/build.prop"   # 末尾没有换行
    put "$d/system/bin/init" x
    put "$d/system/etc/init/hw/init.rc" "$RC"
    put "$d/system/etc/mkshrc" "# sh"
    put "$d/vendor/etc/fstab.ranchu" super
    put "$d/vendor/etc/init/rild_goldfish.rc" 'service vendor.ril-daemon /vendor/bin/hw/libgoldfish-rild
    class main
    user radio'
    put "$d/vendor/etc/vintf/manifest.xml" "<manifest version=\"1.0\" type=\"device\" target-level=\"$([ "$V" -ge 34 ] && echo 7 || echo 5)\">
    <hal format=\"aidl\">
        <name>android.hardware.radio.modem</name>
        <fqname>IRadioModem/slot1</fqname>
    </hal>
    <hal format=\"hidl\">
        <name>android.hardware.camera.provider</name>
    </hal>
</manifest>"
    printf 'ELF rodata\0867400022047199\0after the string\0' > "$T/lib"; truncate -s 64 "$T/lib"
    mkdir -p "$d/vendor/lib64"; cp "$T/lib" "$d/vendor/lib64/libril-modem-lib.so"
    chmod 755 "$d"
}
S14=(14 UE1A.230829.036.A1 11228894 userdebug test-keys emu64a sdk_phone64_arm64 mainline "Android SDK built for arm64" etc)
S17=(17 CP4A.261205.010 16984108 user release-keys generic_arm64 aosp_arm64 "Generic System" "AOSP on ARM64" etc)
go() {  # 哪一种；目录在 $T/r/<哪一种>。DISK=<名字>：这个目录单独当一块盘只读挂上
    echo "== $1"
    ASAN_OPTIONS=detect_leaks=0 timeout -k 2 20 unshare -m sh -ec '
        mount --make-rprivate /
        exec 3<"$1/t"
        mount --bind "$1/r/$2" /mnt; mount -t tmpfs tmpfs /mnt/debug_ramdisk; mount -t tmpfs tmpfs /mnt/mnt; mkdir /mnt/mnt/vendor
        for d in $3; do from="$1/r/$2-$d"; to=/mnt/$d; [ $d != my_company ] || { to=/mnt/mnt/vendor/my_company; mkdir $to; }
            mount --bind "$from" $to; mount -o remount,ro,bind $to; done
        w="$1/w"; mount -t tmpfs tmpfs "$w"; mkdir -p "$w/x/disk"; cp "$1/cmdline" "$w/x/"; echo secret > "$w/x/secret"; mkfifo "$w/x/pipe"
        [ ! -e "$1/r/$2.plan" ] || cp "$1/r/$2.plan" "$w/x/plan"
        printf FUSE > "$w/x/sdcard"; mknod "$w/null" c 1 3
        mount --move "$w" /dev
        exec /proc/self/fd/3 "$2"' sh "$T" "$1" "${DISK:-}" || bad=1
}


# ---- 原版、GSI、老版本 ----
root stock14 34 34 "${S14[@]}"; mv "$T/r/stock14/product" "$T/r/stock14-product"; mkdir "$T/r/stock14/product"
DISK=product go stock14        # product 是单独一块盘
root gsi17 37 34 "${S17[@]}"    # product、system_ext 在 system 里，根目录的是绝对链接
for p in product system_ext; do mv "$T/r/gsi17/$p" "$T/r/gsi17/system/$p"; ln -s "/system/$p" "$T/r/gsi17/$p"; done
sed -i 's/^ro.build.display.id=.*//' "$T/r/gsi17/system/build.prop"; echo "
ro.build.display.id=CP4A.261205.010" >> "$T/r/gsi17/system/product/etc/build.prop"
go gsi17
root old13 33 33 "${S14[@]}"; go old13
root old12 31 31 "${S14[@]}"; go old12
root legacy12 31 31 "${S14[@]}"; mv "$T/r/legacy12/product/etc/build.prop" "$T/r/legacy12/product/build.prop"; go legacy12
S11=(11 RSR1.210210.001.A1 7193139 userdebug dev-keys generic_arm64 sdk_phone_arm64 "Android SDK built for arm64" "Android SDK built for arm64" old)
root old11 30 30 "${S11[@]}"; echo x=1 > "$T/r/old11/product/etc/build.prop"
ln -s /system/etc/prop.default "$T/r/old11/default.prop"; five "" bad bad bad bad bad | sed 's/^ro/persist.ro/' > "$T/r/old11/system/etc/prop.default"
go old11
S10=(10 QSR1.210802.001 7603624 userdebug dev-keys "${S11[@]:5}")
root old10 29 29 "${S10[@]}"; mv "$T/r/old10/system/etc/init/hw/init.rc" "$T/r/old10/init.rc"; go old10
root old10-ps 29 29 "${S10[@]}"; mkdir "$T/r/old10-ps/product_services"
{ five product_services. Android generic_arm64 unknown x sdk_phone_arm64; } > "$T/r/old10-ps/product_services/build.prop"; go old10-ps

# ---- 指纹、出错 ----
root none 34 34 "${S14[@]}"; go none
root had 34 34 "${S14[@]}"; echo "ro.build.fingerprint=Maker/x/y:14/A/1:user/release-keys" >> "$T/r/had/system/build.prop"; go had
root differ 34 34 "${S14[@]}"; sed -i 's/^\(ro.product.build.fingerprint=.*\)/\1x/' "$T/r/differ/product/etc/build.prop"; go differ
root nofpr 34 34 "${S14[@]}"; sed -i '/^ro.product.build.fingerprint=/d' "$T/r/nofpr/product/etc/build.prop"; go nofpr
root order 34 34 "${S14[@]}"; echo "ro.product.property_source_order=odm,vendor,product,system_ext,system" >> "$T/r/order/vendor/build.prop"; go order
root model 34 34 "${S14[@]}"; go model
root noproduct 34 34 "${S14[@]}"; rm "$T/r/noproduct/product/etc/build.prop"; go noproduct
root evil 34 34 "${S14[@]}"; rm "$T/r/evil/product/etc/build.prop"
ln -s /dev/x/pipe "$T/r/evil/product/etc/build.prop"; ln -s ../../dev/x/secret "$T/r/evil/product/build.prop"; go evil
root ssaid 34 34 "${S14[@]}"; go ssaid
root vmprop 34 34 "${S14[@]}"; echo "$CMD vm.prop.ro.serialno=7KQ2M9XD4RHT vm.prop.ro.boot.serialno=7KQ2M9XD4RHT" > "$T/cmdline"; go vmprop; echo "$CMD" > "$T/cmdline"
mkdir "$T/r/bad" "$T/r/bad/debug_ramdisk" "$T/r/bad/mnt"; go bad

# ---- 厂商系统 ----
S15=(15 AP3A.240617.008 1739000000000 user release-keys OP0000L1 PXX110 "PXX110" "PXX110" etc)
plan() { printf 'vmrom 1\n%s\nend\n' "$2" > "$T/r/$1.plan"; }
for m in maker maker-disk maker-none maker-bad maker-std maker-std-old; do
    root $m 35 34 "${S15[@]}"; mkdir "$T/r/$m/my_company"
    echo "ro.build.fingerprint=OnePlus/PXX110/OP0000L1:15/AP3A.240617.008/V.1:user/release-keys" >> "$T/r/$m/product/etc/build.prop"
done
EMPTY='empty /mnt/vendor/my_company
bind /mnt/vendor/my_company /my_company
prop ro.soc.model=vsoc_arm64'
plan maker "$EMPTY"; go maker
plan maker-bad "$EMPTY"; go maker-bad
rmdir "$T/r/maker-none/my_company"; plan maker-none 'vendor-ndk 34'; echo '<manifest version="1.0" type="framework">
</manifest>' > "$T/r/maker-none/system_ext/m"; mkdir -p "$T/r/maker-none/system_ext/etc/vintf"; mv "$T/r/maker-none/system_ext/m" "$T/r/maker-none/system_ext/etc/vintf/manifest.xml"; go maker-none
put "$T/r/maker-disk-my_company/build.prop" c=1
plan maker-disk 'bind /mnt/vendor/my_company /my_company
prop ro.soc.model=vsoc_arm64'; DISK=my_company go maker-disk
# 标准布局：没有 my_*，和 GSI 一样写 product。后一个连 product/etc/build.prop 都没有，先由 rom.h 添一个
rmdir "$T/r/maker-std/my_company" "$T/r/maker-std-old/my_company"
mv "$T/r/maker-std-old/product/etc/build.prop" "$T/r/maker-std-old/product/build.prop"
for m in maker-std maker-std-old; do plan $m 'layout standard
prop ro.two=ours
prop ro.build.display.id=ours'; go $m; done

# ---- 虚拟基带 ----
root modem34 34 34 "${S14[@]}"; go modem34
root modem33 33 33 "${S14[@]}"; go modem33
root modem-api 32 32 "${S14[@]}"; go modem-api
root modem-rc 34 34 "${S14[@]}"; rm "$T/r/modem-rc/vendor/etc/init/rild_goldfish.rc"; go modem-rc
root modem-nolib 34 34 "${S14[@]}"; rm -r "$T/r/modem-nolib/vendor/lib64"; go modem-nolib
root modem-twice 34 34 "${S14[@]}"; printf '\0867400022047199\0' >> "$T/r/modem-twice/vendor/lib64/libril-modem-lib.so"; go modem-twice
root modem-inner 34 34 "${S14[@]}"; printf 'E\0867400022047199x\0' > "$T/r/modem-inner/vendor/lib64/libril-modem-lib.so"; go modem-inner
root modem-other 34 34 "${S14[@]}"; printf 'E\0another vendor build\0' > "$T/r/modem-other/vendor/lib64/libril-modem-lib.so"; go modem-other
if [ -n "${MODEM_LIBS:-}" ]; then
    echo "== 真的 libril-modem-lib.so"
    unshare -m sh -ec 'mount --make-rprivate /; t=$1; shift; exec 3<"$t/t"; mount -t tmpfs tmpfs /dev; mkdir /dev/x; exec /proc/self/fd/3 lib "$@"' sh "$T" $MODEM_LIBS || bad=1
fi

# ---- App 写出来的文件 ----
A="${APP_PROPS:-$HERE/../../bench/android/app/build/ident-props}"
if [ -d "$A" ]; then
    echo "== App 写的 /id/props（IdentityTest 留下的）"
    for k in app appmaker; do
        unshare -m sh -ec 'mount --make-rprivate /; t=$1; d=$2; k=$3; exec 3<"$t/t"; mount -t tmpfs tmpfs /dev; mkdir /dev/x; exec /proc/self/fd/3 "$k" "$d/$k"-*' sh "$T" "$(realpath "$A")" $k || bad=1
    done
else echo "== 没有 $A：先跑 App 的 IdentityTest，再来核对 App 写的文件"; fi

# ---- 真镜像 ----
for d in "$@"; do
    echo "== $d"
    ASAN_OPTIONS=detect_leaks=0 timeout -k 2 60 unshare -m sh -ec '
        mount --make-rprivate /
        exec 3<"$1/t"
        m() { magic=$(od -An -tx4 -j1024 -N4 "$1" | tr -d " "); mount -o ro,loop -t $([ $magic = e0f5e1e2 ] && echo erofs || echo ext4) "$1" "$2"; }
        m "$2/system.img" /mnt; m "$2/vendor.img" /mnt/vendor
        for p in product system_ext; do [ ! -e "$2/$p.img" ] || m "$2/$p.img" /mnt/$p; done
        mount -t tmpfs tmpfs /mnt/debug_ramdisk; mount -t tmpfs tmpfs /mnt/dev; mkdir /mnt/dev/block
        w="$1/w"; mount -t tmpfs tmpfs "$w"; mkdir "$w/x"; cp "$1/cmdline" "$w/x/"; printf FUSE > "$w/x/sdcard"; mknod "$w/null" c 1 3
        mount --move "$w" /dev
        exec /proc/self/fd/3 image' sh "$T" "$(realpath "$d")" || bad=1
done
[ $bad = 0 ] && echo "全部通过" || { echo "有没通过的"; exit 1; }
