/*
 * sync_test.c - um_tlb_sync() and everything that marks a page or takes it from the host, by several threads in one mm and
 * others in other processes, against page tables that are real and a host that is a table (mock.h). die() names what must
 * never be: a page is freed and the host still maps it, a mark that no sync will find, a host mapping that is wider than its
 * PTE and has no mark. Written for cohost_sync (patch 0129).
 */
#include "mock.h"
#include "body.inc"
/* um_sync_break: no more host calls than that with the lock held, but for a fault's own few */
static void hold_end(void){int n=hold_calls,b=READ_ONCE(um_sync_break);hold_calls=0;
 if(b>0&&!fail_map&&!fail_unmap&&!um_sync_stats.capped.c&&n>max(b,1+COHOST_AROUND_MMAPS))die("too many host calls with the lock held");}
#define PG (_PAGE_PRESENT|_PAGE_USER|_PAGE_ACCESSED)
static struct mm_struct*const mm=&themm; static volatile int stop_; static long nops[16];
#define NTH 7
static long opstart[NTH]; static __thread int tid; static __thread const char*opname="";
__attribute__((cold)) static void die(const char*m){fprintf(stderr,"FAIL (thread %d, %s): %s\n",tid,opname,m);_exit(1);}
/* tables: reused only when every operation that ran at the time of the free is over (RCU) */
static spinlock_t tl; static int tfree[TPAGES],ntfree; static struct{long at;int t;}limbo[TPAGES];static int nlimbo;
static void*talloc(void){spin_lock(&tl);if(!ntfree)die("test: no table");int t=tfree[--ntfree];spin_unlock(&tl);memset(tmem[t],0,PAGE_SIZE);return tmem[t];}
static void tdefer(unsigned long pa){spin_lock(&tl);limbo[nlimbo].at=seq();limbo[nlimbo++].t=pa>>12;spin_unlock(&tl);}
static void treclaim(void){long m=LONG_MAX;int i,j;for(i=0;i<NTH;i++)m=min(m,__atomic_load_n(&opstart[i],__ATOMIC_SEQ_CST));
 spin_lock(&tl);for(i=j=0;i<nlimbo;i++)if(limbo[i].at<m){memset(tmem[limbo[i].t],0x5a,PAGE_SIZE);tfree[ntfree++]=limbo[i].t;}else limbo[j++]=limbo[i];nlimbo=j;spin_unlock(&tl);}
/* single: the mm has one user, and thread 0 is it. Its flushes only mark, so a page it frees may stay mapped until its way back to the guest */
static int single;
#define lone() (single&&my_pid==1)
static __thread int pend[4096],npend;
static void hook(unsigned long a,unsigned long size);
static spinlock_t dl; static int dfree[NDATA],ndfree,dhead; /* last in, first out; single: first in, first out */
static int dalloc(void){spin_lock(&dl);if(!ndfree)die("test: no page");int d;if(single){d=dfree[dhead];dhead=(dhead+1)%NDATA;ndfree--;}else d=dfree[(dhead+--ndfree)%NDATA];spin_unlock(&dl);WRITE_ONCE(dp[d].used,1);return d;}
static void dput(int d){ /* THE invariant: a page that is freed is mapped nowhere */
 if(READ_ONCE(dp[d].hostmaps)){if(lone())pend[npend++]=d;else die("a page is freed and the host still maps it");}
 WRITE_ONCE(dp[d].used,0);spin_lock(&dl);dfree[(dhead+ndfree++)%NDATA]=d;spin_unlock(&dl);}
/* the swap device: which address's page a slot holds. Taken by reclaim, given back by the fault that reads it and by a zap */
#define NSLOT 4096
static unsigned long slot[NSLOT];static long nswapout,nswapin,nswapretry;
static pte_t swap_out(unsigned long a){unsigned long s;do s=rnd(NSLOT);while(slot[s]||!__sync_bool_compare_and_swap(&slot[s],0,a));__sync_fetch_and_add(&nswapout,1);
 pte_t p=__swp_entry_to_pte(__swp_entry(3,s));if(s&1)p=pte_swp_mkexclusive(p);return p;}
static unsigned long swap_slot(unsigned long a,pte_t p){swp_entry_t e=__pte_to_swp_entry(pte_swp_clear_exclusive(p));unsigned long s=__swp_offset(e);
 if(pte_present(p)||pte_none(p)||__swp_type(e)!=3||e.val!=__swp_entry(3,s).val||s>=NSLOT||pte_swp_exclusive(p)!=(s&1))die("not the swap entry that was put here");
 if(READ_ONCE(slot[s])!=a)die("a slot that holds another address's page, or none");return s;}
