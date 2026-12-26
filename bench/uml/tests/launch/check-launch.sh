#!/bin/bash
# check-launch.sh - host unit test of the "cohost: launch" lines (kernel/launch_stat.c), cloud only: which forks get a record and
#   when, that every number is in the line of the right process, many forks at a time, the end after two seconds, the switch.
#   Then ways to break it (MUT in cut.py), each of which must be noticed.
# usage: KSRC=<kernel tree> bash check-launch.sh [outdir]; some seconds
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; bad=0
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O2 -g -Wall -Wno-unused -Wno-format-truncation -I"$OUT/$1" "$HERE/launch_test.c" -o "$OUT/$1/t" -lpthread; }
build real; for i in 1 2 3 4 5; do timeout 60 "$OUT/real/t" > "$OUT/log" || bad=1; done; cat "$OUT/log"
while read -r v; do
	build "$v" "$v"; r=
	for i in $(seq 20); do if ! r=$(timeout 60 "$OUT/$v/t" 2>&1); then break; fi; r=; done
	if [ -z "$r" ]; then echo "BAD: $v not noticed"; bad=1; else echo "noticed: $v: $(grep -m1 -a FAIL <<< "$r" | cut -c1-160)"; fi
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
