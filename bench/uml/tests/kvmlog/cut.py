"""cut.py <kernel tree> <out dir> [mutation]: the log of kernel unmaps (os-Linux/cohost.c) and what the kernel process does
when it starts over (kernel/tlb.c), as they are, or broken in one place. The rest of tlb.c: ../tlbsync/cut.py."""
import re, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
c, t = (open(K + '/arch/um/' + f).read() for f in ('os-Linux/cohost.c', 'kernel/tlb.c'))
H = open(K + '/arch/um/include/shared/cohost_prof.h').read()
b = open(O + '/body.inc').read()
MUT = {  # name: (text, from, to, the runs that notice it, separated by /)
 # the log
 'lap_not_seen':   ('c', 'return __atomic_load_n(&kvm_head, __ATOMIC_ACQUIRE) - s < kvm_log_n;', 'return 1;', 'log'),
 'lap_last_only':  ('c', '			if (!kvm_whole(s0))\n', '			if (0)\n', 'torn'),
 'merge_gap':      ('c', 'if (runs && to && a == to)', 'if (runs && to && a >= to)', 'log'),
 'merge_front':    ('c', 'if (runs && to && b == from)', 'if (runs && to && b <= from)', 'log'),
 'merge_lost':     ('c', '				to = b;\n				continue;\n', '				continue;\n', 'log'),
 'own_replayed':   ('c', '== kvm_tag) != mine)', '== kvm_tag) != mine && 0)', 'log'),
 'last_lost':      ('c', '		if (s == head)\n			break;\n', '		if (s == head || s + 1 == head)\n			break;\n', 'log'),
 # who waits
 'done_early':     ('c', '(__atomic_load_n(kvm_seen, __ATOMIC_ACQUIRE) - want) >= 0)', '(__atomic_load_n(kvm_seen, __ATOMIC_ACQUIRE) - want) < 0)', 'wait'),
 'seen_early':     ('c', '	s0 = *kvm_seen;\n', '	s0 = *kvm_seen; __atomic_store_n(kvm_seen, head, __ATOMIC_RELEASE);\n', 'wait'),
 'free_is_done':   ('c', '		} while (__atomic_load_n(&kvm_seen[1], __ATOMIC_RELAXED));\n', '			if (!__atomic_load_n(&kvm_seen[1], __ATOMIC_RELAXED)) return;\n		} while (1);\n', 'wait'),
 # one munmap() and one entry for a run
 'run_guard':      ('b', 'pte_val(READ_ONCE(pte[n])) == pte_val(val))', 'pte_none(READ_ONCE(pte[n])))', 'sync'),
 'run_one_logged': ('b', '	os_cohost_kvm_unmapped(virt, len);\n	return err;\n}\n\n/*\n * The kernel process\'s last', '	os_cohost_kvm_unmapped(virt, PAGE_SIZE);\n	return err;\n}\n\n/*\n * The kernel process\'s last', 'sync/procs'),
 'run_not_logged': ('b', '	os_cohost_kvm_unmapped(virt, len);\n	return err;\n}\n\n/*\n * The kernel process\'s last', '	if (len == PAGE_SIZE) os_cohost_kvm_unmapped(virt, len);\n	return err;\n}\n\n/*\n * The kernel process\'s last', 'sync/procs'),
 # starting over
 'any_phys':       ('t', '!kvm_same_pte(READ_ONCE(ptep[n]), want) ||', '!pte_present(READ_ONCE(ptep[n])) || ((pte_val(ptep[n]) ^ pte_val(want)) & ~PAGE_MASK & ~_PAGE_NEEDSYNC) ||', 'resync'),
 'any_prot':       ('t', '!kvm_same_pte(READ_ONCE(ptep[n]), want) ||', '((pte_val(ptep[n]) ^ pte_val(want)) & PAGE_MASK) || !pte_present(ptep[n]) ||', 'resync'),
 'over_the_table': ('t', '(min(end, pmd_addr_end(addr, end)) - addr)', '(end - addr)', 'resync'),
 'mark_ends_run':  ('t', 'return pte_val(pte_mkuptodate(a)) == pte_val(pte_mkuptodate(b));', 'return pte_val(a) == pte_val(b);', 'resync'),
 'no_second_look': ('t', '		if (kvm_same_pte(READ_ONCE(ptep[i]), __pte(pte_val(pte) + i * PAGE_SIZE)))\n', '		if (1)\n', 'resync_race'),
 'page_no_look':   ('t', '		if (kvm_same_pte(now, pte))\n', '		if (1)\n', 'resync_race'),
 'refused_stays':  ('t', '				os_unmap_memory((void *) addr, PAGE_SIZE);\n				os_map_memory(', '				if (0) os_map_memory(', 'resync'),
 'hole_no_look':   ('t', '			pte_t *ptep = kvm_next_pte(&next, end);\n\n			kvm_resync_unmap(addr, next, calls);', '			pte_t *ptep = NULL; next = end;\n\n			kvm_resync_unmap(addr, next, calls);', 'resync_race'),
 'hole_no_lock':   ('t', '	scoped_guard(spinlock, &init_mm.context.sync_tlb_lock) {\n		while', '	{\n		while', 'resync_race'),
 'depth_stays':    ('t', '	os_kern_sync_depth(-1);\n}\n\n', '}\n\n', 'resync'),
 'hole_no_depth':  ('t', '	os_kern_sync_depth(1);\n	scoped_guard(', '	scoped_guard(', 'resync_race'),
 'last_hole':      ('t', '			if (hole < addr)\n				kvm_resync_hole(hole, addr, &pages, calls);\n			if (!ptep)\n				break;\n', '			if (!ptep)\n				break;\n			if (hole < addr)\n				kvm_resync_hole(hole, addr, &pages, calls);\n', 'resync'),
}
if M:
    v, x, y = MUT[M][:3]; g = globals()
    assert g[v].count(x) == 1, (M, g[v].count(x)); g[v] = g[v].replace(x, y)
