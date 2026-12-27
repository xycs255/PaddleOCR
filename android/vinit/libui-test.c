// libui_patch() 的离线测试，见 libui-test.sh
#define main vinit_main
#include "vinit.c"
#include <sys/mman.h>
#undef main
static int bad;
#define CHECK(c, ...) do { if (c) printf("  ok   "); else { bad++; printf("失败 "); } printf(__VA_ARGS__); printf("\n"); } while (0)
static unsigned char *get(const char *p, size_t *n) {
    static unsigned char *b; b = malloc(8 << 20);
    ssize_t r = slurp(p, (char *)b, 8 << 20);
    *n = r < 0 ? 0 : r;
    return b;
}
static int diff(const unsigned char *a, const unsigned char *b, size_t n, size_t *at) {
    int k = 0;
    for (size_t i = 0; i + 4 <= n; i += 4) if (memcmp(a + i, b + i, 4)) { if (k < 4) at[k] = i; k++; }
    return k;
}
#define LIB NEWROOT LIBUI
#define HW NEWROOT "/vendor/lib64/hw/"
static void touch(const char *p) { close(open(p, O_CREAT | O_WRONLY, 0644)); }
int main(int argc, char **argv) {  // libui-test <17 的 libui> [没有这个判断的 libui…]
    size_t n, m, at[4];
    int want;
    unsigned char *a = get(argv[1], &n), *c;
    #define PUT(p, d, l) do { unlink(p); write_file(p, d, l); chmod(p, 0644); } while (0)
    #define SAME(what) do { c = get(LIB, &m); CHECK(libui_patch() == 0 && m == n && !memcmp(c, get(LIB, &m), n), "不动：%s", what); } while (0)
    PUT(LIB, a, n);
    SAME("vendor 里没有 mapper");
    touch(HW "android.hardware.graphics.mapper@3.0-impl-ranchu.so");
    touch(HW "android.hardware.graphics.mapper@4.0-impl.so");
    SAME("vendor 有 gralloc 4"); unlink(HW "android.hardware.graphics.mapper@4.0-impl.so");
    touch(HW "mapper.ranchu.so");
    SAME("vendor 有 gralloc 5"); unlink(HW "mapper.ranchu.so");

    c = malloc(n); memcpy(c, a, n);
    CHECK((want = libui_fix(c, n)) >= 2 && want <= 4 && diff(a, c, n, at) == want, "17 的 libui 改 %d 条，别的没动", want);
    CHECK(libui_fix(c, n) == 0, "改过的不再认");
    memcpy(c, a, n); memcpy(c + 0x1000, a + at[0] - 8, 16);  // 搬了地方，bl 的目标就不是那个函数了
    #define KEPT(what) do { unsigned char *k = malloc(n); memcpy(k, c, n); CHECK(libui_fix(c, n) == -1 && !memcmp(k, c, n), "不动：%s", what); free(k); } while (0)
    KEPT("调的是别的函数");
    for (int k = 0; k < want; k++) {  // 每一处都试：只弄坏第一处时，QPR1、QPR2 还有「一个构造函数都没有」那条挡着，看不出这条查没查
        memcpy(c, a, n); memset(c + at[k] + 4, 0, 4);
        KEPT("跳转后面不认识");
    }
    for (size_t k = 0; k < 20; k++) libui_fix(c, k);  // 短文件不越界（ASan 看着）
    for (int i = 2; i < argc; i++) {
        size_t k; unsigned char *o = get(argv[i], &k);
        CHECK(k > 100000 && libui_fix(o, k) == 0, "没有这个判断：%s", argv[i]);
    }

    PUT(NEWROOT "/system/etc/init/hw/init.rc", "on init\n    x\n", 14);
    CHECK(libui_patch() == 1, "打上");
    c = get(LIB, &m);
    CHECK(m == n && diff(a, c, n, at) == want, "绑定后读到的是改好的");
    struct stat st; stat(LIB, &st);
    CHECK((st.st_mode & 07777) == 0644 && access(NEWROOT "/debug_ramdisk/libui", F_OK) < 0, "权限不变，临时目录摘掉了");
    void *x = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, open(LIB, O_RDONLY), 0);
    CHECK(x != MAP_FAILED, "能按可执行映射");
    c = get(NEWROOT "/system/etc/init/hw/init.rc", &m); c[m] = 0;
    CHECK(!strncmp((char *)c, "on init\n    x\n", 14) && strstr((char *)c, "\non early-init\n    restorecon " LIBUI "\n"), "init.rc 末尾加了恢复标签");
    write_file(NEWROOT "/out.so", get(LIB, &m), n);
    printf(bad ? "有 %d 项失败\n" : "全部通过\n", bad);
    return !!bad;
}
