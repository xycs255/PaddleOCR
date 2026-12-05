#!/bin/bash
# 云端测试：在 QEMU 模拟的 arm64 Linux 里运行 UML 内核，启动安卓镜像，控制台输出写到日志。
# QEMU 是纯软件模拟（没有硬件加速），比真机慢几十倍，只用来验证「能不能启动、卡在哪」。
#
# 用法：qemu-test.sh <UML 内核（glibc 版）> <镜像目录> <日志> [超时秒数] [额外内核参数…]
# 推荐用 kernel/build.sh test 编的测试版内核，加参数 time-travel=inf-cpu（见 kernel/cloud-test.config）
# 镜像目录里要有：system.img vendor.img product.img system_ext.img system_dlkm.img（lpunpack 拆出来的）
set -euo pipefail
KERNEL=$1 IMG=$2 LOG=$3 TIMEOUT=${4:-3000}; shift 4 || true
EXTRA="$*"
# GFX_SOCK=<vmgfx 的 unix socket>：虚拟机的 goldfish pipe 经 QEMU 网络转发到云端主机上的 vmgfx（gfxstream 渲染器）
GFX_SOCK="${GFX_SOCK:-}"
NET=()
if [ -n "$GFX_SOCK" ]; then
  NET=(-netdev "user,id=n0,restrict=on,guestfwd=tcp:10.0.2.100:7000-cmd:socat - UNIX-CONNECT:$GFX_SOCK" -device virtio-net-pci,netdev=n0)
  EXTRA="goldfish_pipe=tcp:10.0.2.100:7000 androidboot.opengles.version=196608 $EXTRA"
fi
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}/qemu"
HOSTK="${HOST_KERNEL:-$W/vmlinuz}"
BB="${BUSYBOX:-$HERE/../../bench/uml/.work/busybox}"
mkdir -p "$W"

# 外层 Linux 的内核（Ubuntu 的 arm64 通用内核）
[ -f "$HOSTK" ] || curl -fsSL -o "$HOSTK" https://cloud-images.ubuntu.com/noble/current/unpacked/noble-server-cloudimg-arm64-vmlinuz-generic

# vinit → initramfs（UML 用 initrd= 从宿主文件读）
CC="clang --target=aarch64-linux-gnu --sysroot=/usr/aarch64-linux-gnu -fuse-ld=lld -static -O2 -L/usr/lib/gcc-cross/aarch64-linux-gnu/13 -B/usr/lib/gcc-cross/aarch64-linux-gnu/13"
rm -rf "$W/vinitroot" && mkdir -p "$W/vinitroot"
$CC -Wall -o "$W/vinitroot/init" "$HERE/../vinit/vinit.c"
(cd "$W/vinitroot" && find . | cpio -o -H newc 2>/dev/null) > "$W/vinit.cpio"

