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
     phys='arch/um/kernel/physmem.c', ua='arch/um/kernel/skas/uaccess.c', pgt='arch/um/include/asm/pgtable.h',
     # 通用 mm、文件系统、同址代码里挂的钩子
     memory='mm/memory.c', mprotect='mm/mprotect.c', gup='mm/gup.c', vmscan='mm/vmscan.c', mincore='mm/mincore.c', madvise='mm/madvise.c',
     erofs='fs/erofs/data.c', erofss='fs/erofs/super.c', erofsh='fs/erofs/internal.h', ext4='fs/ext4/super.c', ext4f='fs/ext4/file.c',
     cohost='arch/um/kernel/cohost.c', svc='arch/um/kernel/cohost_svc.c', trap='arch/um/kernel/trap.c', oscoh='arch/um/os-Linux/cohost.c').items()}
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
 'no_compare': ('direct', 'if (!memcmp(p, s, len) && um_ds_zero(s + len, PAGE_SIZE - len))', 'if (1)'),
 'tail_compared': ('direct', '!memcmp(p, s, len) && um_ds_zero(s + len, PAGE_SIZE - len)', '!memcmp(p, s, PAGE_SIZE)'),
 'tail_ignored': ('direct', ' && um_ds_zero(s + len, PAGE_SIZE - len)', ''),
 'strong_first': ('direct', '		if (!f->m->weak && !(st & PG_BAD) && page_compare(f, mapping, at) == UMD_OFF)\n			return UMD_OFF;\n', ''),
 'strong_seen': ('mm', '	if (ret & VM_FAULT_LOCKED)\n		um_direct_seen(f, vma->vm_file->f_mapping, vmf->pgoff);\n', ''),
 'seen_cold': ('direct', '	if (vec & 1)\n		page_compare(f, mapping, at);', '	page_compare(f, mapping, at);'),
 # 头和表是自己的一份，不等着磁盘
 'tables_mapped': ('direct', '	ds = tables;\n', '	ds = (const void *) um_direct_kmap;\n'),
 'tables_changed': ('direct', 'READ_ONCE(um_direct_dead) || memcmp(tables, &ds_head, sizeof(ds_head))', '0'),
 'weak_as_strong': ('direct', 'm->weak = um_direct_check || !(le32_to_cpu(im->flags) & UM_DS_STRONG);', 'm->weak = 0;'),
 'same_other_page': ('direct', 'f->m->weak && !test_bit(f->base + at, f->m->same)', 'f->m->weak && !test_bit(f->base + (at & ~1UL), f->m->same)'),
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
 # 预读：不拿着 mmap 锁，宿主截掉的也要读到
 'willneed_lock': ('madvise', '	mmap_read_unlock(mm);\n	if (direct)\n		um_direct_prefetch(direct, offset >> PAGE_SHIFT, (end - start) >> PAGE_SHIFT);\n	else\n', '	if (direct)\n		um_direct_prefetch(direct, offset >> PAGE_SHIFT, (end - start) >> PAGE_SHIFT);\n	mmap_read_unlock(mm);\n	if (!direct)\n'),
 'willneed_cut': ('hdr', '#define UMD_RA_PIECE	32UL', '#define UMD_RA_PIECE	512UL'),
 'willneed_hook': ('madvise', 'direct = um_direct_willneed(vma);', 'direct = NULL;'),
 'willneed_weak': ('mm', 'um_direct_good(f) && !um_direct_is_weak(f) ? f : NULL', 'um_direct_good(f) ? f : NULL'),
 'populate_hook': ('gup', '	if (um_direct_populate(vma, start, end, locked))\n		return nr_pages;\n', ''),
 'populate_lock': ('mm', '	mmap_read_unlock(vma->vm_mm);\n	*locked = 0;\n	um_direct_prefetch(f, at, (end - start) >> PAGE_SHIFT);\n', '	um_direct_prefetch(f, at, (end - start) >> PAGE_SHIFT);\n	mmap_read_unlock(vma->vm_mm);\n	*locked = 0;\n'),
 'populate_null': ('mm', 'if (!locked || (vma->vm_flags & VM_WRITE))', 'int dummy; if (!locked) locked = &dummy; if (vma->vm_flags & VM_WRITE)'),
 'populate_said': ('mm', '	*locked = 0;\n', ''),
 'populate_vma': ('mm', '	um_direct_prefetch(f, at, (end - start) >> PAGE_SHIFT);\n', '	um_direct_prefetch(vma->vm_private_data, at, (end - start) >> PAGE_SHIFT);\n'),
 # 通用 mm 里的钩子，一处一处拿掉
 'hook_fork': ('memory', '		if (um_direct_pte(ptent)) {\n			/* the child faults it in again, with all around it */\n			progress++;\n			continue;\n		}\n', ''),
 'hook_normal': ('memory', '		if (um_direct_pfn(pfn))\n			return NULL;\n', ''),
 'hook_wp': ('memory', '	if (um_direct_pte(vmf->orig_pte))\n		return um_direct_wp_copy(dst, vmf) ? 0 : -EAGAIN;\n', ''),
 'hook_wp_ok': ('memory', 'um_direct_wp_copy(dst, vmf) ? 0 : -EAGAIN', 'um_direct_wp_copy(dst, vmf) ? 0 : 0'),
 'hook_mprotect': ('mprotect', 'if (um_direct_pte(oldpte) && (vma->vm_flags & VM_EXEC)) {', 'if (0) {'),
 'hook_mprotect_flush': ('mprotect', '				tlb_flush_pte_range(tlb, addr, PAGE_SIZE);\n				pages++;\n				continue;', '				pages++;\n				continue;'),
 'hook_gup': ('gup', 'if (um_direct_pte(pte) && (flags & (FOLL_GET | FOLL_PIN))) {', 'if (0) {'),
 'hook_vmscan': ('vmscan', ' || um_direct_pfn(pfn))', ')'),
 'hook_mincore': ('mincore', '		um_direct_mincore(vma, pgoff - nr, nr, vec);\n', ''),
 'hook_mincore_at': ('mincore', 'um_direct_mincore(vma, pgoff - nr, nr, vec);', 'um_direct_mincore(vma, pgoff, nr, vec);'),
 'mincore_eof': ('mm', 'for (; nr && pgoff < f->npages; nr', 'for (; nr; nr'),
 # 同址代码里的
 'hook_kfault': ('oscoh', '		if (sig == SIGBUS && um_direct_kernel_bus(addr))\n			return 0;\n', ''),
 'hook_relay': ('trap', '		if (sig == SIGBUS && um_direct_kernel_bus((unsigned long) si->si_addr))\n			return;\n', ''),
 'hook_guest': ('oscoh', '		if (sig == SIGBUS)\n			um_direct_guest_bus((unsigned long) si->si_addr);\n', ''),
 'hook_exec': ('cohost', '		um_direct_exec_fault(current->mm, addr);\n', '		;\n'),
 'hook_refault': ('tlb', '	if (um_direct_pte(val) && !pte_needsync(val) && pte_young(val)) {', '	if (0) {'),
 'hook_svc': ('svc', '	} else if (um_direct_pte(*pte)) {', '	} else if (0) {'),
 # 文件系统的挂接（store_test）
 's_erofs_crc_long': ('erofs', 'min_t(unsigned int, len - done, sb->s_blocksize - erofs_blkoff(sb, at + done))', 'len - done'),
 's_erofs_crc_64': ('erofs', 'unsigned int len = EROFS_I(inode)->inode_isize, done, n;', 'unsigned int len = 32, done, n;'),
 's_erofs_err': ('erofs', 'int err = erofs_file_mmap_prepare(desc);\n\n	if (!err)', 'int err = erofs_file_mmap_prepare(desc);\n\n	if (1)'),
 's_erofs_nid': ('erofs', 'EROFS_I_SB(inode)->um_direct, EROFS_I(inode)->nid,', 'EROFS_I_SB(inode)->um_direct, inode->i_ino,'),
 's_erofs_devs': ('erofss', '\n	    sbi->devs->extra_devices ||', ''),
 's_erofs_size': ('erofss', 'sbi->dif0.blocks << sbi->blkszbits', 'sbi->dif0.blocks'),
 's_ext4_rw': ('ext4', '	    !sb_rdonly(sb) || !bdev_read_only(sb->s_bdev))', '	    !sb_rdonly(sb))'),
 's_ext4_ro_mount': ('ext4', '	    !sb_rdonly(sb) || !bdev_read_only(sb->s_bdev))', '	    !bdev_read_only(sb->s_bdev))'),
 's_ext4_mmap': ('ext4f', 'if (sb_rdonly(inode->i_sb) && bdev_read_only(inode->i_sb->s_bdev))\n			um_direct_mmap', 'if (1)\n			um_direct_mmap'),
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
w('pgt.inc', strip(cut('pgt', '#define _PAGE_PRESENT', '#if CONFIG_PGTABLE_LEVELS')), cut('pgt', '#define _PAGE_TABLE', '#define __PAGE_KERNEL_EXEC'),
  cut('pgt', '#define pte_clear(', '#define pmd_none'), cut('pgt', '#define pte_present', '#define PFN_PTE_SHIFT'),
  cut('pgt', 'static inline void set_ptes', '/*\n * cohost_sync=1: a present PTE'), fn('pgt', 'static inline int pte_same'), fn('pgt', r'static inline pte_t pfn_pte'), fn('pgt', r'static inline pte_t pte_modify'))
