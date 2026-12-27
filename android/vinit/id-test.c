// 手机信息（id.h）的离线测试，见 id-test.sh。新根由脚本摆在 /mnt，跑 setup_root()，再照 init 的办法把各份 build.prop 合起来看结果。
// 用法：id-test <哪一种>        一种目录
//       id-test bad            一份份写坏的 /id/props：整份不用，照常往下走
//       id-test image          真镜像：改之前和之后的指纹要一样
//       id-test lib <文件…>    真的 libril-modem-lib.so
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/utsname.h>
#include <unistd.h>

// die() 会一直等着，这里打出日志就退
static int dead(void) {
    char b[64 * 1024];
    fflush(stdout);
    int fd = open("/dev/x/log", O_RDONLY);
    ssize_t n = fd < 0 ? 0 : read(fd, b, sizeof b);
    if (n > 0) n = write(2, b, n);
    _exit(7);
}
#define pause() dead()
static int fake_uname(struct utsname *u) {
    memset(u, 0, sizeof *u);
    strcpy(u->release, "7.2.99-rc4-android14-vm");
    return 0;
}
#define uname fake_uname
#define NEWROOT "/mnt"
#define X "/dev/x"
#define CMDLINE_PATH X "/cmdline"
#define ID_PROPS X "/id"
#define ROM_PLAN X "/plan"
#define ROM_DISK X "/disk"
#define ROM_DIR X "/dir"
#define ROM_SYSRQ "/proc/version"
#define ROM_NCPU 8
#define DMA_HEAP X
#define ION_DEV X
#define ION_SWITCH X "/ion"
#define BINDER_FS "tmpfs"
#define SDCARD_BIN X "/sdcard"
#define main vinit_main
#include "vinit.c"
#undef main

static int fails;
static const char *which = "";
#define CHECK(cond, ...) do { \
        int ok_ = !!(cond); \
        fprintf(stderr, "  %s [%s] %s", ok_ ? "ok  " : "FAIL", which, #cond); \
        if (!ok_) { fprintf(stderr, "  "); fprintf(stderr, __VA_ARGS__); fails++; } \
        fprintf(stderr, "\n"); \
    } while (0)

// ---- 照 init 的办法合起来（对着 10–17 的 property_service.cpp 写的，和 id.h 各写各的） ----
struct map { int n; struct { char k[100], v[300]; } e[1500]; };
static struct map *before, *after;

