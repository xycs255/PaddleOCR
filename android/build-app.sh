#!/bin/bash
# 把「虚拟安卓」需要的东西放进测试 App（bench/android，都不进 git）：
#   app/src/uml/jniLibs/arm64-v8a/libumlandroid.so   手机版安卓内核（bionic 静态链接，android.config）
#   app/src/uml/jniLibs/arm64-v8a/libvmgfx.so        图形渲染器（gfxstream，用手机 GPU，见 gfx/）
#   app/src/uml/jniLibs/arm64-v8a/libvmnet.so        网络（用户态 NAT，子进程运行，见 net/）
#   app/src/uml/jniLibs/arm64-v8a/libvmperf.so       测速程序（手机和虚拟机里各跑一遍，见 perf/）
#   app/src/uml/jniLibs/arm64-v8a/libvmgap.so        「和真机对比」的零件部分（手机和虚拟机里各跑一遍，见 perf/vmgap.c）
#   app/src/uml/assets/near.apk                      「和真机对比」装进虚拟机的测试 App（见 bench/android/near/）
#   app/src/uml/jniLibs/arm64-v8a/libcohostm1.so     同址内核 M1 原型（见 cohost/）
#   app/src/uml/jniLibs/arm64-v8a/libcohostc0.so     同址模式 C0 探路（见 cohost/c0.c、docs/cohost.md）
#   app/src/uml/jniLibs/arm64-v8a/libvulkan_vm.so    GPU 直通：客户机里用的 Turnip 驱动（见 gpu/turnip/、docs/gpu-turnip.md）
#   app/src/uml/jniLibs/arm64-v8a/libgpuhello.so     GPU 直通测试程序（gpu-hello，手机上跑一遍、虚拟机里跑一遍）
#   app/src/uml/assets/vinit.cpio                    第一阶段启动程序 vinit（initramfs 的第一段）
#   app/src/uml/assets/adreno.cpio                   「手机自带的 GPU 驱动」要的小库（见 gpu/adreno/、docs/gpu-adreno.md），不含厂商文件
#   app/src/uml/assets/init_boot.img                 原厂 init_boot（ramdisk 里只有 /init → vinit，见 vinit/mkstock.sh）
#   app/src/uml/assets/ksu/kernelsu-<家族>.ko         各家 KernelSU 的 LKM（官方、SukiSU Nova），按这个内核编的
#   app/src/uml/assets/ksu/demo-*.kpm                 KernelPatch 的示例 KPM
#   app/src/uml/assets/ksu/ksuinit-<家族>             各家的 ksuinit（App 自己修补 init_boot 用）
# 系统镜像不打包：App 里从 Google 官方地址下载后在手机上拆。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../bench/android/app/src/uml"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p "$APP/jniLibs/arm64-v8a" "$APP/assets" "$HERE/.work"

