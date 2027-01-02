// vinit 里 VINTF 补丁（hals_strip / manifest_add_kernel / matrix_add_kernel 等纯文本函数）的离线测试，
// 由 vintf-test.sh 编译运行。把 vinit.c 整个包含进来（先把它的 main 改名），所以测的就是进镜像的那份代码。
//
// 用法：vintf-test <放真实 XML 的目录> <输出目录>
//   输入目录要有：vendor-manifest.xml（vendor 镜像的 /etc/vintf/manifest.xml）、cm.7.xml、cm.8.xml、cm.device.xml
//   （system 镜像的 /system/etc/vintf/compatibility_matrix.*.xml）
//   输出目录里写 manifest.patched.xml、cm.7.patched.xml、cm.8.patched.xml、usb-on.xml，由脚本再用 xmllint 查格式
// 可选第三个参数：一个假的 NEWROOT（脚本用 -DNEWROOT 编进来，并且在 unshare -m 的挂载命名空间里跑），
// 里面放好 system/etc/vintf/compatibility_matrix.7.xml、vendor/etc/vintf/manifest.xml、debug_ramdisk/，
// 再跑一遍真正的 strip_hals + vintf_cover_matrix（含读文件、写副本、绑定挂载），看绑定后的文件内容；
// 假根里还要有 vendor/etc/permissions/android.hardware.bluetooth_le.xml，用来测 USB 声明（test_usb）。
// GPU 直通那几个函数（test_gpu）也在假根里测；真的挂分区、真的向 GPU 驱动发请求这里做不到，只能在手机上看。
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/statvfs.h>
#include <sys/utsname.h>
// 让 vinit.c 里的 uname() 报 UML 内核的发行号（测试里可以改），不管跑在哪台主机上
static const char *fake_release = "7.2.99-rc4-android14";
static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    snprintf(u->release, sizeof u->release, "%s", fake_release);
    return 0;
}
#define uname fake_uname
// 命令行也换成临时文件（跑在 unshare 里，NEWROOT 绑到了临时目录）
#define CMDLINE_PATH "/mnt/cmdline"
// GPU 直通（test_gpu）：驱动目录、设备目录放在假根旁边，关机换成退出，两个 ioctl 换成假的（行为由 /mnt/gpu-fake 里的一个词定）
#define GPU_DIR "/mnt/gpu-src"
#define DEV_DIR "/mnt/gpu-dev"
#define KCHECK "/mnt/kcheck"
#define POWER_OFF() _exit(77)
#include <errno.h>
#include <sys/ioctl.h>
static int fake_ioctl(int fd, unsigned long cmd, void *arg);
#define ioctl(fd, cmd, arg) fake_ioctl(fd, cmd, arg)
// 不问真的内核
static long fake_next_vsync(long last, unsigned long period);
#define HWC_ASK_KERNEL(last, period) fake_next_vsync(last, period)
static int fake_fence;
#define HWC_ASK_FENCE() fake_fence
#define main vinit_main
#ifndef VINIT
#define VINIT "vinit.c"  // vintf-test.sh 换成写坏的
#endif
#include VINIT
#undef main
#undef uname
#undef ioctl

static int fails;
#define CHECK(cond, ...)                                                          \
    do {                                                                          \
        if (cond) {                                                               \
            printf("  ok   %s\n", #cond);                                          \
        } else {                                                                  \
            printf("  FAIL %s  ", #cond);                                         \
            printf(__VA_ARGS__);                                                  \
            printf("\n");                                                         \
            fails++;                                                              \
        }                                                                         \
    } while (0)

// 读整个文件，留 extra 字节余量，末尾补 0
static char *load(const char *dir, const char *name, size_t extra, size_t *len) {
    char path[512];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, "rb");
    if (!f) { perror(path); exit(2); }
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    char *b = calloc(1, n + extra + 1);
    if (!b || fread(b, 1, n, f) != (size_t)n) { perror("read"); exit(2); }
    fclose(f);
    *len = n;
    return b;
}

static void save(const char *dir, const char *name, const char *buf, size_t len) {
    char path[512];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, "wb");
    if (!f || fwrite(buf, 1, len, f) != len) { perror(path); exit(2); }
    fclose(f);
}

static int count(const char *hay, const char *needle) {
    int c = 0;
    for (const char *p = hay; (p = strstr(p, needle)); p += strlen(needle)) c++;
    return c;
}

// 原来 strip_hals 里的循环，原样搬过来当对照（用来证明抽成 hals_strip 之后结果一字不差）
static size_t ref_strip(char *buf, char *out, const char *needle, int *removed_out) {
    char *p = buf, *o = out;
    int removed = 0;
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
            char *ls = h;
            while (ls > p && (ls[-1] == ' ' || ls[-1] == '\t')) ls--;
            memcpy(o, p, ls - p); o += ls - p;
            if (*e == '\n') e++;
            removed++;
        } else {
            memcpy(o, p, e - p); o += e - p;
        }
        p = e;
    }
    size_t tail = strlen(p);
    memcpy(o, p, tail); o += tail;
    *removed_out = removed;
    return o - out;
}

static void test_manifest(const char *in, const char *outdir) {
    printf("== 设备清单（vendor /etc/vintf/manifest.xml）\n");
    size_t n;
    char *m = load(in, "vendor-manifest.xml", 0, &n);
    char *m2 = strdup(m);   // 对照用，hals_strip 会临时改写输入
    CHECK(manifest_target_level(m) == 7, "level=%d", manifest_target_level(m));

    char *out = calloc(1, n + 256), *ref = calloc(1, n + 256);
    int removed = 0, rremoved = 0;
    size_t len = hals_strip(m, out, "android.hardware.radio", &removed);
    size_t rlen = ref_strip(m2, ref, "android.hardware.radio", &rremoved);
    CHECK(removed == 9, "removed=%d", removed);
    CHECK(rremoved == 9 && removed == rremoved, "ref removed=%d", rremoved);
    CHECK(len == rlen && !memcmp(out, ref, len), "与原来的 strip_hals 输出不一致");
    CHECK(len == strlen(out), "输出没有以 0 结尾");
    CHECK(!strcmp(m, m2), "hals_strip 没把输入还原");
    CHECK(count(out, "android.hardware.radio") == 0, "还有 radio");
    CHECK(count(out, "<hal") == count(m, "<hal") - 9, "hal 段数不对");

    // 加 <kernel target-level>
    size_t cap = n + 256, l1 = len;
    char *stripped = strdup(out);
    int r = manifest_add_kernel(out, &l1, cap, 7);
    CHECK(r == 1, "r=%d", r);
    CHECK(l1 == strlen(out), "长度记录不对");
    CHECK(count(out, "<kernel target-level=\"7\"/>") == 1, "kernel 条数 %d", count(out, "<kernel target-level=\"7\"/>"));
    CHECK(count(out, "<kernel") == 1, "kernel 元素总数 %d", count(out, "<kernel"));
    CHECK(l1 == len + strlen("    <kernel target-level=\"7\"/>\n"), "只应多出一行");
    // 去掉那一行以后应当和只删 radio 的结果完全一样
    char *rm = strstr(out, "    <kernel target-level=\"7\"/>\n");
    CHECK(rm != NULL, "找不到插入的行");
    if (rm) {
        size_t ll = strlen("    <kernel target-level=\"7\"/>\n");
        memmove(rm, rm + ll, strlen(rm + ll) + 1);
        CHECK(!strcmp(out, stripped), "去掉插入行后和只删 radio 的不一样");
    }
    // 重新加上，存盘给 xmllint
    l1 = len;
    memcpy(out, stripped, len + 1);
    manifest_add_kernel(out, &l1, cap, 7);
    save(outdir, "manifest.patched.xml", out, l1);

    // 幂等：再来一遍不动
    char *again = strdup(out);
    size_t l2 = l1;
    r = manifest_add_kernel(out, &l2, cap, 7);
    CHECK(r == 0 && l2 == l1 && !strcmp(out, again), "第二次 r=%d", r);
    // 对已经补过的结果再跑整套（strip + add）也不再变
    size_t l3;
    char *out3 = calloc(1, cap + 1);
    int rem3 = -1;
    l3 = hals_strip(again, out3, "android.hardware.radio", &rem3);
    CHECK(rem3 == 0 && l3 == l1 && !strcmp(out3, again), "二次 strip 改了东西 rem=%d", rem3);

    // 放不下：容量刚好够原文时不能写越界，也不能改内容
    char *tight = strdup(stripped);
    size_t lt = len;
    r = manifest_add_kernel(tight, &lt, len + 1, 7);
    CHECK(r == -1 && lt == len && !strcmp(tight, stripped), "tight r=%d", r);
    // 没有 </manifest>
    char noend[] = "<manifest version=\"7.0\" type=\"device\" target-level=\"7\">\n    <sepolicy/>\n";
    char bufne[256];
    memcpy(bufne, noend, sizeof noend);
    size_t lne = strlen(bufne);
    CHECK(manifest_add_kernel(bufne, &lne, sizeof bufne, 7) == -1 && !strcmp(bufne, noend), "noend");
    // 已有老式 <kernel version=…>：不动
    char old[256] = "<manifest version=\"1.0\" type=\"device\">\n    <kernel version=\"4.4.0\"/>\n</manifest>\n";
    size_t lo = strlen(old);
    CHECK(manifest_add_kernel(old, &lo, sizeof old, 7) == 0, "old kernel");
    // 注释里提到 <kernel 不算
    char cm[256] = "<manifest version=\"1.0\" type=\"device\" target-level=\"6\">\n<!-- <kernel x/> -->\n</manifest>\n";
    size_t lc = strlen(cm);
    CHECK(manifest_target_level(cm) == 6 && manifest_add_kernel(cm, &lc, sizeof cm, 6) == 1 && count(cm, "<kernel target-level=\"6\"/>") == 1,
          "comment: %s", cm);
    // 没有 target-level
    CHECK(manifest_target_level("<manifest version=\"1.0\" type=\"device\"></manifest>") == -1, "no level");
    CHECK(manifest_target_level("garbage") == -1 && manifest_target_level("") == -1, "garbage");
    free(m); free(m2); free(out); free(ref); free(stripped); free(again); free(out3); free(tight);
}

