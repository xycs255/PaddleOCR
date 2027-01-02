// Just enough of the kernel around um_wifi.c and vector_kern.c (patches 0186 to 0188, 0191) to run them in user space: a
// clock the test moves, timers and work that run when it is their time, one NAPI context per device, byte queue limits
// that count like the kernel's, and a small cfg80211 that keeps the driver's reports in order and complains where the
// real one has a WARN_ON. The structures, the numbers and the elements of 802.11 are the kernel's own, out of its headers.
#pragma once
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <malloc.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <linux/filter.h>
#include <linux/virtio_net.h>
#include <linux/types.h>

typedef uint8_t u8;
typedef uint16_t u16;
typedef uint32_t u32;
typedef uint64_t u64;
typedef int8_t s8;
typedef int32_t s32;
typedef int64_t s64;
typedef unsigned int gfp_t;
#define GFP_KERNEL 1
#define GFP_ATOMIC 2
#define HZ 250
#define ETH_ALEN 6
#define ETH_GSTRING_LEN 32
#define IFNAMSIZ 16
#define __init __attribute__((unused))
#define __packed __attribute__((packed))
#define __aligned(n) __attribute__((aligned(n)))
#define ____cacheline_aligned
#define __iftd
#define fallthrough __attribute__((fallthrough))
#define unlikely(x) (x)
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define BIT(n) (1UL << (n))
#define BIT_ULL(n) (1ULL << (n))
#define GENMASK(h, l) ((~0UL >> (63 - (h))) & (~0UL << (l)))
#define cpu_to_le16(x) ((__force_le16)(x))
#define cpu_to_le32(x) ((u32)(x))
#define __force_le16 u16
#define le16_to_cpu(x) ((u16)(x))
#define __le16_to_cpu(x) ((u16)(x))
#define u32_get_bits(v, m) (((v) & (m)) / ((m) & -(m)))
#define MHZ_TO_KHZ(f) ((f) * 1000)
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define div_u64(a, b) ((u64)(a) / (b))
#define IS_ERR(p) ((unsigned long)(p) >= (unsigned long)-4095)
#define strscpy(d, s) ((void)snprintf(d, sizeof(d), "%s", s))
#define EXPORT_SYMBOL(x)
#define wmb() do { } while (0)
static struct task_struct { const char *comm; int pid; } task = { "wpa_supplicant", 501 }, *current = &task;
#define task_pid_nr(t) ((t)->pid)

extern int bad;
#define FAIL(...) do { bad++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); putchar('\n'); } while (0)
#define WARN_ON(c) ({ bool c_ = !!(c); if (c_) FAIL("kernel warning: %s", #c); c_; })
#define ASSERT_RTNL() do { if (!rtnl) FAIL("no rtnl"); } while (0)

// ---- the log: every line, with the prefix of the file it came from
extern char klog[8192];
void logf_(const char *f, ...) __attribute__((format(printf, 1, 2)));
#define pr_info(f, ...) logf_(pr_fmt(f), ##__VA_ARGS__)
#define pr_err pr_info
#define netdev_info(d, f, ...) logf_("%s: " f, (d)->name, ##__VA_ARGS__)
#define netdev_err netdev_info
#define netdev_warn netdev_info
#define net_ratelimit() 1

// ---- memory: malloc, so that the address sanitizer sees it; fail_alloc makes the n-th from now fail
extern int fail_alloc;
static inline void *kmalloc(size_t n, gfp_t f) { return fail_alloc && !--fail_alloc ? NULL : malloc(n); }
static inline void *kzalloc(size_t n, gfp_t f) { return fail_alloc && !--fail_alloc ? NULL : calloc(1, n); }
static inline void *kmemdup(const void *p, size_t n, gfp_t f) { void *q = kmalloc(n, f); return q ? memcpy(q, p, n) : NULL; }
static inline char *kstrdup(const char *s, gfp_t f) { return kmemdup(s, strlen(s) + 1, f); }
#define kfree(p) free((void *)(p))
#define kmalloc_obj(x, ...) ((__typeof__(x) *)kmalloc(sizeof(x), GFP_KERNEL))
#define kzalloc_obj(x, ...) ((__typeof__(x) *)kzalloc(sizeof(x), GFP_KERNEL))
#define kmalloc_objs(x, n) ((__typeof__(x) *)kmalloc(sizeof(x) * (n), GFP_KERNEL))
#define memblock_alloc_or_panic(n, a) calloc(1, n)
#define UM_GFP_KERNEL GFP_KERNEL
#define UM_KERN_ERR ""
#define uml_kmalloc kmalloc
#define printk(...) logf_(__VA_ARGS__)