static const char *get(const struct map *m, const char *k) {
    for (int i = 0; i < m->n; i++) if (!strcmp(m->e[i].k, k)) return m->e[i].v;
    return "";
}
static void put(struct map *m, const char *k, const char *v) {
    int i = 0;
    while (i < m->n && strcmp(m->e[i].k, k)) i++;
    if (i == m->n) m->n++;
    snprintf(m->e[i].k, sizeof m->e[i].k, "%s", k);
    snprintf(m->e[i].v, sizeof m->e[i].v, "%s", v);
}
static int load(struct map *m, const char *path) {   // 已经 chroot 进去了，链接按虚拟机里的走
    char l[2000];
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    while (fgets(l, sizeof l, f)) {
        char *s = l + strspn(l, " \t"), *e = s + strlen(s), *v;
        while (e > s && strchr(" \t\r\n", e[-1])) *--e = 0;
        if (*s == '#' || !(v = strchr(s, '='))) continue;
        *v++ = 0;
        put(m, s, v + strspn(v, " \t"));
    }
    fclose(f);
    return 1;
}
static void part(struct map *m, const char *name, int sdk) {
    char p[80];
    snprintf(p, sizeof p, "/%s/etc/build.prop", name);
    if (sdk >= 31 && load(m, p)) return;
    snprintf(p, sizeof p, "/%s/build.prop", name);
    load(m, p);
}
static void merge(struct map *m) {
    static struct map s;
    load(&s, "/system/build.prop");
    int sdk = atoi(get(&s, "ro.build.version.sdk"));
    if (sdk <= 30) load(m, "/system/etc/prop.default");
    load(m, "/system/build.prop");
    part(m, "system_ext", sdk);
    load(m, "/system_dlkm/etc/build.prop");
    load(m, "/vendor/default.prop"), load(m, "/vendor/build.prop"), load(m, "/vendor_dlkm/etc/build.prop"), load(m, "/odm_dlkm/etc/build.prop");
    if (!load(m, "/odm/etc/build.prop")) load(m, "/odm/build.prop");
    part(m, "product", sdk);
    if (sdk == 29) load(m, "/product_services/build.prop");
    load(m, "/my_company/build.prop");   // 只有 OPLUS 的 init 读
    static const char *const FIVE[] = { "brand", "device", "manufacturer", "model", "name" }, *const FROM[] = { "product", "odm", "vendor", "system_ext", "system" };
    for (int i = 0; i < 5; i++) {
        char k[80], a[80];
        snprintf(k, sizeof k, "ro.product.%s", FIVE[i]);
        for (int j = 0; j < 5 && !*get(m, k); j++) { snprintf(a, sizeof a, "ro.product.%s.%s", FROM[j], FIVE[i]); if (*get(m, a)) put(m, k, get(m, a)); }
    }
    if (!*get(m, "ro.build.fingerprint")) {
        char fp[300];
        snprintf(fp, sizeof fp, "%s/%s/%s:%s/%s/%s:%s/%s", get(m, "ro.product.brand"), get(m, "ro.product.name"), get(m, "ro.product.device"),
                 get(m, sdk >= 31 ? "ro.build.version.release_or_codename" : "ro.build.version.release"), get(m, "ro.build.id"),
                 get(m, "ro.build.version.incremental"), get(m, "ro.build.type"), get(m, "ro.build.tags"));
        put(m, "ro.build.fingerprint", fp);
    }
}
static struct map *look(void) {
    struct map *m = mmap(NULL, sizeof *m, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    pid_t p = fork();
    if (!p) { if (chroot(NEWROOT) || chdir("/")) _exit(1); merge(m); _exit(0); }
    waitpid(p, NULL, 0);
    return m;
}

static char logs[256 * 1024];
static void read_log(void) {
    fflush(stdout);
    int fd = open(X "/log", O_RDONLY);
    ssize_t n = read(fd, logs, sizeof logs - 1);
    logs[n > 0 ? n : 0] = 0;
    close(fd);
}
static int said(const char *line) {   // 整行
    char l[400];
    snprintf(l, sizeof l, "vinit: %s\n", line);
    const char *p = strstr(logs, l);
    return p && (p == logs || p[-1] == '\n');
}
static const char *id_lines(void) {
    static char o[4000];
    o[0] = 0;
    for (const char *p = logs; (p = strstr(p, "vinit: ")); p += 7)
        if (!strncmp(p + 7, "id ", 3) || !strncmp(p + 7, "modem", 5)) strncat(o, p, strcspn(p, "\n") + 1);
    return o;
}
static int in_root(const char *path) {   // 链接按虚拟机里的走
    int root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC), fd = rom_openat(root, path, O_PATH);
    close(root);
    return fd;
}
static const char *cat(const char *path) {
    static char b[4][300 * 1024];
    static int t;
    char p[32], *r = b[t++ % 4];
    int fd = in_root(path);
    memset(r, 0, sizeof b[0]);
    if (fd < 0 || slurp(rom_fd(fd, p), r, sizeof b[0]) < 0) r[0] = 0;
    if (fd >= 0) close(fd);
    return r;
}
static int in_lib(const char *w) { return memmem(cat(MODEM_LIB), 4096, w, strlen(w)) != NULL; }
static int count(const char *s, const char *w) { int n = 0; for (; (s = strstr(s, w)); s++) n++; return n; }
static int mode_of(const char *path) { struct stat st; int fd = in_root(path), r = fd < 0 || fstat(fd, &st) ? -1 : (int)(st.st_mode & 07777); if (fd >= 0) close(fd); return r; }

static void write_id(const char *text) {
    unlink(ID_PROPS);
    if (text && write_file(ID_PROPS, text, strlen(text)) < 0) _exit(8);
}

#define SER "7KQ2M9XD4RHT"
#define IMEI "001001001234563"
#define FIVE_LINES(p) "prop ro.product." p "model=Pixel 8\nprop ro.product." p "brand=google\nprop ro.product." p "manufacturer=Google\nprop ro.product." p "device=shiba\nprop ro.product." p "name=shiba\n"
#define SERIAL "prop ro.serialno=" SER "\nprop ro.boot.serialno=" SER "\n"
#define FULL "vmid 1\n" FIVE_LINES("") FIVE_LINES("product.") FIVE_LINES("odm.") FIVE_LINES("vendor.") FIVE_LINES("system_ext.") \
    "prop ro.build.product=shiba\nprop ro.product.marketname=Pixel 8\nprop ro.build.display.id=My = Build\n" SERIAL "fpr-keep\n"
