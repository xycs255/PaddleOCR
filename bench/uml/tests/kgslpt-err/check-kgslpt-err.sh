#!/bin/bash
# check-kgslpt-err.sh - host unit test of what /proc/kgslpt says about calls that the phone's kgsl
# refused (kgslpt_err.c): the kernel's own file, unchanged, with stand-ins for the kernel and for
# the phone's driver, under ASan + UBSan and under TSan. Never boots anything, never touches a device.
#
# usage: bash bench/uml/tests/kgslpt-err/check-kgslpt-err.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>  take the sources from there; default: put together from bench/uml/patches
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
D=arch/um/drivers
FILES=(kgslpt_err.c kgslpt_err.h kgslpt_marshal.h kgslpt_rules.c kgslpt_uapi.h)
echo "out dir: $OUT"
if [ -n "${KSRC:-}" ]; then
	S="$KSRC"
else
	S="$(mktemp -d "$OUT/src.XXXXXX")"
	git init -q "$S"	# or git apply looks for the paths in a repository around it
	INC=(); PAT=()
	for f in "${FILES[@]}"; do INC+=("--include=$D/$f"); PAT+=(-e "^+++ b/$D/$f\$"); done
	while read -r p; do (cd "$S" && git apply "${INC[@]}" "$p"); done \
		< <(grep -l "${PAT[@]}" "$REPO"/bench/uml/patches/[0-9]*.patch)
fi
for f in "${FILES[@]}"; do
	[ -s "$S/$D/$f" ] || { echo "FAIL: no $f (not a patch yet? KSRC= names a tree)" >&2; exit 1; }
done
echo "ok: sources from ${KSRC:-the patches}"

# empty files for what it #includes: kshim.h has it all
SH="$OUT/shim"
rm -rf "$SH"; mkdir -p "$SH/linux"
sed -n 's/^#include <\(.*\)>$/\1/p' "$S/$D"/kgslpt_err.[ch] | sort -u | while read -r h; do
	case $h in linux/errno.h|linux/limits.h) continue ;; esac	# the program's own headers need the real ones
	mkdir -p "$SH/$(dirname "$h")"; : > "$SH/$h"
done
export ASAN_OPTIONS=detect_leaks=1 UBSAN_OPTIONS=print_stacktrace=1 TSAN_OPTIONS=halt_on_error=1
i=0
for o in "-O1 -fsanitize=address,undefined -fno-sanitize-recover=all" "-O1 -fsanitize=thread" "-O2"; do
	i=$((i + 1))
	# shellcheck disable=SC2086
	gcc -std=gnu11 -g -Wall -Wextra -Werror -Wno-sign-compare -pthread $o -I"$HERE" -I"$SH" -I"$S/$D" -include kshim.h \
		-o "$OUT/err_test$i" "$HERE/err_test.c" "$S/$D/kgslpt_err.c" "$S/$D/kgslpt_rules.c"
	for a in "" --faults --threads; do
		# shellcheck disable=SC2086
		"$OUT/err_test$i" $a | sed "s/^/[$o] $a /"
	done
done
echo "all kgslpt err checks passed"
