package com.xycs.vmbench;

import java.util.Locale;

/**
 * PerfCompare（M0 两种模式对比的判定、警告、文字、记录往返）的测试，用编好的记录：
 * javac -encoding UTF-8 -d /tmp/perfcmp app/src/main/java/com/xycs/vmbench/PerfCompare.java tools/PerfCompareTest.java
 * java -cp /tmp/perfcmp com.xycs.vmbench.PerfCompareTest
 */
public final class PerfCompareTest {
  static int fail, ran;

  static void eq(Object got, Object want, String what) {
    ran++;
    if (!String.valueOf(got).equals(String.valueOf(want))) {
      fail++;
      System.out.println("FAIL " + what + ": got " + got + ", want " + want);
    }
  }

  static void has(String text, String part, String what) {
    ran++;
    if (!text.contains(part)) {
      fail++;
      System.out.println("FAIL " + what + ": 没有「" + part + "」\n" + text);
    }
  }

  static void no(String text, String part, String what) {
    ran++;
    if (text.contains(part)) {
      fail++;
      System.out.println("FAIL " + what + ": 不该有「" + part + "」\n" + text);
    }
  }

  static final long NOW = 1_800_000_000_000L;

  static PerfCompare.Rec rec(String mode, long at, double[] v) {
    PerfCompare.Rec r = new PerfCompare.Rec();
    r.at = at;
    r.app = "1.0.106";
    r.kernel = "7.2.0 #47 SMP Fri Dec 12";
    r.mode = mode;
    r.cohostSelf = mode.equals("seccomp") ? "0" : "1";
    r.cpus = 4;
    r.memMb = 2048;
    r.idle = 3;
    r.thermal = 0;
    r.settle = 75;
    String[] keys = {"syscall", "clock_gettime", "page_fault", "mmap_munmap", "pipe_pingpong", "fork_exit_wait", "fork_exec_wait"};
    for (int i = 0; i < keys.length; i++) {
      r.vm.put(keys[i], v[i]);
      r.host.put(keys[i], (Double) PerfCompare.ROWS[i][2]);
    }
    return r;
  }

  static int maxWidth(String text) {
    int m = 0;
    for (String l : text.split("\n")) {
      int w = 0;
      for (int i = 0; i < l.length(); i++) w += l.charAt(i) > 0x2e80 ? 2 : 1;
      if (l.matches("^(项目|系统调用|取时间|缺页|映射内存|进程往返|创建进程|启动程序) .*")) m = Math.max(m, w);
    }
    return m;
  }

