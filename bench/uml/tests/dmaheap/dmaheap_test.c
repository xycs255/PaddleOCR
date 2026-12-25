// Which /dev/dma_heap/system a boot gets (patch 0124), and what the guest's own one does with its pages.
// One child process per boot: the kernel's variables are set once. Host only, never boots anything.
#include <stdarg.h>
#include <sys/wait.h>
#include <unistd.h>
#include "kshim.h"
#include <linux/dma-heap.h>
#include <uapi/linux/dma-heap.h>

int bad, checks, live, fail_alloc, fail_class, fail_order, fail_fd, cohost_layout, borrower;
long long charged;
unsigned long um_devwin_start, um_devwin_end;
char klog[4096];

void klogf(const char *f, ...)
{
	size_t n = strlen(klog);
	va_list a;

	va_start(a, f);
	vsnprintf(klog + n, sizeof(klog) - n, f, a);
	va_end(a);
}

int kstrtobool(const char *s, bool *res)
{
	if (*s && strchr("1yYtT", *s))
		return *res = true, 0;
	if (*s && strchr("0nNfF", *s))
		return *res = false, 0;
	return -EINVAL;
}

void *kzalloc_(size_t n)
{
	if (fail_alloc && !--fail_alloc)
		return NULL;
	live++;
	return calloc(1, n ? n : 1);
}
void kfree(const void *p) { if (p) live--; free((void *)p); }
char *kasprintf(gfp_t g, const char *f, ...)
{
	char *s = kzalloc_(64);
	va_list a;

	(void)g;
	va_start(a, f);
	if (s)
		vsnprintf(s, 64, f, a);
	va_end(a);
	return s;
}

// ---- device core
static struct { unsigned major; } regions[4];
static struct { struct cdev *c; dev_t d; unsigned n; } cdevs[8];
static struct { struct class *c; dev_t d; char node[64]; umode_t mode; struct device dev; } devs[8];
static struct class *classes[4];
static int nclasses, nregions;

int alloc_chrdev_region(dev_t *d, unsigned first, unsigned n, const char *name)
{
	(void)first; (void)n; (void)name;
	for (int i = 0; i < 4; i++)
		if (!regions[i].major) {
			regions[i].major = 240 + i;
			nregions++;
			*d = MKDEV(240u + i, 0);
			return 0;
		}
	return -EBUSY;
}
void unregister_chrdev_region(dev_t d, unsigned n) { (void)n; regions[MAJOR(d) - 240].major = 0; nregions--; }
int cdev_add(struct cdev *c, dev_t d, unsigned n)
{
	for (int i = 0; i < 8; i++)
		if (!cdevs[i].c)
			return cdevs[i].c = c, cdevs[i].d = d, cdevs[i].n = n, 0;
	return -ENOMEM;
}
void cdev_del(struct cdev *c) { for (int i = 0; i < 8; i++) if (cdevs[i].c == c) cdevs[i].c = NULL; }
struct class *class_create(const char *name)
{
	struct class *c;

	if (fail_class && !--fail_class)
		return ERR_PTR(-ENOMEM);
	for (int i = 0; i < 4; i++)
		if (classes[i] && !strcmp(classes[i]->name, name))
			return ERR_PTR(-EEXIST);	// what sysfs says to the second
	c = kzalloc_(sizeof(*c));
	if (!c)
		return ERR_PTR(-ENOMEM);
	c->name = name;
	classes[nclasses++] = c;
	return c;
}
void class_destroy(struct class *c) { for (int i = 0; i < 4; i++) if (classes[i] == c) { classes[i] = NULL; nclasses--; kfree(c); } }
struct device *device_create(struct class *c, void *parent, dev_t d, void *data, const char *name)
{
	(void)parent; (void)data;
	if (IS_ERR_OR_NULL(c)) {
		printf("device_create() without a class: a crash in the kernel\n");
		bad++;
		return ERR_PTR(-EINVAL);
	}
	for (int i = 0; i < 8; i++)
		if (!devs[i].c) {
			devs[i].c = c;
			devs[i].d = d;
			devs[i].mode = 0600;
			devs[i].dev.name = name;
			char *n = c->devnode(&devs[i].dev, &devs[i].mode);
			if (!n) {
				devs[i].c = NULL;
				return ERR_PTR(-ENOMEM);
			}
			snprintf(devs[i].node, sizeof(devs[i].node), "%s", n);
			kfree(n);
			return &devs[i].dev;
		}
	return ERR_PTR(-ENOMEM);
}
void device_destroy(struct class *c, dev_t d) { for (int i = 0; i < 8; i++) if (devs[i].c == c && devs[i].d == d) devs[i].c = NULL; }

