#!/bin/bash
# 云端测试：在 QEMU 模拟的 arm64 Linux 里运行 UML 内核，启动安卓镜像，控制台输出写到日志。
# QEMU 是纯软件模拟（没有硬件加速），比真机慢几十倍，只用来验证「能不能启动、卡在哪」。
#
# 用法：qemu-test.sh <UML 内核（glibc 版）> <镜像目录> <日志> [超时秒数] [额外内核参数…]
# 推荐用 kernel/build.sh test 编的测试版内核，加参数 time-travel=inf-cpu（见 kernel/cloud-test.config）
# 环境变量：INIT_BOOT=<init_boot 镜像>（默认用原厂的，见 vinit/mkstock.sh）、BOOTS=<最多开机次数>（安卓里 reboot 后再开）、
#           PROBE_EXTRA / PROBE_EXTRA_<n>（往控制台敲的命令）、SHARE=<目录>（hostfs 共享）、
#           GSI=<system.img>（用导入的系统：只换 system，vendor/system_dlkm 用镜像目录里的，和手机 App 一样挂 5 个盘）
#           STRESS=<n>（同址测试时 busybox 测试集同时跑 n 份）
#           STOP_AT=<正则>（日志里一出现就关掉 QEMU，比如同址测试用 STOP_AT="Run /init as init process|Kernel panic"）
#           PROBE_START=<秒>（开机后多久第一次敲探针，默认 900）、PROBE_EVERY=<秒>（之后每隔多久，默认 300）
#           KILL_UML_AT=<秒>（UML 启动这么多秒后从外层 kill -9 它的内核进程：借用进程该跟着死，leftovers 是 0；0053）
#           PROBE_ONLY_EXTRA=1（探针只敲 PROBE_EXTRA，不敲下面默认的诊断/崩溃/logcat 三段；c3-run.sh 用）
#           HOST_SELFTEST="[参数…]"（UML 启动之前先在外层系统里跑一遍 /w/cohost-android [参数…]，打印「HOST: host selftest exit N」：
#             T3 的宿主对照组；只要这个就配 STOP_AT='host selftest exit'）
#           CONSOLE_ECHO=1（UML 控制台输出经 /w/console-echo 转出来，它看到「cohost-echo-mark <n>」就往控制台输入敲
#             「cohost-echo-back <n>」：cohost-hello 的 irq 项量控制台中断的来回，0055）
#           HOST_PROBE=<秒>（每隔这么多秒在外层系统里数一次借用进程（子进程）的 VmPTE、RssShmem、线程、maps 行、fd，
#             打一行「HOST: t2-host …」；c3-run.sh 用，见 T2）
#           CKPT=<分钟>（存档：每隔这么多分钟把整个 QEMU 存一次档，容器重启后用 RESUME 接着跑；见 qemu-ckpt.py 开头。
#             工作盘改成 qcow2 叠加层，放在 CKPT_DIR（默认 .work/qemu/ckpt）；QEMU 被 kill -9 时存档留着，脚本退出码 75。
#             超时按客户机跑的时间算：存档停着的时间不算，接着跑时扣掉已经用掉的。和 GFX_SOCK 不能一起用（渲染器的状态存不下来）。
#             CKPT_DISCARD=1：跑完不把工作盘还原成 .work/qemu/work.img，直接删（c3-run.sh 用）
#           GFX=1（在云端主机上起渲染器 vmgfx，surfaceflinger 有了 GPU 才不崩，见下面 GFX_SOCK 那段；经典开机要进系统就得开）
#           RESUME=<存档目录>（不带其他参数：从这个目录里最新的完整存档接着跑，日志接着写、超时扣掉用掉的时间）
#           NIC=1（虚拟机网卡，和手机 App 一样：外层系统里跑 vmnet（net/build.sh linux 编的 Linux 版，gVisor 网络栈，
#             网关 192.168.127.1 兼 DHCP），UML 加 vec0:transport=bess 连它的 unix socket，安卓里是 eth1。
#             vmnet 在外层系统里，存档能存下来，所以可以和 CKPT 一起用；它的输出在 UML 退出后以「HOST: vmnet」打出来。R3）
# 云端经典开机要进系统（sys.boot_completed=1）：GFX=1，再加内核参数 time_dilate=10（0056a：客户机的时间比主机慢 10 倍，
#   netd 等 iptables-restore 的 5 秒才不会在模拟机上超时；见 c3-plan.md 的 CloudBC 一节）
# 不开安卓、只跑一个测试程序：额外内核参数加 vm.cohost_selftest=/cohost-hello[,参数,…] vm.cohost_selftest_poweroff
#   （vinit 在挂分区之前 fork + exec 它，打印「vinit: selftest exit N」后关机，见 vinit.c 的 selftest()）。
# UML 退出后打印外层系统里还剩哪些进程、几个还映射着 UML 的物理内存（memfd uml-physmem）：应该是 0
# 镜像目录里要有：system.img vendor.img product.img system_ext.img system_dlkm.img（lpunpack 拆出来的）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}/qemu"

