/* launch_test.c - the records of app starts: kernel/launch_stat.c as it is, with the least of a kernel around it. See check-launch.sh */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
static void die(const char *f, ...) { va_list ap; va_start(ap, f); fputs("FAIL: ", stderr); vfprintf(stderr, f, ap); fputs("\n", stderr); _exit(1); }
typedef uint8_t u8; typedef uint32_t u32; typedef uint64_t u64;
typedef struct { long c; } atomic_long_t; typedef struct { int c; } atomic_t;
#define atomic_long_read(a) __atomic_load_n(&(a)->c, 0)
#define atomic_long_add(n, a) ((void) __sync_fetch_and_add(&(a)->c, n))
#define atomic_long_inc(a) atomic_long_add(1, a)
#define atomic_read(a) __atomic_load_n(&(a)->c, 0)
#define atomic_set(a, v) __atomic_store_n(&(a)->c, v, 0)
#define atomic_inc(a) ((void) __sync_fetch_and_add(&(a)->c, 1))
#define atomic_inc_return(a) __sync_add_and_fetch(&(a)->c, 1)
static int atomic_dec_if_positive(atomic_t *a) { int o = atomic_read(a); while (o > 0 && !__atomic_compare_exchange_n(&a->c, &o, o - 1, 0, 5, 5)) ; return o - 1; }
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *) &(x) = (v))
#define cmpxchg(p, o, n) __sync_val_compare_and_swap(p, o, n)
#define xchg(p, v) __atomic_exchange_n(p, v, 5)
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define smp_store_release(p, v) __atomic_store_n(p, v, __ATOMIC_RELEASE)
#define likely(x) (x)
#define unlikely(x) (x)
#define __user
#define max(a, b) ((a) > (b) ? (a) : (b))
#define clamp(v, a, b) ((v) < (a) ? (a) : (v) > (b) ? (b) : (v))
#define div_u64(a, b) ((a) / (b))
#define NSEC_PER_MSEC 1000000L
#define PAGE_SIZE 4096UL
#define TASK_COMM_LEN 16
#include "hdr.inc"
struct mm_struct { struct { int launch; } context; unsigned long arg_start, arg_end; };
struct task_struct { int tgid; char comm[16]; struct task_struct *group_leader; struct mm_struct *mm; struct { struct um_fault_task flt; } thread; u64 ut; };
static __thread struct task_struct me;
#define current (&me)
#define task_tgid_nr(t) (t)->tgid
static void thread_group_cputime_adjusted(struct task_struct *t, u64 *u, u64 *s) { *u = t->ut; *s = 0; }
static long strncpy_from_user(char *d, const char *s, long n) { long i; for (i = 0; i < n; i++) if (!(d[i] = s[i])) return i; return n; }
struct kernel_param; struct kernel_param_ops { int (*set)(const char *, const struct kernel_param *); int (*get)(char *, const struct kernel_param *); };
static int param_get_int(char *b, const struct kernel_param *k) { return 0; }
#define core_param_cb(n, ops, arg, mode) static const struct kernel_param_ops *param_ = ops
static int kstrtoint(const char *s, int b, int *n) { char *e; *n = strtol(s, &e, b); return *e || e == s ? -EINVAL : 0; }
enum { SYSTEM_BOOTING, SYSTEM_RUNNING }; static int system_state;
static int cohost_prof_on = 1;
static unsigned long long clk = 1000;
static unsigned long long os_prof_clock(void) { return __atomic_load_n(&clk, 5); }
static unsigned long long os_prof_ns(unsigned long long t) { return t * 52; }
#define MS(n) ((n) * 1000000ULL / 52 + 1)
#define ktime_get() 0
static long long ktime_to_ms(long long t) { return 61234; }
static atomic_t cohost_stat_children, cohost_stat_execs;
static int scnprintf(char *b, int len, const char *f, ...) { va_list ap; int n; va_start(ap, f); n = vsnprintf(b, len, f, ap); va_end(ap); return n < len ? n : len - 1; }
struct seq_file { int n; };
#define seq_printf(m, ...) ((m)->n++, getenv("SHOW") ? printf(__VA_ARGS__) : 0)
#define GFP_KERNEL 0
#define kmalloc(n, g) malloc(n)
#define kfree free
#include "launch.inc"

