/*
 * fence_test.c - the guest side of the GPU's fences and the wait for a time stamp, against a made-up
 * host driver (see check-kgslpt-fence.sh). kgslpt_fence.c, kgslpt_wait.c and kgslpt_fence_user.c are
 * the real ones, and so is the epoll fd; the host's sync files are eventfds, which are ready for good
 * once written to, as a sync file is.
 *
 * usage: fence_test [stress rounds]      fence_test --no-irq   (epoll fd without its interrupt)
 */
#include "kshim.h"
#include <poll.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/resource.h>
#include "kgslpt_fence.h"
#include "kgslpt_fence_user.h"

extern int shim_warns, shim_sigio_err, shim_irq_err;
int shim_kgslpt_fence_init(void);

static int fails, checks;
#define T(c, ...) do { \
	__atomic_add_fetch(&checks, 1, __ATOMIC_SEQ_CST); \
	if (!(c)) { \
		__atomic_add_fetch(&fails, 1, __ATOMIC_SEQ_CST); \
		printf("  FAIL %s:%d %s: ", __func__, __LINE__, #c); \
		printf(__VA_ARGS__); \
		printf("\n"); \
	} \
} while (0)

/* ---- the host: sync files ---- */

#define HF 60000
static pthread_mutex_t hl = PTHREAD_MUTEX_INITIALIZER;
static int host_open;			/* fds that the kernel side has to close */
static char isopen[HF];
static struct hsync { int fd, a, b; int wait, done; } hs[4096];	/* a, b: a merge of the two */
static int hsn;
static int merge_err, event_err, nmerge, nwait_long, neintr;

/* fd: the kernel side's; the "driver" keeps a duplicate, so it can signal after a close */
static int hsync_new(int *idx)
{
	int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK), k;

	if (fd < 0 || fd >= HF) {
		perror("eventfd");
		exit(2);
	}
	for (k = 0; k < hsn && hs[k].wait; k++)
		;
	if (k == hsn && ++hsn > 4096)
		abort();
	hs[k] = (struct hsync) { .fd = dup(fd), .a = -1, .b = -1, .wait = 1 };
	isopen[fd] = 1;
	host_open++;
	*idx = k;
	return fd;
}

static void hsync_signal_locked(int k)
{
	uint64_t one = 1;
	int i;

	if (!hs[k].wait)
		return;
	if (write(hs[k].fd, &one, 8) != 8)
		abort();
	close(hs[k].fd);
	hs[k].wait = 0;
	for (i = 0; i < hsn; i++) {
		if (!hs[i].wait || (hs[i].a != k && hs[i].b != k))
			continue;
		if (hs[i].a == k)
			hs[i].a = -1;
		if (hs[i].b == k)
			hs[i].b = -1;
		if (hs[i].a < 0 && hs[i].b < 0)
			hsync_signal_locked(i);
	}
}

static void hsync_signal(int k)
{
	pthread_mutex_lock(&hl);
	hsync_signal_locked(k);
	pthread_mutex_unlock(&hl);
}

static int host_new(int *idx)
{
	int fd;

	pthread_mutex_lock(&hl);
	fd = hsync_new(idx);
	pthread_mutex_unlock(&hl);
	return fd;
}

static int fd_done(int fd)
{
	struct pollfd p = { .fd = fd, .events = POLLIN };

	return poll(&p, 1, 0) == 1;
}

/* which entry is this fd? by its inode there is no telling with eventfds: by a tag of the test's */
static int fdidx[HF];

void os_close_file(int fd)
{
	pthread_mutex_lock(&hl);
	if (fd < 0 || fd >= HF || !isopen[fd]) {
		printf("  FAIL close of fd %d that is not open\n", fd);
		__atomic_add_fetch(&fails, 1, __ATOMIC_SEQ_CST);
	} else {
		isopen[fd] = 0;
		host_open--;
		close(fd);
	}
	pthread_mutex_unlock(&hl);
}

static int open_fds(void)
{
	int n;

	pthread_mutex_lock(&hl);
	n = host_open;
	pthread_mutex_unlock(&hl);
	return n;
}

/* ---- the host: kgsl's time stamps ---- */

static struct hctx {
	int used, user_ts, invalid, fault;
	u32 queued, retired;
	struct { int k; u32 ts; int used; } ev[64];
} ctx[8];
#define KFD 7			/* the kgsl fd */
#define after_eq(a, b) ((s32)((a) - (b)) >= 0)

static void ctx_events(struct hctx *c, int all)
{
	int i;

	for (i = 0; i < 64; i++)
		if (c->ev[i].used && (all || after_eq(c->retired, c->ev[i].ts))) {
			c->ev[i].used = 0;
			hsync_signal_locked(c->ev[i].k);
		}
}

static void ctx_new(int id, int user_ts, u32 queued, u32 retired)
{
	pthread_mutex_lock(&hl);
	ctx[id] = (struct hctx) { .used = 1, .user_ts = user_ts, .queued = queued, .retired = retired };
	pthread_mutex_unlock(&hl);
}

static void ctx_retire(int id, u32 ts)
{
	pthread_mutex_lock(&hl);
	ctx[id].retired = ts;
	ctx_events(&ctx[id], 0);
	pthread_mutex_unlock(&hl);
}

static void ctx_kill(int id, int invalid)
{
	pthread_mutex_lock(&hl);
	if (invalid)
		ctx[id].invalid = 1;
	else
		ctx[id].used = 0;
	ctx_events(&ctx[id], 1);
	pthread_mutex_unlock(&hl);
}

