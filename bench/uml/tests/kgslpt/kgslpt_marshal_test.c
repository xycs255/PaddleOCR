// SPDX-License-Identifier: GPL-2.0
/*
 * Host unit test of the kgsl passthrough forwarding engine (arch/um/drivers/
 * kgslpt_marshal.c + kgslpt_rules.c, taken from the patches by check-kgslpt.sh).
 * Never touches a device: "user memory" is a flat block, the "host" is a
 * script, the allocator keeps canaries and a table (so a double free or a
 * leak fails the case). Build and run it with check-kgslpt.sh (ASan, UBSan,
 * clang, TSan). The calls Turnip makes, against a host that keeps books, are in
 * kgslpt_turnip_cases.h.
 *
 *   kgslpt_marshal_test [case ...]      all cases, or just the named ones
 *   KGSLPT_FUZZ_ITERS=<n>               fuzz iterations (default 2000000)
 *   KGSLPT_TABLE=qcom                   the cases that hold for it as well, with the table of
 *                                       kgslpt_profile=qcom in the place of the usual one
 *   KGSLPT_CONC_CALLS=<n>               calls per thread in "concurrency" (default 100000)
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <linux/ioctl.h>

#include "kgsl_uapi_min.h"
#include "kgslpt_marshal.h"
#include "kgslpt_uapi.h"

/* ---------------------------------------------------------------- checks */

static const char *g_case = "?";
static int g_checks;

static void die(int line, const char *expr)
{
	fprintf(stderr, "FAIL case=%s line=%d: %s\n", g_case, line, expr);
	exit(1);
}
#define CHECK(c) do { g_checks++; if (!(c)) die(__LINE__, #c); } while (0)

/* the errno values the engine uses are the host's */
_Static_assert(KP_EIO == EIO && KP_E2BIG == E2BIG && KP_EBADF == EBADF && KP_ENOMEM == ENOMEM &&
	       KP_EACCES == EACCES && KP_EFAULT == EFAULT && KP_EINVAL == EINVAL &&
	       KP_ENOTTY == ENOTTY && KP_ENOSYS == ENOSYS, "errno");
_Static_assert(KP_IOC_W == _IOC_WRITE && KP_IOC_R == _IOC_READ, "ioc dir");

/* ------------------------------------------------------------ the fake world */

#define MEMSZ	6144
#define BUF	256		/* the guest's value buffer */
#define BUFSZ	4096
#define GUARD	16
#define NBLK	64
#define NCALL	8
#define TAG	(0x2aULL << 56)

enum hfd_state { H_CLOSED = 0, H_OPEN /* the host's call made it, nobody has it yet */, H_RESERVED, H_GUEST };

struct blk { uint8_t *raw; void *user; size_t n; int live; };

struct env;
typedef long (*host_fn)(struct env *e, uint32_t cmd, void *top);

struct hcall { uint32_t cmd; uint8_t top[96]; size_t n; };

struct env {
	uint8_t *mem;
	size_t memsz;
	uint64_t base;
	int do_untag;			/* untag clears the top byte; else ops.untag = NULL */
	long inj_from, inj_to, inj_alloc, inj_host;	/* fail the Nth such call (1-based) */
	long n_from, n_to, n_alloc, n_host;
	int copy_from_calls, copy_to_calls;
	struct blk blks[NBLK];
	int nblk, nlive, bad_free, bad_canary, overflow;
	int host_calls;
	struct hcall hc[NCALL];
	long force[NCALL];
	unsigned force_mask;		/* bit n: host call n returns force[n] (after running host_fn) */
	long force_first_ret;		/* what the first host call returned */
	host_fn fn;
	uint64_t user_value;		/* the guest pointer the host must not see */
	int bad_ptr_seen;
	/* fd hooks */
	uint8_t held[128];		/* references on host fd 100 + n */
	uint8_t hfd[64];		/* host fd 200 + n: enum hfd_state */
	int fd_kind;			/* the kind the last hook was told */
	int bad_fd;			/* a hook was given an fd or a token it must not get */
	long inj_fdin, inj_res, inj_q;	/* fail the Nth fd_in / reserve / quota reserve */
	long n_fdin, n_res, n_q;
	void *priv;			/* the host of kgslpt_turnip_cases.h */
	int fd_in_calls, fd_put_calls, res_calls, commit_calls, abort_calls;
	int fd_in_err;			/* fd_in fails with this */
	int res_fail_at;		/* the Nth reserve fails (1-based) with -ENOMEM */
	int res_closed;			/* host fds closed by the reserve on failure */
	int toks;			/* tokens outstanding */
	int fd_hooks;			/* install the fd hooks */
	int have_now, have_log;
	int q_on;			/* install the quota hook */
	long q_res, q_com, q_can, q_free;	/* every reserve ends in exactly one commit or cancel */
	long q_ctx;			/* live contexts */
	long q_cap_ctx, q_cap_obj;
	uint64_t q_bytes, q_cap_bytes;
	struct { uint32_t id; uint64_t size; int used; } q_obj[64];
	long q_nobj;
	long q_perf;
	int q_later, q_later_checks, q_later_full;	/* frees on an event */
	uint32_t q_later_id;
	uint64_t q_later_ev, later_seen;	/* the event as the quota hook and as the host got it */
	uint64_t now;
	struct kp_log log[64];
	int nlog;
	struct kp_stats *st;
	struct kp_stats own;
};

static uint64_t untag_fn(void *c, uint64_t a)
{
	(void)c;
	return a & 0x00ffffffffffffffULL;
}

static int in_mem(struct env *e, uint64_t a, size_t n)
{
	return a >= e->base && n <= e->memsz && a - e->base <= e->memsz - n;
}

static int copy_from_fn(void *c, void *dst, uint64_t a, kp_size n)
{
	struct env *e = c;

	e->copy_from_calls++;
	if (e->inj_from && ++e->n_from == e->inj_from)
		return -KP_EFAULT;
	if (!in_mem(e, a, n))
		return -KP_EFAULT;
	memcpy(dst, e->mem + (a - e->base), n);
	return 0;
}

static int copy_to_fn(void *c, uint64_t a, const void *src, kp_size n)
{
	struct env *e = c;

	e->copy_to_calls++;
	if (e->inj_to && ++e->n_to == e->inj_to)
		return -KP_EFAULT;
	if (!in_mem(e, a, n))
		return -KP_EFAULT;
	memcpy(e->mem + (a - e->base), src, n);
	return 0;
}

static void *alloc_fn(void *c, kp_size n)
{
	struct env *e = c;
	struct blk *b;
	uint8_t *raw;

	if (e->inj_alloc && ++e->n_alloc == e->inj_alloc)
		return NULL;
	if (e->nblk >= NBLK && e->nlive == 0)
		e->nblk = 0;				/* a case with many calls: the old ones are done with */
	if (e->nblk >= NBLK) {
		e->overflow++;
		return NULL;
	}
	raw = malloc(n + 2 * GUARD);
	if (!raw)
		return NULL;
	memset(raw, 0xC3, GUARD);
	memset(raw + GUARD, 0, n);			/* zeroed, as the engine is promised */
	memset(raw + GUARD + n, 0xC3, GUARD);
	b = &e->blks[e->nblk++];
	b->raw = raw;
	b->user = raw + GUARD;
	b->n = n;
	b->live = 1;
	e->nlive++;
	return b->user;
}

static void free_fn(void *c, void *p)
{
	struct env *e = c;
	int i, dead = 0;

	/* malloc reuses addresses: a live block wins over an older, freed one at the same address */
	for (i = e->nblk - 1; i >= 0; i--) {
		struct blk *b = &e->blks[i];

		if (b->user != p)
			continue;
		if (!b->live) {
			dead = 1;
			continue;
		}
		for (size_t k = 0; k < GUARD; k++)
			if (b->raw[k] != 0xC3 || b->raw[GUARD + b->n + k] != 0xC3)
				e->bad_canary++;
		b->live = 0;
		e->nlive--;
		free(b->raw);
		b->raw = NULL;
		return;
	}
	e->bad_free++;			/* freed twice (dead) or never allocated here: do not call free() */
	(void)dead;
}

static struct blk *find_live(struct env *e, const void *p)
{
	for (int i = 0; i < e->nblk; i++)
		if (e->blks[i].live && (const uint8_t *)p >= (uint8_t *)e->blks[i].user &&
		    (const uint8_t *)p < (uint8_t *)e->blks[i].user + e->blks[i].n)
			return &e->blks[i];
	return NULL;
}

/* the n bytes at p are the user part of a live block: what the host may touch */
static int live_range(struct env *e, uint64_t p, uint64_t n)
{
	struct blk *b = find_live(e, (void *)(uintptr_t)p);

	return b && n <= b->n - (size_t)((uint8_t *)(uintptr_t)p - (uint8_t *)b->user);
}

/* the host hands out its lowest free fd, as an open() would */
static int host_open_fd(struct env *e)
{
	for (int i = 0; i < 64; i++)
		if (e->hfd[i] == H_CLOSED) {
			e->hfd[i] = H_OPEN;
			return 200 + i;
		}
	abort();
}

/* a host fd in a list or a struct must be one a reference is held on */
static int host_fd_ok(struct env *e, uint64_t p)
{
	int fd;

	if (!live_range(e, p, 4))
		return 0;
	memcpy(&fd, (void *)(uintptr_t)p, 4);
	return fd >= 100 && fd < 228 && e->held[fd - 100];
}

/* every pointer a host kgsl would follow, for the calls that have one: 0 or -EFAULT / -EBADF */
static long host_follow(struct env *e, uint32_t cmd, const void *top)
{
	if (cmd == KGSLPT_IOCTL_GPUOBJ_ALLOC) {
		struct kgslpt_gpuobj_alloc a;

		memcpy(&a, top, sizeof(a));
		return a.metadata_len ? (live_range(e, a.metadata, a.metadata_len) ? 0 : -EFAULT) : a.metadata ? -EFAULT : 0;
	}
	if (cmd == KGSLPT_IOCTL_GPUOBJ_FREE) {
		struct kgslpt_gpuobj_free f;

		memcpy(&f, top, sizeof(f));
		if (f.flags) {		/* only with the qcom table */
			if (f.flags != 1 || f.type != 1 || f.len != 8 || !live_range(e, f.priv, 8))
				return -EFAULT;
			memcpy(&e->later_seen, (void *)(uintptr_t)f.priv, 8);
			return 0;
		}
		return f.priv || f.len ? -EFAULT : 0;
	}
	if (cmd == KGSLPT_IOCTL_GPUOBJ_IMPORT) {
		struct kgslpt_gpuobj_import i;

		memcpy(&i, top, sizeof(i));
		return i.priv_len == 4 && live_range(e, i.priv, 4) ? (host_fd_ok(e, i.priv) ? 0 : -EBADF) : -EFAULT;
	}
	if (cmd == KGSLPT_IOCTL_GPUOBJ_SYNC) {
		struct kgslpt_gpuobj_sync s;

		memcpy(&s, top, sizeof(s));
		return s.obj_len == 24 && live_range(e, s.objs, (uint64_t)s.count * 24) ? 0 : -EFAULT;
	}
	if (cmd == KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK) {
		struct kgslpt_gpumem_sync_cache_bulk s;

		memcpy(&s, top, sizeof(s));
		return live_range(e, s.id_list, (uint64_t)s.count * 4) ? 0 : -EFAULT;
	}
	if (cmd == KGSLPT_IOCTL_TIMESTAMP_EVENT) {
		struct kgslpt_timestamp_event t;

		memcpy(&t, top, sizeof(t));
		return t.len == 4 && live_range(e, t.priv, 4) ? 0 : -EFAULT;
	}
	if (cmd == KGSLPT_IOCTL_GPU_COMMAND) {
		struct kgslpt_gpu_command g;
		const struct kgslpt_command_syncpoint *sp;

		memcpy(&g, top, sizeof(g));
		if (g.flags & KGSLPT_CMDBATCH_SYNC ? g.numcmds || g.cmdlist || !g.numsyncs :
		    g.numcmds == 0 || g.cmdsize != 32 || !live_range(e, g.cmdlist, (uint64_t)g.numcmds * 32))
			return -EFAULT;
		if (g.numobjs ? g.objsize != 32 || !live_range(e, g.objlist, (uint64_t)g.numobjs * 32) : g.objlist != 0)
			return -EFAULT;
		if (g.numsyncs ? g.syncsize != 24 || !live_range(e, g.synclist, (uint64_t)g.numsyncs * 24) : g.synclist != 0)
			return -EFAULT;
		sp = (const void *)(uintptr_t)g.synclist;
		for (uint32_t i = 0; i < g.numsyncs; i++) {
			if (sp[i].type == KGSLPT_SYNCPOINT_FENCE) {
				if (sp[i].size != 4 || !live_range(e, sp[i].priv, 4))
					return -EFAULT;
				if (!host_fd_ok(e, sp[i].priv))
					return -EBADF;
			} else if (sp[i].type != KGSLPT_SYNCPOINT_TIMESTAMP || sp[i].size != 8 ||
				   !live_range(e, sp[i].priv, 8)) {
				return -EFAULT;
			}
		}
	}
	return 0;
}

