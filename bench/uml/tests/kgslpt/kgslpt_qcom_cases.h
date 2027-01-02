/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Part of kgslpt_marshal_test.c (included by it, after kgslpt_turnip_cases.h): what
 * kgslpt_profile=qcom lets through besides, for the phone's own driver in the guest, and what
 * it does not. Each call is made with both tables: the one without the parameter refuses it.
 */

static long qcall(struct env *e, uint32_t cmd)
{
	return call_tab(e, &kp_qcom_table, cmd, e->base);
}

/* without the parameter: refused with err, and the host not asked */
static void not_turnip(struct env *e, uint32_t cmd, long err, int line)
{
	int calls = e->host_calls;

	if (call_tab(e, &kp_g2_table, cmd, e->base) != err || e->host_calls != calls)
		die(line, "the table without the profile lets it through, or has another error");
}
#define NOT_TURNIP(e, cmd, err) not_turnip(e, cmd, err, __LINE__)

static void c_qcom_table(void)
{
	struct kp_rule x[KP_MAX_RULES];
	struct kp_table t = kp_qcom_table;
	const char *why;

	CHECK(kp_selfcheck(&kp_qcom_table, &why) == 0 && !*why);
	/* the same rules below, three above, and Turnip's has none above: nothing of it changes */
	CHECK(kp_qcom_table.r == kp_g2_table.r && kp_qcom_table.n == kp_g2_table.n);
	CHECK(!kp_g2_table.x && !kp_g2_table.nx && kp_qcom_table.nx == 3);
	for (uint32_t i = 0; i < kp_g2_table.n; i++)
		CHECK(!kp_g2_table.r[i].over && !kp_g2_table.r[i].later);
	for (uint32_t i = 0; i < t.nx; i++)
		CHECK(t.x[i].cmd == KGSLPT_IOCTL_GETPROPERTY || t.x[i].cmd == KGSLPT_IOCTL_GPUOBJ_FREE ||
		      t.x[i].cmd == KGSLPT_IOCTL_GPU_COMMAND);
#define XMUT(stmt) do { \
		memcpy(x, kp_qcom_table.x, sizeof(x[0]) * kp_qcom_table.nx); \
		t = kp_qcom_table; \
		t.x = x; \
		CHECK(kp_selfcheck(&t, NULL) == 0); \
		stmt; \
		CHECK(kp_selfcheck(&t, &why) != 0 && *why); \
	} while (0)
	XMUT(x[0].cmd = MKCMD(3, 24, 0x77));	/* in the place of no rule */
	XMUT(x[1].cmd = x[0].cmd);
	XMUT(x[1].later = 2);
	XMUT(x[1].f[0].max = 9);
	XMUT(x[1].acct = KP_A_NONE);
	XMUT(t.x = NULL);
#undef XMUT
}

static void c_qcom_getprop(void)
{
	static const struct { uint32_t type; uint64_t size; long ret; } c[] = {
		{ 0x02, 24, 0 }, { 0x02, 23, -EINVAL }, { 0x02, 25, -EINVAL }, { 0x02, 0, -EINVAL }, { 0x02, 16, -EINVAL },
		{ 0x15, 8, 0 }, { 0x15, 4, -EINVAL }, { 0x15, 16, -EINVAL },
		/* as before */
		{ 0x01, 40, 0 }, { 0x2C, 8, 0 }, { 0x2C, 4, -EINVAL }, { 0x27, 16, -ENOTTY }, { 0x28, 24, -ENOTTY },
		{ 0x16, 8, -ENOTTY }, { 0x03, 8, -ENOTTY }, { 0xffffffffu, 8, -ENOTTY },
	};
	struct env *e = env_new();

	for (unsigned i = 0; i < sizeof(c) / sizeof(c[0]); i++) {
		env_reset(e);
		put_gp(e, c[i].type, ubuf(e), c[i].size);
		CHECK(qcall(e, KGSLPT_IOCTL_GETPROPERTY) == c[i].ret);
		CHECK(e->host_calls == !c[i].ret && !e->bad_ptr_seen);
		if (!c[i].ret)
			CHECK(pattern_ok(e, c[i].size) && e->st->cmd[0].n == 1);
		clean(e);
		if (c[i].type == 0x02 || c[i].type == 0x15)
			NOT_TURNIP(e, KGSLPT_IOCTL_GETPROPERTY, -ENOTTY);
	}
	env_free(e);
}

