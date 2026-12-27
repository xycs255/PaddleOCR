// 原版系统「后台只用一半的核」（vinit.c 的 bg_half）和安卓 10、11 的 Java 堆参数（old_props）。用法见 bg-test.sh。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
static int cpus = 8, mounts;
static int fake_mount(const char *s, const char *d, const char *t, unsigned long f, const void *x) { (void)s; (void)d; (void)t; (void)f; (void)x; return mounts++, 0; }
#define mount fake_mount
#define ROM_NCPU cpus
#define NEWROOT "root"
#define CMDLINE_PATH "cmdline"
#define main vinit_main
#include "vinit.c"
#undef main

static char was[256 * 1024], now[256 * 1024];
static void put(const char *f, const char *s) { FILE *o = fopen(f, "w"); if (!o) _exit(9); fputs(s, o); fclose(o); }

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
