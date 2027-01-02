/*
 * lines_test.c - what the log says of faults, locks, flushes, memory and mappings: the kernel's code (cut.py), with
 * numbers that are made up around it.
 *   lines	every number is printed, in lines of less than 600 characters, as what came since the last report
 *   rooms	threads of many processes at a time: nothing is counted twice or for another process
 *   maps	the mappings of this very process, by kind, against /proc read another way; three times, then never
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>
static void die(const char *f, ...) { va_list ap; va_start(ap, f); fputs("FAIL: ", stderr); vfprintf(stderr, f, ap); fputs("\n", stderr); _exit(1); }
typedef uint32_t u32; typedef uint64_t u64;
typedef struct { long c; } atomic_long_t; typedef struct { int c; } atomic_t;
#define ATOMIC_INIT(n) { n }
#define atomic_long_read(a) __atomic_load_n(&(a)->c, __ATOMIC_RELAXED)
#define atomic_read(a) __atomic_load_n(&(a)->c, __ATOMIC_RELAXED)
#define atomic_inc(a) ((void) __sync_fetch_and_add(&(a)->c, 1))
#define atomic_add(n, a) ((void) __sync_fetch_and_add(&(a)->c, n))
#define atomic_dec_return(a) __sync_sub_and_fetch(&(a)->c, 1)
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *) &(x) = (v))
#define cmpxchg(p, o, n) __sync_val_compare_and_swap(p, o, n)
#define min(a, b) ({ __typeof__(a) a_ = (a), b_ = (b); a_ < b_ ? a_ : b_; })
#define __printf(a, b) __attribute__((format(printf, a, b)))
#define NSEC_PER_USEC 1000L
#define NSEC_PER_MSEC 1000000L
#define PAGE_SHIFT 12
#define U32_MAX UINT32_MAX
#define for_each_online_cpu(c) for (c = 0; c < 2; c++)
#define div_u64(a, b) ((unsigned long long) (a) / (b))
#define TASK_COMM_LEN 16
#define CATCH_EINTR(e) while ((errno = 0, ((e) < 0)) && errno == EINTR)
#define CONFIG_VM_EVENT_COUNTERS
#define CONFIG_COMPACTION 1
#include "hdr.inc"
#include "direct.inc"
static int scnprintf(char *b, int len, const char *f, ...) { va_list ap; int n; va_start(ap, f); n = vsnprintf(b, len, f, ap); va_end(ap); return n < len ? n : len - 1; }
static void sort(void *b, int n, int size, int (*cmp)(const void *, const void *), void *x) { qsort(b, n, size, cmp); }
struct task { int tgid; char comm[16]; struct task *group_leader; };
static __thread struct task me;
#define current (&me)
static int um_lock_nap_us = 100;
static int cohost_prof_on = 1, prof_live;
/* ---- the counters: each is a different number */
static atomic_long_t um_fork_early_pages, um_fork_early_runs; static struct um_lazy_stats um_lazy; static struct um_sync_stats um_sync_stats; static struct um_flush_stats um_flush_stats;
static struct um_gc_stats um_gc_stats; static struct um_uffd_stats um_uffd_stats;
static atomic_long_t um_tlb_mmaps, um_tlb_mm_drops, um_prof_max[UM_PROF_MAXES];
static unsigned long um_kvm_shootdowns, cohost_kvm_logged_pages, kvm_logged;
static struct cohost_kvm_stat cohost_kvm_stat[2];
static unsigned long os_cohost_kvm_logged(void) { return kvm_logged; }
static int um_direct_mode = 2; static bool um_direct_dead; static atomic_long_t um_direct_cnt[UMD_CNTS];
#define um_direct_live() (!um_direct_dead)
static long flt[UM_FLT_KINDS][3];
static void um_fault_counts(long v[UM_FLT_KINDS][3]) { memcpy(v, flt, sizeof(flt)); }
static long gfas[GF_MAP_CNTS];
static void um_gfas_counts(long v[GF_MAP_CNTS]) { memcpy(v, gfas, sizeof(gfas)); }
static const char *um_fault_kind_name(int k) { static const char *const n[] = { "ref", "again", "anon", "zero", "cowzero", "cow", "file", "mkwrite", "swap", "bad" }; _Static_assert(sizeof(n) / sizeof(*n) == UM_FLT_KINDS, "names"); return n[k]; }
static atomic_long_t cohost_pool_short, um_stalls[UM_STALLS], um_ref_kept;
static int cohost_pool_now(int *entries, int *tlses) { *entries = 188; *tlses = 190; return 256; }
static unsigned long long os_prof_ns(unsigned long long t) { return t; }
static unsigned long long os_prof_clock(void) { static unsigned long long t; return t += 1000000; }
enum { ZONE_NORMAL, ZONE_MOVABLE, MAX_NR_ZONES };
enum { ALLOCSTALL_NORMAL, ALLOCSTALL_MOVABLE, PGMAJFAULT, PSWPIN, PSWPOUT, COMPACTSTALL, NR_VM_EVENT_ITEMS };
struct vm_event_state { unsigned long event[NR_VM_EVENT_ITEMS]; };
static struct vm_event_state events[2];
#define per_cpu(v, c) events[c]
#define for_each_possible_cpu(c) for (c = 0; c < 2; c++)
enum { PGSCAN_KSWAPD, PGSTEAL_KSWAPD, PGSCAN_DIRECT, PGSTEAL_DIRECT, WORKINGSET_REFAULT_FILE, NR_FILE_PAGES, NR_FILE_MAPPED,
       NR_ANON_MAPPED, NR_SHMEM, NR_SLAB_RECLAIMABLE_B, NR_SLAB_UNRECLAIMABLE_B, NR_PAGETABLE, NR_ACTIVE_ANON, NR_INACTIVE_ANON,
       NR_ACTIVE_FILE, NR_INACTIVE_FILE, NR_UNEVICTABLE, NR_KERNEL_STACK_KB, WORKINGSET_REFAULT_ANON, NR_SWAPCACHE, NODE_STATS };
