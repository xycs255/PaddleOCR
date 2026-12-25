/*
 * Guest test program for the co-hosted fast paths: rewritten libc svc sites
 * (cohost_svc), fork children that map their memory on demand (cohost_lazy,
 * cohost_around), batched TLB work (um_tlb_batch), borrowers cloned from a
 * template (cohost_tmpl) and the wait/poll knobs (cohost_park_us,
 * um_idle_poll_us, cohost_prewake). It checks that a program cannot tell the
 * difference, then measures what the switches are for.
 *
 * Nothing here depends on the switches: every check states what arm64 Linux
 * does, so the program must also pass in safe mode (cohost off) and on any
 * other Linux, which is how its own logic is tested (check-cohost-speed.sh
 * runs it natively on x86-64, without the arm64-only parts).
 *
 *   /cohost-speed [seconds of stress, default 10] [nospeed] [check name...]
 *
 * From the App: vm.cohost_selftest=/cohost-speed or /cohost-speed,0,fork-maps.
 * vinit starts it before it mounts anything, so /proc may be missing (a
 * private one is mounted and removed again) and so may /dev/zero.
 *
 * Output, one line per check:
 *   cohost-speed: <name>: ok | WRONG <what> | skipped <why>
 *   cohost-speed: note: <name>: ...	nothing wrong, worth knowing
 *   SPEED <item> <ns>			median of batches
 *   SPEED-STAT <line>			/proc/cohost, svc/lazy/tlb_mmaps/tmpl/park/spawn
 *   cohost-speed: N checks, M failed	always the last line
 * Exit status 42 when every check passed, 43 otherwise.
 *
 * Processes: the program itself only supervises (it must be able to say that
 * everything else hangs); its child runs the checks, each in a child of its
 * own with a time limit, so a crash or a hang costs one check and is named.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <ctype.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <setjmp.h>
#include <spawn.h>
#include <time.h>
#include <pthread.h>
#include <elf.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/time.h>
#include <sys/ucontext.h>
#include <sys/uio.h>
#include <sys/user.h>
#include <sys/wait.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/seccomp.h>
#ifdef __x86_64__
#include <x86intrin.h>
#endif

#define PG		4096UL
#define PGW		(PG / sizeof(unsigned long))	/* words in a page */
#define NOPID		0x3ffffff	/* above any pid_max: ESRCH */
#ifdef __aarch64__
#define NOSYS		250		/* in the table, never assigned */
#else
#define NOSYS		600
#endif
#define CHECK_LIMIT_S	25		/* one check, before it counts as hung */
#define EXIT_OK		42
#define EXIT_BAD	43

#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT	21
#endif
#ifndef SEGV_MAPERR
#define SEGV_MAPERR	1
#define SEGV_ACCERR	2
#endif
#ifndef SECCOMP_RET_KILL_PROCESS
#define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif
#ifndef SECCOMP_FILTER_FLAG_TSYNC
#define SECCOMP_FILTER_FLAG_TSYNC 1
#endif

typedef unsigned long ul;

/* ---- what the supervisor, the runner and the checks share ---- */

struct slot {			/* one check running */
	char msg[240], note[240];
	const char *volatile step;	/* same binary, never exec'd: pointers hold */
	volatile int failed;
	volatile pid_t pgid;		/* the process group running it, 0: none */
};

#define NSLOT 8
static struct shared {
	struct slot slot[NSLOT];
	volatile int checks, bad;
	const char *volatile now;	/* the check under way */
	volatile int all_done;
} *sh;
static struct slot *S;		/* this process's */

#define STEP(s) ((void) (S->step = (s)))

/* the first failure of a check is the one reported, whichever thread or process saw it */
static int fail(const char *fmt, ...)
{
	va_list ap;

	if (__atomic_exchange_n(&S->failed, 1, __ATOMIC_ACQ_REL))
		return 1;
	va_start(ap, fmt);
	vsnprintf(S->msg, sizeof(S->msg), fmt, ap);
	va_end(ap);
	return 1;
}

static int skip(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(S->msg, sizeof(S->msg), fmt, ap);
	va_end(ap);
	return 2;
}

static void note(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(S->note, sizeof(S->note), fmt, ap);
	va_end(ap);
}

/* ---- small helpers ---- */

static int quick;		/* under stress: a quarter of the usual time */
static int ncpu = 1;
static int has_svc;		/* cohost_svc is on */
static char self[256];		/* for exec */
static char proc_root[64] = "/proc";
static int proc_mine;

static long now_ns(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000L + t.tv_nsec;
}

static long now_ms(void)
{
	return now_ns() / 1000000;
}

/* a loop's end: checks run for a time, not a count, so a slow kernel does fewer rounds */
static long until(int ms)
{
	return now_ms() + (quick ? ms / 4 + 1 : ms);
}

static void ms_sleep(int ms)
{
	struct timespec d = { ms / 1000, ms % 1000 * 1000000L };

	while (nanosleep(&d, &d) && errno == EINTR)
		;
}

static unsigned int rnd(unsigned int *s)
{
	*s ^= *s << 13;
	*s ^= *s >> 17;
	*s ^= *s << 5;
	return *s;
}

static pid_t raw_tid(void)
{
	return syscall(SYS_gettid);
}

static void *map_anon(size_t n)
{
	void *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);

	return p == MAP_FAILED ? NULL : p;
}

static void *map_shared(size_t n)
{
	void *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);

	return p == MAP_FAILED ? NULL : p;
}

/* -2: no such child */
static int wait_status(pid_t pid)
{
	int st;
	pid_t r;

	while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
		;
	return r == pid ? st : -2;
}

/* 0 when the child exited with want; the child's own fail(), if any, came first */
static int wait_exit(pid_t pid, int want, const char *what)
{
	int st;

	if (pid < 0)
		return fail("%s: fork: %s", what, strerror(errno));
	st = wait_status(pid);
	if (st == -2)
		return fail("%s: wait: %s", what, strerror(errno));
	if (WIFEXITED(st) && WEXITSTATUS(st) == want)
		return 0;
	if (WIFSIGNALED(st))
		return fail("%s: child died of signal %d", what, WTERMSIG(st));
	return fail("%s: child exited %d, want %d", what, WEXITSTATUS(st), want);
}

static int put1(int fd)
{
	return write(fd, "x", 1) == 1 ? 0 : fail("pipe write: %s", strerror(errno));
}

static int get1(int fd)
{
	char c;
	ssize_t r;

	while ((r = read(fd, &c, 1)) < 0 && errno == EINTR)
		;
	return r == 1 ? 0 : fail("pipe read %ld: %s", (long) r, strerror(errno));
}

/* what a new process must be, however its host process came to be */
static int child_ident(pid_t parent)
{
	pid_t p = syscall(SYS_getpid), t = raw_tid();

	if (p != t)
		return fail("fork child: pid %d but tid %d", p, t);
	if (p == parent || getpid() != p || gettid() != t)
		return fail("fork child: pid %d, libc says pid %d tid %d (parent %d)", p,
			    getpid(), gettid(), parent);
	if (getppid() != parent)
		return fail("fork child: getppid %d, parent is %d", getppid(), parent);
	return 0;
}

/* ---- where code may be: a saved pc anywhere else shows the kernel's own ---- */

extern char __executable_start[], etext[];
static ul vdso;

static int in_text(ul pc)
{
	return pc >= (ul) __executable_start && pc < (ul) etext;
}

/* the vDSO has clock_gettime and, on arm64, the signal return trampoline */
static int in_code(ul pc)
{
	return in_text(pc) || (vdso && pc >= vdso && pc < vdso + 4 * PG);
}

#ifdef __aarch64__
#define SVC_WORD	0xd4000001U
#define UC_PC(uc)	((uc)->uc_mcontext.pc)
#define UC_RET(uc)	((uc)->uc_mcontext.regs[0])
#define R_PC(r)		((r)->pc)
#define R_RET(r)	((r)->regs[0])
#define SYSCALL_LEN	4
#else
#define UC_PC(uc)	((uc)->uc_mcontext.gregs[REG_RIP])
#define UC_RET(uc)	((uc)->uc_mcontext.gregs[REG_RAX])
#define R_PC(r)		((r)->rip)
#define R_RET(r)	((r)->rax)
#define SYSCALL_LEN	2
#endif

#ifdef __aarch64__
static unsigned int *ppid_svc;	/* the svc in libc's getppid() */
#endif

/* ---- assembly ---- */

long sp_seterr(long e);
__attribute__((used, noinline)) long sp_seterr(long e)
{
	errno = (int) e;
	return -1;
}

long sp_ppid14(void);			/* Android 14 libc's stub shape */
long sp_tid14(void);
long sp_pgid14(long pid);
long sp_read14(int fd, void *buf, size_t n);
extern char sp_read14_svc[];
long sp_loop(void);			/* getppid() for ever, until a handler moves the pc */
extern char sp_loop_end[], sp_out[];
long pk_ppid(void);			/* alone on its page: gets poked */
extern char pk_page[], pk_end[];
long hk_a14(long pid);			/* getpgid(), on a page that gets hooked */
long hk_a14_bti(long pid);
long hk_ndk(long pid);
extern char hk_page[];

#ifdef __aarch64__
/*
 * The NDK's bionic (the libc of this program) has "mov x8; svc; cmn; b.hs;
 * ret"; the libc.so of Android 14 has a cneg before the branch. Both are
 * tested: libc's own stubs, and these.
 */
asm(".text\n"
    ".macro STUB14 name, nr\n"
    "\t.p2align 4\n\t.globl \\name\n\t.type \\name, %function\n\\name:\n"
    "\thint #34\n\tmov x8, #\\nr\n"
    "\t.globl \\name\\()_svc\n\\name\\()_svc:\n\tsvc #0\n"
    "\tcmn x0, #4096\n\tcneg x0, x0, hi\n\tb.hi sp_seterr\n\tret\n"
    "\t.size \\name, .-\\name\n\t.endm\n"
    "\tSTUB14 sp_ppid14, 173\n\tSTUB14 sp_tid14, 178\n"
    "\tSTUB14 sp_pgid14, 155\n\tSTUB14 sp_read14, 63\n"
    "\t.p2align 4\n\t.globl sp_loop\nsp_loop:\n"
    "1:\tmov x8, #173\n\tsvc #0\n\tb 1b\n"
    "\t.globl sp_loop_end\nsp_loop_end:\n\tbrk #1\n"
    "\t.globl sp_out\nsp_out:\n\tret\n"
    /* a page of its own */
    "\t.p2align 12\n\t.globl pk_page\npk_page:\n"
    "\t.globl pk_ppid\npk_ppid:\n\tmov x8, #173\n\tsvc #0\n"
    "\tcmn x0, #4096\n\tcneg x0, x0, hi\n\tb.hi 2f\n\tret\n"
    "2:\tmov x0, #-1\n\tret\n"
    "\t.globl pk_end\npk_end:\n"
    /* the three shapes a libc has, on another */
    "\t.p2align 12\n\t.globl hk_page\nhk_page:\n"
    "\t.globl hk_a14\n\t.type hk_a14, %function\nhk_a14:\n"
    "\tmov x8, #155\n\tsvc #0\n\tcmn x0, #4096\n\tcneg x0, x0, hi\n\tb.hi sp_seterr\n\tret\n"
    "\t.size hk_a14, .-hk_a14\n"
    "\t.p2align 4\n\t.globl hk_a14_bti\n\t.type hk_a14_bti, %function\nhk_a14_bti:\n\thint #34\n"
    "\tmov x8, #155\n\tsvc #0\n\tcmn x0, #4096\n\tcneg x0, x0, hi\n\tb.hi sp_seterr\n\tret\n"
    "\t.size hk_a14_bti, .-hk_a14_bti\n"
    "\t.p2align 4\n\t.globl hk_ndk\n\t.type hk_ndk, %function\nhk_ndk:\n"
    "\tmov x8, #155\n\tsvc #0\n\tcmn x0, #4095\n\tb.hs 3f\n\tret\n"
    "\t.size hk_ndk, .-hk_ndk\n"
    "3:\tneg x0, x0\n\tb sp_seterr\n\t.p2align 12\n");
#define PK_ORIG	0xd4000001d28015a8UL	/* mov x8, #173; svc #0 */
#define PK_POKE	0xd65f03c052800120UL	/* mov w0, #9; ret */
#define PK_VAL	9
#else
asm(".text\n\t.p2align 4\n"
    "\t.globl sp_read14\nsp_read14:\n\txorl %eax, %eax\n"
    "\t.globl sp_read14_svc\nsp_read14_svc:\n\tsyscall\n\tret\n"
    "\t.globl sp_loop\nsp_loop:\n1:\tmovl $110, %eax\n\tsyscall\n\tjmp 1b\n"
    "\t.globl sp_loop_end\nsp_loop_end:\n\tint3\n"
    "\t.globl sp_out\nsp_out:\n\tret\n"
    "\t.p2align 12\n\t.globl pk_page\npk_page:\n"
    "\t.globl pk_ppid\npk_ppid:\n\tmovl $110, %eax\n\tsyscall\n\tret\n"
    "\t.globl pk_end\npk_end:\n\t.p2align 12\n");
#define PK_ORIG	0xc3050f0000006eb8UL
#define PK_POKE	0xc3909000000027b8UL	/* mov $39, %eax; nop; nop; ret */
#define PK_VAL	39
#endif

#ifdef __aarch64__
/*
 * rg_call(out, fn, a): loads x19-x28 and d8-d15 with known values, calls
 * fn(a[0..5]) and stores them, sp, x29 and TPIDR_EL0 as they are after it.
 *
 * rg_inline(in, out): every register from *in, one svc in the middle of
 * other code (not a stub: the instruction after it is a store), every
 * register to *out. The kernel's rule for this one is stricter: only x0
 * changes; compilers keep values in x1-x17 and v0-v31 across an svc.
 *
 * sp_tlscall(fn, tp), sp_spcall(fn, sp): call the stub fn with TPIDR_EL0
 * or sp set to something else.
 */
#define PAT_X	0x5a19000000000000UL
#define PAT_D	0x3c08000000000000UL

struct rg {
	ul x[10], d[8], sp, fp, tp, tp0, ret;
};

struct full {
	ul x[31], nzcv;
	__uint128_t v[32];
};

long rg_call(struct rg *out, void *fn, const long *a);
long rg_inline(const struct full *in, struct full *out);
long sp_tlscall(void *fn, ul tp);
long sp_spcall(void *fn, ul sp);

#define ALLV "0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, " \
	     "21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31"

asm(".text\n\t.p2align 4\n\t.globl rg_call\nrg_call:\n"
    "\tstp x29, x30, [sp, #-192]!\n\tmov x29, sp\n"
    "\tstp x19, x20, [sp, #16]\n\tstp x21, x22, [sp, #32]\n\tstp x23, x24, [sp, #48]\n"
    "\tstp x25, x26, [sp, #64]\n\tstp x27, x28, [sp, #80]\n"
    "\tstp d8, d9, [sp, #96]\n\tstp d10, d11, [sp, #112]\n"
    "\tstp d12, d13, [sp, #128]\n\tstp d14, d15, [sp, #144]\n"
    "\tmrs x9, tpidr_el0\n\tstp x0, x9, [sp, #160]\n"
    "\tmov x9, x1\n\tmov x10, x2\n"
    "\tmovz x11, #0x3c08, lsl #48\n"
    "\t.irp n, 8, 9, 10, 11, 12, 13, 14, 15\n\tadd x12, x11, #\\n\n\tfmov d\\n, x12\n\t.endr\n"
    "\tmovz x11, #0x5a19, lsl #48\n"
    "\t.irp n, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28\n\tadd x\\n, x11, #\\n\n\t.endr\n"
    "\tldp x0, x1, [x10]\n\tldp x2, x3, [x10, #16]\n\tldp x4, x5, [x10, #32]\n"
    "\tblr x9\n"
    "\tldr x9, [sp, #160]\n"
    "\tstp x19, x20, [x9]\n\tstp x21, x22, [x9, #16]\n\tstp x23, x24, [x9, #32]\n"
    "\tstp x25, x26, [x9, #48]\n\tstp x27, x28, [x9, #64]\n"
    "\tstp d8, d9, [x9, #80]\n\tstp d10, d11, [x9, #96]\n"
    "\tstp d12, d13, [x9, #112]\n\tstp d14, d15, [x9, #128]\n"
    "\tmov x10, sp\n\tstp x10, x29, [x9, #144]\n"
    "\tmrs x10, tpidr_el0\n\tldr x11, [sp, #168]\n\tstp x10, x11, [x9, #160]\n"
    "\tstr x0, [x9, #176]\n"
    "\tldp x19, x20, [sp, #16]\n\tldp x21, x22, [sp, #32]\n\tldp x23, x24, [sp, #48]\n"
    "\tldp x25, x26, [sp, #64]\n\tldp x27, x28, [sp, #80]\n"
    "\tldp d8, d9, [sp, #96]\n\tldp d10, d11, [sp, #112]\n"
    "\tldp d12, d13, [sp, #128]\n\tldp d14, d15, [sp, #144]\n"
    "\tldp x29, x30, [sp], #192\n\tret\n"

    "\t.globl rg_inline\nrg_inline:\n"
    "\tstp x29, x30, [sp, #-192]!\n"
    "\tstp x19, x20, [sp, #16]\n\tstp x21, x22, [sp, #32]\n\tstp x23, x24, [sp, #48]\n"
    "\tstp x25, x26, [sp, #64]\n\tstp x27, x28, [sp, #80]\n"
    "\tstp d8, d9, [sp, #96]\n\tstp d10, d11, [sp, #112]\n"
    "\tstp d12, d13, [sp, #128]\n\tstp d14, d15, [sp, #144]\n"
    "\tstr x1, [sp, #160]\n"
    "\tldr x2, [x0, #248]\n\tmsr nzcv, x2\n\tadd x2, x0, #256\n"
    "\t.irp n, " ALLV "\n\tldr q\\n, [x2, #(\\n * 16)]\n\t.endr\n"
    "\tldp x29, x30, [x0, #232]\n\tldp x27, x28, [x0, #216]\n\tldp x25, x26, [x0, #200]\n"
    "\tldp x23, x24, [x0, #184]\n\tldp x21, x22, [x0, #168]\n\tldp x19, x20, [x0, #152]\n"
    "\tldp x17, x18, [x0, #136]\n\tldp x15, x16, [x0, #120]\n\tldp x13, x14, [x0, #104]\n"
    "\tldp x11, x12, [x0, #88]\n\tldp x9, x10, [x0, #72]\n\tldp x7, x8, [x0, #56]\n"
    "\tldp x5, x6, [x0, #40]\n\tldp x3, x4, [x0, #24]\n\tldp x1, x2, [x0, #8]\n"
    "\tldr x0, [x0]\n"
    "\tsvc #0\n"
    "\tstp x0, x1, [sp, #168]\n\tldr x0, [sp, #160]\n"
    "\tstp x2, x3, [x0, #16]\n\tstp x4, x5, [x0, #32]\n\tstp x6, x7, [x0, #48]\n"
    "\tstp x8, x9, [x0, #64]\n\tstp x10, x11, [x0, #80]\n\tstp x12, x13, [x0, #96]\n"
    "\tstp x14, x15, [x0, #112]\n\tstp x16, x17, [x0, #128]\n\tstp x18, x19, [x0, #144]\n"
    "\tstp x20, x21, [x0, #160]\n\tstp x22, x23, [x0, #176]\n\tstp x24, x25, [x0, #192]\n"
    "\tstp x26, x27, [x0, #208]\n\tstp x28, x29, [x0, #224]\n"
    "\tmrs x2, nzcv\n\tstp x30, x2, [x0, #240]\n"
    "\tldp x2, x3, [sp, #168]\n\tstp x2, x3, [x0]\n\tadd x2, x0, #256\n"
    "\t.irp n, " ALLV "\n\tstr q\\n, [x2, #(\\n * 16)]\n\t.endr\n"
    "\tldr x0, [sp, #168]\n"
    "\tldp x19, x20, [sp, #16]\n\tldp x21, x22, [sp, #32]\n\tldp x23, x24, [sp, #48]\n"
    "\tldp x25, x26, [sp, #64]\n\tldp x27, x28, [sp, #80]\n"
    "\tldp d8, d9, [sp, #96]\n\tldp d10, d11, [sp, #112]\n"
    "\tldp d12, d13, [sp, #128]\n\tldp d14, d15, [sp, #144]\n"
    "\tldp x29, x30, [sp], #192\n\tret\n"

    "\t.globl sp_tlscall\nsp_tlscall:\n"
    "\tstp x29, x30, [sp, #-32]!\n\tmov x29, sp\n\tstr x19, [sp, #16]\n"
    "\tmrs x19, tpidr_el0\n\tmsr tpidr_el0, x1\n\tblr x0\n\tmsr tpidr_el0, x19\n"
    "\tldr x19, [sp, #16]\n\tldp x29, x30, [sp], #32\n\tret\n"

    "\t.globl sp_spcall\nsp_spcall:\n"
    "\tstp x29, x30, [sp, #-32]!\n\tmov x29, sp\n\tstr x19, [sp, #16]\n"
    "\tmov x19, sp\n\tmov sp, x1\n\tblr x0\n\tmov sp, x19\n"
    "\tldr x19, [sp, #16]\n\tldp x29, x30, [sp], #32\n\tret\n");

