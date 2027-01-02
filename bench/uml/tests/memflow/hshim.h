// Just enough of the kernel around mm/um_mem_hold.c: a guest whose free memory is a number for each order of blocks.
#pragma once
#include <errno.h>
#include <limits.h>
#include <setjmp.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define PAGE_SHIFT 12
#define MB_TO_PAGES(mb) ((mb) << (20 - PAGE_SHIFT))
#define PAGES_TO_MB(n) ((n) >> (20 - PAGE_SHIFT))
#define min(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ < b_ ? a_ : b_; })
#define max(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ > b_ ? a_ : b_; })
#define min3(a, b, c) min(min(a, b), c)
#define min_t(t, a, b) min((t)(a), (t)(b))
#define clamp(v, l, h) min(max(v, l), h)
#define MAX_PAGE_ORDER 10
#define SWAP_CLUSTER_MAX 32ul
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *)&(x) = (v))
#define core_param(n, v, t, p)
#define pr_info(...) printf(__VA_ARGS__)
#define scnprintf snprintf
#define cond_resched() do { } while (0)

typedef unsigned gfp_t;
#define __GFP_MOVABLE 1u
#define __GFP_RECLAIM 2u
#define GFP_HIGHUSER_MOVABLE (4u | __GFP_MOVABLE | __GFP_RECLAIM)
#define __GFP_NORETRY 8u
#define __GFP_NOWARN 16u
#define __GFP_NOMEMALLOC 32u

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD(n) struct list_head n = { &n, &n }
#define list_empty(h) ((h)->next == (h))
static inline void list_add(struct list_head *e, struct list_head *h) { e->next = h->next; e->prev = h; h->next->prev = e; h->next = e; }
static inline void list_del(struct list_head *e) { e->next->prev = e->prev; e->prev->next = e->next; }
struct page { struct list_head lru; unsigned long private, pfn; int order; };
#define list_first_entry(h, t, m) ((t *)(h)->next)
#define page_private(p) ((p)->private)
#define set_page_private(p, v) ((p)->private = (v))
#define page_to_pfn(p) ((p)->pfn)
struct page *alloc_pages(gfp_t gfp, unsigned order);
void __free_pages(struct page *p, unsigned order);
unsigned long nr_free_pages(void);
extern int drains;
#define drain_all_pages(z) ((void)(z), drains++)

struct mutex { int held; };
#define DEFINE_MUTEX(n) struct mutex n
#define mutex_lock(m) do { if ((m)->held++) abort(); } while (0)
#define mutex_trylock(m) ((m)->held ? 0 : ((m)->held = 1))
#define mutex_unlock(m) do { if (!(m)->held) abort(); (m)->held = 0; } while (0)

extern unsigned long jiffies;	/* ms */
#define msecs_to_jiffies(ms) (ms)
#define time_before(a, b) ((long)((a) - (b)) < 0)
#define time_after(a, b) time_before(b, a)
#define time_after_eq(a, b) (!time_before(a, b))
typedef long long ktime_t;
#define ktime_get() ((long long)jiffies)
#define ktime_ms_delta(a, b) ((a) - (b))

struct zone { int x; };
extern struct zone zone0;
#define for_each_populated_zone(z) for (z = &zone0; z; z = NULL)
#define low_wmark_pages(z) ((void)(z), 132ul << 8)
enum { WORKINGSET_REFAULT_ANON, NR_INACTIVE_ANON };
enum { PSWPOUT, NR_VM_EVENT_ITEMS };
void all_vm_events(unsigned long *ev);
#define CONFIG_UML_KGSLPT 1
extern unsigned long refault, inactive;
#define global_node_page_state(i) ((i) == NR_INACTIVE_ANON ? inactive : refault)
extern long total_swap_pages, swap_free;
#define get_nr_swap_pages() swap_free
extern unsigned long long physmem_size;
extern unsigned long um_hand_at;
unsigned long um_drop_file_cache(unsigned long nr, unsigned ms, bool little);

struct task_struct { int x; };
extern struct task_struct self;
#define current (&self)
#define set_user_nice(t, n) do { } while (0)
#define kthread_create(f, d, n) ((void)(f), &self)
#define IS_ERR(p) (!(p))
#define PTR_ERR(p) ((void)(p), 0)
#define wake_up_process(t) ((void)(t))
#define schedule_timeout_idle(ms) ((void)(ms))
struct cpumask { unsigned bits; };
extern unsigned cpus;
#define num_online_cpus() 8u
#define for_each_online_cpu(c) for (c = 0; c < 8; c++)
#define cpumask_clear(m) ((m)->bits = 0)
#define cpumask_set_cpu(c, m) ((m)->bits |= 1u << (c))
#define set_cpus_allowed_ptr(t, m) ((void)(t), cpus = (m)->bits)
struct notifier_block { int (*notifier_call)(struct notifier_block *, unsigned long, void *); };
#define NOTIFY_OK 1
#define register_oom_notifier(n) do { } while (0)
