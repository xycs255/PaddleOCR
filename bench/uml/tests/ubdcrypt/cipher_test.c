// Tests of bench/native/vmxts.c on this machine, with the ARM intrinsics of neon.h: against OpenSSL, against the kernel's
// generic AES (lib/crypto/aes.c) and its test vectors (crypto/testmgr.h), and against a model of a disk with holes.
//
// cipher_test                   run all of it
// cipher_test --cases <file>    write cases for a64.py, which runs the arm64 machine code on them; OpenSSL made the answers
// cipher_test --shared <file>   check the vectors in the repository (bench/native/testdata/vmxts.txt)
// cipher_test --make <file>     make that file, with OpenSSL alone
// cipher_test --check <key>     print a key's check value
#include <openssl/evp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kaes.h"
#include "kaes_cut.inc"
#include "vectors.inc"
#include "vmxts.h"

static int bad, checks;
#define OK(c, ...) do { checks++; if (!(c)) { if (bad++ < 10) { printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } } while (0)

static uint64_t seed = 88172645463325252ull;
static uint64_t rnd(void) { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return seed; }
static void fill(uint8_t *p, size_t n) { while (n--) *p++ = rnd() >> 24; }
#define SAME(a, b, n) (!memcmp(a, b, n))

// ---- OpenSSL: whole data units of any size, 128-bit tweak
static void ossl(uint8_t *d, const uint8_t *s, size_t unit, const uint8_t *key, uint64_t lo, uint64_t hi, int dec)
{
	static EVP_CIPHER_CTX *c;
	uint8_t iv[16];
	int o = 0;
	memcpy(iv, &lo, 8); memcpy(iv + 8, &hi, 8);
	if (!c) c = EVP_CIPHER_CTX_new();
	if (!EVP_CipherInit_ex(c, EVP_aes_256_xts(), 0, key, iv, !dec) || !EVP_CipherUpdate(c, d, &o, s, unit) || o != (int)unit) { printf("OpenSSL failed\n"); exit(2); }
}
static void ossl_disk(uint8_t *d, const uint8_t *s, size_t len, const uint8_t *key, uint64_t unit, int dec)
{
	for (; len; len -= 4096, s += 4096, d += 4096, unit++) ossl(d, s, 4096, key, unit, 0, dec);
}

// ---- the kernel's generic AES, with crypto/xts.c's way of using it
static void kern(uint8_t *d, const uint8_t *s, size_t n, const uint8_t *key, int half, const uint8_t iv[16], int dec)
{
	struct aes_key kd; struct aes_enckey kt; uint64_t t[2], b[2];
	aes_preparekey(&kd, key, half); aes_prepareenckey(&kt, key + half, half);
	aes_encrypt((const struct aes_enckey *)&kt, (uint8_t *)t, iv);
	for (size_t i = 0; i < n; i += 16) {
		memcpy(b, s + i, 16); b[0] ^= t[0]; b[1] ^= t[1];
		if (dec) aes_decrypt(&kd, (uint8_t *)b, (uint8_t *)b); else aes_encrypt((const struct aes_enckey *)&kd.e, (uint8_t *)b, (uint8_t *)b);
		b[0] ^= t[0]; b[1] ^= t[1]; memcpy(d + i, b, 16);
		uint64_t c = -(t[1] >> 63) & 0x87; t[1] = t[1] << 1 | t[0] >> 63; t[0] = t[0] << 1 ^ c;
	}
}

static void vectors(void)
{
	static uint8_t a[4096];
	int nk = 0, nv = 0;
	for (unsigned i = 0; i < sizeof(aes_xts_tv_template) / sizeof(*aes_xts_tv_template); i++) {
		const struct cipher_testvec *v = &aes_xts_tv_template[i];
		uint64_t nr[2]; struct vmx_key k;
		if (v->len % 16 || v->len > sizeof(a)) continue;
		kern(a, (void *)v->ptext, v->len, (void *)v->key, v->klen / 2, (void *)v->iv, 0);
		OK(SAME(a, v->ctext, v->len), "kernel generic, vector %u", i); nk++;
		memcpy(nr, v->iv, 16);
		if (v->klen != 64 || v->len % 512 || nr[1] || nr[0] >> 52) continue;
		// the first bytes of a 4096-byte unit are what a shorter unit of the same number has
		vmx_setkey(&k, (void *)v->key);
		vmx_crypt(&k, a, v->ptext, v->len, nr[0] * 4096, 0); OK(SAME(a, v->ctext, v->len), "vmxts, vector %u", i);
		vmx_crypt(&k, a, a, v->len, nr[0] * 4096, 1); OK(SAME(a, v->ptext, v->len), "vmxts back, vector %u", i); nv++;
	}
	OK(nk >= 5 && nv >= 1, "only %d and %d vectors found", nk, nv);
	printf("vectors of testmgr.h: kernel generic %d, vmxts %d\n", nk, nv);
}

