# GSI(A16) 重启 + cohost fork/exec 慢：综合方案 PLAN

范围：只读。读了 bpf.md / dlkm.md / fork.md，并自己对仓库核了 3 项关键论断（见第 0 节）。网页内容（LineageOS 镜像上的 NetBpfLoad.cpp 等）按不可信数据处理，且 bpf.md 自己说没核到与手机 GSI 精确同 tag。

## 0. 我自己核对的 3 条关键论断

1. 论断：「补丁 0003 只补 sysctl，没让程序看起来被 JIT 过；UML 没有 BPF_JIT」。
   - 核实：成立。`bench/uml/patches/0003-um-bpf-jit-sysctls-without-jit.patch` 只加 `bpf_jit_enable` / `bpf_jit_kallsyms` 两个恒读 0 的 sysctl（`proc_bpf_nojit`，注释写「nothing is JIT-compiled」）；`android/kernel/android.config:86-89` 只有 BPF、BPF_SYSCALL、BPF_EVENTS，没有 BPF_JIT。
   - 内核源码 `bench/uml/.work/src/kernel/bpf/syscall.c:5261-5272`：`info.jited_prog_len = prog->jited_len`（解释器恒为 0），复制 JIT 镜像的块是 `if (info.jited_prog_len && ulen)`（:5272）。所以 bpf.md 4.1 的插入点（放在这个复制块之后、回填 info 之前）在本仓库源码里是成立的。
   - 未核：A16 的 `validateProg()`「`!jitLen && api >= 25Q2` 则 -ENOTSUP」只来自 LineageOS lineage-23.2 镜像（网页，未对手机 GSI 的 tag 核）。

2. 论断：「dlkm_loader 失败是噪音，不会杀开机；杀开机的是 bpfloader」。
   - 核实：成立，且 dlkm.md 与 bpf.md 有一处冲突要裁决。云端 A14 GSI 日志 `android/.work/boot-gsi.log` 里同样有 dlkm_loader 的 SIGABRT 序列，仍开到 boot_completed（c3-plan.md:1007/1324 的 known crash set）；bpfloader 在 A14 上 1265 ms 成功（boot-gsi.log:2522）。
   - 冲突：dlkm.md 写「38=ENOSYS」。bpf.md 读源码是字面量 `return 38;`（`loadAllObjects()` 失败后 `sleep(20)` 再 `return 38`），与 ENOSYS 只是数值巧合（Linux ENOSYS 恰为 38）。我采信 bpf.md：20.153 s 正好对上硬编码 `sleep(20)`，而 dlkm.md 自己也承认「不知道 38 来自哪个系统调用」。
   - 仍未直接证明的一点：手机日志摘要里没有 `reboot_on_failure` / `bpfloader-failed` / `sys.powerctl` 行，「bpfloader 失败 -> init 重启」是由 27 s 重启的时序和 AOSP 规则推断（init 行为未核源码）。

3. 论断：「vinit 已有 replace_in_rc，可再加一处换掉 `exec_start bpfloader`」。
   - 核实：成立。`android/vinit/vinit.c:528` 定义 `replace_in_rc`，:768-790 已对 `/system/etc/init/hw/init.rc` 做 3 处替换；找不到原文时只 `say(...)` 不报错（:540 一带）。`grep bpfloader android/vinit/vinit.c` 无结果，说明目前没有 bpfloader 相关改动。
   - 注意：bpfloader 服务定义在 tethering APEX 的 rc 里，vinit 阶段碰不到，只能改 init.rc 的调用点。

附带核实（fork 侧，3 条里的补充）：
   - `bench/uml/.work/src/arch/um/kernel/cohost.c:348-359` `cohost_clone_flags()` 把 CLONE_VM 去掉，vfork 变整次 fork：成立。
   - `arch/um/kernel/tlb.c:211-262` `update_pte_range`：`!pte_young` 的 PTE 也 `ops->mmap(PAGE_SIZE)`（prot 为 0），每页一次宿主 mmap：成立。
   - `arch/um/os-Linux/cohost.c:381-419` `cohost_spawn`：`futex wake` 后 `futex wait` 等 ack，无自旋：成立。
   - `arch/um/kernel/cohost.c:578-585` 子进程起步 `flush_tlb_mm` + `um_tlb_sync` 整份同步：成立。
   - `bench/uml/patches` 最大编号是 0073（共 70 个文件，有断号），新补丁用 0074。

## 1. GSI 重启最可能的原因链（置信度）

