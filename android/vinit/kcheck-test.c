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

// 冒充 dma-buf 的堆：memfd。leak = 关了也不还，swap = 映射出来的不是同一块（/dev/zero 每次映射都是新的）
static int leaks, leaky, swap;
static int fake_heap(int h, size_t n) {
    (void)h;
    if (swap) return open("/dev/zero", O_RDWR | O_CLOEXEC);
    int fd = syscall(__NR_memfd_create, "heap", 1u);
    if (fd < 0 || ftruncate(fd, n) < 0) return -1;
    leaks += leaky && n > 4 << 20;
    return fd;
}
static long fake_free(void) { return 1000 - 32 * leaks; }
static int t_heap(long x) { heap_new = x == 3 ? heap_alloc : x == 4 ? ion_alloc : fake_heap; no_sync = 1; free_mb = fake_free; leaky = x == 1; swap = x == 2; return heap_try(-1); }
static int t_dirty(long x) {  // 要来的内存里留着别人的东西
    int fd = fake_heap(-1, 8192);
    if (pwrite(fd, "x", 1, x) != 1) return err("pwrite");
    no_sync = 1;
    return buf_try(fd, 8192);
}
// 冒充老的 ion：/dev/zero 答 ENOTTY（新接口的样子），坏描述符答别的
static int t_modern(long good) { return ion_modern(good ? open("/dev/zero", O_RDONLY | O_CLOEXEC) : -1); }
static int gb_mode;
static int gb_fake(long *mb) {  // 1 = 把正在用的页也清了，2 = 说还了其实没还，3 = 出错，4 = 没有这个文件
    errno = gb_mode == 3 ? EPERM : ENOENT;
    if (gb_mode == 1) memset((char *)gb_used + 81920, 0, 4096);
    *mb = gb_mode == 2 ? 0 : 24;
    return gb_mode > 2 ? -1 : 0;
}
static int t_give(long x) { gb_mode = x; give_back = gb_fake; return t_give_back(0); }
static int t_run_never(long type) { tp_run = "oom/mark_victim"; return t_run(type); }
static int t_run_none(long type) { tp_run = "kc/no_such"; return t_run(type); }
static int t_run_keep(long type) { tp_keep = 1; return t_run(type); }

// 冒充虚拟电池：普通文件，写进去的话读出来不会自己变，所以先放好该有的数
static int t_batt(long bad) {  // 2 = 电量是 0，9 = 多出 capacity_level，100 + i = 没有第 i 个文件
    static const char *const F[][2] = {
        {"battery/type", "Battery\n"}, {"battery/present", "1\n"}, {"battery/capacity", "2\n"}, {"battery/status", "Discharging\n"}, {"battery/health", "Good\n"},
        {"battery/temp", "600\n"}, {"battery/voltage_now", "3500000\n"}, {"charger/type", "Mains\n"}, {"charger/online", "0\n"}, {"battery/capacity_level", "Normal\n"},
    };
    char p[200];
    mkdir(KC_BATT, 0755); mkdir(KC_BATT "/power_supply", 0755); mkdir(KC_BATT "/power_supply/battery", 0755); mkdir(KC_BATT "/power_supply/charger", 0755);
    for (int i = -1; i < 10; i++) {
        snprintf(p, sizeof p, i < 0 ? KC_BATT "/vmbatt" : KC_BATT "/power_supply/%s", i < 0 ? "" : F[i][0]);
        unlink(p);
        if (i == bad - 100 || (i == 9 && bad != 9)) continue;
        int fd = open(p, O_WRONLY | O_CREAT, 0644);
        const char *v = i < 0 ? "" : i == 2 && bad == 2 ? "0\n" : F[i][1];
        if (fd < 0 || write(fd, v, strlen(v)) < 0) return err(p);
        close(fd);
    }
    return t_battery(0);
}

