# 同址 fork：模板 borrower + 进程池 设计笔记（v121 写的设计；第一期 v128 已实现，第二期没有）

**现状（v128）**：第一期（只做模板 T，不做池、不复用）写成了补丁 0083，开关 `cohost_tmpl=1`，默认关；只编译过，没在任何设备上跑过。实际做法、代价和计数见 [cohost.md](cohost.md) 第 15.3 节，和下面设计不同的地方：
- T 在第一次用到时才从内核进程复制，不是开机早期；复制后它把 vmalloc 区、模块窗口和客户区整段卸掉。
- T 不跑内核代码、不映射 vmalloc 页，所以不用追卸载日志；新 borrower 把自己的日志位置直接设到当前的头。
- 请求不经过 spawner：CPU 线程直接叫醒 T。
- 模板过时（第 7 条）的处理：信号处理函数、绑核设置、cgroup / oom_score_adj / nice 变了就换一个 T。

第二期（池和归还）仍然只有设计。以下是 v121 的原文。

范围：只读源码得出的设计和风险。没有任何一项在手机或云端跑过。数字（−1.5 到 −3.5 ms）来自 fork.md 的推算，等 v121 的「同址 fork 拆分」（`docs/gsi-and-fork-plan.md` 第 7 节）给出真实的 `clone` 占比后再决定做不做。

## 动机
同址 fork 现在是：新任务先在内核进程里起步 → `cohost_spawn()` 让 spawner 线程对**整个内核进程**做宿主 `clone()`（`dup_mmap`：每个 VMA 一次复制，内核进程里有成百上千个，主要是 vmalloc 内核栈的 `kern_map`）→
新 borrower 起来后 `munmap` 掉继承来的客户区、整份同步自己的 mm；任务退出时 borrower 整个 `exit`，宿主再拆一遍同样多的 VMA 和页表。每次 fork 的 4.43 ms 里，复制和拆除的份额是决定性的（待 `spawn_ns clone` 证实）。

## 设计
1. **模板 T**：开机早期（内核进程还只有镜像、physmem、客户区预留这几个大 VMA 的时候）由 spawner 起一个特殊 borrower，不跑任何任务，停在 futex 上。它之后的 vmalloc 映射不继承——
   T 的视图靠现有机制按需补：borrower 碰到没映射的 vmalloc 地址时 `um_tlb_map_kernel_page()` 首触映射（见 `tlb.c`），卸载靠 kvm 卸载日志（`kvm_catch_up()`）。T 要定期（比如每 100 ms 或收到 IPI）自己追一次日志，不然它的 `kvm_seen` 落后太多会触发 `full_drops`/`laps`（`os_cohost_kvm_stats`）。
2. **池**：由 T（不再是内核进程）预先 clone 出 N（4–8）个 borrower，各自跑完 `borrower_start()`、`own_timer_create()` 等，停在 futex 上等活（`pool_borrower()`，`os-Linux/cohost.c` 里已有这个形状，现在只用于 C1.3c 测试）。
   每个池成员事先配好 `cohost_child`（内核栈 16 KiB + entry 栈 64 KiB，`cohost_child_alloc()`），因为 borrower 必须在创建时就有栈。
3. **领取**：`cohost_move_current()` 先看池里有没有空闲成员，有就不走 `cohost_spawn()`：把 `home`、`fn=cohost_child_main`、参数交给它并 futex 叫醒，当前 CPU 线程照旧 `park_kernel_thread()`。池空了退回现在的 spawn 路径（所以池是纯优化，可以用内核参数关掉）。
4. **补充**：spawner 线程异步给 T 发「再 clone 一个」，不在 fork 的关键路径上。
5. **归还**：任务死亡时（`os_cohost_switch(dead=1)` 的 borrower 退出分支），不 `exit`，而是 `munmap(NULL, guest_top)`、清 TLS 里的任务状态、定时器、`cpu_holder`、信号掩码，`kvm_catch_up()` 追平日志，更新注册表槽，再回到池里。池满了才真正退出。

## 风险（按严重程度）
1. **进程状态泄漏**：复用的宿主进程不能带着上一个任务的状态——ptrace 附着 / seccomp 过滤器（0058 刚修过顺序）、host 信号处置、`PR_SET_PDEATHSIG`、rlimit、`prctl` 里设的东西、`/proc/<pid>/comm`。要逐项列清单并在归还时恢复或拒绝复用（被 ptrace 过的 borrower 直接 exit）。
2. **0053 的 borrower 注册表 / reaper**：reaper 靠 `wait4(__WCLONE)` 认领每个 borrower 的死亡，「没被预期的死亡」会触发 `cohost: died` 报告和 panic。池成员的 `tasks` / `expected` 语义要重写：成员存活期间会服务多个任务，`REG_LIVE → REG_GONE` 只在真正退出时发生；`task_pid` / `comm`（死亡报告用）要在领取和归还时更新。
3. **vmalloc 视图过期**（0051 / C1.10b 那一类）：池里停了很久的成员，`kvm_seen` 落后；领取前必须 `kvm_catch_up()`，日志转了一圈就要 `um_kvm_resync()`。这是最容易出 stale 读的地方，必须过一夜压力测试。
4. **pid 重用**：同一个宿主 pid 服务多个任务后，「用 pid 做标识」的地方（kvm 日志的 pid 过滤、`cohost_dead_borrower`、watchdog）要改成用 kvm_tag（0051 已有的代数）。
5. **安卓的子进程上限**：池是常驻的宿主进程，计入「幻影进程」（Android 12+ 默认 32 个，`VmEngine` 里已经要求关闭子进程限制）；N 个池成员 + 平时的 borrower。
6. **内存**：每个池成员有自己的页表（`VmPTE`）和 80 KiB 栈（`held_bytes`），T 的 VMA 数决定它们的页表大小；不用时是纯浪费。
7. **模板过时**：T 之后新增的、需要所有 borrower 一开始就有的宿主映射（比如 `kgslpt`、goldfish_pipe 的映射、模块窗口 0073）不会出现在池成员里，要靠首触补；每一类都要检查是不是「首触可补」的。
8. **exec**：exec 现在 `cohost_exec_flush()` → `munmap(NULL, guest_top)` 后整个新 mm 重新同步，不换宿主进程；池不影响它，但 fork+exec 的白功（子进程整份同步后马上被 exec 扔掉）是另一项优化（fork.md 第 5 项，vfork 快速路径）。

## 分期（建议）
- 第一期（最小、可单独关）：只做 T——spawner 改成从 T clone 而不是从内核进程 clone，不做池、不复用。这样 `clone` 那一段的成本从「内核进程的 VMA 数」降到「T 的 VMA 数」，风险只有第 3、7 条。收益由 `spawn_ns clone` 估：T 的 VMA 数几十 vs 现在上千。
- 第二期：加池和归还。要求第 1–4 条都有测试（`cohost_test` 里加：复用 N 次后每个状态都是干净的；ptrace 过的不复用；vmalloc 卸载日志转圈后领取）。
- 开关：`cohost_pool=N`（0 = 现状），运行时可写，和 `cohost_spawn_spin` 同样的做法。
- 判据：fork_exit_wait 降到 4–5 ms 以内，`lock` 不涨，`cohost: lost` / `died` 为 0，一夜压力测试通过，安卓开机到 boot_completed。

## 与已有开关的关系
自旋 / 绑核（0076）在池领取成功时不起作用（没有握手）；`um_tlb_batch`（0077）照常作用于池成员的首次同步；VMAP_STACK=n（7.4）和第一期互补（都在减 VMA 数），谁先做看 `kproc vmas` 里 vmalloc 栈占了多少。
