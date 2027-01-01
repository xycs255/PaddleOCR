package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 滑动测试的「比一比」：同一次开机里把一个设置来回换，旧、新、新、旧各滑一段，按每一下滑动算差别是不是碰巧。
 * 分两次开机比看不出 1–2 点的好处：v170 的日志里，什么都没变，每边 8 下也会差 5.8 点。换值、滑动在 {@link SlideTest}，这里只有项目、算账、写话。
 * 纯 Java，不碰安卓。
 */
final class SlideCompare {
  static final String TITLE = "比一比";
  /** last.log 里的开头 */
  static final String PREFIX = "滑动比一比：";
  /** 摘要里最多多少个字 */
  static final int MAX = 700;
  static final int ROUNDS = 3;
  /** 一轮四段：是不是新的 */
  static final boolean[] ORDER = {false, true, true, false};
  static final int SHUFFLES = 2000;
  /** 一段里去掉第一下以后至少要有几下 */
  static final int LEAST = 5;

  /** 能来回换的一样。path = null 是渲染器的（{@link VmGfx#tune}），不然是虚拟机里的一个文件 */
  static final class Item {
    final String id, title, say, key, path, where, ask;
    final String[] name;
    final int[] value;

    /** name、value：旧的、新的。ask = 文件里没有这个数时怎么说；where = 想一直用它，去哪里开 */
    Item(String id, String title, String say, String key, String path, String[] name, int[] value, String where, String ask) {
      this.id = id;
      this.title = title;
      this.say = say;
      this.key = key;
      this.path = path;
      this.name = name;
      this.value = value;
      this.where = where;
      this.ask = ask;
    }

    /** 读出来。脚本已经是 root 在跑（{@link GuestShell#line}） */
    String readScript() {
      return "cat " + path;
    }

    String writeScript(int v) {
      return "echo " + v + " > " + path + "; cat " + path;
    }
  }

  static final Item PICK = new Item("pick", "缓冲挑法", "送显时先挑手机真的用完了的缓冲、不够再多备一块，和以前只有三块、总挑第一块空的比", "pick_old", null,
      new String[] {"以前的", "新的"}, new int[] {1, 0}, "新的本来就是默认的。以前的更好，就关掉开发者选项「送显多备一块缓冲」", "");
  static final Item PIN = new Item("pin", "虚拟机的核固定在手机的核上", "1 是换线程时留在原来的核上，2 是一直固定着，会用上大核，更费电", "cohost_pin", "/sys/module/kernel/parameters/cohost_pin",
      new String[] {"1", "2"}, new int[] {1, 2}, "启动参数里写 cohost_pin=1 或 cohost_pin=2", "内核里没有它");
  static final Item MARGIN = new Item("margin", "给手机合成留的时间", "每次刷新提前几毫秒交给手机。「自动」按手机真正收画面的时刻和最近几秒的快慢自己定，留太多也会错过", "vsync_margin_us", null,
      new String[] {"固定 3 毫秒", "自动"}, new int[] {3000, 0}, "自动本来就是默认的；固定 3 毫秒真的更好，把结果发来再改", "");
  static final Item SHARE = new Item("share", "应用优先用核", "核不够用时，正在用的应用多分一点。画面合成和系统服务会相对变慢，所以也可能更卡", "cpu.shares", "/dev/cpuctl/top-app/cpu.shares",
      new String[] {"1024", "4096"}, new int[] {1024, 4096}, "4096 是开发者选项「应用优先用核」；1024 是系统本来的，不用动", "虚拟机里没有这个文件。安卓 10、11 没有给正在用的应用单独分组，别的系统可能放在别处");
  static final List<Item> ITEMS = Collections.unmodifiableList(Arrays.asList(PICK, SHARE, PIN, MARGIN));

  // ---- 真的用上了没有 ----

  /** 要 root。allowed 只有 cohost_pin=2 时才是新的 */
  static final String PIN_COUNTS = "grep '^pin mode ' /proc/cohost; echo cpus=$(grep -c ^processor /proc/cpuinfo)";
  /** 格式见补丁 0154 的 cohost_stat_show() */
  private static final Pattern PINS = Pattern.compile("pin mode -?\\d+ err (\\d+) allowed (?:0x)?([0-9a-f]+) sets (\\d+) fails (\\d+) (?s:.*)cpus=(\\d+)");
  /** android/gfx/vmbuf_ahb.cpp：一共交出去几帧，其中几帧是直接送的 */
  private static final Pattern SENT = Pattern.compile(" swap=(\\d+) .*present_direct=(\\d+)");

