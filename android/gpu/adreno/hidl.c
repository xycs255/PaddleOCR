// vendor.qti.hardware.display.mapper@4.0.so：第二代骁龙 8 那一代的高通 Vulkan 驱动不认 AIMapper 第 5 版，只会走上一代的 HIDL 接口。设计见 ../../docs/gpu-adreno.md 第 4 节。
//
// 这里只是一层转接：每一项都去问 mapper.qti.so（mapper.c），同一份核对、同一个借出去的 fd。两个对象照 C++ 的样子手摆（要哪些头文件都不在 NDK 里）：
//   驱动 → IQtiMapper::castFrom → IQtiMapper（只用 getMapperExtensions 一项）→ IQtiMapperExtensions → 宽、高、大小、fd……
// 虚表的次序来自公开的 .hal 文件，驱动实际跳的是哪几项、参数放哪，反汇编查实（0676.76.1，docs 里有表）。没在手机上跑过。
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>

#include "shim.h"

/* libutils 的 android::RefBase：两个指针。引用计数全是它管 */
struct refbase { const void *vptr; void *refs; };
void refbase_init(struct refbase *) __asm__("_ZN7android7RefBaseC2Ev");
void inc_strong(const struct refbase *, const void *id) __asm__("_ZNK7android7RefBase9incStrongEPKv");

/* hardware::Return<void>：全 0 就是「调用成功」。Return<Error> 的值塞在末尾那 4 个字节里；Return<sp<…>> 的跟在后面。都由调用的人给地方（arm64 是 x8），C 里按值返回大结构就是这样 */
struct ret { uint32_t w[10]; };
struct ret_sp { struct ret r; const void *sp; };
_Static_assert(sizeof(struct ret) == 0x28 && offsetof(struct ret_sp, sp) == 0x28 && sizeof(struct ret_sp) == 0x30, "HIDL 的 Return");
static const struct ret OK, NO = { { [9] = E_UNSUPPORTED } };

/* 回调是 std::function，给的是它的地址，归调用的人析构。0x20 处是里面那个对象（可能是空的），它的虚表第 6 项是调用；参数一律传地址。
 * 错误号后面最多三样（calculateBufferAttributes）；多传的收的人不看 */
static void answer(const void *cb, int32_t err, const void *a, const void *b, const void *c)
{
	const void *const f = *(const void *const *)((const char *)cb + 0x20);

	if (f)
		(*(void (*const *const *)(const void *, const int32_t *, const void *, const void *, const void *))f)[6](f, &err, a, b, c);
}

/* 不支持的。后面几样不管是数、指针还是 hidl_vec（{ 指针, 个数, 归谁 }，16 字节），全 0 都是合法的空值 */
static struct ret refuse(const void *cb)
{
	static const uint64_t none[2];

	answer(cb, E_UNSUPPORTED, none, none, none);
	return OK;
}

SHIM_API int vmshim_hidl;
static void reached(int step)
{
	if (__atomic_load_n(&vmshim_hidl, __ATOMIC_RELAXED) < step)
		__atomic_store_n(&vmshim_hidl, step, __ATOMIC_RELAXED);
}

static struct mapper *im;

/* 问 mapper.c 的一项，n 字节。0 或者 Error（两代接口的错误号一样） */
static int32_t ask(const void *h, int64_t what, void *out, size_t n)
{
	const int32_t r = im->get_metadata(h, (struct type){ "QTI", what }, out, n);

	return r == (int32_t)n ? 0 : r < 0 ? -r : E_UNSUPPORTED;
}

static struct ret tell(const void *cb, const void *h, int64_t what, size_t n, uint64_t v)
{
	const int32_t e = ask(h, what, &v, n);

	if (!e && what == Q_STRIDE)
		reached(3);
	if (!e && what == Q_FD)
		reached(4);
	answer(cb, e, &v, NULL, NULL); /* 小端：32 位的收的人只读低 4 字节 */
	return OK;
}

/* ---- IQtiMapperExtensions 1.0、1.1。t 是对象自己，h 是缓冲的句柄 ---- */
#define GET(name, what, n, missing) \
	static struct ret name(void *t, const void *h, const void *cb) { (void)t; return tell(cb, h, what, n, missing); }
GET(get_fd, Q_FD, 4, ~0ull)
GET(get_width, Q_STRIDE, 4, 0) /* 驱动拿它当行宽（像素）用 */
GET(get_height, Q_ALIGNED_HEIGHT, 4, 0)
GET(get_size, Q_ALLOCATION_SIZE, 4, 0)
GET(get_id, Q_BUFFER_ID, 8, 0)
GET(get_usage, Q_USAGE, 8, 0)
GET(get_format, Q_FORMAT_ALLOCATED, 4, 0)
GET(get_rgb, Q_RGB_ADDR, 8, 0)
#undef GET

/* 隔行、起点、高通的标志位（0x8000000 压缩、0x2000000 分块）：都是 0，我们的缓冲全是线性的、从头开始 */
static struct ret zero(void *t, const void *h, const void *cb)
{
	static const uint64_t v;

	(void)t, (void)h;
	answer(cb, 0, &v, NULL, NULL);
	return OK;
}

static struct ret get_dimensions(void *t, const void *h, const void *cb)
{
	int32_t w = 0, ht = 0;
	const int32_t e = ask(h, Q_CUSTOM_STRIDE, &w, 4);

	(void)t;
	answer(cb, e ? e : ask(h, Q_CUSTOM_HEIGHT, &ht, 4), &w, &ht, NULL);
	return OK;
}