// ---- locks
extern int rtnl, wmtx;
typedef int spinlock_t;
#define DEFINE_SPINLOCK(x) spinlock_t x
#define spin_lock_init(l) (*(l) = 0)
#define spin_lock(l) do { if ((*(l))++) { puts("FAIL lock taken twice"); exit(1); } } while (0)
#define spin_unlock(l) do { if (--*(l)) { puts("FAIL lock not held"); exit(1); } } while (0)
#define spin_trylock(l) (*(l) ? 0 : (++*(l)))
#define spin_lock_bh spin_lock
#define spin_unlock_bh spin_unlock
#define rtnl_lock() spin_lock(&rtnl)
#define rtnl_unlock() spin_unlock(&rtnl)
typedef struct { int counter; } atomic_t;
#define atomic_read(a) ((a)->counter)
#define atomic_set(a, v) ((a)->counter = (v))
#define atomic_add(n, a) ((a)->counter += (n))
#define atomic_sub(n, a) ((a)->counter -= (n))

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD_INIT(n) { &(n), &(n) }
#define LIST_HEAD(n) struct list_head n = LIST_HEAD_INIT(n)
static inline void INIT_LIST_HEAD(struct list_head *l) { l->next = l->prev = l; }
static inline void list_add(struct list_head *n, struct list_head *h) { n->next = h->next; n->prev = h; h->next->prev = n; h->next = n; }
static inline void list_add_tail(struct list_head *n, struct list_head *h) { list_add(n, h->prev); }
static inline void list_del(struct list_head *n) { n->prev->next = n->next; n->next->prev = n->prev; }
#define list_entry container_of
#define list_for_each(p, h) for (p = (h)->next; p != (h); p = p->next)

// ---- text
static inline int kstrtoul(const char *s, int base, void *out)
{
	char *e;
	unsigned long v = strtoul(s, &e, base);

	if (e == s || (*e && !(*e == '\n' && !e[1])))
		return -EINVAL;
	*(unsigned long *)out = v;
	return 0;
}
static inline int kstrtouint(const char *s, int base, int *out)
{
	unsigned long v;
	int err = kstrtoul(s, base, &v);

	if (!err)
		*out = v;
	return err;
}
#define simple_strtoul strtoul
static inline int kstrtobool(const char *s, bool *b)
{
	if (!strchr("01yn", *s) || !*s)
		return -EINVAL;
	*b = *s == '1' || *s == 'y';
	return 0;
}
static inline int hex2bin(u8 *dst, const char *src, size_t n)
{
	for (; n--; src += 2) {
		unsigned int v;
		int c = 0;

		if (!strchr("0123456789abcdefABCDEF", src[0]) || !strchr("0123456789abcdefABCDEF", src[1]) ||
		    sscanf(src, "%2x%n", &v, &c) != 1 || c != 2)
			return -EINVAL;
		*dst++ = v;
	}
	return 0;
}
static inline bool mac_pton(const char *s, u8 *m)
{
	unsigned int v[6];
	int n = 0;

	if (strlen(s) < 17 || sscanf(s, "%2x:%2x:%2x:%2x:%2x:%2x%n", v, v + 1, v + 2, v + 3, v + 4, v + 5, &n) != 6 || n != 17)
		return false;
	for (int i = 0; i < 6; i++)
		m[i] = v[i];
	return true;
}