static ul my_tp(void)
{
	ul tp;

	asm volatile("mrs %0, tpidr_el0" : "=r" (tp));
	return tp;
}

/* one call of fn(a...) through rg_call(); 0 when every register it must keep is kept */
static int rg_check(const char *what, void *fn, const long *a, long want)
{
	struct rg r;
	int i;

	memset(&r, 0, sizeof(r));
	rg_call(&r, fn, a);
	if ((long) (int) r.ret != want)
		return fail("%s returned %#lx, want %#lx", what, (long) r.ret, want);
	for (i = 0; i < 10; i++)
		if (r.x[i] != PAT_X + 19 + i)
			return fail("%s: x%d is %#lx after the call, was %#lx", what, 19 + i, r.x[i],
				    PAT_X + 19 + i);
	for (i = 0; i < 8; i++)
		if (r.d[i] != PAT_D + 8 + i)
			return fail("%s: d%d is %#lx after the call, was %#lx", what, 8 + i, r.d[i],
				    PAT_D + 8 + i);
	if (r.sp != r.fp)
		return fail("%s: sp is %#lx after the call, was %#lx", what, r.sp, r.fp);
	if (r.tp != r.tp0)
		return fail("%s: TPIDR_EL0 is %#lx after the call, was %#lx", what, r.tp, r.tp0);
	return 0;
}

static int rg_inline_check(unsigned int salt, long nr, long want, int *nzcv_lost)
{
	struct full in, out;
	long r;
	ul x18;
	int i;

	for (i = 0; i < 31; i++)
		in.x[i] = 0x1111000000000000UL * (i & 7) + ((ul) salt << 8) + i;
	for (i = 0; i < 32; i++)
		in.v[i] = ((__uint128_t) (0x7600000000000000UL + salt) << 64) | (0x67000000UL + i);
	asm volatile("mov %0, x18" : "=r" (x18));
	in.x[18] = x18;		/* the platform's: may be a shadow stack a handler uses */
	in.x[8] = nr;
	in.nzcv = (ul) (salt & 15) << 28;
	r = rg_inline(&in, &out);
	if (r != want)
		return fail("inline svc %ld returned %#lx, want %#lx", nr, r, want);
	for (i = 1; i < 31; i++)
		if (out.x[i] != in.x[i])
			return fail("inline svc %ld: x%d is %#lx after it, was %#lx", nr, i, out.x[i],
				    in.x[i]);
	for (i = 0; i < 32; i++)
		if (out.v[i] != in.v[i])
			return fail("inline svc %ld: v%d is %#lx:%#lx after it, was %#lx:%#lx", nr, i,
				    (ul) (out.v[i] >> 64), (ul) out.v[i], (ul) (in.v[i] >> 64),
				    (ul) in.v[i]);
	if (out.nzcv != in.nzcv)
		(*nzcv_lost)++;
	return 0;
}
#endif

/* the calls every thread, handler and child makes: right values, right errno, own identity */
static int calls_ok(const char *who, pid_t ppid, pid_t tid)
{
	long r;
	int e;

	r = getppid();
	if (r != ppid)
		return fail("%s: getppid() returned %ld, want %d", who, r, ppid);
	r = raw_tid();
	if (r != tid)
		return fail("%s: gettid returned %ld, this is thread %d", who, r, tid);
	errno = 1234;
	r = getpgid(NOPID);
	e = errno;
	if (r != -1 || e != ESRCH)
		return fail("%s: getpgid(no such pid) returned %ld errno %d", who, r, e);
	errno = 1234;
	r = getsid(0);
	e = errno;
	if (r < 0 || e != 1234)
		return fail("%s: getsid(0) returned %ld and set errno %d", who, r, e);
	return 0;
}

/* ---- syscalls ---- */

static int c_sys_values(void)
{
	long end = until(400), r, n = 0;
	pid_t me = getpid(), pp = getppid(), pg = getpgid(0);
	char buf[16];
	int p[2], e;

	if (pipe(p))
		return fail("pipe: %s", strerror(errno));
#define WANT(call, ret, err) do {						\
		errno = 1234;							\
		r = (call);							\
		e = errno;							\
		if (r != (long) (ret) || e != (err))				\
			return fail(#call " returned %ld errno %d, want %ld errno %d (call %ld)", \
				    r, e, (long) (ret), (err), n);		\
	} while (0)
	do {
		int k;

		for (k = 0; k < 50; k++, n++) {
			WANT(syscall(SYS_getpid), me, 1234);
			WANT(getppid(), pp, 1234);
			WANT(getpgid(0), pg, 1234);
			WANT(close(-1), -1, EBADF);
			WANT(read(-1, buf, 1), -1, EBADF);
			WANT(lseek(p[0], 0, SEEK_CUR), -1, ESPIPE);
			WANT(kill(NOPID, 0), -1, ESRCH);
			WANT(syscall(NOSYS), -1, ENOSYS);
			WANT(write(p[1], "0123456789", 10), 10, 1234);
			WANT(read(p[0], buf, sizeof(buf)), 10, 1234);
			if (memcmp(buf, "0123456789", 10))
				return fail("a pipe gave back other bytes (call %ld)", n);
			WANT(read(p[0], NULL, 0), 0, 1234);
			WANT(munmap((void *) 1, PG), -1, EINVAL);
			WANT((long) mmap(NULL, 0, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0), -1,
			     EINVAL);
			WANT(sched_yield(), 0, 1234);
		}
	} while (now_ms() < end || n < 1000);
	/*
	 * Past the end of the table. arch/um's handle_syscall() leaves x0
	 * alone for such a number (no switch involved: it did so before all of
	 * them), so this is reported, not failed.
	 */
	errno = 0;
	r = syscall(600, 0x777);
	if (r != -1 || errno != ENOSYS)
		note("syscall 600 returned %#lx errno %d, not ENOSYS: numbers past the table return "
		     "their first argument", r, errno);
	return 0;
}

static int c_sys_args(void)
{
	const off_t big = 5L << 30;		/* past 32 bits */
	long end = until(300);
	ul v, w = 0;
	int fd = syscall(SYS_memfd_create, "args", 0), k = 0, word = 0;
	char *fix = map_anon(4 * PG), *p, *q;
	struct iovec l, m;
	long r;

	if (fd < 0 || !fix || ftruncate(fd, big + 64 * PG))
		return fail("setup: %s", strerror(errno));
	do {
		off_t off = big + k % 64 * PG;

		v = 0xabcd0000UL + k;
		if (pwrite(fd, &v, sizeof(v), off + 24) != sizeof(v) ||
		    pread(fd, &w, sizeof(w), off + 24) != sizeof(w) || w != v)
			return fail("pwrite/pread at %ld: wrote %#lx read %#lx: %s", (long) off + 24, v, w,
				    strerror(errno));
		/* all six: address, length, protection, flags, descriptor, offset */
		p = mmap(fix + PG, 2 * PG, PROT_READ, MAP_SHARED | MAP_FIXED, fd, off);
		if (p != fix + PG)
			return fail("mmap(%p, fixed) returned %p: %s", (void *) (fix + PG), (void *) p,
				    strerror(errno));
		if (*(ul *) (p + 24) != v)
			return fail("mmap at offset %ld shows %#lx, want %#lx", (long) off,
				    *(ul *) (p + 24), v);
		q = mmap(NULL, PG, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, off);
		if (q == MAP_FAILED || *(ul *) (q + 24) != v)
			return fail("private mmap at offset %ld: %p", (long) off, (void *) q);
		munmap(q, PG);
		/* the sixth argument alone decides these */
		r = syscall(SYS_futex, &word, FUTEX_WAKE_BITSET, 1, NULL, NULL, 0);
		if (r != -1 || errno != EINVAL)
			return fail("futex wake with bitset (6th argument) 0 returned %ld errno %d", r,
				    errno);
		r = syscall(SYS_futex, &word, FUTEX_WAKE_BITSET, 1, NULL, NULL, 1);
		if (r != 0)
			return fail("futex wake with bitset 1 returned %ld errno %d", r, errno);
		l.iov_base = &w;
		m.iov_base = &v;
		l.iov_len = m.iov_len = sizeof(v);
		w = 0;
		r = syscall(SYS_process_vm_readv, getpid(), &l, 1UL, &m, 1UL, 0UL);
		if (r != sizeof(v) ? errno != ENOSYS : w != v)
			return fail("process_vm_readv returned %ld errno %d, read %#lx", r, errno, w);
		r = syscall(SYS_process_vm_readv, getpid(), &l, 1UL, &m, 1UL, 1UL);
		if (r != -1 || (errno != EINVAL && errno != ENOSYS))
			return fail("process_vm_readv with flags (6th argument) 1 returned %ld errno %d",
				    r, errno);
		k++;
	} while (now_ms() < end || k < 200);
	return 0;
}

#ifdef __aarch64__
static int c_regs(void)
{
	long end = until(500), n = 0;
	const long none[6] = { 0 }, bad[6] = { NOPID }, rd[6] = { -1, 0, 1 }, sc[6] = { SYS_getppid };
	long pp = getppid();
	int lost = 0;

	/* libc's stubs, the Android 14 shape, syscall(), failing calls, an svc in other code */
	do {
		if (rg_check("getppid()", getppid, none, pp) ||
		    rg_check("getpgid(no such pid)", getpgid, bad, -1) ||
		    rg_check("read(-1)", read, rd, -1) ||
		    rg_check("syscall(getppid)", syscall, sc, pp) ||
		    rg_check("sched_yield()", sched_yield, none, 0) ||
		    rg_check("the Android 14 stub for getppid", sp_ppid14, none, pp) ||
		    rg_check("the Android 14 stub for getpgid(no such pid)", sp_pgid14, bad, -1) ||
		    rg_inline_check(n, SYS_getppid, pp, &lost) ||
		    rg_inline_check(n, SYS_sched_yield, 0, &lost) ||
		    rg_inline_check(n, NOSYS, -ENOSYS, &lost))
			return 1;
		n++;
	} while (now_ms() < end || n < 1000);
	if (lost)
		note("NZCV not kept across %d of %ld inline svcs (real arm64 keeps it)", lost, 3 * n);
	return 0;
}

/* odd but legal: TPIDR_EL0 and sp belong to the program, the kernel must not use them as its own */
static ul volatile tp_other;
static volatile int tp_stop;

static void *tp_thread(void *arg)
{
	(void) arg;
	tp_other = my_tp();
	while (!tp_stop)
		ms_sleep(1);
	return NULL;
}

static int c_tls_swap(void)
{
	long end = until(200), r, tid = raw_tid(), pp = getppid();
	char *none = mmap(NULL, 4 * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	sigset_t all, old;
	pthread_t t;
	int k = 0, bad = 0;

	if (pthread_create(&t, NULL, tp_thread, NULL))
		return fail("pthread_create: %s", strerror(errno));
	while (!tp_other)
		sched_yield();
	sigfillset(&all);
	sigprocmask(SIG_BLOCK, &all, &old);
	/* the Android 14 stubs and getppid() touch neither TLS nor the stack unless they fail */
	do {
		STEP("another thread's TPIDR_EL0");
		r = sp_tlscall(sp_tid14, tp_other);
		if (r != tid)
			bad = fail("gettid with another thread's TPIDR_EL0 returned %ld, want %ld", r, tid);
		STEP("TPIDR_EL0 0");
		r = sp_tlscall(sp_tid14, 0);
		if (r != tid && !bad)
			bad = fail("gettid with TPIDR_EL0 0 returned %ld, want %ld", r, tid);
		r = sp_tlscall(getppid, 0x1238);
		if (r != pp && !bad)
			bad = fail("getppid with TPIDR_EL0 0x1238 returned %ld, want %ld", r, pp);
		STEP("sp on an unmapped page");
		r = sp_spcall(getppid, (ul) none + 2 * PG);
		if (r != pp && !bad)
			bad = fail("getppid with sp on a PROT_NONE page returned %ld, want %ld", r, pp);
		r = sp_spcall(sp_tid14, 0x40);
		if (r != tid && !bad)
			bad = fail("gettid with sp 0x40 returned %ld, want %ld", r, tid);
		k++;
	} while (!bad && (now_ms() < end || k < 300));
	sigprocmask(SIG_SETMASK, &old, NULL);
	tp_stop = 1;
	pthread_join(t, NULL);
	return bad;
}
#endif

/* ---- threads ---- */

static __thread volatile long t_mine = -1;
static volatile int th_stop;

static void *th_calls(void *arg)
{
	long id = (long) arg, end = until(500);
	pid_t tid = gettid(), pp = getppid();
	int err = 0, k;

	if (t_mine != -1)
		return (void *) (long) fail("a new thread's __thread variable is %ld", t_mine);
	t_mine = id;
	do {
		for (k = 0; k < 50 && !err; k++) {
			err = calls_ok("thread", pp, tid);
			if (!err && t_mine != id)
				err = fail("thread %ld reads __thread %ld", id, t_mine);
		}
	} while (!err && now_ms() < end);
	return (void *) (long) err;
}

static int c_threads(void)
{
	pthread_t t[8];
	void *r;
	long i;
	int bad = 0;

	for (i = 0; i < 8; i++)
		if (pthread_create(&t[i], NULL, th_calls, (void *) i))
			return fail("pthread_create: %s", strerror(errno));
	for (i = 0; i < 8; i++)
		if (pthread_join(t[i], &r) || r)
			bad = fail("thread %ld failed", i);
	return bad || t_mine != -1 ? fail("the main thread's __thread changed") : 0;
}

/*
 * Threads made and gone as fast as they come: their pthread blocks, stacks
 * and TLS addresses are used again at once by the next one, so anything the
 * kernel keeps by address would give a thread its dead predecessor's identity.
 */
#define CLAIMS 65536
static int claim[CLAIMS];
static int volatile ch_done, ch_bad;

static void *ch_thread(void *arg)
{
	long id = (long) arg;
	pid_t tid = raw_tid(), pp = getppid(), zero = 0;
	int *c = &claim[(unsigned int) tid % CLAIMS], k, mine, err = 0;

	mine = __atomic_compare_exchange_n(c, &zero, tid, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE);
	if (!mine && zero == tid)
		err = fail("two live threads are both told tid %d", tid);
	if (!err && tid != gettid())
		err = fail("gettid says %d, libc's gettid() %d", tid, gettid());
	if (!err && t_mine != -1)
		err = fail("a new thread's __thread variable is %ld", t_mine);
	t_mine = id;
	for (k = 0; k < 8 && !err; k++) {
		err = calls_ok("new thread", pp, tid);
		if (!err && t_mine != id)
			err = fail("new thread %ld reads __thread %ld", id, t_mine);
		if (k == 3)
			sched_yield();
	}
	if (mine)
		__atomic_store_n(c, 0, __ATOMIC_RELEASE);
	if (err)
		ch_bad = 1;
	__atomic_add_fetch(&ch_done, 1, __ATOMIC_ACQ_REL);
	return NULL;
}

static int c_thread_churn(void)
{
	long end = until(900), n = 0;
	pthread_attr_t det, joi;
	pthread_t t[4];
	int i;

	pthread_attr_init(&joi);
	pthread_attr_setstacksize(&joi, 64 << 10);
	pthread_attr_init(&det);
	pthread_attr_setstacksize(&det, 64 << 10);
	pthread_attr_setdetachstate(&det, PTHREAD_CREATE_DETACHED);
	do {
		for (i = 0; i < 4; i++)
			if (pthread_create(&t[i], i & 1 ? &det : &joi, ch_thread, (void *) (n + i)))
				return fail("pthread_create %ld: %s", n + i, strerror(errno));
		for (i = 0; i < 4; i += 2)
			pthread_join(t[i], NULL);
		n += 4;
		while (n - __atomic_load_n(&ch_done, __ATOMIC_ACQUIRE) > 12)
			sched_yield();		/* the detached ones */
	} while (!ch_bad && now_ms() < end);
	STEP("detached threads still to finish");
	while (__atomic_load_n(&ch_done, __ATOMIC_ACQUIRE) != n)
		sched_yield();
	if (!quick)
		note("%ld threads", n);
	return ch_bad ? 1 : calls_ok("the main thread", getppid(), getpid());
}

/* threads in every kind of call when the process goes */
static int eg_pipe[2], eg_word;

static void *eg_thread(void *arg)
{
	struct timespec d = { 5, 0 }, s = { 0, 100000 };
	char c;

	switch ((long) arg % 6) {
	case 0:
	case 1:
		for (;;)
			getppid();
	case 2:
		(void) !read(eg_pipe[0], &c, 1);
		break;
	case 3:
		syscall(SYS_futex, &eg_word, FUTEX_WAIT_PRIVATE, 0, &d, NULL, 0);
		break;
	case 4:
		for (;;)
			nanosleep(&s, NULL);
	case 5:
		for (;;)
			munmap(mmap(NULL, 8 * PG, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0),
			       8 * PG);
	}
	return NULL;
}

static void *eg_exit(void *arg)
{
	usleep((long) arg);
	_exit(7);
	return NULL;
}

static int c_exit_group(void)
{
	long end = until(500), i;
	unsigned int seed = getpid();
	int round = 0, st;

	if (pipe(eg_pipe))
		return fail("pipe: %s", strerror(errno));
	do {
		int how = round % 3, us = rnd(&seed) % 3000;
		pid_t pid = fork();

		if (pid == 0) {
			pthread_t t;

			for (i = 0; i < 6; i++)
				if (pthread_create(&t, NULL, eg_thread, (void *) i))
					_exit(3);
			if (how == 1 && pthread_create(&t, NULL, eg_exit, (void *) (long) us))
				_exit(3);
			usleep(how ? 10000000 : us);
			_exit(7);
		}
		STEP(how == 0 ? "exit_group by the main thread" :
		     how == 1 ? "exit_group by another thread" : "SIGKILL from outside");
		if (how < 2) {
			if (wait_exit(pid, 7, S->step))
				return 1;
			continue;
		}
		usleep(us);
		if (pid > 0)
			kill(pid, SIGKILL);
		st = wait_status(pid);
		if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGKILL)
			return fail("a killed process has wait status %#x", st);
	} while (++round < 6 || now_ms() < end);
	return 0;
}

/* ---- signals ---- */

static volatile int sg_hits, sg_syserr;
static volatile ul sg_badpc;
static pid_t sg_ppid;

/* what a handler may do to the interrupted code's registers: anything */
static void clobber(void)
{
#ifdef __aarch64__
	asm volatile("movi v0.16b, #0xee\n\tmovi v1.16b, #0xee\n\tmovi v7.16b, #0xee\n\t"
		     "movi v16.16b, #0xee\n\tmovi v31.16b, #0xee\n\tmov x9, #-1\n\tmov x16, #-1\n\t"
		     "mov x17, #-1\n\tcmp x9, #0"
		     : : : "v0", "v1", "v7", "v16", "v31", "x9", "x16", "x17", "cc");
#endif
}

