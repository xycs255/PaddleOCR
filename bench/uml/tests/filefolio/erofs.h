/* 压缩簇：ext[] 是各段解压后的起点，和真的一样不按页对齐 */
#define EROFS_MAP_MAPPED 1
#define EROFS_GET_BLOCKS_READMORE 1
struct erofs_map_blocks { erofs_off_t m_la, m_llen; int m_flags; };
struct z_erofs_frontend { struct inode *inode, *sharedinode; struct erofs_map_blocks map; erofs_off_t headoffset; };
extern erofs_off_t ext[]; extern int next_;
static inline int z_erofs_map_blocks_iter(struct inode *i, struct erofs_map_blocks *map, int fl)
{
	int a = 0, b = next_;
	if (map->m_la >= (erofs_off_t)i->i_size) { map->m_llen = map->m_la + 1 - i->i_size; map->m_la = i->i_size; map->m_flags = 0; return 0; }
	while (b - a > 1) { int c = (a + b) / 2; if (ext[c] <= map->m_la) a = c; else b = c; }
	map->m_la = ext[a]; map->m_llen = ext[a + 1] - ext[a]; map->m_flags = EROFS_MAP_MAPPED;
	return 0;
}
extern struct folio *erofs_grab_folio_nowait(struct address_space *m, pgoff_t i);
#define IS_ERR_OR_NULL(p) (!(p))
extern int z_erofs_scan_folio(struct z_erofs_frontend *f, struct folio *folio, bool ra);