// ---- time: jiffies moves in pass() of the test
extern unsigned long jiffies;
#define msecs_to_jiffies(ms) (((ms) * HZ + 999) / 1000)
#define ktime_get_boottime_ns() ((u64)jiffies * (1000000000 / HZ))
struct timer_list { bool pending; unsigned long expires; void (*fn)(struct timer_list *); struct timer_list *next; };
extern struct timer_list *timers;
static inline void timer_setup(struct timer_list *t, void (*fn)(struct timer_list *), int f) { *t = (struct timer_list){ .fn = fn, .next = timers }; timers = t; }
static inline void add_timer(struct timer_list *t) { if (t->pending) FAIL("add_timer: BUG_ON(pending)"); t->pending = true; }
static inline void mod_timer(struct timer_list *t, unsigned long at) { t->pending = true; t->expires = at; }
// no timer_delete() here: it does not wait, and nothing in these files may do without
static inline void timer_delete_sync(struct timer_list *t) { t->pending = false; }
#define timer_container_of(v, t, m) container_of(t, __typeof__(*(v)), m)
struct work_struct { bool pending; void (*fn)(struct work_struct *); };
extern struct work_struct *works[4];
#define INIT_WORK(w, f) init_work(w, f)
static inline void init_work(struct work_struct *w, void (*fn)(struct work_struct *))
{
	*w = (struct work_struct){ .fn = fn };
	for (size_t i = 0; i < ARRAY_SIZE(works); i++)
		if (!works[i]) {
			works[i] = w;
			break;
		}
}
static inline void schedule_work(struct work_struct *w) { w->pending = true; }
static inline bool cancel_work_sync(struct work_struct *w) { bool p = w->pending; w->pending = false; return p; }

