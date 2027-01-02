// mapper@4.0.so（hidl.c）和 mapperextensions@1.1.so（stub.c）的云端自检：用真的 C++ 编译器、安卓的 libc++，照公开的 .hal 写出同样的接口，像高通驱动那样调一遍。
// 虚表次序、虚基类的位置、大返回值、std::function、引用计数都是编译器按 C++ 的规矩来的，hidl.c 手摆的错一处就对不上。
// x86 的安卓静态程序，在云端直接跑；arm64 的调用约定同出一套规矩，另外看过反汇编。
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <new>
#include <string>

#define _Static_assert static_assert
extern "C" {
#include "../shim.h"
}

static int failed;
#define CK(c) do { if (!(c)) { printf("FAIL hidl-test.cpp:%d %s\n", __LINE__, #c); failed = 1; } } while (0)

namespace android {
struct RefBase { /* libutils 的样子：一个虚表、一个指针；计数放在外面 */
	void incStrong(const void *) const;
	void decStrong(const void *) const;
	int count() const { return *refs; }
	RefBase();
	virtual ~RefBase();
	int *refs;
};
static int counts[8], objects;
RefBase::RefBase() : refs(&counts[objects++]) { }
void RefBase::incStrong(const void *) const { ++*refs; }
void RefBase::decStrong(const void *) const { if (--*refs == 0) { puts("FAIL 引用减到 0：libutils 会去 delete 一块静态内存"); failed = 1; } }
RefBase::~RefBase() { puts("FAIL 析构了"); failed = 1; }

template <class T> struct sp {
	T *p;
	sp() : p(nullptr) { }
	sp(const sp &o) : p(o.p) { if (p) p->incStrong(this); }
	~sp() { if (p) p->decStrong(this); }
};
namespace hardware {
struct status { int32_t exception = 0, error = 0; std::string message; mutable bool checked = false; ~status() { } };
template <class T> struct Return : status { T val; };
template <> struct Return<void> : status { };
template <class T> struct hidl_vec { const T *p; uint32_t n; bool owns; };

struct IBase : virtual RefBase {
	virtual Return<bool> isRemote() const = 0;
#define B(n) virtual Return<void> n() = 0;
	B(interfaceChain) B(interfaceDescriptor) B(debug) B(getHashChain) B(setHALInstrumentation) B(linkToDeath) B(ping) B(getDebugInfo) B(notifySyspropsChanged) B(unlinkToDeath)
};
namespace graphics { namespace mapper { namespace V4_0 {
struct IMapper : IBase {
	B(m0) B(m1) B(m2) B(m3) B(m4) B(m5) B(m6) B(m7) B(m8) B(m9) B(m10) B(m11) B(m12) B(m13) B(m14) B(m15) B(m16)
#undef B
};
} } }
}
}
using android::sp;
using android::hardware::Return;
using android::hardware::hidl_vec;
template <class... A> using cb = std::function<void(int32_t, A...)>;

namespace vendor { namespace qti { namespace hardware { namespace display {
namespace mapperextensions {
struct Plane { uint32_t w[9]; };
namespace V1_0 {
struct IQtiMapperExtensions : android::hardware::IBase {
#define G(n, ...) virtual Return<void> n(void *buffer, cb<__VA_ARGS__> f) = 0;
	G(getMapSecureBufferFlag, bool) G(getInterlacedFlag, bool) G(getCustomDimensions, int32_t, int32_t) G(getRgbDataAddress, void *)
	virtual Return<void> calculateBufferAttributes(int32_t, int32_t, int32_t, uint64_t, cb<int32_t, int32_t, bool>) = 0;
	G(getColorSpace, int32_t) G(getYuvPlaneInfo, const hidl_vec<Plane> &)
	virtual Return<int32_t> setSingleBufferMode(void *, bool) = 0;
	virtual Return<void> getCustomFormatFlags(int32_t, uint64_t, cb<int32_t, uint64_t>) = 0;
	G(getFd, int32_t) G(getWidth, int32_t) G(getHeight, int32_t) G(getOffset, uint64_t) G(getSize, uint64_t) G(getUnalignedWidth, int32_t) G(getUnalignedHeight, int32_t)
	G(getLayerCount, uint64_t) G(getId, uint64_t) G(getUsageFlags, uint64_t) G(getFormat, int32_t) G(getPrivateFlags, int32_t) G(getSurfaceMetadata, void *)
#undef G
	virtual Return<void> getFormatLayout(int32_t, uint64_t, int32_t, int32_t, int32_t, cb<uint64_t, const hidl_vec<Plane> &>) = 0;
};
}
namespace V1_1 {
struct IQtiMapperExtensions : V1_0::IQtiMapperExtensions {
	virtual Return<int32_t> getSurfaceMetadata_V1(void *, void *) = 0;
	static __attribute__((visibility("default"))) Return<sp<IQtiMapperExtensions>> castFrom(const sp<V1_0::IQtiMapperExtensions> &, bool);
};
}
}
namespace mapper { namespace V4_0 {
struct IQtiMapper : android::hardware::graphics::mapper::V4_0::IMapper {
	virtual Return<void> getMapperExtensions(cb<const sp<mapperextensions::V1_0::IQtiMapperExtensions> &>) = 0;
	static Return<sp<IQtiMapper>> castFrom(const sp<android::hardware::graphics::mapper::V4_0::IMapper> &, bool);
};
} }
} } } }
using Ext0 = vendor::qti::hardware::display::mapperextensions::V1_0::IQtiMapperExtensions;
using Ext = vendor::qti::hardware::display::mapperextensions::V1_1::IQtiMapperExtensions;
using Plane = vendor::qti::hardware::display::mapperextensions::Plane;
using Mapper = vendor::qti::hardware::display::mapper::V4_0::IQtiMapper;
static_assert(sizeof(Return<void>) == 0x28 && sizeof(Return<sp<Ext>>) == 0x30 && sizeof(cb<int32_t>) == 0x30, "和驱动里看到的一样大");

