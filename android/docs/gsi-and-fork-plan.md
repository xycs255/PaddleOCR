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

## 6. v121 实施记录（步骤 1–3；没有开过机，只编译 / 单元测试）

| 步骤 | 做了什么 | 在哪 | 运行时开关 |
|---|---|---|---|
| 1 诊断 | 摘要新增「bpf 加载」一节（`LogDigest.Bpf`）：bpfloader exit code 单独一行、Kernel eBPF JIT failure 计数和首个路径、init 因 bpfloader 重启单列、成功迹象、应急开关状态、头 5 + 尾 8 行原文；`autoDiagnose` 多抓 `bpf.progs_loaded` / `init.svc.bpfloader` 两个属性（不再 `dmesg|grep` 一遍，见第 8 节） | `bench/android/app/src/main/java/com/xycs/vmbench/LogDigest.java`、`VmEngine.java`；测试 `tools/LogDigestTest.java` 的 `bpfLoad()` | 不改行为，无开关 |
| 2 补丁 0074 | `bpf_prog_get_info_by_fd()` 复制 JIT 镜像块之后，`!prog->jited` 时 `jited_prog_len = bpf_prog_insn_size(prog)`；守卫 `CONFIG_UML && !CONFIG_BPF_JIT` | `bench/uml/patches/0074-um-bpf-report-nonzero-jited-len-without-jit.patch` | 内核参数 `um_bpf_jited_len=0|1`（默认 1），运行中 `/sys/module/kernel/parameters/um_bpf_jited_len` 可写 |
| 3 应急开关 | vinit：`vm.bpf_skip=1` 时把 `exec_start bpfloader` 换成 `setprop bpf.progs_loaded 1`（`init.rc` 和 `bpfloader.rc` 都试）；App：开发者选项开关 + `RunMode.injectBpfSkip` | `android/vinit/vinit.c`（`bpf_skip_on` / `bpf_skip_rc`）、`RunMode.java`、`ui/DeveloperScreen.kt` | 内核参数 `vm.bpf_skip`（默认关，不自动打开；附加内核参数里的 `vm.bpf_skip=0` 压过开关） |
| 4 dlkm 降噪 | 没做（PLAN 里本来就是「确认步骤 2 有效之后再做」） | — | — |

为什么 0074 默认开、不会拖累安卓 14：被改的只是 `BPF_OBJ_GET_INFO_BY_FD` 对**特权调用者**返回的 `jited_prog_len` 数字。内核里没有别的读它的地方
（`bpf_prog_get_info_by_fd` 之外没人用 `info.jited_prog_len`）；安卓 14 的 `/system/bin/bpfloader`（`android/.work/img/system.img`）里没有 `jited` 字样，只有 `bpf_jit_enable` / `bpf_jit_kallsyms` 两个 sysctl 路径，
A14 的开机日志里它 1265 ms 成功；复制 JIT 镜像的块在新代码之前执行，看到的仍是 0，所以不会导出解释器入口的字节；`!bpf_capable()` 的分支仍把字段清零；
`prog->jited`、`bpf_func`、`bpf_jit_free` 路径都没碰（这是不做 bpf.md 4.2「伪 JIT」的原因）。副作用只有一个：bpftool 之类拿到长度却没有镜像（UML 上无所谓）。

两个开关的关系（PLAN 第 4 节）：`vm.bpf_skip=1` 时 bpfloader 根本没跑，0074 得不到验证，也会让 netd 缺 map 而崩溃循环；所以应急开关只在「装了 0074 之后仍是 38 且没有 JIT failure 行」时用。
没有做 PLAN 里「可选的全自动版」（上次摘要是 bpfloader 重启就自动打开 vm.bpf_skip）：自动打开会掩盖症状，也让下一次日志不再有 bpf 信息。

