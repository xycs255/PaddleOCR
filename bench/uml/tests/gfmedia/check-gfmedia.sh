#!/bin/bash
# check-gfmedia.sh - host unit test of the guest's side of video decoding by the phone (patch 0211, GFPIPE_MEDIA), cloud only.
# The functions are cut out of goldfish_pipe_kern.c unchanged, goldfish_media.h is used as it is; gfmedia_test.c is the guest's programs on one
# end and the App on the other, with a real socket between them. What is covered is listed at the top of gfmedia_test.c. Then ways to break the
# driver, each of which must be noticed. Never boots anything; half a minute.
#
# Not covered: the guest's decoders themselves, the renderer (it has its own tests), vmalloc pages that a process has not mapped (../asblock).
#
# usage: bash bench/uml/tests/gfmedia/check-gfmedia.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um/drivers"
K="$S/goldfish_pipe_kern.c"
[ -s "$S/goldfish_media.h" ] || { echo "FAIL: no $S/goldfish_media.h (KSRC= names a kernel tree with 0211)" >&2; exit 1; }
[ -n "${1:-}" ] && OUT="$1" || { OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; }
mkdir -p "$OUT/good"
fn() { sed -n "/^$1/,/^}/p" "$K"; }
{ fn 'static int gf_rx_full('; fn 'static int gf_rx_skip('; fn 'static int gf_tx_full('; fn 'static int gf_tx('
  sed -n '/^struct goldfish_address_space_allocate_block {/,/^ \* um_gfas_dirty=1 (the default/p' "$K" | sed '$d' | sed '$d'
  sed -n '/^struct gf_fetch {/,/^};/p' "$K"
  fn 'static int gf_rx_thread('; } > "$OUT/good/cut.inc"
[ "$(grep -c '^}$' "$OUT/good/cut.inc")" -ge 25 ] || { echo "FAIL: the functions are not all there" >&2; exit 1; }
# both ends agree: the App looks for this line
grep -q 'pr_info("goldfish_pipe: media ready, codecs 0x%x\\n", gf_media_codecs);' "$K" || { echo "FAIL: the line the App waits for"; exit 1; }
build() { gcc -std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-unused-function -Wno-unused-variable -Wno-unused-value -Wno-format -I"$1" -I"$S" -pthread "${@:2}" -o "$1/t" "$HERE/gfmedia_test.c"; }
for san in address,undefined "thread -DHZ=500"; do
	build "$OUT/good" -fsanitize=$san -fno-sanitize-recover=all
	timeout 300 "$OUT/good/t"
done
broken() {  # what, a sed script: with that broken the test must fail
	local d="$OUT/$1"
	mkdir -p "$d"
	sed "$2" "$OUT/good/cut.inc" > "$d/cut.inc"
	cmp -s "$OUT/good/cut.inc" "$d/cut.inc" && { echo "FAIL: nothing to break ($1)"; exit 1; }
	build "$d" -fsanitize=address
	if timeout 60 "$d/t" > "$d/out" 2>&1; then echo "FAIL: goes unnoticed: $1"; exit 1; fi
	echo "ok: the test fails with: $1 ($(grep -m1 'FAIL\|ERROR: Addr' "$d/out" | cut -c1-120 || echo 'stuck'))"
}
broken gralloc-taken-for-a-decoder 's/ && b->size == GFMEDIA_BLOCK//'
broken first-ping-forgotten 's/^\tif (READ_ONCE(f->other))$/\tif (0)/'
broken no-reference-to-the-block '/^static int gf_media_select/,/^}/s/kref_get(&b->ref);/;/'
broken lengths-believed 's/if (!gfmedia_stream(&c, b->size))/if (gfmedia_stream(\&c, ~0ull >> 1), 0)/'
broken nobody-told-when-killed 's/gf_tx(r.id, GFPIPE_MEDIA, &cancel, sizeof(cancel));/;/'
broken left-on-the-list 's/^\tlist_del(&r.link);/\t;/'
broken asleep-when-the-App-is-gone '/^static void gf_media_dead/,/^}/s/complete(&r->done);/;/'
broken one-silent-decoder-stops-it-for-good 's/c.op != GFMEDIA_INIT \&\& //'
echo "check-gfmedia: ok"