static int host_ioctl(unsigned int cmd, void *arg)
{
	struct hctx *c;
	int i, k;

	if (cmd == KGSLPT_IOCTL_READTIMESTAMP_CTXTID) {
		struct kgslpt_readtimestamp_ctxtid *r = arg;

		if (r->context_id >= 8 || !ctx[r->context_id].used || r->type != KGSLPT_TIMESTAMP_RETIRED)
			return -EINVAL;
		r->timestamp = ctx[r->context_id].retired;
		return 0;
	}
	if (cmd == KGSLPT_IOCTL_TIMESTAMP_EVENT) {
		struct kgslpt_timestamp_event *e = arg;

		if (event_err)
			return event_err;
		if (e->type != 2 || e->len != 4 || e->context_id >= 8 || !ctx[e->context_id].used)
			return -EINVAL;
		c = &ctx[e->context_id];
		if (!after_eq(c->queued, e->timestamp))
			return -EINVAL;
		*(int *)(uintptr_t)e->priv = hsync_new(&k);
		if (after_eq(c->retired, e->timestamp) || c->invalid) {
			hsync_signal_locked(k);
			return 0;
		}
		for (i = 0; c->ev[i].used; i++)
			;
		c->ev[i].used = 1;
		c->ev[i].k = k;
		c->ev[i].ts = e->timestamp;
		return 0;
	}
	if (cmd == KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID) {
		struct kgslpt_waittimestamp_ctxtid *w = arg;

		if (w->context_id >= 8 || !ctx[w->context_id].used)
			return -EINVAL;
		c = &ctx[w->context_id];
		if (c->invalid)
			return -EDEADLK;
		if (!c->user_ts && !after_eq(c->queued, w->timestamp))
			return -EINVAL;
		if (after_eq(c->retired, w->timestamp)) {
			i = c->fault;
			c->fault = 0;
			return i ? -EPROTO : 0;
		}
		/* this is where a virtual CPU would be held */
		if (!w->timeout || w->timeout > 4) {
			nwait_long++;
			return -EIO;
		}
		return -ETIMEDOUT;
	}
	return -ENOTTY;
}

int os_ioctl_generic(int fd, unsigned int cmd, unsigned long arg)
{
	int ret, a, b;

	pthread_mutex_lock(&hl);
	if (cmd == SYNC_IOC_MERGE) {
		struct sync_merge_data *d = (void *)arg;

		ret = merge_err;
		if (!ret && (fd < 0 || fd >= HF || d->fd2 < 0 || d->fd2 >= HF || !isopen[fd] || !isopen[d->fd2]))
			ret = -EBADF;
		if (!ret) {
			nmerge++;
			a = fdidx[fd];
			b = fdidx[d->fd2];
			int k, n = hsync_new(&k);

			/* an index may be somebody else's by now if its fence was done: then it is ready */
			hs[k].a = fd_done(fd) ? -1 : a;
			hs[k].b = fd_done(d->fd2) ? -1 : b;
			fdidx[n] = k;
			d->fence = n;
			if (hs[k].a < 0 && hs[k].b < 0)
				hsync_signal_locked(k);
		}
	} else if (fd != KFD) {
		ret = -EBADF;
	} else if (neintr > 0) {
		neintr--;
		ret = -EINTR;
	} else {
		ret = host_ioctl(cmd, (void *)arg);
	}
	pthread_mutex_unlock(&hl);
	return ret;
}

/* epoll_ctl() of kgslpt_fence_user.c goes through here (ld --wrap): the host's limit of watches */
static int ep_err;
int __real_epoll_ctl(int ep, int op, int fd, struct epoll_event *ev);
int __wrap_epoll_ctl(int ep, int op, int fd, struct epoll_event *ev)
{
	int e = __atomic_load_n(&ep_err, __ATOMIC_SEQ_CST);

	if (op == EPOLL_CTL_ADD && e) {
		errno = e;
		return -1;
	}
	return __real_epoll_ctl(ep, op, fd, ev);
}

/* an epoll_wait() without a timeout that says "nothing" although there is something, so many times */
static int false_none;
int __real_epoll_wait(int ep, struct epoll_event *ev, int max, int timeout);
int __wrap_epoll_wait(int ep, struct epoll_event *ev, int max, int timeout)
{
	if (!timeout && ep == shim_irq_fd && __atomic_load_n(&false_none, __ATOMIC_SEQ_CST) > 0) {
		__atomic_sub_fetch(&false_none, 1, __ATOMIC_SEQ_CST);
		return 0;
	}
	return __real_epoll_wait(ep, ev, max, timeout);
}

/* ---- the guest's files ---- */

static struct file *gfd[256];
static int fd_table_full;

struct sync_file *sync_file_create(struct dma_fence *f)
{
	struct { struct sync_file s; struct file f; } *b = shim_alloc(sizeof(*b));

	if (!b)
		return NULL;
	b->s.file = &b->f;
	b->f.refs = 1;
	b->f.fence = dma_fence_get(f);
	return &b->s;
}

void fput(struct file *file)
{
	dma_fence_put(file->fence);
	free((char *)file - sizeof(struct sync_file));
}

int get_unused_fd_flags(int flags)
{
	int i;

	T(flags == O_CLOEXEC, "%#x", flags);
	for (i = 3; i < 256; i++)
		if (!gfd[i] && !fd_table_full)
			return i;
	return -EMFILE;
}

struct dma_fence *sync_file_get_fence(int fd)
{
	return fd >= 0 && fd < 256 && gfd[fd] ? dma_fence_get(gfd[fd]->fence) : NULL;
}

static void guest_close(int fd)
{
	fput(gfd[fd]);
	gfd[fd] = NULL;
}

