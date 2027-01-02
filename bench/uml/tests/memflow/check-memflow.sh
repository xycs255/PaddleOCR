#!/bin/bash
# check-memflow.sh - host unit test of um_mem_flow= (mm/um_mem_flow.c), cloud only: which lines of the App's file count,
# that a request is done once and within its share of the time, that a new one drops the old one, when it ends, and that
# the answer has the names that the App reads (MemPlan.java). The memory itself is in ../giveback. And um_mem_hold= (mm/um_mem_hold.c):
# how large the guest is, and what is squeezed when (hold_test.c). Never boots anything.
#
# usage: KSRC=<kernel tree> bash bench/uml/tests/memflow/check-memflow.sh [outdir]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/mm/um_mem_flow.c" ] || { echo "FAIL: no $S/mm/um_mem_flow.c (KSRC= names a kernel tree)" >&2; exit 1; }
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc"
cp "$S/mm/um_mem_flow.c" "$OUT/inc/"
sed -n 's/^#include [<"]\(.*\)[>"]$/\1/p' "$OUT/inc/um_mem_flow.c" | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"; echo '#pragma once' > "$OUT/inc/$h"; done
cp "$S/mm/um_mem.h" "$OUT/inc/"
CF=(-std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-unused-function -I"$OUT/inc" -I"$HERE" -include "$HERE/fshim.h")
gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/t" "$HERE/memflow_test.c"
ASAN_OPTIONS=detect_leaks=0 "$OUT/t" | tee "$OUT/out" | grep -v '^LINE'
# with a compressed swap the numbers add up only with this one
grep -q "^ANSWER.* zs=375 " "$OUT/out" || { echo "FAIL: no zs= in the answer"; exit 1; }
# the App reads these names
J="$REPO/bench/android/app/src/main/java/com/xycs/vmbench/MemPlan.java"
if [ -s "$J" ]; then
	for k in $(sed -n 's/.*KEYS = "\([^"]*\)".*/\1/p' "$J"); do
		grep -q "^ANSWER.* $k=[0-9]" "$OUT/out" || { echo "FAIL: MemPlan.java reads $k=, the kernel does not say it"; exit 1; }; done
fi
n=0
while IFS= read -r m; do
	sed "$m" "$S/mm/um_mem_flow.c" > "$OUT/inc/um_mem_flow.c"
	cmp -s "$S/mm/um_mem_flow.c" "$OUT/inc/um_mem_flow.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
	gcc "${CF[@]}" -Wno-error -o "$OUT/neg" "$HERE/memflow_test.c"
	timeout 10 "$OUT/neg" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	n=$((n + 1))
