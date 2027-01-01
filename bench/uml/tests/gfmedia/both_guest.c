// See both_test.cpp: the guest's side of it, the kernel's functions as gfmedia_test.c has them, for a program in C++.
#define main gfmedia_main
#include "gfmedia_test.c"
#undef main
#include "both_guest.h"

int guest_start(void)	/* the other end of the socket */
{
	pthread_t a, b;
	int sv[2];

	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv)) abort();
	gf_fd = sv[0];
	fcntl(gf_fd, F_SETFL, O_NONBLOCK);
	INIT_LIST_HEAD(&the_pipe.rxq);
	if (pthread_create(&a, NULL, irqs, NULL) || pthread_create(&b, NULL, gfpiped, NULL)) abort();
	pthread_detach(a), pthread_detach(b);
	return sv[1];
}
struct dec *guest_open(long *err)
{
	struct dec *d = calloc(1, sizeof(*d));

	*err = media(d);
	return d;
}
void guest_close(struct dec *d) { dclose(d), free(d); }
unsigned char *guest_mem(struct dec *d, int slot) { return (unsigned char *)P(d, slot); }
long guest_ping(struct dec *d, int codec, int slot, int op, int *killed)
{
	struct task *was = current;

	current = (struct task *)killed;	/* it has nothing else */
	long err = ping(d, d->off, META(codec, slot, op));
	current = was;
	return err;
}
void guest_gralloc(void)
{
	struct dec g;

	dopen(&g);
	CHECK(ping(&g, 0, 5) == 0);
	u64 o = alloc(&g, 8192);
	CHECK(ping(&g, o, 1) == 0);
	dclose(&g);
}
void guest_none(unsigned codec, unsigned op, unsigned size, void *ret)
{
	struct gfmedia_call c = { .codec = codec, .op = op, .size = size };

	gfmedia_none(&c, ret);
}
struct guest_state guest_state(void)
{
	struct guest_state s = { .codecs = gf_media_codecs, .files = atomic_read(&gf_media_files), .late = atomic64_read(&gf_media_lates), .busy = busy(),
				 .fails = __atomic_load_n(&fails, __ATOMIC_SEQ_CST), .dead = gf_dead };

	spin_lock(&gf_media_lock);
	s.waiting = gf_media_reqs.next != &gf_media_reqs;
	spin_unlock(&gf_media_lock);
	return s;
}
const unsigned *guest_layout(void)	/* in the order of both_test.cpp */
{
#define AT(t, m) offsetof(struct gfmedia_##t, m)
	static const unsigned a[] = {
		GFPIPE_MEDIA, GFPIPE_BLOCK, GFMEDIA_VERSION, GFMEDIA_MAX, GFMEDIA_SLOTS, GF_MEDIA_FILES, GF_MEDIA_BUSY, sizeof(struct gfpipe_hdr), GFPIPE_MAX_PAYLOAD,
		GFMEDIA_HELLO, GFMEDIA_CALL, GFMEDIA_DATA, GFMEDIA_CANCEL, GFMEDIA_CLOSE, GFMEDIA_REPLY, GFMEDIA_VP8, GFMEDIA_VP9, GFMEDIA_H264, GFMEDIA_HEVC, GFMEDIA_CODECS,
		GFMEDIA_INIT, GFMEDIA_DESTROY, GFMEDIA_DECODE, GFMEDIA_GET, GFMEDIA_FLUSH, GFMEDIA_RESET, GFMEDIA_COLOURS, GFMEDIA_OPS,
		sizeof(struct gfmedia_hello), AT(hello, kind), AT(hello, version), AT(hello, codecs),
		sizeof(struct gfmedia_call), AT(call, kind), AT(call, file), AT(call, codec), AT(call, slot), AT(call, op), AT(call, size), AT(call, out), AT(call, room), AT(call, p),
		sizeof(struct gfmedia_data), AT(data, kind), AT(data, at), sizeof(struct gfmedia_close), AT(close, file), sizeof(struct gfmedia_reply), AT(reply, kind), AT(reply, ret), ~0u };
	return a;
}
