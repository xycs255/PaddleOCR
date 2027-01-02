#!/bin/bash
# 「手机自带驱动」那条路客户机一侧的云端自检：不开虚拟机，也不碰任何厂商文件。
#   1) mapper@4.0.so：用 C++ 照驱动的调法调每一项，看返回值、回调、引用
#      mapper.qti.so：假 /dev/vmbuf，好坏句柄、坏回答、fd 借还，每种格式的平面表
#   2) 包装驱动：假的「高通驱动」和「Turnip」，逐步注入失败，看它是不是当场换成 Turnip、把步骤说对；成功时该改的改了没有；
#      试画画坏的几种样子（行距 0、全在第 0 行、分块、没画、没画完）认不认得出
#   3) 故意改坏源码，上面两项必须报得出来
#   4) 交叉编译（build.sh 自己核对导出、依赖、对齐）
# 不能代替手机：真的驱动只有真机有。
#
# 用法：check.sh [新的空目录]      默认 mktemp -d。环境变量：NDK
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/inc/android" && OUT="$(cd "$OUT" && pwd)"
[ -z "${1:-}" ] || [ ! -e "$OUT/d" ] || { echo "$OUT 用过了，换一个空目录" >&2; exit 1; }
echo "输出目录：$OUT"
FAILED=0
ok() { echo "ok: $*"; }
fail() { echo "FAIL: $*" >&2; FAILED=1; }
# 只借 NDK 的 Vulkan 头，别的用本机的
ln -sfn "$SYSROOT/vulkan" "$OUT/inc/vulkan"
ln -sfn "$SYSROOT/vk_video" "$OUT/inc/vk_video"
printf '#define ANDROID_LOG_WARN 5\nint __android_log_write(int, const char *, const char *);\n' >"$OUT/inc/android/log.h"
CF=(-std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Wno-unused-parameter -fPIC -I"$OUT/inc")
SAN=(-fsanitize=address,undefined -fno-sanitize-recover=undefined)
SF=surfaceflinger

# ---------- 假的驱动，摆成客户机里那个目录的样子 ----------
D="$OUT/d"; mkdir -p "$D"
gcc "${CF[@]}" -shared -DADRENO -o "$D/vulkan.adreno.so" "$HERE/test/fake-drv.c"
gcc "${CF[@]}" -shared -o "$D/libvulkan_vm.so" "$HERE/test/fake-drv.c"
gcc "${CF[@]}" -shared -DWINDOW -o "$D/libnativewindow.so" "$HERE/test/fake-drv.c"
for n in libvmqcxx libgsl libadreno_utils libllvm-glnext libllvm-qgl libmapperutils vendor.qti.hardware.display.mapperextensions@1.1 vendor.qti.hardware.display.mapper@{2.0,3.0,4.0}; do
  gcc "${CF[@]}" -shared -DSHELL="x$(tr -dc a-z0-9 <<<"$n")" -o "$D/$n.so" "$HERE/test/fake-drv.c"
done
cat >"$OUT/mapper.c" <<'C'
#include "shim.h"
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
SHIM_API int vmshim_info(const void *h, struct vmshim_buf *o) { *o = (struct vmshim_buf){ 1472, 3168, 1, 5888 }; return 0; }
SHIM_API void vmshim_end(void) { }
SHIM_API void vmshim_test_free(struct vmshim_test *t) { if (t->fd >= 0) close(t->fd); t->fd = t->dev = -1; }
SHIM_API int vmshim_test_new(uint32_t w, uint32_t h, struct vmshim_test *t)
{
	*t = (struct vmshim_test){ .fd = -1, .dev = -1, .pitch = 2560, .size = 2560ull * h };
	if (getenv("AD_FAKE") && !strcmp(getenv("AD_FAKE"), "nobuf"))
		return -28;
	t->fd = memfd_create("t", MFD_CLOEXEC);
	t->handle[25] = t->fd;
	return ftruncate(t->fd, (long)t->size);
}
C
gcc "${CF[@]}" -I"$HERE" -shared -o "$D/mapper.qti.so" "$OUT/mapper.c"