// open() by name, as ueventd makes the node: 0 and the file, or -errno
static struct file filp;
static const struct file_operations *fops;
static int dev_open(const char *node)
{
	for (int i = 0; i < 8; i++)
		if (devs[i].c && !strcmp(devs[i].node, node))
			for (int j = 0; j < 8; j++)
				if (cdevs[j].c && devs[i].d >= cdevs[j].d && devs[i].d < cdevs[j].d + cdevs[j].n) {
					struct inode ino = { MINOR(devs[i].d) };

					fops = cdevs[j].c->ops;
					return fops->open(&ino, &filp);
				}
	return -ENOENT;
}

// ---- pages
#define NPAGES 8192
struct page pages[NPAGES];
static int next_pfn, pages_out;
struct page *alloc_pages(gfp_t g, unsigned order)
{
	struct page *p = &pages[next_pfn + 3];	// blocks never touch each other

	WARN_ON(!(g & __GFP_ZERO) || (order && !(g & __GFP_COMP)));
	if (fail_order >> order & 1 || next_pfn + 3 + (1 << order) > NPAGES)
		return NULL;
	next_pfn += 3 + (1 << order);
	p->order = order;
	pages_out += 1 << order;
	return p;
}
void __free_pages(struct page *p, unsigned order)
{
	WARN_ON(p->free || (unsigned)p->order != order);
	p->free = 1;
	pages_out -= 1 << order;
}
int sg_alloc_table(struct sg_table *t, unsigned n, gfp_t g)
{
	(void)g;
	t->sgl = kzalloc_(n * sizeof(*t->sgl));
	if (!t->sgl)
		return -ENOMEM;
	t->nents = t->orig_nents = n;
	t->sgl[n - 1].last = 1;
	return 0;
}
void sg_free_table(struct sg_table *t) { kfree(t->sgl); }
void *vmap(struct page **p, int n, int f, pgprot_t prot)
{
	unsigned long *v = kzalloc_(n * sizeof(*v));

	(void)f; (void)prot;
	for (int i = 0; v && i < n; i++)
		v[i] = page_to_pfn(p[i]);
	return v;
}
static unsigned long vma_pfn[NPAGES];
static int remaps;
int remap_pfn_range(struct vm_area_struct *v, unsigned long a, unsigned long pfn, unsigned long n, pgprot_t p)
{
	(void)p;
	WARN_ON(a < v->vm_start || a + n > v->vm_end || a % PAGE_SIZE || !n || n % PAGE_SIZE);
	for (unsigned long i = 0; i < n / PAGE_SIZE; i++) {
		WARN_ON(vma_pfn[(a - v->vm_start) / PAGE_SIZE + i]);	// BUG_ON(!pte_none()) in the kernel
		vma_pfn[(a - v->vm_start) / PAGE_SIZE + i] = pfn + i;
	}
	remaps++;
	return 0;
}

// ---- dma-bufs
struct dma_buf *last_buf;
struct dma_buf *dma_buf_export(const struct dma_buf_export_info *i)
{
	struct dma_buf *b = kzalloc_(sizeof(*b));

