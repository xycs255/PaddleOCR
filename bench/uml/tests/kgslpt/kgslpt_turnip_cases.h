/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Part of kgslpt_marshal_test.c (included by it, after the fake world): what Turnip
 * (Mesa 26.2.8, src/freedreno/vulkan/tu_knl_kgsl.cc) asks of /dev/kgsl-3d0, call by call and
 * with its own arguments, against a host that keeps books: which contexts, objects and fds are
 * alive, what a submission waits for. At the end the host's books, the quota's and the guest's
 * have to agree, on the good path and with every allocation, copy, fd and host call failing
 * in turn. Then the rules one by one, with the values Turnip never sends.
 *
 * The host is a model of what the kgsl sources do, not a phone.
 */

/* ------------------------------------------------------------ the phone */

struct phone {
	struct { uint32_t id; uint64_t size; uint32_t flags; int import_fd; } obj[64];
	int nobj;
	uint32_t next_id;
	uint32_t ctx[8], ts[8];
	int nctx;
	int stray;			/* a free or use of something that is not alive */
	/* the last submission */
	struct kgslpt_gpu_command gc;
	uint64_t cmd_ids;
	uint32_t sync_type[32], sync_a[32], sync_b[32];
	int nsubmit;
	uint32_t objflags;
	uint32_t wait_ts, wait_ms;
};

static int ph_obj(struct phone *p, uint32_t id)
{
	for (int i = 0; i < 64; i++)
		if (id && p->obj[i].id == id)
			return i;
	return -1;
}

static int ph_ctx(struct phone *p, uint32_t id)
{
	for (int i = 0; i < 8; i++)
		if (id && p->ctx[i] == id)
			return i;
	return -1;
}

static uint32_t ph_new_obj(struct phone *p, uint64_t size, uint32_t flags, int fd)
{
	for (int i = 0; i < 64; i++)
		if (!p->obj[i].id) {
			p->obj[i].id = ++p->next_id;
			p->obj[i].size = (size + 4095) & ~4095ull;
			p->obj[i].flags = flags;
			p->obj[i].import_fd = fd;
			p->nobj++;
			return p->next_id;
		}
	abort();
}

static long ph_free(struct phone *p, uint32_t id)
{
	int i = ph_obj(p, id);

	if (i < 0) {
		p->stray++;
		return -EINVAL;
	}
	p->obj[i].id = 0;
	p->nobj--;
	return 0;
}

static long ph_submit(struct phone *p, struct kgslpt_gpu_command *g)
{
	const struct kgslpt_command_object *o = (const void *)(uintptr_t)g->cmdlist;
	const struct kgslpt_command_object *m = (const void *)(uintptr_t)g->objlist;
	const struct kgslpt_command_syncpoint *sp = (const void *)(uintptr_t)g->synclist;
	int c = ph_ctx(p, g->context_id);

	if (c < 0)
		return -EINVAL;
	p->gc = *g;
	p->cmd_ids = 0;
	p->objflags = g->numobjs ? m[0].flags : 0;
	for (uint32_t i = 0; i < g->numcmds; i++) {
		if (ph_obj(p, o[i].id) < 0)
			return -EINVAL;
		p->cmd_ids += o[i].gpuaddr;
	}
	for (uint32_t i = 0; i < g->numsyncs; i++) {
		p->sync_type[i] = sp[i].type;
		p->sync_b[i] = 0;
		memcpy(&p->sync_a[i], (void *)(uintptr_t)sp[i].priv, 4);
		if (sp[i].type == KGSLPT_SYNCPOINT_TIMESTAMP) {
			memcpy(&p->sync_b[i], (uint8_t *)(uintptr_t)sp[i].priv + 4, 4);
			if (ph_ctx(p, p->sync_a[i]) < 0)
				return -EINVAL;
		}
	}
	p->nsubmit++;
	g->timestamp = ++p->ts[c];
	return 0;
}

#define AS(type, v) struct type *v = (struct type *)top

static long ph_host(struct env *e, uint32_t cmd, void *top)
{
	struct phone *p = e->priv;
	long bad = host_follow(e, cmd, top);

	if (bad) {
		e->bad_ptr_seen++;
		return bad;
	}
	switch (cmd) {
	case KGSLPT_IOCTL_GETPROPERTY: {
		AS(kgslpt_device_getproperty, g);

		if (!live_range(e, g->value, g->sizebytes)) {
			e->bad_ptr_seen++;
			return -EFAULT;
		}
		memset((void *)(uintptr_t)g->value, (int)g->type, g->sizebytes);
		return 0;
	}
	case KGSLPT_IOCTL_DRAWCTXT_CREATE: {
		AS(kgslpt_drawctxt_create, c);

		for (int i = 0; i < 8; i++)
			if (!p->ctx[i]) {
				p->ctx[i] = c->drawctxt_id = 70 + i;
				p->ts[i] = 0;
				p->nctx++;
				return 0;
			}
		return -ENOSPC;
	}
	case KGSLPT_IOCTL_DRAWCTXT_DESTROY: {
		AS(kgslpt_drawctxt_destroy, c);
		int i = ph_ctx(p, c->drawctxt_id);

		if (i < 0) {
			p->stray++;
			return -EINVAL;
		}
		p->ctx[i] = 0;
		p->nctx--;
		return 0;
	}
	case KGSLPT_IOCTL_GPUMEM_ALLOC_ID: {
		AS(kgslpt_gpumem_alloc_id, a);

		a->id = ph_new_obj(p, a->size, a->flags, -1);
		a->size = a->mmapsize = p->obj[ph_obj(p, a->id)].size;
		a->gpuaddr = a->flags & (1u << 28) ? 0 : 0x4000000000ull + ((uint64_t)a->id << 24);
		return 0;
	}
	case KGSLPT_IOCTL_GPUOBJ_ALLOC: {
		AS(kgslpt_gpuobj_alloc, a);

		a->id = ph_new_obj(p, a->size, (uint32_t)a->flags, -1);
		a->size = a->mmapsize = p->obj[ph_obj(p, a->id)].size;
		return 0;
	}
	case KGSLPT_IOCTL_GPUOBJ_IMPORT: {
		AS(kgslpt_gpuobj_import, i);

		i->id = ph_new_obj(p, 1 << 20, (uint32_t)i->flags, *(int *)(uintptr_t)i->priv);
		return 0;
	}
	case KGSLPT_IOCTL_GPUMEM_FREE_ID: {
		AS(kgslpt_gpumem_free_id, f);

		return ph_free(p, f->id);
	}
	case KGSLPT_IOCTL_GPUOBJ_FREE: {
		AS(kgslpt_gpuobj_free, f);

		return ph_free(p, f->id);
	}
	case KGSLPT_IOCTL_GPUOBJ_INFO: {
		AS(kgslpt_gpuobj_info, f);
		int i = ph_obj(p, f->id);

		if (i < 0)
			return -EINVAL;
		f->size = p->obj[i].size;
		f->gpuaddr = 0x4000000000ull + ((uint64_t)f->id << 24);
		return 0;
	}
	case KGSLPT_IOCTL_GPU_COMMAND:
		return ph_submit(p, top);
	case KGSLPT_IOCTL_TIMESTAMP_EVENT: {
		AS(kgslpt_timestamp_event, t);
		int i = ph_ctx(p, t->context_id);

		if (i < 0 || t->timestamp > p->ts[i])
			return -EINVAL;
		*(int *)(uintptr_t)t->priv = host_open_fd(e);
		return 0;
	}
	case KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID: {
		AS(kgslpt_waittimestamp_ctxtid, w);
		int i = ph_ctx(p, w->context_id);

		if (i < 0 || w->timestamp > p->ts[i])
			return -EINVAL;
		p->wait_ts = w->timestamp;
		p->wait_ms = w->timeout;
		return 0;
	}
	case KGSLPT_IOCTL_READTIMESTAMP_CTXTID: {
		AS(kgslpt_readtimestamp_ctxtid, w);
		int i = ph_ctx(p, w->context_id);

		if (i < 0)
			return -EINVAL;
		w->timestamp = p->ts[i];
		return 0;
	}
	}
	return -ENOTTY;
}