// 厂商系统那几项的反例
static int nth, calls;
static int put_nomem(int m, uint32_t k) { return ++calls == nth ? errno = ENOMEM, -1 : map_put(m, k); }
static int t_burst_at(long n) { nth = n; burst_put = put_nomem; return t_burst(0); }
static int fail_with;
static int thread_fail(pthread_t *t, const pthread_attr_t *a) { return ++calls == nth ? fail_with : thread_real(t, a); }
static int t_threads_at(long v) { nth = v >> 8; fail_with = v & 0xff; thread_new = thread_fail; return t_threads(0); }
static int psi_got[2];  // uid 1000、10000 各得到什么
static int psi_fake(int uid) { return psi_got[uid != 1000]; }
static int t_psi_two(long v) { psi_got[0] = v >> 8; psi_got[1] = (signed char)v; psi_ask = psi_fake; return t_psi_system(0); }
static int psi_once(int uid) { return uid == 1000 ? EINVAL : (puts("  FAIL uid 1000 不成还去试 10000"), abort(), 0); }
static int t_psi_stop(long x) { psi_ask = psi_once; return t_psi_system(x); }
static int psi_nofd(int uid) { return uid == 1000 ? 0 : psi_as(uid); }
static int t_psi_nofd(long x) {  // uid 10000 是真的去打开，但一个文件都打不开
    setrlimit(RLIMIT_NOFILE, &(struct rlimit){x, x});
    psi_ask = psi_nofd;
    return t_psi_system(0);
}
static int t_uid_caps(long uid) {  // 真的换身份、去掉特权、写进去：电脑的内核没有补丁 0185，该回 EINVAL
    int e = psi_as(uid);
    return e == EINVAL ? OK : miss("uid %ld got %d", uid, e);
}
// 冒充 cpufreq 目录："目录名=内容"，内容是 - 就不放 related_cpus；一个都没有时传空的，- 是连目录都没有
static int t_policy(long s) {
    char dir[] = KC_TMP "/cpufreq", p[200], b[200], *save = NULL;
    snprintf(b, sizeof b, "%s", (const char *)s);
    cpufreq_dir = KC_TMP "/cpufreq";
    if (strcmp(b, "-")) mkdir(dir, 0755);
    for (char *w = strtok_r(b, " ", &save); w && strcmp(b, "-"); w = strtok_r(NULL, " ", &save)) {
        char *v = strchr(w, '=');
        *v++ = 0;
        snprintf(p, sizeof p, "%s/%s", dir, w);
        mkdir(p, 0755);
        if (!strcmp(v, "-")) continue;
        snprintf(p, sizeof p, "%s/%s/related_cpus", dir, w);
        int fd = open(p, O_WRONLY | O_CREAT, 0644);
        if (fd < 0 || write(fd, v, strlen(v)) < 0 || write(fd, "\n", 1) != 1) return err(p);
        close(fd);
    }
    return t_cpu_policy(0);
}

// 冒充自测没过的开关：读得出原因，写不进去
static int t_jit_bad(long x) {
    static const char V[] = "off, self test failed: faults: NULL: 0x6\n";
    int fd = open(KC_TMP "/jit", O_WRONLY | O_CREAT, 0644);
    if (fd < 0 || write(fd, V, sizeof V - 1) < 0) return err("jit");
    signal(SIGXFSZ, SIG_IGN);
    setrlimit(RLIMIT_FSIZE, &(struct rlimit){x, x});
    return t_jit((long)KC_TMP "/jit");
}

