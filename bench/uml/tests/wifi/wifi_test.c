// The Wi-Fi of patches 0186 to 0188, and vnet=1 (0191) on it, as cfg80211 and the net core see it. One child process per boot: the drivers'
// variables are set once.
#include <sanitizer/lsan_interface.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>
#include "kshim.h"
#include "user.inc"
struct arglist *uml_parse_vector_ifspec(char *arg);
char *uml_vector_fetch_arg(struct arglist *ifspec, char *token);
struct vector_fds *uml_vector_user_open(int unit, struct arglist *parsed);
int uml_vector_recvmsg(int fd, void *hdr, int flags);
int uml_vector_writev(int fd, void *hdr, int n);
int uml_vector_sendmmsg(int fd, void *v, unsigned int n, unsigned int flags);
int uml_vector_recvmmsg(int fd, void *v, unsigned int n, unsigned int flags);
#define uml_vector_default_bpf(m) NULL
#define uml_vector_user_bpf(f) NULL
static int uml_vector_attach_bpf(int fd, void *b) { return 0; }
static int uml_vector_detach_bpf(int fd, void *b) { return 0; }
#define uml_raw_enable_qdisc_bypass(fd) true
#include "um_wifi.c"
#undef pr_fmt
#include "vector_kern.c"
#undef pr_fmt
#define pr_fmt(f) f
#include "args.inc"
#include "bands.inc"
#include "bess.inc"
// What cfg80211 asks a minute after a channel was heard for the first time (reg_check_chans_work): is the channel in use allowed?
#define cfg80211_chandef_get_width(c) nl80211_chan_width_to_mhz((c)->width)
#define cfg80211_chandef_is_s1g(c) false
#define cfg80211_s1g_usable(w, c) false
#define cfg80211_edmg_usable(w, a, b, c, d) false
#define cfg80211_chandef_is_edmg(c) false
#define cfg80211_edmg_chandef_valid(c) false
#define valid_puncturing_bitmap(c, ...) (!(c)->punctured)
#define cfg80211_s1g_get_start_freq_khz(c) 0
#define cfg80211_s1g_get_end_freq_khz(c) 0
#define ieee80211_channel_to_khz(c) (MHZ_TO_KHZ((c)->center_freq) + (c)->freq_offset)
#define ieee80211_chandef_to_khz(c) (MHZ_TO_KHZ((c)->center_freq1) + (c)->freq1_offset)
#define WARN_ON_ONCE(c) WARN_ON(c)
struct ieee80211_sband_iftype_data { struct { bool has_eht; struct { u8 phy_cap_info[9]; } eht_cap_elem; } eht_cap; };
#define IEEE80211_EHT_PHY_CAP0_320MHZ_IN_6GHZ 2
#define for_each_sband_iftype_data(s, i, d) for (i = 0, d = NULL; d; )	// 6 GHz only
#include "chan.inc"

static int *checks;	// of all the children
int bad, fail_alloc, no_skb, rtnl, wmtx, delivered;
char klog[8192];
unsigned long jiffies = 1000;
struct timer_list *timers;
struct work_struct *works[4];
struct napi_struct *napis;
bool pdev_there[8];
int build_transport_data(struct vector_private *vp) { return build_bess_transport_data(vp); }

