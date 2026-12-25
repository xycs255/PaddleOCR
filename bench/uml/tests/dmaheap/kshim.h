// Just enough of the kernel around drivers/dma-buf/dma-heap.c, heaps/system_heap.c and arch/um/drivers/dmaheap_kern.c
// to run them in user space: a device core that refuses a second class or device of the same name, a page allocator
// that can fail, scatterlists, and dma-bufs that are only an object.
#pragma once
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <linux/types.h>

typedef uint32_t u32;
typedef uint64_t u64;
typedef unsigned gfp_t;
typedef unsigned short umode_t;
#undef dev_t
#define dev_t unsigned
#define __user
#define __init __attribute__((unused))
#define __weak __attribute__((weak))
#define __read_mostly
#define likely(x) (x)
#define unlikely(x) (x)
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *)&(x) = (v))
#define max(a, b) ((a) > (b) ? (a) : (b))
#define IS_ENABLED(x) 0
#define ERR_PTR(e) ((void *)(long)(e))
#define PTR_ERR(p) ((long)(p))
#define IS_ERR(p) ((unsigned long)(p) >= (unsigned long)-4095)
#define IS_ERR_OR_NULL(p) (!(p) || IS_ERR(p))
#define ERR_CAST(p) ((void *)(p))
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096ul
#define PAGE_ALIGN(x) (((x) + PAGE_SIZE - 1) & ~(PAGE_SIZE - 1))

