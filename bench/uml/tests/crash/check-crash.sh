#!/bin/bash
# check-crash.sh - host unit test of the kernel's reports of faults nobody can take, cloud only:
#  - arch/um/os-Linux/crash.c, unchanged, reports real faults of this machine's processes and threads;
#  - the decisions about a fault of kernel code in a borrower (os-Linux/cohost.c: cohost_guest_jumped(),
#    cohost_kernel_fault()), cut out of the file, on made-up registers;
#  - the end of a task whose kernel code failed (kernel/cohost.c: cohost_oops(); os_cohost_guard()), cut out as well.
# Never boots anything. kernel/crash.c (names of addresses) needs a kernel: it is only compiled, by the kernel's build.
#
# usage: bash bench/uml/tests/crash/check-crash.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/inc"
OUT="$(cd "$OUT" && pwd)"
for f in os-Linux/crash.c os-Linux/cohost.c kernel/cohost.c include/shared/crash.h; do
	[ -s "$S/arch/um/$f" ] || { echo "FAIL: no $S/arch/um/$f (KSRC= names a kernel tree)" >&2; exit 1; }
done
echo "out dir: $OUT, sources from $S"

# 1) what crash.c includes of the kernel's; UML's setjmp() leaves the signal mask alone, as _setjmp() does
cp "$S/arch/um/include/shared/crash.h" "$OUT/inc/crash.h"
echo 'int os_prof_can_peek(void);' > "$OUT/inc/cohost_prof.h"
printf '#pragma once\n#include <setjmp.h>\n#undef setjmp\n#define setjmp _setjmp\n#define longjmp _longjmp\n' > "$OUT/inc/longjmp.h"

# 2) the decisions
C="$S/arch/um/os-Linux/cohost.c"
{
	sed -n '/^static inline __attribute__((always_inline)) int$/,/^}$/p' "$C" | sed -n '/cohost_guest_jumped(/,/^}$/p' | sed '1i static int'
	sed -n '/^#define KF_AGAIN/,/^#define KF_DEEP/p' "$C"
	sed -n '/^static __attribute__((__noinline__)) int$/,/^}$/p' "$C" | sed -n '/^cohost_kernel_fault(/,/^}$/p' | sed '1i static int'
} > "$OUT/inc/cohost_part.inc"
for f in '^cohost_guest_jumped(' '^cohost_kernel_fault(' 'KF_AGAIN	' 'KF_DEEP'; do
	grep -q "$f" "$OUT/inc/cohost_part.inc" || { echo "FAIL: cohost.c has no '$f' where it was" >&2; exit 1; }
done

{
	for f in '^long os_cohost_guard(' '^void os_cohost_leave('; do sed -n "/$f/,/^}\$/p" "$C"; done
	for f in '^static void cohost_group_exit(' '^static void __noreturn cohost_oops('; do
		sed -n "/$f/,/^}\$/p" "$S/arch/um/kernel/cohost.c"
	done
} > "$OUT/inc/oops_part.inc"
for f in 'long os_cohost_guard(' 'void os_cohost_leave(' 'cohost_group_exit(void)' 'cohost_oops(const'; do
	grep -qF "$f" "$OUT/inc/oops_part.inc" || { echo "FAIL: no '$f' in the kernel tree where it was" >&2; exit 1; }
done

# 3) build and run
build() { # build <suffix> <options...>
	local x=$1; shift
	gcc -std=gnu11 -D_GNU_SOURCE -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare "$@" \
		-I"$OUT/inc" -o "$OUT/decide_test$x" "$HERE/decide_test.c"
	gcc -std=gnu11 -D_GNU_SOURCE -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare "$@" \
		-I"$OUT/inc" -o "$OUT/oops_test$x" "$HERE/oops_test.c"
	gcc -std=gnu11 -D_GNU_SOURCE -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare "$@" \
		-fno-stack-protector -fno-omit-frame-pointer -pthread -I"$OUT/inc" \
		-o "$OUT/crash_test$x" "$HERE/crash_test.c" "$S/arch/um/os-Linux/crash.c"
}
build -ubsan -O1 -fsanitize=undefined -fno-sanitize-recover=all
build -o2 -O2
for x in -ubsan -o2; do
	"$OUT/decide_test$x" | sed "s/^/[$x] /"
	"$OUT/oops_test$x" | sed "s/^/[$x] /"
	"$OUT/crash_test$x" "$OUT/log$x" | sed "s/^/[$x] /"
done
echo "all crash checks passed"