static void test_matrix(const char *in, const char *outdir) {
    printf("== 框架矩阵\n");
    size_t n7, n8, nd;
    char *c7 = load(in, "cm.7.xml", 256, &n7);
    char *c8 = load(in, "cm.8.xml", 256, &n8);
    char *cd = load(in, "cm.device.xml", 256, &nd);
    size_t cap7 = n7 + 256;
    char *orig7 = strdup(c7);
    int before = count(c7, "<kernel version=");
    CHECK(before == 22, "before=%d", before);

    size_t l = n7;
    int r = matrix_add_kernel(c7, &l, cap7, "7.2.0", 7);
    CHECK(r == 1, "r=%d", r);
    CHECK(l == strlen(c7), "长度记录不对");
    CHECK(count(c7, "<kernel version=\"7.2.0\" level=\"7\"/>") == 1, "新条目数 %d", count(c7, "<kernel version=\"7.2.0\" level=\"7\"/>"));
    CHECK(count(c7, "<kernel version=") == before + 1, "kernel 条目总数 %d", count(c7, "<kernel version="));
    CHECK(count(c7, "</kernel>") == count(orig7, "</kernel>"), "</kernel> 数变了");
    CHECK(l == n7 + strlen("    <kernel version=\"7.2.0\" level=\"7\"/>\n"), "只应多出一行");
    // 新条目在第一个原有 <kernel 之前，其余字节一字不差
    char *pos = strstr(c7, "    <kernel version=\"7.2.0\" level=\"7\"/>\n");
    CHECK(pos != NULL, "找不到新条目");
    if (pos) {
        size_t ll = strlen("    <kernel version=\"7.2.0\" level=\"7\"/>\n");
        char *chk = strdup(c7);
        memmove(chk + (pos - c7), pos + ll, strlen(pos + ll) + 1);
        CHECK(!strcmp(chk, orig7), "去掉新行后和原文件不一样");
        free(chk);
        // 新条目前面的文本里，不应该已经有别的 <kernel（它是第一个）
        char head[4096];
        size_t hl = pos - c7 < (long)sizeof head - 1 ? (size_t)(pos - c7) : sizeof head - 1;
        memcpy(head, c7, hl); head[hl] = 0;
        CHECK(count(head, "<kernel") == 0, "新条目不在最前面");
    }
    save(outdir, "cm.7.patched.xml", c7, l);

    // 幂等
    char *again = strdup(c7);
    size_t l2 = l;
    r = matrix_add_kernel(c7, &l2, cap7, "7.2.0", 7);
    CHECK(r == 0 && l2 == l && !strcmp(c7, again), "第二次 r=%d", r);

    // 等级不对（把 7 的矩阵当 8 的补）、类型不对、不是矩阵：都不动
    char *o7 = strdup(orig7);
    size_t lw = n7;
    r = matrix_add_kernel(o7, &lw, cap7, "7.2.0", 8);
    CHECK(r == -1 && lw == n7 && !strcmp(o7, orig7), "level mismatch r=%d", r);
    size_t l8 = n8;
    r = matrix_add_kernel(c8, &l8, n8 + 256, "7.2.0", 7);
    CHECK(r == -1 && l8 == n8, "8 号矩阵按 7 补 r=%d", r);
    size_t ld = nd;
    r = matrix_add_kernel(cd, &ld, nd + 256, "7.2.0", 7);
    CHECK(r == -1 && ld == nd, "device 矩阵（没有 level/kernel）r=%d", r);
    // 8 号矩阵按自己的等级补也行，存盘检查格式
    r = matrix_add_kernel(c8, &l8, n8 + 256, "7.2.0", 8);
    CHECK(r == 1 && count(c8, "<kernel version=\"7.2.0\" level=\"8\"/>") == 1, "cm8 r=%d", r);
    save(outdir, "cm.8.patched.xml", c8, l8);

    // 放不下：不能越界也不能改
    char *t7 = strdup(orig7);
    size_t lt = n7;
    r = matrix_add_kernel(t7, &lt, n7 + 1, "7.2.0", 7);
    CHECK(r == -1 && lt == n7 && !strcmp(t7, orig7), "tight r=%d", r);

    // 注释里的 <kernel version=…> 不能当定位点，也不能当「已经有了」
    char cmt[512] = "<compatibility-matrix version=\"7.0\" type=\"framework\" level=\"7\">\n"
                    "<!-- <kernel version=\"7.2.0\" level=\"7\"> -->\n"
                    "    <kernel version=\"5.10.107\" level=\"7\">\n    </kernel>\n</compatibility-matrix>\n";
    size_t lcm = strlen(cmt);
    r = matrix_add_kernel(cmt, &lcm, sizeof cmt, "7.2.0", 7);
    CHECK(r == 1 && strstr(cmt, "    <kernel version=\"7.2.0\" level=\"7\"/>\n    <kernel version=\"5.10.107\"") != NULL, "comment r=%d\n%s", r, cmt);
    // 没有 <kernel version=…> 定位点：不动
    char nok[512] = "<compatibility-matrix version=\"7.0\" type=\"framework\" level=\"7\">\n    <sepolicy/>\n</compatibility-matrix>\n";
    size_t lnk = strlen(nok);
    char nok0[512];
    strcpy(nok0, nok);
    CHECK(matrix_add_kernel(nok, &lnk, sizeof nok, "7.2.0", 7) == -1 && !strcmp(nok, nok0), "no anchor");
    // <kernel-sepolicy-version> 之类不是 <kernel>
    char ks[512] = "<compatibility-matrix version=\"7.0\" type=\"framework\" level=\"7\">\n"
                   "    <sepolicy><kernel-sepolicy-version>30</kernel-sepolicy-version></sepolicy>\n</compatibility-matrix>\n";
    size_t lks = strlen(ks);
    CHECK(matrix_add_kernel(ks, &lks, sizeof ks, "7.2.0", 7) == -1, "kernel-sepolicy-version 被当成 kernel");

    // 截断 / 乱码：任何前缀都不能崩（地址和未定义行为检查由脚本的 sanitizer 负责），也不能留下半截修改
    int bad = 0;
    for (size_t cut = 0; cut < n7; cut += 613) {
        char *t = calloc(1, cut + 256);
        memcpy(t, orig7, cut);
        size_t lc2 = cut;
        int rr = matrix_add_kernel(t, &lc2, cut + 256, "7.2.0", 7);
        if (rr != 1 && (lc2 != cut || memcmp(t, orig7, cut))) bad++;
        if (rr == 1 && lc2 != strlen(t)) bad++;
        free(t);
    }
    CHECK(bad == 0, "bad=%d", bad);

    // 同 主.次 版本已经在矩阵里（比如换成原版 5.10 / 5.15 内核）：不能再加第二条，否则 libvintf 报冲突、整份矩阵加载失败
    static const char *covered[] = {"5.15.0", "5.10.0", "5.10.0"};
    for (int i = 0; i < 3; i++) {
        char *o = strdup(orig7);
        size_t lo = n7;
        r = matrix_add_kernel(o, &lo, cap7, covered[i], 7);
        CHECK(r == 0 && lo == n7 && !strcmp(o, orig7), "%s 已有 主.次 条目 r=%d", covered[i], r);
        free(o);
    }
    // 前缀要带点：7.2 不能被 7.20 / 7.2x 的条目挡住
    char pre[512] = "<compatibility-matrix version=\"7.0\" type=\"framework\" level=\"7\">\n"
                    "    <kernel version=\"7.20.1\" level=\"7\">\n    </kernel>\n</compatibility-matrix>\n";
    size_t lpre = strlen(pre);
    CHECK(matrix_add_kernel(pre, &lpre, sizeof pre, "7.2.0", 7) == 1, "7.2 被 7.20 挡住");
    // 制表符缩进 + CRLF 换行：能插进去，结果还找得到新条目
    char crlf[512] = "<compatibility-matrix version=\"7.0\" type=\"framework\" level=\"7\">\r\n"
                     "\t<kernel version=\"5.10.107\" level=\"7\">\r\n\t</kernel>\r\n</compatibility-matrix>\r\n";
    size_t lcr = strlen(crlf);
    CHECK(matrix_add_kernel(crlf, &lcr, sizeof crlf, "7.2.0", 7) == 1 && lcr == strlen(crlf) &&
          count(crlf, "<kernel version=\"7.2.0\" level=\"7\"/>") == 1 && count(crlf, "\r\n") == 4, "crlf: %s", crlf);

    // 内核版本字符串
    char v[32];
    CHECK(kernel_min_ver("7.2.99-rc4-android14", v, sizeof v) && !strcmp(v, "7.2.0"), "v=%s", v);
    CHECK(kernel_min_ver("5.15.41-android13-8-00055-g4f5025129fe8-ab8949913", v, sizeof v) && !strcmp(v, "5.15.0"), "v=%s", v);
    // -mainline：libvintf 不比对内核，补丁自己关掉
    CHECK(kernel_is_mainline("7.2.99-rc4-android14-mainline") && kernel_is_mainline("6.1.25-android14-11-mainline-x") &&
          kernel_is_mainline("6.1.0-mainline"), "mainline 没认出来");
    CHECK(!kernel_is_mainline("7.2.99-rc4-android14") && !kernel_is_mainline("6.1.0-mainlined") &&
          !kernel_is_mainline("mainline") && !kernel_is_mainline(""), "误认 mainline");
    CHECK(!kernel_min_ver("garbage", v, sizeof v) && !kernel_min_ver("", v, sizeof v) && !kernel_min_ver("7", v, sizeof v), "bad release accepted");

    free(c7); free(c8); free(cd); free(orig7); free(again); free(o7); free(t7);
}

// 读绑定后的真实路径（NEWROOT 下的文件）
static char *slurp_root(const char *path) {
    char full[512];
    size_t n;
    snprintf(full, sizeof full, NEWROOT "%s", path);
    char *dir = strdup(full);
    char *slash = strrchr(dir, '/');
    *slash = 0;
    char *b = load(dir, slash + 1, 0, &n);
    free(dir);
    return b;
}

static void test_glue(void) {
    printf("== 读文件 / 写副本 / 绑定挂载（NEWROOT=%s）\n", NEWROOT);
    static const char MAN[] = "/vendor/etc/vintf/manifest.xml", MAT[] = "/system/etc/vintf/compatibility_matrix.7.xml";
    char *m0 = slurp_root(MAN), *c0 = slurp_root(MAT);
    CHECK(count(m0, "android.hardware.radio") == 9 && count(c0, "<kernel version=\"7.2.0\"") == 0, "起始状态不对");
    // 开关：没有命令行文件 / 无关参数 / =1 都开；=0、=off、内核发行号带 -mainline 都关
    CHECK(vintf_kernel_on() == 1, "默认应当开");
    static const struct { const char *cmdline; int on; } cl[] = {
        {"console=ttyS0 vm.vintf_kernel=0\n", 0}, {"vm.vintf_kernel=off", 0}, {"a=1 vm.vintf_kernel=1 b=2", 1},
        {"vm.vintf_kernel=0x", 1}, {"xvm.vintf_kernel=0", 1}, {"console=ttyS0\n", 1},
    };
    for (size_t i = 0; i < sizeof cl / sizeof cl[0]; i++) {
        FILE *f = fopen(CMDLINE_PATH, "w");
        if (!f || fputs(cl[i].cmdline, f) < 0) { perror(CMDLINE_PATH); exit(2); }
        fclose(f);
        CHECK(vintf_kernel_on() == cl[i].on, "命令行「%s」", cl[i].cmdline);
    }
    CHECK(unlink(CMDLINE_PATH) == 0, "清不掉测试命令行");
    fake_release = "7.2.99-rc4-android14-mainline";
    CHECK(vintf_kernel_on() == 0, "-mainline 应当关");
    fake_release = "6.1.25-android14-11-mainline-abc";
    CHECK(vintf_kernel_on() == 0, "-mainline- 应当关");
    fake_release = "7.2.99-rc4-android14";
    CHECK(vintf_kernel_on() == 1, "改回来应当开");

    int tl = strip_hals(MAN, "vendor-manifest.xml", "android.hardware.radio", 1);
    CHECK(tl == 7, "tl=%d", tl);
    vintf_cover_matrix(tl);
    char *m1 = slurp_root(MAN), *c1 = slurp_root(MAT);
    CHECK(count(m1, "android.hardware.radio") == 0 && count(m1, "<kernel target-level=\"7\"/>") == 1, "清单没改对");
    CHECK(count(c1, "<kernel version=\"7.2.0\" level=\"7\"/>") == 1, "矩阵没改对");
    CHECK(access(NEWROOT "/debug_ramdisk/vendor-manifest.xml", F_OK) == 0 && access(NEWROOT "/debug_ramdisk/compat-matrix.7.xml", F_OK) == 0, "副本不在");

    // 再来一遍（比如 vinit 被重复执行）：不再改、不崩
    int tl2 = strip_hals(MAN, "vendor-manifest.xml", "android.hardware.radio", 1);
    vintf_cover_matrix(tl2);
    char *m2 = slurp_root(MAN), *c2 = slurp_root(MAT);
    CHECK(tl2 == 7 && !strcmp(m1, m2) && !strcmp(c1, c2), "第二遍改了东西");

    // 不存在的矩阵 / 读不到等级：只记日志
    vintf_cover_matrix(9);
    vintf_cover_matrix(-1);
    vintf_cover_matrix(5);   // 低于 VINTF_MIN_LEVEL
    CHECK(access(NEWROOT "/debug_ramdisk/compat-matrix.9.xml", F_OK) != 0 &&
          access(NEWROOT "/debug_ramdisk/compat-matrix.5.xml", F_OK) != 0, "不该有副本");
    // 清单不存在
    CHECK(strip_hals("/vendor/etc/vintf/none.xml", "none.xml", "x", 1) == -1, "无清单应返回 -1");
    free(m0); free(c0); free(m1); free(c1); free(m2); free(c2);
}