/* a guest sync file around any fence, which it takes over */
static int guest_file(struct dma_fence *f)
{
	struct sync_file *s = sync_file_create(f);
	int fd = get_unused_fd_flags(O_CLOEXEC);

	dma_fence_put(f);
	gfd[fd] = s->file;
	return fd;
}

/* ---- fences that the host does not know, and containers ---- */

static const char *fname(struct dma_fence *f) { (void)f; return "other"; }
static const struct dma_fence_ops other_ops = { .get_driver_name = fname, .get_timeline_name = fname };

static struct dma_fence *other_new(void)
{
	struct dma_fence *f = calloc(1, sizeof(*f));

	dma_fence_init(f, &other_ops, NULL, dma_fence_context_alloc(1), 1);
	return f;
}

static struct dma_fence *box(int n, struct dma_fence **sub)
{
	struct dma_fence *f = other_new();
	int i;

	for (i = 0; i < n; i++)
		f->sub[f->n++] = dma_fence_get(sub[i]);
	return f;
}

static struct dma_fence *ours_new(int *k)
{
	int fd = host_new(k);

	fdidx[fd] = *k;
	return kgslpt_fence_create(fd);
}

static u64 ms_since(u64 t) { return (ktime_get_ns() - t) / 1000000; }

/* ---- tests ---- */

static void idle(const char *who)
{
	int i;

	for (i = 0; i < 500 && (open_fds() || atomic_read(&kgslpt_fence_stats.live)); i++)
		usleep(1000);
	T(!open_fds() && !atomic_read(&kgslpt_fence_stats.live), "%s: %d host fds, %d fences left", who,
	  open_fds(), atomic_read(&kgslpt_fence_stats.live));
}

struct later { void (*fn)(int, int); int a, b, ms; };
static void *later_thread(void *arg)
{
	struct later *l = arg;

	usleep(l->ms * 1000);
	l->fn(l->a, l->b);
	free(l);
	return NULL;
}
static void later(int ms, void (*fn)(int, int), int a, int b)
{
	struct later *l = malloc(sizeof(*l));
	pthread_t t;

	*l = (struct later) { fn, a, b, ms };
	pthread_create(&t, NULL, later_thread, l);
	pthread_detach(t);
}
static void l_signal(int k, int x) { (void)x; hsync_signal(k); }
static void l_retire(int c, int ts) { ctx_retire(c, ts); }
static void l_kill(int c, int inv) { ctx_kill(c, inv); }
static struct task *sig_task;
static void l_sig(int on, int x) { (void)x; __atomic_store_n(&sig_task->pending, on, __ATOMIC_SEQ_CST); }

/* the order in which the host tells two epoll fds that have the same fd */
static int first_told(int a, int b, int k)
{
	struct epoll_event ev[2] = { { .events = EPOLLIN | EPOLLET, .data.fd = a },
				     { .events = EPOLLIN | EPOLLET, .data.fd = b } };
	int t = epoll_create1(EPOLL_CLOEXEC), n;

	/* one above both has them in the order they came */
	if (epoll_ctl(t, EPOLL_CTL_ADD, a, &ev[0]) || epoll_ctl(t, EPOLL_CTL_ADD, b, &ev[1]))
		abort();
	hsync_signal(k);
	n = epoll_wait(t, ev, 2, 0);
	T(n == 2, "%d", n);
	close(t);
	return ev[0].data.fd;
}

/*
 * The kernel's epoll fd has to have the event before the helper wakes up: the helper's SIGIO is the
 * only one, and whoever it sends to look must find something. Before shim_irq_start().
 */
static void t_order(void)
{
	struct epoll_event ev = { .events = EPOLLIN | EPOLLET };
	struct dma_fence *f;
	int k, in, e1, e2, fd;

	/* what the driver counts on: the one that was added last is told first */
	in = epoll_create1(EPOLL_CLOEXEC);
	e1 = epoll_create1(EPOLL_CLOEXEC);
	e2 = epoll_create1(EPOLL_CLOEXEC);
	fd = host_new(&k);
	if (epoll_ctl(in, EPOLL_CTL_ADD, fd, &ev) || epoll_ctl(e1, EPOLL_CTL_ADD, in, &ev) ||
	    epoll_ctl(e2, EPOLL_CTL_ADD, in, &ev))
		abort();
	T(first_told(e1, e2, k) == e2, "the host tells the first one first");
	close(in);
	close(e1);
	close(e2);
	os_close_file(fd);

	f = ours_new(&k);
	T(dma_fence_wait_timeout(f, true, 0) == 0, "arm");
	T(first_told(shim_main_ep, shim_sigio_ep, k) == shim_main_ep, "the helper wakes up before the event is there");
	shim_irq_start();
	T(dma_fence_wait_timeout(f, true, HZ * 2) > 0, "wait");
	dma_fence_put(f);
	idle("order");
}

static void t_basic(void)
{
	long irqs = atomic_long_read(&kgslpt_fence_stats.irqs);
	struct dma_fence *f;
	int k;
	u64 t;

	/* done before anybody asks: no interrupt needed */
	f = ours_new(&k);
	T(!dma_fence_is_signaled(f), "new");
	hsync_signal(k);
	T(dma_fence_is_signaled(f), "signaled");
	dma_fence_put(f);
	f = ours_new(&k);
	hsync_signal(k);
	T(dma_fence_wait(f, true) == 0, "wait for one that is done");
	dma_fence_put(f);
	T(atomic_long_read(&kgslpt_fence_stats.irqs) == irqs, "%ld", atomic_long_read(&kgslpt_fence_stats.irqs));

	/* by the interrupt */
	f = ours_new(&k);
	later(20, l_signal, k, 0);
	t = ktime_get_ns();
	T(dma_fence_wait(f, true) == 0, "wait");
	T(ms_since(t) >= 15 && ms_since(t) < 2000, "%llu ms", ms_since(t));
	T(atomic_long_read(&kgslpt_fence_stats.irqs) > irqs, "no interrupt");
	dma_fence_put(f);

	/* never done: time out, then away with it, armed as it is; its event comes later, for nobody */
	f = ours_new(&k);
	T(dma_fence_wait_timeout(f, true, 5) == 0, "timeout");
	dma_fence_put(f);
	idle("armed, never signalled");
	hsync_signal(k);
	usleep(5000);
}

