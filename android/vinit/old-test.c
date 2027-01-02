// 安卓 10–13 官方模拟器镜像：把真实的 system / vendor 挂到 /mnt（见 old-test.sh），跑 vinit.c 的 setup_root，检查改过的文件。
// 拿 14 的镜像来跑时检查「没有当成旧版」。不启动虚拟机。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/statfs.h>
#include <sys/utsname.h>

static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14");
    return 0;
}
#define uname fake_uname
#define CMDLINE_PATH "/tmp/cmdline"
#define SDCARD_BIN "/tmp/sdcard-fuse"
#define DMA_HEAP "/tmp/dma_heap"
#define ION_DEV "/tmp/ion"
#define ION_SWITCH "/tmp/um_ion"
#define BINDER_FS "tmpfs"   // 主机的内核多半没有 binderfs：只看挂了没有、链接对不对
#define main vinit_main
#include "vinit.c"
#undef main

static int fails;
#define CHECK(cond, ...) do { \
        int ok_ = !!(cond); \
        printf("  %s %s", ok_ ? "ok  " : "FAIL", #cond); \
        if (!ok_) { printf("  "); printf(__VA_ARGS__); fails++; } \
        printf("\n"); \
    } while (0)

static char big[8][300 * 1024];
static int turn;
static const char *cat(const char *path) {
    char p[256];
    char *b = big[turn++ % 8];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    if (slurp(p, b, sizeof big[0]) < 0) b[0] = 0;
    return b;
}

static int disabled(const char *rc, const char *name) {
    char key[128];
    snprintf(key, sizeof key, "service %s ", name);
    const char *p = strstr(cat(rc), key), *e = p ? strchr(p, '\n') : NULL;
    return e && !strncmp(e, "\n    disabled  # vinit", 22);
}

// vendor 声明过的相机功能，一个都不能漏
static int camera_left(void) {
    char text[32 * 1024] = "", dir[] = NEWROOT "/vendor/etc/permissions";
    const char *off = NULL;
    int left = 0;
    DIR *d = opendir(dir);
    for (struct dirent *e; d && (e = readdir(d));) {
        char p[400];
        snprintf(p, sizeof p, "/vendor/etc/permissions/%s", e->d_name);
        const char *s = cat(p);
        if (strstr(s, "<unavailable-feature name=\"android.hardware.camera\" />")) { snprintf(text, sizeof text, "%s", s); off = text; }
    }
    if (!off) return -1;
    rewinddir(d);
    for (struct dirent *e; (e = readdir(d));) {
        char p[400], want[256];
        snprintf(p, sizeof p, "/vendor/etc/permissions/%s", e->d_name);
        for (const char *q = cat(p); (q = strstr(q, "<feature name=\"android.hardware.camera")); q++) {
            const char *n = q + strlen("<feature name=\"");
            snprintf(want, sizeof want, "<unavailable-feature name=\"%.*s\"", (int)strcspn(n, "\""), n);
            if (!strstr(off, want)) { printf("    漏了 %s\n", want); left++; }
        }
    }
    closedir(d);
    return left;
}

// 真镜像的 init 里有没有这个字符串
static int in_init(const char *s) {
    static char *b;
    static size_t n;
    if (!b) {
        FILE *f = fopen(NEWROOT "/system/bin/init", "r");
        if (!f || !(b = malloc(16 << 20))) return -1;
        n = fread(b, 1, 16 << 20, f);
        fclose(f);
    }
    return memmem(b, n, s, strlen(s) + 1) != NULL;
}

