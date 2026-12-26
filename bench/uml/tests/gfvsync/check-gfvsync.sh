#!/bin/bash
# check-gfvsync.sh - host unit test of the guest display's refresh in step with the phone's (GFPIPE_VSYNC, prctl 0x7647) and of the ages of touch
# samples (GFINPUT_AGE): gfvsync.h and the functions of goldfish_pipe_kern.c, cut out as they are. Then ways to break them, each of which must be
# noticed. Never boots anything.
#
# Not covered: the message loop of gfpiped, the real input layer, the patched composer (android/vinit/vintf-test.sh has its instructions), the phone.
#
# usage: bash bench/uml/tests/gfvsync/check-gfvsync.sh [outdir]     (default: a mktemp -d); a few seconds
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um"
C="$S/drivers/goldfish_pipe_kern.c" H="$S/drivers/goldfish_pipe.h" V="$S/include/asm/gfvsync.h"
[ -n "${1:-}" ] && OUT="$1" || { OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; }
mkdir -p "$OUT"
for f in "$C" "$H" "$V"; do [ -s "$f" ] || { echo "FAIL: no $f (KSRC= names a kernel tree)" >&2; exit 1; }; done
part() { # part <file> <first line's pattern> <last line's pattern>
	sed -n "/^$2/,/^$3/p" "$1" > "$OUT/one"
	[ -s "$OUT/one" ] || { echo "FAIL: $1 has no '$2' where it was" >&2; exit 1; }
	cat "$OUT/one"
}
{
	cat "$V"
	part "$H" 'struct gfpipe_vsync {' '};'
	grep '^#define GFINPUT_AGE' "$H"
	part "$H" 'struct gfinput_event {' '};'
	part "$C" 'static struct input_dev \*gf_input;' '}'
	part "$C" 'static DEFINE_SPINLOCK(gf_vsync_lock);' '}'
	part "$C" 'long gfvsync_prctl' '}'
} | sed 's/static DEFINE_SPINLOCK/DEFINE_SPINLOCK/' > "$OUT/cut.inc"
build() { gcc -std=gnu11 -O1 -g -Wall -Wextra -Werror -Wno-unused-function -Wno-sign-compare -Wno-format-zero-length -fsanitize=undefined -fno-sanitize-recover=all -I"$2" -I"$HERE" -o "$OUT/$1" "$HERE/gfvsync_test.c"; }
build good "$OUT"
timeout 60 "$OUT/good"
# both ends agree: what the kernel says it can do is what the App and vinit look for
grep -q 'pr_info("goldfish_pipe: input takes ages\\n");' "$C" || { echo "FAIL: the line the App waits for"; exit 1; }
grep -q 'case PR_GFVSYNC_NEXT:' "$S/../../kernel/sys.c" || { echo "FAIL: prctl() does not know it"; exit 1; }

broken() { # broken <name> <a sed script on cut.inc>
	mkdir -p "$OUT/$1"
	sed "$2" "$OUT/cut.inc" > "$OUT/$1/cut.inc"
	cmp -s "$OUT/cut.inc" "$OUT/$1/cut.inc" && { echo "FAIL: '$1' changes nothing"; return 1; }
	build "bad-$1" "$OUT/$1" || return 1
	if timeout 20 "$OUT/bad-$1" > "$OUT/$1/log" 2>&1; then echo "FAIL: '$1' is not noticed"; return 1; fi
	echo "ok: noticed, $1: $(grep -am1 'FAIL\|runtime error' "$OUT/$1/log" | cut -c1-140 || echo "stuck or crashed")"
}
bad=0 jobs=()
wait_jobs() { local j; for j in "${jobs[@]}"; do wait "$j" || bad=1; done; jobs=(); }
b() { broken "$@" & jobs+=($!); [ ${#jobs[@]} -lt 3 ] || wait_jobs; }
b own-formula 's/((now - prev) \/ period + 1)/((now - prev) \/ period)/'
b not-after-now 's/^\tif (t <= now)$/\tif (0)/'
b not-on-the-grid 's/^\tt = base + n \* hp;//'
b rates-that-do-not-fit 's/if (!k || step.*/if (!k)/'
b believes-prev 's/if (prev > now || now - prev > 1000000000)/if (0)/'
b clocks-taken-as-one 's/v->when + (now - os_nsecs())/v->when/'
b never-goes-back 's/now - gf_vsync_heard < 5 \* NSEC_PER_SEC ? gf_vsync_period : 0/gf_vsync_period/'
b goes-back-early 's/< 5 \* NSEC_PER_SEC/< 1 * NSEC_PER_SEC/'
b any-period 's/bool ok = .*/bool ok = v->period \&\&/'
b any-moment 's/abs(now - base) < NSEC_PER_SEC/1/'
b lock-kept '/^long gfvsync_prctl/,/^}/s/spin_unlock(&gf_vsync_lock);//'
b age-ignored 's/clamp(ev->value, 0, 100000)/0/'
b any-age 's/clamp(ev->value, 0, 100000)/ev->value/'
b goes-back-in-time 's/if (ktime_compare(t, last) <= 0)/if (0)/'
b back-behind-a-key 's/^\t\t\t\tlast = ktime_get();.*/\t\t\t\t{ }/'
b in-the-future 's/if (ktime_after(t, now))/if (0)/'
wait_jobs
[ $bad = 0 ] || exit 1
echo "all gfvsync checks passed"
