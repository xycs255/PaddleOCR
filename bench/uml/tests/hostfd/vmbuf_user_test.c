/*
 * /dev/vmbuf 和渲染器之间的协议（内核 arch/um/drivers/vmbuf_user.c）的主机侧测试：真的 socket，
 * 对面是本文件里的假渲染器，一个线程，按「剧本」回话——好的、不回、回晚了、序号不对、不带 fd、带两个、
 * 半截、断开、乱写。每一幕结束都查一遍：收到的 fd 一个没漏（都是名叫 vmbuf-test 的 memfd，数得清）。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <dirent.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include "vmbuf.h"

#define AB24	0x34324241u
#define RG16	0x36314752u
#define AB4H	0x48344241u

static const char *scene = "";
#define CHECK(c) do { if (!(c)) { printf("FAIL %s: %s:%d: %s\n", scene, __FILE__, __LINE__, #c); exit(1); } } while (0)
#define CHECK_EQ(a, b) do { long a_ = (a), b_ = (b); if (a_ != b_) { \
	printf("FAIL %s: %s:%d: %s = %ld，该是 %ld\n", scene, __FILE__, __LINE__, #a, a_, b_); exit(1); } } while (0)

/* ---- 假渲染器 ---- */

enum act {
	GOOD, NO_REPLY, LATE, HANGUP, HANGUP_BEFORE, BAD_SEQ, OLD_SEQ, BAD_MAGIC, BAD_OP, NO_FD, TWO_FDS, MANY_FDS,
	SHORT_MSG, LONG_MSG, EMPTY_MSG, ERR_ENOENT, ERR_NODMABUF, ERR_WEIRD, ERR_POSITIVE, ERR_WITH_FD, SLOW, FUZZ,
	G_STRIDE, G_SIZE, G_ZERO, G_WIDE, G_OVERFLOW, G_HUGE, G_NOFORMAT,
};

static struct {
	char path[108];
	int lfd;
	pthread_t th;
	atomic_int act, conns, reqs, stop;
	atomic_uint last_seq;
	atomic_int given;	/* 最近一问带来几个 fd；带来的那个的 inode */
	atomic_ulong ino;
	unsigned int seed;
} srv = { .lfd = -1 };

static int listen_on(const char *path, int backlog)
{
	struct sockaddr_un sun = { .sun_family = AF_UNIX };
	size_t n = strlen(path);
	int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);

	memcpy(sun.sun_path, path, n);
	if (path[0] == '@')
		sun.sun_path[0] = 0;
	else
		unlink(path);
	CHECK(fd >= 0 && !bind(fd, (struct sockaddr *) &sun, offsetof(struct sockaddr_un, sun_path) + n));
	CHECK(!listen(fd, backlog));
	return fd;
}

static void send_with(int c, const void *buf, size_t len, int nfds)
{
	union { struct cmsghdr h; char b[CMSG_SPACE(16 * sizeof(int))]; } ctl;
	struct iovec iov = { (void *) buf, len };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1 };
	int fds[16], i;

	for (i = 0; i < nfds; i++) {
		fds[i] = memfd_create("vmbuf-test", MFD_CLOEXEC);
		CHECK(fds[i] >= 0 && !ftruncate(fds[i], 1 << 20));
	}
	if (nfds) {
		memset(&ctl, 0, sizeof(ctl));
		mh.msg_control = ctl.b;
		mh.msg_controllen = CMSG_SPACE(nfds * sizeof(int));
		ctl.h.cmsg_level = SOL_SOCKET;
		ctl.h.cmsg_type = SCM_RIGHTS;
		ctl.h.cmsg_len = CMSG_LEN(nfds * sizeof(int));
		memcpy(CMSG_DATA(&ctl.h), fds, nfds * sizeof(int));
	}
	sendmsg(c, &mh, MSG_NOSIGNAL);	/* 对面可能已经走了 */
	for (i = 0; i < nfds; i++)
		close(fds[i]);
}

