// vinit：虚拟机的「第一阶段启动程序」，代替安卓镜像自带的第一阶段 init。
//
// 真手机上，第一阶段 init 从 super 分区（device-mapper）里找到 system、vendor……挂载好，再交给
// /system/bin/init 做第二阶段。虚拟机的磁盘是几个独立的 ubd 设备，没有 super 分区，所以这一步自己做：
//
//   1. 按内核命令行的 vm.disks=名字,名字,… 依次把 /dev/ubda、ubdb… 挂到新根的对应位置（第一个是根，system-as-root）
//      文件系统类型看超级块自动认（ext4 / erofs / f2fs），所以导入的 GSI（多为 ext4）和原版 erofs 都能挂
//   2. 在新根里准备 /dev（tmpfs + 必需的设备节点）、/proc、/sys、selinuxfs、/mnt 等——和 AOSP 的 FirstStageMain 一致
//   3. 用我们的 fstab 替换 vendor 里的（原版 /data 要「元数据加密」，需要主线内核没有的 dm-default-key）；
//      命令行里的 vm.prop.<名字>=<值> 追加到 vendor 的 build.prop
//      另外给 VINTF 补内核条目，让系统不弹「设备出现内部问题」（命令行 vm.vintf_kernel=0 关掉，见 vintf_cover_matrix）
//      还有 USB：声明 android.hardware.usb.accessory 让 system_server 启动 usb 服务（设置要用 UsbManager，命令行 vm.usb_service=0 关掉，见 usb_feature_on）
//   4. 控制台总是启动（user 版 GSI 的 init.rc 只在 debuggable 时启动）；没有 /system/xbin/su 时
//      控制台以 root 运行，并在 mkshrc 末尾加一个 su 函数（只在这个控制台里定义），让 App 发的「su 0 …」照常工作
//   5. 切换根目录，清空环境变量，exec /system/bin/init selinux_setup
//
// 也能开谷歌官方的安卓 10–13 模拟器镜像（system 和 vendor 是同一套，见 old_api 一段）：缺的目录、服务名、文件位置都不一样，
// 差别只在 vendor 的版本低于 34 时生效，14 起的开机过程不变。
//
// GSI 应急（默认关）：命令行 vm.bpf_skip=1 时，把 init 里的 `exec_start bpfloader` 换成 `setprop bpf.progs_loaded 1`（不是修复，见 bpf_skip_on）。
// 调试用（C3 同址模式测试，App 不传）：vm.cohost_selftest=<程序>[,参数…] 在第 1 步之前先跑一个测试程序，
// 见 selftest()。
// GPU 直通（docs/gpu-turnip.md）：vm.gpu=turnip 时把 App 拼在 initramfs 里的 Turnip 驱动盖到 vulkan.ranchu.so 上，不通就打
// 「VMGPU FAIL <原因>」然后关机，见 gpu_check()；vm.gpu=adreno 换成手机自带的高通驱动（docs/gpu-adreno.md），见 gpu_adreno_dir()；vm.gpu.selftest=1|only 时跑 GPU 自检（only 跑完关机），见 gpu_selftest()。
// 内核能力：vm.kcheck=only 时只跑 /kcheck 就关机，见 kernel_check()。
// 厂商整套系统：App 在 initramfs 里放了 /rom/plan 时照它挂 /my_product 这些分区，见 rom.h。
// 手机信息：App 在 initramfs 里放了 /id/props 时把型号、序列号追加到最后读的那份 build.prop，虚拟基带也由它打开，见 id.h。
// 补空的 BPF 表：安卓 15 起，bpfloader 后面接着跑 /bpf/bpfmaps，见 bpf_maps_rc()。
// 屏幕刷新率（docs/refresh-rate.md）：vm.fps.modes=1 时给 vendor 的 hwc3 换上改了六条指令的副本；vm.vsync=1 时再改六条，让它跟着
// 手机的 vsync；GPU 直通时也要改它（等栅栏）；厂商系统另改两条，调亮度不再回「不支持」（vm.hwc.bright=0 不改）；
// vm.hwc.compose=1 时图层交给渲染器一次画完，再有 vm.hwc.video=1 时普通视频也算。见 hwc_patch()。
// 振动：vm.vib=<手机的马达会什么> 时把底座的振动服务换成 vmvib，见 vibrator()。
// 压缩内存：vm.zram=<MB> 时把 zram0 建成交换区，见 zram.h。
// 底层分区 metadata、misc、frp：vm.disks 里有 parts 这块盘时挂上，见 parts.h。
// 给合成服务多留一个周期：vm.sf.depth=<一个周期几纳秒> 时加七条属性，见 sftiming.h。
//
// 编译：静态链接（它运行在虚拟机里，用什么 C 库都行）。
// 出错时打印原因并停住，不让内核 panic 刷掉日志。

#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <net/if.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#include "../../bench/native/kgsl_uapi_min.h"
#include "../gpu/include/vmbuf_uapi.h"

#ifndef NEWROOT   // 离线测试（vintf-test.sh）用 -DNEWROOT 换成临时目录
#define NEWROOT "/newroot"
#endif
#ifndef CMDLINE_PATH   // 离线测试也可以换成临时文件
#define CMDLINE_PATH "/proc/cmdline"
#endif
#ifndef POWER_OFF   // 离线测试换成退出进程
#define POWER_OFF() reboot(RB_POWER_OFF)
#endif
#ifndef GPU_DIR     // App 拼进 initramfs 的目录：libvulkan_vm.so，自检那次还有 gpu-hello
#define GPU_DIR "/gpu"
#endif
#ifndef DEV_DIR     // 切换根目录之前的 devtmpfs
#define DEV_DIR "/dev"
#endif
#ifndef KCHECK      // 内核能力自测程序
#define KCHECK "/kcheck"
#endif
#ifndef BPF_DIR     // 里面只有 bpfmaps、romsoc、swcodecui
#define BPF_DIR "/bpf"
#endif
#define UBD_MAJOR 98

static void say(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    // 第二阶段之前没有 logd，直接写内核日志（会出现在控制台），失败就写标准输出
    int fd = open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
    if (fd >= 0) {
        dprintf(fd, "<6>vinit: %s\n", buf);
        close(fd);
    } else {
        printf("vinit: %s\n", buf);
        fflush(stdout);
    }
}

static void die(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    say("失败：%s（errno %d %s）", buf, errno, strerror(errno));
    for (;;) pause();
}

// ---- 安卓 10–13 ----
// 这几个版本只能开官方模拟器的整套镜像，和 14 起的差别按 vendor 的 API 版本分：29–33 时是这个数，其余（14 起、认不出）是 0。
// 所有「旧版才做」的事都要先看它，这样 14 起走的路和以前完全一样。
static int old_api;

// 用户打开了虚拟基带，并且要改的都改成了（见 id.h 的 id_modem）：基带服务不停，清单里的基带接口不删
static int with_modem;
#define RADIO_HAL (with_modem ? "（留着基带接口）" : "android.hardware.radio")

// 从 build.prop 文本里取一个整数，没有返回 0
static int prop_int(const char *text, const char *key) {
    size_t n = strlen(key);
    for (const char *p = text; (p = strstr(p, key)); p += n)
        if ((p == text || p[-1] == '\n') && p[n] == '=') return atoi(p + n + 1);
    return 0;
}

static int prop_sdk(const char *text) { return prop_int(text, "ro.vendor.build.version.sdk"); }

static int old_api_of(int sdk) { return sdk >= 29 && sdk <= 33 ? sdk : 0; }

static int exists(const char *path) {
    char p[256];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    return access(p, F_OK) == 0;
}

// 安卓 11 起在 /system/etc/init/hw，10 在根目录
static const char *init_rc(void) {
    return old_api && !exists("/system/etc/init/hw/init.rc") ? "/init.rc" : "/system/etc/init/hw/init.rc";
}

static void must_mount(const char *src, const char *dst, const char *type, unsigned long flags, const char *data) {
    mkdir(dst, 0755);
    if (mount(src, dst, type, flags, data) < 0) die("mount %s -> %s (%s)", src, dst, type);
}

static void node(const char *path, mode_t mode, int maj, int min) {
    if (mknod(path, mode, makedev(maj, min)) < 0 && errno != EEXIST) die("mknod %s", path);
}

// 读内核命令行里 key= 的值；out 为 NULL 时只看有没有这个参数（只写 key 的开关也算）
static int cmdline_get(const char *key, char *out, size_t sz) {
    char buf[4096];
    int fd = open(CMDLINE_PATH, O_RDONLY);
    if (fd < 0) return 0;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    size_t kl = strlen(key);
    for (char *p = strtok(buf, " \n"); p; p = strtok(NULL, " \n")) {
        if (!out && !strcmp(p, key)) return 1;
        if (!strncmp(p, key, kl) && p[kl] == '=') {
            if (out) snprintf(out, sz, "%s", p + kl + 1);
            return 1;
        }
    }
    return 0;
}

// vm.cohost_selftest=<程序>[,参数,…]：挂分区之前 fork + exec 这个程序（比如 vinit.cpio 里的 /cohost-hello），
// 等它退出，打印「vinit: selftest exit N」，然后照常往下开机；再加 vm.cohost_selftest_poweroff 就测完关机（UML 退出）。
// 不用安卓镜像、几分钟一次：vinit 自己是普通进程，同址测试可以由启动参数决定它起的程序怎么跑（C3 计划 T1/R1）；
// 不开同址时就是对照组，证明测试程序本身没问题（cohost-hello 退出 42）。
// 参数用逗号隔开：参数经 qemu-test.sh 的 run.sh 和 UML 拼接 argv 到命令行，引号保不住，空格会把它拆成别的启动参数。
// 环境和内核里 cohost_test 起 /cohost-hello 时一样（cohost-sh.sh 检查 COHOST 能一路传下去），值标出是 vinit 起的。
// App 自己不传这两个参数（手机上要试就写进开发者选项的「附加内核参数」，见 docs/cohost.md）；不认识的参数 vinit 本来就不管。
static void selftest(void) {
    char val[512];
    if (!cmdline_get("vm.cohost_selftest", val, sizeof val) || !val[0]) return;
    char *argv[16];
    int argc = 0;
    char *save;
    for (char *a = strtok_r(val, ",", &save); a && argc < 15; a = strtok_r(NULL, ",", &save)) argv[argc++] = a;
    argv[argc] = NULL;
    char *envp[] = {"HOME=/", "COHOST=vinit", NULL};
    say("selftest %s（%d 个参数）", argv[0], argc - 1);
    pid_t pid = fork();
    if (pid == 0) {
        // 标准输入输出是 pid 1 的 /dev/console（内核自带的 initramfs 里有这个节点），子进程照用
        execve(argv[0], argv, envp);
        say("selftest exec %s 失败（%s）", argv[0], strerror(errno));
        _exit(127);
    }
    if (pid < 0) {
        say("selftest fork 失败（%s）", strerror(errno));
    } else {
        int st;
        pid_t r;
        // 测试程序留下的孤儿进程也归 pid 1，这里只等它本身
        while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
            ;
        if (r != pid) say("selftest waitpid 失败（%s）", strerror(errno));
        else if (WIFEXITED(st)) say("selftest exit %d", WEXITSTATUS(st));
        else say("selftest signal %d", WTERMSIG(st));
    }
    if (cmdline_get("vm.cohost_selftest_poweroff", NULL, 0)) {
        say("selftest 完，关机");
        sync();
        reboot(RB_POWER_OFF);
        die("关机");
    }
}

// 把镜像里的文件拷到 tmpfs，末尾追加一段，再绑定回原位置（镜像不改）
static void append_file(const char *file, const char *copy, const char *extra, size_t used) {
    char src[128], dst[128];
    snprintf(src, sizeof src, NEWROOT "%s", file);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s", copy);
    int in = open(src, O_RDONLY | O_CLOEXEC);
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (in < 0 || out < 0) die("复制 %s", src);
    char buf[8192];
    ssize_t n;
    while ((n = read(in, buf, sizeof buf)) > 0)
        if (write(out, buf, n) != n) die("写 %s", dst);
    static const char hdr[] = "\n# vinit 追加\n";
    if (write(out, hdr, sizeof hdr - 1) < 0 || write(out, extra, used) != (ssize_t)used) die("写 %s", dst);
    close(in);
    close(out);
    if (mount(dst, src, NULL, MS_BIND, NULL) < 0) die("绑定 %s", src);
}

static void append_props(const char *file, const char *copy, const char *extra, size_t used) {
    append_file(file, copy, extra, used);
    say("属性追加到 %s", file);
}

// 安卓 10、11 的 vendor 读的是 ro.kernel.qemu.*（12 起改成 ro.boot.*，由 androidboot.* 来）。官方模拟器靠内核参数 qemu=1 让 init
// 把整条命令行都变成 ro.kernel.*，我们只给要用的两个：GLES 版本，和「用主机的 GPU」。
// 不设 ro.kernel.qemu 本身：adbd 见到它就改走模拟器的管道，用网络连 adb 就不通了；App 也会因此认成模拟器
static size_t old_props(char *out, size_t sz, size_t used) {
    char gl[32];
    if (old_api >= 31) return used;
    int w = snprintf(out + used, sz - used, "ro.kernel.qemu.gles=1\n");
    if (w > 0 && (size_t)w < sz - used) used += w;
    if (!cmdline_get("androidboot.opengles.version", gl, sizeof gl)) return used;
    w = snprintf(out + used, sz - used, "ro.kernel.qemu.opengles.version=%s\n", gl);
    if (w > 0 && (size_t)w < sz - used) used += w;
    // init.ranchu.rc 在 on boot 把 Java 堆压成 192m，再听这个的（12 起听 ro.boot.dalvik.vm.heapsize，androidboot 直接变过去）
    if (!cmdline_get("androidboot.dalvik.vm.heapsize", gl, sizeof gl)) return used;
    w = snprintf(out + used, sz - used, "ro.kernel.qemu.dalvik.vm.heapsize=%s\n", gl);
    if (w > 0 && (size_t)w < sz - used) used += w;
    return used;
}

// 安卓 10、11 的软件编解码器只从 /dev/ion 要缓冲。内核里有个小的替身（补丁 0127），平时没有这个设备，认出是这两版才打开。
// 节点不在这里建：ueventd 冷启动时会照 vendor 的 ueventd.rc 建好（10 是 0666，11 是 0664；libion 只读打开，够了）。
// 命令行里自己写了 um_ion= 的不管：um_ion=0 就是不要它。
#ifndef ION_SWITCH
#define ION_SWITCH NEWROOT "/sys/module/kernel/parameters/um_ion"
#endif
#ifndef ION_DEV
#define ION_DEV "/dev/ion"
#endif
static void old_ion(void) {
    if (!old_api || old_api > 30 || cmdline_get("um_ion", NULL, 0)) return;
    int fd = open(ION_SWITCH, O_WRONLY | O_CLOEXEC);
    int bad = fd < 0 || write(fd, "1", 1) != 1;
    // 11 还有别的路（下面的 old_codec），10 没有
    say(!bad ? "已打开 /dev/ion" : old_api == 29 ? "没打开 /dev/ion（errno %d），按键音、音频和视频可能放不出来"
        : "没打开 /dev/ion（errno %d），编解码器改用 gralloc 的内存", errno);
    if (fd >= 0) close(fd);
}

// 软件编解码器的输入输出缓冲：安卓 11 找 /dev/ion（上面的 old_ion），12 起找 /dev/dma_heap/system（补丁 0124，um_dmaheap=0 时没有）。
// 没有时一分配就是 NO_MEMORY：系统提示音、音频和视频都放不出来。让它改用另一条路，跟 gralloc 要一块普通内存（BLOB）。
// 值是 1<<18（BUFFERQUEUE，本来就开着）加 1<<19（BLOB），不带 1<<16（ION / dma_heap）。安卓 10 的库里没有 BLOB 这条路。
// 排在 vm.prop 前面，同名的以 vm.prop 给的为准
#ifndef DMA_HEAP
#define DMA_HEAP "/dev/dma_heap/system"
#endif
static size_t old_codec(char *out, size_t sz, size_t used) {
    if (old_api < 30 || access(old_api == 30 ? ION_DEV : DMA_HEAP, F_OK) == 0) return used;
    int w = snprintf(out + used, sz - used, "debug.stagefright.c2-poolmask=%d\n", 1 << 18 | 1 << 19);
    return w > 0 && (size_t)w < sz - used ? used + w : used;
}

static void rom_props(const char *extra, size_t used);   // 见 rom.h
static void rom_waves(char *out, size_t sz);
static void rom_waves_on(void);
static const char *hapf_lay(void);                      // 见 hapfile.h
static void id_props(const char *extra, size_t used);    // 见 id.h
static size_t sf_timing(char *out, size_t sz, size_t used);   // 见 sftiming.h
static size_t tee_props(char *out, size_t sz, size_t used);   // 见 tee.h
static size_t video_prop(char *out, size_t sz, size_t used);   // 见 hwc_patch()

// 内核命令行里的 vm.prop.<名字>=<值>：追加到 vendor 的 build.prop（拷到 tmpfs 再绑定，镜像不改）。
// 用来按运行环境调参数，例如云端软件模拟太慢时放宽 apexd 等 dm 设备的超时。
static void prop_overrides(void) {
    char cmd[4096];
    int fd = open(CMDLINE_PATH, O_RDONLY);
    if (fd < 0) return;
    ssize_t n = read(fd, cmd, sizeof cmd - 1);
    close(fd);
    if (n <= 0) return;
    cmd[n] = 0;

    // 固定要加的：
    //   sys.use_memfd=true：安卓 14 的共享内存（ashmem_create_region）默认走内核的 /dev/ashmem，
    //     主线内核 5.18 起就没有这个驱动了，FMQ 之类全失败（system_server 启动传感器服务时断言崩溃）。
    //     设了这个属性就改用 memfd，主线内核支持。安卓 15 起默认就是 memfd。
    //     （init.rc 后面还会 setprop 成 false，那一行另外由 replace_in_rc 改掉）
    //   ro.hw_timeout_multiplier=5：虚拟机比真机慢，系统里按它放宽各种超时（官方模拟器也设）
    static const char DEFAULTS[] = "sys.use_memfd=true\nro.hw_timeout_multiplier=5\n";
    char extra[2048];
    size_t used = strlen(DEFAULTS);
    memcpy(extra, DEFAULTS, used + 1);
    used = old_codec(extra, sizeof extra, used);
    for (char *p = strtok(cmd, " \n"); p; p = strtok(NULL, " \n")) {
        if (strncmp(p, "vm.prop.", 8) || !strchr(p, '=')) continue;
        int w = snprintf(extra + used, sizeof extra - used, "%s\n", p + 8);
        if (w < 0 || (size_t)w >= sizeof extra - used) die("vm.prop 太多");
        used += w;
        // 序列号不进日志，只写名字
        say("属性 %.*s", (int)(strncmp(p + 8, "ro.serialno=", 12) && strncmp(p + 8, "ro.boot.serialno=", 17) ? strlen(p + 8) : strcspn(p + 8, "=")), p + 8);
    }

    if (old_api) used = old_props(extra, sizeof extra, used);
    used = sf_timing(extra, sizeof extra, used);
    used = tee_props(extra, sizeof extra, used);
    used = video_prop(extra, sizeof extra, used);

    // 写进 system 和 vendor 两份 build.prop：vendor 里的属性 init 按 vendor_init 的权限检查，
    // 万一哪个属性不让 vendor 设，system 那份（按 init 的权限）也能生效
    append_props("/system/build.prop", "system_build.prop", extra, used);
    append_props("/vendor/build.prop", "vendor_build.prop", extra, used);
    rom_props(extra, used);
    id_props(extra, used);
}

// 把 vendor 里某个 .rc 文件中的服务标成 disabled（拷到 tmpfs 改好再绑定，镜像不改）。
// goldfish-logcat 往官方模拟器的第二个控制台 /dev/hvc1 写日志，我们没有那个口，它每 5 秒退出重启一次，
// 每次还连带跑一遍 flags_health_check，白白占 CPU。
static void disable_service(const char *rc, const char *service) {
    char src[256], dst[256], key[128];
    snprintf(src, sizeof src, NEWROOT "%s", rc);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s.rc", service);
    snprintf(key, sizeof key, "service %s ", service);
    static char buf[256 * 1024];
    int fd = open(src, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { say("没有 %s，跳过禁用 %s", rc, service); return; }
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0 || n >= (ssize_t)sizeof buf - 1) { say("读不了 %s", rc); return; }
    buf[n] = 0;
    char *at = strstr(buf, key);
    char *eol = at ? strchr(at, '\n') : NULL;
    if (!eol) { say("%s 里没有服务 %s", rc, service); return; }
    static const char add[] = "\n    disabled  # vinit";
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out < 0 || write(out, buf, eol - buf) < 0 || write(out, add, sizeof add - 1) < 0 ||
        write(out, eol, buf + n - eol) < 0) die("写 %s", dst);
    close(out);
    if (mount(dst, src, NULL, MS_BIND, NULL) < 0) die("绑定 %s", src);
    say("禁用服务 %s", service);
}

// 从 VINTF 清单文本 |in|（以 0 结尾；处理中会临时改写再还原，所以要可写）里删掉名字含 |needle| 的整段
// <hal>…</hal>，结果写进 |out|（容量至少 strlen(in)+1），返回结果长度，*removed 是删掉的段数。
// 纯文本处理，不碰文件（离线测试 vintf-test.sh 直接调它）
static size_t hals_strip(char *in, char *out, const char *needle, int *removed) {
    char *p = in, *o = out;
    *removed = 0;
    for (;;) {
        char *h = strstr(p, "<hal");
        char *e = h ? strstr(h, "</hal>") : NULL;
        if (!h || !e) break;
        e += strlen("</hal>");
        char save = *e;
        *e = 0;
        int drop = strstr(h, needle) != NULL;
        *e = save;
        if (drop) {
            // 连同这段前面的缩进一起去掉
            char *ls = h;
            while (ls > p && (ls[-1] == ' ' || ls[-1] == '\t')) ls--;
            memcpy(o, p, ls - p); o += ls - p;
            if (*e == '\n') e++;
            (*removed)++;
        } else {
            memcpy(o, p, e - p); o += e - p;
        }
        p = e;
    }
    size_t tail = strlen(p);
    memcpy(o, p, tail); o += tail;
    *o = 0;
    return o - out;
}

