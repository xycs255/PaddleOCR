#!/bin/bash
# C4：KernelSU 功能清单的云端探针（android/docs/ksu-checklist.md 里的 K1-K8），一次运行 1 到 2 次开机。
# 照 c3-reboot.sh 的做法：BOOTS=<次数>、PROBE_EXTRA_<n>=<第 n 次开机敲的命令>、PROBE_ONLY_EXTRA=1；
# 每次开机开到某个属性（默认 init.svc.servicemanager=running，K6 / K7 等 sys.boot_completed=1）就敲探针，
# 探针往控制台打「T6| ksu <编号> ok|FAIL <说明>」，最后一次开机敲 reboot -p，不是最后一次的敲 reboot。
#
# 用法（QEMU 同一时间只能一个，所以外面要套锁）：
#   PROBE=k1 flock /tmp/qemu-slot.lock tools/c3-ksu.sh <UML 内核> <镜像目录> <结果目录> [额外内核参数…]
#
# 探针（PROBE=）、该配哪个内核、开几次机：
#   k1   编进内核的 KSU 活着：欢迎行、sys_enter 钩子（hook_manager: unmark）、ksutest 读到版本号、
#        ksutest 是同址进程（COHOST!=off 时）。内核：build.sh glibc（android/.work/linux-android-glibc），1 次开机
#   k2   shell（uid 2000）su：ksutest su 变成 shell 再 GRANT_ROOT，要变成 uid 0、能打开 /data/adb（root 700）。
#        自动加内核参数 kernelsu.allow_shell=1。内核同 k1。k2c 是对照：不加 allow_shell，要被拒绝
#   k3   LKM 开机加载（ksuinit 加载 kernelsu.ko）：需要 INIT_BOOT=<修补过的 init_boot>（FAM 那家），
#        内核：KSU=lkm build.sh glibc（linux-android-glibc-lkm），1 次开机
#   k4   Nova 的 KPM 加载 / 查询 / 控制 / 卸载（demo-hello）。FAM=nova，INIT_BOOT 同 k3，1 次开机
#   k5   KPM 改内核代码（syscall 钩子 / 内联钩子）时 3 个循环同时跑在各个 CPU 上，再卸载。FAM=nova，同 k4
#   k6   模块：测试元模块 + 测试模块（ksud module install）、重启后 post-fs-data / service / boot-completed 脚本、
#        system/etc 经 overlay 挂载。等 sys.boot_completed，2 次开机。INIT_BOOT 同 k3；自动加 GFX=1 和
#        time_dilate=10（和 CloudBC 的经典开机一样，不然开不到 boot_completed）
#   k7   直接安装：原厂 init_boot 开机，ksud boot-patch --flash，重启后 LKM 被加载。内核同 k3，不设 INIT_BOOT，2 次开机
#   k8   后加载：原厂 init_boot 开机后 ksud insmod kernelsu.ko allow_shell=1，再 ksutest / ksutest su。内核同 k3，1 次开机
#
# 环境变量：
#   PROBE（默认 k1）、FAM=official|nova（默认 official；k1/k2 的编进内核只有官方）、COHOST（默认 all；off 是对照）、
#   NCPUS（默认 3）、TIMEOUT（秒，默认 14000）、WAIT_MAX（等属性的客户机秒数，默认 900）、
#   KIT=<目录>（默认 android/.work/ksu-testkit，kernel/ksu/make-testkit.sh 做的：share/ 里是客户机用的程序，initboot/ 是修补好的镜像）、
#   INIT_BOOT=<镜像>（k3-k6 默认用 $KIT/initboot/init_boot-$FAM.img）、FAIL_FAST=0（出了 FAIL/HANG 类的行也不提前关 QEMU）、
#   KEEP=1（通过的也留整份日志；默认通过的压缩）。GFX / NIC 和 c3-run.sh 一样往 qemu-test.sh 传。
# 结果：<结果目录>/ksu-<i>.log（整份日志）和 <结果目录>/ksu.log 里一行判定：ok 或 WRONG（哪几条没满足）。
# 判定：退出码（最后一次 0、之前的 99）、每次开机都等到了属性、每次退出后没有剩下的借用进程、
#   没有 c3-patterns.txt 里的 FAIL/HANG 行、探针声明的每一项都是 ok（c3-judge.py ksu）、日志里该有的几行（LOGREQ）都有。
# 不比参照：清单是「这些行必须出现」，不是「和经典开机一样」。别的 C3 探针（c3-run.sh）想带上 KSU 项，
# 用 PROBE_PRE 打同样格式的行，c3-judge.py 的 ksu 键会判。
# 跑的时候别改这个脚本和 qemu-test.sh（bash 边跑边读脚本文件）。
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}"
[ $# -ge 3 ] || { sed -n '2,/^set -u/p' "$0" | sed '$d' | cut -c1-200; exit 1; }
KERNEL=$1 IMG=$2 OUT=$(realpath -m "$3"); shift 3
PROBE="${PROBE:-k1}" FAM="${FAM:-official}"
COHOST="${COHOST:-all}" NCPUS="${NCPUS:-3}" WAIT_MAX="${WAIT_MAX:-900}" SETTLE="${SETTLE:-10}"
KIT=$(realpath -m "${KIT:-$W/ksu-testkit}")
case "$FAM" in
  official) KV=32680 PKG=me.weishu.kernelsu ;;
  nova) KV=30000 PKG=com.sukisu.nova ;;
  *) echo "FAM=official|nova"; exit 1 ;;
