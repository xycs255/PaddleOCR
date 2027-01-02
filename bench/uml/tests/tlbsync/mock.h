#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <limits.h>
#include <unistd.h>
#include <pthread.h>
#include <sched.h>
#include <time.h>
#include "../direct/none.h"
#define PAGE_SHIFT 12
#define PAGE_SIZE 4096UL
#define PAGE_MASK (~(PAGE_SIZE-1))
#define PFN_PTE_SHIFT PAGE_SHIFT
#define PMD_SIZE (1UL<<21)
#define PUD_SIZE (1UL<<30)
#define P4D_SIZE (1UL<<39)
#define SZ_1G (1UL<<30)
#define TASK_SIZE (1UL<<41)
#define PAGE_ALIGN(a) (((a)+PAGE_SIZE-1)&PAGE_MASK)
typedef unsigned long long u64, __u64; typedef unsigned long phys_t;
typedef struct{unsigned long pte;}pte_t;
typedef struct{unsigned long val;}swp_entry_t; typedef struct{unsigned long pmd;}pmd_t; typedef struct{unsigned long pud;}pud_t;
typedef struct{unsigned long pgd;}pgd_t; typedef struct{pgd_t pgd;}p4d_t; typedef struct{unsigned long pgprot;}pgprot_t;
#define pmd_val(x) ((x).pmd)
#define __pmd(x) ((pmd_t){(x)})
#define pud_val(x) ((x).pud)
#define __pud(x) ((pud_t){(x)})
#define pgd_val(x) ((x).pgd)
#define p4d_val(x) (pgd_val((x).pgd))
#define __p4d(x) ((p4d_t){{(x)}})
#define pte_val(x) ((x).pte)
#define __pte(x) ((pte_t){(x)})
#define pgprot_val(x) ((x).pgprot)
#define __pgprot(x) ((pgprot_t){(x)})
#define pte_get_bits(p,b) ((p).pte&(b))
#define pte_set_bits(p,b) ((p).pte|=(b))
#define pte_clear_bits(p,b) ((p).pte&=~(b))
#ifndef pte_copy
#define pte_copy(t,f) ((t).pte=(f).pte)
#endif
#define pte_is_zero(p) (!((p).pte&~_PAGE_NEEDSYNC))
#define pte_set_val(p,phys,prot) (p).pte=(phys|pgprot_val(prot))
#ifndef READ_ONCE
#define READ_ONCE(x) (*(volatile __typeof__(x)*)&(x))
#define WRITE_ONCE(x,v) (*(volatile __typeof__(x)*)&(x)=(v))
#endif
#define smp_store_release(p,v) __atomic_store_n(p,v,__ATOMIC_RELEASE)
#define smp_load_acquire(p) __atomic_load_n(p,__ATOMIC_ACQUIRE)
static void jitter(void); static void barrier_(void);
#define smp_mb() barrier_()
#define likely(x) (x)
#define unlikely(x) (x)
#define noinline __attribute__((noinline))
#define min(a,b) ({__typeof__(a) _a=(a);__typeof__(b) _b=(b);_a<_b?_a:_b;})
#define max(a,b) ({__typeof__(a) _a=(a);__typeof__(b) _b=(b);_a>_b?_a:_b;})
#define clamp(v,a,b) min(max(v,a),b)
#define cmpxchg(p,o,n) __sync_val_compare_and_swap(p,o,n)
#define cmpxchg_relaxed cmpxchg
#define ptep_get(p) READ_ONCE(*(p))
typedef struct{long c;}atomic_long_t; typedef struct{int c;}atomic_t;
#define atomic_long_add(n,a) ((void)__sync_fetch_and_add(&(a)->c,(n)))
#define atomic_long_inc(a) atomic_long_add(1,a)
#define atomic_inc(a) ((void)__sync_fetch_and_add(&(a)->c,1))
#define atomic_inc_return(a) __sync_add_and_fetch(&(a)->c,1)
#define atomic_read(a) __atomic_load_n(&(a)->c,__ATOMIC_SEQ_CST)
#define core_param(...)
#define EXPORT_SYMBOL(x)
#define pr_warn_once(...) do{}while(0)
#define pr_info_once(...) do{}while(0)
#define BUILD_BUG_ON(x) _Static_assert(!(x),"")
#define ALIGN_DOWN(a,n) ((a)&~((unsigned long)(n)-1))
#define rounddown_pow_of_two(n) (1u<<(31-__builtin_clz(n)))
#define atomic_long_read(a) __atomic_load_n(&(a)->c,__ATOMIC_RELAXED)
#define WARN_ON_ONCE(x) ({if(x)die("WARN " #x);0;})
#define WARN_ONCE(x,...) WARN_ON_ONCE(x)
#define pr_warn_ratelimited(...) do{}while(0)
/* what is only for the log: kernel/cohost_prof.c, maps_count.c */
#define cohost_prof_room(n,all) do{}while(0)
#define um_count_maps(m) do{if(irqs_off||(m)!=current->mm)die("counted where it must not be");}while(0)
#define NSEC_PER_USEC 1000L
#define NSEC_PER_MSEC 1000000L
#define CXT(...) do{}while(0)
#define um_prof_note_max(i,v) do{}while(0)
#ifndef KVM_TEST	/* tests/kvmlog has the log itself */
#define cohost_prof_kvm(w,t,e,p,c) do{}while(0)
#endif
#define os_prof_clock() 0ULL
#define os_prof_ns(t) (rnd(500)?0:1000000)	/* now and then a sync has had the lock for long */
#define printk_deferred_once(...) do{}while(0)
static long nsaid; /* the messages of um_tlb_kernel_fault() */
#define printk_deferred(...) ((void)nsaid++)
#define DEFINE_RATELIMIT_STATE(n,i,b) int n
#define __ratelimit(r) ((void)(r),1)
#define HZ 250
#define KERN_ERR
static void die(const char *m);
/* ---- host threads, interrupts, spin locks */
typedef struct{int x;}spinlock_t;
static __thread unsigned long rngs; static __thread int irqs_off, my_pid=1;
static unsigned long rnd(unsigned long n){rngs^=rngs<<13;rngs^=rngs>>7;rngs^=rngs<<17;return (rngs>>11)%n;}
static void jitter(void){unsigned long r=rnd(64);if(r<3)sched_yield();else if(r<16)for(volatile int i=0;i<(int)r*8;i++);}
static void barrier_(void){__sync_synchronize();if(!rnd(20))usleep(rnd(60));}
#define cpu_relax() sched_yield()
/* how long the waits are, and what a nap does: tests/locknap. Here: who goes without the lock */
#include "nap.inc"
int um_lock_nap_us; void um_lock_wait_long(struct um_lock_wait*w){usleep(rnd(50));}
#define irqs_disabled() irqs_off
#define local_irq_save(f) ((f)=irqs_off,irqs_off=1)
#define local_irq_restore(f) (irqs_off=(f))
static int spin_trylock(spinlock_t*l){return !__atomic_load_n(&l->x,__ATOMIC_RELAXED)&&!__atomic_exchange_n(&l->x,1,__ATOMIC_ACQUIRE);}
#define spin_is_locked(l) __atomic_load_n(&(l)->x,__ATOMIC_RELAXED)
static void spin_lock(spinlock_t*l){while(!spin_trylock(l))sched_yield();}
static void spin_unlock(spinlock_t*l){__atomic_store_n(&l->x,0,__ATOMIC_RELEASE);}
static __thread int hold_calls; static int hold_most;
static void hold_end(void);
static void spin_unlock_irqrestore(spinlock_t*l,unsigned long f){hold_end();spin_unlock(l);local_irq_restore(f);}
struct sg{spinlock_t*l;int f;};
static struct sg sg_spinlock_irqsave(spinlock_t*l){struct sg g={l};local_irq_save(g.f);spin_lock(l);return g;}
static struct sg sg_spinlock(spinlock_t*l){struct sg g={l,irqs_off};spin_lock(l);return g;}
static void sg_un(struct sg*g){spin_unlock(g->l);irqs_off=g->f;}
/* guard(rcu)(): tables are kept while an operation runs, see t.c */
static __thread spinlock_t rcul; 
static struct sg sg_rcu(void){struct sg g={&rcul,irqs_off};spin_lock(&rcul);return g;}
#define CAT_(a,b) a##b
#define CAT(a,b) CAT_(a,b)
#define guard(t) struct sg CAT(g_,__LINE__) __attribute__((cleanup(sg_un))) = sg_##t
#define scoped_guard(t,l) for(struct sg g_ __attribute__((cleanup(sg_un)))=sg_##t(l),*once_=&g_;once_;once_=0)
/* ---- the mm */
#include "ranges.inc"
struct mm_id{int pid;}; struct uml_pt_regs{int x;};
struct vm_area_struct{struct mm_struct*vm_mm;unsigned long vm_start,vm_end,vm_flags;};
#define VM_READ 1
#define VM_WRITE 2
#define VM_EXEC 4
struct mm_struct{pgd_t*pgd;atomic_t mm_users,tlb_flush_pending;spinlock_t page_table_lock;
 pthread_mutex_t mx;pthread_cond_t cv;int rd,wr,ww;
 struct{struct mm_id id;spinlock_t sync_tlb_lock;struct um_sync_ranges sync_ranges;int sync_fine;struct um_sync_range sync_cleared;unsigned long drop_at;int cohost,cohost_home;unsigned int table_moves,fork_early;}context;};