// ---- VINTF 内核条目补丁 ----
// 安卓 14 的 Build.isBuildConsistent() 用 libvintf 比对「运行时信息」和框架兼容矩阵；矩阵里 <kernel> 条目只有
// 5.10 / 5.15（等级 7）和 5.15 / 6.1（等级 8），我们的 7.2.x 内核找不到同 主.次 版本的条目，比对失败，
// system_server 开机后弹「设备出现内部问题」。真正的修法是内核发行号带 -mainline（libvintf 就整段跳过内核比对），
// 需要重编内核；这里是不重编内核的备选（没在真机上验证）：给 target-level 对应的那份框架矩阵加一条
// 不要求任何内核配置的 <kernel version="7.2.0" level="N"/>，再让设备清单带上 <kernel target-level="N"/>。
// 依据 libvintf.so 反汇编：内核等级取设备清单的 <kernel target-level>，没写就取清单根的 target-level（>=5）；
// 只有「来源矩阵等级 == 内核等级」的 <kernel> 条目参与匹配，所以只改等级 N 那一份矩阵；
// 条目没有 <config>/<conditions>，匹配后没有配置要求，次版本号 0 <= 实际的 99。
// 命令行 vm.vintf_kernel=0 关掉这个补丁；内核发行号带 -mainline（真正的修法落地后）时也自动不补。
// 所有失败都只记一行日志然后跳过，不影响开机。
// 补丁只用于 target-level >= VINTF_MIN_LEVEL（反汇编读的是这个范围，更老的镜像没分析过，不碰）。
#define VINTF_MIN_LEVEL 6

// 在 XML 文本里找第一个不在注释里的 <name 元素（后面紧跟空白、/ 或 >），没有返回 NULL
static const char *xml_elem(const char *s, const char *name) {
    size_t nl = strlen(name);
    while (*s) {
        if (!strncmp(s, "<!--", 4)) {
            const char *e = strstr(s + 4, "-->");
            if (!e) return NULL;
            s = e + 3;
            continue;
        }
        if (s[0] == '<' && !strncmp(s + 1, name, nl) && s[1 + nl] && strchr(" \t\r\n/>", s[1 + nl])) return s;
        s++;
    }
    return NULL;
}

// 起始标签（到第一个 '>' 为止）里 key="…" 的值的起点，没有返回 NULL
static const char *tag_attr(const char *tag, const char *key) {
    const char *end = strchr(tag, '>');
    char pat[48];
    int pl = snprintf(pat, sizeof pat, " %s=\"", key);
    if (!end || pl <= 0 || pl >= (int)sizeof pat) return NULL;
    for (const char *p = tag; p + pl < end; p++)
        if (!strncmp(p, pat, pl)) return p + pl;
    return NULL;
}

// 起始标签里 key="N" 的整数值（0~99），没有或不是数字返回 -1
static int tag_int(const char *tag, const char *key) {
    const char *v = tag_attr(tag, key);
    char *e;
    if (!v) return -1;
    long x = strtol(v, &e, 10);
    return (e == v || *e != '"' || x < 0 || x > 99) ? -1 : (int)x;
}

// 起始标签里有没有 key="val"
static int tag_has(const char *tag, const char *key, const char *val) {
    const char *v = tag_attr(tag, key);
    size_t vl = strlen(val);
    return v && !strncmp(v, val, vl) && v[vl] == '"';
}

// 在 buf（现有 *n 字节，容量 cap）的 at 位置所在行的行首插入一整行 line（带换行）。
// at 必须是该行第一个非空白字符；放不下或者不在行首返回 0，成功返回 1
static int insert_line_before(char *buf, size_t *n, size_t cap, const char *at, const char *line) {
    const char *ls = at;
    while (ls > buf && (ls[-1] == ' ' || ls[-1] == '\t')) ls--;
    if (ls > buf && ls[-1] != '\n') return 0;
    size_t head = ls - buf, add = strlen(line);
    if (*n + add + 1 > cap) return 0;
    memmove(buf + head + add, buf + head, *n - head + 1);
    memcpy(buf + head, line, add);
    *n += add;
    return 1;
}

// 设备清单：根标签 <manifest> 的 target-level，读不到 -1
static int manifest_target_level(const char *xml) {
    const char *m = xml_elem(xml, "manifest");
    return m ? tag_int(m, "target-level") : -1;
}

// 设备清单：没有 <kernel> 元素时在 </manifest> 前加 <kernel target-level="level"/>。
// 返回 1 加了，0 已经有 <kernel>（不动），-1 做不了（格式不对或放不下）
static int manifest_add_kernel(char *buf, size_t *n, size_t cap, int level) {
    if (xml_elem(buf, "kernel")) return 0;
    const char *close = NULL;
    for (const char *p = buf; (p = strstr(p, "</manifest>")); p++) close = p;
    if (!close) return -1;
    char line[64];
    snprintf(line, sizeof line, "    <kernel target-level=\"%d\"/>\n", level);
    return insert_line_before(buf, n, cap, close, line) ? 1 : -1;
}

// 框架矩阵：在第一个 <kernel version=…> 前加 <kernel version="ver" level="level"/>（ver 形如 "A.B.0"）。
// 要求根标签是 type="framework" 且 level 等于 level、文件里已经有 <kernel version=…>（当作定位点）；
// 已经有同 主.次 版本（A.B.）的条目就不加：libvintf 对同一 主.次 + 等级的两个条目会报冲突，整份矩阵都加载失败。
// 返回 1 加了，0 已经有，-1 不像预期的矩阵（不动）
static int matrix_add_kernel(char *buf, size_t *n, size_t cap, const char *ver, int level) {
    const char *dot = strrchr(ver, '.');
    if (!dot) return -1;
    size_t pl = dot - ver + 1;   // "A.B." 的长度
    const char *root = xml_elem(buf, "compatibility-matrix");
    if (!root || !tag_has(root, "type", "framework") || tag_int(root, "level") != level) return -1;
    const char *first = NULL;
    for (const char *k = xml_elem(buf, "kernel"); k; k = xml_elem(k + 1, "kernel")) {
        const char *v = tag_attr(k, "version");
        if (!v) continue;   // 不是 <kernel version=…> 的写法，不当定位点
        if (!strncmp(v, ver, pl)) return 0;
        if (!first) first = k;
    }
    if (!first) return -1;
    char line[96];
    snprintf(line, sizeof line, "    <kernel version=\"%s\" level=\"%d\"/>\n", ver, level);
    return insert_line_before(buf, n, cap, first, line) ? 1 : -1;
}

// uname 的发行号 "7.2.99-rc4-…" → 矩阵里的最小版本 "7.2.0"
static int kernel_min_ver(const char *release, char *ver, size_t sz) {
    int a, b;
    if (sscanf(release, "%d.%d", &a, &b) != 2 || a <= 0 || b < 0) return 0;
    return snprintf(ver, sz, "%d.%d.0", a, b) < (int)sz;
}

// 发行号以 -mainline 结尾或含 -mainline-：libvintf 整段跳过内核比对（kernelReleaseIsMainline）
static int kernel_is_mainline(const char *release) {
    size_t n = strlen(release), ml = strlen("-mainline");
    return (n >= ml && !strcmp(release + n - ml, "-mainline")) || strstr(release, "-mainline-") != NULL;
}

// 要不要补 VINTF 内核条目：默认开；命令行 vm.vintf_kernel=0（或 off）或内核发行号带 -mainline 时关
static int vintf_kernel_on(void) {
    char v[16];
    struct utsname u;
    if (cmdline_get("vm.vintf_kernel", v, sizeof v) && (!strcmp(v, "0") || !strcmp(v, "off"))) {
        say("VINTF：命令行 vm.vintf_kernel=%s，不补内核条目", v);
        return 0;
    }
    if (uname(&u) == 0 && kernel_is_mainline(u.release)) {
        say("VINTF：内核发行号带 -mainline，libvintf 不比对内核，不补条目");
        return 0;
    }
    return 1;
}

// 读文件进 buf（至少留 2 字节）。成功返回长度，失败返回 -1（没有）或 -2（读不了或太大）
static ssize_t slurp(const char *path, char *buf, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t got = 0;
    ssize_t r = 0;
    while (got < cap - 1 && (r = read(fd, buf + got, cap - 1 - got)) > 0) got += r;
    close(fd);
    if (r < 0 || got == 0 || got >= cap - 1) return -2;
    buf[got] = 0;
    return got;
}

// 给 target-level 对应的框架矩阵 /system/etc/vintf/compatibility_matrix.<level>.xml 加内核条目（拷到 tmpfs 再绑定）。
// 出任何问题都只记日志、不改任何东西
static void vintf_cover_matrix(int level) {
    static char buf[256 * 1024];
    char path[96], src[128], dst[128], ver[32];
    struct utsname u;
    if (level < 0) { say("VINTF：厂商清单读不到 target-level，不补矩阵"); return; }
    if (level < VINTF_MIN_LEVEL && !old_api) { say("VINTF：target-level %d 低于 %d，不补矩阵", level, VINTF_MIN_LEVEL); return; }
    if (uname(&u) < 0 || !kernel_min_ver(u.release, ver, sizeof ver)) { say("VINTF：认不出内核版本，不补矩阵"); return; }
    snprintf(path, sizeof path, "/system/etc/vintf/compatibility_matrix.%d.xml", level);
    snprintf(src, sizeof src, NEWROOT "%s", path);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/compat-matrix.%d.xml", level);
    ssize_t n = slurp(src, buf, sizeof buf - 128);   // 留出插入一行的余量
    if (n < 0) { say(n == -1 ? "VINTF：没有 %s，不补矩阵" : "VINTF：读不了 %s，不补矩阵", path); return; }
    size_t len = n;
    int r = matrix_add_kernel(buf, &len, sizeof buf, ver, level);
    if (r == 0) { say("VINTF：%s 已有同 主.次 版本（%s）的 <kernel>，不动", path, ver); return; }
    if (r < 0) { say("VINTF：%s 不像预期的框架矩阵（等级 %d），不动", path, level); return; }
    int e = 0;   // 失败时的 errno，每一步失败后马上存，免得被后面的调用盖掉
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out < 0) e = errno;
    else {
        ssize_t w = write(out, buf, len);
        if (w != (ssize_t)len) e = w < 0 ? errno : EIO;
        close(out);
    }
    if (!e && mount(dst, src, NULL, MS_BIND, NULL) < 0) e = errno;
    if (e) { say("VINTF：写或绑定 %s 失败（errno %d），不补矩阵", path, e); return; }
    say("VINTF：%s 加了 <kernel version=\"%s\" level=\"%d\"/>（内核 %s）", path, ver, level, u.release);
}

// 安卓 10–13 的清单：内核等级写在 <kernel target-level> 里（11 起的官方镜像是 5，和根标签的 3 / 4 不同），没写就是根标签的
static int manifest_kernel_level(const char *xml) {
    const char *k = xml_elem(xml, "kernel");
    int l = k ? tag_int(k, "target-level") : -1;
    return l >= 0 ? l : manifest_target_level(xml);
}

// 从 VINTF 清单里删掉名字含 |needle| 的整段 <hal>…</hal>；|add_kernel| 非 0 时再补一个
// <kernel target-level="N"/>（N 取清单自己的 target-level）。两处改动写成同一个副本，删完绑定盖住原文件。
// 返回清单的 target-level（读不到 -1）
static int strip_hals(const char *path, const char *copy, const char *needle, int add_kernel) {
    char src[256], dst[256];
    snprintf(src, sizeof src, NEWROOT "%s", path);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s", copy);
    static char buf[256 * 1024], out[256 * 1024];
    int fd = open(src, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { say("没有 %s，跳过修改", path); return -1; }
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0 || n >= (ssize_t)sizeof buf - 1) { say("读不了 %s", path); return -1; }
    buf[n] = 0;
    int level = manifest_target_level(buf);
    int removed = 0, added = 0;
    size_t len = hals_strip(buf, out, needle, &removed);
    if (add_kernel) {
        if (level < 0) {
            say("VINTF：%s 没有 target-level，不加 <kernel>", path);
        } else if (level < VINTF_MIN_LEVEL) {
            say("VINTF：%s 的 target-level %d 低于 %d，不加 <kernel>", path, level, VINTF_MIN_LEVEL);
        } else {
            int r = manifest_add_kernel(out, &len, sizeof out, level);
            if (r < 0) say("VINTF：%s 不像预期的设备清单，不加 <kernel>", path);
            else if (r == 0) say("VINTF：%s 已有 <kernel>，不动", path);
            added = r > 0;
        }
    }
    if (!removed && !added) { say("%s 里没有 %s", path, needle); return level; }
    int w = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (w < 0 || write(w, out, len) < 0) die("写 %s", dst);
    close(w);
    if (mount(dst, src, NULL, MS_BIND, NULL) < 0) die("绑定 %s", src);
    if (removed) say("%s：去掉 %d 个 %s", path, removed, needle);
    if (added) say("VINTF：%s 加了 <kernel target-level=\"%d\"/>", path, level);
    return level;
}

// 把某个 .rc 文件里的一段文字换掉（拷到 tmpfs 改好再绑定，镜像不改）。换了返回 1，没有这个文件 / 找不到原文返回 0（只记日志）
// cmd_line = 1：只认「一整行的命令」（行首只有空白，后面是行尾 / 空白）的那一处，注释里（# exec_start bpfloader）或别的词里的同样字串不算；
// 0 是老行为：第一处出现的字串（memfd / console / su 那几个调用没有改）
static int replace_in_rc_x(const char *rc, const char *copy, const char *from, const char *to, int cmd_line) {
    char src[256], dst[256];
    snprintf(src, sizeof src, NEWROOT "%s", rc);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s", copy);
    static char buf[256 * 1024];
    int fd = open(src, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { say("没有 %s，跳过修改", rc); return 0; }
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0 || n >= (ssize_t)sizeof buf - 1) { say("读不了 %s", rc); return 0; }
    buf[n] = 0;
    char *at = strstr(buf, from);
    while (cmd_line && at) {
        char *ls = at;
        while (ls > buf && (ls[-1] == ' ' || ls[-1] == '\t')) ls--;
        char after = at[strlen(from)];
        if ((ls == buf || ls[-1] == '\n') && (after == 0 || after == '\n' || after == '\r' || after == ' ' || after == '\t')) break;
        at = strstr(at + 1, from);
    }
    if (!at) { say("%s 里没有「%s」%s", rc, from, cmd_line ? "（整行的命令；注释里的不算）" : ""); return 0; }
    char *rest = at + strlen(from);
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out < 0 || write(out, buf, at - buf) < 0 || write(out, to, strlen(to)) < 0 ||
        write(out, rest, buf + n - rest) < 0) die("写 %s", dst);
    close(out);
    if (mount(dst, src, NULL, MS_BIND, NULL) < 0) die("绑定 %s", src);
    say("%s：「%s」→「%s」", rc, from, to);
    return 1;
}

static int replace_in_rc(const char *rc, const char *copy, const char *from, const char *to) {
    return replace_in_rc_x(rc, copy, from, to, 0);
}

// 安卓看到叫 console 的服务在跑（init.svc.console=running）就一直挂着「已启用序列控制台」的通知。这个控制台是 App 取日志、装应用要用的，
// 不能停，所以只改名字：声明和每一处 start console 一起改，少一样就都不改（名字对不上控制台就起不来）。vm.console_tip=1 不改。
#define CONSOLE_SVC "vm-console"
static int console_rename(const char *in, char *out, size_t size) {
    static const char SVC[] = "service console ", START[] = "start console";
    int svc = 0, start = 0;
    size_t n = 0;
    for (const char *p = in; *p;) {
        size_t len = strcspn(p, "\n"), pad = strspn(p, " \t"), end = len + (p[len] == '\n'), cut = 0;
        const char *word = "";
        if (!strncmp(p, SVC, sizeof SVC - 1)) svc++, cut = sizeof SVC - 1, word = "service " CONSOLE_SVC " ", pad = 0;
        else if (!strncmp(p + pad, START, sizeof START - 1) && pad + sizeof START - 1 + strspn(p + pad + sizeof START - 1, " \t\r") == len)
            start++, cut = pad + sizeof START - 1, word = "start " CONSOLE_SVC;
        else pad = 0;
        int w = snprintf(out + n, size - n, "%.*s%s%.*s", (int)pad, p, word, (int)(end - cut), p + cut);
        if (w < 0 || (size_t)w >= size - n) return 0;
        n += w;
        p += end;
    }
    return svc == 1 && start > 0;
}

static void console_quiet(void) {
    static char in[256 * 1024], out[260 * 1024];
    char v[8], src[128];
    static const char COPY[] = NEWROOT "/debug_ramdisk/init-console-name.rc";
    if (cmdline_get("vm.console_tip", v, sizeof v) && !strcmp(v, "1")) return;
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    if (slurp(src, in, sizeof in) <= 0 || !console_rename(in, out, sizeof out)) { say("console name skipped（init.rc 里对不上）"); return; }
    size_t n = strlen(out);
    int fd = open(COPY, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    int bad = fd < 0 || write(fd, out, n) != (ssize_t)n;
    if (fd >= 0) bad |= close(fd) < 0;
    if (bad || mount(COPY, src, NULL, MS_BIND, NULL) < 0) say("console name skipped（%s）", strerror(errno));
    else say("console name ok");
}

// 用一个新文件盖住镜像里的某个文件（写到 tmpfs 再绑定，镜像不改）
// 返回 1 = 盖住了，0 = 镜像里没有这个文件（只能盖已有的文件，不能新建），-1 = 写副本或绑定失败（不停机，交给调用方）
static int cover_file_try(const char *path, const char *copy, const char *content) {
    char src[256], dst[256];
    snprintf(src, sizeof src, NEWROOT "%s", path);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s", copy);
    if (access(src, F_OK) < 0) { say("没有 %s，不用盖", path); return 0; }
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out < 0) { say("写 %s 失败（errno %d）", dst, errno); return -1; }
    if (write(out, content, strlen(content)) < 0) { say("写 %s 失败（errno %d）", dst, errno); close(out); return -1; }
    close(out);
    if (mount(dst, src, NULL, MS_BIND, NULL) < 0) { say("绑定 %s 失败（errno %d）", src, errno); return -1; }
    say("盖住 %s", path);
    return 1;
}

static void cover_file(const char *path, const char *copy, const char *content) {
    if (cover_file_try(path, copy, content) < 0) die("盖住 %s", path);
}

// 盖第一个存在的（写不进去只记日志）
static void cover_first(const char *const *paths, const char *copy, const char *content) {
    for (; *paths; paths++)
        if (cover_file_try(*paths, copy, content)) return;
}

static int write_policy(const char *path, const char *data, size_t n) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    int bad = write(fd, data, n) != (ssize_t)n;
    fchmod(fd, 0644);  // 媒体服务不是 root，要读得到
    close(fd);
    return bad ? -1 : 0;
}

// 安卓 11 的 vendor 连 seccomp_policy 这个目录都没有，没有地方可绑：用只读的 overlayfs 给 /vendor/etc 垫一层，里面只多这个目录。
// 要在往 /vendor/etc 里绑别的文件之前做，不然会把它们盖住（main 里的顺序）
static void old_seccomp_dir(const char *more, size_t n) {
    static const char *const D[] = { NEWROOT "/debug_ramdisk/vendor_etc", NEWROOT "/debug_ramdisk/vendor_etc/seccomp_policy" };
    for (size_t i = 0; i < sizeof D / sizeof D[0]; i++) {
        if (mkdir(D[i], 0755) < 0 && errno != EEXIST) { say("建 %s 失败（errno %d）", D[i], errno); return; }
        chmod(D[i], 0755);
    }
    if (write_policy(NEWROOT "/debug_ramdisk/vendor_etc/seccomp_policy/mediaextractor.policy", more, n) < 0 ||
        mount("vm", NEWROOT "/vendor/etc", "overlay", MS_RDONLY,
              "lowerdir=" NEWROOT "/debug_ramdisk/vendor_etc:" NEWROOT "/vendor/etc") < 0) {
        say("给 /vendor/etc 加 seccomp_policy 失败（errno %d），media.extractor 的沙箱没改", errno);
        return;
    }
    say("media.extractor 的沙箱放行 memfd_create、ftruncate、fcntl（/vendor/etc 垫了一层）");
}

// ---- 媒体解析服务的沙箱 ----
// media.extractor 用 minijail 限制自己能用的系统调用，策略是照着 /dev/ashmem 写的。我们没有 ashmem，共享内存改走 memfd
// （sys.use_memfd=true），它第一次建共享内存（MemoryHeapBase → ashmem_create_region）就因为 memfd_create 被 SIGSYS 杀掉：
// v130 主力机一次开机崩了 4 次，媒体文件的时长、缩略图都读不出来。
// 它除了自带的策略还会读 /vendor/etc/seccomp_policy/mediaextractor.policy（厂商追加用），镜像里没有这个文件。
// 目录在只读镜像里不能新建文件，所以把整个目录拷到 tmpfs、加上这一份，再绑定回去。
// 别的媒体沙箱（mediaswcodec、vendor 的 c2）自带的策略已经放行 memfd_create 和 ftruncate。
//
// 解码服务（vendor 的 c2）缺的是另一样：崩了以后写崩溃记录要的调用。它的沙箱设了 no_new_privs，debuggerd 不再另起 crash_dump，
// 而是在进程自己里面写记录，要 sysinfo（进程开了多久）、recvfrom 和 setsockopt（找 logd 要最近的日志）；system 自己的
// crash_dump.arm64.policy 里有，安卓 14 到 17 的 c2 策略都没有。结果不管因为什么崩，都变成「received signal 31」、没有崩溃记录，
// 原因永远看不到（安卓 14 GSI 的日志）。这里只让记录写得出来，不会让它不崩。追加用的文件名是 codec2.vendor.ext.policy（服务自己在日志里说的）。
// 补不上只是照旧，不停机。
static const struct more_policy { const char *name, *text; } MORE_POLICY[] = {
    { "mediaextractor.policy", "# vinit: shared memory is memfd here, there is no /dev/ashmem\n"
        "memfd_create: 1\nftruncate: 1\nfcntl: 1\n" },
    { "codec2.vendor.ext.policy", "# vinit: lets debuggerd write a tombstone from inside this sandbox\n"
        "sysinfo: 1\nrecvfrom: 1\nsetsockopt: 1\n" },
};
#define MORE_N (sizeof MORE_POLICY / sizeof MORE_POLICY[0])

