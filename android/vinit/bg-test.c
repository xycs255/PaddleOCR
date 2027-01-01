// 原版系统「后台只用一半的核」（vinit.c 的 bg_half）、「应用优先用核」（top_share）和安卓 10、11 的 Java 堆参数（old_props）。用法见 bg-test.sh。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
static int cpus = 8, mounts, binds;
static int bind_copy(const char *s, const char *d);
static int fake_mount(const char *s, const char *d, const char *t, unsigned long f, const void *x) { (void)t; (void)f; (void)x; return mounts++, binds ? bind_copy(s, d) : 0; }
#define mount fake_mount
#define ROM_NCPU cpus
#define NEWROOT "root"
#define CMDLINE_PATH "cmdline"
#define main vinit_main
#include "vinit.c"
#undef main

static char was[256 * 1024], now[256 * 1024];
static void put(const char *f, const char *s) { FILE *o = fopen(f, "w"); if (!o) _exit(9); fputs(s, o); fclose(o); }

// 绑上以后再读就是新的那份：两样一起用时看得出后一个有没有盖掉前一个
static int bind_copy(const char *s, const char *d) {
    static char b[256 * 1024];
    return slurp(s, b, sizeof b) > 0 ? (put(d, b), 0) : -1;
}

// share = 该写的份额；0 = 不写。fg = foreground 组该写的核；"" = 不写。两样都没有就一个字节都不动
static int top(const char *name, const char *cmd, int share, const char *fg) {
    put("cmdline", cmd);
    mounts = 0;
    unlink("root/debug_ramdisk/init-top.rc");
    top_share();
    char src[128], add[300];
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    slurp(src, was, sizeof was);
    int got = slurp("root/debug_ramdisk/init-top.rc", now, sizeof now) > 0;
    int k = snprintf(add, sizeof add, "\n# vinit 追加\n");
    if (share) k += snprintf(add + k, sizeof add - k, "\non boot\n    write /dev/cpuctl/top-app/cpu.shares %d\n", share);
    if (*fg) snprintf(add + k, sizeof add - k, "\non property:sys.boot_completed=1\n    write /dev/cpuset/foreground/cpus %s\n", fg);
    int ok = share || *fg ? got && mounts == 1 && !strncmp(now, was, strlen(was)) && !strcmp(now + strlen(was), add) : !got && !mounts;
    printf("  %s %s\n", ok ? "ok  " : "FAIL", name);
    return !ok;
}

// 画面线程：写不写、写成什么样。n 个核，want = 该写
static int fifo(const char *cmd, int n, int want) {
    char src[128];
    put("cmdline", cmd);
    cpus = n; mounts = 0;
    unlink("root/debug_ramdisk/init-fifo.rc");
    fifo_ui();
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    slurp(src, was, sizeof was);
    int got = slurp("root/debug_ramdisk/init-fifo.rc", now, sizeof now) > 0;
    int ok = want ? got && mounts == 1 && !strncmp(now, was, strlen(was)) && rc_has(now + strlen(was), "on init", "setprop sys.use_fifo_ui 1") : !got && !mounts;
    printf("  %s 画面线程 %s，%d 核\n", ok ? "ok  " : "FAIL", cmd, n);
    return !ok;
}