static void swap_put(unsigned long a,pte_t p){if(!__sync_bool_compare_and_swap(&slot[swap_slot(a,p)],a,0))die("a slot is given back twice");}
static int dnr(pte_t p){return ((pte_val(p)&PAGE_MASK)-DATA)>>12;}
static pmd_t*pmdp(unsigned long a){p4d_t*p4=p4d_offset(pgd_offset(mm,a),a);if(!p4d_present(*p4))return 0;pud_t*pu=pud_offset(p4,a);if(!pud_present(*pu))return 0;return pmd_offset(pu,a);}
static pte_t*walk(unsigned long a){ /* page table lock and mmap lock held */
 p4d_t*p4=p4d_offset(pgd_offset(mm,a),a);if(p4d_none(*p4))p4d_populate(mm,p4,(pud_t*)talloc());
 pud_t*pu=pud_offset(p4,a);if(pud_none(*pu))pud_populate(mm,pu,(pmd_t*)talloc());
 pmd_t*pm=pmd_offset(pu,a);if(pmd_none(*pm))pmd_populate(mm,pm,talloc());
 return pte_offset_kernel(pm,a);}
/* mm/mmu_gather.c */
struct gather{struct mmu_gather t;int any,n,d[600],nt;unsigned long tb[8];};
static void g_reset(struct gather*g){if(g->t.fullmm)g->t.start=g->t.end=~0UL;else g->t.start=TASK_SIZE,g->t.end=0;g->any=0;}
static void g_open(struct gather*g){memset(g,0,sizeof*g);g->t.mm=mm;g_reset(g);__sync_fetch_and_add(&mm->tlb_flush_pending.c,1);}
static void g_note(struct gather*g,unsigned long a,unsigned long sz){g->t.start=min(g->t.start,a);g->t.end=max(g->t.end,a+sz);g->any=1;}
static void g_tlbonly(struct gather*g){if(g->any){tlb_flush(&g->t);g_reset(g);}}
static void g_free(struct gather*g){while(g->nt)tdefer(g->tb[--g->nt]);while(g->n)dput(g->d[--g->n]);}
static void g_finish(struct gather*g){if(atomic_read(&mm->tlb_flush_pending)>1){g->t.fullmm=1;g_reset(g);g->any=1;}
 jitter();g_tlbonly(g);jitter();g_free(g);__sync_fetch_and_sub(&mm->tlb_flush_pending.c,1);}
static __thread long obs[1024];
/* zap_pte_range() of [a,e), in one table */
static void zap(struct gather*g,unsigned long a,unsigned long e,int reclaim){
 pmd_t*pm=pmdp(a),pv;unsigned long s;spinlock_t*l;bool ff=false;long z=seq(); /* before the look at an entry without the lock */
 if(!pm||pmd_none(READ_ONCE(*pm))){for(s=a;s<e;s+=PAGE_SIZE)obs[pte_index(s)]=z;return;}
 pte_t*p=pte_offset_map_lock(mm,pm,a,&l);if(!p){for(s=a;s<e;s+=PAGE_SIZE)obs[pte_index(s)]=z;return;}
 for(s=a;s<e;s+=PAGE_SIZE,p++){pte_t v=READ_ONCE(*p);
  if(pte_present(v)){ptep_get_and_clear_full(mm,s,p,0);g_note(g,s,PAGE_SIZE);g->d[g->n++]=dnr(v);}
  else if(!pte_none(v)){swap_put(s,v);pte_clear(mm,s,p);}
  obs[pte_index(s)]=seq();
  if(g->n>400)ff=true;
  if(!rnd(100)&&s+PAGE_SIZE<e){ /* a break in the middle, with or without a forced flush */
   if(ff)g_tlbonly(g);pte_unmap_unlock(p,l);if(ff){g_tlbonly(g);g_free(g);ff=false;}jitter();z=seq();p=pte_offset_map_lock(mm,pm,s,&l);if(!p){for(s+=PAGE_SIZE;s<e;s+=PAGE_SIZE)obs[pte_index(s)]=z;return;}}
 }
 if(ff)g_tlbonly(g);
 if(reclaim){pv=*pm;pte_t*q=(pte_t*)pmd_page_vaddr(pv);int i;for(i=0;i<512&&pte_none(q[i]);i++);if(i==512){pmd_clear(pm);spin_unlock(l);jitter();g_note(g,a,PAGE_SIZE);g->tb[g->nt++]=pmd_val(pv)&PAGE_MASK;goto out;}}
 spin_unlock(l);
out:if(ff){g_tlbonly(g);g_free(g);}}
/* the second invariant: what was seen gone is not mapped any more, whoever cleared it */
static void gone(int k,unsigned long a,unsigned long e){if(single)return;for(;a<e;a+=PAGE_SIZE){unsigned long h=__atomic_load_n(&host[k*512+pte_index(a)],__ATOMIC_SEQ_CST);
 if(h&&READ_ONCE(dp[(h>>3)-1].birth)<obs[pte_index(a)]&&__atomic_load_n(&host[k*512+pte_index(a)],__ATOMIC_SEQ_CST)==h)die("a page this thread saw gone can still be used");}}