static void allow_media_policy(void) {
    static const char DIR_[] = "/vendor/etc/seccomp_policy";
    const char *from = NEWROOT "/vendor/etc/seccomp_policy", *to = NEWROOT "/debug_ramdisk/seccomp_policy";
    static char buf[64 * 1024];
    char a[512], b[512];
    DIR *d = opendir(from);
    if (!d && old_api) { old_seccomp_dir(MORE_POLICY[0].text, strlen(MORE_POLICY[0].text)); return; }
    if (!d) { say("没有 %s，媒体服务的沙箱没改", DIR_); return; }
    if (mkdir(to, 0755) < 0 && errno != EEXIST) { say("建 %s 失败（errno %d）", to, errno); closedir(d); return; }
    chmod(to, 0755);
    int bad = 0, seen[MORE_N] = { 0 };
    for (struct dirent *e; !bad && (e = readdir(d));) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        snprintf(a, sizeof a, "%s/%s", from, e->d_name);
        snprintf(b, sizeof b, "%s/%s", to, e->d_name);
        ssize_t n = slurp(a, buf, sizeof buf - 512);
        if (n < 0) { bad = 1; break; }
        for (size_t i = 0; i < MORE_N; i++) {
            if (strcmp(e->d_name, MORE_POLICY[i].name)) continue;  // vendor 自己带了一份（安卓 17 的 c2）：接在后面
            size_t k = strlen(MORE_POLICY[i].text);
            seen[i] = 1;
            if (n && buf[n - 1] != '\n') buf[n++] = '\n';
            memcpy(buf + n, MORE_POLICY[i].text, k);
            n += k;
        }
        bad = write_policy(b, buf, n) < 0;
    }
    closedir(d);
    for (size_t i = 0; !bad && i < MORE_N; i++) {
        if (seen[i]) continue;
        snprintf(b, sizeof b, "%s/%s", to, MORE_POLICY[i].name);
        bad = write_policy(b, MORE_POLICY[i].text, strlen(MORE_POLICY[i].text)) < 0;
    }
    if (bad) { say("拷 %s 失败（errno %d），媒体服务的沙箱没改", DIR_, errno); return; }
    if (mount(to, from, NULL, MS_BIND, NULL) < 0) { say("绑定 %s 失败（errno %d）", DIR_, errno); return; }
    say("media.extractor 的沙箱放行 memfd_create、ftruncate、fcntl（%s）；解码服务崩了写得出崩溃记录（%s）",
        seen[0] ? "接在 vendor 自带的后面" : "新加一份", seen[1] ? "接在 vendor 自带的后面" : "新加一份");
}

// ---- USB 服务 ----
// 现象：设置（com.android.settings）每次启动都崩：SettingsLib Utils.containsIncompatibleChargers 里
// context.getSystemService(UsbManager.class) 是 null（getPorts() 对 null 调用）。
// 原因（AOSP android-14.0.0_r10 SystemServer.startOtherServices）：「usb」系统服务只在声明了
// android.hardware.usb.host、android.hardware.usb.accessory 功能，或 ro.boot.qemu=1（Build.IS_EMULATOR，官方模拟器走这条）时才启动。
// 我们的虚拟机不是 QEMU，镜像里也没有这两个功能，usb 服务没发布，UsbManager 取不到。
// 做法：声明 usb.accessory，不声明 usb.host、不设 ro.boot.qemu（后者会让 IS_EMULATOR 对所有地方都变成 true）。
// 不声明 usb.host 的原因：它会多建 UsbHostManager（盯 /dev/bus/usb 的原生观察者）和 UsbPortManager（走 USB HAL，
// 这台虚拟机里注册了 android.hardware.usb.IUsb/default），这两条路没测过；只有 accessory 时是和官方模拟器相同的最小状态
// （UsbService 构造函数里 mHostManager 只看 usb.host 功能，所以只有 accessory 时是 null）。
// 推断（没在设备上验证）：UML 内核没开 CONFIG_USB，没有 /sys/class/android_usb，所以 mDeviceManager、mPortManager 也是 null，
// getPorts() 返回空列表。注意：旧启动日志 boot-ksu.log 里 init.usb.rc 往 /sys/class/android_usb/android0/* 写「成功」，
// 和这个推断矛盾，没查清；万一这个目录存在，会多建 UsbDeviceManager 和 UsbPortManager（要连 USB HAL）。
// 首次启动后用 ls /sys/class/android_usb、service list | grep usb 确认。
// 副作用：应用看到设备声称支持 USB 配件但实际没有；设置里「默认 USB 配置」等页面要 UsbDeviceManager，会抛异常（只有手动点进去才会走到）。
// 命令行 vm.usb_service=0（或 off）关掉这个声明；vm.usb_host 是旧名字，同样认。
// 注意：名字里的 usb_host 不是 usb.host 功能，我们并不声明 usb.host。功能 XML 的写法见 cover_bt_eth_usb。
static int usb_feature_on(void) {
    static const char *const NAMES[] = { "vm.usb_service", "vm.usb_host" };
    for (size_t i = 0; i < sizeof NAMES / sizeof NAMES[0]; i++) {
        char v[16];
        if (cmdline_get(NAMES[i], v, sizeof v) && (!strcmp(v, "0") || !strcmp(v, "off"))) {
            say("USB：命令行 %s=%s，不声明 usb.accessory（设置会因为没有 usb 服务而崩）", NAMES[i], v);
            return 0;
        }
    }
    return 1;
}

// 盖住 /vendor/etc/permissions/android.hardware.bluetooth_le.xml：蓝牙、蓝牙 LE 声明成不可用（|bt| 非 0 时不写这两行，见 rom_keeps_bt），
// 声明 ethernet，|usb| 非 0 时再声明 usb.accessory。只能盖镜像里已有的文件（见 cover_file_try），
// 找不到这个文件（比如换了别家的 GSI）就都不声明，只记日志。
// 写副本或绑定失败就停机，和以前直接用 cover_file 一样；不为 USB 另做退路（写不出带 USB 的副本，
// 同一个目录下写不带 USB 的副本多半也会失败，退路几乎走不到）。
// 重复调用没有副作用：绑定到同一路径，后一次盖住前一次，内容一样
#define BT_ETH_XML "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
#define BT_ETH_NOBT "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n" \
        "    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n"
#define BT_ETH_NET "    <feature name=\"android.hardware.ethernet\" />\n"
#define BT_ETH_HEAD BT_ETH_XML BT_ETH_NOBT BT_ETH_NET
#define BT_ETH_USB "    <feature name=\"android.hardware.usb.accessory\" />\n"
#define BT_ETH_TAIL "</permissions>\n"
static void cover_bt_eth_usb(int usb, int bt) {
    static const char HEAD[] = BT_ETH_HEAD, USB_FEAT[] = BT_ETH_USB, TAIL[] = BT_ETH_TAIL;
    static const char P[] = "/vendor/etc/permissions/android.hardware.bluetooth_le.xml";
    char buf[sizeof HEAD + sizeof USB_FEAT + sizeof TAIL];
    snprintf(buf, sizeof buf, "%s%s%s", bt ? BT_ETH_XML BT_ETH_NET : HEAD, usb ? USB_FEAT : "", TAIL);
    int r = cover_file_try(P, "no-bluetooth-le.xml", buf);
    if (r < 0) die("盖住 %s", P);
    if (!usb) return;
    if (r > 0) say("USB：声明 android.hardware.usb.accessory（system_server 因此启动 usb 服务，设置的 UsbManager 才不是 null；不声明 usb.host）");
    else say("USB：没有 %s，没法声明 usb.accessory（设置可能因没有 usb 服务而崩）", P);
}

// ---- 相机 ----
// 用户在「隐私权限」里打开了相机才有 vm.camera=both / back / front（有哪几个镜头），由 App 给画面（android/gfx/vmgfx.h）。平时一个相机都没有。
// 镜像里有两个驱动：ranchu 的向主机要画面，没人答它就空转（占 86% CPU）；2.7-service-google 的不用主机，自己画几个假的（前、后、深度）。
// 假的那个总是停掉；ranchu 的打开了相机才留。停掉的也要从清单里去掉：安卓 15 起 cameraserver 会一直等清单里声明过的驱动。
// 两个驱动都停掉以后，vendor 的好几个 XML 还声明着有相机，扫码页、自带相机照常去开，然后报错或闪退。所以再盖住其中一个 XML，把没有的
// 逐个声明成不可用（和蓝牙一样，SystemConfig 读完所有文件才删，和顺序无关；OPLUS 分高低档，见 setup_root() 里指纹那段）。GSI 用的也是这个 vendor。盖不上也照常开机，只记日志。
// 名字列表要和镜像对得上：vintf-test.sh 会拿镜像里的真实 XML 逐个核对
enum { CAM_BACK = 1, CAM_FRONT = 2 };
static int camera_lens(void) {
    char v[8];
    if (!cmdline_get("vm.camera", v, sizeof v)) return 0;
    return !strcmp(v, "both") ? CAM_BACK | CAM_FRONT : !strcmp(v, "back") ? CAM_BACK : !strcmp(v, "front") ? CAM_FRONT : 0;
}

static void camera_xml(char *out, size_t size, int lens, const char *more) {
    static const struct { const char *name; int lens; } F[] = {  // lens：有这个镜头就有，0 = 一定没有
        { "", CAM_BACK }, { ".any", CAM_BACK | CAM_FRONT }, { ".front", CAM_FRONT }, { ".autofocus", CAM_BACK },
        { ".flash", 0 }, { ".concurrent", 0 }, { ".level.full", 0 }, { ".capability.manual_sensor", 0 },
        { ".capability.manual_post_processing", 0 }, { ".capability.raw", 0 },
    };
    size_t n = snprintf(out, size, "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n");
    for (size_t i = 0; i < sizeof F / sizeof F[0] && n < size; i++)
        n += snprintf(out + n, size - n, "    <%sfeature name=\"android.hardware.camera%s\" />\n", F[i].lens & lens ? "" : "unavailable-", F[i].name);
    if (n < size) n += snprintf(out + n, size - n, "%s</permissions>\n", more);
    if (n >= size) die("camera_xml");
}

static void cover_camera(int lens) {
    char xml[1536];
    camera_xml(xml, sizeof xml, lens, "");
    cover_file_try("/vendor/etc/permissions/android.hardware.camera.flash-autofocus.xml", "camera.xml", xml);
}

static void camera_hals(int lens) {
    static const char HAL[] = "android.hardware.camera.provider";
    disable_service("/vendor/etc/init/android.hardware.camera.provider@2.7-service-google.rc", "vendor.camera-provider-2-7-google");
    strip_hals("/vendor/etc/vintf/manifest/android.hardware.camera.provider@2.7-service-google.xml", "camera-google.xml", HAL, 0);
    if (!lens) {
        disable_service("/vendor/etc/init/android.hardware.camera.provider.ranchu.rc", "vendor.camera-provider-ranchu");
        strip_hals("/vendor/etc/vintf/manifest/android.hardware.camera.provider.ranchu.xml", "camera-ranchu.xml", HAL, 0);
    }
    say("camera%s%s%s", lens ? "" : " off", lens & CAM_BACK ? " back" : "", lens & CAM_FRONT ? " front" : "");
}

// ---- 安卓 10–13 的 vendor ----
// 要停的服务和 main 里 14 的那几个是同一批（摄像头、基带、指纹、往 hvc1 写日志的 logcat），名字和文件随版本不同；没有的那个只记一行日志。
// 指纹的 HAL 在这几版是开机就起的普通服务，光声明「没有指纹」拦不住它在后台空转；bt_vhci_forwarder 也一样，等一个不存在的蓝牙口。
static void old_services(void) {
    static const char RC[] = "/vendor/etc/init/hw/init.ranchu.rc";
    static const struct { int from, to; const char *rc, *name; } S[] = {
        { 29, 33, RC, "goldfish-logcat" },
        { 31, 33, RC, "bt_vhci_forwarder" },
        { 29, 29, "/vendor/etc/init/android.hardware.camera.provider@2.4-service_64.rc", "vendor.camera-provider-2-4" },
        { 30, 30, "/vendor/etc/init/android.hardware.camera.provider@2.6-service-google.rc", "vendor.camera-provider-2-6-google" },
        { 31, 33, "/vendor/etc/init/android.hardware.camera.provider@2.4-service_64.rc", "vendor.camera-provider-2-4" },
        { 31, 33, "/vendor/etc/init/android.hardware.camera.provider@2.7-service-google.rc", "vendor.camera-provider-2-7-google" },
        { 29, 29, "/vendor/etc/init/rild.rc", "vendor.ril-daemon" },
        { 30, 33, "/vendor/etc/init/rild_goldfish.rc", "vendor.ril-daemon" },
        { 29, 33, "/vendor/etc/init/android.hardware.biometrics.fingerprint@2.1-service.rc", "vendor.fps_hal" },
    };
    for (size_t i = 0; i < sizeof S / sizeof S[0]; i++)
        if (old_api >= S[i].from && old_api <= S[i].to && !(with_modem && strstr(S[i].name, "ril-daemon"))) disable_service(S[i].rc, S[i].name);
    // 10、11 的 vendor 自己有个 DHCP 客户端管 eth0，地址又要系统的以太网服务来配，两边会抢；让系统那边管
    if (old_api <= 30) replace_in_rc_x(RC, "init-net.rc", "start ranchu-net", "# vinit", 1);
}

// 安卓 10 的 /sdcard 靠厂商内核的 sdcardfs，我们的内核没有：换成用标准 FUSE 的替身（sdcard.c，在 initramfs 里）。
// 和 GPU 驱动一样直接绑 initramfs 里的文件：/debug_ramdisk 是 noexec
#ifndef SDCARD_BIN
#define SDCARD_BIN "/sdcard-fuse"
#endif
static void old_sdcard(void) {
    if (old_api != 29) return;
    int bad = access(SDCARD_BIN, X_OK) < 0 || mount(SDCARD_BIN, NEWROOT "/system/bin/sdcard", NULL, MS_BIND, NULL) < 0;
    say(bad ? "没换上 /system/bin/sdcard（errno %d），安卓里会没有内部存储" : "已把 /system/bin/sdcard 换成 FUSE 版", errno);
}

// ---- 传感器 ----
// 用户在「隐私权限」里打开了传感器才有 vm.sensors=1；平时什么也不动。goldfish 的驱动不说有没有 App 在用，
// 手机这边就不知道什么时候该停：把它挪到一个没人用的库上，原来的位置换成 vmsens.so（见 vmsens.c）。安卓 10 的驱动自己会说，不用换。
// 两个绑定都成了才算，不成就撤掉，驱动还是原样
#ifndef SENS_SHIM
#define SENS_SHIM "/vmsens.so"
#endif
#define SENS_HAL NEWROOT "/vendor/lib64/hw/android.hardware.sensors@2.1-impl.ranchu.so"
#define SENS_SPARE NEWROOT "/vendor/lib64/hw/local_time.default.so"
static void sensors_shim(void) {
    char v[8];
    if (!cmdline_get("vm.sensors", v, sizeof v) || strcmp(v, "1")) return;
    const char *why = access(SENS_SHIM, R_OK) < 0 ? "没带 vmsens.so" : access(SENS_HAL, F_OK) < 0 ? "没有认识的驱动"
        : access(SENS_SPARE, F_OK) < 0 ? "没有地方放原来的驱动" : NULL;
    chmod(SENS_SHIM, 0644);
    if (!why && mount(SENS_HAL, SENS_SPARE, NULL, MS_BIND, NULL) < 0) why = strerror(errno);
    else if (!why && mount(SENS_SHIM, SENS_HAL, NULL, MS_BIND, NULL) < 0) {
        why = strerror(errno);
        umount2(SENS_SPARE, MNT_DETACH);
    }
    if (why) say("vmsens skipped（%s）：虚拟机里有传感器，但不会有数据", why);
    else say("vmsens ok");
}

// 振动：底座自带的振动服务是样品，收到什么都不做。启动参数里有 vm.vib=（手机的马达会什么，见 vmvib.c 的 parse()）时换成
// /vmvib，它把每一下说给 App。只认见过的那一种 .rc（安卓 13 到 15 的底座都一样），别的不碰：10 是另一种接口（HIDL），
// 16 起的 vendor 放在 APEX 里。.rc 里要写明 seclabel：init 按程序文件的标签定域，绑上来的文件没有标签，它就不肯起。
// 我们的退出过一次（起不来、崩了）就把盖的程序揭掉，init 过几秒重开的就是原来的样品：系统服务要等到这个服务才接着开机。
// 揭两遍：严格模式下 sel.h 又叠了一层。
// 厂商系统还多给一份它自己的波形表，换上以后再登记它的触感功能，见 rom.h 的 rom_waves()。标准布局里自己读波形文件的，
// 多给一个目录让它看着，见 hapfile.h。
#ifndef VIB_PROG
#define VIB_PROG "/vmvib"
#endif
#define VIB_HAL "/vendor/bin/hw/android.hardware.vibrator-service.example"
#define VIB_RC "/vendor/etc/init/vibrator-default.rc"
static void vibrator(void) {
    static const char OLD[] = "service vendor.vibrator-default " VIB_HAL "\n    class hal\n    user nobody\n    group nobody\n";
    static const char BACK[] = "\non property:init.svc.vendor.vibrator-default=restarting\n    umount " VIB_HAL "\n    umount " VIB_HAL "\n";
    static char waves[16384], rc[sizeof waves + 512];
    char caps[160], buf[512];
    if (!cmdline_get("vm.vib", caps, sizeof caps)) return;
    ssize_t n = slurp(NEWROOT VIB_RC, buf, sizeof buf);
    while (n > 0 && buf[n - 1] == '\n' && n > 1 && buf[n - 2] == '\n') buf[--n] = 0;
    const char *why = caps[strspn(caps, "0123456789abcdef,.:")] ? "参数不对" : access(VIB_PROG, R_OK) < 0 ? "没带 vmvib"
        : n <= 0 || !exists(VIB_HAL) || strcmp(buf, OLD) ? "没有认识的振动服务" : NULL;
    if (!why) rom_waves(waves, sizeof waves);
    const char *files = NULL;
    if (!why) files = hapf_lay();
    snprintf(rc, sizeof rc, "service vendor.vibrator-default " VIB_HAL " %s%s%s%s%s\n    class hal\n    user nobody\n    group nobody\n"
             "    priority -8\n    seclabel u:r:hal_vibrator_default:s0\n", caps, *waves ? " " : files ? " -" : "", waves, files ? " " : "", files ? files : "");
    chmod(VIB_PROG, 0755);
    if (!why && mount(VIB_PROG, NEWROOT VIB_HAL, NULL, MS_BIND, NULL) < 0) why = strerror(errno);
    else if (!why && cover_file_try(VIB_RC, "vibrator.rc", rc) != 1) {
        umount2(NEWROOT VIB_HAL, MNT_DETACH);
        why = "换不了 .rc";
    }
    if (why) { say("vmvib skipped（%s）：虚拟机里不会振动", why); return; }
    append_file(init_rc(), "init-vib.rc", BACK, sizeof BACK - 1);
    say("vmvib ok %s", caps);
    if (*waves) rom_waves_on();
}

// 停掉的 HAL 也要从清单里去掉：HIDL 的 getService 会一直等清单里声明过的服务。返回内核等级（读不到 -1）
static int old_manifest(void) {
    const char *path = exists("/vendor/etc/vintf/manifest.xml") ? "/vendor/etc/vintf/manifest.xml" : "/vendor/manifest.xml";
    static char buf[256 * 1024];
    char src[256];
    strip_hals(path, "manifest-no-radio.xml", RADIO_HAL, 0);
    strip_hals(path, "manifest-no-camera.xml", "android.hardware.camera.provider", 0);
    snprintf(src, sizeof src, NEWROOT "%s", path);
    return slurp(src, buf, sizeof buf) < 0 ? -1 : manifest_kernel_level(buf);
}

// 功能声明：和 14 说的是同一件事（没有蓝牙和相机、有以太网和 USB 配件），10 的 vendor 里没有那两个文件，换一个现成的来盖。
// Wi-Fi 直连本来就用不了，10 盖它的那个
static void old_features(int usb) {
    cover_first((const char *const[]){ "/vendor/etc/permissions/android.hardware.bluetooth_le.xml",
                                       "/vendor/etc/permissions/android.hardware.wifi.direct.xml", NULL },
                "no-bluetooth-le.xml", usb ? BT_ETH_HEAD BT_ETH_USB BT_ETH_TAIL : BT_ETH_HEAD BT_ETH_TAIL);
    char xml[1536];
    camera_xml(xml, sizeof xml, 0, "    <unavailable-feature name=\"android.hardware.camera.ar\" />\n");
    cover_first((const char *const[]){ "/vendor/etc/permissions/android.hardware.camera.flash-autofocus.xml",
                                       "/vendor/etc/permissions/android.hardware.camera.autofocus.xml", NULL },
                "camera.xml", xml);
}

