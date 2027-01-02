// SPDX-License-Identifier: GPL-2.0
/*
 * refpeek_test.c - um_ref_peek: the code of mm/rmap.c and mm/vmscan.c as it is (cut.inc), on folios that are a few
 * arrays. Each folio of 1 or 4 pages, in 1 to 3 mappings, with every set of young bits, of anonymous memory, of a file,
 * of a program; known to have been used before or not; a mapping that is mlocked, a process that exits, an rmap lock
 * that is taken, a flag that somebody clears during the walk, a batch that ends in the middle:
 *  - the answer, and what is left of PG_referenced, is that of um_ref_peek=0;
 *  - without PG_referenced, and on its way off the active list, the young bits are gone;
 *  - with it they are all as they were;
 *  - used no more, it is reclaimed: as soon as with 0, a program's page at most one round of the active list later.
 */
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef unsigned long vm_flags_t;
typedef struct { unsigned long pte; } pte_t;
typedef struct { unsigned long pmd; } pmd_t;
#define __bitwise
#define __force
#define BIT(n) (1UL << (n))
#define likely(x) (x)
#define unlikely(x) (x)
#define min(a, b) ((a) < (b) ? (a) : (b))
#define min_t(t, a, b) min((t) (a), (t) (b))
#define READ_ONCE(x) (x)
#define IS_ENABLED(x) 1
#define CONFIG_UML 1
#define WARN_ON_ONCE(x) ({ if (x) die("WARN " #x); 0; })
#define VM_WARN_ON(x) do { } while (0)
#define VM_WARN_ON_FOLIO(x, f) do { if (x) die("WARN " #x); } while (0)
#define VM_WARN_ON_ONCE_FOLIO(x, f) do { } while (0)
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define VM_LOCKED 1
#define VM_EXEC 2
#define PVMW_PGTABLE_CROSSED 1
#define MAPS 3
#define PAGES 4

static void die(const char *s) { printf("FAIL: %s\n", s); exit(1); }

/* a PTE: the page's number above, P(resent), Y(oung), D(irty), W(rite) */
enum { P = 1, Y = 2, D = 4, W = 8 };
static pte_t ptep_get(pte_t *p) { return *p; }
static bool pte_present(pte_t p) { return p.pte & P; }
static bool pte_young(pte_t p) { return p.pte & Y; }
static bool pte_dirty(pte_t p) { return p.pte & D; }
static bool pte_write(pte_t p) { return p.pte & W; }
static bool pte_same(pte_t a, pte_t b) { return a.pte == b.pte; }
static pte_t pte_mkold(pte_t p) { p.pte &= ~Y; return p; }
static pte_t pte_mkyoung(pte_t p) { p.pte |= Y; return p; }
static pte_t pte_mkclean(pte_t p) { p.pte &= ~D; return p; }
static pte_t pte_mkdirty(pte_t p) { p.pte |= D; return p; }
static pte_t pte_wrprotect(pte_t p) { p.pte &= ~W; return p; }
static pte_t pte_clear_soft_dirty(pte_t p) { return p; }
#define pte_mkwrite(p, v) ((pte_t) { (p).pte | W })
static unsigned long pte_pfn(pte_t p) { return p.pte >> PAGE_SHIFT; }
static pte_t pte_advance_pfn(pte_t p, int n) { p.pte += n * PAGE_SIZE; return p; }
#define pte_batch_hint(p, v) 1
#define pmd_young(p) (die("a pmd"), false)
#define pmdp_get(p) (*(p))

typedef struct { int counter; } atomic_t;
typedef struct { long counter; } atomic_long_t;
#define atomic_read(a) ((a)->counter)
#define atomic_long_inc(a) ((a)->counter++)
struct mem_cgroup;
struct mm_struct { atomic_t mm_users; };
struct vm_area_struct { vm_flags_t vm_flags; struct mm_struct *vm_mm; unsigned long vm_end; pte_t *pt; int nr; };
struct folio { int nr, maps; bool anon, referenced, active, mlocked; struct vm_area_struct vma[MAPS]; };
struct scan_control { struct mem_cgroup *target_mem_cgroup; };
struct rmap_walk_control { void *arg; bool try_lock, contended; bool (*rmap_one)(struct folio *, struct vm_area_struct *, unsigned long, void *); void *anon_lock, *invalid_vma; };
struct page_vma_mapped_walk { struct folio *folio; struct vm_area_struct *vma; unsigned long address, start; pte_t *pte; pmd_t *pmd; unsigned flags, nr_pages; bool begun, over; };
#define DEFINE_FOLIO_VMA_WALK(n, f, v, a, fl) struct page_vma_mapped_walk n = { .folio = f, .vma = v, .address = a, .start = a, .flags = fl, .nr_pages = (f)->nr }

