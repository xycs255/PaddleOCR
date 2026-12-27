/*
 * um_direct 的真代码（arch/um/kernel/direct.c、mm/um_direct.c、tlb.c 的同步和补映射、uaccess.c 的一页）
 * 跑在电脑上的一个小模型里：页表是真的格式，「宿主映射」是本进程里真的 mmap，仓库是真文件，
 * 截短之后的 SIGBUS 也是真的。客户程序的每次读、写、执行、内核代读、要 struct page，拿到的
 * 每一页都和镜像里应有的内容比。
 *  map_test <情形>    good mode1 noexec bad weak stale trunc count budget nofa
 */
#include "mock.h"
#include <sys/wait.h>

/* ---- 模型：物理页、页表、进程 ---- */
typedef struct { unsigned long pte; } pte_t;
typedef struct { unsigned long pgprot; } pgprot_t;
#define pte_val(p) ((p).pte)
#define __pte(x) ((pte_t) { (x) })
#define __pgprot(x) ((pgprot_t) { (x) })
#define pte_get_bits(p, b) ((p).pte & (b))
#define pte_set_bits(p, b) ((p).pte |= (b))
#define pte_clear_bits(p, b) ((p).pte &= ~(b))
#define pte_copy(to, from) ((to) = (from))
#define pte_is_zero(p) (!((p).pte & ~_PAGE_NEEDSYNC))
#define pte_set_val(p, phys, prot) ((p).pte = (phys) | (prot).pgprot)
#define pgprot_val(p) ((p).pgprot)
#define pte_pfn(p) (pte_val(p) >> PAGE_SHIFT)
#define pfn_to_phys PFN_PHYS
#define PFN_PHYS(p) ((unsigned long) (p) << PAGE_SHIFT)
#define pte_index(a) ((a) >> PAGE_SHIFT & 511)
struct mm_struct; struct page { int ref, anon, locked, uptodate; };
struct folio { struct page page; };
static void um_tlb_mark_sync(struct mm_struct *mm, unsigned long a, unsigned long b);
#define um_tlb_mark_sync um_tlb_mark_sync
#include "pgt.inc"
#define TABLES 4
#define TASK_SIZE (1UL << 38)
#define GUEST (1UL << 34)	/* 客户程序的 8 MB，四张页表 */
#define GPAGES (TABLES * 512)
typedef struct { pte_t *t; } pmd_t; typedef pte_t *pgtable_t; typedef int spinlock_t;
struct mm_id { int x; };
struct mm_struct { struct { int cohost, svc; unsigned table_moves; struct mm_id id; } context; spinlock_t page_table_lock; pmd_t pmd[TABLES]; int mmap_lock; };
struct inode { long size; struct address_space *i_mapping; u32 crc; }; struct file { struct inode *inode; struct address_space *f_mapping; int ref; };
struct address_space { int file; struct page **pg; int n; };
struct vm_operations_struct;
struct vm_area_struct { unsigned long vm_start, vm_end, vm_pgoff, vm_flags; pgprot_t vm_page_prot; struct mm_struct *vm_mm; struct file *vm_file; void *vm_private_data; const struct vm_operations_struct *vm_ops; int n; };
struct vm_area_desc { struct file *file, *vm_file; const struct vm_operations_struct *vm_ops; void *private_data; unsigned long flags; };
struct vm_fault { struct vm_area_struct *vma; unsigned long address, pgoff; unsigned flags; pmd_t *pmd; pgtable_t prealloc_pte; pte_t orig_pte; struct page *page, *cow_page; };
struct vm_operations_struct { vm_fault_t (*fault)(struct vm_fault *); vm_fault_t (*map_pages)(struct vm_fault *, pgoff_t, pgoff_t); vm_fault_t (*page_mkwrite)(struct vm_fault *); };
enum { VM_READ = 1, VM_WRITE = 2, VM_EXEC = 4, VM_SHARED = 8, VM_MAYWRITE = 0x20 };
#define VMA_SHARED_BIT VM_SHARED
#define VMA_MAYWRITE_BIT VM_MAYWRITE
#define vma_desc_test_all(d, a, b) (((d)->flags & ((a) | (b))) == ((a) | (b)))
enum { FAULT_FLAG_USER = 1, FAULT_FLAG_ALLOW_RETRY = 2, FAULT_FLAG_TRIED = 4 };
enum { VM_FAULT_ERROR = 1, VM_FAULT_NOPAGE = 2, VM_FAULT_RETRY = 4, VM_FAULT_DONE_COW = 8, VM_FAULT_LOCKED = 16, VM_FAULT_MAJOR = 32 };
static struct mm_struct mm0 = { .context.cohost = 1 };
static struct { struct mm_struct *mm; struct { struct { long mmaps, pages; } flt; } thread; } cur = { .mm = &mm0 }, *current = &cur;
#define NPHYS 8192
static struct page pages[NPHYS]; static unsigned free_[NPHYS], nfree; static char *phys_va; static int physmem_fd; static unsigned long physmem_size;
#define pfn_valid(p) ((p) < NPHYS)
#define pfn_to_page(p) (&pages[p])
#define page_folio(p) ((struct folio *) (p))
#define page_address(p) ((void *) (phys_va + ((p) - pages) * PAGE_SIZE))
#define folio_address(f) page_address(&(f)->page)
#define offset_in_folio(f, o) 0
#define offset_in_page(a) ((unsigned long) (a) & 4095)
#define __va(p) (phys_va + (p))
#define is_zero_pfn(p) 0
#define folio_test_uptodate(f) ((f)->page.uptodate)
#define __SetPageUptodate(p) ((p)->uptodate = 1)
static struct page *new_page(void) { if (!nfree) die("模型：没有物理页了"); struct page *p = &pages[free_[--nfree]]; *p = (struct page) { .ref = 1 }; memset(page_address(p), 0x5a, 4096); return p; }
static void put_page(struct page *p) { if (p->ref <= 0) die("引用数"); if (!--p->ref) { free_[nfree++] = p - pages; p->uptodate = 0; } }
static void folio_put(struct folio *f) { put_page(&f->page); }
static bool folio_try_get(struct folio *f) { return f->page.ref > 0 ? f->page.ref++, true : false; }
#define unlock_page(p) ((p)->locked = 0)
static int atomic_ctx, bh_off;		/* 在 map_pages() 里：不许睡 */
#define rcu_read_lock() ((void) 0)
#define rcu_read_unlock() ((void) 0)
#define guard(x) (void)
#define scoped_guard(x) for (int once_ = 1; once_; once_ = 0)
#define faulthandler_disabled() (bh_off)
#define pagefault_disable() (bh_off++)
#define pagefault_enable() (bh_off--)
static void spin_lock(spinlock_t *l) { if (*l) die("页表锁拿了两次"); *l = 1; }
static void spin_unlock(spinlock_t *l) { if (!*l) die("放没拿的锁"); *l = 0; }
static bool spin_trylock(spinlock_t *l) { return *l ? false : (*l = 1, true); }
static void mmap_read_lock(struct mm_struct *mm) { mm->mmap_lock++; }
static void mmap_read_unlock(struct mm_struct *mm) { if (--mm->mmap_lock < 0) die("mmap 锁"); }
static void sync_one(void);
static int dirty_range;
#undef um_tlb_mark_sync
static void um_tlb_mark_sync(struct mm_struct *mm, unsigned long a, unsigned long b) { dirty_range = 1; }

