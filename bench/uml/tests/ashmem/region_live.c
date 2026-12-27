// Real system calls on the running kernel: what Chromium's two ways of asking see on a libcutils-style region,
// and that ART's sealed memfds still map. Exit 0: a kernel with the change. 1: without it.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>
#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x10
#endif
static int region(void) { int fd = memfd_create("shared_memory/x", MFD_CLOEXEC | MFD_ALLOW_SEALING);
	if (fd < 0 || ftruncate(fd, 4096) || fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK)) { perror("region"); _exit(2); } return fd; }
static int chromium_prot(int fd, int how) { void *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, how, fd, 0);
	if (m == MAP_FAILED) return PROT_READ; munmap(m, 4096); return PROT_READ | PROT_WRITE; }
static int bad;
static void eq(const char *what, int got, int want) { printf("%-64s %d  %s\n", what, got, got == want ? "ok" : "WRONG"); bad |= got != want; }
int main(void)
{
	int fd = region();
	eq("writable region, Chromium <=100 (MAP_PRIVATE)", chromium_prot(fd, MAP_PRIVATE), 3);
	eq("writable region, Chromium >=101 (MAP_SHARED)", chromium_prot(fd, MAP_SHARED), 3);
	char *w = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	fcntl(fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE);
	eq("read-only region, Chromium <=100 (MAP_PRIVATE)", chromium_prot(fd, MAP_PRIVATE), 1);
	eq("read-only region, Chromium >=101 (MAP_SHARED)", chromium_prot(fd, MAP_SHARED), 1);
	strcpy(w, "hi");	// the mapping from before stays writable
	char *r = mmap(NULL, 4096, PROT_READ, MAP_SHARED, fd, 0), *p = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE, fd, 0);
	eq("read-only mappings, shared and private, still work", r != MAP_FAILED && p != MAP_FAILED && !strcmp(r, "hi") && !strcmp(p, "hi"), 1);
	int d = dup(fd); eq("the same through dup()", chromium_prot(d, MAP_PRIVATE), 1);
	if (!fork()) _exit(chromium_prot(fd, MAP_PRIVATE)); int st; wait(&st); eq("the same in another process", WEXITSTATUS(st), 1);
	int a = region(); fcntl(a, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_WRITE);
	eq("ART boot-image-methods: private writable must work", chromium_prot(a, MAP_PRIVATE), 3);
	int z = region(); fcntl(z, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_FUTURE_WRITE);
	eq("ART jit-zygote-cache: as before", chromium_prot(z, MAP_PRIVATE), 3);
	return bad;
}
