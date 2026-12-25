// net/netfilter/xt_quota2.c of the kernel, unchanged, on made-up packets, rules and files. See check-quota2.sh.
#include "kshim.h"

atomic_int bad, checks, live, fail_alloc;
_Thread_local int atomic_depth;

// ---- skbuff and netlink: what a listener on group 1 would get
struct net { void *proc_net; } init_net;
static atomic_int sent;
static struct { struct nlmsghdr h; char data[1024]; } last;
static pthread_mutex_t last_m = PTHREAD_MUTEX_INITIALIZER;
static int nl_family = -1;
static struct sock nl_sock;

struct msg { size_t room, used; char b[]; };
static struct sk_buff *nlmsg_new(size_t payload, int gfp)
{
	struct msg *m = kmalloc(sizeof(*m) + NLMSG_SPACE(payload), gfp);

	if (m) { m->room = NLMSG_SPACE(payload); m->used = 0; }
	return (struct sk_buff *)m;
}
static struct nlmsghdr *nlmsg_put(struct sk_buff *skb, u32 pid, u32 seq, int type, int payload, int flags)
{
	struct msg *m = (struct msg *)skb;
	struct nlmsghdr *h = (void *)m->b;

	if (NLMSG_SPACE(payload) > m->room)
		return NULL;
	*h = (struct nlmsghdr){ .nlmsg_len = NLMSG_LENGTH(payload), .nlmsg_type = type, .nlmsg_flags = flags,
				.nlmsg_seq = seq, .nlmsg_pid = pid };
	m->used = NLMSG_SPACE(payload);
	return h;
}
#define nlmsg_data(h) NLMSG_DATA(h)
static void kfree_skb(struct sk_buff *skb) { kfree(skb); }
static struct sock *netlink_kernel_create(struct net *net, int unit, void *cfg)
{
	EQ(net == &init_net && !cfg, 1);
	if (alloc_fails())
		return NULL;
	nl_family = unit;
	return &nl_sock;
}
static void netlink_kernel_release(struct sock *sk) { EQ(sk == &nl_sock, 1); nl_family = -1; }
static int netlink_broadcast(struct sock *sk, struct sk_buff *skb, u32 portid, u32 group, int gfp)
{
	struct msg *m = (struct msg *)skb;

	BUG_ON(sk != &nl_sock || portid || group != 1 || gfp != GFP_ATOMIC || m->used > sizeof(last));
	pthread_mutex_lock(&last_m);
	memcpy(&last, m->b, m->used);
	pthread_mutex_unlock(&last_m);
	atomic_fetch_add(&sent, 1);
	kfree(skb);
	return 0;
}

// ---- proc: a name exists at most once, removing waits for users
struct file { void *data; };
struct inode;
struct proc_ops {
	ssize_t (*proc_read)(struct file *, char *, size_t, loff_t *);
	ssize_t (*proc_write)(struct file *, const char *, size_t, loff_t *);
	void *proc_lseek;
};
struct proc_dir_entry { char name[64]; unsigned int mode; const struct proc_ops *ops; void *data; int used; };
static struct proc_dir_entry files[16], dir;
static int dir_made;
static pthread_mutex_t proc_m = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t proc_c = PTHREAD_COND_INITIALIZER;
#define default_llseek NULL
#define file_inode(f) ((struct inode *)(f))
#define pde_data(i) (((struct file *)(i))->data)
static struct proc_dir_entry *find(const char *name)
{
	for (size_t i = 0; i < ARRAY_SIZE(files); i++)
		if (files[i].ops && !strcmp(files[i].name, name))
			return &files[i];
	return NULL;
}
static struct proc_dir_entry *proc_mkdir(const char *name, void *parent)
{
	EQ(strcmp(name, "xt_quota") || parent != init_net.proc_net, 0);
	if (alloc_fails())
		return NULL;
	dir_made = 1;
	return &dir;
}
static struct proc_dir_entry *proc_create_data(const char *name, unsigned int mode, struct proc_dir_entry *p,
					       const struct proc_ops *ops, void *data)
{
	struct proc_dir_entry *e = NULL;

	BUG_ON(atomic_depth);
	EQ(p == &dir, 1);
	if (alloc_fails())
		return NULL;
	pthread_mutex_lock(&proc_m);
	BUG_ON(find(name));	// the kernel would say "already registered" and fail
	for (size_t i = 0; i < ARRAY_SIZE(files) && !e; i++)
		if (!files[i].ops)
			e = &files[i];
	BUG_ON(!e);
	*e = (struct proc_dir_entry){ .mode = mode, .ops = ops, .data = data };
	strcpy(e->name, name);
	pthread_mutex_unlock(&proc_m);
	return e;
}
static void remove_proc_entry(const char *name, void *parent)
{
	struct proc_dir_entry *e;

	BUG_ON(atomic_depth);
	if (parent != &dir) {
		EQ(strcmp(name, "xt_quota"), 0);
		dir_made = 0;
		return;
	}
	pthread_mutex_lock(&proc_m);
	e = find(name);
	BUG_ON(!e);
	while (e->used)
		pthread_cond_wait(&proc_c, &proc_m);
	e->ops = NULL;
	pthread_mutex_unlock(&proc_m);
}
static unsigned long copy_from_user(void *to, const void *from, size_t n)
{
	BUG_ON(atomic_depth);
	if (!from)
		return n;
	memcpy(to, from, n);
	return 0;
}
static ssize_t simple_read_from_buffer(char *to, size_t n, loff_t *pos, const void *from, size_t have)
{
	BUG_ON(atomic_depth);
	if (*pos >= (loff_t)have)
		return 0;
	n = min(n, have - (size_t)*pos);
	memcpy(to, (const char *)from + *pos, n);
	*pos += n;
	return n;
}

