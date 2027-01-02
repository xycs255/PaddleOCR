#!/bin/bash
# check-stackwin.sh - host unit test of um_stackwin=1 (entry stacks and host TLS in a sparse file), cloud only: arch/um/kernel/stackwin.c as it
# is, without its #includes, over the real arch/um/os-Linux/stackwin.c, real files and processes. Then ways to break them, each of which must be
# noticed. Never boots anything. How clones use the slots is ../stackpool's.
#
# Not covered: pages that the host has swapped out (this computer has no swap), arm64's signal frames, what it costs on a phone.
#
# usage: bash bench/uml/tests/stackwin/check-stackwin.sh [outdir]     (default: a mktemp -d); half a minute, some 300 MB of memory
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um"
[ -n "${1:-}" ] && OUT="$1" || { OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; }
mkdir -p "$OUT/ok"
grep -v '^#include' "$S/kernel/stackwin.c" > "$OUT/ok/cut.inc"
grep -v '^#include' "$S/include/asm/um_stackwin.h" > "$OUT/ok/um_stackwin.h"
cp "$S/os-Linux/stackwin.c" "$S/include/shared/stackwin_host.h" "$OUT/ok/"
build() { gcc -std=gnu11 -O2 -Wall -Wextra -Werror -Wno-unused -Wno-sign-compare -Wno-format-truncation -I"$OUT/$1" -pthread -o "$OUT/$1/t" "$HERE/stackwin_test.c" "$OUT/$1/stackwin.c"; }
build ok
timeout 120 "$OUT/ok/t"
bad=0
b() { # b <name> <file> <sed script>
	cp -r "$OUT/ok" "$OUT/$1"
	sed -i "$3" "$OUT/$1/$2"
	cmp -s "$OUT/ok/$2" "$OUT/$1/$2" && { echo "FAIL: '$1' changes nothing"; bad=1; return; }
	build "$1" || { bad=1; return; }
	if timeout 120 "$OUT/$1/t" > "$OUT/$1/log" 2>&1; then echo "FAIL: '$1' is not noticed"; bad=1; return; fi
	echo "ok: noticed, $1: $(grep -am1 FAIL "$OUT/$1/log" | cut -c1-120 || echo "stuck or crashed")"
	rm -rf "${OUT:?}/$1"
}
b tls-not-cleared cut.inc 's/^\tos_stackwin_zero(sw_fd.*//'
b state-not-cleared cut.inc 's/^\tmemset(um_stackwin_entry(slot), 0, PAGE_SIZE);//'
b cleared-by-filling stackwin.c 's/^\t\tat = os_stackwin_data(fd, from);/\t\tat = from;/'
b only-its-first-page stackwin.c 's/^\t\tfrom = at + page;/\t\treturn;/'
b holes-are-the-end stackwin.c 's/if (at == -ENXIO || at >= (long) to)/if (at == -ENXIO || at != from)/'
b free-before-the-punch cut.inc 's/^\t\t\tbitmap_clear(sw_full, from, to - from);/&bitmap_clear(sw_taken, from, to - from);/'
b no-punch-no-clearing cut.inc 's/^\t\t\t\tsw_clean(i);/\t\t\t\t;/'
b never-free-again cut.inc 's/^\t\tsw_low = min(sw_low, from);//'
b all-are-kept cut.inc 's/^#define SW_KEEP.*/#define SW_KEEP 4096/'
b one-by-one cut.inc 's/^\t\tto = find_next_zero_bit.*/\t\tto = from + 1;/'
b no-lock cut.inc 's/spin_\(un\)\?lock(&sw_lock);/;/'
b top-not-there cut.inc 's/^#define SW_TOUCH.*/#define SW_TOUCH 0/'
b vmalloc-over-it cut.inc 's/^\tum_vmalloc_end = base - SZ_2M;//'
b over-what-is-there stackwin.c 's/MAP_SHARED | MAP_FIXED_NOREPLACE/MAP_SHARED | MAP_FIXED/'
[ $bad = 0 ] || exit 1
echo "all stackwin checks passed"