static bool contended, cleared;		/* the rmap lock is taken; PG_referenced goes during the walk */
static long asked;			/* mappings that were made old */
static int um_ref_peek;
static atomic_long_t um_ref_kept;

#define PFN 64
static unsigned long folio_pfn(struct folio *f) { return PFN; }
static long folio_nr_pages(struct folio *f) { return f->nr; }
static bool folio_test_large(struct folio *f) { return f->nr > 1; }
#define pfn_to_page(n) (n)
#define page_folio(p) ((p) >= PFN && (p) < PFN + folio->nr ? folio : NULL)
static bool folio_test_anon(struct folio *f) { return f->anon; }
static bool folio_test_swapbacked(struct folio *f) { return f->anon; }
static bool folio_is_file_lru(struct folio *f) { return !f->anon; }
static bool folio_maybe_mapped_shared(struct folio *f) { return f->maps > 1; }
static bool folio_test_referenced(struct folio *f) { return f->referenced; }
static void folio_set_referenced(struct folio *f) { f->referenced = true; }
static bool folio_test_clear_referenced(struct folio *f) { bool r = f->referenced; f->referenced = false; return r; }
static void folio_clear_active(struct folio *f) { f->active = false; }
static int folio_mapcount(struct folio *f)
{
	int m = 0;

	for (int i = 0; i < f->maps; i++)
		for (int k = 0; k < f->nr; k++)
			m += f->vma[i].pt[k].pte & P;
	return m;
}
#define folio_raw_mapping(f) true
#define folio_trylock(f) true
#define folio_unlock(f) do { } while (0)
#define folio_clear_idle(f) do { } while (0)
#define folio_test_young(f) false
#define folio_test_clear_young(f) false
#define check_stable_address_space(mm) 0
#define mlock_vma_folio(f, v) ((f)->mlocked = true)
#define lru_gen_enabled() false
#define lru_gen_switching() false
#define lru_gen_look_around(p, n) false
#define lru_gen_set_refs(f) false
#define pmd_addr_end(a, e) (e)
#define folio_lock_anon_vma_read NULL
#define invalid_folio_referenced_vma NULL
#define pmdp_clear_flush_young_notify(v, a, p) (die("a pmd"), 0)
#define list_add(a, b) do { } while (0)

static bool page_vma_mapped_walk(struct page_vma_mapped_walk *w)
{
	int i;

	if (w->over)
		die("walks on after the end");
	for (i = w->begun ? w->pte - w->vma->pt + 1 : 0; i < w->folio->nr; i++)
		if (pte_present(w->vma->pt[i])) {
			w->begun = true;
			w->pte = &w->vma->pt[i];
			w->address = w->start + i * PAGE_SIZE;
			return true;
		}
	w->over = true;
	return false;
}
static void page_vma_mapped_walk_done(struct page_vma_mapped_walk *w) { w->over = true; }
static int clear_flush_young_ptes_notify(struct vm_area_struct *v, unsigned long a, pte_t *p, unsigned n)
{
	int y = 0;

	for (; n--; p++) {
		y |= pte_young(*p);
		asked += pte_young(*p);
		*p = pte_mkold(*p);
	}
	return y;
}
static void rmap_walk(struct folio *f, struct rmap_walk_control *c)
{
	if (contended) {
		c->contended = true;
		return;
	}
	for (int i = 0; i < f->maps; i++)
		if (!c->rmap_one(f, &f->vma[i], 0x100000, c->arg))
			break;
	if (cleared)
		f->referenced = false;
}

#include "cut.inc"

struct world { struct folio f; struct mm_struct mm[MAPS]; pte_t pt[MAPS][PAGES]; };
static struct scan_control sc;

static bool any_young(struct folio *f)
{
	for (int i = 0; i < f->maps; i++)
		for (int k = 0; k < f->nr; k++)
			if (pte_present(f->vma[i].pt[k]) && pte_young(f->vma[i].pt[k]) && !(f->vma[i].vm_flags & VM_LOCKED))
				return true;
	return false;
}

/* kind 0: anonymous, 1: a file, 2: a program. odd 0: nothing, 1: the last mapping is mlocked, 2: the process exits, 3: a hole */
static void make(struct world *w, int nr, int maps, unsigned young, int kind, bool ref, int odd)
{
	memset(w, 0, sizeof(*w));
	w->f = (struct folio) { .nr = nr, .maps = maps, .anon = !kind, .referenced = ref };
	for (int i = 0; i < maps; i++) {
		w->mm[i].mm_users.counter = odd != 2;
		w->f.vma[i] = (struct vm_area_struct) { .vm_flags = kind == 2 ? VM_EXEC : 0, .vm_mm = &w->mm[i],
							 .vm_end = 0x100000 + nr * PAGE_SIZE, .pt = w->pt[i], .nr = nr };
		for (int k = 0; k < nr; k++)
			w->pt[i][k].pte = (PFN + k) * PAGE_SIZE | P | (k & 1 ? D | W : 0) | (young >> (i * nr + k) & 1 ? Y : 0);
	}
	if (odd == 1)
		w->f.vma[maps - 1].vm_flags |= VM_LOCKED;
	if (odd == 3)
		w->pt[0][1].pte = 0;
}