# 起 QEMU 并等它结束（新开机和 RESUME 共用）。CKPT 时旁边跑 qemu-ckpt.py：存档、按客户机时间管超时
run_qemu() {
  local args=(-M virt -cpu max,pauth-impdef=on -smp 4 -m 8192 -nographic
    -kernel "$HOSTK" -initrd "$INITRD" -append "console=ttyAMA0 rdinit=/init quiet"
    -drive "$DRIVE" "${NET[@]}")
  local q h= rc=0 hrc=0 sock to=$TIMEOUT
  if [ -n "${CKPT:-}" ]; then
    sock=/tmp/qemu-ckpt-$$.qmp
    args+=(-qmp "unix:$sock,server=on,wait=off")
    [ -n "${CK_MEM:-}" ] && args+=(-incoming "exec:lz4 -dc '$CK_MEM'")
    # 超时由 qemu-ckpt.py 按客户机跑的时间管；timeout 只兜底（它死了的话）
    to=$(( TIMEOUT - ${CK_USED:-0} + 1800 ))
  fi
  if [ -n "${CK_MEM:-}" ]; then
    timeout "$to" qemu-system-aarch64 "${args[@]}" >> "$LOG" 2>&1 &
  else
    timeout "$to" qemu-system-aarch64 "${args[@]}" > "$LOG" 2>&1 &
  fi
  q=$!
  if [ -n "${CKPT:-}" ]; then
    python3 -I "$HERE/qemu-ckpt.py" watch --qmp "$sock" --dir "$CK" --log "$LOG" \
      --every "$(awk "BEGIN{print $CKPT * 60}")" --budget "$TIMEOUT" --used "${CK_USED:-0}" ${CK_MEM:+--incoming} &
    h=$!
  fi
  # STOP_AT=<正则>：日志里一出现就关掉 QEMU（比如同址测试只看到 "Run /init" 为止，不用等安卓开完）
  if [ -n "${STOP_AT:-}" ]; then
    while kill -0 $q 2>/dev/null; do
      # QEMU 可能在这 2 秒里自己退了（客户机关机），kill 失败不算错
      if grep -aqE "$STOP_AT" "$LOG" 2>/dev/null; then sleep 2; kill $q 2>/dev/null || true; break; fi
      sleep 2
    done
  fi
  wait $q || rc=$?
  echo "QEMU 结束"
  [ -n "${CKPT:-}" ] || return 0
  wait $h || hrc=$?
  rm -f "$sock"
  # QEMU 没起来或存档恢复不了（qemu-ckpt.py 退出码 2）：存档留着看原因，再 RESUME 多半也一样
  if [ $hrc = 2 ]; then
    echo "QEMU 没起来或存档恢复失败（原因见上面和 $LOG.ckpt），存档目录留着：$CK"
    exit 1
  fi
  # QEMU 被 kill -9（容器重启时整组都死，到不了这里；只死了 QEMU 时到这里），或存档程序出错：存档留着
  if [ $rc = 137 ] || [ $hrc != 0 ]; then
    python3 -I "$HERE/qemu-ckpt.py" info "$CK" || true
    echo "QEMU 退出 $rc，存档程序退出 $hrc：存档留在 $CK，接着跑：RESUME=$CK $0"
    exit 75
  fi
  # 正常结束（包括超时、STOP_AT）：存档没用了。工作盘合回 raw 放回原处（和不存档时一样），或者直接删
  python3 -I "$HERE/qemu-ckpt.py" finish --dir "$CK" ${CKPT_DISCARD:+--discard} --to "$W/work.img"
}

