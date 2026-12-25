// /dev/ion for Android 10 and 11 (patch 0127): on which boots it is there, and that it answers as their libion.so wants.
// On top of the test of the heap it takes the pages from. One child process per boot. Host only, never boots anything.
#define main dmaheap_main
#include "../dmaheap/dmaheap_test.c"
#undef main
#include "ion_shim.h"

unsigned long totalram = 2 * NPAGES;
static struct miscdevice *misc;
static int fail_misc;
int misc_register(struct miscdevice *m)
{
	if (fail_misc)
		return -ENOMEM;
	WARN_ON(misc);
	EQ(strcmp(m->name, "ion"), 0);
	misc = m;
	return 0;
}
int param_get_bool(char *buf, const struct kernel_param *kp) { return sprintf(buf, "%c\n", *(bool *)kp->arg ? 'Y' : 'N'); }
long compat_ptr_ioctl(struct file *f, unsigned cmd, unsigned long arg) { return misc->fops->unlocked_ioctl(f, cmd, arg); }

// The interface as the images' libion.so has it, written down from its code and not taken from the driver
struct alloc { u64 len; u32 heaps, flags, fd, unused; };
struct heap { char name[32]; u32 type, id, r0, r1, r2; };
struct query { u32 cnt, r0; u64 heaps; u32 r1, r2; };
#define NEW_ALLOC	0xc0184900u
#define FREE		0xc0044901u
#define QUERY		0xc0184908u
#define ABI		0x80044909u

static long ion(unsigned cmd, void *p) { struct file f = { 0 }; return misc->fops->unlocked_ioctl(&f, cmd, (unsigned long)p); }

static const struct { const char *line, *param; int layout, there, late; } ION[] = {
	/* boot, um_ion= on it, co-hosted layout; device after the boot; what a later write of 1 says */
	{ "", NULL, 1, 0, 0 },
	{ "", "0", 1, 0, 0 },
	{ "", "1", 1, 1, 0 },
	{ "", "rubbish", 1, 0, 0 },
	{ "um_dmaheap=0", NULL, 1, 0, -ENODEV },
	{ "um_dmaheap=0", "1", 1, 0, -ENODEV },
	{ "kgslpt=1", "1", 1, 0, -ENODEV },	/* that name is the host's heap */
	{ "kgslpt=1", NULL, 1, 0, -ENODEV },
	{ "kgslpt=1", "1", 0, 1, 0 },
};

static void ion_boot(int i)
{
	cohost_layout = ION[i].layout;
	if (ION[i].param)
		EQ(set_um_ion(ION[i].param), strcmp(ION[i].param, "rubbish") ? 0 : -EINVAL);
	EQ(!!misc, 0);			/* the command line is read before there are devices */
	boot(ION[i].line);
	EQ(ic_ion_init(), 0);
	EQ(!!misc, ION[i].there);
	EQ(um_ion_reads(), ION[i].there);
	EQ(!!strstr(klog, "/dev/ion"), ION[i].there || (ION[i].param && *ION[i].param == '1'));
	EQ(set_um_ion("rubbish"), -EINVAL);
	EQ(set_um_ion("0"), ION[i].there ? -EBUSY : 0);
	fail_misc = 1;
	if (!ION[i].there && !ION[i].late)
		EQ(set_um_ion("1"), -ENOMEM);	/* and it can be tried again */
	fail_misc = 0;
	EQ(set_um_ion("1"), ION[i].late);
	EQ(set_um_ion("1"), ION[i].late);
	EQ(!!misc, !ION[i].late);
	EQ(um_ion_reads(), !ION[i].late);
	EQ(set_um_ion("0"), ION[i].late ? 0 : -EBUSY);
}

