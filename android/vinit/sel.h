// SELinux 严格模式（v162）：用户在 App 里选了「严格」才有 vm.selinux=strict，没有时这里什么也不做，开机和以前完全一样。
// 由 vinit.c 包含，在 setup_root() 之后、切换根目录之前跑一次。规则见 sel/（gen.py 生成 vm.cil），离线测试 sel-test.sh。
//
// 策略怎样装进去：
//   第二阶段 init 先看 /odm、/vendor 里现成的 precompiled_sepolicy，旁边的 *.sha256 和 system 等分区的对得上就直接用；
//   对不上就叫 /system/bin/secilc 把各分区的 .cil 现编一次。GSI、厂商系统配安卓 14 的 vendor 一直是现编的（日志里 0.4–0.7 秒）；
//   原版 14 和 10–13 的整套镜像用现成的。/vendor/etc/selinux/vendor_sepolicy.cil 每次现编都会带上，所以：
//   1. 给 vendor_sepolicy.cil 换成「原文 + 我们的规则」的副本（镜像不改）；
//   2. 把 *.sha256 盖成不一样的，让原版 14、10–13 也现编。
//   规则编不过时 init 会停机，App 下次改用宽容。
//   厂商系统另外加一段「只记录不拦」的名单，见 sel_soft.h。
//
// 标签：vinit 换过的文件是策略加载前建在 tmpfs、initramfs 里的，加载后标签不对。这里先把每个文件「被盖住的原文件」的标签记下来
// （/postinstall/labels），init 一进 early-init 就在 vm_ctl 域里跑 vmsel（vinit 自己的副本，--labels）照单子改回去。
// 单子是从挂载表里算的，以后别处多盖一个文件不用改这里。单子里还有「overlay 到哪 来源…」，见 sel_overlays()。放 /postinstall 的道理见 bpf_maps_rc；安卓 10 没有这个目录，放 /oem（一样是空的）。
//
// App 要认的行：VMSEL begin（只有厂商系统）、VMSEL soft=<数>、VMSEL on labels=<数>、VMSEL labels ok=<数> bad=<数>、VMSEL FAIL <原因>（随后关机，App 改用宽容）
#ifndef SEL_DIR
#define SEL_DIR "/sel"
#endif
#ifndef SEL_MOUNTS
#define SEL_MOUNTS "/proc/self/mountinfo"
#endif
#ifndef SEL_ROOTFS
#define SEL_ROOTFS "rootfs"
#endif
#ifndef SEL_SELF
#define SEL_SELF "/proc/self/exe"
#endif
static const char *const SEL_HOMES[] = { "/postinstall", "/oem" };
static const char *sel_home_dir;
#define SEL_TMP NEWROOT "/debug_ramdisk/sel"

static void sel_fail(const char *why) {
    say("VMSEL FAIL %s (errno %d)", why, errno);
    POWER_OFF();
    for (;;) pause();
}

static int sel_on(void) {
    char v[16] = "";
    return cmdline_get("vm.selinux", v, sizeof v) && !strcmp(v, "strict");
}

// ---- 拷文件 ----

static int sel_copy_fd(int in, int out) {
    char b[16384];
    ssize_t n;
    while ((n = read(in, b, sizeof b)) > 0) if (write(out, b, n) != n) return -1;
    return n < 0 ? -1 : 0;
}

static int sel_cat(int out, const char *src) {
    int in = open(src, O_RDONLY | O_CLOEXEC);
    if (in < 0) return -1;
    int r = sel_copy_fd(in, out), e = errno;
    close(in);
    errno = e;
    return r;
}

