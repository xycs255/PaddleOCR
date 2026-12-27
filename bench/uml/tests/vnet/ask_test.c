/* bess_ask_vnet() from arch/um/drivers/vector_user.c (ask.inc), against peers that behave and peers that do not */
#define _GNU_SOURCE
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
	if (!fails)
		printf("ok   the question about vnet=1: every kind of answer, with and without signals\n");
	return fails != 0;
}