PLAN 里一处要更正的细节：PLAN 说 `exec_start bpfloader` 在 A16 的 `init.rc`；仓库里的 A14 镜像（`android/.work/img/system.img`）里它在 `/system/etc/init/bpfloader.rc`（`on load_bpf_programs`，下划线），
A14 的 `init.rc` 只有 `trigger load_bpf_programs`。所以 vinit 两个文件都试，并且只匹配不带缩进的 `exec_start bpfloader`（缩进原样留着）。

### 手机上才能验证的点
1. 摘要的「bpf 加载」一节里 `bpfloader exit code` 是几；`Kernel eBPF JIT failure` 有没有（坐实 / 否定 70% 的那个判断）；`init 因 bpfloader 重启` 有没有 `bpfloader-failed` 行（PLAN 里「init 行为未核源码」那条）。
2. 0074 之后 GSI 是否越过 27 秒：`Loaded total objects took N ms`、`bpf.progs_loaded=1`、没有 `waiting took 20 seconds`；越过后下一个卡点（zygote / system_server / netd）。
3. 安卓 14 原版仍能开到 boot_completed，且它的摘要里是 `bpfloader exit code：0`（0074 不改变 A14）。
4. A16 `init.rc` 里 `exec_start bpfloader` 的真实写法：打开应急开关后日志里应有 `vinit: /system/etc/init/hw/init.rc：「exec_start bpfloader」→「setprop bpf.progs_loaded 1」` 和 `bpf：vm.bpf_skip=1，已跳过 exec_start bpfloader（1 处）`；出现「没有跳过」说明 A16 的写法不同，要看那份 init.rc。
5. `/sys/module/kernel/parameters/um_bpf_jited_len` 在客户机里是否存在、能否写（UML 的 sysfs 参数支持没在云端验证过；不存在不影响命令行参数）。
6. `vm.bpf_skip=1` 打开后 init 是否不再重启、能走到哪一步（预期联网不可用）。


## 7. v121 fork：先量清楚 4.43 ms 去哪了，再只做能用内核命令行关掉的小改动（没有开过机，只编译 / 单元测试）

起点（v120 手机实测，cohost）：创建进程 7.27 ms（原生 289 us，25.2 倍），`/proc/umlstat`：`spawns 371 wait_ns 1645227599`（每次 spawn 平均 4.43 ms，最大 28.8 ms）。
这一个数分不出是宿主 clone 整个内核进程、两次冷唤醒、`sp_lock` 排队，还是新 borrower 自己的起步，所以第一步只加仪器，不改 fork 路径。

### 7.1 补丁 0075：把一次 spawn 拆开（不改行为）
`/proc/cohost` 和 `/proc/umlstat`（前缀 `cohost `）新增几行，每段给「合计 ns + 最大 ns」：

| 段 | 量的是 |
|---|---|
| `wait` | 整个 `cohost_spawn()`（原来的 `spawns … wait_ns` 就是它） |
| `lock` | 等 `sp_lock`（别的 CPU 线程也在 spawn） |
| `wake` | 请求写好并 futex wake → spawner 线程醒来运行 |
| `clone` | spawner 在宿主 `clone()` 里（= 复制整个内核进程的 VMA / 页表） |
| `ack` | ack 写好 → 发请求的 CPU 线程醒来 |
| `child` | `clone()` 进入 → 新 borrower 的第一条指令（含 clone 本身，和 `clone` 重叠，不要相加） |
| `binit` | `borrower_start()` → 它的任务函数被进入（`home_borrower()`：定时器、CPU 持有者） |
| `setup` / `sync` | `cohost_child_main()` 里：入口准备；`flush_tlb_mm()` + 整份 `um_tlb_sync()` |

行：`spawn_n`（各段的次数）、`spawn_ns`（合计 / 最大）、`spawn_avg_us`（每次平均 us，方便直接读日志）、`kproc vmas N pte_kb K held_pages P`（内核进程的宿主 VMA 数和页表大小，
读 `/proc/<内核进程>/maps`，最多每秒一次；读不到是 -1；`held_pages` = `held_bytes / 4096`）、`tlb_mmaps total T old O batched B saved S`（为 PTE 做的宿主 mmap 次数、
其中「不是 young、映射成没有访问权限」的次数、0077 批量映射的次数和省下的调用数）。`echo spawnmax > /proc/umlstat` 让「最大」重新算，vmperf 在每个 fork 项前用它。

