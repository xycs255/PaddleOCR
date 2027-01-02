#!/bin/bash
# check-gcpause.sh - host unit test of what shortens the pauses of an app's garbage collector (ART, concurrent mark-compact), cloud only:
#   gc     mm/userfaultfd.c with um_uffd_contig (kernel/fault_block.c), mm/mremap.c with um_mremap_lazy, kernel/tlb.c: the same random
#          work with the switches off and on, byte for byte the same; gc_test.c says what else is checked
#   race   the same code with everybody at work at once: threads in the heap, a collector, swapping out, fork (race_test.c)
#   pause  kernel/gc_pause.c (um_gc_pause)
# The kernel's code is cut out as it is (cut.py, ../tlbsync/cut.py). Then ways to break it (MUT in cut.py), each of which must be noticed.
#
# Not covered: several address spaces at once (../tlbsync, ../mremap), the scheduler, and how long a pause is on a phone.
#
# usage: bash bench/uml/tests/gcpause/check-gcpause.sh [outdir]     (default: a mktemp -d); two minutes
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on; SEEDS=8 STEPS=150 RACE=2000 (ms each)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/arch/um/kernel/gc_pause.c" ] || { echo "FAIL: $S has no gc_pause.c (KSRC= names a kernel tree)" >&2; exit 1; }
build() { # dir, mutation
	mkdir -p "$OUT/$1"; python3 -I "$HERE/../tlbsync/cut.py" "$S" "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-}
	gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" -I"$HERE/../tlbsync" "$HERE/gc_test.c" -o "$OUT/$1/gc" -lpthread
	gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" -I"$HERE/../tlbsync" "$HERE/race_test.c" -o "$OUT/$1/race" -lpthread
	gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" "$HERE/pause_test.c" -o "$OUT/$1/pause"
}
t() { timeout 120 "$@" 2>&1 || true; }
bad=0
build real
t "$OUT/real/pause" 20000 | tee "$OUT/p"; grep -q '^ok' "$OUT/p" || bad=1
for s in $(seq "${SEEDS:-8}"); do
	want=
	for m in "0 0 $s ${STEPS:-150}" "1 0 $s ${STEPS:-150} 3" "0 1 $s ${STEPS:-150}" "1 1 $s ${STEPS:-150} $((s % 3 * 3))"; do
		r=$(t "$OUT/real/gc" $m); sum=$(grep '^sum' <<< "$r") || sum=none; want=${want:-$sum}
		if ! grep -q '^ok' <<< "$r" || [ "$sum" != "$want" ]; then echo "BAD: $m: $r (sum with the switches off: $want)"; bad=1; fi
		[ "$s" != 1 ] || grep '^ok' <<< "$r" || true
	done
done
echo "gc: ${SEEDS:-8} seeds, four ways each"
for m in "0 0 3" "1 0 3" "0 1 3" "1 1 3" "-1 -1 3" "1 -1 5"; do
	r=$(t "$OUT/real/race" $m "${RACE:-2000}" $RANDOM); echo "race: $m: $r"; grep -q '^ok' <<< "$r" || bad=1
done
while read -r v k; do
	build "$v" "$v" || { echo "BAD: $v does not compile"; bad=1; continue; }
	if [ "$k" = pause ]; then r=$(t "$OUT/$v/pause" 20000)
	elif [ "$k" = race ]; then r=; for s in 1 2 3; do r+=$(t "$OUT/$v/race" 1 1 3 2000 $s)$'\n'; done; else r=; for s in 1 2 3; do r+=$(t "$OUT/$v/gc" 1 1 $s 150 3)$'\n'; done; fi
	if grep -q 'FAIL\|Segm\|dumped' <<< "$r"; then echo "noticed: $v: $(grep -m1 -o 'FAIL.*' <<< "$r")"; else echo "BAD: $v not noticed"; bad=1; fi
	rm -rf "${OUT:?}/$v"
done < "$OUT/real/gcmuts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
