#!/bin/bash
# android/gfx 的云端测试（不启动虚拟机）：
#   check-gfx.sh proto   只测缓冲服务的协议、相机画面的转换、虚拟基带的应答、触摸计时和视频硬件解码的账（几分钟，只要 g++ 和 zlib）
#   check-gfx.sh         再编云端版渲染器，用假的 AHardwareBuffer 把 AhbColorBuffer 整条路走一遍
#                        （要 libegl1 libgles2 libegl-mesa0；第一次编约 20 分钟），再问一遍显示模式表
#   check-gfx.sh present 跑到送显为止：老路、合成和送显一次做完、直接送手机的合成器，眼前的画面要一样（要 Xvfb、libx11-dev）
#   check-gfx.sh modes   只问显示模式表（刷新率）和传感器、定位、相机、虚拟基带的服务，再看相机的画面、客户机的 CPU 画的缓冲能不能显示出来，
#                        手机建不出图形上下文时客户机看到什么，着色器记的账对不对
# 证明不了的：手机的解码器怎么出图、多快，YUV 的颜色（手机驱动做的）；真 Adreno 上 AHB 的布局、缓存一致性、dma-buf 能不能被客户机的驱动导入，只有手机能看。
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
broken 's/wrap(late - mTarget, mPeriod)/wrap(late, mPeriod)/'         # 贴着期限
broken 's/kStep = 200000/kStep = 2000000/'                            # 挪得太猛
broken 's/tenth(v, 0.3, &late)/tenth(v, 0, \&late)/'                        # 没有规律也挪
broken 's/mPosts.size() < 20/mPosts.empty()/'                         # 几帧也算
broken 's/mPhase = found.phase, //'                                  # 换了刷新率不重来
broken 's/abs(mFar) >= 3/false/'                                      # 差得远也慢慢挪
broken 's/std::max(mFar, 0) + 1/abs(mFar) + 1/; s/std::min(mFar, 0) - 1/abs(mFar) + 1/'  # 忽左忽右也跳
broken 's/<= kFar ? 0/<= kFar ? mFar/'                                # 不连着也跳
broken '/void restart/,/}/s/mPeriod = mHanded = mBias = 0;//'         # 又连上一台不重来
broken 's/void handed(int64_t now) { mHanded = now; }/void handed(int64_t now) { posted(now); }/'  # 没画完就按交出去的时刻算
broken 's/posted(std::max(at, handed))/posted(at)/'                   # 画完了还没交也算赶上了
broken 's/handed \&\& std::max(at, handed) > mDeadline - 2000000000/handed/'  # 停了很久以后才知道的也算
broken 's/if (mSettled) mPhase = wrap(mPhase + mTarget - mAim, mPeriod);//'  # 现场改了余量，要慢慢挪过去
broken 's/mPhase + mTarget - mAim/mPhase + mAim - mTarget/'           # 现场改了余量，往反方向跳
broken 's/mKept.insert(.*//'                                           # 换走的相位不存
broken 's/if (near(period, it->period))/if (near(-period, it->period))/'             # 存了不取
broken 's/mSettled = found.settled/mSettled = 0/'                     # 取了相位，调稳的次数没带回来
broken 's/if (!mPeriod || !mSettled) return;/if (!mPeriod) return;/; s/found.settled ? kKnown/found.period ? kKnown/'  # 没量过的也存
broken 's/kKept = 4/kKept = 3/'                                       # 少留一种
broken 's/mKept.pop_back()/mKept.erase(mKept.begin())/'               # 满了去掉的是最新的
broken '/void restart/,/}/s/mKept.clear();//'                         # 又连上一台不清表
broken 's/, mTarget = found.target;/;/'                               # 走开时改过余量，回来不补上差
broken 's/< kEvery/< 0/'                                              # 按下时多问的那几次也各挪一步
broken 's/if (!early || mTarget != mAim) mPosts/mPosts/'              # 多问一次就把攒的帧扔了
broken 's/(mFixed ? 0 : mBias)/0/'                                    # 手机真正收帧的时刻不用
broken 's/(mFixed ? 0 : mBias)/mBias/'                                # 指定了余量还看它
broken 's/std::clamp<int64_t>(best - mTarget, /std::clamp<int64_t>(best - best + kMost - mTarget, /'  # 有漏的就使劲往早了挪
broken 's/mPeriod = mHanded = mBias = 0;/mPeriod = mHanded = 0;/; s/mBias = found.bias;//'      # 换了刷新率、换了一台还用老的
broken 's/mRecent = std::move(found.recent);/mRecent.clear();/'           # 一降刷新率就把攒的扔了
echo "  31 种改坏的都看得出来"
echo "== 写明哪次刷新上屏：不卡住、不盖掉、不越攒越多"
g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all "$HERE/frameslot_test.cpp" -o "$T/fs" && "$T/fs"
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
sbroken 's/draw - buffer - card), part/draw), part/'                        # 等的也算成 CPU 在画
sbroken 's/mOpen \&\& !last().swap) (card/mOpen) (card/'                    # 交缓冲时等的也算进来
sbroken 's/std::min(o.f.card, draw - buffer)/o.f.card/'                     # 等的比整段还多就出负数
sbroken 's/r.miss2 += std::max(0, spare - hidden)/r.miss2 += spare/'         # 不知道的也算少了
sbroken 's/r.miss2 += std::max(0, spare - hidden)/r.miss2 += hidden ? 0 : spare/'  # 中间有不知道的就都不算
sbroken 's/std::max(0, hidden - spare)/hidden/'                             # 不知道的都当盖住了
sbroken 's/ready(b) - (ta + P - L)/ready(b) - (ta + P)/'                    # 不算手机要提前多久
sbroken 's/if (mPaceAt \&\& at - mPaceAt < kPaced) paced();//'               # 以前说过的 vsync 不算
sbroken 's/at - mPaceAt < kPaced/true/'                                     # 早就不说了也算跟着
sbroken 's/cb - first <= kUsual/cb - first <= kUsual * 1000/'               # 空档里交过帧的真卡也当停下了
sbroken 's/a.at + 1; i <= b.at/b.at; i <= b.at/'                            # 只看最后一次合成，中间的不看
sbroken 's/if (r.flushes \&\& cb > up/if (cb > up/'                          # 看不到应用交帧也敢说停下了
sbroken 's/ \&\& up - ca < still//'                                         # 手指还在动就没画面了，也当停下
sbroken 's/gap >= kRest \&\& //'                                            # 短的空档也算
sbroken 's/(cb > up \&\& gap >= 250/(cb > up \&\& gap >= 80/'              # 干脆不算漏：大数变小了
sbroken 's/mFlush.last = now, mFlush.n++;//'                                # 只记头一次交帧：给下一帧的那次被吃掉
sbroken 's/a.flushLast \&\& a.arrive - a.flushLast <= P)/false)/'           # 被吃掉的不算「有东西」
sbroken 's/a.arrive - a.flushLast <= P)/true)/'                             # 早过一拍的也算
sbroken 's/>= mlag + P \* 3 \/ 4/>= 0/'                                     # 应用自己晚了也赖合成
sbroken 's/if (!r.flushes) r.skip = -1;//'                                  # 看不到的写成 0 次
sbroken 's/(first \&\& cb - first <= kUsual)/(!first || cb - first <= kUsual)/'  # 空档里一帧没交、画面却变了，当成停下了
sbroken 's/(a.flushes >= 2 || b.arrive - a.arrive < kRest)/b.arrive - a.arrive < kRest/'  # 卡得越久越看不见
sbroken 's/a.flushes >= 2 ||/a.flushes >= 1 ||/'                            # 只交过一次的也敢说
echo "  35 种改坏的都看得出来"
echo "== 视频硬件解码：账、退回、乱写的输入（解码器和画图是假的）"
mt() { g++ -std=c++20 -g -O1 -Wall -Wextra -Werror ${2:+-fsanitize=$2 -fno-sanitize-recover=all} "$1/test/media_test.cpp" "$1/mediadec.cpp" -lpthread -o "$T/mt"; }
for san in address,undefined thread; do mt "$HERE/.." $san; "$T/mt" | grep -v '^好' || [ "${PIPESTATUS[0]}" = 0 ]; done
mkdir -p "$T/media/test" && cp "$HERE/media_test.cpp" "$T/media/test/" && cp "$HERE"/../media{dec.h,dec.cpp,parse.h} "$T/media/"
MT=0
mbroken() {  # 文件 看得出来的那一项 sed
  sed "$3" "$HERE/../$1" > "$T/media/$1"
  ! cmp -s "$T/media/$1" "$HERE/../$1" || { echo "失败 没改成：$3"; exit 1; }
  [ $1 = mediadec.cpp ] && [ -f "$T/mt.o" ] || g++ -std=c++20 -w -c "$T/media/test/media_test.cpp" -o "$T/mt.o"  # 只改了实现的不用重编测试
  g++ -std=c++20 -w "$T/mt.o" "$T/media/mediadec.cpp" -lpthread -o "$T/mt"
  ! timeout 60 "$T/mt" $2 > "$T/mt.out" 2>&1 || { echo "失败 改坏了没看出来：$3"; exit 1; }
  cp "$HERE/../$1" "$T/media/$1"
  MT=$((MT + 1))
}
mbroken mediadec.cpp dropped 's/if (o->pts < pts) gone.push_back/if (false) gone.push_back/'            # 手机丢的那张不补
mbroken mediadec.cpp slow 's/kAhead = 8/kAhead = 20/'                                                  # 欠太多，两头都停住
mbroken mediadec.cpp seek200 's/if (mVersion == kVersionGpu \&\& id <= 0)/if (false)/'                  # 跳进度当成放完
mbroken mediadec.cpp seek200 's/const bool same = mEngine/const bool same = false \&\& mEngine/'        # 跳一次进度重开一次解码器
mbroken mediadec.cpp warm 's/ms(t().warm)/ms(600000)/'                                                 # 不放了还占着解码器
mbroken mediadec.cpp reorder 's/^            mDrain = true;.*/            mDrain = false;/'             # 片尾剩下的不还
mbroken mediadec.cpp reorder 's/if (mEngine \&\& !mDead) mEngine->push(Engine::In::kEos, nullptr);//'   # 不告诉手机没有了
mbroken mediadec.cpp reclaimed 's/for (auto& p : mHist) mEngine->push.*//'                             # 收走以后不重新交
mbroken mediadec.cpp reclaimed 's/!built || again ||/!built ||/'                                       # 接着坏也不换软件的
mbroken mediadec.cpp dry 's/mHub->dry\[codec\] >= 2/false/'                                            # 硬件的不行，每段都再试
mbroken mediadec.cpp vp9Plain 's/^        mNewPacket = false;//'                                       # 一包给两次，客户机停不下来
mbroken mediadec.cpp vp9Plain 's/if (!mOwnShown) return no;//'                                         # 不显示的帧也给
mbroken mediadec.cpp vp9Plain 's/r.v\[4\] = mPriv/r.v[4] = mPriv - !pic/'                              # 替身用了别的号
mbroken mediadec.cpp vp9Lag 's/p->ts < mOwnTs \&\& gpu)/false)/'                                       # 硬件慢一拍就一直重复
mbroken mediadec.cpp vp9Resize 's/if (mResized) follow();//'                                           # 换大小闪一下
mbroken mediadec.cpp v100 's/if (i420Size(w, h) > c.room) return false;//'                             # 写到外面去
mbroken mediadec.cpp cpuPlain 's/if (mLast) toShaderYuv.*//'                                           # 高清偏色
mbroken mediadec.cpp hostile 's/b.at == a.got \&\&/true \&\&/'                                         # 缺一段也收
mbroken mediadec.cpp hostile 's/it->second->busy < (int)kPerFile/true/'                                # 排队没有数
mbroken mediadec.cpp files 's/mFiles.size() < kFiles/true/'                                            # 文件没有数
mbroken mediadec.cpp files 's/mHub->workers < kMaxWorkers/true/'                                       # 线程没有数
mbroken mediadec.cpp closing 's/for (auto& \[slot, w\] : f->workers) w->stop();/{}/'                   # 断线不停
mbroken mediadec.cpp livePath 's/unlink(livePath.c_str());/{}/'                                        # 关了文件还在
mbroken mediaparse.h colors 's/p.yLen >= y \&\& //'                                                    # 不看平面够不够长
mbroken mediaparse.h colors 's/isVpx(codec) ? (size_t)j \* hw : (size_t)j \* w \/ 2/(size_t)j * hw/'   # 单数宽色度错行
mbroken mediaparse.h colors 's/== kBt709 ? 0.2126/== kBt709 ? 0.299/'                                  # 709 当成 601
mbroken mediaparse.h colors 's/full ? 0.0 : 16.0/16.0/'                                                # 满幅当成限幅
mbroken mediaparse.h parse 's/if (mNal \&\& mZeros >= 2/if (false/'                                    # 不去防竞争字节
mbroken mediaparse.h parse 's/(mark \& 0xe0) == 0xc0/false/'                                          # 不拆 VP9 的超帧
mbroken mediaparse.h hostile 's/r.v\[0\] = size;.*/r.v[0] = 0;/'                                       # 说没吃掉，客户机死循环
mbroken mediadec.cpp behind 's/if (!mLast || p->ts > mLast->ts) mLast = std::move(p);//'               # 手机一直慢的时候画面定住
mbroken mediadec.cpp behind 's/mBehind >= 3 \&\&/false \&\&/'                                          # 每张都等满
mbroken mediadec.cpp reorder16 's/std::min(s.reorder, kAhead - 1)/s.reorder/'                          # 说倒 16 帧就信
mbroken mediadec.cpp bareParams 's/if (s.picture || j.c.p\[3\]) mOwe/if (s.picture) mOwe/'             # 没有画面的包不还，攒够了定住
mbroken mediadec.cpp drySmall 's/std::min(mTryW, mTryH) >= 240/true/'                                  # 小视频连累大的
mbroken mediadec.cpp onlyOne 's/^        mEngine->leave();//'                                          # 上一个没停好就开下一个
mbroken mediadec.cpp dropWhileFlushing 's/if (at == epoch \&\& !in.empty()) in.pop_front/if (at == epoch) in.pop_front/'  # 正在清空时换大小：空队再取一个，整个 App 崩
mbroken mediadec.cpp nextBoot 's/if (!mHub->connected) mHub->zero();//'                                # 上一台的账算到这一台
echo "  $MT 种改坏的都看得出来"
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
grep -q '手机的刷新周期换了：8.33 → 16.67 ms，相位 +0.0 → +0.0 ms（从头量）$' "$T/dev.err" || { echo "失败 手机换了刷新率没写进日志"; exit 1; }
# 同一个假库顶替四个名字，其余函数落到它依赖的真 Mesa 上
mkdir "$T/lib"
for n in libEGL.so libGLESv2.so libnativewindow.so libandroid.so; do ln -s "$W/build-host/libfake_ahb.so" "$T/lib/$n"; done
echo "== 视频硬件解码：画进客户机的缓冲"
G="$W/gfxstream"
mp() {
  g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -I"$HERE/.." -I"$G/host/gl" -I"$G/host/common/include" -I"$G/host/include" -I"$G/third_party/opengl/include" \
    "$HERE/mediapaint_test.cpp" "$1" "$G/host/gl/ahb_storage.cpp" -ldl -lpthread -o "$T/mp"
}
mpRun() { EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 LD_LIBRARY_PATH="$T/lib" timeout 60 env ${1:+FAKE_AHB_FAIL=$1} "$T/mp"; }
mp "$HERE/../mediapaint.cpp"; for f in "" image client; do mpRun $f; done
for m in 's/, 1.0); }/, texture2D(tex, v).a); }/' 's/clamp(v \* map.xy + map.zw, box.xy, box.zw)/v * map.xy + map.zw/' \
         's/p \* 0.5 + 0.5/vec2(p.x, -p.y) * 0.5 + 0.5/' 's/(float)tw \/ w \* src->w/(float)src->w/' 's/(at ? at + 1.f : 0.f)/(float)at/' \
         's/(at < size ? at - 1.f : (float)at)/(float)at/' 's/dst->markGuestShared();//'; do
  sed "$m" "$HERE/../mediapaint.cpp" > "$T/mediapaint.cpp"  # 透明、沾到外面、上下颠倒、不管补齐、左上和右下的绿边、老缓存
  ! cmp -s "$T/mediapaint.cpp" "$HERE/../mediapaint.cpp" || { echo "失败 没改成：$m"; exit 1; }
  mp "$T/mediapaint.cpp"
  ! mpRun "" > /dev/null 2>&1 || { echo "失败 改坏了没看出来：$m"; exit 1; }