# RESUME=<存档目录>：从最新的完整存档接着跑（参数都在存档目录的 params 里）
if [ -n "${RESUME:-}" ]; then
  CK=$(cd "$RESUME" && pwd)
  . "$CK/params"
  INITRD="$CK/hostinitrd.gz"
  # 赋值单独一行：prep-resume 失败时 set -e 在这里停（eval "$(…)" 会吞掉失败，变成不带 -incoming 重新开机）
  v=$(python3 -I "$HERE/qemu-ckpt.py" prep-resume --dir "$CK" --log "$LOG")
  eval "$v"
  DRIVE="id=wd,file=$CK_ACTIVE,if=virtio,format=qcow2,cache=unsafe"
  echo "接着跑存档 $CK_N（已用 ${CK_USED}s，超时 ${TIMEOUT}s），日志：$LOG"
  run_qemu
  exit 0
fi

KERNEL=$1 IMG=$2 LOG=$3 TIMEOUT=${4:-3000}; shift 4 || true
EXTRA="$*"
# GFX_SOCK=<vmgfx 的 unix socket>：虚拟机的 goldfish pipe 经 QEMU 网络转发到云端主机上的 vmgfx（gfxstream 渲染器）
GFX_SOCK="${GFX_SOCK:-}"
# GFX=1：自己在云端主机上起渲染器（gfx/build.sh host 编的 vmgfx：gfxstream + Mesa llvmpipe 软件渲染），QEMU 结束时关掉，
# 输出在 <日志>.vmgfx。EGL 要走 surfaceless 平台：容器里没有显示、没有 /dev/dri，默认平台下 eglInitialize 失败，
# 渲染器「Failed to find exactly 1 GLES 2.x config: found 0」起不来（CloudBC）。没有渲染器时 surfaceflinger 每次
# abort 都让 init 重启 zygote，经典开机进不了系统；有了它 surfaceflinger 一直在跑。不能和 CKPT 一起用（同 GFX_SOCK）
if [ -n "${GFX:-}" ] && [ -z "$GFX_SOCK" ]; then
  VMGFX="${VMGFX:-$HERE/../.work/gfx/build-host/vmgfx}"
  [ -x "$VMGFX" ] || { echo "没有 $VMGFX：先编 gfx/build.sh host"; exit 1; }
  [ -z "${CKPT:-}" ] || { echo "CKPT 和 GFX 不能一起用：主机上渲染器的状态存不进存档"; exit 1; }
  GFX_SOCK="$W/vmgfx-$$.sock"
  mkdir -p "$W" && rm -f "$GFX_SOCK"
  EGL_PLATFORM=surfaceless "$VMGFX" "$GFX_SOCK" > "$LOG.vmgfx" 2>&1 &
  GFX_PID=$!
  trap 'kill $GFX_PID 2>/dev/null; rm -f "$GFX_SOCK"' EXIT
  for t in $(seq 50); do [ -S "$GFX_SOCK" ] && break; sleep 0.2; done
  [ -S "$GFX_SOCK" ] || { echo "渲染器没起来，见 $LOG.vmgfx"; exit 1; }
fi
NET=()
if [ -n "$GFX_SOCK" ]; then
  NET=(-netdev "user,id=n0,restrict=on,guestfwd=tcp:10.0.2.100:7000-cmd:socat - UNIX-CONNECT:$GFX_SOCK" -device virtio-net-pci,netdev=n0)
  EXTRA="goldfish_pipe=tcp:10.0.2.100:7000 androidboot.opengles.version=196608 $EXTRA"
fi
# NIC=1：网卡（R3）。MAC 和手机 App 的一样（vmnet 按它固定分配 192.168.127.2）
VMNET=
if [ -n "${NIC:-}" ]; then
  VMNET="${VMNET_BIN:-$HERE/../.work/vmnet-linux}"
  [ -x "$VMNET" ] || { echo "没有 $VMNET：先编 net/build.sh linux"; exit 1; }
  EXTRA="vec0:transport=bess,dst=/tmp/vmnet.sock,mac=5a:94:ef:e4:0c:ee $EXTRA"