#define MODEL(p) "prop ro.product." p "model=Pixel 8\n"
#define MAKER "vmid 1\n" MODEL("") MODEL("product.") MODEL("odm.") MODEL("vendor.") MODEL("system_ext.") MODEL("bootimage.") "prop ro.vendor.oplus.market.name=Pixel 8\n" SERIAL

static void run(const char *text) {
    before = look();
    write_id(text);
    rom_load();
    if (rom_on) {
        char *none[] = { NULL };
        rom_run(none, 0);
        if (!strcmp(which, "maker-disk")) rom[rom_n++] = (struct rom_line){ "disk", { "my_company", COMPANY } };   // 脚本已经挂好了
    }
    setup_root(0);
    after = look();
    read_log();
    fprintf(stderr, "%s", id_lines());
    // 不管哪一种：日志里没有值，没有东西挂到新根外面
    CHECK(!strstr(logs, SER) && !strstr(logs, IMEI) && !strstr(logs, "Pixel") && !strstr(logs, "shiba"), "日志里有值");
    char mi[200 * 1024];
    if (slurp("/proc/self/mountinfo", mi, sizeof mi) < 0) mi[0] = 0;
    int out = 0;
    for (char *l = strtok(mi, "\n"); l; l = strtok(NULL, "\n")) {
        char mp[300];
        if (sscanf(l, "%*s %*s %*s %*s %299s", mp) == 1 && (!strncmp(mp, "/system", 7) || !strncmp(mp, "/product", 8) || !strncmp(mp, "/vendor", 7) || !strncmp(mp, "/my_", 4))) out++;
    }
    CHECK(!out && access("/debug_ramdisk", F_OK), "挂到外面去了 %d", out);
}

#define IS(k, v) CHECK(!strcmp(get(after, k), v), "是 %s", get(after, k))
#define KEEP(k) CHECK(!strcmp(get(after, k), get(before, k)) && *get(before, k), "%s → %s", get(before, k), get(after, k))
#define SAID(l) CHECK(said(l), "日志是：\n%s", id_lines())
#define FP "ro.build.fingerprint"

static void modem_off(void) {
    CHECK(strstr(cat(MODEM_RC), "\n    disabled  # vinit") && !strstr(cat("/vendor/etc/vintf/manifest.xml"), "android.hardware.radio") && !with_modem, "要和平时一样");
    CHECK(!*cat(MODEM_LIB) || in_lib(MODEM_OLD) || in_lib("another vendor build"), "库不该动");
}
static void modem_on(void) {
    CHECK(!strstr(cat(MODEM_RC), "disabled") && strstr(cat("/vendor/etc/vintf/manifest.xml"), "android.hardware.radio.modem") && with_modem, "服务和清单要留着");
    IS("vendor.rild.libargs", "-m5001");
}

// 五种目录：该有的都在最后读的那份里
static void check_full(const char *file, const char *fpr) {
    char l[200];
    snprintf(l, sizeof l, "id ok props=30 file=%s fpr=%s", file, fpr);
    SAID(l);
    IS("ro.product.model", "Pixel 8"); IS("ro.product.product.model", "Pixel 8"); IS("ro.product.vendor.model", "Pixel 8"); IS("ro.product.odm.device", "shiba");
    IS("ro.product.brand", "google"); IS("ro.product.device", "shiba"); IS("ro.product.name", "shiba"); IS("ro.product.manufacturer", "Google");
    IS("ro.serialno", SER); IS("ro.boot.serialno", SER);
    IS("ro.build.display.id", "fromvmprop");   // vm.prop 在身份后面
    KEEP(FP); KEEP("ro.product.system.model"); KEEP("ro.product.build.fingerprint"); KEEP("ro.build.version.sdk");
    CHECK(mode_of(file) == 0600 && mode_of("/system/build.prop") == 0600, "%o %o", mode_of(file), mode_of("/system/build.prop"));
    CHECK(!strstr(cat("/vendor/build.prop"), SER) && !strstr(cat("/vendor/build.prop"), "Pixel"), "不能写进 vendor");
    CHECK(strstr(cat("/system/build.prop"), "\nro.serialno=" SER "\n"), "system 那份也要有");
    CHECK(count(logs, "vinit: id names") >= 1 && strstr(logs, "ro.product.system_ext.name") && strstr(logs, " ro.boot.serialno"), "名字");
}

