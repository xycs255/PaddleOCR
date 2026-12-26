#!/bin/bash
# check-erofsbounce.sh - host unit test of erofs.bounce= (fs/erofs/decompressor.c), cloud only; bounce_test.c says what it checks.
#   Then ways to break it (MUT in cut.py), each of which must be noticed. LZ4 itself is this machine's liblz4.so.1.
# usage: KSRC=<kernel tree> bash check-erofsbounce.sh [outdir]; under a minute
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"; bad=0
L="$(ldconfig -p | awk '/liblz4\.so\.1 /{print $NF; exit}')"; [ -n "$L" ] || { echo "FAIL: no liblz4.so.1"; exit 1; }
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" "$HERE/bounce_test.c" -o "$OUT/$1/t" "$L" -lpthread; }
build real; timeout 100 "$OUT/real/t" "${N:-6000}" || bad=1
while read -r v; do
	build "$v" "$v"
	if r=$(timeout 60 "$OUT/$v/t" 3000 2>&1); then echo "BAD: $v not noticed"; bad=1; else r="$(grep -m1 -a FAIL <<< "$r" || echo "it crashed")"; echo "noticed: $v: $r"; fi
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