fi
HOSTK="${HOST_KERNEL:-$W/vmlinuz}"
BB="${BUSYBOX:-$HERE/../../bench/uml/.work/busybox}"
mkdir -p "$W"

# 外层 Linux 的内核（Ubuntu 的 arm64 通用内核）
[ -f "$HOSTK" ] || curl -fsSL -o "$HOSTK" https://cloud-images.ubuntu.com/noble/current/unpacked/noble-server-cloudimg-arm64-vmlinuz-generic

# initramfs = vinit.cpio（vinit 本体，App 里来自 APK）+ init_boot 分区里的 ramdisk（只有 /init → vinit 的链接；
# KernelSU 修补后变成 /init = ksuinit、/init.real → vinit、/kernelsu.ko）。内核按顺序解开拼在一起的两段。
CC="clang --target=aarch64-linux-gnu --sysroot=/usr/aarch64-linux-gnu -fuse-ld=lld -static -O2 -L/usr/lib/gcc-cross/aarch64-linux-gnu/13 -B/usr/lib/gcc-cross/aarch64-linux-gnu/13"
rm -rf "$W/vinitroot" && mkdir -p "$W/vinitroot"
$CC -Wall -o "$W/vinitroot/vinit" "$HERE/../vinit/vinit.c"
# 同址模式整程序测试用的小程序（和 App 一样放进 vinit.cpio；启动参数 cohost_exec=2 时 cohost_test 才运行它）
$CC -Wall -s -o "$W/vinitroot/cohost-hello" "$HERE/../cohost/cohost-hello.c"
# T3：Android 用到的原语（共享内存、binder、seccomp、userfaultfd……），静态一份、动态链接一份；动态的那份用
# vinitroot 里的 /lib（和下面外层系统一样拷 ld-linux、libc，pthread_exit 要 libgcc_s）。静态的跑完自己再跑动态的
CCD="clang --target=aarch64-linux-gnu -fuse-ld=lld -O2"
$CC -Wall -s -o "$W/vinitroot/cohost-android" "$HERE/../cohost/cohost-android.c"
# CONSOLE_ECHO：外层系统里的控制台应答程序（0055）
$CC -Wall -s -o "$W/console-echo" "$HERE/../cohost/console-echo.c"
$CCD -Wall -s -o "$W/vinitroot/cohost-android-dyn" "$HERE/../cohost/cohost-android.c"
mkdir -p "$W/vinitroot/lib"
cp /usr/aarch64-linux-gnu/lib/ld-linux-aarch64.so.1 /usr/aarch64-linux-gnu/lib/libc.so.6 /usr/aarch64-linux-gnu/lib/libgcc_s.so.1 "$W/vinitroot/lib/"
# C1.9：cohost-hello 最后用 busybox sh 跑测试集（busybox 是 Debian 的 busybox-static，和外层 initramfs 同一个）
mkdir -p "$W/vinitroot/cohost" && cp "$BB" "$W/vinitroot/cohost/busybox" && cp "$HERE/../cohost/cohost-sh.sh" "$W/vinitroot/cohost/"
# STRESS=<n>：同时跑 n 份测试集（压力测试，见 tools/cohost-stress.sh）
[ -n "${STRESS:-}" ] && echo "$STRESS" > "$W/vinitroot/cohost/stress"
(cd "$W/vinitroot" && find . -mindepth 1 | cpio -o -H newc 2>/dev/null) > "$W/vinit.cpio"
"$HERE/../vinit/mkstock.sh" "$W/init_boot-stock.img"

