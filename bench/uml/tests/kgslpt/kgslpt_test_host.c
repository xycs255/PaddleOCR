// SPDX-License-Identifier: GPL-2.0
/*
 * Runs arch/um/drivers/kgslpt_test.c (patch 0072, the /proc/kgslpt-test steps) on the host: the
 * kernel APIs it uses are stand-ins (kmalloc = calloc, a seq_file that appends to a buffer, a
 * fake "current"), the rest is the very same source, linked with the very same engine
 * (kgslpt_marshal.c, kgslpt_rules.c). So the steps, their expectations and the G2 lines they
 * print are exercised before the phone ever sees them. It cannot test the kernel-only parts
 * (real ktime, real borrower state, real kmalloc).
 *
 * The harness is built with -Ishim, where check-kgslpt.sh makes empty linux/ and asm/ (empty) files for the
 * #includes of kgslpt_test.c; everything they would have declared is here.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

typedef uint8_t u8;
typedef uint16_t u16;
typedef uint32_t u32;
typedef unsigned long long u64;		/* the kernel's u64 is not unsigned long */
#define __init
#define __printf(a, b) __attribute__((format(printf, a, b)))
#define GFP_KERNEL 0
#define device_initcall(fn) static int (*shim_initcall_##fn)(void) __attribute__((unused)) = fn
#define NOT_USED __attribute__((unused))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))

static void *kzalloc(size_t n, int gfp) { (void)gfp; return calloc(1, n); }
static void *kmalloc(size_t n, int gfp) { (void)gfp; return malloc(n); }
static void kfree(void *p) { free(p); }

static void *memchr_inv(const void *p, int c, size_t n)
{
	const unsigned char *b = p;

	for (size_t i = 0; i < n; i++)
		if (b[i] != (unsigned char)c)
			return (void *)(b + i);
	return NULL;
}

static size_t strscpy(char *d, const char *s, size_t n)
{
	snprintf(d, n, "%s", s);
	return strlen(d);
}

static u64 div_u64(u64 a, u32 b) { return a / b; }

static u64 ktime_get_ns(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (u64)ts.tv_sec * 1000000000ull + (u64)ts.tv_nsec;
}

struct seq_file { char *buf; size_t len; };

static void seq_vprintf(struct seq_file *m, const char *fmt, va_list ap)
{
	char *s;
	int n = vasprintf(&s, fmt, ap);

	if (n < 0)
		abort();
	m->buf = realloc(m->buf, m->len + (size_t)n + 1);
	memcpy(m->buf + m->len, s, (size_t)n + 1);
	m->len += (size_t)n;
	free(s);
}

static __printf(2, 3) void seq_printf(struct seq_file *m, const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	seq_vprintf(m, fmt, ap);
	va_end(ap);
}

static void seq_puts(struct seq_file *m, const char *s) { seq_printf(m, "%s", s); }
static void seq_putc(struct seq_file *m, char c) { seq_printf(m, "%c", c); }

struct inode;
struct file;
struct proc_ops {
	int (*proc_open)(struct inode *, struct file *);
	long (*proc_read)(void);
	long (*proc_lseek)(void);
	int (*proc_release)(struct inode *, struct file *);
};
static int single_open_size(struct file *f, int (*show)(struct seq_file *, void *), void *d, size_t size)
{
	(void)f; (void)show; (void)d; (void)size;
	return 0;
}
static int single_release(struct inode *i, struct file *f) { (void)i; (void)f; return 0; }
static long seq_read(void) { return 0; }
static long seq_lseek(void) { return 0; }
static int shim_proc_made;
static char shim_proc_name[32];
static int shim_proc_mode;
static void *proc_create(const char *n, int mode, void *parent, const struct proc_ops *ops)
{
	(void)parent; (void)ops;
	shim_proc_made++;
	snprintf(shim_proc_name, sizeof(shim_proc_name), "%s", n);
	shim_proc_mode = mode;
	return NULL;
}

/* kgslpt_kern.c's switch: "kgslpt=1" */
bool kgslpt_enabled = true;

/* the borrower state k.gate looks at */
static int shim_borrower = 1;
struct shim_mm { struct { int cohost; } context; };
struct shim_task { struct shim_mm *mm; struct { void *cohost_home; } thread; };
static struct shim_mm shim_the_mm = { { 1 } };
static struct shim_task shim_the_task = { &shim_the_mm, { (void *)1 } };
#define current (&shim_the_task)
static int os_cohost_is_borrower(void) { return shim_borrower; }

#include "kgslpt_test.c"

