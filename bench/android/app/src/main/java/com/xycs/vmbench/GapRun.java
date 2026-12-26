package com.xycs.vmbench;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 「和真机对比」一次从头到尾的次序：先量空手机，再开虚拟机、等它静下来，然后手机和虚拟机轮流量，每轮换谁先。不依赖 Android，
 * 手机和虚拟机的事都经过 {@link Host}，测试里换成假的。
 *
 * <p>为什么要先量空手机：虚拟机开着时手机自己也被拖慢，拿那时的手机当真机，差距会显得小。
 *
 * <p>锁屏、切走、插上充电器：正在量的那一步作废，等恢复了重做这一步，前面的不动。手机热了先凉一会儿。用户停了、虚拟机没了：
 * 已经量到的都留着。
 */
final class GapRun {
  /** 屏幕关了、切走了、插上充电器了：这一步不算 */
  static final class Broken extends IOException {
    Broken(String m) {
      super(m);
    }
  }

  /** 不做了，已经量到的留着；end 是写进结果的原因 */
  static final class Stop extends IOException {
    final String end;

    Stop(String end, String m) {
      super(m);
      this.end = end;
    }
  }

  static final class Phone {
    boolean locked, away, charging, saver;
    /** PowerManager 的发热等级，0 不热，3 起是严重 */
    int thermal;
    double battC;
  }

  interface Out {
    void line(String l) throws IOException;
  }

  interface Host {
    long ms();

    /** 睡一会儿；用户点了停就抛 {@link GuestShell.Cancelled} */
    void nap(long ms) throws IOException;

    Phone phone();

    /** 在手机上做一步，出一行给一行。要不时调 tick */
    void onPhone(Gap.Step s, boolean all, Out out, GuestShell.Tick tick) throws IOException;

    /** 在虚拟机里做一步 */
    void onVm(Gap.Step s, boolean all, Out out, GuestShell.Tick tick) throws IOException;

    boolean vmOn();

    boolean vmBooted();

    /** 虚拟机关了多久、开完机多久（毫秒） */
    long offFor();

    long bootedFor();

    void boot() throws IOException;

    /** 虚拟机这几秒平均用了几个核；读不到是负数。会等几秒 */
    double vmCores() throws IOException;

    /** 存一行结果 */
    void save(String line) throws IOException;

    /** 空手机的几轮都做完了，留给下次 */
    void saveBase(List<String> lines) throws IOException;

    /** 现在在做什么；paused = 在等用户，不是在量 */
    void say(int done, int all, int leftSecs, String what, boolean paused);
  }

  static final long COOL_MS = 180_000, PAUSE_MS = 600_000, BOOT_MS = 300_000;
  static final int HOT = 2, SEVERE = 3, TRIES = 3;
  /** 虚拟机平均用不到这么多核，才算静下来 */
  static final double QUIET_CORES = 1.0;

  private final Host h;
  private final boolean all;
  final Gap.Report report = new Gap.Report();
  private final Set<String> dead = new HashSet<>();
  private int done, total, left;

  GapRun(Host h, boolean all) {
    this.h = h;
    this.all = all;
  }

  private void put(String l) throws IOException {
    report.add(l);
    h.save(l);
  }

  /** head = 「run v=1 …」那一行；base = 接着用的空手机的数，null 就现量（虚拟机必须关着） */
  void run(String head, List<String> base) throws IOException {
    put(Gap.PRE + head);
    String end = "error";
    try {
      go(base);
      end = "done";
    } catch (GuestShell.Cancelled e) {
      end = "cancel";
      throw e;
    } catch (Stop e) {
      end = e.end;
      throw e;
    } finally {
      put(Gap.PRE + "run_end why=" + end);
    }
  }

  private void go(List<String> base) throws IOException {
    int n = Gap.steps(all).size(), idle = base == null ? Gap.idleRounds(all) : 0;
    total = n * (idle + Gap.busyRounds(all) + Gap.VM_ROUNDS);
    left = (idle + Gap.busyRounds(all) + Gap.VM_ROUNDS) * Gap.roundSecs(all);
    if (base != null) {
      for (String l : base) put(l);
      put(Gap.PRE + "base_done reused=1");
    } else {
      if (h.vmOn()) throw new Stop("error", "虚拟机还开着");
      long rest = all ? 60_000 : 15_000;  // 刚关机时手机还热、还在回收内存
      while (h.offFor() < rest) {
        say("虚拟机刚关，等手机歇 " + (rest - h.offFor() + 999) / 1000 + " 秒", false);
        h.nap(500);
      }
      for (int r = 0; r < idle; r++) round(GapScore.IDLE, r);
      put(Gap.PRE + "base_done reused=0");
      h.saveBase(report.lines);
      boot();
    }
    settle();
    for (int r = 0; r < Gap.VM_ROUNDS; r++) {
      boolean busy = r < Gap.busyRounds(all), vmFirst = (r & 1) == 1;
      if (vmFirst) round(GapScore.VM, r);
      if (busy) round(GapScore.BUSY, r);
      if (!vmFirst) round(GapScore.VM, r);
    }
  }

  private void say(String what, boolean paused) {
    h.say(done, total, left, what, paused);
  }

