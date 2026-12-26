#!/bin/bash
# check-locknap.sh - host unit test of um_lock_nap_us= (kernel/lock_nap.c, os-Linux/lock_nap.c, arm64/um's
#   asm/qspinlock.h), cloud only. The kernel's own code is cut out as it is (cut.py), the generic slow path of the queued
#   spinlock with it, and runs with threads for CPUs (lock_test.c). Then ways to break it (MUT in cut.py), each of which
#   must be noticed. Never boots anything.
#
# Not covered: arm64's memory order (the lock is taken with the same atomic_try_cmpxchg_acquire() as in the generic fast
#   path, and given back by the generic unlock), the syscall instruction, interrupts and the ways into a borrower. That the
#   kernel's slow path really has the switch: OBJ=<build dir> looks at the machine code. user_ptl_lock(), which naps as
#   well and may go without the lock: tests/tlbsync.
#
# usage: bash bench/uml/tests/locknap/check-locknap.sh [outdir]     (default: a mktemp -d); under a minute on 4 cores
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        OBJ=<a kernel's build directory>, for the look at queued_spin_lock_slowpath; ONLY=real: without the broken ones
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/arch/um/kernel/lock_nap.c" ] || { echo "FAIL: $S has no um_lock_nap_us (KSRC= names a kernel tree)" >&2; exit 1; }
[ "$(uname -m)" = x86_64 ] || { echo "FAIL: this one runs on x86-64 only" >&2; exit 1; }
build() { mkdir -p "$OUT/$1"; python3 -I "$HERE/cut.py" "$S" "$OUT/$1" ${2:-} && gcc -std=gnu11 -O2 -g -Wall -Wno-unused -I"$OUT/$1" -I"$HERE" "$HERE/lock_test.c" -o "$OUT/$1/t" -lpthread; }
bad=0
build real
run() { timeout 60 "$OUT/real/t" "$@" || { echo "BAD: $*"; bad=1; }; }
for n in 4 8 16; do for us in 0 100; do run excl $us $n; done; done
run excl 1 8
for t in off short long again slack; do run $t; done
if [ -n "${OBJ:-}" ]; then
	D="${OBJDUMP:-/opt/android-sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objdump}"
	"$D" -dr --disassemble-symbols=queued_spin_lock_slowpath "$OBJ/kernel/locking/qspinlock.o" > "$OUT/dis"
	{ grep -q 'um_lock_nap_us' "$OUT/dis" && grep -q 'um_virt_spin_lock' "$OUT/dis"; } && echo "the kernel's slow path asks um_lock_nap_us" ||
		{ echo "BAD: $OBJ/kernel/locking/qspinlock.o is not built with arm64/um's asm/qspinlock.h"; bad=1; }
fi
[ "${ONLY:-}" != real ] || exit $bad
while read -r v t; do
	build "$v" "$v"
	if r=$(timeout 20 "$OUT/$v/t" $t 2>&1) || ! grep -q FAIL <<< "$r"; then echo "BAD: $v not noticed: $r"; bad=1; else echo "noticed: $v: $(grep -m1 FAIL <<< "$r")"; fi
	rm -rf "${OUT:?}/$v"
done < "$OUT/real/muts"
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
