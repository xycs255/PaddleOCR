#!/bin/bash
# check-quota2.sh - host unit test of net/netfilter/xt_quota2.c and xt_IDLETIMER.c (patch 0123), cloud only.
# Both files are compiled unchanged against a small stand-in for the kernel (kshim.h) and run on made-up packets,
# rules and files, with the address, undefined-behaviour and thread checkers. Never boots anything.
#
# usage: bash bench/uml/tests/quota2/check-quota2.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        IPTABLES="<file>..."  iptables programs out of official images (/system/bin/iptables): compare the structs with
#                              the ones they were built with. Without it only the numbers noted in the test are checked
#        KBUILD=<kernel build dir>  with IPTABLES: also every other extension that netd uses
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
[ -s "$S/net/netfilter/xt_quota2.c" ] || { echo "FAIL: no $S/net/netfilter/xt_quota2.c (KSRC= names a kernel tree)" >&2; exit 1; }
grep -q XT_MATCH_QUOTA2 "$S/net/netfilter/Makefile" || { echo "FAIL: the Makefile does not build it" >&2; exit 1; }
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc/linux/netfilter" "$OUT/inc/net"
cp "$S/net/netfilter/xt_quota2.c" "$S/net/netfilter/xt_IDLETIMER.c" "$OUT/inc/"
# the kernel headers they include are empty here, kshim.h has what is needed; the two with the structs are the real ones
sed -n 's/^#include <\(.*\)>$/\1/p' "$OUT"/inc/*.c | sort -u | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	case "$h" in
	linux/types.h) ;;
	linux/netfilter/xt_quota2.h) cp "$S/include/$h" "$OUT/inc/$h" ;;
	linux/netfilter/xt_IDLETIMER.h) cp "$S/include/uapi/$h" "$OUT/inc/$h" ;;
	*) echo '#pragma once' > "$OUT/inc/$h" ;;
	esac
done
CF=(-std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -Wno-pointer-sign -Wno-unused-parameter
    -Wno-stringop-truncation -DCONFIG_NETFILTER_XT_MATCH_QUOTA2_LOG -I"$OUT/inc" -I"$HERE")
for t in quota2 idletimer; do
	gcc "${CF[@]}" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/$t" "$HERE/${t}_test.c" -pthread
	"$OUT/$t"
done
gcc "${CF[@]}" -fsanitize=thread -o "$OUT/quota2-tsan" "$HERE/quota2_test.c" -pthread
TSAN_OPTIONS=halt_on_error=1 "$OUT/quota2-tsan"
if [ -n "${IPTABLES:-}" ]; then
	# shellcheck disable=SC2086
	python3 -I "$HERE/iptables-ext.py" $IPTABLES ${KBUILD:+--kernel "$KBUILD"}
else
	echo "IPTABLES is not set: the structs were not compared with a program out of an image"
fi
