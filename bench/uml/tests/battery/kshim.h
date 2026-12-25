// Just enough of the kernel around arch/um/drivers/battery_kern.c to run it in user space: a power supply class that
// remembers what was registered and counts change events, a clock the test moves, and one delayed work.
#pragma once
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <sys/types.h>

typedef uint8_t u8;
typedef uint16_t u16;
typedef uint32_t u32;
#define HZ 250
#define __init __attribute__((unused))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *)&(x) = (v))
#define clamp(v, lo, hi) ((v) < (lo) ? (lo) : (v) > (hi) ? (hi) : (v))
#define ERR_PTR(e) ((void *)(long)(e))
#define PTR_ERR(p) ((long)(p))
#define IS_ERR(p) ((unsigned long)(p) >= (unsigned long)-4095)

extern char klog[1024];
#define pr_info(...) snprintf(klog, sizeof(klog), __VA_ARGS__)
#define pr_warn pr_info
#define pr_err pr_info

extern unsigned long jiffies;
#define time_before(a, b) ((long)((a) - (b)) < 0)

typedef int spinlock_t;
#define DEFINE_SPINLOCK(x) spinlock_t x
#define spin_lock(l) do { if ((*(l))++) { puts("FAIL lock taken twice"); exit(1); } } while (0)
#define spin_unlock(l) do { if (--*(l)) { puts("FAIL lock not held"); exit(1); } } while (0)

struct work_struct { void (*fn)(struct work_struct *); };
struct delayed_work { struct work_struct work; bool pending; unsigned long at; };
#define DECLARE_DELAYED_WORK(n, f) struct delayed_work n = { .work = { .fn = f } }
// like the kernel's: a work that is waiting keeps its time
static inline bool schedule_delayed_work(struct delayed_work *w, unsigned long d)
{
	if (w->pending)
		return false;
	w->pending = true;
	w->at = jiffies + d;
	return true;
}

struct device { int x; };
struct device_attribute;
struct attribute { const char *name; };
struct attribute_group { struct attribute **attrs; };
struct device_attribute {
	struct attribute attr;
	ssize_t (*show)(struct device *d, struct device_attribute *a, char *buf);
	ssize_t (*store)(struct device *d, struct device_attribute *a, const char *buf, size_t n);
};
#define DEVICE_ATTR_RW(n) struct device_attribute dev_attr_##n = { { #n }, n##_show, n##_store }
#define ATTRIBUTE_GROUPS(n) static const struct attribute_group n##_group = { n##_attrs }; \
	static const struct attribute_group *n##_groups[] = { &n##_group, NULL }
int device_add_groups(struct device *d, const struct attribute_group **g);
static inline int sysfs_emit(char *buf, const char *f, ...)
{
	va_list a;
	int n;

	va_start(a, f);
	n = vsnprintf(buf, 4096, f, a);
	va_end(a);
	return n;
}
static inline bool sysfs_streq(const char *a, const char *b)
{
	size_t n = strlen(b);

	return !strncmp(a, b, n) && (!a[n] || (a[n] == '\n' && !a[n + 1]));
}

#define PLATFORM_DEVID_NONE (-1)
struct platform_device { const char *name; struct device dev; };
struct platform_device *platform_device_alloc(const char *name, int id);
int platform_device_add(struct platform_device *p);
void platform_device_put(struct platform_device *p);
void platform_device_unregister(struct platform_device *p);

struct power_supply;
struct fwnode_handle;
#include "psy.inc"
struct power_supply { const struct power_supply_desc *desc; int events; };
struct power_supply *power_supply_register(struct device *d, const struct power_supply_desc *desc, const struct power_supply_config *c);
void power_supply_unregister(struct power_supply *p);
void power_supply_changed(struct power_supply *p);

#define __setup(s, f) static int early(char *v) { return f(v); }
#define device_initcall(f) static int boot(void) { return f(); }
