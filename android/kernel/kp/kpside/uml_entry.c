/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * KernelPatch on UML：入口（结构体偏移、内存池、初始化顺序）、KPM 模块里特权指令的改写、SukiSU 的 KPM 分发。
 * 全局量和小工具在 uml_start.c（它的头文件集合和 KP 的 base/start.c 一样，这里要 Linux 那套 KP 头文件，分开编）。
 */
#include <common.h>
#include <ktypes.h>
#include <kallsyms.h>
#include <compiler.h>
#include <cache.h>
#include <symbol.h>
#include <predata.h>
#include <preset.h>
#include <hook.h>
#include <tlsf.h>
#include <kpmalloc.h>
#include <log.h>
#include <module.h>
#include <linux/sched.h>
#include <linux/cred.h>
#include <linux/mm_types.h>
#include <linux/capability.h>
#include <asm/current.h>
#include "base/hmem.h"
#include "base/start.h"

#include "kpuml_abi.h"

/* SukiSU 的 KPM 分发（patch/sukisu/sukisu.c）：直接编进这个文件，好调用它的 static dispatch()。
 * 它的 sukisu_kpm_supercall_install() 在 UML 上用不到（没有 __arm64_sys_truncate），不调用。 */
#include "patch/sukisu/sukisu.c"

extern const struct kpuml_ops *kpuml_ops;
#define ops kpuml_ops
extern start_preset_t start_preset;
extern tlsf_t kp_rw_mem, kp_rox_mem;
extern uint64_t _kp_hook_start, _kp_hook_end, _kp_rox_start, _kp_rox_end, _kp_rw_start, _kp_rw_end;
extern uint64_t _kp_region_start, _kp_region_end, kernel_va, kernel_stext_va;
extern int64_t kernel_size;
extern struct task_struct *init_task;
extern const struct cred *init_cred;
extern const struct mm_struct *init_mm;

/* ---------- KPM 模块代码里的特权指令 ---------- */

#define A64_NOP 0xd503201fu

static uint32_t a64_b(uint64_t from, uint64_t to)
{
    return 0x14000000u | (((to - from) >> 2) & 0x3ffffffu);
}

static int b_in_range(uint64_t from, uint64_t to)
{
    int64_t d = (int64_t)(to - from);
    return d >= -(128ll << 20) && d < (128ll << 20);
}

static uint32_t a64_stp_pre(int t1, int t2, int imm) /* stp t1, t2, [sp, #imm]! */
{
    return 0xa9800000u | ((uint32_t)((imm / 8) & 0x7f) << 15) | (t2 << 10) | (31 << 5) | t1;
}
static uint32_t a64_stp(int t1, int t2, int imm) /* stp t1, t2, [sp, #imm] */
{
    return 0xa9000000u | ((uint32_t)((imm / 8) & 0x7f) << 15) | (t2 << 10) | (31 << 5) | t1;
}
static uint32_t a64_ldp(int t1, int t2, int imm) /* ldp t1, t2, [sp, #imm] */
{
    return 0xa9400000u | ((uint32_t)((imm / 8) & 0x7f) << 15) | (t2 << 10) | (31 << 5) | t1;
}
static uint32_t a64_ldp_post(int t1, int t2, int imm) /* ldp t1, t2, [sp], #imm */
{
    return 0xa8c00000u | ((uint32_t)((imm / 8) & 0x7f) << 15) | (t2 << 10) | (31 << 5) | t1;
}
static uint32_t a64_str(int t, int imm) /* str t, [sp, #imm] */
{
    return 0xf9000000u | ((uint32_t)(imm / 8) << 10) | (31 << 5) | t;
}
static uint32_t a64_mov(int d, int m) /* mov xd, xm（orr xd, xzr, xm；m=31 是 xzr） */
{
    return 0xaa0003e0u | (m << 16) | d;
}

