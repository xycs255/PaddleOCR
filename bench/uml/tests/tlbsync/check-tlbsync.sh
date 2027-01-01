#!/bin/bash
# check-tlbsync.sh - host unit test of how a co-hosted mm's pages get into its host process and out again, cloud only:
#   um_sync_break, cohost_drop_part, cohost_kern_retry, cohost_shoot_skip, cohost_young_flush,
#   cohost_spurious_flush, um_mprot_keep.
# The kernel's own code is cut out as it is (cut.py) and runs around
#   sync_test.c   threads that map, unmap, protect, reclaim and fault in one mm, with a host that is a table: budgets of
#                 1, 2, 3 host calls per lock, a host that refuses, all the ways a page could stay mapped
#                 reclaimed pages leave real swap entries (vm.zram): each must come back as the slot it was, once
#   kern_test.c   the real mmap() and the real vm.max_map_count: a guest larger than that, and init_mm's mappings
#   entry_test.c  processes that lose and get CPUs while their pages are reclaimed without a signal to them
#   order_test.py the barriers of cohost_shoot_skip in every order arm64 may run them in
# Then ways to break it (MUT in cut.py), each of which must be noticed. Never boots anything.
#
# Not covered: the assembly and the signal handlers of the ways to the guest (os-Linux/cohost.c), the real mm/ and
# scheduler, hostdev.c, what a phone's host makes of it. order_test.py knows only the accesses it reads from the source.
#
# usage: bash bench/uml/tests/tlbsync/check-tlbsync.sh [outdir]     (default: a mktemp -d); under two minutes on 4 cores
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        SECS=<how long each run of the real code takes>, default 4; ONLY=real: without the broken ones
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"; SECS="${SECS:-4}"
mkdir -p "$OUT"
grep -qs 'um_cohost_flush_range' "$S/arch/um/kernel/tlb.c" || { echo "FAIL: $S has no cohost_shoot_skip (KSRC= names a kernel tree)" >&2; exit 1; }
export HERE S OUT
build() { # build <variant> <test>...
	local v=$1 t; shift
	mkdir -p "$OUT/$v"
	python3 -I "$HERE/cut.py" "$S" "$OUT/$v" $([ "$v" = real ] || echo "$v") || return 1
	for t in "$@"; do gcc -std=gnu11 -O2 -g -w -I"$OUT/$v" -I"$HERE" "$HERE/$t.c" -o "$OUT/$v/$t" -lpthread || return 1; done
}
export -f build
bad=0
build real sync_test kern_test entry_test
build few sync_test
run() { timeout 60 "$OUT/$1/$2" "${@:3}" || { echo "BAD: $*"; bad=1; }; }
python3 -I "$HERE/order_test.py" "$S" || bad=1
for t in user kern flags; do run real kern_test $t; done
for m in 1 0; do run real entry_test "$SECS" $m; done
# mode (cohost_sync 1, 0, 2: switched), the outermost VMAs go too, who is there (1: one thread alone, 2: and other processes)
run real sync_test det
for m in "1 1 0" "2 0 0" "1 1 1" "1 1 2"; do echo "sync_test $m"; run real sync_test "$SECS" $m; done
for m in "1 1 0" "2 0 2"; do echo "sync_test $m, 3 ranges"; run few sync_test "$SECS" $m; done
[ "${ONLY:-}" != real ] || exit $bad
while read -r v t a; do printf '%s\0%s\0' "$v" "$t"; done < "$OUT/real/muts" | xargs -0 -n2 -P4 bash -c 'build "$0" "$1" || echo "FAIL: $0 does not compile"'
# try <binary> <args>: what it says when it notices. Some of the broken ones only a race finds, one run of 30 s in four does not
# meet it: then four more at once, before it counts as not noticed
try() { local r; r=$(timeout 60 "$@" 2>&1) && return 1; grep -m1 FAIL <<< "$r"; }
export -f try
while read -r v t a; do
	if r=$(try "$OUT/$v/$t" $a || printf '%s\n' 1 2 3 4 | xargs -P4 -I{} bash -c 'try "$@" || true' _ "$OUT/$v/$t" $a | grep -m1 FAIL); then echo "noticed: $v: $r"
	else echo "BAD: $v not noticed"; bad=1; fi
	rm -f "$OUT/$v/$t"
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