  /** v121：PERF-SPAWN / PERF-KPROC / PERF-ENV spawn_tune 的解析、记录往返、摘要里的「同址 fork 拆分」块 */
  static void spawnSplit(PerfCompare.Rec s, PerfCompare.Rec c0) {
    PerfCompare.Rec c = PerfCompare.Rec.fromText(c0.toText());  // 不动调用方的记录
    // vmperf 打的行：n child_n binit_n sync_n，然后 wait lock wake clone ack child binit setup sync 各「合计 ns, 最大 ns」
    String sp = "PERF-SPAWN fork_exit_wait 100 100 100 100 443000000 28800000 200000 40000 18000000 900000 310000000 9000000 15000000 700000 360000000 12000000 9000000 400000 4000000 100000 60000000 3000000";
    PerfCompare.parseLine(c, sp, false);
    PerfCompare.parseLine(c, "PERF-KPROC fork_exit_wait 1234 5120 33000 1500 600 0 0", false);
    PerfCompare.parseLine(c, "PERF-SPAWN fork_exec_wait 50 50 50 50 300000000 20000000 1 1 5000000 600000 200000000 8000000 8000000 500000 12000000 700000 5000000 300000 2000000 90000 30000000 2000000", false);
    PerfCompare.parseLine(c, "PERF-ENV spawn_tune spin_us 2000 cpus -1 mask 0xc0 pin_err 0 req_spin 90/100 spawner_spin 80/100", false);
    PerfCompare.parseLine(c, "PERF-ENV tlb_batch 1", false);
    PerfCompare.parseLine(c, "PERF-CH fork_exit_wait 1000 200 100", false);  // 100 次操作 = 100 次 spawn
    PerfCompare.parseLine(c, "PERF-CH fork_exec_wait 500 100 150", false);   // 150 次操作、50 次 spawn：比值 0.33
    eq(c.spawn.size(), 2, "两项 PERF-SPAWN");
    eq(c.spawn.get("fork_exit_wait").length, 22, "PERF-SPAWN 22 个数");
    eq(c.spawn.get("fork_exit_wait")[0], 100.0, "spawn 次数");
    eq(c.kproc.get("fork_exit_wait")[0], 1234.0, "内核进程 VMA");
    eq(c.tune, "spin_us 2000 cpus -1 mask 0xc0 pin_err 0 req_spin 90/100 spawner_spin 80/100", "spawn_tune 整串");
    eq(c.tlbBatch, "1", "tlb_batch");
    // 坏行不进
    PerfCompare.Rec bad = new PerfCompare.Rec();
    PerfCompare.parseLine(bad, "PERF-SPAWN fork_exit_wait 1 2", false);
    PerfCompare.parseLine(bad, "PERF-SPAWN fork_exit_wait x y z w 1", false);
    PerfCompare.parseLine(bad, "PERF-KPROC a b", false);
    PerfCompare.parseLine(bad, "手机：PERF-SPAWN fork_exit_wait 100 100 100 100 1 1", true);
    eq(bad.spawn.size(), 0, "短行、非数字、手机那份都不进 spawn");
    eq(bad.kproc.size(), 0, "短行不进 kproc");
    // 记录往返（旧记录没有这些键也能读）
    PerfCompare.Rec back = PerfCompare.Rec.fromText(c.toText());
    eq(back.toText(), c.toText(), "含 spawn 的记录往返");
    eq(back.spawn.get("fork_exec_wait")[3], 50.0, "往返后的 sync 次数");
    eq(PerfCompare.Rec.fromText(c0.toText()).spawn.size(), 0, "旧记录没有 spawn，读出来是空");
    // 块
    String b = PerfCompare.spawnBlock(c);
    has(b, "同址 fork 拆分", "块标题");
    has(b, "fork_exit_wait：100 次 spawn", "每项一段");
    has(b, "每次操作 ", "有每次操作耗时");
    has(b, "总等待 4430（28800）", "总等待每次 4430 us，最大 28800");
    has(b, "宿主 clone 3100（9000）", "宿主 clone：310 ms / 100 = 3100 us");
    has(b, "叫醒 spawner 180（900）", "叫醒 spawner：18 ms / 100 = 180");
    has(b, "ack 叫醒 150（700）", "ack");
    has(b, "clone→起跑 3600（12000）", "起跑：包含宿主 clone，所以不小于它（夹具已改成真实量级）");
    has(b, "首次同步 600（3000）", "首次同步");
    has(b, "起步链（到新进程开始跑客户代码）约 4512 us", "起步链 = 抢锁 2 + 叫醒 180 + 起跑 3600 + 初始化 90 + 入口 40 + 同步 600");
    has(b, "最大的一块：宿主 clone 3100 us", "最大一块是宿主 clone（起跑扣掉 clone 重叠后 500）");
    has(b, "spawn/操作 = 1.00", "spawn 数和操作数 1:1");
    String exitPart = b.substring(b.indexOf("fork_exit_wait："), b.indexOf("fork_exec_wait："));
    no(exitPart, "占比不可信（spawn/操作 不是 1）", "1:1 时占比可信");
    has(exitPart, "占每次操作的 ", "1:1 时写占比");
    no(exitPart, "注意：spawn 数和操作数差得多", "1:1 时没有告警");
    has(b, "fork_exec_wait：50 次 spawn", "第二项在");
    has(b, "spawn/操作 = 0.33", "后台/比值偏离时写出比值");
    has(b, "注意：spawn 数和操作数差得多", "偏离 1 时有告警");
    has(b, "占比不可信（spawn/操作 不是 1）", "偏离 1 时占比不写数");
    has(b, "内核进程宿主 VMA 1234，页表 5120 kB，持有页 33000", "kproc 行");
    has(b, "宿主 mmap 1500 次（其中没访问权限的 600 次）", "mmap 计数，批量 0 时不提批量");
    no(b, "批量映射", "没批量不提");
    has(b, "fork_exec_wait：50 次 spawn", "第二项");
    has(b, "spawn_tune spin_us 2000 cpus -1 mask 0xc0", "调参开关写出来");
    has(b, "um_tlb_batch=1", "批量开关写出来");
    // 批量开着、省了：写出来
    c.kproc.put("fork_exec_wait", new double[] {1300, 5000, 33100, 900, 300, 40, 410});
    has(PerfCompare.spawnBlock(c), "批量映射 40 次（批量开着时上面的次数是调用数，不是页数）省了 410 次", "批量统计");
    // 没数据 / 次数为 0 / 数组太短：不出块
    eq(PerfCompare.spawnBlock(null), "", "null");
    eq(PerfCompare.spawnBlock(new PerfCompare.Rec()), "", "没有 spawn：空");
    PerfCompare.Rec z = new PerfCompare.Rec();
    z.spawn.put("fork_exit_wait", new double[22]);
    eq(PerfCompare.spawnBlock(z).contains("fork_exit_wait："), false, "0 次 spawn 不写");
    z.spawn.put("fork_exit_wait", new double[] {5, 5, 5});
    eq(PerfCompare.spawnBlock(z).contains("fork_exit_wait："), false, "短数组不写、不抛");
    // 摘要里：在 ==M0 对比== 段里，同址那份有拆分才出现
    String sec = PerfCompare.section(s, c, null, NOW);
    has(sec, "==M0 对比==", "段名");
    has(sec, "同址 fork 拆分", "摘要里有拆分块");
    eq(sec.indexOf("同址入口计数") < sec.indexOf("同址 fork 拆分"), true, "拆分块在入口计数后面");
    no(PerfCompare.section(s, c0, null, NOW), "同址 fork 拆分", "旧记录的摘要里没有拆分块");
    no(PerfCompare.render(s, c, null, false, NOW), "同址 fork 拆分", "不带 detail 的表格里不放（只进摘要）");
    // 安全模式那份有 spawn 也不写（块只给同址那份）
    PerfCompare.Rec s2 = PerfCompare.Rec.fromText(s.toText());
    PerfCompare.parseLine(s2, sp, false);
    no(PerfCompare.section(s2, c0, null, NOW), "同址 fork 拆分", "安全模式那份不出拆分块");
  }

