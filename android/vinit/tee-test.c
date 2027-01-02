// tee.h 的离线测试，见 tee-test.sh（在自己的挂载空间里，新根摆在 /mnt）。App 那一头由这里的子进程冒充，控制台是一对 pty
static long wait_ms_ = 1500;
#define TEE_WAIT_MS wait_ms_
#define TEE_CONSOLE con
#define POWER_OFF() _exit(77)
static char con[64];
#define main vinit_main
#include "vinit.c"
#undef main
#include <pty.h>
#include <sys/wait.h>
#define CHECK(c, ...) do { int ok_ = !!(c); bad += !ok_; printf("%s", ok_ ? "  ok   " : "失败 "); printf(__VA_ARGS__); puts(""); fflush(stdout); } while (0)
static int bad;
static const char *const KEY = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";

static char seen[8192], echoed[4096];   // vinit 说的、控制台上回显的

// 冒充一次开机：answers 逐个回答 TEE ask / TEE no（竖线隔开，空的 = 不回）。返回退出码
static int boot(const char *answers, char *const names[], int n) {
    int m, s, p[2];
    openpty(&m, &s, con, NULL, NULL);
    if (pipe(p)) return -1;
    fflush(stdout);
    pid_t pid = fork();
    if (!pid) {
        dup2(p[1], 1);
        close(p[0]), close(p[1]), close(m);
        tee_start(names, n);
        char extra[1024];
        size_t k = tee_props(extra, sizeof extra, 0);
        printf("props %.*s", (int)k, extra);
        fflush(stdout);
        _exit(0);
    }
    close(p[1]);
    char left[512];
    size_t used = 0;
    snprintf(left, sizeof left, "%s", answers);
    char *next = left;
    for (ssize_t r; used < sizeof seen - 1 && (r = read(p[0], seen + used, 1)) > 0; used += r) {
        if (seen[used] != '\n') continue;
        seen[used + 1] = 0;
        char *line = memrchr(seen, '\n', used);
        line = line ? line + 1 : seen;
        if ((strstr(line, "TEE ask") || strstr(line, "TEE no")) && next) {
            char *bar = strchr(next, '|');
            if (bar) *bar = 0;
            if (*next) { dprintf(m, "%s\n", next); }
            next = bar ? bar + 1 : NULL;
        }
    }
    seen[used] = 0;
    int st;
    waitpid(pid, &st, 0);
    close(p[0]);
    fcntl(m, F_SETFL, O_NONBLOCK);
    ssize_t e = read(m, echoed, sizeof echoed - 1);
    echoed[e > 0 ? e : 0] = 0;
    close(m), close(s);
    return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static void put_file(const char *path, const void *d, size_t n) {
    char p[512];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    for (char *s = p + 1; (s = strchr(s, '/')); s++) { *s = 0; mkdir(p, 0755); *s = '/'; }
    write_file(p, d, n);
    chmod(p, 0755);
}
static int content(const char *path, const void *d, size_t n) {
    static char b[1 << 20];
    char p[512];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    return slurp(p, b, sizeof b) == (ssize_t)n && !memcmp(b, d, n);
}
static const char *text(const char *path) {
    static char b[65536];
    char p[512];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    return slurp(p, b, sizeof b) < 0 ? "" : b;
}

static unsigned char *lib, *bin;
static const char XML[] = "<manifest version=\"1.0\" type=\"device\">\n    <hal format=\"aidl\">\n        <name>k</name>\n        <fqname>IKeyMintDevice/default</fqname>\n    </hal>\n"
    "    <hal format=\"aidl\">\n        <name>k</name>\n        <fqname>IRemotelyProvisionedComponent/default</fqname>\n    </hal>\n</manifest>\n";

// 新根从头摆一份
static void fresh(int sdk, int vsdk) {
    while (umount2(NEWROOT, MNT_DETACH) == 0) {}
    must_mount("tmpfs", NEWROOT, "tmpfs", 0, "mode=0755,size=32m");
    char b[128];
    put_file("/system/build.prop", b, snprintf(b, sizeof b, "ro.build.version.sdk=%d\n", sdk));
    put_file("/vendor/build.prop", b, snprintf(b, sizeof b, "ro.vendor.build.version.sdk=%d\n", vsdk));
    put_file(TEE_LIB.path, lib, TEE_LIB.size);
    put_file(TEE_BIN.path, bin, TEE_BIN.size);
    put_file(TEE_CERT_SO, "CERT", 4);
    put_file(TEE_KM_RC, TEE_KM_OLD, sizeof TEE_KM_OLD - 1);
    put_file(TEE_GK_RC, TEE_GK_OLD, sizeof TEE_GK_OLD - 1);
    put_file(TEE_KM_XML, XML, sizeof XML - 1);
    put_file(TEE_GK_XML, "HIDL", 4);
    put_file(TEE_GK_BIN, "GK", 2);
    mkdir(NEWROOT "/dev", 0755);
    mkdir(NEWROOT "/debug_ramdisk", 0755);
    must_mount("tmpfs", NEWROOT "/debug_ramdisk", "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755");
}
static void flag(const char *name, const char *v) {
    char p[256];
    snprintf(p, sizeof p, TEE_DIR "/%s", name);
    if (v) write_file(p, v, strlen(v)); else unlink(p);
}
static void knob(const char *s) { write_file(CMDLINE_PATH, s, strlen(s)); }
static int untouched(void) {
    return content(TEE_LIB.path, lib, TEE_LIB.size) && content(TEE_CERT_SO, "CERT", 4) && content(TEE_GK_BIN, "GK", 2) && content(TEE_GK_XML, "HIDL", 4) &&
           content(TEE_GK_RC, TEE_GK_OLD, sizeof TEE_GK_OLD - 1) && access(NEWROOT "/dev/vmkeys", F_OK) < 0;
}
static int keymint_untouched(void) { return content(TEE_BIN.path, bin, TEE_BIN.size) && content(TEE_KM_XML, XML, sizeof XML - 1) && content(TEE_KM_RC, TEE_KM_OLD, sizeof TEE_KM_OLD - 1); }
static int perm(const char *p, mode_t mode, uid_t uid) { struct stat st; char f[256]; snprintf(f, sizeof f, NEWROOT "%s", p); return stat(f, &st) == 0 && (st.st_mode & 07777) == mode && st.st_uid == uid; }

int main(int argc, char **argv) {
    // 给了底座的文件就用真的，没有就造一份样子一样的
    unsigned char sum[32];
    char good[128], wrong[128];
    lib = calloc(1, TEE_LIB.size + 2), bin = calloc(1, TEE_BIN.size + 2);
    if (argc > 2) {
        sha256(lib, slurp(argv[1], (char *)lib, TEE_LIB.size + 2), sum);
        CHECK(!memcmp(sum, TEE_LIB.sha, 32), "真的 libpuresoftkeymasterdevice.so 是认识的那份");
        sha256(bin, slurp(argv[2], (char *)bin, TEE_BIN.size + 2), sum);
        CHECK(!memcmp(sum, TEE_BIN.sha, 32), "真的 keymint 是认识的那份");
    } else {
        for (int i = 0; i < 3; i++) memcpy(lib + 5000 + 300 * i, TEE_NAMES[i][0], strlen(TEE_NAMES[i][0]));
        memcpy(bin + TEE_RKP_OFF, &TEE_RKP_FROM, 4);
        sha256(lib, TEE_LIB.size, TEE_LIB.sha), sha256(bin, TEE_BIN.size, TEE_BIN.sha);
    }
    unsigned char root[32];
    tee_hex(KEY, root, 32);
    sha256(root, 32, sum);
    snprintf(good, sizeof good, "tee-key %s%02x%02x%02x%02x", KEY, sum[0], sum[1], sum[2], sum[3]);
    snprintf(wrong, sizeof wrong, "tee-key %s%02x%02x%02x%02x", KEY, sum[0] ^ 1, sum[1], sum[2], sum[3]);
    char *const DISKS[] = {"system", "vendor", "userdata"};
    // App 那边（TeeKeys.derive）要算出一样的
    unsigned char k[32];
    char hex[65];
    tee_derive(root, "vm keymint att 1", k);
    for (int i = 0; i < 32; i++) sprintf(hex + 2 * i, "%02x", k[i]);
    CHECK(!strcmp(hex, "7b05727d55e8f1b9c9716daebb9301678ce3f48c3c4cc3479cda58a5c09ac2a4"), "派生是标准的 HMAC-SHA256（App 的单元测试里写着同一个数）");

    mkdir(TEE_DIR, 0755);
    write_file(VMKEYS_SO, "KEYS", 4), write_file(VMGK_PROG, "VMGK", 4);
    knob("a=1");
    fresh(36, 34);
    CHECK(boot("", DISKS, 3) == 0 && !strcmp(seen, "props ") && untouched() && keymint_untouched(), "两样都没开：一个字不说，一个文件不动");

    puts("远程领证书：");
    knob("a=1 vm.rkp=0 b");
    CHECK(boot("", DISKS, 3) == 0 && strstr(seen, "rkp off") && untouched(), "只关这个，不动密钥那一半");
    CHECK(!strstr(text(TEE_KM_XML), "IRemotely") && strstr(text(TEE_KM_XML), "IKeyMintDevice") && strstr(text(TEE_KM_RC), "seclabel u:r:hal_keymint_default:s0"), "清单少了那一个，写明了域");
    unsigned char *want = malloc(TEE_BIN.size);
    memcpy(want, bin, TEE_BIN.size);
    memcpy(want + 0x117bc, "\xe0\x03\x1f\x2a", 4);
    CHECK(content(TEE_BIN.path, want, TEE_BIN.size) && perm(TEE_BIN.path, 0755, 0), "程序只差那一条指令，还能执行");
    fresh(36, 34), put_file(TEE_KM_XML, "<manifest/>", 11);
    CHECK(boot("", DISKS, 3) == 0 && strstr(seen, "rkp skipped") && content(TEE_BIN.path, bin, TEE_BIN.size) && content(TEE_KM_RC, TEE_KM_OLD, sizeof TEE_KM_OLD - 1), "清单不认识：程序也不改");
    fresh(36, 34), put_file(TEE_BIN.path, "x", 1);
    CHECK(boot("", DISKS, 3) == 0 && strstr(seen, "rkp skipped") && content(TEE_KM_XML, XML, sizeof XML - 1), "程序不认识：清单也不改");
    fresh(33, 33), knob("vm.rkp=1");
    CHECK(boot("", DISKS, 3) == 0 && !strstr(seen, "rkp") && keymint_untouched(), "vm.rkp=1：不动");

    puts("这台自己的密钥：");
    knob("a");
    flag("on", "1"), flag("att", "ATTDATA");
    fresh(36, 34);
    CHECK(boot(good, DISKS, 3) == 0 && strstr(seen, "TEE ok keymint gatekeeper"), "换上");
    CHECK(!strstr(seen, "0001020304") && !strstr(echoed, "0001020304"), "密钥不在日志里，也没有回显");
    unsigned char want_lib[1 << 18];
    memcpy(want_lib, lib, TEE_LIB.size);
    int vlob = 0, diff = 0;
    unsigned char *got = malloc(TEE_LIB.size + 2);
    slurp(NEWROOT "/vendor/lib64/libpuresoftkeymasterdevice.so", (char *)got, TEE_LIB.size + 2);
    for (size_t i = 0; i < TEE_LIB.size; i++) if (got[i] != want_lib[i]) { diff++; vlob += want_lib[i] == 'B' && got[i] == 'V'; }
    CHECK(diff == 3 && vlob == 3, "库里正好改了三个字母（%d）", diff);
    CHECK(content(TEE_CERT_SO, "KEYS", 4) && content(TEE_GK_BIN, "VMGK", 4) && perm(TEE_GK_BIN, 0755, 0), "两个程序换上了");
    CHECK(strstr(text(TEE_GK_RC), "mkdir /data/vendor/vmgk 0700 system system") && strstr(text(TEE_GK_RC), "seclabel u:r:hal_gatekeeper_default:s0") && strstr(text(TEE_GK_XML), "format=\"aidl\""), "门卫的 .rc 和清单");
    CHECK(perm("/dev/vmkeys", 0711, 0) && perm("/dev/vmkeys/km", 0400, 9999) && perm("/dev/vmkeys/att", 0400, 9999) && perm("/dev/vmkeys/gk", 0400, 1000), "各人只读得到自己的");
    unsigned char km[64], gk[32];
    tee_derive(root, "vm keymint blob 1", km), tee_derive(root, "vm keymint att 1", km + 32), tee_derive(root, "vm gatekeeper 1", gk);
    CHECK(content("/dev/vmkeys/km", km, 64) && content("/dev/vmkeys/gk", gk, 32) && content("/dev/vmkeys/att", "ATTDATA", 7) && memcmp(km, km + 32, 32) && memcmp(km, gk, 32) && memcmp(km, root, 32), "三把都不一样，根密钥本身没留下");
    CHECK(strstr(seen, "ro.boot.verifiedbootstate=orange\nro.boot.flash.locked=0\n"), "引导状态照实说");
    fresh(33, 34);
    CHECK(boot(good, DISKS, 3) == 0 && strstr(seen, "TEE ok keymint\n") && content(TEE_GK_BIN, "GK", 2) && content(TEE_GK_RC, TEE_GK_OLD, sizeof TEE_GK_OLD - 1) && access(NEWROOT "/dev/vmkeys/gk", F_OK) < 0, "安卓 13 的系统：门卫还用底座的");
    char two[300];
    snprintf(two, sizeof two, "%s|%s", wrong, good);
    fresh(36, 34);
    CHECK(boot(two, DISKS, 3) == 0 && strstr(seen, "TEE ask 2") && strstr(seen, "TEE ok"), "传岔了：再要一次");
    snprintf(two, sizeof two, "ls -l\n%s", good);
    fresh(36, 34);
    CHECK(boot(two, DISKS, 3) == 0 && strstr(seen, "TEE ok") && !strstr(seen, "TEE ask 2"), "夹着别的行：不理");
    fresh(36, 34);
    snprintf(two, sizeof two, "%s|%s|%s", wrong, wrong, wrong);
    CHECK(boot(two, DISKS, 3) == 77 && strstr(seen, "TEE FAIL no key") && untouched(), "三次都不对：关机，什么也没动");
    wait_ms_ = 200;
    fresh(36, 34);
    CHECK(boot("", DISKS, 3) == 77 && strstr(seen, "TEE FAIL no key") && untouched(), "没人回话：关机，不照没有密钥的样子开");
    wait_ms_ = 1500;
    fresh(36, 34);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE skipped") && untouched() && !strstr(seen, "orange"), "App 说不用：照老样子");

    puts("不认识的底座：");
    fresh(36, 34), put_file(TEE_LIB.path, "x", 1);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no lib"), "还没开过机的：App 回 tee-skip，照老样子");
    wait_ms_ = 200;
    fresh(36, 34), put_file(TEE_LIB.path, "x", 1);
    CHECK(boot(good, DISKS, 3) == 77 && strstr(seen, "TEE FAIL unsupported"), "开过机的：给了密钥也不用，关机");
    wait_ms_ = 1500;
    fresh(36, 34), put_file(TEE_GK_RC, "service x", 9);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no gk"), "门卫的 .rc 不认识");
    fresh(36, 33);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no old"), "安卓 13 的底座");
    unsigned char keep[32], real[32];
    memcpy(real, TEE_LIB.sha, 32);
    unsigned char *at = memmem(lib, TEE_LIB.size, TEE_NAMES[2][0], strlen(TEE_NAMES[2][0]));
    memcpy(keep, at, 32);
    memcpy(at, "x", 1), sha256(lib, TEE_LIB.size, TEE_LIB.sha), fresh(36, 34);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no lib"), "库里少一个名字：不改");
    memcpy(at, keep, 32);
    memcpy(lib + 20000, TEE_NAMES[1][0], strlen(TEE_NAMES[1][0])), sha256(lib, TEE_LIB.size, TEE_LIB.sha), fresh(36, 34);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no lib"), "多一个名字：也不改");
    if (argc > 2) slurp(argv[1], (char *)lib, TEE_LIB.size + 2); else memset(lib + 20000, 0, strlen(TEE_NAMES[1][0]));
    memcpy(TEE_LIB.sha, real, 32);
    unlink(VMKEYS_SO), fresh(36, 34);
    CHECK(boot("tee-skip", DISKS, 3) == 0 && strstr(seen, "TEE no so"), "没带 vmkeys.so");
    write_file(VMKEYS_SO, "KEYS", 4);
    flag("att", NULL), fresh(36, 34);
    CHECK(boot(good, DISKS, 3) == 77 && strstr(seen, "TEE FAIL att") && untouched(), "没有证书那份：关机");
    flag("att", "ATTDATA");

    puts("重新开始用：");
    const char *img = getenv("DATA_IMG");
    if (img) {
        // 脚本把数据盘挂在 $DATA_AT 摆好东西再卸掉，这里给它一个设备
        flag("rescue", "1"), fresh(36, 34);
        CHECK(boot(good, DISKS, 3) == 0 && strstr(seen, "TEE rescued\n") && strstr(seen, "TEE ok"), "做完说一声");
        fresh(36, 34);
        char *const NO[] = {"system", "vendor"};
        CHECK(boot(good, NO, 2) == 77 && strstr(seen, "TEE FAIL rescue mount"), "没有数据盘：不算做完");
    }
    return bad != 0;
}