mapper() { # <源码目录>
  gcc "${CF[@]}" "${SAN[@]}" -o "$OUT/mapper-test" "$1/test/mapper-test.c" -lpthread && "$OUT/mapper-test" >"$OUT/mapper.txt" 2>&1
}
hidl() { # <源码目录>：上一代的 mapper 接口。用 C++ 照驱动的调法调；ASan 的运行库在安卓程序里用不了，越界由测试自己填记号看
  local nb="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android34-clang" o="$OUT/hidl"
  "$nb" -std=gnu11 -O2 -Wall -Wextra -c -o "$o.o" "$1/hidl.c" && "$nb" -std=gnu11 -O2 -Wall -Wextra -DSTUB=1 -c -o "$o-ext.o" "$1/stub.c" &&
    "$nb++" -std=c++17 -O2 -Wall -static -o "$OUT/hidl-test" "$1/test/hidl-test.cpp" "$o.o" "$o-ext.o" && "$OUT/hidl-test" >"$OUT/hidl.txt" 2>&1
}
SEQ=0
hal() { # <源码目录>：全部场景
  local bad=0
  gcc "${CF[@]}" "${SAN[@]}" -DKGSL='"kgsl"' -DDIRS='"./no1", ".", "./no2"' -DWINDOW_SO='"./libnativewindow.so"' -o "$OUT/hal-test" "$1/test/hal-test.c" -ldl -lpthread || return 1
  : >"$OUT/hal.txt"
  # <进程名> <注入> <缺哪个文件> <该用谁> <该有的日志> [不该有的]
  one() {
    local dd f
    SEQ=$((SEQ + 1)); dd="$OUT/run$SEQ"; mkdir "$dd"
    for f in "$D"/*; do [ "${f##*/}" = "$3" ] || ln -s "$f" "$dd/"; done
    (export AD_FAKE="$2"; [ -n "$2" ] || unset AD_FAKE; [ -z "${SDK:-}" ] || export AD_SDK="$SDK" AD_ENGINE="$ENGINE"; export ASAN_OPTIONS=detect_leaks=0; exec -a "$1" "$OUT/hal-test" "$dd" "$4" "$5" "${6:-}") >>"$OUT/hal.txt" 2>&1 ||
      { echo "场景：$1 注入=$2 缺=$3" >>"$OUT/hal.txt"; bad=1; }
  }
  local all="cxx,gsl,utils,glnext,qgl,stub,mapper,mapper4,adreno,hmi"
  one $SF "" "" adreno "vmadreno: $SF ok=all v=512.800.67 api=1.3 draw=ok device=Adreno (TM) 830|buf 384x384 fmt=1 stride=1472 pitch=5888/5888|shape 1440x3168 fmt=1 stride=1472 pitch=5888/5888|firstframe" "fail=|lost|badshape"
  one com.app "" "" adreno "" "ok=|buf|firstframe|lost|shape"
  one $SF lost "" adreno "lost at=QueueSubmit|vmadreno: $SF submit r=-4" "fail="
  one com.app submit "" adreno "vmadreno: com.app submit r=-3" "fail=|lost|firstframe"
  one $SF import "" adreno "image 384x384 r=-1000072003 mapper=0 fmt=1" "fail="
  one com.app instance "" turnip "vmadreno: com.app ok=$all fail=instance r=-3" "ok=all|firstframe"
  one $SF device "" turnip "ok=$all,instance fail=device r=0 why=none" "ok=all|firstframe"
  one $SF name "" turnip "fail=name r=0 why=Null device"
  one $SF turnip "" turnip "fail=name r=0 why=Turnip Adreno"
  one $SF create "" turnip "fail=create r=-4"
  one $SF hmi "" turnip "qgl,stub,mapper,mapper4,adreno fail=hmi"
  one $SF "" libvmqcxx.so turnip "ok= fail=cxx r=0 why="
  one $SF "" libgsl.so turnip "ok=cxx fail=gsl r=0 why=./libgsl.so"
  one $SF "" vendor.qti.hardware.display.mapper@4.0.so turnip "ok=cxx,gsl,utils,glnext,qgl,stub,mapper fail=mapper4"
  one $SF "" mapper.qti.so turnip "fail=mapper"
  one $SF "" vulkan.adreno.so turnip "ok=cxx,gsl,utils,glnext,qgl,stub,mapper,mapper4 fail=adreno"
  one zygote64 "" "" turnip "" "vmadreno"
  # 上一代的 mapper 接口：走了要写出来；几代都没有就换
  one $SF hidl "" adreno "draw=ok map=4.0:fd device=Adreno" "fail="
  one $SF nomapper "" turnip "ok=$all,instance fail=mapper r=0 why=only wants" "ok=all|firstframe"
  # 画得不对：还没到桌面、图形服务自己就换成 Turnip
  one $SF pitch0 "" turnip "ok=$all,instance fail=pitch r=0 why=600x400 pitch=0/2560 off=0" "ok=all|firstframe"
  one $SF huge "" turnip "fail=pitch r=0 why=600x400 pitch=99999/2560" "ok=all|firstframe"
  one $SF row0 "" turnip "fail=draw r=0 why=239400 of 240000 pixels wrong, pitch=2560" "ok=all|firstframe"
  one $SF tiled "" turnip "fail=draw r=0 why=" "ok=all|firstframe"
  one $SF nodraw "" turnip "fail=draw r=0 why=240000 of 240000" "ok=all|firstframe"
  one $SF hang "" turnip "fail=draw r=2 why=timeout" "ok=all|firstframe"
  # 错几个点、试不成：照用，但要写下来。别的程序不试画
  one $SF speck "" adreno "ok=all v=512.800.67 api=1.3 draw=bad:5/240000 device=" "fail="
  one $SF liar "" adreno "draw=ok:layout:640 device=" "fail=|badshape"
  one $SF nobuf "" adreno "draw=skip:buffer:-28 device=" "fail="
  one $SF noext "" adreno "draw=skip:CreateDevice:-7 device=" "fail="
  one $SF sync "" adreno "draw=skip:sync:13 device=" "fail="
  one com.app row0 "" adreno "" "vmadreno"
  # 真的缓冲驱动定的行距不对：两条路都要报，每个进程最多两行
  one $SF badbind "" adreno "vmadreno: $SF badshape 1440x3168 fmt=1 stride=1472 pitch=5760/5888 off=0" "fail="
  one com.app badbind "" adreno "vmadreno: com.app badshape 1440x3168 fmt=1 stride=1472 pitch=5760/5888" "fail="
  one com.app badshape "" adreno "com.app badshape 1440x3168 fmt=1 stride=1472 pitch=0/5888" "fail="
  # 老系统里应用放的视频：只有安卓 14 和更早、界面自己的设备才换成编的外部格式
  ENGINE="android framework"
  SDK=34 one com.app "" "" adreno "" "fail=|lost"
  SDK=35 one com.app "" "" adreno "" "fail=|lost"
  SDK=34 one $SF "" "" adreno "" "fail=|lost"
  ENGINE=ANGLE SDK=34 one other.app "" "" adreno "" "fail=|lost"
  return $bad
}
mapper "$HERE" && ok "mapper-test" || { fail mapper-test; cat "$OUT/mapper.txt" >&2; }
hidl "$HERE" && ok "hidl-test" || { fail hidl-test; cat "$OUT/hidl.txt" >&2; }
hal "$HERE" && ok "hal-test：38 个场景" || { fail hal-test; cat "$OUT/hal.txt" >&2; }

