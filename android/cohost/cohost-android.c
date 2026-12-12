/*
 * T3: the primitives Android leans on where a co-hosting bug would be
 * silent (a stale page, a lost signal, a wrong pid) or that R2/R3's real
 * daemons exercise poorly. One binary, built static (cohost-android) and
 * dynamic (cohost-android-dyn: ld-linux, libc and libgcc_s from /lib), run
 * three ways -- on the QEMU host, in classic UML and co-hosted -- so each
 * failure can be told apart from a test bug or a UML limit: the failure
 * sets must match, apart from the expected-fails marked XF_* below.
 *
 * Each item runs in a child of its own, bounded by alarm() and by a kill
 * from the parent, so a crash or a hang costs one item. Output: one line
 * per failure plus one summary per variant; exit 42 when nothing failed
 * that was not expected to.
 *
 *   cohost-android [dyn] [item...]   (no item: all; the static one then
 *                                     runs the dynamic one too)
 *   cohost-android fdbench           not an item: host fd-table timing, see
 *                                     fdbench() (R1-gate finding 9)
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <stddef.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <setjmp.h>
#include <time.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/ioctl.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/prctl.h>
#include <sys/uio.h>
#include <sys/ucontext.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/userfaultfd.h>
#include <linux/membarrier.h>
#include <linux/sched.h>
#include <linux/falloc.h>
#include <linux/android/binder.h>

#define PG 4096UL
#define XF_UML 1		/* fails in UML (both modes); none since 0056 (uffd-signal) */
/*
 * May fail in classic UML: a process spinning in user mode on another CPU
 * keeps its stub's old mapping of a page another process changed until
 * its next kernel entry -- classic mode has no cross-process shootdown
 * (C2.3 gave co-hosting one). A bounded window, at most a tick; a stale
 * read check of the T3 kind sees it.
 */
#define XF_CLASSIC 2

#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif
#ifndef MREMAP_DONTUNMAP
#define MREMAP_DONTUNMAP 4
#endif
#ifndef P_PIDFD
#define P_PIDFD 3
#endif

static char *M;			/* the current item's failure text */
static const char *T3DIR = "/cohost-t3";	/* a tmpfs of our own */
static char binder_dev[96];	/* set when binderfs could be mounted */
/*
 * proc: /proc, or a private mount when there is none (cohost-hello under
 * cohost_test runs before init has mounted anything; mounting /proc for
 * it would make vinit's own mount fail later)
 */
static char proc_root[64] = "/proc";
static int proc_mine;

static int fail(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(M, 240, fmt, ap);
	va_end(ap);
	return 1;
}

static int skip(const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(M, 240, fmt, ap);
	va_end(ap);
	return 2;
}

static long now_ms(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* spin (yielding) until cond, at most ms; the value of cond */
#define WAIT_FOR(cond, ms) ({ long _e = now_ms() + (ms); int _ok;			\
	while (!(_ok = !!(cond)) && now_ms() < _e) sched_yield(); _ok; })

/* one byte over a pipe: the control channel never is the memory under test */
static void put1(int fd, char c)
{
	if (write(fd, &c, 1) != 1)
		_exit(90);
}

static int get1(int fd, int ms)
{
	struct pollfd p = { fd, POLLIN, 0 };
	char c;

	if (poll(&p, 1, ms) != 1 || read(fd, &c, 1) != 1)
		return -1;
	return (unsigned char) c;
}

static int wait_child(pid_t pid, int ms)
{
	long end = now_ms() + ms;
	int st;

	while (now_ms() < end) {
		pid_t r = waitpid(pid, &st, WNOHANG);

		if (r == pid)
			return st;
		if (r < 0)
			return -2;
		usleep(2000);
	}
	kill(pid, SIGKILL);
	waitpid(pid, &st, 0);
	return -1;
}

static const char *st_str(int st)
{
	static char b[48];

	if (st == -1)
		return "timed out";
	if (WIFEXITED(st))
		snprintf(b, sizeof(b), "exit %d", WEXITSTATUS(st));
	else if (WIFSIGNALED(st))
		snprintf(b, sizeof(b), "signal %d", WTERMSIG(st));
	else
		snprintf(b, sizeof(b), "status %#x", st);
	return b;
}

/* SIGSEGV/SIGBUS caught into a per-thread jump buffer */
static __thread sigjmp_buf jb;
static __thread volatile int jb_sig;
static __thread void *volatile jb_addr;
static __thread volatile int jb_code;

static void on_fault(int sig, siginfo_t *si, void *uc)
{
	jb_sig = sig;
	jb_addr = si->si_addr;
	jb_code = si->si_code;
	siglongjmp(jb, 1);
}

static void catch_faults(void)
{
	struct sigaction sa = { .sa_sigaction = on_fault, .sa_flags = SA_SIGINFO | SA_NODEFER };

	sigaction(SIGSEGV, &sa, NULL);
	sigaction(SIGBUS, &sa, NULL);
}

/* read *p; 0 when it faulted (signal in jb_sig) */
static int try_read(volatile char *p, int *v)
{
	jb_sig = 0;
	if (sigsetjmp(jb, 0))		/* no mask: no syscall (SA_NODEFER) */
		return 0;
	*v = *p;
	return 1;
}

static void *map_anon(size_t n)
{
	void *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);

	return p == MAP_FAILED ? NULL : p;
}

/*
 * The stale-read checks: a process spins in user mode, no syscall, on a
 * page another process changes. Each entry into the kernel would sync its
 * mm and hide a missing shootdown, so the loop reads the counter register
 * for time, sigsetjmp saves no mask, and the writer says "my call has
 * returned" through a MAP_SHARED page that never changes (fl[0]). A read
 * of the old contents after that is stale.
 */
static inline unsigned long cnt(void)
{
	unsigned long c;

	asm volatile("isb; mrs %0, cntvct_el0" : "=r" (c));
	return c;
}

static unsigned long cnt_s(int s)
{
	unsigned long f;

	asm volatile("mrs %0, cntfrq_el0" : "=r" (f));
	return f * s;
}

/*
 * The writer and the spinning reader on CPUs of their own: on one CPU the
 * writer runs only once the reader is preempted, and the reader's way back
 * to user mode syncs its mm (nothing stale to see). Waking the writer
 * would otherwise put it on the reader's CPU.
 */
static void pin(int cpu)
{
	cpu_set_t c;

	if (sysconf(_SC_NPROCESSORS_ONLN) < 2)
		return;
	CPU_ZERO(&c);
	CPU_SET(cpu, &c);
	sched_setaffinity(0, sizeof(c), &c);
}

static volatile long *flags_page(void)
{
	void *p = mmap(NULL, PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);

	return p == MAP_FAILED ? NULL : p;
}

/* ---- MAP_SHARED between processes: a tmpfs file and a memfd ---- */

#define SH_N 16

