/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * KernelPatch 在 UML 内核里的启动部分，替换 KP 的 base/start.c、setup*、map*、hotpatch.c、cache.S。
 *
 * 真手机上 KP 在内核启动前跑：自己解析 kallsyms、改页表给自己腾内存、hook paging_init/rest_init，
 * 再用启发式扫描猜 task_struct/cred 的字段偏移。UML 内核是我们自己编的，这些都由内核那边（kernel/kpuml.c）
 * 直接给：kpuml_ops 里有符号查找、可执行内存、改代码、精确的结构体偏移。
 *
 * 其余 KP 代码（inline hook、函数指针 hook、系统调用 hook、KPM 加载器、kstorage、SukiSU 的 KPM 分发）
 * 原样编译，按 KP 自己的方式工作。
 *
 * 另外一件事：KPM 模块是按真机 arm64 内核编的，代码里会内联特权指令（最常见的是 mrs xN, sp_el0 取 current）。
 * UML 内核跑在宿主用户态（EL0），执行这些指令会 SIGILL。加载模块时 kpuml_fixup_module_text() 把它们
 * 改成跳到等价的跳板（见文件后半）。
 */
#include <common.h>
#include <pgtable.h>
#include <ktypes.h>
#include <kallsyms.h>
#include <compiler.h>
#include <cache.h>
#include <symbol.h>
#include <predata.h>
#include <barrier.h>
#include <stdarg.h>
#include <log.h>
#include <hotpatch.h>
#include <baselib.h>
#include <uapi/asm-generic/errno.h>
#include <asm/current.h>
#include "base/start.h"
#include <hook.h>
#include <tlsf.h>

#include "kpuml_abi.h"

const struct kpuml_ops *kpuml_ops;
#define ops kpuml_ops

/* ---------- base/start.c 里其他文件要用的全局量 ---------- */

start_preset_t start_preset;
/* 真机上这是 kpimg 的文件头（魔数、版本、编译时间），patch 工具和 get_build_time() 读它。
 * UML 上没有镜像，入口里按同样的格式填一份；原来留着 0，KPM VERSION 拿编译时间时读到地址 0x18。 */
static setup_header_t uml_setup_header;
setup_header_t *setup_header = &uml_setup_header;
KP_EXPORT_SYMBOL(setup_header);

/*
 * 栈保护符号，给默认开了栈保护编译的 KPM 用（真机内核有，UML 内核没有）。
 * KP 加载 KPM 时只查 KP 自己导出的符号，所以定义在这里；守卫值由内核侧 kpuml.c 开机随机填。
 */
unsigned long __stack_chk_guard;
KP_EXPORT_SYMBOL(__stack_chk_guard);

void __stack_chk_fail(void);
void __stack_chk_fail(void)
{
    void (*kpanic)(const char *, ...) = (void (*)(const char *, ...))kallsyms_lookup_name("panic");
    logke("stack-protector: KPM stack is corrupted in: %llx\n", (unsigned long long)__builtin_return_address(0));
    if (kpanic) kpanic("stack-protector: KPM stack is corrupted in: %pB\n", __builtin_return_address(0));
    for (;;)
        ;
}
KP_EXPORT_SYMBOL(__stack_chk_fail);

int (*kallsyms_on_each_symbol)(int (*fn)(void *data, const char *name, struct module *module, unsigned long addr),
                               void *data) = 0;
KP_EXPORT_SYMBOL(kallsyms_on_each_symbol);

unsigned long (*kallsyms_lookup_name)(const char *name) = 0;
KP_EXPORT_SYMBOL(kallsyms_lookup_name);

void (*printk)(const char *fmt, ...) = 0;
KP_EXPORT_SYMBOL(printk);

int (*vsnprintf)(char *buf, size_t size, const char *fmt, va_list args);

uint32_t kver = 0;
KP_EXPORT_SYMBOL(kver);
uint32_t kpver = 0;
KP_EXPORT_SYMBOL(kpver);
endian_t endian = little;
KP_EXPORT_SYMBOL(endian);

int cfi_bypass = 1; /* UML 内核没开 CFI；按后缀查符号（xxx.llvm.123）要它为 1 */

uint64_t _kp_extra_start = 0, _kp_extra_end = 0; /* 没有随镜像打包的 KPM */
uint64_t _kp_hook_start = 0, _kp_hook_end = 0;
uint64_t _kp_rox_start = 0, _kp_rox_end = 0;
uint64_t _kp_rw_start = 0, _kp_rw_end = 0;
uint64_t _kp_region_start = 0, _kp_region_end = 0;

/* KP 本体和内核链接在一起，链接地址就是运行地址 */
uint64_t link_base_addr = 0;
uint64_t runtime_base_addr = 0;

uint64_t kimage_voffset = 0;
uint64_t linear_voffset = 0;
uint64_t kernel_va = 0;
uint64_t kernel_pa = 0;
int64_t kernel_size = 0;
int64_t page_shift = 12;
int64_t page_size = 4096;
int64_t va_bits = 48;
int64_t page_level = 4;
uint64_t pgd_pa = 0;
uint64_t pgd_va = 0;
uint64_t kernel_stext_va = 0;

tlsf_t kp_rw_mem = 0;
tlsf_t kp_rox_mem = 0;

/* UML 没有 arm64 硬件页表：查页表项一律「没有」（KPM 拿到 0 会自己放弃） */
uint64_t *pgtable_entry(uint64_t pgd, uint64_t va)
{
    (void)pgd;
    (void)va;
    return 0;
}
KP_EXPORT_SYMBOL(pgtable_entry);

