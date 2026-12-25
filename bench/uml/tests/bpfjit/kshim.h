/* What bpf_jit_comp.c, insn.c, the interpreter and bpf_jit_test.c need of the kernel, on a PC. */
#include <ctype.h>
#include <errno.h>
#include <limits.h>
#include <linux/btf.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include "ubpf.h"		/* include/uapi/linux/bpf.h of the tree */

typedef unsigned char u8; typedef unsigned short u16; typedef unsigned int u32; typedef unsigned long u64;
typedef signed char s8; typedef short s16; typedef int s32; typedef long s64;
typedef u16 u16_1 __attribute__((aligned(1), may_alias)); typedef u32 u32_1 __attribute__((aligned(1), may_alias));
typedef u64 u64_1 __attribute__((aligned(1), may_alias));
#define CONFIG_UML 1
#define CONFIG_64BIT 1
#define CONFIG_BPF_JIT 1
/* IS_ENABLED() as in include/linux/kconfig.h, without modules */
#define __ARG_PLACEHOLDER_1 0,
#define __take_second_arg(__ignored, val, ...) val
#define ___is_defined(val) ____is_defined(__ARG_PLACEHOLDER_##val)
#define ____is_defined(arg1_or_junk) __take_second_arg(arg1_or_junk 1, 0)
#define __is_defined(x) ___is_defined(x)
#define IS_ENABLED(option) __is_defined(option)

#define __force
#define __percpu
#define __always_inline inline __attribute__((always_inline))
#define __maybe_unused __attribute__((unused))
#define __kprobes
#define __ro_after_init
#define noinline __attribute__((noinline))
#undef __aligned
#define __aligned(n) __attribute__((aligned(n)))
#define __annotate_jump_table
#define fallthrough __attribute__((fallthrough))
#define likely(x) (x)
#define unlikely(x) (x)
#define asmlinkage
#define BIT(n) (1UL << (n))
#define BIT_ULL BIT
#define GENMASK(h, l) ((~0UL << (l)) & (~0UL >> (63 - (h))))
#define FIELD_PREP(m, v) (((typeof(m))(v) << __builtin_ctzl(m)) & (m))
#define FIELD_GET(m, r) ((typeof(m))(((r) & (m)) >> __builtin_ctzl(m)))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define BUILD_BUG_ON(c) _Static_assert(!(c), #c)
#undef static_assert
#define static_assert _Static_assert
#define sizeof_field(t, f) sizeof(((t *)0)->f)
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define struct_size(p, f, n) (sizeof(*(p)) + (n) * sizeof((p)->f[0]))
#define round_up(x, y) ((((x) - 1) | ((__typeof__(x))((y) - 1))) + 1)
#define round_down(x, y) ((x) & ~((__typeof__(x))((y) - 1)))
#define ALIGN_DOWN round_down
#define max(a, b) ((a) > (b) ? (a) : (b))
#define min(a, b) ((a) < (b) ? (a) : (b))
#define IS_ALIGNED(x, a) (((x) & ((typeof(x))(a) - 1)) == 0)
#define swap(a, b) do { typeof(a) __t = a; a = b; b = __t; } while (0)
#define READ_ONCE(x) (*(volatile typeof(x) *)&(x))
#define WRITE_ONCE(x, v) (*(volatile typeof(x) *)&(x) = (v))
#define SZ_32 32
#define SZ_64 64
#define SZ_64K 65536
#define SZ_1M 0x100000
#define SZ_2M 0x200000
#define SZ_128M 0x8000000
#define SZ_4K 4096
#define SZ_4G 0x100000000UL
#undef PAGE_SIZE
#define PAGE_SIZE 4096UL
#define NSEC_PER_MSEC 1000000L
#define lower_32_bits(n) ((u32)(n))
#define upper_32_bits(n) ((u32)((n) >> 32))
static inline int fls(u32 x) { return x ? 32 - __builtin_clz(x) : 0; }
static inline int fls64(u64 x) { return x ? 64 - __builtin_clzl(x) : 0; }
static inline unsigned long __ffs(u64 x) { return __builtin_ctzl(x); }
static inline unsigned long __fls(u64 x) { return 63 - __builtin_clzl(x); }
static inline unsigned long __ffs64(u64 x) { return __builtin_ctzl(x); }
static inline u32 ror32(u32 w, unsigned s) { return (w >> (s & 31)) | (w << (-s & 31)); }
static inline unsigned hweight64(u64 x) { return __builtin_popcountl(x); }
#define cpu_to_le32(x) (x)
#define le32_to_cpu(x) (x)
#undef cpu_to_be16
#undef cpu_to_be32
#undef cpu_to_be64
#undef cpu_to_le16
#undef cpu_to_le64
#define cpu_to_be16(x) __builtin_bswap16(x)
#define cpu_to_be32(x) __builtin_bswap32(x)
#define cpu_to_be64(x) __builtin_bswap64(x)
#define cpu_to_le16(x) ((u16)(x))
#define cpu_to_le64(x) ((u64)(x))
#undef __swab16
#undef __swab32
#undef __swab64
#define __swab16(x) __builtin_bswap16(x)
#define __swab32(x) __builtin_bswap32(x)
#define __swab64(x) __builtin_bswap64(x)