static int shm_both(int fd)
{
	int a[2], b[2], st, i, bad = -1;
	volatile long *p;
	pid_t pid;

	if (ftruncate(fd, SH_N * PG) || pipe(a) || pipe(b))
		return fail("setup: %s", strerror(errno));
	pid = fork();
	if (pid == 0) {
		/* a mapping of its own, not one inherited through fork */
		volatile long *q = mmap(NULL, SH_N * PG, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);

		if (q == MAP_FAILED)
			_exit(3);
		put1(b[1], 'r');
		if (get1(a[0], 5000) != 'g')
			_exit(4);
		for (i = 0; i < SH_N; i++) {
			if (!WAIT_FOR(q[i * PG / 8] == 0xa000 + i, 3000))
				_exit(10 + i);
			q[i * PG / 8 + 1] = 0xb000 + i;
		}
		_exit(0);
	}
	p = mmap(NULL, SH_N * PG, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	if (p == MAP_FAILED)
		return fail("mmap: %s", strerror(errno));
	for (i = 0; i < SH_N; i++)
		(void) p[i * PG / 8];	/* both sides have the pages mapped first */
	if (get1(b[0], 5000) != 'r')
		return fail("child not ready (%s)", st_str(wait_child(pid, 100)));
	put1(a[1], 'g');
	for (i = 0; i < SH_N; i++)
		p[i * PG / 8] = 0xa000 + i;
	for (i = 0; i < SH_N && bad < 0; i++)
		if (!WAIT_FOR(p[i * PG / 8 + 1] == 0xb000 + i, 3000))
			bad = i;
	st = wait_child(pid, 5000);
	if (st != 0)
		return fail("other process: %s%s", st_str(st),
			    WIFEXITED(st) && WEXITSTATUS(st) >= 10 ? " (never saw our write)" : "");
	if (bad >= 0)
		return fail("its write to page %d never seen here", bad);
	for (i = 0; i < SH_N; i++) {
		long v[2];

		if (pread(fd, v, sizeof(v), i * PG) != sizeof(v) || v[0] != 0xa000 + i ||
		    v[1] != 0xb000 + i)
			return fail("file page %d reads %lx %lx", i, v[0], v[1]);
	}
	return 0;
}

static int it_shm_tmpfs(void)
{
	char path[128];
	int fd;

	snprintf(path, sizeof(path), "%s/shm", T3DIR);
	fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
	if (fd < 0)
		return fail("open %s: %s", path, strerror(errno));
	unlink(path);
	return shm_both(fd);
}

static int it_shm_memfd(void)
{
	int fd = memfd_create("t3-shm", 0);

	if (fd < 0)
		return fail("memfd_create: %s", strerror(errno));
	return shm_both(fd);
}

/*
 * The other process has the pages mapped and touched; this one changes
 * the file under it (how: 0 shrink, 1 punch a hole, 2 MADV_REMOVE). The
 * other must see SIGBUS past the end or zeros in the hole -- never the
 * old contents through a mapping nobody took down.
 */
static int file_change(int how)
{
	volatile long *fl = flags_page();
	int b[2], fd, st;
	char *p;
	pid_t pid;

	fd = memfd_create("t3-file", 0);
	if (!fl || fd < 0 || ftruncate(fd, 4 * PG) || pipe(b))
		return fail("setup: %s", strerror(errno));
	p = mmap(NULL, 4 * PG, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	if (p == MAP_FAILED)
		return fail("mmap: %s", strerror(errno));
	memset(p, 0x11, 4 * PG);
	pin(0);
	pid = fork();
	if (pid == 0) {
		volatile char *q = mmap(NULL, 4 * PG, PROT_READ, MAP_SHARED, fd, 0);
		unsigned long end;
		long stale = 0;
		int v, w, i, s = 0, res = 31;

		if (q == MAP_FAILED)
			_exit(3);
		for (i = 0; i < 4; i++)
			s += q[i * PG + 5];
		if (s != 4 * 0x11)
			_exit(4);
		catch_faults();
		pin(1);
		put1(b[1], 'r');
		for (end = cnt() + cnt_s(5); cnt() < end;) {
			long done = fl[0];

			__sync_synchronize();
			if (!try_read(q + 2 * PG + 5, &v)) {
				res = jb_sig == SIGBUS && jb_addr == q + 2 * PG + 5 ? 20 : 21;
				break;
			}
			if (v != 0x11) {
				res = v == 0 ? 30 : 32;
				break;
			}
			stale += !!done;
			fl[3] = 1;	/* spinning: no kernel entry since */
		}
		fl[1] = stale;
		if (!try_read(q + 5, &w) || w != 0x11)
			_exit(22);
		_exit(stale && (res == 20 || res == 30) ? 33 : res);
	}
	if (get1(b[0], 5000) != 'r' || !WAIT_FOR(fl[3], 5000))
		return fail("other process not ready (%s)", st_str(wait_child(pid, 100)));
	if (how == 0 && ftruncate(fd, PG))
		return fail("ftruncate: %s", strerror(errno));
	if (how == 1 && fallocate(fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, 2 * PG, PG))
		return fail("fallocate: %s", strerror(errno));
	if (how == 2 && madvise(p + 2 * PG, PG, MADV_REMOVE))
		return fail("madvise: %s", strerror(errno));
	__sync_synchronize();
	fl[0] = 1;
	st = wait_child(pid, 8000);
	if (!WIFEXITED(st) && st != -1)
		return fail("other process: %s", st_str(st));
	switch (st == -1 ? -1 : WEXITSTATUS(st)) {
	case 20:
		return how == 0 ? 0 : fail("SIGBUS inside the file");
	case 30:
		return how == 0 ? fail("read zeros past the end, no SIGBUS") : 0;
	case 31:
		return fail("read the old contents for 5 s (stale mapping)");
	case 33:
		return fail("%ld reads of the old contents after the change returned", fl[1]);
	case 21:
		return fail("a fault, but not SIGBUS at the address");
	case 22:
		return fail("page 0 lost");
	default:
		return fail("other process: %s", st_str(st));
	}
}

static int it_trunc_sigbus(void) { return file_change(0); }
static int it_punch_hole(void) { return file_change(1); }
static int it_madv_remove(void) { return file_change(2); }

/* ---- binder: a context manager and a client in two processes ---- */

static int bwr(int fd, void *w, size_t wn, void *r, size_t rn, size_t *got)
{
	struct binder_write_read b = {
		.write_size = wn, .write_buffer = (uintptr_t) w,
		.read_size = rn, .read_buffer = (uintptr_t) r,
	};
	int e;

	while ((e = ioctl(fd, BINDER_WRITE_READ, &b)) < 0 && errno == EINTR)
		;
	if (got)
		*got = b.read_consumed;
	return e;
}

/* the next BR_TRANSACTION or BR_REPLY into *t; -cmd for an error return */
static int binder_next(int fd, struct binder_transaction_data *t, int want)
{
	static __thread char rb[1024];
	static __thread size_t have, at;

	for (;;) {
		uint32_t cmd;

		if (at >= have) {
			at = 0;
			if (bwr(fd, NULL, 0, rb, sizeof(rb), &have))
				return -1000 - errno;
			continue;
		}
		memcpy(&cmd, rb + at, 4);
		at += 4;
		switch (cmd) {
		case BR_NOOP: case BR_TRANSACTION_COMPLETE: case BR_SPAWN_LOOPER:
			break;
		case BR_INCREFS: case BR_ACQUIRE: case BR_RELEASE: case BR_DECREFS:
			at += sizeof(struct binder_ptr_cookie);
			break;
		case BR_ERROR:
			at += 4;
			return -2;
		case BR_TRANSACTION: case BR_REPLY:
			memcpy(t, rb + at, sizeof(*t));
			at += sizeof(*t);
			if ((int) cmd != want)
				return -3;
			return 0;
		default:
			return -4;	/* BR_DEAD_REPLY, BR_FAILED_REPLY, ... */
		}
	}
}

static int binder_open(void)
{
	struct binder_version v;
	int fd = open(binder_dev, O_RDWR | O_CLOEXEC);

	if (fd < 0)
		return -1;
	if (ioctl(fd, BINDER_VERSION, &v) || v.protocol_version != BINDER_CURRENT_PROTOCOL_VERSION ||
	    mmap(NULL, 128 << 10, PROT_READ, MAP_PRIVATE, fd, 0) == MAP_FAILED) {
		close(fd);
		return -1;
	}
	return fd;
}

#define BN 200

static int it_binder(void)
{
	int a[2], fd, i, st, e;
	pid_t pid, me = getpid();

	if (!binder_dev[0])
		return skip("no binderfs");
	if (pipe(a))
		return fail("pipe");
	pid = fork();
	if (pid == 0) {
		/* the server: context manager, replies value + 1, checks the sender */
		struct binder_transaction_data t;
		uint32_t looper = BC_ENTER_LOOPER;
		int sfd = binder_open(), k;

		if (sfd < 0 || ioctl(sfd, BINDER_SET_CONTEXT_MGR, 0) ||
		    bwr(sfd, &looper, 4, NULL, 0, NULL))
			_exit(3);
		put1(a[1], 'r');
		for (k = 0;; k++) {
			struct { uint32_t c1; binder_uintptr_t buf; uint32_t c2;
				 struct binder_transaction_data r; } __attribute__((packed)) w;
			uint32_t val;

			if (binder_next(sfd, &t, BR_TRANSACTION))
				_exit(4);
			if (t.sender_pid != me || t.data_size != 4)
				_exit(5);
			memcpy(&val, (void *) (uintptr_t) t.data.ptr.buffer, 4);
			if (val != (uint32_t) k * 7)
				_exit(6);
			val++;
			memset(&w, 0, sizeof(w));
			w.c1 = BC_FREE_BUFFER;
			w.buf = t.data.ptr.buffer;
			w.c2 = BC_REPLY;
			w.r.data_size = 4;
			w.r.data.ptr.buffer = (uintptr_t) &val;
			if (bwr(sfd, &w, sizeof(w), NULL, 0, NULL))
				_exit(7);
			if (t.code == 2)
				_exit(0);
		}
	}
	if (get1(a[0], 5000) != 'r')
		return fail("server: %s", st_str(wait_child(pid, 100)));
	fd = binder_open();
	if (fd < 0)
		return fail("open %s: %s", binder_dev, strerror(errno));
	for (i = 0; i < BN; i++) {
		struct binder_transaction_data t;
		struct { uint32_t c; struct binder_transaction_data t; } __attribute__((packed)) w;
		struct { uint32_t c; binder_uintptr_t buf; } __attribute__((packed)) f;
		uint32_t val = i * 7, got;

		memset(&w, 0, sizeof(w));
		w.c = BC_TRANSACTION;
		w.t.target.handle = 0;
		w.t.code = i == BN - 1 ? 2 : 1;
		w.t.flags = TF_ACCEPT_FDS;
		w.t.data_size = 4;
		w.t.data.ptr.buffer = (uintptr_t) &val;
		if (bwr(fd, &w, sizeof(w), NULL, 0, NULL))
			return fail("transaction %d: %s", i, strerror(errno));
		e = binder_next(fd, &t, BR_REPLY);
		if (e)
			return fail("transaction %d: no reply (%d; server %s)", i, e,
				    st_str(wait_child(pid, 1000)));
		memcpy(&got, (void *) (uintptr_t) t.data.ptr.buffer, 4);
		if (got != val + 1)
			return fail("transaction %d: reply %u, want %u", i, got, val + 1);
		f.c = BC_FREE_BUFFER;
		f.buf = t.data.ptr.buffer;
		bwr(fd, &f, sizeof(f), NULL, 0, NULL);
	}
	st = wait_child(pid, 5000);
	return st ? fail("server: %s", st_str(st)) : 0;
}

/* ---- SCM_RIGHTS and SCM_CREDENTIALS ---- */

static int scm(int creds)
{
	int sv[2], st, one = 1;
	pid_t pid;
	char buf[64], cb[CMSG_SPACE(sizeof(struct ucred))];
	struct iovec io = { buf, sizeof(buf) };
	struct msghdr mh = { .msg_iov = &io, .msg_iovlen = 1, .msg_control = cb,
			     .msg_controllen = sizeof(cb) };
	struct cmsghdr *c;

	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv))
		return fail("socketpair: %s", strerror(errno));
	if (creds && setsockopt(sv[0], SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)))
		return fail("SO_PASSCRED: %s", strerror(errno));
	pid = fork();
	if (pid == 0) {
		char d = 'x', ob[CMSG_SPACE(sizeof(struct ucred))];
		struct iovec o = { &d, 1 };
		struct msghdr m = { .msg_iov = &o, .msg_iovlen = 1, .msg_control = ob };
		struct cmsghdr *h = (struct cmsghdr *) ob;
		int mfd = memfd_create("t3-scm", 0);

		memset(ob, 0, sizeof(ob));
		if (creds) {
			struct ucred u = { getpid(), getuid(), getgid() };

			m.msg_controllen = CMSG_SPACE(sizeof(u));
			h->cmsg_level = SOL_SOCKET;
			h->cmsg_type = SCM_CREDENTIALS;
			h->cmsg_len = CMSG_LEN(sizeof(u));
			memcpy(CMSG_DATA(h), &u, sizeof(u));
		} else {
			if (mfd < 0 || write(mfd, "t3 passed fd", 12) != 12)
				_exit(3);
			m.msg_controllen = CMSG_SPACE(sizeof(int));
			h->cmsg_level = SOL_SOCKET;
			h->cmsg_type = SCM_RIGHTS;
			h->cmsg_len = CMSG_LEN(sizeof(int));
			memcpy(CMSG_DATA(h), &mfd, sizeof(int));
		}
		_exit(sendmsg(sv[1], &m, 0) == 1 ? 0 : 4);
	}
	st = wait_child(pid, 5000);
	if (st)
		return fail("sender: %s", st_str(st));
	if (recvmsg(sv[0], &mh, MSG_DONTWAIT) != 1)
		return fail("recvmsg: %s", strerror(errno));
	c = CMSG_FIRSTHDR(&mh);
	if (!c || c->cmsg_level != SOL_SOCKET)
		return fail("no control message");
	if (creds) {
		struct ucred u;

		if (c->cmsg_type != SCM_CREDENTIALS)
			return fail("cmsg type %d", c->cmsg_type);
		memcpy(&u, CMSG_DATA(c), sizeof(u));
		if (u.pid != pid || u.uid != getuid() || u.gid != getgid())
			return fail("credentials pid %d uid %d, want %d %d", u.pid, u.uid, pid, getuid());
	} else {
		int fd;

		if (c->cmsg_type != SCM_RIGHTS)
			return fail("cmsg type %d", c->cmsg_type);
		memcpy(&fd, CMSG_DATA(c), sizeof(int));
		memset(buf, 0, sizeof(buf));
		if (pread(fd, buf, 12, 0) != 12 || memcmp(buf, "t3 passed fd", 12))
			return fail("passed fd %d reads '%.12s'", fd, buf);
	}
	return 0;
}

