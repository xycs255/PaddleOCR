#!/bin/bash
# GPU 直通客户机一侧（Turnip 补丁、gpu-hello）的云端自检：只编译、在 x86 上跑，不开虚拟机。
#   1) kgsl 同步对象（patches/0002、0014 的 tu_kgsl_sync.h）：假 ioctl / poll 跑合并、等待、导出，对结果、fd 不漏不重复关；
#      一条线程提交一条线程等，用 TSan 看
#   2) u_gralloc_vm（patches/0001）：假 /dev/vmbuf，合法句柄和各种坏句柄、坏回答
#   2.5) 补丁 0004、0009：各种芯片和 TU_DEBUG 的词，默认走哪种渲染、每块写不写那个寄存器（把那几个函数从源码里剪出来跑）
#   3) gpu-hello：在 lavapipe 上真的画、真的核对；再逐个注入错误，看它是不是在该报的那一步报 FAIL（分块渲染的只报情况，不算 FAIL）
# 都不能代替手机：真的 Adreno、kgsl、gralloc 只有真机有。
#
# 用法：check.sh [输出目录]      默认 mktemp -d
# 环境变量：NDK、MESA_TARBALL（见 build.sh）；LAVAPIPE=<libvulkan_lvp.so>（apt 包 mesa-vulkan-drivers），没有就跳过第 3 步
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
HELLO="$HERE/../gpu-hello"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
LAVAPIPE="${LAVAPIPE:-/usr/lib/x86_64-linux-gnu/libvulkan_lvp.so}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
FAILED=0
ok() { echo "ok: $*"; }
fail() { echo "FAIL: $*" >&2; FAILED=1; }
echo "输出目录：$OUT"
M="$("$HERE/build.sh" source | tail -1)"
CF=(-g -O1 -Wall -Wno-unused-function -DHAVE_PTHREAD -DHAVE_STRUCT_TIMESPEC -DHAVE_TIMESPEC_GET -DHAVE_ENDIAN_H -DUSE_GCC_ATOMIC_BUILTINS -I"$M/include" -I"$M/src")
SAN=(-fsanitize=address,undefined -fno-sanitize-recover=undefined)

# ---------- 1) 同步对象 ----------
g++ -std=c++20 "${CF[@]}" "${SAN[@]}" -I"$M/src/freedreno/vulkan" -o "$OUT/kgsl-sync-test" "$HERE/test/kgsl-sync-test.cc" -lpthread
"$OUT/kgsl-sync-test" 2>"$OUT/sync.err" && ok kgsl-sync-test || { fail kgsl-sync-test; tail -20 "$OUT/sync.err" >&2; }

# 补丁 0014：一条线程提交、一条线程等，用 TSan 看顺序。再把写状态那句改回上游的先后，它必须报得出来，不然这个用例等于没测
race() { # <标签> <有没有 tu_kgsl_sync.h 的目录>
  g++ -std=c++20 "${CF[@]}" -fsanitize=thread -I"$2" -I"$M/src/freedreno/vulkan" -o "$OUT/kgsl-race-$1" "$HERE/test/kgsl-sync-test.cc" -lpthread &&
    TSAN_OPTIONS=halt_on_error=1 setarch "$(uname -m)" -R "$OUT/kgsl-race-$1" --race >"$OUT/race-$1.txt" 2>&1
}
race fixed "$M/src/freedreno/vulkan" && ok kgsl-sync-race || { fail kgsl-sync-race; tail -30 "$OUT/race-fixed.txt" >&2; }
mkdir -p "$OUT/upstream-order"
sed 's/^   p_atomic_set(&s->state, state);$/   s->state = state;/; s/^   return p_atomic_read(&s->state);$/   return s->state;/' \
  "$M/src/freedreno/vulkan/tu_kgsl_sync.h" >"$OUT/upstream-order/tu_kgsl_sync.h"
if race upstream "$OUT/upstream-order" || ! grep -q 'data race' "$OUT/race-upstream.txt"; then fail "kgsl-sync-race：不管顺序的那份没被发现"
else ok "kgsl-sync-race：不管顺序的那份报得出来"; fi

# ---------- 2) u_gralloc_vm ----------
gcc -std=gnu11 -D_GNU_SOURCE "${CF[@]}" "${SAN[@]}" -I"$M/include/android_stub" -o "$OUT/u-gralloc-vm-test" \
  "$HERE/test/u-gralloc-vm-test.c" "$M/src/util/u_gralloc/u_gralloc_internal.c" -ldl
"$OUT/u-gralloc-vm-test" 2>"$OUT/gralloc.err" && ok u-gralloc-vm-test || { fail u-gralloc-vm-test; tail -20 "$OUT/gralloc.err" >&2; }