# 工作盘：内核、vinit、各分区镜像、空的 userdata 和 metadata
D="$W/disk"; rm -rf "$D" && mkdir -p "$D"
cp "$KERNEL" "$D/linux" && cp "$W/vinit.cpio" "$D/"
for p in system vendor product system_ext system_dlkm; do ln "$IMG/$p.img" "$D/$p.img" 2>/dev/null || cp "$IMG/$p.img" "$D/"; done
# userdata 和手机上一样是全零的空文件，由安卓的 fs_mgr 第一次启动时格式化（fstab 里的 formattable）；没有 metadata 盘
truncate -s 4G "$D/userdata.img"
# SHARE=<目录>：拷到工作盘的 /w/share，内核参数加 hostfs=/w/share（和手机 App 的「导入 APK」同一个机制）
if [ -n "${SHARE:-}" ]; then cp -r "$SHARE" "$D/share"; EXTRA="hostfs=/w/share $EXTRA"; fi
cat > "$D/run.sh" <<RUN
#!/bin/sh
cd /w
# 调试探针：userdebug 镜像在控制台上开了 shell（console 服务），定时往里敲命令看服务状态和崩溃日志
probe() {
  sleep \${PROBE_START:-900}
  while :; do
    # 完整 logcat 存进 /data（跑完后从 userdata 镜像里取出来），控制台只打关键信息
    # 卡住的 iptables-restore：在等什么（wchan、内核栈），以及一次 iptables 要多久
    echo 'echo ==诊断==; for p in \$(pidof iptables-restore ip6tables-restore); do echo pid \$p \$(su 0 cat /proc/\$p/wchan) \$(su 0 cut -d" " -f3 /proc/\$p/stat); su 0 cat /proc/\$p/stack; done; time su 0 true; time su 0 iptables -w -t filter -S OUTPUT; echo ==诊断结束=='
    # 崩溃缓冲区很小，直接打出来（abort 原因、tombstone 摘要）；完整 logcat 在模拟环境里导出要好几分钟
    echo 'echo ==崩溃==; logcat -d -b crash -v brief | grep -E "Abort message|F libc|F DEBUG.*(pid|Cmdline|signal)" | tail -40; logcat -d -v brief | grep -iE "^[EFW]/.*(hwc|compos|sensor|HostConnection|goldfish|gralloc|EGL)" | tail -40; echo ==崩溃结束=='
    echo 'echo ==探针==; getprop | grep -E "init.svc.(zygote|system_server|servicemanager|surfaceflinger|netd|bpfloader|vold)|boot_completed"; logcat -d -b all -v threadtime > /data/local/tmp/vm-logcat.txt; sync; grep -E " [EF] (netd|Netd|zygote|Zygote|AndroidRuntime|SystemServer|system_server|art|linker|SurfaceFlinger|surfaceflinger|EGL|egl|gralloc|HostConnection|RanchuHwc|DEBUG|libc)" /data/local/tmp/vm-logcat.txt | tail -60; echo ==探针结束=='
    # 额外探针：工作盘上有 probe-extra.txt 就原样敲进控制台（PROBE_EXTRA=<文件> 时拷进来）
    [ -f /w/probe-extra.txt ] && cat /w/probe-extra.txt
    sleep \${PROBE_EVERY:-300}
  done
}
echo "HOST: 启动 UML"
probe | ./linux mem=\${UML_MEM:-2048M} initrd=/w/vinit.cpio \\
  ubd0r=system.img ubd1r=vendor.img ubd2r=product.img ubd3r=system_ext.img ubd4r=system_dlkm.img \\
  ubd5=userdata.img \\
  vm.disks=system,vendor,product,system_ext,system_dlkm,userdata \\
  androidboot.hardware=ranchu androidboot.selinux=permissive androidboot.serialno=VM0001 'androidboot.logcat=*:S' \\
  printk.devkmsg=on vm.prop.apexd.config.dm_create.timeout=60000 \\
  con=null con0=fd:0,fd:1 seccomp=on $EXTRA
echo "HOST: UML 退出 \$?"
RUN
chmod +x "$D/run.sh"
[ -n "${PROBE_EXTRA:-}" ] && cp "$PROBE_EXTRA" "$D/probe-extra.txt"
rm -f "$W/work.img" && mkfs.ext4 -q -d "$D" "$W/work.img" 6G

# 外层 Linux 的 initramfs：busybox + 启动脚本
R="$W/hostroot"; rm -rf "$R" && mkdir -p "$R/bin" "$R/lib"
cp "$BB" "$R/bin/busybox"
cp /usr/aarch64-linux-gnu/lib/ld-linux-aarch64.so.1 /usr/aarch64-linux-gnu/lib/libc.so.6 /usr/aarch64-linux-gnu/lib/libgcc_s.so.1 "$R/lib/"  # UML glibc 版是动态链接
for a in sh mount mkdir sleep cat echo poweroff sync ifconfig; do ln -sf busybox "$R/bin/$a"; done
cat > "$R/init" <<'INIT'
#!/bin/sh
mkdir -p /proc /sys /dev /w /tmp
mount -t proc proc /proc; mount -t sysfs sys /sys; mount -t devtmpfs dev /dev
mkdir -p /dev/shm; mount -t tmpfs -o size=7g tmpfs /dev/shm; mount -t tmpfs tmpfs /tmp
export TMPDIR=/dev/shm
ifconfig eth0 10.0.2.15 netmask 255.255.255.0 up 2>/dev/null
mount -t ext4 /dev/vda /w || echo "HOST: 挂不上工作盘"
/w/run.sh
sync; poweroff -f
INIT
chmod +x "$R/init"
(cd "$R" && find . | cpio -o -H newc 2>/dev/null | gzip -1) > "$W/hostinitrd.gz"

echo "开始 QEMU（超时 ${TIMEOUT}s），日志：$LOG"
timeout "$TIMEOUT" qemu-system-aarch64 -M virt -cpu max,pauth-impdef=on -smp 4 -m 8192 -nographic \
  -kernel "$HOSTK" -initrd "$W/hostinitrd.gz" -append "console=ttyAMA0 rdinit=/init quiet" \
  -drive file="$W/work.img",if=virtio,format=raw,cache=unsafe \
  "${NET[@]}" \
  > "$LOG" 2>&1 || true
echo "QEMU 结束"