// USB 声明（cover_bt_eth_usb / usb_feature_on）：真实的 bluetooth_le.xml 放在假根里，看盖完后的内容
static void test_usb(const char *outdir) {
    printf("== USB 功能声明（NEWROOT=%s）\n", NEWROOT);
    static const char P[] = "/vendor/etc/permissions/android.hardware.bluetooth_le.xml";
    static const char REAL[] = NEWROOT "/vendor/etc/permissions/android.hardware.bluetooth_le.xml";
    static const char AWAY[] = NEWROOT "/vendor/etc/permissions/away.xml";
    static const char COPY[] = NEWROOT "/debug_ramdisk/no-bluetooth-le.xml";
    char *b0 = slurp_root(P);
    CHECK(count(b0, "<feature name=\"android.hardware.bluetooth_le\" />") == 1 && count(b0, "usb") == 0, "起始状态不对");
    free(b0);

    // 目标不存在：只记日志，不新建、不绑定、不停机
    unlink(COPY);   // 之前的运行（工作目录复用）可能留下副本
    CHECK(rename(REAL, AWAY) == 0, "挪不走目标");
    cover_bt_eth_usb(1, 0);
    CHECK(access(COPY, F_OK) != 0 && access(REAL, F_OK) != 0, "目标缺失时不该产生文件");
    CHECK(cover_file_try(P, "no-bluetooth-le.xml", "x") == 0, "目标缺失应返回 0");
    CHECK(rename(AWAY, REAL) == 0, "挪不回目标");

    // 副本目录写不进去：cover_file_try 返回 -1，不停机，原文件不变
    CHECK(rename(NEWROOT "/debug_ramdisk", NEWROOT "/debug_ramdisk.away") == 0, "挪不走副本目录");
    CHECK(cover_file_try(P, "no-bluetooth-le.xml", "x") == -1, "写不了副本应返回 -1");
    b0 = slurp_root(P);
    CHECK(count(b0, "<feature name=\"android.hardware.bluetooth_le\" />") == 1, "失败后原文件被改了");
    free(b0);
    CHECK(rename(NEWROOT "/debug_ramdisk.away", NEWROOT "/debug_ramdisk") == 0, "挪不回副本目录");

    // 开关 vm.usb_service（旧名 vm.usb_host 同样认）：没有命令行 / 无关参数 / =1 都开；=0、=off 关
    unlink(CMDLINE_PATH);
    CHECK(usb_feature_on() == 1, "默认应当开");
    static const struct { const char *cmdline; int on; } cl[] = {
        {"console=ttyS0 vm.usb_host=0\n", 0}, {"vm.usb_host=off", 0}, {"a=1 vm.usb_host=1 b=2", 1},
        {"vm.usb_host=0x", 1}, {"xvm.usb_host=0", 1}, {"vm.vintf_kernel=0\n", 1},
        {"console=ttyS0 vm.usb_service=0\n", 0}, {"vm.usb_service=off", 0}, {"a=1 vm.usb_service=1 b=2", 1},
        {"vm.usb_service=0x", 1}, {"xvm.usb_service=0", 1}, {"vm.usb_service=1 vm.usb_host=0", 0},
    };
    for (size_t i = 0; i < sizeof cl / sizeof cl[0]; i++) {
        FILE *f = fopen(CMDLINE_PATH, "w");
        if (!f || fputs(cl[i].cmdline, f) < 0) { perror(CMDLINE_PATH); exit(2); }
        fclose(f);
        CHECK(usb_feature_on() == cl[i].on, "命令行「%s」", cl[i].cmdline);
    }
    unlink(CMDLINE_PATH);

    // 开：蓝牙不可用 + ethernet + usb.accessory，不含 usb.host；重复调用结果一样
    cover_bt_eth_usb(usb_feature_on(), 0);
    char *b1 = slurp_root(P);
    CHECK(count(b1, "<feature name=\"android.hardware.usb.accessory\" />") == 1 &&
          count(b1, "<feature name=\"android.hardware.ethernet\" />") == 1 &&
          count(b1, "<unavailable-feature name=\"android.hardware.bluetooth\" />") == 1 &&
          count(b1, "<unavailable-feature name=\"android.hardware.bluetooth_le\" />") == 1 &&
          count(b1, "usb.host") == 0 && count(b1, "ro.boot.qemu") == 0, "开启时内容不对：%s", b1);
    cover_bt_eth_usb(usb_feature_on(), 0);
    char *b2 = slurp_root(P);
    CHECK(!strcmp(b1, b2), "重复调用内容变了");
    save(outdir, "usb-on.xml", b1, strlen(b1));

    // 关（命令行 vm.usb_service=0）：只剩原来的蓝牙 + ethernet，没有 usb
    FILE *f = fopen(CMDLINE_PATH, "w");
    if (!f || fputs("vm.usb_service=0\n", f) < 0) { perror(CMDLINE_PATH); exit(2); }
    fclose(f);
    cover_bt_eth_usb(usb_feature_on(), 0);
    char *b3 = slurp_root(P);
    CHECK(count(b3, "usb") == 0 && count(b3, "<feature name=\"android.hardware.ethernet\" />") == 1 &&
          count(b3, "<unavailable-feature name=\"android.hardware.bluetooth\" />") == 1, "关闭时内容不对：%s", b3);
    unlink(CMDLINE_PATH);
    // 蓝牙不留时和 v173 一个字节不差；留着时只少那两行（有没有由 bluetooth.xml 说）
    static const char X[] = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n", BT[] = "    <unavailable-feature name=\"android.hardware.bluetooth\" />\n    <unavailable-feature name=\"android.hardware.bluetooth_le\" />\n",
        NET[] = "    <feature name=\"android.hardware.ethernet\" />\n", ACC[] = "    <feature name=\"android.hardware.usb.accessory\" />\n", END[] = "</permissions>\n";
    char want[1000];
    snprintf(want, sizeof want, "%s%s%s%s%s", X, BT, NET, ACC, END);
    CHECK(!strcmp(b1, want), "和 v173 不一样：%s", b1);
    snprintf(want, sizeof want, "%s%s%s%s", X, BT, NET, END);
    CHECK(!strcmp(b3, want), "和 v173 不一样：%s", b3);
    for (int usb = 0; usb < 2; usb++) {
        cover_bt_eth_usb(usb, 1);
        char *b4 = slurp_root(P);
        snprintf(want, sizeof want, "%s%s%s%s", X, NET, usb ? ACC : "", END);
        CHECK(!strcmp(b4, want), "留着蓝牙：%s", b4);
        free(b4);
    }
    cover_bt_eth_usb(usb_feature_on(), 0);
    free(b1); free(b2); free(b3);
}

// 相机功能声明（cover_camera）：盖住的是一个 XML，别的相机 XML 不动；文件没有、副本写不了都不停机（die 会让测试退出）。
// 「镜像里声明过的每一个都盖到了」由 vintf-test.sh 拿全部真实 XML 核对
static void test_camera(const char *outdir) {
    printf("== 相机功能声明（NEWROOT=%s）\n", NEWROOT);
    static const char P[] = "/vendor/etc/permissions/android.hardware.camera.flash-autofocus.xml";
    static const char REAL[] = NEWROOT "/vendor/etc/permissions/android.hardware.camera.flash-autofocus.xml";
    static const char AWAY[] = NEWROOT "/vendor/etc/permissions/away.xml";
    char *a = slurp_root(P), *front = slurp_root("/vendor/etc/permissions/android.hardware.camera.front.xml");
    CHECK(count(a, "<feature name=\"android.hardware.camera\" />") == 1 && count(a, "unavailable") == 0, "起始状态不对");

    CHECK(rename(REAL, AWAY) == 0, "挪不走目标");
    cover_camera(0);
    CHECK(access(REAL, F_OK) != 0, "目标缺失时不该产生文件");
    CHECK(rename(AWAY, REAL) == 0, "挪不回目标");
    CHECK(rename(NEWROOT "/debug_ramdisk", NEWROOT "/debug_ramdisk.away") == 0, "挪不走副本目录");
    cover_camera(0);
    char *b = slurp_root(P);
    CHECK(!strcmp(a, b), "写不了副本时原文件被改了");
    free(b);
    CHECK(rename(NEWROOT "/debug_ramdisk.away", NEWROOT "/debug_ramdisk") == 0, "挪不回副本目录");

    cover_camera(0);
    cover_camera(0);
    b = slurp_root(P);
    char *front2 = slurp_root("/vendor/etc/permissions/android.hardware.camera.front.xml");
    CHECK(count(b, "<unavailable-feature name=\"android.hardware.camera") == 10 && count(b, "<feature ") == 0, "盖住后内容不对：%s", b);
    CHECK(!strcmp(front, front2), "别的相机 XML 被动了");
    save(outdir, "no-camera.xml", b, strlen(b));
    // 命令行 → 有哪几个镜头 → 声明
    static const struct { const char *cmdline; int lens; const char *file; } L[] = {
        { "vm.camera=both\n", 3, "camera-both.xml" }, { "a vm.camera=back b\n", 1, "camera-back.xml" }, { "vm.camera=front\n", 2, "camera-front.xml" },
        { "vm.camera=1\n", 0, NULL }, { "vm.camera=\n", 0, NULL }, { "xvm.camera=both vm.cameras=both\n", 0, NULL }, { "vm.camera=both_and_more\n", 0, NULL },
    };
    for (size_t i = 0; i < sizeof L / sizeof L[0]; i++) {
        FILE *f = fopen(CMDLINE_PATH, "w");
        if (!f || fputs(L[i].cmdline, f) < 0) { perror(CMDLINE_PATH); exit(2); }
        fclose(f);
        CHECK(camera_lens() == L[i].lens, "%s 得到 %d", L[i].cmdline, camera_lens());
        if (!L[i].file) continue;
        cover_camera(camera_lens());
        char *c = slurp_root(P);
        CHECK(count(c, "<feature ") + count(c, "<unavailable-feature ") == 10, "内容不对：%s", c);
        save(outdir, L[i].file, c, strlen(c));
        free(c);
    }
    unlink(CMDLINE_PATH);
    CHECK(camera_lens() == 0, "没有参数就是没有相机");

    // 两个驱动：打开时只留要主机给画面的那个，关着时一个都不留，清单里也没有
    static const char *const RC[] = { "/vendor/etc/init/android.hardware.camera.provider.ranchu.rc", "/vendor/etc/init/android.hardware.camera.provider@2.7-service-google.rc" };
    static const char *const XML[] = { "/vendor/etc/vintf/manifest/android.hardware.camera.provider.ranchu.xml", "/vendor/etc/vintf/manifest/android.hardware.camera.provider@2.7-service-google.xml" };
    for (int on = 1; on >= 0; on--) {
        camera_hals(on ? CAM_BACK : 0);
        for (int i = 0; i < 2; i++) {
            char *rc = slurp_root(RC[i]), *xml = slurp_root(XML[i]);
            const int gone = i || !on;
            CHECK(count(rc, "service vendor.camera-provider-") == 1 && !count(rc, "\n    disabled ") == !gone, "%s 不对：%s", RC[i], rc);
            CHECK(count(xml, "<hal") == !gone && count(xml, "internal/") == !gone && count(xml, "</manifest>") == 1, "%s 不对：%s", XML[i], xml);
            if (gone) save(outdir, i ? "camera-google.xml" : "camera-ranchu.xml", xml, strlen(xml));
            free(rc), free(xml);
        }
    }
    free(a); free(b); free(front); free(front2);
}