/* ------------------------------------------------------------ Turnip */

/* the guest's memory: the argument, what it points to, the lists */
#define T_ARG	0
#define T_VAL	256
#define T_TS	512
#define T_FN	544
#define T_SYNC	576
#define T_OBJS	1024
#define T_CMDS	4096
#define T_MEMSZ	(160 * 1024)

struct tu_bo { uint32_t id; uint64_t size, iova; int shared_fd; };
struct tu {
	struct env *e;
	struct phone ph;
	int strict;			/* nothing is made to fail: every call has to work */
	uint32_t ctx;
	int nbo;
	struct tu_bo bo[16];
	uint32_t fence;			/* the queue's last timestamp */
	int fence_ok;
	int nsubmit;			/* submissions that Turnip believes went in */
};
#define TU_OK(t, c) do { if ((t)->strict) CHECK(c); } while (0)

/* ioctl() as libc returns it, and Turnip's safe_ioctl() around it */
static long tu_ioctl(struct tu *t, uint32_t cmd, void *arg, size_t n)
{
	long r;

	CHECK(n == KP_IOC_SIZE(cmd));
	memcpy(t->e->mem + T_ARG, arg, n);
	do {
		r = call(t->e, cmd, t->e->base + T_ARG);
		clean(t->e);
		t->e->nblk = 0;		/* all freed: clean() has looked */
	} while (r == -EINTR || r == -EAGAIN);
	memcpy(arg, t->e->mem + T_ARG, n);
	return r;
}

static long tu_prop(struct tu *t, uint32_t type, uint32_t size)
{
	struct kgslpt_device_getproperty g = { .type = type, .value = t->e->base + T_VAL, .sizebytes = size };
	long r;

	memset(t->e->mem + T_VAL, 0xEE, 64);
	r = tu_ioctl(t, KGSLPT_IOCTL_GETPROPERTY, &g, sizeof(g));
	if (!r)
		CHECK(t->e->mem[T_VAL] == (uint8_t)type && t->e->mem[T_VAL + size - 1] == (uint8_t)type &&
		      t->e->mem[T_VAL + size] == 0xEE);
	return r;
}

/*
 * Turnip frees once and ignores the answer. Here a free that was made to fail is repeated, up to
 * the two failures there can be, until it is done or the host does not know the id any more: then
 * whatever is still alive at the end is an object the guest was never told of, the engine's to undo.
 */
static void tu_free(struct tu *t, uint32_t cmd, uint32_t id)
{
	long r = -EIO;

	for (int i = 0; i < 3 && r && r != -EINVAL; i++) {
		uint32_t arg[2] = { id, 0 };		/* both structs begin with the id */

		r = tu_ioctl(t, cmd, arg, KP_IOC_SIZE(cmd));
		TU_OK(t, r == 0);
	}
	CHECK(r == 0 || r == -EINVAL);
}

/* kgsl_is_memory_type_supported() */
static void tu_memtype(struct tu *t, uint32_t flags)
{
	struct kgslpt_gpumem_alloc_id a = { .flags = flags, .size = 0x1000 };
	long r = tu_ioctl(t, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, &a, sizeof(a));

	TU_OK(t, r == 0 && (a.flags & flags) == flags);
	if (r == 0)
		tu_free(t, KGSLPT_IOCTL_GPUMEM_FREE_ID, a.id);
}

/* tu_knl_kgsl_load() */
static void tu_load(struct tu *t)
{
	static const struct { uint32_t type, size; } first[] = {
		{ 0x01, 40 }, { 0x13, 8 }, { 0x17, 4 }, { 0x1B, 4 }, { 0x2F, 8 }, { 0x2D, 4 },
	};
	struct kgslpt_gpuobj_alloc vbo = { .size = 0x2000, .flags = KGSLPT_MEM_FLAG_VBO };
	long r;

	for (unsigned i = 0; i < sizeof(first) / sizeof(first[0]); i++) {
		r = tu_prop(t, first[i].type, first[i].size);
		TU_OK(t, r == 0);
	}
	tu_memtype(t, 1u << 28);			/* has_set_iova */
	tu_memtype(t, (1u << 31) | (3u << 26));		/* has_cached_coherent_memory */
	/* kgsl_is_virtual_bo_supported(): the first call says no, so the others are never made */
	r = tu_ioctl(t, KGSLPT_IOCTL_GPUOBJ_ALLOC, &vbo, sizeof(vbo));
	CHECK(r == -EINVAL || (!t->strict && r < 0));
	r = tu_prop(t, 0x2C, 8);
	TU_OK(t, r == 0);
}

static void tu_queue(struct tu *t)
{
	struct kgslpt_drawctxt_create c = { .flags = 0x1 | 0x2 | 0x10 };	/* SAVE_GMEM, NO_GMEM_ALLOC, PREAMBLE */

	if (tu_ioctl(t, KGSLPT_IOCTL_DRAWCTXT_CREATE, &c, sizeof(c)) == 0)
		t->ctx = c.drawctxt_id;
	TU_OK(t, t->ctx == 70);
}

static struct tu_bo *tu_bo(struct tu *t, uint64_t size, uint32_t flags)
{
	struct kgslpt_gpumem_alloc_id a = { .size = size, .flags = flags };
	long r = tu_ioctl(t, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, &a, sizeof(a));

	TU_OK(t, r == 0);
	if (r)
		return NULL;
	CHECK(a.id && a.mmapsize >= size);
	t->bo[t->nbo] = (struct tu_bo){ .id = a.id, .size = a.mmapsize, .iova = a.gpuaddr, .shared_fd = -1 };
	return &t->bo[t->nbo++];
}

/* kgsl_bo_init_dmabuf(). When the INFO after it fails Turnip forgets the object; here it is kept for the end */
static struct tu_bo *tu_import(struct tu *t, int fd)
{
	struct kgslpt_gpuobj_import i = { .priv = t->e->base + T_VAL, .priv_len = 4, .type = KGSLPT_USER_MEM_TYPE_DMABUF };
	struct kgslpt_gpuobj_info info = { 0 };
	long r;

	memcpy(t->e->mem + T_VAL, &fd, 4);
	r = tu_ioctl(t, KGSLPT_IOCTL_GPUOBJ_IMPORT, &i, sizeof(i));
	CHECK(memcmp(t->e->mem + T_VAL, &fd, 4) == 0 && i.priv == t->e->base + T_VAL);
	TU_OK(t, r == 0);
	if (r)
		return NULL;
	CHECK(t->ph.obj[ph_obj(&t->ph, i.id)].import_fd == 100 + fd);
	info.id = i.id;
	r = tu_ioctl(t, KGSLPT_IOCTL_GPUOBJ_INFO, &info, sizeof(info));
	TU_OK(t, r == 0 && info.size == 1 << 20 && info.gpuaddr);
	t->bo[t->nbo] = (struct tu_bo){ .id = i.id, .size = info.size, .iova = info.gpuaddr, .shared_fd = fd };
	return &t->bo[t->nbo++];
}

enum tu_wait { W_NONE, W_TS, W_FD };