/* 页表：每张后面是不许碰的一页 */
static pgtable_t pte_alloc(void) { char *p = mmap(NULL, 3 * 4096, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); mprotect(p + 4096, 4096, PROT_READ | PROT_WRITE); return (void *) (p + 4096); }
#define pmd_none(p) (!(p).t)
#define pmd_of(mm, a) (&(mm)->pmd[((a) - GUEST) >> 21])
static void pmd_install(struct mm_struct *mm, pmd_t *pmd, pgtable_t *t) { if (!pmd->t) { pmd->t = *t; *t = NULL; } }
#define pte_offset_kernel(pmd, a) ((pmd)->t + pte_index(a))
static pte_t *pte_offset_map_lock(struct mm_struct *mm, pmd_t *pmd, unsigned long a, spinlock_t **l) { if (!pmd->t) return NULL; spin_lock(*l = &mm->page_table_lock); return pmd->t + pte_index(a); }
#define pte_unmap_unlock(p, l) spin_unlock(l)
#define pte_unmap(p) ((void) 0)
static pte_t ptep_get(pte_t *p) { return *p; }
static pte_t *virt_to_pte(struct mm_struct *mm, unsigned long a) { return a - GUEST < GPAGES * PAGE_SIZE && pmd_of(mm, a)->t ? pmd_of(mm, a)->t + pte_index(a) : NULL; }
static pte_t ptep_get_and_clear(struct mm_struct *mm, unsigned long a, pte_t *p) { pte_t v = *p; if (!mm->page_table_lock) die("没拿锁就改 PTE"); pte_clear(mm, a, p); return v; }
static pte_t ptep_clear_flush(struct vm_area_struct *vma, unsigned long a, pte_t *p) { pte_t v = ptep_get_and_clear(vma->vm_mm, a, p); dirty_range = 1; return v; }
#define PTE_R __pgprot(_PAGE_PRESENT | _PAGE_USER | _PAGE_ACCESSED)

#define NV 6
static struct vm_area_struct vmas[NV];
static struct vm_area_struct *vma_lookup(struct mm_struct *mm, unsigned long a) { for (int i = 0; i < NV; i++) if (a >= vmas[i].vm_start && a < vmas[i].vm_end) return &vmas[i]; return NULL; }
#define vma_pages(v) (((v)->vm_end - (v)->vm_start) >> PAGE_SHIFT)
#define linear_page_index(v, a) ((((a) - (v)->vm_start) >> PAGE_SHIFT) + (v)->vm_pgoff)
#define userfaultfd_armed(v) 0
#define i_size_read(i) ((i)->size)
#define file_inode(f) ((f)->inode)
static void fput(struct file *f) { if (--f->ref < 1) die("fput"); }

/* ---- 杂项 ---- */
struct seq_file { int x; }; struct notifier { int x; };
static void seq_printf(struct seq_file *m, const char *f, ...) { va_list a; va_start(a, f); if (getenv("V")) vprintf(f, a); va_end(a); }
static unsigned long long now_ns;
static void warm_some(void);
#define ktime_get_ns() now_ns
#define div_u64(a, b) ((a) / (b))
static void usleep_range(unsigned a, unsigned b) { if (atomic_ctx || mm0.page_table_lock) die("在不能睡的地方睡了"); if (mm0.mmap_lock) die("睡的时候还拿着 mmap 锁"); now_ns += a * 1000ULL; warm_some(); }
#define fatal_signal_pending(c) 0
#define copy_page(a, b) memcpy(a, b, 4096)
static bool test_bit(unsigned long n, unsigned long *p) { return p[n / 64] >> n % 64 & 1; }
static void set_bit(unsigned long n, unsigned long *p) { __sync_fetch_and_or(&p[n / 64], 1UL << n % 64); }
#define GFP_KERNEL 0
#define kvzalloc(n, g) calloc(1, n)
#define kvcalloc(n, s, g) calloc(n, s)
#define kvfree free
#define struct_size(p, m, n) (sizeof(*(p)) + (n) * sizeof((p)->m[0]))
static int strscpy(char *d, const char *s, size_t n) { return snprintf(d, n, "%s", s) < (int) n ? 0 : -E2BIG; }
static int kstrtoint(const char *s, int b, int *v) { char *e; *v = strtol(s, &e, b); return *e || e == s ? -EINVAL : 0; }
static unsigned long long memparse(const char *s, char **e) { return strtoull(s, e, 0); }
#define IS_ERR(p) ((unsigned long) (p) > -4096UL)
#define ERR_PTR(e) ((void *) (long) (e))
#define cohost_layout_is_on() 1
static unsigned long kbase = 1UL << 45, um_vmalloc_end = (1UL << 45) + (64UL << 30);
#define __binary_start kbase

