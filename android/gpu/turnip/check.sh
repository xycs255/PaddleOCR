#!/bin/bash
# GPU 直通客户机一侧（Turnip 补丁、gpu-hello）的云端自检：只编译、在 x86 上跑，不开虚拟机。
#   1) kgsl 同步对象（patches/0002 里的 tu_kgsl_sync.h）：假 ioctl / poll 跑合并、等待、导出，对结果、fd 不漏不重复关
#   2) u_gralloc_vm（patches/0001）：假 /dev/vmbuf，合法句柄和各种坏句柄、坏回答
#   3) gpu-hello：在 lavapipe 上真的画、真的核对；再逐个注入错误，看它是不是在该报的那一步报 FAIL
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
CF=(-g -O1 -Wall -Wno-unused-function -DHAVE_PTHREAD -DHAVE_STRUCT_TIMESPEC -DHAVE_TIMESPEC_GET -DHAVE_ENDIAN_H -I"$M/include" -I"$M/src")
SAN=(-fsanitize=address,undefined -fno-sanitize-recover=undefined)

# ---------- 1) 同步对象 ----------
g++ -std=c++20 "${CF[@]}" "${SAN[@]}" -I"$M/src/freedreno/vulkan" -o "$OUT/kgsl-sync-test" "$HERE/test/kgsl-sync-test.cc" -lpthread
"$OUT/kgsl-sync-test" 2>"$OUT/sync.err" && ok kgsl-sync-test || { fail kgsl-sync-test; tail -20 "$OUT/sync.err" >&2; }

# ---------- 2) u_gralloc_vm ----------
gcc -std=gnu11 -D_GNU_SOURCE "${CF[@]}" "${SAN[@]}" -I"$M/include/android_stub" -o "$OUT/u-gralloc-vm-test" \
  "$HERE/test/u-gralloc-vm-test.c" "$M/src/util/u_gralloc/u_gralloc_internal.c" -ldl
"$OUT/u-gralloc-vm-test" 2>"$OUT/gralloc.err" && ok u-gralloc-vm-test || { fail u-gralloc-vm-test; tail -20 "$OUT/gralloc.err" >&2; }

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

LINE='^GPU (load|instance|device|info|clear|triangle|compute|fence|syncmerge|stress|tiles|cb\.import|cb\.render|cb\.check|tiles\.gmem) (PASS|FAIL|SKIP)( [a-z_0-9.]+=[A-Za-z0-9_.:/+-]*)+$'
# 每行格式、长度，末行 done 且计数对得上
check_format() { # <输出> <标签> <步骤数>
  local bad p f s
  bad="$(grep -vE "$LINE|^GPU done " "$1" || true)"
  [ -z "$bad" ] || fail "$2：格式不对：$bad"
  awk 'length($0) > 199 { exit 1 }' "$1" || fail "$2：有超长行"
  p=$(grep -cE '^GPU [a-z.]+ PASS' "$1" || true); f=$(grep -cE '^GPU [a-z.]+ FAIL' "$1" || true); s=$(grep -cE '^GPU [a-z.]+ SKIP' "$1" || true)
  [ "$(tail -1 "$1")" = "GPU done pass=$p fail=$f skip=$s" ] || fail "$2：done 行不对：$(tail -1 "$1")"
  [ $((p + f + s)) = "$3" ] || fail "$2：步骤数 $((p + f + s))，应为 $3"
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
FULL=(env LD_PRELOAD="$OUT/fake.so" GH_REAL="$LAVAPIPE" "$OUT/gpu-hello" "$OUT/fake.so" --vmbuf --frames 30 --timeout 10)
fault() { local f="$1"; shift; run "fault-$f" "$1" "$2" 15 env GH_FAKE="$f" "${FULL[@]}"; }

run lavapipe 0 "" 12 env ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$LAVAPIPE" --frames 30
run full 0 "" 15 "${FULL[@]}"
grep -q '^GPU cb.import PASS .*as=image' "$OUT/full.txt" || fail "full：没走线性图导入"
fault nomodifier 0 '^GPU cb.import PASS .*as=buffer'
run no-such-file 1 '^GPU load FAIL err=.*' 12 "$OUT/gpu-hello" "$OUT/nothere.so"
run not-a-driver 1 '^GPU load FAIL err=no_entry_point' 15 "$OUT/gpu-hello" "$OUT/empty.so" --vmbuf
run not-elf 1 '^GPU load FAIL err=.*' 12 "$OUT/gpu-hello" "$HERE/check.sh"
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
run gmem-over-sysmem 0 "^GPU tiles.gmem SKIP info=corrupt .*$WRONG" 15 env GH_FAKE=gmemstrips TU_DEBUG=sysmem,noubwc "${FULL[@]}"
run no-gmem 0 '^GPU tiles.gmem SKIP reason=not_asked' 15 env GH_FAKE=gmemstrips "${FULL[@]}" --no-gmem
unset GH_TURNIP
for a in "" "--frames 0 x.so" "x.so --frames" "x.so y.so" "x.so --what" "x.so --size 10x10"; do
  rc=0
  # shellcheck disable=SC2086
  "$OUT/gpu-hello" $a >"$OUT/usage.txt" 2>/dev/null || rc=$?
  [ "$rc" = 64 ] && [ ! -s "$OUT/usage.txt" ] || fail "参数「$a」：退出码 $rc，应为 64"
done
[ "$FAILED" = 0 ] && echo "全部通过" || echo "有失败" >&2
exit "$FAILED"