/* kgsl_queue_submit(): ncmds IBs in bo, one merged wait or none, a profiling object or none */
static long tu_submit(struct tu *t, struct tu_bo *bo, uint32_t ncmds, enum tu_wait w, uint32_t arg, int profile)
{
	struct env *e = t->e;
	struct kgslpt_command_syncpoint sync = { 0 };
	struct kgslpt_syncpoint_timestamp ts = { .context_id = t->ctx, .timestamp = arg };
	struct kgslpt_gpu_command req = {
		.flags = KGSLPT_CMDBATCH_SUBMIT_IB_LIST,
		.cmdlist = e->base + T_CMDS, .cmdsize = sizeof(struct kgslpt_command_object), .numcmds = ncmds,
		.synclist = e->base + T_SYNC, .syncsize = sizeof(sync), .numsyncs = w != W_NONE,
		.context_id = t->ctx,
	}, was;
	uint64_t iovas = 0;
	int before = t->ph.nsubmit;
	long r;

	if (!bo || !t->ctx)
		return -ENODEV;
	for (uint32_t i = 0; i < ncmds; i++) {
		struct kgslpt_command_object c = { .gpuaddr = bo->iova + 64 * i, .size = 64, .flags = KGSLPT_CMDLIST_IB, .id = bo->id };

		memcpy(e->mem + T_CMDS + i * sizeof(c), &c, sizeof(c));
		iovas += c.gpuaddr;
	}
	if (w == W_TS) {
		sync = (struct kgslpt_command_syncpoint){ .type = KGSLPT_SYNCPOINT_TIMESTAMP, .priv = e->base + T_TS, .size = 8 };
		memcpy(e->mem + T_TS, &ts, sizeof(ts));
	} else if (w == W_FD) {
		sync = (struct kgslpt_command_syncpoint){ .type = KGSLPT_SYNCPOINT_FENCE, .priv = e->base + T_FN, .size = 4 };
		memcpy(e->mem + T_FN, &arg, 4);
	}
	memcpy(e->mem + T_SYNC, &sync, sizeof(sync));
	if (profile) {
		struct kgslpt_command_object o = { .offset = 128, .gpuaddr = bo->iova, .size = 40, .id = bo->id,
						   .flags = KGSLPT_OBJLIST_MEMOBJ | KGSLPT_OBJLIST_PROFILE };

		memcpy(e->mem + T_OBJS, &o, sizeof(o));
		req.flags |= KGSLPT_CMDBATCH_PROFILING;
		req.objlist = e->base + T_OBJS;
		req.objsize = sizeof(o);
		req.numobjs = 1;
	}
	was = req;
	r = tu_ioctl(t, KGSLPT_IOCTL_GPU_COMMAND, &req, sizeof(req));
	CHECK(t->ph.nsubmit - before <= 1);			/* never twice */
	if (r == 0) {
		const struct phone *p = &t->ph;
		int over = w == W_FD && (arg == G_OVER || arg == G_OVER_TOK);

		CHECK(p->nsubmit == before + 1 && p->gc.numcmds == ncmds && p->cmd_ids == iovas);
		CHECK(p->gc.numsyncs == (w != W_NONE && !over) && p->gc.numobjs == (uint32_t)profile);
		if (w == W_TS)
			CHECK(p->sync_type[0] == KGSLPT_SYNCPOINT_TIMESTAMP && p->sync_a[0] == t->ctx && p->sync_b[0] == arg);
		if (w == W_FD && !over)
			CHECK(p->sync_type[0] == KGSLPT_SYNCPOINT_FENCE && p->sync_a[0] == 100 + arg && e->fd_kind == KP_FD_SYNC);
		if (profile)
			CHECK(p->objflags == (KGSLPT_OBJLIST_MEMOBJ | KGSLPT_OBJLIST_PROFILE));
		CHECK(req.timestamp == p->ts[ph_ctx(&t->ph, t->ctx)]);
		was.timestamp = req.timestamp;
		CHECK(memcmp(&was, &req, sizeof(req)) == 0);	/* all else comes back as it went in */
		t->fence = req.timestamp;
		t->fence_ok = 1;
		t->nsubmit++;
	} else {
		CHECK(memcmp(&was, &req, sizeof(req)) == 0);
	}
	TU_OK(t, r == 0);
	return r;
}

/* timestamp_to_fd() */
static int tu_fence_fd(struct tu *t)
{
	struct kgslpt_timestamp_event ev = { .type = KGSLPT_TIMESTAMP_EVENT_FENCE, .timestamp = t->fence, .context_id = t->ctx,
					     .priv = t->e->base + T_VAL, .len = 4 };
	int fd = -2;
	long r;

	if (!t->fence_ok)
		return -1;
	memcpy(t->e->mem + T_VAL, &fd, 4);
	r = tu_ioctl(t, KGSLPT_IOCTL_TIMESTAMP_EVENT, &ev, sizeof(ev));
	CHECK(ev.priv == t->e->base + T_VAL && ev.len == 4);
	TU_OK(t, r == 0);
	if (r)
		return -1;
	memcpy(&fd, t->e->mem + T_VAL, 4);
	CHECK(fd >= 30 && fd < 60 && t->e->hfd[fd - 30] == H_GUEST);
	return fd;
}

/* close() of a fence: the kernel glue's release closes the host fd */
static void tu_close(struct tu *t, int fd)
{
	if (fd >= 0) {
		CHECK(t->e->hfd[fd - 30] == H_GUEST);
		t->e->hfd[fd - 30] = H_CLOSED;
	}
}

static void tu_wait(struct tu *t, uint32_t ms)
{
	struct kgslpt_waittimestamp_ctxtid w = { .context_id = t->ctx, .timestamp = t->fence, .timeout = ms };
	long r;

	if (!t->fence_ok)
		return;
	r = tu_ioctl(t, KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID, &w, sizeof(w));
	TU_OK(t, r == 0 && t->ph.wait_ts == t->fence && t->ph.wait_ms == ms);
}

/*
 * One Vulkan program: load, device, memory of each kind, an imported buffer, submissions with
 * each kind of wait, a fence as an fd and back, everything freed.
 */
static void tu_program(struct tu *t)
{
	struct env *e = t->e;
	struct tu_bo *cs, *img;
	uint32_t type;
	int fd;
	long r;

	tu_load(t);
	tu_queue(t);
	cs = tu_bo(t, 1 << 20, 0);					/* write-combined */
	tu_bo(t, 100, 3u << 26);					/* cached */
	tu_bo(t, 65536, (3u << 26) | (1u << 31));			/* cached, coherent */
	tu_bo(t, 4096, 1u << 24);					/* GPU read only */
	tu_bo(t, 4096, 1u << 28);					/* replayable: the CPU's address */
	img = tu_import(t, G_DMABUF);

	tu_submit(t, cs, 1, W_NONE, 0, 0);
	if (t->fence_ok)
		tu_submit(t, cs, 3, W_TS, t->fence, 0);
	fd = tu_fence_fd(t);
	if (fd >= 0) {
		tu_submit(t, cs, 2, W_FD, (uint32_t)fd, 0);
		tu_close(t, fd);
	}
	tu_submit(t, img ? img : cs, 1, W_FD, G_OVER, 0);		/* a fence of another driver, signaled by now */
	tu_submit(t, cs, 1, W_FD, G_OVER_TOK, 0);
	tu_submit(t, cs, 300, W_FD, 6, 1);				/* a big frame, traced */
	tu_submit(t, cs, 3584, W_TS, t->fence, 1);			/* the most the table takes */
	tu_wait(t, 1000);
	tu_wait(t, 0xffffffffu);
	/* kgsl_device_check_status(): the context id goes in, the status comes out */
	type = t->ctx;
	memcpy(e->mem + T_VAL, &type, 4);
	r = tu_prop(t, 0x09, 4);
	TU_OK(t, r == 0);

	/* the end: every object goes with GPUMEM_FREE_ID, the imported one too */
	for (int i = 0; i < t->nbo; i++)
		tu_free(t, KGSLPT_IOCTL_GPUMEM_FREE_ID, t->bo[i].id);
	if (t->ctx)
		tu_free(t, KGSLPT_IOCTL_DRAWCTXT_DESTROY, t->ctx);
}

static void tu_start(struct tu *t, struct env *e, int strict)
{
	env_reset(e);
	memset(t, 0, sizeof(*t));
	t->e = e;
	t->strict = strict;
	e->priv = &t->ph;
	e->fn = ph_host;
	e->fd_hooks = 1;
	e->q_on = 1;
}

/* the books agree: nothing alive on the phone but what an undo that failed left there, and nothing in the quota */
static void tu_end(struct tu *t)
{
	struct env *e = t->e;
	struct phone *p = &t->ph;
	int lost = (int)e->st->rollback_fail;

	clean(e);
	CHECK(e->bad_ptr_seen == 0);
	CHECK(p->nobj + p->nctx <= lost);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0 && e->q_ctx == 0);
	CHECK(p->stray <= 1);			/* the repeated free whose first answer got lost */
	for (int i = 0; i < 64; i++)
		CHECK(e->hfd[i] == H_CLOSED);
}

