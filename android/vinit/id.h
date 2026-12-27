// 手机信息（v161）：用户在 App 里定的型号、序列号这些写在 initramfs 的 /id/props 里，这里追加到 init 最后读的那份 build.prop。
// 没有这个文件时，下面的函数除了找一次文件什么也不做。由 vinit.c 包含（在 rom.h 后面），离线测试 id-test.sh。
//
//   vmid 1                     第一行，版本
//   prop <名字>=<值>            名字只认下面的单子
//   fpr-keep                   改 brand、name、device 时必须有：先把系统原来的指纹固定住，做不到就不改这几个
//   imei <15 位>               打开虚拟基带，见 id_modem()
//   reset-ssaid                这次开机删掉 android_id 的存档
//   end                        最后一行，没有就是文件不全
//
// 和 /rom/plan 不同：这里有什么不对都不停机。文件有一处不对就整份不用，追加不上就少改几项。
// 日志只写名字和条数，不写值。App 要认的行：id ok|warn props= file= fpr=、id names …、id skipped (原因)、id ssaid reset|skipped、
// modem ok api= lib=、modem skipped (原因)
//
// 为什么是「最后读的那份」：init 把各分区的 build.prop 依次读进一张表，同名的后读的算，ro.* 也一样。顺序是
// system → system_ext → vendor → odm → product，一加、OPPO 的 system 后面还有 my_*，我们的 my_company 差不多最后。
// 标准布局的厂商系统（rom_std）没有 my_*，和 GSI 一样写 product：rom_props_std() 已经绑过一份，这里接在它后面再绑一层。
// 读这些文件的是 system 里的 init，所以路径看 system 的版本：30 及以前 /product/build.prop，31 起 /product/etc/build.prop。
// 不写进 vendor 那份：那里按 vendor_init 查权限，被拒时 init 会把名字和值一起打进日志。
#ifndef ID_PROPS
#define ID_PROPS "/id/props"
#endif
#define ID_BYTES 8192
#define ID_MAX 48
#define ID_VALUE 91   // 不是 ro.* 的属性最多这么长

static struct { char *name, *value; } id_p[ID_MAX];
static int id_on, id_n, id_fpr, id_ssaid;
static char id_imei[16];

// ---- 读文件 ----

// 五个名字的一组：ro.product.<分区>.<哪一个>
static int id_product(const char *s, const char *parts, const char *props) {
    char w[24];
    size_t n = strcspn(s, ".");
    if (s[n] == '.') {
        if (snprintf(w, sizeof w, " %.*s ", (int)n, s) >= (int)sizeof w || !strstr(parts, w)) return 0;
        s += n + 1;
    }
    return snprintf(w, sizeof w, " %s ", s) < (int)sizeof w && strstr(props, w) != NULL;
}

// 厂商系统按品牌、代号、芯片开关功能，改了开不了机或者会崩，所以那边只有几个
static int id_allowed(const char *s, int maker) {
    static const char *const BOTH[] = { "ro.product.marketname", "ro.serialno", "ro.boot.serialno" };
    static const char *const OURS[] = { "ro.build.product", "ro.product.board", "ro.soc.model", "ro.soc.manufacturer", "ro.build.display.id", "gsm.version.baseband" };
    for (size_t i = 0; i < sizeof BOTH / sizeof *BOTH; i++) if (!strcmp(s, BOTH[i])) return 1;
    if (maker && !strcmp(s, "ro.vendor.oplus.market.name")) return 1;
    for (size_t i = 0; !maker && i < sizeof OURS / sizeof *OURS; i++) if (!strcmp(s, OURS[i])) return 1;
    if (strncmp(s, "ro.product.", 11)) return 0;
    return maker ? id_product(s + 11, " product odm vendor system_ext bootimage ", " model ")
                 : id_product(s + 11, " product odm vendor system_ext ", " model brand manufacturer device name ");
}

