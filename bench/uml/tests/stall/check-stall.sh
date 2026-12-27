#!/bin/bash
# check-stall.sh - host unit test of the "cohost: stall " lines (patches 0190 and 0193, cohost_stall_log), cloud only. The kernel's code is
#   cut out as it is (cut.py); stall_test.c says what is checked. Then ways to break it (MUT in cut.py), each of which must be
#   noticed. Never boots anything.
#
# Not covered: whether the host's timer signals and clocks on a phone are what the code takes them for.
#
# usage: bash bench/uml/tests/stall/check-stall.sh [outdir]     (default: a mktemp -d); about a minute
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"
grep -q cohost_stall_log "$S/arch/um/kernel/cohost_prof.c" || { echo "FAIL: $S has no cohost_stall_log (KSRC= names a kernel tree)" >&2; exit 1; }
W="-std=gnu11 -g -Wall -Wextra -Werror -Wno-unused -Wno-unused-parameter -Wno-sign-compare -Wno-misleading-indentation -Wno-override-init"
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-}
	gcc $W -O1 -fsanitize=address,undefined -fno-sanitize-recover=all -I"$OUT/$1" "$HERE/stall_test.c" -o "$OUT/$1/t" -lpthread
	gcc $W -O1 -fsanitize=thread -I"$OUT/$1" "$HERE/stall_test.c" -o "$OUT/$1/r" -lpthread; }
run() { local b=t; [ "$2" = race ] && b=r; TSAN_OPTIONS=halt_on_error=1:exitcode=66 timeout 60 "$OUT/$1/$b" "$2" 2>&1; }
bad=0
build real
for t in lines limit kvm site race kvmrace ran; do run real $t || { echo "BAD: $t"; bad=1; }; done
while read -r v; do
	build "$v" "$v"
	how=
	for t in lines limit kvm site ran race kvmrace; do
		r=$(run "$v" $t) || { how="$t: $(grep -m1 'FAIL\|runtime error\|ERROR\|data race' <<< "$r" || true)"; break; }
	done
	case "$how" in *FAIL*|*error*|*ERROR*|*race*) echo "noticed: $v: $how" ;; *) echo "BAD: $v not noticed $how"; bad=1 ;; esac
	rm -rf "${OUT:?}/$v"
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
