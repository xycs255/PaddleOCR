// SPDX-License-Identifier: GPL-2.0 OR MIT
/*
 * AES-256-XTS for VM disks, see vmxts.h: what it is, and that this file exists twice.
 *
 * Needs -march=armv8-a+aes. No tables and no branches on secret data, so nothing about the key shows in the timing.
 * The stack frames and the vector registers have round keys in them; the callers know that.
 */
#include "vmxts.h"
#include <string.h>

#if defined(__aarch64__) || defined(VMX_TEST_NEON)

#ifdef __aarch64__
#include <arm_neon.h>
#include <sys/auxv.h>

int vmx_usable(void)
{
	return !!(getauxval(AT_HWCAP) & (1UL << 3));	/* HWCAP_AES */
}
#else
#include VMX_TEST_NEON		/* the host test has these intrinsics in plain C */

int vmx_usable(void)
{
	return 1;
}
#endif

#define ROUNDS	14
#define INLINE	static inline __attribute__((always_inline))
typedef uint8x16_t block;

/* AESE with a zero key is SubBytes and ShiftRows: with four equal columns the shift changes nothing */
INLINE uint32_t subword(uint32_t w)
{
	block v = vaeseq_u8(vreinterpretq_u8_u32(vdupq_n_u32(w)), vdupq_n_u8(0));

	return vgetq_lane_u32(vreinterpretq_u32_u8(v), 0);
}

/* FIPS 197, 5.2, for 32 bytes of key */
static void expand(uint8_t rk[ROUNDS + 1][16], const uint8_t *key)
{
	uint32_t w[8], t, rc = 1;
	int r, i;

	memcpy(w, key, 32);
	for (r = 0; ; r += 2) {
		memcpy(rk[r], w, 16);
		if (r == ROUNDS)
			break;
		memcpy(rk[r + 1], w + 4, 16);
		t = subword(w[7]);
		w[0] ^= (t >> 8 | t << 24) ^ rc;
		rc <<= 1;
		for (i = 1; i < 4; i++)
			w[i] ^= w[i - 1];
		w[4] ^= subword(w[3]);
		for (i = 5; i < 8; i++)
			w[i] ^= w[i - 1];
	}
	vmx_wipe(w, sizeof(w));
}

void vmx_setkey(struct vmx_key *k, const uint8_t key[VMX_KEY])
{
	int i;

	expand(k->enc, key);
	expand(k->twk, key + VMX_KEY / 2);
	/* AESD wants the "equivalent inverse cipher": the same keys, backwards, the inner ones through InvMixColumns */
	memcpy(k->dec[0], k->enc[ROUNDS], 16);
	for (i = 1; i < ROUNDS; i++)
		vst1q_u8(k->dec[i], vaesimcq_u8(vld1q_u8(k->enc[ROUNDS - i])));
	memcpy(k->dec[ROUNDS], k->enc[0], 16);
}

/* times x in GF(2^128), the next 16 bytes' tweak */
INLINE block next(block t)
{
	const block poly = vreinterpretq_u8_u64(vcombine_u64(vcreate_u64(0x87), vcreate_u64(1)));
	block carry = vreinterpretq_u8_s64(vshrq_n_s64(vreinterpretq_s64_u8(t), 63));
	uint64x2_t d = vreinterpretq_u64_u8(t);

	carry = vandq_u8(vextq_u8(carry, carry, 8), poly);
	return veorq_u8(vreinterpretq_u8_u64(vaddq_u64(d, d)), carry);
}

/* the tweak of a sector's first 16 bytes */
static block tweak(const struct vmx_key *k, uint64_t unit, unsigned int sector)
{
	block t = vreinterpretq_u8_u64(vcombine_u64(vcreate_u64(unit), vcreate_u64(0)));
	unsigned int i;

	for (i = 0; i < ROUNDS - 1; i++)
		t = vaesmcq_u8(vaeseq_u8(t, vld1q_u8(k->twk[i])));
	t = veorq_u8(vaeseq_u8(t, vld1q_u8(k->twk[ROUNDS - 1])), vld1q_u8(k->twk[ROUNDS]));
	for (i = 0; i < sector * (VMX_SECTOR / 16); i++)
		t = next(t);
	return t;
}

#define X8(M) M(0) M(1) M(2) M(3) M(4) M(5) M(6) M(7)

