/*
 * The rx path of arch/um/drivers/vector_kern.c (rx.inc: prep_queue_for_rx() .. vector_mmsg_rx()) with fake skbs:
 * every frame arrives once and unchanged, no buffer is used twice or lost (ASan tells), a small frame leaves the big
 * buffer in the queue, memory that runs out only costs that frame.
 */
#define _GNU_SOURCE
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>

#define HDR 10
#define VNET_COPYBREAK 3072
#define CHECKSUM_UNNECESSARY 1
#define SKB_TRUESIZE(x) ((x) + 500)
#define LINEAR 1532
typedef struct { int v; } atomic_t;
#define atomic_read(a) ((a)->v)
#define atomic_set(a, x) ((a)->v = (x))
#define atomic_add(x, a) ((a)->v += (x))
struct napi_struct { int x; };
struct net_device { struct { long rx_bytes, rx_packets, rx_dropped; } stats; };
typedef struct { int size; } skb_frag_t;
struct skb_shared_info { int nr_frags; skb_frag_t frags[17]; };
struct sk_buff { struct net_device *dev; int len, truesize, ip_summed, protocol, big, verified; struct skb_shared_info s; char *data; };
#define skb_shinfo(x) (&(x)->s)
#define skb_frag_page(f) (f)
#define page_size(f) 32768
#define skb_end_offset(x) ((x)->big ? LINEAR : 3200)
struct vector_private;
struct vector_queue {
	struct mmsghdr *mmsg_vector;
	void **skbuff_vector;
	struct net_device *dev;
	atomic_t queue_depth;
	int max_depth, head, tail;
};
struct vector_private {
	struct net_device *dev;
	struct napi_struct napi;
	struct { int rx_fd; } fdv, *fds;
	struct vector_queue *rx_queue;
	int header_size, rx_header_size;
	bool copybreak, in_error;
	struct { long rx_encaps_errors, rx_csum_offload_good, rx_queue_max, rx_queue_running_average; } estats;
	int (*verify_header)(uint8_t *h, struct sk_buff *skb, struct vector_private *vp);
};
static struct vector_private V;
#define netdev_priv(d) (&V)

static int budget_mem = 1 << 30, bigs, live, fails, got, seen_small, seen_big;
static uint8_t hdrs[64][HDR];
static char sent[4096][8];		/* what each frame starts with */
static int sent_len[4096], bad_hdr[4096], n_sent, n_taken, next_got;
#define CHECK(x) do { if (!(x)) { printf("FAIL line %d: %s\n", __LINE__, #x); fails++; } } while (0)

static struct sk_buff *mk(int size, int big)
{
	struct sk_buff *s;

	if (budget_mem <= 0)
		return NULL;
	budget_mem--;
	s = calloc(1, sizeof(*s));
	s->data = malloc(size);
	s->len = size;
	s->big = big;
	s->truesize = 70000;
	s->dev = V.dev;
	live++;
	return s;
}
static void kill(struct sk_buff *s) { live--; free(s->data); free(s); }
#define dev_kfree_skb_irq(s) kill(s)
static struct sk_buff *prep_skb(struct vector_private *vp, struct msghdr *m)
{
	struct sk_buff *s = mk(65536, 1);

	m->msg_iov[1].iov_base = s ? s->data : NULL;
	m->msg_iov[1].iov_len = s ? 65536 : 0;
	m->msg_iovlen = 2;
	if (s) {
		bigs++;
		s->s.nr_frags = 2;
	}
	(void)vp;
	return s;
}
static struct sk_buff *napi_alloc_skb(struct napi_struct *n, int len) { struct sk_buff *s = mk(len, 0); (void)n; if (s) s->len = 0, s->truesize = 4000; return s; }
static void *skb_put(struct sk_buff *s, int n) { s->len += n; return s->data; }
static int skb_copy_bits(struct sk_buff *s, int off, void *to, int n) { memcpy(to, s->data + off, n); return 0; }
#define skb_reset_mac_header(s) ((void)(s))
static int pskb_trim(struct sk_buff *s, int n) { if (n < s->len) { s->len = n; s->s.nr_frags = n > LINEAR ? 1 + (n - LINEAR) / 32768 : 0; } return 0; }
static int eth_type_trans(struct sk_buff *s, struct net_device *d) { CHECK(s->dev == d || !s->big); s->dev = d; return 8; }
static int verify(uint8_t *h, struct sk_buff *s, struct vector_private *vp)
{
	(void)vp;
	s->verified = 1;
	return h[0] == 9 ? -1 : h[0] == 2;
}
static int uml_vector_recvmmsg(int fd, void *v, unsigned int n, unsigned int flags)
{
	struct mmsghdr *m = v;
	unsigned int i;

	(void)fd; (void)flags;
	for (i = 0; i < n && n_taken < n_sent; i++, n_taken++) {
		struct iovec *io = m[i].msg_hdr.msg_iov;
		int len = sent_len[n_taken], room = io[1].iov_len;

		((uint8_t *)io[0].iov_base)[0] = bad_hdr[n_taken];
		m[i].msg_len = HDR + (len < room ? len : room);
		if (room) {
			memset(io[1].iov_base, 'a' + n_taken % 26, len);
			memcpy(io[1].iov_base, sent[n_taken], len < 8 ? len : 8);
		}
	}
	return i;
}
static bool lossy, deaf;	/* deaf: a Wi-Fi that is not connected (patch 0187) */
#define um_wifi_deaf(d) deaf
static void napi_gro_receive(struct napi_struct *n, struct sk_buff *s)
{
	int i = next_got, j;

	(void)n;
	while (i < n_sent && (bad_hdr[i] == 9 || sent_len[i] == 0 || (lossy && memcmp(s->data, sent[i], s->len < 8 ? s->len : 8))))
		i++;
	CHECK(i < n_sent && s->len == sent_len[i] && s->verified && !memcmp(s->data, sent[i], s->len < 8 ? s->len : 8));
	for (j = 8; j < s->len; j++)
		if (s->data[j] != 'a' + i % 26) {
			CHECK(!"contents");
			break;
		}
	next_got = i + 1;
	got++;
	if (s->big) {
		seen_big++;
		CHECK(s->truesize == LINEAR + 500 + 32768 * s->s.nr_frags);
	} else {
		seen_small++;
		CHECK(s->len <= VNET_COPYBREAK && s->truesize == 4000);
	}
	kill(s);
}
#include "rx.inc"

