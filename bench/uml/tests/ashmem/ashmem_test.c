// The part of mm/memfd.c that answers ashmem requests, on made-up files. See check-ashmem.sh.
#include <errno.h>
#include <fcntl.h>
#include <linux/ioctl.h>
#include <linux/types.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>

#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x0010
#endif
#define __user
#define FMODE_WRITE 2
#define MFD_NAME_PREFIX "memfd:"
#define MFD_NAME_PREFIX_LEN (sizeof(MFD_NAME_PREFIX) - 1)

struct inode { unsigned int i_nlink; long long size; };
struct dentry { struct { const char *name; } d_name; };
struct file { struct inode *inode; struct dentry *dentry; unsigned int f_mode; int seals; };

static struct inode *file_inode(struct file *f) { return f->inode; }
static struct dentry *file_dentry(struct file *f) { return f->dentry; }
static long long i_size_read(struct inode *i) { return i->size; }
static int memfd_get_seals(struct file *f) { return f->seals; }
static int memfd_add_seals(struct file *f, unsigned int s)	// the kernel's own first two checks
{
	if (!(f->f_mode & FMODE_WRITE) || (f->seals & F_SEAL_SEAL))
		return -EPERM;
	f->seals |= s;
	return 0;
}
static unsigned long copy_to_user(void *to, const void *from, unsigned long n)
{
	if (!to)
		return n;
	memcpy(to, from, n);
	return 0;
}

#include "ashmem_part.inc"

static int bad, n;
#define EQ(a, b) do { long x = (a), y = (b); n++; if (x != y) { bad++; printf("FAIL %d: %s = %ld, not %ld\n", __LINE__, #a, x, y); } } while (0)

int main(void)
{
	struct inode i = { 0, 4096 }, linked = { 1, 4096 };
	struct dentry d = { { "memfd:region" } }, other = { { "region" } };
	struct file f = { &i, &d, FMODE_WRITE, 0 };
	struct file on_disk = { &linked, &d, FMODE_WRITE, 0 }, shm = { &i, &other, FMODE_WRITE, 0 };
	char name[ASHMEM_NAME_LEN];

	// what libcutils of Android 16 asks: the bare number, and the size as the answer
	EQ(ASHMEM_GET_SIZE, 0x7704);
	EQ(memfd_ashmem_ioctl(&f, 0x7704, 0), 4096);
	i.size = 0;
	EQ(memfd_ashmem_ioctl(&f, 0x7704, 0), 0);

	// anything else answers as it did without the patch
	EQ(memfd_ashmem_ioctl(&f, 0x5401 /* TCGETS, isatty() */, 0), -ENOTTY);
	EQ(memfd_ashmem_ioctl(&f, _IO(0x77, 10), 0), -ENOTTY);
	EQ(memfd_ashmem_ioctl(&on_disk, 0x7704, 0), -ENOTTY);
	EQ(memfd_ashmem_ioctl(&shm, 0x7704, 0), -ENOTTY);

	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_NAME, (unsigned long)name), 0);
	EQ(strcmp(name, "region"), 0);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_NAME, 0), -EFAULT);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_NAME, (unsigned long)name), -EINVAL);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_SIZE, 1), -EINVAL);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_PIN, 0), 0);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_UNPIN, 0), 0);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_PIN_STATUS, 0), 1);

	// rights: taken away once, for good
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_PROT_MASK, 0), PROT_READ | PROT_WRITE | PROT_EXEC);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ | PROT_WRITE), 0);
	EQ(f.seals, 0);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ), 0);
	EQ(f.seals, F_SEAL_FUTURE_WRITE);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_PROT_MASK, 0), PROT_READ | PROT_EXEC);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ), 0);
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ | PROT_WRITE), -EINVAL);

	// a memfd made without MFD_ALLOW_SEALING cannot lose writing: an error, not a false yes
	f.seals = F_SEAL_SEAL;
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ), -EPERM);
	// opened read-only again through /proc
	f.f_mode = 0;
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_GET_PROT_MASK, 0), PROT_READ | PROT_EXEC);
	// only this file is read-only, the memory is not: no false yes here either
	f.seals = 0;
	EQ(memfd_ashmem_ioctl(&f, ASHMEM_SET_PROT_MASK, PROT_READ), -EPERM);
	EQ(f.seals, 0);

	printf("%s: %d checks, %d failed\n", bad ? "FAIL" : "ok", n, bad);
	return !!bad;
}