// 镜像里的 path 换成「head + 原文 + 换行 + 每个 more[] 的内容 + tail」。不加 append_file 那行注释：# 在 CIL 里不是注释
static void sel_extend(const char *path, const char *copy, const char *const *more, const char *tail) {
    char src[256], dst[256];
    snprintf(src, sizeof src, NEWROOT "%s", path);
    snprintf(dst, sizeof dst, NEWROOT "/debug_ramdisk/%s", copy);
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    int bad = out < 0 || sel_cat(out, src) < 0 || write(out, "\n", 1) != 1;
    for (; !bad && *more; more++) bad = sel_cat(out, *more) < 0 || write(out, "\n", 1) != 1;
    bad = bad || (tail && write(out, tail, strlen(tail)) != (ssize_t)strlen(tail)) || close(out) < 0 || mount(dst, src, NULL, MS_BIND, NULL) < 0;
    if (bad) sel_fail(path);
}

// ---- 挂载表 ----

struct sel_mnt { char *root, *at, *type, *opts; };
static struct sel_mnt sel_m[1024];
static int sel_n;

static void sel_mounts(void) {
    static char buf[512 * 1024];
    sel_n = 0;
    if (slurp(SEL_MOUNTS, buf, sizeof buf) <= 0) sel_fail("mounts");
    char *sl = NULL;
    for (char *l = strtok_r(buf, "\n", &sl); l; l = strtok_r(NULL, "\n", &sl)) {
        char *w[6], *sw = NULL, *dash = strstr(l, " - ");
        int n = 0;
        if (!dash || strchr(l, '\\')) continue;   // 带空格的路径：不是我们挂的
        *dash = 0;
        for (char *t = strtok_r(l, " ", &sw); t && n < 5; t = strtok_r(NULL, " ", &sw)) w[n++] = t;
        if (n < 5 || sel_n == (int)(sizeof sel_m / sizeof *sel_m)) continue;
        char *type = strtok_r(dash + 3, " ", &sw), *src = type ? strtok_r(NULL, " ", &sw) : NULL, *opts = src ? strtok_r(NULL, " ", &sw) : NULL;
        if (type) sel_m[sel_n++] = (struct sel_mnt){ w[3], w[4], type, opts ? opts : "" };
    }
}

static int sel_under(const char *p, const char *dir) {   // p 严格在 dir 里面
    size_t n = strlen(dir);
    return !strcmp(dir, "/") ? p[1] != 0 : !strncmp(p, dir, n) && p[n] == '/';
}

static int sel_ours(const struct sel_mnt *m) { return !strcmp(m->type, "tmpfs") || !strcmp(m->type, SEL_ROOTFS); }

// at（带 NEWROOT 的全路径）被盖住以前的标签：把它所在的那个挂载单独（不带里面的挂载）绑到一边，看同一个位置的文件
static int sel_label(const char *at, char *out, size_t size) {
    const struct sel_mnt *best = NULL;
    for (int i = 0; i < sel_n; i++)
        if (sel_under(at, sel_m[i].at) && (!best || strlen(sel_m[i].at) >= strlen(best->at))) best = &sel_m[i];
    if (!best) return 0;
    // rom_add() 照原目录另搭的一层：里面新加的文件跟着那个目录走
    if (sel_ours(best)) return strcmp(best->at, NEWROOT "/mnt") && strcmp(best->at, NEWROOT "/dev") && sel_label(best->at, out, size);
    char p[512];
    ssize_t n = -1;
    mkdir(SEL_TMP, 0755);
    if (mount(best->at, SEL_TMP, NULL, MS_BIND, NULL) == 0) {
        snprintf(p, sizeof p, SEL_TMP "%s", at + (strcmp(best->at, "/") ? strlen(best->at) : 0));
        n = lgetxattr(p, "security.selinux", out, size - 1);
        umount2(SEL_TMP, MNT_DETACH);
    }
    if (n <= 0) return 0;
    out[n] = 0;
    return !strncmp(out, "u:object_r:", 11) && !strpbrk(out, " \n");
}

// ---- 单子 ----

static FILE *sel_out;
static int sel_count;

static void sel_put(const char *label, const char *path) {
    fprintf(sel_out, "%s %s\n", label, path);
    sel_count++;
}