enum { NR_FREE_PAGES, NR_MLOCK, NR_ZSPAGES, ZONE_STATS };
static unsigned long node[NODE_STATS], zst[ZONE_STATS];
#define global_node_page_state(i) node[i]
#define global_node_page_state_pages(i) node[i]
#define global_zone_page_state(i) zst[i]
#define NR_PAGE_ORDERS 11
struct per_cpu_pages { int count; }; static struct per_cpu_pages pcps[2][2];
struct zone { struct per_cpu_pages *per_cpu_pageset; unsigned long w[3]; struct { unsigned long nr_free; } free_area[NR_PAGE_ORDERS]; };
static struct zone zones[2];
#define for_each_populated_zone(z) for (z = zones; z < zones + 2; z++)
#define min_wmark_pages(z) (z)->w[0]
#define low_wmark_pages(z) (z)->w[1]
#define high_wmark_pages(z) (z)->w[2]
#define for_each_online_cpu(c) for (c = 0; c < 2; c++)
#define per_cpu_ptr(p, c) (&(p)[c])
#define max(a, b) ({ __typeof__(a) a_ = (a), b_ = (b); a_ > b_ ? a_ : b_; })
#define min_t(t, a, b) ({ t a_ = (a), b_ = (b); a_ < b_ ? a_ : b_; })
#define IS_ENABLED(x) x
#define CONFIG_ZSMALLOC 1
#define CONFIG_SWAP 1
struct um_stackwin_stat { int slots, kept; unsigned long held; };
static bool stackwin;
static bool um_stackwin_on(void) { return stackwin; }
static void um_stackwin_stat(struct um_stackwin_stat *s) { *s = (struct um_stackwin_stat){ 3184, 201, 118UL << 20 }; }
static atomic_long_t cohost_stat_held; static int nr_threads; static long total_swap_pages, swap_left;
static unsigned long ram, phys, percpu;
static long get_nr_swap_pages(void) { return swap_left; }
static unsigned long totalram_pages(void) { return ram; }
static unsigned long get_num_physpages(void) { return phys; }
static unsigned long pcpu_nr_pages(void) { return percpu; }
static bool lru_gen_enabled(void) { return true; }
#include "prof.inc"
#include "sum.inc"