static long host_default(struct env *e, uint32_t cmd, void *top)
{
	uint8_t *t = top;
	long bad = host_follow(e, cmd, top);

	if (bad) {
		e->bad_ptr_seen++;
		return bad;
	}

	if (cmd == KGSLPT_IOCTL_GETPROPERTY) {
		struct kgslpt_device_getproperty gp;
		struct blk *b;

		memcpy(&gp, t, sizeof(gp));
		/* the host must see a live bounce buffer, never the guest's pointer */
		b = find_live(e, (void *)(uintptr_t)gp.value);
		if (!b || gp.value == e->user_value || gp.value != (uint64_t)(uintptr_t)b->user ||
		    gp.sizebytes > b->n) {
			e->bad_ptr_seen++;
			return -EFAULT;
		}
		for (uint64_t i = 0; i < gp.sizebytes; i++)
			((uint8_t *)(uintptr_t)gp.value)[i] = (uint8_t)(i * 7 + 1);
	} else if (cmd == KGSLPT_IOCTL_DRAWCTXT_CREATE) {
		uint32_t id = 77;

		memcpy(t + 4, &id, 4);
	} else if (cmd == KGSLPT_IOCTL_GPUMEM_ALLOC_ID) {
		uint32_t id = 9;
		uint64_t mm = 4096;

		memcpy(t, &id, 4);
		memcpy(t + 16, &mm, 8);
	} else if (cmd == KGSLPT_IOCTL_GPUOBJ_ALLOC) {
		uint32_t id = 10;

		memcpy(t + __builtin_offsetof(struct kgslpt_gpuobj_alloc, id), &id, 4);
	} else if (cmd == KGSLPT_IOCTL_GPUOBJ_IMPORT) {
		uint32_t id = 11;

		memcpy(t + __builtin_offsetof(struct kgslpt_gpuobj_import, id), &id, 4);
	} else if (cmd == KGSLPT_IOCTL_GPU_COMMAND) {
		uint32_t ts = 4711;

		memcpy(t + __builtin_offsetof(struct kgslpt_gpu_command, timestamp), &ts, 4);
	} else if (cmd == KGSLPT_IOCTL_TIMESTAMP_EVENT) {
		struct kgslpt_timestamp_event ev;
		int fd = host_open_fd(e);

		memcpy(&ev, t, sizeof(ev));
		memcpy((void *)(uintptr_t)ev.priv, &fd, 4);
	}
	return 0;
}

static long host_fn_run(void *c, uint32_t cmd, void *top)
{
	struct env *e = c;
	int n = e->host_calls++;
	uint8_t was[64];
	long r;

	memcpy(was, e->hfd, sizeof(was));

	if (n < NCALL) {
		e->hc[n].cmd = cmd;
		e->hc[n].n = KP_IOC_SIZE(cmd) < sizeof(e->hc[n].top) ? KP_IOC_SIZE(cmd) : sizeof(e->hc[n].top);
		memcpy(e->hc[n].top, top, e->hc[n].n);
	}
	e->n_host++;
	if (e->inj_host && e->n_host == e->inj_host)
		r = -EIO;
	else
		r = (e->fn ? e->fn : host_default)(e, cmd, top);
	if (n < NCALL && (e->force_mask & (1u << n)))
		r = e->force[n];
	if (r < 0)
		memcpy(e->hfd, was, sizeof(was));	/* a call that failed made no fd */
	if (n == 0)
		e->force_first_ret = r;
	return r;
}

static uint64_t now_fn(void *c)
{
	struct env *e = c;

	return e->now += 137;
}

static void log_fn(void *c, const struct kp_log *r)
{
	struct env *e = c;

	if (e->nlog < 64)
		e->log[e->nlog] = *r;
	e->nlog++;
}

/*
 * fd hooks. Guest fd N is host fd 100+N, but for a few with a meaning of their own; a host fd the
 * host made (200..263) becomes guest fd 30.. The tokens are heap blocks, so that a token put twice
 * or never is ASan's to find, besides the counts here.
 */
enum { G_OVER = 60 /* "already waited for", nothing held */, G_OVER_TOK /* the same, with a token */,
       G_NEG /* a hook gone wrong: 0 and fd -7, with a token */, G_BAD /* and up: not an fd */ };
struct ttok { uint32_t magic; int host; };
#define TOK_IN	0x1a2b3c4du
#define TOK_OUT	0x5e6f7081u

static void *tok_new(struct env *e, uint32_t magic, int host)
{
	struct ttok *t = malloc(sizeof(*t));

	if (!t)
		abort();
	t->magic = magic;
	t->host = host;
	e->toks++;
	return t;
}

static int tok_end(struct env *e, void *tok, uint32_t magic)
{
	struct ttok *t = tok;
	int host = -1;

	if (!t || t->magic != magic)
		e->bad_fd++;
	else
		host = t->host;
	free(t);
	e->toks--;
	return host;
}

static int fd_in_fn(void *c, int g, int kind, int *h, void **tok)
{
	struct env *e = c;

	e->fd_in_calls++;
	e->fd_kind = kind;
	if (kind != KP_FD_DMABUF && kind != KP_FD_SYNC)
		e->bad_fd++;
	if (e->fd_in_err)
		return e->fd_in_err;
	if (e->inj_fdin && ++e->n_fdin == e->inj_fdin)
		return -EMFILE;
	if (g >= G_BAD)
		return -EBADF;
	if (g >= G_OVER) {
		*h = g == G_NEG ? -7 : -1;
		if (g != G_OVER)
			*tok = tok_new(e, TOK_IN, -1);
		return 0;
	}
	*h = 100 + g;
	*tok = tok_new(e, TOK_IN, 100 + g);
	e->held[g]++;
	return 0;
}

static void fd_put_fn(void *c, void *tok)
{
	struct env *e = c;
	int h = tok_end(e, tok, TOK_IN);

	e->fd_put_calls++;
	if (h >= 100)
		e->held[h - 100]--;
}

static int reserve_fn(void *c, int h, int kind, int *g, void **tok)
{
	struct env *e = c;

	e->res_calls++;
	e->fd_kind = kind;
	if (h < 200 || h > 263 || e->hfd[h - 200] != H_OPEN) {
		e->bad_fd++;
		return -EBADF;
	}
	if ((e->res_fail_at && e->res_calls == e->res_fail_at) || (e->inj_res && ++e->n_res == e->inj_res)) {
		e->res_closed++;
		e->hfd[h - 200] = H_CLOSED;
		return -ENOMEM;
	}
	e->hfd[h - 200] = H_RESERVED;
	*g = h - 170;
	*tok = tok_new(e, TOK_OUT, h);
	return 0;
}

static void commit_fn(void *c, void *tok)
{
	struct env *e = c;
	int h = tok_end(e, tok, TOK_OUT);

	e->commit_calls++;
	if (h >= 200)
		e->hfd[h - 200] = H_GUEST;
}

static void abort_fn(void *c, void *tok)
{
	struct env *e = c;
	int h = tok_end(e, tok, TOK_OUT);

	e->abort_calls++;
	if (h >= 200)
		e->hfd[h - 200] = H_CLOSED;
}

/* the same bookkeeping the kernel glue does: reserve counts, commit records the object, free gives it back */
static int quota_fn(void *c, int op, uint32_t id, uint64_t size)
{
	struct env *e = c;

	if ((op == KP_Q_CTX_RESERVE || op == KP_Q_MEM_RESERVE || op == KP_Q_PERF_RESERVE) &&
	    e->inj_q && ++e->n_q == e->inj_q)
		return -ENOMEM;
	switch (op) {
	case KP_Q_PERF_RESERVE:
		if (e->q_perf >= 2)
			return -EBUSY;
		e->q_perf++;
		e->q_res++;
		return 0;
	case KP_Q_LATER_CHECK:
		e->q_later_checks++;
		return e->q_later_full ? -EINVAL : 0;
	case KP_Q_LATER_FREE:
		e->q_later++;
		e->q_later_id = id;
		e->q_later_ev = size;
		return 0;
	case KP_Q_PERF_COMMIT:
		e->q_com++;
		return 0;
	case KP_Q_PERF_CANCEL:
		e->q_can++;
		e->q_perf--;
		return 0;
	case KP_Q_PERF_FREE:
		e->q_free++;
		e->q_perf -= e->q_perf > 0;
		return 0;
	case KP_Q_CTX_RESERVE:
		if (e->q_ctx >= e->q_cap_ctx)
			return -ENOMEM;
		e->q_ctx++;
		e->q_res++;
		return 0;
	case KP_Q_CTX_COMMIT:
		e->q_com++;
		return 0;
	case KP_Q_CTX_CANCEL:
		e->q_can++;
		/* fall through */
	case KP_Q_CTX_FREE:
		if (op == KP_Q_CTX_FREE)
			e->q_free++;
		if (e->q_ctx)
			e->q_ctx--;
		return 0;
	case KP_Q_MEM_RESERVE:
		if (e->q_nobj >= e->q_cap_obj || size > e->q_cap_bytes - e->q_bytes)
			return -ENOMEM;
		e->q_nobj++;
		e->q_bytes += size;
		e->q_res++;
		return 0;
	case KP_Q_MEM_COMMIT:
		e->q_com++;
		for (int i = 0; i < 64; i++)
			if (!e->q_obj[i].used) {
				e->q_obj[i].used = 1;
				e->q_obj[i].id = id;
				e->q_obj[i].size = size;
				break;
			}
		return 0;
	case KP_Q_MEM_CANCEL:
		e->q_can++;
		e->q_nobj--;
		e->q_bytes -= size;
		return 0;
	case KP_Q_MEM_FREE:
		e->q_free++;
		for (int i = 0; i < 64; i++)
			if (e->q_obj[i].used && e->q_obj[i].id == id) {
				e->q_nobj--;
				e->q_bytes -= e->q_obj[i].size;
				e->q_obj[i].used = 0;
				break;
			}
		return 0;
	}
	return -EINVAL;
}

static void ops_of(struct env *e, struct kp_ops *o)
{
	memset(o, 0, sizeof(*o));
	o->ctx = e;
	o->untag = e->do_untag ? untag_fn : NULL;
	o->copy_from = copy_from_fn;
	o->copy_to = copy_to_fn;
	o->alloc = alloc_fn;
	o->free = free_fn;
	o->quota = e->q_on ? quota_fn : NULL;
	o->host_ioctl = host_fn_run;
	o->now_ns = e->have_now ? now_fn : NULL;
	o->log = e->have_log ? log_fn : NULL;
	if (e->fd_hooks) {
		o->fd_in = fd_in_fn;
		o->fd_put = fd_put_fn;
		o->fd_out_reserve = reserve_fn;
		o->fd_out_commit = commit_fn;
		o->fd_out_abort = abort_fn;
	}
}

static struct env *env_new_sz(size_t memsz)
{
	struct env *e = calloc(1, sizeof(*e));

	if (!e)
		abort();
	e->memsz = memsz;
	e->mem = malloc(memsz);
	if (!e->mem)
		abort();
	e->base = (uint64_t)(uintptr_t)e->mem;
	e->st = &e->own;
	e->do_untag = 1;
	e->have_now = e->have_log = 1;
	memset(e->mem, 0xA5, memsz);
	return e;
}

static struct env *env_new(void)
{
	return env_new_sz(MEMSZ);
}

static void env_reset_x(struct env *e, int keep_stats)
{
	/* all blocks still live are a leak the case should have caught: free what is left */
	for (int i = 0; i < e->nblk; i++)
		if (e->blks[i].live)
			free(e->blks[i].raw);
	memset(e->mem, 0xA5, e->memsz);
	if (!keep_stats) {
		memset(&e->own, 0, sizeof(e->own));
		e->st = &e->own;
	}
	e->nblk = e->nlive = e->bad_free = e->bad_canary = e->overflow = 0;
	e->inj_from = e->inj_to = e->inj_alloc = e->inj_host = 0;
	e->n_from = e->n_to = e->n_alloc = e->n_host = 0;
	e->copy_from_calls = e->copy_to_calls = 0;
	e->host_calls = 0;
	memset(e->hc, 0, sizeof(e->hc));
	e->force_mask = 0;
	e->force_first_ret = 0;
	e->fn = NULL;
	e->user_value = 0;
	e->bad_ptr_seen = 0;
	e->fd_in_calls = e->fd_put_calls = e->res_calls = e->commit_calls = e->abort_calls = 0;
	e->fd_in_err = e->res_fail_at = e->res_closed = e->toks = 0;
	e->fd_hooks = 0;
	memset(e->held, 0, sizeof(e->held));
	memset(e->hfd, 0, sizeof(e->hfd));
	e->fd_kind = e->bad_fd = 0;
	e->inj_fdin = e->inj_res = e->inj_q = e->n_fdin = e->n_res = e->n_q = 0;
	e->have_now = e->have_log = 1;
	e->do_untag = 1;
	e->now = 0;
	e->nlog = 0;
	e->q_on = 0;
	e->q_res = e->q_com = e->q_can = e->q_free = e->q_ctx = e->q_nobj = e->q_perf = 0;
	e->q_bytes = 0;
	e->q_cap_ctx = e->q_cap_obj = 1000;
	e->q_cap_bytes = 1ull << 40;
	memset(e->q_obj, 0, sizeof(e->q_obj));
	e->q_later = e->q_later_checks = e->q_later_full = 0;
	e->q_later_id = 0;
	e->q_later_ev = e->later_seen = 0;
}

static void env_reset(struct env *e)
{
	env_reset_x(e, 0);
}

static void env_free(struct env *e)
{
	env_reset(e);
	free(e->mem);
	free(e);
}

static long call_tab(struct env *e, const struct kp_table *tab, uint32_t cmd, uint64_t uarg)
{
	struct kp_ops o;

	ops_of(e, &o);
	return kp_forward(&o, tab, e->st, cmd, uarg);
}

static const struct kp_table *g_tab = &kp_g2_table;

static long call(struct env *e, uint32_t cmd, uint64_t uarg)
{
	return call_tab(e, g_tab, cmd, uarg);
}

/* nothing leaked, nothing freed twice, no canary overwritten, no token left */
static void clean(struct env *e)
{
	CHECK(e->nlive == 0);
	CHECK(e->bad_free == 0);
	CHECK(e->bad_canary == 0);
	CHECK(e->overflow == 0);
	CHECK(e->toks == 0);
	CHECK(e->bad_fd == 0);
	for (int i = 0; i < 64; i++)
		CHECK(e->hfd[i] == H_CLOSED || e->hfd[i] == H_GUEST);	/* no host fd that nobody has */
	for (int i = 0; i < 128; i++)
		CHECK(e->held[i] == 0);
	CHECK(e->q_res == e->q_com + e->q_can);		/* a quota reservation is never left hanging */
}

static void put_gp(struct env *e, uint32_t type, uint64_t value, uint64_t size)
{
	struct kgslpt_device_getproperty gp;

	memset(&gp, 0, sizeof(gp));
	gp.type = type;
	gp.value = value;
	gp.sizebytes = size;
	memcpy(e->mem, &gp, sizeof(gp));
	e->user_value = value;
}

static struct kgslpt_device_getproperty get_gp(struct env *e)
{
	struct kgslpt_device_getproperty gp;

	memcpy(&gp, e->mem, sizeof(gp));
	return gp;
}

static uint64_t ubuf_of(struct env *e)
{
	return e->base + BUF;
}

static void put_ctx(struct env *e, uint32_t flags)
{
	struct kgslpt_drawctxt_create c = { .flags = flags };

	memset(e->mem, 0, 64);
	memcpy(e->mem, &c, sizeof(c));
}

