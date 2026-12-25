#!/bin/bash
# check-bpfjit.sh - host test of the eBPF JIT of patch 0129, cloud only. Never boots anything.
# arch/arm64/net/bpf_jit_comp.c and insn.c are compiled for the PC, unchanged but for the trampolines (not used under
# UML), and make arm64 code. objdump decodes it, a small emulator (emu.h) runs it, and the kernel's own interpreter has
# to come to the same: for the self test of the kernel (arch/arm64/um/bpf_jit_test.c, all of it but the verifier) and
# for random programs. Then broken compilers and broken fault handlers, which have to be noticed.
# A load that faults goes through the kernel's segv() or, as in a borrower, through its cohost_kernel_fault(), see
# fault.h: the functions themselves, with made up page tables around them.
# Not covered: the way of a real SIGSEGV to these two (the handlers' entry, the signal frame, TLS and stacks), what they
# call to map a page, cohost_borrow() and the work item that bring the self test into the other kind of process,
# caches, several CPUs, whether the host lets the memory run. That is for the self test on the phone.
#
# usage: bash bench/uml/tests/bpfjit/check-bpfjit.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src; COUNT=<random programs>, SEED=<the first>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/inc"
[ "$(uname -m)" = x86_64 ] || { echo "SKIP: needs an x86-64 host" >&2; exit 0; }
command -v aarch64-linux-gnu-objdump > /dev/null || { echo "SKIP: needs aarch64-linux-gnu-objdump (binutils-aarch64-linux-gnu)" >&2; exit 0; }
J="$S/arch/arm64/net/bpf_jit_comp.c"
[ -s "$S/arch/arm64/um/bpf_jit_test.c" ] || { echo "FAIL: no JIT in $S (KSRC= names a kernel tree with patch 0129)" >&2; exit 1; }

I="$OUT/inc"
noinc() { sed '/^#[[:space:]]*include/d' "$1"; }
sed 's/__user//g' "$S/include/uapi/linux/bpf.h" > "$I/ubpf.h"
sed -n '/^#define BPF_REG_ARG1/,/^#define BPF_SIZEOF/p' "$S/include/linux/filter.h" | sed '$d' > "$I/filter.inc"
noinc "$S/arch/arm64/include/asm/insn-def.h" > "$I/insn-def.inc"
noinc "$S/arch/arm64/include/asm/insn.h" > "$I/insn-h.inc"
noinc "$S/arch/arm64/lib/insn.c" > "$I/insn-c.inc"
noinc "$S/arch/arm64/net/bpf_jit.h" > "$I/bpf_jit-h.inc"
noinc "$S/arch/arm64/um/bpf_jit_test.c" | sed 's/^#define pr_fmt.*//; /^int kern_sys_bpf/d; /^extern const struct bpf_func_proto/d' > "$I/selftest.inc"
sed -n '/^int um_bpf_fixup(/,/^}/p' "$S/arch/arm64/um/bpf_jit.c" > "$I/fixup.inc"
sed -n '/^unsigned long segv(/,/^}/p' "$S/arch/um/kernel/trap.c" > "$I/segv.inc"
sed -n '/^unsigned long cohost_nofault_target(/,/^}/p; /^int cohost_bpf_fixup(/,/^}/p' "$S/arch/um/kernel/cohost.c" > "$I/bfixup.inc"
sed -n '/^#define KF_AGAIN/,/^}/p' "$S/arch/um/os-Linux/cohost.c" > "$I/kfault.inc"
sed -n '/^bool um_bpf_jit __read_mostly/,/^late_initcall/p' "$S/arch/arm64/um/bpf_jit.c" > "$I/switch.inc"
# whoever resolves a fault of kernel code has to ask, or a bad pointer in a program ends the task, or the kernel
grep -q 'um_bpf_fixup(ip, mc)' "$I/segv.inc" || { echo "FAIL: segv() does not ask um_bpf_fixup()" >&2; exit 1; }
grep -q 'um_bpf_fixup(ip, mc)' "$I/bfixup.inc" && grep -q 'cohost_bpf_fixup(' "$I/kfault.inc" ||
	{ echo "FAIL: a borrower's cohost_kernel_fault() does not ask um_bpf_fixup()" >&2; exit 1; }
{ echo 'static bool bpf_jit_supports_far_kfunc_call(void) { return true; }'
  echo 'static int bpf_get_kfunc_addr(const struct bpf_prog *p, u32 id, u16 off, u8 **a) { return -22; }'
  sed -n '/^int bpf_jit_get_func_addr/,/^}/p' "$S/kernel/bpf/core.c"; } > "$I/getaddr.inc"
{ sed -n '/^#define BPF_INSN_MAP(/,/^	INSN_3(LD, IMM, DW)/p' "$S/kernel/bpf/core.c"
  grep '^#define \(BPF_R[0-9]\|DST\|SRC\|FP\|AX\|ARG1\|CTX\|OFF\|IMM\)[[:space:]]' "$S/kernel/bpf/core.c" | grep -v 'OFF\|IMM'
  sed -n '/^static u32 abs_s32/,/^}/p; /^static u64 ___bpf_prog_run(/,/^}/p' "$S/kernel/bpf/core.c"; } > "$I/interp.inc"