static long g_tu_n[7];	/* how many allocations, copies in, copies out, host calls, fds in, out, reservations a run makes */

static void c_tu_replay(void)
{
	struct env *e = env_new_sz(T_MEMSZ);
	struct tu t;

	tu_start(&t, e, 1);
	/* far away, but counted: how often each can be made to fail */
	e->inj_alloc = e->inj_from = e->inj_to = e->inj_host = e->inj_fdin = e->inj_res = e->inj_q = 1000000;
	tu_program(&t);
	tu_end(&t);
	CHECK(t.ph.stray == 0 && t.nbo == 6 && t.nsubmit == 7 && t.ph.nsubmit == 7);
	CHECK(e->st->sync_drop == 2 && e->st->fd_err == 0 && e->st->host_err == 0);
	CHECK(e->st->einval == 1 && e->st->unknown == 0 && e->st->mismatch == 0);	/* only the VBO */
	CHECK(e->st->calls == e->st->ok + 1);
	CHECK(e->st->bounce_max <= KP_BOUNCE_MAX && e->st->bounce_max > 3584 * 32);
	g_tu_n[0] = e->n_alloc;
	g_tu_n[1] = e->n_from;
	g_tu_n[2] = e->n_to;
	g_tu_n[3] = e->n_host;
	g_tu_n[4] = e->n_fdin;
	g_tu_n[5] = e->n_res;
	g_tu_n[6] = e->n_q;
	env_free(e);
}

/* the same program with the Nth of each kind of step failing, for every N there is; and with two failures in a row */
static void c_tu_failures(void)
{
	struct env *e = env_new_sz(T_MEMSZ);
	struct tu t;

	if (!g_tu_n[0])
		c_tu_replay();
	for (int kind = 0; kind < 7; kind++) {
		CHECK(g_tu_n[kind] > 0);
		for (long n = 1; n <= g_tu_n[kind]; n++) {
			for (int next = 0; next < 2; next++) {
				long *at[7] = { &e->inj_alloc, &e->inj_from, &e->inj_to, &e->inj_host, &e->inj_fdin,
						&e->inj_res, &e->inj_q };

				tu_start(&t, e, 0);
				*at[kind] = n;
				if (next)	/* an undo is a host call: let one fail right after a copy-out did */
					e->inj_host = n + kind + 1;
				tu_program(&t);
				tu_end(&t);
			}
		}
	}
	/* a copy-out that fails and the undo of it: the host call right after the one it belongs to */
	for (long n = 1; n <= g_tu_n[2]; n++) {
		for (long h = 1; h <= g_tu_n[3]; h++) {
			tu_start(&t, e, 0);
			e->inj_to = n;
			e->inj_host = h;
			tu_program(&t);
			tu_end(&t);
		}
	}
	env_free(e);
}

/* ------------------------------------------------------------ rule by rule */

static void lists_reset(struct env *e)
{
	env_reset(e);
	e->fd_hooks = 1;
}

static struct env *lists_env(void)
{
	struct env *e = env_new_sz(T_MEMSZ);

	lists_reset(e);
	return e;
}

/* a submission that never gets to the host */
#define submit_bad(e, g, want) submit_bad_at(__LINE__, e, g, want)
static void submit_bad_at(int line, struct env *e, const struct kgslpt_gpu_command *g, long want)
{
	int calls = e->host_calls;

	memcpy(e->mem, g, sizeof(*g));
	if (call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) != want)
		die(line, "submission not refused, or not with this error");
	CHECK(e->host_calls == calls && memcmp(e->mem, g, sizeof(*g)) == 0);
	clean(e);
}

static void put_submit(struct env *e, uint32_t ncmds, uint32_t nobjs, uint32_t nsyncs, struct kgslpt_gpu_command *g)
{
	*g = gc_of(e, ncmds, nobjs, nsyncs);
	put_cmds(e, L_CMDS, ncmds < 32 ? ncmds : 32, KGSLPT_CMDLIST_IB);
	put_cmds(e, L_OBJS, nobjs < 32 ? nobjs : 32, KGSLPT_OBJLIST_MEMOBJ);
	for (uint32_t i = 0; i < nsyncs && i < 32; i++)
		put_sync(e, i, KGSLPT_SYNCPOINT_TIMESTAMP, 77, 4000 + i);
	memcpy(e->mem, g, sizeof(*g));
}

static void c_submit_lists(void)
{
	struct env *e = lists_env();
	struct kgslpt_gpu_command g, b;
	/* everything but the two flags: MARKER, CTX_SWITCH, KTIME, END_OF_FRAME, SYNC, PWR_CONSTRAINT, SPARSE, RECURRING, high bits */
	static const uint64_t bad_flags[] = { 0x1, 0x2, 0x8, 0x20, 0x40, 0x100, 0x400, 0x800, 0x1000, 0x100000, 0x200000,
					      1ull << 31, 1ull << 32, 1ull << 63 };
	static const uint32_t bad_cmd[] = { 0, 2, 3, 4, 5, 8, 0x10, 0x80000001u };
	static const uint32_t bad_obj[] = { 0, 1, 9, 0x20, 0x88 };

	/* no wait, no objects: the host gets no pointer for the empty lists, the guest keeps its own */
	put_submit(e, 1, 0, 0, &g);
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
	memcpy(&b, e->hc[0].top, sizeof(b));
	CHECK(b.synclist == 0 && b.numsyncs == 0 && b.objlist == 0 && b.cmdlist != g.cmdlist);
	GET(e, b);
	CHECK(b.synclist == g.synclist && b.timestamp == 4711);
	CHECK(e->st->bounce_max == 32 && e->bad_ptr_seen == 0);
	clean(e);

	/* a guest that leaves a wild pointer next to a count of 0 is fine, and the host does not see it */
	lists_reset(e);
	put_submit(e, 1, 0, 0, &g);
	g.objlist = 0xdeadbeef000ull;
	g.objsize = 7;
	PUT(e, g);
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
	memcpy(&b, e->hc[0].top, sizeof(b));
	CHECK(b.objlist == 0 && e->bad_ptr_seen == 0);
	GET(e, b);
	CHECK(b.objlist == g.objlist && b.objsize == 7);
	clean(e);

	/* tagged pointers, all levels */
	lists_reset(e);
	put_submit(e, 2, 1, 1, &g);
	g.cmdlist |= TAG;
	g.objlist |= TAG;
	g.synclist |= TAG;
	PUT(e, g);
	{
		struct kgslpt_command_syncpoint sp;

		memcpy(&sp, e->mem + L_SYNCS, sizeof(sp));
		sp.priv |= TAG;
		memcpy(e->mem + L_SYNCS, &sp, sizeof(sp));
	}
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base | TAG) == 0);
	GET(e, b);
	CHECK(b.cmdlist == g.cmdlist && b.objlist == g.objlist && b.synclist == g.synclist && e->bad_ptr_seen == 0);
	clean(e);

	/* counts: the most of each together pass, one more of any does not */
	lists_reset(e);
	{
		struct kgslpt_command_object o = { .flags = KGSLPT_CMDLIST_IB, .id = 1, .size = 4 };

		g = gc_of(e, 3584, 256, 32);
		g.cmdlist = e->base + 32768;
		g.objlist = e->base + 8192;
		for (int i = 0; i < 3585; i++)
			memcpy(e->mem + 32768 + i * 32, &o, 32);
		put_cmds(e, 8192, 257, KGSLPT_OBJLIST_MEMOBJ);
		for (uint32_t i = 0; i < 32; i++)
			put_sync(e, i, KGSLPT_SYNCPOINT_FENCE, i, 0);
		PUT(e, g);
		CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
		CHECK(e->st->bounce_max == 3584 * 32 + 256 * 32 + 32 * 40 && e->fd_in_calls == 32 && e->fd_put_calls == 32);
		CHECK(e->bad_ptr_seen == 0);
		clean(e);
		b = g;					/* the lists are still there, and good */
		b.numcmds = 3585;
		submit_bad(e, &b, -EINVAL);
		b = g;
		b.numobjs = 257;
		submit_bad(e, &b, -EINVAL);
		b = g;
		b.numsyncs = 33;
		submit_bad(e, &b, -EINVAL);
		CHECK(e->fd_in_calls == 32);		/* found before any of the 33 is looked at */
	}

	/* the shapes that are refused */
	lists_reset(e);
	put_submit(e, 1, 1, 1, &g);