链条：
1. A16(QPR2 或更新) GSI 的 init 在 `on load-bpf-programs` 里 `exec_start bpfloader`（阻塞 init），实际执行 tethering APEX 里的 `netbpfload`。
2. `loadAllObjects()` 失败。最可能原因：A16 的 `validateProg()` 要求每个程序 `jited_prog_len != 0`，UML 只有解释器，恒为 0，返回 -ENOTSUP。（前面的 sysctl、目录、`bpfGetNextProgId` 检查都过了，补丁 0003 管用。）
3. netbpfload 失败后硬编码 `sleep(20)`，`return 38`。init 的 `exec_start` 等了 20.153 s，对应日志 7.7 s 到 26.1 s 的 18 s 空档，以及 `waiting took 20.153 seconds`。
4. `bpfloader` 服务带 `reboot_on_failure reboot,bpfloader-failed`（AOSP 有意：bpf 缺失会让 netd、system_server 崩溃循环，唯一出路是整机重启），init 发起 reboot，EXT4 卸载、binder 事务丢失，UML 经补丁 0015 以状态 99 退出，App 重拉 VM（27 s）。因此 zygote / system_server / surfaceflinger 从未出现。
5. dlkm 的 SIGABRT、`vkms blocklisted`、aconfigd 都是旁支噪音：A14 原版和 A14 GSI 同样出现且能开机；`.gnu.linkonce.this_module section size must match` 是 lkm 版内核（CONFIG_MODULES=y，`android/kernel/ksu/lkm.config:5`）加载为 emulator GKI 6.1 编的 .ko 时的必然失败，放宽 MODVERSIONS 等无效。

置信度：
- 「bpfloader 失败是重启元凶」：约 90%（时序、20 s、退出码、A14 对照全吻合；缺的只是 `bpfloader-failed` 那行日志）。
- 「失败原因是 jited_prog_len==0」：约 70%。依据是对 lineage-23.2 镜像的源码逐行阅读，没有手机日志里的 `Kernel eBPF JIT failure` 行佐证，GSI 的精确 tag 未核。剩余 30% 是别的 loadAllObjects 失败：验证器拒绝某个 A16 新程序、需要 vmlinux BTF（CONFIG_DEBUG_INFO_BTF 没开）的 CO-RE/kfunc、map/prog 类型缺失、tracepoint 相关等。
- 「dlkm 不致命」：约 90%（A14 先例）。「A16 init 对 dlkm_loader 失败不再 reboot」没有 A16 证据（bpf.md 也提了），约 85%。
- 「修好 JIT 一项就能开到 zygote」：约 40%。后面还有 A16 新增需求（见第 2 节的风险）。

## 2. v121 GSI 兼容构建：有序修复方案（不需要云端开机测试）

原则：所有改动要么是「只增加诊断」，要么是「在 A14 路径上等价（不改变行为）」，并且每个有行为变化的开关都能在手机上不重编就关掉。

步骤 1（先做，零风险）：把答案抓回来。
- 改什么：vinit 在第二阶段 init 之后（或 App 的诊断摘要）无论成败都收集 `dmesg`/logcat 里 `NetBpfLoad|LibBpfLoader|bpfloader|Kernel eBPF JIT|CRITICAL FAILURE|reboot_on_failure|bpfloader-failed|sys.powerctl` 的行；LogDigest（`bench/android/tools/LogDigestTest.java:331` 一带，已把 dlkm_loader 当 crashLevel=2 噪音）给 bpfloader 退出码加一个单独的「根因」栏，并把「init 因 bpfloader 重启」单列。
- 手机日志确认：看到 `Kernel eBPF JIT failure for /sys/fs/bpf/...` 即坐实第 2 点；看到别的 `BPF_PROG_LOAD ... returned` 验证器信息则是 30% 分支，转第 5 步的 BTF/kfunc 排查。

步骤 2（核心修复）：新补丁 `bench/uml/patches/0074-um-bpf-report-nonzero-jited-len-without-jit.patch`。
- 改什么：`kernel/bpf/syscall.c` 的 `bpf_prog_get_info_by_fd()`，在 :5272 开头的复制块之后（所以不导出任何「镜像」），`#if defined(CONFIG_UML) && !defined(CONFIG_BPF_JIT)` 下对 `!info.jited_prog_len && !prog->jited` 填 `bpf_prog_insn_size(prog)`；`!bpf_capable()` 的清零分支（:5217）不用动。风格对齐 0003（同样用 `CONFIG_UML` + `!CONFIG_BPF_JIT` 做守卫）。
- 为什么能不测就发：只在 A14 上也会走到，但 A14 的 netbpfload 不读该字段，行为不变；解释器行为不变。
- 手机日志确认：`NetBpfLoad: Loaded total objects took N ms`、`done, transferring control to platform bpfloader.`、`bpf.progs_loaded=1`，且不再有 `waiting took 20 seconds` 和 27 s 重启。
- 不要做 bpf.md 的 4.2「伪 JIT」（`bpf_jit_free` 会把 `bpf_func` 当镜像释放而崩，风险高）。