/* every counter a number of its own, x the digits; returns the last */
static long fill(long *cnt, long from, long step)
{
	int i, j;
#define NEXT (from += step)
	for (i = 0; i < UM_PROF_CNTS; i++) cnt[i] = NEXT;
	for (i = 0; i < UM_FLT_KINDS; i++) for (j = 0; j < 3; j++) flt[i][j] = NEXT;
	for (i = 0; i < (int) (sizeof(um_lazy) / sizeof(long)); i++) ((long *) &um_lazy)[i] = NEXT;
	for (i = 0; i < (int) (sizeof(um_sync_stats) / sizeof(long)); i++) ((long *) &um_sync_stats)[i] = NEXT;
	for (i = 0; i < (int) (sizeof(um_flush_stats) / sizeof(long)); i++) ((long *) &um_flush_stats)[i] = NEXT;
	for (i = 0; i < 5; i++) ((long *) &um_gc_stats)[i] = NEXT;
	for (i = 0; i < (int) (sizeof(um_uffd_stats) / sizeof(long)); i++) ((long *) &um_uffd_stats)[i] = NEXT;
	um_fork_early_pages.c = NEXT; um_fork_early_runs.c = NEXT; um_tlb_mmaps.c = NEXT; um_tlb_mm_drops.c = NEXT; um_kvm_shootdowns = NEXT; kvm_logged = NEXT; cohost_kvm_logged_pages = NEXT;
	for (i = 0; i < 2; i++) for (j = 0; j < KVS_CNTS; j++) cohost_kvm_stat[i].cnt[j] = NEXT;
	for (i = 0; i < NR_VM_EVENT_ITEMS; i++) { events[0].event[i] = NEXT; events[1].event[i] = 0; }
	for (i = 0; i < UMD_CNTS; i++) um_direct_cnt[i].c = NEXT;
	for (i = 0; i < GF_MAP_CNTS; i++) gfas[i] = NEXT;
	cohost_pool_short.c = NEXT;
	um_ref_kept.c = NEXT;
	for (i = 0; i < UM_STALLS; i++) um_stalls[i].c = NEXT;
	for (i = 0; i < 5; i++) node[i] = NEXT;
	node[WORKINGSET_REFAULT_ANON] = NEXT;
	return from;
}
static bool has(const struct prof_text *t, long n)
{
	char s[24]; int i, l; const char *p;

	l = sprintf(s, "%ld", n);
	for (i = 0; i < t->n; i++)
		for (p = t->line[i]; (p = strstr(p, s)); p++)
			if ((p == t->line[i] || p[-1] < '0' || p[-1] > '9') && (p[l] < '0' || p[l] > '9'))
				return true;
	return false;
}
static void lines(void)
{
	static struct prof_text t; static long v[PROF_CNTS], first[PROF_CNTS]; int i, k, n; long x;

	/* what a phone shows after a minute, and then ten times as much of everything */
	for (k = 0; k < 2; k++) {
		fill(first, 5000000, 1); prof_cnt_read_more(first);
		memcpy(prof_cnt_last, first, sizeof(first));
		fill(v, 5000000 + (k ? 1234567 : 123456), 2); prof_cnt_read_more(v);
		for (i = 0; i < UM_PROF_CNTS; i++) if (i >= UM_PTL_TICKS0 && i <= UM_PTL_TICKS_LAST) v[i] = first[i] + (200 + i) * 1000000L;
		v[UM_MAPF_TICKS] = first[UM_MAPF_TICKS] + 777 * 1000000L; v[UM_KSYNC_TICKS] = first[UM_KSYNC_TICKS] + 888 * 1000000L;
		um_prof_max[UM_MAPF_MAX].c = 54321000; um_prof_max[UM_KSYNC_MAX].c = 65432000;
		for (i = 0; i < 2; i++) { cohost_kvm_stat[i].max = 54322000 + i * 1000; cohost_kvm_stat[i].wait_max = 65433000 + i * 1000;
			v[PROF_KVM + i * KVS_CNTS + KVS_TICKS] = first[PROF_KVM + i * KVS_CNTS + KVS_TICKS] + (6000 + i) * 1000000L;
			v[PROF_KVM + i * KVS_CNTS + KVS_WAIT_TICKS] = first[PROF_KVM + i * KVS_CNTS + KVS_WAIT_TICKS] + (6100 + i) * 1000000L; }
		um_gc_stats.max = 54329000; v[PROF_GC_TICKS] = first[PROF_GC_TICKS] + 6200 * 1000000L;
		for (i = 5; i < NODE_STATS; i++) node[i] = (i * 100) << 8;
		zst[0] = 321 << 8; zst[1] = 17 << 8;
		zones[0].per_cpu_pageset = pcps[0]; zones[1].per_cpu_pageset = pcps[1];
		for (i = 0; i < 3; i++) zones[0].w[i] = zones[1].w[i] = (20 + i) << 7;
		for (i = 0; i < 11; i++) zones[0].free_area[i].nr_free = 31000 + i;
		memset(prof_room, 0, sizeof(prof_room));
		for (i = 0; i < 6; i++) { me.tgid = 31000 + i; me.group_leader = &me; strcpy(me.comm, "com.vendor.home"); me.comm[3] = i == 5 ? '\n' : '.'; for (n = 0; n <= i * 20; n++) cohost_prof_room(8, false); if (i == 2) cohost_prof_room(0, true); }
		/* nine lines are there already; two may be of the kernel functions */
		memset(&t, 0, sizeof(t));
		for (i = 0; i < 7; i++) prof_section(&t, "x", 1);
		prof_put_cnt(&t, v, "waits", true);
		while (t.n < 9) prof_section(&t, "x", 1);
		prof_put_more(&t, v, 0);
		if (t.n != 16 + HAS_DIRECT) die("%d lines", t.n);
		for (i = 7; i < t.n; i++) {
			n = strlen(t.line[i]);
			if (!k || getenv("SHOW")) printf("%3d %s\n", n, t.line[i]);
			if (n >= PROF_COLS || n > 599) die("a line of %d", n);
			if (strncmp(t.line[i], PROF_HEAD, strlen(PROF_HEAD))) die("not a profile line");
			if (strchr(t.line[i], '\n') || strstr(t.line[i], " ticks ") || strstr(t.line[i], "died") || strstr(t.line[i], "watchdog")) die("a word that means something else in the app");
		}
		/* with "sched" and "pin" of another patch behind them there is room for all three */
		prof_section(&t, "sched", 1); prof_section(&t, "pin", 1);
		static const char *const last[] = { "mem2 mb ", "sched", "pin" };
		for (i = 0; i < 3; i++) if (strncmp(t.line[15 + HAS_DIRECT + i], PROF_HEAD, strlen(PROF_HEAD)) || strncmp(t.line[15 + HAS_DIRECT + i] + strlen(PROF_HEAD), last[i], strlen(last[i]))) die("no line for %s", last[i]);
		if (SECTIONS > PROF_LINES) die("%d sections, room for %d", SECTIONS, PROF_LINES);
		if (HAS_SCHED != HAS_PIN || HAS_SCHED != HAS_SCHED_OR_PIN) die("sched or pin is there, but not in the report");
		/* graphics buffers, behind the faults they are to be compared with; not a word without one */
		char gfx[200]; snprintf(gfx, sizeof(gfx), "; gfx maps %ld pages %ld dirty %ld", v[PROF_GFAS + GF_MAPS], v[PROF_GFAS + GF_MAP_PAGES], v[PROF_GFAS + GF_MAP_DIRTY]);
		if (!strstr(t.line[9], PROF_HEAD "faults ") || !strstr(t.line[9], gfx)) die("no \"%s\": %s", gfx, t.line[9]);
		{ static struct prof_text u; x = v[PROF_GFAS + GF_MAPS]; v[PROF_GFAS + GF_MAPS] = 0; prof_put_more(&u, v, 0); v[PROF_GFAS + GF_MAPS] = x; if (strstr(u.line[0], "gfx")) die("gfx, and there is none: %s", u.line[0]); }
		/* what garbage collectors did, and not a word if none has run */
		{ static struct prof_text u; char gc[300]; long was[3];
		  snprintf(gc, sizeof(gc), PROF_HEAD "gc moves %ld pages %ld ms 6200 longest us 54329 ahead %ld late %ld; copied pages %ld blocks %ld large %ld singles %ld unused %ld", v[PROF_GC_MOVES], v[PROF_GC_PAGES], v[PROF_GC_AHEAD], v[PROF_GC_LATE],
			v[PROF_UFFD_PAGES], v[PROF_UFFD_BLOCKS], v[PROF_UFFD_LARGE], v[PROF_UFFD_SINGLES], v[PROF_UFFD_UNUSED]);
		  for (i = 0; i < t.n && strcmp(t.line[i], gc); i++);
		  if (i == t.n || v[PROF_GC_LATE] < 123456 || v[PROF_UFFD_UNUSED] < 123456) die("no such line: %s", gc);
		  was[0] = v[PROF_GC_MOVES]; was[1] = v[PROF_UFFD_PAGES]; was[2] = v[PROF_UFFD_SINGLES]; v[PROF_GC_MOVES] = v[PROF_UFFD_PAGES] = v[PROF_UFFD_SINGLES] = 0; memset(&u, 0, sizeof(u)); prof_put_more(&u, v, 0);
		  v[PROF_GC_MOVES] = was[0]; v[PROF_UFFD_PAGES] = was[1]; v[PROF_UFFD_SINGLES] = was[2]; for (i = 0; i < u.n; i++) if (strstr(u.line[i], PROF_HEAD "gc")) die("gc, and there is none: %s", u.line[i]);
		  v[PROF_GC_TICKS] = v[PROF_FLT]; }
		/* and at the very end the pages that fork copied ahead; the app reads the kinds before by their three numbers */
		{ static struct prof_text u; char early[100]; const char *e; snprintf(early, sizeof(early), "; early %ld runs %ld", v[PROF_EARLY_PAGES], v[PROF_EARLY_RUNS]);
		  if (!(e = strstr(t.line[9], early)) || strcmp(e, early) || v[PROF_EARLY_PAGES] < 123456 || v[PROF_EARLY_RUNS] < 123456) die("no \"%s\" at the end: %s", early, t.line[9]);
		  x = v[PROF_EARLY_PAGES]; v[PROF_EARLY_PAGES] = 0; prof_put_more(&u, v, 0); v[PROF_EARLY_PAGES] = x; if (strstr(u.line[0], "early")) die("early, and there is none: %s", u.line[0]); }
		/* at the end of the memory's line: the pools of thread stacks, and what the stalls were for; the app reads what is before */
		const long *st = &v[PROF_UM_STALLS]; char pool[300]; const char *end;
		snprintf(pool, sizeof(pool), "; pools entry 188 tls 190 of 256 short %ld stalled %ld; stalled for 2+ %ld 16+ %ld compact %ld", v[PROF_POOL_SHORT], st[UM_STALL_POOL], st[UM_STALL_RUN], st[UM_STALL_BIG], v[PROF_COMPACT_STALLS]);
		if (v[PROF_POOL_SHORT] < 123456 || v[PROF_COMPACT_STALLS] < 123456) die("refills in vain %ld, compactions %ld: not counted", v[PROF_POOL_SHORT], v[PROF_COMPACT_STALLS]);
		for (i = 0; i < t.n && strncmp(t.line[i], PROF_HEAD "mem mb ", strlen(PROF_HEAD "mem mb ")); i++);
		if (i == t.n || !(end = strstr(t.line[i], pool)) || strcmp(end, pool) || end < strstr(t.line[i], "; free blocks 4:")) die("no \"%s\" at the end: %s", pool, i < t.n ? t.line[i] : "");
		if (strstr(strstr(t.line[i], " stalls ") + 1, " stalls ") || strstr(end, " free ") || strstr(end, " low ") || strstr(end, " file ") || strstr(end, " anon ")) die("a word that the app looks for is there twice: %s", t.line[i]);
		/* um_ref_peek, before the list of who made room: that one may be cut off */
		{ char kept[60]; const char *e; snprintf(kept, sizeof(kept), "; young kept %ld; by ", v[PROF_REF_KEPT]);
		  for (i = 0; i < t.n && strncmp(t.line[i], PROF_HEAD "flushes ", strlen(PROF_HEAD "flushes ")); i++);
		  if (v[PROF_REF_KEPT] < 123456 || i == t.n || !(e = strstr(t.line[i], kept))) die("no \"%s\"", kept); }
		/* nothing is left out, each since the last report */
#if HAS_DIRECT
		/* the app reads this one: DirectMap.STAT */
		char want[600]; const long *d = &v[PROF_DIRECT];
		sprintf(want, PROF_HEAD "direct ptes %ld/%ld maps %ld remaps %ld copies %ld unmaps %ld; old_way cold %ld svc %ld weak %ld off %ld later %ld; readahead %ld waits %ld wait_ms %ld timeouts %ld bad %ld", d[0], d[1], d[2], d[3], d[4], d[UMD_UNMAPS],
			d[UMD_NO + 1], d[UMD_NO + 2], d[UMD_NO + 3], d[UMD_NO + 4], d[UMD_NO + 5], d[UMD_READAHEADS], d[UMD_WAITS], d[UMD_WAIT_US] / 1000, d[UMD_TIMEOUTS], d[UMD_BADS]);
		for (i = 0; i < t.n && strcmp(t.line[i], want); i++);
		if (i == t.n) die("no such line: %s", want);
		/* not in it: why not, "yes"; the time is there in ms; what was checked is in /proc/cohost only */
		v[PROF_DIRECT + UMD_NO + UMD_YES] = v[PROF_DIRECT + UMD_WAIT_US] = v[PROF_DIRECT + UMD_CHECKED] = v[PROF_DIRECT + UMD_COMPARED] = v[PROF_FLT];
#endif
		/* the times are there in ms; the borrowers map nothing again, they start with nothing */
		for (i = 0; i < 2; i++) { if (!has(&t, 6000 + i) || !has(&t, 6100 + i) || !has(&t, 54322 + i) || !has(&t, 65433 + i)) die("kvm: a time");
			v[PROF_KVM + i * KVS_CNTS + KVS_TICKS] = v[PROF_KVM + i * KVS_CNTS + KVS_WAIT_TICKS] = v[PROF_FLT]; }
		v[PROF_KVM + KVS_CNTS + KVS_PAGES] = v[PROF_FLT];
		for (i = PROF_FLT; i < PROF_CNTS; i++) if (!has(&t, v[i])) die("counter %d (%ld) is not in it", i, v[i]);
		if (v[PROF_MMAPS] > 3000000) die("not since the last report");
		for (i = UM_PTL_WAIT0; i < UM_PTL_TICKS0; i++) if (!has(&t, v[i])) die("wait bucket %d", i - UM_PTL_WAIT0);
		for (i = UM_PTL_TICKS0; i <= UM_PTL_TICKS_LAST; i++) if (!has(&t, 200 + i)) die("time of wait bucket %d", i - UM_PTL_TICKS0);
		static const long also[] = { 777, 888, 54321, 65432, 321, 17, 20, 21, 22, 500, 600, 700, 800, 1900, 1100, 31004, 31010, 31002, 31005 };
		for (i = 0; i < (int) (sizeof(also) / sizeof(*also)); i++) if (!has(&t, also[i])) die("%ld is not in it", also[i]);
		x = v[UM_MAPF]; if (!has(&t, x) || !has(&t, v[UM_KSYNCS])) die("map_fault, init_mm");
	}
	/* numbers of any length: what does not fit is left out whole */
	memset(prof_cnt_last, 0, sizeof(prof_cnt_last));
	fill(v, 1000000000000000000L, 1); prof_cnt_read_more(v);
	memset(&t, 0, sizeof(t));
	prof_put_more(&t, v, 0);
	for (i = 0; i < t.n; i++) { n = strlen(t.line[i]); if (n >= PROF_COLS || strncmp(t.line[i], PROF_HEAD, strlen(PROF_HEAD))) die("a line of %d with long numbers", n);
		for (const char *p = t.line[i]; *p; p += k ?: 1) { k = strspn(p, "0123456789"); if (k > 6 && k != 13 && k != 16 && k != 19) die("a number is cut off"); }
		if (t.line[i][n - 1] == '/') die("an item is cut off"); }
	if (t.n != 7 + HAS_DIRECT) die("%d lines with long numbers", t.n);
	um_direct_mode = 0; memset(&t, 0, sizeof(t)); prof_put_more(&t, v, 0);
	for (i = 0; i < t.n; i++) if (strstr(t.line[i], PROF_HEAD "direct")) die("um_direct=0, and it says something");
	if (t.n != 7) die("%d lines without um_direct", t.n);
	/* the phone's log of 4608 MB at 120 s: free 156, file 1428, anon 2002, slab 249, tables 123, and 514 that nothing said */
	memset(node, 0, sizeof(node)); memset(&t, 0, sizeof(t)); memset(v, 0, sizeof(v));
	phys = 4608 << 8; ram = 4472 << 8; percpu = 21 << 8; nr_threads = 3478;
	zst[NR_FREE_PAGES] = 156 << 8; node[NR_FILE_PAGES] = 1428 << 8; node[NR_ANON_MAPPED] = 2002 << 8; node[NR_SLAB_RECLAIMABLE_B] = 100 << 8; node[NR_SLAB_UNRECLAIMABLE_B] = 149 << 8; node[NR_PAGETABLE] = 123 << 8;
	node[NR_KERNEL_STACK_KB] = 3478 * 16; cohost_stat_held.c = 3478L * (96 << 10);
	pcps[0][0].count = 40 << 8; pcps[0][1].count = 30 << 8; pcps[1][0].count = -3; pcps[1][1].count = 11 << 8;
	node[NR_ACTIVE_ANON] = 300 << 8; node[NR_INACTIVE_ANON] = 1701 << 8; node[NR_ACTIVE_FILE] = 801 << 8; node[NR_INACTIVE_FILE] = 602 << 8; node[NR_UNEVICTABLE] = 5 << 8;
	total_swap_pages = 2048 << 8; swap_left = 1040 << 8; zst[NR_ZSPAGES] = 0; v[PROF_REFAULT_ANON] = 77123;
	prof_put_mem2(&t, v);
	if (strcmp(t.line[0], PROF_HEAD "mem2 mb boot 136 tasks 3478 stacks 380 percpu 21 pcp 81 other 31; anon active 300 inactive 1701 file active 801 inactive 602 unevictable 5; swap 2048 used 1008 zs 0 refault anon 77123; lru_gen 1")) die("mem2: %s", t.line[0]);
	/* what is in swap has been given back, its compressed form has not; more than there is, or no swap at all, is no huge number */
	/* 40 of them are mapped and in the swap cache, which is in the file pages as well */
	node[NR_ANON_MAPPED] = 994 << 8; node[NR_FILE_PAGES] += 40 << 8; node[NR_SWAPCACHE] = 40 << 8; zst[NR_FREE_PAGES] = 789 << 8; zst[NR_ZSPAGES] = 375 << 8;
	stackwin = true; memset(&t, 0, sizeof(t)); prof_put_mem2(&t, v); stackwin = false;
	if (!strstr(t.line[0], "; lru_gen 1; stackwin slots 3184 kept 201 res 118")) die("mem2: %s", t.line[0]);
	memset(&t, 0, sizeof(t)); prof_put_mem2(&t, v);
	if (!strstr(t.line[0], " other 31;") || !strstr(t.line[0], " zs 375 ")) die("mem2: %s", t.line[0]);
	ram = 100 << 8; total_swap_pages = 0; swap_left = 0; memset(&t, 0, sizeof(t)); prof_put_mem2(&t, v);
	if (!strstr(t.line[0], " other 0;") || !strstr(t.line[0], "; swap 0 used 0 ")) die("mem2: %s", t.line[0]);
	puts("ok: lines");
}

