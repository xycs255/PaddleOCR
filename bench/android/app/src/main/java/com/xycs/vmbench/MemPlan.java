package com.xycs.vmbench;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 虚拟机该占手机多少内存（{@link MemFlow} 用，内核补丁「um_mem_flow」）：只算数，不碰系统，单元测试里能整段重放。
 *
 * <p>一个想法：手机缺多少，就向虚拟机要多少，先要空闲的，再要没人映射的干净文件缓存，缓存给虚拟机留一条底线；手机不缺就一点也不要。
 * 丢缓存那一半（{@link #cache}）默认不做：虚拟机自己也可能正缺文件缓存，见下面第二份 v160 日志。
 *
 * <p>数字从哪来（「日志」= v157–v161 一加 13 真机，共 15107 MB）：
 * <ul>
 * <li>内存都是什么、一直在变：给 4608 MB 的 v160 第二次，60 秒时匿名 1033、文件缓存 2645（映射着 1128）；120 秒时匿名 2002、文件缓存 1428（映射着 992）。
 *     那一分钟读回 536331 页，约 2 GB：没映射的只剩四百多 MB 时，常读的放不下。所以多出来的缓存不等于没用的缓存，前台的底线（{@link #base}）留 1.5 GB。
 * <li>给多少合适：4608 MB 在这台手机上不够（同上）。给 6144 MB 的 v161 用户说顺很多。「自动」给多少不在这里定。
 * <li>长得多快：v157 头 60 秒占到 5303 MB，v159 是 4596 MB，也就是每秒 77–88 MB。
 * <li>手机什么时候开始难受：v159 在可用降到 2829 MB 以前，交换区已经用掉 2 GB；v160 在 1069 MB 时用掉 4.6 GB，切到后台就被杀。
 *     所以在 {@link MemGive.Gate#relaxed} 那条线（{@link #goal} 前台 2832 MB）就开始还空闲的，不等到「紧张」（1888）；光看可用也不够，还看交换区（{@link #squeezed}）。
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
    /** um_mem_hold= 才有（{@link #SIZE_KEYS}），没有是 -1：扣着多少、收的时候手机拿回多少、自己压了多少、一共压出去多少、读回多少；让触摸、读回多停下、快没空闲了先放，各几次；直通要了手机多少显存 */
    static final String SIZE_KEYS = "hold htaken squeezed swapout swapin yields hot valve gpu";
    long hold = -1, htaken = -1, squeezed = -1, swapout = -1, swapin = -1, yields = -1, hot = -1, valve = -1, gpu = -1;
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
      g.hold = num(line, "hold");
      g.htaken = num(line, "htaken");
      g.squeezed = num(line, "squeezed");
      g.swapout = num(line, "swapout");
      g.swapin = num(line, "swapin");
      g.yields = num(line, "yields");
      g.hot = num(line, "hot");
      g.valve = num(line, "valve");
      g.gpu = num(line, "gpu");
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

    /** 连虚拟机该多大一起说（{@link MemCap}，内核要有 um_mem_hold=）。两样都要时丢缓存的底线、洞的大小听要内存的那一份 */
    static String line(long seq, Ask a, MemCap.Size z) {
      if (z == null) return line(seq, a);
      return String.format(Locale.ROOT, "v2 seq=%d give=%d keep=%d floor=%d order=%d duty=%d hold=%d squeeze=%d want=%d end=%d\n", seq, a == null ? 0 : a.give,
          Math.max(a == null ? 0 : a.keep, z.want + 64), a == null ? z.floor : a.floor, a == null ? z.order : a.order, a == null ? z.duty : a.duty, z.hold, z.squeeze, z.want, seq);
    }
  }

  /** 手机至少该剩这么多。后台多一点，是总数的 1/4（3776 MB）：手机正是挑后台的杀。多出来的这一段只还空闲的，丢了缓存回来时要重新读（{@link #may}） */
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
   * 没人映射的文件缓存至少留多少（MB）。前台 1.5 GB：v160 第二次只剩四百多时一分钟读回 2 GB，给 6144 MB 的 v161 没有这么卡。
   * 后台 1 GB，手机紧张时 512，很紧张时 256（v161 的老办法那时一次丢 512，不留底线）。都是起点，等真机的「读回」再往下调；留少了自己会升（{@link #learn}）。
   */
  static int base(MemGive.Phone p) {
    if (!p.back) return 1536;
    return urgent(p) ? 256 : p.avail < MemGive.Gate.tight(p) ? 512 : 1024;
  }

  // ---- 丢掉缓存划不划算 ----

  /**
   * 一页 4 KB 的代价，微秒。BACK = 虚拟机丢掉以后再读一次：v161 探针在这台手机上量的，不在内存里时随机读一页平均 77（P99 97），还没算解压和补映射。
   * OUT = 手机把它压进 zram（从一百多个进程里撤掉映射、压缩），IN = 用到时手机把它解回来：这两个是估计。
   */
  static final int OUT = 10, IN = 8, BACK = 77;

  /**
   * 丢 dropped 里又读回来 back，划不划算。手机真在压内存时，不丢的那页手机也要压：代价 OUT + r × IN；丢掉的代价 r × BACK（r = 读回来的比例）。
   * 所以 r 大过 OUT / (BACK − IN) = 14% 就不值得。手机没在压时不丢的代价是 0，丢多少都不值得，所以那时不丢（{@link #may}）。
   */
  static boolean worth(long dropped, long back) {
    return back * (BACK - IN) <= dropped * OUT;
  }

  /** 看最近这么久里丢的和读回来的；丢得太少不下结论 */
  static final long LEARN_MS = 60_000, LEARN_MB = 64;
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
  /** 每次回答里的 {什么时候, 开机以来一共丢了, 一共读回来}。看累计的差，不看「这次丢了多少」：被换掉、超时的那次也丢了，只在累计里 */
  private final ArrayDeque<long[]> seen = new ArrayDeque<>();
  /** 上一次下过结论的时候：以前的不再算 */
  private long since, relearn;

  /** 每次有新的回答时：量一量读回来多少，升、降底线 */
  private void learn(Guest g, long now) {
    settle(now);
    long[] last = seen.peekLast();
    if (last != null && g.allDropped > last[1]) {  // 刚丢过：看一阵再丢下一块
      watch = now + WATCH_MS;
      passed = true;
    }
    seen.addLast(new long[] {now, g.allDropped, g.refault});
    while (now - seen.peekFirst()[0] > LEARN_MS) seen.removeFirst();
    // 从开始丢以前的那一眼数起：丢的过程中读回来的也算
    long[] from = null, prev = null;
    for (long[] x : seen) {
      if (x[0] < since) continue;
      if (prev != null && x[1] > prev[1]) {
        from = prev;
        break;
      }
      prev = x;
    }
    if (from == null) return;
    long d = g.allDropped - from[1], back = g.refault - from[2];
    if (d < LEARN_MB || worth(d, back)) return;
    extra = (int) Math.min(EXTRA_MAX, extra + Math.max(128, Math.min(EXTRA_STEP, back)));
    hold = Math.max(hold, now + (20_000L << Math.min(holds++, 3)));
    piece = FIRST;
    passed = false;
    since = relearn = now;
  }

  /** 一分钟没再出事，底线慢慢降回去 */
  private void settle(long now) {
    if (extra == 0 || now - relearn < LEARN_MS) return;
    extra = Math.max(0, extra - 64);
    if (extra == 0) holds = 0;
    relearn = now;
  }

  // ---- 能不能丢缓存 ----

  /** 丢缓存的开关（{@link MemFlow#CACHE_PREF}，默认关）：关着就只还空闲的 */
  boolean cache;
  /**
   * 第一块丢多少；看过 WATCH_MS 没怎么读回来，下一块翻倍，在后台最多 {@link #MOST}，在前台最多 PIECE_FRONT：
   * v161 真机上老办法在前台一次清 561 MB，停了 237 毫秒，只还回 144 MB。这里内核还会把一块再分成几步，前台平常每半秒最多干 75 毫秒（{@link #duty}）。
   */
  static final int FIRST = 128, PIECE_FRONT = 256;
  static final long WATCH_MS = 10_000;
  private long piece = FIRST, watch;
  private boolean passed;
  /** 看读回来得快不快用最近这么久的回答；至少隔 READ_LEAST_MS 的两次才算得出来 */
  static final long READ_MS = 16_000, READ_LEAST_MS = 4_000;
  /** 每秒读回这么多 MB 就是虚拟机自己缺（v160 那一分钟平均 35）；空闲的已经到水位时一点点也算 */
  static final int READ = 3, READ_LOW = 1;
  /** 刚切到后台先不丢缓存：看一眼通知、接个电话马上就回来 */
  static final long LEFT_MS = 20_000;
  private long backAt = -1;

  /** 虚拟机空闲的已经到回收的水位：给 4608 MB 时高水位 221（4.8%），按总数的 5% 算 */
  static boolean low(Guest g) {
    return g.free * 20 <= g.ram;
  }

  /** 虚拟机自己正在把丢掉的读回来，或者还不知道（最近的回答不够两次） */
  private boolean reading(Guest g, long now) {
    long[] end = seen.peekLast(), from = null;
    if (end == null || now - end[0] > READ_MS) return true;
    for (long[] x : seen) {
      if (end[0] - x[0] <= READ_MS) {
        from = x;
        break;
      }
    }
    long ms = end[0] - from[0];
    if (ms < READ_LEAST_MS) return true;
    if ((end[2] - from[2]) * 1000 < (low(g) ? READ_LOW : READ) * ms) return false;
    hold = Math.max(hold, now + 20_000);
    return true;
  }

  /**
   * 现在能不能丢缓存。手机没在压内存就不丢：前台要可用低于「紧张」，或者正在往交换区压；切到后台一阵以后低于前台的目标线就行，那时离被杀不远。
   * 后台又很紧张（must）不管别的：整台都要没了，读回来慢一点不算什么。
   */
  private boolean may(MemGive.Phone p, Guest g, boolean must, long now) {
    if (!cache) return false;
    if (must) return true;
    boolean tight = p.low || p.avail < MemGive.Gate.tight(p);
    if (!tight && (p.avail >= MemGive.Gate.tight(p) * 3 / 2 || (p.back ? now - backAt < LEFT_MS : squeezed == 0))) return false;
    if (reading(g, now) || now < hold || now < watch || seen.peekLast()[0] < watch) return false;
    if (passed) piece *= 2;
    piece = Math.min(p.back ? MOST : PIECE_FRONT, piece);  // 刚从后台回来的，也马上变小
    passed = false;
    return true;
  }

  // ---- 要不要、要多少 ----

  /** 手机最近 SWAP_MS 里往交换区压了多少 MB */
  static final long SWAP_MS = 10_000;
  private final ArrayDeque<long[]> swaps = new ArrayDeque<>();

  /**
   * 手机压掉 1 MB，就是差了 1 MB：可用的数字还好看，也算缺。只在离目标线不远（高出不到两成）时算，不然压的多半是别的 App 早就不用的。
   * 还过一次就从头看（{@link #heard}）：同一次压的不能一要再要。
   */
  private long squeezed(Host h, long now) {
    if (h.swapFree < 0) return 0;
    while (!swaps.isEmpty() && now - swaps.peekFirst()[0] > SWAP_MS) swaps.removeFirst();
    swaps.addLast(new long[] {now, h.swapFree});
    long top = 0;
    for (long[] s : swaps) top = Math.max(top, s[1]);
    return h.p.avail < goal(h.p) * 6 / 5 && top - h.swapFree >= 128 ? top - h.swapFree : 0;
  }

  /** 一次要的上限：前台、后台。做不完的下次再要，中间手机变了好改主意。凑不到 LEAST 就不要 */
  static final int MOST = 512, MOST_BACK = 1024, LEAST = 64;
  /** 还回来的不到 LEAST：没什么可还的，隔 10 秒再问，每次翻倍，最多 160 秒；其间虚拟机里又多出 GROWN 来就不等了（开机时文件缓存每秒长 80 MB） */
  static final long DRY_MS = 10_000, GROWN = 128;

  private Ask last;
  private long dryUntil, dryFree, dryCache;
  private int dry, level = -1;
  /** 紧接着的这一次用多小的洞；-1 = 平常的 64 KB。least = 最小能到多小 */
  private int retry = -1, least = 2;
  /** 上一次的没等到结果：手上的数是旧的，先问一声。empty = 刚才看了，没什么可还的 */
  private boolean stale, empty;
  long lack, squeezed;

  /** 从轻到重：不缺、缺、紧张、很紧张；后台再加 4 */
  private static int level(MemGive.Phone p, long lack) {
    return (lack <= 0 ? 0 : urgent(p) ? 3 : p.avail < MemGive.Gate.tight(p) ? 2 : 1) + (p.back ? 4 : 0);
  }

  /** 虚拟机自己要留着用的空闲（{@link MemCap}），比 {@link #keep} 多才算；0 = 没有 */
  int reserve;

  /** 这次要不要向虚拟机要；null = 不要。g 是最近的一次回答，null = 还没有 */
  Ask next(Host h, Guest g, long now) {
    MemGive.Phone p = h.p;
    if (!p.back) backAt = -1;
    else if (backAt < 0) backAt = now;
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
    if (last != null && !worse || g == null || stale) return null;  // 上一次的还没做完；还没有新的数
    int keep = Math.max(keep(p), reserve);
    long spare = Math.max(0, g.bfree - keep);
    boolean waiting = now < dryUntil;
    if (lack <= 0) {  // 不缺：离得不远时顺手把空闲的还了，缓存不动；宽松就什么也不做
      empty = false;
      retry = -1;
      return MemGive.Gate.near(p) && spare >= 128 && !(waiting && g.bfree - dryFree < GROWN) ? sent(new Ask(Math.min(spare, MOST), keep, Ask.NO_CACHE, 4, 10, "顺手还空闲的")) : null;
    }
    boolean must = p.back && urgent(p);
    int floor = Ask.NO_CACHE;
    long drop = 0;
    if (may(p, g, must, now)) {
      // 底线按现在有的往下数：空闲的碎了还不掉时，内核也只能丢这一块，不会一直丢到底
      drop = Math.min(g.cache - base(p) - (must ? 0 : extra), must ? MOST_BACK : piece);
      if (drop < LEAST) drop = 0;
      else floor = (int) (g.cache - drop);
    }
    empty = spare + drop < LEAST;
    if (empty || waiting && g.bfree - dryFree + (drop > 0 ? g.cache - dryCache : 0) < GROWN) return null;
    least = must ? 0 : 2;
    int order = retry < 0 ? 4 : Math.max(retry, least);
    retry = -1;
    return sent(new Ask(Math.max(LEAST, Math.min(Math.min(lack, spare + drop), p.back ? MOST_BACK : MOST)), keep, floor, order, duty(p),
        squeezed >= lack ? "手机在压缩内存" : urgent(p) ? "手机很紧张" : p.back ? "在后台" : "手机不宽裕"));
  }

  private Ask sent(Ask a) {
    return last = a;
  }

  /** 上一次要的不等了（超时、开关关了、有别的活）：做了多少不知道，等下一次回答里的累计数 */
  void lost() {
    last = null;
    stale = true;
    retry = -1;
    swaps.clear();
  }

  /** 虚拟机答了。done = 上一次要的做完了 */
  void heard(Guest g, boolean done, long now) {
    stale = false;
    learn(g, now);
    if (!done) return;
    Ask a = last;
    last = null;
    if (g.given > 0) swaps.clear();
    if (a == null) return;
    if (g.given >= LEAST || g.given >= a.give) {
      dry = 0;
      return;
    }
    // 空闲的还有不少却还不掉：碎成了小块。紧接着用小一点的洞再试一次，下回还从大块开始：一页一个洞，手机上每页贵十几倍（v161 探针 86 对 6 微秒）
    if (lack > 0 && g.bfree - a.keep >= 128 && a.order > least) {
      retry = a.order - 2;
      return;
    }
    dryUntil = now + (DRY_MS << Math.min(dry++, 4));
    dryFree = g.bfree;
    dryCache = g.cache;
  }

  // ---- 真的没有了：请虚拟机里的安卓关掉后台应用 ----

  /** 隔这么久才再来一次 */
  static final long TRIM_MS = 5 * 60_000;
  private long badSince = -1, trimmed = Long.MIN_VALUE / 2;

  /**
   * 手机很紧张、在后台、虚拟机里没什么可还的了，而且这样过了 10 秒：让虚拟机关掉它后台的应用，好过整台被杀。前台从来不做。
   */
  boolean trim(Host h, boolean desktop, long now) {
    if (!desktop || !h.p.back || !urgent(h.p) || dry == 0 && !empty) badSince = -1;
    else if (badSince < 0) badSince = now;
    if (badSince < 0 || now - badSince < 10_000 || now - trimmed < TRIM_MS) return false;
    trimmed = now;
    dryUntil = 0;  // 关掉的应用腾出来的马上还
    return true;
  }

  /**
   * 日志里的一行（{@link LogDigest#FLOW} 后面的）。age = 虚拟机的数是几秒前的，secs = 这一段多久，gave、dropped、ms 是这一段里合起来的，back = 读回来的。
   * 数比这一段还旧，就写明内核没答：看日志的人不能把它当成那时候的
   */
  static String say(Host h, Guest g, long held, long age, long secs, long gave, long dropped, long ms, long back, int extra) {
    StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "手机可用 %d 交换区剩 %s%s；", h.p.avail, h.swapFree < 0 ? "?" : h.swapFree, h.p.back ? " 后台" : ""));
    if (g == null) return b.append("虚拟机占 ").append(held < 0 ? "?" : held).append("，还没回答").toString();
    b.append(age > secs ? "内核 " + age + " 秒没给新数，旧的是：" : "").append("虚拟机占 ").append(g.backed).append('/').append(g.ram).append(age > secs || age <= 0 ? "" : "（" + age + " 秒前）");
    b.append(String.format(Locale.ROOT, "；里面 空闲 %d（占着手机的 %d） 文件缓存 %d（映射着 %d 压缩 %d 脏 %d） 匿名 %d 共享 %d 内核 %d；", g.free, g.bfree,
        g.file, g.mapped, g.zcache, g.dirty, g.anon, g.shmem, g.slab + g.kern));
    b.append(String.format(Locale.ROOT, "%d 秒还了 %d", secs, gave));
    if (dropped > 0) b.append("（丢缓存 ").append(dropped).append("）");
    if (ms > 0) b.append(" 用 ").append(ms).append(" 毫秒");
    if (back > 0) b.append(" 读回 ").append(back);
    if (extra > 0) b.append(" 底线 +").append(extra);
    return b.toString();
  }
}
