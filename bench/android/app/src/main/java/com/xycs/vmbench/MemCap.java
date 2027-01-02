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
 * <p>两条线：
 * <ul>
 * <li>一个应用一共能占多少（只在一加、OPPO、realme 上，{@link Lines}）：16 GB 的手机前台 5000、后台 4000 MB，整个应用所有进程的 PSS 加显存。
 *     过了线可能几十秒 App 就被关（o-kill 109；什么时候查的不知道，也有过线几分钟没事的，见 kernel-perf.md 第 11 节），所以这条最要紧：虚拟机最多用多少 = 线 − 余量 − 别的（{@link MemWeigh} 量的）。
 * <li>手机还剩多少（哪种手机都看）：{@link Plan#low}。这条放得很松：手机自己会压缩，v182 在还剩 1888 MB 时就收，收来的又被虚拟机读回去。
 * </ul>
 *
 * <p>v182 真机（一加 13）错在哪，改的时候别再犯：
 * <ul>
 * <li>别的只按「App + 显存 370」算，没算直接映射的系统文件和借用进程，合计推算四千多，其实过了 5000，第 77 秒在前台被关。所以现在量。
 * <li>开机第 1.3 秒就切走了，20 秒就往 2700 收，那时还没到桌面；手机剩得少又往 2432 收。虚拟机安静时也要 3.6 GB 左右，压出去 3063、读回 1464，内核占了一半处理器。
 *     所以后台的线开机头三分钟不看，也不一下收到底：日志里直通的 v181 在后台合计四千六到四千八（推算）连着待了 116 秒没事，写明后台的那种（70）一次也没见过。
 * </ul>
 * 手机宽松、也没有第一条线时，一点也不扣，也不提前压。
 */
final class MemCap {
  /** 设置名：开关（默认开）；连着好好开着几次；正带着它开着 */
  static final String PREF = "memCap", GOOD_PREF = "memCapGood", RUN_PREF = "memCapRun";
  /** 因为占得太多被关过以后，前台、后台的线改成多少 MB；因为手机内存不够被关过几次。v182 的 memCapStrict 是按算错的合计记的，不接着用 */
  static final String LINE_PREF = "memCapLine", LINE_BACK_PREF = "memCapLineBack", TIGHT_PREF = "memCapTight";
  static final String TITLE = "按手机的余量给虚拟机内存", ARG = "um_mem_hold";
  /** 手机内存不够关过一次，给手机多留多少、最多几级；好好开着这么久算一次，连着 GOOD 次退一步 */
  static final int STRICT_MB = 300, STRICT_MAX = 3, GOOD = 2;
  static final long GOOD_MS = 10 * 60_000;
  /** 占得太多被关过一次，线往下挪多少；最多挪到原来的几成 */
  static final int LINE_STEP = 150, LINE_LEAST = 75;
  /** o-kill 后面的数：应用占的内存太多，前台、后台（在后台也见过 109） */
  private static final List<String> TOO_BIG = Arrays.asList("109", "70");

  /**
   * 用户说已经把灵卓加进游戏助手的「游戏管理」（默认关，App 自己看不出来）。加进去以后手机按游戏算：前台不按占多少来关，后台的线 4800
   * （反编译同型号公开系统，没在手机上核对过）。所以前台最多让虚拟机用到 GAME_MB，不再为那条线往回收；开机头两分钟显存、映射的文件最多，正是缺的时候。
   * 不再往上放：一切走就得收回后台的线以下，多给的收不及。带着它还因为占得太多被关，就是没加进去或者说得不对，自动关掉，原来的线不动
   */
  static final String GAME_PREF = "memCapGame";
  static final int GAME_MB = 4096, GAME_BACK = 4800;
  /** 这次开机真的当游戏算的。开关随时能拨、下次开机才生效，被关了要怪的是那次实际用的算法 */
  private static final String GAME_RUN_PREF = "memCapRunGame";

  /** 只有 16 GB 的那一档有依据，别的手机上不显示，也不起作用 */
  static boolean gameFits(boolean limits, long total) {
    return limits && total >= 13_000;
  }

  private static boolean game(SharedPreferences p, boolean limits, long total) {
    return gameFits(limits, total) && p.getBoolean(GAME_PREF, false);
  }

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

  /** 离那条线留多少：还在估的时候；量过以后。手机隔一阵才量一次，又和我们不在同一刻 */
  static final int MARGIN = 350, MARGIN_SURE = 250;

  /** 这家手机按一个应用一共占多少来关的两条线，MB；没有这回事是 null */
  static final class Lines {
    final long front, back;
    /** 后台也因为这个被关过 */
    final boolean backHit;
    /** 已经加进游戏助手 */
    final boolean game;

    Lines(long front, long back, boolean backHit) {
      this(front, back, backHit, false);
    }

    Lines(long front, long back, boolean backHit, boolean game) {
      this.game = game;
      this.front = front;
      this.back = back;
      this.backHit = backHit;
    }

    long of(boolean away) {
      return away ? back : front;
    }
  }

  /** limits = 这家手机会这样关（{@link #limits}） */
  static Lines lines(SharedPreferences p, boolean limits, long total) {
    if (!limits) return null;
    if (game(p, true, total)) return new Lines(line(p, total, false), GAME_BACK, false, true);
    return new Lines(line(p, total, false), line(p, total, true), p.contains(LINE_BACK_PREF));
  }

  private static long line(SharedPreferences p, long total, boolean back) {
    long l = line(total, back);
    return Math.max(l * LINE_LEAST / 100, Math.min(l, p.getInt(back ? LINE_BACK_PREF : LINE_PREF, (int) l)));
  }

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
  static void began(SharedPreferences p, Lines l) {
    p.edit().putBoolean(RUN_PREF, true).putBoolean(GAME_RUN_PREF, l != null && l.game).apply();
  }

  /** 虚拟机停了，App 还在 */
  static void ended(SharedPreferences p) {
    if (p.contains(RUN_PREF)) p.edit().remove(RUN_PREF).remove(GAME_RUN_PREF).apply();
  }

  /** 手机内存不够关过几次 */
  static int strict(SharedPreferences p) {
    return Math.max(0, Math.min(STRICT_MAX, p.getInt(TIGHT_PREF, 0)));
  }

  /**
   * App 刚起来，上次开着虚拟机时没了。带着它还是因为内存被关，下次就多让一步，返回让了没有：
   * 占得太多的把线往下挪（挪到被关以前量到的合计再往下 {@link #LINE_STEP}，至少也挪这么多）；手机内存不够的给手机多留一点。
   * last = 黑匣子，没有是 null
   */
  static boolean killed(SharedPreferences p, AppExit x, MemBox.Last last, boolean limits, long total) {
    boolean run = p.getBoolean(RUN_PREF, false), game = p.getBoolean(GAME_RUN_PREF, false);
    ended(p);
    if (!run || x == null) return false;
    SharedPreferences.Editor ed = p.edit().remove(GOOD_PREF);
    if (limits && tooBig(x.raw)) {
      if (game) {  // 换了一种算法，以前记的线不该跟着变
        ed.putBoolean(GAME_PREF, false).apply();
        return true;
      }
      boolean back = last != null ? last.back : x.raw.importance > 100;
      long now = line(p, total, back), l = last != null && last.top > 0 ? Math.min(now, last.top) : now;
      ed.putInt(back ? LINE_BACK_PREF : LINE_PREF, (int) Math.max(line(total, back) * LINE_LEAST / 100, l - LINE_STEP));
    } else if (x.kind == AppExit.Kind.MEMORY || tooBig(x.raw)) {
      ed.putInt(TIGHT_PREF, Math.min(STRICT_MAX, strict(p) + 1));
    } else {
      return false;
    }
    ed.apply();
    return true;
  }

  /** 这次已经好好开着 {@link #GOOD_MS} 了 */
  static void good(SharedPreferences p, long total) {
    if (!p.contains(TIGHT_PREF) && !p.contains(LINE_PREF) && !p.contains(LINE_BACK_PREF)) return;
    int n = p.getInt(GOOD_PREF, 0) + 1;
    if (n < GOOD) {
      p.edit().putInt(GOOD_PREF, n).apply();
      return;
    }
    SharedPreferences.Editor ed = p.edit().remove(GOOD_PREF);
    if (strict(p) > 1) ed.putInt(TIGHT_PREF, strict(p) - 1);
    else ed.remove(TIGHT_PREF);
    if (!p.getBoolean(GAME_RUN_PREF, false)) for (boolean back : new boolean[] {false, true}) {  // 当游戏算的时候没试过这两条线，不拿来放宽
      String k = back ? LINE_BACK_PREF : LINE_PREF;
      if (!p.contains(k)) continue;
      long l = line(p, total, back) + LINE_STEP;
      if (l >= line(total, back)) ed.remove(k);
      else ed.putInt(k, (int) l);
    }
    ed.apply();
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
    /** 每次收、放多少 MB。前台小：打洞要占着手机内核里这块内存的锁 */
    static final int STEP = 64, LINE_STEP = 192, AWAY_STEP = 128, AWAY_FAST = 256, GROW = 128, GROW_WANT = 256, GROW_FAST = 512;
    /** 手机剩得少时多久收一次，收一次看一阵；收了两次手机也没多出来，就歇这么久：要内存的不是我们 */
    static final long LOW_MS = 20_000, URGENT_MS = 6_000, USELESS_MS = 120_000;
    static final int LOW_LOOKS = 3, USEFUL = 32;
    /** 放过以后这么久不收，收过以后这么久不放：不来回倒 */
    static final long GREW_MS = 10_000, SHRANK_MS = 20_000;
    /** 连着几眼都宽松才放 */
    static final int CALM = 3;
    /**
     * 切到后台先不收：看一眼通知、回个消息就回来了；开机头 BOOT_MS 也不收，那时收来的马上读回去。后台因为占得太多被关过的不等。以后每隔 AWAY_GAP 收一次。
     * 在后台待到 AWAY_LONG_MS，安静下来了，才真的收到线以下（{@link #lineLeast}）
     */
    static final long AWAY_MS = 60_000, AWAY_HIT_MS = 15_000, AWAY_LONG_MS = 300_000, AWAY_GAP = 4_000;
    /** 开机头这么久：应用一个接一个起来，多留一点空闲 */
    static final long BOOT_MS = 180_000;
    /** 该收的这么久没动静：换小一点的洞，也许丢一点文件缓存；再久就先认现在这么大，歇一会儿再要。不然它为了凑数一直压，压了又读回 */
    static final long STUCK_MS = 10_000, GIVE_UP_MS = 30_000;
    /** 每秒读回这么多 MB 就是虚拟机真的缺：文件、压缩内存；多到 HOT 就别再压了 */
    static final int READ = 3, SWAPIN = 2, HOT = 8;
    /** 手机 TREND_MS 里少了这么多就快一点压 */
    static final long TREND_MS = 10_000, TREND_MB = 600;
    /** 手机说过我们占得太多：马上收多少，紧着收多久；没说多了多少时就当我们少算了这么多 */
    static final int WARN_STEP = 384, WARN_BIAS = 150;
    static final long WARN_MS = 60_000;

    final long mem, total;
    final int strict;
    final Lines lines;
    private final boolean gpu, swap;
    /** 现在让虚拟机用多少 MB；开头让用多少 */
    long use;
    final long first;
    private long awayAt = -1, calm, growAt, shrinkAt, front, lagAt = -1, lagHold, restUntil, warnAt = -1, bias, lowNext;
    private int lows, useless;
    private long lowAvail = -1;
    private boolean away, awayLong, returning, warnNow;
    /** 当游戏算着，手机却在前台说占得太多：多半没真加进去，这次开机前台改回按线守 */
    private boolean notGame;
    /** 到桌面了（{@link MemFlow.Io#desktop}） */
    boolean desktop;
    private MemPlan.Guest last;
    private long lastAt;
    private boolean thirsty, hot, reading;
    private final ArrayDeque<long[]> seen = new ArrayDeque<>();

    /** 摘要里用：手机可用最低多少、什么时候；我们一共占到过多少、什么时候；收、放了几次；什么时候开始压、最后一次 */
    long low = Long.MAX_VALUE, lowAt, peak, peakAt, shrinks, grows, from = -1, to;
    /** 合计现在多少（不知道是 -1）；最后一次收、放是因为什么 */
    long all = -1;
    String why = "";
    private long squeezed;

    /**
     * mem = 设置里给的，avail = 手机现在可用（不知道是 -1），lines = 这家手机按应用一共占多少来关，没有是 null，swap = 虚拟机有压缩内存，
     * own = 用户在附加内核参数里自己写了开头扣多少，没写是 -1
     */
    Plan(long mem, long total, long avail, Lines lines, boolean gpu, boolean swap, int strict, long own) {
      this.mem = mem;
      this.total = total;
      this.lines = lines;
      this.gpu = gpu;
      this.swap = swap;
      this.strict = strict;
      use = own >= 0 ? Math.max(mem / 4, mem - own) : start(avail);
      first = front = use;
    }

    /** 整个应用一共不超过那条线时，虚拟机最多用多少；没有那条线就是 mem */
    private long most(MemWeigh.Rest r, long stacks, boolean back, long now) {
      if (lines == null) return mem;
      // 开机头几分钟 App、显存、映射的文件都还在涨：量到的少也先按估的留着，给出去的那时收不回来（重放里见过）
      long other = now < BOOT_MS ? Math.max(r.mb, MemWeigh.rest(null, -1, -1, gpu).mb) : r.mb;
      long m = lines.of(back) - (r.sure ? MARGIN_SURE : MARGIN) - other - bias - stacks;
      return Math.min(mem, Math.max(m / 32 * 32, lineLeast(back, now)));
    }

    /**
     * 为了那条线最少也留这么多：再少厂商系统就转不动了（v182 真机 2.4–2.7 GB 时一直来回读）。后台先只收到线的四分之三（16 GB 的手机 3000），
     * 别的约 900，合计就在 4000 上下；待久了、被关过、手机说话了，才往 2304 去。当游戏算的后台也是 3000：刚切走时别的有 1500，
     * 跟着 4800 抬到 3600 的话合计 5100，要过着线待满五分钟
     */
    private long lineLeast(boolean back, long now) {
      boolean hard = warned(now) || lines.backHit || awayLong;
      return Math.min(mem, Math.max(VmStore.MIN_MEM_MB, !back ? byGame() ? GAME_MB : 2816 : hard ? 2304 : Math.max(2304, (lines.game ? line(total, true) : lines.back) * 3 / 4 / 32 * 32)));
    }

    /** 前台现在不按占多少守 */
    private boolean byGame() {
      return lines != null && lines.game && !notGame;
    }

    /** 手机剩得少时，最少也留这么多。再往下收，换来的都是读回来的 */
    private long least(boolean back, boolean urgent) {
      return Math.min(mem, Math.max(VmStore.MIN_MEM_MB, back ? Math.min(urgent ? 2816 : 3072, mem * 2 / 3) : Math.min(3584, mem * 3 / 4)));
    }

    /**
     * 开头：手机可用的减去别的要花的（渲染器、宿主页表、几千条线程的栈，日志里 60 秒时约 1.9 GB，按手机内存的 1/8），再给手机留 1/7。
     * 不按它压到太低：v160、v169 给 4608 MB 都能开到桌面，3.5 GB 加上压缩内存放得下。
     */
    private long start(long avail) {
      long u = mem;
      if (avail >= 0) u = Math.max(avail - total / 8 - total / 7 - (long) strict * STRICT_MB, Math.max(3584, mem * 2 / 3));
      u = Math.min(mem, Math.min(u, most(MemWeigh.rest(null, -1, -1, gpu), 0, false, 0))) / 64 * 64;
      return mem - u < 256 ? mem : u;
    }

    long hold() {
      return mem - use;
    }

    /** 手机剩到这里才往回收：前台约 940 MB，后台约 1420（手机正是挑后台的杀：v160 剩 1069 时切到后台就没了），被内存不够关过的再高一点 */
    private long low(boolean back) {
      return (back ? total * 3 / 32 : total / 16) + (long) strict * STRICT_MB;
    }

    private boolean urgent(MemGive.Phone p) {
      return p.low || p.avail < total / 21;
    }

    /** 虚拟机真的不够用：空闲的到了要压的线 */
    private static boolean full(MemPlan.Guest g, long want) {
      return g.free < want + 128;
    }

    private void learn(MemPlan.Guest g, long now) {
      if (g == last) return;
      if (last != null && now > lastAt) {
        long ms = now - lastAt, in = (g.swapin - last.swapin) * 1000;
        thirsty = (g.refault - last.refault) * 1000 >= READ * ms || in >= SWAPIN * ms;
        hot = in >= HOT * ms;
        reading = (g.refault - last.refault) * 1000 >= READ * ms && in < SWAPIN * ms;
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

    /** 手机说我们占得太多，几秒以后再量一次，还多就关。pss = 它量到的 MB，没说是 -1。返回我们少算了多少 */
    long warn(long pss, long now) {
      long more = pss > 0 && all > 0 ? pss - all : WARN_BIAS;
      if (more > 0) bias = Math.min(1500, bias + more);
      warnAt = now;
      if (awayAt < 0) notGame = true;
      warnNow = true;
      return more;
    }

    boolean warned(long now) {
      return warnAt >= 0 && now - warnAt < WARN_MS;
    }

    /** 离那条线不到 300 MB，或者已经过了 */
    boolean near() {
      return lines != null && all > lines.of(away) - 300;
    }

    /**
     * 里面再用 need MB（编译），合计会不会过要守的那条（16 GB 的手机前台 4750）。虚拟机已经拿着的内存在它自己里面倒腾，合计不变；
     * 只有它还没要过的、又让它用的那一截（use − held）会让合计变大。already = 已经在用了：宽一点，用掉一半的余量才算，不在线上一停一开
     */
    boolean fits(long need, long held, boolean already) {
      if (lines == null || all < 0 || held < 0 || !away && byGame()) return true;  // 当游戏算的前台没有线，虚拟机也已经有上限
      long more = Math.min(need, Math.max(0, use - held));
      return all + more <= lines.of(away) - (already ? MARGIN_SURE / 2 : more > 0 ? MARGIN_SURE : MARGIN_SURE - STEP);
    }

    private void to(long u, String because, long now) {
      if (u == use) return;
      if (u < use) {
        shrinks++;
        growAt = now + SHRANK_MS;
      } else {
        grows++;
        shrinkAt = now + GREW_MS;
      }
      use = u;
      why = because;
    }

    /** 看一眼手机和虚拟机。r = 虚拟机内存以外的有多少，held = 虚拟机一共要走了多少（不知道是 -1），now = 起来以后的毫秒 */
    Size next(MemGive.Phone p, MemPlan.Guest g, MemWeigh.Rest r, long held, long now) {
      learn(g, now);
      if (p.avail < low) {
        low = p.avail;
        lowAt = now;
      }
      boolean was = away;
      if (!p.back) {
        awayAt = -1;
        away = awayLong = false;
      } else {
        if (awayAt < 0) awayAt = now;
        boolean hit = lines != null && (lines.backHit || lines.game);  // 当游戏算的前台用得多，一切走就得收
        away = warned(now) || now - awayAt >= (hit ? AWAY_HIT_MS : AWAY_MS) && (hit || now >= BOOT_MS);
        awayLong = now - awayAt >= AWAY_LONG_MS;
      }
      all = held < 0 ? -1 : held + r.mb + bias;
      if (all > peak) {
        peak = all;
        peakAt = now;
      }
      // 线程的栈也是虚拟机要走的，不在它的大小里
      long stacks = held < 0 ? 0 : Math.max(0, held - (mem - g.hold)), ceil = most(r, stacks, away, now), want = want(now);
      boolean warned = warned(now), urgent = urgent(p), fast = drop(p, now) >= TREND_MB && p.avail < total / 3;
      // 合计真的过了要守的那条：得马上见效。只是「让它用的」比线高、它还没用到的，往下要就行，不用逼着压
      // 虚拟机已经留到最少（ceil 被 lineLeast 托住）的时候比的是那时的合计：不然一直算过线，一直使劲压、丢缓存，一点也收不下来
      boolean over = lines != null && (warned || all > Math.max(lines.of(away) - (r.sure ? MARGIN_SURE : MARGIN), ceil + stacks + r.mb + bias) + STEP);
      long lowLine = low(p.back);
      lows = p.avail < lowLine || p.low ? lows + 1 : 0;
      calm = p.avail >= lowLine * 2 + GROW ? calm + 1 : 0;
      if (away || p.avail < lowLine || use >= Math.min(front, ceil)) returning = false;
      else if (was) returning = true;
      if (!away && !returning && !was) front = use;
      if (warnNow) {
        warnNow = false;
        to(Math.max(Math.min(lineLeast(p.back, now), use), Math.min(use, mem - g.hold) - WARN_STEP), "手机说占得太多", now);
      } else if (use > ceil) {
        // 后台：一次多一点、隔一会儿一次，给它时间先压冷的
        if (!away || over && warned || now >= shrinkAt) {
          to(Math.max(ceil, use - (!away ? LINE_STEP : warned || lines.backHit || lines.game ? AWAY_FAST : AWAY_STEP)), away ? "后台的线" : "合计的线", now);
          if (away) shrinkAt = now + AWAY_GAP;
        }
      } else if (returning && !urgent) {  // 回来了：马上还它原来的，用到才算数
        to(Math.min(Math.min(front, ceil), use + GROW_FAST), "回到前台", now);
      } else if (lows >= LOW_LOOKS || urgent) {
        low(p, g, now, urgent);
      } else if (use + STEP <= ceil && now >= growAt && full(g, want)) {
        long n = p.avail >= total / 3 ? GROW_FAST : hot || thirsty && p.avail >= lowLine + 600 ? GROW_WANT : calm >= CALM ? GROW : 0;
        if (away && !hot) n = 0;  // 后台没人看：慢一点就慢一点
        if (n > 0) {
          calm = 0;
          to(Math.min(ceil, use + n), n == GROW_WANT ? "读回多" : "手机有余量", now);
        }
      }
      boolean lag = g.hold + 16 < hold();
      if (!lag || lagAt < 0 || g.hold > lagHold + 16) {
        lagAt = now;
        lagHold = g.hold;
      }
      boolean stuck = lag && now - lagAt >= STUCK_MS;
      if (lag && !over && now - lagAt >= GIVE_UP_MS) {
        restUntil = now + GIVE_UP_MS;
        lagAt = now;
      }
      boolean rest = lag && !over && now < restUntil;
      boolean roomy = use >= mem && p.avail >= MemGive.Gate.tight(p) * 3 / 2;
      // 被线卡住、又在读文件：压得不够快，只好丢文件（一页贵十倍）。压了的又读回来（hot）才是压多了。
      // 收不动在歇的时候（rest）也照压：要留的空闲还是要的，不然全靠丢文件，重放里多读了三倍
      boolean behind = reading || now < BOOT_MS && lines != null && use >= ceil;
      int squeeze = !swap || roomy ? 0 : over ? 160 : hot ? 16 : away || urgent || fast || behind ? 96 : now < BOOT_MS ? 64 : 32;
      // 前台平常一点文件缓存也不丢：丢了再读回来比压缩贵十倍
      int floor = warned ? 512 : over && all > (lines == null ? 0 : lines.of(away)) ? 768 : over ? 1152 : away ? MemPlan.base(p) : urgent && lag ? 1024 : stuck && !rest ? 1536 : MemPlan.Ask.NO_CACHE;
      return new Size(rest ? Math.min(hold(), g.hold) : hold(), squeeze, warned ? 96 : want, floor, warned || over && stuck || away && urgent ? 0 : over || stuck || away ? 2 : 4,
          warned ? 90 : over ? 60 : Math.min(MemPlan.duty(p), away ? 70 : 30));
    }

    /** 手机剩得少：收一点，看看有没有用 */
    private void low(MemGive.Phone p, MemPlan.Guest g, long now, boolean urgent) {
      int step = urgent ? LINE_STEP : GROW;
      // 上一次要收的还没收完就先等着
      if (use <= least(p.back, urgent) || now < Math.max(shrinkAt, lowNext) || g.hold + step < hold()) return;
      useless = lowAvail >= 0 && p.avail < lowAvail + USEFUL ? useless + 1 : 0;
      lowAvail = p.avail;
      if (useless >= 2 && !urgent) {
        useless = 0;
        lowAvail = -1;
        lowNext = now + USELESS_MS;
        return;
      }
      to(Math.max(least(p.back, urgent), use - step), "手机剩得少", now);
      lowNext = now + (urgent ? URGENT_MS : LOW_MS);
    }

    /** 留多少空闲的给下一次要用：应用起来时一秒要 80–200 MB，内核一秒看四眼。v182 开机时留 768，等于又少了四百 */
    private long want(long now) {
      return Math.min(use / 8, away ? 160 : now < BOOT_MS ? 384 : 256);
    }

    /** 在后台、虚拟机缺得厉害或者收不动：请它关掉自己后台的应用，比压了又读回来划算 */
    boolean thin(long now) {
      return away && desktop && lines != null && (hot || lagAt >= 0 && last != null && last.hold + 16 < hold() && now - lagAt >= STUCK_MS);
    }

    /** 日志里的一行（{@link LogDigest#CAP} 后面的），都是开机以来的 */
    String say(MemPlan.Guest g, MemGive.Phone p, MemWeigh.Rest r, long held) {
      StringBuilder b = new StringBuilder();
      b.append("给 ").append(mem).append("，先用 ").append(first).append("，现在 ").append(use);
      if (g != null && g.hold >= 0 && Math.abs(g.hold - hold()) > 32) b.append("（实际 ").append(mem - g.hold).append("）");
      b.append("，放 ").append(grows).append(" 次收 ").append(shrinks).append(" 次");
      if (!why.isEmpty()) b.append("（最近：").append(why).append("）");
      if (all >= 0) b.append("；合计约 ").append(all).append("（虚拟机 ").append(held).append(" ").append(r.text()).append(bias > 0 ? "，少算过 " + bias : "").append("）");
      if (peak > 0) b.append("，最高 ").append(peak).append("（第 ").append(peakAt / 1000).append(" 秒）");
      if (lines != null) b.append("，线 ").append(lines.of(p.back)).append(lines.of(p.back) < line(total, p.back) ? "（被关过，往下挪了）" : "").append(lines.game ? "，已加入游戏助手" : "");
      if (low != Long.MAX_VALUE) b.append("；手机可用最低 ").append(low).append("（第 ").append(lowAt / 1000).append(" 秒）");
      if (g != null) {
        long out = Math.max(Math.max(0, g.squeezed), g.swapout);
        b.append("；压出 ").append(out).append("（自己压 ").append(Math.max(0, g.squeezed));
        if (from >= 0) b.append("，第 ").append(from / 1000).append("–").append(to / 1000).append(" 秒");
        b.append("）读回 ").append(Math.max(0, g.swapin)).append("，还了 ").append(Math.max(0, g.htaken) + Math.max(0, g.allGiven));
        if (g.hot > 0) b.append("，读回多停 ").append(g.hot).append(" 次");
        if (g.valve > 0) b.append("，快没空闲了先放 ").append(g.valve).append(" 次");
        if (g.yields > 0) b.append("，让触摸 ").append(g.yields).append(" 次");
      }
      if (strict > 0) b.append("；手机内存不够关过，多留 ").append(strict * STRICT_MB);
      return b.toString();
    }

    /** 黑匣子里的一行 */
    String box(MemPlan.Guest g, MemGive.Phone p, MemWeigh.Rest r, long held, long swapFree) {
      return (p.back ? "后台" : "前台") + " 合计 " + all + " = 虚拟机 " + held + " + " + r.text() + (bias > 0 ? "，少算过 " + bias : "") + "；线 " + (lines == null ? "没有" : lines.of(p.back)) + "；让用 " + use
          + "（实际 " + (g == null || g.hold < 0 ? "?" : mem - g.hold) + "）" + (why.isEmpty() ? "" : "，最近：" + why) + "；手机可用 " + p.avail + " 交换区剩 " + swapFree;
    }
  }
}
