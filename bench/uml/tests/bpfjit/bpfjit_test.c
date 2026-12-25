/*
 * The eBPF JIT of patch 0129 on a PC: the kernel's own compiler makes arm64 code, an emulator
 * (emu.h, decoding by objdump) runs it, the kernel's own interpreter says what is right.
 * The *.inc files are cut out of the kernel tree by check-bpfjit.sh.
 */
#include "kshim.h"
#include "filter.inc"
#include "insn-def.inc"
#include "insn-h.inc"
#include "emu.h"
#include "glue.h"
#include "insn-c.inc"
#include "getaddr.inc"
#include "bpf_jit-h.inc"
#include "comp.inc"

#include "fault.h"

static u64 (*interpreters_args[])(u64, u64, u64, u64, u64, const struct bpf_insn *) = { interpret_args };
#define IMM insn->imm
#define OFF insn->off
#include "interp.inc"
#undef IMM
#undef OFF

#include "selftest.inc"

/* ---- random programs ---- */

static unsigned long long seed;
static u32 rnd(u32 n)
{
	seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17;
	return (u32)(seed >> 20) % n;
}
static u64 rval(void)
{
	static const u64 v[] = { 0, 1, 2, 0x7f, 0x80, 0xff, 0x7fff, 0x8000, 0xffff, 0x7fffffff, 0x80000000, 0xffffffff, 0x100000000,
		0x7fffffffffffffff, 0x8000000000000000, -1ull, -2ull, 0xfff, 0x1000, 0xfff000, 0xffffffff80000000, 0xffff0000ffff0000 };
	return rnd(2) ? v[rnd(ARRAY_SIZE(v))] : (u64)rnd(-1u) << 40 ^ (u64)rnd(-1u) << 16 ^ rnd(-1u);
}

#define BUF 70000
#define MID 35000		/* r6 points here: offsets go both ways */
static u8 *buf, *buf0, *buf1;
static int exentries, depth_;
static const u8 SIZES[] = { BPF_B, BPF_H, BPF_W, BPF_DW };

static int greg(void) { static const u8 r[] = { 0, 1, 2, 3, 4, 5, 7, 8, 9 }; return r[rnd(ARRAY_SIZE(r))]; }
/* where a load or store goes: the buffer or the stack */
static int place(int size, int align, int *base)
{
	int bytes = size == BPF_B ? 1 : size == BPF_H ? 2 : size == BPF_W ? 4 : 8, off;

	if (rnd(2)) {
		*base = BPF_REG_10;
		off = -(int)(rnd((depth_ - bytes) + 1) + bytes);
	} else {
		*base = BPF_REG_6;
		off = rnd(3) ? (int)rnd(200) - 100 : (int)rnd(65000) - 32500;
	}
	/* both bases are multiples of 8 */
	return align || rnd(4) ? off & -bytes : off;
}