#define CTX_GL	((KGSLPT_CTX_TYPE_GL << KGSLPT_CTX_TYPE_SHIFT) | 0x2u)	/* GL, NO_GMEM_ALLOC: what G0A / G2 use */

static void put_alloc(struct env *e, uint32_t flags, uint64_t size)
{
	struct kgslpt_gpumem_alloc_id a = { .flags = flags, .size = size };

	memset(e->mem, 0, 64);
	memcpy(e->mem, &a, sizeof(a));
}

#define MEM_CPU_WB	0x1c000000u	/* USE_CPU_MAP | write-back: the selftest's allocation */

#define LISTS	1024		/* the lists of a submission: commands, objects, sync points, what those point to */
#define L_CMDS	(LISTS)
#define L_OBJS	(LISTS + 1024)
#define L_SYNCS	(LISTS + 2048)
#define L_PAY	(LISTS + 3072)
#define G_DMABUF 5
#define G_SYNC	6

static void put_cmds(struct env *e, uint32_t off, uint32_t n, uint32_t flags)
{
	for (uint32_t i = 0; i < n; i++) {
		struct kgslpt_command_object o = { .offset = i, .gpuaddr = 0x4000000000ull + i * 4096ull, .size = 256,
						   .flags = flags, .id = i + 1 };

		memcpy(e->mem + off + i * sizeof(o), &o, sizeof(o));
	}
}

static void put_sync(struct env *e, uint32_t i, uint32_t type, uint32_t a, uint32_t b)
{
	struct kgslpt_command_syncpoint sp = { .priv = e->base + L_PAY + 8 * i, .type = type,
					       .size = type == KGSLPT_SYNCPOINT_FENCE ? 4 : 8 };

	memcpy(e->mem + L_SYNCS + i * sizeof(sp), &sp, sizeof(sp));
	memcpy(e->mem + L_PAY + 8 * i, &a, 4);
	memcpy(e->mem + L_PAY + 8 * i + 4, &b, 4);
}

static struct kgslpt_gpu_command gc_of(struct env *e, uint32_t ncmds, uint32_t nobjs, uint32_t nsyncs)
{
	/* as Turnip leaves them: no objects = no pointer and no size, no sync points = both still there */
	struct kgslpt_gpu_command g = {
		.flags = KGSLPT_CMDBATCH_SUBMIT_IB_LIST, .cmdlist = e->base + L_CMDS, .cmdsize = 32, .numcmds = ncmds,
		.objlist = nobjs ? e->base + L_OBJS : 0, .objsize = nobjs ? 32 : 0, .numobjs = nobjs,
		.synclist = e->base + L_SYNCS, .syncsize = 24, .numsyncs = nsyncs, .context_id = 77,
	};

	return g;
}

#define PUT(e, v) memcpy((e)->mem, &(v), sizeof(v))
#define GET(e, v) memcpy(&(v), (e)->mem, sizeof(v))

/* a valid struct for each rule of the table (what a well-behaved guest sends); the fd rules need fd_hooks */
static void put_sane(struct env *e, const struct kp_rule *r)
{
	memset(e->mem, 0xA5, e->memsz);
	switch (r->cmd) {
	case KGSLPT_IOCTL_GETPROPERTY:
		put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf_of(e), 40);
		break;
	case KGSLPT_IOCTL_DRAWCTXT_CREATE:
		put_ctx(e, CTX_GL);
		break;
	case KGSLPT_IOCTL_GPUMEM_ALLOC_ID:
		put_alloc(e, MEM_CPU_WB, 4096);
		break;
	case KGSLPT_IOCTL_GPUOBJ_ALLOC: {
		struct kgslpt_gpuobj_alloc a = { .size = 8192, .flags = MEM_CPU_WB, .metadata_len = 5, .metadata = ubuf_of(e) };

		PUT(e, a);
		break;
	}
	case KGSLPT_IOCTL_GPUOBJ_IMPORT: {
		struct kgslpt_gpuobj_import i = { .priv = ubuf_of(e), .priv_len = 4, .type = KGSLPT_USER_MEM_TYPE_DMABUF };
		int fd = G_DMABUF;

		PUT(e, i);
		memcpy(e->mem + BUF, &fd, 4);
		break;
	}
	case KGSLPT_IOCTL_GPUOBJ_SYNC: {
		struct kgslpt_gpuobj_sync g = { .objs = ubuf_of(e), .obj_len = 24, .count = 3 };
		struct kgslpt_gpuobj_sync_obj o = { .length = 4096, .id = 9, .op = 1 };

		PUT(e, g);
		for (int i = 0; i < 3; i++)
			memcpy(e->mem + BUF + 24 * i, &o, 24);
		break;
	}
	case KGSLPT_IOCTL_GPUMEM_SYNC_CACHE: {
		struct kgslpt_gpumem_sync_cache g = { .id = 9, .op = 0x80000003u, .length = 64 };

		PUT(e, g);
		break;
	}
	case KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK: {
		struct kgslpt_gpumem_sync_cache_bulk g = { .id_list = ubuf_of(e), .count = 7, .op = 2 };

		PUT(e, g);
		break;
	}
	case KGSLPT_IOCTL_GPU_COMMAND: {
		struct kgslpt_gpu_command g = gc_of(e, 3, 1, 3);

		g.flags |= KGSLPT_CMDBATCH_PROFILING;
		PUT(e, g);
		put_cmds(e, L_CMDS, 3, KGSLPT_CMDLIST_IB);
		put_cmds(e, L_OBJS, 1, KGSLPT_OBJLIST_MEMOBJ | KGSLPT_OBJLIST_PROFILE);
		put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, G_SYNC, 0);
		put_sync(e, 1, KGSLPT_SYNCPOINT_TIMESTAMP, 77, 4000);
		put_sync(e, 2, KGSLPT_SYNCPOINT_FENCE, G_SYNC + 1, 0);
		break;
	}
	case KGSLPT_IOCTL_TIMESTAMP_EVENT: {
		struct kgslpt_timestamp_event t = { .type = KGSLPT_TIMESTAMP_EVENT_FENCE, .timestamp = 4711, .context_id = 77,
						    .priv = ubuf_of(e), .len = 4 };

		PUT(e, t);
		break;
	}
	case KGSLPT_IOCTL_READTIMESTAMP_CTXTID: {
		struct kgslpt_readtimestamp_ctxtid t = { .context_id = 77, .type = KGSLPT_TIMESTAMP_RETIRED };

		PUT(e, t);
		break;
	}
	case KGSLPT_IOCTL_PERFCOUNTER_GET:
	case KGSLPT_IOCTL_PERFCOUNTER_PUT:
		memset(e->mem, 0, 128);
		e->mem[0] = KGSLPT_PERFCOUNTER_ALWAYSON;
		break;
	default:
		memset(e->mem, 0, 128);
	}
}

static int untouched(struct env *e, size_t off, size_t n)
{
	for (size_t i = 0; i < n; i++)
		if (e->mem[off + i] != 0xA5)
			return 0;
	return 1;
}

static int pattern_ok(struct env *e, size_t n)
{
	for (size_t i = 0; i < n; i++)
		if (e->mem[BUF + i] != (uint8_t)(i * 7 + 1))
			return 0;
	return untouched(e, BUF + n, BUFSZ + GUARD - n) && untouched(e, BUF - GUARD, GUARD);
}

static uint64_t ubuf(struct env *e)
{
	return e->base + BUF;
}

static int log_has(struct env *e, uint32_t kind, uint32_t cmd)
{
	for (int i = 0; i < e->nlog && i < 64; i++)
		if (e->log[i].kind == kind && e->log[i].cmd == cmd)
			return 1;
	return 0;
}

/* ------------------------------------------------------------ the cases */

#define MKCMD(dir, size, nr) (((uint32_t)(dir) << 30) | ((uint32_t)(size) << 16) | (0x09u << 8) | (nr))

static void c_unknown_type(void)
{
	struct env *e = env_new();

	CHECK(call(e, 0xc0086201u, e->base) == -ENOTTY);	/* type 'b' */
	CHECK(call(e, MKCMD(3, 8, 0x13) ^ (0x01u << 8), e->base) == -ENOTTY);	/* type 0x08 */
	CHECK(e->host_calls == 0);
	CHECK(e->st->unknown == 2 && e->st->mismatch == 0 && e->st->calls == 2);
	CHECK(log_has(e, KP_L_UNKNOWN, 0xc0086201u));
	CHECK(untouched(e, 0, MEMSZ));
	clean(e);
	env_free(e);
}

static void c_unknown_cmd(void)
{
	struct env *e = env_new();

	static const uint32_t none[] = {	/* what Turnip tries only with sparse memory or a tracer, and what it never does */
		0xc0200956u, 0xc0300957u, 0xc018093bu,	/* GPUMEM_BIND_RANGES, GPU_AUX_COMMAND, PERFCOUNTER_READ */
		0xc020093au, 0xc0100958u,	/* PERFCOUNTER_QUERY, TIMELINE_CREATE; SETPROPERTY: kgslpt_qcom_cases.h */
		0xc0300915u,				/* MAP_USER_MEM; SYNCSOURCE_CREATE: kgslpt_qcom_cases.h */
	};
	const unsigned n = sizeof(none) / sizeof(none[0]);

	for (unsigned i = 0; i < n; i++) {
		CHECK(call(e, none[i], e->base) == -ENOTTY);
		CHECK(log_has(e, KP_L_UNKNOWN, none[i]));
	}
	CHECK(e->host_calls == 0);
	CHECK(e->st->unknown == n && e->st->mismatch == 0);
	CHECK(untouched(e, 0, MEMSZ));
	clean(e);
	CHECK(e->copy_from_calls == 0 && e->copy_to_calls == 0);
	env_free(e);
}

static void c_mismatch_dir_size(void)
{
	struct env *e = env_new();
	unsigned expect = 0;

	e->fd_hooks = 1;
	for (uint32_t i = 0; i < kp_g2_table.n; i++) {
		const struct kp_rule *r = &kp_g2_table.r[i];
		uint32_t sizes[5] = { 0, 1, (uint32_t)r->size - 1u, (uint32_t)r->size + 1u, 4096 };

		for (uint32_t d = 0; d < 4; d++) {
			for (int s = 0; s < 5; s++) {
				uint32_t cmd = MKCMD(d, sizes[s], KP_IOC_NR(r->cmd));

				if (cmd == r->cmd)
					continue;
				CHECK(call(e, cmd, e->base) == -ENOTTY);
				expect++;
			}
		}
		/* and the canonical one goes through, with a sane struct for that rule */
		put_sane(e, r);
		CHECK(call(e, r->cmd, e->base) == 0);
	}
	CHECK(e->st->mismatch == expect);
	CHECK(e->st->unknown == 0);
	CHECK(e->host_calls == (int)kp_g2_table.n);
	CHECK(e->st->ok == kp_g2_table.n);
	CHECK(e->bad_ptr_seen == 0);
	clean(e);
	env_free(e);
}

static void c_iocin_cleared(void)
{
	struct env *e = env_new();
	uint32_t cmd = KGSLPT_IOCTL_GETPROPERTY & ~(1u << 30);

	CHECK(cmd == 0x80180902u);
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), 64);
	{
		uint8_t before[MEMSZ];

		memcpy(before, e->mem, MEMSZ);
		CHECK(call(e, cmd, e->base) == -ENOTTY);
		CHECK(memcmp(before, e->mem, MEMSZ) == 0);	/* byte for byte */
	}
	CHECK(e->host_calls == 0 && e->st->mismatch == 1);
	CHECK(log_has(e, KP_L_MISMATCH, cmd));
	clean(e);
	env_free(e);
}

static void c_e2big(void)
{
	struct env *e = env_new();
	static const uint32_t big[] = { 4097, 5000, 16383 };

	for (int i = 0; i < 3; i++) {
		CHECK(call(e, MKCMD(3, big[i], 0x02), e->base) == -E2BIG);
		CHECK(call(e, MKCMD(3, big[i], 0x7f), e->base) == -E2BIG);	/* before the lookup */
	}
	CHECK(e->st->e2big == 6 && e->st->unknown == 0 && e->st->mismatch == 0);
	CHECK(e->host_calls == 0);
	/* type first: a non-kgsl cmd of a huge size is ENOTTY */
	CHECK(call(e, (3u << 30) | (5000u << 16) | ('b' << 8) | 1, e->base) == -ENOTTY);
	/* 4096 is looked up: it is a mismatch, not E2BIG */
	CHECK(call(e, MKCMD(3, 4096, 0x02), e->base) == -ENOTTY);
	CHECK(e->st->e2big == 6 && e->st->mismatch == 1);
	CHECK(log_has(e, KP_L_E2BIG, MKCMD(3, 5000, 0x02)));
	clean(e);
	env_free(e);
}

static void c_getprop_ok(void)
{
	struct env *e = env_new();
	struct kgslpt_device_getproperty gp;

	/* a tagged pointer as the guest's value: it must come back as it went in */
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e) | TAG, 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 0);
	gp = get_gp(e);
	CHECK(gp.value == (ubuf(e) | TAG));
	CHECK(gp.type == KGSLPT_PROP_DEVICE_INFO && gp.sizebytes == 40);
	CHECK(pattern_ok(e, 40));			/* exactly sizebytes written, guards intact */
	CHECK(e->host_calls == 1 && e->hc[0].cmd == KGSLPT_IOCTL_GETPROPERTY);
	CHECK(e->bad_ptr_seen == 0);
	CHECK(e->st->ok == 1 && e->st->host_err == 0 && e->st->bounce_max == 40);
	CHECK(e->st->cmd[0].n == 1 && e->st->cmd[0].err == 0);
	CHECK(kp_hist_pct(e->st->cmd[0].host, 50) != 0 && kp_hist_pct(e->st->cmd[0].ovh, 50) != 0);
	clean(e);
	env_free(e);
}

