// kcheck：把各版本安卓要用的内核能力逐项试一遍，一次说清缺哪几样。静态程序，只用系统调用。
// 只在 App 的「内核能力」那次很短的测试开机里跑（vinit 的 vm.kcheck=only，见 kernel_check），平时开机不跑它。
// 用法：kcheck <API 级别，0 = 全部版本> [--all]。检查表在 kcheck_table.h、kcheck_fn.h，离线测试 kcheck-test.sh。
// 输出（App 的 KernelCheck.java 照着认，改格式要一起改）：
//   KC begin api=N rows=N                                      第一行：一共多少项
//   KC trace <0|1>                                             内核有 um_bpf_trace 这个开关时才有：跟踪类的 bpf 这次开着没有
//   KC run <id>                                                每项做之前先说：内核停了、卡住了，最后这行就是正在试的那项。
//                                                              末尾多一个空格：控制台把换行分开写，别的 CPU 上内核的话可能插在它前面，不隔开就和名字连上了
//   KC miss <fatal|part|off> <id> api=<从>-<到> <错误> | <说明>  缺的才打（--all 时 ok 也打）；到 = 99 是「以后的版本也要」
//   KC skip <fatal|part|off> <id> api=<从>-<到> <原因> | <说明>    没法判断，不算缺
//   KC stuck <fatal|part|off> <id> api=<从>-<到> <多久> | <说明>   试了两次都卡住，不算缺（手机把 App 冻住一会儿也会超时，所以再试一次）
//   KC crash <fatal|part|off> <id> api=<从>-<到> signal N | <说明> 试了两次，子进程都被信号打死，不算缺（可能是内存不够、内核出错，不等于没有这个能力）
//   KC stop <id> <错误>                                        自测程序自己开不了子进程，后面的没试，没有 done
//   KC done api=N ok=A fatal=B part=C skip=D stuck=E crash=F off=G ms=T  最后一行；没有它 = 没跑完。B、C、G 只数 miss
// fatal = 缺了 init 会重启或到不了桌面。要有依据（反汇编、rc、手机日志）；只是照代码推的，说明里写「推断」。
// 安卓 14 在我们的内核上能开机，所以包含 34 的 fatal 要是在手机上报缺，就是标错了。part = 只少一部分功能，或者说不准。
// off = 我们有意不做的，说明里写为什么；App 单独列在最后，不算缺。
// 错误以 DATA 开头的是最坏的一种：能力有，内存里的内容却不对，用到它的 App 数据会坏。App 会把它提到最前面。
// 每一项在自己的子进程里做（自己的挂载和网络命名空间），3 秒没做完就杀掉，崩了也不影响后面的。
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/bpf.h>
#include <linux/capability.h>
#include <linux/dm-ioctl.h>
#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include <linux/futex.h>
#include <linux/loop.h>
#include <linux/membarrier.h>
#include <linux/netlink.h>
#include <linux/perf_event.h>
#include <linux/pkt_sched.h>
#include <linux/rtnetlink.h>
#include <linux/seccomp.h>
#include <linux/android/binder.h>
#include <linux/userfaultfd.h>
#include <net/if.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef KC_TMP
#define KC_TMP "/mnt"  // 每项检查在自己的挂载命名空间里往这挂一个 tmpfs
#endif
#ifndef KC_BPFMAPS
#define KC_BPFMAPS "/bpf/bpfmaps"  // 补空表的程序（bpfmaps.c），和 kcheck 在同一个 initramfs 里
#endif
#ifndef KC_BATT
#define KC_BATT "/sys/devices/platform/9020000.goldfish_battery"  // 要命令行里有 vmbatt=（补丁 0125）
#endif
#ifndef KC_JIT
#define KC_JIT "/sys/module/kernel/parameters/um_bpf_jit"  // 补丁 0129
#endif
#ifndef KC_SWITCH
#define KC_SWITCH "/sys/module/kernel/parameters/um_bpf_trace"
#endif
enum { OK = 0, MISS = 1, SKIP = 2, STUCK = 3, CRASH = 4 };
static int own_net;    // 这项检查有自己的网络命名空间
static char why[160];  // 子进程里写，经管道交回去
static int miss(const char *fmt, ...) { va_list a; va_start(a, fmt); vsnprintf(why, sizeof why, fmt, a); va_end(a); return MISS; }
static int skip(const char *fmt, ...) { va_list a; va_start(a, fmt); vsnprintf(why, sizeof why, fmt, a); va_end(a); return SKIP; }
static int err(const char *w) { return miss("%s errno=%d", w, errno); }

