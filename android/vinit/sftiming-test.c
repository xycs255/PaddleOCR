// 给合成服务多留一个周期（sftiming.h）的离线测试，见 sftiming-test.sh。新根由脚本摆在 /mnt。
// 用法：sftiming-test run     照原样跑：厂商系统先照计划挂好，再 setup_root()，把几份 build.prop 和日志抄到 /dev/x/out，由脚本来比
//       sftiming-test fuzz    名字、周期、程序里的名字：随机的，和另一种写法对照
#define _GNU_SOURCE
#include <fcntl.h>
#include <fnmatch.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/utsname.h>
#include <unistd.h>

#define pause() (fflush(stdout), _exit(7))   // die()
static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14-vm");
    return 0;
}
#define uname fake_uname
#define NEWROOT "/mnt"
#define X "/dev/x"
#define CMDLINE_PATH X "/cmdline"
#define ID_PROPS X "/id"
#define ROM_PLAN X "/plan"
#define ROM_DISK X "/disk"
#define ROM_DIR X "/dir"
#define ROM_SYSRQ "/proc/version"
#define ROM_NCPU 8
#define DMA_HEAP X
#define ION_DEV X
#define ION_SWITCH X "/ion"
#define BINDER_FS "tmpfs"
#define SDCARD_BIN X "/sdcard"
#define main vinit_main
#ifndef VINIT
#define VINIT "vinit.c"
#endif
#include VINIT
#undef main

static void copy(const char *from, const char *to) {
    static char b[1 << 20];
    char d[100], p[32];
    int root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC), f = rom_file(root, from);
    ssize_t n = f < 0 ? -1 : slurp(rom_fd(f, p), b, sizeof b);
    if (n < 0) return;
    snprintf(d, sizeof d, X "/out/%s", to);
    if (write_file(d, b, n) < 0) _exit(8);
}

#ifndef BASE
static unsigned long long seed = 88172645463325252ULL;
static unsigned rnd(unsigned n) { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return (seed >> 11) % n; }

// 不能有的，照要求里的写法抄成通配符；和 sft_clash() 各写各的
static const char *const DENY[] = { "ro.surface_flinger.vsync_event_phase_offset_ns", "ro.surface_flinger.vsync_sf_event_phase_offset_ns",
    "debug.sf.*phase_offset*_ns", "debug.sf.*.duration", "debug.sf.*.duration.experimental", "debug.sf.use_phase_offsets_as_durations" };
