// net/netfilter/xt_IDLETIMER.c of the kernel, unchanged, with a clock that the test turns: what netd is told. See check-quota2.sh.
#include "kshim.h"

atomic_int bad, checks, live, fail_alloc;
_Thread_local int atomic_depth;

// ---- time: 250 ticks a second, from just before the counter wraps on 32 bits
#define HZ 250
static unsigned long jiffies = 1ul << 32;
static u64 boot_ns = 1000ull * 1000000000;
#define secs_to_jiffies(s) ((unsigned long)(s) * HZ)
#define jiffies_to_msecs(j) ((unsigned int)((j) * 1000 / HZ))
#define time_after(a, b) ((long)((b) - (a)) < 0)
#define time_before(a, b) time_after(b, a)
typedef long long ktime_t;
#define timespec64 timespec
#define ktime_get_boottime() ((ktime_t)boot_ns)
#define ktime_to_timespec64(k) ((struct timespec){ (k) / 1000000000, (k) % 1000000000 })
#define timespec64_to_ns(t) ((long long)(t)->tv_sec * 1000000000 + (t)->tv_nsec)
static struct timespec timespec64_add(struct timespec a, struct timespec b)
{
	a.tv_sec += b.tv_sec + (a.tv_nsec + b.tv_nsec) / 1000000000;
	a.tv_nsec = (a.tv_nsec + b.tv_nsec) % 1000000000;
	return a;
}
#define ktime_set(s, n) ((ktime_t)(s) * 1000000000 + (n))

// ---- work and timers run when the test says so
struct work_struct { void (*f)(struct work_struct *); bool queued; };
static struct work_struct *queue[8];
static int queued;
#define INIT_WORK(w, fn) (*(w) = (struct work_struct){ .f = (fn) })
static bool schedule_work(struct work_struct *w)
{
	if (w->queued)
		return false;
	w->queued = true;
	queue[queued++] = w;
	return true;
}
static void run_work(void)
{
	while (queued) {
		struct work_struct *w = queue[0];

		memmove(queue, queue + 1, --queued * sizeof(*queue));
		w->queued = false;
		w->f(w);
	}
}
static bool cancel_work_sync(struct work_struct *w)
{
	for (int i = 0; i < queued; i++)
		if (queue[i] == w) {
			memmove(queue + i, queue + i + 1, (--queued - i) * sizeof(*queue));
			return true;
		}
	return false;
}
struct timer_list { unsigned long expires; void (*f)(struct timer_list *); bool armed; };
#define timer_setup(t, fn, fl) ((t)->f = (fn), (t)->armed = false)
#define timer_container_of(v, t, m) container_of(t, __typeof__(*v), m)
#define timer_shutdown_sync(t) ((t)->armed = false)
static struct timer_list *the_timer;
static int mod_timer(struct timer_list *t, unsigned long e) { t->expires = e; t->armed = true; the_timer = t; return 0; }
static void pass(int s)	// s seconds go by
{
	for (int i = 0; i < s * HZ; i++) {
		jiffies++;
		boot_ns += 1000000000 / HZ;
		if (the_timer && the_timer->armed && !time_after(the_timer->expires, jiffies)) {
			the_timer->armed = false;
			the_timer->f(the_timer);
		}
	}
}
struct alarm { void *data; };
#define ALARM_BOOTTIME 1
#define alarm_init(a, t, f) ((void)(f))
#define alarm_start_timer(a, t, r) ((t) > 0)
#define alarm_expires_remaining(a) ((ktime_t)5000000000)
#define alarm_cancel(a) ((void)0)

// ---- sysfs, uevents
struct kobject { int x; };
struct attribute { const char *name; unsigned int mode; };
struct device { struct kobject kobj; };
struct device_attribute { struct attribute attr; ssize_t (*show)(struct device *, struct device_attribute *, char *); };
struct class { const char *name; };
enum { KOBJ_ADD, KOBJ_CHANGE };
static struct device the_dev;
static char ev[8][4][64];
static int events, sysfs_files;
#define sysfs_attr_init(a)
#define sysfs_create_file(k, a) (alloc_fails() ? -ENOMEM : (sysfs_files++, 0))
#define sysfs_remove_file(k, a) (sysfs_files--)
#define sysfs_notify(k, d, a) ((void)(a))
#define sysfs_emit sprintf
static int kobject_uevent(struct kobject *k, int a) { (void)k; EQ(a, KOBJ_ADD); return 0; }
static int kobject_uevent_env(struct kobject *k, int a, char *env[])
{
	EQ(k == &the_dev.kobj && a == KOBJ_CHANGE, 1);
	BUG_ON(atomic_depth || events == 8);
	for (int i = 0; i < 4; i++)
		strcpy(ev[events][i], env[i]);
	EQ(env[4] == NULL, 1);
	events++;
	return 0;
}
#define class_register(c) 0
#define class_unregister(c) ((void)(c))
#define class_create(n) ((struct class *)calloc(1, sizeof(struct class)))
#define class_destroy(c) free(c)
#define device_create(c, p, d, dd, f) (strcmp(f, "timers") ? NULL : &the_dev)
#define device_destroy(c, d) ((void)(c))
#define dev_get_drvdata(d) NULL
#define IS_ERR(p) (!(p))
#define PTR_ERR(p) (-ENOMEM)
#define MKDEV(a, b) (a)
#define skb_to_full_sk(s) ((s)->sk)
#define sk_uid(s) ((s)->uid)
#define init_user_ns bad
#define from_kuid_munged(ns, u) ((void)(ns), (u))

