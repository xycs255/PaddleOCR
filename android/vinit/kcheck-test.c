// kcheck 的反例：把每种「有却不好使」造出来，看检查报不报；卡住、崩溃的也要认得出，不耽误后面的。由 kcheck-test.sh 编译运行。
#define main kcheck_main
#include "kcheck.c"
#undef main

static int bad;
static int t_hang(long x) { while (pause() < 0) {} return x; }
static int t_crash(long x) { if (x) abort(); return OK; }
static int *tries;  // 和子进程共用
static int t_slow_once(long x) { if (!(*tries)++) t_hang(x); return OK; }
static int t_crash_once(long sig) { if (!(*tries)++) raise(sig); return OK; }
static int t_exit(long x) { _exit(x); }

static void want(const char *name, int (*fn)(long), long arg, int res, const char *text) {
    struct check c = {name, 29, 99, 1, fn, arg, ""};
    char out[200];
    int r = run(&c, out, sizeof out);
    int ok = r == res && strstr(out, text);
    printf("  %s %s -> %d %s\n", ok ? "ok  " : "FAIL", name, r, out);
    bad |= !ok;
}

int main(void) {
    long t0 = ms();
    want("卡住", t_hang, 0, STUCK, "hung 3s");
    if (ms() - t0 > 7800) { puts("  FAIL 卡住的没有按时杀掉"); bad = 1; }
    tries = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    want("只慢了一次的再试就好", t_slow_once, 0, OK, "");
    *tries = 0;
    want("只崩了一次的再试就好", t_crash_once, SIGKILL, OK, "");
    want("两次都崩溃，不算缺", t_crash, 1, CRASH, "signal 6");
    want("没有的退出码照样交回来", t_exit, 77, 77, "");
    want("别的程序类型的 helper", t_helper, H(BPF_PROG_TYPE_SOCKET_FILTER, 0, BPF_FUNC_redirect), MISS, "no helper");
    want("没有的 helper", t_helper, H(CLS, 0, 9999), MISS, "no helper");
    want("有的 helper", t_helper, H(CLS, 0, BPF_FUNC_redirect), OK, "");
    want("没有的程序类型", t_prog, PT(200, 0), MISS, "BPF_PROG_LOAD errno=22");
    want("没有的程序类型的 helper 不算缺", t_helper, H(200, 0, 1), SKIP, "prog type itself missing");
    want("挂不上的类型", t_attach, PT(SK, BPF_CGROUP_INET4_CONNECT), MISS, "errno=");
    want("没有的 map", t_map, 200, MISS, "errno=22");
    want("socket 存储", t_sk_storage, 0, OK, "");
    want("socket 存储没建出来", t_sk_storage, 1, MISS, "storage not created errno=2");
    want("缺页的 SIGBUS", t_uffd_sigbus, 0, OK, "");
    want("缺页补不上", t_uffd_sigbus, 1, MISS, "UFFDIO_COPY");
    want("没有的 userfaultfd 功能", t_uffd, 1L << 40, MISS, "features=");
    want("sysctl 没有这个文件", t_highest, S("/proc/sys/vm/no-such\0" "3 1"), MISS, "open errno=2");
    want("sysctl 一个都不收", t_highest, S("/proc/sys/vm/mmap_rnd_bits\0" "99 90"), MISS, "nothing down to 90");
    want("sysctl 从大往小收下一个", t_highest, S("/proc/sys/kernel/kptr_restrict\0" "4 2"), OK, "");
    want("sysctl 不收的值", t_sysctl, S("/proc/sys/kernel/kptr_restrict\0" "9"), MISS, "write 9 errno=22");
    want("没有的文件系统", t_mount, S("kc-no-such"), MISS, "errno=19");
    want("iptables 的匹配有、版本不对", t_match, S("4owner/7"), MISS, "errno=93");
    want("没有的匹配", t_match, S("4kc-no-such/0"), MISS, "errno=2");
    want("没有的表", t_table, S("4kc-no-such"), MISS, "errno=2");
    want("没有的系统调用", t_sys, 9999, MISS, "ENOSYS");
    want("没有的 dm 目标不当成有", t_dm, S("kc-no-such"), MISS, "");
    want("v4 收发", t_net, 4 | NEW, OK, "");
    // 开不了子进程（或者管道）：不能当成「没法判断」一项项跳过去，要停下来说没跑完。root 不受进程数限制，用描述符用完来试
    struct rlimit rl;
    getrlimit(RLIMIT_NOFILE, &rl);
    struct rlimit none = {3, rl.rlim_max};
    setrlimit(RLIMIT_NOFILE, &none);
    want("开不了管道", t_exit, 0, -1, "pipe errno=24");
    char *av[] = {"kcheck", "0", NULL};
    if (kcheck_main(2, av) != 1) { puts("  FAIL 开不了管道还说跑完了"); bad = 1; }
    setrlimit(RLIMIT_NOFILE, &rl);
    own_net = 0;
    int r = t_net(4);
    if (r != SKIP) { puts("  FAIL 没有自己的网络也去收发了"); bad = 1; }
    puts(bad ? "有没过的" : "反例都过了");
    return bad;
}