static int registered;
static int xt_register_matches(struct xt_match *m, unsigned int n) { (void)m; if (alloc_fails()) return -ENOMEM; registered = n; return 0; }
static void xt_unregister_matches(struct xt_match *m, unsigned int n) { (void)m; EQ(n, registered); registered = 0; }

#include "xt_quota2.c"

// ---- user space's side of the files
static ssize_t rw(const char *name, char *buf, size_t n, bool wr)
{
	struct proc_dir_entry *e;
	const struct proc_ops *ops;
	struct file f;
	loff_t pos = 0;
	ssize_t r;

	pthread_mutex_lock(&proc_m);
	e = find(name);
	if (e) { e->used++; ops = e->ops; f.data = e->data; }
	pthread_mutex_unlock(&proc_m);
	if (!e)
		return -ENOENT;
	r = wr ? ops->proc_write(&f, buf, n, &pos) : ops->proc_read(&f, buf, n, &pos);
	pthread_mutex_lock(&proc_m);
	e->used--;
	pthread_cond_broadcast(&proc_c);
	pthread_mutex_unlock(&proc_m);
	return r;
}
static long long get(const char *name)
{
	char b[64] = "";
	ssize_t r = rw(name, b, sizeof(b) - 1, false);

	return r < 0 ? r : (long long)strtoull(b, NULL, 10);
}
static ssize_t put(const char *name, const char *text) { return rw(name, (char *)text, strlen(text), true); }

// ---- rules and packets
static struct net_device eth = { "eth0" }, wlan = { "wlan0" };
static int add(struct xt_quota_mtinfo2 *q, const char *name, u8 flags, u64 quota, int v6)
{
	struct xt_mtchk_param p = { q };

	memset(q, 0, sizeof(*q));
	strncpy(q->name, name, sizeof(q->name));
	q->flags = flags;
	q->quota = quota;
	return quota_mt2_reg[v6].checkentry(&p);
}
static void del(struct xt_quota_mtinfo2 *q, int v6)
{
	struct xt_mtdtor_param p = { q };

	quota_mt2_reg[v6].destroy(&p);
}
static bool pkt_io(struct xt_quota_mtinfo2 *q, unsigned int len, struct net_device *in, struct net_device *out)
{
	struct sk_buff skb = { .len = len };
	struct xt_action_param p = { .matchinfo = q, .in = in, .out = out, .hooknum = in ? 1 : 3 };

	return quota_mt2_reg[0].match(&skb, &p);
}
static bool pkt(struct xt_quota_mtinfo2 *q, unsigned int len) { return pkt_io(q, len, NULL, &eth); }