static void on_count(int sig, siginfo_t *si, void *ucv)
{
	ul pc = UC_PC((ucontext_t *) ucv);
	int e = errno;

	(void) sig;
	(void) si;
	if (!in_code(pc))
		sg_badpc = pc;
	if (getppid() != sg_ppid)
		sg_syserr = 1;
	clobber();
	sg_hits++;
	errno = e;
}

static void handle(int sig, void (*fn)(int, siginfo_t *, void *), int flags)
{
	struct sigaction sa;

	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = fn;
	sa.sa_flags = SA_SIGINFO | flags;
	sigaction(sig, &sa, NULL);
}

/* one round of the interrupted loop: every call's result and registers */
static int sg_round(long n)
{
#ifdef __aarch64__
	const long none[6] = { 0 }, bad[6] = { NOPID };
	int lost = 0;

	if (rg_check("interrupted getppid()", getppid, none, sg_ppid) ||
	    rg_check("interrupted getpgid(no such pid)", getpgid, bad, -1) ||
	    rg_check("interrupted Android 14 stub", sp_ppid14, none, sg_ppid) ||
	    rg_inline_check(n, SYS_getppid, sg_ppid, &lost))
		return 1;
#endif
	(void) n;
	return calls_ok("interrupted thread", sg_ppid, gettid());
}

static int sg_verdict(const char *who)
{
	if (sg_badpc)
		return fail("%s: the handler's ucontext has pc %#lx, not in the program", who, sg_badpc);
	if (sg_syserr)
		return fail("%s: getppid() in the handler was wrong", who);
	return 0;
}

static int c_sig_timer(void)
{
	struct itimerval it = { { 0, 1000 }, { 0, 1000 } }, off = { { 0, 0 }, { 0, 0 } };
	struct itimerspec its = { { 0, 700000 }, { 0, 700000 } };
	struct sigevent ev;
	timer_t tm;
	long end, n = 0;
	int h1;

	sg_ppid = getppid();
	handle(SIGALRM, on_count, SA_RESTART);
	handle(SIGRTMIN + 3, on_count, SA_RESTART);
	STEP("setitimer");
	end = until(350);
	setitimer(ITIMER_REAL, &it, NULL);
	while (now_ms() < end || (!sg_hits && now_ms() < end + 3000))
		if (sg_round(n++))
			return 1;
	setitimer(ITIMER_REAL, &off, NULL);
	h1 = sg_hits;
	if (!h1)
		return fail("a 1 ms setitimer never fired");
	if (sg_verdict("setitimer"))
		return 1;
	STEP("timer_create");
	memset(&ev, 0, sizeof(ev));
	ev.sigev_notify = SIGEV_SIGNAL;
	ev.sigev_signo = SIGRTMIN + 3;
	if (timer_create(CLOCK_MONOTONIC, &ev, &tm) || timer_settime(tm, 0, &its, NULL))
		return fail("timer_create: %s", strerror(errno));
	end = until(350);
	while (now_ms() < end || (sg_hits == h1 && now_ms() < end + 3000))
		if (sg_round(n++))
			return 1;
	timer_delete(tm);
	if (sg_hits == h1)
		return fail("a 0.7 ms timer never fired");
	return sg_verdict("timer");
}

static volatile int tk_stop, tk_sent;
static volatile pid_t tk_target;

/* one signal at a time: the next only once the last was handled, so none may be lost */
static void *tk_thread(void *arg)
{
	(void) arg;
	while (!tk_stop) {
		if (sg_hits != tk_sent) {
			sched_yield();
			continue;
		}
		tk_sent++;
		if (syscall(SYS_tgkill, getpid(), tk_target, SIGUSR1)) {
			fail("tgkill: %s", strerror(errno));
			break;
		}
	}
	return NULL;
}

static int c_sig_tgkill(void)
{
	long end = until(500), n = 0;
	pthread_t t;
	int bad = 0;

	sg_ppid = getppid();
	handle(SIGUSR1, on_count, 0);
	tk_target = raw_tid();
	if (pthread_create(&t, NULL, tk_thread, NULL))
		return fail("pthread_create: %s", strerror(errno));
	while (!bad && (now_ms() < end || (sg_hits < 20 && now_ms() < end + 5000)))
		bad = sg_round(n++);
	tk_stop = 1;
	pthread_join(t, NULL);
	getppid();			/* the last one is delivered at the latest here */
	if (bad || sg_verdict("tgkill"))
		return 1;
	if (sg_hits != tk_sent)
		return fail("%d signals sent to this thread, %d handled", tk_sent, sg_hits);
	if (sg_hits < 20)
		return fail("only %d signals got through", sg_hits);
	return 0;
}

static char ns_log[64];
static volatile int ns_n, ns_again;

static void ns_add(char c)
{
	if (ns_n < 60)
		ns_log[ns_n++] = c;
}

static void on_nest(int sig, siginfo_t *si, void *ucv)
{
	if (!in_code(UC_PC((ucontext_t *) ucv)))
		sg_badpc = UC_PC((ucontext_t *) ucv);
	(void) si;
	if (sig == SIGUSR1) {
		ns_add('a');
		if (!ns_again) {
			ns_again = 1;
			raise(SIGUSR1);		/* blocked while its handler runs */
			raise(SIGUSR2);
		}
		ns_add('A');
	} else if (sig == SIGUSR2) {
		ns_add('b');
		raise(SIGTERM);
		ns_add('B');
	} else {
		ns_add('c');
		if (getppid() != sg_ppid)
			sg_syserr = 1;
		ns_add('C');
	}
}

static int c_sig_nested(void)
{
	static char alt[65536];
	stack_t ss = { .ss_sp = alt, .ss_size = sizeof(alt) };
	long end = until(150), n = 0;
	sigset_t m;

	sg_ppid = getppid();
	handle(SIGUSR1, on_nest, 0);
	handle(SIGUSR2, on_nest, SA_ONSTACK);
	handle(SIGTERM, on_nest, SA_ONSTACK);
	sigaltstack(&ss, NULL);
	do {
		memset(ns_log, 0, sizeof(ns_log));
		ns_n = ns_again = 0;
		raise(SIGUSR1);
		if (strcmp(ns_log, "abcCBAaA"))
			return fail("nested handlers ran as %s, want abcCBAaA", ns_log);
		sigprocmask(SIG_SETMASK, NULL, &m);
		if (sigismember(&m, SIGUSR1) || sigismember(&m, SIGUSR2) || sigismember(&m, SIGTERM))
			return fail("a signal stayed blocked after nested handlers");
		if (sg_round(n))
			return 1;
	} while (++n < 50 || now_ms() < end);
	return sg_verdict("nested");
}

/* the frame of a signal that found the thread blocked in sp_read14(fr_fd, ...) */
static volatile int fr_fd, fr_restart, fr_eintr, fr_edit;
static volatile long fr_bad;
static volatile ul fr_badpc;

static void on_frame(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = ucv;
	ul pc = UC_PC(uc), svc = (ul) sp_read14_svc;
	int e = errno;

	(void) sig;
	(void) si;
	sg_hits++;
	if (!in_code(pc))
		sg_badpc = pc;
	if (pc == svc + SYSCALL_LEN && (long) UC_RET(uc) == -EINTR) {
		fr_eintr++;
		if (fr_edit)
			UC_RET(uc) = 77;	/* the call returns this instead */
	} else if (pc == svc) {
		/* about to be made (again): its arguments must be back */
		fr_restart++;
#ifdef __aarch64__
		if ((int) uc->uc_mcontext.regs[0] != fr_fd || uc->uc_mcontext.regs[8] != SYS_read)
			fr_bad = uc->uc_mcontext.regs[0] ? (long) uc->uc_mcontext.regs[0] : -1;
#endif
	} else if (pc > svc && pc < svc + SYSCALL_LEN) {
		fr_badpc = pc;
	}
	clobber();
	errno = e;
}

/* sends SIGUSR1 every 2 ms; after max of them (0: never) lets the blocked call finish */
struct pest {
	pthread_t t;
	pid_t target;
	int max, fd;
	int *word;
	volatile int stop;
};

static void *pest_thread(void *arg)
{
	struct pest *p = arg;
	int sent = 0;

	while (!p->stop) {
		ms_sleep(2);
		if (p->stop)
			break;
		syscall(SYS_tgkill, getpid(), p->target, SIGUSR1);
		if (++sent != p->max)
			continue;
		if (p->word) {
			__atomic_store_n(p->word, 1, __ATOMIC_RELEASE);
			syscall(SYS_futex, p->word, FUTEX_WAKE_PRIVATE, 1, NULL, NULL, 0);
		} else {
			put1(p->fd);
		}
		break;
	}
	return NULL;
}

static int pest_start(struct pest *p, int max, int fd, int *word)
{
	memset(p, 0, sizeof(*p));
	p->target = raw_tid();
	p->max = max;
	p->fd = fd;
	p->word = word;
	return pthread_create(&p->t, NULL, pest_thread, p) ? fail("pthread_create") : 0;
}

static void pest_stop(struct pest *p)
{
	p->stop = 1;
	pthread_join(p->t, NULL);
}

static int c_sig_restart(void)
{
	struct timespec req = { 5, 0 }, rem;
	struct pollfd pf;
	struct pest ps;
	int p[2], word, r, e, k, h;
	long t0, left;
	char c;

	if (pipe(p))
		return fail("pipe: %s", strerror(errno));
	fr_fd = p[0];
	pf.fd = p[0];
	pf.events = POLLIN;

	STEP("read with SA_RESTART");
	handle(SIGUSR1, on_frame, SA_RESTART);
	for (k = 0; k < 20 && (k < 3 || !fr_restart); k++) {
		h = sg_hits;
		if (pest_start(&ps, 4, p[1], NULL))
			return 1;
		r = k & 1 ? read(p[0], &c, 1) : (int) sp_read14(p[0], &c, 1);
		e = errno;
		pest_stop(&ps);
		if (r != 1 || sg_hits == h)
			return fail("SA_RESTART: read returned %d errno %d after %d signals", r, e,
				    sg_hits - h);
	}
	if (fr_bad)
		return fail("SA_RESTART: the handler's frame has x0 %#lx, not the read's descriptor %d",
			    fr_bad, fr_fd);
	if (!fr_restart)
		return fail("SA_RESTART: no handler's frame had the pc back on the svc");
	STEP("futex wait with SA_RESTART");
	for (k = 0; k < 3; k++) {
		word = 0;
		if (pest_start(&ps, 4, -1, &word))
			return 1;
		r = syscall(SYS_futex, &word, FUTEX_WAIT_PRIVATE, 0, NULL, NULL, 0);
		e = errno;
		h = __atomic_load_n(&word, __ATOMIC_ACQUIRE);
		pest_stop(&ps);
		if ((r && e != EAGAIN) || !h)
			return fail("SA_RESTART: futex wait returned %d errno %d, word %d", r, e, h);
	}
	STEP("poll with SA_RESTART");
	if (pest_start(&ps, 0, -1, NULL))
		return 1;
	r = poll(&pf, 1, 5000);
	e = errno;
	pest_stop(&ps);
	if (r != -1 || e != EINTR)
		return fail("SA_RESTART: poll returned %d errno %d, want EINTR all the same", r, e);

	handle(SIGUSR1, on_frame, 0);
	STEP("read without SA_RESTART");
	for (k = 0; k < 4; k++) {
		h = fr_eintr;
		if (pest_start(&ps, 0, -1, NULL))
			return 1;
		errno = 0;
		r = k & 1 ? read(p[0], &c, 1) : (int) sp_read14(p[0], &c, 1);
		e = errno;
		pest_stop(&ps);
#ifndef __aarch64__
		if (!(k & 1) && r == -EINTR) {	/* this one has no errno here */
			r = -1;
			e = EINTR;
		}
#endif
		if (r != -1 || e != EINTR)
			return fail("no SA_RESTART: read returned %d errno %d, want EINTR", r, e);
		if (!(k & 1) && fr_eintr == h)
			return fail("read returned EINTR, but no handler's frame had it");
	}
	STEP("futex wait without SA_RESTART");
	word = 0;
	if (pest_start(&ps, 0, -1, NULL))
		return 1;
	r = syscall(SYS_futex, &word, FUTEX_WAIT_PRIVATE, 0, NULL, NULL, 0);
	e = errno;
	pest_stop(&ps);
	if (r != -1 || e != EINTR)
		return fail("no SA_RESTART: futex wait returned %d errno %d, want EINTR", r, e);
	STEP("nanosleep");
	for (k = 0; k < 2; k++) {
		handle(SIGUSR1, on_frame, k ? SA_RESTART : 0);
		if (pest_start(&ps, 0, -1, NULL))
			return 1;
		rem.tv_sec = rem.tv_nsec = -1;
		t0 = now_ns();
		r = nanosleep(&req, &rem);
		e = errno;
		t0 = now_ns() - t0;
		pest_stop(&ps);
		left = rem.tv_sec * 1000000000L + rem.tv_nsec;
		if (r != -1 || e != EINTR || left <= 0 || left > 5000000000L ||
		    left + t0 < 4999000000L)
			return fail("an interrupted 5 s nanosleep returned %d errno %d after %ld us, "
				    "%ld us left", r, e, t0 / 1000, left / 1000);
	}
	if (fr_badpc)
		return fail("a handler's frame has pc %#lx, inside an instruction", fr_badpc);
	return sg_verdict("restart");
}

static char *as_lo, *as_hi;
static volatile int as_bad;

static void on_alt(int sig, siginfo_t *si, void *ucv)
{
	stack_t ss;
	char here;

	(void) si;
	if (&here < as_lo || &here >= as_hi)
		as_bad = 1;
	sigaltstack(NULL, &ss);
	if (!(ss.ss_flags & SS_ONSTACK))
		as_bad = 2;
	if (((ucontext_t *) ucv)->uc_stack.ss_sp != as_lo)
		as_bad = 3;
	on_count(sig, si, ucv);
}

static int c_sig_altstack(void)
{
	struct itimerval it = { { 0, 1000 }, { 0, 1000 } }, off = { { 0, 0 }, { 0, 0 } };
	stack_t ss = { .ss_size = 65536 };
	long end = until(200), n = 0;

	sg_ppid = getppid();
	/* never touched before the first signal: the kernel's own write makes its pages */
	as_lo = map_anon(ss.ss_size);
	as_hi = as_lo + ss.ss_size;
	ss.ss_sp = as_lo;
	if (!as_lo || sigaltstack(&ss, NULL))
		return fail("sigaltstack: %s", strerror(errno));
	handle(SIGALRM, on_alt, SA_ONSTACK | SA_RESTART);
	setitimer(ITIMER_REAL, &it, NULL);
	while (now_ms() < end || (!sg_hits && now_ms() < end + 3000))
		if (sg_round(n++))
			return 1;
	setitimer(ITIMER_REAL, &off, NULL);
	if (!sg_hits)
		return fail("a 1 ms setitimer never fired");
	if (as_bad)
		return fail(as_bad == 1 ? "the handler did not run on the alternate stack" :
			    as_bad == 2 ? "sigaltstack() in the handler lacks SS_ONSTACK" :
			    "uc_stack is not the alternate stack");
	return sg_verdict("sigaltstack");
}

static sigjmp_buf lj_buf;
static volatile int lj_armed, lj_stop;

static void on_jump(int sig, siginfo_t *si, void *ucv)
{
	(void) sig;
	(void) si;
	if (!in_code(UC_PC((ucontext_t *) ucv)))
		sg_badpc = UC_PC((ucontext_t *) ucv);
	if (!lj_armed)
		return;
	lj_armed = 0;
	siglongjmp(lj_buf, 1);
}

static void *lj_thread(void *arg)
{
	(void) arg;
	while (!lj_stop) {
		if (lj_armed)
			syscall(SYS_tgkill, getpid(), tk_target, SIGUSR1);
		sched_yield();
	}
	return NULL;
}

static int c_sig_longjmp(void)
{
	volatile long end = until(400);
	volatile int k = 0;
	int bad = 0, p[2];
	sigset_t m;
	pthread_t t;
	char c;

	if (pipe(p))
		return fail("pipe: %s", strerror(errno));
	sg_ppid = getppid();
	tk_target = raw_tid();
	handle(SIGUSR1, on_jump, 0);
	if (pthread_create(&t, NULL, lj_thread, NULL))
		return fail("pthread_create: %s", strerror(errno));
	while (!bad && (now_ms() < end || k < 50)) {
		if (!sigsetjmp(lj_buf, 1)) {
			lj_armed = 1;
			switch (k % 3) {
			case 0:			/* out of a stub */
				while (getppid() == sg_ppid)
					;
				break;
			case 1:			/* out of a blocked call */
				for (;;)
					sp_read14(p[0], &c, 1);
			default:		/* out of syscall(), a failing call in between */
				while (raw_tid() == tk_target && getpgid(NOPID) == -1)
					;
			}
			bad = fail("a call returned a wrong value while signals were sent");
			break;
		}
		k++;
		sigprocmask(SIG_SETMASK, NULL, &m);
		if (sigismember(&m, SIGUSR1))
			bad = fail("SIGUSR1 still blocked after siglongjmp %d", k);
		else
			bad = sg_round(k);
	}
	lj_armed = 0;
	lj_stop = 1;
	pthread_join(t, NULL);
	return bad || sg_verdict("siglongjmp");
}

static volatile int ed_done;

static void on_edit(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = ucv;
	ul pc = UC_PC(uc);

	(void) sig;
	(void) si;
	if (!in_code(pc))
		sg_badpc = pc;
	if (pc >= (ul) sp_loop && pc < (ul) sp_loop_end) {
		UC_PC(uc) = (ul) sp_out;
		UC_RET(uc) = 0x1234567;
		ed_done++;
	}
}

static int c_sig_edit(void)
{
	struct itimerval it = { { 0, 500 }, { 0, 500 } }, off = { { 0, 0 }, { 0, 0 } };
	long end = until(250), n = 0, r;
	struct pest ps;
	int p[2], k;
	char c;

	sg_ppid = getppid();
	STEP("a handler that moves the pc out of a loop of svcs");
	handle(SIGALRM, on_edit, SA_RESTART);
	setitimer(ITIMER_REAL, &it, NULL);
	do {
		r = sp_loop();
		if (r != 0x1234567)
			return fail("the handler set x0 to 0x1234567, the code went on with %#lx", r);
		if (sg_round(n))
			return 1;
	} while (++n < 20 || now_ms() < end);
	setitimer(ITIMER_REAL, &off, NULL);
	if (ed_done != n)
		return fail("%ld loops left, but %d by the handler", n, ed_done);
	STEP("a handler that changes an interrupted read's result");
	if (pipe(p))
		return fail("pipe: %s", strerror(errno));
	fr_fd = p[0];
	fr_edit = 1;
	handle(SIGUSR1, on_frame, 0);
	for (k = 0; k < 5; k++) {
		if (pest_start(&ps, 0, -1, NULL))
			return 1;
		r = sp_read14(p[0], &c, 1);
		pest_stop(&ps);
		if (r != 77)
			return fail("the handler set the read's result to 77, it returned %ld", r);
	}
	return sg_verdict("edited frame");
}

/* ---- faults ---- */

static __thread sigjmp_buf jb;
static __thread volatile int jb_sig, jb_code, jb_armed;
static __thread void *volatile jb_addr;

/* every check has this one from its start; a fault nobody asked for ends the check, with its place */
static void on_fault(int sig, siginfo_t *si, void *uc)
{
	if (!jb_armed) {
		fail("unexpected signal %d code %d, address %p, pc %#lx%s%s", sig, si->si_code, si->si_addr,
		     (ul) UC_PC((ucontext_t *) uc), S->step ? ": " : "", S->step ? S->step : "");
		_exit(1);
	}
	jb_armed = 0;
	jb_sig = sig;
	jb_addr = si->si_addr;
	jb_code = si->si_code;
	siglongjmp(jb, 1);
}

