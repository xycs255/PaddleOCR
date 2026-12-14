/*
 * gputrace_core.h - GPU 直通 G0B 的 trace.real 核心（纯 C，不依赖 JNI / EGL / Vulkan，host 上可单测）。
 *
 * 做什么：在**一个专用线程**上装线程级 seccomp 过滤器（SECCOMP_RET_TRAP，不加 TSYNC），按系统调用号陷入：
 *   ioctl（仅 cmd 的 type ∈ {0x09 kgsl, 'b' dma-buf/binder, '>' sync_file, 'H' dma-heap, 'I' ion}）、openat、close、
 *   dup、dup3、mmap（fd != -1）、munmap（仅起址在 kgsl SVM 窗口 [64G,256G) 内）、mremap、ppoll、read、lseek、getppid（只用来标定陷入往返）；其余全部放行。
 *   SIGSYS 处理函数里用本文件自己的 `svc #0; ret` 桩（x86_64 host 上是 `syscall; ret`）重发被陷入的系统调用并计时，
 *   BPF 显式放行「ip 落在桩范围内」与 rt_sigreturn（否则递归）。记录聚合表（192 槽，无锁 CAS）、对数分桶直方图、
 *   16384 条事件环、fd 类别表、mmap / openat / 阻塞 / TBI / 被拒 / 新 fd 等统计。
 *
 * 处理函数里**只许**：桩、原子操作、memcpy、无锁线程槽表（不用 __thread）、clock_gettime（vDSO，不陷入）；不许 malloc / stdio / 别的 libc。
 * 读用户结构：只在内核已经接受了这个指针（返回值 >= 0）之后才读，所以坏指针只会得到 EFAULT 而不会 SEGV
 * （比设计里的 process_vm_readv 少一个依赖：不用担心 App 的 seccomp 白名单有没有它）。
 * 不是我们陷入集合里的 SIGSYS（= App 自己的 seccomp 过滤器拦了什么，或 si_code != SYS_SECCOMP）：返回 -ENOSYS 并记 appfilter；
 * 处理函数重入（再次陷入）同样返回 -ENOSYS，不递归。
 *
 * 只记路径、ioctl 号、返回值、结构头字节（<= 64）、指针高字节；不 dump 命令流 / 厂商库内容。
 * 一个进程只能装一次（过滤器卸不掉）；用完进程即退。
 *
 * 用法：每个二进制里只 #include 一次（含一段全局汇编桩）。_GNU_SOURCE 必须在 include 之前定义（ucontext 的寄存器名）。
 */
#ifndef GPUTRACE_CORE_H
#define GPUTRACE_CORE_H

#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#if defined(__aarch64__)
#define GT_ARCH AUDIT_ARCH_AARCH64
#elif defined(__x86_64__)
#define GT_ARCH AUDIT_ARCH_X86_64
#else
#error "gputrace_core.h: only aarch64 (phone) and x86_64 (host test)"
#endif

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif
#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif

/* ------------------------------------------------------------------ */
/* 重发桩：long gt_svc_stub(long nr, long a0..a5)；原样返回内核返回值（负数 = -errno）                      */
/* ------------------------------------------------------------------ */
extern long gt_svc_stub(long nr, long a0, long a1, long a2, long a3, long a4, long a5);
extern char gt_svc_stub_end[];

#if defined(__aarch64__)
__asm__(".text\n"
	".align 4\n"
	".globl gt_svc_stub\n"
	".hidden gt_svc_stub\n"
	".type gt_svc_stub,%function\n"
	"gt_svc_stub:\n"
	"	mov x8, x0\n"
	"	mov x0, x1\n"
	"	mov x1, x2\n"
	"	mov x2, x3\n"
	"	mov x3, x4\n"
	"	mov x4, x5\n"
	"	mov x5, x6\n"
	"	svc #0\n"
	"	ret\n"
	".globl gt_svc_stub_end\n"
	".hidden gt_svc_stub_end\n"
	"gt_svc_stub_end:\n"
	".size gt_svc_stub, .-gt_svc_stub\n");
#else
__asm__(".text\n"
	".globl gt_svc_stub\n"
	".hidden gt_svc_stub\n"
	".type gt_svc_stub,@function\n"
	"gt_svc_stub:\n"
	"	movq %rdi, %rax\n"
	"	movq %rsi, %rdi\n"
	"	movq %rdx, %rsi\n"
	"	movq %rcx, %rdx\n"
	"	movq %r8, %r10\n"
	"	movq %r9, %r8\n"
	"	movq 8(%rsp), %r9\n"
	"	syscall\n"
	"	ret\n"
	".globl gt_svc_stub_end\n"
	".hidden gt_svc_stub_end\n"
	"gt_svc_stub_end:\n"
	".size gt_svc_stub, .-gt_svc_stub\n");
#endif

/* ------------------------------------------------------------------ */
/* 常量                                                                   */
/* ------------------------------------------------------------------ */
#define GT_SLOTS 192
#define GT_HB 168       /* 对数直方图桶数：每 2 倍 4 个子桶，最大约 2^42 ns */
#define GT_MAXF 4       /* 已知 cmd 的跟踪字段数 */
#ifndef GT_RING
#define GT_RING 65536 /* G0C 一次要记 ~2 万+事件（2 API x 120 帧）；G0B 远小于它。bss 2 MB，按需才真正占内存 */
#endif
#define GT_MAXFD 4096
#define GT_NOPEN 32
#define GT_NTID 64
#define GT_NAPP 8
#define GT_CALIB_MAX 2048
#define GT_ITERS 40
#define GT_NPH 12 /* G0B 只用前 8 个（trace.phase.* 只输出 n>0 的阶段）；8..11 给 G0C */
#define GT_BLOCK_NS 1000000ULL

enum { GC_UNK = 0, GC_KGSL, GC_DMABUF, GC_SYNC, GC_DMAHEAP, GC_ION, GC_BINDER, GC_SYS, GC_PROC, GC_OTHER, GC_N };
static const char *const GT_CLS_NAME[GC_N] = { "unknown", "kgsl", "dmabuf", "sync", "dmaheap", "ion", "binder", "sys", "proc", "other" };

enum { PH_SETUP = 0, PH_GL_FIRST, PH_GL_ITER, PH_VK_FIRST, PH_VK_ITER, PH_VK_TL, PH_AHB_CPU, PH_AHB_GPU, PH_VK_AHB, PH_G0C_GL_SETUP, PH_G0C_GL, PH_G0C_VK_SETUP };
static const char *const GT_PH_NAME[GT_NPH] = { "setup", "gl_first", "gl_iter", "vk_first", "vk_iter", "vk_timeline", "ahb_cpu", "ahb_gpu", "vk_ahb", "g0c_gl_setup", "g0c_gl", "g0c_vk_setup" };

/* 被陷入的系统调用号（BPF 与处理函数共用） */
#define GT_NR_IOCTL __NR_ioctl
#define GT_NR_OPENAT __NR_openat
#define GT_NR_CLOSE __NR_close
#define GT_NR_DUP __NR_dup
#define GT_NR_DUP3 __NR_dup3
#define GT_NR_MMAP __NR_mmap
#define GT_NR_MUNMAP __NR_munmap
#define GT_NR_MREMAP __NR_mremap
#define GT_NR_PPOLL __NR_ppoll
#define GT_NR_READ __NR_read
#define GT_NR_LSEEK __NR_lseek
#define GT_NR_GETPPID __NR_getppid

static inline int gt_is_traced(long nr)
{
	return nr == GT_NR_IOCTL || nr == GT_NR_OPENAT || nr == GT_NR_CLOSE || nr == GT_NR_DUP || nr == GT_NR_DUP3 || nr == GT_NR_MMAP || nr == GT_NR_MUNMAP ||
	       nr == GT_NR_MREMAP || nr == GT_NR_PPOLL || nr == GT_NR_READ || nr == GT_NR_LSEEK || nr == GT_NR_GETPPID;
}

static const char *gt_nr_name(long nr)
{
	if (nr == GT_NR_IOCTL) return "ioctl";
	if (nr == GT_NR_OPENAT) return "openat";
	if (nr == GT_NR_CLOSE) return "close";
	if (nr == GT_NR_DUP) return "dup";
	if (nr == GT_NR_DUP3) return "dup3";
	if (nr == GT_NR_MMAP) return "mmap";
	if (nr == GT_NR_MUNMAP) return "munmap";
	if (nr == GT_NR_MREMAP) return "mremap";
	if (nr == GT_NR_PPOLL) return "ppoll";
	if (nr == GT_NR_READ) return "read";
	if (nr == GT_NR_LSEEK) return "lseek";
	if (nr == GT_NR_GETPPID) return "getppid";
	return "other";
}

/* ------------------------------------------------------------------ */
/* 已知 kgsl cmd 表（6.6 头，tab66.txt；指针字段偏移 / 新 fd 偏移 / 关键字段）                            */
/* ------------------------------------------------------------------ */
struct gt_field {
	const char *name;
	uint16_t off;
	uint8_t sz; /* 4 或 8 */
};
struct gt_known {
	uint32_t cmd;
	const char *name;
	uint8_t nptr;
	uint16_t ptr[3];
	int16_t fdout; /* 结构内「新 fd」的偏移，-1 = 无 */
	uint8_t fdcls; /* 新 fd 的类别 */
	uint8_t nf;
	struct gt_field f[GT_MAXF];
};

static const struct gt_known GT_KNOWN[] = {
	{ 0xc0180902u, "GETPROPERTY", 1, { 8 }, -1, 0, 0, { { 0 } } },
	{ 0x400c0907u, "WAITTIMESTAMP_CTXTID", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0080913u, "DRAWCTXT_CREATE", 0, { 0 }, -1, 0, 1, { { "flags", 0, 4 } } },
	{ 0x40040914u, "DRAWCTXT_DESTROY", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0300915u, "MAP_USER_MEM", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc00c0916u, "READTIMESTAMP_CTXTID", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x40180917u, "CMDSTREAM_FREEMEMONTIMESTAMP_CTXTID", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x40180932u, "SETPROPERTY", 1, { 8 }, -1, 0, 0, { { 0 } } },
	{ 0xc0200933u, "TIMESTAMP_EVENT", 1, { 16 }, -1, 0, 0, { { 0 } } },
	{ 0xc0300934u, "GPUMEM_ALLOC_ID", 0, { 0 }, -1, 0, 2, { { "flags", 4, 4 }, { "size", 8, 8 } } },
	{ 0xc0080935u, "GPUMEM_FREE_ID", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0480936u, "GPUMEM_GET_INFO", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x40200937u, "GPUMEM_SYNC_CACHE", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0140938u, "PERFCOUNTER_GET", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x40100939u, "PERFCOUNTER_PUT", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc020093au, "PERFCOUNTER_QUERY", 1, { 8 }, -1, 0, 0, { { 0 } } },
	{ 0xc018093bu, "PERFCOUNTER_READ", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc018093cu, "GPUMEM_SYNC_CACHE_BULK", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc038093du, "SUBMIT_COMMANDS", 2, { 8, 24 }, -1, 0, 0, { { 0 } } },
	{ 0xc0100940u, "SYNCSOURCE_CREATE", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0100941u, "SYNCSOURCE_DESTROY", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0180942u, "SYNCSOURCE_CREATE_FENCE", 0, { 0 }, 4, GC_SYNC, 0, { { 0 } } },
	{ 0xc0180943u, "SYNCSOURCE_SIGNAL_FENCE", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0300945u, "GPUOBJ_ALLOC", 1, { 40 }, -1, 0, 2, { { "flags", 8, 8 }, { "size", 0, 8 } } },
	{ 0x40200946u, "GPUOBJ_FREE", 1, { 8 }, -1, 0, 0, { { 0 } } },
	{ 0xc0300947u, "GPUOBJ_INFO", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0200948u, "GPUOBJ_IMPORT", 1, { 0 }, -1, 0, 2, { { "type", 24, 4 }, { "flags", 16, 8 } } },
	{ 0x40100949u, "GPUOBJ_SYNC", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc040094au, "GPU_COMMAND", 3, { 8, 24, 40 }, -1, 0, 4, { { "flags", 0, 4 }, { "numcmds", 20, 4 }, { "numobjs", 36, 4 }, { "numsyncs", 52, 4 } } },
	{ 0xc018094bu, "PREEMPTIONCOUNTER_QUERY", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x4020094cu, "GPUOBJ_SET_INFO", 1, { 8 }, -1, 0, 0, { { 0 } } },
	{ 0xc0200956u, "GPUMEM_BIND_RANGES", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc0300957u, "GPU_AUX_COMMAND", 2, { 8, 24 }, -1, 0, 2, { { "flags", 0, 8 }, { "numcmds", 20, 4 } } },
	{ 0xc0100958u, "TIMELINE_CREATE", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x40280959u, "TIMELINE_WAIT", 1, { 16 }, -1, 0, 0, { { 0 } } },
	{ 0xc010095au, "TIMELINE_QUERY", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0x4010095bu, "TIMELINE_SIGNAL", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc010095cu, "TIMELINE_FENCE_GET", 0, { 0 }, 12, GC_SYNC, 0, { { 0 } } },
	{ 0x4004095du, "TIMELINE_DESTROY", 0, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc018095eu, "GET_FAULT_REPORT", 1, { 0 }, -1, 0, 0, { { 0 } } },
	{ 0xc030095fu, "RECURRING_COMMAND", 2, { 8, 24 }, -1, 0, 0, { { 0 } } },
	{ 0xc0200960u, "READ_CALIBRATED_TIMESTAMPS", 3, { 0, 8, 16 }, -1, 0, 0, { { 0 } } },
	/* 非 kgsl（按类别区分名字，见 gt_cmd_name；这里只给 fdout / 指针信息） */
	{ 0xc0184800u, "DMA_HEAP_ALLOC", 0, { 0 }, 8, GC_DMABUF, 0, { { 0 } } },
};
#define GT_NKNOWN (sizeof(GT_KNOWN) / sizeof(GT_KNOWN[0]))
#define GT_CMD_GPU_COMMAND 0xc040094au
#define GT_CMD_GPUOBJ_IMPORT 0xc0200948u
#define GT_CMD_MAP_USER_MEM 0xc0300915u
#define GT_CMD_DMA_HEAP_ALLOC 0xc0184800u

static const struct gt_known *gt_known_find(uint32_t cmd)
{
	size_t i;
	for (i = 0; i < GT_NKNOWN; i++)
		if (GT_KNOWN[i].cmd == cmd)
			return &GT_KNOWN[i];
	return NULL;
}

static inline unsigned gt_ioc_type(uint32_t cmd) { return (cmd >> 8) & 0xff; }
static inline unsigned gt_ioc_nr(uint32_t cmd) { return cmd & 0xff; }
static inline unsigned gt_ioc_size(uint32_t cmd) { return (cmd >> 16) & 0x3fff; }
static inline unsigned gt_ioc_dir(uint32_t cmd) { return cmd >> 30; } /* 1 = write(用户->内核) 2 = read(内核->用户) 3 = rw */

/* ioctl 名字：kgsl 查表；其余按 type / 类别给常见名字；都不认识给 UNK_<type>_<nr> */
static void gt_cmd_name(int cls, uint32_t cmd, char *out, size_t cap)
{
	const struct gt_known *k = gt_known_find(cmd);
	unsigned ty = gt_ioc_type(cmd), nr = gt_ioc_nr(cmd);
	const char *n = NULL;
	if (k && (ty == 0x09 || ty == 'H'))
		n = k->name;
	else if (ty == 'b') {
		if (cls == GC_BINDER)
			n = nr == 1 ? "BINDER_WRITE_READ" : nr == 3 ? "BINDER_SET_IDLE_TIMEOUT" : nr == 5 ? "BINDER_SET_MAX_THREADS" : nr == 6 ? "BINDER_SET_IDLE_PRIORITY" :
			    nr == 7 ? "BINDER_SET_CONTEXT_MGR" : nr == 8 ? "BINDER_THREAD_EXIT" : nr == 9 ? "BINDER_VERSION" : NULL;
		else
			n = nr == 0 ? "DMA_BUF_SYNC" : nr == 1 ? "DMA_BUF_SET_NAME" : nr == 2 ? "DMA_BUF_EXPORT_SYNC_FILE" : nr == 3 ? "DMA_BUF_IMPORT_SYNC_FILE" : NULL;
	} else if (ty == '>')
		n = nr == 3 ? "SYNC_IOC_MERGE" : nr == 4 ? "SYNC_IOC_FILE_INFO" : NULL;
	else if (ty == 'H')
		n = nr == 0 ? "DMA_HEAP_ALLOC" : NULL;
	if (n)
		snprintf(out, cap, "%s", n);
	else
		snprintf(out, cap, "UNK_%02X_%02X", ty, nr);
}

/* ------------------------------------------------------------------ */
/* 状态（全部静态，零初始化）                                                                     */
/* ------------------------------------------------------------------ */
struct gt_slot {
	uint64_t key; /* 0 = 空；(1<<63)|nr<<40|cls<<32|cmd */
	uint32_t nr, cls, cmd;
	uint32_t n, err;
	uint32_t err_no[4], err_cnt[4];
	uint64_t sum_ns, max_ns;
	uint32_t hist[GT_HB];
	uint32_t blk_n;
	uint32_t fdout1;        /* 新 fd 偏移 + 1（0 = 没见过） */
	uint32_t nsamp;         /* 已存的结构头数（<= 4） */
	uint8_t samp[4][64];
	uint8_t samp_len[4];
	uint64_t ptr_bits;      /* 未知 cmd：结构前 64 字节里像用户指针的 8 字节字的位置（bit i = 偏移 8*i） */
	int64_t fmin[GT_MAXF], fmax[GT_MAXF];
	uint32_t fseen[GT_MAXF], fnv[GT_MAXF];
	uint64_t fval[GT_MAXF][4];
};

struct gt_ev {
	uint64_t t_ns;
	uint32_t tid;
	uint16_t nr;
	uint8_t cls, phase;
	uint32_t cmd;
	int32_t ret;
	uint32_t svc_ns;
	uint32_t pad;
};

struct gt_open {
	volatile uint32_t ready;
	uint32_t n, err;
	uint8_t cls;
	char path[96];
};

struct gt_mm {
	uint32_t n, err, fixed, hint, in_svm, nprot;
	uint64_t len_min, len_max;
	uint32_t prot[4];
};

struct gt_phst {
	uint32_t n;
	uint32_t kgsl[GT_ITERS], ioctls[GT_ITERS], mmaps[GT_ITERS], ms10[GT_ITERS];
};

