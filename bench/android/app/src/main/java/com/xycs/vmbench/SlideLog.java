package com.xycs.vmbench;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 滑动卡不卡（docs/refresh-rate.md §7）：渲染器一次滑动给一行（android/gfx/slidelog.h 的 slideLine），这里认它、加起来、写成人看的。
 * 诊断摘要的「滑动」一节和开发者选项的「滑动测试」都从这里出。纯 Java，不碰安卓。不是线程安全的。
 */
final class SlideLog {
  /** last.log 里一次滑动一行，前面这几个字 */
  static final String PREFIX = "滑动记录：";
  static final int MAX = 1500, KEEP = 10;

  /** 迟到的一帧怪谁：代号、短名、说给用户听的 */
  private static final String[][] WHY = {
      {"app", "应用", "虚拟机里的应用没画出新的一帧"},
      {"comp", "合成", "应用画好了，虚拟机的合成服务没赶上"},
      {"guest", "虚拟机", "虚拟机这一帧交晚了（分不清是应用还是合成服务）"},
      {"queue", "排队", "渲染器还在忙上一件事，这一帧排队了"},
      {"draw", "渲染", "渲染器画这一帧慢了"},
      {"gpu", "显卡", "手机的显卡没画完"},
      {"window", "交窗口", "交给手机的窗口时等住了"},
      {"phone", "手机", "画好了，手机晚了才显示"},
      {"drop", "被丢", "画好了，手机没有显示它"},
      {"beat", "没对齐", "每一段都没慢，是画面的节奏和手机的刷新没对上"},
  };

  static String why(String code) {
    for (String[] w : WHY) if (w[0].equals(code)) return w[2];
    return code;
  }

  private static String shortWhy(String code) {
    for (String[] w : WHY) if (w[0].equals(code)) return w[1];
    return code;
  }

  /** 最慢的几帧里的一帧，毫秒；小于 0 = 拿不到 */
  static final class Bad {
    double at, gap, come, queue, draw, window, gpu, phone;
    String why;
    /** v175 起：空档里应用头一次交帧离这次合成多久、上一次合成以前最后一次交帧早了多久（毫秒，-1 = 没有），空档里交了几次。老的行里是 -1 */
    double fresh = -1, before = -1;
    int flushes = -1;
  }

  static final class Slide {
    int n, ms, hold, want, got, miss, drop, same, crowd, late, pause, pauseMax, unknown;
    int guest, phone0, phone1, timer;
    boolean real, cut, seesApp, seesGpu;
    double p50, p90, p99, max, first, come;
    /** 渲染器画一帧的三份：等空缓冲、CPU 发命令、等显卡，各是中位、九成（毫秒）。v169 以前的行里没有，是 null */
    double[] part;
    /** v174 起（行首 v=2）：另一种数法的「该有、少了、被盖住」，不知道上没上屏的帧不再整段扔掉。老的行里没有，是 -1 */
    int want2 = -1, miss2 = -1, cover = -1;
    /**
     * v175 起（v=3）：松手后空了 80 毫秒以上、应用一帧也没交的有几处、一共几次（停下了还是应用卡住了，分不清），已经算在 miss、want 里；
     * 去掉它们的 miss3、want3；应用早交了、合成服务却整拍没合成的几次。老的行里没有、看不到应用交帧时 skip，是 -1
     */
    int rests = -1, rested, miss3 = -1, want3 = -1, skip = -1;
    /** App 接在后面的：这一下里手机上虚拟机主进程多了几次读盘缺页、手机可用多少 MB；-1 = 没有 */
    int faults = -1, avail = -1;
    /** 画完比期限晚多少毫秒，中位、九成，负的是提前。老的行里没有、手机不说上屏的时刻，是 NaN */
    double lateMid = Double.NaN, lateP90 = Double.NaN;
    /** 客户机跟着手机的 vsync 没有；挪了多少、余量，微秒，余量 -1 = 没量到 */
    boolean locked;
    int phaseUs, marginUs = -1;
    final int[] why = new int[WHY.length];
    final List<Bad> bad = new ArrayList<>();

