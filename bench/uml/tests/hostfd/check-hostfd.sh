#!/bin/bash
# check-hostfd.sh - GPU 直通里和转发引擎无关的那几块的主机侧测试（docs/gpu-turnip.md 3.3 到 3.7），只在云端跑，
# 不开虚拟机、不碰设备：
#   devwin_test   冲刷客户机内存时绕开设备地址窗口（arch/um/include/shared/devwin.h）
#   gua_test      普通 mmap 选不进窗口、设备的映射只进窗口（arch/um/kernel/hostdev.c 里那一段原样抠出来）
#   mapmem_test   设备驱动不照 MAP_FIXED 给地址时，os_map_memory() 要报错（arch/um/os-Linux/process.c）
#   vmbuf_user_test  /dev/vmbuf 和渲染器的协议（arch/um/drivers/vmbuf_user.c），对面是假渲染器
#   vmbuf_interop_test  同一份 vmbuf_user.c，对面换成真的服务代码（android/gfx/vmbuf_server.cpp）
# 还比对 vmbuf_uapi.h 的两份（内核里一份、android/gpu/include 一份）是不是逐字相同。
#
# 用法：bash bench/uml/tests/hostfd/check-hostfd.sh [输出目录]      默认 mktemp -d
# 环境变量：KSRC=<内核源码树>  直接用这棵树里的源码；默认从 bench/uml/patches 里按顺序拼出来
#          ROUNDS=<n>  随机轮数（默认 300000）   SEEDS="1 2 3"  随机种子
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
FILES=(arch/um/drivers/vmbuf.h arch/um/drivers/vmbuf_user.c arch/um/drivers/vmbuf_uapi.h
	arch/um/include/shared/devwin.h arch/um/kernel/hostdev.c)
PROC=arch/um/os-Linux/process.c	# 上游就有的文件，单凭补丁拼不出来：要一棵树（KSRC，或 build.sh 的 .work/src）
echo "输出目录：$OUT"

# 1) 源码
if [ -n "${KSRC:-}" ]; then
	S="$KSRC"
else
	S="$(mktemp -d "$OUT/src.XXXXXX")"
	# 自成一个仓库：输出目录在别的仓库里时，git apply 会一声不响地什么都不做
	git init -q "$S"
	INC=()
	for f in "${FILES[@]}"; do INC+=("--include=$f"); done
	for p in "$REPO"/bench/uml/patches/[0-9]*.patch; do
		grep -qE "^diff --git a/($(IFS='|'; echo "${FILES[*]}")) " "$p" || continue
		(cd "$S" && git apply "${INC[@]}" "$p") || { echo "FAIL: 拼不上 $(basename "$p")" >&2; exit 1; }
	done
fi
for f in "${FILES[@]}"; do
	[ -s "$S/$f" ] || { echo "FAIL: 没有 $f（内核补丁还没导出？用 KSRC= 指一棵树）" >&2; exit 1; }
done
echo "ok: 源码来自 ${KSRC:-补丁}"

# 2) 两份 UAPI 头一样，大小和文档一致
cmp "$S/arch/um/drivers/vmbuf_uapi.h" "$REPO/android/gpu/include/vmbuf_uapi.h" ||
	{ echo "FAIL: vmbuf_uapi.h 两份不一样" >&2; exit 1; }
cat > "$OUT/uapi.c" <<'C'
#include <stddef.h>
#include "vmbuf_uapi.h"
_Static_assert(sizeof(struct vmbuf_buf) == 40 && offsetof(struct vmbuf_buf, modifier) == 24, "vmbuf_buf");
_Static_assert(sizeof(struct vmbuf_test) == 24 && offsetof(struct vmbuf_test, crc) == 16, "vmbuf_test");
_Static_assert(VMBUF_GET == 0xc0285601u && VMBUF_TEST_ALLOC == 0xc0185610u &&
	       VMBUF_TEST_CHECK == 0xc0185611u && VMBUF_TEST_FREE == 0xc0185612u, "ioctl");
