// 压缩内存（zram.h）的离线测试，见 zram-test.sh。/sys/block/zram0 是一个临时目录，设备是一个普通文件，swapon 是假的：不动这台机器。
// 用法：zram-test <目录>
#define _GNU_SOURCE
#include <errno.h>
static char D[128];
static int swapons, swap_err;
static char swap_dev[128];
static const char *at(const char *f);
static int fake_swapon(const char *dev);
#define NEWROOT "/nonexistent"
#define CMDLINE_PATH at("/cmdline")
#define ZRAM_DEV at("/dev")
#define ZRAM_SWAPON(dev) fake_swapon(dev)
#define main vinit_main
#define mknod(p, m, d) fake_mknod(p, m, d)
#include <sys/types.h>
static int fake_mknod(const char *p, mode_t m, dev_t d);
#define ZRAM_SYS "sys"   // 在 <目录> 里跑
#define ZRAM_PROC "proc"
#define ZRAM_NCPU ncpu
#define ZRAM_AFFINITY(pid, set, size) fake_affinity(pid, set, size)
#include <stddef.h>
static int ncpu = 8, aff_pid, aff_err;
static unsigned long aff[16];
static int fake_affinity(int pid, const unsigned long *set, size_t size);
#include "vinit.c"
#undef main
static const char *at(const char *f) { static char b[4][256]; static int i; i = (i + 1) % 4; snprintf(b[i], sizeof b[i], "%s%s", D, f); return b[i]; }
static dev_t made; static mode_t made_mode; static int mknods;
static int fake_mknod(const char *p, mode_t m, dev_t d) { (void)p; made = d; made_mode = m; mknods++; errno = EEXIST; return -1; }
static int fake_swapon(const char *dev) {
    snprintf(swap_dev, sizeof swap_dev, "%s", dev);
    swapons++;
    errno = swap_err;
    return swap_err ? -1 : 0;
}
static int fake_affinity(int pid, const unsigned long *set, size_t size) {
    aff_pid = pid;
    memset(aff, 0, sizeof aff);
    if (size > sizeof aff) _exit(9);
    memcpy(aff, set, size);
    errno = aff_err;
    return aff_err ? -1 : 0;
}
static int fails;
#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL %s:%d %s\n", which, __LINE__, #c); fails++; } } while (0)
static const char *which;
static void put(const char *f, const char *v) { int fd = open(f, O_WRONLY | O_CREAT | O_TRUNC, 0600); if (fd < 0 || write(fd, v, strlen(v)) < 0) _exit(9); close(fd); }
static const char *get(const char *f) { static char b[64]; int fd = open(f, O_RDONLY); ssize_t n = fd < 0 ? 0 : read(fd, b, sizeof b - 1); if (fd >= 0) close(fd); b[n > 0 ? n : 0] = 0; return b; }
static void setup(const char *cmd) {
    which = cmd;
    swapons = mknods = swap_err = aff_pid = aff_err = 0; ncpu = 8; swap_dev[0] = 0;
    put("cmdline", cmd);
    for (int i = 0; i < 3; i++) put((const char *[]) {"sys/comp_algorithm", "sys/disksize", "sys/reset"}[i], "");
    put("sys/dev", "251:0\n");
    int fd = open("dev", O_RDWR | O_CREAT | O_TRUNC, 0600);
    if (fd < 0 || ftruncate(fd, 64 << 20) < 0) _exit(9);
    close(fd);
}
static int untouched(void) { return !swapons && !aff_pid && !*get("sys/disksize") && !*get("sys/reset"); }

int main(int argc, char **argv) {
    if (argc != 2 || chdir(argv[1]) < 0) return 2;
    snprintf(D, sizeof D, "%s", argv[1]);
    const char *off[] = {"mem=4608M", "vm.zram=0", "mem=1 vm.zramx=5", "vm.zram=", "vm.zram=2048x", "vm.zram=-5", "vm.zram=99999", "vm.zram=yes", "vm.zram=99999999999999999999"};
    for (unsigned i = 0; i < sizeof off / sizeof *off; i++) { setup(off[i]); zram_start(); CHECK(untouched()); CHECK(!mknods); }

    setup("mem=4608M vm.zram=2304 quiet");
    zram_start();
    CHECK(swapons == 1 && !strcmp(swap_dev, at("/dev")));
    CHECK(made == makedev(251, 0) && S_ISBLK(made_mode) && (made_mode & 0777) == 0600);
    CHECK(!strcmp(get("sys/disksize"), "2304M"));
    CHECK(!strcmp(get("sys/comp_algorithm"), "lz4"));
    CHECK(!*get("sys/reset"));
    // kswapd0 只用前一半的核。别的线程、名字像的、不是数字的目录都不算
    CHECK(aff_pid == 76 && aff[0] == 0xf && !aff[1]);
    setup("vm.zram=2304"); ncpu = 4; zram_start(); CHECK(aff_pid == 76 && aff[0] == 3);
    setup("vm.zram=2304"); ncpu = 130; zram_start(); CHECK(aff[0] == ~0UL && aff[1] == 1 && !aff[2]);
    setup("vm.zram=2304"); ncpu = 3; zram_start(); CHECK(swapons == 1 && !aff_pid);
    setup("vm.zram=2304"); aff_err = EPERM; zram_start(); CHECK(swapons == 1 && !*get("sys/reset"));   // 收不了核：照样用
    setup("vm.zram=2304"); rename("proc/76", "proc/x76"); zram_start(); CHECK(swapons == 1 && !aff_pid); rename("proc/x76", "proc/76");

    setup("vm.zram=2304"); unlink("sys/dev"); zram_start(); CHECK(untouched() && !mknods);   // 没有 zram.num_devices=1
    setup("vm.zram=2304"); swap_err = EBUSY; zram_start(); CHECK(swapons == 1 && !aff_pid && !strcmp(get("sys/reset"), "1"));
    setup("vm.zram=2304"); unlink("dev"); zram_start(); CHECK(!swapons && !strcmp(get("sys/reset"), "1"));
    setup("vm.zram=2304"); unlink("sys/disksize"); zram_start(); CHECK(!swapons);
    // 留给脚本用 blkid 看的：64 MB 的文件，按 64 MB 写头
    setup("vm.zram=64"); zram_start(); CHECK(swapons == 1);
    if (!fails) puts("ok");
    return fails ? 1 : 0;
}