// 开机要用的设备：binder（11 起 init.rc 自己挂 binderfs，10 要我们挂）、loop（apexd 等不起 ueventd）
static void check_dev(int api, const char *rc) {
    static const char *const B[] = { "binder", "hwbinder", "vndbinder" };
    int own = strstr(rc, "\n    mount binder binder /dev/binderfs") != NULL, links = 0, loops = 0;
    char p[96], want[96], got[96];
    struct stat st;
    struct statfs sf;
    for (int i = 0; i < 3; i++) {
        snprintf(p, sizeof p, NEWROOT "/dev/%s", B[i]);
        snprintf(want, sizeof want, "/dev/binderfs/%s", B[i]);
        ssize_t n = readlink(p, got, sizeof got - 1);
        got[n > 0 ? n : 0] = 0;
        links += !strcmp(got, want);
    }
    int mounted = !statfs(NEWROOT "/dev/binderfs", &sf) && sf.f_type == 0x01021994;
    CHECK(own ? !links && access(NEWROOT "/dev/binderfs", F_OK) : links == 3 && mounted, "init.rc 自己挂 %d，链接 %d 个，挂了 %d", own, links, mounted);
    CHECK(own == (api != 29), "init.rc 自己挂 binderfs：%d", own);
    for (int i = 0; i < 8; i++) {
        snprintf(p, sizeof p, NEWROOT "/dev/block/loop%d", i);
        loops += !stat(p, &st) && S_ISBLK(st.st_mode) && st.st_rdev == makedev(7, i);
    }
    CHECK(loops == (api < 34 ? 8 : 0), "loop 设备 %d 个", loops);
}

// 内核的开关：一个写着 0 的文件，看 vinit 往里写了什么
static void ion_reset(void) {
    int fd = open(ION_SWITCH, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0 || write(fd, "0", 1) != 1) die(ION_SWITCH);
    close(fd);
}
static int ion_is(const char *want) {
    char b[8];
    return slurp(ION_SWITCH, b, sizeof b) == (int)strlen(want) && !strcmp(b, want);
}

