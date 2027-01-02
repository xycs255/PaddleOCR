// 厂商整套系统的挂载计划（rom.h）的离线测试：整个 vinit 的 main() 从头跑到交给 init 那一步，磁盘是现做的小镜像（见 rom-test.sh）。
// 用法：rom-test <哪一种>          最后一步 exec init 换成 t_exec()，在新根里检查
//       rom-test bad               一份份写坏的计划，都要在挂任何分区之前停下
// 带 -DBASE 编译时包含的是去掉 rom 那几行的 vinit.c，只跑 plain（没有计划）来对照。
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/sysmacros.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>

#define NEWROOT "/mnt"
#define R "/dev/r"             // 相当于 initramfs：/dev 是测试自己的 tmpfs
#define CMDLINE_PATH R "/cmdline"
#define ROM_PLAN R "/plan"
#define ROM_DISK R "/disk"
#define ROM_DIR R "/dir"
#define BPF_DIR R "/bpf"
#define ROM_GIVE R "/give"
#define ROM_GIVEN R "/given"
#define ROM_NCPU t_ncpu()
#define QPERF_SHIM R "/vmqperf.so"
#define VIB_PROG R "/vmvib"
#define ROM_SYSRQ "/proc/version"   // 云上的内核没有 /proc/sysrq-trigger，拿一个一定有的代替

static const char *which = "";
static char outer[256 * 1024];   // 切换根目录之前的挂载表：临时的收掉没有，有没有挂到新根外面去

#define FP_XML "/vendor/etc/permissions/android.hardware.fingerprint.xml"
static int t_ncpu(void);   // 几个核：命令行里的 test.ncpu
#ifdef BASE   // rom.h 里的
static const char HIDL_LIST[] = "";
#endif
static void readall(const char *path, char *b, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    size_t n = 0;
    for (ssize_t r; fd >= 0 && n < cap - 1 && (r = read(fd, b + n, cap - 1 - n)) > 0;) n += r;
    b[n] = 0;
    if (fd >= 0) close(fd);
}

// 真的挂，除了：devtmpfs 会露出主机的设备（/dev/kmsg 会写进主机的内核日志）；要它失败的那一次
static int t_mount(const char *src, const char *dst, const char *type, unsigned long flags, const void *data) {
    static int inside, binds;
    if (type && !strcmp(type, "devtmpfs")) return 0;
    if (type && !strcmp(type, "selinuxfs")) { errno = ENODEV; return -1; }
    if (dst && !strcmp(dst, ROM_DIR) && type) inside = 1, binds = 0;
    if (inside && flags & MS_BIND && ++binds == 2 && !strcmp(which, "fail-bind")) { errno = EIO; return -1; }
    char to[300];
    ssize_t len = !strcmp(which, "perf-fail") && flags & MS_BIND ? readlink(dst, to, sizeof to - 1) : -1;
    if (len > 0 && (to[len] = 0, strstr(to, "/libcompiler_rt.so"))) { errno = EIO; return -1; }
    if (flags & MS_MOVE && !strcmp(src, ROM_DIR)) {
        inside = 0;
        if (!strcmp(which, "fail-move")) { errno = EPERM; return -1; }
    }
    return mount(src, dst, type, flags, data);
}

// main() 做完了，正要丢掉外面的 /proc 和 /dev
static int t_umount2(const char *path, int flags) {
    if (!strcmp(path, "/proc")) readall("/proc/self/mountinfo", outer, sizeof outer);
    return umount2(path, flags);
}

static int t_mknod(const char *path, mode_t mode, dev_t dev) { return dev == makedev(1, 11) ? 0 : mknod(path, mode, dev); }   // 没有 kmsg，日志就都在标准输出

// /proc/cmdline 的权限是整台主机共用的一份，只记下来
static int cmdline_mode;
static int t_chmod(const char *path, mode_t mode) {
    if (strcmp(path, NEWROOT "/proc/cmdline")) return chmod(path, mode);
    cmdline_mode = mode;
    return 0;
}

static int t_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14");
    return 0;
}

// die() 停在这里。3 = 什么分区都还没挂，4 = 已经挂了
static int t_pause(void) {
    static char mi[256 * 1024];
    fflush(stdout);
    readall("/proc/self/mountinfo", mi, sizeof mi);
    umount2("/proc", MNT_DETACH);
    _exit(strstr(mi, " " NEWROOT " ") ? 4 : 3);
}

static int t_exec(const char *path, char *const argv[]);
#define mount t_mount
#define umount2 t_umount2
#define mknod t_mknod
#define chmod t_chmod
#define uname t_uname
#define pause t_pause
#define execv t_exec
#define reboot(x) _exit(9)
#define main vinit_main
#ifndef VINIT
#define VINIT "vinit.c"
#endif
#include VINIT
static int t_ncpu(void) {
    char v[8] = "8";
    cmdline_get("test.ncpu", v, sizeof v);
    return atoi(v);
}
#undef main
#undef mount
#undef umount2
#undef mknod
#undef chmod

static int fails;
#define CHECK(cond, ...) do { \
        int ok_ = !!(cond); \
        printf("  %s [%s] %s", ok_ ? "ok  " : "FAIL", which, #cond); \
        if (!ok_) { printf("  "); printf(__VA_ARGS__); fails++; } \
        printf("\n"); \
    } while (0)

static char mounts[256 * 1024];
// 挂载点在挂载表里出现几次；*last 是最后一次的「自己的选项 - 类型 来源 文件系统的选项」
static int at(const char *mi, const char *point, char last[600]) {
    int n = 0;
    last[0] = 0;
    for (const char *l = mi; l && *l; l = strchr(l, '\n'), l += !!l) {
        char mp[300], rest[600];
        if (sscanf(l, "%*s %*s %*s %*s %299s %599[^\n]", mp, rest) == 2 && !strcmp(mp, point)) n++, strcpy(last, rest);
    }
    return n;
}

static char big[8][400 * 1024];
static int turn;
static const char *cat(const char *path) { char *b = big[turn++ % 8]; readall(path, b, sizeof big[0]); return b; }

static int same(const char *path, const char *want) {
    const char *got = cat(path);
    if (!strcmp(got, want)) return 1;
    printf("    %s 是：\n<<%s>>\n    应该是：\n<<%s>>\n", path, got, want);
    return 0;
}

// 目录里有哪几项（排好序，空格隔开）
static const char *ls(const char *path) {
    struct dirent **e;
    char *b = big[turn++ % 8];
    int n = scandir(path, &e, NULL, alphasort);
    b[0] = 0;
    for (int i = 0; i < n; i++) if (e[i]->d_name[0] != '.') strcat(strcat(b, *b ? " " : ""), e[i]->d_name);
    return b;
}

static int ro(const char *dir) {
    char p[300];
    snprintf(p, sizeof p, "%s/new-file", dir);
    int fd = open(p, O_WRONLY | O_CREAT | O_CLOEXEC, 0644), e = errno;
    if (fd >= 0) close(fd);
    return fd < 0 && e == EROFS;
}

static long fs_type(const char *path) { struct statfs s; return statfs(path, &s) < 0 ? 0 : (long)s.f_type; }

static unsigned char want_apex[400 * 1024];
static ssize_t want_n;
static int is_apex(const char *path) {
    static unsigned char got[sizeof want_apex];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? -1 : read(fd, got, sizeof got);
    if (fd >= 0) close(fd);
    return want_n > 1000 && n == want_n && !memcmp(got, want_apex, n);
}

#define OURS "sys.use_memfd=true\nro.hw_timeout_multiplier=5\nro.sf.lcd_density=320\nro.soc.model=user\n"   // prop_overrides() 拼的，命令行见 rom-test.sh
#define PLANNED "ro.soc.model=vsoc_arm64\nro.two=a b=c\n"
#define EXT "com.a.apex com.android.vndk.v30.apex"
#define NEW "/system_ext/apex/com.android.vndk.v34.apex"

