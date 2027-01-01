"""gen.py <kernel tree> <out dir> [mutation]: cut the real code out of the tree, broken in one place if asked."""
import re,sys
K,O=sys.argv[1:3]; M=sys.argv[3] if len(sys.argv)>3 else ''
rd=lambda f:open(K+'/arch/um/'+f).read()
t,P,L4,A,S,TL,CO,UA=map(rd,('kernel/tlb.c','include/asm/pgtable.h','include/asm/pgtable-4level.h','include/asm/pgalloc.h',
    'include/asm/sync_ranges.h','include/asm/tlb.h','kernel/cohost.c','kernel/skas/uaccess.c'))
MUT={ # name: (text, from, to)
 'no_cleared_note': ('P','if (mm->context.sync_fine && pte_present(pte))','if (0)'),
 'nested_no_sync':  ('t','	if (um_tlb_sync(mm) == -ENOTRECOVERABLE)\n','	if (0)\n'),
 'second_look_pmd': ('t','pmd_present(now))','pmd_present(now = READ_ONCE(*pmd)))'),
 'second_look_pud': ('t','pud_present(now))','pud_present(now = READ_ONCE(*pud)))'),
 'second_look_p4d': ('t','p4d_present(now))','p4d_present(now = READ_ONCE(*p4d)))'),
 'first_to_last_vma': ('t','		um_cohost_flush_user(mm, 0, TASK_SIZE);\n		um_prof_add(UM_FLUSH_NESTED_ALL','		flush_tlb_mm(mm);\n		um_prof_add(UM_FLUSH_NESTED_ALL'),
 'skip_always':     ('CO','if (home && (READ_ONCE(mm->context.sync_fine) ?','if (1 || home && (READ_ONCE(mm->context.sync_fine) ?'),
 # um_lock_nap_us: a waiter that goes without the lock
 'wait_over_early': ('t','	       READ_ONCE(mm->context.cohost_home) == os_cohost_host_pid() &&\n	       !smp_load_acquire(&mm->context.sync_ranges.nr);','	       READ_ONCE(mm->context.cohost_home) == os_cohost_host_pid();'),
 'nr_early':        ('t','	n = s->nr;\n	for (i = 0, ret = 0; i < n; i++) {\n		ret = update_range(mm, s->r[i].from, s->r[i].to, &ops);\n		if (ret)\n			break;\n	}\n',
                          '	n = s->nr; s->nr = 0;\n	for (i = 0, ret = 0; i < n; i++) {\n		ret = update_range(mm, s->r[i].from, s->r[i].to, &ops);\n		if (ret)\n			break;\n	}\n'),
 'pause_skips':     ('t','			s->r[i].from = ops.resume;\n','			s->r[i].from = ops.resume + PAGE_SIZE;\n'),
 'pause_is_done':   ('t','		/* what is done goes, and at least one range stays */\n','		smp_store_release(&s->nr, 0);\n		return 0;\n'),
 'pause_trims_one_more': ('t','memmove(s->r, s->r + i, (n - i) * sizeof(s->r[0]));\n			WRITE_ONCE(s->nr, n - i);','memmove(s->r, s->r + i + 1, (n - i - 1) * sizeof(s->r[0]));\n			WRITE_ONCE(s->nr, n - i - 1);'),
 'pause_after_entry': ('t','		if (sync_due(ops, from))\n','		if (sync_due(ops, end))\n'),
 'room_is_done':    ('t','	if (ret == SYNC_ROOM || ret == -ENOTRECOVERABLE)\n		return ret;','	if (ret == SYNC_ROOM)\n		smp_store_release(&s->nr, 0);\n	if (ret == SYNC_ROOM || ret == -ENOTRECOVERABLE)\n		return ret;'),
 # entry_test: cohost_shoot_skip
 'entry_no_first_sync': ('CO','	cohost_sync_user(current->mm);\n	err = os_cohost_run_guest();','	err = os_cohost_run_guest();'),
 'entry_exec_unseen': ('MC','	um_note_cur_mm(raw_smp_processor_id(), next);\n',''),
 'entry_no_note':    ('MC','	smp_store_release(&um_cur_mm[cpu].mm, mm);\n',''),
 'entry_mark_late':  ('TF','	um_tlb_mark_sync(vma->vm_mm, address, address + PAGE_SIZE);\n	if (vma->vm_mm->context.cohost)\n		um_cohost_flush_range(vma->vm_mm, address, address + PAGE_SIZE);\n',
                      '	if (vma->vm_mm->context.cohost)\n		um_cohost_flush_range(vma->vm_mm, address, address + PAGE_SIZE);\n	if (!rnd(4)) usleep(rnd(100));\n	um_tlb_mark_sync(vma->vm_mm, address, address + PAGE_SIZE);\n'),
 'entry_no_mark':    ('t','	pte_t pte = ptep_get(ptep);\n','') if 0 else ('t','		if (READ_ONCE(cohost_shoot_skip) && mm_runs_nowhere(mm)) {\n','		if (READ_ONCE(cohost_shoot_skip)) {\n'),
 'entry_switch_after_look': ('CO','		um_prof_add(UM_SYNC_SKIPS, 1);\n		return;\n','		um_prof_add(UM_SYNC_SKIPS, 1);\n		interrupt_end();\n		return;\n'),
 # kern_test
 'kern_mark_goes':  ('t','		if (unlikely(ret) && ops->keep) {\n','		if (unlikely(ret) && ops->user) {\n'),
 'kern_range_goes': ('t','		if (mm == &init_mm && ops.keep)\n','		if (0)\n'),
 'kern_log_silent': ('t','	os_cohost_kvm_unmapped(virt, len);\n	return err;\n}\n\n/*\n * The kernel process','	if (!err)\n		os_cohost_kvm_unmapped(virt, len);\n	return err;\n}\n\n/*\n * The kernel process'),
 'kern_log_first':  ('t','	int err = um_kern_refuses() ? -ENOMEM : os_unmap_memory((void *)virt, len);\n\n	os_cohost_kvm_unmapped(virt, len);\n','	os_cohost_kvm_unmapped(virt, len);\n	int err = um_kern_refuses() ? -ENOMEM : os_unmap_memory((void *)virt, len);\n'),
 'kern_stops':      ('t','	if (!ops->err)\n		ops->err = ret;\n	return 0;\n','	ops->err = ret;\n	return ret;\n'),
 'kern_no_error':   ('t','			ret = ops.err;\n','			ret = 0;\n'),
 'kern_kid_keeps':  ('t','			kern_left = ops.keep && ret;\n','			kern_left = 0;\n'),
 'kern_left_stays': ('t','			kern_left = ops.keep && ret;\n','			kern_left |= !!ret;\n'),
 'kern_dies':       ('t','	err = um_tlb_map_kernel_page(addr);\n','	err = -ENOMEM;\n'),
 'kern_no_way_out': ('t','	if (err && (err != -EFAULT || !os_cohost_kvm_tracking()))\n','	if (err)\n'),
 'kern_spins':      ('t','	if (err && (err != -EFAULT || !os_cohost_kvm_tracking()))\n','	if (0)\n'),
 'kern_one_try':    ('t','		if (likely(!ret) || !READ_ONCE(cohost_kern_retry))\n','		if (1)\n'),
 'kern_no_last':    ('t','		os_cohost_unmap_guest_mem();\n	}\n	atomic_long_inc(&um_sync_stats.kern_fails)','		;\n	}\n	atomic_long_inc(&um_sync_stats.kern_fails)'),
 'kern_no_first':   ('t','		    cohost_make_room(mm, KERN_TABLES))\n','		    0)\n'),
 'kern_waits':      ('t','	int done = 0, tries = 0;\n','	int done = 0, tries = 0;\n	guard(spinlock_irqsave)(&mm->page_table_lock);\n'),
 'room_same_place': ('t','	WRITE_ONCE(mm->context.drop_at, addr);\n',''),
 'room_takes_all':  ('t','seen < TASK_SIZE && done < tables && tries < 4 * tables;','seen < TASK_SIZE;'),
 'room_never':      ('t','run->rooms < ROOM_ROUNDS && READ_ONCE(cohost_drop_part)','0'),
 'table_mark_goes': ('t','		if (!ret || !ops->keep)\n			cmpxchg(entry','		if (1)\n			cmpxchg(entry'),
 'flags_no_shadow': ('t','		    (!pte_write(val) ||\n		     !cohost_svc_phys(mm, address & PAGE_MASK, pte_val(val) & PAGE_MASK)))\n','		    1)\n'),
 'flags_always':    ('t','		if (!READ_ONCE(cohost_spurious_flush) &&\n','		if (0 &&\n'),
 'flags_young':     ('t','		if (READ_ONCE(cohost_young_flush)) {\n','		if (1) {\n'),
 # tests/mremap: um_mremap_lazy
 'move_no_drop':    ('t','	if (os_cohost_drop(new, len))\n		return 0;\n',''),
 'move_drop_failed': ('t','	if (os_cohost_drop(new, len))\n		return 0;\n','	os_cohost_drop(new, len);\n'),
 'move_short_drop': ('t','	if (os_cohost_drop(new, len))\n','	if (os_cohost_drop(new, len - PAGE_SIZE))\n'),
 'move_no_count':   ('t','	WRITE_ONCE(mm->context.table_moves, mm->context.table_moves + 1);\n',''),
 'move_no_look':    ('UA',' &&\n	       READ_ONCE(mm->context.table_moves) == moves;',';'),
 'move_old_flush':  ('MR','	flush_tlb_range(vma, pmc->old_addr, pmc->old_addr + PMD_SIZE);\n',''),
 'move_alone':      ('t','READ_ONCE(cohost_around) < 2 || ',''),
 # um_mprot_keep
 'keep_write_stays': ('TF','(_PAGE_PRESENT | _PAGE_RW | _PAGE_ACCESSED','(_PAGE_PRESENT | _PAGE_ACCESSED'),
 'keep_none_stays': ('TF','(_PAGE_PRESENT | _PAGE_RW | _PAGE_ACCESSED','(_PAGE_RW | _PAGE_ACCESSED'),
 'early_no_range':  ('t','				um_sync_ranges_add(&early->context.sync_ranges, from, addr);\n				from = 0;','				from = 0;'),
 'early_range_late': ('t','		} while (pgd++, addr = next, addr < TASK_SIZE);\n	}\n	spin_unlock_irqrestore(&mm->page_table_lock, flags);\n	if (ops.early)','		} while (pgd++, addr = next, addr < TASK_SIZE);\n		mm->context.sync_ranges.nr = 0;\n	}\n	spin_unlock_irqrestore(&mm->page_table_lock, flags);\n	if (ops.early)'),
 'flags_keep_unmarked': ('P','	if (pte_same(READ_ONCE(*ptep), pte))\n		return;\n','	if (pte_same(READ_ONCE(*ptep), pte)) {\n		*ptep = pte;\n		return;\n	}\n'),
 'keep_no_mark':    ('P','	if (pte_same(READ_ONCE(*ptep), pte))\n		return;\n	set_ptes(vma->vm_mm, addr, ptep, pte, 1);','	*ptep = pte;'),
 'flags_keep_shadow': ('P','		um_prot_unshadow(vma, addr, pte);\n','		;\n'),
 'flags_keep_same': ('P','	if (pte_same(READ_ONCE(*ptep), pte))\n		return;\n',''),
 'flags_keep_between': ('MP','	else	/* um_mprot_keep: what is before these pages goes, and they stay */\n		tlb_flush_mmu_tlbonly(tlb);\n',''),
 'flags_keep_flush': ('TF','	return !READ_ONCE(um_mprot_keep) ||','	return 1 ||'),
 # sync_test
 'no_pause':        ('t','	ops->resume = next;\n	return true;','	return false;'),
 'cleared_dropped': ('t','um_sync_ranges_add(&mm->context.sync_ranges, c->from, c->to)','0'),
 'merge_loses':     ('S','		r[k].to = r[k + 1].to;\n',''),
 'cover_one':       ('S','max(to, r[j - 1].to)','to'),
 'switch_any_time': ('t','(!want || !mm_tlb_flush_pending(mm))','1'),
 'mode_ignored':    ('t','if (!READ_ONCE(mm->context.sync_fine)) {\n		um_prof_add','if (0) {\n		um_prof_add'),
 'none_run_far':    ('t','pte_val(READ_ONCE(pte[n])) == pte_val(val))','1)'),
 'spill_lost':      ('P','		um_tlb_mark_sync(mm, c->from, c->to);\n','		;\n'),
 'first_range_only':('t','i = 0, ret = 0; i < n; i++','i = 0, ret = 0; i < 1; i++'),
# swap entries: a mark must not get into the slot's number or type, and a marked one is a page to unmap
 'swp_mark_in_entry': ('P','((swp_entry_t) { pte_val(pte_mkuptodate(pte)) })','((swp_entry_t) { pte_val(pte) })'),
 'swp_excl_in_offset': ('P','((x).val >> 11)','((x).val >> 10)'),
 'swp_stays_mapped': ('t','			ret = ops->unmap(ops->mm_idp, addr, run * PAGE_SIZE);','			ret = pte_none(val) ? ops->unmap(ops->mm_idp, addr, run * PAGE_SIZE) : 0;'),
 'error_ignored':   ('t','		um_cohost_flush_user(mm, 0, TASK_SIZE);\n	um_prof_add','		;\n	um_prof_add'),
}
if M: # few: not broken, only a small set, so that ranges merge; the broken ones have it too
    S=re.sub('UM_SYNC_RANGES\t32','UM_SYNC_RANGES\t3',S); assert 'RANGES\t3\n' in S