static int it_scm_rights(void) { return scm(0); }
static int it_scm_creds(void) { return scm(1); }

/* ---- guest seccomp ---- */

static int seccomp_on(int nr, unsigned int action, unsigned int flags)
{
	struct sock_filter f[] = {
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1),
		BPF_STMT(BPF_RET | BPF_K, action),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
	};
	struct sock_fprog p = { sizeof(f) / sizeof(f[0]), f };

	prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
	return syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, flags, &p);
}

static int it_seccomp_errno(void)
{
	long r;

	if (seccomp_on(__NR_getpgid, SECCOMP_RET_ERRNO | EXDEV, 0))
		return fail("seccomp: %s", strerror(errno));
	r = syscall(__NR_getpgid, 0);
	if (r != -1 || errno != EXDEV)
		return fail("getpgid returned %ld errno %d, want EXDEV", r, errno);
	if (syscall(__NR_getpid) != getpid() || syscall(__NR_getsid, 0) < 0)
		return fail("other syscalls broken");
	return 0;
}

static volatile int sys_nr, sys_arch, sys_code;
static void *volatile sys_addr, *volatile sys_pc;

static void on_sigsys(int sig, siginfo_t *si, void *ucv)
{
	ucontext_t *uc = ucv;

	sys_nr = si->si_syscall;
	sys_arch = si->si_arch;
	sys_code = si->si_code;
	sys_addr = si->si_call_addr;
	sys_pc = (void *)uc->uc_mcontext.pc;
	uc->uc_mcontext.regs[0] = 1234;	/* what the trapped call returns */
}

static int it_seccomp_trap(void)
{
	struct sigaction sa = { .sa_sigaction = on_sigsys, .sa_flags = SA_SIGINFO };
	long r;

	sigaction(SIGSYS, &sa, NULL);
	if (seccomp_on(__NR_getpgid, SECCOMP_RET_TRAP, 0))
		return fail("seccomp: %s", strerror(errno));
	sys_nr = -1;
	r = syscall(__NR_getpgid, 0);
	if (sys_nr != __NR_getpgid || sys_arch != (int) AUDIT_ARCH_AARCH64 || sys_code != 1)
		return fail("SIGSYS si_syscall %d arch %#x code %d", sys_nr, sys_arch, sys_code);
	if (r != 1234)
		return fail("trapped call returned %ld, the handler set 1234", r);
	/*
	 * si_call_addr is the pc after the trapped svc, the same pc the frame
	 * returns to (Linux: KSTK_EIP, task_pt_regs()->pc). The UML kernel
	 * once gave the pc where the task last switched in the kernel image
	 * (0049); seccomp_data.instruction_pointer and the audit ip are the
	 * same value.
	 */
	if (sys_addr != sys_pc)
		return fail("SIGSYS si_call_addr %p, the frame's pc %p", sys_addr, sys_pc);
	return 0;
}

static volatile int sib_stop;
static volatile long sib_n;

static void *sib_spin(void *x)
{
	while (!sib_stop) {
		syscall(__NR_getppid);
		sib_n++;
	}
	return NULL;
}