代价：每次 spawn 十几次 `clock_gettime` 系统调用（分布在请求线程、spawner、新 borrower 上，宿主上各几百 ns，对 4 ms）加几次原子加。

App 侧：vmperf 在 `fork_exit_wait` / `fork_exec_wait` 前后读 `/proc/umlstat`（普通用户可读，不再依赖 0400 的 `/proc/cohost`），打 `PERF-SPAWN <项> <次数…> <9 段 合计 最大>`、`PERF-KPROC`、`PERF-ENV spawn_tune`、`PERF-ENV tlb_batch`；
`PerfCompare.spawnBlock` 把它们写成诊断摘要 `==M0 对比==` 里的「同址 fork 拆分」块（每段每次平均 us 和最大、起步链合计、最大的一块、内核进程 VMA / 页表 / 宿主 mmap 次数、当前调参值）。
测试：`PerfCompareTest.spawnSplit`（解析、坏行、记录往返、块内容、旧记录没有该块、安全模式那份不出块）、`LogDigestTest` 噪声表（PERF-SPAWN / PERF-KPROC / 新的 cohost 行不算崩溃）。

怎么读（决策表，数都是每次 spawn 的平均）：
- `clone` ≥ 总等待的 60%：大头是宿主复制内核进程的 VMA（见 `kproc vmas`）。→ 7.4 的 VMAP_STACK 实验、`docs/cohost-fork-pool.md` 的模板 / 进程池；自旋和绑核帮不上。
- `wake` + `ack` ≥ 30%：冷唤醒的代价。→ 7.2 的自旋（`cohost_spawn_spin`）。
- `child` 比 `clone` 大很多：clone 结束后新进程很久才被调度（落在小核）。→ 绑核方向（目前只绑 spawner，不绑 borrower）。
- `sync` 大（≈ 页数 × 2.7 us）：整份同步逐页 mmap。→ 7.3 批量映射；`tlb_mmaps old` 占大头说明 fork 子进程的页大多是「白映射」（见 7.3 没做的部分）。
- `lock` 大：多个 CPU 同时 fork，`sp_lock` 排队（spawner 是单线程）。

### 7.2 补丁 0076：spawn 握手的自旋和 spawner 绑核（内核命令行，默认全关）
| 开关 | 值 | 做什么 | 默认 / App |
|---|---|---|---|
| `cohost_spawn_spin=N` | 微秒，最大 10000 | spawn 握手两边在睡 futex 之前先自旋：spawner 在答完一个请求后等下一个，发请求的 CPU 线程等 ack。`cohost_spawn()` 原来一次自旋都没有（`cohost_park()` 有 2000 次 yield） | 0 = 原代码。运行中 `/sys/module/kernel/parameters/cohost_spawn_spin` 可写，每次 spawn 重读 |
| `cohost_spawn_cpus=M` | 十六进制或十进制掩码（bit n = 宿主 CPU n）；`-1` = cpufreq `cpuinfo_max_freq`（读不到用 `cpu_capacity`）最高的那几个核 | 只把 spawner 线程绑到这些核（它做宿主 clone，是 fork 里最重的一块）；borrower 是 spawner 的 clone，会继承掩码，所以 `borrower_start()` 在「曾经绑过」之后把内核进程自己的掩码设回去（`os_cohost_init()` 里取的） | 0 = 不绑（绑过再改回 0 会恢复）。掩码和允许的核没有交集、sysfs 读不到：忽略，`pin_err` 里写 EINVAL |

