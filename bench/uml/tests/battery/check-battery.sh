#!/bin/bash
# check-battery.sh - host unit test of arch/um/drivers/battery_kern.c (patch 0125), cloud only: which command line gives
# which devices, what Android's health service reads out of them, that no line of the App can make Android turn itself
# off, and how often there is a change event. The driver is compiled unchanged against a small stand-in for the kernel
# (kshim.h); the enums and the words in sysfs are the kernel's own. Never boots anything.
#
# usage: bash bench/uml/tests/battery/check-battery.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
D=arch/um/drivers/battery_kern.c
[ -s "$S/$D" ] || { echo "FAIL: no $S/$D (KSRC= names a kernel tree)" >&2; exit 1; }
grep -q 'CONFIG_UML_BATTERY) += battery_kern.o' "$S/arch/um/drivers/Makefile" || { echo "FAIL: the Makefile does not build it" >&2; exit 1; }
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc"
cp "$S/$D" "$OUT/inc/"
# the headers it includes are empty here, kshim.h has what is needed
sed -n 's/^#include <\(.*\)>$/\1/p' "$OUT/inc/battery_kern.c" | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	echo '#pragma once' > "$OUT/inc/$h"
done
H="$S/include/linux/power_supply.h" T="$S/drivers/power/supply/power_supply_sysfs.c"
{ sed -n '/^enum .*{$/,/^};$/p' "$H"
  for s in 'union power_supply_propval' 'struct power_supply_config' 'struct power_supply_desc'; do sed -n "/^$s {/,/^};/p" "$H"; done; } > "$OUT/inc/psy.inc"
for t in TYPE STATUS HEALTH TECHNOLOGY; do sed -n "/^static const char \* const POWER_SUPPLY_${t}_TEXT\[\]/,/^};/p" "$T"; done > "$OUT/inc/text.inc"
[ "$(grep -c '_TEXT\[\]' "$OUT/inc/text.inc")" = 4 ] && grep -q '^struct power_supply_desc' "$OUT/inc/psy.inc" ||
	{ echo "FAIL: the kernel's power supply class looks different" >&2; exit 1; }
gcc -std=gnu11 -D_GNU_SOURCE -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -Wno-unused-parameter -Wno-unused-function \
	-I"$OUT/inc" -I"$HERE" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/battery_test" "$HERE/battery_test.c"
"$OUT/battery_test"