    /** 少了几次新画面。每一帧都只晚一点点时没有哪个间隔算迟到，加起来还是少了 */
    int lost() {
      return Math.max(miss, want - got - unknown);
    }

    /** 交帧确实是记下的那一档（到达的间隔对得上），手机屏幕一直是更快、除不尽的一档：一帧都不丢也会一步长一步短 */
    boolean steps() {
      return guest > 0 && phone0 > guest && phone0 == phone1 && phone0 % guest != 0 && Math.abs(come * guest / 1000 - 1) < 0.05;
    }

    /** 虚拟机其实按手机屏幕那么快时该有几帧。want 是头尾都算的：中间隔了 want - 1 段，一段变成几段 */
    int wantAtPhone() {
      int phone = phone0 > 0 ? phone0 : phone1;
      return guest <= 0 || phone <= guest || want < 1 ? want : (want - 1) * phone / guest + 1;
    }
  }

  /** 认不出来返回 null。line 不带 {@link #PREFIX} */
  static Slide parse(String line) {
    try {
      Map<String, String> m = new HashMap<>();
      for (String kv : line.trim().split(" ")) {
        int i = kv.indexOf('=');
        if (i > 0) m.put(kv.substring(0, i), kv.substring(i + 1));
      }
      Slide s = new Slide();
      s.n = num(m, "n");
      s.ms = num(m, "ms");
      s.hold = num(m, "hold");
      s.real = num(m, "real") == 1;
      s.want = num(m, "want");
      s.got = num(m, "got");
      s.miss = num(m, "miss");
      s.drop = num(m, "drop");
      s.same = num(m, "same");
      s.crowd = num(m, "crowd");
      if (m.get("v") == null) {
        s.late = num(m, "late");
      } else {  // v=2：late 换成了别的意思，迟到几次改叫 lates
        s.late = num(m, "lates");
        s.want2 = num(m, "want2");
        s.miss2 = num(m, "miss2");
        s.cover = num(m, "cover");
        if (!"-".equals(m.get("late"))) {
          String[] v = m.get("late").split(",");
          s.lateMid = Double.parseDouble(v[0]);
          s.lateP90 = Double.parseDouble(v[1]);
        }
        String[] v = m.get("pace").split(",");
        s.locked = v[0].equals("locked");
        s.phaseUs = Integer.parseInt(v[1]);
        s.marginUs = Integer.parseInt(v[2]);
      }
      if (m.get("rest") != null) {
        String[] v = m.get("rest").split(":");
        s.rests = Integer.parseInt(v[0]);
        s.rested = Integer.parseInt(v[1]);
        s.miss3 = num(m, "miss3");
        s.want3 = num(m, "want3");
        s.skip = num(m, "skip");
      }
      if (m.get("flt") != null) s.faults = num(m, "flt");
      if (m.get("avail") != null) s.avail = num(m, "avail");
      s.unknown = num(m, "unk");
      s.cut = num(m, "cut") == 1;
      String[] p = m.get("pause").split(":");
      s.pause = Integer.parseInt(p[0]);
      s.pauseMax = Integer.parseInt(p[1]);
      String[] g = m.get("gap").split("/");
      s.p50 = Double.parseDouble(g[0]);
      s.p90 = Double.parseDouble(g[1]);
      s.p99 = Double.parseDouble(g[2]);
      s.max = Double.parseDouble(g[3]);
      s.first = Double.parseDouble(m.get("first"));
      s.come = Double.parseDouble(m.get("come"));
      s.seesApp = m.get("see").charAt(0) == '1';
      s.seesGpu = m.get("see").charAt(1) == '1';
      String[] h = m.get("hz").split("/");
      s.guest = Integer.parseInt(h[0]);
      s.phone0 = Integer.parseInt(h[1]);
      s.phone1 = Integer.parseInt(h[2]);
      s.timer = Integer.parseInt(h[3]);
      if (m.get("part") != null) {
        s.part = new double[6];
        String[] v = m.get("part").split("[,/]");
        for (int i = 0; i < 6; i++) s.part[i] = Double.parseDouble(v[i]);
      }
      if (!"-".equals(m.get("why")))
        for (String x : m.get("why").split(",")) {
          String[] kv = x.split(":");
          for (int i = 0; i < WHY.length; i++) if (WHY[i][0].equals(kv[0])) s.why[i] = Integer.parseInt(kv[1]);
        }
      if (m.get("bad") != null)
        for (String x : m.get("bad").split(",")) {
          String[] v = x.split(":");
          Bad b = new Bad();
          b.at = Double.parseDouble(v[0]);
          b.gap = Double.parseDouble(v[1]);
          b.why = v[2];
          b.come = Double.parseDouble(v[3]);
          b.queue = Double.parseDouble(v[4]);
          b.draw = Double.parseDouble(v[5]);
          b.window = Double.parseDouble(v[6]);
          b.gpu = Double.parseDouble(v[7]);
          b.phone = Double.parseDouble(v[8]);
          if (v.length > 11) {
            b.fresh = Double.parseDouble(v[9]);
            b.before = Double.parseDouble(v[10]);
            b.flushes = Integer.parseInt(v[11]);
          }
          s.bad.add(b);
        }
      return s;
    } catch (RuntimeException e) {  // 日志被截断了
      return null;
    }
  }

