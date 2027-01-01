#!/bin/bash
# check-stackpool.sh - host unit test of the stacks a new co-hosted thread or process gets (cohost_entry_pool, cohost_clone_wait_ms), cloud only:
# the pools, the wait, the reports and the two functions that use them, cut out of arch/um/{kernel,os-Linux}/cohost.c as they are, run in host
# threads between a page allocator that can run short and a host that can refuse (stackpool_test.c). Then ways to break them, each of which must
# be noticed. Never boots anything.
#
# How long a round of reclaim takes (0.3 and 1 ms) and how fast an app makes threads (one each 50 to 300 us) are guesses, on a clock of the test's own.
# Not covered: a process the host refuses (cohost_move_current(), it never returns when it works), the real reclaim, how long a run of pages is
# not there on a phone; whether bionic's structures fit is android/tools/check-bionic-tls.sh's, from the linked kernel.
#
# usage: bash bench/uml/tests/stackpool/check-stackpool.sh [outdir]     (default: a mktemp -d); under a minute
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        ROUNDS=<of the sound one>, default 2
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um"
K="$S/kernel/cohost.c" H="$S/os-Linux/cohost.c" U="$S/../../include/linux/um_stalls.h"
[ -n "${1:-}" ] && OUT="$1" || { OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; }
mkdir -p "$OUT"
for f in "$K" "$H" "$U"; do [ -s "$f" ] || { echo "FAIL: no $f (KSRC= names a kernel tree)" >&2; exit 1; }; done
part() { # part <file> <first line's pattern> <last line's pattern>
	sed -n "/^$2/,/^$3/p" "$1" > "$OUT/one"
	[ -s "$OUT/one" ] || { echo "FAIL: $1 has no '$2' where it was" >&2; exit 1; }
	cat "$OUT/one"
}
{
	part "$H" '#define COHOST_ENTRY_SIZE' '#define COHOST_PP_SPACE'
	part "$H" 'struct cohost_perproc {' '};'
	part "$H" '#define COHOST_CANARY' '#define cohost_canary'
	part "$H" 'unsigned long os_cohost_entry_room' '}'
	part "$H" 'int os_cohost_entry_alive' '}'
	part "$H" 'long os_cohost_entry_used' '}'
	part "$H" 'void os_cohost_host_usage' '}'
	part "$H" '#define COHOST_PAGE' '#define COHOST_ROUND'
	part "$H" '#define BIONIC_TLS_SPACE' 'static unsigned long bionic_thread_space'
	part "$H" '#define BIONIC_NEXT' '}' | sed 's/asm volatile("mrs %0, tpidr_el0" : "=r" (tp));/tp = fake_tp;/'
	part "$U" 'enum um_stall {' '#define UM_STALL_BIG_ORDER'
	echo 'static atomic_long_t um_stalls[UM_STALLS]; static struct task_struct *um_stall_pool;	/* mm/vmscan.c */'
	part "$U" 'static inline void um_stall_note' '}'
	part "$K" 'struct cohost_child {' '};'
	part "$K" 'static int cohost_fail_stack;' 'static long cohost_entry_account('
	part "$K" 'static long cohost_entry_account(' '}' | tail -n +2
	for f in 'static bool cohost_child_entry' 'static long cohost_child_used' 'static void cohost_child_put'; do part "$K" "$f" '}'; done
	for f in 'static struct cohost_child \*cohost_child_alloc' 'static void cohost_child_free' 'int cohost_fork_prepare' 'int cohost_thread_create'; do part "$K" "$f" '}'; done
} > "$OUT/cut.inc"
build() { # build <name> <dir with cut.inc>
	gcc -std=gnu11 -O2 -g -Wall -Wextra -Werror -Wno-unused -Wno-unused-parameter -Wno-sign-compare -I"$2" -I"$HERE" -pthread -o "$OUT/$1" "$HERE/stackpool_test.c"
}
build stackpool "$OUT"
for i in $(seq "${ROUNDS:-2}"); do timeout 60 "$OUT/stackpool"; done