static void check_company(const char *before) {
    char want[1000];
    struct stat st = { 0 };
    snprintf(want, sizeof want, "%s" PLANNED OURS, before);
    CHECK(same("/mnt/vendor/my_company/build.prop", want), "内容或顺序");
    CHECK(same("/my_company/build.prop", want), "内容或顺序");
    CHECK(!stat("/my_company/build.prop", &st) && (st.st_mode & 07777) == 0644 && !st.st_uid && !st.st_gid, "%o", st.st_mode);
    CHECK(!strstr(cat("/system/build.prop"), "ro.two=") && !strstr(cat("/vendor/build.prop"), "ro.two="), "计划里的写到别处去了");
    CHECK(strstr(cat("/system/build.prop"), "\n" OURS) && strstr(cat("/vendor/build.prop"), "\n" OURS), "原来那两份");
}

// 原来的都在，多了一个
static void check_added(void) {
    char m[600];
    struct stat st = { 0 };
    CHECK(!strcmp(ls("/system_ext/apex"), "com.a.apex com.android.vndk.v30.apex com.android.vndk.v34.apex inner link"), "%s", ls("/system_ext/apex"));
    CHECK(is_apex(NEW), "内容不对");
    CHECK(fs_type(NEW) == 0xEF53, "%lx：要的是盘里的那个文件，不是副本", fs_type(NEW));
    CHECK(same("/system_ext/apex/com.a.apex", "A\n") && same("/system_ext/apex/com.android.vndk.v30.apex", "30\n") && same("/system_ext/apex/inner/x", "X\n"), "原来的");
    CHECK(!stat("/system_ext/apex/com.a.apex", &st) && (st.st_mode & 0777) == 0640 && st.st_uid == 1000, "权限和属主");
    CHECK(!lstat("/system_ext/apex/link", &st) && S_ISLNK(st.st_mode) && same("/system_ext/apex/link", "A\n"), "链接");
    CHECK(at(mounts, "/system_ext/apex", m) == 1 && !strncmp(m, "ro,nosuid,nodev", 15) && strstr(m, "- tmpfs tmpfs ro"), "%s", m);
    CHECK(ro("/system_ext/apex"), "还能写");
}

// 失败时原来的目录没有动过
static void check_untouched(void) {
    char m[600];
    CHECK(!strcmp(ls("/system_ext/apex"), EXT " inner link") && same("/system_ext/apex/com.a.apex", "A\n"), "%s", ls("/system_ext/apex"));
    CHECK(!at(mounts, "/system_ext/apex", m), "%s", m);
}