static void one(void)
{
	static const u8 alu[] = { BPF_ADD, BPF_SUB, BPF_AND, BPF_OR, BPF_XOR, BPF_MUL, BPF_LSH, BPF_RSH, BPF_ARSH, BPF_MOV };
	static const u8 aops[] = { BPF_ADD, BPF_AND, BPF_OR, BPF_XOR, BPF_ADD | BPF_FETCH, BPF_AND | BPF_FETCH, BPF_OR | BPF_FETCH,
		BPF_XOR | BPF_FETCH, BPF_XCHG, BPF_CMPXCHG };
	static const int divs[] = { 1, 2, 3, 7, 10, 4096, 0x7fffffff, -2, -7, -4096, (int)0x80000000 };
	int d = greg(), s = rnd(8) ? greg() : BPF_REG_6, size = SIZES[rnd(4)], base, off, op, c = rnd(2) ? BPF_ALU64 : BPF_ALU;

	switch (rnd(15)) {
	case 0: case 1: case 2:
		put(BPF_RAW_INSN(c | alu[rnd(ARRAY_SIZE(alu))] | BPF_X, d, s, 0, 0));
		break;
	case 3: case 4:
		op = alu[rnd(ARRAY_SIZE(alu))];
		put(BPF_RAW_INSN(c | op | BPF_K, d, 0, 0,
				 op == BPF_LSH || op == BPF_RSH || op == BPF_ARSH ? (int)rnd(c == BPF_ALU64 ? 64 : 32) : (int)rval()));
		break;
	case 5:
		op = rnd(2) ? BPF_DIV : BPF_MOD;
		if (rnd(2)) {
			put(BPF_RAW_INSN(c | op | BPF_K, d, 0, rnd(2), divs[rnd(ARRAY_SIZE(divs))]));
		} else {
			s = d == BPF_REG_7 ? BPF_REG_8 : BPF_REG_7;
			put(BPF_RAW_INSN(BPF_ALU64 | BPF_MOV | BPF_K, s, 0, 0, divs[rnd(ARRAY_SIZE(divs))]));
			put(BPF_RAW_INSN(c | op | BPF_X, d, s, rnd(2), 0));
		}
		break;
	case 6:
		switch (rnd(4)) {
		case 0: put(BPF_RAW_INSN(c | BPF_NEG, d, 0, 0, 0)); break;
		case 1: put(BPF_RAW_INSN(BPF_ALU | BPF_END | (rnd(2) ? BPF_TO_BE : BPF_TO_LE), d, 0, 0, 16 << rnd(3))); break;
		case 2: put(BPF_BSWAP(d, 16 << rnd(3))); break;
		default: put(BPF_RAW_INSN(c | BPF_MOV | BPF_X, d, s, 8 << rnd(c == BPF_ALU64 ? 3 : 2), 0));
		}
		break;
	case 7:
		put64(d, rval());
		break;
	case 8: case 9:
		off = place(size, 0, &base);
		put(rnd(2) ? BPF_STX_MEM(size, base, s, off) : BPF_ST_MEM(size, base, off, (int)rval()));
		break;
	case 10: case 11:
		off = place(size, 0, &base);
		put(size != BPF_DW && rnd(3) == 0 ? BPF_LDX_MEMSX(size, d, base, off) : BPF_LDX_MEM(size, d, base, off));
		break;
	case 12:
		if (rnd(3) == 0) {
			off = place(size, 1, &base);
			put(rnd(2) ? BPF_ATOMIC_OP(size, BPF_LOAD_ACQ, d, base, off) : BPF_ATOMIC_OP(size, BPF_STORE_REL, base, s, off));
			break;
		}
		size = rnd(2) ? BPF_W : BPF_DW;
		off = place(size, 1, &base);
		op = aops[rnd(ARRAY_SIZE(aops))];
		if (op == BPF_CMPXCHG && rnd(2)) put(BPF_LDX_MEM(size, BPF_REG_0, base, off));
		put(BPF_ATOMIC_OP(size, op == 0xf0 ? BPF_CMPXCHG : op == 0xe0 ? BPF_XCHG : op, base, d, off));
		break;
	case 13: {
		/* a pointer that is good, or not */
		static const u64 bad[] = { 0, 0x18, 0xdead4ead00000000, 0x7ffff0000000, 0x4000000000000 };
		int mode = size != BPF_DW && rnd(2) ? BPF_PROBE_MEMSX : BPF_PROBE_MEM;

		if (rnd(2)) {
			put(BPF_RAW_INSN(BPF_LDX | mode | size, d, BPF_REG_6, (int)rnd(65000) - 32500, 0));
		} else {
			put64(s = greg(), bad[rnd(ARRAY_SIZE(bad))]);
			put(BPF_RAW_INSN(BPF_LDX | mode | size, d, s, rnd(2) ? 0 : (int)rnd(8000) - 4000, 0));
		}
		exentries++;
		break;
	}
	default:
		if (rnd(3) == 0) { put(BPF_ST_NOSPEC()); break; }
		put_call(um_jit_five);
		for (int i = 1; i <= 5; i++) put64(i, rval());
	}
}