# 工作盘：内核、init_boot、各分区镜像、空的 userdata 和 metadata
D="$W/disk"; rm -rf "$D" && mkdir -p "$D"
cp "$KERNEL" "$D/linux" && cp "$W/vinit.cpio" "$D/"
# init_boot 分区（和手机 App 一样）：boot 镜像 v4。INIT_BOOT=<镜像> 用现成的（比如修补过的）
cp "${INIT_BOOT:-$W/init_boot-stock.img}" "$D/init_boot.img"
truncate -s 32M "$D/init_boot.img"
if [ -n "${GSI:-}" ]; then
  ln "$GSI" "$D/system.img" 2>/dev/null || cp "$GSI" "$D/system.img"
  for p in vendor system_dlkm; do ln "$IMG/$p.img" "$D/$p.img" 2>/dev/null || cp "$IMG/$p.img" "$D/"; done
  DISKS="ubd0r=system.img ubd1r=vendor.img ubd2r=system_dlkm.img ubd3=userdata.img ubd4=init_boot.img vm.disks=system,vendor,system_dlkm,userdata,init_boot selinux_permissive=1"
else
  for p in system vendor product system_ext system_dlkm; do ln "$IMG/$p.img" "$D/$p.img" 2>/dev/null || cp "$IMG/$p.img" "$D/"; done
  DISKS="ubd0r=system.img ubd1r=vendor.img ubd2r=product.img ubd3r=system_ext.img ubd4r=system_dlkm.img ubd5=userdata.img ubd6=init_boot.img vm.disks=system,vendor,product,system_ext,system_dlkm,userdata,init_boot"
