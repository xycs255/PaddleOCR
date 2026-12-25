/*
 * A small arm64: runs what the JIT made. It works on the text of objdump
 * (-M no-aliases), so the decoding is binutils' and not ours. Memory is this
 * process's own, a call to an address outside of the images is a call of a host
 * function. Everything a called function may change is filled with garbage, what
 * the program has to give back is compared at the end.
 */
#define SP 31
enum { M64 = 1, MADR, MAND_I, MSHR, MNONE };
struct op;
typedef void (*sem_t_)(struct op *);
struct op {
	sem_t_ f;
	char text[60];
	int r[5], w[5];		/* registers; w: 1 = 64 bit, 0 = 32 bit; -1 = none. 32 = zero register, 31 = sp */
	int n;
	s64 imm;
	int shift, sh, ext, cond, size, sx, mode;	/* sh: 0 lsl 1 lsr 2 asr 3 ror */
	u64 target;
};
struct emu {
	u64 x[33], pc;
	int N, Z, C, V;
	u64 mon, mon_val;
	int mon_ok;
	u64 stack_lo, stack_hi;
	unsigned long steps;
};
static struct emu *E;
#define IMG_MAX (64 << 20)
static struct { u64 lo, hi; } arena_[2];		/* where images can be */
static struct op **code_[2];
static u64 todo_lo[2], todo_hi[2];		/* written, not decoded yet */
static const char *workdir;
static unsigned rnd_stx = 1;
static long emu_insns, emu_faults, emu_kinds;

#define DIE(fmt, ...) do { fprintf(stderr, "FAIL: emulator: " fmt "\n", ##__VA_ARGS__); exit(1); } while (0)

static int arena_of(u64 a)
{
	for (int i = 0; i < 2; i++) if (a >= arena_[i].lo && a < arena_[i].hi) return i;
	return -1;
}

/* the image at [p, p + len) is new: decode it again before it runs */
static void emu_written(void *p, size_t len)
{
	u64 a = (u64)p & ~3ull, e = ((u64)p + len + 3) & ~3ull;
	int i = arena_of(a);

	if (i < 0) DIE("code outside of the arenas: %p", p);
	for (u64 k = a; k < e; k += 4) {
		struct op **o = &code_[i][(k - arena_[i].lo) / 4];
		free(*o);
		*o = NULL;
	}
	if (todo_lo[i] == todo_hi[i]) { todo_lo[i] = a; todo_hi[i] = e; }
	if (a < todo_lo[i]) todo_lo[i] = a;
	if (e > todo_hi[i]) todo_hi[i] = e;
}