/* 收一问和它带来的 fd */
static ssize_t recv_req(int c, struct vmbuf_req *q)
{
	union { struct cmsghdr h; char b[CMSG_SPACE(4 * sizeof(int))]; } ctl;
	struct iovec iov = { q, sizeof(*q) };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = ctl.b, .msg_controllen = sizeof(ctl.b) };
	ssize_t n = recvmsg(c, &mh, MSG_CMSG_CLOEXEC);
	struct cmsghdr *m = n > 0 ? CMSG_FIRSTHDR(&mh) : NULL;
	struct stat st;
	int i, f;

	srv.given = 0;
	srv.ino = 0;
	if (!m)
		return n;
	CHECK(m->cmsg_type == SCM_RIGHTS && !(mh.msg_flags & MSG_CTRUNC));
	srv.given = (m->cmsg_len - CMSG_LEN(0)) / sizeof(int);
	for (i = 0; i < srv.given; i++) {
		memcpy(&f, CMSG_DATA(m) + i * sizeof(int), sizeof(f));
		CHECK(!fstat(f, &st));
		srv.ino = st.st_ino;
		close(f);
	}
	return n;
}

static void msleep(int ms) { struct timespec t = { ms / 1000, ms % 1000 * 1000000L }; nanosleep(&t, NULL); }

static void serve(int c)
{
	for (;;) {
		struct { struct vmbuf_rep r; char more[8]; } m;
		struct vmbuf_rep *p = &m.r;
		struct pollfd pf = { .fd = c, .events = POLLIN };
		struct vmbuf_req q;
		size_t len = sizeof(*p);
		int act, nfds, i;

		while (poll(&pf, 1, 20) == 0)
			if (srv.stop)
				return;
		if (srv.act == HANGUP_BEFORE)
			return;		/* 请求还在缓冲区里就关：对面收到 ECONNRESET */
		if (recv_req(c, &q) != sizeof(q))
			return;
		CHECK(q.magic == VMBUF_MAGIC && q.pad == 0 && q.seq != srv.last_seq);
		srv.reqs++;
		act = srv.act;
		memset(&m, 0, sizeof(m));
		*p = (struct vmbuf_rep) { .magic = VMBUF_MAGIC, .op = q.op, .seq = q.seq, .cb = q.cb };
		nfds = q.op == VMBUF_OP_GET;
		if (q.op == VMBUF_OP_GET) {
			p->width = 100;
			p->height = 50;
			p->stride = 448;
			p->fourcc = AB24;
			p->size = 448 * 50;
		} else if (q.op == VMBUF_OP_TEST_ALLOC) {
			CHECK(q.width == 7 && q.height == 9 && q.fourcc == RG16);
			p->cb = 77;
		} else if (q.op == VMBUF_OP_TEST_CHECK) {
			p->crc = 0xcafef00d;
		}
		switch (act) {
		case NO_REPLY:	srv.last_seq = q.seq; continue;
		case LATE:	msleep(VMBUF_TIMEOUT_MS + 300); break;	/* 对面早放弃了，这一条要是还能到，就会串给下一问 */
		case SLOW:	msleep(300); break;
		case HANGUP:	return;
		case BAD_SEQ:	p->seq += 5; break;
		case OLD_SEQ:	p->seq = srv.last_seq; break;
		case BAD_MAGIC:	p->magic ^= 1; break;
		case BAD_OP:	p->op = q.op == VMBUF_OP_GET ? VMBUF_OP_TEST_CHECK : VMBUF_OP_GET; break;
		case NO_FD:	nfds = 0; break;
		case TWO_FDS:	nfds = 2; break;
		case MANY_FDS:	nfds = 16; break;	/* 多到对面的控制缓冲区装不下（MSG_CTRUNC） */
		case SHORT_MSG:	len = 40; break;
		case LONG_MSG:	len = sizeof(m); break;
		case EMPTY_MSG:	len = 0; nfds = 2; break;
		case ERR_ENOENT:	p->err = -ENOENT; nfds = 0; break;
		case ERR_NODMABUF:	p->err = -EOPNOTSUPP; nfds = 0; break;
		case ERR_WEIRD:		p->err = -512; nfds = 0; break;	/* 内核里是 ERESTARTSYS，不能漏给上层 */
		case ERR_POSITIVE:	p->err = 5; nfds = 0; break;
		case ERR_WITH_FD:	p->err = -ENOENT; nfds = 1; break;
		case G_STRIDE:	p->stride = 399; break;
		case G_SIZE:	p->size = 448 * 50 - 1; break;
		case G_ZERO:	p->height = 0; break;
		case G_WIDE:	p->width = VMBUF_MAX_DIM + 1; p->stride = p->width * 4; p->size = 1 << 30; break;
		case G_OVERFLOW: p->stride = 0xffffffffu; p->height = VMBUF_MAX_DIM; p->size = 0xffffffffu; break;
		case G_HUGE:	p->size = ~0ull; break;
		case G_NOFORMAT: p->fourcc = 0; break;
		case FUZZ:
			nfds = rand_r(&srv.seed) % 4;
			len = rand_r(&srv.seed) % 3 ? sizeof(*p) : rand_r(&srv.seed) % (sizeof(m) + 1);
			for (i = rand_r(&srv.seed) % 4; i > 0; i--)
				((unsigned int *) p)[rand_r(&srv.seed) % 14] = rand_r(&srv.seed) % 2 ?
					(unsigned int) rand_r(&srv.seed) * 2654435761u : rand_r(&srv.seed) % 600u;
			break;
		}
		srv.last_seq = q.seq;
		send_with(c, &m, len, nfds);
	}
}