  private static int num(Map<String, String> m, String k) {
    return Integer.parseInt(m.get(k));
  }

  /** 每次滑动、每段反复崩是什么时候（日志里的秒数，那一行自己没有就用上一行的）；NaN = 前面一行时间也没有 */
  private final List<Double> when = new ArrayList<>();
  private final List<Object[]> storms = new ArrayList<>();
  /** 记的那一行写在崩了以后，看一眼要隔十秒，所以往前放宽。往后不能宽：停掉它的时候正好也记这一行，后面就不崩了，只让出滑动那一行晚写的 1.4 秒 */
  private static final double BEFORE = 12, AFTER = 3;

  /** 那次滑动记在 at 秒 */
  void add(String line, double at) {
    Slide s = parse(line);
    if (s == null) return;
    add(s);
    if (when.size() < 10_000) when.add(at);
  }

  /** 有程序在很快地反复崩（{@link CrashWatch#STORM} 后面的那些字）：「进程名 回数 秒数」 */
  void storm(String s, double at) {
    String[] f = s.trim().split(" ");
    if (f.length != 3 || !f[0].matches("[\\w.:]{1,150}") || !f[1].matches("\\d{1,6}") || !f[2].matches("[1-9]\\d{0,3}") || storms.size() >= 400) return;
    storms.add(new Object[] {f[0], Integer.parseInt(f[1]) / (double) Integer.parseInt(f[2]), at, (double) Integer.parseInt(f[2])});
  }

  /** 滑的时候有没有程序在反复崩，挑最勤的一段；没有是空串 */
  String crashing() {
    Object[] top = null;
    for (Object[] s : storms) {
      double t = (double) s[2], sec = (double) s[3];
      boolean with = false;
      for (double w : when) if (Double.isNaN(t) ? Double.isNaN(w) : w >= t - sec - BEFORE && w <= t + AFTER) with = true;
      if (with && (top == null || (double) s[1] > (double) top[1])) top = s;
    }
    if (top == null) return "";
    String p = (String) top[0];
    return "这时有程序在反复崩（每秒 " + one((double) top[1]) + " 次），会拖慢整机，先治它再看流畅度：" + (p.length() > 60 ? p.substring(0, 59) + "…" : p);
  }

