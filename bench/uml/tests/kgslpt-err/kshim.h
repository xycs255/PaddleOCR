/* kshim.h - what kgslpt_err.c needs of the kernel, for err_test.c (see check-kgslpt-err.sh) */
#ifndef KSHIM_H
#define KSHIM_H
#define _GNU_SOURCE
#include <ctype.h>
#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

typedef uint32_t u32;
typedef unsigned long long u64;
#define ERESTARTSYS 512
#define TASK_COMM_LEN 16
#define HZ 250
#define likely(x) (x)
#define unlikely(x) (x)
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define min_t(t, a, b) ((t)(a) < (t)(b) ? (t)(a) : (t)(b))
#define min(a, b) ((a) < (b) ? (a) : (b))

typedef struct { long v; } atomic_long_t;
#define atomic_long_inc(p) ((void)__atomic_add_fetch(&(p)->v, 1, __ATOMIC_SEQ_CST))
#define atomic_long_add(n, p) ((void)__atomic_add_fetch(&(p)->v, n, __ATOMIC_SEQ_CST))
#define atomic_long_read(p) __atomic_load_n(&(p)->v, __ATOMIC_SEQ_CST)
typedef pthread_mutex_t spinlock_t;
#define DEFINE_SPINLOCK(n) pthread_mutex_t n = PTHREAD_MUTEX_INITIALIZER
extern __thread int locked;		/* the host is never asked with a spinlock held */
#define spin_lock_irqsave(l, f) do { (f) = 0; pthread_mutex_lock(l); locked++; } while (0)
#define spin_unlock_irqrestore(l, f) do { (void)(f); locked--; pthread_mutex_unlock(l); } while (0)

struct task_struct { int pid; struct task_struct *group_leader; char comm[TASK_COMM_LEN]; };
extern __thread struct task_struct *current;
#define task_pid_nr(t) ((t)->pid)
#define task_tgid_nr(t) ((t)->group_leader->pid)

extern int fail_alloc;
#define kzalloc_obj(x) ((__typeof__(x) *)(fail_alloc ? NULL : calloc(1, sizeof(x))))
#define kfree(p) free(p)
u64 local_clock(void);
struct ratelimit { int left; };
#define DEFINE_RATELIMIT_STATE(n, i, b) struct ratelimit n = { b }
#define __ratelimit(r) (__atomic_sub_fetch(&(r)->left, 1, __ATOMIC_SEQ_CST) >= 0)
extern char console[8192];
void say(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
#define pr_err(...) say(__VA_ARGS__)
#define pr_info(...) say(__VA_ARGS__)
__attribute__((format(printf, 3, 4))) static inline int scnprintf(char *b, size_t n, const char *fmt, ...)
{
	va_list va;
	int r;

	if (!n)
		return 0;
	va_start(va, fmt);
	r = vsnprintf(b, n, fmt, va);
	va_end(va);
	return r >= (int)n ? (int)n - 1 : r;
}
struct seq_file { char b[16384]; size_t n; };
void seq_printf(struct seq_file *m, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
int os_ioctl_generic(int fd, unsigned int cmd, unsigned long arg);
#endif
