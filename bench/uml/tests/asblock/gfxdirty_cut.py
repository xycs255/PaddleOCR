"""gfxdirty_cut.py <kernel tree> <out dir> [mutation]: the code gfxdirty_test.c runs, as it is in the tree, or broken in one place."""
import re, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
F = {n: open(K + '/' + p).read() for n, p in dict(pipe='arch/um/drivers/goldfish_pipe_kern.c', tlb='arch/um/kernel/tlb.c', pgt='arch/um/include/asm/pgtable.h',
     init='arch/um/kernel/mem.c', memory='mm/memory.c', vmalloc='mm/vmalloc.c', wb='mm/page-writeback.c', flags='include/linux/page-flags.h', gfas='arch/um/include/asm/um_gfas.h').items()}
WR = '(vma->vm_flags & (VM_SHARED | VM_WRITE)) == (VM_SHARED | VM_WRITE)'
MUT = {
 'prot_stays':      ('pipe', '			vma->vm_page_prot = prot;\n', ''),
 'prot_stays_err':  ('pipe', '			vma->vm_page_prot = prot;\n', '			if (!err)\n				vma->vm_page_prot = prot;\n'),
 'private_too':     ('pipe', WR, '!!(vma->vm_flags & VM_WRITE)'),
 'readonly_too':    ('pipe', WR, '!!(vma->vm_flags & VM_SHARED)'),
 'rights_for_all':  ('pipe', '			if (dirty)\n				vma->vm_page_prot = __pgprot(pgprot_val(prot) | _PAGE_DIRTY);\n', '			vma->vm_page_prot = __pgprot(pgprot_val(prot) | _PAGE_DIRTY | _PAGE_RW);\n'),
 'no_switch':       ('pipe', 'writable && READ_ONCE(um_gfas_dirty)', 'writable'),
 'never':           ('pipe', 'writable && READ_ONCE(um_gfas_dirty)', 'false'),
 'not_young':       ('pipe', 'pgprot_val(prot) | _PAGE_DIRTY', '(pgprot_val(prot) & ~_PAGE_ACCESSED) | _PAGE_DIRTY'),
 'from_block_start': ('pipe', '(offset - b->offset) >> PAGE_SHIFT);\n			vma', '0);\n			vma'),
 'past_the_end':    ('pipe', 'offset + len <= b->offset + b->size) {\n			/*', 'offset < b->offset + b->size) {\n			/*'),
 'counts_failures': ('pipe', '	if (!err && writable) {', '	if (writable) {'),
 'counts_all_dirty': ('pipe', '		if (dirty)\n			atomic64_add(', '		if (1)\n			atomic64_add('),
 'reset_goes_back': ('pipe', '		WRITE_ONCE(gf_maps_from[i], atomic64_read(&gf_maps[i]));\n', '		atomic64_set(&gf_maps[i], 0);\n'),
 # what the rest rests on: the test has to see these change, too
 'clean_is_writable': ('tlb', '			} else if (!pte_dirty(val))\n				w = 0;\n', '			}\n'),
 'free_checks_dirty': ('flags', '	(1UL << PG_lru		| 1UL << PG_locked	|', '	(1UL << PG_dirty | 1UL << PG_lru		| 1UL << PG_locked	|'),
 'child_dirty':     ('memory', '	if (src_vma->vm_flags & VM_SHARED)\n		pte = pte_mkclean(pte);\n', ''),
}
if M:
    v, a, b = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
def cut(n, a, b):
    s = F[n]; assert a in s, (n, a); i = s.index(a); return s[i:s.index(b, i + 1)]
def fn(n, first):       # a function, up to the } in the first column
    m = re.search('^' + first, F[n], re.M); assert m, (n, first); return F[n][m.start():F[n].index('\n}\n', m.start()) + 3]
W = lambda f, *p: open(O + '/' + f, 'w').write('\n'.join(p) + '\n')
W('pgt.inc', cut('pgt', '#define _PAGE_PRESENT', '#if CONFIG_PGTABLE_LEVELS'), cut('pgt', '#define _PAGE_TABLE', '/*'), cut('pgt', '#define pte_clear(', '#define pmd_none('),
  cut('pgt', '#define pte_present', '#define PFN_PTE_SHIFT'), cut('pgt', '#define PFN_PTE_SHIFT', '/*\n * cohost_sync=1'),
  cut('pgt', 'static inline pte_t ptep_get_and_clear(struct', '/* full:'), fn('pgt', r'static inline pte_t pfn_pte\('), fn('pgt', r'static inline pte_t pte_modify\('))
W('prot.inc', cut('init', 'static const pgprot_t protection_map', '};') + '};')
W('flags.inc', cut('flags', 'enum pageflags {', '#ifndef __GENERATING_BOUNDS_H'), cut('flags', '#define PAGE_FLAGS_CHECK_AT_FREE', '\n\n'))
W('mm.inc', fn('wb', r'bool noop_dirty_folio\('), fn('memory', r'static int validate_page_before_insert\('), fn('memory', r'static int insert_page_into_pte_locked\('),
  fn('memory', r'static int insert_page\('), fn('memory', r'int vm_insert_page\('), fn('vmalloc', r'int remap_vmalloc_range_partial\('), fn('vmalloc', r'int remap_vmalloc_range\('),
  fn('memory', r'static __always_inline void __copy_present_ptes\('), fn('memory', r'static __always_inline void zap_present_folio_ptes\('))
W('tlb.inc', cut('tlb', 'struct vm_ops {', '};') + '};', fn('tlb', r'static int pte_host_prot\('), fn('tlb', r'static unsigned int pte_run\('),
  'static bool pte_todo(struct vm_ops *o, pte_t v) { return pte_needsync(v); }',
  cut('tlb', '#define SYNC_PAUSE', 'struct um_sync_stats um_sync_stats;'), fn('tlb', r'static inline bool sync_due\('), fn('tlb', r'static inline int sync_failed\('),
  fn('tlb', r'static inline int update_pte_range\('))
W('pipe.inc', cut('pipe', 'struct goldfish_address_space_allocate_block {', '};') + '};', cut('pipe', '#define GF_AS_PHYS_BASE', '/* The block that holds all of offset'),
  cut('pipe', 'static int gfas_open(', 'static long gfas_ping('), cut('pipe', 'static int um_gfas_dirty', 'static int gfas_mmap('), fn('pipe', r'static int gfas_mmap\('))
W('stats.inc', cut('gfas', 'enum um_gfas_cnt', '\n'), cut('pipe', 'struct gf_hist {', 'static const u64 gf_fine'), 'static struct gf_hist gf_h_rx, gf_h_wake, gf_h_read, gf_h_tx;', cut('pipe', 'static atomic64_t gf_eagain;', 'static const struct proc_ops gf_stats_ops'))
if not M: W('muts', *MUT)
