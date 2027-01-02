"""cut.py <kernel tree> <out dir> [mutation]: the code behind the "cohost: profile" lines that say why, as it is."""
import os, re, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
F = {n: open(K + '/arch/um/' + p).read() for n, p in dict(prof='kernel/cohost_prof.c', maps='kernel/maps_count.c',
     mem='os-Linux/mem.c', h='include/asm/cohost.h', tl='include/asm/tlbflush.h', flt='include/asm/um_fault.h', kv='include/shared/cohost_prof.h').items()}
MUT = {
 'hist_edge':      ('prof', 'ns >= us[i] * (u64) NSEC_PER_USEC', 'ns > us[i] * (u64) NSEC_PER_USEC', 'sched'),
 'sched_rt':       ('prof', 'n[2][i] += b[cpu].run_hist[1][i]', 'n[2][i] += b[cpu].run_hist[0][i]', 'sched'),
 'room_one_buf':   ('prof', 'struct prof_room *r = prof_room[READ_ONCE(prof_live)];', 'struct prof_room *r = prof_room[0];', 'rooms'),
 'room_two_slots': ('prof', 'old = cmpxchg(&r->tgid, 0, tgid);', 'old = r->tgid; sched_yield(); r->tgid = old ?: tgid;', 'rooms'),
 'room_off':       ('prof', '	if (!READ_ONCE(cohost_prof_on) || !tgid)\n', '	if (!tgid)\n', 'rooms'),
 'cols':           ('prof', '		if (n < PROF_COLS - t->len) {\n', '		if (1) {\n', 'lines'),
 'lines':          ('prof', 'PROF_LINES	20', 'PROF_LINES	19', 'lines'),
 'kvm_side':       ('prof', 'const long *k = &v[PROF_KVM + i * KVS_CNTS];', 'const long *k = &v[PROF_KVM];', 'lines'),
 'direct_off':     ('prof', '	if (um_direct_mode) {', '	if (1) {', 'lines'),
 'direct_order':   ('prof', 'd[UMD_NO + UMD_SVC], d[UMD_NO + UMD_WEAK]', 'd[UMD_NO + UMD_WEAK], d[UMD_NO + UMD_SVC]', 'lines'),
 'gfas_silent':    ('prof', '	um_gfas_counts(&v[PROF_GFAS]);\n', '', 'lines'),
 'gfas_order':     ('prof', 'v[PROF_GFAS + GF_MAP_PAGES], v[PROF_GFAS + GF_MAP_DIRTY]', 'v[PROF_GFAS + GF_MAP_DIRTY], v[PROF_GFAS + GF_MAP_PAGES]', 'lines'),
 'gfas_always':    ('prof', '	if (v[PROF_GFAS + GF_MAPS])\n', '	if (1)\n', 'lines'),
 'kept_silent':    ('prof', '	v[PROF_REF_KEPT] = atomic_long_read(&um_ref_kept);\n', '', 'lines'),
 'early_silent':   ('prof', '	v[PROF_EARLY_RUNS] = atomic_long_read(&um_fork_early_runs);\n', '', 'lines'),
 'early_always':   ('prof', '	if (v[PROF_EARLY_PAGES])\n', '	if (1)\n', 'lines'),
 'gc_silent':      ('prof', '	v[PROF_GC_LATE] = atomic_long_read(&um_gc_stats.late);\n', '', 'lines'),
 'gc_always':      ('prof', '	if (v[PROF_GC_MOVES] || v[PROF_UFFD_PAGES] || v[PROF_UFFD_SINGLES]) {\n', '	if (1) {\n', 'lines'),
 'gc_order':       ('prof', 'v[PROF_UFFD_PAGES], v[PROF_UFFD_BLOCKS], v[PROF_UFFD_LARGE]', 'v[PROF_UFFD_BLOCKS], v[PROF_UFFD_PAGES], v[PROF_UFFD_LARGE]', 'lines'),
 'delta':          ('prof', 'i < PROF_CNTS; i++)\n		v[i] -=', 'i < UM_PROF_CNTS; i++)\n		v[i] -=', 'lines'),
 'pool_silent':    ('prof', '	v[PROF_POOL_SHORT] = atomic_long_read(&cohost_pool_short);\n', '	v[PROF_POOL_SHORT] = 0;\n', 'lines'),
 'pool_order':     ('prof', 'entries, tlses, want,', 'tlses, entries, want,', 'lines'),
 'stalls_order':   ('prof', 'v[PROF_UM_STALLS + UM_STALL_RUN],', 'v[PROF_UM_STALLS + UM_STALL_POOL],', 'lines'),
 'compact_silent': ('prof', '	v[PROF_COMPACT_STALLS] = prof_vm_event(COMPACTSTALL);\n', '', 'lines'),
 'stalls_first':   ('prof', 'prof_item(t, "; pools entry', 'prof_item(t, " stalls 0; pools entry', 'lines'),
 'mem2_stacks':    ('prof', 'stacks = kstack + held;', 'stacks = kstack;', 'lines'),
 'mem2_pcp':       ('prof', 'cpu)->count), 0);', 'cpu)->count), 0) * 0;', 'lines'),
 'mem2_minus':     ('prof', 'totalram_pages() - min(known, totalram_pages())', 'totalram_pages() - known', 'lines'),
 'mem2_swapcache': ('prof', '	known -= global_node_page_state(NR_SWAPCACHE);', '	;', 'lines'),
 'mem2_zs':        ('prof', 'pcpu_nr_pages() + zs;', 'pcpu_nr_pages();', 'lines'),
 'mem2_stackwin':  ('prof', '			  s.held >> 20);', '			  s.held >> 10);', 'lines'),
 'maps_twice':     ('maps', '	WRITE_ONCE(mm->context.maps_counted, 1);\n', '', 'maps'),
 'maps_no_end':    ('maps', '	if (atomic_dec_return(&maps_left) < 0)\n', '	if (0)\n', 'maps'),
 'maps_lock_left': ('maps', '	if (got)\n		mmap_read_unlock(c->mm);\n', '', 'maps'),
 'maps_busy_left': ('maps', '	clear_bit_unlock(0, &maps_busy);\n', '	;\n', 'maps'),
 'maps_name':      ('maps', 'strstarts(an->name, "dalvik-")', 'strstarts(an->name, "dalvik")', 'maps'),
 'maps_no_copies':  ('maps', '		c->cow_n++;\n', '', 'maps'),
 'maps_shm_copies': ('maps', 'if (vma_is_shmem(vma)) {', 'if (0) {', 'maps'),
 'maps_no_page':    ('maps', '		if (pte_present(val) && pfn_valid(pte_pfn(val)))\n', '', 'maps'),
 'maps_direct':    ('maps', '		c->direct_pages += pages;\n', '		c->direct_pages++;\n', 'maps'),
 'maps_batch':     ('mem', '	if (m)\n		fn(arg, at, m);\n', '', 'maps'),
 'maps_carry':     ('mem', '				at[m][0] = at[m][1] = k = 0;\n', '				k = 0;\n', 'maps'),
}
if M:
    v, a, b, _ = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
