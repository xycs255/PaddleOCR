#!/usr/bin/env python3
# cut.py <内核树的 arch/um> <输出目录> [弄坏的名字]：把真代码原样剪出来给 *_test.c 包含。
# 弄坏的名字：在剪出来的代码上改一处（MUT），测试必须发现。
import re, sys
sys.dont_write_bytecode = True
K, O = sys.argv[1:3]
M = sys.argv[3] if len(sys.argv) > 3 else ''
rd = lambda p: open(K + '/' + p).read()
F = {n: rd(p) for n, p in dict(block='kernel/fault_block.c', stat='kernel/fault_stat.c', trap='kernel/trap.c',
     tlb='kernel/tlb.c', cohost='kernel/cohost.c', huge='kernel/host_huge.c', pop='os-Linux/populate.c',
     mem='os-Linux/mem.c', pgt='include/asm/pgtable.h', hdr='include/asm/um_fault.h', tlh='include/asm/tlbflush.h', os='include/shared/os.h', ranges='include/asm/sync_ranges.h').items()}
MUT = {
 # 地址范围
 'no_vma_end': ('block', '	hi = min(hi, vma->vm_end);\n', ''),
 'no_vma_start': ('block', 'max3(lo, vma->vm_start, table)', 'max3(lo, 0UL, table)'),
 'no_table_end': ('block', '	hi = min(hi - 1, table + (PMD_SIZE - 1)) + 1;\n', ''),
 # 谁可以有整块
 'no_uffd_check': ('block', ' || userfaultfd_armed(vma))', ')'),
 'no_anon_check': ('block', '!vma_is_anonymous(vma) || ', ''),
 'no_none_scan': ('block', '	none_around(mm, address, &lo, &hi);\n', ''),
 'no_none_in_fill': ('block', '		if (!none)\n			continue;\n', ''),
 # 页的内容和去处
 'no_zero': ('block', '	memset(mem, 0, n * PAGE_SIZE);\n', ''),
 'zero_short': ('block', 'memset(mem, 0, n * PAGE_SIZE)', 'memset(mem, 0, (n - 1) * PAGE_SIZE)'),
 'twice': ('block', '	t->blk_taken |= 1UL << i;\n', ''),
 'wrong_page': ('block', 'return t->blk_page + i;', 'return t->blk_page + (i ^ 1);'),
 'leak_unused': ('block', '			__free_page(page + i);\n', ''),
 'leak_tail': ('block', '	for (i = n; i < 1U << order; i++)\n		__free_page(page + i);\n', ''),
 'reclaim': ('block', 'order = order_base_2(n);\n	page = alloc_pages((GFP_HIGHUSER_MOVABLE & ~__GFP_RECLAIM)', 'order = order_base_2(n);\n	page = alloc_pages(GFP_HIGHUSER_MOVABLE'),
 # 锁、重试
 'keep_over_retry': ('trap', '	um_block_end();		/* it was for a VMA that may be another now */\n', ''),
 'no_end': ('trap', '	um_block_end();\n	return err;\n', '	return err;\n'),
 # 缺页当中又来一次不许缺页的（中断、探针）：不许动外面那一次的整块
 'nested_ends': ('trap', '		*code_out = SEGV_MAPERR;\n		return -EFAULT;\n', '		*code_out = SEGV_MAPERR;\n		um_block_end();\n		return -EFAULT;\n'),
 'nested_goes_on': ('trap', '	if (faulthandler_disabled()) {\n', '	if (0) {\n'),
 'retry_in_fill': ('block', 'flags &= ~(FAULT_FLAG_ALLOW_RETRY |', 'flags &= ~(0 |'),
 'fill_error': ('block', '		if (fault & VM_FAULT_ERROR)\n			break;\n', '		if (fault & VM_FAULT_ERROR)\n			return false;\n'),
 # 给宿主的映射
 'run_no_prot': ('tlb', ' ||\n		    pte_host_prot(next) != prot)', ')'),
 'run_no_phys': ('tlb', 'nphys != phys + n * PAGE_SIZE || ', ''),
 # 只给这一次的整块填宿主页表，只填一次
 'pop_left_on': ('block', '	t->pop_to = 0;\n', ''),
 'pop_left_by_sibling': ('cohost', '			current->thread.flt.pop_to = 0;\n', '			current->thread.flt.pop_to += 0;\n'),
 'pop_late': ('tlb', '	if (mm == current->mm && !run->begun)\n', '	if (s->nr && !run->begun)\n'),
 'pop_all_after': ('block', '	from = max(from, addr);\n	to = min(to, end);\n', '	from = max(from, addr);\n	to = end;\n'),
 'pop_all_before': ('block', '	from = max(from, addr);\n	to = min(to, end);\n', '	from = addr;\n	to = min(to, end);\n'),
 'pop_hull': ('block', '	if (!t->pop_to || lo != t->pop_to)\n', '	if (!t->pop_to)\n'),
 # 2 MB 页
 'huge_unreserved': ('huge', 'if (!PageReserved(pfn_to_page(pfn + i)))', 'if (0 && !PageReserved(pfn_to_page(pfn + i)))'),
 'huge_past_end': ('huge', 'addr + SZ_2M <= uml_physmem + (unsigned long) physmem_size', 'addr < uml_physmem + (unsigned long) physmem_size'),
 'huge_frames': ('huge', 'addr + SZ_2M <= uml_physmem + (unsigned long) physmem_size', 'addr + SZ_2M <= high_physmem'),
 'huge_round_frames': ('huge', '	unsigned long end = uml_physmem + (unsigned long) physmem_size;', '	unsigned long end = high_physmem;'),
 'huge_no_stop': ('huge', 'huge.done && err != -ENOMEM ? 0 : err', '0'),
 'huge_not_whole': ('huge', 'return addr + SZ_2M <= huge.map_to;', 'return true;'),
 'huge_old_map': ('huge', '(addr < huge.map_from || addr >= huge.map_to) &&', '!huge.map_to &&'),
 'huge_hidden': ('huge', '	huge.failed++;\n	huge.fail_err = err;\n	/*', '	/*'),
 'huge_round_again': ('huge', '			set_bit(at, huge.is_done);\n', ''),
 'huge_round_stops': ('huge', '			left++;\n			row++;\n', '			left++;\n			row = HUGE_ROW;\n'),
 'huge_round_no_row': ('huge', 'row >= HUGE_ROW || ', ''),
 'huge_round_start': ('huge', '			huge.next = at + 1;\n', ''),
 'huge_round_cannot': ('huge', 'if (err == -EINVAL && !huge.done)', 'if (0)'),
 'huge_round_off': ('huge', ' || READ_ONCE(um_host_huge) < 2) {', ') {'),
 'huge_round_when': ('huge', 'at - jiffies : 60 * HZ', '60 * HZ : 60 * HZ'),
 'maps_next': ('mem', 'if (addr >= v[0]) {', 'if (1) {'),
 'maps_edge': ('mem', 'addr < v[1])', 'addr <= v[1])'),
 'huge_unasked': ('huge', 'READ_ONCE(um_host_huge) > 0 && ', ''),
 'pop_write_prot': ('pop', '	if (madvise((void *) addr, len, mode))', '	if (mprotect((void *) addr, len, PROT_READ | PROT_WRITE) || madvise((void *) addr, len, mode))'),
 # 一个线程一条连续写（um_stream_task）
 'stream_shared': ('trap', 'return (struct um_stream) { &t->stream_next, &t->stream_level, true };', 'return (struct um_stream) { &mm->context.prefault_next, &mm->context.prefault_level, true };'),
 'stream_one_level': ('trap', '&t->stream_next, &t->stream_level, true', '&t->stream_next, &mm->context.prefault_level, true'),
 'stream_safe_mode': ('trap', 'READ_ONCE(um_stream_task) > 0 && mm->context.cohost', 'READ_ONCE(um_stream_task) > 0'),
 'stream_always': ('trap', 'READ_ONCE(um_stream_task) > 0 && mm->context.cohost', 'mm->context.cohost'),
 'stream_low_ignored': ('trap', '	return global_zone_page_state(NR_FREE_PAGES) < low;', '	return false;'),
 'stream_low_one_zone': ('trap', 'low += low_wmark_pages(zone);', 'low = low_wmark_pages(zone);'),
 'stream_low_off_too': ('trap', 's->task && level > 1 &&', 'level > 1 &&'),
 'stream_block_goes': ('trap', '	WRITE_ONCE(*s.next, t->blk', '	WRITE_ONCE(*s.next, 0 * t->blk'),
 # 统计
 'kind_cowzero': ('stat', 'is_zero_pfn(pte_pfn(val)) ? UM_FLT_COWZ : UM_FLT_COW', 'UM_FLT_COW'),
 'kind_swap': ('stat', '	else if (!pte_present(val))\n		k = UM_FLT_SWAP;\n', ''),
}
if M:
    v, a, b = MUT[M]
    assert F[v].count(a) == 1, (M, F[v].count(a))
    F[v] = F[v].replace(a, b)