static uint64_t some_unit(int i)
{
	switch (i % 4) {
	case 0: return rnd() % 4096;
	case 1: return (1ull << 32) - 2 + rnd() % 4;		// across 2^32
	case 2: return rnd() >> 12;				// anything up to 2^52
	default: return (1ull << 32) * (1 + rnd() % 1000) + rnd() % 1000000;
	}
}

static void keys(void)
{
	static uint8_t p[2 * 4096 + 8], a[2 * 4096 + 8], b[2 * 4096 + 8], c[2 * 4096 + 8];
	for (int n = 0; n < 1000; n++) {
		uint8_t key[64], iv[16] = { 0 }, chk[16], z[16] = { 0 };
		struct vmx_key k;
		size_t len = (n % 8 ? 1 : 2) * 4096;
		uint64_t u = some_unit(n);
		int x = n % 9 ? 0 : 1 + n % 7;		// buffers that are not aligned
		fill(key, 64); fill(p, sizeof(p));
		if (n % 5 == 0) memset(p + x + 512 * (rnd() % 8), 0, 512);	// zeroes are data like any other to write
		vmx_setkey(&k, key);
		vmx_crypt(&k, a + x, p + x, len, u * 4096, 0);
		ossl_disk(b, p + x, len, key, u, 0);
		OK(SAME(a + x, b, len), "encrypting, key %d", n);
		memcpy(iv, &u, 8); kern(c, p + x, 4096, key, 32, iv, 0);
		OK(SAME(a + x, c, 4096), "encrypting against the kernel, key %d", n);
		vmx_crypt(&k, c + x, b, len, u * 4096, 1); OK(SAME(c + x, p + x, len), "decrypting OpenSSL's, key %d", n);
		memcpy(c + x, p + x, len); vmx_crypt(&k, c + x, c + x, len, u * 4096, 0); OK(SAME(c + x, b, len), "in place, key %d", n);
		vmx_crypt(&k, c + x, c + x, len, u * 4096, 1); OK(SAME(c + x, p + x, len), "in place back, key %d", n);
		ossl(b, z, 16, key, ~0ull, 0, 0); vmx_check(&k, chk); OK(SAME(chk, b, 16), "check value, key %d", n);
		key[rnd() % 64] ^= 1 << rnd() % 8; vmx_setkey(&k, key); vmx_check(&k, chk); OK(!SAME(chk, b, 16), "check value of another key, %d", n);
	}
	printf("1000 random keys, both ways, in and out of place, against OpenSSL and the kernel\n");
}

static void sectors(void)
{
	static uint8_t p[3 * 4096], w[3 * 4096], a[3 * 4096 + 1024], q[3 * 4096 + 1024];
	for (int round = 0; round < 4; round++) {
		uint8_t key[64]; struct vmx_key k; uint64_t u = some_unit(round);
		fill(key, 64); fill(p, sizeof(p)); vmx_setkey(&k, key); ossl_disk(w, p, sizeof(p), key, u, 0);
		// every start and every length, inside one unit and over two borders
		for (int from = 0; from < 24; from++) for (int n = 1; n <= 24 - from; n++) {
			size_t o = from * 512, l = n * 512;
			if (round > 1 && (from / 8 != (from + n - 1) / 8)) continue;
			memset(a, 0xee, sizeof(a)); memset(q, 0xee, sizeof(q));
			vmx_crypt(&k, a + 512, p + o, l, u * 4096 + o, 0); vmx_crypt(&k, q + 512, w + o, l, u * 4096 + o, 1);
			OK(SAME(a + 512, w + o, l) && SAME(q + 512, p + o, l), "sectors %d + %d", from, n);
			int clean = 1;
			for (int i = 0; i < 512; i++) clean &= a[i] == 0xee && q[i] == 0xee && a[512 + l + i] == 0xee && q[512 + l + i] == 0xee;
			OK(clean, "sectors %d + %d: wrote beside it", from, n);
		}
	}
	printf("every start and length of whole sectors, in one unit and across units\n");
}

