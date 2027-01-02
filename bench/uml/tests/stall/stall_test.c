/*
 * stall_test.c - the "cohost: stall " lines (cohost_stall_log): the kernel's code (cut.py) with ticks that are made up.
 *   lines	what is printed for each kind of stall, letter by letter; what is none; the switch; one question to the host per tick
 *   limit	two lines a second, after 200 lines two a minute, the longest first; all are counted; a full ring
 *   race	four CPUs that stall while the work item prints: no line is mixed from two (build with -fsanitize=thread)
 *   kvm	what a replay of the log of kernel unmaps, or a sync, that went on meanwhile adds to the line
 *   site	who is named when a tick hits an outline atomic: its caller, or that one's, if it is libc or a spin lock
 *   kvmrace	records of such replays that are taken over while they are read: none is mixed from two
 *   ran	os_prof_ran() on real threads: one that sleeps, one that works, a new one
 */
#define _GNU_SOURCE
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
static void die(const char *f, ...) { va_list ap; va_start(ap, f); fputs("FAIL: ", stderr); vfprintf(stderr, f, ap); fputs("\n", stderr); _exit(1); }
typedef uint32_t u32; typedef uint64_t u64;
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define smp_store_release(p, v) __atomic_store_n(p, v, __ATOMIC_RELEASE)
#define xchg(p, v) __atomic_exchange_n(p, v, __ATOMIC_SEQ_CST)
#define likely(x) (x)
#define unlikely(x) (x)
#define min(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ < b_ ? a_ : b_; })
#define min_t(t, a, b) ({ t a_ = (a), b_ = (b); a_ < b_ ? a_ : b_; })
#define max_t(t, a, b) ({ t a_ = (a), b_ = (b); a_ > b_ ? a_ : b_; })
#define div_u64(a, b) ((unsigned long long) (a) / (b))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof(*(a)))
/* -fsanitize=thread knows no fences */
static int fence_;
#define smp_wmb() ((void) __atomic_fetch_add(&fence_, 1, __ATOMIC_SEQ_CST))
#define smp_rmb() smp_wmb()
#define U32_MAX UINT32_MAX
#define NSEC_PER_USEC 1000L
#define NSEC_PER_MSEC 1000000L
#define NSEC_PER_SEC 1000000000L
#define TASK_COMM_LEN 16
#define KSYM_NAME_LEN 512
#define NR_CPUS 8
#define HZ 250
#define __read_mostly
#define ____cacheline_aligned __attribute__((aligned(64)))
#define core_param(...)
#define for_each_possible_cpu(c) for (c = 0; c < NR_CPUS; c++)
static unsigned long jiffies = 1000;
#define time_after_eq(a, b) ((long) ((a) - (b)) >= 0)
#include "types.inc"
static struct prof_cpu prof_buf[2][NR_CPUS]; static int prof_live;
static unsigned long long prof_idle_since[NR_CPUS];
struct task { int tgid; void *mm; }; static struct task me = { 7, NULL }; static struct task *cpu_tasks[NR_CPUS] = { [0 ... NR_CPUS - 1] = &me };
#define current (&me)
enum { UM_LCH_HANDS, UM_LCH_HAND_T };
#define um_launch_add(...) ((void) 0)
static unsigned long fake_site(unsigned long pc, unsigned long lr, unsigned long fp, u32 *how) { *how = lr; return pc; }
/* the kernel's text: functions at 0x1000, a spin lock's at 0x2000, atomics at 0x3000 and 0x3100, 0x40 each, libc at 0x4000 */
#define __aarch64__
#define prof_is_text(pc) ((pc) >= 0x1000 && (pc) < 0x5000)
#define prof_text(pc) (prof_is_text(pc) ? (pc) : 0UL)
#define prof_is_libc(pc) ((pc) >= 0x4000 && (pc) < 0x5000)
#define in_lock_functions(pc) ((pc) >= 0x2000 && (pc) < 0x3000)
#define prof_in_syscall(pc) false
#define MODULES_VADDR 1
#define MODULES_END 2
#define is_vmalloc_addr(p) false
static unsigned long kallsyms_lookup_name(const char *n) { return !strcmp(n, "__aarch64_cas8_acq") ? 0x3000 : !strcmp(n, "__aarch64_swp4_rel") ? 0x3100 : 0; }
static int kallsyms_lookup_size_offset(unsigned long a, unsigned long *size, unsigned long *off) { *size = 0x40; *off = 0; return 1; }
static int os_prof_peek(unsigned long at, unsigned long f[2]) { f[0] = 0; f[1] = at == 0x9000 ? 0x1804 : 0; return at == 0x9000; }
#include "site.inc"
#undef __aarch64__
static unsigned long (*const real_site)(unsigned long, unsigned long, unsigned long, u32 *) = prof_site;
#define prof_site fake_site
static void prof_add(struct prof_cpu *c, const struct prof_hit *h, u32 n) { }
static void prof_add_wait(struct prof_cpu *c, const struct prof_hit *h, u64 ns) { }
static u64 now = 1000 * 1000000000ULL, got; static long asked;
static bool ticking; static u64 ticks_;
static unsigned long long os_prof_clock(void) { return ticking ? now + __atomic_add_fetch(&ticks_, 1, __ATOMIC_RELAXED) : now; }
static unsigned long long os_prof_ns(unsigned long long t) { return t; }
static __thread u64 my_ran;
static unsigned long long os_prof_ran(void) { u64 r = got + my_ran; __atomic_fetch_add(&asked, 1, __ATOMIC_RELAXED); got = 0; return r; }
static int lookup_symbol_name(unsigned long pc, char *s) { if (pc < 0x100) return -1; snprintf(s, KSYM_NAME_LEN, "fn_%lx", pc); return 0; }
static char out[64][200]; static int lines; static bool quiet;
static void check_race_line(const char *s);
static __attribute__((format(printf, 1, 2))) void pr_info(const char *f, ...)
{
	va_list ap; char b[200]; va_start(ap, f); vsnprintf(b, sizeof(b), f, ap); va_end(ap);
	if (quiet) { check_race_line(b); lines++; return; }
	if (lines < 64) strcpy(out[lines], b);
	lines++;
}
struct work_struct { void (*fn)(struct work_struct *); };
#define DECLARE_WORK(n, f) struct work_struct n = { f }
static long queued; static bool hold;
#define queue_work(q, w) do { __atomic_fetch_add(&queued, 1, __ATOMIC_RELAXED); if (!hold) (w)->fn(w); } while (0)
#include "code.inc"
struct evt { void (*event_handler)(struct evt *); }; static void none(struct evt *e) { }
#define um_gc_pause_tick() do { } while (0)	/* ../gcpause */
static void timer_irq(void) { struct evt e = { none }, *evt = &e;
#include "timer.inc"
}
#define MS 1000000ULL
/* a tick, handled at once or when interrupts are on again, wait ms later */
static void tick(int cpu, int where, unsigned long pc, u32 how, int off, u64 late_us, u64 ran_ms) { got = ran_ms * MS; cohost_prof_tick(cpu, where, pc, how, 0, off, late_us * 1000); }
static void expect(const char *what, const char *want)
{
	timer_irq();
	if (!want ? lines != 0 : lines != 1 || strcmp(out[0], want)) die("%s: %d lines, \"%s\", not \"%s\"", what, lines, lines ? out[0] : "", want ?: "");
	if (want) printf("%s", out[0]);
	lines = 0; jiffies += HZ;
}
/* a replay of ms milliseconds is over */
static void op(int what, u64 ms, long n) { cohost_prof_kvm(what, ms * MS, n, n + 1, n + 2); }
static void t_kvm(void)
{
	op(KVO_FULL, 219, 26214); now += 1 * MS;
	tick(0, PROF_KERN, 0x100, HOW_IN, 1, 0, 0); now += 221 * MS + 1; got = 218 * MS; cohost_prof_replay(0);
	expect("over before it began", "cohost: stall ms=221 cpu=0 at=fn_100 steal=3 irqs_off=1\n");
	now += 1000 * MS;
	tick(0, PROF_KERN, 0x100, HOW_IN, 1, 0, 0); now += 219 * MS; op(KVO_FULL, 219, 26214); op(KVO_SYNC, 80, 7); now += 2 * MS + 1; got = 218 * MS; cohost_prof_replay(0);
	expect("a CPU that waited", "cohost: stall ms=221 cpu=0 at=fn_100 steal=3 irqs_off=1 kvm=full kvm_ms=219 entries=26214 pages=26215 calls=26216\n");
	/* and the one that did it: a tick that comes late, 1 ms after it */
	tick(5, PROF_KERN, 0x200, HOW_HOST, 1, 221000, 160); expect("the CPU that did it", "cohost: stall ms=221 cpu=5 at=fn_200~ steal=61 irqs_off=1 kvm=full kvm_ms=219 entries=26214 pages=26215 calls=26216\n");
	now += 1000 * MS; op(KVO_REPLAY, 49, 1); now += 1 * MS;
	tick(5, PROF_KERN, 0x200, HOW_IN, 0, 150000, 150); expect("49 ms are not long", "cohost: stall ms=150 cpu=5 at=fn_200 steal=0 irqs_off=0\n");
	op(KVO_REPLAY, 50, 1); tick(5, PROF_KERN, 0x200, HOW_IN, 0, 150000, 150); expect("50 ms are", "cohost: stall ms=150 cpu=5 at=fn_200 steal=0 irqs_off=0 kvm=replay kvm_ms=50 entries=1 pages=2 calls=3\n");
	now += 1000 * MS; op(KVO_LAP, 60, 1); tick(5, PROF_KERN, 0x200, HOW_IN, 0, 150000, 150); expect("lapped", "cohost: stall ms=150 cpu=5 at=fn_200 steal=0 irqs_off=0 kvm=lap kvm_ms=60 entries=1 pages=2 calls=3\n");
	now += 1000 * MS; op(KVO_SYNC, 99, 1); tick(5, PROF_KERN, 0x200, HOW_IN, 0, 150000, 150); expect("a sync", "cohost: stall ms=150 cpu=5 at=fn_200 steal=0 irqs_off=0 kvm=sync kvm_ms=99 entries=1 pages=2 calls=3\n");
	puts("ok: kvm");
}