static int deny(const char *k) {
    for (size_t i = 0; i < sizeof DENY / sizeof *DENY; i++) if (!fnmatch(DENY[i], k, 0)) return 1;
    return 0;
}
static int fuzz(void) {
    static const char *const W[] = { "debug.sf.", "debug.", "ro.surface_flinger.", "early", "late", "_", ".", "sf", "app", "vsync_event_", "vsync_sf_event_", "phase_offset", "_ns", ".duration",
        ".experimental", "phase_offsets", "use_phase_offsets_as_durations", "s", "high_fps_" };
    int hit = 0, known = 0;
    for (int i = 0; i < 400000; i++) {
        char k[300] = "", text[700];
        if (rnd(3)) strcat(k, W[rnd(3)]);
        for (int j = rnd(5); j > 0; j--) strcat(k, W[rnd(sizeof W / sizeof *W)]);
        int want = deny(k);
        if (sft_clash(k, strlen(k)) != want) { printf("FAIL 名字 %s：应该是 %d\n", k, want); return 1; }
        // 放进一份文件里：前后的空白、注释、没有等号的行、末尾没有换行
        static const char *const FORM[] = { "a=b\n%s=1\n", "%s=", "  \t%s \t = x\r\nz=1", "# %s=1\n", "%s\n", "x=%s=1\n", "\r\n\n%s=1" };
        int f = rnd(7);
        snprintf(text, sizeof text, FORM[f], k);
        want = want && f != 3 && f != 4 && f != 5;
        if ((sft_text(-1, "t", text, 0) < 0) != want) { printf("FAIL 写法 %d %s：应该是 %d\n", f, k, want); return 1; }
        hit += want;
    }
    // 程序：七个名字随机放，常落在两块交界的地方，有时少一个、有时后面多几个字
    static const char *const N[] = { "debug.sf.use_phase_offsets_as_durations", "debug.sf.late.sf.duration", "debug.sf.early.sf.duration", "debug.sf.earlyGl.sf.duration",
        "debug.sf.late.app.duration", "debug.sf.early.app.duration", "debug.sf.earlyGl.app.duration" };
    static char b[400000];
    int root = open("/", O_PATH | O_DIRECTORY | O_CLOEXEC);
    char dir[] = "/tmp/sft-XXXXXX", bin[300];
    if (!mkdtemp(dir)) return 1;
    close(root);
    root = open(dir, O_PATH | O_DIRECTORY | O_CLOEXEC);
    snprintf(bin, sizeof bin, "%s/system", dir), mkdir(bin, 0755);
    snprintf(bin, sizeof bin, "%s/system/bin", dir), mkdir(bin, 0755);
    snprintf(bin, sizeof bin, "%s" SFT_BIN, dir);
    int bad = 0;
    for (int i = 0; i < 400 && !bad; i++) {
        size_t n = 200000 + rnd(200000), at = 0;
        for (size_t j = 0; j < n; j++) b[j] = "\0debug.sf"[rnd(9)];
        b[n - 1] = 0;
        int skip = rnd(3) ? -1 : (int)rnd(7), all = 1;
        for (int j = 0; j < 7; j++) {
            size_t edge = 65600 + rnd(3) * 65537;   // sft_known() 每块读到这里
            at = rnd(2) ? edge - rnd(60) : rnd(n - 100);
            if (at + 60 > n) at = n - 60;
            if (j != skip) strcpy(b + at, N[j]);
            else if (rnd(2)) sprintf(b + at, "%s.x", N[j]);
        }
        for (int j = 0; j < 7; j++) all &= memmem(b, n, N[j], strlen(N[j]) + 1) != NULL;   // 后放的会盖掉先放的：以整个来看为准
        if (write_file(bin, b, n) < 0) return 1;
        bad = (sft_known(root) == 0) != all;
        if (bad) printf("FAIL 程序 第 %d 个：应该是 %d（%s）\n", i, all, sft_why);
        known += all;
    }
    if (!bad && (truncate(bin, 0) || sft_known(root) == 0)) bad = 1, printf("FAIL 空的程序\n");
    unlink(bin);
    if (!bad && sft_known(root) == 0) bad = 1, printf("FAIL 没有程序\n");
    char rm[340];
    snprintf(rm, sizeof rm, "rm -r %s", dir);
    if (bad || system(rm)) return 1;
    if (hit < 2000 || known < 40 || known > 360) { printf("FAIL 随机得太偏：%d %d\n", hit, known); return 1; }
    printf("随机 40 万个名字（%d 个不能有）、400 份程序（%d 份齐全）：和另一种写法一样\n", hit, known);
    return 0;
}
#else
static int fuzz(void) { return 1; }
#endif

int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "fuzz")) return fuzz();
    rom_load();
    if (rom_on) {
        char *none[] = { NULL };
        rom_run(none, 0);
        if (!access(X "/company-disk", F_OK)) rom[rom_n++] = (struct rom_line){ "disk", { "my_company", COMPANY } };   // 脚本已经挂好了
    }
    setup_root(0);
    fflush(stdout);
    copy("/system/build.prop", "system");
    copy("/vendor/build.prop", "vendor");
    copy("/my_company/build.prop", "company");
    copy("/mnt/vendor/my_company/build.prop", "company2");
    copy("/product/etc/build.prop", "product");
    return 0;
}