// 蓝牙：两份声明，和 init.rc 里关着它的那一段。keep = 0 时要和 v173 一个字节不差
#define BT_XML "/vendor/etc/permissions/android.hardware.bluetooth.xml"
static void check_bt(int keep) {
    static const char GONE[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n    <unavailable-feature name=\"android.hardware.bluetooth\" />\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n</permissions>\n";
    static const char LE[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n%s    <feature name=\"android.hardware.ethernet\" />\n    <feature name=\"android.hardware.usb.accessory\" />\n</permissions>\n";
    char want[700], m[600];
    snprintf(want, sizeof want, LE, keep ? "" : "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n");
    CHECK(same("/vendor/etc/permissions/android.hardware.bluetooth_le.xml", want), "蓝牙 LE 那份");
    const char *rc = cat("/system/etc/init/hw/init.rc"), *svc = strstr(rc, "\nservice vm-btset /system/bin/sh -c \""), *off = svc ? strstr(svc, "\nservice vm-btoff /system/bin/sh -c \"") : NULL;
    if (!keep) {
        CHECK(same(BT_XML, GONE) && at(mounts, BT_XML, m) == 1, "%s", m);
        CHECK(!strstr(rc, "vm-bt") && !strstr(rc, "vm.bt") && !strstr(rc, "bluetooth"), "init.rc 多了东西");
        return;
    }
    CHECK(same(BT_XML, "<permissions><feature name=\"android.hardware.bluetooth\"/><feature name=\"android.hardware.bluetooth_le\"/></permissions>\n"), "声明");
#define BT_OPTS "\n    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:shell:s0\n"
    CHECK(off && !strchr(svc, '$') && strstr(svc, BT_OPTS "\nservice vm-btoff ") && strstr(off, BT_OPTS "\non property:init.svc.zygote=running\n    start vm-btset\n    start vm-btoff\n"), "%s", svc ? svc : rc);
    if (!off) return;
    // 两个各跑各的，谁也不等谁
    printf("BTSET %.*s\nBTOFF %.*s\n", (int)strcspn(svc + 37, "\""), svc + 37, (int)strcspn(off + 37, "\""), off + 37);
    // 退路：照 init 那样不截断地写进去（有的版本不截断），剩下的要还是一份完整的 XML
    const char *w = strstr(svc, "    write " BT_XML " \"");
    CHECK(w && strstr(svc, "\non property:init.svc.zygote=restarting && property:vm.bt=1\n    setprop vm.bt 2\n    write "), "退路");
    if (!w) return;
    w += strlen("    write " BT_XML " \"");
    size_t n = strcspn(w, "\"\n");
    int fd = open(BT_XML, O_WRONLY | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    CHECK(fd >= 0 && write(fd, w, n) == (ssize_t)n, "%s", strerror(errno));
    if (fd >= 0) close(fd);
    CHECK(same(BT_XML, "<permissions><unavailable-feature name='android.hardware.bluetooth' /><unavailable-feature name='android.hardware.bluetooth_le' /></permissions>"), "改回没有");
}

static int t_exec(const char *path, char *const argv[]) {
    char m[600];
    struct stat st = { 0 };
    CHECK(!strcmp(path, "/system/bin/init") && !strcmp(argv[1], "selinux_setup"), "%s", path);
    readall("/proc/self/mountinfo", mounts, sizeof mounts);
    // 临时的挂载都收掉了，没有东西挂到新根外面
    CHECK(!at(outer, ROM_DISK, m) && !at(outer, ROM_DIR, m) && strstr(outer, " " NEWROOT "/system"), "临时的挂载还在");
    CHECK(!strstr(outer, " " R), "挂到外面去了");
    CHECK(cmdline_mode == 0440, "/proc/cmdline 的权限是 %o", cmdline_mode);

    if (!strcmp(which, "plain")) {   // 设备号和编号每次不一样，别的都打出来给 rom-test.sh 对照
        for (char *l = strtok(mounts, "\n"); l; l = strtok(NULL, "\n")) {
            char root[300], rest[600];
            if (sscanf(l, "%*s %*s %*s %299s %599[^\n]", root, rest) == 2) printf("M %s %s\n", root, rest);
        }
    } else if (!strcmp(which, "plain-bt")) {
        check_bt(1);
    } else if (!strncmp(which, "full", 4)) {
        check_bt(!strcmp(which, "full-bt"));
        CHECK(at(mounts, FP_XML, m) == 1 && strstr(cat(FP_XML), "<unavailable-feature name=\"android.hardware.fingerprint\" />"), "一加的照旧换掉：%s", cat(FP_XML));
        CHECK(at(mounts, "/mnt/vendor/my_product", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- erofs "), "%s", m);
        CHECK(at(mounts, "/my_product", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- erofs "), "%s", m);
        CHECK(at(mounts, "/mnt/vendor/my_stock", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- ext4 "), "%s", m);
        CHECK(at(mounts, "/my_stock", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- ext4 "), "%s", m);
        CHECK(same("/my_product/build.prop", "p=1\n") && same("/my_stock/app/s", "stock\n") && same("/mnt/vendor/my_stock/app/s", "stock\n"), "盘接错了");
        CHECK(ro("/my_product") && ro("/my_stock"), "能写");
        CHECK(!*ls("/mnt/vendor/my_preload") && !stat("/mnt/vendor/my_preload", &st) && (st.st_mode & 07777) == 0755, "%s %o", ls("/mnt/vendor/my_preload"), st.st_mode);
        CHECK(at(mounts, "/my_preload", m) == 1 && at(mounts, "/my_company", m) == 1, "空目录没绑过去");
        check_company("");
        check_added();
        CHECK(same("/my_company/etc/ext/a.b/vm.xml", "<a><b name=\"x.y\"/> </a>") && same("/my_company/one", "1") && same("/mnt/vendor/my_company/etc/ext/two", "2"), "小文件");
        CHECK(same("/my_company/etc/config/com.vm.apps.xml", "<app><disable pkg=\"com.a.b\" priority=\"1\"/></app>"), "停包名单");
        CHECK(!stat("/my_company/etc/ext", &st) && (st.st_mode & 07777) == 0755 && !stat("/my_company/one", &st) && (st.st_mode & 07777) == 0644, "%o", st.st_mode);
        CHECK(same("/system_ext/etc/vintf/blank.me", "") && strlen(cat("/system_ext/etc/vintf/manifest.xml")) > 50, "换成空的");
        CHECK(same("/system_ext/bin/minidumpreader", "") && same("/system_ext/bin/minidumpreader2", "elf\n") && same("/system/lib64/lib_oplus_security.so", ""), "写死的两个");
        CHECK(!access("/postinstall/romsoc", X_OK), "改属性的程序没放上");
        CHECK(at(mounts, ROM_SYSRQ, m) == 1 && strstr(m, "- tmpfs "), "%s", m);
        CHECK(!stat(ROM_SYSRQ, &st) && S_ISREG(st.st_mode) && !st.st_size && !chmod(ROM_SYSRQ, 0220), "要是能改权限的空文件");
        CHECK(strstr(cat("/system/etc/init/hw/init.rc"), "on shutdown\n    umount " ROM_SYSRQ "\n\non property:oplus.opex.done=1\n    rm /cache/recovery/opex_update\n\non property:oplus.opex.finish=1\n    rm /cache/recovery/opex_update\n") && strstr(cat("/system/etc/init/hw/init.rc"), "on init\n"), "关机时要拿掉");
#ifndef BASE
        cpu_set_t cpus;
        CHECK(!sched_getaffinity(0, sizeof cpus, &cpus) && rom_ncpu() == CPU_COUNT(&cpus), "%d", rom_ncpu());
#endif
        CHECK(!at(mounts, "/vndksrc", m) && access("/vndksrc", F_OK), "盘不该在循环里挂");
        const char *x = cat("/system_ext/etc/vintf/manifest.xml");
        const char *v = strstr(x, "    <vendor-ndk>\n        <version>34</version>\n    </vendor-ndk>\n</manifest>\n");
        CHECK(v && strstr(x, "<version>30</version>") && strstr(x, "<version>30</version>") < v && !strncmp(x, "<!-- <vendor-ndk><version>34<", 28), "%s", x);
        CHECK(same("/vendor/etc/group", "vendor_launcher::2988:\nvendor_saures::2989:\n"), "组");
        CHECK(same("/vendor/etc/passwd", "vendor_old::2900:2900::/:/bin/sh\nvendor_launcher::2988:2988::/:/bin/sh\n"), "用户");
        CHECK(!lstat("/dev/block/by-name/my_stock", &st) && !lstat("/dev/block/by-name/vndksrc", &st), "按名字的链接");
        CHECK(strstr(cat("/vendor/etc/fstab.ranchu"), "vinit"), "后面的没做");
    } else if (!strncmp(which, "bg", 2) || !strncmp(which, "soc", 3)) {
        printf("%s", strstr(cat("/system/etc/init/hw/init.rc"), "\non property:oplus.opex.finish=1\n"));   // 由 rom-test.sh 对
    } else if (!strncmp(which, "perf", 4)) {
        int on = !strcmp(which, "perf");
        CHECK(same("/system/lib64/libcompiler_rt.so", on ? "shim\n" : "rt\n"), "载入的那个");
        if (strcmp(which, "perf-noqti")) CHECK(same("/system_ext/lib64/libqti_performance.so", on ? "rt\n" : "qti\n"), "挪过去的");
        else CHECK(access("/system_ext/lib64/libqti_performance.so", F_OK), "不该多出来");
        CHECK(at(mounts, "/system/lib64/libcompiler_rt.so", m) == on && at(mounts, "/system_ext/lib64/libqti_performance.so", m) == on, "%s", m);
        // 退路：没进过桌面 zygote 就死了，照 init.rc 里的几行撤掉，两个都要回到原来的
        char *undo = strstr(cat("/system/etc/init/hw/init.rc"), "\non property:init.svc.zygote=restarting && property:vm.qperf=0\n");
        CHECK(!undo == !on, "退路");
        if (on) CHECK(!stat("/system/lib64/libcompiler_rt.so", &st) && (st.st_mode & 07777) == 0644, "%o", st.st_mode);
        if (on && undo) {
            int gone = 0;
            for (char *l = strchr(undo + 1, '\n'); l && !strncmp(l + 1, "    ", 4); l = strchr(l + 1, '\n')) {
                char p[200];
                if (sscanf(l + 1, " umount %199s", p) == 1 && umount(p) == 0) gone++;
            }
            CHECK(gone == 2 && same("/system/lib64/libcompiler_rt.so", "rt\n") && same("/system_ext/lib64/libqti_performance.so", "qti\n"), "撤了 %d 处", gone);
            CHECK(strstr(cat("/system/etc/init/hw/init.rc"), "\non early-init\n    setprop vm.qperf 0\n") && strstr(cat("/system/etc/init/hw/init.rc"), "\non property:sys.boot_completed=1\n    setprop vm.qperf 1\n"), "什么时候算");
        }
    } else if (!strncmp(which, "feature", 7)) {
        printf("FEATURE\n%s", cat("/my_product/vendor/etc/multimedia_display_feature_config.xml"));   // 由 rom-test.sh 对
        CHECK(at(mounts, "/my_product/vendor/etc/multimedia_display_feature_config.xml", m) == !strcmp(which, "feature"), "%s", m);
    } else if (!strncmp(which, "vib", 3)) {   // 换没换上、.rc、登记了没有，由 rom-test.sh 对
        const char *HAL = "/vendor/bin/hw/android.hardware.vibrator-service.example", *XML = "/my_company/etc/extension/com.vm.vibrator.xml";
        printf("VIB %s%s", cat(HAL), cat("/vendor/etc/init/vibrator-default.rc"));
        printf("XML %s\n", access(XML, F_OK) ? "没有" : cat(XML));
        const char *undo = strstr(cat("/system/etc/init/hw/init.rc"), "\non property:init.svc.vendor.vibrator-default=restarting\n    rm ");
        CHECK(!undo == !!access(XML, F_OK) && (!undo || strstr(undo, "    rm /mnt/vendor/my_company/etc/extension/com.vm.vibrator.xml\n")), "登记了才有退路");
    } else if (!strncmp(which, "hap", 3)) {   // 标准布局：厂商自己读波形文件的
        printf("VIB %s%s", cat("/vendor/bin/hw/android.hardware.vibrator-service.example"), cat("/vendor/etc/init/vibrator-default.rc"));
        int on = !strcmp(which, "hap"), there = !strcmp(which, "hap-there");
        CHECK(at(mounts, "/vendor/etc", m) == on, "%s", m);
        CHECK(same("/vendor/etc/group", "vendor_x::5001:\n") && strstr(cat("/vendor/etc/fstab.ranchu"), "vinit") && strstr(cat("/vendor/etc/vintf/manifest.xml"), "<manifest"), "原来的都在");
        if (on) {
            CHECK(!strcmp(ls("/vendor/etc/awa"), "10_back.he A_simple_password.he D_click.he vm_try.he") && ro("/vendor/etc") && at(mounts, "/vendor/etc/awa", m) == 1, "%s %s", ls("/vendor/etc/awa"), m);
            CHECK(!stat("/vendor/etc/awa/10_back.he", &st) && S_ISDIR(st.st_mode) && (st.st_mode & 07777) == 0755 && !*ls("/vendor/etc/awa/10_back.he") && !stat("/vendor/etc/awa/vm_try.he", &st) && (st.st_mode & 07777) == 0755, "要是空目录：%o", st.st_mode);
            CHECK(!mkdir("/vendor/etc/awa/new.he", 0755), "开着机还要能添");
            // 起不来时 init 照退路揭掉的两处还在原来的路径上，揭得掉
            CHECK(!umount("/vendor/bin/hw/android.hardware.vibrator-service.example") && !umount("/vendor/etc/init/vibrator-default.rc") && same("/vendor/bin/hw/android.hardware.vibrator-service.example", "SAMPLE\n"), "退路");
        } else CHECK(access("/vendor/etc/awa", F_OK) == (there ? 0 : -1) && (!there || same("/vendor/etc/awa/10_back.he", "maker\n")), "不该动");
    } else if (!strncmp(which, "hidl", 4)) {   // 补上 hwservicemanager
        const char *HW = "/system_ext/bin/hwservicemanager", *CTX = "/system/etc/selinux/plat_hwservice_contexts", *rc = cat("/system/etc/init/hw/init.rc");
        int on = strncmp(which, "hidl-none", 9) != 0, own = !strcmp(which, "hidl-ctx"), old = !strcmp(which, "hidl-old");   // old：/system 又重搭了一层，里面盖过的会多出现一次
        char to[200] = "";
        CHECK(!strstr(rc, "\nservice hwservicemanager ") == !on && !strstr(rc, "\n    start hwservicemanager\n") == !on, "%s", rc);
        const char *ill = strstr(rc, "\nservice vm-sigill /system/bin/sh -c \"");
        CHECK(!ill == !on, "停掉一直崩的");
        // 只在补过的系统上：管 Pixel 屏幕的常驻程序没有了，卡槽只留一个
        CHECK(!strstr(rc, "\n    setprop persist.radio.multisim.config ssss\n") == !on, "卡槽：%s", rc);
        if (on) CHECK(!*cat("/system_ext/priv-app/PixelDisplayService/PixelDisplayService.apk") && !stat("/system_ext/priv-app/PixelDisplayService/PixelDisplayService.apk", &st) && !st.st_size && ro("/system_ext/priv-app"), "常驻程序");
        else CHECK(access("/system_ext/priv-app/PixelDisplayService/PixelDisplayService.apk", F_OK) || same("/system_ext/priv-app/PixelDisplayService/PixelDisplayService.apk", "apk\n"), "不该动");
        if (ill) printf("ILLSH %.*s\n", (int)strcspn(ill + 38, "\""), ill + 38);
        if (on) {
            CHECK(strstr(rc, "\n    setenv LD_LIBRARY_PATH /system_ext/bin/vmhidl\n") && !strstr(rc, "\n    critical\n"), "%s", rc);
            CHECK(same(HW, "14\n") && !stat(HW, &st) && (st.st_mode & 07777) == 0755 && at(mounts, HW, m) == 1 && !strstr(m, "nosuid"), "%o %s", st.st_mode, m);
            CHECK(same("/system/bin/hwservicemanager", "14\n") && at(mounts, "/system/bin", m) == (own ? 0 : 1 + old) && same("/system/bin/init", "x") && readlink("/system_ext/bin/vmhidl/libc.so", to, sizeof to - 1) > 0 && !strcmp(to, "/apex/com.android.runtime/lib64/bionic/libc.so"), "%s", to);
            // 清单：只有它自己那份库里的路径改了；改不了的才放到 /system 顶层，那里别的都还在
            static const char LIB[] = "/system_ext/bin/vmhidl/libvintf.so", WANT[] = "vintf 14\0/system/etc/vintf/-anifest.xml\0x\0/system_ext/bin/.xml\0y";
            char lib[200] = "";
            readall(LIB, lib, sizeof lib);
            CHECK(old ? !strcmp(lib, "vintf old") && !at(mounts, LIB, m) : !memcmp(lib, WANT, sizeof WANT) && !stat(LIB, &st) && (st.st_mode & 07777) == 0640 && at(mounts, LIB, m) == 1 && !strstr(m, "noexec"), "%s %s", lib, m);
            CHECK(same("/system_ext/bin/.xml", HIDL_LIST) && !access("/system/etc/vintf/manifest.xml", F_OK) && at(mounts, "/system", m) == old, "%s", m);
            CHECK(old ? same("/system/manifest.xml", HIDL_LIST) && ro("/system") && !strcmp(ls("/system"), "apex bin build.prop etc lib64 manifest.xml") : access("/system/manifest.xml", F_OK), "%s", ls("/system"));
            CHECK(same("/system/etc/vintf/manifest.xml", "theirs 9.0\n"), "系统那份不能动");
            if (!old) printf("HIDLXML %zu\n%s", strlen(HIDL_LIST), HIDL_LIST);   // rom-test.sh 看写得对不对
            CHECK(!strcmp(ls("/system_ext/bin"), "hwservicemanager minidumpreader minidumpreader2 vmhidl") && same("/system_ext/bin/minidumpreader", "elf\n") && ro("/system_ext/bin"), "%s", ls("/system_ext/bin"));
            CHECK(same(CTX, own ? "theirs\n" : "ctx 14\n") && at(mounts, CTX, m) == (own ? 0 : 1 + old) && same("/system/etc/selinux/x", "x\n"), "%s", m);
        } else {
            CHECK(!at(mounts, "/system_ext/bin", m) && !at(mounts, HW, m) && !at(mounts, "/system/etc/selinux", m), "不该动：%s", m);
        }
    } else if (!strncmp(which, "give", 4)) {   // 取出来的相机配置：内容、权限、只读，原来的都还在
        const char *CAM = "/odm/etc/camera";
        int on = !strcmp(which, "give") || !strcmp(which, "give-etc");
        if (on) {
            CHECK(same("/odm/etc/camera/config/oplus_camera_config", "a=1\n") && !strcmp(ls("/vendor/odm/etc/camera/config"), "camera_unit_config oplus_camera_config"), "%s", ls("/odm/etc/camera/config"));
            CHECK(!stat(CAM, &st) && (st.st_mode & 07777) == 0755 && !stat("/odm/etc/camera/config", &st) && (st.st_mode & 07777) == 0755, "%o", st.st_mode);
            CHECK(!stat("/odm/etc/camera/config/camera_unit_config", &st) && (st.st_mode & 07777) == 0644 && !st.st_uid && !st.st_gid && ro(CAM) && ro("/odm/etc/camera/config") && ro("/vendor/odm"), "%o", st.st_mode);
            CHECK(!at(outer, ROM_GIVEN, m) && same("/vendor/odm/lib64/x", "X\n") && same("/odm/lib64/x", "X\n"), "%s", m);
        } else if (!strcmp(which, "give-there")) CHECK(!strcmp(ls(CAM), "own") && !at(mounts, "/vendor/odm/etc", m), "%s", ls(CAM));
        else CHECK(access(CAM, F_OK) && !at(mounts, "/vendor/odm", m) && !at(mounts, "/vendor/odm/etc", m), "不该动：%s", m);
        if (!strcmp(which, "give-etc")) CHECK(!strcmp(ls("/vendor/odm/etc"), "camera y") && same("/vendor/odm/etc/y", "Y\n"), "%s", ls("/vendor/odm/etc"));
    } else if (!strcmp(which, "company")) {
        check_company("c=1\nro.soc.model=maker\n");
        CHECK(same("/my_company/keep", "K\n") && at(mounts, "/my_company", m) == 1 && strstr(m, "- ext4 "), "%s", m);
    } else if (!strcmp(which, "company-noprop")) {
        check_company("");
        CHECK(same("/my_company/keep", "K\n") && same("/mnt/vendor/my_company/keep", "K\n"), "原来的");
    } else if (!strcmp(which, "there")) {
        CHECK(same(NEW, "maker 34\n") && !at(mounts, "/system_ext/apex", m) && !at(mounts, NEW, m), "%s", m);
        CHECK(!at(mounts, "/system_ext/etc/vintf/manifest.xml", m), "不该改");
    } else if (!strcmp(which, "nodir")) {
        CHECK(is_apex("/system/apex/com.android.vndk.v34.apex") && same("/system/apex/com.sys.apex", "S\n"), "第二条");
        CHECK(access("/system_ext/apex", F_OK), "不该有");
    } else if (!strcmp(which, "fail-bind") || !strcmp(which, "fail-move")) {
        check_untouched();
    } else if (!strcmp(which, "evil")) {
        // 镜像里的绝对链接指着外面真有的东西：要么算在新根里（那里没有），要么不动
        CHECK(!at(mounts, "/vendor/etc/group", m) && !at(mounts, "/vendor/etc/passwd", m), "%s", m);
    } else if (!strcmp(which, "calm")) {   // 内容打出来给 rom-test.sh 对照，一个字不能差
        printf("CALM %s\n", cat("/my_company/etc/sysconfig/com.vm.boot.xml"));
        CHECK(strstr(cat("/my_company/build.prop"), "persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=2\npersist.sys.activity_manager_native_boot.bcast_extra_running_urgent_process_queues=3\n"), "属性");
    } else if (!strcmp(which, "std-none")) {
        CHECK(same("/product/x", "x") && access("/product/etc", F_OK) && at(mounts, "/product", m) == 1, "没有动过");
    } else if (!strncmp(which, "std", 3)) {
        const char *P = "/product/etc/build.prop", *add = "ro.product.first_api_level=34\nro.two=a b=c\n" OURS;
        char want[1000];
        // init 按名字后读的算：我们的在最后，用户用 vm.prop 给的又在我们后面。别的分区那两份和原版一样
        check_bt(strcmp(which, "std-nobt"));
        const char *back = strstr(cat("/system/etc/init/hw/init.rc"), "\nservice vm-appback /system/bin/sh -c \"");
        CHECK(!!back == !strcmp(which, "std-back") && (!back || (!strchr(back, '$') && strstr(back, "\n    disabled\n    oneshot\n    seclabel u:r:shell:s0\n\non property:init.svc.zygote=running\n    start vm-appback\n"))), "放回去的");
        if (back) printf("BACKSH %.*s\n", (int)strcspn(back + 39, "\""), back + 39);
        if (!strcmp(which, "std") || !strcmp(which, "std-nofp") || !strcmp(which, "std-nobt") || !strcmp(which, "std-back")) {
            snprintf(want, sizeof want, "p=1\nro.two=maker\nro.product.first_api_level=36\n%s", add);
            CHECK(same(P, want) && at(mounts, P, m) == 1 && !at(mounts, "/product/etc", m), "%s", m);
        } else if (!strcmp(which, "std-old")) {   // 多了一个文件，那个目录另搭了一层，别的都还在
            snprintf(want, sizeof want, "d=1\nb=1\n\n%s", add);
            CHECK(same(P, want) && !strcmp(ls("/product/etc"), "build.prop sysconfig x") && at(mounts, "/product/etc", m) == 1 && !strncmp(m, "ro", 2), "%s %s", ls("/product/etc"), m);
        } else {
            CHECK(!at(mounts, P, m) && !at(mounts, "/product/etc", m) && !lstat(P, &st) && S_ISLNK(st.st_mode), "跟着链接写到别处了：%s", m);
        }
        if (strcmp(which, "std-link")) CHECK(!stat(P, &st) && (st.st_mode & 07777) == 0644 && !st.st_uid && !st.st_gid, "%o", st.st_mode);
        // 指纹的功能声明留着：删了 FingerprintManager 就是 null，厂商的开机引导会崩。别的（蓝牙、相机）还是删
        CHECK(at(mounts, FP_XML, m) == !strcmp(which, "std-nofp") && !!strstr(cat(FP_XML), "unavailable-feature") == !strcmp(which, "std-nofp"), "指纹功能：%s", cat(FP_XML));
        CHECK(same("/product/etc/x", "X\n") && !strcmp(ls("/product/etc/sysconfig"), "a.xml com.vm.adapt.xml com.vm.boot.xml"), "%s", ls("/product/etc/sysconfig"));
        CHECK(same("/product/etc/sysconfig/a.xml", "<config/>\n") && same("/product/etc/sysconfig/com.vm.adapt.xml", "<config/>"), "小文件");
        CHECK(!stat("/product/etc/sysconfig/com.vm.boot.xml", &st) && (st.st_mode & 07777) == 0644 && ro("/product/etc/sysconfig"), "%o", st.st_mode);
        printf("CALM %s\n", cat("/product/etc/sysconfig/com.vm.boot.xml"));
        CHECK(strstr(cat("/system/build.prop"), "\n" OURS) && strstr(cat("/vendor/build.prop"), "\n" OURS) && !strstr(cat("/system/build.prop"), "ro.two="), "原来那两份");
        CHECK(!at(mounts, ROM_SYSRQ, m) && !strstr(cat("/system/etc/init/hw/init.rc"), "opex") && strstr(cat("/system/etc/init/hw/init.rc"), "\non boot\n    write /dev/cpuset/background/cpus 0-3\n"), "只收后台的核");
        CHECK(!strcmp(ls("/mnt/vendor"), "") && !strcmp(ls("/my_company"), "") && same("/system/lib64/libcompiler_rt.so", "rt\n"), "建了 my_company");
        CHECK(same("/vendor/etc/group", "vendor_x::5001:\n"), "组");
    } else if (!strcmp(which, "overlay")) {
        CHECK(!strcmp(ls("/product/app"), "M P R Same") && same("/product/app/Same/v", "region\n") && same("/product/app/P/p", "P\n"), "先写的在上面：%s", ls("/product/app"));
        CHECK(at(mounts, "/product/app", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- overlay vm ro") && strstr(m, "userxattr"), "%s", m);
        // 厂商的包管理在这一行里找 my_X 字样，找不到就把 /my_X 再扫一遍
        CHECK(strstr(m, "lowerdir=" NEWROOT "/my_stock/app:" NEWROOT "/my_product/app:" NEWROOT "/product/app") && !strstr(mounts, "/proc/self/fd"), "%s", m);
        CHECK(!at(mounts, "/vendor/etc", m) && !at(mounts, "/vendor/etc/permissions", m) && at(mounts, "/", m) == 1 && !strstr(m, "- overlay") && !strcmp(ls("/my_company"), "") && same("/vendor/etc/init.rc", "service v /bin/v\n"), "跟着链接叠到别处了");
        CHECK(ro("/product/app") && ro("/product/lib64") && ro("/product/etc/permissions"), "能写");
        CHECK(!strcmp(ls("/product/priv-app"), "p") && !at(mounts, "/product/priv-app", m) && !strcmp(ls("/product/framework"), "p") && !at(mounts, "/product/framework", m), "不用挂的挂了");
        CHECK(!strcmp(ls("/product/lib64"), "m") && at(mounts, "/product/lib64", m) == 1 && strstr(m, "- erofs "), "剩一层：%s %s", ls("/product/lib64"), m);
        CHECK(access("/product/nowhere", F_OK), "不该有");
        CHECK(!strcmp(ls("/system_ext"), "apex bin etc priv-app r"), "整个分区：%s", ls("/system_ext"));
        check_added();   // 叠好以后再添 apex
        CHECK(!strcmp(ls("/product/media"), "audio p r") && !strcmp(ls("/product/media/audio/ui"), "p u") && same("/product/media/audio/ui/u", "my\n"), "外面套里面");
        CHECK(!strcmp(ls("/product/etc/permissions"), "a.xml p.xml") && same("/product/etc/permissions/a.xml", "region\n") && at(mounts, "/product/etc/permissions", m) == 2, "后来的在上面：%s", m);
        CHECK(!strcmp(ls("/my_product/only"), "R Same m") && !strcmp(ls("/mnt/vendor/my_product/only"), "m"), "%s", ls("/my_product/only"));
        CHECK(same("/product/etc/init/a.rc", "# service one /bin/no\non boot\n    start one\n  service one /bin/one \\\n   -a\n    disabled\n    oneshot\n    class main\n    critical\n"
                   "service oneone /bin/x\nservice\ttwo /bin/two\n    disabled\n    oneshot"), "停掉的服务");
    } else if (!strcmp(which, "more")) {
        CHECK(at(mounts, "/mnt/vendor/mi_ext", m) == 1 && !strncmp(m, "ro", 2) && strstr(m, "- erofs ") && at(mounts, "/mi_ext", m) == 1 && ro("/mi_ext") && same("/mi_ext/etc/build.prop", "mi=1\n"), "%s", m);
        CHECK(at(mounts, "/prism", m) == 1 && !strncmp(m, "ro", 2) && same("/prism/app/s", "stock\n") && !at(mounts, "/optics", m) && !*ls("/optics"), "%s", m);
        CHECK(same("/product/inner/keep", "K\n") && same("/odd/s", "stock\n") && access("/nowhere", F_OK) && !at(mounts, "/vendor/etc", m), "%s", m);
        CHECK(!strcmp(ls("/mnt/vendor"), "mi_ext") && !at(mounts, "/mi_ext/etc", m), "%s", ls("/mnt/vendor"));
        CHECK(!strcmp(ls("/product/app"), "M Same p") && same("/product/app/Same/v", "mi\n") && at(mounts, "/product/app", m) == 1 && strstr(m, "lowerdir=" NEWROOT "/mnt/vendor/mi_ext/product/app:" NEWROOT "/product/app"), "%s %s", ls("/product/app"), m);
        // 表里同一处写了两次的：后一次叠在前一次上面，前一次的东西还在
        CHECK(!strcmp(ls("/system/app"), "E G S Same") && same("/system/app/Same/v", "pangu\n") && at(mounts, "/system/app", m) == 2, "%s", ls("/system/app"));
    } else if (!strcmp(which, "more-my")) {
        CHECK(same("/my_product/build.prop", "p=1\n") && at(mounts, "/odd", m) == 1 && !strcmp(ls("/product/app"), "Same etc p product system"), "%s", ls("/product/app"));
    } else if (!strcmp(which, "many")) {
        CHECK(same("/mnt/vendor/my_9/app/s", "stock\n") && same("/mnt/vendor/my_1/build.prop", "p=1\n"), "盘接错了");
        CHECK(is_apex(NEW), "第十四块盘");
        CHECK(!lstat("/dev/block/by-name/init_boot", &st), "第十六块盘");
    } else {
        CHECK(0, "没有这一种");
    }
    fflush(stdout);
    _exit(fails ? 1 : 0);
}

#ifndef BASE
// ---- 写坏的计划 ----
static char plan[70 * 1024 + 100];
static void put_plan(size_t n) {
    int fd = open(ROM_PLAN, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0 || write(fd, plan, n) != (ssize_t)n) _exit(8);
    close(fd);
}

// 期望停在 main() 挂任何分区之前，而且说的是 want。want 为 NULL 时只看能不能读
static void try_plan(const char *what, size_t n, const char *want) {
    char out[4096];
    int p[2], st;
    put_plan(n);
    if (pipe(p) < 0) _exit(8);
    pid_t pid = fork();
    if (!pid) {
        dup2(p[1], 1);
        char *av[] = { "vinit", NULL };
        if (want && unshare(CLONE_NEWNS) == 0) vinit_main(1, av);   // 没拦住就会接着挂，不能影响后面几份
        rom_load();
        _exit(5);
    }
    close(p[1]);
    size_t got = 0;
    for (ssize_t r; got < sizeof out - 1 && (r = read(p[0], out + got, sizeof out - 1 - got)) > 0;) got += r;
    out[got] = 0;
    close(p[0]);
    waitpid(pid, &st, 0);
    char *f = strstr(out, "失败：");
    int ok = WIFEXITED(st) && (want ? WEXITSTATUS(st) == 3 && f && strstr(f, want) : WEXITSTATUS(st) == 5 && !f);
    printf("  %s [bad] %.60s%s", ok ? "ok  " : "FAIL", what, ok ? "" : "  得到：");
    if (!ok) fails++, printf("状态 %x %s", st, f ? f : out);
    printf("\n");
}

static void bad_line(const char *line, const char *want) {
    try_plan(line, sprintf(plan, "vmrom 1\n%s\nend\n", line), want);
}

static int bad_plans(void) {
    static const char OUT[] = "不在允许的范围", WORDS[] = "字数不对", VERB[] = "不认识的动词";
    static const struct { const char *text, *want; } WHOLE[] = {
        { "vmrom 1\nempty /mnt/vendor/my_a\n", "没有 end" }, { "vmrom 1\nempty /mnt/vendor/my_a\nen", "没有 end" }, { "vmrom 1\nend", "没有 end" },
        { "vmrom 1", "没有 end" }, { "vmrom 2\nend\n", "版本不认识" }, { "vmrom 1 \nend\n", "版本不认识" }, { "\nvmrom 1\nend\n", "版本不认识" },
        { "end\n", "版本不认识" }, { "vmrom 1\nend\nempty /mnt/vendor/my_a\n", "end 后面" }, { "vmrom 1\r\nend\r\n", "不是普通的 ASCII" },
        { "vmrom 1\nprop a=\xe4\xb8\xad\nend\n", "不是普通的 ASCII" }, { "vmrom 1\nprop a=\tb\nend\n", "不是普通的 ASCII" }, { "", "读不了" },
        { "vmrom 1\nempty /mnt/vendor/my_a\nmount x y\nend\n", "第 3 行" },
    };
    static const struct { const char *line, *want; } LINE[] = {
        { "mount my_a /mnt/vendor/my_a", VERB }, { "disks my_a /mnt/vendor/my_a", VERB }, { " empty /mnt/vendor/my_a", VERB }, { "END", VERB },
        { "disk my_a", WORDS }, { "disk my_a /mnt/vendor/my_a x", WORDS }, { "empty", WORDS }, { "empty /mnt/vendor/my_a ", WORDS },
        { "bind /mnt/vendor/my_a  /my_a", WORDS }, { "bind /mnt/vendor/my_a", WORDS }, { "prop", WORDS }, { "group", WORDS },
        { "apex vndksrc /a.apex /system/apex", WORDS }, { "apex vndksrc /a.apex /system/apex b.apex c", WORDS }, { "vendor-ndk 34 35", WORDS },
        { "disk my_a /mnt/vendor/other", OUT }, { "disk my_a /my_a", OUT }, { "disk my_a /mnt/vendor/my_", OUT }, { "disk my_a /mnt/vendor/my_a/b", OUT },
        { "disk my_a /mnt/vendor/my_a/", OUT }, { "disk my_a /mnt/vendor/my_a/../../../dev", OUT }, { "disk my_a /mnt/vendor/my_..", OUT },
        { "disk my_a /mnt/vendor/../my_a", OUT }, { "disk my_a mnt/vendor/my_a", OUT }, { "disk my_a /system", OUT }, { "disk my_a //mnt/vendor/my_a", OUT },
        { "disk system /mnt/vendor/my_a", OUT }, { "disk vendor /mnt/vendor/my_a", OUT }, { "disk userdata /mnt/vendor/my_a", OUT }, { "disk init_boot /mnt/vendor/my_a", OUT },
        { "disk my/a /mnt/vendor/my_a", OUT }, { "disk  /mnt/vendor/my_a", OUT }, { "disk my_a /mnt/vendor/my_a:b", OUT },
        { "empty /mnt/vendor", OUT }, { "empty /mnt/vendor/x", OUT }, { "empty /mnt/vendor/my_a/b", OUT }, { "empty ", OUT }, { "empty /data/my_a", OUT },
        { "bind /mnt/vendor/my_a /system/bin", OUT }, { "bind /mnt/vendor/my_a /my_a/b", OUT }, { "bind /mnt/vendor/my_a /my_..", OUT }, { "bind /mnt/vendor/my_a /", OUT },
        { "bind /data /my_a", OUT }, { "bind /mnt/vendor/../my_a /my_a", OUT }, { "bind /mnt/vendor/my_a /mnt/vendor/my_b", OUT },
        { "apex vndksrc /../a.apex /system/apex b.apex", OUT }, { "apex vndksrc /a/.. /system/apex b.apex", OUT }, { "apex vndksrc /a/./b /system/apex b.apex", OUT },
        { "apex vndksrc a.apex /system/apex b.apex", OUT }, { "apex vndksrc /a//b /system/apex b.apex", OUT }, { "apex vndksrc /a/ /system/apex b.apex", OUT },
        { "apex vndksrc /a.apex /vendor/apex b.apex", OUT }, { "apex vndksrc /a.apex /system/apex/ b.apex", OUT }, { "apex vndksrc /a.apex /system/apex/.. b.apex", OUT },
        { "apex vndksrc /a.apex /system/bin b.apex", OUT }, { "apex vndksrc /a.apex /system/apex ../b.apex", OUT }, { "apex vndksrc /a.apex /system/apex ..", OUT },
        { "apex vndksrc /a.apex /system/apex a/b.apex", OUT }, { "apex vndksrc /a.apex /system/apex ", OUT }, { "apex system /a.apex /system/apex b.apex", OUT },
        { "vendor-ndk 34a", OUT }, { "vendor-ndk ", OUT }, { "vendor-ndk 34</version>", OUT }, { "vendor-ndk 34567", OUT },
        { "prop ro.a", OUT }, { "prop =1", OUT }, { "prop ro a=1", OUT }, { "prop  a=1", OUT }, { "prop a/b=1", OUT }, { "group ", OUT }, { "passwd ", OUT },
        { "blank", WORDS }, { "blank /system_ext/etc/a b", WORDS }, { "blank /system_ext/etc/", OUT }, { "blank /system_ext/etc/../a", OUT }, { "blank /system/etc/a", OUT }, { "blank /system_ext/bin/a", OUT },
        { "blank /system_ext/bin/minidumpreader ", WORDS }, { "blank /system_ext/bin/minidumpreader2", OUT }, { "blank /system_ext/bin/minidumpreade", OUT }, { "blank /system_ext/bin/", OUT },
        { "blank /system_ext/bin/../bin/minidumpreader", OUT }, { "blank /system/system_ext/bin/minidumpreader", OUT }, { "blank /system/bin/minidumpreader", OUT },
        { "blank /system/lib64/lib_oplus_security.so.1", OUT }, { "blank /system/lib64/libc.so", OUT }, { "blank /system/lib/lib_oplus_security.so", OUT }, { "blank /system_ext/lib64/lib_oplus_security.so", OUT },
        { "blank /system_ext/bin/minidumpreader", NULL }, { "blank /system/lib64/lib_oplus_security.so", NULL }, { "blank /system_ext/etc/a.xml", NULL },
        { "overlay", WORDS }, { "overlay /product/app", WORDS }, { "overlay /product/app /my_a/app /my_b/app", WORDS }, { "overlay /product/app  /my_a", WORDS },
        { "overlay / /my_a", OUT }, { "overlay /system /my_a", OUT }, { "overlay /vendor/lib64 /my_a", OUT }, { "overlay /data/app /my_a", OUT }, { "overlay /dev /my_a", OUT }, { "overlay /productx /my_a", OUT },
        { "overlay /product/../vendor /my_a", OUT }, { "overlay /product/ /my_a", OUT }, { "overlay product/app /my_a", OUT }, { "overlay /my_ /my_a", OUT }, { "overlay /my_/a /my_a", OUT },
        { "overlay /my_company /my_a", OUT }, { "overlay /my_company/etc /my_a", OUT }, { "overlay /mnt/vendor/my_a /my_a", OUT }, { "overlay /system/.. /my_a", OUT },
        { "overlay /product/app /my_a:", OUT }, { "overlay /product/app :/my_a", OUT }, { "overlay /product/app /my_a::/my_b", OUT }, { "overlay /product/app ", OUT },
        { "overlay /product/app /my_a:/vendor/app", OUT }, { "overlay /product/app /my_a:/data/app", OUT }, { "overlay /product/app /my_a:/", OUT }, { "overlay /product/app /my_a:/system", OUT },
        { "overlay /product/app /my_a/../dev:/my_b", OUT }, { "overlay /product/app /mnt/vendor/my_:/my_b", OUT }, { "overlay /product/app /mnt/vendor/x:/my_b", OUT },
        { "overlay /product/app /my_a,upperdir=/my_b", OUT }, { "overlay /product/app /my_a\\:b", OUT }, { "overlay /product/app /proc/self/fd/3:/my_b", OUT },
        { "disable /system/etc/init/a.rc", WORDS }, { "disable /system/etc/init/a.rc a b", WORDS }, { "disable /system/etc/init/a.rc a/b", OUT }, { "disable /system/etc/init/a.rc ", OUT },
        { "disable /system/etc/init/a.xml a", OUT }, { "disable /vendor/etc/init/a.rc a", OUT }, { "disable /system/etc/a.rc a", OUT }, { "disable /system/x/etc/init/a.rc a", OUT },
        { "disable /product/etc/init a", OUT }, { "disable /system/etc/init/../a.rc a", OUT }, { "disable /etc/init/a.rc a", OUT }, { "diskx my_a /mnt/vendor/my_a", VERB },
        { "haptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type", NULL },
        { "give /odm/etc/camera", NULL }, { "give /odm/etc/camera/", OUT }, { "give /vendor/etc/camera", OUT }, { "give /odm/etc", OUT }, { "give", WORDS },
        { "app-back com.a.b", NULL }, { "app-back com.a_b.C1", NULL }, { "app-back", WORDS }, { "app-back com.a.b x", WORDS }, { "app-back abc", OUT }, { "app-back com.a.b;reboot", OUT }, { "app-back com.a.$b", OUT }, { "app-back com.a/b", OUT }, { "app-back ", OUT },
        { "haptics /my_product/etc/vibrator/effect_waveform.xml", WORDS }, { "haptics /etc/a.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type", OUT },
        { "haptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_richctap oplus.hardware.vibrator_xlinear_type", OUT },
        { "hapfiles /vendor/etc/awa .he a", "只有标准布局有这一行" },
        { "feature-off", WORDS }, { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml", WORDS }, { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml A b", WORDS },
        { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml Sharpness", NULL }, { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml ", OUT },
        { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml a\"b", OUT }, { "feature-off /my_product/vendor/etc/a.xml Sharpness", OUT }, { "feature-off /vendor/etc/fstab.ranchu Sharpness", OUT },
        { "file", WORDS }, { "file /mnt/vendor/my_company/a", WORDS }, { "file /mnt/vendor/my_company/a ", WORDS },
        { "file /mnt/vendor/my_company/ x", OUT }, { "file /mnt/vendor/my_company x", OUT }, { "file /mnt/vendor/my_companyx/a x", OUT }, { "file /mnt/vendor/my_a/a x", OUT },
        { "file /mnt/vendor/my_company/../a x", OUT }, { "file /mnt/vendor/my_company/a/.. x", OUT }, { "file /mnt/vendor/my_company//a x", OUT },
        { "file /mnt/vendor/my_company/build.prop x", OUT }, { "file /system/a x", OUT }, { "file /product/etc/sysconfig/com.vm.a.xml x", OUT },
        { "part a", WORDS }, { "part a /a", WORDS }, { "part a /a may x", WORDS }, { "part a /a maybe", OUT }, { "part a /a ", OUT }, { "part a /mnt/vendor/a may", NULL }, { "part a /a must", NULL }, { "part a /product/a/b may", NULL },
        { "part system /a may", OUT }, { "part vendor /a may", OUT }, { "part userdata /a may", OUT }, { "part a/b /a may", OUT }, { "part a / may", OUT }, { "part a /system may", OUT }, { "part a /vendor may", OUT }, { "part a /data may", OUT },
        { "part a /dev may", OUT }, { "part a /etc may", OUT }, { "part a /mnt may", OUT }, { "part a /mnt/vendor may", OUT }, { "part a /mnt/vendor/ may", OUT }, { "part a /mnt/vendor/.. may", OUT }, { "part a /mnt/vendor/a/b may", OUT },
        { "part a /product may", OUT }, { "part a /product/ may", OUT }, { "part a /product/../vendor may", OUT }, { "part a /vendor/a may", OUT }, { "part a /a/b may", OUT }, { "part a a may", OUT }, { "part a //a may", OUT }, { "part a /my_company may", NULL },
        { "link /mnt/vendor/a /a", OUT }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a", WORDS }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a /a", NULL }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a/b /a", NULL },
        { "part a /mnt/vendor/a may\nlink /mnt/vendor/ab /a", OUT }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a/../b /a", OUT }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a /data", OUT }, { "part a /mnt/vendor/a may\nlink /mnt/vendor/a /product/a", OUT },
        { "link /mnt/vendor/a /a\npart a /mnt/vendor/a may", OUT }, { "part a /mnt/vendor/a may\noverlay /product/app /mnt/vendor/a/app:/product/app", NULL }, { "part a /a may\noverlay /product/app /a:/product/app", NULL },
        { "part a /mnt/vendor/a may\nlink /mnt/vendor/a /b\noverlay /product/app /b/app:/product/app", NULL }, { "overlay /product/app /b/app:/product/app", OUT }, { "part a /mnt/vendor/a may\noverlay /product/app /mnt/vendor/b/app:/product/app", OUT },
        { "part a /mnt/vendor/a may\noverlay /product/app /mnt/vendor/a/../b:/product/app", OUT }, { "overlay /product/app /a:/product/app\npart a /a may", OUT }, { "part a /a may\noverlay /a /product/app:/a", OUT },
        { "layout standard\nlayout standard", VERB }, { "layout other", VERB }, { "\nlayout standard", VERB }, { "prop a=1\nlayout standard", VERB }, { "layout standard ", VERB },
    };
    // 前面都加一行 layout standard
    static const char STD[] = "标准布局没有这一行";
    static const struct { const char *line, *want; } PLAIN[] = {
        { "part a /mnt/vendor/a may\nlink /mnt/vendor/a /a\noverlay /product/app /a/app:/mnt/vendor/a/app:/product/app", NULL }, { "part system /a may", OUT }, { "part a /data may", OUT },
        { "app-back com.a.b", NULL }, { "prop a=1", NULL }, { "overlay /product/app /system_ext/app:/product/app", NULL }, { "group a::1:", NULL },
        { "disk my_a /mnt/vendor/my_a", STD }, { "empty /mnt/vendor/my_company", STD }, { "bind /mnt/vendor/my_a /my_a", STD }, { "blank /system_ext/etc/a.xml", STD },
        { "feature-off /my_product/vendor/etc/multimedia_display_feature_config.xml Sharpness", STD },
        { "haptics /my_product/etc/vibrator/effect_waveform.xml oplus.software.vibrator_lmvibrator oplus.software.vibrator_qcom_lmvibrator oplus.hardware.vibrator_xlinear_type", STD },
        { "hapfiles /vendor/etc/awa .he 10_back,A.b-c,x", NULL }, { "hapfiles /vendor/etc/awa .he", WORDS }, { "hapfiles /vendor/etc/awa .he a b", WORDS },
        { "hapfiles /vendor/etc/awa .he a,", OUT }, { "hapfiles /vendor/etc/awa .he ,a", OUT }, { "hapfiles /vendor/etc/awa .he a,,b", OUT }, { "hapfiles /vendor/etc/awa .he ..", OUT }, { "hapfiles /vendor/etc/awa .he a,.b", OUT },
        { "hapfiles /vendor/etc/awa .he a/b", OUT }, { "hapfiles /vendor/etc/awa .he 0123456789012345678901234567890123456789012345678901234567890", OUT }, { "hapfiles /vendor/etc/awa he a", OUT }, { "hapfiles /vendor/etc/awa ./he a", OUT },
        { "hapfiles /vendor/etc .he a", OUT }, { "hapfiles /vendor/etc/ .he a", OUT }, { "hapfiles /vendor/etc/.. .he a", OUT }, { "hapfiles /vendor/etc/a/b .he a", OUT }, { "hapfiles /system/etc/awa .he a", OUT }, { "hapfiles  .he a", OUT },
        { "file /product/etc/sysconfig/com.vm.a.xml x", NULL }, { "file /system_ext/etc/sysconfig/com.vm.a.xml x", NULL }, { "file /system/etc/sysconfig/com.vm.a.xml x", NULL },
        { "file /mnt/vendor/my_company/etc/sysconfig/com.vm.a.xml x", OUT }, { "file /product/etc/sysconfig/a.xml x", OUT }, { "file /product/etc/sysconfig/com.vm.xml x", OUT },
        { "file /product/etc/sysconfig/com.vm.a/b.xml x", OUT }, { "file /product/etc/sysconfig/com.vm./../a.xml x", OUT }, { "file /product/etc/sysconfig/com.vm.a.txt x", OUT },
        { "file /product/etc/build.prop x", OUT }, { "file /vendor/etc/sysconfig/com.vm.a.xml x", OUT }, { "file /product/etc/permissions/com.vm.a.xml x", OUT }, { "file /product/etc/sysconfig/com.vm.a.xml", WORDS },
    };
    for (size_t i = 0; i < sizeof WHOLE / sizeof WHOLE[0]; i++) try_plan(WHOLE[i].text, sprintf(plan, "%s", WHOLE[i].text), WHOLE[i].want);
    for (size_t i = 0; i < sizeof LINE / sizeof LINE[0]; i++) bad_line(LINE[i].line, LINE[i].want);
    for (size_t i = 0; i < sizeof PLAIN / sizeof PLAIN[0]; i++) try_plan(PLAIN[i].line, sprintf(plan, "vmrom 1\nlayout standard\n%s\nend\n", PLAIN[i].line), PLAIN[i].want);
    memcpy(plan, "vmrom 1\nprop a=\0b\nend\n", 22);
    try_plan("里面有 0 字节", 22, "不是普通的 ASCII");

    // 长度：刚好的能过，多一点就不行
    char line[500], a[300];
    memset(a, 'a', sizeof a);
    snprintf(line, sizeof line, "empty /mnt/vendor/my_%.60s", a); bad_line(line, NULL);
    snprintf(line, sizeof line, "empty /mnt/vendor/my_%.61s", a); bad_line(line, OUT);
    snprintf(line, sizeof line, "apex vndksrc /%.199s /system/apex b.apex", a); bad_line(line, NULL);
    snprintf(line, sizeof line, "apex vndksrc /%.200s /system/apex b.apex", a); bad_line(line, OUT);
    snprintf(line, sizeof line, "apex vndksrc /a /system/apex %.101s", a); bad_line(line, OUT);
    snprintf(line, sizeof line, "overlay /product/%.191s /my_a/%.194s", a, a); bad_line(line, NULL);
    snprintf(line, sizeof line, "overlay /product/%.192s /my_a", a); bad_line(line, OUT);
    snprintf(line, sizeof line, "overlay /product/app /my_a/%.195s:/my_b", a); bad_line(line, OUT);
    for (int over = 0; over < 2; over++) {
        size_t n = sprintf(line, "overlay /product/app /my_0");
        for (int i = 1; i < 32 + over; i++) n += sprintf(line + n, ":/my_%d", i);
        bad_line(line, over ? OUT : NULL);
    }
    for (int over = 0; over < 2; over++) {
        size_t n = sprintf(plan, "vmrom 1\n");
        for (int i = 0; i < 254 + over; i++) n += sprintf(plan + n, i % 3 ? "prop a%d=1\n" : i % 2 ? "\n" : "# %d\n", i);
        n += sprintf(plan + n, "end\n");
        try_plan(over ? "257 行" : "256 行", n, over ? "太多行" : NULL);
    }
    for (int over = 0; over < 2; over++) {
        size_t n = sprintf(plan, "vmrom 1\nprop a="), want = 64 * 1024 + over;
        memset(plan + n, 'x', want - n - 5);
        memcpy(plan + want - 5, "\nend\n", 5);
        try_plan(over ? "64 KB 多一个字节" : "刚好 64 KB", want, over ? "超过" : NULL);
    }
    return fails ? 1 : 0;
}
#endif

int main(int argc, char **argv) {
    which = argc > 1 ? argv[1] : "";
    setvbuf(stdout, NULL, _IONBF, 0);
    umask(022);   // 内核给 1 号进程的就是这个
#ifndef BASE
    if (!strcmp(which, "bad")) return bad_plans();
#endif
    int fd = open(R "/want.apex", O_RDONLY | O_CLOEXEC);
    want_n = fd < 0 ? -1 : read(fd, want_apex, sizeof want_apex);
    if (fd >= 0) close(fd);
    char *av[] = { "vinit", NULL };
    return vinit_main(1, av);
}