/* ---- 镜像里应有的内容；页缓存从它来 ---- */
#define NF 5
static struct { int img, npages; long size; unsigned long ino, store; u32 crc; char *data; struct inode in; struct file f; struct address_space as; } F_[NF];
static const int np[NF] = { 700, 40, 3, 300, 90 };	/* 0..2 strong，3..4 weak */
static bool is_svc(int f, int p) { return f != 2 && p % 37 == 5; }
static struct page *cache(int f, int p, bool load)
{
	struct address_space *as = &F_[f].as;
	if (!as->pg[p] && load) { as->pg[p] = new_page(); memcpy(page_address(as->pg[p]), F_[f].data + p * 4096L, 4096); as->pg[p]->uptodate = 1; }
	return as->pg[p];
}
static struct folio *filemap_get_folio(struct address_space *m, pgoff_t at) { struct page *p = (int) at < m->n ? m->pg[at] : NULL; if (!p) return ERR_PTR(-ENOENT); p->ref++; return page_folio(p); }
static int old_faults;
static vm_fault_t filemap_fault(struct vm_fault *vmf)
{
	int f = vmf->vma->vm_file->f_mapping->file;
	old_faults++;
	if ((int) vmf->pgoff >= F_[f].npages) return VM_FAULT_ERROR;
	vmf->page = cache(f, vmf->pgoff, true); vmf->page->ref++; vmf->page->locked = 1;
	return VM_FAULT_LOCKED;
}
static void map_page(struct vm_fault *vmf, unsigned long a, struct page *p, int write)
{
	pte_t *t = pte_offset_kernel(vmf->pmd, a), v = pfn_pte(p - pages, vmf->vma->vm_page_prot);
	if (write) v = pte_mkdirty(pte_mkwrite_novma(v));
	p->ref++; set_ptes(&mm0, a, t, v, 1); dirty_range = 1;
}
static vm_fault_t filemap_map_pages(struct vm_fault *vmf, pgoff_t s, pgoff_t e)
{
	int f = vmf->vma->vm_file->f_mapping->file; vm_fault_t ret = 0; spinlock_t *l;
	if (pmd_none(*vmf->pmd)) pmd_install(&mm0, vmf->pmd, &vmf->prealloc_pte);
	pte_offset_map_lock(&mm0, vmf->pmd, vmf->address, &l);
	for (; s <= e && (int) s < F_[f].npages; s++) {
		unsigned long a = vmf->address + (s - vmf->pgoff) * PAGE_SIZE; struct page *p = cache(f, s, false);
		if (p && pte_none(*pte_offset_kernel(vmf->pmd, a))) { map_page(vmf, a, p, 0); if (s == vmf->pgoff) ret = VM_FAULT_NOPAGE; }
	}
	spin_unlock(l);
	return ret;
}
static vm_fault_t filemap_page_mkwrite(struct vm_fault *vmf) { return VM_FAULT_ERROR; }
static vm_fault_t finish_fault(struct vm_fault *vmf)
{
	spinlock_t *l;
	if (pmd_none(*vmf->pmd)) vmf->pmd->t = pte_alloc();
	pte_offset_map_lock(&mm0, vmf->pmd, vmf->address, &l);
	if (pte_none(*pte_offset_kernel(vmf->pmd, vmf->address))) map_page(vmf, vmf->address, vmf->cow_page ?: vmf->page, !!vmf->cow_page);
	spin_unlock(l);
	return 0;
}
/* 缺页时的 VMA 放在单独一页上：放了 mmap 锁它就可能没有了，之后谁碰谁死 */
static struct vm_area_struct *vma_page;
static struct vm_area_struct *vma_borrow(struct vm_area_struct *v)
{
	if (!vma_page) vma_page = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	mprotect(vma_page, 4096, PROT_READ | PROT_WRITE); *vma_page = *v;
	return vma_page;
}
static struct file *maybe_unlock_mmap_for_io(struct vm_fault *vmf, struct file *fpin)
{
	if ((vmf->flags & (FAULT_FLAG_ALLOW_RETRY | FAULT_FLAG_TRIED)) != FAULT_FLAG_ALLOW_RETRY) return NULL;
	struct file *f = vmf->vma->vm_file;
	f->ref++; mmap_read_unlock(&mm0); if (vmf->vma == vma_page) mprotect(vma_page, 4096, PROT_NONE);
	return f;
}
static const struct vm_operations_struct plain_ops = { filemap_fault, filemap_map_pages, filemap_page_mkwrite };

/* ---- 真代码 ---- */
#include "store.inc"
#include "hdr.inc"
/* mincore 和预读包一层：哪些页「不在宿主内存里」由测试说了算 */
static unsigned char *cold; static unsigned long coldn, warm_at, warm_n;
#define os_direct_incore real_incore
#define os_direct_readahead real_readahead
#define os_direct_may_exec real_may_exec
#include "os.inc"
#undef os_direct_incore
#undef os_direct_readahead
#undef os_direct_may_exec
static int refuse_exec;	/* 手机的安全策略不让把这个文件映射成可执行 */
int os_direct_may_exec(int fd) { return refuse_exec ? -EACCES : real_may_exec(fd); }
static int disk_slow;
int os_direct_incore(unsigned long a, unsigned long n, unsigned char *v)
{
	unsigned long p = (a - um_direct_kmap) >> 12; int r;
	if (p + n > coldn) die("问了仓库外面的页");
	r = real_incore(a, n, v); if (r) return r;
	for (unsigned long i = 0; i < n; i++) v[i] = cold[p + i] ? 0x00 : 0xff;	/* 别的位内核没有保证 */
	return 0;
}
int os_direct_readahead(int fd, unsigned long long off, unsigned long len) { if (off % 4096 || len % 4096 || (off + len) / 4096 > coldn) die("预读到仓库外"); real_readahead(fd, off, len); warm_at = off / 4096; warm_n = len / 4096; return 0; }
static void warm_some(void) { if (!disk_slow || !rnd(disk_slow)) { memset(cold + warm_at, 0, warm_n); warm_n = 0; } }
#include "direct.inc"
#include "phys.inc"
const struct vm_operations_struct um_direct_vm_ops;
#include "mm.inc"
struct um_sync_stats { int x; };
static struct { atomic_long_t unmap_saved, fails; } um_lazy; static atomic_long_t um_tlb_batched, um_tlb_batched_saved, um_tlb_mmaps, um_tlb_old_mmaps;
#define os_prof_ns(x) (x)
#define os_prof_clock() 0ULL
#define UM_PROT_READ 1
#define UM_PROT_WRITE 2
#define UM_PROT_EXEC 4
#define um_populate_run(...) ((void) 0)
#define cohost_svc_phys(mm, a, p) 0UL
static int cohost_map(struct mm_id *id, unsigned long a, unsigned long len, int prot, int fd, unsigned long long off);
#include "tlb.inc"
#define um_prof_add(a, b) ((void) 0)
#define schedule_timeout_killable(x) ((void) 0)
#define mark_page_accessed(x) ((void) 0)
static int handle_page_fault(unsigned long a, unsigned long ip, int w, int user, int *code);
#include "ua.inc"