C
gcc -std=c11 -Wall -Wextra -Werror -c -o "$OUT/uapi.o" -I"$REPO/android/gpu/include" "$OUT/uapi.c"
g++ -x c++ -Wall -Wextra -Werror -fsyntax-only "$REPO/android/gpu/include/vmbuf_uapi.h" 2>/dev/null ||
	{ echo "FAIL: vmbuf_uapi.h 不能给 C++ 用" >&2; exit 1; }
echo "ok: vmbuf_uapi.h 两份相同，大小和编号对，C 和 C++ 都能用"

# 3) 跑
sed -n '/^#ifdef CONFIG_UML_KGSLPT$/,/^#endif$/p' "$S/arch/um/kernel/hostdev.c" | sed '1d;$d' > "$OUT/hostdev_window.inc"
grep -q devwin_avoid "$OUT/hostdev_window.inc" || { echo "FAIL: hostdev.c 里找不到窗口那一段" >&2; exit 1; }
PSRC="${KSRC:-$REPO/bench/uml/.work/src}/$PROC"
MAPMEM=
if [ -s "$PSRC" ]; then
	sed -n '/^int os_map_memory(/,/^}$/p' "$PSRC" > "$OUT/mapmem.inc"
	grep -q MAP_FIXED "$OUT/mapmem.inc" || { echo "FAIL: process.c 里找不到 os_map_memory()" >&2; exit 1; }
	MAPMEM=1
else
	echo "跳过 mapmem_test：没有 $PSRC"
fi
CF=(-std=gnu11 -Wall -Wextra -Werror -g -I"$OUT" -I"$S/arch/um/include/shared" -I"$S/arch/um/drivers" -pthread)
build() { # build <程序名后缀> <选项...>
	local sfx=$1; shift
	gcc "${CF[@]}" "$@" -o "$OUT/devwin_test$sfx" "$HERE/devwin_test.c"
	gcc "${CF[@]}" "$@" -o "$OUT/gua_test$sfx" "$HERE/gua_test.c"
	[ -z "$MAPMEM" ] || gcc "${CF[@]}" -Wno-unused-parameter "$@" -o "$OUT/mapmem_test$sfx" "$HERE/mapmem_test.c"
	gcc "${CF[@]}" "$@" -o "$OUT/vmbuf_user_test$sfx" "$HERE/vmbuf_user_test.c" "$S/arch/um/drivers/vmbuf_user.c"
	gcc "${CF[@]}" "$@" -c -o "$OUT/vmbuf_user$sfx.o" "$S/arch/um/drivers/vmbuf_user.c"
	g++ -std=c++17 -Wall -Wextra -Werror -g -pthread -I"$S/arch/um/drivers" -I"$REPO/android/gfx" "$@" \
		-o "$OUT/vmbuf_interop_test$sfx" "$HERE/vmbuf_interop_test.cpp" \
		"$REPO/android/gfx/vmbuf_server.cpp" "$OUT/vmbuf_user$sfx.o"
}
build -san -O1 -fsanitize=address,undefined -fno-sanitize-recover=all
build -o2 -O2
# clang 也要能编（内核是它编的），警告算错
if command -v clang >/dev/null; then
	for f in "$HERE/devwin_test.c" "$HERE/gua_test.c" "$HERE/vmbuf_user_test.c" "$S/arch/um/drivers/vmbuf_user.c"; do
		clang "${CF[@]}" -Wno-gnu-variable-sized-type-not-at-end -fsyntax-only "$f"
	done
	echo "ok: clang 也能编"
else
	echo "跳过：没有 clang"
fi
export TMPDIR="${TMPDIR:-/tmp}" UBSAN_OPTIONS=print_stacktrace=1
for sfx in -san -o2; do
	for seed in ${SEEDS:-1 2 3}; do
		"$OUT/devwin_test$sfx" "$seed" "${ROUNDS:-300000}" | sed "s/^/[$sfx 种子 $seed] /"
		"$OUT/gua_test$sfx" "$seed" "${ROUNDS:-300000}" | sed "s/^/[$sfx 种子 $seed] /"
	done
	[ -z "$MAPMEM" ] || "$OUT/mapmem_test$sfx" | sed "s/^/[$sfx] /"
	"$OUT/vmbuf_user_test$sfx" | sed "s/^/[$sfx] /"
	"$OUT/vmbuf_interop_test$sfx" | sed "s/^/[$sfx] /"
done
echo "全部通过"