def cut(n, a, b): s = F[n]; i = s.index(a); return s[i:s.index(b, i + 1)]
bare = lambda s: re.sub(r'^#include.*\n', '', s, flags=re.M)
W = lambda f, *p: open(O + '/' + f, 'w').write('\n'.join(p))
# how many lines the sections of a report may begin, all together: patches add sections, each with its own idea of PROF_LINES
fmt = cut('prof', 'static void prof_format(', '\nstatic ')
top = re.search(r'prof_put_fns\(t, s, b, (\d+)', fmt).group(1)
n = [re.sub(r'pass \? 1 : 2', '3', x) for x in re.findall(r'\tprof_section\(t, .*?, ([^,]+)\);', F['prof'])]
W('sum.inc', '#define SECTIONS (%s)' % ' + '.join(top if x == 'lines' else x for x in n), '#define HAS_SCHED %d' % ('prof_put_sched(t, b);' in fmt),
  '#define HAS_PIN %d' % ('prof_put_pin(t);' in fmt), '#define HAS_SCHED_OR_PIN %d' % ('"sched", 1' in F['prof'] or '"pin", 1' in F['prof']))
# um_direct= has a line of its own and one for the mappings, if this tree has it
D = K + '/arch/um/include/asm/um_direct.h'
F['dh'] = open(D).read() if os.path.exists(D) else ''
F['us'] = open(K + '/include/linux/um_stalls.h').read()
F['gf'] = open(K + '/arch/um/include/asm/um_gfas.h').read()
W('direct.inc', '#define HAS_DIRECT %d' % bool(F['dh']), *(['#define CONFIG_UML_DIRECT 1', cut('dh', 'enum um_direct_why {', '#ifdef CONFIG_UML_DIRECT')] if F['dh'] else ['enum { UMD_CNTS = 1 };']))
W('hdr.inc', cut('h', 'enum um_prof_counter {', 'struct um_prof_cnt {'), cut('tl', 'struct um_lazy_stats {', 'extern struct um_lazy_stats'),
  cut('tl', 'struct um_sync_stats {', 'extern struct um_sync_stats'), cut('tl', 'struct um_flush_stats {', 'extern struct um_flush_stats'), cut('tl', 'struct um_gc_stats {', 'extern struct um_gc_stats'), cut('tl', 'struct um_uffd_stats {', 'extern struct um_uffd_stats'),
  cut('flt', 'enum um_fault_kind {', '/* in thread_struct'), cut('kv', 'enum {\n	KVS_REPLAYS', 'extern struct cohost_kvm_stat'), cut('gf', 'enum um_gfas_cnt', '\n'), cut('us', 'enum um_stall {', 'extern atomic_long_t'))
W('prof.inc', cut('prof', '#define PROF_ROOMS', '/*\n * ---- the report'), cut('prof', '#define PROF_LINES', '/* one of the samples'),
  cut('prof', 'static void prof_begin(', 'static int prof_rank_key('), cut('prof', 'enum {\n	PROF_FLT', 'static void prof_cnt_read(long *v)'),
  cut('prof', 'static unsigned long prof_ms(', '/*\n * cohost_pin, also -1:'),
  cut('prof', '/* less than so many us', '/* one CPU, one interval'), cut('prof', 'static int prof_hist(', '/* The new holder'),
  '''struct prof_cpu { u32 hand_hist[PROF_HIST], run_hist[2][PROF_HIST]; u64 run_ns[2]; u32 run_ui; };''', cut('prof', '/* how many hand-overs', '/*\n * The interval in buffer buf'))
W('maps.inc', cut('mem', 'int os_each_mapping(', 'void __init check_tmpexec'), bare(F['maps']))
if not M: W('muts', *('%s %s' % (m, MUT[m][3]) for m in MUT)); open(O + '/muts', 'a').write('\n')
