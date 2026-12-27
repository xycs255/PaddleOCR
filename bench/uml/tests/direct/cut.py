#!/usr/bin/env python3
# cut.py <内核树> <输出目录> [弄坏的名字]：把 um_direct 的真代码原样拿出来（只去掉 #include）给 *_test.c 用。
# 弄坏的名字：改一处（MUT），测试必须发现。
import re, sys
sys.dont_write_bytecode = True
K, O = sys.argv[1:3]
M = sys.argv[3] if len(sys.argv) > 3 else ''
rd = lambda p: open(K + '/' + p).read()
F = {n: rd(p) for n, p in dict(store='arch/um/include/asm/um_direct_store.h', direct='arch/um/kernel/direct.c',
     mm='mm/um_direct.c', hdr='arch/um/include/asm/um_direct.h', lhdr='include/linux/um_direct.h', tlb='arch/um/kernel/tlb.c',
     phys='arch/um/kernel/physmem.c', ua='arch/um/kernel/skas/uaccess.c', pgt='arch/um/include/asm/pgtable.h').items()}
MUT = {
 # 仓库的检查（store_test）
 's_header_crc': ('store', 'if (um_ds_crc(h, sizeof(*h) - 4) != le32_to_cpu(h->header_crc))', 'if (0)'),
 's_image_crc': ('store', 'if (um_ds_crc(im, images * sizeof(*im)) != le32_to_cpu(h->image_crc))', 'if (0)'),
 's_page_crcs': ('store', 'if (um_ds_crc(base + le64_to_cpu(h->crc_off), le64_to_cpu(h->page_count) * 4) !=\n	    le32_to_cpu(h->crc_crc))', 'if (0)'),
 's_past_end': ('store', '|| size > end - off)', ')'),
 's_order': ('store', 'if (j > at && ', 'if (0 && '),
 's_two_alike': ('store', '		if (found >= 0)\n			return -2;\n', ''),
 's_svc_last': ('store', 'i < UM_DS_PAGE / 4', 'i < UM_DS_PAGE / 4 - 1'),
 # 内容不许错（map_test）
 'no_page_crc': ('direct', '		st |= PG_BAD;\n', '		;\n'),
 'no_compare': ('direct', 'if (!memcmp(p, store_page(f->page + at), PAGE_SIZE))', 'if (1)'),
 'weak_as_strong': ('direct', 'm->weak = um_direct_check || !(le32_to_cpu(im->flags) & UM_DS_STRONG);', 'm->weak = 0;'),
 'same_other_page': ('direct', 'test_bit(f->base + at, f->m->same)', 'test_bit(f->base + (at & ~1UL), f->m->same)'),
 'same_by_data': ('direct', '		to->base = pages;\n', '		to->base = to->page - ds_data;\n'),
 'no_inode_crc': ('direct', '			if (crc != f->inode_crc)\n', '			if (0)\n'),
 'no_inode_size': ('direct', 'if (i_size_read(inode) != f->size)', 'if (0)'),
 'off_ignored': ('direct', 'return um_direct_live() && !READ_ONCE(f->m->off) && READ_ONCE(f->state) == UMD_FILE_OK;', 'return um_direct_live();'),
 'past_eof': ('direct', '	hi = min_t(pgoff_t, hi, f->npages);\n', '	hi = min_t(pgoff_t, hi, f->npages + 1);\n'),
 'pte_next_page': ('mm', '			      first + a, vma->vm_page_prot);', '			      first + a + 1, vma->vm_page_prot);'),
 'over_private': ('mm', 'b < n && pte_none(ptep_get(ptep + b))', 'b < n'),
 'over_private_down': ('mm', 'a > 0 && pte_none(ptep_get(ptep + a - 1))', 'a > 0'),
 'past_vma': ('mm', 'hi = min(vma->vm_pgoff + vma_pages(vma),', 'hi = min(vma->vm_pgoff + vma_pages(vma) + 9,'),
 'before_vma': ('mm', 'lo = max(vma->vm_pgoff, table)', 'lo = max(0UL, table)'),
 'past_table': ('mm', 'at + PTRS_PER_PTE - pte_index(vmf->address));', 'at + PTRS_PER_PTE);'),
 'cow_other': ('mm', 'UM_DIRECT_PFN + f->page + vmf->pgoff)', 'UM_DIRECT_PFN + f->page)'),
 # 执行：有系统调用的页、um_direct=1
 'svc_mapped': ('direct', 'if (unlikely((st & PG_SVC) && exec))', 'if (0)'),
 'mode1_exec': ('mm', '(um_direct_mode >= 2 || !(vma->vm_flags & VM_EXEC)) &&', ''),
 'mode1_prot': ('hdr', '(um_direct_mode >= 2 ? ~0 : ~x)', '~0'),
 'exec_refused': ('direct', '		if (ds_no_exec)\n			um_direct_mode = 1;\n', ''),
 'exec_loops': ('direct', '	if (!um_direct_drop(mm, addr))\n		return;\n	mmap_read_lock(mm);', '	return;\n	mmap_read_lock(mm);'),
 # 谁要 struct page
 'gup_direct': ('mm', '(vmf->flags & FAULT_FLAG_USER) && vma_wants(vmf->vma)) {\n		ret = direct_map', 'vma_wants(vmf->vma)) {\n		ret = direct_map'),
 'gup_stays': ('mm', '	ptep_clear_flush(vma, address, ptep);\n	um_direct_count(UMD_UNMAPS, 1);\n', '	um_direct_count(UMD_UNMAPS, 1);\n'),
 # 宿主读不了（SIGBUS）
 'bus_no_cover': ('direct', '	return !os_direct_cover(addr);', '	return 1;'),
 'bus_copy': ('direct', '	copy_page(to, um_direct_kaddr(pfn));\n	barrier();\n	return um_direct_live();', '	copy_page(to, um_direct_kaddr(pfn));\n	barrier();\n	return true;'),
 'bus_guest_keeps': ('direct', 'if (um_direct_pfn(pfn) && um_direct_drop(mm, addr))', 'if (0)'),
 'bus_uaccess': ('ua', 'if (likely(um_direct_touch(pfn))) {', 'if (um_direct_touch(pfn) || 1) {'),
 'bus_wp_loops': ('mm', '			ptep_clear_flush(vmf->vma, vmf->address, ptep);\n', '			;\n'),
 # 不等着磁盘
 'cold_mapped': ('direct', 'if (!(vec_at[at - chunk] & 1)) {', 'if (0) {'),
 'cold_around': ('direct', 'if (!(vec[b % UMD_CHUNK] & 1) || page_ok', 'if (page_ok'),
 'cold_below': ('direct', 'if (!(vec[(a - 1) % UMD_CHUNK] & 1) ||', 'if ('),
 'cold_lock_held': ('mm', '			um_direct_wait(f, vmf->pgoff);\n			fput(fpin);\n			return VM_FAULT_RETRY;', '			um_direct_wait(f, vmf->pgoff);\n			fput(fpin);\n			return VM_FAULT_NOPAGE;'),
 'vma_after_unlock': ('mm', 'um_direct_wait(f, vmf->pgoff);', 'um_direct_wait(vma->vm_private_data, vmf->pgoff);'),
 # 给宿主的映射
 'run_any': ('tlb', 'while (n < max && pte_val(READ_ONCE(pte[n])) == pte_val(val) + n * PAGE_SIZE &&\n', 'while (n < max && pte_present(READ_ONCE(pte[n])) &&\n'),
 'run_one': ('tlb', '	unsigned int n = 1, max = (end - addr + PAGE_SIZE - 1) >> PAGE_SHIFT;\n\n	/* the last page', '	unsigned int n = 1, max = 1;\n\n	/* the last page'),
 'run_marks': ('tlb', 'direct ? __pte(pte_val(val) + i * PAGE_SIZE) :', 'direct ? val :'),
 'refault_off': ('tlb', '		val = __pte(pte_val(val) - PAGE_SIZE);\n		page -= PAGE_SIZE;\n', '		page -= PAGE_SIZE;\n'),
 'refault_vma': ('tlb', 'unsigned long hi = min(vma->vm_end, (page & PMD_MASK) + PMD_SIZE);\n	unsigned int n = direct_run', 'unsigned long hi = (page & PMD_MASK) + PMD_SIZE;\n	unsigned int n = 1 + direct_run'),
 'phys_header': ('phys', '*offset_out = phys - UM_DIRECT_PHYS;', '*offset_out = phys - UM_DIRECT_PHYS + PAGE_SIZE;'),
}
if M:
    v, a, b = MUT[M]
    assert F[v].count(a) == 1, (M, F[v].count(a))
    F[v] = F[v].replace(a, b)