// vm.bpf_skip（bpf_skip_on / bpf_skip_rc）：假根里放 A16 写法（hw/init.rc，4 格缩进）和 A14 写法（bpfloader.rc）的 exec_start bpfloader，
// 默认和 =0 不动文件；=1 两处都换成 setprop bpf.progs_loaded 1，缩进原样；换完再来一次找不到原文，不动也不崩
static void test_bpf_skip(void) {
    printf("== vm.bpf_skip（NEWROOT=%s）\n", NEWROOT);
    static const struct { const char *cmdline; int on; } cl[] = {
        {"", 0}, {"console=ttyS0 vm.bpf_skip=0\n", 0}, {"vm.bpf_skip=off", 0}, {"vm.bpf_skip=2", 0}, {"vm.bpf_skip=", 0},
        {"xvm.bpf_skip=1", 0}, {"vm.bpf_skip_x=1", 0}, {"vm.vintf_kernel=0", 0},
        {"a=1 vm.bpf_skip=1 b=2", 1}, {"vm.bpf_skip=on", 1}, {"vm.bpf_skip=true", 1}, {"vm.bpf_skip", 1}, {"vm.bpf_skip=0 vm.bpf_skip=1", 0},  /* 第一个为准，和 cmdline_get 的别的开关一样 */
    };
    unlink(CMDLINE_PATH);
    CHECK(bpf_skip_on() == 0, "没有命令行应当是关");
    for (size_t i = 0; i < sizeof cl / sizeof cl[0]; i++) {
        FILE *f = fopen(CMDLINE_PATH, "w");
        if (!f || fputs(cl[i].cmdline, f) < 0) { perror(CMDLINE_PATH); exit(2); }
        fclose(f);
        CHECK(bpf_skip_on() == cl[i].on, "命令行「%s」", cl[i].cmdline);
    }
    unlink(CMDLINE_PATH);

    mkdir(NEWROOT "/system", 0755);
    mkdir(NEWROOT "/system/etc", 0755);
    mkdir(NEWROOT "/system/etc/init", 0755);
    mkdir(NEWROOT "/system/etc/init/hw", 0755);
    mkdir(NEWROOT "/debug_ramdisk", 0755);
    static const char RC16[] = "on init\n    start console\n\non load-bpf-programs\n    exec_start bpfloader\n\non boot\n    start netd\n";
    static const char RC14[] = "# exec_start 这里只是注释里提一句 bpfloader\n# exec_start bpfloader（注释里整句重复，不能被换）\non load_bpf_programs\n\texec_start bpfloader\n\nservice bpfloader /system/bin/bpfloader\n    oneshot\n";
    FILE *f = fopen(NEWROOT "/system/etc/init/hw/init.rc", "w");
    if (!f || fputs(RC16, f) < 0) { perror("init.rc"); exit(2); }
    fclose(f);
    f = fopen(NEWROOT "/system/etc/init/bpfloader.rc", "w");
    if (!f || fputs(RC14, f) < 0) { perror("bpfloader.rc"); exit(2); }
    fclose(f);

    // 默认关：两个文件都不动
    bpf_skip_rc();
    char *a = slurp_root("/system/etc/init/hw/init.rc"), *b = slurp_root("/system/etc/init/bpfloader.rc");
    CHECK(!strcmp(a, RC16) && !strcmp(b, RC14), "默认关时文件被改了");
    free(a); free(b);

    // 开：A16 的 init.rc 和 A14 的 bpfloader.rc 都换；缩进、前后文原样；服务定义不动
    f = fopen(CMDLINE_PATH, "w");
    if (!f || fputs("vm.bpf_skip=1\n", f) < 0) { perror(CMDLINE_PATH); exit(2); }
    fclose(f);
    bpf_skip_rc();
    a = slurp_root("/system/etc/init/hw/init.rc");
    b = slurp_root("/system/etc/init/bpfloader.rc");
    CHECK(!strcmp(a, "on init\n    start console\n\non load-bpf-programs\n    setprop bpf.progs_loaded 1\n\non boot\n    start netd\n"),
          "A16 写法换错了：%s", a);
    CHECK(!strstr(b, "\texec_start bpfloader") && strstr(b, "\tsetprop bpf.progs_loaded 1\n") &&
          strstr(b, "service bpfloader /system/bin/bpfloader\n    oneshot\n") && strstr(b, "# exec_start 这里只是注释里提一句 bpfloader") && strstr(b, "# exec_start bpfloader（注释里整句重复，不能被换）"),
          "A14 写法换错了：%s", b);
    free(a); free(b);

    // 再来一次：原文已经没了，不改、不崩（日志里说没有跳过）
    bpf_skip_rc();
    a = slurp_root("/system/etc/init/hw/init.rc");
    CHECK(count(a, "setprop bpf.progs_loaded 1") == 1 && count(a, "exec_start") == 0, "重复调用后内容不对：%s", a);
    free(a);
    unlink(CMDLINE_PATH);
}

// 媒体解析服务的沙箱（allow_media_policy）：目录里原有的文件要原样在，多出一份追加策略；vendor 自带时接在后面；没有目录不停机
static void test_extractor_policy(void) {
    static const char D[] = NEWROOT "/vendor/etc/seccomp_policy", ADD[] = "memfd_create: 1\nftruncate: 1\nfcntl: 1\n", ADD2[] = "sysinfo: 1\nrecvfrom: 1\nsetsockopt: 1\n";
    static char a[64 * 1024], b[64 * 1024];
    char p[256], c2[256], ext[256];
    puts("== media.extractor 的沙箱");
    snprintf(p, sizeof p, "%s/mediaextractor.policy", D);
    snprintf(c2, sizeof c2, "%s/android.hardware.media.c2@1.2-default-seccomp_policy", D);
    snprintf(ext, sizeof ext, "%s/codec2.vendor.ext.policy", D);
    ssize_t n = slurp(c2, a, sizeof a);
    CHECK(n > 0 && access(p, F_OK) < 0, "起点：真实的 vendor 里只有 c2 的策略（%zd 字节）", n);
    allow_media_policy();
    CHECK(slurp(c2, b, sizeof b) == n && !memcmp(a, b, n), "c2 的策略原样还在");
    struct stat st;
    CHECK(slurp(p, b, sizeof b) > 0 && strstr(b, ADD) && !stat(p, &st) && (st.st_mode & 0777) == 0644, "多了一份，别的用户读得到");
    CHECK(slurp(ext, b, sizeof b) > 0 && strstr(b, ADD2) && !stat(ext, &st) && (st.st_mode & 0777) == 0644, "解码服务的追加策略也有");
    for (const char *s = ADD2; *s; s = strchr(s, '\n') + 1) {
        char name[32];
        snprintf(name, sizeof name, "\n%.*s", (int)(strchr(s, ':') + 1 - s), s);
        CHECK(!strstr(a, name), "自带的策略里没有 %s", name + 1);
    }
    CHECK(!umount2(D, MNT_DETACH) && access(p, F_OK) < 0 && access(ext, F_OK) < 0, "镜像本身没改");
    CHECK(!write_policy(p, "ioctl: 1", 8), "造一份 vendor 自带的（末尾没有换行）");
    CHECK(!write_policy(ext, "socket: 1\n", 10), "解码服务的也造一份自带的");
    allow_media_policy();
    CHECK(slurp(p, b, sizeof b) > 0 && !strncmp(b, "ioctl: 1\n", 9) && strstr(b, ADD) && !strstr(b, ADD2), "接在自带的后面");
    CHECK(slurp(ext, b, sizeof b) > 0 && !strncmp(b, "socket: 1\n", 10) && strstr(b, ADD2) && !strstr(b, ADD), "解码服务的也是");
    umount2(D, MNT_DETACH);
    CHECK(!rename(D, NEWROOT "/vendor/etc/seccomp_gone"), "把目录挪开");
    allow_media_policy();
    CHECK(access(D, F_OK) < 0, "没有这个目录：不停机，也不新建");
    CHECK(!rename(NEWROOT "/vendor/etc/seccomp_gone", D) && !unlink(p) && !unlink(ext), "放回原样，同一个目录能再跑一遍");
}

// ---- GPU 直通 ----

static void put(const char *path, const char *text) {
    FILE *f = fopen(path, "w");
    if (!f || fputs(text, f) < 0) { perror(path); exit(2); }
    fclose(f);
}

static int fake_ioctl(int fd, unsigned long cmd, void *arg) {
    char how[32] = "";
    int f = open("/mnt/gpu-fake", O_RDONLY);
    (void)fd;
    if (f >= 0) { if (read(f, how, sizeof how - 1) < 0) how[0] = 0; close(f); }
    if (!strcmp(how, "hang")) for (;;) pause();
    if (!strcmp(how, "crash")) abort();
    if (cmd == IOCTL_KGSL_DEVICE_GETPROPERTY) {
        struct kgsl_device_getproperty *g = arg;
        if (g->type != KGSL_PROP_DEVICE_INFO || g->sizebytes != sizeof(struct kgsl_devinfo)) { errno = EINVAL; return -1; }
        if (!strcmp(how, "noprop")) { errno = ENOTTY; return -1; }
        if (strcmp(how, "nochip")) ((struct kgsl_devinfo *)g->value)->chip_id = 0x44050001;
        return 0;
    }
    if (cmd == VMBUF_GET) {
        errno = !strcmp(how, "deaf") ? EIO : ENOENT;
        return -1;
    }
    errno = ENOTTY;
    return -1;
}

// 在子进程里跑（失败会「关机」= 退出 77），收它打的字
static int gpu_run(void (*fn)(void), char *out, size_t cap) {
    int p[2], st;
    if (pipe(p)) exit(2);
    fflush(stdout);
    pid_t pid = fork();
    if (!pid) {
        dup2(p[1], 1);
        close(p[0]);
        close(p[1]);
        fn();
        fflush(stdout);
        _exit(0);
    }
    close(p[1]);
    size_t n = 0;
    ssize_t r;
    while (n < cap - 1 && (r = read(p[0], out + n, cap - 1 - n)) > 0) n += r;
    out[n] = 0;
    close(p[0]);
    waitpid(pid, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : -WTERMSIG(st);
}

static void do_check(void) { printf("ret=%d\n", gpu_check()); }
static void do_install(void) { gpu_install(GPU_TURNIP); }
static void do_adreno(void) { gpu_install(GPU_ADRENO); }
static void do_look(void) { gpu_look_rc(); }
static void do_selftest(void) { gpu_selftest(); printf("继续\n"); }
static void do_kcheck(void) { kernel_check(); printf("继续\n"); }

static void cdev(const char *path) {
    unlink(path);
    if (mknod(path, S_IFCHR | 0600, makedev(1, 3)) < 0) { perror(path); exit(2); }
}

static void test_run_limited(void) {
    char out[64], *envp[] = {"A=b", NULL};
    char *ok[] = {"/bin/sh", "-c", "echo hi $A; exit 3", NULL}, *sig[] = {"/bin/sh", "-c", "kill -9 $$", NULL};
    char *slow[] = {"/bin/sh", "-c", "trap '' TERM INT; echo start; while :; do sleep 1; done", NULL};
    char *flood[] = {"/bin/sh", "-c", "while :; do echo xxxxxxxxxxxxxxxxxxxxxxxx; done", NULL};
    char *orphan[] = {"/bin/sh", "-c", "sleep 30 & echo bye", NULL}, *none[] = {"/no/such", NULL};
    puts("== run_limited");
    int st = run_limited(ok, envp, NULL, 5000, out, sizeof out);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 3 && !strcmp(out, "hi b\n"), "st=%#x out=%s", st, out);
    st = run_limited(sig, envp, NULL, 5000, NULL, 0);
    CHECK(st >= 0 && WIFSIGNALED(st) && WTERMSIG(st) == 9, "st=%#x", st);
    long t = now_ms();
    CHECK(run_limited(slow, envp, NULL, 300, out, sizeof out) == -2 && !strcmp(out, "start\n") && now_ms() - t < 3000, "到时间没杀掉：%s", out);
    t = now_ms();
    CHECK(run_limited(flood, envp, NULL, 300, out, sizeof out) == -2 && strlen(out) == sizeof out - 1 && now_ms() - t < 3000, "一直输出的没杀掉");
    t = now_ms();
    st = run_limited(orphan, envp, NULL, 5000, out, sizeof out);
    CHECK(st == 0 && !strcmp(out, "bye\n") && now_ms() - t < 3000, "孤儿进程握着管道：st=%#x", st);
    st = run_limited(none, envp, NULL, 5000, NULL, 0);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 127, "st=%#x", st);
    st = run_limited(ok, envp, "/no/such/root", 5000, NULL, 0);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 127, "st=%#x", st);
}

