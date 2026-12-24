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
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/utsname.h>
// 让 vinit.c 里的 uname() 报 UML 内核的发行号（测试里可以改），不管跑在哪台主机上
static const char *fake_release = "7.2.99-rc4-android14-vm";
static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    snprintf(u->release, sizeof u->release, "%s", fake_release);
    return 0;
}
#define uname fake_uname
// 命令行也换成临时文件（跑在 unshare 里，NEWROOT 绑到了临时目录）
#define CMDLINE_PATH "/mnt/cmdline"
#define main vinit_main
#include "vinit.c"
#undef main
#undef uname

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
    CHECK(kernel_min_ver("7.2.99-rc4-android14-vm", v, sizeof v) && !strcmp(v, "7.2.0"), "v=%s", v);
    CHECK(kernel_min_ver("5.15.41-android13-8-00055-g4f5025129fe8-ab8949913", v, sizeof v) && !strcmp(v, "5.15.0"), "v=%s", v);
    // -mainline：libvintf 不比对内核，补丁自己关掉
    CHECK(kernel_is_mainline("7.2.99-rc4-android14-vm-mainline") && kernel_is_mainline("6.1.25-android14-11-mainline-x") &&
          kernel_is_mainline("6.1.0-mainline"), "mainline 没认出来");
    CHECK(!kernel_is_mainline("7.2.99-rc4-android14-vm") && !kernel_is_mainline("6.1.0-mainlined") &&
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
    fake_release = "7.2.99-rc4-android14-vm-mainline";
    CHECK(vintf_kernel_on() == 0, "-mainline 应当关");
    fake_release = "6.1.25-android14-11-mainline-abc";
    CHECK(vintf_kernel_on() == 0, "-mainline- 应当关");
    fake_release = "7.2.99-rc4-android14-vm";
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
    cover_bt_eth_usb(1);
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
    cover_bt_eth_usb(usb_feature_on());
    char *b1 = slurp_root(P);
    CHECK(count(b1, "<feature name=\"android.hardware.usb.accessory\" />") == 1 &&
          count(b1, "<feature name=\"android.hardware.ethernet\" />") == 1 &&
          count(b1, "<unavailable-feature name=\"android.hardware.bluetooth\" />") == 1 &&
          count(b1, "<unavailable-feature name=\"android.hardware.bluetooth_le\" />") == 1 &&
          count(b1, "usb.host") == 0 && count(b1, "ro.boot.qemu") == 0, "开启时内容不对：%s", b1);
    cover_bt_eth_usb(usb_feature_on());
    char *b2 = slurp_root(P);
    CHECK(!strcmp(b1, b2), "重复调用内容变了");
    save(outdir, "usb-on.xml", b1, strlen(b1));

    // 关（命令行 vm.usb_service=0）：只剩原来的蓝牙 + ethernet，没有 usb
    FILE *f = fopen(CMDLINE_PATH, "w");
    if (!f || fputs("vm.usb_service=0\n", f) < 0) { perror(CMDLINE_PATH); exit(2); }
    fclose(f);
    cover_bt_eth_usb(usb_feature_on());
    char *b3 = slurp_root(P);
    CHECK(count(b3, "usb") == 0 && count(b3, "<feature name=\"android.hardware.ethernet\" />") == 1 &&
          count(b3, "<unavailable-feature name=\"android.hardware.bluetooth\" />") == 1, "关闭时内容不对：%s", b3);
    unlink(CMDLINE_PATH);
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
    cover_camera();
    CHECK(access(REAL, F_OK) != 0, "目标缺失时不该产生文件");
    CHECK(rename(AWAY, REAL) == 0, "挪不回目标");
    CHECK(rename(NEWROOT "/debug_ramdisk", NEWROOT "/debug_ramdisk.away") == 0, "挪不走副本目录");
    cover_camera();
    char *b = slurp_root(P);
    CHECK(!strcmp(a, b), "写不了副本时原文件被改了");
    free(b);
    CHECK(rename(NEWROOT "/debug_ramdisk.away", NEWROOT "/debug_ramdisk") == 0, "挪不回副本目录");

    cover_camera();
    cover_camera();
    b = slurp_root(P);
    char *front2 = slurp_root("/vendor/etc/permissions/android.hardware.camera.front.xml");
    CHECK(count(b, "<unavailable-feature name=\"android.hardware.camera") == 10 && count(b, "<feature ") == 0, "盖住后内容不对：%s", b);
    CHECK(!strcmp(front, front2), "别的相机 XML 被动了");
    save(outdir, "no-camera.xml", b, strlen(b));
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

// 媒体解析服务的沙箱（allow_extractor_memfd）：目录里原有的文件要原样在，多出一份追加策略；vendor 自带时接在后面；没有目录不停机
static void test_extractor_policy(void) {
    static const char D[] = NEWROOT "/vendor/etc/seccomp_policy", ADD[] = "memfd_create: 1\nftruncate: 1\nfcntl: 1\n";
    static char a[64 * 1024], b[64 * 1024];
    char p[256], c2[256];
    puts("== media.extractor 的沙箱");
    snprintf(p, sizeof p, "%s/mediaextractor.policy", D);
    snprintf(c2, sizeof c2, "%s/android.hardware.media.c2@1.2-default-seccomp_policy", D);
    ssize_t n = slurp(c2, a, sizeof a);
    CHECK(n > 0 && access(p, F_OK) < 0, "起点：真实的 vendor 里只有 c2 的策略（%zd 字节）", n);
    allow_extractor_memfd();
    CHECK(slurp(c2, b, sizeof b) == n && !memcmp(a, b, n), "c2 的策略原样还在");
    struct stat st;
    CHECK(slurp(p, b, sizeof b) > 0 && strstr(b, ADD) && !stat(p, &st) && (st.st_mode & 0777) == 0644, "多了一份，别的用户读得到");
    CHECK(!umount2(D, MNT_DETACH) && access(p, F_OK) < 0, "镜像本身没改");
    CHECK(!write_policy(p, "ioctl: 1", 8), "造一份 vendor 自带的（末尾没有换行）");
    allow_extractor_memfd();
    CHECK(slurp(p, b, sizeof b) > 0 && !strncmp(b, "ioctl: 1\n", 9) && strstr(b, ADD), "接在自带的后面");
    umount2(D, MNT_DETACH);
    CHECK(!rename(D, NEWROOT "/vendor/etc/seccomp_gone"), "把目录挪开");
    allow_extractor_memfd();
    CHECK(access(D, F_OK) < 0, "没有这个目录：不停机，也不新建");
    CHECK(!rename(NEWROOT "/vendor/etc/seccomp_gone", D) && !unlink(p), "放回原样，同一个目录能再跑一遍");
}

int main(int argc, char **argv) {
    if (argc != 3 && argc != 4) { fprintf(stderr, "用法：%s <输入目录> <输出目录> [假 NEWROOT]\n", argv[0]); return 2; }
    test_manifest(argv[1], argv[2]);
    test_matrix(argv[1], argv[2]);
    if (argc == 4) { test_glue(); test_usb(argv[2]); test_camera(argv[2]); test_bpf_skip(); test_extractor_policy(); }
    printf(fails ? "\n失败 %d 项\n" : "\n全部通过\n", fails);
    return fails ? 1 : 0;
}
