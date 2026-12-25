// just enough around the kernel's lib/crypto/aes.c, whose #include lines are taken out, to use its generic AES here
#pragma once
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
typedef uint8_t u8; typedef uint32_t u32; typedef uint64_t u64;
#define ____cacheline_aligned __attribute__((aligned(64)))
#define __alias(x) __attribute__((alias(#x)))
#define EXPORT_SYMBOL(x)
#define EXPORT_SYMBOL_GPL(x)
#define EXPORT_SYMBOL_NS_GPL(x, ns)
#define IS_ENABLED(x) 0
#define MODULE_DESCRIPTION(x)
#define MODULE_AUTHOR(x)
#define MODULE_LICENSE(x)
#undef __always_inline
#define __always_inline inline __attribute__((always_inline))
#define __maybe_unused __attribute__((unused))
#define L1_CACHE_BYTES 64
#define barrier() __asm__ volatile("" : : : "memory")
#define AES_BLOCK_SIZE 16
#define AES_KEYSIZE_128 16
#define AES_KEYSIZE_192 24
#define AES_KEYSIZE_256 32
static inline u32 ror32(u32 x, int n) { return x >> n | x << (32 - n); }
static inline u32 rol32(u32 x, int n) { return x << n | x >> (32 - n); }
static inline u32 get_unaligned_le32(const void *p) { u32 x; memcpy(&x, p, 4); return x; }
static inline void put_unaligned_le32(u32 v, void *p) { memcpy(p, &v, 4); }
struct aes_enckey { u32 len, nrounds, padding[2]; union aes_enckey_arch { u32 rndkeys[60]; } k; };
struct aes_key {
	union { struct aes_enckey e; struct { u32 len, nrounds, padding[2]; union aes_enckey_arch k; }; };
	union aes_invkey_arch { u32 inv_rndkeys[60]; } inv_k;
};
struct crypto_aes_ctx { u32 key_enc[60], key_dec[60], key_length; };
static inline int aes_check_keylen(size_t n) { return n == 16 || n == 24 || n == 32 ? 0 : -EINVAL; }
typedef union { const struct aes_enckey *enc_key; const struct aes_key *full_key; } aes_encrypt_arg __attribute__((transparent_union));