static void t_layout(void)
{
	// what libxt_quota2 in the iptables of the official images of Android 10 to 14 has; check-quota2.sh compares it with the binary
	EQ(sizeof(struct xt_quota_mtinfo2), 32);
	EQ(offsetof(struct xt_quota_mtinfo2, name), 0);
	EQ(sizeof(((struct xt_quota_mtinfo2 *)0)->name), 15);
	EQ(offsetof(struct xt_quota_mtinfo2, flags), 15);
	EQ(offsetof(struct xt_quota_mtinfo2, quota), 16);
	EQ(offsetof(struct xt_quota_mtinfo2, master), 24);
	EQ(XT_QUOTA_INVERT, 1); EQ(XT_QUOTA_GROW, 2); EQ(XT_QUOTA_PACKET, 4); EQ(XT_QUOTA_NO_CHANGE, 8);
	for (int i = 0; i < 2; i++) {
		EQ(strcmp(quota_mt2_reg[i].name, "quota2"), 0);
		EQ(quota_mt2_reg[i].revision, 3);
		EQ(quota_mt2_reg[i].matchsize, 32);
		EQ(quota_mt2_reg[i].usersize, 24);	// the kernel's pointer does not go to user space
		EQ(quota_mt2_reg[i].family, i ? NFPROTO_IPV6 : NFPROTO_IPV4);
		EQ(quota_mt2_reg[i].table == NULL && !quota_mt2_reg[i].hooks, 1);	// every table
	}
	// what libsysutils in the same images reads: at least 208 bytes with the header, devices at 28 and 44, name at 72
	EQ(offsetof(ulog_packet_msg_t, indev_name), 28);
	EQ(offsetof(ulog_packet_msg_t, outdev_name), 44);
	EQ(offsetof(ulog_packet_msg_t, prefix), 72);
	EQ(NLMSG_LENGTH(sizeof(ulog_packet_msg_t)), 208);
	EQ(nl_family, 5);
}

static void t_count(void)
{
	struct xt_quota_mtinfo2 a, b, c;
	ulog_packet_msg_t *m = (void *)last.data;

	// netd: -m quota2 ! --quota 1000 --name globalAlert
	atomic_store(&sent, 0);
	EQ(add(&a, "globalAlert", XT_QUOTA_INVERT, 1000, 0), 0);
	EQ(find("globalAlert")->mode, 0644);
	EQ(pkt(&a, 400), 0);
	EQ(get("globalAlert"), 600);
	EQ(pkt(&a, 599), 0);
	EQ(get("globalAlert"), 1);
	EQ(atomic_load(&sent), 0);
	EQ(pkt(&a, 100), 1);		// over: matches, tells netd, once
	EQ(get("globalAlert"), 0);
	EQ(atomic_load(&sent), 1);
	for (int i = 0; i < 100; i++)
		EQ(pkt(&a, 1), 1);
	EQ(atomic_load(&sent), 1);
	EQ(last.h.nlmsg_type, 112);
	EQ(last.h.nlmsg_len, 208);
	EQ(strcmp(m->prefix, "globalAlert") || *m->indev_name || strcmp(m->outdev_name, "eth0"), 0);
	EQ(m->hook, 3);

	// the IPv6 rule shares the counter and does not start it anew; so does a table that is replaced
	EQ(add(&b, "globalAlert", XT_QUOTA_INVERT, 1000, 1), 0);
	EQ(b.master == a.master, 1);
	EQ(get("globalAlert"), 0);

	// netd's next alert is a write to the file
	EQ(put("globalAlert", "300\n"), 4);
	EQ(get("globalAlert"), 300);
	EQ(pkt_io(&b, 299, &wlan, NULL), 0);
	EQ(pkt_io(&b, 1, &wlan, NULL), 1);	// the byte that reaches the limit is already over it
	EQ(atomic_load(&sent), 2);
	EQ(strcmp(m->indev_name, "wlan0") || *m->outdev_name, 0);
	EQ(put("globalAlert", "9223372036854775807\n"), 20);	// netd's "no limit"
	EQ(get("globalAlert"), INT64_MAX);
	EQ(put("globalAlert", "18446744073709551615\nxyz"), 21);	// cut at the size of its buffer
	EQ(rw("globalAlert", NULL, 5, true), -EFAULT);
	EQ(put("globalAlert", ""), 0);
	EQ(get("globalAlert"), 0);

	// the file stays as long as one rule is left
	del(&a, 0);
	EQ(get("globalAlert"), 0);
	del(&b, 1);
	EQ(get("globalAlert"), -ENOENT);
	EQ(atomic_load(&live), 0);

	// a new one with that name starts with its own value; other names are others
	EQ(add(&a, "globalAlert", XT_QUOTA_INVERT, 7, 0), 0);
	EQ(add(&b, "wlan0", XT_QUOTA_INVERT, 8, 0), 0);
	EQ(add(&c, "wlan0Alert", XT_QUOTA_INVERT, 9, 0), 0);
	EQ(get("globalAlert"), 7); EQ(get("wlan0"), 8); EQ(get("wlan0Alert"), 9);
	del(&b, 0); del(&a, 0); del(&c, 0);

	// the other modes
	EQ(add(&a, "g", XT_QUOTA_GROW, 5, 0), 0);
	EQ(pkt(&a, 100), 1); EQ(get("g"), 105);
	del(&a, 0);
	EQ(add(&a, "p", XT_QUOTA_PACKET, 2, 0), 0);
	EQ(pkt(&a, 100), 1); EQ(get("p"), 1); EQ(pkt(&a, 100), 0); EQ(get("p"), 0);
	del(&a, 0);
	EQ(add(&a, "n", XT_QUOTA_NO_CHANGE, 500, 0), 0);
	EQ(pkt(&a, 100), 1); EQ(get("n"), 500);
	del(&a, 0);

	// names: none (private counter), 15 bytes without an end, bad ones
	EQ(add(&a, "", 0, 100, 0), 0); EQ(add(&b, "", 0, 100, 0), 0);
	EQ(a.master != b.master, 1);
	EQ(pkt(&a, 60), 1); EQ(pkt(&b, 60), 1); EQ(pkt(&a, 60), 0);
	del(&a, 0); del(&b, 0);
	EQ(add(&a, "abcdefghijklmnopq", 0, 3, 0), 0); EQ(get("abcdefghijklmn"), 3); del(&a, 0);
	EQ(add(&a, "a/b", 0, 1, 0), -EINVAL); EQ(add(&a, "..", 0, 1, 0), -EINVAL); EQ(add(&a, "x", 16, 1, 0), -EINVAL);

	// too little memory: an error and nothing left behind
	for (int i = 1; i <= 2; i++) {
		atomic_store(&fail_alloc, i);
		EQ(add(&a, "x", 0, 1, 0), -ENOMEM);
		EQ(get("x"), -ENOENT);
	}
	EQ(add(&a, "x", 0, 1, 0), 0); atomic_store(&sent, 0); atomic_store(&fail_alloc, 1);
	EQ(pkt(&a, 5), 0); EQ(atomic_load(&sent), 0); EQ(get("x"), 0);	// no message, but the limit holds
	del(&a, 0);
	EQ(atomic_load(&live), 0);
}

