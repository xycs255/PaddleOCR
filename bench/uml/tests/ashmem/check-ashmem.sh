#!/bin/bash
# check-ashmem.sh - host unit test of mm/memfd.c's answers to the /dev/ashmem requests (patch 0121), cloud only.
# The functions are cut out of the file, unchanged, and run on made-up files. Never boots anything.
#
# usage: bash bench/uml/tests/ashmem/check-ashmem.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/inc"
[ -s "$S/mm/memfd.c" ] || { echo "FAIL: no $S/mm/memfd.c (KSRC= names a kernel tree)" >&2; exit 1; }
sed -n '/^struct ashmem_pin {/,/^SYSCALL_DEFINE2(memfd_create/p' "$S/mm/memfd.c" |
	sed -n '1,/^long memfd_ashmem_ioctl(/p;' > "$OUT/inc/head.inc"
sed -n '/^long memfd_ashmem_ioctl(/,/^}$/p' "$S/mm/memfd.c" | sed 1d > "$OUT/inc/tail.inc"
cat "$OUT/inc/head.inc" "$OUT/inc/tail.inc" > "$OUT/inc/ashmem_part.inc"
for f in 'memfd_is_memfd(struct' 'memfd_ashmem_prot(struct' 'memfd_ashmem_set_prot(struct' 'case ASHMEM_GET_PIN_STATUS'; do
	grep -qF "$f" "$OUT/inc/ashmem_part.inc" || { echo "FAIL: memfd.c has no '$f' where it was" >&2; exit 1; }
done
grep -q 'unlocked_ioctl	= memfd_ashmem_ioctl' "$S/mm/shmem.c" || { echo "FAIL: shmem.c does not use it" >&2; exit 1; }
gcc -std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -fsanitize=address,undefined \
	-fno-sanitize-recover=all -I"$OUT/inc" -o "$OUT/ashmem_test" "$HERE/ashmem_test.c"
"$OUT/ashmem_test"
