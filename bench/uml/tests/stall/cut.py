"""cut.py <kernel tree> <out dir> [mutation]: the code behind the "cohost: stall " lines (patches 0190, 0193), as it is."""
import sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
F = {n: open(K + '/arch/um/' + p).read() for n, p in dict(prof='kernel/cohost_prof.c', time='kernel/time.c',
     h='include/shared/cohost_prof.h', os='os-Linux/cohost.c').items()}
MUT = {
 'edge':          ('prof', 'stall = unlikely(stall && late_ns >= STALL_NS);', 'stall = unlikely(stall && late_ns > STALL_NS);'),
 'any_late':      ('prof', 'stall = unlikely(stall && late_ns >= STALL_NS);', 'stall = unlikely(stall && late_ns);'),
 'no_switch':     ('prof', '	stall = READ_ONCE(cohost_stall_log);\n', '	stall = true;\n'),
 'no_switch_off': ('prof', 'if (unlikely(ns >= STALL_NS) && READ_ONCE(cohost_stall_log))\n', 'if (unlikely(ns >= STALL_NS))\n'),
 'no_switch_hand': ('prof', 'if (unlikely(ns >= STALL_NS) && READ_ONCE(cohost_stall_log)) {', 'if (unlikely(ns >= STALL_NS)) {'),
 'ran_only_late': ('prof', '	if (stall)\n		ran = os_prof_ran();', '	if (stall && late_ns >= STALL_NS)\n		ran = os_prof_ran();'),
 'no_idle':       ('prof', '		if (stall) {\n', '		if (0) {\n'),
 'idle_irqs':     ('prof', 'prof_stall(cpu, &h, late_ns, ran, 0);', 'prof_stall(cpu, &h, late_ns, ran, irqs_off);'),
 'replay_irqs':   ('prof', 'prof_stall(cpu, &d->hit, ns, os_prof_ran(), 1);', 'prof_stall(cpu, &d->hit, ns, os_prof_ran(), 0);'),
 'steal_wraps':   ('prof', 'ran < ns ? min_t(u64, div_u64(ns - ran, NSEC_PER_MSEC), U32_MAX) : 0', 'div_u64(ns - ran, NSEC_PER_MSEC)'),
 'steal_is_ran':  ('prof', 'div_u64(ns - ran, NSEC_PER_MSEC), U32_MAX) : 0', 'div_u64(ran, NSEC_PER_MSEC), U32_MAX) : 0'),
 'no_mark':       ('prof', 'mark = how_mark[s->hit.how & HOW_MASK];', ';'),
 'no_limit':      ('prof', '	said += n;\n', ''),
 'said_for_ever': ('prof', '	if (!said || time_after_eq(jiffies, since + every)) {', '	if (!said) {'),
 'never_rare':    ('prof', ' ? HZ : 60 * HZ;', ' ? HZ : HZ;'),
 'rare_at_once':  ('prof', 'prof_stalls_said < STALL_MANY ?', 'prof_stalls_said < 2 ?'),
 'shortest':      ('prof', 'top[i - 1].ms < s->ms', 'top[i - 1].ms > s->ms'),
 'one_more':      ('prof', 'n = min(n + 1, room);', 'n = min(n + 1, room + 1);'),
 'ring_over':     ('prof', '>= STALL_RING)', '> STALL_RING)'),
 'not_counted':   ('prof', '	WRITE_ONCE(r->all, r->all + 1);\n	if (head - smp_load_acquire(&r->tail) >= STALL_RING)\n		return;\n',
                   '	if (head - smp_load_acquire(&r->tail) >= STALL_RING)\n		return;\n	WRITE_ONCE(r->all, r->all + 1);\n'),
 'early_head':    ('prof', '	smp_store_release(&r->head, head + 1);\n	smp_store_release(&cohost_stall_new, 1);\n}', '}'),
 'always_queue':  ('prof', '	if (xchg(&cohost_stall_new, 0))\n', ''),
 'no_say':        ('time', '		cohost_stall_say();\n', '		(void) 0;\n'),
 # 0193: what the kernel's mappings had to do with it, and who called an atomic
 'kvm_none':      ('prof', '	prof_kvm_find(&r->rec[head % STALL_RING].kvm, ns);\n', ''),
 'kvm_any_time':  ('prof', 'os_prof_ns(now - c.end) >= ns)', '0)'),
 'kvm_shortest':  ('prof', 'c.ticks > to->ticks)', '(!to->ticks || c.ticks < to->ticks))'),
 'kvm_all_short': ('prof', '	if (likely(os_prof_ns(ticks) < STALL_NS / 2))\n		return;\n', ''),
 'kvm_no_look':   ('prof', 'if (READ_ONCE(k->end) == c.end && ', 'if ('),
 'kvm_swapped':   ('prof', '[KVO_FULL] = "full", [KVO_LAP] = "lap"', '[KVO_FULL] = "lap", [KVO_LAP] = "full"'),
 'atomic_itself': ('prof', '	if (prof_is_atomic(pc)) {\n', '	if (0) {\n'),
 'atomic_end':    ('prof', 'pc < prof_atomics[i].to)', 'pc <= prof_atomics[i].to)'),
 'ran_total':     ('os', '	return prof_ran - was;', '	return prof_ran;'),
 'ran_wall':      ('os', 'CLOCK_THREAD_CPUTIME_ID, &ts);\n	return ts.tv_sec', 'CLOCK_MONOTONIC, &ts);\n	return ts.tv_sec'),
}
if M == 'early_head':	# the record is written after the head says so
    a = '	r->rec[head % STALL_RING] = '; s = F['prof']; assert s.count(a) == 1
    v, x, y = MUT[M]; assert s.count(x) == 1
    F['prof'] = s.replace(x, y).replace(a, '	smp_store_release(&r->head, head + 1);\n	smp_store_release(&cohost_stall_new, 1);\n' + a)
elif M:
    v, a, b = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
def cut(n, a, b): s = F[n]; i = s.index(a); return s[i:s.index(b, i + len(a))]
W = lambda f, *p: open(O + '/' + f, 'w').write('\n'.join(p) + '\n')
W('types.inc', cut('h', 'enum {\n	PROF_IDLE', 'extern int cohost_prof_on;'), cut('h', 'enum {\n	KVO_NONE', 'extern void cohost_prof_kvm('), cut('prof', '#define PROF_FNS', '/* the interval that runs'),
  cut('prof', '/* what a tick hit */', 'static void prof_add('))
W('site.inc', cut('prof', '/*\n * libgcc\'s or', '/* stopped behind'), cut('prof', 'static unsigned long prof_site(', 'static void prof_add_fn('))
W('code.inc', cut('prof', 'static bool cohost_stall_log', '/* time.c, on the CPU'), cut('prof', 'static int prof_hist(', '/*\n * to gets this CPU'))
W('timer.inc', cut('time', '	evt->event_handler(evt);', '	return IRQ_HANDLED;'))
W('os.inc', cut('os', 'static unsigned long long pin_cputime(void)', '/*\n * It fails every time'),
  cut('os', 'static __thread unsigned long long prof_ran;', '\n'), cut('os', 'unsigned long long os_prof_ran(void)', '/*\n * Android filters'))
# a borrower begins with its creator's TLS
assert '	prof_ran = 0;\n' in cut('os', '	os_signals_thread_reset();\n	self_home = home;', 'own_timer_create();')
if not M: W('muts', *MUT)
