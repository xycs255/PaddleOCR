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
// GSI 应急（默认关）：命令行 vm.bpf_skip=1 时，把 init 里的 `exec_start bpfloader` 换成 `setprop bpf.progs_loaded 1`（不是修复，见 bpf_skip_on）。
// 调试用（C3 同址模式测试，App 不传）：vm.cohost_selftest=<程序>[,参数…] 在第 1 步之前先跑一个测试程序，
// 见 selftest()。
// GPU 直通 G2（内核转发最小闭环）：命令行有 vm.gpu.selftest=1|only 时，/dev、/proc 挂好后起 /kgslpt-selftest（gpu/kgslpt-selftest.c），
// 见 gpu_selftest()。App 的开发者选项里的「GPU 转发自检（G2）」传 only（跑完关机），一次性。
//
// 编译：静态链接（它运行在虚拟机里，用什么 C 库都行）。
// 出错时打印原因并停住，不让内核 panic 刷掉日志。

#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef NEWROOT   // 离线测试（vintf-test.sh）用 -DNEWROOT 换成临时目录
#define NEWROOT "/newroot"
#endif
#ifndef CMDLINE_PATH   // 离线测试也可以换成临时文件
#define CMDLINE_PATH "/proc/cmdline"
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

// vm.gpu.selftest=1|only：GPU（kgsl）直通 G2 的客户机自检（android/gpu/kgslpt-selftest.c，打成 /kgslpt-selftest 放进 vinit.cpio）。
// /dev（devtmpfs）和 /proc 此时已挂好，/dev/kgsl-3d0 和 /proc/kgslpt 由内核驱动提供（没编进去时程序自己报 SKIP / FAIL，不影响这里）。
// 行为和 selftest() 一样：fork + exec（标准输入输出是 pid 1 的 /dev/console，程序打的 "G2 …" 行直接进控制台、进 App 的日志），
// 等它退出，打印「vinit: gpu-selftest exit N」；值是 only 就测完关机（UML 退出），其它值（比如 1）继续正常开机。
// 不认识的值当 1。App 传 only 是为了几秒出结果、不用等 Android 开机。
static void gpu_selftest(void) {
    char val[32];
    if (!cmdline_get("vm.gpu.selftest", val, sizeof val)) return;
    int only = !strcmp(val, "only");
    char *argv[] = {"/kgslpt-selftest", NULL};
    char *envp[] = {"HOME=/", "COHOST=vinit", NULL};
    say("gpu-selftest 开始（%s）", only ? "only" : "继续开机");
    pid_t pid = fork();
    if (pid == 0) {
        execve(argv[0], argv, envp);
        say("gpu-selftest exec 失败（%s）", strerror(errno));
        _exit(127);
    }
    if (pid < 0) {
        say("gpu-selftest fork 失败（%s）", strerror(errno));
    } else {
        int st;
        pid_t r;
        while ((r = waitpid(pid, &st, 0)) < 0 && errno == EINTR)
            ;
        if (r != pid) say("gpu-selftest waitpid 失败（%s）", strerror(errno));
        else if (WIFEXITED(st)) say("gpu-selftest exit %d", WEXITSTATUS(st));
        else say("gpu-selftest signal %d", WTERMSIG(st));
    }
    if (only) {
        say("gpu-selftest 完，关机");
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

// 内核命令行里的 vm.prop.<名字>=<值>：追加到 vendor 的 build.prop（拷到 tmpfs 再绑定，镜像不改）。
// 用来按运行环境调参数，例如云端软件模拟太慢时放宽 apexd 等 dm 设备的超时。
static void prop_overrides(void) {
    char cmd[4096];
    int fd = open("/proc/cmdline", O_RDONLY);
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
    for (char *p = strtok(cmd, " \n"); p; p = strtok(NULL, " \n")) {
        if (strncmp(p, "vm.prop.", 8) || !strchr(p, '=')) continue;
        int w = snprintf(extra + used, sizeof extra - used, "%s\n", p + 8);
        if (w < 0 || (size_t)w >= sizeof extra - used) die("vm.prop 太多");
        used += w;
        say("属性 %s", p + 8);
    }

    // 写进 system 和 vendor 两份 build.prop：vendor 里的属性 init 按 vendor_init 的权限检查，
    // 万一哪个属性不让 vendor 设，system 那份（按 init 的权限）也能生效
    append_props("/system/build.prop", "system_build.prop", extra, used);
    append_props("/vendor/build.prop", "vendor_build.prop", extra, used);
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
    if (level < VINTF_MIN_LEVEL) { say("VINTF：target-level %d 低于 %d，不补矩阵", level, VINTF_MIN_LEVEL); return; }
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

static int write_policy(const char *path, const char *data, size_t n) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    int bad = write(fd, data, n) != (ssize_t)n;
    fchmod(fd, 0644);  // 媒体服务不是 root，要读得到
    close(fd);
    return bad ? -1 : 0;
}

// ---- 媒体解析服务的沙箱 ----
// media.extractor 用 minijail 限制自己能用的系统调用，策略是照着 /dev/ashmem 写的。我们没有 ashmem，共享内存改走 memfd
// （sys.use_memfd=true），它第一次建共享内存（MemoryHeapBase → ashmem_create_region）就因为 memfd_create 被 SIGSYS 杀掉：
// v130 主力机一次开机崩了 4 次，媒体文件的时长、缩略图都读不出来。
// 它除了自带的策略还会读 /vendor/etc/seccomp_policy/mediaextractor.policy（厂商追加用），镜像里没有这个文件。
// 目录在只读镜像里不能新建文件，所以把整个目录拷到 tmpfs、加上这一份，再绑定回去。
// 别的媒体沙箱（mediaswcodec、vendor 的 c2）自带的策略已经放行 memfd_create 和 ftruncate。
// 补不上只是媒体解析照旧崩，不停机。
static void allow_extractor_memfd(void) {
    static const char DIR_[] = "/vendor/etc/seccomp_policy", NAME[] = "mediaextractor.policy";
    static const char MORE[] = "# vinit: shared memory is memfd here, there is no /dev/ashmem\n"
        "memfd_create: 1\nftruncate: 1\nfcntl: 1\n";
    const char *from = NEWROOT "/vendor/etc/seccomp_policy", *to = NEWROOT "/debug_ramdisk/seccomp_policy";
    static char buf[64 * 1024];
    char a[512], b[512];
    DIR *d = opendir(from);
    if (!d) { say("没有 %s，media.extractor 的沙箱没法放行 memfd", DIR_); return; }
    if (mkdir(to, 0755) < 0 && errno != EEXIST) { say("建 %s 失败（errno %d）", to, errno); closedir(d); return; }
    chmod(to, 0755);
    int bad = 0, seen = 0;
    for (struct dirent *e; !bad && (e = readdir(d));) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        snprintf(a, sizeof a, "%s/%s", from, e->d_name);
        snprintf(b, sizeof b, "%s/%s", to, e->d_name);
        ssize_t n = slurp(a, buf, sizeof buf - sizeof MORE - 2);
        if (n < 0) { bad = 1; break; }
        if (!strcmp(e->d_name, NAME)) {  // 别家的 vendor 自己带了一份：接在后面
            seen = 1;
            if (n && buf[n - 1] != '\n') buf[n++] = '\n';
            memcpy(buf + n, MORE, sizeof MORE - 1);
            n += sizeof MORE - 1;
        }
        bad = write_policy(b, buf, n) < 0;
    }
    closedir(d);
    if (!bad && !seen) {
        snprintf(b, sizeof b, "%s/%s", to, NAME);
        bad = write_policy(b, MORE, sizeof MORE - 1) < 0;
    }
    if (bad) { say("拷 %s 失败（errno %d），media.extractor 的沙箱没改", DIR_, errno); return; }
    if (mount(to, from, NULL, MS_BIND, NULL) < 0) { say("绑定 %s 失败（errno %d）", DIR_, errno); return; }
    say("media.extractor 的沙箱放行 memfd_create、ftruncate、fcntl（%s）", seen ? "接在 vendor 自带的后面" : "新加一份");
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

// 盖住 /vendor/etc/permissions/android.hardware.bluetooth_le.xml：蓝牙、蓝牙 LE 声明成不可用，
// 声明 ethernet，|usb| 非 0 时再声明 usb.accessory。只能盖镜像里已有的文件（见 cover_file_try），
// 找不到这个文件（比如换了别家的 GSI）就都不声明，只记日志。
// 写副本或绑定失败就停机，和以前直接用 cover_file 一样；不为 USB 另做退路（写不出带 USB 的副本，
// 同一个目录下写不带 USB 的副本多半也会失败，退路几乎走不到）。
// 重复调用没有副作用：绑定到同一路径，后一次盖住前一次，内容一样
static void cover_bt_eth_usb(int usb) {
    static const char HEAD[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n"
        "    <feature name=\"android.hardware.ethernet\" />\n";
    static const char USB_FEAT[] = "    <feature name=\"android.hardware.usb.accessory\" />\n";
    static const char TAIL[] = "</permissions>\n";
    static const char P[] = "/vendor/etc/permissions/android.hardware.bluetooth_le.xml";
    char buf[sizeof HEAD + sizeof USB_FEAT + sizeof TAIL];
    snprintf(buf, sizeof buf, "%s%s%s", HEAD, usb ? USB_FEAT : "", TAIL);
    int r = cover_file_try(P, "no-bluetooth-le.xml", buf);
    if (r < 0) die("盖住 %s", P);
    if (!usb) return;
    if (r > 0) say("USB：声明 android.hardware.usb.accessory（system_server 因此启动 usb 服务，设置的 UsbManager 才不是 null；不声明 usb.host）");
    else say("USB：没有 %s，没法声明 usb.accessory（设置可能因没有 usb 服务而崩）", P);
}

// 相机：HAL 在 main 里停用了（空转占 86% CPU），可是 vendor 的好几个 XML 还声明着有相机，扫码页、自带相机照常去开，然后报错或闪退。
// 这里盖住其中一个 XML，把镜像里声明过的相机功能逐个声明成不可用（和蓝牙一样，SystemConfig 读完所有文件才删，和顺序无关），
// App 就走「这台设备没有相机」的分支。GSI 用的也是这个 vendor。只是少报几个错，盖不上也照常开机，所以失败只记日志。
// 名字列表要和镜像对得上：vintf-test.sh 会拿镜像里的真实 XML 逐个核对
static void cover_camera(void) {
    static const char NO_CAMERA[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.camera\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.any\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.front\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.autofocus\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.flash\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.concurrent\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.level.full\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.capability.manual_sensor\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.capability.manual_post_processing\" />\n"
        "    <unavailable-feature name=\"android.hardware.camera.capability.raw\" />\n"
        "</permissions>\n";
    cover_file_try("/vendor/etc/permissions/android.hardware.camera.flash-autofocus.xml", "no-camera.xml", NO_CAMERA);
}

// 看超级块认文件系统：GSI 和各家 ROM 的 system 可能是 ext4，也可能是 erofs（安卓 13 起越来越多）
static const char *detect_fs(const char *dev) {
    unsigned char sb[2048];
    int fd = open(dev, O_RDONLY | O_CLOEXEC);
    if (fd < 0) die("打开 %s", dev);
    ssize_t n = pread(fd, sb, sizeof sb, 0);
    close(fd);
    if (n != (ssize_t)sizeof sb) die("读 %s 的超级块", dev);
    if (sb[1080] == 0x53 && sb[1081] == 0xef) return "ext4";
    if (sb[1024] == 0xe2 && sb[1025] == 0xe1 && sb[1026] == 0xf5 && sb[1027] == 0xe0) return "erofs";
    if (sb[1024] == 0x10 && sb[1025] == 0x20 && sb[1026] == 0xf5 && sb[1027] == 0xf2) return "f2fs";
    errno = 0;
    die("%s 不是 ext4、erofs 或 f2fs（开头 %02x%02x%02x%02x，偏移 1024 处 %02x%02x%02x%02x）", dev,
        sb[0], sb[1], sb[2], sb[3], sb[1024], sb[1025], sb[1026], sb[1027]);
    return NULL;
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
// 要改的行在哪个 rc 里随版本变：Android 14 在 /system/etc/init/bpfloader.rc，Android 16 在 /system/etc/init/hw/init.rc
// （写法都是一行 `exec_start bpfloader`，缩进不同：只认「行首只有空白、后面是行尾」的那一行，注释里提到的同样字串不算，换成同一行的 setprop，缩进原样留着）；两个文件都试，找不到的那个只记一行日志。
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
    int n = replace_in_rc_x("/system/etc/init/hw/init.rc", "bpf-init.rc", FROM, TO, 1);
    n += replace_in_rc_x("/system/etc/init/bpfloader.rc", "bpf-bpfloader.rc", FROM, TO, 1);
    if (n > 0) say("bpf：vm.bpf_skip=1，已跳过 exec_start bpfloader（%d 处）。应急，不是修复：没有 bpf map / prog，联网多半不可用", n);
    else say("bpf：vm.bpf_skip=1，但两个 rc 里都没找到「exec_start bpfloader」，没有跳过（init 的写法变了，看上面的日志）");
}

// 我们的 fstab：只有 /data（不加密）；system 等已经由 vinit 挂好。
// formattable：userdata 是全零的空文件时（手机上 App 没法 mkfs），由安卓自己的 fs_mgr 调 /system/bin/mke2fs 格式化
static const char FSTAB[] =
    "# 虚拟机用的 fstab（vinit 生成），system/vendor/product/system_ext/system_dlkm/metadata 已在第一阶段挂好\n"
    "/dev/block/by-name/userdata /data ext4 noatime,nosuid,nodev,errors=panic wait,quota,latemount,formattable\n";

int main(void) {
    // initramfs 里的 /dev 是空的：先挂 devtmpfs 拿到 ubd 设备和 kmsg
    mkdir("/dev", 0755);
    mount("devtmpfs", "/dev", "devtmpfs", 0, NULL);
    mkdir("/proc", 0555);
    must_mount("proc", "/proc", "proc", 0, NULL);
    say("第一阶段开始");
    selftest();
    gpu_selftest();

    char disks[512] = "system,vendor,product,system_ext,system_dlkm,userdata";
    cmdline_get("vm.disks", disks, sizeof disks);
    say("分区：%s", disks);

    // 1. 挂分区：第一个是根
    mkdir(NEWROOT, 0755);
    char list[512];
    snprintf(list, sizeof list, "%s", disks);
    int idx = 0;
    char *names[16];
    int nnames = 0;
    for (char *name = strtok(list, ","); name && nnames < 16; name = strtok(NULL, ","), idx++) {
        names[nnames++] = name;
        char dev[32], dst[128];
        snprintf(dev, sizeof dev, "/dev/ubd%c", 'a' + idx);
        if (!strcmp(name, "userdata")) continue;  // /data 由第二阶段按 fstab 挂
        // init_boot：裸分区，不挂载，只给 /dev/block/by-name/init_boot 链接。里面是安卓 boot 镜像，
        // App 开机时从里面取 ramdisk 当 initrd（App 就是 bootloader）；KernelSU 的 ksud 直接往里刷修补后的镜像。
        if (!strcmp(name, "init_boot") || !strcmp(name, "boot") || !strcmp(name, "misc")) continue;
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
    node(NEWROOT "/dev/kmsg", S_IFCHR | 0600, 1, 11);
    node(NEWROOT "/dev/random", S_IFCHR | 0666, 1, 8);
    node(NEWROOT "/dev/urandom", S_IFCHR | 0666, 1, 9);
    node(NEWROOT "/dev/ptmx", S_IFCHR | 0666, 5, 2);
    node(NEWROOT "/dev/null", S_IFCHR | 0666, 1, 3);
    // goldfish-logcat 服务把 logcat 写到 /dev/hvc1（官方模拟器的第二个控制台）。我们没有这个口，
    // 服务每 5 秒退出重启一次、每次还连带跑一遍 flags_health_check。给它一个空设备（等于 /dev/null），
    // 配合命令行 androidboot.logcat=*:S（什么都不输出）让它安静地常驻。
    node(NEWROOT "/dev/hvc1", S_IFCHR | 0666, 1, 3);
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
    must_mount("proc", NEWROOT "/proc", "proc", 0, "hidepid=2,gid=3009");
    must_mount("sysfs", NEWROOT "/sys", "sysfs", 0, NULL);
    if (mount("selinuxfs", NEWROOT "/sys/fs/selinux", "selinuxfs", 0, NULL) < 0) say("挂不上 selinuxfs（%s）", strerror(errno));
    must_mount("tmpfs", NEWROOT "/mnt", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=1000");
    mkdir(NEWROOT "/mnt/vendor", 0755);
    mkdir(NEWROOT "/mnt/product", 0755);
    must_mount("tmpfs", NEWROOT "/debug_ramdisk", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=0");
    must_mount("tmpfs", NEWROOT "/second_stage_resources", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,uid=0,gid=0");

    // 3. 替换 fstab：写到 /debug_ramdisk（tmpfs）再绑定到 vendor 的 fstab 上
    char hw[64] = "ranchu";
    cmdline_get("androidboot.hardware", hw, sizeof hw);
    char ours[128], theirs[160];
    snprintf(ours, sizeof ours, NEWROOT "/debug_ramdisk/fstab.%s", hw);
    snprintf(theirs, sizeof theirs, NEWROOT "/vendor/etc/fstab.%s", hw);
    int fd = open(ours, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0 || write(fd, FSTAB, sizeof FSTAB - 1) != (ssize_t)(sizeof FSTAB - 1)) die("写 fstab");
    close(fd);
    if (mount(ours, theirs, NULL, MS_BIND, NULL) < 0) die("替换 fstab（%s）", theirs);
    say("已替换 /vendor/etc/fstab.%s", hw);
    prop_overrides();
    disable_service("/vendor/etc/init/hw/init.ranchu.rc", "goldfish-logcat");
    // 下面几个模拟器服务要连主机上的摄像头、基带（modem）、指纹模拟，我们的主机端没有这些服务，
    // 它们连不上后不睡眠地重试，在手机上实测（v31，6 核，按线程的 top）：
    //   摄像头 HAL camera.provider.ranchu 86%、指纹 HAL 的 binder 线程 96%、libgoldfish-rild 52%，
    // 加起来白白占掉两个多核（4 核时更是占了一大半，桌面每帧要多等 20 多 ms 才轮到主线程）。
    // 摄像头和基带直接禁用（cameraserver、电话服务找不到 HAL 只是没有摄像头和信号）；
    // 指纹 HAL 是按需启动的（servicemanager 收到请求就拉起，disabled 拦不住），
    // 所以把指纹功能声明成不可用，system_server 就不启动指纹服务，也就没人去要这个 HAL
    disable_service("/vendor/etc/init/android.hardware.camera.provider.ranchu.rc", "vendor.camera-provider-ranchu");
    disable_service("/vendor/etc/init/rild_goldfish.rc", "vendor.ril-daemon");
    static const char NO_FP[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.fingerprint\" />\n</permissions>\n";
    cover_file("/vendor/etc/permissions/android.hardware.fingerprint.xml", "no-fingerprint.xml", NO_FP);
    // 基带 HAL 停掉以后，vendor 的 VINTF 清单里还声明着 IRadioModem/slot1 等 9 个基带接口。
    // 电话服务等声明过的服务会一直等（libbinder 每秒重问一次，servicemanager 每次都去拉起，init 每次都找不到），
    // v32 实测日志每秒刷 3 行、两个进程各被唤醒一次。删掉这些声明，电话服务一问就知道没有基带，不再等
    // 同一份副本里再补 <kernel target-level>，并给框架矩阵补一条内核条目，让 libvintf 的内核比对过得去，
    // 系统就不会开机弹「设备出现内部问题」（原因和做法见 vintf_cover_matrix 上面的注释；vm.vintf_kernel=0 关掉）
    int vintf_k = vintf_kernel_on();
    int tlevel = strip_hals("/vendor/etc/vintf/manifest.xml", "vendor-manifest.xml", "android.hardware.radio", vintf_k);
    if (vintf_k) vintf_cover_matrix(tlevel);
    // 安卓 14 的 init.rc 在 post-fs-data 阶段写死 setprop sys.use_memfd false，会盖掉 build.prop 里的 true。
    // 不用 memfd 就得有 /dev/ashmem，主线内核没有，system_server 起传感器服务时 FMQ 建不出来直接崩
    replace_in_rc("/system/etc/init/hw/init.rc", "init.rc", "setprop sys.use_memfd false",
                  "setprop sys.use_memfd true");
    allow_extractor_memfd();
    // GSI 应急（默认关）：vm.bpf_skip=1 时不跑 bpfloader，见 bpf_skip_on 上面的说明
    bpf_skip_rc();
    // 控制台 shell（App 里的输入框、自动诊断都靠它）：init.rc 只在 ro.debuggable=1 时启动。
    // 谷歌官方 GSI 等 user 版系统是 0，这里改成总是启动。不动 ro.debuggable 本身：
    // 很多 App 拿它判断是不是调试环境
    replace_in_rc("/system/etc/init/hw/init.rc", "init-console.rc",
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
            replace_in_rc("/system/etc/init/hw/init.rc", "init-console-root.rc",
                          "service console /system/bin/sh\n    class core\n    console\n    disabled\n    user shell\n",
                          "service console /system/bin/sh\n    class core\n    console\n    disabled\n    user root\n"
                          "    setenv VM_CONSOLE 1\n");
            say("系统没有 su：控制台用 root，su 0 … 直接执行");
        }
    }
    // 虚拟机里没有蓝牙（官方模拟器靠宿主的 rootcanal），蓝牙 HAL 起不来，com.android.bluetooth
    // 断言失败后每 40 秒左右崩一次再重启。把蓝牙功能声明成不可用（handheld_core_hardware.xml 里也声明了，
    // unavailable-feature 在 SystemConfig 读完所有文件后才删，和顺序无关），system_server 就不启动蓝牙
    static const char NO_BT[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n"
        "    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n</permissions>\n";
    cover_file("/vendor/etc/permissions/android.hardware.bluetooth.xml", "no-bluetooth.xml", NO_BT);
    // 网络：内核的 vector 网卡（eth0）经 App 里的 vmnet 出去。安卓的 EthernetService 只在声明了
    // android.hardware.ethernet（或 usb.host）功能时才启动，模拟器镜像两个都没有，顺带在这里声明
    // USB 服务同理（原因见 usb_feature_on）：一起在同一个文件里声明 usb.accessory
    cover_bt_eth_usb(usb_feature_on());
    cover_camera();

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
    char *argv[] = {"/system/bin/init", "selinux_setup", NULL};
    execv(argv[0], argv);
    die("exec /system/bin/init");
}
