package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通（实验，android/docs/gpu-turnip.md）的纯文字逻辑：每台虚拟机选哪种图形、内核参数、渲染器特性、能不能走、摘要里那一段。
 * 不依赖 Android。std = 兼容图形（gfxstream，默认），turnip = 虚拟机里的 Vulkan 驱动直接用手机的 GPU。
 */
final class GpuPass {
  static final String STD = "std", TURNIP = "turnip";
  static final String TITLE = "GPU 直通（实验）", SECTION = "==GPU 直通==";
  /** 摘要里现场那几行最多这么多字（{@link GpuCheck} 的结果另算） */
  static final int LIVE_BUDGET = 3000;
  /** 另外给总数和出了错的行的字数（{@link #live} 最前面那些） */
  static final int ERR_BUDGET = 5000;
  /** 手机的驱动没答应的调用（hosterr）最多列几种 */
  private static final int HOSTERRS = 6;
  /** 问到了就一定要有的几行，各取第一行 */
  private static final String[] ALWAYS = {"kgslpt: state ", "kgslpt: calls ", "kgslpt: fence ", "kgslpt: hosterrs ", "kgslpt: hostfaults "};

  /** 装在原生库目录里的驱动和测试程序（android/build-app.sh 放进去的） */
  static final String DRIVER = "libvulkan_vm.so", HELLO = "libgpuhello.so";
  /** 渲染器特性：画面缓冲改用能分享给虚拟机的那种（AHardwareBuffer）。和别的特性一样，渲染器起来以后就不能改 */
  static final String FEATURE = "AhbColorBuffer:enabled";

  /** 开发者选项里的驱动调试选项。属性名是 Mesa 定的（环境变量 TU_DEBUG → debug.mesa.tu.debug），debug. 开头的属性所有应用都能读 */
  static final String DEBUG_PREF = "gpuTuDebug", DEBUG_KEY = "vm.prop.debug.mesa.tu.debug";
  static final String SKIAVK_ARG = "androidboot.debug.hwui.renderer=skiavk";

  private GpuPass() {}

  /** 存盘的值 → 认识的值；不认识的（以后的版本写的）当兼容图形 */
  static String mode(String s) {
    return TURNIP.equals(s) ? TURNIP : STD;
  }

  /** 这次开机要加的内核参数；附加内核参数里写了的 key 由 {@link RunMode#injectKnobs} 让开 */
  static List<String> args(String vmbufSock, boolean skiaVk) {
    List<String> l = new ArrayList<>(Arrays.asList("kgslpt=1", "vmbuf=" + vmbufSock, "vm.gpu=turnip", "androidboot.hardwareegl=angle"));
    if (skiaVk) l.add(SKIAVK_ARG);
    return l;
  }

  /** 调试选项写法对不对：TU_DEBUG 的词用逗号隔开。不对返回 null，空的返回空串 */
  static String debug(String s) {
    String t = s == null ? "" : s.trim().replaceAll("[\\s,]+", ",").replaceAll("^,|,$", "");
    return t.matches("[a-z0-9_,]{0,80}") ? t : null;
  }

  /** 驱动留空时就分块画的显卡（kgsl 的 chip_id），和驱动补丁 0018 的 tu8_gmem_by_default 是同一批，turnip/check.sh 会对一遍。0x44050001 = Adreno 830 */
  static final List<Long> TILED = Arrays.asList(0x44050001L);

  /** 调试选项里自己写了分不分块：那就听它的，这台的「分块画」不算 */
  static boolean saysTiling(String debug) {
    return !Collections.disjoint(Arrays.asList(debug.split(",")), Arrays.asList("gmem", "sysmem"));
  }

  /** 开机带给驱动的词：调试选项，加上这台的「分块画」选了关时的 sysmem */
  static String bootDebug(String debug, boolean tileOff) {
    return !tileOff || saysTiling(debug) ? debug : debug.isEmpty() ? "sysmem" : debug + ",sysmem";
  }