static void add(int len, int hdr)
{
	snprintf(sent[n_sent], 8, "%07d", n_sent);
	sent_len[n_sent] = len;
	bad_hdr[n_sent++] = hdr;
}
static void reset(void) { n_sent = n_taken = next_got = got = seen_small = seen_big = 0; }

int main(void)
{
	static struct net_device dev;
	struct vector_queue *q = calloc(1, sizeof(*q));
	int i, n, want = 0;

	V.dev = q->dev = &dev;
	V.fds = (void *)&V.fdv;
	V.rx_queue = q;
	V.header_size = V.rx_header_size = HDR;
	V.copybreak = true;
	V.verify_header = verify;
	q->max_depth = 16;
	q->mmsg_vector = calloc(16, sizeof(struct mmsghdr));
	q->skbuff_vector = calloc(16, sizeof(void *));
	for (i = 0; i < 16; i++) {
		q->mmsg_vector[i].msg_hdr.msg_iov = calloc(2, sizeof(struct iovec));
		q->mmsg_vector[i].msg_hdr.msg_iov[0] = (struct iovec){ hdrs[i], HDR };
	}
	atomic_set(&q->queue_depth, 16);

	/* only small ones: the 16 buffers of the start are enough */
	for (i = 0; i < 1000; i++)
		add(60 + i % 3000, 0);
	while ((n = vector_mmsg_rx(&V, 1 + rand() % 64)) > 0)
		CHECK(n <= 16);
	CHECK(got == 1000 && bigs == 16 && live == 16 && seen_big == 0);

	/* all kinds, a few with a broken header or none behind it */
	reset();
	srand(3);
	for (i = 0; i < 4000; i++) {
		int h = rand() % 20 == 0 ? 9 : rand() % 3, len = rand() % 40 == 0 ? 0 : rand() % 2 ? 60 + rand() % 3100 : 3000 + rand() % 62000;

		add(len, h);
		want += h != 9 && len;
	}
	while (vector_mmsg_rx(&V, 1 + rand() % 64) > 0)
		;
	CHECK(got == want && seen_small > 100 && seen_big > 100 && live <= 16);
	CHECK(dev.stats.rx_packets == 1000 + want && dev.stats.rx_dropped == 0);

	/* not connected to the Wi-Fi: everything is read, so that the next SIGIO comes, and nobody hears it */
	reset();
	deaf = true;
	for (i = 0; i < 400; i++)
		add(i % 3 ? 100 : 40000, i % 2);
	while (vector_mmsg_rx(&V, 16) > 0)
		CHECK(live <= 16);
	CHECK(n_taken == 400 && got == 0 && dev.stats.rx_dropped == 0);
	deaf = false;
	reset();
	for (i = 0; i < 40; i++)
		add(i % 3 ? 100 : 40000, 0);
	while (vector_mmsg_rx(&V, 16) > 0)
		;
	CHECK(got == 40 && live <= 16);

	/* memory runs out now and then: what is lost is counted, what arrives is whole */
	reset();
	lossy = true;
	for (i = 0; i < 4000; i++)
		add(rand() % 2 ? 100 : 40000, 0);
	do {
		budget_mem = rand() % 12;
		n = vector_mmsg_rx(&V, 16);
	} while (n > 0);
	CHECK(got > 1000 && dev.stats.rx_dropped > 0 && got + dev.stats.rx_dropped == 4000);

	/* and it recovers */
	budget_mem = 1 << 30;
	reset();
	lossy = false;
	add(100, 0);	/* the buffers that could not be had are asked for again only once they were used */
	for (i = 0; i < 16 && next_got == 0; i++)
		vector_mmsg_rx(&V, 16);
	reset();
	for (i = 0; i < 64; i++)
		add(100, 0);
	lossy = true;
	while (vector_mmsg_rx(&V, 16) > 0)
		;
	reset();
	lossy = false;
	for (i = 0; i < 200; i++)
		add(i % 2 ? 100 : 40000, 0);
	while (vector_mmsg_rx(&V, 16) > 0)
		;
	CHECK(got == 200);

	for (i = 0; i < 16; i++) {
		if (q->skbuff_vector[i])
			kill(q->skbuff_vector[i]);
		free(q->mmsg_vector[i].msg_hdr.msg_iov);
	}
	CHECK(live == 0);
	free(q->mmsg_vector);
	free(q->skbuff_vector);
	free(q);
	if (!fails)
		printf("ok   the rx queue: small frames are copied, big ones passed on, nothing lost, doubled or leaked\n");
	return fails != 0;
}
