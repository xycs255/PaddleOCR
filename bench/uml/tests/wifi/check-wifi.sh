#!/bin/bash
# check-wifi.sh - host unit test of vector_kern.c and um_wifi.c in arch/um/drivers (patches 0186 to 0188, and 0191 with them), cloud only:
# the device as a Wi-Fi station and as eth1, what is told to cfg80211 and in which order, the elements byte by byte,
# the parameters, the way back to Ethernet, closing and opening the device over and over, and all that with vnet=1. Both files are compiled
# unchanged against a small stand-in for the kernel (kshim.h). No radio stack, no supplicant, never boots anything:
# whether Android connects is not tested here.
#
# usage: bash bench/uml/tests/wifi/check-wifi.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
D=arch/um/drivers I=include/linux
[ -s "$S/$D/um_wifi.c" ] || { echo "FAIL: no $S/$D/um_wifi.c (KSRC= names a kernel tree)" >&2; exit 1; }
grep -q '^vector-$(CONFIG_CFG80211) += um_wifi.o' "$S/$D/Makefile" || { echo "FAIL: the Makefile does not build it" >&2; exit 1; }
rm -rf "$OUT/inc"; mkdir -p "$OUT/inc"
cp "$S/$D"/{um_wifi.c,um_wifi.h,vector_kern.c,vector_kern.h} "$OUT/inc/"
# the kernel's own headers it includes are empty here, kshim.h has what is needed
cat "$OUT"/inc/*.[ch] | sed -n 's/^#include <\(.*\)>$/\1/p' | sort -u | while read -r h; do
	mkdir -p "$OUT/inc/$(dirname "$h")"
	echo '#pragma once' > "$OUT/inc/$h"
done
echo '#pragma once' > "$OUT/inc/mconsole_kern.h"
# what is taken from the kernel as it is: 802.11, two pieces of cfg80211, and how the arguments of vec0 are split
for h in ieee80211-ht.h ieee80211-vht.h; do sed 's/^#include <linux.*//' "$S/$I/$h" > "$OUT/inc/$h"; done
sed 's/^#include <linux.*//' "$S/include/uapi/linux/nl80211.h" > "$OUT/inc/nl80211.h"
C="$S/include/net/cfg80211.h"
{ grep -E '^#define (IEEE80211_MAX_SSID_LEN|SUITE\(oui, id\)|WLAN_CIPHER_SUITE_CCMP|WLAN_AKM_SUITE_PSK|WLAN_CAPABILITY_(ESS|PRIVACY))[[:space:]]' "$S/$I/ieee80211.h"
  for e in ieee80211_statuscode ieee80211_reasoncode ieee80211_eid; do sed -n "/^enum $e {/,/^};/p" "$S/$I/ieee80211.h"; done
  for e in ieee80211_rate_flags rate_info_flags rate_info_bw ieee80211_edmg_bw_config; do sed -n "/^enum $e {/,/^};/p" "$C"; done
  echo 'struct ieee80211_sband_iftype_data; struct wiphy;'
  for s in ieee80211_channel ieee80211_rate ieee80211_sta_ht_cap ieee80211_sta_vht_cap ieee80211_sta_s1g_cap ieee80211_edmg \
	ieee80211_supported_band rate_info cfg80211_scan_info cfg80211_chan_def; do sed -n "/^struct $s {/,/^};/p" "$C"; done
} > "$OUT/inc/80211.inc"
sed -n '/^static void set_mandatory_flags_band/,/^}/p' "$S/net/wireless/util.c" > "$OUT/inc/bands.inc"
# is the channel that is in use allowed: what cfg80211 asks after a minute, and the rule that has to be there without regulatory.db
N="$S/net/wireless"
{ sed -n '/^enum ieee80211_channel_flags {/,/^};/p' "$C"
  for f in 'int nl80211_chan_width_to_mhz' 'static u32 cfg80211_get_start_freq' 'static u32 cfg80211_get_end_freq'; do sed -n "/^$f(/,/^}/p" "$N/chan.c"; done
  sed -n '/^#define for_each_subchan(/,/[^\\]$/p;/^static bool cfg80211_valid_center_freq(/,/^}/p' "$N/chan.c"
  echo 'static bool'; sed -n '/^cfg80211_chandef_valid_control_freq(/,/^}/p' "$N/chan.c"
  sed -n '/^bool cfg80211_chandef_valid(/,/^}/p' "$N/chan.c"
  sed -n '/^struct ieee80211_channel \*ieee80211_get_channel_khz(/,/^}/p' "$N/util.c"
  sed -n '/^bool _cfg80211_chandef_usable(/,/^}/p;/^bool cfg80211_chandef_usable(/,/^}/p' "$N/chan.c"
} > "$OUT/inc/chan.inc"
grep -qF 'REG_RULE(5180-10, 5240+10, 80,' "$N/reg.c" || { echo "FAIL: 80 MHz at channel 36 is not allowed without regulatory.db any more" >&2; exit 1; }
sed -n '/^struct arglist/,/^};/p;/^struct vector_fds/,/^};/p;/^#define MAXVARGS/p;/^#define TRANS_/p' "$S/$D/vector_user.h" > "$OUT/inc/user.inc"
T="$S/$D/vector_transports.c"	# the headers of vnet=1, and what an open sets for them
{ grep '^#define GSO_ERROR' "$T"; for f in raw_form_header raw_verify_header build_bess_transport_data; do sed -n "/^static int $f(/,/^}/p" "$T"; done; } > "$OUT/inc/bess.inc"
sed -n '/^char \*uml_vector_fetch_arg/,/^}/p;/^struct arglist \*uml_parse_vector_ifspec/,/^}/p' "$S/$D/vector_user.c" > "$OUT/inc/args.inc"
echo '#pragma once' > "$OUT/inc/vector_user.h"
grep -q set_mandatory_flags_band "$OUT/inc/bands.inc" && [ "$(grep -c '^}' "$OUT/inc/args.inc")" = 2 ] && [ "$(grep -c '^}' "$OUT/inc/bess.inc")" = 3 ] && [ "$(grep -c "^}" "$OUT/inc/chan.inc")" = 10 ] ||
	{ echo "FAIL: the kernel looks different" >&2; exit 1; }
gcc -std=gnu11 -D_GNU_SOURCE -DCONFIG_CFG80211 -g -O1 -Wall -Wextra -Werror -Wno-sign-compare -Wno-unused-parameter -Wno-unused-function -Wno-pointer-sign \
	-Wno-missing-field-initializers -Wno-override-init -Wno-discarded-qualifiers -Wno-incompatible-pointer-types \
	-Wno-unused-variable -Wno-unused-but-set-variable \
	-I"$OUT/inc" -I"$HERE" -fsanitize=address,undefined -fno-sanitize-recover=all -o "$OUT/wifi_test" "$HERE/wifi_test.c"
"$OUT/wifi_test"
KSRC="$S" bash "$HERE/check-txq.sh" "$OUT/txq"	# the tx queue and the byte queue limits, patch 0231
