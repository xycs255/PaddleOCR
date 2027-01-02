/* shim.h - what the pieces of arch/um/{kernel,os-Linux}/cohost.c in cut.inc need around them (stackpool_test.c) */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <time.h>
#include <unistd.h>

#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define NR_PAGE_ORDERS 11
#define HZ 250
#define SPEED 8				/* the kernel's clock here is that much faster than the real one */
#define COHOST_ENTRY_ORDER 4		/* arch/um/include/asm/cohost.h */
#define BORROW_STACK_ORDER 2

#define __init
#define __noinline__ noinline
#define __must_check
#define likely(x) (x)
#define unlikely(x) (x)
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELAXED)
#define data_race(x) (x)
#define min(a, b) ({ __typeof__((a) + (b)) x_ = (a), y_ = (b); x_ < y_ ? x_ : y_; })
#define max(a, b) ({ __typeof__((a) + (b)) x_ = (a), y_ = (b); x_ > y_ ? x_ : y_; })
#define min_t(t, a, b) ({ t x_ = (a), y_ = (b); x_ < y_ ? x_ : y_; })
#define clamp(v, lo, hi) max(min(v, hi), lo)
#define core_param(name, var, type, perm)
#define late_initcall_sync(f)
#define scnprintf snprintf

void test_fail(const char *fmt, ...) __attribute__((format(printf, 1, 2), noreturn));
void test_log(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
#define panic(...) test_fail(__VA_ARGS__)
#define pr_info(...) test_log(__VA_ARGS__)
#define pr_warn(...) test_log(__VA_ARGS__)
#define pr_err(...) test_log(__VA_ARGS__)
#define pr_err_ratelimited(...) test_log(__VA_ARGS__)
#define DEFINE_RATELIMIT_STATE(n, i, b) int n
static int ratelimit_on;		/* 1: every report is one too many */
#define __ratelimit(rs) ((void)(rs), !ratelimit_on)

typedef struct { int v; } atomic_t;
typedef struct { long v; } atomic_long_t;
#define atomic_inc(a) ((void)__atomic_add_fetch(&(a)->v, 1, __ATOMIC_SEQ_CST))
#define atomic_dec(a) ((void)__atomic_sub_fetch(&(a)->v, 1, __ATOMIC_SEQ_CST))
#define atomic_inc_return(a) __atomic_add_fetch(&(a)->v, 1, __ATOMIC_SEQ_CST)
#define atomic_read(a) __atomic_load_n(&(a)->v, __ATOMIC_SEQ_CST)
#define atomic_long_read atomic_read
#define atomic_long_inc atomic_inc
#define atomic_long_add(n, a) ((void)__atomic_add_fetch(&(a)->v, n, __ATOMIC_SEQ_CST))
#define atomic_long_sub(n, a) ((void)__atomic_sub_fetch(&(a)->v, n, __ATOMIC_SEQ_CST))

/* locks: nothing may sleep under one */
typedef pthread_mutex_t spinlock_t;
#define __SPIN_LOCK_UNLOCKED(x) PTHREAD_MUTEX_INITIALIZER
static __thread int locks_held;
static inline void spin_lock(spinlock_t *l) { pthread_mutex_lock(l); locks_held++; }
static inline void spin_unlock(spinlock_t *l) { locks_held--; pthread_mutex_unlock(l); }
static inline void might_sleep(void) { if (locks_held) test_fail("something that sleeps under a spinlock"); }
static inline void cond_resched(void) { might_sleep(); }

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD_INIT(n) { &(n), &(n) }
static inline void list_ins(struct list_head *e, struct list_head *p, struct list_head *n) { n->prev = e; e->next = n; e->prev = p; p->next = e; }
static inline void list_add(struct list_head *e, struct list_head *h) { list_ins(e, h, h->next); }
static inline void list_add_tail(struct list_head *e, struct list_head *h) { list_ins(e, h->prev, h); }
static inline void list_del(struct list_head *e) { e->prev->next = e->next; e->next->prev = e->prev; }
#define list_first_entry(h, t, m) ((t *)((char *)(h)->next - offsetof(t, m)))

/* the page allocator, stackpool_test.c */
typedef unsigned int gfp_t;
#define __GFP_DIRECT_RECLAIM 32u
#define __GFP_KSWAPD_RECLAIM 64u
#define __GFP_NOMEMALLOC 128u
#define GFP_KERNEL (1u | __GFP_DIRECT_RECLAIM | __GFP_KSWAPD_RECLAIM)
#define gfpflags_allow_blocking(gfp) (!!((gfp) & __GFP_DIRECT_RECLAIM))
#define __GFP_ZERO 2u
#define __GFP_NOWARN 4u
#define __GFP_NORETRY 8u
#define __GFP_RETRY_MAYFAIL 16u
struct page { struct list_head lru; unsigned long private; };
#define page_private(p) ((p)->private)
#define set_page_private(p, v) ((p)->private = (v))
struct page *alloc_pages(gfp_t gfp, unsigned int order);
void __free_pages(struct page *page, unsigned int order);
void *page_address(struct page *page);
struct page *virt_to_page(void *addr);
void drain_all_pages(void *zone);
unsigned long totalram_pages(void);
static inline int get_order(unsigned long size) { int o = 0; while ((PAGE_SIZE << o) < size) o++; return o; }
#define kzalloc(n, gfp) calloc(1, n)
#define kfree free
struct zone { struct { unsigned long nr_free; } free_area[NR_PAGE_ORDERS]; };
static struct zone the_zone;
#define for_each_populated_zone(z) for (z = &the_zone; z; z = NULL)
#define NR_FREE_PAGES 0
#define NR_FILE_PAGES 0
#define global_zone_page_state(x) 1234UL
#define global_node_page_state(x) 5678UL
static int nr_threads = 42;

/* time and work */
unsigned long now_jiffies(void);
#define jiffies now_jiffies()
#define jiffies_to_msecs(j) ((unsigned int)((j) * 1000 / HZ))
#define time_before(a, b) ((long)((a) - (b)) < 0)
#define msecs_to_jiffies(ms) ((unsigned long)(ms) * HZ / 1000)
long schedule_timeout_killable(long t);
struct work_struct { int x; };
struct delayed_work { void (*fn)(struct work_struct *); struct work_struct work; };
#define DECLARE_DELAYED_WORK(n, f) struct delayed_work n = { .fn = f }
#define system_dfl_wq NULL
bool queue_delayed_work(void *wq, struct delayed_work *w, unsigned long delay);
bool mod_delayed_work(void *wq, struct delayed_work *w, unsigned long delay);

/* tasks */
struct os_cohost_home { int pid; int x; };
struct cohost_child;
struct signal_struct { int oom_score_adj; };
struct task_struct {
	struct signal_struct *signal;
	char comm[16];
	int pid, killed;
	void *mm;
	struct { struct os_cohost_home *cohost_home; struct cohost_child *cohost_child; } thread;
};
extern __thread struct task_struct *current;
#define um_launch_add(mm, i, n) ((void) (mm))	/* what the start of an app costs: not here */
#define task_pid_nr(t) ((t)->pid)
#define task_tgid_nr(t) ((t)->pid)
#define fatal_signal_pending(t) READ_ONCE((t)->killed)
struct llist_node { struct llist_node *next; };
static atomic_t cohost_stat_threads;
static atomic_long_t cohost_stat_held;

/* the host's side */
struct uml_pt_regs;
struct os_cohost_host_usage { long all, here, nproc; };
void os_cohost_host_usage(struct os_cohost_host_usage *u);
unsigned long os_cohost_thread_tls_size(void);
int os_cohost_spawner_tid(void);
unsigned long os_cohost_entry_room(void);
long os_cohost_entry_used(void *base);
int os_cohost_thread_create(struct os_cohost_home *home, void *entry, void *tls, unsigned long tls_size, int clear, int *ctid);
int os_cohost_entry_alive(void *base);
/* kernel/stackwin.c, which has a test of its own (../stackwin): here it has as many slots as the test says, none at first */
#define UM_STACKWIN_TLS (32UL << 10)
bool um_stackwin_on(void);
int um_stackwin_get(void);
void um_stackwin_put(int slot);
void *um_stackwin_tls(int slot);
void *um_stackwin_entry(int slot);
long um_stackwin_used(int slot);
static unsigned long fake_tp;		/* TPIDR_EL0 for bionic_measure() */