  /** v120：M0 基准补全——新键解析、倍数块、记录往返、只测手机的基线、旧记录 */
  static void m0v120(PerfCompare.Rec s, PerfCompare.Rec c) {
    // 解析：新键（百分位后缀、count、ratio），PERF-ERR 忽略
    PerfCompare.Rec r = new PerfCompare.Rec();
    PerfCompare.parseLine(r, "PERF getpid_p99 96.3 ns", false);
    PerfCompare.parseLine(r, "PERF frame_sigma 0.01234 ratio", false);
    PerfCompare.parseLine(r, "PERF frame_miss 0.0 count", false);
    PerfCompare.parseLine(r, "PERF-ERR futex pthread_create: Operation not permitted", false);
    PerfCompare.parseLine(r, "PERF-ERR futex 对端 2000 ms 没回应，跳过", false);
    PerfCompare.parseLine(r, "PERF-ERR page_fault_sparse mmap", false);
    eq(r.vm.get("getpid_p99"), 96.3, "getpid_p99 进 vm");
    eq(r.vm.get("frame_sigma"), 0.01234, "frame_sigma（ratio）进 vm");
    eq(r.vm.get("frame_miss"), 0.0, "frame_miss（count）进 vm");
    eq(r.vm.size(), 3, "PERF-ERR 行一个都不进");
    PerfCompare.Rec h = new PerfCompare.Rec();
    PerfCompare.parseLine(h, "PERF getpid 65.7 ns", true);
    PerfCompare.parseLine(h, "PERF-ERR futex x", true);
    eq(h.host.size(), 1, "手机侧只吃 PERF 行");

    // 倍数块：4 项手机 + 虚拟机（ns 项 = 虚拟机 / 手机；frame_miss 手机 0 不算倍数；count / ratio 项的 0 是有效值）
    PerfCompare.Rec x = new PerfCompare.Rec();
    x.mode = "cohost=all";
    x.host.put("syscall", 200.0);
    x.vm.put("syscall", 1000.0);
    x.host.put("getpid", 100.0);
    x.vm.put("getpid", 350.0);
    x.host.put("frame_miss", 0.0);
    x.vm.put("frame_miss", 3.0);
    x.host.put("frame_sigma", 0.01);
    x.vm.put("frame_sigma", 0.05);
    x.host.put("futex_pingpong", 25000.0);  // 只有手机有：不列
    String b = PerfCompare.ratioBlock(x);
    has(b, "M0 基准（虚拟机相对手机，越接近 ×1 越好）", "标题");
    eq(b.split("\n")[0], PerfCompare.RATIO_TITLE, "第一行就是标题");
    has(b, "×5.0", "系统调用 1000/200 = ×5.0");
    has(b, "×3.5", "getpid 350/100 = ×3.5");
    has(b, "×5.0", "frame_sigma 0.05/0.01 = ×5.0");
    String missRow = null;
    for (String l : b.split("\n")) if (l.contains("迟到>4ms")) missRow = l;
    eq(missRow != null && missRow.trim().endsWith("×-") && missRow.contains("3"), true, "frame_miss 手机 0：不算倍数（×-）：" + missRow);
    no(b, "futex", "只有一侧有数的项不列");
    eq(b.split("\n").length, 5, "标题 + 4 项");
    // 同址模式：直接用 vm；安全模式：secBest（_p1 更快取 _p1）
    PerfCompare.Rec sx = new PerfCompare.Rec();
    sx.mode = "seccomp";
    sx.host.put("syscall", 200.0);
    sx.vm.put("syscall", 52000.0);
    sx.vm.put("syscall_p1", 48000.0);
    has(PerfCompare.ratioBlock(sx), "×240.0", "安全模式取 syscall_p1：48000/200 = ×240.0");
    has(PerfCompare.ratioBlock(sx, "安全模式"), "M0 基准（安全模式，虚拟机相对手机，越接近 ×1 越好）", "带模式名的标题");
    // 旧记录（只有 7 个键）：不抛，只列有的行
    String old = PerfCompare.ratioBlock(s);
    eq(old.split("\n").length, 1 + 7, "旧记录只列那 7 行");
    no(old, "getpid", "旧记录没有新项");
    eq(PerfCompare.ratioBlock(null).trim(), PerfCompare.RATIO_TITLE, "null 不抛");
    eq(PerfCompare.ratioBlock(new PerfCompare.Rec()).trim(), PerfCompare.RATIO_TITLE, "空记录不抛");
    // 异常数值（NaN / 负数 / 无穷）不列、不抛
    PerfCompare.Rec bad = new PerfCompare.Rec();
    bad.mode = "cohost=all";
    bad.host.put("syscall", Double.NaN);
    bad.vm.put("syscall", 100.0);
    bad.host.put("getpid", 100.0);
    bad.vm.put("getpid", Double.POSITIVE_INFINITY);
    bad.host.put("page_fault_sparse", -1.0);
    bad.vm.put("page_fault_sparse", 1.0);
    eq(PerfCompare.pairCount(bad), 0, "NaN / 无穷 / 负数都不算有数据");

    // 记录往返带新键
    PerfCompare.Rec full = rec("cohost=all", NOW - 1000, new double[] {2700, 150, 4000, 160000, 200000, 900000, 4.5e6});
    full.vm.put("getpid_p99", 96.3);
    full.vm.put("frame_miss", 0.0);
    full.vm.put("frame_sigma", 0.01234);
    full.host.put("frame_sigma", 0.008);
    PerfCompare.Rec back = PerfCompare.Rec.fromText(full.toText());
    eq(back.vm.get("getpid_p99"), 96.3, "往返：getpid_p99");
    eq(back.vm.get("frame_miss"), 0.0, "往返：frame_miss 0");
    eq(back.host.get("frame_sigma"), 0.008, "往返：host.frame_sigma");
    eq(back.toText(), full.toText(), "往返文字一致");

    // 摘要块：两种模式各一块（标模式名）；只有一种时一块；都没有但有只测手机的基线时只有手机一列；都没有返回 null
    PerfCompare.Rec hostOnly = new PerfCompare.Rec();
    hostOnly.mode = "host";
    hostOnly.host.put("syscall", 216.0);
    hostOnly.host.put("getpid", 70.0);
    hostOnly.host.put("frame_miss", 0.0);
    hostOnly.host.put("frame_sigma", 0.008);
    String hb = PerfCompare.blockForDigest(null, null, hostOnly, NOW);
    has(hb, "手机基线", "只有手机基线");
    has(hb, "216ns", "基线里的手机数");
    no(hb, "×", "基线没有倍数列");
    no(hb, "虚拟机相对手机", "基线不是倍数块");
    eq(PerfCompare.blockForDigest(null, null, null, NOW), null, "什么都没有就是 null");
    eq(PerfCompare.blockForDigest(null, null, new PerfCompare.Rec(), NOW), null, "空基线也是 null");
    PerfCompare.Rec both = rec("cohost=all", NOW, new double[] {2700, 150, 4000, 160000, 200000, 900000, 4.5e6});
    PerfCompare.Rec secR = rec("seccomp", NOW, new double[] {52000, 30000, 10000, 120000, 243000, 5e6, 18e6});
    String two = PerfCompare.blockForDigest(secR, both, hostOnly, NOW);
    has(two, "M0 基准（安全模式，", "安全模式块");
    has(two, "M0 基准（同址模式，", "同址模式块");
    no(two, "手机基线", "有虚拟机数据时不放手机基线");
    String one = PerfCompare.blockForDigest(null, both, hostOnly, NOW);
    has(one, "M0 基准（同址模式，", "只有同址模式一块");
    no(one, "安全模式", "只有同址模式时没有安全模式块");
    // section：块放在表前面；只有基线也出段；篇幅
    String sec = PerfCompare.section(secR, both, null, hostOnly, NOW);
    has(sec, "==M0 对比==\nM0 基准（", "块紧跟段名");
    has(sec, "两种模式对比（越小越快）", "原来的表还在");
    eq(sec.length() < 3600, true, "摘要段不长：" + sec.length());
    String hs = PerfCompare.section(null, null, null, hostOnly, NOW);
    has(hs, "==M0 对比==", "只有基线也出段");
    has(hs, "手机基线", "只有基线的段里是基线");
    eq(PerfCompare.section(null, null, null, null, NOW), null, "全没有就没有这一段");
    // 旧四参数 section 仍然可用，行为同旧
    eq(PerfCompare.section(secR, both, null, NOW), PerfCompare.section(secR, both, null, null, NOW), "四参数 = 五参数 hostOnly=null");
    // 每个块的行都是 LogDigest 认得的测速行（以 × 结尾）
    for (String l : two.split("\n")) {
      if (l.startsWith("M0 基准（")) continue;
      eq(l.matches(".*×(?:[0-9.]+|-)\\s*$"), true, "倍数行以 × 结尾：" + l);
    }
    // 新项没有改 ROWS（7 行）
    eq(PerfCompare.ROWS.length, 7, "ROWS 还是 7 行");
    int[] cnt = PerfCompare.counts(secR, both);
    eq(cnt[PerfCompare.OK] + cnt[PerfCompare.TARGET] + cnt[PerfCompare.WORSE] + cnt[PerfCompare.NONE], 7, "判定仍只数 7 项");
  }

