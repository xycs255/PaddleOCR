"""cut.py <kernel tree> <out dir> [mutation]: kernel/fork_copy.c as it is, and the fork of one page table around it (mm/memory.c)."""
import re, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
R = lambda p: open(K + '/' + p).read()
F = dict(c=R('arch/um/kernel/fork_copy.c'), h=R('include/linux/um_fork_copy.h'), m=R('mm/memory.c'), p=R('arch/um/include/asm/pgtable.h'),
         s=R('arch/um/include/asm/sync_ranges.h'), t=R('arch/um/kernel/tlb.c'), u=R('arch/um/kernel/skas/mmu.c'))
MUT = {
 # whose page
 'wrong_page':    ('c', '		folio = page_folio(b->page + b->i++);\n	batch_next(b);', '		folio = page_folio(b->page + (b->i++ ^ 1));\n	batch_next(b);'),
 'no_copy':       ('m', '	if (copy_mc_user_highpage(&new_folio->page, page, addr, src_vma))\n		return -EHWPOISON;\n\n	*prealloc = NULL;', '	*prealloc = NULL;'),
 'shared_vma':    ('c', '!is_cow_mapping(src->vm_flags) || ', ''),
 'no_anon_vma':   ('c', ' || !dst->anon_vma', ''),
 'threads':       ('c', ' || atomic_read(&mm->mm_users) != 1)', ')'),
 'zero_page':     ('m', '				if (page && !copy_present_page', '				if (!page) page = pfn_to_page(pte_pfn(ptent));\n				if (page && !copy_present_page'),
 'batch_jumps':   ('m', '(min(end, early.next) - addr) / PAGE_SIZE', '(end - addr) / PAGE_SIZE'),
 # no memory
 'poison_lost':   ('m', '				folio_put(own);		/* shared, as ever */', '				continue;'),
 'leak_rest':     ('m', '	um_fork_batch_end(&early);\n', ''),
 'leak_enomem':   ('m', '			ret = -ENOMEM;\n			goto out;\n		}\n	} else if (ret < 0) {', '			return -ENOMEM;\n		}\n	} else if (ret < 0) {'),
 'leak_tail':     ('c', '	for (i = got; i < 1U << order; i++)\n		__free_page(page + i);\n', ''),
 'leak_passed':   ('c', '		folio_put(page_folio(b->page + b->i++));\n	if (b->i < b->n &&', '		b->i++;\n	if (b->i < b->n &&'),
 'uncharged':     ('c', 'if (mem_cgroup_charge(page_folio(page + got), mm, gfp))', 'if (0)'),
 'reclaims':      ('c', '(GFP_HIGHUSER_MOVABLE & ~__GFP_RECLAIM)', 'GFP_HIGHUSER_MOVABLE'),
 'reserves':      ('c', ' | __GFP_NOMEMALLOC', ''),
 'low_memory':    ('c', 'lo == hi || um_free_is_low()', 'lo == hi'),
 'for_ever':      ('c', '	if (!b->n)\n		return;\n	b->vpn', '	b->vpn'),
 # the list
 'one_is_enough': ('c', '#define FORK_KIDS_SAME	2', '#define FORK_KIDS_SAME	1'),
 'all_three':     ('c', '#define FORK_KIDS_SAME	2', '#define FORK_KIDS_SAME	3'),
 'strangers_stay': ('c', '	if (nr && !z->vpn)\n', '	if (!z->vpn)\n'),
 'not_unique':    ('c', 'if (vpn[j] && (!j || vpn[j] != vpn[j - 1]))', 'if (vpn[j])'),
 'past_the_end':  ('c', '	if (i < FORK_LIST)\n		WRITE_ONCE', '	if (1)\n		WRITE_ONCE'),
 'for_good':      ('c', '!time_before(jiffies, k->until) || ', ''),
 'dead_counts':   ('c', '			WRITE_ONCE(k->gone, true);\n', '			;\n'),
 'first_counts':  ('c', ' || !z->forks++)', ')'),
 'few_count':     ('c', '#define FORK_KID_FEW	64', '#define FORK_KID_FEW	0'),
 'kid_freed':     ('c', '	refcount_set(&k->ref, 2);', '	refcount_set(&k->ref, 1);'),
 'inherited':     ('u', '	mm->context.zygote = NULL;	/* nor these */\n', ''),
 'switch':        ('c', '!z->vpn || READ_ONCE(um_fork_copy) <= 0 || ', '!z->vpn || '),
 # its first sync
 'not_mapped':    ('t', '			if (keep)\n				continue;\n', ''),
 'all_mapped':    ('t', 'pte_present(val) && pte_young(val);', 'pte_present(val);'),
 # um_fork_copy=2: back in the zygote
 'reads_swap':    ('c', '		if (!folio)\n			continue;\n		if (folio_test_uptodate(folio))\n			a->addr[a->n++] = addr;\n', '		a->addr[a->n++] = addr;\n		if (!folio)\n			continue;\n'),
 'not_read_yet':  ('c', '		if (folio_test_uptodate(folio))\n', ''),
 'waits_locked':  ('c', 'FAULT_FLAG_REMOTE | FAULT_FLAG_ALLOW_RETRY |\n						FAULT_FLAG_RETRY_NOWAIT', 'FAULT_FLAG_REMOTE'),
 'all_at_once':   ('c', '#define FORK_ATTACH	64', '#define FORK_ATTACH	4096'),
 'fork_waits':    ('c', 'i < a.n && !mmap_lock_is_contended(mm)', 'i < a.n'),
 'walk_waits':    ('c', ' || mmap_lock_is_contended(walk->mm)', ''),
 'second_user':   ('c', '			mmput_async(mm);\n		}\n		mmap_read_unlock(mm);\n', '		}\n		mmap_read_unlock(mm);\n		if (more || i) mmput_async(mm);\n'),
 'exited':        ('c', '		more = mmget_not_zero(mm);\n', '		more = mmget_not_zero(mm) || mm->mm_users.c++ >= 0;\n'),
 'not_held':      ('c', '		mmgrab(oldmm);\n', ''),
 'held_for_ever': ('c', '			mmdrop(oldmm);		/* it is queued already */', '			;'),
 'work_keeps_it': ('c', '	mmdrop(mm);		/* and with it z, if it was the last */\n', ''),
 'every_fork':    ('c', '		z->attach_next = jiffies + FORK_ATTACH_TIME;\n', ''),
 'at_once':       ('c', '&z->attach, FORK_ATTACH_WAIT)', '&z->attach, 0)'),
 'in_1_too':      ('c', 'um_fork_copy) > 1 && get_mm_counter(oldmm, MM_SWAPENTS)', 'um_fork_copy) > 0 && get_mm_counter(oldmm, MM_SWAPENTS)'),
 'nothing_out':   ('c', ' && get_mm_counter(oldmm, MM_SWAPENTS)', ''),
 'goes_on_off':   ('c', 'READ_ONCE(um_fork_copy) > 1 && !um_free', '!um_free'),
 'goes_on_low':   ('c', ' && !um_free_is_low() && mmap_read', ' && mmap_read'),
 'skips':         ('c', '	a->next = addr;\n', ''),
 'first_64':      ('c', '&fork_attach_ops, &a) > 0;', '&fork_attach_ops, &a) < 0;'),
 'everywhere':    ('c', '!walk->vma->anon_vma || ', ''),
}
if M:
    v, a, b = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