# broken on purpose: <name>, a sed script on cut.inc. Four at a time.
broken() {
	mkdir -p "$OUT/$1"
	sed "$2" "$OUT/cut.inc" > "$OUT/$1/cut.inc"
	cmp -s "$OUT/cut.inc" "$OUT/$1/cut.inc" && { echo "FAIL: '$1' changes nothing"; return 1; }
	build "bad-$1" "$OUT/$1" || return 1
	if timeout 40 "$OUT/bad-$1" > "$OUT/$1/log" 2>&1; then echo "FAIL: '$1' is not noticed"; return 1; fi
	echo "ok: noticed, $1: $(grep -am1 FAIL "$OUT/$1/log" | cut -c1-150 || echo "stuck or crashed")"
}
bad=0 jobs=()
wait_jobs() { local j; for j in "${jobs[@]}"; do wait "$j" || bad=1; done; jobs=(); }
b() { broken "$@" & jobs+=($!); [ ${#jobs[@]} -lt 4 ] || wait_jobs; }
b refilled-not-cleared 's/if ((extra & __GFP_ZERO) \&\& !page_private(page))/if (0)/'
b refilled-says-clear 's/set_page_private(page, used);/set_page_private(page, 1);/'
b depth-not-cleared 's/^\t\t\tmemset(base + size - used, 0, used);//'
b state-not-cleared 's/^\t\t\tmemset(base, 0, size - os_cohost_entry_room().*//'
b canary-forgotten 's/size - os_cohost_entry_room() + sizeof(long)/size - os_cohost_entry_room() - sizeof(long)/'
b run-over-not-cleared 's/^\t\t\tmemset(base, 0, size);//'
b pool-without-end '/^static bool cohost_pool_put/,/^}/s/if (pool->free < cohost_pool_want)/if (1)/'
b still-in-the-list '/^static struct page \*cohost_pool_get/,/^}/s/^\t\tlist_del.*//'
b no-lock '/^static struct page \*cohost_pool_get/,/^}/s/spin_\(un\)\?lock(&pool->lock);//'
b alloc-under-lock '/^static struct page \*cohost_pool_get/,/^}/s/^\tspin_unlock/\tif (!page) page = alloc_pages(GFP_KERNEL, pool->order);\n&/'
b nothing-for-the-system 's/min(COHOST_POOL_RESERVE, cohost_pool_want \/ 4)/0/'
b any-memory-size 's/totalram_pages() \/ COHOST_POOL_SHARE/totalram_pages()/'
b refill-touches '/^static bool cohost_pool_more/,/^}/s/alloc_pages(gfp,/alloc_pages(gfp | __GFP_ZERO,/'
b refill-always-reclaims '/^static gfp_t cohost_pool_gfp/,/^}/s/^\tif (.*/\tif (1)/'
b refill-never-reclaims '/^static gfp_t cohost_pool_gfp/,/^}/s/^\tif (.*/\tif (0)/'
b reclaims-too-late '/^static int cohost_pool_least/,/^}/s/return .*/return (cohost_pool_want + 1) \/ 2;/'
b has-to-wait 's/if (READ_ONCE(pool->light))/if (0)/'
b in-vain-with-reclaim-too 's/WRITE_ONCE(pool->light, !page \&\& .*/WRITE_ONCE(pool->light, !page);/'
b takes-the-reserve 's/ | __GFP_NOMEMALLOC;/;/'
b kswapd-not-told 's/~__GFP_DIRECT_RECLAIM/~(__GFP_DIRECT_RECLAIM | __GFP_KSWAPD_RECLAIM)/'
b knob-does-nothing 's/READ_ONCE(cohost_pool_reclaim)/0/'
b pool-s-stalls-not-its-own 's/WRITE_ONCE(um_stall_pool, current);//'
b pool-s-name-stays 's/WRITE_ONCE(um_stall_pool, NULL);//'
b short-not-counted 's/^\t\tatomic_long_inc(&cohost_pool_short);//'
b tls-last 's/ cohost_pool_want : e <= t)/ cohost_pool_want : e < cohost_pool_want)/'
b turns-the-old-way-too 's/if (READ_ONCE(cohost_pool_reclaim) ? e < cohost_pool_want : e <= t)/if (e <= t)/'
b one-vain-for-both '/^static bool cohost_pool_fill/,/^}/s/^\t\t\tentries = \(.*\);/\t\t\ttlses = entries = \1;/'
b refill-all-the-time 's/nap = clamp(nap \* 2, HZ \/ 10, HZ);/nap = 1;/'
b refill-gives-up '/^static void cohost_pool_refill/,/^}/s/^\tqueue_delayed_work.*//'
b fail-knob-behind-the-pool 's/if (unlikely(cohost_fail_stack > 0/if (unlikely(!cohost_pool_want \&\& cohost_fail_stack > 0/'
b waits-as-told 's/^\([[:space:]]*\)COHOST_CLONE_WAIT_MAX));/\11000000));/'
b deaf-to-kills '/^static bool cohost_clone_again/,/^}/s/fatal_signal_pending(current)/0/'
b each-waits-in-full '/^static bool cohost_clone_again/,/^}/s/^\tif (t->brief)$/\tif (0)/'
b never-waits-again '/^static void cohost_clone_got/,/^}/s/if (t->nap /if (0 /'
b vain-for-good 's/time_before(jiffies, vain + COHOST_CLONE_VAIN_S \* HZ)/true/'
b a-kill-is-in-vain '/^static void cohost_clone_failed/,/^}/s/!fatal_signal_pending(current)/1/'
b drains-every-time 's/if (likely(page) || again)/if (likely(page))/'
b fork-does-not-wait '/^static struct cohost_child \*cohost_child_alloc/,/^}/s/if (cohost_clone_again(t))/if (0)/'
b host-taken-for-memory '/^int cohost_thread_create/,/^}/s/^\t\t\tt.lack = NULL;/\t\t\tt.lack = "its host TLS";/'
b fork-counts-twice '/^static struct cohost_child \*cohost_child_alloc/,/^}/s/^\t\tcohost_clone_failed(t);/&atomic_inc(\&cohost_stack_fails);/'
b tls-lost '/^static void cohost_child_put/,/^}/s/^\t\tcohost_free_tls.*/\t\t{ }/'
b slot-lost '/^static void cohost_child_put/,/^}/s/^\t\tum_stackwin_put.*//'
b slot-not-told-from-pages '/^int cohost_thread_create/,/^}/s/UM_STACKWIN_TLS, c->slot < 0,/UM_STACKWIN_TLS, 1,/'
b slot-counted-as-held '/^static struct cohost_child \*cohost_child_alloc/,/^}/s/^\tif (c->slot < 0)//'
b tls-too-small-unseen '/^static void bionic_measure/,/^}/s/^\tif (tls - thread.*/\tif (0)/'
[ ${#jobs[@]} = 0 ] || wait_jobs
[ $bad = 0 ] || exit 1
echo "all stackpool checks passed"