static int it_seccomp_kill(void)
{
	pid_t pid = fork();
	int st;

	if (pid == 0) {
		pthread_t t;

		pthread_create(&t, NULL, sib_spin, NULL);
		WAIT_FOR(sib_n > 10, 2000);
		if (seccomp_on(__NR_getpgid, SECCOMP_RET_KILL_PROCESS, 0))
			_exit(3);
		syscall(__NR_getpgid, 0);
		_exit(4);
	}
	st = wait_child(pid, 8000);
	if (st == -1 || !WIFSIGNALED(st) || WTERMSIG(st) != SIGSYS)
		return fail("process ended with %s, want signal %d", st_str(st), SIGSYS);
	return 0;
}

static volatile int tsync_seen;

static void *tsync_spin(void *x)
{
	while (!sib_stop) {
		if (syscall(__NR_getpgid, 0) == -1 && errno == EXDEV) {
			tsync_seen = 1;
			break;
		}
		sib_n++;
	}
	return NULL;
}

static int it_seccomp_tsync(void)
{
	pthread_t t;
	long r;

	pthread_create(&t, NULL, tsync_spin, NULL);
	if (!WAIT_FOR(sib_n > 10, 2000))
		return fail("sibling did not start");
	r = seccomp_on(__NR_getpgid, SECCOMP_RET_ERRNO | EXDEV, SECCOMP_FILTER_FLAG_TSYNC);
	if (r)
		return fail("TSYNC returned %ld (%s)", r, strerror(errno));
	if (!WAIT_FOR(tsync_seen, 3000)) {
		sib_stop = 1;
		return fail("the running sibling never got the filter");
	}
	pthread_join(t, NULL);
	return 0;
}

/* ---- another process writes our memory: process_vm_writev, /proc/pid/mem ---- */

static volatile long pv[3 * PG / 8];

static const char *rw_child(int st)
{
	switch (st > 0 && WIFEXITED(st) ? WEXITSTATUS(st) : -1) {
	case 10:
		return "never saw the write in 5 s (stale page)";
	case 11:
		return "saw the first page's write, an old copy of a later page (stale page)";
	case 13:
		return "did not start with our pages";
	default:
		return st_str(st);
	}
}

static int remote_rw(int procmem)
{
	volatile long *fl = flags_page();
	int a[2], st, fd = -1;
	long v[3 * PG / 8], i;
	char path[48];
	pid_t pid;

	if (!fl || pipe(a))
		return fail("setup");
	for (i = 0; i < 3 * (long) PG / 8; i++)
		pv[i] = 1;
	pin(0);
	pid = fork();
	if (pid == 0) {
		unsigned long end;
		long stale = 0;
		int seen = 0;

		/*
		 * Its pages: read here, never written, so still the parent's,
		 * shared copy-on-write and mapped read-only in its borrower. The
		 * write from outside breaks the sharing: new pages, and the old
		 * mapping must go.
		 */
		for (i = 0; i < 3 * (long) PG / 8; i++)
			stale += pv[i] != 1;
		if (stale)
			_exit(13);
		pin(1);
		put1(a[1], 'r');
		for (end = cnt() + cnt_s(5); cnt() < end;) {
			long done = fl[0];

			__sync_synchronize();
			if (pv[0] == 2) {
				seen = 1;
				break;
			}
			stale += !!done;
			fl[3] = 1;
		}
		fl[1] = stale;
		if (!seen)
			_exit(10);
		for (i = 0; i < 3 * (long) PG / 8; i++)
			if (pv[i] != 2 + i)
				_exit(11);
		pv[1] = 0x7777;		/* the answer, in its own memory */
		WAIT_FOR(fl[2], 5000);	/* the end of the test */
		_exit(stale ? 12 : 0);
	}
	if (get1(a[0], 5000) != 'r' || !WAIT_FOR(fl[3], 5000))
		return fail("child: %s", st_str(wait_child(pid, 100)));
	for (i = 3 * PG / 8 - 1; i >= 0; i--)
		v[i] = 2 + i;
	if (procmem) {
		snprintf(path, sizeof(path), "%s/%d/mem", proc_root, pid);
		fd = open(path, O_RDWR);
		if (fd < 0)
			return fail("open %s: %s", path, strerror(errno));
	}
	/* the first word last: the child starts checking when it changes */
	for (i = 1; i >= 0; i--) {
		size_t off = i ? 8 : 0, n = i ? sizeof(v) - 8 : 8;
		struct iovec l = { (char *) v + off, n }, r = { (char *) pv + off, n };
		ssize_t w = procmem ? pwrite(fd, l.iov_base, n, (uintptr_t) r.iov_base)
				    : process_vm_writev(pid, &l, 1, &r, 1, 0);

		if (w != (ssize_t) n)
			return fail("write: %zd (%s)", w, strerror(errno));
	}
	__sync_synchronize();
	fl[0] = 1;
	/* it answers in its own memory; read that from here */
	for (i = 0; i < 300; i++) {
		long x = 0;
		struct iovec l = { &x, 8 }, r = { (char *) pv + 8, 8 };

		if ((procmem ? pread(fd, &x, 8, (uintptr_t) (pv + 1))
			     : process_vm_readv(pid, &l, 1, &r, 1, 0)) != 8)
			return fail("read: %s; child %s", strerror(errno), rw_child(wait_child(pid, 1000)));
		if (x == 0x7777)
			break;
		usleep(10000);
	}
	if (i == 300) {
		st = wait_child(pid, 1000);
		return fail("child %s", rw_child(st));
	}
	fl[2] = 1;
	st = wait_child(pid, 5000);
	if (st == (12 << 8))
		return fail("child read the old page %ld times after the write returned", fl[1]);
	if (st)
		return fail("child %s", rw_child(st));
	return pv[0] == 1 ? 0 : fail("our own copy changed");
}

static int it_process_vm(void) { return remote_rw(0); }
static int it_proc_mem(void) { return remote_rw(1); }

/* ---- a sibling thread reads while the mapping changes under it ---- */

static volatile char *sib_page;
static volatile int sib_after, sib_result;
static volatile long sib_reads_after;

/*
 * Reads sib_page[0] until it faults, or until a read that started after
 * the change (sib_after) succeeds: what it read then, -signal for a fault.
 */
static void *sib_reader(void *x)
{
	int v;

	catch_faults();
	sib_n = 0;
	for (;;) {
		int after = sib_after;

		__sync_synchronize();
		if (!try_read(sib_page, &v)) {
			sib_result = -jb_sig;	/* a fault may come before 'after' is set */
			return NULL;
		}
		sib_n++;
		if (after) {
			sib_reads_after++;
			if (v != 0 || sib_reads_after > 20) {
				sib_result = v;	/* 0 for DONTNEED, anything else is stale */
				return NULL;
			}
		}
		sched_yield();
	}
}

static void sib_reset(void)
{
	sib_after = sib_result = 0;
	sib_reads_after = sib_n = 0;
}

static int it_mremap_sibling(void)
{
	char *a = map_anon(16 * PG), *to = mmap(NULL, 32 * PG, PROT_NONE,
					       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0), *n;
	pthread_t t;
	int i;

	sib_reset();
	if (!a || to == MAP_FAILED)
		return fail("mmap");
	memset(a, 0x5a, 16 * PG);
	sib_page = a + 3 * PG;
	pthread_create(&t, NULL, sib_reader, NULL);
	if (!WAIT_FOR(sib_n > 20, 3000))
		return fail("sibling did not start");
	n = mremap(a, 16 * PG, 32 * PG, MREMAP_MAYMOVE | MREMAP_FIXED, to);
	__sync_synchronize();
	sib_after = 1;
	if (n != to)
		return fail("mremap: %s", strerror(errno));
	pthread_join(t, NULL);
	for (i = 0; i < 16; i++)
		if (n[i * PG] != 0x5a || n[i * PG + PG - 1] != 0x5a)
			return fail("moved page %d reads %#x", i, n[i * PG]);
	if (n[20 * PG])
		return fail("the grown part is not zero");
	if (sib_result == -SIGSEGV)
		return 0;
	if (sib_result >= 0)
		return fail("sibling read %#x at the old address after mremap (stale)", sib_result);
	return fail("sibling: signal %d", -sib_result);
}