static u64 rd(int r, int w) { u64 v = r == 32 ? 0 : E->x[r]; return w ? v : (u32)v; }
static void wr(int r, int w, u64 v) { if (r != 32) E->x[r] = w ? v : (u32)v; }
static u64 mask(int w) { return w ? ~0ull : 0xffffffffull; }
static u64 shifted(u64 v, int kind, int n, int w)
{
	int bits = w ? 64 : 32;
	v &= mask(w);
	if (!n) return v;
	switch (kind) {
	case 0: return (v << n) & mask(w);
	case 1: return v >> n;
	case 2: return (w ? (u64)((s64)v >> n) : (u32)((s32)v >> n));
	default: return ((v >> n) | (v << (bits - n))) & mask(w);
	}
}
static u64 opnd2(struct op *o) { return o->n > 2 && o->r[2] >= 0 ? shifted(rd(o->r[2], o->w[2]), o->sh, o->shift, o->w[0]) : (u64)o->imm << o->shift; }
static void flags_logic(u64 v, int w) { E->N = w ? v >> 63 : (v >> 31) & 1; E->Z = !(v & mask(w)); E->C = E->V = 0; }
static u64 sub_flags(u64 a, u64 b, int w)
{
	u64 m = mask(w), r = (a - b) & m, top = w ? 1ull << 63 : 1ull << 31;
	a &= m; b &= m;
	E->N = !!(r & top); E->Z = !r; E->C = a >= b; E->V = !!((a ^ b) & (a ^ r) & top);
	return r;
}
static void s_add(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[1], o->w[1]) + opnd2(o)); }
static void s_sub(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[1], o->w[1]) - opnd2(o)); }
static void s_subs(struct op *o) { wr(o->r[0], o->w[0], sub_flags(rd(o->r[1], o->w[1]), opnd2(o), o->w[0])); }
static void s_adds(struct op *o)
{
	u64 a = rd(o->r[1], o->w[1]), b = opnd2(o) & mask(o->w[0]), m = mask(o->w[0]), r = (a + b) & m, top = o->w[0] ? 1ull << 63 : 1ull << 31;
	E->N = !!(r & top); E->Z = !r; E->C = r < a; E->V = !!(~(a ^ b) & (a ^ r) & top);
	wr(o->r[0], o->w[0], r);
}
static void s_and(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[1], o->w[1]) & opnd2(o)); }
static void s_ands(struct op *o) { u64 v = rd(o->r[1], o->w[1]) & opnd2(o); flags_logic(v, o->w[0]); wr(o->r[0], o->w[0], v); }
static void s_orr(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[1], o->w[1]) | opnd2(o)); }
static void s_eor(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[1], o->w[1]) ^ opnd2(o)); }
static void s_movz(struct op *o) { wr(o->r[0], o->w[0], (u64)o->imm << o->shift); }
static void s_movn(struct op *o) { wr(o->r[0], o->w[0], ~((u64)o->imm << o->shift)); }
static void s_movk(struct op *o) { wr(o->r[0], o->w[0], (rd(o->r[0], 1) & ~(0xffffull << o->shift)) | (u64)o->imm << o->shift); }
static void s_lslv(struct op *o) { wr(o->r[0], o->w[0], shifted(rd(o->r[1], o->w[1]), o->sh, rd(o->r[2], 1) & (o->w[0] ? 63 : 31), o->w[0])); }
static void s_udiv(struct op *o) { u64 b = rd(o->r[2], o->w[2]); wr(o->r[0], o->w[0], b ? rd(o->r[1], o->w[1]) / b : 0); }
static void s_sdiv(struct op *o)
{
	if (o->w[0]) {
		s64 a = rd(o->r[1], 1), b = rd(o->r[2], 1);
		wr(o->r[0], 1, !b ? 0 : b == -1 ? 0 - (u64)a : (u64)(a / b));
	} else {
		s32 a = rd(o->r[1], 0), b = rd(o->r[2], 0);
		wr(o->r[0], 0, !b ? 0 : b == -1 ? 0 - (u32)a : (u32)(a / b));
	}
}
static void s_madd(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[3], o->w[3]) + rd(o->r[1], o->w[1]) * rd(o->r[2], o->w[2])); }
static void s_msub(struct op *o) { wr(o->r[0], o->w[0], rd(o->r[3], o->w[3]) - rd(o->r[1], o->w[1]) * rd(o->r[2], o->w[2])); }
/* ubfm/sbfm rd, rn, #immr, #imms: imm = immr, shift = imms */
static void s_bfm(struct op *o)
{
	int bits = o->w[0] ? 64 : 32, r = o->imm, s = o->shift, width;
	u64 v = rd(o->r[1], o->w[1]), f;
	int lsb;

	if (s >= r) { width = s - r + 1; f = v >> r; lsb = 0; }
	else { width = s + 1; f = v; lsb = bits - r; }
	f = width == 64 ? f : f & ((1ull << width) - 1);
	if (o->sx && width < 64 && (f >> (width - 1) & 1)) f |= ~0ull << width;
	wr(o->r[0], o->w[0], f << lsb);
}
static void s_rev(struct op *o) { u64 v = rd(o->r[1], o->w[1]); wr(o->r[0], o->w[0], o->w[0] ? __builtin_bswap64(v) : __builtin_bswap32(v)); }
static void s_rev32(struct op *o) { u64 v = rd(o->r[1], 1); wr(o->r[0], 1, __builtin_bswap32(v) | (u64)__builtin_bswap32(v >> 32) << 32); }
static void s_rev16(struct op *o) { u64 v = rd(o->r[1], o->w[1]); wr(o->r[0], o->w[0], (v & 0xff00ff00ff00ff00ull) >> 8 | (v & 0x00ff00ff00ff00ffull) << 8); }
static int cond(int c)
{
	int r;
	switch (c >> 1) {
	case 0: r = E->Z; break;
	case 1: r = E->C; break;
	case 2: r = E->N; break;
	case 3: r = E->V; break;
	case 4: r = E->C && !E->Z; break;
	case 5: r = E->N == E->V; break;
	case 6: r = E->N == E->V && !E->Z; break;
	default: return 1;
	}
	return c & 1 ? !r : r;
}
static void s_bcond(struct op *o) { if (cond(o->cond)) E->pc = o->target; }
static void s_cbz(struct op *o) { if ((rd(o->r[0], o->w[0]) == 0) == !o->mode) E->pc = o->target; }
static void s_b(struct op *o) { E->pc = o->target; }
static void s_bl(struct op *o) { E->x[30] = E->pc; E->pc = o->target; }
static void s_blr(struct op *o) { u64 t = rd(o->r[0], 1); E->x[30] = E->pc; E->pc = t; }
static void s_br(struct op *o) { E->pc = rd(o->r[0], 1); }
static void s_nop(struct op *o) { (void)o; }
/* perhaps data behind the code (an exception table): only a failure if it is code, or runs */
static void s_unknown(struct op *o) { DIE("does not know at %#lx: %s", (long)E->pc - 4, o->text); }
static void s_brk(struct op *o) { DIE("ran into %s at %#lx", o->text, (long)E->pc - 4); }

