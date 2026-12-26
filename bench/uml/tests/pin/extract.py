# 把真的交接代码从 cohost.c 里原样抠出来，和 pin-test.c 编在一起
import re,sys
s=open(sys.argv[1]+'/arch/um/os-Linux/cohost.c').read(); h=open(sys.argv[1]+'/arch/um/include/shared/os.h').read()
M=sys.argv[3] if len(sys.argv)>3 else 'real'
n=open(sys.argv[1]+'/arch/um/kernel/lock_nap.c').read(); nh=open(sys.argv[1]+'/arch/um/include/asm/lock_nap.h').read()
MUT={
 'off_ticks':('s','late = 0;\n\n	if (!cohost_pin) {','late = 0;\n\n	if (0) {'),
 'off_idle':('s','	unsigned long long now;\n\n	if (!cohost_pin) {','	unsigned long long now;\n\n	if (0) {'),
 'stays_bound':('s','bound ? &soon : NULL','NULL'),
 'pin_not_told':('s','		if (core < 0)\n			__atomic_store_n(&h->pin, 0, __ATOMIC_RELAXED);\n',''),
 'told_late':('s','		__atomic_store_n(&h->pin, now, __ATOMIC_SEQ_CST);\n	}\n	pc->sets++;\n	if (!syscall(__NR_sched_setaffinity, tid, sizeof(m), m)) {','	}\n	pc->sets++;\n	if (!syscall(__NR_sched_setaffinity, tid, sizeof(m), m)) {\n		if (core >= 0) { usleep(300); h->pin = core + 1; }'),
 'lock_two':('n','if (!val && atomic_try_cmpxchg_acquire(&lock->val, &val, _Q_LOCKED_VAL))','if ((atomic_set(&lock->val, 1), 1))'),
 'fail_unseen':('s','if (!syscall(__NR_sched_setaffinity, tid, sizeof(m), m)) {\n\t\t/* after','if (syscall(__NR_sched_setaffinity, tid, sizeof(m), m), 1) {\n\t\t/* after')}
if M!='real':
    v,a,b=MUT[M]; assert globals()[v].count(a)==1,(M,globals()[v].count(a)); globals()[v]=globals()[v].replace(a,b)
def cut(t,a,b,inc=False):
    i=t.index(a); j=t.index(b,i); return t[i:j+(len(b) if inc else 0)]
o=['/* os.h */', cut(h,'struct os_spin_hist {','};\n',True), cut(h,'struct os_cohost_home {','};\n',True), 'extern struct os_cohost_home *os_cohost_self(void);',
 '#define OS_SPIN_MAX_US 200', cut(h,'struct os_wake_stats {','};\n',True), cut(h,'extern int cohost_pin;','extern void os_cohost_pin_core(int core, struct os_pin_core *o);\n',True)]
open(sys.argv[2]+'/x-os.h','w').write('\n'.join(o))
c=[cut(s,'#define COHOST_MAX_CPUS	64','struct os_cohost_home *os_cohost_self(void)'),
 cut(s,'/* Who runs each CPU: a borrower','void os_cohost_holder('),
 cut(s,'long cohost_park_us;\n','/*\n * C1.8b: where a kernel-process CPU thread waits'),
 cut(s,'/*\n * From __switch_to(): me is','/*\n * C1.10b: the CPU'),
 cut(s,'static struct {\n	unsigned long long at, interval;','/*\n * Kernel vmalloc space (task stacks'),
 cut(s,'/*\n * cohost_pin: a tick, in the handler','unsigned long long os_prof_clock(void)')]
open(sys.argv[2]+'/x-cohost.c','w').write('\n'.join(c).replace('"yield"','"nop"'))	# 电脑没有 yield

open(sys.argv[2]+'/x-nap.c','w').write(re.sub(r'#include.*','',nh)+cut(n,'#define NAP_AGAIN_US','#ifdef CONFIG_QUEUED').replace('__lockfunc','')+cut(n,'void __lockfunc um_virt_spin_lock','#endif').replace('__lockfunc',''))