	if (!b)
		return ERR_PTR(-ENOMEM);
	EQ(strcmp(i->exp_name, "system"), 0);
	b->ops = i->ops;
	b->size = i->size;
	b->priv = i->priv;
	return last_buf = b;
}
void dma_buf_put(struct dma_buf *b) { b->ops->release(b); kfree(b); last_buf = NULL; }
int dma_buf_fd(struct dma_buf *b, int flags) { (void)b; (void)flags; return fail_fd ? -EMFILE : 5; }

// ---- the host
static int host_allocs;
int os_ioctl_generic(int fd, unsigned cmd, unsigned long arg)
{
	EQ(fd, HOST_HEAP);
	EQ(cmd, DMA_HEAP_IOCTL_ALLOC);
	host_allocs++;
	((struct dma_heap_allocation_data *)arg)->fd = 99;
	return 0;
}
int hostfd_reserve(int fd, u64 size, u64 charge, int flags, struct hostfd_res *r)
{
	(void)size; (void)charge; (void)flags;
	EQ(fd, 99);
	r->fd = 6;
	return 0;
}

// ---- the kernel's code
void dmaheap_get_stats(struct gpu_mem_stats *s);
bool dma_heap_wanted(void);
#include "hostdev.inc"
#include "dmaheap_kern.c"

static void cmdline(const char *line)
{
	static const struct { const char *n; int (*early)(char *); void (*param)(const char *); } P[] = {
		{ "kgslpt=", early_devwin_setup, NULL }, { "um_dmaheap=", NULL, param_um_dmaheap },
	};
	char b[128], *s, *w;

	for (int pass = 0; pass < 2; pass++) {	// all early ones come first, as in start_kernel()
		snprintf(b, sizeof(b), "%s", line);
		for (w = strtok_r(b, " ", &s); w; w = strtok_r(NULL, " ", &s))
			for (size_t i = 0; i < ARRAY_SIZE(P); i++)
				if (!strncmp(w, P[i].n, strlen(P[i].n))) {
					if (!pass && P[i].early)
						P[i].early(w + strlen(P[i].n));
					if (pass && P[i].param)
						P[i].param(w + strlen(P[i].n));
				}
	}
}

static int guest_init_err;	/* dma_heap_init() has to fail */
static void boot(const char *line)
{
	cmdline(line);
	EQ(ic_dma_heap_init() != 0, guest_init_err);
	ic_system_heap_create();
	ic_dmaheap_init();
}

static long heap_ioctl(u64 len, u32 fd_flags, u64 heap_flags, int *fd)
{
	struct dma_heap_allocation_data d = { .len = len, .fd_flags = fd_flags, .heap_flags = heap_flags };
	long r = fops->unlocked_ioctl(&filp, DMA_HEAP_IOCTL_ALLOC, (unsigned long)&d);

	*fd = d.fd;
	return r;
}

enum { NONE, GUEST, HOST };
static const struct { const char *line; int layout; int want; int said; } BOOTS[] = {
	{ "", 1, GUEST, 0 },
	{ "", 0, GUEST, 0 },
	{ "kgslpt=0", 1, GUEST, 0 },
	{ "kgslpt=1", 1, HOST, 0 },
	{ "kgslpt=1", 0, GUEST, 0 },			/* asked for and refused */
	{ "kgslpt=rubbish", 1, GUEST, 0 },
	{ "kgslpt=1 kgslpt=0", 1, GUEST, 0 },
	{ "um_dmaheap=0", 1, NONE, 1 },
	{ "um_dmaheap=1", 1, GUEST, 0 },
	{ "um_dmaheap=rubbish", 1, GUEST, 0 },
	{ "um_dmaheap=0 kgslpt=1", 1, HOST, 0 },	/* the switch is not the passthrough's */
	{ "kgslpt=1 um_dmaheap=0", 1, HOST, 0 },
	{ "kgslpt=1 um_dmaheap=0", 0, NONE, 1 },
	{ "kgslpt=1 um_dmaheap=1", 1, HOST, 0 },
};

