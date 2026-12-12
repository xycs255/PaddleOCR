// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * KernelPatch（KPM）在 UML 内核里：内核这边。
 *
 * KP 本体（kp_blob.o，按 KP 自己的头文件单独编译，符号带 kpumlkp_ 前缀）只需要内核给它几样东西，
 * 都在 kpuml_ops 里：符号查找、printk、current、关中断、改代码、刷指令缓存、一块可读写可执行的内存、
 * 精确的结构体偏移。开机时（late_initcall，早于用户态和 KernelSU 的 .ko）交给 KP 初始化。
 *
 * SukiSU 的 kernelsu.ko 通过 kpuml_sukisu_call()（导出给模块）调 KP 的 KPM 分发，
 * 相当于真机上它调 KP 挂在 __arm64_sys_truncate 上的内核间 supercall。
 */
#include <linux/kernel.h>
#include <linux/init.h>
#include <linux/module.h>
#include <linux/kallsyms.h>
#include <linux/random.h>
#include <linux/memblock.h>
#include <linux/execmem.h>
#include <linux/sched.h>
#include <linux/sched/task.h>
#include <linux/cred.h>
#include <linux/mm_types.h>
#include <linux/stop_machine.h>
#include <linux/cpumask.h>
#include <linux/printk.h>
#include <linux/version.h>
#include <linux/irqflags.h>
#include <linux/preempt.h>
#include <asm/sections.h>

#include "kpuml_abi.h"

/* arch/um/include/shared/os.h：宿主 mprotect */
extern int os_protect_memory(void *addr, unsigned long len, int r, int w, int x);

#define KPUML_POOL_SIZE (8UL << 20)

static void *kpuml_get_current_task(void)
{
	return current;
}

static void kpuml_set_current_task(void *task)
{
	/* UML 的 current 就是 cpu_tasks[当前 CPU]（arch/um/include/asm/current.h）；
	 * 真机上 KP 换 sp_el0，效果一样：之后 current 指向 task，直到换回来。 */
	cpu_tasks[raw_smp_processor_id()] = task;
}

static unsigned long kpuml_irq_save(void)
{
	unsigned long flags;

	local_irq_save(flags);
	return arch_irqs_disabled_flags(flags) ? 0x80 : 0;
}

static void kpuml_irq_restore(unsigned long flags)
{
	if (flags & 0x80)
		local_irq_disable();
	else
		local_irq_enable();
}

/* 宿主用户态可以做的缓存维护：dc cvau + ic ivau（Linux 宿主开了 SCTLR_EL1.UCI） */
static void kpuml_flush_icache(unsigned long start, unsigned long end)
{
	u64 ctr;
	unsigned long a, dline, iline;

	if (start >= end)
		return;
	asm volatile("mrs %0, ctr_el0" : "=r"(ctr));
	dline = 4UL << ((ctr >> 16) & 0xf);
	iline = 4UL << (ctr & 0xf);
	for (a = start & ~(dline - 1); a < end; a += dline)
		asm volatile("dc cvau, %0" : : "r"(a) : "memory");
	asm volatile("dsb ish" : : : "memory");
	for (a = start & ~(iline - 1); a < end; a += iline)
		asm volatile("ic ivau, %0" : : "r"(a) : "memory");
	asm volatile("dsb ish\n\tisb" : : : "memory");
}

/*
 * 写一条指令（或一个 4 字节数据）。UML 内核镜像是宿主进程里的普通 ELF 映射：
 * 代码段 r-x、mark_rodata_ro() 之后的只读数据 r--，临时 mprotect 成可写再改回去。
 * 其他地址（数据段里的 sys_call_table、vmalloc 出来的模块和 KP 自己的内存）本来就可写。
 */
