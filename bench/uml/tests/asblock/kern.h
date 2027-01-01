// The little kernel that asblock_test.c and asfetch_test.c put around the functions cut out of goldfish_pipe_kern.c.
#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

typedef uint64_t u64, __u64;
typedef uint32_t u32;
typedef struct { long v; } atomic64_t;
#define ATOMIC64_INIT(x) { x }
#define atomic64_fetch_add(n, a) __atomic_fetch_add(&(a)->v, n, __ATOMIC_SEQ_CST)
#define atomic64_add(n, a) ((void)atomic64_fetch_add(n, a))
#define atomic64_inc(a) atomic64_add(1, a)
#define atomic64_read(a) __atomic_load_n(&(a)->v, __ATOMIC_SEQ_CST)
#define __user
#define GFP_KERNEL 0
#define SZ_1G (1u << 30)
#define PAGE_ALIGN(x) (((x) + 4095) & ~4095ull)
#define min_t(t, a, b) ((t)(a) < (t)(b) ? (t)(a) : (t)(b))
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define pr_err(...) ((void)0)
#define pr_warn pr_err
#define pr_info pr_err
#define copy_from_user(d, s, n) (memcpy(d, s, n), 0)
#define copy_to_user(d, s, n) (memcpy(d, s, n), 0)
#define kzalloc(n, f) calloc(1, n)
#define kmalloc(n, f) malloc(n)
#define kfree free
#ifndef UM_VMALLOC
#define vmalloc_user(n) calloc(1, n)
#define vfree free
#endif

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD(n) struct list_head n = { &(n), &(n) }
static void list_add(struct list_head *e, struct list_head *h) { e->next = h->next, e->prev = h; h->next->prev = e, h->next = e; }
static void list_del(struct list_head *e) { e->next->prev = e->prev, e->prev->next = e->next; e->next = e->prev = NULL; }
#define list_entry(p, t, m) container_of(p, t, m)
#define list_for_each_entry(p, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m); &p->m != (h); p = list_entry(p->m.next, __typeof__(*p), m))
#define list_for_each_entry_safe(p, n, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m), n = list_entry(p->m.next, __typeof__(*p), m); &p->m != (h); \
	     p = n, n = list_entry(n->m.next, __typeof__(*n), m))
#define DEFINE_SPINLOCK(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
#define spin_lock pthread_mutex_lock
#define spin_unlock pthread_mutex_unlock
struct mutex { pthread_mutex_t m; };
#define mutex_lock(l) pthread_mutex_lock(&(l)->m)
#define mutex_unlock(l) pthread_mutex_unlock(&(l)->m)
struct kref { int n; };
#define kref_init(k) ((k)->n = 1)
#define kref_get(k) __atomic_add_fetch(&(k)->n, 1, __ATOMIC_SEQ_CST)
#define kref_put(k, f) (__atomic_sub_fetch(&(k)->n, 1, __ATOMIC_SEQ_CST) ? 0 : (f(k), 1))
struct inode;
struct file { void *private_data; };

// a workqueue: a thread for each work
struct work_struct { void (*fn)(struct work_struct *); };
#define INIT_WORK(w, f) ((w)->fn = (f))
static int works;	// queued or running
static void *work_run(void *x)
{
	struct work_struct *w = x;

	w->fn(w);
	__atomic_sub_fetch(&works, 1, __ATOMIC_SEQ_CST);
	return NULL;
}
#define system_dfl_wq 0
static inline void queue_work(int wq, struct work_struct *w)
{
	pthread_t t;

	(void)wq;
	__atomic_add_fetch(&works, 1, __ATOMIC_SEQ_CST);
	if (pthread_create(&t, NULL, work_run, w)) abort();
	pthread_detach(t);
}

// what the other messages need; none of them is sent here except a close
#include "goldfish_pipe.h"
#define RX_PIECE 4096u
struct gf_chunk { struct list_head list; u32 len; char data[]; };
struct gf_pipe { struct list_head rxq; u64 wake_ns; bool host_closed; int wq; };
static struct gf_pipe the_pipe;
static pthread_mutex_t pipes_lock = PTHREAD_MUTEX_INITIALIZER;
static int pipes;
static struct gf_chunk *gf_rx_alloc(u32 n) { return calloc(1, sizeof(struct gf_chunk) + n); }
static void gf_rx_free(struct list_head *l) { (void)l; }
static void gfsync_host_inc(u64 t, u32 n) { (void)t, (void)n; }
#define idr_find(i, n) ((void)(i), (n) == 5 ? &the_pipe : NULL)
#define list_splice_tail_init(a, b) ((void)(a), (void)(b))
#define list_add_tail(a, b) list_add(a, (b)->prev)
#define ktime_get_ns() 1
#define wake_up_interruptible(w) ((void)(w))
#define kthread_should_stop() false
static atomic64_t gf_fetches, gf_fetch_bytes, gf_fetch_bad;
static void gf_fetch_work(struct work_struct *work);

static int fails;
#define CHECK(c) ((c) ? (void)0 : (void)(__atomic_add_fetch(&fails, 1, __ATOMIC_SEQ_CST), fprintf(stderr, "FAIL line %d: %s\n", __LINE__, #c)))
/* the host's vsync clock has a test of its own, ../gfvsync */
static inline void gf_vsync_host(const struct gfpipe_vsync *v) { (void)v; }
/* and so have the video decoders, ../gfmedia */
#ifndef GF_MEDIA
struct gf_as_file;
struct goldfish_address_space_ping;
static inline int gf_media_rx(u32 id, u32 len) { (void)id, (void)len; return 0; }
static inline void gf_media_close(struct gf_as_file *f) { (void)f; }
#endif