#define SEL_T(t) "u:object_r:" t ":s0"
static const char *const SEL_DEVS[][2] = {
    {"/dev/loop-control", SEL_T("loop_control_device")}, {"/dev/device-mapper", SEL_T("dm_device")},
    {"/dev/kgsl-3d0", SEL_T("gpu_device")}, {"/dev/vmbuf", SEL_T("gpu_device")},
    {"/dev/dma_heap", SEL_T("dmabuf_heap_device")}, {"/dev/dma_heap/system", SEL_T("dmabuf_system_heap_device")},
    {"/dev/ion", SEL_T("ion_device")}, {"/dev/hvc1", SEL_T("serial_device")},
    // zram.h 在策略加载前建的：init 只会改成 block_device，ueventd 又碰不了还是 tmpfs 的块设备
    {"/dev/block/zram0", SEL_T("ram_device")},
    {"/dev/vmkeys", SEL_T("vm_keys")}, {"/dev/vmkeys/km", SEL_T("vm_keys")}, {"/dev/vmkeys/att", SEL_T("vm_keys")}, {"/dev/vmkeys/gk", SEL_T("vm_keys")},
    {"/dev/binder", SEL_T("binder_device")}, {"/dev/hwbinder", SEL_T("hwbinder_device")}, {"/dev/vndbinder", SEL_T("vndbinder_device")},
};
static const char *const SEL_BASE[] = { "/dev", "/mnt", "/debug_ramdisk", "/second_stage_resources", "/apex", "/metadata", "/proc", "/sys" };

static void sel_covers(void) {
    static char seen[64 * 1024];
    size_t used = 1;
    seen[0] = '\n';
    for (int i = 0; i < sel_n; i++) {
        const char *at = sel_m[i].at, *p = at + strlen(NEWROOT);
        char key[512], label[160];
        if (!sel_under(at, NEWROOT) || !sel_ours(&sel_m[i])) continue;
        int base = 0;
        for (size_t k = 0; k < sizeof SEL_BASE / sizeof *SEL_BASE; k++) base |= !strcmp(p, SEL_BASE[k]) || (k != 1 && sel_under(p, SEL_BASE[k]));
        int n = snprintf(key, sizeof key, "\n%s\n", p);
        if (base || strstr(seen, key) || used + n >= sizeof seen) continue;
        memcpy(seen + used, key + 1, n);
        used += n - 1;
        // 厂商的 my_*：真机上它们的根和里面大多是 system_file。我们用空目录代替的、绑到根目录去的都一样
        if (!strncmp(sel_m[i].root, "/vendor/my_", 11) || !strncmp(p, "/mnt/vendor/my_", 15)) strcpy(label, SEL_T("system_file"));
        // 取出来的厂商配置（rom_do_give）：/vendor/odm 里没有 etc 时，跟着父目录会变成 vendor_file，别的域读不了。策略里这一片本来就写着它
        else if (!strncmp(p, "/vendor/odm/etc", 15) || !strncmp(p, "/odm/etc", 8)) strcpy(label, SEL_T("vendor_configs_file"));
        else if (!sel_label(at, label, sizeof label))
            strcpy(label, !strncmp(p, "/vendor/", 8) || !strncmp(p, "/odm/", 5) ? SEL_T("vendor_configs_file") : SEL_T("system_file"));
        sel_put(label, p);
    }
}

// 手机自带的驱动那个目录：上面按它盖住的目录整个记成了 vendor_file，每个进程都要加载的这几个不是
static void sel_adreno(void) {
    char p[160];
    for (int i = 0; i < adreno_n; i++) {
        snprintf(p, sizeof p, "%s/%s", adreno_dir, adreno_so[i]);
        sel_put(SEL_T("same_process_hal_file"), p);
    }
}

