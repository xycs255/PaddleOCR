#!/bin/bash
# check-bpftrace.sh - host unit test of the parts of patch 0122 that can go wrong quietly, cloud only:
#   - reads and writes of kernel memory that may fault, one inside the other (an interrupt with a BPF program in it);
#   - the switch um_bpf_trace: off means that the program types and perf_event_open() are not there.
# The macros and functions are cut out of the kernel tree, unchanged. Never boots anything.
#
# usage: bash bench/uml/tests/bpftrace/check-bpftrace.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/new" "$OUT/old"
[ "$(uname -m)" = x86_64 ] || { echo "SKIP: needs an x86-64 host" >&2; exit 0; }
P="$S/arch/arm64/um/perf_event.c" U="$S/arch/um/include/asm/uaccess.h"
[ -s "$P" ] && [ -s "$U" ] || { echo "FAIL: no $P (KSRC= names a kernel tree with patch 0122)" >&2; exit 1; }

# the x86 landing pad of the same tree, and the macros that use it
{
	sed -n '/^#define ___backtrack_faulted/,/^$/p' "$S/arch/x86/um/shared/sysdep/faultinfo_64.h"
	sed -n '/^#define __get_kernel_nofault/,/^#endif/p' "$U" | sed '/^#endif/d'
} > "$OUT/new/nofault.inc"
grep -q '__put_kernel_nofault' "$OUT/new/nofault.inc" || { echo "FAIL: uaccess.h has no nofault macros where they were" >&2; exit 1; }
# what they did before 0122: the test has to notice, or it tests nothing
sed 's/segv_continue = __outer;/segv_continue = NULL;/' "$OUT/new/nofault.inc" > "$OUT/old/nofault.inc"
sed '/^#include/d; /^static_assert/d' "$P" > "$OUT/switch.inc"

B() { gcc -std=gnu11 -D_GNU_SOURCE -g "$@" -Wall -Wextra -Werror -Wno-unused-parameter -fno-pie -no-pie -fcf-protection=none; }
for o in -O0 -O2; do
	B $o -I"$OUT/new" -o "$OUT/nofault_new" "$HERE/nofault_test.c"
	B $o -I"$OUT/old" -Wno-unused-variable -o "$OUT/nofault_old" "$HERE/nofault_test.c"
	"$OUT/nofault_new"
	if "$OUT/nofault_old" > "$OUT/old.log" 2>&1; then echo "FAIL: the old macros pass too" >&2; exit 1; fi
	grep -q 'panic' "$OUT/old.log" || { echo "FAIL: the old macros fail, but not as they should" >&2; cat "$OUT/old.log" >&2; exit 1; }
done
B -O1 -I"$OUT" -o "$OUT/switch_test" "$HERE/switch_test.c"
"$OUT/switch_test"

# the places that ask the switch
grep -q '!ops || bpf_arch_prog_type_hidden(type)' "$S/kernel/bpf/syscall.c" || { echo "FAIL: find_prog_type() does not ask" >&2; exit 1; }
grep -A1 'arch_perf_event_open_hidden())' "$S/kernel/events/core.c" | grep -q 'return -ENOSYS' || { echo "FAIL: perf_event_open() does not ask" >&2; exit 1; }
echo "check-bpftrace: ok"