static struct mm_struct zygote = { { UM_LAUNCH_ZYGOTE } };
static struct mm_struct mms[4000]; static int nmm;
/* as init_new_context() and cohost_child_start() */
static void forked(struct mm_struct *parent, int tgid, const char *comm)
{
	me = (struct task_struct) { .tgid = tgid, .mm = &mms[__sync_fetch_and_add(&nmm, 1)] };
	me.group_leader = &me;
	*me.mm = *parent;
#include "ctx.inc"
	strcpy(me.comm, comm);
	atomic_inc(&cohost_stat_children);
	um_launch_fork();
}
static void execed(const char *comm, const char *args, int len)
{
	me.mm = &mms[__sync_fetch_and_add(&nmm, 1)];
	*me.mm = (struct mm_struct) { .arg_start = (unsigned long) args, .arg_end = (unsigned long) args + len };
	strcpy(me.comm, comm);
	atomic_inc(&cohost_stat_execs);
	um_launch_exec();
}
static void fault(int kind, unsigned long addr, unsigned long ms, bool slow)
{
	unsigned long long t0 = os_prof_clock();

	me.thread.flt.kind = kind; me.thread.flt.addr = addr;
	__atomic_fetch_add(&clk, MS(ms), 5);
	um_launch_fault(&me.thread.flt, t0, t0 + MS(ms), slow);
}
#define ARGS(s) s, sizeof(s)
static void want(const char *l, const char *w) { if (!strstr(l, w)) die("no \"%s\" in: %s", w, l); }
static struct mm_struct *busy_mm; static volatile int stop;
static void *adder(void *x) { for (int i = 0; i < 50000; i++) { um_launch_add(busy_mm, UM_LCH_HANDS, 1); um_launch_add(busy_mm, UM_LCH_HAND_T, 3); } return NULL; }
static void *forker(void *x) { for (int i = 0; i < 30; i++) { forked(&zygote, 1000 + (long) x * 100 + i, "p"); if (um_launch_on(me.mm)) __sync_fetch_and_add((int *) &stop, 1); if (i % 3 == 0) execed("sh", ARGS("sh")); } return NULL; }