// ---- BPF ----
static long bpf(int cmd, union bpf_attr *a) { return syscall(__NR_bpf, cmd, a, sizeof *a); }
#define I(c, d, s, o, i) ((struct bpf_insn){.code = (c), .dst_reg = (d), .src_reg = (s), .off = (o), .imm = (i)})
#define MOVI(d, i) I(BPF_ALU64 | BPF_MOV | BPF_K, d, 0, 0, i)
#define MOVR(d, s) I(BPF_ALU64 | BPF_MOV | BPF_X, d, s, 0, 0)
#define CALL(f) I(BPF_JMP | BPF_CALL, 0, 0, 0, f)
#define EXIT() I(BPF_JMP | BPF_EXIT, 0, 0, 0, 0)
#define LDMAP(d, fd) I(BPF_LD | BPF_DW | BPF_IMM, d, BPF_PSEUDO_MAP_FD, 0, fd), I(0, 0, 0, 0, 0)
#define SK BPF_PROG_TYPE_CGROUP_SKB
#define SO BPF_PROG_TYPE_CGROUP_SOCK
#define SA BPF_PROG_TYPE_CGROUP_SOCK_ADDR
#define OPT BPF_PROG_TYPE_CGROUP_SOCKOPT
#define CLS BPF_PROG_TYPE_SCHED_CLS
static char vlog[8192];
static int load(int type, int att, const struct bpf_insn *in, int n) {
    union bpf_attr a = {0};
    a.prog_type = type;
    a.expected_attach_type = att;
    a.insns = (uintptr_t)in;
    a.insn_cnt = n;
    a.license = (uintptr_t)"GPL";
    a.log_buf = (uintptr_t)vlog;
    a.log_size = sizeof vlog;
    a.log_level = 1;
    if (type == BPF_PROG_TYPE_SYSCALL) a.prog_flags = BPF_F_SLEEPABLE;  // 这一类只收可以睡眠的
    vlog[0] = 0;
    return bpf(BPF_PROG_LOAD, &a);
}
static int map_new(int type, int k, int v, int n, unsigned fl) {
    union bpf_attr a = {0};
    a.map_type = type; a.key_size = k; a.value_size = v; a.max_entries = n; a.map_flags = fl;
    return bpf(BPF_MAP_CREATE, &a);
}
static int t_map(long type) {
    int fd;
    switch (type) {
        case BPF_MAP_TYPE_RINGBUF: fd = map_new(type, 0, 0, 4096, 0); break;
        case BPF_MAP_TYPE_LPM_TRIE: fd = map_new(type, 8, 4, 4, BPF_F_NO_PREALLOC); break;
        case BPF_MAP_TYPE_DEVMAP_HASH: case BPF_MAP_TYPE_PERF_EVENT_ARRAY: case BPF_MAP_TYPE_PROG_ARRAY: fd = map_new(type, 4, 4, 4, 0); break;
        case BPF_MAP_TYPE_STACK_TRACE: fd = map_new(type, 4, 80, 4, 0); break;
        default: fd = map_new(type, 4, 8, 4, 0);
    }
    return fd < 0 ? err("BPF_MAP_CREATE") : OK;
}
#define PT(t, a) ((long)(t) << 16 | (a))
static int t_prog(long pa) {
    struct bpf_insn in[] = {MOVI(0, 1), EXIT()};
    if (load(pa >> 16, pa & 0xffff, in, 2) >= 0) return OK;
    // 跟踪类要指明挂在哪个内核函数上，这里没给：校验器说的是这个，就是有这一类（分不出 tp_btf 和 iter）
    return pa >> 16 == BPF_PROG_TYPE_TRACING && strstr(vlog, "must provide btf_id") ? OK : err("BPF_PROG_LOAD");
}
// tp_btf、iter：光有这一类不够，装的时候要到内核的 BTF 里找挂载点。以前没有 BTF 时上面那句也说有
static int t_prog_btf(long pa) {
    int r = t_prog(pa);
    return r == OK && access("/sys/kernel/btf/vmlinux", F_OK) < 0 ? miss("no kernel BTF errno=%d", errno) : r;
}
// 校验器的话说的是「没有这个函数」（不是「参数不对」）就报缺
static int no_helper(void) {
    if (strstr(vlog, "invalid func ") || strstr(vlog, "unknown func ") || strstr(vlog, "cannot use helper")) return miss("no helper");
    // 返回内核结构体的函数：内核没有 BTF 时，参数对了也一律不收
    return strstr(vlog, "invalid return type") ? miss("needs kernel BTF") : OK;
}
// 和 bpftool feature probe 一样：参数乱给，看校验器怎么说
static int t_helper(long v) {
    int type = v >> 32, att = v >> 16 & 0xffff, f = v & 0xffff;
    struct bpf_insn in[] = {CALL(f), MOVI(0, 1), EXIT()};
    struct bpf_insn plain[] = {MOVI(0, 1), EXIT()};
    int fd = load(type, att, in, 3);
    if (fd >= 0) return OK;
    if (!vlog[0]) return load(type, att, plain, 2) < 0 ? skip("prog type itself missing") : err("no verifier log");
    return no_helper();
}
#define H(t, a, f) ((long)(t) << 32 | (long)(a) << 16 | (f))
static int cg2(void) {  // 自己的 cgroup2 挂载点；不建子组、不开控制器，免得妨碍后面 cgroup v1 要走它们
    static int fd = -2;
    if (fd != -2) return fd;
    mkdir(KC_TMP "/g", 0700);
    if (mount("none", KC_TMP "/g", "cgroup2", 0, NULL) < 0) return fd = -1;
    return fd = open(KC_TMP "/g", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
}
static int attach(int prog, int type) {
    union bpf_attr a = {0};
    a.target_fd = cg2(); a.attach_bpf_fd = prog; a.attach_type = type; a.attach_flags = BPF_F_ALLOW_MULTI;
    return bpf(BPF_PROG_ATTACH, &a);
}
static void detach(int prog, int type) {
    union bpf_attr a = {0};
    a.target_fd = cg2(); a.attach_bpf_fd = prog; a.attach_type = type;
    bpf(BPF_PROG_DETACH, &a);
}
static int t_attach(long pa) {
    struct bpf_insn in[] = {MOVI(0, 1), EXIT()};
    if (cg2() < 0) return err("mount cgroup2");
    int p = load(pa >> 16, pa & 0xffff, in, 2);
    if (p < 0) return err("BPF_PROG_LOAD");
    if (attach(p, pa & 0xffff) < 0) return err("BPF_PROG_ATTACH");
    detach(p, pa & 0xffff);
    return OK;
}
static int sk_map(void) {  // 存储类 map 必须带 BTF：int 键、int 值
    static const struct { struct btf_h { uint16_t magic; uint8_t ver, fl; uint32_t hl, to, tl, so, sl; } h; uint32_t t[4]; char s[5]; } __attribute__((packed)) B =
        {{0xeb9f, 1, 0, 24, 0, 16, 16, 5}, {1, 1 << 24, 4, 1 << 24 | 32}, "\0int"};
    union bpf_attr a = {0};
    a.btf = (uintptr_t)&B; a.btf_size = sizeof B;
    int btf = bpf(BPF_BTF_LOAD, &a);
    if (btf < 0) return -1;
    memset(&a, 0, sizeof a);
    a.map_type = BPF_MAP_TYPE_SK_STORAGE; a.key_size = 4; a.value_size = 4; a.map_flags = BPF_F_NO_PREALLOC;
    a.btf_fd = btf; a.btf_key_type_id = 1; a.btf_value_type_id = 1;
    return bpf(BPF_MAP_CREATE, &a);
}
static int t_sk_map(long x) { (void)x; return sk_map() < 0 ? err("sk_storage map") : OK; }
// 安卓 17 的 netd 开机时照着做的事：inet_create 上挂程序，给新 socket 建一份存储，再从用户态读出来（v138 以前永远建不出来，补丁 0119）
// 参数 1 只给离线测试用：不要求新建，应当报「没建出来」
static int t_sk_storage(long nocreate) {
    union bpf_attr a = {0};
    int m = sk_map();
    if (m < 0) return err("sk_storage map");
    struct bpf_insn in[] = {
        MOVR(2, 1), LDMAP(1, m),
        MOVI(3, 0), MOVI(4, nocreate ? 0 : BPF_SK_STORAGE_GET_F_CREATE), CALL(BPF_FUNC_sk_storage_get),
        I(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 1, 0), I(BPF_ST | BPF_MEM | BPF_W, 0, 0, 0, 42), MOVI(0, 1), EXIT()};
    int p = load(BPF_PROG_TYPE_CGROUP_SOCK, BPF_CGROUP_INET_SOCK_CREATE, in, sizeof in / sizeof in[0]);
    if (p < 0) return miss("prog errno=%d %.60s", errno, vlog);
    if (cg2() < 0 || attach(p, BPF_CGROUP_INET_SOCK_CREATE) < 0) return err("attach");
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0), v = 0, e = 0;
    detach(p, BPF_CGROUP_INET_SOCK_CREATE);
    memset(&a, 0, sizeof a);
    a.map_fd = m; a.key = (uintptr_t)&s; a.value = (uintptr_t)&v;
    if (bpf(BPF_MAP_LOOKUP_ELEM, &a) < 0) e = errno;
    return e || v != 42 ? miss("storage not created errno=%d", e) : OK;
}
static int t_jited_len(long x) {  // 安卓 16 QPR2 起的 netbpfload：jited_prog_len 是 0 就整个失败（补丁 0074）
    (void)x;
    struct bpf_insn in[] = {MOVI(0, 1), EXIT()};
    int p = load(BPF_PROG_TYPE_SOCKET_FILTER, 0, in, 2);
    if (p < 0) return err("BPF_PROG_LOAD");
    struct bpf_prog_info pi = {0};
    union bpf_attr a = {0};
    a.info.bpf_fd = p; a.info.info_len = sizeof pi; a.info.info = (uintptr_t)&pi;
    if (bpf(BPF_OBJ_GET_INFO_BY_FD, &a) < 0) return err("GET_INFO");
    return pi.jited_prog_len ? OK : miss("jited_prog_len=0");
}
// 让内核自测 bpf 的 JIT，过了就打开（补丁 0129）。这台虚拟机跑完就扔，关不回去也不要紧。自测出错时内核可能停在这里，所以排在表的最后。
// 参数只给离线测试用：换成别的文件
static int t_jit(long path) {
    const char *p = path ? (const char *)path : KC_JIT;
    char said[140] = {0};
    int fd = open(p, O_RDWR | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? skip("no um_bpf_jit") : err("open um_bpf_jit");
    if (write(fd, "1", 1) == 1) return OK;
    int e = errno;
    // 哪一步没过，读这个文件就知道
    if (pread(fd, said, sizeof said - 1, 0) > 0) said[strcspn(said, "\n")] = 0;
    return miss("errno=%d %s", e, said);
}
// 回调要 JIT。没有时靠 um_bpf_uname（补丁 0118）让 17 不用它；QPR2 以后离了它就不行。
// 要排在 t_jit 后面。装得上还要跑得对：1 加到 5
static int t_callback(long x) {
    (void)x;
    struct bpf_insn in[] = {I(BPF_ST | BPF_MEM | BPF_DW, 10, 0, -8, 0), MOVI(1, 5), I(BPF_LD | BPF_DW | BPF_IMM, 2, BPF_PSEUDO_FUNC, 0, 7), I(0, 0, 0, 0, 0),
        MOVR(3, 10), I(BPF_ALU64 | BPF_ADD | BPF_K, 3, 0, 0, -8), MOVI(4, 0), CALL(BPF_FUNC_loop), I(BPF_LDX | BPF_MEM | BPF_DW, 0, 10, -8, 0), EXIT(),
        /* 10：回调（第几次，上面那个栈里的和） */
        I(BPF_ALU64 | BPF_ADD | BPF_K, 1, 0, 0, 1), I(BPF_LDX | BPF_MEM | BPF_DW, 3, 2, 0, 0), I(BPF_ALU64 | BPF_ADD | BPF_X, 3, 1, 0, 0),
        I(BPF_STX | BPF_MEM | BPF_DW, 2, 3, 0, 0), MOVI(0, 0), EXIT()};
    // 回调函数必须有 BTF：1 = int，2 = int(void)，3 = 主程序，4 = 回调
    static const struct { uint16_t magic; uint8_t ver, fl; uint32_t hl, to, tl, so, sl; uint32_t t[13]; char s[9]; } __attribute__((packed)) B =
        {0xeb9f, 1, 0, 24, 0, 52, 52, 9, {1, 1 << 24, 4, 1 << 24 | 32, 0, 13 << 24, 1, 5, 12 << 24, 2, 7, 12 << 24, 2}, "\0int\0m\0c"};
    union bpf_attr a = {0};
    a.btf = (uintptr_t)&B; a.btf_size = sizeof B;
    int btf = bpf(BPF_BTF_LOAD, &a);
    if (btf < 0) return err("BPF_BTF_LOAD");
    static const uint32_t FI[4] = {0, 3, 10, 4};
    memset(&a, 0, sizeof a);
    a.prog_type = BPF_PROG_TYPE_SCHED_CLS; a.insns = (uintptr_t)in; a.insn_cnt = sizeof in / sizeof in[0]; a.license = (uintptr_t)"GPL";
    a.log_buf = (uintptr_t)vlog; a.log_size = sizeof vlog; a.log_level = 1;
    a.prog_btf_fd = btf; a.func_info = (uintptr_t)FI; a.func_info_rec_size = 8; a.func_info_cnt = 2;
    int p = bpf(BPF_PROG_LOAD, &a);
    if (p >= 0) {
        char pkt[64] = {0};
        memset(&a, 0, sizeof a);
        a.test.prog_fd = p; a.test.data_in = (uintptr_t)pkt; a.test.data_size_in = sizeof pkt;
        if (bpf(BPF_PROG_TEST_RUN, &a) < 0) return err("BPF_PROG_TEST_RUN");
        return a.test.retval == 15 ? OK : miss("callback returned %u, not 15", a.test.retval);
    }
    int e = errno;
    // 校验器最后说的那句话在倒数第二行（最后一行是 processed N insns）
    char *l = strstr(vlog, "processed ");
    if (l) *l = 0;
    size_t n = strlen(vlog);
    while (n && vlog[n - 1] == '\n') vlog[--n] = 0;
    l = strrchr(vlog, '\n');
    return miss("errno=%d %.70s", e, l ? l + 1 : vlog);
}
// 安卓 16 起网络模块的 uid_permission_chunk_map：每项 1 KB、不预先分配，系统服务一口气写很多项，一次 ENOMEM 它就崩（补丁 0144：
// 内核手边只备着一两项，补货要等到下一个时钟中断）。表的样子照一加 16.0.10 镜像里 netd.o 的（键 4、值 1024、标志 1），只是项数少些。
// 写满 64 项、删光、再写一轮，中间不睡
#define BURST 64
static int map_put(int m, uint32_t key) {
    static char v[1024];
    union bpf_attr a = {0};
    a.map_fd = m; a.key = (uintptr_t)&key; a.value = (uintptr_t)v;
    return bpf(BPF_MAP_UPDATE_ELEM, &a);
}
static int (*burst_put)(int, uint32_t) = map_put;  // 离线测试换成写到第几次就没内存的
static int t_burst(long x) {
    (void)x;
    int m = map_new(BPF_MAP_TYPE_HASH, 4, 1024, 2 * BURST, BPF_F_NO_PREALLOC);
    if (m < 0) return err("BPF_MAP_CREATE");
    for (int i = 0; i < 2 * BURST; i++) {
        if (burst_put(m, i % BURST) < 0) return miss("update %d of %d errno=%d", i + 1, 2 * BURST, errno);
        for (uint32_t k = 0; i == BURST - 1 && k < BURST; k++) {
            union bpf_attr a = {0};
            a.map_fd = m; a.key = (uintptr_t)&k;
            if (bpf(BPF_MAP_DELETE_ELEM, &a) < 0) return miss("delete %u errno=%d", k + 1, errno);
        }
    }
    return OK;
}
static int t_pin(long x) {
    (void)x;
    mkdir(KC_TMP "/b", 0700);
    if (mount("bpf", KC_TMP "/b", "bpf", 0, NULL) < 0) return err("mount bpf");
    int m = map_new(BPF_MAP_TYPE_ARRAY, 4, 4, 1, 0);
    union bpf_attr a = {0};
    a.pathname = (uintptr_t)KC_TMP "/b/m"; a.bpf_fd = m;
    return bpf(BPF_OBJ_PIN, &a) < 0 ? err("BPF_OBJ_PIN") : OK;
}
// 16 QPR2 起没有 GPU 内存那张表，system_server 一读就 abort，平时由 bpfmaps 补一张空的。这里真跑一次那个程序（这张表 16、17 一样），再照 libmeminfo 的读法读
static int t_gpu_map(long x) {
    (void)x;
    if (access(KC_BPFMAPS, X_OK) < 0) return err(KC_BPFMAPS);
    mkdir(KC_TMP "/b", 0700);
    if (mount("bpf", KC_TMP "/b", "bpf", 0, NULL) < 0) return err("mount bpf");
    pid_t pid = fork();
    if (pid < 0) return err("fork");
    if (!pid) {
        int n = open("/dev/null", O_WRONLY | O_CLOEXEC);  // 它会往标准输出写一行，别混进我们的输出
        if (n >= 0) dup2(n, 1);
        execl(KC_BPFMAPS, KC_BPFMAPS, "37", KC_TMP "/b", (char *)NULL);
        _exit(127);
    }
    int st;
    if (waitpid(pid, &st, 0) < 0 || st) return miss("bpfmaps status=%#x", st);
    union bpf_attr a = {0};
    a.pathname = (uintptr_t)KC_TMP "/b/map_gpuMem_gpu_mem_total_map"; a.file_flags = BPF_F_RDONLY;
    int m = bpf(BPF_OBJ_GET, &a);
    if (m < 0) return err("BPF_OBJ_GET");
    struct bpf_map_info mi = {0};
    memset(&a, 0, sizeof a);
    a.info.bpf_fd = m; a.info.info_len = sizeof mi; a.info.info = (uintptr_t)&mi;
    if (bpf(BPF_OBJ_GET_INFO_BY_FD, &a) < 0) return err("GET_INFO");
    if (mi.type != BPF_MAP_TYPE_HASH || mi.key_size != 8 || mi.value_size != 8 || mi.map_flags) return miss("type=%u key=%u value=%u flags=%#x", mi.type, mi.key_size, mi.value_size, mi.map_flags);
    uint64_t k = 0, next;
    memset(&a, 0, sizeof a);
    a.map_fd = m; a.key = (uintptr_t)&k; a.next_key = (uintptr_t)&next;
    if (bpf(BPF_MAP_GET_NEXT_KEY, &a) == 0) return miss("map not empty");
    return errno == ENOENT ? OK : err("GET_NEXT_KEY");
}

// ---- 跟踪类 bpf：真挂上去，看跑没跑、摘不摘得下来（补丁 0122，只有 um_bpf_trace=1 时有） ----
static const char *tp_run = "sched/sched_switch";  // 离线测试换成不会触发的
static int tp_keep;                                // 只给离线测试用：不摘，应当报出来
static int tp_id(const char *ev) {
    char p[96], b[16] = {0};
    mkdir(KC_TMP "/t", 0700);
    if (mount("tracefs", KC_TMP "/t", "tracefs", 0, NULL) < 0 && errno != EBUSY) return err("mount tracefs"), -1;
    snprintf(p, sizeof p, KC_TMP "/t/events/%s/id", ev);
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0 || read(fd, b, sizeof b - 1) <= 0) return err(ev), -1;
    close(fd);
    return atoi(b);
}
// 和 libbpf 一样：开这个事件、把程序交给它、打开。关掉 fd 就摘下来了
static int tp_attach(int prog, int id) {
    struct perf_event_attr a = {.type = PERF_TYPE_TRACEPOINT, .size = sizeof a, .config = id};
    int fd = syscall(__NR_perf_event_open, &a, -1, 0, -1, PERF_FLAG_FD_CLOEXEC);
    if (fd < 0) return err("perf_event_open"), -1;
    if (ioctl(fd, PERF_EVENT_IOC_SET_BPF, prog) < 0) return err("IOC_SET_BPF"), -1;
    if (ioctl(fd, PERF_EVENT_IOC_ENABLE, 0) < 0) return err("IOC_ENABLE"), -1;
    return fd;
}
static uint64_t count(int m) {
    uint32_t k = 0;
    uint64_t n = 0;
    union bpf_attr a = {0};
    a.map_fd = m; a.key = (uintptr_t)&k; a.value = (uintptr_t)&n;
    bpf(BPF_MAP_LOOKUP_ELEM, &a);
    return n;
}
#define NAPS 20
static void naps(void) { for (int i = 0; i < NAPS; i++) usleep(1000); }  // 睡一次至少切换一次任务
static int t_run(long type) {
    int m = map_new(BPF_MAP_TYPE_ARRAY, 4, 8, 1, 0), fd;
    if (m < 0) return err("map");
    struct bpf_insn plain[] = {MOVI(0, 1), EXIT()};
    if (load(type, 0, plain, 2) < 0) return skip("prog type itself missing");
    struct bpf_insn in[] = {I(BPF_ST | BPF_MEM | BPF_W, 10, 0, -4, 0), MOVR(2, 10), I(BPF_ALU64 | BPF_ADD | BPF_K, 2, 0, 0, -4), LDMAP(1, m),
        CALL(BPF_FUNC_map_lookup_elem), I(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 2, 0), MOVI(1, 1), I(BPF_STX | BPF_ATOMIC | BPF_DW, 0, 1, 0, BPF_ADD), MOVI(0, 0), EXIT()};
    int p = load(type, 0, in, sizeof in / sizeof in[0]);
    if (p < 0) return miss("prog errno=%d %.60s", errno, vlog);
    if (type == BPF_PROG_TYPE_TRACEPOINT) {
        int id = tp_id(tp_run);
        if (id < 0 || (fd = tp_attach(p, id)) < 0) return MISS;
    } else {
        union bpf_attr a = {0};
        a.raw_tracepoint.name = (uintptr_t)(strchr(tp_run, '/') + 1);
        a.raw_tracepoint.prog_fd = p;
        if ((fd = bpf(BPF_RAW_TRACEPOINT_OPEN, &a)) < 0) return err("RAW_TRACEPOINT_OPEN");
    }
    naps();
    uint64_t n = count(m);
    if (n < NAPS) return miss("%s ran %d times in %d sleeps", tp_run, (int)n, NAPS);
    if (!tp_keep) close(fd);
    usleep(20000);  // 正在跑的那几个跑完
    n = count(m);
    naps();
    return count(m) == n ? OK : miss("still runs after detach");
}
// 安卓 14–17 的 gpuMem 挂的那个事件。我们没有驱动会触发它，所以只看照它的读法（三个字段）写的程序挂不挂得上
static int t_gpu_event(long x) {
    (void)x;
    struct bpf_insn plain[] = {MOVI(0, 0), EXIT()};
    if (load(BPF_PROG_TYPE_TRACEPOINT, 0, plain, 2) < 0) return skip("prog type itself missing");
    struct bpf_insn in[] = {I(BPF_LDX | BPF_MEM | BPF_W, 2, 1, 8, 0), I(BPF_LDX | BPF_MEM | BPF_W, 3, 1, 12, 0), I(BPF_LDX | BPF_MEM | BPF_DW, 4, 1, 16, 0), MOVI(0, 0), EXIT()};
    int p = load(BPF_PROG_TYPE_TRACEPOINT, 0, in, 5), id;
    if (p < 0) return err("BPF_PROG_LOAD");
    return (id = tp_id("gpu_mem/gpu_mem_total")) < 0 || tp_attach(p, id) < 0 ? MISS : OK;
}