static void *server(void *arg)
{
	(void) arg;
	while (!srv.stop) {
		struct pollfd pf = { .fd = srv.lfd, .events = POLLIN };
		int c;

		if (poll(&pf, 1, 20) <= 0)
			continue;
		c = accept4(srv.lfd, NULL, NULL, SOCK_CLOEXEC);
		if (c < 0)
			continue;
		srv.conns++;
		serve(c);
		close(c);
	}
	return NULL;
}

static void start(void)
{
	sigset_t all, old;

	srv.stop = 0;
	srv.lfd = listen_on(srv.path, 4);
	sigfillset(&all);
	pthread_sigmask(SIG_SETMASK, &all, &old);	/* 定时器信号只打断被测的一边 */
	CHECK(!pthread_create(&srv.th, NULL, server, NULL));
	pthread_sigmask(SIG_SETMASK, &old, NULL);
}

static void stop(void)
{
	srv.stop = 1;
	pthread_join(srv.th, NULL);
	close(srv.lfd);
	if (srv.path[0] != '@')
		unlink(srv.path);
}

/* ---- 查账 ---- */

static int buf_fds_now(void)
{
	DIR *d = opendir("/proc/self/fd");
	struct dirent *e;
	int n = 0;

	while ((e = readdir(d))) {
		char l[80];
		ssize_t k = readlinkat(dirfd(d), e->d_name, l, sizeof(l) - 1);

		if (k > 0) {
			l[k] = 0;
			n += strstr(l, "vmbuf-test") != NULL;
		}
	}
	closedir(d);
	return n;
}

/* 假渲染器发完才关自己手里那份：给它一点时间 */
static int buf_fds(void)
{
	int i, n = 0;

	for (i = 0; i < 200 && (n = buf_fds_now()); i++)
		usleep(5000);
	return n;
}

