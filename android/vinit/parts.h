// 底层分区：真手机上有的 metadata、misc、frp（docs/partitions.md）。由 vinit.c 包含。
// App 建好一个盘（Parts.java，GPT，三个分区），排在最后，vm.disks 里叫 parts。没有它、或者哪里不对，/metadata 照旧用 tmpfs，开机和以前一样：
// 这里的任何一步都不许 die()。App 认的行：VMPARTS on …、VMPARTS FAIL <原因>（App 停了以后把盘删掉，下次重建）。
//
//   metadata  挂到 /metadata。系统在里面记 aconfig 的开关、更新和回滚的进度；KernelSU 也在里面留东西
//   misc      系统给引导程序留话的地方（bootloader_message）。App 就是引导程序，停了以后去看
//   frp       OEM 解锁开关和防盗数据，由 system_server 读写（ro.frp.pst）
#include <stdint.h>

#ifndef PARTS_OPTS   // 离线测试可以换。断电（App 被杀）也不能坏：数据也走日志、1 秒落一次盘；出了错变只读，不许 panic
#define PARTS_OPTS "data=journal,commit=1,errors=remount-ro"
#endif
enum { PARTS_META, PARTS_MISC, PARTS_FRP, PARTS_N };
static const char *const PARTS_NAME[PARTS_N] = { "metadata", "misc", "frp" };
static const char *const PARTS_LABEL[PARTS_N] = { "metadata_block_device", "misc_block_device", "frp_block_device" };
static int parts_no[PARTS_N], parts_ready;   // 第几个分区；parts_ready：三个都在，/metadata 也挂好了
static char parts_disk;                      // ubd 后面的字母
static dev_t parts_dev[PARTS_N];
static int parts_frp;                        // frp 的权限有人管了，可以告诉系统它在哪

static int parts_is(const char *name) { return !strcmp(name, "parts"); }

static void parts_fail(const char *why) {
    int e = errno;
    parts_ready = 0;
    say("VMPARTS FAIL %s（errno %d）", why, e);
}

static uint32_t parts_le(const unsigned char *b) { return b[0] | b[1] << 8 | b[2] << 16 | (uint32_t)b[3] << 24; }

