// 安全密钥服务和门卫（android/docs/tee.md）。分两件事，互不相干：
//   1. vm.rkp=0：不声明「向谷歌远程领证书」的接口（IRemotelyProvisionedComponent）。虚拟机里的是样品，谷歌不认，领一次失败一次。
//   2. initramfs 里有 /tee/on：这台有自己的根密钥。向 App 要来，分成三把，放进新根的 /dev/vmkeys（内存里，每次开机重写）：
//      km = 包密钥文件的 32 字节 + 包认证私钥的 32 字节，只有 keymint（nobody）能读；att = App 包好的证书和私钥；gk = 门卫的 32 字节。
//      keymint 换上 vmkeys.so，安卓 14 起的系统门卫换成 vmgk。根密钥本身不留在虚拟机里，不进命令行，不进日志。
// 都没有时这里什么也不做：老的虚拟机和以前一样。
// 有根密钥的虚拟机，哪一步不成都不往下开机（TEE FAIL，关机）：照没有密钥的样子开起来，旧密钥会全部读不出来，锁屏密码也对不上。
// 认不认识底座在要密钥之前就看：不认识（TEE no）又还没开过机，App 回 tee-skip，这台就照老样子。
#include <termios.h>

#ifndef TEE_DIR
#define TEE_DIR "/tee"
#endif
#ifndef VMKEYS_SO
#define VMKEYS_SO "/vmkeys.so"
#endif
#ifndef VMGK_PROG
#define VMGK_PROG "/vmgk"
#endif
#ifndef TEE_CONSOLE
#define TEE_CONSOLE "/dev/console"
#endif
#ifndef TEE_WAIT_MS
#define TEE_WAIT_MS 60000
#endif

struct tee_file { const char *path; size_t size; unsigned char sha[32]; };   // 认识的底座文件
static struct tee_file TEE_LIB = {"/vendor/lib64/libpuresoftkeymasterdevice.so", 139304, {
    0xa0, 0x70, 0x97, 0xfd, 0x6a, 0xe6, 0x76, 0x96, 0xad, 0xf3, 0x17, 0xf3, 0x61, 0x0d, 0x20, 0x77,
    0xcc, 0x9d, 0xf2, 0x57, 0x16, 0xb4, 0x3d, 0x9b, 0xfc, 0xbf, 0x11, 0x97, 0x33, 0x72, 0x84, 0xd5}};
static struct tee_file TEE_BIN = {"/vendor/bin/hw/android.hardware.security.keymint-service", 135696, {
    0xaf, 0x99, 0x10, 0x7e, 0x0a, 0xd2, 0x20, 0xab, 0x78, 0xb9, 0x55, 0xfe, 0x76, 0x1a, 0x88, 0x28,
    0x37, 0xb7, 0x4e, 0x47, 0x82, 0x0a, 0x07, 0x2c, 0xfc, 0x6b, 0xdc, 0x5a, 0x55, 0xd0, 0x0d, 0x3d}};
#define TEE_CERT_SO "/vendor/lib64/libsoft_attestation_cert.so"
#define TEE_KM_RC "/vendor/etc/init/android.hardware.security.keymint-service.rc"
#define TEE_KM_XML "/vendor/etc/vintf/manifest/android.hardware.security.keymint-service.xml"
#define TEE_GK_BIN "/vendor/bin/hw/android.hardware.gatekeeper@1.0-service.software"
#define TEE_GK_RC "/vendor/etc/init/android.hardware.gatekeeper@1.0-service.software.rc"
#define TEE_GK_XML "/vendor/etc/vintf/manifest/android.hardware.gatekeeper@1.0-service.software.xml"
static const char TEE_KM_OLD[] = "service vendor.keymint-default /vendor/bin/hw/android.hardware.security.keymint-service\n    class early_hal\n    user nobody\n";
static const char TEE_GK_OLD[] = "service vendor.gatekeeper-1-0 " TEE_GK_BIN "\n    class hal\n    user system\n    group system\n";
enum { TEE_RKP_OFF = 0x117bc };   // keymint 的 main()：把远程领证书的接口登记给 servicemanager 的那条 bl
static const uint32_t TEE_RKP_FROM = 0x940006a9, TEE_RKP_TO = 0x2a1f03e0;   // bl AServiceManager_addService → mov w0, wzr（登记成了）
// 改一个字母，名字就只有 vmkeys.so 里有了（见 vmkeys.c）
static const char *const TEE_NAMES[][2] = {
    {"_ZN9keymaster29SerializeIntegrityAssuredBlobE", "_ZN9keymaster29SerializeIntegrityAssuredVlobE"},
    {"_ZN9keymaster31DeserializeIntegrityAssuredBlobE", "_ZN9keymaster31DeserializeIntegrityAssuredVlobE"},
    {"_ZN9keymaster22FullUpgradeSoftKeyBlobE", "_ZN9keymaster22FullUpgradeSoftKeyVlobE"},
};
static int tee_on;   // 这次开机用上了自己的密钥