// 这台电脑的内核有 BTF，造不出真的拒绝，拿校验器的原话试
static int t_log(long s) { snprintf(vlog, sizeof vlog, "%s", (const char *)s); return no_helper(); }
// 手机上没跑过的内核代码（大多要 um_bpf_trace=1 才有）：要排在别的后面
static int late(const struct check *c) {
    long t = c->fn == t_prog || c->fn == t_prog_btf ? c->arg >> 16 : c->fn == t_helper ? c->arg >> 32 : 0;
    return c->fn == t_dma_heap || c->fn == t_battery || c->fn == t_ion || c->fn == t_give_back || c->fn == t_uffd_move || c->fn == t_psi_system || c->fn == t_threads || c->fn == t_perf || c->fn == t_run || c->fn == t_gpu_event || c->fn == t_jit || c->fn == t_callback || t == BPF_PROG_TYPE_TRACEPOINT || t == BPF_PROG_TYPE_RAW_TRACEPOINT || t == BPF_PROG_TYPE_TRACING;
}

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
    want("要内核 BTF 的 helper，内核没有 BTF", t_log, S("0: (85) call bpf_get_current_task_btf#158\ninvalid return type 7 of func bpf_get_current_task_btf#158\nprocessed 1 insns"), MISS, "needs kernel BTF");
    want("只是参数不对", t_log, S("0: (85) call bpf_redirect#23\nR1 !read_ok\nprocessed 1 insns"), OK, "");
    want("没有的程序类型", t_prog, PT(200, 0), MISS, "BPF_PROG_LOAD errno=22");
    want("没有的程序类型的 helper 不算缺", t_helper, H(200, 0, 1), SKIP, "prog type itself missing");
    want("挂不上的类型", t_attach, PT(SK, BPF_CGROUP_INET4_CONNECT), MISS, "errno=");
    want("没有的 map", t_map, 200, MISS, "errno=22");
    want("socket 存储", t_sk_storage, 0, OK, "");
    want("socket 存储没建出来", t_sk_storage, 1, MISS, "storage not created errno=2");
    want("缺页的 SIGBUS", t_uffd_sigbus, 0, OK, "");
    want("缺页补不上", t_uffd_sigbus, 1, MISS, "UFFDIO_COPY");
    want("搬内存页", t_uffd_move, 0, OK, "");
    want("没搬，是复制的", t_uffd_move, 1, MISS, "DATA old place not empty");
    want("搬到了别的页", t_uffd_move, 2, MISS, "DATA wrong content at the new place");
    want("别的线程读到旧的", t_uffd_move, 3, MISS, "DATA another thread reads old content");
    want("写搬过来的零页，别处跟着变", t_uffd_move, 4, MISS, "DATA write to a moved zero page shows elsewhere");
    want("两个进程共用的缓冲", t_heap, 0, OK, "");
    want("缓冲关了也不还", t_heap, 1, MISS, "32 MB not given back");
    want("另一个进程看到的不是同一块", t_heap, 2, MISS, "DATA second process reads something else");
    want("堆分不出来", t_heap, 3, MISS, "alloc errno=9");
    want("ion 分不出来", t_heap, 4, MISS, "alloc errno=9");
    want("ion 是新接口", t_modern, 1, OK, "");
    want("ion 不是新接口", t_modern, 0, MISS, "ION_IOC_FREE errno=9");
    want("内存还给手机", t_give, 0, OK, "");
    want("还内存时弄坏了正在用的", t_give, 1, MISS, "DATA memory in use changed at 81920");
    want("说还了其实没还", t_give, 2, MISS, "only 0 MB given back");
    want("还内存出错", t_give, 3, MISS, "um_give_back errno=1");
    want("内核没有这个功能", t_give, 4, SKIP, "no /proc/um_give_back");
    want("要来的缓冲不是空的", t_dirty, 4100, MISS, "DATA new buffer not zero at 4096");
    want("没有虚拟电池", t_battery, 0, MISS, "open vmbatt errno=2");
    want("虚拟电池", t_batt, 50, OK, "");
    want("电量真的到了 0", t_batt, 2, MISS, "capacity is \"0\", not \"2\"");
    want("少一个文件", t_batt, 105, MISS, "battery/temp errno=2");
    want("多了 capacity_level", t_batt, 9, MISS, "capacity_level is there");
    want("CPU 分组的目录", t_policy, S("policy0=0-5"), OK, "");
    want("分成几组", t_policy, S("policy0=0,1,2,3 policy4=4-6 policy7=7"), OK, "");
    want("没有 cpufreq 目录", t_policy, S("-"), MISS, "cpufreq errno=2");
    want("cpufreq 目录是空的", t_policy, S(""), MISS, "no policy directory");
    want("只有名字不对的", t_policy, S("policy=0 policyx=0 policy0a=0 boost=1 policy12345=0"), MISS, "no policy directory");
    want("related_cpus 是空的", t_policy, S("policy0="), MISS, "policy0/related_cpus has no CPU");
    want("没有 related_cpus", t_policy, S("policy12=-"), MISS, "policy12/related_cpus errno=2");
    want("一口气写很多项", t_burst, 0, OK, "");
    want("写第一项就没内存", t_burst_at, 1, MISS, "update 1 of 128 errno=12");
    want("写到第二项没内存", t_burst_at, 2, MISS, "update 2 of 128 errno=12");
    want("删光以后再写时没内存", t_burst_at, 128, MISS, "update 128 of 128 errno=12");
    want("一共写 128 次", t_burst_at, 129, OK, "");
    want("512 个线程", t_threads, 0, OK, "");
    want("第一个线程就建不出来", t_threads_at, 1 << 8 | EAGAIN, MISS, "thread 1 of 512 errno=11");
    want("栈池用完以后建不出来", t_threads_at, 257 << 8 | EAGAIN, MISS, "thread 257 of 512 errno=11");
    want("最后一个线程没内存", t_threads_at, 512 << 8 | ENOMEM, MISS, "thread 512 of 512 errno=12");
    want("一共建 512 个", t_threads_at, 513 << 8 | EAGAIN, OK, "");
    want("系统进程行、应用不行", t_psi_two, 0 << 8 | EINVAL, OK, "");
    want("系统进程被拒", t_psi_two, EINVAL << 8 | EINVAL, MISS, "uid 1000 errno=22");
    want("应用也放行了", t_psi_two, 0, MISS, "uid 10000 may do it, too");
    want("换不了身份不算缺", t_psi_two, 0 << 8 | 0xff, SKIP, "cannot become uid 10000");
    want("应用打不开文件，看不出内核让不让", t_psi_two, 0 << 8 | EACCES, SKIP, "uid 10000 errno=13, cannot tell");
    want("应用没内存，也看不出", t_psi_two, 0 << 8 | ENOMEM, SKIP, "uid 10000 errno=12, cannot tell");
    want("应用真的打不开文件", t_psi_nofd, 0, SKIP, "uid 10000 errno=24, cannot tell");
    want("系统进程被拒就不试应用", t_psi_stop, 0, MISS, "uid 1000 errno=22");
    want("真的换成 uid 1000", t_uid_caps, 1000, OK, "");
    want("真的换成 uid 10000", t_uid_caps, 10000, OK, "");
    want("特权还在就不作数", t_uid_caps, 0, MISS, "uid 0 got -1");
    for (int raw = 0; raw < 2; raw++) {
        long type = raw ? BPF_PROG_TYPE_RAW_TRACEPOINT : BPF_PROG_TYPE_TRACEPOINT;
        want("跟踪程序真跑、摘得下来", t_run, type, OK, "");
        want("跟踪程序挂在不会触发的事件上", t_run_never, type, MISS, "ran 0 times");
        want("没有的事件", t_run_none, type, MISS, "errno=2");
        want("跟踪程序没摘下来", t_run_keep, type, MISS, "still runs after detach");
    }
    want("没有的跟踪类型不算缺", t_run, 200, SKIP, "prog type itself missing");
    want("内核没有 JIT 的开关", t_jit, 0, SKIP, "no um_bpf_jit");
    want("自测没过，说得出是哪一步", t_jit_bad, 0, MISS, "errno=27 off, self test failed: faults: NULL: 0x6");
    want("自测过了", t_jit, S("/dev/null"), OK, "");
    want("回调装得上，也算得对", t_callback, 0, OK, "");
    want("补空表的程序", t_gpu_map, 0, OK, "");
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
    const char *first = NULL;
    for (const struct check *c = CHECKS; c < CHECKS + sizeof CHECKS / sizeof CHECKS[0]; c++) {
        if (late(c)) { if (!first) first = c->id; }
        else if (first) { printf("  FAIL %s 排在 %s 后面：内核停在那里就没有它的结果了\n", c->id, first); bad = 1; }
    }
    if (!first) { puts("  FAIL 表里没有要排在最后的"); bad = 1; }
    puts(bad ? "有没过的" : "反例都过了");
    return bad;
}
