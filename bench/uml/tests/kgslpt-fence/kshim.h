/*
 * kshim.h - as much of the kernel as kgslpt_fence.c, kgslpt_wait.c and kgslpt_mem.c need to run in
 * a Linux process, with threads (check-kgslpt-fence.sh puts it in front of each of them; their own
 * #includes find empty files). What matters to the tests is as in the kernel: a fence calls
 * ->enable_signaling() with its lock held, ->release() comes with the last reference in whatever
 * thread that is, inside a read-side section of RCU, and memory is freed after a grace period.
 */
#ifndef KSHIM_H
#define KSHIM_H
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

typedef uint32_t u32;
typedef int32_t s32;
typedef long long s64;
typedef unsigned long long u64;
typedef u64 ktime_t;

#define ERESTARTSYS 512
#define MAX_ERRNO 4095
#define __init __attribute__((unused))
#define __rcu
#define core_param(name, var, type, perm) struct kshim_dummy_##name { int x; }
#define device_initcall(fn) int shim_##fn(void) { return fn(); }
#define pr_err(...) fprintf(stderr, __VA_ARGS__)
extern int shim_once;		/* how many of these have been said */
#define pr_err_once(...) do { static int s_; if (!__atomic_exchange_n(&s_, 1, __ATOMIC_SEQ_CST)) { \
	__atomic_add_fetch(&shim_once, 1, __ATOMIC_SEQ_CST); printf("  said once: " __VA_ARGS__); } } while (0)
#define cmpxchg64(p, o, n) ({ __typeof__(*(p)) o_ = (o); \
	__atomic_compare_exchange_n(p, &o_, n, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST); o_; })
#define WARN_ON_ONCE(c) ({ int c_ = !!(c); if (c_) shim_warn(__FILE__, __LINE__, #c); c_; })
void shim_warn(const char *file, int line, const char *what);
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#ifndef container_of
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#endif
#define min(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ < b_ ? a_ : b_; })
#define strscpy(d, s) snprintf(d, sizeof(d), "%s", s)
#define div_u64(a, b) ((a) / (b))
#define IS_ERR(p) ((unsigned long)(p) >= (unsigned long)-MAX_ERRNO)
#define PTR_ERR(p) ((long)(p))
#define ERR_PTR(e) ((void *)(long)(e))

/* memory: the tests can make the n-th allocation from now fail */
extern int shim_fail_alloc;
void *shim_alloc(size_t n);
#define kzalloc_obj(x) ((__typeof__(x) *)shim_alloc(sizeof(x)))
#define kfree(p) free(p)

typedef struct { int v; } atomic_t;
typedef struct { long v; } atomic_long_t;
#define atomic_read(p) __atomic_load_n(&(p)->v, __ATOMIC_SEQ_CST)
#define atomic_inc_return(p) __atomic_add_fetch(&(p)->v, 1, __ATOMIC_SEQ_CST)
#define atomic_dec(p) ((void)__atomic_sub_fetch(&(p)->v, 1, __ATOMIC_SEQ_CST))
#define atomic_long_read atomic_read
#define atomic_long_inc(p) ((void)atomic_inc_return(p))
#define atomic_long_inc_return atomic_inc_return

typedef pthread_mutex_t spinlock_t;
#define DEFINE_SPINLOCK(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
#define spin_lock_init(l) pthread_mutex_init(l, NULL)
#define spin_lock(l) pthread_mutex_lock(l)
#define spin_unlock(l) pthread_mutex_unlock(l)
struct mutex { pthread_mutex_t m; };
#define mutex_init(l) pthread_mutex_init(&(l)->m, NULL)
#define mutex_lock(l) pthread_mutex_lock(&(l)->m)
#define mutex_unlock(l) pthread_mutex_unlock(&(l)->m)

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD_INIT(n) { &(n), &(n) }
#define LIST_HEAD(n) struct list_head n = LIST_HEAD_INIT(n)
static inline void INIT_LIST_HEAD(struct list_head *h) { h->next = h->prev = h; }
static inline void list_add(struct list_head *n, struct list_head *h)
{
	n->next = h->next; n->prev = h; h->next->prev = n; h->next = n;
}
static inline void list_add_tail(struct list_head *n, struct list_head *h) { list_add(n, h->prev); }
static inline void list_del(struct list_head *n) { n->prev->next = n->next; n->next->prev = n->prev; }
static inline int list_empty(const struct list_head *h) { return h->next == h; }
static inline void list_splice_init(struct list_head *l, struct list_head *h)
{
	if (list_empty(l))
		return;
	l->prev->next = h->next; h->next->prev = l->prev; h->next = l->next; l->next->prev = h;
	INIT_LIST_HEAD(l);
}
#define list_entry(p, t, m) container_of(p, t, m)
#define list_first_entry_or_null(h, t, m) (list_empty(h) ? NULL : list_entry((h)->next, t, m))
#define list_for_each_entry(p, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m); &p->m != (h); p = list_entry(p->m.next, __typeof__(*p), m))
#define list_for_each_entry_safe(p, n, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m), n = list_entry(p->m.next, __typeof__(*p), m); \
	     &p->m != (h); p = n, n = list_entry(n->m.next, __typeof__(*n), m))