static __attribute__((noreturn)) void tee_fail(const char *why) {
    say("TEE FAIL %s", why);
    sync();
    usleep(300000);   // 让 App 读到这一行
    POWER_OFF();
    for (;;) pause();
}

static void tee_clear(void *p, size_t n) {
    for (volatile unsigned char *v = p; n--;) *v++ = 0;
}

// 读进来并核对是不是认识的那一份；不是返回 NULL
static unsigned char *tee_load(const struct tee_file *f) {
    char p[256];
    unsigned char sum[32], *b = malloc(f->size + 2);
    snprintf(p, sizeof p, NEWROOT "%s", f->path);
    if (!b) return NULL;
    if (slurp(p, (char *)b, f->size + 2) == (ssize_t)f->size) {
        sha256(b, f->size, sum);
        if (!memcmp(sum, f->sha, sizeof sum)) return b;
    }
    free(b);
    return NULL;
}

// 改好的一份盖上去。/debug_ramdisk 不许执行，所以另挂一小块
static int tee_cover(const struct tee_file *f, const unsigned char *b) {
    static const char DIR_[] = NEWROOT "/debug_ramdisk/tee", COPY[] = NEWROOT "/debug_ramdisk/tee/f";
    char p[256];
    struct stat st;
    snprintf(p, sizeof p, NEWROOT "%s", f->path);
    if (stat(p, &st) < 0) return -1;
    mkdir(DIR_, 0755);
    if (mount("tmpfs", DIR_, "tmpfs", MS_NODEV, "mode=0755,size=1m") < 0) return -1;
    int ok = write_file(COPY, b, f->size) == 0 && chown(COPY, st.st_uid, st.st_gid) == 0 && chmod(COPY, st.st_mode & 07777) == 0 &&
             mount(COPY, p, NULL, MS_BIND, NULL) == 0;
    umount2(DIR_, MNT_DETACH);
    rmdir(DIR_);
    return ok ? 0 : -1;
}

static int tee_same(const char *path, const char *want) {
    char p[256], buf[1024];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    ssize_t n = slurp(p, buf, sizeof buf);
    while (n > 0 && buf[n - 1] == '\n') n--;
    size_t w = strlen(want);
    while (w && want[w - 1] == '\n') w--;
    return n == (ssize_t)w && !memcmp(buf, want, w);
}

static void tee_uncover(const char *path) {
    char p[256];
    snprintf(p, sizeof p, NEWROOT "%s", path);
    umount2(p, MNT_DETACH);
}

