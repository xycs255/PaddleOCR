/* The host for kvmlog_test.c: this one, with its real mmap() and munmap(). The pages are a memfd's */
#include <sys/mman.h>
#include <sys/syscall.h>
static int memfd_;
static __thread int is_borrower;
static __thread int refuse_;		/* one mmap() in so many is refused */
static __thread long nmap, nunmap;
static void between(void);		/* somebody else runs here, if the test says so */
static int os_map_memory(void *v, int fd, unsigned long long off, unsigned long l, int r, int w, int x)
{
	void *p;

	(void)x; (void)fd;
	nmap++;
	if (refuse_ && !rnd(refuse_)) return -ENOMEM;
	between();
	p = (void *) syscall(SYS_mmap, v, l, (r ? PROT_READ : 0) | (w ? PROT_WRITE : 0), MAP_SHARED | MAP_FIXED | MAP_NORESERVE, memfd_, off - DATA);
	between();
	return p == MAP_FAILED ? -errno : 0;
}
static int os_unmap_memory(void *v, unsigned long l) { nunmap++; between(); return syscall(SYS_munmap, v, l) ? -errno : 0; }
static int os_cohost_drop(unsigned long a, unsigned long l) { die("no guest here"); return 0; }
static int os_cohost_drop_wide(unsigned long a, unsigned long l, unsigned long t) { die("no guest here"); return 0; }
static int os_cohost_shoot(int c, int h, unsigned long a, unsigned long l) { die("no guest here"); return 0; }
static void os_cohost_unmap_guest_mem(void) { die("no guest here"); }
#define os_cohost_is_borrower() is_borrower
void os_cohost_kvm_unmapped(unsigned long start, unsigned long len);