struct gt_state {
	volatile int installed, calib;
	volatile uint32_t phase;
	uint64_t t_base;
	struct gt_slot slot[GT_SLOTS];
	uint32_t slot_overflow;
	struct gt_ev ring[GT_RING];
	uint32_t ring_n, ev_dropped;
	uint8_t fdcls[GT_MAXFD];
	struct gt_open open[GT_NOPEN];
	uint32_t open_n, open_overflow;
	struct gt_mm mm[3]; /* 0 kgsl 1 dmabuf 2 other */
	uint32_t ctr_total, ctr_kgsl, ctr_ioctl, ctr_mmap;
	uint32_t cls_ioctl[GC_N];
	uint32_t ph_gpucmd[GT_NPH], ph_gpucmd_try[GT_NPH];
	uint32_t tids[GT_NTID], ntid;
	uint32_t app_nr[GT_NAPP], app_n[GT_NAPP], app_total;
	uint32_t blk_n, blk_max_ms10, blk_etimedout, blk_eintr, blk_eagain;
	uint32_t tbi_total, tbi_tagged, tbi_top[256];
	uint32_t kgsl_hist[GT_HB];     /* 所有 kgsl 调用 svc_ns 的合并直方图 */
	uint32_t useaddr, map_user_mem, heap_direct, ion_open, stack_munmap, via_prctl;
	uint32_t calib_ns[GT_CALIB_MAX];
	uint32_t calib_n;
	struct gt_phst ph[GT_NPH];
	uint32_t pid;
};
static struct gt_state g_gt;

/* 自检用：路径里含这个子串的 open 也算 kgsl（host 上没有 /dev/kgsl-3d0） */
#ifdef GT_SELFTEST
#define GT_FAKE_KGSL_TAG "gt-fake-kgsl"
#endif

/* ------------------------------------------------------------------ */
/* 小工具                                                                 */
/* ------------------------------------------------------------------ */
#define GT_ATOMIC_ADD(p, v) __atomic_fetch_add((p), (v), __ATOMIC_RELAXED)