w('os.inc', rd('arch/um/os-Linux/direct.c'))
w('phys.inc', fn('phys', r'int phys_mapping\('))
w('tlb.inc', cut('tlb', 'struct vm_ops {', 'static int kern_map('), fn('tlb', r'static int pte_host_prot\('),
  '#define UM_TLB_BATCH_MAX 32\n', cut('tlb', 'static unsigned long cohost_phys_of(', '/*\n * A marked entry above the PTEs'),
  fn('tlb', r'static bool direct_refault\('))
w('ua.inc', cut('ua', '#define UACCESS_ROUNDS', '/*\n * op on each page'), fn('ua', r'static long buffer_op\('), fn('ua', 'static int copy_chunk_from_user'))
# 通用 mm 里的：整个函数，一个字不改
w('gen.inc', fn('memory', r'static inline struct page \*__vm_normal_page\('), fn('memory', r'struct page \*vm_normal_page\('),
  fn('memory', r'static __always_inline void __copy_present_ptes\('), fn('memory', r'static inline int\ncopy_present_ptes\('), fn('memory', r'static int\ncopy_pte_range\('),
  fn('memory', r'static inline int __wp_page_copy_user\('), fn('mprotect', r'static long change_pte_range\('),
  fn('gup', r'static int follow_pfn_pte\('), fn('gup', r'static inline bool can_follow_write_pte\('), fn('gup', r'static struct page \*follow_page_pte\('), fn('gup', r'long populate_vma_page_range\('),
  fn('vmscan', r'static unsigned long get_pte_pfn\('), fn('mincore', r'static unsigned char mincore_page\('), fn('mincore', r'static int __mincore_unmapped_range\('),
  fn('madvise', r'static void mark_mmap_lock_dropped\('), fn('madvise', r'static long madvise_willneed\('))
