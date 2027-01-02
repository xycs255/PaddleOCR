#!/bin/bash
# check-mremap.sh - host stress test of um_mremap_lazy= (mm/mremap.c, kernel/tlb.c, skas/uaccess.c), cloud only: mremap_test.c says
#   what runs and what must hold. Modes 0 (as before), 1 (no marks), 2 (tables whole) and -1 (switched all the time), with
#   threads that go on meanwhile, with a process of one thread, and with a host that refuses the munmap() of the target. Then
#   ways to break it (move_* in ../tlbsync/cut.py), each of which must be noticed. Never boots anything.
# Not covered: rmap (reclaim that looks for the page meanwhile), userfaultfd and swapped-out pages (../gcpause), arm64's memory order, how long the pause is there.
# usage: KSRC=<kernel tree> bash check-mremap.sh [outdir]; about a minute. MS=<per run>, default 2500
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; T="$HERE/../tlbsync"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; MS="${MS:-2500}"; bad=0
build() { mkdir -p "$OUT/$1"; python3 -I "$T/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" -I"$T" "$HERE/mremap_test.c" -o "$OUT/$1/t" -lpthread; }
build real
for a in "0 4" "1 4" "2 4" "-1 4" "0 0" "1 0" "2 0" "-1 0"; do timeout 60 "$OUT/real/t" $a "$MS" || { echo "BAD: $a"; bad=1; }; done
for a in "-1 0" "-1 4"; do timeout 60 "$OUT/real/t" $a "$MS" 3 || { echo "BAD: $a, refused"; bad=1; }; done
while read -r v a; do
	build "$v" "$v"; r=
	for i in 1 2 3 4 5 6 7 8 9 10; do r=$(timeout 60 "$OUT/$v/t" $a 2>&1) && r= || break; done
	if [ -z "$r" ]; then echo "BAD: $v not noticed"; bad=1; else echo "noticed: $v: $(grep -m1 -a FAIL <<< "$r" | cut -c1-160)"; fi
done << M
move_no_drop 1 0 3000
move_no_drop 2 0 3000
move_drop_failed 1 0 3000 3
move_short_drop 1 0 3000
move_no_count 2 4 5000
move_no_look 2 4 5000
move_old_flush 2 4 3000
move_alone 1 0 300
M
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