// init.rc 末尾那段「开完机看一眼是不是全黑」（gpu_look_rc）：照 init 的规则取出来，用假的 screencap、dumpsys 真跑一遍，看它往 /dev/kgsl-3d0 说什么
#define FAKE "/mnt/fakebin"
static void look(const char *cmd, const char *name, const char *shots, const char *power, const char *policy, const char *want) {
    char env[600], got[200] = "";
    put("/mnt/look-n", "0\n");
    put("/dev/kgsl-3d0", "");
    snprintf(env, sizeof env, "PATH=" FAKE ":/usr/bin:/bin SHOTS=\"%s\" POWER=%s POLICY=\"%s\"; export PATH SHOTS POWER POLICY", shots, power, policy);
    char *sh;
    if (asprintf(&sh, "%s; %s", env, cmd) < 0) exit(2);
    CHECK(system(sh) == 0, "%s：脚本出错", name);
    free(sh);
    slurp("/dev/kgsl-3d0", got, sizeof got);
    CHECK(!strcmp(got, want), "%s：说了「%s」", name, got);
}

static void test_look(void) {
    static const char HEAD[] = "\nservice vm-gpulook /system/bin/sh -c \"";
    static const char TAIL[] = "\"\n    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:bpfloader:s0\n\non property:sys.boot_completed=1\n    start vm-gpulook\n";
    char *rc = slurp_root("/system/etc/init/hw/init.rc"), *p = strstr(rc, HEAD), cmd[2000];
    size_t n = 0;
    CHECK(p && count(rc, "vmadreno: screen black") == 1, "没接在 init.rc 后面：%s", rc);
    if (!p) return;
    // 执行命令时展开一遍，exec 一类的起进程时再展开一遍，所以那里面写 $$ 一定起不来（v183 到 v187 就是这样）；service 只展开一遍
    for (char *l = rc, *e; (e = strchr(l, '\n')); l = e + 1) {
        char *d = strstr(l, "$$");
        CHECK(strncmp(l, "    exec", 8) || !d || d > e, "展开两遍就不对了：%.*s", (int)(e - l < 90 ? e - l : 90), l);
    }
    for (p += sizeof HEAD - 1; *p && *p != '"' && n < sizeof cmd - 1; cmd[n++] = *p++) {  // 引号里的反斜杠不动；$$ 是 $，别的 $ 是错的
        if (*p != '$') continue;
        CHECK(p[1] == '$', "init 不认：%.20s", p);
        p++;
    }
    cmd[n] = 0;
    CHECK(!strcmp(p, TAIL), "后面几行不对：%s", p);
    free(rc);
    mkdir(FAKE, 0755);
    mknod("/dev/zero", S_IFCHR | 0666, makedev(1, 5));   // 这里的 /dev 是空的
    // 500×600。第 i 次看用 SHOTS 的第 i 个词（最后一个一直用）：black、top（只有最上面几行有东西）、dot（黑底上一个灰点）、white、color、clear（全是 0）、none（截不了）
    put(FAKE "/screencap", "#!/bin/sh\nread n </mnt/look-n; echo $((n+1)) >/mnt/look-n; i=$((n/2+1)); set -- $SHOTS; [ $i -le $# ] || i=$#; eval \"w=\\$$i\"\n"
        "px() { head -c $(($1*4)) /dev/zero | tr '\\000' 'A' | sed \"s/AAAA/$2/g\"; }\n"
        "[ $w = none ] && { echo 'Failed' >&2; exit 1; }\nhead -c 16 /dev/zero\n"
        "case $w in\nblack) px 300000 '\\x00\\x00\\x00\\xff';;\ntop) px 2000 'abc\\xff'; px 298000 '\\x00\\x00\\x00\\xff';;\n"
        "dot) px 200000 '\\x00\\x00\\x00\\xff'; px 1 '\\x20\\x20\\x20\\xff'; px 99999 '\\x00\\x00\\x00\\xff';;\n"
        "white) px 300000 '\\xff\\xff\\xff\\xff';;\ncolor) px 300000 '\\x10\\x80\\x00\\xff';;\nclear) head -c 1200000 /dev/zero;;\nesac\n");
    put(FAKE "/dumpsys", "#!/bin/sh\n[ \"$1\" = power ] && { echo \"  mWakefulness=$POWER\"; exit; }\n[ \"$1 $2\" = 'window policy' ] && printf '%b' \"$POLICY\"\n");
    put(FAKE "/sleep", "#!/bin/sh\n:\n");
    chmod(FAKE "/screencap", 0755); chmod(FAKE "/dumpsys", 0755); chmod(FAKE "/sleep", 0755);
    setenv("LC_ALL", "C", 1);
    static const char OPEN[] = "    showing=false\\n    secure=false\\n", PIN[] = "    showing=true\\n    occluded=false\\n    secure=true\\n", SWIPE[] = "    showing=true\\n    secure=false\\n";
    static const char BLACK[] = "vmadreno: screen black", OK[] = "vmadreno: screen ok";
    look(cmd, "一直黑", "black", "Awake", OPEN, BLACK);
    look(cmd, "只有最上面几行有东西（v182）", "top", "Awake", OPEN, BLACK);
    look(cmd, "连 A 都是 0", "clear", "Awake", OPEN, BLACK);
    look(cmd, "滑一下就开的锁屏也是黑的", "black", "Awake", SWIPE, BLACK);
    look(cmd, "先黑两次，后来有了", "black black color", "Awake", OPEN, OK);
    look(cmd, "黑底上一个灰点", "dot", "Awake", OPEN, OK);
    look(cmd, "全白", "white", "Awake", OPEN, OK);
    look(cmd, "平常的画面", "color", "Awake", OPEN, OK);
    look(cmd, "屏幕没点亮", "black", "Asleep", OPEN, "");
    look(cmd, "在输密码的锁屏上", "black", "Awake", PIN, "");
    look(cmd, "截不了屏", "none", "Awake", OPEN, "");
    look(cmd, "黑的中间截不了一次，重新数", "black black none black black color", "Awake", OPEN, OK);
    unlink("/dev/kgsl-3d0");
}

