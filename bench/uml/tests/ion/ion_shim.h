// What ion_compat.c wants beyond ../dmaheap/kshim.h: misc devices, a kernel parameter with a function, user pointers
#pragma once
struct miscdevice { int minor; const char *name; const struct file_operations *fops; };
#define MISC_DYNAMIC_MINOR 255
int misc_register(struct miscdevice *m);

struct kernel_param { void *arg; };
struct kernel_param_ops {
	int (*set)(const char *val, const struct kernel_param *kp);
	int (*get)(char *buf, const struct kernel_param *kp);
};
int param_get_bool(char *buf, const struct kernel_param *kp);
// what a word on the command line and a write to /sys/module/kernel/parameters do
#define __module_param_call(prefix, name, ops, arg, perm, level, flags) \
	int set_##name(const char *v) { struct kernel_param kp = { arg }; return (ops)->set(v, &kp); } \
	bool name##_reads(void) { return *(bool *)(arg); }
int set_um_ion(const char *v);
bool um_ion_reads(void);
int ic_ion_init(void);
#define late_initcall subsys_initcall

#define BIT(n) (1u << (n))
#define u64_to_user_ptr(x) ((void *)(uintptr_t)(x))
#define put_user(v, p) (*(p) = (v), 0)
extern unsigned long totalram;
#define totalram_pages() totalram
long compat_ptr_ioctl(struct file *f, unsigned cmd, unsigned long arg);
