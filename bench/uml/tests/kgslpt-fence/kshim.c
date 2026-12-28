/* kshim.c - see kshim.h */
#include "kshim.h"
#include <sys/epoll.h>
#include <sys/eventfd.h>

int shim_fail_alloc, shim_warns, shim_sigio_err, shim_irq_err;
unsigned long um_devwin_start = 1ul << 36, um_devwin_end = 1ul << 37;
static struct task task0 = { .tgid = 1 };
__thread struct task *current = &task0;

void shim_warn(const char *file, int line, const char *what)
{
	fprintf(stderr, "WARN %s:%d %s\n", file, line, what);
	__atomic_add_fetch(&shim_warns, 1, __ATOMIC_SEQ_CST);
}

void *shim_alloc(size_t n)
{
	int v = __atomic_load_n(&shim_fail_alloc, __ATOMIC_SEQ_CST);

	if (v > 0 && !__atomic_sub_fetch(&shim_fail_alloc, 1, __ATOMIC_SEQ_CST))
		return NULL;
	return calloc(1, n);
}

/* ---- RCU ---- */

static pthread_rwlock_t rcu = PTHREAD_RWLOCK_INITIALIZER;	/* prefers readers: they nest */
static pthread_mutex_t rcu_m = PTHREAD_MUTEX_INITIALIZER;
static struct rcu_ent { void *p; struct rcu_ent *next; } *rcu_q;
static int rcu_started;

void rcu_read_lock(void) { pthread_rwlock_rdlock(&rcu); }
void rcu_read_unlock(void) { pthread_rwlock_unlock(&rcu); }

static void rcu_run(void)
{
	struct rcu_ent *q, *n;

	pthread_mutex_lock(&rcu_m);
	q = rcu_q;
	rcu_q = NULL;
	pthread_mutex_unlock(&rcu_m);
	pthread_rwlock_wrlock(&rcu);
	pthread_rwlock_unlock(&rcu);
	for (; q; q = n) {
		n = q->next;
		free(q->p);
		free(q);
	}
}

static void *rcu_thread(void *arg)
{
	for (;;) {
		rcu_run();
		usleep(200);
	}
	return arg;
}

void shim_free_rcu(void *p)
{
	struct rcu_ent *e = malloc(sizeof(*e));
	pthread_t t;

	e->p = p;
	pthread_mutex_lock(&rcu_m);
	e->next = rcu_q;
	rcu_q = e;
	if (!rcu_started) {
		rcu_started = 1;
		pthread_create(&t, NULL, rcu_thread, NULL);
		pthread_detach(t);
	}
	pthread_mutex_unlock(&rcu_m);
}

void shim_rcu_barrier(void) { rcu_run(); rcu_run(); }

/* ---- fences ---- */

u64 dma_fence_context_alloc(unsigned int n)
{
	static u64 c;

	return __atomic_add_fetch(&c, n, __ATOMIC_SEQ_CST);
}

void dma_fence_init(struct dma_fence *f, const struct dma_fence_ops *ops, void *lock, u64 ctx, u64 seq)
{
	(void)lock;
	pthread_mutex_init(&f->lock, NULL);
	pthread_cond_init(&f->cond, NULL);
	f->ops = ops;
	f->refs = 1;
	f->context = ctx;
	f->seqno = seq;
}

struct dma_fence *dma_fence_get(struct dma_fence *f)
{
	if (f && __atomic_fetch_add(&f->refs, 1, __ATOMIC_SEQ_CST) <= 0)
		abort();
	return f;
}

struct dma_fence *dma_fence_get_rcu(struct dma_fence *f)
{
	int v = __atomic_load_n(&f->refs, __ATOMIC_SEQ_CST);