static int xt_register_targets(struct xt_target *t, unsigned int n) { (void)t; (void)n; return 0; }
static void xt_unregister_targets(struct xt_target *t, unsigned int n) { (void)t; (void)n; }

#define CONFIG_IP6_NF_IPTABLES 1
#include "xt_IDLETIMER.c"

static int add(struct idletimer_tg_info_v1 *i, const char *label, int secs, int nl)
{
	struct xt_tgchk_param p = { i };

	memset(i, 0, sizeof(*i));
	strcpy(i->label, label);
	i->timeout = secs;
	i->send_nl_msg = nl;
	return idletimer_tg[1].checkentry(&p);
}
static void del(struct idletimer_tg_info_v1 *i) { idletimer_tg[1].destroy(&(struct xt_tgdtor_param){ i }); }
static void pkt(struct idletimer_tg_info_v1 *i, int uid)
{
	struct sock sk = { uid };
	struct sk_buff skb = { 100, uid < 0 ? NULL : &sk };
	struct xt_action_param p = { .targinfo = i };

	EQ(idletimer_tg[1].target(&skb, &p), XT_CONTINUE);
}
static void told(int line, const char *state, const char *uid, u64 ns)
{
	char t[64];

	snprintf(t, sizeof(t), "TIME_NS=%llu", (unsigned long long)ns);
	run_work();
	if (events != 1 || strcmp(ev[0][0], "INTERFACE=1") || strcmp(ev[0][1], state) || strcmp(ev[0][2], t) || strcmp(ev[0][3], uid)) {
		printf("line %d: %d events: %s %s %s %s\n", line, events, ev[0][0], ev[0][1], ev[0][2], ev[0][3]);
		atomic_fetch_add(&bad, 1);
	}
	atomic_fetch_add(&checks, 1);
	events = 0;
}
#define TOLD(s, u, t) told(__LINE__, s, u, t)

int main(void)
{
	struct idletimer_tg_info_v1 a, b;
	char buf[4096];
	u64 t;

	EQ(test_init(), 0);
	// what libxt_IDLETIMER in the images of Android 10 to 14 has, revision 1
	EQ(idletimer_tg[1].revision, 1); EQ(idletimer_tg[1].targetsize, 48); EQ(idletimer_tg[1].usersize, 40);
	EQ(offsetof(struct idletimer_tg_info_v1, label), 4);
	EQ(offsetof(struct idletimer_tg_info_v1, send_nl_msg), 32);
	EQ(offsetof(struct idletimer_tg_info_v1, timer_type), 33);

	// netd: -o eth0 -j IDLETIMER --timeout 10 --label 1 --send_nl_msg, for IPv4 and IPv6
	EQ(add(&a, "1", 10, 1), 0);
	EQ(add(&b, "1", 10, 1), 0);
	EQ(a.timer == b.timer, 1); EQ(sysfs_files, 1);
	pkt(&a, 10001);
	run_work(); EQ(events, 0);		// was active from the start, nothing to say
	pass(9); pkt(&b, 10001); pass(9); pkt(&a, -1); t = boot_ns; run_work(); EQ(events, 0);
	pass(11);
	TOLD("STATE=inactive", "UID=", t + 10ull * 1000000000 + (boot_ns - t - 11ull * 1000000000));
	idletimer_tg_show(NULL, &a.timer->attr, buf); EQ(strcmp(buf, "0 1\n"), 0);
	pkt(&a, 10123);				// the App that woke it up
	TOLD("STATE=active", "UID=10123", boot_ns);
	idletimer_tg_show(NULL, &a.timer->attr, buf); EQ(strcmp(buf, "10\n"), 0);
	t = boot_ns;
	pass(10); pkt(&a, 10124);		// a packet before netd was told that it was idle: both are told, in order
	run_work(); EQ(events, 2);
	EQ(strcmp(ev[0][1], "STATE=inactive") || strcmp(ev[1][1], "STATE=active") || strcmp(ev[1][3], "UID=10124"), 0);
	EQ(strtoull(ev[0][2] + 8, NULL, 10), t + 10ull * 1000000000); EQ(strtoull(ev[1][2] + 8, NULL, 10), boot_ns);
	events = 0;

	// one rule goes, the timer stays; the last one takes it along, also with work waiting
	del(&a); EQ(sysfs_files, 1);
	pass(11); EQ(queued, 1);
	del(&b); EQ(sysfs_files, 0); EQ(queued, 0); EQ(atomic_load(&live), 0);
	the_timer = NULL;

	// without --send_nl_msg nothing is sent, as before
	EQ(add(&a, "2", 5, 0), 0);
	pass(6); run_work(); EQ(events, 0);
	idletimer_tg_show(NULL, &a.timer->attr, buf); EQ(strcmp(buf, "0\n"), 0);
	del(&a);
	the_timer = NULL;

	EQ(add(&a, "3", 5, 2), -EINVAL); EQ(add(&a, "", 5, 1), -EINVAL); EQ(add(&a, "3", 0, 1), -EINVAL);
	EQ(add(&a, "power", 5, 1), -EINVAL);	// a name that sysfs has already
	for (int i = 1; i <= 3; i++) {
		atomic_store(&fail_alloc, i);
		EQ(add(&a, "4", 5, 1), -ENOMEM);
	}
	EQ(atomic_load(&live), 0); EQ(sysfs_files, 0);
	test_exit();
	printf("xt_IDLETIMER: %d checks, %d failed\n", atomic_load(&checks), atomic_load(&bad));
	return atomic_load(&bad) != 0;
}