  /** 这一段里，换上去的数为什么等于没用；null = 用上了，或者这一项不用看。before、after 是 {@link SlideTest.Knobs#counts} 在一段前后答的 */
  static String unused(Item i, int value, String before, String after) {
    if (i != PICK && i != PIN) return null;
    Matcher a = (i == PICK ? SENT : PINS).matcher(before), b = (i == PICK ? SENT : PINS).matcher(after);
    if (!a.find() || !b.find()) return "看不出它有没有用上";
    if (i == PICK) {
      long all = Long.parseLong(b.group(1)) - Long.parseLong(a.group(1)), direct = Long.parseLong(b.group(2)) - Long.parseLong(a.group(2));
      if (direct <= 0) return "「直接送手机的合成器」开着，但没有在用，画面都画在窗口上（原因看日志）";
      return direct * 10 < all * 9 ? "滑到一半，「直接送手机的合成器」退回画窗口了（原因看日志）" : null;
    }
    if (!b.group(1).equals("0")) return "手机不让固定（错误 " + b.group(1) + "）";
    int may = Long.bitCount(Long.parseUnsignedLong(b.group(2), 16)), cpus = Integer.parseInt(b.group(5));
    if (value == 2 && may < cpus) return "手机现在只让用 " + may + " 个核，不够虚拟机的 " + cpus + " 个，没法一直固定着";
    long sets = Long.parseLong(b.group(3)) - Long.parseLong(a.group(3)), fails = Long.parseLong(b.group(4)) - Long.parseLong(a.group(4));
    return sets <= 0 || fails * 2 >= sets ? "这一段里没有固定成（试了 " + sets + " 次，失败 " + fails + " 次）" : null;
  }

  // ---- 一下滑动 ----

  static final class Swipe {
    /** 第几下（一段里的），同一位置的动作是一样的 */
    int pos;
    /** 渲染器数的第几次按下 */
    int n;
    boolean neu;
    double want, miss;
    /** 画完比期限晚几毫秒，中位、九成；老的渲染器不说，是 NaN */
    double late = Double.NaN, late90 = Double.NaN;
    /** 跟着手机的 vsync */
    boolean locked;
  }