/* 假的 mapper.qti.so：每一项答一个认得出的数 */
static int buffer, bad_buffer;
static int32_t meta(const struct handle *h, struct type t, void *o, size_t n)
{
	uint64_t v = 0;
	size_t need = 4;

	CK(t.name && !strcmp(t.name, "QTI"));
	if ((const void *)h != &buffer)
		return -E_BAD_BUFFER;
	switch (t.value) {
	case Q_BUFFER_ID: v = 0x1122334455667788ull; need = 8; break;
	case Q_USAGE: v = 0x300; need = 8; break;
	case Q_RGB_ADDR: need = 8; break;
	case Q_ALLOCATION_SIZE: v = 0xfffff000u; break; /* 不许当成负数 */
	case Q_STRIDE: case Q_CUSTOM_STRIDE: v = 1472; break;
	case Q_ALIGNED_HEIGHT: case Q_CUSTOM_HEIGHT: v = 3168; break;
	case Q_FORMAT_ALLOCATED: v = 1; break;
	case Q_FD: v = 77; break;
	default: return -E_UNSUPPORTED;
	}
	CK(n == need);
	memcpy(o, &v, n);
	return (int32_t)need;
}
extern "C" int AIMapper_loadIMapper(struct mapper **o)
{
	static struct mapper m;

	m.version = 5, m.get_metadata = meta;
	*o = &m;
	return 0;
}

/* 返回值写进一块四周都填了记号的地方：多写、少写都看得出 */
template <class R, class F> static void call(int32_t want, F f)
{
	alignas(16) unsigned char b[sizeof(R) + 64];

	memset(b, 0x5a, sizeof(b));
	R *r = new (b + 16) R(f());
	CK(r->exception == 0 && r->error == 0 && r->message.empty() && !r->checked);
	if constexpr (sizeof(R) == 0x28 && !std::is_same_v<R, Return<void>>)
		CK(r->val == want);
	r->~R();
	for (size_t i = 0; i < sizeof(b); i++)
		CK(i - 16 < sizeof(R) || b[i] == 0x5a);
}

static sp<Ext> ext;
/* 一项：回调恰好来一次，错误和值都对 */
template <class T, class M> static void one(M m, int32_t want_err, T want, void *h)
{
	int n = 0;
	int32_t err = -99;
	T v{};

	call<Return<void>>(0, [&] { return (ext.p->*m)(h, [&](int32_t e, T x) { n++, err = e, v = x; }); });
	CK(n == 1 && err == want_err && v == want);
}

