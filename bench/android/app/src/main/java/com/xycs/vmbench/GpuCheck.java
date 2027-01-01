package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通测试：一次点击，两步。先在手机上直接跑 gpu-hello（驱动本身能不能用这块 GPU），再开一次只跑自检就关的同址虚拟机
 * （kgslpt-selftest 测转发，gpu-hello 在虚拟机里再画一遍）。两步用的是同一个程序、同一个驱动，对着看就知道问题出在驱动还是转发。
 *
 * <p>和 {@link CohostCheck} 一样：单独起进程，不走正式开机，不碰这台的 /data，不写 last.log，不动任何设置。**通过也不会自动打开直通**，
 * 虚拟机里打印的字只当参考。
 *
 * <p>「字形图三分钟」走同样的两步，只是 gpu-hello 不测别的，单看画字、画透明层会不会花（texels.h 的 tx_plan）。v175 在手机上查到了原因：驱动没写的一个
 * 寄存器（0x88f0）里留着别的程序的 1。所以先故意留一个 1，看没改过的坏不坏、改过的坏不坏，几秒就有结论；再照平时的样子画一会，看还有没有别的原因。
 * 「分块快不快」只在手机上量，不开虚拟机：见 {@link GpuSpeed}。
 * 结果各存一份。这里只有流程、读输出、判定和存盘，不依赖 Android；单测里换成假的 {@link Host}。
 */
final class GpuCheck {
  static final String TITLE = "GPU 直通测试", FILE = "gpucheck.txt";
  static final String GLYPH_TITLE = "字形图三分钟", GLYPH_FILE = "gpuglyph.txt";
  /** 做的是哪一种：平常的、「字形图三分钟」、「分块快不快」 */
  static final int STD = 0, GLYPH = 1, SPEED = 2;
  private static final String[] KINDS = {"", "glyph", "speed"};
  /** 「字形图三分钟」手机上、虚拟机里各画多久。分胜负只要十来秒，剩下的用来找别的原因（为什么是这么久，见 texels.h 的 tx_plan） */
  static final int[] GLYPH_MS = {90_000, 60_000};
  /** 没过时接下来怎么办：提示、通知、结果页、打开直通的确认框里都用它 */
  static final String DONT = "先别打开「" + GpuPass.TITLE + "」";
  static final int OK = 0, FAIL = 1, TIMEOUT = 2, SKIP = 3;
  static final String[] MARK = CohostCheck.MARK;
  static final int PHONE = 0, VM = 1;
  static final String[] NAME = {"手机上", "虚拟机里"};
  /** 摘要里最多这么多字 */
  static final int BUDGET = 5000, MIN_BUDGET = 1200, BRIEF = 800;
  private static final int MAX_LINES = 200, MAX_LAST = 8;

  /** 手机上那步 / 虚拟机那步最多这么久；虚拟机说测完以后再等这么久就停掉它。虚拟机里两个程序自己各有 60、120 秒的限制，画字形图的再加上它画的时间（vinit.c） */
  static final long PHONE_MS = 260_000, VM_MS = 6 * 60_000L, OFF_MS = 20_000;

  // ---------------------------------------------------------------- 一步的结果

  static final class Part {
    int state = SKIP;
    String why = "";
    long ms;
    /** 测试程序和内核说的、值得留下的行（清洗过） */
    final List<String> lines = new ArrayList<>();
  }

  private static final Pattern STEP = Pattern.compile("^(GPU|G2) (\\S+) (PASS|FAIL|SKIP)(?: (.*))?$");
  private static final Pattern DONE = Pattern.compile("^(GPU|G2) done pass=(\\d+) fail=(\\d+) skip=(\\d+)");
  private static final Pattern KEEP = Pattern.compile("^(?:vinit: (?:gpu|VMGPU|kgslpt: |没有 /dev/dma_heap)|kgslpt|vmbuf|cohost: policy|WARNING: |CANNOT LINK|linker64?: |Unknown kernel command line)");

  /** 内核按命令、按失败种类一行行列的计数：行多，都通过时没什么可看 */
  private static final Pattern COUNTER = Pattern.compile("^vinit: kgslpt: (?:cmd|unknown|window) ");

  /** 分块渲染对照表、字形图里的一格（gpu-hello 的 matrix.h、texels.h） */
  private static boolean cell(String step) {
    return step.startsWith("speed.") || step.startsWith("tiles.") && !step.equals("tiles.gmem") && !step.equals("tiles.matrix") && !step.equals(TEXELS);
  }

  /** 字形图和离屏层的结论那一行 */
  private static final String TEXELS = "tiles.texels";
  private static final Pattern KV = Pattern.compile("(?:^| )([a-z]+)=(\\S+)");
  private static final String[][] TEX_NAMES = {{"layer.sysmem", "离屏层（不分块）"}, {"glyph.sysmem", "字形图（不分块）"}, {"layer", "离屏层（分块）"}, {"glyph", "字形图（分块）"},
      {"layer.raw", "离屏层（没改过的）"}, {"glyph.raw", "字形图（没改过的）"}, {"mix.raw", "轮着画（没改过的）"}, {"mix.fix", "轮着画（改过的）"}, {"mix.busy", "轮着画（没改过的，旁边也在画）"}, {"mix.sysmem", "轮着画（不分块）"},
      {"plant.fix", "先留了坏值再画（改过的）"}, {"long", "照平时画"}, {"long.busy", "照平时画，旁边不停地留坏值"},
      // 上面 .raw、mix 那几个只有 v175 的结果里有，下面四个只有 v174 的有
      {"layer.alone", "离屏层（分块，旁边没有别的在画）"}, {"glyph.alone", "字形图（分块，旁边没有别的在画）"}, {"layer.pause", "离屏层（分块，画画停停）"}, {"glyph.pause", "字形图（分块，画画停停）"}};
  /** 坏了当场查出来像什么（texels.h 的 tx_look）。连着三次一样才算数 */
  private static final String[][] TEX_SAY = {{"skip", "没画到字的地方漏了没写，留着上一帧的画面"}, {"ref", "拿来比的底稿自己变了，是内存或 CPU 那边的问题，画得对不对说不准"}, {"early", "没画完就说画完了"}, {"late", "说画完了，内容过一会才到内存"}, {"healed", "过一会自己就好了"},
      {"cache", "CPU 看到的是旧的缓存"}, {"idle", "要等 GPU 全停下来才对"}, {"flush", "GPU 又动了一次那张图，CPU 才看到对的，像是没写到内存"}, {"map", "GPU 那边是对的，CPU 看到的一直不对"}, {"cut", "GPU 画到一半没画完就停了"}, {"wrote", "写进内存的就是错的，重画就好"},
      {"draw", "重画还是错"}, {"unsure", "没查出来"}};
  private static final Pattern HIT = Pattern.compile("^tiles\\.hit(\\d)");