if M and M!='few' and MUT[M][0] not in ('TF','MC','PR','MR','MP'):
    v,a,b=MUT[M]; g=globals(); assert g[v].count(a)==1,(M,g[v].count(a)); g[v]=g[v].replace(a,b)
# a place to stop a sync between its look at an entry and what it makes of it: ./t det
t,nh=re.subn(r'(\t\tret = sync_table_mark\([^;]*, (\w+_SIZE)[^;]*;\n)',r'\1\t\thook(addr, \2);\n',t); assert nh==3
def cut(s,a,b): i=s.index(a); return s[i:s.index(b,i)]
# 0205, um_mprot_keep. A tree without it has the generic ones
KEEP='extern int um_mprot_keep;' in P
o=[re.sub(r'#include.*','',cut(P,'#define _PAGE_PRESENT','#if CONFIG_PGTABLE_LEVELS')),
 cut(P,'#define _PAGE_TABLE','#define _PAGE_CHG_MASK'), cut(P,'#define pte_clear(','#define pmd_pfn'),
 cut(P,'#define pte_present','#define PFN_PTE_SHIFT'),
 cut(P,'static inline void um_tlb_mark_cleared','#define __HAVE_ARCH_PTE_SAME'),
 cut(P,'static inline int pte_same','#define __virt_to_page'), cut(P,'#define __swp_type(x)','#endif'),
 cut(P,'static inline void set_ptes','/*\n * cohost_sync=1: a present PTE'), cut(P,'static inline void um_move_set_ptes(','\n}\n')+'\n}\n',
 cut(P,'#define _PAGE_CHG_MASK','#define __PAGE_KERNEL_EXEC'), cut(P,'#define PAGE_NONE','#define PAGE_KERNEL\t'), cut(P,'static inline pte_t pte_modify(','\n}\n')+'\n}\n',
 cut(P,'extern int um_mprot_keep;','/* um_mremap_lazy=') if KEEP else '#define OLD_MPROT',
 cut(L4,'#define pud_none','#define pud_page('),
 cut(A,'#define pmd_populate(','/*\n * Allocate and free')]