// ---- 文件、文件系统、设备 ----
static int t_file(long p) { return access((const char *)p, F_OK) < 0 ? err((const char *)p) : OK; }
// "路径\0要写的值"：init / bpfloader 真的会写的值
static int t_sysctl(long pv) {
    const char *p = (const char *)pv, *v = p + strlen(p) + 1;
    char old[64] = {0};
    int fd = open(p, O_RDWR | O_CLOEXEC);
    if (fd < 0) return err("open");
    ssize_t n = read(fd, old, sizeof old - 1);
    if (pwrite(fd, v, strlen(v), 0) < 0) return miss("write %s errno=%d", v, errno);
    if (n > 0 && pwrite(fd, old, n, 0) < 0) return miss("restore errno=%d", errno);
    return OK;
}
// "路径\0最大 最小"：init 的 SetHighestAvailableOptionValue，从最大的往下写，读回来一样才算；一个都不行就重启
static int t_highest(long pv) {
    const char *p = (const char *)pv;
    int hi, lo, got = -1;
    char b[32], old[32] = {0};
    if (sscanf(p + strlen(p) + 1, "%d %d", &hi, &lo) != 2) return skip("bad table row");
    int fd = open(p, O_RDWR | O_CLOEXEC);
    if (fd < 0) return err("open");
    ssize_t on = read(fd, old, sizeof old - 1);
    for (; hi >= lo; hi--) {
        int n = snprintf(b, sizeof b, "%d", hi);
        if (pwrite(fd, b, n, 0) != n || (n = pread(fd, b, sizeof b - 1, 0)) <= 0) continue;
        b[n] = 0;
        if ((got = atoi(b)) == hi) break;
    }
    if (on > 0 && pwrite(fd, old, on, 0) < 0) return miss("restore errno=%d", errno);
    return hi >= lo ? OK : miss("nothing down to %d accepted", lo);
}
static int t_fs(long name) {
    char b[8192] = {0}, want[40];
    int fd = open("/proc/filesystems", O_RDONLY | O_CLOEXEC);
    if (fd < 0 || read(fd, b, sizeof b - 1) <= 0) return skip("no /proc/filesystems");
    snprintf(want, sizeof want, "\t%s\n", (const char *)name);
    return strstr(b, want) ? OK : miss("not registered");
}
static int t_dm(long name) {
    static union { struct dm_ioctl d; char b[16384]; } u;
    int fd = open("/dev/device-mapper", O_RDWR | O_CLOEXEC);
    if (fd < 0) fd = open("/dev/mapper/control", O_RDWR | O_CLOEXEC);
    if (fd < 0) return err("open device-mapper");
    u.d.version[0] = 4; u.d.data_size = sizeof u; u.d.data_start = sizeof u.d;
    if (ioctl(fd, DM_LIST_VERSIONS, &u) < 0) return err("DM_LIST_VERSIONS");
    for (struct dm_target_versions *t = (void *)(u.b + u.d.data_start);; t = (void *)((char *)t + t->next)) {
        if (!strcmp(t->name, (const char *)name)) return OK;
        if (!t->next) return miss("no target");
    }
}
static int t_loop(long x) {
    (void)x;
    int fd = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    if (fd < 0) return err("open");
    return ioctl(fd, LOOP_CTL_GET_FREE) < 0 ? err("LOOP_CTL_GET_FREE") : OK;
}
static int t_mount(long name) {
    mkdir(KC_TMP "/m", 0700);
    return mount("none", KC_TMP "/m", (const char *)name, 0, NULL) < 0 ? err("mount") : OK;
}
static int t_binder(long x) {  // 照 init.rc 的写法挂，三个设备都要打得开、版本对
    static const char *const N[] = {"binder", "hwbinder", "vndbinder"};
    (void)x;
    mkdir(KC_TMP "/m", 0700);
    if (mount("binder", KC_TMP "/m", "binder", 0, "stats=global") < 0) return err("mount");
    for (int i = 0; i < 3; i++) {
        char p[64];
        struct binder_version v = {0};
        snprintf(p, sizeof p, KC_TMP "/m/%s", N[i]);
        int fd = open(p, O_RDWR | O_CLOEXEC);
        if (fd < 0) return err(N[i]);
        if (ioctl(fd, BINDER_VERSION, &v) < 0) return err("BINDER_VERSION");
        if (v.protocol_version != 8) return miss("%s protocol=%d", N[i], (int)v.protocol_version);
        if (mmap(NULL, 1 << 20, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, fd, 0) == MAP_FAILED) return err("binder mmap");
    }
    return OK;
}
static int t_checkreqprot(long x) {
    (void)x;
    mkdir(KC_TMP "/m", 0700);
    if (mount("selinuxfs", KC_TMP "/m", "selinuxfs", 0, NULL) < 0) return err("mount selinuxfs");
    int fd = open(KC_TMP "/m/checkreqprot", O_WRONLY | O_CLOEXEC);
    if (fd < 0) return err("open");
    return write(fd, "0", 1) != 1 ? err("write") : OK;
}
static int t_psi(long x) {
    (void)x;
    int fd = open("/proc/pressure/memory", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return err("open");
    static const char T[] = "some 70000 1000000";
    return write(fd, T, sizeof T) < 0 ? err("trigger") : OK;
}
// 没有 CAP_SYS_RESOURCE 的系统进程（uid 1000）要 1 秒的窗口：系统服务的 LowMemDetector、厂商的 PsiDetector（补丁 0185，只有 um_psi_any=1 时有）。
// 先换成那个 uid，再打开、写：内核看的是打开的人。返回 0 = 成了，> 0 = errno，< 0 = 没试成
static int psi_as(int uid) {
    pid_t pid = fork();
    int st;
    if (pid < 0) return -1;
    if (!pid) {
        struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
        struct __user_cap_data_struct d[2] = {{~0u, 0, 0}, {~0u, 0, 0}};
        if (syscall(__NR_setgroups, 0, NULL) < 0 || syscall(__NR_setgid, uid) < 0 || syscall(__NR_setuid, uid) < 0) _exit(255);
        if (syscall(__NR_capget, &h, d) < 0 || d[0].effective || d[1].effective) _exit(255);  // 有特权的谁都放行，看不出来
        _exit(t_psi(0) == OK ? 0 : errno && errno < 255 ? errno : 254);
    }
    return waitpid(pid, &st, 0) == pid && WIFEXITED(st) && WEXITSTATUS(st) != 255 ? WEXITSTATUS(st) : -1;
}
static int (*psi_ask)(int uid) = psi_as;  // 离线测试换掉
static int t_psi_system(long x) {
    (void)x;
    int e = psi_ask(1000);
    if (e < 0) return skip("cannot become uid 1000");
    if (e) return miss("uid 1000 errno=%d", e);
    // 普通应用不能有：那是一秒醒十次的实时线程
    e = psi_ask(10000);
    if (e < 0) return skip("cannot become uid 10000");
    if (!e) return miss("uid 10000 may do it, too");
    // 同样的字 uid 1000 刚写成，EINVAL 就是内核不让；打不开、没内存这些看不出让不让
    return e == EINVAL ? OK : skip("uid 10000 errno=%d, cannot tell", e);
}
// 厂商的系统服务从这个目录里的名字算 CPU 分几组，打不开就是空指针（补丁 0143，只有 um_cpu_policy= 时有）。不查 scaling_available_frequencies：有意不给
static const char *cpufreq_dir = "/sys/devices/system/cpu/cpufreq";  // 离线测试换成假的
static int t_cpu_policy(long x) {
    (void)x;
    DIR *d = opendir(cpufreq_dir);
    int n = 0;
    if (!d) return err("cpufreq");
    for (struct dirent *e; (e = readdir(d));) {
        const char *num = e->d_name + 6;
        char p[32], b[64] = {0};
        if (strncmp(e->d_name, "policy", 6) || !*num || num[strspn(num, "0123456789")] || strlen(num) > 4) continue;
        snprintf(p, sizeof p, "policy%.4s/related_cpus", num);
        int fd = openat(dirfd(d), p, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return err(p);
        if (read(fd, b, sizeof b - 1) < 0) return err(p);
        close(fd);
        if (!strpbrk(b, "0123456789")) return miss("%s has no CPU", p);
        n++;
    }
    closedir(d);
    return n ? OK : miss("no policy directory");
}
// dma-buf 的 system 堆（补丁 0124）：要一块、写、另一个进程映射了读和写、再读回来、还掉。
// 安卓 12 起软件解码器的缓冲从这里要，由另一个进程（媒体服务）填
static int heap_alloc(int h, size_t n) {
    struct dma_heap_allocation_data d = {.len = n, .fd_flags = O_RDWR | O_CLOEXEC};
    return ioctl(h, DMA_HEAP_IOCTL_ALLOC, &d) < 0 ? -1 : (int)d.fd;
}
static int (*heap_new)(int, size_t) = heap_alloc;  // 离线测试的电脑没有这个设备，换成 memfd
static int no_sync;  // memfd 没有下面这个 ioctl
static int cpu_sync(int fd, uint64_t f) {
    struct dma_buf_sync s = {f | DMA_BUF_SYNC_RW};
    return !no_sync && ioctl(fd, DMA_BUF_IOCTL_SYNC, &s) < 0 ? -1 : 0;
}
#define PAT(i) (0x5a5a000000000000ull + (i))
static int buf_other(int fd, size_t n) {  // 在另一个进程里：0 = 好，1 = 映射不了，2 = 读到的不对
    volatile uint64_t *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED || cpu_sync(fd, DMA_BUF_SYNC_START) < 0) return 1;
    for (size_t i = 0; i < n / 8; i++) if (p[i] != PAT(i)) return 2;
    for (size_t i = 0; i < n / 8; i++) p[i] = ~PAT(i);
    return cpu_sync(fd, DMA_BUF_SYNC_END) < 0;
}
static int buf_try(int fd, size_t n) {
    volatile uint64_t *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    int st;
    if (p == MAP_FAILED) return err("mmap");
    if (cpu_sync(fd, DMA_BUF_SYNC_START) < 0) return err("DMA_BUF_IOCTL_SYNC");
    for (size_t i = 0; i < n / 8; i++) if (p[i]) return miss("DATA new buffer not zero at %zu", i * 8);
    for (size_t i = 0; i < n / 8; i++) p[i] = PAT(i);
    if (cpu_sync(fd, DMA_BUF_SYNC_END) < 0) return err("DMA_BUF_IOCTL_SYNC");
    pid_t pid = fork();
    if (pid < 0) return err("fork");
    if (!pid) _exit(buf_other(fd, n));
    if (waitpid(pid, &st, 0) < 0 || !WIFEXITED(st)) return miss("second process status=%#x", st);
    if (WEXITSTATUS(st)) return miss(WEXITSTATUS(st) == 1 ? "second process cannot map" : "DATA second process reads something else");
    if (cpu_sync(fd, DMA_BUF_SYNC_START) < 0) return err("DMA_BUF_IOCTL_SYNC");
    for (size_t i = 0; i < n / 8; i++) if (p[i] != ~PAT(i)) return miss("DATA write of second process not seen at %zu", i * 8);
    if (cpu_sync(fd, DMA_BUF_SYNC_END) < 0) return err("DMA_BUF_IOCTL_SYNC");
    return munmap((void *)p, n) < 0 ? err("munmap") : OK;
}
static long sys_free_mb(void) { struct sysinfo i; sysinfo(&i); return (long)((unsigned long long)i.freeram * i.mem_unit >> 20); }
static long (*free_mb)(void) = sys_free_mb;  // 离线测试的电脑上别的程序在用内存，数不准
static int heap_try(int h) {
    int fd = heap_new(h, 4 << 20);
    if (fd < 0) return err("alloc");
    int r = buf_try(fd, 4 << 20);
    close(fd);
    if (r != OK) return r;
    // 还没还掉：要 32 MB 再关掉，空闲内存要回得来。别的程序也在用内存，所以三次都没回来才算
    long lost = 0;
    for (int i = 0; i < 3; i++) {
        long before = free_mb();
        if ((fd = heap_new(h, 32 << 20)) < 0) return err("alloc 32M");
        close(fd);
        for (int j = 0; j < 20 && (lost = before - free_mb()) >= 16; j++) usleep(10000);
        if (lost < 16) return OK;
    }
    return miss("32 MB buffer closed, %ld MB not given back", lost);
}
static int t_dma_heap(long x) {
    (void)x;
    int h = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    return h < 0 ? err("open") : heap_try(h);
}
// 虚拟电池（补丁 0125）：写一行「放电、0%、很烫」，安卓健康服务读的那几个文件要跟着变，而且不能真是 0% 和 68 度以上（安卓会自己关机）
static int batt_file(const char *f, const char *want) {
    char path[160], got[64];
    snprintf(path, sizeof path, KC_BATT "/%s", f);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? -1 : read(fd, got, sizeof got - 1);
    if (fd >= 0) close(fd);
    if (n < 0) return miss("%s errno=%d", f, errno);
    got[n] = 0;
    got[strcspn(got, "\n")] = 0;
    return strcmp(got, want) ? miss("%s is \"%s\", not \"%s\"", f, got, want) : OK;
}
static int t_battery(long x) {
    (void)x;
    static const char LINE[] = "0,3,0,999,3500,1000000";
    static const char *const F[][2] = {
        {"power_supply/battery/type", "Battery"}, {"power_supply/battery/present", "1"}, {"power_supply/battery/capacity", "2"},
        {"power_supply/battery/status", "Discharging"}, {"power_supply/battery/health", "Good"}, {"power_supply/battery/temp", "600"},
        {"power_supply/battery/voltage_now", "3500000"}, {"power_supply/charger/type", "Mains"}, {"power_supply/charger/online", "0"},
    };
    int fd = open(KC_BATT "/vmbatt", O_WRONLY | O_CLOEXEC);
    if (fd < 0) return err("open vmbatt");
    if (write(fd, LINE, sizeof LINE - 1) != sizeof LINE - 1) return err("write");
    for (size_t i = 0; i < sizeof F / sizeof F[0]; i++) if (batt_file(F[i][0], F[i][1]) != OK) return MISS;
    // 有它的话，安卓写着 Critical 就关机，不管电量多少
    return access(KC_BATT "/power_supply/battery/capacity_level", F_OK) == 0 ? miss("capacity_level is there") : OK;
}
// 安卓 10、11 的 /dev/ion（补丁 0127），照它们的 libion 的用法：只读打开；还掉 0 号句柄要答 ENOTTY，它才走新接口；哪个堆都行。
// 平时由 vinit 按版本打开，这次测试没有镜像，自己打开
#define ION_ALLOC 0xc0184900u
#define ION_FREE 0xc0044901u
static int ion_alloc(int h, size_t n) {
    struct { uint64_t len; uint32_t heaps, flags, fd, unused; } a = {.len = n, .heaps = ~0u, .flags = 1};
    return ioctl(h, ION_ALLOC, &a) < 0 ? -1 : (int)a.fd;
}
static int ion_modern(int h) {
    int zero = 0;
    if (ioctl(h, ION_FREE, &zero) == 0) return miss("old interface with handles");
    return errno == ENOTTY ? OK : err("ION_IOC_FREE");
}
static int t_ion(long x) {
    (void)x;
    if (access("/dev/ion", F_OK) < 0) {
        int fd = open("/sys/module/kernel/parameters/um_ion", O_WRONLY | O_CLOEXEC);
        if (fd < 0) return err("um_ion");
        if (write(fd, "1", 1) != 1) return err("um_ion=1");
        close(fd);
    }
    int h = open("/dev/ion", O_RDONLY | O_CLOEXEC);
    if (h < 0) return err("open");
    int r = ion_modern(h);
    heap_new = ion_alloc;
    return r == OK ? heap_try(h) : r;
}
static int t_cgroup(long name) {
    char b[4096] = {0}, want[40];
    int fd = open("/proc/cgroups", O_RDONLY | O_CLOEXEC);
    if (fd < 0 || read(fd, b, sizeof b - 1) <= 0) return err("/proc/cgroups");
    snprintf(want, sizeof want, "\n%s\t", (const char *)name);
    return strstr(b, want) ? OK : miss("no controller");
}

// ---- 系统调用 ----
static int t_ns(long f) { return unshare(f) < 0 ? err("unshare") : OK; }
static int t_sys(long nr) {  // 只看有没有这个系统调用：参数全错，ENOSYS 才算没有
    syscall(nr, -1L, -1L, -1L, -1L, -1L, -1L);
    return errno == ENOSYS ? miss("ENOSYS") : OK;
}
// 内存还给手机（补丁 0128，/proc/um_give_back）：还的是空闲的页，正在用的一个字节都不能变，再要来的页是空的
#define GB (32u << 20)
static uint64_t *gb_used;
static int gb_ask(long *mb) {
    char b[600], *p;
    int fd = open("/proc/um_give_back", O_RDWR | O_CLOEXEC);
    if (fd < 0 || write(fd, "free=24 keep=0", 14) != 14) return -1;
    ssize_t n = pread(fd, b, sizeof b - 1, 0);
    b[n > 0 ? n : 0] = 0;
    *mb = (p = strstr(b, " given=")) ? atol(p + 7) : -1;
    return close(fd);
}
static int (*give_back)(long *) = gb_ask;  // 离线测试的电脑没有这个文件
static int t_give_back(long x) {
    (void)x;
    uint64_t *f[2];
    long mb = 0;
    for (int i = 0; i < 2; i++) {
        f[i] = mmap(NULL, GB, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (f[i] == MAP_FAILED) return err("mmap");
        for (size_t k = 0; k < GB / 8; k++) f[i][k] = PAT(k);
    }
    gb_used = f[0];
    if (munmap(f[1], GB) < 0) return err("munmap");
    if (give_back(&mb) < 0) return errno == ENOENT ? skip("no /proc/um_give_back") : errno == EBUSY ? skip("busy: the try before still runs") : err("um_give_back");
    for (size_t k = 0; k < GB / 8; k++) if (f[0][k] != PAT(k)) return miss("DATA memory in use changed at %zu", k * 8);
    f[1] = mmap(NULL, GB, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (f[1] == MAP_FAILED) return err("mmap");
    // 每页先写一个字：只读的话内核给的是公用的零页，不是真的新页
    for (size_t k = 511; k < GB / 8; k += 512) f[1][k] = PAT(k);
    for (size_t k = 0; k < GB / 8; k++) if (f[1][k] != (k % 512 == 511 ? PAT(k) : 0)) return miss("DATA new page not zero at %zu", k * 8);
    return mb >= 8 ? OK : miss("only %ld MB given back", mb);
}
static int t_memfd(long x) {
    (void)x;
    int fd = syscall(__NR_memfd_create, "kc", 3u);
    if (fd < 0) return err("memfd_create");
    if (ftruncate(fd, 4096) < 0) return err("ftruncate");
    return fcntl(fd, 1033 /* F_ADD_SEALS */, 0x10 /* F_SEAL_FUTURE_WRITE */) < 0 ? err("F_SEAL_FUTURE_WRITE") : OK;
}
static int t_ashmem_size(long x) {  // 安卓 16 的 libcutils 用它认 memfd，答不出就去开 /dev/ashmem（补丁 0121）
    (void)x;
    int fd = syscall(__NR_memfd_create, "kc", 3u);
    if (fd < 0 || ftruncate(fd, 8192) < 0) return err("memfd");
    int n = ioctl(fd, _IO(0x77, 4) /* ASHMEM_GET_SIZE */);
    return n < 0 ? err("ASHMEM_GET_SIZE") : n == 8192 ? OK : miss("size=%d", n);
}
static int t_uffd(long feat) {
    int fd = syscall(__NR_userfaultfd, O_CLOEXEC | O_NONBLOCK | 1);
    if (fd < 0) return err("userfaultfd");
    struct uffdio_api a = {.api = UFFD_API, .features = 0};
    if (ioctl(fd, UFFDIO_API, &a) < 0) return err("UFFDIO_API");
    return ((long)a.features & feat) == feat ? OK : miss("features=%llx", (unsigned long long)a.features);
}
// ART（安卓 15 起）的用法：不开线程等，缺页直接给自己一个 SIGBUS，在信号处理里把那一页补上，回去接着读。
// 参数 1 只给离线测试用：处理函数不补，应当报出来
static int ufd, nofill;
static char *upage, *usrc;
static size_t upsz;
static sigjmp_buf ujmp;
static void on_bus(int sig, siginfo_t *si, void *uc) {
    struct uffdio_copy c = {.dst = (uintptr_t)upage, .src = (uintptr_t)usrc, .len = upsz};
    (void)sig, (void)uc;
    if ((char *)si->si_addr < upage || (char *)si->si_addr >= upage + upsz) siglongjmp(ujmp, 1);
    if (nofill || ioctl(ufd, UFFDIO_COPY, &c) < 0) siglongjmp(ujmp, 2);
}
static int t_uffd_sigbus(long broken) {
    nofill = broken;
    ufd = syscall(__NR_userfaultfd, O_CLOEXEC | 1 /* UFFD_USER_MODE_ONLY */);
    if (ufd < 0) return OK;  // 内核说没有，ART 就不用它，没有「说有却不好使」；没有这件事另有一项报
    struct uffdio_api a = {.api = UFFD_API, .features = UFFD_FEATURE_SIGBUS};
    if (ioctl(ufd, UFFDIO_API, &a) < 0) return OK;  // 同上
    upsz = sysconf(_SC_PAGESIZE);
    char *m = mmap(NULL, 2 * upsz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) return err("mmap");
    usrc = m;
    upage = m + upsz;
    memset(usrc, 0x5a, upsz);
    struct uffdio_register r = {.range = {(uintptr_t)upage, upsz}, .mode = UFFDIO_REGISTER_MODE_MISSING};
    if (ioctl(ufd, UFFDIO_REGISTER, &r) < 0) return err("UFFDIO_REGISTER");
    struct sigaction sa = {.sa_sigaction = on_bus, .sa_flags = SA_SIGINFO};
    sigaction(SIGBUS, &sa, NULL);
    int j = sigsetjmp(ujmp, 1);
    if (j) return j == 1 ? miss("SIGBUS with a wrong address") : err("UFFDIO_COPY");
    char v = *(volatile char *)(upage + 100);
    return v == 0x5a ? OK : miss("read %#x, no SIGBUS", v);
}
// UFFDIO_MOVE：安卓 16 起的 ART 用它把整页搬到新地方，不复制。搬错了 App 的数据就坏了，所以不只看有没有：
// 一遍遍填、搬、比，旧地方要空，同时两个线程一直在读（读到还没搬来的页要等）；最后搬一次零页。
// 参数只给离线测试用：1 = 复制而不是搬，2 = 搬到别的页，3 = 骗读的线程说下一轮已经搬完，4 = 零页写坏了
#define MP 16
static char *mv_src, *mv_dst;
static atomic_int mv_cur, mv_stop, mv_err, mv_pass[2];  // mv_cur = 搬完的最后一轮
#define MV(r, i) (0x5a00000000000000ull | (uint64_t)(r) << 16 | (i))
static uint64_t word(const char *p, size_t off) { return *(volatile const uint64_t *)(p + off); }
static int mv_is(uint64_t v, int i, int round) { return (v & ~0xffffffff0000ull) == MV(0, i) && (int)(v >> 16 & 0xffffffff) >= round; }
static void *mv_reader(void *n) {
    while (!mv_stop && !mv_err) {
        for (int i = 0; i < MP; i++) {
            int c = mv_cur;
            uint64_t a = word(mv_dst, i * upsz), b = word(mv_dst, (i + 1) * upsz - 8);
            if (!mv_is(a, i, c) || !mv_is(b, i, c)) mv_err = 1;
            uint64_t s = word(mv_src, i * upsz);  // 旧地方：空的，或者已经是下一轮填的
            if (s && !mv_is(s, i, c + 1)) mv_err = 2;
        }
        ++*(atomic_int *)n;
    }
    return NULL;
}
static int mv(char *d, char *s, size_t n) {
    for (int again = 0; n;) {
        struct uffdio_move m = {.dst = (uintptr_t)d, .src = (uintptr_t)s, .len = n};
        int r = ioctl(ufd, UFFDIO_MOVE, &m);
        if (r < 0 && ((errno != EAGAIN && errno != EBUSY) || (m.move <= 0 && again++ > 500))) return -1;
        if (m.move > 0) { d += m.move; s += m.move; n -= m.move; }  // 只搬了一部分：接着搬
        else if (r == 0) { errno = EIO; return -1; }
        else usleep(100);
    }
    return 0;
}
static int mv_same(const char *p, uint64_t v) {
    for (size_t o = 0; o < upsz; o += 8) if (word(p, o) != v) return 0;
    return 1;
}
static int t_uffd_move(long broken) {
    ufd = syscall(__NR_userfaultfd, O_CLOEXEC | 1 /* UFFD_USER_MODE_ONLY */);
    if (ufd < 0) return err("userfaultfd");
    struct uffdio_api a = {.api = UFFD_API, .features = UFFD_FEATURE_MOVE};
    if (ioctl(ufd, UFFDIO_API, &a) < 0) return err("UFFD_FEATURE_MOVE");
    upsz = sysconf(_SC_PAGESIZE);
    // 旧地方 MP 页、一张零页、一张旁观的零页；新地方 MP 页、一页给零页
    char *m = mmap(NULL, (2 * MP + 3) * upsz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) return err("mmap");
    mv_src = m;
    char *zero = m + MP * upsz, *other = zero + upsz, *zdst = other + (MP + 1) * upsz;
    mv_dst = other + upsz;
    struct uffdio_register reg = {.range = {(uintptr_t)mv_dst, (MP + 1) * upsz}, .mode = UFFDIO_REGISTER_MODE_MISSING};
    if (ioctl(ufd, UFFDIO_REGISTER, &reg) < 0) return err("UFFDIO_REGISTER");
    mv_cur = -1;
    pthread_t t[2];
    for (int i = 0; i < 2; i++) if ((errno = pthread_create(&t[i], NULL, mv_reader, &mv_pass[i]))) return err("pthread_create");
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    // 至少 50 轮，读的线程每个也要读够 3 遍；慢的机器到 1.5 秒为止
    for (int r = 0; !mv_err; r++) {
        clock_gettime(CLOCK_MONOTONIC, &t1);
        if ((r >= 50 && mv_pass[0] >= 3 && mv_pass[1] >= 3) || (t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_nsec - t0.tv_nsec) / 1000000 > 1500) break;
        for (int i = 0; i < MP; i++) for (size_t o = 0; o < upsz; o += 8) *(volatile uint64_t *)(mv_src + i * upsz + o) = MV(r, i);
        if (madvise(mv_dst, MP * upsz, MADV_DONTNEED) < 0) return err("MADV_DONTNEED");
        if (broken == 1) {
            struct uffdio_copy c = {.dst = (uintptr_t)mv_dst, .src = (uintptr_t)mv_src, .len = MP * upsz};
            if (ioctl(ufd, UFFDIO_COPY, &c) < 0) return err("UFFDIO_COPY");
        } else if (broken == 2) {
            for (int i = 0; i < MP; i++) if (mv(mv_dst + i * upsz, mv_src + (MP - 1 - i) * upsz, upsz) < 0) return err("UFFDIO_MOVE");
        } else if (mv(mv_dst, mv_src, MP * upsz) < 0) return err("UFFDIO_MOVE");
        for (int i = 0; i < MP; i++) {
            if (!mv_same(mv_dst + i * upsz, MV(r, i))) return miss("DATA wrong content at the new place, round %d page %d", r, i);
            if (!mv_same(mv_src + i * upsz, 0)) return miss("DATA old place not empty, round %d page %d", r, i);
        }
        mv_cur = r + (broken == 3);
        sched_yield();
    }
    mv_stop = 1;
    for (int i = 0; i < 2; i++) pthread_join(t[i], NULL);
    if (mv_err) return miss(mv_err == 1 ? "DATA another thread reads old content at the new place" : "DATA another thread reads old content at the old place");
    // 只读过没写过的页是大家共用的零页：搬过去以后再写，别处的零页不能跟着变
    if (word(zero, 0) || word(other, 0)) return miss("DATA fresh page not zero");
    if (mv(zdst, zero, upsz) < 0) return err("UFFDIO_MOVE zero page");
    if (!mv_same(zdst, 0)) return miss("DATA moved zero page not zero");
    memset(zdst, 0x77, upsz);
    if (broken == 4) *other = 1;
    if (!mv_same(zero, 0) || !mv_same(other, 0)) return miss("DATA write to a moved zero page shows elsewhere");
    return mv_same(zdst, 0x7777777777777777ull) ? OK : miss("DATA write to a moved zero page lost");
}
static int t_membarrier(long x) {
    (void)x;
    long c = syscall(__NR_membarrier, 0, 0, 0);
    if (c < 0) return err("membarrier");
    return c & MEMBARRIER_CMD_PRIVATE_EXPEDITED ? OK : miss("cmds=%lx", c);
}
static int t_vmaname(long x) {
    (void)x;
    void *p = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return prctl(0x53564d41, 0, p, 4096, "kc") < 0 ? err("PR_SET_VMA") : OK;
}
static int t_mremap(long x) {  // ART 的并发压缩 GC：MREMAP_DONTUNMAP
    (void)x;
    void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    // 手机的 libc 把第 5 个参数原样交给内核当新地址：不写就是寄存器里的垃圾值，v141 在手机上因此误报 EINVAL
    return mremap(p, 4096, 4096, MREMAP_MAYMOVE | 4, NULL) == MAP_FAILED ? err("MREMAP_DONTUNMAP") : OK;
}
static int t_seccomp(long x) {
    (void)x;
    unsigned act = SECCOMP_RET_TRAP;
    return syscall(__NR_seccomp, SECCOMP_GET_ACTION_AVAIL, 0, &act) < 0 ? err("seccomp") : OK;
}
static int t_futex_pi(long x) {
    (void)x;
    static uint32_t f;
    f = 0;
    if (syscall(__NR_futex, &f, FUTEX_LOCK_PI | FUTEX_PRIVATE_FLAG, 0, NULL, NULL, 0) < 0) return err("FUTEX_LOCK_PI");
    return syscall(__NR_futex, &f, FUTEX_UNLOCK_PI | FUTEX_PRIVATE_FLAG, 0, NULL, NULL, 0) < 0 ? err("FUTEX_UNLOCK_PI") : OK;
}
static int t_alarm(long clk) {
    int fd = syscall(__NR_timerfd_create, clk, O_CLOEXEC);
    return fd < 0 ? err("timerfd_create") : OK;
}
// 厂商系统的线程多，内核的线程栈一时要不到连续的内存，pthread_create 就失败，系统服务跟着死（补丁 0151：栈池，和会等的 clone）。
// 512 是为了超过 256 个的栈池。没有内存时补丁会等，最多 3 秒，那样算卡住（STUCK），不算缺：手机内存紧的时候本来就会
#define THREADS 512
static pthread_mutex_t gate = PTHREAD_MUTEX_INITIALIZER;
static void *at_gate(void *x) { pthread_mutex_lock(&gate); pthread_mutex_unlock(&gate); return x; }
static int thread_real(pthread_t *t, const pthread_attr_t *a) { return pthread_create(t, a, at_gate, NULL); }
static int (*thread_new)(pthread_t *, const pthread_attr_t *) = thread_real;  // 离线测试换成到第几个就失败的
static int t_threads(long x) {
    (void)x;
    static pthread_t t[THREADS];
    pthread_attr_t a;
    int n = 0, e = 0;
    pthread_attr_init(&a);
    if ((errno = pthread_attr_setstacksize(&a, 64 << 10))) return err("stack size");
    pthread_mutex_lock(&gate);  // 都停在这里，512 个同时在
    while (n < THREADS && !(e = thread_new(&t[n], &a))) n++;
    pthread_mutex_unlock(&gate);
    for (int i = 0; i < n; i++) pthread_join(t[i], NULL);
    return e ? miss("thread %d of %d errno=%d", n + 1, THREADS, e) : OK;
}
static int t_perf(long x) {
    (void)x;
    struct { uint32_t type, size; uint64_t cfg, r[14]; } a = {1, sizeof a, 1, {0}};
    return syscall(__NR_perf_event_open, &a, 0, -1, -1, 0) < 0 && (errno == ENOSYS || errno == ENOENT) ? err("perf_event_open") : OK;
}
static int t_uclamp(long x) {
    (void)x;
    struct { uint32_t size, policy; uint64_t flags; int32_t nice; uint32_t prio; uint64_t rt, dl, per; uint32_t umin, umax; } a = {56, 0, 0x20, 0, 0, 0, 0, 0, 0, 1024};
    return syscall(__NR_sched_setattr, 0, &a, 0) < 0 ? err("sched_setattr uclamp") : OK;
}

// ---- 网络 ----
struct xt_rev { char name[29]; uint8_t rev; };
// "4owner/1"：v4 的 owner 第 1 版。iptables 只会用固定的那一版，所以只有别的版本也算没有
static int xt(int target, const char *spec) {
    int v6 = spec[0] == '6', s = socket(v6 ? AF_INET6 : AF_INET, SOCK_RAW | SOCK_CLOEXEC, v6 ? IPPROTO_ICMPV6 : IPPROTO_ICMP);
    if (s < 0) return err("raw socket");
    struct xt_rev r = {{0}, 0};
    const char *sl = strchr(spec, '/');
    snprintf(r.name, sizeof r.name, "%.*s", (int)(sl - spec - 1), spec + 1);
    r.rev = atoi(sl + 1);
    socklen_t n = sizeof r;
    int opt = (v6 ? 68 : 66) + target;  // GET_REVISION_{MATCH,TARGET}
    return getsockopt(s, v6 ? IPPROTO_IPV6 : IPPROTO_IP, opt, &r, &n) < 0 ? err("xtables") : OK;
}
static int t_match(long n) { return xt(0, (const char *)n); }
static int t_target(long n) { return xt(1, (const char *)n); }
static int t_table(long nv) {  // "4filter" / "6nat"
    const char *n = (const char *)nv;
    int v6 = n[0] == '6';
    struct { char name[32]; unsigned r[1 + 5 + 5 + 2]; } i = {{0}, {0}};
    snprintf(i.name, sizeof i.name, "%s", n + 1);
    int s = socket(v6 ? AF_INET6 : AF_INET, SOCK_RAW | SOCK_CLOEXEC, v6 ? IPPROTO_ICMPV6 : IPPROTO_ICMP);
    socklen_t l = sizeof i;
    if (s < 0) return err("raw socket");
    return getsockopt(s, v6 ? IPPROTO_IPV6 : IPPROTO_IP, 64, &i, &l) < 0 ? err("GET_INFO") : OK;
}
// netd 的用法：先把程序挂在 cgroup 上，再开 socket 收发。真走一遍本机的 UDP 和 TCP：数据要到，挂上的每个程序都要跑过
#define NEW 0x100  // 加上安卓 15 起才挂的那几种
static const struct { int v6, neu, type, att; const char *name; } HOOKS[] = {  // v6：0 = 都要，4、6 = 只那一种
    {0, 0, SO, BPF_CGROUP_INET_SOCK_CREATE, "sock_create"}, {0, 0, SK, BPF_CGROUP_INET_INGRESS, "ingress"}, {0, 0, SK, BPF_CGROUP_INET_EGRESS, "egress"},
    {0, 1, SO, BPF_CGROUP_INET_SOCK_RELEASE, "sock_release"}, {0, 1, OPT, BPF_CGROUP_GETSOCKOPT, "getsockopt"}, {0, 1, OPT, BPF_CGROUP_SETSOCKOPT, "setsockopt"},
    {4, 1, SA, BPF_CGROUP_INET4_BIND, "bind4"}, {4, 1, SA, BPF_CGROUP_INET4_CONNECT, "connect4"}, {4, 1, SA, BPF_CGROUP_UDP4_SENDMSG, "sendmsg4"}, {4, 1, SA, BPF_CGROUP_UDP4_RECVMSG, "recvmsg4"},
    {6, 1, SA, BPF_CGROUP_INET6_BIND, "bind6"}, {6, 1, SA, BPF_CGROUP_INET6_CONNECT, "connect6"}, {6, 1, SA, BPF_CGROUP_UDP6_SENDMSG, "sendmsg6"}, {6, 1, SA, BPF_CGROUP_UDP6_RECVMSG, "recvmsg6"},
};
#define NHOOK (int)(sizeof HOOKS / sizeof HOOKS[0])
static int loop_sock(int af, int type, struct sockaddr_storage *a, socklen_t *l) {  // l 不是 NULL：绑到本机地址，写回端口
    struct timeval t = {1, 0};
    int s = socket(af, type | SOCK_CLOEXEC, 0);
    if (s < 0 || setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t) < 0 || setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &t, sizeof t) < 0) return -1;
    if (!l) return s;
    memset(a, 0, sizeof *a);
    a->ss_family = af;
    if (af == AF_INET6) ((struct sockaddr_in6 *)a)->sin6_addr = in6addr_loopback;
    else ((struct sockaddr_in *)a)->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    *l = af == AF_INET6 ? sizeof(struct sockaddr_in6) : sizeof(struct sockaddr_in);
    return bind(s, (void *)a, *l) < 0 || getsockname(s, (void *)a, l) < 0 ? -1 : s;
}
static int traffic(int af) {
    struct sockaddr_storage a, from;
    socklen_t l, fl = sizeof from;
    char b[8] = {0};
    int v = 0, s = loop_sock(af, SOCK_DGRAM, &a, &l), c = loop_sock(af, SOCK_DGRAM, NULL, NULL);
    if (s < 0 || c < 0) return err("udp socket");
    if (sendto(c, "kc-udp", 6, 0, (void *)&a, l) != 6) return err("udp sendto");
    if (recvfrom(s, b, sizeof b, 0, (void *)&from, &fl) != 6 || memcmp(b, "kc-udp", 6)) return err("udp recvfrom");
    close(s);
    close(c);
    s = loop_sock(af, SOCK_STREAM, &a, &l);
    c = loop_sock(af, SOCK_STREAM, NULL, NULL);
    if (s < 0 || c < 0 || listen(s, 1) < 0) return err("tcp socket");
    if (connect(c, (void *)&a, l) < 0) return err("tcp connect");
    int d = accept4(s, NULL, NULL, SOCK_CLOEXEC);
    if (d < 0) return err("tcp accept");
    if (write(c, "kc-tcp", 6) != 6 || read(d, b, sizeof b) != 6 || memcmp(b, "kc-tcp", 6)) return err("tcp data");
    l = sizeof v;
    if (getsockopt(c, SOL_SOCKET, SO_TYPE, &v, &l) < 0 || v != SOCK_STREAM) return err("getsockopt");
    close(d);
    close(c);
    close(s);
    return OK;
}
static int t_net(long v) {
    int fam = v & 0xf, p[NHOOK], res = OK;
    struct ifreq ifr = {.ifr_name = "lo"};
    if (!own_net) return skip("no private network");  // 不能把计数程序的流量和虚拟机的混在一起
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (s < 0 || ioctl(s, SIOCGIFFLAGS, &ifr) < 0) return err("lo");
    ifr.ifr_flags |= IFF_UP;
    if (ioctl(s, SIOCSIFFLAGS, &ifr) < 0) return err("lo up");
    int m = map_new(BPF_MAP_TYPE_ARRAY, 4, 8, NHOOK, 0);
    if (m < 0) return err("map");
    if (cg2() < 0) return err("mount cgroup2");
    for (int i = 0; i < NHOOK; i++) {
        p[i] = -1;
        if ((HOOKS[i].v6 && HOOKS[i].v6 != fam) || (HOOKS[i].neu && !(v & NEW)) || res != OK) continue;
        // 计数加一，放行
        struct bpf_insn in[] = {I(BPF_ST | BPF_MEM | BPF_W, 10, 0, -4, i), MOVR(2, 10), I(BPF_ALU64 | BPF_ADD | BPF_K, 2, 0, 0, -4), LDMAP(1, m),
            CALL(BPF_FUNC_map_lookup_elem), I(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 2, 0), MOVI(1, 1), I(BPF_STX | BPF_ATOMIC | BPF_DW, 0, 1, 0, BPF_ADD), MOVI(0, 1), EXIT()};
        p[i] = load(HOOKS[i].type, HOOKS[i].att, in, sizeof in / sizeof in[0]);
        if (p[i] < 0 || attach(p[i], HOOKS[i].att) < 0) res = miss("%s %s errno=%d", p[i] < 0 ? "load" : "attach", HOOKS[i].name, errno);
    }
    if (res == OK) res = traffic(fam == 6 ? AF_INET6 : AF_INET);
    for (int i = 0; i < NHOOK; i++) {
        uint64_t n = 0;
        union bpf_attr a = {0};
        if (p[i] < 0) continue;
        detach(p[i], HOOKS[i].att);
        a.map_fd = m; a.key = (uintptr_t)&i; a.value = (uintptr_t)&n;
        if (res == OK && (bpf(BPF_MAP_LOOKUP_ELEM, &a) < 0 || !n)) res = miss("%s never ran", HOOKS[i].name);
    }
    return res;
}
static int nl(void *req, size_t len) {
    int s = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    char b[4096];
    if (s < 0 || send(s, req, len, 0) < 0) return -errno;
    ssize_t n = recv(s, b, sizeof b, 0);
    struct nlmsghdr *h = (void *)b;
    if (n < (ssize_t)sizeof *h) return -EIO;
    return h->nlmsg_type == NLMSG_ERROR ? ((struct nlmsgerr *)NLMSG_DATA(h))->error : 0;
}
static int t_clsact(long x) {
    (void)x;
    struct { struct nlmsghdr h; struct tcmsg t; struct rtattr a; char k[8]; } r = {
        {sizeof r, RTM_NEWQDISC, NLM_F_REQUEST | NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL, 1, 0},
        {.tcm_family = AF_UNSPEC, .tcm_ifindex = 1, .tcm_handle = 0xffff0000, .tcm_parent = TC_H_CLSACT}, {RTA_LENGTH(7), TCA_KIND}, "clsact"};
    int e = nl(&r, sizeof r);
    return e < 0 ? miss("clsact errno=%d", -e) : OK;
}
static int t_tun(long x) {
    (void)x;
    int fd = open("/dev/tun", O_RDWR | O_CLOEXEC);
    if (fd < 0) fd = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
    return fd < 0 ? err("open tun") : OK;
}
static int t_sock(long fp) { int s = socket(fp >> 16, SOCK_RAW | SOCK_CLOEXEC, fp & 0xffff); return s < 0 ? err("socket") : OK; }

// kind：0 = part，1 = fatal，2 = off（有意不做的）
struct check { const char *id; short from, to; char kind; int (*fn)(long); long arg; const char *zh; };
#define ANY 29, 99
#define S(x) ((long)(x))
#include "kcheck_table.h"

static long ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000L + t.tv_nsec / 1000000; }