`/proc/umlstat` 的 `spawn_tune spin_us … cpus … mask … pin_err … req_spin 命中/次数 spawner_spin 命中/次数` 说明实际生效了没有、自旋抓到对方的比例。
为什么「默认关」是可证明的中性：自旋分支以 `sp_spin_us() != 0` 为条件，值为 0 时一条都不执行；绑核只在 `want != sp_cpus_seen`（初值 0）时动作，0 不动作，`sp_ever_pinned` 不置位所以 `borrower_start()` 也不多一次系统调用。
代价：自旋烧电（只在 fork 的时候烧，每次最多 N us × 2）；绑核后所有 spawn 串到那几个核上，`lock` 可能变大。
App：开发者选项两个**分开**的开关：「fork 实验：spawn 自旋」= 补 `cohost_spawn_spin=2000`，「fork 实验：spawner 绑大核」= 补 `cohost_spawn_cpus=-1`（`RunMode.injectKnobs`，附加内核参数里写了同 key 的优先，写 `=0` 就是关；日志里有「fork 实验开关：…」一行）。默认都关。分开是因为 spawner 钉到大核后，请求方线程也常在大核上，自旋会和它抢同一个核（审查 R2），先各量各的。

### 7.3 补丁 0077：`um_tlb_batch=1` 把连续物理页合成一次宿主 mmap（默认关）
（v128 起有三处变了，见 [cohost.md](cohost.md) 第 15 节：连续的卸载也合成一次 `munmap`（0082）；同步失败时标记保留、整个进程的映射卸掉重来，不再是只清第一页（0086）；下面「没做的两项」里的第一项做了。都没在设备上跑过。）

`update_pte_range()` 现在每个 PTE 一次 `mmap()`。`um_tlb_batch=1` 时，在**同址用户 mm**（不是 `init_mm`，不是经典 mm）里，一段最多 32 个 PTE：都是 needsync、都 present、物理页依次相邻、宿主保护位相同，就用**一次** mmap 映射整段（同一个 fd，`offset + n 页`），
然后仍然**逐个** PTE 用 cmpxchg 按各自的快照清标记。计数在 `tlb_mmaps … batched B saved S`。

证明它没破坏 NEEDSYNC 的规则（0037 / 0038 / 0041 的 stale 读都是「PTE 在快照和宿主映射之间变了」或「标记被一个已经变了的 PTE 清掉」）——只靠读代码：
1. 每个 PTE 仍按自己的快照清标记（`cmpxchg(&pte_val(pte[i]), snapshot[i], uptodate(snapshot[i]))`），变过的那个 PTE 保留标记，下次同步按新值处理——和单页完全一样，失败只影响那一页。
2. 用户 mm 的同步整个在 `mm->page_table_lock` 下（`__um_tlb_sync()`），所有改用户 mm PTE 的路径都拿这把锁（0050 的注释：UML 的 PTE 锁就是它），所以「快照 → cmpxchg」之间别人改不了；批量只是把这个窗口拉长了「后面几个 PTE 的读」那么一点，没有换锁。
3. `init_mm`（vmalloc 空间）不批量：那里 vunmap 不拿锁清 PTE、宿主 unmap 要进 kvm 日志（0051 / C1.10b），正是 0037 系列的雷区；unmap 也不批量。
4. mmap 失败时：旧代码也会在 mmap 失败后清那一页的标记（然后任务被 `cohost_lost("sync")` 杀掉）；批量时**只清第一页**的标记，整段里其余页（失败的那次调用一个都没映射）保留标记，不比旧代码更差（审查 R1 发现原来是整段都清，第 8 节已改）。
5. 默认 `um_tlb_batch=0` 时 `ops.batch = 0`，`run` 恒为 1，路径和原来一样（多一个局部变量和一次 `if`）。
没证明的：**收益**。物理连续的程度取决于分配器，fork 子进程的页大多不连续的话 `saved` 会很小；`tlb_mmaps batched/saved` 就是为了在手机上看这个。
App：开发者选项「fork 实验：宿主 mmap 批量」（`um_tlb_batch=1`，开之前有确认框，说明没在手机上验证过）。默认关。

