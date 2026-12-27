#!/bin/bash
# check-kvmlog.sh - host unit test of cohost_kvm= (patches 0193 to 0195), cloud only: how the host processes keep their
# views of vmalloc space together when one of them unmaps something of it.
# The kernel's own code is cut out as it is (cut.py, and ../tlbsync/cut.py for the rest of tlb.c) and runs with real page
# tables, the real mmap() and munmap(), and real processes; what each test does stands at the top of kvmlog_test.c. All of
# it with what the switch gives in some combinations, and as it was before (0).
# Then ways to break it (MUT in cut.py), each of which must be noticed. Never boots anything.
#
# Not covered: the order in which arm64 may do things (this is x86; the thread checker sees missing releases and acquires, but
# not fences, which are atomics here), signals that come in the middle of the code instead of where it waits, how long it all
# takes on a phone.
#
# usage: bash bench/uml/tests/kvmlog/check-kvmlog.sh [outdir]     (default: a mktemp -d); about six minutes on 4 cores
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        SECS=<how long each run of the real code takes>, default 3; ONLY=real: without the broken ones
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"; SECS="${SECS:-3}"
grep -qs 'COHOST_KVM_RESYNC' "$S/arch/um/include/shared/os.h" || { echo "FAIL: $S has no cohost_kvm= (KSRC= names a kernel tree)" >&2; exit 1; }
export HERE S OUT
slice() { mkdir -p "$OUT/$1"; python3 -I "$HERE/../tlbsync/cut.py" "$S" "$OUT/$1" && python3 -I "$HERE/cut.py" "$S" "$OUT/$1" $([ "$1" = real ] || echo "$1"); }
# short logs, which go round all the time; or as long as a test needs that they do not
SHORT="-DKVM_LOG=512 -DKVM_LOG_OLD=128"; LONG="-DKVM_LOG=32768 -DKVM_LOG_OLD=8192"
cc() { gcc -std=gnu11 -O2 -g -w -I"$OUT/$1" -I"$HERE/../tlbsync" -I"$HERE" "$HERE/kvmlog_test.c" -o "$OUT/$1/$2" "${@:3}" -lpthread; }
# one <variant> <test>: only what it needs
one() {
	case $2 in
	torn) cc "$1" torn -DKVM_LOG=512 -DKVM_LOG_OLD=512 -DTORN;;
	procs|log|wait) cc "$1" "$2" $SHORT;;
	*) cc "$1" "$2" $LONG;;
	esac
}
export -f slice cc one; export SHORT LONG
bad=0
slice real
# set_pte() is a plain store, as ever, to a word that everybody reads once: the only race that is left out
echo 'race:^set_pte$' > "$OUT/supp"
printf '%s\n' resync resync_race sync log procs wait torn | xargs -P4 -I{} bash -c 'one real {} || exit 255'
cc real tsan $SHORT -DCPUS=4 -fsanitize=thread
cc real asan $SHORT -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-sanitize=alignment
cc real asanl $LONG -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-sanitize=alignment
# the logs as long as they are, and vmalloc space as a phone has it
cc real cost -DNTAB=112
run() { local b=$1; shift; echo "$b $*: $(TSAN_OPTIONS="halt_on_error=1 report_signal_unsafe=0 suppressions=$OUT/supp" timeout 60 "$OUT/real/$b" "$@" 2>&1 | grep -v '^$' | head -12)" | tee "$OUT/last"; grep -q '^.*ok: ' "$OUT/last" && ! grep -q 'FAIL\|Sanitizer\|runtime error' "$OUT/last" || { echo "BAD: $b $*"; bad=1; }; }
for m in 15 7 0; do for t in resync resync_race sync log wait torn; do run $t $t $m "$SECS"; done; run asanl resync $m 1; run asanl sync $m 1; NO_REFUSED=1 run asan log $m 1; run tsan wait $m 1; done
for m in 0 1 3 7 15; do run cost cost $m; done
for m in "15 1" "15 2" "7 1" "7 2" "8 1" "8 2" "12 1" "14 2" "0 1" "0 2"; do run procs procs ${m% *} "$SECS" ${m#* }; done
for m in 15 7 12 8 0; do run tsan threads $m "$SECS" $((m / 4)); done
[ "${ONLY:-}" != real ] || exit $bad
# all the sources first: two tests of one variant would write the same files
cut -d' ' -f1 "$OUT/real/muts" | xargs -P4 -I{} bash -c 'slice {} || echo "FAIL: {} is not cut out"'
while read -r v t; do for x in ${t//\// }; do printf '%s\0%s\0' "$v" "$x"; done; done < "$OUT/real/muts" | xargs -0 -n2 -P4 bash -c 'one "$0" "$1" || echo "FAIL: $0 does not compile"'
# what only a race finds: in several runs at once, with and without what makes the log go round
try() { local r; r=$(timeout 40 "$@" 2>&1) && return 1; grep -am1 'FAIL\|Segm' <<< "$r" || echo "FAIL: it hangs or dies"; }
export -f try
while read -r v t; do for x in ${t//\// }; do
	export V=$v
	case $x in
	torn) r=$(seq 8 | xargs -P4 -I{} bash -c 'try "$OUT/$V/torn" torn 15 6 {} || true');;
	procs) r=$(printf '%s\n' "15 1" "12 1" "8 3" "12 5" "15 2" "8 2" | xargs -P4 -I{} bash -c 'set -- {}; try "$OUT/$V/procs" procs $1 8 $2 || true');;
	*) r=$(try "$OUT/$v/$x" $x 15 6 || true);;
	esac
	if [ -n "$r" ]; then echo "noticed: $v: $x: $(head -1 <<< "$r" | cut -c1-200)"; else echo "BAD: $v not noticed by $x"; bad=1; fi
done; done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