static struct mm_struct init_mm, themm; struct os_cohost_home{int wake;};
/* one of the kernel's tasks, where a test has them (entry_test.c); else a thread is one */
struct task_struct{struct mm_struct*mm;int __state,cpu,on_cpu,on_rq;struct{struct um_fault_task{unsigned long mmaps,pages,pop_from,pop_to;int in;struct page*uf_page;unsigned long uf_lo,uf_last;unsigned int uf_nr,uf_fail,uf_down;}flt;struct task_struct*prev_sched;long switch_buf;struct os_cohost_home*cohost_home;}thread;struct os_cohost_home home;int nr;};
#define um_block_sync(f,t) do{}while(0)
#define um_populate_run(a,b,c,d) do{}while(0)
 static __thread struct task_struct me_; 
static __thread struct task_struct*self_;
#define current (self_?self_:&me_)
static void mmap_read_lock(struct mm_struct*m){pthread_mutex_lock(&m->mx);while(m->wr||m->ww)pthread_cond_wait(&m->cv,&m->mx);m->rd++;pthread_mutex_unlock(&m->mx);}
static int mmap_read_trylock(struct mm_struct*m){int ok;pthread_mutex_lock(&m->mx);ok=!m->wr&&!m->ww;m->rd+=ok;pthread_mutex_unlock(&m->mx);return ok;}
static void mmap_read_unlock(struct mm_struct*m){pthread_mutex_lock(&m->mx);m->rd--;pthread_cond_broadcast(&m->cv);pthread_mutex_unlock(&m->mx);}
static void mmap_write_lock(struct mm_struct*m){pthread_mutex_lock(&m->mx);m->ww++;while(m->wr||m->rd)pthread_cond_wait(&m->cv,&m->mx);m->ww--;m->wr=1;pthread_mutex_unlock(&m->mx);}
static void mmap_write_unlock(struct mm_struct*m){pthread_mutex_lock(&m->mx);m->wr=0;pthread_cond_broadcast(&m->cv);pthread_mutex_unlock(&m->mx);}
static void mmap_write_downgrade(struct mm_struct*m){pthread_mutex_lock(&m->mx);m->wr=0;m->rd++;pthread_cond_broadcast(&m->cv);pthread_mutex_unlock(&m->mx);}
#define mm_tlb_flush_pending(m) (atomic_read(&(m)->tlb_flush_pending)>0)
#ifndef NT
#define NT 14	/* page tables; one VMA each */
static const unsigned long tbase[NT]={0x10000000UL,0x40000000UL,0x40200000UL,0x40400000UL,0x40a00000UL,0x7f000000UL,0x100000000UL,
 0x2000000000UL,0x2000200000UL,0x8000000000UL,0x8000200000UL,0x9000000000UL,0x18000000000UL,0x1ffffe00000UL};