static void op_dontneed(void){int k=rnd(NT);unsigned long a=tbase[k],e=a+PMD_SIZE;struct gather g;opname="dontneed";
 if(rnd(3)){a+=rnd(512)*PAGE_SIZE;e=min(e,a+(1+rnd(80))*PAGE_SIZE);}
 mmap_read_lock(mm);if(vma_on[k]){g_open(&g);jitter();zap(&g,a,e,e-a==PMD_SIZE);jitter();g_finish(&g);gone(k,a,e);}mmap_read_unlock(mm);}
/* unmap_mapping_range_tree(): no mmap lock, so also in a VMA that munmap() has taken out already */
static pthread_rwlock_t im[NT]; static int linked[NT];
static void op_truncate(void){int k=rnd(NT);unsigned long a=tbase[k]+rnd(512)*PAGE_SIZE,e=min(tbase[k]+PMD_SIZE,a+(1+rnd(80))*PAGE_SIZE);struct gather g;opname="truncate";
 pthread_rwlock_rdlock(&im[k]);if(linked[k]){g_open(&g);jitter();zap(&g,a,e,0);jitter();g_finish(&g);gone(k,a,e);}pthread_rwlock_unlock(&im[k]);}
static int ends;
static void op_munmap(void){int k=ends?rnd(NT):1+rnd(NT-2);struct gather g;opname="munmap";pmd_t*pm,v;
 mmap_write_lock(mm);if(!vma_on[k]){vma_on[k]=1;linked[k]=1;mmap_write_unlock(mm);return;}
 vma_on[k]=0;mmap_write_downgrade(mm);g_open(&g);zap(&g,tbase[k],tbase[k]+PMD_SIZE,0);jitter();
 pthread_rwlock_wrlock(&im[k]);linked[k]=0;pthread_rwlock_unlock(&im[k]); /* free_pgtables() */
 pm=pmdp(tbase[k]);
 if(pm&&!pmd_none(v=READ_ONCE(*pm))){pmd_clear(pm);jitter();g.tb[g.nt++]=pmd_val(v)&PAGE_MASK;g_note(&g,tbase[k],PAGE_SIZE);}
 /* free_pmd_range(), free_pud_range(): the tables above, if no VMA is left in them */
 int alone=1,al4=1;for(int j=0;j<NT;j++)if(j!=k&&vma_on[j]){if(tbase[j]>>30==tbase[k]>>30)alone=0;if(tbase[j]>>39==tbase[k]>>39)al4=0;}
 if(pm&&alone){pud_t*pu=pud_offset(p4d_offset(pgd_offset(mm,tbase[k]),tbase[k]),tbase[k]);g.tb[g.nt++]=pud_val(*pu)&PAGE_MASK;pud_clear(pu);jitter();g_note(&g,tbase[k],PAGE_SIZE);
  if(al4){p4d_t*p4=p4d_offset(pgd_offset(mm,tbase[k]),tbase[k]);g.tb[g.nt++]=p4d_val(*p4)&PAGE_MASK;p4d_clear(p4);jitter();}}
 g_finish(&g);gone(k,tbase[k],tbase[k]+PMD_SIZE);mmap_read_unlock(mm);}
#define tlb_flush_pte_range(t,a,n) g_note((struct gather*)(t),a,n)
#define tlb_flush_mmu_tlbonly(t) g_tlbonly((struct gather*)(t))
#include "mprot.inc"
/* change_present_ptes(): read-only, writable, PROT_NONE, or what it is. In a batch the old one has the young and dirty bits of all */
static void op_protect(void){int k=rnd(NT),how=rnd(4);unsigned long a=tbase[k]+rnd(512)*PAGE_SIZE,e=min(a+(1+rnd(40))*PAGE_SIZE,tbase[k]+PMD_SIZE),s;struct gather g;struct vm_area_struct vv={mm};opname="mprotect";
 mmap_write_lock(mm);pmd_t*pm=pmdp(a);spinlock_t*l;pte_t*p;g_open(&g);
 if(pm&&pmd_present(*pm)&&(p=pte_offset_map_lock(mm,pm,a,&l))){for(s=a;s<e;s+=PAGE_SIZE,p++)if(pte_present(*p)){pte_t v=ptep_modify_prot_start(&vv,s,p),n;
   if(!rnd(8))v=pte_mkyoung(rnd(2)?v:pte_mkdirty(v));
   n=pte_modify(v,how==3&&pte_read(v)?pte_write(v)?PAGE_SHARED:PAGE_READONLY:how==1?PAGE_SHARED:how==2?PAGE_NONE:PAGE_READONLY);
   prot_commit_flush_ptes(&vv,s,p,v,n,1,0,false,&g.t);}
  pte_unmap_unlock(p,l);}
 g_finish(&g);
 if(pm&&pmd_present(*pm)&&(p=pte_offset_map_lock(mm,pm,a,&l))){for(s=a;s<e;s+=PAGE_SIZE,p++)if(pte_present(*p)&&!lone()){unsigned long h=host[k*512+pte_index(s)];
   if((h&UM_PROT_WRITE)&&!pte_write(*p))die("still writable after mprotect");if(h&&!pte_read(*p))die("still mapped after mprotect(PROT_NONE)");}
  pte_unmap_unlock(p,l);}
 mmap_write_unlock(mm);}