/* ---- sched: which bucket a time is in, and that all of them are in the line, of every CPU */
static void sched(void)
{
	static struct prof_text t; static struct prof_cpu b[2]; int i, k; char want[600];
	static const struct { unsigned long long ns; int b; } r[] = { { 0, 0 }, { 49999, 0 }, { 50000, 1 }, { 199999, 1 }, { 200000, 2 }, { 999999, 2 }, { 1000000, 3 }, { 5000000, 4 }, { 1ULL << 40, 4 } };

	for (i = 0; i < 9; i++) if (prof_hist(run_us, r[i].ns) != r[i].b) die("%llu ns are in %d", r[i].ns, prof_hist(run_us, r[i].ns));
	if (prof_hist(hand_us, 9999) != 0 || prof_hist(hand_us, 10000) != 1 || prof_hist(hand_us, 1000000) != 4) die("hands");
	for (k = 0; k < 2; k++) for (i = 0; i < PROF_HIST; i++) { b[k].hand_hist[i] = 100 + i; b[k].run_hist[0][i] = 200 + i; b[k].run_hist[1][i] = 300 + i; b[k].run_ns[0] = 5500000; b[k].run_ns[1] = 7500000; b[k].run_ui = 12; }
	prof_put_sched(&t, b); printf("%s\n", t.line[0]);
	sprintf(want, "cohost: profile sched handed over in us <10 200 <50 202 <200 204 <1000 206 more 208; ready until run, us <50 400 <200 402 <1000 404 <5000 406 more 408 ms 11; the same, real-time <50 600 <200 602 <1000 604 <5000 606 more 608 ms 15 ui 24");
	if (strcmp(t.line[0], want)) die("the line");
	puts("ok: sched");
}

