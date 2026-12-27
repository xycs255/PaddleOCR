#!/bin/bash
# check-vnet.sh - host unit test of vec0:...,vnet=1 (patch 0191), cloud only. Two pieces are cut out of
# arch/um/drivers as they are: the question to vmnet (vector_user.c) and the rx queue (vector_kern.c, with fake skbs).
# With wifi=1 as well: check-wifi.sh.
# Then ways to break them, each of which must be noticed. Never boots anything; the offloads themselves (TSO, checksum)
# are the kernel's own code and need a real boot.
#
# usage: bash bench/uml/tests/vnet/check-vnet.sh [outdir]     (default: a mktemp -d); about a minute
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        VMNET=<a vmnet for this computer>: ask it, too (android/net/build.sh host)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um/drivers"
OUT="${1:-$(mktemp -d)}"; mkdir -p "$OUT"
grep -q bess_ask_vnet "$S/vector_user.c" 2>/dev/null || { echo "FAIL: $S has no vnet=1 for bess (KSRC= names a kernel tree)" >&2; exit 1; }
cut() {  # sed expression: the sources with it applied, the pieces, the two programs
	local t
	sed "$1" "$S/vector_user.c" > "$OUT/user.c"; sed "$1" "$S/vector_kern.c" > "$OUT/kern.c"
	sed -n '/^#define BESS_VNET_ASK/,/^}/p;/^static struct vector_fds \*user_init_unix_fds/,/^}/p' "$OUT/user.c" > "$OUT/ask.inc"
	{ sed -n '/^static void prep_queue_for_rx(/,/^}/p' "$OUT/kern.c"
	  sed -n '/^static struct sk_buff \*vector_copybreak(/,/^static int vector_net_start_xmit(/p' "$OUT/kern.c" | sed '$d'; } > "$OUT/rx.inc"
	grep -q '^static int vector_mmsg_rx' "$OUT/rx.inc" || { echo "FAIL: vector_kern.c looks different" >&2; exit 1; }
	for t in ask rx; do
		gcc -std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused -Wno-empty-body -Wno-sign-compare -Wno-missing-field-initializers -fsanitize=address,undefined -I"$OUT" "$HERE/${t}_test.c" -o "$OUT/$t" -lpthread
	done
}
cut ''
"$OUT/ask"
"$OUT/rx"
if [ -n "${VMNET:-}" ]; then
	for a in 1 0; do
		rm -f "$OUT/s"
		sleep 30 | "$VMNET" "$OUT/s" -vnet $a > "$OUT/vmnet.log" 2>&1 & p=$!
		for i in $(seq 100); do [ -S "$OUT/s" ] && break; sleep .05; done
		r=$("$OUT/ask" "$OUT/s"); echo "     vmnet -vnet $a says $r"
		kill $p; wait $p 2>/dev/null || true
		[ "${r%% *}" = $a ] || { echo "FAIL: vmnet -vnet $a: $r"; exit 1; }
	done
fi
n=0
while IFS='|' read -r t m; do
	n=$((n + 1))
	cut "$m"
	cmp -s "$S/vector_user.c" "$OUT/user.c" && cmp -s "$S/vector_kern.c" "$OUT/kern.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
	timeout 10 "$OUT/$t" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	:
done <<'M'
ask|s/while (n == 0 .. (n < 0 && errno == EINTR));/while (0);/
ask|s/^		if (left <= 0)$/		if (0)/
ask|s/if (n == len && memcmp(answer, BESS_VNET_ASK/if (n > 0 \&\& memcmp(answer, BESS_VNET_ASK/
ask|s/BESS_VNET_NO, len) == 0)/BESS_VNET_NO, 6) == 0)/
ask|s/^			os_close_file(fd);$/			;/
ask|s/^			vnet = 0;$/			vnet = 1;/
ask|s/^			goto again;$/			break;/
ask|s/^	result->vnet = vnet > 0;$/	result->vnet = want_vnet;/
rx|s/ && !um_wifi_deaf(vp->dev)//
rx|s/^		if (\*skbuff_vector != NULL) {$/		if (0) {/
rx|s/^				(\*skbuff_vector) = NULL;$/				(void)0;/
rx|s/len > VNET_COPYBREAK/len > 1000000/
rx|s/^		if (skb == NULL) {$/		if (0) {/
rx|s/^				vector_fix_truesize(skb);$/				;/
rx|s/^			(\*skbuff_vector) = NULL;$/			;/
rx|s/i++, mmsg_vector++, skbuff_vector++/i++, mmsg_vector++/
M
echo "ok   $n broken versions are noticed"