static void kpuml_write_one(void *addr, u32 val)
{
	unsigned long a = (unsigned long)addr, pg = a & PAGE_MASK;
	unsigned long len = ((a + 4 + PAGE_SIZE - 1) & PAGE_MASK) - pg;

	if (core_kernel_text(a)) {
		os_protect_memory((void *)pg, len, 1, 1, 1);
		WRITE_ONCE(*(u32 *)addr, val);
		os_protect_memory((void *)pg, len, 1, 0, 1);
	} else if (is_kernel_rodata(a)) {
		os_protect_memory((void *)pg, len, 1, 1, 0);
		WRITE_ONCE(*(u32 *)addr, val);
		/* 开机阶段 rodata 还没设只读（__ro_after_init 还要写），那时就不改回去 */
		if (system_state >= SYSTEM_RUNNING)
			os_protect_memory((void *)pg, len, 1, 0, 0);
	} else {
		WRITE_ONCE(*(u32 *)addr, val);
	}
	kpuml_flush_icache(a, a + 4);
}

struct kpuml_patch {
	void **addrs;
	const unsigned int *vals;
	int cnt;
};

static int kpuml_patch_cb(void *arg)
{
	struct kpuml_patch *p = arg;
	int i;

	for (i = 0; i < p->cnt; i++)
		kpuml_write_one(p->addrs[i], p->vals[i]);
	return 0;
}

static int kpuml_patch_text(void *addrs[], const unsigned int values[], int cnt)
{
	struct kpuml_patch p = { .addrs = addrs, .vals = values, .cnt = cnt };
	int i;

	for (i = 0; i < cnt; i++)
		if ((unsigned long)addrs[i] & 3)
			return -EINVAL;
	/* 多核：其他 CPU 停在 stop_machine 里，不会执行到写了一半的跳转。不能睡眠的上下文只能直接写。 */
	if (num_online_cpus() > 1 && !irqs_disabled() && preemptible())
		return stop_machine(kpuml_patch_cb, &p, cpu_online_mask);
	return kpuml_patch_cb(&p);
}

static int kpuml_vsnprintf(char *buf, unsigned long size, const char *fmt, va_list args)
{
	return vsnprintf(buf, size, fmt, args);
}

#define OFF(type, field) ((short)offsetof(type, field))