esac
[ -d "$KIT/share" ] || { echo "没有 $KIT/share：先跑 kernel/ksu/make-testkit.sh"; exit 1; }
WP=init.svc.servicemanager WV=running
BOOTS=1 XARGS="" IB="" LOGREQ=() EXPECT=()
case "$PROBE" in
  k1) [ "$FAM" = official ] || { echo "k1 的编进内核只有官方"; exit 1; }
      EXPECT=(k1.welcome k1.unmark k1.ksutest k1.version); [ "$COHOST" = off ] || EXPECT+=(k1.cohost)
      LOGREQ=("KernelSU: welcome to KernelSU version $KV") ;;
  k2|k2c) [ "$FAM" = official ] || { echo "$PROBE 的编进内核只有官方"; exit 1; }
      if [ "$PROBE" = k2 ]; then XARGS="kernelsu.allow_shell=1"; EXPECT=(k2.granted k2.uid0 k2.dac k2.kmsg); [ "$COHOST" = off ] || EXPECT+=(k2.cohost)
        LOGREQ=("KernelSU: shell is allowed at init")
      else EXPECT=(k2c.refused k2c.noroot); fi ;;
  k3) IB="${INIT_BOOT:-$KIT/initboot/init_boot-$FAM.img}"
      EXPECT=(k3.module k3.welcome k3.version k3.hooks)
      LOGREQ=("ksuinit::init\\[1\\]: Hello, KernelSU" "ksuinit::init\\[1\\]: init is init.real" "KernelSU: welcome to KernelSU version $KV, package name $PKG") ;;
  k4) [ "$FAM" = nova ] || { echo "k4 要 FAM=nova"; exit 1; }
      IB="${INIT_BOOT:-$KIT/initboot/init_boot-$FAM.img}"
      EXPECT=(k4.get k4.ver k4.load k4.num k4.info k4.ctl k4.log k4.unload k4.num0 k4.noerr)
      LOGREQ=("KernelSU: welcome to KernelSU version $KV") ;;
  k5) [ "$FAM" = nova ] || { echo "k5 要 FAM=nova"; exit 1; }
      IB="${INIT_BOOT:-$KIT/initboot/init_boot-$FAM.img}"
      EXPECT=(k5.inline.load k5.inline.hooked k5.inline.unload k5.fp.load k5.fp.hooked k5.fp.unload k5.wrap.load k5.wrap.hooked k5.wrap.unload k5.noerr)
      LOGREQ=("KernelSU: welcome to KernelSU version $KV") ;;
  k6) BOOTS=2 WP=sys.boot_completed WV=1; IB="${INIT_BOOT:-$KIT/initboot/init_boot-$FAM.img}"
      export GFX="${GFX:-1}"; XARGS="time_dilate=10"
      EXPECT=(k6.meta k6.mod k6.list k6.postfsdata k6.service k6.bootcompleted k6.file k6.mount k6.metamount)
      LOGREQ=("KernelSU: welcome to KernelSU version $KV") ;;
  k7) BOOTS=2 ; EXPECT=(k7.flash k7.module k7.welcome k7.version)
      LOGREQ=("ksuinit::init\\[1\\]: Hello, KernelSU" "KernelSU: welcome to KernelSU version $KV, package name $PKG") ;;
  k8) EXPECT=(k8.insmod k8.module k8.version k8.su) ;;
  *) echo "PROBE=k1|k2|k2c|k3|k4|k5|k6|k7|k8"; exit 1 ;;