static void model(void)
{
	enum { S = 128 };			// sectors, 16 units
	static uint8_t disk[S * 512], plain[S * 512], b[S * 512], keep[S * 512];
	int holes = 0;
	for (int t = 0; t < 40; t++) {
		uint8_t key[64]; struct vmx_key k; uint64_t base = some_unit(t) * 4096;
		fill(key, 64); vmx_setkey(&k, key); memset(disk, 0, sizeof(disk)); memset(plain, 0, sizeof(plain));
		for (int op = 0; op < 80; op++) {
			int a = rnd() % S, n = 1 + rnd() % (rnd() % 2 ? S - a : (S - a < 9 ? S - a : 9)), how = rnd() % 10;
			size_t o = a * 512, l = n * 512;
			if (how < 4) {
				if (rnd() % 5) fill(b, l); else memset(b, 0, l);
				memcpy(keep, b, l);
				vmx_crypt(&k, disk + o, b, l, base + o, 0); memcpy(plain + o, b, l);
				OK(SAME(keep, b, l), "writing changed its source");
				for (int i = 0; i < n; i++) { int z = 1; for (int j = 0; j < 512; j++) z &= !disk[o + i * 512 + j]; OK(!z, "data came out as a hole"); }
			} else if (how < 6) {
				memset(disk + o, 0, l); memset(plain + o, 0, l); holes++;
			} else {
				vmx_crypt(&k, b, disk + o, l, base + o, 1); OK(SAME(b, plain + o, l), "reading back, disk %d step %d", t, op);
				memcpy(b, disk + o, l); vmx_crypt(&k, b, b, l, base + o, 1); OK(SAME(b, plain + o, l), "reading back in place, disk %d step %d", t, op);
			}
		}
		fill(plain, 512); vmx_crypt(&k, disk, plain, 512, base, 0);	// it is not all holes
		vmx_crypt(&k, b, disk, sizeof(disk), base + 4096, 1); OK(!SAME(b, plain, sizeof(b)), "another place on the disk reads the same");
		key[63] ^= 1; vmx_setkey(&k, key); vmx_crypt(&k, b, disk, sizeof(disk), base, 1); OK(!SAME(b, plain, sizeof(b)), "another key reads the same");
	}
	printf("40 disks against a model: writes, %d holes, reads, another key, another place\n", holes);
}

static void hex(FILE *f, const uint8_t *p, size_t n) { while (n--) fprintf(f, "%02x", *p++); }
static void unhex(uint8_t *d, const char *s, int n) { for (int i = 0; i < n; i++) sscanf(s + 2 * i, "%2hhx", d + i); }
static void sha(uint8_t out[32], const uint8_t *p, size_t n) { unsigned l; EVP_Digest(p, n, out, &l, EVP_sha256(), 0); }

static void cases(const char *path)
{
	static uint8_t p[3 * 4096], w[3 * 4096];
	FILE *f = fopen(path, "w");
	for (int i = 0; i < 60; i++) {
		uint8_t key[64], chk[16], z[16] = { 0 };
		uint64_t u = some_unit(i); int from = i < 36 ? 0 : rnd() % 16, n = i < 36 ? 0 : 1 + rnd() % (24 - from);
		for (int j = 0, c = 0; !n && j < 8; j++) for (int l = 1; l <= 8 - j; l++) if (c++ == i) { from = j; n = l; }	// all 36 inside a unit
		size_t o = from * 512, l = n * 512;
		fill(key, 64); fill(p, sizeof(p)); ossl_disk(w, p, sizeof(p), key, u, 0); ossl(chk, z, 16, key, ~0ull, 0, 0);
		for (int j = from; j < from + n; j++) if (i % 3 == 2 && rnd() % 3 == 0) { memset(p + j * 512, 0, 512); memset(w + j * 512, 0, 512); }
		// what encrypting p must give is w only without holes: 0 says so
		fprintf(f, "%d %llu ", i % 3 != 2, (unsigned long long)(u * 4096 + o)); hex(f, key, 64); fprintf(f, " "); hex(f, chk, 16); fprintf(f, " ");
		hex(f, p + o, l); fprintf(f, " "); hex(f, w + o, l); fprintf(f, "\n");
	}
	fclose(f);
}