// 拼指纹用的三个，和跟着代号走的 ro.build.product
static int id_in_fpr(const char *s) {
    const char *last = strrchr(s, '.');
    return !strcmp(s, "ro.build.product") || (!strncmp(s, "ro.product.", 11) && (!strcmp(last, ".brand") || !strcmp(last, ".device") || !strcmp(last, ".name")));
}

static int id_secret(const char *name) { return !strcmp(name, "ro.serialno") || !strcmp(name, "ro.boot.serialno"); }

// 15 位，最后一位是校验位，不能全是 0
static int id_imei_ok(const char *s) {
    int sum = 0, any = 0;
    for (int i = 0; i < 15; i++) {
        if (s[i] < '0' || s[i] > '9') return 0;
        int d = s[i] - '0';
        any |= d;
        if (i & 1 && (d *= 2) > 9) d -= 9;
        sum += d;
    }
    return !s[15] && any && sum % 10 == 0;
}

// 一行。返回 NULL 表示没问题，否则是原因（不带值）
static const char *id_line(char *s, int no) {
    static char why[80];
    snprintf(why, sizeof why, "line %d", no);
    if (!strcmp(s, "fpr-keep")) { id_fpr = 1; return NULL; }
    if (!strcmp(s, "reset-ssaid")) { id_ssaid = 1; return NULL; }
    if (!strncmp(s, "imei ", 5)) {
        if (id_imei[0] || !id_imei_ok(s + 5)) return "imei";
        memcpy(id_imei, s + 5, 16);
        return NULL;
    }
    char *name = s + 5, *v = strchr(s, '=');
    if (strncmp(s, "prop ", 5) || !v) return why;
    *v++ = 0;
    if (strspn(name, "abcdefghijklmnopqrstuvwxyz_.") != strlen(name)) return why;   // 不像名字的不打出来
    size_t n = strlen(v);
    if (!id_allowed(name, rom_on)) { snprintf(why, sizeof why, "name %.60s", name); return why; }
    // init 会把值里的 ${…} 当成属性名展开，首尾的空格会被去掉
    if (!n || n > ID_VALUE || v[0] == ' ' || v[n - 1] == ' ' || strchr(v, '$')) { snprintf(why, sizeof why, "value %.60s", name); return why; }
    for (int i = 0; i < id_n; i++) if (!strcmp(id_p[i].name, name)) { snprintf(why, sizeof why, "twice %.60s", name); return why; }
    if (id_n == ID_MAX) return "many";
    id_p[id_n].name = name;
    id_p[id_n++].value = v;
    return NULL;
}

static const char *id_parse(char *text, ssize_t n) {
    int no = 0, end = 0;
    if (n < 0) return "size";
    for (ssize_t i = 0; i < n; i++) if (text[i] != '\n' && (text[i] < ' ' || text[i] > '~')) return "chars";
    char *s = text;
    for (char *eol; (eol = strchr(s, '\n')); s = eol + 1) {
        const char *why = NULL;
        *eol = 0;
        if (end) return "end";
        if (++no == 1) why = strcmp(s, "vmid 1") ? "version" : NULL;
        else if (!strcmp(s, "end")) end = 1;
        else why = id_line(s, no);
        if (why) return why;
    }
    if (!end || *s) return "end";
    for (int i = 0; i < id_n; i++) if (!id_fpr && id_in_fpr(id_p[i].name)) return "fpr";
    return NULL;
}

// setup_root() 一开始调：要先知道是不是厂商系统
static void id_load(void) {
    static char text[ID_BYTES + 2];
    ssize_t n = slurp(ID_PROPS, text, sizeof text);
    if (n == -1 && errno == ENOENT) return;
    const char *why = id_parse(text, n);
    if (!why && rom_root < 0 && (rom_root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC)) < 0) why = "write";
    if (!why) { id_on = 1; return; }
    say("id skipped (%s)", why);
    id_n = id_ssaid = 0;
    id_imei[0] = 0;
}