**没做的两项（读代码后的结论，不是疏忽）**：
- （**v128 已做**：`cohost_lazy=1`，补丁 0082，默认关。子进程起步时什么都不映射，同步遇到 `!young` 的页卸掉）「新 borrower 同步时跳过 `!young` 的 PTE」（fork.md 的 D 项，最大的白功）：`!young` 的页现在被映射成没有访问权限，碰到时 SIGSEGV 的 `si_code` 是 `SEGV_ACCERR`；不映射就变成 `SEGV_MAPERR`。
  同址的 fault 路径对两者是否一视同仁、以及宿主那段地址在同步时是否一定是干净的（刚 `munmap(NULL, guest_range_top)` 之后才成立），我没有读完所有调用点，不能证明，所以不做。7.1 的 `tlb_mmaps old` 会告诉你这笔白功有多大，值不值得去证明。
- 「父进程写保护改用一次 `mprotect`」：需要按 VMA 而不是按 PTE 知道哪些页只改权限，而同步是按 PTE 标记走的；改它要动标记的语义，风险大于收益。

### 7.4 VMAP_STACK=n：只做成构建选项，没有打开
`android.config` 没有动；新增 `android/kernel/novmap.config`（一行 `# CONFIG_VMAP_STACK is not set`）和 `build.sh` 的环境变量 `VMAP_STACK=0`：设了才把片段合进去，产物和构建目录都带 `-novmap`（`android/.work/linux-android-<flavor>[-lkm]-novmap`），
不设则 `build.sh` 的行为和输出一个字节都不变（`VMAP_STACK` 未设时不走新分支）。它必须是编译时选项，内核命令行切换不了，所以按任务要求只文档化、不启用；`build-app.sh` 仍拷 `linux-android-bionic-lkm`。
为什么值得试：UML 的内核栈现在是 vmalloc 出来的（`arch/um/Kconfig:57` `select HAVE_ARCH_VMAP_STACK`，defconfig 里 `CONFIG_VMAP_STACK=y`，`KERNEL_STACK_ORDER=2`），同址模式里 vmalloc 的每一页在内核进程里是一次 `kern_map`（一个宿主 VMA，物理不连续不能合并），
满载安卓有上千个线程，每个 borrower 继承它们，宿主 clone 要逐个复制。关掉后栈来自物理内存的直接映射（一个大 VMA）。
风险：(1) 失去栈溢出的 guard page；(2) 每个任务要一块物理连续的 16 KiB（order 2），长时间运行后内存碎片化时 fork 可能 ENOMEM（vmap 栈本来就是为了避免这个）；(3) 所有同址 / 经典模式的路径都没在开机里验证过。
怎么试：`VMAP_STACK=0 KSU=lkm android/kernel/build.sh bionic`，把 `…-novmap` 换进 App 的内核（手动），跑 M0，看 `kproc vmas` 和 `spawn_ns clone` 的变化。判据：`vmas` 从上千降到几十且 `clone` 明显降、没有 `cohost: lost`、开机能到 boot_completed。
`VMAP_STACK=0` 时 KSU/KP 模块输出到 `android/.work/ksu-<flavor>-novmap/`，不会覆盖默认的 `ksu-<flavor>/`（第一次试编时曾覆盖过，已改并用默认构建重新生成）。编译结果记录在 v121/fork.md：默认与 novmap 两个配置都是打完 0001–0077 后 0 个新警告，`check-module-reloc.sh` PASS。

### 7.5 没做：模板 borrower / 进程池
设计和风险写在 `android/docs/cohost-fork-pool.md`，这一轮不实现。（v128：模板做了，补丁 0083 `cohost_tmpl=1`，默认关、没在设备上跑过；进程池仍没做。）

