// memfd_check_seals_mmap() and what it calls, cut out of mm/memfd.c, on made-up files.
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x10
#endif
#define __read_mostly
#define core_param(...)
#define VM_READ 1ul
#define VM_WRITE 2ul
#define VM_SHARED 8ul
#define VM_MAYWRITE 0x20ul
#define MFD_NAME_PREFIX "memfd:"
#define MFD_NAME_PREFIX_LEN (sizeof(MFD_NAME_PREFIX) - 1)
typedef unsigned long vm_flags_t;
struct inode { unsigned int i_nlink; }; struct dentry { struct { const char *name; } d_name; };
struct file { struct inode *inode; struct dentry *dentry; unsigned int seals; };
static struct inode *file_inode(struct file *f) { return f->inode; }
static struct dentry *file_dentry(struct file *f) { return f->dentry; }
static unsigned int *memfd_file_seals_ptr(struct file *f) { return &f->seals; }
#include "part.inc"
static int bad, n;
#define EQ(a, b) do { long x = (a), y = (b); n++; if (x != y) { bad++; printf("FAIL %d: %s = %ld, not %ld\n", __LINE__, #a, x, y); } } while (0)
static struct inode i0 = { 0 }; static struct dentry m = { { "memfd:r" } }, other = { { "r" } };
static int try(unsigned int seals, vm_flags_t fl, struct dentry *d) { struct file f = { &i0, d, seals }; return memfd_check_seals_mmap(&f, &fl); }
int main(void)
{
	const unsigned int B = F_SEAL_SHRINK | F_SEAL_GROW, R = B | F_SEAL_FUTURE_WRITE; const vm_flags_t P = VM_READ | VM_WRITE, S = P | VM_SHARED;
	EQ(try(B, P, &m), 0); EQ(try(B, S, &m), 0);
	EQ(try(R, P, &m), -EPERM); EQ(try(R, S, &m), -EPERM); EQ(try(R | 0x20 /* F_SEAL_EXEC */, P, &m), -EPERM);
	EQ(try(R, VM_READ, &m), 0); EQ(try(R, VM_READ | VM_SHARED, &m), 0);
	EQ(try(B | F_SEAL_SEAL | F_SEAL_WRITE, P, &m), 0); EQ(try(R | F_SEAL_SEAL, P, &m), 0);
	EQ(try(F_SEAL_FUTURE_WRITE, P, &m), 0); EQ(try(R | F_SEAL_WRITE, P, &m), 0); EQ(try(R, P, &other), 0);
	vm_flags_t fl = VM_READ | VM_SHARED | VM_MAYWRITE; struct file f = { &i0, &m, R }; memfd_check_seals_mmap(&f, &fl); EQ(fl, VM_READ | VM_SHARED);
	memfd_ashmem_ro = false; EQ(try(R, P, &m), 0); EQ(try(R, S, &m), -EPERM);
	printf("%s: %d checks, %d failed\n", bad ? "FAIL" : "ok", n, bad); return !!bad;
}