// ---- 系统原来的指纹 ----
// 原版和谷歌的 GSI 不写 ro.build.fingerprint，init 用 brand/name/device 等拼出来。改了这三个，指纹就跟着变，包管理会当成系统升级，
// 每次都清掉所有应用的代码缓存。所以照 init 的办法把原来的算出来，写死成 ro.build.fingerprint。这份固定的是系统自己的指纹，不是别的手机的。
// 算出来的要和 product 自带的 ro.product.build.fingerprint 一样才算数（它是编译时写进去的同一个值），不一样说明哪里没算对，就不改这三个。

static struct { char key[56], val[160]; } id_k[40];
static int id_nk;

static char *id_key(const char *a, const char *b, const char *c) {
    char k[56];
    snprintf(k, sizeof k, "%s%s%s", a, b, c);
    for (int i = 0; i < id_nk; i++) if (!strcmp(id_k[i].key, k)) return id_k[i].val;
    if (id_nk == (int)(sizeof id_k / sizeof *id_k)) return id_k[0].val;   // 走不到
    strcpy(id_k[id_nk].key, k);
    return id_k[id_nk++].val;
}

// 读一份，表里有的名字换成它的值。没有这个文件返回 0
static int id_scan(const char *path) {
    static char buf[256 * 1024];
    char p[32];
    int f = rom_file(rom_root, path);
    if (f < 0) return 0;
    ssize_t n = slurp(rom_fd(f, p), buf, sizeof buf);
    close(f);
    char *save, *v;
    for (char *l = n > 0 ? strtok_r(buf, "\n", &save) : NULL; l; l = strtok_r(NULL, "\n", &save)) {
        l += strspn(l, " \t");
        size_t k = strlen(l);
        while (k && strchr(" \t\r", l[k - 1])) l[--k] = 0;
        if (*l == '#' || !(v = strchr(l, '='))) continue;
        for (k = v - l; k && strchr(" \t", l[k - 1]);) k--;
        v += 1 + strspn(v + 1, " \t");
        for (int i = 0; i < id_nk; i++)
            if (strlen(id_k[i].key) == k && !strncmp(id_k[i].key, l, k)) snprintf(id_k[i].val, sizeof id_k[i].val, "%s", v);
    }
    return 1;
}

static void id_scan_part(const char *part, int old) {
    char p[64];
    snprintf(p, sizeof p, "/%s/etc/build.prop", part);
    if (!old && id_scan(p)) return;
    snprintf(p, sizeof p, "/%s/build.prop", part);
    id_scan(p);
}

static const char *const ID_THREE[] = { "brand", "name", "device" };