static void sel_nodes(void) {
    char p[320];
    struct stat st;
    for (size_t i = 0; i < sizeof SEL_DEVS / sizeof *SEL_DEVS; i++) {
        snprintf(p, sizeof p, NEWROOT "%s", SEL_DEVS[i][0]);
        if (lstat(p, &st) == 0) sel_put(SEL_DEVS[i][1], SEL_DEVS[i][0]);
    }
    for (int i = 0; i < 8; i++) {
        snprintf(p, sizeof p, NEWROOT "/dev/block/loop%d", i);
        if (lstat(p, &st) == 0) sel_put(SEL_T("loop_device"), p + strlen(NEWROOT));
    }
    // /mnt 这层 tmpfs 里直接建的 my_* 目录
    DIR *d = opendir(NEWROOT "/mnt/vendor");
    struct stat top;
    if (d && fstat(dirfd(d), &top) == 0)
        for (struct dirent *e; (e = readdir(d));) {
            if (strncmp(e->d_name, "my_", 3) || fstatat(dirfd(d), e->d_name, &st, AT_SYMLINK_NOFOLLOW) < 0 || st.st_dev != top.st_dev) continue;
            snprintf(p, sizeof p, "/mnt/vendor/%s", e->d_name);
            sel_put(SEL_T("system_file"), p);
        }
    if (d) closedir(d);
    for (int i = 0; i < sel_n; i++)
        if (!strcmp(sel_m[i].at, NEWROOT "/metadata") && sel_ours(&sel_m[i])) { sel_put(SEL_T("metadata_file"), "/metadata"); break; }
}

// rom_do_overlay() 挂的叠加：内核除了查来读的人，还拿「当初挂它的人」再查一遍底下的文件（ovl_permission）。vinit 是策略加载前挂的，
// 算 kernel，它读不了 /product/overlay 里的资源包（vendor_overlay_file；系统策略写明了不许，不能加规则），谁来读都会失败。
// 所以让 vmsel 照原样重挂一遍：那以后「挂它的人」是 vm_ctl，后一遍不再拦，来读的人照样按自己的域查。
// 厂商的 init 自己叠的那些算 init，它读得了，不用管。
static void sel_overlays(void) {
    static const char KEY[] = "lowerdir=" NEWROOT "/";
    for (int i = 0; i < sel_n; i++) {
        const char *at = sel_m[i].at, *low = strstr(sel_m[i].opts, KEY);
        if (strcmp(sel_m[i].type, "overlay") || !sel_under(at, NEWROOT) || !low) continue;
        int in = 0;
        for (int k = 0; k < sel_n; k++) in |= sel_under(sel_m[k].at, at);
        if (in) { say("VMSEL overlay %s 里面还有别的挂载，没有重挂", at + strlen(NEWROOT)); continue; }
        fprintf(sel_out, "overlay %s ", at + strlen(NEWROOT));
        sel_count++;
        low += sizeof "lowerdir=" - 1;
        for (size_t n = strcspn(low, ","); n;) {   // 每一层前面都有 NEWROOT，切换根以后没有了
            size_t k = strcspn(low, ":,");
            fprintf(sel_out, "%.*s%s", (int)(k - strlen(NEWROOT)), low + strlen(NEWROOT), k < n ? ":" : "\n");
            low += k + (k < n);
            n -= k + (k < n);
        }
    }
}

// ---- 改动 ----

#include "sel_soft.h"

