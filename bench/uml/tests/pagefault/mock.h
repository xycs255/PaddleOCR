/* 内核里的东西，够剪出来的真代码用；内存、映射和权限是真的（memfd、mmap） */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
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
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include "../direct/none.h"
#define direct_run(p, a, e, v) 1
#define direct_refault(m, v, pg, p, val) 0
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define PAGE_MASK (~(PAGE_SIZE - 1))
#define UM_KERN_PAGE_SIZE 4096
#define PMD_SIZE (1UL << 21)
#define PMD_SHIFT 21
#define PMD_MASK (~(PMD_SIZE - 1))
#define SZ_2M (1UL << 21)
#define READ_ONCE(x) (*(volatile __typeof__(x) *) &(x))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *) &(x) = (v))
#define likely(x) (x)
#define unlikely(x) (x)
#define __read_mostly
#define __init __attribute__((unused))
#define min(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a < _b ? _a : _b; })
#define max(a, b) ({ __typeof__(a) _a = (a); __typeof__(b) _b = (b); _a > _b ? _a : _b; })
#define max3(a, b, c) max(max((unsigned long) (a), (unsigned long) (b)), (unsigned long) (c))
#define min_t(t, a, b) min((t) (a), (t) (b))
#define ALIGN_DOWN(a, n) ((a) & ~((unsigned long) (n) - 1))
#define ALIGN(a, n) ALIGN_DOWN((a) + (n) - 1, n)
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define rounddown_pow_of_two(n) (1 << (31 - __builtin_clz(n)))
#define ilog2(n) (63 - __builtin_clzl(n))
#define order_base_2(n) ((n) < 2 ? 0 : 32 - __builtin_clz((n) - 1))
#define cmpxchg(p, o, n) __sync_val_compare_and_swap(p, o, n)
#define atomic_long_add(n, a) ((void) ((a)->c += (n)))
#define atomic_long_inc(a) atomic_long_add(1, a)
#define atomic_long_read(a) ((a)->c)
#define atomic_xchg(a, v) ({ int _o = (a)->c; (a)->c = (v); _o; })
#define DEFINE_PER_CPU_ALIGNED(t, n) __typeof__(t) n
#define raw_cpu_ptr(p) (p)
#define per_cpu(v, c) (v)
#define for_each_possible_cpu(c) for ((c) = 0; (c) < 1; (c)++)
#define rcu_read_lock() (rcu++)
#define rcu_read_unlock() (rcu--)
#define in_task() 1
/* um_uffd_contig, um_gc_pause: ../gcpause */
#define NR_PAGE_ORDERS 11
#define MAX_PAGE_ORDER 10
#define um_gc_pause_end() do { } while (0)
#define WARN_ON_ONCE(x) ({ if (x) die("WARN_ON_ONCE(" #x ")"); 0; })
#define BUG() die("BUG")
#define CXT(...) do { } while (0)
#define cohost_hot_inc(x) do { } while (0)
#define pr_info(...) do { } while (0)
#define seq_printf(m, ...) fprintf((m)->f, __VA_ARGS__)
#define __module_param_call(p, n, ops, arg, perm, l, f) \
	static const struct kernel_param n##_param __attribute__((unused)) = { ops, arg }
#define late_initcall(f) static int (*f##_p)(void) __attribute__((unused)) = f
#define DECLARE_WORK(n, f) struct work_struct n = { f }
#define queue_work(q, w) ((w)->fn(w))
#define core_initcall(f) static int (*f##_p)(void) __attribute__((unused)) = f
#define DECLARE_DELAYED_WORK(n, f) struct delayed_work n = { { f } }
#define to_delayed_work(w) ((struct delayed_work *) (w))
/* now, or noted for the test: which, and when */
#define queue_delayed_work(q, w, d) ((d) != 0 ? (void) (dw_next = (w), dw_in = (d)) : (w)->work.fn(&(w)->work))
#define INITIAL_JIFFIES 5000UL
#define time_after(a, b) ((long) ((b) - (a)) < 0)
#define bitmap_zalloc(n, g) calloc(((n) + 63) / 64 + 1, 8)
#undef test_bit
#undef set_bit
#define test_bit(n, a) ((a)[(n) / 64] >> ((n) % 64) & 1)
#define set_bit(n, a) ((a)[(n) / 64] |= 1UL << ((n) % 64))
struct work_struct { void (*fn)(struct work_struct *); };
struct delayed_work { struct work_struct work; };
static struct delayed_work *dw_next; static unsigned long dw_in, jiffies = 5000;
struct kernel_param;
struct kernel_param_ops { int (*set)(const char *, const struct kernel_param *); int (*get)(char *, const struct kernel_param *); };
struct kernel_param { const struct kernel_param_ops *ops; void *arg; };
typedef struct { long c; } atomic_long_t;
typedef struct { int c; } atomic_t;
typedef unsigned long long __u64;
struct seq_file { FILE *f; };
static int rcu;
static int param_set_int(const char *v, const struct kernel_param *kp) { *(int *) kp->arg = atoi(v); return 0; }
static int param_get_int(char *b, const struct kernel_param *kp) { return sprintf(b, "%d", *(int *) kp->arg); }
static void die(const char *fmt, ...);
static unsigned long rngs = 88172645463325252UL;
static unsigned long rnd(unsigned long n) { rngs ^= rngs << 13; rngs ^= rngs >> 7; rngs ^= rngs << 17; return (rngs >> 11) % n; }
static unsigned long long now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }

#define um_launch_add(mm, i, n) ((void) (n))
static struct { atomic_long_t calls, pages, tables; } um_move_stats;
#define um_launch_fault(...) do { } while (0)
