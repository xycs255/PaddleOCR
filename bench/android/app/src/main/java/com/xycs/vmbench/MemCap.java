package com.xycs.vmbench;

import android.content.SharedPreferences;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 虚拟机从开机第一秒起能用多少内存（内核补丁 0221，{@code um_mem_hold=}）：设置里给的只是上限，先少用一截，手机有余量再一点一点放开，
 * 不够就收。放开的、收回的都是一直没碰过或者打了洞的内存，手机不付；少掉的由虚拟机自己把冷的匿名页压进压缩内存来补。
 * 这里只算数（{@link Plan}）和记事，跑腿的是 {@link MemFlow}。
 *
 * <p>为什么（v181 一加 13 真机，给 6144 MB）：可用从 8295 一分钟掉到 1239，第 68 秒 App 在前台被手机自带的清理关掉（o-kill 109）。
 * 那一分钟里 MemFlow 一直在看，但它只许还空闲的，空闲的只有 247；占满了再往回要也太迟：空闲的是碎的，一个洞一个洞地打又慢。
 *
 * <p>两条线，取紧的那条：
 * <ul>
 * <li>手机还剩多少（哪种手机都看）：和 {@link MemGive.Gate} 同一套线。低于「紧张」就收，高过「宽松」而且虚拟机真的缺就放，中间不动。
 * <li>一个应用一共能占多少（只在一加、OPPO、realme 上）：同型号公开系统里清理程序的配置，16 GB 的手机是前台 5000、后台 4000 MB，
 *     虚拟机、App、显存算在一起，和手机还剩多少没有关系。日志里关掉的几次估下来是 5080、5480、6490，没关的多半在 4.9 GB 以下，
 *     也有过了线没关的（{@link #line}）。云端配置看不到，所以被关过一次就自己再往下让（{@link #killed}）。
 * </ul>
 * 手机宽松、也没有第二条线时，一点也不扣，也不提前压；和 v181 的分别只是压缩内存也建好了。
 */
final class MemCap {
  /** 设置名：开关（默认开）；让了几级；连着好好开着几次；正带着它开着 */
  static final String PREF = "memCap", STRICT_PREF = "memCapStrict", GOOD_PREF = "memCapGood", RUN_PREF = "memCapRun";
  static final String TITLE = "按手机的余量给虚拟机内存", ARG = "um_mem_hold";
  /** 被关过一次多让多少、最多让几级；好好开着这么久算一次，连着 GOOD 次退一级 */
  static final int STRICT_MB = 300, STRICT_MAX = 3, GOOD = 2;
  static final long GOOD_MS = 10 * 60_000;
  /** o-kill 后面的数：应用占的内存太多，前台、后台 */
  private static final List<String> TOO_BIG = Arrays.asList("109", "70");

  private MemCap() {}

  /** 手机自带的清理说应用占的内存太多 */
  static boolean tooBig(AppExit.Raw r) {
    return r != null && TOO_BIG.contains(String.valueOf(AppExit.okill(r)));
  }

  /** 这家手机会按一个应用一共占多少来关 */
  static boolean limits(String maker) {
    String m = maker == null ? "" : maker.toLowerCase(Locale.ROOT);
    return m.equals("oneplus") || m.equals("oppo") || m.equals("realme");
  }

  /** 一个应用最多占多少 MB：前台、后台。公开系统镜像里的默认值，12 GB、8 GB 的手机没有在上面跑过 */
  static long line(long total, boolean back) {
    return total >= 13_000 ? back ? 4000 : 5000 : total >= 9_500 ? back ? 3200 : 4000 : back ? 2800 : 3500;
  }

  /** 离那条线留多少：它用的是自己量的 PSS，我们是估的 */
  static final int MARGIN = 350, MARGIN_BACK = 300;
  /** App 自己至少算多少（刚开机时渲染器还没起来，日志里 RSS 488，折成 PSS）；显存：日志里直通 234–370，兼容图形没有单独的数 */
  static final int APP_LEAST = 330, GPU = 370, GPU_SOFT = 250;

  /** App 进程自己算多少 MB（PSS 的估计：独占的全算，和别的应用共用的文件算三分之一）；读不到是 -1。只读一个小文件，不走遍内存 */
  static long app(File proc) {
    try (FileInputStream in = new FileInputStream(new File(proc, "self/status"))) {
      byte[] b = new byte[4096];
      int n = in.read(b);
      String s = n <= 0 ? null : new String(b, 0, n, StandardCharsets.US_ASCII);
      return s == null ? -1 : (kb(s, "RssAnon") + kb(s, "RssShmem") + kb(s, "RssFile") / 3) / 1024;
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  private static long kb(String s, String key) {
    return Long.parseLong(HostProcs.statusField(s, key).replace("kB", "").trim());
  }

  // ---- 记事 ----

  /** 带着它开机了 */
  static void began(SharedPreferences p) {
    p.edit().putBoolean(RUN_PREF, true).apply();
  }

  /** 虚拟机停了，App 还在 */
  static void ended(SharedPreferences p) {
    if (p.contains(RUN_PREF)) p.edit().remove(RUN_PREF).apply();
  }

  static int strict(SharedPreferences p) {
    return Math.max(0, Math.min(STRICT_MAX, p.getInt(STRICT_PREF, 0)));
  }

  /** App 刚起来，上次开着虚拟机时没了：带着它还是因为内存被关，下次就多让一级。返回让了没有 */
  static boolean killed(SharedPreferences p, AppExit x) {
    boolean run = p.getBoolean(RUN_PREF, false);
    ended(p);
    if (!run || x == null || x.kind != AppExit.Kind.MEMORY && !tooBig(x.raw)) return false;
    p.edit().putInt(STRICT_PREF, Math.min(STRICT_MAX, strict(p) + 1)).remove(GOOD_PREF).apply();
    return true;
  }

  /** 这次已经好好开着 {@link #GOOD_MS} 了 */
  static void good(SharedPreferences p) {
    int s = strict(p), n = p.getInt(GOOD_PREF, 0) + 1;
    if (s == 0) return;
    if (n < GOOD) p.edit().putInt(GOOD_PREF, n).apply();
    else p.edit().putInt(STRICT_PREF, s - 1).remove(GOOD_PREF).apply();
  }

  // ---- 算数 ----

  /** 写给内核的：扣着多少、每秒最多压多少、留多少空闲；后三个只在往回收、腾地方时用，意思和 {@link MemPlan.Ask} 一样 */
  static final class Size {
    final int hold, squeeze, want, floor, order, duty;

    Size(long hold, int squeeze, long want, int floor, int order, int duty) {
      this.hold = (int) hold;
      this.squeeze = squeeze;
      this.want = (int) want;
      this.floor = floor;
      this.order = order;
      this.duty = duty;
    }

    boolean same(Size o) {
      return o != null && hold == o.hold && squeeze == o.squeeze && want == o.want && floor == o.floor && order == o.order && duty == o.duty;
    }

    /** 全放开：关掉开关、停用时 */
    static final Size NONE = new Size(0, 0, 256, MemPlan.Ask.NO_CACHE, 4, 10);
  }

  /** 一次开机 */
  static final class Plan {
    /** 每次收、放多少 MB：前台小，打洞要占着手机内核里这块内存的锁；后台没人看 */
    static final int STEP = 64, STEP_BACK = 256, GROW = 128, GROW_FAST = 512;
    /** 放过以后这么久不收，收过以后这么久不放：不来回倒 */
    static final long GREW_MS = 10_000, SHRANK_MS = 20_000;
    /** 连着几眼都宽松才放 */
    static final int CALM = 3;
    /** 刚切到后台先不收：看一眼通知马上就回来。那条后台的线要连着超几分钟才算 */
    static final long AWAY_MS = 20_000;
    /** 开机头这么久：应用一个接一个起来，多留一点空闲，早一点压 */
    static final long BOOT_MS = 180_000;
    /** 该收的这么久没动静：换小一点的洞，也许丢一点文件缓存 */
    static final long STUCK_MS = 10_000;
    /** 每秒读回这么多 MB 就是虚拟机真的缺：文件、压缩内存 */
    static final int READ = 3, SWAPIN = 2;
    /** 手机 TREND_MS 里少了这么多就快一点压 */
    static final long TREND_MS = 10_000, TREND_MB = 600;

    final long mem, total;
    final int strict;
    private final boolean line, gpu, swap;
    /** 现在让虚拟机用多少 MB；开头让用多少 */
    long use;
    final long first;
    /** 上一眼的上限，差一点点不跟着变 */
    private long ceil;
    private long awayAt = -1, calm, growAt, shrinkAt, front, lagAt = -1, lagHold;
    private boolean away;
    private MemPlan.Guest last;
    private long lastAt;
    private boolean thirsty;
    private final ArrayDeque<long[]> seen = new ArrayDeque<>();

    /** 摘要里用：手机可用最低多少、什么时候；我们一共占到过多少、什么时候；收、放了几次；什么时候开始压、最后一次 */
    long low = Long.MAX_VALUE, lowAt, peak, peakAt, peakLine, shrinks, grows, from = -1, to;
    private long squeezed;

    /**
     * mem = 设置里给的，avail = 手机现在可用（不知道是 -1），line = 这家手机按应用一共占多少来关，swap = 虚拟机有压缩内存，
     * own = 用户在附加内核参数里自己写了开头扣多少，没写是 -1
     */
    Plan(long mem, long total, long avail, boolean line, boolean gpu, boolean swap, int strict, long own) {
      this.mem = mem;
      this.total = total;
      this.line = line;
      this.gpu = gpu;
      this.swap = swap;
      this.strict = strict;
      ceil = most(APP_LEAST, false);
      use = own >= 0 ? Math.max(mem / 4, mem - own) : start(avail);
      first = front = use;
    }

    /** 一共不能超过那条线时，虚拟机最多用多少；没有那条线就是 mem */
    private long most(long app, boolean back) {
      if (!line) return mem;
      long m = line(total, back) - (back ? MARGIN_BACK : MARGIN) - (long) strict * STRICT_MB - Math.max(app, APP_LEAST) - (gpu ? GPU : GPU_SOFT);
      return Math.min(mem, Math.max(m, least(back)));
    }

    /** 再紧也留这么多。前台：厂商系统在用的就有三四 GB，压掉一部分还要三 GB 多 */
    private long least(boolean back) {
      long l = line ? line(total, false) * 2 / 3 : 3584;
      return Math.min(mem, Math.max(VmStore.MIN_MEM_MB, back ? Math.min(2560, mem / 2) : Math.min(l, mem * 3 / 4)));
    }

    /**
     * 开头：手机可用的减去别的要花的（渲染器、宿主页表、几千条线程的栈，日志里 60 秒时约 1.9 GB，按手机内存的 1/8），再给手机留 1/7。
     * 不按它压到太低：v160、v169 给 4608 MB 都能开到桌面，3.5 GB 加上压缩内存放得下。
     */
    private long start(long avail) {
      long u = mem;
      if (avail >= 0) u = Math.max(avail - total / 8 - total / 7 - (line ? 0 : (long) strict * STRICT_MB), Math.max(3584, mem * 2 / 3));
      u = Math.min(mem, Math.min(u, ceil)) / 64 * 64;
      return mem - u < 256 ? mem : u;
    }

    long hold() {
      return mem - use;
    }

    /** 虚拟机真的不够用：空闲的到了要压的线 */
    private static boolean full(MemPlan.Guest g, long want) {
      return g.free < want + 128;
    }

    private void learn(MemPlan.Guest g, long now) {
      if (g == last) return;
      if (last != null && now > lastAt) {
        long ms = now - lastAt;
        thirsty = (g.refault - last.refault) * 1000 >= READ * ms || (g.swapin - last.swapin) * 1000 >= SWAPIN * ms;
      }
      if (g.squeezed > squeezed) {
        if (from < 0) from = now;
        to = now;
        squeezed = g.squeezed;
      }
      last = g;
      lastAt = now;
    }

    /** 最近几秒手机少了多少 */
    private long drop(MemGive.Phone p, long now) {
      while (!seen.isEmpty() && now - seen.peekFirst()[0] > TREND_MS) seen.removeFirst();
      seen.addLast(new long[] {now, p.avail});
      long top = 0;
      for (long[] s : seen) top = Math.max(top, s[1]);
      return top - p.avail;
    }

    /** 看一眼手机和虚拟机。app = App 自己占多少（不知道是 -1），held = 虚拟机一共要走了多少（不知道是 -1），now = 起来以后的毫秒 */
    Size next(MemGive.Phone p, MemPlan.Guest g, long app, long held, long now) {
      learn(g, now);
      if (p.avail < low) {
        low = p.avail;
        lowAt = now;
      }
      boolean was = away;
      if (!p.back) {
        awayAt = -1;
        away = false;
      } else {
        if (awayAt < 0) awayAt = now;
        away = now - awayAt >= AWAY_MS;
      }
      if (held >= 0) {
        long all = held + Math.max(app, 0) + (gpu ? GPU : GPU_SOFT);
        if (all > peak) {
          peak = all;
          peakAt = now;
          peakLine = line ? line(total, away) : 0;
        }
      }
      long m = most(app, away);
      if (was != away || m >= mem || Math.abs(m - ceil) >= 96) ceil = m / 32 * 32;
      long least = Math.min(ceil, least(away)), tight = MemGive.Gate.tight(p), want = want(now);
      boolean urgent = MemPlan.urgent(p), fast = drop(p, now) >= TREND_MB && p.avail < p.total / 3;
      if (!p.back && was) use = Math.max(use, Math.min(Math.min(ceil, front), use + Math.max(0, p.avail - tight)));  // 回来了：手机给得起就马上还它原来的，用到才算数
      if (!away) front = use;
      calm = p.avail >= tight * 3 / 2 + GROW ? calm + 1 : 0;
      long before = use;
      int step = away ? STEP_BACK : STEP;
      if (use > ceil) use = Math.max(ceil, use - step * 2L);
      else if (p.avail < tight || p.low) {
        // 上一次要收的还没收完就先等着：一味往下调，缓过来时要多放好几次
        if (use > least && (urgent || now >= shrinkAt) && g.hold + step >= hold()) use = Math.max(least, use - (urgent ? step * 2L : step));
      } else if (use + STEP <= ceil && now >= growAt) {
        if (p.avail >= p.total / 3 && full(g, want)) use += GROW_FAST;
        else if (calm >= CALM && full(g, want)) {
          use += GROW;
          calm = 0;
        } else if (p.avail >= tight + 400 && thirsty && full(g, want)) use += STEP;
        use = Math.min(use, ceil);
      }
      if (use < before) {
        shrinks++;
        growAt = now + SHRANK_MS;
      } else if (use > before) {
        grows++;
        shrinkAt = now + GREW_MS;
      }
      boolean lag = g.hold + 16 < hold();
      if (!lag || lagAt < 0 || g.hold > lagHold + 16) {
        lagAt = now;
        lagHold = g.hold;
      }
      boolean stuck = lag && now - lagAt >= STUCK_MS;
      boolean roomy = use >= mem && p.avail >= tight * 3 / 2;
      int squeeze = !swap || roomy ? 0 : away ? 128 : urgent || fast || hold() - g.hold > 256 ? 96 : now < BOOT_MS ? 64 : 48;
      // 前台平常一点文件缓存也不丢：v169 那一分钟读回 1.2 GB 就是这样来的
      int floor = away ? MemPlan.base(p) : urgent && lag ? 1024 : stuck ? 1536 : MemPlan.Ask.NO_CACHE;
      return new Size(hold(), squeeze, want, floor, away && urgent || away && stuck ? 0 : stuck || away ? 2 : 4, Math.min(MemPlan.duty(p), away ? 70 : 30));
    }

    /** 留多少空闲的给下一次要用：应用起来时一秒要 80–200 MB，内核一秒看四眼 */
    private long want(long now) {
      return Math.min(use / 5, away ? 256 : now < BOOT_MS ? 768 : 384);
    }

    /** 日志里的一行（{@link LogDigest#CAP} 后面的），都是开机以来的 */
    String say(MemPlan.Guest g, MemGive.Phone p, long held, long app) {
      StringBuilder b = new StringBuilder();
      b.append("给 ").append(mem).append("，先用 ").append(first).append("，现在 ").append(use);
      if (g != null && g.hold >= 0 && Math.abs(g.hold - hold()) > 32) b.append("（实际 ").append(mem - g.hold).append("）");
      b.append("，放 ").append(grows).append(" 次收 ").append(shrinks).append(" 次");
      if (g != null) {
        b.append("；压了 ").append(Math.max(0, g.squeezed));
        if (from >= 0) b.append("（第 ").append(from / 1000).append("–").append(to / 1000).append(" 秒，读回 ").append(Math.max(0, g.swapin)).append("）");
        b.append("，还了 ").append(Math.max(0, g.htaken) + Math.max(0, g.allGiven));
        if (g.hot > 0) b.append("，读回多停 ").append(g.hot).append(" 次");
        if (g.valve > 0) b.append("，快没空闲了先放 ").append(g.valve).append(" 次");
        if (g.yields > 0) b.append("，让触摸 ").append(g.yields).append(" 次");
      }
      if (low != Long.MAX_VALUE) b.append("；手机可用最低 ").append(low).append("（第 ").append(lowAt / 1000).append(" 秒）");
      if (held >= 0) b.append("；合计约 ").append(held + Math.max(app, 0) + (gpu ? GPU : GPU_SOFT)).append("（虚拟机 ").append(held).append(" App ").append(app < 0 ? "?" : app).append("）");
      if (peak > 0) b.append("，最高 ").append(peak).append("（第 ").append(peakAt / 1000).append(" 秒）");
      if (line) b.append("，线 ").append(line(total, p.back));
      if (strict > 0) b.append("，以前被关过让 ").append(strict * STRICT_MB);
      return b.toString();
    }
  }
}
