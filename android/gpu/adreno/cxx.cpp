// libvmqcxx.so：高通驱动要、客户机 vendor 那份（VNDK 34 的）libc++ 里没有的十几个符号。新的 libc++ 把它们放进库里，旧的让每个程序自己带一份。
// 导出哪些见 cxx.map。带 DF_1_GLOBAL，同一个命名空间里后加载的库都先看它，所以只许导出缺的。
#include <__config_site>
#undef _LIBCPP_ABI_NAMESPACE
#define _LIBCPP_ABI_NAMESPACE __1 /* 系统的 libc++ 用的名字空间；NDK 的是 __ndk1 */

#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>

namespace std {
inline namespace __1 {
template class __attribute__((visibility("default"))) basic_stringbuf<char>;
template class __attribute__((visibility("default"))) basic_istringstream<char>;
template class __attribute__((visibility("default"))) basic_ostringstream<char>;
template class __attribute__((visibility("default"))) basic_stringstream<char>;
template class __attribute__((visibility("default"))) basic_filebuf<char>;
template class __attribute__((visibility("default"))) basic_ofstream<char>;
}
}

extern "C" __attribute__((visibility("default"))) void vm_verbose_abort(const char *f, ...) __asm__("_ZNSt3__122__libcpp_verbose_abortEPKcz");
void vm_verbose_abort(const char *f, ...)
{
	va_list a;
	va_start(a, f);
	vfprintf(stderr, f, a);
	va_end(a);
	abort();
}