static void op_fork(void){opname="fork";mmap_write_lock(mm);flush_tlb_mm(mm);mmap_write_unlock(mm);}
/* reclaim: ptep_clear_flush(), a swap entry, the page is freed; a few pages next to each other, under one lock */
static void op_reclaim(void){int k=rnd(NT),n=rnd(3)?1:1+rnd(24),nd=0,d[24];unsigned long a=tbase[k]+rnd(512)*PAGE_SIZE,e=min(a+n*PAGE_SIZE,tbase[k]+PMD_SIZE);struct vm_area_struct v={mm};spinlock_t*l;pte_t*p;opname="reclaim";
 mmap_read_lock(mm);pmd_t*pm=vma_on[k]?pmdp(a):0;
 if(pm&&pmd_present(*pm)&&(p=pte_offset_map_lock(mm,pm,a,&l))){for(;a<e;a+=PAGE_SIZE,p++){pte_t o=*p;if(pte_present(o)){ptep_get_and_clear(mm,a,p);flush_tlb_range(&v,a,a+PAGE_SIZE);set_pte_at(mm,a,p,swap_out(a));d[nd++]=dnr(o);}}
  pte_unmap_unlock(p,l);while(nd)dput(d[--nd]);}
 mmap_read_unlock(mm);}
/* folio_referenced(): a page is made old, here or from elsewhere */
static void op_young(void){int k=rnd(NT);unsigned long a=tbase[k]+rnd(512)*PAGE_SIZE;struct vm_area_struct v={mm};spinlock_t*l;pte_t*p;opname="young";
 mmap_read_lock(mm);pmd_t*pm=vma_on[k]?pmdp(a):0;
 if(pm&&pmd_present(*pm)&&(p=pte_offset_map_lock(mm,pm,a,&l))){for(int i=0;i<8&&pte_index(a)+i<512;i++)if(pte_present(p[i]))ptep_clear_flush_young(&v,a+i*PAGE_SIZE,p+i);pte_unmap_unlock(p,l);}
 mmap_read_unlock(mm);}
static bool resolve(int k,unsigned long a,int w){spinlock_t*l=&mm->page_table_lock;bool ok;struct vm_area_struct vv={mm};
 mmap_read_lock(mm);ok=vma_on[k];if(ok){spin_lock(l);pte_t*p=walk(a),v=*p;int d=-1;
  if(!pte_present(v)&&!pte_none(v)){ /* do_swap_page(): the page is read without the lock, then the entry must still be the same */
   swap_slot(a,v);spin_unlock(l);if(!rnd(8))usleep(rnd(40));else jitter();spin_lock(l);p=walk(a);
   if(!pte_same(*p,v)){spin_unlock(l);mmap_read_unlock(mm);__sync_fetch_and_add(&nswapretry,1);return true;}
   swap_put(a,v);v=*p;nswapin++;}
  if(!pte_present(v)){d=dalloc();dp[d].birth=seq();set_pte_at(mm,a,p,__pte(DATA+d*PAGE_SIZE|PG|(w?_PAGE_RW|_PAGE_DIRTY:rnd(2)?_PAGE_RW:0)));d=-1;}
  else if(!pte_read(v))set_pte_at(mm,a,p,pte_modify(v,PAGE_SHARED)); /* as do_numa_page(): nobody in the test wants the signal */
  else if(w&&!pte_write(v)){d=dnr(v);int n=dalloc();ptep_get_and_clear(mm,a,p);flush_tlb_range(&vv,a,a+PAGE_SIZE);dp[n].birth=seq();set_pte_at(mm,a,p,__pte(DATA+n*PAGE_SIZE|PG|_PAGE_RW|_PAGE_DIRTY));}
  else{pte_t n=pte_mkyoung(v);if(w)n=pte_mkdirty(n);if((pte_val(n)^pte_val(v))&~_PAGE_NEEDSYNC){set_pte_at(mm,a,p,n);um_flush_spurious_fault(&vv,a,p);}else if(w&&!rnd(4))um_flush_spurious_fault(&vv,a,p);} /* ptep_set_access_flags(), fix_spurious_fault() */
  if(!rnd(8)&&a+PAGE_SIZE<tbase[k]+PMD_SIZE&&pte_none(p[1])){int d2=dalloc();dp[d2].birth=seq();set_pte_at(mm,a+PAGE_SIZE,p+1,__pte(DATA+d2*PAGE_SIZE|PG));}
  spin_unlock(l);if(d>=0)dput(d);}
 mmap_read_unlock(mm);return ok;}
