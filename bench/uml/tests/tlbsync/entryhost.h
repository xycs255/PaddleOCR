/* The host for entry_test.c: one address space per guest process; the guest's own accesses take part in it, see touch() */
#define NMM 4
#define NSLOT 48
static __thread int home_ = -1;		/* which process this thread lives in; -1: none of the guests' */
static unsigned long host[NMM][NSLOT];	/* 0, or page + 1 */
static spinlock_t hostl[NMM];		/* the host's mmap lock, or a TLB's idea of "at once" */
static long nmmap, nshoot;
static int fail_map, fail_unmap;
static int slot(unsigned long a);
static int kern_map(struct mm_id *i, unsigned long v, unsigned long l, int p, int fd, unsigned long long o)
{
	if (home_ < 0)
		die("mapped from outside");
	jitter();
	guard(spinlock)(&hostl[home_]);
	for (; l; l -= PAGE_SIZE, v += PAGE_SIZE, o += PAGE_SIZE)
		host[home_][slot(v)] = p & UM_PROT_READ ? (o - DATA) / PAGE_SIZE + 1 : 0;
	__sync_fetch_and_add(&nmmap, 1);
	return 0;
}
static int host_drop(int h, unsigned long a, unsigned long l)
{
	guard(spinlock)(&hostl[h]);
	for (int s = 0; s < NSLOT; s++)
		if (0x10000000UL + s * PAGE_SIZE - a < l)
			host[h][s] = 0;
	return 0;
}
static int os_cohost_drop(unsigned long a, unsigned long l) { jitter(); if (home_ < 0) die("unmapped from outside"); return host_drop(home_, a, l); }
static int os_cohost_drop_wide(unsigned long a, unsigned long l, unsigned long t) { return os_cohost_drop(a, l); }
static int os_cohost_shoot(int c, int h, unsigned long a, unsigned long l) { jitter(); __sync_fetch_and_add(&nshoot, 1); return host_drop(h - 100, a, l); }
#define os_cohost_is_borrower() (home_ >= 0)
#define os_cohost_host_pid() (home_ >= 0 ? 100 + home_ : 1)
