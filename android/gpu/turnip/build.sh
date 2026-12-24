#!/bin/bash
# 编 GPU 直通用的 Vulkan 驱动（Mesa Turnip，内核接口只要 kgsl）和测试程序。设计见 ../../docs/gpu-turnip.md §5、§6。
#   build.sh           → ../../.work/turnip/libvulkan_vm.so、../../.work/turnip/gpu-hello
#   build.sh hello     只编 gpu-hello
#   build.sh source    只准备好打了补丁的源码（check.sh 用）
# 要：NDK、python3、ninja、glslang（编驱动自带的着色器）、bison、flex；meson 和它要的 Python 包没有就装进 .work 里的虚拟环境。
# 环境变量：
#   NDK=<ndk 根目录>
#   MESA_TARBALL=<已经下载好的源码包>   不再下载（照样核对校验和）
#   JOBS=<并行数>                        默认 = 核数
# Mesa 源码不进仓库：下载原始包、核对 SHA-256、打 patches/ 里的补丁。补丁和选项没变就接着上次的编。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
W="$(mkdir -p "$HERE/../../.work/turnip" && cd "$HERE/../../.work/turnip" && pwd)"
VER=26.2.8
URL="https://archive.ubuntu.com/ubuntu/pool/main/m/mesa/mesa_$VER.orig.tar.xz"
SHA=58878dbad3a4bf7ec29639f5db8e2905631a52169729282a2f2614adf3cecbcf
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
JOBS="${JOBS:-$(nproc)}"
SRC="$W/mesa-$VER"
B="$W/build"
mode="${1:-all}"
die() { echo "build.sh: $*" >&2; exit 1; }
case "$mode" in all|hello|source) ;; *) die "用法：$0 [hello|source]" ;; esac

hello() {
  [ -x "$NB/aarch64-linux-android30-clang" ] || die "没有 NDK：$NDK"
  # 动态程序：要 dlopen 驱动。16 KB 对齐，两种页大小的手机都能跑
  "$NB/aarch64-linux-android30-clang" -std=gnu11 -O2 -Wall -Wextra -Werror -s -Wl,-z,max-page-size=16384 \
    -o "$W/gpu-hello" "$HERE/../gpu-hello/gpu-hello.c" -ldl
  ls -l "$W/gpu-hello"
}