  /** 某一格那一行里的一项；没有那一行、没有这一项都是空串 */
  static String value(Part p, String step, String key) {
    for (String l : p.lines) {
      Matcher m = STEP.matcher(l);
      if (!m.find() || !m.group(2).equals(step) || m.group(4) == null) continue;
      Matcher k = KV.matcher(m.group(4));
      while (k.find()) if (k.group(1).equals(key)) return k.group(2);
    }
    return "";
  }

  /** Turnip 从来不写的那几个（turnip/README.md）。别的寄存器它自己会写，不能说成「没写」 */
  private static final String UNWRITTEN = "8815|8816|88e[89a]|88f0";

  // ---- v176 起的「字形图三分钟」：结论那一行有 other=。老的走后面 cause、cure 那套，词的意思不一样 ----

  /** 从好到坏，两边不一样时按坏的那边说 */
  private static final int FIXED = 0, UNSURE = 1, OTHER = 2, UNFIXED = 3;
  private static final String[] GRADE = {"改好了", "这次说不准", "还有别的原因", "没改好"};

  /** 是 v176 起的结果 */
  private static boolean planted(Part p) {
    return !texel(p, "other").isEmpty();
  }

  /** 改过的照平时画，还是坏了 */
  private static boolean elsewhere(Part p) {
    return texel(p, "info").equals("corrupt") && !texel(p, "other").matches("none|untested");
  }

  /** 还是 0x88f0：开头留着的 1 顶住了，最后一次写 0 到写回之间那一点空当没挡住（texels.h 的 other_of） */
  private static boolean gap(Part p) {
    return elsewhere(p) && texel(p, "other").matches("gap|reg:88f0");
  }

  private static int grade(Part p) {
    String f = texel(p, "fix");
    if (gap(p)) return UNFIXED;
    if (f.equals("none") || f.equals("partly")) return UNFIXED;
    // 故意留值那步没比出来，可是改过的自己画还是坏：不能说成说不准
    if (!f.equals("cntl4")) return elsewhere(p) ? UNFIXED : UNSURE;
    // 卡死、崩溃、后面那段没做成：前面对了也不能说全好
    return elsewhere(p) || trouble(p) ? OTHER : texel(p, "info").equals("clean") ? FIXED : UNSURE;
  }

  /** 一边的结论：先说改没改好，再说凭什么 */
  private static String verdict(Part p) {
    String f = texel(p, "fix"), o = texel(p, "other"), c = texel(p, "cause");
    int g = grade(p);
    String how = f.equals("cntl4") ? "先故意留下会画坏的值，没改过的几乎帧帧都坏，改过的一帧没坏"
        : f.equals("none") ? "先故意留下会画坏的值，改过的和没改过的一样坏"
        : f.equals("partly") ? "先故意留下会画坏的值，改过的坏得少多了，可是还有几帧坏"
        : c.equals("healed") ? "故意留下的坏值自己变回去了，没画错也不能算改好"
        : c.equals("not_cntl4") ? "故意留下了坏值，没改过的也没画坏，比不出来"
        : c.equals("mixed") ? "故意留下了坏值，没改过的时坏时不坏，比不出来"
        : c.equals("unknown") ? "寄存器读不到，不知道坏值留没留住" : "故意留坏值的那一步没做成";
    String then = o.equals("none") ? g == FIXED ? "；接着照平时的样子画，也没坏" : "；改过的照平时的样子画，没画坏"
        : !elsewhere(p) ? "；照平时的样子画的那一段没做成"
        : gap(p) && f.equals("cntl4") ? "；可是旁边的程序一直在改那个寄存器的时候，改过的也还会坏，多半是写回之前那一点空当没挡住"
        : "；改过的照平时的样子画，还是坏了" + (o.equals("odd") ? "，坏的样子也不一样" : o.startsWith("reg:") ? "，坏的时候寄存器 0x" + o.substring(4) + " 和平时不同" : "，还没看出为什么");
    return GRADE[g] + "：" + how + then;
  }

  /** 是谁引起的（只有 v175 的「字形图五分钟」查）。「能弄坏」和「平时就是它弄坏的」分开说：后一句要平时坏的那几帧自己读到了会坏的值 */
  private static String cause(Part p) {
    String c = texel(p, "cause");
    if (c.equals("cr_cntl")) {
      return (value(p, "tiles.flip", "info").matches("zero|one") ? "原因查出来了：" : "多半是因为：") + "驱动有个寄存器（0x8816）一直没写，里面留着别的程序的值，GPU 就会漏掉一些地方不写";
    }
    if (c.startsWith("can_break:")) return "故意往一个寄存器（0x" + c.substring(10) + "）里写坏的值，画面会照那个样子坏；平时画坏是不是因为它，这次没看到";
    if (c.startsWith("reg:")) {
      String r = c.substring(4);
      return r.matches(UNWRITTEN) ? "多半是因为：驱动有个寄存器（0x" + r + "）没写，里面留着别的程序的值" : "画坏的时候有个寄存器（0x" + r + "）和平时不一样，它是驱动自己写的，为什么会变还没查清";
    }
    if (c.equals("unread")) return "坏的和好的读到的寄存器都一样，不是这些寄存器引起的，原因还没查清";
    if (c.equals("other")) return "坏的样子和「没画到的地方漏了没写」不是一回事，原因还没查清";
    if (c.equals("mixed")) return "几样证据对不上，原因还没查清";
    if (c.equals("once")) return "只抓到一次，看不出是哪个寄存器，再做一遍";
    if (c.equals("not_caught")) return "坏的那几帧正好没有记寄存器，再做一遍";
    return c.equals("unknown") ? "寄存器读不到，原因还没查清" : "";
  }