/* RCU: a read-write lock; what is freed is freed by a thread that takes it for writing */
void rcu_read_lock(void);
void rcu_read_unlock(void);
void shim_free_rcu(void *p);
void shim_rcu_barrier(void);
#define rcu_access_pointer(p) __atomic_load_n(&(p), __ATOMIC_RELAXED)

/* dma_fence */
struct dma_fence;
struct dma_fence_ops {
	const char *(*get_driver_name)(struct dma_fence *f);
	const char *(*get_timeline_name)(struct dma_fence *f);
	bool (*enable_signaling)(struct dma_fence *f);
	bool (*signaled)(struct dma_fence *f);
	void (*release)(struct dma_fence *f);
};
struct dma_fence {
	pthread_mutex_t lock;
	pthread_cond_t cond;
	const struct dma_fence_ops *ops;
	int refs, done, enabled, error;
	u64 context, seqno;
	/* a container: the tests' stand-in for dma_fence_array and dma_fence_chain */
	int n;
	struct dma_fence *sub[8];
};
u64 dma_fence_context_alloc(unsigned int n);
void dma_fence_init(struct dma_fence *f, const struct dma_fence_ops *ops, void *lock, u64 ctx, u64 seq);
struct dma_fence *dma_fence_get(struct dma_fence *f);
struct dma_fence *dma_fence_get_rcu(struct dma_fence *f);
void dma_fence_put(struct dma_fence *f);
void dma_fence_free(struct dma_fence *f);
void dma_fence_signal(struct dma_fence *f);
bool dma_fence_check_and_signal(struct dma_fence *f);	/* was it signalled already? */
bool dma_fence_test_signaled_flag(struct dma_fence *f);
bool dma_fence_is_signaled(struct dma_fence *f);
void dma_fence_set_error(struct dma_fence *f, int error);
long dma_fence_wait_timeout(struct dma_fence *f, bool intr, long timeout);
long dma_fence_wait(struct dma_fence *f, bool intr);

struct dma_fence_unwrap { struct dma_fence *chain; int index; };
struct dma_fence *dma_fence_unwrap_first(struct dma_fence *head, struct dma_fence_unwrap *c);
struct dma_fence *dma_fence_unwrap_next(struct dma_fence_unwrap *c);
#define dma_fence_unwrap_for_each(f, c, head) \
	for (f = dma_fence_unwrap_first(head, c); f; f = dma_fence_unwrap_next(c))

/* files and sync files */
struct file { int refs; struct dma_fence *fence; };
struct sync_file { struct file *file; };
struct sync_file *sync_file_create(struct dma_fence *f);
struct dma_fence *sync_file_get_fence(int fd);
void fput(struct file *file);
int get_unused_fd_flags(int flags);
struct sync_merge_data { char name[32]; s32 fd2, fence; u32 flags, pad; };
#define SYNC_IOC_MERGE 0xc0303e03u