static void c_getprop_len_edges(void)
{
	struct env *e = env_new();
	/* DEVICE_INFO: 1..64 bytes (its struct is 40); everything else is the bounce's size cap, refused before the host */
	static const uint64_t ok[] = { 1, 64 };
	static const uint64_t bad[] = { 0, 65, 4096, 4097, 1ull << 32, (1ull << 32) + 24, ~0ull, 0x8000000000000000ull };

	for (int i = 0; i < 2; i++) {
		env_reset(e);
		put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), ok[i]);
		CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 0);
		CHECK(pattern_ok(e, ok[i]));
		CHECK(e->host_calls == 1 && e->st->bounce_max == ok[i]);
		clean(e);
	}
	env_reset(e);
	for (int i = 0; i < 8; i++) {
		put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), bad[i]);
		CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EINVAL);
	}
	CHECK(e->host_calls == 0 && e->st->einval == 8);
	CHECK(untouched(e, BUF - GUARD, BUFSZ + 2 * GUARD));
	clean(e);
	env_free(e);
}

static void c_getprop_type_gate(void)
{
	struct env *e = env_new();
	/* the allowlist, as rules.c has it: type and the largest sizebytes tried */
	static const struct { uint32_t type, sz; } allowed[] = {
		{ 0x01, 40 }, { 0x06, 4 }, { 0x08, 16 }, { 0x09, 4 }, { 0x13, 8 }, { 0x17, 4 }, { 0x18, 4 }, { 0x1A, 4 },
		{ 0x1B, 4 }, { 0x20, 8 }, { 0x23, 4 }, { 0x24, 4 }, { 0x25, 4 }, { 0x26, 4 }, { 0x29, 36 }, { 0x2A, 4 },
		{ 0x2B, 4 }, { 0x2C, 8 }, { 0x2D, 4 }, { 0x2E, 4 }, { 0x2F, 8 }, { 0x30, 4 }, { 0x31, 8 }, { 0x32, 8 },
	};
	static const uint32_t refused[] = {
		0x27, 0x28,			/* QUERY_CAPABILITIES / CONTEXT_PROPERTY: hold a pointer of their own */
		0x00, 0x02, 0x03, 0x04, 0x05, 0x07, 0x0A, 0x0E, 0x12, 0x14, 0x15, 0x16, 0x19, 0x1C, 0x21, 0x22,
		0x33, 0x34, 0x100, 0x7777, 0x80000001u, 0xffffffffu,
	};
	unsigned nref = sizeof(refused) / sizeof(refused[0]);

	for (unsigned i = 0; i < sizeof(allowed) / sizeof(allowed[0]); i++) {
		env_reset(e);
		put_gp(e, allowed[i].type, ubuf(e), allowed[i].sz);
		CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 0);
		CHECK(e->host_calls == 1 && pattern_ok(e, allowed[i].sz));
		clean(e);
	}
	env_reset(e);
	for (unsigned i = 0; i < nref; i++) {
		put_gp(e, refused[i], ubuf(e), 8);
		CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -ENOTTY);
	}
	CHECK(e->host_calls == 0 && e->st->unknown == 0 && e->st->mismatch == 0 && e->st->einval == 0);
	CHECK(e->st->refused == nref);
	CHECK(log_has(e, KP_L_REFUSED, KGSLPT_IOCTL_GETPROPERTY));
	CHECK(untouched(e, BUF - GUARD, BUFSZ + 2 * GUARD));
	clean(e);

	/* GPU_VA64_SIZE is exactly 8 bytes */
	env_reset(e);
	put_gp(e, KGSLPT_PROP_GPU_VA64_SIZE, ubuf(e), 4);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EINVAL);
	put_gp(e, KGSLPT_PROP_GPU_VA64_SIZE, ubuf(e), 16);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EINVAL);
	CHECK(e->host_calls == 0 && e->st->einval == 2 && e->st->refused == 0);
	clean(e);
	env_free(e);
}

/* some types read their input from the buffer (the reset-status query reads a context id): the host must get the guest's bytes */
static uint8_t g_seen[64];
static long host_record_in(struct env *e, uint32_t cmd, void *top)
{
	struct kgslpt_device_getproperty gp;

	(void)e;
	(void)cmd;
	memcpy(&gp, top, sizeof(gp));
	memcpy(g_seen, (void *)(uintptr_t)gp.value, gp.sizebytes < sizeof(g_seen) ? gp.sizebytes : sizeof(g_seen));
	/* an echo, as a host that answers from its input would */
	for (uint64_t i = 0; i < gp.sizebytes; i++)
		((uint8_t *)(uintptr_t)gp.value)[i] ^= 0xff;
	return 0;
}

static void c_getprop_in_out(void)
{
	struct env *e = env_new();

	for (int i = 0; i < 32; i++)
		e->mem[BUF + i] = (uint8_t)(0x30 + i);
	put_gp(e, 0x09, ubuf(e), 4);
	e->fn = host_record_in;
	memset(g_seen, 0, sizeof(g_seen));
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 0);
	CHECK(g_seen[0] == 0x30 && g_seen[1] == 0x31 && g_seen[2] == 0x32 && g_seen[3] == 0x33);	/* the host saw the guest's bytes */
	CHECK(e->mem[BUF] == (uint8_t)~0x30 && e->mem[BUF + 3] == (uint8_t)~0x33);			/* and its answer is copied back */
	CHECK(e->mem[BUF + 4] == 0x34);			/* the tail of the guest's buffer is not zeroed */
	CHECK(e->copy_from_calls == 2 && e->copy_to_calls == 2);	/* struct + buffer, both ways */
	clean(e);
	env_free(e);
}

static void c_getprop_null_ptr(void)
{
	struct env *e = env_new();

	put_gp(e, KGSLPT_PROP_DEVICE_INFO, 0, 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EFAULT);
	CHECK(e->host_calls == 0 && e->st->efault_pre == 1 && e->st->efault_post == 0);
	CHECK(log_has(e, KP_L_EFAULT_PRE, KGSLPT_IOCTL_GETPROPERTY));
	clean(e);
	env_free(e);
}

static void c_getprop_bad_ptr(void)
{
	struct env *e = env_new();
	static const uint64_t bad[] = { 0x10, 0, 0 };

	/* the buffer goes both ways, so it is read first: a bad pointer stops the call before the host */
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, bad[0], 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EFAULT);
	CHECK(e->host_calls == 0);
	CHECK(e->st->efault_pre == 1 && e->st->efault_post == 0 && e->st->rollback == 0 && e->st->rollback_fail == 0);
	CHECK(e->st->cmd[0].n == 0);
	CHECK(log_has(e, KP_L_EFAULT_PRE, KGSLPT_IOCTL_GETPROPERTY));
	clean(e);
	/* just above the fake memory */
	env_reset(e);
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, e->base + MEMSZ - 8, 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EFAULT);
	CHECK(e->host_calls == 0 && e->st->efault_pre == 1 && e->st->efault_post == 0);
	clean(e);
	/* the copy-out of the buffer fails after the host call went through: once, not retried */
	env_reset(e);
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), 40);
	e->inj_to = 1;
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EFAULT);
	CHECK(e->host_calls == 1);			/* the host was called once, and not again */
	CHECK(e->st->efault_post == 1 && e->st->rollback == 0 && e->st->rollback_fail == 0);
	CHECK(e->st->cmd[0].n == 1 && e->st->cmd[0].err == 1);
	CHECK(log_has(e, KP_L_EFAULT_POST, KGSLPT_IOCTL_GETPROPERTY));
	clean(e);
	env_free(e);
}

static void c_top_copyin_fault(void)
{
	struct env *e = env_new();

	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, 0x20) == -EFAULT);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base - 4) == -EFAULT);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base + MEMSZ - 8) == -EFAULT);
	CHECK(e->host_calls == 0 && e->st->efault_pre == 3);
	clean(e);
	env_free(e);
}

static void rollback_case(uint32_t cmd, uint32_t rb_cmd, uint32_t id)
{
	struct env *e = env_new();
	const struct kp_rule *rule = NULL;

	for (uint32_t i = 0; i < kp_g2_table.n; i++)
		if (kp_g2_table.r[i].cmd == cmd)
			rule = &kp_g2_table.r[i];
	CHECK(rule);
	e->fd_hooks = 1;
	put_sane(e, rule);
	e->inj_to = 1;				/* the struct copy-out */
	CHECK(call(e, cmd, e->base) == -EFAULT);
	CHECK(e->host_calls == 2);
	CHECK(e->hc[0].cmd == cmd && e->hc[1].cmd == rb_cmd);
	CHECK(memcmp(e->hc[1].top, &id, 4) == 0);	/* the id the host wrote */
	CHECK(e->st->rollback == 1 && e->st->rollback_fail == 0 && e->st->efault_post == 1);
	CHECK(log_has(e, KP_L_ROLLBACK, cmd) && log_has(e, KP_L_EFAULT_POST, cmd));
	clean(e);

	/* the rollback itself fails with -EIO */
	env_reset(e);
	e->fd_hooks = 1;
	put_sane(e, rule);
	e->inj_to = 1;
	e->force_mask = 1u << 1;
	e->force[1] = -EIO;
	CHECK(call(e, cmd, e->base) == -EFAULT);
	CHECK(e->host_calls == 2 && e->st->rollback == 0 && e->st->rollback_fail == 1);
	CHECK(log_has(e, KP_L_LEAK, cmd));
	clean(e);

	/* it needs no memory of its own: with every further allocation failing it is done all the same */
	env_reset(e);
	e->fd_hooks = 1;
	put_sane(e, rule);
	e->inj_to = 1;
	e->inj_alloc = 2 + rule->nfield;
	CHECK(call(e, cmd, e->base) == -EFAULT);
	CHECK(e->host_calls == 2 && e->st->rollback == 1 && e->st->rollback_fail == 0);
	CHECK(e->n_alloc == 1 + rule->nfield);
	clean(e);
	env_free(e);
}

static void c_top_copyout_fault_rollback(void)
{
	rollback_case(KGSLPT_IOCTL_DRAWCTXT_CREATE, KGSLPT_IOCTL_DRAWCTXT_DESTROY, 77);
	rollback_case(KGSLPT_IOCTL_GPUMEM_ALLOC_ID, KGSLPT_IOCTL_GPUMEM_FREE_ID, 9);
	rollback_case(KGSLPT_IOCTL_GPUOBJ_ALLOC, KGSLPT_IOCTL_GPUMEM_FREE_ID, 10);
	rollback_case(KGSLPT_IOCTL_GPUOBJ_IMPORT, KGSLPT_IOCTL_GPUMEM_FREE_ID, 11);
	rollback_case(KGSLPT_IOCTL_PERFCOUNTER_GET, KGSLPT_IOCTL_PERFCOUNTER_PUT, KGSLPT_PERFCOUNTER_ALWAYSON);
}

static void c_host_error_passthrough(void)
{
	static const long errs[] = { -EBUSY, -EINTR, -ENOMEM, -EINVAL };
	struct env *e = env_new();

	for (int i = 0; i < 4; i++) {
		struct kgslpt_device_getproperty gp;
		uint8_t before[MEMSZ];

		env_reset(e);
		put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), 40);
		memcpy(before, e->mem, MEMSZ);
		e->force_mask = 1;
		e->force[0] = errs[i];
		CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == errs[i]);
		CHECK(memcmp(before, e->mem, MEMSZ) == 0);	/* the host wrote into the bounce only */
		gp = get_gp(e);
		CHECK(gp.value == ubuf(e));
		CHECK(e->host_calls == 1 && e->st->host_err == 1 && e->st->rollback == 0);
		CHECK(e->st->cmd[0].n == 1 && e->st->cmd[0].err == 1 && e->st->cmd[0].refused == 0);
		clean(e);

		env_reset(e);
		put_ctx(e, CTX_GL);
		memcpy(before, e->mem, 8);
		e->force_mask = 1;
		e->force[0] = errs[i];
		CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == errs[i]);
		CHECK(memcmp(before, e->mem, 8) == 0);		/* not copied back, id 77 not visible */
		CHECK(e->host_calls == 1 && e->st->rollback == 0);
		clean(e);
	}
	env_free(e);
}

static void c_host_positive_ret(void)
{
	struct env *e = env_new();

	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), 40);
	e->force_mask = 1;
	e->force[0] = 5;
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 5);
	CHECK(pattern_ok(e, 40) && e->st->ok == 1);
	clean(e);
	env_free(e);
}

/* custom rules, for the directions and fd kinds the G2 table does not use */
static const struct kp_rule *custom(struct kp_rule *r, uint32_t cmd, const char *name)
{
	memset(r, 0, sizeof(*r));
	r->cmd = cmd;
	r->size = KP_IOC_SIZE(cmd);
	r->name = name;
	return r;
}

static long host_scribble(struct env *e, uint32_t cmd, void *top)
{
	(void)e;
	memset(top, 0xEE, KP_IOC_SIZE(cmd));
	return 0;
}

static void c_dir_semantics(void)
{
	struct env *e = env_new();
	struct kp_rule rr;
	struct kp_table tab = { .r = &rr, .n = 1 };
	uint8_t before[16];

	/* W only (like DRAWCTXT_DESTROY): the host may scribble, the guest's struct is not touched */
	memset(e->mem, 0x11, 16);
	memcpy(before, e->mem, 16);
	e->fn = host_scribble;
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_DESTROY, e->base) == 0);
	CHECK(memcmp(before, e->mem, 16) == 0);
	CHECK(e->copy_to_calls == 0 && e->copy_from_calls == 1);
	clean(e);

	/* RW: copied back */
	env_reset(e);
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	CHECK(e->mem[4] == 77);
	CHECK(e->copy_from_calls == 1 && e->copy_to_calls == 1);
	clean(e);

	/* R only: nothing is read from the guest, the host sees zeros, the answer is copied out */
	env_reset(e);
	custom(&rr, MKCMD(2, 16, 0x70), "R_ONLY");
	CHECK(kp_selfcheck(&tab, NULL) == 0);
	e->fn = host_scribble;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == 0);
	CHECK(e->copy_from_calls == 0);
	for (int i = 0; i < 16; i++)
		CHECK(e->hc[0].top[i] == 0);
	CHECK(memchr(e->mem, 0xEE, 16) == e->mem && e->mem[15] == 0xEE && e->mem[16] == 0xA5);
	clean(e);
	env_free(e);
}