// 返回原来的指纹；"" = 镜像自己写了，不用管；NULL = 对不上
static const char *id_fingerprint(int sdk) {
    static const char *const FROM[] = { "", "product.", "product_services.", "odm.", "vendor.", "system_ext.", "system." };   // 前面的优先
    static char fp[600];
    static const char *const V[] = { "ro.build.version.release_or_codename", "ro.build.version.release" };
    int old = sdk && sdk <= 30;
    char *whole = id_key("ro.build.fingerprint", "", ""), *product = id_key("ro.product.build.fingerprint", "", "");
    char *order = id_key("ro.product.property_source_order", "", ""), *id = id_key("ro.build.id", "", "");
    char *inc = id_key("ro.build.version.incremental", "", ""), *type = id_key("ro.build.type", "", ""), *tags = id_key("ro.build.tags", "", "");
    char *three[3] = { 0 }, *rel[2] = { id_key(V[0], "", ""), id_key(V[1], "", "") };
    for (int i = 0; i < 3; i++) for (size_t k = 0; k < sizeof FROM / sizeof *FROM; k++) id_key("ro.product.", FROM[k], ID_THREE[i]);

    if (old) id_scan("/system/etc/prop.default");
    id_scan("/system/build.prop");
    id_scan_part("system_ext", old);
    id_scan("/system_dlkm/etc/build.prop");
    id_scan("/vendor/default.prop");
    id_scan("/vendor/build.prop");
    id_scan("/vendor_dlkm/etc/build.prop");
    id_scan("/odm_dlkm/etc/build.prop");
    id_scan_part("odm", 0);
    id_scan_part("product", old);
    if (sdk == 29) id_scan_part("product_services", old);

    if (whole[0]) return "";
    if (!product[0] || order[0]) return NULL;   // 自己定了先看哪个分区的没见过，不猜
    for (int i = 0; i < 3; i++) {
        for (size_t k = 0; k < sizeof FROM / sizeof *FROM && !(three[i] && three[i][0]); k++) three[i] = id_key("ro.product.", FROM[k], ID_THREE[i]);
        if (!three[i][0]) return NULL;
    }
    for (int i = 0; i < 2; i++) {   // 11 以前用后一个
        snprintf(fp, sizeof fp, "%s/%s/%s:%s/%s/%s:%s/%s", three[0], three[1], three[2], rel[i], id[0] ? id : "unknown", inc, type, tags);
        if (!strcmp(fp, product)) return fp;
    }
    return NULL;
}

// ---- 写 ----

// 新根里的 |path| 后面接上 text：拷到 /debug_ramdisk 再绑回去，镜像不改。做不成返回 -1，原来的没有动过
static int id_append(const char *path, const char *copy, const char *text, size_t n, mode_t mode) {
    char p[32], dst[64];
    snprintf(dst, sizeof dst, "/debug_ramdisk/%s", copy);
    int old = rom_file(rom_root, path), c = -1;
    if (old >= 0 && rom_write(dst, old, text, n) == 0) c = rom_open(dst, O_PATH);
    int r = c < 0 || chmod(rom_fd(c, p), mode) < 0 ? -1 : rom_mount(c, rom_open(path, O_PATH)), e = errno;
    if (c >= 0) close(c);
    if (old >= 0) close(old);
    errno = e;
    return r;
}

// my_company 的那份。两个路径各是各的挂载，要分别盖
static int id_company(const char *text, size_t n) {
    static const char A[] = COMPANY "/build.prop", B[] = "/my_company/build.prop";
    int f = rom_file(rom_root, A);
    if (f < 0) return rom_company() || errno != ENOENT ? -1 : rom_write(A, -1, text, n);   // 还没有这个文件，目录在 /mnt 的 tmpfs 里
    close(f);
    if (id_append(A, "id-company.prop", text, n, 0644) < 0) return -1;
    if ((f = rom_file(rom_root, B)) < 0) return 0;   // 没绑这个路径
    close(f);
    return id_append(B, "id-company2.prop", text, n, 0644);
}