// gpu_check / gpu_install / gpu_selftest：每一种不通都要说对代码并且「关机」，通的要把驱动、节点、规则都放好
static void test_gpu(void) {
    static char out[8192];
    static const char DRV[] = GPU_DIR "/libvulkan_vm.so", HAL[] = NEWROOT "/vendor/lib64/hw/vulkan.ranchu.so", UE[] = NEWROOT "/vendor/etc/ueventd.rc";
    test_run_limited();
    puts("== GPU 直通");
    mkdir(GPU_DIR, 0755); mkdir(DEV_DIR, 0755); mkdir(DEV_DIR "/dma_heap", 0755);
    mkdir(NEWROOT "/dev", 0755); mkdir(NEWROOT "/vendor/lib64", 0755); mkdir(NEWROOT "/vendor/lib64/hw", 0755);
    unlink(DRV); unlink(DEV_DIR "/kgsl-3d0"); unlink(DEV_DIR "/vmbuf"); unlink(GPU_DIR "/gpu-hello"); unlink("/mnt/gpu-fake");
    unlink(CMDLINE_PATH);
    // 没要直通：什么都不看
    CHECK(gpu_run(do_check, out, sizeof out) == 0 && !strcmp(out, "ret=0\n"), "没要也动手了：%s", out);
    put(CMDLINE_PATH, "vm.gpu=std");
    CHECK(gpu_run(do_check, out, sizeof out) == 0 && !strcmp(out, "ret=0\n"), "%s", out);
    put(CMDLINE_PATH, "a=1 vm.gpu=turnip b=2");
#define FAILS(code) (gpu_run(do_check, out, sizeof out) == 77 && strstr(out, "vinit: VMGPU FAIL " code " ") && !strstr(out, "ret="))
    CHECK(FAILS("nodriver"), "%s", out);
    put(DRV, "turnip");
    CHECK(FAILS("nokgsl"), "%s", out);
    cdev(DEV_DIR "/kgsl-3d0");
    CHECK(FAILS("novmbuf"), "%s", out);
    cdev(DEV_DIR "/vmbuf");
    put("/mnt/gpu-fake", "noprop");
    CHECK(FAILS("getprop"), "%s", out);
    put("/mnt/gpu-fake", "nochip");
    CHECK(FAILS("getprop"), "%s", out);
    put("/mnt/gpu-fake", "deaf");
    CHECK(FAILS("vmbuf"), "%s", out);
    put("/mnt/gpu-fake", "crash");
    CHECK(FAILS("probe"), "%s", out);
    unlink("/mnt/gpu-fake");
    CHECK(!unlink(DEV_DIR "/kgsl-3d0") && !symlink("/no/such", DEV_DIR "/kgsl-3d0"), "造一个打不开的");
    CHECK(FAILS("nokgsl"), "%s", out);
    unlink(DEV_DIR "/kgsl-3d0");
    CHECK(!mkdir(DEV_DIR "/kgsl-3d0", 0755) && FAILS("open") && strstr(out, "errno="), "%s", out);  // 目录不能读写打开
    rmdir(DEV_DIR "/kgsl-3d0");
    cdev(DEV_DIR "/kgsl-3d0");
    CHECK(gpu_run(do_check, out, sizeof out) == 0 && strstr(out, "ret=1\n") && strstr(out, "chip=0x44050001"), "通的没过：%s", out);

    // 装：缺目标要关机说清楚
    unlink(HAL);
    put(UE, "/dev/ion                  0664   system     system");
    CHECK(gpu_run(do_install, out, sizeof out) == 77 && strstr(out, "VMGPU FAIL nohal "), "%s", out);
    umount2(UE, MNT_DETACH);
    CHECK(!rename(UE, NEWROOT "/vendor/etc/ue.away") && gpu_run(do_install, out, sizeof out) == 77 && strstr(out, "VMGPU FAIL install /vendor/etc/ueventd.rc"), "%s", out);
    CHECK(!rename(NEWROOT "/vendor/etc/ue.away", UE), "放回去");
    put(HAL, "ranchu");
    cdev(DEV_DIR "/dma_heap/system");
    unlink(NEWROOT "/dev/kgsl-3d0");
    mode_t um = umask(022);
    CHECK(gpu_run(do_install, out, sizeof out) == 0, "%s", out);
    umask(um);
    char *d = slurp_root("/vendor/lib64/hw/vulkan.ranchu.so"), *u = slurp_root("/vendor/etc/ueventd.rc"), *w = slurp_root("/system/etc/init/hw/init.rc");
    CHECK(!strcmp(d, "turnip"), "驱动没盖上：%s", d);
    CHECK(!strstr(w, "screen black"), "Turnip 用不着看是不是全黑");
    CHECK(!strncmp(u, "/dev/ion", 8) && count(u, "\n/dev/kgsl-3d0             0666   system     graphics\n") == 1 && count(u, "/dev/vmbuf  ") == 1, "规则没接上：%s", u);
    struct stat a, b, h;
    CHECK(!stat(NEWROOT "/dev/kgsl-3d0", &a) && !stat(NEWROOT "/dev/vmbuf", &b) && !stat(NEWROOT "/dev/dma_heap/system", &h), "节点不在");
    CHECK(S_ISCHR(a.st_mode) && (a.st_mode & 0777) == 0666 && (b.st_mode & 0777) == 0666 && (h.st_mode & 0777) == 0444 && a.st_rdev == makedev(1, 3), "节点的权限或编号不对");
    free(d); free(u); free(w);
    umount2(HAL, MNT_DETACH); umount2(UE, MNT_DETACH);
    d = slurp_root("/vendor/lib64/hw/vulkan.ranchu.so");
    CHECK(!strcmp(d, "ranchu"), "镜像本身被改了");
    free(d);

    static const char RCF[] = NEWROOT "/system/etc/init/hw/init.rc";
    // 手机自带的驱动：缺库要说缺哪个；目录照原样抄一份再加上我们的，盖回去，别的挂载和镜像都不动；Turnip 也在旁边
#define ADIR NEWROOT "/vendor/lib64/mediadrm"
    static const char *const LIBS[] = {"vulkan.ranchu.so", "mapper.qti.so", "vulkan.adreno.so", "libgsl.so", "vendor.qti.hardware.display.mapperextensions@1.1.so"};
    char lib[200];
    put(CMDLINE_PATH, "vm.gpu=adreno");
    CHECK(FAILS("alib") && strstr(out, "vulkan.ranchu.so"), "%s", out);
    mkdir(ADRENO_SRC, 0755);
    for (int i = 0; i < 5; i++) {
        snprintf(lib, sizeof lib, ADRENO_SRC "/%s", LIBS[i]);
        if (i == 3) CHECK(FAILS("alib") && strstr(out, "libgsl.so"), "%s", out);
        put(lib, LIBS[i]);
    }
    CHECK(gpu_run(do_check, out, sizeof out) == 0 && strstr(out, "ret=2\n"), "%s", out);
    mkdir(NEWROOT "/debug_ramdisk", 0755);
    CHECK(gpu_run(do_adreno, out, sizeof out) == 77 && strstr(out, "VMGPU FAIL adir none"), "%s", out);
    umount2(UE, MNT_DETACH);
    mkdir(ADIR, 0755); mkdir(ADIR "/sub", 0755); put(ADIR "/libdrmclearkeyplugin.so", "clearkey");
    put(NEWROOT "/vendor/lib64/hw/mapper.ranchu.so", "aidl");
    CHECK(gpu_run(do_adreno, out, sizeof out) == 77 && strstr(out, "VMGPU FAIL amapper mapper.ranchu.so"), "%s", out);
    unlink(NEWROOT "/vendor/lib64/hw/mapper.ranchu.so");
    CHECK(gpu_run(do_adreno, out, sizeof out) == 0 && strstr(out, "放在 /vendor/lib64/mediadrm（6 个文件）") && strstr(out, "包装驱动盖到 /vendor/lib64/hw/vulkan.ranchu.so"), "%s", out);
    test_look();
    umount2(RCF, MNT_DETACH);
    for (int on = 0; on < 2; on++) {   // vm.base=0：不看，init.rc 一个字不多
        put(CMDLINE_PATH, on ? "vm.gpu=adreno vm.base=1" : "vm.gpu=adreno vm.base=0");
        CHECK(gpu_run(do_look, out, sizeof out) == 0 && (w = slurp_root("/system/etc/init/hw/init.rc")) && !!strstr(w, "vm-gpulook") == on, "vm.base=%d：%s", on, out);
        free(w);
    }
    umount2(RCF, MNT_DETACH);
    put(CMDLINE_PATH, "vm.gpu=adreno");
    d = slurp_root("/vendor/lib64/hw/vulkan.ranchu.so");
    CHECK(!strcmp(d, "vulkan.ranchu.so"), "%s", d);
    free(d);
    d = slurp_root("/vendor/lib64/mediadrm/libdrmclearkeyplugin.so");
    CHECK(!strcmp(d, "clearkey"), "原来就有的没抄过来：%s", d);
    free(d);
    d = slurp_root("/vendor/lib64/mediadrm/libvulkan_vm.so");
    CHECK(!strcmp(d, "turnip"), "Turnip 没在旁边：%s", d);
    free(d);
    for (int i = 0; i < 5; i++) {
        snprintf(lib, sizeof lib, "/vendor/lib64/mediadrm/%s", LIBS[i]);
        d = slurp_root(lib);
        CHECK(!strcmp(d, LIBS[i]), "%s：%s", lib, d);
        free(d);
        snprintf(lib, sizeof lib, ADRENO_SRC "/%s", LIBS[i]);
        CHECK(access(lib, F_OK) < 0, "原来那份没删，占两份内存：%s", lib);
    }
    struct statvfs vfs;
    CHECK(!statvfs(ADIR, &vfs) && !(vfs.f_flag & ST_NOEXEC), "不许执行的话驱动映射不了");
    CHECK(access(NEWROOT "/debug_ramdisk/adreno", F_OK) < 0, "借用的挂载点没收");
    umount2(HAL, MNT_DETACH); umount2(UE, MNT_DETACH); umount2(ADIR, MNT_DETACH);
    CHECK(access(ADIR "/vulkan.adreno.so", F_OK) < 0 && !access(ADIR "/libdrmclearkeyplugin.so", F_OK), "镜像本身被改了");
    unlink(ADIR "/libdrmclearkeyplugin.so"); rmdir(ADIR "/sub"); rmdir(ADIR);
    put(DRV, "turnip");

    // ANGLE：安卓 15 起的加载器只在 system 里找它。system 里有、或者系统是 14，什么都不动；没有就用 vendor 那份顶上 emulation 的名字；vendor 也没有要说清楚
    static const char RC[] = NEWROOT "/vendor/etc/init/hw/init.ranchu.rc", PROP[] = NEWROOT "/system/build.prop", SYS[] = NEWROOT "/system/lib64/libEGL_angle.so";
    static const char *const EGL[] = {"libEGL", "libGLESv1_CM", "libGLESv2"};
    static const char WANT[] = "on early-init\n    setprop ro.hardware.egl ${ro.boot.hardwareegl:-emulation}\n    setprop debug.hwui.renderer x\n";
    char from[128], to[128];
    mkdir(NEWROOT "/system/lib64", 0755); mkdir(NEWROOT "/vendor/lib64/egl", 0755); mkdir(NEWROOT "/vendor/etc/init", 0755); mkdir(NEWROOT "/vendor/etc/init/hw", 0755);
    int had = !rename(RC, NEWROOT "/vendor/etc/init/hw/rc.away"), hadp = !rename(PROP, NEWROOT "/system/prop.away");
    put(RC, WANT);
    for (int i = 0; i < 3; i++) {
        snprintf(from, sizeof from, NEWROOT "/vendor/lib64/egl/%s_angle.so", EGL[i]); put(from, EGL[i]);
        snprintf(to, sizeof to, NEWROOT "/vendor/lib64/egl/%s_emulation.so", EGL[i]); put(to, "emu");
    }
    for (int k = 0; k < 4; k++) {  // 14 没有；16 有；16 没有；16 没有、vendor 缺一个
        put(PROP, k ? "ro.build.version.sdk=36\n" : "ro.build.version.sdk=34\n");
        if (k == 1) put(SYS, "sys"); else unlink(SYS);
        if (k == 3) unlink(from);
        int r = gpu_run(do_install, out, sizeof out);
        CHECK(k == 3 ? r == 77 && strstr(out, "VMGPU FAIL noangle /vendor/lib64/egl/libGLESv2_angle.so") : r == 0, "%d：%s", k, out);
        u = slurp_root("/vendor/etc/init/hw/init.ranchu.rc");
        CHECK(!strcmp(u, k == 2 ? "on early-init\n    setprop ro.hardware.egl emulation\n    setprop debug.hwui.renderer x\n" : WANT), "%d：%s", k, u);
        free(u);
        for (int i = 0; i < 3; i++) {
            snprintf(to, sizeof to, "/vendor/lib64/egl/%s_emulation.so", EGL[i]);
            d = slurp_root(to);
            if (k < 3) CHECK(!strcmp(d, k == 2 ? EGL[i] : "emu"), "%d：%s 是 %s", k, to, d);
            free(d);
            snprintf(to, sizeof to, NEWROOT "/vendor/lib64/egl/%s_emulation.so", EGL[i]);
            umount2(to, MNT_DETACH);
        }
        umount2(RC, MNT_DETACH); umount2(HAL, MNT_DETACH); umount2(UE, MNT_DETACH);
    }
    unlink(RC); unlink(PROP);
    if (had) CHECK(!rename(NEWROOT "/vendor/etc/init/hw/rc.away", RC), "放回去");
    if (hadp) CHECK(!rename(NEWROOT "/system/prop.away", PROP), "放回去");

    // 自检：没要就不跑；1 接着开机；only 关机，每一处不成都说原因、照样走到关机，不会停住
    put(CMDLINE_PATH, "vm.gpu=turnip");
    CHECK(gpu_run(do_selftest, out, sizeof out) == 0 && !strcmp(out, "继续\n"), "%s", out);
    put(CMDLINE_PATH, "vm.gpu.selftest=1");
    CHECK(gpu_run(do_selftest, out, sizeof out) == 0 && strstr(out, "gpu-selftest exit 127") && strstr(out, "继续\n"), "%s", out);
    put(CMDLINE_PATH, "vm.gpu.selftest=only vm.disks=system,vendor");
    CHECK(gpu_run(do_selftest, out, sizeof out) == 77 && strstr(out, "gpu-hello 没带来") && strstr(out, "gpu-selftest 完，关机"), "%s", out);
    put(GPU_DIR "/gpu-hello", "x");
    unlink(DEV_DIR "/ubda");
    CHECK(gpu_run(do_selftest, out, sizeof out) == 77 && strstr(out, "gpu-hello 没跑：打开 /mnt/gpu-dev/ubda") && strstr(out, "关机"), "%s", out);
    static char junk[4097];
    memset(junk, 'x', sizeof junk - 1);
    put(DEV_DIR "/ubda", junk);
    CHECK(gpu_run(do_selftest, out, sizeof out) == 77 && strstr(out, "不是 ext4、erofs 或 f2fs"), "%s", out);
    memcpy(junk + 1080, "\x53\xef", 2);
    put(DEV_DIR "/ubda", junk);
    CHECK(gpu_run(do_selftest, out, sizeof out) == 77 && strstr(out, "gpu-hello 没跑：挂载 system 失败"), "%s", out);

    // 计数文件：一行行带前缀打出来，空行不要；没有这个文件就不打
    put("/mnt/gpu-proc", "gate=on\n\nopens=3\n");
    fflush(stdout);
    puts("（下面两行应当是 kgslpt: gate=on、kgslpt: opens=3）");
    gpu_dump("/mnt/gpu-proc", "kgslpt");
    gpu_dump("/mnt/no-such", "x");
    unlink(CMDLINE_PATH);
}

// kernel_check：只有 only 才跑；跑完、崩了、没带来都要说清楚并且关机，绝不能往下开机；别的命令行什么都不做
static void test_kcheck(void) {
    static const char *const no[] = {"", "vm.kcheck", "vm.kcheck=1", "vm.kcheck=only2", "xvm.kcheck=only", "vm.disks=system,vendor vm.gpu=std"};
    char out[4096];
    puts("== 内核能力自测");
    unlink(CMDLINE_PATH);
    CHECK(gpu_run(do_kcheck, out, sizeof out) == 0 && !strcmp(out, "继续\n"), "没有命令行：%s", out);
    for (size_t i = 0; i < sizeof no / sizeof no[0]; i++) {
        put(CMDLINE_PATH, no[i]);
        CHECK(gpu_run(do_kcheck, out, sizeof out) == 0 && !strcmp(out, "继续\n"), "「%s」不该跑：%s", no[i], out);
    }
    put(CMDLINE_PATH, "mem=1024M vm.kcheck=only con=null");
    unlink(KCHECK);
    CHECK(gpu_run(do_kcheck, out, sizeof out) == 77 && strstr(out, "vinit: kcheck exit 127\n") && strstr(out, "vinit: kcheck 完，关机\n") && !strstr(out, "继续"), "%s", out);
    put(KCHECK, "#!/bin/sh\necho \"KC begin api=$1 n=$#\"; [ -d /sys/kernel ] && echo sys\n");
    chmod(KCHECK, 0755);
    CHECK(gpu_run(do_kcheck, out, sizeof out) == 77 && strstr(out, "vinit: kcheck 开始\n") && strstr(out, "KC begin api=0 n=1\nsys\nvinit: kcheck exit 0\n") && !strstr(out, "挂 /sys 失败"), "%s", out);
    put(KCHECK, "#!/bin/sh\necho KC run a.b; kill -SEGV $$\n");
    CHECK(gpu_run(do_kcheck, out, sizeof out) == 77 && strstr(out, "KC run a.b\nvinit: kcheck signal 11\n") && strstr(out, "关机"), "%s", out);
    unlink(KCHECK);
    unlink(CMDLINE_PATH);
}