static int it_dontneed_sibling(void)
{
	char *a = map_anon(4 * PG);
	pthread_t t;

	sib_reset();
	if (!a)
		return fail("mmap");
	a[PG] = 0x55;
	sib_page = a + PG;
	pthread_create(&t, NULL, sib_reader, NULL);
	if (!WAIT_FOR(sib_n > 20, 3000))
		return fail("sibling did not start");
	if (madvise(a, 4 * PG, MADV_DONTNEED))
		return fail("madvise: %s", strerror(errno));
	__sync_synchronize();
	sib_after = 1;
	pthread_join(t, NULL);
	if (sib_result)
		return fail("sibling read %d after MADV_DONTNEED (stale)", sib_result);
	if (a[PG])
		return fail("we read %d after MADV_DONTNEED", a[PG]);
	return 0;
}

static volatile int fr_state, fr_bad;

static void *free_writer(void *x)
{
	char *a = x;

	WAIT_FOR(fr_state == 1, 3000);
	if (a[0] != 0x55 && a[0] != 0)
		fr_bad = a[0];		/* MADV_FREE: either old or zero */
	a[0] = 0x66;
	a[PG] = 0x67;
	__sync_synchronize();
	fr_state = 2;
	return NULL;
}

static int it_free_sibling(void)
{
	char *a = map_anon(4 * PG);
	pthread_t t;

	fr_state = fr_bad = 0;
	if (!a)
		return fail("mmap");
	memset(a, 0x55, 4 * PG);
	pthread_create(&t, NULL, free_writer, a);
	if (madvise(a, 4 * PG, MADV_FREE))
		return fail("madvise: %s", strerror(errno));
	fr_state = 1;
	pthread_join(t, NULL);
	if (fr_state != 2)
		return fail("sibling did not run");
	if (fr_bad)
		return fail("sibling read %#x after MADV_FREE", fr_bad);
	if (a[0] != 0x66 || a[PG] != 0x67)
		return fail("its writes after MADV_FREE read %#x %#x here", a[0], a[PG]);
	if (a[2 * PG] != 0x55 && a[2 * PG] != 0)
		return fail("untouched page reads %#x", a[2 * PG]);
	return 0;
}

/* ---- address space: a 4 GB reservation, MAP_FIXED_NOREPLACE ---- */

static long mp_ms = -1;

