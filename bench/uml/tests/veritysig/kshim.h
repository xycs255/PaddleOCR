// Just enough of the kernel around fs/verity/init.c and signature.c to run them in user space
#pragma once
#include <errno.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef uint8_t u8;
typedef uint16_t __le16;
#define __init
#define __ro_after_init
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define cpu_to_le16(x) ((uint16_t)(x))
#define IS_ERR(p) ((unsigned long)(p) >= (unsigned long)-4095)
#define panic(...) abort()
#define GFP_KERNEL 0
#define kzalloc(n, g) calloc(1, n)
#define kfree free
#define core_param(n, v, t, p) static void param_##n(bool on) { v = on; }
#define late_initcall(f) static int initcall(void) { return f(); }

struct super_block { const char *s_id; };
struct inode { struct super_block *i_sb; unsigned long long i_ino; };
struct fsverity_hash_alg { unsigned digest_size; };
extern const struct fsverity_hash_alg fsverity_hash_algs[2];
struct merkle_tree_params { const struct fsverity_hash_alg *hash_alg; };
struct fsverity_info { struct merkle_tree_params tree_params; u8 file_digest[64]; const struct inode *inode; };
struct fsverity_formatted_digest { char magic[8]; __le16 digest_algorithm, digest_size; u8 digest[]; };

struct key { struct { unsigned long nr_leaves_on_tree; } keys; };
struct key *keyring_alloc(const char *name, ...);
#define KUIDT_INIT(x) x
#define KGIDT_INIT(x) x
#define current_cred() 0
enum { KEY_POS_SEARCH = 1, KEY_USR_VIEW = 2, KEY_USR_READ = 4, KEY_USR_WRITE = 8, KEY_USR_SEARCH = 16, KEY_USR_SETATTR = 32 };
#define KEY_ALLOC_NOT_IN_QUOTA 0
#define VERIFYING_UNSPECIFIED_SIGNATURE 0
int verify_pkcs7_signature(const void *d, size_t n, const void *sig, size_t len, struct key *k, int use, void *a, void *b);
#define LSM_INT_FSVERITY_BUILTINSIG_VALID 0
#define security_inode_setintegrity(i, t, v, n) 0

struct ctl_table { const char *procname; void *data; int maxlen, mode; void *proc_handler, *extra1, *extra2; };
#define proc_dointvec_minmax NULL
#define SYSCTL_ZERO NULL
#define SYSCTL_ONE NULL
void __register_sysctl_init(const char *path, const struct ctl_table *t, const char *name, size_t n);
#define register_sysctl_init(p, t) __register_sysctl_init(p, t, #t, ARRAY_SIZE(t))

struct va_format { const char *fmt; va_list *va; };
#define DEFINE_RATELIMIT_STATE(n, i, b) int n = 0
#define __ratelimit(r) (++*(r) > 0)
static inline void nothing(const char *f, ...) { }
#define printk nothing
#define fsverity_err(i, ...) ((void)(i), nothing(__VA_ARGS__))
#define fsverity_check_hash_algs() ((void)0)
#define fsverity_init_info_cache() ((void)0)
#define fsverity_init_workqueue() ((void)0)
#define fsverity_init_bpf() ((void)0)