#define BAD(stmt, err) do { b = g; stmt; submit_bad(e, &b, err); } while (0)
	BAD(b.numcmds = 0, -EINVAL);			/* a marker, or only sync points */
	BAD(b.numcmds = 0xffffffffu, -EINVAL);
	BAD(b.numcmds = 1u << 27, -EINVAL);		/* times 32 is 0 in 32 bits */
	BAD(b.numobjs = 1u << 27, -EINVAL);
	BAD(b.numsyncs = 33, -EINVAL);
	BAD(b.numsyncs = 0x80000000u, -EINVAL);
	BAD(b.cmdsize = 0, -EINVAL);
	BAD(b.cmdsize = 24, -EINVAL);
	BAD(b.cmdsize = 40, -EINVAL);
	BAD(b.objsize = 31, -EINVAL);
	BAD(b.syncsize = 16, -EINVAL);
	BAD(b.cmdlist = 0, -EFAULT);
	BAD(b.objlist = 0, -EFAULT);
	BAD(b.synclist = 0, -EFAULT);
	BAD(b.cmdlist = 0x10, -EFAULT);
	BAD(b.objlist = e->base + e->memsz - 16, -EFAULT);
	BAD(b.synclist = ~0ull - 8, -EFAULT);
	for (unsigned i = 0; i < sizeof(bad_flags) / sizeof(bad_flags[0]); i++)
		if (bad_flags[i] != 0x8 || g_tab == &kp_g2_table)	/* kgslpt_qcom_cases.h */
			BAD(b.flags |= bad_flags[i], -EINVAL);
	for (unsigned i = 0; i < sizeof(bad_cmd) / sizeof(bad_cmd[0]); i++) {
		put_cmds(e, L_CMDS, 1, bad_cmd[i]);
		BAD((void)0, -EINVAL);
	}
	put_cmds(e, L_CMDS, 1, KGSLPT_CMDLIST_IB);
	clean(e);
	e->nblk = 0;	/* the harness's own table of blocks: room for the rest */
	for (unsigned i = 0; i < sizeof(bad_obj) / sizeof(bad_obj[0]); i++) {
		put_cmds(e, L_OBJS, 1, bad_obj[i]);
		BAD((void)0, -EINVAL);
	}
#undef BAD
	put_cmds(e, L_OBJS, 1, KGSLPT_OBJLIST_MEMOBJ);
	PUT(e, g);
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);		/* and as it was it works */
	clean(e);
	env_free(e);
}

static void c_submit_syncpoints(void)
{
	struct env *e = lists_env();
	struct kgslpt_gpu_command g, b;
	struct kgslpt_command_syncpoint sp;

	/* all combinations of waited-for and not, four in a row: the host gets the rest, in order */
	for (int mask = 0; mask < 16; mask++) {
		uint32_t left = 0;

		for (int tok = 0; tok < 2; tok++) {
			lists_reset(e);
			put_submit(e, 1, 0, 4, &g);
			left = 0;
			for (int i = 0; i < 4; i++)
				put_sync(e, i, KGSLPT_SYNCPOINT_FENCE, mask & (1 << i) ? (uint32_t)G_OVER + tok : 10u + i, 0);
			struct phone ph = { .ctx = { 77 }, .obj = { { .id = 1 } } };

			e->priv = &ph;
			e->fn = ph_host;
			CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
			for (int i = 0; i < 4; i++)
				if (!(mask & (1 << i)))
					CHECK(ph.sync_a[left++] == 110u + i);
			CHECK(ph.gc.numsyncs == left && (left != 0) == (ph.gc.synclist != 0));
			CHECK(e->st->sync_drop == 4 - left && e->fd_put_calls == (int)(tok ? 4 : left));
			GET(e, b);
			CHECK(b.numsyncs == 4 && b.synclist == g.synclist);
			clean(e);
		}
	}

	/* a timestamp keeps its place behind a fence that is gone */
	lists_reset(e);
	{
		struct phone ph = { .ctx = { 77, 78 }, .obj = { { .id = 1 } } };

		put_submit(e, 1, 0, 3, &g);
		put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, G_OVER, 0);
		put_sync(e, 1, KGSLPT_SYNCPOINT_TIMESTAMP, 78, 123456);
		put_sync(e, 2, KGSLPT_SYNCPOINT_FENCE, 12, 0);
		e->priv = &ph;
		e->fn = ph_host;
		CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
		CHECK(ph.gc.numsyncs == 2 && ph.sync_type[0] == KGSLPT_SYNCPOINT_TIMESTAMP && ph.sync_a[0] == 78 &&
		      ph.sync_b[0] == 123456 && ph.sync_type[1] == KGSLPT_SYNCPOINT_FENCE && ph.sync_a[1] == 112);
		clean(e);
	}

	/* each bad one behind two good fences: both references go back, and the host is not called */
	static const struct { uint32_t type; uint64_t size; int priv; int fd; long err; } bad[] = {
		{ KGSLPT_SYNCPOINT_TIMELINE, 16, 1, 0, -EINVAL }, { 3, 4, 1, 0, -EINVAL }, { 0xffffffffu, 8, 1, 0, -EINVAL },
		{ KGSLPT_SYNCPOINT_FENCE, 8, 1, 7, -EINVAL }, { KGSLPT_SYNCPOINT_FENCE, 0, 1, 7, -EINVAL },
		{ KGSLPT_SYNCPOINT_FENCE, (1ull << 32) + 4, 1, 7, -EINVAL },
		{ KGSLPT_SYNCPOINT_TIMESTAMP, 4, 1, 0, -EINVAL }, { KGSLPT_SYNCPOINT_TIMESTAMP, 16, 1, 0, -EINVAL },
		{ KGSLPT_SYNCPOINT_FENCE, 4, 0, 7, -EFAULT }, { KGSLPT_SYNCPOINT_FENCE, 4, 2, 7, -EFAULT },
		{ KGSLPT_SYNCPOINT_FENCE, 4, 1, -1, -EINVAL }, { KGSLPT_SYNCPOINT_FENCE, 4, 1, -100, -EINVAL },
		{ KGSLPT_SYNCPOINT_FENCE, 4, 1, G_BAD, -EBADF }, { KGSLPT_SYNCPOINT_FENCE, 4, 1, G_NEG, -EINVAL },
	};
	for (unsigned i = 0; i < sizeof(bad) / sizeof(bad[0]); i++) {
		lists_reset(e);
		put_submit(e, 1, 0, 3, &g);
		put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, 10, 0);
		put_sync(e, 1, KGSLPT_SYNCPOINT_FENCE, 11, 0);
		put_sync(e, 2, KGSLPT_SYNCPOINT_FENCE, (uint32_t)bad[i].fd, 0);
		sp = (struct kgslpt_command_syncpoint){ .type = bad[i].type, .size = bad[i].size,
			.priv = bad[i].priv == 0 ? 0 : bad[i].priv == 2 ? 0x30 : e->base + L_PAY + 16 };
		memcpy(e->mem + L_SYNCS + 48, &sp, sizeof(sp));
		submit_bad(e, &g, bad[i].err);
		CHECK(e->fd_put_calls >= 2);
	}

	/* no fd hooks (a kernel without fences): a fence is refused, a timestamp is not */
	env_reset(e);
	put_submit(e, 1, 0, 1, &g);
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == 0);
	env_reset(e);
	put_submit(e, 1, 0, 1, &g);
	put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, 5, 0);
	submit_bad(e, &g, -EINVAL);

	/* a wait inside the hook that a signal ends: its errno, nothing held, nothing submitted */
	lists_reset(e);
	put_submit(e, 1, 0, 1, &g);
	put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, 5, 0);
	e->fd_in_err = -512;					/* -ERESTARTSYS */
	submit_bad(e, &g, -512);
	CHECK(e->st->fd_err == 1 && log_has(e, KP_L_FD, KGSLPT_IOCTL_GPU_COMMAND));
	env_free(e);
}