// ---- devices
typedef u64 netdev_features_t;
typedef int irqreturn_t;
enum { IRQ_NONE, IRQ_HANDLED, IRQF_SHARED, IRQ_READ, IRQ_WRITE, NETDEV_TX_OK, NETDEV_TX_BUSY, CHECKSUM_NONE, CHECKSUM_UNNECESSARY };
enum { NETIF_F_SG = 1, NETIF_F_FRAGLIST = 2, NETIF_F_IP_CSUM = 4, NETIF_F_IPV6_CSUM = 8, NETIF_F_GRO = 16, NETIF_F_RXCSUM = 32, NETIF_F_HW_CSUM = 64, NETIF_F_TSO = 128 };
#define ETHTOOL_COALESCE_TX_USECS 1
enum { ETH_SS_TEST, ETH_SS_STATS };
#define SMP_CACHE_BYTES 64
#define VECTOR_BASE_IRQ 10
#define VECTOR_IRQ_SPACE 8
#define MAX_SKB_FRAGS 17
struct device { void (*release)(struct device *); void *data; };
struct device_driver { const char *name; };
struct platform_device { const char *name; int id; struct device dev; };
struct platform_driver { struct device_driver driver; };
#define platform_driver_register(d) ((void)(d))
extern bool pdev_there[8];	// the driver core has each name.id once
static inline int platform_device_register(struct platform_device *p) { if (pdev_there[p->id]) return -EEXIST; pdev_there[p->id] = true; return 0; }
static inline void platform_device_unregister(struct platform_device *p) { pdev_there[p->id] = false; p->dev.release(&p->dev); }
#define dev_set_drvdata(d, v) ((d)->data = (v))
#define SET_NETDEV_DEV(n, d) ((n)->parent = (d))
struct net_device;
typedef struct { u8 *p; int n, room; } skb_frag_t;
struct skb_shared_info { int nr_frags; skb_frag_t frags[MAX_SKB_FRAGS]; };
struct sk_buff { struct net_device *dev; u8 *data, *buf; unsigned int len, data_len, truesize, room; int ip_summed, protocol, gso; struct skb_shared_info sh; };
struct ethtool_drvinfo { char driver[32]; };
struct ethtool_flash { char data[32]; };
struct ethtool_stats { u32 n_stats; };
struct ethtool_ringparam { u32 rx_max_pending, tx_max_pending, rx_pending, tx_pending; };
struct ethtool_coalesce { u32 tx_coalesce_usecs; };
struct kernel_ethtool_ringparam;
struct kernel_ethtool_coalesce;
struct netlink_ext_ack;
struct firmware { size_t size; const u8 *data; };
static inline int request_firmware(const struct firmware **f, const char *n, struct device *d) { return -ENOENT; }
#define release_firmware(f) do { } while (0)
struct ethtool_ops {
	int supported_coalesce_params;
	void (*get_drvinfo)(struct net_device *, struct ethtool_drvinfo *);
	void *get_link, *get_ts_info;
	void (*get_ringparam)(struct net_device *, struct ethtool_ringparam *, struct kernel_ethtool_ringparam *, struct netlink_ext_ack *);
	void (*get_strings)(struct net_device *, u32, u8 *);
	int (*get_sset_count)(struct net_device *, int);
	void (*get_ethtool_stats)(struct net_device *, struct ethtool_stats *, u64 *);
	int (*get_coalesce)(struct net_device *, struct ethtool_coalesce *, struct kernel_ethtool_coalesce *, struct netlink_ext_ack *);
	int (*set_coalesce)(struct net_device *, struct ethtool_coalesce *, struct kernel_ethtool_coalesce *, struct netlink_ext_ack *);
	int (*flash_device)(struct net_device *, struct ethtool_flash *);
};
#define ethtool_op_get_link NULL
#define ethtool_op_get_ts_info NULL
struct net_device_ops {
	int (*ndo_open)(struct net_device *);
	int (*ndo_stop)(struct net_device *);
	int (*ndo_start_xmit)(struct sk_buff *, struct net_device *);
	void (*ndo_set_rx_mode)(struct net_device *);
	void (*ndo_tx_timeout)(struct net_device *, unsigned int);
	int (*ndo_set_mac_address)(struct net_device *, void *);
	void *ndo_validate_addr;
	netdev_features_t (*ndo_fix_features)(struct net_device *, netdev_features_t);
	int (*ndo_set_features)(struct net_device *, netdev_features_t);
};
struct wireless_dev;
struct net_device {
	char name[IFNAMSIZ];
	u8 dev_addr[ETH_ALEN];
	unsigned int mtu;
	int irq, watchdog_timeo;
	netdev_features_t features, hw_features, wanted_features;
	unsigned int tso_max;
	const struct net_device_ops *netdev_ops;
	const struct ethtool_ops *ethtool_ops;
	struct { unsigned long rx_packets, tx_packets, rx_bytes, tx_bytes, tx_dropped, rx_dropped; } stats;
	struct wireless_dev *ieee80211_ptr;
	struct device *parent;
	bool registered, running, carrier, stopped;
	unsigned int queued, completed;		// byte queue limits: num_queued, num_completed
	char priv[] __aligned(16);
};
#define netdev_priv(d) ((void *)(d)->priv)
static inline struct net_device *alloc_etherdev(size_t n)
{
	struct net_device *d = kzalloc(sizeof(*d) + n, GFP_KERNEL);

	if (d)
		d->carrier = true;
	return d;
}
static inline void free_netdev(struct net_device *d)	// with what is in it: none of that may be waiting to run
{
	void *end = (char *)d + malloc_usable_size(d);

	for (struct timer_list **t = &timers; *t; )
		if ((void *)*t > (void *)d && (void *)*t < end) {
			if ((*t)->pending)
				FAIL("freed with a timer");
			*t = (*t)->next;
		} else {
			t = &(*t)->next;
		}
	for (size_t i = 0; i < ARRAY_SIZE(works); i++)
		if ((void *)works[i] > (void *)d && (void *)works[i] < end) {
			if (works[i]->pending)
				FAIL("freed with work");
			works[i] = NULL;
		}
	free(d);
}
#define netif_running(d) ((d)->running)
#define netif_carrier_ok(d) ((d)->carrier)
#define netif_carrier_on(d) ((d)->carrier = true)
#define netif_carrier_off(d) ((d)->carrier = false)
#define netif_stop_queue(d) ((d)->stopped = true)
#define netif_start_queue(d) ((d)->stopped = false)
#define netif_wake_queue netif_start_queue
#define netif_schedule_queue(q) ((void)(q))
#define netdev_get_tx_queue(d, n) (d)
#define netif_tx_lock_bh(d) do { } while (0)	// with other CPUs: txq_test.c
#define netif_tx_unlock_bh(d) do { } while (0)
#define netif_trans_update(d) do { } while (0)
#define netif_set_tso_max_size(d, n) ((d)->tso_max = (n))
#define netdev_xmit_more() 0
static inline void netdev_reset_queue(struct net_device *d) { d->queued = d->completed = 0; }
static inline void netdev_sent_queue(struct net_device *d, unsigned int n) { d->queued += n; }
static inline void netdev_completed_queue(struct net_device *d, unsigned int p, unsigned int n)
{
	if (n > d->queued - d->completed)
		FAIL("dql_completed: BUG_ON");
	d->completed += n;
}
#define eth_hw_addr_set(d, a) memcpy((d)->dev_addr, a, ETH_ALEN)
static inline void eth_random_addr(u8 *a) { for (int i = 0; i < 6; i++) a[i] = rand(); a[0] = (a[0] & 0xfe) | 2; }
#define eth_hw_addr_random(d) eth_random_addr((d)->dev_addr)
#define is_multicast_ether_addr(a) ((a)[0] & 1)
#define is_local_ether_addr(a) ((a)[0] & 2)
#define is_valid_ether_addr(a) (!((a)[0] & 1) && memcmp(a, "\0\0\0\0\0", 6))
#define ether_addr_equal(a, b) (!memcmp(a, b, ETH_ALEN))
#define ether_addr_copy(d, s) memcpy(d, s, ETH_ALEN)
#define eth_mac_addr NULL
#define eth_validate_addr NULL
#define eth_type_trans(s, d) 8
int register_netdevice(struct net_device *d);
void unregister_netdev(struct net_device *d);