static inline uint64_t gt_now_ns(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* 线程私有状态（重入深度）：不用 __thread。
 * 本库是 System.loadLibrary 进来的 .so，默认 TLS 模型是 global-dynamic：每个新线程第一次访问走 __tls_get_addr 慢路径，
 * 可能分配动态 TLS、拿 module 读写锁——在 SIGSYS 处理函数里这条路径本身可能发被陷入的系统调用（munmap/mremap/read），
 * SIGSYS 被阻塞时内核会把它重置成 SIG_DFL 并杀进程。所以改成无锁表：以线程指针（aarch64 tpidr_el0 / x86_64 fs:0，
 * 每个活线程唯一，读它不进内核）做键，CAS 占槽，处理函数里只有原子读写。槽只增不减（线程指针复用时同槽复用，
 * 退出时 depth 必为 0）；满了就返回 NULL，处理函数此时放弃重入保护但照常转发（计 tslot_overflow）。 */
#define GT_TSLOTS 1024
struct gt_tslot {
	uintptr_t key;
	int depth;
};
static struct gt_tslot gt_tslots[GT_TSLOTS];
static uint32_t gt_tslot_overflow;

static inline uintptr_t gt_thread_key(void)
{
	uintptr_t r;
#if defined(__aarch64__)
	__asm__ volatile("mrs %0, tpidr_el0" : "=r"(r));
#elif defined(__x86_64__)
	__asm__ volatile("movq %%fs:0, %0" : "=r"(r));
#else
	r = (uintptr_t)__builtin_thread_pointer();
#endif
	return r;
}

static struct gt_tslot *gt_tslot_get(void)
{
	uintptr_t key = gt_thread_key(), k;
	uint32_t h = (uint32_t)((key >> 4) ^ (key >> 13) ^ (key >> 25)), i;
	for (i = 0; i < GT_TSLOTS; i++) {
		struct gt_tslot *t = &gt_tslots[(h + i) & (GT_TSLOTS - 1)];
		k = __atomic_load_n(&t->key, __ATOMIC_RELAXED);
		if (k == key)
			return t;
		if (k == 0) {
			uintptr_t exp = 0;
			if (__atomic_compare_exchange_n(&t->key, &exp, key, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED) || exp == key)
				return t;
		}
	}
	return NULL;
}

/* 每次现取 tid（原始 gettid，不缓存：线程指针复用后缓存会串号；一次 svc 约 0.1 us，相对 SIGSYS 往返可忽略） */
static inline uint32_t gt_tid(void)
{
	return (uint32_t)gt_svc_stub(__NR_gettid, 0, 0, 0, 0, 0, 0);
}

static inline uint32_t gt_hidx(uint64_t v)
{
	uint32_t msb, sub, idx;
	if (v < 4)
		return (uint32_t)v;
	msb = 63u - (uint32_t)__builtin_clzll(v);
	sub = (uint32_t)(v >> (msb - 2)) & 3u;
	idx = (msb - 1) * 4 + sub;
	return idx >= GT_HB ? GT_HB - 1 : idx;
}
static inline uint64_t gt_hlo(uint32_t idx)
{
	uint32_t msb;
	if (idx < 4)
		return idx;
	msb = idx / 4 + 1;
	return (uint64_t)(4 + idx % 4) << (msb - 2);
}
static inline uint64_t gt_hrep(uint32_t idx) /* 桶中点：相对误差 <= 12.5% */
{
	uint32_t msb;
	if (idx < 4)
		return idx;
	msb = idx / 4 + 1;
	return gt_hlo(idx) + ((uint64_t)1 << (msb - 2)) / 2;
}

/* 直方图的 pct 百分位（ns）；空返回 0 */
static uint64_t gt_hpct(const uint32_t *h, int pct)
{
	uint64_t tot = 0, cum = 0, want;
	uint32_t i;
	for (i = 0; i < GT_HB; i++)
		tot += h[i];
	if (!tot)
		return 0;
	want = (tot * (uint64_t)pct + 99) / 100;
	if (want < 1)
		want = 1;
	for (i = 0; i < GT_HB; i++) {
		cum += h[i];
		if (cum >= want)
			return gt_hrep(i);
	}
	return gt_hrep(GT_HB - 1);
}

static void gt_max64(uint64_t *p, uint64_t v)
{
	uint64_t cur = __atomic_load_n(p, __ATOMIC_RELAXED);
	while (v > cur && !__atomic_compare_exchange_n(p, &cur, v, 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED))
		;
}
static void gt_min64s(int64_t *p, int64_t v)
{
	int64_t cur = __atomic_load_n(p, __ATOMIC_RELAXED);
	while (v < cur && !__atomic_compare_exchange_n(p, &cur, v, 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED))
		;
}
static void gt_max64s(int64_t *p, int64_t v)
{
	int64_t cur = __atomic_load_n(p, __ATOMIC_RELAXED);
	while (v > cur && !__atomic_compare_exchange_n(p, &cur, v, 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED))
		;
}

/* ------------------------------------------------------------------ */
/* fd 类别表                                                               */
/* ------------------------------------------------------------------ */
static int gt_classify_path(const char *p)
{
	if (!strncmp(p, "/dev/kgsl", 9))
		return GC_KGSL;
#ifdef GT_FAKE_KGSL_TAG
	if (strstr(p, GT_FAKE_KGSL_TAG))
		return GC_KGSL;
#endif
	if (!strncmp(p, "/dev/dma_heap/", 14))
		return GC_DMAHEAP;
	if (!strncmp(p, "/dev/ion", 8))
		return GC_ION;
	if (!strncmp(p, "/dev/binder", 11) || !strncmp(p, "/dev/hwbinder", 13) || !strncmp(p, "/dev/vndbinder", 14))
		return GC_BINDER;
	if (!strncmp(p, "anon_inode:dmabuf", 17) || !strncmp(p, "/dmabuf:", 8))
		return GC_DMABUF;
	if (!strncmp(p, "anon_inode:sync_file", 20) || !strncmp(p, "anon_inode:[sync_file]", 22) || !strncmp(p, "anon_inode:sync", 15))
		return GC_SYNC;
	if (!strncmp(p, "/sys/", 5))
		return GC_SYS;
	if (!strncmp(p, "/proc/", 6))
		return GC_PROC;
	return GC_OTHER;
}

/* 懒查：readlinkat(/proc/self/fd/N)（不在陷入集合里，不递归）。fd 必须当前是开着的 */
static int gt_lookup_fd(int fd)
{
	char path[32], tgt[96];
	long n;
	int i = 0, cls;
	char dig[12];
	int nd = 0;
	unsigned v = (unsigned)fd;
	static const char pre[] = "/proc/self/fd/";
	for (; i < (int)sizeof(pre) - 1; i++)
		path[i] = pre[i];
	if (v == 0)
		dig[nd++] = '0';
	while (v && nd < 11) {
		dig[nd++] = (char)('0' + v % 10);
		v /= 10;
	}
	while (nd)
		path[i++] = dig[--nd];
	path[i] = 0;
	n = gt_svc_stub(__NR_readlinkat, AT_FDCWD, (long)path, (long)tgt, (long)sizeof(tgt) - 1, 0, 0);
	if (n <= 0)
		return GC_OTHER;
	tgt[n] = 0;
	cls = gt_classify_path(tgt);
	return cls;
}

static int gt_cls_of(int fd)
{
	int c;
	if (fd < 0)
		return GC_OTHER;
	if (fd >= GT_MAXFD)
		return gt_lookup_fd(fd);
	c = g_gt.fdcls[fd];
	if (c)
		return c;
	c = gt_lookup_fd(fd);
	g_gt.fdcls[fd] = (uint8_t)c;
	return c;
}
static void gt_set_cls(int fd, int cls)
{
	if (fd >= 0 && fd < GT_MAXFD)
		g_gt.fdcls[fd] = (uint8_t)cls;
}

/* ------------------------------------------------------------------ */
/* 聚合表                                                                 */
/* ------------------------------------------------------------------ */
static struct gt_slot *gt_slot_get(uint32_t nr, uint32_t cls, uint32_t cmd)
{
	uint64_t key = (1ULL << 63) | ((uint64_t)nr << 40) | ((uint64_t)cls << 32) | cmd;
	uint32_t h = (uint32_t)((key * 0x9E3779B97F4A7C15ULL) >> 40) % GT_SLOTS, i;
	for (i = 0; i < GT_SLOTS; i++) {
		struct gt_slot *s = &g_gt.slot[(h + i) % GT_SLOTS];
		uint64_t k = __atomic_load_n(&s->key, __ATOMIC_ACQUIRE);
		if (k == key)
			return s;
		if (k == 0) {
			uint64_t exp = 0;
			/* 不在 CAS 之前写元数据：两个线程用不同 key 抢同一空槽时，输家的元数据会留在赢家的槽里。
			 * 元数据只由赢家在 CAS 成功后写；读者（gt_format 开头的 gt_slot_fix_meta）再按 key 重新解码一遍，不信这几个字段。 */
			if (__atomic_compare_exchange_n(&s->key, &exp, key, 0, __ATOMIC_RELEASE, __ATOMIC_ACQUIRE)) {
				s->nr = nr;
				s->cls = cls;
				s->cmd = cmd;
				return s;
			}
			if (exp == key)
				return s;
		}
	}
	GT_ATOMIC_ADD(&g_gt.slot_overflow, 1);
	return NULL;
}

/* 汇总前把每个槽的 nr / cls / cmd 从 key 重新解码（key = 1<<63 | nr<<40 | cls<<32 | cmd），不依赖 CAS 竞争下写下的元数据 */
static void gt_slot_fix_meta(void)
{
	uint32_t i;
	for (i = 0; i < GT_SLOTS; i++) {
		struct gt_slot *s = &g_gt.slot[i];
		uint64_t k = s->key;
		if (!k)
			continue;
		s->nr = (uint32_t)((k >> 40) & 0x7fffffULL);
		s->cls = (uint32_t)((k >> 32) & 0xffULL);
		s->cmd = (uint32_t)(k & 0xffffffffULL);
	}
}

static void gt_slot_err(struct gt_slot *s, int e)
{
	int i;
	GT_ATOMIC_ADD(&s->err, 1);
	for (i = 0; i < 4; i++) {
		uint32_t cur = __atomic_load_n(&s->err_no[i], __ATOMIC_RELAXED);
		if (cur == (uint32_t)e) {
			GT_ATOMIC_ADD(&s->err_cnt[i], 1);
			return;
		}
		if (cur == 0) {
			uint32_t exp = 0;
			if (__atomic_compare_exchange_n(&s->err_no[i], &exp, (uint32_t)e, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED) || exp == (uint32_t)e) {
				GT_ATOMIC_ADD(&s->err_cnt[i], 1);
				return;
			}
		}
	}
}

/* 线程槽位（0..GT_NTID-1，第一次见到时占；满了 -1）。G0C 的每帧线程位图用它 */
static int gt_tid_slot(uint32_t tid)
{
	uint32_t i;
	for (i = 0; i < GT_NTID; i++) {
		uint32_t cur = __atomic_load_n(&g_gt.tids[i], __ATOMIC_RELAXED);
		if (cur == tid)
			return (int)i;
		if (cur == 0) {
			uint32_t exp = 0;
			if (__atomic_compare_exchange_n(&g_gt.tids[i], &exp, tid, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) {
				GT_ATOMIC_ADD(&g_gt.ntid, 1);
				return (int)i;
			}
			if (exp == tid)
				return (int)i;
		}
	}
	return -1;
}

static void gt_note_app(long nr)
{
	uint32_t i;
	GT_ATOMIC_ADD(&g_gt.app_total, 1);
	for (i = 0; i < GT_NAPP; i++) {
		uint32_t cur = __atomic_load_n(&g_gt.app_nr[i], __ATOMIC_RELAXED);
		if (cur == (uint32_t)nr + 1) {
			GT_ATOMIC_ADD(&g_gt.app_n[i], 1);
			return;
		}
		if (cur == 0) {
			uint32_t exp = 0;
			if (__atomic_compare_exchange_n(&g_gt.app_nr[i], &exp, (uint32_t)nr + 1, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED) || exp == (uint32_t)nr + 1) {
				GT_ATOMIC_ADD(&g_gt.app_n[i], 1);
				return;
			}
		}
	}
}

static int gt_path_wanted(const char *p)
{
	size_t n;
	if (strncmp(p, "/dev/", 5) && strncmp(p, "/sys/", 5) && strncmp(p, "/proc/", 6) && strncmp(p, "/vendor/", 8))
		return 0;
	n = strlen(p);
	if (!strncmp(p, "/vendor/", 8) && n > 3 && !strcmp(p + n - 3, ".so"))
		return 0;
	return 1;
}

static void gt_note_open(const char *path, int cls, int err)
{
	uint32_t i, n;
	for (i = 0; i < GT_NOPEN; i++) {
		struct gt_open *o = &g_gt.open[i];
		if (__atomic_load_n(&o->ready, __ATOMIC_ACQUIRE) && !strcmp(o->path, path)) {
			GT_ATOMIC_ADD(&o->n, 1);
			if (err)
				GT_ATOMIC_ADD(&o->err, 1);
			return;
		}
	}
	n = GT_ATOMIC_ADD(&g_gt.open_n, 1);
	if (n >= GT_NOPEN) {
		GT_ATOMIC_ADD(&g_gt.open_overflow, 1);
		return;
	}
	{
		struct gt_open *o = &g_gt.open[n];
		size_t k;
		for (k = 0; k < sizeof(o->path) - 1 && path[k]; k++)
			o->path[k] = path[k];
		o->path[k] = 0;
		o->cls = (uint8_t)cls;
		o->n = 1;
		o->err = err ? 1 : 0;
		__atomic_store_n(&o->ready, 1, __ATOMIC_RELEASE);
	}
}

static int gt_looks_ptr(uint64_t v)
{
	uint64_t lo = v & 0x00ffffffffffffffULL; /* TBI：忽略最高字节的标签 */
	return lo >= 0x10000ULL && lo < 0x0001000000000000ULL;
}

static void gt_note_ptr(uint64_t v)
{
	if (!gt_looks_ptr(v))
		return;
	GT_ATOMIC_ADD(&g_gt.tbi_total, 1);
	if (v >> 56) {
		GT_ATOMIC_ADD(&g_gt.tbi_tagged, 1);
		GT_ATOMIC_ADD(&g_gt.tbi_top[v >> 56], 1);
	}
}

/* ------------------------------------------------------------------ */
/* 一次被陷入调用的记录（处理函数里调用；async-signal-safe）                                           */
/* ------------------------------------------------------------------ */
/* 「阻塞」统计只看 GPU 相关类别的 fd：ppoll / read 等落在 binder、管道、socket 上的长等待与 GPU 无关 */
static inline int gt_cls_gpu(int cls)
{
	return cls == GC_KGSL || cls == GC_DMABUF || cls == GC_SYNC || cls == GC_DMAHEAP || cls == GC_ION;
}

/* ------------------------------------------------------------------ */
/* G0C：每帧矩阵 / BO 跟踪 / 上下文·同步计数（只在 gt_gc_enable() 之后才累加；G0B 路径完全不碰）              */
/* ------------------------------------------------------------------ */
#define GT_FR_API 136   /* 每个 API 的帧槽：sync 0..63、pipe 64..127、setup 128 */
#define GT_FRAMES_MAX (2 * GT_FR_API)
#define GT_FR_NSYNC 64
#define GT_KNR 128      /* kgsl nr 0x00..0x7f */
#define GT_BO_TAB 8192
#define GT_BO_SIZES 4096
#define GT_NFLAGS 8
#define GT_NCTXF 4
#define GT_MEMCAP_MB 192
#define GT_NAPI 2       /* 0 = GL，1 = Vulkan */

/* 6.6 kgsl 命令号（全部来自 GT_KNOWN / scratchpad/gpu/uapi66/kgsl66.h；结构偏移见 gt_gc_kgsl） */
#define GT_CMD_GPUOBJ_ALLOC 0xc0300945u
#define GT_CMD_GPUOBJ_FREE 0x40200946u
#define GT_CMD_GPUOBJ_INFO 0xc0300947u
#define GT_CMD_GPUMEM_ALLOC_ID 0xc0300934u
#define GT_CMD_GPUMEM_FREE_ID 0xc0080935u
#define GT_CMD_DRAWCTXT_CREATE 0xc0080913u
#define GT_CMD_DRAWCTXT_DESTROY 0x40040914u
#define GT_CMD_SYNCSOURCE_CREATE 0xc0100940u
#define GT_CMD_TIMELINE_CREATE 0xc0100958u
#define GT_CMD_TIMELINE_WAIT 0x40280959u
#define GT_CMD_TIMESTAMP_EVENT 0xc0200933u
#define GT_CMD_WAITTIMESTAMP 0x400c0907u
#define GT_CMD_PERF_GET 0xc0140938u
#define GT_CMD_PERF_PUT 0x40100939u

/* 本地镜像结构：偏移 / 大小固定到 6.6 头（_Static_assert 保证没写错） */
struct gt_k_gpuobj_alloc {
	uint64_t size, flags, va_len, mmapsize;
	uint32_t id, metadata_len;
	uint64_t metadata;
};
struct gt_k_gpuobj_info {
	uint64_t gpuaddr, flags, size, va_len, va_addr;
	uint32_t id, pad;
};
struct gt_k_gpuobj_import {
	uint64_t priv, priv_len, flags;
	uint32_t type, id;
};
struct gt_k_gpuobj_free {
	uint64_t flags, priv;
	uint32_t id, type, len, pad;
};
struct gt_k_gpumem_alloc_id {
	uint32_t id, flags;
	uint64_t size, mmapsize, gpuaddr, pad[2];
};
struct gt_k_gpu_command {
	uint64_t flags, cmdlist;
	uint32_t cmdsize, numcmds;
	uint64_t objlist;
	uint32_t objsize, numobjs;
	uint64_t synclist;
	uint32_t syncsize, numsyncs, context_id, timestamp;
};
_Static_assert(sizeof(struct gt_k_gpuobj_alloc) == 48 && offsetof(struct gt_k_gpuobj_alloc, id) == 32, "kgsl_gpuobj_alloc");
_Static_assert(offsetof(struct gt_k_gpuobj_info, size) == 16 && offsetof(struct gt_k_gpuobj_info, id) == 40, "kgsl_gpuobj_info");
_Static_assert(offsetof(struct gt_k_gpuobj_import, type) == 24 && offsetof(struct gt_k_gpuobj_import, id) == 28, "kgsl_gpuobj_import");
_Static_assert(offsetof(struct gt_k_gpuobj_free, id) == 16, "kgsl_gpuobj_free");
_Static_assert(sizeof(struct gt_k_gpumem_alloc_id) == 48 && offsetof(struct gt_k_gpumem_alloc_id, size) == 8, "kgsl_gpumem_alloc_id");
_Static_assert(sizeof(struct gt_k_gpu_command) == 64 && offsetof(struct gt_k_gpu_command, numcmds) == 20 && offsetof(struct gt_k_gpu_command, numobjs) == 36 &&
		       offsetof(struct gt_k_gpu_command, numsyncs) == 52,
	       "kgsl_gpu_command");

struct gt_frame {
	uint16_t nr[GT_KNR];            /* 每个 kgsl nr 的次数 */
	uint32_t nk, nmm, nmu, nd, ns, nhp, nio, np, nb;
	uint32_t bo_alloc, bo_import, bo_free, bo_info;
	uint64_t bo_alloc_bytes;
	uint64_t tid_mask;              /* 本窗口里见过的线程槽位位图（槽位 = gt_tid_slot） */
	uint32_t ms10;                  /* 窗口墙钟，0.1 ms */
	uint64_t t0;
	uint8_t used, set, api;         /* set: 0 sync 1 pipe 2 setup */
};

struct gt_bo {
	uint32_t id;      /* 0 = 空 */
	uint32_t st;      /* bit0 活 bit1 已释放 bit2 导入；bit8.. = api+1 */
	uint64_t size;
};

struct gt_apist {
	uint32_t bo_alloc, bo_import, bo_free, bo_info, alloc_fail;
	int64_t live_n, live_bytes, live_max_n, live_max_bytes, live_end_n, live_end_bytes;
	int64_t imp_live, imp_live_max;
	uint64_t total_bytes, max_size;
	uint32_t bucket[5];             /* <=4K <=64K <=1M <=16M >16M */
	uint32_t nsz;
	uint32_t sz_kb[GT_BO_SIZES];
	uint64_t flag_v[GT_NFLAGS];
	volatile uint32_t flag_st[GT_NFLAGS]; /* 0 空 2 占用中 1 就绪 */
	uint32_t flag_n[GT_NFLAGS], flag_distinct;
	uint32_t ctx_create, ctx_destroy, ctx_live_max, ctx_nflags;
	int32_t ctx_live;
	uint32_t ctx_flags[GT_NCTXF];
	uint32_t syncsrc, tl_create, tl_wait, fence_out, ts_event, gpucmd, gpucmd_try;
	uint32_t numcmds_max, numobjs_max, numsyncs_max;
	uint32_t waitts;
	uint64_t waitts_max_ns;
	uint32_t perf_get, perf_put, perf_err;
};

struct gt_gc {
	volatile int on;
	volatile int api;     /* -1 = 不在任何 API 阶段 */
	volatile int fr_cur;  /* -1 = 窗口外 */
	volatile int mem_cap;
	uint32_t fr_overflow;
	uint32_t outside, outside_gpu;
	uint32_t bo_overflow, free_unknown;
	struct gt_frame fr[GT_FRAMES_MAX];
	struct gt_bo bo[GT_BO_TAB];
	struct gt_apist ap[GT_NAPI];
};
static struct gt_gc g_gc;

static void gt_gc_enable(void)
{
	g_gc.fr_cur = -1;
	g_gc.api = -1;
	__atomic_store_n(&g_gc.on, 1, __ATOMIC_RELEASE);
}

static int gt_fr_slot(int api, int set, int idx)
{
	if (api < 0 || api >= GT_NAPI)
		return -1;
	if (set == 2)
		return api * GT_FR_API + 128;
	if (set < 0 || set > 1 || idx < 0 || idx >= GT_FR_NSYNC)
		return -1;
	return api * GT_FR_API + set * GT_FR_NSYNC + idx;
}

/* 工作线程调用（不在处理函数里） */
static void gt_frame_end(void)
{
	int cur = __atomic_exchange_n(&g_gc.fr_cur, -1, __ATOMIC_ACQ_REL);
	if (cur >= 0 && cur < GT_FRAMES_MAX) {
		struct gt_frame *f = &g_gc.fr[cur];
		f->ms10 = (uint32_t)((gt_now_ns() - f->t0) / 100000ULL);
	}
}
static void gt_frame_begin(int api, int set, int idx)
{
	int slot;
	struct gt_frame *f;
	gt_frame_end();
	slot = gt_fr_slot(api, set, idx);
	if (slot < 0 || g_gc.fr[slot].used) {
		g_gc.fr_overflow++;
		return;
	}
	f = &g_gc.fr[slot];
	f->used = 1;
	f->set = (uint8_t)set;
	f->api = (uint8_t)api;
	f->t0 = gt_now_ns();
	__atomic_store_n(&g_gc.fr_cur, slot, __ATOMIC_RELEASE);
}
static void gt_gc_api_begin(int api)
{
	__atomic_store_n(&g_gc.api, api, __ATOMIC_RELEASE);
}
static void gt_gc_api_end(int api)
{
	gt_frame_end();
	if (api >= 0 && api < GT_NAPI) {
		g_gc.ap[api].live_end_n = __atomic_load_n(&g_gc.ap[api].live_n, __ATOMIC_RELAXED);
		g_gc.ap[api].live_end_bytes = __atomic_load_n(&g_gc.ap[api].live_bytes, __ATOMIC_RELAXED);
	}
	__atomic_store_n(&g_gc.api, -1, __ATOMIC_RELEASE);
}

static struct gt_bo *gt_bo_find(uint32_t id, int create)
{
	uint32_t h = (id * 2654435761u) >> 19, i;
	for (i = 0; i < GT_BO_TAB; i++) {
		struct gt_bo *e = &g_gc.bo[(h + i) & (GT_BO_TAB - 1)];
		uint32_t k = __atomic_load_n(&e->id, __ATOMIC_ACQUIRE);
		if (k == id)
			return e;
		if (k == 0) {
			uint32_t exp = 0;
			if (!create)
				return NULL;
			if (__atomic_compare_exchange_n(&e->id, &exp, id, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE) || exp == id)
				return e;
		}
	}
	GT_ATOMIC_ADD(&g_gc.bo_overflow, 1);
	return NULL;
}

static void gt_gc_max_s64(int64_t *p, int64_t v)
{
	gt_max64s(p, v);
}

static void gt_gc_flags_note(struct gt_apist *S, uint64_t v)
{
	uint32_t i;
	int pass;
	for (pass = 0; pass < 2; pass++) {
		for (i = 0; i < GT_NFLAGS; i++) {
			uint32_t st = __atomic_load_n(&S->flag_st[i], __ATOMIC_ACQUIRE);
			if (st == 1 && S->flag_v[i] == v) {
				GT_ATOMIC_ADD(&S->flag_n[i], 1);
				return;
			}
			if (st == 0) {
				uint32_t exp = 0;
				if (__atomic_compare_exchange_n(&S->flag_st[i], &exp, 2, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
					S->flag_v[i] = v;
					GT_ATOMIC_ADD(&S->flag_distinct, 1);
					GT_ATOMIC_ADD(&S->flag_n[i], 1);
					__atomic_store_n(&S->flag_st[i], 1, __ATOMIC_RELEASE);
					return;
				}
			}
		}
	}
	GT_ATOMIC_ADD(&S->flag_distinct, 0); /* 表满：flag_distinct 停在 GT_NFLAGS（格式化时写 >=8） */
}

static void gt_gc_bo_alloc(struct gt_apist *S, int api, struct gt_frame *f, uint32_t id, uint64_t size, uint64_t flags)
{
	struct gt_bo *e = id ? gt_bo_find(id, 1) : NULL;
	int64_t ln, lb;
	uint32_t bi, si;
	GT_ATOMIC_ADD(&S->bo_alloc, 1);
	GT_ATOMIC_ADD(&S->total_bytes, size);
	gt_max64(&S->max_size, size);
	bi = size <= 4096 ? 0 : size <= 65536 ? 1 : size <= (1u << 20) ? 2 : size <= (16u << 20) ? 3 : 4;
	GT_ATOMIC_ADD(&S->bucket[bi], 1);
	si = GT_ATOMIC_ADD(&S->nsz, 1);
	if (si < GT_BO_SIZES) {
		uint64_t kb = (size + 1023) / 1024;
		S->sz_kb[si] = kb > 0xffffffffULL ? 0xffffffffu : (uint32_t)kb;
	}
	gt_gc_flags_note(S, flags);
	if (f) {
		GT_ATOMIC_ADD(&f->bo_alloc, 1);
		GT_ATOMIC_ADD(&f->bo_alloc_bytes, size);
	}
	if (e) {
		uint32_t old = __atomic_exchange_n(&e->st, 1u | ((uint32_t)(api + 1) << 8), __ATOMIC_ACQ_REL);
		uint64_t osz = e->size;
		e->size = size;
		if (old & 1u) { /* 同 id 又 alloc 了一次（漏了 free）：先扣旧的 */
			struct gt_apist *O = &g_gc.ap[((old >> 8) & 0xff) ? (int)((old >> 8) & 0xff) - 1 : api];
			if (old & 4u) {
				__atomic_fetch_sub(&O->imp_live, 1, __ATOMIC_RELAXED);
			} else {
				__atomic_fetch_sub(&O->live_n, 1, __ATOMIC_RELAXED);
				__atomic_fetch_sub(&O->live_bytes, (int64_t)osz, __ATOMIC_RELAXED);
			}
		}
	}
	ln = __atomic_add_fetch(&S->live_n, 1, __ATOMIC_RELAXED);
	lb = __atomic_add_fetch(&S->live_bytes, (int64_t)size, __ATOMIC_RELAXED);
	gt_gc_max_s64(&S->live_max_n, ln);
	gt_gc_max_s64(&S->live_max_bytes, lb);
	if (lb > (int64_t)GT_MEMCAP_MB * 1024 * 1024)
		__atomic_store_n(&g_gc.mem_cap, 1, __ATOMIC_RELAXED);
}

static void gt_gc_bo_free(struct gt_apist *S, struct gt_frame *f, uint32_t id)
{
	struct gt_bo *e = id ? gt_bo_find(id, 0) : NULL;
	GT_ATOMIC_ADD(&S->bo_free, 1);
	if (f)
		GT_ATOMIC_ADD(&f->bo_free, 1);
	if (e) {
		uint32_t old = __atomic_load_n(&e->st, __ATOMIC_ACQUIRE);
		if ((old & 1u) && __atomic_compare_exchange_n(&e->st, &old, (old & ~1u) | 2u, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
			struct gt_apist *O = &g_gc.ap[((old >> 8) & 0xff) ? (int)((old >> 8) & 0xff) - 1 : 0];
			if (old & 4u) {
				__atomic_fetch_sub(&O->imp_live, 1, __ATOMIC_RELAXED);
			} else {
				__atomic_fetch_sub(&O->live_n, 1, __ATOMIC_RELAXED);
				__atomic_fetch_sub(&O->live_bytes, (int64_t)e->size, __ATOMIC_RELAXED);
			}
			return;
		}
	}
	GT_ATOMIC_ADD(&g_gc.free_unknown, 1);
}

/* kgsl ioctl 的细节：BO / 上下文 / 同步计数。读用户结构一律在内核接受之后（ret >= 0），坏指针只会 EFAULT 而不会崩 */
static void gt_gc_kgsl(struct gt_apist *S, struct gt_frame *f, int api, const long *a, long ret, uint32_t cmd, uint64_t svc)
{
	const uint8_t *arg = (const uint8_t *)a[2];
	unsigned sz = gt_ioc_size(cmd);
	int ok = ret >= 0 && arg && gt_ioc_dir(cmd);
	const struct gt_known *k;
	if (!S)
		return;
	switch (cmd) {
	case GT_CMD_GPUOBJ_ALLOC:
		if (ok && sz >= 40) {
			struct gt_k_gpuobj_alloc q;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			gt_gc_bo_alloc(S, api, f, q.id, q.size, q.flags);
		} else if (ret < 0) {
			GT_ATOMIC_ADD(&S->alloc_fail, 1);
		}
		break;
	case GT_CMD_GPUMEM_ALLOC_ID:
		if (ok && sz >= 16) {
			struct gt_k_gpumem_alloc_id q;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			gt_gc_bo_alloc(S, api, f, q.id, q.size, q.flags);
		} else if (ret < 0) {
			GT_ATOMIC_ADD(&S->alloc_fail, 1);
		}
		break;
	case GT_CMD_GPUOBJ_IMPORT:
		if (ok && sz >= 32) {
			struct gt_k_gpuobj_import q;
			struct gt_bo *e;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			GT_ATOMIC_ADD(&S->bo_import, 1);
			if (f)
				GT_ATOMIC_ADD(&f->bo_import, 1);
			e = q.id ? gt_bo_find(q.id, 1) : NULL;
			if (e) {
				e->size = 0;
				__atomic_store_n(&e->st, 1u | 4u | ((uint32_t)(api + 1) << 8), __ATOMIC_RELEASE);
			}
			gt_gc_max_s64(&S->imp_live_max, __atomic_add_fetch(&S->imp_live, 1, __ATOMIC_RELAXED));
		}
		break;
	case GT_CMD_GPUOBJ_INFO:
		if (ok && sz >= 44) {
			struct gt_k_gpuobj_info q;
			struct gt_bo *e;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			GT_ATOMIC_ADD(&S->bo_info, 1);
			if (f)
				GT_ATOMIC_ADD(&f->bo_info, 1);
			e = q.id ? gt_bo_find(q.id, 0) : NULL;
			if (e && e->size == 0)
				e->size = q.size;
		}
		break;
	case GT_CMD_GPUOBJ_FREE:
		if (ok && sz >= 20) {
			struct gt_k_gpuobj_free q;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			gt_gc_bo_free(S, f, q.id);
		}
		break;
	case GT_CMD_GPUMEM_FREE_ID:
		if (ok && sz >= 4) {
			uint32_t id;
			memcpy(&id, arg, 4);
			gt_gc_bo_free(S, f, id);
		}
		break;
	case GT_CMD_DRAWCTXT_CREATE:
		if (ok && sz >= 8) {
			uint32_t fl, i, nf;
			int32_t live;
			memcpy(&fl, arg, 4);
			GT_ATOMIC_ADD(&S->ctx_create, 1);
			live = __atomic_add_fetch(&S->ctx_live, 1, __ATOMIC_RELAXED);
			{
				uint32_t cur = __atomic_load_n(&S->ctx_live_max, __ATOMIC_RELAXED);
				while ((uint32_t)live > cur && !__atomic_compare_exchange_n(&S->ctx_live_max, &cur, (uint32_t)live, 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED))
					;
			}
			nf = __atomic_load_n(&S->ctx_nflags, __ATOMIC_RELAXED);
			for (i = 0; i < nf && i < GT_NCTXF; i++)
				if (S->ctx_flags[i] == fl)
					break;
			if (i == nf && nf < GT_NCTXF) {
				uint32_t idx = GT_ATOMIC_ADD(&S->ctx_nflags, 1);
				if (idx < GT_NCTXF)
					S->ctx_flags[idx] = fl;
			}
		}
		break;
	case GT_CMD_DRAWCTXT_DESTROY:
		if (ret >= 0) {
			GT_ATOMIC_ADD(&S->ctx_destroy, 1);
			__atomic_fetch_sub(&S->ctx_live, 1, __ATOMIC_RELAXED);
		}
		break;
	case GT_CMD_SYNCSOURCE_CREATE:
		GT_ATOMIC_ADD(&S->syncsrc, 1);
		break;
	case GT_CMD_TIMELINE_CREATE:
		GT_ATOMIC_ADD(&S->tl_create, 1);
		break;
	case GT_CMD_TIMELINE_WAIT:
		GT_ATOMIC_ADD(&S->tl_wait, 1);
		break;
	case GT_CMD_TIMESTAMP_EVENT:
		GT_ATOMIC_ADD(&S->ts_event, 1);
		break;
	case GT_CMD_WAITTIMESTAMP:
		GT_ATOMIC_ADD(&S->waitts, 1);
		gt_max64(&S->waitts_max_ns, svc);
		break;
	case GT_CMD_PERF_GET:
		GT_ATOMIC_ADD(&S->perf_get, 1);
		if (ret < 0)
			GT_ATOMIC_ADD(&S->perf_err, 1);
		break;
	case GT_CMD_PERF_PUT:
		GT_ATOMIC_ADD(&S->perf_put, 1);
		if (ret < 0)
			GT_ATOMIC_ADD(&S->perf_err, 1);
		break;
	case GT_CMD_GPU_COMMAND:
		GT_ATOMIC_ADD(&S->gpucmd_try, 1);
		if (ok && sz >= 56) {
			struct gt_k_gpu_command q;
			uint32_t cur;
			memset(&q, 0, sizeof(q));
			memcpy(&q, arg, sizeof(q) < sz ? sizeof(q) : sz);
			GT_ATOMIC_ADD(&S->gpucmd, 1);
#define GT_GC_MAX32(fld, v) \
	cur = __atomic_load_n(&S->fld, __ATOMIC_RELAXED); \
	while ((v) > cur && !__atomic_compare_exchange_n(&S->fld, &cur, (v), 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) \
		;
			GT_GC_MAX32(numcmds_max, q.numcmds)
			GT_GC_MAX32(numobjs_max, q.numobjs)
			GT_GC_MAX32(numsyncs_max, q.numsyncs)
#undef GT_GC_MAX32
		}
		break;
	default:
		break;
	}
	k = gt_known_find(cmd);
	if (k && ret >= 0 && k->fdout >= 0 && k->fdcls == GC_SYNC)
		GT_ATOMIC_ADD(&S->fence_out, 1);
}

/* 被陷入调用记录之后调用（处理函数里；只有原子操作和 memcpy） */
static void gt_gc_hook(long nr, long *a, long ret, int cls, uint64_t svc, int tslot)
{
	int cur, ap, counted = 0, kgsl_ev = 0;
	struct gt_frame *f;
	struct gt_apist *S;
	if (!__atomic_load_n(&g_gc.on, __ATOMIC_ACQUIRE))
		return;
	cur = __atomic_load_n(&g_gc.fr_cur, __ATOMIC_ACQUIRE);
	ap = __atomic_load_n(&g_gc.api, __ATOMIC_ACQUIRE);
	f = (cur >= 0 && cur < GT_FRAMES_MAX) ? &g_gc.fr[cur] : NULL;
	S = (ap >= 0 && ap < GT_NAPI) ? &g_gc.ap[ap] : NULL;
	if (f && tslot >= 0 && tslot < 64)
		__atomic_fetch_or(&f->tid_mask, 1ULL << tslot, __ATOMIC_RELAXED);
	if (nr == GT_NR_IOCTL) {
		uint32_t cmd = (uint32_t)a[1];
		if (cls == GC_KGSL) {
			counted = kgsl_ev = 1;
			if (f) {
				GT_ATOMIC_ADD(&f->nk, 1);
				if (gt_ioc_type(cmd) == 0x09 && gt_ioc_nr(cmd) < GT_KNR)
					__atomic_fetch_add(&f->nr[gt_ioc_nr(cmd)], 1, __ATOMIC_RELAXED);
			}
			gt_gc_kgsl(S, f, ap, a, ret, cmd, svc);
		} else if (cls == GC_DMABUF) {
			counted = 1;
			if (f)
				GT_ATOMIC_ADD(&f->nd, 1);
		} else if (cls == GC_SYNC) {
			counted = 1;
			if (f)
				GT_ATOMIC_ADD(&f->ns, 1);
		} else if (cls == GC_DMAHEAP) {
			counted = 1;
			if (f)
				GT_ATOMIC_ADD(&f->nhp, 1);
		} else if (cls == GC_ION) {
			counted = 1;
			if (f)
				GT_ATOMIC_ADD(&f->nio, 1);
		} else if (cls == GC_BINDER) {
			if (f)
				GT_ATOMIC_ADD(&f->nb, 1);
		}
	} else if (nr == GT_NR_MMAP && cls == GC_KGSL) {
		counted = kgsl_ev = 1;
		if (f)
			GT_ATOMIC_ADD(&f->nmm, 1);
	} else if (nr == GT_NR_MUNMAP) { /* 只陷入起址在 kgsl SVM 窗口内的 munmap */
		counted = kgsl_ev = 1;
		if (f)
			GT_ATOMIC_ADD(&f->nmu, 1);
	} else if (nr == GT_NR_PPOLL && gt_cls_gpu(cls)) {
		if (f)
			GT_ATOMIC_ADD(&f->np, 1);
	}
	if (counted && !f) {
		GT_ATOMIC_ADD(&g_gc.outside, 1);
		if (kgsl_ev)
			GT_ATOMIC_ADD(&g_gc.outside_gpu, 1);
	}
}

static void gt_record_ioctl(long *a, long ret, int cls, uint64_t svc)
{
	uint32_t cmd = (uint32_t)a[1];
	unsigned ty = gt_ioc_type(cmd), dir = gt_ioc_dir(cmd), sz = gt_ioc_size(cmd);
	const struct gt_known *k = gt_known_find(cmd);
	struct gt_slot *s = gt_slot_get((uint32_t)GT_NR_IOCTL, (uint32_t)cls, cmd);
	int fdcap = ret >= 0 && dir && sz && a[2] && (ty == 0x09 || ty == 'H') && (cls == GC_KGSL || cls == GC_DMAHEAP);
	const uint8_t *arg = (const uint8_t *)a[2];
	uint32_t i;
	GT_ATOMIC_ADD(&g_gt.cls_ioctl[cls], 1);
	GT_ATOMIC_ADD(&g_gt.ctr_ioctl, 1);
	if (cls == GC_KGSL) {
		GT_ATOMIC_ADD(&g_gt.ctr_kgsl, 1);
		GT_ATOMIC_ADD(&g_gt.kgsl_hist[gt_hidx(svc)], 1);
		if (cmd == GT_CMD_GPU_COMMAND) {
			/* 门槛要的是「提交成功过」：只有 ret >= 0 的才进 ph_gpucmd，所有尝试另记 ph_gpucmd_try */
			GT_ATOMIC_ADD(&g_gt.ph_gpucmd_try[g_gt.phase < GT_NPH ? g_gt.phase : 0], 1);
			if (ret >= 0)
				GT_ATOMIC_ADD(&g_gt.ph_gpucmd[g_gt.phase < GT_NPH ? g_gt.phase : 0], 1);
		}
		if (cmd == GT_CMD_MAP_USER_MEM)
			GT_ATOMIC_ADD(&g_gt.map_user_mem, 1);
	}
	if (cls == GC_DMAHEAP || cls == GC_ION)
		GT_ATOMIC_ADD(&g_gt.heap_direct, 1);
	if (!s)
		return;
	GT_ATOMIC_ADD(&s->n, 1);
	GT_ATOMIC_ADD(&s->sum_ns, svc);
	gt_max64(&s->max_ns, svc);
	GT_ATOMIC_ADD(&s->hist[gt_hidx(svc)], 1);
	if (svc >= GT_BLOCK_NS && gt_cls_gpu(cls))
		GT_ATOMIC_ADD(&s->blk_n, 1);
	if (ret < 0)
		gt_slot_err(s, (int)-ret);
	if (fdcap) {
		uint32_t ns = __atomic_load_n(&s->nsamp, __ATOMIC_RELAXED);
		unsigned cap = sz > 64 ? 64 : sz;
		/* 指针字段高字节（TBI 标签）：arg 指针本身 + 已知 cmd 的指针字段 */
		gt_note_ptr((uint64_t)a[2]);
		if (k) {
			for (i = 0; i < k->nptr; i++)
				if (k->ptr[i] + 8u <= sz) {
					uint64_t pv;
					memcpy(&pv, arg + k->ptr[i], 8);
					gt_note_ptr(pv);
				}
			for (i = 0; i < k->nf && i < GT_MAXF; i++) {
				const struct gt_field *f = &k->f[i];
				int64_t v;
				if (f->off + (unsigned)f->sz > sz)
					continue;
				if (f->sz == 8) {
					uint64_t u;
					memcpy(&u, arg + f->off, 8);
					v = (int64_t)u;
				} else {
					uint32_t u;
					memcpy(&u, arg + f->off, 4);
					v = (int64_t)u;
				}
				if (!__atomic_exchange_n(&s->fseen[i], 1, __ATOMIC_RELAXED)) {
					__atomic_store_n(&s->fmin[i], v, __ATOMIC_RELAXED);
					__atomic_store_n(&s->fmax[i], v, __ATOMIC_RELAXED);
				} else {
					gt_min64s(&s->fmin[i], v);
					gt_max64s(&s->fmax[i], v);
				}
				{
					uint32_t nv = __atomic_load_n(&s->fnv[i], __ATOMIC_RELAXED), j;
					int have = 0;
					for (j = 0; j < nv && j < 4; j++)
						if (s->fval[i][j] == (uint64_t)v)
							have = 1;
					if (!have && nv < 4) {
						uint32_t idx = GT_ATOMIC_ADD(&s->fnv[i], 1);
						if (idx < 4)
							s->fval[i][idx] = (uint64_t)v;
					}
				}
				if (cmd == GT_CMD_GPUOBJ_IMPORT && f->off == 24 && (uint64_t)v == 2)
					GT_ATOMIC_ADD(&g_gt.useaddr, 1); /* KGSL_USER_MEM_TYPE_ADDR */
			}
			if (k->fdout >= 0 && (unsigned)k->fdout + 4u <= sz) {
				int32_t nfd;
				memcpy(&nfd, arg + k->fdout, 4);
				if (nfd >= 0) {
					gt_set_cls(nfd, k->fdcls);
					__atomic_store_n(&s->fdout1, (uint32_t)k->fdout + 1, __ATOMIC_RELAXED);
				}
			}
		}
		if (ns < 4) {
			uint32_t idx = GT_ATOMIC_ADD(&s->nsamp, 1);
			if (idx < 4) {
				memcpy(s->samp[idx], arg, cap);
				s->samp_len[idx] = (uint8_t)cap;
				if (!k) {
					/* 未知 cmd：像指针的 8 字节字（位置）+ 「新 fd」探测（值是新开的匿名 fd） */
					for (i = 0; i + 8 <= cap; i += 8) {
						uint64_t w;
						memcpy(&w, arg + i, 8);
						if (gt_looks_ptr(w)) {
							s->ptr_bits |= 1ULL << (i / 8);
							gt_note_ptr(w);
						}
					}
					if (dir & 2) {
						for (i = 0; i + 4 <= cap; i += 4) {
							int32_t v;
							memcpy(&v, arg + i, 4);
							if (v >= 3 && v < GT_MAXFD && !g_gt.fdcls[v]) {
								long fl = gt_svc_stub(__NR_fcntl, v, F_GETFD, 0, 0, 0, 0);
								if (fl >= 0) {
									int c = gt_lookup_fd(v);
									if (c == GC_SYNC || c == GC_DMABUF) {
										gt_set_cls(v, c);
										__atomic_store_n(&s->fdout1, i + 1, __ATOMIC_RELAXED);
									}
								}
							}
						}
					}
				}
			}
		}
	}
}

static void gt_record_mmap(long *a, long ret, int cls)
{
	struct gt_mm *m = &g_gt.mm[cls == GC_KGSL ? 0 : (cls == GC_DMABUF ? 1 : 2)];
	uint64_t len = (uint64_t)a[1];
	uint32_t pr = (uint32_t)a[2] & 7u, i, np;
	GT_ATOMIC_ADD(&g_gt.ctr_mmap, 1);
	if (GT_ATOMIC_ADD(&m->n, 1) == 0) {
		m->len_min = len;
		m->len_max = len;
	} else {
		if (len < m->len_min)
			m->len_min = len;
		if (len > m->len_max)
			m->len_max = len;
	}
	if ((uint32_t)a[3] & (MAP_FIXED | MAP_FIXED_NOREPLACE))
		GT_ATOMIC_ADD(&m->fixed, 1);
	if (a[0])
		GT_ATOMIC_ADD(&m->hint, 1);
	if (ret < 0 && ret > -4096)
		GT_ATOMIC_ADD(&m->err, 1);
	else if ((uint64_t)ret >= 0x1000000000ULL && (uint64_t)ret < 0x4000000000ULL)
		GT_ATOMIC_ADD(&m->in_svm, 1);
	np = __atomic_load_n(&m->nprot, __ATOMIC_RELAXED);
	for (i = 0; i < np && i < 4; i++)
		if (m->prot[i] == pr + 1)
			return;
	if (np < 4) {
		uint32_t idx = GT_ATOMIC_ADD(&m->nprot, 1);
		if (idx < 4)
			m->prot[idx] = pr + 1;
	}
}

/* 返回前由处理函数调用；pre_cls = 调用前查到的 fd 类别（close / ioctl / mmap / read / lseek），openat 在这里按路径定 */
static void gt_record(long nr, long *a, long ret, int pre_cls, uint64_t svc, uint64_t t0)
{
	int cls = pre_cls;
	uint32_t cmd = 0;
	struct gt_ev *ev;
	uint32_t ri, tid = gt_tid();
	int tslot;
	GT_ATOMIC_ADD(&g_gt.ctr_total, 1);
	tslot = gt_tid_slot(tid);
	if (nr == GT_NR_OPENAT) {
		const char *p = (const char *)a[1];
		cls = GC_OTHER;
		if (ret != -EFAULT && p) {
			char path[100];
			size_t k;
			for (k = 0; k < sizeof(path) - 1 && p[k]; k++)
				path[k] = p[k];
			path[k] = 0;
			cls = gt_classify_path(path);
			if (cls == GC_DMAHEAP || cls == GC_ION) {
				GT_ATOMIC_ADD(&g_gt.heap_direct, 1);
				if (cls == GC_ION)
					GT_ATOMIC_ADD(&g_gt.ion_open, 1);
			}
			if (gt_path_wanted(path))
				gt_note_open(path, cls, ret < 0);
			if (ret >= 0)
				gt_set_cls((int)ret, cls);
		}
	} else if (nr == GT_NR_DUP || nr == GT_NR_DUP3) {
		if (ret >= 0)
			gt_set_cls((int)ret, cls);
	} else if (nr == GT_NR_CLOSE) {
		if (a[0] >= 0 && a[0] < GT_MAXFD)
			g_gt.fdcls[a[0]] = 0;
	} else if (nr == GT_NR_PPOLL) {
		cls = GC_OTHER;
		if (ret >= 0 && a[0] && a[1] > 0) {
			struct pollfd pf;
			memcpy(&pf, (const void *)a[0], sizeof(pf));
			cls = gt_cls_of(pf.fd);
		}
	}
	if (nr == GT_NR_IOCTL) {
		cmd = (uint32_t)a[1];
		gt_record_ioctl(a, ret, cls, svc);
	} else {
		struct gt_slot *s = gt_slot_get((uint32_t)nr, (uint32_t)cls, 0);
		if (s) {
			GT_ATOMIC_ADD(&s->n, 1);
			GT_ATOMIC_ADD(&s->sum_ns, svc);
			gt_max64(&s->max_ns, svc);
			GT_ATOMIC_ADD(&s->hist[gt_hidx(svc)], 1);
			if (svc >= GT_BLOCK_NS && gt_cls_gpu(cls))
				GT_ATOMIC_ADD(&s->blk_n, 1);
			if (ret < 0 && ret > -4096)
				gt_slot_err(s, (int)-ret);
		}
		if (nr == GT_NR_MMAP)
			gt_record_mmap(a, ret, cls);
	}
	if (svc >= GT_BLOCK_NS && gt_cls_gpu(cls)) {
		uint32_t ms10 = (uint32_t)(svc / 100000ULL);
		uint32_t cur;
		GT_ATOMIC_ADD(&g_gt.blk_n, 1);
		cur = __atomic_load_n(&g_gt.blk_max_ms10, __ATOMIC_RELAXED);
		while (ms10 > cur && !__atomic_compare_exchange_n(&g_gt.blk_max_ms10, &cur, ms10, 1, __ATOMIC_RELAXED, __ATOMIC_RELAXED))
			;
		if (ret == -ETIMEDOUT)
			GT_ATOMIC_ADD(&g_gt.blk_etimedout, 1);
		else if (ret == -EINTR)
			GT_ATOMIC_ADD(&g_gt.blk_eintr, 1);
		else if (ret == -EAGAIN)
			GT_ATOMIC_ADD(&g_gt.blk_eagain, 1);
	}
	gt_gc_hook(nr, a, ret, cls, svc, tslot);
	ri = GT_ATOMIC_ADD(&g_gt.ring_n, 1);
	if (ri >= GT_RING) {
		GT_ATOMIC_ADD(&g_gt.ev_dropped, 1);
		return;
	}
	ev = &g_gt.ring[ri];
	ev->t_ns = t0 - g_gt.t_base;
	ev->tid = tid;
	ev->nr = (uint16_t)nr;
	ev->cls = (uint8_t)cls;
	ev->phase = (uint8_t)(g_gt.phase < GT_NPH ? g_gt.phase : 0);
	ev->cmd = cmd;
	ev->ret = (int32_t)ret;
	ev->svc_ns = svc > 0xffffffffULL ? 0xffffffffu : (uint32_t)svc;
}

/* ------------------------------------------------------------------ */
/* SIGSYS 处理函数                                                         */
/* ------------------------------------------------------------------ */
#if defined(__aarch64__)
#define GT_REG_NR(uc) ((long)(uc)->uc_mcontext.regs[8])
#define GT_REG_ARG(uc, i) ((long)(uc)->uc_mcontext.regs[i])
#define GT_REG_SP(uc) ((uintptr_t)(uc)->uc_mcontext.sp)
#define GT_REG_SETRET(uc, v) ((uc)->uc_mcontext.regs[0] = (unsigned long long)(long)(v))
#else
#define GT_REG_NR(uc) ((long)(uc)->uc_mcontext.gregs[REG_RAX])
static const int GT_X64_ARGREG[6] = { REG_RDI, REG_RSI, REG_RDX, REG_R10, REG_R8, REG_R9 };
#define GT_REG_ARG(uc, i) ((long)(uc)->uc_mcontext.gregs[GT_X64_ARGREG[i]])
#define GT_REG_SETRET(uc, v) ((uc)->uc_mcontext.gregs[REG_RAX] = (greg_t)(long)(v))
#define GT_REG_SP(uc) ((uintptr_t)(uc)->uc_mcontext.gregs[REG_RSP])
#endif

/* 线程退出时 bionic 在线程自己的栈上调 munmap(栈) 再 exit：被陷入后处理函数就跑在这块栈上，真去 munmap 会把自己脚下抽掉。
 * 范围盖住当前 sp 的 munmap 一律不执行（返回 0，栈泄漏，进程用完即退），只计数。 */
static int gt_sp_in(long addr, long len, uintptr_t sp)
{
	uintptr_t a = (uintptr_t)addr, e = a + (uintptr_t)len;
	return len > 0 && e > a && sp >= a && sp < e;
}

static void gt_sigsys(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = (ucontext_t *)ucv;
	long nr, a[6], ret;
	int i, pre_cls = GC_OTHER;
	uint64_t t0, t1;
	struct gt_tslot *ts;
	(void)sig;
	if (!si || si->si_code != SYS_SECCOMP)
		return; /* 不是 seccomp 的 SIGSYS（比如有人 kill 了一个）：不碰寄存器 */
	nr = GT_REG_NR(uc);
	ts = gt_tslot_get();
	if (!ts)
		GT_ATOMIC_ADD(&gt_tslot_overflow, 1);
	if ((ts && __atomic_load_n(&ts->depth, __ATOMIC_RELAXED)) || !gt_is_traced(nr)) {
		gt_note_app(nr); /* 别人的过滤器拦的 / 重入：不递归，返回 -ENOSYS */
		GT_REG_SETRET(uc, -ENOSYS);
		return;
	}
	for (i = 0; i < 6; i++)
		a[i] = GT_REG_ARG(uc, i);
	if (ts)
		__atomic_store_n(&ts->depth, 1, __ATOMIC_RELAXED);
	if (nr == GT_NR_GETPPID && g_gt.calib) {
		ret = gt_svc_stub(nr, 0, 0, 0, 0, 0, 0);
		if (ts)
			__atomic_store_n(&ts->depth, 0, __ATOMIC_RELAXED);
		GT_REG_SETRET(uc, ret);
		return;
	}
	if (nr == GT_NR_IOCTL || nr == GT_NR_CLOSE || nr == GT_NR_READ || nr == GT_NR_LSEEK || nr == GT_NR_DUP || nr == GT_NR_DUP3)
		pre_cls = gt_cls_of((int)a[0]);
	else if (nr == GT_NR_MMAP)
		pre_cls = gt_cls_of((int)a[4]);
	t0 = gt_now_ns();
	if (nr == GT_NR_MUNMAP && gt_sp_in(a[0], a[1], GT_REG_SP(uc))) {
		GT_ATOMIC_ADD(&g_gt.stack_munmap, 1);
		ret = 0;
	} else {
		ret = gt_svc_stub(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
	}
	t1 = gt_now_ns();
	gt_record(nr, a, ret, pre_cls, t1 - t0, t0);
	if (ts)
		__atomic_store_n(&ts->depth, 0, __ATOMIC_RELAXED);
	GT_REG_SETRET(uc, ret);
}

/* ------------------------------------------------------------------ */
/* BPF                                                                    */
/* ------------------------------------------------------------------ */
struct gt_asm {
	struct sock_filter f[64];
	int n, nfix;
	struct {
		int at, jt, jf;
	} fix[40];
	int lab[8];
};
enum { GL_ALLOW = 0, GL_TRAP, GL_CHECK, GL_IOCTL, GL_MMAP, GL_MUNMAP, GL_N };
#define GT_FALL (-1)

static void gt_a_stmt(struct gt_asm *s, unsigned short code, unsigned k)
{
	s->f[s->n].code = code;
	s->f[s->n].jt = 0;
	s->f[s->n].jf = 0;
	s->f[s->n].k = k;
	s->n++;
}
static void gt_a_jmp(struct gt_asm *s, unsigned short code, unsigned k, int jt, int jf)
{
	s->f[s->n].code = code;
	s->f[s->n].k = k;
	s->fix[s->nfix].at = s->n;
	s->fix[s->nfix].jt = jt;
	s->fix[s->nfix].jf = jf;
	s->nfix++;
	s->n++;
}
#define GT_LD(off) BPF_LD | BPF_W | BPF_ABS, (unsigned)(off)
#define GT_OFF_NR offsetof(struct seccomp_data, nr)
#define GT_OFF_ARCH offsetof(struct seccomp_data, arch)
#define GT_OFF_IP_LO offsetof(struct seccomp_data, instruction_pointer)
#define GT_OFF_IP_HI (offsetof(struct seccomp_data, instruction_pointer) + 4)
#define GT_OFF_ARG_LO(i) (offsetof(struct seccomp_data, args) + 8 * (i))

/* 生成过滤器；stub_lo/stub_hi = 桩的 [起, 止) 地址。返回指令数，<0 失败 */
static int gt_build_filter(struct sock_filter *out, size_t cap, uintptr_t stub_lo, uintptr_t stub_hi)
{
	struct gt_asm s;
	static const long traps[] = { GT_NR_OPENAT, GT_NR_CLOSE, GT_NR_DUP, GT_NR_DUP3, GT_NR_MREMAP, GT_NR_PPOLL, GT_NR_READ, GT_NR_LSEEK, GT_NR_GETPPID };
	static const unsigned types[] = { 0x0900, 0x6200, 0x3e00, 0x4800, 0x4900 }; /* kgsl 'b' '>' 'H' 'I' —— type 左移 8 位 */
	size_t i;
	int j, hi_ok = (uint64_t)stub_lo >> 32 == (uint64_t)(stub_hi - 1) >> 32;
	memset(&s, 0, sizeof(s));
	if (!hi_ok)
		return -1;
	/* 架构不对一律放行 */
	gt_a_stmt(&s, GT_LD(GT_OFF_ARCH));
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, GT_ARCH, GT_FALL, GL_ALLOW);
	/* 桩的指令地址范围放行：ip 高 32 位相等且低 32 位 ∈ [lo, hi) */
	gt_a_stmt(&s, GT_LD(GT_OFF_IP_HI));
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)((uint64_t)stub_lo >> 32), GT_FALL, GL_CHECK);
	gt_a_stmt(&s, GT_LD(GT_OFF_IP_LO));
	gt_a_jmp(&s, BPF_JMP | BPF_JGE | BPF_K, (unsigned)(stub_lo & 0xffffffffu), GT_FALL, GL_CHECK);
	gt_a_jmp(&s, BPF_JMP | BPF_JGE | BPF_K, (unsigned)(stub_hi & 0xffffffffu), GL_CHECK, GL_ALLOW);
	s.lab[GL_CHECK] = s.n;
	gt_a_stmt(&s, GT_LD(GT_OFF_NR));
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)__NR_rt_sigreturn, GL_ALLOW, GT_FALL);
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)GT_NR_IOCTL, GL_IOCTL, GT_FALL);
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)GT_NR_MMAP, GL_MMAP, GT_FALL);
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)GT_NR_MUNMAP, GL_MUNMAP, GT_FALL);
	for (i = 0; i < sizeof(traps) / sizeof(traps[0]); i++)
		gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)traps[i], GL_TRAP, GT_FALL);
	gt_a_stmt(&s, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
	/* ioctl：只陷入 type ∈ 白名单 */
	s.lab[GL_IOCTL] = s.n;
	gt_a_stmt(&s, GT_LD(GT_OFF_ARG_LO(1)));
	gt_a_stmt(&s, BPF_ALU | BPF_AND | BPF_K, 0xff00);
	for (j = 0; j < 5; j++)
		gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, types[j], GL_TRAP, j == 4 ? GL_ALLOW : GT_FALL);
	/* munmap：只陷入起址落在 kgsl SVM 窗口 [64G,256G)（高 32 位 0x10..0x3f）内的。
	 * 线程栈 / 堆（0x7x_xxxx_xxxx 等）一律放行：bionic 的线程退出先把所有信号阻塞再在自己的栈上 munmap(栈)，
	 * 那一下若被陷入，SIGSYS 被阻塞 -> 内核把 SIGSYS 重置成默认并杀整个进程，处理函数里的 sp 范围保护根本跑不到。 */
	s.lab[GL_MUNMAP] = s.n;
	gt_a_stmt(&s, GT_LD(GT_OFF_ARG_LO(0) + 4));
	gt_a_jmp(&s, BPF_JMP | BPF_JGE | BPF_K, 0x10u, GT_FALL, GL_ALLOW);
	gt_a_jmp(&s, BPF_JMP | BPF_JGE | BPF_K, 0x40u, GL_ALLOW, GL_TRAP);
	/* mmap：只陷入 fd != -1 */
	s.lab[GL_MMAP] = s.n;
	gt_a_stmt(&s, GT_LD(GT_OFF_ARG_LO(4)));
	gt_a_jmp(&s, BPF_JMP | BPF_JEQ | BPF_K, 0xffffffffu, GL_ALLOW, GL_TRAP);
	s.lab[GL_TRAP] = s.n;
	gt_a_stmt(&s, BPF_RET | BPF_K, SECCOMP_RET_TRAP);
	s.lab[GL_ALLOW] = s.n;
	gt_a_stmt(&s, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
	for (j = 0; j < s.nfix; j++) {
		int at = s.fix[j].at, t = s.fix[j].jt, f = s.fix[j].jf;
		int dt = t == GT_FALL ? 0 : s.lab[t] - (at + 1);
		int df = f == GT_FALL ? 0 : s.lab[f] - (at + 1);
		if (dt < 0 || dt > 255 || df < 0 || df > 255)
			return -2;
		s.f[at].jt = (unsigned char)dt;
		s.f[at].jf = (unsigned char)df;
	}
	if ((size_t)s.n > cap)
		return -3;
	memcpy(out, s.f, (size_t)s.n * sizeof(s.f[0]));
	return s.n;
}