int main()
{
	using namespace android::hardware::graphics::mapper::V4_0;
	void *const h = &buffer;

	CK(vmshim_hidl == 0);
	for (int round = 0; round < 3; round++) { /* 每个 VkInstance 都来一遍 */
		sp<Mapper> m;
		int32_t state = -3;
		{
			sp<IMapper> none;
			alignas(16) unsigned char b[0x30 + 32];
			memset(b, 0x5a, sizeof(b));
			auto *r = new (b + 16) Return<sp<Mapper>>(Mapper::castFrom(none, false));
			CK(r->exception == 0 && r->message.empty() && r->val.p);
			for (size_t i = 0; i < sizeof(b); i++)
				CK(i - 16 < 0x30 || b[i] == 0x5a);
			if (!r->val.p)
				return 1;
			m.p = r->val.p, m.p->incStrong(&m);
			r->~Return<sp<Mapper>>();
		}
		call<Return<void>>(0, [&] {
			return m.p->getMapperExtensions([&](int32_t e, const sp<Ext0> &x) {
				const sp<Ext0> keep = x;
				auto r = Ext::castFrom(keep, false);
				CK(e == 0 && r.val.p && static_cast<Ext0 *>(r.val.p) == x.p);
				if (ext.p)
					ext.p->decStrong(&ext);
				ext.p = r.val.p, ext.p->incStrong(&ext);
				state = e;
			});
		});
		CK(state == 0 && ext.p && m.p->count() == 2 && ext.p->count() == 2); /* 我们永久的一个，加这里的一个 */
	}
	CK(android::objects == 2);
	CK(vmshim_hidl == 2);
	{
		auto r = Ext::castFrom(sp<Ext0>(), false);
		CK(!r.val.p);
	}

	one<int32_t>(&Ext::getWidth, 0, 1472, h);
	CK(vmshim_hidl == 3);
	one<int32_t>(&Ext::getFd, 0, 77, h);
	CK(vmshim_hidl == 4);
	one<int32_t>(&Ext::getHeight, 0, 3168, h);
	one<uint64_t>(&Ext::getSize, 0, 0xfffff000u, h);
	one<uint64_t>(&Ext::getOffset, 0, 0, h);
	one<uint64_t>(&Ext::getId, 0, 0x1122334455667788ull, h);
	one<uint64_t>(&Ext::getUsageFlags, 0, 0x300, h);
	one<int32_t>(&Ext::getFormat, 0, 1, h);
	one<int32_t>(&Ext::getPrivateFlags, 0, 0, h);
	one<bool>(&Ext::getInterlacedFlag, 0, false, h);
	one<void *>(&Ext::getRgbDataAddress, 0, nullptr, h);
	/* 坏句柄：错误照传，fd 是 -1，不是 0 */
	one<int32_t>(&Ext::getFd, E_BAD_BUFFER, -1, &bad_buffer);
	one<int32_t>(&Ext::getWidth, E_BAD_BUFFER, 0, &bad_buffer);
	one<uint64_t>(&Ext::getSize, E_BAD_BUFFER, 0, &bad_buffer);
	/* 不支持的：也来一次回调，值是空的 */
	one<bool>(&Ext::getMapSecureBufferFlag, E_UNSUPPORTED, false, h);
	one<int32_t>(&Ext::getColorSpace, E_UNSUPPORTED, 0, h);
	one<int32_t>(&Ext::getUnalignedWidth, E_UNSUPPORTED, 0, h);
	one<int32_t>(&Ext::getUnalignedHeight, E_UNSUPPORTED, 0, h);
	one<uint64_t>(&Ext::getLayerCount, E_UNSUPPORTED, 0, h);
	one<void *>(&Ext::getSurfaceMetadata, E_UNSUPPORTED, nullptr, h);

	int n = 0;
	auto vec = [&](int32_t e, const hidl_vec<Plane> &v) { n += e == E_UNSUPPORTED && !v.p && !v.n && !v.owns; };
	call<Return<void>>(0, [&] { return ext.p->getYuvPlaneInfo(h, vec); });
	call<Return<void>>(0, [&] { return ext.p->getFormatLayout(1, 0x300, 0, 1472, 3168, [&](int32_t e, uint64_t s, const hidl_vec<Plane> &v) { vec(e, v), n += !s; }); });
	call<Return<void>>(0, [&] { return ext.p->getCustomDimensions(h, [&](int32_t e, int32_t w, int32_t ht) { n += !e && w == 1472 && ht == 3168; }); });
	call<Return<void>>(0, [&] { return ext.p->calculateBufferAttributes(1, 2, 3, 4, [&](int32_t e, int32_t a, int32_t b, bool c) { n += e == E_UNSUPPORTED && !a && !b && !c; }); });
	call<Return<void>>(0, [&] { return ext.p->getCustomFormatFlags(1, 2, [&](int32_t e, int32_t a, uint64_t b) { n += e == E_UNSUPPORTED && !a && !b; }); });
	CK(n == 6);
	call<Return<int32_t>>(E_UNSUPPORTED, [&] { return ext.p->setSingleBufferMode(h, true); });
	call<Return<int32_t>>(E_UNSUPPORTED, [&] { return ext.p->getSurfaceMetadata_V1(h, &n); });
	call<Return<bool>>(0, [&] { return ext.p->isRemote(); });
	call<Return<void>>(0, [&] { return ext.p->unlinkToDeath(); });
	CK(ext.p->count() == 2);
	if (!failed)
		puts("hidl-test：全部通过");
	return failed;
}
