#!/bin/bash
# 编译「能跑安卓」的用户态内核：UML arm64 默认配置 + android.config（binder、SELinux、4K 页……）。
#
#   build.sh glibc    普通 arm64 Linux 版（云端 QEMU 模拟机里测）→ ../.work/linux-android-glibc
#   build.sh bionic   手机版（NDK + bionic 静态链接）            → ../.work/linux-android-bionic
#   KSU=lkm build.sh …  内核开模块支持（linux-android-<flavor>-lkm），各家 KernelSU 编成 kernelsu.ko（ksu-<flavor>/）；
#                       KSU=0 不要 KernelSU；默认 KSU=1 是编进内核
#   VMAP_STACK=0 build.sh …  实验：内核栈不走 vmalloc（novmap.config），产物带 -novmap 后缀；默认不开，见 android/docs/gsi-and-fork-plan.md
#   build.sh test     云端测试版：glibc + cloud-test.config（单核、时间旅行）→ ../.work/linux-android-test
#
# 源码和补丁与 bench/uml/build.sh 共用（同一个钉住的提交、同一组 patches/*.patch）。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UML="$HERE/../../bench/uml"
SRC="${UML_WORK:-$UML/.work}/src"
OUT="$HERE/../.work"
REPO=https://github.com/zalexdev/linux-um-arm64.git
COMMIT=32e5e10b81d8
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
STUB="STUB_EXE_LDFLAGS=-fuse-ld=lld -Wl,-n -Wl,--no-rosegment -static"
flavor="${1:-glibc}"
mkdir -p "$OUT"

if [ ! -d "$SRC/.git" ]; then
  git init -q "$SRC"
  git -C "$SRC" remote add origin "$REPO"
fi
if [ "$(git -C "$SRC" rev-parse --short=12 HEAD 2>/dev/null)" != "$COMMIT" ]; then
  git -C "$SRC" fetch -q --depth 1 origin um-arm64
  git -C "$SRC" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$SRC" rev-parse --short=12 HEAD)" = "$COMMIT" || { echo "分支已更新，和钉住的提交不同"; exit 1; }
