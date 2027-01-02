#!/bin/bash
# check-rtlate.sh - host unit test of um_rt_take() (kernel/sched/rt.c, patch 0236), cloud only; what it checks is in rtlate_test.c.
# Then three ways to break it, each of which must be noticed. Not covered: __pick_next_task(), sched_tick(), and how long a wait is on a phone.
# usage: bash bench/uml/tests/rtlate/check-rtlate.sh     ten seconds; KSRC=<kernel tree>, default: bench/uml/.work/src
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
sed -n '/^#define UM_RT_LATE_NS/,/^}$/p' "$S/kernel/sched/rt.c" > "$OUT/real"
grep -q '^bool um_rt_take' "$OUT/real" || { echo "FAIL: $S has no um_rt_take() (KSRC= names a kernel tree)" >&2; exit 1; }
t() { cp "$1" "$OUT/take.inc"; gcc -std=gnu11 -O1 -g -w -fsanitize=address,undefined -I"$OUT" "$HERE/rtlate_test.c" -o "$OUT/t"; "$OUT/t" "$2" 2>&1 || true; }
bad=0; r=$(t "$OUT/real" 200000); echo "$r"; grep -q '^ok' <<< "$r" || bad=1
while IFS='|' read -r name how; do
	sed "$how" "$OUT/real" > "$OUT/m"; ! cmp -s "$OUT/real" "$OUT/m" || { echo "BAD: $name changes nothing"; bad=1; }
	r=$(t "$OUT/m" 20000); if grep -q FAIL <<< "$r"; then echo "noticed: $name: $r"; else echo "BAD: $name not noticed"; bad=1; fi
done <<'M'
the lock is kept|s/^\t\traw_spin_rq_unlock(src_rq);/\t\tif (!found) raw_spin_rq_unlock(src_rq);/
a task that is on a CPU, or may not come here|s/!task_is_pushable(src_rq, p, this_cpu) || //
a tick moves it|s/found \&\& !look/found/
M
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
