// SELinux 严格模式：把真实的 system / vendor 挂到 /media（见 sel-test.sh），跑 setup_root 和 sel_setup，检查换过的文件和标签单子，
// 再 chroot 进去照单子改一遍标签（主机没开 SELinux，标签只是 tmpfs 上的扩展属性）。不启动虚拟机。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/utsname.h>

static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14-vm");
    return 0;
}
#define uname fake_uname
#define CMDLINE_PATH "/tmp/cmdline"
#define SDCARD_BIN "/tmp/rfs/sdcard-fuse"
#define SENS_SHIM "/tmp/rfs/vmsens.so"
#define GPU_DIR "/tmp/rfs/gpu"
#define BPF_DIR "/tmp/rfs/bpf"
#define DMA_HEAP "/tmp/dma_heap"
#define ION_DEV "/tmp/ion"
#define ION_SWITCH "/tmp/um_ion"
#define BINDER_FS "tmpfs"
#define SEL_DIR "/tmp/sel"
#define SEL_ROOTFS "ramfs"   // 冒充 initramfs
#define SEL_SELF "/tmp/self"
static int powered_off;
#define POWER_OFF() do { powered_off = 1; printf("关机\n"); fflush(stdout); _exit(7); } while (0)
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

static char list[64 * 1024];
static int has(const char *label, const char *path) {
    char l[400];
    snprintf(l, sizeof l, "\nu:object_r:%s:s0 %s\n", label, path);
    return strstr(list, l) != NULL;
}
static const char *xa(const char *path) {
    static char v[200];
    ssize_t n = lgetxattr(path, "security.selinux", v, sizeof v - 1);
    v[n > 0 ? n : 0] = 0;
    return v;
}

