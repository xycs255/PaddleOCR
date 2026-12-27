// 给合成服务（SurfaceFlinger）多留一个周期（docs/refresh-rate.md §8）：vinit.c 包含它。App 带了 vm.sf.depth=<一个周期几纳秒> 时，
// 在 prop_overrides() 拼的那一段后面加七条属性，原版系统写进 system 和 vendor 的 build.prop，厂商系统还经 rom_props() 写进 my_company 的。
//
// 平时合成服务在屏幕刷新前 1 个周期少 1 毫秒才动手，上一帧还没画完，这一帧就整个不做了。提前到 1.5 个周期，它看的是再前面那一帧。
//
// 这七条要么全写要么全不写，写以前先查。合成服务见到按时长设的，又见到按偏移设的（*_phase_offset_ns），就当场中止，再起还是一样，
// 开不了机；自己带了时长的系统是厂商调好的，不去盖它；程序里没有这几个名字的，写了也没人看。
// 只看得到各分区的 build.prop：开机脚本里 setprop 的、/data 里的模块（KernelSU 的 system.prop）加的看不到，那时用安全模式开，App 不带这个参数。
//
// vm.sf.depth=0 不设；没有这个参数时一个字都不写，日志也没有。vm.sf.tight=1 是紧的一档：两个时长加起来不到 3 个周期，
// 每个窗口就不会多拿一块缓冲（合成服务按 ceil((sf + app) / 周期) - 1 算，平时是 2 块，不紧的是 3 块）。

#define SFT_ON "debug.sf.use_phase_offsets_as_durations"
static const char *const SFT_SF[] = { "debug.sf.late.sf.duration", "debug.sf.early.sf.duration", "debug.sf.earlyGl.sf.duration" };
static const char *const SFT_APP[] = { "debug.sf.late.app.duration", "debug.sf.early.app.duration", "debug.sf.earlyGl.app.duration" };
#define SFT_BIN "/system/bin/surfaceflinger"
#define SFT_BYTES (1024 * 1024)

static char sft_why[300];

// 这个名字在，就不能写。k 是等号前面的
static int sft_clash(const char *k, size_t n) {
    static const char *const FATAL[] = { "ro.surface_flinger.vsync_event_phase_offset_ns", "ro.surface_flinger.vsync_sf_event_phase_offset_ns" };
    static const char SF[] = "debug.sf.", OFF[] = "phase_offset", NS[] = "_ns", DUR[] = ".duration", EXP[] = ".duration.experimental";
#define ENDS(s) (n >= sizeof s - 1 && !memcmp(k + n - (sizeof s - 1), s, sizeof s - 1))
    for (int i = 0; i < 2; i++) if (n == strlen(FATAL[i]) && !memcmp(k, FATAL[i], n)) return 1;
    if (n < sizeof SF - 1 || memcmp(k, SF, sizeof SF - 1)) return 0;
    if (n == sizeof SFT_ON - 1 && !memcmp(k, SFT_ON, n)) return 1;
    k += sizeof SF - 1, n -= sizeof SF - 1;
    return (memmem(k, n, OFF, sizeof OFF - 1) && ENDS(NS)) || ENDS(DUR) || ENDS(EXP);
#undef ENDS
}

static int sft_file(int root, const char *path, int deep);

// 一段 build.prop 的内容（会改它）。能写返回 0；不能写返回 -1，原因在 sft_why。root 小于 0：不看它 import 的
static int sft_text(int root, const char *from, char *text, int deep) {
    char *save;
    for (char *l = strtok_r(text, "\r\n", &save); l; l = strtok_r(NULL, "\r\n", &save)) {
        l += strspn(l, " \t");
        if (*l == '#') continue;
        if (!strncmp(l, "import ", 7) && root >= 0) {   // 照 init 的：import <文件> [只要哪些]。带 ${…} 的是按机型挑的，这里没有那个机型
            char *p = l + 7 + strspn(l + 7, " \t");
            p[strcspn(p, " \t")] = 0;
            if (*p == '/' && !strchr(p, '$') && sft_file(root, p, deep + 1) < 0) return -1;
            continue;
        }
        size_t n = strcspn(l, "=");
        if (!l[n]) continue;
        while (n && strchr(" \t", l[n - 1])) n--;
        if (!sft_clash(l, n)) continue;
        snprintf(sft_why, sizeof sft_why, "%s 里有 %.*s", from, (int)(n > 120 ? 120 : n), l);
        return -1;
    }
    return 0;
}

// 没有这个文件是 0；有却读不全的，不知道里面写了什么，算不能写
static int sft_file(int root, const char *path, int deep) {
    struct stat st = { 0 };
    char p[32];
    int f = rom_file(root, path), r = -1;
    if (f < 0 && (errno == ENOENT || errno == ENOTDIR)) return 0;
    char *b = f >= 0 && deep < 4 && !fstat(f, &st) && st.st_size < SFT_BYTES ? malloc(st.st_size + 2) : NULL;
    if (b && st.st_size && slurp(rom_fd(f, p), b, st.st_size + 2) != st.st_size) { free(b); b = NULL; }
    if (!b) snprintf(sft_why, sizeof sft_why, "读不了 %s", path);
    else r = st.st_size ? sft_text(root, path, b, deep) : 0;
    free(b);
    if (f >= 0) close(f);
    return r;
}