static void c_tagged_pointers(void)
{
	struct env *e = env_new();
	struct kgslpt_device_getproperty gp;

	/* uarg and value both tagged, untag clears the tag */
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e) | TAG, 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base | TAG) == 0);
	gp = get_gp(e);
	CHECK(gp.value == (ubuf(e) | TAG));		/* what the guest sees is what it gave */
	CHECK(pattern_ok(e, 40) && e->host_calls == 1);
	clean(e);

	/* untag == NULL is the identity: a tagged pointer is simply a bad address */
	env_reset(e);
	e->do_untag = 0;
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e) | TAG, 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base | TAG) == -EFAULT);
	CHECK(e->host_calls == 0 && e->st->efault_pre == 1);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == -EFAULT);	/* only the value is tagged: read first, host not called */
	CHECK(e->host_calls == 0 && e->st->efault_pre == 2 && e->st->efault_post == 0);
	clean(e);
	env_free(e);
}

/* one clean, valid call per rule, for the failure-injection sweep */
static void prepare(struct env *e, const struct kp_rule *r)
{
	put_sane(e, r);
}

static void c_fail_injection_exhaustive(void)
{
	struct env *e = env_new();

	for (uint32_t i = 0; i < kp_g2_table.n; i++) {
		const struct kp_rule *r = &kp_g2_table.r[i];

		for (int kind = 0; kind < 7; kind++) {
			for (long n = 1; n <= 9; n++) {
				long ret;
				int maxhost = 1 + (r->rb_has ? 1 : 0);

				env_reset(e);
				e->fd_hooks = e->q_on = 1;
				prepare(e, r);
				switch (kind) {
				case 0: e->inj_alloc = n; break;
				case 1: e->inj_from = n; break;
				case 2: e->inj_to = n; break;
				case 3: e->inj_fdin = n; break;
				case 4: e->inj_res = n; break;
				case 5: e->inj_q = n; break;
				default: e->inj_host = n; break;
				}
				ret = call(e, r->cmd, e->base);
				CHECK(ret == 0 || ret == -ENOMEM || ret == -EFAULT || ret == -EIO || ret == -EMFILE);
				CHECK(e->bad_ptr_seen == 0);
				CHECK(e->q_nobj == (long)(e->q_com && KP_IOC_NR(r->cmd) >= 0x34 && KP_IOC_NR(r->cmd) != 0x38));
				if (kind == 5 && n == 1 && r->acct && e->n_q)
					CHECK(ret == -ENOMEM && e->host_calls == 0);
				CHECK(e->host_calls <= maxhost);
				if (e->host_calls == 2)
					CHECK(e->hc[1].cmd == r->rb_cmd);
				CHECK(e->st->rollback + e->st->rollback_fail <= 1);
				if (e->st->rollback)
					CHECK(ret == -EFAULT);
				clean(e);
			}
		}
		env_reset(e);
		e->fd_hooks = 1;
		prepare(e, r);
		CHECK(call(e, r->cmd, e->base) == 0);
		clean(e);
	}
	env_free(e);
}

static void c_bounce_limit(void)
{
	struct env *e = env_new();
	struct kp_rule rr;
	struct kp_table tab = { .r = &rr, .n = 1 };
	uint64_t t[4];

	custom(&rr, MKCMD(3, 32, 0x71), "TWO_BUFS");
	rr.nfield = 2;
	rr.f[0] = (struct kp_field){ .off = 0, .len_off = 8, .kind = KP_K_PTR_BYTES, .dir = KP_F_IN | KP_F_OUT, .len_w = 8, .max = 4096 };
	rr.f[1] = (struct kp_field){ .off = 16, .len_off = 24, .kind = KP_K_PTR_BYTES, .dir = KP_F_OUT, .len_w = 8, .max = 4096 };
	CHECK(kp_selfcheck(&tab, NULL) == 0);

	/* exactly 4096 in one field is fine */
	t[0] = e->base + 512; t[1] = 4096; t[2] = e->base + 512; t[3] = 0;
	t[3] = 0;
	memcpy(e->mem, t, 32);
	rr.nfield = 1;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == 0);
	CHECK(e->st->bounce_max == 4096);
	clean(e);

	/* two of them: the limits are per field, the total is counted */
	env_reset(e);
	rr.nfield = 2;
	t[0] = e->base + 512; t[1] = 4096; t[2] = e->base + 512; t[3] = 2048;
	memcpy(e->mem, t, 32);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == 0);
	CHECK(e->host_calls == 1 && e->st->bounce_max == 6144);
	clean(e);
	env_reset(e);
	t[3] = 4097;
	memcpy(e->mem, t, 32);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EINVAL);
	CHECK(e->host_calls == 0 && e->st->einval == 1);
	clean(e);

	/* a table the self check would refuse: the engine still counts the total itself */
	{
		struct env *b = env_new_sz(256 * 1024);
		uint64_t w[4] = { b->base + 64, 100 * 1024 / 8, b->base + 64, 28 * 1024 / 8 + 1 };

		for (int i = 0; i < 2; i++)
			rr.f[i] = (struct kp_field){ .off = 16 * i, .len_off = 16 * i + 8, .kind = KP_K_PTR_ARRAY, .len_w = 4,
						     .elem = 8, .esz_off = KP_NO_OFF, .max = 100 * 1024 / 8 };
		CHECK(kp_selfcheck(&tab, NULL) != 0);
		memcpy(b->mem, w, 32);
		CHECK(call_tab(b, &tab, rr.cmd, b->base) == -EINVAL);
		CHECK(b->host_calls == 0 && b->st->einval == 1);
		clean(b);
		w[3]--;						/* 100 KB + 28 KB */
		memcpy(b->mem, w, 32);
		CHECK(call_tab(b, &tab, rr.cmd, b->base) == 0);
		CHECK(b->host_calls == 1 && b->st->bounce_max == KP_BOUNCE_MAX);
		clean(b);
		env_free(b);
	}
	rr.f[0] = (struct kp_field){ .off = 0, .len_off = 8, .kind = KP_K_PTR_BYTES, .dir = KP_F_IN | KP_F_OUT, .len_w = 8, .max = 4096 };
	rr.nfield = 1;

	/* the check rejects a table whose limit is above the engine's */
	rr.f[0].max = 4097;
	CHECK(kp_selfcheck(&tab, NULL) != 0);
	env_free(e);
}

/* custom: FD_IN at 0, PTR_BYTES (IN) at 8/16; size 24, RW */
static void fd_in_rule(struct kp_rule *r, const char *name, uint32_t nr)
{
	custom(r, MKCMD(3, 24, nr), name);
	r->nfield = 2;
	r->f[0] = (struct kp_field){ .off = 0, .kind = KP_K_FD_IN, .fdk = KP_FD_DMABUF };
	r->f[1] = (struct kp_field){ .off = 8, .len_off = 16, .kind = KP_K_PTR_BYTES, .dir = KP_F_IN, .len_w = 8, .max = 4096 };
}

static void put_fdbuf(struct env *e, int fd, uint64_t ptr, uint64_t len)
{
	uint8_t t[24] = { 0 };

	memcpy(t, &fd, 4);
	memcpy(t + 8, &ptr, 8);
	memcpy(t + 16, &len, 8);
	memcpy(e->mem, t, 24);
}

static long host_check_fdin(struct env *e, uint32_t cmd, void *top)
{
	int fd;

	(void)cmd;
	memcpy(&fd, top, 4);
	if (fd != 105)				/* guest 5 -> host 105 */
		e->bad_ptr_seen++;
	return 0;
}

static void c_fd_in(void)
{
	struct env *e = env_new();
	struct kp_rule rr;
	struct kp_table tab = { .r = &rr, .n = 1 };
	int fd;

	fd_in_rule(&rr, "FD_IN_BUF", 0x72);
	CHECK(kp_selfcheck(&tab, NULL) == 0);

	/* success: the host sees the host fd, the guest struct gets its own fd back, one put */
	e->fd_hooks = 1;
	e->fn = host_check_fdin;
	put_fdbuf(e, 5, ubuf(e), 64);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == 0);
	CHECK(e->bad_ptr_seen == 0 && e->fd_in_calls == 1 && e->fd_put_calls == 1);
	memcpy(&fd, e->mem, 4);
	CHECK(fd == 5);
	clean(e);

	/* the host fails: still one put */
	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_check_fdin;
	put_fdbuf(e, 5, ubuf(e), 64);
	e->force_mask = 1;
	e->force[0] = -EBUSY;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EBUSY);
	CHECK(e->fd_in_calls == 1 && e->fd_put_calls == 1);
	clean(e);

	/* a later field fails to prepare (length 0): the fd already taken is put once, host not called */
	env_reset(e);
	e->fd_hooks = 1;
	put_fdbuf(e, 5, ubuf(e), 0);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EINVAL);
	CHECK(e->fd_in_calls == 1 && e->fd_put_calls == 1 && e->host_calls == 0);
	clean(e);
	env_reset(e);
	e->fd_hooks = 1;
	put_fdbuf(e, 5, 0x10, 64);			/* bounce IN cannot be copied */
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EFAULT);
	CHECK(e->fd_in_calls == 1 && e->fd_put_calls == 1 && e->host_calls == 0);
	clean(e);

	/* the copy-out of the struct fails: one put, no rollback (no rb_has) */
	env_reset(e);
	e->fd_hooks = 1;
	put_fdbuf(e, 5, ubuf(e), 64);
	e->inj_to = 1;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EFAULT);
	CHECK(e->fd_put_calls == 1 && e->host_calls == 1);
	clean(e);

	/* negative fd: -EINVAL, fd_in not called */
	env_reset(e);
	e->fd_hooks = 1;
	put_fdbuf(e, -1, ubuf(e), 64);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EINVAL);
	CHECK(e->fd_in_calls == 0 && e->fd_put_calls == 0 && e->host_calls == 0);
	clean(e);

	/* fd_in fails: its errno, nothing to put */
	env_reset(e);
	e->fd_hooks = 1;
	e->fd_in_err = -EBADF;
	put_fdbuf(e, 5, ubuf(e), 64);
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EBADF);
	CHECK(e->fd_in_calls == 1 && e->fd_put_calls == 0 && e->host_calls == 0);
	CHECK(e->st->fd_err == 1 && log_has(e, KP_L_FD, rr.cmd));
	clean(e);

	/* "already over" is for the sync points of a list only: for a dma-buf, or a field that must have an fd, an error */
	for (int k = 0; k < 6; k++) {
		env_reset(e);
		e->fd_hooks = 1;
		rr.f[0].fdk = k < 3 ? KP_FD_DMABUF : KP_FD_SYNC;
		put_fdbuf(e, G_OVER + k % 3, ubuf(e), 64);
		CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EINVAL);
		CHECK(e->fd_put_calls == (k % 3 ? 1 : 0) && e->host_calls == 0 && e->st->fd_err == 1);
		clean(e);
	}
	env_free(e);
}

/* custom: two FD_OUT ints at 0 and 4, RW, rollback RB (nr 0x74, id at 0) */
static void fd_out_rule(struct kp_rule *r, int nfield)
{
	custom(r, MKCMD(3, 8, 0x73), "FD_OUT");
	r->nfield = nfield;
	r->f[0] = (struct kp_field){ .off = 0, .kind = KP_K_FD_OUT, .fdk = KP_FD_SYNC };
	r->f[1] = (struct kp_field){ .off = 4, .kind = KP_K_FD_OUT, .fdk = KP_FD_DMABUF };
	r->rb_has = 1;
	r->rb_cmd = MKCMD(1, 4, 0x74);
	r->rb_size = 4;
	r->rb_src_off = 0;
}

static long host_fdout(struct env *e, uint32_t cmd, void *top)
{
	if (cmd == MKCMD(3, 8, 0x73)) {
		int fds[2];

		/* the fields are outputs: whatever the guest had there must not look like an fd */
		memcpy(fds, top, 8);
		if (fds[0] != -1 || fds[1] != -1)
			e->bad_ptr_seen++;
		fds[0] = host_open_fd(e);
		fds[1] = host_open_fd(e);
		memcpy(top, fds, 8);
	}
	return 0;
}

/* says yes and makes no fd: nothing to give a number to, and nobody's fd 0 */
static long host_fdout_lazy(struct env *e, uint32_t cmd, void *top)
{
	(void)e;
	(void)cmd;
	(void)top;
	return 0;
}

static void c_fd_out(void)
{
	struct env *e = env_new();
	struct kp_rule rr;
	struct kp_table tab = { .r = &rr, .n = 1 };
	int out[2];

	fd_out_rule(&rr, 2);
	CHECK(kp_selfcheck(&tab, NULL) == 0);

	/* success: reserve both, write the guest fds back (200 -> 30, 201 -> 31), commit both */
	e->fd_hooks = 1;
	e->fn = host_fdout;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == 0);
	memcpy(out, e->mem, 8);
	CHECK(out[0] == 30 && out[1] == 31);
	CHECK(e->res_calls == 2 && e->commit_calls == 2 && e->abort_calls == 0 && e->host_calls == 1);
	clean(e);

	/* the host fails: nothing reserved */
	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_fdout;
	e->force_mask = 1;
	e->force[0] = -EBUSY;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EBUSY);
	CHECK(e->res_calls == 0 && e->commit_calls == 0 && e->abort_calls == 0 && e->host_calls == 1);
	clean(e);

	/* the struct copy-out fails: both aborted, none committed, the host call undone */
	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_fdout;
	e->inj_to = 1;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EFAULT);
	CHECK(e->res_calls == 2 && e->abort_calls == 2 && e->commit_calls == 0);
	CHECK(e->host_calls == 2 && e->hc[1].cmd == rr.rb_cmd && e->st->rollback == 1);
	{
		int id;

		memcpy(&id, e->hc[1].top, 4);
		CHECK(id == 200);		/* the id the rollback is given is the host's first number */
	}
	clean(e);

	/* the second reserve fails: the first is aborted, the failing one closed its own, rollback, errno */
	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_fdout;
	e->res_fail_at = 2;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -ENOMEM);
	CHECK(e->res_calls == 2 && e->res_closed == 1 && e->abort_calls == 1 && e->commit_calls == 0);
	CHECK(e->host_calls == 2 && e->st->rollback == 1 && e->st->efault_post == 0);
	CHECK(untouched(e, 8, 64));
	clean(e);

	/* first reserve fails: the second fd exists all the same, and is taken and given back */
	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_fdout;
	e->res_fail_at = 1;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -ENOMEM);
	CHECK(e->res_calls == 2 && e->res_closed == 1 && e->abort_calls == 1 && e->host_calls == 2);
	clean(e);

	env_reset(e);
	e->fd_hooks = 1;
	e->fn = host_fdout_lazy;
	CHECK(call_tab(e, &tab, rr.cmd, e->base) == -EIO);
	CHECK(e->res_calls == 0 && e->st->fd_err == 1 && e->st->ok == 0);
	clean(e);
	env_free(e);
}