enum fix_kind {
    FIX_GET, /* xT = fn()     ：mrs xT, sp_el0 / mrs xT, daif */
    FIX_SET, /* fn(xT)        ：msr sp_el0, xT / msr daif, xT */
    FIX_CALL, /* fn(arg)      ：msr daifset/daifclr, #imm */
};

/*
 * 生成一个跳板：保存所有调用者保存的寄存器和 NZCV，调 fn，结果放进 xT，恢复，跳回 site+4。
 * 帧 0xb0 字节：[sp]=x29,x30  [sp+0x10+8n]=xn（n=0..17） [sp+0xa0]=x18,nzcv
 */
static int make_thunk(uint32_t *site, enum fix_kind kind, int rt, void *fn, uint64_t arg)
{
    uint32_t *t = kp_malloc_exec(48 * 4);
    if (!t) return -ENOMEM;
    if (!b_in_range((uint64_t)site, (uint64_t)t)) {
        kp_free_exec(t);
        return -ERANGE;
    }
    int n = 0;
    t[n++] = a64_stp_pre(29, 30, -0xb0);
    for (int r = 0; r < 18; r += 2) t[n++] = a64_stp(r, r + 1, 0x10 + 8 * r);
    if (kind == FIX_SET) t[n++] = a64_mov(0, rt); /* xT 还是原值（x9 下一条才被借用） */
    t[n++] = 0xd53b4200u | 9;                     /* mrs x9, nzcv */
    t[n++] = a64_stp(18, 9, 0xa0);
    int lit_fn = n++, lit_arg = -1;
    if (kind == FIX_CALL) lit_arg = n++;
    t[n++] = 0xd63f0000u | (16 << 5); /* blr x16 */
    if (kind == FIX_GET && rt != 31) {
        if (rt <= 17)
            t[n++] = a64_str(0, 0x10 + 8 * rt);
        else if (rt == 18)
            t[n++] = a64_str(0, 0xa0);
        else if (rt == 29)
            t[n++] = a64_str(0, 0);
        else if (rt == 30)
            t[n++] = a64_str(0, 8);
        else
            t[n++] = a64_mov(rt, 0); /* x19..x28：被调用者保存，C 函数不会改 */
    }
    t[n++] = a64_ldp(18, 9, 0xa0);
    t[n++] = 0xd51b4200u | 9; /* msr nzcv, x9 */
    for (int r = 16; r >= 0; r -= 2) t[n++] = a64_ldp(r, r + 1, 0x10 + 8 * r);
    t[n++] = a64_ldp_post(29, 30, 0xb0);
    t[n] = a64_b((uint64_t)&t[n], (uint64_t)(site + 1));
    n++;
    /* 字面量（8 字节对齐）：ldr x16, =fn；ldr x0, =arg */
    if (n & 1) t[n++] = A64_NOP;
    int fn_at = n;
    *(uint64_t *)&t[n] = (uint64_t)fn;
    n += 2;
    t[lit_fn] = 0x58000000u | ((uint32_t)(fn_at - lit_fn) << 5) | 16;
    if (lit_arg >= 0) {
        *(uint64_t *)&t[n] = arg;
        t[lit_arg] = 0x58000000u | ((uint32_t)(n - lit_arg) << 5) | 0;
        n += 2;
    }
    ops->flush_icache((unsigned long)t, (unsigned long)&t[n]);
    *site = a64_b((uint64_t)site, (uint64_t)t);
    return 0;
}

static unsigned long irq_flags_now(void)
{
    unsigned long f = ops->irq_save();
    ops->irq_restore(f);
    return f;
}

static void daif_call(uint64_t imm_and_set)
{
    /* 参数：bit8 = set/clr，低 4 位是 DAIF 立即数；只关心 I（bit1） */
    if (!(imm_and_set & 2)) return;
    if (imm_and_set & 0x100)
        ops->irq_save();
    else
        ops->irq_restore(0);
}

static void *kpuml_current_fn(void)
{
    return ops->get_current_task();
}

static void kpuml_set_current_fn(void *task)
{
    ops->set_current_task(task);
}