/* ---- 宿主映射：真的 mmap 到 GUEST 那 8 MB ---- */
static unsigned char hprot[GPAGES]; static signed char hstore[GPAGES]; static long maps_done;
static int refaulting, trunc_done;
static int cohost_map(struct mm_id *id, unsigned long a, unsigned long len, int prot, int fd, unsigned long long off)
{
	unsigned long p = (a - GUEST) >> 12, n = len >> 12;

	if (a < GUEST || p + n > GPAGES || a >> 21 != (a + len - 1) >> 21) die("映射出了范围或页表：%#lx %#lx", a, len);
	if (fd == um_direct_fd && fd >= 0) {
		if (prot & UM_PROT_WRITE) die("仓库的页给了写权限");
		if ((um_direct_mode < 2 || refuse_exec) && (prot & UM_PROT_EXEC)) die("um_direct=1 时仓库的页给了执行");
		if (!refaulting) for (unsigned long i = 0; i < n; i++) if (cold[off / 4096 + i]) die("映射了不在宿主内存里的页（会占着 CPU 等磁盘）");
	} else if (fd != physmem_fd) die("映射用的 fd %d", fd);
	if (mmap((void *) a, len, (prot & UM_PROT_READ ? PROT_READ : 0) | (prot & UM_PROT_WRITE ? PROT_READ | PROT_WRITE : 0), MAP_SHARED | MAP_FIXED, fd, off) == MAP_FAILED) die("mmap：%m");
	maps_done++;
	memset(hprot + p, prot, n); memset(hstore + p, fd == um_direct_fd, n);
	return 0;
}
static int cohost_unmap(struct mm_id *id, unsigned long a, unsigned long len)
{
	if (mmap((void *) a, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE, -1, 0) == MAP_FAILED) die("unmap：%m");
	memset(hprot + ((a - GUEST) >> 12), 0, len >> 12); memset(hstore + ((a - GUEST) >> 12), 0, len >> 12);
	return 0;
}
static void sync_one(void)
{
	struct vm_ops ops = { .mm_idp = &mm0.context.id, .batch = 1, .fine = 1, .user = &mm0, .mmap = cohost_map, .unmap = cohost_unmap };

	if (!dirty_range) return;
	dirty_range = 0; spin_lock(&mm0.page_table_lock);
	for (int t = 0; t < TABLES; t++) if (mm0.pmd[t].t && update_pte_range(&mm0.pmd[t], GUEST + t * PMD_SIZE, GUEST + (t + 1) * PMD_SIZE, &ops)) die("同步失败");
	spin_unlock(&mm0.page_table_lock);
	/* 同步之后：没有标记；宿主映射不许比 PTE 多 */
	for (int i = 0; i < GPAGES; i++) {
		pte_t *t = virt_to_pte(&mm0, GUEST + i * 4096L);
		if (t && pte_needsync(*t)) die("第 %d 页还留着标记", i);
		if (hprot[i] && (!t || !pte_present(*t))) die("第 %d 页没有 PTE，宿主还映射着", i);
	}
}

/* ---- 缺页：mm/memory.c 那几步的样子 ---- */
static char *anon_copy[GPAGES];		/* 写过的页应有的内容 */
static int nofa;			/* 不做 fault-around */
static const char *truth(unsigned long a) { int i = (a - GUEST) >> 12; struct vm_area_struct *v = vma_lookup(&mm0, a); return anon_copy[i] ?: F_[v->vm_file->f_mapping->file].data + linear_page_index(v, a) * 4096L; }
static int fault(unsigned long a, int write, int user, int *spins)
{
	unsigned flags = (user ? FAULT_FLAG_USER : 0) | FAULT_FLAG_ALLOW_RETRY;
	struct vm_area_struct *vma; struct vm_fault vmf; vm_fault_t ret; pte_t *t; spinlock_t *l;

	a &= PAGE_MASK;
retry:
	if (++*spins > 40) die("缺页转圈：第 %ld 页", (long) (a - GUEST) >> 12);
	mmap_read_lock(&mm0); vma = vma_lookup(&mm0, a);
	if (!vma || (write && !(vma->vm_flags & VM_WRITE))) { mmap_read_unlock(&mm0); return -1; }
	vma = vma_borrow(vma);
	vmf = (struct vm_fault) { .vma = vma, .address = a, .pgoff = linear_page_index(vma, a), .flags = flags, .pmd = pmd_of(&mm0, a) };
	t = virt_to_pte(&mm0, a);
	if (t && pte_present(*t)) {
		struct page *dst;
		if (!write || pte_write(*t)) { mmap_read_unlock(&mm0); return 0; }
		/* do_wp_page()，私有：抄一份 */
		vmf.orig_pte = *t; dst = new_page();
		if (um_direct_pte(*t)) { if (!um_direct_wp_copy(dst, &vmf)) { put_page(dst); mmap_read_unlock(&mm0); goto retry; } }
		else memcpy(page_address(dst), page_address(pfn_to_page(pte_pfn(*t))), 4096);
		pte_offset_map_lock(&mm0, vmf.pmd, a, &l);
		if (!um_direct_pte(*t)) put_page(pfn_to_page(pte_pfn(*t)));
		ptep_clear_flush(vma, a, t); map_page(&vmf, a, dst, 1); put_page(dst); spin_unlock(l); mmap_read_unlock(&mm0);
		return 0;
	}
	if (write) {
		struct page *cow = vmf.cow_page = new_page();
		ret = vma->vm_ops->fault(&vmf);
		if (!(ret & (VM_FAULT_ERROR | VM_FAULT_NOPAGE | VM_FAULT_RETRY | VM_FAULT_DONE_COW))) {
			memcpy(page_address(cow), page_address(vmf.page), 4096); finish_fault(&vmf); unlock_page(vmf.page); put_page(vmf.page);
		}
		put_page(cow);
	} else {
		pgoff_t from = max(vma->vm_pgoff, vmf.pgoff - min_t(pgoff_t, vmf.pgoff, min(pte_index(a), 7UL)));
		pgoff_t to = min(min(vma->vm_pgoff + vma_pages(vma) - 1, vmf.pgoff + 8), vmf.pgoff + 511 - pte_index(a));
		ret = 0;
		if (!nofa) {
			if (pmd_none(*vmf.pmd)) vmf.prealloc_pte = pte_alloc();
			atomic_ctx = 1; ret = vma->vm_ops->map_pages(&vmf, from, to); atomic_ctx = 0;
		}
		if (!ret) {
			ret = vma->vm_ops->fault(&vmf);
			if (!(ret & (VM_FAULT_ERROR | VM_FAULT_NOPAGE | VM_FAULT_RETRY | VM_FAULT_DONE_COW))) { finish_fault(&vmf); unlock_page(vmf.page); put_page(vmf.page); }
		}
	}
	dirty_range = 1;
	if (ret & VM_FAULT_ERROR) die("缺页说出错了");
	if (ret & VM_FAULT_RETRY) { if (mm0.mmap_lock) die("RETRY 了，锁还在"); flags |= FAULT_FLAG_TRIED; goto retry; }
	if (!mm0.mmap_lock) die("放了 mmap 锁却没有说 RETRY");
	mmap_read_unlock(&mm0);
	return 0;
}
static int handle_page_fault(unsigned long a, unsigned long ip, int w, int user, int *code) { int s = 0; return fault(a, w, user, &s); }