/* ---- rooms */
static pthread_barrier_t bar; static volatile int flip;
static void *room_fn(void *x)
{
	long i = (long) x;

	me.tgid = 100 + i / 2; me.group_leader = &me; sprintf(me.comm, "p%d", me.tgid);
	pthread_barrier_wait(&bar);
	for (i = 0; i < 20000; i++) cohost_prof_room(i % 3, i % 7 == 0);
	return NULL;
}
static void rooms(void)
{
	enum { T = 24 }; pthread_t th[T]; long i, k, r;

	pthread_barrier_init(&bar, NULL, T);
	for (r = 0; r < 60; r++) {
		prof_live = r & 1;
		memset(prof_room[prof_live], 0, sizeof(prof_room[0]));
		if (prof_live) prof_room[0][0].tgid = -5;
		for (i = 0; i < T; i++) pthread_create(&th[i], NULL, room_fn, (void *) i);
		for (i = 0; i < T; i++) pthread_join(th[i], NULL);
		for (i = 0; i < PROF_ROOMS; i++) {
			struct prof_room *e = &prof_room[prof_live][i]; char s[16];

			if (i >= T / 2) { if (e->tgid) die("a process has two entries"); continue; }
			sprintf(s, "p%d", e->tgid);
			for (k = 0; k < i; k++) if (prof_room[prof_live][k].tgid == e->tgid) die("a process has two entries");
			if (e->tgid < 100 || e->tgid >= 100 + T / 2 || strcmp(s, e->comm)) die("not its name");
			if (atomic_read(&e->all) != 2 * 2858 || atomic_read(&e->rooms) != 2 * (20000 - 2858) || atomic_read(&e->tables) != 2 * 19999) die("counted wrong: %d %d %d", atomic_read(&e->all), atomic_read(&e->rooms), atomic_read(&e->tables));
		}
	}
	/* full, off, and the idle task */
	me.group_leader = &me; strcpy(me.comm, "x");
	prof_live = 0; memset(prof_room, 0, sizeof(prof_room));
	for (me.tgid = 0; me.tgid < 100; me.tgid++) cohost_prof_room(1, 0);
	for (i = 0; i < PROF_ROOMS; i++) if (prof_room[0][i].tgid != i + 1) die("full");
	memset(prof_room, 0, sizeof(prof_room)); cohost_prof_on = 0; me.tgid = 5; cohost_prof_room(1, 0);
	if (prof_room[0][0].tgid) die("counts while it is off");
	puts("ok: rooms");
}

