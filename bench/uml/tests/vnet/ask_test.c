/*
 * bess_ask_vnet() and user_init_unix_fds() from arch/um/drivers/vector_user.c (ask.inc), against peers that behave and
 * peers that do not. The device is opened and closed again and again: each time it asks, and no fd is left behind.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <stdbool.h>

#define CATCH_EINTR(expr) while ((errno = 0, ((expr) < 0)) && (errno == EINTR))
static long long os_nsecs(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000LL + t.tv_nsec;
}
/* the rest of the kernel user_init_unix_fds() needs */
struct arglist { const char *vnet, *dst; };
struct vector_fds { int rx_fd, tx_fd; void *remote_addr; int remote_addr_size; bool vnet; };
static char *uml_vector_fetch_arg(struct arglist *a, char *k) { return (char *)(!strcmp(k, "vnet") ? a->vnet : !strcmp(k, "dst") ? a->dst : NULL); }
#define uml_kmalloc(n, f) malloc(n)
#define kfree free
#define os_close_file close
#define printk(...) do { } while (0)
enum { ID_BESS = 1 };
#define MAX_UN_LEN 107
#include "ask.inc"

static int fails;
static struct peer { const char *say; int len, delay_ms, hang_up, fd, heard; } P;

static void *peer(void *arg)
{
	char b[64];
	ssize_t n;

	(void)arg;
	CATCH_EINTR(n = recv(P.fd, b, sizeof(b), 0));
	P.heard = n == 8 && !memcmp(b, "UMVNET1\n", 8);
	if (P.delay_ms) {
		struct timespec t = { P.delay_ms / 1000, P.delay_ms % 1000 * 1000000L };

		while (nanosleep(&t, &t) < 0 && errno == EINTR)
			;
	}
	if (P.say)
		send(P.fd, P.say, P.len, MSG_NOSIGNAL);
	if (P.hang_up)
		shutdown(P.fd, SHUT_RDWR);
	return NULL;
}

static void check(const char *what, struct peer p, int want, int min_ms, int max_ms)
{
	int sv[2], got, ms;
	pthread_t t;
	long long t0;

	if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, sv))
		abort();
	P = p;
	P.fd = sv[1];
	pthread_create(&t, NULL, peer, NULL);
	t0 = os_nsecs();
	got = bess_ask_vnet(sv[0]);
	ms = (os_nsecs() - t0) / 1000000;
	pthread_join(t, NULL);
	if (got != want || !P.heard || ms < min_ms || ms > max_ms) {
		printf("FAIL %s: %d after %d ms, want %d\n", what, got, ms, want);
		fails++;
	}
	close(sv[0]);
	close(sv[1]);
}