esac
[ -z "$IB" ] || [ -f "$IB" ] || { echo "没有 init_boot 镜像 $IB（kernel/ksu/make-testkit.sh 做）"; exit 1; }
[ -z "$IB" ] || export INIT_BOOT="$IB"
[ -n "$IB" ] || unset INIT_BOOT
export SHARE="$KIT/share"
mkdir -p "$OUT"
i=1; while [ -e "$OUT/ksu-$i.log" ] || [ -e "$OUT/ksu-$i.log.gz" ]; do i=$((i + 1)); done
LOG="$OUT/ksu-$i.log"

# ---- 客户机里的探针 ----
# 前缀由 printf 在安卓里拼（敲进去的命令回显里没有「T6|」，日志里认得出哪些是输出）。
# 控制台的 shell 是 root（vinit 的 console 服务），su 要的 shell 用户由 ksutest 自己降下去。
hdr() { cat <<'EOF'
kl() { echo "$(printf 'T%s|' 6) ksu $*"; }
kout() { sed "s/^/$(printf 'T%s|' 6) out /" /data/local/tmp/ko.txt; }
kv() { sed -n "s/^$1=//p" /data/local/tmp/ko.txt | head -n 1; }
kchk() { if eval "$2"; then kl "$1" ok "$3"; else kl "$1" FAIL "$3"; fi; }
kwaitp() {
s=$(cut -d. -f1 /proc/uptime)
while [ "$(getprop $1)" != "$2" ] && [ $(($(cut -d. -f1 /proc/uptime) - s)) -lt $3 ]; do sleep 5; done
echo "$(printf 'T%s|' 6) wait $1 $(getprop $1) $(($(cut -d. -f1 /proc/uptime) - s)) boot $4"
sleep $5
}
kshare() {
mkdir -p /mnt/vmshare; grep -q ' /mnt/vmshare hostfs ' /proc/mounts || mount -t hostfs none /mnt/vmshare
for f in "$@"; do cp /mnt/vmshare/$f /data/local/tmp/$f && chmod 755 /data/local/tmp/$f || kl share.$f FAIL "cannot copy"; done
}
kdm() { dmesg > /data/local/tmp/kd.txt; }
EOF
}