/* 在调用线程上装：SIGSYS 处理函数（进程级）+ 过滤器（线程级，不加 TSYNC）。返回 0 或 -errno */
static int gt_install(void)
{
	struct sock_filter prog_f[64];
	struct sock_fprog prog;
	struct sigaction sa;
	int n, r;
	if (g_gt.installed)
		return -EBUSY;
	g_gt.t_base = gt_now_ns();
	g_gt.pid = (uint32_t)getpid();
	(void)gt_tslot_get(); /* 安装线程先占好槽（之后新线程在处理函数里 CAS 占槽，全程无锁无分配） */
	n = gt_build_filter(prog_f, 64, (uintptr_t)gt_svc_stub, (uintptr_t)gt_svc_stub_end);
	if (n < 0)
		return -EINVAL;
	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = gt_sigsys;
	sa.sa_flags = SA_SIGINFO | SA_NODEFER;
	sigemptyset(&sa.sa_mask);
	if (sigaction(SIGSYS, &sa, NULL) != 0)
		return -errno;
	if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0)
		return -errno;
	prog.len = (unsigned short)n;
	prog.filter = prog_f;
	r = (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
	g_gt.via_prctl = 0;
	if (r != 0) {
		/* App 自己的过滤器可能不放行 seccomp(2)（那一下会被它 TRAP，我们的处理函数返回 -ENOSYS）：退回 prctl(PR_SET_SECCOMP) */
		int e0 = errno;
		if (e0 != ENOSYS && e0 != EPERM && e0 != EACCES && e0 != EINVAL)
			return -e0;
		if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog, 0, 0) != 0)
			return -errno;
		g_gt.via_prctl = 1;
	}
	g_gt.installed = 1;
	return 0;
}

