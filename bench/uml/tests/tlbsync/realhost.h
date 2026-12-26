/* The host for kern_test.c: this one, with its real mmap(), munmap() and vm.max_map_count. The pages are a memfd's */
#include <sys/mman.h>
static int memfd_, borrower = 1, hold_n, hold_max;
static long nmap, nunmap, nlogged, nwhole;
static int fail_map, fail_unmap;
static void unmapped_logged(unsigned long a, unsigned long l);
static int os_map_memory(void *v, int fd, unsigned long long off, unsigned long l, int r, int w, int x)
{
	void *p = mmap(v, l, (r ? PROT_READ : 0) | (w ? PROT_WRITE : 0), MAP_SHARED | MAP_FIXED | MAP_NORESERVE, memfd_, off - DATA);

	nmap++; hold_n += irqs_off;
	(void)x;
	return p == MAP_FAILED ? -errno : 0;
}
static int os_unmap_memory(void *v, unsigned long l) { nunmap++; hold_n += irqs_off; return munmap(v, l) ? -errno : 0; }
static __thread int refuse;	/* tests/mremap: this thread's next one is refused */
static int os_cohost_drop(unsigned long a, unsigned long l) { if (refuse) { refuse = 0; return -ENOMEM; } nunmap++; hold_n += irqs_off; return munmap((void *)a, l) ? -errno : 0; }
static int os_cohost_drop_wide(unsigned long a, unsigned long l, unsigned long t) { hold_n += irqs_off; nunmap++; return munmap((void *)a, l) ? -errno : 0; }
static int os_cohost_shoot(int c, int h, unsigned long a, unsigned long l) { die("shoot"); return 0; }
static void os_cohost_kvm_unmapped(unsigned long a, unsigned long l) { nlogged++; unmapped_logged(a, l); }
static void os_cohost_unmap_guest_mem(void) { if (!borrower) die("the kernel process has no guest"); nwhole++; os_cohost_drop(0x10000000UL, TASK_SIZE - 0x10000000UL); }
#define os_cohost_is_borrower() borrower
