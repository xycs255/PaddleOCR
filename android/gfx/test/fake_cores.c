// 预加载（LD_PRELOAD）：让程序以为有 FAKE_CORES 个核。不到 5 个核时 gfxstream 一次只让一个渲染线程跑，手机上是一起跑的，两种都要测
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdlib.h>
#include <unistd.h>

long sysconf(int name) {
    static long (*real)(int);
    const char* n = getenv("FAKE_CORES");
    if (n && (name == _SC_NPROCESSORS_ONLN || name == _SC_NPROCESSORS_CONF)) return atoi(n);
    if (!real) real = (long (*)(int))dlsym(RTLD_NEXT, "sysconf");
    return real(name);
}
