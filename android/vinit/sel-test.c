// SELinux 严格模式：把真实的 system / vendor 挂到 /media（见 sel-test.sh），跑 setup_root 和 sel_setup，检查换过的文件和标签单子，
// 再 chroot 进去照单子改一遍标签（主机没开 SELinux，标签只是 tmpfs 上的扩展属性）。不启动虚拟机。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/utsname.h>

static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14");
    return 0;
}
#define uname fake_uname
#define CMDLINE_PATH "/tmp/cmdline"
#define SDCARD_BIN "/tmp/rfs/sdcard-fuse"
#define SENS_SHIM "/tmp/rfs/vmsens.so"
#define VIB_PROG "/tmp/rfs/vmvib"
#define QPERF_SHIM "/tmp/rfs/vmqperf.so"
#define GPU_DIR "/tmp/rfs/gpu"
#define BPF_DIR "/tmp/rfs/bpf"
#define ROM_DIR "/tmp/romdir"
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
    int std = argc > 2 && !strcmp(argv[2], "std"), strict = std || (argc > 2 && !strcmp(argv[2], "strict"));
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
    write_file(NEWROOT "/dev/block/zram0", "", 0);   // 冒充 zram_start()
    // 冒充 rom_add()：把 /vendor/etc/vintf 照原样另搭一层，多一个文件，只读
    mkdir(NEWROOT "/debug_ramdisk/add", 0755);
    mount("tmpfs", NEWROOT "/debug_ramdisk/add", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755");
    write_file(NEWROOT "/debug_ramdisk/add/new.apex", "x", 1);
    mount(NULL, NEWROOT "/debug_ramdisk/add", NULL, MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL);
    CHECK(mount(NEWROOT "/debug_ramdisk/add", NEWROOT "/system/etc/security", NULL, MS_MOVE, NULL) == 0, "%s", strerror(errno));

    // 冒充 rom_do_overlay()：两处，后一处里面还盖着一个文件。product 不是单独分区的（GSI）没有
    struct stat ps;
    int lay = !std && lstat(NEWROOT "/product", &ps) == 0 && S_ISDIR(ps.st_mode) && exists("/product/app") && exists("/product/etc");
    if (lay) {
        mkdir(NEWROOT "/mnt/vendor/my_company/app", 0755);
        write_file(NEWROOT "/mnt/vendor/my_company/app/vm.apk", "x", 1);
        static const char O[] = "redirect_dir=nofollow,userxattr,lowerdir=" NEWROOT "/mnt/vendor/my_company/%s:" NEWROOT "/product/%s";
        for (int i = 0; i < 2; i++) {
            char o[300], at[100];
            snprintf(o, sizeof o, O, i ? "etc" : "app", i ? "etc" : "app");
            snprintf(at, sizeof at, NEWROOT "/product/%s", i ? "etc" : "app");
            CHECK(mount("vm", at, "overlay", MS_RDONLY, o) == 0, "%s：%s", at, strerror(errno));
        }
        write_file(NEWROOT "/debug_ramdisk/over.xml", "y", 1);
        CHECK(mount(NEWROOT "/debug_ramdisk/over.xml", NEWROOT "/product/etc/a.xml", NULL, MS_BIND, NULL) == 0, "%s", strerror(errno));
    }

    // 高通性能库的替身：有那个类的厂商系统才换
    int qp = exists("/system/framework/QPerformance.jar") && exists("/system_ext/lib64/libqti_performance.so");
    rom_root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC);
    rom_qperf();

    // 标准布局：属性接在 product 的 build.prop 后面，小文件往 etc/sysconfig 里添，两个都添（后一个在前一个搭的那层上面再搭）；
    // 后面 setup_root() 里 id.h 还会在同一个 build.prop 上再绑一层，这里先自己绑一次代替
    static const char SP[] = "/product/etc/build.prop", SA[] = "/product/etc/sysconfig/com.vm.a.xml", SB[] = "/product/etc/sysconfig/com.vm.b.xml";
    if (std) {
        rom_std = 1, rom_hidl_on = 1;   // 顺便当作补上了 hwservicemanager：多一条规则
        static const char T1[] = "ro.vm.std=1\n", T2[] = "ro.vm.std=2\n";
        rom_props_std(T1, sizeof T1 - 1, "1 条");
        rom_do_file_std(SA, "<config>a</config>");
        rom_do_file_std(SB, "<config>b</config>");
        CHECK(id_append(SP, "id-product.prop", T2, sizeof T2 - 1, 0600) == 0, "%s", strerror(errno));
        CHECK(rom_ok == 3 && !rom_warn, "ok=%d warn=%d", rom_ok, rom_warn);
        // 厂商自己读波形文件的触感：vibrator() 里另搭一层 /vendor/etc
        static struct rom_line hap = { .verb = "hapfiles", .w = { "/vendor/etc/awa", ".he", "10_back,D_click" } };
        rom[0] = hap, rom_n = 1;
    }

    static char props[256 * 1024];
    int old = slurp(NEWROOT "/vendor/build.prop", props, sizeof props) > 0 && old_api_of(prop_sdk(props)) > 0;   // 老系统没有 GPU 直通
    int post = exists("/postinstall");   // 安卓 10 没有
    if (!post) umount2(NEWROOT "/oem", MNT_DETACH);
    const int adreno = !old && !std;   // 两种直通各走一遍
    // 安全密钥服务：底座是认识的那份才换（tee.h）
    static char *const DK[] = { "system", "vendor", "userdata", "init_boot" };
    mkdir(NEWROOT "/dev/vmkeys", 0711);
    write_file(NEWROOT "/dev/vmkeys/km", "", 0), write_file(NEWROOT "/dev/vmkeys/att", "", 0), write_file(NEWROOT "/dev/vmkeys/gk", "", 0);
    tee_start(DK, 4);
    const int rkp = !old && !strstr(slurp(NEWROOT TEE_KM_XML, props, sizeof props) > 0 ? props : "IRemotelyProvisionedComponent", "IRemotelyProvisionedComponent");
    setup_root(old ? GPU_NONE : adreno ? GPU_ADRENO : GPU_TURNIP);
    if (post) CHECK(mount(BPF_DIR, NEWROOT "/postinstall", NULL, MS_BIND, NULL) == 0, "%s", strerror(errno));
    if (post) {   // 改 ro.soc.model 的那几条：宽容时和以前一个字不差，严格时换个写得了属性的域
        static struct rom_line soc = { .verb = "prop", .w = { "ro.soc.model=vsoc_arm64" } };
        static char got[1200], want[1200];
        rom[0] = soc, rom_n = 1;
        size_t n = rom_soc(got, sizeof got), k = 0;
        rom_n = 0;
        static const char *const ON[][2] = { { "sys.boot_completed=1", "hide" }, { "init.svc.zygote=restarting", "show" }, { "sys.system_server.start_count=*", "show" }, { "init.svc.surfaceflinger=restarting", "show" } };
        for (int i = 0; i < 4; i++) k += snprintf(want + k, sizeof want - k, "\non property:%s\n    exec_background u:r:%s:s0 root root -- /postinstall/romsoc %s\n", ON[i][0], strict ? "vm_ctl" : "bpfloader", ON[i][1]);
        CHECK(n == k && !strcmp(got, want), "%s", got);
    }
    // 安卓 17 放视频的补丁（swcodecui.c）：36 起、vendor 只有 gralloc 3 才接，严格时换成控制台的域
    int sdk = slurp(NEWROOT "/system/build.prop", props, sizeof props) > 0 ? prop_int(props, "ro.build.version.sdk") : 0;
    char want_ui[200];
    snprintf(want_ui, sizeof want_ui, "\non post-fs-data\n    exec u:r:%s:s0 root root -- /postinstall/swcodecui %d\n", strict ? "vm_ctl" : "bpfloader", sdk);
    slurp(NEWROOT "/system/etc/init/hw/init.rc", props, sizeof props);
    CHECK(!!strstr(props, want_ui) == (!old && sdk > 35 && old_gralloc_only()) && !!strstr(props, "swcodecui") == !!strstr(props, want_ui), "sdk %d：swcodecui 接得不对", sdk);
    // 手机自带的驱动：开完机看一眼是不是全黑，严格时也要换成控制台的域（别的域截不了屏）
    snprintf(want_ui, sizeof want_ui, "\n    oneshot\n    seclabel u:r:%s:s0\n\non property:sys.boot_completed=1\n    start vm-gpulook\n", strict ? "vm_ctl" : "bpfloader");
    CHECK(!!strstr(props, want_ui) == adreno && !!strstr(props, "\nservice vm-gpulook /system/bin/sh -c \"sleep 8;") == adreno, "看全黑的那段接得不对");
    char *names[] = { "system", "vendor", "userdata", "init_boot" };
    fflush(stdout);
    int before = 0, after = 0;
    sel_mounts(); before = sel_n;
    parts_ready = 1, parts_disk = 'e';   // 冒充 parts_mount()
    for (int k = 0; k < PARTS_N; k++) parts_no[k] = k + 1;
    rom_on = std;   // 到这里才当成厂商系统：只看「只记录不拦」的名单（sel_soft.h），别的改动 rom-test 管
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
    if (adreno) CHECK(has("vendor_file", "/vendor/lib64/soundfx") && has("same_process_hal_file", "/vendor/lib64/soundfx/vulkan.adreno.so") && has("same_process_hal_file", "/vendor/lib64/soundfx/libvulkan_vm.so") &&
                      strstr(list, "s0 /vendor/lib64/soundfx\n") < strstr(list, " /vendor/lib64/soundfx/vulkan.adreno.so\n"), "手机的驱动那个目录：%s", list);
    if (qp) CHECK(has("system_lib_file", "/system/lib64/libcompiler_rt.so") && !strstr(list, "/libqti_performance.so"), "性能库替身的标签");   // 挪过去的那个还在它自己的分区里，标签没变
    if (exists(VIB_RC)) CHECK(has("hal_vibrator_default_exec", VIB_HAL) && has("vendor_configs_file", VIB_RC), "振动服务的标签");
    if (rkp) CHECK(has("hal_keymint_default_exec", TEE_BIN.path) && has("vendor_configs_file", TEE_KM_RC) && has("vendor_configs_file", TEE_KM_XML), "keymint 的标签：%s", list);
    CHECK(has("vm_keys", "/dev/vmkeys") && has("vm_keys", "/dev/vmkeys/km") && has("vm_keys", "/dev/vmkeys/att") && has("vm_keys", "/dev/vmkeys/gk"), "密钥的标签");
    CHECK(slurp(NEWROOT "/vendor/etc/selinux/vendor_file_contexts", props, sizeof props) > 0 && strstr(props, "\n/dev/block/ubde1 u:object_r:metadata_block_device:s0\n") &&
          strstr(props, "\n/dev/block/ubde2 u:object_r:misc_block_device:s0\n") && !strstr(props, "/dev/block/ubde3 "), "底层分区的标签（frp 从 v183.1 起不给）");
    if (post) CHECK(has("system_file", "/oem"), "my_* 绑到别处的");
    CHECK(has("system_file", "/mnt/vendor/my_company"), "my_*");
    if (std && exists(VIB_RC)) CHECK(has("vendor_configs_file", "/vendor/etc") && has("vendor_configs_file", "/vendor/etc/awa"), "放波形文件的目录：%s", list);
    if (std) CHECK(has("system_file", SP) && has("system_file", SA) && has("system_file", SB) && has("system_file", "/product/etc/sysconfig"), "%s", list);
    // 标准布局留着「有指纹」：vendor 自己那份没有盖，标签也就不用改
    if (!old) CHECK(!!strstr(list, "/android.hardware.fingerprint.xml\n") == !std && slurp(NEWROOT "/vendor/etc/permissions/android.hardware.fingerprint.xml", props, sizeof props) > 0 && !!strstr(props, "unavailable-feature") == !std, "指纹功能");
    // 标准布局留着「有蓝牙」，状态是关：控制台的域去关，也由它去改回来
    if (!old) CHECK(has("vendor_configs_file", ROM_BT_XML) && slurp(NEWROOT ROM_BT_XML, props, sizeof props) > 0 && !!strstr(props, "unavailable-feature") == !std, "蓝牙功能");
    CHECK(has("gpu_device", "/dev/kgsl-3d0") && has("loop_control_device", "/dev/loop-control"), "设备");
    if (post) CHECK(has("bpfloader_exec", "/postinstall/bpfmaps") && access(NEWROOT "/postinstall/bpfmaps", X_OK) == 0, "bpfmaps");
    if (post) CHECK(has("bpfloader_exec", "/postinstall/romsoc") && access(NEWROOT "/postinstall/romsoc", X_OK) == 0, "romsoc");
    if (post) CHECK(has("bpfloader_exec", "/postinstall/swcodecui") && access(NEWROOT "/postinstall/swcodecui", X_OK) == 0, "swcodecui");
    CHECK(has("ram_device", "/dev/block/zram0"), "zram0");
    if (lay) CHECK(strstr(list, "\noverlay /product/app /mnt/vendor/my_company/app:/product/app\n") && !strstr(list, "overlay /product/etc "), "%s", list);
    if (lay) CHECK(has("system_file", "/product/etc/a.xml"), "叠加里面盖着的文件");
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
    const char *con = strstr(rc, "service vm-console /system/bin/sh"), *lab = con ? strstr(con, "seclabel ") : NULL;
    CHECK(lab && !strncmp(lab, "seclabel u:r:vm_ctl:s0\n", 23), "控制台的域");
    CHECK(strstr(rc, "setprop sys.use_memfd true"), "以前的改动还在");
    const char *off = strstr(rc, "\nservice vm-btset /system/bin/sh -c \""), *off2 = off ? strstr(off, "\nservice vm-btoff /system/bin/sh -c \"") : NULL, *und = strstr(rc, "exec u:r:vm_ctl:s0 root root -- /system/bin/sh -c \"echo '<permissions>");
    CHECK(!!off == std && !!und == std && (!std || (off2 && strstr(off, "\n    seclabel u:r:vm_ctl:s0\n") < off2 && strstr(off2, "\n    seclabel u:r:vm_ctl:s0\n") && !strstr(off, "u:r:shell:s0") && !strstr(rc, "    write " ROM_BT_XML))), "蓝牙的开机脚本");
    if (und) {   // 真跑一遍那条 echo：引号套了三层
        char sh[600], got[300];
        const char *s = strstr(und, "-c \"") + 4, *to = strstr(s, "> /vendor/");
        if (snprintf(sh, sizeof sh, "%.*s> " NEWROOT "%.*s", (int)(to - s), s, (int)strcspn(to + 2, "\""), to + 2) >= (int)sizeof sh) return 1;
        CHECK(system(sh) == 0 && slurp(NEWROOT ROM_BT_XML, got, sizeof got) > 0 && !strcmp(got, "<permissions><unavailable-feature name='android.hardware.bluetooth' /><unavailable-feature name='android.hardware.bluetooth_le' /></permissions>\n"), "%s → %s", sh, got);
    }

    // 照单子改标签：在新根里跑，和真的一样
    pid_t pid = fork();
    if (!pid) {
        if (chroot(NEWROOT) < 0 || chdir("/") < 0) _exit(9);
        _exit(sel_main());
    }
    int st = 0;
    waitpid(pid, &st, 0);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0, "状态 %#x", st);
    if (qp) CHECK(slurp(NEWROOT "/system/lib64/libcompiler_rt.so", a, 3) != 0 && !memcmp(a, "QP", 2) && !strcmp(xa(NEWROOT "/system/lib64/libcompiler_rt.so"), "u:object_r:system_lib_file:s0") &&
                  strstr(xa(NEWROOT "/system_ext/lib64/libqti_performance.so"), ":system_lib_file:s0"), "%s", xa(NEWROOT "/system_ext/lib64/libqti_performance.so"));
    CHECK(!strcmp(xa(NEWROOT "/vendor/etc/fstab.ranchu"), "u:object_r:vendor_configs_file:s0"), "%s", xa(NEWROOT "/vendor/etc/fstab.ranchu"));
    if (std && exists(VIB_RC)) {
        static const char *const F[] = { "/vendor/etc", "/vendor/etc/awa", "/vendor/etc/awa/10_back.he", "/vendor/etc/awa/D_click.he", "/vendor/etc/group", "/vendor/etc/init" };
        for (int i = 0; i < 6; i++) {
            snprintf(q, sizeof q, NEWROOT "%s", F[i]);
            CHECK(!strcmp(xa(q), "u:object_r:vendor_configs_file:s0"), "%s 是 %s", F[i], xa(q));
        }
        CHECK(open(NEWROOT "/vendor/etc/new", O_WRONLY | O_CREAT, 0644) < 0 && errno == EROFS && !mkdir(NEWROOT "/vendor/etc/awa/new.he", 0755), "只有放名字的那个目录写得了");
    }
    if (std) {
        int bt = open(NEWROOT ROM_BT_XML, O_WRONLY);   // 退路要改它：不能跟着变成只读
        CHECK(bt >= 0 && !strcmp(xa(NEWROOT ROM_BT_XML), "u:object_r:vendor_configs_file:s0"), "%s", xa(NEWROOT ROM_BT_XML));
        if (bt >= 0) close(bt);
        static const char *const F[] = { SP, SA, SB, "/product/etc/sysconfig" };
        for (int i = 0; i < 4; i++) {
            snprintf(q, sizeof q, NEWROOT "%s", F[i]);
            CHECK(!strcmp(xa(q), "u:object_r:system_file:s0"), "%s 是 %s", F[i], xa(q));
        }
        slurp(NEWROOT "/product/etc/build.prop", props, sizeof props);
        const char *one = strstr(props, "\nro.vm.std=1\n"), *two = strstr(props, "\nro.vm.std=2\n");
        CHECK(one && two && one < two && !two[13] && strstr(props, "ro.product.build.version.sdk="), "原来的、我们的、后绑的，按先后");
        CHECK(open(NEWROOT "/product/etc/sysconfig/new", O_WRONLY | O_CREAT, 0644) < 0 && errno == EROFS, "改完要重新只读");
        int n = 0;
        DIR *d = opendir(NEWROOT "/product/etc/sysconfig");
        for (struct dirent *e; d && (e = readdir(d));) n += e->d_name[0] != '.';
        if (d) closedir(d);
        CHECK(n > 2, "原来的名单也要在，只有 %d 个", n);
    }
    if (lay) {   // 重挂过：来源里没有 NEWROOT 了，两层的东西都还在；里面盖着文件的那处没有动
        static char m[512 * 1024];
        slurp("/proc/self/mountinfo", m, sizeof m);
        CHECK(strstr(m, ",lowerdir=/mnt/vendor/my_company/app:/product/app") && !strstr(m, "lowerdir=" NEWROOT "/mnt/vendor/my_company/app:"), "没有重挂");
        CHECK(strstr(m, "lowerdir=" NEWROOT "/mnt/vendor/my_company/etc:"), "不该重挂");
        int n = 0;
        DIR *d = opendir(NEWROOT "/product/app");
        for (struct dirent *e; d && (e = readdir(d));) n += e->d_name[0] != '.';
        if (d) closedir(d);
        CHECK(exists("/product/app/vm.apk") && n > 1, "两层的都要在，只有 %d 个", n);
        CHECK(open(NEWROOT "/product/app/new", O_WRONLY | O_CREAT, 0644) < 0 && errno == EROFS, "%s", strerror(errno));
        CHECK(!strcmp(xa(NEWROOT "/product/app/vm.apk"), "u:object_r:system_file:s0"), "%s", xa(NEWROOT "/product/app/vm.apk"));
        CHECK(slurp(NEWROOT "/product/etc/a.xml", a, 3) == 1 && *a == 'y', "里面盖着的还在");
        // init 后来又在同一个地方挂了一层：不能卸
        mount("tmpfs", NEWROOT "/product/app", "tmpfs", 0, NULL);
        write_file(NEWROOT "/product/app/mine", "z", 1);
        if (!(pid = fork())) {
            char arg[] = "/product/app /mnt/vendor/my_company/app:/product/app";
            if (mount("proc", NEWROOT "/proc", "proc", 0, NULL) < 0 || chroot(NEWROOT) < 0 || chdir("/") < 0) _exit(9);
            _exit(sel_again(arg) < 0 && errno == EBUSY ? 0 : 1);
        }
        waitpid(pid, &st, 0);
        CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0 && exists("/product/app/mine"), "状态 %#x", st);
    }
    if (post) CHECK(!strcmp(xa(NEWROOT "/oem/etc/a.xml"), "u:object_r:system_file:s0"), "%s", xa(NEWROOT "/oem/etc/a.xml"));
    const char *n1 = NEWROOT "/system/etc/security/new.apex";
    CHECK(!strcmp(xa(n1), "u:object_r:system_file:s0") || !strncmp(xa(n1), "u:object_r:system_", 18), "%s", xa(n1));
    CHECK(open(n1, O_WRONLY) < 0 && errno == EROFS, "改完要重新只读");
    CHECK(!exists("/postinstall/vmsel") && !exists("/oem/vmsel") && !exists("/oem/labels"), "用完要删掉");
    if (post) CHECK(!strcmp(xa(NEWROOT "/postinstall/bpfmaps"), "u:object_r:bpfloader_exec:s0"), "%s", xa(NEWROOT "/postinstall/bpfmaps"));
    printf("%s：%d 处不对\n", fails ? "FAIL" : "PASS", fails);
    return fails != 0;
}