static void catch_faults(void)
{
	handle(SIGSEGV, on_fault, SA_NODEFER);
	handle(SIGBUS, on_fault, SA_NODEFER);
	handle(SIGILL, on_fault, SA_NODEFER);
	handle(SIGTRAP, on_fault, SA_NODEFER);
}

/* 1: the access went through */
static int try_read(volatile ul *p, ul *v)
{
	jb_sig = 0;
	if (sigsetjmp(jb, 0))
		return 0;
	jb_armed = 1;
	*v = *p;
	jb_armed = 0;
	return 1;
}

static int try_write(volatile ul *p, ul v)
{
	jb_sig = 0;
	if (sigsetjmp(jb, 0))
		return 0;
	jb_armed = 1;
	*p = v;
	jb_armed = 0;
	return 1;
}

static int want_fault(const char *what, void *p, int write, int code)
{
	ul v = 0;

	if (write ? try_write(p, 0x666) : try_read(p, &v))
		return fail("%s: a %s went through (%#lx)", what, write ? "write" : "read", v);
	if (jb_sig != SIGSEGV || jb_addr != p || jb_code != code)
		return fail("%s: signal %d code %d address %p, want SIGSEGV code %d address %p", what,
			    jb_sig, jb_code, jb_addr, code, p);
	return 0;
}

/* ---- fork ---- */

static ul pat(ul seed, ul page)
{
	return (seed << 32) + page * 0x9e37 + 1;
}

static void fill(ul *p, ul n, ul seed)
{
	ul i;

	for (i = 0; i < n; i++)
		p[i * PGW] = p[i * PGW + PGW - 1] = pat(seed, i);
}

static ul gcd(ul a, ul b)
{
	while (b) {
		ul t = a % b;

		a = b;
		b = t;
	}
	return a;
}

/* in an order no fault-around or read-ahead helps with; seed 0: must be zero */
static int verify(const char *what, volatile ul *p, ul n, ul seed)
{
	ul step = n * 5 / 8 + 1, i, k, want;

	while (gcd(step, n) != 1)		/* or some pages would never be looked at */
		step++;
	for (i = 0, k = n / 3; i < n; i++, k = (k + step) % n) {
		want = seed ? pat(seed, k) : 0;
		if (p[k * PGW] != want || p[k * PGW + PGW - 1] != want)
			return fail("%s: page %lu of %lu reads %#lx ... %#lx, want %#lx", what, k, n,
				    p[k * PGW], p[k * PGW + PGW - 1], want);
	}
	return 0;
}

#define FM_PAGES 512
static ul fm_bss[8 * PGW];

/* copy-on-write both ways; other threads of the parent run on meanwhile */
static int fork_mem_round(int round)
{
	ul seed = 10 + round * 4, *m = map_anon(FM_PAGES * PG), *heap = malloc(PG), local = seed;
	int go[2], back[2], bad = 0;
	pid_t me = getpid(), pid;
	ul i;

	if (!m || !heap || pipe(go) || pipe(back))
		return fail("setup: %s", strerror(errno));
	fill(m, FM_PAGES, seed);
	fill(fm_bss, 8, seed);
	heap[3] = seed;
	pid = fork();
	if (pid == 0) {
		close(go[1]);			/* so that a peer's death ends a read */
		close(back[0]);
		if (child_ident(me))
			_exit(1);
		get1(go[0]);			/* the parent has written half of it by now */
		if (local != seed || heap[3] != seed)
			_exit(fail("child: stack %lu heap %lu, want %lu", local, heap[3], seed));
		if (verify("child, memory of before the fork", m, FM_PAGES, seed) ||
		    verify("child, bss", fm_bss, 8, seed))
			_exit(1);
		fill(m, FM_PAGES, seed + 1);
		fill(fm_bss, 8, seed + 1);
		heap[3] = local = seed + 1;
		put1(back[1]);
		get1(go[0]);			/* the parent has written the other half */
		if (verify("child, its own writes", m, FM_PAGES, seed + 1) ||
		    calls_ok("fork child", me, getpid()))
			_exit(1);
		_exit(0);
	}
	if (pid < 0)
		return fail("fork: %s", strerror(errno));
	close(go[0]);
	close(back[1]);
	for (i = 0; i < FM_PAGES; i += 2)
		m[i * PGW] = m[i * PGW + PGW - 1] = pat(seed + 2, i);
	put1(go[1]);
	get1(back[0]);
	for (i = 0; i < FM_PAGES && !bad; i++) {
		ul want = pat(i & 1 ? seed : seed + 2, i);

		if (m[i * PGW] != want || m[i * PGW + PGW - 1] != want)
			bad = fail("parent: page %lu reads %#lx after the child's write, want %#lx", i,
				   m[i * PGW], want);
	}
	if (!bad)
		bad = verify("parent, bss", fm_bss, 8, seed);
	if (!bad && (local != seed || heap[3] != seed))
		bad = fail("parent: stack %lu heap %lu, want %lu", local, heap[3], seed);
	for (i = 1; i < FM_PAGES; i += 2)
		m[i * PGW] = m[i * PGW + PGW - 1] = pat(seed + 2, i);
	put1(go[1]);
	bad |= wait_exit(pid, 0, "fork child");
	if (!bad)
		bad = verify("parent, its own writes", m, FM_PAGES, seed + 2);
	close(go[1]);
	close(back[0]);
	free(heap);
	munmap(m, FM_PAGES * PG);
	return bad;
}

static int c_fork_mem(void)
{
	long end = until(300);
	int k = 0;

	do {
		if (fork_mem_round(k))
			return 1;
	} while (++k < 3 || now_ms() < end);
	return 0;
}

static void *fk_busy(void *arg)
{
	pid_t tid = gettid(), pp = getppid();
	long n = 0, id = (long) arg;
	int err = 0;

	t_mine = id;
	while (!th_stop && !err) {
		long *p = malloc(64 + n % 5000);

		*p = n;
		err = calls_ok("a thread of a forking process", pp, tid);
		if (!err && (*p != n || t_mine != id))
			err = fail("a thread of a forking process: heap %ld want %ld, __thread %ld want %ld",
				   *p, n, t_mine, id);
		free(p);
		n++;
	}
	return (void *) (long) err;
}

static int c_fork_threads(void)
{
	long end = until(400), i;
	pid_t me = getpid();
	pthread_t t[3];
	int k = 0, bad = 0;
	void *r;

	for (i = 0; i < 3; i++)
		if (pthread_create(&t[i], NULL, fk_busy, (void *) (i + 1)))
			return fail("pthread_create: %s", strerror(errno));
	do {
		if (k % 3 == 0) {
			bad = fork_mem_round(k);
		} else {
			pid_t pid = fork();

			if (pid == 0) {
				pthread_t c;

				/* the parent's threads are gone, their TLS blocks are still mapped */
				if (child_ident(me) || pthread_create(&c, NULL, ch_thread, (void *) 5) ||
				    pthread_join(c, NULL) || ch_bad || calls_ok("fork child", me, getpid()))
					_exit(1);
				_exit(0);
			}
			bad = wait_exit(pid, 0, "child of a threaded process");
		}
	} while (!bad && (++k < 6 || now_ms() < end));
	th_stop = 1;
	for (i = 0; i < 3; i++)
		if (pthread_join(t[i], &r) || r)
			bad = 1;
	return bad;
}

/* the parent's other thread writes a page all through the fork: the child's copy must stand still */
static struct { ul a, b; } *sn;
static ul volatile sn_n;

static void *sn_thread(void *arg)
{
	ul k = 0;

	(void) arg;
	while (!th_stop) {
		k++;
		__atomic_store_n(&sn->a, k, __ATOMIC_RELEASE);
		__atomic_store_n(&sn->b, k, __ATOMIC_RELEASE);
		if (__atomic_load_n(&sn->a, __ATOMIC_ACQUIRE) != k ||
		    __atomic_load_n(&sn->b, __ATOMIC_ACQUIRE) != k)
			return (void *) (long) fail("a thread lost its own write %lu during a fork", k);
		sn_n = k;
	}
	return NULL;
}

static int c_fork_snapshot(void)
{
	long end = until(300);
	pthread_t t;
	int k = 0, bad = 0;
	void *r;

	sn = map_anon(PG);
	if (!sn || pthread_create(&t, NULL, sn_thread, NULL))
		return fail("setup: %s", strerror(errno));
	while (!sn_n)
		sched_yield();
	do {
		pid_t pid = fork();

		if (pid == 0) {
			ul b = __atomic_load_n(&sn->b, __ATOMIC_ACQUIRE);
			ul a = __atomic_load_n(&sn->a, __ATOMIC_ACQUIRE);

			if (a - b > 1)
				_exit(fail("the child's copy of one page is torn: %lu then %lu", a, b));
			if (k & 1)
				usleep(2000);
			if (sn->a != a || sn->b != b)
				_exit(fail("the parent's thread still writes the child's copy: %lu/%lu "
					   "became %lu/%lu", a, b, sn->a, sn->b));
			_exit(0);
		}
		bad = wait_exit(pid, 0, "snapshot");
	} while (!bad && (++k < 10 || now_ms() < end));
	th_stop = 1;
	pthread_join(t, &r);
	return bad || r;
}

static int chain(int left, ul *m, int gen)
{
	pid_t me = getpid(), pid;

	m[gen * PGW] = pat(gen + 1, gen);
	if (!left)
		return 0;
	pid = fork();
	if (pid == 0) {
		int i;

		if (child_ident(me))
			_exit(1);
		for (i = gen; i >= 0; i--)
			if (m[i * PGW] != pat(i + 1, i))
				_exit(fail("generation %d reads %#lx from generation %d, want %#lx", gen + 1,
					   m[i * PGW], i, pat(i + 1, i)));
		m[(gen + 40) * PGW] = gen;		/* ours alone */
		if (m[(gen + 41) * PGW])
			_exit(fail("generation %d sees a later one's page", gen + 1));
		_exit(chain(left - 1, m, gen + 1));
	}
	return wait_exit(pid, 0, "fork chain") ||
	       (m[(gen + 1) * PGW] ? fail("generation %d sees its child's write", gen) : 0);
}

static int c_fork_chain(void)
{
	long end = until(200);
	int k = 0;

	do {
		ul *m = map_anon(80 * PG);

		if (!m)
			return fail("mmap: %s", strerror(errno));
		if (chain(quick ? 6 : 15, m, 0))
			return 1;
		munmap(m, 80 * PG);
	} while (++k < 2 || now_ms() < end);
	return 0;
}

