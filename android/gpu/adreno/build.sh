#!/bin/bash
# 编「手机自带驱动」那条路在客户机里要的小库（我们自己写的，不含任何厂商文件）。设计见 ../../docs/gpu-adreno.md 第 4 节。
#   build.sh [输出目录]     默认 ../../.work/adreno
# 要：NDK。环境变量 NDK=<ndk 根目录>
# 出来的八个：vulkan.ranchu.so（包装驱动）、mapper.qti.so、libvmqcxx.so、五个空壳。App 打包进 assets/adreno.cpio，只在选了这一种时才放进 ramdisk。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:-$HERE/../../.work/adreno}"
mkdir -p "$OUT" && OUT="$(cd "$OUT" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
die() { echo "adreno/build.sh: $*" >&2; exit 1; }
[ -x "$NB/aarch64-linux-android34-clang" ] || die "没有 NDK：$NDK"
CC=("$NB/aarch64-linux-android34-clang" -std=gnu11 -O2 -fPIC -fvisibility=hidden -Wall -Wextra -Werror)
LD=(-shared -s -Wl,-z,max-page-size=16384 -Wl,-z,defs)
rm -f "$OUT"/*.so

"${CC[@]}" "${LD[@]}" -Wl,-soname,vulkan.ranchu.so -o "$OUT/vulkan.ranchu.so" "$HERE/hal.c" -ldl -llog
"${CC[@]}" "${LD[@]}" -Wl,-soname,mapper.qti.so -o "$OUT/mapper.qti.so" "$HERE/mapper.c"
i=0
for n in libmapperutils vendor.qti.hardware.display.mapperextensions@1.1 vendor.qti.hardware.display.mapper@{2.0,3.0,4.0}; do
  "${CC[@]}" -DSTUB=$i "${LD[@]}" -Wl,-soname,"$n.so" -o "$OUT/$n.so" "$HERE/stub.c"
  i=$((i + 1))
done

# -std=c++17：20 起 basic_stringbuf::str() 换了名字。链接时用一个空的 libc++.so 占位，缺的符号运行时由客户机那份给：
# 所以这里不能用 -z defs，改在 check.sh 里核对要的都是旧 libc++ 有的
t="$(mktemp -d)" && trap 'rm -rf "$t"' EXIT
"${CC[@]}" -shared -Wl,-soname,libc++.so -o "$t/libc++.so" -x c /dev/null
"$NB/aarch64-linux-android34-clang++" -std=c++17 -O2 -fPIC -frtti -fvisibility=hidden -Wall -Wextra -Werror \
  -shared -s -nostdlib++ -Wl,-z,max-page-size=16384 -Wl,-z,global -Wl,-soname,libvmqcxx.so -Wl,--version-script="$HERE/cxx.map" \
  -o "$OUT/libvmqcxx.so" "$HERE/cxx.cpp" -Wl,--no-as-needed "$t/libc++.so"

# 装进手机才发现加载不了太晚了：导出、依赖、对齐都在这里拦
names() { "$NB/llvm-nm" -D --defined-only "$1" | awk '{ print $NF }' | sort | tr '\n' ' '; }
[ "$(names "$OUT/vulkan.ranchu.so")" = "HMI " ] || die "包装驱动导出的应该只有 HMI"
[ "$(names "$OUT/mapper.qti.so")" = "AIMapper_loadIMapper ANDROID_HAL_MAPPER_VERSION vmshim_end vmshim_info vmshim_test_free vmshim_test_new " ] || die "mapper.qti.so 的导出不对"
for f in "$OUT"/*.so; do
  d="$("$NB/llvm-readelf" -dW "$f")"
  grep -qF "soname: [${f##*/}]" <<<"$d" || die "${f##*/} 的 SONAME 不对"
  bad="$(sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' <<<"$d" | grep -vxE 'lib(log|m|dl|c|c\+\+)\.so' || true)"
  [ -z "$bad" ] || die "${f##*/} 多了依赖：$bad"
  [ -z "$("$NB/llvm-readelf" -lW "$f" | awk '$1 == "LOAD" && $NF != "0x4000"')" ] || die "${f##*/} 没按 16 KB 对齐"
done
"$NB/llvm-readelf" -dW "$OUT/libvmqcxx.so" | grep -q 'FLAGS_1.*GLOBAL' || die "libvmqcxx.so 没带 DF_1_GLOBAL"
ls -l "$OUT"/*.so