static void ion_calls(void)
{
	struct alloc a = { .len = 8192, .heaps = ~0u, .flags = 1, .fd = 77 };
	static const unsigned OLD[] = { FREE, 0xc0204900, 0xc0104902, 0xc0084902, 0xc0084904, 0xc0084905, 0xc0084907, 0xc0104906, 0 };
	struct heap h[3];
	struct query q = { 0 };
	int zero = 0, base;
	u32 abi = 0;

	boot("");
	EQ(ic_ion_init(), 0);
	EQ(set_um_ion("1"), 0);
	base = live;
	/* ion_is_legacy(): any other answer and libion goes for handles */
	for (size_t i = 0; i < ARRAY_SIZE(OLD); i++)
		EQ(ion(OLD[i], &zero), -ENOTTY);
	/* what C2AllocatorIon does */
	EQ(ion(NEW_ALLOC, &a), 0);
	EQ(a.fd, 5);
	EQ(a.len, 8192);
	EQ(pages_out, 2);
	map(0, 2);
	dma_buf_put(last_buf);
	EQ(pages_out, 0);
	EQ(live, base);
	/* one heap, number 0 */
	a.heaps = 1;
	EQ(ion(NEW_ALLOC, &a), 0);
	dma_buf_put(last_buf);
	a.heaps = 0;
	EQ(ion(NEW_ALLOC, &a), -ENODEV);
	a.heaps = ~1u;
	EQ(ion(NEW_ALLOC, &a), -ENODEV);
	/* refused, nothing kept, and the caller's struct as it was */
	a = (struct alloc){ .len = 0, .heaps = 1, .fd = 77 };
	EQ(ion(NEW_ALLOC, &a), -EINVAL);
	a.len = ~0ull;
	EQ(ion(NEW_ALLOC, &a), -ENOMEM);
	a.len = (totalram / 2 + 1) * PAGE_SIZE;
	next_pfn = 0;
	memset(pages, 0, sizeof(pages));
	EQ(ion(NEW_ALLOC, &a), -ENOMEM);
	EQ(next_pfn, 0);			/* did not even try */
	a.len = 4096;
	fail_fd = 1;
	EQ(ion(NEW_ALLOC, &a), -EMFILE);
	fail_fd = 0;
	EQ(a.fd, 77);
	EQ(pages_out, 0);
	EQ(live, base);
	/* ion_query_heap_cnt(), ion_query_get_heaps(), ion_is_using_modular_heaps() */
	EQ(ion(QUERY, &q), 0);
	EQ(q.cnt, 1);
	memset(h, 0x55, sizeof(h));
	q.heaps = (uintptr_t)h;
	q.cnt = 3;
	EQ(ion(QUERY, &q), 0);
	EQ(q.cnt, 1);
	EQ(strcmp(h[0].name, "ion_system_heap"), 0);
	EQ(h[0].type | h[0].id | h[0].r0 | h[0].r1 | h[0].r2, 0);
	EQ(h[1].type, 0x55555555);		/* wrote one, not more */
	q.cnt = 0;
	EQ(ion(QUERY, &q), -EINVAL);
	q.cnt = 1;
	q.r2 = 1;
	EQ(ion(QUERY, &q), -EINVAL);
	EQ(ion(ABI, &abi), 0);
	EQ(abi, 2);
	EQ(misc->fops->compat_ioctl != NULL, 1);
}

int main(void)
{
	int n = ARRAY_SIZE(ION), st, failed = 0;

	for (int i = 0; i <= n; i++) {
		fflush(stdout);
		pid_t p = fork();

		if (!p) {
			if (i < n)
				ion_boot(i);
			else
				ion_calls();
			if (bad)
				printf("  in %s um_ion=%s\n%s", i < n ? ION[i].line : "calls", i < n && ION[i].param ? ION[i].param : "(not given)", klog);
			fflush(stdout);
			_exit(!!bad);
		}
		waitpid(p, &st, 0);
		failed += st != 0;
	}
	printf("%s: /dev/ion on %d boots, and its calls: %d failed\n", failed ? "FAIL" : "ok", n, failed);
	return !!failed;
}