/* the address of a load or store, with its writeback */
static u64 ea(struct op *o, int base)
{
	u64 a = rd(o->r[base], 1);
	if (o->r[base] == SP && (a & 15)) DIE("sp not aligned: %s", o->text);
	switch (o->mode) {
	case 0: return a + o->imm;
	case 1: E->x[o->r[base]] = a + o->imm; return a + o->imm;	/* pre */
	case 2: E->x[o->r[base]] = a + o->imm; return a;		/* post */
	default: {
		u64 i = rd(o->r[base + 1], o->w[base + 1]);
		if (o->ext == 2) i = (s64)(s32)i;
		return a + (i << o->shift);
	}
	}
}
static sigjmp_buf fault_jmp;
static volatile int fault_armed;
static void on_segv(int s) { (void)s; if (fault_armed) siglongjmp(fault_jmp, 1); signal(SIGSEGV, SIG_DFL); raise(SIGSEGV); }

static void host_fault(u64 addr);		/* fault.h */
static u64 load(u64 a, int size)
{
	switch (size) { case 1: return *(u8 *)a; case 2: return *(u16_1 *)a; case 4: return *(u32_1 *)a; default: return *(u64_1 *)a; }
}
static void store(u64 a, int size, u64 v)
{
	if (E->mon_ok && a / 8 == E->mon / 8) E->mon_ok = 0;
	switch (size) { case 1: *(u8 *)a = v; break; case 2: *(u16_1 *)a = v; break; case 4: *(u32_1 *)a = v; break; default: *(u64_1 *)a = v; }
}
static void s_ldr(struct op *o)
{
	u64 a = ea(o, 1), v, pc = E->pc;
	volatile int again = 0;

	/* the kernel's handler gets the frame with the pc of this load, and sets the register and the pc, or maps the page */
	fault_armed = 1;
	if (sigsetjmp(fault_jmp, 1)) {
		fault_armed = 0;
		emu_faults++;
		E->pc = pc - 4;
		host_fault(a);
		if (E->pc == pc) return;
		if (E->pc != pc - 4 || again++) DIE("fault at %#lx, address %#lx, goes on at %#lx: %s", (long)pc - 4, (long)a, (long)E->pc, o->text);
		E->pc = pc;
		fault_armed = 1;
	}
	v = load(a, o->size);
	fault_armed = 0;
	if (o->sx) v = o->size == 1 ? (u64)(s64)(s8)v : o->size == 2 ? (u64)(s64)(s16)v : (u64)(s64)(s32)v;
	wr(o->r[0], o->w[0], v);
}
static void s_ldrlit(struct op *o) { wr(o->r[0], o->w[0], load(o->target, o->w[0] ? 8 : 4)); }
static void s_str(struct op *o) { u64 a = ea(o, 1); store(a, o->size, rd(o->r[0], 1)); }
static void s_ldp(struct op *o) { u64 a = ea(o, 2); wr(o->r[0], 1, load(a, 8)); wr(o->r[1], 1, load(a + 8, 8)); }
static void s_stp(struct op *o) { u64 v0 = rd(o->r[0], 1), v1 = rd(o->r[1], 1), a = ea(o, 2); store(a, 8, v0); store(a + 8, 8, v1); }
static void aligned(struct op *o, u64 a) { if (a % o->size) DIE("not aligned, a SIGBUS on arm64: %s", o->text); }
static void s_ldar(struct op *o) { u64 a = ea(o, 1); aligned(o, a); wr(o->r[0], o->w[0], load(a, o->size)); }
static void s_stlr(struct op *o) { u64 a = ea(o, 1); aligned(o, a); store(a, o->size, rd(o->r[0], 1)); }
static void s_ldxr(struct op *o) { s_ldar(o); E->mon = ea(o, 1); E->mon_ok = 1; }
/* rs, rt, [rn]: refused now and then, as on a machine */
static void s_stxr(struct op *o)
{
	u64 a = ea(o, 2);
	aligned(o, a);
	if (o->r[0] == o->r[1] || o->r[0] == o->r[2]) DIE("unpredictable: %s", o->text);
	rnd_stx = rnd_stx * 1103515245 + 12345;
	if (E->mon_ok && E->mon == a && (rnd_stx >> 16) % 4) { store(a, o->size, rd(o->r[1], 1)); wr(o->r[0], 0, 0); }
	else wr(o->r[0], 0, 1);
	E->mon_ok = 0;
}