// 控制台换成自己的域，并让 init 最先跑一次 vmsel
static void sel_rc(void) {
    char head[256];
    int hn = snprintf(head, sizeof head, "# vinit：严格模式，先把换过的文件的标签改对\non early-init\n    exec u:r:vm_ctl:s0 root root -- %s/vmsel --labels\n\n", sel_home_dir);
    static const char OLD[] = "seclabel u:r:shell:s0", NEW[] = "seclabel u:r:vm_ctl:s0", COPY[] = NEWROOT "/debug_ramdisk/sel-init.rc";
    static char buf[256 * 1024];
    char src[128];
    snprintf(src, sizeof src, NEWROOT "%s", init_rc());
    ssize_t n = slurp(src, buf, sizeof buf);
    char *s = n > 0 ? strstr(buf, "\nservice " CONSOLE_SVC " ") : NULL, *end = s ? strstr(s + 1, "\n\n") : NULL, *at = s ? strstr(s, OLD) : NULL;
    if (n > 0 && !s) {   // 没改成名字
        s = strstr(buf, "\nservice console ");
        end = s ? strstr(s + 1, "\n\n") : NULL;
        at = s ? strstr(s, OLD) : NULL;
    }
    if (!at || (end && at > end)) { errno = 0; sel_fail("console"); }
    int out = open(COPY, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    const char *rest = at + sizeof OLD - 1;
    if (out < 0 || write(out, head, hn) < 0 || write(out, buf, at - buf) < 0 || write(out, NEW, sizeof NEW - 1) < 0 ||
        write(out, rest, buf + n - rest) != buf + n - rest || close(out) < 0 || mount(COPY, src, NULL, MS_BIND, NULL) < 0) sel_fail("rc");
}

// 现成的策略不能用（里面没有我们的规则）：把它的校验值盖掉
static void sel_no_precompiled(void) {
    static const char *const D[] = { "/odm/etc/selinux", "/vendor/etc/selinux" };
    static const char PRE[] = "precompiled_sepolicy.";
    for (size_t i = 0; i < 2; i++) {
        char p[512];
        snprintf(p, sizeof p, NEWROOT "%s/precompiled_sepolicy", D[i]);
        if (access(p, F_OK) < 0) continue;
        *strrchr(p, '/') = 0;
        DIR *d = opendir(p);
        int done = 0;
        for (struct dirent *e; d && (e = readdir(d));) {
            size_t n = strlen(e->d_name);
            if (strncmp(e->d_name, PRE, sizeof PRE - 1) || n < 7 || strcmp(e->d_name + n - 7, ".sha256")) continue;
            snprintf(p, sizeof p, "%s/%s", D[i], e->d_name);
            done += cover_file_try(p, "sel-sha256", "vinit\n") == 1;
        }
        if (d) closedir(d);
        if (!done) sel_fail("precompiled");
    }
}

// 程序和库不能留在 initramfs 上（标签是整个文件系统一个），也不能放 /debug_ramdisk（不许执行）：另挂一个 tmpfs，拷过去重新绑，绑完摘掉
static void sel_rebind(void) {
    static const char DIR_[] = NEWROOT "/debug_ramdisk/selx";
    int k = 0;
    for (int i = 0; i < sel_n; i++) {
        const char *at = sel_m[i].at;
        struct stat st;
        char dst[128];
        if (strcmp(sel_m[i].type, SEL_ROOTFS) || !sel_under(at, NEWROOT) || lstat(at, &st) < 0 || !S_ISREG(st.st_mode)) continue;
        if (!k) {
            mkdir(DIR_, 0755);
            if (mount("tmpfs", DIR_, "tmpfs", MS_NODEV, "mode=0755,size=64m") < 0) sel_fail("tmpfs");
        }
        snprintf(dst, sizeof dst, "%s/%d", DIR_, k++);
        int out = open(dst, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
        if (out < 0 || sel_cat(out, at) < 0 || fchown(out, st.st_uid, st.st_gid) < 0 || fchmod(out, st.st_mode & 07777) < 0 || close(out) < 0 ||
            mount(dst, at, NULL, MS_BIND, NULL) < 0) sel_fail("copy");
    }
    if (k) { umount2(DIR_, MNT_DETACH); rmdir(DIR_); }
}

// sel_home_dir：vmsel、单子，和 bpf_maps_rc()、rom_soc()、swcodec_ui_rc() 原来绑在这里的程序。这层 tmpfs 会盖住它们，BPF_DIR 里加了新的也要写进来
static const char *const SEL_PROGS[] = { "bpfmaps", "romsoc", "swcodecui" };
static void sel_home(void) {
    char home[64], src[128], dst[128];
    int had[sizeof SEL_PROGS / sizeof *SEL_PROGS];
    for (size_t i = 0; i < sizeof had / sizeof *had; i++) {
        snprintf(src, sizeof src, NEWROOT "/postinstall/%s", SEL_PROGS[i]);
        had[i] = sel_home_dir == SEL_HOMES[0] && access(src, F_OK) == 0;
    }
    snprintf(home, sizeof home, NEWROOT "%s", sel_home_dir);
    if (mount("tmpfs", home, "tmpfs", MS_NODEV, "mode=0755,size=16m") < 0) sel_fail("home");
    for (size_t i = 0; i <= sizeof had / sizeof *had; i++) {
        if (i && !had[i - 1]) continue;
        snprintf(src, sizeof src, "%s", SEL_SELF);
        if (i) snprintf(src, sizeof src, BPF_DIR "/%s", SEL_PROGS[i - 1]);
        snprintf(dst, sizeof dst, "%s/%s", home, i ? SEL_PROGS[i - 1] : "vmsel");
        int out = open(dst, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0755);
        if (out < 0 || sel_cat(out, src) < 0 || fchmod(out, 0755) < 0 || close(out) < 0) sel_fail("home");
    }
}

static void sel_setup(char *const *names, int n) {
    if (!sel_on()) return;
    if (!exists("/system/etc/selinux/plat_sepolicy.cil") || !exists("/vendor/etc/selinux/vendor_sepolicy.cil") || !exists("/system/bin/secilc")) sel_fail("nosplit");
    for (size_t i = 0; i < 2 && !sel_home_dir; i++) if (exists(SEL_HOMES[i])) sel_home_dir = SEL_HOMES[i];
    if (!sel_home_dir) sel_fail("nohome");

    static const struct { const char *name, *type; } DISK[] = {
        {"userdata", "userdata_block_device"}, {"metadata", "metadata_block_device"}, {"misc", "misc_block_device"},
        {"boot", "boot_block_device"}, {"init_boot", "boot_block_device"},
    };
    char disks[1024] = "";
    for (int i = 0; i < n; i++)
        for (size_t k = 0; k < sizeof DISK / sizeof *DISK; k++)
            if (!strcmp(names[i], DISK[k].name))
                snprintf(disks + strlen(disks), sizeof disks - strlen(disks), "/dev/block/ubd%c u:object_r:%s:s0\n", 'a' + i, DISK[k].type);
    parts_contexts(disks, sizeof disks);

    const char *cil[4] = { SEL_DIR "/vm.cil" };
    int more = 1;
    if (old_api == 29) cil[more++] = SEL_DIR "/vm29.cil";
    if (rom_hidl_on) cil[more++] = SEL_DIR "/hidl.cil";   // 见 rom.h 的 rom_hidl()
    const char *const ctx[] = { SEL_DIR "/vm_contexts", NULL }, *const svc[] = { SEL_DIR "/vm_service_contexts", NULL };
    char *soft = rom_on ? sel_soft(cil) : NULL;
    sel_extend("/vendor/etc/selinux/vendor_sepolicy.cil", "sel-vendor.cil", cil, soft);
    free(soft);
    sel_extend("/vendor/etc/selinux/vendor_file_contexts", "sel-file_contexts", ctx, disks);
    if (exists("/vendor/etc/selinux/vendor_service_contexts")) sel_extend("/vendor/etc/selinux/vendor_service_contexts", "sel-service_contexts", svc, NULL);
    sel_no_precompiled();
    sel_rc();
    sel_mounts();
    sel_rebind();
    sel_home();
    sel_mounts();
    char p[128];
    snprintf(p, sizeof p, NEWROOT "%s/labels", sel_home_dir);
    sel_out = fopen(p, "we");
    if (!sel_out) sel_fail("list");
    sel_covers();
    sel_adreno();
    sel_nodes();
    sel_overlays();
    snprintf(p, sizeof p, "%s/vmsel", sel_home_dir);
    sel_put(SEL_T("bpfloader_exec"), p);
    for (size_t i = 0; i < sizeof SEL_PROGS / sizeof *SEL_PROGS; i++) {
        snprintf(p, sizeof p, "/postinstall/%s", SEL_PROGS[i]);
        if (exists(p)) sel_put(SEL_T("bpfloader_exec"), p);
    }
    if (fclose(sel_out) != 0) sel_fail("list");
    say("VMSEL on labels=%d", sel_count);
}

// ---- vmsel --labels：init 在 early-init 里跑，策略已经加载 ----

static int sel_set(const char *path, const char *label, dev_t dev, int depth) {
    struct stat st;
    // 另挂的东西（盖上去的文件、别的分区）有自己的一行，不从这里进去
    if (lstat(path, &st) < 0) return -1;
    if (depth && st.st_dev != dev) return 0;
    if (lsetxattr(path, "security.selinux", label, strlen(label) + 1, 0) < 0) {
        // rom_add() 搭的那层挂成了只读：放开、改、再关上
        if (depth || errno != EROFS || mount(NULL, path, NULL, MS_REMOUNT | MS_NOSUID | MS_NODEV, NULL) < 0) return -1;
        int r = lsetxattr(path, "security.selinux", label, strlen(label) + 1, 0) < 0 ? -1 : sel_set(path, label, st.st_dev, 0);
        mount(NULL, path, NULL, MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL);
        return r;
    }
    if (!S_ISDIR(st.st_mode) || depth > 8) return 0;
    DIR *d = opendir(path);
    int bad = !d;
    for (struct dirent *e; d && (e = readdir(d));) {
        char p[512];
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..") || snprintf(p, sizeof p, "%s/%s", path, e->d_name) >= (int)sizeof p) continue;
        bad |= sel_set(p, label, st.st_dev, depth + 1) < 0;
    }
    if (d) closedir(d);
    return bad ? -1 : 0;
}

// arg = 「到哪 来源:来源…」，见 sel_overlays()。选项和 rom_do_overlay() 的一样
static int sel_again(char *arg) {
    char opt[4096], *low = strchr(arg, ' ');
    if (!low) return -1;
    *low++ = 0;
    if (snprintf(opt, sizeof opt, "redirect_dir=nofollow,userxattr,lowerdir=%s", low) >= (int)sizeof opt) { errno = E2BIG; return -1; }
    // 从 vinit 到这里，厂商的 init 又在它上面或里面挂了东西：卸了会连那些一起带走，不动
    int at = 0, in = 0;
    if (access(SEL_MOUNTS, R_OK) == 0) sel_mounts();
    for (int i = 0; i < sel_n; i++) at += !strcmp(sel_m[i].at, arg), in += sel_under(sel_m[i].at, arg);
    if (at > 1 || in) { errno = EBUSY; return -1; }
    return umount2(arg, MNT_DETACH) < 0 || mount("vm", arg, "overlay", MS_RDONLY, opt) < 0 ? -1 : 0;
}

static int sel_labels(const char *list) {
    static char buf[256 * 1024];
    int ok = 0, bad = 0;
    if (slurp(list, buf, sizeof buf) <= 0) { say("VMSEL labels ok=0 bad=1 (list, errno %d)", errno); return 1; }
    char *save = NULL;
    for (char *l = strtok_r(buf, "\n", &save); l; l = strtok_r(NULL, "\n", &save)) {
        char *p = strchr(l, ' ');
        if (!p) continue;
        *p++ = 0;
        if ((!strcmp(l, "overlay") ? sel_again(p) : sel_set(p, l, 0, 0)) == 0) ok++;
        else if (bad++ < 8) say("VMSEL label %s %s errno %d", l, p, errno);
    }
    say("VMSEL labels ok=%d bad=%d", ok, bad);
    return bad ? 1 : 0;
}

static int sel_main(void) {
    char list[64], self[64];
    size_t i = 0;
    do {
        snprintf(list, sizeof list, "%s/labels", SEL_HOMES[i]);
        snprintf(self, sizeof self, "%s/vmsel", SEL_HOMES[i]);
    } while (access(list, F_OK) < 0 && ++i < 2);
    int r = sel_labels(list);
    unlink(list);
    unlink(self);
    return r;
}