# ---------- 故意改坏 ----------
broken() { # <mapper|hidl|hal> <说明> <sed 脚本>
  SEQ=$((SEQ + 1))
  local d="$OUT/broken$SEQ" f
  mkdir -p "$d/adreno" "$d/include"
  cp -r "$HERE/../include/." "$d/include/"; cp -r "$HERE"/*.[ch] "$HERE/test" "$d/adreno/"
  f="$d/adreno/$1.c"
  sed -i "$3" "$f"
  cmp -s "$f" "$HERE/$1.c" && { fail "改坏没改到：$2"; return; }
  if "$1" "$d/adreno" 2>"$OUT/broken.txt"; then fail "改坏了却没认出来：$2"
  elif grep -q 'error:' "$OUT/broken.txt"; then fail "改坏后编不过，等于没测：$2"; cat "$OUT/broken.txt" >&2
  else ok "改坏认得出：$2"; fi
}
broken mapper "行宽按像素还是字节弄混" 's|v = i.pitch / i.bpp; break;|v = i.pitch; break;|'
broken mapper "借出去的 fd 不收" 's|^		close(lent);|		;|'
broken mapper "不核对装不装得下" 's/ || b.size < (uint64_t)b.stride \* b.height//'
broken mapper "8 字节的像素还按 64 对齐" 's/bpp == 8 ? 128 : 64/64/'
broken mapper "BGRA 的记号没带" 's/ | (f == 5 ? BGRA : 0)//'
broken mapper "又答 0 个平面（v182 就是这样黑的）" 's/^			p->n = 1;/			;/'
broken mapper "平面表里不写行距" 's/^			p->p\[0\].pitch = .*/			;/'
broken mapper "平面表里的行距按像素" 's/p\[0\].pitch = (int32_t)i.pitch/p[0].pitch = (int32_t)(i.pitch \/ i.bpp)/'
broken mapper "排法不核对" 's/^	    !same_order(f, b.fourcc) ||/	   /'
broken mapper "高通的整块描述也说成功" 's/case Q_GRAPHICS_METADATA:$/case Q_GRAPHICS_METADATA: return 756;/'
broken mapper "试画的缓冲用完不还" 's/^		close(t->dev);/		;/'
broken hidl "交出去的引用没先加" 's/^	inc_strong(&mapper.ref, &mapper); .*/	;/'
broken hidl "没有回调的当成成功（全 0）" 's/{ return NO; }/{ return OK; }/'
broken hidl "虚表错一格" 's/\[AT(0xb0)\] = V(get_fd)/[AT(0xb0)] = V(get_width)/'
broken hal "失败了不拆高通的实例" 's|^		destroy(\*out, al);|		;|'
broken hal "不认空设备" 's/if (!strstr(p.deviceName, "Adreno") || /if (/'
broken hal "行宽没换成真的" 's/^		b->stride = (int)v.stride;/		;/'
broken hal "行宽改了不还" 's/^	b->stride = was;/	;/'
broken hal "时间线信号量没藏" 's/^	return !strcmp(ext, VK_KHR.*/	return ext == NULL;/'
broken hal "在 zygote 里就决定" 's/zygote() ? TURNIP : UNKNOWN/UNKNOWN/'
broken hal "图形服务导入的缓冲没看" 's/IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID)$/IMPORT_MEMORY_FD_INFO_KHR)/'
broken hal "在全局里找系统的函数" 's/dlsym(nw, "AHard/dlsym(RTLD_DEFAULT, "AHard/'
broken hal "device lost 不报" 's/^	lost(at, r);/	(void)at;/'
broken hal "提交不成不报" 's/^	submitted(r);/	;/'
broken hal "提交不成报个没完" 's/atomic_fetch_add(&n, 1) < 4/atomic_fetch_add(\&n, 1) < 99/'
broken hal "受保护的内存没藏" 's/->protectedMemory = VK_FALSE/->protectedMemory |= 0/'
broken hal "受保护的队列没藏" 's/^		o\[i\]\.queueFlags &= .*/		;/'

broken hal "新系统也换成编的外部格式" 's/android_get_device_api_level() <= 34/android_get_device_api_level() <= 99/'
broken hal "图形服务也换" 's/if (!is_sf \&\& a \&\& /if (a \&\& /'
broken hal "不看引擎名" 's/!strcmp(a->pEngineName, "android framework")/a->pEngineName[0]/'
broken hal "别的实例拿到同一个设备也换" 's/old_pd = in == old_in ? o\[0\] : VK_NULL_HANDLE;/if (in == old_in) old_pd = o[0];/'
broken hal "拆掉的设备没划掉" 's/^		old_swap(d, VK_NULL_HANDLE);/		;/'
broken hal "只记得住一个设备" 's/old_dev\[8\]/old_dev[1]/'
broken hal "编的外部格式漏给驱动" 's/, x->externalFormat = 0; .*/;/'
broken hal "外部格式用完不还" 's/^			x->externalFormat = xf;/			;/'
broken hal "假的转换漏给驱动" 's/^			\*next = s->pNext;/			;/'
broken hal "链上摘掉的不接回去" 's/^		c->at->pNext = c->was;/		;/'
broken hal "视频的透明度没换成 1" 's/^		i.components.a = .*/		;/'
broken hal "视频不做平滑" 's/f->formatFeatures |= VK_FORMAT_FEATURE_SAMPLED_IMAGE_YCBCR.*/;/'
broken hal "试画前不看会不会画到外面" 's/if (odd \&\& l.offset + .*{/if (0) {/'
broken hal "画得对也不信" 's/^		get_layout = NULL;/		good = fail("pitch", 0, text);/'
broken hal "试画画错了照用" 's/if (bad_px > DRAW_W \* DRAW_H \/ 16) {/if (0) {/'
broken hal "错几个点就整个不用" 's/if (bad_px > DRAW_W \* DRAW_H \/ 16) {/if (bad_px) {/'
broken hal "没画完也去拆" 's/^		hung = true;/		;/'
broken hal "一代接口都没有还用" 's/if (none_left \&\& /if (0 \&\& /'
broken hal "试不成就怪驱动" 's/#define SKIP(what, v) do { /&good = false; /'
broken hal "真的缓冲行距不对不报" 's/if (l.rowPitch != v->pitch || l.offset) {/if (l.offset) {/'
broken hal "整屏那块不写" 's/ || area >= 2 \* biggest//'
broken hal "绑上以后不看" 's/^		bound(d, i);/		;/'
broken hal "绑上以后不看（第二种）" 's/^		bound(d, i\[k\].image);/		;/'
broken hal "行距不对报个没完" 's/atomic_fetch_add(&wrong, 1) < 2/atomic_fetch_add(\&wrong, 1) < 99/'

"$HERE/build.sh" "$OUT/arm64" >"$OUT/build.txt" 2>&1 && ok "交叉编译" || { fail "交叉编译"; cat "$OUT/build.txt" >&2; }
[ "$FAILED" = 0 ] && echo "全部通过" || { echo "有没过的" >&2; exit 1; }