int kpuml_fixup_module_text(struct module *mod)
{
    uint32_t *p = (uint32_t *)mod->start, *end = (uint32_t *)((char *)mod->start + mod->text_size);
    int fixed = 0, rc = 0;
    for (; p < end; p++) {
        uint32_t i = *p;
        int rt = i & 31;
        if ((i & ~31u) == 0xd5384100u) { /* mrs xT, sp_el0 → current */
            rc = make_thunk(p, FIX_GET, rt, kpuml_current_fn, 0);
        } else if ((i & ~31u) == 0xd5184100u) { /* msr sp_el0, xT → 换 current */
            rc = make_thunk(p, FIX_SET, rt, kpuml_set_current_fn, 0);
        } else if ((i & ~31u) == 0xd53b4220u) { /* mrs xT, daif */
            rc = make_thunk(p, FIX_GET, rt, irq_flags_now, 0);
        } else if ((i & ~31u) == 0xd51b4220u) { /* msr daif, xT */
            rc = make_thunk(p, FIX_SET, rt, (void *)ops->irq_restore, 0);
        } else if ((i & 0xfffff0ffu) == 0xd50340dfu) { /* msr daifset, #imm */
            rc = make_thunk(p, FIX_CALL, 0, daif_call, 0x100 | ((i >> 8) & 15));
        } else if ((i & 0xfffff0ffu) == 0xd50340ffu) { /* msr daifclr, #imm */
            rc = make_thunk(p, FIX_CALL, 0, daif_call, (i >> 8) & 15);
        } else if ((i & ~31u) == 0xd5384240u) { /* mrs xT, CurrentEL：KPM 以为自己在 EL1 */
            *p = 0xd2800000u | (4 << 5) | rt; /* movz xT, #4 */
        } else if (i == 0xd508711fu || i == 0xd508751fu) { /* ic ialluis / ic iallu：加载后整体刷 */
            *p = A64_NOP;
        } else if ((i & 0xfff8f000u) == 0xd5088000u) { /* tlbi ...：UML 的 TLB 由宿主管 */
            *p = A64_NOP;
        } else if ((i & 0xfff8f01fu) == 0xd500401fu && ((i >> 16) & 7) == 0) { /* msr pan/uao/ssbs…, #imm */
            *p = A64_NOP;
        } else {
            /* 其他 EL1 系统寄存器（op0=3 且 op1≠3，ID 寄存器除外）没法在用户态等价执行 */
            if ((i & 0xffd00000u) == 0xd5100000u && ((i >> 16) & 7) != 3 && ((i >> 12) & 15) != 0) {
                logke("kpm %s: privileged insn %08x at +%lx, refusing to load\n", mod->info.name, i,
                      (unsigned long)((char *)p - (char *)mod->start));
                return -EPERM;
            }
            continue;
        }
        if (rc) {
            logke("kpm %s: fixup at +%lx failed: %d\n", mod->info.name, (unsigned long)((char *)p - (char *)mod->start),
                  rc);
            return rc;
        }
        fixed++;
    }
    if (fixed) logki("kpm %s: %d privileged insns redirected for UML\n", mod->info.name, fixed);
    return 0;
}

/* ---------- 给 SukiSU 内核模块用的 KPM 分发 ---------- */

long kpuml_sukisu_call(unsigned long op, unsigned long a1, unsigned long a2, unsigned long a3, unsigned long a4)
{
    if (!ops) return -EOPNOTSUPP;
    return dispatch(op, a1, a2, a3, a4);
}

/* ---------- 入口 ---------- */

void kpuml_start_globals(const struct kpuml_ops *o);
void symbol_init();
void linux_misc_symbol_init();
void linux_libs_symbol_init();
void module_init();
void syscall_init();
void syscall_dispatch_init(void);
int task_observer();
int kstorage_init();
void predata_init();
extern kernel_cap_t full_cap;
extern int task_in_thread_info_offset, stack_in_task_offset, stack_end_offset;