/* xarray: a table with a lock of its own, for load as well */
typedef int xa_mark_t;
#define XA_MARK_0 1
#define XA_MARK_1 2
struct xarray { pthread_mutex_t lock; struct xa_ent { unsigned long id; void *p; int mark; } *e; int n, cap; };
#define DEFINE_XARRAY_FLAGS(name, fl) struct xarray name = { .lock = PTHREAD_MUTEX_INITIALIZER }
#define xa_lock_irqsave(x, f) do { (f) = 0; (void)(f); pthread_mutex_lock(&(x)->lock); } while (0)
#define xa_unlock_irqrestore(x, f) pthread_mutex_unlock(&(x)->lock)
void *xa_load(struct xarray *x, unsigned long id);
void *xa_store_irq(struct xarray *x, unsigned long id, void *p, int gfp);
#define xa_err(p) ({ void *p_ = (p); IS_ERR(p_) ? (int)PTR_ERR(p_) : 0; })
#define GFP_KERNEL 0
void __xa_erase(struct xarray *x, unsigned long id);
void __xa_set_mark(struct xarray *x, unsigned long id, int mark);
void __xa_clear_mark(struct xarray *x, unsigned long id, int mark);
void *shim_xa_next(struct xarray *x, unsigned long *id, int mark, bool first);
#define xa_for_each_marked(x, id, p, m) \
	for (id = 0, p = shim_xa_next(x, &id, m, true); p; p = shim_xa_next(x, &id, m, false))

/* time, tasks */
#define HZ 250
#define NSEC_PER_MSEC 1000000ull
#define NSEC_PER_USEC 1000ull
#define MAX_SCHEDULE_TIMEOUT LONG_MAX
#define msecs_to_jiffies(ms) ((long)(((ms) * (unsigned long)HZ + 999) / 1000))
#define ns_to_ktime(x) (x)
#define TASK_INTERRUPTIBLE 1
#define HRTIMER_MODE_REL 0
#define set_current_state(s) ((void)0)
#define cpu_relax() sched_yield()
#define cond_resched() sched_yield()
#define need_resched() 0
u64 ktime_get_ns(void);
int schedule_hrtimeout_range(ktime_t *t, u64 delta, int mode);
struct task { int tgid, pending; struct pid *pid; };
extern __thread struct task *current;
#define signal_pending(t) __atomic_load_n(&(t)->pending, __ATOMIC_SEQ_CST)
struct pid { int refs; };
#define task_tgid(t) ((t)->pid)
static inline struct pid *get_pid(struct pid *p) { __atomic_add_fetch(&p->refs, 1, __ATOMIC_SEQ_CST); return p; }
static inline void put_pid(struct pid *p) { __atomic_sub_fetch(&p->refs, 1, __ATOMIC_SEQ_CST); }

/* work, interrupts */
struct work_struct { int x; };
struct delayed_work { void (*fn)(struct work_struct *); int queued; u64 due; pthread_mutex_t running; };
#define DECLARE_DELAYED_WORK(n, f) struct delayed_work n = { .fn = f, .running = PTHREAD_MUTEX_INITIALIZER }
void schedule_delayed_work(struct delayed_work *w, long delay);
#define mod_delayed_work(wq, w, delay) shim_mod_delayed_work(w, delay)
void shim_mod_delayed_work(struct delayed_work *w, long delay);
typedef int irqreturn_t;
#define IRQ_HANDLED 1
#define UM_IRQ_ALLOC -1
#define IRQ_READ 0
int um_request_irq(int irq, int fd, int type, irqreturn_t (*h)(int, void *), unsigned long fl, const char *name, void *dev);
void um_free_irq(int irq, void *dev);
void sigio_broken(void);
int add_sigio_fd(int fd);
int ignore_sigio_fd(int fd);
/*
 * The way of an interrupt is that of arch/um: the fd is in the kernel's own epoll fd and in the
 * helper's (os-Linux/irq.c, os-Linux/sigio.c), both edge triggered; the helper's thread wakes up
 * and sends a "SIGIO", and only that makes the other thread look into the kernel's epoll fd.
 */
extern int shim_main_ep, shim_sigio_ep, shim_irq_fd;
extern int shim_irq_lose;		/* so many events do not get to the handler */
void shim_irq_start(void);		/* until then a SIGIO stays on its way */

/* the host */
extern unsigned long um_devwin_start, um_devwin_end;
int os_ioctl_generic(int fd, unsigned int cmd, unsigned long arg);
void os_close_file(int fd);

#ifdef SHIM_RBTREE
#include <linux/rbtree.h>
#else
struct rb_root { void *n; };
#endif
#endif
