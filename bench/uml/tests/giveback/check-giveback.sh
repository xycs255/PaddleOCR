#!/bin/bash
# check-giveback.sh - host unit test of /proc/um_give_back (patch 0128), cloud only: pages in use keep their contents,
# freed ones read as zero in every process after the hole, the number of mappings stays, limits and errors, free pages
# before the cache and a slow drop of it, and processes that allocate and free while holes are punched.
# mm/um_give_back.c is compiled unchanged and the system calls are cut out of os-Linux/file.c, against a small buddy
# allocator over a real memfd (kshim.h). The page cache itself is not in it. Never boots anything.
#
# usage: bash bench/uml/tests/giveback/check-giveback.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        RACE_MS=<how long the race runs>, default 3000
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
for f in mm/um_give_back.c arch/um/os-Linux/file.c; do [ -s "$S/$f" ] || { echo "FAIL: no $S/$f (KSRC= names a kernel tree)" >&2; exit 1; }; done
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc"
cp "$S/mm/um_give_back.c" "$OUT/inc/"
# the headers it includes are empty here, kshim.h has what is needed
sed -n 's/^#include [<"]\(.*\)[>"]$/\1/p' "$OUT/inc/um_give_back.c" | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	echo '#pragma once' > "$OUT/inc/$h"
done
# the small steps for um_mem_flow.c, on trees that have them
STEP=(); if [ -s "$S/mm/um_mem.h" ]; then cp "$S/mm/um_mem.h" "$OUT/inc/"; STEP=(-DHAVE_STEP); fi
if grep -q um_hold_pages "$S/mm/um_give_back.c"; then STEP+=(-DHAVE_HOLD); fi
{ sed -n '/^long long os_seek_data(/,/^}/p' "$S/arch/um/os-Linux/file.c"
  sed -n '/^int os_falloc_punch(/,/^}/p' "$S/arch/um/os-Linux/file.c"; } > "$OUT/inc/oscalls.inc"
[ "$(grep -c '^}' "$OUT/inc/oscalls.inc")" = 2 ] || { echo "FAIL: file.c has no os_seek_data() or os_falloc_punch()" >&2; exit 1; }
printf '#include "kshim.h"\n#include <linux/falloc.h>\n#define fallocate test_fallocate\n#include "oscalls.inc"\n' > "$OUT/oscalls.c"
CF=("${STEP[@]}" -std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-unused-function -I"$OUT/inc" -I"$HERE" -include "$HERE/kshim.h")
gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -pthread -o "$OUT/giveback_test" "$HERE/giveback_test.c" "$OUT/oscalls.c"
ASAN_OPTIONS=detect_leaks=0 "$OUT/giveback_test" "${RACE_MS:-3000}"
# the race test must notice blocks that are not taken off the lists first
gcc "${CF[@]}" -DBROKEN_ISOLATE -pthread -o "$OUT/giveback_neg" "$HERE/giveback_test.c" "$OUT/oscalls.c"
# whether a page is lost is a matter of luck: on a busy machine one second was not always enough, so it gets several
seen=0
for _ in 1 2 3 4 5 6; do
	"$OUT/giveback_neg" 1000 > "$OUT/neg.out" 2>&1 && continue
	grep -q 'FAIL.*sh->lost' "$OUT/neg.out" && { seen=1; break; }
done
if [ $seen = 0 ]; then
	tail -5 "$OUT/neg.out"; echo "FAIL: the race test does not see pages that are lost"; exit 1
fi
if [ ${#STEP[@]} -gt 0 ]; then
	# a step that forgets the floor, and one that leaves its small order behind for the next request
	# the same with um_file_order= in the kernel (merged trees), and versions that take the counters' word for it,
	# do not see that the cache gave nothing, or ask the multi-gen LRU
	CF+=(-DUM_FILE_ORDER_MAX=5U)
	gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -pthread -o "$OUT/giveback_large" "$HERE/giveback_test.c" "$OUT/oscalls.c"
	ASAN_OPTIONS=detect_leaks=0 "$OUT/giveback_large" 0
	n=0
	HOLD=(); case " ${STEP[*]} " in *HAVE_HOLD*) HOLD=('s/ - READ_ONCE(um_hold_pages)//' 's/^\tgb.given = was;$//' 's/gb_punch(fd, pfn, pfn + nr, nr)/0/');; esac
	for m in 's/cache > s->floor ? cache - s->floor : 0/cache/' 's/^\tgb_order = GB_ORDER;$//' \
		's/file = min(file, gb_loose());/(void)gb_loose();/' 's/file && (um_file_order || um_file_order_rw)/file/' 's/!folio_mapped(folio) \&\&//' 's/!folio_test_unevictable(folio) \&\& //' \
		${HOLD[@]+"${HOLD[@]}"} 's/s->dry = !gb.dropped;//' 's/cache >= SWAP_CLUSTER_MAX && lru_gen_enabled()/0/' 's/cache && lru_gen_enabled()/0/' 's/s->ms, true)/s->ms, false)/'; do
		n=$((n + 1))
		sed "$m" "$S/mm/um_give_back.c" > "$OUT/inc/um_give_back.c"
		cmp -s "$S/mm/um_give_back.c" "$OUT/inc/um_give_back.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
		gcc "${CF[@]}" -pthread -o "$OUT/giveback_neg" "$HERE/giveback_test.c" "$OUT/oscalls.c"
		"$OUT/giveback_neg" 0 > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
		grep -q '^FAIL.*giveback_test.c' "$OUT/neg.out" || { echo "FAIL: broke in another way: $m"; exit 1; }
	done
	echo "ok: $n broken steps are noticed"
fi
echo "ok: a version that does not isolate the blocks loses pages, and the race test says so"