// text of the shared file: what is in it says its first line
static uint8_t pattern(int s, size_t i) { return s + i * 131 + (i >> 8) * 7 + (i >> 12) * 29; }
static void make(const char *path)
{
	static uint8_t p[8 * 4096], w[8 * 4096];
	static const struct { uint64_t off; unsigned len; } t[] = { { 0, 4096 }, { 512, 512 }, { 4096 * 5 + 1024, 3072 }, { 4096ull * 0xffffffff, 8192 },
		{ 4096ull * 0x123456789 + 3584, 512 }, { 1ull << 40, 32768 } };
	FILE *f = fopen(path, "w");
	fprintf(f, "# vmxts 1: made with OpenSSL. data <key> <byte offset> <length> <s> <SHA-256 of the encrypted bytes>; plain byte i is\n"
		"# (s + i * 131 + (i >> 8) * 7 + (i >> 12) * 29) & 255. check <key> <check value>. The keys are test keys.\n");
	for (unsigned i = 0; i < sizeof(t) / sizeof(*t); i++) {
		uint8_t key[64], h[32], z[16] = { 0 }; size_t in = t[i].off % 4096, l = t[i].len, all = (in + l + 4095) / 4096 * 4096;
		for (int j = 0; j < 64; j++) key[j] = 17 * i + 3 * j + 1;
		memset(p, 0, sizeof(p)); for (size_t j = 0; j < l; j++) p[in + j] = pattern(i, j);
		ossl_disk(w, p, all, key, t[i].off / 4096, 0); sha(h, w + in, l);
		fprintf(f, "data "); hex(f, key, 64); fprintf(f, " %llu %u %u ", (unsigned long long)t[i].off, t[i].len, i); hex(f, h, 32); fprintf(f, "\n");
		ossl(w, z, 16, key, ~0ull, 0, 0); fprintf(f, "check "); hex(f, key, 64); fprintf(f, " "); hex(f, w, 16); fprintf(f, "\n");
	}
	fclose(f);
}
static void shared(const char *path)
{
	static uint8_t p[8 * 4096], w[8 * 4096]; char line[1024], ks[200], hs[100]; int n = 0;
	FILE *f = fopen(path, "r");
	if (!f) { printf("FAIL: no %s\n", path); exit(1); }
	while (fgets(line, sizeof(line), f)) {
		unsigned long long off; unsigned len, s; uint8_t key[64], want[32], h[32]; struct vmx_key k;
		if (sscanf(line, "data %199s %llu %u %u %99s", ks, &off, &len, &s, hs) == 5) {
			unhex(key, ks, 64); unhex(want, hs, 32); vmx_setkey(&k, key);
			for (size_t j = 0; j < len; j++) p[j] = pattern(s, j);
			vmx_crypt(&k, w, p, len, off, 0); sha(h, w, len); OK(SAME(h, want, 32), "shared vector %d", n);
			vmx_crypt(&k, w, w, len, off, 1); OK(SAME(w, p, len), "shared vector %d back", n); n++;
		} else if (sscanf(line, "check %199s %99s", ks, hs) == 2) {
			unhex(key, ks, 64); unhex(want, hs, 16); vmx_setkey(&k, key); vmx_check(&k, h); OK(SAME(h, want, 16), "shared check value %d", n); n++;
		}
	}
	OK(n == 12, "%d shared vectors, not 12", n);
	printf("%d shared vectors\n", n);
	fclose(f);
}

int main(int ac, char **av)
{
	if (ac == 3 && !strcmp(av[1], "--cases")) { cases(av[2]); return 0; }
	if (ac == 3 && !strcmp(av[1], "--check")) {
		uint8_t key[64], z[16] = { 0 };
		unhex(key, av[2], 64);
		static EVP_CIPHER_CTX *c; int o; uint8_t iv[16]; memset(iv, 0xff, 8); memset(iv + 8, 0, 8); c = EVP_CIPHER_CTX_new();
		// OpenSSL refuses a key with two equal halves for encrypting: then with AES alone
		if (memcmp(key, key + 32, 32)) ossl(z, z, 16, key, ~0ull, 0, 0);
		else { uint8_t t[16]; EVP_EncryptInit_ex(c, EVP_aes_256_ecb(), 0, key, 0); EVP_CIPHER_CTX_set_padding(c, 0); EVP_EncryptUpdate(c, t, &o, iv, 16); EVP_EncryptUpdate(c, z, &o, t, 16); for (int i = 0; i < 16; i++) z[i] ^= t[i]; }
		hex(stdout, z, 16); printf("\n"); return 0;
	}
	if (ac == 3 && !strcmp(av[1], "--make")) { make(av[2]); return 0; }
	if (ac == 3 && !strcmp(av[1], "--shared")) shared(av[2]);
	else { vectors(); keys(); sectors(); model(); }
	printf("%d checks, %d wrong\n", checks, bad);
	return !!bad;
}