/* more than one event batch at once */
static void t_many(void)
{
	struct dma_fence *f[200];
	int k[200], i;

	for (i = 0; i < 200; i++) {
		f[i] = ours_new(&k[i]);
		T(dma_fence_wait_timeout(f[i], true, 0) == 0, "arm");
	}
	for (i = 0; i < 200; i++)
		hsync_signal(k[i]);
	for (i = 0; i < 200; i++)
		T(dma_fence_wait_timeout(f[i], true, HZ * 2) > 0, "fence %d", i);
	for (i = 0; i < 200; i++)
		dma_fence_put(f[i]);
	idle("many");
	/* the peak stays: live= alone does not tell a leak from what is kept for a while */
	T(kgslpt_fence_stats.live_max >= 200 && kgslpt_fence_stats.live_max < 300, "peak %d", kgslpt_fence_stats.live_max);
}

/* a count goes up just after the fence it counts has signalled */
static bool counted(atomic_long_t *c, long want)
{
	int i;

	for (i = 0; i < 1000 && atomic_long_read(c) < want; i++)
		usleep(1000);
	return atomic_long_read(c) == want;
}

/* the interrupt for a fence is lost: found by asking, and only what is done */
static void t_lost(void)
{
	long late = atomic_long_read(&kgslpt_fence_stats.late), sig = atomic_long_read(&kgslpt_fence_stats.signaled);
	struct dma_fence *f, *g, *h;
	int kf, kg, kh, i;
	u64 t;

	for (i = 0; i < 3; i++) {
		f = ours_new(&kf);
		g = ours_new(&kg);
		h = ours_new(&kh);
		T(dma_fence_wait_timeout(g, true, 0) == 0, "arm");
		__atomic_store_n(&shim_irq_lose, 1, __ATOMIC_SEQ_CST);
		later(20, l_signal, kf, 0);
		t = ktime_get_ns();
		T(dma_fence_wait_timeout(f, true, HZ * 3) > 0, "never found");
		T(ms_since(t) < 1500, "%llu ms", ms_since(t));
		T(!__atomic_load_n(&shim_irq_lose, __ATOMIC_SEQ_CST), "the interrupt was not lost");
		T(counted(&kgslpt_fence_stats.late, late + i + 1), "late=%ld", atomic_long_read(&kgslpt_fence_stats.late));
		T(counted(&kgslpt_fence_stats.signaled, sig + 2 * i), "signaled=%ld", atomic_long_read(&kgslpt_fence_stats.signaled));
		T(!dma_fence_test_signaled_flag(g), "g is not done");
		/* the next interrupts come as ever; the event that is still there is for nobody */
		hsync_signal(kg);
		T(dma_fence_wait_timeout(g, true, HZ * 2) > 0, "the next one");
		later(5, l_signal, kh, 0);
		T(dma_fence_wait_timeout(h, true, HZ * 2) > 0, "and the one after");
		dma_fence_put(f);
		dma_fence_put(g);
		dma_fence_put(h);
	}
	idle("lost");
}

/* the interrupt comes, but epoll_wait() says at first that there is nothing */
static void t_false_none(void)
{
	long late = atomic_long_read(&kgslpt_fence_stats.late), sig = atomic_long_read(&kgslpt_fence_stats.signaled);
	struct dma_fence *f;
	int k;

	f = ours_new(&k);
	__atomic_store_n(&false_none, 1, __ATOMIC_SEQ_CST);
	later(20, l_signal, k, 0);
	T(dma_fence_wait_timeout(f, true, HZ * 2) > 0, "wait");
	T(!__atomic_load_n(&false_none, __ATOMIC_SEQ_CST), "not asked");
	T(counted(&kgslpt_fence_stats.signaled, sig + 1), "signaled=%ld", atomic_long_read(&kgslpt_fence_stats.signaled));
	T(atomic_long_read(&kgslpt_fence_stats.late) == late, "not by the interrupt");
	__atomic_store_n(&false_none, 0, __ATOMIC_SEQ_CST);
	dma_fence_put(f);
	idle("false none");
}

/* the host's epoll takes no more: looked at now and then */
static void t_slow(void)
{
	long slow = atomic_long_read(&kgslpt_fence_stats.slow);
	struct dma_fence *f, *g;
	int k, k2;

	__atomic_store_n(&ep_err, ENOSPC, __ATOMIC_SEQ_CST);
	f = ours_new(&k);
	g = ours_new(&k2);
	T(dma_fence_wait_timeout(g, true, 1) == 0, "g is not done");
	later(30, l_signal, k, 0);
	T(dma_fence_wait_timeout(f, true, HZ * 2) > 0, "slow fence");
	T(atomic_long_read(&kgslpt_fence_stats.slow) == slow + 2, "slow=%ld", atomic_long_read(&kgslpt_fence_stats.slow));
	T(dma_fence_wait_timeout(g, true, 1) == 0, "g is still not done");
	__atomic_store_n(&ep_err, 0, __ATOMIC_SEQ_CST);
	dma_fence_put(f);
	dma_fence_put(g);
	idle("slow");
	usleep(30000);		/* the work finds nothing and ends */
	hsync_signal(k2);
}

