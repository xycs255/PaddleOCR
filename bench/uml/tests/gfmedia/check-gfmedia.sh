#!/bin/bash
# check-gfmedia.sh - host unit test of the guest's side of video decoding by the phone (patch 0211, GFPIPE_MEDIA), cloud only.
# The functions are cut out of goldfish_pipe_kern.c unchanged, goldfish_media.h is used as it is; gfmedia_test.c is the guest's programs on one
# end and the App on the other, with a real socket between them. What is covered is listed at the top of gfmedia_test.c. Then ways to break the
# driver, each of which must be noticed. Then both halves together (both_test.cpp): the driver, the renderer's android/gfx/mediadec.cpp and a program
# that writes and reads as the decoders of the emulator images do; only the phone's decoder is not real. Never boots anything; about six minutes.
#
# Not covered: the guest's decoders themselves, the phone's, vmalloc pages that a process has not mapped (../asblock).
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
echo "== both halves"
G="${GFX:-$HERE/../../../../android/gfx}"
mkdir -p "$OUT/both"
both() {  # where mediadec.cpp and mediaparse.h are, where cut.inc is, sanitizer, the test to run
	local d="$OUT/both"
	sed -n '/^bool writeAll2(/,/^}/p; /^bool readAll(/,/^}/p; /^class Conn {/,/^};/p' "$G/vmgfx.cpp" > "$d/conn.inc"
	gcc -std=gnu11 -g -O1 -w -DHZ=1000 -fsanitize=$3 -I"$2" -I"$S" -c "$HERE/both_guest.c" -o "$d/guest.o"
	g++ -std=c++20 -g -O1 -Wall -Wextra -Werror -Wno-unused-function -fsanitize=$3 -fno-sanitize-recover=all -I"$d" -I"$HERE" "$1/both_test.cpp" "$1/mediadec.cpp" "$d/guest.o" -pthread -o "$d/t"
	timeout 300 "$d/t" ${4:-}
}
mkdir -p "$OUT/app"
fresh() { cp "$G"/media{dec.h,dec.cpp,parse.h} "$OUT/app/"; sed "s|../../../../android/gfx/test/media_test.cpp|media_test.cpp|" "$HERE/both_test.cpp" > "$OUT/app/both_test.cpp"; sed 's|"../mediadec.h"|"mediadec.h"|' "$G/test/media_test.cpp" > "$OUT/app/media_test.cpp"; }
fresh
for san in address,undefined thread; do both "$OUT/app" "$OUT/good" $san; done
parted() {  # which test notices, a file of the renderer's, a sed script: the two do not mean the same any more
	fresh
	sed -i "$3" "$OUT/app/$2"
	! cmp -s "$OUT/app/$2" "$G/$2" || { echo "FAIL: nothing to break ($3)"; exit 1; }
	if both "$OUT/app" "$OUT/good" address $1 > "$OUT/app/out" 2>&1 || ! grep -q '^坏' "$OUT/app/out"; then tail -5 "$OUT/app/out"; echo "FAIL: goes unnoticed: $3"; exit 1; fi
	echo "ok: both_test fails with: $3"
}
parted layout mediaparse.h 's/kClosed = 5, kReply = 6/kClosed = 6, kReply = 5/'
parted playing mediaparse.h 's/uint32_t kind, file, codec, slot, op, size;/uint32_t kind, file, slot, codec, op, size;/'
parted playing mediadec.cpp 's/k <= 65536 - sizeof(Bytes);/k <= 32768;/'
parted memory mediadec.cpp 's/const uint64_t to = c.out + at;/const uint64_t to = c.out - 4096 + at;/'
parted nonsense mediadec.cpp 's/^    if (!w) return refuse(gen, id, c);/    if (!w) return;/'
parted life mediadec.cpp 's/kind == kClosed \&\& n == sizeof(Closed)/false/'
parted hung mediadec.h 's/job = 900/job = 9000/; s/fullWait = 300, startWait = 800/fullWait = 5000, startWait = 5000/'  # longer than the driver waits
echo "check-gfmedia: ok"