strip = lambda s: re.sub(r'^#include.*$', '', s, flags=re.M)
def cut(n, a, b):
    s = F[n]; assert a in s, (n, a); i = s.index(a); return s[i:s.index(b, i + 1)]
def fn(n, first):              # 一个函数，到行首的 }
    s = F[n]; m = re.search('^' + first, s, re.M); assert m, (n, first)
    return s[m.start():s.index('\n}\n', m.start()) + 3]
w = lambda n, *s: open(O + '/' + n, 'w').write('\n'.join(s))
w('store.inc', strip(F['store']))
w('hdr.inc', strip(F['lhdr']), strip(F['hdr']))
w('direct.inc', strip(F['direct']))
w('mm.inc', strip(F['mm']))
w('pgt.inc', strip(cut('pgt', '#define _PAGE_PRESENT', '#if CONFIG_PGTABLE_LEVELS')), cut('pgt', '#define _PAGE_TABLE', '#define _PAGE_CHG_MASK'),
  cut('pgt', '#define pte_clear(', '#define pmd_none'), cut('pgt', '#define pte_present', '#define PFN_PTE_SHIFT'),
  cut('pgt', 'static inline void set_ptes', '/*\n * cohost_sync=1: a present PTE'), fn('pgt', 'static inline int pte_same'), fn('pgt', r'static inline pte_t pfn_pte'))
w('os.inc', rd('arch/um/os-Linux/direct.c'))
w('phys.inc', fn('phys', r'int phys_mapping\('))
w('tlb.inc', cut('tlb', 'struct vm_ops {', 'static int kern_map('), fn('tlb', r'static int pte_host_prot\('),
  '#define UM_TLB_BATCH_MAX 32\n', cut('tlb', 'static unsigned long cohost_phys_of(', '/*\n * A marked entry above the PTEs'),
  fn('tlb', r'static bool direct_refault\('))
w('ua.inc', cut('ua', '#define UACCESS_ROUNDS', '/*\n * op on each page'), fn('ua', r'static long buffer_op\('), fn('ua', 'static int copy_chunk_from_user'))
if not M:
    w('muts', '\n'.join(MUT))