// 改 hwc3（hwc_patch：刷新率六条、GPU 直通的栅栏七条、跟着手机的 vsync 六条、厂商系统的亮度两条、主机合成）：假根里放镜像里真的 hwc3 和 hwc3.rc。认不出、缺东西都要原样不动、不留挂载点；
// 打上以后只差要的那几条指令，权限、属主不变，能执行。反汇编由 vintf-test.sh 接着查
static char *slurp_bin(const char *path, size_t *n) {
    FILE *f = fopen(path, "rb");
    if (!f) { *n = 0; return NULL; }
    char *b = malloc(1 << 20);
    *n = fread(b, 1, 1 << 20, f);
    fclose(f);
    return b;
}

static int fps_mounts0;  // 前面几个测试留下的绑定
static int fps_mounts(void) {  // 多了几个挂载点
    FILE *f = fopen("/proc/self/mountinfo", "r");
    char line[4096];
    int n = 0;
    while (f && fgets(line, sizeof line, f)) n++;
    if (f) fclose(f);
    return n - fps_mounts0;
}

static void put_bin(const char *path, const void *d, size_t n) {
    FILE *f = fopen(path, "wb");
    if (!f || fwrite(d, 1, n, f) != n) { perror(path); exit(2); }
    fclose(f);
}

// 假的内核：1 = 会算下一次 vsync，0 = 老内核（不认识这个 prctl），2 = 答了个过去的时刻
static int fake_vsync;
static unsigned long fake_vsync_period;
static long fake_next_vsync(long last, unsigned long period) {
    fake_vsync_period = period;
    if (!fake_vsync) { errno = EINVAL; return -1; }
    return fake_vsync == 2 ? last : last + (long)period;
}

static char hwc_out[600];
static int hwc_go(int gpu) {  // 跑一次，把它说的话收进 hwc_out
    fflush(stdout);
    int keep = dup(1), f = open(NEWROOT "/hwc.out", O_RDWR | O_CREAT | O_TRUNC, 0600);
    dup2(f, 1);
    int r = hwc_patch(gpu);
    fflush(stdout);
    dup2(keep, 1);
    close(keep);
    ssize_t k = pread(f, hwc_out, sizeof hwc_out - 1, 0);
    hwc_out[k > 0 ? k : 0] = 0;
    close(f);
    unlink(NEWROOT "/hwc.out");
    return r;
}

static void test_hwc(const char *outdir) {
    printf("== 改 hwc3：刷新率、GPU 直通的栅栏、vsync、厂商系统的亮度（NEWROOT=%s）\n", NEWROOT);
    static const char BIN[] = NEWROOT HWC_BIN, RC[] = NEWROOT HWC_RC;
    static const struct { const char *in, *hex; } SHA[] = {
        {"", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"},
        {"abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"},
        {"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq", "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"},
    };
    for (size_t i = 0; i < sizeof SHA / sizeof SHA[0]; i++) {
        unsigned char h[32];
        char hex[65];
        sha256((const unsigned char *)SHA[i].in, strlen(SHA[i].in), h);
        for (int k = 0; k < 32; k++) sprintf(hex + 2 * k, "%02x", h[k]);
        CHECK(!strcmp(hex, SHA[i].hex), "SHA-256(%s) = %s", SHA[i].in, hex);
    }
    fps_mounts0 = fps_mounts();
    size_t n, rn, m;
    char *bin = slurp_bin(BIN, &n), *rc = slurp_bin(RC, &rn);
    CHECK(n == HWC_SIZE && rn > 100, "镜像里的 hwc3 大小 %zu", n);
    CHECK(chown(BIN, 0, 2000) == 0 && chmod(BIN, 0755) == 0, "chown");
    mkdir(NEWROOT "/debug_ramdisk", 0755);
#define CMD(s) put_bin(CMDLINE_PATH, s, strlen(s))
#define SAME(what) do { \
        char *b = slurp_bin(BIN, &m); CHECK(m == n && !memcmp(b, bin, n), "%s：hwc3 不该变", what); free(b); \
        CHECK(fps_mounts() == 0 && access(NEWROOT "/debug_ramdisk/fps", F_OK) < 0, "%s：留下了东西", what); } while (0)
    unlink(CMDLINE_PATH);
    CHECK(hwc_go(0) == 0, "没有参数"); SAME("没有参数");
    static const char *const OFF[] = {"vm.fps.modes=0", "vm.fps.modes", "vm.fps.modes=", "vm.fps.modes=11", "xvm.fps.modes=1",
                                      "vm.vsync=0", "vm.vsync", "vm.vsync=", "vm.vsync=11", "xvm.vsync=1",
                                      "vm.hwc.compose=0", "vm.hwc.compose", "vm.hwc.compose=", "vm.hwc.compose=11", "xvm.hwc.compose=1",
                                      "vm.hwc.fence=1", "vm.hwc.video=1", "vm.hwc.video=1 vm.hwc.compose=0",  // 一个要直通也要主机合成，一个要主机合成
                                      "vm.hwc.bright=1", "vm.hwc.bright", "vm.hwc.bright=0"};  // 原版安卓：亮度怎么写都不打
    fake_vsync = 1;
    for (size_t i = 0; i < sizeof OFF / sizeof OFF[0]; i++) { CMD(OFF[i]); CHECK(hwc_go(0) == 0 && !hwc_out[0], "%s：%s", OFF[i], hwc_out); SAME(OFF[i]); }
    // 厂商系统：vm.hwc.bright=0 才不打，别的写法、别的参数一律照打（下面「只有亮度」里查）
    rom_on = 1;
    static const char *const BRIGHT_OFF[] = {"vm.hwc.bright=0", "a=1 vm.hwc.bright=0 b=2\n", "vm.fps.modes=0 vm.hwc.bright=0"};
    for (size_t i = 0; i < sizeof BRIGHT_OFF / sizeof BRIGHT_OFF[0]; i++) {
        CMD(BRIGHT_OFF[i]);
        CHECK(hwc_go(0) == 0 && !hwc_out[0], "%s：%s", BRIGHT_OFF[i], hwc_out);
        SAME(BRIGHT_OFF[i]);
    }
    rom_on = 0;
    // 要跟着手机的 vsync，可是内核不会：说一声，不改；别的照改（下面「真的打」里查）
    CMD("vm.vsync=1");
    for (fake_vsync = 0; fake_vsync <= 2; fake_vsync += 2) {
        CHECK(hwc_go(0) == 0 && !strcmp(hwc_out, "vinit: vsync patch skipped (kernel)\n") && fake_vsync_period == 16666667, "%s", hwc_out);
        SAME("老内核");
    }
    fake_vsync = 1;
    CMD("a=1 vm.fps.modes=1 b=2\n");

    // 不认识的文件：多一个字节、少一个字节、改一个字节、空文件、没有
    char *bad = malloc(n + 1);
    memcpy(bad, bin, n);
    bad[n] = 0;
    static const char *const BAD[] = {"多一个字节", "少一个字节", "改一个字节", "空文件"};
    for (int i = 0; i < 4; i++) {
        bad[n / 2] = bin[n / 2] ^ (i == 2);
        size_t len = i == 0 ? n + 1 : i == 1 ? n - 1 : i == 2 ? n : 0;
        put_bin(BIN, bad, len);
        CHECK(hwc_go(0) == 0, "%s", BAD[i]);
        char *b = slurp_bin(BIN, &m);
        CHECK(m == len && !memcmp(b, bad, len) && fps_mounts() == 0, "%s：文件变了", BAD[i]);
        free(b);
        CHECK(count(hwc_out, "vinit: fps patch skipped (") == 1 && !strstr(hwc_out, "fence"), "%s", hwc_out);
        CHECK(hwc_go(1) == 0 && count(hwc_out, "vinit: fps patch skipped (") == 1 && count(hwc_out, "vinit: hwc3 fence patch skipped (") == 1, "%s", hwc_out);
        CMD("vm.vsync=1");
        CHECK(hwc_go(0) == 0 && count(hwc_out, "patch skipped (") == 1 && count(hwc_out, "vinit: vsync patch skipped (") == 1, "%s", hwc_out);
        rom_on = 1;
        unlink(CMDLINE_PATH);
        CHECK(hwc_go(0) == 0 && count(hwc_out, "patch skipped (") == 1 && count(hwc_out, "vinit: brightness patch skipped (unknown hwc3, ") == 1, "%s", hwc_out);
        CMD("vm.fps.modes=1 vm.vsync=1");
        CHECK(hwc_go(1) == 0 && count(hwc_out, "patch skipped (unknown hwc3, ") == 4 && count(hwc_out, "vinit: brightness patch skipped (") == 1, "%s", hwc_out);
        rom_on = 0;
        CMD("vm.hwc.compose=1");
        CHECK(hwc_go(0) == 0 && count(hwc_out, "\n") == 1 && count(hwc_out, "vinit: compose patch skipped (unknown hwc3, ") == 1, "%s", hwc_out);
        b = slurp_bin(BIN, &m);
        CHECK(m == len && !memcmp(b, bad, len) && fps_mounts() == 0, "%s：文件变了", BAD[i]);
        free(b);
        CMD("a=1 vm.fps.modes=1 b=2\n");
    }
    free(bad);
    unlink(BIN);
    CHECK(hwc_go(0) == 0 && access(BIN, F_OK) < 0, "没有 hwc3");
    // 厂商系统只要亮度、又打不上的：每次都说一声，文件原样，不留挂载点
#define BRIGHT_SKIP(what, reason) do { rom_on = 1; unlink(CMDLINE_PATH); \
        CHECK(hwc_go(0) == 0 && !strncmp(hwc_out, "vinit: brightness patch skipped (" reason, strlen("vinit: brightness patch skipped (" reason)) && count(hwc_out, "\n") == 1, "%s：%s", what, hwc_out); \
        rom_on = 0; CMD("a=1 vm.fps.modes=1 b=2\n"); } while (0)
    BRIGHT_SKIP("没有 hwc3", "nohwc)");
    CHECK(access(BIN, F_OK) < 0 && fps_mounts() == 0, "没有 hwc3：留下了东西");
    put_bin(BIN, bin, n);
    CHECK(chown(BIN, 0, 2000) == 0 && chmod(BIN, 0755) == 0, "chown");

    // rc 不是想的那样：没有、服务名不同、已经写了 seclabel
    unlink(RC);
    CHECK(hwc_go(0) == 0, "没有 rc"); SAME("没有 rc");
    BRIGHT_SKIP("没有 rc", "hwc3.rc)"); SAME("只有亮度，没有 rc");
    static const char *const RCS[] = {"service vendor.hwcomposer-4 " HWC_BIN "\n    user system\n",
        "service vendor.hwcomposer-3 " HWC_BIN " --x\n", "# service vendor.hwcomposer-3 " HWC_BIN "\n",
        "service vendor.hwcomposer-3 " HWC_BIN "\n    seclabel u:r:su:s0\n"};
    for (size_t i = 0; i < sizeof RCS / sizeof RCS[0]; i++) { put_bin(RC, RCS[i], strlen(RCS[i])); CHECK(hwc_go(0) == 0, "rc：%s", RCS[i]); SAME(RCS[i]); BRIGHT_SKIP(RCS[i], "hwc3.rc)"); SAME(RCS[i]); }
    put_bin(RC, rc, rn);
    // 副本没处放
    CHECK(rename(NEWROOT "/debug_ramdisk", NEWROOT "/debug_ramdisk.away") == 0, "rename");
    CHECK(hwc_go(0) == 0, "没有 debug_ramdisk"); SAME("没有 debug_ramdisk");
    BRIGHT_SKIP("没有 debug_ramdisk", "tmpfs errno "); SAME("只有亮度，没有 debug_ramdisk");
