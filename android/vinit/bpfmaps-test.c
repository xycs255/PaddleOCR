// bpfmaps-test.sh 用的两个小程序：
//   read <表的完整路径> <键> <值> <0|8>  照反汇编出来的读法打开一张表（BPF_OBJ_GET 的 file_flags 是最后那个数），不合要求就退出 1
//   rc                                 对 NEWROOT 里的 rc 跑 vinit.c 的 bpf_maps_rc()，再跑 bpf_skip_rc()
#define main vinit_main
#include "vinit.c"
#undef main
#include <linux/bpf.h>
#include <sys/syscall.h>

static long bpf(int cmd, union bpf_attr *a) { return syscall(__NR_bpf, cmd, a, sizeof *a); }
static int bad(const char *what) { printf("读者会 abort：%s（errno %d）\n", what, errno); return 1; }

// 17 QPR2 的 libmeminfo（BpfMapRO<u64,u64>::abortOnMismatch，ReadProcessGpuUsageKb、ReadPerProcessGpuMem）和
// 16 QPR2 的 libgpuwork（GpuWork::initialize）都查这几样：打得开；不是只写（两个都查）、不是只读（可写的那种才查）；键、值大小一样。
// 可写的那种还要能在表的 id 上加锁（bpfLock）
static int reader(const char *pin, unsigned key, unsigned val, unsigned flags) {
    union bpf_attr a;
    memset(&a, 0, sizeof a);
    a.pathname = (unsigned long)pin;
    a.file_flags = flags;
    int fd = bpf(BPF_OBJ_GET, &a);
    if (fd < 0) return bad("打不开");
    struct bpf_map_info mi;
    memset(&mi, 0, sizeof mi);
    memset(&a, 0, sizeof a);
    a.info.bpf_fd = fd;
    a.info.info_len = sizeof mi;
    a.info.info = (unsigned long)&mi;
    if (bpf(BPF_OBJ_GET_INFO_BY_FD, &a) < 0) return bad("取不到信息");
    if (mi.map_flags & BPF_F_WRONLY || (!flags && mi.map_flags & BPF_F_RDONLY)) return bad("标志");
    if (mi.key_size != key || mi.value_size != val) return bad("键或值的大小");
    struct flock lk = {.l_type = F_RDLCK, .l_whence = SEEK_SET, .l_start = mi.id, .l_len = 1};
    if (!flags && fcntl(fd, F_OFD_SETLK, &lk) < 0) return bad("加锁");

    // 读总数：查键 0。没有就当 0（getGpuTotalUsageKb 返回 0）；逐个进程读：第一个键就没有，得到空的列表
    unsigned char k[64] = {0}, v[64] = {0};
    memset(&a, 0, sizeof a);
    a.map_fd = fd;
    a.key = (unsigned long)k;
    a.value = (unsigned long)v;
    long r = bpf(BPF_MAP_LOOKUP_ELEM, &a);
    int e = errno;
    printf("id=%u type=%u key=%u value=%u max=%u flags=%u ", mi.id, mi.type, mi.key_size, mi.value_size, mi.max_entries, mi.map_flags);
    if (r < 0 && e != ENOENT) return bad("读键 0");
    printf("%s", r < 0 ? "没有键 0" : "有键 0");
    if (r == 0) for (unsigned i = 0; i < val; i++) if (v[i]) { printf(" 不是零"); break; }
    if (mi.type == BPF_MAP_TYPE_HASH) {
        memset(&a, 0, sizeof a);
        a.map_fd = fd;
        a.next_key = (unsigned long)v;
        printf(bpf(BPF_MAP_GET_NEXT_KEY, &a) < 0 && errno == ENOENT ? " 空" : " 有内容");
    }
    printf("\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 6 && !strcmp(argv[1], "read")) return reader(argv[2], atoi(argv[3]), atoi(argv[4]), atoi(argv[5]));
    if (argc == 2 && !strcmp(argv[1], "rc")) { bpf_maps_rc(); bpf_skip_rc(); return 0; }
    return 2;
}