  /** v146：空着的 CPU、冷启动、开关对照、计数，和 MB/s 的倍数 */
  static void more() {
    PerfCompare.Rec r = rec("cohost=all", NOW, new double[] {900, 150, 4000, 9000, 120000, 900000, 3500000});
    eq(PerfCompare.moreBlock(r), "", "没测到就没有这一段");
    eq(PerfCompare.moreBlock(null), "", "没有记录");
    String[] vm = {
      "PERF-QUIET begin", "PERF-QUIET end",
      "PERF-IDLE ms 10000 guest_ms 120 timer 600 kept 2400 ipi 300 io 60 none 40",
      "PERF thread_create_join 400000.0 ns", "PERF file_read_cached 1000.0 MB/s", "PERF file_write_fsync 0.0 MB/s",
      "PERF-AB um_soft_ipi fork_exit_wait 1000000.0 800000.0", "PERF-AB um_soft_ipi bad", "PERF-AB cohost_tmpl fork_exit_wait x 1",
      "PERF-APP LaunchState: COLD TotalTime: 900", "PERF-APP LaunchState: COLD TotalTime: 700", "PERF-APP TotalTime: 800",
      "PERF-APP LaunchState: HOT TotalTime: 30", "PERF-APP", "PERF-CNT soft_ipi mode 1 noted 7 unchecked"};
    for (String l : vm) PerfCompare.parseLine(r, l, false);
    for (String l : new String[] {"PERF thread_create_join 40000.0 ns", "PERF file_read_cached 4000.0 MB/s", "PERF file_write_fsync 500.0 MB/s",
        "PERF-IDLE ms 5", "PERF-APP TotalTime: 5"}) PerfCompare.parseLine(r, l, true);
    // App 自己量的，时长也用它自己的钟；关、开、开、关四段，两段两段加起来
    for (int i = 0; i < 2; i++) {
      r.addQuiet("host_ms", 1000);
      r.addQuiet("host_span", 5000);
      r.addQuiet("off_host_ms", 800);
      r.addQuiet("off_host_span", 5000);
    }
    r.addQuiet("app_ms", 100);
    r.addQuiet("net_ms", 0);
    r = PerfCompare.Rec.fromText(r.toText());
    String m = PerfCompare.moreBlock(r);
    has(m, "空着的时候（量了 10 秒，折成每分钟）：虚拟机用掉手机 CPU 12.0 秒，另外 App 自己（画面也在里面）0.6 秒，网络程序 0.0 秒，客户机自己算忙了 0.7 秒\n", "空着的 CPU");
    has(m, "空闲核每分钟醒 20160 次：定时器 3600、为 RCU 留着滴答时醒的（最多能省这么多） 14400、别的核叫 1800、输入输出 360；没睡下就有活 240\n", "为什么醒");
    has(m, "空闲核先等一会儿再睡（um_idle_poll_us）的代价，同一次开机里空着时每分钟的手机 CPU：关着 9.6 秒，开着 12.0 秒（×1.25）\n", "多等的代价");
    has(m, "应用冷启动（系统设置，am start -W）：900 / 700 / 800 ms，中间的 800 ms。", "冷启动：不是 COLD 的不收");
    has(m, "um_soft_ipi 创建进程", "对照的名字");
    has(m, "1.0ms  800.0us ×0.80\n", "对照的倍数");
    no(m, "cohost_tmpl", "坏行不收");
    has(m, "加速计数 soft_ipi mode 1 noted 7 unchecked\n", "计数");
    String b = PerfCompare.blockForDigest(null, r, null, NOW);
    has(b, "创建线程          40.0us  400.0us ×10.0\n", "创建线程的倍数");
    has(b, "4000MB/s 1000MB/s ×4.0\n", "MB/s 反过来除");
    no(b, "写文件", "0 MB/s 是没测到");
    has(b, "加速开关对照", "摘要里也有");
    no(PerfCompare.render(null, r, null, true, NOW), "没测：App 冷启动", "测过冷启动就不说没测");
    r.quiet.remove("off_host_ms");
    no(PerfCompare.moreBlock(r), "um_idle_poll_us", "没开它就不提它");
    PerfCompare.parseLine(r, "PERF-AB um_idle_poll_us pipe_pingpong 200000.0 140000.0", false);
    has(PerfCompare.moreBlock(r), "这次没比出来", "只比了往返，没比代价：要说");
    r.quiet.remove("host_ms");
    r.quiet.remove("timer");
    m = PerfCompare.moreBlock(r);
    has(m, "手机 CPU 没量到", "读不到 /proc");
    no(m, "空闲核每分钟醒", "老内核没有原因");
  }