static int c_fork_shared(void)
{
	int fd = syscall(SYS_memfd_create, "shared", 0), go[2], back[2], bad = 0, k;
	ul *a = map_shared(64 * PG), *f;
	pid_t pid;

	if (fd < 0 || ftruncate(fd, 64 * PG) || pipe(go) || pipe(back) || !a)
		return fail("setup: %s", strerror(errno));
	f = mmap(NULL, 64 * PG, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	if (f == MAP_FAILED)
		return fail("mmap: %s", strerror(errno));
	fill(a, 32, 1);				/* pages 32-63 not there yet at the fork */
	fill(f, 32, 2);
	pid = fork();
	if (pid == 0) {
		close(go[1]);
		close(back[0]);
		for (k = 0; k < 20; k++) {
			get1(go[0]);
			if (verify("child, shared memory", a, 64, 100 + k) ||
			    verify("child, shared file", f, 64, 200 + k))
				_exit(1);
			fill(a, 64, 300 + k);
			fill(f, 64, 400 + k);
			put1(back[1]);
		}
		_exit(0);
	}
	close(go[0]);
	close(back[1]);
	for (k = 0; k < 20 && !bad && pid > 0; k++) {
		fill(a, 64, 100 + k);
		fill(f, 64, 200 + k);
		put1(go[1]);
		bad = get1(back[0]) || verify("parent, shared memory", a, 64, 300 + k) ||
		      verify("parent, shared file", f, 64, 400 + k);
	}
	if (bad)
		kill(pid, SIGKILL);
	return wait_exit(pid, 0, "shared") || bad;
}

/*
 * Calls that change mappings of pages the fork child never touched: with
 * lazy mapping those pages are in the kernel's page tables only.
 */
#define RG 32
enum { M_PLAIN, M_RO, M_NONE, M_MPROT, M_UNMAP, M_REMAP, M_GROW, M_DONTNEED, M_PAGEOUT, M_FIXED,
       M_SYSCALL, M_DEST, M_CROSS, M_ATOMIC, NMAPS };

static int maps_setup(ul **m)
{
	int i;

	for (i = 0; i < NMAPS; i++) {
		m[i] = map_anon(RG * PG);
		if (!m[i])
			return fail("mmap: %s", strerror(errno));
		if (i != M_DEST)
			fill(m[i], RG, 20 + i);
	}
	mprotect(m[M_RO], RG * PG, PROT_READ);
	mprotect(m[M_NONE], RG * PG, PROT_NONE);
	return 0;
}

static int maps_ops(ul **m)
{
	ul *q, v[2];
	int p[2], i, r;

	STEP("read-only and PROT_NONE pages");
	for (i = 0; i < RG; i += 7)
		if (want_fault("read-only page", m[M_RO] + i * PGW + 5, 1, SEGV_ACCERR) ||
		    want_fault("PROT_NONE page", m[M_NONE] + i * PGW + 9, i & 1, SEGV_ACCERR))
			return 1;
	if (verify("read-only pages", m[M_RO], RG, 20 + M_RO))
		return 1;
	if (mprotect(m[M_NONE], RG * PG, PROT_READ))
		return fail("mprotect: %s", strerror(errno));
	if (verify("PROT_NONE pages made readable", m[M_NONE], RG, 20 + M_NONE) ||
	    want_fault("PROT_NONE page made readable", m[M_NONE] + PGW, 1, SEGV_ACCERR))
		return 1;

	STEP("mprotect");
	if (mprotect(m[M_MPROT] + 8 * PGW, 16 * PG, PROT_READ))
		return fail("mprotect: %s", strerror(errno));
	if (want_fault("mprotect to read-only", m[M_MPROT] + 9 * PGW, 1, SEGV_ACCERR) ||
	    want_fault("mprotect to read-only", m[M_MPROT] + 23 * PGW + 511, 1, SEGV_ACCERR) ||
	    verify("after mprotect", m[M_MPROT], RG, 20 + M_MPROT))
		return 1;
	if (!try_write(m[M_MPROT] + 7 * PGW + 1, 1) || !try_write(m[M_MPROT] + 24 * PGW + 1, 1))
		return fail("the page next to an mprotect'ed one faults");
	if (mprotect(m[M_MPROT] + 8 * PGW, 16 * PG, PROT_READ | PROT_WRITE))
		return fail("mprotect: %s", strerror(errno));
	if (!try_write(m[M_MPROT] + 9 * PGW + 1, 1))
		return fail("a page made writable again still faults");
	if (mprotect(m[M_MPROT], PG, PROT_NONE) ||
	    want_fault("mprotect to PROT_NONE", m[M_MPROT], 0, SEGV_ACCERR))
		return fail("mprotect: %s", strerror(errno));

	STEP("munmap");
	if (munmap(m[M_UNMAP] + 4 * PGW, 8 * PG))
		return fail("munmap: %s", strerror(errno));
	if (want_fault("unmapped page", m[M_UNMAP] + 4 * PGW, 0, SEGV_MAPERR) ||
	    want_fault("unmapped page", m[M_UNMAP] + 11 * PGW + 100, 1, SEGV_MAPERR) ||
	    verify("before the hole", m[M_UNMAP], 4, 20 + M_UNMAP))
		return 1;
	if (m[M_UNMAP][12 * PGW] != pat(20 + M_UNMAP, 12))
		return fail("the page after a munmap'ed hole reads %#lx", m[M_UNMAP][12 * PGW]);

	STEP("mremap");
	q = map_anon(RG * PG);
	if (!q || mremap(m[M_REMAP], RG * PG, RG * PG, MREMAP_MAYMOVE | MREMAP_FIXED, q) != q)
		return fail("mremap: %s", strerror(errno));
	if (want_fault("moved away", m[M_REMAP] + 3 * PGW, 0, SEGV_MAPERR) ||
	    verify("after mremap", q, RG, 20 + M_REMAP))
		return 1;
	q = mremap(m[M_GROW], RG * PG, 4 * RG * PG, MREMAP_MAYMOVE);
	if (q == MAP_FAILED)
		return fail("mremap: %s", strerror(errno));
	if (verify("after a growing mremap", q, RG, 20 + M_GROW) ||
	    verify("the new part of a grown mapping", q + RG * PGW, 3 * RG, 0))
		return 1;

	STEP("madvise");
	if (madvise(m[M_DONTNEED], RG / 2 * PG, MADV_DONTNEED))
		return fail("madvise: %s", strerror(errno));
	if (verify("after MADV_DONTNEED", m[M_DONTNEED], RG / 2, 0))
		return 1;
	if (m[M_DONTNEED][RG / 2 * PGW] != pat(20 + M_DONTNEED, RG / 2))
		return fail("the page after a MADV_DONTNEED range reads %#lx",
			    m[M_DONTNEED][RG / 2 * PGW]);
	madvise(m[M_PAGEOUT], RG * PG, MADV_PAGEOUT);	/* may not exist, may have no swap */
	if (verify("after MADV_PAGEOUT", m[M_PAGEOUT], RG, 20 + M_PAGEOUT))
		return 1;

	STEP("mmap over it");
	if (mmap(m[M_FIXED], RG / 2 * PG, PROT_READ | PROT_WRITE,
		 MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != (void *) m[M_FIXED])
		return fail("mmap fixed: %s", strerror(errno));
	if (verify("mapped over", m[M_FIXED], RG / 2, 0))
		return 1;
	if (m[M_FIXED][RG / 2 * PGW] != pat(20 + M_FIXED, RG / 2))
		return fail("the page after a MAP_FIXED one reads %#lx", m[M_FIXED][RG / 2 * PGW]);

	STEP("the kernel reads and writes them");
	if (pipe(p))
		return fail("pipe: %s", strerror(errno));
	for (i = 0; i < RG; i++)
		if (write(p[1], m[M_SYSCALL] + i * PGW, PG) != (ssize_t) PG ||
		    read(p[0], m[M_DEST] + i * PGW, PG) != (ssize_t) PG)
			return fail("pipe from and to untouched pages: %s", strerror(errno));
	if (verify("read() into untouched pages", m[M_DEST], RG, 20 + M_SYSCALL))
		return 1;
	if (write(p[1], "x", 1) != 1)
		return fail("pipe write: %s", strerror(errno));
	r = read(p[0], m[M_RO] + PGW, 1);
	if (r != -1 || errno != EFAULT)
		return fail("read() into a read-only page returned %d errno %d", r, errno);
	r = write(p[1], m[M_UNMAP] + 5 * PGW, 1);
	if (r != -1 || errno != EFAULT)
		return fail("write() from an unmapped page returned %d errno %d", r, errno);
	close(p[0]);
	close(p[1]);

	STEP("one access across two untouched pages");
	for (i = 1; i < RG; i += 2) {
		memcpy(v, (char *) (m[M_CROSS] + i * PGW) - 8, 16);
		if (v[0] != pat(20 + M_CROSS, i - 1) || v[1] != pat(20 + M_CROSS, i))
			return fail("16 bytes across page %d read %#lx %#lx", i, v[0], v[1]);
	}
	for (i = 0; i < RG; i++) {
		r = i;
		v[0] = __atomic_fetch_add(&m[M_ATOMIC][i * PGW], 5, __ATOMIC_ACQ_REL);
		if (v[0] != pat(20 + M_ATOMIC, i) || m[M_ATOMIC][i * PGW] != v[0] + 5)
			return fail("an atomic add on untouched page %d saw %#lx", i, v[0]);
	}
	return verify("plain pages", m[M_PLAIN], RG, 20 + M_PLAIN);
}

static int maps_intact(ul **m, const char *who)
{
	int i;

	for (i = 0; i < NMAPS; i++)
		if (i != M_NONE && verify(who, m[i], RG, i == M_DEST ? 0 : 20 + i))
			return 1;
	return want_fault(who, m[M_NONE] + 5, 0, SEGV_ACCERR) ||
	       want_fault(who, m[M_RO] + 5, 1, SEGV_ACCERR);
}

static int maps_free(ul **m)
{
	int i;

	for (i = 0; i < NMAPS; i++)
		munmap(m[i], RG * PG);
	return 0;
}

static int c_fork_maps(void)
{
	long end = until(250);
	ul *m[NMAPS];
	int k = 0, bad;
	pid_t pid;

	do {
		if (maps_setup(m))
			return 1;
		pid = fork();
		if (pid == 0)
			_exit(maps_ops(m));
		bad = wait_exit(pid, 0, "child's mapping calls") ||
		      maps_intact(m, "parent, after the child's calls");
		maps_free(m);
	} while (!bad && (++k < 3 || now_ms() < end));
	return bad;
}

/* and the other way: the parent changes everything before the child has looked at it */
static int c_fork_parent_maps(void)
{
	long end = until(250);
	ul *m[NMAPS];
	int k = 0, bad, go[2];
	pid_t pid;

	do {
		if (maps_setup(m) || pipe(go))
			return fail("setup: %s", strerror(errno));
		pid = fork();
		if (pid == 0) {
			close(go[1]);
			get1(go[0]);
			_exit(maps_intact(m, "child, after the parent's calls") || maps_ops(m));
		}
		bad = maps_ops(m);
		put1(go[1]);
		bad |= wait_exit(pid, 0, "child");
		close(go[0]);
		close(go[1]);
		/* not unmapped: maps_ops() left holes others may have taken, and this process ends soon */
	} while (!bad && (++k < 3 || (k < 10 && now_ms() < end)));
	return bad;
}

/*
 * munmap() frees the page tables that only the mapping had. A call that puts
 * a new mapping there at once (mremap() or mmap() with MAP_FIXED) may fill
 * new tables before anything was told that the old pages are gone. So: what
 * the new mapping has no page for must read as zero (or fault), and what is
 * written there must go to a new page, not to the old one, which may be
 * someone else's by now. No fork, no threads: a kernel that keeps other page
 * tables than the hardware's has more reasons to clean up with those.
 *
 * BREAK_TABLES is for check-cohost-speed.sh: the program does by hand what a
 * kernel with that bug does, and must notice. 1: the old pages stay; 2: and
 * are another mapping's too; 3: 1 for the file mapping alone.
 */
#define RT_TABLE	(2UL << 20)		/* what one page table maps */
#define RT_LEN		(2 * RT_TABLE)
#define RT_PAGES	(RT_LEN / PG)
#ifndef BREAK_TABLES
#define BREAK_TABLES	0
#endif
enum { RT_REMAP, RT_POPULATE, RT_FILE };

/* d becomes a new mapping; pages 0 and RT_TABLE have pat(40), the rest of RT_REMAP's is untouched */
static int rt_replace(int op, ul *d, ul *s, int fd)
{
	const int over = MAP_PRIVATE | MAP_FIXED | MAP_POPULATE;
	ul i;

	if (op == RT_REMAP) {
		for (i = 0; BREAK_TABLES && i < RT_PAGES; i += RT_TABLE / PG)
			if (mremap(s + i * PGW, PG, PG, MREMAP_MAYMOVE | MREMAP_FIXED, d + i * PGW) ==
			    MAP_FAILED)
				return -1;
		return BREAK_TABLES ||
		       mremap(s, RT_LEN, RT_LEN, MREMAP_MAYMOVE | MREMAP_FIXED, d) == d ? 0 : -1;
	}
	if (op == RT_POPULATE)
		return (BREAK_TABLES & 3) % 3 ||
		       mmap(d, RT_LEN, PROT_READ | PROT_WRITE, over | MAP_ANONYMOUS, -1, 0) == d ? 0 : -1;
	return mmap(d, BREAK_TABLES ? PG : RT_LEN, PROT_READ | PROT_WRITE, over, fd, 0) == d ? 0 : -1;
}

/* write_first: do not look before the first write, that would bring a new page in */
static int rt_round(int op, const char *what, int fd, int *p, int write_first)
{
	char *z = mmap(NULL, RT_LEN + RT_TABLE, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	ul *d = (ul *) (((ul) z + RT_TABLE - 1) & ~(RT_TABLE - 1)), *s = map_anon(RT_LEN), *o = NULL, k, v;

	if (z == MAP_FAILED || !s || munmap(z, RT_LEN + RT_TABLE) ||
	    mmap(d, RT_LEN, PROT_READ | PROT_WRITE, MAP_FIXED | MAP_ANONYMOUS |
		 (BREAK_TABLES == 2 ? MAP_SHARED : MAP_PRIVATE), -1, 0) != d)
		return fail("mmap: %s", strerror(errno));
	madvise(d, RT_LEN, MADV_NOHUGEPAGE);
	madvise(s, RT_LEN, MADV_NOHUGEPAGE);
	fill(d, RT_PAGES, 42);
	for (k = 0; k < RT_PAGES; k += RT_TABLE / PG)
		s[k * PGW] = s[k * PGW + PGW - 1] = pat(40, k);
	if (BREAK_TABLES == 2)
		o = mremap(d, 0, RT_LEN, MREMAP_MAYMOVE);
	if (rt_replace(op, d, s, fd))
		return fail("%s: %s", what, strerror(errno));
	if (!o)
		o = map_anon(RT_LEN);		/* gets the pages just freed */
	if (!o || o == MAP_FAILED)
		return fail("mmap: %s", strerror(errno));
	fill(o, RT_PAGES, 43);

	for (k = 0; k < RT_PAGES; k++) {
		ul *q = d + k * PGW, first = op == RT_REMAP ? k % (RT_TABLE / PG) == 0 : op == RT_FILE && !k;

		if (op == RT_FILE && k) {
			if (write_first ? try_write(q, 1) : try_read(q, &v))
				return fail("%s: page %lu, past the file's end, can be used", what, k);
			if (jb_sig != SIGBUS)
				return fail("%s: page %lu, past the file's end: signal %d", what, k, jb_sig);
			continue;
		}
		first = first ? pat(40, k) : 0;
		if (!write_first && (q[0] != first || q[PGW - 1] != first))
			return fail("%s: page %lu reads %#lx ... %#lx, want %#lx", what, k, q[0],
				    q[PGW - 1], first);
		q[0] = pat(41, k);
	}
	for (k = 0; k < (op == RT_FILE ? 1 : RT_PAGES); k++) {
		ul *q = d + k * PGW, first = op == RT_REMAP ? k % (RT_TABLE / PG) == 0 : op == RT_FILE;

		/* the kernel's idea of the page is the guest's page tables */
		if (write(p[1], q, sizeof(v)) != sizeof(v) || read(p[0], &v, sizeof(v)) != sizeof(v))
			return fail("%s: pipe: %s", what, strerror(errno));
		if (q[0] != pat(41, k) || v != q[0])
			return fail("%s: page %lu: wrote %#lx, the program reads %#lx, the kernel %#lx", what,
				    k, pat(41, k), q[0], v);
		if (q[PGW - 1] != (first ? pat(40, k) : 0))
			return fail("%s: page %lu has %#lx at its end", what, k, q[PGW - 1]);
	}
	if (verify("another mapping, after writes to a replaced one", o, RT_PAGES, 43))
		return 1;
	munmap(d, RT_LEN);
	munmap(s, RT_LEN);			/* a hole after mremap() */
	munmap(o, RT_LEN);
	return 0;
}

static int rt_check(int op, const char *what)
{
	int fd = syscall(SYS_memfd_create, "short", 0), p[2], i;
	ul page[PGW] = { pat(40, 0) };

	page[PGW - 1] = page[0];
	if (fd < 0 || write(fd, page, PG) != (ssize_t) PG || pipe(p))
		return fail("setup: %s", strerror(errno));
	STEP(what);
	for (i = 0; i < 4; i++)
		if (rt_round(op, what, fd, p, (i ^ (BREAK_TABLES == 2)) & 1))
			return 1;
	close(fd);
	close(p[0]);
	close(p[1]);
	return 0;
}

static int c_remap_tables(void)
{
	return rt_check(RT_REMAP, "mremap(MREMAP_FIXED) over 4 MB in use");
}

static int c_populate_tables(void)
{
	return rt_check(RT_POPULATE, "mmap(MAP_FIXED | MAP_POPULATE) over 4 MB in use") ||
	       rt_check(RT_FILE, "mmap(MAP_FIXED | MAP_POPULATE) of a one page file over 4 MB in use");
}

/* many mappings of different kinds and a deep stack */
static ul deep(int left)
{
	volatile char room[8192];

	room[0] = left;
	room[8191] = 1;
	return left ? deep(left - 1) + room[0] - (char) left + room[8191] : 0;
}

static int c_fork_vmas(void)
{
	static const int prot[3] = { PROT_READ | PROT_WRITE, PROT_READ, PROT_NONE };
	const int n = 200;
	ul *m = map_anon(2 * n * PG), v;
	pid_t pid;
	int i, st;

	if (!m)
		return fail("mmap: %s", strerror(errno));
	fill(m, 2 * n, 3);
	for (i = 0; i < n; i++)
		if (mprotect(m + 2 * i * PGW, 2 * PG, prot[i % 3]))
			return fail("mprotect: %s", strerror(errno));
	pid = fork();
	if (pid == 0) {
		for (i = n - 1; i >= 0; i--) {
			ul *p = m + (2 * i + (i & 1)) * PGW;

			if (i % 3 == 2) {
				if (want_fault("one of 200 mappings", p, 0, SEGV_ACCERR))
					_exit(1);
				continue;
			}
			if (!try_read(p, &v) || v != pat(3, 2 * i + (i & 1)))
				_exit(fail("mapping %d reads %#lx (signal %d)", i, v, jb_sig));
			if (i % 3 == 1 ? want_fault("a read-only one of 200", p, 1, SEGV_ACCERR) :
			    !try_write(p, i))
				_exit(fail("mapping %d cannot be written", i));
		}
		STEP("stack growth in a fork child");
		_exit(deep(200) == 200 ? 0 : fail("a deep stack reads back wrong"));
	}
	if (wait_exit(pid, 0, "200 mappings"))
		return 1;
	/* a fault with no handler still kills, with the right signal */
	pid = fork();
	if (pid == 0) {
		signal(SIGSEGV, SIG_DFL);
		*(volatile ul *) (m + 4 * PGW) = 1;
		_exit(9);
	}
	st = pid > 0 ? wait_status(pid) : -2;
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGSEGV)
		return fail("a child's write to a PROT_NONE page: wait status %#x", st);
	return 0;
}

static int c_fork_exec(void)
{
	char *argv[] = { self, (char *) "exec-child", NULL }, *envp[] = { NULL };
	long end = until(300);
	int volatile k = 0;
	pid_t me = getpid(), pid;
	int st, err;

	if (!self[0])
		return skip("the program's own path is not known");
	do {
		STEP("fork + exec");
		pid = fork();
		if (pid == 0) {
			if (k & 1 && child_ident(me))
				_exit(1);
			execve(self, argv, envp);
			_exit(fail("exec %s: %s", self, strerror(errno)) + 8);
		}
		if (wait_exit(pid, 7, "fork + exec"))
			return 1;
		STEP("vfork + exec");
		pid = vfork();
		if (pid == 0) {
			execve(self, argv, envp);
			_exit(9);
		}
		if (wait_exit(pid, 7, "vfork + exec"))
			return 1;
		STEP("vfork + _exit");
		pid = vfork();
		if (pid == 0)
			_exit(5);
		if (wait_exit(pid, 5, "vfork + _exit"))
			return 1;
		STEP("posix_spawn");
		err = posix_spawn(&pid, self, NULL, NULL, argv, envp);
		if (err)
			return fail("posix_spawn: %s", strerror(err));
		if (wait_exit(pid, 7, "posix_spawn"))
			return 1;
		/* glibc says ENOENT, bionic starts a child that exits 127 */
		err = posix_spawn(&pid, "/no/such/program", NULL, NULL, argv, envp);
		if (!err) {
			st = wait_status(pid);
			if (!WIFEXITED(st) || WEXITSTATUS(st) != 127)
				return fail("posix_spawn of nothing: wait status %#x", st);
		}
		if (calls_ok("after exec and vfork children", getppid(), me))
			return 1;
	} while (++k < 2 || now_ms() < end);
	return 0;
}

/* the program again, exec'd: a new image, whose stubs are cold again */
static int exec_child(void)
{
	pid_t pp = getppid(), tid = gettid();
	ul *m = map_anon(64 * PG);
	int k;

	sh = map_shared(sizeof(*sh));
	if (!m || !sh)
		return 1;
	S = &sh->slot[0];
	fill(m, 64, 77);
	for (k = 0; k < 100; k++)
		if (calls_ok("exec'd program", pp, tid))
			break;
	if (k == 100 && !verify("exec'd program", m, 64, 77))
		return 7;
	printf("cohost-speed: exec'd child: %s\n", S->msg);
	return 6;
}

/* ---- ptrace ---- */

struct sysinfo_pt {		/* struct ptrace_syscall_info: libcs disagree on its name */
	uint8_t op, pad[3];
	uint32_t arch;
	uint64_t ip, sp;
	union {
		struct { uint64_t nr, args[6]; } entry;
		struct { int64_t rval; uint8_t is_error; } exit;
		uint64_t room[9];
	} u;
};

/* the raw call: PEEK* return through the pointer, and glibc's and bionic's prototypes differ */
static long pt(long req, pid_t pid, const void *addr, const void *data)
{
	return syscall(SYS_ptrace, req, (long) pid, addr, data);
}

static int pt_info(pid_t pid, struct sysinfo_pt *i)
{
	memset(i, 0, sizeof(*i));
	return pt(PTRACE_GET_SYSCALL_INFO, pid, (void *) sizeof(*i), i) <= 0;
}

static int pt_regs(pid_t pid, struct user_regs_struct *r, int set)
{
	struct iovec iov = { r, sizeof(*r) };

	return pt(set ? PTRACE_SETREGSET : PTRACE_GETREGSET, pid, (void *) NT_PRSTATUS, &iov) != 0;
}

static int pt_set_nr(pid_t pid, int nr)
{
#ifdef __aarch64__
	struct iovec iov = { &nr, sizeof(nr) };

	return pt(PTRACE_SETREGSET, pid, (void *) 0x404, &iov) != 0;	/* NT_ARM_SYSTEM_CALL */
#else
	struct user_regs_struct r;

	if (pt_regs(pid, &r, 0))
		return 1;
	r.orig_rax = nr;
	return pt_regs(pid, &r, 1);
#endif
}

struct ptc {			/* tracer and tracee, on a shared page */
	volatile long go, count, odd_r, odd_e, odd_n, last;
};

/* wait until the running tracee has gone round n times in all; it must not stop or die */
static int pt_count(pid_t pid, struct ptc *c, long n)
{
	int st;

	while (c->count < n) {
		if (S->failed)
			return 1;
		if (waitpid(pid, &st, WNOHANG) == pid)
			return fail("the running tracee ended or stopped by itself: wait status %#x", st);
		usleep(200);
	}
	return 0;
}

/* the tracee: two calls in turn, each through a libc stub, each checked */
static void pt_tracee(struct ptc *c, pid_t tracer)
{
	while (!c->go) {
		long r = getppid();

		if (r != tracer)
			_exit(fail("tracee: getppid() returned %ld, want %d", r, tracer));
		errno = 0;
		r = getpgid(NOPID);
		if (r != -1 || errno != ESRCH) {
			c->odd_r = r;
			c->odd_e = errno;
			c->odd_n++;
		}
		c->count++;
	}
	_exit(0);
}

/* seize a running tracee once it has gone round n times, and stop it */
static int pt_seize(pid_t pid, struct ptc *c, long n)
{
	int st;

	STEP("tracee warming up");
	if (pt_count(pid, c, n))
		return 1;
	if (pt(PTRACE_SEIZE, pid, NULL, (void *) (long) (PTRACE_O_EXITKILL | PTRACE_O_TRACESYSGOOD)))
		return errno == EPERM || errno == ENOSYS ? skip("ptrace: %s", strerror(errno)) :
		       fail("PTRACE_SEIZE: %s", strerror(errno));
	STEP("PTRACE_INTERRUPT");
	if (pt(PTRACE_INTERRUPT, pid, NULL, NULL))
		return fail("PTRACE_INTERRUPT: %s", strerror(errno));
	st = wait_status(pid);
	return WIFSTOPPED(st) && st >> 16 == PTRACE_EVENT_STOP ? 0 :
	       fail("after PTRACE_INTERRUPT: wait status %#x", st);
}

static int pt_next(pid_t pid, struct sysinfo_pt *si)
{
	int st;

	if (pt(PTRACE_SYSCALL, pid, NULL, NULL))
		return fail("PTRACE_SYSCALL: %s", strerror(errno));
	st = wait_status(pid);
	if (!WIFSTOPPED(st) || WSTOPSIG(st) != (SIGTRAP | 0x80))
		return fail("PTRACE_SYSCALL: wait status %#x, want a syscall stop", st);
	return pt_info(pid, si) ? fail("PTRACE_GET_SYSCALL_INFO: %s", strerror(errno)) : 0;
}

/* one syscall stop against what the tracee does; *want: the op due, 0 not known yet */
static int pt_stop_ok(pid_t pid, const struct sysinfo_pt *si, int *want, long *nr, pid_t tracer)
{
	struct user_regs_struct r;

	if (si->op != PTRACE_SYSCALL_INFO_ENTRY && si->op != PTRACE_SYSCALL_INFO_EXIT)
		return fail("a syscall stop of kind %d", si->op);
	if (*want && si->op != *want)
		return fail("two %s stops in a row", *want == PTRACE_SYSCALL_INFO_ENTRY ? "exit" : "entry");
	*want = si->op == PTRACE_SYSCALL_INFO_ENTRY ? PTRACE_SYSCALL_INFO_EXIT :
		PTRACE_SYSCALL_INFO_ENTRY;
	if (pt_regs(pid, &r, 0))
		return fail("PTRACE_GETREGSET: %s", strerror(errno));
	if (!in_text(R_PC(&r)) || si->ip != R_PC(&r))
		return fail("at a syscall stop the pc is %#lx (info %#lx), not in the program",
			    (ul) R_PC(&r), (ul) si->ip);
	if (si->op == PTRACE_SYSCALL_INFO_ENTRY) {
		if (*nr >= 0 && (long) si->u.entry.nr == *nr)
			return fail("syscall %ld twice, the tracee never does that", *nr);
		*nr = si->u.entry.nr;
		if (*nr != SYS_getppid && *nr != SYS_getpgid)
			return fail("entry stop for syscall %ld, the tracee never makes it", *nr);
		if (*nr == SYS_getpgid && si->u.entry.args[0] != NOPID)
			return fail("entry stop: argument %#lx, want %#x", (ul) si->u.entry.args[0], NOPID);
#ifdef __aarch64__
		if ((long) r.regs[8] != *nr)
			return fail("entry stop: x8 is %ld, syscall %ld", (long) r.regs[8], *nr);
		/* the word before the pc is the svc, whatever the kernel did to it */
		{
			long w = 0;

			if (pt(PTRACE_PEEKTEXT, pid, (void *) ((r.pc - 4) & ~7UL), &w))
				return fail("PTRACE_PEEKTEXT: %s", strerror(errno));
			w = (ul) w >> ((r.pc - 4) & 4 ? 32 : 0);
			if ((unsigned int) w != SVC_WORD)
				return fail("PEEKTEXT of the svc shows %08x, not %08x", (unsigned int) w,
					    SVC_WORD);
		}
#endif
		return 0;
	}
	if (*nr >= 0 && ((*nr == SYS_getppid && si->u.exit.rval != tracer) ||
			 (*nr == SYS_getpgid && si->u.exit.rval != -ESRCH)))
		return fail("exit stop of syscall %ld: result %ld", *nr, (long) si->u.exit.rval);
	return (long) R_RET(&r) == si->u.exit.rval ? 0 :
	       fail("exit stop: x0 is %ld, the result %ld", (long) R_RET(&r), (long) si->u.exit.rval);
}

static int c_ptrace_step(void)
{
	struct ptc *c = map_shared(PG);
	struct sysinfo_pt si;
	pid_t me = getpid(), pid;
	int k, round, want, r, st;
	long nr, n;

	if (!c)
		return fail("mmap: %s", strerror(errno));
	pid = fork();
	if (pid == 0)
		pt_tracee(c, me);
	r = pt_seize(pid, c, 500);
	if (r)
		return r;
	for (round = 0; round < (quick ? 2 : 4); round++) {
		STEP("PTRACE_SYSCALL");
		want = 0;
		nr = -1;
		for (k = 0; k < (quick ? 20 : 80); k++) {
			if (pt_next(pid, &si))
				return 1;
			if (pt_stop_ok(pid, &si, &want, &nr, me))
				return 1;
		}
		/* full speed again, so its calls get fast again, then stop it anywhere */
		STEP("PTRACE_CONT and PTRACE_INTERRUPT");
		n = c->count;
		pt(PTRACE_CONT, pid, NULL, NULL);
		if (pt_count(pid, c, n + 200))
			return 1;
		pt(PTRACE_INTERRUPT, pid, NULL, NULL);
		st = wait_status(pid);
		if (!WIFSTOPPED(st) || st >> 16 != PTRACE_EVENT_STOP)
			return fail("PTRACE_INTERRUPT of a running tracee: wait status %#x", st);
	}
	STEP("PTRACE_DETACH");
	n = c->count;
	if (pt(PTRACE_DETACH, pid, NULL, NULL))
		return fail("PTRACE_DETACH: %s", strerror(errno));
	if (pt_count(pid, c, n + 50))
		return 1;
	c->go = 1;
	return wait_exit(pid, 0, "tracee") ||
	       (c->odd_n ? fail("the tracee's failing call returned %ld errno %ld", c->odd_r, c->odd_e) : 0);
}

/* go to the entry stop of syscall nr */
static int pt_entry_of(pid_t pid, long nr)
{
	struct sysinfo_pt si;
	int k;

	for (k = 0; k < 6; k++) {
		if (pt_next(pid, &si))
			return 1;
		if (si.op == PTRACE_SYSCALL_INFO_ENTRY && (long) si.u.entry.nr == nr)
			return 0;
	}
	return fail("no entry stop for syscall %ld", nr);
}

static int c_ptrace_change(void)
{
	struct ptc *c = map_shared(PG);
	struct user_regs_struct r;
	struct sysinfo_pt si;
	pid_t me = getpid(), pid;
	int k, rounds = quick ? 6 : 30, rc;
	long n;

	if (!c)
		return fail("mmap: %s", strerror(errno));
	pid = fork();
	if (pid == 0)
		pt_tracee(c, me);
	rc = pt_seize(pid, c, 500);
	if (rc)
		return rc;
	STEP("changing a syscall");
	for (k = 0; k < rounds; k++) {
		long wr, we;

		if (pt_entry_of(pid, SYS_getpgid))
			return 1;
		n = c->odd_n;
		if (k % 3 != 1 && pt_set_nr(pid, k % 3 ? -1 : (int) SYS_getppid))
			return fail("cannot set the syscall number: %s", strerror(errno));
		if (pt_next(pid, &si))
			return 1;
		if (si.op != PTRACE_SYSCALL_INFO_EXIT)
			return fail("no exit stop after a changed entry (kind %d)", si.op);
		wr = me;			/* 0: another syscall ran instead */
		we = 0;
		if (k % 3) {
			/* 1: the result, 2: none ran and the result is an error */
			if (pt_regs(pid, &r, 0))
				return fail("PTRACE_GETREGSET: %s", strerror(errno));
			R_RET(&r) = k % 3 == 1 ? 0x1234567 : -EXDEV;
			if (pt_regs(pid, &r, 1))
				return fail("PTRACE_SETREGSET: %s", strerror(errno));
			wr = k % 3 == 1 ? 0x1234567 : -1;
			we = k % 3 == 1 ? 0 : EXDEV;
		}
		/* it has stored what it saw by the entry of its next syscall */
		if (pt_entry_of(pid, SYS_getppid))
			return 1;
		if (c->odd_n != n + 1 || c->odd_r != wr || c->odd_e != we)
			return fail("%s: the tracee saw %ld errno %ld (%ld odd results), want %ld errno %ld",
				    k % 3 == 0 ? "syscall number changed" : k % 3 == 1 ? "result changed" :
				    "syscall cancelled", c->odd_r, c->odd_e, c->odd_n - n, wr, we);
	}
	c->go = 1;
	pt(PTRACE_DETACH, pid, NULL, NULL);
	return wait_exit(pid, 0, "tracee");
}

/* stop a seized tracee with its pc outside the 8 bytes about to change */
static int pt_stop_clear(pid_t pid)
{
	struct user_regs_struct r;
	int k, st;

	for (k = 0; k < 1000; k++) {
		if (pt(PTRACE_INTERRUPT, pid, NULL, NULL))
			return fail("PTRACE_INTERRUPT: %s", strerror(errno));
		st = wait_status(pid);
		if (!WIFSTOPPED(st) || st >> 16 != PTRACE_EVENT_STOP)
			return fail("PTRACE_INTERRUPT: wait status %#x", st);
		if (pt_regs(pid, &r, 0))
			return fail("PTRACE_GETREGSET: %s", strerror(errno));
		if (!in_code(R_PC(&r)))
			return fail("stopped with pc %#lx, not in the program", (ul) R_PC(&r));
		if (R_PC(&r) <= (ul) pk_ppid || R_PC(&r) >= (ul) pk_ppid + 7)
			return 0;
		pt(PTRACE_CONT, pid, NULL, NULL);
	}
	return fail("the tracee always stops in the same 8 bytes");
}

/* let it run until it has called the stub n times more */
static int pt_run(pid_t pid, struct ptc *c, long n)
{
	long from = c->count;

	if (pt(PTRACE_CONT, pid, NULL, NULL))
		return fail("PTRACE_CONT: %s", strerror(errno));
	return pt_count(pid, c, from + n);
}

static int c_ptrace_text(void)
{
	struct ptc *c = map_shared(PG);
	long (*volatile stub)(void) = pk_ppid;
	pid_t me = getpid(), pid;
	int k, rounds = quick ? 2 : 8, rc;
	long w;

	if (!c)
		return fail("mmap: %s", strerror(errno));
	stub();
	pid = fork();
	if (pid == 0) {
		while (!c->go) {
			c->last = stub();
			getppid();		/* a libc stub, hot, to be peeked at */
			c->count++;
		}
		_exit(0);
	}
	rc = pt_seize(pid, c, 500);
	if (rc)
		return rc;
	for (k = 0; k < rounds; k++) {
		STEP("PEEKTEXT of a hot stub");
		if (k && pt_stop_clear(pid))
			return 1;
		w = 0;
		if (pt(PTRACE_PEEKTEXT, pid, pk_page, &w))
			return fail("PTRACE_PEEKTEXT: %s", strerror(errno));
		if ((ul) w != PK_ORIG)
			return fail("PEEKTEXT of a hot stub shows %#lx, the program has %#lx", (ul) w, PK_ORIG);
		if (c->last != me)
			return fail("the unpatched stub returned %ld, want %d", c->last, me);
#ifdef __aarch64__
		if (ppid_svc) {
			if (pt(PTRACE_PEEKTEXT, pid, (void *) ((ul) ppid_svc & ~7UL), &w))
				return fail("PTRACE_PEEKTEXT: %s", strerror(errno));
			w = (ul) w >> ((ul) ppid_svc & 4 ? 32 : 0);
			if ((unsigned int) w != SVC_WORD)
				return fail("PEEKTEXT of libc's hot getppid() shows %08x for its svc",
					    (unsigned int) w);
		}
#endif
		if (!k) {		/* the first stop may be anywhere */
			pt(PTRACE_CONT, pid, NULL, NULL);
			if (pt_stop_clear(pid))
				return 1;
		}
		STEP("POKETEXT of a hot stub");
		if (pt(PTRACE_POKETEXT, pid, pk_page, (void *) PK_POKE))
			return fail("PTRACE_POKETEXT: %s", strerror(errno));
		if (pt_run(pid, c, 3))
			return 1;
		if (c->last != PK_VAL)
			return fail("the poked stub returned %ld, want %d (the old code still runs)", c->last,
				    PK_VAL);
		STEP("POKETEXT back");
		if (pt_stop_clear(pid))
			return 1;
		if (pt(PTRACE_PEEKTEXT, pid, pk_page, &w) || (ul) w != PK_POKE)
			return fail("PEEKTEXT after POKETEXT shows %#lx", (ul) w);
		if (pt(PTRACE_POKETEXT, pid, pk_page, (void *) PK_ORIG))
			return fail("PTRACE_POKETEXT: %s", strerror(errno));
		if (pt_run(pid, c, 200))	/* hot again for the next round */
			return 1;
	}
	c->go = 1;
	if (wait_exit(pid, 0, "tracee"))
		return 1;
	w = stub();
	return w == getppid() ? 0 : fail("the tracer's own copy of the poked page changed (%ld)", w);
}

/* a program that patches its own hot stub, as hooking libraries do */
static int c_text_hook(void)
{
	long (*volatile stub)(void) = pk_ppid;
	long end = until(150), pp = getppid(), r;
	int k = 0, i, st;
	volatile long *seen = map_shared(PG);	/* what the child read for the svc */
	char *copy;
	pid_t pid;

	if (!seen)
		return fail("mmap: %s", strerror(errno));
	do {
		for (i = 0; i < 100; i++)
			if ((r = stub()) != pp)
				return fail("the stub returned %ld, want %ld", r, pp);
		if (mprotect(pk_page, PG, PROT_READ | PROT_WRITE | PROT_EXEC))
			return skip("mprotect of text to writable: %s", strerror(errno));
		__atomic_store_n((ul *) (void *) pk_page, PK_POKE, __ATOMIC_RELEASE);
		__builtin___clear_cache(pk_page, pk_end);
		for (i = 0; i < 10; i++)
			if ((r = stub()) != PK_VAL)
				return fail("a self-patched stub returned %ld, want %d", r, PK_VAL);
		__atomic_store_n((ul *) (void *) pk_page, PK_ORIG, __ATOMIC_RELEASE);
		__builtin___clear_cache(pk_page, pk_end);
		mprotect(pk_page, PG, PROT_READ | PROT_EXEC);
	} while (++k < 5 || now_ms() < end);
	for (i = 0; i < 100; i++)
		if ((r = stub()) != pp)
			return fail("the stub patched back returned %ld, want %ld", r, pp);

	/* the same libraries copy the first instructions of a function and run them elsewhere */
	copy = mmap(NULL, PG, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (copy == MAP_FAILED)
		return 0;
	pid = fork();
	if (pid == 0) {
		pp = getppid();
#ifdef __aarch64__
		if (ppid_svc) {		/* libc's own: position independent when it succeeds */
			for (i = 0; i < 2000; i++)
				getppid();
			*seen = *(volatile unsigned int *) ppid_svc;
			if (*seen == SVC_WORD)
				*seen = 0;
			memcpy(copy, (void *) getppid, 24);
		} else
#endif
		memcpy(copy, pk_page, 32);
		__builtin___clear_cache(copy, copy + 32);
		r = ((long (*)(void)) (void *) copy)();
		_exit((int) r == pp ? 0 : 1);
	}
	st = pid > 0 ? wait_status(pid) : -2;
	r = *seen;
	if (WIFEXITED(st) && !WEXITSTATUS(st)) {
		if (r)
			note("the program reads %08x for the svc in its hot getppid(); a copy of it still "
			     "works", (unsigned int) r);
		return 0;
	}
	/* no fix from outside: a process reads its own text without the kernel's help */
	if (has_svc) {
		note("a copy of the hot getppid() run elsewhere fails (wait status %#x, the svc reads %08x): "
		     "inline hooking of rewritten stubs is not transparent", st, (unsigned int) r);
		return 0;
	}
	return fail("a copy of the hot getppid() run elsewhere: wait status %#x", st);
}

/*
 * An inline hook as Dobby and Frida make them: the first instructions of the
 * function, relocated, and a jump to the rest of it are the way to the
 * original; a jump to the hook replaces them. The reader is the program, so
 * where a hot svc became a branch it relocates that. A kernel whose way back
 * is into the function comes back into the patch.
 */
#if defined(__aarch64__) || defined(RELOC_DUMP)
static int hk_jump(unsigned int *p, ul to)
{
	p[0] = 0x58000051;			/* ldr x17, #8 */
	p[1] = 0xd61f0220;			/* br x17 */
	memcpy(p + 2, &to, sizeof(to));
	return 4;
}

/* adrp x17, to; add x17, x17, :lo12:to; br x17 */
static void hk_near(unsigned int *p, ul pc, ul to)
{
	ul n = (to >> 12) - (pc >> 12);

	p[0] = 0x90000011 | (n & 3) << 29 | ((n >> 2) & 0x7ffff) << 5;
	p[1] = 0x91000231 | (to & 0xfff) << 10;
	p[2] = 0xd61f0220;
}

/* n instructions from pc to run at dst, and on to what follows them; 0: cannot */
static int hk_reloc(unsigned int *dst, const unsigned int *src, ul pc, int n)
{
	int k = 0;

	for (; n; n--, src++, pc += 4) {
		unsigned int w = *src;

		if ((w & 0xfc000000) == 0x14000000) {		/* b */
			k += hk_jump(dst + k, pc + (long) ((int) (w << 6) >> 6) * 4);
		} else if ((w & 0xff000010) == 0x54000000) {	/* b.cond */
			dst[k++] = (w & 0xff00001f) | 2 << 5;	/* to the jump */
			dst[k++] = 0x14000005;			/* past it */
			k += hk_jump(dst + k, pc + (long) ((int) (w << 8) >> 13) * 4);
		} else if ((w & 0x7c000000) == 0x14000000 ||	/* bl */
			   (w & 0x7e000000) == 0x34000000 ||	/* cbz, cbnz */
			   (w & 0x7e000000) == 0x36000000 ||	/* tbz, tbnz */
			   (w & 0x1f000000) == 0x10000000 ||	/* adr, adrp */
			   (w & 0x3b000000) == 0x18000000) {	/* ldr from a label */
			return 0;
		} else {
			dst[k++] = w;
		}
	}
	return k + hk_jump(dst + k, pc);
}
#endif

#ifdef RELOC_DUMP	/* check-cohost-speed.sh: to be disassembled, nothing else can check it off arm64 */
static int reloc_dump(void)
{
	static const unsigned int a14[] = { 0xd2801368, 0xd4000001, 0xb140041f, 0xda809400 },
		rewritten[] = { 0xd2801368, 0x17fff000, 0xb13ffc1f, 0x54000042 };
	unsigned int out[40];
	int i, n = hk_jump(out, 0x5566778899aaUL);

	hk_near(out + n, 0x5555001008UL, 0x5554ff3abcUL);
	n += 3;
	n += hk_reloc(out + n, a14, 0x5555001000UL, 4);
	n += hk_reloc(out + n, rewritten, 0x5555001000UL, 4);
	for (i = 0; i < n; i++)
		printf("\t.inst %#x\n", out[i]);
	return 0;
}
#endif

#ifdef __aarch64__
static long (*volatile hk_orig)(long);
static volatile long hk_calls;

static long hk_hook(long pid)
{
	hk_calls++;
	return hk_orig(pid);
}

static int hk_use(const char *when, long (*volatile fn)(long), long pg, int n)
{
	long r;

	STEP(when);
	while (n--) {
		errno = 1234;
		if ((r = fn(0)) != pg || errno != 1234)
			return fail("%s: getpgid(0) returned %ld errno %d, want %ld", when, r, errno, pg);
		if ((r = fn(NOPID)) != -1 || errno != ESRCH)
			return fail("%s: getpgid(no such pid) returned %ld errno %d", when, r, errno);
	}
	return 0;
}

/* 2: text cannot be written here */
static int hk_patch(void *at, const unsigned int *with, int bytes)
{
	if (mprotect(hk_page, PG, PROT_READ | PROT_WRITE | PROT_EXEC))
		return 2;
	memcpy(at, with, bytes);
	__builtin___clear_cache((char *) at, (char *) at + bytes);
	return mprotect(hk_page, PG, PROT_READ | PROT_EXEC) ? 2 : 0;
}

static int hk_child(long (*fn)(long), int bytes, volatile int *branches)
{
	unsigned int was[4], jump[4], *way = mmap(NULL, PG, PROT_READ | PROT_WRITE | PROT_EXEC,
						  MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	long pg = syscall(SYS_getpgid, 0);
	int i, n;

	alarm(4);			/* a jump to itself is one way to fail */
	if (way == MAP_FAILED)
		return 2;
	if (hk_use("before the hook", fn, pg, 1500))
		return 1;
	memcpy(was, (void *) fn, sizeof(was));
	for (i = 0; i < 4; i++)
		*branches += (was[i] & 0xfc000000) == 0x14000000;
	n = hk_reloc(way, was, (ul) fn, bytes / 4);
	if (!n)
		return fail("the stub begins with %08x %08x %08x %08x: not to be relocated", was[0], was[1],
			    was[2], was[3]);
	__builtin___clear_cache((char *) way, (char *) (way + n));
	hk_orig = (long (*)(long)) (void *) way;
	if (hk_use("the relocated copy, before the patch", hk_orig, pg, 100))
		return 1;
	if (bytes == 12)
		hk_near(jump, (ul) fn, (ul) hk_hook);
	else
		hk_jump(jump, (ul) hk_hook);
	if (hk_patch((void *) fn, jump, bytes))
		return 2;
	if (hk_use("hooked", fn, pg, 500))
		return 1;
	if (hk_calls != 1000)
		return fail("1000 calls of a hooked stub ran the hook %ld times", hk_calls);
	if (hk_patch((void *) fn, was, bytes))
		return 2;
	if (hk_use("unhooked", fn, pg, 500) || hk_use("the relocated copy, unhooked", hk_orig, pg, 100))
		return 1;
	return hk_calls == 1000 ? 0 : fail("the hook still runs after it was taken off");
}

static int c_hook_reloc(void)
{
	static const struct { long (*fn)(long); const char *name; } st[] = {
		{ hk_a14, "Android 14 stub" }, { hk_a14_bti, "Android 14 stub with bti" },
		{ hk_ndk, "newer stub" },
	};
	volatile int *branches = map_shared(PG);
	char what[80];
	int i, s;
	pid_t pid;

	if (!branches)
		return fail("mmap: %s", strerror(errno));
	for (i = 0; i < 6; i++) {
		snprintf(what, sizeof(what), "%d bytes of the %s hooked", i & 1 ? 16 : 12, st[i / 2].name);
		pid = fork();
		if (pid == 0)
			_exit(hk_child(st[i / 2].fn, i & 1 ? 16 : 12, branches));
		s = pid > 0 ? wait_status(pid) : -2;
		if (WIFEXITED(s) && WEXITSTATUS(s) == 2 && !S->failed)
			return skip("no writable text or no executable memory here");
		if (WIFSIGNALED(s))
			return fail("%s: child died of signal %d: %s", what, WTERMSIG(s), S->step);
		if (s)
			return fail("%s: wait status %#x", what, s);
	}
	if (*branches)
		note("%d of 6 hot stubs read as a branch", *branches);
	else if (has_svc)
		note("no stub was rewritten, so no rewritten one was hooked");
	return 0;
}
#endif

/* ---- seccomp ---- */

/*
 * getsid: EXDEV if the filter's instruction_pointer is in the program's
 * text, ENOTTY if it is not; or what other says. Everything else is allowed.
 */
static int sc_install(unsigned int action, int tsync)
{
	unsigned int lo = (ul) __executable_start, hi = (ul) __executable_start >> 32, end = (ul) etext;
	struct sock_filter byip[] = {
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_getsid, 0, 7),
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer) + 4),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, hi, 0, 4),
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer)),
		BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo, 0, 2),
		BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, end, 1, 0),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EXDEV),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOTTY),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
	};
	struct sock_filter act[] = {
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_getsid, 0, 1),
		BPF_STMT(BPF_RET | BPF_K, action),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
	};
	struct sock_fprog prog = { sizeof(byip) / sizeof(byip[0]), byip };

	if (action) {
		prog.len = sizeof(act) / sizeof(act[0]);
		prog.filter = act;
	}
	if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0))
		return -1;
	return syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER,
		       tsync ? SECCOMP_FILTER_FLAG_TSYNC : 0, &prog);
}