static void site(const char *what, unsigned long pc, unsigned long lr, unsigned long fp, unsigned long want, u32 how)
{
	u32 h = 99; unsigned long r = real_site(pc, lr, fp, &h);
	if (r != want || (r && h != how)) die("%s: %#lx how %u, not %#lx how %u", what, r, h, want, how);
}
static void t_site(void)
{
	prof_find_atomics();
	if (prof_atomics_n != 2) die("%d atomics", prof_atomics_n);
	site("a function", 0x1100, 0x1504, 0x9000, 0x1100, HOW_IN);
	site("an atomic", 0x3000, 0x1504, 0x9000, 0x1500, HOW_IN);
	site("its last byte", 0x313c, 0x1504, 0x9000, 0x1500, HOW_IN);
	site("behind it", 0x3040, 0x1504, 0x9000, 0x3040, HOW_IN);
	site("a spin lock's atomic", 0x3010, 0x2104, 0x9000, 0x1800, HOW_LOCK);
	site("libc's atomic", 0x3010, 0x4104, 0x9000, 0x1800, HOW_LIBC);
	site("nobody knows", 0x3010, 0x7, 0x9000, 0, 0);
	site("a spin lock", 0x2100, 0x1504, 0x9000, 0x1500, HOW_LOCK);
	puts("ok: site");
}

