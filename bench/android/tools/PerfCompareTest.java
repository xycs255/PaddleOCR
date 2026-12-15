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

  public static void main(String[] a) {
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