# 每个探针在每次开机里的函数体（@…@ 由 mk 换成这次运行的值）
body() { # 探针 第几次开机
case "$1.$2" in
k1.1) cat <<'EOF'
kshare ksutest
kdm
w=$(grep -m1 'welcome to KernelSU version' /data/local/tmp/kd.txt)
u=$(grep -c 'hook_manager: unmark' /data/local/tmp/kd.txt)
timeout 120 /data/local/tmp/ksutest > /data/local/tmp/ko.txt 2>&1; r=$?
kout
kdm
c=$(grep -c 'cohost: pid [0-9]* (ksutest) runs co-hosted' /data/local/tmp/kd.txt)
kchk k1.welcome 'echo "$w" | grep -q "version @KV@,"' "$w"
kchk k1.unmark '[ "$u" -gt 0 ]' "unmark=$u"
kchk k1.ksutest '[ $r = 0 ]' "rc=$r"
kchk k1.version '[ "$(kv "ksutest: version")" = @KV@ ]' "version=$(kv 'ksutest: version') flags=$(kv 'ksutest: flags') uapi=$(kv 'ksutest: uapi')"
[ "@COHOST@" = off ] || kchk k1.cohost '[ "$c" -ge 1 ]' "co-hosted=$c"
EOF
;;
k2.1) cat <<'EOF'
kshare ksutest
timeout 120 /data/local/tmp/ksutest su > /data/local/tmp/ko.txt 2>&1; r=$?
kout
kdm
c=$(grep -c 'cohost: pid [0-9]* (ksutest) runs co-hosted' /data/local/tmp/kd.txt)
g=$(grep -c 'allow root for: 2000' /data/local/tmp/kd.txt)
kchk k2.granted '[ $r = 0 ] && grep -q "ksutest: su granted" /data/local/tmp/ko.txt' "rc=$r grant_root=$(kv 'ksutest: su grant_root ret')"
kchk k2.uid0 '[ "$(kv "ksutest: su uid")" = 0 ] && [ "$(kv "ksutest: su euid")" = 0 ] && [ "$(kv "ksutest: su before uid")" = 2000 ]' "before=$(kv 'ksutest: su before uid') after=$(kv 'ksutest: su uid') gid=$(kv 'ksutest: su gid') attr=$(grep -m1 'su attr=' /data/local/tmp/ko.txt)"
kchk k2.dac '[ "$(kv "ksutest: su before open /data/adb")" -lt 0 ] && [ "$(kv "ksutest: su open /data/adb")" -ge 0 ]' "before=$(kv 'ksutest: su before open /data/adb') after=$(kv 'ksutest: su open /data/adb')"
kchk k2.kmsg '[ "$g" -ge 1 ]' "allow-root-lines=$g"
[ "@COHOST@" = off ] || kchk k2.cohost '[ "$c" -ge 1 ]' "co-hosted=$c"
EOF
;;
k2c.1) cat <<'EOF'
kshare ksutest
timeout 120 /data/local/tmp/ksutest su > /data/local/tmp/ko.txt 2>&1; r=$?
kout
kchk k2c.refused '[ $r = 2 ]' "rc=$r"
kchk k2c.noroot '[ "$(kv "ksutest: su uid")" != 0 ]' "uid=$(kv 'ksutest: su uid')"
EOF
;;
k3.1) cat <<'EOF'
kshare ksutest
kdm
w=$(grep -m1 'welcome to KernelSU version' /data/local/tmp/kd.txt)
u=$(grep -c 'hook_manager: unmark' /data/local/tmp/kd.txt)
timeout 120 /data/local/tmp/ksutest > /data/local/tmp/ko.txt 2>&1; r=$?
kout
kchk k3.module '[ -d /sys/module/kernelsu ]' "$(ls /sys/module/kernelsu | tr '\n' ' ')"
kchk k3.welcome 'echo "$w" | grep -q "version @KV@, package name @PKG@"' "$w"
kchk k3.version '[ $r = 0 ] && [ "$(kv "ksutest: version")" = @KV@ ] && [ $(( $(kv "ksutest: flags") & 1 )) = 1 ]' "rc=$r version=$(kv 'ksutest: version') flags=$(kv 'ksutest: flags')"
kchk k3.hooks '[ "$u" -gt 0 ]' "unmark=$u"
EOF
;;
k4.1) cat <<'EOF'
kshare ksutest kpmtest demo-hello.kpm
P=/data/local/tmp/kpmtest; D=/data/local/tmp
$P get > $D/ko.txt 2>&1; r=$?; kout
kchk k4.get '[ $r = 0 ] && [ "$(kv "kpmtest: kpm")" = 1 ]' "rc=$r kpm=$(kv 'kpmtest: kpm')"
$P ver > $D/ko.txt 2>&1; r=$?; kout
kchk k4.ver '[ $r = 0 ]' "rc=$r $(grep -v kpmtest: $D/ko.txt | head -n 1)"
$P load $D/demo-hello.kpm "hi" > $D/ko.txt 2>&1; r=$?; kout
kchk k4.load '[ $r = 0 ] && [ "$(kv "kpmtest: result")" = 0 ]' "rc=$r ioctl=$(kv 'kpmtest: ioctl') result=$(kv 'kpmtest: result')"
$P num > $D/ko.txt 2>&1; r=$?; kout
kchk k4.num '[ "$(kv "kpmtest: num")" = 1 ]' "rc=$r num=$(kv 'kpmtest: num')"
$P info kpm-hello-demo > $D/ko.txt 2>&1; r=$?; kout
kchk k4.info '[ $r = 0 ] && grep -q kpm-hello-demo $D/ko.txt' "rc=$r"
$P ctl kpm-hello-demo "ping" > $D/ko.txt 2>&1; r=$?; kout
kchk k4.ctl '[ $r = 0 ]' "rc=$r result=$(kv 'kpmtest: result')"
kdm
kchk k4.log '[ $(grep -c "kpm hello init" $D/kd.txt) -ge 1 ] && [ $(grep -c "kpm hello control0, args: ping" $D/kd.txt) -ge 1 ]' "init=$(grep -c 'kpm hello init' $D/kd.txt) ctl=$(grep -c 'kpm hello control0' $D/kd.txt)"
$P unload kpm-hello-demo > $D/ko.txt 2>&1; r=$?; kout
kchk k4.unload '[ $r = 0 ] && [ "$(kv "kpmtest: result")" = 0 ]' "rc=$r result=$(kv 'kpmtest: result')"
$P num > $D/ko.txt 2>&1; kout
kchk k4.num0 '[ "$(kv "kpmtest: num")" = 0 ]' "num=$(kv 'kpmtest: num')"
kdm
kchk k4.noerr '[ $(grep -cE "unsupported RELA|overflow in relocation|kpm.*load.*fail" $D/kd.txt) = 0 ]' "errlines=$(grep -cE 'unsupported RELA|overflow in relocation' $D/kd.txt)"
EOF
;;
k5.1) cat <<'EOF'
kshare kpmtest demo-syscallhook.kpm demo-inlinehook.kpm
P=/data/local/tmp/kpmtest; D=/data/local/tmp
# 3 个循环同时跑（每个借用进程各占一个 CPU），ls 每次都 openat；钩子在内核代码段里改指令，所有 CPU 都要看到
kload() { # 编号 文件 参数 名字
$P load $D/$2 $3 > $D/ko.txt 2>&1; r=$?; kout
kchk k5.$1.load '[ $r = 0 ] && [ "$(kv "kpmtest: result")" = 0 ]' "rc=$r result=$(kv 'kpmtest: result')"
}
kspin() { for j in 1 2 3; do ( n=0; while [ $n -lt 40 ]; do ls /system/bin > /dev/null; n=$((n + 1)); done ) & done; wait; }
kunl() { $P unload $2 > $D/ko.txt 2>&1; r=$?; kout; kchk k5.$1.unload '[ $r = 0 ] && [ "$(kv "kpmtest: result")" = 0 ]' "rc=$r result=$(kv 'kpmtest: result')"; }
kload inline demo-syscallhook.kpm inline_hook
kdm; s=$(grep -c 'hook openat success' $D/kd.txt)
kspin
kdm; h=$(grep -c 'hook_chain_0' $D/kd.txt)
kchk k5.inline.hooked '[ "$h" -gt 0 ] && [ "$s" -ge 1 ]' "hook_chain_0=$h success=$s"
cat /proc/cohost | sed "s/^/$(printf 'T%s|' 6) out cohost /"
kunl inline kpm-syscall-hook-demo
kload fp demo-syscallhook.kpm function_pointer_hook
kdm; s=$(grep -c 'hook openat success' $D/kd.txt)
kspin
kdm; h=$(grep -c 'hook_chain_1 before openat' $D/kd.txt)
kchk k5.fp.hooked '[ "$h" -gt 0 ] && [ "$s" -ge 2 ]' "hook_chain_1=$h success=$s"
kunl fp kpm-syscall-hook-demo
kload wrap demo-inlinehook.kpm ""
kdm
kchk k5.wrap.hooked '[ $(grep -c "hook err: 0" $D/kd.txt) -ge 1 ] && [ $(grep -c "after add arg0: 20, arg1: 10, ret: 30" $D/kd.txt) -ge 1 ]' "err0=$(grep -c 'hook err: 0' $D/kd.txt) after=$(grep -c 'after add arg0' $D/kd.txt)"
kunl wrap kpm-inline-hook-demo
kdm
kchk k5.noerr '[ $(grep -cE "unsupported RELA|overflow in relocation|hook openat error" $D/kd.txt) = 0 ]' "errlines=$(grep -cE 'unsupported RELA|overflow in relocation|hook openat error' $D/kd.txt)"
EOF
;;
k6.1) cat <<'EOF'
kshare ksutest ksud-@FAM@ ksu-test-meta.zip ksu-test-mod.zip
D=/data/local/tmp
rm -f $D/ksutest.*
mkdir -p /data/adb; cp $D/ksud-@FAM@ /data/adb/ksud; chmod 755 /data/adb/ksud
/data/adb/ksud module install $D/ksu-test-meta.zip > $D/ko.txt 2>&1; r=$?; kout
kchk k6.meta '[ $r = 0 ]' "rc=$r"
/data/adb/ksud module install $D/ksu-test-mod.zip > $D/ko.txt 2>&1; r=$?; kout
kchk k6.mod '[ $r = 0 ]' "rc=$r"
/data/adb/ksud module list > $D/ko.txt 2>&1; kout
kchk k6.list '[ $(grep -c "ksutest-meta" $D/ko.txt) -ge 1 ] && [ $(grep -c "\"ksutest\"" $D/ko.txt) -ge 1 ]' "ids=$(grep -o '"id": *"[a-z-]*"' $D/ko.txt | tr '\n' ' ')"
EOF
;;
k6.2) cat <<'EOF'
D=/data/local/tmp
i=0; while [ ! -s $D/ksutest.boot-completed ] && [ $i -lt 36 ]; do sleep 5; i=$((i + 1)); done
for st in post-fs-data service boot-completed metamount; do echo "$(printf 'T%s|' 6) out $st: $(cat $D/ksutest.$st 2>&1 | tr '\n' ';')"; done
kchk k6.postfsdata '[ -s $D/ksutest.post-fs-data ] && [ "$(cut -d" " -f5 $D/ksutest.post-fs-data)" = 0 ]' "$(cat $D/ksutest.post-fs-data 2>&1)"
kchk k6.service '[ -s $D/ksutest.service ]' "$(cat $D/ksutest.service 2>&1)"
kchk k6.bootcompleted '[ -s $D/ksutest.boot-completed ]' "$(cat $D/ksutest.boot-completed 2>&1)"
kchk k6.file '[ "$(cat /system/etc/ksutest.txt 2>&1)" = ok ]' "$(cat /system/etc/ksutest.txt 2>&1)"
kchk k6.mount '[ $(grep -c " /system/etc overlay " /proc/mounts) -ge 1 ]' "$(grep ' /system/etc ' /proc/mounts | head -n 1)"
kchk k6.metamount '[ $(grep -c "metamount overlay .* rc 0" $D/ksutest.metamount) -ge 1 ]' "$(tr '\n' ';' < $D/ksutest.metamount)"
EOF
;;
k7.1) cat <<'EOF'
kshare ksutest ksud-@FAM@ kernelsu-@FAM@.ko
D=/data/local/tmp
cp $D/ksud-@FAM@ $D/ksud; chmod 755 $D/ksud
( cd $D && ./ksud boot-patch -b /dev/block/by-name/init_boot --flash -m $D/kernelsu-@FAM@.ko ) > $D/ko.txt 2>&1; r=$?; kout
kchk k7.flash '[ $r = 0 ]' "rc=$r $(tail -n 1 $D/ko.txt)"
EOF
;;
k7.2) cat <<'EOF'
kshare ksutest
kdm
w=$(grep -m1 'welcome to KernelSU version' /data/local/tmp/kd.txt)
timeout 120 /data/local/tmp/ksutest > /data/local/tmp/ko.txt 2>&1; r=$?
kout
kchk k7.module '[ -d /sys/module/kernelsu ]' "$(ls /sys/module/kernelsu | tr '\n' ' ')"
kchk k7.welcome 'echo "$w" | grep -q "version @KV@, package name @PKG@"' "$w"
kchk k7.version '[ $r = 0 ] && [ "$(kv "ksutest: version")" = @KV@ ]' "rc=$r version=$(kv 'ksutest: version')"
EOF
;;
k8.1) cat <<'EOF'
kshare ksutest ksud-@FAM@ kernelsu-@FAM@.ko
D=/data/local/tmp
cp $D/ksud-@FAM@ $D/ksud; chmod 755 $D/ksud
kchk k8.pre '[ ! -d /sys/module/kernelsu ]' "before: $(ls /sys/module | grep -c kernelsu) kernelsu entries"
timeout 120 $D/ksud insmod $D/kernelsu-@FAM@.ko allow_shell=1 > $D/ko.txt 2>&1; r=$?; kout
kchk k8.insmod '[ $r = 0 ]' "rc=$r $(tail -n 1 $D/ko.txt)"
kdm
kchk k8.module '[ -d /sys/module/kernelsu ] && [ $(grep -c "welcome to KernelSU version @KV@" $D/kd.txt) -ge 1 ]' "welcome=$(grep -c 'welcome to KernelSU version' $D/kd.txt)"
timeout 120 $D/ksutest > $D/ko.txt 2>&1; r=$?; kout
kchk k8.version '[ $r = 0 ] && [ "$(kv "ksutest: version")" = @KV@ ]' "rc=$r version=$(kv 'ksutest: version') flags=$(kv 'ksutest: flags')"
timeout 120 $D/ksutest su > $D/ko.txt 2>&1; r=$?; kout
kchk k8.su '[ $r = 0 ] && [ "$(kv "ksutest: su uid")" = 0 ]' "rc=$r uid=$(kv 'ksutest: su uid')"
EOF
;;
*) echo "kl $1.$2 FAIL no-body" ;;
esac
}

