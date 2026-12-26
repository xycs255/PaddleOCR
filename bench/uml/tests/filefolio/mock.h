/* 内核里 readahead 用到的东西，够用就行：页缓存是一个数组，读盘立刻完成 */
#pragma once
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <limits.h>
typedef uint64_t u64, erofs_off_t;
typedef unsigned long pgoff_t, vm_flags_t;
typedef unsigned int gfp_t;
typedef long long kloff_t;
#define loff_t kloff_t
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define SZ_2M 0x200000UL
#define HPAGE_PMD_ORDER 9
#define XA_CHUNK_SHIFT 6
#define __ARG_PLACEHOLDER_1 0,
#define __arg2(ignored, val, ...) val
#define __en3(junk) __arg2(junk 1, 0)
#define __en2(v) __en3(__ARG_PLACEHOLDER_##v)
#define __en1(x) __en2(x)
#define IS_ENABLED(x) __en1(x)
#define min(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a < _b ? _a : _b; })
#define max(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a > _b ? _a : _b; })
#define min_t(t, a, b) min((t)(a), (t)(b))
#define max_t(t, a, b) max((t)(a), (t)(b))
#define round_down(x, n) ((x) & ~((__typeof__(x))(n) - 1))
#define round_up(x, n) ((((x) - 1) | ((__typeof__(x))(n) - 1)) + 1)
#define IS_ALIGNED(x, a) (((x) & ((a) - 1)) == 0)
#define DIV_ROUND_UP(a, b) (((a) + (b) - 1) / (b))
#define __ffs(x) ((unsigned int)__builtin_ctzl(x))
#define ilog2(x) ((unsigned int)(63 - __builtin_clzl(x)))
#define roundup_pow_of_two(x) ((x) < 2 ? 1UL : 1UL << (64 - __builtin_clzl((x) - 1)))
#define get_order(s) (ilog2((s) >> PAGE_SHIFT))
#define likely(x) (x)
#define unlikely(x) (x)
#define READ_ONCE(x) (x)
#define WRITE_ONCE(x, v) ((x) = (v))
#define __init
#define __ro_after_init
#define EXPORT_SYMBOL_GPL(x)
#define EXPORT_SYMBOL(x)
#define early_param(a, b) int (*param_##b)(char *) = b
#define DECLARE_PER_CPU(t, n) extern t n
#define DEFINE_PER_CPU(t, n) t n
#define this_cpu_inc(x) ((x)++)
#define FAIL(...) do { printf("FAIL: " __VA_ARGS__); printf("\n"); exit(1); } while (0)
#define BUG_ON(c) do { if (c) FAIL("BUG_ON(%s) line %d", #c, __LINE__); } while (0)
#define VM_BUG_ON(c) BUG_ON(c)
#define VM_BUG_ON_FOLIO(c, f) BUG_ON(c)
#define VM_WARN_ONCE(c, ...) do { } while (0)
#define FOLIO_MAPPING_ANON 1
#define SB_RDONLY 1
#define __GFP_DIRECT_RECLAIM 1u
#define __GFP_KSWAPD_RECLAIM 2u
#define __GFP_RECLAIM 3u
#define __GFP_NOMEMALLOC 8u
#define __GFP_NORETRY 16u
#define __GFP_NOWARN 32u
extern unsigned kicks;
#define um_compact_kick(o) ((void)(o), kicks++)
#define FMODE_RANDOM 4u
struct super_block { unsigned long s_flags; };
#define sb_rdonly(sb) ((sb)->s_flags & SB_RDONLY)
struct backing_dev_info { unsigned long io_pages, ra_pages; };
struct address_space;
struct inode { struct super_block *i_sb; loff_t i_size; struct address_space *i_mapping; };
#define i_size_read(i) ((i)->i_size)
struct readahead_control;
struct file;
struct folio { pgoff_t index; unsigned int order; bool locked, uptodate, ra, ws; unsigned long pfn; struct address_space *mapping; };
struct address_space_operations { void (*readahead)(struct readahead_control *); int (*read_folio)(struct file *, struct folio *); };
#define MAXPAGES 8192
struct xarray { struct folio *slot[MAXPAGES + 64]; };
struct address_space { struct inode *host; unsigned long flags; struct xarray i_pages; const struct address_space_operations *a_ops; int invalidate_lock; };
struct file_ra_state { pgoff_t start; unsigned int size, async_size, ra_pages; unsigned short order, mmap_miss; loff_t prev_pos; };
struct file { struct address_space *f_mapping; struct file_ra_state f_ra; unsigned int f_mode; };
struct vm_area_struct { struct file *vm_file; vm_flags_t vm_flags; unsigned long vm_pgoff, n; };
struct vm_fault { struct vm_area_struct *vma; pgoff_t pgoff; };
#define vma_pages(v) ((v)->n)
#define VM_HUGEPAGE 1ul
#define VM_RAND_READ 2ul
#define VM_SEQ_READ 4ul
#define VM_EXEC 8ul
#define MMAP_LOTSAMISS 100
static inline int kstrtouint(const char *s, int b, unsigned int *r)
{
	char *e; unsigned long v = strtoul(s, &e, b);
	if (e == s || *e || *s == '-' || v > UINT_MAX) return -EINVAL;
	*r = v; return 0;
}
static inline struct folio *xa_load(struct xarray *x, pgoff_t i) { return i < MAXPAGES ? x->slot[i] : NULL; }
#define xa_is_value(f) 0
#define folio_test_locked(f) ((f)->locked)
#define folio_test_uptodate(f) ((f)->uptodate)
#define folio_test_readahead(f) ((f)->ra)
#define folio_set_readahead(f) ((f)->ra = true)
#define folio_clear_readahead(f) ((f)->ra = false)
#define folio_test_writeback(f) 0
#define folio_test_workingset(f) ((f)->ws)
#define folio_nr_pages(f) (1UL << (f)->order)
#define __folio_set_dropbehind(f) do { } while (0)
#define folio_get(f) do { } while (0)
extern void folio_put(struct folio *f);
#define folio_unlock(f) ((f)->locked = false)
extern void filemap_remove_folio(struct folio *f);
extern struct folio *filemap_alloc_folio(gfp_t gfp, unsigned int order, void *pol);
extern int filemap_add_folio(struct address_space *m, struct folio *f, pgoff_t i, gfp_t gfp);
#define readahead_gfp_mask(m) __GFP_RECLAIM