static int tops(int y, int f) {
    int bad = fifo("a=1 um_fifo_ui=1", 8, 1) + fifo("um_fifo_ui=1", 4, 1) + fifo("um_fifo_ui=1", 3, 0) + fifo("um_fifo_ui=0", 8, 0) + fifo("a=1", 8, 0);
    static const int N[] = { 3, 4, 5, 6, 10 };
    static const char *const FG[] = { "", "0-2", "0-3", "0-4", "0-7" };
    for (int i = 0; i < 5; i++) {
        char name[32];
        snprintf(name, sizeof name, "%d 核", N[i]);
        cpus = N[i];
        bad += top(name, "vm.topshare=4096", y ? 4096 : 0, f ? FG[i] : "");
    }
    cpus = 8;
    bad += top("份额 4096", "a=1 vm.topshare=4096", y ? 4096 : 0, f ? "0-5" : "");
    bad += top("份额 2048", "vm.topshare=2048", y ? 2048 : 0, f ? "0-5" : "");
    bad += top("份额 8192", "vm.topshare=8192", y ? 8192 : 0, f ? "0-5" : "");
    static const char *const NO[] = { "a=1", "vm.topshare=", "vm.topshare", "vm.topshare=0", "vm.topshare=1024", "vm.topshare=2047", "vm.topshare=8193",
        "vm.topshare=-4096", "vm.topshare=4096x", "vm.topshare=0x1000", "vm.topshare=+4096", "vm.topshare=99999999999999999999" };
    for (size_t i = 0; i < sizeof NO / sizeof *NO; i++) bad += top(NO[i], NO[i], 0, "");
    rom_on = 1;
    bad += top("厂商系统一样", "vm.topshare=4096", y ? 4096 : 0, f ? "0-5" : "");
    rom_on = 0;
    if (!y) return bad;
    // 和「后台只用一半的核」一起：两段都在
    put("cmdline", "vm.bg=1 vm.topshare=4096");
    cpus = 8; binds = 1;
    bg_half();
    top_share();
    binds = 0;
    char src[128];
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    slurp(src, now, sizeof now);
    int bg = strstr(now, "mkdir /dev/cpuset/background") != NULL;  // 有的假 init.rc 没有那一组
    int ok = !bg == !rc_has(now, "on boot", "write /dev/cpuset/background/cpus 0-3") && rc_has(now, "on boot", "write /dev/cpuctl/top-app/cpu.shares 4096");
    printf("  %s 和 vm.bg 一起\n", ok ? "ok  " : "FAIL");
    return bad + !ok;
}

// api init.rc cmdline 核数 期望（加上的几行；空 = 不动）
static int one(const char *name, const char *cmd, int n, const char *want) {
    put("cmdline", cmd);
    cpus = n; mounts = 0;
    unlink("root/debug_ramdisk/init-bg.rc");
    bg_half();
    char src[128], add[300] = "";
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    slurp(src, was, sizeof was);
    int got = slurp("root/debug_ramdisk/init-bg.rc", now, sizeof now) > 0, ok;
    if (*want) snprintf(add, sizeof add, "\n# vinit 追加\n\non boot\n    write /dev/cpuset/background/cpus %s\n    write /dev/cpuset/restricted/cpus %s\n", want, want);
    ok = *want ? got && mounts == 1 && !strncmp(now, was, strlen(was)) && !strcmp(now + strlen(was), add) : !got && !mounts;
    printf("  %s %s\n", ok ? "ok  " : "FAIL", name);
    return !ok;
}

int main(int argc, char **argv) {
    int bad = 0;
    if (argc > 1) old_api = atoi(argv[1]);
    const char *good = argc > 2 ? argv[2] : "yes";
    int y = !strcmp(good, "yes");
    if (argc > 3) return tops(!strcmp(argv[3], "yes"), argc > 4 && !strcmp(argv[4], "yes")) != 0;
    bad += one("8 核", "a=1 vm.bg=1", 8, y ? "0-3" : "");
    bad += one("5 核", "vm.bg=1", 5, y ? "0-1" : "");
    bad += one("3 核不收", "vm.bg=1", 3, "");
    bad += one("没写（安全模式）不收", "a=1", 8, "");
    bad += one("自己写了 0", "vm.bg=0", 8, "");
    rom_on = 1;
    bad += one("厂商系统不归这里管", "vm.bg=1", 8, "");
    rom_on = 0;
    char out[512];
    int api = old_api;
    for (old_api = 29; old_api <= 31; old_api++) {
        put("cmdline", "androidboot.opengles.version=196608 androidboot.dalvik.vm.heapsize=512m");
        out[old_props(out, sizeof out, 0)] = 0;
        int has = strstr(out, "ro.kernel.qemu.dalvik.vm.heapsize=512m\n") != NULL;
        put("cmdline", "androidboot.opengles.version=196608");
        out[old_props(out, sizeof out, 0)] = 0;
        int same = !strcmp(out, old_api < 31 ? "ro.kernel.qemu.gles=1\nro.kernel.qemu.opengles.version=196608\n" : "");
        printf("  %s API %d 的堆参数\n", has == (old_api < 31) && same ? "ok  " : "FAIL", old_api);
        bad += !(has == (old_api < 31) && same);
    }
    old_api = api;
    return bad != 0;
}