static void c_fd_ops_null(void)
{
	struct env *e = env_new();
	struct kp_rule r1, r2;
	struct kp_table t1 = { .r = &r1, .n = 1 }, t2 = { .r = &r2, .n = 1 };

	fd_in_rule(&r1, "FD_IN_BUF", 0x72);
	fd_out_rule(&r2, 1);
	e->fd_hooks = 0;
	put_fdbuf(e, 5, ubuf(e), 64);
	CHECK(call_tab(e, &t1, r1.cmd, e->base) == -EINVAL);
	CHECK(call_tab(e, &t2, r2.cmd, e->base) == -EINVAL);
	CHECK(e->host_calls == 0 && e->st->einval == 2);
	clean(e);
	env_free(e);
}

static const struct kp_rule *rule_of(uint32_t cmd)
{
	for (uint32_t i = 0; i < kp_g2_table.n; i++)
		if (kp_g2_table.r[i].cmd == cmd)
			return &kp_g2_table.r[i];
	die(__LINE__, "no such rule");
	return NULL;
}

static void c_selfcheck_good_bad(void)
{
	struct kp_rule rules[KP_MAX_RULES + 1];
	struct kp_table tab = { .r = NULL };
	struct kp_sub sub;
	const char *why;
	int n = (int)kp_g2_table.n;
	const uint32_t SUBMIT = (uint32_t)(rule_of(KGSLPT_IOCTL_GPU_COMMAND) - kp_g2_table.r);
	const uint32_t IMPORT = (uint32_t)(rule_of(KGSLPT_IOCTL_GPUOBJ_IMPORT) - kp_g2_table.r);

	CHECK(kp_selfcheck(&kp_g2_table, &why) == 0);
	CHECK(kp_selfcheck(&kp_g2_table, NULL) == 0);
#define MUT(stmt, desc) do { \
		memcpy(rules, kp_g2_table.r, sizeof(rules[0]) * n); \
		sub = *kp_g2_table.r[SUBMIT].f[2].sub; \
		rules[SUBMIT].f[2].sub = &sub; \
		tab.r = rules; tab.n = n; \
		CHECK(kp_selfcheck(&tab, NULL) == 0); \
		stmt; \
		why = NULL; \
		if (kp_selfcheck(&tab, &why) == 0) { fprintf(stderr, "mutation not caught: %s\n", desc); CHECK(0); } \
		CHECK(why && *why); \
	} while (0)
	MUT(rules[1].cmd = rules[0].cmd, "duplicate cmd");
	MUT(rules[0].size++, "size != _IOC_SIZE");
	MUT(rules[0].f[0].off = 20, "pointer field out of the struct");
	MUT(rules[0].f[0].len_off = 20, "length field out of the struct");
	MUT(rules[0].nfield = KP_MAX_FIELDS + 1, "too many fields");
	MUT(rules[0].f[0].len_w = 3, "bad length width");
	MUT(rules[0].f[0].max = 4097, "max too large");
	MUT(rules[0].f[0].max = 0, "max zero");
	MUT(rules[0].f[0].dir = 0, "dir zero");
	MUT(rules[0].f[0].dir = 4, "dir too large");
	MUT(rules[0].f[0].kind = 0, "kind none");
	MUT(rules[0].f[0].kind = 7, "kind bad");
	MUT(rules[1].rb_size = 0, "rollback size 0");
	MUT(rules[1].rb_size = 12, "rollback larger than the call's own struct");
	MUT(rules[SUBMIT].f[0].esz_off = 62, "element size field out of the struct");
	MUT(rules[SUBMIT].f[0].len_w = 8, "a count of 8 bytes");
	MUT(rules[SUBMIT].f[0].elem = 0, "no element size");
	MUT(rules[SUBMIT].f[0].min = 5000, "min above max");
	MUT(rules[SUBMIT].f[0].max = 0; rules[SUBMIT].f[0].min = 0, "no count allowed");
	MUT(rules[SUBMIT].f[0].max = 4096, "limits that add up to more than the total");
	MUT(rules[SUBMIT].f[2].elem = 28, "elements with a pointer, not a multiple of 8");
	MUT(rules[SUBMIT].f[2].elem = 16, "element members out of the element");
	MUT(sub.ncase = 0, "no element types");
	MUT(sub.ncase = KP_MAX_CASES + 1, "too many element types");
	MUT(sub.c[0].size = KP_SUB_PAY + 1, "element pays more than there is room for");
	MUT(sub.c[1].size = 8, "an fd is 4 bytes");
	MUT(sub.c[1].fdk = KP_FD_SYNC + 1, "bad fd kind in an element");
	MUT(rules[IMPORT].f[0].fdk = KP_FD_NONE, "fd without a kind");
	MUT(rules[IMPORT].f[0].fdk = KP_FD_SYNC + 1, "bad fd kind");
	MUT(rules[1].rb_src_off = 6, "rollback id out of the struct");
	MUT(rules[1].rb_cmd = rules[1].cmd, "rollback is the rule's own cmd");
	MUT(rules[1].rb_cmd = 0xc0086201u, "rollback is not a kgsl cmd");
	MUT(rules[1].acct = KP_A_PERF_PUT + 1, "bad accounting kind");
	MUT(rules[1].acct_id_off = 6, "accounting id out of the struct");
	MUT(rules[3].acct_size_off = 44, "accounting size out of the struct");
	MUT(rules[0].name = NULL, "no name");
	MUT(rules[0].size = 0; rules[0].cmd = MKCMD(3, 0, 0x02), "size 0");
	MUT(rules[0].size = 4097; rules[0].cmd = MKCMD(3, 4097, 0x02), "size above the top limit");
	MUT(rules[0].cmd = 0xc0180a02u, "not type 0x09");
	MUT(rules[2].cmd = rules[1].cmd ^ (1u << 30); rules[2].size = rules[1].size, "same (type, nr), other dir");
	tab.r = rules; tab.n = KP_MAX_RULES + 1;
	memcpy(rules, kp_g2_table.r, sizeof(rules[0]) * n);
	CHECK(kp_selfcheck(&tab, &why) != 0 && why && *why);
	{
		struct kp_table none = { .r = NULL };

		CHECK(kp_selfcheck(&none, &why) != 0);
	}
#undef MUT
}

static void c_canonical_values(void)
{
	struct { uint32_t cmd; unsigned size; const char *name; } want[] = {
		{ IOCTL_KGSL_DEVICE_GETPROPERTY, sizeof(struct kgsl_device_getproperty), "GETPROPERTY" },
		{ IOCTL_KGSL_DRAWCTXT_CREATE, sizeof(struct kgsl_drawctxt_create), "DRAWCTXT_CREATE" },
		{ IOCTL_KGSL_DRAWCTXT_DESTROY, sizeof(struct kgsl_drawctxt_destroy), "DRAWCTXT_DESTROY" },
		{ IOCTL_KGSL_GPUMEM_ALLOC_ID, sizeof(struct kgsl_gpumem_alloc_id), "GPUMEM_ALLOC_ID" },
		{ IOCTL_KGSL_GPUMEM_FREE_ID, sizeof(struct kgsl_gpumem_free_id), "GPUMEM_FREE_ID" },
		{ IOCTL_KGSL_GPUMEM_GET_INFO, sizeof(struct kgsl_gpumem_get_info), "GPUMEM_GET_INFO" },
		{ IOCTL_KGSL_GPUOBJ_INFO, sizeof(struct kgsl_gpuobj_info), "GPUOBJ_INFO" },
		{ 0xc0300945u, 48, "GPUOBJ_ALLOC" },			/* no struct in the G0 header: the number says it */
		{ IOCTL_KGSL_GPUOBJ_FREE, sizeof(struct kgsl_gpuobj_free), "GPUOBJ_FREE" },
		{ IOCTL_KGSL_GPUOBJ_IMPORT, sizeof(struct kgsl_gpuobj_import), "GPUOBJ_IMPORT" },
		{ IOCTL_KGSL_GPUOBJ_SYNC, sizeof(struct kgsl_gpuobj_sync), "GPUOBJ_SYNC" },
		{ IOCTL_KGSL_GPUMEM_SYNC_CACHE, sizeof(struct kgsl_gpumem_sync_cache), "GPUMEM_SYNC_CACHE" },
		{ 0xc018093cu, 24, "GPUMEM_SYNC_CACHE_BULK" },
		{ 0xc040094au, 64, "GPU_COMMAND" },
		{ 0xc0200933u, 32, "TIMESTAMP_EVENT" },
		{ IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID, sizeof(struct kgsl_device_waittimestamp_ctxtid), "WAITTIMESTAMP_CTXTID" },
		{ IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID, sizeof(struct kgsl_cmdstream_readtimestamp_ctxtid), "READTIMESTAMP_CTXTID" },
		{ 0xc0140938u, 20, "PERFCOUNTER_GET" },
		{ 0x40100939u, 16, "PERFCOUNTER_PUT" },
	};
	const unsigned nwant = sizeof(want) / sizeof(want[0]);

	CHECK(kp_g2_table.n == nwant);
	for (unsigned i = 0; i < nwant; i++) {
		const struct kp_rule *r = &kp_g2_table.r[i];

		CHECK(r->cmd == want[i].cmd && r->size == want[i].size && strcmp(r->name, want[i].name) == 0);
		CHECK(_IOC_NR(r->cmd) == KP_IOC_NR(r->cmd) && _IOC_TYPE(r->cmd) == KP_IOC_TYPE(r->cmd));
		CHECK(_IOC_SIZE(r->cmd) == KP_IOC_SIZE(r->cmd) && _IOC_DIR(r->cmd) == KP_IOC_DIR(r->cmd));
	}
	/* struct members the rules and the engine's tests use, against the G0 header */
	CHECK(offsetof(struct kgsl_device_getproperty, value) == offsetof(struct kgslpt_device_getproperty, value));
	CHECK(offsetof(struct kgsl_device_getproperty, sizebytes) == offsetof(struct kgslpt_device_getproperty, sizebytes));
	CHECK(offsetof(struct kgsl_device_getproperty, type) == offsetof(struct kgslpt_device_getproperty, type));
	CHECK(kp_g2_table.r[0].f[0].off == offsetof(struct kgsl_device_getproperty, value));
	CHECK(kp_g2_table.r[0].f[0].len_off == offsetof(struct kgsl_device_getproperty, sizebytes));
	CHECK(kp_g2_table.r[0].f[0].len_w == sizeof(((struct kgsl_device_getproperty *)0)->sizebytes));
	CHECK(offsetof(struct kgsl_drawctxt_create, drawctxt_id) == kp_g2_table.r[1].rb_src_off);
	CHECK(offsetof(struct kgsl_gpumem_alloc_id, id) == kp_g2_table.r[3].rb_src_off);
	CHECK(kp_g2_table.r[1].rb_cmd == IOCTL_KGSL_DRAWCTXT_DESTROY && kp_g2_table.r[1].rb_size == sizeof(struct kgsl_drawctxt_destroy));
	CHECK(kp_g2_table.r[3].rb_cmd == IOCTL_KGSL_GPUMEM_FREE_ID && kp_g2_table.r[3].rb_size == sizeof(struct kgsl_gpumem_free_id));
	CHECK(offsetof(struct kgsl_gpumem_alloc_id, size) == offsetof(struct kgslpt_gpumem_alloc_id, size));
	CHECK(offsetof(struct kgsl_gpumem_alloc_id, mmapsize) == offsetof(struct kgslpt_gpumem_alloc_id, mmapsize));
	CHECK(offsetof(struct kgsl_gpumem_alloc_id, gpuaddr) == offsetof(struct kgslpt_gpumem_alloc_id, gpuaddr));
	CHECK(offsetof(struct kgsl_gpumem_get_info, id) == offsetof(struct kgslpt_gpumem_get_info, id));
	CHECK(offsetof(struct kgsl_gpumem_get_info, size) == offsetof(struct kgslpt_gpumem_get_info, size));
	CHECK(offsetof(struct kgsl_gpumem_get_info, useraddr) == offsetof(struct kgslpt_gpumem_get_info, useraddr));
	CHECK(offsetof(struct kgsl_gpuobj_info, va_addr) == offsetof(struct kgslpt_gpuobj_info, va_addr));
	CHECK(offsetof(struct kgsl_gpuobj_info, id) == offsetof(struct kgslpt_gpuobj_info, id));
	/* the flag constants of the policy against the G0 header */
	CHECK(KGSLPT_CTX_TYPE_SHIFT == KGSL_CONTEXT_TYPE_SHIFT && KGSLPT_CTX_TYPE_GL == KGSL_CONTEXT_TYPE_GL &&
	      KGSLPT_CTX_TYPE_VK == KGSL_CONTEXT_TYPE_VK);
	CHECK((KGSL_CONTEXT_NO_GMEM_ALLOC | KGSL_CONTEXT_PREAMBLE) & KGSLPT_CTX_FLAGS_OK);
	CHECK(((KGSL_CONTEXT_NO_GMEM_ALLOC | KGSL_CONTEXT_PREAMBLE) & ~KGSLPT_CTX_FLAGS_OK) == 0);
	CHECK(KGSLPT_MEM_TYPE_SHIFT == KGSL_MEMTYPE_SHIFT);
	CHECK(((unsigned)KGSL_MEMFLAGS_USE_CPU_MAP & KGSLPT_MEM_FLAGS_OK) == (unsigned)KGSL_MEMFLAGS_USE_CPU_MAP);
	CHECK((((unsigned)KGSL_CACHEMODE_WRITEBACK << KGSL_CACHEMODE_SHIFT) & ~KGSLPT_MEM_FLAGS_OK) == 0);
	CHECK(KGSLPT_PROP_DEVICE_INFO == KGSL_PROP_DEVICE_INFO && KGSLPT_PROP_GPU_VA64_SIZE == KGSL_PROP_GPU_VA64_SIZE);
	/* the numbers the real phone gave in G0B */
	CHECK(kp_g2_table.r[0].cmd == 0xc0180902u && kp_g2_table.r[3].cmd == 0xc0300934u && kp_g2_table.r[6].cmd == 0xc0300947u);
#define SAME(st, m) CHECK(offsetof(struct kgsl_##st, m) == offsetof(struct kgslpt_##st, m))
	SAME(gpuobj_free, flags); SAME(gpuobj_free, priv); SAME(gpuobj_free, id); SAME(gpuobj_free, type); SAME(gpuobj_free, len);
	SAME(gpuobj_import, priv); SAME(gpuobj_import, priv_len); SAME(gpuobj_import, flags);
	SAME(gpuobj_import, type); SAME(gpuobj_import, id);
	SAME(gpuobj_sync, objs); SAME(gpuobj_sync, obj_len); SAME(gpuobj_sync, count);
	SAME(gpuobj_sync_obj, offset); SAME(gpuobj_sync_obj, length); SAME(gpuobj_sync_obj, id); SAME(gpuobj_sync_obj, op);
	SAME(gpumem_sync_cache, gpuaddr); SAME(gpumem_sync_cache, id); SAME(gpumem_sync_cache, op);
	SAME(gpumem_sync_cache, offset); SAME(gpumem_sync_cache, length);
#undef SAME
	CHECK(sizeof(struct kgsl_gpuobj_sync_obj) == sizeof(struct kgslpt_gpuobj_sync_obj));
	CHECK(sizeof(struct kgsl_gpuobj_import_dma_buf) == sizeof(struct kgslpt_fd));
	CHECK(KGSL_USER_MEM_TYPE_DMABUF == KGSLPT_USER_MEM_TYPE_DMABUF && (KGSL_GPUMEM_CACHE_CLEAN & KGSLPT_CACHE_OPS_OK));
}