// ---- NAPI, one softirq at a time, run by the test
struct napi_struct { struct net_device *dev; int (*poll)(struct napi_struct *, int); int weight; bool added, enabled, sched; struct napi_struct *next; };
extern struct napi_struct *napis;
static inline void netif_napi_add_weight(struct net_device *d, struct napi_struct *n, int (*p)(struct napi_struct *, int), int w)
{
	*n = (struct napi_struct){ .dev = d, .poll = p, .weight = w, .added = true, .next = napis };
	napis = n;
}
static inline void napi_enable(struct napi_struct *n) { n->enabled = true; }
static inline void napi_disable(struct napi_struct *n)
{
	if (!n->enabled) {
		puts("FAIL napi_disable() of what is not enabled: never comes back");
		exit(1);
	}
	n->enabled = n->sched = false;
}
static inline void netif_napi_del(struct napi_struct *n)
{
	struct napi_struct **p = &napis;

	while (*p != n)
		p = &(*p)->next;
	*p = n->next;
	n->added = false;
}
static inline void napi_schedule(struct napi_struct *n) { if (!n->added) FAIL("NAPI that is gone is scheduled"); else n->sched = n->enabled; }
#define napi_complete_done(n, w) do { } while (0)
extern int delivered;
void heard(struct sk_buff *s);	// the test: how long, and what is in it
#define napi_gro_receive(n, s) do { delivered++; heard(s); kfree_skb(s); } while (0)
static inline void kfree_skb(struct sk_buff *s)
{
	if (!s)
		return;
	for (int i = 0; i < s->sh.nr_frags; i++)
		free(s->sh.frags[i].p);
	free(s->buf);
	free(s);
}
#define dev_kfree_skb_irq kfree_skb
#define dev_kfree_skb_any kfree_skb
#define dev_consume_skb_any kfree_skb
#define consume_skb kfree_skb
#define skb_shinfo(s) (&(s)->sh)
#define skb_frag_address_safe(f) ((f)->p)
#define skb_frag_size(f) ((f)->n)
#define skb_frag_page(f) (f)
#define page_size(f) ((f)->room)
#define SKB_TRUESIZE(n) ((n) + 500)
#define skb_end_offset(s) ((s)->room)
#define skb_linearize(s) 0
#define skb_reserve(s, n) ((s)->data += (n))
#define skb_reset_mac_header(s) do { } while (0)
extern int no_skb;	// so many of the next ones cannot be had
static inline void *skb_put(struct sk_buff *s, unsigned int n)
{
	u8 *p = s->data + s->len;

	if (s->data_len || p + n > s->buf + s->room)
		FAIL("skb_over_panic");
	s->len += n;
	return p;
}
static inline struct sk_buff *alloc_skb_with_frags(unsigned long linear, unsigned long frags, int order, int *err, gfp_t f)
{
	struct sk_buff *s;

	if (no_skb) {
		no_skb--;
		*err = -ENOBUFS;
		return NULL;
	}
	s = calloc(1, sizeof(*s));
	s->data = s->buf = malloc(s->room = linear);
	s->truesize = SKB_TRUESIZE(linear) + frags;
	while (frags) {
		skb_frag_t *g = &s->sh.frags[s->sh.nr_frags++];

		g->room = 4096 << order;
		g->n = frags < g->room ? frags : g->room;
		g->p = malloc(g->n);
		frags -= g->n;
	}
	return s;
}
static inline struct sk_buff *napi_alloc_skb(struct napi_struct *n, unsigned int len)
{
	int err;
	struct sk_buff *s = alloc_skb_with_frags(len, 0, 0, &err, GFP_ATOMIC);

	if (s)
		s->dev = n->dev;
	return s;
}
static inline int skb_copy_bits(const struct sk_buff *s, int off, void *to, int n)
{
	int head = s->len - s->data_len, k;

	if (off + n > s->len)
		return -EFAULT;
	k = off >= head ? 0 : n < head - off ? n : head - off;
	memcpy(to, s->data + off, k);
	off -= head - k;
	for (int i = 0; k < n; i++) {
		const skb_frag_t *g = &s->sh.frags[i];
		int m = off < 0 ? 0 : off;

		if (m < g->n) {
			int l = n - k < g->n - m ? n - k : g->n - m;

			memcpy((u8 *)to + k, g->p + m, l);
			k += l;
			off = 0;
		} else {
			off = m - g->n;
		}
	}
	return 0;
}
static inline int pskb_trim(struct sk_buff *s, unsigned int n)	// gives the pages behind it back, truesize stays
{
	int left;

	if (n >= s->len)
		return 0;
	left = (int)n - (int)(s->len - s->data_len);
	s->data_len = left > 0 ? left : 0;
	s->len = n;
	for (int i = 0, was = s->sh.nr_frags; i < was; i++) {
		skb_frag_t *g = &s->sh.frags[i];

		if (left <= 0) {
			free(g->p);
			s->sh.nr_frags--;
		} else if (g->n > left) {
			g->n = left;
		}
		left -= g->n;
	}
	return 0;
}
#define virtio_legacy_is_little_endian() true
static inline int virtio_net_hdr_from_skb(const struct sk_buff *s, struct virtio_net_hdr *h, bool le, bool valid, int vlan)
{
	*h = (struct virtio_net_hdr){ .gso_type = s->gso };
	return 0;
}
static inline int virtio_net_hdr_to_skb(struct sk_buff *s, const struct virtio_net_hdr *h, bool le) { s->gso = h->gso_type; return 0; }