int main(void)
{
	struct task_struct app, child; pthread_t th[8]; struct seq_file m = { 0 }; int i, n; long a[2] = { 1, 1 };

	/* before the end of the boot there are no records, whatever forks; other programs do not end it */
	param_->set("40", NULL);
	forked(&zygote, 10, "main"); if (um_launch_on(me.mm) || me.mm->context.launch) die("a record during the boot");
	execed("bootstat", ARGS("/system/bin/bootstat\0--set_system_boot_reason")); execed("sh", ARGS("sh\0--record_boot_complete")); execed("bootstat", ARGS("bootstat"));
	forked(&zygote, 11, "main"); if (um_launch_on(me.mm)) die("not the end of the boot");
	system_state = SYSTEM_RUNNING;
	execed("bootstat", ARGS("/system/bin/bootstat\0--record_boot_complete\0-l"));
	/* zygote: an exec says so */
	execed("app_process64", ARGS("/system/bin/app_process64\0-Xzygote")); if (me.mm->context.launch != UM_LAUNCH_ZYGOTE) die("no zygote");
	/* a fork of another process: no */
	forked(&(struct mm_struct) { { 0 } }, 12, "init"); if (um_launch_on(me.mm)) die("not a zygote's");
	/* an app */
	forked(&zygote, 100, "main"); if (!um_launch_on(me.mm)) die("no record");
	app = me; strcpy(app.comm, "com.x y\ncam"); me = app; me.group_leader = &me;
	fault(UM_FLT_ANON, 0x10000000, 1, 0); fault(UM_FLT_ANON, 0x10001000, 1, 0); fault(UM_FLT_ANON, 0x10001800, 1, 0); fault(UM_FLT_ANON, 0x10010000, 1, 0);
	fault(UM_FLT_ANON, 0x10000000, 1, 0); fault(UM_FLT_ANON, 0x20000000, 1, 0); fault(UM_FLT_ANON, 0x20000000, 1, 0);
	fault(UM_FLT_COW, 0x1000, 2, 0); fault(UM_FLT_COWZ, 0x1000, 2, 0); fault(UM_FLT_FILE, 0x1000, 5, 0); fault(UM_FLT_FILE, 0x1000, 70, 1); fault(UM_FLT_REF, 0x1000, 1, 0);
	busy_mm = me.mm;
	for (i = 0; i < 8; i++) pthread_create(&th[i], NULL, adder, NULL);
	for (i = 0; i < 8; i++) pthread_join(th[i], NULL);
	um_launch_add(me.mm, UM_LCH_SYNC_T, MS(11)); um_launch_add(me.mm, UM_LCH_LOCK_T, MS(12)); um_launch_add(me.mm, UM_LCH_WAITS, 6); um_launch_add(me.mm, UM_LCH_WAIT_NS, 13000000); um_launch_add(me.mm, UM_LCH_THREADS, 14); um_launch_add(me.mm, UM_LCH_FORKS, 1);
	/* its own child is no app, and does not count in it */
	app = me; app.group_leader = &app; forked(app.mm, 101, "x"); if (um_launch_on(me.mm)) die("a record for two"); fault(UM_FLT_SWAP, 1, 1, 0);
	if (um_launch_report()) die("said before it is over");
	child = me; me = app; me.group_leader = &me; me.ut = 777000000;
	clk += MS(2100); um_launch_add(me.mm, UM_LCH_WAITS, 1000); fault(UM_FLT_SWAP, 1, 1, 0); fault(UM_FLT_SWAP, 1, 1, 0);
	if (um_launch_on(me.mm)) die("still counts");
	if (um_launch_report() != 1) die("not said");
	puts(um_launch_line(0));
	want(um_launch_line(0), "launch 1 pid 100 com.x_y_cam at 61.234s: faults one 4/4ms run 3/3ms zero 0/0ms cow 2/4ms file 2/5ms ref 1/1ms other 0/0ms slow 1/70ms; sync 11ms lock 12ms; hands 400000/62ms waits 6/13ms; threads 14 forks 1; all: forks 1 execs 0; cpu 777ms by 2");
	if (um_launch_report()) die("said twice");
	/* 39 are left: many at a time; those that exec give theirs back; each has its own */
	stop = 0; atomic_set(&cohost_stat_execs, 0);
	for (i = 0; i < 4; i++) pthread_create(&th[i], NULL, forker, (void *) (long) i);
	for (i = 0; i < 4; i++) pthread_join(th[i], NULL);
	if (atomic_read(&launch_left)) die("%d are left", atomic_read(&launch_left));
	/* one of 40 records is said and done, but may be used again: then 39 live processes that did not exec */
	for (i = n = 0; i < LAUNCHES; i++) n += launches[i].state == L_RUNS;
	if (n != 39) die("%d run", n);
	for (i = 0; i < LAUNCHES; i++) for (n = 0; n < i; n++) if (launches[i].state == L_RUNS && launches[n].state == L_RUNS && launches[i].tgid == launches[n].tgid) die("two of a process");
	for (i = 0; i < LAUNCHES; i++) if (launches[i].state == L_RUNS && launches[i].tgid % 100 % 3 == 0) die("a program has a record");
	/* what is over is said also if nothing faults any more, ten at a time and in order */
	clk += MS(3000);
	for (n = 0, i = 0; (stop = um_launch_report()); n += stop)
		for (int k = 0; k < stop; k++) { int o; if (stop > UM_LAUNCH_LINES || sscanf(um_launch_line(k), "cohost: launch %d", &o) != 1 || o <= i) die("order: %s", um_launch_line(k)); i = o; if (strstr(um_launch_line(k), "cpu")) die("whose cpu?"); }
	if (n != 39) die("%d said", n);
	/* again, by hand; off; and without a profile */
	param_->set("2", NULL); forked(&zygote, 200, "a"); if (!um_launch_on(me.mm)) die("not again"); um_launch_show(&m); if (m.n < 39) die("/proc has %d", m.n);
	/* the watchdog finds an app over that has no faults any more; another gets its record: what the old one does then is not in there */
	{
		struct task_struct old; struct launch *l = &launches[me.mm->context.launch - 1];

		me.group_leader = &me; strcpy(me.comm, "old"); fault(UM_FLT_ANON, 0x1000, 1, 0); old = me;
		clk += MS(3000); if (um_launch_report() != 1) die("the old one is not over");
		for (i = 0; i < LAUNCHES && l->tgid == 200; i++) { param_->set("1", NULL); forked(&zygote, 300 + i, "new"); }
		if (l->tgid == 200 || l->state != L_RUNS) die("test: nobody has its record");
		child = me; me = old; me.group_leader = &me; strcpy(me.comm, "old");
		fault(UM_FLT_ANON, 0x9000, 1, 0); um_launch_add(me.mm, UM_LCH_HANDS, 5);
		if (!strcmp(l->comm, "old") || atomic_long_read(&l->flt[LF_ONE]) || atomic_long_read(&l->cnt[UM_LCH_HANDS])) die("an old app is in the record of a new one");
		if (um_launch_on(me.mm)) die("an old app goes on looking");
		if (READ_ONCE(l->state) != L_RUNS) die("an old app ends the new one's record");
		me = child; me.group_leader = &me;
	}
	/* numbers of any size fit in a line of the log */
	for (i = 0; i < LF_KINDS; i++) atomic_long_add(1000000000000L, &launches[me.mm->context.launch - 1].flt[i]), atomic_long_add(1000000000000L, &launches[me.mm->context.launch - 1].flt_t[i]);
	for (i = 0; i < UM_LCH_CNTS; i++) um_launch_add(me.mm, i, 1000000000000L);
	clk += MS(3000); if (um_launch_report() != 1 || strlen(um_launch_line(0)) > 599) die("a long one: %zu", strlen(um_launch_line(0)));
	param_->set("0", NULL); forked(&zygote, 201, "a"); if (um_launch_on(me.mm)) die("0 is off");
	cohost_prof_on = 0; param_->set("5", NULL); forked(&zygote, 202, "a"); if (um_launch_on(me.mm)) die("no profile, no record");
	(void) a; (void) child;
	puts("ok: launches");
	return 0;
}