  private final ArrayDeque<Slide> last = new ArrayDeque<>();
  private Slide worst;
  private int slides, real, want, got, miss, drop, late, crowd, noisy, faster;
  /** 都按手机屏幕的刷新率算：该有几帧、少了几次、说不清上没上屏的 */
  private int wantPhone, missPhone, unknown;
  /** 虚拟机真的按比手机慢、又除不尽的一档交帧（90 帧放在 120 的屏上）：几次、该有几帧、少了几次，其中每一帧都上了屏、只是步子不匀的 */
  private int uneven, unevenWant, unevenMiss, unevenOnly, unevenGuest, unevenPhone;
  private long ms;
  private double max;
  private final int[] why = new int[WHY.length];
  private final List<Double> firsts = new ArrayList<>(), p50 = new ArrayList<>(), p99 = new ArrayList<>();
  private final List<double[]> parts = new ArrayList<>();
  private int newer, want2, miss2, cover, locked;
  private Slide lastLocked;
  private int rests, rested, skips, skipSeen, blind, availMin = -1;
  /** 知道读盘缺页几次的每一下：{几次, 少了几次, 该有几次} */
  private final List<int[]> faults = new ArrayList<>();
  private final List<Double> lateMid = new ArrayList<>(), lateP90 = new ArrayList<>();

  void add(String line) {
    Slide s = parse(line);
    if (s != null) add(s);
  }

  void add(Slide s) {
    slides++;
    if (s.real) real++;
    want += s.want;
    got += s.got;
    miss += s.lost();
    int wp = s.wantAtPhone();
    wantPhone += wp;
    missPhone += Math.max(s.miss, wp - s.got - s.unknown);
    unknown += s.unknown;
    drop += s.drop;
    late += s.late;
    crowd += s.crowd;
    if (s.guest > 0 && s.come > 0 && s.come < 750.0 / s.guest) faster++;
    if (s.steps()) {
      uneven++;
      unevenWant += s.want;
      unevenMiss += s.lost();
      unevenOnly += s.lost() - Math.max(0, s.want - s.got - s.unknown);
      unevenGuest = s.guest;
      unevenPhone = s.phone0;
    }
    if (s.miss2 >= 0) {
      newer++;
      want2 += s.want2;
      miss2 += s.miss2;
      cover += s.cover;
    }
    if (s.rests >= 0) {
      if (!s.seesApp) blind++;
      rests += s.rests;
      rested += s.rested;
    }
    if (s.skip >= 0) {
      skipSeen++;
      skips += s.skip;
    }
    if (s.avail >= 0) availMin = availMin < 0 ? s.avail : Math.min(availMin, s.avail);
    if (s.faults >= 0 && faults.size() < 10_000) faults.add(new int[] {s.faults, s.lost(), s.want});
    if (s.locked) {
      locked++;
      lastLocked = s;
    }
    ms += s.ms;
    max = Math.max(max, s.max);
    if (s.pause > 0) noisy++;
    for (int i = 0; i < why.length; i++) why[i] += s.why[i];
    if (firsts.size() < 10_000) {  // 一直滑也不能一直长
      if (s.first >= 0) firsts.add(s.first);
      p50.add(s.p50);
      p99.add(s.p99);
      if (s.part != null) parts.add(s.part);
      if (!Double.isNaN(s.lateMid)) {
        lateMid.add(s.lateMid);
        lateP90.add(s.lateP90);
      }
    }
    last.addLast(s);
    if (last.size() > KEEP) last.removeFirst();
    if (s.late > 0 && (worst == null || worse(s, worst)))
      worst = s;
  }

  private static boolean worse(Slide a, Slide b) {
    long x = a.lost() * (long) b.want, y = b.lost() * (long) a.want;
    return x > y || x == y && a.max > b.max;
  }

  boolean isEmpty() {
    return slides == 0;
  }

  int count() {
    return slides;
  }

  /** 一百次刷新里少了几次新画面 */
  double lost() {
    return want == 0 ? 0 : 100.0 * miss / want;
  }