// 各分区的都看：根目录、/system、/vendor、/mnt/vendor 下面每个目录里的。不写死有哪些分区，每家厂商不一样
static int sft_props(int root) {
    static const char *const TOP[] = { "/", "/system", "/vendor", "/mnt/vendor" };
    static const char *const MORE[] = { "/system/etc/prop.default", "/vendor/default.prop", "/default.prop", "/system/build.prop", "/vendor/build.prop" };
    char p[400];
    for (size_t i = 0; i < sizeof MORE / sizeof *MORE; i++) if (sft_file(root, MORE[i], 0) < 0) return -1;
    for (size_t i = 0; i < sizeof TOP / sizeof *TOP; i++) {
        int fd = rom_openat(root, TOP[i], O_RDONLY | O_DIRECTORY), bad = 0;
        DIR *d = fd < 0 ? NULL : fdopendir(fd);
        if (!d) { if (fd >= 0) close(fd); continue; }
        for (struct dirent *e; !bad && (e = readdir(d));) {
            if (e->d_name[0] == '.' || (e->d_type != DT_DIR && e->d_type != DT_LNK && e->d_type != DT_UNKNOWN)) continue;
            for (int j = 0; j < 2 && !bad; j++) {
                snprintf(p, sizeof p, "%s/%s%s/build.prop", i ? TOP[i] : "", e->d_name, j ? "/etc" : "");
                bad = sft_file(root, p, 0) < 0;
            }
        }
        closedir(d);
        if (bad) return -1;
    }
    return 0;
}

// 程序里七个名字都有吗。分块读，不用 mmap：读盘出错时是返回错误，不是信号
static int sft_known(int root) {
    static char b[65536 + 64];
    const char *want[7] = { SFT_ON, SFT_SF[0], SFT_SF[1], SFT_SF[2], SFT_APP[0], SFT_APP[1], SFT_APP[2] };
    char p[32];
    int f = rom_file(root, SFT_BIN), fd = f < 0 ? -1 : open(rom_fd(f, p), O_RDONLY | O_CLOEXEC), seen = 0;
    size_t have = 0;
    ssize_t r = 0;
    if (f >= 0) close(f);
    while (fd >= 0 && seen != 0x7f && (r = read(fd, b + have, sizeof b - have)) > 0) {
        have += r;
        for (char *s = b; (s = memmem(s, b + have - s, "debug.sf.", 9)); s += 9)
            for (int i = 0; i < 7; i++) {
                size_t n = strlen(want[i]) + 1;   // 连结尾的 0：后面还有字的是别的名字
                if ((size_t)(b + have - s) >= n && !memcmp(s, want[i], n)) seen |= 1 << i;
            }
        size_t keep = have < 63 ? have : 63;   // 最长的名字带 0 是 40 个字节，跨在两块中间的下一轮再看
        memmove(b, b + have - keep, keep);
        have = keep;
    }
    if (fd >= 0) close(fd);
    if (seen == 0x7f) return 0;
    if (fd < 0 || r < 0) snprintf(sft_why, sizeof sft_why, "读不了 " SFT_BIN);
    else for (int i = 0; i < 7; i++) if (!(seen & 1 << i)) { snprintf(sft_why, sizeof sft_why, SFT_BIN " 里没有 %s", want[i]); break; }
    return -1;
}

static int sft_check(int root, const char *out, size_t used) {
    static char b[ROM_BYTES + 4096];
    char *build = malloc(SFT_BYTES), p[32];
    size_t n;
    int f = rom_file(root, "/system/build.prop");
    int sdk = f >= 0 && build && slurp(rom_fd(f, p), build, SFT_BYTES) > 0 ? prop_int(build, "ro.build.version.sdk") : 0;
    free(build);
    if (f >= 0) close(f);
    if (sdk < 34 || old_api) { snprintf(sft_why, sizeof sft_why, "安卓 14 以上才行，这个是 %d", old_api ? old_api : sdk); return -1; }
    // 这次开机我们自己要写的也算：用户用 vm.prop 给的、厂商计划里的
    memcpy(b, out, used), b[used] = 0;
    if (sft_text(-1, "启动参数", b, 0) < 0) return -1;
    rom_collect("prop", b, &n), b[n] = 0;
    if (sft_text(-1, "厂商计划", b, 0) < 0) return -1;
    return sft_props(root) < 0 || sft_known(root) < 0 ? -1 : 0;
}

// prop_overrides() 拼好它那一段以后调；返回新的长度。放不下也是整组不写
static size_t sf_timing(char *out, size_t sz, size_t used) {
    char v[32], t[4] = "", add[512], *end;
    if (!cmdline_get("vm.sf.depth", v, sizeof v)) return used;
    if (!strcmp(v, "0")) { say("sf timing off"); return used; }
    long p = strtol(v, &end, 10), sf, app;
    cmdline_get("vm.sf.tight", t, sizeof t);
    int tight = !strcmp(t, "1"), n = 0, root = -1;
    sft_why[0] = 0;
    if (*end || v[0] < '0' || v[0] > '9' || p < 4000000 || p >= 13333333) snprintf(sft_why, sizeof sft_why, "周期 %s 不对", v);   // 250 到 75 Hz
    else if ((root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC)) < 0) snprintf(sft_why, sizeof sft_why, "打不开新根");
    else sft_check(root, out, used);
    if (root >= 0) close(root);
    sf = tight ? p * 13 / 10 : (p * 3 + 1) / 2;
    app = tight ? p * 17 / 10 - 200000 : p * 2 - 1000000;
    if (!sft_why[0]) {
        n = snprintf(add, sizeof add, SFT_ON "=1\n");
        for (int i = 0; i < 3; i++) n += snprintf(add + n, sizeof add - n, "%s=%ld\n%s=%ld\n", SFT_SF[i], sf, SFT_APP[i], app);
        if ((size_t)n >= sz - used) snprintf(sft_why, sizeof sft_why, "别的属性太多，放不下");
    }
    if (sft_why[0]) { say("sf timing skipped（%s）", sft_why); return used; }
    memcpy(out + used, add, n + 1);
    say("sf timing ok period=%ld sf=%ld app=%ld tight=%d", p, sf, app, tight);
    return used + n;
}