def cut(n, a, b):
    s = F[n]; assert a in s, (n, a); i = s.index(a); return s[i:s.index(b, i + 1)]
def fn(n, first):              # 一个函数，到行首的 }
    s = F[n]; m = re.search('^' + first, s, re.M); assert m, (n, first)
    return s[m.start():s.index('\n}\n', m.start()) + 3]
bare = lambda s: re.sub(r'^#include.*\n', '', s, flags=re.M)
W = lambda f, *p: open(O + '/' + f, 'w').write('\n'.join(p))
W('hdr.inc', bare(F['hdr']), cut('tlh', 'struct um_uffd_stats {', 'extern struct um_uffd_stats'))  # um_uffd_contig 自己的测试是 ../gcpause
W('pgt.inc', cut('pgt', '#define _PAGE_PRESENT', '#if CONFIG_PGTABLE_LEVELS'), cut('pgt', '#define pte_present', '#define PFN_PTE_SHIFT'))
W('os.inc', cut('os', 'struct os_fork_steps {', '};') + '};', cut('os', 'struct os_populate_stats {', '};') + '};')
W('ranges.inc', F['ranges'])
W('kern.inc', bare(F['block']), bare(F['stat']),
  cut('trap', '#define UM_PREFAULT_MAX_PAGES', 'static int __init um_prefault_setup'),
  fn('trap', r'static unsigned int um_prefault_scan\('), fn('trap', r'static bool um_prefault_around\('),
  fn('trap', r'static bool um_fault_block\('), 'atomic_long_t um_fault_signal_returns;',
  fn('trap', r'static int __handle_page_fault\('), fn('trap', r'int handle_page_fault\('),
  cut('tlb', 'struct vm_ops {', '};') + '};', fn('tlb', r'static int pte_host_prot\('), fn('tlb', r'static unsigned int pte_run\('),
  'static bool pte_todo(struct vm_ops *o, pte_t v) { return pte_needsync(v); }',
  cut('tlb', '#define SYNC_PAUSE', 'struct um_sync_stats um_sync_stats;'), fn('tlb', r'static inline bool sync_due\('), fn('tlb', r'static inline int sync_failed\('), 'static bool kern_left;',
  fn('tlb', r'static inline int update_pte_range\('), 'static int update_range(struct mm_struct *, unsigned long, unsigned long, struct vm_ops *);',
  'static int cohost_drop_part = 1, cohost_kern_retry = 1;\n#define ROOM_ROUNDS 0', cut('tlb', 'struct sync_run {', '};') + '};',
  fn('tlb', r'static int __um_tlb_sync_locked\('), fn('cohost', r'int cohost_exec_fault\('), fn('cohost', r'void cohost_exec_user_exit\('))
W('pop.inc', bare(F['pop']))
W('collapse.inc', cut('mem', '#ifndef MADV_COLLAPSE', '#endif') + '#endif', fn('mem', r'int os_collapse\('), fn('mem', r'int os_mapping_of\('))
W('huge.inc', bare(F['huge']))
if not M:
    W('muts', '\n'.join(MUT) + '\n')
