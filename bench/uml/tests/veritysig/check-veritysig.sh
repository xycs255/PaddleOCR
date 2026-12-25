#!/bin/bash
# check-veritysig.sh - host unit test of the switch um_verity_sig (patch 0126), cloud only: without it the kernel has to
# answer as one built without CONFIG_FS_VERITY_BUILTIN_SIGNATURES, with it as upstream. fs/verity/init.c and signature.c
# are compiled unchanged, with the option and without, against a small stand-in for the kernel. Never boots anything.
#
# usage: bash bench/uml/tests/veritysig/check-veritysig.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/fs/verity/signature.c" ] || { echo "FAIL: no $S/fs/verity/signature.c (KSRC= names a kernel tree)" >&2; exit 1; }
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc/linux"
cp "$S/fs/verity/init.c" "$S/fs/verity/signature.c" "$OUT/inc/"
# their private header: only the part about signature.c, the test has what is left
{ echo '#pragma once'; echo '#include "kshim.h"'
  sed -n '/^\/\* signature.c \*\/$/,/^#endif/p' "$S/fs/verity/fsverity_private.h"; } > "$OUT/inc/fsverity_private.h"
grep -q fsverity_verify_signature "$OUT/inc/fsverity_private.h" || { echo "FAIL: nothing about signature.c in fsverity_private.h" >&2; exit 1; }
sed -n 's/^#include <\(.*\)>$/\1/p' "$OUT"/inc/*.c | sort -u | while read -r h; do echo '#pragma once' > "$OUT/inc/$h"; done
for o in -DCONFIG_FS_VERITY_BUILTIN_SIGNATURES -DWITHOUT; do
	gcc -std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-unused-function -Wno-sign-compare \
		-Wno-type-limits -fsanitize=address,undefined -fno-sanitize-recover=all -DCONFIG_SYSCTL $o \
		-I"$OUT/inc" -I"$HERE" -o "$OUT/veritysig" "$HERE/veritysig_test.c"
	"$OUT/veritysig"
done