#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); ++*checks; \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define STR(a, b) do { const char *x_ = (a); ++*checks; \
	if (strcmp(x_, b)) { bad++; printf("FAIL %s:%d: %s = \"%s\", not \"%s\"\n", __FILE__, __LINE__, #a, x_, b); } } while (0)

void logf_(const char *f, ...)
{
	size_t n = strlen(klog);
	va_list a;

	va_start(a, f);
	vsnprintf(klog + n, sizeof(klog) - n, f, a);
	va_end(a);
}

// ---- cfg80211
static int fail_register;	// the next wiphy_register() fails
static struct wiphy *phy;
struct wiphy *wiphy_new(const struct cfg80211_ops *o, int n)
{
	struct wiphy *w = kzalloc(sizeof(*w) + n, GFP_KERNEL);

	if (w)
		w->ops = o;
	return w;
}
void wiphy_free(struct wiphy *w) { EQ(w->registered, 0); cfg80211_put_bss(w, w->bss); free(w); }
int wiphy_register(struct wiphy *w)
{
	if (rtnl)
		FAIL("wiphy_register() takes the rtnl itself");
	if (fail_register)
		return fail_register;
	for (int b = 0; b < NUM_NL80211_BANDS; b++)
		if (w->bands[b]) {
			EQ(w->bands[b]->band, b);
			EQ(w->bands[b]->channels->band, b);
			set_mandatory_flags_band(w->bands[b]);
		}
	EQ(w->interface_modes, BIT(NL80211_IFTYPE_STATION));
	w->registered = true;
	phy = w;
	return 0;
}
void wiphy_unregister(struct wiphy *w) { EQ(w->registered, 1); w->registered = false; phy = NULL; }
void cfg80211_put_bss(struct wiphy *w, struct cfg80211_bss *b) { if (b && !--b->refs) free(b); }
struct cfg80211_bss *cfg80211_inform_bss(struct wiphy *w, struct ieee80211_channel *c, int ftype, const u8 *bssid, u64 tsf,
	u16 cap, u16 interval, const u8 *ie, size_t n, s32 signal, gfp_t gfp)
{
	struct cfg80211_bss *b = kzalloc(sizeof(*b), GFP_KERNEL);

	HELD();
	if (!b)
		return NULL;
	*b = (struct cfg80211_bss){ .refs = 2, .capability = cap, .beacon_interval = interval, .signal = signal, .channel = c, .len = n };
	memcpy(b->bssid, bssid, ETH_ALEN);
	memcpy(b->ie, ie, n);
	cfg80211_put_bss(w, w->bss);	// one of them is the list's
	return w->bss = b;
}
void cfg80211_scan_done(struct cfg80211_scan_request *r, struct cfg80211_scan_info *i)
{
	HELD();
	EQ(r == phy->scan, 1);
	phy->scan = NULL;
	phy->scans_done++;
	phy->scans_aborted += i->aborted;
	free(r);
}
static struct event *add_event(struct net_device *d, char what)
{
	struct wireless_dev *wd = d->ieee80211_ptr;

	if (wd->n == ARRAY_SIZE(wd->ev))
		exit(printf("FAIL too many events\n"));
	memset(&wd->ev[wd->n], 0, sizeof(wd->ev[0]));
	wd->ev[wd->n].what = what;
	return &wd->ev[wd->n++];
}
void cfg80211_connect_bss(struct net_device *d, const u8 *bssid, struct cfg80211_bss *b, const u8 *req, size_t nreq,
	const u8 *resp, size_t nresp, int status, gfp_t gfp, enum nl80211_timeout_reason r)
{
	struct event *e = add_event(d, status ? 'f' : 'c');

	EQ(!status, !!b);	// or it has to look for it, and warns if it is not there
	EQ(!status, !!bssid);
	e->status = status;
	e->bss = b;
	if (bssid)
		memcpy(e->addr, bssid, ETH_ALEN);
	memcpy(e->req, req ?: (u8 *)"", e->req_len = nreq);
	memcpy(e->resp, resp ?: (u8 *)"", e->resp_len = nresp);
}
void cfg80211_disconnected(struct net_device *d, u16 reason, const u8 *ie, size_t n, bool local, gfp_t gfp)
{
	add_event(d, 'd')->status = reason;
	EQ(local, 1);
}
void cfg80211_port_authorized(struct net_device *d, const u8 *peer, const u8 *td, u8 n, gfp_t gfp)
{
	memcpy(add_event(d, 'p')->addr, peer, ETH_ALEN);
}
static struct event last;	// the last connect result, good or bad
static const char *events(struct net_device *d)	// what the supplicant is told, one letter each
{
	static char s[ARRAY_SIZE(((struct wireless_dev *)0)->ev) + 1];
	struct wireless_dev *wd = d->ieee80211_ptr;
	int i;

	for (i = 0; i < wd->n; i++) {
		struct event *e = &wd->ev[i];

		s[i] = e->what;
		if (e->what == 'c' || e->what == 'f')
			last = *e;
		if (e->what == 'c' || e->what == 'd') {
			cfg80211_put_bss(wd->wiphy, wd->current_bss);
			wd->current_bss = e->bss;
			wd->connected = e->what == 'c';
		}
		if (e->what == 'd' || e->what == 'f')
			wd->ssid_len = 0;
		if (e->what == 'p') {
			WARN_ON(!wd->connected);
			WARN_ON(memcmp(e->addr, wd->current_bss->bssid, ETH_ALEN));
		}
	}
	s[i] = 0;
	wd->n = 0;
	return s;
}
static int scan(struct net_device *d)
{
	struct cfg80211_scan_request *r;
	int err;

	if (phy->scan)
		return -EBUSY;
	guard(wiphy)(phy);
	r = phy->scan = malloc(sizeof(*r));
	err = phy->ops->scan(phy, r);
	if (err)
		free(r), phy->scan = NULL;
	return err;
}
static const u8 PMK[32], RSN[] = { 48, 2, 1, 0 };	// what the supplicant sends along
static int connect_(struct net_device *d, const char *name, const u8 *ap, bool key)
{
	struct cfg80211_connect_params p = { .bssid = ap, .ssid = (u8 *)name, .ssid_len = strlen(name), .ie = RSN, .ie_len = sizeof(RSN),
		.crypto.psk = key ? PMK : NULL };
	struct wireless_dev *wd = d->ieee80211_ptr;
	int err;

	guard(wiphy)(phy);
	wd->ssid_len = p.ssid_len;
	err = phy->ops->connect(phy, d, &p);
	if (err && !wd->connected)
		wd->ssid_len = 0;
	return err;
}
static int disconnect(struct net_device *d, int reason)
{
	struct wireless_dev *wd = d->ieee80211_ptr;
	int err = 0;

	guard(wiphy)(phy);
	if (wd->ssid_len)
		err = phy->ops->disconnect(phy, d, reason);
	if (!wd->connected)
		wd->ssid_len = 0;
	return err;
}

// ---- the net core
static struct net_device *devs[4];
static struct net_device *dev(const char *name)
{
	for (size_t i = 0; i < ARRAY_SIZE(devs); i++)
		if (devs[i] && !strcmp(devs[i]->name, name))
			return devs[i];
	return NULL;
}
static int fail_netdev;
int register_netdevice(struct net_device *d)
{
	size_t i = 0;

	ASSERT_RTNL();
	EQ(!!dev(d->name), 0);
	if (fail_netdev)
		return fail_netdev;
	if (d->ieee80211_ptr) {
		EQ(d->ieee80211_ptr->wiphy->registered, 1);
		EQ(d->ieee80211_ptr->iftype, NL80211_IFTYPE_STATION);
		d->ieee80211_ptr->netdev = d;
	}
	while (devs[i])
		i++;
	devs[i] = d;
	return 0;
}
static void down(struct net_device *d);
void unregister_netdev(struct net_device *d)
{
	down(d);
	for (size_t i = 0; i < ARRAY_SIZE(devs); i++)
		if (devs[i] == d)
			devs[i] = NULL;
	if (d->ieee80211_ptr)
		events(d);
}
static int up(struct net_device *d)
{
	int err;

	rtnl_lock();
	d->running = true;
	err = d->netdev_ops->ndo_open(d);
	if (err)
		d->running = false;
	rtnl_unlock();
	return err;
}
static void down(struct net_device *d)
{
	if (!d->running)
		return;
	rtnl_lock();
	if (d->ieee80211_ptr)
		disconnect(d, 3);	// cfg80211, before the driver is asked
	d->running = false;
	d->netdev_ops->ndo_stop(d);
	if (d->ieee80211_ptr && phy->scan)
		FAIL("kernel warning: down with a scan");
	rtnl_unlock();
}

// ---- the host side: a socket that takes what it has room for, and packets that wait
static bool isopen[8];
static int nopen, room = 1 << 20, sent, waiting, fail_open, fail_irq, irqs;
static bool agree = true, vnet[8];	// what the other side says to vnet=1; what was agreed on for each device
static int asked;
static int wait_len = 60, wait_gso, got_gso, got_heavy;	// the packets that wait, and what came of them
struct vector_fds *uml_vector_user_open(int unit, struct arglist *p)
{
	struct vector_fds *f;

	STR(uml_vector_fetch_arg(p, "dst"), "/tmp/net");
	if (fail_open)
		return NULL;
	f = calloc(1, sizeof(*f));
	if (uml_vector_fetch_arg(p, "vnet")) {
		STR(uml_vector_fetch_arg(p, "vnet"), "1");
		asked++;
		f->vnet = agree;
	}
	vnet[unit] = f->vnet;
	f->rx_fd = f->tx_fd = 100 + unit;	// one fd under two names, as the transport has it
	EQ(isopen[unit], 0);
	isopen[unit] = true;
	nopen++;
	return f;
}
void os_close_file(int fd)	// once: by the second time the number may be another CPU's
{
	EQ(fd >= 100 && fd < 100 + ARRAY_SIZE(isopen) && isopen[fd - 100], 1);
	isopen[fd - 100] = false;
	nopen--;
}
int uml_vector_recvmsg(int fd, void *hdr, int flags) { return 0; }
int uml_vector_writev(int fd, void *hdr, int n) { return 0; }
int uml_vector_sendmmsg(int fd, void *v, unsigned int n, unsigned int flags)
{
	struct mmsghdr *m = v;
	int k = n < room ? n : room;

	for (int i = 0; i < k; i++) {	// with a header exactly if that is what they agreed on
		struct msghdr *h = &m[i].msg_hdr;
		int head = vnet[fd - 100] ? 10 : 0;

		EQ(h->msg_iovlen, head ? 2 : 1);
		EQ(h->msg_iov[h->msg_iovlen - 1].iov_len >= 60, 1);
		if (head)
			EQ(h->msg_iov[0].iov_len, head);
	}
	room -= k;
	sent += k;
	return k;
}
int uml_vector_recvmmsg(int fd, void *v, unsigned int n, unsigned int flags)
{
	struct mmsghdr *m = v;
	int k = n < waiting ? n : waiting;

	for (int i = 0; i < k; i++) {
		static u8 b[10 + 65536];
		int len = wait_len, j = 0;

		if (vnet[fd - 100]) {	// the header is not sent otherwise, and a peer that has it sends it always
			memcpy(b, &(struct virtio_net_hdr){ .gso_type = wait_gso }, 10);
			len += j = 10;
		}
		for (int c = 0; j < len; j++)
			b[j] = c++ % 251;
		m[i].msg_len = 0;
		for (int e = 0; e < m[i].msg_hdr.msg_iovlen; e++) {
			struct iovec *o = &m[i].msg_hdr.msg_iov[e];
			int l = len - m[i].msg_len < o->iov_len ? len - m[i].msg_len : o->iov_len;

			if (l)
				memcpy(o->iov_base, b + m[i].msg_len, l);
			m[i].msg_len += l;
		}
	}
	waiting -= k;
	return k;
}
void heard(struct sk_buff *s)
{
	static u8 b[65536];
	int i;

	EQ(s->len, wait_len);
	EQ(skb_copy_bits(s, 0, b, s->len), 0);
	for (i = 0; i < s->len && b[i] == i % 251; i++)
		;
	EQ(i, s->len);
	got_gso += !!s->gso;
	if (s->truesize > 2 * s->len + 40000)
		got_heavy++;
}
int um_request_irq(int irq, int fd, int type, irqreturn_t (*h)(int, void *), unsigned long fl, const char *name, void *id)
{
	if (fail_irq && !--fail_irq)
		return -EBUSY;
	irqs++;
	return irq;
}
void um_free_irq(int irq, void *id) { irqs--; }

static void softirq(void)
{
	int rounds = 0;

	for (bool again = true; again && rounds++ < 500;) {	// with the socket full it polls and polls
		again = false;
		for (struct napi_struct *n = napis; n; n = n->next)
			if (n->sched) {
				n->sched = false;
				n->poll(n, n->weight);
				again = true;
				break;
			}
	}
}
static bool slow_work;		// the work queue is busy with something else
static void pass(int ms)	// time goes by
{
	for (int j = msecs_to_jiffies(ms); j >= 0; j--) {
		for (struct timer_list *t = timers; t; t = t->next)
			if (t->pending && (long)(t->expires - jiffies) <= 0)
				t->pending = false, t->fn(t);
		for (size_t i = 0; i < ARRAY_SIZE(works); i++)
			if (works[i] && works[i]->pending && !slow_work)
				works[i]->pending = false, works[i]->fn(works[i]);
		for (struct wiphy_delayed_work *d = phy ? phy->dw : NULL; d; d = d->next)
			if (d->pending && (long)(d->at - jiffies) <= 0) {
				guard(wiphy)(phy);
				d->pending = false;
				d->work.func(d->wiphy, &d->work);
			}
		softirq();
		if (j)
			jiffies++;
	}
}
static void xmit(struct net_device *d, int n, int len)
{
	while (n--) {
		struct sk_buff *s = calloc(1, sizeof(*s));

		s->data = s->buf = calloc(1, len);
		s->len = len;
		s->dev = d;
		EQ(d->netdev_ops->ndo_start_xmit(s, d), NETDEV_TX_OK);
	}
}
static int rx(struct net_device *d, int n)	// how many of n get through
{
	int before = delivered;

	waiting = n;
	vector_rx_interrupt(d->irq, d);
	softirq();
	EQ(waiting, 0);
	return delivered - before;
}

// ---- one boot
static void start(const char *vec)
{
	EQ(early(strdup(vec)), 1);
	EQ(boot(), 0);
}
#define WIFI "0:transport=bess,dst=/tmp/net,mac=5a:94:ef:e4:0c:ee,wifi=1"
#define WIFI_VNET "0:transport=bess,dst=/tmp/net,mac=5a:94:ef:e4:0c:ee,vnet=1,wifi=1"	// as the app puts it
static const char *vec0 = WIFI;
#define ETH "0:transport=bess,dst=/tmp/net,mac=5a:94:ef:e4:0c:ee"
static const u8 AP[] = { 0x06, 0x11, 0x22, 0x33, 0x44, 0x55 };
static struct net_device *home(void)	// a Wi-Fi with the usual parameters, up
{
	ssid_arg = "486f6d652d33463741", bssid_arg = "06:11:22:33:44:55";	// Home-3F7A
	start(vec0);
	EQ(up(dev("wlan0")), 0);
	return dev("wlan0");
}
static const char *NAME = "Home-3F7A";
static void join(struct net_device *d)
{
	EQ(connect_(d, NAME, NULL, true), 0);
	pass(50);
	STR(events(d), "cp");
	EQ(netif_carrier_ok(d), 1);
}

// The elements, read by somebody who has not seen how they are written.
static const u8 *element(const u8 *p, size_t n, int id, int len)
{
	const u8 *found = NULL;
	size_t i = 0;

	while (i + 2 <= n) {
		if (p[i] == id) {
			EQ(found == NULL, 1);
			found = p + i + 2;
			if (len >= 0)
				EQ(p[i + 1], len);
		}
		i += 2 + p[i + 1];
	}
	EQ(i, n);
	return found;
}
static void wifi5(const u8 *p, size_t n, bool ap)
{
	const u8 *e = element(p, n, 1, 8);

	EQ(e && (e[0] & 0x7f) == 12 && (e[7] & 0x7f) == 108, 1);	// 6 to 54 Mbit/s: not a b-only network
	e = element(p, n, 45, 26);
	EQ(e && (e[0] & 2) && e[3] == 0xff && e[4] == 0xff && !e[5], 1);	// 40 MHz, two streams
	e = element(p, n, 191, 12);
	EQ(e && (e[4] | e[5] << 8) == 0xfffa && (e[8] | e[9] << 8) == 0xfffa, 1);	// two streams, MCS 9
	EQ((e[0] >> 2) & 3, 0);		// no more than 80 MHz
	e = element(p, n, 61, 22);
	EQ(!!e, ap);
	if (e)
		EQ(e[0] == 36 && (e[1] & 3) == 1 && (e[1] & 4), 1);	// channel 36 and the one above
	e = element(p, n, 192, 5);
	EQ(!!e, ap);
	if (e)
		EQ(e[0] == 1 && e[1] == 42 && !e[2], 1);	// 80 MHz around channel 42
}

static void t_eth(void)		// without wifi=1 it is what it was
{
	struct net_device *d;

	start(ETH);
	EQ(!!phy, 0);
	d = dev("eth1");
	EQ(!!d && !d->ieee80211_ptr && d->carrier, 1);
	EQ(up(d), 0);
	EQ(rx(d, 100), 100);
	xmit(d, 70, 1000);
	softirq();
	EQ(sent, 70);
	EQ(rescue_param->set("1", NULL), -ENODEV);
	down(d);
	EQ(!!strstr(klog, "um_wifi"), 0);
	EQ(d->carrier, 1);
}
static void t_eth_wifi0(void) { start(ETH ",wifi=0"); EQ(!!dev("eth1"), 1); EQ(!!phy, 0); }
static void t_no_cfg80211(void)	// cfg80211 does not want it: Ethernet, and it works
{
	fail_register = -EINVAL;
	start(WIFI);
	EQ(!!dev("wlan0"), 0);
	EQ(!!dev("eth1"), 1);
	EQ(!!strstr(klog, "um_wifi: no Wi-Fi (-22), it stays eth1\n"), 1);
	EQ(dev("eth1")->ieee80211_ptr == NULL && dev("eth1")->carrier, 1);
	EQ(up(dev("eth1")), 0);
	EQ(rx(dev("eth1"), 5), 5);
	EQ(rescue_param->set("1", NULL), -ENODEV);
}
static void t_no_memory(void)
{
	fail_alloc = 4;		// the arguments, the device, the net device, then the wiphy
	start(WIFI);
	EQ(fail_alloc, 0);
	EQ(!!dev("eth1") && dev("eth1")->carrier, 1);
}
static void t_no_netdev(void)	// nothing of the wiphy is left behind
{
	fail_netdev = -ENOMEM;
	__lsan_disable();	// the arguments: once per boot
	start(WIFI);
	__lsan_enable();
	EQ(!!phy, 0);
	EQ(!!wlan || pdev_there[0], 0);
}
static void t_attach(void)
{
	struct net_device *d = home();
	struct wiphy *w = phy;

	EQ(!!dev("eth1"), 0);
	EQ(d->carrier, 0);
	EQ(ether_addr_equal(w->perm_addr, d->dev_addr), 1);
	EQ(w->n_akm_suites == 1 && w->akm_suites[0] == 0x000fac02, 1);	// no WPA3, so nobody upgrades to it
	EQ(w->n_cipher_suites == 1 && w->cipher_suites[0] == 0x000fac04, 1);
	EQ(!!(w->ext[NL80211_EXT_FEATURE_4WAY_HANDSHAKE_STA_PSK / 8] & 1 << NL80211_EXT_FEATURE_4WAY_HANDSHAKE_STA_PSK % 8), 1);
	EQ(w->bands[NL80211_BAND_5GHZ]->channels->center_freq, 5180);
	STR(klog, "um_wifi: an imitation: WPA2, 866 Mbit/s, -48 dBm\n");
}
static void t_second(void)	// one name, one address: the second is Ethernet
{
	EQ(early(strdup("4:transport=bess,dst=/tmp/net,wifi=1")), 1);
	home();
	EQ(!!dev("wlan0") + !!dev("eth5") + !!dev("eth1"), 2);
}
static void t_scan(void)
{
	struct net_device *d = home();
	struct cfg80211_bss *b;
	const u8 *e;

	EQ(scan(d), 0);
	pass(90);
	EQ(phy->scans_done, 0);
	{
		guard(wiphy)(phy);
		EQ(phy->ops->scan(phy, phy->scan), -EBUSY);
	}
	pass(10);
	EQ(phy->scans_done, 1);
	EQ(phy->scans_aborted, 0);
	b = phy->bss;
	EQ(b->signal, -4800);
	EQ(b->channel->center_freq, 5180);
	EQ(b->capability, 0x11);	// ESS, privacy
	EQ(memcmp(b->bssid, AP, 6), 0);
	e = element(b->ie, b->len, 0, 9);
	EQ(memcmp(e, NAME, 9), 0);
	e = element(b->ie, b->len, 48, 20);	// version 1, CCMP, CCMP, PSK, no capabilities
	EQ(memcmp(e, "\1\0\0\x0f\xac\4\1\0\0\x0f\xac\4\1\0\0\x0f\xac\2\0\0", 20), 0);
	wifi5(b->ie, b->len, true);
	for (size_t i = 0, was = 0; i < b->len; was = b->ie[i], i += 2 + b->ie[i + 1])
		EQ(i == 0 || b->ie[i] > was, 1);
	EQ(scan(d), 0);		// again, and down in the middle of it
	pass(20);
	down(d);
	EQ(phy->scans_done, 2);
	EQ(phy->scans_aborted, 1);
	pass(500);
	EQ(phy->scans_done, 2);
}
static void t_open(void)
{
	struct net_device *d;

	sec = 0;
	d = home();
	EQ(scan(d), 0);
	pass(100);
	EQ(phy->bss->capability, 1);
	EQ(!!element(phy->bss->ie, phy->bss->len, 48, -1), 0);
	wifi5(phy->bss->ie, phy->bss->len, true);
	EQ(connect_(d, NAME, AP, false), 0);
	pass(50);
	STR(events(d), "c");
	EQ(d->carrier, 1);
	EQ(!!strstr(klog, "um_wifi: an imitation: open, 866 Mbit/s, -48 dBm\n"), 1);
}
static void t_connect(void)
{
	struct net_device *d = home();
	const u8 *e;

	EQ(rx(d, 40), 0);	// hears nothing yet
	EQ(connect_(d, NAME, AP, true), 0);
	pass(40);
	EQ(d->ieee80211_ptr->n, 0);
	pass(10);
	EQ(d->ieee80211_ptr->n, 2);
	STR(events(d), "cp");	// connected first, then the port
	EQ(last.bss != NULL && !memcmp(last.addr, AP, 6), 1);
	e = element(last.req, last.req_len, 48, 2);	// what the supplicant sent along is in there
	EQ(e && e[0] == 1, 1);
	wifi5(last.req, last.req_len, false);
	wifi5(last.resp, last.resp_len, true);
	EQ(d->carrier, 1);
	EQ(rx(d, 40), 40);
	xmit(d, 10, 100);
	EQ(sent, 10);
	klog[0] = 0;
	task = (struct task_struct){ "kworker/u16:3", 77 };
	EQ(disconnect(d, 3), 0);
	STR(klog, "um_wifi: disconnected, reason 3, by kworker/u16:3/77\n");	// WifiDrops.java reads it
	STR(events(d), "d");
	EQ(d->carrier, 0);
	EQ(rx(d, 40), 0);
	join(d);		// and once more, from the list, without an address
	EQ(connect_(d, NAME, AP, true), 0);	// asks again while connected
	pass(50);
	STR(events(d), "cp");
	EQ(connect_(d, NAME, (u8 *)"\2\0\0\0\0\1", true), -ENOENT);
	pass(50);
	STR(events(d), "");
	EQ(d->carrier, 1);
}
static void t_refused(void)
{
	static const struct { const char *name; const u8 *ap; bool key; const char *why; } T[] = {
		{ "Home-3F7B", NULL, true, "another name" }, { "Home-3F7", NULL, true, "another name" },
		{ "Home-3F7A0", NULL, true, "another name" }, { "Home-3F7A", (u8 *)"\2\0\0\0\0\1", true, "another access point" },
		{ "Home-3F7A", NULL, false, "no key came with it" },
	};
	struct net_device *d = home();

	for (size_t i = 0; i < ARRAY_SIZE(T); i++) {
		klog[0] = 0;
		EQ(connect_(d, T[i].name, T[i].ap, T[i].key), 0);
		pass(200);
		STR(events(d), "f");
		EQ(last.status, 1);
		EQ(d->carrier, 0);
		EQ(!!strstr(klog, T[i].why), 1);
	}
	join(d);
}
static void t_interrupted(void)	// each thing under way gets one answer
{
	struct net_device *d = home();

	EQ(connect_(d, NAME, NULL, true), 0);
	pass(20);
	EQ(disconnect(d, 3), 0);
	STR(events(d), "fd");
	pass(200);
	STR(events(d), "");
	EQ(connect_(d, NAME, NULL, true), 0);
	EQ(scan(d), 0);
	pass(20);
	down(d);
	STR(events(d), "fd");
	EQ(phy->scans_aborted, 1);
	pass(200);
	STR(events(d), "");
	EQ(d->carrier, 0);
	EQ(up(d), 0);
	EQ(connect_(d, "wrong", NULL, true), 0);	// changes its mind
	EQ(connect_(d, NAME, NULL, true), 0);
	pass(200);
	STR(events(d), "cp");
	down(d);		// when it is connected
	STR(events(d), "d");
	w_of(d)->connecting = d->carrier = true;	// not by way of cfg80211: the driver looks after itself
	rtnl_lock();
	um_wifi_stop(d);
	rtnl_unlock();
	STR(events(d), "f");
	EQ(d->carrier, 0);
	EQ(up(d), 0);
	fail_alloc = 1;		// no memory: refused at once
	EQ(connect_(d, NAME, NULL, true), -ENOMEM);
	pass(200);
	STR(events(d), "");
	EQ(connect_(d, NAME, NULL, true), 0);
	fail_alloc = 1;		// or when it was nearly there
	pass(50);
	STR(events(d), "f");
	EQ(d->carrier, 0);
	join(d);
}
static void t_station(void)
{
	struct net_device *d = home();
	struct station_info si = {};
	struct cfg80211_chan_def cd;
	u8 mac[6];

	EQ(phy->ops->dump_station(phy, d->ieee80211_ptr, 0, mac, &si), -ENOENT);
	EQ(phy->ops->get_channel(phy, d->ieee80211_ptr, 0, &cd), -ENODATA);
	join(d);
	rx(d, 7);
	xmit(d, 3, 100);
	EQ(phy->ops->dump_station(phy, d->ieee80211_ptr, 1, mac, &si), -ENOENT);
	EQ(phy->ops->dump_station(phy, d->ieee80211_ptr, 0, mac, &si), 0);
	EQ(memcmp(mac, AP, 6), 0);
	EQ(si.signal, -48);
	EQ(si.rx_packets, 7);
	EQ(si.tx_packets, 3);
	EQ(si.txrate.mcs == 9 && si.txrate.nss == 2 && si.txrate.bw == RATE_INFO_BW_80 && si.rxrate.mcs == 9, 1);
	EQ(phy->ops->get_station(phy, d->ieee80211_ptr, (u8 *)"\2\0\0\0\0\1", &si), -ENOENT);
	EQ(phy->ops->get_channel(phy, d->ieee80211_ptr, 0, &cd), 0);
	EQ(cd.chan->center_freq == 5180 && cd.center_freq1 == 5210 && cd.width == NL80211_CHAN_WIDTH_80, 1);
	EQ(cfg80211_chandef_usable(phy, &cd, IEEE80211_CHAN_DISABLED), 1);
	EQ(band5.n_channels, 4);
	if (band5.n_channels != 4)
		return;
	for (int i = 0; i < 4; i++) {
		EQ(band5.channels[i].center_freq, 5180 + 20 * i);
		band5.channels[i].flags = i ? IEEE80211_CHAN_NO_80MHZ : 0;
	}
	EQ(cfg80211_chandef_usable(phy, &cd, IEEE80211_CHAN_DISABLED), 0);	// the test can tell: that is what v167 did each minute
	band5.n_channels = 1;
	EQ(cfg80211_chandef_usable(phy, &cd, IEEE80211_CHAN_DISABLED), 0);
	rate = 1200;
	si = (struct station_info){};
	EQ(phy->ops->get_station(phy, d->ieee80211_ptr, AP, &si), 0);
	EQ(si.txrate.legacy == 12000 && !si.txrate.flags, 1);
}

// The parameters: a bad one gets the default, and the log has neither a name nor an address.
static const struct { const char *ssid, *bssid; int sec, rate, rssi; const char *name; int want_sec, want_rate, want_rssi, lines; } ARGS[] = {
	{ "e5aeb6e9878c", "06:11:22:33:44:55", 0, 1, -90, "\xe5\xae\xb6\xe9\x87\x8c", 0, 1, -90, 1 },
	{ "41", "06:11:22:33:44:55", 1, 6000, -20, "A", 1, 6000, -20, 1 },
	{ "4142434445464748494a4b4c4d4e4f505152535455565758595a303132333435", "06:11:22:33:44:55", 1, 866, -48,
	  "ABCDEFGHIJKLMNOPQRSTUVWXYZ012345", 1, 866, -48, 1 },
	{ "4142434445464748494a4b4c4d4e4f505152535455565758595a30313233343536", "06:11:22:33:44:55", 1, 866, -48, "Home", 1, 866, -48, 2 },
	{ NULL, NULL, 1, 866, -48, "Home", 1, 866, -48, 3 },
	{ "", "", 2, 0, 0, "Home", 1, 866, -48, 6 },
	{ "414", "06:11:22:33:44:5", -1, 6001, -91, "Home", 1, 866, -48, 6 },
	{ "4g", "07:11:22:33:44:55", 1, 866, -48, "Home", 1, 866, -48, 3 },	// not hex, a group address
	{ "410a42", "00:00:00:00:00:00", 1, 866, -48, "Home", 1, 866, -48, 3 },	// a new line in it
	{ "4100", "5a:94:ef:e4:0c:ee", 1, 866, -48, "Home", 1, 866, -48, 3 },	// a zero in it, the device's own address
	{ "417f", "06-11-22-33-44-55", 1, 866, -48, "Home", 1, 866, -48, 3 },
	{ "41", "06:11:22:33:44:55:66", 1, 866, -48, "A", 1, 866, -48, 2 },
};
static size_t arg;
static void t_args(void)
{
	int lines = 0;
	const u8 *e;

	ssid_arg = (char *)ARGS[arg].ssid, bssid_arg = (char *)ARGS[arg].bssid;
	sec = ARGS[arg].sec, rate = ARGS[arg].rate, rssi = ARGS[arg].rssi;
	start(WIFI);
	EQ(sec, ARGS[arg].want_sec);
	EQ(rate, ARGS[arg].want_rate);
	EQ(rssi, ARGS[arg].want_rssi);
	EQ(up(dev("wlan0")), 0);
	EQ(scan(dev("wlan0")), 0);
	pass(100);
	e = element(phy->bss->ie, phy->bss->len, 0, strlen(ARGS[arg].name));
	EQ(memcmp(e, ARGS[arg].name, strlen(ARGS[arg].name)), 0);
	EQ(is_valid_ether_addr(phy->bss->bssid), 1);
	EQ(ether_addr_equal(phy->bss->bssid, phy->perm_addr), 0);
	if (ARGS[arg].bssid && ARGS[arg].lines == 1)
		EQ(memcmp(phy->bss->bssid, AP, 6), 0);
	else if (ARGS[arg].lines == 3)
		EQ((phy->bss->bssid[0] & 3) == 2, 1);
	for (char *s = strtok(klog, "\n"); s; s = strtok(NULL, "\n"), lines++) {
		EQ(strncmp(s, "um_wifi: ", 9), 0);
		if (ARGS[arg].ssid && strlen(ARGS[arg].ssid) > 4)
			EQ(!!strstr(s, ARGS[arg].ssid) || !!strstr(s, ARGS[arg].name), 0);
		if (ARGS[arg].bssid && *ARGS[arg].bssid)
			EQ(!!strstr(s, ARGS[arg].bssid), 0);
	}
	EQ(lines, ARGS[arg].lines);
}

// Closing and opening: patch 0186.
static void t_unsent(void)
{
	struct net_device *d = home();
	struct ethtool_ringparam ring = {};
	struct ethtool_stats es;
	u64 st[VECTOR_NUM_STATS] = {};

	d->ethtool_ops->get_ringparam(d, &ring, NULL, NULL);
	EQ(ring.tx_pending, 64);
	join(d);
	room = 3;
	xmit(d, 40, 1000);	// nobody reads on the other side
	EQ(sent, 3);
	EQ(d->queued - d->completed, 37000);
	slow_work = true;
	d->netdev_ops->ndo_tx_timeout(d, 0);	// the watchdog has just noticed, its work comes later
	down(d);
	EQ(events(d)[0], 'd');
	ring = (struct ethtool_ringparam){};
	d->ethtool_ops->get_ringparam(d, &ring, NULL, NULL);	// asked while it is down
	d->ethtool_ops->get_ethtool_stats(d, &es, st);
	EQ(ring.tx_pending || st[0], 0);
	EQ(up(d), 0);
	EQ(d->queued - d->completed, 0);	// 37000 before: more than the limit, and it stood still
	join(d);
	sent = room = 0;
	xmit(d, 1, 1000);
	slow_work = false;
	pass(20);		// not now: with a packet on its way the next completion would be a BUG
	room = 1 << 20;
	napi_schedule(&((struct vector_private *)netdev_priv(d))->napi);
	softirq();
	EQ(sent, 1);
	EQ(d->queued - d->completed, 0);
}
static void t_fail_open(void)
{
	struct net_device *d = home();

	down(d);
	fail_open = 1;		// the other side is not there
	EQ(up(d) < 0, 1);
	fail_open = 0;
	for (int i = 1; i <= 2; i++) {
		fail_irq = i;
		EQ(up(d) < 0, 1);
		EQ(irqs, 0);
	}
	EQ(nopen, 0);
	EQ(up(d), 0);
	join(d);
	EQ(rx(d, 3), 3);
}
static void t_often(void)
{
	struct net_device *d = home();
	int scans = 0, joined = 0;

	srand(1);
	for (int i = 0; i < 1000; i++) {
		int r = rand();

		if (r & 1)
			scans += !scan(d);
		if (r & 2) {
			EQ(connect_(d, NAME, r & 4 ? AP : NULL, true), 0);
			pass(r >> 8 & 63);
			if (d->carrier) {
				joined++;
				EQ(rx(d, 30), 30);
				room = r >> 16 & 31;
				xmit(d, 20, 1500);
				room = 1 << 20;
			}
		}
		pass(r >> 20 & 127);
		down(d);
		events(d);
		EQ(nopen, 0);
		EQ(irqs, 0);
		EQ(d->carrier, 0);
		EQ(d->ieee80211_ptr->connected, 0);
		eth_hw_addr_random(d);	// as Android does
		agree = r >> 28 & 1;	// and a new vmnet may think differently
		EQ(up(d), 0);
	}
	EQ(asked, strstr(vec0, "vnet=1") ? 1001 : 0);
	EQ(phy->scans_done, scans);
	EQ(scans > 300 && joined > 100, 1);
	join(d);
}

// The way back: patch 0188.
static void t_rescue(void)
{
	struct net_device *d = home(), *e;

	join(d);
	EQ(rescue_param->set("x", NULL), -EINVAL);
	EQ(rescue_param->set("0\n", NULL), 0);
	EQ(!!dev("eth2"), 0);
	EQ(rescue_param->set("1\n", NULL), 0);
	EQ(!!strstr(klog, "um_wifi: rescue: eth2 is there\n") && !strstr(klog, "no Wi-Fi"), 1);
	EQ(rescue_param->set("1", NULL), -EALREADY);
	e = dev("eth2");
	EQ(e && !e->ieee80211_ptr && e->carrier, 1);
	EQ(ether_addr_equal(e->dev_addr, d->dev_addr), 1);
	EQ(dev("wlan0") == d && d->carrier && phy != NULL, 1);
	EQ(up(e), 0);
	EQ(rx(e, 9), 9);
	EQ(rx(d, 9), 9);	// wlan0 goes on
	xmit(e, 5, 100);
	EQ(sent, 5);
	down(d);
	EQ(up(d), 0);
	STR(uml_vector_fetch_arg(((struct vector_private *)netdev_priv(d))->parsed, "wifi"), "1");
	down(e);
}
static void t_rescue_taken(void)
{
	EQ(early(strdup("1:transport=bess,dst=/tmp/net")), 1);
	home();
	EQ(rescue_param->set("1", NULL), -EBUSY);
	EQ(!!strstr(klog, "um_wifi: rescue: no eth2 (-16)\n"), 1);
}
static void t_rescue_failed(void)	// nothing is left behind, and it can be tried again
{
	struct net_device *d = home();

	fail_netdev = -ENOMEM;
	EQ(rescue_param->set("1", NULL), -EIO);
	fail_netdev = 0;
	EQ(!!strstr(klog, "um_wifi: rescue: no eth2 (-5)\n"), 1);
	EQ(dev("wlan0") == d && !dev("eth2"), 1);
	join(d);
	EQ(rescue_param->set("1", NULL), 0);
	EQ(up(dev("eth2")), 0);
	EQ(rx(dev("eth2"), 4), 4);
}
static void t_remove(void)	// the management console takes it away
{
	struct net_device *d = home();
	char *err;

	__lsan_ignore_object(((struct vector_private *)netdev_priv(d))->parsed);	// it never was freed
	down(d);
	EQ(vector_remove(0, &err), 0);
	EQ(!!phy || !!wlan || !!dev("wlan0"), 0);
}


// All of it again with vnet=1: patch 0191.
static void again(struct net_device *d, bool yes)
{
	down(d);
	events(d);
	agree = yes;
	EQ(up(d), 0);
}
static void both_ways(struct net_device *d, bool head)	// small ones and big ones, with the header or without
{
	struct ethtool_ringparam ring = {};

	EQ(!!(d->features & NETIF_F_TSO), head);
	EQ(!!(d->hw_features & NETIF_F_TSO), head);
	EQ(!!(d->features & NETIF_F_HW_CSUM), head);
	d->ethtool_ops->get_ringparam(d, &ring, NULL, NULL);
	EQ(ring.rx_pending, head ? 16 : 64);	// 64 KB each, or one frame each
	for (int i = 0; i < 6; i++) {
		static const int LEN[] = { 60, 1514, 3072, 3073, 30000, 65000 };

		wait_len = LEN[i];
		if (!head && wait_len > 1514)
			break;
		wait_gso = wait_len > 1514 ? VIRTIO_NET_HDR_GSO_TCPV4 : 0;
		got_gso = got_heavy = 0;
		EQ(rx(d, 40), 40);
		EQ(got_gso, wait_gso ? 40 : 0);
		EQ(got_heavy, 0);
	}
	wait_len = 60, wait_gso = 0;
	sent = 0;
	xmit(d, 70, 1000);
	softirq();
	EQ(sent, 70);
}
static void t_vnet(void)
{
	struct net_device *d;
	unsigned long lost;

	vec0 = WIFI_VNET;
	d = home();
	EQ(asked, 1);
	EQ(d->tso_max, 65000);
	EQ(rx(d, 40), 0);	// not connected: big or small, none of it is heard, and it is read all the same
	wait_len = 40000;
	EQ(rx(d, 40), 0);
	wait_len = 60;
	join(d);
	both_ways(d, true);
	again(d, false);	// a vmnet that does not want it
	EQ(asked, 2);
	EQ(rx(d, 40), 0);
	join(d);
	both_ways(d, false);
	again(d, true);
	EQ(asked, 3);
	join(d);
	both_ways(d, true);
	lost = d->stats.rx_dropped;
	EQ(lost, 0);
	wait_len = 40000;	// these take the buffers out of the queue
	rx(d, 16);
	no_skb = 5;
	EQ(rx(d, 32), 27);
	EQ(d->stats.rx_dropped, 5);
	wait_len = 60;
	EQ(rx(d, 40), 40);
	no_skb = 3;		// no memory for a copy: the big buffer goes up instead
	EQ(rx(d, 1), 1);
	no_skb = 0;
	EQ(d->stats.rx_dropped, 5);
}
static void t_often_vnet(void) { vec0 = WIFI_VNET; t_often(); }
static void t_unsent_vnet(void) { vec0 = WIFI_VNET; t_unsent(); }
static void t_fail_open_vnet(void) { vec0 = WIFI_VNET; t_fail_open(); }
static void t_rescue_vnet(void)	// eth2 asks for itself, and may hear something else
{
	struct net_device *d, *e;

	vec0 = WIFI_VNET;
	d = home();
	join(d);
	EQ(rescue_param->set("1", NULL), 0);
	e = dev("eth2");
	EQ(asked, 1);
	agree = false;
	EQ(up(e), 0);
	EQ(asked, 2);
	both_ways(e, false);
	both_ways(d, true);
	again(d, false);
	down(e);
	agree = true;
	EQ(up(e), 0);
	join(d);
	both_ways(d, false);
	both_ways(e, true);
	down(d);
	both_ways(e, true);
}

static int nboot;
static void boot_one(const char *name, void (*f)(void))
{
	int st;

	nboot++;
	fflush(stdout);
	if (!fork()) {
		bad = 0;
		f();
		if (__lsan_do_recoverable_leak_check())
			bad++;
		fflush(stdout);
		_exit(bad ? 1 : 0);
	}
	wait(&st);
	if (st) {
		bad++;
		printf("FAIL %s (%s %d)\n", name, WIFSIGNALED(st) ? "signal" : "exit", WIFSIGNALED(st) ? WTERMSIG(st) : WEXITSTATUS(st));
	}
}
int main(void)
{
	checks = mmap(NULL, sizeof(*checks), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
#define T(f) boot_one(#f, f)
	T(t_eth); T(t_eth_wifi0); T(t_no_cfg80211); T(t_no_memory); T(t_no_netdev); T(t_attach); T(t_second); T(t_scan); T(t_open);
	T(t_connect); T(t_refused); T(t_interrupted); T(t_station); T(t_unsent); T(t_fail_open); T(t_often); T(t_rescue);
	T(t_rescue_taken); T(t_rescue_failed); T(t_remove);
	T(t_vnet); T(t_unsent_vnet); T(t_fail_open_vnet); T(t_often_vnet); T(t_rescue_vnet);
	for (arg = 0; arg < ARRAY_SIZE(ARGS); arg++)
		T(t_args);
	printf("%s: %d boots, %d checks\n", bad ? "FAIL" : "ok", nboot, *checks);
	return !!bad;
}