  private static final Pattern CHIP = Pattern.compile("vinit: GPU 直通：ok chip=0x([0-9a-fA-F]{1,8})\\b");

  /** vinit 试探显卡时报的型号（vinit.c 的 gpu_probe）；不是那一行返回 0 */
  static long chip(String line) {
    Matcher m = CHIP.matcher(line);
    return m.find() ? Long.parseLong(m.group(1), 16) : 0;
  }

  /**
   * 这次开机分不分块。照带给驱动的词和显卡型号推的（驱动的规矩见补丁 0018），没有去看显卡真的怎么画。
   * words = 真带进去的词；off = 其中的 sysmem 是「分块画」选了关带的；chip = 0 是虚拟机还没报
   */
  static String tiling(String words, boolean off, long chip) {
    List<String> w = Arrays.asList(words.split(","));
    if (w.contains("sysmem")) return "不分块（" + (off ? "这台的「分块画」选了关" : "调试选项里写了 sysmem") + "）";
    if (w.contains("gmem")) return "分块（调试选项里写了 gmem）";
    if (chip == 0) return "还不知道（虚拟机没有报显卡型号）";
    String id = String.format(Locale.ROOT, "0x%x", chip);
    return TILED.contains(chip) ? "分块（显卡 " + id + "，默认就分块）" : "由驱动定（显卡 " + id + "，没有改成默认分块）";
  }

  /**
   * 填的词里和分块渲染（驱动补丁 0004、0008、0009，android/gpu/turnip/README.md）有关的，和看着有用、其实只给自测用的 a2djunk（补丁 0011），说清是什么意思；没有是空串。只说明，不改填的字。
   * 这里不知道是哪种显卡，所以不写「和默认一样」：Adreno 830 默认分块（{@link #TILED}），别的多片的 A8xx 默认不分，740、750 默认由驱动自己挑
   */
  static String debugNote(String s) {
    List<String> w = Arrays.asList(s.split(","));
    if (w.contains("a2djunk") && !w.contains("a2dregs")) return "故意在寄存器里留下别的值，只给测试用";
    if (w.contains("sysmem")) return "不分块，直接画到内存";
    if (w.contains("resolvefull") && !w.contains("resolvecntl")) return "故意画坏，只给测试用";
    if (w.contains("noresolvecntl")) return "分块时不写那个寄存器，只用来对照，画面可能错位";
    return w.contains("gmem") ? "强制分块渲染；看到花字、错位就换成 sysmem 比一比" : "";
  }

  /** 日志和摘要里写的：填的词，后面括号里是说明 */
  static String debugShown(String s) {
    String n = debugNote(s);
    return n.isEmpty() ? s : s + "（" + n + "）";
  }

  static boolean hasFeature(String features) {
    return features != null && Arrays.asList(features.split(",")).contains(FEATURE);
  }

  static String withFeature(String base, boolean on) {
    return !on ? base : base.isEmpty() ? FEATURE : base + "," + FEATURE;
  }

  /** 去掉直通用的那个特性，剩下的才能和「渲染方式」比 */
  static String base(String features) {
    StringBuilder b = new StringBuilder();
    for (String f : features.split(",")) if (!f.isEmpty() && !f.equals(FEATURE)) b.append(b.length() > 0 ? "," : "").append(f);
    return b.toString();
  }

  static final String NO_COHOST = "没在用同址模式", NO_DRIVER = "这个安装包里没有直通用的驱动",
      OLD_SYSTEM = "这个系统用不了 GPU 直通（要安卓 14 以上的）";

  /** 选了直通、开机前就知道走不了的原因；null = 可以试 */
  static String blocked(boolean cohostAll, boolean driver, String failure) {
    if (failure != null) return "上次没成：" + failure;
    if (!driver) return NO_DRIVER;
    return cohostAll ? null : NO_COHOST;
  }

  // ---- 运行中的虚拟机：问一次图形服务和内核的计数 ----

