// 用法：test <阶数> <种子> <步数> <分不到大块的百分比> [trace]    trace：把每次放进页缓存的 folio 打出来，和 v161 的代码逐行比
#include "mock.h"
#include "cut.inc"
static unsigned long long seed;
static unsigned rnd(unsigned n) { seed = seed * 6364136223846793005ULL + 1442695040888963407ULL; return (unsigned)(seed >> 33) % n; }
static bool beyond;
static int trace, failpct, order_, live, small_fail;
erofs_off_t ext[MAXPAGES * 4]; int next_;
static unsigned long next_pfn = 1 << 20;
static unsigned long adds, addpages, nomem; unsigned kicks;
void folio_put(struct folio *f) { if (!f->mapping) { free(f); live--; } }
void filemap_remove_folio(struct folio *f) { FAIL("folio %lu+%u was not read", f->index, f->order); }
struct folio *filemap_alloc_folio(gfp_t gfp, unsigned int order, void *pol)
{
	struct folio *f;
	if (order > 9) FAIL("order %u", order);
	if (order && (gfp & __GFP_DIRECT_RECLAIM)) FAIL("a large folio is waited for (order %u)", order);
	if (order && (gfp & __GFP_KSWAPD_RECLAIM)) FAIL("kswapd is woken for a large folio (order %u)", order);
	if (order && !(gfp & __GFP_NOMEMALLOC)) FAIL("a large folio from the reserves (order %u)", order);
	if (!order && ((gfp & __GFP_RECLAIM) != __GFP_RECLAIM || (gfp & __GFP_NOMEMALLOC))) FAIL("a single page is not asked for as ever");
	if (order && failpct && (int)rnd(100) < failpct) { nomem++; return NULL; }
	if (!order && small_fail && !rnd(small_fail)) return NULL;
	f = calloc(1, sizeof(*f)); live++;
	f->order = order;
	f->pfn = round_up(next_pfn, 1UL << order); next_pfn = f->pfn + (1UL << order);
	return f;
}
int filemap_add_folio(struct address_space *m, struct folio *f, pgoff_t i, gfp_t gfp)
{
	unsigned long k, n = 1UL << f->order;
	if (i & (n - 1)) FAIL("folio of %lu pages at %lu is not aligned", n, i);
	if (f->order > mapping_max_folio_order(m)) FAIL("order %u is over the limit", f->order);
	if (i + n > MAXPAGES + 64) FAIL("beyond the file: %lu", i);
	for (k = 0; k < n; k++) if (m->i_pages.slot[i + k]) return -EEXIST;
	if (!beyond && (loff_t)((i + n - 1) << PAGE_SHIFT) >= m->host->i_size) FAIL("folio %lu+%lu goes past the end of the file (%lld)", i, n, m->host->i_size);
	for (k = 0; k < n; k++) m->i_pages.slot[i + k] = f;
	f->index = i; f->mapping = m; f->locked = true;
	adds++; addpages += n;
	if (trace) printf("add %lu order %u\n", i, f->order);
	return 0;
}
int z_erofs_scan_folio(struct z_erofs_frontend *f, struct folio *folio, bool ra)
{
	if (!folio->locked || folio->uptodate) FAIL("scan of %lu", folio->index);
	folio->uptodate = true; folio->locked = false;
	return 0;
}
struct folio *erofs_grab_folio_nowait(struct address_space *m, pgoff_t i)
{
	struct folio *f = xa_load(&m->i_pages, i);
	if (f) { if (f->locked) return NULL; f->locked = true; return f; }
	f = filemap_alloc_folio(__GFP_RECLAIM, 0, NULL);
	if (!f) return NULL;
	filemap_add_folio(m, f, i, 0);
	return f;
}
static bool compressed;
static void do_readahead(struct readahead_control *rac)
{
	struct inode *in = rac->mapping->host;
	struct z_erofs_frontend f = { .inode = in, .sharedinode = in, .headoffset = readahead_pos(rac) };
	static struct folio *all[MAXPAGES + 64]; struct folio *folio; int n = 0;
	erofs_off_t head = f.headoffset;
	if (trace) printf("read %lu\n", readahead_index(rac));
	if (compressed) z_erofs_pcluster_readmore(&f, rac, true);
	while ((folio = readahead_folio(rac))) all[n++] = folio;
	while (n--) z_erofs_scan_folio(&f, all[n], true);
	if (compressed) {
		f.map.m_la = head; z_erofs_map_blocks_iter(in, &f.map, 0);
		f.map.m_llen = head + 1 - f.map.m_la;	/* what a scan in reverse leaves of it */
		z_erofs_pcluster_readmore(&f, rac, false);
	}
}
static int do_read_folio(struct file *f, struct folio *folio) { FAIL("read_folio"); }
static const struct address_space_operations aops = { do_readahead, do_read_folio };
static struct super_block ro = { SB_RDONLY }, rw = { 0 };
static void drop(struct address_space *m)
{
	for (pgoff_t i = 0; i < MAXPAGES;) {
		struct folio *f = m->i_pages.slot[i];
		if (!f) { i++; continue; }
		if (f->locked) FAIL("folio %lu stays locked", f->index);
		if (!f->uptodate) FAIL("folio %lu has no data", f->index);
		if (f->index != i) FAIL("a folio in two places");
		for (unsigned long k = 0; k < 1UL << f->order; k++) { if (m->i_pages.slot[i + k] != f) FAIL("hole in a folio"); m->i_pages.slot[i + k] = NULL; }
		i += 1UL << f->order; f->mapping = NULL; folio_put(f);
	}
	if (live) FAIL("%d folios leaked", live);
}
/* filemap_fault()，只留和预读有关的 */
static struct folio *fault(struct vm_area_struct *vma, pgoff_t pgoff)
{
	struct vm_fault vmf = { vma, pgoff };
	struct address_space *m = vma->vm_file->f_mapping;
	struct folio *f = xa_load(&m->i_pages, pgoff);
	int sf = small_fail;
	bool lost = vma->vm_file->f_ra.mmap_miss > MMAP_LOTSAMISS;
	unsigned long pages = addpages, none = nomem;
	if (f) { do_async_mmap_readahead(&vmf, f); return f; }
	do_sync_mmap_readahead(&vmf);
	f = xa_load(&m->i_pages, pgoff);
	if (!f) {
		if (!sf && !lost && !(vma->vm_flags & VM_RAND_READ) && order_ && mapping_max_folio_order(m))
			FAIL("fault at %lu: not read (miss %u, window %u)", pgoff, vma->vm_file->f_ra.mmap_miss, vma->vm_file->f_ra.ra_pages);
		small_fail = 0;
		f = filemap_alloc_folio(__GFP_RECLAIM, 0, NULL); filemap_add_folio(m, f, pgoff, 0); f->uptodate = true; f->locked = false;
		small_fail = sf;
	}
	/* 老是没命中的文件、又要不到大块：只许读这一页（v161 的样子） */
	if (lost && nomem != none && !(vma->vm_flags & (VM_SEQ_READ | VM_EXEC)) && addpages - pages != 1)
		FAIL("misses, no large folio: %lu pages read for one", addpages - pages);
	return f;
}
static void rd(struct file *file, pgoff_t i, unsigned long n)	/* filemap_get_pages() */
{
	struct address_space *m = file->f_mapping;
	unsigned long end = min(i + n, (unsigned long)DIV_ROUND_UP(m->host->i_size, (loff_t)PAGE_SIZE));
	while (i < end) {
		DEFINE_READAHEAD(r, file, &file->f_ra, m, i);
		struct folio *f = xa_load(&m->i_pages, i);
		if (!f) {
			page_cache_sync_ra(&r, end - i);
			if (!xa_load(&m->i_pages, i)) { if (small_fail) return; FAIL("read at %lu: nothing", i); }
		} else if (f->ra) { DEFINE_READAHEAD(a, file, &file->f_ra, m, f->index); page_cache_async_ra(&a, f, end - i); }
		file->f_ra.prev_pos = (loff_t)i << PAGE_SHIFT;
		i++;
	}
}
static struct address_space as;
static struct inode ino;
static struct file file;
static void new_file(bool rdonly, unsigned long bytes, bool comp)
{
	erofs_off_t p = 0;
	ino = (struct inode) { rdonly ? &ro : &rw, bytes, &as };
	as.host = &ino; as.flags = 0; as.a_ops = &aops;
	mapping_set_folio_order_range(&as, 0, MAX_PAGECACHE_ORDER);
	next_ = 0; compressed = comp;
	while (p < bytes) { ext[next_++] = p; p += 4096 + rnd(rnd(8) ? 9000 : 40000); }
	ext[next_] = bytes;
	file = (struct file) { &as, { .ra_pages = the_bdi.ra_pages, .prev_pos = -1 }, 0 };
}
static void random_run(int steps)
{
	unsigned long n = 1 + rnd(rnd(3) ? 2000 : 20);
	struct vm_area_struct v;
	new_file(rnd(5), n * PAGE_SIZE - rnd(4096), rnd(4));
	while (steps--) {
		unsigned long at = rnd(n), len = 1 + rnd(rnd(3) ? 8 : 200);
		v = (struct vm_area_struct) { &file, (1ul << rnd(4)) & ~VM_HUGEPAGE, rnd(at + 1), 0 };
		v.n = at - v.vm_pgoff + 1 + rnd(n - at);
		if (trace) printf("step\n");
		switch (rnd(6)) {
		case 0: case 1: fault(&v, at); break;
		case 2: for (unsigned long i = at; i < min(at + len, v.vm_pgoff + v.n); i++) fault(&v, i); break;
		case 3: rd(&file, rnd(3) ? at : 0, len); break;
		case 4: { DEFINE_READAHEAD(r, &file, &file.f_ra, &as, at); force_page_cache_ra(&r, rnd(9) ? len : ~0UL); break; }
		case 5: if (!rnd(6)) file.f_ra.mmap_miss = rnd(2) ? 0 : 500; else fault(&v, at); break;
		}
		if (trace) printf("ra %lu %u %u %u miss %u\n", file.f_ra.start, file.f_ra.size, file.f_ra.async_size, file.f_ra.ra_pages, file.f_ra.mmap_miss);
	}
	drop(&as);
}
#ifdef CONFIG_TRANSPARENT_HUGEPAGE
/* 老是没命中、大块全要不到：每次缺页正好一页，叫整理的次数和要不到的次数一样 */
static void misses_alone(void)
{
	int pct = failpct;
	unsigned long n, was, whole = 0;
	struct vm_area_struct v = { &file, 0, 0, 1000 };
	new_file(true, 1000 * PAGE_SIZE - 9, false);
	failpct = 100; nomem = kicks = 0; was = addpages;
	for (n = 0; n < 200; n++) {
		pgoff_t at;
		do at = rnd(1000); while (as.i_pages.slot[at]);
		/* 一整块都空着，才值得试一次 */
		{ pgoff_t b = round_down(at, 1UL << order_), k = b; while (k < b + (1UL << order_) && k < 1000 && !as.i_pages.slot[k]) k++; whole += k == b + (1UL << order_); }
		file.f_ra.mmap_miss = 500;
		fault(&v, at);
	}
	if (addpages - was != n) FAIL("misses: %lu pages for %lu faults", addpages - was, n);
	if (nomem < whole || nomem > whole + 16 || kicks != nomem) FAIL("misses: %lu tries for %lu whole ones, %u kicks", nomem, whole, kicks);
	/* 这一块里已经有散页：也不试，也只读一页 */
	failpct = 0; was = addpages; nomem = adds;
	drop(&as);
	for (pgoff_t i = 0; i < 1000; i += 1UL << order_) { file.f_ra.mmap_miss = 0; v.vm_flags = VM_RAND_READ; fault(&v, i); }
	v.vm_flags = 0; was = addpages;
	for (pgoff_t i = 1; i < 900; i += 1UL << order_) { file.f_ra.mmap_miss = 500; fault(&v, i); }
	if (addpages - was != DIV_ROUND_UP(899, 1UL << order_)) FAIL("misses beside single pages: %lu read", addpages - was);
	drop(&as); failpct = pct;
}
#define NP 1000UL
static unsigned long cached(void) { unsigned long c = 0; for (pgoff_t i = 0; i < NP; i++) c += !!as.i_pages.slot[i]; return c; }
/* 说好的样子：干净的缓存、分得到大块时，每条路给出来的都是整块（文件最后不满一块的那几页除外） */
static void whole(const char *what, pgoff_t from, pgoff_t to)
{
	for (pgoff_t i = from; i < to && i < NP; i++) {
		struct folio *f = as.i_pages.slot[i];
		if (!f) FAIL("%s: page %lu is not there", what, i);
		if (f->order != order_ && round_down(i, 1UL << order_) + (1UL << order_) <= NP)
			FAIL("%s: page %lu is in a folio of order %u, not %d", what, i, f->order, order_);
	}
}
static void all_whole(const char *what) { for (pgoff_t i = 0; i < NP; i++) if (as.i_pages.slot[i]) whole(what, i, i + 1); drop(&as); }
static void exact(void)
{
	unsigned long N = 1UL << order_;
	struct vm_area_struct v;
	for (int comp = 0; comp < 2; comp++) for (int k = 0; k < 60; k++) {
		pgoff_t at = 40 + rnd(900);
		struct file_ra_state o;
#define FRESH(ro_, fl) do { new_file(ro_, NP * PAGE_SIZE - rnd(4096), comp); \
	v = (struct vm_area_struct) { &file, fl, at - rnd(30), 0 }; v.n = at - v.vm_pgoff + 1 + rnd(NP - at); } while (0)
		FRESH(true, 0); fault(&v, at); all_whole("around");
		FRESH(true, 0); for (int j = 0; j < 40; j++) fault(&v, v.vm_pgoff + rnd(v.n)); all_whole("many arounds");
		FRESH(true, VM_EXEC); fault(&v, at); all_whole("exec");
		FRESH(true, VM_EXEC); for (int j = 0; j < 40; j++) fault(&v, v.vm_pgoff + rnd(v.n)); all_whole("many execs");
		FRESH(true, 0); file.f_ra.mmap_miss = 500; o = file.f_ra; fault(&v, at); o.mmap_miss = file.f_ra.mmap_miss;
		if (memcmp(&o, &file.f_ra, sizeof(o))) FAIL("misses: the readahead state is another one");
		if (cached() > N) FAIL("misses: %lu pages for one", cached());
		if (cached() < N && round_down(at, N) + N <= NP) FAIL("misses: only %lu pages", cached());
		all_whole("misses");
		FRESH(true, VM_RAND_READ); fault(&v, at); if (cached() != 1) FAIL("MADV_RANDOM reads %lu pages", cached()); drop(&as);
		FRESH(true, 0); rd(&file, 0, 1); if (cached() != max(N, 4UL)) FAIL("header: %lu pages", cached()); all_whole("header");
		FRESH(true, 0); for (pgoff_t i = 0; i < NP; i++) rd(&file, i, 1); whole("stream", 0, NP); drop(&as);
		FRESH(true, 0); { DEFINE_READAHEAD(r, &file, &file.f_ra, &as, at); force_page_cache_ra(&r, 32); } whole("WILLNEED", at, at + 32); all_whole("WILLNEED");
		FRESH(true, 0); { DEFINE_READAHEAD(r, &file, &file.f_ra, &as, 0); force_page_cache_ra(&r, ~0UL); } whole("WILLNEED of all", 0, 32); drop(&as);
		/* 记号在一块的中间，也要有 */
		FRESH(true, 0); { DEFINE_READAHEAD(r, &file, &file.f_ra, &as, 64); page_cache_ra_unbounded(&r, 64, 21); }
		if (!as.i_pages.slot[64 + 43]->ra) FAIL("the mark for the next readahead is lost"); drop(&as);
		/* 文件尾后面（fs-verity 的散列）只能是单页 */
		FRESH(true, 0); { DEFINE_READAHEAD(r, &file, &file.f_ra, &as, 1024); beyond = true; page_cache_ra_unbounded(&r, 64, 0); beyond = false; }
		for (int i = 0; i < 64; i++) if (as.i_pages.slot[1024 + i]->order) FAIL("a large folio of hashes");
		drop(&as);
		/* 能写的文件系统：um_file_order 管不着 */
		FRESH(false, 0); fault(&v, at); for (pgoff_t i = 0; i < NP; i++) if (as.i_pages.slot[i] && as.i_pages.slot[i]->order) FAIL("a large folio on a file system that may be written"); drop(&as);
	}
	/* 顺着读下去要一直有预读：等读盘的次数不能多 */
	for (int comp = 0; comp < 2; comp++) {
		int sync = 0;
		new_file(true, NP * PAGE_SIZE, comp);
		for (pgoff_t i = 0; i < NP; i++) { sync += !as.i_pages.slot[i]; rd(&file, i, 1); }
		if (sync > 3) FAIL("a stream of reads waits %d times", sync);
		drop(&as);
	}
}
#endif
int main(int c, char **v)
{
	int steps = atoi(v[3]);
	order_ = atoi(v[1]); seed = strtoull(v[2], 0, 0) * 77777 + 1; failpct = atoi(v[4]); trace = c > 5;
	the_bdi.ra_pages = the_bdi.io_pages = 32;
#ifdef CONFIG_TRANSPARENT_HUGEPAGE
	{ char a[8]; int want = order_ > 5 ? 5 : order_; snprintf(a, sizeof(a), "%d", order_);
	  if (param_um_file_order_setup(a) || um_file_order != want) FAIL("the parameter");
	  order_ = want; }
	if (param_um_file_order_setup("x") != -EINVAL || param_um_file_order_setup(NULL) != -EINVAL || um_file_order != order_) FAIL("parsing");
	if (order_ && !trace) misses_alone();
	if (order_ && !failpct && !trace) exact();
#endif
	adds = addpages = 0;
	for (int i = 0; i < steps; i++) {
		the_bdi.ra_pages = rnd(8) ? 1u << (3 + rnd(6)) : 1 + rnd(40);
		the_bdi.io_pages = rnd(3) ? the_bdi.ra_pages : 4 * the_bdi.ra_pages;
		small_fail = !trace && !rnd(4) ? 50 : 0;
		random_run(60);
	}
	if (!trace) printf("ok: order %d, %d%% of the large ones fail: %lu folios, %.1f pages each\n", order_, failpct, adds, (double)addpages / (adds ?: 1));
	return 0;
}