int main(int argc, char **argv) {
    int strict = argc > 2 && !strcmp(argv[2], "strict");
    (void)argv;
    umask(022);
    mount("tmpfs", NEWROOT "/mnt", "tmpfs", 0, NULL);
    mkdir(NEWROOT "/mnt/vendor", 0755);
    mkdir(NEWROOT "/mnt/vendor/my_company", 0755);
    mkdir(NEWROOT "/mnt/vendor/my_company/etc", 0755);
    write_file(NEWROOT "/mnt/vendor/my_company/etc/a.xml", "x", 1);
    CHECK(mount(NEWROOT "/mnt/vendor/my_company", NEWROOT "/oem", NULL, MS_BIND, NULL) == 0, "%s", strerror(errno));
    mount("tmpfs", NEWROOT "/dev", "tmpfs", 0, "mode=0755");
    mkdir(NEWROOT "/dev/block", 0755);
    write_file(NEWROOT "/dev/kgsl-3d0", "", 0);
    write_file(NEWROOT "/dev/loop-control", "", 0);
    // 冒充 rom_add()：把 /vendor/etc/vintf 照原样另搭一层，多一个文件，只读
    mkdir(NEWROOT "/debug_ramdisk/add", 0755);
    mount("tmpfs", NEWROOT "/debug_ramdisk/add", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755");
    write_file(NEWROOT "/debug_ramdisk/add/new.apex", "x", 1);
    mount(NULL, NEWROOT "/debug_ramdisk/add", NULL, MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL);
    CHECK(mount(NEWROOT "/debug_ramdisk/add", NEWROOT "/system/etc/security", NULL, MS_MOVE, NULL) == 0, "%s", strerror(errno));

    static char props[256 * 1024];
    int old = slurp(NEWROOT "/vendor/build.prop", props, sizeof props) > 0 && old_api_of(prop_sdk(props)) > 0;   // 老系统没有 GPU 直通
    int post = exists("/postinstall");   // 安卓 10 没有
    if (!post) umount2(NEWROOT "/oem", MNT_DETACH);
    setup_root(!old);
    if (post) {   // 厂商系统开完机后改属性的程序也在这个目录，rom_soc() 会绑上
        static char rc[1000];
        rom_n = 1;
        rom[0].verb = "prop";
        rom[0].w[0] = "ro.soc.model=vsoc_arm64";
        CHECK(rom_soc(rc, sizeof rc) > 0 && strstr(rc, strict ? " u:r:vm_ctl:s0 root root -- /postinstall/romsoc hide\n" : " u:r:bpfloader:s0 root root -- /postinstall/romsoc hide\n"), "%s", rc);
        rom_n = 0;
    }
    char *names[] = { "system", "vendor", "userdata", "init_boot" };
    fflush(stdout);
    int before = 0, after = 0;
    sel_mounts(); before = sel_n;
    sel_setup(names, 4);
    sel_mounts(); after = sel_n;
    if (!strict) {
        CHECK(before == after, "没开严格却多挂了 %d 个", after - before);
        CHECK(!exists("/postinstall/vmsel") && !exists("/oem/vmsel"), "不该有");
        printf("%s：%d 处不对\n", fails ? "FAIL" : "PASS", fails);
        return fails != 0;
    }
    list[0] = '\n';
    CHECK(slurp(post ? NEWROOT "/postinstall/labels" : NEWROOT "/oem/labels", list + 1, sizeof list - 1) > 0, "没有单子");
    CHECK(has("vendor_configs_file", "/vendor/etc/fstab.ranchu"), "%s", list);
    if (!old) CHECK(has("same_process_hal_file", "/vendor/lib64/hw/vulkan.ranchu.so"), "驱动");
    if (post) CHECK(has("system_file", "/oem"), "my_* 绑到别处的");
    CHECK(has("system_file", "/mnt/vendor/my_company"), "my_*");
    CHECK(has("gpu_device", "/dev/kgsl-3d0") && has("loop_control_device", "/dev/loop-control"), "设备");
    if (post) CHECK(has("bpfloader_exec", "/postinstall/bpfmaps") && access(NEWROOT "/postinstall/bpfmaps", X_OK) == 0, "bpfmaps");
    if (post) CHECK(has("bpfloader_exec", "/postinstall/romsoc") && access(NEWROOT "/postinstall/romsoc", X_OK) == 0, "romsoc");
    CHECK(post ? has("postinstall_mnt_dir", "/postinstall") : has("oemfs", "/oem") && has("bpfloader_exec", "/oem/vmsel"), "%s", list);
    CHECK(!strstr(list, " /dev\n") && !strstr(list, " /mnt\n") && !strstr(list, "/debug_ramdisk"), "底下几层不归这里管");
    // 盖过的文件一个不漏，没有留在 initramfs 上的程序
    int missed = 0, left = 0;
    for (int i = 0; i < sel_n; i++) {
        const char *p = sel_m[i].at + strlen(NEWROOT);
        char l[300];
        snprintf(l, sizeof l, "s0 %s\n", p);
        struct stat a;
        if (!sel_under(sel_m[i].at, NEWROOT) || strcmp(sel_m[i].type, "tmpfs") || !strcmp(sel_m[i].root, "/") || sel_under(p, "/dev") || sel_under(p, "/debug_ramdisk")) continue;
        if (!strstr(list, l)) { printf("    漏了 %s\n", p); missed++; }
        if (stat(sel_m[i].at, &a) < 0) printf("    看不到 %s\n", p);
    }
    for (int i = 0; i < sel_n; i++) {
        struct stat a;
        // 同一个位置先绑过 initramfs 的，上面要有一个 tmpfs 的
        if (strcmp(sel_m[i].type, "ramfs") || !sel_under(sel_m[i].at, NEWROOT) || stat(sel_m[i].at, &a) < 0 || !S_ISREG(a.st_mode)) continue;
        int over = 0;
        for (int k = i + 1; k < sel_n; k++) over |= !strcmp(sel_m[k].at, sel_m[i].at) && !strcmp(sel_m[k].type, "tmpfs");
        left += !over;
    }
    CHECK(!missed, "漏了 %d 个", missed);
    CHECK(!left, "还有 %d 个在 initramfs 上", left);
    char a[3], b[3];
    if (!old) CHECK(slurp(NEWROOT "/vendor/lib64/hw/vulkan.ranchu.so", a, 3) != 0 && !memcmp(a, "GP", 2), "驱动的内容");
    (void)b;

    static char rc[256 * 1024];
    char q[200];
    snprintf(q, sizeof q, NEWROOT "%s", init_rc());
    slurp(q, rc, sizeof rc);
    const char *first = strstr(rc, "\non early-init"), *run = strstr(rc, post ? "exec u:r:vm_ctl:s0 root root -- /postinstall/vmsel --labels" : "exec u:r:vm_ctl:s0 root root -- /oem/vmsel --labels");
    CHECK(run && first && run > first && run - first < 40, "要排在 early-init 最前面");
    const char *con = strstr(rc, "service console /system/bin/sh"), *lab = con ? strstr(con, "seclabel ") : NULL;
    CHECK(lab && !strncmp(lab, "seclabel u:r:vm_ctl:s0\n", 23), "控制台的域");
    CHECK(strstr(rc, "setprop sys.use_memfd true"), "以前的改动还在");

    // 照单子改标签：在新根里跑，和真的一样
    pid_t pid = fork();
    if (!pid) {
        if (chroot(NEWROOT) < 0 || chdir("/") < 0) _exit(9);
        _exit(sel_main());
    }
    int st = 0;
    waitpid(pid, &st, 0);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0, "状态 %#x", st);
    CHECK(!strcmp(xa(NEWROOT "/vendor/etc/fstab.ranchu"), "u:object_r:vendor_configs_file:s0"), "%s", xa(NEWROOT "/vendor/etc/fstab.ranchu"));
    if (post) CHECK(!strcmp(xa(NEWROOT "/oem/etc/a.xml"), "u:object_r:system_file:s0"), "%s", xa(NEWROOT "/oem/etc/a.xml"));
    const char *n1 = NEWROOT "/system/etc/security/new.apex";
    CHECK(!strcmp(xa(n1), "u:object_r:system_file:s0") || !strncmp(xa(n1), "u:object_r:system_", 18), "%s", xa(n1));
    CHECK(open(n1, O_WRONLY) < 0 && errno == EROFS, "改完要重新只读");
    CHECK(!exists("/postinstall/vmsel") && !exists("/oem/vmsel") && !exists("/oem/labels"), "用完要删掉");
    if (post) CHECK(!strcmp(xa(NEWROOT "/postinstall/bpfmaps"), "u:object_r:bpfloader_exec:s0"), "%s", xa(NEWROOT "/postinstall/bpfmaps"));
    printf("%s：%d 处不对\n", fails ? "FAIL" : "PASS", fails);
    return fails != 0;
}