static void c_qcom_sync_submit(void)
{
	struct env *e = lists_env();
	const uint32_t row = (uint32_t)(rule_of(KGSLPT_IOCTL_GPU_COMMAND) - kp_g2_table.r);
	struct phone ph;
	struct kgslpt_gpu_command g, b;

#define SYNC_ENV(n) do { \
		lists_reset(e); \
		ph = (struct phone){ .ctx = { 77 }, .obj = { { .id = 1 } } }; \
		e->priv = &ph; \
		e->fn = ph_host; \
		put_submit(e, 0, 0, (n), &g); \
		g.flags = KGSLPT_CMDBATCH_SYNC; \
		g.timestamp = 0xabcd; \
		for (uint32_t i_ = 0; i_ < (n); i_++) \
			put_sync(e, i_, KGSLPT_SYNCPOINT_FENCE, 10 + i_, 0); \
		PUT(e, g); \
	} while (0)

	/* wait for one fence, as the driver does before it draws into a buffer */
	SYNC_ENV(1);
	CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == 0);
	CHECK(ph.nsubmit == 1 && ph.gc.flags == KGSLPT_CMDBATCH_SYNC && ph.gc.numcmds == 0 && ph.gc.cmdlist == 0 &&
	      ph.gc.objlist == 0 && ph.gc.numsyncs == 1 && ph.sync_type[0] == KGSLPT_SYNCPOINT_FENCE && ph.sync_a[0] == 110);
	CHECK(e->fd_put_calls == 1 && !e->bad_ptr_seen && e->st->skipped == 0);
	clean(e);
	SYNC_ENV(1);
	NOT_TURNIP(e, KGSLPT_IOCTL_GPU_COMMAND, -EINVAL);
	clean(e);
	SYNC_ENV(1);
	g.flags |= KGSLPT_CMDBATCH_SUBMIT_IB_LIST;
	PUT(e, g);
	CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == 0 && ph.nsubmit == 1);
	clean(e);

	/* some of them are over: the rest is what the host gets */
	SYNC_ENV(3);
	put_sync(e, 1, KGSLPT_SYNCPOINT_FENCE, G_OVER_TOK, 0);
	CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == 0 && ph.gc.numsyncs == 2 && ph.sync_a[1] == 112);
	clean(e);

	/* all of them: done, and the host is not asked at all. The guest's lists come back as they were */
	for (int tok = 0; tok < 2; tok++) {
		SYNC_ENV(2);
		put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, G_OVER + tok, 0);
		put_sync(e, 1, KGSLPT_SYNCPOINT_FENCE, G_OVER, 0);
		CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == 0);
		CHECK(e->host_calls == 0 && e->st->skipped == 1 && e->st->ok == 1 && e->st->sync_drop == 2);
		CHECK(e->st->cmd[row].n == 0 && e->st->cmd[row].refused == 0 && e->nlog == 0);
		GET(e, b);
		CHECK(b.timestamp == 0 && b.numsyncs == 2 && b.synclist == g.synclist && b.cmdlist == g.cmdlist);
		clean(e);
	}
	/* ... and it cannot be told */
	SYNC_ENV(1);
	put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, G_OVER, 0);
	e->inj_to = 1;
	CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == -EFAULT && e->st->efault_post == 1 && e->st->ok == 0);
	clean(e);
	/* a submission with commands goes on to the host, whatever became of its fences */
	lists_reset(e);
	ph = (struct phone){ .ctx = { 77 }, .obj = { { .id = 1 } } };
	e->priv = &ph;
	e->fn = ph_host;
	put_submit(e, 1, 0, 1, &g);
	put_sync(e, 0, KGSLPT_SYNCPOINT_FENCE, G_OVER, 0);
	CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == 0 && ph.nsubmit == 1 && ph.gc.numsyncs == 0 && e->st->skipped == 0);
	GET(e, b);
	CHECK(b.timestamp == 1);
	clean(e);

	/* what it is not */
#define SYNC_BAD(stmt) do { SYNC_ENV(1); stmt; PUT(e, g); CHECK(qcall(e, KGSLPT_IOCTL_GPU_COMMAND) == -EINVAL); \
		CHECK(e->host_calls == 0); clean(e); } while (0)
	SYNC_BAD(g.numsyncs = 0);
	SYNC_BAD(g.numsyncs = 33);
	SYNC_BAD(put_cmds(e, L_CMDS, 1, KGSLPT_CMDLIST_IB); g.numcmds = 1; g.cmdsize = 32);	/* a good one */
	SYNC_BAD(put_cmds(e, L_OBJS, 1, KGSLPT_OBJLIST_MEMOBJ); g.numobjs = 1; g.objsize = 32);
	SYNC_BAD(g.flags |= 0x2);			/* MARKER */
	SYNC_BAD(g.flags |= 0x1);
	SYNC_BAD(g.flags |= KGSLPT_CMDBATCH_PROFILING);
	SYNC_BAD(g.flags |= 1ull << 32);
	SYNC_BAD(g.flags = KGSLPT_CMDBATCH_SUBMIT_IB_LIST);	/* no commands without SYNC */
	SYNC_BAD(g.flags = 0);
	SYNC_BAD(g.flags = 0x2);
	SYNC_BAD(put_sync(e, 0, KGSLPT_SYNCPOINT_TIMELINE, 1, 1));
#undef SYNC_BAD
#undef SYNC_ENV
	env_free(e);
}

static void put_event(struct env *e, struct kgslpt_gpuobj_free f, uint32_t ctx, uint32_t ts)
{
	struct kgslpt_gpu_event_timestamp ev = { ctx, ts };

	memcpy(e->mem + BUF, &ev, sizeof(ev));
	PUT(e, f);
}