static u32 all(void) { u32 n = 0; int c; for_each_possible_cpu(c) n += prof_stalls[c].all; return n; }

static void t_lines(void)
{
	long a; int i; u32 n;

	tick(1, PROF_BKERN, 0x100, HOW_IN, 0, 99999, 0); expect("99.999 ms", NULL);
	if (queued) die("a work item for nothing");
	tick(1, PROF_BKERN, 0x100, HOW_IN, 0, 100000, 0); expect("100 ms", "cohost: stall ms=100 cpu=1 at=fn_100 steal=100 irqs_off=0\n");
	tick(5, PROF_KERN, 0x200, HOW_HOST, 0, 215400, 15); expect("a host call", "cohost: stall ms=215 cpu=5 at=fn_200~ steal=200 irqs_off=0\n");
	tick(2, PROF_BKERN, 0x300, HOW_LOCK, 1, 130000, 129); expect("a lock, interrupts off", "cohost: stall ms=130 cpu=2 at=fn_300! steal=1 irqs_off=1\n");
	tick(2, PROF_BKERN, 0x300, HOW_IN, 0, 130000, 500); expect("ran more than that since the last tick", "cohost: stall ms=130 cpu=2 at=fn_300 steal=0 irqs_off=0\n");
	tick(0, PROF_GUEST, 0x12345, 0, 0, 350000, 2); expect("a guest", "cohost: stall ms=350 cpu=0 at=guest steal=348 irqs_off=0\n");
	prof_idle_since[3] = 1; tick(3, PROF_KERN, 0x400, 0, 1, 1261918, 0); prof_idle_since[3] = 0;
	expect("idle", "cohost: stall ms=1261 cpu=3 at=idle steal=1261 irqs_off=0\n");
	tick(3, PROF_BKERN, 0, HOW_LIBC, 0, 100000, 0); expect("nobody knows where", "cohost: stall ms=100 cpu=3 at=? steal=100 irqs_off=0\n");
	/* interrupts off: only the replay knows how long; since is odd, 1 ns too late */
	tick(4, PROF_BKERN, 0x500, HOW_IN, 1, 0, 0); expect("a tick with interrupts off", NULL);
	now += 99 * MS; cohost_prof_replay(4); expect("off for 99 ms", NULL);
	tick(4, PROF_BKERN, 0x500, HOW_IN, 1, 0, 0); now += 179 * MS + 1; got = 170 * MS; cohost_prof_replay(4);
	expect("off for 179 ms", "cohost: stall ms=179 cpu=4 at=fn_500 steal=9 irqs_off=1\n");
	cohost_prof_replay(4); expect("once", NULL);
	/* from one thread to the next */
	cohost_prof_hand(6, 99 * MS); expect("handed over in 99 ms", NULL);
	got = 1 * MS; cohost_prof_hand(6, 300 * MS); expect("handed over in 300 ms", "cohost: stall ms=300 cpu=6 at=hand steal=299 irqs_off=0\n");
	cohost_prof_hand(6, 61 * NSEC_PER_SEC); expect("a time that is none", NULL);
	/* one question per tick, also when all is well: the next one needs it */
	a = asked; for (i = 0; i < 100; i++) tick(1, i & 1 ? PROF_GUEST : PROF_KERN, 0x100, 0, 0, 0, 4); if (asked - a != 100) die("asked the host %ld times in 100 ticks", asked - a);
	expect("100 good ticks", NULL);
	/* off */
	a = asked; n = all(); cohost_stall_log = false;
	tick(1, PROF_KERN, 0x100, 0, 0, 500000, 0); expect("off: late", NULL);
	tick(1, PROF_KERN, 0x100, 0, 1, 0, 0); now += 500 * MS; cohost_prof_replay(1); expect("off: interrupts", NULL);
	cohost_prof_hand(1, 500 * MS); expect("off: handed over", NULL);
	if (asked != a || all() != n) die("off, and it asked %ld times and counted %u", asked - a, all() - n);
	puts("ok: lines");
}