#endif
static struct vm_area_struct vmas[NT]; static int vma_on[NT];
static struct vm_area_struct*vma_lookup(struct mm_struct*m,unsigned long a){for(int k=0;k<NT;k++)if(a-tbase[k]<PMD_SIZE)return READ_ONCE(vma_on[k])?&vmas[k]:0;return 0;}
#define VMA_ITERATOR(vmi,mm,a) int vmi=-1
static struct vm_area_struct*vnext(int*i){while(++*i<NT)if(READ_ONCE(vma_on[*i]))return &vmas[*i];return 0;}
#define for_each_vma(vmi,vma) while((vma=vnext(&vmi)))
/* ---- physical memory: page tables are real, data pages only numbers */
#define TPAGES 4096
static char (*tmem)[PAGE_SIZE];
#define __va(p) ((char*)tmem+(p))
#define __pa(v) ((unsigned long)((char*)(v)-(char*)tmem))
static unsigned long page_to_pfn(void*p){return __pa(p)>>PAGE_SHIFT;}
#define DATA (1UL<<32)
#define NDATA 20000
static struct dpage{int hostmaps,used;long birth;}dp[NDATA];
static long gseq=1;
#define seq() __sync_add_and_fetch(&gseq,1)
#define UM_PROT_READ 1
#define UM_PROT_WRITE 2
#define UM_PROT_EXEC 4
static int phys_mapping(unsigned long p,unsigned long long*o){*o=p;return p>=DATA?3:-1;}
#ifndef HOST_H
/* ---- the host's mappings of the home: 0, or (page+1)<<3|prot */
static unsigned long host[NT*512]; static int fail_map,fail_unmap; static long nmmap,nmunmap,ndropped;
static spinlock_t hostl; /* the host's mmap_lock */
static int slot_of(unsigned long a){for(int k=0;k<NT;k++)if(a-tbase[k]<PMD_SIZE)return k*512+((a-tbase[k])>>12);return -1;}
static void host_set(int s,unsigned long v){unsigned long o;if(v)__sync_fetch_and_add(&dp[(v>>3)-1].hostmaps,1);
 o=__atomic_exchange_n(&host[s],v,__ATOMIC_SEQ_CST);if(o)__sync_fetch_and_sub(&dp[(o>>3)-1].hostmaps,1);}