// ---- 1. 不声明远程领证书 ----
// 清单和程序要么都改、要么都不改：清单里没有、程序还去登记，servicemanager 不收，keymint 就起不来
static void tee_rkp(int old) {
    char v[8] = "";
    if (!cmdline_get("vm.rkp", v, sizeof v) || strcmp(v, "0")) return;
    static char xml[8192], out[sizeof xml], rc[1024];
    int gone = 0;
    uint32_t w = 0;
    unsigned char *b = old ? NULL : tee_load(&TEE_BIN);
    const char *why = NULL;
    if (b) memcpy(&w, b + TEE_RKP_OFF, 4);
    if (!b || w != TEE_RKP_FROM) why = "不认识的 keymint";
    else if (!tee_same(TEE_KM_RC, TEE_KM_OLD)) why = "不认识的 .rc";
    else if (slurp(NEWROOT TEE_KM_XML, xml, sizeof xml) <= 0 || (hals_strip(xml, out, "IRemotelyProvisionedComponent", &gone), gone != 1) || !strstr(out, "IKeyMintDevice/default")) why = "不认识的清单";
    if (!why) {
        memcpy(b + TEE_RKP_OFF, &TEE_RKP_TO, 4);
        snprintf(rc, sizeof rc, "%s    seclabel u:r:hal_keymint_default:s0\n\non early-init\n    restorecon %s\n", TEE_KM_OLD, TEE_BIN.path);
        // .rc 先换：只换了它也没事（写的就是原来的域），程序换了清单没换成也一样能起（少登记一个，没人等它）
        if (cover_file_try(TEE_KM_RC, "keymint.rc", rc) != 1) why = "换不了 .rc";
        else if (tee_cover(&TEE_BIN, b) < 0) { tee_uncover(TEE_KM_RC); why = "换不了 keymint"; }
        else if (cover_file_try(TEE_KM_XML, "keymint.xml", out) != 1) { tee_uncover(TEE_BIN.path); tee_uncover(TEE_KM_RC); why = "换不了清单"; }
    }
    free(b);
    if (why) say("rkp skipped（%s）", why);
    else say("rkp off");
}

// ---- 2. 这台自己的密钥 ----

// HKDF 的展开那一步（根密钥本来就是随机的，不用提取）：HMAC-SHA256(根, 名字 + 1)。名字改了旧密钥就全读不出来，不许改
static void tee_derive(const unsigned char root[32], const char *name, unsigned char out[32]) {
    unsigned char in[128], mid[96];
    size_t n = strlen(name);
    memset(in, 0x36, 64);
    memset(mid, 0x5c, 64);
    for (int i = 0; i < 32; i++) { in[i] ^= root[i]; mid[i] ^= root[i]; }
    memcpy(in + 64, name, n);
    in[64 + n] = 1;
    sha256(in, 65 + n, mid + 64);
    sha256(mid, sizeof mid, out);
    tee_clear(in, sizeof in);
    tee_clear(mid, sizeof mid);
}

static int tee_hex(const char *s, unsigned char *out, int n) {
    for (int i = 0; i < 2 * n; i++) {
        int c = s[i], v = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
        if (v < 0) return -1;
        out[i / 2] = i & 1 ? out[i / 2] | v : v << 4;
    }
    return 0;
}

// 控制台上读一行带这个开头的；别的行（用户正好在敲的）不理。0 = 读到了
static int tee_line(int fd, const char *const heads[], char *line, size_t size) {
    size_t used = 0;
    for (long end = now_ms() + TEE_WAIT_MS, left; (left = end - now_ms()) > 0;) {
        struct pollfd p = {fd, POLLIN, 0};
        char c;
        if (poll(&p, 1, left) <= 0) continue;
        if (read(fd, &c, 1) != 1) { usleep(20000); continue; }
        if (c != '\n' && c != '\r') {
            if (used < size - 1) line[used++] = c;
            continue;
        }
        line[used] = 0;
        used = 0;
        for (int i = 0; heads[i]; i++)
            if (!strncmp(line, heads[i], strlen(heads[i]))) return 0;
    }
    return -1;
}

// 问 App。why 不是空的 = 这台用不了（TEE no），只等 tee-skip。1 = 要到了根密钥，0 = 照老样子，-1 = 没回话
static int tee_ask(const char *why, unsigned char root[32]) {
    static const char *const ANY[] = {"tee-key ", "tee-skip", NULL}, *const SKIP[] = {"tee-skip", NULL};
    char line[128];
    int r = -1, fd = open(TEE_CONSOLE, O_RDWR | O_NOCTTY | O_CLOEXEC);
    struct termios old, t;
    if (fd < 0) return -1;
    int tty = tcgetattr(fd, &old) == 0;
    if (tty) {   // 关掉回显再问：不然密钥会跟着日志出去
        t = old;
        t.c_lflag &= ~(ECHO | ECHOE | ECHOK | ECHONL);
        if (tcsetattr(fd, TCSAFLUSH, &t) < 0) { close(fd); return -1; }
    }
    for (int i = 1; r < 0 && i <= 3; i++) {
        if (why) say("TEE no %s", why);
        else say("TEE ask %d", i);
        if (tee_line(fd, why ? SKIP : ANY, line, sizeof line)) break;
        unsigned char sum[32], want[4];
        if (!strncmp(line, "tee-skip", 8)) r = 0;
        else if (strlen(line) == 8 + 64 + 8 && !tee_hex(line + 8, root, 32) && !tee_hex(line + 72, want, 4)) {
            sha256(root, 32, sum);
            if (!memcmp(sum, want, 4)) r = 1;   // 传岔了就再要一次
        }
    }
    tee_clear(line, sizeof line);
    if (tty) tcsetattr(fd, TCSAFLUSH, &old);
    close(fd);
    return r;
}