static volatile int sc_ready, sc_on;

/* hot in the stub when another thread puts the filter on it */
static void *sc_thread(void *arg)
{
	long r;
	int on, e;

	(void) arg;
	for (;;) {
		on = __atomic_load_n(&sc_on, __ATOMIC_ACQUIRE);
		errno = 0;
		r = getsid(0);
		e = errno;
		sc_ready++;
		if (on && (r != -1 || e != EXDEV))
			return (void *) (long) fail("another thread's getsid() returned %ld errno %d after a "
						    "TSYNC filter was set", r, e);
		if (on)
			return NULL;
		if (r < 0 && e != EXDEV)
			return (void *) (long) fail("getsid() returned %ld errno %d", r, e);
	}
}

static int c_seccomp_errno(void)
{
	pid_t pp = getppid(), tid = gettid();
	pthread_t t;
	void *bad;
	long r;
	int k;

	if (pthread_create(&t, NULL, sc_thread, NULL))
		return fail("pthread_create: %s", strerror(errno));
	for (k = 0; k < 500 || sc_ready < 500; k++)
		if (calls_ok("before the filter", pp, tid))
			return 1;
	if (sc_install(0, 1))
		return skip("seccomp: %s", strerror(errno));
	__atomic_store_n(&sc_on, 1, __ATOMIC_RELEASE);
	for (k = 0; k < 500; k++) {
		errno = 0;
		r = getsid(0);
		if (r != -1 || errno != EXDEV)
			return fail("getsid() under an ERRNO filter returned %ld errno %d, want errno %d "
				    "(%d: the filter saw a pc outside the program)", r, errno, EXDEV, ENOTTY);
		errno = 0;
		if (getppid() != pp || raw_tid() != tid || getpgid(NOPID) != -1 || errno != ESRCH)
			return fail("a call the filter allows went wrong");
	}
	pthread_join(t, &bad);
	return bad != NULL;
}