def cut(s, a, b):
    assert s.count(a) >= 1, a
    i = s.index(a); return s[i:s.index(b, i)]
log = cut(c, '#define KVM_LOG		', '/* tlb.c: how deep this')
log = log.replace('__asm__ volatile("yield" ::: "memory")', 'pause_()').replace('__asm__ volatile("yield":::"memory")', 'pause_()')
# short logs, so that they go round: the real sizes are for "full" only
log = re.sub(r'#define KVM_LOG\t\t32768', '#ifndef KVM_LOG\n#define KVM_LOG		32768\n#endif', log)
log = re.sub(r'#define KVM_LOG_OLD\t4096', '#ifndef KVM_LOG_OLD\n#define KVM_LOG_OLD	4096\n#endif', log)
assert log.count('#ifndef') == 2 and 'yield' not in log
log += cut(c, 'void os_cohost_kvm_catch_up(void)', '/*\n * ---- the template')
log += cut(c, 'static int kvm_setup(void)', 'int os_cohost_lend_home(')
log = re.sub(r'__atomic_thread_fence\((\w+)\)', r'fence_()', log)
W = lambda f, *p: open(O + '/' + f, 'w').write('\n'.join(p))
W('log.inc', log)
W('stat.inc', cut(H, 'enum {\n	KVS_REPLAYS', '/*\n * One that took long'))
# somebody may be faster than who wants the lock
W('resync.inc', cut(t, 'unsigned long um_kvm_resyncs', 'void report_enomem(').replace('	scoped_guard(spinlock, ', '	between(); scoped_guard(spinlock, '))
W('shoot.inc', cut(t, 'unsigned long um_kvm_shootdowns', 'static int update_range('))
W('body.inc', b)
if not M:
    W('muts', ''.join(m + ' ' + MUT[m][3] + '\n' for m in MUT))
