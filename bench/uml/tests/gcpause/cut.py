"""cut.py <kernel tree> <out dir> [mutation]: what tests/gcpause needs besides ../tlbsync/cut.py's: mm/userfaultfd.c, kernel/fault_block.c, kernel/gc_pause.c"""
import re,sys
K,O=sys.argv[1:3]; M=sys.argv[3] if len(sys.argv)>3 else ''
U,F,G,P,GH=[open(K+'/'+f).read() for f in ('mm/userfaultfd.c','arch/um/kernel/fault_block.c','arch/um/kernel/gc_pause.c','arch/um/include/asm/pgtable.h','arch/um/include/asm/um_gc_pause.h')]
MUT={ # name: (text, from, to, which test)
 'wrong_end':     ('F','		page += nr - 1;\n','		;\n','gc'),
 'rest_kept':     ('F','	if (t->uf_nr && !(single && t->uf_lo + t->uf_nr * PAGE_SIZE == start))\n		um_uffd_release(t);\n','','gc'),
 'free_twice':    ('F','	t->uf_nr = 0;\n	for (i = 0;','	for (i = 0;','gc'),
 'no_split':      ('F','	split_page(page, order);\n	/* the kernel is','	/* the kernel is','gc'),
 'reclaim':       ('F','		page = alloc_pages((GFP_HIGHUSER_MOVABLE & ~__GFP_RECLAIM)','		page = alloc_pages(GFP_HIGHUSER_MOVABLE','gc'),
 'taken_again':   ('F','	t->uf_nr = nr - 1;\n','	t->uf_nr = nr - (addr % 0x5000 != 0);\n','gc'),
 'down_shifted':  ('F','addr - ((PAGE_SIZE << order) - PAGE_SIZE)','addr - ((PAGE_SIZE << order) - 2 * PAGE_SIZE)','gc'),
 'charge_leaks':  ('U','GFP_KERNEL)) {\n		folio_put(folio);\n		return NULL;\n	}\n	return folio;\n}\n\nstatic int __mfill','GFP_KERNEL)) {\n		return NULL;\n	}\n	return folio;\n}\n\nstatic int __mfill','gc'),
 'not_told':      ('U','	arch_mfill_done(ctx->mm, dst_start, copied, len);\n','','gc'),
 'populate_far':  ('F','	t->pop_to = start + bytes;\n','	t->pop_to = start + len;\n','gc'),
 'swap_marked':   ('P','	if (!how) {\n','	if (!how || !pte_present(pte)) {\n','gc'),
 'swap_lost':     ('P','		WRITE_ONCE(*ptep, pte_mkuptodate(pte));\n','		if (pte_present(pte)) WRITE_ONCE(*ptep, pte_mkuptodate(pte));\n','gc'),
 'exist_ignored': ('U','	if (!pte_none(dst_ptep) && !pte_is_uffd_marker(dst_ptep))\n		goto out_unlock;\n','','race'),
 'low_silent':   ('F','		if (!down && um_free_is_low())\n			goto single;\n','','gc'),
 'pause_loop':    ('G','	if (g->first) {\n','	if (1) {\n','pause'),
 'pause_at_once': ('G','	if (g->before && time_before(jiffies, g->ended + msecs_to_jiffies(GC_PAUSE_MS)))\n		return;\n','','pause'),
 'pause_no_end':  ('G','		__um_gc_pause_end();\n	}\n}\n\nstatic void gc_pause_start','	}\n}\n\nstatic void gc_pause_start','pause'),
 'pause_wake':    ('GH','			__um_gc_pause_end();				\\\n','			;						\\\n','pause'),
 'pause_others':  ('G','	if (current->policy == SCHED_FIFO && current->rt_priority == 1)\n','','pause'),
 'pause_child':   ('G','SCHED_FIFO | SCHED_RESET_ON_FORK, &sp','SCHED_FIFO, &sp','pause'),
 'pause_back':    ('G','	    READ_ONCE(p->signal->oom_score_adj) > GC_PAUSE_ADJ)','	    0)','pause'),
 'pause_twice':   ('G','	if (!g->on)\n		gc_pause_start(g);','	g->on = 0; gc_pause_start(g); g->policy = current->policy; g->on = 1;','pause'),
 'pause_queued':  ('G','	if (g->moving || g->queued || time','	if (g->moving || time','pause'),
}
if M:
    v,a,b,_=MUT[M]; g=globals(); assert g[v].count(a)==1,(M,g[v].count(a)); g[v]=g[v].replace(a,b)
def cut(s,a,b): i=s.index(a); return s[i:s.index(b,i)]
def fn(s,a): return cut(s,a,'\n}\n')+'\n}\n'
if len(sys.argv)<=3: open(O+'/gcmuts','w').write(''.join(f'{m} {MUT[m][3]}\n' for m in MUT))
if M and MUT[M][0]=='P': # ../tlbsync/cut.py has cut the real one
    h=open(O+'/hdr.inc').read(); old=fn(open(K+'/arch/um/include/asm/pgtable.h').read(),'static inline void um_move_set_ptes('); assert h.count(old)==1
    open(O+'/hdr.inc','w').write(h.replace(old,fn(P,'static inline void um_move_set_ptes(')))
open(O+'/uffd.inc','w').write('\n'.join([cut(P,'#define arch_mfill_page','#define arch_mfill_end'),'#define arch_mfill_end() um_uffd_release(&current->thread.flt)',
 cut(F,'#define UFFD_ORDER_MAX','void um_block_show(')]))
# race_test.c: who tells the next sync what the host may fill in, and what that does
open(O+'/popsync.inc','w').write('\n'.join([fn(F,'void um_block_sync('),fn(F,'void um_populate_run(')]).replace('void um_','static void um_'))
open(O+'/mfill.inc','w').write('\n'.join([cut(U,'struct mfill_state {','static bool anon_can_userfault'),fn(U,'static struct folio *anon_alloc_folio('),
 'static const struct vm_uffd_ops anon_uffd_ops = { .alloc_folio = anon_alloc_folio };', 'static int mfill_get_vma(struct mfill_state *); static void mfill_put_vma(struct mfill_state *); static int mfill_copy_folio_retry(struct mfill_state *, struct folio *);',
 fn(U,'static int mfill_establish_pmd('),fn(U,'static int mfill_atomic_install_pte('),fn(U,'static int mfill_copy_folio_locked('),
 fn(U,'static struct folio *mfill_alloc_folio('),fn(U,'static int __mfill_atomic_pte('),
 '#define vma_uffd_ops(v) (&anon_uffd_ops)',fn(U,'static int mfill_atomic_pte_copy('),
 'static int mfill_atomic_pte(struct mfill_state *state) { return mfill_atomic_pte_copy(state); }',
 fn(U,'static __always_inline ssize_t mfill_atomic(struct')]))
open(O+'/pause.inc','w').write('\n'.join([cut(GH,'struct um_gc_task {','extern unsigned long long um_gc_move_begin'),cut(GH,'/* the thread has woken','#endif\n')]))
open(O+'/pause_body.inc','w').write(re.sub(r'#include.*','',G))
# the same surroundings for mm/mremap.c as ../mremap
import os
MT=open(os.path.join(os.path.dirname(os.path.abspath(__file__)),'../mremap/mremap_test.c')).read()
open(O+'/moveshim.inc','w').write(cut(MT,'#define CONFIG_HAVE_MOVE_PMD\n','/* ---- the guest'))