static void c_hist(void)
{
	kp_u32 h[KP_HB];
	int i;

	memset(h, 0, sizeof(h));
	CHECK(kp_hist_pct(h, 50) == 0 && kp_hist_pct(h, 99) == 0);
	kp_hist_add(h, 700);
	CHECK(h[1] == 1 && kp_hist_pct(h, 50) == 1000 && kp_hist_pct(h, 99) == 1000);
	memset(h, 0, sizeof(h));
	kp_hist_add(h, 499);
	kp_hist_add(h, 500);
	CHECK(h[0] == 1 && h[1] == 1);			/* the 499/500 boundary */
	CHECK(kp_hist_pct(h, 50) == 500 && kp_hist_pct(h, 51) == 1000 && kp_hist_pct(h, 100) == 1000);
	memset(h, 0, sizeof(h));
	kp_hist_add(h, 31999);				/* the last real bin: 63 */
	CHECK(h[63] == 1 && kp_hist_pct(h, 50) == 32000);
	kp_hist_add(h, 32000);				/* overflow bin */
	kp_hist_add(h, ~0ull);
	CHECK(h[64] == 2 && kp_hist_pct(h, 100) == 32000);
	memset(h, 0, sizeof(h));
	for (i = 0; i < 99; i++)
		kp_hist_add(h, 100);
	kp_hist_add(h, 40000);
	CHECK(kp_hist_pct(h, 50) == 500 && kp_hist_pct(h, 99) == 500 && kp_hist_pct(h, 100) == 32000);
	memset(h, 0, sizeof(h));
	for (i = 0; i < 98; i++)
		kp_hist_add(h, 100);
	kp_hist_add(h, 5000);
	kp_hist_add(h, 40000);
	CHECK(kp_hist_pct(h, 99) == 5500 && kp_hist_pct(h, 100) == 32000);
}

static void c_optional_ops_null(void)
{
	struct env *e = env_new();

	e->have_now = e->have_log = 0;
	e->do_untag = 0;
	put_gp(e, KGSLPT_PROP_DEVICE_INFO, ubuf(e), 40);
	CHECK(call(e, KGSLPT_IOCTL_GETPROPERTY, e->base) == 0);
	CHECK(e->st->cmd[0].n == 1 && kp_hist_pct(e->st->cmd[0].host, 50) == 0);	/* not timed */
	CHECK(call(e, 0xc020093au, e->base) == -ENOTTY);	/* logs nowhere */
	e->inj_to = 1;
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == -EFAULT);	/* rollback logs nowhere */
	CHECK(e->nlog == 0 && e->st->rollback == 1);
	clean(e);
	env_free(e);
}

/* ---- concurrency: many threads, one kp_stats (TSan: no race; ASan: no leak) ---- */

struct thr { struct kp_stats *st; unsigned seed; long calls; long ok; };

static uint32_t xs(uint32_t *s)
{
	uint32_t x = *s;

	x ^= x << 13;
	x ^= x >> 17;
	x ^= x << 5;
	return *s = x ? x : 1;
}

static void *conc_main(void *p)
{
	struct thr *t = p;
	struct env *e = env_new();
	uint32_t s = t->seed | 1;

	e->st = t->st;
	for (long i = 0; i < t->calls; i++) {
		uint32_t r = xs(&s);
		const struct kp_rule *rule = &kp_g2_table.r[r % kp_g2_table.n];
		uint32_t cmd = (r & 0x100) ? rule->cmd : rule->cmd ^ ((r >> 9) & 1 ? 0x40000000u : 0x00010000u);
		long ret;

		put_sane(e, rule);
		if (rule->cmd == KGSLPT_IOCTL_GETPROPERTY)
			put_gp(e, 1, ubuf(e), 1 + (r >> 12) % 64);
		memset(e->hfd, 0, sizeof(e->hfd));	/* the guest closes what it got */
		e->fd_hooks = 1;
		e->inj_to = (r & 0xf0000) ? 0 : 1;
		e->n_to = 0;
		e->nblk = 0;			/* the table is per thread; blocks are all freed each call */
		ret = call(e, cmd, e->base);
		if (ret == 0)
			t->ok++;
		if (e->nlive || e->bad_free || e->bad_canary || e->toks || e->bad_ptr_seen)
			die(__LINE__, "concurrency: leak or double free");
	}
	env_free(e);
	return NULL;
}

static void c_concurrency(void)
{
	enum { NT = 4 };
	pthread_t th[NT];
	struct thr t[NT];
	static struct kp_stats st;
	long per = 100000;
	const char *v = getenv("KGSLPT_CONC_CALLS");
	uint64_t calls = 0, ok = 0;

	if (v && atol(v) > 0)
		per = atol(v);
	memset(&st, 0, sizeof(st));
	for (int i = 0; i < NT; i++) {
		t[i].st = &st;
		t[i].seed = 0x9e3779b9u * (i + 1);
		t[i].calls = per;
		t[i].ok = 0;
		CHECK(pthread_create(&th[i], NULL, conc_main, &t[i]) == 0);
	}
	for (int i = 0; i < NT; i++) {
		CHECK(pthread_join(th[i], NULL) == 0);
		ok += t[i].ok;
	}
	calls = st.calls;
	CHECK(calls == (uint64_t)NT * per);
	CHECK(st.ok == ok);
	CHECK(st.unknown + st.mismatch + st.e2big + st.einval + st.enomem + st.efault_pre + st.host_err +
	      st.ok + st.efault_post + st.refused >= calls);
	{
		uint64_t n = 0, refused = 0;

		for (unsigned i = 0; i < kp_g2_table.n; i++) {
			n += st.cmd[i].n;
			refused += st.cmd[i].refused;
		}
		CHECK(n == st.ok + st.efault_post + st.host_err);
		/* every call is one that the host saw, one that its cmd counts as refused, or of no known cmd */
		CHECK(n + refused + st.unknown + st.mismatch + st.e2big == calls);
	}
}

/* ---- fuzz ---- */

static uint64_t fuzz_u64(uint32_t *s)
{
	return ((uint64_t)xs(s) << 32) | xs(s);
}

struct snap { uint64_t unknown, mismatch, e2big, einval, efault_pre, efault_post, rollback, rollback_fail, refused; };

static void c_fuzz(void)
{
	struct env *e = env_new();
	uint32_t s = 0x1234567u;
	long iters = 2000000;
	const char *v = getenv("KGSLPT_FUZZ_ITERS");
	static const long hosterr[] = { -EBUSY, -EINTR, -ENOMEM, -EINVAL, -EIO, -EAGAIN, 5, 0 };

	if (v && atol(v) > 0)
		iters = atol(v);
	for (long it = 0; it < iters; it++) {
		uint32_t r = xs(&s), cmd;
		uint64_t uarg, val;
		long ret, host0;
		uint64_t sb;
		struct snap pre;

		env_reset_x(e, 1);
		/* random head of the fake memory (the struct), random sizebytes */
		for (int i = 0; i < 128; i += 4) {
			uint32_t w = xs(&s);

			memcpy(e->mem + i, &w, 4);
		}
		switch (xs(&s) % 6) {
		case 0: sb = 0; break;
		case 1: sb = 4096; break;
		case 2: sb = 4097; break;
		case 3: sb = fuzz_u64(&s); break;
		case 4: sb = 1 + xs(&s) % 4096; break;
		default: sb = 1 + xs(&s) % 64; break;
		}
		switch (xs(&s) % 6) {
		case 0: val = 0; break;
		case 1: val = fuzz_u64(&s); break;
		case 2: val = ubuf(e) | TAG; break;
		case 3: val = e->base + MEMSZ - xs(&s) % 64; break;
		default: val = ubuf(e); break;
		}
		{
			const struct kp_rule *rule = &kp_g2_table.r[xs(&s) % kp_g2_table.n];

			switch (r % 5) {
			case 0: case 1: case 2: cmd = rule->cmd; break;
			case 3: cmd = rule->cmd ^ (1u << (xs(&s) % 32)); break;
			default: cmd = xs(&s); break;
			}
		}
		if (cmd == KGSLPT_IOCTL_GETPROPERTY || (r & 0x1000)) {
			struct kgslpt_device_getproperty gp;

			memset(&gp, 0, sizeof(gp));
			gp.type = (r & 0x2000) ? xs(&s) % 0x30 : 1;
			gp.value = val;
			gp.sizebytes = sb;
			memcpy(e->mem, &gp, sizeof(gp));
			e->user_value = val;
		}
		/* make the policy hooks passable most of the time, or the fuzz never reaches the host */
		if (cmd == KGSLPT_IOCTL_DRAWCTXT_CREATE && (xs(&s) & 3)) {
			uint32_t f = CTX_GL ^ (((xs(&s) & 7) == 0) ? xs(&s) : 0);

			memcpy(e->mem, &f, 4);
		} else if (cmd == KGSLPT_IOCTL_GPUMEM_ALLOC_ID && (xs(&s) & 3)) {
			uint32_t f = (xs(&s) & KGSLPT_MEM_FLAGS_OK & ~0xff00u) | ((xs(&s) % 22) << 8);
			uint64_t sz = ((xs(&s) & 15) == 0) ? fuzz_u64(&s) : 1 + xs(&s) % 8192;

			if ((xs(&s) & 7) == 0)
				f = xs(&s);
			memcpy(e->mem + 4, &f, 4);
			memcpy(e->mem + 8, &sz, 8);
		}
		if (xs(&s) & 1) {
			e->q_on = 1;
			e->q_cap_ctx = xs(&s) % 3;
			e->q_cap_obj = xs(&s) % 3;
			e->q_cap_bytes = xs(&s) % 12000;
		}
		switch (xs(&s) % 8) {
		case 0: uarg = e->base + (xs(&s) % (MEMSZ + 64)); break;
		case 1: uarg = fuzz_u64(&s); break;
		case 2: uarg = e->base | TAG; break;
		default: uarg = e->base; break;
		}
		if ((xs(&s) & 7) == 0) {
			switch (xs(&s) % 4) {
			case 0: e->inj_alloc = 1 + xs(&s) % 4; break;
			case 1: e->inj_from = 1 + xs(&s) % 3; break;
			case 2: e->inj_to = 1 + xs(&s) % 3; break;
			default: e->inj_host = 1 + xs(&s) % 2; break;
			}
		}
		if (xs(&s) & 1) {
			e->force_mask = 3;
			e->force[0] = hosterr[xs(&s) % 8];
			e->force[1] = hosterr[xs(&s) % 8];
		}
		e->do_untag = !(xs(&s) % 5 == 0);
		e->have_now = xs(&s) & 1;
		e->have_log = xs(&s) & 1;
		pre = (struct snap){ e->st->unknown, e->st->mismatch, e->st->e2big, e->st->einval,
				     e->st->efault_pre, e->st->efault_post, e->st->rollback,
				     e->st->rollback_fail, e->st->refused };
		const uint64_t skipped = e->st->skipped;
		ret = call(e, cmd, uarg);
		host0 = e->force_first_ret;

		CHECK(e->host_calls <= 2);
		clean(e);
		CHECK(e->bad_ptr_seen == 0 || e->host_calls >= 1);
		if (e->st->unknown - pre.unknown || e->st->mismatch - pre.mismatch ||
		    e->st->e2big - pre.e2big || e->st->einval - pre.einval ||
		    e->st->efault_pre - pre.efault_pre || e->st->refused - pre.refused)
			CHECK(e->host_calls == 0);
		if (e->host_calls == 0) {
			CHECK(ret == -ENOTTY || ret == -E2BIG || ret == -EINVAL || ret == -EFAULT || ret == -ENOMEM ||
			      ret == -EACCES || (ret == 0 && g_tab != &kp_g2_table && e->st->skipped == skipped + 1));	/* .over */
		} else {
			/* the host was called: the result is its value, or -EFAULT after a copy-out failure */
			CHECK(ret == host0 || ret == -EFAULT);
			if (ret == -EFAULT && host0 >= 0)
				CHECK(e->st->efault_post - pre.efault_post == 1);
			if (e->host_calls == 2)
				CHECK(e->st->rollback + e->st->rollback_fail - pre.rollback - pre.rollback_fail == 1);
		}
		/* a refused cmd leaves the guest's memory alone */
		if (e->st->mismatch - pre.mismatch || e->st->unknown - pre.unknown || e->st->e2big - pre.e2big) {
			CHECK(e->copy_to_calls == 0 && e->copy_from_calls == 0);
		}
	}
	env_free(e);
}

/* ---- flag and size policy of DRAWCTXT_CREATE and GPUMEM_ALLOC_ID ---- */

