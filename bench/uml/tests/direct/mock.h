/* 内核里的东西，够 um_direct 的真代码用。宿主那一面全是真的：mmap、mincore、memfd、SIGBUS */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <direct_host.h>
#define CONFIG_UML_DIRECT 1
#include <linux/types.h>
typedef uint8_t u8; typedef uint32_t u32; typedef __u64 u64;
typedef unsigned long pgoff_t, phys_t; typedef long atomic_t; typedef unsigned vm_fault_t; typedef unsigned uint;
#define le32_to_cpu(x) (x)
#define le64_to_cpu(x) (x)
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define PAGE_MASK (~(PAGE_SIZE - 1))
#define PFN_PTE_SHIFT PAGE_SHIFT
#define PTRS_PER_PTE 512UL
#define PMD_SIZE (1UL << 21)
#define PMD_MASK (~(PMD_SIZE - 1))
#define SZ_2M (1UL << 21)
#define SZ_8M (8UL << 20)
#define SZ_4G (4UL << 30)
#define NSEC_PER_USEC 1000L
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *) &(x) = (v))
#define barrier() __asm__ volatile("" ::: "memory")
#define smp_mb() __sync_synchronize()
#define smp_rmb() smp_mb()
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define likely(x) (x)
#define unlikely(x) (x)
#define noinline __attribute__((noinline))
#define __init
#define __initdata
#undef __counted_by
#define __counted_by(x)
#define __printf(a, b)
#define min(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a < _b ? _a : _b; })
#define max(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a > _b ? _a : _b; })
#define min_t(t, a, b) min((t) (a), (t) (b))
#define min3(a, b, c) min(min((unsigned long) (a), (unsigned long) (b)), (unsigned long) (c))
#define clamp(v, a, b) min(max(v, a), b)
#define ALIGN_DOWN(a, n) ((a) & ~((unsigned long) (n) - 1))
#define ALIGN(a, n) ALIGN_DOWN((a) + (n) - 1, n)
#define IS_ALIGNED(a, n) (!((a) & ((n) - 1)))
#define DIV_ROUND_UP_ULL(a, b) (((a) + (b) - 1) / (b))
#define BITS_TO_LONGS(n) (((n) + 63) / 64)
#define rounddown_pow_of_two(n) (1UL << (31 - __builtin_clz(n)))
#define is_power_of_2(n) ((n) && !((n) & ((n) - 1)))
#define BUILD_BUG_ON(x) _Static_assert(!(x), "")
#define cmpxchg(p, o, n) __sync_val_compare_and_swap(p, o, n)
#define cmpxchg_relaxed cmpxchg
#define xchg(p, v) __atomic_exchange_n(p, v, __ATOMIC_SEQ_CST)
typedef struct { long c; } atomic_long_t;
#define atomic_long_add(n, a) ((void) __sync_fetch_and_add(&(a)->c, (n)))
#define atomic_long_inc(a) atomic_long_add(1, a)
#define atomic_long_read(a) ((a)->c)
#define core_param(...)
#define EXPORT_SYMBOL(x)
#define __uml_setup(n, f, h) static int (*f##_p)(char *, int *) __attribute__((unused)) = f
#define arch_initcall(f) static int (*f##_p)(void) __attribute__((unused)) = f
#define cond_resched() do { } while (0)
#define KERN_ERR
static char said[4000];		/* 内核说了什么 */
static void say(const char *f, ...) { va_list a; size_t n = strlen(said); if (n > 3000) n = 0; va_start(a, f); vsnprintf(said + n, sizeof(said) - n, f, a); va_end(a); if (getenv("V")) fputs(said + n, stderr); }
#define pr_info(...) say(__VA_ARGS__)
#define pr_warn say
#define pr_err say
#define pr_err_ratelimited say
#define printk_deferred say
#define os_warn say
static int os_pread_file(int fd, void *b, int n, unsigned long long at) { n = pread(fd, b, n, at); return n < 0 ? -errno : n; }
static void die(const char *f, ...) { va_list a; va_start(a, f); printf("FAIL: "); vprintf(f, a); puts(""); va_end(a); fflush(stdout); _exit(1); }
static unsigned long rngs = 88172645463325252UL;
static unsigned long rnd(unsigned long n) { rngs ^= rngs << 13; rngs ^= rngs >> 7; rngs ^= rngs << 17; return (rngs >> 11) % n; }

/* CRC-32 和 SHA-256：内核 lib/ 里的那两个 */
static u32 crc32_le(u32 c, const void *p, size_t n)
{
	static u32 t[256];
	const u8 *b = p;

	if (!t[1])
		for (int i = 0; i < 256; i++) {
			u32 v = i;
			for (int k = 0; k < 8; k++)
				v = v & 1 ? v >> 1 ^ 0xedb88320U : v >> 1;
			t[i] = v;
		}
	while (n--)
		c = t[(c ^ *b++) & 255] ^ c >> 8;
	return c;
}
#define SHA256_DIGEST_SIZE 32
static void sha256(const void *d, size_t len, u8 *out)
{
	static const u32 K[64] = {
		0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
		0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
		0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
		0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2 };
	u32 h[8] = { 0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19 }, w[64];
	size_t all = (len + 9 + 63) / 64 * 64, i;
	u8 *b = calloc(1, all);

	memcpy(b, d, len); b[len] = 0x80;
	for (i = 0; i < 8; i++) b[all - 1 - i] = (u64) len * 8 >> 8 * i;
#define R(x, n) ((x) >> (n) | (x) << (32 - (n)))
	for (size_t o = 0; o < all; o += 64) {
		u32 s[8];
		memcpy(s, h, 32);
		for (i = 0; i < 16; i++) w[i] = b[o+4*i] << 24 | b[o+4*i+1] << 16 | b[o+4*i+2] << 8 | b[o+4*i+3];
		for (; i < 64; i++) w[i] = w[i-16] + (R(w[i-15],7)^R(w[i-15],18)^w[i-15]>>3) + w[i-7] + (R(w[i-2],17)^R(w[i-2],19)^w[i-2]>>10);
		for (i = 0; i < 64; i++) {
			u32 t1 = s[7] + (R(s[4],6)^R(s[4],11)^R(s[4],25)) + ((s[4]&s[5])^(~s[4]&s[6])) + K[i] + w[i];
			u32 t2 = (R(s[0],2)^R(s[0],13)^R(s[0],22)) + ((s[0]&s[1])^(s[0]&s[2])^(s[1]&s[2]));
			memmove(s + 1, s, 28); s[4] += t1; s[0] = t1 + t2;
		}
		for (i = 0; i < 8; i++) h[i] += s[i];
	}
#undef R
	for (i = 0; i < 32; i++) out[i] = h[i/4] >> (24 - 8 * (i % 4));
	free(b);
}
