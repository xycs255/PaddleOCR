/* What the pieces cut out of goldfish_pipe_kern.c and goldfish_pipe.h need, on a normal host. */
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <linux/input-event-codes.h>
typedef int64_t s64;
typedef uint32_t u32;
typedef s64 ktime_t;
#define NSEC_PER_SEC 1000000000LL
#define DEFINE_SPINLOCK(x) static int x
static int held;
static void spin_lock(int *l) { held += !*l; *l = 1; }
static void spin_unlock(int *l) { *l = 0; held--; }
#define abs(x) llabs(x)
#define clamp(v, lo, hi) ((v) < (lo) ? (lo) : (v) > (hi) ? (hi) : (v))
#define pr_info(...) (void)0

static s64 guest_ns, host_off;		/* the two clocks need not agree */
static s64 ktime_get(void) { return guest_ns += 7; }
static s64 ktime_get_ns(void) { return ktime_get(); }
static s64 os_nsecs(void) { return guest_ns + host_off; }
static ktime_t ktime_sub_us(ktime_t t, s64 us) { return t - us * 1000; }
static ktime_t ktime_add_us(ktime_t t, s64 us) { return t + us * 1000; }
static int ktime_compare(ktime_t a, ktime_t b) { return a < b ? -1 : a > b; }
static bool ktime_after(ktime_t a, ktime_t b) { return a > b; }

/* the input layer: a frame gets the time that was set, or that of its SYN_REPORT */
struct input_dev { ktime_t stamp; };
static struct { ktime_t t; int events; } frames[4096];
static int nframes, nevents, bad_type;
static void input_set_timestamp(struct input_dev *d, ktime_t t) { d->stamp = t; }
static void input_event(struct input_dev *d, unsigned type, unsigned code, int value)
{
	(void)value;
	if (type > EV_MAX) { bad_type++; return; }
	nevents++;
	if (type != EV_SYN || code != SYN_REPORT)
		return;
	frames[nframes].t = d->stamp ? d->stamp : ktime_get();
	frames[nframes++].events = nevents;
	nevents = 0;
	d->stamp = 0;
}