### 7.6 检查结果（原样记录在 v121/fork.md）与手机上才能验证的点
1. 先用默认（所有开关关）开一次机、跑 M0，看摘要里的「同址 fork 拆分」：`clone` / `wake` / `ack` / `child` / `sync` 各占多少，`kproc vmas` 是多少。这一步决定后面该试哪个开关（7.1 的决策表）。
2. 先只开「spawn 自旋」再跑，再换成只开「spawner 绑大核」，最后两个一起：`spawn_tune` 里 `mask` 是不是最大频率的那几个核（8 Elite 应该是 2 个 prime 核）、`pin_err` 是 0、`req_spin` / `spawner_spin` 的命中率；`wake`、`ack` 是否下降；`fork_exit_wait` 是否下降。每种设置至少三次开机（每次开机差 15–25%）。
3. 开「宿主 mmap 批量」再跑：`tlb_mmaps batched/saved` 是否远大于 0；`sync` 是否下降；然后做**正确性**检查——开机能到 boot_completed、没有 `cohost: lost`、同址压力测试（`cohost_test`）通过；这一项没有任何手机或云端运行过。
4. `/sys/module/kernel/parameters/cohost_spawn_spin`、`cohost_spawn_cpus`、`um_tlb_batch` 在客户机里是否存在、能否写（和 0074 的同类疑问）。
5. `kproc vmas` 在 `su 0` 之外（普通用户）是否读得到；读不到是 -1。（0078 之后可用 `cohost_kproc_stats=0` 关掉这个宿主 /proc 读；关了就恒为 -1。）

## 8. v121 审查后的修正（fix 轮；同样没有开过机，只编译 / 单元测试）

独立审查（scratchpad/v121/review-kernel.md、review-app.md）的发现逐条对着代码核过，结果见 scratchpad/v121/fix-done.md。改动和新增的运行时开关：
- 补丁 0077：批量 `mmap` 失败时只清第一页的同步标记，其余页保留标记、不计入 batched（R1）。
- 补丁 0078（新）：`cohost spawn_tune … unpin_err N` 统计 `borrower` 里放回亲和性掩码失败的次数（R2 次要点）；`cohost_kproc_stats=0|1`（默认 1，内核命令行或 `/sys/module/kernel/parameters/cohost_kproc_stats` 可写）开关「`/proc/umlstat` 读内核进程 `/proc/<pid>/maps`」那一步（R3）：关了 `kproc` 一行是 -1，不再拿内核进程的 mmap 读锁。
- App：「fork 实验」拆成「spawn 自旋」和「spawner 绑大核」两个开关（R2）；「GSI 应急：跳过 bpf 加载」改成**一次性**（取走就关，和 GPU 自检一样；它对所有虚拟机生效，包括安卓 14）；GSI 要每次都跳过就在附加内核参数里写 `vm.bpf_skip=1`。fork 实验开关在安全模式下开了日志会说不起作用。
- `LogDigest.Bpf`：vold 等别的服务的 `reboot_on_failure` 不再算「init 因 bpfloader 重启」；`exec_start bpfloader … and failed` 单列为失败证据而不是「成功的迹象」；应急开关开着时 vinit 自己的 `setprop bpf.progs_loaded 1` 不算成功；`autoDiagnose` 不再 `dmesg|grep` 一遍 init 行（同一行会数两次、时间戳还会倒退）；被换行截断的命令回显不收；`vm.bpf_skip` 第一个为准。
- 摘要「同址 fork 拆分」块：写 `spawn/操作` 比值，偏离 1 就写「占比不可信」；括号里的最大值说明是全客户机的；批量开着时 `tlb_mmaps` 是调用数不是页数。
- vinit：`vm.bpf_skip` 只换「整行的命令」那一处，注释里的同样字串不算（R5）。
- `build.sh`：`VMAP_STACK=0` 构建结束时的 `check-module-reloc.sh` 带上 `--map` / `--image` 指向 `-novmap` 内核自己的产物（R8），不再是默认内核的。
