/*
 * 0055, for qemu-test.sh CONSOLE_ECHO=1, on the host side of UML's
 * console: copies UML's console output through, and answers every
 * "cohost-echo-mark <n>" line in it by typing "cohost-echo-back <n>" into
 * UML's console input (the FIFO named by argv[1], which run.sh feeds to
 * UML's stdin). cohost-hello's irq item times the round trip: the console
 * interrupt has to reach the guest while a co-hosted task spins on CPU 0.
 */
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static void put(int fd, const char *p, size_t n)
{
	while (n) {
		ssize_t w = write(fd, p, n);

		if (w <= 0)
			return;
		p += w;
		n -= w;
	}
}

int main(int argc, char **argv)
{
	char buf[4096], line[256], ans[64];
	int fifo, len = 0, n;

	if (argc < 2 || (fifo = open(argv[1], O_WRONLY)) < 0)
		return 1;
	while ((n = read(0, buf, sizeof(buf))) > 0) {
		int i;

		put(1, buf, n);
		for (i = 0; i < n; i++) {
			const char *m;
			int k;

			if (buf[i] != '\n') {
				if (len < (int) sizeof(line) - 1)
					line[len++] = buf[i];
				continue;
			}
			line[len] = 0;
			len = 0;
			m = strstr(line, "cohost-echo-mark ");
			if (m && sscanf(m, "cohost-echo-mark %d", &k) == 1) {
				snprintf(ans, sizeof(ans), "cohost-echo-back %d\n", k);
				put(fifo, ans, strlen(ans));
			}
		}
	}
	return 0;
}