# VMAP_STACK=0 bash build-app.sh：打包 -novmap 内核（实验，默认不设，行为不变）
VSFX=""; [ "${VMAP_STACK:-1}" = 0 ] && VSFX=-novmap
# 内核开模块支持，KernelSU 用 LKM（管理器修补 init_boot，App 当 bootloader）
KSU=lkm "$HERE/kernel/build.sh" bionic
# 手机上内核是 App 的子进程，带着 App 的 seccomp 过滤器：白名单外的宿主系统调用一发就是 SIGSYS（v90 的 kcmp）。
# 编完先查一遍，不过就不打包（Kfix，见 tools/check-host-syscalls.sh）
"$HERE/tools/check-host-syscalls.sh" "$HERE/../bench/uml/.work/android-bionic-lkm$VSFX"
# 宿主侧调的 C 库函数不能接到内核自己的同名函数（v184 因此写满 16 MB 就崩）
"$HERE/tools/check-host-names.sh" "$HERE/../bench/uml/.work/android-bionic-lkm$VSFX"
# 同址模式的入口不能把内核的变量写进客户机（v146 因此开不了机，见 tools/check-entry-tls.sh）：看编出来的机器码
"$HERE/tools/check-entry-tls.sh" --self-test
"$HERE/tools/check-entry-tls.sh" "$HERE/../bench/uml/.work/android-bionic-lkm$VSFX"
# 每个客户机线程的宿主 TLS 只留 32 KB（补丁 0151）：换了 NDK 装不下就不打包
"$HERE/tools/check-bionic-tls.sh" "$HERE/../bench/uml/.work/android-bionic-lkm$VSFX"
cp "$HERE/.work/linux-android-bionic-lkm$VSFX" "$APP/jniLibs/arm64-v8a/libumlandroid.so"
# stub 程序的副本：内核默认把它写进 memfd 再 exec，有的手机系统拒绝 exec memfd（日志里「stub is gone」），
# App 就用 stub_exe=<原生库目录>/libstubexe.so 让内核直接从文件 exec（和内核里嵌的是同一个文件）
cp "$HERE/../bench/uml/.work/android-bionic-lkm$VSFX/arch/um/kernel/skas/stub_exe" "$APP/jniLibs/arm64-v8a/libstubexe.so"
rm -rf "$APP/assets/ksu" && mkdir -p "$APP/assets/ksu"
cp "$HERE/.work/ksu-bionic$VSFX/"kernelsu-*.ko "$APP/assets/ksu/"
"$HERE/kernel/ksu/build-ksuinit.sh" "$APP/assets/ksu"
# KernelPatch 自带的示例 KPM（和内核里的 KP 同一个提交，见 kernel/kp/build-blob.sh），给 SukiSU 管理器试加载
"$HERE/kernel/kp/build-demos.sh" "$APP/assets/ksu"

"$HERE/gfx/build.sh" android
cp "$HERE/.work/gfx/libvmgfx.so" "$APP/jniLibs/arm64-v8a/libvmgfx.so"

"$HERE/net/build.sh"
cp "$HERE/.work/vmnet" "$APP/jniLibs/arm64-v8a/libvmnet.so"

# 测速程序（M0 基准，见 perf/vmperf.c）：App 在手机上直接跑，也拷进虚拟机跑
# v120：加了 futex 往返（pthread）、睡眠抖动（log / sqrt），静态链接要显式 -lm；同一份源码手机和虚拟机各跑一遍（App 的「M0 基准」）
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$APP/jniLibs/arm64-v8a/libvmperf.so" "$HERE/perf/vmperf.c" -lm
# 和真机差多少（见 perf/vmgap.c）：和测速程序一样两边各跑一遍，另外在手机上当网络测速的对端
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$APP/jniLibs/arm64-v8a/libvmgap.so" "$HERE/perf/vmgap.c"
# 装进虚拟机的测试 App，和 vmgap 一起用（见 bench/android/near/build.sh）
"$HERE/../bench/android/near/build.sh" "$APP/assets/near.apk"
# 同址内核 M1 原型（见 cohost/m1.c）：App「⋮ → 同址内核测试」在手机上直接跑
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -s -o "$APP/jniLibs/arm64-v8a/libcohostm1.so" "$HERE/cohost/m1.c" "$HERE/cohost/m1_entry.S"
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -s -o "$APP/jniLibs/arm64-v8a/libcohostc0.so" "$HERE/cohost/c0.c"

# GPU 直通的驱动和测试程序。两个都不进 vinit.cpio：只有直通开机和「GPU 直通测试」用，由 App 那时才拼进 initramfs
# （BootLoader.prepareInitrd），平时开机不占虚拟机内存。gpu-hello 是动态的安卓程序，叫 lib*.so 是因为只有原生库目录里的文件能执行
"$HERE/gpu/turnip/build.sh"
install -m 0755 "$HERE/.work/turnip/libvulkan_vm.so" "$APP/jniLibs/arm64-v8a/libvulkan_vm.so"
install -m 0755 "$HERE/.work/turnip/gpu-hello" "$APP/jniLibs/arm64-v8a/libgpuhello.so"
# 手机自带的 GPU 驱动那条路（试验，见 gpu/adreno/、docs/gpu-adreno.md）要的小库，都是我们自己写的；手机厂商的驱动不打包，App 开机时从这部手机的
# /vendor 读。做成一段 cpio：选了它的虚拟机开机时才拼进 initramfs，在虚拟机里是 /gpu/adreno/
"$HERE/gpu/adreno/build.sh"
AD="$HERE/.work/adrenoroot"; rm -rf "${AD:?}" && mkdir -p "$AD/gpu/adreno"
install -m 0644 "$HERE/.work/adreno/"*.so "$AD/gpu/adreno/"
(cd "$AD" && find . -mindepth 1 | cpio -o -H newc --owner=0:0 2>/dev/null) > "$APP/assets/adreno.cpio"