static void t_limit(void)
{
	static const char *const want[] = { "ms=900 cpu=4 ", "ms=800 cpu=1 " };
	int i, c; u32 n, a;

	/* all CPUs stood still: one line of them each would be too many */
	for (c = 0; c < NR_CPUS; c++) tick(c, PROF_GUEST, 0, 0, 0, (c == 4 ? 900 : c == 1 ? 800 : 200 + c) * 1000, 0);
	timer_irq();
	if (lines != 2) die("%d lines for 8 CPUs at a time", lines);
	for (i = 0; i < 2; i++) if (!strstr(out[i], want[i])) die("line %d is %s", i, out[i]);
	jiffies += HZ - 1; tick(0, PROF_GUEST, 0, 0, 0, 950000, 0); timer_irq(); if (lines != 2) die("a third line in the same second");
	jiffies += 1; tick(0, PROF_GUEST, 0, 0, 0, 100000, 0); timer_irq(); if (lines != 3) die("%d lines: none in the next second", lines);
	tick(0, PROF_GUEST, 0, 0, 0, 110000, 0); timer_irq(); if (lines != 4) die("%d lines: not the second one", lines);
	tick(0, PROF_GUEST, 0, 0, 0, 110000, 0); timer_irq(); if (lines != 4) die("%d lines: more than two", lines);
	if (all() != 12 || prof_stalls_said != 4) die("counted %u, printed %u, not 12 and 4", all(), prof_stalls_said);
	/* nobody prints: the first four stay, the rest is only counted */
	jiffies += HZ; lines = 0;
	for (i = 0; i < 9; i++) tick(3, PROF_GUEST, 0, 0, 0, (i < 4 ? 400 - i : 1000 + i) * 1000, 0);
	timer_irq();
	if (lines != 2 || !strstr(out[0], "ms=400 ") || !strstr(out[1], "ms=399 ")) die("a full ring: %d lines, %s", lines, out[0]);
	if (all() != 21) die("a full ring: counted %u, not 21", all());
	hold = true; queued = 0; for (i = 0; i < 5; i++) timer_irq(); if (queued) die("a work item for nothing");
	/* for hours: two a second until there are 200, then two a minute */
	hold = false; n = prof_stalls_said; lines = 0; a = all();
	for (i = 0; i < 600; i++) { jiffies += HZ; for (c = 0; c < 3; c++) tick(c, PROF_GUEST, 0, 0, 0, 150000, 0); timer_irq(); if (i < 90 && lines != 2 * (i + 1)) die("%d lines in %d s", lines, i + 1); }
	if (n + lines < 200 + 2 * 7 || n + lines > 200 + 2 * 9) die("%u lines after 10 minutes", n + lines);
	if (all() - a != 1800 || prof_stalls_said != n + lines) die("10 minutes: counted %u, printed %u", all() - a, prof_stalls_said - n);
	puts("ok: limit");
}

