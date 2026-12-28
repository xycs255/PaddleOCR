/*
 * err_test.c - which calls the host's kgsl refused: kgslpt_err.c, unchanged, against a host that
 * answers GET_FAULT_REPORT the way the phone's driver does (kgsl_ioctl_get_fault_report(): only
 * for a context that it has given up; counts first, then as many faults as there is a place for)
 * and the count of a context's faults the way kgsl_get_ctxt_properties() does.
 */
#include "kshim.h"
#include "kgslpt_uapi.h"
#include "kgslpt_err.h"

static struct task_struct leader = { .pid = 805, .comm = "ndroid.systemui" }, render = { .pid = 940, .comm = "RenderThread" };
__thread struct task_struct *current;
__thread int locked;
int fail_alloc;
char console[8192];
static int fails, checks, asked;
static int looks, faults_ret;		/* the question for the count of faults, and that the host does not know it */
static u32 ctx_faults[32], ctx_ts[32];
static u64 clock_ns = 22000000000ull;
#define T(c) do { __atomic_add_fetch(&checks, 1, __ATOMIC_SEQ_CST); if (!(c)) { __atomic_add_fetch(&fails, 1, __ATOMIC_SEQ_CST); printf("  FAIL %s:%d %s\n", __func__, __LINE__, #c); } } while (0)

u64 local_clock(void)
{
	return __atomic_add_fetch(&clock_ns, 1000000, __ATOMIC_SEQ_CST);
}

static pthread_mutex_t out = PTHREAD_MUTEX_INITIALIZER;
void say(const char *fmt, ...)
{
	va_list va;
	size_t n;

	pthread_mutex_lock(&out);
	n = strlen(console);
	va_start(va, fmt);
	vsnprintf(console + n, sizeof(console) - n, fmt, va);
	va_end(va);
	pthread_mutex_unlock(&out);
}

void seq_printf(struct seq_file *m, const char *fmt, ...)
{
	va_list va;

	va_start(va, fmt);
	m->n += vsnprintf(m->b + m->n, sizeof(m->b) - m->n, fmt, va);
	va_end(va);
}

/* GETPROPERTY(CONTEXT_PROPERTY): a pointer in the struct that a pointer leads to; both must be the kernel's own */
static int host_property(unsigned long arg)
{
	struct kgslpt_device_getproperty *p = (void *)arg;
	struct kgslpt_context_property *c = (void *)(unsigned long)p->value;
	u32 v[2];

	T(p->type == 0x28 && p->sizebytes == 24 && c->type == 1 && c->size == 8);
	__atomic_add_fetch(&looks, 1, __ATOMIC_SEQ_CST);
	if (faults_ret)
		return faults_ret;
	if (c->contextid < 12 || c->contextid >= 32)
		return -EINVAL;
	v[0] = __atomic_load_n(&ctx_faults[c->contextid], __ATOMIC_SEQ_CST);
	v[1] = __atomic_load_n(&ctx_ts[c->contextid], __ATOMIC_SEQ_CST);
	memcpy((void *)(unsigned long)c->data, v, c->size);
	return 0;
}

/* the host: context 12 is gone and had 6 page faults, 13 hung, 14 is alive, the rest is nobody's */
int os_ioctl_generic(int fd, unsigned int cmd, unsigned long arg)
{
	struct kgslpt_fault_report *r = (void *)arg;
	struct kgslpt_fault *l = (void *)(unsigned long)r->faultlist;
	int faults;
	u32 i, k;

	if (cmd == 0xc0180902u) {
		T(fd == 77 && !locked);
		return host_property(arg);
	}
	faults = r->context_id == 12 ? 6 : 0;
	T(fd == 77 && cmd == 0xc018095eu && !locked);
	__atomic_add_fetch(&asked, 1, __ATOMIC_SEQ_CST);
	if (r->context_id < 12 || r->context_id > 13)
		return -EINVAL;
	T(r->faultsize == sizeof(*l) && r->faultnents == 2);
	for (i = 0; i < r->faultnents && !l[i].fault; i++)
		;
	if (i == r->faultnents) {
		if (faults)
			l[0] = (struct kgslpt_fault) { .type = 1, .count = faults };
		return 0;
	}
	for (i = 0; i < r->faultnents; i++)
		for (k = 0; l[i].type == 1 && k < l[i].count && k < (u32)faults; k++) {
			struct kgslpt_pagefault f = { .fault_addr = 0x4000100000ull + 0x1000 * k, .fault_type = 5 + k % 2 };

			memcpy((void *)(unsigned long)(l[i].fault + k * l[i].size), &f, min(sizeof(f), (size_t)l[i].size));
		}
	return 0;
}