static int kern_map(struct mm_id*i,unsigned long v,unsigned long l,int p,int fd,unsigned long long o){int s=slot_of(v);
 __sync_fetch_and_add(&nmmap,1);jitter();hold_calls++;
 if(my_pid!=1)die("mapped from another process");
 if(fail_map&&!rnd(fail_map))return -ENOMEM;
 guard(spinlock)(&hostl);
 for(unsigned long n=0;n<l/PAGE_SIZE;n++){unsigned long d=(o-DATA)/PAGE_SIZE+n;if(!READ_ONCE(dp[d].used))die("a freed page is mapped");
  host_set(s+n,p&UM_PROT_READ?(d+1)<<3|p:0);}
 return 0;}
static void host_unmap(unsigned long a,unsigned long l){guard(spinlock)(&hostl);for(int k=0;k<NT;k++){unsigned long s=max(a,tbase[k]),e=min(a+l,tbase[k]+PMD_SIZE);
 for(;s<e;s+=PAGE_SIZE)if(READ_ONCE(host[k*512+((s-tbase[k])>>12)]))host_set(k*512+((s-tbase[k])>>12),0);}}
static int os_cohost_drop(unsigned long a,unsigned long l){__sync_fetch_and_add(&nmunmap,1);jitter();hold_calls++;
 if(my_pid!=1)die("unmapped from another process");
 if(fail_unmap&&!rnd(fail_unmap))return -ENOMEM;host_unmap(a,l);return 0;}