// 分区表里三个名字各是第几个。App 每次开机前核对过整张表，这里只找名字，不对就说哪里
static const char *parts_table(const char *dev) {
    static unsigned char b[512 + 128 * 128];
    int fd = open(dev, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return "盘打不开";
    ssize_t n = pread(fd, b, sizeof b, 512);
    close(fd);
    if (n != (ssize_t)sizeof b) return "盘读不了";
    if (memcmp(b, "EFI PART", 8) || parts_le(b + 72) != 2 || parts_le(b + 80) != 128 || parts_le(b + 84) != 128) return "没有分区表";
    for (int i = 0; i < 128; i++) {
        const unsigned char *e = b + 512 + i * 128;
        char name[37] = "";
        for (int k = 0; k < 36; k++) name[k] = e[57 + 2 * k] ? '?' : (char)e[56 + 2 * k];
        for (int k = 0; k < PARTS_N; k++) if (!strcmp(name, PARTS_NAME[k]) && !parts_no[k] && i < 15) parts_no[k] = i + 1;
    }
    for (int k = 0; k < PARTS_N; k++) if (!parts_no[k]) return "分区表里少了分区";
    return NULL;
}

// ext4 的超级块：-1 读不了或者不是 ext4，1 内核发现过里面有错，0 好的
static int parts_ext4(const char *dev) {
    unsigned char b[1024];
    int fd = open(dev, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = pread(fd, b, sizeof b, 1024);
    close(fd);
    if (n != (ssize_t)sizeof b || b[0x38] != 0x53 || b[0x39] != 0xef) return -1;
    return b[0x3a] & 2 ? 1 : 0;
}

// /data 还没有格式化过：全新的，或者刚恢复出厂。读不了的不算
static int parts_fresh(char *const names[], int n) {
    for (int i = 0; i < n; i++) {
        if (strcmp(names[i], "userdata")) continue;
        char dev[64];
        unsigned char b[2];
        snprintf(dev, sizeof dev, DEV_DIR "/ubd%c", 'a' + i);
        int fd = open(dev, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return 0;
        ssize_t r = pread(fd, b, 2, 1024 + 0x38);
        close(fd);
        return r == 2 && (b[0] != 0x53 || b[1] != 0xef);
    }
    return 0;
}

static int parts_zero(const char *dev) {
    static const char z[65536];
    int fd = open(dev, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t r;
    while ((r = write(fd, z, sizeof z)) > 0) { }
    int bad = r < 0 && errno != ENOSPC;
    bad |= fsync(fd) < 0;
    close(fd);
    return bad ? -1 : 0;
}

// 清空一个目录，目录自己留着。不跟着符号链接走，也不出这个文件系统；at 关在里面。keep = 顶层不删的那个名字
static void parts_empty(int at, dev_t fs, int depth, const char *keep) {
    struct stat st;
    DIR *d = at < 0 ? NULL : fdopendir(at);
    if (!d) { if (at >= 0) close(at); return; }
    if (depth < 16 && fstat(dirfd(d), &st) == 0 && st.st_dev == fs)
        for (struct dirent *e; (e = readdir(d));) {
            if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..") || (keep && !strcmp(e->d_name, keep))) continue;
            if (unlinkat(dirfd(d), e->d_name, 0) == 0 || (errno != EISDIR && errno != EPERM)) continue;
            parts_empty(openat(dirfd(d), e->d_name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC), fs, depth + 1, NULL);
            unlinkat(dirfd(d), e->d_name, AT_REMOVEDIR);
        }
    closedir(d);
}

// 做到一半的更新、回滚，不留到下一次开机：以前 /metadata 是内存盘，每次都是空的；我们的 /data 没有检查点可退，也没有另一份系统可换，
// 留着的话系统会照它去合并、去回滚，开不了机。aconfig、vold 的别的东西、ksu 都不动
static void parts_leftovers(int fresh) {
    static const char *const DIRS[] = { "ota", "gsi", "apex" };
    struct stat st;
    int top = open(NEWROOT "/metadata", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (top < 0 || fstat(top, &st) < 0) { if (top >= 0) close(top); return; }
    if (fresh) { parts_empty(top, st.st_dev, 0, "lost+found"); return; }
    for (size_t i = 0; i < sizeof DIRS / sizeof *DIRS; i++) parts_empty(openat(top, DIRS[i], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC), st.st_dev, 1, NULL);
    int v = openat(top, "vold", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (v >= 0) { unlinkat(v, "checkpoint", 0); close(v); }
    close(top);
}

// main() 挂完别的分区以后调：返回 1 = /metadata 已经挂上真的分区
static int parts_mount(char *const names[], int n) {
    int i = 0;
    while (i < n && !parts_is(names[i])) i++;
    if (i == n) return 0;
    char dev[64], p[PARTS_N][80];
    const char *at = NEWROOT "/metadata";
    parts_disk = 'a' + i;
    snprintf(dev, sizeof dev, DEV_DIR "/ubd%c", parts_disk);
    errno = 0;
    const char *why = parts_table(dev);
    if (why) { parts_fail(why); return 0; }
    for (int k = 0; k < PARTS_N; k++) {
        struct stat st;
        snprintf(p[k], sizeof p[k], "%s%d", dev, parts_no[k]);
        if (stat(p[k], &st) < 0 || !S_ISBLK(st.st_mode)) { parts_fail("内核没有认出分区"); return 0; }
        parts_dev[k] = st.st_rdev;
    }
    errno = 0;
    int bad = parts_ext4(p[PARTS_META]);
    if (bad) { parts_fail(bad < 0 ? "metadata 不是 ext4" : "metadata 有错"); return 0; }
    int fresh = parts_fresh(names, n);
    // 上一份 /data 的防盗数据不能留给新的：恢复出厂以后机主要进得去
    if (fresh && (parts_zero(p[PARTS_FRP]) < 0 || parts_zero(p[PARTS_MISC]) < 0)) { parts_fail("frp 清不掉"); return 0; }
    // 来源写成 /dev/block/…：关机时 init 照这个开头找要卸的盘，和真手机一样卸干净
    char src[80];
    snprintf(src, sizeof src, DEV_DIR "/block/ubd%c%d", parts_disk, parts_no[PARTS_META]);
    mkdir(DEV_DIR "/block", 0755);
    if (mknod(src, S_IFBLK | 0600, parts_dev[PARTS_META]) < 0 && errno != EEXIST) snprintf(src, sizeof src, "%s", p[PARTS_META]);
    if (mount(src, at, "ext4", MS_NOATIME | MS_NOSUID | MS_NODEV, PARTS_OPTS) < 0) { parts_fail("metadata 挂不上"); return 0; }
    chmod(at, 0755);
    parts_leftovers(fresh);
    errno = 0;
    if (parts_ext4(p[PARTS_META])) {   // 挂的时候、清的时候才发现的
        umount2(at, MNT_DETACH);
        parts_fail("metadata 有错");
        return 0;
    }
    parts_ready = 1;
    say("VMPARTS on metadata=ubd%c%d misc=ubd%c%d frp=ubd%c%d%s", parts_disk, parts_no[0], parts_disk, parts_no[1], parts_disk, parts_no[2], fresh ? " 新的" : "");
    return 1;
}

// 新根的 /dev/block 建好以后：节点和按名字的链接。frp 给 system_server（uid 1000）读写，别的只有 root
static void parts_nodes(void) {
    for (int k = 0; parts_ready && k < PARTS_N; k++) {
        char d[64], p[128], l[128];
        snprintf(d, sizeof d, "/dev/block/ubd%c%d", parts_disk, parts_no[k]);
        snprintf(p, sizeof p, NEWROOT "%s", d);
        snprintf(l, sizeof l, NEWROOT "/dev/block/by-name/%s", PARTS_NAME[k]);
        int frp = k == PARTS_FRP;
        if ((mknod(p, S_IFBLK | 0600, parts_dev[k]) < 0 && errno != EEXIST) || (frp && (chown(p, 1000, 1000) < 0 || chmod(p, 0660) < 0))
            || (symlink(d, l) < 0 && errno != EEXIST)) say("VMPARTS warn %s：%s", PARTS_NAME[k], strerror(errno));
    }
}

// setup_root() 里、改属性之前：ueventd 冷启动会把没写规则的块设备改回只有 root 能用。规则加上了才告诉系统 frp 在哪，
// 不然 system_server 每次都去碰一个打不开的设备
static void parts_rules(void) {
    static const char *const UE[] = { "/vendor/etc/ueventd.rc", "/vendor/ueventd.rc" };   // 安卓 10 是后面那个
    char r[100];
    if (!parts_ready) return;
    for (size_t i = 0; i < sizeof UE / sizeof *UE && !parts_frp; i++) {
        if (!exists(UE[i])) continue;
        int w = snprintf(r, sizeof r, "/dev/block/ubd%c%-12d 0660   system     system\n", parts_disk, parts_no[PARTS_FRP]);
        append_file(UE[i], "ueventd-parts.rc", r, w);
        parts_frp = 1;
    }
    if (!parts_frp) say("VMPARTS warn 没有 ueventd.rc，frp 不给系统用");
    // 一加的 init、vold 每挂一次盘就往这里记一行，真手机上是一个分区。给个空目录，不做假分区
    if (rom_on && !rom_std && mkdir(NEWROOT "/mnt/vendor/oplusreserve", 0771) == 0 && chown(NEWROOT "/mnt/vendor/oplusreserve", 0, 1000) < 0) say("chown oplusreserve：%s", strerror(errno));
}

// prop_overrides() 拼好它那一段以后调；返回新的长度
static size_t parts_props(char *out, size_t sz, size_t used) {
    if (!parts_frp) return used;
    int w = snprintf(out + used, sz - used, "ro.frp.pst=/dev/block/by-name/frp\n");
    if (w < 0 || (size_t)w >= sz - used) { out[used] = 0; return used; }
    return used + w;
}

// fstab 里的 misc：uncrypt、init 靠它找到往哪里给引导程序留话。没有这一行时它们只是报错
static const char *parts_fstab(void) { return parts_ready ? "/dev/block/by-name/misc /misc emmc defaults defaults\n" : ""; }

// sel.h：file_contexts 里补上三个分区的标签
static void parts_contexts(char *out, size_t sz) {
    for (int k = 0; parts_ready && k < PARTS_N; k++)
        snprintf(out + strlen(out), sz - strlen(out), "/dev/block/ubd%c%d u:object_r:%s:s0\n", parts_disk, parts_no[k], PARTS_LABEL[k]);
}
