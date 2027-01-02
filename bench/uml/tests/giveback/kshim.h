// Just enough of the kernel around mm/um_give_back.c to run it in user space: a buddy allocator over a real memfd. Its
// state is in memory shared with the children, so forked processes allocate and free like co-hosted borrowers do.
#pragma once
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define __user
#define __init
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096ul
#define MAX_PAGE_ORDER 10
#define MAX_ORDER_NR_PAGES (1ul << MAX_PAGE_ORDER)
#define MB_TO_PAGES(mb) ((mb) << (20 - PAGE_SHIFT))
#define PAGES_TO_MB(n) ((n) >> (20 - PAGE_SHIFT))
#define DIV_ROUND_UP(a, b) (((a) + (b) - 1) / (b))
#define ALIGN(x, a) (((x) + (a) - 1) & ~((__typeof__(x))(a) - 1))
#define ALIGN_DOWN(x, a) ((x) & ~((__typeof__(x))(a) - 1))
#define min(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ < b_ ? a_ : b_; })
#define max(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ > b_ ? a_ : b_; })
#define min_t(t, a, b) min((t)(a), (t)(b))
#define SWAP_CLUSTER_MAX 32ul
#define min3(a, b, c) min(min(a, b), c)
#define clamp(v, l, h) min(max(v, l), h)

extern int bad, checks;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); checks++; \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define OK(c) EQ(!!(c), 1)

// the memory: NPAGES of a memfd; the first RESERVED are "the kernel image" and never on the free lists
#define NPAGES (96ul << 8)
#define RESERVED 1300ul
extern unsigned long long physmem_size;
int phys_mapping(unsigned long phys, unsigned long long *off);

struct page { bool buddy; unsigned char order; int next, prev, head, fl; };
struct zone { pthread_mutex_t lock; unsigned long zone_start_pfn, end, min, nr_free; int head[MAX_PAGE_ORDER + 1], tail[MAX_PAGE_ORDER + 1]; };
struct shared { struct zone zone; struct page page[NPAGES]; long lost, dirty, rounds; int stop, held; };
extern struct shared *sh;
#define pfn_to_page(pfn) (&sh->page[pfn])
#define page_to_pfn(p) ((unsigned long)((p) - sh->page))
#define PageBuddy(p) ((p)->buddy)
#define buddy_order(p) ((unsigned)(p)->order)
#define zone_end_pfn(z) ((z)->end)
#define for_each_populated_zone(z) for (z = &sh->zone; z; z = NULL)
#define spin_lock_irq(l) pthread_mutex_lock(l)
#define spin_unlock_irq(l) pthread_mutex_unlock(l)
#define get_pageblock_migratetype(p) 1
int __isolate_free_page(struct page *page, unsigned int order);
void __putback_isolated_page(struct page *page, unsigned int order, int mt);
long alloc_block(unsigned order);
void free_block(unsigned long pfn, unsigned order);
#define nr_free_pages() (sh->zone.nr_free)
extern int drained;
#define drain_all_pages(z) (drained++)
extern bool poisoning;
#define page_poisoning_enabled_static() poisoning
#define debug_pagealloc_enabled_static() false

// the page cache is a number here
enum { NR_ACTIVE_FILE, NR_INACTIVE_FILE, NR_FILE_MAPPED, NR_FILE_DIRTY, NR_WRITEBACK };
extern unsigned long vmstat[5], drop_asked;
#define global_node_page_state(i) vmstat[i]
#ifdef HAVE_STEP
unsigned long um_drop_file_cache(unsigned long nr, unsigned int max_ms, bool little);
#else
unsigned long um_drop_file_cache(unsigned long nr, unsigned int max_ms);
#endif
extern bool mglru;
#define lru_gen_enabled() mglru
// ... and with large folios (-DUM_FILE_ORDER_MAX) flags of its pages, too
struct folio { struct page page; };
enum { F_LRU = 1, F_MAPPED = 2, F_ANON = 4, F_DIRTY = 8, F_WB = 16, F_UNEVICTABLE = 32 };
#define page_folio(p) ((struct folio *)&sh->page[(p)->head])
#define folio_test_lru(f) (!!((f)->page.fl & F_LRU))
#define folio_mapped(f) (!!((f)->page.fl & F_MAPPED))
#define folio_is_file_lru(f) (!((f)->page.fl & F_ANON))
#define folio_test_dirty(f) (!!((f)->page.fl & F_DIRTY))
#define folio_test_writeback(f) (!!((f)->page.fl & F_WB))
#define folio_test_unevictable(f) (!!((f)->page.fl & F_UNEVICTABLE))
extern int um_file_order, um_file_order_rw;

// arch/um/os-Linux/file.c: the three used here are cut out of it, fallocate() goes through this
struct uml_stat { unsigned long long ust_blocks; };
int os_stat_fd(const int fd, struct uml_stat *st);
long long os_seek_data(int fd, unsigned long long offset);
int os_falloc_punch(int fd, unsigned long long offset, int len);
extern int fail_punch, punches;
extern long punch_max;
int test_fallocate(int fd, int mode, off_t off, off_t len);

typedef long long ktime_t;
extern long long slept;		// ns that the slow things of a test "took"
static inline ktime_t ktime_get(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ll + t.tv_nsec + slept; }
#define ktime_add_ms(t, ms) ((t) + (ms) * 1000000ll)
#define ktime_ms_delta(a, b) (((a) - (b)) / 1000000)
extern int late, sig;
#define ktime_after(a, b) (late || (a) > (b))
#define current NULL
#define signal_pending(t) sig
#define cond_resched() do { } while (0)

struct mutex { pthread_mutex_t m; };
#define DEFINE_MUTEX(n) struct mutex n = { PTHREAD_MUTEX_INITIALIZER }
#define mutex_lock(l) pthread_mutex_lock(&(l)->m)
#define mutex_unlock(l) pthread_mutex_unlock(&(l)->m)
#define mutex_trylock(l) (!pthread_mutex_trylock(&(l)->m))

struct inode; struct file;
struct seq_file { char buf[1024]; int len; };
#define seq_printf(m, ...) ((m)->len += snprintf((m)->buf + (m)->len, sizeof((m)->buf) - (m)->len, __VA_ARGS__))
#define single_open(f, show, d) ((void)(f), (void)(show), 0)
struct proc_ops { void *proc_open, *proc_read, *proc_lseek, *proc_release; ssize_t (*proc_write)(struct file *, const char *, size_t, loff_t *); };
#define seq_read NULL
#define seq_lseek NULL
#define single_release NULL
#define proc_create(n, m, p, o) ((void)(o))
#define late_initcall(f) int ic_##f(void) { return f(); }
#define copy_from_user(d, s, n) (memcpy(d, s, n), 0)
