#!/bin/bash
# check-psi.sh - host unit test of um_psi_any= (patch 0185), cloud only: who gets which PSI window. The switch and the
# front of psi_trigger_create() are cut out of kernel/sched/psi.c as they are. Without the switch it must answer as before
# for every uid; then ways to break it, each of which must be noticed. Never boots anything.
# What a trigger does later is the kernel's own code, unchanged. With the real kernel: "psi.system" in vinit/kcheck.c.
#
# usage: bash bench/uml/tests/psi/check-psi.sh [outdir]     (default: a mktemp -d); a few seconds
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"; mkdir -p "$OUT"
C="$S/kernel/sched/psi.c"
grep -q um_psi_any "$C" 2>/dev/null || { echo "FAIL: $S has no um_psi_any (KSRC= names a kernel tree)" >&2; exit 1; }
cut() {  # sed expression: psi.c with it applied, the two pieces
	sed "$1" "$C" > "$OUT/psi.c"
	sed -n '/^static bool um_psi_any/,/^core_param(um_psi_any/p' "$OUT/psi.c" > "$OUT/param.inc"
	{ sed -n '/^struct psi_trigger \*psi_trigger_create(/,/^	t = kmalloc/p' "$OUT/psi.c" | sed '$d'
	  printf '\t(void)group; (void)of; (void)t; (void)state;\n\treturn privileged ? POLL : AVGS;\n}\n'; } > "$OUT/trig.inc"
	[ "$(grep -c 'privileged = ' "$OUT/trig.inc")" = 1 ] || { echo "FAIL: psi_trigger_create() looks different" >&2; exit 1; }
	gcc -std=gnu11 -g -O1 -Wall -Wextra -Werror -Wno-unused -Wno-sign-compare -fsanitize=address,undefined -I"$OUT" "$HERE/psi_test.c" -o "$OUT/t"
}
cut ''
"$OUT/t"
n=0
for m in 's/(um_psi_any && from_kuid/(from_kuid/' 's/^static bool um_psi_any;/static bool um_psi_any = true;/' 's/(um_psi_any && .* < 10000)/um_psi_any/' \
	's/f_cred->euid) < 10000/f_cred->euid) <= 10000/' 's/f_cred->euid) < 10000/f_cred->uid) < 10000/' 's/from_kuid(&init_user_ns, file->f_cred->euid)/from_kuid(\&init_user_ns, current_euid())/' \
	's/from_kuid(&init_user_ns, file/from_kuid(\&other_ns, file/' 's/CAP_SYS_RESOURCE) ||$/CAP_SYS_RESOURCE) \&\&/' 's/< 10000)/% 100000 < 10000)/' \
	's/^core_param(um_psi_any, um_psi_any, bool, 0444)/core_param(um_psi_any, um_psi_any, bool, 0644)/'; do
	n=$((n + 1))
	cut "$m"
	cmp -s "$C" "$OUT/psi.c" && { echo "FAIL: nothing to break: $m"; exit 1; }
	"$OUT/t" > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	grep -q '^FAIL' "$OUT/neg.out" || { echo "FAIL: broke in another way: $m"; exit 1; }
done
echo "ok   $n broken versions are noticed"