static void one(void) {
    if (!strcmp(which, "stock14")) { run(FULL "end\n"); check_full("/product/etc/build.prop", "kept"); modem_off(); }
    else if (!strcmp(which, "gsi17")) {
        run(FULL "end\n");
        check_full("/product/etc/build.prop", "kept");
        CHECK(strstr(cat("/system/product/etc/build.prop"), SER), "链接指着的那份");
        CHECK(!strstr(cat("/system/etc/init/hw/init.rc"), "settings_ssaid"), "没叫删");
    } else if (!strcmp(which, "old13") || !strcmp(which, "old12")) { run(FULL "end\n"); check_full("/product/etc/build.prop", "kept"); }
    else if (!strcmp(which, "legacy12")) { run(FULL "end\n"); check_full("/product/build.prop", "kept"); }   // system 是 31，product 还是老的写法
    else if (!strcmp(which, "old11")) {
        run(FULL "end\n");
        check_full("/product/build.prop", "kept");
        CHECK(!strstr(cat("/product/etc/build.prop"), SER), "11 不读这一份");
    } else if (!strcmp(which, "old10")) {
        run(FULL "reset-ssaid\nend\n");
        check_full("/product/build.prop", "kept");
        CHECK(strstr(cat("/init.rc"), "settings_ssaid"), "10 的 init.rc 在根目录");
    } else if (!strcmp(which, "old10-ps")) { run(FULL "end\n"); check_full("/product_services/build.prop", "kept"); }
    else if (!strcmp(which, "none")) {
        run(NULL);
        CHECK(!*id_lines() && !strcmp(get(after, "ro.serialno"), ""), "没有文件时什么也不做");
        KEEP(FP); KEEP("ro.product.model"); modem_off();
        CHECK(mode_of("/system/build.prop") == 0644 && !strstr(cat("/product/etc/build.prop"), "vm.prop"), "product 不该动");
        CHECK(strstr(logs, "vinit: 属性 ro.build.display.id=fromvmprop\n"), "%s", logs);
    } else if (!strcmp(which, "had")) {   // 镜像自己写了指纹
        run(FULL "end\n");
        SAID("id ok props=30 file=/product/etc/build.prop fpr=had");
        KEEP(FP); IS("ro.product.brand", "google");
        CHECK(count(cat("/product/etc/build.prop"), "\nro.build.fingerprint=") == 0, "不用再写");
    } else if (!strcmp(which, "differ") || !strcmp(which, "nofpr") || !strcmp(which, "order")) {   // 对不上、没有、自己定了次序
        run(FULL "end\n");
        SAID("id ok props=14 file=/product/etc/build.prop fpr=dropped");
        KEEP(FP); KEEP("ro.product.brand"); KEEP("ro.product.device"); KEEP("ro.product.name"); KEEP("ro.product.vendor.brand"); KEEP("ro.build.product");
        IS("ro.product.model", "Pixel 8"); IS("ro.product.manufacturer", "Google"); IS("ro.serialno", SER);
        CHECK(!strstr(logs, " ro.product.brand"), "没改的不能说改了");
    } else if (!strcmp(which, "model")) {   // 不碰那三个就不用算指纹
        run("vmid 1\n" MODEL("") MODEL("product.") "end\n");
        SAID("id ok props=2 file=/product/etc/build.prop fpr=none");
        KEEP(FP); IS("ro.product.model", "Pixel 8"); KEEP("ro.product.vendor.model");
    } else if (!strcmp(which, "noproduct")) {   // 最后读的那份没有：system 那份垫底
        run("vmid 1\n" MODEL("") SERIAL "end\n");
        SAID("id warn props=3 file=/system/build.prop fpr=none");
        IS("ro.product.model", "Pixel 8"); IS("ro.serialno", SER);
    } else if (!strcmp(which, "evil")) {   // 镜像里的链接指着外面真有的文件、管道
        run("vmid 1\n" MODEL("") SERIAL "end\n");
        SAID("id warn props=3 file=/system/build.prop fpr=none");
        CHECK(!strstr(cat("/../dev/x/secret"), "Pixel"), "写到外面去了");
    } else if (!strcmp(which, "vmprop")) {   // 命令行里写的序列号：算数，但是日志只写名字
        run("vmid 1\nprop ro.serialno=ABCDEFGH\nend\n");
        SAID("属性 ro.serialno"); SAID("属性 ro.boot.serialno");
        IS("ro.serialno", SER); IS("ro.boot.serialno", SER);
    } else if (!strcmp(which, "ssaid")) {
        run("vmid 1\nreset-ssaid\nend\n");
        SAID("id ssaid reset");
        const char *rc = cat("/system/etc/init/hw/init.rc");
        CHECK(count(rc, "    rm /data/system/users/") == 10 && strstr(rc, "\non post-fs-data\n    rm /data/system/users/0/settings_ssaid.xml\n    rm /data/system/users/0/settings_ssaid.xml.fallback\n") &&
              strstr(rc, "    rm /data/system/users/999/settings_ssaid.xml.fallback\n"), "%s", rc);
        CHECK(strstr(rc, "on init\n") && strstr(rc, "setprop sys.use_memfd true") && !strstr(logs, "vinit: id ok"), "别的照旧");
    } else if (!strcmp(which, "maker") || !strcmp(which, "maker-disk")) {
        run(MAKER "imei " IMEI "\nend\n");
        SAID("id ok props=9 file=/mnt/vendor/my_company/build.prop fpr=none");
        SAID("modem skipped (rom)");
        IS("ro.product.model", "Pixel 8"); IS("ro.product.bootimage.model", "Pixel 8"); IS("ro.vendor.oplus.market.name", "Pixel 8"); IS("ro.serialno", SER);
        IS("ro.soc.model", "vsoc_arm64"); IS("ro.build.display.id", "fromvmprop"); KEEP(FP); KEEP("ro.product.brand");
        CHECK(!strcmp(strstr(cat("/my_company/build.prop"), "ro.product.model"), strstr(cat("/mnt/vendor/my_company/build.prop"), "ro.product.model")), "两个路径要一样");
        // 这份谁都能读，序列号只在 system 那份里
        CHECK(!strstr(cat("/my_company/build.prop"), SER) && mode_of("/my_company/build.prop") == 0644, "%o", mode_of("/my_company/build.prop"));
        CHECK(mode_of("/system/build.prop") == 0600 && !strstr(cat("/product/etc/build.prop"), "Pixel"), "%o", mode_of("/system/build.prop"));
        if (!strcmp(which, "maker-disk")) CHECK(strstr(cat("/my_company/build.prop"), "c=1\n"), "原来的还在");
        modem_off();
    } else if (!strcmp(which, "maker-none")) {   // 计划里没有 my_company：退到 product
        run(MAKER "end\n");
        SAID("id ok props=9 file=/product/etc/build.prop fpr=none");
        IS("ro.product.model", "Pixel 8"); IS("ro.serialno", SER);
    } else if (!strncmp(which, "maker-std", 9)) {   // 标准布局：rom.h 已经在 product 上绑过一份，身份接在它后面
        run(MAKER "imei " IMEI "\nend\n");
        SAID("id ok props=9 file=/product/etc/build.prop fpr=none"); SAID("modem skipped (rom)");
        SAID(!strcmp(which, "maker-std") ? "rom ok prop /product/etc/build.prop 2 条" : "rom ok prop /product/etc/build.prop 2 条，本来没有这个文件");
        IS("ro.product.model", "Pixel 8"); IS("ro.serialno", SER); IS("ro.two", "ours"); IS("ro.build.display.id", "fromvmprop"); KEEP(FP); KEEP("ro.product.brand");
        CHECK(mode_of("/product/etc/build.prop") == 0600 && access(NEWROOT "/mnt/vendor/my_company", F_OK), "%o", mode_of("/product/etc/build.prop"));   // 里面有序列号
    } else if (!strcmp(which, "maker-bad")) {   // 厂商系统不许改品牌
        run(FULL "end\n");
        SAID("id skipped (name ro.product.brand)");
        KEEP("ro.product.model"); IS("ro.serialno", "");
    } else if (!strncmp(which, "modem", 5)) {
        run("vmid 1\nimei " IMEI "\nend\n");
        KEEP(FP); KEEP("ro.product.model");
        if (!strcmp(which, "modem34")) {
            const char *lib = cat(MODEM_LIB);
            SAID("modem ok api=34 lib=patched");
            modem_on();
            struct stat st;
            CHECK(!stat(NEWROOT MODEM_LIB, &st) && st.st_size == 64 && !memcmp(lib + 11, IMEI, 16) && !strncmp(lib, "ELF rodata", 10) && !strcmp(lib + 27, "after the string"), "只换那 15 个字节");
            CHECK((st.st_mode & 07777) == 0644 && !st.st_uid && access(NEWROOT "/debug_ramdisk/modem", F_OK), "%o", st.st_mode);
            CHECK(mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, open(NEWROOT MODEM_LIB, O_RDONLY), 0) != MAP_FAILED, "要能按可执行映射");
            CHECK(strstr(cat("/system/etc/init/hw/init.rc"), "\non early-init\n    restorecon " MODEM_LIB "\n"), "恢复标签");
            CHECK(strstr(cat("/vendor/etc/vintf/manifest.xml"), "<kernel target-level=\"7\"/>"), "内核条目照加");
        } else if (!strcmp(which, "modem33")) {
            SAID("modem ok api=33 lib=stock");
            modem_on();
            CHECK(in_lib(MODEM_OLD) && !strstr(cat("/system/etc/init/hw/init.rc"), "libril"), "33 的库不用改");
            CHECK(!strstr(cat("/vendor/etc/vintf/manifest.xml"), "camera.provider"), "相机的照删");
        } else {
            if (!strcmp(which, "modem-api")) SAID("modem skipped (api 32)");
            else if (!strcmp(which, "modem-rc")) SAID("modem skipped (rc)");
            else SAID("modem skipped (lib)");   // modem-twice、modem-other、modem-inner、modem-nolib
            if (strcmp(which, "modem-rc")) modem_off();
            CHECK(!in_lib(IMEI) && !with_modem, "没有动");
        }
    } else CHECK(0, "没有这一种");
}