/* ---- 客户程序 ---- */
static sigjmp_buf jb; static volatile sig_atomic_t guest_on; static int sigs[2];
static void on_sig(int sig, siginfo_t *si, void *c)
{
	unsigned long a = (unsigned long) si->si_addr;
	if (sig == SIGBUS && um_direct_kernel_bus(a)) { sigs[1]++; return; }
	if (guest_on && a - GUEST < GPAGES * PAGE_SIZE) { sigs[0] += sig == SIGBUS; siglongjmp(jb, sig); }
	{ static const char m[] = "FAIL: 内核代码踩了不该踩的地址\n"; _exit(write(1, m, sizeof(m) - 1) ? 1 : 1); }
}
static void guest_fault(unsigned long a, int write, int exec, int *spins)
{
	pte_t *t = virt_to_pte(&mm0, a); struct vm_area_struct *v = vma_lookup(&mm0, a);

	/* cohost_exec_fault() */
	if (um_direct_mode == 1 && !write && exec) um_direct_exec_fault(&mm0, a);
	/* um_cohost_map_fault() */
	if (t && pte_present(*t) && um_direct_pte(*t) && !pte_needsync(*t) && pte_young(*t) && !write) {
		if (++*spins > 40) die("补映射转圈：第 %ld 页", (long) (a - GUEST) >> 12);
		spin_lock(&mm0.page_table_lock); refaulting = 1; direct_refault(&mm0, v, a & PAGE_MASK, t, *t); refaulting = 0; spin_unlock(&mm0.page_table_lock);
	} else {
		if (t && pte_present(*t) && !pte_needsync(*t) && !um_direct_pte(*t) && (!write || pte_write(*t))) { *t = pte_mkneedsync(*t); dirty_range = 1; }
		if (fault(a, write, 1, spins)) die("客户的访问被拒绝");
	}
	sync_one();
}
/* what: 0 读，1 写，2 执行 */
static void guest(unsigned long a, int what)
{
	int i = (a - GUEST) >> 12, sig; volatile int spins = 0; int sp; static char got[4096]; unsigned long pg = a & PAGE_MASK;

	for (;;) {
		if (what == 2 && !(hprot[i] & UM_PROT_EXEC)) { sp = spins; guest_fault(a, 0, 1, &sp); spins = sp; continue; }
		sig = sigsetjmp(jb, 1);
		if (!sig) {
			guest_on = 1; barrier();
			if (what == 1) *(volatile char *) a = truth(pg)[a & 4095];
			memcpy(got, (void *) pg, 4096);
			barrier(); guest_on = 0; break;
		}
		guest_on = 0; sp = spins + 1; if (sp > 40) die("客户的访问转圈：第 %d 页", i);
		if (sig == SIGBUS) { um_direct_guest_bus(a); if (dirty_range) sync_one(); }
		guest_fault(a, what == 1, 0, &sp); spins = sp;
	}
	if (memcmp(got, truth(pg), 4096)) die("读到错的内容：第 %d 页（文件 %d 第 %ld 页），%s", i, vma_lookup(&mm0, a)->vm_file->f_mapping->file, linear_page_index(vma_lookup(&mm0, a), pg), hstore[i] ? "从仓库" : "从页缓存");
	if (what == 2 && hstore[i] && um_ds_has_svc(got)) die("仓库里有系统调用指令的页给了执行");
	if (what == 1) { if (!anon_copy[i]) { anon_copy[i] = malloc(4096); memcpy(anon_copy[i], got, 4096); } *(int *) (anon_copy[i] + 8) = *(int *) (pg + 8) = rnd(1 << 30); }
}
static void kernel_read(unsigned long a)
{
	static char got[4096]; struct vm_area_struct *v; unsigned off = rnd(4096), n = 1 + rnd(4096 - off); unsigned long pg = a & PAGE_MASK, to = (unsigned long) got; int r;

	r = do_op_one_page(pg + off, n, 0, copy_chunk_from_user, 0, got);
	if (r < 0) die("copy_from_user：%d", r);
	if (memcmp(got, truth(pg) + off, n)) die("内核读到错的内容");
	sync_one();
}
static void gup(unsigned long a)
{
	int spins = 0; pte_t *t; struct page *p;

	for (a &= PAGE_MASK;;) {
		t = virt_to_pte(&mm0, a);
		if (t && pte_present(*t)) {
			if (!um_direct_pte(*t)) break;
			spin_lock(&mm0.page_table_lock); um_direct_gup(vma_lookup(&mm0, a), a, t); spin_unlock(&mm0.page_table_lock); dirty_range = 1;
		}
		if (fault(a, 0, 0, &spins)) die("gup");
		t = virt_to_pte(&mm0, a); if (t && pte_present(*t) && um_direct_pte(*t) && ++spins > 20) die("get_user_pages 总拿到没有 struct page 的页");
	}
	p = pfn_to_page(pte_pfn(*t)); if (!p->ref || memcmp(page_address(p), truth(a), 4096)) die("get_user_pages 拿到错的页");
	sync_one();
}
static void zap(unsigned long a, unsigned long e)	/* MADV_DONTNEED，munmap */
{
	spin_lock(&mm0.page_table_lock);
	for (; a < e; a += 4096) {
		pte_t *t = virt_to_pte(&mm0, a); int i = (a - GUEST) >> 12;
		if (t && pte_present(*t)) { if (!um_direct_pte(*t)) put_page(pfn_to_page(pte_pfn(*t))); ptep_get_and_clear(&mm0, a, t); }
		free(anon_copy[i]); anon_copy[i] = NULL;
	}
	spin_unlock(&mm0.page_table_lock); dirty_range = 1; sync_one();
}
static void check_ptes(void)
{
	for (int i = 0; i < GPAGES; i++) {
		unsigned long a = GUEST + i * 4096L; pte_t *t = virt_to_pte(&mm0, a); struct vm_area_struct *v = vma_lookup(&mm0, a);
		if (!t || !pte_present(*t)) continue;
		if (!v) die("第 %d 页不在任何 VMA 里，却有 PTE", i);
		if (um_direct_pte(*t)) { int f = v->vm_file->f_mapping->file;
			if (linear_page_index(v, a) >= (unsigned long) F_[f].npages) die("过了文件末尾还有仓库的 PTE");
			if (pte_pfn(*t) != UM_DIRECT_PFN + F_[f].store + linear_page_index(v, a)) die("第 %d 页的 PTE 指着仓库里别的页", i);
			if (anon_copy[i]) die("写过的页又成了仓库的"); if (pte_write(*t) || pte_dirty(*t)) die("仓库的 PTE 可写");
		}
	}
}