// 看超级块认文件系统：GSI 和各家 ROM 的 system 可能是 ext4，也可能是 erofs（安卓 13 起越来越多）
// 认不出来返回 NULL，原因写进 why（errno 也留着）
static const char *detect_fs_try(const char *dev, char *why, size_t sz) {
    unsigned char sb[2048];
    int fd = open(dev, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { snprintf(why, sz, "打开 %s", dev); return NULL; }
    ssize_t n = pread(fd, sb, sizeof sb, 0);
    close(fd);
    if (n != (ssize_t)sizeof sb) { snprintf(why, sz, "读 %s 的超级块", dev); return NULL; }
    if (sb[1080] == 0x53 && sb[1081] == 0xef) return "ext4";
    if (sb[1024] == 0xe2 && sb[1025] == 0xe1 && sb[1026] == 0xf5 && sb[1027] == 0xe0) return "erofs";
    if (sb[1024] == 0x10 && sb[1025] == 0x20 && sb[1026] == 0xf5 && sb[1027] == 0xf2) return "f2fs";
    errno = 0;
    snprintf(why, sz, "%s 不是 ext4、erofs 或 f2fs（开头 %02x%02x%02x%02x，偏移 1024 处 %02x%02x%02x%02x）", dev,
        sb[0], sb[1], sb[2], sb[3], sb[1024], sb[1025], sb[1026], sb[1027]);
    return NULL;
}

static const char *detect_fs(const char *dev) {
    char why[200];
    const char *t = detect_fs_try(dev, why, sizeof why);
    if (!t) die("%s", why);
    return t;
}

#include "rom.h"   // 厂商整套系统的挂载计划 /rom/plan
#include "hapfile.h"   // 厂商自己读波形文件的触感

// ---- GPU 直通（docs/gpu-turnip.md） ----
// 驱动文件怎么进来：App 只在直通开机和 GPU 自检时，把 libvulkan_vm.so（自检再加 gpu-hello）做成一段 cpio 拼进 initrd，
// 内核解到 rootfs 的 /gpu。这里直接把那个文件绑定到 vendor 的位置，内存里只有这一份（十几 MB，切换根目录后还由绑定挂载拿着）；
// 不走 hostfs：不用等共享目录，手机那边改不到正在用的文件。不能放 /debug_ramdisk：它是 noexec，驱动的代码段映射不了。
//
// 说「不行」的一行格式固定，App 照着认（GpuGuard）：VMGPU FAIL <代码> <细节>。代码：
//   nodriver initramfs 里没有驱动    nokgsl / novmbuf 内核没给设备（参数没带上、内核太旧）
//   open / getprop  打不开手机 GPU、读不到型号    vmbuf 渲染器的缓冲服务没回话
//   timeout / probe 试探程序卡住、异常退出        nohal / install 镜像里没有 vulkan.ranchu.so、盖不上去
//   noangle 系统和 vendor 里都没有 ANGLE，没有东西能把 OpenGL 翻成 Vulkan
// 只有 vm.gpu=adreno 才有的，App 看到就改用 Turnip（上面那些两种都一样走不通）：
//   alib    initramfs 里缺手机的驱动或者我们的小库    adir 没有合适的目录放、放不进去

static const char GPU_HAL[] = "/vendor/lib64/hw/vulkan.ranchu.so";
enum { GPU_NONE, GPU_TURNIP, GPU_ADRENO };
#define ADRENO_SRC GPU_DIR "/adreno"

static void gpu_fail(const char *code, const char *detail) {
    say("VMGPU FAIL %s %s", code, detail);
    sync();
    POWER_OFF();
    die("关机");
}

static long now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000L + t.tv_nsec / 1000000;
}

// 起一个程序，最多等 ms 毫秒；root 不为空就先 chroot 进去；out 不为空就把它的标准输出收进来（截断），否则照用 pid 1 的控制台。
// 返回 waitpid 的状态；-1 = 起不来，-2 = 到时间被杀了。杀不死（卡在宿主的驱动里）也只再等 5 秒，不陪它卡着
static int run_limited(char *const argv[], char *const envp[], const char *root, long ms, char *out, size_t cap) {
    int pfd[2] = {-1, -1};
    size_t got = 0;
    if (out) {
        out[0] = 0;
        if (pipe2(pfd, O_CLOEXEC) < 0) return -1;
    }
    fflush(stdout);
    pid_t pid = fork();
    if (pid == 0) {
        setpgid(0, 0);
        if (out) dup2(pfd[1], 1);
        if (root && (chroot(root) < 0 || chdir("/") < 0)) {
            say("chroot %s 失败（%s）", root, strerror(errno));
            _exit(127);
        }
        execve(argv[0], argv, envp);
        say("exec %s 失败（%s）", argv[0], strerror(errno));
        _exit(127);
    }
    if (out) close(pfd[1]);
    if (pid < 0) {
        if (out) close(pfd[0]);
        return -1;
    }
    setpgid(pid, pid);
    long end = now_ms() + ms;
    int st = 0, ret = -2, killed = 0;
    for (;;) {
        if (out && pfd[0] >= 0) {
            struct pollfd p = {.fd = pfd[0], .events = POLLIN};
            if (poll(&p, 1, 0) > 0) {
                char b[256];
                ssize_t n = read(pfd[0], b, sizeof b);
                if (n > 0) {
                    size_t k = (size_t)n < cap - 1 - got ? (size_t)n : cap - 1 - got;
                    memcpy(out + got, b, k);
                    got += k;
                    out[got] = 0;
                    if (now_ms() <= end) continue;  // 一直说个不停的也要看时间
                }
                if (n <= 0) {
                    close(pfd[0]);
                    pfd[0] = -1;
                }
            }
        }
        pid_t r = waitpid(pid, &st, WNOHANG);
        if (r == pid) {
            if (!killed) ret = st;
            if (!out || pfd[0] < 0) break;
            // 退出和最后几个字一起到：再读一遍管道里剩下的
            struct pollfd p = {.fd = pfd[0], .events = POLLIN};
            if (poll(&p, 1, 0) > 0 && (p.revents & POLLIN)) {
                ssize_t n = read(pfd[0], out + got, cap - 1 - got);
                if (n > 0) out[got + n] = 0;
            }
            break;
        }
        if (r < 0 && errno != EINTR) { ret = -1; break; }
        if (now_ms() > end) {
            if (killed) break;
            killed = 1;
            kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            end = now_ms() + 5000;
        }
        struct timespec t = {0, 20 * 1000000};
        nanosleep(&t, NULL);
    }
    if (out && pfd[0] >= 0) close(pfd[0]);
    return ret;
}

// 设备节点从 devtmpfs 照搬进新根：编号由内核定，这里不写死。没有返回 0
static int gpu_node(const char *name, mode_t mode) {
    char a[96], b[128];
    struct stat st;
    snprintf(a, sizeof a, DEV_DIR "/%s", name);
    snprintf(b, sizeof b, NEWROOT "/dev/%s", name);
    if (stat(a, &st) < 0 || !S_ISCHR(st.st_mode)) return 0;
    char *slash = strrchr(b, '/');
    *slash = 0;
    mkdir(b, 0755);
    *slash = '/';
    if (mknod(b, S_IFCHR | mode, st.st_rdev) < 0 && errno != EEXIST) return 0;
    chmod(b, mode);  // mknod 要扣掉 umask
    return 1;
}

static void gpu_nodes(void) {
    int heap;
    gpu_node("kgsl-3d0", 0666);
    gpu_node("vmbuf", 0666);
    heap = gpu_node("dma_heap/system", 0444);
    if (!heap) say("没有 /dev/dma_heap/system（驱动导不出自己分配的显存，画面缓冲不受影响）");
}

// 试探：真的向手机 GPU 驱动问一句型号，再问一次渲染器的缓冲服务。在 exec 出来的程序里做：进程是在 exec 时变成同址的，
// 只有同址进程能碰手机的 GPU，应用也都是这么来的；它卡住了还能杀掉。所以 vinit 用自己的文件再起一个（--gpu-probe），原因写到标准输出
static int gpu_probe(void) {
    struct kgsl_devinfo info;
    struct kgsl_device_getproperty gp;
    memset(&info, 0, sizeof info);
    memset(&gp, 0, sizeof gp);
    gp.type = KGSL_PROP_DEVICE_INFO;
    gp.value = &info;
    gp.sizebytes = sizeof info;
    int fd = open(DEV_DIR "/kgsl-3d0", O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        printf("open errno=%d%s", errno, errno == ENODEV ? "（不是同址模式）" : "");
        return 1;
    }
    if (ioctl(fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &gp) < 0 || !info.chip_id) {
        printf("getprop errno=%d chip=%#x", errno, info.chip_id);
        return 1;
    }
    close(fd);
    // 要一个不可能有的编号：渲染器回「没有」（ENOENT）或者别的什么都行，说明它在听；内核收不到回答才是 EIO
    fd = open(DEV_DIR "/vmbuf", O_RDWR | O_CLOEXEC);
    struct vmbuf_buf b = {.cb = 0xffffffffu, .fd = -1};
    if (fd < 0 || (ioctl(fd, VMBUF_GET, &b) < 0 && errno == EIO)) {
        printf("vmbuf errno=%d", errno);
        return 1;
    }
    printf("ok chip=%#x gpu_id=%u", info.chip_id, info.gpu_id);
    return 0;
}

// vm.gpu=turnip|adreno：挂分区之前先看这条路通不通。不通就打一行 VMGPU FAIL 关机：选哪个 EGL 是内核命令行定的，
// 客户机这时已经改不了主意，只能让 App 换一种重开。返回用哪个驱动，过了；GPU_NONE = 命令行没要
static int gpu_check(void) {
    char v[16];
    if (!cmdline_get("vm.gpu", v, sizeof v)) return GPU_NONE;
    int how = !strcmp(v, "turnip") ? GPU_TURNIP : !strcmp(v, "adreno") ? GPU_ADRENO : GPU_NONE;
    if (!how) return how;
    if (access(GPU_DIR "/libvulkan_vm.so", R_OK) < 0) gpu_fail("nodriver", GPU_DIR "/libvulkan_vm.so");
    static const char *const NEED[] = {"vulkan.ranchu.so", "mapper.qti.so", "vulkan.adreno.so", "libgsl.so"};  // 别的缺了，包装驱动加载时会说是哪个
    for (size_t i = 0; how == GPU_ADRENO && i < sizeof NEED / sizeof *NEED; i++) {
        char p[128];
        snprintf(p, sizeof p, ADRENO_SRC "/%s", NEED[i]);
        if (access(p, R_OK) < 0) gpu_fail("alib", NEED[i]);
    }
    if (access(DEV_DIR "/kgsl-3d0", F_OK) < 0) gpu_fail("nokgsl", DEV_DIR "/kgsl-3d0");
    if (access(DEV_DIR "/vmbuf", F_OK) < 0) gpu_fail("novmbuf", DEV_DIR "/vmbuf");
    char *argv[] = {"/proc/self/exe", "--gpu-probe", NULL}, *envp[] = {"HOME=/", NULL}, out[200];
    int st = run_limited(argv, envp, NULL, 20000, out, sizeof out);
    if (st == -2) gpu_fail("timeout", "20s");
    if (st < 0 || !WIFEXITED(st) || (WEXITSTATUS(st) && !out[0])) {
        snprintf(out, sizeof out, "status=%#x", (unsigned)st);
        gpu_fail("probe", out);
    }
    if (WEXITSTATUS(st)) {
        char *sp = strchr(out, ' ');
        if (sp) *sp++ = 0;
        gpu_fail(out, sp ? sp : "");
    }
    say("GPU 直通：%s", out);
    return how;
}

// 直通时 OpenGL 靠 ANGLE 翻成 Vulkan，由 androidboot.hardwareegl=angle 点名。安卓 15 起的加载器点到 angle 只去 /system/lib64 找（拆过一加
// 16.0.10 的 libEGL.so，原版也是），不再看 vendor；找不到，每个要画图的进程都会中止。一加的系统里有，别家的不一定带。
// 没有就用 vendor 自己那份：点名改回 emulation，把它绑到 emulation 的文件上，老办法加载，什么系统都认。
// 14 的加载器本来就看 vendor，不用管
static void gpu_angle(void) {
    static const char *const LIB[] = {"libEGL", "libGLESv1_CM", "libGLESv2"};
    static char buf[256 * 1024];
    int sdk = slurp(NEWROOT "/system/build.prop", buf, sizeof buf) > 0 ? prop_int(buf, "ro.build.version.sdk") : 0;
    if (sdk < 35 || access(NEWROOT "/system/lib64/libEGL_angle.so", F_OK) == 0) return;
    for (size_t i = 0; i < sizeof LIB / sizeof *LIB; i++) {
        char from[160], to[160];
        snprintf(from, sizeof from, NEWROOT "/vendor/lib64/egl/%s_angle.so", LIB[i]);
        snprintf(to, sizeof to, NEWROOT "/vendor/lib64/egl/%s_emulation.so", LIB[i]);
        if (access(from, F_OK) < 0) gpu_fail("noangle", from + strlen(NEWROOT));
        if (mount(from, to, NULL, MS_BIND, NULL) < 0) gpu_fail("noangle", to + strlen(NEWROOT));
    }
    if (!replace_in_rc("/vendor/etc/init/hw/init.ranchu.rc", "init.ranchu-egl.rc", "${ro.boot.hardwareegl:-emulation}", "emulation"))
        gpu_fail("noangle", "init.ranchu.rc");
    say("GPU 直通：系统里没有 ANGLE，用 vendor 的那份");
}

// ---- 手机自带的高通驱动（docs/gpu-adreno.md） ----
// 它有一串依赖的库，客户机的链接器只许从 /vendor/lib64 下面加载，那里又不能凭空多出目录（镜像只读，不给整个 lib64 搭一层）：
// 挑一个现成的、小的子目录，照原样抄一份再加上我们的，盖回去。包装驱动（gpu/adreno/hal.c 的 DIRS）按同样的次序去找。
// soundfx 在前：音效是按名字一个个加载的。mediacas 放最后：条件接收服务会把那里每个 .so 都加载一遍来找插件，就把显卡驱动也带进去了（拆过安卓 14 镜像里的程序）。
// 单独挂一层 tmpfs：initramfs 里的文件没法分别记标签（sel.h）；/debug_ramdisk 不许执行，只借它放一下挂载点。抄完一个删一个，不占两份内存
static const char *const ADRENO_DIRS[] = {"/vendor/lib64/soundfx", "/vendor/lib64/mediadrm", "/vendor/lib64/mediacas"};
static const char *adreno_dir;       // 盖在哪个上
static char adreno_so[24][80];       // 我们放进去的文件名：严格模式要给它们记标签
static int adreno_n;