/* the host has taken it and the guest cannot be told: -EFAULT once, no second submission, no undo */
static void c_submit_no_rollback(void)
{
	struct env *e = lists_env();

	put_sane(e, rule_of(KGSLPT_IOCTL_GPU_COMMAND));
	e->inj_to = 1;
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == -EFAULT);
	CHECK(e->host_calls == 1 && e->st->efault_post == 1 && e->st->rollback == 0 && e->st->rollback_fail == 0);
	CHECK(log_has(e, KP_L_EFAULT_POST, KGSLPT_IOCTL_GPU_COMMAND));
	CHECK(e->fd_put_calls == 2);
	clean(e);
	/* and an interrupted host call is the guest's to repeat, not ours */
	lists_reset(e);
	put_sane(e, rule_of(KGSLPT_IOCTL_GPU_COMMAND));
	e->force_mask = 1;
	e->force[0] = -EINTR;
	CHECK(call(e, KGSLPT_IOCTL_GPU_COMMAND, e->base) == -EINTR);
	CHECK(e->host_calls == 1 && e->copy_to_calls == 0);
	clean(e);
	env_free(e);
}

static void c_import_policy(void)
{
	struct env *e = lists_env();
	const struct kp_rule *r = rule_of(KGSLPT_IOCTL_GPUOBJ_IMPORT);
	struct kgslpt_gpuobj_import g, b;
	int fd;

	put_sane(e, r);
	GET(e, g);
	CHECK(call(e, r->cmd, e->base) == 0);
	GET(e, b);
	memcpy(&fd, e->mem + BUF, 4);
	CHECK(b.id == 11 && b.priv == g.priv && fd == G_DMABUF && e->fd_kind == KP_FD_DMABUF);
	CHECK(e->copy_to_calls == 1);				/* the struct; what priv points to is never written */
	clean(e);

#define BAD(stmt, err) do { lists_reset(e); put_sane(e, r); b = g; stmt; PUT(e, b); \
		CHECK(call(e, r->cmd, e->base) == (err)); CHECK(e->host_calls == 0); clean(e); } while (0)
	BAD(b.type = 0, -EINVAL);				/* PMEM, ASHMEM, USERPTR, and up */
	BAD(b.type = 1, -EINVAL);
	BAD(b.type = 2, -EINVAL);
	BAD(b.type = 4, -EINVAL);
	BAD(b.type = 0x80000003u, -EINVAL);
	BAD(b.priv_len = 0, -EINVAL);
	BAD(b.priv_len = 8, -EINVAL);
	BAD(b.priv_len = (1ull << 32) + 4, -EINVAL);
	BAD(b.priv = 0, -EFAULT);
	BAD(b.priv = 0x40, -EFAULT);
	BAD(b.flags = 1u << 3, -EINVAL);			/* secure */
	BAD(b.flags = 1u << 28, -EINVAL);
	BAD(b.flags = 1ull << 34, -EINVAL);
	BAD(fd = -1; memcpy(e->mem + BUF, &fd, 4), -EINVAL);
	BAD(fd = G_BAD; memcpy(e->mem + BUF, &fd, 4), -EBADF);
	BAD(fd = G_OVER; memcpy(e->mem + BUF, &fd, 4), -EINVAL);	/* "already over" means nothing for a buffer */
	BAD(fd = G_OVER_TOK; memcpy(e->mem + BUF, &fd, 4), -EINVAL);
	BAD(fd = G_NEG; memcpy(e->mem + BUF, &fd, 4), -EINVAL);
#undef BAD

	/* accounting: a slot and no bytes, refused when there is no slot, given back by either free */
	for (int how = 0; how < 2; how++) {
		struct kgslpt_gpumem_free_id f1 = { .id = 11 };
		struct kgslpt_gpuobj_free f2 = { .id = 11 };

		lists_reset(e);
		e->q_on = 1;
		e->q_cap_obj = 1;
		e->q_cap_bytes = 0;
		put_sane(e, r);
		CHECK(call(e, r->cmd, e->base) == 0);
		CHECK(e->q_nobj == 1 && e->q_bytes == 0);
		put_sane(e, r);
		CHECK(call(e, r->cmd, e->base) == -ENOMEM);
		CHECK(e->host_calls == 1 && e->st->refused == 1);
		if (how)
			PUT(e, f2);
		else
			PUT(e, f1);
		CHECK(call(e, how ? KGSLPT_IOCTL_GPUOBJ_FREE : KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == 0);
		CHECK(e->q_nobj == 0 && e->q_bytes == 0);
		clean(e);
	}
	env_free(e);
}

static void c_fence_out(void)
{
	struct env *e = lists_env();
	const struct kp_rule *r = rule_of(KGSLPT_IOCTL_TIMESTAMP_EVENT);
	struct kgslpt_timestamp_event g, b;
	int fd;

	put_sane(e, r);
	GET(e, g);
	CHECK(call(e, r->cmd, e->base) == 0);
	memcpy(&fd, e->mem + BUF, 4);
	CHECK(fd == 30 && e->hfd[0] == H_GUEST && e->commit_calls == 1 && e->fd_kind == KP_FD_SYNC);
	CHECK(memcmp(e->mem, &g, sizeof(g)) == 0 && untouched(e, BUF + 4, 64) && e->copy_from_calls == 1);
	clean(e);

	/* each way to lose it closes the host's fd: the number cannot be written, the struct cannot, there is no number */
	for (int k = 0; k < 3; k++) {
		lists_reset(e);
		put_sane(e, r);
		if (k < 2)
			e->inj_to = k + 1;
		else
			e->res_fail_at = 1;
		CHECK(call(e, r->cmd, e->base) == (k < 2 ? -EFAULT : -ENOMEM));
		CHECK(e->host_calls == 1 && e->commit_calls == 0 && e->abort_calls == (k < 2) && e->hfd[0] == H_CLOSED);
		CHECK(e->st->efault_post == (k < 2) && e->st->fd_err == (k == 2) && e->st->rollback_fail == 0);
		clean(e);
	}
	/* the host fails, or makes none and says yes */
	lists_reset(e);
	put_sane(e, r);
	e->inj_host = 1;
	CHECK(call(e, r->cmd, e->base) == -EIO);
	CHECK(e->res_calls == 0 && untouched(e, BUF, 64));
	clean(e);
	lists_reset(e);
	put_sane(e, r);
	e->fn = host_fdout_lazy;
	CHECK(call(e, r->cmd, e->base) == -EIO);
	CHECK(e->res_calls == 0 && untouched(e, BUF, 64));
	clean(e);

#define BAD(stmt, err) do { lists_reset(e); put_sane(e, r); b = g; stmt; PUT(e, b); \
		CHECK(call(e, r->cmd, e->base) == (err)); CHECK(e->host_calls == 0); clean(e); } while (0)
	BAD(b.type = 1, -EINVAL);
	BAD(b.type = 0, -EINVAL);
	BAD(b.type = 3, -EINVAL);
	BAD(b.len = 0, -EINVAL);
	BAD(b.len = 8, -EINVAL);
	BAD(b.priv = 0, -EFAULT);
#undef BAD
	/* a bad address is found only when the fence is there: closed again */
	lists_reset(e);
	put_sane(e, r);
	b = g;
	b.priv = 0x40;
	PUT(e, b);
	CHECK(call(e, r->cmd, e->base) == -EFAULT);
	CHECK(e->host_calls == 1 && e->abort_calls == 1);
	clean(e);
	env_reset(e);						/* no hooks */
	put_sane(e, r);
	CHECK(call(e, r->cmd, e->base) == -EINVAL);
	CHECK(e->host_calls == 0);
	clean(e);
	env_free(e);
}