/* 标定：getppid 陷入往返（调用者侧测整段），n <= 2048 */
static void gt_calibrate(int n)
{
	int i;
	if (n > GT_CALIB_MAX)
		n = GT_CALIB_MAX;
	g_gt.calib = 1;
	for (i = 0; i < n; i++) {
		uint64_t t0 = gt_now_ns();
		syscall(__NR_getppid);
		uint64_t d = gt_now_ns() - t0;
		g_gt.calib_ns[i] = d > 0xffffffffULL ? 0xffffffffu : (uint32_t)d;
	}
	g_gt.calib_n = (uint32_t)n;
	g_gt.calib = 0;
}

static int gt_cmp_u32(const void *x, const void *y)
{
	uint32_t a = *(const uint32_t *)x, b = *(const uint32_t *)y;
	return a < b ? -1 : (a > b);
}
static void gt_calib_stats(uint32_t *p50, uint32_t *p99)
{
	static uint32_t tmp[GT_CALIB_MAX];
	uint32_t n = g_gt.calib_n;
	*p50 = *p99 = 0;
	if (!n)
		return;
	memcpy(tmp, g_gt.calib_ns, n * sizeof(tmp[0]));
	qsort(tmp, n, sizeof(tmp[0]), gt_cmp_u32);
	*p50 = tmp[(n - 1) * 50 / 100];
	*p99 = tmp[(n * 99 + 99) / 100 - 1 < n ? (n * 99 + 99) / 100 - 1 : n - 1];
}

/* ------------------------------------------------------------------ */
/* 每阶段迭代统计（只在工作线程里调，非处理函数）                                                   */
/* ------------------------------------------------------------------ */
struct gt_iter {
	uint32_t kgsl, ioctls, mmaps;
	uint64_t t0;
	int ph;
};
static void gt_phase_set(int ph)
{
	g_gt.phase = (uint32_t)ph;
}
static void gt_iter_begin(struct gt_iter *it, int ph)
{
	gt_phase_set(ph);
	it->ph = ph;
	it->kgsl = __atomic_load_n(&g_gt.ctr_kgsl, __ATOMIC_RELAXED);
	it->ioctls = __atomic_load_n(&g_gt.ctr_ioctl, __ATOMIC_RELAXED);
	it->mmaps = __atomic_load_n(&g_gt.ctr_mmap, __ATOMIC_RELAXED);
	it->t0 = gt_now_ns();
}
static void gt_iter_end(struct gt_iter *it)
{
	struct gt_phst *p = &g_gt.ph[it->ph];
	uint32_t i = p->n;
	if (i < GT_ITERS) {
		p->kgsl[i] = __atomic_load_n(&g_gt.ctr_kgsl, __ATOMIC_RELAXED) - it->kgsl;
		p->ioctls[i] = __atomic_load_n(&g_gt.ctr_ioctl, __ATOMIC_RELAXED) - it->ioctls;
		p->mmaps[i] = __atomic_load_n(&g_gt.ctr_mmap, __ATOMIC_RELAXED) - it->mmaps;
		p->ms10[i] = (uint32_t)((gt_now_ns() - it->t0) / 100000ULL);
		p->n = i + 1;
	}
}

/* ------------------------------------------------------------------ */
/* 输出：G0 行（<= 80 行 / 10 KB，单行 <= 200 字节，纯 ASCII）                                        */
/* ------------------------------------------------------------------ */
#define GT_OUT_MAXLINES 80
#define GT_OUT_MAXBYTES 10240
#define GT_LINE_MAX 200

struct gt_out {
	char *buf;
	size_t cap, len;
	int lines, dropped;
	int max_lines;     /* 0 = GT_OUT_MAXLINES（G0B 默认，行为不变） */
	size_t max_bytes;  /* 0 = GT_OUT_MAXBYTES */
};

static void gt_emit(struct gt_out *o, const char *st, const char *id, const char *fmt, ...)
{
	char line[GT_LINE_MAX + 64];
	int n = snprintf(line, sizeof(line), "G0 %s %s", st, id);
	size_t i;
	if (n < 0)
		return;
	if ((size_t)n >= sizeof(line))
		n = (int)sizeof(line) - 1;
	if (fmt && *fmt) {
		va_list ap;
		int m;
		line[n++] = ' ';
		va_start(ap, fmt);
		m = vsnprintf(line + n, sizeof(line) - (size_t)n, fmt, ap);
		va_end(ap);
		if (m > 0)
			n += m;
		if ((size_t)n >= sizeof(line))
			n = (int)sizeof(line) - 1;
	}
	if (n > GT_LINE_MAX)
		n = GT_LINE_MAX;
	for (i = 0; i < (size_t)n; i++)
		if ((unsigned char)line[i] < 0x20 || (unsigned char)line[i] > 0x7e)
			line[i] = '?';
	while (n > 0 && line[n - 1] == ' ')
		n--;
	if (o->lines >= (o->max_lines ? o->max_lines : GT_OUT_MAXLINES) - 1 || o->len + (size_t)n + 1 > o->cap - 64 ||
	    o->len + (size_t)n + 1 > (o->max_bytes ? o->max_bytes : (size_t)GT_OUT_MAXBYTES) - 64) {
		o->dropped++;
		return;
	}
	memcpy(o->buf + o->len, line, (size_t)n);
	o->len += (size_t)n;
	o->buf[o->len++] = '\n';
	o->buf[o->len] = 0;
	o->lines++;
}

static void gt_f1(char *out, size_t cap, double v)
{
	snprintf(out, cap, "%.1f", v);
}
static void gt_us(char *out, size_t cap, uint64_t ns)
{
	snprintf(out, cap, "%.1f", (double)ns / 1000.0);
}

/* 工作负载结果（由 JNI 层填；host 测试直接填） */
struct gt_wl {
	int ran, ok, draws, readback; /* readback: 0 na 1 ok 2 bad */
	unsigned csum;
	char ver[56], reason[32], extra[40];
};
struct gt_report {
	int flags;      /* bit0 GL bit1 VK bit2 ahb_cpu bit3 ahb_gpu bit4 dmabuf_direct */
	int proc_ok, filt_ok;
	long dur_ms;
	char reason[32];
	char sig[16];
	int signr, sysnr;
	struct gt_wl gl, vk, ahb;
	int ahb_cpu, ahb_gpu; /* 0 na 1 ok 2 bad */
	int timeline;         /* vk: 0 na 1 ok 2 bad */
	int gl_fence;         /* 0 na 1 ok 2 timeout */
	int gl_nfence;        /* 0 na 1 ok 2 bad */
};

/* 加权中位数 / p99：条目 (fwd_us, n) */
struct gt_wv {
	double v;
	uint32_t n;
};
static int gt_cmp_wv(const void *x, const void *y)
{
	double a = ((const struct gt_wv *)x)->v, b = ((const struct gt_wv *)y)->v;
	return a < b ? -1 : (a > b);
}
static double gt_wpct(struct gt_wv *w, int n, int pct)
{
	uint64_t tot = 0, cum = 0, want;
	int i;
	for (i = 0; i < n; i++)
		tot += w[i].n;
	if (!tot)
		return 0;
	qsort(w, (size_t)n, sizeof(w[0]), gt_cmp_wv);
	want = (tot * (uint64_t)pct + 99) / 100;
	if (!want)
		want = 1;
	for (i = 0; i < n; i++) {
		cum += w[i].n;
		if (cum >= want)
			return w[i].v;
	}
	return w[n - 1].v;
}

/* 转发开销估计模型 v1（常数是 [推] 占位，G2 的 /proc/kgslpt 实测后替换）：
 * fwd_us = trap_rt_us + 1.0 + 0.4 * 指针字段数 + 0.1 * (cmd 结构字节数 / 1024)；未知 cmd 取 3 个指针字段 */
static void gt_estimate(double trap50_us, double trap99_us, double *est50, double *est99)
{
	struct gt_wv w50[GT_SLOTS], w99[GT_SLOTS];
	int n = 0, i;
	for (i = 0; i < GT_SLOTS; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		const struct gt_known *k;
		double base;
		if (!s->key || s->nr != (uint32_t)GT_NR_IOCTL || s->cls != GC_KGSL || !s->n)
			continue;
		k = gt_known_find(s->cmd);
		base = 1.0 + 0.4 * (k ? (double)k->nptr : 3.0) + 0.1 * ((double)gt_ioc_size(s->cmd) / 1024.0);
		w50[n].v = trap50_us + base;
		w99[n].v = trap99_us + base;
		w50[n].n = w99[n].n = s->n;
		n++;
	}
	*est50 = n ? gt_wpct(w50, n, 50) : 0;
	*est99 = n ? gt_wpct(w99, n, 99) : 0;
}

static int gt_cmp_u32d(const void *x, const void *y)
{
	uint32_t a = *(const uint32_t *)x, b = *(const uint32_t *)y;
	return a < b ? -1 : (a > b);
}
static uint32_t gt_u32_pct(const uint32_t *v, uint32_t n, int pct)
{
	uint32_t tmp[GT_ITERS];
	if (!n)
		return 0;
	if (n > GT_ITERS)
		n = GT_ITERS;
	memcpy(tmp, v, n * sizeof(tmp[0]));
	qsort(tmp, n, sizeof(tmp[0]), gt_cmp_u32d);
	return tmp[(n - 1) * (uint32_t)pct / 100];
}

static const char *gt_errname(int e)
{
	switch (e) {
	case EACCES: return "EACCES";
	case EPERM: return "EPERM";
	case ENOENT: return "ENOENT";
	case EINVAL: return "EINVAL";
	case EBUSY: return "EBUSY";
	case ENOTTY: return "ENOTTY";
	case EFAULT: return "EFAULT";
	case ENOMEM: return "ENOMEM";
	case ERANGE: return "ERANGE";
	case EEXIST: return "EEXIST";
	case EINTR: return "EINTR";
	case EAGAIN: return "EAGAIN";
	case ETIMEDOUT: return "ETIMEDOUT";
	case ENODEV: return "ENODEV";
	case EIO: return "EIO";
	case ENOSYS: return "ENOSYS";
	case EBADF: return "EBADF";
	default: return "E?";
	}
}

struct gt_rank {
	int idx;
	uint32_t n;
	uint64_t sum;
};
static int gt_cmp_rank_n(const void *x, const void *y)
{
	const struct gt_rank *a = x, *b = y;
	return a->n < b->n ? 1 : (a->n > b->n ? -1 : 0);
}
static int gt_cmp_rank_sum(const void *x, const void *y)
{
	const struct gt_rank *a = x, *b = y;
	return a->sum < b->sum ? 1 : (a->sum > b->sum ? -1 : 0);
}

/* 一个槽是不是 kgsl ioctl */
static int gt_is_kgsl_ioctl(const struct gt_slot *s)
{
	return s->key && s->nr == (uint32_t)GT_NR_IOCTL && s->cls == GC_KGSL && s->n;
}

static const char *gt_dir_str(uint32_t cmd)
{
	unsigned d = gt_ioc_dir(cmd);
	return d == 3 ? "rw" : (d == 2 ? "r" : (d == 1 ? "w" : "none"));
}

