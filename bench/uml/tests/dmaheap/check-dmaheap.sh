#!/bin/bash
# check-dmaheap.sh - host unit test of /dev/dma_heap/system (patch 0124), cloud only: which of the two heaps a kernel
# command line gives, and what the guest's own heap does with its pages. dma-heap.c, system_heap.c and dmaheap_kern.c are
# compiled unchanged, the two pieces of hostdev.c are cut out, against a small stand-in for the kernel (kshim.h).
# Never boots anything.
#
# usage: bash bench/uml/tests/dmaheap/check-dmaheap.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
FILES=(drivers/dma-buf/dma-heap.c drivers/dma-buf/heaps/system_heap.c arch/um/drivers/dmaheap_kern.c)
for f in "${FILES[@]}" arch/um/kernel/hostdev.c; do [ -s "$S/$f" ] || { echo "FAIL: no $S/$f (KSRC= names a kernel tree)" >&2; exit 1; }; done
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc"
for f in "${FILES[@]}"; do cp "$S/$f" "$OUT/inc/"; done
# the headers they include are empty here, kshim.h has what is needed; the ones with the interfaces are the real ones
sed -n 's/^#include [<"]\(.*\)[>"]$/\1/p' "$OUT"/inc/*.c | sort -u | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	case "$h" in
	linux/dma-heap.h) cp "$S/include/$h" "$OUT/inc/$h" ;;
	uapi/linux/dma-heap.h) cp "$S/include/$h" "$OUT/inc/$h" ;;
	*) echo '#pragma once' > "$OUT/inc/$h" ;;
	esac
done
echo '#include_next <linux/types.h>' > "$OUT/inc/linux/types.h"
{ sed -n '/^static int __init devwin_setup(/,/^early_param(/p' "$S/arch/um/kernel/hostdev.c"
  sed -n '/^#ifdef CONFIG_DMABUF_HEAPS$/,/^#endif$/p' "$S/arch/um/kernel/hostdev.c"; } > "$OUT/inc/hostdev.inc"
grep -q dma_heap_wanted "$OUT/inc/hostdev.inc" && grep -q early_param "$OUT/inc/hostdev.inc" ||
	{ echo "FAIL: hostdev.c has no dma_heap_wanted(), or no devwin_setup()" >&2; exit 1; }
CF=(-std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -Wno-unused-parameter -Wno-unused-function
    -DCONFIG_DMABUF_HEAPS -I"$OUT/inc" -I"$HERE" -include "$HERE/kshim.h")
gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/dmaheap_test" \
	"$HERE/dmaheap_test.c" "$HERE/heaps.c"
ASAN_OPTIONS=detect_leaks=0 "$OUT/dmaheap_test"
