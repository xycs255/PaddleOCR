"""cut.py <kernel tree> <out dir> [mutation]: kernel/launch_stat.c and what goes with it, as it is."""
import re, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
R = lambda p: open(K + '/arch/um/' + p).read()
F = dict(c=R('kernel/launch_stat.c'), l=R('include/asm/um_launch.h'), f=R('include/asm/um_fault.h'), m=R('kernel/skas/mmu.c'))
MUT = {
 'other_forks':  ('c', "if (likely(!mm || READ_ONCE(mm->context.launch) != UM_LAUNCH_ZYGOTE))", "if (!mm)"),
 'any_bootstat': ('c', 'launch_arg1_is("--record_boot_complete")', '1'),
 'no_give_back': ('c', '	launch_give_back();\n', ''),
 'one_record':   ('m', '	if (mm->context.launch > 0)\n		mm->context.launch = 0;\n', ''),
 'never_over':   ('c', '	return now - l->start > 0 && ', '	return 0 && '),
 'run_any':      ('c', 'if (t->addr - t->addr_last - 1 < LAUNCH_NEAR)', 'if (t->addr - t->addr_last < LAUNCH_NEAR)'),
 'slow_twice':   ('c', '		atomic_long_add(now - t0, &l->slow_t);\n	} else {\n', '		atomic_long_add(now - t0, &l->slow_t);\n	} {\n'),
 'name_raw':     ('c', "b[n++] = l->comm[i] > ' ' && l->comm[i] < 127 ? l->comm[i] : '_';", 'b[n++] = l->comm[i];'),
 'any_owner':    ('c', 'if (likely(READ_ONCE(l->mm) == mm))', 'if (1)'),
 'take_twice':   ('c', 'cmpxchg(&l->state, was, L_CLOSING) != was)', '(sched_yield(), l->state = L_CLOSING, 0))'),
}
if M:
    v, a, b = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
bare = lambda s: re.sub(r'^#include.*\n', '', s, flags=re.M)
cut = lambda s, a, b: s[s.index(a):s.index(b, s.index(a))]
W = lambda f, s: open(O + '/' + f, 'w').write(s)
W('hdr.inc', cut(F['f'], 'enum um_fault_kind {', 'extern void um_fault_note_kind').replace('struct vm_area_struct *', 'void *'))
W('launch.inc', bare(F['l']) + bare(F['c']))
W('ctx.inc', cut(F['m'], '	if (mm->context.launch > 0)' if M != 'one_record' else '	mm->context.maps_counted = 0;', '\n	/*').replace('mm->', 'me.mm->').replace('me.mm->context.maps_counted = 0;', ''))
if not M: W('muts', ''.join(m + '\n' for m in MUT))