static bool random_program(unsigned long long s)
{
	static const u8 jmps[] = { BPF_JEQ, BPF_JNE, BPF_JGT, BPF_JGE, BPF_JLT, BPF_JLE, BPF_JSGT, BPF_JSGE, BPF_JSLT, BPF_JSLE, BPF_JSET, BPF_JA };
	int units, starts[260], jumps[260], nj = 0, top, i;
	struct bpf_prog *j, *in;
	u64 a, b;

	seed = s * 0x9e3779b97f4a7c15ull + 1;
	for (i = 0; i < 5; i++) rnd(2);
	n = 0;
	exentries = 0;
	depth_ = 16 + 8 * rnd(63);
	units = 5 + rnd(rnd(4) ? 40 : 240);
	put(BPF_MOV64_REG(BPF_REG_6, BPF_REG_1));
	for (i = 0; i < 10; i++) if (i != 6) put64(i, rval());
	put(BPF_ST_MEM(BPF_DW, BPF_REG_6, 32600, 2));		/* turns of the loop around it all */
	top = n;
	for (i = 0; i < units; i++) {
		starts[i] = n;
		if (rnd(5) == 0) {
			int op = jmps[rnd(ARRAY_SIZE(jmps))], x = rnd(2);

			jumps[nj++] = i;
			if (op == BPF_JA) put(rnd(2) ? BPF_JMP_A(0) : BPF_JMP32_A(0));
			else put(BPF_RAW_INSN((rnd(2) ? BPF_JMP : BPF_JMP32) | op | (x ? BPF_X : BPF_K), greg(), x ? greg() : 0, 0, x ? 0 : (int)rval()));
		} else {
			one();
		}
	}
	starts[units] = n;
	for (i = 0; i < nj; i++) {
		int from = starts[jumps[i]], to = starts[jumps[i] + 1 + rnd(units - jumps[i])];
		if (ins[from].code == (BPF_JMP32 | BPF_JA)) ins[from].imm = to - from - 1;
		else ins[from].off = to - from - 1;
	}
	put(BPF_STX_MEM(BPF_DW, BPF_REG_6, BPF_REG_0, 32608));
	put(BPF_LDX_MEM(BPF_DW, BPF_REG_0, BPF_REG_6, 32600));
	put(BPF_ALU64_IMM(BPF_SUB, BPF_REG_0, 1));
	put(BPF_STX_MEM(BPF_DW, BPF_REG_6, BPF_REG_0, 32600));
	put(BPF_JMP_IMM(BPF_JNE, BPF_REG_0, 0, top - n - 1));
	put(BPF_LDX_MEM(BPF_DW, BPF_REG_0, BPF_REG_6, 32608));
	for (i = 1; i < 10; i++) if (i != 6) mix(i);
	for (i = 8; i <= depth_; i += 8) { put(BPF_LDX_MEM(BPF_DW, BPF_REG_1, BPF_REG_10, -i)); mix(BPF_REG_1); }
	put(BPF_EXIT_INSN());

	use_arena = rnd(2);
	j = make("random", true, exentries);
	if (!j) return false;
	bpf_prog_free(j);
	/* once more with the stack it says it has, where the freed one was */
	j = bpf_prog_alloc(bpf_prog_size(n), 0);
	memcpy(j->insnsi, ins, n * sizeof(*ins));
	j->len = n; j->type = BPF_PROG_TYPE_SOCKET_FILTER; j->jit_requested = 1;
	j->aux->stack_depth = depth_; j->aux->num_exentries = exentries;
	j = bpf_prog_select_runtime(j, &i);
	in = make("random", false, exentries);
	memcpy(buf, buf0, BUF);
	b = run64(in, buf + MID);
	memcpy(buf1, buf, BUF);
	memcpy(buf, buf0, BUF);
	a = run64(j, buf + MID);
	bpf_prog_free(j);
	bpf_prog_free(in);
	if (a != b || memcmp(buf, buf1, BUF)) {
		pr_err("FAIL random program %llu: compiled %#lx, interpreted %#lx%s\n", s, (long)a, (long)b, memcmp(buf, buf1, BUF) ? ", memory differs" : "");
		return false;
	}
	return true;
}

/* ---- things that have a known answer ---- */

/* A subprogram tail-calls the main program: all of them count together, on one counter. */
static void test_mixed(void)
{
	struct bpf_array *progs = calloc(1, struct_size(progs, ptrs, 1));
	int start[] = { 0, 0, 0 }, calls = 0;
	struct bpf_prog *fp;

	progs->map.max_entries = 1;
	n = 0;
	put(BPF_LDX_MEM(BPF_W, BPF_REG_2, BPF_REG_1, 0));
	put(BPF_ALU32_IMM(BPF_ADD, BPF_REG_2, 1));
	put(BPF_STX_MEM(BPF_W, BPF_REG_1, BPF_REG_2, 0));
	put(BPF_MOV64_IMM(BPF_REG_6, 70));
	put(BPF_STX_MEM(BPF_DW, BPF_REG_10, BPF_REG_6, -8));
	put(BPF_CALL_REL(4));
	put(BPF_LDX_MEM(BPF_DW, BPF_REG_1, BPF_REG_10, -8));
	put(BPF_ALU64_REG(BPF_ADD, BPF_REG_0, BPF_REG_1));
	put(BPF_ALU64_REG(BPF_ADD, BPF_REG_0, BPF_REG_6));
	put(BPF_EXIT_INSN());
	start[1] = n;
	put64(BPF_REG_2, (u64)progs);
	put(BPF_MOV64_IMM(BPF_REG_6, 1));
	put(BPF_MOV64_IMM(BPF_REG_7, 1));
	put(BPF_MOV64_IMM(BPF_REG_3, 0));
	put(BPF_RAW_INSN(BPF_JMP | BPF_TAIL_CALL, 0, 0, 0, 0));
	put(BPF_MOV64_IMM(BPF_REG_0, 3));
	put(BPF_EXIT_INSN());
	start[2] = n;
	fp = jit_functions(ins, start, 2);
	progs->ptrs[0] = fp;
	u64 got = run64(fp, &calls);
	CHECK(calls == MAX_TAIL_CALL_CNT + 1 && got == 3 + 140 * (MAX_TAIL_CALL_CNT + 1),
	      "tail calls from a function: ran %d times, returned %ld", calls, (long)got);
	free_functions(fp);
	free(progs);
}