# 生成第 n 次开机敲的探针文件：公共函数 + 探针的函数体 + 收尾（不是最后一次开机 reboot，最后一次 reboot -p）
mk() { # 文件 第几次
  local n=$2 last=$((BOOTS))
  {
    hdr
    echo "t6() {"
    echo "kwaitp $WP $WV $WAIT_MAX $n $SETTLE"
    # 声明这次开机要看的项（不知道哪次开机的项都声明在第 1 次里：没打出来的就是 MISSING）
    if [ "$n" = 1 ]; then echo "kl expect ${EXPECT[*]}"; fi
    body "$PROBE" "$n" | sed -e "s/@KV@/$KV/g" -e "s/@PKG@/$PKG/g" -e "s/@FAM@/$FAM/g" -e "s/@COHOST@/$COHOST/g"
    echo 'echo "$(printf '"'"'T%s|'"'"' 6) end boot '"$n"'"'
    echo 'sync; sleep 2'
    if [ "$n" = "$last" ]; then echo "reboot -p"; else echo "reboot"; fi
    echo "}"
    echo "t6"
  } > "$1"
}
P1="$OUT/ksu-$i.p1" P2="$OUT/ksu-$i.p2"
mk "$P1" 1; [ "$BOOTS" -ge 2 ] && mk "$P2" 2
echo "$(date '+%m-%d %H:%M') ksu-$i: probe=$PROBE fam=$FAM cohost=$COHOST ncpus=$NCPUS boots=$BOOTS kernel $(md5sum "$KERNEL" | cut -c1-12) init_boot ${IB:-stock} args '$XARGS $*'"
t0=$(date +%s)
FF=""; [ "${FAIL_FAST:-1}" = 1 ] && FF="$(grep -E '^(FAIL|HANG)	' "$HERE/c3-patterns.txt" | cut -f2 | paste -sd'|')"
XP=()
[ "$BOOTS" -ge 2 ] && XP=(PROBE_EXTRA_2="$P2")
env BOOTS=$BOOTS PROBE_EXTRA_1="$P1" ${XP[@]+"${XP[@]}"} PROBE_ONLY_EXTRA=1 PROBE_START="${PROBE_START:-240}" PROBE_EVERY=99999 HOST_PROBE="${HOST_PROBE:-}" \
    STOP_AT="$FF" \
  "$HERE/qemu-test.sh" "$KERNEL" "$IMG" "$LOG" "${TIMEOUT:-14000}" \
  kimage=shared cohost_layout=1 cohost=$COHOST ncpus=$NCPUS printk.time=1 log_buf_len=4M cohost_watchdog=60 \
  sysctl.kernel.hung_task_timeout_secs=120 $XARGS "$@" > "$OUT/ksu-$i.qemu.out" 2>&1