static int adreno_copy(const char *from, const char *to) {
    char b[65536];
    ssize_t n = -1;
    int in = open(from, O_RDONLY | O_CLOEXEC), out = in < 0 ? -1 : open(to, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    while (out >= 0 && (n = read(in, b, sizeof b)) > 0 && write(out, b, n) == n) {}
    int bad = n != 0 || fchmod(out, 0644) < 0;
    int e = errno;
    if (in >= 0) close(in);
    if (out >= 0) close(out);
    errno = e;
    return bad ? -1 : 0;
}

// src 里的文件 name 抄进 dst；ours：记下名字，抄完删掉原来的
static void adreno_put(const char *src, const char *name, const char *dst, int ours) {
    char from[512], to[512];
    struct stat st;
    snprintf(from, sizeof from, "%s/%s", src, name);
    snprintf(to, sizeof to, "%s/%s", dst, name);
    if (stat(from, &st) == 0 && !S_ISREG(st.st_mode)) return;
    if (ours && (adreno_n == sizeof adreno_so / sizeof *adreno_so || strlen(name) >= sizeof *adreno_so)) gpu_fail("adir", name);
    if (adreno_copy(from, to) < 0) {
        snprintf(to, sizeof to, "%.60s %s", name, strerror(errno));
        gpu_fail("adir", to);
    }
    if (!ours) return;
    strcpy(adreno_so[adreno_n++], name);
    unlink(from);
}

static void adreno_fill(const char *src, const char *dst, int ours) {
    DIR *d = opendir(src);
    if (!d) gpu_fail("adir", src);
    for (struct dirent *e; (e = readdir(d));) adreno_put(src, e->d_name, dst, ours);
    closedir(d);
}

static void gpu_adreno_dir(void) {
    static const char AT[] = NEWROOT "/debug_ramdisk/adreno";
    char dst[128];
    for (size_t i = 0; i < sizeof ADRENO_DIRS / sizeof *ADRENO_DIRS && !adreno_dir; i++) if (exists(ADRENO_DIRS[i])) adreno_dir = ADRENO_DIRS[i];
    if (!adreno_dir) gpu_fail("adir", "none");
    // 它先认 AIDL 的缓冲分配器，有的话就去找 mapper.<分配器的名字>，不来找我们的 mapper.qti：接不上，不如开机前就说
    if (exists("/vendor/lib64/hw/mapper.ranchu.so")) gpu_fail("amapper", "mapper.ranchu.so");
    snprintf(dst, sizeof dst, NEWROOT "%s", adreno_dir);
    mkdir(AT, 0755);
    if (mount("tmpfs", AT, "tmpfs", MS_NODEV | MS_NOSUID, "mode=0755,size=192m") < 0) gpu_fail("adir", "tmpfs");
    adreno_fill(dst, AT, 0);
    adreno_fill(ADRENO_SRC, AT, 1);
    // 它不行的时候，每个进程自己换成 Turnip：也放一份在旁边
    adreno_put(GPU_DIR, "libvulkan_vm.so", AT, 1);
    if (mount(AT, dst, NULL, MS_BIND, NULL) < 0) gpu_fail("adir", strerror(errno));
    umount2(AT, MNT_DETACH);
    rmdir(AT);
    say("GPU 直通：手机自带的驱动放在 %s（%d 个文件）", adreno_dir, adreno_n);
}

// 分区和新根的 /dev 都好了以后：放设备节点、让 ueventd 别改掉权限、把驱动盖上去
// 手机自带的驱动每一步都说成功、画面却是黑的（v182 在真机上就是），图形服务自己看不出来。开完机以后截虚拟机自己的屏幕看一眼，
// 连着 3 次（隔 5 秒）除了最上面几行以外全是纯黑，就在 /dev/kgsl-3d0 上说一声，App 换回 Turnip 重启；看到别的颜色就说「不黑」，不再看。
// 截图是图形服务用同一个驱动画的，所以它画不出来时截到的也是黑的。屏幕没点亮、锁屏上要输密码（那个界面不许截）的时候不算，等一会儿再看，最多看 24 次。
// 截图每像素 4 字节，不透明的纯黑只有 A 不是 0，所以去掉 0 以后剩四分之一。最上面 200000 字节（约 35 行）不看：行距是 0 时整屏都画在那里。
// 整段放在双引号里：init 在引号里不动反斜杠，$ 要写成 $$（tokenizer.cpp、util.cpp 的 ExpandProps）。
// 要写成 service，不能用 exec_background：那个的参数 init 展开两遍（执行这条命令时一遍，起进程时又一遍），$$ 到第二遍只剩 $，子进程当场
// abort（v185、v184、v187 的真机日志各一回：cannot expand arguments，堆栈是 do_exec_background → Service::Start → RunService），这一眼就从来没看成过。
// service 那几行读进来时不展开，只在起进程时展开一遍。
#define GPU_LOOK "sleep 8; n=0; b=0; while [ $$n -lt 24 ]; do n=$$((n+1));" \
    " if ! dumpsys power | grep -q mWakefulness=Awake; then b=0; sleep 5; continue; fi;" \
    " k=$$(dumpsys window policy | grep -E -c '^ *(showing|secure)=true');" \
    " t=$$(screencap 2>/dev/null | wc -c);" \
    " if [ $$k -ge 2 ] || [ $$t -lt 400000 ]; then b=0; sleep 5; continue; fi;" \
    " c=$$(screencap 2>/dev/null | tail -c +200001 | tr -d '\\000' | wc -c);" \
    " if [ $$c -ne 0 ] && [ $$((c*4)) -ne $$((t-200000)) ]; then echo -n 'vmadreno: screen ok' >/dev/kgsl-3d0; exit 0; fi;" \
    " b=$$((b+1)); if [ $$b -ge 3 ]; then echo -n 'vmadreno: screen black' >/dev/kgsl-3d0; exit 0; fi; sleep 5; done"
static void gpu_look_rc(void) {
    const char *dom = "bpfloader";
    char rc[1700], v[8];
    if (cmdline_get("vm.base", v, sizeof v) && !strcmp(v, "0")) return;   // v188 的退路：和 v187 一样没有这一眼，也不会替用户重启
    if (sel_on()) dom = "vm_ctl";   // 自成一行：rom-test.sh 拼对照版时按行去掉 sel_
    int n = snprintf(rc, sizeof rc, "\nservice vm-gpulook /system/bin/sh -c \"%s\"\n    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:%s:s0\n"
        "\non property:sys.boot_completed=1\n    start vm-gpulook\n", GPU_LOOK, dom);
    if (n < 0 || (size_t)n >= sizeof rc) die("gpu look rc 太长");
    append_file(init_rc(), "init-look.rc", rc, n);
}

static void gpu_install(int how) {
    // ueventd 冷启动会把每个设备重设一遍权限，没写规则的杂项设备是 0600，应用就打不开了；同名的规则以后读到的为准，vendor 的这份排在 system 后面
    static const char RULES[] = "/dev/kgsl-3d0             0666   system     graphics\n"
        "/dev/vmbuf                0666   system     graphics\n"
        "/dev/dma_heap/system      0444   system     system\n";
    static const char UE[] = "/vendor/etc/ueventd.rc";
    char dst[128];
    gpu_nodes();
    snprintf(dst, sizeof dst, NEWROOT "%s", UE);
    if (access(dst, F_OK) < 0) gpu_fail("install", UE);
    append_file(UE, "ueventd.rc", RULES, sizeof RULES - 1);
    snprintf(dst, sizeof dst, NEWROOT "%s", GPU_HAL);
    if (access(dst, F_OK) < 0) gpu_fail("nohal", GPU_HAL);
    char from[128] = GPU_DIR "/libvulkan_vm.so";
    if (how == GPU_ADRENO) {
        gpu_adreno_dir();
        snprintf(from, sizeof from, NEWROOT "%s/vulkan.ranchu.so", adreno_dir);
        gpu_look_rc();
    }
    chmod(from, 0644);
    if (mount(from, dst, NULL, MS_BIND, NULL) < 0) gpu_fail("install", strerror(errno));
    say("GPU 直通：%s盖到 %s", how == GPU_ADRENO ? "包装驱动" : "Turnip ", GPU_HAL);
    gpu_angle();
}

// 把 /proc 里的一个计数文件逐行打出来，App 收进测试结果
static void gpu_dump(const char *path, const char *tag) {
    FILE *f = fopen(path, "re");
    char l[400];
    if (!f) return;
    for (int i = 0; i < 120 && fgets(l, sizeof l, f); i++) {
        l[strcspn(l, "\n")] = 0;
        if (l[0]) say("%s: %s", tag, l);
    }
    fclose(f);
}

static void gpu_said(const char *name, int st) {
    if (st == -2) say("%s timeout", name);
    else if (st < 0) say("%s fork 失败（%s）", name, strerror(errno));
    else if (WIFEXITED(st)) say("%s exit %d", name, WEXITSTATUS(st));
    else say("%s signal %d", name, WTERMSIG(st));
}

// gpu-hello 是普通的安卓动态程序，要 system 里的链接器和库。按 vm.disks 只挂第一个（根）和 vendor，只读。
// 用 bootstrap 那份链接器和 libc：正式的在 runtime APEX 里，apexd 还没跑。这时也没有 /linkerconfig，链接器会退回自带的默认设置
// （不隔离，找 /system/lib64、/vendor/lib64），LD_LIBRARY_PATH 照样认；bootstrap 要排在前面，/system/lib64 里的 libc.so 是指向 APEX 的断链接。
// 这里出什么事都只说一声就往下走（关机），不能像正式开机那样停住等人看
static void gpu_hello(void) {
    static const char LINKER[] = "/system/bin/bootstrap/linker64";
    if (access(GPU_DIR "/gpu-hello", R_OK) < 0) { say("gpu-hello 没带来，跳过"); return; }
    char disks[512] = "system,vendor";
    cmdline_get("vm.disks", disks, sizeof disks);
    mkdir(NEWROOT, 0755);
    int idx = 0;
    char *save;
    for (char *n = strtok_r(disks, ",", &save); n; n = strtok_r(NULL, ",", &save), idx++) {
        if (idx && strcmp(n, "vendor")) continue;
        char dev[32], dst[64], why[200];
        snprintf(dev, sizeof dev, DEV_DIR "/ubd%c", 'a' + idx);
        snprintf(dst, sizeof dst, NEWROOT "%s", idx ? "/vendor" : "");
        const char *t = detect_fs_try(dev, why, sizeof why);
        if (!t) { say("gpu-hello 没跑：%s（%s）", why, strerror(errno)); return; }
        if (mount(dev, dst, t, MS_RDONLY, NULL) < 0) { say("gpu-hello 没跑：挂载 %s 失败（%s）", n, strerror(errno)); return; }
    }
    if (access(NEWROOT "/system/bin/bootstrap/linker64", X_OK) < 0) { say("gpu-hello 没跑：这个系统没有 %s", LINKER); return; }
    static const char *const FS[][2] = {{"tmpfs", "/dev"}, {"proc", "/proc"}, {"sysfs", "/sys"}, {"tmpfs", "/mnt"}};
    for (size_t i = 0; i < sizeof FS / sizeof FS[0]; i++) {
        char dst[64];
        snprintf(dst, sizeof dst, NEWROOT "%s", FS[i][1]);
        if (mount(FS[i][0], dst, FS[i][0], 0, NULL) < 0) { say("gpu-hello 没跑：挂 %s 失败（%s）", FS[i][1], strerror(errno)); return; }
    }
    static const char *const DEVS[] = {"null", "zero", "random", "urandom"};
    for (size_t i = 0; i < sizeof DEVS / sizeof DEVS[0]; i++) gpu_node(DEVS[i], 0666);
    gpu_nodes();
    if (mkdir(NEWROOT "/mnt/gpu", 0755) < 0 || mount(GPU_DIR, NEWROOT "/mnt/gpu", NULL, MS_BIND, NULL) < 0) {
        say("gpu-hello 没跑：放不进新根（%s）", strerror(errno));
        return;
    }
    // vm.gpu.glyph=毫秒：别的都不测，只画字形图和离屏层这么久（gpu-hello 的 texels.h）。App 的「字形图三分钟」传它
    char glyph[16] = "";
    long gms = cmdline_get("vm.gpu.glyph", glyph, sizeof glyph) ? strtol(glyph, NULL, 10) : 0;
    if (gms < 0 || gms > 600000) gms = 0;
    snprintf(glyph, sizeof glyph, "%ld", gms);
    char *argv[] = {(char *)LINKER, "/mnt/gpu/gpu-hello", "/mnt/gpu/libvulkan_vm.so", "--vmbuf", gms ? "--glyph-only" : NULL, "--glyph-ms", glyph, NULL};
    // 驱动的调试选项（App 的开发者选项）正式开机走属性，这时还没有属性服务，换成环境变量
    char dbg[96] = "TU_DEBUG=";
    int has = cmdline_get("vm.prop.debug.mesa.tu.debug", dbg + 9, sizeof dbg - 9);
    char *envp[] = {"PATH=/system/bin", "HOME=/mnt", "TMPDIR=/mnt", "LD_LIBRARY_PATH=/system/lib64/bootstrap:/system/lib64:/vendor/lib64",
                    has ? dbg : NULL, NULL};
    say("gpu-hello 开始");
    gpu_said("gpu-hello", run_limited(argv, envp, NEWROOT, 120000 + (int)gms, NULL, 0));
}

// vm.gpu.selftest=1|only：挂分区之前跑 /kgslpt-selftest（android/gpu/kgslpt-selftest.c，只测转发，不画东西，不要安卓镜像）。
// 只有 only 时：接着跑 gpu-hello（真的画图，见 gpu_hello），打出内核的计数（/proc/kgslpt，画面缓冲的在 heap 那行），关机（UML 退出）。App 的「GPU 直通测试」传 only；
// 别的值（比如 1）测完继续正常开机，不认识的值当 1。程序的标准输出是 pid 1 的 /dev/console，"G2 …"、"GPU …" 行直接进 App 的日志。
static void gpu_selftest(void) {
    char val[32];
    if (!cmdline_get("vm.gpu.selftest", val, sizeof val)) return;
    int only = !strcmp(val, "only");
    char *argv[] = {"/kgslpt-selftest", NULL};
    char *envp[] = {"HOME=/", "COHOST=vinit", NULL};
    say("gpu-selftest 开始（%s）", only ? "only" : "继续开机");
    gpu_said("gpu-selftest", run_limited(argv, envp, NULL, 60000, NULL, 0));
    if (!only) return;
    gpu_hello();
    gpu_dump("/proc/kgslpt", "kgslpt");
    say("gpu-selftest 完，关机");
    sync();
    POWER_OFF();
    die("关机");
}

// vm.kcheck=only：把各版本安卓要用的内核能力逐项试一遍（kcheck.c，0 = 全部版本），关机。App 的「内核能力」传它，没有磁盘。
// 只认 only：平时开机不跑。它要 /sys（看 BTF）和一个能挂 tmpfs 的 /mnt，反正不往下开机，直接在 initramfs 里建。
static void kernel_check(void) {
    char val[16];
    if (!cmdline_get("vm.kcheck", val, sizeof val) || strcmp(val, "only")) return;
    mkdir("/mnt", 0755);
    mkdir("/sys", 0555);
    if (mount("sysfs", "/sys", "sysfs", 0, NULL) < 0 && errno != EBUSY) say("kcheck：挂 /sys 失败（%s）", strerror(errno));
    char *argv[] = {KCHECK, "0", NULL};
    char *envp[] = {"HOME=/", "COHOST=vinit", NULL};
    say("kcheck 开始");
    gpu_said("kcheck", run_limited(argv, envp, NULL, 120000, NULL, 0));
    say("kcheck 完，关机");
    sync();
    POWER_OFF();
    die("关机");
}

// vm.bpf_skip=1（内核命令行，默认关）：GSI 应急开关，不是修复。
// 背景：Android 16 QPR2 以后的 init 在 load-bpf-programs 里 `exec_start bpfloader`（实际跑 tethering APEX 里的 netbpfload），
// 它失败（日志里是 exit status 38，先 sleep 20 秒）后 bpfloader 服务的 reboot_on_failure 会让 init 重启整机，
// 虚拟机在约 27 秒处反复重启，到不了 zygote。内核补丁 0074 是对症的修（解释器程序报非零 jited_prog_len）；
// 这个开关是 0074 之后日志里仍是 38 时的退路：把 init 里的 `exec_start bpfloader` 换成 `setprop bpf.progs_loaded 1`，
// init 不再等它、也不再因它重启，能看看后面能不能走到 zygote / system_server。
// 代价：/sys/fs/bpf 里没有任何 map / prog，netd 和 system_server 里的 BpfNetMaps 找不到它们，多半崩溃循环，联网、流量统计都不可用。
// 所以默认关，也不自动打开；打开后和 0074 不要同时指望：开着它，bpfloader 根本没跑，0074 得不到验证。
// 取值：1 / on / true 或只写 vm.bpf_skip 开；其他值（0 / off / 空 / 不认识的）和没写都是关。
// 要改的行在哪个 rc 里随版本变：Android 14 在 /system/etc/init/bpfloader.rc，Android 16 在 /system/etc/init/hw/init.rc，
// Android 17 在 /system/etc/init/netbpfload.rc
// （写法都是一行 `exec_start bpfloader`，缩进不同：只认「行首只有空白、后面是行尾」的那一行，注释里提到的同样字串不算，换成同一行的 setprop，缩进原样留着）；三个文件都试，找不到的那个只记一行日志。
// 服务本身（bpfloader.rc / tethering APEX 里的 netbpfload.rc）这个阶段碰不到，只能改调用点。
static int bpf_skip_on(void) {
    char v[16];
    if (cmdline_get("vm.bpf_skip", v, sizeof v)) return !strcmp(v, "1") || !strcmp(v, "on") || !strcmp(v, "true");
    return cmdline_get("vm.bpf_skip", NULL, 0);  // 只写 vm.bpf_skip（没有 =）也算开
}

static void bpf_skip_rc(void) {
    if (!bpf_skip_on()) {
        say("bpf：vm.bpf_skip 没开，bpfloader 照常加载（失败时看诊断摘要的「bpf 加载」一节）");
        return;
    }
    static const char FROM[] = "exec_start bpfloader", TO[] = "setprop bpf.progs_loaded 1";
    if (old_api && old_api <= 30) {
        // 10 的 bpfloader 失败了也照样往下走，不用跳；11 是不等结果的 start
        int r = replace_in_rc_x("/system/etc/init/bpfloader.rc", "bpf-bpfloader.rc", "start bpfloader", TO, 1);
        say(r ? "bpf：vm.bpf_skip=1，已跳过 start bpfloader" : "bpf：vm.bpf_skip=1，这个版本没有可跳的地方");
        return;
    }
    int n = replace_in_rc_x("/system/etc/init/hw/init.rc", "bpf-init.rc", FROM, TO, 1);
    n += replace_in_rc_x("/system/etc/init/bpfloader.rc", "bpf-bpfloader.rc", FROM, TO, 1);
    n += replace_in_rc_x("/system/etc/init/netbpfload.rc", "bpf-netbpfload.rc", FROM, TO, 1);
    if (n > 0) say("bpf：vm.bpf_skip=1，已跳过 exec_start bpfloader（%d 处）。应急，不是修复：没有 bpf map / prog，联网多半不可用", n);
    else say("bpf：vm.bpf_skip=1，但三个 rc 里都没找到「exec_start bpfloader」，没有跳过（init 的写法变了，看上面的日志）");
}

// 找整行的命令 cmd（注释里提到的不算），返回它所在那段「on …」的触发条件（长度写到 len），没有返回 NULL
static const char *rc_trigger(const char *text, const char *cmd, size_t *len) {
    const char *on = NULL;
    size_t on_len = 0, n = strlen(cmd);
    for (const char *p = text; p && *p;) {
        size_t l = strcspn(p, "\r\n"), in = strspn(p, " \t");
        if (in < l) {
            const char *q = p + in;
            size_t m = l - in;
            while (m && (q[m - 1] == ' ' || q[m - 1] == '\t')) m--;
            if (m > 3 && !strncmp(q, "on", 2) && (q[2] == ' ' || q[2] == '\t')) { on = q; on_len = m; }
            else if ((m > 8 && !strncmp(q, "service ", 8)) || (m > 7 && !strncmp(q, "import ", 7))) on = NULL;
            else if (on && m == n && !strncmp(q, cmd, n)) { *len = on_len; return on; }
        }
        p += l;
        p += strspn(p, "\r\n");
    }
    return NULL;
}

// 安卓 15 起：bpfloader 后面接着跑 bpfmaps，把缺了会让 system_server（libmeminfo）、gpuservice 崩溃的表补成空的，见 bpfmaps.c。
// 做法：在写着 exec_start bpfloader 的那个 rc 末尾再加一段同样触发条件的动作。同一个触发条件的动作按读到的先后跑，
// exec_start 和 exec 都要等程序结束才往下走，所以它一定在 bpfloader 之后、zygote-start（late-init 里排在后面）之前。
// 程序放 /postinstall：真手机装系统更新时才用的空目录，虚拟机里用不到。不能放 /debug_ramdisk：那里不许执行，第二阶段还会卸掉。
// 14 的读者没有这张表只当 0，不加。补不了只说一声，照常开机。要在 bpf_skip_rc 之前（它会把 exec_start 那行换掉）。
static void bpf_maps_rc(void) {
    static const char *const F[][2] = {
        {"/system/etc/init/netbpfload.rc", "maps-netbpfload.rc"},
        {"/system/etc/init/hw/init.rc", "maps-init.rc"},
        {"/system/etc/init/bpfloader.rc", "maps-bpfloader.rc"},
    };
    static char buf[256 * 1024];
    int sdk = slurp(NEWROOT "/system/build.prop", buf, sizeof buf) > 0 ? prop_int(buf, "ro.build.version.sdk") : 0;
    if (sdk < 35) return;
    for (size_t i = 0; i < sizeof F / sizeof *F; i++) {
        char src[128], add[384];
        size_t len = 0;
        snprintf(src, sizeof src, NEWROOT "%s", F[i][0]);
        if (slurp(src, buf, sizeof buf) <= 0) continue;
        const char *on = rc_trigger(buf, "exec_start bpfloader", &len);
        if (!on) continue;
        // 写明域：这个文件没有自己的标签，init 遇到算不出域的程序会拒绝执行
        int n = snprintf(add, sizeof add, "%.*s\n    exec u:r:bpfloader:s0 root root -- /postinstall/bpfmaps %d\n", (int)len, on, sdk);
        if (n >= (int)sizeof add) break;
        if (access(BPF_DIR "/bpfmaps", X_OK) < 0 || mount(BPF_DIR, NEWROOT "/postinstall", NULL, MS_BIND, NULL) < 0) {
            say("bpf 空表：放不了程序（errno %d），没加", errno);
            return;
        }
        append_file(F[i][0], F[i][1], add, n);
        say("bpf 空表：%s 里接在 bpfloader 后面跑", F[i][0]);
        return;
    }
    say("bpf 空表：没找到 bpfloader 在哪里起，没加");
}

// 我们的 fstab：只有 /data（不加密）；system 等已经由 vinit 挂好。
// formattable：userdata 是全零的空文件时（手机上 App 没法 mkfs），由安卓自己的 fs_mgr 调 /system/bin/mke2fs 格式化
// ---- 改 vendor 的 hwc3：屏幕刷新率、跟着手机的 vsync（docs/refresh-rate.md）、GPU 直通的栅栏（docs/gpu-turnip.md）、厂商系统的亮度 ----
// 刷新率（HWC_FPS）：vendor 的 hwc3 会问渲染器有几种显示模式，却只拿尺寸和 dpi，周期一律按 ro.boot.qemu.vsync 算，所以虚拟机里只有一种刷新率。
// 改六条指令，让每种模式用渲染器给的帧率。只在 App 传了 vm.fps.modes=1 时做（它确定渲染器答得出帧率才传：旧渲染器答 -1，算出来是 1 Hz）。
//
// 栅栏（HWC_FENCE）：SurfaceFlinger 自己合成的那一帧（client target）带着「画完了」的栅栏，hwc3 直接送显那条路不等它，只当成送显的
// 栅栏还回去。原来画和送显都走渲染器的 GL，先后不会乱；Turnip 画的是另一个上下文，渲染器会读到没画完的画面。而且送显（rcFBPost）
// 没有回话，上一帧的缓冲马上被拿去画下一帧，渲染器可能还在读。所以 GPU 直通时改七条指令：先等栅栏（最多 3 秒，和应用图层那条路一样），
// 不再还栅栏；送显以后问渲染器一句 rcGetFBParam 代替单纯的 flush：渲染器按顺序做，送显要等画完、读完才返回，收到回话就是读完了。
// 应用图层那条路（rcComposeAsync 后面跟着要回话的 rcCreateSyncKHR）本来就这么等，不用改。
//
// 跟着手机的 vsync（HWC_VSYNC）：hwc3 的 vsync 线程自己按「上一次 + 周期的整数倍」算下一次，和手机屏幕没有关系，两边慢慢错开，
// 隔一阵就有一帧显示两次或者白等一帧。改六条指令，把这笔账交给内核算：prctl(0x7647, 上一次, 周期)。内核手里有手机的 vsync 时刻
// （App 每秒送一次，goldfish pipe 的 GFPIPE_VSYNC）就落到手机的格子上，没有、或者 5 秒没更新，算出来和原来一样。
// 只在 App 传了 vm.vsync=1、而且这里先问过内核、它答得出来时才改：老内核对这个 prctl 回 -EINVAL，hwc3 会拿它当时刻，不停地空转。
//
// 亮度（HWC_BRIGHT）：这个 hwc3 的 setBrightness 只会回「不支持」（8），-1（关背光）回「参数不对」（4）。原版安卓的日志里没见 SurfaceFlinger 发过它，
// 厂商的发，而且和送显在同一批命令里，日志里紧跟着就是那一帧 present failed。改两条指令，什么亮度都回 0。
// 虚拟机没有背光：回 0 只表示收到了，不编数值，画面的明暗也不变。
// 只给一加布局的厂商系统（rom_on 而且不是 rom_std）打，原版和别家的一条指令都不多改；附加内核参数 vm.hwc.bright=0 退回。
//
// 主机合成（HWC_COMPOSE）：hwc3 本来会把几个图层交给渲染器一次画完（rcComposeAsync），虚拟机不用自己再画一遍整屏。可是 SurfaceFlinger
// 开机时一定会发一次颜色变换，hwc3 收到就记下「有颜色变换」，不看是不是单位矩阵，也从来不清，于是每一帧都退回虚拟机自己画。
// 改成：矩阵不是单位矩阵才算有（夜间模式、色弱矫正照旧由虚拟机画），换回单位矩阵就恢复。图层自己的颜色变换一样。
// 渲染器画不了的图层：有自己的颜色变换、亮度不是 1（HDR 和 SDR 混着）、不是 sRGB（P3、HDR；普通视频见下面的 HWC_VIDEO）。原来整屏都退回，碰不到；
// 现在要明说画不了。有一层画不了，这一帧就照旧全部由虚拟机画，和原来一模一样。
// 主机合成的帧也不还送显栅栏（和 HWC_FENCE 一样）：它响的时刻是显卡画完，不是屏幕刷新，SurfaceFlinger 拿去算 vsync 会算歪。
// 只在 App 传了 vm.hwc.compose=1 时做；安全模式、自动恢复不带。
//
// 栅栏跟着帧走（HWC_PASS，内核补丁 0226，android/README.md 的 v185）：送整屏、主机合成两条路都要等虚拟机的 GPU 画完，hwc3 的主线程才往下走。
// 有模糊的时候整屏是 SurfaceFlinger 用 GPU 画的，这一等就是那一帧里最长的一段。直通时画的和送显的是同一块显卡，所以把栅栏交给渲染器，
// 让显卡自己等，hwc3 接着送显。Turnip 和手机自带的驱动都走内核的 kgsl 直通，栅栏是同一种，不分。
// 只在直通、主机合成也打、App 传了 vm.hwc.fence=1、内核答得出来时打。内核或渲染器不收的那一个，照旧当场等它画完。
//
// 普通视频也由主机画（HWC_VIDEO）：视频图层是 BT.709 / BT.601、170M 曲线，上面只认 sRGB，所以放视频时每一帧整屏都退回虚拟机画。
// YUV 的矩阵和限幅在宿主解码、上传时已经转过，差的只有这条曲线。SurfaceFlinger 自带一个开关 debug.sf.treat_170m_as_sRGB（默认关）：
// 打开后，交给 hwc3 的和它自己画的都把 170M 当 sRGB，只换传输、不换标准和范围，两条路颜色一样，渲染器不用改。
// 所以两样一起做：video_prop() 写这条属性，hwc3 多认「BT.709 / BT.601 + sRGB」。170M 本身仍然不认：属性没生效时图层还带着它，
// 照旧整屏退回，不会画错色。HDR、P3、BT.2020、线性、扩展范围也照旧退回。只在主机合成也打、App 传了 vm.hwc.video=1 时做。
//
// 模拟器镜像的 vendor 换了就不是这个文件，按整个文件的 SHA-256 认，认不出就不动。
// 改过的副本不能放 /debug_ramdisk：那里是 noexec，第二阶段 init 还要把它卸掉，底下不能留挂载点。另挂一个 tmpfs，绑定好以后就摘掉。
// 不加 nosuid：init 启动服务时要换 SELinux 域，nosuid 的挂载点上可能不让换。
// 标签：策略还没加载，这时写进 tmpfs 的标签不算数，加载后它是 tmpfs，init 会以「没有域转换」拒绝启动服务。
// 所以 rc 里写明 seclabel（原本就是从文件标签推出这个域），再在 early-init 把文件的标签恢复成原来的。
//
// 结果各一行，App 照着认：fps patch ok / fps patch skipped (原因)，hwc3 fence patch、vsync patch、brightness patch、compose patch、fence pass patch、video patch 也是这两种。
//
// 哪一步不行都照常开机：刷新率固定；直通的画面可能闪、缺块；vsync 还是它自己的定时器；调亮度照旧回「不支持」；整屏照旧由虚拟机自己画。
#define HWC_BIN "/vendor/bin/hw/android.hardware.graphics.composer3-service.ranchu"
#define HWC_RC "/vendor/etc/init/hwc3.rc"
#define HWC_SIZE 348296
static const unsigned char HWC_SHA[32] = {
    0x44, 0xd2, 0xc8, 0xa5, 0xec, 0x5e, 0xad, 0x76, 0x0c, 0xa0, 0x53, 0x69, 0xe6, 0x44, 0xd2, 0xcf,
    0x0f, 0x5c, 0x10, 0x15, 0xa9, 0x10, 0x1c, 0x6c, 0xa7, 0x4c, 0x01, 0x8a, 0xd5, 0x44, 0x70, 0xd3};
struct hwc_fix { uint32_t off, from, to; };
static const struct hwc_fix HWC_FPS[] = {
    {0x326c0, 0x1ad40914, 0x2a0803f4},  // mov  w20, w8         留住 10^9（原来在这里除好了统一的周期）
    {0x32758, 0x52800062, 0x528000a2},  // mov  w2, #5          第三次问的是 FB_FPS，不是 FB_XDPI
    {0x32760, 0x2a0003fb, 0x1ac00a9b},  // udiv w27, w20, w0    这个模式的周期
    {0x32780, 0x29066ffa, 0x290603fa},  // stp  w26, w0, [sp, #0x30]    高、横向 dpi（渲染器里两个方向一样）
    {0x32784, 0x290753e0, 0x29076fe0},  // stp  w0, w27, [sp, #0x38]    竖向 dpi、周期
    {0x31d98, 0x54fff76b, 0x54fff760},  // b.eq                 比较两个模式同不同组：最后一项写成了「小于」，尺寸一样反而分成不同组
}, HWC_FENCE[] = {
    // HostFrameComposer::presentDisplay：没有应用图层、直接送显的那条路，w0 是 client target 的栅栏（小于 0 的上一条已经跳走了）
    {0x40674, 0x940023db, 0x52817701},  // mov  w1, #3000       原来是 bl dup
    {0x40678, 0x12800008, 0x9400256e},  // bl   sync_wait
    {0x4067c, 0x2a0003e1, 0x1400009e},  // b    0x408f4         原来「没有栅栏」走的地方：还 -1
    // HostFrameComposer::post：rcFBPost 之后，x21 是编码器，连接的锁还拿着。原来是 stream->flush()，要回话的调用自己会先 flush
    {0x412b0, 0xf9400ac0, 0xf94022a8},  // ldr  x8, [x21, #0x40]    rcGetFBParam
    {0x412b4, 0xb4000080, 0xaa1503e0},  // mov  x0, x21
    {0x412b8, 0xf9400008, 0x52800021},  // mov  w1, #1          FB_WIDTH，问什么都行
    {0x412bc, 0xf9402d08, 0xd503201f},  // nop                  下一条 blr x8 不变
}, HWC_VSYNC[] = {
    // VsyncThread::threadLoop：x19 是对象，[x19, #0x68] 上一次的时刻，x21 周期，算完放 x22。原来：
    // x22 = 上一次 + ((现在 - 上一次) / 周期 + 1) * 周期。后面睡到 x22，再把它记成「上一次」，都不变
    {0x4356c, 0x94001865, 0x528ec8e0},  // mov  w0, #0x7647     原来是 bl 取现在的时刻，内核自己知道
    {0x43570, 0xf9403668, 0xf9403661},  // ldr  x1, [x19, #0x68]
    {0x43574, 0xcb080009, 0xaa1503e2},  // mov  x2, x21
    {0x43578, 0x9ad50d29, 0x528014e8},  // mov  w8, #167        __NR_prctl
    {0x4357c, 0x9b0956a9, 0xd4000001},  // svc  #0
    {0x43580, 0x8b080136, 0xaa0003f6},  // mov  x22, x0
}, HWC_BRIGHT[] = {
    // Display::setBrightness：s0 是亮度，开头是 fcmp s0, #0；0x2e60c 是「回 8」，后面就是 ret
    {0x2e60c, 0x52800100, 0x52800000},  // mov  w0, #0          原来回 8 = 不支持
    {0x2e5cc, 0x54000205, 0x14000010},  // b    0x2e60c         原来是 b.pl：小于 0 的（-1 = 关背光）打一行日志、回 4
}, HWC_COMPOSE[] = {
    // Display::setColorTransform：x19 是对象，x20 指向传来的 vector。矩阵照存 +0x20c，+0x24c「有颜色变换」原来一律写 1，改成算出来的
    {0x2e584, 0x6f00e400, 0xf9400288},  // ldr x8, [x20]
    {0x2e588, 0x52800028, 0xad400500},  // ldp q0, q1, [x8]
    {0x2e590, 0xaa1303e0, 0xad410d02},  // ldp q2, q3, [x8, #0x20]
    {0x2e594, 0x39093268, 0xad000520},  // stp q0, q1, [x9]
    {0x2e598, 0xad000120, 0xad010d22},  // stp q2, q3, [x9, #0x20]
    {0x2e59c, 0xad010120, 0x94004f44},  // bl 0x422ac                     下面那个「是不是单位矩阵」
    {0x2e5a0, 0xf9400288, 0x39093268},  // strb w8, [x19, #0x24c]
    {0x2e5a4, 0xad410101, 0xaa1303e0},  // mov x0, x19                    接着是原来的解锁
    {0x2e5a8, 0xad400903, 0xd503201f},  // nop
    {0x2e5ac, 0xad010121, 0xd503201f},  // nop
    {0x2e5b0, 0xad000923, 0xd503201f},  // nop
    // HostFrameComposer::validateDisplay 的循环：原来问的是 getCompositionType
    {0x401d8, 0x94000826, 0x94000828},  // bl 0x42278                     下面那个「主机画不画得了」
    // HostFrameComposer::presentDisplay 主机合成那条路还给 SurfaceFlinger 的送显栅栏；图层自己的栅栏是另外 dup 的，不变
    {0x4102c, 0x9400216d, 0x12800000},  // mov w0, #-0x1                  原来是 bl dup；-1 的走法后面本来就有
    // Layer::getCompositionType：只是取 +0x34，原来另外 29 条是拼一个没人看的错误，腾出来放下面两个
    {0x42270, 0xd10143ff, 0xb9403400},  // ldr w0, [x0, #0x34]
    {0x42274, 0xa9027bfd, 0xd65f03c0},  // ret
    // 主机画不画得了：x0 是图层，回它的合成方式，画不了的回 1（CLIENT）。+0xc8 亮度不是 1、+0xc4 有自己的颜色变换、
    // +0x38 数据空间有 sRGB（0x08810000）以外的位、合成方式大于 4，都算画不了
    {0x42278, 0xf9001bf5, 0x52a11029},  // mov w9, #0x8810000
    {0x4227c, 0xa9044ff4, 0xb940c80a},  // ldr w10, [x0, #0xc8]
    {0x42280, 0x910083fd, 0x3943100b},  // ldrb w11, [x0, #0xc4]
    {0x42284, 0xd53bd055, 0x2946a000},  // ldp w0, w8, [x0, #0x34]
    {0x42288, 0xf94016a8, 0x52a7f00c},  // mov w12, #0x3f800000
    {0x4228c, 0xf81f83a8, 0x0a290108},  // bic w8, w8, w9
    {0x42290, 0xb9403413, 0x4a0c014a},  // eor w10, w10, w12
    {0x42294, 0xa9007fff, 0x2a0a0108},  // orr w8, w8, w10
    {0x42298, 0xf9000bff, 0x2a0b0108},  // orr w8, w8, w11
    {0x4229c, 0x7100227f, 0x7100011f},  // cmp w8, #0x0
    {0x422a0, 0x54000143, 0x7a440802},  // ccmp w0, #0x4, #0x2, eq
    {0x422a4, 0xaa0003f4, 0x1a9f9400},  // csinc w0, w0, wzr, ls
    {0x422a8, 0x910003e8, 0xd65f03c0},  // ret
    // 是不是单位矩阵：q0–q3 是四行，w8 回 0 = 是、1 = 不是。只动 v0–v7 和 w8
    {0x422ac, 0x2a1303e0, 0x1e2e1004},  // fmov s4, #1.00000000
    {0x422b0, 0x94001e30, 0x6e046085},  // ext v5.16b, v4.16b, v4.16b, #0xc
    {0x422b4, 0x394003e8, 0x6e044086},  // ext v6.16b, v4.16b, v4.16b, #0x8
    {0x422b8, 0xb9403693, 0x6e042087},  // ext v7.16b, v4.16b, v4.16b, #0x4
    {0x422bc, 0x36000068, 0x4e24e400},  // fcmeq v0.4s, v0.4s, v4.4s
    {0x422c0, 0xf9400be0, 0x4e25e421},  // fcmeq v1.4s, v1.4s, v5.4s
    {0x422c4, 0x94001cc3, 0x4e26e442},  // fcmeq v2.4s, v2.4s, v6.4s
    {0x422c8, 0xf94016a8, 0x4e27e463},  // fcmeq v3.4s, v3.4s, v7.4s
    {0x422cc, 0xf85f83a9, 0x4e211c00},  // and v0.16b, v0.16b, v1.16b
    {0x422d0, 0xeb09011f, 0x4e231c42},  // and v2.16b, v2.16b, v3.16b
    {0x422d4, 0x540000e1, 0x4e221c00},  // and v0.16b, v0.16b, v2.16b
    {0x422d8, 0x2a1303e0, 0x6eb1a800},  // uminv s0, v0.4s
    {0x422dc, 0xa9444ff4, 0x1e260008},  // fmov w8, s0
    {0x422e0, 0xa9427bfd, 0x11000508},  // add w8, w8, #0x1
    {0x422e4, 0xf9401bf5, 0xd65f03c0},  // ret
    // Layer::setColorTransform：x0 是图层，x10 是矩阵。照存 +0x84，+0xc4 也改成算出来的
    {0x42cd4, 0x6f00e400, 0xaa0003eb},  // mov x11, x0
    {0x42cd8, 0xaa0003e8, 0xad400540},  // ldp q0, q1, [x10]
    {0x42cdc, 0x52800029, 0xad410d42},  // ldp q2, q3, [x10, #0x20]
    {0x42ce0, 0x2a1f03e0, 0x3c884160},  // stur q0, [x11, #0x84]
    {0x42ce4, 0x39031109, 0x3c894161},  // stur q1, [x11, #0x94]
    {0x42ce8, 0x3c8b4100, 0x3c8a4162},  // stur q2, [x11, #0xa4]
    {0x42cec, 0x3c8a4100, 0x3c8b4163},  // stur q3, [x11, #0xb4]
    {0x42cf0, 0x3c894100, 0xaa1e03ec},  // mov x12, x30
    {0x42cf4, 0x3c884100, 0x97fffd6e},  // bl 0x422ac
    {0x42cf8, 0xf9400029, 0x39031168},  // strb w8, [x11, #0xc4]
    {0x42cfc, 0xad410121, 0x2a1f03e0},  // mov w0, wzr
    {0x42d00, 0xad400923, 0xd65f0180},  // ret x12
}, HWC_PASS[] = {
    // 代码段最后一页剩下的零（0x4a360–0x4b000，和代码一起映射成可执行）里放一个小函数
    // 代替 sync_wait(w0 栅栏, w1 毫秒)：prctl(0x7648, 栅栏)，内核说 0 = 响过了或者已经交给渲染器的显卡去等；别的照旧自己等
    {0x4a380, 0x00000000, 0x2a0003e9},  // mov w9, w0
    {0x4a384, 0x00000000, 0x2a0103ea},  // mov w10, w1
    {0x4a388, 0x00000000, 0x2a0003e1},  // mov w1, w0
    {0x4a38c, 0x00000000, 0x528ec900},  // mov w0, #0x7648
    {0x4a390, 0x00000000, 0x528014e8},  // mov w8, #0xa7
    {0x4a394, 0x00000000, 0xd4000001},  // svc #0
    {0x4a398, 0x00000000, 0xb4000080},  // cbz x0, 0x4a3a8
    {0x4a39c, 0x00000000, 0x2a0903e0},  // mov w0, w9
    {0x4a3a0, 0x00000000, 0x2a0a03e1},  // mov w1, w10
    {0x4a3a4, 0x00000000, 0x17fffe23},  // b 0x49c30
    {0x4a3a8, 0x00000000, 0xd65f03c0},  // ret
    {0x40678, 0x9400256e, 0x94002742},  // bl 0x4a380   整屏送显以前等 client target（HWC_FENCE 刚把它改成 bl sync_wait）
    {0x40c20, 0x94002404, 0x940025d8},  // bl 0x4a380   主机合成以前等每个图层
}, HWC_VIDEO[] = {
    // 主机画不画得了，代替 HWC_COMPOSE 那个（紧跟在 HWC_PASS 的小函数后面）：x0 是图层，回合成方式，画不了回 1。亮度、自己的颜色变换、
    // 以前认的数据空间都照旧；另外多认一种：DEVICE 图层，标准 1–5（BT.709、BT.601 各种）、传输正好是 sRGB、范围是全或限、别的位都没有
    {0x4a3ac, 0x00000000, 0xb940c80a},  // ldr w10, [x0, #0xc8]
    {0x4a3b0, 0x00000000, 0x3943100b},  // ldrb w11, [x0, #0xc4]
    {0x4a3b4, 0x00000000, 0x2946a000},  // ldp w0, w8, [x0, #0x34]
    {0x4a3b8, 0x00000000, 0x52a7f00c},  // mov w12, #0x3f800000
    {0x4a3bc, 0x00000000, 0x4a0c014a},  // eor w10, w10, w12
    {0x4a3c0, 0x00000000, 0x2a0b014a},  // orr w10, w10, w11
    {0x4a3c4, 0x00000000, 0x350002ea},  // cbnz w10, 0x4a420
    {0x4a3c8, 0x00000000, 0x52a11029},  // mov w9, #0x8810000
    {0x4a3cc, 0x00000000, 0x0a290109},  // bic w9, w8, w9
    {0x4a3d0, 0x00000000, 0x34000229},  // cbz w9, 0x4a414
    {0x4a3d4, 0x00000000, 0x7100081f},  // cmp w0, #0x2
    {0x4a3d8, 0x00000000, 0x54000241},  // b.ne 0x4a420
    {0x4a3dc, 0x00000000, 0x7202451f},  // tst w8, #0xc000ffff
    {0x4a3e0, 0x00000000, 0x54000201},  // b.ne 0x4a420
    {0x4a3e4, 0x00000000, 0x53105509},  // ubfx w9, w8, #16, #6
    {0x4a3e8, 0x00000000, 0x51000529},  // sub w9, w9, #0x1
    {0x4a3ec, 0x00000000, 0x7100113f},  // cmp w9, #0x4
    {0x4a3f0, 0x00000000, 0x54000188},  // b.hi 0x4a420
    {0x4a3f4, 0x00000000, 0x531b7509},  // ubfx w9, w8, #27, #3
    {0x4a3f8, 0x00000000, 0x51000529},  // sub w9, w9, #0x1
    {0x4a3fc, 0x00000000, 0x7100053f},  // cmp w9, #0x1
    {0x4a400, 0x00000000, 0x54000108},  // b.hi 0x4a420
    {0x4a404, 0x00000000, 0x53166909},  // ubfx w9, w8, #22, #5
    {0x4a408, 0x00000000, 0x7100093f},  // cmp w9, #0x2
    {0x4a40c, 0x00000000, 0x540000a1},  // b.ne 0x4a420
    {0x4a410, 0x00000000, 0xd65f03c0},  // ret
    {0x4a414, 0x00000000, 0x7100101f},  // cmp w0, #0x4
    {0x4a418, 0x00000000, 0x1a9f9400},  // csinc w0, w0, wzr, ls
    {0x4a41c, 0x00000000, 0xd65f03c0},  // ret
    {0x4a420, 0x00000000, 0x52800020},  // mov w0, #0x1
    {0x4a424, 0x00000000, 0xd65f03c0},  // ret
    {0x401d8, 0x94000828, 0x94002875},  // bl 0x4a3ac
};

static void sha256(const unsigned char *p, size_t n, unsigned char out[32]) {
    // 常数是前 64 个质数立方根、前 8 个质数平方根的小数部分
    static const uint32_t K[64] = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be,
        0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa,
        0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85,
        0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3,
        0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f,
        0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};
    uint32_t h[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
#define ROR(x, k) ((x) >> (k) | (x) << (32 - (k)))
    size_t blocks = (n + 8) / 64 + 1;
    for (size_t b = 0; b < blocks; b++) {
        unsigned char m[64] = {0};
        size_t at = b * 64;
        if (at < n) memcpy(m, p + at, n - at < 64 ? n - at : 64);
        if (at <= n && n - at < 64) m[n - at] = 0x80;
        if (b == blocks - 1)
            for (int i = 0; i < 8; i++) m[63 - i] = (uint64_t)n * 8 >> (8 * i);
        uint32_t w[64], v[8];
        for (int i = 0; i < 16; i++) w[i] = (uint32_t)m[4 * i] << 24 | m[4 * i + 1] << 16 | m[4 * i + 2] << 8 | m[4 * i + 3];
        for (int i = 16; i < 64; i++)
            w[i] = w[i - 16] + w[i - 7] + (ROR(w[i - 15], 7) ^ ROR(w[i - 15], 18) ^ w[i - 15] >> 3) +
                   (ROR(w[i - 2], 17) ^ ROR(w[i - 2], 19) ^ w[i - 2] >> 10);
        memcpy(v, h, sizeof v);
        for (int i = 0; i < 64; i++) {
            uint32_t t1 = v[7] + (ROR(v[4], 6) ^ ROR(v[4], 11) ^ ROR(v[4], 25)) + ((v[4] & v[5]) ^ (~v[4] & v[6])) + K[i] + w[i];
            uint32_t t2 = (ROR(v[0], 2) ^ ROR(v[0], 13) ^ ROR(v[0], 22)) + ((v[0] & v[1]) ^ (v[0] & v[2]) ^ (v[1] & v[2]));
            memmove(v + 1, v, 7 * sizeof v[0]);
            v[4] += t1;
            v[0] = t1 + t2;
        }
        for (int i = 0; i < 8; i++) h[i] += v[i];
    }
#undef ROR
    for (int i = 0; i < 32; i++) out[i] = h[i / 4] >> (24 - 8 * (i % 4));
}

static int write_file(const char *path, const void *data, size_t n) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    size_t at = 0;
    ssize_t r = 0;
    while (at < n && (r = write(fd, (const char *)data + at, n - at)) > 0) at += r;
    return close(fd) < 0 || at < n ? -1 : 0;
}