static int tee_sdk(void) {
    static char buf[64 * 1024];
    return slurp(NEWROOT "/system/build.prop", buf, sizeof buf) > 0 ? prop_int(buf, "ro.build.version.sdk") : 0;
}

// 每个名字正好有一处才改；改不全返回 -1
static int tee_rename(unsigned char *b, size_t n) {
    for (size_t i = 0; i < sizeof TEE_NAMES / sizeof *TEE_NAMES; i++) {
        size_t k = strlen(TEE_NAMES[i][0]);
        unsigned char *at = memmem(b, n, TEE_NAMES[i][0], k);
        if (!at || memmem(at + 1, b + n - at - 1, TEE_NAMES[i][0], k)) return -1;
        memcpy(at, TEE_NAMES[i][1], k);
    }
    return 0;
}

static int tee_put(const char *name, const void *data, size_t n, uid_t uid) {
    char p[128];
    snprintf(p, sizeof p, NEWROOT "/dev/vmkeys/%s", name);
    return write_file(p, data, n) == 0 && chown(p, uid, uid) == 0 && chmod(p, 0400) == 0 ? 0 : -1;
}

// 根密钥打不开、用户点了「重新开始用」：锁屏密码和旧密钥反正都解不开了，连记录一起清掉，应用和照片都留着。
// 只在挂得上数据分区时做，做完说一声，App 才把 /tee/rescue 撤掉；删到一半断了，下次开机从头再来
static int tee_wipe(const char *path, const char *part) {
    char p[512];
    struct stat st;
    if (lstat(path, &st) < 0) return errno == ENOENT ? 0 : -1;
    if (!S_ISDIR(st.st_mode)) return unlink(path);
    DIR *d = opendir(path);
    if (!d) return -1;
    int bad = 0;
    for (struct dirent *e; (e = readdir(d));) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..") || (part && !strstr(e->d_name, part))) continue;
        snprintf(p, sizeof p, "%s/%s", path, e->d_name);
        bad |= tee_wipe(p, NULL) < 0;
    }
    closedir(d);
    if (!part) bad |= rmdir(path) < 0;
    return bad ? -1 : 0;
}

static void tee_rescue(const char *dev) {
    static const char AT[] = NEWROOT "/debug_ramdisk/data";
    // 目录、只删名字里带这个的（空 = 里面的全删，目录本身留着：标签和权限是系统定的）
    static const char *const GONE[][2] = {
        {"/system", "locksettings.db"}, {"/system", "gatekeeper."}, {"/system", "password.key"}, {"/system", "gesture.key"}, {"/system", "recoverablekeystore.db"},
        {"/system_de/0/spblob", ""}, {"/misc/keystore", ""}, {"/misc/gatekeeper", ""}, {"/vendor/vmgk", ""}};
    char p[256];
    int bad = 0;
    mkdir(AT, 0755);
    if (!dev || mount(dev, AT, detect_fs(dev), MS_NOATIME | MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL) < 0) tee_fail("rescue mount");
    for (size_t i = 0; i < sizeof GONE / sizeof *GONE; i++) {
        snprintf(p, sizeof p, "%s%s", AT, GONE[i][0]);
        bad |= tee_wipe(p, GONE[i][1]) < 0;
    }
    sync();
    if (umount2(AT, 0) < 0 || bad) tee_fail("rescue");
    rmdir(AT);
    say("TEE rescued");
}

