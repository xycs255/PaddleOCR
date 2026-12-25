/* asm/page.h 的 pte_t，和 pgtable.h 剪出来的那些 */
typedef struct { unsigned long pte; } pte_t;
#define pte_val(x) ((x).pte)
#define __pte(x) ((pte_t) { (x) })
#define pte_get_bits(p, b) ((p).pte & (b))
#define pte_set_bits(p, b) ((p).pte |= (b))
#define pte_clear_bits(p, b) ((p).pte &= ~(b))
#define pte_copy(t, f) ((t).pte = (f).pte)
#define pte_is_zero(p) (!((p).pte & ~_PAGE_NEEDSYNC))
#include "pgt.inc"