static void one_boot(int i)
{
	int n = 0, fd, r;

	cohost_layout = BOOTS[i].layout;
	boot(BOOTS[i].line);
	for (int j = 0; j < 8; j++)
		if (devs[j].c) {
			n++;
			EQ(strcmp(devs[j].node, "dma_heap/system"), 0);
			EQ(strcmp(devs[j].c->name, "dma_heap"), 0);
		}
	EQ(n, BOOTS[i].want != NONE);
	EQ(nclasses, BOOTS[i].want != NONE);
	EQ(nregions, BOOTS[i].want != NONE);
	EQ(!!strstr(klog, "um_dmaheap=0"), BOOTS[i].said);
	EQ(!!strstr(klog, "-> host"), BOOTS[i].want == HOST);
	EQ(!!strstr(klog, "no /dev/dma_heap/system: -"), 0);	/* dmaheap_kern.c's complaint */
	r = dev_open("dma_heap/system");
	if (BOOTS[i].want == HOST) {
		EQ(r, -ENODEV);		/* not a co-hosted process */
		borrower = 1;
		r = dev_open("dma_heap/system");
	}
	EQ(r, BOOTS[i].want == NONE ? -ENOENT : 0);
	if (!r) {
		EQ(heap_ioctl(8192, O_RDWR | O_CLOEXEC, 0, &fd), 0);
		EQ(fd, BOOTS[i].want == HOST ? 6 : 5);
		EQ(host_allocs, BOOTS[i].want == HOST);
		EQ(charged, BOOTS[i].want == HOST ? 8192 : 0);
		EQ(pages_out, BOOTS[i].want == HOST ? 0 : 2);
	}
}

/* no class: no heap, no crash, and nothing left behind */
static void class_fails(int host)
{
	cohost_layout = 1;
	fail_class = 1;
	guest_init_err = !host;
	boot(host ? "kgslpt=1" : "");
	EQ(dev_open("dma_heap/system"), -ENOENT);
	EQ(nclasses, 0);
	EQ(nregions, 0);
	EQ(live, 0);
}

static unsigned long buf_pfn(unsigned long n)	/* what page n of the buffer has to be */
{
	for (struct scatterlist *s = buf_table(last_buf)->sgl; s; s = sg_next(s)) {
		if (n < s->length / PAGE_SIZE)
			return page_to_pfn(s->page) + n;
		n -= s->length / PAGE_SIZE;
	}
	return 0;
}

static void map(unsigned long off, unsigned long n)
{
	struct vm_area_struct v = { 0x10000000, 0x10000000 + n * PAGE_SIZE, off, 0 };

	memset(vma_pfn, 0, sizeof(vma_pfn));
	EQ(last_buf->ops->mmap(last_buf, &v), 0);
	for (unsigned long i = 0; i < n; i++)
		if (vma_pfn[i] != buf_pfn(off + i) || !vma_pfn[i]) {
			EQ(vma_pfn[i], buf_pfn(off + i));
			break;
		}
	EQ(vma_pfn[n], 0);
	checks++;
}