int main(int argc, char **argv) {
    int api = argc > 1 ? atoi(argv[1]) : 0, etc0 = 0, etc1 = 0;
    DIR *d = opendir(NEWROOT "/vendor/etc");
    while (d && readdir(d)) etc0++;
    if (d) closedir(d);
    if (mount("tmpfs", NEWROOT "/dev", "tmpfs", 0, NULL) || mkdir(NEWROOT "/dev/block", 0755)) die("测试用的 /dev");
    umask(022);   // 内核给 1 号进程的就是这个
    char_nodes();
    ion_reset();
    close(open(ION_DEV, O_WRONLY | O_CREAT | O_CLOEXEC, 0600));
    setup_root(0);
    printf("== 检查（API %d）\n", api);
    static const struct { const char *path; int mode, min; } N[] = {
        { "/dev/null", 0666, 3 }, { "/dev/random", 0666, 8 }, { "/dev/urandom", 0666, 9 }, { "/dev/ptmx", 0666, 2 },
        { "/dev/hvc1", 0666, 3 }, { "/dev/kmsg", 0600, 11 },
    };
    for (size_t i = 0; i < sizeof N / sizeof N[0]; i++) {
        char p[64];
        struct stat st = { 0 };
        snprintf(p, sizeof p, NEWROOT "%s", N[i].path);
        CHECK(!stat(p, &st) && S_ISCHR(st.st_mode) && (int)(st.st_mode & 0777) == N[i].mode && (int)minor(st.st_rdev) == N[i].min,
              "%s 是 %o", N[i].path, st.st_mode & 0777);
    }
    CHECK(umask(0) == 0, "umask 要传给第二阶段");
    CHECK(old_api == (api < 34 ? api : 0), "%d", old_api);
    CHECK(prop_sdk("a=1\nx.ro.vendor.build.version.sdk=30\nro.vendor.build.version.sdk=33\n") == 33 && !prop_sdk("sdk=1"), "认版本");
    CHECK(!old_api_of(0) && !old_api_of(28) && old_api_of(29) == 29 && old_api_of(33) == 33 && !old_api_of(34) && !old_api_of(37), "范围");
    const char *fstab = cat("/vendor/etc/fstab.ranchu");
    CHECK(strstr(fstab, "/dev/block/by-name/userdata /data ext4") && !strstr(fstab, "super") && !!strstr(fstab, "latemount") == (api > 30), "%s", fstab);
    const char *props = cat("/system/build.prop"), *vprops = cat("/vendor/build.prop");
    CHECK(strstr(props, "\nsys.use_memfd=true\n") && strstr(props, "\nqemu.hw.mainkeys=0\n") && strstr(vprops, "\nqemu.hw.mainkeys=0\n"), "属性没加上");
    CHECK(ion_is(api <= 30 ? "1" : "0"), "只有 10、11 打开 /dev/ion");
    CHECK(!!strstr(props, "\ndebug.stagefright.c2-poolmask=786432\n") == (api > 30 && api < 34), "编解码器的缓冲：这里有 ion，没有 dma_heap");
    CHECK(!!strstr(props, "\nro.kernel.qemu.opengles.version=196608\n") == (api <= 30) && !strstr(props, "\nro.kernel.qemu=1"), "GLES 版本");
    const char *rc = cat(api == 29 ? "/init.rc" : "/system/etc/init/hw/init.rc");
    CHECK(strstr(rc, "setprop sys.use_memfd true") && !strstr(rc, "setprop sys.use_memfd false"), "memfd");
    CHECK(strstr(rc, "\n    start vm-console\n") && strstr(rc, "\nservice vm-console /system/bin/sh\n") && !strstr(rc, "start console") && !strstr(rc, "service console"), "控制台");
    check_dev(api, rc);
    unsetenv("INIT_STARTED_AT");
    old_env();
    const char *at = getenv("INIT_STARTED_AT");
    CHECK(!at == !in_init("INIT_STARTED_AT") && !at == (api != 29), "%s", at ? at : "没设");
    CHECK(!at || (strspn(at, "0123456789") == strlen(at) && atoll(at) > 0), "%s", at);
    // 12 起只看 dma_heap，11 只看 ion：各自的那个没有才改
    char mask[64] = "";
    int was = old_api, heap = open(DMA_HEAP, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    close(heap);
    old_api = 31;
    CHECK(heap >= 0 && old_codec(mask, sizeof mask, 0) == 0, "%s", mask);
    old_api = 30;
    CHECK(old_codec(mask, sizeof mask, 0) == 0, "%s", mask);
    unlink(ION_DEV);
    CHECK(old_codec(mask, sizeof mask, 0) == strlen("debug.stagefright.c2-poolmask=786432\n"), "%s", mask);
    // 命令行里自己写了的不去动；内核没有这个开关时照常往下走
    FILE *cl = fopen(CMDLINE_PATH, "a");
    ion_reset();
    CHECK(cl && fputs(" um_ion=0", cl) >= 0 && !fclose(cl) && (old_ion(), ion_is("0")), "um_ion=0");
    CHECK((cl = fopen(CMDLINE_PATH, "w")) && !fclose(cl) && (old_ion(), ion_is("1")), "没写 um_ion");
    unlink(ION_SWITCH);
    CHECK((old_ion(), access(ION_SWITCH, F_OK) < 0), "没有开关");
    old_api = was;
    CHECK(disabled("/vendor/etc/init/hw/init.ranchu.rc", "goldfish-logcat"), "logcat 没停");
    CHECK(strstr(cat("/vendor/etc/seccomp_policy/mediaextractor.policy"), "memfd_create: 1"), "解析服务的沙箱");
    CHECK(camera_left() == 0, "相机功能");
    CHECK(strstr(cat("/vendor/etc/permissions/android.hardware.fingerprint.xml"), "unavailable-feature"), "指纹功能");
    // 命令行里有 vm.rom.bt=1：安卓 10–13 的底座照样不留蓝牙（以太网那份见下面，两行都还在），14 的才留
    CHECK(rom_keeps_bt() == (api >= 34) && !!strstr(cat(init_rc()), "vm-btoff") == (api >= 34), "蓝牙");
    CHECK(api == 29 || !strstr(cat("/vendor/etc/permissions/android.hardware.bluetooth.xml"), "unavailable-feature") == (api >= 34), "蓝牙功能");
    CHECK(!strstr(cat(api == 29 ? "/vendor/etc/permissions/android.hardware.wifi.direct.xml" : "/vendor/etc/permissions/android.hardware.bluetooth_le.xml"), "unavailable-feature") == (api >= 34), "蓝牙 LE 功能");
    if (api < 34) {
        int seen = 0, on = 0;
        static char hw[300 * 1024];
        snprintf(hw, sizeof hw, "%s", cat("/vendor/etc/init/hw/init.ranchu.rc"));
        d = opendir(NEWROOT "/vendor/etc/init");
        for (struct dirent *e; d && (e = readdir(d));) {
            char p[400];
            snprintf(p, sizeof p, "/vendor/etc/init/%s", e->d_name);
            const char *s = cat(p);
            for (const char *q = s; (q = strstr(q, "service ")); q++) {
                char name[128];
                if ((q != s && q[-1] != '\n') || sscanf(q, "service %127s", name) != 1) continue;
                if (!strstr(name, "camera") && !strstr(name, "ril-daemon") && !strstr(name, "fps_hal")) continue;
                seen++;
                if (!disabled(p, name)) { printf("    还开着：%s（%s）\n", name, p); on++; }
            }
        }
        if (d) closedir(d);
        CHECK(seen >= 3 && !on, "看到 %d 个，%d 个没停", seen, on);
        CHECK(!strstr(hw, "service bt_vhci_forwarder ") || disabled("/vendor/etc/init/hw/init.ranchu.rc", "bt_vhci_forwarder"), "蓝牙转发没停");
        CHECK(api > 30 || (!strstr(hw, "\n    start ranchu-net\n") && strstr(hw, "service ranchu-net ")), "eth0 的 DHCP 还会起");
        const char *m = cat(api == 29 ? "/vendor/manifest.xml" : "/vendor/etc/vintf/manifest.xml");
        CHECK(m[0] && !strstr(m, "android.hardware.radio<") && !strstr(m, "android.hardware.camera.provider<") && strstr(m, "</manifest>"), "清单");
        CHECK(strstr(m, "android.hardware.graphics.composer<") || api != 29, "删多了");
        int level = manifest_kernel_level(m);
        char p[96], want[96];
        CHECK(level == (api == 29 ? 3 : 5), "内核等级 %d", level);
        snprintf(p, sizeof p, "/system/etc/vintf/compatibility_matrix.%d.xml", level);
        snprintf(want, sizeof want, "<kernel version=\"7.2.0\" level=\"%d\"/>", level);
        CHECK(strstr(cat(p), want), "框架矩阵 %s", p);
        const char *bt = cat(api == 29 ? "/vendor/etc/permissions/android.hardware.wifi.direct.xml" : "/vendor/etc/permissions/android.hardware.bluetooth_le.xml");
        CHECK(strstr(bt, "<feature name=\"android.hardware.ethernet\"") && strstr(bt, "usb.accessory"), "以太网和 USB");
        CHECK(!strcmp(cat("/system/bin/sdcard"), "FUSE\n") == (api == 29), "/system/bin/sdcard");
        struct statfs sf;
        CHECK(!statfs(NEWROOT "/apex", &sf) && (sf.f_type == 0x01021994) == (api == 29), "/apex");
    }
    d = opendir(NEWROOT "/vendor/etc");
    while (d && readdir(d)) etc1++;
    if (d) closedir(d);
    CHECK(etc1 - etc0 == (api == 30), "/vendor/etc 从 %d 项变成 %d 项", etc0, etc1);
    printf(fails ? "\n失败 %d 项\n" : "\n全部通过\n", fails);
    return fails ? 1 : 0;
}