fi
# userdata 和手机上一样是全零的空文件，由安卓的 fs_mgr 第一次启动时格式化（fstab 里的 formattable）；没有 metadata 盘
truncate -s 4G "$D/userdata.img"
# SHARE=<目录>：拷到工作盘的 /w/share，内核参数加 hostfs=/w/share（和手机 App 的「导入 APK」同一个机制）
if [ -n "${SHARE:-}" ]; then cp -r "$SHARE" "$D/share"; EXTRA="hostfs=/w/share $EXTRA"; fi
cat > "$D/run.sh" <<RUN
#!/bin/sh
cd /w
# 调试探针：userdebug 镜像在控制台上开了 shell（console 服务），定时往里敲命令看服务状态和崩溃日志
# 开始时间和间隔在主机上代进来（PROBE_START / PROBE_EVERY），这个外层系统里没有这两个环境变量。
# 分段睡，UML 退出（/tmp/uml.rc 出现）后两秒内结束：「probe | linux」这条管道要等两边都退出，
# 不然 UML 关机或重启后还要白等到下一次敲探针
nap() {
  t=0
  while [ \$t -lt \$1 ]; do [ -e /tmp/uml.rc ] && return 1; sleep 2; t=\$((t + 2)); done
  [ ! -e /tmp/uml.rc ]
}
probe() {
  nap ${PROBE_START:-900} || return 0
  while :; do
    read up rest < /proc/uptime
    echo "HOST: 敲探针（第 \$BOOTN 次开机，外层系统已运行 \${up%.*} 秒）" >&2
    # 额外探针（放最前面，后面导 logcat 很慢）：工作盘上有 probe-extra.txt 就原样敲进控制台（PROBE_EXTRA=<文件> 时拷进来）
    [ -f /w/probe-extra.txt ] && cat /w/probe-extra.txt
    [ -f /w/probe-extra-\$BOOTN.txt ] && cat /w/probe-extra-\$BOOTN.txt
    if [ -z "${PROBE_ONLY_EXTRA:-}" ]; then
    # 完整 logcat 存进 /data（跑完后从 userdata 镜像里取出来），控制台只打关键信息
    # 卡住的 iptables-restore：在等什么（wchan、内核栈），以及一次 iptables 要多久
    echo 'echo ==诊断==; for p in \$(pidof iptables-restore ip6tables-restore); do echo pid \$p \$(su 0 cat /proc/\$p/wchan) \$(su 0 cut -d" " -f3 /proc/\$p/stat); su 0 cat /proc/\$p/stack; done; time su 0 true; time su 0 iptables -w -t filter -S OUTPUT; echo ==诊断结束=='
    # 崩溃缓冲区很小，直接打出来（abort 原因、tombstone 摘要）；完整 logcat 在模拟环境里导出要好几分钟
    echo 'echo ==崩溃==; logcat -d -b crash -v brief | grep -E "Abort message|F libc|F DEBUG.*(pid|Cmdline|signal)" | tail -40; logcat -d -v brief | grep -iE "^[EFW]/.*(hwc|compos|sensor|HostConnection|goldfish|gralloc|EGL)" | tail -40; echo ==崩溃结束=='
    echo 'echo ==探针==; getprop | grep -E "init.svc.(zygote|system_server|servicemanager|surfaceflinger|netd|bpfloader|vold)|boot_completed"; logcat -d -b all -v threadtime > /data/local/tmp/vm-logcat.txt; sync; grep -E " [EF] (netd|Netd|zygote|Zygote|AndroidRuntime|SystemServer|system_server|art|linker|SurfaceFlinger|surfaceflinger|EGL|egl|gralloc|HostConnection|RanchuHwc|DEBUG|libc)" /data/local/tmp/vm-logcat.txt | tail -60; echo ==探针结束=='
    fi
    nap ${PROBE_EVERY:-300} || return 0
  done
}
# UML 退出后外层系统里还剩什么：UML 的进程（内核进程、借用进程）都该跟着退出。
# 内核线程（父进程是 2）不列；映射着 memfd uml-physmem 的进程数应该是 0，不是 0 时等几秒再看是不是在退出途中
leftovers() {
  echo "HOST: UML 退出后的进程："
  ps -eo pid,ppid,stat,comm | while read pid ppid rest; do [ "\$ppid" = 2 ] || [ "\$pid" = 2 ] || echo "HOST:   \$pid \$ppid \$rest"; done
  for t in 0 1 2 3 4 5; do
    m=\$(grep -l uml-physmem /proc/[0-9]*/maps 2>/dev/null | wc -l)
    [ "\$m" = 0 ] && break
    sleep 1
  done
  echo "HOST: 还映射着 uml-physmem 的进程：\$m（\${t} 秒后）"
  [ "\$m" = 0 ] || grep -l uml-physmem /proc/[0-9]*/maps 2>/dev/null | sed 's,^,HOST:   ,'
}
# HOST_PROBE：内核进程的子进程里名字也叫 linux 的（借用进程，加上 UML 自己 clone 出来不 exec 的辅助进程：
# 经典开机也有 1 个）加起来的宿主开销（T2；memory#4/#5、syscalls#12 要量的）。借用进程的那份是
# 减去同一个内核经典开机的数。0052 之后借用进程和内核进程共用一张 fd 表，fd 数是同一张表数了几遍。
# 最后一列是内核进程自己的同样几项
host_probe() {
  iv=\$1
  while nap \$iv; do
    read up rest < /proc/uptime
    n=0 pte=0 shm=0 thr=0 maps=0 fds=0 kl=-
    for d in /proc/[0-9]*; do
      [ "\$(cat \$d/comm 2>/dev/null)" = linux ] || continue
      pp=\$(sed -n 's/^PPid:[^0-9]*//p' \$d/status 2>/dev/null)
      v=\$(awk '/^VmPTE:/{a=\$2} /^RssShmem:/{b=\$2} /^Threads:/{c=\$2} END{print a+0, b+0, c+0}' \$d/status 2>/dev/null)
      m=\$(wc -l < \$d/maps 2>/dev/null) f=\$(ls \$d/fd 2>/dev/null | wc -l)
      if [ "\$(cat /proc/\$pp/comm 2>/dev/null)" = linux ]; then
        set -- \$v
        n=\$((n + 1)) pte=\$((pte + \$1)) shm=\$((shm + \$2)) thr=\$((thr + \$3)) maps=\$((maps + m)) fds=\$((fds + f))
      else
        set -- \$v
        kl="vmpte_kb \$1 rssshmem_kb \$2 threads \$3 maps \$m fds \$f"
      fi
    done
    echo "HOST: t2-host up \${up%.*} children \$n vmpte_kb \$pte rssshmem_kb \$shm threads \$thr maps \$maps fds \$fds | kernel \$kl"
  done
}
# KILL_UML_AT：内核进程是名字叫 linux、父进程不叫 linux 的那个（借用进程是它 fork 出来的，也叫 linux）
kill_uml() {
  nap \$1 || return 0
  k=
  for d in /proc/[0-9]*; do
    [ "\$(cat \$d/comm 2>/dev/null)" = linux ] || continue
    pp=\$(grep '^PPid:' \$d/status | tr -dc 0-9)
    [ "\$(cat /proc/\$pp/comm 2>/dev/null)" = linux ] || k=\${d#/proc/}
  done
  m=\$(grep -l uml-physmem /proc/[0-9]*/maps 2>/dev/null | wc -l)
  echo "HOST: kill -9 内核进程 \${k:-没找到}（这时映射着 uml-physmem 的进程 \$m 个）"
  [ -n "\$k" ] && kill -9 \$k
}
# 「bootloader」：每次开机从 init_boot 分区取出 ramdisk 交给内核（内核自己解 lz4/gzip）
load_ramdisk() {
  ks=\$(od -An -tu4 -j8 -N4 init_boot.img | tr -d ' ')
  rs=\$(od -An -tu4 -j12 -N4 init_boot.img | tr -d ' ')
  { cat vinit.cpio; dd if=init_boot.img bs=4096 skip=\$(( 1 + (ks + 4095) / 4096 )) 2>/dev/null | head -c "\$rs"; } > /w/ramdisk.img
  echo "HOST: init_boot 里的 ramdisk \$rs 字节"
}
# HOST_SELFTEST：T3 的宿主对照组，同一个程序直接跑在外层 Linux 上
if [ -n "${HOST_SELFTEST+x}" ]; then
  echo "HOST: host selftest"
  /w/cohost-android ${HOST_SELFTEST:-}
  echo "HOST: host selftest exit \$?"
fi
# NIC：vmnet 在整个运行期间只起一次（UML 的网卡每 up 一次连一次，重启后再连）；标准输入关了它就退出，
# 所以给它一个不会结束的 tail -f。输出留在 /tmp/vmnet.log，UML 退出后打出来
if [ -x /w/vmnet ]; then
  tail -f /dev/null | /w/vmnet /tmp/vmnet.sock > /tmp/vmnet.log 2>&1 &
  for t in 1 2 3 4 5 6 7 8 9 10; do [ -S /tmp/vmnet.sock ] && break; sleep 1; done
  echo "HOST: vmnet socket \$(ls /tmp/vmnet.sock 2>&1)"
fi
# 安卓里重启：内核带 reboot_exit 时退出码 99，重新取 ramdisk 再开机（最多 BOOTS 次）
export BOOTN=1
while :; do
load_ramdisk
echo "HOST: 启动 UML（第 \$BOOTN 次开机）"
rm -f /tmp/uml.rc
${KILL_UML_AT:+kill_uml $KILL_UML_AT &}
${HOST_PROBE:+host_probe $HOST_PROBE &}
uml() {
  ./linux mem=\${UML_MEM:-2048M} initrd=/w/ramdisk.img reboot_exit \\
  $DISKS \\
  androidboot.hardware=ranchu androidboot.selinux=permissive androidboot.serialno=VM0001 'androidboot.logcat=*:S' \\
  printk.devkmsg=on vm.prop.apexd.config.dm_create.timeout=60000 \\
  con=null con0=fd:0,fd:1 seccomp=on $EXTRA; echo \$? > /tmp/uml.rc
}
# CONSOLE_ECHO：控制台输出经应答程序转出，它的回答经 FIFO 和探针一起进控制台输入
if [ -x /w/console-echo ]; then
  rm -f /tmp/echo.fifo; mkfifo /tmp/echo.fifo
  { probe & cat /tmp/echo.fifo; } | uml | /w/console-echo /tmp/echo.fifo
else
  probe | uml
fi
rc=\$(cat /tmp/uml.rc)
echo "HOST: UML 退出 \$rc"
[ "\$rc" -ge 128 ] 2>/dev/null && busybox dmesg | tail -n 60 | sed 's/^/HOST: dmesg /'
[ -f /tmp/vmnet.log ] && sed 's/^/HOST: vmnet /' /tmp/vmnet.log | tail -n 40
leftovers
[ \$rc = 99 ] && [ \$BOOTN -lt ${BOOTS:-1} ] || break
BOOTN=\$((BOOTN + 1))
done
RUN
chmod +x "$D/run.sh"
[ -n "${PROBE_EXTRA:-}" ] && cp "$PROBE_EXTRA" "$D/probe-extra.txt"
[ -n "${HOST_SELFTEST+x}" ] && cp "$W/vinitroot/cohost-android" "$W/vinitroot/cohost-android-dyn" "$D/"
[ -n "${CONSOLE_ECHO:-}" ] && cp "$W/console-echo" "$D/"
[ -n "$VMNET" ] && cp "$VMNET" "$D/vmnet"
# PROBE_EXTRA_<n>=<文件>：只在第 n 次开机时敲（配合 BOOTS=<次数> 测「刷入 → 重启」）
for n in 1 2 3; do v="PROBE_EXTRA_$n"; [ -n "${!v:-}" ] && cp "${!v}" "$D/probe-extra-$n.txt"; done
rm -f "$W/work.img" && mkfs.ext4 -q -d "$D" "$W/work.img" 6G

# 外层 Linux 的 initramfs：busybox + 启动脚本
R="$W/hostroot"; rm -rf "$R" && mkdir -p "$R/bin" "$R/lib"
cp "$BB" "$R/bin/busybox"
cp /usr/aarch64-linux-gnu/lib/ld-linux-aarch64.so.1 /usr/aarch64-linux-gnu/lib/libc.so.6 /usr/aarch64-linux-gnu/lib/libgcc_s.so.1 "$R/lib/"  # UML glibc 版是动态链接
for a in sh mount mkdir sleep cat echo poweroff sync ifconfig od dd head tail tr ps grep wc sed awk ls mkfifo rm; do ln -sf busybox "$R/bin/$a"; done
cat > "$R/init" <<'INIT'
#!/bin/sh
mkdir -p /proc /sys /dev /w /tmp
mount -t proc proc /proc; mount -t sysfs sys /sys; mount -t devtmpfs dev /dev
# UML 自己被主机信号杀掉（内核进程段错误之类，控制台上只有一行 Segmentation fault）时，让外层内核把寄存器记进它的日志，
# UML 退出后打出来（下面的「HOST: dmesg」行）。外层内核带 quiet，这些行平时不上控制台
echo 1 > /proc/sys/kernel/print-fatal-signals 2>/dev/null
mkdir -p /dev/shm; mount -t tmpfs -o size=7g tmpfs /dev/shm; mount -t tmpfs tmpfs /tmp
export TMPDIR=/dev/shm
ifconfig eth0 10.0.2.15 netmask 255.255.255.0 up 2>/dev/null
mount -t ext4 /dev/vda /w || echo "HOST: 挂不上工作盘"
/w/run.sh
sync; poweroff -f
INIT
chmod +x "$R/init"
(cd "$R" && find . | cpio -o -H newc 2>/dev/null | gzip -1) > "$W/hostinitrd.gz"

INITRD="$W/hostinitrd.gz"
DRIVE="file=$W/work.img,if=virtio,format=raw,cache=unsafe"
if [ -n "${CKPT:-}" ]; then
  [ -z "$GFX_SOCK" ] || { echo "CKPT 和 GFX_SOCK 不能一起用：主机上渲染器的状态存不进存档"; exit 1; }
  # 存档目录：raw 工作盘挪进来当底盘（同一个文件系统，mv 不拷），上面一层 qcow2；c3-run.sh 放的 caller.* 留着
  CK=$(realpath -m "${CKPT_DIR:-$W/ckpt}")
  mkdir -p "$CK"
  find "$CK" -mindepth 1 -maxdepth 1 ! -name 'caller.*' -exec rm -rf {} +
  mv "$W/work.img" "$CK/base.img"
  cp "$W/hostinitrd.gz" "$CK/"
  INITRD="$CK/hostinitrd.gz"
  qemu-img create -q -f qcow2 -F raw -b "$CK/base.img" "$CK/ov-0.qcow2"
  DRIVE="id=wd,file=$CK/ov-0.qcow2,if=virtio,format=qcow2,cache=unsafe"
  LOG=$(realpath -m "$LOG") STOP_AT="${STOP_AT:-}"
  rm -f "$LOG.ckpt"
  declare -p LOG TIMEOUT STOP_AT HOSTK CKPT NET > "$CK/params"
  echo "存档：每 ${CKPT} 分钟一次，存在 $CK"
fi
echo "开始 QEMU（超时 ${TIMEOUT}s），日志：$LOG"
run_qemu