enum { HWC_WANT_FPS = 1, HWC_WANT_FENCE = 2, HWC_WANT_VSYNC = 4, HWC_WANT_BRIGHT = 8, HWC_WANT_COMPOSE = 16, HWC_WANT_PASS = 32, HWC_WANT_VIDEO = 64 };
static const char *const HWC_NAME[] = {"fps", "hwc3 fence", "vsync", "brightness", "compose", "fence pass", "video"};  // 和上面的位、hwc_patch() 里的 SETS 一个次序
enum { HWC_KINDS = sizeof HWC_NAME / sizeof HWC_NAME[0] };

// 说一声没打上；要了哪几样就说哪几样
static int hwc_skip(int want, const char *fmt, ...) {
    char why[120];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(why, sizeof why, fmt, ap);
    va_end(ap);
    for (int k = 0; k < HWC_KINDS; k++)
        if (want >> k & 1) say("%s patch skipped (%s)", HWC_NAME[k], why);
    return 0;
}

// 内核会不会算「下一次 vsync」（PR_GFVSYNC_NEXT）。不走 prctl()：它的返回值只有 32 位
#ifndef HWC_ASK_KERNEL
#define HWC_ASK_KERNEL(last, period) syscall(SYS_prctl, 0x7647, (unsigned long)(last), (unsigned long)(period), 0UL, 0UL)
#endif
// 内核能不能把虚拟机的栅栏交给渲染器（PR_VMBUF_FENCE，补丁 0226；没有直通的 /dev/vmbuf 也答不能）
#ifndef HWC_ASK_FENCE
#define HWC_ASK_FENCE() syscall(SYS_prctl, 0x7648, -1L, 0UL, 0UL, 0UL)
#endif
static int kernel_knows_vsync(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    const long long now = ts.tv_sec * 1000000000ll + ts.tv_nsec, period = 16666667;
    const long long next = HWC_ASK_KERNEL(now, period);
    return next > now && next < now + 1000000000ll;
}

// 普通视频也由主机画：要主机合成也打
static int want_video(void) {
    char v[8] = "";
    return cmdline_get("vm.hwc.compose", v, sizeof v) && !strcmp(v, "1") && cmdline_get("vm.hwc.video", v, sizeof v) && !strcmp(v, "1");
}

// prop_overrides() 拼好它那一段以后调，返回新的长度。用户用 vm.prop 给了同名的就不写；hwc3 不是认得的那个（大小不对）也不写，
// 免得没人接视频、颜色却变了。放不下也不写：那样只是视频照旧退回
static size_t video_prop(char *out, size_t sz, size_t used) {
    static const char P[] = "debug.sf.treat_170m_as_sRGB=1\n";
    struct stat st;
    if (!want_video() || cmdline_get("vm.prop.debug.sf.treat_170m_as_sRGB", NULL, 0) || sizeof P > sz - used ||
        stat(NEWROOT HWC_BIN, &st) < 0 || st.st_size != HWC_SIZE) return used;
    memcpy(out + used, P, sizeof P);
    return used + sizeof P - 1;
}