static void kpuml_fill_offsets(struct kpuml_offsets *o)
{
	memset(o, 0xff, sizeof(*o)); /* 没有的字段 = -1 */

	o->task_pid = OFF(struct task_struct, pid);
	o->task_tgid = OFF(struct task_struct, tgid);
	o->task_thread_pid = OFF(struct task_struct, thread_pid);
	o->task_ptracer_cred = OFF(struct task_struct, ptracer_cred);
	o->task_real_cred = OFF(struct task_struct, real_cred);
	o->task_cred = OFF(struct task_struct, cred);
	o->task_comm = OFF(struct task_struct, comm);
	o->task_fs = OFF(struct task_struct, fs);
	o->task_files = OFF(struct task_struct, files);
#ifdef CONFIG_AUDIT
	o->task_loginuid = OFF(struct task_struct, loginuid);
	o->task_sessionid = OFF(struct task_struct, sessionid);
#endif
	o->task_seccomp = OFF(struct task_struct, seccomp);
#ifdef CONFIG_SECURITY
	o->task_security = OFF(struct task_struct, security);
#endif
	o->task_stack = OFF(struct task_struct, stack);
	o->task_tasks = OFF(struct task_struct, tasks);
	o->task_mm = OFF(struct task_struct, mm);
	o->task_active_mm = OFF(struct task_struct, active_mm);

	o->cred_usage = OFF(struct cred, usage);
	o->cred_uid = OFF(struct cred, uid);
	o->cred_gid = OFF(struct cred, gid);
	o->cred_suid = OFF(struct cred, suid);
	o->cred_sgid = OFF(struct cred, sgid);
	o->cred_euid = OFF(struct cred, euid);
	o->cred_egid = OFF(struct cred, egid);
	o->cred_fsuid = OFF(struct cred, fsuid);
	o->cred_fsgid = OFF(struct cred, fsgid);
	o->cred_securebits = OFF(struct cred, securebits);
	o->cred_cap_inheritable = OFF(struct cred, cap_inheritable);
	o->cred_cap_permitted = OFF(struct cred, cap_permitted);
	o->cred_cap_effective = OFF(struct cred, cap_effective);
	o->cred_cap_bset = OFF(struct cred, cap_bset);
	o->cred_cap_ambient = OFF(struct cred, cap_ambient);
	o->cred_user = OFF(struct cred, user);
	o->cred_user_ns = OFF(struct cred, user_ns);
	o->cred_ucounts = OFF(struct cred, ucounts);
	o->cred_group_info = OFF(struct cred, group_info);
#ifdef CONFIG_KEYS
	o->cred_session_keyring = OFF(struct cred, session_keyring);
	o->cred_process_keyring = OFF(struct cred, process_keyring);
	o->cred_thread_keyring = OFF(struct cred, thread_keyring);
	o->cred_request_key_auth = OFF(struct cred, request_key_auth);
#endif
#ifdef CONFIG_SECURITY
	o->cred_security = OFF(struct cred, security);
#endif
	o->cred_rcu = OFF(struct cred, rcu);

	o->mm_mmap_base = OFF(struct mm_struct, mmap_base);
	o->mm_task_size = OFF(struct mm_struct, task_size);
	o->mm_pgd = OFF(struct mm_struct, pgd);
	o->mm_map_count = OFF(struct mm_struct, map_count);
	o->mm_total_vm = OFF(struct mm_struct, total_vm);
	o->mm_locked_vm = OFF(struct mm_struct, locked_vm);
	o->mm_pinned_vm = OFF(struct mm_struct, pinned_vm);
	o->mm_data_vm = OFF(struct mm_struct, data_vm);
	o->mm_exec_vm = OFF(struct mm_struct, exec_vm);
	o->mm_stack_vm = OFF(struct mm_struct, stack_vm);
	o->mm_start_code = OFF(struct mm_struct, start_code);
	o->mm_end_code = OFF(struct mm_struct, end_code);
	o->mm_start_data = OFF(struct mm_struct, start_data);
	o->mm_end_data = OFF(struct mm_struct, end_data);
	o->mm_start_brk = OFF(struct mm_struct, start_brk);
	o->mm_brk = OFF(struct mm_struct, brk);
	o->mm_start_stack = OFF(struct mm_struct, start_stack);
	o->mm_arg_start = OFF(struct mm_struct, arg_start);
	o->mm_arg_end = OFF(struct mm_struct, arg_end);
	o->mm_env_start = OFF(struct mm_struct, env_start);
	o->mm_env_end = OFF(struct mm_struct, env_end);

	o->thread_size = THREAD_SIZE;
	o->stack_end_offset = 0; /* 栈向下长，end_of_stack(task) = task->stack */
}

/*
 * 链 bionic 的内核里，和 libc 重名的内核函数在目标文件上被改名成 kernel_<名>
 * （arch/arm64/um/bionic-syms.redef + link-vmlinux.sh），不带前缀的名字是 bionic 自己的：
 * kallsyms_lookup_name("snprintf") 拿到的是 libc 的 snprintf，KP 拿它格式化
 * （KPM VERSION 的 "%u (%s)"）会在 __strlen_chk 里崩。KP 和 KPM 按名字找内核函数时，
 * 先看有没有 kernel_<名>。glibc 版不改名，这些名字本来就只有一份。
 * 例外：下面这些是内核里本来就同时有 X 和 kernel_X 的两个不同函数（glibc 版里也成对），不能跳。
 */
static const char *const kpuml_name_pairs[] = {
	"add_sysfs_param", "attr_group", "param_lock", "read_file", "sock_shutdown", "thread",
};

/*
 * 栈保护：真机 arm64 内核（GKI 开 CONFIG_STACKPROTECTOR_STRONG）有 __stack_chk_guard 和 __stack_chk_fail，
 * 默认参数（比如 Ubuntu 的 gcc）编的 KPM 会引用它们。KP 加载 KPM 时只在 KP 自己导出的符号里找，
 * 所以这两个放在 KP 里（kpside/uml_start.c 定义并导出），守卫值在这里开机随机。
 */
extern unsigned long kpumlkp___stack_chk_guard;