done
echo "  7 种改坏的都看得出来"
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
  echo "== 送显：直接送，每一帧都等显卡画完"; present direct0 on VMGFX_POST_ASYNC=0
  # 客户机的 GPU 画的整屏：不等显卡画完就回话。开、关各一遍，送上去的每一幅和次序都要一样
  late() {  # 名字 程序 [环境变量=值 …]
    local n=$1 p=$2
    shift 2
    env DISPLAY=:$XN LIBGL_ALWAYS_SOFTWARE=1 vblank_mode=0 LP_NUM_THREADS=1 LD_LIBRARY_PATH="$T/lib" "$@" \
      timeout ${LIMIT:-120} "$p" "${MODE:-async}" > "$T/$n.out" 2> "$T/$n.err"
  }
  lateOk() {  # 名字 开机日志里要有的话 [环境变量=值 …]
    local n=$1 say=$2 rc=0
    shift 2
    late $n "$W/build-host/present_gl_test" "$@" || rc=$?
    grep -a -E '^失败|^present_gl_test' "$T/$n.err" || true
    [ $rc = 0 ] || { echo "$n：退出码 $rc"; tail -30 "$T/$n.err"; exit 1; }
    grep -a -q "$say" "$T/$n.err" "$T/$n.out" || { echo "失败 日志里没有「$say」"; exit 1; }
    grep -a '^画面' "$T/$n.out" > "$T/$n.shown"
  }
  echo "== 送显：不等显卡画完"; lateOk late "送显不等显卡画完：开"
  echo "== 送显：hwc3 交来的图层，直接送手机的合成器"; MODE=layers lateOk layers "图层：最多差"
  echo "== 送显：hwc3 交来的图层，画到窗口上"; MODE=layers lateOk layers0 "图层：最多差" NODIRECT=1
  echo "== 送显：不等显卡画完，关着"; lateOk late0 "送显不等显卡画完：没开（VMGFX_POST_ASYNC=0）" VMGFX_POST_ASYNC=0
  cmp "$T/late.shown" "$T/late0.shown"
  echo "== 送显：不等显卡画完，栅栏一直不响"; lateOk stuck "连着三次，以后每一帧都等" STUCK=1
  echo "== 送显：不等显卡画完，栅栏导不出来"; lateOk nodup "送显不等显卡画完：没开（导不出原生栅栏）" FAKE_AHB_FAIL=dup
  # 用哪一块缓冲：每帧都有手机真的用完了的就不等。带检查工具的两份只看漏不漏、抢不抢，不看等了几次
  echo "== 送显：挑手机用完了的缓冲，不够再建第四块"; MODE=pick lateOk pick "第四块缓冲建不出来（.*），照三块用"
  grep -a '^缓冲' "$T/pick.out"
  [ "$(grep -a -c '第四块缓冲建不出来' "$T/pick.err")" = 1 ] || { echo "失败 第四块建不出来不止说了一次"; exit 1; }
  ninja -C "$W/build-host" present_gl_test_asan present_gl_test_tsan > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
  for san in asan tsan; do
    for m in async pick; do
      echo "== 送显：$m，$san"
      rc=0
      LIMIT=600 MODE=$m late $san-$m "$W/build-host/present_gl_test_$san" QUICK=1 ASAN_OPTIONS=detect_leaks=0 TSAN_OPTIONS=suppressions="$HERE/present.supp" || rc=$?
      grep -a -E '^失败|^present_gl_test|ERROR: |runtime error|^WARNING: Thr' "$T/$san-$m.err" || true
      [ $rc = 0 ] || { echo "退出码 $rc"; tail -40 "$T/$san-$m.err"; exit 1; }
    done
  done
  # gfxstream 里的也故意改坏：只重编那一个文件，排在库的前面链上
  worse() {  # 文件 sed [环境变量=值 …]
    local src="$W/gfxstream/host/gl/$1" how=$2 obj cc ld
    shift 2
    sed "$how" "$src" > "$T/worse.cpp"
    ! cmp -s "$T/worse.cpp" "$src" || { echo "失败 没改成：$how"; exit 1; }
    obj=$(ninja -C "$W/build-host" -t targets all | sed -n "s|^\(.*/$(basename "$src")\.o\): .*|\1|p" | grep -v present_gl_test_ | head -1)
    cc=$(ninja -C "$W/build-host" -t commands "$obj" | tail -1)
    cc=${cc//"$obj"/"$T/worse.o"}
    cc=${cc//"$(readlink -f "$src")"/"$T/worse.cpp"}
    cc=${cc//"$src"/"$T/worse.cpp"}
    ld=$(ninja -C "$W/build-host" -t commands present_gl_test | tail -1)
    ld=${ld//"-o present_gl_test"/"-o $T/worse $T/worse.o"}
    (cd "$W/build-host" && eval "$cc -I$W/gfxstream/host/gl" && eval "$ld") > "$T/build.log" 2>&1 || { tail -40 "$T/build.log"; exit 1; }
    [ -x "$T/worse" ] || { echo "失败 没链上"; exit 1; }
    ! late worse "$T/worse" "$@" || { echo "失败 改坏了没看出来：$how"; exit 1; }
    grep -a -q '^失败' "$T/worse.err" || { echo "失败 改坏以后没跑起来：$how"; tail -30 "$T/worse.err"; exit 1; }
    rm -f "$T/worse" "$T/worse.o"
  }
  worse post_async.cpp 's/const bool rang = was || wait(fd, start + ms \* 1000000ll);/const bool rang = true;/'  # 不等上一帧
  worse direct_present.cpp 's/(\*late = fcntl(fence, F_DUPFD_CLOEXEC, 0)) < 0/(*late = fence) < 0/'               # 不另存一份
  worse post_async.cpp 's/int64_t at = rang ? fenceTime(fd) : 0;/int64_t at = mKept;/'                            # 不记画完的时刻
  worse post_async.cpp 's/^    close(fd);$/    if (fd < 0) close(fd);/'                                            # 漏 fd
  worse post_async.cpp 's/const bool again = handle == mHandle/const bool again = false/'                         # 同一个编号连着来也不等
  worse post_async.cpp 's/if (stop) mOff = "timeout";//' STUCK=1                                                  # 一直等不到也不停用
  worse direct_present.cpp 's/const bool all = .*/const bool all = true;/'                                        # 每帧都说位置、层级
  worse display_gl.cpp 's/noteHandedOver(start, fence >= 0)/noteHandedOver(start)/'                               # 没画完当画完了
  MODE=pick
  worse direct_present.cpp 's/(ready \&\& !rang(o.fence))/false/'              # 刚放开、还没用完的也挑
  worse direct_present.cpp 's/if (!old \&\& addMore())/if (false)/'          # 不建第四块
  worse direct_present.cpp 's/b.noMore = true;//'                            # 建不出来每帧都再试
  worse direct_present.cpp 's/if (old) dropMore();//'                        # 改回以前的，第四块还占着
  worse direct_present.cpp 's/close(std::exchange(mStuck, -1));/mStuck = -1;/' # 记账用的栅栏不关
  worse direct_present.cpp 's/ahbStats().presentDirect++;//'                   # 送成了不记
  unset MODE
  MODE=layers
  worse compositor_gl.cpp 's/if (waitForGpu \&\& !direct.fenced)/if (waitForGpu)/'  # 还在干等显卡
  worse texture_draw.cpp 's/m\[i\] \/= layer.alpha/m[i] \/= 1/'                     # 没预乘的图层，整层透明度乘两遍
  worse compositor_gl.cpp 's/guestFences().apply();//'                               # 客户机还没画完就合成
  worse display_gl.cpp 's/guestFences().apply(.*);//'                                # 客户机还没画完就送显
  worse post_async.cpp 's/^    guestFences().settle();.*//'                           # 客户机画得慢就当显卡不响，从此停用
  unset MODE
  echo "  19 种改坏的都看得出来"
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
  VMGFX_YUV_AHB=1 cam $t old "$T/lib" ""  # 视频硬件解码开着的兼容图形：只有 YUV 缓冲用 AHB 做底
done
# 手机建不出图形上下文、切不过去、用完：off = 和原来一样（应用查到 0），on = 不再是 0；v168 = 只重试，手机只给 32 个时会建不出来，on = 请后台的让出来
mkdir "$T/egl"
ln -s "$W/build-host/libfake_egl.so" "$T/egl/libEGL.so"
for m in off v168 on; do cam ctx_gl_test $m "$T/egl" ""; done
cam ctx_gl_test_asan on "$T/egl" ""
cam ctx_gl_test on "$T/egl" 4
# 着色器记账：数对不对、读不回来时重编的画面对不对；off = 告诉虚拟机没有程序二进制格式，real = 照实说，truth = 打开 GlProgramBinaryLinkStatus
for m in off real truth; do cam shader_gl_test $m "" ""; done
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