static volatile int st_hits, st_nr;
static volatile ul st_call, st_pc;

static void on_sys(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = ucv;

	(void) sig;
	st_hits++;
	st_nr = si->si_syscall;
	st_call = (ul) si->si_call_addr;
	st_pc = UC_PC(uc);
	UC_RET(uc) = 4242;
}

static int c_seccomp_trap(void)
{
	pid_t pid, pp = getppid(), tid = gettid();
	long r;
	int k, st;

	for (k = 0; k < 500; k++)
		if (calls_ok("before the filter", pp, tid))
			return 1;
	handle(SIGSYS, on_sys, 0);
	if (sc_install(SECCOMP_RET_TRAP, 0))
		return skip("seccomp: %s", strerror(errno));
	for (k = 0; k < 200; k++) {
		r = getsid(0);
		if (st_hits != k + 1)
			return fail("getsid() under a TRAP filter: %d SIGSYS, want %d", st_hits, k + 1);
		if (st_nr != SYS_getsid || !in_text(st_call) || !in_text(st_pc))
			return fail("SIGSYS for syscall %d at %#lx, pc %#lx", st_nr, st_call, st_pc);
		if (r != 4242)
			return fail("the SIGSYS handler set the result to 4242, getsid() returned %ld", r);
	}
	pid = fork();
	if (pid == 0) {
		if (sc_install(SECCOMP_RET_KILL_PROCESS, 0))
			_exit(3);
		getsid(0);
		_exit(4);
	}
	st = pid > 0 ? wait_status(pid) : -2;
	if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGSYS)
		return fail("a KILL_PROCESS filter in a fork child: wait status %#x", st);
	return 0;
}

/* ---- shootdown ---- */

/* no syscalls while waiting: a way into the kernel would hide a missing shootdown */
static ul ticks(void)
{
#ifdef __aarch64__
	ul c;

	asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c));
	return c;
#else
	return __rdtsc();
#endif
}

static ul ticks_us(int us)
{
#ifdef __aarch64__
	ul f;

	asm volatile("mrs %0, cntfrq_el0" : "=r" (f));
	return f / 1000 * us / 1000;
#else
	return 2500UL * us;		/* near enough */
#endif
}

enum { SD_MPROTECT, SD_MUNMAP, SD_DONTNEED, NSD };
static ul *volatile sd_page;
static volatile int sd_op, sd_gone, sd_fault, sd_stale, sd_new, sd_stop;
static volatile long sd_hits;

/*
 * An access that begins after sd_gone was seen, so after the call that took
 * the page away has returned, must not find the old page: not even once.
 */
static void *sd_thread(void *arg)
{
	(void) arg;
	if (sigsetjmp(jb, 1)) {
		sd_fault = 1;
		return NULL;
	}
	jb_armed = 1;
	while (!sd_stop) {
		int gone = __atomic_load_n(&sd_gone, __ATOMIC_ACQUIRE);

		if (sd_op == SD_MPROTECT) {
			__atomic_store_n(sd_page, 1, __ATOMIC_RELEASE);
			sd_stale += gone;
		} else if (__atomic_load_n(sd_page, __ATOMIC_ACQUIRE)) {
			sd_stale += gone;
		} else if (gone) {
			sd_new = 1;		/* DONTNEED: a new, zero page */
		}
		sd_hits++;
	}
	return NULL;
}

static int sd_spin(long more, int us)
{
	ul t0 = ticks(), lim = ticks_us(us);
	long h0 = sd_hits;

	while (ticks() - t0 < lim)
		if (sd_hits - h0 >= more || sd_fault)
			return ticks() - t0 < lim;	/* else we were off the CPU meanwhile */
	return 0;
}

static int c_shootdown(void)
{
	static const char *const what[NSD] = { "mprotect", "munmap", "MADV_DONTNEED" };
	long end = until(300);
	int k = 0, tested = 0, i, r, together;
	pthread_t t;

	do {
		sd_op = k % NSD;
		sd_page = map_anon(PG);
		if (!sd_page)
			return fail("mmap: %s", strerror(errno));
		*sd_page = 1;
		sd_gone = sd_fault = sd_stale = sd_new = sd_stop = 0;
		sd_hits = 0;
		STEP("the reader starting");
		if (pthread_create(&t, NULL, sd_thread, NULL))
			return fail("pthread_create: %s", strerror(errno));
		while (sd_hits < 100)
			usleep(100);
		/* both on a CPU right now? 50 us are shorter than any time slice */
		for (i = 0, together = 0; i < 2000 && !together; i++)
			together = sd_spin(100, 50);
		STEP(what[sd_op]);
		r = sd_op == SD_MPROTECT ? mprotect(sd_page, PG, PROT_READ) :
		    sd_op == SD_MUNMAP ? munmap(sd_page, PG) : madvise(sd_page, PG, MADV_DONTNEED);
		__atomic_store_n(&sd_gone, 1, __ATOMIC_RELEASE);
		if (r)
			return fail("%s: %s", what[sd_op], strerror(errno));
		for (i = 0; i < 300 && !sd_fault && !sd_stale && !sd_new; i++)
			sd_spin(1000, 10000);
		if (sd_stale)
			return fail("another thread still used the page after %s had returned", what[sd_op]);
		if (sd_op == SD_DONTNEED ? sd_fault : sd_new)
			return fail("%s: the other thread %s", what[sd_op],
				    sd_fault ? "faulted" : "read a new page");
		tested += together && (sd_fault || sd_new);
		sd_stop = 1;
		pthread_join(t, NULL);
		if (sd_op != SD_MUNMAP)
			munmap(sd_page, PG);
	} while (++k < 6 || now_ms() < end);
	if (!tested && !quick)
		note("the two threads never ran at the same time (one CPU, or a busy one)");
	return 0;
}

/* ---- stress: everything at once ---- */

#define MX_THR 4
#define MX_OWN 32
static struct mix {
	pthread_mutex_t mu;
	long counter, adds[MX_THR];
	volatile int stop;
	volatile pid_t tid[MX_THR];
	ul *fixed;			/* never written after the start */
} mx;
static long mx_end;

static void *mx_short(void *arg)
{
	return (void *) (long) calls_ok("short thread", *(pid_t *) arg, gettid());
}

static int mx_op(int id, unsigned int *seed, pid_t pp, pid_t tid, ul *own, ul *gen)
{
	unsigned int k, n, op = rnd(seed) % 12;
	char out[100], in[100];
	struct timespec d = { 0, 50000 };
	pid_t me = getpid(), pid;
	pthread_t t;
	int p[2], word = 0;
	void *r;
	ul *m;

	switch (op) {
	case 0:
	case 1:
		for (k = 0; k < 100; k++)
			if (calls_ok("stress thread", pp, tid))
				return 1;
		return t_mine == id ? 0 : fail("stress thread %d reads __thread %ld", id, t_mine);
	case 2:
		n = 1 + rnd(seed) % 32;
		m = map_anon(n * PG);
		if (!m)
			return fail("stress mmap: %s", strerror(errno));
		fill(m, n, 500 + n);
		if (mprotect(m, n * PG, PROT_READ))
			return fail("stress mprotect: %s", strerror(errno));
		if (verify("stress, own mapping", m, n, 500 + n))
			return 1;
		return munmap(m, n * PG) ? fail("stress munmap: %s", strerror(errno)) : 0;
	case 3:
		pid = fork();
		if (pid == 0) {
			if (child_ident(me) ||
			    verify("stress fork child, memory its thread wrote", own, MX_OWN, *gen) ||
			    verify("stress fork child, common memory", mx.fixed, 64, 900))
				_exit(1);
			fill(own, MX_OWN, 1);
			fill(mx.fixed, 64, 2);
			_exit(calls_ok("stress fork child", me, getpid()));
		}
		return wait_exit(pid, 0, "stress fork child");
	case 4:
		if (pthread_create(&t, NULL, mx_short, &pp))
			return fail("stress pthread_create: %s", strerror(errno));
		return pthread_join(t, &r) || r ? fail("stress short thread") : 0;
	case 5:
		if (pipe(p))
			return fail("stress pipe: %s", strerror(errno));
		memset(out, 'a' + id, sizeof(out));
		if (write(p[1], out, sizeof(out)) != sizeof(out) ||
		    read(p[0], in, sizeof(in)) != sizeof(in) || memcmp(in, out, sizeof(in)))
			return fail("stress pipe gave back something else");
		return close(p[0]) || close(p[1]) ? fail("stress close: %s", strerror(errno)) : 0;
	case 6:
	case 7:
		for (k = 0; k < 20; k++) {
			pthread_mutex_lock(&mx.mu);
			mx.counter++;
			pthread_mutex_unlock(&mx.mu);
			mx.adds[id]++;
		}
		return 0;
	case 8:
		n = mx.tid[rnd(seed) % MX_THR];
		if (n)
			syscall(SYS_tgkill, me, n, SIGUSR1);
		return 0;
	case 9:
		return nanosleep(&d, NULL) && errno != EINTR ? fail("stress nanosleep: %s",
								    strerror(errno)) : 0;
	case 10:
		if (syscall(SYS_futex, &word, FUTEX_WAKE_PRIVATE, 1, NULL, NULL, 0))
			return fail("stress futex wake: %s", strerror(errno));
		return sched_yield();
	default:
		if (verify("stress, memory of one thread", own, MX_OWN, *gen))
			return 1;
		fill(own, MX_OWN, ++*gen);
		return verify("stress, common memory", mx.fixed, 64, 900);
	}
}

static void *mx_thread(void *arg)
{
	int id = (int) (long) arg, err = 0;
	pid_t pp = getppid(), tid = gettid();
	unsigned int seed = tid * 7919 + 1;
	ul *own = map_anon(MX_OWN * PG), gen = 1000;

	if (!own)
		return (void *) (long) fail("stress mmap: %s", strerror(errno));
	t_mine = id;
	mx.tid[id] = raw_tid();
	fill(own, MX_OWN, gen);
	while (!err && !mx.stop && now_ms() < mx_end)
		err = mx_op(id, &seed, pp, tid, own, &gen);
	if (err)
		mx.stop = 1;
	return (void *) (long) err;
}

/* one process whose threads do all of it to each other */
static int mx_process(void)
{
	pthread_t t[MX_THR];
	long i, sum = 0;
	int bad = 0;
	void *r;

	sg_ppid = getppid();
	handle(SIGUSR1, on_count, SA_RESTART);
	pthread_mutex_init(&mx.mu, NULL);
	mx.fixed = map_anon(64 * PG);
	if (!mx.fixed)
		return fail("stress mmap: %s", strerror(errno));
	fill(mx.fixed, 64, 900);
	for (i = 0; i < MX_THR; i++)
		if (pthread_create(&t[i], NULL, mx_thread, (void *) i))
			return fail("stress pthread_create: %s", strerror(errno));
	for (i = 0; i < MX_THR; i++) {
		if (pthread_join(t[i], &r) || r)
			bad = 1;
		sum += mx.adds[i];
	}
	if (!bad && sum != mx.counter)
		bad = fail("stress: %ld increments under a mutex made %ld", sum, mx.counter);
	return bad || sg_verdict("stress");
}

static int run_child(int (*fn)(void), int slot, int limit_s, long *ms);
static int mx_checks(void);

static int stress_s = 10;

/*
 * Half of the processes are mx_process(); the other half take the checks
 * above in random order, each in a child of its own as always.
 */
static int c_stress(void)
{
	int n = ncpu < 4 ? 4 : ncpu > 6 ? 6 : ncpu, i, st, bad = 0;
	struct slot *mine = S;
	pid_t pid[NSLOT];

	mx_end = now_ms() + stress_s * 1000L;
	quick = 1;
	for (i = 0; i < n; i++) {
		pid[i] = fork();
		if (pid[i] == 0) {
			S = &sh->slot[1 + i];
			memset(S, 0, sizeof(*S));
			_exit(i & 1 ? mx_checks() : mx_process());
		}
	}
	for (i = 0; i < n; i++) {
		if (pid[i] < 0)
			continue;
		st = wait_status(pid[i]);
		if (WIFEXITED(st) && !WEXITSTATUS(st))
			continue;
		S = mine;
		if (sh->slot[1 + i].failed)
			bad = fail("%s", sh->slot[1 + i].msg);
		else
			bad = fail("%s process: wait status %#x", i & 1 ? "checks" : "threads", st);
	}
	return bad;
}

/* ---- the counters the kernel keeps ---- */

static long before_lost = -1, before_died = -1;

/* the kernel's own bookkeeping of host processes gone wrong; -1: no such line */
static void read_lost(long *lost, long *died)
{
	char path[96], line[512], *p;
	FILE *f;

	*lost = *died = -1;
	snprintf(path, sizeof(path), "%s/cohost", proc_root);
	f = fopen(path, "r");
	if (!f)
		return;
	while (fgets(line, sizeof(line), f)) {
		if (!strncmp(line, "lost ", 5))
			*lost = atol(line + 5);
		if (!strncmp(line, "reaper ", 7) && (p = strstr(line, " died ")))
			*died = atol(p + 6);
	}
	fclose(f);
}

static int c_counters(void)
{
	long lost, died;

	if (before_lost < 0)
		return skip("no /proc/cohost");
	read_lost(&lost, &died);
	if (lost != before_lost || died != before_died)
		return fail("/proc/cohost: lost %ld -> %ld, died %ld -> %ld during the run", before_lost, lost,
			    before_died, died);
	return 0;
}

/* ---- the list ---- */

static const struct check {
	const char *name;
	int (*fn)(void);
	int stress;			/* also one of the stress phase's */
} checks[] = {
	{ "sys-values", c_sys_values, 1 },
	{ "sys-args", c_sys_args, 1 },
#ifdef __aarch64__
	{ "regs", c_regs, 1 },
	{ "tls-swap", c_tls_swap, 1 },
#endif
	{ "threads", c_threads, 1 },
	{ "thread-churn", c_thread_churn, 1 },
	{ "exit-group", c_exit_group, 1 },
	{ "sig-timer", c_sig_timer, 1 },
	{ "sig-tgkill", c_sig_tgkill, 1 },
	{ "sig-nested", c_sig_nested, 1 },
	{ "sig-restart", c_sig_restart, 1 },
	{ "sig-altstack", c_sig_altstack, 1 },
	{ "sig-longjmp", c_sig_longjmp, 1 },
	{ "sig-edit", c_sig_edit, 1 },
	{ "fork-mem", c_fork_mem, 1 },
	{ "fork-threads", c_fork_threads, 1 },
	{ "fork-snapshot", c_fork_snapshot, 1 },
	{ "fork-chain", c_fork_chain, 1 },
	{ "fork-shared", c_fork_shared, 1 },
	{ "fork-maps", c_fork_maps, 1 },
	{ "fork-parent-maps", c_fork_parent_maps, 1 },
	{ "remap-tables", c_remap_tables, 1 },
	{ "populate-tables", c_populate_tables, 1 },
	{ "fork-vmas", c_fork_vmas, 1 },
	{ "fork-exec", c_fork_exec, 1 },
	{ "ptrace-step", c_ptrace_step, 1 },
	{ "ptrace-change", c_ptrace_change, 1 },
	{ "ptrace-text", c_ptrace_text, 1 },
	{ "text-hook", c_text_hook, 1 },
#ifdef __aarch64__
	{ "hook-reloc", c_hook_reloc, 1 },
#endif
	{ "seccomp-errno", c_seccomp_errno, 1 },
	{ "seccomp-trap", c_seccomp_trap, 1 },
	{ "shootdown", c_shootdown, 1 },
	{ "stress", c_stress, 0 },
	{ "counters", c_counters, 0 },
};
#define NCHECKS ((int) (sizeof(checks) / sizeof(checks[0])))

static int mx_checks(void)
{
	struct slot *mine = S;
	int slot = mine - sh->slot, r;
	unsigned int seed = getpid() * 31 + 1;
	char what[240];
	long ms;

	prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
	while (now_ms() < mx_end) {
		const struct check *c = &checks[rnd(&seed) % NCHECKS];

		if (!c->stress)
			continue;
		r = run_child(c->fn, slot, CHECK_LIMIT_S, &ms);
		S = mine;
		if (r != 1)
			continue;
		snprintf(what, sizeof(what), "%s: %.200s", c->name, mine->msg);
		mine->failed = 0;
		return fail("%s", what);
	}
	mine->failed = 0;
	return 0;
}

/*
 * One check in a child, and process group, of its own: 0 ok, 1 failed, 2
 * skipped, the text in its slot. Whatever it left behind is killed.
 */
static int run_child(int (*fn)(void), int slot, int limit_s, long *ms)
{
	struct slot *s = &sh->slot[slot];
	long t0 = now_ms(), end = t0 + limit_s * 1000L;
	int st = 0, nap = 200, i;
	pid_t pid, r;

	memset(s, 0, sizeof(*s));
	S = s;
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		int rc;

		setpgid(0, 0);
		s->pgid = getpid();
		catch_faults();
		rc = fn();
		fflush(stdout);
		_exit(rc == 2 && !s->failed ? 2 : rc || s->failed ? 1 : 0);
	}
	if (pid < 0) {
		*ms = 0;
		return fail("fork: %s", strerror(errno));
	}
	setpgid(pid, pid);
	s->pgid = pid;
	while ((r = waitpid(pid, &st, WNOHANG)) == 0 && now_ms() < end) {
		usleep(nap);
		if (nap < 5000)
			nap += nap / 2;
	}
	*ms = now_ms() - t0;
	kill(-pid, SIGKILL);
	s->pgid = 0;
	for (i = slot ? NSLOT : 1; i < NSLOT; i++)	/* checks the stress phase had running */
		if (sh->slot[i].pgid > 0) {
			kill(-sh->slot[i].pgid, SIGKILL);
			sh->slot[i].pgid = 0;
		}
	if (r == 0) {
		waitpid(pid, &st, 0);
		if (!s->failed)
			return fail("hung, killed after %d s%s%s", limit_s, s->step ? ": " : "",
				    s->step ? s->step : "");
		return 1;
	}
	while (waitpid(-1, NULL, WNOHANG) > 0)
		;				/* orphans: we are their reaper */
	if (WIFSIGNALED(st) && !s->failed)
		return fail("died of signal %d%s%s", WTERMSIG(st), s->step ? ": " : "",
			    s->step ? s->step : "");
	if (r == pid && WIFEXITED(st) && WEXITSTATUS(st) == 0)
		return 0;
	if (r == pid && WIFEXITED(st) && WEXITSTATUS(st) == 2)
		return 2;
	return fail("wait %d status %#x", r, st);
}

