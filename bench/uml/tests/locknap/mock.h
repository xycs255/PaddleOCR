/* mock.h - what the lock code stands on: a CPU is a thread, the atomics are the compiler's */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
#ifndef __LITTLE_ENDIAN
#define __LITTLE_ENDIAN 1234
#endif
#define CONFIG_NR_CPUS 64
#define CONFIG_QUEUED_SPINLOCKS 1
typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32;
typedef struct { int counter; } atomic_t;
#undef __always_inline
#define __always_inline inline __attribute__((always_inline))
#define __pure __attribute__((pure))
#define __percpu
#define __read_mostly
#define __lockfunc
#define __visible
#define likely(x) __builtin_expect(!!(x), 1)
#define unlikely(x) __builtin_expect(!!(x), 0)
#define READ_ONCE(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define WRITE_ONCE(x, v) __atomic_store_n(&(x), v, __ATOMIC_RELAXED)
#define BUILD_BUG_ON(x) _Static_assert(!(x), #x)
#define EXPORT_SYMBOL(x)
#define core_param(...)
#define NSEC_PER_USEC 1000L
#define min(a, b) ({ __typeof__(a) a_ = (a), b_ = (b); a_ < b_ ? a_ : b_; })
#define cpu_relax() __builtin_ia32_pause()
#define prefetchw(p) __builtin_prefetch(p, 1)
#define barrier() __asm__ volatile("" ::: "memory")
#define smp_wmb() __atomic_thread_fence(__ATOMIC_RELEASE)
#define smp_store_release(p, v) __atomic_store_n(p, v, __ATOMIC_RELEASE)
#define smp_load_acquire(p) __atomic_load_n(p, __ATOMIC_ACQUIRE)
#define atomic_read(a) __atomic_load_n(&(a)->counter, __ATOMIC_RELAXED)
#define atomic_set(a, v) __atomic_store_n(&(a)->counter, v, __ATOMIC_RELAXED)
#define atomic_try_cmpxchg_acquire(a, o, n) __atomic_compare_exchange_n(&(a)->counter, (int *) (o), n, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)
#define atomic_try_cmpxchg_relaxed(a, o, n) __atomic_compare_exchange_n(&(a)->counter, (int *) (o), n, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)
#define atomic_fetch_or_acquire(v, a) __atomic_fetch_or(&(a)->counter, v, __ATOMIC_ACQUIRE)
#define xchg_relaxed(p, v) __atomic_exchange_n(p, v, __ATOMIC_RELAXED)
/* more waiters than CPUs: let the one run that is waited for, as a phone's host does after a slice. n: counts */
extern int yields;
static inline void relax_(int *n) { cpu_relax(); if (yields && !(++*n & 1023)) sched_yield(); }
#define cond_load_(p, cond, how) ({ __typeof__(*(p)) VAL; int n_ = 0; while (VAL = __atomic_load_n(p, how), !(cond)) relax_(&n_); VAL; })
#define smp_cond_load_acquire(p, c) cond_load_(p, c, __ATOMIC_ACQUIRE)
#define smp_cond_load_relaxed(p, c) cond_load_(p, c, __ATOMIC_RELAXED)
#define atomic_cond_read_acquire(a, c) ({ int VAL_; VAL_ = cond_load_(&(a)->counter, c, __ATOMIC_ACQUIRE); VAL_; })
#define atomic_cond_read_relaxed(a, c) ({ int VAL_; VAL_ = cond_load_(&(a)->counter, c, __ATOMIC_RELAXED); VAL_; })
struct mcs_spinlock { struct mcs_spinlock *next; int locked, count; };
#define arch_mcs_spin_lock_contended(l) ((void) smp_cond_load_acquire(l, VAL))
#define arch_mcs_spin_unlock_contended(l) smp_store_release(l, 1)
extern __thread int cpu_;
#define smp_processor_id() cpu_
/* only for the queue's nodes: four of 16 bytes for each thread, cut.py takes the kernel's qnodes[] out */
static char pcpu_[CONFIG_NR_CPUS][64] __attribute__((aligned(64)));
#define qnodes ((struct qnode *) pcpu_[0])
#define per_cpu_ptr(p, cpu) ((__typeof__(p)) ((char *) (p) + 64 * (cpu)))
#define this_cpu_ptr(p) per_cpu_ptr(p, cpu_)
#define __this_cpu_dec(v) ((void) (*per_cpu_ptr(&(v), cpu_))--)
#define trace_contention_begin(l, f) do { } while (0)
#define trace_contention_end(l, f) do { } while (0)
#define lockevent_inc(e) do { } while (0)
#define lockevent_cond_inc(e, c) do { } while (0)
enum { UM_NAPS, UM_NAP_TICKS };
extern long prof[2];
#define um_prof_add(i, n) ((void) __atomic_fetch_add(&prof[i], n, __ATOMIC_RELAXED))
static inline unsigned long long now_ns(void) { struct timespec t; syscall(__NR_clock_gettime, CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }
static inline unsigned long long vnow(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ULL + t.tv_nsec; }
#define os_spin_now() vnow()
#define os_spin_freq() 1000000000ULL
#define os_prof_clock() vnow()
#define os_prof_ns(t) (t)
void os_spin_nap(void);