/* ms, cpu and steal of one stall belong together: ms = 1000 * k + cpu, steal = ms - cpu */
static void check_race_line(const char *s)
{
	int cpu; u32 ms, steal; char at[32];
	if (sscanf(s, "cohost: stall ms=%u cpu=%d at=%31s steal=%u", &ms, &cpu, at, &steal) != 4 || ms % 1000 != cpu || steal != ms - cpu) die("mixed: %s", s);
}
static int stop;
static void *kvm_racer(void *arg)
{
	unsigned long k = (long) arg * 1000;
	for (; !READ_ONCE(stop); k += 8) { cohost_prof_kvm(1 + k % 4, 100 * MS + k, k + 1, k + 2, k + 3); if (!(k & 1023)) sched_yield(); }
	return NULL;
}
static void t_kvmrace(void)
{
	pthread_t t[4]; long i, seen = 0; struct timespec a, b; struct prof_kvm k;
	ticking = true;
	for (i = 0; i < 4; i++) pthread_create(&t[i], NULL, kvm_racer, (void *) (i + 1));
	clock_gettime(CLOCK_MONOTONIC, &a);
	do {
		prof_kvm_find(&k, 1000 * MS);
		if (k.what) { u64 n = k.ticks - 100 * MS; seen++; if (k.entries != n + 1 || k.pages != n + 2 || k.calls != n + 3 || k.what != (int) (1 + n % 4)) die("mixed: %llu %lu %lu %lu %d", (unsigned long long) n, k.entries, k.pages, k.calls, k.what); }
		clock_gettime(CLOCK_MONOTONIC, &b);
	} while (b.tv_sec - a.tv_sec < 3 || seen < 1000);
	WRITE_ONCE(stop, 1); for (i = 0; i < 4; i++) pthread_join(t[i], NULL);
	printf("ok: kvmrace: %ld records\n", seen);
}
static void *racer(void *arg)
{
	int cpu = (long) arg, k; struct prof_hit h = { .where = PROF_GUEST };
	for (k = 1; !READ_ONCE(stop); k = k % 1000 + 1) { prof_stall(cpu, &h, (k * 1000ULL + cpu) * MS, cpu * MS, 0); if (!(k & 7)) sched_yield(); }
	return NULL;
}
static void t_race(void)
{
	pthread_t t[4]; long i; struct timespec a, b;
	quiet = true;
	for (i = 0; i < 4; i++) pthread_create(&t[i], NULL, racer, (void *) (i + 1));
	clock_gettime(CLOCK_MONOTONIC, &a);
	do { jiffies += 60 * HZ; timer_irq(); clock_gettime(CLOCK_MONOTONIC, &b); } while (b.tv_sec - a.tv_sec < 3 || lines < 1000);
	WRITE_ONCE(stop, 1); for (i = 0; i < 4; i++) pthread_join(t[i], NULL);
	printf("ok: race: %d lines of %u stalls\n", lines, all());
}