static int check_lines(const char *buf, int *npass, int *nfail, int *nskip)
{
	const char *p = buf;
	int lines = 0, done = 0;

	*npass = *nfail = *nskip = 0;
	while (*p) {
		const char *e = strchr(p, '\n');
		size_t n = e ? (size_t)(e - p) : strlen(p);
		char line[256];

		if (!e || n >= sizeof(line) || n > 200) {
			fprintf(stderr, "bad line length: %.60s\n", p);
			return -1;
		}
		memcpy(line, p, n);
		line[n] = 0;
		for (size_t i = 0; i < n; i++)
			if ((unsigned char)line[i] < 0x20 || (unsigned char)line[i] > 0x7e) {
				fprintf(stderr, "non-ASCII in: %s\n", line);
				return -1;
			}
		if (strncmp(line, "G2 k.", 5)) {
			fprintf(stderr, "line does not start with 'G2 k.': %s\n", line);
			return -1;
		}
		if (done) {
			fprintf(stderr, "line after k.done: %s\n", line);
			return -1;
		}
		if (!strncmp(line, "G2 k.done ", 10)) {
			done = 1;
		} else {
			char step[64], st[8];

			if (sscanf(line, "G2 k.%63s %7s", step, st) != 2 ||
			    (strcmp(st, "PASS") && strcmp(st, "FAIL") && strcmp(st, "SKIP"))) {
				fprintf(stderr, "bad step line: %s\n", line);
				return -1;
			}
			if (strlen(line) > 0 && line[strlen(line) - 1] == ' ') {
				fprintf(stderr, "trailing space: '%s'\n", line);
				return -1;
			}
			*npass += !strcmp(st, "PASS");
			*nfail += !strcmp(st, "FAIL");
			*nskip += !strcmp(st, "SKIP");
		}
		lines++;
		p = e + 1;
	}
	return done ? lines : -1;
}

int main(void)
{
	static const char *want[] = { "gate", "rules", "unknown", "mismatch", "e2big", "getprop", "efault",
				      "rollback", "import", "submit", "fence", "hist", "timing" };
	const int nwant = sizeof(want) / sizeof(want[0]);
	int rc = 0;

	for (int cohost = 1; cohost >= 0; cohost--) {
		struct seq_file m = { NULL, 0 };
		int np, nf, ns, lines;
		char tail[64];

		shim_borrower = cohost;
		if (kgslpt_test_show(&m, NULL)) {
			fprintf(stderr, "show failed\n");
			return 1;
		}
		fputs(m.buf, stdout);
		lines = check_lines(m.buf, &np, &nf, &ns);
		if (lines != nwant + 1) {
			fprintf(stderr, "expected %d lines (the steps + done), got %d\n", nwant + 1, lines);
			rc = 1;
		}
		/* the steps are all there, in order */
		const char *q = m.buf;

		for (int i = 0; i < nwant; i++) {
			char key[32];

			snprintf(key, sizeof(key), "G2 k.%s ", want[i]);
			if (strncmp(q, key, strlen(key))) {
				fprintf(stderr, "step %d should be %s, line is: %.40s\n", i, want[i], q);
				rc = 1;
			}
			q = strchr(q, '\n') + 1;
		}
		snprintf(tail, sizeof(tail), "G2 k.done %s pass=%d fail=%d\n", nf ? "FAIL" : "PASS", np, nf);
		if (strcmp(q, tail)) {
			fprintf(stderr, "bad k.done line: %s (want %s)\n", q, tail);
			rc = 1;
		}
		if (nf || np != (cohost ? nwant : nwant - 1) || ns != (cohost ? 0 : 1)) {
			fprintf(stderr, "cohost=%d: pass=%d fail=%d skip=%d\n", cohost, np, nf, ns);
			rc = 1;
		}
		if (!cohost && strncmp(m.buf, "G2 k.gate SKIP reason=not_cohost\n", 33)) {
			fprintf(stderr, "gate line without a borrower: %.40s\n", m.buf);
			rc = 1;
		}
		free(m.buf);
	}
	/* /proc/kgslpt-test exists only with kgslpt=1, and is root only */
	kgslpt_enabled = false;
	shim_proc_made = 0;
	if (kgslpt_test_init() || shim_proc_made) {
		fprintf(stderr, "kgslpt-test registered without kgslpt=1\n");
		rc = 1;
	}
	kgslpt_enabled = true;
	if (kgslpt_test_init() || shim_proc_made != 1 || strcmp(shim_proc_name, "kgslpt-test") || shim_proc_mode != 0400) {
		fprintf(stderr, "kgslpt-test with kgslpt=1: made=%d name=%s mode=%o\n", shim_proc_made, shim_proc_name, shim_proc_mode);
		rc = 1;
	}
	if (!rc)
		printf("ok: kgslpt_test.c steps run on the host (cohost and not)\n");
	return rc;
}