  /** 那一版驱动的改法有没有用（只有 v175 的「字形图五分钟」查）。写 crcntl 的，gpu-hello 已经要求画够了 */
  private static String cure(Part p) {
    String f = texel(p, "fix");
    if (texel(p, "cause").isEmpty() || !texel(p, "again").isEmpty()) return "";
    if (f.equals("crcntl")) return "这一版的驱动已经改了，改过的没画坏，画的也够多了";
    return f.equals("none") ? "这一版驱动的改法没用，改过的还是坏" : f.equals("untested") ? "这一版驱动的改法有没有用，这次说不准" : "";
  }

  /** 故意往寄存器里写过的值没能写回去 */
  private static boolean left(Part p) {
    return value(p, "tiles.back", "info").equals("failed");
  }

  private static String why(Part p) {
    String c = cause(p), f = cure(p);
    return (c.isEmpty() ? "" : "。" + c) + (f.isEmpty() ? "" : "。" + f)
        + (value(p, "tiles.mix.sysmem", "reason").equals("too_short") ? "。不分块的只画了一小会，没坏也说明不了什么" : "");
  }

  private static String texel(Part p, String key) {
    return value(p, TEXELS, key);
  }

  /** 画坏了、卡死、崩溃、出错。没轮到、没测全的不算 */
  private static boolean trouble(Part p) {
    return texel(p, "info").equals("corrupt") || texel(p, "info").equals("failed");
  }

  private static String texName(String n) {
    for (String[] t : TEX_NAMES) if (t[0].equals(n)) return t[1];
    // 一行放不下时 gpu-hello 只写头几个，最后是 +还剩几个
    return n.matches("\\+\\d+") ? "另外 " + n.substring(1) + " 种" : n;
  }

  /** 画字和透明层那一步怎么样了，一句话 */
  private static String texels(Part p) {
    String early = texel(p, "early");
    if (planted(p)) {
      List<String> l = new ArrayList<>();
      for (String n : texel(p, "bad").split("/")) if (!n.isEmpty()) l.add(texName(n));
      return verdict(p) + (l.isEmpty() ? "" : "。画坏的是：" + String.join("、", l) + seen(p) + retried(p)) + stopped(p) + (early.isEmpty() ? "" : "。另外有 " + early + " 帧没画完就说画完了");
    }
    if (texel(p, "info").equals("clean")) return "没画错" + (early.isEmpty() ? "" : "，但有 " + early + " 帧没画完就说画完了") + why(p);
    List<String> w = new ArrayList<>();
    if (!texel(p, "bad").isEmpty()) {
      List<String> l = new ArrayList<>();
      for (String n : texel(p, "bad").split("/")) l.add(texName(n));
      w.add("画坏了：" + String.join("、", l) + seen(p) + retried(p));
    }
    w.addAll(errors(p));
    return (w.isEmpty() ? "没测全" : String.join("，另外", w)) + why(p);
  }

  /** 卡死、崩溃、出错的各是哪几种 */
  private static List<String> errors(Part p) {
    List<String> w = new ArrayList<>();
    for (String[] k : new String[][] {{"hang", "画到一半卡死"}, {"crash", "画到一半崩溃"}, {"", "画的时候出错"}}) {
      List<String> l = new ArrayList<>();
      for (String n : texel(p, "err").split("/")) {
        String i = value(p, "tiles." + n, "info");
        if (!n.isEmpty() && (i.equals("hang") || i.equals("crash") ? i : "").equals(k[0])) l.add(texName(n));
      }
      if (!l.isEmpty()) w.add(k[1] + "：" + String.join("、", l));
    }
    return w;
  }

  private static String stopped(Part p) {
    List<String> w = errors(p);
    return w.isEmpty() ? "" : "。" + String.join("，", w);
  }

  /** 坏了当场查出来像什么 */
  private static String seen(Part p) {
    String[] s = texel(p, "say").split(":");
    if (s.length != 2) return "";
    for (String[] t : TEX_SAY) if (t[0].equals(s[0])) return "。当场查的：" + t[1] + (num(s[1]) < 3 && !s[0].equals("unsure") ? "（只有 " + s[1] + " 次，还不能算）" : "");
    return "";
  }

  /** 画坏了以后重跑的结果。原样也没再坏时，换什么都会「没坏」，不能说成有用（gpu-hello 那边的规矩见 texels.h 的 tx_need） */
  private static String retried(Part p) {
    String again = texel(p, "again"), fix = texel(p, planted(p) ? "cured" : "fix");
    if (again.equals("clean")) return "，原样重跑没再坏，看不出换哪个有用";
    if (!again.equals("corrupt") || fix.isEmpty()) return "";
    if (!fix.matches("none|untested|unsure")) return "，换成 " + fix.replace("/", "、").replaceAll("\\bsync\\b", "flushall,syncdraw").replaceAll("\\bcrcntl\\b", "改过的写法").replaceAll("\\bsleep\\b", "画完多等 5 毫秒").replaceAll("\\buncached\\b", "不带缓存的内存") + " 重跑没坏";
    return texel(p, "untried").isEmpty() ? "，换了几种选项还是坏" : "，换选项重跑的画得不够多，看不出哪个有用";
  }

  /** 一个测试程序说的话：几项过、第一项没过的是谁 */
  private static final class Prog {
    int pass, fail, skip;
    boolean done;
    String first;

    void add(String step, String st, String rest) {
      if (st.equals("PASS")) pass++;
      else if (st.equals("SKIP")) skip++;
      else {
        fail++;
        if (first == null) first = step + (rest == null || rest.isEmpty() ? "" : "（" + rest + "）");
      }
    }

    /** 结论里的一句；没问题返回 null */
    String problem(String name) {
      if (pass + fail + skip == 0) return done ? name + "一项也没测" : name + "没有结果";
      if (fail > 0) return name + (name.endsWith(" ") ? "" : " ") + fail + " 项没过，第一项是 " + (first != null ? first : "?");
      if (!done) return name + "没跑完，最后停在第 " + (pass + skip) + " 项后面";
      return pass == 0 ? name + "全都跳过了" : null;
    }
  }

  /** 逐行喂，最后给出这一步的结果。读的线程喂、等的线程问，所以都同步 */
  static final class Judge {
    private final int part;
    /** 是「字形图三分钟」：画坏了、没测全就是这一步没过。平常那项里只报情况 */
    private final boolean glyph;
    private final int kind;
    private final Part r = new Part();
    private final Prog gpu = new Prog(), g2 = new Prog();
    private final List<String> last = new ArrayList<>();
    private String fatal, notRun, policy;
    private boolean closed, over, panic;
    private int dropped;

