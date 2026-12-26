// Just enough of the kernel around mm/um_mem_flow.c to run its thread in user space, one round at a time.
#pragma once
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <setjmp.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define __init
#define UINT_MAX (~0U)
#define PAGE_SHIFT 12
#define MB_TO_PAGES(mb) ((mb) << (20 - PAGE_SHIFT))
#define PAGES_TO_MB(n) ((n) >> (20 - PAGE_SHIFT))
#define min(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ < b_ ? a_ : b_; })
#define max(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ > b_ ? a_ : b_; })
#define clamp(v, l, h) min(max(v, l), h)
#define GFP_KERNEL 0
#define core_param(n, v, t, p)
#define pr_info(...) printf(__VA_ARGS__)
#define pr_warn(...) printf(__VA_ARGS__)
static inline char *kasprintf(int g, const char *f, ...) { char *s; va_list a; va_start(a, f); int n = vasprintf(&s, f, a); va_end(a); return n < 0 ? NULL : s; }
#define kfree free
#define scnprintf snprintf

enum { NR_ACTIVE_FILE, NR_INACTIVE_FILE, NR_FILE_MAPPED, NR_FILE_DIRTY, NR_WRITEBACK, NR_ANON_MAPPED, NR_SHMEM, NR_UNEVICTABLE,
       NR_SLAB_RECLAIMABLE_B, NR_SLAB_UNRECLAIMABLE_B, NR_PAGETABLE, NR_KERNEL_STACK_KB, NR_ZSPAGES, WORKINGSET_REFAULT_FILE, NR_STATS };
extern unsigned long stat[NR_STATS];
#define global_node_page_state(i) stat[i]
#define global_node_page_state_pages(i) stat[i]
#define global_zone_page_state(i) stat[i]
#define IS_ENABLED(x) 1
#define totalram_pages() (6018ul << 8)
#define nr_free_pages() (90ul << 8)
static inline unsigned long um_erofs_zcache(void) { return 120ul << 8; }
extern unsigned long long physmem_size;

typedef long long ktime_t;
extern long long now;	// ns
#define ktime_get() now
#define ktime_ms_delta(a, b) (((a) - (b)) / 1000000)
#define ktime_get_boottime_seconds() (now / 1000000000)
extern int flushes;
#define WB_REASON_VMSCAN 1
#define wakeup_flusher_threads(r) ((void)(r), flushes++)

struct openflags { int r, w, c, cl; };
#define OPENFLAGS() ((struct openflags){ 0 })
static inline struct openflags of_read(struct openflags f) { f.r = 1; return f; }
static inline struct openflags of_rdwr(struct openflags f) { f.r = f.w = 1; return f; }
static inline struct openflags of_create(struct openflags f) { f.c = 1; return f; }
static inline struct openflags of_cloexec(struct openflags f) { f.cl = 1; return f; }
static inline int os_open_file(const char *n, struct openflags f, int m) { int fd = open(n, (f.w ? O_RDWR : O_RDONLY) | (f.c ? O_CREAT : 0), m); return fd < 0 ? -errno : fd; }
#define os_pread_file(fd, b, n, o) pread(fd, b, n, o)
#define os_pwrite_file(fd, b, n, o) ((void)!pwrite(fd, b, n, o))

struct task_struct;
#define current NULL
#define set_user_nice(t, n) do { } while (0)
#define kthread_run(f, d, n) ((void)(f), (struct task_struct *)1)
#define PTR_ERR_OR_ZERO(p) ((p) ? 0 : -1)
#define late_initcall(f) int ic_##f(void) { return f(); }
#define msecs_to_jiffies(ms) (ms)
void schedule_timeout_idle(long ms);