static const char *show(void)
{
	static struct seq_file m;

	m = (struct seq_file) { .n = 0 };
	kgslpt_err_show(&m);
	return m.b;
}

static void submit(u32 ctx, long ret)
{
	struct kgslpt_gpu_command g = { .context_id = ctx };

	kgslpt_err_check(77, KGSLPT_IOCTL_GPU_COMMAND, &g, kgslpt_err_asked(77, KGSLPT_IOCTL_GPU_COMMAND, &g), ret);
}

static void reset_stat(u32 ctx, u32 stat)
{
	u32 v = ctx, a;
	struct kgslpt_device_getproperty p = { .type = 9, .value = (unsigned long)&v, .sizebytes = 4 };

	a = kgslpt_err_asked(77, KGSLPT_IOCTL_GETPROPERTY, &p);
	T(a == ctx);
	v = stat;		/* the host puts the answer where the question was */
	kgslpt_err_check(77, KGSLPT_IOCTL_GETPROPERTY, &p, a, 0);
}

static void destroy(u32 ctx, long ret)
{
	struct kgslpt_drawctxt_destroy d = { ctx };

	T(!kgslpt_err_asked(77, KGSLPT_IOCTL_DRAWCTXT_DESTROY, &d));
	kgslpt_err_check(77, KGSLPT_IOCTL_DRAWCTXT_DESTROY, &d, 0, ret);
}

static void later(int ms) { __atomic_add_fetch(&clock_ns, ms * 1000000ull, __ATOMIC_SEQ_CST); }

static int count(const char *s, const char *what)
{
	int n = 0;

	for (; (s = strstr(s, what)); s++)
		n++;
	return n;
}

/* faults that no call told of: the command is over, the picture is not finished, GPU_RESET_STAT says nothing */
static void t_faults(void)
{
	const int l = looks;
	int i;

	*console = 0;
	reset_stat(20, 0);
	T(looks == l + 1 && strstr(show(), "\nhostfaults looks=") && strstr(show(), " faults=0 no=0\n"));
	/* not at every question of a driver that asks after each wait */
	for (i = 0; i < 5; i++)
		reset_stat(20, 0);
	T(looks == l + 1);
	later(20);
	reset_stat(20, 0);
	T(looks == l + 2 && !*console);
	ctx_faults[20] = 2;
	ctx_ts[20] = 777;
	later(20);
	reset_stat(20, 0);
	T(strstr(show(), " faults=2 no=0\n") && strstr(show(), "hosterr 0 cmd=CTX_FAULTS err=0 ctx=20 stat=0 n=1 ") && strstr(show(), " pf=0 faults=2 ts=777\n"));
	T(count(console, "kgslpt: hosterr cmd=CTX_FAULTS err=0 ctx=20 ") == 1 && strstr(console, " faults=2 ts=777\n"));
	/* the same count again is no news; more is the same line */
	later(20);
	reset_stat(20, 0);
	T(strstr(show(), " faults=2 no=0\n") && strstr(show(), " ctx=20 stat=0 n=1 "));
	ctx_faults[20] = 5;
	ctx_ts[20] = 800;
	later(20);
	reset_stat(20, 0);
	T(strstr(show(), " faults=5 no=0\n") && strstr(show(), " ctx=20 stat=0 n=2 ") && strstr(show(), " faults=5 ts=800\n"));
	T(count(console, "\n") == 1);
	/* one between the last question and the end; and the number's next context starts from nothing */
	ctx_faults[20] = 6;
	destroy(20, 0);
	T(strstr(show(), " faults=6 no=0\n"));
	ctx_faults[20] = 1;
	reset_stat(20, 0);
	T(strstr(show(), " faults=7 no=0\n"));
	/* somebody else's context: the host refuses, and it is not taken for an old host */
	destroy(5, -EINVAL);
	T(strstr(show(), " no=0\n") && strstr(show(), "hosterr 0 cmd=DRAWCTXT_DESTROY err=-22 ctx=5 "));
	/* no memory: no answer this time, and no harm */
	fail_alloc = 1;
	later(20);
	reset_stat(20, 0);
	fail_alloc = 0;
	/* more contexts than are remembered: looked at all the same */
	for (i = 0; i < 200; i++)
		reset_stat(12 + i % 20, 0);
	/* a phone that does not know the question: said once, not asked again */
	*console = 0;
	faults_ret = -EINTR;
	later(100);
	reset_stat(20, 0);
	T(strstr(show(), " no=0\n") && !*console);
	faults_ret = -95;
	later(100);
	reset_stat(20, 0);
	reset_stat(21, 0);
	i = looks;
	later(100);
	reset_stat(20, 0);
	destroy(20, 0);
	T(looks == i && strstr(show(), " no=-95\n") && count(console, "does not say how often a context faulted (-95)") == 1);
}

