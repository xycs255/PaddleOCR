#!/bin/bash
# check-ashmem.sh - host unit test of mm/memfd.c's answers to the /dev/ashmem requests (patch 0121) and of what a region
# without PROT_WRITE lets map (patch 0189, memfd_ashmem_ro), cloud only.
# The functions are cut out of the file, unchanged, and run on made-up files. Never boots anything.
# For 0189 then ways to break it, each of which must be noticed. region_live.c asks the kernel it runs on, with real
# system calls; here that is one without the change, and it must say so. On one with it all are ok: not tried here.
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

# 0189: a read-only region and private writable mappings
grep -q '^static bool memfd_ashmem_ro' "$S/mm/memfd.c" || { echo "skipped: no memfd_ashmem_ro in this tree (patch 0189)"; exit 0; }
{ sed -n '/^static bool memfd_is_memfd(/,/^}/p;/^static .*is_write_sealed(/,/^}/p;/^static int check_write_seal(/,/^}/p' "$S/mm/memfd.c"
  sed -n '/^static bool memfd_ashmem_ro/,/^int memfd_check_seals_mmap/p' "$S/mm/memfd.c" | sed '$d'
  sed -n '/^int memfd_check_seals_mmap(/,/^}/p' "$S/mm/memfd.c"; } > "$OUT/inc/part.inc"
region() { gcc -std=gnu11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused -fsanitize=address,undefined -I"$1" -o "$1/region_unit" "$HERE/region_unit.c" && "$1/region_unit"; }
region "$OUT/inc"
bad=0
while IFS='@' read -r name from to; do
	mkdir -p "$OUT/mut"
	python3 -I - "$OUT/inc/part.inc" "$OUT/mut/part.inc" "$from" "$to" <<-'PY'
	import sys
	s = open(sys.argv[1]).read(); a, b = sys.argv[3:5]
	assert s.count(a) == 1, (a, s.count(a))
	open(sys.argv[2], 'w').write(s.replace(a, b))
	PY
	if r=$(region "$OUT/mut" 2>&1) || ! grep -q '^FAIL [0-9]' <<< "$r"; then echo "BAD: $name not noticed: $r"; bad=1; else echo "noticed: $name: $(grep -m1 '^FAIL' <<< "$r")"; fi
	rm -rf "$OUT/mut"
done <<'MUT'
nothing refused@if (memfd_ashmem_ro && @if (0 && 
no switch@if (memfd_ashmem_ro && @if (
read-only mappings too@(*vm_flags_ptr & VM_WRITE) && memfd_is@memfd_is
ART's jit-zygote-cache too@F_SEAL_SEAL | F_SEAL_WRITE)) == region@F_SEAL_WRITE)) == region
those sealed with F_SEAL_WRITE too@(region | F_SEAL_SEAL | F_SEAL_WRITE)@(region | F_SEAL_SEAL)
any with F_SEAL_FUTURE_WRITE@== region &&@& F_SEAL_FUTURE_WRITE &&
not with F_SEAL_EXEC@(seals & (region | F_SEAL_SEAL | F_SEAL_WRITE)) == region@seals == region
not only memfds@memfd_is_memfd(file);@(file != 0);
MUT
[ $bad = 0 ] || exit 1
gcc -Wall -Wextra -Wno-unused-result -Wno-misleading-indentation -o "$OUT/region_live" "$HERE/region_live.c"
live=$("$OUT/region_live") && rc=0 || rc=$?
wrong=$(grep -c 'WRONG$' <<< "$live" || true)
case "$rc $wrong" in
"1 3") echo "region_live: this machine's kernel is without the change, and the test says so" ;;
"0 0") echo "region_live: ok, this machine's kernel has the change" ;;
*) echo "$live"; echo "FAIL: region_live: $rc, $wrong wrong"; exit 1 ;;
esac
