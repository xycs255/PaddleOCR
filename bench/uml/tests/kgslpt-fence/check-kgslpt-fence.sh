#!/bin/bash
# check-kgslpt-fence.sh - host unit tests of what the kgsl passthrough has besides its engine, cloud
# only: the fences and the wait for a time stamp (kgslpt_fence.c, kgslpt_fence_user.c, kgslpt_wait.c)
# and the count of objects and memory (kgslpt_mem.c). The kernel's own files, unchanged, run in a
# process with stand-ins for the kernel (kshim.h) and for the phone's driver, under ASan + UBSan and
# under TSan. Never boots anything, never touches a device.
#
# usage: bash bench/uml/tests/kgslpt-fence/check-kgslpt-fence.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>  take the sources from there; default: put together from bench/uml/patches
#        (KSRC is also where rbtree comes from: tools/lib/rbtree.c, not in any patch, so without KSRC
#        set KTREE=<any kernel tree>, or mem_test is left out)
#        STRESS_MS (default 3000)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
D=arch/um/drivers
FILES=(kgslpt_fence.c kgslpt_fence.h kgslpt_fence_user.c kgslpt_fence_user.h kgslpt_wait.c kgslpt_mem.c kgslpt_uapi.h hostfd.h)
echo "out dir: $OUT"

# 1) the sources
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

# 2) empty files for what they #include: kshim.h has it all
SH="$OUT/shim"
rm -rf "$SH"; mkdir -p "$SH"
sed -n 's/^#include <\(.*\)>$/\1/p' "$S/$D"/kgslpt_{fence.c,fence.h,wait.c,mem.c} | sort -u | while read -r h; do
	# a program's own <errno.h> and <limits.h> need the real ones
	case $h in linux/rbtree.h|linux/errno.h|linux/limits.h) continue ;; esac
	mkdir -p "$SH/$(dirname "$h")"; : > "$SH/$h"
done
mkdir -p "$SH/norb/linux"; : > "$SH/norb/linux/rbtree.h"
KT="${KSRC:-${KTREE:-}}"
if [ -n "$KT" ]; then	# tools/ has an rbtree for programs; its header is all that meets kshim.h
	mkdir -p "$SH/rb/linux"
	cp "$KT"/tools/include/linux/rbtree.h "$SH/rb/linux/"
	for h in kernel stddef; do : > "$SH/rb/linux/$h.h"; done
fi
W=(-std=gnu11 -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -pthread)
build() { # build <suffix> <options...>
	local x=$1 k o=(); shift
	for k in fence wait; do
		gcc "${W[@]}" "$@" -I"$HERE" -I"$SH" -I"$SH/norb" -include kshim.h -c -o "$OUT/$k$x.o" "$S/$D/kgslpt_$k.c"
		o+=("$OUT/$k$x.o")
	done
	gcc "${W[@]}" "$@" -c -o "$OUT/user$x.o" "$S/$D/kgslpt_fence_user.c"
	gcc "${W[@]}" "$@" -I"$HERE" -I"$SH" -I"$SH/norb" -I"$S/$D" -Wl,--wrap=epoll_ctl,--wrap=epoll_wait -o "$OUT/fence_test$x" \
		"$HERE/fence_test.c" "$HERE/kshim.c" "${o[@]}" "$OUT/user$x.o"
	[ -n "$KT" ] || return 0
	gcc "${W[@]}" "$@" -w -I"$KT/tools/include" -c -o "$OUT/rbtree$x.o" "$KT/tools/lib/rbtree.c"
	gcc "${W[@]}" "$@" -DSHIM_RBTREE -I"$HERE" -I"$SH/rb" -I"$SH" -include kshim.h -I"$S/$D" \
		-o "$OUT/mem_test$x" "$HERE/mem_test.c" "$HERE/kshim.c" "$S/$D/kgslpt_mem.c" "$OUT/rbtree$x.o"
}
build -asan -O1 -fsanitize=address,undefined -fno-sanitize-recover=all
build -tsan -O1 -fsanitize=thread
build -o2 -O2
echo "ok: built (ASan + UBSan, TSan, -O2; -Werror)"

# 3) run
export ASAN_OPTIONS=detect_leaks=1 UBSAN_OPTIONS=print_stacktrace=1
# only one thing is known to race, and may: two tasks that ask for the same fence write the same
# request into its buffer (kgslpt_fd_ready())
echo 'race:kgslpt_fd_ready' > "$OUT/tsan.supp"
export TSAN_OPTIONS="halt_on_error=1 suppressions=$OUT/tsan.supp"
for x in -asan -tsan -o2; do
	"$OUT/fence_test$x" "${STRESS_MS:-3000}" | sed "s/^/[$x] /"
	"$OUT/fence_test$x" --no-irq | sed "s/^/[$x] /"
	if [ -n "$KT" ]; then
		"$OUT/mem_test$x" | sed "s/^/[$x] /"
	else
		echo "skipped: mem_test (no kernel tree for rbtree.c)"
	fi
done
echo "all kgslpt fence checks passed"
