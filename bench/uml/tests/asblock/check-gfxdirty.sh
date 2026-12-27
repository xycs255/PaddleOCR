#!/bin/bash
# check-gfxdirty.sh - host unit test of um_gfas_dirty= (patches 0206 and 0207), cloud only: graphics buffers are writable in the host as
#   soon as they are mapped, so writing one takes no fault. gfxdirty_test.c says what is real and what is not. Fixed cases (a frame of
#   1080p with and without it, read-only, private, mprotect(), past the end, no page table to be had, fork(), the counters), then
#   random mappings, writes, forks, flushes and unmappings with every page, reference and right checked against a model, then the code
#   broken in one place at a time (MUT in gfxdirty_cut.py): each must be noticed.
# Not covered: several CPUs, the phone's kernel, what the graphics HALs do with it.
#
# usage: bash bench/uml/tests/asblock/check-gfxdirty.sh [outdir]     (default: a mktemp -d); about a minute
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on; RUN_MS=how long each seed runs, 2000
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; MS="${RUN_MS:-2000}"
[ -s "$S/arch/um/include/asm/um_gfas.h" ] || { echo "FAIL: $S is without patch 0207 (KSRC= names a kernel tree)" >&2; exit 1; }
build() {
	mkdir -p "$OUT/$1"
	python3 -I "$HERE/gfxdirty_cut.py" "$S" "$OUT/$1" ${2:-}
	gcc -std=gnu11 -O1 -g -Wall -Wextra -Werror -Wno-unused -Wno-unused-parameter -Wno-sign-compare -Wno-format ${SAN:-} \
		-I"$OUT/$1" -I"$S/arch/um/drivers" -o "$OUT/$1/t" "$HERE/gfxdirty_test.c" -lpthread
}
bad=0
build real
timeout 60 "$OUT/real/t" cases || bad=1
for s in 1 2 3 4 5; do timeout 100 "$OUT/real/t" fuzz "$MS" $s || bad=1; done
SAN="-fsanitize=undefined -fno-sanitize-recover=all" build ubsan
timeout 60 "$OUT/ubsan/t" cases > /dev/null && timeout 100 "$OUT/ubsan/t" fuzz "$MS" 6 || bad=1
while read -r m; do
	[ -n "$m" ] || continue
	build "$m" "$m"
	c=$(timeout 60 "$OUT/$m/t" cases 2>&1 | grep -m1 '^FAIL' || true)
	f=$(timeout 100 "$OUT/$m/t" fuzz $((2 * MS)) 1 2>&1 | grep -m1 '^FAIL' || true)
	[ -n "$c$f" ] && echo "noticed: $m: ${c:-(cases do not)} | ${f:-(random runs do not)}" || { echo "BAD: $m not noticed"; bad=1; }
	rm -rf "${OUT:?}/$m"
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "gfxdirty: all good" || { echo "gfxdirty: something is wrong"; exit 1; }