/* What the compiler cannot do is left to the interpreter, and nothing is lost over it. */
static void test_fallback(void)
{
	long live = live_allocs;
	struct bpf_prog *fp;
	int err;

	/* 0: more than 1 MiB of code; 1: with a jump over all of it, too far for a conditional branch; 2: no memory */
	for (int k = 0; k < 3; k++) {
		static const char *const what[] = { "a long program", "a jump too far", "no memory for it" };
		int len = k == 2 ? 3 : 300001;
		struct bpf_insn load[] = { BPF_LD_IMM64(BPF_REG_1, 0x1234567812345678) };

		fp = bpf_prog_alloc(bpf_prog_size(len), 0);
		fp->len = len;
		fp->type = BPF_PROG_TYPE_SOCKET_FILTER;
		fp->jit_requested = 1;
		fp->insnsi[0] = BPF_MOV64_IMM(BPF_REG_0, 7);
		fp->insnsi[1] = BPF_MOV64_IMM(BPF_REG_1, 1);
		for (int i = 2; i + 2 < len; i += 2) memcpy(&fp->insnsi[i], load, sizeof(load));
		if (k == 1) {		/* a jump goes 32767 at most: over an unconditional one, and back over everything */
			fp->insnsi[1] = BPF_JMP32_A(len - 5);
			fp->insnsi[2] = fp->insnsi[3] = BPF_EXIT_INSN();
			fp->insnsi[len - 3] = BPF_MOV64_IMM(BPF_REG_1, 0);
			fp->insnsi[len - 2] = BPF_JMP_IMM(BPF_JNE, BPF_REG_1, 0, -32000);
		} else if (len > 3) {
			fp->insnsi[len - 3] = fp->insnsi[len - 2] = BPF_MOV64_IMM(BPF_REG_1, 0);
		}
		fp->insnsi[len - 1] = BPF_EXIT_INSN();
		alloc_fails = k == 2;
		fp = bpf_prog_select_runtime(fp, &err);
		alloc_fails = 0;
		CHECK(!err && fp->jited == !k && run64(fp, NULL) == 7, "%s: compiled %d", what[k], fp->jited);
		bpf_prog_free(fp);
	}
	/* a code nobody knows: refused, not guessed */
	fp = bpf_prog_alloc(bpf_prog_size(2), 0);
	fp->len = 2;
	fp->jit_requested = 1;
	fp->insnsi[0] = BPF_RAW_INSN(BPF_ALU64 | 0xe0, 0, 0, 0, 0);
	fp->insnsi[1] = BPF_EXIT_INSN();
	int was = complaints;
	quiet++;
	fp = bpf_prog_select_runtime(fp, &err);
	quiet--;
	complaints = was;
	CHECK(!fp->jited, "an unknown instruction was compiled");
	bpf_prog_free(fp);
	CHECK(live == live_allocs, "%ld images were lost", live_allocs - live);
}

int main(int argc, char **argv)
{
	int count = argc > 2 ? atoi(argv[2]) : 300;
	unsigned long long from = argc > 3 ? strtoull(argv[3], NULL, 0) : 1;
	const char *why;

	setvbuf(stdout, NULL, _IOLBF, 0);
	workdir = argc > 1 ? argv[1] : ".";
	signal(SIGSEGV, on_segv);
	signal(SIGBUS, on_segv);
	arenas_init();
	for (use_arena = 0; use_arena < 2; use_arena++) {
		printf(" programs %s the text\n", use_arena ? "far from" : "near");
		if (count < 100) quiet = 1;
		in_borrower = use_arena;	/* at boot, and from sysfs: the faults go both ways each time */
		why = um_bpf_jit_test();
		if (why) { printf("FAIL: self test: %s\n", why); return 1; }
		ins = calloc(MAX_LEN, sizeof(*ins));
		test_mixed();
		test_fallback();
		if (first_fail[0]) return 1;
		quiet = 0;
	}
	buf = calloc(1, BUF); buf1 = calloc(1, BUF); buf0 = calloc(1, BUF);
	if ((u64)(buf + MID) % 8) buf += 8 - (u64)(buf + MID) % 8;
	for (int i = 0; i < BUF - 8; i++) buf0[i] = rand() >> 7;
	for (int i = 0; i < count; i++) { in_borrower = i & 1; if (!random_program(from + i)) return 1; }
	CHECK(!live_allocs, "%ld images were never freed", live_allocs);
	if (complaints) return 1;
	printf(" %d random programs agree with the interpreter; %ld instructions run, %ld kinds of them, %ld faults, %ld of them in a borrower\n",
	       count, emu_insns, emu_kinds, emu_faults, borrower_faults);
	return 0;
}