步骤 3（保险，默认关）：vinit 增加开关 `vm.bpf_skip`，开启时用 `replace_in_rc` 把 `init.rc` 里的 `    exec_start bpfloader` 换成 `    setprop bpf.progs_loaded 1`（先要确认 A16 init.rc 里 `exec_start bpfloader` 的缩进，`replace_in_rc` 找不到只打日志，所以日志里要看到 `里没有「...」` 与否）。
- 用途：如果步骤 2 之后日志仍是 38（那 30% 分支），用户在手机设置里打开它，先让 init 不重启，看能不能到 zygote/system_server。它不是修复（没有 map/prog，netd 和 BpfNetMaps 多半会崩溃循环）。
- 可选的全自动版：App 发现上次摘要里是「bpfloader 失败重启」，就自动下一次把 `vm.bpf_skip` 打开，避免用户在重启循环里反复。

步骤 4（降噪，可选）：dlkm。
- 什么都不做是第一选择。只有想少 23 s 的 `modprobe zram.ko` 等待与 SIGABRT 时才做：vinit 用 `cover_file` 之类机制把一个空的 `modules.load` 绑到 vendor_dlkm 的位置（dlkm.md B3，推断，未实测）。放在步骤 2 确认有效之后再做，避免把噪音和根因一起改变，难以归因。

步骤 5（后续未知，只做准备，不改行为）：
- A16 在修完 JIT 后还可能卡在：A16 多出的 system bpf 程序（`dscpPolicy.o`、`netd.o` 等）的验证器放行、vmlinux BTF（`DEBUG_INFO_BTF` 未开，需要宿主 pahole，构建链变重）、critical 段失败同样 `sleep(20)`。这些要靠步骤 1 的日志才能判断，所以 v121 不提前改内核配置。
- 同时核对 A16 的 `init.rc` 里 vinit 已有的 3 处 `replace_in_rc`（sys.use_memfd、console、su）原文是否还在；日志里出现 `里没有「...」` 就要跟进（memfd 那条会让 system_server 起传感器时崩）。

## 3. 降低 fork / exec 成本：有序计划与预期收益

基线（M0）：cohost fork 7.2 ms（原生 234 us，安全模式 4.6 ms），exec 12.6 ms（原生 772 us；其中含 fork，所以 exec 增量约 5.4 ms）。所有成本拆分来自 fork.md 的推算，没有一项是测出来的。两个事实先摆正：（a）没确认真在同址里跑，旁证是 syscall 2.8 us 区分得开；（b）原生 ≤ 1 ms 的目标不现实，合理目标是 fork ≤ 2-3 ms、exec ≤ 6 ms。

0. 先量（半天，无内核改动，决定后面的顺序）：
   - 读 `/proc/cohost` 的 `spawns / wait_ns`（`os-Linux/cohost.c:314`，proc 文件是 0400 root，`vmperf` 用 `su 0 sh -c` 起，读不到时打印 `PERF-ENV cohost na`，这就是「没确认同址」的最可能原因，要先让它读得到或在 PERF-ENV 里加内核进程 maps 行数、`borrowers live`、亲和掩码）。
   - VMA 斜率实验：客户机里先起 0/100/400 个进程，再跑 `fork_exit_wait`，看 us/VMA。
   - `vmperf` 记中位数和 P90，并把内核/borrower 绑到最快核再跑一遍（fork.md 提到 v4 到 v5 绑核得到约 4 倍）。
   - 预期：给出 A+B（宿主 clone/销毁满载内核进程）的真实占比，决定第 1/2 项谁先。

1. 绑核 + 自旋（App 层和 `cohost_spawn` 小改）：`sched_setaffinity` 到最快 2-4 核；`cohost_spawn` 等 ack 先自旋几十 us 再 futex。预期 fork −0.3 到 −1 ms（7.2 到约 6-6.5），方差也降。代价最小，风险最低，可先上。