rm -f "$W/qemu/work.img"
t=$(( $(date +%s) - t0 ))

# ---- 判定 ----
txt=$(tr -d '\r' < "$LOG")
bad=()
n99=$(printf '%s\n' "$txt" | grep -c '^HOST: UML 退出 99')
n0=$(printf '%s\n' "$txt" | grep -c '^HOST: UML 退出 0$')
nw=$(printf '%s\n' "$txt" | grep -c "T6| wait $WP $WV ")
nleft=$(printf '%s\n' "$txt" | grep -c '^HOST: 还映射着 uml-physmem 的进程：0（')
[ "$n99" = $((BOOTS - 1)) ] || bad+=("exit 99 seen $n99 times, want $((BOOTS - 1))")
[ "$n0" = 1 ] || bad+=("exit 0 seen $n0 times, want 1")
[ "$nw" = "$BOOTS" ] || bad+=("$WP=$WV reached in $nw of $BOOTS boots")
[ "$nleft" = "$BOOTS" ] || bad+=("0 processes left mapping uml-physmem in $nleft of $BOOTS exits")
fl=$(printf '%s\n' "$txt" | grep -E "$(grep -E '^(FAIL|HANG)	' "$HERE/c3-patterns.txt" | cut -f2 | paste -sd'|')" | grep -v 'T6|' | head -n 5)
[ -z "$fl" ] || bad+=("failure lines: $(printf '%s' "$fl" | tr '\n' ';' | cut -c1-400)")
for rx in "${LOGREQ[@]}"; do
  printf '%s\n' "$txt" | grep -v 'T6|' | grep -qE "$rx" || bad+=("log lacks: $rx")
done
kr=$(python3 -I "$HERE/c3-judge.py" ksu "$LOG" "${EXPECT[@]}"); krc=$?
[ $krc = 0 ] || bad+=("ksu items: $(printf '%s\n' "$kr" | grep -E 'MISSING|FAIL' | cut -c1-160 | tr '\n' ';' | cut -c1-500)")
printf '%s\n' "$kr"
printf '%s\n' "$txt" | grep -E '^HOST: UML 退出|还映射着|T6\| (wait|end)' | head -n 20
if [ ${#bad[@]} = 0 ]; then res=ok; else res="WRONG: $(IFS='|'; echo "${bad[*]}")"; fi
line="$(date '+%m-%d %H:%M') ksu-$i $PROBE fam=$FAM cohost=$COHOST ncpus=$NCPUS ${t}s | $res"
echo "$line" | tee -a "$OUT/ksu.log"
if [ "$res" = ok ]; then rm -f "$OUT/ksu-$i.qemu.out"; [ -n "${KEEP:-}" ] || gzip -f "$LOG"; fi
[ "$res" = ok ]
