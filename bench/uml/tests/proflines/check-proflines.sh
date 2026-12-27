#!/bin/bash
# check-proflines.sh - host unit test of the "cohost: profile faults|locks|kvm|flushes|mem|mem2" lines (kernel/cohost_prof.c) and of
#   "cohost: maps:" (kernel/maps_count.c, os_each_mapping()), cloud only. The kernel's code is cut out as it is (cut.py);
#   lines_test.c says what is checked. Then ways to break it (MUT in cut.py), each of which must be noticed.
#
# Not covered: that the right places count (the compiler and tests/tlbsync see to some of it), mm/'s own numbers.
#
# usage: bash bench/uml/tests/proflines/check-proflines.sh [outdir]     (default: a mktemp -d); some seconds
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on; SHOW=1: the long lines too
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/arch/um/kernel/maps_count.c" ] || { echo "FAIL: $S has no maps_count.c (KSRC= names a kernel tree)" >&2; exit 1; }
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O2 -g -Wall -Wno-unused -Wno-format-truncation -I"$OUT/$1" "$HERE/lines_test.c" -o "$OUT/$1/t" -lpthread; }
bad=0
build real
for t in lines rooms maps sched; do timeout 60 "$OUT/real/t" $t || { echo "BAD: $t"; bad=1; }; done
while read -r v t; do
	build "$v" "$v"
	if r=$(timeout 60 "$OUT/$v/t" $t 2>&1) || ! grep -q FAIL <<< "$r"; then echo "BAD: $v not noticed"; bad=1; else echo "noticed: $v: $(grep -m1 FAIL <<< "$r")"; fi
	rm -rf "${OUT:?}/$v"
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