done <<'M'
s/end != a->seq || !a->seq/!a->seq/
s/ || a.seq == j->ask.seq//
s/ms \* (100 - duty) \/ duty/0/
s/j->steps >= FLOW_STEPS || //
s/\.want = want - j->given/.want = want/
s/if (err == -EBUSY)/if (0)/
s/tell |= !j.busy/tell |= 0/
s/j->ask.floor = UINT_MAX/j->steps += 0/
s/if (strcmp(j->end, "lru_gen"))/if (1)/
s/if (a.sized) {/if (0) {/
s/if (a.sized) {/if (1) {/
s/ms ? max(j.ask.duty, 10U) : 90/90/
s/ && j.waited < FLOW_WAIT_MS//
s/j.busy && um_hold_hand()/0/
M
echo "ok: $n broken versions are noticed"

# the size of the guest, and squeezing
cp "$S/mm/um_mem_hold.c" "$OUT/inc/"
sed -n 's/^#include [<"]\(.*\)[>"]$/\1/p' "$OUT/inc/um_mem_hold.c" | while read -r h; do
	[ "$h" = um_mem.h ] || { mkdir -p "$OUT/inc/$(dirname "$h")"; echo '#pragma once' > "$OUT/inc/$h"; }; done
HF=(-std=gnu11 -g -O1 -Wall -Wno-unused-variable -I"$OUT/inc" -I"$HERE" -include "$HERE/hshim.h")
gcc "${HF[@]}" -Werror -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/hold" "$HERE/hold_test.c"
ASAN_OPTIONS=detect_leaks=0 "$OUT/hold"
n=0
while IFS= read -r m; do
	sed "$m" "$S/mm/um_mem_hold.c" > "$OUT/inc/um_mem_hold.c"
	cmp -s "$S/mm/um_mem_hold.c" "$OUT/inc/um_mem_hold.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
	gcc "${HF[@]}" -w -o "$OUT/hold_neg" "$HERE/hold_test.c"
	timeout 10 "$OUT/hold_neg" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	n=$((n + 1))
done <<'M'
s/ && nr_free_pages() >= keep + (1UL << order)//
s/(GFP_HIGHUSER_MOVABLE & ~__GFP_RECLAIM)/GFP_HIGHUSER_MOVABLE/
s/(have - aim < (1UL << HOLD_ORDER))/(0)/
s/min(have - aim, HOLD_FREE)/have - aim/
s/hold_dry = HOLD_DRY;/;/
s/cache > n && //
s/rate && total_swap_pages > 0/rate/
s/swap \* 10 <= total_swap_pages \* (10 - HOT_PART)/0/
s/hand() && free > low_pages() + MB_TO_PAGES(16UL)/hand()/
s/hand() && free > low_pages() + MB_TO_PAGES(16UL)/0/
s/back > HOT_LEAST && back > out \/ 4/0/
s/gone = swapped_out()/gone = sum.squeezed/
s/VALVE_MOST\tMB_TO_PAGES(256UL)/VALVE_MOST\tMB_TO_PAGES(512UL)/
s/hot.slow = 0;/;/
s/free >= VALVE_LOW || /0 || /
s/um_hold_pages + VALVE_MOST > aim/1/
s/goal += min(aim - have, HOLD_AHEAD)/goal += 0/
s/ && ktime_ms_delta(ktime_get(), t0) < SQ_WORK_MS//
s/ && sq_seen < anon;/ \&\& 0;/
s/ && sq_seen < anon;/;/
s/ || sq_barren > anon + anon \/ 2//
s/ - min(sq_barren, n \* 8)//
s/free <= goal \/ 2 ? rate :/1 ? rate :/
s/		__free_pages(page, order);\r*$/		;/
s/left-- > 0/1/
M
echo "ok: $n broken ways to hold and to squeeze are noticed"

# what a small step may do to the lists (mm/vmscan.c): no slab, pages of the cache only, the old way as it was; and
# um_erofs_cache=0 gives way to um_file_order= (fs/erofs/super.c). The code is cut out of the two files.
cut() { python3 -I - "$S" "$OUT/inc/drop.inc" "$1" <<'P'
import sys
S, O, m = sys.argv[1:]
rd = lambda p: open(S + '/' + p).read()
def between(s, a, b):
    assert s.count(a) == 1, (a, s.count(a)); i = s.index(a); return s[i:s.index(b, i)]
vm, er = rd('mm/vmscan.c'), rd('fs/erofs/super.c')
v = dict(flush=between(vm, 'static void flush_reclaim_state(', '\n}\n') + '\n}\n',
         slab=between(vm, '		if (!sc->no_slab)\n			shrink_slab(', '\n\n'),
         drop=between(vm, 'unsigned long um_drop_file_cache(', '\n}\n') + '\n}\n',
         squeeze=between(vm, 'unsigned long um_squeeze_anon(', '\n}\n') + '\n}\n',
         erofs=between(er, 'static unsigned int um_erofs_strategy(', '\n}\n') + '\n}\n')
MUT = {'slab': ('slab', 'if (!sc->no_slab)', ''), 'count': ('flush', 'if (!sc->no_slab)', ''), 'deep': ('drop', 'little ? 5 : 2', '2'),
       'sq_deep': ('squeeze', '>= 3', '>= 0'), 'sq_time': ('squeeze', 'time_before(jiffies, stop)', '1'), 'sq_all': ('squeeze', 'int swappiness = SWAPPINESS_ANON_ONLY', 'int swappiness = 100'), 'sq_gen': ('squeeze', 'lru_gen_enabled()', '0'), 'sq_seen': ('squeeze', '*looked = sc.nr_scanned;', ''),
       'old_way': ('drop', '.no_slab = little', '.no_slab = 1'), 'old_depth': ('drop', 'little ? 5 : 2', '5'), 'erofs': ('erofs', '!um_erofs_cache && um_file_order', '0')}
if m == 'list': print(' '.join(MUT)); sys.exit()
if m:
    n, x, y = MUT[m]; assert v[n].count(x) == 1, m; v[n] = v[n].replace(x, y)
open(O, 'w').write(v['flush'] + 'static void shrink_node(pg_data_t *pgdat, struct scan_control *sc)\n{\n	void *memcg = NULL;\n	lists(sc);\n' + v['slab'] + '\n	flush_reclaim_state(sc);\n}\n' + v['drop'] + v['squeeze'] + v['erofs'])
P
}
DF=(-std=gnu11 -g -O1 -Wall -Wno-unused -DUM_FILE_ORDER_MAX=5U -fsanitize=address,undefined -fno-sanitize-recover=all -I"$OUT/inc")
cut ''; gcc "${DF[@]}" -o "$OUT/drop" "$HERE/drop_test.c"; "$OUT/drop"
n=0
for m in $(cut list); do
	cut "$m"; gcc "${DF[@]}" -o "$OUT/drop_neg" "$HERE/drop_test.c"
	"$OUT/drop_neg" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	grep -q '^FAIL' "$OUT/neg.out" || { echo "FAIL: broke in another way: $m"; exit 1; }
	n=$((n + 1))
done
echo "ok: $n broken ways to drop the cache are noticed"