extern int bad, checks;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); checks++; \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define WARN_ON(c) do { if (c) { bad++; printf("WARN %s:%d: %s\n", __FILE__, __LINE__, #c); } } while (0)

extern char klog[4096];
void klogf(const char *f, ...) __attribute__((format(printf, 1, 2)));
#define pr_info klogf
#define pr_warn klogf
#define pr_err klogf
#define pr_warn_ratelimited klogf

// module.h, init.h: the initcalls get names that the test calls in the kernel's order
struct module;
#define THIS_MODULE NULL
#define MODULE_LICENSE(x)
#define MODULE_DESCRIPTION(x)
#define MODULE_IMPORT_NS(x)
#define MODULE_PARM_DESC(n, x)
#define module_param(n, t, p)
#define EXPORT_SYMBOL_NS_GPL(s, n)
#define subsys_initcall(f) int ic_##f(void) { return f(); }
#define device_initcall subsys_initcall
#define module_init subsys_initcall
int ic_dma_heap_init(void), ic_system_heap_create(void), ic_dmaheap_init(void);
#define core_param(n, v, t, p) void param_##n(const char *s) { bool b; if (!kstrtobool(s, &b)) v = b; }
#define early_param(n, f) int early_##f(char *s) { return f(s); }
int kstrtobool(const char *s, bool *res);

// memory. fail_alloc = n: the n-th kmalloc() from now fails. live: what was not freed
#define GFP_KERNEL 1
#define GFP_HIGHUSER 2
#define __GFP_ZERO 4
#define __GFP_NOWARN 8
#define __GFP_NORETRY 16
#define __GFP_RECLAIM 32
#define __GFP_COMP 64
#define __GFP_ACCOUNT 128
extern int live, fail_alloc;
void *kzalloc_(size_t n);
void kfree(const void *p);
#define kmalloc(n, g) kzalloc_(n)
#define vmalloc(n) kzalloc_(n)
#define vfree(p) kfree(p)
#define kzalloc_obj(o) ((__typeof__(&(o)))kzalloc_(sizeof(o)))
#define kmalloc_obj kzalloc_obj
char *kasprintf(gfp_t g, const char *f, ...);
#define copy_from_user(d, s, n) (memcpy(d, s, n), 0)
#define copy_to_user copy_from_user
#define array_index_nospec(i, n) (i)

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD(n) struct list_head n = { &(n), &(n) }
static inline void INIT_LIST_HEAD(struct list_head *h) { h->next = h->prev = h; }
static inline void list_add_tail(struct list_head *e, struct list_head *h)
{
	e->prev = h->prev; e->next = h; h->prev->next = e; h->prev = e;
}
static inline void list_add(struct list_head *e, struct list_head *h) { list_add_tail(e, h->next); }
static inline void list_del(struct list_head *e) { e->prev->next = e->next; e->next->prev = e->prev; e->next = e->prev = NULL; }
#define list_entry(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define list_for_each_entry(p, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m); &p->m != (h); p = list_entry(p->m.next, __typeof__(*p), m))
#define list_for_each_entry_safe(p, n, h, m) \
	for (p = list_entry((h)->next, __typeof__(*p), m), n = list_entry(p->m.next, __typeof__(*p), m); &p->m != (h); \
	     p = n, n = list_entry(n->m.next, __typeof__(*p), m))

struct mutex { int held; };
#define DEFINE_MUTEX(n) struct mutex n
#define mutex_init(m) ((m)->held = 0)
#define mutex_lock(m) WARN_ON((m)->held++)
#define mutex_unlock(m) WARN_ON(--(m)->held)
typedef struct { long v; } atomic_long_t, atomic64_t;
#define atomic_long_read(a) ((a)->v)
#define atomic_long_inc(a) ((a)->v++)
#define atomic64_read(a) ((long long)(a)->v)
#define atomic64_add(n, a) ((a)->v += (n))

struct xarray { void *p[8]; };
#define DEFINE_XARRAY_ALLOC(n) struct xarray n
#define XA_LIMIT(a, b) 0
#define xa_load(x, i) ((x)->p[i])
#define xa_erase(x, i) ((x)->p[i] = NULL)
static inline int xa_alloc(struct xarray *x, unsigned *id, void *p, int lim, gfp_t g)
{
	(void)lim; (void)g;
	for (*id = 0; *id < 8; ++*id)
		if (!x->p[*id])
			return x->p[*id] = p, 0;
	return -EBUSY;
}

// the device core
struct device { const char *name; };
struct class { const char *name; char *(*devnode)(const struct device *, umode_t *); };
struct inode { unsigned minor; };
struct file { void *private_data; };
struct vm_area_struct { unsigned long vm_start, vm_end, vm_pgoff; int vm_page_prot; };
struct file_operations {
	struct module *owner;
	int (*open)(struct inode *, struct file *);
	long (*unlocked_ioctl)(struct file *, unsigned, unsigned long);
	long (*compat_ioctl)(struct file *, unsigned, unsigned long);
};
struct cdev { const struct file_operations *ops; };
#define iminor(i) ((i)->minor)
static inline int nonseekable_open(struct inode *i, struct file *f) { (void)i; (void)f; return 0; }
#define MAJOR(d) ((d) >> 20)
#define MINOR(d) ((d) & 0xfffff)
#define MKDEV(a, b) ((a) << 20 | (b))
#define dev_name(d) ((d)->name)
extern int fail_class;	// class_create() fails
int alloc_chrdev_region(dev_t *d, unsigned first, unsigned n, const char *name);
void unregister_chrdev_region(dev_t d, unsigned n);
int cdev_add(struct cdev *c, dev_t d, unsigned n);
void cdev_del(struct cdev *c);
#define cdev_init(c, o) ((c)->ops = (o))
struct class *class_create(const char *name);
void class_destroy(struct class *c);
struct device *device_create(struct class *c, void *parent, dev_t d, void *data, const char *name);
void device_destroy(struct class *c, dev_t d);

// pages: pfn n is page n of an array, a block of any order starts anywhere
struct page { struct list_head lru; int order, free; };
extern struct page pages[];
extern int fail_order;	// bit n: no block of order n now
struct page *alloc_pages(gfp_t g, unsigned order);
void __free_pages(struct page *p, unsigned order);
#define compound_order(p) ((unsigned)(p)->order)
#define page_size(p) (PAGE_SIZE << (p)->order)
#define page_to_pfn(p) ((unsigned long)((p) - pages))
#define page_address(p) ((void *)(p))
#define set_memory_decrypted(a, n) ((void)(a), (void)(n), 0)
#define set_memory_encrypted set_memory_decrypted
#define CC_ATTR_MEM_ENCRYPT 0
#define cc_platform_has(x) 0
#define DMA_ATTR_CC_SHARED 0

struct scatterlist { struct page *page; unsigned length, offset; int last; };
struct sg_table { struct scatterlist *sgl; unsigned nents, orig_nents; };
int sg_alloc_table(struct sg_table *t, unsigned n, gfp_t g);
void sg_free_table(struct sg_table *t);
#define sg_next(s) ((s)->last ? NULL : (s) + 1)
#define sg_page(s) ((s)->page)
#define sg_set_page(s, p, l, o) ((s)->page = (p), (s)->length = (l), (s)->offset = (o))
#define for_each_sgtable_sg(t, s, i) for ((i) = 0, (s) = (t)->sgl; (i) < (int)(t)->orig_nents; (i)++, (s) = sg_next(s))
struct sg_page_iter { struct scatterlist *sg; unsigned off; };
#define sg_page_iter_page(it) ((it)->sg->page + (it)->off)
#define for_each_sgtable_page(t, it, o) \
	for ((it)->sg = (t)->sgl, (it)->off = (o); (it)->sg; \
	     (void)(++(it)->off << PAGE_SHIFT < (it)->sg->length || ((it)->sg = sg_next((it)->sg), (it)->off = 0)))

// dma-buf.h, dma-mapping.h (NO_DMA here as on UML: nothing to do), vmalloc.h
enum dma_data_direction { DMA_BIDIRECTIONAL };
struct dma_buf;
struct iosys_map { void *vaddr; };
#define iosys_map_set_vaddr(m, v) ((m)->vaddr = (v))
#define iosys_map_clear(m) ((m)->vaddr = NULL)
struct dma_buf_attachment { struct device *dev; void *priv; };
struct dma_buf_ops {
	int (*attach)(struct dma_buf *, struct dma_buf_attachment *);
	void (*detach)(struct dma_buf *, struct dma_buf_attachment *);
	struct sg_table *(*map_dma_buf)(struct dma_buf_attachment *, enum dma_data_direction);
	void (*unmap_dma_buf)(struct dma_buf_attachment *, struct sg_table *, enum dma_data_direction);
	int (*begin_cpu_access)(struct dma_buf *, enum dma_data_direction);
	int (*end_cpu_access)(struct dma_buf *, enum dma_data_direction);
	int (*mmap)(struct dma_buf *, struct vm_area_struct *);
	int (*vmap)(struct dma_buf *, struct iosys_map *);
	void (*vunmap)(struct dma_buf *, struct iosys_map *);
	void (*release)(struct dma_buf *);
};
struct dma_buf_export_info { const char *exp_name; const struct dma_buf_ops *ops; size_t size; int flags; void *priv; };
struct dma_buf { const struct dma_buf_ops *ops; size_t size; void *priv; };
#define DEFINE_DMA_BUF_EXPORT_INFO(n) struct dma_buf_export_info n = { 0 }
extern struct dma_buf *last_buf;
extern int fail_fd;
struct dma_buf *dma_buf_export(const struct dma_buf_export_info *i);
void dma_buf_put(struct dma_buf *b);
int dma_buf_fd(struct dma_buf *b, int flags);
#define dma_map_sgtable(d, t, r, a) ((void)(a), 0)
#define dma_unmap_sgtable(d, t, r, a) ((void)(t))
#define dma_sync_sgtable_for_cpu(d, t, r) ((void)(r))
#define dma_sync_sgtable_for_device(d, t, r) ((void)(r))
#define invalidate_kernel_vmap_range(a, n) WARN_ON(!(a))
#define flush_kernel_vmap_range(a, n) WARN_ON(!(a))
typedef int pgprot_t;
#define PAGE_KERNEL 0
#define pgprot_decrypted(p) (p)
#define VM_MAP 0
void *vmap(struct page **p, int n, int f, pgprot_t prot);
static inline void vunmap(const void *p) { kfree(p); }
int remap_pfn_range(struct vm_area_struct *v, unsigned long a, unsigned long pfn, unsigned long n, pgprot_t p);
#define current 0
#define fatal_signal_pending(t) 0
#define signal_pending(t) 0

// asm/hostdev.h, hostfd.h, os.h
extern unsigned long um_devwin_start, um_devwin_end;
extern int cohost_layout, borrower;
#define UM_DEVWIN_START (64ul << 30)
#define UM_DEVWIN_END (128ul << 30)
#define TASK_SIZE (319ul << 30)
#define cohost_layout_is_on() cohost_layout
#define um_hostdev_ready() (um_devwin_end && borrower)
struct gpu_mem_stats { long heap_allocs, heap_errs; long long heap_bytes; };
struct hostfd_res { int fd; };
#define gpu_mem_limit() (2048ull << 20)
extern long long charged;
#define gpu_mem_charge(n) (charged += (n), 0)
#define gpu_mem_uncharge(n) (charged -= (n))
#define of_read(f) (f)
#define of_cloexec(f) (f)
#define OPENFLAGS() 0
#define HOST_HEAP 77
#define os_open_file(p, f, m) HOST_HEAP
int os_ioctl_generic(int fd, unsigned cmd, unsigned long arg);
int hostfd_reserve(int fd, u64 size, u64 charge, int flags, struct hostfd_res *r);
#define hostfd_abort(r) ((void)(r))
#define hostfd_commit(r) ((void)(r))

struct sg_table *buf_table(struct dma_buf *b);	// heaps.c: the struct is private to system_heap.c