static void c_flags_policy(void)
{
	struct env *e = env_new();
	/* context flags: secure, sparse, LPAC, IFH_NOP, undefined bit 31, types other than none / GL / VK */
	static const uint32_t bad_ctx[] = {
		CTX_GL | 0x00020000u, CTX_GL | 0x00080000u, CTX_GL | 0x20000000u, CTX_GL | 0x00010000u,
		CTX_GL | 0x80000000u, 0x00020002u, (2u << 20) | 0x2u, (3u << 20), (4u << 20), (0x1fu << 20) | 0x2u,
		(0x1eu << 20), 0xffffffffu,
	};
	/* memory flags: secure, user-memory type bits, sparse, an undefined bit, memtype > 20 */
	static const uint32_t bad_mem[] = {
		MEM_CPU_WB | (1u << 3), MEM_CPU_WB | 0x20u, MEM_CPU_WB | 0x40u, MEM_CPU_WB | 0x80u, MEM_CPU_WB | 0xe0u,
		MEM_CPU_WB | (1u << 29), MEM_CPU_WB | (1u << 30), MEM_CPU_WB | (1u << 0), MEM_CPU_WB | (1u << 1),
		MEM_CPU_WB | (1u << 2), MEM_CPU_WB | (1u << 4), MEM_CPU_WB | (21u << 8), MEM_CPU_WB | (255u << 8), 0xffffffffu,
	};
	static const uint64_t bad_size[] = { 0, KGSLPT_MEM_MAX_SIZE + 1, 1ull << 32 | 4096, 1ull << 63, ~0ull };
	static const uint32_t ok_mem[] = {
		MEM_CPU_WB, 1u << 28, 0, (1u << 24) | (1u << 25), 0x0c000000u, 0x80000000u | MEM_CPU_WB, (20u << 8) | MEM_CPU_WB,
		(21u << 16) | MEM_CPU_WB,
	};
	unsigned n;

	/* what the G0A / G2 callers send goes through */
	put_ctx(e, CTX_GL | 0x10u);				/* GL, NO_GMEM_ALLOC, PREAMBLE */
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	put_ctx(e, (KGSLPT_CTX_TYPE_VK << KGSLPT_CTX_TYPE_SHIFT) | 0x40u | 0x10000000u);	/* VK, PER_CONTEXT_TS, INVALIDATE_ON_FAULT */
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	put_ctx(e, 0x13u);					/* Turnip: SAVE_GMEM, NO_GMEM_ALLOC, PREAMBLE, no type */
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	CHECK(e->host_calls == 3 && e->st->einval == 0);
	clean(e);

	env_reset(e);
	n = sizeof(bad_ctx) / sizeof(bad_ctx[0]);
	for (unsigned i = 0; i < n; i++) {
		put_ctx(e, bad_ctx[i]);
		CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == -EINVAL);
	}
	CHECK(e->host_calls == 0 && e->st->einval == n && e->st->unknown == 0 && e->st->refused == 0);
	CHECK(log_has(e, KP_L_EINVAL, KGSLPT_IOCTL_DRAWCTXT_CREATE));
	for (unsigned i = 0; i < kp_g2_table.n; i++)	/* counted with its cmd, and with no other */
		CHECK(e->st->cmd[i].n == 0 &&
		      e->st->cmd[i].refused == (kp_g2_table.r[i].cmd == KGSLPT_IOCTL_DRAWCTXT_CREATE ? n : 0));
	clean(e);

	env_reset(e);
	for (unsigned i = 0; i < sizeof(ok_mem) / sizeof(ok_mem[0]); i++) {
		put_alloc(e, ok_mem[i], 4096);
		CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	}
	put_alloc(e, MEM_CPU_WB, KGSLPT_MEM_MAX_SIZE);		/* exactly the cap */
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	CHECK(e->host_calls == sizeof(ok_mem) / sizeof(ok_mem[0]) + 1 && e->st->einval == 0);
	clean(e);

	env_reset(e);
	n = sizeof(bad_mem) / sizeof(bad_mem[0]);
	for (unsigned i = 0; i < n; i++) {
		put_alloc(e, bad_mem[i], 4096);
		CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -EINVAL);
	}
	for (unsigned i = 0; i < sizeof(bad_size) / sizeof(bad_size[0]); i++) {
		put_alloc(e, MEM_CPU_WB, bad_size[i]);
		CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -EINVAL);
	}
	CHECK(e->host_calls == 0 && e->st->einval == n + 5 && e->st->unknown == 0);
	clean(e);

	/* gpuaddr and pad are the host's outputs: whatever the guest put there never reaches it */
	env_reset(e);
	{
		struct kgslpt_gpumem_alloc_id a = { .flags = MEM_CPU_WB, .size = 4096, .gpuaddr = 0x2000000000ull,
						    .pad = { 0x1111, 0x2222 } };

		memset(e->mem, 0, 64);
		memcpy(e->mem, &a, sizeof(a));
		CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
		CHECK(e->host_calls == 1 && e->hc[0].n >= sizeof(a));
		memcpy(&a, e->hc[0].top, sizeof(a));
		CHECK(a.gpuaddr == 0 && a.pad[0] == 0 && a.pad[1] == 0 && a.size == 4096 && a.flags == MEM_CPU_WB);
	}
	clean(e);
	env_free(e);
}

/* ---- per-open quota: reserve before the host, commit or cancel after, free on a successful free ---- */

static void put_free(struct env *e, uint32_t id)
{
	struct kgslpt_gpumem_free_id f = { .id = id };

	memset(e->mem, 0, 64);
	memcpy(e->mem, &f, sizeof(f));
}

static void c_quota(void)
{
	struct env *e = env_new();
	struct kgslpt_drawctxt_destroy d = { .drawctxt_id = 77 };

	/* contexts: the third is refused before the host, a destroy gives the slot back */
	e->q_on = 1;
	e->q_cap_ctx = 2;
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	CHECK(e->q_ctx == 2 && e->host_calls == 2);
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == -ENOMEM);
	CHECK(e->host_calls == 2 && e->st->refused == 1 && e->q_ctx == 2);
	CHECK(log_has(e, KP_L_REFUSED, KGSLPT_IOCTL_DRAWCTXT_CREATE));
	memset(e->mem, 0, 64);
	memcpy(e->mem, &d, sizeof(d));
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_DESTROY, e->base) == 0);
	CHECK(e->q_ctx == 1 && e->q_free == 1);
	put_ctx(e, CTX_GL);
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == 0);
	CHECK(e->q_ctx == 2);
	/* a destroy the host refuses frees nothing */
	e->force_mask = 1u << e->host_calls;
	e->force[e->host_calls] = -EINVAL;
	memset(e->mem, 0, 64);
	memcpy(e->mem, &d, sizeof(d));
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_DESTROY, e->base) == -EINVAL);
	CHECK(e->q_ctx == 2 && e->q_free == 1);
	clean(e);

	/* a create that fails at the host, or whose copy-out fails (and is rolled back), keeps no slot */
	env_reset(e);
	e->q_on = 1;
	e->q_cap_ctx = 1;
	put_ctx(e, CTX_GL);
	e->force_mask = 1;
	e->force[0] = -EBUSY;
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == -EBUSY);
	CHECK(e->q_ctx == 0 && e->q_can == 1 && e->q_com == 0);
	env_reset(e);
	e->q_on = 1;
	e->q_cap_ctx = 1;
	put_ctx(e, CTX_GL);
	e->inj_to = 1;
	CHECK(call(e, KGSLPT_IOCTL_DRAWCTXT_CREATE, e->base) == -EFAULT);
	CHECK(e->q_ctx == 0 && e->q_can == 1 && e->q_com == 0 && e->st->rollback == 1);
	clean(e);

	/* memory: object count and byte total, the table gives the bytes back on free */
	env_reset(e);
	e->q_on = 1;
	e->q_cap_obj = 3;
	e->q_cap_bytes = 13000;
	put_alloc(e, MEM_CPU_WB, 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	put_alloc(e, MEM_CPU_WB, 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	CHECK(e->q_bytes == 8192 && e->q_nobj == 2 && e->q_obj[0].id == 9);
	put_alloc(e, MEM_CPU_WB, 4097);					/* two pages: 16384 > 13000 */
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -ENOMEM);
	CHECK(e->host_calls == 2 && e->st->refused == 1 && e->q_bytes == 8192);
	put_alloc(e, MEM_CPU_WB, 1000);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);	/* counted as a page: 12288, third object */
	put_alloc(e, MEM_CPU_WB, 8);					/* 4th object: over the count */
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -ENOMEM);
	put_free(e, 9);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == 0);
	CHECK(e->q_nobj == 2 && e->q_bytes == 8192);			/* the first 4096 is back */
	clean(e);

	/* a failed free frees nothing; an id we never saw changes nothing */
	env_reset(e);
	e->q_on = 1;
	put_alloc(e, MEM_CPU_WB, 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	put_free(e, 9);
	e->force_mask = 1u << e->host_calls;
	e->force[e->host_calls] = -EINVAL;
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == -EINVAL);
	CHECK(e->q_nobj == 1 && e->q_bytes == 4096);
	put_free(e, 12345);
	e->force_mask = 0;
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == 0);
	CHECK(e->q_nobj == 1 && e->q_bytes == 4096);
	put_free(e, 9);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == 0);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0);
	clean(e);

	/* an alloc whose host call or copy-out fails keeps no bytes */
	env_reset(e);
	e->q_on = 1;
	put_alloc(e, MEM_CPU_WB, 4096);
	e->inj_to = 1;
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -EFAULT);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0 && e->q_can == 1 && e->st->rollback == 1);
	env_reset(e);
	e->q_on = 1;
	put_alloc(e, MEM_CPU_WB, 4096);
	e->force_mask = 1;
	e->force[0] = -ENOMEM;
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -ENOMEM);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0 && e->q_can == 1);
	clean(e);

	/* policy refusals come first and never touch the quota */
	env_reset(e);
	e->q_on = 1;
	put_alloc(e, MEM_CPU_WB | (1u << 3), 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == -EINVAL);
	CHECK(e->q_res == 0 && e->host_calls == 0);
	clean(e);

	/* no quota op: no accounting, the same calls go through */
	env_reset(e);
	put_alloc(e, MEM_CPU_WB, 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	CHECK(e->q_res == 0 && e->host_calls == 1);
	clean(e);
	env_free(e);
}

#include "kgslpt_turnip_cases.h"
#include "kgslpt_qcom_cases.h"

/* ---------------------------------------------------------------- main */

struct tcase { const char *name; void (*fn)(void); };
static const struct tcase cases[] = {
	{ "unknown_type", c_unknown_type },
	{ "unknown_cmd", c_unknown_cmd },
	{ "mismatch_dir_size", c_mismatch_dir_size },
	{ "iocin_cleared", c_iocin_cleared },
	{ "e2big", c_e2big },
	{ "getprop_ok", c_getprop_ok },
	{ "getprop_len_edges", c_getprop_len_edges },
	{ "getprop_type_gate", c_getprop_type_gate },
	{ "getprop_in_out", c_getprop_in_out },
	{ "flags_policy", c_flags_policy },
	{ "quota", c_quota },
	{ "getprop_null_ptr", c_getprop_null_ptr },
	{ "getprop_bad_ptr", c_getprop_bad_ptr },
	{ "top_copyin_fault", c_top_copyin_fault },
	{ "top_copyout_fault_rollback", c_top_copyout_fault_rollback },
	{ "host_error_passthrough", c_host_error_passthrough },
	{ "host_positive_ret", c_host_positive_ret },
	{ "dir_semantics", c_dir_semantics },
	{ "tagged_pointers", c_tagged_pointers },
	{ "fail_injection_exhaustive", c_fail_injection_exhaustive },
	{ "bounce_limit", c_bounce_limit },
	{ "fd_in", c_fd_in },
	{ "fd_out", c_fd_out },
	{ "fd_ops_null", c_fd_ops_null },
	{ "selfcheck_good_bad", c_selfcheck_good_bad },
	{ "canonical_values", c_canonical_values },
	{ "hist", c_hist },
	{ "optional_ops_null", c_optional_ops_null },
	{ "concurrency", c_concurrency },
	{ "fuzz", c_fuzz },
	{ "tu_replay", c_tu_replay },
	{ "tu_failures", c_tu_failures },
	{ "submit_lists", c_submit_lists },
	{ "submit_syncpoints", c_submit_syncpoints },
	{ "submit_no_rollback", c_submit_no_rollback },
	{ "import_policy", c_import_policy },
	{ "fence_out", c_fence_out },
	{ "obj_alloc_free", c_obj_alloc_free },
	{ "sync_cache", c_sync_cache },
	{ "timestamps", c_timestamps },
	{ "perfcounter", c_perfcounter },
	{ "no_pointer_leaks", c_no_pointer_leaks },
	{ "fuzz_lists", c_fuzz_lists },
	{ "qcom_table", c_qcom_table },
	{ "qcom_getprop", c_qcom_getprop },
	{ "qcom_sync_submit", c_qcom_sync_submit },
	{ "qcom_free_later", c_qcom_free_later },
	{ "qcom_setprop", c_qcom_setprop },
	{ "qcom_submit_flags", c_qcom_submit_flags },
	{ "qcom_import", c_qcom_import },
	{ "qcom_alloc", c_qcom_alloc },
	{ "qcom_syncsource", c_qcom_syncsource },
	{ "qcom_never_enotty", c_qcom_never_enotty },
};

/* they say what the usual table refuses, and the other one does not */
static int g2_only(const char *name)
{
	return !strcmp(name, "getprop_type_gate");
}

int main(int argc, char **argv)
{
	int ran = 0;
	size_t ncase = sizeof(cases) / sizeof(cases[0]);
	const char *tab = getenv("KGSLPT_TABLE");

	if (tab && !strcmp(tab, "qcom"))
		g_tab = &kp_qcom_table;

	for (size_t i = 0; i < ncase; i++) {
		int want = argc < 2;

		for (int a = 1; a < argc; a++)
			if (!strcmp(argv[a], cases[i].name))
				want = 1;
		if (g_tab != &kp_g2_table && g2_only(cases[i].name))
			want = 0;
		if (!want)
			continue;
		g_case = cases[i].name;
		cases[i].fn();
		ran++;
		printf("  case %-28s ok\n", cases[i].name);
	}
	if (argc >= 2 && ran != argc - 1) {
		fprintf(stderr, "unknown case name\n");
		return 2;
	}
	printf("ok: kgslpt unit tests (%d cases, %d checks)\n", ran, g_checks);
	return 0;
}