R="$HERE/.work/vinitroot-bionic"; rm -rf "$R" && mkdir -p "$R"
# 有函数没人调就停下：多半是合并时丢了 main() 里的一句（例如 char_nodes()），那样的包不能发
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Werror=unused-function -s -o "$R/vinit" "$HERE/vinit/vinit.c"
# 安卓 10 的内部存储（见 vinit/sdcard.c）
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/sdcard-fuse" "$HERE/vinit/sdcard.c"
# 传感器驱动的垫片（见 vinit/vmsens.c）：只有打开了传感器的虚拟机才装，离线测试 vinit/vmsens-test.sh
"$NB/aarch64-linux-android30-clang" -shared -fPIC -O2 -Wall -Wextra -fvisibility=hidden -s -Wl,-soname,vmsens.so -o "$R/vmsens.so" "$HERE/vinit/vmsens.c"
# 厂商系统里高通性能库的替身（见 vinit/vmqperf.c）：由 rom.h 的 rom_qperf() 顶在 libcompiler_rt.so 的位置，离线测试 vinit/vmqperf-test.sh。
# 依赖 libqti_performance.so（到时候那里是挪过去的 compiler_rt）：编的时候拿一个同名的空库来连
QP="$HERE/.work/qperf"; mkdir -p "$QP"
"$NB/aarch64-linux-android30-clang" -shared -nostdlib -x c -Wl,-soname,libqti_performance.so -o "$QP/libqti_performance.so" /dev/null
"$NB/aarch64-linux-android30-clang" -shared -fPIC -O2 -Wall -Wextra -Werror -fvisibility=hidden -s -Wl,-soname,libcompiler_rt.so -Wl,--no-as-needed -o "$R/vmqperf.so" "$HERE/vinit/vmqperf.c" -L"$QP" -lqti_performance
# 振动服务（见 vinit/vmvib.c）：vinit 在 vm.vib= 时拿它换掉底座的样品，离线测试 vinit/vmvib-test.sh
"$NB/aarch64-linux-android30-clang" -O2 -Wall -Wextra -s -o "$R/vmvib" "$HERE/vinit/vmvib.c" -lbinder_ndk -llog
# 每台自己的密钥（见 vinit/tee.h、docs/tee.md）：vmkeys.so 顶替底座的 libsoft_attestation_cert.so，vmgk 顶替门卫，离线测试 vinit/tee-test.sh。
# 要的两个库不在 NDK 里，连的时候拿同名的空库，少一个名字就停下（名字逐个列在 tee-stub.sh）
"$HERE/vinit/tee-stub.sh" "$NB/aarch64-linux-android30-clang" "$HERE/.work/teestub"
"$NB/aarch64-linux-android30-clang" -shared -fPIC -O2 -Wall -Wextra -Werror -fvisibility=hidden -s -Wl,-soname,libsoft_attestation_cert.so -Wl,-z,defs -Wl,-z,now \
  -o "$R/vmkeys.so" "$HERE/vinit/vmkeys.c" -L"$HERE/.work/teestub" -lkeymaster_portable -lcrypto -l:libc++.so -llog