  private void boot() throws IOException {
    ready();
    h.boot();
    long t0 = h.ms();
    boolean on = false;
    while (!h.vmBooted()) {
      on |= h.vmOn();
      if (on && !h.vmOn() || h.ms() - t0 > BOOT_MS) throw new Stop("vm", on && !h.vmOn() ? "虚拟机没开起来" : "虚拟机五分钟没开完");
      if (!on && h.ms() - t0 > 60_000) throw new Stop("vm", "虚拟机没开起来");
      say("手机量完了，正在开虚拟机", false);
      h.nap(500);
    }
  }

  /** 开机后一阵子系统自己在忙；等过了最短时间、而且它真的闲下来 */
  private void settle() throws IOException {
    long min = all ? 120_000 : 35_000, max = all ? 300_000 : 90_000, t0 = h.ms();
    double cores = -1;
    for (int quiet = 0; ; ) {
      if (!h.vmBooted()) throw new Stop("vm", "虚拟机停了");
      say("等虚拟机静下来" + (cores >= 0 ? String.format(java.util.Locale.ROOT, "，它现在用着 %.1f 个核", cores) : ""), false);
      if (h.bootedFor() < min - 8000) {
        h.nap(500);
        continue;
      }
      cores = h.vmCores();
      quiet = cores >= 0 && cores < QUIET_CORES ? quiet + 1 : 0;
      if (quiet >= 2 && h.bootedFor() >= min) return;
      if (h.ms() - t0 > max) {
        put(Gap.PRE + "note 开始量的时候虚拟机还没静下来" + (cores >= 0 ? String.format(java.util.Locale.ROOT, "，它自己用着 %.1f 个核", cores) : ""));
        return;
      }
    }
  }

  private void round(int side, int r) throws IOException {
    for (Gap.Step s : Gap.steps(all)) {
      step(side, r, s);
      done++;
      left = Math.max(0, left - s.secs(all) - (s.app ? 2 : 0));
    }
  }

  private static String where(int side) {
    return side == GapScore.VM ? "虚拟机" : "手机";
  }

  private void step(int side, int r, Gap.Step s) throws IOException {
    String id = where(side) + s;
    if (dead.contains(id)) return;  // 第一轮就什么也没量到，后面几轮不再等它
    String pre = Gap.SIDES.charAt(side) + " " + r + " ";
    for (int k = 0; k < TRIES; k++) {
      ready();
      say(where(side) + "：" + s.title, false);
      List<String> got = new ArrayList<>();
      Out out = l -> {
        if (l.startsWith("GAP")) got.add(l);
      };
      Phone p0 = h.phone();
      long[] at = {h.ms()};
      GuestShell.Tick tick = () -> {
        if (h.ms() - at[0] < 700) return;  // 问系统也要花时间，量的时候别问得太勤
        at[0] = h.ms();
        Phone p = h.phone();
        if (p.locked || p.away) throw new Broken("离开了");
        if (p.charging && !p0.charging) throw new Broken("插上充电器了");
      };
      String err = null;
      try {
        if (side == GapScore.VM) h.onVm(s, all, out, tick);
        else h.onPhone(s, all, out, tick);
      } catch (GuestShell.Cancelled e) {
        keep(pre, got);  // 出一行就是一项量完了，停了也算数
        throw e;
      } catch (Broken e) {
        continue;
      } catch (IOException e) {
        if (side == GapScore.VM && !h.vmBooted()) {
          keep(pre, got);
          throw new Stop("vm", "虚拟机停了");
        }
        err = s.title + " " + e.getMessage();
      }
      int n = keep(pre, got);
      if (err != null) put(pre + "GAP-ERR " + err.replace('\n', ' '));
      if (n == 0 && r == 0) dead.add(id);
      Phone p = h.phone();
      put(Gap.PRE + "env side=" + Gap.SIDES.charAt(side) + " round=" + r + " step=" + s + " thermal=" + Math.max(p0.thermal, p.thermal) + " charging=" + (p.charging ? 1 : 0) + " batt_c=" + p.battC);
      return;
    }
    put(pre + "GAP-ERR " + s.title + " 总是被打断，没量");
  }

  /** 返回有几个数 */
  private int keep(String pre, List<String> got) throws IOException {
    int n = 0;
    for (String l : got) {
      if (l.startsWith("GAP ")) n++;
      if (l.startsWith("GAP ") || l.startsWith("GAP-INFO ") || l.startsWith("GAP-ERR ") || l.startsWith("GAP-HZ ") || l.startsWith("GAP-DROP ")) put(pre + l);
    }
    return n;
  }

  /** 等到能量为止：亮着屏、在 App 里、没在充电、没开省电、不热 */
  private void ready() throws IOException {
    long t0 = h.ms();
    for (;;) {
      Phone p = h.phone();
      long t = h.ms() - t0;
      String why = p.locked ? "点亮屏幕、解锁后接着量" : p.away ? "回到这个 App 接着量" : p.charging ? "拔掉充电器接着量" : p.saver ? "关掉省电模式接着量"
          : p.thermal >= SEVERE || p.thermal >= HOT && t < COOL_MS ? "手机热了，凉一会儿接着量" : null;
      if (why == null) return;
      if (t > PAUSE_MS) throw new Stop("wait", "等了十分钟，不等了");
      if (t > 1500 || !p.away) say(why, true);  // 测试界面刚关，回到 App 要一下
      h.nap(300);
    }
  }
}