static const struct { const char *name; sem_t_ f; int size, sx, mode, sh; } SEM[] = {
	{"add", s_add}, {"sub", s_sub}, {"subs", s_subs}, {"adds", s_adds}, {"and", s_and}, {"ands", s_ands}, {"orr", s_orr}, {"eor", s_eor},
	{"movz", s_movz}, {"movn", s_movn}, {"movk", s_movk},
	{"lslv", s_lslv, .sh = 0}, {"lsrv", s_lslv, .sh = 1}, {"asrv", s_lslv, .sh = 2},
	{"udiv", s_udiv}, {"sdiv", s_sdiv}, {"madd", s_madd}, {"msub", s_msub}, {"ubfm", s_bfm}, {"sbfm", s_bfm, .sx = 1},
	{"rev", s_rev}, {"rev32", s_rev32}, {"rev16", s_rev16},
	{"b", s_b}, {"bl", s_bl}, {"blr", s_blr}, {"br", s_br}, {"ret", s_br}, {"cbz", s_cbz}, {"cbnz", s_cbz, .mode = 1},
	{"hint", s_nop}, {"nop", s_nop}, {"dmb", s_nop}, {"dsb", s_nop}, {"isb", s_nop}, {"brk", s_brk}, {"udf", s_brk},
	{"ldr", s_ldr}, {"ldrb", s_ldr, 1}, {"ldrh", s_ldr, 2}, {"ldrsb", s_ldr, 1, 1}, {"ldrsh", s_ldr, 2, 1}, {"ldrsw", s_ldr, 4, 1},
	{"str", s_str}, {"strb", s_str, 1}, {"strh", s_str, 2}, {"ldp", s_ldp}, {"stp", s_stp},
	{"ldar", s_ldar}, {"ldarb", s_ldar, 1}, {"ldarh", s_ldar, 2}, {"stlr", s_stlr}, {"stlrb", s_stlr, 1}, {"stlrh", s_stlr, 2},
	{"ldxr", s_ldxr}, {"stlxr", s_stxr}, {"stxr", s_stxr},
};
static int seen[sizeof(SEM) / sizeof(SEM[0])];
static const char *const CONDS[] = {"eq", "ne", "cs", "cc", "mi", "pl", "vs", "vc", "hi", "ls", "ge", "lt", "gt", "le", "al", "nv"};

static int reg(const char *s, int *w)
{
	char *e;
	int n;

	*w = 1;
	if (!strcmp(s, "sp")) return SP;
	if (!strcmp(s, "xzr")) return 32;
	if (!strcmp(s, "wzr")) { *w = 0; return 32; }
	if (!strcmp(s, "wsp")) { *w = 0; return SP; }
	if (*s != 'x' && *s != 'w') return -1;
	n = strtol(s + 1, &e, 10);
	if (e == s + 1 || *e || n > 30) return -1;
	*w = *s == 'x';
	return n;
}