// ---- the host, and the rest of arch/um
#define user_msghdr msghdr
int um_request_irq(int irq, int fd, int type, irqreturn_t (*h)(int, void *), unsigned long fl, const char *name, void *id);
void um_free_irq(int irq, void *id);
#define deactivate_fd(fd, irq) do { } while (0)
void os_close_file(int fd);
struct mc_device { struct list_head list; char *name; int (*config)(char *, char **); int (*get_config)(void); int (*id)(char **, int *, int *); int (*remove)(int, char **); };
#define mconsole_register_dev(m) do { } while (0)
#define __setup(s, f) static int early(char *v) { return f(v); }
#define __uml_help(f, ...)
#define late_initcall(f) static int boot(void) { return f(); }
#define __initcall(f) static int boot2(void) __attribute__((unused)); static int boot2(void) { return f(); }

#define module_param_named(n, v, t, p)
#define module_param(v, t, p)
struct kernel_param;
struct kernel_param_ops { int (*set)(const char *, const struct kernel_param *); };
#define module_param_cb(n, o, a, p) static const struct kernel_param_ops *n##_param = o
#define KBUILD_MODNAME "vector"
#define MODULE_PARAM_PREFIX KBUILD_MODNAME "."

// ---- 802.11 and cfg80211
#include "nl80211.h"
#include "ieee80211-ht.h"
#include "ieee80211-vht.h"
#include "80211.inc"
struct cfg80211_scan_request { int dummy; };
struct cfg80211_bss { int refs; u8 bssid[ETH_ALEN]; u16 capability, beacon_interval; s32 signal; const struct ieee80211_channel *channel; size_t len; u8 ie[256]; };
struct station_info { u64 filled; u32 tx_packets, rx_packets, tx_failed; s8 signal; struct rate_info txrate, rxrate; };
struct cfg80211_connect_params {
	const u8 *bssid, *ssid, *ie;
	size_t ssid_len, ie_len;
	struct { const u8 *psk; } crypto;
};
struct wiphy_work { void (*func)(struct wiphy *, struct wiphy_work *); };
struct wiphy_delayed_work { struct wiphy_work work; bool pending; unsigned long at; struct wiphy *wiphy; struct wiphy_delayed_work *next; };
struct cfg80211_ops {
	int (*scan)(struct wiphy *, struct cfg80211_scan_request *);
	int (*connect)(struct wiphy *, struct net_device *, struct cfg80211_connect_params *);
	int (*disconnect)(struct wiphy *, struct net_device *, u16);
	int (*get_station)(struct wiphy *, struct wireless_dev *, const u8 *, struct station_info *);
	int (*dump_station)(struct wiphy *, struct wireless_dev *, int, u8 *, struct station_info *);
	int (*get_channel)(struct wiphy *, struct wireless_dev *, unsigned int, struct cfg80211_chan_def *);
	int (*set_power_mgmt)(struct wiphy *, struct net_device *, bool, int);
};
enum { CFG80211_SIGNAL_TYPE_MBM = 1, CFG80211_BSS_FTYPE_PRESP = 2, WIPHY_FLAG_SUPPORTS_FW_ROAM = 4 };
struct wiphy {
	const struct cfg80211_ops *ops;
	bool registered;
	int max_scan_ssids, max_scan_ie_len, signal_type;
	u32 interface_modes, flags;
	struct ieee80211_supported_band *bands[NUM_NL80211_BANDS];
	const u32 *cipher_suites, *akm_suites;
	int n_cipher_suites, n_akm_suites;
	u8 perm_addr[ETH_ALEN];
	u8 ext[16];
	struct wiphy_delayed_work *dw;
	struct cfg80211_scan_request *scan;
	int scans_done, scans_aborted;
	struct cfg80211_bss *bss;
	char priv[] __aligned(16);
};
struct event { char what; int status; struct cfg80211_bss *bss; u8 addr[ETH_ALEN]; size_t req_len, resp_len; u8 req[512], resp[256]; };
struct wireless_dev {
	struct wiphy *wiphy;
	int iftype;
	struct net_device *netdev;
	bool connected;
	size_t ssid_len;
	struct cfg80211_bss *current_bss;
	int n;
	struct event ev[8];
};
#define wiphy_priv(w) ((void *)(w)->priv)
#define DBM_TO_MBM(x) ((x) * 100)
struct wiphy *wiphy_new(const struct cfg80211_ops *o, int n);
void wiphy_free(struct wiphy *w);
int wiphy_register(struct wiphy *w);
void wiphy_unregister(struct wiphy *w);
#define wiphy_ext_feature_set(w, f) ((void)((w)->ext[(f) / 8] |= 1 << ((f) % 8)))
struct wguard { int x; };
static inline void unguard(struct wguard *g) { spin_unlock(&wmtx); }
#define guard(c) guard_##c
#define guard_wiphy(w) struct wguard g_ __attribute__((cleanup(unguard))) = { ({ spin_lock(&wmtx); (void)(w); 0; }) }
#define HELD() do { if (!wmtx) FAIL("%s without the wiphy lock", __func__); } while (0)
static inline void wiphy_delayed_work_init(struct wiphy_delayed_work *d, void (*f)(struct wiphy *, struct wiphy_work *)) { *d = (struct wiphy_delayed_work){ .work.func = f }; }
static inline void wiphy_delayed_work_queue(struct wiphy *w, struct wiphy_delayed_work *d, unsigned long delay)
{
	HELD();
	if (!d->wiphy) {
		d->wiphy = w;
		d->next = w->dw;
		w->dw = d;
	}
	d->pending = true;
	d->at = jiffies + delay;
}
static inline void wiphy_delayed_work_cancel(struct wiphy *w, struct wiphy_delayed_work *d) { HELD(); d->pending = false; }
struct cfg80211_bss *cfg80211_inform_bss(struct wiphy *w, struct ieee80211_channel *c, int ftype, const u8 *bssid, u64 tsf,
	u16 cap, u16 interval, const u8 *ie, size_t n, s32 signal, gfp_t gfp);
void cfg80211_put_bss(struct wiphy *w, struct cfg80211_bss *b);
void cfg80211_scan_done(struct cfg80211_scan_request *r, struct cfg80211_scan_info *i);
void cfg80211_connect_bss(struct net_device *d, const u8 *bssid, struct cfg80211_bss *b, const u8 *req, size_t nreq,
	const u8 *resp, size_t nresp, int status, gfp_t gfp, enum nl80211_timeout_reason r);
#define cfg80211_connect_result(d, a, q, nq, p, np, s, g) cfg80211_connect_bss(d, a, NULL, q, nq, p, np, s, g, 0)
void cfg80211_disconnected(struct net_device *d, u16 reason, const u8 *ie, size_t n, bool local, gfp_t gfp);
void cfg80211_port_authorized(struct net_device *d, const u8 *peer, const u8 *td, u8 n, gfp_t gfp);