uint64_t pgtable_phys(uint64_t pgd, uint64_t va)
{
    (void)pgd;
    (void)va;
    return 0;
}
KP_EXPORT_SYMBOL(pgtable_phys);

void log_boot(const char *fmt, ...)
{
    char buf[256];
    va_list va;
    va_start(va, fmt);
    vsnprintf(buf, sizeof(buf), fmt, va);
    va_end(va);
    printk("KP: %s", buf);
}

/* ---------- 符号查找（和 start.c 的同名函数一样，内核 6.1 以后 kallsyms_on_each_symbol 没有 module 参数） ---------- */

struct suffix_lookup
{
    const char *base;
    unsigned long addr;
};

struct kallsyms_match_symbol_context
{
    int (*fn)(void *, unsigned long);
    const char *name;
    void *data;
};

static int match_cb(void *data, const char *name, unsigned long addr)
{
    struct kallsyms_match_symbol_context *ctx = data;
    if (lib_strcmp(name, ctx->name)) return 0;
    return ctx->fn(ctx->data, addr);
}

int kallsyms_on_each_match_symbol(int (*fn)(void *, unsigned long), const char *name, void *data)
{
    struct kallsyms_match_symbol_context ctx = { .fn = fn, .name = name, .data = data };
    if (!fn || !name) return 0;
    return ops->kallsyms_on_each_symbol(match_cb, &ctx);
}
KP_EXPORT_SYMBOL(kallsyms_on_each_match_symbol);

static bool symbol_has_compiler_suffix(const char *name, const char *base)
{
    size_t i;
    for (i = 0; base[i]; i++) {
        if (name[i] != base[i]) return false;
    }
    if (!(name[i] == '.' || name[i] == '$') || !name[i + 1]) return false;
    /* 跳过 .cfi_jt 之类 */
    if (name[i + 1] == 'c' && name[i + 2] == 'f' && name[i + 3] == 'i') return false;
    return true;
}

static int suffix_cb(void *data, const char *name, unsigned long addr)
{
    struct suffix_lookup *lookup = data;
    if (lookup->addr || !addr) return 0;
    if (!symbol_has_compiler_suffix(name, lookup->base)) return 0;
    lookup->addr = addr;
    return 1;
}

unsigned long kallsyms_lookup_name_by_suffix(const char *name)
{
    unsigned long addr = kallsyms_lookup_name(name);
    if (addr) return addr;
    struct suffix_lookup lookup = { .base = name, .addr = 0 };
    ops->kallsyms_on_each_symbol(suffix_cb, &lookup);
    return lookup.addr;
}
KP_EXPORT_SYMBOL(kallsyms_lookup_name_by_suffix);

/* ---------- 编译器可能生成的库函数调用（KP 用 -fno-builtin，但结构体拷贝之类 gcc 仍可能调） ---------- */

size_t strlen(const char *s)
{
    return lib_strlen(s);
}

void *memcpy(void *dst, const void *src, size_t n)
{
    char *d = dst;
    const char *s = src;
    while (n--) *d++ = *s++;
    return dst;
}

void *memset(void *dst, int c, size_t n)
{
    char *d = dst;
    while (n--) *d++ = (char)c;
    return dst;
}

/* ---------- 改代码、刷缓存、current、中断（交给内核那边） ---------- */

int hotpatch(void *addrs[], uint32_t values[], int cnt)
{
    if (cnt <= 0) return -EINVAL;
    return ops->patch_text(addrs, values, cnt);
}
KP_EXPORT_SYMBOL(hotpatch);

int hotpatch_nosync(void *addr, uint32_t value)
{
    return ops->patch_text(&addr, &value, 1);
}
KP_EXPORT_SYMBOL(hotpatch_nosync);

void flush_icache_range(unsigned long start, unsigned long end)
{
    ops->flush_icache(start, end);
}

/* KP 的 flush_icache_all 用在「刚往 KP 自己的内存（模块、hook 跳板）写了代码」之后，刷整个池子就够 */
void kpuml_flush_icache_all(void)
{
    ops->flush_icache((unsigned long)ops->pool, (unsigned long)ops->pool + ops->pool_size);
}

struct task_struct *kpuml_get_current(void)
{
    return (struct task_struct *)ops->get_current_task();
}

void kpuml_set_current(struct task_struct *task)
{
    ops->set_current_task(task);
}

unsigned long kpuml_irq_save(void)
{
    return ops->irq_save();
}

void kpuml_irq_restore(unsigned long flags)
{
    ops->irq_restore(flags);
}


/* 入口（uml_entry.c）先调这个：把内核给的函数指针放进 KP 其他文件用的全局量 */
void kpuml_start_globals(const struct kpuml_ops *o)
{
    kpuml_ops = o;
    kallsyms_lookup_name = o->kallsyms_lookup_name;
    kallsyms_on_each_symbol = (typeof(kallsyms_on_each_symbol))o->kallsyms_on_each_symbol;
    printk = o->printk;
    vsnprintf = (typeof(vsnprintf))o->vsnprintf;
    kver = o->kver;
    kpver = VERSION(KP_MAJOR, KP_MINOR, KP_PATCH);

    lib_strlcpy(uml_setup_header.magic, KP_MAGIC, sizeof(uml_setup_header.magic));
    uml_setup_header.kp_version.major = KP_MAJOR;
    uml_setup_header.kp_version.minor = KP_MINOR;
    uml_setup_header.kp_version.patch = KP_PATCH;
    lib_strlcpy(uml_setup_header.compile_time, __DATE__ " " __TIME__, sizeof(uml_setup_header.compile_time));
}