/* one line of objdump, without the address and the bytes */
static struct op *decode(char *t)
{
	struct op *o = calloc(1, sizeof(*o));
	char m[16], *p = t, *c;
	int i, bracket = 0, after = 0;

	if ((c = strstr(t, " <"))) *c = 0;
	if ((c = strstr(t, "//"))) *c = 0;
	snprintf(o->text, sizeof(o->text), "%s", t);
	for (i = 0; i < 5; i++) o->r[i] = -1;
	for (i = 0; *p && *p != ' ' && *p != '\t' && i < 15; p++) m[i++] = *p;
	m[i] = 0;
	if (!strncmp(m, "b.", 2)) {
		for (i = 0; i < 16 && strcmp(m + 2, CONDS[i]); i++) ;
		if (i == 16) goto unknown;
		o->f = s_bcond; o->cond = i; o->target = strtoull(p, NULL, 16);
		return o;
	}
	for (i = 0; i < (int)(sizeof(SEM) / sizeof(SEM[0])) && strcmp(m, SEM[i].name); i++) ;
	if (i == sizeof(SEM) / sizeof(SEM[0])) goto unknown;
	if (!seen[i]++) emu_kinds++;
	o->f = SEM[i].f; o->size = SEM[i].size; o->sx = SEM[i].sx; o->mode = SEM[i].mode; o->sh = SEM[i].sh;
	if (o->f == s_nop || o->f == s_brk) return o;
	if (o->f == s_b || o->f == s_bl) { o->target = strtoull(p, NULL, 16); return o; }
	for (c = strtok(p, ", \t"); c; c = strtok(NULL, ", \t")) {
		char *close;
		int w, r;

		if (*c == '[') { bracket = 1; c++; }
		close = strchr(c, ']');
		if (close) {
			if (close[1] == '!') o->mode = 1;
			*close = 0;
		}
		if (*c == '#') {
			s64 v = strtoull(c + 1, NULL, 0);
			if (o->f == s_bfm) { if (!after++) o->imm = v; else o->shift = v; }
			else if (after == 2) { o->shift = v; }
			else { o->imm = v; if (after == 1) o->mode = 2; }
		} else if (!strcmp(c, "lsl") || !strcmp(c, "lsr") || !strcmp(c, "asr") || !strcmp(c, "ror")) {
			o->sh = c[0] == 'l' ? c[2] == 'r' : c[0] == 'a' ? 2 : 3;
			after = 2;
		} else if (!strcmp(c, "sxtw") || !strcmp(c, "uxtw") || !strcmp(c, "sxtx")) {
			o->ext = !strcmp(c, "sxtw") ? 2 : 1;	/* sxtx: all 64 bits, as they are */
			after = 2;
		} else if ((r = reg(c, &w)) >= 0) {
			if (o->n >= 5) goto unknown;
			o->r[o->n] = r; o->w[o->n++] = w;
			if (bracket == 2) o->mode = 3;		/* [xn, xm] */
			if (bracket == 1) bracket = 2;
		} else if ((o->f == s_cbz || o->f == s_ldr) && isxdigit(*c)) {
			o->target = strtoull(c, NULL, 16);
			if (o->f == s_ldr) o->f = s_ldrlit;
		} else {
			goto unknown;
		}
		if (close) { bracket = 0; if (o->mode != 1 && !after) after = 1; }
	}
	if (!o->size) o->size = o->w[o->f == s_stxr ? 1 : 0] ? 8 : 4;
	if (o->f == s_br && !o->n) { o->r[0] = 30; o->w[0] = 1; }
	return o;
unknown:
	o->f = s_unknown;
	return o;
}