  /** 都按手机屏幕的刷新率算，一百次里少几次。有的帧说不清上没上屏：不算它们是一个数，都算没上屏是另一个 */
  private String atPhone() {
    String a = one(100.0 * missPhone / Math.max(1, wantPhone - unknown)), b = one(100.0 * (missPhone + unknown) / wantPhone);
    return a.equals(b) ? a : a + "–" + b;
  }

  static double median(List<Double> v) {
    if (v.isEmpty()) return -1;
    double[] a = new double[v.size()];
    for (int i = 0; i < a.length; i++) a[i] = v.get(i);
    Arrays.sort(a);
    return a[a.length / 2];
  }

  /** 每次滑动的 P99 里居中的那个，毫秒 */
  double p99() {
    return median(p99);
  }

  double max() {
    return max;
  }

  /** 手指动到画面动，毫秒，居中的；-1 = 拿不到 */
  double latency() {
    return median(firsts);
  }

  private int top() {
    int t = 0;
    for (int i = 1; i < why.length; i++) if (why[i] > why[t]) t = i;
    return t;
  }

  /** 一句话：顺不顺，主要怪谁 */
  String verdict() {
    if (slides == 0) return "没有滑动";
    String how = lost() < 2 ? "滑得顺" : lost() < 8 ? "有点卡" : "卡";
    String s = how + "：每 100 次刷新少 " + one(lost()) + " 次新画面";
    // 判断仍用上面那个数：停下来和应用卡住长得一样，不能把它们当成没有
    if (rests > 0 && want > rested) s += "（其中 " + rests + " 处空了一大段、应用一帧没交，不算它们是 " + one(100.0 * Math.max(0, miss - rested) / (want - rested)) + "）";
    if (late == 0) return s + (lost() < 2 ? "。" : "，没有哪一帧特别晚，是一直出得慢。");
    int t = top();
    s += "，" + (why[t] * 2 > late ? "主要是" : "最多的是") + WHY[t][2] + "（" + late + " 次里 " + why[t] + " 次）。";
    return s;
  }

  /** 迟到的都怪谁，从多到少：「应用 80、合成 12」 */
  private static String whys(int[] why, int most) {
    StringBuilder b = new StringBuilder();
    int[] w = why.clone();
    for (int k = 0; k < most; k++) {
      int t = 0;
      for (int i = 1; i < w.length; i++) if (w[i] > w[t]) t = i;
      if (w[t] == 0) break;
      b.append(b.length() == 0 ? "" : "、").append(WHY[t][1]).append(' ').append(w[t]);
      w[t] = 0;
    }
    return b.toString();
  }

  String whys() {
    return whys(why, why.length);
  }

  private static String hz(Slide s) {
    return "虚拟机 " + or(s.guest) + "，手机屏幕 " + or(s.phone0) + (s.phone1 != s.phone0 ? "→" + s.phone1 : "") + "，渲染器定时 " + s.timer + " Hz";
  }

  private static String or(int v) {
    return v > 0 ? "" + v : "不知道";
  }

  /** 渲染器画一帧花在哪；老的渲染器不说，是空串 */
  String draws() {
    if (parts.isEmpty()) return "";
    String[] name = {"等空缓冲 ", "，CPU ", "，等显卡 "};
    StringBuilder b = new StringBuilder("渲染器画一帧（每次的中位、九成，取居中的，毫秒）：");
    for (int i = 0; i < 6; i++) {
      List<Double> v = new ArrayList<>();
      for (double[] p : parts) v.add(p[i]);
      b.append(i % 2 == 0 ? name[i / 2] : "/").append(one(median(v)));
    }
    return b.toString();
  }