/* used no more: how often both lists look at it until it is reclaimed */
static int rounds(struct folio *f)
{
	for (int n = 1; n < 10; n++) {
		if (f->active) {
			bool gone = demote(f, &sc);

			if (any_young(f))
				die("young after the active list");
			if (!gone)
				continue;
		}
		switch (folio_check_references(f, &sc)) {
		case FOLIOREF_ACTIVATE: f->active = true; break;
		case FOLIOREF_KEEP: break;
		default: return n;
		}
	}
	return 99;
}

int main(void)
{
	long cases = 0, kept = 0, later = 0, saved = 0;

	for (int nr = 1; nr <= PAGES; nr += PAGES - 1)
	for (int maps = 1; maps <= MAPS; maps++)
	for (unsigned young = 0; young < 1u << nr * maps; young++)
	for (int kind = 0; kind < 3; kind++)
	for (int ref = 0; ref < 2; ref++)
	for (int odd = 0; odd < (nr > 1 ? 4 : 3); odd++)
	for (int lock = 0; lock < 3; lock++) {
		struct world a, b, was;
		char s[200];
		int x, y, n, m;
		bool peeks;

		contended = lock == 1;
		cleared = lock == 2;
		make(&a, nr, maps, young, kind, ref, odd);
		make(&b, nr, maps, young, kind, ref, odd);
		was = b;
		snprintf(s, sizeof(s), "pages %d maps %d young %#x kind %d ref %d odd %d lock %d", nr, maps, young, kind, ref, odd, lock);
#define BAD(...) do { printf("FAIL: %s: ", s); printf(__VA_ARGS__); puts(""); return 1; } while (0)
		um_ref_peek = 0;
		asked = 0;
		x = folio_check_references(&a.f, &sc);
		n = asked;
		um_ref_peek = 1;
		asked = 0;
		um_ref_kept.counter = 0;
		y = folio_check_references(&b.f, &sc);
		peeks = ref;
		/* somebody cleared the flag meanwhile: the old code may then keep what it saw used before */
		if (x != y && !(lock == 2 && ref && x == FOLIOREF_KEEP && y == FOLIOREF_ACTIVATE) &&
		    !(lock == 2 && ref && x == FOLIOREF_RECLAIM && y == FOLIOREF_RECLAIM_CLEAN))
			BAD("answer %d, with um_ref_peek=0 %d", y, x);
		if (lock == 2 && ref && any_young(&was.f) && odd != 1 && odd != 2 && y != FOLIOREF_ACTIVATE)
			BAD("used, known at the door, and yet %d", y);
		if (a.f.referenced != b.f.referenced && lock != 2)
			BAD("PG_referenced %d, not %d", b.f.referenced, a.f.referenced);
		if (peeks && memcmp(b.pt, was.pt, sizeof(b.pt)))
			BAD("a look has changed a PTE");
		if (!peeks && memcmp(b.pt, a.pt, sizeof(b.pt)))
			BAD("no look, but other PTEs than with 0");
		if (asked + um_ref_kept.counter > n && odd != 1)
			BAD("old %ld kept %ld, with 0 %d", asked, um_ref_kept.counter, n);
		kept += um_ref_kept.counter;
		saved += n - asked;
		cases++;
		if (lock || odd == 1 || odd == 2)
			continue;
		/* and then nobody uses it */
		a.f.active = x == FOLIOREF_ACTIVATE;
		b.f.active = y == FOLIOREF_ACTIVATE;
		um_ref_peek = 0;
		n = x == FOLIOREF_RECLAIM || x == FOLIOREF_RECLAIM_CLEAN ? 0 : rounds(&a.f);
		um_ref_peek = 1;
		m = y == FOLIOREF_RECLAIM || y == FOLIOREF_RECLAIM_CLEAN ? 0 : rounds(&b.f);
		if (m > n + (kind == 2) || m < n)
			BAD("reclaimed after %d rounds, with 0 after %d", m, n);
		later += m > n;
	}
	if (!kept || !saved)
		die("it never only looked");
	printf("ok: %ld cases, %ld only looked at, %ld young bits left; %ld program pages a round later\n", cases, kept, saved, later);
	return 0;
}
