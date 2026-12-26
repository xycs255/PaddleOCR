// 压缩内存：vinit.c 里包含它。App 带了 vm.zram=<MB>（和 zram.num_devices=1，没有它内核里就没有 zram）时，在交给 init 之前把 /dev/block/zram0
// 建成交换区，虚拟机里很久没用的匿名内存就能压缩了放着，腾出来的给文件缓存。
//
// 为什么不等厂商的脚本来建：一加的在开机完成以后才建（真机日志里约 32 秒，那时文件缓存已经在来回丢），按它自己的大小；它看到已经建好的，
// 改大小和 swapon 都会失败，只打几行日志。原版安卓不建：我们换掉的 fstab 里没有它。
// 路径要是 /dev/block/zram0：lmkd 和厂商都按这个名字在 /proc/swaps 里找。
//
// 压缩是要用 CPU 的（以前回收只丢干净的文件页，几乎不用），主要在内核线程 kswapd0 里做，它默认哪个核都去，会和桌面抢。所以建成以后让它只用
// 前一半的核，和 rom.h 给后台应用的一样。要内存的线程自己动手的那份（直接回收）管不了，多不多看日志里 cohost: profile mem 的 direct 和 stalls：
// 变多了就是前一半的核不够 kswapd0 用。
//
// 建不成不影响开机：说一声就往下走，和没有这个参数一样。

#include <sys/swap.h>

#ifndef ZRAM_SYS   // 离线测试换成临时目录
#define ZRAM_SYS NEWROOT "/sys/block/zram0"
#endif
#ifndef ZRAM_DEV
#define ZRAM_DEV NEWROOT "/dev/block/zram0"
#endif
#ifndef ZRAM_SWAPON
#define ZRAM_SWAPON(dev) swapon(dev, 0)
#endif
#ifndef ZRAM_PROC
#define ZRAM_PROC "/proc"
#endif
#ifndef ZRAM_NCPU
#define ZRAM_NCPU rom_ncpu()
#endif
#ifndef ZRAM_AFFINITY   // 用裸的系统调用：不用管 C 库的 cpu_set_t
#define ZRAM_AFFINITY(pid, set, size) syscall(SYS_sched_setaffinity, pid, size, set)
#endif
#define ZRAM_MAX_MB 16384

// 往 sysfs 的一个文件里写一行；写不进是 -1
static int zram_set(const char *name, const char *val) {
    char p[256];
    snprintf(p, sizeof p, ZRAM_SYS "/%s", name);
    int fd = open(p, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = write(fd, val, strlen(val));
    int e = errno;
    close(fd);
    errno = e;
    return n == (ssize_t)strlen(val) ? 0 : -1;
}

// mkswap：第一页是文件头，1024 字节处是版本 1、最后一页的编号、坏页数 0，页尾 10 个字节是记号。别的都是 0
static int zram_mkswap(const char *dev, long mb) {
    long page = sysconf(_SC_PAGESIZE);
    unsigned pages = (unsigned)(mb * ((1L << 20) / page));
    char *b = calloc(1, page);
    if (!b) return -1;
    unsigned head[3] = {1, pages - 1, 0};
    memcpy(b + 1024, head, sizeof head);
    memcpy(b + page - 10, "SWAPSPACE2", 10);
    int fd = open(dev, O_RDWR | O_CLOEXEC);
    int bad = fd < 0 || pwrite(fd, b, page, 0) != page || fsync(fd) < 0;
    int e = errno;
    if (fd >= 0) close(fd);
    free(b);
    errno = e;
    return bad ? -1 : 0;
}

// kswapd0 只用前一半的核；少于 4 个核不动。它是内核自己起的线程，这时早就有了。不成也不要紧，说一声
static void zram_kswapd(void) {
    int n = ZRAM_NCPU;
    if (n < 4) return;
    unsigned long set[1024 / 8 / sizeof(long)] = {0};
    for (int i = 0; i < n / 2; i++) set[i / (8 * sizeof(long))] |= 1UL << i % (8 * sizeof(long));
    DIR *d = opendir(ZRAM_PROC);
    int pid = 0;
    for (struct dirent *e; d && !pid && (e = readdir(d));) {
        char p[300], comm[17] = "", c;
        int id = 0;
        if (sscanf(e->d_name, "%d%c", &id, &c) != 1 || id <= 0) continue;
        snprintf(p, sizeof p, ZRAM_PROC "/%d/comm", id);
        int fd = open(p, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t r = read(fd, comm, sizeof comm - 1);
        close(fd);
        if (r == 8 && !memcmp(comm, "kswapd0\n", 8)) pid = id;
    }
    if (d) closedir(d);
    if (!pid) say("压缩内存：没找到 kswapd0，它还是哪个核都去");
    else if (ZRAM_AFFINITY(pid, set, sizeof set) < 0) say("压缩内存：kswapd0 收不到前一半的核（%s）", strerror(errno));
    else say("压缩内存：kswapd0 只用核 0-%d", n / 2 - 1);
}

static void zram_start(void) {
    char v[32], *end;
    if (!cmdline_get("vm.zram", v, sizeof v)) return;
    long mb = strtol(v, &end, 10);
    if (mb == 0 && end != v && !*end) return;   // vm.zram=0：关
    if (end == v || *end || mb < 0 || mb > ZRAM_MAX_MB) {
        say("压缩内存：看不懂 vm.zram=%s，不建", v);
        return;
    }
    char p[256], n[32];
    snprintf(p, sizeof p, ZRAM_SYS "/dev");
    int fd = open(p, O_RDONLY | O_CLOEXEC), maj, min;
    ssize_t r = fd < 0 ? -1 : read(fd, n, sizeof n - 1);
    if (fd >= 0) close(fd);
    n[r > 0 ? r : 0] = 0;
    if (sscanf(n, "%d:%d", &maj, &min) != 2) {
        say("压缩内存：内核里没有 zram0（要 zram.num_devices=1），不建");
        return;
    }
    if (mknod(ZRAM_DEV, S_IFBLK | 0600, makedev(maj, min)) < 0 && errno != EEXIST) {
        say("压缩内存：建不了设备节点（%s）", strerror(errno));
        return;
    }
    const char *step = NULL;
    snprintf(n, sizeof n, "%ldM", mb);
    zram_set("comp_algorithm", "lz4");   // 内核默认就是它，失败不要紧
    if (zram_set("disksize", n) < 0) step = "定大小";
    else if (zram_mkswap(ZRAM_DEV, mb) < 0) step = "写文件头";
    else if (ZRAM_SWAPON(ZRAM_DEV) < 0) step = "swapon";
    if (step) {
        say("压缩内存：%s失败（%s），不用它；zram0 还在，厂商的脚本可能自己再建", step, strerror(errno));
        zram_set("reset", "1");   // 留着一个定了大小、没有在用的，厂商的脚本会接着失败
        return;
    }
    say("压缩内存：zram0 开了 %ld MB", mb);
    zram_kswapd();
}