/* a vmnet: it answers what say[] has for this connection, NULL is nothing, and tells what came first on each */
static struct { int ln, n, fd[8]; const char *say[8]; char first[8][16]; } W;
static void *server(void *arg)
{
	for (;;) {
		int i, fd = accept(W.ln, NULL, NULL);
		struct timeval t = { 0, 50000 };

		if (fd < 0)
			return NULL;
		i = W.n++;
		W.fd[i] = fd;
		setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof(t));
		CATCH_EINTR(recv(fd, W.first[i], sizeof(W.first[i]) - 1, 0));
		if (W.say[i])
			send(fd, W.say[i], strlen(W.say[i]), MSG_NOSIGNAL);
	}
}
static int fds(void)
{
	DIR *d = opendir("/proc/self/fd");
	int n = 0;

	while (readdir(d))
		n++;
	closedir(d);
	return n;
}
static void opens(const char *dst)
{
	static const struct { const char *vnet, *say; bool want; int conns, asked; } T[] = {
		{ "1", "UMVNET1\n", true, 1, 1 }, { "1", "UMVNET0\n", false, 1, 1 }, { "1", NULL, false, 2, 1 },
		{ "1", "UMVNET1\n", true, 1, 1 }, { NULL, "UMVNET1\n", false, 1, 0 }, { "0", "UMVNET1\n", false, 1, 0 },
		{ "1", "UMVNET1\n", true, 1, 1 },
	};
	struct sockaddr_un u = { .sun_family = AF_UNIX };
	pthread_t t;
	int before;

	strncpy(u.sun_path, dst, sizeof(u.sun_path) - 1);
	unlink(dst);
	W.ln = socket(AF_UNIX, SOCK_SEQPACKET, 0);
	if (bind(W.ln, (struct sockaddr *)&u, sizeof(u)) || listen(W.ln, 8))
		abort();
	before = fds();
	for (size_t i = 0; i < sizeof(T) / sizeof(T[0]); i++) {
		struct arglist a = { T[i].vnet, dst };
		struct vector_fds *f;
		int k, asked = 0;

		memset(W.first, 0, sizeof(W.first));
		W.n = 0;
		W.say[0] = T[i].say;
		pthread_create(&t, NULL, server, NULL);
		f = user_init_unix_fds(&a, ID_BESS);
		usleep(200000);
		pthread_cancel(t);
		pthread_join(t, NULL);
		for (k = 0; k < W.n; k++)
			asked += !strcmp(W.first[k], "UMVNET1\n");
		if (!f || f->vnet != T[i].want || f->rx_fd != f->tx_fd || W.n != T[i].conns || asked != T[i].asked ||
		    (W.n && strcmp(W.first[0], T[i].asked ? "UMVNET1\n" : ""))) {
			printf("FAIL open %zu: vnet %d, %d connections, asked %d times\n", i, f ? f->vnet : -1, W.n, asked);
			fails++;
		}
		if (f) {
			close(f->rx_fd);
			free(f->remote_addr);
			free(f);
		}
		for (k = 0; k < W.n; k++)
			close(W.fd[k]);
		if (fds() != before) {
			printf("FAIL open %zu: %d fds left behind\n", i, fds() - before);
			fails++;
		}
	}
	close(W.ln);
	unlink(dst);
}

static void tick(int s) { (void)s; }

int main(int argc, char **argv)
{
	struct itimerval it = { { 0, 1000 }, { 0, 1000 } };
	struct sigaction sa = { .sa_handler = tick };

	if (argc > 1) {		/* a real vmnet: prints what it answers */
		struct sockaddr_un u = { .sun_family = AF_UNIX };
		int fd = socket(AF_UNIX, SOCK_SEQPACKET, 0);
		long long t0 = os_nsecs();

		strncpy(u.sun_path, argv[1], sizeof(u.sun_path) - 1);
		if (connect(fd, (struct sockaddr *)&u, sizeof(u)))
			return perror("connect"), 1;
		printf("%d ", bess_ask_vnet(fd));
		printf("%lld ms\n", (os_nsecs() - t0) / 1000000);
		return 0;
	}
	/* second round: with a signal every millisecond, like the guest's own timers and SIGIOs */
	for (int i = 0; i < 2; i++) {
		check("agrees", (struct peer){ "UMVNET1\n", 8 }, 1, 0, 500);
		check("agrees late", (struct peer){ "UMVNET1\n", 8, 300 }, 1, 290, 700);
		check("refuses", (struct peer){ "UMVNET0\n", 8 }, 0, 0, 500);
		check("says something else", (struct peer){ "UMVNET2\n", 8 }, -1, 0, 500);
		check("a frame", (struct peer){ "UMVNET1\n\0\0\0\0\0\0\0\0\0\0\0\0\0", 20 }, -1, 0, 500);
		check("says nothing", (struct peer){ 0 }, -1, 900, 1600);
		check("hangs up", (struct peer){ .hang_up = 1 }, -1, 0, 500);
		sigaction(SIGALRM, &sa, NULL);
		setitimer(ITIMER_REAL, &it, NULL);
	}
	setitimer(ITIMER_REAL, &(struct itimerval){ 0 }, NULL);
	{
		char dst[60];

		snprintf(dst, sizeof(dst), "/tmp/check-vnet.%d", getpid());
		opens(dst);
	}
	if (!fails)
		printf("ok   the question about vnet=1: every kind of answer, with and without signals; asked at each open, no fd left behind\n");
	return fails != 0;
}
