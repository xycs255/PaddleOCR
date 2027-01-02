#!/bin/bash
# check-refpeek.sh - host unit test of um_ref_peek (mm/rmap.c, mm/vmscan.c, patch 0237), cloud only: does a page that nobody uses
#   any more still go, and does every other get the answer it gets with um_ref_peek=0? What it checks is in refpeek_test.c.
#   Then ways to break it, each of which must be noticed. Not covered: the rmap walk itself, the real LRU lists.
# usage: bash bench/uml/tests/refpeek/check-refpeek.sh     some seconds; KSRC=<kernel tree>, default: bench/uml/.work/src
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
grep -q 'folio_referenced_peek' "$S/mm/vmscan.c" || { echo "FAIL: $S has no um_ref_peek (KSRC= names a kernel tree)" >&2; exit 1; }
{
	sed -n '/^\/\* Flags for folio_pte_batch/,/^\/\*\*/p' "$S/mm/internal.h" | sed '$d'
	sed -n '/^static inline unsigned int folio_pte_batch_flags(/,/^}$/p' "$S/mm/internal.h"
	sed -n '/^unsigned int folio_pte_batch(/,/^}$/p' "$S/mm/util.c"
	sed -n '/^struct folio_referenced_arg {/,/^}/p;/^static bool folio_referenced_one(/,/^}$/p' "$S/mm/rmap.c"
	sed -n '/^static int __folio_referenced(/,/^}$/p;/^int folio_referenced(/,/^}$/p;/^int folio_referenced_peek(/,/^}$/p' "$S/mm/rmap.c"
	sed -n '/^enum folio_references {/,/^}/p;/^static enum folio_references folio_check_references(/,/^}$/p' "$S/mm/vmscan.c"
	# shrink_active_list(): what it does with one folio; false: it stays on the active list
	echo 'static bool demote(struct folio *folio, struct scan_control *sc) { vm_flags_t vm_flags; int nr_rotated = 0, once = 1; while (once--) {'
	sed -n '/Referenced or rmap lock contention: rotate/,/folio_clear_active(folio);/p' "$S/mm/vmscan.c"
	echo 'return true; } return false; }'
} > "$OUT/real"
t() { cp "$1" "$OUT/cut.inc"; gcc -std=gnu11 -O1 -g -w -fsanitize=address,undefined -I"$OUT" "$HERE/refpeek_test.c" -o "$OUT/t"; "$OUT/t" 2>&1 || true; }
bad=0; r=$(t "$OUT/real"); echo "$r"; grep -q '^ok' <<< "$r" || bad=1
while IFS='|' read -r name how; do
	sed "$how" "$OUT/real" > "$OUT/m"; ! cmp -s "$OUT/real" "$OUT/m" || { echo "BAD: $name changes nothing"; bad=1; }
	r=$(t "$OUT/m"); if grep -q FAIL <<< "$r"; then echo "noticed: $name: $(grep -m1 FAIL <<< "$r")"; else echo "BAD: $name not noticed"; bad=1; fi
done <<'M'
the active list only looks, too|/^static bool demote/,$s/folio_referenced(folio, 0, /folio_referenced_peek(folio, /
of a large folio only the first page counts|s/max_nr, FPB_MERGE_YOUNG_DIRTY/max_nr, 0/
PG_referenced is asked for again at the end|s/folio_test_clear_referenced(folio) || peek/folio_test_clear_referenced(folio)/
it looks without PG_referenced, too|s/ \&\& folio_test_referenced(folio);/;/
the look clears the bit|s/if (pra->peek) {/if (0) {/
M
[ $bad = 0 ] && echo "all good" || { echo "something is wrong"; exit 1; }