"$NB/aarch64-linux-android30-clang" -O2 -Wall -Wextra -Werror -s -o "$R/vmgk" "$HERE/vinit/vmgk.c" -L"$HERE/.work/teestub" -lcrypto -lbinder_ndk -llog
# GPU 转发自检（见 gpu/kgslpt-selftest.c）：vinit 在 vm.gpu.selftest=1|only 时起它
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -s -I"$HERE/../bench/native" -o "$R/kgslpt-selftest" "$HERE/gpu/kgslpt-selftest.c"
# 内核能力自测（见 vinit/kcheck.c）：vinit 在 vm.kcheck=only 时起它，离线测试 vinit/kcheck-test.sh
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/kcheck" "$HERE/vinit/kcheck.c"
# 补空的 BPF 表（见 vinit/bpfmaps.c）：安卓 15 起由 vinit 接在 bpfloader 后面跑，离线测试 vinit/bpfmaps-test.sh。单独一个目录，好整个绑过去
mkdir -p "$R/bpf"
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/bpf/bpfmaps" "$HERE/vinit/bpfmaps.c"
# 厂商系统开完机后改一个属性（见 vinit/romsoc.c）：放在同一个目录，由 rom.h 的 rom_soc() 接进 init.rc，离线测试 vinit/romsoc-test.sh
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/bpf/romsoc" "$HERE/vinit/romsoc.c"
# 安卓 17 放视频：改媒体模块里的 libui（见 vinit/swcodecui.c），由 vinit.c 的 swcodec_ui_rc() 接进 init.rc，离线测试 vinit/swcodecui-test.sh
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/bpf/swcodecui" "$HERE/vinit/swcodecui.c"
# SELinux 严格模式的规则和标签（见 vinit/sel.h）：用户选了「严格」才用，离线测试 vinit/sel-test.sh
mkdir -p "$R/sel" && cp "$HERE"/vinit/sel/{vm.cil,vm29.cil,hidl.cil,vm_contexts,vm_service_contexts} "$R/sel/"
# 同址模式整程序测试用的小程序（cohost_test 的 C1.9a / C1.10 段，启动参数 cohost_exec=2 时才运行）。
# 和云端测试同一个编法：静态 glibc。
clang --target=aarch64-linux-gnu -static -O2 -fuse-ld=lld -s -o "$R/cohost-hello" "$HERE/cohost/cohost-hello.c"
# T3（cohost-hello 的 android 项会 exec 它）：Android 用到的原语。只放静态的一份，动态的那份要 /lib 里的 glibc，
# 没有它时打印「no cohost-android-dyn, dynamic skipped」
clang --target=aarch64-linux-gnu -static -O2 -fuse-ld=lld -s -o "$R/cohost-android" "$HERE/cohost/cohost-android.c"
# 同址快速路径（cohost_svc / cohost_lazy / cohost_tmpl 等开关）的正确性检查 + 测速：vm.cohost_selftest=/cohost-speed[,压力秒数][,检查名…]。
# 用 NDK 编：要测的就是 bionic 的系统调用桩。编译和本机逻辑检查见 cohost/check-cohost-speed.sh
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -s -o "$R/cohost-speed" "$HERE/cohost/cohost-speed.c"
# C1.9：它最后用 busybox sh 跑 cohost/cohost-sh.sh（busybox 是 Debian 的 busybox-static，bench/uml/build.sh 下载的那个）
mkdir -p "$R/cohost" && cp "${BUSYBOX:-$HERE/../bench/uml/.work/busybox}" "$R/cohost/busybox" && cp "$HERE/cohost/cohost-sh.sh" "$R/cohost/"
(cd "$R" && find . -mindepth 1 | cpio -o -H newc --owner=0:0 2>/dev/null) > "$APP/assets/vinit.cpio"
"$HERE/vinit/mkstock.sh" "$APP/assets/init_boot.img"
ls -l "$APP/jniLibs/arm64-v8a/libumlandroid.so" "$APP/jniLibs/arm64-v8a/libvmgfx.so" "$APP/jniLibs/arm64-v8a/libvmnet.so" \
  "$APP/jniLibs/arm64-v8a/libvulkan_vm.so" "$APP/jniLibs/arm64-v8a/libgpuhello.so" "$APP/assets/vinit.cpio" "$APP/assets/init_boot.img" "$APP/assets/ksu/"*
# 退路：上一版内核（见 tools/prev-kernel.sh）。PREV_APK=<旧 APK> 就现在取；没给就看放着的对不对，没有也照样打包，只是说一声
if [ -n "${PREV_APK:-}" ]; then "$HERE/tools/prev-kernel.sh" "$PREV_APK" || [ $? = 3 ]; else "$HERE/tools/prev-kernel.sh" --check || [ $? = 3 ]; fi
