#!/bin/bash
# check-schedclock.sh - host unit test of um_sched_clock=1 (patch 0200): sched_clock() from the counter, cut out of arch/arm64/um/cntvct.c as it
# is, with a counter and a host clock that the test moves: the phone sleeps, the App is frozen for a day, a CPU loses its host CPU in the middle of
# a check, four threads cross the second together, the switch at boot. Then ways to break it, each of which must be noticed.
# Never boots anything.
#
# Not covered: arm64's memory order (an x86-64 machine has a stronger one), the real counter, what the scheduler makes of a finer clock.
#
# usage: bash bench/uml/tests/schedclock/check-schedclock.sh [outdir]     (default: a mktemp -d); under two minutes
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        SECS=<length of the tests with threads>, default 3
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
C="${KSRC:-$HERE/../../.work/src}/arch/arm64/um/cntvct.c"
[ -n "${1:-}" ] && OUT="$1" || { OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; }
mkdir -p "$OUT"
grep -q '^core_param(um_sched_clock, um_sched_clock, int, 0444);' "$C" || { echo "FAIL: $C has no um_sched_clock (KSRC= names a kernel tree)" >&2; exit 1; }
# everything from the check's variables to the clocksource, but for the two that read registers
sed -n '/^static u64 cntvct_hz;/,/^static struct clocksource cntvct_cs = {/p' "$C" | sed '$d' |
	sed '/^static __always_inline u64 cntvct(void)/,/^}/d; /^static __always_inline u32 cntfrq(void)/,/^}/d' > "$OUT/raw.inc"
for f in publish_check sc_ns sc_read sc_checked sc_start host_check cntvct_read_slow cntvct_read sched_clock_slow sched_clock; do
	grep -q "[ *]$f(" "$OUT/raw.inc" || { echo "FAIL: no $f() where it was" >&2; exit 1; }
done
# a CPU can stop between any two stores
sed 's/^\t\(sc\.map\[[01]\]\) = m;/\t\1.last = m.last; pause_here(); \1.ns = m.ns;/' "$OUT/raw.inc" > "$OUT/cut.inc"
[ "$(grep -c pause_here "$OUT/cut.inc")" = 4 ] || { echo "FAIL: the copies are not written where they were" >&2; exit 1; }
# who takes part in this has to be in the init function, before the clocksource is there
awk '/^static int __init um_cntvct_init/,/^}/' "$C" | tr -d '\n' | grep -q 'check_cnt = cntvct();.*sc_start();.*clocksource_register' || { echo "FAIL: sc_start() is not where it was" >&2; exit 1; }
build() { gcc -std=gnu11 -O2 -g -Wall -Wextra -Werror -Wno-unused-function -Wno-unused-parameter -Wno-sign-compare -Wno-format-zero-length -pthread -I"$2" -I"$HERE" -o "$OUT/$1" "$HERE/schedclock_test.c"; }
build good "$OUT"
timeout 300 "$OUT/good" "${SECS:-3}"

broken() { # broken <name> <a sed script on cut.inc>
	mkdir -p "$OUT/$1"
	sed "$2" "$OUT/cut.inc" > "$OUT/$1/cut.inc"
	cmp -s "$OUT/cut.inc" "$OUT/$1/cut.inc" && { echo "FAIL: '$1' changes nothing" >&2; exit 1; }
	build "bad-$1" "$OUT/$1"
	if timeout 30 "$OUT/bad-$1" 2 > "$OUT/$1/log" 2>&1; then echo "FAIL: '$1' is not noticed" >&2; exit 1; fi
	echo "ok: noticed, $1: $(grep -am1 FAIL "$OUT/$1/log" | cut -c1-140 || echo stuck)"
}
broken like-the-clocksource 's/max(cycles, check_gap)/cycles/'
broken no-end-of-the-second 's/sc_ns(s, min(d, check_gap))/sc_ns(s, d)/'
broken sleep-counts 's/sc_checked(c, slept ? host : moved)/sc_checked(c, moved)/'
broken product-of-64-bits 's/return mul_u64_u64_shr(cycles, s->mult, SC_SHIFT);/return (cycles * (s->mult >> 26)) >> (SC_SHIFT - 26);/'
broken waits-for-the-lock 's/if (!raw_spin_trylock_irqsave(&check_lock, flags))/raw_spin_lock_irqsave(\&check_lock, flags); if (0)/'
broken no-second-look 's/while (raw_read_seqcount_latch_retry(&s->seq, seq));/while (0);/'
broken one-copy 's/s->map\[seq & 1\]/s->map[0]/'
broken not-ahead-of-jiffies 's/ + 10 \* TICK_NSEC//'
broken dilation-forgotten 's/cntvct_hz \* um_time_dilate)/cntvct_hz)/'
broken never-checks 's/unlikely(d > check_gap) ? sched_clock_slow(now) : now/now/'
broken always-on 's/^\tif (um_sched_clock != 1)$/\tif (0)/'
broken the-check-is-not-told 's/^\t\tsc_checked(c, .*//'
broken older-than-the-check 's/if ((s64)d < 0)/if (0)/'
echo "all sched_clock checks passed"