/* a fence whose host fd has a number of its own, high up, so that nothing else gets it after a close */
static struct dma_fence *high_new(int fd, int *hi)
{
	static int next = 4000;	/* below the limit of main() */
	struct dma_fence *f;

	*hi = fcntl(fd, F_DUPFD_CLOEXEC, next++);
	if (*hi < 0 || *hi >= HF) {
		perror("F_DUPFD_CLOEXEC");
		exit(2);
	}
	pthread_mutex_lock(&hl);
	isopen[fd] = 0;
	isopen[*hi] = 1;	/* until the kernel side closes it: it does not know that it is no good */
	close(fd);
	pthread_mutex_unlock(&hl);
	f = kgslpt_fence_create(*hi);
	T(!IS_ERR(f), "%ld", PTR_ERR(f));
	return f;
}

struct asker { struct dma_fence *bad, *good; int early, late; };
static void *ask(void *arg)
{
	struct asker *a = arg;
	int i;

	for (i = 0; i < 3000; i++) {
		if (dma_fence_is_signaled(a->bad))
			__atomic_add_fetch(&a->early, 1, __ATOMIC_SEQ_CST);
		if (!dma_fence_is_signaled(a->good))
			__atomic_add_fetch(&a->late, 1, __ATOMIC_SEQ_CST);
	}
	return NULL;
}

/* an fd that is no good is "ready" for poll(): neither done, nor a wait for ever */
static void t_broken(void)
{
	atomic_long_t *n = &kgslpt_fence_stats.broken;
	const long had = atomic_long_read(n);
	struct dma_fence *f, *g;
	struct asker a;
	pthread_t t[4];
	int k, kg, hi, p[2], i;
	u64 t0;

	/* closed before anybody asks: several threads find out at once, and it is one broken fence */
	f = high_new(host_new(&k), &hi);
	T(!dma_fence_is_signaled(f) && atomic_long_read(n) == had, "good yet");
	close(hi);
	g = ours_new(&kg);
	hsync_signal(kg);
	a = (struct asker) { .bad = f, .good = g };
	t0 = ktime_get_ns();
	for (i = 0; i < 4; i++)
		pthread_create(&t[i], NULL, ask, &a);
	for (i = 0; i < 4; i++)
		pthread_join(t[i], NULL);
	if (ms_since(t0) < 990)
		T(!a.early, "a closed fd is not a fence that is done: %d", a.early);
	T(!a.late, "and one that is done is no closed fd: %d", a.late);
	T(atomic_long_read(n) == had + 1, "broken=%ld", atomic_long_read(n) - had);
	T(dma_fence_wait_timeout(f, true, HZ * 5) > 0, "for ever");
	T(ms_since(t0) >= 990 && ms_since(t0) < 4000, "%llu ms", ms_since(t0));
	T(f->error == -EIO && !g->error, "%d %d", f->error, g->error);
	dma_fence_put(f);
	dma_fence_put(g);
	hsync_signal(k);

	/* closed while the epoll fd has it: no event comes for that, the regular look finds it */
	f = high_new(host_new(&k), &hi);
	T(dma_fence_wait_timeout(f, true, 1) == 0, "arm");
	close(hi);
	t0 = ktime_get_ns();
	T(dma_fence_wait_timeout(f, true, HZ * 5) > 0, "for ever");
	T(ms_since(t0) >= 990 && ms_since(t0) < 4000, "%llu ms", ms_since(t0));
	T(f->error == -EIO && atomic_long_read(n) == had + 2, "%d, %ld", f->error, atomic_long_read(n) - had);
	dma_fence_put(f);
	hsync_signal(k);

	/* an error that epoll does tell of (here: a pipe without a writer) comes as an event, which is not "done" either */
	if (pipe(p))
		abort();
	pthread_mutex_lock(&hl);
	host_open++;
	isopen[p[0]] = 1;
	pthread_mutex_unlock(&hl);
	f = high_new(p[0], &hi);
	T(dma_fence_wait_timeout(f, true, 1) == 0, "arm");
	close(p[1]);
	t0 = ktime_get_ns();
	T(dma_fence_wait_timeout(f, true, HZ / 2) == 0, "taken for done after %llu ms", ms_since(t0));
	T(dma_fence_wait_timeout(f, true, HZ * 5) > 0, "for ever");
	T(ms_since(t0) >= 990 && ms_since(t0) < 4000, "%llu ms", ms_since(t0));
	T(f->error == -EIO && atomic_long_read(n) == had + 3, "%d, %ld", f->error, atomic_long_read(n) - had);
	dma_fence_put(f);
	T(shim_once == 1, "said %d times", shim_once);
	idle("broken");
}

static void t_reserve(void)
{
	struct hostfd_res res;
	int k, n, err;

	for (n = 1; n <= 3; n++) {
		shim_fail_alloc = n;	/* the fence, its place in the table, the file */
		err = kgslpt_fence_reserve(host_new(&k), &res);
		T(err == -ENOMEM, "allocation %d: %d", n, err);
		shim_fail_alloc = 0;
		idle("reserve, no memory");
		hsync_signal(k);
	}
	fd_table_full = 1;
	err = kgslpt_fence_reserve(host_new(&k), &res);
	T(err == -EMFILE, "%d", err);
	fd_table_full = 0;
	idle("reserve, no fd");
	hsync_signal(k);

	__atomic_store_n(&kgslpt_fence_stats.live.v, 8192, __ATOMIC_SEQ_CST);
	err = kgslpt_fence_reserve(host_new(&k), &res);
	T(err == -ENFILE, "%d", err);
	T(atomic_read(&kgslpt_fence_stats.live) == 8192, "live");
	__atomic_store_n(&kgslpt_fence_stats.live.v, 0, __ATOMIC_SEQ_CST);
	idle("reserve, limit");
	hsync_signal(k);

	err = kgslpt_fence_reserve(host_new(&k), &res);
	T(!err && res.fd >= 3, "%d %d", err, res.fd);
	fput(res.file);		/* hostfd_abort() */
	idle("reserve, abort");
	hsync_signal(k);
}