static void decode_todo(int a)
{
	char name[300], cmd[800], line[300];
	u64 lo = todo_lo[a], hi = todo_hi[a];
	FILE *f;

	if (lo == hi) DIE("nothing at %#lx", (long)E->pc);
	todo_lo[a] = todo_hi[a] = 0;
	snprintf(name, sizeof(name), "%s/image.bin", workdir);
	f = fopen(name, "w");
	if (!f || fwrite((void *)lo, 1, hi - lo, f) != hi - lo || fclose(f)) DIE("write %s", name);
	snprintf(cmd, sizeof(cmd), "aarch64-linux-gnu-objdump -D -z -b binary -m aarch64 -M no-aliases --adjust-vma=%#lx %s", (long)lo, name);
	f = popen(cmd, "r");
	while (f && fgets(line, sizeof(line), f)) {
		unsigned long pc;
		unsigned word;
		int at = 0;

		line[strcspn(line, "\n")] = 0;
		if (sscanf(line, " %lx: %x %n", &pc, &word, &at) != 2 || !at) continue;
		if (word != *(u32 *)pc) DIE("%#lx: objdump saw other bytes", pc);
		if (word == AARCH64_BREAK_FAULT || code_[a][(pc - arena_[a].lo) / 4]) continue;
		/* a PLT's address and the exception table are data, and never run */
		if (strstr(line + at, "undefined") || line[at] == '.') continue;
		code_[a][(pc - arena_[a].lo) / 4] = decode(line + at);
	}
	if (!f || pclose(f)) DIE("objdump");
}

static u64 host_call(u64 fn)
{
	return ((u64 (*)(u64, u64, u64, u64, u64))fn)(E->x[0], E->x[1], E->x[2], E->x[3], E->x[4]);
}

/* run the function at pc with these arguments, as a caller in C would */
static u64 emu_call(u64 pc, u64 a0, u64 a1, u64 a2, u64 a3, u64 a4)
{
	static u8 *stacks;
	static int depth;
	struct emu e = { .pc = pc }, *outer = E;
	const u64 back = 0x1230000000000010ull;
	u64 sp;
	int i;

	if (!stacks) stacks = mmap(NULL, 8 * 65536, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (depth == 8) DIE("too many nested calls");
	for (i = 0; i < 31; i++) e.x[i] = 0xbad0000000000000ull + i * 0x101010101ull;
	e.x[0] = a0; e.x[1] = a1; e.x[2] = a2; e.x[3] = a3; e.x[4] = a4;
	e.x[30] = back;
	sp = e.x[SP] = (u64)stacks + ++depth * 65536 - 64;
	memset(stacks + (depth - 1) * 65536, 0xa5, 65536);
	E = &e;
	while (e.pc != back) {
		int a = arena_of(e.pc);

		if (a < 0) {		/* a function of the kernel */
			u64 r;

			if (e.x[SP] & 15) DIE("sp not aligned at a call");
			r = host_call(e.pc);
			for (i = 1; i < 18; i++) e.x[i] = 0xdead000000000000ull + (r ^ i) * 0x01000193;
			e.x[0] = r;
			e.pc = e.x[30];
			e.x[30] = 0xdead1111;
			e.N = e.Z = e.C = e.V = 1;
			e.mon_ok = 0;
			continue;
		}
		if (e.pc & 3) DIE("pc %#lx", (long)e.pc);
		struct op *o = code_[a][(e.pc - arena_[a].lo) / 4];
		if (!o) {
			decode_todo(a);
			o = code_[a][(e.pc - arena_[a].lo) / 4];
			if (!o) DIE("no instruction at %#lx: %08x", (long)e.pc, *(u32 *)e.pc);
		}
		e.pc += 4;
		if (getenv("EMU_TRACE")) fprintf(stderr, "%#lx %s\n", (long)e.pc - 4, o->text);
		o->f(o);
		emu_insns++;
		if (++e.steps > 400000000) DIE("runs forever");
	}
	/* what AAPCS64 asks: x19 to x29 and sp as they were; and nobody touches x18 */
	if (e.x[SP] != sp) DIE("sp is off by %ld", (long)(e.x[SP] - sp));
	for (i = 18; i < 30; i++)
		if (e.x[i] != 0xbad0000000000000ull + i * 0x101010101ull) DIE("x%d was changed", i);
	depth--;
	E = outer;
	return e.x[0];
}

/* what the kernel's mcontext.c does to the frame of a SIGSEGV */
void mc_set_reg(void *mc, int r, unsigned long v) { if (r >= 0 && r < 31) ((struct emu *)mc)->x[r] = v; }
void mc_set_rip(void *mc, void *t) { ((struct emu *)mc)->pc = (u64)t; }
