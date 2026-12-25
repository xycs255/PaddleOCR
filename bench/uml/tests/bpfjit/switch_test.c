/*
 * The switch um_bpf_jit= itself (arch/arm64/um/bpf_jit.c): what a write says while the self test runs, after one that
 * did not come back, and whether the param lock is free meanwhile. switch.inc is cut out by check-bpfjit.sh.
 */
#include <errno.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>

typedef unsigned long long u64;
#define __read_mostly
#define __initdata
#define __ro_after_init
#define __init
#define unlikely(x) (x)
#define READ_ONCE(x) (x)
#define WRITE_ONCE(x, v) ((x) = (v))
#define NSEC_PER_MSEC 1000000
#define div_u64(a, b) ((a) / (b))
#define ktime_get_ns() 0ULL
#define pr_info(...) do { } while (0)
#define pr_err(...) do { } while (0)
#define strscpy(d, s) snprintf(d, sizeof(d), "%s", s)
#define sysfs_streq(a, b) (!strcmp(a, b))
#define sysfs_emit sprintf
#define THIS_MODULE 0
#define PF_EXITING 4
#define late_initcall(f)
#define __module_param_call(...)
struct kernel_param;
struct kernel_param_ops { int (*set)(const char *, const struct kernel_param *); int (*get)(char *, const struct kernel_param *); };
struct task_struct { unsigned flags; int refs; } a, b, *current = &a;
static struct task_struct *get_task_struct(struct task_struct *t) { t->refs++; return t; }
static void put_task_struct(struct task_struct *t) { t->refs--; }
static int locked;
static void kernel_param_lock(int m) { (void)m; if (locked++) { puts("FAIL: the param lock is taken: a writer would hang"); exit(1); } }
static void kernel_param_unlock(int m) { (void)m; locked--; }

static const char *(*self_test)(void);
static const char *um_bpf_jit_test(void) { return self_test(); }
#include "switch.inc"

static char text[200];
static int wr(const char *v) { kernel_param_lock(0); int r = um_bpf_jit_set(v, NULL); kernel_param_unlock(0); return r; }
static const char *rd(void) { kernel_param_lock(0); um_bpf_jit_get(text, NULL); kernel_param_unlock(0); text[strcspn(text, "\n")] = 0; return text; }
#define IS(got, want) do { long g = (got), w = (want); if (g != w) { printf("FAIL: switch_test.c:%d: %s: %ld, wanted %ld\n", __LINE__, #got, g, w); exit(1); } } while (0)
#define SAYS(want) do { if (strcmp(rd(), want)) { printf("FAIL: switch_test.c:%d: \"%s\", wanted \"%s\"\n", __LINE__, text, want); exit(1); } } while (0)

static jmp_buf gone;
static const char *fine(void)
{
	IS(um_bpf_jit_here(), 1);
	IS(um_bpf_jit, 0);
	current = &b;			/* another writer, and a reader, in the middle of it */
	IS(um_bpf_jit_here(), 0);
	IS(wr("1"), -EBUSY);
	SAYS("off, the self test is running");
	current = &a;
	return NULL;
}
static const char *bad(void) { return "faults: NULL"; }
static const char *dies(void) { longjmp(gone, 1); }

int main(void)
{
	SAYS("off");
	IS(wr("test"), 0);		/* the command line: only kept */
	IS(boot_mode, JIT_TEST);
	self_test = fine;
	um_bpf_jit_init();
	IS(locked, 0);
	SAYS("off, self test passed");
	IS(wr("0"), 0);
	IS(wr("2"), -EINVAL);
	self_test = bad;
	IS(wr("1"), -EIO);
	IS(um_bpf_jit_here(), 0);
	SAYS("off, self test failed: faults: NULL");
	self_test = fine;		/* one that failed may be tried again */
	IS(wr("test"), 0);
	IS(a.refs, 0);

	/* the task is killed in the middle: nothing after the call of the test runs */
	self_test = dies;
	if (!setjmp(gone)) wr("1");
	IS(locked, 0);
	IS(a.refs, 1);			/* so its address is not used again while it stands there */
	current = &b;
	SAYS("off, the self test is running");
	IS(wr("1"), -EBUSY);
	a.flags = PF_EXITING;
	self_test = fine;
	IS(wr("1"), -EIO);
	SAYS("off, the self test crashed");
	IS(a.refs, 0);
	IS(wr("1"), -EIO);
	IS(um_bpf_jit, 0);
	IS(um_bpf_jit_here(), 0);
	a.flags = 0;

	/* as after a fresh boot: on, and it stays on */
	crashed = false;
	current = &a;
	IS(wr("1"), 0);
	IS(um_bpf_jit, 1);
	SAYS("on, self test passed");
	IS(wr("1"), 0);
	IS(wr("0"), -EBUSY);
	IS(wr("test"), -EBUSY);
	puts(" the switch: busy, failed, crashed, on");
	return 0;
}