static void t_get(void)
{
	struct dma_fence *a, *b, *c, *o, *f;
	struct kgslpt_tok tok;
	int ka, kb, kc, hfd, fd, err;
	u64 t;

	hfd = 5;
	T(kgslpt_fence_get(99, &hfd, &tok) == -EINVAL && hfd == -1, "no sync file");

	/* one of ours: its own fd, alive until the put although the guest closes everything */
	a = ours_new(&ka);
	fd = guest_file(dma_fence_get(a));
	T(!kgslpt_fence_get(fd, &hfd, &tok) && hfd >= 0 && tok.merged < 0, "one");
	T(fdidx[hfd] == ka, "whose?");
	guest_close(fd);
	dma_fence_put(a);
	T(open_fds() == 1 && isopen[hfd], "closed under the host call");
	kgslpt_fence_put(&tok);
	idle("one");
	hsync_signal(ka);

	/* one that is done */
	a = ours_new(&ka);
	hsync_signal(ka);
	fd = guest_file(a);
	T(!kgslpt_fence_get(fd, &hfd, &tok) && hfd == -1, "done");
	guest_close(fd);

	/* three of ours, of which one is done, and one that is not the host's */
	a = ours_new(&ka);
	b = ours_new(&kb);
	c = ours_new(&kc);
	o = other_new();
	struct dma_fence *l[] = { a, o, b, c };
	f = box(4, l);
	fd = guest_file(f);
	sig_task = current;
	later(10, l_sig, 1, 0);
	err = kgslpt_fence_get(fd, &hfd, &tok);
	T(err == -ERESTARTSYS && hfd == -1, "a signal: %d", err);
	current->pending = 0;
	T(f->refs == 1 && o->refs == 2 && a->refs == 2, "references: %d %d %d", f->refs, o->refs, a->refs);
	T(open_fds() == 3, "%d", open_fds());
	hsync_signal(kb);
	dma_fence_signal(o);
	nmerge = 0;
	T(!kgslpt_fence_get(fd, &hfd, &tok) && hfd >= 0 && tok.merged == hfd, "merged");
	T(nmerge == 1 && open_fds() == 4, "%d merges, %d fds", nmerge, open_fds());
	T(!fd_done(hfd), "not yet");
	hsync_signal(ka);
	T(!fd_done(hfd), "not yet, the other one");
	hsync_signal(kc);
	T(fd_done(hfd), "now");
	kgslpt_fence_put(&tok);
	T(open_fds() == 3, "%d", open_fds());
	guest_close(fd);
	dma_fence_put(a);
	dma_fence_put(b);
	dma_fence_put(c);
	dma_fence_put(o);
	idle("box");

	/* three to merge: the first merge is closed */
	a = ours_new(&ka);
	b = ours_new(&kb);
	c = ours_new(&kc);
	struct dma_fence *l3[] = { a, b, c };
	fd = guest_file(box(3, l3));
	nmerge = 0;
	T(!kgslpt_fence_get(fd, &hfd, &tok) && nmerge == 2 && open_fds() == 4, "%d merges, %d fds", nmerge, open_fds());
	kgslpt_fence_put(&tok);
	/* the host merges nothing: the first is the host's, the others are waited for here */
	merge_err = -EMFILE;
	later(20, l_signal, kb, 0);
	later(40, l_signal, kc, 0);
	t = ktime_get_ns();
	T(!kgslpt_fence_get(fd, &hfd, &tok) && fdidx[hfd] == ka && tok.merged < 0, "without a merge");
	T(ms_since(t) >= 35, "%llu ms", ms_since(t));
	kgslpt_fence_put(&tok);
	/* ... and that wait can be interrupted as well */
	guest_close(fd);
	dma_fence_put(b);
	b = ours_new(&kb);
	struct dma_fence *l2[] = { a, b };
	fd = guest_file(box(2, l2));
	current->pending = 1;
	T(kgslpt_fence_get(fd, &hfd, &tok) == -ERESTARTSYS && hfd == -1, "a signal");
	current->pending = 0;
	merge_err = 0;
	guest_close(fd);
	hsync_signal(ka);
	hsync_signal(kb);
	dma_fence_put(a);
	dma_fence_put(b);
	dma_fence_put(c);
	idle("three");

	/* for the renderer: what is not the host's is not waited for here, unless it is done */
	hfd = 5;
	T(kgslpt_fence_get_ours(99, &hfd, &tok) == -EINVAL, "no sync file");
	a = ours_new(&ka);
	o = other_new();
	struct dma_fence *l4[] = { a, o };
	fd = guest_file(box(2, l4));
	t = ktime_get_ns();
	T(kgslpt_fence_get_ours(fd, &hfd, &tok) == -EOPNOTSUPP && ms_since(t) < 20, "somebody else's");
	dma_fence_signal(o);
	T(!kgslpt_fence_get_ours(fd, &hfd, &tok) && fdidx[hfd] == ka && tok.merged < 0, "his is done");
	T(!fd_done(hfd), "not yet");
	hsync_signal(ka);
	T(fd_done(hfd), "now");
	kgslpt_fence_put(&tok);
	T(!kgslpt_fence_get_ours(fd, &hfd, &tok) && hfd == -1, "all done");
	guest_close(fd);
	dma_fence_put(a);
	dma_fence_put(o);
	idle("ours only");
}