/* 指针字段位置串 "@8,@24"；未知 cmd 用探测到的位置 */
static void gt_shape(const struct gt_slot *s, char *out, size_t cap)
{
	const struct gt_known *k = gt_known_find(s->cmd);
	size_t l = 0;
	uint32_t i;
	out[0] = 0;
	if (k) {
		for (i = 0; i < k->nptr; i++)
			l += (size_t)snprintf(out + l, cap - l, "%s@%u", l ? "," : "", k->ptr[i]);
	} else {
		for (i = 0; i < 8; i++)
			if (s->ptr_bits & (1ULL << i))
				l += (size_t)snprintf(out + l, cap - l, "%s@%u", l ? "," : "", i * 8);
	}
	if (!l)
		snprintf(out, cap, "none");
}

static void gt_fdout_str(const struct gt_slot *s, char *out, size_t cap)
{
	const struct gt_known *k = gt_known_find(s->cmd);
	if (s->fdout1)
		snprintf(out, cap, "@%u", s->fdout1 - 1);
	else if (k && k->fdout >= 0)
		snprintf(out, cap, "@%d", (int)k->fdout);
	else
		snprintf(out, cap, "none");
}

static const char *gt_prot_str(uint32_t p1)
{
	switch (p1 - 1) {
	case 0: return "none";
	case 1: return "r";
	case 2: return "w";
	case 3: return "rw";
	case 4: return "x";
	case 5: return "rx";
	case 6: return "wx";
	case 7: return "rwx";
	default: return "?";
	}
}

/* 6.2 里 C 级（「可缺」）的 kgsl cmd：在 GT_KNOWN（= 整个 6.6 UAPI）里有名字、有结构，但 6.2 没给它们转发规则；
 * 追踪里一出现就等于「需要补规则」，不能算 fwd=OK。nr：PERFCOUNTER_* 38-3b、SUBMIT_COMMANDS 3d、MAP_USER_MEM 15、
 * PREEMPTIONCOUNTER_QUERY 4b、GPUOBJ_SET_INFO 4c、RECURRING_COMMAND 5f */
static int gt_cmd_has_rule(uint32_t cmd)
{
	unsigned nr;
	if (!gt_known_find(cmd))
		return 0;
	nr = gt_ioc_nr(cmd);
	if (gt_ioc_type(cmd) != 0x09)
		return 1;
	return !((nr >= 0x38 && nr <= 0x3b) || nr == 0x3d || nr == 0x15 || nr == 0x4b || nr == 0x4c || nr == 0x5f);
}

/* 6.6 的 sparse 系列（nr 0x50-0x55）通用表里是 NULL -> -ENOTTY，6.2 说不需要规则：只有「全部 ENOTTY」才不算未知 */
static int gt_cmd_sparse_enotty(const struct gt_slot *s)
{
	unsigned nr = gt_ioc_nr(s->cmd);
	return gt_ioc_type(s->cmd) == 0x09 && nr >= 0x50 && nr <= 0x55 && s->n && s->err == s->n && s->err_no[0] == (uint32_t)ENOTTY && s->err_cnt[0] == s->err;
}

/* 一个 kgsl 槽是否「需要补规则」：不在 6.2 规则表里（含 GT_KNOWN 里的 C 级 cmd），sparse 全 ENOTTY 除外 */
static int gt_slot_needs_rule(const struct gt_slot *s)
{
	return !gt_cmd_has_rule(s->cmd) && !gt_cmd_sparse_enotty(s);
}

/* 把当前统计格式化成 G0 行。顺序 = 优先级：判决要看的行在前，明细在后；超限从后面丢并在末尾报 truncated */
static void gt_format(struct gt_out *o, const struct gt_report *r)
{
	char b1[24], b2[24], b3[24], b4[24], nm[40], tmp[160], id[40];
	uint32_t kgsl = g_gt.ctr_kgsl, total = g_gt.ctr_total, c50, c99, i, iter_p50;
	uint32_t gl_cmds = g_gt.ph_gpucmd[PH_GL_FIRST] + g_gt.ph_gpucmd[PH_GL_ITER];
	uint32_t vk_cmds = g_gt.ph_gpucmd[PH_VK_FIRST] + g_gt.ph_gpucmd[PH_VK_ITER] + g_gt.ph_gpucmd[PH_VK_TL];
	int need_gl = (r->flags & 1) != 0, need_vk = (r->flags & 2) != 0, ok, k, nunk = 0, nden = 0, shown;
	double est50, est99, t50, t99, frame_ms = -1;
	const char *fwd, *why = "";
	struct gt_rank rk[GT_SLOTS], rs[GT_SLOTS];
	int nrk = 0, j;

	gt_slot_fix_meta();
	gt_calib_stats(&c50, &c99);
	t50 = (double)c50 / 1000.0;
	t99 = (double)c99 / 1000.0;
	ok = r->proc_ok && r->filt_ok && kgsl > 0 && (!need_gl || gl_cmds > 0) && (!need_vk || vk_cmds > 0) && !r->reason[0];
	if (r->reason[0])
		why = r->reason;
	else if (!ok)
		why = !r->filt_ok ? "no_filter" : (kgsl == 0 ? "no_kgsl_calls" : (need_gl && gl_cmds == 0 ? "no_gl_gpu_command" : "no_vk_gpu_command"));
	snprintf(tmp, sizeof(tmp), "%s%s%s", why[0] ? " reason=" : "", why, "");
	if (r->sig[0]) {
		size_t l = strlen(tmp);
		snprintf(tmp + l, sizeof(tmp) - l, " signal=%s nr=%d", r->sig, r->sysnr);
	}
	gt_emit(o, ok ? "PASS" : "FAIL", "trace.real", "proc=%s filt=%s kgsl_calls=%u total_calls=%u threads=%u dur_ms=%ld events_dropped=%u gl_gpucmd=%u vk_gpucmd=%u%s",
		r->proc_ok ? "ok" : "fail", r->filt_ok ? "ok" : "fail", kgsl, total, g_gt.ntid, r->dur_ms, g_gt.ev_dropped, gl_cmds, vk_cmds, tmp);

	/* 工作负载 */
	{
		static const char *const NM[3] = { "trace.gl", "trace.vk", "trace.ahb" };
		const struct gt_wl *w[3];
		w[0] = &r->gl;
		w[1] = &r->vk;
		w[2] = &r->ahb;
		for (k = 0; k < 3; k++) {
			if (!w[k]->ran)
				continue;
			snprintf(tmp, sizeof(tmp), "%s%s", w[k]->reason[0] ? " reason=" : "", w[k]->reason);
			gt_emit(o, w[k]->ok ? "PASS" : "FAIL", NM[k], "result=%s ver=%s draws=%d readback=%s csum=%08x%s%s%s", w[k]->ok ? "ok" : "fail", w[k]->ver[0] ? w[k]->ver : "na", w[k]->draws,
				w[k]->readback == 1 ? "ok" : (w[k]->readback == 2 ? "bad" : "na"), w[k]->csum, w[k]->extra[0] ? " " : "", w[k]->extra, tmp);
		}
		if (r->gl.ran)
			gt_emit(o, "INFO", "trace.gl", "fence=%s native_fence=%s", r->gl_fence == 1 ? "ok" : (r->gl_fence == 2 ? "timeout" : "na"), r->gl_nfence == 1 ? "ok" : (r->gl_nfence == 2 ? "bad" : "na"));
		if (r->vk.ran)
			gt_emit(o, "INFO", "trace.vk", "timeline=%s", r->timeline == 1 ? "ok" : (r->timeline == 2 ? "bad" : "na"));
	}
	if (r->flags & 12)
		gt_emit(o, r->ahb_cpu == 1 ? "PASS" : (((r->flags & 4) && r->ahb_cpu != 1) ? "FAIL" : "INFO"), "ahb.egl_import", "cpu=%s gpu=%s%s", r->ahb_cpu == 1 ? "ok" : (r->ahb_cpu == 2 ? "bad" : "na"),
			r->ahb_gpu == 1 ? "ok" : (r->ahb_gpu == 2 ? "bad" : "na"), (r->flags & 16) ? " dmabuf_direct=unsupported" : "");

	/* 成本 / 估计 / 判决 */
	snprintf(b1, sizeof(b1), "%u", c50);
	snprintf(b2, sizeof(b2), "%u", c99);
	snprintf(b3, sizeof(b3), "%llu", (unsigned long long)gt_hpct(g_gt.kgsl_hist, 50));
	snprintf(b4, sizeof(b4), "%llu", (unsigned long long)gt_hpct(g_gt.kgsl_hist, 99));
	/* svc_* / p50_us / p99_us 来自对数分桶直方图（每 2 倍 4 个子桶）：最大 12.5% 量化误差，样本少时是桶中点不是真值；trap_* 来自精确的标定数组 */
	gt_emit(o, "INFO", "trace.cost", "trap_p50_ns=%s trap_p99_ns=%s svc_p50_ns=%s svc_p99_ns=%s calib_n=%u via=%s hist_err=12pct", b1, b2, b3, b4, g_gt.calib_n, g_gt.via_prctl ? "prctl" : "seccomp");
	gt_emit(o, "INFO", "trace.gpucmd", "gl_ok=%u gl_try=%u vk_ok=%u vk_try=%u", gl_cmds, g_gt.ph_gpucmd_try[PH_GL_FIRST] + g_gt.ph_gpucmd_try[PH_GL_ITER], vk_cmds,
		g_gt.ph_gpucmd_try[PH_VK_FIRST] + g_gt.ph_gpucmd_try[PH_VK_ITER] + g_gt.ph_gpucmd_try[PH_VK_TL]);
	gt_estimate(t50, t99, &est50, &est99);
	iter_p50 = gt_u32_pct(g_gt.ph[PH_GL_ITER].kgsl, g_gt.ph[PH_GL_ITER].n, 50);
	if (g_gt.ph[PH_GL_ITER].n && kgsl && g_gt.calib_n)
		frame_ms = (double)iter_p50 * est50 / 1000.0;
	{
		int have = kgsl && g_gt.calib_n;
		const char *gate = have ? (est50 <= 10.0 ? "ok" : "over") : "na";
		const char *fgate = frame_ms >= 0 ? (frame_ms <= 4.0 ? "ok" : "over") : "na";
		int review = (have && est50 > 10.0) || frame_ms > 4.0;
		if (have) {
			gt_f1(b1, sizeof(b1), est50);
			gt_f1(b2, sizeof(b2), est99);
		} else {
			snprintf(b1, sizeof(b1), "na");
			snprintf(b2, sizeof(b2), "na");
		}
		if (frame_ms >= 0)
			gt_f1(b3, sizeof(b3), frame_ms);
		else
			snprintf(b3, sizeof(b3), "na");
		/* gate_proxy / frame_gate_proxy：只是「SIGSYS 探针的估计」，不是设计里转发路径的通过线（14.8.3：不设通过线）；
		 * basis=getppid_min_path：标定只用 getppid（处理函数最短路径），真实 ioctl 路径还有 fd 类别查找 / 环 / 槽写入，所以估计偏低 */
		gt_emit(o, "INFO", "trace.fwd", "est_p50_us=%s est_p99_us=%s model=v1 basis=getppid_min_path gate_proxy=%s iter_kgsl_p50=%u frame_est_ms=%s frame_gate_proxy=%s review=%d", b1, b2, gate, iter_p50,
			b3, fgate, review);
	}
	for (i = 0; i < GT_SLOTS; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		if (!gt_is_kgsl_ioctl(s))
			continue;
		if (gt_slot_needs_rule(s))
			nunk++;
		for (j = 0; j < 4; j++)
			if ((s->err_no[j] == EACCES || s->err_no[j] == EPERM) && s->err_cnt[j]) {
				nden++;
				break;
			}
	}
	if (!kgsl || !r->proc_ok || !r->filt_ok || g_gt.slot_overflow)
		fwd = "NA"; /* 聚合表满了（slot_overflow > 0）：有调用被悄悄丢掉，不能说 OK */
	else if (g_gt.map_user_mem)
		fwd = "BLOCKER";
	else if (nunk || g_gt.useaddr || g_gt.heap_direct)
		fwd = "NEEDS_RULES";
	else
		fwd = "OK";
	gt_emit(o, "INFO", "trace.verdict", "fwd=%s unknown=%d denied=%d useaddr=%u heap_direct=%d map_user_mem=%u reason=%s", fwd, nunk, nden, g_gt.useaddr, g_gt.heap_direct ? 1 : 0, g_gt.map_user_mem,
		(g_gt.slot_overflow && kgsl && r->proc_ok && r->filt_ok) ? "slot_overflow" :
		g_gt.map_user_mem ? "map_user_mem" : (nunk ? "unknown_cmd" : (g_gt.useaddr ? "useaddr" : (g_gt.heap_direct ? "heap_direct" : "none"))));
	/* fwd=OK 是有条件的：perf_event_open（对 kgsl fd）与 /dev/ion 私有语义根本没有被陷入，追踪看不到；要人工评审（14.8.5） */
	gt_emit(o, "INFO", "trace.cover", "fwd_conditional=1 not_observed=perf_event_open,ion_semantics slot_overflow=%u open_overflow=%u tslot_overflow=%u ring_n=%u dropped=%u", g_gt.slot_overflow,
		g_gt.open_overflow, gt_tslot_overflow, g_gt.ring_n, g_gt.ev_dropped);

	/* 要人看的：unknown（<= 8）、denied（<= 6） */
	shown = 0;
	for (i = 0; i < GT_SLOTS && shown < 8; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		char hex[40] = "", pt[64], rr[16];
		uint32_t q;
		if (!gt_is_kgsl_ioctl(s) || !gt_slot_needs_rule(s))
			continue;
		for (q = 0; q < 16 && s->nsamp && q < s->samp_len[0]; q++)
			snprintf(hex + q * 2, sizeof(hex) - q * 2, "%02x", s->samp[0][q]);
		gt_shape(s, pt, sizeof(pt));
		snprintf(rr, sizeof(rr), "%s", s->err ? gt_errname((int)s->err_no[0]) : "ok");
		gt_cmd_name(GC_KGSL, s->cmd, nm, sizeof(nm));
		snprintf(id, sizeof(id), "trace.unknown.%d", ++shown);
		gt_emit(o, "INFO", id, "cmd=%08x name=%s type=%02x nr=%02x dir=%s size=%u n=%u ret=%s ptrs=%s hex0=%s", s->cmd, nm, gt_ioc_type(s->cmd), gt_ioc_nr(s->cmd), gt_dir_str(s->cmd),
			gt_ioc_size(s->cmd), s->n, rr, pt, hex[0] ? hex : "na");
	}
	shown = 0;
	for (i = 0; i < GT_SLOTS && shown < 6; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		if (!gt_is_kgsl_ioctl(s))
			continue;
		for (j = 0; j < 4 && shown < 6; j++)
			if ((s->err_no[j] == EACCES || s->err_no[j] == EPERM) && s->err_cnt[j]) {
				gt_cmd_name(GC_KGSL, s->cmd, nm, sizeof(nm));
				snprintf(id, sizeof(id), "trace.denied.%d", ++shown);
				gt_emit(o, "INFO", id, "cmd=%s err=%s n=%u", nm, gt_errname((int)s->err_no[j]), s->err_cnt[j]);
			}
	}
	/* 阻塞 / TBI / appfilter / 类型 */
	{
		struct gt_rank bl[GT_SLOTS];
		int nb = 0;
		char cmds[100] = "";
		size_t cl = 0;
		for (i = 0; i < GT_SLOTS; i++) {
			const struct gt_slot *s = &g_gt.slot[i];
			if (s->key && s->blk_n) {
				bl[nb].idx = (int)i;
				bl[nb].n = s->blk_n;
				bl[nb].sum = 0;
				nb++;
			}
		}
		qsort(bl, (size_t)nb, sizeof(bl[0]), gt_cmp_rank_n);
		for (j = 0; j < nb && j < 4; j++) {
			const struct gt_slot *s = &g_gt.slot[bl[j].idx];
			if (s->nr == (uint32_t)GT_NR_IOCTL)
				gt_cmd_name((int)s->cls, s->cmd, nm, sizeof(nm));
			else
				snprintf(nm, sizeof(nm), "%s", gt_nr_name((long)s->nr));
			cl += (size_t)snprintf(cmds + cl, sizeof(cmds) - cl, "%s%s:%u", cl ? "," : "", nm, s->blk_n);
		}
		if (!cl)
			snprintf(cmds, sizeof(cmds), "none");
		gt_f1(b1, sizeof(b1), (double)g_gt.blk_max_ms10 / 10.0);
		gt_emit(o, "INFO", "trace.block", "n=%u max_ms=%s cmds=%s errs=ETIMEDOUT:%u,EINTR:%u,EAGAIN:%u", g_gt.blk_n, b1, cmds, g_gt.blk_etimedout, g_gt.blk_eintr, g_gt.blk_eagain);
	}
	{
		uint32_t top = 0, tn = 0;
		for (i = 0; i < 256; i++)
			if (g_gt.tbi_top[i] > tn) {
				tn = g_gt.tbi_top[i];
				top = i;
			}
		gt_emit(o, "INFO", "trace.tbi", "tagged=%u of=%u top=0x%02x", g_gt.tbi_tagged, g_gt.tbi_total, top);
	}
	for (i = 0; i < GT_NAPP; i++)
		if (g_gt.app_nr[i])
			gt_emit(o, "INFO", "trace.appfilter", "nr=%u n=%u", g_gt.app_nr[i] - 1, g_gt.app_n[i]);
	if (g_gt.stack_munmap)
		gt_emit(o, "INFO", "trace.stackfree", "skipped=%u", g_gt.stack_munmap);
	gt_emit(o, "INFO", "trace.type", "kgsl=%u dmabuf=%u sync=%u dmaheap=%u ion=%u binder=%u other=%u", g_gt.cls_ioctl[GC_KGSL], g_gt.cls_ioctl[GC_DMABUF], g_gt.cls_ioctl[GC_SYNC],
		g_gt.cls_ioctl[GC_DMAHEAP], g_gt.cls_ioctl[GC_ION], g_gt.cls_ioctl[GC_BINDER],
		g_gt.cls_ioctl[GC_OTHER] + g_gt.cls_ioctl[GC_SYS] + g_gt.cls_ioctl[GC_PROC] + g_gt.cls_ioctl[GC_UNK]);

	/* 阶段 */
	for (k = 0; k < GT_NPH; k++) {
		const struct gt_phst *p = &g_gt.ph[k];
		uint32_t sk = 0, si = 0, sm = 0, kmax = 0, q;
		if (k == PH_SETUP || !p->n)
			continue;
		for (q = 0; q < p->n && q < GT_ITERS; q++) {
			sk += p->kgsl[q];
			si += p->ioctls[q];
			sm += p->mmaps[q];
			if (p->kgsl[q] > kmax)
				kmax = p->kgsl[q];
		}
		gt_f1(b1, sizeof(b1), (double)gt_u32_pct(p->ms10, p->n, 50) / 10.0);
		snprintf(id, sizeof(id), "trace.phase.%s", GT_PH_NAME[k]);
		gt_emit(o, "INFO", id, "n=%u kgsl=%u ioctls=%u mmaps=%u kgsl_p50=%u kgsl_max=%u ms_p50=%s", p->n, sk, si, sm, gt_u32_pct(p->kgsl, p->n, 50), kmax, b1);
	}

	/* trace.cmd：kgsl / dmabuf / sync / dmaheap / ion 的 ioctl（不含 binder），次数前 10 + 总耗时前 6，去重，<= 16 行 */
	for (i = 0; i < GT_SLOTS; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		if (s->key && s->nr == (uint32_t)GT_NR_IOCTL && s->cls != GC_BINDER && s->cls != GC_UNK && s->n) {
			rk[nrk].idx = (int)i;
			rk[nrk].n = s->n;
			rk[nrk].sum = s->sum_ns;
			rs[nrk] = rk[nrk];
			nrk++;
		}
	}
	qsort(rk, (size_t)nrk, sizeof(rk[0]), gt_cmp_rank_n);
	qsort(rs, (size_t)nrk, sizeof(rs[0]), gt_cmp_rank_sum);
	{
		int pick[GT_SLOTS], np = 0;
		int a;
		for (a = 0; a < nrk && a < 10; a++)
			pick[np++] = rk[a].idx;
		for (a = 0, j = 0; a < nrk && j < 6; a++) {
			int dup = 0, q;
			for (q = 0; q < np; q++)
				if (pick[q] == rs[a].idx)
					dup = 1;
			if (!dup) {
				pick[np++] = rs[a].idx;
				j++;
			}
		}
		for (a = 0; a < np && a < 16; a++) {
			const struct gt_slot *s = &g_gt.slot[pick[a]];
			char shp[48], fo[16];
			gt_cmd_name((int)s->cls, s->cmd, nm, sizeof(nm));
			gt_shape(s, shp, sizeof(shp));
			gt_fdout_str(s, fo, sizeof(fo));
			gt_us(b1, sizeof(b1), gt_hpct(s->hist, 50));
			gt_us(b2, sizeof(b2), gt_hpct(s->hist, 99));
			gt_us(b3, sizeof(b3), s->max_ns);
			snprintf(b4, sizeof(b4), "%s", GT_CLS_NAME[s->cls < GC_N ? s->cls : 0]);
			snprintf(id, sizeof(id), "trace.cmd.%02d", a + 1);
			gt_emit(o, "INFO", id, "cmd=%s cls=%s val=%08x n=%u err=%u sz=%u dir=%s p50_us=%s p99_us=%s max_us=%s shape=%s fdout=%s", nm, b4, s->cmd, s->n, s->err, gt_ioc_size(s->cmd),
				gt_dir_str(s->cmd), b1, b2, b3, shp, fo);
		}
	}
	/* trace.field：已知 cmd 的关键字段 <= 10 行 */
	shown = 0;
	for (i = 0; i < GT_SLOTS && shown < 10; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		const struct gt_known *kn;
		uint32_t f;
		if (!gt_is_kgsl_ioctl(s) || !(kn = gt_known_find(s->cmd)))
			continue;
		for (f = 0; f < kn->nf && f < GT_MAXF && shown < 10; f++) {
			char vals[80] = "";
			size_t vl = 0;
			uint32_t q, nv = s->fnv[f] > 4 ? 4 : s->fnv[f];
			if (!s->fseen[f])
				continue;
			for (q = 0; q < nv; q++)
				vl += (size_t)snprintf(vals + vl, sizeof(vals) - vl, "%s0x%llx", vl ? "," : "", (unsigned long long)s->fval[f][q]);
			snprintf(id, sizeof(id), "trace.field.%d", ++shown);
			gt_emit(o, "INFO", id, "cmd=%s f=%s min=%lld max=%lld%s%s", kn->name, kn->f[f].name, (long long)s->fmin[f], (long long)s->fmax[f], vl ? " vals=" : "", vals);
		}
	}
	/* trace.fdout：返回新 fd 的 ioctl <= 6 行 */
	shown = 0;
	for (i = 0; i < GT_SLOTS && shown < 6; i++) {
		const struct gt_slot *s = &g_gt.slot[i];
		const struct gt_known *kn;
		if (!s->key || s->nr != (uint32_t)GT_NR_IOCTL || !s->n || s->cls == GC_BINDER)
			continue;
		kn = gt_known_find(s->cmd);
		if (s->fdout1 || (kn && kn->fdout >= 0)) {
			gt_cmd_name((int)s->cls, s->cmd, nm, sizeof(nm));
			gt_fdout_str(s, b1, sizeof(b1));
			snprintf(id, sizeof(id), "trace.fdout.%d", ++shown);
			gt_emit(o, "INFO", id, "cmd=%s off=%s n=%u", nm, b1, s->n);
		}
	}
	/* trace.mmap.<类> */
	for (k = 0; k < 3; k++) {
		static const char *const MN[3] = { "kgsl", "dmabuf", "other" };
		const struct gt_mm *m = &g_gt.mm[k];
		char pr[40] = "";
		size_t pl = 0;
		uint32_t q;
		if (!m->n)
			continue;
		for (q = 0; q < m->nprot && q < 4; q++)
			pl += (size_t)snprintf(pr + pl, sizeof(pr) - pl, "%s%s", pl ? "/" : "", gt_prot_str(m->prot[q]));
		snprintf(id, sizeof(id), "trace.mmap.%s", MN[k]);
		gt_emit(o, "INFO", id, "n=%u len_min=%llu len_max=%llu fixed=%u hint=%u in_svm=%u err=%u prot=%s", m->n, (unsigned long long)m->len_min, (unsigned long long)m->len_max, m->fixed, m->hint,
			m->in_svm, m->err, pr[0] ? pr : "na");
	}
	/* trace.open.<n> <= 20 */
	for (i = 0; i < GT_NOPEN && i < 20; i++) {
		const struct gt_open *op = &g_gt.open[i];
		if (!op->ready)
			continue;
		snprintf(id, sizeof(id), "trace.open.%u", i + 1);
		gt_emit(o, "INFO", id, "path=%.100s cls=%s n=%u err=%u", op->path, GT_CLS_NAME[op->cls < GC_N ? op->cls : 0], op->n, op->err);
	}
	if (o->dropped) {
		/* 在预留的 64 字节里写 truncated（不走 gt_emit 的上限检查） */
		int n = snprintf(o->buf + o->len, o->cap - o->len, "G0 INFO truncated lines=%d\n", o->dropped);
		if (n > 0 && (size_t)n < o->cap - o->len) {
			o->len += (size_t)n;
			o->lines++;
		}
	}
}