static void buffers(void)
{
	/* what a codec asks for: a page, sound, a 1080p frame; and all that cannot be */
	static const struct { u64 len; int no; int blocks; } B[] = {
		{ 1, 0, 1 }, { 4096, 0, 1 }, { 65536, 0, 1 }, { 65537, 0, 2 }, { 1 << 20, 0, 1 },
		{ 1920 * 1088 * 3 / 2, 0, 0 }, { 1 << 20, 1 << 8, 16 }, { (1 << 20) + 4096, 1 << 8 | 1 << 4, 257 },
	};
	int base, fd, r;

	boot("");
	EQ(dev_open("dma_heap/system"), 0);
	base = live;
	for (size_t i = 0; i < ARRAY_SIZE(B); i++) {
		unsigned long n = PAGE_ALIGN(B[i].len) / PAGE_SIZE;
		struct iosys_map m[2];

		next_pfn = 0;
		memset(pages, 0, sizeof(pages));
		fail_order = B[i].no;
		EQ(heap_ioctl(B[i].len, O_RDWR | O_CLOEXEC, 0, &fd), 0);
		EQ(last_buf->size, n * PAGE_SIZE);
		EQ(pages_out, n);
		remaps = 0;
		map(0, n);
		if (B[i].blocks)
			EQ(remaps, B[i].blocks);
		map(n - 1, 1);
		for (int k = 0; k < 40; k++) {
			unsigned long off = random() % n;

			map(off, 1 + random() % (n - off));
		}
		EQ(last_buf->ops->begin_cpu_access(last_buf, 0), 0);
		EQ(last_buf->ops->end_cpu_access(last_buf, 0), 0);
		EQ(last_buf->ops->vmap(last_buf, &m[0]), 0);
		EQ(last_buf->ops->vmap(last_buf, &m[1]), 0);
		EQ(m[0].vaddr == m[1].vaddr, 1);
		EQ(((unsigned long *)m[0].vaddr)[n - 1], buf_pfn(n - 1));
		EQ(last_buf->ops->begin_cpu_access(last_buf, 0), 0);
		EQ(last_buf->ops->end_cpu_access(last_buf, 0), 0);
		last_buf->ops->vunmap(last_buf, &m[0]);
		last_buf->ops->vunmap(last_buf, &m[1]);
		dma_buf_put(last_buf);
		EQ(pages_out, 0);
		EQ(live, base);
	}
	fail_order = 0;
	next_pfn = 0;
	memset(pages, 0, sizeof(pages));
	/* refused, and nothing kept: bad flags, no length, no memory at any place, no fd */
	EQ(heap_ioctl(0, O_RDWR, 0, &fd), -EINVAL);
	EQ(heap_ioctl(~0ull, O_RDWR, 0, &fd), -EINVAL);
	EQ(heap_ioctl(4096, O_RDWR | O_TRUNC, 0, &fd), -EINVAL);
	EQ(heap_ioctl(4096, O_RDWR, 1, &fd), -EINVAL);
	EQ(heap_ioctl((NPAGES + 1) * PAGE_SIZE, O_RDWR, 0, &fd), -ENOMEM);
	EQ(pages_out, 0);
	EQ(live, base);
	for (int k = 1; ; k++) {
		next_pfn = 0;
		memset(pages, 0, sizeof(pages));
		fail_alloc = k;
		r = heap_ioctl(1 << 20 | 4096, O_RDWR, 0, &fd);
		if (!r)
			break;
		EQ(r, -ENOMEM);
		EQ(pages_out, 0);
		EQ(live, base);
	}
	fail_alloc = 0;
	dma_buf_put(last_buf);
	fail_fd = 1;
	EQ(heap_ioctl(4096, O_RDWR, 0, &fd), -EMFILE);
	EQ(pages_out, 0);
	EQ(live, base);
}

int main(void)
{
	int n = ARRAY_SIZE(BOOTS), st, failed = 0;

	for (int i = 0; i < n + 3; i++) {
		fflush(stdout);
		pid_t p = fork();

		if (!p) {
			if (i < n)
				one_boot(i);
			else if (i < n + 2)
				class_fails(i - n);
			else
				buffers();
			if (bad)
				printf("  in %s (layout %d)\n%s", i < n ? BOOTS[i].line : i < n + 2 ? "class fails" : "buffers",
				       cohost_layout, klog);
			else if (i >= n + 2)
				printf("buffers: %d checks\n", checks);
			fflush(stdout);
			_exit(!!bad);
		}
		waitpid(p, &st, 0);
		failed += st != 0;
	}
	printf("%s: %d command lines, 2 failures of the class, buffers: %d failed\n", failed ? "FAIL" : "ok", n, failed);
	return !!failed;
}