// 返回 -1 = 连子进程都开不了：不是这一项的事，后面的也不用试了
static int once(const struct check *c, char *out, size_t cap) {
    int p[2];
    out[0] = 0;
    if (pipe2(p, O_CLOEXEC) < 0) { snprintf(out, cap, "pipe errno=%d", errno); return -1; }
    pid_t pid = fork();
    if (pid < 0) { snprintf(out, cap, "fork errno=%d", errno); close(p[0]); close(p[1]); return -1; }
    if (!pid) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        signal(SIGPIPE, SIG_IGN);
        // 没有挂载命名空间就不做会挂东西的检查：绝不能在根上留下挂载点
        int own = unshare(CLONE_NEWNS) == 0 && mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) == 0 && mount("tmpfs", KC_TMP, "tmpfs", 0, NULL) == 0;
        // net/core 的 sysctl 只有最初的网络命名空间里有；真碰网络的检查才换一个新的，不留东西在虚拟机的网络里
        if (c->fn != t_sysctl && c->fn != t_file) own_net = unshare(CLONE_NEWNET) == 0;
        int st = SKIP;
        if (!own && (c->fn == t_attach || c->fn == t_sk_storage || c->fn == t_pin || c->fn == t_mount || c->fn == t_binder || c->fn == t_checkreqprot || c->fn == t_net
                     || c->fn == t_gpu_map || c->fn == t_run || c->fn == t_gpu_event))
            skip("no private mount");
        else st = c->fn(c->arg);
        if (write(p[1], why, strlen(why)) < 0) {}
        _exit(st);
    }
    close(p[1]);
    long end = ms() + 3000;
    int st, r = -1, killed = 0;
    while (waitpid(pid, &st, WNOHANG) == 0) {
        if (ms() > end) {
            // 卡在内核里的杀不掉：再等一秒就不管它了，后面的还要试
            if (killed++) break;
            kill(pid, SIGKILL);
            end = ms() + 1000;
        }
        usleep(200);
    }
    int hung = killed > 1 || (killed && WIFSIGNALED(st));  // 杀之前刚好做完了的，结果照算
    if (!hung) {
        ssize_t n = read(p[0], out, cap - 1);
        out[n > 0 ? n : 0] = 0;
    }
    close(p[0]);
    if (hung) { snprintf(out, cap, killed > 1 ? "hung, cannot be killed" : "hung 3s"); r = STUCK; }
    else if (WIFSIGNALED(st)) { snprintf(out, cap, "signal %d", WTERMSIG(st)); r = CRASH; }
    else r = WEXITSTATUS(st);
    for (char *q = out; *q; q++) if (*q == '\n') *q = ' ';
    return r;
}
static int run(const struct check *c, char *out, size_t cap) {
    int r = once(c, out, cap);
    return r == STUCK || r == CRASH ? once(c, out, cap) : r;  // 可能只是碰巧，再试一次
}