/* ---- 造仓库 ---- */
static char path[300]; static u8 first[2][4096]; static u8 *S; static size_t slen;
static void build(void)
{
	struct um_ds_header *h; struct um_ds_image *im; struct um_ds_file *f; u32 *crc; unsigned long tot = 0, at; int i, p, k;

	for (i = 0; i < NF; i++) tot += np[i];
	slen = 12288 + tot * 4096; S = aligned_alloc(4096, slen); memset(S, 0, slen);
	h = (void *) S; im = (void *) (S + 4096); f = (void *) (S + 4096 + 512); crc = (void *) (f + NF);
	memcpy(h->magic, "UMDSTORE", 8); h->version = 1; h->header_size = h->page_size = 4096; h->total_size = slen; h->image_count = 2; h->file_count = NF;
	h->image_off = 4096; h->file_off = 4096 + 512; h->crc_off = (u8 *) crc - S; h->page_count = tot; h->data_off = 12288;
	for (i = 0; i < 2; i++) { for (k = 0; k < 4096; k++) first[i][k] = rnd(256); im[i].fs_type = 1; im[i].flags = !i; im[i].first_file = i * 3; im[i].file_count = i ? 2 : 3; im[i].fs_size = 1 << 24; sha256(first[i], 4096, im[i].id); strcpy(im[i].name, i ? "weak" : "strong"); }
	for (i = 0, at = 3; i < NF; at += np[i++]) {
		F_[i].img = i >= 3; F_[i].npages = np[i]; F_[i].size = np[i] * 4096L - (i == 2 ? 0 : 100 * i + 7); F_[i].ino = 10 + i * 5; F_[i].crc = rnd(1UL << 32); F_[i].store = at;
		F_[i].data = aligned_alloc(4096, np[i] * 4096L);
		for (p = 0; p < np[i]; p++) { u32 *w = (u32 *) (F_[i].data + p * 4096L); for (k = 0; k < 1024; k++) w[k] = rnd(1UL << 28); if (p % 11 == 3) memset(w, 0, 4096); if (is_svc(i, p)) w[rnd(1000)] = 0xd4000001; }
		memset(F_[i].data + F_[i].size, 0, np[i] * 4096L - F_[i].size);
		F_[i].as = (struct address_space) { .file = i, .pg = calloc(np[i], 8), .n = np[i] }; F_[i].in = (struct inode) { F_[i].size, &F_[i].as, F_[i].crc }; F_[i].f = (struct file) { &F_[i].in, &F_[i].as, 1 };
		f[i].ino = F_[i].ino; f[i].size = F_[i].size; f[i].data_off = at * 4096; f[i].inode_crc = F_[i].crc; memcpy(S + at * 4096, F_[i].data, np[i] * 4096L);
	}
	for (i = 0; i < (int) tot; i++) crc[i] = um_ds_crc(S + 12288 + i * 4096L, 4096);
	h->image_crc = um_ds_crc(im, 512); h->file_crc = um_ds_crc(f, NF * 64); h->crc_crc = um_ds_crc(crc, tot * 4); h->header_crc = um_ds_crc(h, 4092);
}
/* 仓库里文件 f 第 p 页换内容；fix：校验和也跟着对 */
static void spoil(int f, int p, bool fix)
{
	struct um_ds_header *h = (void *) S; u32 *crc = (void *) (S + h->crc_off); unsigned long at = F_[f].store + p;
	S[at * 4096 + rnd(4096)] ^= 1 << rnd(8); if (fix) { crc[at - 3] = um_ds_crc(S + at * 4096, 4096); h->crc_crc = um_ds_crc(crc, h->page_count * 4); h->header_crc = um_ds_crc(h, 4092); }
}
/* 两个 weak 文件共用一段数据，其中一个在镜像里其实有几页（都是单数页）不同 */
static void share(void)
{
	struct um_ds_header *h = (void *) S; struct um_ds_file *fe = (void *) (S + h->file_off);
	memcpy(F_[4].data, F_[3].data, 90 * 4096L); F_[4].size = F_[4].in.size = 90 * 4096L; F_[4].store = F_[3].store; fe[4].size = F_[4].size; fe[4].data_off = fe[3].data_off;
	for (int i = 21; i < 90; i += 18) F_[4].data[i * 4096L + 77] ^= 1;
	h->file_crc = um_ds_crc(fe, NF * 64); h->header_crc = um_ds_crc(h, 4092);
}
static struct um_direct_mount *mnt[2];
static int inode_crc(struct inode *in, u32 *crc) { *crc = in->crc; return 0; }
static void do_mmap(int n, int f, int at_page, int off, int len, int flags)
{
	struct vm_area_desc d = { &F_[f].f, &F_[f].f, &plain_ops, NULL, flags | VM_READ | (flags & VM_WRITE ? VM_MAYWRITE : 0) };
	um_direct_mmap(&d, mnt[F_[f].img], F_[f].ino, inode_crc);
	vmas[n] = (struct vm_area_struct) { GUEST + at_page * 4096L, GUEST + (at_page + len) * 4096L, off, flags | VM_READ, PTE_R, &mm0, &F_[f].f, d.private_data, d.vm_ops, n };
}
static void start(int mode)
{
	struct sigaction sa = { .sa_sigaction = on_sig, .sa_flags = SA_SIGINFO | SA_NODEFER | SA_ONSTACK }; int fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600); char m[4] = { '0' + mode }; int x;
	static char alt[1 << 16]; stack_t st = { .ss_sp = alt, .ss_size = sizeof(alt) };

	if (fd < 0 || write(fd, S, slen) != (ssize_t) slen) die("写 %s：%m", path);
	close(fd); sigaltstack(&st, NULL); sigaction(SIGSEGV, &sa, NULL); sigaction(SIGBUS, &sa, NULL);
	physmem_size = NPHYS * 4096L; physmem_fd = memfd_create("phys", 0); if (ftruncate(physmem_fd, physmem_size)) die("memfd"); phys_va = mmap(NULL, physmem_size, PROT_READ | PROT_WRITE, MAP_SHARED, physmem_fd, 0);
	for (int i = NPHYS - 1; i > 0; i--) free_[nfree++] = i;
	if (mmap((void *) GUEST, GPAGES * 4096L, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE | MAP_NORESERVE, -1, 0) != (void *) GUEST) die("GUEST：%m");
	coldn = slen / 4096; cold = calloc(coldn, 1);
	um_direct_setup(m, &x); if (mode) um_direct_store_setup(path, &x); um_direct_early(); um_direct_init();
	if (mode && !um_direct_live()) die("好仓库没有开起来：%s", um_direct_off);
	for (int i = 0; i < 2; i++) { mnt[i] = um_direct_mount(1, first[i], 1 << 24, i ? "dm-1" : "dm-0"); if (mode && !mnt[i]) die("镜像没认出来"); }
	/* 紧挨着的、跨页表的、从文件中间开始的、私有可写的、只读数据的 */
	do_mmap(0, 0, 101, 0, 599, VM_EXEC); do_mmap(1, 1, 700, 0, 40, VM_EXEC); do_mmap(2, 0, 740, 600, 100, VM_WRITE);
	do_mmap(3, 3, 900, 0, 300, VM_EXEC); do_mmap(4, 4, 1200, 10, 80, 0); do_mmap(5, 2, 1530, 0, 5, 0);	/* 最后一个比文件长 */
}
static unsigned long any(struct vm_area_struct **v) { *v = &vmas[rnd(NV)]; return (*v)->vm_start + rnd(min_t(unsigned long, vma_pages(*v), F_[(*v)->vm_file->f_mapping->file].npages - (*v)->vm_pgoff)) * 4096; }