# without the trampolines, which need the BTF of the kernel
sed '/^asm ($/,/^);$/d; /^static void invoke_bpf_prog(/,/^bool bpf_jit_supports_ptr_xchg/{/^bool bpf_jit_supports_ptr_xchg/!d}' "$J" |
	sed '/^#[[:space:]]*include/d; s/^#define pr_fmt.*//' > "$I/comp.inc"
for f in "$I"/*.inc; do [ "$(wc -l < "$f")" -gt 3 ] || { echo "FAIL: $f: not found where it was in the tree" >&2; exit 1; }; done
grep -q '^bool bpf_jit_supports_ptr_xchg' "$I/comp.inc" || { echo "FAIL: the end of the trampolines is not where it was" >&2; exit 1; }

B() { gcc -std=gnu11 -D_GNU_SOURCE -g -O1 -falign-functions=16 -w -fno-strict-aliasing -fwrapv -fno-pie -no-pie -fcf-protection=none -I"$1" -I"$I" -I"$HERE" -o "$2" "$HERE/bpfjit_test.c"; }
gcc -std=gnu11 -Wall -Wno-unused-variable -Wno-unused-function -I"$I" -o "$OUT/switch" "$HERE/switch_test.c"
"$OUT/switch" || exit 1
B "$I" "$OUT/bpfjit"
mkdir -p "$OUT/run"
"$OUT/bpfjit" "$OUT/run" "${COUNT:-1000}" "${SEED:-1}" || { echo "FAIL" >&2; exit 1; }

# broken compilers and fault handlers: each has to fail, or the test sees nothing
broken() {
	local what="$1" d="$OUT/broken" f="${3:-comp}.inc"
	rm -rf "$d"; mkdir -p "$d"
	sed "$2" "$I/$f" > "$d/$f"
	! cmp -s "$d/$f" "$I/$f" || { echo "FAIL: '$what' changed nothing" >&2; exit 1; }
	B "$d" "$d/bpfjit"
	if (timeout 120 "$d/bpfjit" "$d" 60 > "$d/log" 2>&1 || exit 1) 2> /dev/null; then echo "FAIL: not noticed: $what" >&2; exit 1; fi
	echo " noticed: $what ($(grep -m1 -a 'FAIL' "$d/log" | cut -c1-90 || echo crashed))"
}
broken 'addresses of the kernel with ones on top, as on hardware' 's/IS_ENABLED(CONFIG_UML)) {/0) {/'
broken 'tail calls into the wrong place of the prologue' 's/2 + PAC_INSNS + 4)/2 + PAC_INSNS + 3)/'
broken 'one tail call too many' 's/emit_a64_mov_i64(tmp, MAX_TAIL_CALL_CNT, ctx)/emit_a64_mov_i64(tmp, MAX_TAIL_CALL_CNT + 1, ctx)/'
broken 'a fault clears another register' 's/FIELD_PREP(BPF_FIXUP_REG_MASK, dst_reg)/FIELD_PREP(BPF_FIXUP_REG_MASK, 9)/'
broken 'no entry for a load that can fault' 's/pc = (unsigned long)&ctx->ro_image\[ctx->idx - 1\]/pc = (unsigned long)\&ctx->ro_image[ctx->idx]/'
broken 'signed and unsigned compare mixed up' 's/jmp_cond = A64_COND_GT;/jmp_cond = A64_COND_HI;/'
broken 'one callee-saved register is not restored' 's/emit(A64_POP(reg1, reg2, A64_SP), ctx);/emit(A64_POP(reg1, A64_ZR, A64_SP), ctx);/'
broken 'segv() does not ask for the entry' 's/um_bpf_fixup(ip, mc)/0/' segv
broken 'segv() does not ask for a hole in vmalloc space' 's/um_bpf_fixup(ip, NULL)/0/' segv
broken 'a borrower does not ask at all' 's/cohost_bpf_fixup(addr, mc->pc, mc, [0er]*)/0/' kfault
broken 'a borrower looks up what is no address' 's/cohost_bpf_fixup(addr, mc->pc, mc, 0)/0/' kfault
broken 'a borrower does not ask for a hole in vmalloc space' 's/cohost_bpf_fixup(addr, mc->pc, mc, err)/0/' kfault
broken 'a page a borrower has not mapped yet reads as 0' 's/ || (!err && um_in_kernel_vm(addr))//' bfixup
# the same for the switch: the lock held over the test, as param_ops do by default
sed '/kernel_param_\(un\)\?lock(THIS_MODULE);/d' "$I/switch.inc" > "$OUT/broken/switch.inc"
gcc -std=gnu11 -w -I"$OUT/broken" -o "$OUT/broken/switch" "$HERE/switch_test.c"
if "$OUT/broken/switch" > /dev/null; then echo "FAIL: not noticed: the param lock is held over the self test" >&2; exit 1; fi
echo " noticed: the param lock is held over the self test"
rm -rf "$OUT/broken"
echo "check-bpfjit: ok"