static void bad(void) {
    static char many[20000], big[20000];
    char *m = many + sprintf(many, "vmid 1\n");
    static const struct { const char *text, *why; } B[] = {
        { "", "size" }, { "vmid 1\n", "end" }, { "vmid 1\nend", "end" }, { "vmid 1\nprop ro.serialno=" SER "\nen", "end" }, { "vmid 2\nend\n", "version" },
        { "vmid 1\nend\nprop ro.serialno=" SER "\n", "end" }, { "vmid 1\n\nend\n", "line 2" }, { "vmid 1\n# x\nend\n", "line 2" }, { "vmid 1\r\nend\r\n", "chars" },
        { "vmid 1\nprop ro.product.model=\xe5\x8d\x8e\nend\n", "chars" }, { "vmid 1\nprop ro.product.model=a\tb\nend\n", "chars" },
        { "vmid 1\nprop ro.serialno\nend\n", "line 2" }, { "vmid 1\nprop " SER "=1\nend\n", "line 2" }, { "vmid 1\nserial " SER "\nend\n", "line 2" },
        { "vmid 1\nprop ro.serialno=\nend\n", "value ro.serialno" }, { "vmid 1\nprop ro.product.model= a\nend\n", "value ro.product.model" }, { "vmid 1\nprop ro.product.model=a \nend\n", "value ro.product.model" },
        { "vmid 1\nprop ro.product.model=${ro.serialno}\nend\n", "value ro.product.model" }, { "vmid 1\n" SERIAL SERIAL "end\n", "twice ro.serialno" },
        { "vmid 1\nprop ro.hardware=x\nend\n", "name ro.hardware" }, { "vmid 1\nprop ro.build.fingerprint=x\nend\n", "name ro.build.fingerprint" },
        { "vmid 1\nprop ro.product.system.model=x\nend\n", "name ro.product.system.model" }, { "vmid 1\nprop ro.product.model_for_attestation=x\nend\n", "name ro.product.model_for_attestation" },
        { "vmid 1\nprop ro.product.bootimage.model=x\nend\n", "name ro.product.bootimage.model" }, { "vmid 1\nprop ro.product.product.odm.model=x\nend\n", "name ro.product.product.odm.model" },
        { "vmid 1\nprop ro.product..model=x\nend\n", "name ro.product..model" }, { "vmid 1\nprop ro.product.=x\nend\n", "name ro.product." }, { "vmid 1\nprop ro.product.first_api_level=x\nend\n", "name ro.product.first_api_level" },
        { "vmid 1\nprop ro.build.version.security_patch=x\nend\n", "name ro.build.version.security_patch" }, { "vmid 1\nprop ro.vendor.oplus.market.name=x\nend\n", "name ro.vendor.oplus.market.name" },
        { "vmid 1\nprop ro.product.brand=x\nend\n", "fpr" }, { "vmid 1\nprop ro.build.product=x\nend\n", "fpr" },
        { "vmid 1\nimei 001001001234564\nend\n", "imei" }, { "vmid 1\nimei 000000000000000\nend\n", "imei" }, { "vmid 1\nimei 00100100123456\nend\n", "imei" }, { "vmid 1\nimei 0010010012345630\nend\n", "imei" },
        { "vmid 1\nimei " IMEI "\nimei " IMEI "\nend\n", "imei" }, { "vmid 1\nimei \nend\n", "imei" }, { many, "size" }, { big, "value ro.product.model" },
    };
    while (m - many < 9000) m += sprintf(m, "prop ro.product.model=x\n");
    sprintf(m, "end\n");
    sprintf(big, "vmid 1\nprop ro.product.model=%.92s\nend\n", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    for (size_t i = 0; i < sizeof B / sizeof *B; i++) {
        char want[120];
        write_id(B[i].text);
        if (ftruncate(1, 0) || lseek(1, 0, SEEK_SET)) _exit(8);
        pid_t p = fork();
        if (!p) { id_load(); fflush(stdout); _exit(id_on || id_n || id_imei[0] || id_ssaid ? 1 : 0); }
        int st;
        waitpid(p, &st, 0);
        read_log();
        snprintf(want, sizeof want, "id skipped (%s)", B[i].why);
        CHECK(!st && said(want) && !strstr(logs, SER), "第 %zu 份：要 %s，得到 %s", i, want, logs);
    }
    // 最后一份能过的：最长的值、每个名字各一次
    char t[400];
    snprintf(t, sizeof t, "vmid 1\nprop ro.product.model=%.91s\nend\n", big + strlen("vmid 1\nprop ro.product.model="));
    write_id(t);
    id_load();
    CHECK(id_on && id_n == 1 && strlen(id_p[0].value) == 91, "%d", id_n);
}

int main(int argc, char **argv) {
    which = argc > 1 ? argv[1] : "";
    close(1);
    if (open(X "/log", O_RDWR | O_CREAT | O_TRUNC | O_APPEND, 0644) != 1) return 8;
    umask(0);
    if (!strcmp(which, "bad")) bad();
    else if (!strcmp(which, "lib")) {
        for (int i = 2; i < argc; i++) {
            static unsigned char a[4 << 20], b[4 << 20];
            ssize_t n = slurp(argv[i], (char *)a, sizeof a);
            memcpy(b, a, sizeof b);
            int r = n > 0 && modem_fix(b, n, IMEI), k = 0;
            for (ssize_t j = 0; j < n; j++) k += a[j] != b[j];
            CHECK(r ? k > 0 && k <= 15 && memmem(b, n, IMEI, 16) && !memmem(b, n, MODEM_OLD, 15) : n > 0 && !k && !memmem(a, n, MODEM_OLD, 15), "%s：改了 %d，差 %d 个字节", argv[i], r, k);
            fprintf(stderr, "       %s：%s\n", argv[i], r ? "换了一处" : "没有这个串，不动");
        }
    } else if (!strcmp(which, "app") || !strcmp(which, "appmaker")) {   // App 真的写出来的文件，照原样解析
        rom_on = !strcmp(which, "appmaker");
        for (int i = 2; i < argc; i++) {
            static char t[ID_BYTES + 2];
            id_n = id_fpr = id_ssaid = 0; id_imei[0] = 0;
            const char *why = id_parse(t, slurp(argv[i], t, sizeof t));
            CHECK(!why && id_n >= 2, "%s：%s，%d 条", argv[i], why ? why : "条数不对", id_n);
        }
        fprintf(stderr, "       %d 份\n", argc - 2);
    } else if (!strcmp(which, "image")) {
        run(FULL "imei " IMEI "\nend\n");
        KEEP(FP); IS("ro.serialno", SER); IS("ro.product.model", "Pixel 8");
        // system 和 vendor 不是一套、又没有 product 时对不上，那就不改代号
        if (strstr(logs, "fpr=dropped")) KEEP("ro.product.device"); else IS("ro.product.device", "shiba");
        fprintf(stderr, "       指纹 %s\n", get(after, FP));
    } else one();
    if (fails) { read_log(); fprintf(stderr, "%s", logs); }
    return fails ? 1 : 0;
}