#undef BRIGHT_SKIP
    CHECK(rename(NEWROOT "/debug_ramdisk.away", NEWROOT "/debug_ramdisk") == 0, "rename");

    // 真的打，七种组合，再加一种「都要，可是内核不会算 vsync」。debug_ramdisk 照开机时的样子挂 noexec 的 tmpfs，完了要卸得掉（第二阶段 init 会卸）
    // 然后厂商系统：同样八种都多出亮度（9–16），只有亮度（17）和 vm.hwc.bright 的几种不算数的写法（18 起）
    static const char *const BRIGHT_ON[] = {NULL, "vm.hwc.bright=1", "vm.hwc.bright=", "vm.hwc.bright=00", "xvm.hwc.bright=0", "vm.hwc.bright", "vm.hwc.bright=0000000000", "vm.fps.modes=0 vm.vsync=0"};
    const int alone = sizeof BRIGHT_ON / sizeof BRIGHT_ON[0];
    for (int run = 1; run <= 16 + alone; run++) {
        int bright = run > 8, set = run > 16 ? 0 : bright ? run - 8 : run;
        int fps = set & 1 || set == 8, gpu = set >> 1 & 1 || set == 8, vsync = set >> 2 & 1, old = set == 8;
        rom_on = bright;
        if (fps || vsync || old) CMD(!vsync && !old ? "a=1 vm.fps.modes=1 b=2\n" : fps ? "a=1 vm.vsync=1 vm.fps.modes=1 b=2\n" : "vm.vsync=1\n");
        else if (run > 17) CMD(BRIGHT_ON[run - 17]);
        else unlink(CMDLINE_PATH);
        fake_vsync = !old;
        CHECK(mount("tmpfs", NEWROOT "/debug_ramdisk", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, NULL) == 0, "mount");
        CHECK(hwc_go(gpu) == 1, "应当打上：%s", hwc_out);
        CHECK(count(hwc_out, "vinit: fps patch ok\n") == fps && count(hwc_out, "vinit: hwc3 fence patch ok\n") == gpu &&
              count(hwc_out, "vinit: brightness patch ok\n") == bright && count(hwc_out, "patch ok\n") == fps + gpu + vsync + bright &&
              count(hwc_out, "vinit: vsync patch ok\n") == vsync && count(hwc_out, "skipped") == old && count(hwc_out, "vinit: vsync patch skipped (kernel)\n") == old, "%s", hwc_out);
        CHECK(umount2(NEWROOT "/debug_ramdisk", 0) == 0, "debug_ramdisk 卸不掉（errno %d）", errno);
        char *b = slurp_bin(BIN, &m), *r2 = slurp_root(HWC_RC);
        int words = 0;
        for (size_t i = 0; m == n && i < n; i += 4) words += memcmp(b + i, bin + i, 4) != 0;
        const int need = 6 * fps + 7 * gpu + 6 * vsync + 2 * bright;
        CHECK(m == n && words == need, "应当差 %d 条指令，差了 %d", need, words);
        for (size_t i = 0; fps && i < sizeof HWC_FPS / sizeof HWC_FPS[0]; i++) CHECK(!memcmp(b + HWC_FPS[i].off, &HWC_FPS[i].to, 4), "%#x", HWC_FPS[i].off);
        for (size_t i = 0; gpu && i < sizeof HWC_FENCE / sizeof HWC_FENCE[0]; i++) CHECK(!memcmp(b + HWC_FENCE[i].off, &HWC_FENCE[i].to, 4), "%#x", HWC_FENCE[i].off);
        for (size_t i = 0; vsync && i < sizeof HWC_VSYNC / sizeof HWC_VSYNC[0]; i++) CHECK(!memcmp(b + HWC_VSYNC[i].off, &HWC_VSYNC[i].to, 4), "%#x", HWC_VSYNC[i].off);
        // 照抄一份，不看 vinit.c 里的表：mov w0, #0；b 0x2e60c
        if (bright) CHECK(!memcmp(b + 0x2e60c, "\x00\x00\x80\x52", 4) && !memcmp(b + 0x2e5cc, "\x10\x00\x00\x14", 4), "亮度那两条不对");
        for (size_t i = 0; bright && i < sizeof HWC_BRIGHT / sizeof HWC_BRIGHT[0]; i++) CHECK(!memcmp(b + HWC_BRIGHT[i].off, &HWC_BRIGHT[i].to, 4), "%#x", HWC_BRIGHT[i].off);
        struct stat st;
        struct statvfs vf;
        CHECK(stat(BIN, &st) == 0 && (st.st_mode & 07777) == 0755 && st.st_uid == 0 && st.st_gid == 2000, "权限 %o %d:%d", st.st_mode, st.st_uid, st.st_gid);
        CHECK(statvfs(BIN, &vf) == 0 && !(vf.f_flag & (ST_NOEXEC | ST_NOSUID)), "挂载点不能是 noexec / nosuid");
        CHECK(stat(RC, &st) == 0 && (st.st_mode & 07777) == 0644, "rc 的权限 %o", st.st_mode);  // init 不读组和别人可写的 rc
        CHECK(count(r2, "service vendor.hwcomposer-3 " HWC_BIN "\n    seclabel u:r:hal_graphics_composer_default:s0\n    class hal animation\n") == 1 &&
              count(r2, "\non early-init\n    restorecon " HWC_BIN "\n") == 1 && count(r2, "service ") == 1 && strlen(r2) > rn, "rc：%s", r2);
        static const char *const NAME[] = {"hwc3.fps", "hwc3.fence", "hwc3.both", "hwc3.vsync", NULL, NULL, "hwc3.all", NULL};
        if (run <= 8 && NAME[set - 1]) save(outdir, NAME[set - 1], b, m);
        if (run == 15 || run == 17) save(outdir, run == 15 ? "hwc3.rom" : "hwc3.bright", b, m);  // 四组都有的；只有亮度的
        save(outdir, "hwc3.patched.rc", r2, strlen(r2));
        // 已经打过的不再认识，也不会叠一层
        int mounts = fps_mounts();
        CHECK(mounts == 2, "挂载点 %d 个", mounts);
        CHECK(hwc_go(gpu) == 0 && fps_mounts() == mounts, "重复打");
        CHECK(count(hwc_out, "vinit: brightness patch skipped (") == bright, "重复打：%s", hwc_out);
        umount2(BIN, 0);
        umount2(RC, 0);
        unlink(CMDLINE_PATH);
        SAME("卸掉以后");
        free(b); free(r2);
    }
    // 主机合成：自己一个、和别的全部一起（叠着改的那一条由 from 对上，对不上 hwc_patch 会说 word）、直通但内核不会交栅栏、直通但没要交栅栏、没有直通、加上视频（全部里也有它）
    const int compose = sizeof HWC_COMPOSE / sizeof HWC_COMPOSE[0], pass = sizeof HWC_PASS / sizeof HWC_PASS[0], video = sizeof HWC_VIDEO / sizeof HWC_VIDEO[0];
    static const char PROP[] = "debug.sf.treat_170m_as_sRGB=1\n";
    fake_vsync = 1;
    for (int every = 0; every < 6; every++) {
        static const char *const ARG[] = {"a=1 vm.hwc.compose=1\n", "vm.fps.modes=1 vm.hwc.compose=1 vm.vsync=1 vm.hwc.fence=1 vm.hwc.video=1",
            "vm.hwc.fence=1 vm.hwc.compose=1", "vm.hwc.fence=0 vm.hwc.compose=1 vm.hwc.video=0", "vm.hwc.fence=1 vm.hwc.compose=1", "vm.hwc.video=1 vm.hwc.compose=1"};
        static const int LINES[] = {1, 7, 3, 2, 1, 2};
        const int more[] = {0, 21 + pass - 1 + video - 1, 7, 7, 0, video - 1};
        rom_on = every == 1;
        fake_fence = every == 2 ? -1 : 0;
        CMD(ARG[every]);
        const int on = every == 1 || every == 5;
        char pb[64] = "a=b\n";
        size_t pn = video_prop(pb, sizeof pb, 4);
        CHECK(pn == (on ? 4 + sizeof PROP - 1 : 4) && !strncmp(pb, "a=b\n", 4) && !strcmp(pb + 4, on ? PROP : ""), "属性：%s", pb);
        CHECK(hwc_go(every >= 1 && every <= 3) == 1 && count(hwc_out, "vinit: compose patch ok\n") == 1 && count(hwc_out, "\n") == LINES[every], "%s", hwc_out);
        CHECK(count(hwc_out, "vinit: fence pass patch ok\n") == (every == 1) && count(hwc_out, "vinit: fence pass patch skipped (kernel)\n") == (every == 2) &&
              count(hwc_out, "vinit: video patch ok\n") == on, "%s", hwc_out);
        char *b = slurp_bin(BIN, &m);
        int words = 0;
        for (size_t i = 0; m == n && i < n; i += 4) words += memcmp(b + i, bin + i, 4) != 0;
        CHECK(m == n && words == compose + more[every], "差了 %d 条指令", words);
        if (every < 2 || on) save(outdir, every == 5 ? "hwc3.video" : every ? "hwc3.every" : "hwc3.compose", b, m);
        free(b);
        umount2(BIN, 0);
        umount2(RC, 0);
        unlink(CMDLINE_PATH);
        SAME("卸掉以后");
    }
    {   // 视频的属性：用户自己给了就听用户的；放不下、合成服务不认得就不写
        char pb[64] = "";
        CMD("vm.hwc.video=1 vm.prop.debug.sf.treat_170m_as_sRGB=0 vm.hwc.compose=1");
        CHECK(video_prop(pb, sizeof pb, 0) == 0 && !pb[0], "用户给了：%s", pb);
        CMD("vm.hwc.video=1 vm.hwc.compose=1");
        CHECK(video_prop(pb, sizeof PROP - 1, 0) == 0 && !pb[0], "放不下：%s", pb);
        put_bin(BIN, bin, n - 1);
        CHECK(video_prop(pb, sizeof pb, 0) == 0 && !pb[0], "不认得的 hwc3：%s", pb);
        put_bin(BIN, bin, n);
        unlink(CMDLINE_PATH);
    }
    rom_on = 0;
    free(bin); free(rc);
#undef CMD
#undef SAME
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--gpu-probe")) return gpu_probe();
    if (argc == 3 && !strcmp(argv[1], "--hwc")) { test_hwc(argv[2]); return fails ? 1 : 0; }  // 只跑这一组：给写坏的版本用
    if (argc == 2 && !strcmp(argv[1], "--gpu")) { test_bpf_skip(); test_gpu(); return fails ? 1 : 0; }  // 只跑 GPU 直通：不要镜像，/mnt、/dev 要是空的，见 vintf-test.sh 里 unshare 那句
    if (argc != 3 && argc != 4) { fprintf(stderr, "用法：%s <输入目录> <输出目录> [假 NEWROOT]\n", argv[0]); return 2; }
    test_manifest(argv[1], argv[2]);
    test_matrix(argv[1], argv[2]);
    if (argc == 4) { test_glue(); test_usb(argv[2]); test_camera(argv[2]); test_bpf_skip(); test_extractor_policy(); test_gpu(); test_kcheck(); test_hwc(argv[2]); }
    printf(fails ? "\n失败 %d 项\n" : "\n全部通过\n", fails);
    return fails ? 1 : 0;
}