static void c_obj_alloc_free(void)
{
	struct env *e = lists_env();
	const struct kp_rule *r = rule_of(KGSLPT_IOCTL_GPUOBJ_ALLOC);
	struct kgslpt_gpuobj_alloc g = { .size = 5000, .flags = 3u << 26 }, b;
	struct kgslpt_gpuobj_free f = { .id = 10, .priv = 0x1234, .type = 5, .len = 6 }, seen;
	static const uint64_t bad_flags[] = { 1ull << 3, 1ull << 5, 1ull << 29, 1ull << 30, 1ull << 32, 1ull << 33, 1ull << 34,
					      1ull << 35, 1ull << 36, 1ull << 63, 255u << 8, 21u << 8 /* kgslpt_qcom_cases.h */ };

	e->q_on = 1;
	b = g;
	b.metadata = 0x5555;					/* length 0: nothing to read, and not the host's to know */
	b.id = 99;
	b.mmapsize = 99;
	PUT(e, b);
	CHECK(call(e, r->cmd, e->base) == 0);
	memcpy(&b, e->hc[0].top, sizeof(b));
	CHECK(b.metadata == 0 && b.id == 0 && b.mmapsize == 0 && b.size == 5000);
	GET(e, b);
	CHECK(b.metadata == 0x5555 && b.id == 10);
	CHECK(e->q_nobj == 1 && e->q_bytes == 8192);		/* two pages */
	PUT(e, f);
	CHECK(call(e, KGSLPT_IOCTL_GPUOBJ_FREE, e->base) == 0);
	memcpy(&seen, e->hc[1].top, sizeof(seen));
	CHECK(seen.id == 10 && seen.priv == 0 && seen.type == 0 && seen.len == 0);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0);
	clean(e);

	lists_reset(e);
	for (unsigned i = 0; i < sizeof(bad_flags) / sizeof(bad_flags[0]); i++) {
		if (bad_flags[i] == 21u << 8 && g_tab != &kp_g2_table)
			continue;
		b = g;
		b.flags |= bad_flags[i];
		PUT(e, b);
		CHECK(call(e, r->cmd, e->base) == -EINVAL);
	}
	b = g;
	b.size = 0;
	PUT(e, b);
	CHECK(call(e, r->cmd, e->base) == -EINVAL);
	b.size = KGSLPT_MEM_MAX_SIZE + 1;
	PUT(e, b);
	CHECK(call(e, r->cmd, e->base) == -EINVAL);
	b = g;
	b.metadata = ubuf_of(e);
	b.metadata_len = 65;
	PUT(e, b);
	CHECK(call(e, r->cmd, e->base) == -EINVAL);
	f.flags = 1;						/* free on an event */
	PUT(e, f);
	CHECK(call(e, KGSLPT_IOCTL_GPUOBJ_FREE, e->base) == -EINVAL);
	CHECK(e->host_calls == 0);
	clean(e);

	/* freed is freed: the struct of FREE_ID that cannot be written back does not keep the slot */
	lists_reset(e);
	e->q_on = 1;
	put_alloc(e, MEM_CPU_WB, 4096);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID, e->base) == 0);
	put_free(e, 9);
	e->inj_to = 1;
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_FREE_ID, e->base) == -EFAULT);
	CHECK(e->q_nobj == 0 && e->q_bytes == 0 && e->q_free == 1 && e->host_calls == 2);
	clean(e);
	env_free(e);
}

static void c_sync_cache(void)
{
	struct env *e = lists_env();
	struct kgslpt_gpuobj_sync s, b;
	struct kgslpt_gpuobj_sync_obj o = { .length = 4096, .id = 9, .op = 2 };
	struct kgslpt_gpumem_sync_cache c = { .id = 9 };
	struct kgslpt_gpumem_sync_cache_bulk k, kb;
	static const uint32_t ops[] = { 1, 2, 3, 0x80000001u, 0x80000003u, 0, 4, 0x80000000u, 0x40000001u, 0xffffffffu };

	for (int i = 0; i < 10; i++) {
		c.op = ops[i];
		PUT(e, c);
		CHECK(call(e, KGSLPT_IOCTL_GPUMEM_SYNC_CACHE, e->base) == (i < 5 ? 0 : -EINVAL));
	}
	CHECK(e->host_calls == 5);
	clean(e);

	/* the most objects at once: over a page, one copy; the op of the last one counts too */
	lists_reset(e);
	s = (struct kgslpt_gpuobj_sync){ .objs = e->base + 1024, .obj_len = 24, .count = 4096 };
	for (int i = 0; i < 4097; i++)
		memcpy(e->mem + 1024 + 24 * i, &o, 24);
	PUT(e, s);
	CHECK(call(e, KGSLPT_IOCTL_GPUOBJ_SYNC, e->base) == 0);
	CHECK(e->copy_from_calls == 2 && e->copy_to_calls == 0 && e->st->bounce_max == 4096 * 24 && e->bad_ptr_seen == 0);
	clean(e);
	o.op = 4;
	memcpy(e->mem + 1024 + 24 * 4095, &o, 24);
	CHECK(call(e, KGSLPT_IOCTL_GPUOBJ_SYNC, e->base) == -EINVAL);
#define BAD(stmt) do { b = s; stmt; PUT(e, b); CHECK(call(e, KGSLPT_IOCTL_GPUOBJ_SYNC, e->base) == -EINVAL); } while (0)
	BAD(b.count = 0);
	BAD(b.count = 4097);
	BAD(b.obj_len = 16);
	BAD(b.obj_len = 0);
#undef BAD
	CHECK(e->host_calls == 1);
	clean(e);

	lists_reset(e);
	put_sane(e, rule_of(KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK));
	GET(e, k);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK, e->base) == 0);
	GET(e, kb);
	CHECK(memcmp(&k, &kb, sizeof(k)) == 0 && e->bad_ptr_seen == 0);
	kb = k;
	kb.count = 1025;
	PUT(e, kb);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK, e->base) == -EINVAL);
	kb = k;
	kb.op = 8;
	PUT(e, kb);
	CHECK(call(e, KGSLPT_IOCTL_GPUMEM_SYNC_CACHE_BULK, e->base) == -EINVAL);
	CHECK(e->host_calls == 1);
	clean(e);
	env_free(e);
}

static void c_timestamps(void)
{
	struct env *e = lists_env();
	struct kgslpt_waittimestamp_ctxtid w = { .context_id = 77, .timestamp = 5, .timeout = 0xffffffffu }, seen;
	static const long errs[] = { -ETIMEDOUT, -EINTR, -512, -EINVAL, -EDEADLK, -ENOENT };

	PUT(e, w);
	CHECK(call(e, KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID, e->base) == 0);
	memcpy(&seen, e->hc[0].top, sizeof(seen));
	CHECK(memcmp(&seen, &w, sizeof(w)) == 0 && e->copy_to_calls == 0);
	/* what the wait says is what the guest hears: Turnip tells a timeout from a signal by it */
	for (int i = 0; i < 6; i++) {
		lists_reset(e);
		PUT(e, w);
		e->force_mask = 1;
		e->force[0] = errs[i];
		CHECK(call(e, KGSLPT_IOCTL_WAITTIMESTAMP_CTXTID, e->base) == errs[i] && e->host_calls == 1);
		clean(e);
	}
	for (uint32_t type = 0; type < 6; type++) {
		struct kgslpt_readtimestamp_ctxtid t = { .context_id = 77, .type = type, .timestamp = 0xabcd }, s;

		lists_reset(e);
		PUT(e, t);
		CHECK(call(e, KGSLPT_IOCTL_READTIMESTAMP_CTXTID, e->base) == (type >= 1 && type <= 3 ? 0 : -EINVAL));
		if (e->host_calls) {
			memcpy(&s, e->hc[0].top, sizeof(s));
			CHECK(s.timestamp == 0 && s.type == type);
		}
		clean(e);
	}
	env_free(e);
}

