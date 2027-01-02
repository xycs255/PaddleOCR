// What the tx side of vector_kern.c tells the byte queue limits (patch 0231). The functions are cut out of the driver as they are
// (txq.inc), and so are the limits themselves, BUG_ON() and all (dql.inc, out of lib/dynamic_queue_limits.c and netdevice.h).
//   stalled   the other end does not read for two seconds, the watchdog comes, it reads again: no BUG, and nothing is left in flight
//   lost      a count that did go wrong: the watchdog still puts it right
//   stats     ethtool -S while NAPI runs: nobody waits for himself (a small lockdep: softirqs, and the order of the locks)
//   threads   one CPU drops for a full queue while another completes, a third one is the watchdog and ethtool: in flight ends at 0
#define _GNU_SOURCE
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>

typedef uint8_t u8;
typedef uint32_t u32;
typedef uint64_t u64;
#define HZ 250
#define BITS_PER_LONG 64
#define BIT_MASK(n) (1UL << ((n) % 64))
#define unlikely(x) (x)
#define likely(x) (x)
#define ____cacheline_aligned
#define ____cacheline_aligned_in_smp
#define EXPORT_SYMBOL(x)
#define trace_dql_stall_detected(...) do { } while (0)
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
#define max(a, b) ((a) > (b) ? (a) : (b))
#define max_t(t, a, b) max((t)(a), (t)(b))
#define clamp(v, l, h) ((v) < (l) ? (l) : (v) > (h) ? (h) : (v))
#define time_after(a, b) ((long)((b) - (a)) < 0)
#define time_before(a, b) time_after(b, a)
#define time_after_eq(a, b) ((long)((a) - (b)) >= 0)
#define time_before_eq(a, b) time_after_eq(b, a)
static unsigned long jiffies = 100000;

