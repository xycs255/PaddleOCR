// 高通自己的几个小库的空壳，一份源码编四个（build.sh 给 STUB 和 soname）：手机上的那几份还要牵出一串别的库，而虚拟机里只有我们自己的缓冲。
// 真做事的是 mapper.qti.so（mapper.c，第 5 版接口）和 mapper@4.0.so（hidl.c，上一代接口）。
#include "shim.h"

#if STUB == 0 /* libmapperutils.so */
SHIM_API int _ZN6mapper16GetMetadataStateEPK13native_handle47vendor_qti_hardware_display_common_MetadataTypePb(const void *h, unsigned long t, _Bool *set)
{
	(void)h, (void)t;
	*set = 0; /* 没有人设过这一项 */
	return 0;
}
#else
/* static Return<sp<I…>> castFrom(const sp<上一级接口> &parent, bool emitError)：前 0x28 字节全 0 = 调用成功，后面是指针，空 = 没有（布局见 hidl.c） */
struct cast { uint32_t status[10]; const void *sp; };
_Static_assert(sizeof(struct cast) == 0x30, "HIDL 的 Return<sp>");
#define CAST(s) SHIM_API struct cast s(const void *const *parent, _Bool emit)
#if STUB == 1 /* vendor.qti.hardware.display.mapperextensions@1.1.so：对象就是 hidl.c 给的那个，本来就有 1.1 的全部，原样交回 */
void inc_strong(const void *refbase, const void *id) __asm__("_ZNK7android7RefBase9incStrongEPKv");
CAST(_ZN6vendor3qti8hardware7display16mapperextensions4V1_120IQtiMapperExtensions8castFromERKN7android2spINS3_4V1_020IQtiMapperExtensionsEEEb)
{
	const char *const o = *parent;

	(void)emit;
	if (o) /* 虚表前面第三个字是 RefBase 在对象里的位置。返回的 sp 占一个引用 */
		inc_strong(o + (*(const intptr_t *const *)(const void *)o)[-3], o);
	return (struct cast){ .sp = o };
}
#else /* 比 4.0 还老的接口：说没有。最后问的是 2.0，走到那里就是一个也没有，hal.c 看到就换 Turnip（硬着头皮用，它导入第一块缓冲时会去读空指针） */
#if STUB == 2 /* vendor.qti.hardware.display.mapper@2.0.so */
SHIM_API int vmstub_none;
CAST(_ZN6vendor3qti8hardware7display6mapper4V2_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V2_07IMapperEEEb)
#else /* ... @3.0.so */
CAST(_ZN6vendor3qti8hardware7display6mapper4V3_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V3_07IMapperEEEb)
#endif
{
	(void)parent, (void)emit;
#if STUB == 2
	__atomic_store_n(&vmstub_none, 1, __ATOMIC_RELAXED);
#endif
	return (struct cast){ .sp = NULL };
}
#endif
#endif