open(O+'/hdr.inc','w').write('\n'.join(o))
open(O+'/ranges.inc','w').write(S)
OS,PH=map(rd,('include/shared/os.h','include/shared/cohost_prof.h'))
b=['\n'.join(re.findall(r'#define COHOST_KVM_.*',OS)+['extern int cohost_kvm;']), cut(PH,'enum {\n	KVO_NONE','extern void cohost_prof_kvm('), cut(t,'struct vm_ops {','static int kern_map('), '#ifdef REAL_HOST', cut(t,'static int kern_map(','/*\n * cohost_fail_map=N'), '#endif',
 cut(t,'static int cohost_fail_map;','/*\n * init_mm: other host'),
 '#ifdef REAL_HOST', cut(t,'static int kern_unmap_logged(','/*\n * 0051: the kernel process'), '#endif',
 cut(UA,'pte_t *virt_to_pte(','\n}\n')+'\n}\n',
 'atomic_long_t um_tlb_mmaps, um_tlb_old_mmaps, um_tlb_mm_drops, um_tlb_batched, um_tlb_batched_saved;\nstatic int um_tlb_batch; int cohost_lazy, cohost_around;\n#define UM_TLB_BATCH_MAX 32\n',
 cut(t,'static int pte_host_prot','/*\n * cohost_lazy=1'),
 cut(t,'static inline bool lazy_unmaps','/*\n * Co-hosted mode: other host processes may hold CPUs'),
 cut(t,'static int update_range','/*\n * Co-hosted mode maps kernel vmalloc pages on first'),
 cut(t,'int um_tlb_sync(struct mm_struct *mm)','int um_tlb_kernel_syncing'), cut(t,'void flush_tlb_mm(struct','/*\n * C2.3: user-page'),
 cut(t,'void um_cohost_flush_user(struct','\x00') if '\x00' in t else t[t.index('void um_cohost_flush_user(struct'):],
 cut(CO,'#define COHOST_SYNC_TRIES','/*\n * The mm into this process'), cut(CO,'static void cohost_sync_user(','/*\n * execve() in a borrower'),
 cut(CO,'static void cohost_resync_page(','/*\n * cohost_lazy: a guest fault'),
 cut(TL,'static inline void tlb_flush(struct mmu_gather *tlb)\n{','#endif')]