/* a complaint of the kernel is a failed test */
static int complaints, quiet;
#define pr_fmt(f) f
#define __print(lvl, fmt, ...) do { if (lvl) complaints++; if (!quiet) printf(fmt, ##__VA_ARGS__); } while (0)
#define pr_err(fmt, ...) __print(1, fmt, ##__VA_ARGS__)
#define pr_warn pr_err
#define pr_err_once pr_err
#define pr_info(fmt, ...) __print(0, "  " fmt, ##__VA_ARGS__)
#define WARN_ON(c) ({ bool __c = !!(c); if (__c) pr_err("WARNING %s:%d %s\n", __FILE__, __LINE__, #c); __c; })
#define WARN_ON_ONCE WARN_ON
#define BUG_ON(c) do { if (c) { fprintf(stderr, "BUG %s:%d %s\n", __FILE__, __LINE__, #c); exit(1); } } while (0)

#define BUG() BUG_ON(1)
#define MAX_ERRNO 4095
#undef ENOTSUPP
#define ENOTSUPP 524
#define IS_ERR(p) ((u64)(p) >= (u64)-MAX_ERRNO)
#define ERR_PTR(e) ((void *)(long)(e))
#define GFP_KERNEL 0
#define GFP_USER 0
#define kzalloc(s, g) calloc(1, s)
#define kvcalloc(a, b, g) calloc(a, b)
#define kzalloc_obj(o) calloc(1, sizeof(o))
#define kvzalloc_objs(t, c) calloc(c, sizeof(t))
#define kfree free
#define kvfree free
static char *vm_page;			/* all of vmalloc space: one page, and a guard page behind it */
static void *vmalloc(size_t n)
{
	if (vm_page || n != PAGE_SIZE) abort();
	vm_page = mmap(NULL, 2 * PAGE_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	mprotect(vm_page + PAGE_SIZE, PAGE_SIZE, PROT_NONE);
	return vm_page;
}
static void vfree(void *p) { munmap(p, 2 * PAGE_SIZE); vm_page = NULL; }
static inline int strscpy_(char *d, const char *s, size_t n) { return snprintf(d, n, "%s", s); }
#define strscpy(d, s) strscpy_(d, s, sizeof(d))
static void memset32(void *d, u32 v, size_t n) { for (u32 *p = d; n--; ) *p++ = v; }
#define __alloc_percpu_gfp(s, a, g) calloc(1, s)
#define free_percpu free
#define per_cpu_ptr(p, c) (p)
#define for_each_possible_cpu(c) for (c = 0; c < 1; c++)

/* one CPU; a task is only its address */
struct pt_regs;
struct faultinfo { u64 addr; };
struct task_struct { struct { struct pt_regs *segv_regs; void *segv_continue; struct { struct faultinfo faultinfo; } arch; } thread; int pagefault_disabled; void *mm; } the_task;
#define current (&the_task)
#define raw_smp_processor_id() 0
#define num_online_cpus() 1
#define migrate_disable() do { } while (0)
#define migrate_enable() do { } while (0)
static void on_each_cpu(void (*f)(void *), void *p, int w) { (void)w; f(p); }
#define kick_all_cpus_sync() do { } while (0)
static u64 ktime_get_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000UL + t.tv_nsec; }
#define div_u64(a, b) ((u64)(a) / (u64)(b))
#define div64_u64(a, b) ((u64)(a) / (u64)(b))
#define div64_s64(a, b) ((s64)(a) / (s64)(b))
#define div64_u64_rem(a, b, r) (*(r) = (u64)(a) % (u64)(b))
#define do_div(n, b) ({ u32 __b = (b), __r = (n) % __b; (n) = (n) / __b; __r; })
#define barrier_nospec() do { } while (0)
#define smp_load_acquire(p) (*(p))
#define smp_store_release(p, v) (*(p) = (v))

typedef struct { int counter; } atomic_t;
typedef struct { s64 counter; } atomic64_t;
#define atomic_inc(v) ((v)->counter++)
#define atomic_read(v) ((v)->counter)
#define AT(name, op) \
static int atomic_fetch_##name(u32 a, atomic_t *v) { return __atomic_fetch_##op(&v->counter, a, 5); } \
static s64 atomic64_fetch_##name(u64 a, atomic64_t *v) { return __atomic_fetch_##op(&v->counter, a, 5); } \
static void atomic_##name(u32 a, atomic_t *v) { atomic_fetch_##name(a, v); } \
static void atomic64_##name(u64 a, atomic64_t *v) { atomic64_fetch_##name(a, v); }
AT(add, add) AT(and, and) AT(or, or) AT(xor, xor)
#define atomic_xchg(v, n) __atomic_exchange_n(&(v)->counter, n, 5)
#define atomic64_xchg(v, n) __atomic_exchange_n(&(v)->counter, n, 5)
#define atomic_cmpxchg(v, o, n) __sync_val_compare_and_swap(&(v)->counter, o, n)
#define atomic64_cmpxchg(v, o, n) __sync_val_compare_and_swap(&(v)->counter, o, n)