// prop_overrides() 最后调：extra 是它拼好的那一段（固定要加的和 vm.prop），接在身份后面，用户用 vm.prop 给的仍然算数。
// 写两份：system 垫底，product（厂商系统是 my_company）是最后读的。这两份带着序列号，权限 0600，和真手机上的 /system/build.prop 一样；
// my_company 那份厂商的程序可能会直接读，保持 0644，所以不放序列号，反正没有别的文件写它
static void id_props(const char *extra, size_t used) {
    static char all[ID_BYTES + 4096], plain[ID_BYTES + 4096], buf[256 * 1024];
    const char *fpr = NULL, *how = "none", *last = NULL;
    char names[420];
    size_t a = 0, o = 0, k = 0;
    int count = 0, r = -1, f;
    if (!id_on || !id_n) return;
    f = rom_file(rom_root, "/system/build.prop");
    char p[32];
    int sdk = f >= 0 && slurp(rom_fd(f, p), buf, sizeof buf) > 0 ? prop_int(buf, "ro.build.version.sdk") : 0;
    if (f >= 0) close(f);
    int three = 0;
    for (int i = 0; i < id_n; i++) three |= id_in_fpr(id_p[i].name);
    if (three) {
        fpr = id_fingerprint(sdk);
        how = !fpr ? "dropped" : *fpr ? "kept" : "had";
    }
    for (int i = 0; i < id_n; i++) {
        if (!fpr && id_in_fpr(id_p[i].name)) continue;
        a += snprintf(all + a, sizeof all - a, "%s=%s\n", id_p[i].name, id_p[i].value);
        if (!id_secret(id_p[i].name)) o += snprintf(plain + o, sizeof plain - o, "%s=%s\n", id_p[i].name, id_p[i].value);
        count++;
    }
    if (fpr && *fpr) a += snprintf(all + a, sizeof all - a, "ro.build.fingerprint=%s\n", fpr);
    if (used > 2048 || a + used > sizeof all) { say("id skipped (many)"); return; }   // 走不到：文件最多 8 KB，那一段最多 2 KB
    memcpy(all + a, extra, used);
    memcpy(plain + o, extra, used);

    if (rom_on && !rom_std && id_company(plain, o + used) == 0) last = COMPANY "/build.prop", r = 0;
    if (!last) {
        const char *const F[] = { "/product/etc/build.prop", "/product/build.prop", "/product_services/build.prop" };
        int i = sdk && sdk <= 30 ? 1 : 0;
        if (sdk == 29 && (f = rom_file(rom_root, F[2])) >= 0) { close(f); i = 2; }   // 10 在 product 后面还读这个
        r = id_append(F[i], "id-product.prop", all, a + used, 0600);
        if (r < 0 && !i) r = id_append(F[++i], "id-product.prop", all, a + used, 0600);
        if (r == 0) last = F[i];
    }
    int s = id_append("/system/build.prop", "id-system.prop", all, a + used, 0600);
    if (r < 0 && s < 0) { say("id skipped (write)"); return; }
    say("id %s props=%d file=%s fpr=%s", r < 0 || s < 0 ? "warn" : "ok", count, r < 0 ? "/system/build.prop" : last, how);
    for (int i = 0; i < id_n; i++) {
        if (!fpr && id_in_fpr(id_p[i].name)) continue;
        if (k + strlen(id_p[i].name) + 2 > sizeof names) { say("id names%s", names); k = 0; }
        k += snprintf(names + k, sizeof names - k, " %s", id_p[i].name);
    }
    if (k) say("id names%s", names);
}

// android_id 由系统给每个应用、每个用户各算一个，存在这个文件里；没有就重新生成。/data 挂好以后、system_server 起来以前删。
// 0 是主用户，10 起是另开的用户和工作资料，999 是有的厂商的应用双开
static void id_reset(void) {
    char rc[1024] = "\non post-fs-data\n";
    static const int USER[] = { 0, 10, 11, 12, 999 };
    if (!id_on || !id_ssaid) return;
    size_t n = strlen(rc);
    for (size_t i = 0; i < sizeof USER / sizeof *USER; i++)
        for (int b = 0; b < 2; b++) n += snprintf(rc + n, sizeof rc - n, "    rm /data/system/users/%d/settings_ssaid.xml%s\n", USER[i], b ? ".fallback" : "");
    say("id ssaid %s", id_append(init_rc(), "id-init.rc", rc, n, 0644) < 0 ? "skipped" : "reset");
}