static int it_mprotect_4g(void)
{
	size_t sz = 4UL << 30;
	char *r = mmap(NULL, sz, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	long t0 = now_ms();
	int i;

	if (r == MAP_FAILED)
		return fail("mmap 4 GB: %s", strerror(errno));
	/* what ART does with its heap: open a part, use it, then the whole */
	if (mprotect(r, 1 << 20, PROT_READ | PROT_WRITE))
		return fail("mprotect 1 MB: %s", strerror(errno));
	for (i = 0; i < 256; i++)
		r[i * PG] = i;
	if (mprotect(r, sz, PROT_READ | PROT_WRITE))
		return fail("mprotect 4 GB rw: %s", strerror(errno));
	r[sz - 1] = 7;
	if (mprotect(r, sz, PROT_READ))
		return fail("mprotect 4 GB ro: %s", strerror(errno));
	for (i = 0; i < 256; i++)
		if (r[i * PG] != (char) i)
			return fail("page %d lost", i);
	if (mprotect(r, sz, PROT_NONE))
		return fail("mprotect 4 GB none: %s", strerror(errno));
	mp_ms = now_ms() - t0;
	munmap(r, sz);
	printf("@mp %ld\n", mp_ms);	/* parsed by the parent: the time */
	fflush(stdout);
	return mp_ms > 15000 ? fail("took %ld ms", mp_ms) : 0;
}

static int it_fixed_noreplace(void)
{
	char *a = map_anon(4 * PG), *b;

	if (!a)
		return fail("mmap");
	a[PG] = 3;
	b = mmap(a + PG, PG, PROT_READ | PROT_WRITE,
		 MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
	if (b != MAP_FAILED || errno != EEXIST)
		return fail("over a mapping: %p errno %d, want EEXIST", b, errno);
	if (a[PG] != 3)
		return fail("the existing page changed");
	munmap(a + 2 * PG, PG);
	b = mmap(a + 2 * PG, PG, PROT_READ | PROT_WRITE,
		 MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
	if (b != a + 2 * PG)
		return fail("into the hole: %p, want %p (%s)", b, a + 2 * PG, strerror(errno));
	b[0] = 4;
	return b[0] == 4 && a[PG] == 3 ? 0 : fail("data");
}

/* ---- userfaultfd ---- */

static int uffd_open(unsigned long features, unsigned long *got)
{
	struct uffdio_api api = { .api = UFFD_API, .features = features };
	int fd = syscall(__NR_userfaultfd, O_CLOEXEC | O_NONBLOCK);

	if (fd < 0)
		return -1;
	if (ioctl(fd, UFFDIO_API, &api)) {
		close(fd);
		return -1;
	}
	if (got)
		*got = api.features;
	return fd;
}

static int uffd_reg(int fd, void *p, size_t n)
{
	struct uffdio_register r = { .range = { (uintptr_t) p, n },
				     .mode = UFFDIO_REGISTER_MODE_MISSING };

	return ioctl(fd, UFFDIO_REGISTER, &r);
}

/* the next page-fault message: its address, 0 on timeout */
static unsigned long uffd_next(int fd, int ms)
{
	struct pollfd p = { fd, POLLIN, 0 };
	struct uffd_msg m;

	while (poll(&p, 1, ms) == 1) {
		if (read(fd, &m, sizeof(m)) != sizeof(m))
			continue;	/* EAGAIN: someone else took it */
		if (m.event == UFFD_EVENT_PAGEFAULT)
			return m.arg.pagefault.address;
	}
	return 0;
}

static int uffd_copy(int fd, void *dst, int fill)
{
	static char src[PG] __attribute__((aligned(4096)));
	struct uffdio_copy c = { .dst = (uintptr_t) dst & ~(PG - 1), .src = (uintptr_t) src,
				 .len = PG };

	memset(src, fill, PG);
	return ioctl(fd, UFFDIO_COPY, &c) ? -errno : 0;
}

static volatile char *uf_at;
static volatile int uf_val = -1, uf_sigs;

static void *uf_toucher(void *x)
{
	uf_val = *uf_at;
	return NULL;
}

static int it_uffd_copy(void)
{
	char *a = map_anon(4 * PG);
	int fd = uffd_open(0, NULL), i, e;
	pthread_t t;

	if (fd < 0)
		return fail("userfaultfd: %s", strerror(errno));
	if (!a || uffd_reg(fd, a, 4 * PG))
		return fail("register: %s", strerror(errno));
	for (i = 0; i < 3; i++) {
		unsigned long at;

		uf_at = a + i * PG + 100;
		uf_val = -1;
		pthread_create(&t, NULL, uf_toucher, NULL);
		at = uffd_next(fd, 3000);
		if (at != ((uintptr_t) uf_at & ~(PG - 1)) && at != (uintptr_t) uf_at)
			return fail("page %d: fault message %#lx, want %p", i, at, uf_at);
		e = uffd_copy(fd, (void *) uf_at, 0x40 + i);
		if (e)
			return fail("UFFDIO_COPY: %s", strerror(-e));
		pthread_join(t, NULL);
		if (uf_val != 0x40 + i)
			return fail("page %d reads %#x after the copy", i, uf_val);
	}
	return 0;
}

static int it_uffd_sigbus(void)
{
	unsigned long f;
	char *a = map_anon(2 * PG);
	int fd = uffd_open(UFFD_FEATURE_SIGBUS, &f), v;

	if (fd < 0)
		return fail("userfaultfd: %s", strerror(errno));
	if (!(f & UFFD_FEATURE_SIGBUS))
		return skip("no UFFD_FEATURE_SIGBUS");
	if (!a || uffd_reg(fd, a, 2 * PG))
		return fail("register: %s", strerror(errno));
	catch_faults();
	if (try_read(a + PG + 8, &v))
		return fail("read %d, no SIGBUS", v);
	if (jb_sig != SIGBUS || jb_addr != a + PG + 8)
		return fail("signal %d at %p, want SIGBUS at %p", jb_sig, jb_addr, a + PG + 8);
	return uffd_next(fd, 0) ? fail("a fault message too") : 0;
}

static int it_uffd_dontunmap(void)
{
	char *a = map_anon(2 * PG), *n;
	int fd = uffd_open(0, NULL), e;
	pthread_t t;
	unsigned long at;

	if (fd < 0)
		return fail("userfaultfd: %s", strerror(errno));
	if (!a)
		return fail("mmap");
	memset(a, 0x31, 2 * PG);
	if (uffd_reg(fd, a, 2 * PG))
		return fail("register: %s", strerror(errno));
	n = mremap(a, 2 * PG, 2 * PG, MREMAP_MAYMOVE | MREMAP_DONTUNMAP);
	if (n == MAP_FAILED)
		return fail("mremap DONTUNMAP: %s", strerror(errno));
	if (n[0] != 0x31 || n[2 * PG - 1] != 0x31)
		return fail("moved pages read %#x", n[0]);
	/* the old range stays, empty and registered: a read there is a missing fault */
	uf_at = a + 50;
	uf_val = -1;
	pthread_create(&t, NULL, uf_toucher, NULL);
	at = uffd_next(fd, 3000);
	if (!at) {
		pthread_join(t, NULL);
		return fail("no fault message for the old range (it read %#x)", uf_val);
	}
	e = uffd_copy(fd, a, 0x32);
	pthread_join(t, NULL);
	if (e)
		return fail("UFFDIO_COPY: %s", strerror(-e));
	if (uf_val != 0x32 || n[0] != 0x31)
		return fail("old reads %#x, new %#x", uf_val, n[0]);
	return 0;
}

static void on_usr1(int sig)
{
	uf_sigs++;
}

/*
 * A thread blocked in a userfault takes a signal: the fault returns to
 * user, the handler runs once, the access faults again and waits for the
 * copy. Before 0056, UML retried the fault in the kernel with the signal
 * pending: the handler ran only after the copy ('ran 0 times while
 * blocked'). Must pass on the host and in both UML modes.
 */
/* /proc/cohost "fault_signal_returns N" (0056), -1 where there is none: the host, older kernels */
static long fault_signal_returns(void)
{
	char line[160];
	long v = -1;
	FILE *f;

	snprintf(line, sizeof(line), "%s/cohost", proc_root);
	f = fopen(line, "r");
	while (f && fgets(line, sizeof(line), f))
		if (sscanf(line, "fault_signal_returns %ld", &v) == 1)
			break;
	if (f)
		fclose(f);
	return v;
}

static int it_uffd_signal(void)
{
	struct sigaction sa = { .sa_handler = on_usr1 };
	char *a = map_anon(PG);
	int fd = uffd_open(0, NULL), e, before;
	long ret0 = fault_signal_returns(), ret1;
	pthread_t t;

	if (fd < 0)
		return fail("userfaultfd: %s", strerror(errno));
	if (!a || uffd_reg(fd, a, PG))
		return fail("register: %s", strerror(errno));
	sigaction(SIGUSR1, &sa, NULL);
	uf_at = a + 8;
	pthread_create(&t, NULL, uf_toucher, NULL);
	if (!uffd_next(fd, 3000))
		return fail("no fault message");
	pthread_kill(t, SIGUSR1);
	WAIT_FOR(uf_sigs > 0, 2000);
	before = uf_sigs;
	e = uffd_copy(fd, a, 0x51);
	pthread_join(t, NULL);
	while (uffd_next(fd, 0))
		;		/* the retried fault's message */
	if (e && e != -EEXIST)
		return fail("UFFDIO_COPY: %s", strerror(-e));
	if (uf_val != 0x51)
		return fail("read %#x after the copy", uf_val);
	if (before != 1)
		return fail("handler ran %d times while blocked (%d after the copy)", before, uf_sigs);
	/* in UML: the fault went back to user through the 0056 path, not some other way */
	ret1 = fault_signal_returns();
	if (ret0 >= 0 && ret1 <= ret0)
		return fail("/proc/cohost fault_signal_returns %ld -> %ld", ret0, ret1);
	return uf_sigs == 1 ? 0 : fail("handler ran %d times", uf_sigs);
}

/* ---- clone3 with CLONE_PIDFD, membarrier, the main thread exits ---- */

static int it_clone3_pidfd(void)
{
	int pfd[2] = { -1, -1 }, k;
	siginfo_t si;

	for (k = 0; k < 2; k++) {
		struct clone_args ca = { .flags = CLONE_PIDFD, .pidfd = (uintptr_t) &pfd[k],
					 .exit_signal = SIGCHLD };
		long r = syscall(__NR_clone3, &ca, sizeof(ca));

		if (r == 0) {
			if (k == 1)
				for (;;)
					syscall(__NR_nanosleep, &(struct timespec){ 1, 0 }, NULL);
			syscall(__NR_exit_group, 5);
		}
		if (r < 0)
			return fail("clone3: %s", strerror(errno));
	}
	{
		struct pollfd p = { pfd[0], POLLIN, 0 };

		if (poll(&p, 1, 5000) != 1)
			return fail("pidfd never readable after the exit");
	}
	memset(&si, 0, sizeof(si));
	if (waitid(P_PIDFD, pfd[0], &si, WEXITED) || si.si_code != CLD_EXITED || si.si_status != 5)
		return fail("waitid: code %d status %d (%s)", si.si_code, si.si_status, strerror(errno));
	if (syscall(__NR_pidfd_send_signal, pfd[1], SIGKILL, NULL, 0))
		return fail("pidfd_send_signal: %s", strerror(errno));
	memset(&si, 0, sizeof(si));
	if (waitid(P_PIDFD, pfd[1], &si, WEXITED) || si.si_code != CLD_KILLED ||
	    si.si_status != SIGKILL)
		return fail("killed child: code %d status %d", si.si_code, si.si_status);
	return 0;
}

static int it_membarrier(void)
{
	pthread_t t[2];
	int q = syscall(__NR_membarrier, MEMBARRIER_CMD_QUERY, 0), i;
	long t0;

	if (q < 0 || !(q & MEMBARRIER_CMD_PRIVATE_EXPEDITED))
		return fail("query %#x (%s)", q, strerror(errno));
	for (i = 0; i < 2; i++)
		pthread_create(&t[i], NULL, sib_spin, NULL);
	WAIT_FOR(sib_n > 20, 2000);
	if (syscall(__NR_membarrier, MEMBARRIER_CMD_REGISTER_PRIVATE_EXPEDITED, 0))
		return fail("register: %s", strerror(errno));
	t0 = now_ms();
	for (i = 0; i < 200 && now_ms() - t0 < 5000; i++)
		if (syscall(__NR_membarrier, MEMBARRIER_CMD_PRIVATE_EXPEDITED, 0))
			return fail("barrier %d: %s", i, strerror(errno));
	sib_stop = 1;
	for (i = 0; i < 2; i++)
		pthread_join(t[i], NULL);
	return 0;
}

static volatile int mx_done;

static void *mx_worker(void *x)
{
	int k;

	for (k = 0; k < 40; k++) {
		void *m = malloc(4096 + k * 512);

		memset(m, k, 4096);
		free(m);
		syscall(__NR_getpid);
		usleep(2000);
	}
	if (__sync_add_and_fetch(&mx_done, 1) == 3)
		exit(33);	/* the last one ends the process */
	for (;;)
		pause();
}

static int it_main_exit(void)
{
	pid_t pid = fork();
	int st;

	if (pid == 0) {
		pthread_t t;
		int k;

		for (k = 0; k < 3; k++)
			pthread_create(&t, NULL, mx_worker, NULL);
		pthread_exit(NULL);
	}
	st = wait_child(pid, 10000);
	if (st == -1 || !WIFEXITED(st) || WEXITSTATUS(st) != 33)
		return fail("process ended with %s, want exit 33", st_str(st));
	return 0;
}

/* ---- the runner ---- */

/*
 * rounds: the items whose failure is a race (a stale page that a missing
 * shootdown leaves behind) repeat in the same child.
 */
static const struct item {
	const char *name;
	int (*fn)(void);
	int flags, rounds;
} items[] = {
	{ "shm-tmpfs", it_shm_tmpfs, 0, 3 }, { "shm-memfd", it_shm_memfd, 0, 3 },
	{ "trunc-sigbus", it_trunc_sigbus, XF_CLASSIC, 20 }, { "punch-hole", it_punch_hole, XF_CLASSIC, 20 },
	{ "madv-remove", it_madv_remove, XF_CLASSIC, 20 }, { "binder", it_binder, 0, 1 },
	{ "scm-rights", it_scm_rights, 0, 1 }, { "scm-creds", it_scm_creds, 0, 1 },
	{ "seccomp-errno", it_seccomp_errno, 0, 1 }, { "seccomp-trap", it_seccomp_trap, 0, 1 },
	{ "seccomp-kill", it_seccomp_kill, 0, 1 }, { "seccomp-tsync", it_seccomp_tsync, 0, 1 },
	{ "process-vm", it_process_vm, XF_CLASSIC, 20 }, { "proc-mem", it_proc_mem, XF_CLASSIC, 20 },
	{ "mremap-sibling", it_mremap_sibling, 0, 10 },
	{ "dontneed-sibling", it_dontneed_sibling, 0, 10 },
	{ "free-sibling", it_free_sibling, 0, 5 }, { "mprotect-4g", it_mprotect_4g, 0, 1 },
	{ "fixed-noreplace", it_fixed_noreplace, 0, 1 }, { "uffd-copy", it_uffd_copy, 0, 1 },
	{ "uffd-sigbus", it_uffd_sigbus, 0, 1 }, { "uffd-dontunmap", it_uffd_dontunmap, 0, 1 },
	{ "uffd-signal", it_uffd_signal, 0, 1 }, { "clone3-pidfd", it_clone3_pidfd, 0, 1 },
	{ "membarrier", it_membarrier, 0, 1 }, { "main-exit", it_main_exit, 0, 1 },
};
#define NITEMS (sizeof(items) / sizeof(items[0]))

/* host, classic or co-hosted: /proc/cohost exists only in UML, and lists co-hosted tasks */
static const char *where(int *uml, int *classic)
{
	char line[160];
	FILE *f;
	int me = 0, pid;

	snprintf(line, sizeof(line), "%s/cohost", proc_root);
	f = fopen(line, "r");
	snprintf(line, sizeof(line), "%s/umlstat", proc_root);
	*uml = !!f || !access(line, F_OK);
	while (f && fgets(line, sizeof(line), f))
		if (sscanf(line, "task %d ", &pid) == 1 && pid == getpid())
			me = 1;
	if (f)
		fclose(f);
	*classic = *uml && !me;
	return !*uml ? "host" : me ? "co-hosted" : "classic";
}

static void setup(void)
{
	char d[96];

	if (getenv("T3_DIR"))
		T3DIR = getenv("T3_DIR");	/* for a trial run elsewhere */

	if (access("/proc/self", F_OK)) {
		snprintf(proc_root, sizeof(proc_root), "%s-proc", T3DIR);
		mkdir(proc_root, 0755);
		proc_mine = !mount("proc", proc_root, "proc", 0, NULL);
	}
	mkdir(T3DIR, 0755);
	if (mount("tmpfs", T3DIR, "tmpfs", 0, "size=16m") && errno != EBUSY)
		fprintf(stderr, "cohost-android: tmpfs at %s: %s (using the directory)\n", T3DIR,
			strerror(errno));
	snprintf(d, sizeof(d), "%s/binderfs", T3DIR);
	mkdir(d, 0755);
	if (!mount("binder", d, "binder", 0, NULL))
		snprintf(binder_dev, sizeof(binder_dev), "%s/binder", d);
}

static void teardown(void)
{
	char d[96];

	snprintf(d, sizeof(d), "%s/binderfs", T3DIR);
	umount2(d, MNT_DETACH);
	rmdir(d);
	umount2(T3DIR, MNT_DETACH);
	rmdir(T3DIR);
	if (proc_mine) {
		umount2(proc_root, MNT_DETACH);
		rmdir(proc_root);
	}
}

/*
 * An item's time: 20 s plus 2 s a round. The 20-round items (a fork and
 * up to 5 s of waits each round) ran past a flat 20 s under cohost_test's
 * STRESS load on a cloud host about 1.5x slower than usual, on the kernel
 * with and without the change under test (Kfix): the timeout measured the
 * host, not the item. An item that takes over half its time says so.
 */
static int budget_s(const struct item *it)
{
	return 20 + 2 * it->rounds;
}

/* one item in a child of its own: 0 ok, 1 failed, 2 skipped; the text in msg */
static int run_one(const struct item *it, char *msg, long *ms)
{
	int p[2], st, n;
	long t0 = now_ms();
	pid_t pid;

	if (pipe(p))
		return snprintf(msg, 240, "pipe"), 1;
	fflush(stdout);
	pid = fork();
	if (pid == 0) {
		char m[256] = "", out[300];
		int r = 0, k;

		close(p[0]);
		setpgid(0, 0);		/* its helpers go with it */
		M = m;
		dup2(p[1], 1);		/* '@' lines from the item come back too */
		alarm(budget_s(it));
		for (k = 0; k < it->rounds && !r; k++)
			r = it->fn();
		if (r == 1 && it->rounds > 1)
			snprintf(out, sizeof(out), "round %d of %d: %s", k, it->rounds, m);
		else
			snprintf(out, sizeof(out), "%s", m);
		printf("%s\n", out);
		fflush(stdout);
		_exit(r);
	}
	close(p[1]);
	st = wait_child(pid, (budget_s(it) + 10) * 1000L);
	*ms = now_ms() - t0;
	kill(-pid, SIGKILL);
	while (waitpid(-1, NULL, WNOHANG) > 0)
		;		/* helpers it left: we are their subreaper */
	fcntl(p[0], F_SETFL, O_NONBLOCK);	/* a helper still alive may hold the pipe */
	n = read(p[0], msg, 1000);
	close(p[0]);
	msg[n > 0 ? n : 0] = 0;
	if (n > 0 && msg[n - 1] == '\n')
		msg[n - 1] = 0;
	if (st == -1) {
		snprintf(msg, 240, "hung, killed after %ld ms", *ms);
		return 1;
	}
	if (WIFSIGNALED(st)) {
		if (WTERMSIG(st) == SIGALRM)
			snprintf(msg, 240, "timed out (%d s)", budget_s(it));
		else
			snprintf(msg, 240, "killed by signal %d", WTERMSIG(st));
		return 1;
	}
	return WEXITSTATUS(st) == 2 ? 2 : WEXITSTATUS(st) ? 1 : 0;
}

static void add(char *list, const char *name)
{
	if (strlen(list) + strlen(name) + 2 < 512)
		sprintf(list + strlen(list), "%s%s", list[0] ? "," : "", name);
}


/*
 * fdbench (R1-gate review finding 9, measured in R2c): what a shared host
 * fd table costs a syscall on an fd. Since 0052 the kernel process and
 * every borrower share one table (CLONE_FILES). The host's fdget() skips the
 * file refcount only while the table has one user (files->count == 1);
 * otherwise each call takes and drops a reference on the struct file, an
 * atomic that host CPUs using the same file contend on. The UML kernel
 * process never had the single-user case: its CPU threads, I/O thread and
 * the winch helper (CLONE_FILES) share its table in classic UML too. What
 * co-hosting can add is borrowers calling into the same files from more
 * host CPUs at once. Meant for the host (HOST_SELFTEST=fdbench in
 * qemu-test.sh, or natively): per-call time of a one-byte pread() and of a
 * zero-timeout epoll_wait(), with this process's table
 *   own          used by this process alone (the fast path)
 *   idle         shared with one CLONE_FILES child that sleeps: classic UML
 *   same xK      shared with K children doing the same call on the same fd
 *   same-apart   the same, but the children are forked, tables of their own:
 *                the file (and its page, or the epoll lock) is contended
 *                all the same, only the refcount is not taken
 *   other xK     shared with K children doing it on fds of their own
 *   apart xK     K forked children with tables of their own, on their own
 *                fds: what K busy CPUs cost by themselves
 * So same - same-apart is what the shared table costs a file used from K+1
 * CPUs at once, and other - apart what it costs when they use other files.
 */
#define FDB_MAX 8
static struct fdb {
	int file[FDB_MAX + 1], ep[FDB_MAX + 1];
	volatile int stop, op;
} *fdb;

static void fdb_call(int op, int i)
{
	struct epoll_event ev;
	char c;

	if (op == 0) {
		if (pread(fdb->file[i], &c, 1, 0) != 1)
			_exit(3);
	} else if (epoll_wait(fdb->ep[i], &ev, 1, 0) < 0) {
		_exit(3);
	}
}

static int fdb_busy(void *arg)
{
	while (!fdb->stop)
		fdb_call(fdb->op, (int) (long) arg);
	_exit(0);
}

static int fdb_idle(void *arg)
{
	(void) arg;
	while (!fdb->stop)
		usleep(20000);
	_exit(0);
}

static long now_ns(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000L + t.tv_nsec;
}

/* ns per call on fd 0, the median of 5 runs of 200 ms */
static long fdb_time(int op)
{
	long r[5], t0, t, n, x;
	int i, j, k;

	for (i = 0; i < 5; i++) {
		t0 = now_ns();
		n = 0;
		do {
			for (k = 0; k < 64; k++)
				fdb_call(op, 0);
			n += 64;
			t = now_ns();
		} while (t - t0 < 200000000L);
		r[i] = (t - t0) / n;
	}
	for (i = 0; i < 5; i++)
		for (j = i + 1; j < 5; j++)
			if (r[j] < r[i])
				x = r[i], r[i] = r[j], r[j] = x;
	return r[2];
}

/* start k helpers (fn, CLONE_FILES or not, fd index first + i), time op, stop them */
static long fdb_with(int op, int k, int (*fn)(void *), int files, int same)
{
	static char stacks[FDB_MAX][16384] __attribute__((aligned(16)));
	pid_t pid[FDB_MAX];
	long t;
	int i;

	fdb->stop = 0;
	fdb->op = op;
	for (i = 0; i < k; i++)
		pid[i] = clone(fn, stacks[i] + sizeof(stacks[i]), (files ? CLONE_FILES : 0) | SIGCHLD,
			       (void *) (long) (same ? 0 : i + 1));
	usleep(50000);		/* let them get going */
	t = fdb_time(op);
	fdb->stop = 1;
	for (i = 0; i < k; i++)
		if (pid[i] > 0)
			waitpid(pid[i], NULL, 0);
	return t;
}

static int fdbench(void)
{
	static const char *opname[] = { "pread", "epoll_wait" };
	int ncpu = sysconf(_SC_NPROCESSORS_ONLN), ks[2], nk, op, i, j;
	char line[800];

	fdb = mmap(NULL, sizeof(*fdb), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (fdb == MAP_FAILED)
		return printf("cohost-android: fdbench: mmap: %s\n", strerror(errno)), 43;
	for (i = 0; i <= FDB_MAX; i++) {
		struct epoll_event ev = { .events = EPOLLIN };
		int e = eventfd(0, 0);

		fdb->file[i] = memfd_create("fdbench", 0);
		fdb->ep[i] = epoll_create1(0);
		if (fdb->file[i] < 0 || write(fdb->file[i], "x", 1) != 1 || e < 0 || fdb->ep[i] < 0 ||
		    epoll_ctl(fdb->ep[i], EPOLL_CTL_ADD, e, &ev))
			return printf("cohost-android: fdbench: setup: %s\n", strerror(errno)), 43;
	}
	/* one helper, and one per other CPU (the busy case: every CPU in use) */
	nk = 0;
	ks[nk++] = 1;
	if (ncpu - 1 > 1)
		ks[nk++] = ncpu - 1 < FDB_MAX ? ncpu - 1 : FDB_MAX;
	for (op = 0; op < 2; op++) {
		long own = fdb_time(op), t;
		int n;

		n = snprintf(line, sizeof(line), "cohost-android: fdbench %s, %d cpus, %s ns/call: own %ld",
			     where(&i, &j), ncpu, opname[op], own);
#define FDB_ADD(label, k, val) (t = (val), n += snprintf(line + n, sizeof(line) - n, \
		", %s x%d %ld (%+ld%%)", label, k, t, own ? (t - own) * 100 / own : 0))
		FDB_ADD("idle", 1, fdb_with(op, 1, fdb_idle, 1, 1));
		for (i = 0; i < nk; i++) {
			FDB_ADD("same", ks[i], fdb_with(op, ks[i], fdb_busy, 1, 1));
			FDB_ADD("same-apart", ks[i], fdb_with(op, ks[i], fdb_busy, 0, 1));
			FDB_ADD("other", ks[i], fdb_with(op, ks[i], fdb_busy, 1, 0));
			FDB_ADD("apart", ks[i], fdb_with(op, ks[i], fdb_busy, 0, 0));
		}
#undef FDB_ADD
		printf("%s\n", line);
	}
	return 42;
}

int main(int argc, char **argv)
{
	int dyn = argc > 1 && !strcmp(argv[1], "dyn"), first = dyn ? 2 : 1, uml, classic, i, j;
	int nok = 0, nfail = 0, nx = 0, nskip = 0;
	char fails[512] = "", xf[512] = "", sk[512] = "", msg[1024], self[256];
	const char *env;
	long t0 = now_ms(), mp = -1;
	ssize_t n;

	setvbuf(stdout, NULL, _IOLBF, 0);
	if (argc > 1 && !strcmp(argv[1], "fdbench"))
		return fdbench();
	prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
	setup();
	env = where(&uml, &classic);
	snprintf(self, sizeof(self), "%s/self/exe", proc_root);
	n = readlink(self, self, sizeof(self) - 8);	/* the dynamic one is next to it */
	self[n > 0 ? n : 0] = 0;
	for (i = 0; i < (int) NITEMS; i++) {
		const struct item *it = &items[i];
		int r, want = argc <= first;
		long ms;

		for (j = first; j < argc; j++)
			want |= !strcmp(argv[j], it->name);
		if (!want)
			continue;
		r = run_one(it, msg, &ms);
		if (ms > budget_s(it) * 500L)
			printf("cohost-android: %s: %s took %ld ms of its %d s\n",
			       dyn ? "dynamic" : "static", it->name, ms, budget_s(it));
		{
			char *at = strstr(msg, "@mp ");

			if (at) {
				mp = atol(at + 4);
				memmove(at, strchr(at, '\n') ? strchr(at, '\n') + 1 : at + strlen(at),
					strlen(at) + 1);
			}
		}
		if (r == 2) {
			nskip++;
			add(sk, it->name);
		} else if (r == 0) {
			nok++;
			if ((it->flags & XF_UML) && uml)
				printf("cohost-android: %s: %s passes, expected to fail here (XPASS)\n",
				       dyn ? "dynamic" : "static", it->name);
		} else if (((it->flags & XF_UML) && uml) || ((it->flags & XF_CLASSIC) && classic)) {
			nx++;
			add(xf, it->name);
			printf("cohost-android: %s: %s fails as expected: %s\n", dyn ? "dynamic" : "static",
			       it->name, msg);
		} else {
			nfail++;
			add(fails, it->name);
			printf("cohost-android: %s: %s FAILED (%ld ms): %s\n", dyn ? "dynamic" : "static",
			       it->name, ms, msg);
		}
	}
	printf("cohost-android: %s, %s, %ld cpus: %d ok, %d failed, %d expected-fail, %d skipped "
	       "in %ld s; failed {%s} xfail {%s} skipped {%s}; mprotect-4g %ld ms (%s)\n",
	       dyn ? "dynamic" : "static", env, sysconf(_SC_NPROCESSORS_ONLN), nok, nfail, nx, nskip,
	       (now_ms() - t0) / 1000, fails, xf, sk, mp, nfail ? "WRONG" : "ok");
	teardown();
	if (!dyn && argc <= first) {
		/* the same items, dynamically linked */
		char *slash;

		if (n > 0) {
			strcat(self, "-dyn");
			if (!access(self, X_OK)) {
				pid_t pid = fork();
				int st;

				if (pid == 0) {
					execl(self, self, "dyn", (char *) NULL);
					_exit(127);
				}
				waitpid(pid, &st, 0);
				if (!WIFEXITED(st) || WEXITSTATUS(st) != 42) {
					printf("cohost-android: dynamic: %s (WRONG)\n", st_str(st));
					nfail++;
				}
			} else {
				slash = strrchr(self, '/');
				printf("cohost-android: no %s, dynamic skipped\n", slash ? slash + 1 : self);
			}
		}
		printf("cohost-android: done (%s)\n", nfail ? "WRONG" : "ok");
	}
	return nfail ? 43 : 42;
}
