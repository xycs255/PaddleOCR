// um_verity_sig (patch 0126): what init.c and signature.c give a boot with it, without it, and in a kernel without the
// option. One child process per boot. Host only, never boots anything.
#include <sys/wait.h>
#include <unistd.h>
#include "init.c"
#ifdef CONFIG_FS_VERITY_BUILTIN_SIGNATURES
#include "signature.c"
#define HAVE 1
#else
#define HAVE 0
static int fsverity_require_signatures;
static void param_um_verity_sig(bool on) { }
#endif

static int bad;
#define EQ(a, b) do { long x_ = (a), y_ = (b); \
	if (x_ != y_) { bad++; printf("FAIL line %d: %s = %ld, not %ld\n", __LINE__, #a, x_, y_); } } while (0)

const struct fsverity_hash_alg fsverity_hash_algs[2] = { { 0 }, { 32 } };
static struct key ring;
static int rings, dirs, entries, verified, answer;
struct key *keyring_alloc(const char *name, ...) { rings++; EQ(strcmp(name, ".fs-verity"), 0); return &ring; }
int verify_pkcs7_signature(const void *d, size_t n, const void *sig, size_t len, struct key *k, int use, void *a, void *b)
{
	verified++;
	EQ(memcmp(d, "FSVerity\1\0\40\0", 12), 0);
	EQ(n, 12 + 32);
	EQ(k == &ring, 1);
	return answer;
}
void __register_sysctl_init(const char *path, const struct ctl_table *t, const char *name, size_t n)
{
	dirs += !strcmp(path, "fs/verity");
	entries += n;
	for (size_t i = 0; i < n; i++)
		EQ(strcmp(t[i].procname, "require_signatures"), 0);
}

static void one_boot(int given)		/* -1: nothing on the command line */
{
	struct fsverity_info vi = { .tree_params = { &fsverity_hash_algs[1] } };
	int on = HAVE && given == 1;

	if (given >= 0)
		param_um_verity_sig(given);
	EQ(initcall(), 0);
	EQ(dirs, 1);			/* Android looks for the directory to know that there is fs-verity */
	EQ(entries, on);
	EQ(rings, on);
	/* no key loaded: a signed file is refused with the switch only */
	EQ(fsverity_verify_signature(&vi, NULL, 0), 0);
	EQ(fsverity_verify_signature(&vi, (const u8 *)"sig", 3), on ? -ENOKEY : 0);
	fsverity_require_signatures = 1;
	EQ(fsverity_verify_signature(&vi, NULL, 0), on ? -EPERM : 0);
	EQ(verified, 0);
	/* a key: the signature decides */
	ring.keys.nr_leaves_on_tree = 1;
	EQ(fsverity_verify_signature(&vi, (const u8 *)"sig", 3), 0);
	answer = -EKEYREJECTED;
	EQ(fsverity_verify_signature(&vi, (const u8 *)"sig", 3), on ? -EKEYREJECTED : 0);
	EQ(verified, on ? 2 : 0);
}

int main(void)
{
	int st, failed = 0;

	for (int given = -1; given <= 1; given++) {
		pid_t p = fork();

		if (!p) {
			one_boot(given);
			fflush(stdout);
			_exit(!!bad);
		}
		waitpid(p, &st, 0);
		failed += st != 0;
	}
	printf("%s: um_verity_sig not given, 0 and 1, kernel %s the option: %d failed\n", failed ? "FAIL" : "ok",
	       HAVE ? "with" : "without", failed);
	return !!failed;
}