static int checks;
static __thread unsigned int dice = 1;
static bool yields;		// every READ_ONCE() is a place where another CPU gets its turn
static void turn(void) { if (yields && (dice = dice * 1103515245 + 12345) >> 29 == 0) sched_yield(); }
#define DIE(...) do { printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); putchar('\n'); fflush(stdout); _Exit(1); } while (0)
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); checks++; if (x_ != y_) DIE("%s = %lld, not %lld", #a, x_, y_); } while (0)
#define BUG_ON(c) do { if (c) DIE("kernel panic: BUG_ON(%s)", #c); } while (0)
#define WARN_ON_ONCE(c) ({ if (c) DIE("kernel warning: %s", #c); false; })
#define READ_ONCE(x) ({ __typeof__(x) v_ = *(volatile __typeof__(x) *)&(x); turn(); v_; })
#define WRITE_ONCE(x, v) (*(volatile __typeof__(x) *)&(x) = (v))
#define barrier() __asm__ volatile("" ::: "memory")
#define smp_mb() __atomic_thread_fence(__ATOMIC_SEQ_CST)
#define smp_mb__before_atomic smp_mb
#define smp_mb__after_atomic smp_mb
#define smp_wmb smp_mb
#define smp_rmb smp_mb
#define wmb smp_mb
#define set_bit(n, p) ((void)__atomic_fetch_or(p, 1UL << (n), __ATOMIC_SEQ_CST))
#define clear_bit(n, p) ((void)__atomic_fetch_and(p, ~(1UL << (n)), __ATOMIC_SEQ_CST))
#define test_and_clear_bit(n, p) (!!(__atomic_fetch_and(p, ~(1UL << (n)), __ATOMIC_SEQ_CST) & 1UL << (n)))
#define test_bit(n, p) ((p)[(n) / 64] >> ((n) % 64) & 1)
typedef struct { int v; } atomic_t;
#define atomic_read(a) __atomic_load_n(&(a)->v, __ATOMIC_SEQ_CST)
#define atomic_set(a, x) __atomic_store_n(&(a)->v, x, __ATOMIC_SEQ_CST)
#define atomic_add(x, a) ((void)__atomic_fetch_add(&(a)->v, x, __ATOMIC_SEQ_CST))
#define atomic_sub(x, a) ((void)__atomic_fetch_sub(&(a)->v, x, __ATOMIC_SEQ_CST))

// ---- locks that know who has them, from where they are taken, and in which order
typedef struct { pthread_mutex_t m; pthread_t owner; int held, nr; bool soft, bh_on; } spinlock_t;
static __thread int bh, insoft, nheld;
static __thread spinlock_t *mine[8];
static bool before[8][8];
static const char *const LOCK[] = { "?", "the tx lock", "tx head_lock", "tx tail_lock", "rx head_lock" };
#define HAVE(l) (__atomic_load_n(&(l)->held, __ATOMIC_ACQUIRE) && pthread_equal((l)->owner, pthread_self()))
static void got(spinlock_t *l) { l->owner = pthread_self(); __atomic_store_n(&l->held, 1, __ATOMIC_RELEASE); mine[nheld++] = l; }
static void spin_lock(spinlock_t *l)
{
	if (HAVE(l))
		DIE("%s: waits for itself", LOCK[l->nr]);
	if (insoft)
		l->soft = true;
	else if (!bh)
		l->bh_on = true;
	if (l->soft && l->bh_on)
		DIE("%s: taken with softirqs on, and a softirq waits for it", LOCK[l->nr]);
	for (int i = 0; i < nheld; i++) {
		before[mine[i]->nr][l->nr] = true;
		if (before[l->nr][mine[i]->nr])
			DIE("%s and %s: taken in both orders", LOCK[l->nr], LOCK[mine[i]->nr]);
	}
	pthread_mutex_lock(&l->m);
	got(l);
}
static bool spin_trylock(spinlock_t *l) { if (HAVE(l) || pthread_mutex_trylock(&l->m)) return false; got(l); return true; }
static void spin_unlock(spinlock_t *l)
{
	int i = 0;

	if (!HAVE(l))
		DIE("%s: not held", LOCK[l->nr]);
	while (mine[i] != l)
		i++;
	mine[i] = mine[--nheld];
	__atomic_store_n(&l->held, 0, __ATOMIC_RELEASE);
	pthread_mutex_unlock(&l->m);
}
#define spin_lock_bh(l) do { bh++; spin_lock(l); } while (0)
#define spin_unlock_bh(l) do { spin_unlock(l); bh--; } while (0)

// ---- the net core
struct list_head { void *a, *b; };
struct timer_list { int x; };
struct work_struct { bool pending; };
struct ethtool_stats { int x; };
struct napi_struct { bool sched; };
struct skb_shared_info { int nr_frags; struct { int x; } frags[1]; };
typedef struct { int x; } skb_frag_t;
struct sk_buff { u8 *data; unsigned int len, data_len; struct skb_shared_info sh; u8 body[8]; };
#define skb_shinfo(s) ((struct { int nr_frags; skb_frag_t *frags; } []){ { 0, NULL } })
#define skb_frag_address_safe(f) NULL
#define skb_frag_size(f) 0
#define skb_linearize(s) 0
enum { __QUEUE_STATE_DRV_XOFF, __QUEUE_STATE_STACK_XOFF };
#include "dql.inc"
struct netdev_queue { unsigned long state, trans_start; struct dql dql; };
struct vector_private;
struct net_device { struct netdev_queue q; struct { long tx_dropped, tx_bytes, tx_packets; } stats; spinlock_t txl; struct vector_private *vp; };
#define netdev_priv(d) ((d)->vp)
#define netdev_get_tx_queue(d, n) ((struct netdev_queue *)&(d)->q)
static int kicked;		// the qdisc was told to go on
#define netif_schedule_queue(q) ((void)__atomic_fetch_add(&kicked, 1, __ATOMIC_SEQ_CST))
#include "bql.inc"
static void netif_wake_queue(struct net_device *d) { if (test_and_clear_bit(__QUEUE_STATE_DRV_XOFF, &d->q.state)) netif_schedule_queue(&d->q); }
#define netif_start_queue(d) clear_bit(__QUEUE_STATE_DRV_XOFF, &(d)->q.state)
#define netif_trans_update(d) WRITE_ONCE((d)->q.trans_start, jiffies)
#define netif_tx_lock_bh(d) spin_lock_bh(&(d)->txl)
#define netif_tx_unlock_bh(d) spin_unlock_bh(&(d)->txl)
#define netdev_xmit_more() 0
#define net_ratelimit() 1
#define netdev_err(...) DIE("sendmmsg")
#define mod_timer(t, v) ((void)(v))
#define deactivate_fd(fd, irq) do { } while (0)
#define schedule_work(w) ((w)->pending = true)
#define dev_consume_skb_any(s) gone(s)
static void gone(struct sk_buff *s);
static void napi_schedule(struct napi_struct *n)
{
	if (!bh)
		DIE("napi_schedule() with softirqs on: it waits for the next interrupt");
	__atomic_store_n(&n->sched, true, __ATOMIC_SEQ_CST);
}
#define napi_complete_done(n, w) do { } while (0)
enum { NETDEV_TX_OK, NETDEV_TX_BUSY };
#define VECTOR_RX 1
#define VECTOR_TX 2
#define writev_tx(vp, s) DIE("no queue")
#define MAX_IOV_SIZE 18
struct arglist;
struct sock_fprog;
struct vector_fds { int rx_fd, tx_fd; void *remote_addr; int remote_addr_size; };
#include "vk.inc"
static struct net_device D;
static struct vector_private V;
// who completes has the head_lock: BQL itself does not lock
#define netdev_completed_queue(d, p, b) do { if (!HAVE(&V.tx_queue->head_lock)) DIE("completes without the head_lock"); netdev_completed_queue(d, p, b); } while (0)
static int vector_mmsg_rx(struct vector_private *vp, int budget) { return 0; }
static int vector_legacy_rx(struct vector_private *vp) { return 0; }

// ---- the other end: takes so many packets, and then none
static long room, sent, live;
static int uml_vector_sendmmsg(int fd, void *v, unsigned int n, unsigned int flags)
{
	struct mmsghdr *m = v;
	long r = __atomic_load_n(&room, __ATOMIC_SEQ_CST);
	int k = n < r ? n : r < 0 ? 0 : r;

	for (int i = 0; i < k; i++)
		if (m[i].msg_hdr.msg_iovlen != 1 || m[i].msg_hdr.msg_iov[0].iov_len < 60)
			DIE("a packet of %zu bytes", m[i].msg_hdr.msg_iov[0].iov_len);
	__atomic_fetch_sub(&room, k, __ATOMIC_SEQ_CST);
	sent += k;
	return k;
}
#include "txq.inc"
static void gone(struct sk_buff *s) { __atomic_fetch_sub(&live, 1, __ATOMIC_SEQ_CST); free(s); }

static struct mmsghdr vec[64];
static struct iovec iov[64];
static void *skbs[64];
static struct vector_queue txq, rxq;
static struct vector_fds fds;
static void boot(int depth)
{
	memset(&D, 0, sizeof(D));
	memset(&V, 0, sizeof(V));
	memset(before, 0, sizeof(before));
	memset(skbs, 0, sizeof(skbs));
	txq = (struct vector_queue){ .mmsg_vector = vec, .skbuff_vector = skbs, .dev = &D, .max_depth = depth,
		.head_lock = { PTHREAD_MUTEX_INITIALIZER, .nr = 2 }, .tail_lock = { PTHREAD_MUTEX_INITIALIZER, .nr = 3 } };
	rxq = (struct vector_queue){ .dev = &D, .head_lock = { PTHREAD_MUTEX_INITIALIZER, .nr = 4 } };
	for (int i = 0; i < 64; i++)
		vec[i].msg_hdr.msg_iov = &iov[i];
	D.txl = (spinlock_t){ PTHREAD_MUTEX_INITIALIZER, .nr = 1 };
	D.vp = &V;
	V.dev = &D;
	V.options = VECTOR_RX | VECTOR_TX;
	V.tx_queue = &txq;
	V.rx_queue = &rxq;
	V.fds = &fds;
	dql_init(&D.q.dql, HZ);
	sent = live = 0;
}
#define INFLIGHT() (D.q.dql.num_queued - D.q.dql.num_completed)
static void softirq(void)
{
	bh++, insoft++;
	__atomic_store_n(&V.napi.sched, false, __ATOMIC_SEQ_CST);
	vector_poll(&V.napi, 64);
	insoft--, bh--;
}
static void stack(int len)	// what dev_queue_xmit() does around the driver
{
	struct sk_buff *s = calloc(1, sizeof(*s));

	s->data = s->body;
	s->len = len;
	__atomic_fetch_add(&live, 1, __ATOMIC_SEQ_CST);
	netif_tx_lock_bh(&D);
	if (vector_net_start_xmit(s, &D) != NETDEV_TX_OK)
		DIE("busy");
	netif_tx_unlock_bh(&D);
}
static int fill(int most)	// what the qdisc does: until it is stopped
{
	int n = 0;

	while (n < most && !D.q.state)
		stack(60 + (n * 977 + jiffies) % 1400), n++;
	return n;
}
static void watchdog(void)
{
	bh++, insoft++;
	vector_net_tx_timeout(&D, 0);
	insoft--, bh--;
	EQ(V.reset_tx.pending, 1);
	V.reset_tx.pending = false;
	__atomic_store_n(&V.napi.sched, false, __ATOMIC_SEQ_CST);
	vector_reset_tx(&V.reset_tx);
	if (!yields)
		EQ(V.napi.sched, 1);	// it tries again by itself
	EQ(bh, 0);
}
static unsigned int queued(void)
{
	unsigned int n = 0;

	for (int i = 0; i < 64; i++)
		n += skbs[i] ? ((struct sk_buff *)skbs[i])->len : 0;
	return n;
}

static void t_stalled(void)
{
	boot(64);
	for (int round = 0; round < 300; round++) {
		int stops = 0;

		room = 1 << 20;
		for (int i = 0; i < 20; i++)
			fill(40), softirq();
		EQ(INFLIGHT(), 0);
		room = round % 9;		// the socket takes a few more
		for (int i = 0; i < 4; i++) {	// two seconds
			fill(100);
			stops += !!D.q.state;
			softirq();
			jiffies += HZ / 2;
			EQ(INFLIGHT(), queued());
			watchdog();
			EQ(INFLIGHT(), queued());
			softirq();
			room = i == 1 ? round % 5 : 0;
		}
		EQ(atomic_read(&txq.queue_depth) > 0, 1);
		if (round == 50)
			EQ(stops > 0, 1);
		room = 1 << 20;
		softirq();
		EQ(INFLIGHT(), 0);
		EQ(D.q.state, 0);
		EQ(live, 0);
	}
	EQ(V.estats.tx_timeout_count, 1200);
}
static void t_lost(void)	// a completion that nobody counted: it used to be what the watchdog was good for
{
	boot(64);
	room = 1 << 20;
	fill(40), softirq();
	D.q.dql.num_queued += 1000000;
	stack(1000), softirq();
	EQ(D.q.state != 0, 1);		// empty, and stopped
	EQ(live, 0);
	kicked = 0;
	watchdog();
	EQ(D.q.state, 0);
	EQ(INFLIGHT(), 0);
	EQ(kicked > 0, 1);		// stopped by the limits alone: what waits in the qdisc has to hear of it, too
	set_bit(__QUEUE_STATE_DRV_XOFF, &D.q.state);
	kicked = 0;
	watchdog();
	EQ(D.q.state, 0);
	EQ(kicked > 0, 1);		// and those that wait above hear of it
	V.options = 0;			// without a tx queue
	V.tx_queue = NULL;
	watchdog();
}
static void t_stats(void)
{
	u64 st[sizeof(struct vector_estats) / 8 + 1] = {};
	struct ethtool_stats es;

	boot(64);
	room = 1 << 20;
	stack(500), softirq();
	vector_reset_stats(&V);		// as the device is opened, NAPI is on
	room = 0;
	fill(100), softirq();
	watchdog();
	vector_get_ethtool_stats(&D, &es, st);
	EQ(st[offsetof(struct vector_estats, tx_timeout_count) / 8], 1);
	EQ(st[sizeof(struct vector_estats) / 8], 0);
	spin_lock_bh(&txq.head_lock);	// whoever has them: ethtool does not wait
	spin_lock_bh(&rxq.head_lock);
	vector_get_ethtool_stats(&D, &es, st);
	spin_unlock_bh(&rxq.head_lock);
	spin_unlock_bh(&txq.head_lock);
	room = 1 << 20;
	softirq();
	EQ(INFLIGHT(), 0);
}

static bool stop;
static void *napi_cpu(void *x)
{
	dice = 7;
	while (!__atomic_load_n(&stop, __ATOMIC_SEQ_CST)) {
		__atomic_store_n(&room, (dice = dice * 1103515245 + 12345) >> 30 ? 1 + (dice >> 29) : 0, __ATOMIC_SEQ_CST);
		softirq();
		turn();
	}
	return NULL;
}
static void *other_cpu(void *x)
{
	u64 st[32];
	struct ethtool_stats es;

	dice = 99;
	while (!__atomic_load_n(&stop, __ATOMIC_SEQ_CST)) {
		watchdog();
		vector_get_ethtool_stats(&D, &es, st);
		sched_yield();
	}
	return NULL;
}
static void t_threads(bool dog, int n)	// dog: with the watchdog, which would put a lost count right again
{
	pthread_t a, b;

	boot(4);
	yields = true;
	stop = false;
	pthread_create(&a, NULL, napi_cpu, NULL);
	if (dog)
		pthread_create(&b, NULL, other_cpu, NULL);
	for (int i = 0; i < n; i++)	// never mind that it is stopped: a full queue drops
		stack(60 + i % 1400);
	__atomic_store_n(&stop, true, __ATOMIC_SEQ_CST);
	pthread_join(a, NULL);
	if (dog)
		pthread_join(b, NULL);
	yields = false;
	room = 1 << 20;
	softirq();
	EQ(D.stats.tx_dropped > n / 100, 1);
	EQ(D.stats.tx_packets > n / 100, 1);
	EQ(D.stats.tx_dropped + D.stats.tx_packets, n);
	EQ(INFLIGHT(), 0);
	EQ(live, 0);
	EQ(D.q.state, 0);
}
int main(void)
{
	t_stalled();
	t_lost();
	t_stats();
	t_threads(false, 150000);
	t_threads(true, 150000);
	printf("ok   tx queue and byte queue limits: %d checks\n", checks);
	return 0;
}