bare = lambda s: re.sub(r'^#include.*\n', '', s, flags=re.M)
cut = lambda s, a, b: s[s.index(a):s.index(b, s.index(a))]
fn = lambda v, a: cut(F[v], a, '\n}\n') + '\n}\n'
W = lambda f, s: open(O + '/' + f, 'w').write(s)
W('ranges.inc', F['s'])
P = F['p']
W('pgt.inc', '\n'.join([cut(P, '#define _PAGE_PRESENT', '#if CONFIG_PGTABLE_LEVELS'), cut(P, '#define _PAGE_CHG_MASK', '#define __PAGE_KERNEL_EXEC'), cut(P, '#define PAGE_NONE', '#define PAGE_KERNEL\t'),
 cut(P, '#define pte_present', '#define PFN_PTE_SHIFT'), fn('p', 'static inline int pte_same'), fn('p', 'static inline void set_ptes'), fn('p', 'static inline pte_t pte_modify(')]))
W('fork.inc', bare(F['h']) + bare(F['c']))
W('mem.inc', cut(F['m'], 'static inline int\ncopy_present_page(', 'static inline int\ncopy_pmd_range('))
W('forget.inc', fn('t', 'static void forget_pte_range('))
W('ctx.inc', cut(F['u'], '	mm->context.svc = NULL;', '	/* a fork marks'))
if not M: W('muts', ''.join(m + '\n' for m in MUT))