# ---------- 2.5) 哪种芯片默认分块渲染、每块写不写那个寄存器 ----------
snip() { # <文件> <函数名…>：把这几个函数原样剪出来（返回类型在上一行，写在第一列的 } 结束）
  local f="$1"; shift
  awk -v names="$*" 'BEGIN { n = split(names, a, " "); for (i = 1; i <= n; i++) want[a[i]] = 1 }
    on { print; if (/^}/) { on = 0; print "" } next }
    { split($0, p, "("); if (p[1] in want) { print prev; print; on = 1; got++ } prev = $0 }
    END { exit got != n }' "$f"
}
if snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu8_has_sliced_gmem tu8_emit_leftover_regs use_sysmem_rendering >"$OUT/gmem-default.inc" &&
  { echo '#define BITFIELD64_BIT(b) (1ull << (b))'; sed -n '/^enum tu_debug_flags/,/^};/p' "$M/src/freedreno/vulkan/tu_util.h"; } >"$OUT/tu_debug.inc" &&
  g++ -std=c++20 -g -O1 -Wall -Wextra "${SAN[@]}" -I"$OUT" -o "$OUT/gmem-default-test" "$HERE/test/gmem-default-test.cc" && "$OUT/gmem-default-test"; then ok gmem-default-test
else fail gmem-default-test; fi
# 每一块都要经过它：分块的 tu6_emit_tile_select → tu6_emit_bin_size_gmem → tu6_emit_bin_size → tu8_emit_leftover_regs，在读回、画、写回之前
for p in 'tu6_emit_bin_size tu8_emit_leftover_regs(cs,' 'tu6_emit_bin_size_gmem tu6_emit_bin_size<CHIP>(' 'tu6_emit_tile_select tu6_emit_bin_size_gmem<CHIP>(cmd, cs, tile->gmem_extent, BUFFERS_IN_GMEM' 'tu6_render_tile tu6_emit_tile_select<CHIP>('; do
  snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" "${p%% *}" | grep -F "${p#* }" >/dev/null || fail "补丁 0009：${p%% *} 里没有 ${p#* }"
done

# ---------- 3) gpu-hello ----------
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang" -std=gnu11 -O2 -Wall -Wextra -Werror -o "$OUT/gpu-hello.arm64" \
  "$HELLO/gpu-hello.c" -ldl && ok "gpu-hello 用 NDK 编过"
if [ ! -f "$LAVAPIPE" ]; then
  echo "跳过：没有 $LAVAPIPE（装 mesa-vulkan-drivers）"
  exit "$FAILED"
fi
# 主机没有 Vulkan 头，借 NDK 的；只把 vulkan 目录露出来，不然会混进 bionic 的头
mkdir -p "$OUT/inc"
ln -sfn "$SYSROOT/vulkan" "$OUT/inc/vulkan"
ln -sfn "$SYSROOT/vk_video" "$OUT/inc/vk_video"
HC=(-std=gnu11 -g -O1 -Wall -Wextra -Werror -I"$OUT/inc")
gcc "${HC[@]}" "${SAN[@]}" -o "$OUT/gpu-hello.asan" "$HELLO/gpu-hello.c" -ldl -lpthread
gcc "${HC[@]}" -o "$OUT/gpu-hello" "$HELLO/gpu-hello.c" -ldl -lpthread
gcc "${HC[@]}" -fPIC -shared -I"$M/include/android_stub" -o "$OUT/fake.so" "$HELLO/test/fake-hal.c" -ldl
echo 'int x;' | gcc -shared -fPIC -xc - -o "$OUT/empty.so"

LINE='^GPU (load|instance|device|info|clear|triangle|compute|fence|syncmerge|stress|tiles|cb\.import|cb\.render|cb\.check|tiles\.[a-z0-9.]+) (PASS|FAIL|SKIP)( [a-z_0-9.]+=[A-Za-z0-9_.:/+-]*)+$'
# 每行格式、长度，末行 done 且计数对得上
check_format() { # <输出> <标签> <步骤数>
  local bad p f s c m
  bad="$(grep -vE "$LINE|^GPU done " "$1" || true)"
  [ -z "$bad" ] || fail "$2：格式不对：$bad"
  awk 'length($0) > 199 { exit 1 }' "$1" || fail "$2：有超长行"
  p=$(grep -cE '^GPU [a-z0-9.]+ PASS' "$1" || true); f=$(grep -cE '^GPU [a-z0-9.]+ FAIL' "$1" || true); s=$(grep -cE '^GPU [a-z0-9.]+ SKIP' "$1" || true)
  [ "$(tail -1 "$1")" = "GPU done pass=$p fail=$f skip=$s" ] || fail "$2：done 行不对：$(tail -1 "$1")"
  # tiles.<格> 有几行看情况，只数固定的步骤
  c=$(grep -cE '^GPU tiles\.' "$1" || true); m=$(grep -cE '^GPU tiles\.(gmem|matrix|texels) ' "$1" || true)
  [ $((p + f + s - c + m)) = "$3" ] || fail "$2：步骤数 $((p + f + s - c + m))，应为 $3"
}
# run <标签> <期望退出码> <期望出现的行（正则，空 = 不该有 FAIL）> <步骤数> <命令…>
run() {
  local tag="$1" rc=0 want="$2" re="$3" n="$4" o="$OUT/$1.txt"
  shift 4
  timeout 120 "$@" >"$o" 2>"$OUT/$tag.err" || rc=$?
  check_format "$o" "$tag" "$n"
  if [ "$rc" != "$want" ]; then fail "$tag：退出码 $rc，应为 $want"; cat "$o" >&2; return; fi
  if [ -z "$re" ]; then
    ! grep -q ' FAIL ' "$o" || { fail "$tag：有 FAIL"; return; }
  else
    grep -qE "$re" "$o" || { fail "$tag：没有 /$re/"; cat "$o" >&2; return; }
  fi
  ok "$tag：$(grep -E "${re:-^GPU done}" "$o" | head -1)"
}
HAL=(env LD_PRELOAD="$OUT/fake.so" GH_REAL="$LAVAPIPE" "$OUT/gpu-hello" "$OUT/fake.so" --timeout 10)
FULL=("${HAL[@]}" --vmbuf --frames 30)
fault() { local f="$1"; shift; run "fault-$f" "$1" "$2" 17 env GH_FAKE="$f" "${FULL[@]}"; }

run lavapipe 0 "" 14 env ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$LAVAPIPE" --frames 30
run full 0 "" 17 "${FULL[@]}"
grep -q '^GPU cb.import PASS .*as=image' "$OUT/full.txt" || fail "full：没走线性图导入"
fault nomodifier 0 '^GPU cb.import PASS .*as=buffer'
run no-such-file 1 '^GPU load FAIL err=.*' 14 "$OUT/gpu-hello" "$OUT/nothere.so"
run not-a-driver 1 '^GPU load FAIL err=no_entry_point' 17 "$OUT/gpu-hello" "$OUT/empty.so" --vmbuf
run not-elf 1 '^GPU load FAIL err=.*' 14 "$OUT/gpu-hello" "$HERE/check.sh"
fault nodevice 1 '^GPU device FAIL .*init_failed'
fault badclear 1 '^GPU clear FAIL bad=33153/33153 .*got=ffa25612 want=ffa25512'
fault badpush 1 '^GPU triangle FAIL .*what=sample'
fault badcompute 1 '^GPU compute FAIL bad=100 .*first=999903'
fault pollblocks 1 '^GPU fence FAIL err=poll_blocks'
fault anytimeout 1 '^GPU syncmerge FAIL .*err=timeout'
fault staleframe 1 '^GPU stress FAIL .*what=frame'
fault fdleak 1 '^GPU stress FAIL err=fd_leak'
fault lost 1 '^GPU compute FAIL .*device_lost'
fault hang 2 '^GPU compute FAIL hang=1'
fault crash 2 '^GPU compute FAIL signal=11'
fault novmbuf 1 '^GPU cb.import FAIL err=open_vmbuf errno=2'
fault noalloc 1 '^GPU cb.import FAIL err=TEST_ALLOC errno=5'
fault smallbuf 1 '^GPU cb.import FAIL err=bad_reply'
fault stalehost 1 '^GPU cb.check FAIL bad=crc'
# 分块渲染画错地方：平时就这样 → 失败；只在强制分块时这样 → 只报情况，退出码 0
WRONG='strip=32 period=3 move1=[-+0-9]+:[-+0-9]+ .*rows=0-2399 '
fault strips 1 "^GPU tiles FAIL bad=[0-9]+/2592000 frame=0 $WRONG"
export GH_TURNIP=1
fault gmemstrips 0 "^GPU tiles.gmem SKIP info=corrupt bad=[0-9]+/2592000 frame=0 $WRONG"
fault gmemclean 0 '^GPU tiles.gmem PASS info=clean size=1080x2400'
fault gmemhang 0 '^GPU tiles.gmem SKIP info=(failed step=tiles hang=1|hang)$'
run gmem-over-sysmem 0 "^GPU tiles.gmem SKIP info=corrupt .*$WRONG" 17 env GH_FAKE=gmemstrips TU_DEBUG=sysmem,noubwc "${FULL[@]}"
run no-gmem 0 '^GPU tiles.gmem SKIP reason=not_asked' 17 env GH_FAKE=gmemstrips "${FULL[@]}" --no-gmem
# 对照表（matrix.h）。云端软件渲染慢，时限放宽；看时限的几项用默认的 4.5 秒
matrix() { # <标签> <GH_FAKE> <GH_FIX> <期望的 tiles.matrix 行> <命令…>
  local tag="matrix-$1" f="$2" fix="$3" re="$4"
  shift 4
  run "$tag" 0 "^GPU tiles.matrix $re" 14 env GH_FAKE="$f" ${fix:+GH_FIX="$fix"} "$@"
}
has() { grep -qE "$2" "$OUT/matrix-$1.txt" || { fail "matrix-$1：没有 /$2/"; cat "$OUT/matrix-$1.txt" >&2; }; }
in_time() { # 对照表自己说的用时
  local ms; ms="$(sed -n 's/^GPU tiles\.matrix .* ms=\([0-9]*\) .*/\1/p' "$OUT/matrix-$1.txt")"
  [ -n "$ms" ] && [ "$ms" -lt 5000 ] || fail "matrix-$1：用了 ${ms:-?} 毫秒"
}
SLOW=("${HAL[@]}" --glyph-ms 0 --frames 5 --other "$LAVAPIPE" --matrix-ms 40000)
matrix clean none "" 'PASS info=clean mode=gmem ok=21/21 ms=[0-9]+ def=sysmem old=clean full=clean$' "${SLOW[@]}"
has clean '^GPU tiles.base PASS info=clean bins=1x2 tile=1152x1216 frames=3 '
grep -A1 '^GPU tiles.base ' "$OUT/matrix-clean.txt" | grep -q '^GPU tiles.mixed PASS info=clean ' || fail "matrix-clean：mixed 没有紧跟着 base 跑"
has clean '^GPU tiles.default SKIP info=sysmem '
has clean '^GPU tiles.ui PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.part PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.ubwc PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.old PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.d24s8 PASS info=clean bins=1x3 tile=1152x800 '
has clean '^GPU tiles.msaa PASS info=clean bins=1x5 tile=1152x480 '
has clean '^GPU tiles.other PASS info=clean bins=1x2 frames=[0-9]+/[1-9]'
matrix asan store0 storesync 'SKIP info=corrupt mode=gmem ok=1/21 ' env LD_PRELOAD="$(gcc -print-file-name=libasan.so) $OUT/fake.so" GH_REAL="$LAVAPIPE" \
  ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$OUT/fake.so" --glyph-ms 0 --frames 5 --timeout 10 --other "$LAVAPIPE" --matrix-ms 60000
! grep -qE 'AddressSanitizer|runtime error' "$OUT/matrix-asan.err" || fail "matrix-asan：$(grep -m1 -E 'AddressSanitizer|runtime error' "$OUT/matrix-asan.err")"
# 照片上的样子：第一块以下没人写（blank），块数不是二的也认得出来
matrix store0 store0 storesync 'SKIP info=corrupt mode=gmem ok=1/21 .* def=sysmem old=store0 full=store0 again=corrupt sig=store0 bad=base/mixed/.*\+[0-9]+ fix=storesync/all$' "${SLOW[@]}"
has store0 '^GPU tiles.base SKIP info=corrupt bins=1x2 tile=1152x1216 sig=store0 bad=2477760 rows=0-2375 move=\+32:\+1216 n=[0-9]+ blank=1252800 '
has store0 '^GPU tiles.load SKIP info=corrupt bins=1x2 sig=store0 bad=[0-9]+ '
has store0 '^GPU tiles.d24s8 SKIP info=corrupt bins=1x3 tile=1152x800 sig=store0 .* move=\+32:\+1600 '
has store0 '^GPU tiles.msaa SKIP info=corrupt bins=1x5 tile=1152x480 sig=store0 .* move=\+0:\+1920 '
has store0 '^GPU tiles.mixed SKIP info=corrupt bins=1x2 sig=store0 '
has store0 '^GPU tiles.fix.plainstore SKIP info=corrupt cell=base '
matrix bins binsstore0 resolvecntl 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=d24s8/msaa fix=resolvecntl/all$' "${SLOW[@]}"
# mixed 先跑到，修法还是用只多一样的 dontcare 试
matrix dontcare dcstore0 resolvecntl 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=mixed/dontcare/twin/other fix=resolvecntl/all$' "${SLOW[@]}"
has dontcare '^GPU tiles.fix.resolvecntl PASS info=clean cell=dontcare after=corrupt '
# 只有不是线性的图画错
matrix tex texstore0 "" 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=mixed/ubwc/tex fix=none$' "${SLOW[@]}"
has tex '^GPU tiles.tex SKIP info=corrupt bins=1x2 at=tex sig=store0 bad=2477760 '
matrix full fullstore0 "" 'PASS info=clean .* full=store0$' "${SLOW[@]}"
matrix row0 row0 "" 'SKIP info=corrupt .* full=row0 again=corrupt sig=row0 bad=base/' "${SLOW[@]}"
matrix other-pattern gmemstrips "" 'SKIP info=corrupt .* full=corrupt again=corrupt bad=base/' "${SLOW[@]}"
# 真界面的大小：整张、只重画一条、压缩的；只有它们画错时，修法拿 ui 试
matrix ui uistore0 resolvecntl 'SKIP info=corrupt .* def=sysmem old=store0 full=clean again=corrupt sig=store0 bad=ui/part/ubwc fix=resolvecntl/all$' "${SLOW[@]}"
has ui '^GPU tiles.ui SKIP info=corrupt bins=1x2 tile=1344x1440 sig=store0 bad=3659904 .* move=\+0:\+1440 '
has ui '^GPU tiles.part SKIP info=corrupt bins=1x2 tile=1344x1440 sig=store0 bad=335616 rows=1080-2671 move=\+0:\+1440 n=167808 layer=167808 '
has ui '^GPU tiles.ubwc SKIP info=corrupt bins=1x2 tile=1344x1440 at=ubwc sig=store0 '
has ui '^GPU tiles.fix.resolvecntl PASS info=clean cell=ui after=corrupt '
matrix part partstore0 "" 'SKIP info=corrupt .* def=sysmem old=clean full=clean again=corrupt sig=store0 bad=part fix=none$' "${SLOW[@]}"
# 不写那个寄存器才画错：不算画错，只在 old= 里说。用户填着 resolvecntl / noresolvecntl 时，两格对照照样是对照
matrix old oldstore0,fullstore0 "" 'PASS info=clean .* ok=21/21 .* def=sysmem old=store0 full=store0$' env TU_DEBUG=gmem,resolvecntl "${SLOW[@]}"
matrix old-user oldstore0 "" 'PASS info=clean .* def=sysmem old=store0 full=clean$' env TU_DEBUG=sysmem,noresolvecntl "${SLOW[@]}"
# 默认就分块的芯片（以后给哪个型号放开了也是这样）：default 那格算数；它画错了，修法还是用更简单的 ui 试
matrix def-gmem defgmem "" 'PASS info=clean mode=gmem ok=22/22 .* def=clean old=clean full=clean$' "${SLOW[@]}"
has def-gmem '^GPU tiles.default PASS info=clean bins=1x2 tile=1344x1440 frames=9 '
matrix def-ui defgmem,uistore0 resolvecntl 'SKIP info=corrupt .* def=corrupt old=store0 full=clean again=corrupt sig=store0 bad=default/ui/part/ubwc fix=resolvecntl/all$' "${SLOW[@]}"
has def-ui '^GPU tiles.fix.resolvecntl PASS info=clean cell=ui after=corrupt '
matrix noubwc noubwc "" 'SKIP info=partial .* ok=20/20 .* left=ubwc$' "${SLOW[@]}"
# 改过一次寄存器就一直好了：后面的修法试了也说明不了什么，不试，写明没试
rm -f "$OUT/cured"
matrix cured dcstore0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=mixed/dontcare/twin/other fix=resolvecntl untried=plainstore/' env GH_CURE="$OUT/cured" "${SLOW[@]}"
has cured '^GPU tiles.fix.resolvecntl PASS info=clean cell=dontcare after=clean '
has cured '^GPU tiles.fix.all SKIP info=skip cell=dontcare reason=cured'
matrix sysmem nogmem "" 'SKIP info=no_gmem mode=sysmem ok=0/20 .* def=sysmem .* left=other$' "${HAL[@]}" --glyph-ms 0 --frames 5 --other "$OUT/nothere.so" --matrix-ms 30000
has sysmem '^GPU tiles.proof SKIP info=sysmem store=written '
has sysmem '^GPU tiles.other SKIP info=skip reason=no_other at=load '
QUICK=("${HAL[@]}" --glyph-ms 0 --frames 5 --other "$LAVAPIPE")
matrix hang mxhang "" 'SKIP info=failed .* err=mixed(/s8[a-z0-9/]*)? left=' "${QUICK[@]}"
in_time hang
# 慢的机器：时间不够，没轮到的要写出来，不能说 clean；一开始就有画错的，最可疑的修法轮得到
matrix slow none "" 'SKIP info=partial mode=gmem ok=([0-9]+)/\1 ms=[0-9]+ (def=sysmem )?(old=clean )?(full=clean )?left=[a-z0-9/]+(\+[0-9]+)?$' env GH_SLOW=250 "${QUICK[@]}"
in_time slow
matrix slow-fix store0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=base.* left=.* fix=resolvecntl untried=[a-z0-9/]+(\+[0-9]+)?$' env GH_SLOW=250 "${QUICK[@]}"
in_time slow-fix
has slow-fix '^GPU tiles.burst SKIP info=skip reason=time'
# 只有 mixed 画错（真界面最像它），默认时限：原样再跑、最可疑的修法、它的复查都要轮得到
matrix mixed mixstore0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=mixed .*fix=resolvecntl' "${QUICK[@]}"
in_time mixed
has mixed '^GPU tiles.fix.resolvecntl PASS info=clean cell=mixed after=corrupt '
# 时间过了一半才有画错的，不管是哪一格：同样要轮得到
late() { # <标签> <毫秒> <期望的 tiles.matrix 行>
  rm -f "$OUT/$1.start"
  matrix "$1" latestore0 resolvecntl "$3" env GH_LATE="$OUT/$1.start" GH_LATE_MS="$2" GH_SLOW=50 "${QUICK[@]}"
  in_time "$1"
}
late late 2400 'SKIP info=corrupt .* again=corrupt sig=store0 bad=[a-z0-9/]+ left=.* fix=resolvecntl untried='
has late '^GPU tiles.fix.resolvecntl PASS info=clean cell=[a-z0-9]+ after=corrupt '
# 再晚就来不及了：那时不该还在开新的格（没碰上画错的，写 partial）。正好碰上了，修法和它的复查一样不能少
late later 3300 'SKIP info=(partial .* left=|corrupt .* again=corrupt .* fix=resolvecntl )'
has later '^GPU tiles.(matrix SKIP info=partial|fix.resolvecntl PASS info=clean cell=[a-z0-9]+ after=corrupt) '
# 崩了三次就不再试：修法一个也没试，不能写成 none
matrix untested store0,stcrash "" 'SKIP info=corrupt .* again=skip sig=store0 bad=base.* err=mixed/s8/s8keep left=d24s8/.* fix=untested$' "${SLOW[@]}"
matrix crash mxcrash "" 'SKIP info=failed .* err=mixed/clearatt$' "${SLOW[@]}"
has crash '^GPU tiles.clearatt SKIP info=crash signal=11'
has crash '^GPU tiles.burst PASS '
matrix timeout mxtimeout "" 'SKIP info=failed .* err=msaa$' "${SLOW[@]}"
has timeout '^GPU tiles.blend PASS '
matrix allhang gmemhang "" 'SKIP info=failed .* err=base/' "${QUICK[@]}"
in_time allhang
run matrix-vmbuf 0 '^GPU tiles.vmbuf PASS info=clean bins=1x2 ' 17 env GH_FAKE=none "${SLOW[@]}" --vmbuf
grep -q '^GPU tiles.other SKIP info=skip reason=vm' "$OUT/matrix-vmbuf.txt" || fail "matrix-vmbuf：虚拟机里不该找原厂驱动"
# 图里的内容（texels.h）：全对的，和注入的各种错。--glyph-only 就是 App 里「字形图五分钟」走的那条路
texels() { # <标签> <GH_FAKE> <GH_FIX> <期望的 tiles.texels 行> [参数…]
  local tag="texels-$1" f="$2" fix="$3" re="$4"
  shift 4
  run "$tag" 0 "^GPU tiles.texels $re" 5 env GH_FAKE="$f" ${fix:+GH_FIX="$fix"} "${HAL[@]}" --glyph-only --glyph-ms 12000 --other "$OUT/nothere.so" "$@"
}
hast() { grep -qE "$2" "$OUT/texels-$1.txt" || { fail "texels-$1：没有 /$2/"; cat "$OUT/texels-$1.txt" >&2; }; }
texels clean none "" 'PASS info=clean ok=6/6 ms=[0-9]+ beside=0 junk=clean$'
hast clean '^GPU tiles.layer PASS info=clean bins=1x2 frames=[0-9]+ '
hast clean '^GPU tiles.glyph PASS info=clean bins=1x2 frames=[0-9]+ ms=[0-9]+ uploads=[0-9]{4,}$'
hast clean '^GPU tiles.glyph.sysmem PASS info=clean frames='
run texels-asan 0 '^GPU tiles.texels SKIP info=corrupt ok=3/6 .* where=atlas bad=glyph/glyph.sysmem/glyph.alone fix=none' 5 env LD_PRELOAD="$(gcc -print-file-name=libasan.so) $OUT/fake.so" \
  GH_REAL="$LAVAPIPE" GH_FAKE=upshift ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$OUT/fake.so" --glyph-only --glyph-ms 40000 --other "$OUT/nothere.so"
! grep -qE 'AddressSanitizer|runtime error' "$OUT/texels-asan.err" || fail "texels-asan：$(grep -m1 -E 'AddressSanitizer|runtime error' "$OUT/texels-asan.err")"
# 丢一块、错开几个像素、采样读到上一次的：都要报，还要分得清是图坏了还是读的时候错
texels drop updrop a2dregs 'SKIP info=corrupt ok=3/6 .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem/glyph.alone fix=a2dregs$'
hast drop '^GPU tiles.glyph SKIP info=corrupt .* why=stale tex=r8 '
hast drop '^GPU tiles.retry.again SKIP info=corrupt .* hits=([3-9]|1[0-9]) runs='
hast drop '^GPU tiles.retry.a2dregs PASS info=clean .*cell=glyph frames=[0-9]+ .* hits=0 runs=[0-9]+ need=[0-9]+$'
texels shift upshift syncdraw 'SKIP info=corrupt ok=3/6 .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem/glyph.alone fix=sync$'
hast shift '^GPU tiles.glyph SKIP info=corrupt .* why=shift shift=\+3:\+0 '
texels late uplate "" 'SKIP info=corrupt ok=3/6 .* again=corrupt say=[a-z]+:[0-9]+ where=sample bad=glyph/glyph.sysmem/glyph.alone fix=none$'
hast late '^GPU tiles.glyph SKIP info=corrupt .* why=stale '
# 条外面被盖了一小块：不能说成采样错。只坏了 16x4 一小块，那里后一半才传：周围是对的，不能说成「还是旧内容」
texels spill spill "" 'SKIP info=corrupt ok=[3-5]/6 .* say=draw:[0-9]+ where=outside bad=glyph[a-z./]* fix=(none|untested|unsure)( untried=.*)?$'
hast spill '^GPU tiles.glyph SKIP info=corrupt .* where=outside bad=192 out=192 .* mode=strip( bare=[0-9/]+)?$'
texels half half "" 'SKIP info=corrupt ok=3/6 .* bad=glyph/glyph.sysmem/glyph.alone fix=none$'
hast half '^GPU tiles.glyph SKIP info=corrupt .* why=idle tex=r8 bad=64 part=64 .* mode=pause( bare=[0-9/]+)?$'
# 碰运气才出、什么开关都治不好的错：不能说哪个有用。每个进程的运气不同，但每次做都一样（GH_SEED）
luck() { # <标签> <环境变量…>：同 texels，结论里不许有 fix=<某个开关>
  rm -f "$OUT/luck.seed"
  run "texels-$1" 0 "$2" 5 env GH_SEED="$OUT/luck.seed" "${@:3}" "${HAL[@]}" --glyph-only --glyph-ms 12000 --other "$OUT/nothere.so"
}
luck rand '^GPU tiles.texels SKIP info=corrupt .* again=corrupt say=[a-z]+:[0-9]+ where=[a-z]+ bad=glyph.* fix=(none|untested)( untried=.*)?$' GH_FAKE=uprand GH_RAND=2500
luck rare '^GPU tiles.texels SKIP info=corrupt .* fix=(none|untested|unsure)( untried=.*)?$' GH_FAKE=uprand GH_RAND=12000
# 先坏过几次，后来自己好了：同样不能说换的开关有用。原样重跑一次也没再坏：写 unsure
luck cured '^GPU tiles.texels SKIP info=corrupt .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem/glyph.alone fix=(none|untested) untried=[a-z0-9/]+$' GH_FAKE=uponce GH_ONCE=8
luck once '^GPU tiles.texels SKIP info=corrupt .* again=clean say=wrote:[0-9]+ where=atlas bad=glyph[a-z./]* fix=unsure( untried=.*)?$' GH_FAKE=uponce GH_ONCE=2
# 用户截图里的样子：16x4、16x16 的坏块
# 大半屏坏：坏了当场查的，每一种毛病要落在该落的那一行（texels.h 的 tx_look；毛病见 fake-hal.c 的 big*）
big() { # <毛病> <期望的 say> <期望的 .look 行> [期望的第一行]
  run "texels-$1" 0 "^GPU tiles.texels SKIP info=corrupt .* say=$2:[0-9]+ where=" 5 env GH_FAKE="$1" "${HAL[@]}" --glyph-only --glyph-ms 12000 --other "$OUT/nothere.so"
  hast "$1" "^GPU tiles.hit1 SKIP info=corrupt cell=[a-z.]+ .* say=($2) ${4:-fence=ready wait=[0-9]+ head=ok tail=ok$}"
  hast "$1" "^GPU tiles.hit1.look SKIP $3$"
}
B=1866240 # 1296x1440：上面那一整块
R=row=1296/1296/1296 # 头一个坏的那一行：头一眼 / 马上重读 / 只刷这一行的 CPU 缓存以后
big bigwrote wrote "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=0 tails=ok/ok/ok/ok"
hast bigwrote "^GPU tiles.hit1.pix SKIP bad=$B up=$B low=0 rows=0-1439 map=0001ffff prev=0 zero=$B clear=0 bin=0 other=0 at=0:0 got=00000000 want=ff[0-9a-f]{6}$"
hast bigwrote '^GPU tiles.glyph SKIP info=corrupt .* hits=([23]) say=wrote:\1 where=screen .* pics=ok '
hast bigwrote '^GPU tiles.layer SKIP info=corrupt .* hits=([23]) say=wrote:\1 where=screen .* pics=ok '
# 坏得多：换的是写回、等待、缓存、插队那几样，不是压缩格式那几样；原样的不许把时间用完
run texels-bigtries 0 "^GPU tiles.texels SKIP info=corrupt .* again=corrupt " 5 env GH_BIG=3 GH_FAKE=bigwrote "${HAL[@]}" --glyph-only --glyph-ms 15000 --other "$OUT/nothere.so"
for t in sysmem storesync sleep hiprio; do hast bigtries "^GPU tiles.retry.$t (SKIP|PASS) .* frames=[1-9][0-9]* .* runs=[1-9]"; done
hast bigtries '^GPU tiles.retry.uncached SKIP info=skip .* reason=no_plain_memory$' # lavapipe 只有一种内存
! grep -q '^GPU tiles.retry.noubwc' "$OUT/texels-bigtries.txt" || fail "texels-bigtries：换错了选项"
big biglate late "first=$B $R now=[0-9]+ soon=[0-9]+ later=0 inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
C=$((B - 1296 - 48)) # 只刷了一行（刷的长度凑成 256 字节的整倍数，多带了 48 个像素），别的还是旧的
big bigcache cache "first=$B row=1296/1296/0 now=$C soon=$C later=$C inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
# 旧缓存被测试自己抄图挤掉了：马上就好，也不能说成「数据晚到」
big bigevict cache "first=$B row=1296/1296/0 now=0 soon=0 later=0 inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
big bigidle idle "first=$B $R now=$B soon=$B later=$B inval=$B idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
# GPU 抄出来是好的：抄完 CPU 看着还坏才是映射，也好了就是那一抄把它写到了内存
big bigmap map "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=0 cpu2=$B ref=same redraw=0 tails=ok/ok/ok/ok"
big bigflush flush "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
big bigcut cut "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=0 tails=no/no/no/no" 'fence=ready wait=[0-9]+ head=ok tail=no$'
big bigdraw draw "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=$B tails=ok/ok/ok/ok"
big bigref ref "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=diff redraw=0 tails=ok/ok/ok/ok"
big bigearly early 'first=[0-9]+ .* idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=no/.*/ok' 'fence=busy wait=[0-9]+ head=(ok|no) tail=no$'
# 只有不写标记的那些批坏：都落在 bare= 里。字形图不写标记的批里，三帧连着交的和只交一帧的都有，和写标记的一样
big bigbare '[a-z]+' "first=$B $R .*tails=none" 'fence=ready wait=[0-9]+ head=none tail=none$'
hast bigbare '^GPU tiles.glyph SKIP info=corrupt .* hits=([2-9]) .* bare=\1/[0-9]+$'
for t in 1 3; do hast bigbare "^GPU tiles.hit[1-6] SKIP info=corrupt cell=glyph .* batch=$t .* head=none"; done
# 第一个坏点在底色上，图也坏了：不能说图是好的
run texels-bigpics 0 '^GPU tiles.glyph SKIP info=corrupt .* where=screen .* pics=[1-9][0-9]* mode=' 5 env GH_FAKE=bigpics "${HAL[@]}" --glyph-only --glyph-ms 9000 --other "$OUT/nothere.so"
# 查到一半卡死：前面看到的照样要报，还要说停在哪一步
run texels-bighang 0 '^GPU tiles.texels SKIP info=corrupt ' 5 env GH_FAKE=bighang "${HAL[@]}" --glyph-only --glyph-ms 9000 --other "$OUT/nothere.so"
hast bighang '^GPU tiles.hit1 SKIP info=corrupt cell=layer .* say=unsure .* tail=ok cut_at=idle$'
hast bighang "^GPU tiles.hit1.pix SKIP bad=$B "
hast bighang "^GPU tiles.hit1.look SKIP first=$B $R now=$B soon=$B later=$B inval=$B idle=none gpu=none cpu2=none ref=none redraw=none tails=ok/ok/ok/none$"
hast bighang '^GPU tiles.layer SKIP info=corrupt .* then=(hang|skip)'
# 坏得稀，时间不够比几个开关：写明，时间拿去原样再跑
run texels-rare 0 '^GPU tiles.texels SKIP info=corrupt .* again=corrupt say=wrote:[0-9]+ where=screen bad=[a-z./]+ fix=untested untried=' 5 env GH_BIG=40 GH_FAKE=bigwrote "${HAL[@]}" --glyph-only --glyph-ms 16000 --other "$OUT/nothere.so"
hast rare '^GPU tiles.retry.hiprio SKIP info=skip cell=[a-z.]+ .* reason=too_rare$'
# 只坏一次：查得出，但只有一次；原样没再坏，不许说哪个选项有用
rm -f "$OUT/once.seed"
run texels-bigonce 0 '^GPU tiles.texels SKIP info=corrupt ok=5/6 .* again=clean say=wrote:1 where=screen bad=layer fix=unsure( untried=.*)?$' 5 env GH_SEED="$OUT/once.seed" GH_FAKE=bigonce \
  "${HAL[@]}" --glyph-only --glyph-ms 12000 --other "$OUT/nothere.so"
# 画面是对的，尾标记没到：不算坏，但要数出来
texels bigtail bigtail "" 'PASS info=clean ok=6/6 .* early=[1-9][0-9]* junk=clean$'
# 驱动没有写标记的扩展：照样查，说不出是早还是晚
texels nomarker biglate,nomarker "" 'SKIP info=corrupt .* say=healed:[0-9]+ where='
hast nomarker '^GPU tiles.hit1 SKIP .* head=none tail=none$'
# 虚拟机那边后两格的名字不一样
texels vmside none "" 'PASS info=clean ok=6/6 .* junk=clean$' --vmbuf
hast vmside '^GPU tiles.glyph.pause PASS info=clean bins=1x2 '

texels layer4 layer4 noubwc 'SKIP info=corrupt ok=3/6 .* again=corrupt say=[a-z]+:[0-9]+ where=layer bad=layer/layer.sysmem/layer.alone fix=noubwc$'
hast layer4 '^GPU tiles.layer SKIP info=corrupt .* where=layer grid=16x4 colors=3 '
texels layer16 layer16 "" 'SKIP info=corrupt .* where=layer bad=layer/layer.sysmem/layer.alone fix=none$'
hast layer16 '^GPU tiles.layer SKIP info=corrupt .* grid=16x16 '
texels layergm layergm "" 'SKIP info=corrupt ok=4/6 .* bad=layer/layer.alone fix=sysmem$'
# 反向试验只说明残值会不会弄坏，不算进结论；没压缩、没分块的不能说 clean
texels junk junkshift "" 'PASS info=clean ok=6/6 .* junk=corrupt( |$)'
texels noubwc noubwc "" 'SKIP info=partial ok=3/3 .* left=layer/layer.sysmem/layer.alone$'
texels sysmem nogmem "" 'SKIP info=partial ok=2/2 .* left=layer/glyph/layer.alone/glyph.alone$'
texels hang gmemhang "" 'SKIP info=failed ok=0/1 .* err=layer left=glyph/layer.sysmem/glyph.sysmem/layer.alone/glyph.alone$' --glyph-ms 2000
# 平时那一遍：和对照表合起来不超过它那 4.5 秒
run texels-default 0 '^GPU tiles.texels (PASS info=clean ok=4/4|SKIP info=partial|SKIP reason=time)' 14 env GH_FAKE=none "${HAL[@]}" --frames 5 --other "$LAVAPIPE"
awk '/^GPU tiles.(matrix|texels) /{ for (i = 4; i <= NF; i++) if ($i ~ /^ms=/) t += substr($i, 4) } END { exit t > 5200 }' "$OUT/texels-default.txt" || fail "texels-default：对照表加字形图超时"
unset GH_TURNIP
for a in "" "--frames 0 x.so" "x.so --frames" "x.so y.so" "x.so --what" "x.so --size 10x10"; do
  rc=0
  # shellcheck disable=SC2086
  "$OUT/gpu-hello" $a >"$OUT/usage.txt" 2>/dev/null || rc=$?
  [ "$rc" = 64 ] && [ ! -s "$OUT/usage.txt" ] || fail "参数「$a」：退出码 $rc，应为 64"
done
[ "$FAILED" = 0 ] && echo "全部通过" || echo "有失败" >&2
exit "$FAILED"