  public static void main(String[] a) {
    more();
    // 判定：噪声带 1.25，目标
    eq(PerfCompare.mark(1000, 1250, 5000), PerfCompare.OK, "1.25 倍整数还算不慢");
    eq(PerfCompare.mark(1000, 1251, 5000), PerfCompare.WORSE, "超过 1.25 倍是慢");
    eq(PerfCompare.mark(52000, 2700, 1000), PerfCompare.TARGET, "没到目标但快很多");
    eq(PerfCompare.mark(52000, 900, 1000), PerfCompare.OK, "到了目标");
    eq(PerfCompare.mark(300, 900, 1000), PerfCompare.WORSE, "到了目标但比安全模式慢：算慢");
    eq(PerfCompare.mark(-1, 900, 1000), PerfCompare.NONE, "没有安全模式数据");
    eq(PerfCompare.mark(1000, -1, 1000), PerfCompare.NONE, "没有同址数据");

    // 安全模式基准取两种自旋策略里快的
    PerfCompare.Rec s = rec("seccomp", NOW - 3600_000, new double[] {52000, 30000, 10000, 120000, 243000, 5e6, 18e6});
    s.vm.put("syscall_p1", 48000.0);
    s.vm.put("pipe_pingpong_p1", 260000.0);
    eq(PerfCompare.secBest(s, "syscall"), 48000.0, "p1 更快取 p1");
    eq(PerfCompare.secBest(s, "pipe_pingpong"), 243000.0, "p0 更快取 p0");
    eq(PerfCompare.secBest(s, "nope"), -1.0, "没有这项");

    // 编好的一对：达标 3、没达标 3、更慢 1
    PerfCompare.Rec c = rec("cohost=all", NOW - 1800_000, new double[] {2700, 150, 4000, 160000, 200000, 900000, 4.5e6});
    c.ch.put("syscall", new double[] {101000, 0, 100000});
    int[] n = PerfCompare.counts(s, c);
    eq(n[PerfCompare.OK], 3, "达标数");
    eq(n[PerfCompare.TARGET], 3, "没达标数");
    eq(n[PerfCompare.WORSE], 1, "更慢数");
    String t = PerfCompare.render(s, c, null, false, NOW);
    has(t, "同址模式：达标 3/7，不比安全模式慢 6/7", "汇总");
    has(t, "比安全模式慢：映射内存", "慢的项点名");
    has(t, "没测：App 冷启动", "冷启动没测");
    has(t, "比安全慢", "表里的慢标记");
    has(t, "达标", "表里的达标标记");
    has(t, "没达标", "表里的没达标标记");
    has(t, "<1.0us", "目标列");
    has(t, "48.0us", "表里安全列的 syscall 取 p1 的 48us");
    eq(maxWidth(t) <= 52, true, "表格不超过 52 列：" + maxWidth(t));
    no(t, "注意：", "干净的一对没有警告");

    // 记录往返
    PerfCompare.Rec back = PerfCompare.Rec.fromText(c.toText());
    eq(back.toText(), c.toText(), "toText/fromText 往返");
    eq(back.ch.get("syscall")[2], 100000.0, "ch 往返");
    eq(PerfCompare.Rec.fromText(""), null, "空文字没有记录");
    eq(PerfCompare.Rec.fromText("garbage\nfoo\tbar"), null, "没有 at 的不算记录");
    eq(PerfCompare.render(PerfCompare.Rec.fromText(s.toText()), back, null, false, NOW), t, "存了再读，文字不变");

    // 解析
    PerfCompare.Rec p = new PerfCompare.Rec();
    PerfCompare.parseLine(p, "PERF-ENV kernel 7.2.0-android #47 SMP PREEMPT Fri Dec 12 10:00:00 UTC 2026", false);
    PerfCompare.parseLine(p, "PERF-ENV cohost 1", false);
    PerfCompare.parseLine(p, "PERF-CH syscall 100123 0 100000", false);
    PerfCompare.parseLine(p, "xx PERF syscall 2650.5 ns", false);
    PerfCompare.parseLine(p, "PERF file_write_fsync 410.2 MB/s", false);
    PerfCompare.parseLine(p, "PERF-DONE", false);
    PerfCompare.parseLine(p, "STAT syscall_p0 policy 0", false);
    PerfCompare.parseLine(p, "PERF-ENV ncpu 4", false);
    eq(p.kernel, "7.2.0-android #47 SMP PREEMPT Fri Dec 12 10:00:00 UTC 2026", "内核串带空格");
    eq(p.cohostSelf, "1", "自检");
    eq(p.ch.get("syscall")[0], 100123.0, "PERF-CH");
    eq(p.vm.get("syscall"), 2650.5, "PERF 行");
    eq(p.vm.size(), 2, "只收 PERF 行");
    PerfCompare.Rec h = new PerfCompare.Rec();
    PerfCompare.parseLine(h, "手机：PERF-ENV kernel host 1", true);
    PerfCompare.parseLine(h, "手机：PERF syscall 216.0 ns", true);
    eq(h.kernel, "", "手机那份不记 PERF-ENV");
    eq(h.host.get("syscall"), 216.0, "手机那份 PERF");

    // 警告
    PerfCompare.Rec c2 = rec("cohost=all", NOW - 9L * 86400_000, new double[] {2700, 150, 4000, 160000, 200000, 900000, 4.5e6});
    c2.kernel = "7.2.0 #48 SMP";
    c2.app = "1.0.107";
    c2.cpus = 8;
    c2.cohostSelf = "0";
    c2.idle = 30;
    c2.thermal = 3;
    c2.powerSave = true;
    c2.vm.remove("fork_exec_wait");
    c2.ch.put("syscall", new double[] {12, 0, 100000});
    String w = PerfCompare.render(s, c2, null, true, NOW);
    has(w, "两次的内核不一样", "内核不同");
    has(w, "两次的 App 版本不一样", "App 不同");
    has(w, "两次的核数不一样", "核数不同");
    has(w, "测速程序自己不在同址里", "自检为 0");
    has(w, "CPU 占用 30%", "忙");
    has(w, "发热降频", "热");
    has(w, "省电模式", "省电");
    has(w, "9 天前", "旧记录");
    has(w, "没走同址入口", "计数没涨");
    has(w, "有 1 项没测到", "缺项");
    has(w, "不下判定", "自检为 0 时不下判定");
    no(w, "同址模式：达标", "自检为 0 时没有汇总");
    no(w, "比安全模式慢：", "自检为 0 时不点名慢的项");
    int[] n0 = PerfCompare.counts(s, c2);
    eq(n0[PerfCompare.NONE], 7, "自检为 0：七项都不判");
    eq(PerfCompare.markable(s, c2), false, "自检为 0 不可判");
    eq(w.contains("比安全慢") && !w.contains("比安全慢 = 超过"), false, "自检为 0 表里没有判定标记");
    c2.cohostSelf = "na";
    has(PerfCompare.render(s, c2, null, false, NOW), "没读到 /proc/cohost", "读不了 /proc/cohost");
    eq(PerfCompare.markable(s, c2), true, "读不了自检（旧版测速程序）只警告，照常判定");
    s.cohostSelf = "1";
    has(PerfCompare.render(s, c, null, false, NOW), "安全模式那次测速程序却在同址里", "安全模式那次反而同址");
    s.cohostSelf = "0";

    // 只有一种模式、自定义同址
    String one = PerfCompare.render(s, null, null, false, NOW);
    has(one, "另一种模式还没测", "只有一种");
    no(one, "同址模式：达标", "只有一种不出判定汇总");
    eq(PerfCompare.slotOf("seccomp"), "seccomp", "slot seccomp");
    eq(PerfCompare.slotOf("cohost=all"), "cohost", "slot cohost");
    eq(PerfCompare.slotOf("cohost=/system/bin/sh"), "partial", "slot partial");
    PerfCompare.Rec part = rec("cohost=init", NOW, new double[] {1, 1, 1, 1, 1, 1, 1});
    has(PerfCompare.render(s, c, part, false, NOW), "只记下，不拿来对比", "partial 只列出");
    has(PerfCompare.subtitle(null, c), "安全模式 没测过，同址模式 ", "副标题");

    // 摘要段
    String sec = PerfCompare.section(s, c, null, NOW);
    has(sec, "==M0 对比==", "段名");
    has(sec, "同址入口计数", "同址计数块");
    has(sec, "syscall 1.01 / 0.000（100000 次）", "每次操作的计数");
    has(sec, "内核 7.2.0 #47", "摘要里带内核");
    eq(sec.length() < 3000, true, "摘要段不长：" + sec.length());
    eq(PerfCompare.section(null, null, null, NOW), null, "没记录就没有这一段");

    m0v120(s, c);
    spawnSplit(s, c);

    // 计划
    PerfCompare.Plan pl = new PerfCompare.Plan();
    pl.restore = 0;
    pl.next = 1;
    pl.step = 1;
    pl.at = NOW;
    PerfCompare.Plan q = PerfCompare.Plan.parse(pl.toText());
    eq(q.toText(), pl.toText(), "计划往返");
    eq(q.expired(NOW + 29 * 60_000L), false, "29 分钟没过期");
    eq(q.expired(NOW + 31 * 60_000L), true, "31 分钟过期");
    eq(q.expired(NOW - 1), true, "时钟倒退算过期");
    eq(PerfCompare.Plan.parse("restore=x;step=1"), null, "坏计划");
    eq(PerfCompare.Plan.parse("restore=0;next=1;step=3;at=1"), null, "步数不对的计划");
    eq(PerfCompare.Plan.parse(""), null, "空计划");

    System.out.println(String.format(Locale.ROOT, "%d checks, %d failed", ran, fail));
    System.exit(fail == 0 ? 0 : 1);
  }
}