    Judge(int part) {
      this(part, STD);
    }

    Judge(int part, boolean glyph) {
      this(part, glyph ? GLYPH : STD);
    }

    Judge(int part, int kind) {
      this.part = part;
      this.kind = kind;
      this.glyph = kind == GLYPH;
    }

    synchronized void line(String raw) {
      if (closed) return;
      String l = GpuPass.clean(part == VM ? CohostCheck.strip(raw.trim()) : raw);
      if (l.isEmpty()) return;
      last.add(l);
      if (last.size() > MAX_LAST) last.remove(0);
      Matcher m = STEP.matcher(l);
      if (m.find()) {
        // 分块对照表、字形图的每一格只报情况，不算项数；结论是 tiles.matrix、tiles.texels 那两行
        if (!cell(m.group(2))) (m.group(1).equals("GPU") ? gpu : g2).add(m.group(2), m.group(3), m.group(4));
        keep(l);
        return;
      }
      m = DONE.matcher(l);
      if (m.find()) {
        Prog p = m.group(1).equals("GPU") ? gpu : g2;
        p.done = true;
        // 总数以程序自己的为准：控制台丢了一行，也不能把「有失败」看成没有
        p.fail = Math.max(p.fail, num(m.group(3)));
        keep(l);
        return;
      }
      if (part == VM) {
        String f = CohostCheck.fatal(l);
        if (f == null && (l.startsWith("BUG: ") || l.startsWith("Internal error: Oops"))) f = "虚拟机的内核出错（BUG / Oops）";
        if (f == null) f = CohostCheck.stuck(l);
        if (f != null) {
          if (fatal == null) fatal = f;
          if (l.startsWith("Kernel panic")) panic = true;
          keep(l);
          return;
        }
        if (l.startsWith("cohost: policy ")) policy = l.substring(15);
        if (l.startsWith("vinit: gpu-hello 没") && notRun == null) notRun = l.substring(7);
        if (l.startsWith("vinit: gpu-selftest 完")) over = true;
      }
      if (KEEP.matcher(l).find()) keep(l);
    }

    private void keep(String l) {
      if (r.lines.size() < MAX_LINES) r.lines.add(l);
      else dropped++;
    }

    /** 说测完了，或者内核已经停了：接下来只等它退出 */
    synchronized boolean over() {
      return over || panic;
    }

    synchronized Part result(int end, int code, long ms) {
      closed = true;
      r.ms = ms;
      List<String> w = new ArrayList<>();
      if (fatal != null) w.add(fatal);
      if (part == VM) {
        if (policy == null || !policy.startsWith("all")) w.add("没进同址模式" + (policy != null ? "（内核报的是 " + policy + "）" : ""));
        String p = g2.problem("转发自检");
        if (p != null) w.add(p);
      }
      if (notRun != null) w.add(notRun);
      else {
        String p = gpu.problem("gpu-hello ");
        String s = kind == SPEED ? GpuSpeed.trouble(r) : null;
        if (s != null || p != null) w.add(s != null ? s : p);
      }
      if (end == CohostCheck.LATE) {
        r.state = TIMEOUT;
        w.add(0, (part == PHONE ? PHONE_MS : VM_MS) / 1000 + " 秒没测完");
      } else {
        if (end == CohostCheck.STUCK) w.add("测完了但关不了机");
        else if (part == PHONE && code != 0 && (w.isEmpty() || !gpu.done)) w.add(exit(code));
        else if (part == VM && !over && fatal == null) w.add("没等到测完就停了，" + exit(code));
        if (glyph && (trouble(r) || w.isEmpty() && !texel(r, "info").equals("clean"))) w.add(0, texels(r));
        r.state = w.isEmpty() ? OK : FAIL;
      }
      r.why = w.isEmpty() && kind == SPEED ? "量完了" : w.isEmpty() ? "通过 " + (gpu.pass + g2.pass) + " 项" + (gpu.skip + g2.skip > 0 ? "，跳过 " + (gpu.skip + g2.skip) + " 项" : "") : String.join("；", w);
      if (dropped > 0) r.lines.add("（还有 " + dropped + " 行略）");
      if (r.state != OK) tail();
      return r;
    }

    /** 没跑起来时要留的那几种行一行也没有，最后几行才说得清（比如链接器说缺哪个库） */
    private void tail() {
      for (String l : last) if (!r.lines.contains(l)) r.lines.add("| " + l);
    }

    /** 没测完就停了（取消、App 没了）：收到的行都留着，已经画坏的说出来 */
    synchronized Part partial(String why) {
      closed = true;
      List<String> bad = new ArrayList<>();
      for (String[] t : TEX_NAMES) if (value(r, "tiles." + t[0], "info").equals("corrupt")) bad.add(t[1]);
      r.why = why + (bad.isEmpty() ? "" : "。停之前已经画坏了：" + String.join("、", bad))
          + (value(r, "tiles.plant", "info").equals("proven") ? "。停之前已经看到：故意留下会画坏的值，改过的没坏" : "");
      tail();
      return r;
    }
  }

  private static String exit(int code) {
    if (code == 137 || code == 9) return "被手机系统杀掉了";
    return code > 128 && code < 160 ? "程序被信号 " + (code - 128) + " 结束了" : "退出码 " + code;
  }