static long wt(int c, u32 ts, u32 ms)
{
	struct kgslpt_waittimestamp_ctxtid w = { c, ts, ms };
	long ret = kgslpt_wait(KFD, &w);

	T(w.context_id == (u32)c && w.timestamp == ts && w.timeout == ms, "the caller's struct changed");
	return ret;
}

static void t_wait(void)
{
	struct kgslpt_wait_stats *s = &kgslpt_wait_stats;
	long n, r;
	u64 t;

	/* there is nothing to wait for */
	ctx_new(1, 0, 10, 10);
	n = atomic_long_read(&s->done);
	T(wt(1, 5, 1000) == 0 && wt(1, 10, 0) == 0 && wt(1, 10, 0xffffffff) == 0, "retired");
	T(atomic_long_read(&s->done) == n + 3, "done");
	/* never submitted: the host refuses at once, and does not wait */
	t = ktime_get_ns();
	T(wt(1, 11, 5000) == -EINVAL && wt(1, 11, 0) == -EINVAL, "unqueued");
	T(ms_since(t) < 1000, "%llu ms", ms_since(t));
	T(wt(3, 1, 100) == -EINVAL, "no such context");
	/* a fault since the last time: once */
	ctx[1].fault = 1;
	T(wt(1, 10, 100) == -EPROTO && wt(1, 10, 100) == 0, "fault");

	/* time out, with a fence */
	ctx_new(1, 0, 20, 10);
	n = atomic_long_read(&s->timeouts);
	t = ktime_get_ns();
	T(wt(1, 20, 50) == -ETIMEDOUT, "timeout");
	T(ms_since(t) >= 49 && ms_since(t) < 1000, "%llu ms", ms_since(t));
	T(wt(1, 20, 1) == -ETIMEDOUT && atomic_long_read(&s->timeouts) == n + 2, "1 ms");
	idle("timeouts");

	/* it comes: asleep on the fence, limited, and for ever in both spellings */
	n = atomic_long_read(&s->slept);
	later(30, l_retire, 1, 15);
	T(wt(1, 15, 2000) == 0, "slept");
	later(30, l_retire, 1, 16);
	T(wt(1, 16, 0) == 0, "0 is for ever");
	later(30, l_retire, 1, 17);
	T(wt(1, 17, 0xffffffff) == 0, "so is -1");
	T(atomic_long_read(&s->slept) == n + 3, "%ld", atomic_long_read(&s->slept) - n);

	/* a signal; a signal that is there already and nothing left to wait for */
	sig_task = current;
	later(20, l_sig, 1, 0);
	T(wt(1, 18, 0) == -ERESTARTSYS, "signal");
	T(wt(1, 17, 0) == 0, "done goes before the signal");
	current->pending = 0;
	/* ticks: EINTR from the host that is nobody's signal */
	neintr = 5;
	T(wt(1, 17, 100) == 0 && !neintr, "ticks");

	/* the context goes while somebody waits */
	later(30, l_kill, 1, 1);
	T(wt(1, 20, 0) == -EDEADLK, "invalidated");
	ctx_new(1, 0, 20, 10);
	later(30, l_kill, 1, 0);
	r = wt(1, 20, 5000);
	T(r == -EINVAL, "destroyed: %ld", r);

	/* no fence to be had */
	ctx_new(1, 0, 20, 10);
	event_err = -EMFILE;
	n = atomic_long_read(&s->polled);
	later(30, l_retire, 1, 20);
	T(wt(1, 20, 2000) == 0 && atomic_long_read(&s->polled) == n + 1, "polled");
	T(wt(1, 20, 2000) == 0, "retired");
	ctx_new(1, 0, 20, 10);
	T(wt(1, 20, 20) == -ETIMEDOUT, "polled, timeout");
	later(20, l_kill, 1, 1);
	t = ktime_get_ns();
	T(wt(1, 20, 0) == -EDEADLK && ms_since(t) < 2000, "polled, invalidated: %llu ms", ms_since(t));
	event_err = 0;
	ctx_new(1, 0, 20, 10);
	__atomic_store_n(&kgslpt_fence_stats.live.v, 8192, __ATOMIC_SEQ_CST);
	T(wt(1, 20, 20) == -ETIMEDOUT, "at the limit of fences");
	__atomic_store_n(&kgslpt_fence_stats.live.v, 0, __ATOMIC_SEQ_CST);

	/* time stamps of the context's owner: a future one is waited for */
	ctx_new(2, 1, 10, 10);
	T(wt(2, 12, 30) == -ETIMEDOUT, "future");
	later(30, l_retire, 2, 12);
	T(wt(2, 12, 0) == 0, "future comes");

	/* they go round */
	ctx_new(2, 0, 3, 0xfffffff0u);
	T(wt(2, 0xffffffe0u, 0) == 0, "before the turn");
	T(wt(2, 2, 10) == -ETIMEDOUT, "behind it");
	ctx_retire(2, 2);
	T(wt(2, 0xfffffff0u, 0) == 0 && wt(2, 2, 0) == 0, "past it");

	shim_fail_alloc = 1;
	T(wt(2, 2, 0) == -ENOMEM, "memory");
	shim_fail_alloc = 0;
	ctx_kill(1, 0);
	ctx_kill(2, 0);
	idle("waits");
	/* never was the host left waiting with a virtual CPU */
	T(!nwait_long, "%d long waits in the host", nwait_long);
}

