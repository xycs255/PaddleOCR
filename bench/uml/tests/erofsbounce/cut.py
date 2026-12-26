"""cut.py <kernel tree> <out dir> [mutation]: how fs/erofs decompresses LZ4, as it is"""
import sys
K, O = sys.argv[1:3]; M = sys.argv[3] if len(sys.argv) > 3 else ''
s = open(K + '/fs/erofs/decompressor.c').read()
MUT = {
 'overlap_direct': ('in = !dst || !rq->inplace_io ? z_erofs_linear(rq->in, rq->inpages) : NULL;', 'in = z_erofs_linear(rq->in, rq->inpages);'),
 'gaps_written':   ('			if (rq->out[i])\n				memcpy_to_page(', '			if (1)\n				memcpy_to_page('),
 'no_first_ofs':   ('		pos = rq->pageofs_out;\n', '		pos = 0;\n'),
 'fillgaps_too':   ('|| rq->fillgaps ||', '||'),
 'too_many':       ('rq->outpages > Z_EROFS_LINBUF_OUT ||', '0 ||'),
 'padding_stays':  ('	if (err)\n		goto out;\n\n	/*\n	 * In-place', '	rq->inputsize += 1; rq->pageofs_in -= 1;\n	/*\n	 * In-place'),
 'error_lost':     ('	*reason = err;\n', '	*reason = NULL;\n'),
 'last_page':      ('for (i = 0, left = rq->outputsize; left;', 'for (i = 0, left = rq->outputsize; left > PAGE_SIZE;'),
 'retry_moves':  ('			b->retry = (jiffies + 10 * HZ) | 1;\n		}\n		if (!b->ptr) {\n', '		}\n		if (!b->ptr) {\n			b->retry = (jiffies + 10 * HZ) | 1;\n'),
 'linear_guess':   ('page_address(pages[i]) != page_address(pages[0]) + i * PAGE_SIZE)', 'page_address(pages[i]) == page_address(pages[0]))'),
}
if M: a, b = MUT[M]; assert s.count(a) == 1, (M, s.count(a)); s = s.replace(a, b)
s = s.replace('\t.lock = __SPIN', '\t[0].lock = __SPIN')	# per CPU is an array here
cut = lambda a, b: s[s.index(a):s.index(b, s.index(a))]
open(O + '/erofs.inc', 'w').write(cut('/*\n * Fill all gaps with bounce pages', 'static const char *z_erofs_transform_plain'))
if not M: open(O + '/muts', 'w').write(''.join(m + '\n' for m in MUT))