/* include/linux/bpf.h and filter.h, as far as it matters: the compiler takes the offsets from here */
#define MAX_BPF_REG __MAX_BPF_REG
struct bpf_map { u32 max_entries; };
struct bpf_array { struct bpf_map map; u32 elem_size; union { char value[0]; void *ptrs[0]; }; };
struct bpf_verifier_env;
struct exception_table_entry { int insn, fixup; short type, data; };
#define EX_TYPE_BPF 4
struct bpf_prog;
struct bpf_prog_aux {
	u32 stack_depth, num_exentries, func_idx, real_func_cnt, func_cnt;
	bool exception_boundary, exception_cb, jits_use_priv_stack, tail_call_reachable;
	struct exception_table_entry *extable;
	struct bpf_prog **func;
	void *jit_data, *arena;
	void *priv_stack_ptr;
	struct bpf_prog *prog;
};
struct bpf_prog {
	u16 pages;
	bool jited, jit_requested, is_func;
	enum bpf_prog_type type;
	u32 len, jited_len;
	struct bpf_prog_aux *aux;
	u64 (*bpf_func)(const void *ctx, const struct bpf_insn *insn);
	struct bpf_insn insnsi[];
};
struct bpf_func_proto { u64 (*func)(u64, u64, u64, u64, u64); };
#define BPF_CALL_5(name, t1, a, t2, b, t3, c, t4, d, t5, e) static u64 name(t1 a, t2 b, t3 c, t4 d, t5 e)
static u64 get_task(u64 a, u64 b, u64 c, u64 d, u64 e) { (void)a; (void)b; (void)c; (void)d; (void)e; return (u64)current; }
static u64 get_cpu(u64 a, u64 b, u64 c, u64 d, u64 e) { (void)a; (void)b; (void)c; (void)d; (void)e; return 0; }
const struct bpf_func_proto bpf_get_current_task_proto = { get_task }, bpf_get_smp_processor_id_proto = { get_cpu };
u64 __bpf_call_base(u64 a, u64 b, u64 c, u64 d, u64 e) { (void)a; (void)b; (void)c; (void)d; (void)e; return 0; }
#define MAX_TAIL_CALL_CNT 33
#define MAX_BPF_FUNC_REG_ARGS 5
static bool bpf_is_ldimm64(const struct bpf_insn *i) { return i->code == (BPF_LD | BPF_IMM | BPF_DW); }
static bool bpf_pseudo_func(const struct bpf_insn *i) { return bpf_is_ldimm64(i) && i->src_reg == BPF_PSEUDO_FUNC; }
static bool bpf_pseudo_call(const struct bpf_insn *i) { return i->code == (BPF_JMP | BPF_CALL) && i->src_reg == BPF_PSEUDO_CALL; }
static bool bpf_atomic_is_load_store(const struct bpf_insn *i) { return i->imm == BPF_LOAD_ACQ || i->imm == BPF_STORE_REL; }
static bool bpf_is_subprog(const struct bpf_prog *p) { return p->aux->func_idx != 0; }
static bool bpf_prog_was_classic(const struct bpf_prog *p) { return p->type == BPF_PROG_TYPE_UNSPEC; }
#define bpf_insn_is_indirect_target(e, p, i) (false)
#define bpf_out_stack_arg_cnt(e, p) 0
#define bpf_arena_get_user_vm_start(a) 0
#define bpf_arena_get_kern_vm_start(a) 0
#define bpf_prog_fill_jited_linfo(p, o) do { } while (0)
#define bpf_prog_update_insn_ptrs(p, o, i) do { } while (0)
#define bpf_prog_kallsyms_add(p) do { } while (0)
#define bpf_prog_kallsyms_del(p) do { } while (0)
#define bpf_prog_kallsyms_verify_off(p) true
#define bpf_jit_get_prog_name(p) "prog"
#define bpf_jit_dump(a, b, c, d) do { } while (0)
#define cfi_get_offset() 0
#define cfi_bpf_hash 0
#define cfi_bpf_subprog_hash 0
#define VMALLOC_START 0UL
#define VMALLOC_END (1UL << 30)
#define arch_bpf_timed_may_goto 0
#define cpus_have_cap(c) (false)
#define alternative_has_cap_likely(c) (false)
static int bpf_jit_enable = 1;
static bool um_bpf_jit_here(void) { return true; }

/* asm/brk-imm.h, asm/debug-monitors.h */
#define FAULT_BRK_IMM 0x100
#define KPROBES_BRK_IMM 0x004
#define KPROBES_BRK_SS_IMM 0x006
#define UPROBES_BRK_IMM 0x005
#define KRETPROBES_BRK_IMM 0x007
#define DBG_ESR_EVT_BRK 6
