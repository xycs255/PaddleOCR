// The ARM intrinsics vmxts.c uses, spelled out byte by byte after FIPS 197, so that its logic can run on this machine
// and be broken on purpose. Slow. That the real instructions do the same is what a64.py is for.
#pragma once
#include <stdint.h>
#include <string.h>
typedef struct { uint8_t b[16]; } uint8x16_t;
typedef struct { uint32_t w[4]; } uint32x4_t;
typedef struct { uint64_t d[2]; } uint64x2_t;
typedef struct { int64_t d[2]; } int64x2_t;
typedef struct { uint64_t d; } uint64x1_t;
#define CAST(name, A, B) static inline B name(A a) { B r; memcpy(&r, &a, 16); return r; }
CAST(vreinterpretq_u8_u32, uint32x4_t, uint8x16_t)
CAST(vreinterpretq_u32_u8, uint8x16_t, uint32x4_t)
CAST(vreinterpretq_u8_u64, uint64x2_t, uint8x16_t)
CAST(vreinterpretq_u64_u8, uint8x16_t, uint64x2_t)
CAST(vreinterpretq_u8_s64, int64x2_t, uint8x16_t)
CAST(vreinterpretq_s64_u8, uint8x16_t, int64x2_t)
static uint8_t SB[256], IS[256], MUL[16][256];
static inline uint8_t gf(uint8_t a, uint8_t b)
{
	uint8_t r = 0;
	for (; b; b >>= 1, a = a << 1 ^ (a >> 7) * 0x1b) if (b & 1) r ^= a;
	return r;
}
__attribute__((constructor)) static void tables(void)
{
	for (int i = 0; i < 256; i++) {
		uint8_t v = 0, s;
		for (int j = 1; i && j < 256; j++) if (gf(i, j) == 1) v = j;
		s = v;
		for (int j = 1; j < 5; j++) s ^= v << j | v >> (8 - j);
		SB[i] = s ^ 0x63; IS[s ^ 0x63] = i;
		for (int j = 0; j < 16; j++) MUL[j][i] = gf(i, j);
	}
}
#define EACH for (int i = 0; i < 16; i++)
static inline uint8x16_t veorq_u8(uint8x16_t a, uint8x16_t b) { EACH a.b[i] ^= b.b[i]; return a; }
static inline uint8x16_t vandq_u8(uint8x16_t a, uint8x16_t b) { EACH a.b[i] &= b.b[i]; return a; }
static inline uint8x16_t vaeseq_u8(uint8x16_t a, uint8x16_t k)
{
	uint8x16_t r;
	a = veorq_u8(a, k);
	EACH r.b[i] = SB[a.b[(i + 4 * (i % 4)) % 16]];
	return r;
}
static inline uint8x16_t vaesdq_u8(uint8x16_t a, uint8x16_t k)
{
	uint8x16_t r;
	a = veorq_u8(a, k);
	EACH r.b[(i + 4 * (i % 4)) % 16] = IS[a.b[i]];
	return r;
}
static inline uint8x16_t mixcol(uint8x16_t a, int c0, int c1, int c2, int c3)
{
	uint8x16_t r;
	const uint8_t *c[4] = { MUL[c0], MUL[c1], MUL[c2], MUL[c3] };
	EACH {
		const uint8_t *q = a.b + i / 4 * 4;
		r.b[i] = c[(4 - i % 4) % 4][q[0]] ^ c[(5 - i % 4) % 4][q[1]] ^ c[(6 - i % 4) % 4][q[2]] ^ c[(7 - i % 4) % 4][q[3]];
	}
	return r;
}
static inline uint8x16_t vaesmcq_u8(uint8x16_t a) { return mixcol(a, 2, 3, 1, 1); }
static inline uint8x16_t vaesimcq_u8(uint8x16_t a) { return mixcol(a, 14, 11, 13, 9); }
static inline uint8x16_t vld1q_u8(const uint8_t *p) { uint8x16_t r; memcpy(&r, p, 16); return r; }
static inline void vst1q_u8(uint8_t *p, uint8x16_t v) { memcpy(p, &v, 16); }
static inline uint8x16_t vextq_u8(uint8x16_t a, uint8x16_t b, int n) { uint8x16_t r; EACH r.b[i] = i + n < 16 ? a.b[i + n] : b.b[i + n - 16]; return r; }
static inline uint8x16_t vdupq_n_u8(uint8_t x) { uint8x16_t r; memset(&r, x, 16); return r; }
static inline uint32x4_t vdupq_n_u32(uint32_t x) { return (uint32x4_t){ { x, x, x, x } }; }
#define vgetq_lane_u32(v, n) ((v).w[n])
static inline uint64x1_t vcreate_u64(uint64_t x) { return (uint64x1_t){ x }; }
static inline uint64x2_t vcombine_u64(uint64x1_t a, uint64x1_t b) { return (uint64x2_t){ { a.d, b.d } }; }
static inline uint64x2_t vaddq_u64(uint64x2_t a, uint64x2_t b) { a.d[0] += b.d[0]; a.d[1] += b.d[1]; return a; }
static inline int64x2_t vshrq_n_s64(int64x2_t a, int n) { a.d[0] >>= n; a.d[1] >>= n; return a; }