/*
 * 平面表，不带句柄。说不支持，驱动就用「刚答的行宽 × 像素大小、起点 0」，正是对的（反汇编查实）。
 * 绝不能说「成功、0 个平面」：那样行距是 0，整屏画进第 0 行（v182 就是这样黑的）。
 */
static struct ret get_layout(void *t, int32_t fmt, uint64_t usage, int32_t flags, int32_t w, int32_t h, const void *cb)
{
	(void)t, (void)fmt, (void)usage, (void)flags, (void)w, (void)h;
	return refuse(cb);
}
static struct ret get_attributes(void *t, int32_t w, int32_t h, int32_t fmt, uint64_t usage, const void *cb)
{
	(void)t, (void)w, (void)h, (void)fmt, (void)usage;
	return refuse(cb);
}
static struct ret get_custom(void *t, int32_t fmt, uint64_t usage, const void *cb)
{
	(void)t, (void)fmt, (void)usage;
	return refuse(cb);
}
static struct ret unknown(void *t, const void *h, const void *cb)
{
	(void)t, (void)h;
	return refuse(cb);
}
/* 没有回调、直接返回 Error 的。getSurfaceMetadata_V1 每次问缓冲的属性都会来，返回全 0 是说「成功」，驱动就会去用那块没写过的 */
static struct ret unsupported(void) { return NO; }

/* 所有接口共有的那几项：没人调，返回「成功」、false */
static struct ret base(void) { return OK; }
/* 析构：不返回东西，所以不能和上面的合用（那样会往 x8 指的地方写）。引用永远不到 0，不会来 */
static void gone(void) { }

/* ---- 两个对象 ---- */
static struct ret get_extensions(void *t, const void *cb);
#define V(f) (void (*)(void))(f)
#define IBASE V(base), V(base), V(base), V(base), V(base), V(base), V(base), V(base), V(base), V(base), V(base), V(gone), V(gone)
#define AT(slot) ((slot) / 8)
struct obj { const void *vptr; struct refbase ref; };
/* 虚表前面三个字：虚基类 RefBase 在对象里的位置、到顶的距离、类型信息。驱动靠第一个找到引用计数 */
static const struct { intptr_t ref, top; const void *type; void (*fn[AT(0xf8)])(void); } mapper_vt = {
	offsetof(struct obj, ref), 0, NULL, {
		IBASE, [AT(0x68) ... AT(0xe8)] = V(unsupported), /* IMapper 4.0 自己的 17 项：驱动一个也不调 */
		[AT(0xf0)] = V(get_extensions),
	} };
static const struct { intptr_t ref, top; const void *type; void (*fn[AT(0x128)])(void); } ext_vt = {
	offsetof(struct obj, ref), 0, NULL, {
		IBASE,
		[AT(0x68)] = V(unknown), [AT(0x70)] = V(zero), [AT(0x78)] = V(get_dimensions), [AT(0x80)] = V(get_rgb), [AT(0x88)] = V(get_attributes),
		[AT(0x90)] = V(unknown), [AT(0x98)] = V(unknown), [AT(0xa0)] = V(unsupported), [AT(0xa8)] = V(get_custom), [AT(0xb0)] = V(get_fd),
		[AT(0xb8)] = V(get_width), [AT(0xc0)] = V(get_height), [AT(0xc8)] = V(zero), [AT(0xd0)] = V(get_size), [AT(0xd8)] = V(unknown),
		[AT(0xe0)] = V(unknown), [AT(0xe8)] = V(unknown), [AT(0xf0)] = V(get_id), [AT(0xf8)] = V(get_usage), [AT(0x100)] = V(get_format),
		[AT(0x108)] = V(zero), [AT(0x110)] = V(unknown), [AT(0x118)] = V(get_layout), [AT(0x120)] = V(unsupported),
	} };
#undef V
#undef IBASE
_Static_assert(offsetof(__typeof__(ext_vt), fn) == 0x18 && offsetof(struct obj, ref) == 8 && sizeof(struct obj) == 24, "C++ 对象的布局");

static struct obj mapper = { .vptr = mapper_vt.fn }, ext = { .vptr = ext_vt.fn };

static struct ret get_extensions(void *t, const void *cb)
{
	static const void *const sp = &ext; /* sp<IQtiMapperExtensions> 就是一个指针；收的人自己加引用 */

	(void)t;
	reached(2);
	answer(cb, 0, &sp, NULL, NULL);
	return OK;
}

/* 各留一个引用，永远不还：对象是静态的，不能让 libutils 去 delete */
static void setup(void)
{
	if (AIMapper_loadIMapper(&im))
		__builtin_trap(); /* mapper.c 里没有这种可能 */
	refbase_init(&mapper.ref);
	refbase_init(&ext.ref);
	inc_strong(&mapper.ref, &mapper);
	inc_strong(&ext.ref, &ext);
}

/* static Return<sp<IQtiMapper>> castFrom(const sp<IMapper> &parent, bool emitError)。parent 在虚拟机里是空的（没有 4.0 的实现），不看它 */
SHIM_API struct ret_sp cast(const void *const *parent, _Bool emit)
	__asm__("_ZN6vendor3qti8hardware7display6mapper4V4_010IQtiMapper8castFromERKN7android2spINS6_8hardware8graphics6mapper4V4_07IMapperEEEb");
struct ret_sp cast(const void *const *parent, _Bool emit)
{
	static pthread_once_t once = PTHREAD_ONCE_INIT;

	(void)parent, (void)emit;
	pthread_once(&once, setup);
	reached(1);
	inc_strong(&mapper.ref, &mapper); /* 返回的 sp 占一个，收的人用完会减 */
	return (struct ret_sp){ .sp = &mapper };
}