// gpu = 这次是 GPU 直通。1 = 打上了，0 = 没打（原来的文件还在用）
static int hwc_patch(int gpu) {
    static const char BIN[] = NEWROOT HWC_BIN, RC[] = NEWROOT HWC_RC, DIR[] = NEWROOT "/debug_ramdisk/fps";
    static const char COPY[] = NEWROOT "/debug_ramdisk/fps/hwc3", RC_COPY[] = NEWROOT "/debug_ramdisk/hwc3.rc";
    static const char SERVICE[] = "service vendor.hwcomposer-3 " HWC_BIN "\n";
    static unsigned char bin[HWC_SIZE + 2];  // slurp 要多两个字节：结尾的 0，和用来看出「文件更大」的一个
    static char rc[4096], rc2[sizeof rc + 512];
    char v[8] = "";
    int want = gpu ? HWC_WANT_FENCE : 0;
    if (cmdline_get("vm.fps.modes", v, sizeof v) && !strcmp(v, "1")) want |= HWC_WANT_FPS;
    if (cmdline_get("vm.vsync", v, sizeof v) && !strcmp(v, "1")) {
        if (kernel_knows_vsync()) want |= HWC_WANT_VSYNC;
        else hwc_skip(HWC_WANT_VSYNC, "kernel");
    }
    if (rom_on && !rom_std && !(cmdline_get("vm.hwc.bright", v, sizeof v) && !strcmp(v, "0"))) want |= HWC_WANT_BRIGHT;
    if (cmdline_get("vm.hwc.compose", v, sizeof v) && !strcmp(v, "1")) want |= HWC_WANT_COMPOSE;
    // 叠在上面两样上：没有直通就没有这种栅栏，渲染器也只在主机合成开着时收
    if (gpu && want & HWC_WANT_COMPOSE && cmdline_get("vm.hwc.fence", v, sizeof v) && !strcmp(v, "1")) {
        if (HWC_ASK_FENCE() == 0) want |= HWC_WANT_PASS;
        else hwc_skip(HWC_WANT_PASS, "kernel");
    }
    if (want_video()) want |= HWC_WANT_VIDEO;
    if (!want) return 0;

    const char *why = "write";
    struct stat st;
    unsigned char sum[32];
    ssize_t n = stat(BIN, &st) == 0 && S_ISREG(st.st_mode) ? slurp(BIN, (char *)bin, sizeof bin) : -1;
    if (n == -1) return hwc_skip(want, "nohwc");
    if (n == HWC_SIZE) sha256(bin, n, sum);
    if (n != HWC_SIZE || memcmp(sum, HWC_SHA, sizeof sum)) return hwc_skip(want, "unknown hwc3, %lld bytes", (long long)st.st_size);
    const struct { const struct hwc_fix *fix; size_t n; } SETS[] = {
        {HWC_FPS, sizeof HWC_FPS / sizeof HWC_FPS[0]}, {HWC_FENCE, sizeof HWC_FENCE / sizeof HWC_FENCE[0]},
        {HWC_VSYNC, sizeof HWC_VSYNC / sizeof HWC_VSYNC[0]}, {HWC_BRIGHT, sizeof HWC_BRIGHT / sizeof HWC_BRIGHT[0]},
        {HWC_COMPOSE, sizeof HWC_COMPOSE / sizeof HWC_COMPOSE[0]}, {HWC_PASS, sizeof HWC_PASS / sizeof HWC_PASS[0]},
        {HWC_VIDEO, sizeof HWC_VIDEO / sizeof HWC_VIDEO[0]}};
    _Static_assert(sizeof SETS / sizeof SETS[0] == HWC_KINDS, "HWC_NAME");
    for (size_t k = 0; k < HWC_KINDS; k++)
        for (const struct hwc_fix *f = SETS[k].fix; (want >> k & 1) && f < SETS[k].fix + SETS[k].n; f++) {
            uint32_t w;
            memcpy(&w, bin + f->off, 4);  // 两边都是小端
            if (w != f->from) return hwc_skip(want, "word %#x", f->off);  // 走不到：SHA-256 对上了
            memcpy(bin + f->off, &f->to, 4);
        }

    char *at = NULL;
    if (slurp(RC, rc, sizeof rc) > 0 && (at = strstr(rc, SERVICE)) && (at != rc && at[-1] != '\n')) at = NULL;
    if (!at || strstr(rc, "seclabel")) return hwc_skip(want, "hwc3.rc");
    at += sizeof SERVICE - 1;
    int len = snprintf(rc2, sizeof rc2, "%.*s    seclabel u:r:hal_graphics_composer_default:s0\n%s\n\non early-init\n    restorecon " HWC_BIN "\n",
                       (int)(at - rc), rc, at);

    mkdir(DIR, 0755);
    if (mount("tmpfs", DIR, "tmpfs", MS_NODEV, "mode=0755,size=1m") < 0) return hwc_skip(want, "tmpfs errno %d", errno);
    int ok = 0;
    if (write_file(COPY, bin, HWC_SIZE) == 0 && chown(COPY, st.st_uid, st.st_gid) == 0 && chmod(COPY, st.st_mode & 07777) == 0 &&
        write_file(RC_COPY, rc2, len) == 0 && chmod(RC_COPY, 0644) == 0) {
        why = "bind";
        // 先 rc 后程序：只换了 rc 也没事（域和标签写的都是它原来的），只换了程序就起不来
        if (mount(RC_COPY, RC, NULL, MS_BIND, NULL) == 0) {
            if (mount(COPY, BIN, NULL, MS_BIND, NULL) == 0) ok = 1;
            else umount2(RC, MNT_DETACH);
        }
    }
    int e = errno;
    umount2(DIR, MNT_DETACH);
    rmdir(DIR);
    if (!ok) return hwc_skip(want, "%s errno %d", why, e);
    for (int k = 0; k < HWC_KINDS; k++)
        if (want >> k & 1) say("%s patch ok", HWC_NAME[k]);
    return 1;
}

// ---- 安卓 17 起的 libui 不认老的显存分配程序 ----
// 17 的 libui 按 ro.build.version.sdk 判断：大于 35 就只认 gralloc 4、5，找不到就断言「gralloc-mapper is missing」。
// 我们用的安卓 14 模拟器 vendor 只有 gralloc 3，所以 SurfaceFlinger 一用缓冲就中止，画面永远是黑的。
// gralloc 3 的代码还完整地留在 libui 里，只是被这个判断跳过，所以把跳转改成 nop：4、5 仍然先试，都没有才用 3。
//   GraphicBufferMapper 的构造函数：bl android_get_device_api_level / cmp w0, #35 / b.gt <断言> / mov w0, #16（给
//     Gralloc3Mapper 分配内存）。必须改。首个正式版把它内联进了 GraphicBuffer，那里还有一份一样的，漏一处就照旧中止
//   preloadHal：bl android_get_device_api_level / cmp w0, #35 / b.gt / bl。只影响预加载，一起改
// 按这几条指令的样子找，不认具体版本：调的都得是同一个函数，有一处不认识就一处也不改，在日志里说一声。
// 核对过 17 的首个正式版、QPR1、QPR2。老系统里没有这个判断，什么也不做。
// vendor 自己有 gralloc 4、5 的也不动。标签的道理和 hwc3 一样：策略加载后再恢复。
// 媒体用的 com.android.media.swcodec 里另有一份同样的 libui，它在 APEX 里，这里够不着，见下面的 swcodec_ui_rc()。
#include "libui.h"
#define LIBUI "/system/lib64/libui.so"
static int old_gralloc_only(void) {
    DIR *d = opendir(NEWROOT "/vendor/lib64/hw");
    if (!d) return 0;
    int v3 = 0, newer = 0;
    for (struct dirent *e; (e = readdir(d));) {
        if (!strncmp(e->d_name, "android.hardware.graphics.mapper@3.", 35)) v3 = 1;
        if (!strncmp(e->d_name, "android.hardware.graphics.mapper@4.", 35) || !strncmp(e->d_name, "mapper.", 7)) newer = 1;
    }
    closedir(d);
    return v3 && !newer;
}

static int libui_patch(void) {
    static const char LIB[] = NEWROOT LIBUI, DIR_[] = NEWROOT "/debug_ramdisk/libui", COPY[] = NEWROOT "/debug_ramdisk/libui/libui.so";
    struct stat st;
    if (!old_gralloc_only() || stat(LIB, &st) < 0 || !S_ISREG(st.st_mode) || st.st_size < 16 || st.st_size > 8 << 20) return 0;
    unsigned char *b = malloc(st.st_size + 2);
    if (!b) return 0;
    ssize_t n = slurp(LIB, (char *)b, st.st_size + 2);
    int r = n == st.st_size ? libui_fix(b, n) : 0;
    // 有这个开关的名字却没找到判断：编译出来的样子变了，画面多半起不来，说一声
    if (r == 0 && n == st.st_size && memmem(b, n, LIBUI_FLAG, sizeof LIBUI_FLAG - 1)) r = -1;
    if (r < 0) say("libui patch skipped (unknown code)");
    if (r <= 0) { free(b); return 0; }

    int ok = 0;
    mkdir(DIR_, 0755);
    if (mount("tmpfs", DIR_, "tmpfs", MS_NODEV, "mode=0755,size=9m") == 0) {
        ok = write_file(COPY, b, n) == 0 && chown(COPY, st.st_uid, st.st_gid) == 0 && chmod(COPY, st.st_mode & 07777) == 0 &&
             mount(COPY, LIB, NULL, MS_BIND, NULL) == 0;
        int e = errno;
        umount2(DIR_, MNT_DETACH);
        errno = e;
    }
    free(b);
    if (!ok) say("libui patch skipped (errno %d)", errno);
    rmdir(DIR_);
    if (!ok) return 0;
    static const char RC[] = "on early-init\n    restorecon " LIBUI "\n";
    append_file("/system/etc/init/hw/init.rc", "init-libui.rc", RC, sizeof RC - 1);
    say("libui patch ok (%d)", r);
    return 1;
}

// 软件解码视频的服务 media.swcodec 只用自己模块里的库，com.android.media.swcodec 里另有一份 libui，判断和上面的一样：
// 一申请画面缓冲就中止，视频放不了（读代码得出，待真机日志确认；17 的首个正式版、QPR1、QPR2 都有；14、15、16 的都没有）。
// 模块由 apexd 在 post-fs-data 里才挂上，还可能是压缩的、被更新过的，这时才知道用的是哪一份，所以由 init 起一个小程序去改（swcodecui.c）。
// 接在 init.rc 末尾：同一个触发条件的动作按读到的先后跑，init.rc 自己的 post-fs-data 要等 apexd.status=activated 才走完，
// exec 又要等程序结束，所以一定在模块挂好之后、zygote 和 media.swcodec（class main）起来之前。应用也会把这份库加载进自己的进程，
// 它们的挂载是从这里抄的，一样看到改好的。关机时先摘掉：盖在模块上的东西不摘，apexd 卸不掉模块，/data 也就卸不干净。
// 判断要系统版本大于 35 才成立，所以 15 和更老的不加；16 自己的模块没有，但装了 17 时代的模块更新就会有，照样去看一眼。
// 附加内核参数 vm.swcodec.ui=0 不做。结果由那个程序写：swcodec libui patch ok (改了几处) / skipped (原因)
static int swcodec_ui_rc(void) {
    static char buf[256 * 1024];
    char v[8] = "", add[400];
    int sdk = slurp(NEWROOT "/system/build.prop", buf, sizeof buf) > 0 ? prop_int(buf, "ro.build.version.sdk") : 0;
    if (sdk < 36 || !old_gralloc_only()) return 0;
    cmdline_get("vm.swcodec.ui", v, sizeof v);
    if (!strcmp(v, "0")) { say("swcodec libui patch skipped (off)"); return 0; }
    // 和 bpfmaps、romsoc 同一个目录，叠着绑没关系。域的道理见 rom.h 的 rom_soc()：严格时用控制台的 vm_ctl
    if (access(BPF_DIR "/swcodecui", X_OK) < 0 || mount(BPF_DIR, NEWROOT "/postinstall", NULL, MS_BIND, NULL) < 0) {
        say("swcodec libui patch skipped (no program, errno %d)", errno);
        return 0;
    }
    const char *d = "bpfloader";
    if (sel_on()) d = "vm_ctl";
    int n = snprintf(add, sizeof add, "\non post-fs-data\n    exec u:r:%s:s0 root root -- /postinstall/swcodecui %d\n"
                     "\non shutdown\n    exec u:r:%s:s0 root root -- /postinstall/swcodecui undo\n", d, sdk, d);
    append_file("/system/etc/init/hw/init.rc", "init-swcodec.rc", add, n);
    return 1;
}

// 老系统开机时要、但第二阶段自己来不及建或者根本不建的设备。
//   binder：11 起 init.rc 自己挂 binderfs；10 指望内核直接给出 /dev/binder 这三个设备，我们的内核开了 binderfs 就不给了。
//     10 的 init 打不开 /dev/binder 会直接退出，整个虚拟机重启。照 11 的 init.rc 做：挂上，放开权限，留老名字的链接。
//   loop：11 的 apexd 开机时和 ueventd 抢跑，/dev/block/loopN 还没出现就只等 3 次 50 毫秒（12 起会等到 ueventd 做完），
//     等不到就让虚拟机重启。先建好，ueventd 之后见到已有的只改标签。开机用 6 个，内核一开始就有 8 个。
#ifndef BINDER_FS
#define BINDER_FS "binder"
#endif
static void old_dev(void) {
    static const char *const B[] = { "binder", "hwbinder", "vndbinder" };
    char p[64], l[64];
    for (int i = 0; i < 8; i++) {
        snprintf(p, sizeof p, NEWROOT "/dev/block/loop%d", i);
        node(p, S_IFBLK | 0600, 7, i);
    }
    if (old_api != 29) return;
    mkdir(NEWROOT "/dev/binderfs", 0755);
    must_mount(BINDER_FS, NEWROOT "/dev/binderfs", BINDER_FS, 0, NULL);
    for (int i = 0; i < 3; i++) {
        snprintf(p, sizeof p, NEWROOT "/dev/binderfs/%s", B[i]);
        if (chmod(p, 0666) < 0) say("chmod %s：%s", p, strerror(errno));
        snprintf(p, sizeof p, "/dev/binderfs/%s", B[i]);
        snprintf(l, sizeof l, NEWROOT "/dev/%s", B[i]);
        if (symlink(p, l) < 0) die("symlink %s", l);
    }
    say("已挂 binderfs，/dev/binder 等三个是链接");
}

// 10 的第二阶段 init 直接拿 INIT_STARTED_AT（第一阶段开始的时刻，毫秒）去设属性，没有就是空指针，当场崩溃、反复重启。
// 11 起改了名字，没有也不要紧
static void old_env(void) {
    if (old_api != 29) return;
    struct timespec t = { 0 };
    char ms[32];
    clock_gettime(CLOCK_BOOTTIME, &t);
    snprintf(ms, sizeof ms, "%lld", t.tv_sec * 1000LL + t.tv_nsec / 1000000);
    setenv("INIT_STARTED_AT", ms, 1);
}

#include "id.h"    // 手机信息 /id/props
#include "zram.h"  // 压缩内存 vm.zram=<MB>
#include "sftiming.h"  // 给合成服务多留一个周期 vm.sf.depth=<纳秒>
#include "tee.h"       // 安全密钥服务和门卫 /tee/on、vm.rkp=0
#include "parts.h"   // 底层分区 metadata、misc、frp

static const char FSTAB[] =
    "# 虚拟机用的 fstab（vinit 生成），system/vendor/product/system_ext/system_dlkm/metadata 已在第一阶段挂好\n"
    "/dev/block/by-name/userdata /data ext4 noatime,nosuid,nodev,errors=panic wait,quota,latemount,formattable\n";
// 安卓 10、11 的 vendor 在 on fs 里不分早晚全挂一遍，11 后面还有一次 mount_all --late：带 latemount 会挂两遍
static const char OLD_FSTAB[] =
    "# 虚拟机用的 fstab（vinit 生成）\n"
    "/dev/block/by-name/userdata /data ext4 noatime,nosuid,nodev,errors=panic wait,quota,formattable\n";

// rc 里 section 那一段（到下一个 on / service / import 为止）有没有 line 这一行，前面的空白不算；同名的段不止一个，都看
static int rc_has(const char *rc, const char *section, const char *line) {
    int in = 0;
    size_t sl = strlen(section), ll = strlen(line);
    for (const char *p = rc; *p;) {
        size_t n = strcspn(p, "\n");
        if (*p != ' ' && *p != '\t' && *p != '#' && n) in = n == sl && !strncmp(p, section, sl);
        const char *q = p + strspn(p, " \t");
        if (in && (size_t)(p + n - q) >= ll && !strncmp(q, line, ll) && (q[ll] == '\n' || !q[ll] || q[ll] == ' ' || q[ll] == '\t')) return 1;
        p += n + (p[n] == '\n');
    }
    return 0;
}

// 原版系统：后台的应用只用前一半的核（vm.bg=1，App 在同址模式里带；厂商系统走 rom_bg()，那边不看它）。做法和 rom_bg() 一样。
// 安卓 10–17 的 init.rc 都在 on init 里建好这两组、抄成全部的核，以后没有别的地方再写；所以写在 on boot。
// 先看这个系统的 init.rc 真是这样才加：名字或者时机对不上的不做，只说一声
static void bg_half(void) {
    static char rc[256 * 1024];
    static const char *const NEED[] = { "mkdir /dev/cpuset/background", "copy /dev/cpuset/cpus /dev/cpuset/background/cpus",
        "mkdir /dev/cpuset/restricted", "copy /dev/cpuset/cpus /dev/cpuset/restricted/cpus" };
    char v[8] = "", src[128], add[200];
    int n = ROM_NCPU;
    if (rom_on) return;
    if (!cmdline_get("vm.bg", v, sizeof v)) return;
    if (n < 4 || strcmp(v, "1")) { say("bg cpus=all（%d 个核）", n); return; }
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    if (slurp(src, rc, sizeof rc) < 0) { say("bg skipped（读不了 init.rc）"); return; }
    for (size_t i = 0; i < sizeof NEED / sizeof *NEED; i++)
        if (!rc_has(rc, "on init", NEED[i])) { say("bg skipped（init.rc 里没有 %s）", NEED[i]); return; }
    int w = snprintf(add, sizeof add, "\non boot\n    write /dev/cpuset/background/cpus 0-%d\n    write /dev/cpuset/restricted/cpus 0-%d\n", n / 2 - 1, n / 2 - 1);
    append_file(init_rc(), "init-bg.rc", add, w);
    say("bg cpus=0-%d", n / 2 - 1);
}

// 一个 init 目录里有没有哪个 rc 的行里有 key。注释不算；有就把文件名放进 who
static int rc_dir_has(const char *dir, const char *key, char *who, size_t sz) {
    static char rc[256 * 1024];
    char p[400];
    DIR *d = opendir(dir);
    if (!d) return 0;
    int hit = 0;
    for (struct dirent *e; !hit && (e = readdir(d));) {
        struct stat st;
        if (snprintf(p, sizeof p, "%s/%s", dir, e->d_name) >= (int)sizeof p || stat(p, &st) < 0 || !S_ISREG(st.st_mode)) continue;
        if (slurp(p, rc, sizeof rc) <= 0) continue;
        for (const char *q = rc; !hit && (q = strstr(q, key)); q++) {
            const char *l = q;
            while (l > rc && l[-1] != '\n') l--;
            hit = l[strspn(l, " \t")] != '#';
        }
    }
    if (hit) snprintf(who, sz, "%s", p + strlen(NEWROOT));
    closedir(d);
    return hit;
}

// 每个分区的 etc/init 和 etc/init/hw 都看，厂商自己的分区（my_product 之类）也在里面
static int rc_any_has(const char *key, char *who, size_t sz) {
    DIR *d = opendir(NEWROOT);
    int hit = 0;
    for (struct dirent *e; d && !hit && (e = readdir(d));) {
        char p[300];
        if (e->d_name[0] == '.') continue;
        snprintf(p, sizeof p, NEWROOT "/%s/etc/init", e->d_name);
        hit = rc_dir_has(p, key, who, sz);
        snprintf(p, sizeof p, NEWROOT "/%s/etc/init/hw", e->d_name);
        hit = hit || rc_dir_has(p, key, who, sz);
    }
    if (d) closedir(d);
    return hit;
}

// 排队等核时，正在用的应用（top-app 组）先排上：vm.topshare=<份额>，2048–8192，App 的「应用优先用核」带 4096（默认开），和内核的 um_wake_heavy、um_sched_clock 一起。两样：
// 一、份额。init.rc 建了这些组，都没写份额，全是 1024。只动这一组：Flyme 自己会改 background 的。写在 on boot：组在 on init 里才建。
//     有哪个 rc 自己写这个文件才不加。只改属主、权限的照加：那是让开机后的服务能写，它要写就盖掉我们的，不写就还是 1024。
//     v184 以前见到就不加，一加的 uaf_common.rc 正是这样（还挂在一条没成立的属性后面），正在用的应用和后台一直分得一样多。
// 二、给它留核。foreground 组只用前四分之三的核（8 个里 6 个），剩下的别的应用和系统服务的大部分不占；看得见的其他窗口、相机、system-background 和内核仍能用。
//     光收 background（bg_half、rom_bg）不够：系统服务、谷歌服务、刚启动还没报到的应用都在 foreground，刚到桌面时还是 8 个核全满。真手机由 vendor 的脚本收，我们没有那个 vendor。
//     不碰 system-background，合成服务的主线程在里面。写在开机完成以后：开机那段还没有正在用的应用，不拖它。
// 原版、厂商系统都走。安卓 10、11 没有第一样的组，只做第二样。没在手机上跑过，见 README 的 v177、v178
static void top_share(void) {
    static char rc[256 * 1024];
    char v[16] = "", src[128], who[200], add[200], *end;
    if (!cmdline_get("vm.topshare", v, sizeof v)) return;
    long n = strtol(v, &end, 10);
    if (*end || v[0] < '0' || v[0] > '9' || n < 2048 || n > 8192) { say("top shares skipped（vm.topshare 只收 2048–8192）"); return; }
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    if (slurp(src, rc, sizeof rc) < 0) { say("top shares skipped（读不了 init.rc）"); return; }
    int w = 0, nc = ROM_NCPU, fg = nc - nc / 4;
    if (!rc_has(rc, "on init", "mkdir /dev/cpuctl/top-app")) say("top shares skipped（init.rc 里没有这一组）");
    else if (rc_any_has("write /dev/cpuctl/top-app/cpu.shares", who, sizeof who)) say("top shares skipped（%s 自己管）", who);
    else {
        w += snprintf(add + w, sizeof add - w, "\non boot\n    write /dev/cpuctl/top-app/cpu.shares %ld\n", n);
        say("top shares=%ld", n);
    }
    if (nc < 4) say("fg cpus=all（%d 个核）", nc);
    else if (!rc_has(rc, "on init", "mkdir /dev/cpuset/top-app") || !rc_has(rc, "on init", "copy /dev/cpuset/cpus /dev/cpuset/foreground/cpus")) say("fg cpus skipped（init.rc 里没有这一组）");
    else if (rc_any_has("write /dev/cpuset/foreground/cpus", who, sizeof who)) say("fg cpus skipped（%s 自己管）", who);
    else {
        w += snprintf(add + w, sizeof add - w, "\non property:sys.boot_completed=1\n    write /dev/cpuset/foreground/cpus 0-%d\n", fg - 1);
        say("fg cpus=0-%d", fg - 1);
    }
    if (w) append_file(init_rc(), "init-top.rc", add, w);
}

