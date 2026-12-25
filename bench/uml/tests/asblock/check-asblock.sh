#!/bin/bash
# check-asblock.sh - host unit test of GFPIPE_BLOCK (patch 0132), cloud only: the bytes the host sends land in the right
# block of /dev/goldfish_address_space and nowhere else, a message for a block that is gone or too small is skipped and
# the next one is still understood, and blocks may be given back while they are being filled.
# The functions are cut out of goldfish_pipe_kern.c unchanged. Never boots anything.
#
# usage: bash bench/uml/tests/asblock/check-asblock.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}/arch/um/drivers"
OUT="${1:-$(mktemp -d)}"; mkdir -p "$OUT"
[ -s "$S/goldfish_pipe_kern.c" ] || { echo "FAIL: no $S/goldfish_pipe_kern.c (KSRC= names a kernel tree)" >&2; exit 1; }
K="$S/goldfish_pipe_kern.c"
{ sed -n '/^struct goldfish_address_space_allocate_block {/,/^};/p' "$K"
  sed -n '/^#define GF_AS_PHYS_BASE/,/^static int gfas_open(/p' "$K" | sed '$d'
  sed -n '/^static int gfas_release(/,/^static long gfas_ping(/p' "$K" | sed '$d'
  sed -n '/^static int gf_rx_skip(/,/^}/p' "$K"
  sed -n '/^static int gf_rx_thread(/,/^}/p' "$K"; } > "$OUT/cut.inc"
[ "$(grep -c '^}$' "$OUT/cut.inc")" -ge 9 ] || { echo "FAIL: the functions are not all there" >&2; exit 1; }
CF=(-std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -I"$OUT" -I"$S" -pthread)
for san in address,undefined thread; do
	gcc "${CF[@]}" -fsanitize=$san -fno-sanitize-recover=all -o "$OUT/asblock_test" "$HERE/asblock_test.c"
	"$OUT/asblock_test"
done
# without the reference that gfpiped takes, the test must notice
sed 's/^\t\t\tkref_get(&b->ref);/\t\t\tkref_get(\&b->ref), b->ref.n--;/' "$OUT/cut.inc" > "$OUT/cut2.inc"
cmp -s "$OUT/cut.inc" "$OUT/cut2.inc" && { echo "FAIL: nothing to break"; exit 1; }
mkdir -p "$OUT/neg"; mv "$OUT/cut2.inc" "$OUT/neg/cut.inc"
gcc "${CF[@]/#-I$OUT/-I$OUT/neg}" -fsanitize=address -o "$OUT/asblock_neg" "$HERE/asblock_test.c"
if "$OUT/asblock_neg" > "$OUT/neg.out" 2>&1; then echo "FAIL: a missing reference goes unnoticed"; exit 1; fi
grep -q 'heap-use-after-free\|double-free' "$OUT/neg.out" || { tail -5 "$OUT/neg.out"; exit 1; }
echo "ok: without the reference the test fails"