  /** v174 起的几个数，一行；老的渲染器不说，是空串 */
  String timing() {
    if (newer == 0) return "";
    StringBuilder b = new StringBuilder();
    if (!lateMid.isEmpty()) b.append("画完比期限晚（中位/九成，负的是提前）").append(one(median(lateMid))).append('/').append(one(median(lateP90))).append(" 毫秒；");
    b.append("说不清的帧按时刻补上再数：该有 ").append(want2).append("，至少少 ").append(miss2).append("，被盖住 ").append(cover);
    b.append("；跟着手机的 vsync ").append(locked).append('/').append(newer).append(" 次");
    if (lastLocked != null) {
      b.append("（最近挪 ").append(one(lastLocked.phaseUs / 1000.0)).append(" 毫秒").append("，余量")
          .append(lastLocked.marginUs < 0 ? "没量到" : " " + one(lastLocked.marginUs / 1000.0)).append(lastLocked.marginUs < 0 ? "）" : " 毫秒）");
    }
    return b.toString();
  }

  /** v175 起的几个数，一行；老的行不说，是空串 */
  String clues() {
    StringBuilder b = new StringBuilder();
    if (skipSeen > 0) b.append("应用交了、合成却隔了一拍以上 ").append(skips).append(" 次");
    if (blind > 0) b.append(b.length() == 0 ? "" : "；").append(blind).append(" 次看不到应用交帧，松手后停下的也算成少了");
    if (!faults.isEmpty()) {
      List<int[]> v = new ArrayList<>(faults);
      v.sort((x, y) -> Integer.compare(x[0], y[0]));
      b.append(b.length() == 0 ? "" : "；").append("手机读盘缺页每下中位 ").append(v.get(v.size() / 2)[0]).append("、最多 ").append(v.get(v.size() - 1)[0]);
      if (v.size() >= 8 && v.get(0)[0] < v.get(v.size() - 1)[0])  // 分成两半比：内存紧和漏帧是不是一回事
        b.append("，少的一半每 100 次少 ").append(share(v.subList(0, v.size() / 2))).append("、多的一半少 ").append(share(v.subList(v.size() / 2, v.size())));
    }
    if (availMin >= 0) b.append(b.length() == 0 ? "" : "；").append("手机可用最少 ").append(availMin).append(" MB");
    return b.toString();
  }

  private static String share(List<int[]> v) {
    long miss = 0, want = 0;
    for (int[] x : v) {
      miss += x[1];
      want += x[2];
    }
    return one(want == 0 ? 0 : 100.0 * miss / want);
  }