MR=open(K+'/mm/mremap.c').read(); IH=open(K+'/mm/internal.h').read()
if M[:5]=='move_' and MUT[M][0]=='MR':
    _,x,y=MUT[M]; assert MR.count(x)==1; MR=MR.replace(x,y)
LP=open(K+'/include/linux/pgtable.h').read()
b.insert(0, cut(LP,'static inline bool ptep_test_and_clear_young(','\n}\n')+'\n}\n')
b.insert(0, 'bool ptep_clear_flush_young(struct vm_area_struct *, unsigned long, pte_t *);')
MP=open(K+'/mm/mprotect.c').read(); TF,MC,PR=map(rd,('include/asm/tlbflush.h','include/asm/mmu_context.h','kernel/process.c'))
if M and M!='few' and MUT[M][0] in ('TF','MC','PR','MP'):
    v,x,y=MUT[M]; g=globals(); assert g[v].count(x)==1,(M,g[v].count(x)); g[v]=g[v].replace(x,y)
open(O+'/flush.inc','w').write('\n'.join([cut(TF,'struct um_sync_stats {','extern struct um_sync_stats'), cut(TF,'struct um_flush_stats {','extern struct um_flush_stats'), cut(TF,'struct um_move_stats {','extern struct um_move_stats'), 'extern struct um_move_stats um_move_stats;',
 cut(MC,'struct um_cur_mm {','/* cohost_svc=: a fork'), cut(TF,'static inline void flush_tlb_page(','extern void um_flush_tlb_kernel_range')]))