2. 批量宿主映射（`tlb.c update_pte_range`：合并连续页、新 borrower 同步时跳过 `!young`、父进程写保护改用 mprotect）：预期 tiny 程序 fork −0.2 到 −0.4 ms，exec −0.4 到 −1 ms；真正大头是 zygote 一次 fork（估 21-67 ms 降到约 5 ms 以下），对 App 冷启动最值。风险：NEEDSYNC 竞争（0037/0038/0041 出过 stale 读 bug），必须重跑 cohost 压力测试。

3. 模板/预 fork 进程池 + borrower 复用（`cohost.md:103,165` 本来就要；`pool_borrower` 已有雏形）：预期 fork −1.5 到 −3.5 ms（7.2 到约 4-5）。上界由第 0 步 `wait_ns/spawns` 给出。风险：复用前要 `kvm_catch_up()` 回放 vmalloc unmap 日志；pid 重用靠 kvm_tag。

4. 缩内核进程的宿主 VMA 数（关 VMAP_STACK 或合并 physmem 映射，c3-plan.md:1487 作者自己留的伏笔）：预期 A+B −1 到 −3 ms，并且安全模式 4.6 ms 也同样受益。风险：栈溢出保护要换办法，需读 UML 为什么选 `HAVE_ARCH_VMAP_STACK`（Kconfig:57）。

5. 子任务直接以池里的 borrower 为家（去掉「CPU 线程到 spawner 到 borrower」这条链）：在第 3 项之后，再 −0.3 到 −0.6 ms。

6. 真 vfork/posix_spawn 快速路径 + fork 子进程按需同步（`cohost_clone_flags` 现在把 vfork 变整次 fork）：对 vfork+exec/posix_spawn 调用方每次 −3 到 −6 ms，但对 zygote 的 fork 无效；风险最大（ptrace/seccomp 顺序，0058 刚修过）。排最后。

合计预期（推算）：第 1+3+4 项能把 fork 压到约 2-3 ms，exec 到约 6-7 ms；再加第 6 项 exec 到 spawn 约 3-4 ms。超出这个范围的数字都是猜测。

## 4. 冲突与依赖

- 0074（jited_prog_len）与 vinit 的 `vm.bpf_skip`：二选一生效，不要同时开。skip 打开时 0074 没有机会被验证；两个都开则 netd 因没有 map 而崩溃循环，反而掩盖症状。skip 只在步骤 2 之后日志仍是 38 时才用。
- 步骤 1（抓日志）是步骤 2、3、5 的前提，要最先进 v121；它不依赖内核重编，可以单独先发。
- 0074 只碰 `kernel/bpf/syscall.c`，与 fork 方向的 `tlb.c`/`cohost.c`/Kconfig 不冲突，但都要重编同一个内核镜像。建议 v121 只带 0074 +诊断，fork 优化放 v122 以后：fork 的批量映射和进程池要先过云端 cohost 压力测试（本次明确「不能云端开机测试」），不能和 GSI 兼容混在同一次盲发里，否则开机失败无法归因。
- fork 第 3 项（进程池）依赖第 0 步的测量；第 5 项依赖第 3 项；第 2、3、4 项互补（2 管每页 mmap，3 管 clone 内核进程，4 管 VMA 数），2 和 4 都会改 `um_tlb_sync`/kvm 日志相关路径，要串行提交、各自过压力测试。
- fork 第 4 项关闭 VMAP_STACK 是内核配置变更，会影响安全模式和 0073 模块区之外的栈分配；与 0073 无直接冲突，但要重跑 KSU lkm 加载（任务 #57/#58）回归。
- dlkm 空 `modules.load`（步骤 4）不依赖也不阻塞其他项，但与 LogDigest 的「已知噪音」基线耦合：先确认步骤 2 有效再做。
- 与 fork 的关联：A16 开机时 bpfloader 会拉起多个 btfloader/子进程，fork/exec 越慢开机越慢（A14 上 8 个 btfloader 都过了，c3-plan.md:1035）；但 20 s 与 fork 性能无关，那是硬编码 sleep。
- 绑核（fork 第 1 项）会让并行扇出变差，要与 PERF 测试的轮换顺序（原生-VM-原生-VM，每边 ≥5 轮）一起改，否则 M0 比较失真。

## 5. 未验证项汇总
- A16 `validateProg` JIT 检查只来自 LineageOS 镜像网页；手机 GSI 的确切版本（A15 还是 A16 QPR2）没确认（bpf.md 推断 38 只在 23.2 及以后）。
- `reboot_on_failure` 触发重启的 init 行为未核源码。
- fork 所有毫秒数均为推算。