fetch_source() {
  local tar="${MESA_TARBALL:-$W/mesa_$VER.orig.tar.xz}" stamp want
  stamp="$SHA $(cat "$HERE"/patches/*.patch | sha256sum | cut -d' ' -f1)"
  [ "$(cat "$SRC/.vm-stamp" 2>/dev/null)" = "$stamp" ] && return 0
  if [ -z "${MESA_TARBALL:-}" ] && [ ! -f "$tar" ]; then
    curl -fL --retry 3 -o "$tar.part" "$URL"
    mv "$tar.part" "$tar"
  fi
  want="$(sha256sum "$tar" | cut -d' ' -f1)"
  [ "$want" = "$SHA" ] || die "$tar 的校验和不对：$want"
  rm -rf "$SRC" "$W/unpack" "$B"
  mkdir -p "$W/unpack"
  tar -xJf "$tar" -C "$W/unpack" --no-same-owner
  mv "$W/unpack/mesa-$VER" "$SRC"
  rmdir "$W/unpack"
  local p
  for p in "$HERE"/patches/*.patch; do
    patch -d "$SRC" -p1 --fuzz=0 --no-backup-if-mismatch -s < "$p" || die "补丁打不上：$p"
  done
  echo "$stamp" > "$SRC/.vm-stamp"
}

tools() {
  local t
  for t in python3 ninja glslang bison flex; do
    command -v "$t" >/dev/null || { [ "$t" = glslang ] && command -v glslangValidator >/dev/null; } || die "缺 $t"
  done
  if ! command -v meson >/dev/null || ! python3 -c 'import mako, yaml, packaging' 2>/dev/null; then
    [ -x "$W/venv/bin/meson" ] || { python3 -m venv "$W/venv" && "$W/venv/bin/pip" install -q meson mako pyyaml packaging; }
    export PATH="$W/venv/bin:$PATH"
  fi
}

driver() {
  [ -x "$NB/aarch64-linux-android34-clang" ] || die "没有 NDK：$NDK"
  # libc++ 和 zlib 都静态链进去：客户机里应用的链接器命名空间看不到 vendor 的 libz，安卓系统里也没有 libc++_shared.so
  cat > "$W/cross.ini.new" <<INI
[binaries]
c = '$NB/aarch64-linux-android34-clang'
cpp = '$NB/aarch64-linux-android34-clang++'
ar = '$NB/llvm-ar'
strip = '$NB/llvm-strip'
pkg-config = '/bin/false'
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
[built-in options]
c_link_args = ['-l:libz.a', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['-static-libstdc++', '-l:libz.a', '-Wl,-z,max-page-size=16384']
INI
  # b_ndebug：上游的 assert 在发行版里都是关的；开着的话一个不碍事的断言就会带走 SurfaceFlinger。
  # android-stub：libnativewindow、libsync 等只在链接时用桩，运行时用系统的
  local opts=(-Dbuildtype=release -Db_ndebug=true -Dplatforms=android -Dplatform-sdk-version=34 -Dandroid-stub=true
    -Degl=disabled -Dgles1=disabled -Dgles2=disabled -Dopengl=false -Dglx=disabled -Dgbm=disabled -Dllvm=disabled
    -Dgallium-drivers= -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl -Dvulkan-beta=true -Dzstd=disabled
    -Dvideo-codecs= -Dbuild-tests=false --wrap-mode=nodownload)
  if [ ! -f "$B/build.ninja" ] || ! cmp -s "$W/cross.ini.new" "$W/cross.ini" || [ "$(cat "$B/.vm-opts" 2>/dev/null)" != "${opts[*]}" ]; then
    rm -rf "$B"
    mv "$W/cross.ini.new" "$W/cross.ini"
    meson setup "$B" "$SRC" "${opts[@]}" --cross-file="$W/cross.ini"
    echo "${opts[*]}" > "$B/.vm-opts"
  fi
  rm -f "$W/cross.ini.new"
  local icd
  icd="$(ninja -C "$B" -t targets all | sed -n 's|^\(src/freedreno/vulkan/freedreno_icd\.[a-z0-9_]*\.json\):.*|\1|p' | head -1)"
  ninja -C "$B" -j"$JOBS" src/freedreno/vulkan/libvulkan_vm.so ${icd:+"$icd"}
  # 走一遍 install：编译目录里那份带着指向桩库的 RUNPATH，install 会去掉
  rm -rf "$W/inst"
  DESTDIR="$W/inst" meson install -C "$B" --no-rebuild --tags runtime --quiet
  "$NB/llvm-strip" -o "$W/libvulkan_vm.so.new" "$(find "$W/inst" -name libvulkan_vm.so)"
  rm -rf "$W/inst"
  verify "$W/libvulkan_vm.so.new"
  mv "$W/libvulkan_vm.so.new" "$W/libvulkan_vm.so"
  ls -l "$W/libvulkan_vm.so"
}

# 装进手机才发现加载不了太晚了：依赖、名字、导出、对齐都在这里拦
verify() {
  local d n bad
  d="$("$NB/llvm-readelf" -dW "$1")"
  # vendor 命名空间（sphal）和应用命名空间都看得到的：LLNDK
  bad="$(sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' <<<"$d" | grep -vxE 'lib(log|nativewindow|sync|m|dl|c)\.so' || true)"
  [ -z "$bad" ] || die "多了依赖：$bad"
  grep -q 'soname: \[libvulkan_vm.so\]' <<<"$d" || die "SONAME 不对"
  ! grep -qE '\((RUNPATH|RPATH|TEXTREL)\)' <<<"$d" || die "还有 RUNPATH 或 TEXTREL"
  n="$("$NB/llvm-readelf" --dyn-syms -W "$1" | awk '$7 != "UND" && $5 == "GLOBAL" && $6 != "HIDDEN" { print $8 }' | tr '\n' ' ')"
  [ "$n" = "HMI " ] || die "导出的符号应该只有 HMI：$n"
  bad="$("$NB/llvm-readelf" --dyn-syms -W "$1" | awk '$7 == "UND" && $5 != "WEAK" && $8 ~ /^_Z/ { print $8 }')"
  [ -z "$bad" ] || die "没解决的 C++ 符号：$bad"
  bad="$("$NB/llvm-readelf" -lW "$1" | awk '$1 == "LOAD" && $NF != "0x4000"')"
  [ -z "$bad" ] || die "LOAD 段没按 16 KB 对齐：$bad"
}

[ "$mode" = hello ] && { hello; exit; }
fetch_source
[ "$mode" = source ] && { echo "$SRC"; exit; }
tools
driver
hello
