/* ---- memory for programs: two places, one near this program's text, one far from it ---- */

struct bpf_binary_header { u32 size; u8 image[] __aligned(8); };
typedef void (*fill_t)(void *area, unsigned int size);
#define ALLOCS 4000
static struct alloc { u8 *p; size_t len; bool live; } allocs[ALLOCS];
static int n_allocs, use_arena, alloc_fails;
static u64 arena_next[2];
static long live_allocs;

static void arenas_init(void)
{
	/* near: within 128 MiB, a call is one bl; far: as RAM is to the kernel image, movz/movk/movk/blr */
	static const u64 at[2] = { 0x4000000, 0x4000000000 };
	for (int i = 0; i < 2; i++) {
		void *p = mmap((void *)at[i], IMG_MAX, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
		if (p != (void *)at[i]) DIE("mmap at %#lx", (long)at[i]);
		arena_[i].lo = at[i];
		arena_[i].hi = at[i] + IMG_MAX;
		code_[i] = mmap(NULL, IMG_MAX * 2UL, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
	}
}

static void *bpf_prog_pack_alloc(u32 size, fill_t fill, bool classic)
{
	struct alloc *a = NULL;

	(void)classic;
	if (alloc_fails) return NULL;
	size = round_up(size, 64);
	/* what was freed is used again at once: that is where a stale instruction would show */
	for (int i = 0; i < n_allocs && !a; i++)
		if (!allocs[i].live && allocs[i].len == size && arena_of((u64)allocs[i].p) == use_arena) a = &allocs[i];
	if (!a) {
		if (n_allocs == ALLOCS || arena_next[use_arena] + size > IMG_MAX) DIE("arena is full");
		a = &allocs[n_allocs++];
		a->p = (u8 *)arena_[use_arena].lo + arena_next[use_arena];
		a->len = size;
		arena_next[use_arena] += size;
		fill(a->p, size);
	}
	a->live = true;
	live_allocs++;
	return a->p;
}
int bpf_arch_text_invalidate(void *dst, size_t len);
void *bpf_arch_text_copy(void *dst, void *src, size_t len);
static void bpf_prog_pack_free(void *p, u32 size)
{
	for (int i = 0; i < n_allocs; i++)
		if (allocs[i].p == p && allocs[i].live && allocs[i].len == round_up(size, 64)) {
			if (bpf_arch_text_invalidate(p, allocs[i].len)) DIE("invalidate");
			allocs[i].live = false;
			live_allocs--;
			return;
		}
	DIE("free of %p, %u bytes: never allocated so", p, size);
}
static struct bpf_binary_header *bpf_jit_binary_pack_alloc(unsigned int proglen, u8 **ro_image, unsigned int alignment,
	struct bpf_binary_header **rw_header, u8 **rw_image, fill_t fill, bool classic)
{
	u32 size = round_up(proglen + (u32)sizeof(struct bpf_binary_header) + 128, 64), start;
	struct bpf_binary_header *ro = bpf_prog_pack_alloc(size, fill, classic);

	if (!ro) return NULL;
	*rw_header = malloc(size);
	fill(*rw_header, size);
	(*rw_header)->size = size;
	start = (rand() % (size - proglen - sizeof(*ro))) & ~(alignment - 1);
	*ro_image = &ro->image[start];
	*rw_image = &(*rw_header)->image[start];
	return ro;
}
static int bpf_jit_binary_pack_finalize(struct bpf_binary_header *ro, struct bpf_binary_header *rw)
{
	void *p = bpf_arch_text_copy(ro, rw, rw->size);
	free(rw);
	return IS_ERR(p) ? -1 : 0;
}
static void bpf_jit_binary_pack_free(struct bpf_binary_header *ro, struct bpf_binary_header *rw)
{
	bpf_prog_pack_free(ro, ro->size);
	free(rw);
}
static struct bpf_binary_header *bpf_jit_binary_pack_hdr(const struct bpf_prog *fp)
{
	for (int i = 0; i < n_allocs; i++)
		if (allocs[i].live && (u8 *)fp->bpf_func >= allocs[i].p && (u8 *)fp->bpf_func < allocs[i].p + allocs[i].len) return (void *)allocs[i].p;
	DIE("no header for %p", fp->bpf_func);
}

/* arch/arm64/um/patching.c, with the news for the emulator in place of the cache */
void *aarch64_insn_copy(void *d, void *s, size_t len) { memcpy(d, s, len); emu_written(d, len); return d; }
void *aarch64_insn_set(void *d, u32 insn, size_t len) { memset32(d, insn, len / 4); emu_written(d, len); return d; }
void um_text_sync(void) { }
void dummy_tramp(void) { DIE("dummy_tramp"); }
u64 bpf_jit_alloc_exec_limit(void);
struct bpf_prog *bpf_int_jit_compile(struct bpf_verifier_env *env, struct bpf_prog *prog);
void bpf_jit_free(struct bpf_prog *prog);
int um_bpf_fixup_reg(const struct exception_table_entry *ex);

/* ---- programs ---- */

static struct bpf_prog *live_progs[64];
static struct bpf_prog *bpf_prog_alloc(size_t size, int gfp)
{
	struct bpf_prog *fp = calloc(1, size);
	(void)gfp;
	fp->aux = calloc(1, sizeof(*fp->aux));
	fp->aux->prog = fp;
	for (int i = 0; i < 64; i++) if (!live_progs[i]) { live_progs[i] = fp; return fp; }
	DIE("too many programs");
}
#define bpf_prog_size(n) (sizeof(struct bpf_prog) + (n) * sizeof(struct bpf_insn))
static void bpf_prog_unlock_free(struct bpf_prog *fp)
{
	for (int i = 0; i < 64; i++) if (live_progs[i] == fp) live_progs[i] = NULL;
	free(fp->aux);
	free(fp);
}
static void bpf_prog_free(struct bpf_prog *fp) { bpf_jit_free(fp); }

/* every word that was made for this program must be an instruction the emulator knows */
static void check_words(struct bpf_prog *fp)
{
	u64 pc = (u64)fp->bpf_func;
	int a = arena_of(pc);

	if (todo_lo[a] != todo_hi[a]) decode_todo(a);
	for (u32 i = 0; i < fp->jited_len / 4; i++, pc += 4) {
		struct op *o = code_[a][(pc - arena_[a].lo) / 4];
		if (!o || o->f == s_unknown) DIE("no instruction at %#lx: %08x %s", (long)pc, *(u32 *)pc, o ? o->text : "");
	}
}
static struct bpf_prog *bpf_prog_select_runtime(struct bpf_prog *fp, int *err)
{
	*err = 0;
	fp = bpf_int_jit_compile(NULL, fp);
	if (fp->jited) check_words(fp);
	return fp;
}

/* kernel/extable.c and arch/arm64/um/bpf_jit.c: the entry of the program that holds this address */
static const struct exception_table_entry *search_bpf_extables(unsigned long ip)
{
	for (int i = 0; i < 64; i++) {
		struct bpf_prog *fp = live_progs[i];
		if (!fp || !fp->jited || ip < (u64)fp->bpf_func || ip >= (u64)fp->bpf_func + fp->jited_len) continue;
		for (u32 k = 0; k < fp->aux->num_exentries; k++) {
			struct exception_table_entry *ex = &fp->aux->extable[k];
			if ((u64)&ex->insn + ex->insn == ip) return ex;
		}
	}
	return NULL;
}

static u64 ___bpf_prog_run(u64 *regs, const struct bpf_insn *insn);
static int bpf_probe_read_kernel_common(void *dst, u32 size, const void *src)
{
	fault_armed = 1;
	if (sigsetjmp(fault_jmp, 1)) { fault_armed = 0; memset(dst, 0, size); return -EFAULT; }
	memcpy(dst, src, size);
	fault_armed = 0;
	return 0;
}
static u64 interpret(const void *ctx, const struct bpf_insn *insn)
{
	u64 stack[64], regs[MAX_BPF_EXT_REG];
	memset(stack, 0xa5, sizeof(stack));
	memset(regs, 0, sizeof(regs));
	regs[BPF_REG_10] = (u64)&stack[64];
	regs[BPF_REG_1] = (u64)ctx;
	return ___bpf_prog_run(regs, insn);
}
static u64 interpret_args(u64 r1, u64 r2, u64 r3, u64 r4, u64 r5, const struct bpf_insn *insn)
{
	u64 stack[64], regs[MAX_BPF_EXT_REG];
	memset(stack, 0xa5, sizeof(stack));
	memset(regs, 0, sizeof(regs));
	regs[BPF_REG_10] = (u64)&stack[64];
	regs[1] = r1; regs[2] = r2; regs[3] = r3; regs[4] = r4; regs[5] = r5;
	return ___bpf_prog_run(regs, insn);
}
static u64 run64(struct bpf_prog *fp, const void *ctx)
{
	return fp->jited ? emu_call((u64)fp->bpf_func, (u64)ctx, (u64)fp->insnsi, 0, 0, 0) : interpret(ctx, fp->insnsi);
}
#define bpf_prog_run(fp, ctx) ((u32)run64(fp, ctx))
#define bpf_prog_run_pin_on_cpu bpf_prog_run
#define RUN_CODE(fn) ((u32)emu_call((u64)(fn), 0, 0, 0, 0, 0))
#define MAY_RUN(fn) RUN_CODE(fn)
static bool um_in_kernel_vm(u64 a) { return arena_of(a) == 0 || (vm_page && a >= (u64)vm_page && a < (u64)vm_page + 2 * PAGE_SIZE); }
#define _text ((char *)0x400000)

/* ---- several functions: what jit_subprogs() of kernel/bpf/fixups.c does ---- */

static struct bpf_prog *jit_functions(struct bpf_insn *all, const int *start, int cnt)
{
	struct bpf_prog **func = calloc(cnt, sizeof(*func));
	void *old;

	for (int i = 0; i < start[cnt]; i++)
		if (bpf_pseudo_func(&all[i]) || bpf_pseudo_call(&all[i])) {
			int to = i + all[i].imm + 1, s;
			for (s = 0; s < cnt && start[s] != to; s++) ;
			if (s == cnt) DIE("no function at %d", to);
			all[i].off = s;
			all[i].imm = 1;
			if (bpf_pseudo_func(&all[i])) { all[i].imm = 0x4000000; all[i + 1].imm = 0; }
		}
	for (int i = 0; i < cnt; i++) {
		int len = start[i + 1] - start[i];
		func[i] = bpf_prog_alloc(bpf_prog_size(len), 0);
		memcpy(func[i]->insnsi, all + start[i], len * sizeof(*all));
		func[i]->len = len;
		func[i]->type = BPF_PROG_TYPE_SYSCALL;
		func[i]->is_func = 1;
		func[i]->jit_requested = 1;
		func[i]->aux->func_idx = i;
		func[i]->aux->stack_depth = 128;
		if (!bpf_int_jit_compile(NULL, func[i])->jited) DIE("function %d, first pass", i);
	}
	for (int i = 0; i < cnt; i++) {
		for (u32 k = 0; k < func[i]->len; k++) {
			struct bpf_insn *in = &func[i]->insnsi[k];
			if (bpf_pseudo_func(in)) {
				u64 at = (u64)func[in->off]->bpf_func;
				in[0].imm = (u32)at;
				in[1].imm = at >> 32;
			}
		}
		func[i]->aux->func = func;
		func[i]->aux->func_cnt = func[i]->aux->real_func_cnt = cnt;
	}
	for (int i = 0; i < cnt; i++) {
		old = func[i]->bpf_func;
		if (bpf_int_jit_compile(NULL, func[i])->bpf_func != old || !func[i]->jited) DIE("function %d, last pass", i);
	}
	for (int i = 0; i < cnt; i++) check_words(func[i]);
	return func[0];
}
static void free_functions(struct bpf_prog *main)
{
	struct bpf_prog **func = main->aux->func;
	for (int i = main->aux->func_cnt - 1; i >= 0; i--) bpf_prog_free(func[i]);
	free(func);
}

static u64 jit_loop(u64 nr, u64 fn, u64 ctx, u64 flags, u64 e)	/* bpf_loop() */
{
	(void)e;
	if (flags) return -EINVAL;
	for (u64 i = 0; i < nr; i++) if (emu_call(fn, i, ctx, 0, 0, 0)) return i + 1;
	return nr;
}

/* The verifier is not here. The program is taken apart as it does, helpers get their addresses. */
static struct bpf_prog *loaded;
static int kern_sys_bpf(int cmd, union bpf_attr *attr, unsigned int size)
{
	(void)size;
	if (cmd == BPF_BTF_LOAD) return 3;
	if (cmd == BPF_PROG_LOAD) {
		static struct bpf_insn all[100];
		struct bpf_func_info *fi = (void *)attr->func_info;
		int start[10], i;

		memcpy(all, (void *)attr->insns, attr->insn_cnt * sizeof(all[0]));
		for (i = 0; i < (int)attr->func_info_cnt; i++) start[i] = fi[i].insn_off;
		start[i] = attr->insn_cnt;
		for (int k = 0; k < start[i]; k++)
			if (all[k].code == (BPF_JMP | BPF_CALL) && !all[k].src_reg) {
				if (all[k].imm != BPF_FUNC_loop) DIE("helper %d", all[k].imm);
				all[k].imm = BPF_CALL_IMM(jit_loop);
			}
		loaded = jit_functions(all, start, i);
		return 4;
	}
	if (cmd == BPF_PROG_TEST_RUN) { attr->test.retval = run64(loaded, (void *)attr->test.ctx_in); return 0; }
	return -EINVAL;
}
static void close_fd(int fd) { if (fd == 4) { free_functions(loaded); loaded = NULL; } }