/*
 * KP 的内存池（KPM 代码、钩子跳板都在里面）。KPM 用 BL（±128MB）直接调 KP 导出的函数，
 * 真机上 KP 的内存紧挨着内核；UML 的模块区（vmalloc）在物理内存后面，离内核代码好几 GB，
 * 会报 "overflow in relocation type 283"。所以开机时（setup_arch 里，物理内存刚建好）
 * 从紧挨内核的低端物理内存里预留一块。UML 的物理内存整段按可读写可执行映射，能直接放代码。
 */
#define KPUML_POOL_REACH (96UL << 20)
static void *kpuml_early_pool;

void __init kpuml_reserve_pool(void);
void __init kpuml_reserve_pool(void)
{
	phys_addr_t p = memblock_phys_alloc_range(KPUML_POOL_SIZE, PAGE_SIZE, 0,
						 __pa(_text) + KPUML_POOL_REACH);

	if (p)
		kpuml_early_pool = __va(p);
}

static unsigned long kpuml_lookup_name(const char *name)
{
	char alt[KSYM_NAME_LEN];
	unsigned long addr, k;
	int i;

	addr = kallsyms_lookup_name(name);

	if (!addr || !name || strlen(name) + sizeof("kernel_") > sizeof(alt))
		return addr;
	for (i = 0; i < ARRAY_SIZE(kpuml_name_pairs); i++)
		if (!strcmp(name, kpuml_name_pairs[i]))
			return addr;
	strcpy(alt, "kernel_");
	strcat(alt, name);
	k = kallsyms_lookup_name(alt);
	return k ? k : addr;
}

static struct kpuml_ops kpuml_ops;
static bool kpuml_ready;

long kpuml_sukisu_call(unsigned long op, unsigned long a1, unsigned long a2, unsigned long a3, unsigned long a4);
long kpuml_sukisu_call(unsigned long op, unsigned long a1, unsigned long a2, unsigned long a3, unsigned long a4)
{
	if (!kpuml_ready)
		return -EOPNOTSUPP;
	return kpumlkp_kpuml_sukisu_call(op, a1, a2, a3, a4);
}
EXPORT_SYMBOL_GPL(kpuml_sukisu_call);

static int __init kpuml_init(void)
{
	struct kpuml_ops *o = &kpuml_ops;
	unsigned long kc, kc_end;
	int rc;

	o->abi_version = KPUML_ABI_VERSION;
	o->kver = LINUX_VERSION_CODE;
	kpumlkp___stack_chk_guard = get_random_long();
	o->kallsyms_lookup_name = kpuml_lookup_name;
	o->kallsyms_on_each_symbol = kallsyms_on_each_symbol;
	o->printk = (void (*)(const char *, ...))(void *)_printk; /* _printk 返回 int，KP 那边当 void 用 */
	o->vsnprintf = kpuml_vsnprintf;
	o->get_current_task = kpuml_get_current_task;
	o->set_current_task = kpuml_set_current_task;
	o->irq_save = kpuml_irq_save;
	o->irq_restore = kpuml_irq_restore;
	o->patch_text = kpuml_patch_text;
	o->flush_icache = kpuml_flush_icache;

	o->pool = kpuml_early_pool;
	if (!o->pool) {
		pr_warn("kpuml: no low memory near the kernel, KPM calls into KP may not reach\n");
		o->pool = execmem_alloc_rw(EXECMEM_MODULE_TEXT, KPUML_POOL_SIZE);
	}
	if (!o->pool) {
		pr_err("kpuml: no memory for KernelPatch\n");
		return -ENOMEM;
	}
	o->pool_size = KPUML_POOL_SIZE;

	o->kernel_va = (unsigned long)_text;
	o->kernel_size = (unsigned long)_end - (unsigned long)_text;
	kc = kallsyms_lookup_name("kernel_config_data");
	kc_end = kallsyms_lookup_name("kernel_config_data_end");
	if (kc && kc_end > kc && kc > o->kernel_va) {
		o->kconfig_gz = kc;
		o->kconfig_gz_size = kc_end - kc;
	}
	kpuml_fill_offsets(&o->off);

	rc = kpumlkp_kpuml_entry(o);
	if (rc) {
		pr_err("kpuml: KernelPatch init failed: %d\n", rc);
		return rc;
	}
	kpuml_ready = true;
	return 0;
}
late_initcall(kpuml_init);
