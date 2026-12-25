#!/bin/bash
# check-ion.sh - host unit test of /dev/ion for Android 10 and 11 (patch 0127), cloud only: on which kernel command lines
# and writes to the parameter the device is there, and that it answers as the libion.so of those images expects.
# ion_compat.c and the heap below it are compiled unchanged, with the stand-in kernel of ../dmaheap. Never boots anything.
#
# usage: bash bench/uml/tests/ion/check-ion.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
F=drivers/dma-buf/heaps/ion_compat.c
[ -s "$S/$F" ] || { echo "FAIL: no $S/$F (KSRC= names a kernel tree)" >&2; exit 1; }
KSRC="$S" bash "$HERE/../dmaheap/check-dmaheap.sh" "$OUT"	# also leaves the headers and the heap in $OUT/inc
cp "$S/$F" "$OUT/inc/"
sed -n 's/^#include [<"]\(.*\)[>"]$/\1/p' "$OUT/inc/ion_compat.c" | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	[ -e "$OUT/inc/$h" ] || echo '#pragma once' > "$OUT/inc/$h"
done
CF=(-std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -Wno-unused-parameter -Wno-unused-function
    -DCONFIG_DMABUF_HEAPS -I"$OUT/inc" -I"$HERE/../dmaheap" -include "$HERE/../dmaheap/kshim.h")
gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/ion_test" \
	"$HERE/ion_test.c" "$HERE/ion.c" "$HERE/../dmaheap/heaps.c"
ASAN_OPTIONS=detect_leaks=0 "$OUT/ion_test"
