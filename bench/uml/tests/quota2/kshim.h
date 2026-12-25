// Just enough of the kernel around net/netfilter/xt_quota2.c and xt_IDLETIMER.c to run them in user space.
#pragma once
#include <errno.h>
#include <limits.h>
#include <net/if.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <linux/netlink.h>
#include <linux/types.h>

typedef uint8_t u8;
typedef uint16_t u16;
typedef uint32_t u32;
typedef uint64_t u64;
#undef aligned_u64
#define aligned_u64 __aligned_u64
#define __user
#define __init __attribute__((unused))
#define __exit __attribute__((unused))
#define __read_mostly
#define __always_unused __attribute__((unused))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define min(a, b) ((a) < (b) ? (a) : (b))
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define IS_ERR_OR_NULL(p) (!(p))

// Every failure is counted, the test goes on
extern atomic_int bad, checks;
#define EQ(a, b) do { long long x_ = (a), y_ = (b); atomic_fetch_add(&checks, 1); \
	if (x_ != y_) { atomic_fetch_add(&bad, 1); printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define BUG_ON(c) do { if (c) { printf("BUG %s:%d: %s\n", __FILE__, __LINE__, #c); abort(); } } while (0)

#define pr_debug(...) do { } while (0)
#define pr_err_ratelimited pr_debug
#define pr_err pr_debug

// module.h
#define THIS_MODULE NULL
#define MODULE_LICENSE(x)
#define MODULE_AUTHOR(x)
#define MODULE_DESCRIPTION(x)
#define MODULE_ALIAS(x)
#define MODULE_PARM_DESC(n, x)
#define module_param_named(n, v, t, p)
#define module_init(f) int test_init(void) { return f(); }
#define module_exit(f) void test_exit(void) { f(); }
int test_init(void);
void test_exit(void);

// memory: fail_alloc = n makes the n-th allocation from now fail; live counts what was not freed
#define GFP_KERNEL 1
#define GFP_ATOMIC 2
#define GFP_KERNEL_ACCOUNT 3
extern atomic_int live, fail_alloc;
extern _Thread_local int atomic_depth;	// > 0: a spinlock is held
static inline bool alloc_fails(void)
{
	return atomic_load(&fail_alloc) > 0 && atomic_fetch_sub(&fail_alloc, 1) == 1;
}
static inline void *kmalloc(size_t n, int gfp)
{
	void *p;

	BUG_ON(gfp != GFP_ATOMIC && atomic_depth);
	if (alloc_fails())
		return NULL;
	p = malloc(n);
	memset(p, 0xa5, n);
	atomic_fetch_add(&live, 1);
	return p;
}
static inline void *kzalloc(size_t n, int gfp)
{
	void *p = kmalloc(n, gfp);

	return p ? memset(p, 0, n) : NULL;
}
#define kmalloc_obj(x) kmalloc(sizeof(x), GFP_KERNEL)
#define kzalloc_obj(x) kzalloc(sizeof(x), GFP_KERNEL)
static inline void kfree(const void *p)
{
	if (p)
		atomic_fetch_sub(&live, 1);
	free((void *)p);
}
static inline char *kstrdup(const char *s, int gfp)
{
	char *p = kmalloc(strlen(s) + 1, gfp);

	return p ? strcpy(p, s) : NULL;
}

// locks
typedef struct { pthread_mutex_t m; } spinlock_t;
#define DEFINE_SPINLOCK(n) spinlock_t n = { PTHREAD_MUTEX_INITIALIZER }
#define spin_lock_init(l) pthread_mutex_init(&(l)->m, NULL)
static inline void spin_lock_bh(spinlock_t *l) { BUG_ON(pthread_mutex_lock(&l->m)); atomic_depth++; }
static inline void spin_unlock_bh(spinlock_t *l) { atomic_depth--; BUG_ON(pthread_mutex_unlock(&l->m)); }
#define DEFINE_MUTEX(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
static inline void mutex_lock(pthread_mutex_t *m) { BUG_ON(atomic_depth); BUG_ON(pthread_mutex_lock(m)); }
static inline void mutex_unlock(pthread_mutex_t *m) { BUG_ON(pthread_mutex_unlock(m)); }

// list.h
struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD(n) struct list_head n = { &(n), &(n) }
static inline void INIT_LIST_HEAD(struct list_head *l) { l->next = l->prev = l; }
static inline void list_add_tail(struct list_head *n, struct list_head *h)
{
	n->prev = h->prev; n->next = h; h->prev->next = n; h->prev = n;
}
static inline void list_add(struct list_head *n, struct list_head *h) { list_add_tail(n, h->next); }
static inline void list_del(struct list_head *n)
{
	n->prev->next = n->next; n->next->prev = n->prev; n->next = n->prev = NULL;
}
#define list_for_each_entry(e, h, m) \
	for (e = container_of((h)->next, __typeof__(*e), m); &e->m != (h); e = container_of(e->m.next, __typeof__(*e), m))

// strings
static inline ssize_t strscpy(char *d, const char *s, size_t n)
{
	for (size_t i = 0; i < n; i++)
		if (!(d[i] = s[i]))
			return i;
	d[n - 1] = 0;
	return -E2BIG;
}
#define simple_strtoull strtoull
static inline int scnprintf(char *b, size_t n, const char *f, ...)
{
	va_list a;
	int r;

	va_start(a, f); r = vsnprintf(b, n, f, a); va_end(a);
	return r < (int)n ? r : (int)n - 1;
}

// "defined to 1 or not" as in linux/kconfig.h
#define ARG_1 0,
#define SECOND(x, v, ...) v
#define IS_SET3(junk) SECOND(junk 1, 0, 0)
#define IS_SET2(v) IS_SET3(ARG_##v)
#define IS_ENABLED(o) IS_SET2(o)

// x_tables
#define NFPROTO_UNSPEC 0
#define NFPROTO_IPV4 2
#define NFPROTO_IPV6 10
#define XT_CONTINUE 0xffffffffu
struct sock { int uid; };
struct net_device { char name[IFNAMSIZ]; };
struct sk_buff { unsigned int len; struct sock *sk; };
struct xt_action_param {
	const void *matchinfo, *targinfo;
	struct net_device *in, *out;
	unsigned int hooknum;
};
#define xt_in(p) ((p)->in)
#define xt_out(p) ((p)->out)
#define xt_hooknum(p) ((p)->hooknum)
static inline int xt_check_proc_name(const char *name, unsigned int size)	// net/netfilter/x_tables.c
{
	if (!*name)
		return -EINVAL;
	if (strnlen(name, size) == size)
		return -ENAMETOOLONG;
	return strcmp(name, ".") && strcmp(name, "..") && !strchr(name, '/') ? 0 : -EINVAL;
}
struct xt_mtchk_param { void *matchinfo; };
struct xt_mtdtor_param { void *matchinfo; };
struct xt_tgchk_param { void *targinfo; };
struct xt_tgdtor_param { void *targinfo; };
struct xt_match {
	const char name[29];
	u8 revision;
	bool (*match)(const struct sk_buff *, struct xt_action_param *);
	int (*checkentry)(const struct xt_mtchk_param *);
	void (*destroy)(const struct xt_mtdtor_param *);
	void *me;
	const char *table;
	unsigned int matchsize, usersize, hooks;
	unsigned short proto, family;
};
struct xt_target {
	const char name[29];
	u8 revision;
	unsigned int (*target)(struct sk_buff *, const struct xt_action_param *);
	int (*checkentry)(const struct xt_tgchk_param *);
	void (*destroy)(const struct xt_tgdtor_param *);
	void *me;
	const char *table;
	unsigned int targetsize, usersize, hooks;
	unsigned short proto, family;
};
