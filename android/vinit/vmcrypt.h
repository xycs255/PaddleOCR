// vmkeys.c、vmgk.c 共用：读 vinit 放在 /dev/vmkeys 里的密钥，AES-256-GCM 包一层、解一层。
// 用的是系统自带的 libcrypto（BoringSSL）；头文件不在 NDK 里，要的几个在这里声明，OpenSSL 的同名同参数，离线测试就拿它来对。
#pragma once
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_ERROR, VMTAG, __VA_ARGS__)
#else
#define LOG(...) (fprintf(stderr, VMTAG ": " __VA_ARGS__), fputc('\n', stderr))
#endif
#ifndef VMKEYS_DIR
#define VMKEYS_DIR "/dev/vmkeys"
#endif

typedef struct evp_cipher_st EVP_CIPHER;
typedef struct evp_cipher_ctx_st EVP_CIPHER_CTX;
typedef struct env_md_st VM_MD;
extern const EVP_CIPHER *EVP_aes_256_gcm(void);
extern EVP_CIPHER_CTX *EVP_CIPHER_CTX_new(void);
extern void EVP_CIPHER_CTX_free(EVP_CIPHER_CTX *);
extern int EVP_CIPHER_CTX_ctrl(EVP_CIPHER_CTX *, int, int, void *);
extern int EVP_EncryptInit_ex(EVP_CIPHER_CTX *, const EVP_CIPHER *, void *, const uint8_t *, const uint8_t *);
extern int EVP_EncryptUpdate(EVP_CIPHER_CTX *, uint8_t *, int *, const uint8_t *, int);
extern int EVP_EncryptFinal_ex(EVP_CIPHER_CTX *, uint8_t *, int *);
extern int EVP_DecryptInit_ex(EVP_CIPHER_CTX *, const EVP_CIPHER *, void *, const uint8_t *, const uint8_t *);
extern int EVP_DecryptUpdate(EVP_CIPHER_CTX *, uint8_t *, int *, const uint8_t *, int);
extern int EVP_DecryptFinal_ex(EVP_CIPHER_CTX *, uint8_t *, int *);
extern int RAND_bytes(uint8_t *, int);
enum { VM_GET_TAG = 0x10, VM_SET_TAG = 0x11 };   // EVP_CTRL_AEAD_GET_TAG、SET_TAG

enum { SEAL_MAGIC = 4, SEAL_IV = 12, SEAL_TAG = 16, SEAL_HEAD = SEAL_MAGIC + SEAL_IV, SEAL_MORE = SEAL_HEAD + SEAL_TAG, SEAL_MAX = 1 << 20 };

static inline void vm_wipe(void *p, size_t n) {
    for (volatile uint8_t *v = p; n--;) *v++ = 0;
}

// 正好 n 个字节才算读到
static inline int vm_read(const char *path, uint8_t *out, size_t n) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t at = 0;
    ssize_t r;
    while (at < n && (r = read(fd, out + at, n - at)) > 0) at += r;
    uint8_t more;
    int ok = at == n && read(fd, &more, 1) == 0;
    close(fd);
    return ok ? 0 : -1;
}

// out 要有 n + SEAL_MORE 那么大：四个字母、随机数、密文、校验
static inline int vm_seal(const uint8_t key[32], const char magic[4], const uint8_t *in, size_t n, uint8_t *out) {
    if (n > SEAL_MAX) return -1;
    int w = 0, e = 0;
    memcpy(out, magic, SEAL_MAGIC);
    EVP_CIPHER_CTX *c = EVP_CIPHER_CTX_new();
    int ok = c && RAND_bytes(out + SEAL_MAGIC, SEAL_IV) == 1 && EVP_EncryptInit_ex(c, EVP_aes_256_gcm(), NULL, key, out + SEAL_MAGIC) == 1 &&
             EVP_EncryptUpdate(c, NULL, &w, out, SEAL_MAGIC) == 1 && EVP_EncryptUpdate(c, out + SEAL_HEAD, &w, in, (int)n) == 1 && w == (int)n &&
             EVP_EncryptFinal_ex(c, out + SEAL_HEAD + n, &e) == 1 && e == 0 && EVP_CIPHER_CTX_ctrl(c, VM_GET_TAG, SEAL_TAG, out + SEAL_HEAD + n) == 1;
    EVP_CIPHER_CTX_free(c);
    return ok ? 0 : -1;
}

// 解开放进新分的一块，长度是返回值；不是我们包的、改过一位的都是 -1
static inline long vm_open(const uint8_t key[32], const char magic[4], const uint8_t *in, size_t n, uint8_t **out) {
    *out = NULL;
    if (n < SEAL_MORE || n > SEAL_MAX + SEAL_MORE || memcmp(in, magic, SEAL_MAGIC)) return -1;
    size_t len = n - SEAL_MORE;
    uint8_t *b = malloc(len + 1), tag[SEAL_TAG];
    int w = 0, e = 0;
    EVP_CIPHER_CTX *c = EVP_CIPHER_CTX_new();
    memcpy(tag, in + n - SEAL_TAG, SEAL_TAG);
    int ok = b && c && EVP_DecryptInit_ex(c, EVP_aes_256_gcm(), NULL, key, in + SEAL_MAGIC) == 1 && EVP_DecryptUpdate(c, NULL, &w, in, SEAL_MAGIC) == 1 &&
             EVP_DecryptUpdate(c, b, &w, in + SEAL_HEAD, (int)len) == 1 && w == (int)len && EVP_CIPHER_CTX_ctrl(c, VM_SET_TAG, SEAL_TAG, tag) == 1 &&
             EVP_DecryptFinal_ex(c, b + len, &e) == 1;
    EVP_CIPHER_CTX_free(c);
    if (!ok) {
        if (b) vm_wipe(b, len);
        free(b);
        return -1;
    }
    *out = b;
    return (long)len;
}