int main(int argc, char **argv) {
    static const char *const WORD[] = {"ok", "miss", "skip", "stuck", "crash"}, *const KIND[] = {"part", "fatal", "off"};
    int api = argc > 1 ? atoi(argv[1]) : 0, all = argc > 2 && !strcmp(argv[2], "--all"), n[5] = {0}, lack[3] = {0}, rows = 0;
    struct rlimit rl = {RLIM_INFINITY, RLIM_INFINITY};
    setrlimit(RLIMIT_MEMLOCK, &rl);
    setvbuf(stdout, NULL, _IOLBF, 0);
    long t0 = ms();
#define EACH(c) for (const struct check *c = CHECKS; c < CHECKS + sizeof CHECKS / sizeof CHECKS[0]; c++) if (!api || (api >= c->from && api <= c->to))
    EACH(c) rows++;
    printf("KC begin api=%d rows=%d\n", api, rows);
    int sw = open(KC_SWITCH, O_RDONLY | O_CLOEXEC);
    char on = 0;
    if (sw >= 0 && read(sw, &on, 1) == 1) printf("KC trace %d\n", on == 'Y' || on == '1');
    if (sw >= 0) close(sw);
    EACH(c) {
        printf("KC run %s \n", c->id);
        char out[200];
        long t = ms();
        int r = run(c, out, sizeof out);
        if (r < 0) { printf("KC stop %s %s\n", c->id, out); return 1; }
        if (r > CRASH) { snprintf(out, sizeof out, "exit %d", r); r = SKIP; }
        if (r == SKIP && c->kind == 2) r = MISS;  // 程序类型是有意不做的，它的 helper 不用说成「没法判断」
        n[r]++;
        lack[(int)c->kind] += r == MISS;
        if (r != OK) printf("KC %s %s %s api=%d-%d %s | %s\n", WORD[r], KIND[(int)c->kind], c->id, c->from, c->to, out, c->zh);
        else if (all) printf("KC ok %s %ldms\n", c->id, ms() - t);
    }
    printf("KC done api=%d ok=%d fatal=%d part=%d skip=%d stuck=%d crash=%d off=%d ms=%ld\n", api, n[OK], lack[1], lack[0], n[SKIP], n[STUCK], n[CRASH], lack[2], ms() - t0);
    return 0;
}