  private static int num(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return Integer.MAX_VALUE;
    }
  }

  // ---------------------------------------------------------------- 整份结果

  static final class Report {
    final long time;
    final String app, vm;
    /** 和 {@link CohostCheck.Report} 同样的几个值 */
    String end = CohostCheck.Report.RUN;
    /** 测到第几步 */
    int cur;
    final Part[] parts = {new Part(), new Part()};
    /** 测完那时渲染器的缓冲统计 */
    String stats = "";
    /** 旧版本 App 测的；不存盘，读出来时由引擎填 */
    boolean old;
    /** 是「字形图三分钟」（v175 以前叫「字形图五分钟」，老结果也用现在的名字） */
    final boolean glyph;
    final int kind;

    Report(long time, String app, String vm) {
      this(time, app, vm, STD);
    }

    Report(long time, String app, String vm, boolean glyph) {
      this(time, app, vm, glyph ? GLYPH : STD);
    }

    Report(long time, String app, String vm, int kind) {
      this.time = time;
      this.app = app;
      this.vm = vm;
      this.kind = kind;
      this.glyph = kind == GLYPH;
    }

    String title() {
      return kind == SPEED ? GpuSpeed.TITLE : glyph ? GLYPH_TITLE : TITLE;
    }

    /** 做几步：「分块快不快」只在手机上做 */
    int steps() {
      return kind == SPEED ? 1 : parts.length;
    }

    /** 「字形图三分钟」的结果（v176 起）：两边都没有结论那一行时按老的说 */
    private boolean modern() {
      return glyph && (planted(parts[PHONE]) || planted(parts[VM]));
    }

    /** 两边合起来。另一边没有结论的算说不准 */
    private int grade() {
      return Math.max(planted(parts[PHONE]) ? GpuCheck.grade(parts[PHONE]) : UNSURE, planted(parts[VM]) ? GpuCheck.grade(parts[VM]) : UNSURE);
    }

    /** 有一边的字形图、离屏层画坏了、卡死、崩溃 */
    boolean troubled() {
      return trouble(parts[PHONE]) || trouble(parts[VM]);
    }

    /** 画面是对的，可是有的帧没画完就说画完了：不算没过，但要说 */
    private String early() {
      List<String> l = new ArrayList<>();
      for (int i = PHONE; i <= VM; i++) if (!texel(parts[i], "early").isEmpty()) l.add(NAME[i] + "有 " + texel(parts[i], "early") + " 帧没画完就说画完了");
      return l.isEmpty() ? "" : "。" + String.join("，", l);
    }

    /**
     * 手机上自己跑就坏的，和虚拟机没关系：先说清楚。底稿变了、没查出来的不说，那不一定是驱动；
     * 虚拟机里坏的要是和手机上不是一种，只能说手机上那种
     */
    private String blame() {
      Part a = parts[PHONE], b = parts[VM];
      String s = say(a);
      if (!texel(a, "info").equals("corrupt") || s.matches("ref|unsure")) return "";
      if (!texel(b, "info").equals("corrupt") || s.equals(say(b)) && covered("sysmem") && covered("mix.fix")) return "手机上不开虚拟机也画坏了：不是虚拟机的问题，是驱动。";
      return "手机上不开虚拟机也画坏了，那是驱动的问题；虚拟机里坏的不一样，要分开查。";
    }

    private static String say(Part p) {
      return texel(p, "say").replaceAll(":.*", "");
    }

    /** 虚拟机里坏的格里有这一种的，手机上也有 */
    private boolean covered(String cell) {
      return !texel(parts[VM], "bad").contains(cell) || texel(parts[PHONE], "bad").contains(cell);
    }

    /** 手机上试寄存器时写过的值没写回去：手机要重启，接着跑的虚拟机那一步也不准 */
    private String leftover() {
      if (modern()) return left(parts[PHONE]) || left(parts[VM]) ? "。最后没能把寄存器写回原样：别的应用画面不对劲的话，重启一次手机" : "";
      return left(parts[PHONE]) ? "。试寄存器时写过的值没能写回去：请重启一次手机，虚拟机里的那一步这次不算数" : "";
    }

    /** 有一边的字形图、离屏层画坏了 */
    boolean corrupt() {
      return texel(parts[PHONE], "info").equals("corrupt") || texel(parts[VM], "info").equals("corrupt");
    }

    boolean passed() {
      return end.equals(CohostCheck.Report.DONE) && parts[PHONE].state == OK && (steps() == 1 || parts[VM].state == OK)
          && (!glyph || texel(parts[PHONE], "info").equals("clean") && texel(parts[VM], "info").equals("clean"));
    }

    Report settled(boolean running) {
      if (running || !end.equals(CohostCheck.Report.RUN)) return this;
      end = CohostCheck.Report.KILLED;
      if (cur >= 0 && cur < parts.length && parts[cur].state == SKIP) parts[cur].why = "测到这一步时 App 没了（被系统杀掉，或者手机重启了）";
      return this;
    }

    /** 一句话结论：对着两步看问题在哪 */
    String summary() {
      if (end.equals(CohostCheck.Report.RUN)) return "还在测";
      if (end.equals(CohostCheck.Report.CANCEL)) return "中途取消了，没做完";
      if (end.equals(CohostCheck.Report.KILLED)) return "中途 App 没了，没做完";
      if (kind == SPEED) return GpuSpeed.summary(parts[PHONE]);
      if (modern()) {
        if (grade() == FIXED) return "改好了。手机上和虚拟机里都先故意留下了会画坏的值：没改过的几乎帧帧都坏，改过的一帧没坏。接着照平时的样子画了一两分钟，也没坏" + early() + leftover()
            + (passed() ? "" : "。不过这次别的项目有没过的，看下面的原因");
        List<String> l = new ArrayList<>();
        for (int i = PHONE; i <= VM; i++) l.add(NAME[i] + (planted(parts[i]) ? texels(parts[i]) : "没测成"));
        return GRADE[grade()] + "。" + String.join("。", l) + leftover();
      }
      if (glyph) return blame() + (passed() ? "手机上画了三分多钟，虚拟机里画了一分多钟，字和透明层都没画错。只能说这次没碰到，不等于不会花" + early() + why(parts[PHONE])
          : NAME[PHONE] + texels(parts[PHONE]) + "；" + NAME[VM] + texels(parts[VM])) + leftover();
      boolean p = parts[PHONE].state == OK, v = parts[VM].state == OK;
      if (p && v && troubled()) {
        List<String> l = new ArrayList<>();
        for (int i = PHONE; i <= VM; i++) if (trouble(parts[i])) l.add(NAME[i] + texels(parts[i]));
        return "两步都通过，但画字或透明层时不对。" + blame() + String.join("；", l);
      }
      return p && v ? "两步都通过，可以到这台的设置里试「" + GpuPass.TITLE + "」"
          : p ? "驱动在手机上能用，虚拟机里没过：问题在转发或画面缓冲"
          : v ? "虚拟机里过了，手机上没过：多半是 App 自己碰不到某样东西，看下面的原因"
          : parts[VM].state == SKIP ? "手机上没过，虚拟机里没测" : "手机上就没过：先看驱动能不能用这台手机的 GPU";
    }

    /** 做到头了、没过，或者测到一半 App / 手机没了。没做完、取消的不算 */
    boolean bad() {
      return !passed() && (end.equals(CohostCheck.Report.DONE) || end.equals(CohostCheck.Report.KILLED));
    }

    /** 没过时给用户的下一步；不用说就是 null */
    String advice() {
      if (modern() && end.equals(CohostCheck.Report.DONE)) {
        int g = grade();
        return g == FIXED && !passed() ? "点「复制」把结果发给开发者"
            : g == FIXED ? "不用改什么：这台的「图形 → 分块画」留在「自动」就好，Adreno 830 自动就是分块。用着看到字花、缺块，再把它选成「关」"
            : g == UNSURE ? "再做一遍。还是说不准，就点「复制」把结果发给开发者。这之前先把「图形 → 分块画」选成「关」，「驱动调试选项」也别填 gmem"
            : "点「复制」把结果发给开发者。先把「图形 → 分块画」选成「关」，「驱动调试选项」也别填 gmem";
      }
      if (!glyph && passed() && troubled()) return "点「复制」把结果发给开发者。有空再做一遍「" + GLYPH_TITLE + "」，看得更准";
      if (!bad()) return null;
      if (kind == SPEED) return "点「复制」把结果发给开发者";
      if (glyph) return "点「复制」把结果发给开发者" + (corrupt() ? "。平时用着也花的话，把「驱动调试选项」清空，还花就先换回兼容图形" : "");
      return DONT + (end.equals(CohostCheck.Report.KILLED) ? "。再测一次，还是这样就" : "；") + "点「复制」把结果发给开发者";
    }

    /** 摘要里的内容（不带标题） */
    String section(int budget) {
      return text(Math.max(MIN_BUDGET, Math.min(BUDGET, budget)));
    }

    /** 「字形图三分钟」排在平常那份前面：这个版本测的、有问题的才多放几行，别的只放结论。room = 两份一共还能放多少 */
    String glyphSection(int room, boolean other) {
      return text(old || !troubled() ? BRIEF : Math.max(MIN_BUDGET, Math.min(2 * MIN_BUDGET, room - (other ? MIN_BUDGET : 0))));
    }

    /** 「分块快不快」：结论和那几行数都放，原样的输出放得下多少算多少 */
    String speedSection() {
      return text(MIN_BUDGET);
    }

    /** 「复制 / 分享」的内容：不限字数 */
    String full() {
      return GpuPass.SECTION + "\n" + text(Integer.MAX_VALUE);
    }

    private String text(int budget) {
      StringBuilder b = new StringBuilder(title() + " " + new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time)))
          .append("，App ").append(app).append(vm.isEmpty() ? "" : "，" + vm).append("：").append(summary()).append('\n');
      if (old) b.append(CohostCheck.OLD).append('\n');
      for (int i = 0; i < steps(); i++)
        b.append(NAME[i]).append("：").append(MARK[parts[i].state]).append(parts[i].why.isEmpty() ? "" : "，" + parts[i].why)
            .append(parts[i].ms > 0 ? String.format(Locale.ROOT, "（%.1f 秒）", parts[i].ms / 1000.0) : "").append('\n');
      if (!stats.isEmpty()) b.append("渲染器：").append(stats).append('\n');
      if (kind == SPEED) {
        for (String l : GpuSpeed.rows(parts[PHONE])) b.append(l).append('\n');
        b.append(GpuSpeed.NOTE).append('\n');
      }
      // 字数不够时从后面丢
      int left = 0;
      for (int rank = glyph ? -1 : 0; rank <= LAST_RANK; rank++) {
        for (String l : pick(rank)) {
          if (left > 0 || b.length() + l.length() + 1 > budget - 30) left++;
          else b.append(l).append('\n');
        }
      }
      if (left > 0) b.append("（字数不够，还有 ").append(left).append(" 行略）\n");
      return b.toString();
    }

    private static final int LAST_RANK = 6;

    /**
     * 先后：0 没过的、内核的总数、分块渲染和字形图的结论，查寄存器的那几行，改过的那格；1 原样再跑的、有用的修法、头两次坏了当场查的；2 画错的格；3 没用的修法、后面几次坏了当场查的；4 内核一行行列的计数；
     * 5 通过的；6 没轮到的格（结论里有名单）。计数有二十几行，两千多字，放在格子前面就一格也留不下
     */
    private static int rank(String s) {
      if (COUNTER.matcher(s).find()) return 4;
      Matcher m = STEP.matcher(s);
      if (!m.find() || m.group(2).equals("tiles.matrix") || m.group(2).equals(TEXELS)) return 0;
      boolean pass = m.group(3).equals("PASS");
      if (m.group(2).matches("tiles\\.(regs|flip|leave|back|mix\\.fix|plant(\\.raw|\\.fix)?|long(\\.busy)?)")) return 0;
      if (!cell(m.group(2))) return pass ? 5 : 0;
      Matcher h = HIT.matcher(m.group(2));
      if (h.find()) return num(h.group(1)) <= 2 ? 1 : 3;
      if (s.contains(" info=skip ")) return 6;
      if (m.group(2).equals("tiles.again") || m.group(2).equals("tiles.retry.again")) return 1;
      if (m.group(2).startsWith("tiles.fix.") || m.group(2).startsWith("tiles.retry.")) return pass ? 1 : 3;
      return pass ? 5 : 2;
    }

    private List<String> pick(int rank) {
      List<String> l = new ArrayList<>();
      for (int i = 0; i < parts.length; i++)
        for (String s : parts[i].lines)
          if ((glyph && s.contains(" " + TEXELS + " ") ? -1 : rank(s)) == rank) l.add((i == PHONE ? "手机 " : "虚拟机 ") + s);
      return l;
    }

    String toText() {
      StringBuilder b = new StringBuilder("v1\t" + time + "\t" + one(app) + "\t" + one(vm) + "\t" + end + "\t" + cur + "\t" + one(stats) + (kind == STD ? "" : "\t" + KINDS[kind]) + "\n");
      for (Part p : parts) {
        b.append("P\t").append(p.state).append('\t').append(p.ms).append('\t').append(one(p.why)).append('\n');
        for (String l : p.lines) b.append("L\t").append(one(l)).append('\n');
      }
      return b.toString();
    }

    private static String one(String s) {
      return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    static Report parse(String text) {
      try {
        String[] l = text.split("\n");
        String[] h = l[0].split("\t", -1);
        if (!h[0].equals("v1")) return null;
        Report r = new Report(Long.parseLong(h[1]), h[2], h[3], h.length > 7 ? Math.max(STD, java.util.Arrays.asList(KINDS).indexOf(h[7])) : STD);
        r.end = h[4];
        r.cur = Integer.parseInt(h[5]);
        r.stats = h[6];
        int n = -1;
        for (int i = 1; i < l.length; i++) {
          String[] p = l[i].split("\t", -1);
          if (p[0].equals("P")) {
            Part q = r.parts[++n];
            q.state = Integer.parseInt(p[1]);
            if (q.state < OK || q.state > SKIP) return null;
            q.ms = Long.parseLong(p[2]);
            q.why = p[3];
          } else if (p[0].equals("L") && n >= 0) r.parts[n].lines.add(p[1]);
        }
        return n == r.parts.length - 1 ? r : null;
      } catch (RuntimeException e) {
        return null;
      }
    }

    void save(File f) throws IOException {
      File t = new File(f.getPath() + ".tmp");
      try (FileOutputStream o = new FileOutputStream(t)) {
        o.write(toText().getBytes(StandardCharsets.UTF_8));
        o.getFD().sync();  // GPU 出事时整个手机都可能重启，要知道是哪一步
      }
      if (!t.renameTo(f)) throw new IOException("结果没存成");
    }

    static Report load(File f) {
      try {
        if (!f.isFile() || f.length() > 256 << 10) return null;
        byte[] raw = new byte[(int) f.length()];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
          r.readFully(raw);
        }
        return parse(new String(raw, StandardCharsets.UTF_8));
      } catch (IOException e) {
        return null;
      }
    }
  }

  // ---------------------------------------------------------------- 跑

  /** 引擎那边 */
  interface Host {
    /** 起这一步的进程，标准错误并进标准输出。起不来抛异常，消息给人看 */
    Process start(int part) throws IOException;

    void kill(Process p, boolean hard);

    /** 约每 200 毫秒一次；用户取消了就抛 {@link GuestShell.Cancelled} */
    void progress(int part) throws IOException;

    void save(Report r);

    /** 一行原始输出，存进这一步自己的日志；读的线程调 */
    void line(int part, String line);

    /** 虚拟机那步做完时渲染器日志里的行（画面缓冲为什么分不出来写在那里） */
    default List<String> gfxLog() {
      return Collections.emptyList();
    }

    /** 手机的 GPU 出错计数在哪个目录；null = 不看 */
    default File gpuDir() {
      return null;
    }

    /** 虚拟机那步做完时渲染器的缓冲统计；没有是空串 */
    String stats();

    long now();
  }

  private final Host h;
  // 测试里调小
  long phoneMs = PHONE_MS, vmMs = VM_MS, offMs = OFF_MS, softMs = 3000, hardMs = 5000, tick = 200;

  GpuCheck(Host h) {
    this.h = h;
  }

  /** 两步都跑（「分块快不快」只有一步）：手机上没过也照样测虚拟机，两边对着看才知道问题在哪。取消时 end = CANCEL，不抛异常 */
  Report run(Report rep) {
    for (int i = PHONE; i < rep.steps(); i++) {
      rep.cur = i;
      h.save(rep);
      Judge j = new Judge(i, rep.kind);
      try {
        h.progress(i);
        String[] was = counters(h.gpuDir());
        rep.parts[i] = one(i, j);
        rep.parts[i].lines.addAll(moved(was, counters(h.gpuDir())));
      } catch (GuestShell.Cancelled | InterruptedException e) {
        rep.parts[i] = j.partial("取消了");
        rep.end = CohostCheck.Report.CANCEL;
        h.save(rep);
        return rep;
      } catch (IOException | RuntimeException e) {
        rep.parts[i].state = FAIL;
        rep.parts[i].why = "起不来：" + GpuPass.clean(String.valueOf(e.getMessage() != null ? e.getMessage() : e));
      }
      if (i == VM) {
        rep.stats = GpuPass.clean(h.stats());
        rep.parts[i].lines.addAll(gfxLines(h.gfxLog()));
      }
    }
    rep.end = CohostCheck.Report.DONE;
    h.save(rep);
    return rep;
  }

  /** App 没了、手机重启了：结果里没有正在做的那一步，它的完整日志里有。只看最后一段 */
  static void recover(Report r, File log) {
    if (!r.end.equals(CohostCheck.Report.KILLED) || r.cur < PHONE || r.cur > VM || r.parts[r.cur].state != SKIP || !r.parts[r.cur].lines.isEmpty() || !log.isFile()) return;
    Judge j = new Judge(r.cur, r.kind);
    try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
      byte[] raw = new byte[(int) Math.min(f.length(), 128 << 10)];
      f.seek(f.length() - raw.length);
      f.readFully(raw);
      for (String l : new String(raw, StandardCharsets.UTF_8).split("\n")) if (!l.startsWith("启动：")) j.line(l);
    } catch (IOException e) {
      return;
    }
    r.parts[r.cur] = j.partial(r.parts[r.cur].why);
  }

  /** 手机内核给 GPU 记的几个计数。照公开的一加 13 内核源码，三个都在这一级；手机上没看过，device/ 下也找 */
  private static final String[] COUNTS = {"gpufaults", "reset_count", "pagefaults"};
  /** gpufaults 一行好几个数，一种出错一个；次序照同一份源码（adreno.h 的 ADRENO_*_FAULT）。别的内核可能不一样，所以原样的数也写出来 */
  private static final String[] FAULTS = {"软错", "硬错", "超时", "缺页时停住", "抢占", "GMU", "上下文关不掉", "GMU（没留现场）"};

  /** 读一遍；读不到的写成原因，不猜 */
  static String[] counters(File dir) {
    if (dir == null) return null;
    String[] r = new String[COUNTS.length];
    for (int i = 0; i < r.length; i++) {
      r[i] = counter(new File(dir, COUNTS[i]), i == 0);
      if (r[i].equals("ENOENT")) r[i] = counter(new File(dir, "device/" + COUNTS[i]), i == 0);
    }
    return r;
  }

  /** all：几个数都要，写成 0/1/0；不然只要头一个 */
  private static String counter(File f, boolean all) {
    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
      byte[] b = new byte[4096];
      int n = in.read(b);
      // pagefaults 是一张小表：上面一行名字，下面一行数，头一个是总数
      Matcher m = Pattern.compile("\\d+").matcher(n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8));
      List<String> l = new ArrayList<>();
      while (m.find() && (all || l.isEmpty())) l.add(m.group());
      return l.isEmpty() ? "空的" : String.join("/", l);
    } catch (IOException e) {
      String s = String.valueOf(e.getMessage());
      return s.contains("Permission denied") ? "EACCES" : s.contains("No such file") ? "ENOENT" : GpuPass.clean(s);
    }
  }

  /** 这一步前后的计数，一行。没涨只说明这几个数没动 */
  static List<String> moved(String[] was, String[] now) {
    if (was == null || now == null) return Collections.emptyList();
    List<String> l = new ArrayList<>();
    boolean up = false;
    for (int i = 0; i < COUNTS.length; i++) {
      boolean num = was[i].matches(NUMS) && now[i].matches(NUMS);
      up |= num && !was[i].equals(now[i]);
      l.add(COUNTS[i] + " " + (num ? was[i] + "→" + now[i] + (i == 0 ? grown(was[i], now[i]) : "") : "读不到（" + (now[i].matches(NUMS) ? was[i] : now[i]) + "）"));
    }
    return Collections.singletonList("手机的 GPU 出错计数：" + String.join("，", l) + (up ? "。这一步里 GPU 出过错（也可能是别的 App 弄的）" : ""));
  }

  private static final String NUMS = "\\d+(/\\d+)*";

  /** gpufaults 涨的是哪几种。没涨、个数对不上：空串 */
  private static String grown(String was, String now) {
    String[] a = was.split("/"), b = now.split("/");
    List<String> l = new ArrayList<>();
    for (int i = 0; i < b.length && a.length == b.length; i++) if (!a[i].equals(b[i])) l.add(i < FAULTS.length ? FAULTS[i] : "第 " + (i + 1) + " 种");
    return l.isEmpty() ? "" : "（涨的是" + String.join("、", l) + "）";
  }

  static final int MAX_GFX = 16;

  /** 渲染器日志里关于画面缓冲的行：失败、拒绝的先要，再多就只留头尾；连上、断开的只在没有别的时放几行 */
  static List<String> gfxLines(List<String> log) {
    List<String> bad = new ArrayList<>(), rest = new ArrayList<>();
    for (String l : log) {
      int at = l.indexOf("vmbuf：");
      if (at < 0) continue;
      String s = "渲染器：" + GpuPass.clean(l.substring(at));
      (l.contains("失败") || l.contains("拒绝") || l.contains("发不出去") ? bad : rest).add(s);
    }
    List<String> all = bad.isEmpty() ? rest : bad;
    int max = bad.isEmpty() ? 4 : MAX_GFX;
    if (all.size() <= max) return all;
    List<String> r = new ArrayList<>(all.subList(0, max / 2));
    r.add("渲染器：（中间 " + (all.size() - max) + " 行略）");
    r.addAll(all.subList(all.size() - max / 2, all.size()));
    return r;
  }

  private Part one(int i, Judge j) throws IOException, InterruptedException {
    long t0 = h.now(), max = i == PHONE ? phoneMs : vmMs;
    Process p = h.start(i);
    Thread reader = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          h.line(i, line);
          j.line(line);
        }
      } catch (IOException ignored) {
        // 进程被杀时管道会断
      }
    }, "gpucheck-log");
    reader.setDaemon(true);
    reader.start();
    int end = CohostCheck.ENDED;
    long offAt = -1;
    try {
      Integer code;
      while ((code = CohostCheck.exitOf(p)) == null) {
        long now = h.now();
        if (offAt < 0 && j.over()) offAt = now;
        if (offAt >= 0 && now - offAt > offMs) {
          end = CohostCheck.STUCK;
          break;
        }
        if (offAt < 0 && now - t0 > max) {
          end = CohostCheck.LATE;
          break;
        }
        h.progress(i);
        Thread.sleep(tick);
      }
      long ms = h.now() - t0;
      if (code == null) stop(p);
      reader.join(2000);  // 被杀的那种可能还有借来的宿主进程握着管道，等两秒就算了
      return j.result(end, code == null ? -1 : code, ms);
    } finally {
      if (CohostCheck.exitOf(p) == null) stop(p);
    }
  }

  /** 先客气后硬来，等它真的退出。卡在 GPU 驱动里的进程可能杀不掉：等满就算了，别陪它卡着 */
  private void stop(Process p) {
    boolean again = false;
    for (int k = 0; k < 2 && CohostCheck.exitOf(p) == null; k++) {
      h.kill(p, k == 1);
      long t = h.now();
      while (CohostCheck.exitOf(p) == null && h.now() - t < (k == 0 ? softMs : hardMs)) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          again = true;
          break;
        }
      }
    }
    if (again) Thread.currentThread().interrupt();
  }

  /** 虚拟机那步接在公共参数后面的那一段。只挂 system 和 vendor，都是只读的，/data 根本不在命令行里 */
  static List<String> vmArgs(String system, String vendor, String vmbufSock, String debug) {
    return vmArgs(system, vendor, vmbufSock, debug, false);
  }

  static List<String> vmArgs(String system, String vendor, String vmbufSock, String debug, boolean glyph) {
    List<String> l = new ArrayList<>(RunMode.COHOST_ARGS);
    Collections.addAll(l, "ubd0rd=" + system, "ubd1rd=" + vendor, "vm.disks=system,vendor", "kgslpt=1");
    if (vmbufSock != null) l.add("vmbuf=" + vmbufSock);
    if (!debug.isEmpty()) l.add(GpuPass.DEBUG_KEY + "=" + debug);
    l.add("vm.gpu.selftest=only");
    if (glyph) l.add("vm.gpu.glyph=" + GLYPH_MS[VM]);
    return l;
  }

  /** 手机上那步：测试程序和驱动，后面是「字形图三分钟」多出来的 */
  static List<String> phoneArgs(String hello, String driver, boolean glyph) {
    List<String> l = new ArrayList<>();
    Collections.addAll(l, hello, driver);
    if (glyph) Collections.addAll(l, "--glyph-only", "--glyph-ms", String.valueOf(GLYPH_MS[PHONE]));
    return l;
  }
}
