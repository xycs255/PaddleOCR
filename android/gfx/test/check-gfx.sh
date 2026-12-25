#!/bin/bash
# android/gfx 的云端测试（不启动虚拟机）：
#   check-gfx.sh proto   只测缓冲服务的协议和相机画面的转换（几秒，只要 g++ 和 zlib）
#   check-gfx.sh         再编云端版渲染器，用假的 AHardwareBuffer 把 AhbColorBuffer 整条路走一遍
#                        （要 libegl1 libgles2 libegl-mesa0；第一次编约 20 分钟），再问一遍显示模式表
#   check-gfx.sh modes   只问显示模式表（刷新率）和传感器、定位、相机的服务
# 证明不了的：真 Adreno 上 AHB 的布局、缓存一致性、dma-buf 能不能被客户机的驱动导入，只有手机能看。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
W="$HERE/../../.work/gfx"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT

g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all "$HERE/cam_test.cpp" \
  "$HERE/../camframe.cpp" -o "$T/cam"
echo "== 相机画面的转换"
"$T/cam"
if [ "${1:-}" != modes ]; then
for san in address,undefined thread; do
  g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=$san "$HERE/vmbuf_server_test.cpp" "$HERE/../vmbuf_server.cpp" \
    -lz -lpthread -o "$T/proto"
  echo "== 协议（$san）"
  "$T/proto"
done
fi
[ "${1:-}" = proto ] && exit 0

"$HERE/../build.sh" host > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
ninja -C "$W/build-host" ahb_gl_test fake_ahb > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
ninja -C "$W/build-host" modes_test dev_test > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
for m in old new; do
  echo "== 显示模式表（$m）"
  EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 timeout 120 "$W/build-host/modes_test" $m > "$T/modes.out" 2> "$T/modes.err" \
    || { grep '^失败' "$T/modes.err" || tail -30 "$T/modes.err"; exit 1; }
  tail -1 "$T/modes.err"
done
echo "== 传感器、定位、相机"
EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 timeout 120 "$W/build-host/dev_test" > "$T/dev.out" 2> "$T/dev.err" \
  || { grep '^失败' "$T/dev.err" || tail -30 "$T/dev.err"; exit 1; }
tail -1 "$T/dev.err"
[ "${1:-}" = modes ] && exit 0
# 同一个假库顶替三个名字，其余函数落到它依赖的真 Mesa 上
mkdir "$T/lib"
for n in libEGL.so libGLESv2.so libnativewindow.so; do ln -s "$W/build-host/libfake_ahb.so" "$T/lib/$n"; done

run() {  # 名字 模式 FAKE_AHB_FAIL
  local rc=0
  FAKE_AHB_FAIL="$3" EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 LD_LIBRARY_PATH="$T/lib" \
    timeout 300 "$W/build-host/ahb_gl_test" "$2" > "$T/$1.out" 2> "$T/$1.err" || rc=$?
  grep -E '^失败|^ahb_gl_test' "$T/$1.err" || true
  [ $rc = 0 ] || { echo "$1：退出码 $rc"; tail -30 "$T/$1.err"; exit 1; }
  grep '^画面' "$T/$1.out" > "$T/$1.pic"
}
echo "== 特性关"; run off off ""
echo "== 特性开"; run on on ""
echo "== 只有大的分配不出来"; run big on big
for f in alloc client image target gl2cpu cpu2gl; do echo "== 退回：$f"; run "fb-$f" fallback "$f"; done
# 画面必须和特性关时逐字节一样
for f in "$T"/*.pic; do cmp "$T/off.pic" "$f"; done
echo "全部通过：9 种情形的画面一致（$(wc -l < "$T/off.pic") 项）"
