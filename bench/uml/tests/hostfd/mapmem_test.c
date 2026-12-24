// check-hostfd.sh：os_map_memory()（arch/um/os-Linux/process.c，原样抠出来）碰上不照 MAP_FIXED 给地址的设备驱动
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>

static void *give, *unmapped;
static int fail;

static void *fake_mmap64(void *addr, size_t len, int prot, int flags, int fd, long long off)
{
	if (fail) {
		errno = fail;
		return MAP_FAILED;
	}
	return give ? give : addr;
}

static int fake_munmap(void *addr, size_t len)
{
	unmapped = addr;
	return 0;
}

#define mmap64 fake_mmap64
#define munmap fake_munmap
#include "mapmem.inc"

#define CHECK(x) do { if (!(x)) { printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #x); return 1; } } while (0)

int main(void)
{
	void *want = (void *)0x2000000000ul, *other = (void *)0x2100000000ul;

	CHECK(os_map_memory(want, 3, 0, 4096, 1, 1, 0) == 0 && !unmapped);
	give = other; /* 映射落在别处：不能当成功，也不能留着 */
	CHECK(os_map_memory(want, 3, 0, 4096, 1, 1, 0) == -EADDRNOTAVAIL && unmapped == other);
	unmapped = NULL;
	fail = ENOMEM;
	CHECK(os_map_memory(want, 3, 0, 4096, 1, 1, 0) == -ENOMEM && !unmapped);
	printf("ok: 设备映射没落在要的地址上：报错并收回\n");
	return 0;
}