  /** 诊断摘要的「滑动」一节；没有滑动过是空的。加起来不超过 {@link #MAX} 个字（一行多算一个换行） */
  List<String> lines() {
    List<String> o = new ArrayList<>();
    if (slides == 0) return o;
    o.add(verdict());
    if (!crashing().isEmpty()) o.add(crashing());
    double lat = latency();
    o.add("一共 " + slides + " 次 " + one(ms / 1000.0) + " 秒：该有 " + want + " 帧，上屏 " + got + "，少了 " + miss + "，手机丢 "
        + (real > 0 ? "" + drop : "拿不到") + "；间隔超过 1.5 帧 " + late + " 次" + (late > 0 ? "（" + whys() + "）" : "")
        + (crowd > 0 ? "，挤在一起（不到半帧）" + crowd + " 次" : "")
        + "；手指动到画面动 " + (lat < 0 ? "拿不到" : one(lat) + " ms"));
    if (!parts.isEmpty()) o.add(draws());
    if (newer > 0) o.add(timing());
    if (!clues().isEmpty()) o.add(clues());
    if (real < slides) o.add((real == 0 ? "" : (slides - real) + " 次") + "真正上屏的时刻手机没说，按交给手机的时刻算（之后手机丢没丢看不出来）");
    if (faster > 0) o.add(faster + " 次里虚拟机交帧比它说的刷新率快得多：两边的刷新率没对上，画面会一步长一步短");
    if (faster > 0 && wantPhone > want) o.add("刷新率记的不可信：按记下的算，每 100 次刷新少 " + one(lost()) + " 次；都按手机屏幕的算，少 " + atPhone() + " 次。哪几次是哪种，这里分不出来");
    if (uneven > 0) o.add(uneven + " 次里虚拟机 " + unevenGuest + "、手机 " + unevenPhone + "：该有 " + unevenWant + "，少了 " + unevenMiss + "，其中 " + unevenOnly + " 次每一帧都上了屏，只是一步长一步短");
    if (noisy > 0) o.add(noisy + " 次松手后停了 0.25 秒以上又动：可能是滑完了，没算进去");
    List<String> tail = new ArrayList<>();
    Slide w = worst;
    if (w != null && !w.bad.isEmpty()) {
      tail.add("最卡的是第 " + w.n + " 次，最慢的几帧（第几毫秒：隔多久｜虚拟机交帧间隔、排队、渲染、交窗口、显卡、等上屏" + (w.rests < 0 ? "" : "、应用交了几帧") + "）");
      for (Bad b : w.bad.subList(0, Math.min(5, w.bad.size())))  // v175 起一行有 8 条，全的在日志里
        tail.add(" " + Math.round(b.at) + "：" + one(b.gap) + "｜" + one(b.come) + " " + ms(b.queue) + " " + ms(b.draw) + " " + ms(b.window) + " "
            + ms(b.gpu) + " " + ms(b.phone) + (b.flushes < 0 ? "" : " " + b.flushes) + "｜" + shortWhy(b.why));
    }
    int room = MAX - size(o) - size(tail) - 60;
    List<String> rows = new ArrayList<>();
    String was = null;
    for (Slide s : last) {  // 新的要紧：装不下就从旧的去掉
      String h = hz(s);
      rows.add(row(s) + (h.equals(was) ? "" : "｜" + h));
      was = h;
    }
    boolean less = false;
    while (rows.size() > 1 && size(rows) > room) {
      rows.remove(0);
      less = true;
    }
    if (less) {
      String h = "｜" + hz(new ArrayList<>(last).get(last.size() - rows.size()));
      if (!rows.get(0).endsWith(h) && size(rows) + h.length() <= room) rows.set(0, rows.get(0) + h);
    }
    o.add("最近 " + rows.size() + " 次（上屏/该有｜每帧隔多久：中位 P90 P99 最长，毫秒）");
    o.addAll(rows);
    o.addAll(tail);
    return o;
  }

  private static String row(Slide s) {
    String w = whys(s.why, 3);
    return s.n + ") " + one(s.ms / 1000.0) + " 秒 " + s.got + "/" + s.want + "｜" + one(s.p50) + " " + one(s.p90) + " " + one(s.p99) + " " + one(s.max)
        + (w.isEmpty() ? "" : "｜" + w) + (s.drop > 0 ? "｜丢 " + s.drop : "") + (s.unknown > 0 ? "｜不明 " + s.unknown : "") + (s.cut ? "｜太长，只算了后面" : "");
  }

  /** 滑动测试那一页的表：名字、数字 */
  String[][] table() {
    Slide s = last.peekLast();
    double lat = latency();
    return new String[][] {
        {"少了的画面", one(lost()) + "%（" + miss + " / " + want + "）"},
        {"上屏的帧", got + " 帧" + (real > 0 ? "，手机丢了 " + drop : "，手机丢没丢拿不到")},
        {"两帧隔多久", "中位 " + one(median(p50)) + "，P99 " + one(p99()) + "，最长 " + one(max) + " 毫秒"},
        {"隔得太久", late + " 次" + (late > 0 ? "：" + whys() : "")},
        {"手指动到画面动", lat < 0 ? "拿不到" : one(lat) + " 毫秒"},
        {"刷新率", s == null ? "拿不到" : hz(s)},
        {"时刻从哪来", real == slides ? "手机说的真正上屏的时刻" : "手机没说，按交给手机的时刻算"},
    };
  }

  private static int size(List<String> l) {
    int n = 0;
    for (String s : l) n += s.length() + 1;
    return n;
  }

  private static String ms(double v) {
    return v < 0 ? "拿不到" : one(v);
  }

  static String one(double v) {
    String s = String.format(Locale.ROOT, "%.1f", v);
    return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
  }
}