// 画面线程不排队：um_fifo_ui=1，App 的「应用优先用核」带，内核也认同一个参数（补丁 0210）。
// 安卓自带这个开关，只是没打开：sys.use_fifo_ui=1 时，system_server 把正在用的应用的主线程和 RenderThread 设成实时线程
// （SCHED_FIFO 1，低于合成服务的 2），离开前台再改回来。安卓 10–17 都有，只在 system_server 起来时读一次，所以写在 on init。
// 认不出这个开关的系统什么也不会发生；设成了没有，看「cohost: profile sched」行末的 ui，是这些线程一共跑了多少次。
// 不到 4 个核不做：两条画面线程都在忙时别的就没有核了，只剩内核给普通线程留的一成。
// 同一个参数还管一样：ksud 报完开机完成、要起模块的 boot-completed 脚本时，kernelsu.ko 把它和还在跑的模块脚本挪进后台组（kernel/ksu/uml*.patch 的 boot_event.c），不占上面 top_share 留的核
static void fifo_ui(void) {
    static const char RC[] = "\non init\n    setprop sys.use_fifo_ui 1\n";
    char v[8] = "";
    int nc = ROM_NCPU;
    if (!cmdline_get("um_fifo_ui", v, sizeof v) || strcmp(v, "1")) return;
    if (nc < 4) { say("fifo ui=0（%d 个核）", nc); return; }
    append_file(init_rc(), "init-fifo.rc", RC, sizeof RC - 1);
    say("fifo ui=1");
}

// 分区和 /debug_ramdisk 都挂好以后，把要改的文件换成 tmpfs 里的副本（镜像不改）。离线测试 old-test.sh 直接调它
static void setup_root(int gpu) {
    static char props[256 * 1024];
    if (slurp(NEWROOT "/vendor/build.prop", props, sizeof props) > 0) old_api = old_api_of(prop_sdk(props));
    if (old_api) say("vendor 是 API %d：按安卓 10–13 的官方模拟器镜像处理", old_api);
    id_load();
    // 10、11 没有 /second_stage_resources（12 才有）；10 的 /apex 要第一阶段挂好，11 起第二阶段自己挂
    if (!old_api || exists("/second_stage_resources"))
        must_mount("tmpfs", NEWROOT "/second_stage_resources", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=0");
    if (old_api == 29)
        must_mount("tmpfs", NEWROOT "/apex", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=0");

    if (old_api) old_dev();
    old_ion();   // 要在 prop_overrides 之前：old_codec 看有没有这个设备
    int late_policy = !old_api || exists("/vendor/etc/seccomp_policy");
    if (!late_policy) allow_media_policy();   // 会盖住整个 /vendor/etc，要在绑别的文件之前做

    // 3. 替换 fstab：写到 /debug_ramdisk（tmpfs）再绑定到 vendor 的 fstab 上
    char hw[64] = "ranchu";
    cmdline_get("androidboot.hardware", hw, sizeof hw);
    char ours[128], theirs[160];
    snprintf(ours, sizeof ours, NEWROOT "/debug_ramdisk/fstab.%s", hw);
    snprintf(theirs, sizeof theirs, NEWROOT "/vendor/etc/fstab.%s", hw);
    int fd = open(ours, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    const char *tab = old_api && old_api <= 30 ? OLD_FSTAB : FSTAB;
    if (fd < 0 || write(fd, tab, strlen(tab)) != (ssize_t)strlen(tab)) die("写 fstab");
    if (write(fd, parts_fstab(), strlen(parts_fstab())) < 0) say("写 fstab 的 misc：%s", strerror(errno));
    close(fd);
    if (mount(ours, theirs, NULL, MS_BIND, NULL) < 0) die("替换 fstab（%s）", theirs);
    say("已替换 /vendor/etc/fstab.%s", hw);
    parts_rules();
    prop_overrides();
    rom_users();
    id_reset();
    with_modem = id_modem();
    if (gpu) gpu_install(gpu);
    hwc_patch(gpu != GPU_NONE);
    old_sdcard();
    sensors_shim();
    vibrator();
    if (old_api) old_services();
    else disable_service("/vendor/etc/init/hw/init.ranchu.rc", "goldfish-logcat");
    // 下面几个模拟器服务要连主机上的摄像头、基带（modem）、指纹模拟，我们的主机端没有这些服务，
    // 它们连不上后不睡眠地重试，在手机上实测（v31，6 核，按线程的 top）：
    //   摄像头 HAL camera.provider.ranchu 86%、指纹 HAL 的 binder 线程 96%、libgoldfish-rild 52%，
    // 加起来白白占掉两个多核（4 核时更是占了一大半，桌面每帧要多等 20 多 ms 才轮到主线程）。
    // 摄像头（用户没打开相机时）和基带直接禁用（cameraserver、电话服务找不到 HAL 只是没有摄像头和信号）；
    // 指纹 HAL 是按需启动的（servicemanager 收到请求就拉起，disabled 拦不住），
    // 所以把指纹功能声明成不可用，system_server 就不启动指纹服务，也就没人去要这个 HAL。
    // 这只对原版安卓成立（读完所有文件后才删，和顺序无关）。OPLUS 的 SystemConfig 分高低档：/vendor 最低，my_stock 更高，
    // my_company 几乎最高，低档的删不掉高档声明的。一加的指纹由 my_stock 声明，这里就删不掉（v166 日志：
    // can't remove unavailable feature android.hardware.fingerprint），指纹服务照样起来，指纹 HAL 也照样被拉起来。
    // 它现在已经不空转了（见 rom.h 的 rom_keeps_fp），原版和 GSI 仍然删，是为了少起一个服务
    if (!old_api) {
        camera_hals(camera_lens());
        if (!with_modem) disable_service("/vendor/etc/init/rild_goldfish.rc", "vendor.ril-daemon");
    }
    static const char NO_FP[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.fingerprint\" />\n</permissions>\n";
    if (!rom_keeps_fp())
    cover_file("/vendor/etc/permissions/android.hardware.fingerprint.xml", "no-fingerprint.xml", NO_FP);
    // 基带 HAL 停掉以后，vendor 的 VINTF 清单里还声明着 IRadioModem/slot1 等 9 个基带接口。
    // 电话服务等声明过的服务会一直等（libbinder 每秒重问一次，servicemanager 每次都去拉起，init 每次都找不到），
    // v32 实测日志每秒刷 3 行、两个进程各被唤醒一次。删掉这些声明，电话服务一问就知道没有基带，不再等
    // 同一份副本里再补 <kernel target-level>，并给框架矩阵补一条内核条目，让 libvintf 的内核比对过得去，
    // 系统就不会开机弹「设备出现内部问题」（原因和做法见 vintf_cover_matrix 上面的注释；vm.vintf_kernel=0 关掉）
    int vintf_k = vintf_kernel_on();
    int tlevel = old_api ? old_manifest()
        : strip_hals("/vendor/etc/vintf/manifest.xml", "vendor-manifest.xml", RADIO_HAL, vintf_k);
    if (vintf_k) vintf_cover_matrix(tlevel);
    // 安卓 14 的 init.rc 在 post-fs-data 阶段写死 setprop sys.use_memfd false，会盖掉 build.prop 里的 true。
    // 不用 memfd 就得有 /dev/ashmem，主线内核没有，system_server 起传感器服务时 FMQ 建不出来直接崩
    replace_in_rc(init_rc(), "init.rc", "setprop sys.use_memfd false",
                  "setprop sys.use_memfd true");
    if (late_policy) allow_media_policy();
    if (!old_api) bpf_maps_rc();
    // GSI 应急（默认关）：vm.bpf_skip=1 时不跑 bpfloader，见 bpf_skip_on 上面的说明
    bpf_skip_rc();
    // 控制台 shell（App 里的输入框、自动诊断都靠它）：init.rc 只在 ro.debuggable=1 时启动。
    // 谷歌官方 GSI 等 user 版系统是 0，这里改成总是启动。不动 ro.debuggable 本身：
    // 很多 App 拿它判断是不是调试环境
    replace_in_rc(init_rc(), "init-console.rc",
                  "on init && property:ro.debuggable=1\n    start console", "on init\n    start console");
    // user 版系统没有调试用的 /system/xbin/su，App 往控制台敲的「su 0 …」（装 APK、KSU、测速）就用不了。
    // 这时控制台改用 root 身份，并在 mksh 启动时读的 /system/etc/mkshrc 末尾加一个同名函数：
    // su 0 命令… 直接执行后面的命令。只在带 VM_CONSOLE=1 的这个控制台（虚拟机的串口，只有 App 能用）里定义，
    // adb shell 等别的 shell 看不到。
    // 不能像以前那样放在 /debug_ramdisk 再用 $ENV 指过去：第二阶段 init 会把 /debug_ramdisk 卸掉
    // （UmountDebugRamdisk），控制台启动时那个文件已经没了；绑定到 mkshrc 上的副本不受影响
    if (access(NEWROOT "/system/xbin/su", F_OK) < 0) {
        static const char RC[] =
            "if [ \"$VM_CONSOLE\" = 1 ] && ! command -v su >/dev/null; then\n"
            "su() { [ \"$1\" = 0 ] && shift; [ \"$1\" = -c ] && { shift; set -- sh -c \"$1\"; }; [ $# = 0 ] && set -- sh; \"$@\"; }\n"
            "fi\n";
        if (access(NEWROOT "/system/etc/mkshrc", F_OK) < 0) {
            say("没有 /system/etc/mkshrc，控制台里的 su 0 … 用不了");
        } else {
            append_file("/system/etc/mkshrc", "mkshrc", RC, sizeof RC - 1);
            replace_in_rc(init_rc(), "init-console-root.rc",
                          "service console /system/bin/sh\n    class core\n    console\n    disabled\n    user shell\n",
                          "service console /system/bin/sh\n    class core\n    console\n    disabled\n    user root\n"
                          "    setenv VM_CONSOLE 1\n");
            say("系统没有 su：控制台用 root，su 0 … 直接执行");
        }
    }
    console_quiet();   // 要在上面两处改完之后：它们按原来的名字找
    // 虚拟机里没有蓝牙（官方模拟器靠宿主的 rootcanal），蓝牙 HAL 起不来，com.android.bluetooth
    // 断言失败后每 40 秒左右崩一次再重启。把蓝牙功能声明成不可用（handheld_core_hardware.xml 里也声明了 bluetooth，没有 _le，
    // unavailable-feature 在 SystemConfig 读完所有文件后才删，和顺序无关），system_server 就不启动蓝牙。
    // OPLUS 的分高低档，低档的删不掉高档的（见上面指纹那段）；蓝牙只有 /vendor 这一档声明，同档删得掉，v166 日志里是 Removed。
    // 厂商系统的标准布局不删：没有适配器，厂商的程序会反复崩。见 rom.h 的 rom_keeps_bt
    static const char NO_BT[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n</permissions>\n";
    int bt = 0;
    bt = rom_keeps_bt();
    if (!bt) cover_file("/vendor/etc/permissions/android.hardware.bluetooth.xml", "no-bluetooth.xml", NO_BT);
    else rom_bt();
    // vec0 带 wifi=1 时内核把网卡做成 wlan0，做不成还叫 eth1。这里只写一行，方便对日志；/sys 还没挂，问内核要编号
    say("网卡：%s", if_nametoindex("wlan0") ? "wlan0（Wi-Fi）" : if_nametoindex("eth1") ? "eth1（以太网）" : "没有");
    // 网络：内核的 vector 网卡（eth0）经 App 里的 vmnet 出去。安卓的 EthernetService 只在声明了
    // android.hardware.ethernet（或 usb.host）功能时才启动，模拟器镜像两个都没有，顺带在这里声明
    // USB 服务同理（原因见 usb_feature_on）：一起在同一个文件里声明 usb.accessory
    if (old_api) {
        old_features(usb_feature_on());
    } else {
        cover_bt_eth_usb(usb_feature_on(), bt);
        cover_camera(camera_lens());
        libui_patch();
        swcodec_ui_rc();
    }
    bg_half();
    top_share();
    fifo_ui();
}

#include "sel.h"   // SELinux 严格模式 vm.selinux=strict

// 新 /dev 里谁都要用的字符设备。内核给 1 号进程的 umask 是 022，不清掉的话 /dev/null、/dev/urandom、/dev/ptmx 会变成 0644：
// 安卓 14 的 ueventd 会补回 0666，10–13 的见到已有节点只改属主和标签，普通进程就写不了 /dev/null，shell 里带 >/dev/null 的
// 命令全部失败。AOSP 的第一阶段也是先清掉，第二阶段接着用。
static void char_nodes(void) {
    umask(0);
    node(NEWROOT "/dev/kmsg", S_IFCHR | 0600, 1, 11);
    node(NEWROOT "/dev/random", S_IFCHR | 0666, 1, 8);
    node(NEWROOT "/dev/urandom", S_IFCHR | 0666, 1, 9);
    node(NEWROOT "/dev/ptmx", S_IFCHR | 0666, 5, 2);
    node(NEWROOT "/dev/null", S_IFCHR | 0666, 1, 3);
    // goldfish-logcat 服务把 logcat 写到 /dev/hvc1（官方模拟器的第二个控制台）。我们没有这个口，
    // 服务每 5 秒退出重启一次、每次还连带跑一遍 flags_health_check。给它一个空设备（等于 /dev/null），
    // 配合命令行 androidboot.logcat=*:S（什么都不输出）让它安静地常驻。
    node(NEWROOT "/dev/hvc1", S_IFCHR | 0666, 1, 3);
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--gpu-probe")) return gpu_probe();
    if (argc == 2 && !strcmp(argv[1], "--labels")) return sel_main();   // 第二阶段 init 起的，见 sel.h
    // initramfs 里的 /dev 是空的：先挂 devtmpfs 拿到 ubd 设备和 kmsg
    mkdir("/dev", 0755);
    mount("devtmpfs", "/dev", "devtmpfs", 0, NULL);
    mkdir("/proc", 0555);
    must_mount("proc", "/proc", "proc", 0, NULL);
    say("第一阶段开始");
    selftest();
    gpu_selftest();
    kernel_check();
    int gpu = gpu_check();

    char disks[512] = "system,vendor,product,system_ext,system_dlkm,userdata";
    cmdline_get("vm.disks", disks, sizeof disks);
    say("分区：%s", disks);

    // 1. 挂分区：第一个是根
    rom_load();
    mkdir(NEWROOT, 0755);
    char list[512];
    snprintf(list, sizeof list, "%s", disks);
    int idx = 0;
    char *names[20];   // 内核的 MAX_DEV，补丁 0222
    int nnames = 0;
    for (char *name = strtok(list, ","); name && nnames < 20; name = strtok(NULL, ","), idx++) {
        names[nnames++] = name;
        char dev[32], dst[128];
        snprintf(dev, sizeof dev, "/dev/ubd%c", 'a' + idx);
        if (!strcmp(name, "userdata")) continue;  // /data 由第二阶段按 fstab 挂
        // init_boot：裸分区，不挂载，只给 /dev/block/by-name/init_boot 链接。里面是安卓 boot 镜像，
        // App 开机时从里面取 ramdisk 当 initrd（App 就是 bootloader）；KernelSU 的 ksud 直接往里刷修补后的镜像。
        if (!strcmp(name, "init_boot") || !strcmp(name, "boot") || !strcmp(name, "misc")) continue;
        if (parts_is(name)) continue;    // 后面 parts_mount() 挂
        if (rom_takes(name)) continue;   // 厂商的分区，后面 rom_run() 挂
        if (idx == 0) snprintf(dst, sizeof dst, "%s", NEWROOT);
        else snprintf(dst, sizeof dst, NEWROOT "/%s", name);
        say("识别 %s（%s）的文件系统", name, dev);
        const char *type = detect_fs(dev);
        unsigned long flags = MS_RDONLY;
        if (!strcmp(name, "metadata")) flags = MS_NOATIME | MS_NOSUID | MS_NODEV;
        if (mount(dev, dst, type, flags, NULL) < 0) die("挂载 %s（%s，%s）到 %s", name, dev, type, dst);
        say("已挂载 %s -> %s（%s）", name, dst + strlen(NEWROOT), type);
    }

    // 没有 metadata 盘（手机上省掉了）：给 /metadata 一个 tmpfs，init.rc 往里建目录不会失败
    int has_metadata = 0;
    has_metadata = parts_mount(names, nnames);
    for (int i = 0; i < nnames; i++) has_metadata |= !strcmp(names[i], "metadata");
    if (!has_metadata) {
        must_mount("tmpfs", NEWROOT "/metadata", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755");
        say("没有 metadata 盘，/metadata 用 tmpfs");
    }

    // 2. 新根里的 /dev、/proc、/sys……（照 AOSP first_stage_init.cpp）
    must_mount("tmpfs", NEWROOT "/dev", "tmpfs", MS_NOSUID, "mode=0755");
    mkdir(NEWROOT "/dev/pts", 0755);
    mkdir(NEWROOT "/dev/socket", 0755);
    mkdir(NEWROOT "/dev/dm-user", 0755);
    must_mount("devpts", NEWROOT "/dev/pts", "devpts", 0, NULL);
    char_nodes();
    // apexd 一启动就要 loop-control 和 device-mapper，它只等 20 秒。慢机器上 ueventd 冷启动要更久
    // （云端模拟机实测 47 秒），APEX 挂不上 zygote 就起不来。先建好，ueventd 之后会再改权限和标签。
    node(NEWROOT "/dev/loop-control", S_IFCHR | 0660, 10, 237);
    node(NEWROOT "/dev/device-mapper", S_IFCHR | 0600, 10, 236);
    if (chown(NEWROOT "/dev/loop-control", 0, 6 /* disk */) < 0) say("chown loop-control: %s", strerror(errno));
    // 块设备节点和「按名字」的链接（vold、fstab 用）
    mkdir(NEWROOT "/dev/block", 0755);
    mkdir(NEWROOT "/dev/block/by-name", 0755);
    for (int i = 0; i < nnames; i++) {
        char p[64], l[128];
        snprintf(p, sizeof p, NEWROOT "/dev/block/ubd%c", 'a' + i);
        node(p, S_IFBLK | 0600, UBD_MAJOR, i * 16);
        snprintf(p, sizeof p, "/dev/block/ubd%c", 'a' + i);
        snprintf(l, sizeof l, NEWROOT "/dev/block/by-name/%s", names[i]);
        if (symlink(p, l) < 0 && errno != EEXIST) die("symlink %s", l);
    }
    parts_nodes();
    must_mount("proc", NEWROOT "/proc", "proc", 0, "hidepid=2,gid=3009");
    // AOSP 的第一阶段也这么做。启动参数里有序列号、手机上的路径，应用读到就知道是虚拟机；init 自己是 root，照样能读
    if (chmod(NEWROOT "/proc/cmdline", 0440) < 0) say("chmod /proc/cmdline：%s", strerror(errno));
    must_mount("sysfs", NEWROOT "/sys", "sysfs", 0, NULL);
    if (mount("selinuxfs", NEWROOT "/sys/fs/selinux", "selinuxfs", 0, NULL) < 0) say("挂不上 selinuxfs（%s）", strerror(errno));
    must_mount("tmpfs", NEWROOT "/mnt", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=1000");
    mkdir(NEWROOT "/mnt/vendor", 0755);
    mkdir(NEWROOT "/mnt/product", 0755);
    must_mount("tmpfs", NEWROOT "/debug_ramdisk", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=0");
    zram_start();
    rom_run(names, nnames);
    tee_start(names, nnames);   // 要在 setup_root 之前：属性里要写引导状态
    setup_root(gpu);
    sel_setup(names, nnames);   // 要在所有改动之后：按挂载表记标签

    // 4. 切换根目录（initramfs 不能 pivot_root，用 MS_MOVE + chroot，和 switch_root 一样）
    umount2("/proc", MNT_DETACH);
    umount2("/dev", MNT_DETACH);
    if (chdir(NEWROOT) < 0) die("chdir");
    if (mount(".", "/", NULL, MS_MOVE, NULL) < 0) die("MS_MOVE 新根");
    if (chroot(".") < 0) die("chroot");
    if (chdir("/") < 0) die("chdir /");

    say("交给 /system/bin/init selinux_setup");
    clearenv();
    setenv("PATH", "/system/bin:/system/xbin", 1);
    old_env();
    char *iargv[] = {"/system/bin/init", "selinux_setup", NULL};
    execv(iargv[0], iargv);
    die("exec /system/bin/init");
}