/* ---- measurement ---- */

#define BATCHES 15

static int cmp_long(const void *a, const void *b)
{
	long x = *(const long *) a, y = *(const long *) b;

	return x < y ? -1 : x > y;
}

static void say_speed(const char *item, long *v, int n, double per)
{
	if (n <= 0)
		return;
	qsort(v, n, sizeof(*v), cmp_long);
	printf("SPEED %s %.1f\n", item, v[n / 2] / per);
	fflush(stdout);
}

/* a cheap operation: batches of at least 1 ms, at most about 0.3 s in all */
static void speed_loop(const char *item, void (*op)(long n))
{
	long v[BATCHES], n = 16, t, end;
	int i;

	STEP(item);
	op(64);
	for (;; n *= 2) {
		t = now_ns();
		op(n);
		t = now_ns() - t;
		if (t > 1000000 || n > 1 << 24)
			break;
	}
	end = now_ms() + 300;
	for (i = 0; i < BATCHES && (i < 3 || now_ms() < end); i++) {
		t = now_ns();
		op(n);
		v[i] = now_ns() - t;
	}
	say_speed(item, v, i, n);
}

/* one round at a time, n of them or as many as fit in ms; round() returns ns, or -1 */
static void speed_rounds(const char *item, long (*round)(void), int n, int ms, double per)
{
	long v[1000], end = now_ms() + ms;
	int i;

	STEP(item);
	round();
	for (i = 0; i < n && i < 1000 && (i < 5 || now_ms() < end); i++) {
		v[i] = round();
		if (v[i] < 0) {
			fail("%s: a round failed: %s", item, strerror(errno));
			return;
		}
	}
	say_speed(item, v, i, per);
}

static int sp_zero = -1, sp_pipe[2], sp_word;
static ul *volatile sp_mem;
static struct { volatile long ns; } *sp_sh;

static void op_getpid(long n)
{
	while (n--)
		syscall(SYS_getpid);
}

static void op_getppid(long n)
{
	while (n--)
		getppid();
}

static void op_read_zero(long n)
{
	char c;

	while (n--)
		if (read(sp_zero, &c, 1) != 1)
			fail("read of /dev/zero: %s", strerror(errno));
}

static void op_clock(long n)
{
	struct timespec t;

	while (n--)
		clock_gettime(CLOCK_MONOTONIC, &t);
}

static void op_wake(long n)
{
	while (n--)
		syscall(SYS_futex, &sp_word, FUTEX_WAKE_PRIVATE, 1, NULL, NULL, 0);
}

static long rd_read_pipe(void)
{
	static char buf[4096];
	char c;
	long t;
	int i;

	if (write(sp_pipe[1], buf, 1000) != 1000)
		return -1;
	t = now_ns();
	for (i = 0; i < 1000; i++)
		if (read(sp_pipe[0], &c, 1) != 1)
			return -1;
	return now_ns() - t;
}

static long touch(int npages, int stride)
{
	size_t len = (size_t) npages * stride * PG, i;
	char *m = map_anon(len);
	long t;

	if (!m)
		return -1;
	madvise(m, len, MADV_NOHUGEPAGE);
	t = now_ns();
	for (i = 0; i < len; i += stride * PG)
		*(volatile char *) (m + i) = 1;
	t = now_ns() - t;
	munmap(m, len);
	return t;
}

static long rd_touch_sparse(void)
{
	return touch(256, 32);
}

static long rd_touch_dense(void)
{
	return touch(1024, 1);
}

static long rd_fork(void)
{
	long t = now_ns();
	pid_t pid = fork();

	if (pid == 0)
		_exit(0);
	return pid < 0 || wait_status(pid) ? -1 : now_ns() - t;
}

static long fork_touch(int write)
{
	long t = now_ns();
	pid_t pid = fork();
	ul s = 0;
	int i;

	if (pid == 0) {
		long t1 = now_ns();

		for (i = 0; i < 256; i++) {
			volatile ul *p = sp_mem + i * PGW;

			if (write)
				*p = i;
			else
				s += *p;
		}
		sp_sh->ns = now_ns() - t1;
		_exit(s == 1);
	}
	return pid < 0 || wait_status(pid) ? -1 : now_ns() - t;
}

static long rd_fork_touch(void)
{
	return fork_touch(1);
}

static long rd_child_write(void)
{
	return fork_touch(1) < 0 ? -1 : sp_sh->ns;
}

static long rd_child_read(void)
{
	return fork_touch(0) < 0 ? -1 : sp_sh->ns;
}

static long rd_exec(void)
{
	char *argv[] = { self, (char *) "exit0", NULL }, *envp[] = { NULL };
	long t = now_ns();
	pid_t pid = fork();

	if (pid == 0) {
		execve(self, argv, envp);
		_exit(1);
	}
	return pid < 0 || wait_status(pid) ? -1 : now_ns() - t;
}

static void *nop_thread(void *arg)
{
	return arg;
}

static long rd_thread(void)
{
	long t = now_ns();
	pthread_t th;

	if (pthread_create(&th, NULL, nop_thread, NULL) || pthread_join(th, NULL))
		return -1;
	return now_ns() - t;
}

static int rt_a[2], rt_b[2];

static long rd_pipe_rt(void)
{
	long t = now_ns();
	int i;

	for (i = 0; i < 20; i++)
		if (put1(rt_a[1]) || get1(rt_b[0]))
			return -1;
	return now_ns() - t;
}

static pthread_mutex_t cv_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv_c = PTHREAD_COND_INITIALIZER;
static int cv_turn;

static void *cv_thread(void *arg)
{
	(void) arg;
	pthread_mutex_lock(&cv_mu);
	while (cv_turn >= 0) {
		while (!cv_turn)
			pthread_cond_wait(&cv_c, &cv_mu);
		if (cv_turn > 0) {
			cv_turn = 0;
			pthread_cond_signal(&cv_c);
		}
	}
	pthread_mutex_unlock(&cv_mu);
	return NULL;
}

static long rd_condvar(void)
{
	long t = now_ns();
	int i;

	pthread_mutex_lock(&cv_mu);
	for (i = 0; i < 20; i++) {
		cv_turn = 1;
		pthread_cond_signal(&cv_c);
		while (cv_turn)
			pthread_cond_wait(&cv_c, &cv_mu);
	}
	pthread_mutex_unlock(&cv_mu);
	return now_ns() - t;
}

static long rd_sleep(void)
{
	struct timespec d = { 0, 50000 };
	long t = now_ns();

	nanosleep(&d, NULL);
	return now_ns() - t - 50000;
}

static int m_speed(void)
{
	pthread_t th;
	pid_t pid;
	char *big;

	sp_sh = map_shared(PG);
	sp_mem = map_anon(256 * PG);
	if (!sp_sh || !sp_mem || pipe(sp_pipe) || pipe(rt_a) || pipe(rt_b))
		return fail("setup: %s", strerror(errno));
	fill(sp_mem, 256, 1);

	speed_loop("getpid_syscall", op_getpid);
	speed_loop("getppid_stub", op_getppid);
	sp_zero = open("/dev/zero", O_RDONLY);
	if (sp_zero < 0) {			/* no /dev yet: a node of our own */
		char path[] = "/cohost-speed-zero";

		if (!mknod(path, S_IFCHR | 0600, makedev(1, 5))) {
			sp_zero = open(path, O_RDONLY);
			unlink(path);
		}
	}
	if (sp_zero >= 0)
		speed_loop("read1_zero", op_read_zero);
	speed_rounds("read1_pipe", rd_read_pipe, 50, 300, 1000);
	speed_loop("clock_gettime", op_clock);
	speed_loop("futex_wake_none", op_wake);
	speed_rounds("touch_sparse_page", rd_touch_sparse, 50, 300, 256);
	speed_rounds("touch_dense_page", rd_touch_dense, 50, 300, 1024);
	speed_rounds("fork_exit_wait", rd_fork, 60, 800, 1);
	speed_rounds("fork_touch256_exit_wait", rd_fork_touch, 40, 800, 1);
	speed_rounds("fork_child_write_page", rd_child_write, 30, 600, 256);
	speed_rounds("fork_child_read_page", rd_child_read, 30, 600, 256);
	big = map_anon(32 << 20);
	if (big) {
		madvise(big, 32 << 20, MADV_NOHUGEPAGE);
		memset(big, 1, 32 << 20);
		speed_rounds("fork_exit_wait_32m", rd_fork, 30, 600, 1);
		munmap(big, 32 << 20);
	}
	if (self[0])
		speed_rounds("fork_exec_wait", rd_exec, 30, 800, 1);
	speed_rounds("thread_create_join", rd_thread, 100, 300, 1);

	pid = fork();
	if (pid == 0) {
		char c;

		close(rt_a[1]);
		while (read(rt_a[0], &c, 1) == 1)
			put1(rt_b[1]);
		_exit(0);
	}
	if (pid < 0)
		return fail("fork: %s", strerror(errno));
	speed_rounds("pipe_round_trip", rd_pipe_rt, 50, 500, 20);
	close(rt_a[1]);
	wait_status(pid);

	if (pthread_create(&th, NULL, cv_thread, NULL))
		return fail("pthread_create: %s", strerror(errno));
	speed_rounds("condvar_round_trip", rd_condvar, 50, 500, 20);
	pthread_mutex_lock(&cv_mu);
	cv_turn = -1;
	pthread_cond_signal(&cv_c);
	pthread_mutex_unlock(&cv_mu);
	pthread_join(th, NULL);
	speed_rounds("sleep50us_overshoot", rd_sleep, 500, 500, 1);
	return S->failed;
}

/* ---- start and end ---- */

static int read_file(const char *name, char *buf, int len)
{
	char path[96];
	int fd, n = 0, r;

	snprintf(path, sizeof(path), "%s/%s", proc_root, name);
	fd = open(path, O_RDONLY);
	if (fd < 0)
		return -1;
	while (n < len - 1 && (r = read(fd, buf + n, len - 1 - n)) > 0)
		n += r;
	buf[n] = 0;
	close(fd);
	return n;
}

static char big_buf[65536];

static int has_line(const char *text, const char *start)
{
	const char *p = text;
	size_t n = strlen(start);

	while (p && *p) {
		if (!strncmp(p, start, n))
			return 1;
		p = strchr(p, '\n');
		if (p)
			p++;
	}
	return 0;
}

/* which kernel this is, which switches it was given, which counters it has */
static void say_env(void)
{
	static const char *const sw[] = { "cohost", "cohost_svc", "cohost_lazy", "cohost_around",
		"um_tlb_batch", "cohost_tmpl", "cohost_park_us", "um_idle_poll_us", "cohost_prewake",
		"um_soft_ipi", "um_anon_contig", "um_host_huge" };
	static const char *const cnt[] = { "svc ", "lazy ", "tmpl ", "park ", "soft_ipi ",
		"anon_block ", "host_huge " };
	char cmd[4096], out[600] = "", me[40], *tok, *save;
	int stat = read_file("cohost", big_buf, sizeof(big_buf)) > 0, co, n = 0;
	unsigned int i;

	snprintf(me, sizeof(me), "task %d ", getpid());
	co = stat && has_line(big_buf, me);
	if (read_file("cmdline", cmd, sizeof(cmd)) > 0)
		for (tok = strtok_r(cmd, " \n", &save); tok; tok = strtok_r(NULL, " \n", &save)) {
			size_t l = strcspn(tok, "=");

			for (i = 0; i < sizeof(sw) / sizeof(sw[0]); i++)
				if (strlen(sw[i]) == l && !strncmp(tok, sw[i], l) && n < 500)
					n += snprintf(out + n, sizeof(out) - n, " %.60s", tok);
			if (!strncmp(tok, "cohost_svc=", 11))
				has_svc = atoi(tok + 11) > 0;
		}
	printf("cohost-speed: env: %s, %d cpus, switches given:%s\n",
	       co ? "co-hosted" : stat ? "not co-hosted, on a kernel with /proc/cohost" : "no /proc/cohost",
	       ncpu, n ? out : " none");
	if (stat) {
		n = 0;
		for (i = 0; i < sizeof(cnt) / sizeof(cnt[0]); i++)
			if (!has_line(big_buf, cnt[i]))
				n += snprintf(out + n, sizeof(out) - n, " %s", cnt[i]);
		if (n)
			printf("cohost-speed: env: /proc/cohost has no line for: %s\n", out);
	}
	fflush(stdout);
}

static void say_stats(void)
{
	static const char *const want[] = { "svc", "lazy", "tlb_mmaps", "tmpl", "park", "soft_ipi",
		"anon_block", "host_huge", "fault_", "fork_", "spawn" };
	char *p, *save;
	unsigned int i;
	int n = 0;

	if (read_file("cohost", big_buf, sizeof(big_buf)) > 0)
		for (p = strtok_r(big_buf, "\n", &save); p; p = strtok_r(NULL, "\n", &save))
			for (i = 0; i < sizeof(want) / sizeof(want[0]); i++)
				if (!strncmp(p, want[i], strlen(want[i]))) {
					printf("SPEED-STAT %s\n", p);
					n++;
					break;
				}
	if (!n)
		printf("SPEED-STAT none\n");
	fflush(stdout);
}

static void setup(const char *argv0)
{
	char link[96];
	ssize_t n;
	cpu_set_t cs;

	if (access("/proc/self", F_OK)) {
		snprintf(proc_root, sizeof(proc_root), "/cohost-speed-proc");
		mkdir(proc_root, 0755);
		proc_mine = !mount("proc", proc_root, "proc", 0, NULL);
		if (!proc_mine)
			printf("cohost-speed: note: no /proc and cannot mount one: %s\n", strerror(errno));
	}
	snprintf(link, sizeof(link), "%s/self/exe", proc_root);
	n = readlink(link, self, sizeof(self) - 1);
	if (n > 0)
		self[n] = 0;
	else
		snprintf(self, sizeof(self), "%s", argv0[0] == '/' ? argv0 : "");
	if (!sched_getaffinity(0, sizeof(cs), &cs))	/* no /sys here for sysconf() */
		ncpu = CPU_COUNT(&cs);
	vdso = getauxval(AT_SYSINFO_EHDR);
#ifdef __aarch64__
	{
		unsigned int *w = (unsigned int *) (void *) getppid;
		int i;

		for (i = 0; i < 6 && !ppid_svc; i++)
			if (w[i] == SVC_WORD)
				ppid_svc = &w[i];
	}
#endif
}

static void teardown(void)
{
	if (proc_mine)
		umount2(proc_root, MNT_DETACH);
	if (strcmp(proc_root, "/proc"))
		rmdir(proc_root);
}

static void on_alarm(int sig)
{
	static const char m[] = "cohost-speed: supervisor: WRONG hung, giving up\n";

	(void) sig;
	(void) !write(1, m, sizeof(m) - 1);
	_exit(EXIT_BAD);
}

static int no_speed;

/* the runner: every check asked for, then the measurement */
static int runner(char **names, int nnames)
{
	char times[1024] = "";
	int i, j, r, tn = 0;
	long ms;

	prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
	signal(SIGPIPE, SIG_IGN);	/* a peer that failed and left is reported as that */
	read_lost(&before_lost, &before_died);
	for (i = 0; i <= NCHECKS; i++) {
		int measure = i == NCHECKS;
		const char *name = measure ? "measure" : checks[i].name;
		int limit = CHECK_LIMIT_S, want = !nnames;

		for (j = 0; j < nnames; j++)
			want |= !strcmp(names[j], name);
		if (!want || (measure && no_speed && !nnames))
			continue;
		if (!measure && checks[i].fn == c_stress) {
			if (stress_s <= 0)
				continue;
			limit = stress_s + 2 * CHECK_LIMIT_S;
		}
		sh->now = name;
		r = run_child(measure ? m_speed : checks[i].fn, 0, measure ? 60 : limit, &ms);
		sh->checks++;
		if (r == 1)
			sh->bad++;
		printf("cohost-speed: %s: %s%s\n", name, r == 1 ? "WRONG " : r ? "skipped " : "ok",
		       r ? sh->slot[0].msg : "");
		if (sh->slot[0].note[0])
			printf("cohost-speed: note: %s: %s\n", name, sh->slot[0].note);
		fflush(stdout);
		if (tn < 900)
			tn += snprintf(times + tn, sizeof(times) - tn, " %s %ld", name, ms);
	}
	printf("cohost-speed: note: ms per check:%s\n", times);
	say_stats();
	sh->all_done = 1;
	return 0;
}

int main(int argc, char **argv)
{
	int i, n = 0, st = 0, limit;
	char *names[64];
	pid_t pid, r;
	long end;

	if (argc > 1 && !strcmp(argv[1], "exit0"))
		return 0;
	if (argc > 1 && !strcmp(argv[1], "exec-child"))
		return exec_child();
#ifdef RELOC_DUMP
	return reloc_dump();
#endif
	setvbuf(stdout, NULL, _IOLBF, 0);
	for (i = 1; i < argc; i++) {
		if (isdigit((unsigned char) argv[i][0]))
			stress_s = atoi(argv[i]);
		else if (!strcmp(argv[i], "nospeed"))
			no_speed = 1;
		else if (n < 64)
			names[n++] = argv[i];
	}
	sh = map_shared(sizeof(*sh));
	if (!sh) {
		printf("cohost-speed: WRONG no shared memory: %s\ncohost-speed: 0 checks, 1 failed\n",
		       strerror(errno));
		return EXIT_BAD;
	}
	S = &sh->slot[0];
	setup(argv[0]);
	say_env();

	limit = 150 + 2 * stress_s;	/* some 15 s + stress when all is well */
	end = now_ms() + limit * 1000L;
	signal(SIGALRM, on_alarm);
	alarm(limit + 30);
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		alarm(0);
		signal(SIGALRM, SIG_DFL);
		setpgid(0, 0);
		_exit(runner(names, n));
	}
	r = pid;
	while (pid > 0 && (r = waitpid(pid, &st, WNOHANG)) == 0 && now_ms() < end)
		usleep(5000);
	if (r != pid || !WIFEXITED(st) || WEXITSTATUS(st) || !sh->all_done) {
		if (r == 0)
			printf("cohost-speed: runner: WRONG hung, killed after %d s, last in %s%s%s\n", limit,
			       sh->now ? sh->now : "its start", S->step ? ": " : "", S->step ? S->step : "");
		else
			printf("cohost-speed: runner: WRONG wait %d status %#x, last in %s\n", r, st,
			       sh->now ? sh->now : "its start");
		sh->checks++;
		sh->bad++;
		if (pid > 0) {
			for (i = 0; i < NSLOT; i++)
				if (sh->slot[i].pgid > 0)
					kill(-sh->slot[i].pgid, SIGKILL);
			kill(pid, SIGKILL);
			usleep(20000);
			waitpid(pid, NULL, WNOHANG);	/* not for ever: it may be stuck */
		}
	}
	teardown();
	printf("cohost-speed: %d checks, %d failed\n", sh->checks, sh->bad);
	fflush(stdout);
	return sh->bad || !sh->checks ? EXIT_BAD : EXIT_OK;
}