static void op_guest(void){int k=rnd(NT),w=rnd(2),i,n0;unsigned long a=tbase[k]+rnd(512)*PAGE_SIZE;struct uml_pt_regs r;opname="guest";
 if(rnd(2))for(i=0,n0=rnd(NSLOT);i<400;i++){unsigned long h=READ_ONCE(slot[(n0+i)%NSLOT]);if(h){for(k=0;tbase[k]!=(h&~(PMD_SIZE-1));k++);a=h;break;}} /* to a page that was swapped out */
 for(int n=1+rnd(12);n--;a+=PAGE_SIZE){if(a>=tbase[k]+PMD_SIZE)return;
  for(i=0;;i++){unsigned long h=__atomic_load_n(&host[k*512+pte_index(a)],__ATOMIC_SEQ_CST);if(h&&(!w||h&UM_PROT_WRITE))break;
   if(i>20000)die("the same fault for ever");
   /* cohost_exec_fault() */
   if(READ_ONCE(cohost_lazy)&&um_cohost_map_fault(mm,a,w)){cohost_exec_user_exit(&r);continue;}
   if(!resolve(k,a,w))return; int err;if(cohost_around<2||!um_cohost_map_fault(mm,a,w))cohost_resync_page(mm,a);err=um_tlb_sync_back(mm);if(err)cohost_resync_page(mm,a);
   cohost_exec_user_exit(&r);}}}
static void op_sync(void){opname="sync";um_tlb_sync(mm);}
/* what um_tlb_flush_nested()'s comment claims, for every address, with the lock */
static long nfine; 
static void op_check(int quiet){opname=quiet?"check at rest":"check";unsigned long f=user_ptl_lock(mm);struct um_sync_range*c=&mm->context.sync_cleared;
 {guard(spinlock)(&mm->context.sync_tlb_lock);struct um_sync_ranges*s=&mm->context.sync_ranges;int fine=mm->context.sync_fine;nfine+=fine;int nsw=0;
 for(int i=0;i<s->nr;i++)if(s->nr>UM_SYNC_RANGES||(i&&s->r[i].from<=s->r[i-1].to)||s->r[i].from>=s->r[i].to)die("ranges out of order");
 for(int k=0;k<NT;k++)for(int j=0;j<512;j++){unsigned long h=__atomic_load_n(&host[k*512+j],__ATOMIC_SEQ_CST),a=tbase[k]+j*PAGE_SIZE;int mark=0;pte_t v={0};
  p4d_t p4=READ_ONCE(*p4d_offset(pgd_offset(mm,a),a));mark|=!!p4d_needsync(p4);if(p4d_present(p4)){pud_t pu=READ_ONCE(*pud_offset(&p4,a));mark|=!!pud_needsync(pu);
   if(pud_present(pu)){pmd_t pm=READ_ONCE(*pmd_offset(&pu,a));mark|=!!pmd_needsync(pm);if(pmd_present(pm)){v=READ_ONCE(*pte_offset_kernel(&pm,a));mark|=!!pte_needsync(v);}}}
  if(!pte_present(v)&&!pte_none(v)){nsw++;swap_slot(a,v);}
  if(quiet&&pte_present(v)&&pte_needsync(v))die("a marked PTE that no sync found");
  if(pte_present(v)&&pte_needsync(v)&&!um_sync_ranges_cover(s,a))die("a marked page in no range: no sync will find it");
  if(!h)continue;
  if(quiet&&mark)die("mapped, marked, and no sync found it");
  if(!mark&&(!pte_present(v)||dnr(v)!=(int)(h>>3)-1||((h&7)&~pte_host_prot(v))))die("mapped, not marked, and not what the PTE says");
  if(mark&&fine&&!um_sync_ranges_cover(s,a)&&!(c->to&&a>=c->from&&a<c->to))die("mapped and marked, but in no range");}
 if(quiet&&!single){for(int i=0;i<NSLOT;i++)nsw-=!!slot[i];if(nsw)die("a slot that no entry names");}
 }spin_unlock_irqrestore(&mm->page_table_lock,f);}