// ---- 虚拟基带 ----
// vendor 自带的 libgoldfish-rild 带上 -m5001 就去连主机的 vsock 5001，那一头是渲染器里的 AT 应答器（android/gfx/modem_at.cpp）。
// 平时这个服务是停掉的、VINTF 清单里的基带接口也删了（见 setup_root）。用户打开时三件事一起变：写 vendor.rild.libargs、不停服务、不删清单，
// 有一件做不成就都照平时的来。
//
// 安卓 14 的 vendor 不向基带要 IMEI：libril-modem-lib.so 的 RefRadioModem::getImei 直接回一个写死的号。换成用户的那个，长度一样。
// 原串必须前后都是 0、整个文件里只有一处才换；换的是 tmpfs 里的副本，要能执行，所以不能放 /debug_ramdisk。标签的道理和 libui 一样。
#define MODEM_LIB "/vendor/lib64/libril-modem-lib.so"
#define MODEM_RC "/vendor/etc/init/rild_goldfish.rc"
#define MODEM_OLD "867400022047199"

// 1 = 换了，0 = 没有这个串、不止一处或者不是单独的一个串（没动）
static int modem_fix(unsigned char *b, size_t n, const char *imei) {
    unsigned char *at = memmem(b, n, MODEM_OLD, 15);
    if (!at || at == b || at[-1] || at + 15 >= b + n || at[15] || memmem(at + 1, n - (at + 1 - b), MODEM_OLD, 15)) return 0;
    memcpy(at, imei, 15);
    return 1;
}

static int modem_lib(void) {
    static const char LIB[] = NEWROOT MODEM_LIB, DIR_[] = NEWROOT "/debug_ramdisk/modem", COPY[] = NEWROOT "/debug_ramdisk/modem/lib.so";
    struct stat st;
    if (lstat(LIB, &st) < 0 || !S_ISREG(st.st_mode) || st.st_size < 16 || st.st_size > 8 << 20) return 0;
    unsigned char *b = malloc(st.st_size + 2);
    if (!b) return 0;
    int ok = slurp(LIB, (char *)b, st.st_size + 2) == st.st_size && modem_fix(b, st.st_size, id_imei);
    if (ok) {
        mkdir(DIR_, 0755);
        ok = mount("tmpfs", DIR_, "tmpfs", MS_NODEV, "mode=0755,size=9m") == 0;
        if (ok) {
            ok = write_file(COPY, b, st.st_size) == 0 && chown(COPY, st.st_uid, st.st_gid) == 0 && chmod(COPY, st.st_mode & 07777) == 0 &&
                 mount(COPY, LIB, NULL, MS_BIND, NULL) == 0;
            umount2(DIR_, MNT_DETACH);
        }
        rmdir(DIR_);
    }
    free(b);
    return ok;
}

// setup_root() 里、停服务和删清单以前调。返回 1 = 开着基带
static int id_modem(void) {
    static const char ARGS[] = "vendor.rild.libargs=-m5001\n", RC[] = "\non early-init\n    restorecon " MODEM_LIB "\n";
    static char buf[256 * 1024];
    if (!id_on || !id_imei[0]) return 0;
    if (rom_on) { say("modem skipped (rom)"); return 0; }
    int api = slurp(NEWROOT "/vendor/build.prop", buf, sizeof buf) > 0 ? prop_sdk(buf) : 0;
    if (api != 33 && api != 34) { say("modem skipped (api %d)", api); return 0; }
    if (slurp(NEWROOT MODEM_RC, buf, sizeof buf) <= 0 || !strstr(buf, "service vendor.ril-daemon ")) { say("modem skipped (rc)"); return 0; }
    // 前两步做了、后面没做成也不要紧：服务停着就没有人读这个属性，库没换时恢复一次标签什么也不变
    if (id_append("/vendor/build.prop", "id-vendor.prop", ARGS, sizeof ARGS - 1, 0644) < 0 ||
        (api == 34 && id_append(init_rc(), "id-modem.rc", RC, sizeof RC - 1, 0644) < 0)) { say("modem skipped (prop)"); return 0; }
    if (api == 34 && !modem_lib()) { say("modem skipped (lib)"); return 0; }
    say("modem ok api=%d lib=%s", api, api == 34 ? "patched" : "stock");
    return 1;
}
