/*
 * mem_test.c - who has how much GPU memory: kgslpt_mem.c against a plain model of it, with threads
 * that allocate and free the same numbers, and with allocations that fail (see check-kgslpt-fence.sh).
 */
#include "kshim.h"
#include "kgslpt_fence.h"

extern int shim_warns;
static int fails, checks;
#define T(c, ...) do { \
	checks++; \
	if (!(c)) { fails++; printf("  FAIL %s:%d %s: ", __func__, __LINE__, #c); printf(__VA_ARGS__); printf("\n"); } \
} while (0)

/* hostfd_kern.c's */
static pthread_mutex_t gl = PTHREAD_MUTEX_INITIALIZER;
static u64 used, limit = 1ull << 40;
int gpu_mem_charge(u64 b)
{
	int err = 0;

	pthread_mutex_lock(&gl);
	if (b > limit - used)
		err = -ENOMEM;
	else
		used += b;
	pthread_mutex_unlock(&gl);
	return err;
}
void gpu_mem_uncharge(u64 b)
{
	pthread_mutex_lock(&gl);
	if (b > used)
		abort();
	used -= b;
	pthread_mutex_unlock(&gl);
}

/* the same: what a dma-buf from the heap was charged with */
struct gpu_charge { int refs; u64 bytes; };
static struct gpu_charge *charge_new(u64 b)
{
	struct gpu_charge *c = malloc(sizeof(*c));

	*c = (struct gpu_charge) { 1, b };
	if (gpu_mem_charge(b))
		abort();
	return c;
}
void gpu_charge_put(struct gpu_charge *c)
{
	if (!c || __atomic_sub_fetch(&c->refs, 1, __ATOMIC_SEQ_CST))
		return;
	gpu_mem_uncharge(c->bytes);
	free(c);
}

static struct pid pids[40];
static struct task tasks[40];
static void as(int i)
{
	tasks[i].tgid = 100 + i;
	tasks[i].pid = &pids[i];
	current = &tasks[i];
}

static void t_limits(void)
{
	struct kgslpt_proc *p[300], *q;
	struct kgslpt_mem_totals t;
	int i, n = 0;

	as(0);
	for (i = 0; i < KGSLPT_MAX_OPEN_PROC; i++) {
		p[i] = kgslpt_proc_get(7);
		T(!IS_ERR(p[i]) && p[i] == p[0], "the same record");
	}
	q = kgslpt_proc_get(7);
	T(PTR_ERR(q) == -EMFILE, "%ld", PTR_ERR(q));
	kgslpt_proc_put(p[--i]);
	p[i] = kgslpt_proc_get(7);
	T(p[i] == p[0], "again");
	/* a host pid that came back, or the same guest process elsewhere: another record */
	as(1);
	q = kgslpt_proc_get(7);
	T(!IS_ERR(q) && q != p[0], "another guest process");
	kgslpt_proc_put(q);
	n = KGSLPT_MAX_OPEN_PROC;
	while (n < KGSLPT_MAX_OPEN) {
		as(n / KGSLPT_MAX_OPEN_PROC);
		p[n] = kgslpt_proc_get(1000 + n / KGSLPT_MAX_OPEN_PROC);
		T(!IS_ERR(p[n]), "%d", n);
		n++;
	}
	as(39);
	q = kgslpt_proc_get(1);
	T(PTR_ERR(q) == -EMFILE, "all: %ld", PTR_ERR(q));
	kgslpt_mem_get_totals(&t);
	T(t.users == KGSLPT_MAX_OPEN && t.procs == KGSLPT_MAX_OPEN / KGSLPT_MAX_OPEN_PROC, "%u %u", t.users, t.procs);
	shim_fail_alloc = 1;
	q = kgslpt_proc_get(1);
	T(PTR_ERR(q) == -ENOMEM, "%ld", PTR_ERR(q));
	shim_fail_alloc = 0;
	while (n)
		kgslpt_proc_put(p[--n]);
	kgslpt_mem_get_totals(&t);
	T(!t.users && !t.procs, "%u %u", t.users, t.procs);
	for (i = 0; i < 40; i++)
		T(!pids[i].refs, "pid %d", i);
}

static void t_objects(void)
{
	struct kgslpt_mem_totals t;
	struct kgslpt_proc *p;
	int i;

	as(0);
	p = kgslpt_proc_get(7);
	/* an import takes a place and no bytes; it is found again although its size is 0 */
	T(!kgslpt_mem_reserve(p, 0) && p->nobj == 1 && !used, "import");
	kgslpt_mem_commit(p, 5, 0, NULL);
	T(p->nimport == 1, "import");
	kgslpt_mem_free(p, 6);
	T(p->nobj == 1, "somebody else's number");
	kgslpt_mem_free(p, 5);
	T(!p->nobj && !p->nimport, "import freed");
	/* what does not come about */
	T(!kgslpt_mem_reserve(p, 4096) && used == 4096, "reserve");
	kgslpt_mem_cancel(p, 4096);
	T(!used && !p->nobj && !p->bytes, "cancel");
	/* two of one number: the older one goes first */
	kgslpt_mem_reserve(p, 4096);
	kgslpt_mem_commit(p, 9, 4096, NULL);
	kgslpt_mem_reserve(p, 8192);
	kgslpt_mem_commit(p, 9, 8192, NULL);
	kgslpt_mem_reserve(p, 0);
	kgslpt_mem_commit(p, 9, 0, NULL);
	kgslpt_mem_free(p, 9);
	T(used == 8192, "%llu", used);
	kgslpt_mem_free(p, 9);
	T(!used && p->nobj == 1 && p->nimport == 1, "%llu", used);
	kgslpt_mem_free(p, 9);
	T(!p->nobj, "%u", p->nobj);
	/* no memory for the place, or on the phone */
	shim_fail_alloc = 1;
	T(kgslpt_mem_reserve(p, 4096) == -ENOMEM && !used && !p->nobj, "memory");
	shim_fail_alloc = 0;
	limit = 10000;
	T(!kgslpt_mem_reserve(p, 8192) && kgslpt_mem_reserve(p, 4096) == -ENOMEM && used == 8192, "limit");
	T(kgslpt_mem_reserve(p, ~0ull) == -ENOMEM, "a size of nonsense");
	T(p->nobj == 1 && p->bytes == 8192, "%u", p->nobj);
	limit = 1ull << 40;
	/* the last close with one that is still on its way and many that are there, the most there can be */
	for (i = 1; i < KGSLPT_MAX_OBJS_PROC; i++) {
		T(!kgslpt_mem_reserve(p, 4096), "%d", i);
		kgslpt_mem_commit(p, i * 7919u % 65536, 4096, NULL);
	}
	T(kgslpt_mem_reserve(p, 4096) == -ENOMEM && used == 8192 + 4096ull * (KGSLPT_MAX_OBJS_PROC - 1), "%llu", used);
	kgslpt_mem_get_totals(&t);
	T(t.objs == KGSLPT_MAX_OBJS_PROC && t.bytes == used, "%u %llu", t.objs, t.bytes);
	kgslpt_mem_drop_all(p);
	T(!used && !p->nobj && !p->bytes, "%llu", used);
	/* the record goes on: a new open file of the process */
	T(!kgslpt_mem_reserve(p, 4096), "after");
	kgslpt_mem_commit(p, 1, 4096, NULL);
	kgslpt_mem_free(p, 1);
	T(!used, "%llu", used);
	kgslpt_proc_put(p);
}

/* memory that is still there after the free, because it is mapped or because it is shared */
static void t_mapped(void)
{
	struct kgslpt_obj *a, *b, *c;
	struct gpu_charge *ch;
	struct kgslpt_proc *p;

	as(0);
	p = kgslpt_proc_get(7);
	T(!kgslpt_mem_pin(p, 3), "nothing there");
	kgslpt_mem_reserve(p, 8192);
	kgslpt_mem_commit(p, 3, 8192, NULL);
	/* unmapped first, as everybody does */
	a = kgslpt_mem_pin(p, 3);
	kgslpt_mem_unpin(p, a);
	T(a && used == 8192, "%llu", used);
	/* freed first, with two mappings */
	a = kgslpt_mem_pin(p, 3);
	b = kgslpt_mem_pin(p, 3);
	T(a == b, "the same object");
	kgslpt_mem_free(p, 3);
	T(used == 8192 && p->bytes == 8192 && !p->nobj, "%llu %u", used, p->nobj);
	T(!kgslpt_mem_pin(p, 3), "no new mapping of a freed one");
	kgslpt_mem_free(p, 3);
	/* the number is given again: a mapping is of the new one */
	kgslpt_mem_reserve(p, 4096);
	kgslpt_mem_commit(p, 3, 4096, NULL);
	c = kgslpt_mem_pin(p, 3);
	T(c != a && used == 12288, "%llu", used);
	kgslpt_mem_unpin(p, a);
	T(used == 12288, "%llu", used);
	kgslpt_mem_unpin(p, b);
	T(used == 4096 && p->bytes == 4096, "%llu", used);
	kgslpt_mem_unpin(p, c);
	kgslpt_mem_free(p, 3);
	T(!used && !p->bytes, "%llu", used);
	/* two of one number, the older not freed yet: the newer is mapped, the older freed */
	kgslpt_mem_reserve(p, 4096);
	kgslpt_mem_commit(p, 4, 4096, NULL);
	kgslpt_mem_reserve(p, 8192);
	kgslpt_mem_commit(p, 4, 8192, NULL);
	c = kgslpt_mem_pin(p, 4);
	kgslpt_mem_free(p, 4);
	T(used == 8192, "%llu", used);
	kgslpt_mem_free(p, 4);
	T(used == 8192, "%llu", used);
	kgslpt_mem_unpin(p, c);
	T(!used, "%llu", used);

	/* imported from the heap, twice, and the file closed: the bytes stay to the last */
	ch = charge_new(4096);
	ch->refs = 3;
	kgslpt_mem_reserve(p, 0);
	kgslpt_mem_commit(p, 1, 0, ch);
	kgslpt_mem_reserve(p, 0);
	kgslpt_mem_commit(p, 2, 0, ch);
	gpu_charge_put(ch);
	kgslpt_mem_free(p, 1);
	T(used == 4096 && !p->bytes, "%llu", used);
	a = kgslpt_mem_pin(p, 2);
	kgslpt_mem_free(p, 2);
	T(used == 4096, "%llu", used);
	kgslpt_mem_unpin(p, a);
	T(!used, "%llu", used);
	/* the last close with one */
	kgslpt_mem_reserve(p, 0);
	kgslpt_mem_commit(p, 1, 0, charge_new(4096));
	kgslpt_mem_drop_all(p);
	T(!used && !p->nobj && !p->nimport, "%llu", used);
	kgslpt_proc_put(p);
}

/* what the host frees when a context has got to a time stamp: counted until it is known to have */
static void t_later(void)
{
	struct list_head a, b;		/* of two open files */
	struct kgslpt_obj *m;
	struct kgslpt_proc *p;
	unsigned int n;
	u32 i;

	INIT_LIST_HEAD(&a);
	INIT_LIST_HEAD(&b);
	as(0);
	p = kgslpt_proc_get(7);
	for (i = 1; i <= 6; i++) {
		kgslpt_mem_reserve(p, 4096);
		kgslpt_mem_commit(p, i, 4096, NULL);
	}
	T(!kgslpt_mem_later_next(p, &a, 0, &n) && !n, "empty");
	kgslpt_mem_free_later(p, &a, 1, 20, 100);
	kgslpt_mem_free_later(p, &a, 2, 20, 102);
	kgslpt_mem_free_later(p, &a, 3, 10, 5);
	kgslpt_mem_free_later(p, &b, 4, 30, 1);
	kgslpt_mem_free_later(p, &a, 99, 20, 1);	/* a number there is not */
	T(used == 6 * 4096 && p->nobj == 6 && p->bytes == used, "%llu %u", used, p->nobj);
	T(!kgslpt_mem_pin(p, 1), "no new mapping of it");
	kgslpt_mem_free(p, 1);
	T(p->nobj == 6, "freed twice");
	/* each context once, and how much waits for it */
	T(kgslpt_mem_later_next(p, &a, 0, &n) == 10 && n == 0, "%u", n);
	T(kgslpt_mem_later_next(p, &a, 10, &n) == 20 && n == 1, "%u", n);
	T(kgslpt_mem_later_next(p, &a, 20, &n) == 0 && n == 2, "%u", n);
	kgslpt_mem_retired(p, &a, 20, 99, false);
	T(p->nobj == 6, "too early");
	kgslpt_mem_retired(p, &a, 20, 101, false);
	T(p->nobj == 5 && used == 5 * 4096, "%u", p->nobj);
	/* the host gives the number again at once: that one is another */
	kgslpt_mem_reserve(p, 8192);
	kgslpt_mem_commit(p, 2, 8192, NULL);
	kgslpt_mem_retired(p, &a, 20, 102, false);
	T(p->nobj == 5 && used == 4 * 4096 + 8192, "%llu", used);
	kgslpt_mem_free(p, 2);
	T(used == 4 * 4096, "%llu", used);
	/* its context is gone, whatever it had got to; the others' stay */
	kgslpt_mem_retired(p, &a, 10, 0, true);
	T(p->nobj == 3 && list_empty(&a) && !list_empty(&b), "%u", p->nobj);
	/* they go round */
	kgslpt_mem_free_later(p, &a, 5, 20, 0xfffffff0u);
	kgslpt_mem_retired(p, &a, 20, 0xffffffefu, false);
	T(!list_empty(&a), "before");
	kgslpt_mem_retired(p, &a, 20, 3, false);
	T(list_empty(&a) && p->nobj == 2, "%u", p->nobj);
	/* mapped: the memory stays until the unmap, in both orders */
	m = kgslpt_mem_pin(p, 6);
	kgslpt_mem_free_later(p, &a, 6, 20, 7);
	kgslpt_mem_retired(p, &a, 20, 7, false);
	T(used == 2 * 4096 && p->nobj == 1 && list_empty(&a), "%llu", used);
	kgslpt_mem_unpin(p, m);
	T(used == 4096, "%llu", used);
	kgslpt_mem_reserve(p, 4096);
	kgslpt_mem_commit(p, 7, 4096, NULL);
	m = kgslpt_mem_pin(p, 7);
	kgslpt_mem_free_later(p, &a, 7, 20, 8);
	kgslpt_mem_unpin(p, m);
	T(used == 2 * 4096, "%llu", used);
	/* an import shares what its file was charged with */
	kgslpt_mem_reserve(p, 0);
	kgslpt_mem_commit(p, 8, 0, charge_new(12288));
	kgslpt_mem_free_later(p, &a, 8, 20, 9);
	T(p->nimport == 1 && used == 5 * 4096, "%llu", used);
	/* the file is closed: all of its own, and only those */
	kgslpt_mem_retired(p, &a, 0, 0, true);
	T(list_empty(&a) && p->nobj == 1 && !p->nimport && used == 4096, "%u", p->nobj);
	kgslpt_mem_retired(p, &b, 0, 0, true);
	kgslpt_mem_drop_all(p);
	T(!used && !p->nobj && !p->bytes, "%llu", used);
	kgslpt_proc_put(p);
}

/* random operations against a list */
static void t_model(unsigned int seed)
{
	static struct { u32 id; u64 size; } m[4096];
	struct kgslpt_proc *p;
	u64 sum = 0, res[8];
	int n = 0, nr = 0, i, k;

	as(0);
	p = kgslpt_proc_get(7);
	for (i = 0; i < 200000; i++) {
		u32 id = rand_r(&seed) % 200;
		u64 size = rand_r(&seed) % 5 * 4096;

		switch (rand_r(&seed) % 4) {
		case 0:
			if (nr == 8 || n > 4000)
				break;
			if (kgslpt_mem_reserve(p, size))
				abort();
			res[nr++] = size;
			sum += size;
			break;
		case 1:
			if (!nr)
				break;
			k = rand_r(&seed) % nr;
			kgslpt_mem_commit(p, id, res[k], NULL);
			m[n].id = id;
			m[n++].size = res[k];
			res[k] = res[--nr];
			break;
		case 2:
			if (!nr || rand_r(&seed) % 4)
				break;
			k = rand_r(&seed) % nr;
			kgslpt_mem_cancel(p, res[k]);
			sum -= res[k];
			res[k] = res[--nr];
			break;
		case 3:
			kgslpt_mem_free(p, id);
			for (k = 0; k < n && m[k].id != id; k++)
				;
			if (k == n)
				break;
			sum -= m[k].size;
			memmove(&m[k], &m[k + 1], (--n - k) * sizeof(m[0]));
			break;
		}
		if (used != sum || p->bytes != sum || p->nobj != (unsigned int)(n + nr)) {
			T(0, "step %d: %llu %llu %u, not %llu %d", i, used, p->bytes, p->nobj, sum, n + nr);
			break;
		}
	}
	checks++;
	kgslpt_mem_drop_all(p);
	T(!used, "%llu", used);
	kgslpt_proc_put(p);
}

/* as kgslpt_open() and kgslpt_release() do it, with threads of two processes */
static void *th(void *arg)
{
	int me = (uintptr_t)arg, i, k;
	unsigned int seed = me;
	struct list_head later;

	INIT_LIST_HEAD(&later);
	current = &tasks[me % 2];
	for (i = 0; i < 300; i++) {
		struct kgslpt_proc *p = kgslpt_proc_get(50 + me % 2);

		if (IS_ERR(p))
			continue;
		mutex_lock(&p->open_lock);
		p->nopen++;
		mutex_unlock(&p->open_lock);
		for (k = 0; k < 40; k++) {
			u64 size = rand_r(&seed) % 3 * 4096;

			if (kgslpt_mem_reserve(p, size))
				continue;
			if (rand_r(&seed) % 8)
				kgslpt_mem_commit(p, rand_r(&seed) % 16, size, NULL);
			else
				kgslpt_mem_cancel(p, size);
			if (rand_r(&seed) % 2) {
				struct kgslpt_obj *o = kgslpt_mem_pin(p, rand_r(&seed) % 16);

				kgslpt_mem_free(p, rand_r(&seed) % 16);
				if (o)
					kgslpt_mem_unpin(p, o);
			}
			kgslpt_mem_free(p, rand_r(&seed) % 16);
			kgslpt_mem_free_later(p, &later, rand_r(&seed) % 16, 1 + rand_r(&seed) % 3, k);
			if (!(rand_r(&seed) % 4))
				kgslpt_mem_retired(p, &later, 1 + rand_r(&seed) % 3, k - 2, rand_r(&seed) % 2);
		}
		mutex_lock(&p->open_lock);
		kgslpt_mem_retired(p, &later, 0, 0, true);
		if (!--p->nopen)
			kgslpt_mem_drop_all(p);
		mutex_unlock(&p->open_lock);
		kgslpt_proc_put(p);
	}
	return NULL;
}

int main(void)
{
	struct kgslpt_mem_totals tot;
	pthread_t t[8];
	int i;

	t_limits();
	t_objects();
	t_mapped();
	t_later();
	for (i = 1; i <= 3; i++)
		t_model(i);
	pids[0].refs = pids[1].refs = 0;
	for (i = 0; i < 8; i++)
		pthread_create(&t[i], NULL, th, (void *)(uintptr_t)i);
	for (i = 0; i < 8; i++)
		pthread_join(t[i], NULL);
	kgslpt_mem_get_totals(&tot);
	T(!used && !tot.procs && !tot.users && !pids[0].refs && !pids[1].refs, "%llu %u", used, tot.procs);
	T(!shim_warns, "%d warnings", shim_warns);
	printf("mem_test: %d checks, %d failed\n", checks, fails);
	return fails ? 1 : 0;
}