#define os_prof_ran real_prof_ran
#include "os.inc"
#undef os_prof_ran
static void work(u64 ms) { u64 t = pin_cputime() + ms * MS; struct timespec s; do clock_gettime(CLOCK_MONOTONIC, &s); while (pin_cputime() < t); }
static void work2(u64 ms) { struct timespec s, e; clock_gettime(CLOCK_THREAD_CPUTIME_ID, &s); do clock_gettime(CLOCK_THREAD_CPUTIME_ID, &e); while ((e.tv_sec - s.tv_sec) * 1000000000LL + e.tv_nsec - s.tv_nsec < (long long) (ms * MS)); }
static void *fresh(void *x) { u64 r = real_prof_ran(); if (r > 50 * MS) die("a new thread has run %llu ms already", (unsigned long long) r / MS); return NULL; }
static void t_ran(void)
{
	struct timespec d = { 0, 150 * MS }; pthread_t t; u64 r;
	(void) work; work2(60); real_prof_ran();
	nanosleep(&d, NULL); r = real_prof_ran(); if (r > 50 * MS) die("slept 150 ms, ran %llu ms of it", (unsigned long long) r / MS);
	work2(80); r = real_prof_ran(); if (r < 80 * MS || r > 140 * MS) die("worked for 80 ms, ran %llu", (unsigned long long) r / MS);
	pthread_create(&t, NULL, fresh, NULL); pthread_join(t, NULL);
	puts("ok: ran");
}

int main(int argc, char **argv)
{
	const char *t = argc > 1 ? argv[1] : "";
	if (!strcmp(t, "lines")) t_lines(); else if (!strcmp(t, "limit")) t_limit(); else if (!strcmp(t, "race")) t_race(); else if (!strcmp(t, "ran")) t_ran();
	else if (!strcmp(t, "kvm")) t_kvm(); else if (!strcmp(t, "site")) t_site(); else if (!strcmp(t, "kvmrace")) t_kvmrace(); else return 2;
	return 0;
}
