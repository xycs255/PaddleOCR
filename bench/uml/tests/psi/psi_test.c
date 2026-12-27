/* The permission check of psi_trigger_create(), as cut out by check-psi.sh: trig.inc is the function up to where a
 * trigger is allocated, param.inc the switch. Compared with a table written from the rules, not from the code. */
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

typedef uint32_t u32;
typedef struct { u32 val; } kuid_t;
struct user_namespace { int x; } init_user_ns, other_ns;
struct cred { unsigned long cap_effective; kuid_t uid, euid, fsuid; };
struct file { const struct cred *f_cred; };
struct psi_group;
struct kernfs_open_file;
struct psi_trigger;
enum psi_res { PSI_IO, PSI_MEM, PSI_CPU, PSI_IRQ };
enum psi_states { PSI_IO_SOME, PSI_IO_FULL, PSI_MEM_SOME, PSI_MEM_FULL, PSI_CPU_SOME, PSI_CPU_FULL, PSI_IRQ_FULL, PSI_NONIDLE };
#define CONFIG_IRQ_TIME_ACCOUNTING 1
#define WINDOW_MAX_US 10000000
#define CAP_SYS_RESOURCE 24
#define cap_raised(c, f) (((c) >> (f)) & 1)
#define static_branch_likely(x) (*(x))
#define ERR_PTR(e) ((struct psi_trigger *)(long)(e))
#define POLL ERR_PTR(1)		/* got it, with a real-time thread */
#define AVGS ERR_PTR(2)		/* got it, without */
static bool psi_disabled;
static const char *param;
#define core_param(name, var, type, perm) \
	static void __attribute__((constructor)) p_##var(void) { param = #name " " #type " " #perm; }
/* a namespace of its own maps everybody to 0: asking the wrong one must be seen */
static u32 from_kuid(struct user_namespace *ns, kuid_t u) { return ns == &init_user_ns ? u.val : 0; }
static struct cred me;
#define current_cred() (&me)
#define current_euid() (me.euid)
#include "param.inc"
#include "trig.inc"

static int bad, n;
static void want(const char *what, u32 euid, bool cap, const char *buf, enum psi_res res, long exp)
{
	/* the opener has the euid in question, everything else about him and the writer says the opposite */
	u32 no = euid < 10000 ? 10123 : 0;
	struct cred c = { cap ? 1ul << CAP_SYS_RESOURCE : ~(1ul << CAP_SYS_RESOURCE), { no }, { euid }, { no } };
	struct file f = { &c };
	char b[64];
	long r;

	me = (struct cred){ cap ? 0 : ~0ul, { no }, { no }, { no } };
	snprintf(b, sizeof(b), "%s", buf);
	r = (long)psi_trigger_create(NULL, b, res, &f, NULL);
	n++;
	if (r == exp)
		return;
	printf("FAIL um_psi_any=%d euid %u cap %d \"%s\": %ld, not %ld (%s)\n", um_psi_any, euid, cap, buf, r, exp, what);
	bad = 1;
}

int main(void)
{
	static const struct { u32 uid; bool sys; } U[] = {
		{ 0, 1 }, { 1000, 1 }, { 1036, 1 }, { 9999, 1 }, { 10000, 0 }, { 10123, 0 }, { 20123, 0 }, { 99001, 0 },
		{ 1001000, 0 }, { 1010123, 0 }, { 2147483647u, 0 }, { 4294967295u, 0 } };

	if (!param || strcmp(param, "um_psi_any bool 0444") || um_psi_any) {
		printf("FAIL the switch: %s, %d by default\n", param ? param : "none", um_psi_any);
		return 1;
	}
	for (int any = 0; any < 2; any++) {
		um_psi_any = any;
		for (unsigned int i = 0; i < sizeof(U) / sizeof(U[0]); i++) {
			for (int cap = 0; cap < 2; cap++) {
				bool priv = cap || (any && U[i].sys);
				long lucky = priv ? 1 : 2;

				want("1 s", U[i].uid, cap, "some 70000 1000000", PSI_MEM, priv ? 1 : -EINVAL);
				want("1 s, full", U[i].uid, cap, "full 70000 1000000", PSI_IO, priv ? 1 : -EINVAL);
				want("2 s is for everybody", U[i].uid, cap, "some 70000 2000000", PSI_MEM, lucky);
				/* what nobody gets */
				want("no window", U[i].uid, cap, "some 70000 0", PSI_MEM, -EINVAL);
				want("too long", U[i].uid, cap, "some 70000 12000000", PSI_MEM, -EINVAL);
				want("no threshold", U[i].uid, cap, "some 0 2000000", PSI_MEM, -EINVAL);
				want("threshold over the window", U[i].uid, cap, "some 2000001 2000000", PSI_MEM, -EINVAL);
				want("nonsense", U[i].uid, cap, "none 70000 1000000", PSI_MEM, -EINVAL);
			}
		}
		psi_disabled = true;
		want("psi=0", 1000, 1, "some 70000 1000000", PSI_MEM, -EOPNOTSUPP);
		psi_disabled = false;
	}
	if (!bad)
		printf("ok   %d cases\n", n);
	return bad;
}