open(O+'/entry.inc','w').write('\n'.join([cut(PR,'struct task_struct *__switch_to(struct','\n}\n')+'\n}\n', cut(CO,'void __noreturn cohost_thread_start(void)','\n}\n')+'\n}\n']))
open(O+'/body.inc','w').write('\n'.join(b))
# mm/mprotect.c and what it is made of, for a test that says what tlb_flush_pte_range() and tlb_flush_mmu_tlbonly() are
open(O+'/mprot.inc','w').write('\n'.join([cut(LP,'static inline pte_t pte_advance_pfn(','\n}\n')+'\n}\n#define pte_next_pfn(pte) pte_advance_pfn(pte, 1)\n#ifndef pte_mkwrite\n#define pte_mkwrite(pte, vma) pte_mkwrite_novma(pte)\n#endif',
 cut(LP,'static inline void modify_prot_commit_ptes(','\n}\n')+'\n}\n', cut(MP,'static __always_inline void prot_commit_flush_ptes(','\n}\n')+'\n}\n']))
# which test finds it
def by(m):
    if m=='room_is_done': return 'sync_test 20 2 0'
    for p,t in (('kern_','kern_test kern'),('room_','kern_test user'),('flags_','kern_test flags'),('entry_','entry_test 12'),('second_look_','sync_test det')):
        if m.startswith(p): return t
    return {'first_to_last_vma':'sync_test 30 1 1','skip_always':'sync_test 12 1 1 1','wait_over_early':'sync_test 20 1 1 2','error_ignored':'sync_test 40 1 0','table_mark_goes':'sync_test 40 1 0'}.get(m,'sync_test 20 2 0')