static void tee_setup(char *const names[], int n, int old) {
    if (access(TEE_DIR "/on", F_OK) < 0) return;
    static char att[65536];
    unsigned char root[32] = {0}, k[64];
    int aidl = tee_sdk() >= 34;   // 安卓 14 起的 gatekeeperd 先找 AIDL 的；更老的只认底座那份
    unsigned char *b = old ? NULL : tee_load(&TEE_LIB);
    const char *why = old ? "old" : !b || tee_rename(b, TEE_LIB.size) ? "lib" : !exists(TEE_CERT_SO) ? "cert"
        : access(VMKEYS_SO, R_OK) < 0 || access(VMGK_PROG, R_OK) < 0 ? "so" : aidl && (!tee_same(TEE_GK_RC, TEE_GK_OLD) || !exists(TEE_GK_BIN) || !exists(TEE_GK_XML)) ? "gk" : NULL;
    int r = tee_ask(why, root);
    if (r < 0) tee_fail(why ? "unsupported" : "no key");
    if (r == 0) { free(b); say("TEE skipped"); return; }

    ssize_t an = slurp(TEE_DIR "/att", att, sizeof att);
    if (an <= 0) tee_fail("att");
    mkdir(NEWROOT "/dev/vmkeys", 0711);
    tee_derive(root, "vm keymint blob 1", k);
    tee_derive(root, "vm keymint att 1", k + 32);
    int bad = tee_put("km", k, sizeof k, 9999 /* nobody */) | tee_put("att", att, an, 9999);
    tee_derive(root, "vm gatekeeper 1", k);
    if (aidl) bad |= tee_put("gk", k, 32, 1000 /* system */);
    tee_clear(root, sizeof root);
    tee_clear(k, sizeof k);
    if (bad) tee_fail("write");

    chmod(VMKEYS_SO, 0644);
    chmod(VMGK_PROG, 0755);
    if (tee_cover(&TEE_LIB, b) < 0 || mount(VMKEYS_SO, NEWROOT TEE_CERT_SO, NULL, MS_BIND, NULL) < 0) tee_fail("bind");
    free(b);
    if (aidl) {
        static const char RC[] = "service vendor.gatekeeper-1-0 " TEE_GK_BIN "\n    class hal\n    user system\n    group system\n    seclabel u:r:hal_gatekeeper_default:s0\n\n"
            "on post-fs-data\n    mkdir /data/vendor/vmgk 0700 system system\n";
        static const char XML[] = "<manifest version=\"1.0\" type=\"device\">\n    <hal format=\"aidl\">\n        <name>android.hardware.gatekeeper</name>\n"
            "        <version>1</version>\n        <fqname>IGatekeeper/default</fqname>\n    </hal>\n</manifest>\n";
        if (mount(VMGK_PROG, NEWROOT TEE_GK_BIN, NULL, MS_BIND, NULL) < 0 || cover_file_try(TEE_GK_RC, "gatekeeper.rc", RC) != 1 ||
            cover_file_try(TEE_GK_XML, "gatekeeper.xml", XML) != 1) tee_fail("gatekeeper");
    }
    if (access(TEE_DIR "/rescue", F_OK) == 0) {
        char dev[32] = "";
        for (int i = 0; i < n; i++)
            if (!strcmp(names[i], "userdata")) snprintf(dev, sizeof dev, DEV_DIR "/ubd%c", 'a' + i);
        tee_rescue(*dev ? dev : NULL);
    }
    tee_on = 1;
    say("TEE ok keymint%s", aidl ? " gatekeeper" : "");
}

static void tee_start(char *const names[], int n) {
    static char buf[256 * 1024];
    int old = slurp(NEWROOT "/vendor/build.prop", buf, sizeof buf) > 0 && old_api_of(prop_sdk(buf));   // 安卓 10–13 的底座：没有 keymint，或者是另一份
    tee_rkp(old);
    tee_setup(names, n, old);
}

// 引导状态照实说：没有验证过、没有锁
static size_t tee_props(char *out, size_t size, size_t used) {
    static const char P[] = "ro.boot.verifiedbootstate=orange\nro.boot.flash.locked=0\nro.boot.vbmeta.device_state=unlocked\n";
    if (!tee_on) return used;
    if (used + sizeof P > size) die("属性太多");
    memcpy(out + used, P, sizeof P);
    return used + sizeof P - 1;
}
