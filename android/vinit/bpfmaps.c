// 补空的 BPF 表：安卓自己的 bpfloader 跑完以后，缺了会让读它的程序 abort 的那几张，建一张空的放到同一个地方。
//
// 起因：安卓 17 的 system_server 每 11 秒崩一次。GPU 内存统计的 bpf 程序是 tracepoint，我们的内核加载不了；
// 16 QPR2 起的 bpfloader 整个对象一起失败，连表也不放。libmeminfo 打不开这张表就 abort（14 只当 0，不会崩）。
// 有一张空表，读出来就是「没有」：getGpuTotalUsageKb 得 0，别的统计照常。
//
// 只补「不存在」的，已经有的碰都不碰（内核以后支持了，bpfloader 自己就会放好，这里什么都不做）。
// 不等任何东西，总是退出 0，只往内核日志写一行。谁来起它：vinit.c 的 bpf_maps_rc()。
// 用法：bpfmaps <系统的 API 级别> [bpffs 目录]（目录只有离线测试 bpfmaps-test.sh 用）
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/bpf.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

// 类型、大小、标志、属主、权限照各版本系统里 .bpf 对象写的（15 到 17 都一样）。读的一方打开后会核对键、值的大小和标志，
// 不对照样 abort，所以改这张表要先反汇编看读的一方。
// 只收「缺了会 abort」的；别的表缺了，读的一方自己会报错跳过，补了反而让它以为有数据。
static const struct row {
    const char *pin;
    unsigned type, key, value, max;
    unsigned gid, mode;   // 属主都是 root
    int from, to;         // 哪几个 API 级别的读者会 abort
} ROWS[] = {
    // libmeminfo（system_server：AMS 算内存、dumpsys meminfo、statsd 取数）
    {"map_gpuMem_gpu_mem_total_map", BPF_MAP_TYPE_HASH, 8, 8, 1024, 1003, 0640, 35, 99},
    // libgpuwork（gpuservice，开机约 30 秒后）；17 起只记一行日志
    {"map_gpuWork_gpu_work_map", BPF_MAP_TYPE_HASH, 8, 32, 512, 1003, 0660, 35, 36},
    {"map_gpuWork_gpu_work_global_data", BPF_MAP_TYPE_ARRAY, 4, 8, 1, 1003, 0660, 35, 36},
};

static long bpf(int cmd, union bpf_attr *a) { return syscall(__NR_bpf, cmd, a, sizeof *a); }

// 建好、放上去、改好属主和权限；半途失败就撤掉，不留一张别人打不开的。成功 0，已经有了 1，失败 -1（errno）
static int fill(const struct row *r, const char *path) {
    struct stat st;
    if (lstat(path, &st) == 0) return 1;
    if (errno != ENOENT) return -1;
    union bpf_attr a;
    memset(&a, 0, sizeof a);
    a.map_type = r->type;
    a.key_size = r->key;
    a.value_size = r->value;
    a.max_entries = r->max;
    int fd = bpf(BPF_MAP_CREATE, &a);
    if (fd < 0) return -1;
    memset(&a, 0, sizeof a);
    a.pathname = (unsigned long)path;
    a.bpf_fd = fd;
    int rc = bpf(BPF_OBJ_PIN, &a) < 0 ? (errno == EEXIST ? 1 : -1) : 0;
    if (rc == 0 && (chown(path, 0, r->gid) < 0 || chmod(path, r->mode) < 0)) {
        int e = errno;
        unlink(path);
        errno = e;
        rc = -1;
    }
    int e = errno;
    close(fd);
    errno = e;
    return rc;
}

static char line[640];
static void add(const char *fmt, ...) {
    size_t n = strlen(line);
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line + n, sizeof line - n, fmt, ap);
    va_end(ap);
}

int main(int argc, char **argv) {
    int api = argc > 1 ? atoi(argv[1]) : 0, made = 0, bad = 0, had = 0;
    const char *dir = argc > 2 ? argv[2] : "/sys/fs/bpf";
    add("vinit: bpf 空表：");
    for (const struct row *r = ROWS; r < ROWS + sizeof ROWS / sizeof *ROWS; r++) {
        if (api < r->from || api > r->to) continue;
        char path[256];
        snprintf(path, sizeof path, "%s/%s", dir, r->pin);
        int rc = fill(r, path);
        if (rc == 1) { had++; continue; }
        if (rc < 0) add("%s 没补上（errno %d）；", r->pin, errno);
        else add("补了 %s；", r->pin);
        *(rc < 0 ? &bad : &made) += 1;
    }
    if (bad) add("没补上的，读它的程序会崩\n");
    else if (made) add("它的 bpf 程序没加载成，这项统计是空的\n");
    else if (had) add("本来就有，不用补\n");
    else add("这个系统不用补\n");
    int k = argc > 2 ? 1 : open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
    if (k < 0 || write(k, line, strlen(line)) < 0) return 0;   // 写不了日志也不算失败
    return 0;
}