	while (v > 0)
		if (__atomic_compare_exchange_n(&f->refs, &v, v + 1, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
			return f;
	return NULL;
}

void dma_fence_put(struct dma_fence *f)
{
	int i, v;

	if (!f)
		return;
	v = __atomic_sub_fetch(&f->refs, 1, __ATOMIC_SEQ_CST);
	if (v < 0)
		abort();
	if (v)
		return;
	rcu_read_lock();
	for (i = 0; i < f->n; i++)
		dma_fence_put(f->sub[i]);
	if (f->ops->release)
		f->ops->release(f);
	else
		dma_fence_free(f);
	rcu_read_unlock();
}

void dma_fence_free(struct dma_fence *f) { shim_free_rcu(f); }

static void signal_locked(struct dma_fence *f)
{
	__atomic_store_n(&f->done, 1, __ATOMIC_SEQ_CST);
	pthread_cond_broadcast(&f->cond);
}

bool dma_fence_check_and_signal(struct dma_fence *f)
{
	bool was;

	pthread_mutex_lock(&f->lock);
	was = f->done;
	signal_locked(f);
	pthread_mutex_unlock(&f->lock);
	return was;
}

void dma_fence_signal(struct dma_fence *f) { dma_fence_check_and_signal(f); }
/* as in the kernel, it must not have signalled yet */
void dma_fence_set_error(struct dma_fence *f, int error)
{
	WARN_ON_ONCE(dma_fence_test_signaled_flag(f));
	WARN_ON_ONCE(__atomic_exchange_n(&f->error, error, __ATOMIC_SEQ_CST));
}

int shim_once;
bool dma_fence_test_signaled_flag(struct dma_fence *f) { return __atomic_load_n(&f->done, __ATOMIC_SEQ_CST); }

bool dma_fence_is_signaled(struct dma_fence *f)
{
	int i;

	if (__atomic_load_n(&f->done, __ATOMIC_SEQ_CST))
		return true;
	if (f->n) {
		for (i = 0; i < f->n; i++)
			if (!dma_fence_is_signaled(f->sub[i]))
				return false;
		return true;
	}
	if (f->ops->signaled && f->ops->signaled(f)) {
		dma_fence_signal(f);
		return true;
	}
	return false;
}

/* a signal for the task comes in as a flag: look at it every millisecond */
long dma_fence_wait_timeout(struct dma_fence *f, bool intr, long timeout)
{
	u64 end = timeout == MAX_SCHEDULE_TIMEOUT ? ~0ull : ktime_get_ns() + timeout * (1000000000ull / HZ);
	struct timespec ts;
	long ret = 1;

	pthread_mutex_lock(&f->lock);
	if (!f->enabled) {
		f->enabled = 1;
		if (!f->done && f->ops->enable_signaling && !f->ops->enable_signaling(f))
			signal_locked(f);
	}
	while (!f->done) {
		if (intr && signal_pending(current)) {
			ret = -ERESTARTSYS;
			break;
		}
		if (ktime_get_ns() >= end) {
			ret = 0;
			break;
		}
		clock_gettime(CLOCK_REALTIME, &ts);
		ts.tv_nsec += 1000000;
		if (ts.tv_nsec >= 1000000000) {
			ts.tv_nsec -= 1000000000;
			ts.tv_sec++;
		}
		pthread_cond_timedwait(&f->cond, &f->lock, &ts);
	}
	pthread_mutex_unlock(&f->lock);
	return ret;
}

long dma_fence_wait(struct dma_fence *f, bool intr)
{
	long ret = dma_fence_wait_timeout(f, intr, MAX_SCHEDULE_TIMEOUT);

	return ret < 0 ? ret : 0;
}

struct dma_fence *dma_fence_unwrap_first(struct dma_fence *head, struct dma_fence_unwrap *c)
{
	c->chain = dma_fence_get(head);
	c->index = 0;
	return head->n ? head->sub[0] : head;
}

struct dma_fence *dma_fence_unwrap_next(struct dma_fence_unwrap *c)
{
	if (++c->index < c->chain->n)
		return c->chain->sub[c->index];
	dma_fence_put(c->chain);
	c->chain = NULL;
	return NULL;
}

/* ---- xarray ---- */

static int xa_find(struct xarray *x, unsigned long id)
{
	int i;

	for (i = 0; i < x->n; i++)
		if (x->e[i].id == id)
			return i;
	return -1;
}

void *xa_load(struct xarray *x, unsigned long id)
{
	void *p = NULL;
	int i;

	pthread_mutex_lock(&x->lock);
	i = xa_find(x, id);
	if (i >= 0)
		p = x->e[i].p;
	pthread_mutex_unlock(&x->lock);
	return p;
}

void *xa_store_irq(struct xarray *x, unsigned long id, void *p, int gfp)
{
	void *test = shim_alloc(1);

	(void)gfp;
	if (!test)
		return ERR_PTR(-ENOMEM);
	free(test);
	pthread_mutex_lock(&x->lock);
	if (x->n == x->cap) {
		x->cap = x->cap * 2 + 16;
		x->e = realloc(x->e, x->cap * sizeof(*x->e));
	}
	x->e[x->n++] = (struct xa_ent) { id, p, 0 };
	pthread_mutex_unlock(&x->lock);
	return NULL;
}

void __xa_erase(struct xarray *x, unsigned long id)
{
	int i = xa_find(x, id);

	if (i >= 0)
		memmove(&x->e[i], &x->e[i + 1], (--x->n - i) * sizeof(*x->e));
}

void __xa_set_mark(struct xarray *x, unsigned long id, int mark)
{
	int i = xa_find(x, id);

	if (i >= 0)
		x->e[i].mark |= mark;
}

void __xa_clear_mark(struct xarray *x, unsigned long id, int mark)
{
	int i = xa_find(x, id);

	if (i >= 0)
		x->e[i].mark &= ~mark;
}

void *shim_xa_next(struct xarray *x, unsigned long *id, int mark, bool first)
{
	void *p = NULL;
	int i;

	pthread_mutex_lock(&x->lock);
	for (i = 0; i < x->n; i++) {
		if ((x->e[i].mark & mark) && (first || x->e[i].id > *id)) {
			*id = x->e[i].id;
			p = x->e[i].p;
			break;
		}
	}
	pthread_mutex_unlock(&x->lock);
	return p;
}

/* ---- time, work, interrupts ---- */

u64 ktime_get_ns(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000000000ull + ts.tv_nsec;
}

int schedule_hrtimeout_range(ktime_t *t, u64 delta, int mode)
{
	(void)delta;
	(void)mode;
	usleep(*t / 1000);
	return 0;
}

static pthread_mutex_t work_m = PTHREAD_MUTEX_INITIALIZER;	/* queued and due */

static void *work_thread(void *arg)
{
	struct delayed_work *w = arg;
	u64 now, due;

	pthread_mutex_lock(&work_m);
	while ((now = ktime_get_ns()) < (due = w->due)) {
		pthread_mutex_unlock(&work_m);
		usleep(min(due - now, 1000000ull) / 1000 + 1);	/* mod_ can make it earlier: seen in 1 ms */
		pthread_mutex_lock(&work_m);
	}
	w->queued = 0;
	pthread_mutex_unlock(&work_m);
	pthread_mutex_lock(&w->running);	/* never twice at the same time */
	w->fn(NULL);
	pthread_mutex_unlock(&w->running);
	return NULL;
}

static void work_queue(struct delayed_work *w, long delay, bool mod)
{
	pthread_t t;
	int was;

	pthread_mutex_lock(&work_m);
	was = w->queued;
	if (!was || mod)
		w->due = ktime_get_ns() + delay * (1000000000ull / HZ);
	w->queued = 1;
	pthread_mutex_unlock(&work_m);
	if (was)
		return;
	pthread_create(&t, NULL, work_thread, w);
	pthread_detach(t);
}

void schedule_delayed_work(struct delayed_work *w, long delay) { work_queue(w, delay, false); }
void shim_mod_delayed_work(struct delayed_work *w, long delay) { work_queue(w, delay, true); }

static irqreturn_t (*irq_fn)(int, void *);
static void *irq_dev;
int shim_main_ep = -1, shim_sigio_ep = -1, shim_irq_fd = -1, shim_irq_lose;
static int sigio = -1;			/* an eventfd: like the signal, there or not */

static void *helper_thread(void *arg)
{
	struct epoll_event ev[8];
	uint64_t one = 1;

	for (;;)
		if (epoll_wait(shim_sigio_ep, ev, 8, -1) > 0 && write(sigio, &one, 8) != 8)
			abort();
	return arg;
}

static void *irq_thread(void *arg)
{
	struct epoll_event ev[8];
	uint64_t v;

	for (;;) {
		if (read(sigio, &v, 8) != 8)
			abort();
		while (epoll_wait(shim_main_ep, ev, 8, 0) > 0) {
			if (__atomic_load_n(&shim_irq_lose, __ATOMIC_SEQ_CST) > 0)
				__atomic_sub_fetch(&shim_irq_lose, 1, __ATOMIC_SEQ_CST);
			else
				irq_fn(20, irq_dev);
		}
	}
	return arg;
}

void shim_irq_start(void)
{
	pthread_t t;

	sigio = eventfd(0, EFD_CLOEXEC);
	pthread_create(&t, NULL, helper_thread, NULL);
	pthread_detach(t);
	pthread_create(&t, NULL, irq_thread, NULL);
	pthread_detach(t);
}

int um_request_irq(int irq, int fd, int type, irqreturn_t (*h)(int, void *), unsigned long fl,
		   const char *name, void *dev)
{
	struct epoll_event ev = { .events = EPOLLIN | EPOLLPRI | EPOLLERR | EPOLLHUP | EPOLLRDHUP | EPOLLET };

	(void)irq; (void)type; (void)fl; (void)name;
	if (shim_irq_err)
		return shim_irq_err;
	if (shim_main_ep < 0)
		shim_main_ep = epoll_create1(EPOLL_CLOEXEC);
	if (epoll_ctl(shim_main_ep, EPOLL_CTL_ADD, fd, &ev))
		abort();
	irq_fn = h;
	irq_dev = dev;
	shim_irq_fd = fd;
	return 20;
}

void um_free_irq(int irq, void *dev)
{
	(void)irq; (void)dev;
	if (epoll_ctl(shim_main_ep, EPOLL_CTL_DEL, shim_irq_fd, NULL))
		abort();
	shim_irq_fd = -1;
}

/* hostfd_kern.c's */
void hostfd_seen(int host_fd) { }

void sigio_broken(void)
{
	if (shim_sigio_ep < 0)
		shim_sigio_ep = epoll_create1(EPOLL_CLOEXEC);
}

int add_sigio_fd(int fd)
{
	struct epoll_event ev = { .events = EPOLLIN | EPOLLET };

	if (shim_sigio_err)
		return shim_sigio_err;
	return epoll_ctl(shim_sigio_ep, EPOLL_CTL_ADD, fd, &ev) ? -errno : 0;
}

int ignore_sigio_fd(int fd) { return epoll_ctl(shim_sigio_ep, EPOLL_CTL_DEL, fd, NULL) ? -errno : 0; }
