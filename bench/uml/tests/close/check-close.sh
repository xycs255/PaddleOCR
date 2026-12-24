#!/bin/bash
# check-close.sh - host test of the kernel's close() (arch/um/os-Linux/close.c), cloud only. Never boots anything.
#  1) close.c, unchanged, linked with the NDK's static bionic and the options of the kernel's own link (LINK_WRAPS of
#     arch/um/Makefile), in host processes that share the program's image and the fd table as co-hosted ones do.
#     The same program without the options has to die: bionic's fdsan keeps a private table behind a shared pointer.
#  2) with KBIN=<linked kernel>: nothing in it reaches that table any more.
#
# usage: bash bench/uml/tests/close/check-close.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        KBIN=<vmlinux or linux, with symbols>    NDK=<ndk>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
fail() { echo "FAIL: $*" >&2; exit 1; }
echo "out dir: $OUT, sources from $S"

# 1) the program
if [ -n "${NO_FIX:-}" ]; then	# what it looks like without the fix
	SRC=(); WRAPS=()
else
	[ -s "$S/arch/um/os-Linux/close.c" ] || fail "no $S/arch/um/os-Linux/close.c (KSRC= names a kernel tree)"
	SRC=("$S/arch/um/os-Linux/close.c")
	WRAPS=($(sed -n 's/^LINK_WRAPS *+\{0,1\}= *//p' "$S/arch/um/Makefile" | tr ' ' '\n' |
		grep -vE '^(-Wl,--wrap,(malloc|free|calloc))?$' || true))
	[ "${#WRAPS[@]}" -gt 0 ] || fail "no wraps but malloc's in arch/um/Makefile"
fi
CC=("$NB/x86_64-linux-android30-clang" -static -O2 -g -Wall -Wextra -Werror -Wno-unused-parameter
	-Wl,--wrap,malloc -Wl,--wrap,free -Wl,--wrap,calloc)
"${CC[@]}" -o "$OUT/close_test" "$HERE/close_test.c" "${SRC[@]}" "${WRAPS[@]}"
"${CC[@]}" -o "$OUT/close_test-libc" "$HERE/close_test.c"
for lo in 40 200 3000; do
	rc=0; "$OUT/close_test" $lo > "$OUT/close-$lo.txt" || rc=$?
	[ $rc = 0 ] || { cat "$OUT/close-$lo.txt" >&2; fail "fds from $lo: exit status $rc"; }
	echo "ok: fds from $lo: three borrowers and the blocked thread close them, fclose() and closedir() too"
done
rc=0; "$OUT/close_test-libc" 40 > "$OUT/libc-40.txt" || rc=$?
[ $rc = 0 ] || fail "libc's own close(), fds from 40: exit status $rc, so the test is wrong"
rc=0; ( "$OUT/close_test-libc" 200 > "$OUT/libc-200.txt"; exit $? ) 2>/dev/null || rc=$?
[ $rc = 139 ] && [ "$(grep -c '^  borrower: lost' "$OUT/libc-200.txt")" = 2 ] ||
	{ cat "$OUT/libc-200.txt" >&2; fail "libc's own close(), fds from 200: exit status $rc, not 2 borrowers lost and 139"; }
echo "ok: with libc's own close() two of three borrowers are lost and the program ends with 139, below fd 128 none"

# 2) the kernel
if [ -n "${KBIN:-}" ]; then
	"$NB/llvm-objdump" -d --no-show-raw-insn "$KBIN" | awk '
		/^[0-9a-f]+ <.*>:$/ { f = $2; gsub(/[<>:]/, "", f); next }
		/<(close|android_fdsan_(close_with_tag|exchange_owner_tag|get_owner_tag)|_ZN11FdTableImplILm128EE2atEm)>$/ {
			t = $NF; gsub(/[<>]/, "", t)
			seen++
			if (f != "close" && f !~ /^android_fdsan_/) { print f " -> " t; bad++ }
		}
		END { if (!seen) print "no fdsan in it at all?"; exit bad || !seen }' > "$OUT/kbin.txt" ||
		{ head -20 "$OUT/kbin.txt" >&2; fail "$KBIN: $(wc -l < "$OUT/kbin.txt") ways to fdsan's table"; }
	echo "ok: $KBIN: nothing but fdsan itself refers to fdsan"
fi
echo "all close checks passed"
