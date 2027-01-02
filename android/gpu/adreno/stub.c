// 高通自己的几个小库的空壳，一份源码编五个（build.sh 给 STUB 和 soname）：手机上的那几份还要牵出一串别的库，而驱动先找到 mapper.qti.so 就不会用到它们。
// 走到 castFrom 说明前面的推断错了：当场停，比画错好；哪个进程停的日志里看得到。
#define API __attribute__((visibility("default")))
#define TRAP(s) API void s(void) { __builtin_trap(); }
#if STUB == 0 /* libmapperutils.so */
API int _ZN6mapper16GetMetadataStateEPK13native_handle47vendor_qti_hardware_display_common_MetadataTypePb(const void *h, unsigned long t, _Bool *set)
{
	(void)h, (void)t;
	*set = 0; /* 没有人设过这一项 */
	return 0;
}
#elif STUB == 1 /* vendor.qti.hardware.display.mapperextensions@1.1.so */
TRAP(_ZN6vendor3qti8hardware7display16mapperextensions4V1_120IQtiMapperExtensions8castFromERKN7android2spINS3_4V1_020IQtiMapperExtensionsEEEb)
#elif STUB == 2 /* vendor.qti.hardware.display.mapper@2.0.so */
TRAP(_ZN6vendor3qti8hardware7display6mapper4V2_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V2_07IMapperEEEb)
#elif STUB == 3 /* ... @3.0.so */
TRAP(_ZN6vendor3qti8hardware7display6mapper4V3_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V3_07IMapperEEEb)
#elif STUB == 4 /* ... @4.0.so */
TRAP(_ZN6vendor3qti8hardware7display6mapper4V4_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V4_07IMapperEEEb)
#endif