  /** 只读、几百毫秒：图形服务用的是哪个驱动（GLES 那行）、漏掉的帧、转发和缓冲的计数 */
  static final String LIVE_SCRIPT = "dumpsys SurfaceFlinger 2>/dev/null | grep -E '^ *GLES:|[Mm]issed frame count' | head -n 6\n"
      + "echo \"egl=$(getprop ro.hardware.egl) hwui=$(getprop debug.hwui.renderer)\"\n"
      + "echo \"uptime=$(cut -d. -f1 /proc/uptime)\"\n"
      + "[ -r /proc/kgslpt ] && sed 's/^/kgslpt: /' /proc/kgslpt | head -n 200; true";

  /** 图形服务那一行说明画面真是 Turnip 画的（ANGLE 会把下面的 Vulkan 驱动名带出来） */
  static boolean turnipLine(String l) {
    return l.contains("GLES:") && l.contains("Turnip");
  }

  /**
   * 摘要里一节的现场部分：一行行清洗过。最前面是总数（{@link #ALWAYS}，一定有）、最近几种 hosterr 和还有几种、
   * 出了错的行（{@link #bad}）、被拒的调用（unknown，同一种并成一行）。这些不受 budget 管，合起来最多 {@link #ERR_BUDGET} 字。
   * 然后在 budget 里先放要紧的（驱动、漏帧、渲染器的计数），没出过错的命令并成一行。放不下的一行行跳过，不连累后面短的。
   * 总长不超过 ERR_BUDGET + budget，再加最后说略了几行的那一句。
   */
  static String live(String out, String rendererStats, int budget) {
    List<String> l = new ArrayList<>(Arrays.asList((out == null ? "" : out).split("\n")));
    if (rendererStats != null) for (String s : rendererStats.split("\n|；(?=vmbuf：)")) l.add("渲染器：" + s);  // 一行放不下两样，每行只留 480 字
    String[] always = new String[ALWAYS.length];
    List<String> host = new ArrayList<>(), errs = new ArrayList<>();
    List<List<String>> by = new ArrayList<>();
    for (int i = 0; i < 5; i++) by.add(new ArrayList<>());
    StringBuilder quiet = new StringBuilder(), b = new StringBuilder();
    Map<String, long[]> refused = new LinkedHashMap<>();  // 命令、原因、线程名 → 几条、共几次
    for (String raw : l) {
      String s = clean(raw, 480);
      if (s.isEmpty() || s.equals("渲染器：")) continue;
      int a = 0;
      while (a < ALWAYS.length && !s.startsWith(ALWAYS[a])) a++;
      if (a < ALWAYS.length && always[a] == null) {
        // 出错次数那行本来就短（三个数）；真来了长的，不能把上面几种和 hosterr 挤过 ERR_BUDGET
        always[a] = ALWAYS[a].equals("kgslpt: hostfaults ") ? clean(raw, 120) : s;
        continue;
      }
      if (s.startsWith("kgslpt: hosterr ")) {
        host.add(s);
        continue;
      }
      Matcher u = UNKNOWN.matcher(s);
      if (u.find()) {
        String kind = "kgslpt: unknown cmd=" + u.group(1) + " kind=" + u.group(2) + " comm=" + u.group(3);
        long[] k = refused.get(kind);
        if (k == null) refused.put(kind, k = new long[2]);
        k[0]++;
        k[1] += u.group(4) == null ? 1 : Long.parseLong(u.group(4));
        continue;
      }
      if (bad(s)) {
        errs.add(s);
        continue;
      }
      Matcher m = QUIET.matcher(s);
      if (m.find()) quiet.append(quiet.length() > 0 ? "、" : "").append(m.group(1)).append(' ').append(m.group(2));
      else by.get(rank(s)).add(s);
    }
    for (String s : always) if (s != null) b.append(s).append('\n');
    // 内核先打新的（kgslpt_err_show）
    for (int i = 0; i < host.size() && i < HOSTERRS; i++) b.append(host.get(i)).append('\n');
    if (host.size() > HOSTERRS) b.append("kgslpt: hosterr 共 ").append(host.size()).append(" 种，只列最近 ").append(HOSTERRS).append(" 种\n");
    for (Map.Entry<String, long[]> r : refused.entrySet()) errs.add(r.getKey() + " 次数=" + r.getValue()[1] + " 线程=" + r.getValue()[0]);
    int left = 0;
    for (String s : errs) {
      if (b.length() + s.length() + 1 > ERR_BUDGET) left++;
      else b.append(s).append('\n');
    }
    budget += b.length();
    if (quiet.length() > 0) by.get(3).add("kgslpt: 没出过错的命令（次数）：" + quiet);
    for (List<String> r : by) {
      for (String s : r) {
        if (b.length() + s.length() + 1 > budget) left++;
        else b.append(s).append('\n');
      }
    }
    if (left > 0) b.append("（还有 ").append(left).append(" 行略）\n");
    return b.toString();
  }