/* the faults of one context, seen by several threads: each counted once */
static void *fthread(void *arg)
{
	struct task_struct me = { .pid = 6000 + (int)(long)arg, .comm = "f" };
	int i;

	me.group_leader = &leader;
	current = &me;
	for (i = 0; i < 20000; i++) {
		if (!arg && !(i % 50))
			__atomic_add_fetch(&ctx_faults[25], 1, __ATOMIC_SEQ_CST);
		reset_stat(25, 0);
	}
	current = NULL;
	return NULL;
}

static void *thread(void *arg)
{
	struct task_struct me = { .pid = 5000 + (int)(long)arg, .comm = "t" };
	int i;

	me.group_leader = &me;
	current = &me;
	for (i = 0; i < 20000; i++) {
		submit(12 + i % 3, i % 7 ? -EDEADLK : -EINVAL);
		if (!(i % 100)) {
			struct seq_file *m = calloc(1, sizeof(*m));

			kgslpt_err_show(m);
			free(m);
		}
	}
	current = NULL;
	return NULL;
}

int main(int argc, char **argv)
{
	struct kgslpt_waittimestamp_ctxtid w = { 13, 5, 0 };
	struct kgslpt_device_getproperty none = { .type = 1, .value = 0, .sizebytes = 40 };
	char big[TASK_COMM_LEN];
	pthread_t t[4];
	const char *s, *e;
	long i;

	leader.group_leader = render.group_leader = &leader;
	current = &render;
	if (argc > 1 && !strcmp(argv[1], "--faults")) {	/* a run of its own, so the counts begin at 0 */
		t_faults();
		goto out;
	}
	if (argc > 1) {		/* --threads */
		for (i = 0; i < 4; i++)
			pthread_create(&t[i], NULL, fthread, (void *)i);
		for (i = 0; i < 4; i++)
			pthread_join(t[i], NULL);
		later(20);
		reset_stat(25, 0);
		T(ctx_faults[25] == 400 && strstr(show(), " faults=400 no=0\n"));
		goto out;
	}
	T(!strcmp(show(), "hosterrs kinds=0 again=0\nhostfaults looks=0 faults=0 no=0\n"));

	/* what goes well, and what is only repeated, leaves no line, and the host is asked nothing */
	submit(14, 0);
	submit(14, -EINTR); submit(14, -EAGAIN); submit(14, -ETIMEDOUT); submit(14, -ERESTARTSYS);
	reset_stat(14, 0);
	kgslpt_err_check(77, KGSLPT_IOCTL_GETPROPERTY, &none, kgslpt_err_asked(77, KGSLPT_IOCTL_GETPROPERTY, &none), 0);
	T(!strcmp(show(), "hosterrs kinds=0 again=4\nhostfaults looks=1 faults=0 no=0\n") && !asked && !*console);

	/* a lost context: who, with what, and where the GPU faulted; the next ones are counted */
	submit(12, -EDEADLK);
	submit(12, -EDEADLK);
	submit(12, -EDEADLK);
	s = show();
	T(strstr(s, "hosterr 0 cmd=GPU_COMMAND err=-35 ctx=12 stat=0 n=3 pid=940 comm=RenderThread tgid=805 proc=ndroid.systemui first_ms=22002 last_ms=22004 pf=6 "
		    "pf0=0x4000100000/0x5 pf1=0x4000101000/0x6 pf2=0x4000102000/0x5 pf3=0x4000103000/0x6\n"));
	T(asked == 2 && count(console, "kgslpt: hosterr cmd=GPU_COMMAND err=-35 ctx=12") == 1);

	/* a hang: it is gone, and there is no address */
	kgslpt_err_check(77, KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID, &w, 0, -EDEADLK);
	T(strstr(show(), "hosterr 0 cmd=WAITTIMESTAMP_CTXTID err=-35 ctx=13 stat=0 n=1 ") && strstr(show(), " pf=0\n"));
	/* the driver hears it from GPU_RESET_STAT, a call that went well: a line all the same */
	reset_stat(12, 1);
	T(strstr(show(), "hosterr 0 cmd=GETPROPERTY err=0 ctx=12 stat=1 n=1 ") && strstr(show(), "pf0=0x4000100000/0x5"));
	/* a submission that is refused for itself: no question about the context */
	asked = 0;
	submit(14, -EINVAL);
	T(!asked && strstr(show(), "hosterr 0 cmd=GPU_COMMAND err=-22 ctx=14 stat=0 n=1 ") && strstr(show(), " pf=0\n"));
	/* the host does not know the question, or there is no memory for it: a line without the answer */
	submit(99, -EDEADLK);
	T(strstr(show(), "ctx=99 stat=0 n=1 ") && strstr(show(), " pf=-22\n"));
	fail_alloc = 1;
	submit(98, -EDEADLK);
	fail_alloc = 0;
	T(strstr(show(), "ctx=98 ") && strstr(show(), " pf=-12\n"));

	/* a name cannot make a line or a field */
	memcpy(render.comm, "a\nb c=1 \xff" "zzzzzz", 16);
	render.comm[15] = 0;
	submit(14, -EIO);
	s = show();
	T(strstr(s, "comm=a_b_c_1__zzzzzz ") && count(s, "\n") == 2 + 7);

	/* no more than so many are kept, the newest; a line stays below what vinit reads (400) */
	memset(big, 'W', 15);
	big[15] = 0;
	memcpy(render.comm, big, 16);
	memcpy(leader.comm, big, 16);
	leader.pid = render.pid = INT_MAX;
	for (i = 0; i < 40; i++)
		submit(4000000000u + i, -EIO);
	submit(12, -EDEADLK);
	s = show();
	T(count(s, "\n") == 2 + 16 && strstr(s, "kinds=48 ") && strstr(s, "hosterr 1 cmd=GPU_COMMAND err=-5 ctx=4000000039 "));
	T(strstr(s, "pf3=0x4000103000/0x6\n"));
	for (; *s; s = e + 1) {
		e = strchr(s, '\n');
		T(e - s + strlen("kgslpt: ") < 399);
	}
	T(count(console, "\n") <= 8);

	for (i = 0; i < 4; i++)
		pthread_create(&t[i], NULL, thread, (void *)i);
	for (i = 0; i < 4; i++)
		pthread_join(t[i], NULL);
	T(count(show(), "\n") == 2 + 16);
out:
	printf("err_test: %d checks, %d failed\n", checks, fails);
	return fails ? 1 : 0;
}
