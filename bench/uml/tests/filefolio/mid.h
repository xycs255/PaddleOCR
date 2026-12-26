struct blk_plug { int x; };
#define blk_start_plug(p) ((void)(p))
#define blk_finish_plug(p) ((void)(p))
#define psi_memstall_enter(p) ((void)(p))
#define psi_memstall_leave(p) ((void)(p))
#define memalloc_nofs_save() 0
#define memalloc_nofs_restore(x) ((void)(x))
#define lockdep_assert_held(x) ((void)(x))
#define trace_page_cache_ra_unbounded(a, b, c, d) ((void)(a))
#define trace_page_cache_ra_order(a, b, c) ((void)(a))
#define trace_page_cache_sync_ra(a, b, c, d) ((void)(a))
#define trace_page_cache_async_ra(a, b, c, d) ((void)(a))
#define filemap_invalidate_lock_shared(m) ((void)(m))
#define filemap_invalidate_unlock_shared(m) ((void)(m))
#define rcu_read_lock() do { } while (0)
#define rcu_read_unlock() do { } while (0)
#define blk_cgroup_congested() 0
#define exec_folio_order() 0u
static struct backing_dev_info the_bdi;
#define inode_to_bdi(i) ((void)(i), &the_bdi)
static pgoff_t page_cache_next_miss(struct address_space *m, pgoff_t i, unsigned long n)
{
	while (n--) { if (!xa_load(&m->i_pages, i)) return i; if (!++i) break; }
	return i;
}
static pgoff_t page_cache_prev_miss(struct address_space *m, pgoff_t i, unsigned long n)
{
	while (n--) { if (!xa_load(&m->i_pages, i)) return i; if (!i--) break; }
	return i;
}
static inline bool filemap_range_has_page(struct address_space *m, loff_t from, loff_t to)
{
	for (pgoff_t i = from >> PAGE_SHIFT; i <= (pgoff_t)(to >> PAGE_SHIFT); i++) if (xa_load(&m->i_pages, i)) return true;
	return false;
}
static inline struct file *maybe_unlock_mmap_for_io(struct vm_fault *vmf, struct file *fpin) { return fpin ?: vmf->vma->vm_file; }