  /** 渲染器给的一行（不带 {@link SlideLog#PREFIX}）；认不出来是 null。v174 起有 miss2 和三种新的数，老的用老的数法 */
  static Swipe parse(String line) {
    try {
      Map<String, String> m = new HashMap<>();
      for (String kv : line.trim().split(" ")) {
        int i = kv.indexOf('=');
        if (i > 0) m.put(kv.substring(0, i), kv.substring(i + 1));
      }
      Swipe s = new Swipe();
      s.n = Integer.parseInt(m.get("n"));
      if (m.get("miss2") != null) {
        s.miss = Integer.parseInt(m.get("miss2"));
        s.want = Integer.parseInt(m.get(m.get("want2") != null ? "want2" : "want"));
      } else {
        s.want = Integer.parseInt(m.get("want"));
        s.miss = Math.max(Integer.parseInt(m.get("miss")), s.want - Integer.parseInt(m.get("got")) - Integer.parseInt(m.get("unk")));
      }
      String l = m.get("late");
      if (l != null && l.indexOf(',') > 0) {  // 老的行里 late 是迟到了几次，没有逗号
        s.late = Double.parseDouble(l.substring(0, l.indexOf(',')));
        s.late90 = Double.parseDouble(l.substring(l.indexOf(',') + 1));
      }
      s.locked = m.get("pace") != null && m.get("pace").startsWith("locked,");
      return s;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** 一段里的：第一下丢掉（刚换值，还没稳下来）。中间少了一行也不会串位，按渲染器数的次序对位置。不够 {@link #LEAST} 下是 null */
  static List<Swipe> segment(List<String> raw, boolean neu) {
    List<Swipe> o = new ArrayList<>();
    int first = -1;
    for (String l : raw) {
      Swipe s = parse(l);
      if (s == null) continue;
      if (first < 0) first = s.n;
      s.pos = s.n - first;
      s.neu = neu;
      if (s.pos > 0 && s.want > 0) o.add(s);
    }
    return o.size() < LEAST ? null : o;
  }

  // ---- 是不是碰巧 ----

  /** 一批滑动、一边的，算出一个数 */
  interface Stat {
    double of(List<Swipe> l);
  }

  static final Stat LOST = l -> {
    double w = 0, m = 0;
    for (Swipe s : l) {
      w += s.want;
      m += s.miss;
    }
    return w == 0 ? 0 : 100 * m / w;
  };

  static final Stat LATE = l -> {
    List<Double> v = new ArrayList<>();
    for (Swipe s : l) if (!Double.isNaN(s.late)) v.add(s.late);
    return mid(v);
  };

  static final Stat LATE90 = l -> {
    List<Double> v = new ArrayList<>();
    for (Swipe s : l) if (!Double.isNaN(s.late90)) v.add(s.late90);
    return mid(v);
  };

  /** 中位数，偶数个取中间两个的平均；一个也没有是 NaN */
  private static double mid(List<Double> v) {
    if (v.isEmpty()) return Double.NaN;
    Collections.sort(v);
    int n = v.size();
    return (v.get((n - 1) / 2) + v.get(n / 2)) / 2;
  }

  /** 两边各是多少；bound = 其实一样时，一百次里九十五次差不过这么多 */
  static final class Diff {
    final double was, now, bound;

    Diff(double was, double now, double bound) {
      this.was = was;
      this.now = now;
      this.bound = bound;
    }

    /** 不是碰巧 */
    boolean real() {
      return Math.abs(now - was) > bound + 1e-9;
    }
  }

  /**
   * 把「旧、新」的标签打乱 {@link #SHUFFLES} 次，看碰巧能差多少。只在同一个位置的几下之间打乱：快甩和慢拖本来就不一样，混在一起打乱会把动作的差别也当成碰巧。
   * 种子是固定的，同样的数据算出来总是一样。有一边没有数就是 null
   */
  static Diff diff(List<Swipe> all, Stat f) {
    List<Swipe> a = new ArrayList<>(), b = new ArrayList<>();
    for (Swipe s : all) (s.neu ? b : a).add(s);
    double was = f.of(a), now = f.of(b);
    if (a.isEmpty() || b.isEmpty() || Double.isNaN(was) || Double.isNaN(now)) return null;
    Map<Integer, List<Swipe>> at = new java.util.TreeMap<>();
    for (Swipe s : all) at.computeIfAbsent(s.pos, k -> new ArrayList<>()).add(s);
    Random r = new Random(174);
    double[] d = new double[SHUFFLES];
    int n = 0;
    for (int k = 0; k < SHUFFLES; k++) {
      a.clear();
      b.clear();
      for (List<Swipe> l : at.values()) {
        int neu = 0;
        for (Swipe s : l) if (s.neu) neu++;
        List<Swipe> x = new ArrayList<>(l);
        Collections.shuffle(x, r);
        b.addAll(x.subList(0, neu));
        a.addAll(x.subList(neu, x.size()));
      }
      double v = f.of(b) - f.of(a);
      if (!Double.isNaN(v)) d[n++] = Math.abs(v);
    }
    if (n == 0) return null;
    Arrays.sort(d, 0, n);
    return new Diff(was, now, d[Math.min(n - 1, (int) Math.ceil(n * 0.95) - 1)]);
  }

  // ---- 一次比较（最多三轮） ----

  final Item item;
  /** 哪一次开机的（{@link VmEngine#thisBoot}）：重开、重启过就不能接着加 */
  final Object boot;
  final List<Swipe> all = new ArrayList<>();
  int rounds;
  /** 直接送显时等缓冲：旧、新各几次、几毫秒；拿不到是 null */
  long[] stuck;
  /** 开始以前的值；换回去了没有，没换回去是怎么回事 */
  int orig;
  String left = "";

  SlideCompare(Item item, Object boot) {
    this.item = item;
    this.boot = boot;
  }

  private static String num(double v) {
    return SlideLog.one(Math.abs(v) < 0.05 ? 0 : v);
  }

  private int count(boolean neu) {
    int n = 0;
    for (Swipe s : all) if (s.neu == neu) n++;
    return n;
  }

  /** 「旧」是哪个：用项目自己的叫法 */
  private String was() {
    return "「" + item.name[0] + "」";
  }

  private String now() {
    return "「" + item.name[1] + "」";
  }

  /** 一句话 */
  String verdict() {
    Diff d = diff(all, LOST);
    if (d == null) return "没有比成";
    String each = "每 100 次刷新少的新画面，" + was() + " " + num(d.was) + " 次，" + now() + " " + num(d.now) + " 次";
    if (!d.real()) return "看不出差别：" + each + "。这么多下只能看出 " + num(d.bound) + " 次以上的差";
    return (d.now < d.was ? now() : was()) + "更顺：" + each + "，差得比碰巧（" + num(d.bound) + "）多";
  }

  /** 表：名字、数字 */
  List<String[]> table() {
    List<String[]> o = new ArrayList<>();
    Diff d = diff(all, LOST);
    if (d == null) return o;
    o.add(new String[] {"少了的画面", was() + num(d.was) + "%，" + now() + num(d.now) + "%；" + chance(d)});
    Diff l = diff(all, LATE), l9 = diff(all, LATE90);
    if (l != null && l9 != null) o.add(new String[] {"画完比期限晚", was() + "中位 " + num(l.was) + "、九成 " + num(l9.was) + "，" + now() + "中位 " + num(l.now) + "、九成 " + num(l9.now) + " 毫秒，负的是提前；中位数" + chance(l)});
    if (stuck != null) o.add(new String[] {"送显等缓冲", was() + stuck[0] + " 次 " + stuck[1] + " 毫秒，" + now() + stuck[2] + " 次 " + stuck[3] + " 毫秒"});
    o.add(new String[] {"比了多少", rounds + " 轮，" + was() + count(false) + " 下，" + now() + count(true) + " 下"});
    return o;
  }

  private static String chance(Diff d) {
    return (d.real() ? "差得比碰巧多" : "看不出差别") + "（碰巧能差 " + num(d.bound) + "）";
  }

  /** 换的这个数根本没用上时的一句，不然是空的 */
  private String idle() {
    if (item != MARGIN) return "";
    for (Swipe s : all) if (s.locked) return "";
    return "这几次虚拟机都没有跟着手机的 vsync，这个数没有用上，结果不算数";
  }

  /** 表下面要说的 */
  List<String> notes() {
    List<String> o = new ArrayList<>();
    if (!left.isEmpty()) o.add(left);
    if (!idle().isEmpty()) o.add(idle());
    o.add("比的时候系统自己越来越顺（比如刚开完机），会偏向说「" + item.name[1] + "」更顺");
    o.add("就算两边一样，比二十次也会有一次碰巧说有差别：说有差别的，再比一轮还是这样才信");
    o.add("默认的设置没有改。想一直用：" + item.where);
    return o;
  }

  /** 日志里 {@link #PREFIX} 开头的一行是不是要给人看的（结果、比不了、没换回去），不是每换一段记的那种 */
  static boolean told(String line) {
    return line.contains("每 100 次刷新少") || line.contains("没有换回") || line.contains("这次比不了") || line.contains("这台换不了");
  }

  /** 记进日志的一行 */
  String line() {
    StringBuilder b = new StringBuilder(PREFIX).append(item.title).append("（").append(item.key).append(' ').append(item.value[0]).append('/').append(item.value[1]).append("）：").append(verdict()).append("。");
    for (String[] r : table()) b.append(r[0]).append(' ').append(r[1]).append("；");
    if (!idle().isEmpty()) b.append(idle()).append("；");
    return b.append(left).toString();
  }

  /** 存起来的，给界面看、复制 */
  static final class Shown {
    long time;
    String title, verdict, set, text;
    final List<String[]> rows = new ArrayList<>();
    final List<String> notes = new ArrayList<>();

    /** 第一行是什么时候，后面是 {@link SlideCompare#text}；坏的是 null */
    static Shown load(String s) {
      if (s == null) return null;
      try {
        Shown o = new Shown();
        int n = s.indexOf('\n');
        o.time = Long.parseLong(s.substring(0, n));
        o.text = s.substring(n + 1);
        String[] l = o.text.split("\n");
        o.title = l[0];
        o.verdict = l[1];
        o.set = l[2];
        for (int i = 3; i < l.length; i++) {
          int t = l[i].indexOf('\t');
          if (t < 0) o.notes.add(l[i]);
          else o.rows.add(new String[] {l[i].substring(0, t), l[i].substring(t + 1)});
        }
        return o;
      } catch (RuntimeException e) {
        return null;
      }
    }

    String copy(String device) {
      return "==" + TITLE + "==\n" + device + "\n" + new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(new java.util.Date(time)) + " " + text.replace('\t', '：');
    }
  }

  /** 复制、存起来的全文：第一行是标题，第二行是结论 */
  String text(String head) {
    StringBuilder b = new StringBuilder(item.title).append('\n').append(verdict()).append('\n').append(head).append('\n');
    for (String[] r : table()) b.append(r[0]).append('\t').append(r[1]).append('\n');
    for (String s : notes()) b.append(s).append('\n');
    return b.toString();
  }
}