git -C "$SRC" checkout -q -- . && git -C "$SRC" clean -fdq  # 补丁会新建文件，先清掉上次的
for p in "$UML"/patches/*.patch; do git -C "$SRC" apply "$p"; done
# KernelSU（KSU=0 不要）：拷进 drivers/kernelsu 并打 UML 移植补丁，见 ksu/setup.sh
KSUVER=()
if [ "${KSU:-1}" = 1 ]; then
  KSUVER=("$("$HERE/ksu/setup.sh" "$SRC" "${UML_WORK:-$UML/.work}")")
fi

# KernelPatch（SukiSU 的 KPM 要它）：LKM 模式下编进内核，见 kp/setup.sh
if [ "${KSU:-1}" = lkm ]; then
  "$HERE/kp/setup.sh" "$SRC" "${UML_WORK:-$UML/.work}"
fi

frags="$HERE/android.config"
case "$flavor" in
  glibc)  triple=aarch64-linux-gnu; llvm=1; strip=llvm-strip ;;
  test)   triple=aarch64-linux-gnu; llvm=1; strip=llvm-strip; frags="$frags $HERE/cloud-test.config" ;;
  bionic) triple=aarch64-linux-android30; llvm="$NB/"; strip="$NB/llvm-strip" ;;
  *) echo "用法：$0 glibc|bionic|test"; exit 1 ;;
esac
case "${KSU:-1}" in
  1)   frags="$frags $HERE/ksu/ksu.config" ;;   # 编进内核
  lkm) frags="$frags $HERE/ksu/lkm.config $HERE/kp/kp.config" ;;   # 编成 kernelsu.ko；内核带 KernelPatch
esac
sfx=""; [ "${KSU:-1}" = lkm ] && sfx=-lkm
# 实验（默认不开，默认构建一个字节都不变）：VMAP_STACK=0 把内核栈从 vmalloc 挪回直接映射，见 novmap.config。
# 编译时选项（内核命令行改不了）；产物、构建目录都带 -novmap，不会盖掉正常内核
if [ "${VMAP_STACK:-1}" = 0 ]; then
  frags="$frags $HERE/novmap.config"
  sfx="$sfx-novmap"
fi
B="${UML_WORK:-$UML/.work}/android-$flavor$sfx"
# 内核版本号：7.2.99-rc4-android14（不带 -vm，用户要的）。
#   SUBLEVEL 99：KernelSU 的 ksud「直接安装」先查内核是不是 GKI（版本号第三段 > 5，或 5.10+），
#     7.2.0 过不了；第三段只影响版本号字符串和 LINUX_VERSION_CODE 的最低一档，内核代码不看它。
#   -android14：管理器按 androidNN-主.次 解析 KMI（得到 android14-7.2），和虚拟机里的安卓版本对应。
#   LOCALVERSION= 并关掉 LOCALVERSION_AUTO：不带 -gXXXX-dirty（源码树打了补丁总是 dirty）。
#   KBUILD_BUILD_*：「关于手机」会把编译的用户名和电脑名（以前是 root@vm）接在版本号后面，写成谷歌内核的通用写法。
VER=(SUBLEVEL=99 LOCALVERSION= KBUILD_BUILD_USER=build-user KBUILD_BUILD_HOST=build-host)
kmake() { make -C "$SRC" O="$B" ARCH=um SUBARCH=arm64 LLVM="$llvm" CLANG_TARGET_FLAGS_arm64="$triple" "$STUB" "${VER[@]}" "${KSUVER[@]}" "$@"; }

kmake defconfig >/dev/null
"$SRC/scripts/kconfig/merge_config.sh" -m -O "$B" "$B/.config" $frags >/dev/null
"$SRC/scripts/config" --file "$B/.config" -d LOCALVERSION_AUTO --set-str LOCALVERSION "-android14"
[ "$flavor" = bionic ] && "$SRC/scripts/config" --file "$B/.config" -e STATIC_LINK
kmake olddefconfig >/dev/null
# 少了它，kmalloc_nolock() 每次都返回空，Android 17 的 netd 开机自检过不去，5 秒重启一次（补丁 0119）
grep -qx CONFIG_HAVE_ALIGNED_STRUCT_PAGE=y "$B/.config" || { echo "缺 CONFIG_HAVE_ALIGNED_STRUCT_PAGE" >&2; exit 1; }
# GPU 直通和内核自己的 dma-buf 堆要同时编进去，开机时再二选一（补丁 0124）。0124 之前两者在 Kconfig 里互斥：
# 源码树没打上 0124 时开了堆，直通会一声不响地没了，手机上只看到 GPU 变慢
for o in CONFIG_UML_KGSLPT CONFIG_DMABUF_HEAPS_SYSTEM; do
  grep -qx "$o=y" "$B/.config" || { echo "缺 $o（源码树打上补丁 0124 了吗）" >&2; exit 1; }
done

# 片段里要的选项，olddefconfig 之后还在不在（依赖不满足会被悄悄丢掉）。少了就停：安卓少一样能力，往往要到手机上开机才看得出来。
# 已知在 UML 上没有的两个：调度的 uclamp 要 CPU 调频（schedutil），UML 没有。
# PERF_EVENTS、BPF_EVENTS 从补丁 0122 起有了，不能再放进来：少了它们，安卓 17 QPR2 的 system_server 每 11 秒崩一次
KNOWN_OFF=" CONFIG_UCLAMP_TASK=y CONFIG_UCLAMP_TASK_GROUP=y "
missing=0
if [ "${VMAP_STACK:-1}" = 0 ] && ! grep -qx '# CONFIG_VMAP_STACK is not set' "$B/.config"; then
  echo "未生效：# CONFIG_VMAP_STACK is not set"; missing=1
fi
while IFS= read -r line; do
  case "$line" in CONFIG_*=*) ;; *) continue ;; esac
  grep -qxF "$line" "$B/.config" || case "$KNOWN_OFF" in
    *" $line "*) echo "没有（已知）：$line" ;;
    *) echo "未生效：$line"; missing=1 ;;
  esac
done < <(cat $frags)
[ $missing = 0 ] || { echo "以上选项被 olddefconfig 丢掉了：依赖不满足，或者内核里没有。补上依赖，或者写进 KNOWN_OFF 并说明原因" >&2; exit 1; }
# fs-verity 的内置签名（补丁 0126）会带上内核的证书列表，它要在这台电脑上编一个小程序（certs/extract-cert），用 OpenSSL。
# 缺了的话编到一半才停，报的是 openssl/bio.h 找不到，看不出要装什么。照内核的办法找：同一个编译器，先问 pkg-config
if grep -qx CONFIG_SYSTEM_TRUSTED_KEYRING=y "$B/.config"; then
  hostcc=clang; [ "$llvm" = 1 ] || hostcc="${llvm}clang"
  # shellcheck disable=SC2046
  printf '#include <openssl/bio.h>\nint main(void) { return !BIO_new(BIO_s_mem()); }\n' |
    "$hostcc" $(pkg-config --cflags libcrypto 2>/dev/null || true) -x c - -o /dev/null \
      $(pkg-config --libs libcrypto 2>/dev/null || echo -lcrypto) 2>/dev/null ||
    { echo "这台电脑缺 OpenSSL 的头文件或库，内核编不了：Debian、Ubuntu 装 libssl-dev" >&2; exit 1; }
fi

kmake -j"$(nproc)"
"$strip" -o "$OUT/linux-android-$flavor$sfx" "$B/linux"
ls -l "$OUT/linux-android-$flavor$sfx"
# LKM：各家 KernelSU 的 kernelsu.ko（树外模块，见 ksu/family.sh）→ ../.work/ksu-<flavor>/kernelsu-<家族>.ko
if [ "${KSU:-1}" = lkm ]; then
  KSUD="ksu-$flavor"; [ "${VMAP_STACK:-1}" = 0 ] && KSUD="$KSUD-novmap"   # -novmap 的模块是按 -novmap 内核的配置编的，不能放进默认目录
  mkdir -p "$OUT/$KSUD"
  # Nova 的 preinit（init 第二阶段之前跑模块的 preinit 动作）要编一个客户机用户态小程序，
  # 它按 $B/usr/include 的内核头文件编；UML 不能 headers_install，客户机是 arm64，就按 arm64 导出同一份源码的头文件
  if [ ! -f "$B/usr/include/linux/unistd.h" ]; then
    make -C "$SRC" O="$B-uapi" ARCH=arm64 LLVM="$llvm" headers -s   # headers_install 要 rsync，这里自己拷
    mkdir -p "$B/usr"
    rm -rf "$B/usr/include"
    cp -r "$B-uapi/usr/include" "$B/usr/include"
    find "$B/usr/include" -name '.*' -type f -delete
  fi
  for fam in ${KSU_FAMILIES:-official nova}; do
    "$HERE/ksu/family.sh" "$fam" "$SRC" "$B" "${UML_WORK:-$UML/.work}" "$OUT/$KSUD/kernelsu-$fam.ko" \
      ARCH=um SUBARCH=arm64 LLVM="$llvm" CLANG_TARGET_FLAGS_arm64="$triple" "$STUB" "${VER[@]}" -j"$(nproc)"
    "$strip" --strip-debug "$OUT/$KSUD/kernelsu-$fam.ko"
  done
  ls -l "$OUT/$KSUD"
  # 静态检查（补丁 0073）：每个 kernelsu-*.ko 的每条重定位，在内核给模块的地址上放得下（不启动任何东西）；
  # 放不下就是手机上的 "overflow in relocation type 275"，宁可编译时就失败
  if [ "$flavor" = bionic ]; then
    # 检查器默认看 android-bionic-lkm（默认内核）的 System.map；-novmap 等别的构建目录要明说，不然这次 PASS 查的是另一个内核
    chk=(--layout both --ko "$(ls "$OUT/$KSUD"/kernelsu-*.ko | tr '\n' ' ')" --kpm "")
    [ "$B" != "${UML_WORK:-$UML/.work}/android-bionic-lkm" ] && chk+=(--map "$B/System.map" --image "$B/linux")
    "$HERE/check-module-reloc.sh" "${chk[@]}"
  fi
fi
