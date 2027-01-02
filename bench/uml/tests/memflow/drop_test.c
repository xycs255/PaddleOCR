// um_drop_file_cache() and what it tells the rest of mm/vmscan.c, and um_erofs_strategy(); see check-memflow.sh. The
// lists and the slab are numbers here.
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#define max(a, b) ({ __typeof__(a) a_ = (a); __typeof__(b) b_ = (b); a_ > b_ ? a_ : b_; })
#define SWAP_CLUSTER_MAX 32ul
#define GFP_KERNEL 0
#define MAX_NR_ZONES 3
#define DEF_PRIORITY 12
#define PGDAT_RECLAIM_LOCKED 0
typedef struct { unsigned long flags; int node_id; } pg_data_t;
struct reclaim_state { unsigned long reclaimed; };
struct scan_control { unsigned long nr_to_reclaim, nr_reclaimed, nr_scanned; int gfp_mask, reclaim_idx, priority; unsigned proactive:1, no_slab:1, may_unmap:1, may_writepage:1, may_swap:1; int *proactive_swappiness; struct reclaim_state reclaim_state; };
static struct task { struct reclaim_state *reclaim_state; } task;
#define current (&task)
static pg_data_t node;
static int first_online_node;
static unsigned long jiffies;
#define NODE_DATA(n) (&node)
#define root_reclaim(sc) true
#define test_and_set_bit_lock(b, p) ({ bool was_ = *(p) & 1ul << (b); *(p) |= 1ul << (b); was_; })
#define clear_bit_unlock(b, p) (*(p) &= ~(1ul << (b)))
#define lru_add_drain_all() do { } while (0)
#define msecs_to_jiffies(ms) (ms)
#define fs_reclaim_acquire(g) do { } while (0)
#define fs_reclaim_release(g) do { } while (0)
#define memalloc_noreclaim_save() 0
#define memalloc_noreclaim_restore(f) do { } while (0)
#define set_task_reclaim_state(t, r) ((t)->reclaim_state = (r))
#define time_before(a, b) ((long)((a) - (b)) < 0)
#define fatal_signal_pending(t) false
#define SWAPPINESS_ANON_ONLY 201
static bool lru_gen;
#define lru_gen_enabled() lru_gen
#define pr_warn_once(...) (warned++)
#define EROFS_ZIP_CACHE_DISABLED 0
#define EROFS_ZIP_CACHE_READAROUND 1
static int warned, um_file_order, um_file_order_rw;
static bool um_erofs_cache = true;

static unsigned long clean, slab, anon;	/* pages that could go */
static int took;	/* ms of a round */
static int rounds, lowest, slabs;
static void lists(struct scan_control *sc)
{
	unsigned long n = clean >> sc->priority;

	rounds++;
	lowest = sc->priority;
	jiffies += took;
	if (sc->proactive_swappiness) {		/* um_squeeze_anon(): anonymous memory, and nothing but */
		if (*sc->proactive_swappiness != SWAPPINESS_ANON_ONLY || !sc->may_unmap || !sc->may_writepage || !sc->may_swap || !sc->proactive || !sc->no_slab)
			lowest = -1;
		n = anon >> sc->priority;
		sc->nr_scanned += n;
		n = n < sc->nr_to_reclaim - sc->nr_reclaimed ? n : sc->nr_to_reclaim - sc->nr_reclaimed;
		anon -= n;
		sc->nr_reclaimed += n;
		return;
	}
	if (sc->may_unmap || sc->may_writepage || !sc->proactive)
		lowest = -1;
	n = n < sc->nr_to_reclaim - sc->nr_reclaimed ? n : sc->nr_to_reclaim - sc->nr_reclaimed;
	clean -= n;
	sc->nr_reclaimed += n;
	/* a node of the page cache's tree that is empty now is slab, too */
	current->reclaim_state->reclaimed += n / 64;
}
static void shrink_slab(int gfp, int nid, void *memcg, int priority)
{
	unsigned long n = slab >> priority;

	slabs++;
	slab -= n;
	current->reclaim_state->reclaimed += n;
}
#include "drop.inc"
static int bad;
#define EQ(a, b) do { long long x_ = (long long)(a), y_ = (long long)(b); \
	if (x_ != y_) { bad++; printf("FAIL %s:%d: %s = %lld, not %lld\n", __FILE__, __LINE__, #a, x_, y_); } } while (0)
#define SET(c, s) (clean = (c), slab = (s), rounds = slabs = 0)

int main(void)
{
	/* a small step: exactly the pages of the cache, and no dentries */
	SET(1 << 20, 1 << 18);
	EQ(um_drop_file_cache(5000, 1000, true), 5000);
	EQ(clean, (1 << 20) - 5000); EQ(slab, 1 << 18); EQ(slabs, 0);
	/* all that is left is mapped: 0, however much slab there is, and it does not dig */
	SET(0, 1 << 18);
	EQ(um_drop_file_cache(5000, 1000, true), 0);
	EQ(slab, 1 << 18); EQ(lowest, 5); EQ(rounds, 8);
	/* the old way, /proc/um_give_back cache=: slab goes with it and counts, down to 2 */
	SET(0, 1 << 18);
	EQ(um_drop_file_cache(1 << 20, 1000, false), (1 << 18) - slab);
	EQ(slab < 1 << 18, 1); EQ(lowest, 2); EQ(rounds, 11); EQ(slabs, 11);
	EQ(node.flags, 0); EQ(um_drop_file_cache(0, 1000, true), 0);
	node.flags = 1;			/* somebody else is at it */
	EQ(um_drop_file_cache(10, 1000, true), 0);

	/* squeezing takes anonymous memory only, in small steps, and stops in time; it says at how many it looked */
	unsigned long seen;
	node.flags = 0;
	SET(1 << 20, 1 << 18); anon = 1 << 19;
	EQ(um_squeeze_anon(256, 8, &seen), 256);
	EQ(clean, 1 << 20); EQ(slab, 1 << 18); EQ(anon, (1 << 19) - 256); EQ(slabs, 0); EQ(rounds, 1); EQ(node.flags, 0); EQ(seen, 512);
	SET(1 << 20, 1 << 18); anon = 0;
	EQ(um_squeeze_anon(256, 8, &seen), 0); EQ(clean, 1 << 20); EQ(lowest, 3);
	SET(1 << 20, 1 << 18); anon = 1 << 12; took = 5;
	EQ(um_squeeze_anon(1 << 12, 8, &seen) < 1 << 12, 1); EQ(rounds, 2); took = 0;
	lru_gen = true; anon = 1 << 19; EQ(um_squeeze_anon(256, 8, &seen), 0); lru_gen = false;
	node.flags = 1; EQ(um_squeeze_anon(256, 8, &seen), 0); node.flags = 0; EQ(seen, 0); EQ(um_squeeze_anon(0, 8, &seen), 0);

	/* EROFS keeps the compressed data by default, not with um_erofs_cache=0, but then with large folios after all */
	EQ(um_erofs_strategy(), EROFS_ZIP_CACHE_READAROUND);
	um_file_order = 4;
	EQ(um_erofs_strategy(), EROFS_ZIP_CACHE_READAROUND); EQ(warned, 0);
	um_erofs_cache = false;
	EQ(um_erofs_strategy(), EROFS_ZIP_CACHE_READAROUND); EQ(warned, 1);
	um_file_order = 0;
	um_file_order_rw = 4;		/* not about a file system that is read-only */
	EQ(um_erofs_strategy(), EROFS_ZIP_CACHE_DISABLED); EQ(warned, 1);
	printf("drop: %s\n", bad ? "FAIL" : "ok");
	return !!bad;
}
