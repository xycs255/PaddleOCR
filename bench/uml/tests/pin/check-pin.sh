#!/bin/bash
# check-pin.sh - host unit test of cohost_pin= (os-Linux/cohost.c, "a switch in place") together with um_lock_nap_us=, cloud only.
#   The kernel's own code for giving, parking, binding and the guard is cut out as it is (extract.py) and runs with processes as
#   tasks and threads as CPUs. Counted: two holders of one CPU, a thread bound to other than home->pin says, one that is not let
#   loose, a lock with two owners. LOCK=1: all tasks also fight for one lock, and nap (kernel/lock_nap.c, cut out, too).
# Never boots anything. usage: KSRC=<kernel tree> bash check-pin.sh [outdir]; some 20 s
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; bad=0
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/extract.py" "$S" "$OUT/$1" "$1" && gcc -O2 -g -static -no-pie -fno-stack-protector -w -I"$OUT/$1" -o "$OUT/$1/t" "$HERE/pin-test.c" -lpthread; }
build real
run() { timeout 30 "$@" || { echo "BAD: $*"; bad=1; }; }
for l in 0 1; do export LOCK=$l; for m in -1 1 2; do PARK=0 run "$OUT/real/t" $m 1 700; PARK=150 run "$OUT/real/t" $m 0 700; done; done
LOCK=1 run "$OUT/real/t" 1 1 800 toggle; LOCK=1 run "$OUT/real/t" 1 0 500 dead
run "$OUT/real/t" off
for p in 0 150; do for m in 1 2; do PARK=$p LOCK=0 run "$OUT/real/t" $m 0 200 quiet; done; done
FAIL=1 LOCK=1 run "$OUT/real/t" 1 0 400; FAIL=22 LOCK=1 run "$OUT/real/t" 1 0 400; unset FAIL
for v in pin_not_told told_late lock_two fail_unseen; do build $v; [ $v = fail_unseen ] && export FAIL=22 || unset FAIL
	# a window of some instructions: on a busy machine one round may miss it
	seen=0; for i in 1 2 3 4 5 6 7 8; do LOCK=1 timeout 30 "$OUT/$v/t" 1 1 700 toggle > "$OUT/$v/log" 2>&1 || { seen=1; break; }; done
	if [ $seen = 0 ]; then echo "BAD: $v not noticed"; bad=1; else echo "noticed: $v: $(grep -o 'BAD.*' "$OUT/$v/log" | head -1)"; fi; done
unset FAIL
for v in off_ticks off_idle stays_bound; do build $v; a="off"; [ $v = stays_bound ] && a="1 0 200 quiet"
	if LOCK=0 timeout 30 "$OUT/$v/t" $a > "$OUT/$v/log" 2>&1; then echo "BAD: $v not noticed"; bad=1; else echo "noticed: $v: $(grep -o 'BAD.*' "$OUT/$v/log" | head -1)"; fi; done
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