static void random_ops(int rounds, int cut_at)
{
	struct vm_area_struct *v; unsigned long a;

	for (int i = 0; i < rounds; i++) {
		int op = rnd(100); a = any(&v);
		if (i == cut_at) { int keep = rnd(coldn); if (truncate(path, keep * 4096L)) die("truncate"); trunc_done = 1; }
		if (op < 40) guest(a, 0);
		else if (op < 55) guest(a, v->vm_flags & VM_EXEC || (um_direct_mode == 1 && v == &vmas[5]) ? 2 : 0);	/* 没有 PROT_EXEC 也能执行：UML 从来如此 */
		else if (op < 63) guest(a, v->vm_flags & VM_WRITE ? 1 : 0);
		else if (op < 73) kernel_read(a);
		else if (op < 77) gup(a);
		else if (op < 83) { unsigned long n = min_t(unsigned long, 1 + rnd(200), (GUEST + GPAGES * 4096L - a) >> 12); cohost_unmap(NULL, a, n * 4096); }	/* 宿主映射丢了，PTE 还在 */
		else if (op < 88) zap(a, min(a + rnd(200) * 4096, v->vm_end));
		else if (op < 92) { int f = rnd(NF), p = rnd(F_[f].npages); struct page *pg = F_[f].as.pg[p]; if (pg && pg->ref == 1) { F_[f].as.pg[p] = NULL; put_page(pg); } }	/* 页缓存回收 */
		else if (op < 96) { unsigned long s = rnd(coldn), n = min(rnd(80), coldn - s); memset(cold + s, 1, n); }
		else if (op < 98) { disk_slow = rnd(3) ? 1 + rnd(4) : 200; }
		else if (op < 99) { um_direct_willneed(v, v->vm_start, v->vm_end); warm_some(); }
		else if (v->vm_flags & VM_EXEC) guest(a, 2);
		else {	/* mprotect：加上、去掉 PROT_EXEC；加上时仓库的 PTE 都要走（mm/mprotect.c） */
			if (vmas[4].vm_flags & VM_EXEC) vmas[4].vm_flags &= ~VM_EXEC;
			else { vmas[4].vm_flags |= VM_EXEC; spin_lock(&mm0.page_table_lock); for (a = vmas[4].vm_start; a < vmas[4].vm_end; a += 4096) { pte_t *t = virt_to_pte(&mm0, a); if (t && pte_present(*t) && um_direct_pte(*t)) ptep_get_and_clear(&mm0, a, t); } spin_unlock(&mm0.page_table_lock); dirty_range = 1; sync_one(); }
		}
		if (mm0.mmap_lock || mm0.page_table_lock || bh_off) die("锁没放");
		if (!(i % 16)) check_ptes();
	}
	check_ptes();
}
#define C(x) um_direct_cnt[x].c
static long host_vmas(void) { FILE *f = fopen("/proc/self/maps", "r"); char l[600]; long n = 0; unsigned long a; while (fgets(l, sizeof(l), f)) if (sscanf(l, "%lx", &a) == 1 && a - GUEST < GPAGES * 4096L && !strstr(l, "---p")) n++; fclose(f); return n; }

