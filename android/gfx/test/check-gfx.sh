#!/bin/bash
# android/gfx 的云端测试（不启动虚拟机）：
#   check-gfx.sh proto   只测缓冲服务的协议、相机画面的转换、虚拟基带的应答和触摸计时（几秒，只要 g++ 和 zlib）
#   check-gfx.sh         再编云端版渲染器，用假的 AHardwareBuffer 把 AhbColorBuffer 整条路走一遍
#                        （要 libegl1 libgles2 libegl-mesa0；第一次编约 20 分钟），再问一遍显示模式表
#   check-gfx.sh present 跑到送显为止：老路、合成和送显一次做完、直接送手机的合成器，眼前的画面要一样（要 Xvfb、libx11-dev）
#   check-gfx.sh modes   只问显示模式表（刷新率）和传感器、定位、相机、虚拟基带的服务，再看相机的画面、客户机的 CPU 画的缓冲能不能显示出来，
#                        手机建不出图形上下文时客户机看到什么，着色器记的账对不对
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
echo "== 触摸到送显的计时"
for san in address,undefined thread; do
  g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=$san "$HERE/tap_probe_test.cpp" -lpthread -o "$T/tap"
  "$T/tap"
done
for m in 's/if (t \&\& now > t) came_/if (t \&\& now > t \&\& t0_.compare_exchange_strong(t, 0)) done_.store(now - t); if (t) came_/' \
         's/t \&\& came_.load() == t \&\&/t \&\&/' 's/now - last < quietNs/false/' 's/        last_.store(now, .*//' 's/t \&\& now > t) came_/t) came_/'; do
  sed "$m" "$HERE/../tap_probe.h" > "$T/tap_bad.h"  # 指令一到就停、重画也算、不管静没静、不记上次、同一时刻也算
  ! cmp -s "$T/tap_bad.h" "$HERE/../tap_probe.h" || { echo "失败 没改成：$m"; exit 1; }
  g++ -std=c++20 -O1 -Wno-unused -DTAP_H="\"$T/tap_bad.h\"" "$HERE/tap_probe_test.cpp" -lpthread -o "$T/tap"
  { ! "$T/tap"; } > /dev/null 2>&1 || { echo "失败 改坏了没看出来：$m"; exit 1; }
done
echo "  5 种改坏的都看得出来"
g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all "$HERE/modem_test.cpp" \
  "$HERE/../modem_at.cpp" -o "$T/modem"
echo "== 虚拟基带的应答"
"$T/modem"
if [ "${1:-}" != modes ]; then
for san in address,undefined thread; do
  g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=$san "$HERE/vmbuf_server_test.cpp" "$HERE/../vmbuf_server.cpp" \
    -lz -lpthread -o "$T/proto"
  echo "== 协议（$san）"
  "$T/proto"