/* ---- everything at once ---- */

static struct slot { pthread_mutex_t m; struct dma_fence *f; int k; } slots[32];
static int stop;

static void *s_signaler(void *arg)
{
	unsigned int r = (unsigned int)(uintptr_t)arg;

	while (!__atomic_load_n(&stop, __ATOMIC_SEQ_CST)) {
		struct slot *s = &slots[rand_r(&r) % 32];
		int k;

		pthread_mutex_lock(&s->m);
		k = s->k;
		s->k = -1;
		if (k >= 0)
			hsync_signal(k);	/* the fence may be waited for, or going away */
		pthread_mutex_unlock(&s->m);
		if (!(rand_r(&r) % 8))
			usleep(rand_r(&r) % 200);
	}
	return NULL;
}

static void *s_user(void *arg)
{
	struct task me = { .tgid = 1 };
	unsigned int r = (unsigned int)(uintptr_t)arg * 7919;
	int rounds = 0;

	current = &me;
	while (!__atomic_load_n(&stop, __ATOMIC_SEQ_CST)) {
		struct slot *s = &slots[rand_r(&r) % 32];
		struct dma_fence *f = NULL, *old = NULL;

		pthread_mutex_lock(&s->m);
		if (rand_r(&r) % 3) {
			f = dma_fence_get(s->f);
		} else {
			old = s->f;
			if (s->k >= 0)
				hsync_signal(s->k);	/* right before the release */
			s->f = ours_new(&s->k);
		}
		pthread_mutex_unlock(&s->m);
		dma_fence_put(old);
		if (!f)
			continue;
		switch (rand_r(&r) % 3) {
		case 0:
			dma_fence_wait_timeout(f, true, rand_r(&r) % 3);
			break;
		case 1:
			dma_fence_is_signaled(f);
			break;
		case 2: {
			struct dma_fence *l[] = { f }, *b = box(1, l);

			dma_fence_wait_timeout(f, true, 0);
			dma_fence_put(b);
			break;
		}
		}
		dma_fence_put(f);
		rounds++;
	}
	return (void *)(uintptr_t)rounds;
}

static void t_stress(int ms)
{
	long late = atomic_long_read(&kgslpt_fence_stats.late), n = 0;
	pthread_t t[8];
	void *r;
	int i;

	for (i = 0; i < 32; i++) {
		pthread_mutex_init(&slots[i].m, NULL);
		slots[i].f = ours_new(&slots[i].k);
	}
	for (i = 0; i < 8; i++)
		pthread_create(&t[i], NULL, i < 2 ? s_signaler : s_user, (void *)(uintptr_t)(i + 1));
	usleep(ms * 1000);
	__atomic_store_n(&stop, 1, __ATOMIC_SEQ_CST);
	for (i = 0; i < 8; i++) {
		pthread_join(t[i], &r);
		n += (uintptr_t)r;
	}
	for (i = 0; i < 32; i++) {
		if (slots[i].k >= 0)
			hsync_signal(slots[i].k);
		T(dma_fence_wait_timeout(slots[i].f, true, HZ * 5) > 0, "slot %d never came", i);
		dma_fence_put(slots[i].f);
	}
	idle("stress");
	T(n > 100, "%ld", n);
	printf("  stress: %ld uses, %ld fences, %ld interrupts, %ld signalled by them, %ld late in here\n", n,
	       atomic_long_read(&kgslpt_fence_stats.made), atomic_long_read(&kgslpt_fence_stats.irqs),
	       atomic_long_read(&kgslpt_fence_stats.signaled), atomic_long_read(&kgslpt_fence_stats.late) - late);
}

int main(int argc, char **argv)
{
	struct rlimit rl = { 4096, 4096 };

	setvbuf(stdout, NULL, _IOLBF, 0);
	setrlimit(RLIMIT_NOFILE, &rl);
	if (argc > 1 && !strcmp(argv[1], "--no-irq")) {
		struct dma_fence *f;
		int k, i;

		/* either step may fail: the fences are polled then, and everything works */
		for (i = 0; i < 2; i++) {
			shim_irq_err = i ? 0 : -ENOSPC;
			shim_sigio_err = i ? -EIO : 0;
			host_open++;	/* the epoll fd, which is closed again; its number is the next one */
			int fd = dup(0);
			close(fd);
			isopen[fd] = 1;
			T(shim_kgslpt_fence_init() == 0 && open_fds() == 0, "init");
			f = ours_new(&k);
			later(20, l_signal, k, 0);
			T(dma_fence_wait_timeout(f, true, HZ * 2) > 0, "polled");
			dma_fence_put(f);
			idle("no irq");
		}
		T(atomic_long_read(&kgslpt_fence_stats.slow) == 2, "slow");
	} else {
		um_devwin_end = 0;
		T(shim_kgslpt_fence_init() == 0, "without kgslpt=1");
		um_devwin_end = 1ul << 37;
		T(shim_kgslpt_fence_init() == 0, "init");
		t_order();
		t_basic();
		t_many();
		t_lost();
		t_false_none();
		t_slow();
		t_broken();
		t_reserve();
		t_get();
		t_wait();
		t_stress(argc > 1 ? atoi(argv[1]) : 1000);
	}
	shim_rcu_barrier();
	T(!shim_warns, "%d warnings", shim_warns);
	printf("fence_test%s: %d checks, %d failed\n", argc > 1 && argv[1][0] == '-' ? argv[1] : "", checks, fails);
	return fails ? 1 : 0;
}
