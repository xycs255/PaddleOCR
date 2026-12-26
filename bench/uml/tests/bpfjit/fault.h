/*
 * Who asks for the exception table: a load that faults goes through the kernel's own segv() (arch/um/kernel/trap.c),
 * or, in a borrower of the co-hosted mode, cohost_kernel_fault() (arch/um/os-Linux/cohost.c), with the emulated
 * registers as the signal frame. Only what they call is made up here.
 */
#define CONFIG_UML_ARM64 1
static int in_borrower;
static long borrower_faults;
static int um_bpf_jit_used = 1;

/* arch/arm64/um/bpf_jit.c: the registers of a fault */
#include "fixup.inc"

/* one page of vmalloc space from init_mm's tables into this process */
static int map_vm_page(u64 a)
{
	/* the kernel's walk takes bits 39 to 47 of anything for an index: it must not be asked for that */
	if (!um_in_kernel_vm(a)) { fprintf(stderr, "FAIL: %#lx is looked up in init_mm\n", (long)a); return -ENOMEM; }
	if (!vm_page || a < (u64)vm_page || a >= (u64)vm_page + PAGE_SIZE) return -EFAULT;
	mprotect(vm_page, PAGE_SIZE, PROT_READ | PROT_WRITE);
	return 0;
}

/* ---- the kernel process ---- */

struct uml_pt_regs { int x; };
struct pt_regs { struct uml_pt_regs regs; };
#define FAULT_WRITE(fi) 0
#define FAULT_ADDRESS(fi) ((fi).addr)
#define SEGV_IS_FIXABLE(fi) 1
#define TASK_SIZE 0x3000000UL		/* below everything of the kernel */
#define __user
#define um_tlb_kernel_syncing() 0
#define um_tlb_map_kernel_page map_vm_page
#define um_tlb_sync(mm) 0
#define um_tlb_kernel_fault(a) 0
#define report_enomem() do { } while (0)
#define os_cohost_kvm_tracking() use_arena	/* once without, once with borrowers around */
#define os_cohost_kvm_catch_up() do { } while (0)
#define kvm_fault_stuck(a) 1
#define segv_dead(what, err, mc) DIE("segv(): %s, %d", what, err)
#define show_regs(r) do { } while (0)
#define show_segv_info(r) do { } while (0)
#define panic(fmt, ...) DIE("segv(): " fmt, ##__VA_ARGS__)
#define handle_page_fault(...) (-EFAULT)
#define arch_fixup(ip, regs) 0
#define force_sig_fault(...) DIE("segv(): a signal for the guest")
#include "segv.inc"

/* ---- a borrower ---- */

struct cohost_perproc {
	int kdepth, (*kfault)(unsigned long addr, unsigned long ip), crash;
	unsigned long kf_addr, kf_pc, kf_entries, kf_n, entries;
};
static int kfault(unsigned long addr, unsigned long ip) { (void)ip; return map_vm_page(addr); }
static struct cohost_perproc the_pp = { .kfault = kfault };
#define OS_CRASH_LOST 0
#define os_crash_mc(kind, what, ...) 1
#define mcontext_t struct emu
#include "bfixup.inc"		/* cohost_nofault_target(), cohost_bpf_fixup() of kernel/cohost.c */
static int ipi_open;			/* 0130, tests/softipi */
#include "kfault.inc"		/* cohost_kernel_fault() */
#undef mcontext_t

static void host_fault(u64 a)
{
	if (in_borrower) {
		siginfo_t si = { .si_code = 1 };
		int err;

		si.si_addr = (void *)a;
		borrower_faults++;
		err = cohost_kernel_fault(&the_pp, SIGSEGV, &si, E);
		if (err) DIE("the borrower is lost: address %#lx, pc %#lx, err %d", (long)a, (long)E->pc, err);
	} else {
		struct pt_regs regs;

		segv((struct faultinfo){ a }, E->pc, 0, &regs.regs, E);
	}
}

/* arch/arm64/um/bpf_jit.c: in the other kind of process, where the page of vmalloc space is not mapped yet */
static int um_bpf_jit_elsewhere(void (*fn)(void *), void *arg)
{
	in_borrower = !in_borrower;
	mprotect(vm_page, PAGE_SIZE, PROT_NONE);
	fn(arg);
	in_borrower = !in_borrower;
	return 0;
}