#define HOOK_MEM_SIZE (1 << 20)

int kpuml_entry(const struct kpuml_ops *o)
{
    if (o->abi_version != KPUML_ABI_VERSION) return -EINVAL;
    kpuml_start_globals(o);

    kernel_va = o->kernel_va;
    kernel_stext_va = o->kernel_va;
    kernel_size = o->kernel_size;
    if (o->kconfig_gz && o->kconfig_gz_size) {
        start_preset.kconfig_offset = o->kconfig_gz - o->kernel_va;
        start_preset.kconfig_size = o->kconfig_gz_size;
    }

    /* 内存：hook 跳板 1 MB，其余 2/3 放代码（RWX），1/3 放数据 */
    uint64_t pool = (uint64_t)o->pool, pool_end = pool + o->pool_size;
    _kp_region_start = pool;
    _kp_region_end = pool_end;
    _kp_hook_start = pool;
    _kp_hook_end = pool + HOOK_MEM_SIZE;
    hook_mem_add(_kp_hook_start, HOOK_MEM_SIZE);
    uint64_t rest = pool_end - _kp_hook_end;
    _kp_rox_start = _kp_hook_end;
    _kp_rox_end = _kp_rox_start + (rest / 3 * 2 & ~0xfffull);
    _kp_rw_start = _kp_rox_end;
    _kp_rw_end = pool_end;
    kp_rox_mem = tlsf_create_with_pool((void *)_kp_rox_start, _kp_rox_end - _kp_rox_start);
    kp_rw_mem = tlsf_create_with_pool((void *)_kp_rw_start, _kp_rw_end - _kp_rw_start);
    if (!kp_rox_mem || !kp_rw_mem) return -ENOMEM;

    /* 结构体偏移：内核那边按 offsetof 给的精确值（KP 原来是扫内存猜） */
    const struct kpuml_offsets *f = &o->off;
    task_struct_offset.pid_offset = f->task_pid;
    task_struct_offset.tgid_offset = f->task_tgid;
    task_struct_offset.thread_pid_offset = f->task_thread_pid;
    task_struct_offset.ptracer_cred_offset = f->task_ptracer_cred;
    task_struct_offset.real_cred_offset = f->task_real_cred;
    task_struct_offset.cred_offset = f->task_cred;
    task_struct_offset.comm_offset = f->task_comm;
    task_struct_offset.fs_offset = f->task_fs;
    task_struct_offset.files_offset = f->task_files;
    task_struct_offset.loginuid_offset = f->task_loginuid;
    task_struct_offset.sessionid_offset = f->task_sessionid;
    task_struct_offset.seccomp_offset = f->task_seccomp;
    task_struct_offset.security_offset = f->task_security;
    task_struct_offset.stack_offset = f->task_stack;
    task_struct_offset.tasks_offset = f->task_tasks;
    task_struct_offset.mm_offset = f->task_mm;
    task_struct_offset.active_mm_offset = f->task_active_mm;

    cred_offset.usage_offset = f->cred_usage;
    cred_offset.uid_offset = f->cred_uid;
    cred_offset.gid_offset = f->cred_gid;
    cred_offset.suid_offset = f->cred_suid;
    cred_offset.sgid_offset = f->cred_sgid;
    cred_offset.euid_offset = f->cred_euid;
    cred_offset.egid_offset = f->cred_egid;
    cred_offset.fsuid_offset = f->cred_fsuid;
    cred_offset.fsgid_offset = f->cred_fsgid;
    cred_offset.securebits_offset = f->cred_securebits;
    cred_offset.cap_inheritable_offset = f->cred_cap_inheritable;
    cred_offset.cap_permitted_offset = f->cred_cap_permitted;
    cred_offset.cap_effective_offset = f->cred_cap_effective;
    cred_offset.cap_bset_offset = f->cred_cap_bset;
    cred_offset.cap_ambient_offset = f->cred_cap_ambient;
    cred_offset.user_offset = f->cred_user;
    cred_offset.user_ns_offset = f->cred_user_ns;
    cred_offset.ucounts_offset = f->cred_ucounts;
    cred_offset.group_info_offset = f->cred_group_info;
    cred_offset.session_keyring_offset = f->cred_session_keyring;
    cred_offset.process_keyring_offset = f->cred_process_keyring;
    cred_offset.thread_keyring_offset = f->cred_thread_keyring;
    cred_offset.request_key_auth_offset = f->cred_request_key_auth;
    cred_offset.security_offset = f->cred_security;
    cred_offset.rcu_offset = f->cred_rcu;

    mm_struct_offset.mmap_base_offset = f->mm_mmap_base;
    mm_struct_offset.task_size_offset = f->mm_task_size;
    mm_struct_offset.pgd_offset = f->mm_pgd;
    mm_struct_offset.map_count_offset = f->mm_map_count;
    mm_struct_offset.total_vm_offset = f->mm_total_vm;
    mm_struct_offset.locked_vm_offset = f->mm_locked_vm;
    mm_struct_offset.pinned_vm_offset = f->mm_pinned_vm;
    mm_struct_offset.data_vm_offset = f->mm_data_vm;
    mm_struct_offset.exec_vm_offset = f->mm_exec_vm;
    mm_struct_offset.stack_vm_offset = f->mm_stack_vm;
    mm_struct_offset.start_code_offset = f->mm_start_code;
    mm_struct_offset.end_code_offset = f->mm_end_code;
    mm_struct_offset.start_data_offset = f->mm_start_data;
    mm_struct_offset.end_data_offset = f->mm_end_data;
    mm_struct_offset.start_brk_offset = f->mm_start_brk;
    mm_struct_offset.brk_offset = f->mm_brk;
    mm_struct_offset.start_stack_offset = f->mm_start_stack;
    mm_struct_offset.arg_start_offset = f->mm_arg_start;
    mm_struct_offset.arg_end_offset = f->mm_arg_end;
    mm_struct_offset.env_start_offset = f->mm_env_start;
    mm_struct_offset.env_end_offset = f->mm_env_end;

    thread_size = f->thread_size;
    thread_info_in_task = 1;
    /* KPM 里内联的 current 走 sp_el0 那条路，加载时改成跳板（见上）；KP 自己的代码直接调 kpuml_get_current */
    sp_el0_is_current = 1;
    sp_el0_is_thread_info = 0;
    task_in_thread_info_offset = -1;
    stack_in_task_offset = f->task_stack;
    stack_end_offset = f->stack_end_offset;

    init_task = (struct task_struct *)kallsyms_lookup_name("init_task");
    init_cred = (const struct cred *)kallsyms_lookup_name("init_cred");
    init_mm = (const struct mm_struct *)kallsyms_lookup_name("init_mm");
    full_cap = CAP_FULL_SET;

    predata_init();
    /* predata_init 之后 patch_config 才指向 start_preset 里的那份；里面是 KP 要 hook 的内核函数 */
    patch_config->kallsyms_lookup_name = (uint64_t)o->kallsyms_lookup_name;
    patch_config->printk = (uint64_t)o->printk;
    patch_config->panic = kallsyms_lookup_name("panic");
    patch_config->copy_process = kallsyms_lookup_name_by_suffix("copy_process");
    patch_config->cgroup_post_fork = kallsyms_lookup_name("cgroup_post_fork");

    symbol_init();
    linux_libs_symbol_init();
    linux_misc_symbol_init();
    module_init();
    syscall_init();
    syscall_dispatch_init();

    int rc = task_observer();
    log_boot("task_observer: %d\n", rc);
    rc = kstorage_init();
    log_boot("kstorage_init: %d\n", rc);
    log_boot("KernelPatch %x on UML ready, kernel %x, pool %llx-%llx\n", kpver, kver, pool, pool_end);
    return 0;
}