  private static final Pattern QUIET = Pattern.compile("^kgslpt: cmd (\\S+) cmd=\\S+ n=(\\d+) err=0(?: |$)");
  private static final Pattern UNKNOWN = Pattern.compile("^kgslpt: unknown \\d+ cmd=(\\S+) kind=(\\S+) seq=\\d+ pid=-?\\d+ comm=(\\S*)(?: n=(\\d{1,10}))?$");
  /** 不是 0 就是出过错的计数。timeouts、slow、late 这些平时也有，不算 */
  private static final Pattern BAD = Pattern.compile(" (?:err|refused|host_err|unknown|mismatch|e2big|einval|enomem|efault_pre|efault_post|rollback|rollback_fail|acl_denied|quota_refused|fd_err|errs|mmap_err|fault_sigbus|open_refused|protect_refused|close_err|broken)=-?[1-9]");

  /** 转发那几行里出了错的：有错或被拒的命令、哪个错误计数不是 0 */
  private static boolean bad(String s) {
    return s.startsWith("kgslpt: ") && BAD.matcher(s).find();
  }

  /** 没出错的行里，0 最先放 */
  private static int rank(String s) {
    if (!s.startsWith("kgslpt: ")) return s.startsWith("渲染器：") ? 1 : 0;
    if (s.startsWith("kgslpt: cmd ")) return 3;
    return s.startsWith("kgslpt: unknown ") ? 4 : 2;
  }

  /**
   * 一次开机里各次问到的漏帧总数：累计数只有一个的话，分不清是开机时漏的还是用的时候漏的。
   * 不是线程安全的，用的地方自己锁。
   */
  static final class Missed {
    private static final Pattern UP = Pattern.compile("(?m)^uptime=(\\d+)"), TOTAL = Pattern.compile("(?m)^ *Total missed frame count: *(\\d+)");
    private static final int MAX = 12;
    private final List<String> l = new ArrayList<>();

    void clear() {
      l.clear();
    }

    /** 收下这一次的，返回写进摘要的那行；只问到过一次就不用写 */
    String add(String out) {
      Matcher u = UP.matcher(out), t = TOTAL.matcher(out);
      if (u.find() && t.find()) {
        if (l.size() == MAX) l.remove(1);  // 第一次的留着：开机时漏了多少
        l.add(u.group(1) + " 秒 " + t.group(1));
      }
      return l.size() < 2 ? "" : "漏帧累计（开机后几秒、多少）：" + String.join("，", l) + "\n";
    }
  }

  private static final Pattern CTRL = Pattern.compile("\\p{Cntrl}+");

  /** 虚拟机里来的字不能冒充摘要的标题（==…==），也不能太长 */
  static String clean(String s) {
    return clean(s, 240);
  }

  private static String clean(String s, int max) {
    Matcher m = CTRL.matcher(s);
    String t = m.replaceAll(" ").trim().replace("==", "= =");
    return t.length() > max ? t.substring(0, max - 1) + "…" : t;
  }
}
