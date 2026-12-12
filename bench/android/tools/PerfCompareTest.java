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
