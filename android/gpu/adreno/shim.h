// mapper.qti.so（mapper.c）和用它的两个（包装驱动 hal.c、上一代接口的转接层 hidl.c）之间的约定
#ifndef VM_ADRENO_SHIM_H
#define VM_ADRENO_SHIM_H
#include <stddef.h>
#include <stdint.h>

#define SHIM_API __attribute__((visibility("default")))

struct vmshim_buf { uint32_t stride; /* 像素 */ uint32_t height; int format; uint32_t pitch; /* 字节 */ };
/* 一个图形缓冲真正的行宽。0，或者负的 AIMapper_Error */
int vmshim_info(const void *handle, struct vmshim_buf *o);
/* 借给驱动的 fd 可以收回了：每次可能去问缓冲的调用之后 */
void vmshim_end(void);

/* 一块试画用的 RGBA 缓冲：和画面缓冲一样来自 /dev/vmbuf，只是没有人显示它。0 或者负的错误号；用完要还 */
struct vmshim_test { int handle[26]; /* 冒充 ranchu 的句柄 */ int fd, dev; uint32_t pitch; uint64_t size; };
int vmshim_test_new(uint32_t w, uint32_t h, struct vmshim_test *t);
void vmshim_test_free(struct vmshim_test *t);

/* ---- AIMapper 第 5 版里用到的 ---- */
/* 驱动来问的字段（名字是 "QTI"） */
enum { Q_BUFFER_ID = 1, Q_USAGE = 9, Q_ALLOCATION_SIZE = 10, Q_COMPRESSION = 12, Q_PLANE_LAYOUTS = 15, Q_STRIDE = 23, Q_INTERLACED = 10002, Q_FD = 10012,
       Q_ALIGNED_HEIGHT = 10015, Q_CUSTOM_STRIDE = 10021, Q_CUSTOM_HEIGHT = 10022, Q_RGB_ADDR = 10023, Q_BASE_ADDRESS = 10039, Q_IS_UBWC = 10040, Q_IS_TILE = 10041,
       Q_FORMAT_ALLOCATED = 10044 };
/* 驱动会来问、我们特意答「不支持」的。只有 YUV 或压缩的缓冲才问前两样（色彩空间），我们没有这两种；第三样是高通自己分配器才有的整块描述，
 * 答了它就只信那一块，不再问行宽，所以绝不能答 */
enum { Q_DATASPACE = 17, Q_COLOR_SPACE = 10037, Q_GRAPHICS_METADATA = 10004 };
enum { E_BAD_BUFFER = 2, E_UNSUPPORTED = 7 }; /* AIMapper_Error */

struct handle;
struct type { const char *name; int64_t value; };
typedef int (*fn)(void);
struct mapper { uint32_t version; fn a[7]; int32_t (*get_metadata)(const struct handle *, struct type, void *, size_t); fn b[7]; };
_Static_assert(offsetof(struct mapper, get_metadata) == 0x40 && sizeof(struct mapper) == 0x80, "AIMapperV5");
int AIMapper_loadIMapper(struct mapper **o);

/* mapper@4.0.so（hidl.c）做到哪一步：0 驱动没走这条路，1 来要 mapper，2 扩展交出去了，3 答出了行宽，4 给了 dma-buf */
extern int vmshim_hidl;
/* mapper@2.0.so（stub.c）：不是 0 = 驱动把 4.0、3.0、2.0 都试完了，一个也没有 */
extern int vmstub_none;
#endif
