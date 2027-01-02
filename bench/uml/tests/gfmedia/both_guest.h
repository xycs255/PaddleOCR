/* between both_guest.c and both_test.cpp */
#ifdef __cplusplus
extern "C" {
#endif
struct dec;
struct guest_state { unsigned codecs, files, busy, late, fails; int dead, waiting; };
int guest_start(void);
struct dec *guest_open(long *err);	/* as a program of the guest that decodes: open, allocate, first ping */
void guest_close(struct dec *d);
unsigned char *guest_mem(struct dec *d, int slot);
long guest_ping(struct dec *d, int codec, int slot, int op, int *killed);
void guest_gralloc(void);
void guest_none(unsigned codec, unsigned op, unsigned size, void *ret);
struct guest_state guest_state(void);
const unsigned *guest_layout(void);
#ifdef __cplusplus
}
#endif