static int os_cohost_drop_wide(unsigned long a,unsigned long l,unsigned long t){jitter();__sync_fetch_and_add(&ndropped,1);host_unmap(a,l);return 0;}
static int os_cohost_shoot(int c,int h,unsigned long a,unsigned long l){jitter();host_unmap(a,l);return 0;}
#else
#include HOST_H
#endif
#define smp_processor_id() 0
#define os_nsecs() 0LL
#ifndef HOST_H
#define os_cohost_is_borrower() (my_pid==1||my_pid==2)
#endif
#ifndef os_cohost_host_pid
#define os_cohost_host_pid() my_pid
#endif
static int stubmap(struct mm_id*i,unsigned long v,unsigned long l,int p,int fd,unsigned long long o){return -1;}
static int stubunmap(struct mm_id*i,unsigned long v,unsigned long l){return -1;}
#define map stubmap
#define unmap stubunmap
#ifndef REAL_HOST
#define kern_unmap_logged stubunmap
#define kern_sync_map stubmap
#define os_cohost_unmap_guest_mem() die("init_mm")
#define um_tlb_map_kernel_page(a) (die("init_mm"),0)
static bool kern_left;
#endif
#define pgd_offset_k(a) pgd_offset(&init_mm,a)
static void report_enomem(void){}
static int tracking_=1;
#define os_cohost_kvm_tracking() tracking_
static struct{atomic_long_t children,skipped,around_pages,around_mmaps,fails,fallbacks,unmap_saved;}um_lazy;
#define os_cohost_take_guest_empty() 1
static void hook(unsigned long a,unsigned long size);
static unsigned long um_user_drops,um_user_shootdowns,um_user_shoot_irqoff,um_user_shot,um_user_shoot_gone,um_user_shoot_lost;
static unsigned long long um_user_shoot_ns,um_user_shoot_max_ns; static int cohost_shoot_delay_us;
#define flush_note(...) do{}while(0)
#ifndef NCPU
#define NCPU 1
#endif
#define NR_CPUS NCPU
#define nr_cpu_ids NCPU
#define ____cacheline_aligned_in_smp __attribute__((aligned(64)))
#ifndef raw_smp_processor_id
#define raw_smp_processor_id() 0
#endif
static unsigned long shadow_; /* cohost_svc=: what is mapped instead of the page, 0: nothing */
#define cohost_svc_phys(m,a,p) shadow_
#define cohost_phys_of(m,a,p) (pte_val(p)&PAGE_MASK)
static long prof[64];
#define um_prof_add(i,n) ((void)__sync_fetch_and_add(&prof[i],(n)))
/* kernel/launch_stat.c: tests/launch */
#define um_launch_add(mm,i,n) ((void)(n))
#define cohost_prof_run(to) ((void)(to))
#define smp_wmb() __sync_synchronize()
#define smp_rmb() __sync_synchronize()
#define vma_is_anonymous(v) 1
#include "prof.inc"
#define msecs_to_jiffies(x) 1
static void schedule_timeout_uninterruptible(int x){usleep(50);}
#define cohost_lost(a,b) die("cohost_lost")
#define do_group_exit(x) die("killed")
struct cohost_test_ops{void(*user_exit)(void);}; static struct cohost_test_ops*cohost_test_ops; static int cohost_svc_on;
#define interrupt_end() do{}while(0)
static atomic_t cohost_stat_refaults; static atomic_long_t um_fork_early_runs;
struct mmu_gather{struct mm_struct*mm;unsigned long start,end;int fullmm,need_flush_all;};
void um_tlb_mark_sync(struct mm_struct*,unsigned long,unsigned long);
int um_tlb_sync(struct mm_struct*); int um_tlb_sync_back(struct mm_struct*); bool um_tlb_flush_nested(struct mm_struct*);
void flush_tlb_mm(struct mm_struct*); void um_cohost_flush_user(struct mm_struct*,unsigned long,unsigned long);
#include "hdr.inc"
#define pmd_page_vaddr(pmd) ((unsigned long) __va(pmd_val(pmd) & PAGE_MASK))
#define pud_pgtable(pud) ((pmd_t *) __va(pud_val(pud) & PAGE_MASK))
#define p4d_pgtable(p4d) ((pud_t *) __va(p4d_val(p4d) & PAGE_MASK))
#define pte_index(a) (((a)>>12)&511)
#define pgd_offset(mm,a) ((mm)->pgd+(((a)>>39)&511))
#define p4d_offset(pgd,a) ((p4d_t*)(pgd))
#define pud_offset(p4d,a) (p4d_pgtable(*(p4d))+(((a)>>30)&511))
#define pmd_offset(pud,a) (pud_pgtable(*(pud))+(((a)>>21)&511))
#define pte_offset_kernel(pmd,a) ((pte_t*)pmd_page_vaddr(*(pmd))+pte_index(a))
#define pgd_present(x) 1
#define p4d_offset_lockless(p,v,a) p4d_offset(p,a)
#define pud_offset_lockless(p,v,a) pud_offset(&(v),a)
#define pmd_offset_lockless(p,v,a) pmd_offset(&(v),a)
#define PTRS_PER_PTE 512
static unsigned long ae(unsigned long a,unsigned long e,int s){unsigned long n=(a+(1UL<<s))&~((1UL<<s)-1);return n-1<e-1?n:e;}
#define pgd_addr_end(a,e) ae(a,e,39)
#define p4d_addr_end(a,e) (e)
#define PMD_MASK (~(PMD_SIZE-1))
#define pud_addr_end(a,e) ae(a,e,30)
#define pmd_addr_end(a,e) ae(a,e,21)
#define set_pte_at(mm,a,p,v) set_ptes(mm,a,p,v,1)
static pte_t*pte_offset_map_lock(struct mm_struct*mm,pmd_t*pmd,unsigned long a,spinlock_t**l){pmd_t v;
 spin_lock(&mm->page_table_lock);*l=&mm->page_table_lock;v=READ_ONCE(*pmd);
 if(!pmd_present(v)){spin_unlock(*l);return 0;}return pte_offset_kernel(&v,a);}
#define pte_unmap_unlock(p,l) spin_unlock(l)
void um_cohost_flush_range(struct mm_struct*,unsigned long,unsigned long);
#include "flush.inc"
#ifdef OLD_MPROT
static int um_mprot_keep;
#define ptep_modify_prot_start(v,a,p) ptep_get_and_clear((v)->vm_mm,a,p)
#define ptep_modify_prot_commit(v,a,p,o,n) set_pte_at((v)->vm_mm,a,p,n)
#define pte_needs_flush(o,n) true
#endif
static __thread int kern_sync_depth;
static int os_kern_sync_depth(int d){return kern_sync_depth+=d;}
#define um_in_devwin(a,b) 0
