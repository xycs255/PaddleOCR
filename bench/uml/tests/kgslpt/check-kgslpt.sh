#!/bin/bash
# check-kgslpt.sh - host unit tests of the kgsl passthrough engine, cloud only: compiles the
# engine sources taken from the kernel patches (every one that touches them, in order) and runs
# kgslpt_marshal_test.c under ASan/UBSan (gcc and clang) and TSan. Never boots anything,
# never touches a device.
#
# usage: bash bench/uml/tests/kgslpt/check-kgslpt.sh [outdir]      (default: a mktemp -d)
# env:   KGSLPT_FUZZ_ITERS (default 2000000)   KGSLPT_CONC_CALLS (default 100000)
#        SKIP_CLANG=1 / SKIP_TSAN=1 to leave those out
#        KGSLPT_SRC=<kernel tree>  take the sources from there: work that is not a patch yet
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
T="$(mktemp -d "$OUT/src.XXXXXX")"
FAILED=0
fail() { echo "FAIL: $*" >&2; FAILED=1; }
ok() { echo "ok: $*"; }
echo "out dir: $OUT"

# 1) the engine as the patches leave it, or as it is in a work tree
D="$T/arch/um/drivers"
FILES=(kgslpt_marshal.c kgslpt_marshal.h kgslpt_rules.c kgslpt_uapi.h kgslpt_test.c)
if [ -n "${KGSLPT_SRC:-}" ]; then
	mkdir -p "$D"
	for f in "${FILES[@]}"; do cp "$KGSLPT_SRC/arch/um/drivers/$f" "$D/$f"; done
	FROM="$KGSLPT_SRC"
else
	INC=(); PAT=()
	for f in "${FILES[@]}"; do INC+=("--include=arch/um/drivers/$f"); PAT+=(-e "^+++ b/arch/um/drivers/$f\$"); done
	mapfile -t PATCHES < <(grep -l "${PAT[@]}" "$REPO"/bench/uml/patches/*.patch)
	git -C "$T" init -q	# or git apply looks for the paths in a repository around $T
	for p in "${PATCHES[@]}"; do (cd "$T" && git apply "${INC[@]}" "$p"); done
	FROM="${#PATCHES[@]} patches, the last is $(basename "${PATCHES[-1]}")"
fi
for f in "${FILES[@]}"; do
	[ -s "$D/$f" ] || { echo "FAIL: no $f in $FROM" >&2; exit 1; }
done
ok "engine sources taken from $FROM"

# 2) no dependency on any header: -nostdinc -ffreestanding, with the kernel's frame limit
CCS=(gcc)
[ -z "${SKIP_CLANG:-}" ] && command -v clang >/dev/null && CCS+=(clang)
for cc in "${CCS[@]}"; do
	for f in kgslpt_marshal.c kgslpt_rules.c; do
		"$cc" -nostdinc -ffreestanding -std=gnu11 -Wall -Wextra -Werror -Wframe-larger-than=512 \
			-fno-strict-aliasing -O2 -c -o "$OUT/$cc-${f%.c}.o" "$D/$f"
	done
	# the objects have no undefined symbols: the engine needs nothing from a C library
	undef=$( { nm -u "$OUT/$cc-kgslpt_marshal.o"; nm -u "$OUT/$cc-kgslpt_rules.o"; } | grep -v '^$' || true)
	if [ -n "$undef" ]; then
		fail "$cc: engine objects have undefined symbols: $undef"
	else
		ok "$cc: -nostdinc -ffreestanding -Werror, frame < 512, no undefined symbols"
	fi
done

# 3) the test
CF=(-std=gnu11 -Wall -Wextra -Werror -g -I"$D" -I"$REPO/bench/native" -pthread)
SRCS=("$HERE/kgslpt_marshal_test.c" "$D/kgslpt_marshal.c" "$D/kgslpt_rules.c")
export ASAN_OPTIONS=detect_leaks=1:abort_on_error=0
export UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1
# can this compiler link a sanitizer runtime? (some clang installs have none: then clang runs
# with trapping UBSan only, and ASan/TSan come from gcc)
can_san() { # can_san <cc> <sanitizer list>
	echo 'int main(void){return 0;}' > "$OUT/probe.c"
	"$1" -fsanitize="$2" -o "$OUT/probe.out" "$OUT/probe.c" >/dev/null 2>&1
}
for cc in "${CCS[@]}"; do
	if can_san "$cc" address,undefined; then
		"$cc" "${CF[@]}" -O1 -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/t-$cc-asan" "${SRCS[@]}"
		"$OUT/t-$cc-asan" | tail -n 3 | sed "s/^/[$cc asan+ubsan] /"
		ok "$cc: ASan + UBSan run clean"
	else
		"$cc" "${CF[@]}" -O1 -fsanitize=undefined -fsanitize-trap=undefined -o "$OUT/t-$cc-ubtrap" "${SRCS[@]}"
		"$OUT/t-$cc-ubtrap" | tail -n 3 | sed "s/^/[$cc ubsan-trap] /"
		ok "$cc: no ASan runtime here; UBSan (trapping) run clean"
	fi
	"$cc" "${CF[@]}" -O2 -o "$OUT/t-$cc-o2" "${SRCS[@]}"
	"$OUT/t-$cc-o2" >/dev/null
	ok "$cc: -O2 run clean"
	KGSLPT_TABLE=qcom "$OUT/t-$cc-o2" >/dev/null
	ok "$cc: the same with the rules of kgslpt_profile=qcom"
done
if [ -z "${SKIP_TSAN:-}" ]; then
	for cc in "${CCS[@]}"; do
		can_san "$cc" thread || { echo "note: $cc has no TSan runtime here, skipped"; continue; }
		"$cc" "${CF[@]}" -O2 -fsanitize=thread -o "$OUT/t-$cc-tsan" "${SRCS[@]}"
		TSAN_OPTIONS=halt_on_error=1 KGSLPT_FUZZ_ITERS=200000 "$OUT/t-$cc-tsan" | tail -n 1 | sed "s/^/[$cc tsan] /"
		ok "$cc: TSan run clean (4 threads sharing one kp_stats)"
	done
fi

# 4) the in-kernel selftest (/proc/kgslpt-test) on the host, through stand-ins for the kernel APIs
SHIM="$T/shim"; mkdir -p "$SHIM/linux"
for h in errno init kernel ktime math64 mm proc_fs sched seq_file slab stdarg string; do : > "$SHIM/linux/$h.h"; done
: > "$SHIM/os.h"
for cc in "${CCS[@]}"; do
	san=()
	can_san "$cc" address,undefined && san=(-fsanitize=address,undefined -fno-sanitize-recover=all)
	"$cc" -std=gnu11 -Wall -Wextra -Werror -Wno-unused-function -Wno-unused-parameter -Wno-format-zero-length -g -O1 "${san[@]}" -idirafter "$SHIM" -I"$D" \
		-o "$OUT/ktest-$cc" "$HERE/kgslpt_test_host.c" "$D/kgslpt_marshal.c" "$D/kgslpt_rules.c"
	"$OUT/ktest-$cc" > "$OUT/ktest-$cc.txt" || { cat "$OUT/ktest-$cc.txt"; echo "FAIL: $cc: kgslpt_test.c" >&2; exit 1; }
	tail -n 1 "$OUT/ktest-$cc.txt" | sed "s/^/[$cc] /"
	ok "$cc: kgslpt_test.c steps all PASS on the host${san:+ (ASan + UBSan)}"
done
[ "$FAILED" = 0 ] || exit 1
echo "all kgslpt checks passed"