/* ---- maps */
#define TASK_SIZE (1UL << 41)
struct anon_vma_name { char name[80]; };
struct vm_area_struct { unsigned long vm_start, vm_end; void *vm_file; struct anon_vma_name *an; int heap; };
struct mm_struct { struct { int maps_counted; } context; int rd, wr; struct vm_area_struct v[16]; int nv; };
static bool mmap_read_trylock(struct mm_struct *m) { if (m->wr) return false; m->rd++; return true; }
static void mmap_read_unlock(struct mm_struct *m) { if (m->rd-- < 1) die("mmap lock"); }
static struct vm_area_struct *vma_lookup(struct mm_struct *m, unsigned long a) { if (!m->rd) die("vma_lookup() without the lock"); for (int i = 0; i < m->nv; i++) if (a >= m->v[i].vm_start && a < m->v[i].vm_end) return &m->v[i]; return NULL; }
#define anon_vma_name(v) ((v)->an)
#define vma_is_initial_heap(v) ((v)->heap)
#define um_in_devwin(a, b) ((a) >= 0x10200000000UL)
#define strstarts(s, p) (!strncmp(s, p, strlen(p)))
static int resched; 
#define cond_resched() ((void) (resched++, me.group_leader && mm_.rd ? die("sleeps with the lock") : (void) 0))
#define test_and_set_bit_lock(n, p) (__sync_fetch_and_or(p, 1UL << (n)) & 1UL << (n))
#define clear_bit_unlock(n, p) ((void) __sync_fetch_and_and(p, ~(1UL << (n))))
#define os_cohost_host_pid() 4711
static struct mm_struct mm_;
/* of the files: what is at 5 is page cache, at 6 shared memory, at 8 every other piece was written to; at 9 no page at all */
typedef struct { unsigned long pte; } pte_t;
struct folio { bool anon; };
static struct folio folios[2] = { { false }, { true } };
static char is_shm;
static int in_rcu;
#define rcu_read_lock() ((void) in_rcu++)
#define rcu_read_unlock() ((void) in_rcu--)
struct in_rcu { int x; }; static void rcu_out(struct in_rcu *x) { in_rcu--; } static void guarded(void) { }
#define guard(x) struct in_rcu guard_ __attribute__((cleanup(rcu_out))) = { in_rcu++ }; (void) guard_; guarded
#define vma_is_shmem(v) ((v)->vm_file == &is_shm)
static pte_t *virt_to_pte(struct mm_struct *m, unsigned long a)
{
	static pte_t p; unsigned long k = (a - 0x10000000000UL) / 0x20000000UL, i = (a & 0x1fffffff) / (3 * 4096);
	if (!in_rcu || !m->rd) die("a page table without a lock");
	if (k == 9) return i & 1 ? NULL : (p.pte = 2, &p);
	p.pte = 1 | (k == 8 && i & 1) << 1;
	if (k == 5 && um_direct_mode && (a & 0x1fffffff) / (5 * 4096) % 4 == 3) p.pte = 1 | 7 << 1;	/* no struct page for that */
	return &p;
}
#define pte_present(p) ((p).pte & 1)
#define pte_pfn(p) ((p).pte >> 1)
#define pfn_valid(n) 1
#define um_direct_pte(p) (pte_pfn(p) == 7)
#define pte_page(p) (um_direct_pte(p) ? (die("a struct page for a page of the store"), folios) : &folios[pte_pfn(p)])
#define page_folio(p) (p)
#define folio_test_anon(f) ((f)->anon)
static char said[1000]; static int nsaid;
#define pr_info(...) (nsaid++, snprintf(said, sizeof(said), __VA_ARGS__))
#include "maps.inc"
static void place(struct mm_struct *m, int k, const char *name, int file, int heap, int pieces, unsigned long pages)
{
	static struct anon_vma_name an[16]; unsigned long a = 0x10000000000UL + k * 0x20000000UL; int i;

	/* pieces with a hole behind each, so that the host does not join them */
	for (i = 0; i < pieces; i++)
		if (mmap((void *) (a + i * (pages + 1) * 4096), pages * 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED) die("test: mmap");
	if (name) strcpy(an[k].name, name);
	if (k != 7) m->v[m->nv++] = (struct vm_area_struct) { a, a + pieces * (pages + 1) * 4096, file == 2 ? (void *) &is_shm : file ? &an : NULL, name ? &an[k] : NULL, heap };
}
static void maps(void)
{
	um_direct_mode = 0;
	unsigned long n[9], p[9], all, sum = 0, ms, below = 0; int i, pid, err; char comm[32]; unsigned long cow, cowp, shm, shmp; FILE *f; char *l = NULL; size_t z = 0;

	me.group_leader = &me; strcpy(me.comm, "com.vendor.home");
	place(&mm_, 0, "dalvik-main space (region space)", 0, 0, 700, 3);
	place(&mm_, 1, "scudo:primary", 0, 0, 301, 2);
	place(&mm_, 2, NULL, 0, 1, 1, 9);
	place(&mm_, 3, NULL, 0, 0, 128, 1);
	place(&mm_, 4, "dalvikish", 0, 0, 5, 1);
	place(&mm_, 5, NULL, 1, 0, 256, 4);
	place(&mm_, 6, NULL, 2, 0, 20, 5);
	place(&mm_, 7, NULL, 0, 0, 13, 1);
	place(&mm_, 8, NULL, 1, 0, 40, 2);
	place(&mm_, 9, NULL, 1, 0, 6, 2);
	/* somebody writes: not now, and it costs no turn */
	mm_.wr = 1; um_count_maps(&mm_); mm_.wr = 0;
	if (nsaid) die("counted without the lock");
	um_count_maps(&mm_);
	if (nsaid != 1 || mm_.rd) die("not counted, or a lock left (%d)", mm_.rd);
	printf("    %s", said);
	if (strlen(said) > 480) die("a long line");
	if (sscanf(said, "cohost: maps: host pid %d (%15[^)]) has %lu, and the host refused one more: java %lu/%lu native %lu/%lu anon %lu/%lu file %lu/%lu device %lu/%lu none %lu/%lu kernel %lu/%lu; ms %lu err %d; in file: copies %lu/%lu shared %lu/%lu",
		   &pid, comm, &all, &n[0], &p[0], &n[1], &p[1], &n[2], &p[2], &n[3], &p[3], &n[4], &p[4], &n[5], &p[5], &n[6], &p[6], &ms, &err, &cow, &cowp, &shm, &shmp) != 23 || err)
		die("the line");
	if (n[0] != 700 || p[0] != 2100 || n[1] != 302 || p[1] != 611 || n[2] != 133 || p[2] != 133 || n[3] != 322 || p[3] != 1216 || n[4]) die("kinds");
	if (cow != 20 || cowp != 40 || shm != 20 || shmp != 100) die("kinds of file: copies %lu/%lu shared %lu/%lu", cow, cowp, shm, shmp);
	f = fopen("/proc/self/maps", "r");
	for (i = 0; getline(&l, &z, f) > 0; i++) below += strtoul(l, NULL, 16) < TASK_SIZE;
	for (int k = 0; k < 7; k++) sum += n[k];
	/* reading it that way takes a mapping or two of its own */
	if (sum != all || (int) all > i || i - (int) all > 3 || n[5] < 13 || n[5] != below - 700 - 302 - 133 - 322) die("%lu of %d, none %lu, %lu below", all, i, n[5], below);
#if HAS_DIRECT
	/* um_direct: a second line, and a page of the store is no copy */
	um_direct_mode = 2; mm_.context.maps_counted = 0; um_count_maps(&mm_); um_direct_mode = 0;
	if (nsaid != 3 || strcmp(said, "cohost: maps: host pid 4711: direct 64/256 of the file ones\n")) die("direct: %s", said);
	atomic_inc(&maps_left); nsaid = 1;
#endif
	/* once for each mm, three in all */
	um_count_maps(&mm_);
	if (nsaid != 1) die("counted again");
	for (i = 0; i < 6; i++) { mm_.context.maps_counted = 0; um_count_maps(&mm_); }
	if (nsaid != 3) die("%d times", nsaid);
	puts("ok: maps");
}
static void on_abort(int s) { die("written beyond a line"); }
int main(int c, char **v)
{
	signal(SIGABRT, on_abort);	/* gcc's own look at the buffers */
	signal(SIGSEGV, on_abort);
	if (c > 1 && !strcmp(v[1], "lines")) lines();
	else if (c > 1 && !strcmp(v[1], "rooms")) rooms();
	else if (c > 1 && !strcmp(v[1], "maps")) maps();
	else if (c > 1 && !strcmp(v[1], "sched")) sched();
	else return 2;
	return 0;
}