# 同址代码里的只是大函数中间的几行：把那几行包成一个小函数
def blk(n, first):             # 这个函数里 #ifdef CONFIG_UML_DIRECT 的那一段
    m = re.findall(r'#ifdef CONFIG_UML_DIRECT\n(.*?)#endif\n', fn(n, first), re.S); assert len(m) == 1, (n, first); return m[0]
def mid(n, first, a, b):       # 这个函数里从 a 到 b 之前
    s = fn(n, first); assert s.count(a) == 1, (n, a); i = s.index(a); return s[i:s.index(b, i + 1)]
w('hook.inc', 'static int hook_kfault(int sig, unsigned long addr)\n{\n%s	return -1;\n}\n' % blk('oscoh', r'static __attribute__\(\(__noinline__\)\) int\ncohost_kernel_fault\('),
  'static void hook_relay(int sig, siginfo_t *si, int *crash)\n{\n%s	*crash = 1;\n}\n' % blk('trap', r'void relay_signal\('),
  'static void hook_guest(int sig, siginfo_t *si)\n{\n%s}\n' % blk('oscoh', r'(static .*\n)?cohost_fault_entry\('),
  'static void hook_exec(unsigned long addr, unsigned long ip, int is_write)\n{\n%s}\n' % mid('cohost', r'int cohost_exec_fault\(', '	if (unlikely(um_direct_mode == 1)', '	err = '),
  'static int hook_refault(struct mm_struct *mm, struct vm_area_struct *vma, unsigned long page, pte_t *ptep, pte_t val)\n{\n	struct { pte_t *ptep; } a = { ptep }; int at = 0, ok = 0;\n%s	return -1;\nunlock:\n	return ok;\n}\n' %
  mid('tlb', r'bool um_cohost_map_fault\(', '	if (0) {' if M == 'hook_refault' else '	if (um_direct_pte(val)', '	/* mapped for this very access once'),
  'static struct page *hook_svc(struct mm_struct *mm, struct vm_area_struct *vma, unsigned long va, pte_t *pte)\n{\n	struct page *page = NULL; int ret;\n%s	return page;\n}\n' % mid('svc', r'static int svc_rewrite\(', '	if (!pte_present(*pte)) {', '	pte_unmap_unlock('))
w('fs.inc', cut('erofsh', '#define erofs_blknr(', '#define erofs_blkoff(') + '#define erofs_blkoff(sb, pos)	((pos) & ((sb)->s_blocksize - 1))', re.search(r'#define erofs_pos\(.*', F['erofsh']).group(0),
  fn('erofsh', r'static inline bool erofs_inode_in_metabox\('), fn('erofsh', r'static inline erofs_off_t erofs_iloc\('),
  fn('erofs', r'static int erofs_um_direct_crc\('), fn('erofs', r'static int erofs_um_direct_mmap_prepare\('), fn('erofss', r'static void erofs_um_direct_mount\('), fn('ext4', r'static void ext4_um_direct_mount\('),
  'static void ext4_mmap(struct vm_area_desc *desc, struct inode *inode)\n{\n%s}\n' % cut('ext4f', '		desc->vm_ops = &ext4_file_vm_ops;', '	}\n	return 0;'))
if not M:
    w('muts', '\n'.join(MUT))