// ---- many CPUs
enum { CPUS = 8, PKTS = 20000 };
static struct xt_quota_mtinfo2 shared[CPUS];
static atomic_int over, stop;
static void *cpu(void *arg)
{
	int n = 0;

	for (int i = 0; i < PKTS; i++)
		n += pkt(arg, 3);
	atomic_fetch_add(&over, n);
	return NULL;
}
static void *churn(void *arg)	// iptables and ip6tables putting in tables with the same name
{
	struct xt_quota_mtinfo2 q;
	int v6 = arg != NULL;

	for (int i = 0; i < 3000; i++) {
		EQ(add(&q, "churn", XT_QUOTA_INVERT, 50, v6), 0);
		pkt(&q, 20);
		del(&q, v6);
	}
	return NULL;
}
static void *poke(void *arg)
{
	(void)arg;
	while (!atomic_load(&stop)) {
		put("churn", "100");
		get("churn");
	}
	return NULL;
}
static void t_smp(void)
{
	pthread_t t[CPUS], p;

	atomic_store(&sent, 0);
	for (int i = 0; i < CPUS; i++)
		EQ(add(&shared[i], "smp", XT_QUOTA_INVERT, 3 * PKTS + 1, i & 1), 0);
	for (int i = 0; i < CPUS; i++)
		pthread_create(&t[i], NULL, cpu, &shared[i]);
	for (int i = 0; i < CPUS; i++)
		pthread_join(t[i], NULL);
	EQ(atomic_load(&over), CPUS * PKTS - PKTS);	// not one byte lost or counted twice
	EQ(atomic_load(&sent), 1);
	for (int i = 0; i < CPUS; i++)
		del(&shared[i], i & 1);

	pthread_create(&p, NULL, poke, NULL);
	for (int i = 0; i < 4; i++)
		pthread_create(&t[i], NULL, churn, i & 1 ? &over : NULL);
	for (int i = 0; i < 4; i++)
		pthread_join(t[i], NULL);
	atomic_store(&stop, 1);
	pthread_join(p, NULL);
	EQ(get("churn"), -ENOENT);
	EQ(atomic_load(&live), 0);
}

int main(void)
{
	// the start gives back what it took when a step fails
	for (int i = 1; i <= 3; i++) {
		atomic_store(&fail_alloc, i);
		EQ(test_init() < 0, 1);
		EQ(nl_family, -1); EQ(dir_made, 0); EQ(registered, 0);
	}
	EQ(test_init(), 0);
	t_layout();
	t_count();
	t_smp();
	test_exit();
	EQ(nl_family, -1); EQ(dir_made, 0); EQ(registered, 0);
	printf("xt_quota2: %d checks, %d failed\n", atomic_load(&checks), atomic_load(&bad));
	return atomic_load(&bad) != 0;
}
