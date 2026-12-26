// see host.h; also what the user-space half of UML needs from the rest of the kernel
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <sys/uio.h>
#include <unistd.h>
#include "host.h"

FILE *host_log;
struct host_plan plan_rw, plan_falloc;
int host_calls;
long host_bytes;
void (*host_seen)(int write, const char *p, size_t n);
static char opened[256][256];
static int nopened;

ssize_t __real_pread(int, void *, size_t, off_t);
ssize_t __real_pwrite(int, const void *, size_t, off_t);
ssize_t __real_preadv(int, const struct iovec *, int, off_t);
ssize_t __real_pwritev(int, const struct iovec *, int, off_t);
int __real_fallocate(int, int, off_t, off_t);
int __real_fdatasync(int);
int __real_open(const char *, int, ...);
ssize_t __real_read(int, void *, size_t);
off_t __real_lseek64(int, off_t, int);

static unsigned hash(const struct iovec *v, int n)
{
	unsigned h = 2166136261u;
	for (; n; v++, n--) for (size_t i = 0; i < v->iov_len; i++) h = (h ^ ((unsigned char *)v->iov_base)[i]) * 16777619u;
	return h;
}
static int planned(struct host_plan *p, size_t *max, ssize_t *ret)
{
	host_calls++;
	if (p->eintr) { p->eintr--; errno = EINTR; *ret = -1; return 1; }
	if (p->err || p->zero) {
		if (p->skip) p->skip--;
		else { errno = p->err; *ret = p->err ? -1 : 0; return 1; }
	}
	if (p->cut) {
		*max = p->cut;
		if (p->once) p->cut = 0;
	}
	return 0;
}
static ssize_t rw(int write, const char *name, int fd, const struct iovec *v, int n, off_t off)
{
	struct iovec w[1024];
	size_t all = 0, max = -1, l = 0;
	ssize_t r;
	int i, m = 0;

	for (i = 0; i < n; i++) all += v[i].iov_len;
	host_bytes += all;
	if (!planned(&plan_rw, &max, &r)) {
		for (i = 0; i < n && l < max; i++, m++) {
			w[m] = v[i];
			if (w[m].iov_len > max - l) w[m].iov_len = max - l;
			l += w[m].iov_len;
		}
		if (host_seen && write) for (i = 0; i < m; i++) host_seen(1, w[i].iov_base, w[i].iov_len);
		r = write ? __real_pwritev(fd, w, m, off) : __real_preadv(fd, w, m, off);
		if (host_seen && !write) for (i = 0; i < m; i++) host_seen(0, w[i].iov_base, w[i].iov_len);
	}
	if (host_log) { int e = errno; fprintf(host_log, "%s fd%d at %lld len %zu: %zd %x\n", name, fd, (long long)off, all, r, hash(v, n)); errno = e; }
	return r;
}
ssize_t __wrap_pread(int fd, void *b, size_t n, off_t off) { struct iovec v = { b, n }; return rw(0, "pread", fd, &v, 1, off); }
ssize_t __wrap_pwrite(int fd, const void *b, size_t n, off_t off) { struct iovec v = { (void *)b, n }; return rw(1, "pwrite", fd, &v, 1, off); }
ssize_t __wrap_preadv(int fd, const struct iovec *v, int n, off_t off) { return rw(0, "preadv", fd, v, n, off); }
ssize_t __wrap_pwritev(int fd, const struct iovec *v, int n, off_t off) { return rw(1, "pwritev", fd, v, n, off); }
int __wrap_fallocate(int fd, int mode, off_t off, off_t len)
{
	size_t max;
	ssize_t r;
	if (!planned(&plan_falloc, &max, &r)) r = __real_fallocate(fd, mode, off, len);
	if (host_log) { int e = errno; fprintf(host_log, "fallocate fd%d mode %d at %lld len %lld: %zd\n", fd, mode, (long long)off, (long long)len, r); errno = e; }
	return r;
}
int __wrap_fdatasync(int fd)
{
	if (host_log) fprintf(host_log, "fdatasync fd%d\n", fd);
	return __real_fdatasync(fd);
}
static int opening(const char *path, int flags, int mode)
{
	int fd = __real_open(path, flags, mode);
	const char *b = strrchr(path, '/');
	if (nopened < 256) snprintf(opened[nopened++], 256, "%s", path);
	if (host_log) fprintf(host_log, "open %s flags %x: fd%d\n", b ? b + 1 : path, flags, fd);
	return fd;
}
int __wrap_open(const char *path, int flags, ...) { va_list a; va_start(a, flags); int m = va_arg(a, int); va_end(a); return opening(path, flags, m); }
int __wrap_open64(const char *path, int flags, ...) { va_list a; va_start(a, flags); int m = va_arg(a, int); va_end(a); return opening(path, flags, m); }
off_t __wrap_lseek64(int fd, off_t off, int how)
{
	if (host_log) fprintf(host_log, "lseek fd%d %lld\n", fd, (long long)off);
	return __real_lseek64(fd, off, how);
}
int host_opened(const char *path) { int n = 0; for (int i = 0; i < nopened; i++) n += !strcmp(opened[i], path); return n; }

// ---- the kernel's
int klog_on;
void klog(const char *fmt, ...) { va_list a; va_start(a, fmt); if (klog_on) vprintf(fmt, a); va_end(a); }
int _printk(const char *fmt, ...) { va_list a; va_start(a, fmt); if (klog_on) vprintf(fmt, a); va_end(a); return 0; }
void os_warn(const char *fmt, ...) { char b[256]; va_list a; va_start(a, fmt); int n = vsnprintf(b, sizeof(b), fmt, a); va_end(a); if (write(2, b, n) < 0) abort(); }
void (panic)(const char *fmt, ...) { va_list a; va_start(a, fmt); vprintf(fmt, a); va_end(a); abort(); }
void kfree(const void *p) { free((void *)p); }
void *uml_kmalloc(int n, int g) { return malloc(n); }
char *uml_strdup(const char *s) { return strdup(s); }
char *kernel_strrchr(const char *s, int c) { return strrchr(s, c); }
int __uml_cant_sleep(void) { return 0; }
unsigned long alloc_stack(int o, int a) { abort(); }
void free_stack(unsigned long s, int o) { abort(); }
int execvp_noalloc(char *b, const char *f, char *const a[]) { abort(); }
int os_kernel_pid(void) { return getpid(); }
int __wrap_vmx_usable(void) { return !getenv("NO_AES"); }

/* cohost_pin (os-Linux/cohost.c): a helper of the host may run on any CPU */
void os_cohost_pin_wide(void) { }