static void scenario(const char *s)
{
	int seed = atoi(strchr(s, ':') ? strchr(s, ':') + 1 : "1"), n = 6000;

	rngs = 1234567 + seed * 7919;
	build(); struct seq_file sf;
	if (!strncmp(s, "good", 4) || !strncmp(s, "mode1", 5)) {
		start(*s == 'g' ? 2 : 1); random_ops(n, -1);
		if (!C(UMD_PTES) || !C(UMD_REMAPS) || !C(UMD_COPIES) || !C(UMD_WAITS) || !C(UMD_COMPARED)) die("有路没走到");
		if (C(UMD_BADS) && um_direct_mode == 2) die("好仓库说坏"); if (*s == 'g' && !C(UMD_NO + UMD_SVC)) die("没碰到有系统调用的页");
		for (int i = 0; i < NV; i++) if (*s == 'g' && vmas[i].vm_ops != &um_direct_vm_ops) die("第 %d 个文件没走仓库", i);
	} else if (!strncmp(s, "noexec", 6)) {		/* um_direct=2，宿主不让执行：等于 1，并且说一声 */
		refuse_exec = 1; start(2); if (um_direct_mode != 1 || !strstr(said, "does not map the store executable (-13)")) die("宿主不让执行，没有退到 1"); random_ops(n, -1);
		if (!C(UMD_PTES)) die("只读的也不映射了");
	} else if (!strncmp(s, "bad", 3)) {		/* 数据坏了，校验和没跟着变 */
		for (int i = 0; i < 6; i++) { int f = rnd(NF); spoil(f, rnd(np[f]), false); }
		start(2); random_ops(n, -1); if (!C(UMD_BADS)) die("坏页没有发现");
	} else if (!strncmp(s, "weak", 4)) {		/* 镜像换了内容，前 4096 字节没变；校验和是对的 */
		for (int i = 0; i < 4; i++) { int f = 3 + rnd(2); spoil(f, rnd(np[f]), true); }
		if (seed % 2) share();
		start(2); random_ops(n, -1); if (!C(UMD_BADS)) die("内容不同没有发现");
	} else if (!strncmp(s, "stale", 5)) {		/* 同一个 inode 号，inode 不一样了；大小变了 */
		F_[0].in.crc ^= 1; spoil(0, 50, true); spoil(0, 620, true); F_[1].in.size -= 1; spoil(1, 3, true);
		start(2); random_ops(n, -1); if (vmas[0].vm_ops == &um_direct_vm_ops || vmas[1].vm_ops == &um_direct_vm_ops) die("inode 不对还用");
		if (vmas[5].vm_ops != &um_direct_vm_ops) die("别的文件也不用了");
	} else if (!strncmp(s, "trunc", 5)) {
		start(2); random_ops(n, 200 + rnd(3000)); if (sigs[0] + sigs[1] && !um_direct_dead) die("SIGBUS 之后还说仓库是好的");
		printf("     截短：客户 SIGBUS %d 次，内核 %d 次，%s\n", sigs[0], sigs[1], um_direct_dead ? "全部退回老路" : "没碰到截掉的部分");
	} else if (!strncmp(s, "nofa", 4)) { nofa = 1; start(2); random_ops(n, -1);
	} else if (!strncmp(s, "edge", 4)) {		/* 一步一步的几种边角 */
		unsigned long a; share(); start(2);
		for (a = vmas[0].vm_start; a < vmas[0].vm_end; a += 4096) guest(a, 2);
		zap(vmas[0].vm_start, vmas[0].vm_end); guest(GUEST + 500 * 4096, 2); check_ptes();	/* 都查过了：一段到页表末尾为止 */
		for (int k = 0; k < 2; k++) for (a = vmas[3].vm_start; a < vmas[3].vm_end; a += 4096) guest(a, 0);
		for (int k = 0; k < 2; k++) for (a = vmas[4].vm_start; a < vmas[4].vm_end; a += 4096) guest(a, 0);
		a = vmas[2].vm_start + 6 * 4096; guest(a, 0); if (!hstore[(a - GUEST) / 4096]) die("没从仓库映射");
		if (truncate(path, (F_[0].store + 603) * 4096L)) die("truncate"); guest(a, 1);	/* 映射着的页，文件截短，然后写 */
		guest(a, 0); if (!um_direct_dead) die("抄了读不到的页");
	} else if (!strncmp(s, "budget", 6)) {		/* 一次缺页最多查 128 页；取够了就停，下一次接着 */
		start(2); guest(vmas[0].vm_start + 300 * 4096, 0); if (C(UMD_CHECKED) > UMD_BUDGET + 1 || C(UMD_CHECKED) < 30) die("一次缺页查了 %ld 页", C(UMD_CHECKED));
	} else if (!strncmp(s, "count", 5)) {		/* 三个文件从头到尾用一遍，老路和新路各要多少映射 */
		int m = s[5] - '0'; static const int vs[] = { 0, 1, 5 };
		start(m); for (int f = 0; f < 3; f++) for (int p = 0; p < np[f]; p++) if (!m) cache(f, p, true);
		/* 老路：页缓存的页打乱了放，一段都合不成；手机上 v160 是平均不到 2 页一条 */
		if (!m) for (int f = 0; f < 3; f++) for (int p = 0; p + 1 < np[f]; p += 2) { int q = rnd(np[f]); struct page *t = F_[f].as.pg[p]; memcpy(page_address(t), F_[f].data + q * 4096L, 4096); memcpy(page_address(F_[f].as.pg[q]), F_[f].data + p * 4096L, 4096); F_[f].as.pg[p] = F_[f].as.pg[q]; F_[f].as.pg[q] = t; }
		int np_ = 0; for (int i = 0; i < 3; i++) for (unsigned long a = vmas[vs[i]].vm_start; a < vmas[vs[i]].vm_start + min(vma_pages(&vmas[vs[i]]), np[vs[i] == 5 ? 2 : vs[i]]) * 4096; a += 4096, np_++) guest(a, vmas[vs[i]].vm_flags & VM_EXEC ? 2 : 0);
		printf("     um_direct=%d：%d 页，宿主 mmap %ld 次，留下映射 %ld 条，用掉客户内存 %d 页\n", m, np_, maps_done, host_vmas(), NPHYS - 1 - (int) nfree);
		if (m && (host_vmas() > 60 || (m == 2 && maps_done > 60))) die("映射没有合成段");
	} else die("没有情形 %s", s);
	/* 说过坏的文件、镜像：没有坏的页也不再从仓库来 */
	for (int i = 0; i < NV; i++) {
		struct um_direct_file *f = vmas[i].vm_private_data;
		if (!f || (f->state == UMD_FILE_OK && !f->m->off)) continue;
		zap(vmas[i].vm_start, vmas[i].vm_end);
		for (int k = 0; k < 3; k++) { memset(cold, 0, coldn); guest(vmas[i].vm_start + k * 4096, 0); if (hstore[(vmas[i].vm_start - GUEST) / 4096 + k]) die("已经说坏了，还从仓库映射"); }
	}
	um_direct_show(&sf, ""); um_direct_umount(mnt[0]); um_direct_umount(mnt[1]);
}

int main(int c, char **v)
{
	snprintf(path, sizeof(path), "%s/store.%d", v[1], getpid());
	for (int i = 2; i < c; i++) {
		int st; pid_t p;
		fflush(stdout); p = fork();
		if (!p) { alarm(40); scenario(v[i]); fflush(stdout); _exit(0); }
		waitpid(p, &st, 0); unlink(path);
		if (st) { printf("FAIL: 情形 %s（%d）\n", v[i], st); return 1; }
	}
	printf("ok   映射：%d 种情形\n", c - 2);
	return 0;
}