/* trace.txt：汇总行（全部 G0 行）+ 事件环。<= cap 字节；返回长度 */
static size_t gt_format_events(char *buf, size_t cap, size_t off)
{
	uint32_t n = g_gt.ring_n > GT_RING ? GT_RING : g_gt.ring_n, i;
	size_t len = off;
	char nm[40];
	if (len + 80 < cap)
		len += (size_t)snprintf(buf + len, cap - len, "# events=%u dropped=%u (t_us tid phase nr cls cmd ret svc_ns)\n", n, g_gt.ev_dropped);
	for (i = 0; i < n; i++) {
		const struct gt_ev *e = &g_gt.ring[i];
		int w;
		if (len + 130 >= cap)
			break;
		if (e->nr == GT_NR_IOCTL)
			gt_cmd_name(e->cls, e->cmd, nm, sizeof(nm));
		else
			snprintf(nm, sizeof(nm), "-");
		w = snprintf(buf + len, cap - len, "%llu %u %s %s %s %s %d %u\n", (unsigned long long)(e->t_ns / 1000), e->tid, GT_PH_NAME[e->phase < GT_NPH ? e->phase : 0], gt_nr_name(e->nr),
			     GT_CLS_NAME[e->cls < GC_N ? e->cls : 0], nm, e->ret, e->svc_ns);
		if (w <= 0)
			break;
		len += (size_t)w;
	}
	return len;
}

/* ================================================================== */
/* G0C 输出：行队列（FAIL / SKIP / PASS 先于 INFO；INFO 按 prio 0..3 再按入队顺序）+ 帧矩阵 / BO / ctx 的格式化         */
/* ================================================================== */
#define GT_LQ_MAX 640
#define GT_G0C_MAXLINES 300
#define GT_G0C_MAXBYTES 45056 /* 44 KB */

struct gt_lq_e {
	uint8_t info, prio;
	uint16_t len;
};
static struct gt_lq_e g_lq[GT_LQ_MAX];
static char g_lq_txt[GT_LQ_MAX][GT_LINE_MAX + 1];
static int g_lq_n, g_lq_over;

static void gt_q_reset(void)
{
	g_lq_n = 0;
	g_lq_over = 0;
}

static void gt_qv(int prio, const char *st, const char *id, const char *fmt, va_list ap)
{
	char line[GT_LINE_MAX + 64];
	int n = snprintf(line, sizeof(line), "G0 %s %s", st, id), i;
	if (n < 0)
		return;
	if ((size_t)n >= sizeof(line))
		n = (int)sizeof(line) - 1;
	if (fmt && *fmt) {
		int m;
		line[n++] = ' ';
		m = vsnprintf(line + n, sizeof(line) - (size_t)n, fmt, ap);
		if (m > 0)
			n += m;
		if ((size_t)n >= sizeof(line))
			n = (int)sizeof(line) - 1;
	}
	if (n > GT_LINE_MAX)
		n = GT_LINE_MAX;
	for (i = 0; i < n; i++)
		if ((unsigned char)line[i] < 0x20 || (unsigned char)line[i] > 0x7e)
			line[i] = '?';
	while (n > 0 && line[n - 1] == ' ')
		n--;
	if (g_lq_n >= GT_LQ_MAX) {
		g_lq_over++;
		return;
	}
	memcpy(g_lq_txt[g_lq_n], line, (size_t)n);
	g_lq_txt[g_lq_n][n] = 0;
	g_lq[g_lq_n].len = (uint16_t)n;
	g_lq[g_lq_n].info = strcmp(st, "INFO") == 0;
	g_lq[g_lq_n].prio = (uint8_t)prio;
	g_lq_n++;
}
static void gt_q(int prio, const char *st, const char *id, const char *fmt, ...)
{
	va_list ap;
	va_start(ap, fmt);
	gt_qv(prio, st, id, fmt, ap);
	va_end(ap);
}

static int gt_out_put(struct gt_out *o, const char *line, int n)
{
	int ml = o->max_lines ? o->max_lines : GT_OUT_MAXLINES;
	size_t mb = o->max_bytes ? o->max_bytes : (size_t)GT_OUT_MAXBYTES;
	if (o->lines >= ml - 1 || o->len + (size_t)n + 1 > o->cap - 64 || o->len + (size_t)n + 1 > mb - 64) {
		o->dropped++;
		return 0;
	}
	memcpy(o->buf + o->len, line, (size_t)n);
	o->len += (size_t)n;
	o->buf[o->len++] = '\n';
	o->buf[o->len] = 0;
	o->lines++;
	return 1;
}

/* 排队的行 -> o：非 INFO 先（入队顺序），再 INFO（prio 升序、同 prio 入队顺序）。超限丢尾并报一行 truncated */
static void gt_q_flush(struct gt_out *o)
{
	int pr, i;
	for (i = 0; i < g_lq_n; i++)
		if (!g_lq[i].info)
			gt_out_put(o, g_lq_txt[i], g_lq[i].len);
	for (pr = 0; pr < 4; pr++)
		for (i = 0; i < g_lq_n; i++)
			if (g_lq[i].info && g_lq[i].prio == pr)
				gt_out_put(o, g_lq_txt[i], g_lq[i].len);
	if (o->dropped || g_lq_over) {
		int n = snprintf(o->buf + o->len, o->cap - o->len, "G0 INFO truncated lines=%d part=g0c\n", o->dropped + g_lq_over);
		if (n > 0 && (size_t)n < o->cap - o->len) {
			o->len += (size_t)n;
			o->lines++;
		}
	}
}

/* ---- 结果结构（JNI 层填；host 测试直接填）---- */
struct gt_g0c_api {
	int ran, ok, frames_ok, readback; /* readback: 0 na 1 ok 2 bad */
	unsigned csum;
	int draws, uploads;
	long setup_ms, run_ms;
	char ver[56], reason[32], target[16], devext[96], vkapi[16], proxy[16];
};
struct gt_g0c_rep {
	int flags; /* bit0 GL bit1 VK bit2 仅枚举 */
	int proc_ok, filt_ok;
	long dur_ms;
	char reason[32], sig[16];
	int signr, sysnr;
	uint32_t rss_hwm_mb;
	struct gt_g0c_api api[GT_NAPI]; /* 0 gl 1 vk */
};

/* ---- 帧集合与统计 ---- */
struct gt_fs {
	uint32_t n;
	const struct gt_frame *p[GT_FR_NSYNC];
};
enum { GF_NK, GF_NF, GF_NMM, GF_NMU, GF_ND, GF_NS, GF_NHP, GF_NIO, GF_NP, GF_NB, GF_TIDS, GF_MS10, GF_BOA, GF_BOF, GF_BOI };

static void gt_fs_collect(struct gt_fs *fs, int api, int set, int from)
{
	int idx;
	fs->n = 0;
	for (idx = from; idx < GT_FR_NSYNC; idx++) {
		int slot = gt_fr_slot(api, set, idx);
		if (slot >= 0 && g_gc.fr[slot].used)
			fs->p[fs->n++] = &g_gc.fr[slot];
	}
}

static uint32_t gt_fr_nf(const struct gt_frame *f)
{
	return f->nk + f->nmm + f->nmu + f->nd + f->ns + f->nhp + f->nio;
}

static uint32_t gt_fr_val(const struct gt_frame *f, int w)
{
	switch (w) {
	case GF_NK: return f->nk;
	case GF_NF: return gt_fr_nf(f);
	case GF_NMM: return f->nmm;
	case GF_NMU: return f->nmu;
	case GF_ND: return f->nd;
	case GF_NS: return f->ns;
	case GF_NHP: return f->nhp;
	case GF_NIO: return f->nio;
	case GF_NP: return f->np;
	case GF_NB: return f->nb;
	case GF_TIDS: return (uint32_t)__builtin_popcountll(f->tid_mask);
	case GF_MS10: return f->ms10;
	case GF_BOA: return f->bo_alloc;
	case GF_BOF: return f->bo_free;
	case GF_BOI: return f->bo_import;
	default: return 0;
	}
}

/* nearest-rank：rank = ceil(p/100 * n)，idx = rank - 1，不插值 */
static uint32_t gt_nrank(const uint32_t *sorted, uint32_t n, int pct)
{
	uint32_t rank;
	if (!n)
		return 0;
	rank = ((uint32_t)pct * n + 99) / 100;
	if (rank < 1)
		rank = 1;
	if (rank > n)
		rank = n;
	return sorted[rank - 1];
}

static void gt_vec_sort(uint32_t *v, uint32_t n)
{
	if (n > 1)
		qsort(v, n, sizeof(v[0]), gt_cmp_u32d);
}

static void gt_fs_stat(const struct gt_fs *fs, int w, uint32_t *p50, uint32_t *p95, uint32_t *mx, uint32_t *mn)
{
	uint32_t v[GT_FR_NSYNC], i;
	for (i = 0; i < fs->n; i++)
		v[i] = gt_fr_val(fs->p[i], w);
	gt_vec_sort(v, fs->n);
	*p50 = gt_nrank(v, fs->n, 50);
	*p95 = gt_nrank(v, fs->n, 95);
	*mx = fs->n ? v[fs->n - 1] : 0;
	*mn = fs->n ? v[0] : 0;
}

static void gt_fs_line(const char *api, const char *set, const struct gt_fs *fs)
{
	char id[48], m50[16], m95[16];
	uint32_t a50, a95, amx, amn, b50, b95, bmx, bmn, c50, c95, cmx, cmn, d50, e50, f50, g50, h50, ms50, ms95, x;
	snprintf(id, sizeof(id), "trace.frame.%s.%s", api, set);
	gt_fs_stat(fs, GF_NK, &a50, &a95, &amx, &amn);
	gt_fs_stat(fs, GF_NF, &b50, &b95, &bmx, &bmn);
	gt_fs_stat(fs, GF_NMM, &c50, &c95, &cmx, &cmn);
	gt_fs_stat(fs, GF_ND, &d50, &x, &x, &x);
	gt_fs_stat(fs, GF_NS, &e50, &x, &x, &x);
	gt_fs_stat(fs, GF_NP, &f50, &x, &x, &x);
	gt_fs_stat(fs, GF_NB, &g50, &x, &x, &x);
	gt_fs_stat(fs, GF_TIDS, &x, &x, &h50, &x);
	gt_fs_stat(fs, GF_MS10, &ms50, &ms95, &x, &x);
	snprintf(m50, sizeof(m50), "%u.%u", ms50 / 10, ms50 % 10);
	snprintf(m95, sizeof(m95), "%u.%u", ms95 / 10, ms95 % 10);
	gt_q(1, "INFO", id, "n=%u nk_p50=%u nk_p95=%u nk_max=%u nk_min=%u nf_p50=%u nf_p95=%u nf_max=%u nf_min=%u", fs->n, a50, a95, amx, amn, b50, b95, bmx, bmn);
	gt_q(1, "INFO", id, "nmm_p50=%u nd_p50=%u ns_p50=%u np_p50=%u nb_p50=%u tid_max=%u ms_p50=%s ms_p95=%s", c50, d50, e50, f50, g50, h50, m50, m95);
}

static const struct gt_known *gt_kgsl_nr_known(unsigned nr)
{
	size_t i;
	for (i = 0; i < GT_NKNOWN; i++)
		if (gt_ioc_type(GT_KNOWN[i].cmd) == 0x09 && gt_ioc_nr(GT_KNOWN[i].cmd) == nr)
			return &GT_KNOWN[i];
	return NULL;
}
static void gt_kgsl_nr_name(unsigned nr, char *out, size_t cap, unsigned *sz)
{
	const struct gt_known *k = gt_kgsl_nr_known(nr);
	if (k) {
		snprintf(out, cap, "%s", k->name);
		*sz = gt_ioc_size(k->cmd);
	} else {
		snprintf(out, cap, "UNK_09_%02X", nr);
		*sz = 0;
	}
}

/* nk 的桶下界（12 个；桶 i = [edge[i], edge[i+1])，最后一个桶是 >= 500，所以 counts 有 12 个数） */
static const uint32_t GT_HEDGE[12] = { 0, 5, 10, 20, 30, 50, 75, 100, 150, 200, 300, 500 };

static void gt_fs_hist(const char *id, const char *setname, const struct gt_fs *fs)
{
	uint32_t cnt[12], i, j;
	char b[160];
	size_t l = 0;
	memset(cnt, 0, sizeof(cnt));
	for (i = 0; i < fs->n; i++) {
		uint32_t v = fs->p[i]->nk;
		for (j = 11; j > 0; j--)
			if (v >= GT_HEDGE[j])
				break;
		cnt[j]++;
	}
	b[0] = 0;
	for (i = 0; i < 12; i++)
		l += (size_t)snprintf(b + l, sizeof(b) - l, "%s%u", i ? "," : "", cnt[i]);
	gt_q(2, "INFO", id, "set=%s edges=0,5,10,20,30,50,75,100,150,200,300,500 counts=%s", setname, b);
}

struct gt_nrtot {
	unsigned nr;
	uint64_t tot;
};
static int gt_cmp_nrtot(const void *x, const void *y)
{
	const struct gt_nrtot *a = x, *b = y;
	if (a->tot != b->tot)
		return a->tot < b->tot ? 1 : -1;
	return a->nr < b->nr ? -1 : (a->nr > b->nr);
}