/* thread 0 of a new process: nothing is mapped, whatever the PTEs say (cohost_lazy=1), or all is marked */
static int fresh,started;
static void first_sync(void){opname="first sync";if(fresh==1){mmap_write_lock(mm);
  /* um_fork_copy: what fork shares is old, what it copied is young and dirty; all of it is marked */
  if(rnd(3)){spin_lock(&mm->page_table_lock);mm->context.fork_early=1;for(int k=0;k<NT;k++){pmd_t*pm=pmdp(tbase[k]);if(pm&&pmd_present(*pm))for(int j=0;j<512;j++){unsigned long a=tbase[k]+j*PAGE_SIZE;pte_t*p=pte_offset_kernel(pm,a);
    if(pte_present(*p))set_pte_at(mm,a,p,rnd(2)?pte_mkold(pte_wrprotect(*p)):pte_mkyoung(pte_mkdirty(*p)));}}spin_unlock(&mm->page_table_lock);}
  if(!um_cohost_lazy_start(mm)||mm->context.fork_early)die("no lazy start");mmap_write_unlock(mm);if(rnd(2))while(um_tlb_sync(mm));}
 else{mmap_write_lock(mm);flush_tlb_mm(mm);mmap_write_unlock(mm);while(um_tlb_sync(mm));}__atomic_store_n(&started,1,__ATOMIC_SEQ_CST);}
static int toggle;static int nround; static pthread_barrier_t bar;
static void*worker(void*x){tid=(long)x;rngs=nround*7919+tid*104729+12345;for(int i=0;i<20;i++)rnd(2);me_.mm=mm;my_pid=tid==NTH-1?9:tid==NTH-2?2:1;if(my_pid!=1)me_.mm=0;
 if(single&&tid&&(my_pid==1||single==1)){__atomic_store_n(&opstart[tid],LONG_MAX,__ATOMIC_SEQ_CST);return 0;}
 if(!tid&&!started)first_sync();while(my_pid==1&&!__atomic_load_n(&started,__ATOMIC_SEQ_CST))usleep(5);
 for(int i=0;i<700&&!stop_;i++){__atomic_store_n(&opstart[tid],seq(),__ATOMIC_SEQ_CST);unsigned r=rnd(100);
  if(my_pid!=1){if(r<30)op_truncate();else if(r<55)op_dontneed();else if(r<75)op_reclaim();else if(r<90)op_young();else usleep(20);}
  else if(r<45)op_guest();else if(r<70)op_dontneed();else if(r<78)op_munmap();else if(r<83)op_protect();else if(r<90)op_sync();else if(r<91)op_reclaim();else if(r<92)op_young();else if(r<93)op_fork();else if(r<94)op_truncate();
  else if(r<97)op_check(0);else if(toggle)WRITE_ONCE(cohost_sync,rnd(3)!=0);
  if(irqs_off)die("interrupts left off");__sync_fetch_and_add(&nops[my_pid==1],1);
  if(!rnd(16))treclaim();
  if(lone()){struct uml_pt_regs rr;opname="exit";cohost_exec_user_exit(&rr);while(npend)if(!READ_ONCE(dp[pend[--npend]].used)&&READ_ONCE(dp[pend[npend]].hostmaps))die("back in the guest, and a freed page is still mapped");
   if(single==1)op_check(1);}}
 __atomic_store_n(&opstart[tid],LONG_MAX,__ATOMIC_SEQ_CST);return 0;}
/* ---- the range set alone, against a bitmap */
static long set_test(long n){long full=0;struct um_sync_ranges s;unsigned char want[256];rngs=88172645463325252UL;
 for(long t=0;t<n;t++){memset(&s,0,sizeof s);memset(want,0,256);int merged=0,B=1+rnd(256),lg=!rnd(3);if(rnd(2))B=256;for(int q=1+rnd(5*UM_SYNC_RANGES);q--;){unsigned long a=rnd(B),b=a+(!lg||rnd(3)?rnd(4):rnd(B));struct um_sync_ranges o=s;if(b>256)b=256;
  int f=um_sync_ranges_add(&s,a,b);full+=f;merged|=f;for(unsigned long i=a;i<b;i++)want[i]=1;
  if(s.nr<0||s.nr>UM_SYNC_RANGES)die("set: count");unsigned long gap=~0UL,ngap=~0UL;
  for(int i=0;i<s.nr;i++){if(s.r[i].from>=s.r[i].to||(i&&s.r[i-1].to>=s.r[i].from))die("set: order");if(i)ngap=min(ngap,s.r[i].from-s.r[i-1].to);}
  if(f){ /* what was filled in is no larger than any gap left */
   unsigned char now[256]={0};for(int i=0;i<s.nr;i++)for(unsigned long j=s.r[i].from;j<s.r[i].to;j++)now[j]=1;
   for(int i=0;i<o.nr;i++)for(unsigned long j=o.r[i].from;j<o.r[i].to;j++)now[j]=0;for(unsigned long j=a;j<b;j++)now[j]=0;
   gap=0;for(int j=0;j<256;j++)gap+=now[j];if(!gap||gap>ngap)die("set: not the nearest two");}
  for(int i=0;i<256;i++){int c=um_sync_ranges_cover(&s,i);if(want[i]&&!c)die("set: lost a mark");if(!merged&&c&&!want[i])die("set: too much");}}}
 struct um_sync_ranges h;memset(&h,0,sizeof h);for(int i=0;i<12;i++)um_sync_ranges_add(&h,10+i*4,11+i*4);um_sync_ranges_hull(&h,5,6);
 if(h.nr!=1||h.r[0].from!=5||h.r[0].to!=55)die("set: hull");return full;}