static long long ms(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

static long relaxed;
static void relax(void) { relaxed++; usleep(200); }

static struct vmbuf_rep rep;
static int got;
static int give = -1;

static int ask(unsigned int op)
{
	struct vmbuf_req q = { .op = op, .cb = 42, .pad = 9, .magic = 1, .seq = 1 };

	if (op == VMBUF_OP_TEST_ALLOC)
		q = (struct vmbuf_req) { .op = op, .width = 7, .height = 9, .fourcc = RG16 };
	memset(&rep, 0xee, sizeof(rep));
	got = 12345;
	return vmbuf_user_call(&q, give, &rep, &got, relax);
}

static void good_get(void)
{
	srv.act = GOOD;
	CHECK_EQ(ask(VMBUF_OP_GET), 0);
	CHECK_EQ(rep.err, 0);
	CHECK(rep.cb == 42 && rep.width == 100 && rep.height == 50 && rep.stride == 448 &&
	      rep.fourcc == AB24 && rep.size == 448 * 50 && !rep.modifier);
	CHECK(got > 2 && got != 12345);
	CHECK(fcntl(got, F_GETFD) & FD_CLOEXEC);
	CHECK_EQ(lseek(got, 0, SEEK_END), 1 << 20);
	close(got);
}

/* 这一幕该是错误 err（连接上的错，或回话里的错），之后不用重启渲染器就能接着用，fd 不漏 */
static void expect(const char *name, int act, unsigned int op, int err, int rep_err)
{
	int conns = srv.conns;

	scene = name;
	srv.act = act;
	CHECK_EQ(ask(op), err);
	CHECK_EQ(got, -1);
	if (!err)
		CHECK_EQ(rep.err, rep_err);
	CHECK_EQ(buf_fds(), 0);
	good_get();
	/* 不可信的回话之后必须是一条新连接；渲染器自己报的错不影响连接 */
	if (err)
		CHECK(srv.conns > conns);
	else
		CHECK_EQ(srv.conns, conns);
	CHECK_EQ(buf_fds(), 0);
	printf("ok: %s\n", name);
}

static void on_alarm(int s) { (void) s; }

static void run(void)
{
	struct sigaction sa = { .sa_handler = on_alarm };	/* 没有 SA_RESTART */
	struct itimerval it = { { 0, 1000 }, { 0, 1000 } }, off = { };
	long long t;
	int i, n, c, f[64];

	scene = "没有渲染器";
	t = ms();
	n = ask(VMBUF_OP_GET);
	CHECK(n == -ENOENT || n == -ECONNREFUSED);
	CHECK(ms() - t < 500 && got == -1);
	printf("ok: %s\n", scene);

	start();
	scene = "好的，几问用同一条连接";
	good_get();
	for (i = 0; i < 20; i++)
		good_get();
	CHECK_EQ(srv.conns, 1);
	CHECK_EQ(ask(VMBUF_OP_TEST_ALLOC), 0);
	CHECK(!rep.err && rep.cb == 77 && got == -1);
	CHECK_EQ(ask(VMBUF_OP_TEST_CHECK), 0);
	CHECK(!rep.err && rep.crc == 0xcafef00d && got == -1);
	CHECK_EQ(ask(VMBUF_OP_TEST_FREE), 0);
	CHECK(!rep.err && got == -1);
	CHECK_EQ(srv.conns, 1);
	CHECK_EQ(buf_fds(), 0);
	printf("ok: %s\n", scene);

	scene = "带一个栅栏去问";
	give = memfd_create("fence", MFD_CLOEXEC);
	{
		struct stat st;

		CHECK(!fstat(give, &st));
		CHECK_EQ(ask(VMBUF_OP_FENCE), 0);
		CHECK(!rep.err && got == -1 && srv.given == 1 && srv.ino == st.st_ino);
		expect("渲染器不收栅栏", ERR_NODMABUF, VMBUF_OP_FENCE, 0, -EOPNOTSUPP);
		stop();			/* 断了重连：重发的那一问也要带着 */
		start();
		srv.act = GOOD;
		CHECK_EQ(ask(VMBUF_OP_FENCE), 0);
		CHECK(srv.given == 1 && srv.ino == st.st_ino);
		CHECK(!fstat(give, &st));	/* 还是自己的 */
	}
	close(give);
	give = -1;
	CHECK_EQ(ask(VMBUF_OP_TEST_CHECK), 0);
	CHECK_EQ(srv.given, 0);		/* 下一问不带上一问的 */
	printf("ok: %s\n", scene);

	expect("没有这个编号", ERR_ENOENT, VMBUF_OP_GET, 0, -ENOENT);
	expect("不是 AHB 做底", ERR_NODMABUF, VMBUF_OP_GET, 0, -EOPNOTSUPP);
	expect("不认识的错误码算 EIO", ERR_WEIRD, VMBUF_OP_GET, 0, -EIO);
	expect("正的错误码算 EIO", ERR_POSITIVE, VMBUF_OP_TEST_FREE, 0, -EIO);
	expect("报错还带 fd", ERR_WITH_FD, VMBUF_OP_GET, 0, -ENOENT);
	expect("序号不对", BAD_SEQ, VMBUF_OP_GET, -EPROTO, 0);
	expect("上一问的序号", OLD_SEQ, VMBUF_OP_GET, -EPROTO, 0);
	expect("magic 不对", BAD_MAGIC, VMBUF_OP_GET, -EPROTO, 0);
	expect("op 不对", BAD_OP, VMBUF_OP_GET, -EPROTO, 0);
	expect("op 不对（测试缓冲）", BAD_OP, VMBUF_OP_TEST_CHECK, -EPROTO, 0);
	expect("没带 fd", NO_FD, VMBUF_OP_GET, -EPROTO, 0);
	expect("带了两个 fd", TWO_FDS, VMBUF_OP_GET, -EPROTO, 0);
	expect("带了 16 个 fd", MANY_FDS, VMBUF_OP_GET, -EPROTO, 0);
	expect("短了", SHORT_MSG, VMBUF_OP_GET, -EPROTO, 0);
	expect("长了", LONG_MSG, VMBUF_OP_GET, -EPROTO, 0);
	expect("空的，但带着 fd", EMPTY_MSG, VMBUF_OP_GET, -EPIPE, 0);
	expect("一行装不下", G_STRIDE, VMBUF_OP_GET, -EPROTO, 0);
	expect("大小装不下", G_SIZE, VMBUF_OP_GET, -EPROTO, 0);
	expect("高是 0", G_ZERO, VMBUF_OP_GET, -EPROTO, 0);
	expect("太宽", G_WIDE, VMBUF_OP_GET, -EPROTO, 0);
	expect("stride*height 超过 32 位", G_OVERFLOW, VMBUF_OP_GET, -EPROTO, 0);
	expect("大小超过 63 位", G_HUGE, VMBUF_OP_GET, -EPROTO, 0);
	expect("没有格式", G_NOFORMAT, VMBUF_OP_GET, -EPROTO, 0);
	/* 旧连接断了重连一次，还断就算了：不会没完没了 */
	n = srv.conns;
	expect("收了请求就断开", HANGUP, VMBUF_OP_GET, -EPIPE, 0);
	CHECK_EQ(srv.conns - n, 2);
	expect("不收请求就断开", HANGUP_BEFORE, VMBUF_OP_GET, -EPIPE, 0);

	scene = "两问之间渲染器重启";
	stop();
	start();
	good_get();
	printf("ok: %s\n", scene);

	scene = "渲染器没了又回来";
	stop();
	n = ask(VMBUF_OP_GET);
	CHECK(n == -ENOENT || n == -ECONNREFUSED);
	start();
	good_get();
	printf("ok: %s\n", scene);

	scene = "不回话";
	srv.act = NO_REPLY;
	relaxed = 0;
	t = ms();
	CHECK_EQ(ask(VMBUF_OP_GET), -ETIMEDOUT);
	t = ms() - t;
	CHECK(t >= VMBUF_TIMEOUT_MS && t < VMBUF_TIMEOUT_MS + 300);
	CHECK(relaxed > 40);
	good_get();
	printf("ok: %s（%lld 毫秒，让出 CPU %ld 次）\n", scene, t, relaxed);

	scene = "回晚了的不算给下一问";
	srv.act = LATE;
	CHECK_EQ(ask(VMBUF_OP_GET), -ETIMEDOUT);
	srv.act = GOOD;
	CHECK_EQ(ask(VMBUF_OP_TEST_CHECK), 0);		/* 晚到的是 GET 的回话，带着 fd */
	CHECK(rep.op == VMBUF_OP_TEST_CHECK && rep.crc == 0xcafef00d && got == -1);
	good_get();
	CHECK_EQ(buf_fds(), 0);
	printf("ok: %s\n", scene);

	scene = "每毫秒被信号打断一次";
	sigaction(SIGALRM, &sa, NULL);
	setitimer(ITIMER_REAL, &it, NULL);
	srv.act = SLOW;
	t = ms();
	CHECK_EQ(ask(VMBUF_OP_GET), 0);
	CHECK(!rep.err && got >= 0 && ms() - t >= 290);
	close(got);
	srv.act = NO_REPLY;
	t = ms();
	CHECK_EQ(ask(VMBUF_OP_GET), -ETIMEDOUT);
	CHECK(ms() - t < VMBUF_TIMEOUT_MS + 300);
	setitimer(ITIMER_REAL, &off, NULL);
	good_get();
	printf("ok: %s\n", scene);

	scene = "乱写";
	for (i = n = 0; i < 20000; i++) {
		int e;

		srv.act = FUZZ;
		e = ask(VMBUF_OP_GET);
		CHECK(e == 0 || e == -EPROTO || e == -EPIPE);	/* EPIPE：长度 0 和断开分不出来 */
		if (e || rep.err) {
			CHECK_EQ(got, -1);
			if (!e)
				CHECK(rep.err == -ENOENT || rep.err == -EIO || rep.err == -EINVAL ||
				      rep.err == -ENOMEM || rep.err == -EOPNOTSUPP);
			continue;
		}
		CHECK(got >= 0 && rep.width && rep.width <= VMBUF_MAX_DIM && rep.height &&
		      rep.height <= VMBUF_MAX_DIM);
		CHECK((unsigned __int128) rep.stride * rep.height <= rep.size);
		CHECK((unsigned long long) rep.width * vmbuf_bpp(rep.fourcc) <= rep.stride);
		close(got);
		n++;
	}
	CHECK_EQ(buf_fds(), 0);
	CHECK(n > 1000 && n < 19000);
	good_get();
	printf("ok: %s（20000 问，%d 问回得像样）\n", scene, n);
	stop();

	/* 有人监听但没人 accept，队也满了：connect() 自己会一直等 */
	scene = "没人 accept";
	srv.lfd = listen_on(srv.path, 0);
	for (c = 0; c < 64; c++) {
		struct sockaddr_un sun = { .sun_family = AF_UNIX };

		strcpy(sun.sun_path, srv.path);
		if (srv.path[0] == '@')
			sun.sun_path[0] = 0;
		f[c] = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
		if (connect(f[c], (struct sockaddr *) &sun,
			    offsetof(struct sockaddr_un, sun_path) + strlen(srv.path)))
			break;
	}
	CHECK(c < 64 && errno == EAGAIN);
	t = ms();
	CHECK_EQ(ask(VMBUF_OP_GET), -ETIMEDOUT);
	t = ms() - t;
	CHECK(t >= VMBUF_TIMEOUT_MS && t < VMBUF_TIMEOUT_MS + 300);
	for (; c >= 0; c--)
		close(f[c]);
	close(srv.lfd);
	unlink(srv.path);
	printf("ok: %s\n", scene);
}

int main(int argc, char **argv)
{
	const char *dir = getenv("TMPDIR") ? getenv("TMPDIR") : "/tmp";
	char big[200];

	setvbuf(stdout, NULL, _IOLBF, 0);
	srv.seed = argc > 1 ? strtoul(argv[1], NULL, 0) : 1;
	scene = "参数";
	memset(big, 'x', sizeof(big) - 1);
	big[sizeof(big) - 1] = 0;
	CHECK_EQ(vmbuf_user_init(""), -EINVAL);
	CHECK_EQ(vmbuf_user_init(big), -EINVAL);
	CHECK(vmbuf_bpp(AB24) == 4 && vmbuf_bpp(RG16) == 2 && vmbuf_bpp(AB4H) == 8 && !vmbuf_bpp(0) &&
	      !vmbuf_bpp(0x12345678));

	snprintf(srv.path, sizeof(srv.path), "%s/vmbuf-%d", dir, getpid());
	CHECK_EQ(vmbuf_user_init(srv.path), 0);
	run();
	return 0;
}