done
fi
if [ "${1:-}" != modes ]; then
echo "== 跟着手机的 vsync：相位"
vp() { g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all -DPACE_H="\"$1\"" "$HERE/vsyncpace_test.cpp" -o "$T/vp"; }
vp "$HERE/../vsyncpace.h"; "$T/vp"
# 故意改坏一处，测试必须看得出来
broken() {
  sed "$1" "$HERE/../vsyncpace.h" > "$T/bad.h"
  ! cmp -s "$T/bad.h" "$HERE/../vsyncpace.h" || { echo "失败 没改成：$1"; exit 1; }
  vp "$T/bad.h"
  ! "$T/vp" > /dev/null 2>&1 || { echo "失败 改坏了没看出来：$1"; exit 1; }
}
broken 's/mPhase = wrap(mPhase + step/mPhase = wrap(mPhase - step/'   # 往反方向挪
broken 's/off.size() \/ 10/off.size() \/ 2/g'                         # 只看平均，不看慢的
broken 's/wrap(late - mTarget, mPeriod)/wrap(mean, mPeriod)/'         # 贴着期限
broken 's/kStep = 200000/kStep = 2000000/'                            # 挪得太猛
broken 's/< 0.3 \* mPosts.size()/< 0/'                                # 没有规律也挪
broken 's/mPosts.size() < 20/mPosts.empty()/'                         # 几帧也算
broken 's/            mPhase = 0;/            ;/'                     # 换了刷新率不重来
broken 's/abs(mFar) >= 3/false/'                                      # 差得远也慢慢挪
broken 's/std::max(mFar, 0) + 1/abs(mFar) + 1/; s/std::min(mFar, 0) - 1/abs(mFar) + 1/'  # 忽左忽右也跳
broken 's/<= kFar ? 0/<= kFar ? mFar/'                                # 不连着也跳
broken '/void restart/,/}/s/mPeriod = 0;//'                           # 又连上一台不重来
echo "  11 种改坏的都看得出来"
echo "== 滑动时逐帧记录：每一段慢了怪得对不对"
sl() { g++ -std=c++20 -g -O1 -Wall -Wextra -Werror ${2:+-fsanitize=$2} -DSLIDE_H="\"$1\"" "$HERE/slidelog_test.cpp" -lpthread -o "$T/sl"; }
for san in address,undefined thread; do sl "$HERE/../slidelog.h" $san; "$T/sl"; done
sbroken() {
  sed "$1" "$HERE/../slidelog.h" > "$T/bad.h"
  ! cmp -s "$T/bad.h" "$HERE/../slidelog.h" || { echo "失败 没改成：$1"; exit 1; }
  sl "$T/bad.h"
  ! "$T/sl" > /dev/null 2>&1 || { echo "失败 改坏了没看出来：$1"; exit 1; }
}
sbroken 's/<= due - L + slack/<= due + slack/'                              # 差一点赶上的也赖手机
sbroken 's/? kCompose : kApp/? kApp : kCompose/'                            # 应用和合成怪反了
sbroken 's/|| f.hash != hash/|| f.hash != hash || true/'                    # 没变的画面也当新的一帧
sbroken 's/if (b.sameBefore) why = kApp;/if (false) why = kApp;/'           # 应用没画出来，不敢说
sbroken 's/quiet, to - from) >= still/quiet, to - from) < 0/'               # 手指停着也算卡
sbroken 's/gap >= 250 \* kMs/gap >= 100 * kMs/'                             # 卡 150 毫秒当成滑完了
sbroken 's/< kMs) dropAt/< 0) dropAt/'                                      # 被盖掉的一帧当上了屏
sbroken 's/while (!v.empty() \&\& !v.back().f.state) v.pop_back();/{}/'     # 手机还没说的当成不知道
sbroken 's/std::max<int64_t>(2 \* kMs, P \* 3 \/ 20)/0/'                    # 没人迟到也硬找一个
sbroken 's/max_element(over, over + 5)/max_element(over, over + 4)/'        # 不看 GPU
sbroken 's/mUntil = at + kAfter/mUntil = at/'                               # 松手就不记了
sbroken 's/if (mSlide \&\& slide().end > at) slide().end = at;/{}/'         # 两次滑动混在一起
echo "  12 种改坏的都看得出来"
fi
[ "${1:-}" = proto ] && exit 0

"$HERE/../build.sh" host > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
ninja -C "$W/build-host" ahb_gl_test fake_ahb > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
ninja -C "$W/build-host" modes_test dev_test fake_ahb cam_gl_test cam_gl_test_asan cam_gl_test_tsan \
  fetch_gl_test fetch_gl_test_asan fetch_gl_test_tsan ctx_gl_test ctx_gl_test_asan fake_egl shader_gl_test shader_gl_test_asan > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
for m in old new; do
  echo "== 显示模式表（$m）"
  EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 timeout 120 "$W/build-host/modes_test" $m > "$T/modes.out" 2> "$T/modes.err" \
    || { grep '^失败' "$T/modes.err" || tail -30 "$T/modes.err"; exit 1; }
  tail -1 "$T/modes.err"
done
echo "== 传感器、定位、相机、虚拟基带"
EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 timeout 120 "$W/build-host/dev_test" > "$T/dev.out" 2> "$T/dev.err" \
  || { grep '^失败' "$T/dev.err" || tail -30 "$T/dev.err"; exit 1; }
