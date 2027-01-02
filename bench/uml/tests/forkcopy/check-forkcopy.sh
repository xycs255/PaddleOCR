#!/bin/bash
# check-forkcopy.sh - host unit test of um_fork_copy= (kernel/fork_copy.c, mm/memory.c's copy_pte_range()), cloud only: which pages the
#   first three apps make the list of; what a child reads, who has which page, rss and charges after each fork, with no memory,
#   no large blocks, a full memory cgroup, a page that cannot be copied; the marks its first sync goes by; which pages come
#   back to the zygote from the swap cache (2), and what a fork and an exit in the middle of that find. Then ways to break it
#   (MUT in cut.py), each of which must be noticed. What other threads and processes do to these pages meanwhile: tests/tlbsync.
# usage: KSRC=<kernel tree> bash check-forkcopy.sh [outdir]; under a minute
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; bad=0
export HERE S OUT
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O1 -g -Wall -Wno-unused -Wno-misleading-indentation -fsanitize=address,undefined -fno-sanitize-recover=all -I"$OUT/$1" "$HERE/fork_test.c" -o "$OUT/$1/t" -lpthread; }
export -f build
build real; timeout 60 "$OUT/real/t" || bad=1
[ "${ONLY:-}" != real ] || exit $bad
xargs -P4 -I{} bash -c 'build {} {} 2>/dev/null || echo "FAIL: {} does not compile"' < "$OUT/real/muts"
while read -r v; do
	if r=$(timeout 20 "$OUT/$v/t" 2>&1); then echo "BAD: $v not noticed"; bad=1; else r="${r:-it never ends}"; echo "noticed: $v: $(grep -m1 -aE 'FAIL|ERROR|runtime error|never' <<< "$r" | cut -c1-140)"; fi
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
