#!/usr/bin/env python3
# cut.py <内核树> <输出文件> [弄坏的名字] [--git 提交]：把 pagemap.h、readahead.c、filemap.c、erofs/zdata.c 里的真代码原样剪出来。
# --git：剪那个提交里的（v161 的代码），用来逐个事件比对。弄坏的名字：在剪出来的代码上改一处，测试必须发现。
import re, subprocess, sys
sys.dont_write_bytecode = True
a = sys.argv[1:]
rev = None
if '--git' in a:
    i = a.index('--git'); rev = a[i + 1]; del a[i:i + 2]
K, O = a[:2]
M = a[2] if len(a) > 2 else ''
def rd(p):
    if rev:
        return subprocess.run(['git', '-C', K, 'show', rev + ':' + p], check=True, capture_output=True, text=True).stdout
    return open(K + '/' + p).read()
F = {n: rd(p) for n, p in dict(pm='include/linux/pagemap.h', ra='mm/readahead.c', fm='mm/filemap.c', ze='fs/erofs/zdata.c').items()}
MUT = {
 # 关着的时候必须和 v161 一样
 'cap_gone': ('pm', '	if (max > um_mapping_order_cap(mapping))\n		max = um_mapping_order_cap(mapping);\n', ''),
 'cap_swapped': ('pm', '? um_file_order : um_file_order_rw', '? um_file_order_rw : um_file_order'),
 'async_ramp': ('ra', 'max_t(unsigned int, ra->order + 2, um_ra_order(ractl->mapping))', 'um_ra_order(ractl->mapping) ?: 1'),
 'exec_end_gone': ('fm', 'um_order ? round_up(end, 1UL << um_order) : end', '~0UL'),
 'force_always': ('ra', 'folio_pages = 1UL << um_ra_order(mapping);', 'folio_pages = 16;'),
 'verity': ('ra', '		max_order = min_order;\n', '		;\n'),
 'erofs_always': ('ze', '			if (um_ra_order(rac->mapping)) {', '			if (1) {'),
 # 开着的时候
 'reclaim': ('ra', '(gfp & ~__GFP_RECLAIM) | __GFP_NOMEMALLOC', 'gfp | __GFP_NOMEMALLOC'),
 'kswapd': ('ra', '(gfp & ~__GFP_RECLAIM) | __GFP_NOMEMALLOC', '(gfp & ~__GFP_DIRECT_RECLAIM) | __GFP_NOMEMALLOC'),
 'reserves': ('ra', '(gfp & ~__GFP_RECLAIM) | __GFP_NOMEMALLOC', '(gfp & ~__GFP_RECLAIM)'),
 'miss_falls_back': ('fm', '			if (!folio)\n				return fpin;\n			fpin = maybe', '			if (!folio) {\n				one.start = ractl._index = round_down(vmf->pgoff, 1UL << um_order); one.size = 1UL << um_order; one.async_size = 0; one.order = um_order;\n				page_cache_ra_order(&ractl, &one);\n				return fpin;\n			}\n			fpin = maybe'),
 'miss_past_the_end': ('ra', '	while (order > min_order && start + (1UL << order) - 1 > limit)\n		start = round_down(index, 1UL << --order);\n', ''),
 'miss_half_there': ('ra', '	    filemap_range_has_page(', '	    0 && filemap_range_has_page('),
 'miss_not_added': ('ra', '		ractl->_nr_pages += folio_nr_pages(folio);\n', '		ractl->_nr_pages += 1;\n'),
 'fit_align': ('ra', '	if (index)\n		max = min_t(unsigned int, max, __ffs(index));\n', ''),
 'fit_room': ('ra', '	if (nr < 1UL << max)\n		max = nr ? ilog2(nr) : 0;\n', ''),
 'no_step_down': ('ra', '			if (order > min_order) {\n				order--;\n				goto again;\n			}\n', ''),
 'nomem_gives_up': ('ra', '			if (order == min_order)\n				break;\n', '			break;\n'),
 'mark_lost': ('ra', 'if (mark >= i && mark - i < 1UL << order)', 'if (i == mark)'),
 'pages_miscounted': ('ra', '		ractl->_nr_pages += 1UL << order;\n		i += 1UL << order;\n', '		ractl->_nr_pages += min_nrpages;\n		i += 1UL << order;\n'),
 'sync_small': ('ra', '	ra->order = um_ra_order(ractl->mapping);\n', '	ra->order = 0;\n'),
 'sync_ragged': ('ra', '	um_ra_whole_folios(ractl->mapping, ra);\n', ''),
 'around_small': ('fm', '		ra->order = um_order;\n		if (um_order) {', '		ra->order = 0;\n		if (um_order) {'),
 'around_ragged': ('fm', '			ra->start = round_down(ra->start, 1UL << um_order);\n', ''),
 'miss_single': ('fm', '			if (!um_order || (vm_flags & VM_RAND_READ))\n', '			if (1)\n'),
 'miss_moves_ra': ('fm', '			ractl.ra = &one;\n', '			ra->start = 0; ra->size = 1;\n'),
 'exec_small': ('fm', 'max(exec_folio_order(), um_order)', 'exec_folio_order()'),
 'expand_poisons': ('ze', '				cur = min(cur, z_erofs_whole_folios(rac->mapping, end + 1, true));\n', ''),
 'lead_poisons': ('ze', '		end = max(end, z_erofs_whole_folios(mapping, headoffset, false));\n', ''),
 'force_overflow': ('ra', '	nr_to_read = min_t(unsigned long, nr_to_read, max_pages);\n', ''),
}
if M == '--list':
    print(' '.join(MUT)); sys.exit()
