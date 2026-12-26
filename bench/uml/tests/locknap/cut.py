"""cut.py <kernel tree> <out dir> [mutation]: the real code as it is, without its includes, broken in one place if asked."""
import re, os, sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
F = {n: open(K + '/' + p).read() for n, p in dict(
    types='include/asm-generic/qspinlock_types.h', gen='include/asm-generic/qspinlock.h', arch='arch/arm64/um/asm/qspinlock.h',
    slow='kernel/locking/qspinlock.c', slowh='kernel/locking/qspinlock.h', naph='arch/um/include/asm/lock_nap.h',
    nap='arch/um/kernel/lock_nap.c', os='arch/um/os-Linux/lock_nap.c').items()}
MUT = {  # name: (file, from, to, the test that finds it)
 'steals':      ('nap', '		if (!val && atomic_try', '		if (atomic_try', 'excl 100'),
 'two_steps':   ('nap', 'atomic_try_cmpxchg_acquire(&lock->val, &val, _Q_LOCKED_VAL)', '({ atomic_set(&lock->val, _Q_LOCKED_VAL); 1; })', 'excl 100'),
 'gives_up':    ('nap', '		um_lock_relax(&w);\n', '		um_lock_relax(&w);\n		if (w.napped)\n			return;\n', 'excl 100'),
 'not_asked':   ('arch', '	um_virt_spin_lock(lock);\n', '', 'excl 100'),
 'always_on':   ('arch', 'if (likely(READ_ONCE(um_lock_nap_us) <= 0))', 'if (0)', 'off'),
 'header_gone': ('arch', '	if (likely(READ_ONCE(um_lock_nap_us) <= 0))\n', '', 'long'),
 'never_naps':  ('naph', '!(++w->rounds & 15)', '0', 'long'),
 'naps_at_once':('nap', '(unsigned long long) us * NSEC_PER_USEC', '0', 'short'),
 'naps_twice':  ('nap', 'w->napped ? min(NAP_AGAIN_US, um_lock_nap_us) : um_lock_nap_us', 'w->napped ? 0 : um_lock_nap_us', 'again'),
 'long_naps':   ('os', '{ 0, 40000 }', '{ 0, 40000000 }', 'long'),
 'slack_once':  ('os', '		slack_set = 0;\n', '		;\n', 'slack'),
 'slack_never': ('os', 'PR_SET_TIMERSLACK, 1)', 'PR_SET_TIMERSLACK, 50000)', 'slack'),
 'errno':       ('os', '	return x0;\n', '	return errno = 99, x0;\n', 'long'),
}
if M:
    v, a, b, _ = MUT[M]; assert F[v].count(a) == 1, (M, F[v].count(a)); F[v] = F[v].replace(a, b)
bare = lambda s: re.sub(r'^#include (<(?!asm/qspinlock|asm-generic/qspinlock)|").*\n', '', s, flags=re.M)
def W(p, s): os.makedirs(os.path.dirname(O + '/' + p), exist_ok=True); open(O + '/' + p, 'w').write(s)
W('asm-generic/qspinlock_types.h', bare(F['types'])); W('asm-generic/qspinlock.h', bare(F['gen'])); W('asm/qspinlock.h', bare(F['arch']))
a = 'static DEFINE_PER_CPU_ALIGNED(struct qnode, qnodes[_Q_MAX_NODES]);\n'; assert F['slow'].count(a) == 1
W('slow.inc', bare(F['slowh']).replace('*qnodes)', '*nodes)').replace('&qnodes[idx].mcs', '&nodes[idx].mcs') + bare(F['slow']).replace(a, ''))
W('nap.inc', bare(F['naph']) + bare(F['nap']))
# the arm64 half, with this machine's own way into the host
s = bare(F['os']).replace('#ifdef __aarch64__', '#if 1')
i, j = s.index('	register long x8'), s.index('	return ', s.index('	asm volatile("svc'))
W('os.inc', s[:i] + '	long x0;\n\n	asm volatile("syscall" : "=a" (x0) : "a" (nr), "D" (a0), "S" (a1) : "rcx", "r11", "memory");\n' + s[j:])
if not M: W('muts', ''.join('%s %s\n' % (m, MUT[m][3]) for m in MUT))