/* 每个 kgsl cmd 的「每帧次数」分布（含 0 的帧）：前 maxn 个（按总次数降序） */
static void gt_fs_cmds(const char *api, const char *kind, const char *setname, const struct gt_fs *fs, int maxn)
{
	struct gt_nrtot t[GT_KNR];
	uint32_t i, nt = 0;
	int shown = 0;
	unsigned nr;
	for (nr = 0; nr < GT_KNR; nr++) {
		uint64_t tot = 0;
		for (i = 0; i < fs->n; i++)
			tot += fs->p[i]->nr[nr];
		if (tot) {
			t[nt].nr = nr;
			t[nt].tot = tot;
			nt++;
		}
	}
	if (nt > 1)
		qsort(t, nt, sizeof(t[0]), gt_cmp_nrtot);
	for (i = 0; i < nt && shown < maxn; i++) {
		uint32_t v[GT_FR_NSYNC], j, frames = 0;
		char nm[40], id[48];
		unsigned sz;
		for (j = 0; j < fs->n; j++) {
			v[j] = fs->p[j]->nr[t[i].nr];
			if (v[j])
				frames++;
		}
		gt_vec_sort(v, fs->n);
		gt_kgsl_nr_name(t[i].nr, nm, sizeof(nm), &sz);
		snprintf(id, sizeof(id), "trace.frame.%s.%s.%02d", api, kind, ++shown);
		gt_q(shown <= 8 ? 2 : 3, "INFO", id, "cmd=%s set=%s tot=%llu per_p50=%u per_p95=%u per_max=%u frames=%u sz=%u", nm, setname, (unsigned long long)t[i].tot, gt_nrank(v, fs->n, 50),
		     gt_nrank(v, fs->n, 95), fs->n ? v[fs->n - 1] : 0, frames, sz);
	}
}

static void gt_fs_cls(const char *api, const struct gt_fs *fs)
{
	static const struct {
		const char *nm;
		int w;
	} C[] = { { "dmabuf", GF_ND }, { "sync", GF_NS }, { "dmaheap", GF_NHP }, { "ion", GF_NIO }, { "mmap", GF_NMM }, { "munmap", GF_NMU }, { "poll", GF_NP }, { "binder", GF_NB } };
	size_t k;
	for (k = 0; k < sizeof(C) / sizeof(C[0]); k++) {
		uint32_t v[GT_FR_NSYNC], j, frames = 0;
		char id[48];
		for (j = 0; j < fs->n; j++) {
			v[j] = gt_fr_val(fs->p[j], C[k].w);
			if (v[j])
				frames++;
		}
		if (!frames)
			continue;
		gt_vec_sort(v, fs->n);
		snprintf(id, sizeof(id), "trace.frame.%s.cls.%s", api, C[k].nm);
		gt_q(2, "INFO", id, "set=steady per_p50=%u per_p95=%u per_max=%u frames=%u", gt_nrank(v, fs->n, 50), gt_nrank(v, fs->n, 95), v[fs->n - 1], frames);
	}
}

static void gt_fs_ser(const char *api, int set, int base)
{
	char id[48], b[200];
	int line, i;
	for (line = 0; line < 3; line++) {
		size_t l = 0;
		int any = 0;
		for (i = 0; i < 20; i++) {
			int idx = line * 20 + i, slot = gt_fr_slot(base, set, idx);
			if (slot >= 0 && g_gc.fr[slot].used) {
				l += (size_t)snprintf(b + l, sizeof(b) - l, "%s%u", i ? "," : "", g_gc.fr[slot].nk);
				any = 1;
			} else {
				l += (size_t)snprintf(b + l, sizeof(b) - l, "%s-", i ? "," : "");
			}
		}
		if (!any)
			continue;
		snprintf(id, sizeof(id), "trace.frame.%s.ser.%c%d", api, set ? 'p' : 's', line + 1);
		gt_q(3, "INFO", id, "v=%s", b);
	}
}

static void gt_mb1(char *out, size_t cap, int64_t bytes)
{
	double mb = (double)bytes / 1048576.0;
	snprintf(out, cap, "%.1f", mb < 0 ? 0.0 : mb);
}

struct gt_fc {
	uint64_t cnt;
	uint64_t v;
};
static int gt_cmp_fc(const void *x, const void *y)
{
	const struct gt_fc *a = x, *b = y;
	return a->cnt < b->cnt ? 1 : (a->cnt > b->cnt ? -1 : 0);
}

static void gt_format_api(const char *an, int api, const struct gt_g0c_api *r)
{
	char id[48], b1[48], b2[24], nm[40], top[120];
	struct gt_fs all, steady, pipe, setup;
	const struct gt_apist *S = &g_gc.ap[api];
	uint32_t i;
	int slot;
	int64_t lend_n = S->live_end_n, lend_b = S->live_end_bytes;
	if (!r->ran)
		return;
	if (!lend_n && !lend_b && __atomic_load_n(&g_gc.api, __ATOMIC_RELAXED) == api) {
		lend_n = S->live_n;
		lend_b = S->live_bytes;
	}
	gt_fs_collect(&all, api, 0, 0);
	gt_fs_collect(&steady, api, 0, 5);
	gt_fs_collect(&pipe, api, 1, 5);
	gt_fs_collect(&setup, api, 2, 0);
	setup.n = 0;
	slot = gt_fr_slot(api, 2, 0);
	if (slot >= 0 && g_gc.fr[slot].used)
		setup.p[setup.n++] = &g_gc.fr[slot];
	snprintf(id, sizeof(id), "trace.g0c.%s", an);
	snprintf(b1, sizeof(b1), "%s%s", r->reason[0] ? " reason=" : "", r->reason);
	if (api == 0) {
		gt_q(0, r->ok ? "PASS" : "FAIL", id, "result=%s ver=%s target=%s ok=%d readback=%s csum=%08x draws=%d%s", r->ok ? "ok" : "fail", r->ver[0] ? r->ver : "na",
		     r->target[0] ? r->target : "na", r->frames_ok, r->readback == 1 ? "ok" : (r->readback == 2 ? "bad" : "na"), r->csum, r->draws, b1);
		gt_q(1, "INFO", id, "frames=60+60 setup_ms=%ld run_ms=%ld uploads=%d", r->setup_ms, r->run_ms, r->uploads);
	} else {
		gt_q(0, r->ok ? "PASS" : "FAIL", id, "result=%s dev=%s api=%s target=%s ok=%d readback=%s csum=%08x draws=%d%s", r->ok ? "ok" : "fail", r->ver[0] ? r->ver : "na",
		     r->vkapi[0] ? r->vkapi : "na", r->target[0] ? r->target : "na", r->frames_ok, r->readback == 1 ? "ok" : (r->readback == 2 ? "bad" : "na"), r->csum, r->draws, b1);
		gt_q(1, "INFO", id, "frames=60+60 setup_ms=%ld run_ms=%ld ahb_proxy=%s devext=%s", r->setup_ms, r->run_ms, r->proxy[0] ? r->proxy : "na", r->devext[0] ? r->devext : "none");
	}
	if (all.n)
		gt_fs_line(an, "all", &all);
	if (steady.n)
		gt_fs_line(an, "steady", &steady);
	if (pipe.n)
		gt_fs_line(an, "pipe", &pipe);
	/* first：sync 套第 0..4 帧 */
	{
		char a[100], c[100];
		size_t la = 0, lc = 0;
		for (i = 0; i < 5; i++) {
			int s2 = gt_fr_slot(api, 0, (int)i);
			if (s2 >= 0 && g_gc.fr[s2].used) {
				la += (size_t)snprintf(a + la, sizeof(a) - la, "%s%u", i ? "," : "", g_gc.fr[s2].nk);
				lc += (size_t)snprintf(c + lc, sizeof(c) - lc, "%s%u", i ? "," : "", gt_fr_nf(&g_gc.fr[s2]));
			} else {
				la += (size_t)snprintf(a + la, sizeof(a) - la, "%s-", i ? "," : "");
				lc += (size_t)snprintf(c + lc, sizeof(c) - lc, "%s-", i ? "," : "");
			}
		}
		snprintf(id, sizeof(id), "trace.frame.%s.first", an);
		gt_q(1, "INFO", id, "nk=%s nf=%s", a, c);
	}
	snprintf(id, sizeof(id), "trace.frame.%s.hist", an);
	if (steady.n)
		gt_fs_hist(id, "steady", &steady);
	snprintf(id, sizeof(id), "trace.frame.%s.hist2", an);
	if (pipe.n)
		gt_fs_hist(id, "pipe", &pipe);
	/* setup：第一帧之前的整段 */
	if (setup.n) {
		const struct gt_frame *f = setup.p[0];
		struct gt_nrtot t[GT_KNR];
		uint32_t nt = 0, j;
		size_t l = 0;
		unsigned nr, sz;
		for (nr = 0; nr < GT_KNR; nr++)
			if (f->nr[nr]) {
				t[nt].nr = nr;
				t[nt].tot = f->nr[nr];
				nt++;
			}
		if (nt > 1)
			qsort(t, nt, sizeof(t[0]), gt_cmp_nrtot);
		top[0] = 0;
		for (j = 0; j < nt && j < 3; j++) {
			gt_kgsl_nr_name(t[j].nr, nm, sizeof(nm), &sz);
			l += (size_t)snprintf(top + l, sizeof(top) - l, "%s%s:%llu", j ? "," : "", nm, (unsigned long long)t[j].tot);
		}
		if (!l)
			snprintf(top, sizeof(top), "none");
		snprintf(id, sizeof(id), "trace.frame.%s.setup", an);
		gt_q(1, "INFO", id, "nk=%u nf=%u alloc=%u import=%u free=%u ms=%u.%u top=%s", f->nk, gt_fr_nf(f), f->bo_alloc, f->bo_import, f->bo_free, f->ms10 / 10, f->ms10 % 10, top);
	}
	gt_fs_ser(an, 0, api);
	gt_fs_ser(an, 1, api);
	gt_fs_cmds(an, "cmd", "steady", &steady, 16);
	gt_fs_cmds(an, "cmdp", "pipe", &pipe, 8);
	gt_fs_cls(an, &steady);
	/* perf：PERFCOUNTER_GET/PUT 全程次数 + 稳态里有没有 */
	{
		uint32_t in_steady = 0;
		for (i = 0; i < steady.n; i++)
			in_steady += steady.p[i]->nr[0x38] + steady.p[i]->nr[0x39];
		snprintf(id, sizeof(id), "trace.frame.%s.perf", an);
		gt_q(2, "INFO", id, "get=%u put=%u in_steady=%u err=%u", S->perf_get, S->perf_put, in_steady, S->perf_err);
	}
	/* BO */
	{
		uint32_t sa50, sa95, samx, sam, sf50, sfx, si50;
		uint32_t sz[GT_BO_SIZES], ns = S->nsz > GT_BO_SIZES ? GT_BO_SIZES : S->nsz, q;
		struct gt_fc fc[GT_NFLAGS];
		uint32_t nfc = 0;
		size_t l = 0;
		char fl[120];
		gt_fs_stat(&steady, GF_BOA, &sa50, &sa95, &samx, &sam);
		gt_fs_stat(&steady, GF_BOF, &sf50, &sfx, &sfx, &sam);
		gt_fs_stat(&steady, GF_BOI, &si50, &sfx, &sfx, &sam);
		gt_mb1(b1, sizeof(b1), S->live_max_bytes);
		gt_mb1(b2, sizeof(b2), lend_b);
		snprintf(id, sizeof(id), "bo.sum.%s", an);
		gt_q(1, "INFO", id, "alloc=%u import=%u free=%u info=%u alloc_fail=%u live_max_n=%lld live_max_mb=%s live_end_n=%lld live_end_mb=%s import_live_max=%lld", S->bo_alloc, S->bo_import,
		     S->bo_free, S->bo_info, S->alloc_fail, (long long)S->live_max_n, b1, (long long)lend_n, b2, (long long)S->imp_live_max);
		gt_q(1, "INFO", id, "steady_alloc_p50=%u steady_alloc_p95=%u steady_alloc_max=%u steady_free_p50=%u steady_import_p50=%u", sa50, sa95, samx, sf50, si50);
		memcpy(sz, S->sz_kb, ns * sizeof(sz[0]));
		gt_vec_sort(sz, ns);
		gt_mb1(b1, sizeof(b1), (int64_t)S->max_size);
		gt_mb1(b2, sizeof(b2), (int64_t)S->total_bytes);
		snprintf(id, sizeof(id), "bo.size.%s", an);
		gt_q(1, "INFO", id, "b4k=%u b64k=%u b1m=%u b16m=%u bmax=%u max_mb=%s p50_kb=%u p95_kb=%u total_mb=%s buckets=le4k,le64k,le1m,le16m,gt16m", S->bucket[0], S->bucket[1], S->bucket[2],
		     S->bucket[3], S->bucket[4], b1, gt_nrank(sz, ns, 50), gt_nrank(sz, ns, 95), b2);
		for (q = 0; q < GT_NFLAGS; q++)
			if (__atomic_load_n(&S->flag_st[q], __ATOMIC_ACQUIRE) == 1) {
				fc[nfc].cnt = S->flag_n[q];
				fc[nfc].v = S->flag_v[q];
				nfc++;
			}
		if (nfc > 1)
			qsort(fc, nfc, sizeof(fc[0]), gt_cmp_fc);
		fl[0] = 0;
		for (q = 0; q < nfc && q < 3; q++)
			l += (size_t)snprintf(fl + l, sizeof(fl) - l, "%s0x%016llx:%llu", q ? "," : "", (unsigned long long)fc[q].v, (unsigned long long)fc[q].cnt);
		if (!l)
			snprintf(fl, sizeof(fl), "none");
		snprintf(id, sizeof(id), "bo.flags.%s", an);
		gt_q(2, "INFO", id, "top=%s n_distinct=%s%u", fl, S->flag_distinct >= GT_NFLAGS ? ">=" : "", S->flag_distinct >= GT_NFLAGS ? (unsigned)GT_NFLAGS : S->flag_distinct);
	}
	/* 上下文 / 同步 */
	{
		char cf[80];
		size_t l = 0;
		uint32_t q, nf = S->ctx_nflags > GT_NCTXF ? GT_NCTXF : S->ctx_nflags;
		cf[0] = 0;
		for (q = 0; q < nf; q++)
			l += (size_t)snprintf(cf + l, sizeof(cf) - l, "%s0x%08x", q ? "," : "", S->ctx_flags[q]);
		if (!l)
			snprintf(cf, sizeof(cf), "none");
		snprintf(id, sizeof(id), "ctx.sum.%s", an);
		gt_q(1, "INFO", id, "ctx_create=%u ctx_destroy=%u ctx_live_max=%u ctx_flags=%s gpucmd=%u gpucmd_try=%u numcmds_max=%u numobjs_max=%u numsyncs_max=%u", S->ctx_create, S->ctx_destroy,
		     S->ctx_live_max, cf, S->gpucmd, S->gpucmd_try, S->numcmds_max, S->numobjs_max, S->numsyncs_max);
		snprintf(b1, sizeof(b1), "%u.%u", (unsigned)(S->waitts_max_ns / 1000000ULL), (unsigned)((S->waitts_max_ns / 100000ULL) % 10));
		gt_q(1, "INFO", id, "syncsrc_create=%u timeline_create=%u timeline_wait=%u fence_fd_out=%u ts_event=%u waitts=%u waitts_to_max_ms=%s perf_get=%u perf_put=%u", S->syncsrc, S->tl_create,
		     S->tl_wait, S->fence_out, S->ts_event, S->waitts, b1, S->perf_get, S->perf_put);
	}
}

static uint32_t gt_g0c_tids(void)
{
	return g_gt.ntid;
}

/* 把 G0C 追踪结果排进行队列（Vulkan 枚举的 vk.* 行在此之前已由协调线程排好）。只调一次。 */
static void gt_format_g0c(const struct gt_g0c_rep *r)
{
	char b1[24], b2[24], tmp[64];
	uint32_t c50, c99, i;
	gt_slot_fix_meta();
	gt_calib_stats(&c50, &c99);
	snprintf(tmp, sizeof(tmp), "%s%s", r->reason[0] ? " reason=" : "", r->reason);
	if (r->sig[0]) {
		size_t l = strlen(tmp);
		snprintf(tmp + l, sizeof(tmp) - l, " signal=%s", r->sig);
	}
	gt_q(0, r->proc_ok && r->filt_ok && !r->reason[0] ? "PASS" : "FAIL", "trace.g0c.run", "proc=%s filt=%s kgsl_calls=%u total_calls=%u threads=%u dur_ms=%ld%s", r->proc_ok ? "ok" : "fail",
	     r->filt_ok ? "ok" : "fail", g_gt.ctr_kgsl, g_gt.ctr_total, g_gt.ntid, r->dur_ms, tmp);
	gt_format_api("gl", 0, &r->api[0]);
	gt_format_api("vk", 1, &r->api[1]);
	{
		uint32_t app_total = g_gt.app_total;
		snprintf(b1, sizeof(b1), "%u", gt_g0c_tids());
		gt_q(1, "INFO", "trace.g0c.cover",
		     "events=%u dropped=%u slot_overflow=%u tslot_overflow=%u outside=%u outside_gpu=%u appfilter=%u tids=%s rss_hwm_mb=%u mem_cap_mb=%d mem_cap_hit=%d fr_overflow=%u bo_overflow=%u free_unknown=%u",
		     g_gt.ring_n > GT_RING ? (uint32_t)GT_RING : g_gt.ring_n, g_gt.ev_dropped, g_gt.slot_overflow, gt_tslot_overflow, g_gc.outside, g_gc.outside_gpu, app_total, b1, r->rss_hwm_mb,
		     GT_MEMCAP_MB, g_gc.mem_cap ? 1 : 0, g_gc.fr_overflow, g_gc.bo_overflow, g_gc.free_unknown);
	}
	snprintf(b1, sizeof(b1), "%llu", (unsigned long long)gt_hpct(g_gt.kgsl_hist, 50));
	snprintf(b2, sizeof(b2), "%u", c50);
	gt_q(1, "INFO", "trace.g0c.cost", "trap_p50_ns=%s trap_p99_ns=%u svc_p50_ns=%s calib_n=%u basis=getppid_min_path via=%s hist_err=12pct", b2, c99, b1, g_gt.calib_n, g_gt.via_prctl ? "prctl" : "seccomp");
	/* N 的口径：离屏帧、不经 BufferQueue / 合成器；Vulkan 实例 / 物理设备枚举发生在 seccomp 过滤器安装之前（没有 TSYNC），那部分 kgsl 调用不在追踪里。N 因此是下界 */
	gt_q(1, "INFO", "trace.g0c.def", "frame_def=offscreen_no_present_no_bufferqueue setup_untraced=vk_inst_pd_enum n_basis=lower_bound");
	for (i = 0; i < GT_NAPP; i++)
		if (g_gt.app_nr[i])
			gt_q(2, "INFO", "trace.g0c.appfilter", "nr=%u n=%u", g_gt.app_nr[i] - 1, g_gt.app_n[i]);
}

#endif /* GPUTRACE_CORE_H */