static void c_qcom_free_later(void)
{
	struct env *e = lists_env();
	const struct kgslpt_gpuobj_free ok = { .flags = 1, .priv = ubuf_of(e), .id = 9, .type = 1, .len = 8 };
	struct kgslpt_gpuobj_free f, seen;

#define LATER_ENV() do { \
		lists_reset(e); \
		e->q_on = 1; \
		put_alloc(e, MEM_CPU_WB, 4096); \
		CHECK(qcall(e, KGSLPT_IOCTL_GPUMEM_ALLOC_ID) == 0); \
		put_event(e, ok, 77, 4000); \
		f = ok; \
	} while (0)
	/* the event is a copy of ours, and the object stays counted */
	LATER_ENV();
	CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) == 0);
	memcpy(&seen, e->hc[1].top, sizeof(seen));
	CHECK(seen.flags == 1 && seen.type == 1 && seen.len == 8 && seen.id == 9 && seen.priv && seen.priv != ok.priv);
	CHECK(e->later_seen == (4000ull << 32 | 77) && !e->bad_ptr_seen);
	CHECK(e->q_later_checks == 1 && e->q_later == 1 && e->q_later_id == 9 && e->q_later_ev == (4000ull << 32 | 77));
	CHECK(e->q_free == 0 && e->q_nobj == 1 && e->q_bytes == 4096);
	clean(e);
	LATER_ENV();
	NOT_TURNIP(e, KGSLPT_IOCTL_GPUOBJ_FREE, -EINVAL);
	/* the host does not want it: nothing was freed, and it stays ours to free */
	LATER_ENV();
	e->force_mask = 2;
	e->force[1] = -EINVAL;
	CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) == -EINVAL && e->q_later == 0 && e->q_nobj == 1);
	clean(e);
	/* too many wait already */
	LATER_ENV();
	e->q_later_full = 1;
	CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) == -EINVAL && e->host_calls == 1 && e->q_later == 0);
	clean(e);
	/* now and not later: as ever, and what was in the other fields is not for the host */
	LATER_ENV();
	f.flags = 0;
	PUT(e, f);
	CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) == 0);
	memcpy(&seen, e->hc[1].top, sizeof(seen));
	CHECK(seen.flags == 0 && seen.priv == 0 && seen.len == 0 && seen.type == 0);
	CHECK(e->q_free == 1 && e->q_nobj == 0 && e->q_later == 0 && e->q_later_checks == 0);
	clean(e);

	/* refused: with an error that libgsl does not take for "no such ioctl" */
#define LATER_BAD(stmt, err) do { LATER_ENV(); stmt; PUT(e, f); CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) == (err)); \
		CHECK((err) != -ENOTTY && e->host_calls == 1 && e->q_later == 0 && e->q_nobj == 1); clean(e); } while (0)
	LATER_BAD(f.type = 2, -EINVAL);			/* a fence */
	LATER_BAD(f.type = 0, -EINVAL);
	LATER_BAD(f.type = 3, -EINVAL);
	LATER_BAD(f.len = 0, -EINVAL);
	LATER_BAD(f.len = 4, -EINVAL);
	LATER_BAD(f.len = 9, -EINVAL);
	LATER_BAD(f.len = 0xffffffffu, -EINVAL);
	LATER_BAD(f.flags = 2, -EINVAL);
	LATER_BAD(f.flags = 3, -EINVAL);
	LATER_BAD(f.flags = 1ull << 32, -EINVAL);
	LATER_BAD(f.flags = (1ull << 32) | 1, -EINVAL);
	LATER_BAD(f.priv = 0, -EFAULT);
	LATER_BAD(f.priv = 0x30, -EFAULT);
	LATER_BAD(put_event(e, f, 0, 4000), -EINVAL);	/* no context */
#undef LATER_BAD
	/* whatever is in the struct: never -ENOTTY */
	uint32_t s = 20270101;

	for (int i = 0; i < 20000; i++) {
		LATER_ENV();
		for (int k = (int)(xs(&s) % 4); k >= 0; k--) {
			uint32_t v = xs(&s) % 3 ? (uint32_t)(xs(&s) % 10) : (uint32_t)xs(&s);

			memcpy(e->mem + xs(&s) % 8 * 4, &v, 4);
		}
		CHECK(qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE) != -ENOTTY);
		clean(e);
	}
#undef LATER_ENV

	/* every allocation, copy and host call failing in turn: nothing is lost, and nothing is counted as done */
	for (int what = 0; what < 3; what++)
		for (long n = 1; n < 6; n++) {
			lists_reset(e);
			e->q_on = 1;
			put_event(e, ok, 77, 4000);
			*(what == 0 ? &e->inj_alloc : what == 1 ? &e->inj_from : &e->inj_host) = n;
			long r = qcall(e, KGSLPT_IOCTL_GPUOBJ_FREE);

			CHECK((r == 0) == (e->q_later == 1) && r != -ENOTTY && (r != 0) == (n <= (what == 2 ? 1 : 2)));
			clean(e);
		}
	env_free(e);
}