/*
 * det: S, on its way to the guest, syncs while D is in munmap() and some other gather is open. S has looked at the entry
 * of one level, not marked yet; then D frees the tables from there down.
 */
static int step,det; static unsigned long A,detsz;
static void hook(unsigned long a,unsigned long size){if(!det){jitter();return;}
 if(tid==1&&size==detsz&&(a&~(PMD_SIZE-1))==A&&__atomic_load_n(&step,__ATOMIC_SEQ_CST)==1){__atomic_store_n(&step,2,__ATOMIC_SEQ_CST);while(__atomic_load_n(&step,__ATOMIC_SEQ_CST)!=3)sched_yield();}}
static void*detS(void*x){struct uml_pt_regs r;tid=1;rngs=77;me_.mm=mm;while(__atomic_load_n(&step,__ATOMIC_SEQ_CST)!=1)sched_yield();cohost_exec_user_exit(&r);__atomic_store_n(&step,4,__ATOMIC_SEQ_CST);return 0;}
static void det_run(int lv){struct gather g;pthread_t th;spinlock_t*l;opname=lv?lv>1?"det p4d":"det pud":"det pmd";int k=12;A=tbase[k];detsz=lv?lv>1?P4D_SIZE:PUD_SIZE:PMD_SIZE;
 step=0;if(!resolve(k,A,1))die("setup");if(um_tlb_sync(mm)||!host[k*512])die("setup: not mapped");
 mm->tlb_flush_pending.c++;pthread_create(&th,0,detS,0);g_open(&g);
 pmd_t*pm=pmdp(A),o;pud_t*pu=pud_offset(p4d_offset(pgd_offset(mm,A),A),A);p4d_t*p4=p4d_offset(pgd_offset(mm,A),A);
 pte_t*p=pte_offset_map_lock(mm,pm,A,&l),v;
 for(int i=0;i<2;i++)if(pte_present(v=p[i])){ptep_get_and_clear_full(mm,A+i*PAGE_SIZE,p+i,0);g_note(&g,A+i*PAGE_SIZE,PAGE_SIZE);g.d[g.n++]=dnr(v);}
 um_tlb_mark_sync(mm,A,A+3*PAGE_SIZE);pte_unmap_unlock(p,l); /* one range, a sibling's fault nearby: S has something to sync */
 __atomic_store_n(&step,1,__ATOMIC_SEQ_CST);while(__atomic_load_n(&step,__ATOMIC_SEQ_CST)!=2)sched_yield();
 o=*pm;pmd_clear(pm);g.tb[g.nt++]=pmd_val(o)&PAGE_MASK;if(lv){g.tb[g.nt++]=pud_val(*pu)&PAGE_MASK;pud_clear(pu);}if(lv>1){g.tb[g.nt++]=p4d_val(*p4)&PAGE_MASK;p4d_clear(p4);}
 __atomic_store_n(&step,3,__ATOMIC_SEQ_CST);while(__atomic_load_n(&step,__ATOMIC_SEQ_CST)!=4)sched_yield();
 g_finish(&g);pthread_join(th,0);mm->tlb_flush_pending.c--;um_tlb_sync(mm);op_check(1);}
