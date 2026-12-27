#!/bin/bash
# check-asblock.sh - host unit test of GFPIPE_BLOCK (patch 0132) and GFPIPE_FETCH (0140), cloud only.
#   asblock: the bytes the host sends land in the right block of /dev/goldfish_address_space and nowhere else, a message
#            for a block that is gone or too small is skipped and the next one is still understood, and blocks may be given
#            back while they are being filled.
#   asfetch: the host gets the bytes it asks for, many at once and between the messages of other pipes; blocks given back
#            meanwhile, wrong offsets and lengths, both directions of the socket full, a slow host, one that goes away, and
#            vmalloc pages this process has not mapped yet: to the host without a fault, from it with a retry (0138).
#   gfxdirty: um_gfas_dirty= (0198, 0199), check-gfxdirty.sh, which can be run by itself.
# The functions are cut out of goldfish_pipe_kern.c and goldfish_pipe_user.c unchanged. Never boots anything.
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
fn() { sed -n "/$1/,/^}/p" "$K"; }
{ sed -n '/^struct goldfish_address_space_allocate_block {/,/^};/p' "$K"
  sed -n '/^#define GF_AS_PHYS_BASE/,/^static int gfas_open(/p' "$K" | sed '$d'
  sed -n '/^static int gfas_release(/,/^static long gfas_ping(/p' "$K" | sed '$d'
  fn '^static int gf_rx_skip('
  sed -n '/^struct gf_fetch {/,/^};/p' "$K"
  fn '^static int gf_rx_thread('
  fn '^static void gf_fetch_work(.*)$'; } > "$OUT/cut.inc"
[ "$(grep -c '^}$' "$OUT/cut.inc")" -ge 10 ] || { echo "FAIL: the functions are not all there" >&2; exit 1; }
CF=(-std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -I"$OUT" -I"$S" -pthread)
for san in address,undefined thread; do
	gcc "${CF[@]}" -fsanitize=$san -fno-sanitize-recover=all -o "$OUT/asblock_test" "$HERE/asblock_test.c"
	"$OUT/asblock_test"
done
# without the reference that gfpiped takes, the test must notice
mkdir -p "$OUT/neg" "$OUT/f"
noref='s/^\t\t\tkref_get(&b->ref);/\t\t\tkref_get(\&b->ref), b->ref.n--;/'
sed "$noref" "$OUT/cut.inc" > "$OUT/neg/cut.inc"
cmp -s "$OUT/cut.inc" "$OUT/neg/cut.inc" && { echo "FAIL: nothing to break"; exit 1; }
gcc "${CF[@]/#-I$OUT/-I$OUT/neg}" -fsanitize=address -o "$OUT/asblock_neg" "$HERE/asblock_test.c"
if "$OUT/asblock_neg" > "$OUT/neg.out" 2>&1; then echo "FAIL: a missing reference goes unnoticed"; exit 1; fi
grep -q 'heap-use-after-free\|double-free' "$OUT/neg.out" || { tail -5 "$OUT/neg.out"; exit 1; }
echo "ok: without the reference the test fails"

# asfetch: also the real reads and writes of the socket, and connecting
F="$OUT/f"
{ fn '^static int gf_rx_full('; fn '^static int gf_write_vmalloc('; fn '^static int gf_tx_full('; fn '^static int gf_tx('; cat "$OUT/cut.inc"; fn '^static int gf_connect('; } > "$F/cut.inc"
grep '^#define FETCH_CHUNK' "$K" > "$F/txdef.inc"
sed -n '/^#define GF_EFAULT_TRIES/,/^void gfpipe_user_close/p' "$S/goldfish_pipe_user.c" | sed '$d' > "$F/user.inc"
[ "$(cat "$F/cut.inc" "$F/user.inc" | grep -c '^}$')" -ge 20 ] || { echo "FAIL: the functions are not all there" >&2; exit 1; }
build() { gcc "${CF[@]/#-I$OUT/-I$1}" "${@:2}" -o "$1/asfetch_test" "$HERE/asfetch_test.c"; }
for san in "" -fsanitize=address,undefined -fsanitize=thread; do
	build "$F" $san ${san:+-fno-sanitize-recover=all}
	"$F/asfetch_test"
done
broken() {  # what, a sed script, the file it is for: with that broken the test must fail
	local d="$OUT/f-$1"
	rm -rf "$d"; mkdir "$d"; cp "$F"/*.inc "$d"
	sed -i "$2" "$d/$3"
	cmp -s "$F/$3" "$d/$3" && { echo "FAIL: nothing to break ($1)"; exit 1; }
	build "$d"
	if ASFETCH_WAIT=5 timeout 120 "$d/asfetch_test" > "$d/out" 2>&1; then echo "FAIL: goes unnoticed: $1"; exit 1; fi
	echo "ok: the test fails with: $1 ($(grep -m1 '^FAIL' "$d/out" || echo 'no message'))"
}
broken no-reference "$noref" cut.inc
broken answered-by-gfpiped 's/queue_work(system_dfl_wq, &f->work)/gf_fetch_work(\&f->work)/' cut.inc
broken sent-from-its-vmalloc-address 's/n = fetch && is_vmalloc_addr/n = !fetch \&\& is_vmalloc_addr/' cut.inc
broken no-retry-after-EFAULT 's/^\(#define GF_EFAULT_TRIES\).*/\1 0/' user.inc

# um_gfas_dirty= (0198, 0199)
[ ! -e "$S/../include/asm/um_gfas.h" ] || bash "$HERE/check-gfxdirty.sh" "$OUT/gfxdirty"
