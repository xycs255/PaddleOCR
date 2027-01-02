#!/bin/bash
# check-txq.sh - host unit test of what vector_kern.c tells the byte queue limits, and of ethtool -S (patch 0231), cloud only. The tx functions,
# the limits and their BUG_ON() are cut out of the kernel as they are and run on one CPU and on three: txq_test.c.
# Then ways to break them, each of which must be noticed. Never boots anything. check-wifi.sh runs it, too.
#
# usage: bash bench/uml/tests/wifi/check-txq.sh [outdir]     (default: a mktemp -d); half a minute
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"; mkdir -p "$OUT"
K="$S/arch/um/drivers/vector_kern.c"
need() { [ "$(grep -c '^}' "$1")" = "$2" ] || { echo "FAIL: the kernel looks different: $1" >&2; exit 1; }; }
L="$S/include/linux/dynamic_queue_limits.h"
{ sed -n '/^#define DQL_HIST_LEN/,/^void dql_init/p' "$L"; sed -n '/^#define POSDIFF/,$p' "$S/lib/dynamic_queue_limits.c"; } > "$OUT/dql.inc"
need "$OUT/dql.inc" 8
{ echo '#define CONFIG_BQL 1'
  for f in netdev_tx_sent_queue netdev_sent_queue netdev_tx_completed_queue netdev_completed_queue netdev_tx_reset_queue netdev_tx_reset_subqueue netdev_reset_queue; do
	sed -n "/^static inline void $f(/,/^}/p" "$S/include/linux/netdevice.h"
  done; } > "$OUT/bql.inc"
need "$OUT/bql.inc" 7
for s in vector_queue vector_estats vector_private; do sed -n "/^struct $s {/,/^};/p" "$S/arch/um/drivers/vector_kern.h"; done > "$OUT/vk.inc"
need "$OUT/vk.inc" 3
cut() {  # sed expression: the driver with it applied, the pieces, the program
	sed "$1" "$K" > "$OUT/kern.c"
	for f in 'void vector_reset_stats' 'int vector_advancehead' 'int vector_advancetail' 'int prep_msg' 'int vector_enqueue' 'int consume_vector_skbs' 'int vector_send' \
		'int vector_net_start_xmit' 'int vector_poll' 'void vector_reset_tx' 'void vector_net_tx_timeout' 'void vector_get_ethtool_stats'; do
		sed -n "/^static $f(/,/^}/p" "$OUT/kern.c"
	done > "$OUT/txq.inc"
	need "$OUT/txq.inc" 12
	gcc -std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused -Wno-sign-compare -Wno-missing-field-initializers -Wno-maybe-uninitialized -fsanitize=address,undefined \
		-fno-sanitize-recover=all -I"$OUT" "$HERE/txq_test.c" -o "$OUT/txq" -lpthread
}
cut ''
"$OUT/txq"
n=0
while read -r m; do
	n=$((n + 1))
	cut "$m"
	cmp -s "$K" "$OUT/kern.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
	timeout 60 "$OUT/txq" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	[ -z "${V:-}" ] || echo "     $m: $(grep -m1 -E 'FAIL|ERROR|error' "$OUT/neg.out")"
done <<'M'
/^static void vector_reset_tx(/,/^}/s/netdev_sent_queue(vp->dev, bytes)/(void)0/
/^static void vector_reset_tx(/,/^}/s/(qi->head + i) % qi->max_depth/i/
/^static void vector_reset_tx(/,/^}/s/i < depth/i < depth - 1/
/^static void vector_reset_tx(/,/^}/s/^		spin_\(un\)*lock(&qi->head_lock);//
/^static void vector_reset_tx(/,/^}/{s/netif_tx_lock_bh(vp->dev);/bh++;/;s/netif_tx_unlock_bh(vp->dev);/bh--;/}
/^static void vector_reset_tx(/,/^}/s/^		netdev_reset_queue(vp->dev);//
/^static void vector_reset_tx(/,/^}/s/^	napi_schedule(.*//
/^static void vector_reset_tx(/,/^}/s/^	netif_wake_queue(.*//
/^static void vector_reset_tx(/,/^}/s/^	netif_schedule_queue(.*//
/^static void vector_reset_tx(/,/^}/s/if (qi != NULL)/if (1)/
/^static int vector_enqueue(/,/^}/s/^		spin_\(un\)*lock(&qi->head_lock);//
/^static int vector_enqueue(/,/^}/s/^		netdev_completed_queue(.*//
/^static void vector_reset_stats(/,/^}/s/_bh(/(/
/^static void vector_get_ethtool_stats(/,/^}/s/^	memcpy(.*/	spin_lock(\&vp->rx_queue->head_lock); & spin_unlock(\&vp->rx_queue->head_lock);/
M
echo "ok   $n broken versions are noticed"
