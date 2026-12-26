package com.xycs.vmbench;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 虚拟机该占手机多少内存（{@link MemFlow} 用，内核补丁「um_mem_flow」）：只算数，不碰系统，单元测试里能整段重放。
 *
 * <p>一个想法：手机缺多少，就向虚拟机要多少，先要空闲的，再要没人映射的干净文件缓存，缓存给虚拟机留一条底线；手机不缺就一点也不要。
 *
 * <p>数字从哪来（「日志」= v157–v160 一加 13 真机，共 15107 MB）：
 * <ul>
 * <li>6 GB 都是什么：给 8192 MB 那次（v157）开机 122 秒，虚拟机里空闲 1394、文件缓存 5844、别的一共约 780 MB（系统服务刚重启过）；
 *     给 4608 MB 那次（v159）47–57 秒空闲 7–12、文件缓存 2435–2541，别的约 1900 MB。所以真正在用的是 1.9 GB 左右，多给的都变成了文件缓存。
 * <li>长得多快：v157 头 60 秒占到 5303 MB，v159 是 4596 MB，也就是每秒 77–88 MB。还得比这快才拦得住。
 * <li>手机什么时候开始难受：v159 在可用降到 2829 MB 以前，交换区已经用掉 2 GB；v160 在 1069 MB 时用掉 4.6 GB，切到后台就被杀。
 *     所以在 {@link MemGive.Gate#relaxed} 那条线（{@link #goal} 前台 2832 MB）就动手，不等到「紧张」（1888）；光看可用也不够，还看交换区（{@link #squeezed}）。
 * <li>给多少合适：在用的 1.9 GB，加上映射着的和常读的文件缓存约 1–1.5 GB，再留一个大应用的 1 GB，约 4–4.5 GB，和现在「自动」给 15 GB 手机的 4.5 GB 一样，
 *     所以「自动」不改。给多了也不要紧：手机缺内存时多出来的都要还。
 * </ul>
 */
final class MemPlan {
  /** 手机这一刻，MB。swapFree 不知道是 -1 */
  static final class Host {
    final MemGive.Phone p;
    final long swapFree;

    Host(MemGive.Phone p, long swapFree) {
      this.p = p;
      this.swapFree = swapFree;
    }
  }

  /** 虚拟机的内核答的一行，MB（ms 是毫秒，up 是秒）。名字和 um_mem_flow.c 的 flow_answer 一样，check-memflow.sh 会对 */
  static final class Guest {
    static final String KEYS = "seq up busy ram free file mapped cache dirty zcache anon shmem slab kern backed bfree refault given dropped ms steps allgiven alldropped allms end";
    long seq, up, ram, free, file, mapped, cache, dirty, zcache, anon, shmem, slab, kern, backed, bfree, refault, given, dropped, ms, allGiven, allDropped, allMs;
    boolean busy;
    String why = "";

    /** 没写完的、不认识的是 null */
    static Guest parse(String line) {
      if (line == null || !line.startsWith("v1 ")) return null;
      Guest g = new Guest();
      g.seq = num(line, "seq");
      if (g.seq <= 0 || num(line, "end") != g.seq) return null;
      g.up = num(line, "up");
      g.busy = num(line, "busy") == 1;
      g.ram = num(line, "ram");
      g.free = num(line, "free");
      g.file = num(line, "file");
      g.mapped = num(line, "mapped");
      g.cache = num(line, "cache");
      g.dirty = num(line, "dirty");
      g.zcache = num(line, "zcache");
      g.anon = num(line, "anon");
      g.shmem = num(line, "shmem");
      g.slab = num(line, "slab");
      g.kern = num(line, "kern");
      g.backed = num(line, "backed");
      g.bfree = num(line, "bfree");
      g.refault = num(line, "refault");
      g.given = num(line, "given");
      g.dropped = num(line, "dropped");
      g.ms = num(line, "ms");
      g.allGiven = num(line, "allgiven");
      g.allDropped = num(line, "alldropped");
      g.allMs = num(line, "allms");
      Matcher m = Pattern.compile(" why=(\\w+)").matcher(line);
      if (m.find()) g.why = m.group(1);
      return g;
    }

    private static long num(String l, String k) {
      Matcher m = Pattern.compile(" " + k + "=(\\d{1,18})(?!\\d)").matcher(l);
      return m.find() ? Long.parseLong(m.group(1)) : -1;
    }
  }

  /** 向虚拟机要一次。floor = 文件缓存里没人映射的至少留多少；NO_CACHE = 一点也不丢 */
  static final class Ask {
    static final int NO_CACHE = 1 << 20;
    final int give, keep, floor, order, duty;
    final String why;

    Ask(long give, int keep, int floor, int order, int duty, String why) {
      this.give = (int) give;
      this.keep = keep;
      this.floor = floor;
      this.order = order;
      this.duty = duty;
      this.why = why;
    }

    /** 写给内核的一行 */
    static String line(long seq, Ask a) {
      return String.format(Locale.ROOT, "v1 seq=%d give=%d keep=%d floor=%d order=%d duty=%d end=%d\n", seq, a == null ? 0 : a.give, a == null ? 256 : a.keep,
          a == null ? NO_CACHE : a.floor, a == null ? 4 : a.order, a == null ? 10 : a.duty, seq);
    }
  }

  /** 后台时手机至少该剩这么多：总数的 1/4（3776 MB）。看不见画面，还多一点没有代价，而手机正是挑后台的杀 */
  static long goal(MemGive.Phone p) {
    long g = MemGive.Gate.tight(p) * 3 / 2;
    return p.back ? Math.max(g, p.total / 4) : g;
  }

  /** 给虚拟机留多少手机已经给过、现在空着的内存（MB）。不留也行，只是下次用时每页要手机现给，约 2.35 微秒（手机上测过），256 MB 约 0.15 秒 */
  static int keep(MemGive.Phone p) {
    return p.back ? 128 : 256;
  }

  /** 干活最多占多少时间（%）。打洞要占着手机内核里这块内存的锁，前台时别的核要映射页就得等；后台没人看，快一点 */
  static int duty(MemGive.Phone p) {
    boolean urgent = urgent(p);
    if (p.back) return urgent ? 70 : 50;
    return urgent ? 40 : p.avail < MemGive.Gate.tight(p) ? 30 : 15;
  }

  static boolean urgent(MemGive.Phone p) {
    return p.low || p.avail < MemGive.Gate.urgent(p);
  }

  /**
   * 没人映射的文件缓存至少留多少（MB）。开机时读过的库和字体一会儿还要读，留 1 GB；到桌面以后 512 MB，后台 256 MB，后台又很紧张 128 MB。
   * 这几个是起点，不是量出来的：留少了会读回来（{@link #learn}），底线自己升上去。
   */
  static int base(MemGive.Phone p, boolean desktop) {
    if (p.back) return urgent(p) ? 128 : 256;
    return desktop ? 512 : urgent(p) ? 512 : 1024;
  }

  // ---- 丢掉缓存划不划算 ----

  /**
   * 一页 4 KB 的代价，微秒 CPU，都是估计，不是手机上量的：OUT = 手机把它压进 zram（从一百多个进程里撤掉映射、压缩）；IN = 用到时手机把它解回来；
   * BACK = 虚拟机丢掉以后再读一次：EROFS 解压约 2、按 128 KB 一次从文件里读约 8–15、向手机要新的一页 2.35，加上记账。
   */
  static final int OUT = 10, IN = 8, BACK = 25;

  /**
   * 丢 dropped 里又读回来 back，划不划算。手机缺内存时，不丢的那页手机也要压：代价 OUT + r × IN；丢掉的代价 r × BACK（r = 读回来的比例）。
   * 所以 r 大过 OUT / (BACK − IN) = 59% 就不值得。手机不缺时不丢的代价是 0，丢多少都不值得，所以那时根本不要（{@link #next}）。
   */
  static boolean worth(long dropped, long back) {
    return back * (BACK - IN) <= dropped * OUT;
  }

  /** 看最近这么久里丢的和读回来的；丢得太少不下结论 */
  static final long LEARN_MS = 60_000, LEARN_MB = 128;
  /**
   * 底线一次最多升 EXTRA_STEP，一共最多升 EXTRA_MAX（再多就等于不丢了）。同几页丢了读、读了丢会数好几遍，所以读回来的总数只说明「不够」，
   * 不说明差多少：照着它升，一次就到顶，手机最缺的时候反而不还了（重放里见过）。
   */
  static final int EXTRA_STEP = 512, EXTRA_MAX = 2048;

  /** 底线因为读回来的太多而升高了多少 */
  int extra;
  /** 这之前不再丢缓存（空闲的照还） */
  private long hold;
  private int holds;
  /** {什么时候, 这次丢了, 到那时一共读回来} */
  private final ArrayDeque<long[]> drops = new ArrayDeque<>();
  private long relearn;

  /** 每次有新的回答时：量一量读回来多少，升、降底线 */
  private void learn(Guest g, long dropped, long now) {
    settle(now);
    if (dropped > 0) drops.addLast(new long[] {now, dropped, g.refault});
    while (!drops.isEmpty() && now - drops.peekFirst()[0] > LEARN_MS) drops.removeFirst();
    if (drops.isEmpty()) return;
    long d = 0;
    for (long[] x : drops) d += x[1];
    long back = g.refault - drops.peekFirst()[2];
    if (d < LEARN_MB || worth(d, back)) return;
    extra = (int) Math.min(EXTRA_MAX, extra + Math.max(LEARN_MB, Math.min(EXTRA_STEP, back)));
    hold = now + (20_000L << Math.min(holds++, 3));
    relearn = now;
    drops.clear();
  }

  /** 一分钟没再出事，底线慢慢降回去 */
  private void settle(long now) {
    if (extra == 0 || now - relearn < LEARN_MS) return;
    extra = Math.max(0, extra - 64);
    if (extra == 0) holds = 0;
    relearn = now;
  }

  // ---- 要不要、要多少 ----

  /** 手机最近 SWAP_MS 里往交换区压了多少 MB */
  static final long SWAP_MS = 10_000;
  private final ArrayDeque<long[]> swaps = new ArrayDeque<>();

  /**
   * 手机压掉 1 MB，就是差了 1 MB：可用的数字还好看，也算缺。只在手机剩得不多时看（{@link MemGive.Gate#near}），不然压的多半是别的 App 早就不用的。
   */
  private long squeezed(Host h, long now) {
    if (h.swapFree < 0) return 0;
    while (!swaps.isEmpty() && now - swaps.peekFirst()[0] > SWAP_MS) swaps.removeFirst();
    swaps.addLast(new long[] {now, h.swapFree});
    long top = 0;
    for (long[] s : swaps) top = Math.max(top, s[1]);
    return MemGive.Gate.near(h.p) && top - h.swapFree >= 128 ? top - h.swapFree : 0;
  }

  /** 一次要的上限：前台、后台。做不完的下次再要，中间手机变了好改主意 */
  static final int MOST = 512, MOST_BACK = 1024, LEAST = 64;
  /** 还回来的不到 LEAST：没什么可还的，隔 10 秒再问，每次翻倍，最多 160 秒；其间虚拟机里又多出 GROWN 来就不等了（开机时文件缓存每秒长 80 MB） */
  static final long DRY_MS = 10_000, GROWN = 128;
  /** 上一次的回答这么久还没来：算了，重新要 */
  static final long LOST_MS = 30_000;

  private Ask last;
  private long lastAt, dryUntil, dryHad;
  private int dry, order = 4, level = -1;
  long lack, squeezed;

  /** 从轻到重：不缺、缺、紧张、很紧张；后台再加 4 */
  private static int level(MemGive.Phone p, long lack) {
    return (lack <= 0 ? 0 : urgent(p) ? 3 : p.avail < MemGive.Gate.tight(p) ? 2 : 1) + (p.back ? 4 : 0);
  }

  /** 这次要不要向虚拟机要；null = 不要。g 是最近的一次回答，null = 还没有；fresh = 它是上一次要的结果（{@link #heard} 过了） */
  Ask next(Host h, Guest g, boolean desktop, long now) {
    MemGive.Phone p = h.p;
    squeezed = squeezed(h, now);
    lack = Math.max(goal(p) - p.avail, squeezed);
    int l = level(p, lack);
    boolean worse = (l & 3) > (level & 3) || level >= 0 && l > level;
    if (l != level) {  // 情况变了，以前「没什么可还的」不算数
      if (worse || (l & 3) == 0) {
        dry = 0;
        dryUntil = 0;
      }
      level = l;
    }
    if (last != null && !worse && now - lastAt < LOST_MS) return null;  // 上一次的还没做完
    if (g == null || now < dryUntil && g.cache + g.bfree - dryHad < GROWN) return null;
    int keep = keep(p);
    if (lack <= 0) {  // 不缺：离得不远时顺手把空闲的还了，缓存不动；宽松就什么也不做
      order = 4;
      long spare = g.bfree - keep;
      return MemGive.Gate.near(p) && spare >= 128 ? sent(new Ask(Math.min(spare, MOST), keep, Ask.NO_CACHE, 4, 10, "顺手还空闲的"), now) : null;
    }
    // 很紧张又在后台：App 都要没了，读回来慢一点不算什么
    boolean must = p.back && urgent(p);
    int floor = now < hold && !must ? Ask.NO_CACHE : base(p, desktop) + (must ? 0 : extra);
    long most = p.back ? MOST_BACK : MOST;
    return sent(new Ask(Math.max(LEAST, Math.min(lack, most)), keep, floor, order, duty(p),
        squeezed >= lack ? "手机在压缩内存" : urgent(p) ? "手机很紧张" : p.back ? "在后台" : "手机不宽裕"), now);
  }

  private Ask sent(Ask a, long now) {
    last = a;
    lastAt = now;
    return a;
  }

  /** 虚拟机答了。done = 上一次要的做完了 */
  void heard(Guest g, boolean done, long now) {
    learn(g, done ? g.dropped : 0, now);
    if (!done) return;
    Ask a = last;
    last = null;
    if (a == null || a.floor == Ask.NO_CACHE && lack <= 0) return;
    if (g.given >= LEAST || g.given >= a.give) {
      dry = 0;
      return;
    }
    // 空闲的还有不少却还不掉：碎成了小块。换小的再试，一页一个洞，慢，所以平时不用
    if (g.bfree - a.keep >= 128 && order > 0) {
      order -= 2;
      return;
    }
    dryUntil = now + (DRY_MS << Math.min(dry++, 4));
    dryHad = g.cache + g.bfree;
  }

  // ---- 真的没有了：请虚拟机里的安卓关掉后台应用 ----

  /** 隔这么久才再来一次 */
  static final long TRIM_MS = 5 * 60_000;
  private long badSince = -1, trimmed = Long.MIN_VALUE / 2;

  /**
   * 手机很紧张、在后台、虚拟机里没什么可还的了，而且这样过了 10 秒：让虚拟机关掉它后台的应用，好过整台被杀。前台从来不做。
   */
  boolean trim(Host h, boolean desktop, long now) {
    if (!desktop || !h.p.back || !urgent(h.p) || dry == 0) badSince = -1;
    else if (badSince < 0) badSince = now;
    if (badSince < 0 || now - badSince < 10_000 || now - trimmed < TRIM_MS) return false;
    trimmed = now;
    dryUntil = 0;  // 关掉的应用腾出来的马上还
    return true;
  }

  /** 日志里的一行（{@link LogDigest#FLOW} 后面的）。secs = 这一段多久，gave、dropped、ms 是这一段里合起来的，back = 读回来的 */
  static String say(Host h, Guest g, long held, long secs, long gave, long dropped, long ms, long back, int extra) {
    StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "手机可用 %d 交换区剩 %s%s；", h.p.avail, h.swapFree < 0 ? "?" : h.swapFree, h.p.back ? " 后台" : ""));
    if (g == null) return b.append("虚拟机占 ").append(held < 0 ? "?" : held).append("，还没回答").toString();
    b.append(String.format(Locale.ROOT, "虚拟机占 %d/%d；里面 空闲 %d（占着手机的 %d） 文件缓存 %d（映射着 %d 压缩 %d 脏 %d） 匿名 %d 共享 %d 内核 %d；", g.backed, g.ram, g.free, g.bfree,
        g.file, g.mapped, g.zcache, g.dirty, g.anon, g.shmem, g.slab + g.kern));
    b.append(String.format(Locale.ROOT, "%d 秒还了 %d", secs, gave));
    if (dropped > 0) b.append("（丢缓存 ").append(dropped).append("）");
    if (ms > 0) b.append(" 用 ").append(ms).append(" 毫秒");
    if (back > 0) b.append(" 读回 ").append(back);
    if (extra > 0) b.append(" 底线 +").append(extra);
    return b.toString();
  }
}