tail -1 "$T/dev.err"
# 同一个假库顶替四个名字，其余函数落到它依赖的真 Mesa 上
mkdir "$T/lib"
for n in libEGL.so libGLESv2.so libnativewindow.so libandroid.so; do ln -s "$W/build-host/libfake_ahb.so" "$T/lib/$n"; done
gcc -shared -fPIC -O1 -Wall -Wextra -Werror "$HERE/fake_cores.c" -o "$T/fake_cores.so" -ldl
present() {  # 名字 模式 [环境变量=值 …]。present_gl_test：画面经过真的 X 窗口、假的手机合成器，看用户眼前是什么
  local n=$1 m=$2 rc=0
  shift 2
  env DISPLAY=:$XN LIBGL_ALWAYS_SOFTWARE=1 vblank_mode=0 LP_NUM_THREADS=1 LD_LIBRARY_PATH="$T/lib" "$@" \
    timeout 120 "$W/build-host/present_gl_test" "$m" > "$T/$n.out" 2> "$T/$n.err" || rc=$?
  grep -a -E '^失败|^present_gl_test' "$T/$n.err" || true
  [ $rc = 0 ] || { echo "$n：退出码 $rc"; tail -30 "$T/$n.err"; exit 1; }
  grep -a '^画面' "$T/$n.out" > "$T/$n.shown"
  # 每一步眼前的画面都要和老路（先合成、再送显、画到窗口上）一样
  [ $n = old ] || cmp "$T/old.shown" "$T/$n.shown"
}
if command -v Xvfb > /dev/null && ninja -C "$W/build-host" present_gl_test > "$T/build.log" 2>&1; then
  XN=$((100 + $$ % 800))
  Xvfb :$XN -screen 0 640x640x24 > /dev/null 2>&1 & XPID=$!
  trap 'kill $XPID; rm -rf "$T"' EXIT
  sleep 1
  echo "== 送显：老路"; present old off VMGFX_ONE_GO=0
  echo "== 送显：手机肯说每一帧什么时候上屏"; present times off FAKE_FRAME_TIMES=1
  echo "== 送显：滑动时不记"; present quiet off FAKE_FRAME_TIMES=1 SLIDE_OFF=1
  echo "== 送显：合成和送显一次做完"; present onego off
  echo "== 送显：直接送手机的合成器"; present direct on
  echo "== 送显：直接送，再和一次做完分开"; present direct2 fail VMGFX_ONE_GO=0
  for f in FAKE_SC_FAIL=layer FAKE_SC_FAIL=transaction "FAKE_SC_FAIL=hold HOLD=1 LATE=1" FAKE_AHB_FAIL=display FAKE_AHB_FAIL=nofence \
           FAKE_AHB_FAIL=dup FAKE_AHB_FAIL=image; do
    echo "== 送显：退回 $f"; present "p-$(echo "$f" | tr -c 'A-Za-z\n' _)" fail $f
  done
  mkdir "$T/noandroid"
  for n in libEGL.so libGLESv2.so libnativewindow.so; do ln -s "$W/build-host/libfake_ahb.so" "$T/noandroid/$n"; done
  mkdir "$T/full"
  ninja -C "$W/build-host" fake_egl > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
  ln -s "$W/build-host/libfake_egl.so" "$T/full/libEGL.so"
  echo "== 送显：窗口接上时图形上下文用完了"
  env DISPLAY=:$XN LIBGL_ALWAYS_SOFTWARE=1 vblank_mode=0 LP_NUM_THREADS=1 LD_LIBRARY_PATH="$T/full" timeout 120 "$W/build-host/present_gl_test" full \
    > "$T/full.out" 2> "$T/full.err" || { grep -a '^失败' "$T/full.err" || tail -30 "$T/full.err"; exit 1; }
  grep -a '^present_gl_test' "$T/full.err"
  echo "== 送显：安卓 10 以前（没有 ASurfaceControl）"; present noapi fail LD_LIBRARY_PATH="$T/noandroid"
  [ "${1:-}" = present ] && exit 0
else
  grep -q "unknown target" "$T/build.log" || ! command -v Xvfb > /dev/null || { tail -40 "$T/build.log"; exit 1; }
  echo "== 送显：跳过（要 Xvfb 和 libx11-dev）"
fi
cam() {  # 程序 模式 库目录 核数（空 = 不改）。cam_gl_test：相机的画面显示出来；fetch_gl_test：客户机的 CPU 画的缓冲显示出来
  echo "== $1 $2${4:+，当有 $4 个核}"
  # 驱动和显示库在进程退出时不还内存，查漏的关掉
  ASAN_OPTIONS=detect_leaks=0 EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 LD_LIBRARY_PATH="$3" \
    timeout 600 env ${4:+FAKE_CORES=$4 LD_PRELOAD="$T/fake_cores.so"} "$W/build-host/$1" "$2" \
    > "$T/camgl.out" 2> "$T/camgl.err" || { grep -E '^失败|最多差|ERROR: |runtime error|^WARNING: Thr' "$T/camgl.err" || tail -30 "$T/camgl.err"; exit 1; }
  grep '^1080p' "$T/camgl.err" || true
  grep -E '^(cam|fetch|ctx|shader)_gl_test|，上限|^着色器' "$T/camgl.err"
}
for t in cam_gl_test fetch_gl_test; do
  for cores in 4 8; do  # 不到 5 个核时 gfxstream 一次只跑一个渲染线程
    cam $t old "" $cores
    cam $t ahb "$T/lib" $cores
    cam ${t}_tsan old "" $cores
  done
  cam ${t}_asan old "" ""
done
# 手机建不出图形上下文、切不过去、用完：off = 和原来一样（应用查到 0），on = 不再是 0；v168 = 只重试，手机只给 32 个时会建不出来，on = 请后台的让出来
mkdir "$T/egl"
ln -s "$W/build-host/libfake_egl.so" "$T/egl/libEGL.so"
for m in off v168 on; do cam ctx_gl_test $m "$T/egl" ""; done
cam ctx_gl_test_asan on "$T/egl" ""
cam ctx_gl_test on "$T/egl" 4
# 着色器记账：数对不对、读不回来时重编的画面对不对；truth = 打开 GlProgramBinaryLinkStatus
for m in off truth; do cam shader_gl_test $m "" ""; done
cam shader_gl_test_asan off "" ""
[ "${1:-}" = modes ] && exit 0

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