if M=='': open(O+'/muts','w').write(''.join(m+' '+by(m)+'\n' for m in MUT if m[:5]!='move_'))
H=rd('include/asm/cohost.h')
open(O+'/nap.inc','w').write(re.sub(r'#include.*','',rd('include/asm/lock_nap.h')))
open(O+'/prof.inc','w').write(cut(H,'enum um_prof_counter {','/* the longest since'))
# tests/mremap
open(O+'/mremap.inc','w').write('\n'.join([cut(IH,'struct pagetable_move_control {','/*\n * The set of flags that only'),
 cut(P,'#define arch_move_begin(','extern int um_move_begin'),
 cut(MR,'static pud_t *get_old_pud(','static void take_rmap_locks('), cut(MR,'#ifndef arch_move_begin','#ifndef arch_supports_page_table_move'),
 cut(MR,'#ifdef CONFIG_HAVE_MOVE_PMD','#else\nstatic inline bool move_normal_pmd')+'#endif\n', cut(MR,'enum pgt_entry {','/*\n * Should move_pgt_entry'),
 'static bool move_pgt_entry(struct pagetable_move_control *pmc, enum pgt_entry e, void *o, void *n);',
 cut(MR,'/* Is the page table move operation done? */','/* Set vrm->delta')]))
open(O+'/uaccess.inc','w').write('\n'.join([cut(UA,'#define UACCESS_ROUNDS','static inline void *pfn_kaddr('),'static void *pfn_kaddr(unsigned long pfn, unsigned long addr); static struct folio *get_pfn_folio(unsigned long pfn);',
 cut(UA,'typedef int (*uaccess_op)','/*\n * op on each page of the range')]).replace('		ptep = virt_to_pte(mm, addr);\n		pte = ptep','		ptep = virt_to_pte(mm, addr);\n		walked();\n		pte = ptep'))