/* t [seconds] [mode] [ends] [single], or t det */
int main(int c,char**v){det=c>1&&!strcmp(v[1],"det");single=c>4?atoi(v[4]):0;double secs=c>1?atof(v[1]):10;int mode=c>2?atoi(v[2]):det?1:2;ends=c>3?atoi(v[3]):1;struct timespec t0,t;clock_gettime(CLOCK_MONOTONIC,&t0);
 long full=set_test(det?100:5000);clock_gettime(CLOCK_MONOTONIC,&t0);
 tmem=aligned_alloc(PAGE_SIZE,TPAGES*PAGE_SIZE);pthread_mutex_init(&mm->mx,0);pthread_cond_init(&mm->cv,0);
 for(int i=1;i<TPAGES;i++)tfree[ntfree++]=i;for(int i=0;i<NDATA;i++)dfree[ndfree++]=i;
 mm->pgd=talloc();mm->mm_users.c=single?1:5;mm->context.cohost=1;for(int k=0;k<NT;k++){vmas[k]=(struct vm_area_struct){mm,tbase[k],tbase[k]+PMD_SIZE,VM_READ|VM_WRITE|VM_EXEC};vma_on[k]=linked[k]=1;pthread_rwlock_init(&im[k],0);}
 /* init_mm and an mm with a stub keep the one range, whatever cohost_sync says */
 {static struct mm_struct st;struct mm_struct*two[]={&init_mm,&st};cohost_sync=1;for(int i=0;i<2;i++){um_tlb_mark_sync(two[i],0,0);if(two[i]->context.sync_ranges.nr)die("hull: empty");
  um_tlb_mark_sync(two[i],TASK_SIZE-8192,TASK_SIZE);um_tlb_mark_sync(two[i],4096,8192);struct um_sync_ranges*s=&two[i]->context.sync_ranges;if(s->nr!=1||s->r[0].from!=4096||s->r[0].to!=TASK_SIZE)die("hull");}}
 um_cur_mm[0].mm=mm;me_.mm=mm;tid=99;rngs=1;toggle=mode==2;cohost_sync=mode!=0;um_tlb_sync(mm);if(mode==1&&!mm->context.sync_fine)die("not on");
 if(det){for(int i=0;i<30;i++)det_run(i%3);puts("ok: det");return 0;}
 for(;;nround++){pthread_t th[NTH];clock_gettime(CLOCK_MONOTONIC,&t);if(t.tv_sec-t0.tv_sec+(t.tv_nsec-t0.tv_nsec)/1e9>secs)break;
  static const int fm[]={0,0,400,60},fu[]={0,0,0,40};int q=nround%8;fail_map=fm[q%4];fail_unmap=fu[q%4];um_tlb_batch=q>>1&1;cohost_lazy=nround%3==0;
  static const int ar[]={0,0,4,32,1};cohost_around=ar[nround%5];cohost_svc_on=nround%7>3;um_mprot_keep=nround%5!=2;
  /* mostly few host calls per lock, and at times room is all there is after an error */
  static const int bk[]={64,1,2,3,0,1,7};um_sync_break=bk[(nround/3)%7];cohost_drop_part=nround%6!=5&&nround%8!=3;cohost_young_flush=nround&1;um_lock_nap_us=nround%5<3?100:0;cohost_spurious_flush=nround%3==1;um_sync_stats.capped.c=0;hold_calls=0;
  /* a new process takes the mm over */
  fresh=nround%4==3?1:nround%4==1?2:0;started=!fresh;if(fresh){for(int i=0;i<NT*512;i++)if(host[i])host_set(i,0);mm->context.cohost_home=0;}
  for(int i=0;i<NTH;i++)opstart[i]=0;
  for(long i=0;i<NTH;i++)pthread_create(&th[i],0,worker,(void*)i);for(int i=0;i<NTH;i++)pthread_join(th[i],0);
  fail_map=fail_unmap=0;if(um_tlb_sync(mm))die("sync at rest");op_check(1);treclaim();}
 printf("ok: mode %d, %d rounds, %ld ops, %ld foreign; checks with the mode on %ld; set: %ld merges\n"
  "  syncs %ld empty %ld skipped %ld ranges %ld merged %ld walked %ld acted %ld; nested %ld all %ld; mmap %ld munmap %ld drops %ld mm_drops %ld refaults %d ptl waits %ld, done by another %ld\n"
  "  swap: out %ld in %ld, again %ld\n  lazy starts %ld, with copied pages %ld runs, around: pages %ld own mmaps %ld; pauses %ld rooms %ld tables %ld\n",
  mode,nround,nops[1],nops[0],nfine,full,prof[UM_SYNCS],prof[UM_SYNCS_EMPTY],prof[UM_SYNC_SKIPS],prof[UM_SYNC_RANGE_CNT],prof[UM_SYNC_MERGES],prof[UM_SYNC_WALKED],prof[UM_SYNC_ACTED],
  prof[UM_FLUSH_NESTED],prof[UM_FLUSH_NESTED_ALL],nmmap,nmunmap,ndropped,um_tlb_mm_drops.c,cohost_stat_refaults.c,prof[UM_PTL_WAITS],prof[UM_PTL_SKIPS],nswapout,nswapin,nswapretry,um_lazy.children.c,um_fork_early_runs.c,um_lazy.around_pages.c,um_lazy.around_mmaps.c,um_sync_stats.pauses.c,um_sync_stats.rooms.c,um_sync_stats.room_tables.c);
 return 0;}