static void c_perfcounter(void)
{
	struct env *e = lists_env();
	struct kgslpt_perfcounter_get g = { .groupid = KGSLPT_PERFCOUNTER_ALWAYSON, .offset = 1, .offset_hi = 2, .pad = 3 }, s;
	struct kgslpt_perfcounter_put p = { .groupid = KGSLPT_PERFCOUNTER_ALWAYSON };

	e->q_on = 1;
	for (int i = 0; i < 3; i++) {				/* the fake quota has two */
		PUT(e, g);
		CHECK(call(e, KGSLPT_IOCTL_PERFCOUNTER_GET, e->base) == (i < 2 ? 0 : -EBUSY));
	}
	memcpy(&s, e->hc[0].top, sizeof(s));
	CHECK(s.offset == 0 && s.offset_hi == 0 && s.pad == 0 && e->host_calls == 2 && e->q_perf == 2);
	PUT(e, p);
	CHECK(call(e, KGSLPT_IOCTL_PERFCOUNTER_PUT, e->base) == 0 && e->q_perf == 1);
	/* every other group, and another countable of this one: another app's work shows in them */
	g.countable = 1;
	PUT(e, g);
	CHECK(call(e, KGSLPT_IOCTL_PERFCOUNTER_GET, e->base) == -EACCES);
	g.countable = 0;
	for (uint32_t i = 0; i < 0x40; i++) {
		g.groupid = p.groupid = i;
		if (i == KGSLPT_PERFCOUNTER_ALWAYSON)
			continue;
		PUT(e, g);
		CHECK(call(e, KGSLPT_IOCTL_PERFCOUNTER_GET, e->base) == -EACCES);
		PUT(e, p);
		CHECK(call(e, KGSLPT_IOCTL_PERFCOUNTER_PUT, e->base) == -EACCES);
	}
	CHECK(e->host_calls == 3 && e->st->refused == 1 + 1 + 2 * 63 && e->q_perf == 1);
	clean(e);
	env_free(e);
}

/* ---- addresses stay on their side: nothing the host is given is a guest address, nor the other way round ---- */

static int g_guest_addrs;

static void scan_for_guest(struct env *e, const void *p, size_t n)
{
	for (size_t i = 0; i + 8 <= n; i += 4) {
		uint64_t v;

		memcpy(&v, (const uint8_t *)p + i, 8);
		v &= 0x00ffffffffffffffull;
		if (v >= e->base && v < e->base + e->memsz)
			g_guest_addrs++;
	}
}

static long host_scan(struct env *e, uint32_t cmd, void *top)
{
	for (int i = 0; i < e->nblk; i++)
		if (e->blks[i].live)
			/* of the struct itself the host copies what the number says (an undo is a shorter one) */
			scan_for_guest(e, e->blks[i].user, e->blks[i].user == top ? KP_IOC_SIZE(cmd) : e->blks[i].n);
	return host_default(e, cmd, top);
}

/* a word in the guest's memory that points into one of our blocks (all of the call's, freed by now) */
static int guest_has_ours(struct env *e)
{
	for (size_t i = 0; i + 8 <= e->memsz; i += 4) {
		uint64_t v;

		memcpy(&v, e->mem + i, 8);
		if (v == 0xA5A5A5A5A5A5A5A5ull)
			continue;
		for (int k = 0; k < e->nblk; k++) {
			uint64_t b = (uint64_t)(uintptr_t)e->blks[k].user;

			if (v >= b && v < b + e->blks[k].n)
				return 1;
		}
	}
	return 0;
}

static void c_no_pointer_leaks(void)
{
	struct env *e = env_new();

	g_guest_addrs = 0;
	for (uint32_t i = 0; i < kp_g2_table.n; i++) {
		const struct kp_rule *r = &kp_g2_table.r[i];

		for (int fail = 0; fail < 6; fail++) {
			env_reset(e);
			e->fd_hooks = 1;
			put_sane(e, r);
			e->fn = host_scan;
			e->inj_host = fail == 1;
			e->inj_to = fail >= 2 ? fail - 1 : 0;
			call(e, r->cmd, e->base);
			CHECK(e->host_calls >= 1 && g_guest_addrs == 0 && !guest_has_ours(e));
			clean(e);
		}
	}
	env_free(e);
}

/* ---- fuzz of the rules with lists and fds: a good call, with words of it replaced ---- */

static void c_fuzz_lists(void)
{
	struct env *e = env_new();
	uint32_t s = 0x7654321u;
	long iters = 2000000;
	const char *v = getenv("KGSLPT_FUZZ_ITERS");
	long reached = 0, good = 0;

	if (v && atol(v) > 0)
		iters = atol(v);
	iters /= 2;
	for (long it = 0; it < iters; it++) {
		const struct kp_rule *r = &kp_g2_table.r[xs(&s) % kp_g2_table.n];
		uint64_t before[8], after[8];
		int n = xs(&s) % 4, was_free;
		long ret;

		env_reset(e);
		e->fd_hooks = 1;
		e->q_on = xs(&s) & 1;
		e->q_cap_obj = 1 + xs(&s) % 2;
		put_sane(e, r);
		while (n--) {
			static const uint32_t at[] = { 0, BUF, L_CMDS, L_OBJS, L_SYNCS, L_PAY };
			uint32_t off = at[xs(&s) % 6], w = xs(&s);
			uint64_t x;

			off += 4 * (xs(&s) % (off == 0 ? (r->size + 3) / 4 : 18));
			switch (xs(&s) % 9) {
			case 0: x = 0; break;
			case 1: x = w % 80; break;		/* a small count, an fd, a type */
			case 2: x = w; break;
			case 3: x = fuzz_u64(&s); break;
			case 4: x = e->base + w % MEMSZ; break;	/* a pointer, aligned or not */
			case 5: x = (e->base + L_PAY + w % 64) | TAG; break;
			case 6: x = 1ull << (w % 64); break;
			case 7: x = ~0ull << (w % 33); break;
			default: x = e->base + MEMSZ - w % 32; break;
			}
			if (off + 8 <= MEMSZ)
				memcpy(e->mem + off, &x, w & 0x100 ? 4 : 8);
		}
		switch (xs(&s) % 16) {
		case 0: e->inj_alloc = 1 + xs(&s) % 4; break;
		case 1: e->inj_from = 1 + xs(&s) % 7; break;
		case 2: e->inj_to = 1 + xs(&s) % 2; break;
		case 3: e->inj_host = 1 + xs(&s) % 2; break;
		case 4: e->inj_fdin = 1 + xs(&s) % 3; break;
		case 5: e->inj_res = 1; break;
		case 6: e->fd_hooks = 0; break;
		}
		e->have_now = e->have_log = 0;
		memcpy(before, e->mem, 64);
		ret = call(e, r->cmd, e->base);
		clean(e);
		CHECK(e->bad_ptr_seen == 0);	/* whatever the guest says, the host gets what is ours */
		CHECK(e->host_calls <= (r->rb_has ? 2 : 1));
		CHECK(!guest_has_ours(e));
		CHECK(e->st->bounce_max <= KP_BOUNCE_MAX);
		memcpy(after, e->mem, 64);
		was_free = 0;
		for (int i = 0; i < r->nfield; i++) {
			const struct kp_field *f = &r->f[i];
			const uint8_t *a = (const uint8_t *)after, *b = (const uint8_t *)before;

			/* an OUT buffer may lie over the struct itself: then the guest gets what it asked for */
			for (int k = 0; k < r->nfield; k++) {
				uint64_t p;

				memcpy(&p, b + r->f[k].off, 8);
				p &= 0x00ffffffffffffffull;
				if ((r->f[k].kind == KP_K_PTR_FD_OUT || (r->f[k].dir & KP_F_OUT)) && p < e->base + 64)
					was_free = 1;
			}
			if (!was_free)
				CHECK(memcmp(a + f->off, b + f->off, 8) == 0 && memcmp(a + f->len_off, b + f->len_off, 4) == 0);
		}
		reached += e->host_calls > 0;
		good += ret == 0;
	}
	/* or it only ever tested the front door */
	CHECK(reached > iters / 4 && good > iters / 8 && good < iters);
	env_free(e);
}
