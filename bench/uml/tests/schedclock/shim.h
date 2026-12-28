/* What the pieces cut out of arch/arm64/um/cntvct.c need, on a normal host: a counter and a host clock that the test moves. */
#define _GNU_SOURCE
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
typedef uint64_t u64;
typedef int64_t s64;
#define NSEC_PER_SEC 1000000000L
#define HZ 250
#define TICK_NSEC (NSEC_PER_SEC / HZ)
#define INITIAL_JIFFIES ((unsigned long)(unsigned int)(-300 * HZ))
#undef __always_inline
#define __always_inline inline __attribute__((always_inline))
#define noinline __attribute__((noinline))
#define notrace
#define __init
#define __read_mostly
#define ____cacheline_aligned __attribute__((aligned(64)))
#define unlikely(x) __builtin_expect(!!(x), 0)
#define min(a, b) ((a) < (b) ? (a) : (b))
#define max(a, b) ((a) > (b) ? (a) : (b))
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELAXED)
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define smp_store_release(p, v) __atomic_store_n(p, (v), __ATOMIC_RELEASE)
#define core_param(...) struct swallow
#define pr_info(...) (void)0
static __always_inline u64 mul_u64_u64_shr(u64 a, u64 b, unsigned int s) { return (unsigned __int128)a * b >> s; }
static __always_inline u64 mul_u64_u64_div_u64(u64 a, u64 b, u64 c) { return (unsigned __int128)a * b / c; }

/* a CPU loses its host CPU, at the worst places */
static __thread unsigned int seed;
static int pauses;			/* 1 in this many; 0 = never */
static void pause_here(void) { if (pauses && !(rand_r(&seed) % pauses)) usleep(rand_r(&seed) % 300); }

typedef struct { atomic_int v; } raw_spinlock_t;
#define DEFINE_RAW_SPINLOCK(x) raw_spinlock_t x
#define raw_spin_lock_irqsave(l, f) do { (void)(f); while (atomic_exchange(&(l)->v, 1)) sched_yield(); } while (0)
#define raw_spin_trylock_irqsave(l, f) ({ (void)(f); !atomic_exchange(&(l)->v, 1); })
#define raw_spin_unlock_irqrestore(l, f) atomic_store(&(l)->v, 0)

/* include/linux/seqlock.h's, without the checkers */
typedef struct { unsigned int sequence; } seqcount_latch_t;
#define SEQCNT_LATCH_ZERO(x) { 0 }
static __always_inline unsigned int raw_read_seqcount_latch(const seqcount_latch_t *s) { return __atomic_load_n(&s->sequence, __ATOMIC_ACQUIRE); }
static __always_inline int raw_read_seqcount_latch_retry(const seqcount_latch_t *s, unsigned int start)
{
	__atomic_thread_fence(__ATOMIC_ACQUIRE);
	return unlikely(READ_ONCE(s->sequence) != start);
}
static void raw_write_seqcount_latch(seqcount_latch_t *s)
{
	__atomic_thread_fence(__ATOMIC_RELEASE);
	WRITE_ONCE(s->sequence, s->sequence + 1);
	__atomic_thread_fence(__ATOMIC_RELEASE);
}
static void write_seqcount_latch_begin(seqcount_latch_t *s) { raw_write_seqcount_latch(s); pause_here(); }
static void write_seqcount_latch(seqcount_latch_t *s) { pause_here(); raw_write_seqcount_latch(s); pause_here(); }
static void write_seqcount_latch_end(seqcount_latch_t *s) { (void)s; pause_here(); }

/* the page of the vDSO: only what publish_check() writes */
static struct um_vvar { u64 cs_off, check_cnt; } the_vv, *vv = &the_vv;
struct clocksource { int unused; };
static unsigned int um_time_dilate = 1;
static unsigned long jiffies = INITIAL_JIFFIES;

/* Awake cycles and slept ones. Each read of the counter takes "step" cycles, so all reads of all threads have an order. */
static atomic_ullong awake, slept;
static u64 step;
static u64 sim_hz = 19200000;
static u64 cntvct(void)
{
	u64 a = atomic_fetch_add(&awake, step) + step;

	return a + atomic_load(&slept);
}
static u64 ns_of(u64 cycles) { return (unsigned __int128)cycles * NSEC_PER_SEC / sim_hz; }
static u64 os_nsecs(void) { return 77 * NSEC_PER_SEC + ns_of(atomic_load(&awake)); }