if M:
    v, x, y = MUT[M]
    assert F[v].count(x) == 1, (M, F[v].count(x))
    F[v] = F[v].replace(x, y)
def fn(n, first, opt=False):
    s = F[n]; m = re.search('^' + first, s, re.M)
    if not m:
        assert opt or rev, (n, first); return ''
    return s[m.start():s.index('\n}\n', m.start()) + 3] + '\n'
def upto(n, a, b):
    s = F[n]
    if a not in s:
        assert rev, (n, a); return ''
    i = s.index(a); return s[i:s.index(b, i) + len(b)] + '\n'
o = ''
# 映射的阶数
o += upto('pm', '#ifdef CONFIG_TRANSPARENT_HUGEPAGE\n#define PREFERRED', '#endif\n')
o += upto('pm', '#define MAX_XAS_ORDER', 'PREFERRED_MAX_PAGECACHE_ORDER)\n')
if not rev:
    o += upto('pm', '#if defined(CONFIG_UML) && defined(CONFIG_TRANSPARENT_HUGEPAGE)\nextern int um_file_order', '#endif\n')
o += re.search(r'^enum mapping_flags \{.*?^\};', F['pm'], re.S | re.M).group(0) + '\n'
o += upto('pm', '#define AS_FOLIO_ORDER_BITS_MASK', 'AS_FOLIO_ORDER_MAX_MASK)\n')
for f in [r'static inline void mapping_set_folio_order_range', r'static inline unsigned int\nmapping_max_folio_order', r'static inline unsigned int\nmapping_min_folio_order',
          r'static inline unsigned int um_ra_order', r'static inline unsigned long\nmapping_min_folio_nrpages', r'static inline pgoff_t mapping_align_index', r'static inline bool mapping_large_folio_support']:
    o += fn('pm', f)
o += re.search(r'^struct readahead_control \{.*?^\};', F['pm'], re.S | re.M).group(0) + '\n'
o += upto('pm', '#define DEFINE_READAHEAD', '\n	}\n')
for f in ['static inline loff_t readahead_pos', 'static inline size_t readahead_length', 'static inline pgoff_t readahead_index', 'static inline unsigned int readahead_count',
          r'static inline struct folio \*__readahead_folio', r'static inline struct folio \*readahead_folio']:
    o += fn('pm', f)
o += '#include "mid.h"\n'
s = F['ra']
i = s.index('static void read_pages('); j = s.index('ssize_t ksys_readahead(')
o += s[i:j]
o += fn('ra', 'void readahead_expand')
o += fn('fm', r'static struct file \*do_sync_mmap_readahead') + fn('fm', r'static struct file \*do_async_mmap_readahead')
o += '#include "erofs.h"\n' + fn('ze', 'static erofs_off_t z_erofs_whole_folios') + fn('ze', 'static void z_erofs_pcluster_readmore')
open(O, 'w').write(o)