/* n bytes, a multiple of 128, in one unit, eight blocks at a time: that keeps the AES units of a big core busy */
INLINE void blocks(const block *rk, uint8_t *d, const uint8_t *s, size_t n, block t, int dec)
{
	for (; n; n -= 128, s += 128, d += 128) {
		block t0 = t, t1 = next(t0), t2 = next(t1), t3 = next(t2);
		block t4 = next(t3), t5 = next(t4), t6 = next(t5), t7 = next(t6);
		int r;
#define LOAD(i)		block b##i = veorq_u8(vld1q_u8(s + 16 * i), t##i);
#define ENC(i)		b##i = vaesmcq_u8(vaeseq_u8(b##i, key));
#define DEC(i)		b##i = vaesimcq_u8(vaesdq_u8(b##i, key));
#define LAST(i)		b##i = veorq_u8(dec ? vaesdq_u8(b##i, key) : vaeseq_u8(b##i, key), rk[ROUNDS]);
#define STORE(i)	vst1q_u8(d + 16 * i, veorq_u8(b##i, t##i));

		X8(LOAD)
#pragma GCC unroll 13
		for (r = 0; r < ROUNDS - 1; r++) {
			block key = rk[r];

			if (dec) {
				X8(DEC)
			} else {
				X8(ENC)
			}
		}
		{
			block key = rk[ROUNDS - 1];

			X8(LAST)
		}
		X8(STORE)
		t = next(t7);
	}
}

/* random data differs in the first 8 bytes: this costs nothing where there is no hole */
static int is_zero(const uint8_t *p)
{
	uint64_t q[8];
	int i;

	for (i = 0; i < VMX_SECTOR; i += sizeof(q)) {
		memcpy(q, p + i, sizeof(q));
		if (q[0] | q[1] | q[2] | q[3] | q[4] | q[5] | q[6] | q[7])
			return 0;
	}
	return 1;
}

void vmx_crypt(const struct vmx_key *k, void *dst, const void *src, size_t len, uint64_t off, int dec)
{
	const uint8_t *s = src;
	uint8_t *d = dst;
	block rk[ROUNDS + 1];
	size_t n, run;
	int i;

	for (i = 0; i <= ROUNDS; i++)
		rk[i] = vld1q_u8(dec ? k->dec[i] : k->enc[i]);
	for (; len; len -= n, off += n, s += n, d += n) {
		unsigned int sector = off % VMX_UNIT / VMX_SECTOR;

		n = VMX_UNIT - sector * VMX_SECTOR;
		if (n > len)
			n = len;
		if (!dec) {
			blocks(rk, d, s, n, tweak(k, off / VMX_UNIT, sector), 0);
			continue;
		}
		/* only as far as it is all data, or all holes */
		if (is_zero(s)) {
			n = VMX_SECTOR;
			memset(d, 0, n);
			continue;
		}
		for (run = VMX_SECTOR; run < n && !is_zero(s + run); run += VMX_SECTOR)
			;
		n = run;
		blocks(rk, d, s, n, tweak(k, off / VMX_UNIT, sector), 1);
	}
}

void vmx_check(const struct vmx_key *k, uint8_t out[VMX_CHECK])
{
	block t = tweak(k, ~0ULL, 0), b = t;
	int i;

	for (i = 0; i < ROUNDS - 1; i++)
		b = vaesmcq_u8(vaeseq_u8(b, vld1q_u8(k->enc[i])));
	b = veorq_u8(vaeseq_u8(b, vld1q_u8(k->enc[ROUNDS - 1])), vld1q_u8(k->enc[ROUNDS]));
	vst1q_u8(out, veorq_u8(b, t));
}

#else	/* no AES here: vmx_usable() says so, and nobody calls the rest */

int vmx_usable(void)
{
	return 0;
}

void vmx_setkey(struct vmx_key *k, const uint8_t key[VMX_KEY]) { __builtin_trap(); }
void vmx_crypt(const struct vmx_key *k, void *dst, const void *src, size_t len, uint64_t off, int dec) { __builtin_trap(); }
void vmx_check(const struct vmx_key *k, uint8_t out[VMX_CHECK]) { __builtin_trap(); }

#endif

void vmx_wipe(void *p, size_t len)
{
	memset(p, 0, len);
	__asm__ __volatile__("" : : "r" (p) : "memory");
}
