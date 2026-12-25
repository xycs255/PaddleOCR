// The kernel's own heaps, unchanged. A file of their own: dma_heap_wanted() is weak here and hostdev.c's in the test
#include "dma-heap.c"
#undef DEVNAME
#include "system_heap.c"

struct sg_table *buf_table(struct dma_buf *b) { return &((struct system_heap_buffer *)b->priv)->sg_table; }
