#!/bin/bash
# check-memflow.sh - host unit test of um_mem_flow= (mm/um_mem_flow.c), cloud only: which lines of the App's file count,
# that a request is done once and within its share of the time, that a new one drops the old one, when it ends, and that
# the answer has the names that the App reads (MemFlow.java). The memory itself is in ../giveback. Never boots anything.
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
# the App reads these names
J="$REPO/bench/android/app/src/main/java/com/xycs/vmbench/MemFlow.java"
if [ -s "$J" ]; then
	for k in $(sed -n 's/.*KEYS = "\([^"]*\)".*/\1/p' "$J"); do
		grep -q "^ANSWER.* $k=[0-9]" "$OUT/out" || { echo "FAIL: MemFlow.java reads $k=, the kernel does not say it"; exit 1; }; done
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
M
echo "ok: $n broken versions are noticed"
