package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「和真机对比」的判定，纯文字逻辑，不依赖 Android。同一个程序（vmgap、NearBenchActivity）跑三种：{@link #IDLE} 手机，虚拟机关着；
 * {@link #BUSY} 手机，虚拟机开着；{@link #VM} 虚拟机里。每轮的数进 {@link #add}，{@link #render} 给出每项的倍数和过没过线。
 *
 * <p>过没过线只看「虚拟机 / 空手机」：虚拟机开着时整套客户机安卓在后台占核、占内存、抬温度，拿那时的手机当真机，差距会显得小。
 * 「虚拟机 / 开着虚拟机的手机」是同一轮里挨着跑的两个数，也写出来，只用来看差距里有多少是发热和抢核。
 * 两个手机基线差得多就写一句。帧数不够、验收线落在数自己跳动的范围里时不判过没过，只写「不稳」，要多跑几轮。
 */
final class GapScore {
  static final int PASS = 0, FAIL = 1, NOISY_MARK = 2, NONE = 3;
  static final String[] MARK = {"过线", "没过", "不稳", "没判"};
  /** 哪一种跑法 */
  static final int IDLE = 0, BUSY = 1, VM = 2;
  private static final String[] SIDE = {"手机（空）", "手机（虚拟机开着）", "虚拟机"};
  /** 虚拟机至少几轮、空手机至少几轮才判 */
  static final int MIN_ROUNDS = 3, MIN_IDLE = 2;
  /** 漏帧、长帧：两边各要累计这么多帧才判。0.1 个百分点在一万帧里才是 10 帧 */
  static final long MIN_FRAMES = 3000, MIN_FRAMES_BIG = 10000;
  /** 两个手机基线差多少要写明 */
  static final double DRIFT = 0.03;
  /** 没报上来的帧超过这么多，滑动几项不算数：丢报多半就在卡的那一刻 */
  static final double MAX_UNSEEN = 0.01;
  /** 比值的相对离散（四分位距的一半 / 中位数）超过它，而且线就落在这个范围里，算不稳 */
  static final double NOISY = 0.03;

  /** 一项的验收线：倍数不超过 ratio，或者绝对差不超过 slack（本来就很小、人感觉不到的不苛求倍数）；cap > 0 时虚拟机还必须不超过 cap */
  static final class Line {
    final String key, name, unit;
    final double ratio, slack, cap;
    /** 两边量的不是一回事：数照样列，不判，写这句原因 */
    String cannot = "";
    /** 知道哪边占便宜、又去不掉的：每次都写在这一行后面 */
    String note = "";
    /** 同一项去掉说不清的那一段：它没过，这一项就不能算过线。不单独列 */
    Line rest;

    Line(String key, String name, String unit, double ratio, double slack, double cap) {
      this.key = key;
      this.name = name;
      this.unit = unit;
      this.ratio = ratio;
      this.slack = slack;
      this.cap = cap;
    }

    Line cannot(String s) {
      cannot = s;
      return this;
    }

    Line note(String s) {
      note = s;
      return this;
    }

    Line rest(String key) {
      rest = new Line(key, name, unit, ratio, slack, cap);
      return this;
    }

    boolean bigger() {
      return unit.equals("MB/s") || unit.equals("Mops") || unit.equals("fps");
    }
  }

  /** 虚拟机的 FLUSH 请求在内核的磁盘驱动里什么也不做（ubd_kern.c：没有 io_desc，轮不到 do_io）。真会落盘以后把两处 cannot 去掉 */
  private static final String NO_FLUSH = "虚拟机里的落盘现在不会真写到手机闪存，不能比";
  private static final String BIG_APK = "手机这边用的是大安装包，会偏慢，实际差距比这里大";
  private static final String TOUCH_END = "虚拟机这边算到画面交给手机为止，没算手机 GPU 把它画完，会略微低估";

  /** 排在前面的是用户最能感觉到的。数字的来历见 android/docs/phone-gap.md */
  static final Line[] LINES = {
    // 应用（NearBenchActivity，同一个 APK）
    new Line("cold_p50", "冷启动", "ms", 1.20, 50, 0).rest("cold_rest_p50").note(BIG_APK),
    new Line("cold_heavy_p50", "冷启动（重）", "ms", 1.25, 80, 0).rest("cold_heavy_rest_p50").note(BIG_APK),
    new Line("hot_p50", "进程在时开界面", "ms", 1.25, 17, 0),
    new Line("scroll_miss", "滑动漏帧", "pct", 0, 1.0, 0),
    new Line("scroll_big", "滑动长帧", "pct", 0, 0.1, 0),
    new Line("scroll_p95", "滑动 P95", "ms", 1.15, 1.5, 0),
    new Line("touch_p50", "触摸到画面", "ms", 0, 8.4, 0).note(TOUCH_END),
    new Line("touch_p95", "触摸到画面 P95", "ms", 0, 16.7, 0).note(TOUCH_END),
    new Line("gl_fill", "GPU 填充", "fps", 1.05, 0, 0),
    new Line("gl_draws", "GPU 多次绘制", "fps", 1.10, 0, 0),
    new Line("video_drop", "视频丢帧", "pct", 0, 0.5, 0),
    new Line("audio_out", "声音输出", "ms", 0, 20, 0),
    // vmgap
    new Line("frame_load_miss", "线程接力漏帧（有后台）", "pct", 0, 1.0, 0),
    new Line("frame_load_big", "线程接力长帧（有后台）", "pct", 0, 0.1, 0),
    new Line("frame_load_p99", "线程接力 P99（有后台）", "ms", 1.15, 1.0, 0),
    new Line("frame_idle_miss", "线程接力漏帧", "pct", 0, 0.3, 0),
    new Line("frame_idle_p99", "线程接力 P99", "ms", 1.15, 0.5, 0),
    new Line("launch_p50", "起新进程", "ms", 1.20, 5, 0),
    new Line("cpu_one", "单核计算", "Mops", 1.03, 0, 0),
    new Line("cpu_all", "全核计算", "Mops", 1.05, 0, 0),
    new Line("mem_copy1", "内存拷贝", "MB/s", 1.05, 0, 0),
    new Line("mem_copy4", "内存拷贝四线程", "MB/s", 1.05, 0, 0),
    new Line("mem_lat", "内存延迟", "ns", 1.10, 0, 0),
    new Line("file_rand4k", "4K 随机读（缓存）", "ns", 1.25, 200, 0),
    new Line("file_sync4k_p50", "4K 写加落盘", "ms", 1.25, 0.5, 0).cannot(NO_FLUSH),
    new Line("file_sync4k_p99", "4K 写加落盘 P99", "ms", 1.50, 5, 0).cannot(NO_FLUSH),
    new Line("file_small", "建删小文件", "us", 1.25, 10, 0),
    new Line("net_rtt_p50", "网络往返", "us", 0, 500, 0),
    new Line("net_rtt_p99", "网络往返 P99", "us", 0, 2000, 0),
    // 本机回环没有真机可比性（真机不经过无线），只看够不够用：不低于 250 MB/s（2 Gbit/s）
    new Line("net_down", "下载", "MB/s", 0, 0, 250),
    new Line("net_up", "上传", "MB/s", 0, 0, 250),
  };

  /** 键 → 跑法 → 每轮一个数 */
  private final Map<String, List<Map<Integer, Double>>> data = new LinkedHashMap<>();
  /** 漏帧这类：键 → 跑法 × 2：一共几次、一共多少帧 */
  private final Map<String, long[]> counts = new LinkedHashMap<>();
  private final List<String> errors = new ArrayList<>();
  /** 每一边滑动时屏幕的刷新率，0 = 不知道 */
  private final double[] hz = new double[3];
  /** 每一边滑动时没报上来的帧占多少，最多的那一轮 */
  private final double[] unseen = new double[3];

  /** 吃一行输出；round 从 0 开始，side = {@link #IDLE} / {@link #BUSY} / {@link #VM}。不是我们的行就不管 */
  void add(String line, int round, int side) {
    int e = line.indexOf("GAP-ERR ");
    if (e >= 0) {
      String s = SIDE[side] + " " + line.substring(e + 8).trim();
      if (errors.size() < 8 && !errors.contains(s)) errors.add(s);
      return;
    }
    int z = line.indexOf("GAP-HZ ");
    if (z >= 0) {
      try {
        hz[side] = Double.parseDouble(line.substring(z + 7).trim());
      } catch (NumberFormatException ignored) {
      }
      return;
    }
    int u = line.indexOf("GAP-DROP ");
    if (u >= 0) {
      String[] f = line.substring(u + 9).trim().split("\\s+");
      try {
        long lost = Long.parseLong(f[0]), all = Long.parseLong(f[1]);
        if (lost >= 0 && all > 0 && lost <= all) unseen[side] = Math.max(unseen[side], (double) lost / all);
      } catch (NumberFormatException | ArrayIndexOutOfBoundsException ignored) {
      }
      return;
    }
    int i = line.indexOf("GAP ");
    if (i < 0) return;
    String[] f = line.substring(i + 4).trim().split("\\s+");
    if (f.length < 3) return;
    Line l = find(f[0]);
    if (l == null || !l.unit.equals(f[2])) return;
    double v;
    long bad = 0, all = 0;
    try {
      v = Double.parseDouble(f[1]);
      if (f.length >= 5) {
        bad = Long.parseLong(f[3]);
        all = Long.parseLong(f[4]);
      }
    } catch (NumberFormatException x) {
      return;
    }
    // 漏帧可以是 0，别的 0 是没量到
    if (Double.isNaN(v) || Double.isInfinite(v) || v < 0 || v == 0 && !l.unit.equals("pct") || bad < 0 || bad > all) return;
    List<Map<Integer, Double>> d = data.computeIfAbsent(f[0], k -> Arrays.asList(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>()));
    if (d.get(side).put(round, v) != null) return;  // 同一轮来了两遍：次数不能加两遍
    if (all > 0) {
      long[] c = counts.computeIfAbsent(f[0], k -> new long[6]);
      c[side * 2] += bad;
      c[side * 2 + 1] += all;
    }
  }

  static Line find(String key) {
    for (Line l : LINES) {
      if (l.key.equals(key)) return l;
      if (l.rest != null && l.rest.key.equals(key)) return l.rest;
    }
    return null;
  }

  static double median(List<Double> v) {
    return at(v, 0.5);
  }

  private static double at(List<Double> v, double p) {
    if (v.isEmpty()) return Double.NaN;
    List<Double> s = new ArrayList<>(v);
    Collections.sort(s);
    double x = p * (s.size() - 1);
    int i = (int) x;
    return i + 1 < s.size() ? s.get(i) + (s.get(i + 1) - s.get(i)) * (x - i) : s.get(i);
  }

  /** 一项的结果。host = 空手机；ratio、diff 都是对它算的 */
  static final class Res {
    Line line;
    int rounds, idle, mark = NONE;
    double host = -1, busy = -1, vm = -1, ratio = Double.NaN, diff = Double.NaN, spread, busyRatio = Double.NaN;
    /** 没判的原因 */
    String why = "";

    /** 两个手机基线差多少，开着虚拟机更慢是正的 */
    double drift() {
      return host > 0 && busy > 0 ? (line.bigger() ? host / busy : busy / host) - 1 : 0;
    }
  }

  private static double over(Line l, double vm, double host) {
    return l.bigger() ? host / vm : vm / host;
  }

  Res result(Line l) {
    Res r = judge(l);
    if (r.mark == NONE) return r;
    double lost = Math.max(unseen[IDLE], unseen[VM]);
    if (l.key.startsWith("scroll_") && lost > MAX_UNSEEN) {
      r.mark = NOISY_MARK;
      r.why = String.format(Locale.ROOT, "有的帧没报上来，手机最多 %.1f%%，虚拟机最多 %.1f%%，多半就是卡的那几帧，数不准", unseen[IDLE] * 100, unseen[VM] * 100);
    }
    if (l.rest != null && r.mark == PASS) {
      Res x = judge(l.rest);
      if (x.mark == FAIL) {
        r.mark = NOISY_MARK;
        r.why = "不算「进程起来到界面开始建」（安装包越大越慢）就没过：" + numbers(x);
      }
    }
    return r;
  }

  private Res judge(Line l) {
    Res r = new Res();
    r.line = l;
    List<Map<Integer, Double>> m = data.get(l.key);
    if (m == null) return r;
    List<Double> h = new ArrayList<>(m.get(IDLE).values()), b = new ArrayList<>(m.get(BUSY).values()), v = new ArrayList<>(m.get(VM).values());
    r.rounds = v.size();
    r.idle = h.size();
    if (!h.isEmpty()) r.host = median(h);
    if (!b.isEmpty()) r.busy = median(b);
    if (!v.isEmpty()) r.vm = median(v);
    if (!l.cannot.isEmpty()) {
      r.why = l.cannot;
      return r;
    }
    List<Double> same = new ArrayList<>();
    for (Map.Entry<Integer, Double> x : m.get(VM).entrySet()) {
      Double y = m.get(BUSY).get(x.getKey());
      if (y != null && y > 0 && x.getValue() > 0) same.add(over(l, x.getValue(), y));
    }
    if (!same.isEmpty()) r.busyRatio = median(same);
    if (v.size() < MIN_ROUNDS) {
      r.why = "虚拟机只有 " + v.size() + " 轮";
      return r;
    }
    if (l.cap > 0) {  // 只看够不够用，不和手机比
      r.mark = l.bigger() ? r.vm >= l.cap ? PASS : FAIL : r.vm <= l.cap ? PASS : FAIL;
      return r;
    }
    // 60 帧的屏幕一帧有两倍的时间，漏得自然少：两边刷新率不同时比出来的不算数
    if (l.key.startsWith("scroll_") && hz[IDLE] > 0 && hz[VM] > 0 && Math.abs(hz[IDLE] / hz[VM] - 1) > 0.1) {
      r.why = String.format(Locale.ROOT, "两边刷新率不同，手机 %.0f Hz，虚拟机 %.0f Hz，没法比", hz[IDLE], hz[VM]);
      return r;
    }
    if (h.size() < MIN_IDLE) {
      r.why = "虚拟机关着时的手机只有 " + h.size() + " 轮";
      return r;
    }
    long[] c = counts.get(l.key);
    if (l.unit.equals("pct") && c != null && c[IDLE * 2 + 1] > 0 && c[VM * 2 + 1] > 0) return pooled(r, c);
    r.diff = l.bigger() ? r.host - r.vm : r.vm - r.host;
    List<Double> q = new ArrayList<>();
    if (r.host > 0 && r.vm > 0) {
      for (double x : v) if (x > 0) q.add(over(l, x, r.host));
      r.ratio = over(l, r.vm, r.host);
      // 两边都在跳：各自的离散合起来
      r.spread = Math.hypot(half(q) / r.ratio, half(h) / r.host);
    }
    boolean byRatio = l.ratio > 0 && r.ratio <= l.ratio, bySlack = l.slack > 0 && r.diff <= l.slack;
    r.mark = byRatio || bySlack ? PASS : FAIL;
    boolean nearRatio = l.ratio > 0 && r.spread > NOISY && Math.abs(r.ratio - l.ratio) < r.spread * r.ratio;
    boolean nearSlack = l.slack > 0 && Math.abs(r.diff - l.slack) < Math.hypot(half(v), half(h));
    // 离线还有多远，比数自己跳动的幅度小：说不准。另一条线稳稳过了的不算
    boolean sure = byRatio && !nearRatio || bySlack && !nearSlack;
    if (!sure && (nearRatio || nearSlack)) {
      r.mark = NOISY_MARK;
      r.why = "几轮差得多，离线又近，要多跑几轮";
    }
    return r;
  }

  /** 四分位距的一半 */
  private static double half(List<Double> v) {
    return (at(v, 0.75) - at(v, 0.25)) / 2;
  }

  /**
   * 漏帧、长帧：几轮的帧加在一起数。一轮里多一两帧就能跨过 0.1 个百分点，所以总数不够写不稳，差值离线不到两倍误差的写不稳。
   * 误差按每帧各自独立算；长帧常常扎堆，真的误差比这大，所以宁可多写几个「不稳」。
   */
  private static Res pooled(Res r, long[] c) {
    long hb = c[IDLE * 2], hn = c[IDLE * 2 + 1], vb = c[VM * 2], vn = c[VM * 2 + 1], need = r.line.key.endsWith("_big") ? MIN_FRAMES_BIG : MIN_FRAMES;
    r.host = 100.0 * hb / hn;
    r.vm = 100.0 * vb / vn;
    if (c[BUSY * 2 + 1] > 0) r.busy = 100.0 * c[BUSY * 2] / c[BUSY * 2 + 1];
    r.diff = r.vm - r.host;
    r.busyRatio = Double.NaN;
    if (Math.min(hn, vn) < need) {  // 有数，只是说不准：写不稳，不硬判
      r.mark = NOISY_MARK;
      r.why = "帧数不够，手机 " + hn + "，虚拟机 " + vn + "，要 " + need;
      return r;
    }
    // 0 次也有误差：当成多一次来算
    double x = (hb + 1.0) / (hn + 2), y = (vb + 1.0) / (vn + 2), err = 200 * Math.sqrt(x * (1 - x) / hn + y * (1 - y) / vn);
    r.mark = Math.abs(r.diff - r.line.slack) < err ? NOISY_MARK : r.diff <= r.line.slack ? PASS : FAIL;
    if (r.mark == NOISY_MARK) r.why = "离线太近，这么多帧还说不准";
    return r;
  }

  private static String num(double v, String unit) {
    if (v < 0) return "-";
    if (unit.equals("ns") && v >= 1000) return String.format(Locale.ROOT, "%.1fus", v / 1000);
    if (unit.equals("us") && v >= 1000) return String.format(Locale.ROOT, "%.1fms", v / 1000);
    String u = unit.equals("pct") ? "%" : unit;
    return String.format(Locale.ROOT, v >= 100 ? "%.0f%s" : v >= 1 ? "%.1f%s" : "%.2f%s", v, u);
  }

  static String lineText(Line l) {
    if (l.cap > 0) return (l.bigger() ? "≥" : "≤") + num(l.cap, l.unit);
    String s = l.ratio > 0 ? String.format(Locale.ROOT, "≤%.2f 倍", l.ratio) : "";
    String more = l.unit.equals("pct") ? String.format(Locale.ROOT, "%.1f 个百分点", l.slack) : num(l.slack, l.unit);
    if (l.slack > 0) s += s.isEmpty() ? "最多多 " + more : "或多 " + more + " 以内";
    return s;
  }

  /** 有数的项，先列没过的，再是不稳、过线、没判 */
  List<Res> results() {
    List<Res> all = new ArrayList<>(), out = new ArrayList<>();
    for (Line l : LINES) all.add(result(l));
    for (int k : new int[] {FAIL, NOISY_MARK, PASS, NONE}) for (Res r : all) if (r.mark == k && r.rounds + r.idle > 0) out.add(r);
    return out;
  }

  /** 一句话的结论 */
  String summary() {
    int[] n = new int[4];
    for (Res r : results()) n[r.mark]++;
    if (n[PASS] + n[FAIL] + n[NOISY_MARK] == 0) return "还没有能判的，量到 " + n[NONE] + " 项";
    return "过线 " + n[PASS] + " 项，没过 " + n[FAIL] + " 项，不稳 " + n[NOISY_MARK] + " 项" + (n[NONE] > 0 ? "，没判 " + n[NONE] + " 项" : "");
  }

  /** 「真机 100 ms，虚拟机 132 ms，1.32 倍」；没有的那一边写「-」。越大越好的也写成慢几倍 */
  static String numbers(Res r) {
    StringBuilder sb = new StringBuilder("真机 ").append(num(r.host, r.line.unit)).append("，虚拟机 ").append(num(r.vm, r.line.unit));
    if (r.line.cap > 0) return sb.toString();
    if (!Double.isNaN(r.ratio)) sb.append(String.format(Locale.ROOT, "，%.2f 倍", r.ratio));
    else if (!Double.isNaN(r.diff)) sb.append(String.format(Locale.ROOT, "，%s %.2f 个百分点", r.diff < 0 ? "少" : "多", Math.abs(r.diff)));
    return sb.toString();
  }

  /** 开着虚拟机时手机自己变了多少；没有是空串 */
  String drift() {
    StringBuilder b = new StringBuilder();
    for (Res r : results())
      if (r.line.cap <= 0 && !r.line.unit.equals("pct") && Math.abs(r.drift()) > DRIFT)
        b.append(b.length() == 0 ? "" : "、").append(String.format(Locale.ROOT, "%s %+.0f%%", r.line.name, r.drift() * 100));
    return b.length() == 0 ? "" : "虚拟机开着时手机自己也变了：" + b + "（正的是变慢）。这部分是抢核、内存和发热";
  }

  List<String> errors() {
    return errors;
  }

  /** 每项一行，先列没过的 */
  String render() {
    StringBuilder sb = new StringBuilder("虚拟机 / 虚拟机关着时的手机：").append(summary()).append('\n');
    for (Res r : results()) {
      sb.append(MARK[r.mark]).append(' ').append(r.line.name).append("：").append(numbers(r));
      if (!Double.isNaN(r.ratio) && r.line.cap <= 0) sb.append(String.format(Locale.ROOT, "（±%.0f%%）", r.spread * 100));
      if (!Double.isNaN(r.busyRatio) && r.line.cap <= 0) sb.append(String.format(Locale.ROOT, "，对开着虚拟机的手机 %.2f 倍", r.busyRatio));
      sb.append("，线 ").append(lineText(r.line)).append("，").append(r.idle).append('+').append(r.rounds).append(" 轮");
      if (!r.why.isEmpty()) sb.append("（").append(r.why).append("）");
      if (!r.line.note.isEmpty()) sb.append("。").append(r.line.note);
      sb.append('\n');
    }
    if (!drift().isEmpty()) sb.append(drift()).append('\n');
    for (String e : errors) sb.append("出错：").append(e).append('\n');
    return sb.toString();
  }
}
