package com.xycs.vmbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 诊断摘要：从一份开机日志（可能上百 MB）里挑出开发者要看的内容，压到 {@link #MAX_CHARS} 字以内，一次复制就能发。
 *
 * <p>纯 Java，不依赖 Android（bench/android/tools/LogDigestTest.java 在电脑上直接用 javac 测）。日志一行一行流过
 * {@link Builder}，内存里只留计数和少量样本行。
 *
 * <p>日志行：内核 / 控制台的行以 "[ 123.4] " 开头（App 加的，秒；后面可能还跟着内核自己的 "[  123.400000] "），
 * 也有不带时间的行（vmnet:、App 自己打的）。
 */
public final class LogDigest {
  /** 摘要总长上限（字符） */
  public static final int MAX_CHARS = 24000;
  /** 文件比「最后一段」长时，开头另外读这么多（启动参数和早期里程碑在开头） */
  static final int HEAD_BYTES = 512 * 1024;
  private static final int MAX_LINE = 2000;
  private static final int KEEP_LINE = 240;
  private static final int TAIL_RING = 3000;
  private static final int TAIL_SHOW = 120;
  private static final double GAP_SEC = 8;
  private static final int MAX_GAPS = 12;
  private static final int MAX_EVENTS = 40;
  private static final int MAX_ERRS = 30;
  private static final int MAX_REP_KEYS = 20000;

  private LogDigest() {
  }

  /** 读文件做摘要：文件比 maxTailBytes 长时只读开头 512KB 和最后 maxTailBytes（≤0 = 全读）。读不了也不抛异常。 */
  public static String digest(File logFile, long maxTailBytes, String deviceLine, Pattern errLine) {
    return digest(logFile, maxTailBytes, deviceLine, errLine, 0);
  }

  /** 同上，但给调用方之后要插进去的段落留 reserve 字的余地（摘要本身压到 MAX_CHARS - reserve 以内） */
  public static String digest(File logFile, long maxTailBytes, String deviceLine, Pattern errLine, int reserve) {
    return digest(logFile, maxTailBytes, deviceLine, errLine, reserve, null, 0);
  }

  /**
   * 同上；hostScans 是 HostWatch 内存里留着的进程扫描，开机慢时放进「开机慢在哪」，scanTotal 是一共扫了几次。
   * 日志里也有（{@link #SCAN}）：null（不是正在跑的那台）或者日志里的更多时用日志里的。
   */
  static String digest(File logFile, long maxTailBytes, String deviceLine, Pattern errLine, int reserve, List<String> hostScans, int scanTotal) {
    Builder b = new Builder(errLine);
    b.hostScans = hostScans;
    b.scanTotal = scanTotal;
    b.cap = MAX_CHARS - Math.max(0, Math.min(reserve, MAX_CHARS * 2 / 3));
    try {
      long len = logFile.length();
      b.fileBytes = len;
      if (maxTailBytes <= 0 || len <= maxTailBytes + HEAD_BYTES) {
        try (InputStream in = new FileInputStream(logFile)) {
          b.feedStream(in, len, false, false);
        }
      } else {
        try (InputStream in = new FileInputStream(logFile)) {
          b.feedStream(in, HEAD_BYTES, false, true);
        }
        long from = len - maxTailBytes;
        b.skip(from - HEAD_BYTES);
        try (InputStream in = new FileInputStream(logFile)) {
          long left = from;
          while (left > 0) {
            long k = in.skip(left);
            if (k <= 0) break;
            left -= k;
          }
          b.feedStream(in, maxTailBytes, true, false);
        }
      }
    } catch (IOException | RuntimeException e) {
      b.readError = String.valueOf(e);
    }
    return b.finish(deviceLine);
  }

  /** 内存里的行做摘要 */
  public static String digest(List<String> lines, String deviceLine, Pattern errLine) {
    return digest(lines, deviceLine, errLine, 0);
  }

  public static String digest(List<String> lines, String deviceLine, Pattern errLine, int reserve) {
    return digest(lines, deviceLine, errLine, reserve, null, 0);
  }

  static String digest(List<String> lines, String deviceLine, Pattern errLine, int reserve, List<String> hostScans, int scanTotal) {
    Builder b = new Builder(errLine);
    b.hostScans = hostScans;
    b.scanTotal = scanTotal;
    b.cap = MAX_CHARS - Math.max(0, Math.min(reserve, MAX_CHARS * 2 / 3));
    if (lines != null) for (String l : lines) if (l != null) b.feed(l);
    return b.finish(deviceLine);
  }

  /**
   * 调用方在摘要里插了别的段落之后，保证总长不超过 {@link #MAX_CHARS}：先从「最后 N 行」那一节的前面去掉旧行，
   * 还不够就在末尾截断。
   */
  public static String fit(String d) {
    if (d == null || d.length() <= MAX_CHARS) return d;
    int at = d.indexOf("==最后 ");
    if (at >= 0) {
      int nl = d.indexOf('\n', at);
      int end = d.indexOf("\n==", nl < 0 ? at : nl);
      end = end < 0 ? d.length() : end + 1;
      if (nl >= 0 && nl < end) {
        String body = d.substring(nl + 1, end);
        int over = d.length() - MAX_CHARS + 40;
        int minKeep = 800;
        int cut = body.indexOf('\n', Math.min(over, Math.max(0, body.length() - minKeep - 200)));  // 不够让的也先让到只剩最少，别的再由 squeeze 让
        if (cut >= 0 && body.length() - cut - 1 >= minKeep) {
          d = d.substring(0, nl + 1) + "（为了总长不超限，前面的行略）\n" + body.substring(cut + 1) + d.substring(end);
        }
      }
    }
    d = squeeze(d, MAX_CHARS);
    if (d.length() > MAX_CHARS) d = d.substring(0, MAX_CHARS - 12) + "\n…（超长截断）\n";
    return d;
  }

  private static final String YIELDED = "（篇幅不够，后面的略）\n";

  /**
   * 压到 max 字以内：按先后从这几节里去掉后面的整行，每节最少留数字那么多，够了就停；都让完还超的，由调用方截断。
   * 「最后」「出错行」「崩溃线索」不在里面：它们最要紧，又都排在后面，别的不让的话先被截掉的就是它们。加新的节要写进来
   */
  private static String squeeze(String d, int max) {
    Object[][] yield = {{"重复最多的行", 100}, {HwVideo.SECTION, 300}, {WifiDrops.TITLE, 120}, {"时间空档", 300}, {"同址统计", 100}, {"里程碑", 0}, {"bpf 加载", 300}, {"启动信息", 0}, {NAMES, 100}, {PERF_NAME, 400},
        {PHONE_NET, 250}, {OPENS, 100}, {Kills.TITLE, 60}, {Gcs.TITLE, 60}, {SfTiming.NAME, 280}, {"手机内存", 380}, {"滑动", 500}, {AppCompile.TITLE, 300}, {STALL_NAME, 100}, {"启动信息", 160}};  // 都让完还超：启动信息每行只留 160 字
    for (Object[] y : yield) {
      int over = d.length() - max;
      if (over <= 0) return d;
      String head = "\n==" + y[0] + "==\n";
      int from = d.indexOf(head);
      if (from < 0) continue;
      from += head.length();
      int end = d.indexOf("\n==", from - 1);
      end = end < 0 ? d.length() : end + 1;
      String body = d.substring(from, end), b;
      int cmp = y[0].equals("滑动") ? body.indexOf(SlideCompare.PREFIX) : -1;
      if (cmp >= 0) {  // 「比一比」那行结论在最前面，后面的明细先让；那行本身不让
        int nl = body.indexOf('\n', cmp);
        if (nl > cmp + 300) {
          String s = body.substring(0, cmp + 299) + "…" + body.substring(nl);
          d = d.substring(0, from) + s + d.substring(end);
          end -= body.length() - s.length();
          over = d.length() - max;
          body = s;
          if (over <= 0) return d;
        }
      }
      if (y[0].equals("里程碑")) {
        b = body.replaceAll(" \\| .*", "");  // 时间都留着，只去掉原文
      } else if (y[0].equals("启动信息")) {
        b = (Integer) y[1] > 0 ? body.replaceAll("(?m)^(.{" + y[1] + "}).+$", "$1…") : body.replaceAll("(Kernel command line:.{100}).+", "$1…");  // 和「启动：」那行说的一样
      } else {
        int keep = Math.max((Integer) y[1], body.length() - over - YIELDED.length());
        int runs = y[0].equals("同址统计") ? body.indexOf("runs co-hosted 共") : -1;
        if (cmp >= 0) keep = Math.max(keep, body.indexOf('\n', cmp) + 1);
        if (runs >= 0) keep = Math.max(keep, body.indexOf('\n', runs) + 1);  // 前面的几行映射账不能少
        if (keep >= body.length()) continue;
        b = body.substring(0, Math.max(body.lastIndexOf('\n', keep - 1), body.indexOf('\n')) + 1) + YIELDED;
      }
      if (b.length() < body.length()) d = d.substring(0, from) + b + d.substring(end);
    }
    return d;
  }

  // ---------------------------------------------------------------- 行的解析

  /** s 从 from 起是不是 "[ 123.4]"：是就返回 ']' 后面（跳过一个空格）的位置，不是返回 -1 */
  static int tsEnd(String s, int from) {
    int n = s.length(), i = from;
    if (i >= n || s.charAt(i) != '[') return -1;
    i++;
    while (i < n && s.charAt(i) == ' ') i++;
    int d0 = i;
    while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
    if (i == d0 || i - d0 > 9) return -1;
    if (i < n && s.charAt(i) == '.') {
      i++;
      int f0 = i;
      while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
      if (i == f0) return -1;
    }
    if (i >= n || s.charAt(i) != ']') return -1;
    i++;
    if (i < n && s.charAt(i) == ' ') i++;
    return i;
  }

  /** 行首的时间（秒），没有就是 NaN */
  static double tsOf(String s) {
    if (tsEnd(s, 0) < 0) return Double.NaN;
    int i = 1, n = s.length();
    while (s.charAt(i) == ' ') i++;
    double v = 0;
    while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') v = v * 10 + (s.charAt(i++) - '0');
    if (i < n && s.charAt(i) == '.') {
      i++;
      double f = 0.1;
      while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
        v += (s.charAt(i++) - '0') * f;
        f /= 10;
      }
    }
    return v;
  }

  /** 去掉行首时间戳（App 的和内核的，最多两个）后正文从哪开始 */
  static int bodyAt(String s) {
    int a = tsEnd(s, 0);
    if (a < 0) return 0;
    int b = tsEnd(s, a);
    return b < 0 ? a : b;
  }

  /** 去掉时间戳和数字（数字开头的一串十六进制也算）后的样子，用来判断「是不是同一种行」 */
  static String norm(String s, int from) {
    int n = Math.min(s.length(), from + 160);
    StringBuilder sb = new StringBuilder(n - from);
    for (int i = from; i < n; i++) {
      char c = s.charAt(i);
      if (c >= '0' && c <= '9') {
        sb.append('#');
        while (i + 1 < n && isHex(s.charAt(i + 1))) i++;
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /**
   * 正则是「a|b|c」这种简单样子时，取每个分支开头的固定文字（匹配的行一定含其中之一）；看不懂的样子返回 null（不筛）。
   */
  static String[] literals(String regex) {
    if (regex.indexOf('(') >= 0 || regex.indexOf('\\') >= 0) return null;
    String[] alts = regex.split("\\|", -1);
    String[] out = new String[alts.length];
    for (int k = 0; k < alts.length; k++) {
      String a = alts[k];
      int i = 0;
      while (i < a.length() && "[].*+?^${}".indexOf(a.charAt(i)) < 0) i++;
      if (i < a.length() && "*?{".indexOf(a.charAt(i)) >= 0) i--;
      if (i < 2) return null;
      out[k] = a.substring(0, i);
    }
    return out;
  }

  private static boolean isHex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  /** 明确是崩溃的字样 */
  private static final String[] CRASH_STRONG = {
    "Fatal signal", "SIGSEGV", "SIGABRT", "SIGBUS", "Abort message", "Process: ", "FATAL EXCEPTION", "ANR in",
    "Kernel panic", "BUG:", "Oops", "Segmentation fault", "stub is gone", "Attempted to kill init",
    // init 报的「某某服务被信号杀了」：6 = abort，11 = 段错误，7 = 总线错误，4 = 非法指令（9 是正常的 kill，不算）
    "received signal 6", "received signal 11", "received signal 7", "received signal 4",
    // #64 zygote poll() 返回 -1（非 EINTR）：内核补丁 0035 的警告「um: syscall N returned -5xx to user space (comm, pid)」（正常开机一次都不该有；
    // 要带 " (" 才算，免得「back to user space now」这类普通文字误报），和 Zygote 抛出的 RuntimeException("poll failed")，
    // logcat 里是「java.lang.RuntimeException: poll failed」；不能只写 "poll failed"：epoll failed / ppoll failed 在正常开机里也有
    "to user space (", "RuntimeException: poll failed",
    // 内核建不出线程、复制不了进程：应用的 pthread_create 跟着失败，成批地崩，崩的地方看不出原因。
    // v160 起内核接着报三行：哪个进程、缺的是虚拟机的连续内存还是手机不给，再是虚拟机和手机两边当时的数
    "cohost: no host thread", "cohost: clone report", "cohost: a clone of pid ", "cohost: guest: free ", "cohost: host: ",
  };
  /** 可能有关的字样（正常开机里也有）：篇幅不够时先让给上面那些。不能写 "tombstone"：tombstoned 服务每次开机都会启动，会整片误报 */
  private static final String[] CRASH_WEAK = {"crash_dump", "Tombstone written", "died", "watchdog"};

  /**
   * 崩溃线索行：0 = 不是，2 = 明确的，1 = 可能有关的。等价于正则 Fatal signal|signal \d+ \(SIG|SIGSEGV|…|>>> .* <<<|…，
   * 用字符串查找写是为了快。
   */
  static int crashLevel(String s) {
    for (String w : CRASH_STRONG) if (s.contains(w)) return 2;
    int a = s.indexOf(">>> ");
    if (a >= 0 && s.indexOf(" <<<", a + 4) > 0) return 2;
    int g = s.indexOf(" (SIG");
    if (g > 0) {
      int i = g;
      while (i > 0 && s.charAt(i - 1) >= '0' && s.charAt(i - 1) <= '9') i--;
      if (i < g && i >= 7 && s.startsWith("signal ", i - 7)) return 2;
    }
    for (String w : CRASH_WEAK) if (s.contains(w) && !counterOnly(s, w)) return 1;
    return 0;
  }

  /** s 里每一处 w 后面都跟着 " 0"（"died 0"、"lost 0" 这种计数器，0 说明什么都没发生）：不是崩溃 */
  private static boolean counterOnly(String s, String w) {
    for (int i = s.indexOf(w); i >= 0; i = s.indexOf(w, i + 1)) {
      int j = i + w.length();
      boolean zero = j + 1 < s.length() && s.charAt(j) == ' ' && s.charAt(j + 1) == '0'
          && (j + 2 >= s.length() || " ,;)\t".indexOf(s.charAt(j + 2)) >= 0);  // died 0x7f、died 0:、died 05 都不是计数器
      if (!zero) return false;
    }
    return true;
  }

  private static final String[] PERF_PREFIX = {
    "STAT ", "PERF ", "PERF-", "手机：", "测速", "两种模式对比（", "交接计数", "同址入口计数", "项目 ", "判定：", "同址模式：达标", "不下判定",
    "另一种模式还没测", "还没有记录",
    // v120：摘要里 M0 基准的倍数块（标题行）
    "M0 基准（",
    // v146：倍数块后面那一段
    "空着的时候（", "空闲核每分钟醒", "空闲核先等一会儿再睡（", "应用冷启动（", "加速开关对照（", "加速计数 ",
  };
  /** /proc/umlstat、/proc/cohost 的计数行（测速表里「交接计数」那段，前面是测速项的名字） */
  private static final Pattern PERF_STAT_ROW = Pattern.compile(
      "^[a-z][a-z0-9_]*(_p[01])? (policy \\d|waits \\d|kern_spin |stub_spin |avg_ns |cohost )");
  /** 测速表里一行的结尾：「慢 3.7 倍」「快 1.2 倍」，对比表里的「<500ns 达标」，或 M0 基准倍数块里的「×1.8」「×-」（手机是 0 时没有倍数） */
  private static final Pattern PERF_ROW_END = Pattern.compile("(?:[慢快] [0-9.]+ 倍|<[0-9.]+(?:ns|us|ms|s) +(?:达标|没达标|比安全慢|-)|(?:^|\\s)\\S+\\s+\\S+\\s+×(?:[0-9.]+|-))\\s*$");

  /**
   * 测速输出：vmperf 的 STAT / PERF 行、测速表和「两种模式对比」表（含 /proc/umlstat、/proc/cohost 的计数行）、测速命令的回显。
   * 它们不是系统出的事：不进「崩溃线索」「重复最多」和「最后 120 行」。
   */
  static boolean perfNoise(String s, int body) {
    for (String p : PERF_PREFIX) if (s.startsWith(p, body)) return true;
    if (s.contains("vmperf") || s.contains("，测速程序") || s.contains("vmscene")) return true;
    if (s.startsWith("注意：", body) && (s.contains("那次") || s.contains("两次的"))) return true;
    String b = body == 0 ? s : s.substring(body);
    if (b.length() > 0 && b.charAt(0) >= 'a' && b.charAt(0) <= 'z' && PERF_STAT_ROW.matcher(b).find()) return true;
    return (b.indexOf('倍') >= 0 || b.indexOf('<') >= 0 || b.indexOf('×') >= 0) && PERF_ROW_END.matcher(b).find();
  }

  static boolean isCrash(String s) {
    return crashLevel(s) > 0;
  }

  private static final String[] EXIT_WORDS = {
    "exit code", "退出码", "Segmentation fault", "Kernel panic", "Attempted to kill init", "stub is gone",
  };

  private static final String[] SF_MISSING = {
    "not find", "Could not", "could not", "not found", "unable", "Unable", "Waiting for", "waiting for", "找不到",
    "Failed", "failed", "doesn't exist", "isn't", "not declared", "Tried to start",
  };

  private static final String[] MILESTONES = {
    "cohost 策略", "pid 1 同址", "zygote 启动", "system_server 出现", "surfaceflinger 启动", "composer3 在 VINTF 里 Found",
    "SurfaceFlingerAIDL 第一次找不到", "sys.boot_completed=1", "开机动画结束：1", "自动诊断：崩溃次数", "UML 退出",
  };

  /** milestone() 里「sys.boot_completed=1」是第几个 */
  private static final int MS_BOOTED = 7;

  private static boolean milestone(int i, String s) {
    switch (i) {
      case 0: return s.contains("cohost: policy");
      case 1: return s.contains("cohost: pid 1 (") && s.contains("runs co-hosted");
      case 2: return s.contains("starting service 'zygote") || (s.contains("app_process64") && s.contains("runs co-hosted"));
      case 3: return s.contains("system_server") && !s.contains("avc:") && !s.contains("audit(") && !s.contains("vinit:");
      case 4: return s.contains("starting service 'surfaceflinger'");
      case 5: return s.contains("graphics.composer3.IComposer/default in device VINTF");
      case 6:
        if (!s.contains("SurfaceFlingerAIDL")) return false;
        for (String w : SF_MISSING) if (s.contains(w)) return true;
        return false;
      case 7: return s.contains("sys.boot_completed=1") && s.contains("init");
      case 8: return s.contains("开机动画结束：1");
      case 9: {
        int k = s.indexOf("崩溃次数：");
        return k >= 0 && k + 5 < s.length() && s.charAt(k + 5) >= '0' && s.charAt(k + 5) <= '9';
      }
      case 10:
        for (String w : EXIT_WORDS) if (s.contains(w)) return true;
        return false;
      default: return false;
    }
  }

  /** 运行模式和附加内核参数放在最前面；每一项都取最后一次出现的（中途重启换了模式，说的是最后一次开机） */
  /** {@link MakerBoost} 写的一行：带着哪一档，或者为什么自动关掉了 */
  static final String BOOST = "新加速：";
  private static final String UM_WIFI = WifiDrops.KERNEL;
  private static final String[] INFO_KEYS = {
    "运行模式：", "附加内核参数：", "启动：", "Kernel command line:", "Linux version", "cohost: policy", "Co-hosted layout", "Kernel image shared", "Userspace mode",
    Carried.TAG, "同址加速：", BOOST, CommonTune.TAG, MakerExtras.TAG, RunMode.DIRECT_TITLE + "：", "同址同步：", "手机信息：", GuestWifi.TAG, UM_WIFI, "vinit: id skipped", "vinit: id warn", "vinit: modem ", "vinit: brightness patch ",
    "vinit: swcodec libui patch ", "vinit: bg ", "vinit: compose patch ", "vinit: fence pass patch ", "vinit: video patch ", TeeKeys.TAG, HwVideo.TAG, Parts.TAG, "vinit: VMPARTS ",
  };
  private static final int[] INFO_MAX = {200, 300, 700, 600, 200, 300, 160, 160, 160, Carried.MAX, 300, 300, 300, 300, 300, 300, 200, 200, 200, 160, 160, 160, 160, 160, 160, 160, 160, 160, 160, 420, 200, 240};
  /** 从这一项起是可有可无的：没出现不写进「没出现」 */
  private static final int INFO_OPTIONAL = 9;
  private static final int INFO_START = 2;

  // ---------------------------------------------------------------- 累积

  /** 网络程序（android/net/dns_patch.go）说的域名情况。它只写后缀和次数，不写是哪个网站；次数从开机累计，留最后一行就够 */
  static final class Names {
    static final String PREFIX = "vmnet: ", BAD = "域名查不了：";
    static final int MAX = 420;
    private String last;
    private boolean others;

    void add(String raw) {
      int at = raw.indexOf(BAD);
      if (at >= 0) last = raw.substring(at + BAD.length()).trim();
      else if (raw.contains("DNS：手机系统的解析器正常") || raw.contains("改问手机网络的 DNS 服务器，正常")) others = true;
    }

    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (last == null) return l;
      l.add("次数（只写后缀，不写是哪个网站）：" + cut(last, 200));
      l.add(others ? "虚拟机的域名都交给手机去查。这些手机自己的网络没有查到，别的域名查得到：要连它们的应用会说没网，换一个网络（流量、别的 Wi-Fi）再试"
          : "虚拟机的域名都交给手机去查，这次一个都没有查到：先看手机自己能不能上网");
      return l;
    }
  }

  private static final class Event {
    String line;
    int count = 1;
    double t1, t2;
    long lastN;
    final List<String> before = new ArrayList<>(3);
    final List<String> after = new ArrayList<>(3);
    boolean strong;
    long seq;
  }

  /** 事件太多时只留最早的 30 个和最后的 30 个 */
  private static final class Events {
    final ArrayList<Event> head = new ArrayList<>();
    final ArrayDeque<Event> tail = new ArrayDeque<>();
    long total;

    void add(Event e) {
      total++;
      if (head.size() < 30) {
        head.add(e);
      } else {
        tail.addLast(e);
        if (tail.size() > 30) tail.removeFirst();
      }
    }

    /** 最多 max 个：放不下时留前面六成、后面四成 */
    List<Event> pick(int max) {
      List<Event> all = new ArrayList<>(head);
      all.addAll(tail);
      if (all.size() <= max) return all;
      int first = max * 6 / 10;
      List<Event> out = new ArrayList<>(all.subList(0, first));
      out.addAll(all.subList(all.size() - (max - first), all.size()));
      return out;
    }
  }

  private static final class Gap {
    double t1, t2;
    final List<String> before = new ArrayList<>(2);
    final List<String> after = new ArrayList<>(2);
  }

  private static final class Rep {
    String line;
    int count;
    double t1 = Double.NaN, t2 = Double.NaN;
  }

  /** 一行一行喂进来，最后 finish() 出摘要 */
  static final class Builder {
    private final Matcher err;
    /** 出错行的正则每个分支开头的固定文字：先用字符串查找筛一遍，绝大多数行不用跑正则 */
    private final String[] errWords;
    long fileBytes = -1;
    int cap = MAX_CHARS;
    String readError;
    private long skipped;
    private long n, chars;
    private double firstTs = Double.NaN, lastTs = Double.NaN;
    /** 上一行的时间：prevTs 不算内核定时打的行（算时间空档用），seenTs 算（认重启用） */
    private double prevTs = Double.NaN, seenTs = Double.NaN;
    private int restarts;

    private final String[] info = new String[INFO_KEYS.length];
    private final String[] msLine = new String[MILESTONES.length];
    private final double[] msAt = new double[MILESTONES.length];
    private final boolean[] msExact = new boolean[MILESTONES.length];
    private int msLeft = MILESTONES.length;

    private long avcLines;
    private long cohostRuns, suppressed, suppressedLines;
    /**
     * 哪个进程的映射多到手机不肯再给，都是拿来干什么的（cohost: maps: …，内核每次开机最多打三行）。放在「同址统计」最前面：
     * 开得不慢也没崩的那次也要有，不能折叠，也不能被别的挤掉。中途重启过就留最后三行
     */
    private static final String MAPS = "cohost: maps: ";
    private final ArrayDeque<String> maps = new ArrayDeque<>(4);
    private final HashMap<String, int[]> cohostBy = new HashMap<>();

    /** GPU 直通 G2 自检的行（正文以 "G2 " 开头）；摘要里的「G2 自检」一节 */
    private final G2 g2 = new G2();

    /** bpfloader / NetBpfLoad 相关的行和退出码；摘要里的「bpf 加载」一节（GSI 重启的根因在这里） */
    private final Bpf bpf = new Bpf();

    /** 进程扫描、内核心跳、内核采样的行和开完机的时间；摘要里的「开机慢在哪」一节 */
    private final Slow slow = new Slow();
    /** 挂的是厂商系统（vinit 说了 rom plan）：摘要总带「桌面性能账」 */
    private boolean maker;

    /** 内核没救回来的错误：现场报告、丢掉的进程、它们用着的 GPU；摘要里的「内核错误现场」一节 */
    private final Faults faults = new Faults();

    /** 厂商系统把 my_* 叠到 product 上了没有；「启动信息」里的一行 */
    private final Stacked stacked = new Stacked();
    private final Lacked lacked = new Lacked();

    /** init 卸 /data 的结果、谁占着；摘要里的「关机」一节 */
    private final Shut shut = new Shut();

    /** 哪个服务失败让 init 重启的；放在摘要最前面 */
    private final Reboots reboots = new Reboots();
    private final Loops loops = new Loops();
    List<String> hostScans;
    int scanTotal;

    private final ArrayDeque<String> last3 = new ArrayDeque<>(4);
    /** 还在等「后面几行」的上下文：{列表, 要凑够几行} */
    private final ArrayList<Object[]> pending = new ArrayList<>();

    private final HashMap<String, Event> openEvents = new HashMap<>();
    private final Events evStrong = new Events(), evWeak = new Events();
    private long evLines;

    private final ArrayList<Gap> gaps = new ArrayList<>();
    private long gapCount;

    private final HashMap<String, Rep> reps = new HashMap<>();
    private int repPruneAt = 2;

    private long errTotal;
    private final HashSet<String> errKeys = new HashSet<>();
    private final ArrayList<String> errs = new ArrayList<>();

    private final String[] ring = new String[TAIL_RING];
    private long ringN;

    Builder(Pattern errLine) {
      err = errLine != null ? errLine.matcher("") : null;
      errWords = errLine != null ? literals(errLine.pattern()) : null;
    }

    private boolean isErr(String s) {
      if (errWords != null) {
        boolean any = false;
        for (String w : errWords) {
          if (s.contains(w)) {
            any = true;
            break;
          }
        }
        if (!any) return false;
      }
      return err.reset(s).find();
    }

    /** 从流里读最多 limit 字节，按行喂（一行最多留 2000 字符）。dropFirst / dropLast：头尾可能是半行，丢掉 */
    void feedStream(InputStream in, long limit, boolean dropFirst, boolean dropLast) throws IOException {
      final long[] left = {limit};
      InputStream lim = new InputStream() {
        @Override
        public int read() throws IOException {
          if (left[0] <= 0) return -1;
          int c = in.read();
          if (c >= 0) left[0]--;
          return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          if (left[0] <= 0) return -1;
          int k = in.read(b, off, (int) Math.min(len, left[0]));
          if (k > 0) left[0] -= k;
          return k;
        }
      };
      Reader r = new InputStreamReader(lim, StandardCharsets.UTF_8);
      char[] buf = new char[1 << 16];
      StringBuilder sb = new StringBuilder(256);
      boolean skipFirst = dropFirst;
      int k;
      while ((k = r.read(buf)) > 0) {
        for (int i = 0; i < k; i++) {
          char c = buf[i];
          if (c == '\n') {
            if (skipFirst) skipFirst = false;
            else feed(sb.toString());
            sb.setLength(0);
          } else if (c != '\r' && sb.length() < MAX_LINE) {
            sb.append(c);
          }
        }
      }
      if (sb.length() > 0 && !skipFirst && !dropLast) feed(sb.toString());
    }

    /** 中间跳过了一段没读：前后不算时间空档，上下文也不跨过去 */
    void skip(long bytes) {
      skipped += Math.max(0, bytes);
      reboots.skip();
      prevTs = seenTs = Double.NaN;
      last3.clear();
      pending.clear();
      openEvents.clear();
      java.util.Arrays.fill(ring, null);
      ringN = 0;
    }

    private final Mem mem = new Mem();
    private final SlideLog slides = new SlideLog();
    /** 最近一次「比一比」 */
    private String compared;
    private final KernelStalls stalls = new KernelStalls();
    private final AppOpens.Digest opens = new AppOpens.Digest();
    /** init 停着等 ksud 的 post-fs-data，{到第几秒, 等了几秒} */
    private double[] ksuWait;
    private final WifiDrops drops = new WifiDrops();
    private final NetSteps.Say net = new NetSteps.Say();

    private final Names names = new Names();

    void feed(String raw) {
      n++;
      chars += raw.length() + 1;
      String line = raw.length() > KEEP_LINE ? raw.substring(0, KEEP_LINE) + "…" : raw;
      double ts = tsOf(raw);
      int body = bodyAt(raw);
      if (raw.startsWith(SCAN, body)) {  // App 自己写的：不是虚拟机的话，不算时间空档，也不进别的节
        slow.addScan(raw.substring(body + SCAN.length()), ts);
        return;
      }
      if (raw.startsWith(MEM, body)) {
        mem.add(raw.substring(body + MEM.length()), ts, seenTs);
        return;
      }
      if (raw.startsWith(FLOW, body)) {
        mem.flow(raw.substring(body + FLOW.length()), ts, seenTs);
        return;
      }
      if (raw.startsWith(CAP, body)) {
        mem.cap(raw.substring(body + CAP.length()), ts, seenTs);
        return;
      }
      if (raw.startsWith(WEIGH, body)) {
        mem.weigh(raw.substring(body), ts, seenTs);
        return;
      }
      if (raw.startsWith(WARN, body)) {
        mem.warn(raw.substring(body), ts, seenTs);
        return;
      }
      if (raw.startsWith(GIVE, body)) {  // MemFlow 记的带时间，MemGive 记的不带
        mem.gave(raw.substring(body), seenTs);
        return;
      }
      if (raw.startsWith(SlideLog.PREFIX)) {
        slides.add(raw.substring(SlideLog.PREFIX.length()), seenTs);
        return;
      }
      if (raw.startsWith(CrashWatch.STORM)) {  // 只给「滑动」一节用
        slides.storm(raw.substring(CrashWatch.STORM.length()), seenTs);
        return;
      }
      if (raw.startsWith(SlideCompare.PREFIX)) {  // 每换一段也有一行，只留比出来的；没换回去的那句结果里也有，没比成时才单独一行
        if (SlideCompare.told(raw)) compared = raw;
        return;
      }
      if (raw.startsWith(AppOpens.PREFIX)) {
        opens.add(raw.substring(AppOpens.PREFIX.length()));
        return;
      }
      if (raw.startsWith(FRONT, body)) {
        stalls.front(raw.startsWith(TO_FRONT, body + FRONT.length()), ts, seenTs);
        return;
      }
      if (raw.startsWith(AppOpens.KERNEL, body)) opens.kernel(raw.substring(body));
      if (raw.startsWith(KernelStalls.PREFIX, body)) {  // 里面有函数名，别的节会当成出了事
        stalls.add(raw.substring(body), ts);
        return;
      }
      if (raw.startsWith(UM_WIFI, body)) drops.add(raw.substring(body), ts);
      if (body == 0) net.add(raw);

      if (raw.startsWith(Names.PREFIX, body)) names.add(raw);

      boolean profile = raw.startsWith(Slow.PROFILE, body);
      // 内核的看门狗线程定时打的，客户机卡死了也有：不打断时间空档，也不占事件 / 空档的「前后几行」
      boolean timed = profile || raw.startsWith(Slow.BEAT, body);

      // 前面的事件 / 空档等着的「后面几行」
      if (!timed && !pending.isEmpty()) {
        for (Iterator<Object[]> it = pending.iterator(); it.hasNext(); ) {
          Object[] p = it.next();
          @SuppressWarnings("unchecked")
          List<String> l = (List<String>) p[0];
          l.add(line);
          if (l.size() >= (Integer) p[1]) it.remove();
        }
      }

      if (!Double.isNaN(ts)) {
        if (Double.isNaN(firstTs)) firstTs = ts;
        if (ts - seenTs < -5) {  // 还没有上一行时是 NaN，比较是 false
          if (seenTs - prevTs > GAP_SEC) addGap(prevTs, seenTs, line);  // 重启前一直没动静
          restarts++;
          slow.clear();  // 中途重启过：说的是最后一次开机
          faults.clear();
          shut.newBoot();
          reboots.newBoot();
          loops.newBoot();
          mem.newBoot();
          stalls.newBoot();
          opens.newBoot();
          ksuWait = null;
          drops.newBoot();
          prevTs = Double.NaN;
        } else if (!timed && ts - prevTs > GAP_SEC) {
          addGap(prevTs, ts, line);
        }
        if (!timed) prevTs = ts;
        seenTs = lastTs = ts;
      }
      double at = Double.isNaN(ts) ? lastTs : ts;
      // 控制台回显的命令行（自动诊断那条里什么关键字都有）不算数
      boolean echoed = raw.contains("$(") || raw.contains("grep -");

      if (!echoed && raw.startsWith("G2 ", body)) g2.add(raw.substring(body));
      if (!echoed) slow.add(raw, body, ts, at);
      if (!maker && !echoed) maker = raw.startsWith(ROM_PLAN, body);
      if (!echoed) stacked.add(raw, body);
      if (!echoed) lacked.add(raw, body);
      boolean fault = !echoed && faults.add(raw, body, at);
      boolean dump = !echoed && shut.add(raw, body, at);

      if (!echoed) {
        for (int i = 0; i < info.length; i++) {
          boolean hit = i == INFO_START ? raw.startsWith(INFO_KEYS[i], body) && raw.contains("mem=") : raw.contains(INFO_KEYS[i]);
          if (hit) info[i] = cut(raw, INFO_MAX[i]);
        }
      }
      if (msLeft > 0 && !echoed && !profile) {  // 采样行里有进程名（system_server、bpfloader），不是它们出的事
        for (int i = 0; i < msLine.length; i++) {
          if (msLine[i] != null || !milestone(i, raw)) continue;
          msLine[i] = cut(raw.substring(body), 160);
          msAt[i] = at;
          msExact[i] = !Double.isNaN(ts);
          msLeft--;
        }
      }

      if (!echoed && raw.contains(KSU_WAIT)) {
        Matcher m = TOOK.matcher(raw);
        if (m.find()) ksuWait = new double[] {at, Double.parseDouble(m.group(1))};
      }

      boolean cohostRun = false, map = !echoed && raw.startsWith(MAPS, body);
      if (map) {
        maps.addLast(cut(raw, 500));
        if (maps.size() > 3) maps.removeFirst();
      }
      if (raw.contains("cohost")) {
        int cs = raw.indexOf(" callbacks suppressed");
        if (cs > 0) {
          int i = cs;
          while (i > 0 && raw.charAt(i - 1) >= '0' && raw.charAt(i - 1) <= '9') i--;
          if (i < cs && cs - i < 10) suppressed += Long.parseLong(raw.substring(i, cs));
          suppressedLines++;
        } else {
          int e = raw.indexOf(") runs co-hosted");
          int p = raw.indexOf("cohost: pid ");
          if (e > 0 && p >= 0) {
            int o = raw.indexOf('(', p);
            if (o > 0 && o < e) {
              cohostRun = true;
              cohostRuns++;
              String name = raw.substring(o + 1, e);
              int[] c = cohostBy.get(name);
              if (c == null) {
                if (cohostBy.size() < 5000) cohostBy.put(name, new int[] {1});
              } else {
                c[0]++;
              }
            }
          }
        }
      }

      String key = norm(raw, body);

      // SELinux 的 avc 拒绝（宽容模式下只是记录）刷屏太多：只数个数，不进「崩溃线索」「重复最多」和「最后 120 行」
      boolean avc = raw.contains("avc:  denied");
      if (avc) avcLines++;
      if (!echoed && !avc && !profile) bpf.add(raw, body);
      if (!echoed && !avc && !timed) {
        reboots.add(raw, body, at);
        loops.add(raw, body, at);
      }

      boolean noise = perfNoise(raw, body);
      int crash = echoed || avc || profile || raw.contains("Kernel command line:") ? 0 : crashLevel(raw);  // 采样行里有函数名（watchdog 之类），不是崩溃
      // 测速噪声只管弱线索：测速程序自己段错误（Fatal signal …）是真证据，不能因为行里有 vmperf 就藏起来
      boolean quiet = noise && crash < 2;
      if (quiet) crash = 0;
      if (crash > 0) {
        evLines++;
        Event ev = openEvents.get(key);
        boolean near = ev != null && (n - ev.lastN <= 300 || (!Double.isNaN(at) && !Double.isNaN(ev.t2) && at >= ev.t2 && at - ev.t2 <= 30));
        if (near) {
          ev.count++;
          ev.t2 = at;
          ev.lastN = n;
          ev.after.clear();
          unpend(ev.after);
        } else {
          ev = new Event();
          ev.line = line;
          ev.t1 = ev.t2 = at;
          ev.lastN = n;
          ev.seq = n;
          ev.strong = crash > 1;
          ev.before.addAll(last3);
          (ev.strong ? evStrong : evWeak).add(ev);
          if (openEvents.size() > 5000) openEvents.clear();
          openEvents.put(key, ev);
        }
        pending.add(new Object[] {ev.after, 3});
      }

      if (!cohostRun && !avc && !quiet && !profile) {
        Rep r = reps.get(key);
        if (r == null) {
          if (reps.size() >= MAX_REP_KEYS) pruneReps();
          r = new Rep();
          r.line = line;
          r.t1 = at;
          reps.put(key, r);
        }
        r.count++;
        r.t2 = at;
      }

      if (err != null && !echoed && !profile && isErr(raw)) {
        errTotal++;
        if (errs.size() < MAX_ERRS && errKeys.size() < 5000 && errKeys.add(key)) errs.add(line);
      }

      if (!timed) {
        last3.addLast(line);
        if (last3.size() > 3) last3.removeFirst();
      }
      if (!avc && !quiet && !echoed && !fault && !dump && !map) ring[(int) (ringN++ % TAIL_RING)] = line;
    }

    private void unpend(List<String> l) {
      for (Iterator<Object[]> it = pending.iterator(); it.hasNext(); ) if (it.next()[0] == l) it.remove();
    }

    private void addGap(double t1, double t2, String line) {
      gapCount++;
      Gap g = new Gap();
      g.t1 = t1;
      g.t2 = t2;
      Iterator<String> it = last3.iterator();
      if (last3.size() > 2) it.next();
      while (it.hasNext()) g.before.add(it.next());
      g.after.add(line);
      if (gaps.size() >= MAX_GAPS) {
        int min = 0;
        for (int i = 1; i < gaps.size(); i++) if (gaps.get(i).t2 - gaps.get(i).t1 < gaps.get(min).t2 - gaps.get(min).t1) min = i;
        if (gaps.get(min).t2 - gaps.get(min).t1 >= t2 - t1) return;
        unpend(gaps.remove(min).after);
      }
      gaps.add(g);
      pending.add(new Object[] {g.after, 2});
    }

    /** 种类太多时把只出现过几次的丢掉（重复很多的行早就超过门槛了） */
    private void pruneReps() {
      while (reps.size() >= MAX_REP_KEYS * 3 / 4) {
        final int th = repPruneAt;
        for (Iterator<Map.Entry<String, Rep>> it = reps.entrySet().iterator(); it.hasNext(); ) if (it.next().getValue().count < th) it.remove();
        if (reps.size() >= MAX_REP_KEYS * 3 / 4) repPruneAt++;
      }
    }

    // -------------------------------------------------------------- 输出

    String finish(String deviceLine) {
      if (seenTs - prevTs > GAP_SEC) {  // 卡住以后再没有别的行
        addGap(prevTs, seenTs, "（到日志结尾都只有内核定时打的心跳 / 采样）");
        prevTs = seenTs;
      }
      boolean small = cap < 12_000;  // 下面 cap 还会加，加的都有主了
      StringBuilder out = new StringBuilder(MAX_CHARS);
      out.append("==诊断摘要==\n");
      if (deviceLine != null && !deviceLine.isEmpty()) out.append(cut(deviceLine, 300)).append('\n');
      out.append("日志：").append(n).append(" 行，").append(size(chars));
      if (skipped > 0) out.append("（文件共 ").append(size(fileBytes)).append("，只看了开头 ").append(size(HEAD_BYTES)).append(" 和最后一段，中间 ").append(size(skipped)).append(" 没看）");
      if (!Double.isNaN(firstTs)) out.append("，时间 ").append(t(firstTs)).append("–").append(t(lastTs)).append(" 秒");
      if (restarts > 0) out.append("，时间倒退 ").append(restarts).append(" 次（中途重启过，下面的时间以各次开机为准）");
      if (avcLines > 0) out.append("；其中 avc: denied ").append(avcLines).append(" 行（下面除了「出错行」都不算它）");
      out.append('\n');
      if (readError != null) out.append("（读日志出错：").append(cut(readError, 200)).append("）\n");
      if (n == 0) out.append("（没有日志）\n");

      section(out, "反复退出", loops.lines(), 900);
      section(out, "谁引起的重启", reboots.lines(skipped > 0), Reboots.MAX);
      String g2sec = g2.section();
      if (g2sec != null) out.append(g2sec);
      int air = 0;  // 带着 Wi-Fi 的多两行：别把排在后面的（亮度补丁、厂商叠加）挤掉
      for (int i = 0; i < info.length; i++) if (info[i] != null && (INFO_KEYS[i].equals(GuestWifi.TAG) || INFO_KEYS[i].equals(UM_WIFI) || INFO_KEYS[i].equals(Carried.TAG) || INFO_KEYS[i].equals(HwVideo.TAG))) air += info[i].length() + 1;
      section(out, "启动信息", infoLines(), 2400 + air);
      // 开机慢：这一节紧跟在启动信息后面（fit 和下面的超长截断都是从后面去的，去不到它），后面几节让出篇幅。
      // 没开完机又有明确的崩溃：崩溃线索更要紧，它们一个字不让，这一节只拿最少的
      boolean sl = slow.show(), tight = sl && slow.hasContent(hostScans) && !(slow.neverBooted() && evStrong.total > 0);
      if (sl) {
        int budget = tight ? Math.max(SLOW_MIN, Math.min(slow.budget(), cap * 55 / 100)) : SLOW_MIN;
        out.append(SLOW_TITLE).append('\n');
        for (String s : slow.lines(hostScans, scanTotal, skipped > 0, budget)) out.append(s).append('\n');
        cap = Math.min(MAX_CHARS, cap + SLOW_EXTRA);
      }
      List<String> fl = faults.lines();
      int before = out.length();
      section(out, "内核错误现场", fl, Faults.MAX);
      section(out, "关机", shut.lines(), Shut.MAX);
      cap += out.length() - before;  // 只有真出了事才有，别的节不用为它让
      before = out.length();
      List<String> sw = slides.lines();
      if (compared != null) sw.add(Math.min(1, sw.size()), cut(compared, SlideCompare.MAX - 10));  // 紧跟在结论后面：这一节让的时候从末尾去
      section(out, "滑动", sw, SlideLog.MAX + SlideCompare.MAX);
      section(out, STALL_NAME, stalls.lines(), KernelStalls.MAX);
      section(out, OPENS, opens.lines(), AppOpens.Digest.MAX);
      section(out, WifiDrops.TITLE, drops.lines(), WifiDrops.MAX);
      if (maker) section(out, PERF_NAME, Perf.lines(slow.profile.l, slow.booted, slow.last), Perf.MAX);
      if (small) cap += out.length() - before;  // 地方够时由「最后」那一节让，总长不变；不够时那里也没什么可让的了
      section(out, NAMES, names.lines(), Names.MAX);
      section(out, "手机内存", mem.lines(small), mem.max());  // 每份摘要都有，算在总长里
      section(out, PHONE_NET, net.lines(), NetSteps.MAX);
      section(out, "里程碑", milestoneLines(), 2300);
      // 调用方要插的段很长时（直通时崩溃：调用链加 /proc/kgslpt）留给这里的只有 8000 字：前面几节让一让，「最后」和「出错行」总要有
      boolean lean = cap < 12_000;
      section(out, "bpf 加载", bpf.lines(reboots.culprit()), lean ? 600 : tight ? 900 : 2200);
      int mapsLen = len(new ArrayList<>(maps));
      cap += mapsLen;  // 和「内核错误现场」一样：有才有，别的节不用为它让
      section(out, "同址统计", cohostLines(), 900 + mapsLen);
      List<String> errSec = errLines();
      int errMax = lean ? 1000 : 2400, tailMin = lean ? 1000 : 1600;
      int errLen = Math.min(errMax, len(errSec) + 60), end = cap - errLen - tailMin - 200;
      int crash = Math.min(tight ? 3500 : 6000, Math.max(1200, end - out.length() - 600));
      section(out, "崩溃线索", crashLines(crash), crash + 200);
      section(out, "时间空档", gapLines(), Math.min(tight ? 1800 : 3000, Math.max(300, end - out.length() - 300)));
      section(out, "重复最多的行", repLines(), Math.min(tight ? 1200 : 2000, Math.max(200, end - out.length())));
      // 最后 120 行放在出错行前面，篇幅用剩下的
      int room = cap - out.length() - errLen - 200;
      section(out, "最后 " + TAIL_SHOW + " 行", tailLines(Math.max(tailMin - 100, room - 80)), Math.max(tailMin, room));
      section(out, "出错行", errSec, errMax);
      String d = squeeze(out.toString(), cap);
      return d.length() <= cap ? d : d.substring(0, cap - 12) + "\n…（超长截断）\n";
    }

    private List<String> infoLines() {
      List<String> l = new ArrayList<>();
      StringBuilder miss = new StringBuilder();
      for (int i = 0; i < info.length; i++) {
        if (info[i] != null) l.add(info[i]);
        else if (i < INFO_OPTIONAL) miss.append(miss.length() > 0 ? "、" : "").append(INFO_KEYS[i].replace("：", "").replace(":", ""));
      }
      if (stacked.line() != null) l.add(stacked.line());
      if (lacked.line() != null) l.add(lacked.line());
      if (miss.length() > 0) l.add("（没出现：" + miss + "）");
      return l;
    }

    private List<String> milestoneLines() {
      List<String> l = new ArrayList<>();
      for (int i = 0; i < MILESTONES.length; i++) {
        if (msLine[i] == null) l.add(String.format(Locale.ROOT, "%8s  %s", "没出现", MILESTONES[i]));
        else l.add(String.format(Locale.ROOT, "%8s  %s | %s", Double.isNaN(msAt[i]) ? "?" : (msExact[i] ? "" : "~") + t(msAt[i]), MILESTONES[i], msLine[i]));
      }
      if (ksuWait != null && ksuWait[1] > 1)
        l.add(String.format(Locale.ROOT, "%8s  等 KernelSU 模块 %.1f 秒（init 停着等它的 post-fs-data 跑完，什么都不往下走）", t(ksuWait[0]), ksuWait[1]));
      l.add("（左边是第一次出现的时间，秒；~ = 那行自己没有时间，用的是前一行的）");
      return l;
    }

    private List<String> cohostLines() {
      List<String> l = new ArrayList<>(maps);
      l.add("runs co-hosted 共 " + cohostRuns + " 行，" + cohostBy.size() + " 种程序"
          + (suppressedLines > 0 ? "；另有 " + suppressedLines + " 行 callbacks suppressed，被抑制 " + suppressed + " 条" : ""));
      List<Map.Entry<String, int[]>> es = new ArrayList<>(cohostBy.entrySet());
      Collections.sort(es, (a, b) -> b.getValue()[0] != a.getValue()[0] ? b.getValue()[0] - a.getValue()[0] : a.getKey().compareTo(b.getKey()));
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < es.size() && i < 25; i++) {
        String s = es.get(i).getValue()[0] + " " + cut(es.get(i).getKey(), 20);
        if (sb.length() + s.length() > 96) {
          l.add(sb.toString());
          sb.setLength(0);
        }
        sb.append(sb.length() > 0 ? "，" : "").append(s);
      }
      if (sb.length() > 0) l.add(sb.toString());
      if (es.size() > 25) l.add("（还有 " + (es.size() - 25) + " 种没列）");
      return l;
    }

    private List<String> crashLines(int budget) {
      List<String> l = new ArrayList<>();
      long total = evStrong.total + evWeak.total;
      if (total == 0) {
        l.add("（没有）");
        return l;
      }
      // 最多 40 个：明确是崩溃的优先，剩下的名额给「可能有关的」；列的时候按出现的先后
      List<Event> pick = evStrong.pick(MAX_EVENTS);
      if (pick.size() < MAX_EVENTS) pick.addAll(evWeak.pick(MAX_EVENTS - pick.size()));
      Collections.sort(pick, (a, b) -> Long.compare(a.seq, b.seq));
      int m = pick.size();
      // 篇幅：先给明确的事件（最后 3 个先来，多半是致命的那个）连上下文，再给其余事件的事件行，还有剩的补上下文
      List<Integer> order = new ArrayList<>();
      for (int i = m - 1, k = 0; i >= 0 && k < 3; i--) {
        if (pick.get(i).strong) {
          order.add(i);
          k++;
        }
      }
      for (int i = 0; i < m; i++) if (pick.get(i).strong && !order.contains(i)) order.add(i);
      boolean[] ctx = new boolean[m], show = new boolean[m];
      int used = 100;
      for (int i : order) {
        int c = mainCost(pick.get(i)) + ctxCost(pick.get(i));
        if (used + c <= budget * 7 / 10) {
          used += c;
          show[i] = ctx[i] = true;
        } else if (used + mainCost(pick.get(i)) <= budget) {
          used += mainCost(pick.get(i));
          show[i] = true;
        }
      }
      for (int i = 0; i < m; i++) {
        if (show[i] || used + mainCost(pick.get(i)) > budget) continue;
        used += mainCost(pick.get(i));
        show[i] = true;
      }
      for (int i = 0; i < m; i++) {
        if (!show[i] || ctx[i] || used + ctxCost(pick.get(i)) > budget) continue;
        used += ctxCost(pick.get(i));
        ctx[i] = true;
      }
      long shown = 0;
      l.add("共 " + total + " 个事件（" + evLines + " 行；相似的行折叠成一个），其中明确是崩溃的 " + evStrong.total + " 个。> 是事件行，缩进的是它前后各 3 行");
      for (int i = 0; i < m; i++) {
        if (!show[i]) continue;
        Event e = pick.get(i);
        shown++;
        if (ctx[i]) for (String x : e.before) l.add("    " + cut(x, 120));
        l.add("  > " + cut(e.line, 200) + (e.count > 1 ? "（×" + e.count + "，" + t(e.t1) + "–" + t(e.t2) + " 秒）" : ""));
        if (ctx[i]) for (String x : e.after) l.add("    " + cut(x, 120));
      }
      if (total > shown) l.add("还有 " + (total - shown) + " 个没列");
      return l;
    }

    private static int mainCost(Event e) {
      return Math.min(201, e.line.length()) + 30;
    }

    private static int ctxCost(Event e) {
      int c = 0;
      for (String x : e.before) c += Math.min(121, x.length()) + 5;
      for (String x : e.after) c += Math.min(121, x.length()) + 5;
      return c;
    }

    private List<String> gapLines() {
      List<String> l = new ArrayList<>();
      if (gapCount == 0) {
        l.add("（没有超过 " + (int) GAP_SEC + " 秒的）");
        return l;
      }
      l.add("相邻两行相差超过 " + (int) GAP_SEC + " 秒的（内核定时打的心跳、采样不算）有 " + gapCount + " 处" + (gapCount > gaps.size() ? "，列最长的 " + gaps.size() + " 处" : "") + "：");
      List<Gap> gs = new ArrayList<>(gaps);
      if (restarts == 0) Collections.sort(gs, (a, b) -> Double.compare(a.t1, b.t1));
      for (Gap g : gs) {
        l.add(t(g.t1) + " → " + t(g.t2) + "（" + t(g.t2 - g.t1) + " 秒）");
        for (String s : g.before) l.add("    " + cut(s, 100));
        l.add("    ……");
        for (String s : g.after) l.add("    " + cut(s, 100));
      }
      return l;
    }

    private List<String> repLines() {
      List<Rep> rs = new ArrayList<>();
      for (Rep r : reps.values()) if (r.count >= 5) rs.add(r);
      Collections.sort(rs, (a, b) -> b.count != a.count ? b.count - a.count : Double.compare(a.t1, b.t1));
      List<String> l = new ArrayList<>();
      if (rs.isEmpty()) l.add("（没有出现 5 次以上的）");
      for (int i = 0; i < rs.size() && i < 10; i++) l.add(cut(rs.get(i).line, 150) + times(rs.get(i).count, rs.get(i).t1, rs.get(i).t2));
      if (rs.size() > 10) l.add("（出现 5 次以上的行共 " + rs.size() + " 种，只列前 10）");
      return l;
    }

    private List<String> errLines() {
      List<String> l = new ArrayList<>();
      if (err == null) return l;
      if (errTotal == 0) {
        l.add("（没有）");
        return l;
      }
      l.add("共 " + errTotal + " 行，前 " + errs.size() + " 种：");
      for (String s : errs) l.add(cut(s, 140));
      return l;
    }

    /** 最后的行：同一种行只留最后一次（标上次数），留够 120 种；篇幅不够就从前面去掉 */
    private List<String> tailLines(int budget) {
      int have = (int) Math.min(ringN, TAIL_RING);
      LinkedHashMap<String, Rep> seen = new LinkedHashMap<>();
      for (int i = 0; i < have; i++) {
        String s = ring[(int) ((ringN - 1 - i) % TAIL_RING)];
        if (slow.show() && s.startsWith(Slow.PROFILE, bodyAt(s))) continue;  // 「开机慢在哪」里有，没放的那里也写了
        double ts = tsOf(s);
        String key = norm(s, bodyAt(s));
        Rep r = seen.get(key);
        if (r == null) {
          if (seen.size() >= TAIL_SHOW) continue;
          r = new Rep();
          r.line = s;
          r.t2 = ts;
          seen.put(key, r);
        }
        r.count++;
        if (!Double.isNaN(ts)) r.t1 = ts;
      }
      ArrayList<String> rev = new ArrayList<>();
      int used = 0, dropped = 0;
      for (Rep r : seen.values()) {
        String s = cut(r.line, 140) + (r.count > 1 ? times(r.count, r.t1, r.t2) : "");
        if (dropped > 0 || used + s.length() + 1 > budget) {
          dropped++;
          continue;
        }
        used += s.length() + 1;
        rev.add(s);
      }
      List<String> l = new ArrayList<>();
      if (have == 0) l.add("（没有）");
      if (dropped > 0) l.add("（篇幅不够，前面 " + dropped + " 行没放）");
      for (int i = rev.size() - 1; i >= 0; i--) l.add(rev.get(i));
      return l;
    }
  }

  // ---------------------------------------------------------------- 内核错误现场

  /**
   * 内核里有 arch/um/os-Linux/crash.c 起：进程丢了（cohost: lost … err=-1011 这种）或者内核自己要死之前，先把现场写到控制台，
   * 每行开头是 {@code cohost: fault #编号: }，一次十来行，第一行有信号、地址和 pc。后面跟着 {@code cohost: lost pid …}
   * 和 {@code kgslpt: lost pid … / kgslpt: all: …}（开着 GPU 直通时）。{@code kgslpt: hosterr …} 是手机的 GPU 驱动没答应的调用
   * （哪个上下文、谁调的、GPU 访问哪个地址出的错），后面多半跟着界面程序退出。{@code kgslpt: note of pid …} 是虚拟机里的驱动自己说的为什么丢了设备。照抄，不解释。
   * 开了调试选项 rpnote 时，同一种行还说每种渲染通道怎么画的（{@code … rp mode=gmem bins=…}）、字形图那类上传（{@code … up fmt=…}）和
   * 不对齐的写回（{@code … st path=…}）是什么样，不是出错，另外列。
   *
   * <p>手机驱动报的错和虚拟机驱动的说明一次能来几十行，另外算，各有各的名额，不能把丢进程的行挤掉。
   *
   * <p>最早的几次和最后一次给全（最早的是起因，最后的多半是致命的），别的只给第一行。
   */
  static final class Faults {
    static final String FAULT = "cohost: fault #";
    static final int MAX = 9000;
    private static final int FULL = 3, HEADS = 12, OTHERS = 12, LINES = 16, HOSTERRS = 5, NOTES = 3, PASSES = 20, GPU_WIDTH = 420;
    /** 编号 → 它的行（第一次的时间放在第一行前面） */
    private final LinkedHashMap<Integer, List<String>> first = new LinkedHashMap<>();
    private int lastNo;
    private List<String> last = new ArrayList<>();
    private final List<String> heads = new ArrayList<>(), others = new ArrayList<>(), hosterrs = new ArrayList<>(), notes = new ArrayList<>(),
        passes = new ArrayList<>();
    private int count, otherCount, hosterrCount, noteCount, passCount;

    void clear() {
      first.clear();
      last = new ArrayList<>();
      heads.clear();
      others.clear();
      hosterrs.clear();
      notes.clear();
      passes.clear();
      lastNo = count = otherCount = hosterrCount = noteCount = passCount = 0;
    }

    /** 是不是现场报告的行（「最后 N 行」里就不再放一遍）；丢进程和 GPU 的行两边都放 */
    boolean add(String raw, int body, double at) {
      if (raw.startsWith("cohost: lost pid ", body) || raw.startsWith("kgslpt: lost pid ", body)
          || raw.startsWith("kgslpt: all: ", body) || raw.startsWith("cohost: fault: ", body)) {
        otherCount++;
        if (others.size() < OTHERS) others.add(t(at) + " " + cut(raw.substring(body), 500));
        return false;
      }
      if (raw.startsWith("kgslpt: hosterr ", body)) {
        hosterrCount++;
        if (hosterrs.size() < HOSTERRS) hosterrs.add(t(at) + " " + cut(raw.substring(body), GPU_WIDTH));
        return false;
      }
      if (raw.startsWith("kgslpt: note of pid ", body)) {
        if (raw.indexOf(": rp mode=", body) >= 0 || raw.indexOf(": up fmt=", body) >= 0 || raw.indexOf(": st path=", body) >= 0) {
          passCount++;
          if (passes.size() < PASSES) passes.add(t(at) + " " + cut(raw.substring(body), GPU_WIDTH));
          return false;
        }
        noteCount++;
        if (notes.size() < NOTES) notes.add(t(at) + " " + cut(raw.substring(body), GPU_WIDTH));
        return false;
      }
      if (!raw.startsWith(FAULT, body)) return false;
      int i = body + FAULT.length(), no = 0, from = i;
      while (i < raw.length() && i - from < 8 && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') no = no * 10 + raw.charAt(i++) - '0';
      if (i == from || !raw.startsWith(": ", i)) return false;
      String text = cut(raw.substring(i + 2), 700);
      // 几个进程同时报时行会交错：按编号归到一起。报完很久以前的那次又来一行是不会有的
      List<String> l = first.get(no);
      if (l == null && no != lastNo) {
        count++;
        if (first.size() < FULL) {
          first.put(no, l = new ArrayList<>());
        } else {
          if (!last.isEmpty() && heads.size() < HEADS) heads.add(last.get(0));
          last = new ArrayList<>();
        }
        lastNo = no;
      }
      if (l == null) l = last;
      if (l.size() < LINES) l.add((l.isEmpty() ? t(at) + " #" + no + " " : "    ") + text);
      return true;
    }

    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (count + otherCount + hosterrCount + noteCount == 0) return passes(l);
      l.add("现场报告 " + count + " 次" + (count > FULL + 1 ? "，最早 " + FULL + " 次和最后一次给全" : "")
          + (otherCount > others.size() ? "；丢进程 / GPU 的行共 " + otherCount + " 行，只列前 " + others.size() + " 行" : "")
          + (hosterrCount > hosterrs.size() ? "；手机 GPU 驱动没答应的共 " + hosterrCount + " 行，只列前 " + hosterrs.size() + " 行" : "")
          + (noteCount > notes.size() ? "；虚拟机里 GPU 驱动的说明共 " + noteCount + " 行，只列前 " + notes.size() + " 行" : ""));
      l.addAll(others);
      // 最后一次先放：超长时是从后面去的
      l.addAll(last);
      l.addAll(hosterrs);
      l.addAll(notes);
      for (List<String> f : first.values()) l.addAll(f);
      l.addAll(heads);
      return passes(l);
    }

    private List<String> passes(List<String> l) {
      if (passCount > 0) l.add("虚拟机里的 GPU 驱动说它怎么画、怎么传图（不是出错；要看全填调试选项 rpnote）" + (passCount > passes.size() ? "共 " + passCount + " 行，只列前 " + passes.size() + " 行" : "") + "：");
      l.addAll(passes);
      return l;
    }
  }

  // ---------------------------------------------------------------- 一直开不到桌面：同一个服务反复退出

  /**
   * 开到桌面之前，开机少不了的服务一次次自己退出：init 会一直把它拉起来，等多久都到不了桌面。{@link BootVerdict} 和摘要用同一份。
   *
   * <p>次数照 init 自己的规矩（service.cpp）：critical 的服务到桌面之前退出超过 4 次就算没救了，隔多久都算（四分钟以内才算，是到了桌面以后的事），
   * 重启整机。zygote、surfaceflinger 没标 critical，init 不管，会没完没了。所以 {@link #SLOW_N} 次不看隔多久（看门狗等一两分钟才杀一次的也算）；
   * {@link #WINDOW} 秒里就退了 {@link #N} 次的，不用等第五次。开得慢的不会碰上：正常开机它们一次都不退；偶尔退一两次、后来开好了的也不算。
   *
   * <p>只数自己退出的。init 主动杀的（zygote 退出时会连带重启 netd、audioserver；关机）先有一行「Sending SIGKILL to service」（14 写 signal 9），不算；
   * 自己退出的，那一行在后面。media、audioserver 这些反复退出不挡着开机，也不算。
   */
  static final class Loops {
    static final int N = 4, SLOW_N = 5;
    static final double WINDOW = 240;
    private static final int TIMES = 8, KEEP = 3;
    private static final Pattern VITAL =
        Pattern.compile("zygote(?:_secondary)?|surfaceflinger|(?:hw|vnd)?servicemanager|vold|netd|installd|keystore2|vendor\\.(?:hwcomposer|gralloc|graphics)[^']*");
    static final Pattern KILL = Pattern.compile("Sending (?:signal \\d+|SIG[A-Z]+) to service '([^']+)' \\(pid (\\d+)\\)");

    private static final class Deaths {
      final ArrayDeque<Double> at = new ArrayDeque<>();
      int count;
    }

    private final HashMap<String, Deaths> deaths = new HashMap<>();
    /** init 主动杀的：「服务名 pid」 */
    private final HashSet<String> killed = new HashSet<>();
    private String service = "";
    private boolean over, seenInit;
    private final ArrayDeque<String> old = new ArrayDeque<>();

    void newBoot() {
      String l = line();
      if (l != null) {
        old.addLast(l);
        if (old.size() > KEEP) old.removeFirst();
      }
      deaths.clear();
      killed.clear();
      service = "";
      over = seenInit = false;
    }

    /** 到桌面了：以前退过的都不算，之后的不归这里管 */
    void booted() {
      deaths.clear();
      service = "";
      over = true;
    }

    /** 返回 true = 开机少不了的服务刚刚自己退出了一次 */
    boolean add(String raw, int body, double at) {
      if (!raw.startsWith("init: ", body)) {
        if (seenInit && raw.startsWith("Linux version ", body)) newBoot();
        return false;
      }
      seenInit = true;
      if (over) return false;
      int i = body + 6;
      if (raw.startsWith("Service '", i)) {
        Matcher m = Reboots.ENDED.matcher(raw).region(i, raw.length());
        if (!m.lookingAt() || !VITAL.matcher(m.group(1)).matches() || killed.remove(m.group(1) + " " + m.group(2))) return false;
        Deaths d = deaths.get(m.group(1));
        if (d == null) deaths.put(m.group(1), d = new Deaths());
        d.count++;
        d.at.addLast(at);
        if (d.at.size() > TIMES) d.at.removeFirst();
        if (service.isEmpty() && d.at.size() >= N) {
          Double[] t = d.at.toArray(new Double[0]);
          if (d.count >= SLOW_N || at - t[t.length - N] <= WINDOW) service = m.group(1);
        }
        return true;
      }
      if (raw.startsWith("Sending ", i)) {
        Matcher m = KILL.matcher(raw).region(i, raw.length());
        if (m.lookingAt() && VITAL.matcher(m.group(1)).matches()) killed.add(m.group(1) + " " + m.group(2));
      } else if (raw.contains("(sys.boot_completed=1")) booted();
      else if (raw.startsWith("Entering shutdown mode", i) || raw.startsWith("Received sys.powerctl='", i) || raw.startsWith("Got shutdown_command '", i)) over = true;  // 数到这里为止
      return false;
    }

    boolean looping() {
      return !service.isEmpty();
    }

    /** 反复退出的服务，没有是空串 */
    String service() {
      return service;
    }

    int count() {
      return looping() ? deaths.get(service).count : 0;
    }

    private String line() {
      if (!looping()) return null;
      Deaths d = deaths.get(service);
      StringBuilder b = new StringBuilder("到桌面之前，服务 ").append(cut(service, 60)).append(" 自己退出了 ").append(d.count).append(" 次（开机第 ");
      if (d.count > d.at.size()) b.append("…、");
      int n = 0;
      for (double t : d.at) b.append(n++ > 0 ? "、" : "").append(t(t));
      return b.append(" 秒）：每次重新拉起来又退出，等下去到不了桌面").toString();
    }

    List<String> lines() {
      List<String> l = new ArrayList<>();
      String now = line();
      if (now != null) l.add(now);
      for (Iterator<String> it = old.descendingIterator(); it.hasNext(); ) l.add("更早的一次开机：" + it.next());
      return l;
    }
  }

  // ---------------------------------------------------------------- 谁引起的重启

  /**
   * 服务失败让 init 重启整机：带 reboot_on_failure 的服务没有正常退出，或者带 critical 的服务反复退出。说清楚是哪个服务、
   * 怎么结束的、在第几秒、几次、init 记的原因，再给它自己写进内核日志的最后几行。
   *
   * <p>行的写法：安卓 14 起是 {@code init: Service X has 'reboot_on_failure' option and failed}（17 的日志里也是），11 到 13 是
   * {@code init: Service with 'reboot_on_failure' option failed}，没有名字，紧跟在它的「Service 'X' (pid N) …」后面。
   * 14 写 {@code received signal 6}，17 写 {@code received SIGABRT}。
   *
   * <p>开始关机以后不再算：关机时 init 自己杀掉 vold，也会打一行 reboot_on_failure，那是结果，不是原因。
   *
   * <p>服务没能启动只当线索，不说是它引起的：init 只记「Could not start」，不记是不是因为它才重启；它自己也会为别的事重启
   * （/data 挂不上是 reboot,mount_userdata_failed，进恢复模式是 reboot,recovery），而无关的「Could not start」每次开机都有
   * （安卓 17 的 init_dev_config）。
   */
  static final class Reboots {
    static final int MAX = 1800;
    private static final int GROUPS = 3, TIMES = 6, KEEP = 4, MAX_RUNS = 500, WIDTH = 170;
    /** 服务退出的那一行：安卓 14 写 received signal 6，17 写 received SIGABRT，都认。要判断的地方都用它 */
    static final Pattern ENDED = Pattern.compile("Service '([^']+)' \\(pid (\\d+)\\) (?:exited with status (\\d+)|(?:received|killed by) (?:signal )?(\\w+))");
    private static final Pattern STARTED = Pattern.compile("\\.\\.\\. started service '([^']+)' has pid (\\d+)");
    private static final Pattern EXEC = Pattern.compile("SVC_EXEC service '([^']+)' pid (\\d+)");
    private static final Pattern NAMED = Pattern.compile("Service (.+?) has 'reboot_on_failure' option and failed");
    private static final Pattern CRITICAL = Pattern.compile("critical process '([^']+)' exited");
    private static final Pattern NO_START = Pattern.compile("(?:Command '(?:exec_)?start ([^' ]+)'|Could not start service '([^']+)').*");
    private static final Pattern PROGRAM = Pattern.compile("cohost: pid (\\d+) \\((.+)\\) runs co-hosted");
    /** init 正等着某个服务时，这些开头的行一定不是那个服务写的 */
    private static final HashSet<String> OTHERS = new HashSet<>(java.util.Arrays.asList("init", "libprocessgroup", "cohost", "cohost_exec_flush", "vinit",
        "KernelSU", "KP", "ueventd", "audit", "SELinux", "selinux", "servicemanager", "hwservicemanager", "logd", "kgslpt", "printk", "binder", "vmnet"));

    /** 服务的一次运行 */
    private static final class Run {
      final String name;
      String pid;
      /** 看到了它启动：没看到的话，不能说它什么都没写 */
      boolean tracked = true;
      /** 开头的名字对得上的行；init 等着它的那段时间里别的行（可能是它的，说不准） */
      final ArrayDeque<String> own = new ArrayDeque<>(), near = new ArrayDeque<>();

      Run(String name) {
        this.name = name;
      }
    }

    /** 同一个服务、同一种结局、同一个原因的几次 */
    private static final class Group {
      String name, how, reason, detail;
      final List<Double> at = new ArrayList<>();
      int count, lastBoot;
      /** name 只是重启前刚好没能启动的服务，不一定有关 */
      boolean unsure;
      /** 日志里明说是服务失败（不是 init 自己要重启）；是反复退出的 critical 服务 */
      boolean blamed, critical;
      Run run;
    }

    private final LinkedHashMap<String, Group> groups = new LinkedHashMap<>();
    /** 正在跑的服务，按服务名、按 pid；行开头的名字（服务名、程序名）→ 服务 */
    private final HashMap<String, Run> runs = new HashMap<>(), pids = new HashMap<>(), tags = new HashMap<>();
    private Run waiting;
    /** 最后结束的服务 */
    private Run ended;
    private String endedHow;
    private double endedAt;
    private String noStart, noStartLine;
    private double noStartAt = Double.NaN;
    /** 这次开机里的那一次；还没定原因 */
    private Group now;
    private double nowAt;
    private int boot;
    private boolean down, seenInit, holes;
    /** 这次开机 init 说的重启原因，和写 sys.powerctl 要求重启 / 关机的程序（不是 init 自己要的）；没有是 null */
    private String said, asker;

    void newBoot() {
      commit();
      forget();
      waiting = ended = null;
      noStart = noStartLine = null;
      noStartAt = Double.NaN;
      said = asker = null;
      down = seenInit = holes = false;
      boot++;
    }

    private void forget() {
      runs.clear();
      pids.clear();
      tags.clear();
    }

    private Run start(String name, String pid) {
      Run r = runs.get(name);
      if (r == null || pid == null) {
        if (runs.size() >= MAX_RUNS) forget();
        r = new Run(name);
        runs.put(name, r);
        tags.put(name, r);
      }
      if (pid != null) pids.put(r.pid = pid, r);
      return r;
    }

    /** 中间有一段没读：接着的可能是关机的后半截 */
    void skip() {
      newBoot();
      holes = true;
    }

    private void commit() {
      Group g = now;
      now = null;
      if (g == null || holes && g.reason == null) return;
      Group o = groups.remove(g.name + "|" + g.how + "|" + g.reason);
      if (o != null) {
        g.at.addAll(0, o.at);
        g.count = o.count;
      }
      g.count++;
      g.at.add(nowAt);
      if (g.at.size() > TIMES) g.at.remove(0);
      g.lastBoot = boot;
      groups.put(g.name + "|" + g.how + "|" + g.reason, g);  // 最近的排最后
    }

    private void blame(String name, boolean critical, double at) {
      if (down || now != null) return;
      Group g = new Group();
      g.blamed = true;
      g.critical = critical;
      boolean same = ended != null && (name == null || name.equals(ended.name));
      g.name = name != null ? name : same ? ended.name : null;
      if (critical) g.how = "它反复退出，最后一次" + (same ? endedHow : "怎么结束的没看到");
      else g.how = same ? "它" + endedHow : "它怎么结束的没看到";
      g.run = same ? ended : null;
      now = g;
      nowAt = same ? endedAt : at;
    }

    // 下面四个给 BootVerdict 用：开机时一行行喂，问的都是现在这一次开机

    /** 有服务失败让 init 重启 */
    boolean blamed() {
      return now != null && now.blamed;
    }

    boolean critical() {
      return now != null && now.critical;
    }

    /** 那个服务的名字；没看到是空串 */
    String service() {
      return blamed() && now.name != null ? now.name : "";
    }

    String said() {
      return said == null ? "" : said;
    }

    String asker() {
      return asker;
    }

    private void reason(String r) {
      if (said == null && !r.isEmpty()) said = cut(r, 100);
      if (now != null && now.reason == null && !r.isEmpty()) now.reason = cut(r, 100);
    }

    private static String signal(String s) {
      switch (s) {
        case "6": case "SIGABRT": return "被信号 SIGABRT 结束（程序自己发现出错，中止了）";
        case "11": case "SIGSEGV": return "被信号 SIGSEGV 结束（段错误，访问了不该访问的内存）";
        case "7": case "SIGBUS": return "被信号 SIGBUS 结束（总线错误）";
        case "4": case "SIGILL": return "被信号 SIGILL 结束（非法指令）";
        case "5": case "SIGTRAP": return "被信号 SIGTRAP 结束";
        case "31": case "SIGSYS": return "被信号 SIGSYS 结束（用了不许用的系统调用）";
        case "9": case "SIGKILL": return "被信号 SIGKILL 结束（别人杀的）";
        case "15": case "SIGTERM": return "被信号 SIGTERM 结束（别人让它退出）";
        default: return "被信号 " + s + " 结束";
      }
    }

    private static void keep(ArrayDeque<String> q, String s) {
      q.addLast(cut(s, WIDTH));
      if (q.size() > KEEP) q.removeFirst();
    }

    void add(String raw, int body, double at) {
      if (raw.startsWith("init: ", body)) {
        seenInit = true;
        init(raw, body + 6, at);
        return;
      }
      if (raw.startsWith("Linux version ", body)) {
        if (seenInit) newBoot();
        return;
      }
      if (raw.startsWith("reboot: ", body)) {
        int c = raw.indexOf("with command '", body);
        if (c > 0 && raw.endsWith("'")) reason(raw.substring(c + 14, raw.length() - 1));
        down = true;
        return;
      }
      if (runs.isEmpty() || down) return;
      if (raw.startsWith("cohost: pid ", body)) {
        Matcher m = PROGRAM.matcher(raw);
        if (m.find()) {
          Run r = pids.get(m.group(1));
          if (r != null) tags.put(m.group(2), r);
        }
        return;
      }
      int from = body;
      if (raw.startsWith("<", from) && from + 2 < raw.length() && raw.charAt(from + 2) == '>') from += 3;
      int c = raw.indexOf(": ", from);
      String tag = c > from && c - from <= 60 ? raw.substring(from, c) : "";
      Run r = tag.isEmpty() ? null : tags.get(tag);
      if (r == null && tag.length() > 15) r = tags.get(tag.substring(0, 15));  // 内核里的程序名最多 15 个字
      if (r != null) keep(r.own, raw.substring(from));
      else if (waiting != null && raw.length() - from >= 8 && !OTHERS.contains(tag)) keep(waiting.near, raw.substring(from));
    }

    private void init(String raw, int i, double at) {
      Matcher m;
      if (raw.startsWith("starting service '", i)) {
        int e = raw.indexOf('\'', i + 18);
        if (e > 0) start(raw.substring(i + 18, e), null);
      } else if (raw.startsWith("... started service '", i)) {  // 安卓 14 起才有这一行
        m = STARTED.matcher(raw).region(i, raw.length());
        if (m.lookingAt()) start(m.group(1), m.group(2));
      } else if (raw.startsWith("SVC_EXEC service '", i)) {
        m = EXEC.matcher(raw).region(i, raw.length());
        if (m.lookingAt()) waiting = start(m.group(1), m.group(2));
      } else if (raw.startsWith("Service ", i)) {
        m = ENDED.matcher(raw).region(i, raw.length());
        if (m.lookingAt()) {
          Run r = runs.remove(m.group(1));
          if (r == null) {
            r = new Run(m.group(1));
            r.tracked = false;
          }
          pids.remove(m.group(2));
          if (r == waiting) waiting = null;
          for (Iterator<Run> it = tags.values().iterator(); it.hasNext(); ) if (it.next() == r) it.remove();
          ended = r;
          endedAt = at;
          endedHow = m.group(3) != null ? "退出了，退出码 " + m.group(3) : signal(m.group(4));
        } else if (raw.startsWith("Service with 'reboot_on_failure' option failed", i)) {
          blame(null, false, at);
        } else {
          m = NAMED.matcher(raw).region(i, raw.length());
          if (m.lookingAt()) blame(m.group(1), false, at);
        }
      } else if (raw.startsWith("critical process '", i)) {
        m = CRITICAL.matcher(raw).region(i, raw.length());
        if (m.lookingAt()) blame(m.group(1), true, at);
      } else if (raw.startsWith("Command '", i) || raw.startsWith("Could not start service '", i)) {
        if (raw.indexOf("Could not start", i) < 0) return;
        m = NO_START.matcher(raw).region(i, raw.length());
        if (!m.lookingAt()) return;
        noStart = m.group(1) != null ? m.group(1) : m.group(2);
        noStartLine = cut(raw.substring(i), 240);
        noStartAt = at;
      } else if (raw.startsWith("Received sys.powerctl='", i)) {
        int e = raw.indexOf('\'', i + 23);
        if (e < 0 || !raw.startsWith("reboot", i + 23) && !raw.startsWith("shutdown", i + 23)) return;
        if (!down && now == null) {
          int a = raw.indexOf('(', e), b = raw.lastIndexOf(')');
          asker = a > 0 && b > a ? raw.substring(a + 1, b) : "";
        }
        reason(raw.substring(i + 23, e));
        down = true;
      } else if (raw.startsWith("Got shutdown_command '", i)) {
        int e = raw.indexOf('\'', i + 22);
        String why = e > 0 ? raw.substring(i + 22, e) : "";
        // init 自己要重启，又没说哪个服务失败：带 reboot_on_failure 的服务没能启动时是这样（service.cpp 的 ExecStart / Start），
        // 为别的事重启时也是这样，分不出来
        if (now == null && !down && !holes && why.startsWith("reboot")) {
          now = new Group();
          nowAt = at;
          if (at - noStartAt <= 1) {
            now.name = noStart;
            now.unsure = true;
            now.how = "它没能启动";
            now.detail = noStartLine;
          }
        }
        reason(why);
        down = true;
      } else if (raw.startsWith("Reboot start, reason: ", i)) {
        int e = raw.indexOf(", reboot", i + 22);
        reason(raw.substring(i + 22, e > 0 ? e : raw.length()));
        down = true;
      } else if (raw.startsWith("Entering shutdown mode", i)) {
        down = true;
      } else if (raw.startsWith("Leaving shutdown mode", i)) {
        down = false;
      }
    }

    /** 最近一次让 init 重启的服务；没有（没看到名字，或者不能肯定是它）是 null */
    String culprit() {
      commit();
      String n = null;
      for (Group g : groups.values()) n = g.unsure ? null : g.name;
      return n;
    }

    List<String> lines(boolean partial) {
      commit();
      List<String> l = new ArrayList<>();
      List<Group> gs = new ArrayList<>(groups.values());
      Collections.reverse(gs);
      for (int i = 0; i < gs.size() && i < GROUPS; i++) {
        Group g = gs.get(i);
        StringBuilder b = new StringBuilder();
        String verb = g.reason != null && g.reason.startsWith("shutdown") ? "关机" : "重启";
        boolean sure = g.name != null && !g.unsure;
        b.append(sure ? "服务 " + cut(g.name, 80) + " 失败，让虚拟机" : "init 自己让虚拟机").append(verb).append("了 ").append(g.count).append(" 次");
        b.append(g.count > 1 ? "（各次开机的第 " : "（开机第 ");
        if (g.count > g.at.size()) b.append("…、");
        for (int k = 0; k < g.at.size(); k++) b.append(k > 0 ? "、" : "").append(t(g.at.get(k)));
        b.append(" 秒）：").append(sure ? g.how : "没看到是哪个服务");
        if (g.unsure) b.append("；重启前 1 秒内服务 ").append(cut(g.name, 80)).append(" 没能启动，可能有关，不一定");
        b.append(g.reason != null ? "；init 记的原因是 " + g.reason : "；没看到 init 记的原因");
        if (g.lastBoot < boot && i == 0) b.append("。最后一次开机里没再出现");
        l.add(b.toString());
        if (g.detail != null) l.add("  " + g.detail);
        if (g.run == null || i > 0) continue;
        if (!g.run.own.isEmpty()) {
          l.add("  它在内核日志里写的最后几行：");
          for (String s : g.run.own) l.add("    " + s);
        } else if (!g.run.near.isEmpty()) {
          l.add("  init 等它的那段时间里内核日志的最后几行（多半是它写的，不一定）：");
          for (String s : g.run.near) l.add("    " + s);
        } else if (g.run.tracked) {
          l.add("  没看到它往内核日志里写东西；为什么失败要看" + (g.how.contains("信号") ? "它的崩溃记录（「原生崩溃」一节，或者虚拟机里的 /data/tombstones）" : "安卓的 logcat"));
        }
      }
      if (gs.size() > GROUPS) l.add("（还有 " + (gs.size() - GROUPS) + " 种更早的没列）");
      if (partial && !l.isEmpty()) l.add("（日志中间有一段没看，实际次数可能更多）");
      return l;
    }
  }

  // ---------------------------------------------------------------- 关机

  /**
   * 关机时 /data 卸掉没有。安卓的 init（AOSP init/reboot.cpp）每 0.1 秒试一次，到时限（从关机算起 6 秒）还不行就跑 lsof、列挂载，
   * 发 SIGKILL 杀掉全部进程，不等它们退完就再试一次，还不行就再跑一遍 lsof，然后照样关机。
   *
   * <p>没看到进程，不等于是内核占着，有两个原因：
   * <ul>
   * <li>第二遍 lsof 时，进程可能是在最后那次尝试之后才退完的；
   * <li>init 只把 lsof 输出的头 4 KB 和末 4 KB 写进日志（logwrap 的 abbreviated），各四十来行，中间换成一行「...」。
   * 一个进程就有三十行以上，所以平常只看得到 1 号进程和 lsof 自己，真占着 /data 的多半在丢掉的那段里。
   * </ul>
   *
   * <p>跑 lsof、列挂载只有调试版（userdebug / eng）的 init 才有，SELinux 是强制模式时又只列挂载、不跑 lsof。安卓 14 的官方镜像有；
   * App 里能下载的安卓 16、17 GSI 是正式版（user），没有这一步，看不出是谁占着。
   *
   * <p>占着 /data 的还可能是 APEX：解压过的、更新过的 APEX 文件在 /data/apex 里，用循环设备挂在 /apex 下，有进程还用着里面的库
   * 就卸不掉。安卓 14 的 apexd 这时报「Failed to unmount」，挂载留着。17 的 apexd 直接摘掉（MNT_DETACH），不报错也不留在挂载表里；
   * 要是有带这种 apexd 的调试版，lsof 里会是没有 /apex 开头的路径（/lib64/libart.so），这种也认，但没有真的见过。
   * 这些是反汇编 init、liblogwrap 和两个版本的 apexd 看的。
   *
   * <p>「Still running: N」不收：init 给每个等过的服务都打一行，已经退出的也打。
   */
  static final class Shut {
    static final int MAX = 3400;
    private static final int PROCS = 8, PATHS = 3, MOUNTS = 6, FAILS = 4, APEXES = 500;
    private static final Pattern LSOF = Pattern.compile("lsof: (.+?)\\s+(\\d+)\\s+\\S+\\s+(\\S+)\\s.*?\\s(/(?:data|apex|lib64|lib|javalib)(?:/.*)?)");
    /** apexd 说的「哪个挂载点的文件在哪」：开机时 Successfully mounted，关机时 Found / Unmounting */
    private static final Pattern BACKED = Pattern.compile("(?:package (/\\S+) on (/apex/\\S+)|Found \"(/apex/[^\"]+)\" backed by file (/\\S+)|Unmounting (/\\S+) mounted on (/apex/\\S+))");

    /** 一次 lsof（连同后面列的挂载）里和 /data 有关的 */
    private static final class Dump {
      final LinkedHashMap<String, List<String>> procs = new LinkedHashMap<>(), apexProcs = new LinkedHashMap<>();
      final List<String> mounts = new ArrayList<>();
      /** 还挂着的 APEX（名字，不带版本）→ 文件在 /data 里没有，null = 不知道 */
      final LinkedHashMap<String, Boolean> apexes = new LinkedHashMap<>();
      int rows, mountCount;
      /** 跑了 lsof（没跑的话只有挂载）；中间的行没进日志；下一行是末 4 KB 的第一行 */
      boolean lsof, cut, torn;

      /** lsof 从头到尾都看到了：只有这时「没看到进程」才算数 */
      boolean complete() {
        return lsof && rows > 0 && !cut;
      }

      /** 看到了可能占着 /data 的东西 */
      boolean any() {
        if (!procs.isEmpty() || !apexProcs.isEmpty() || mountCount > 0) return true;
        for (Boolean b : apexes.values()) if (b == null || b) return true;
        return false;
      }
    }

    private int fails, failsAfterKill, apexFailCount;
    private double t1, t2;
    private String why, time;
    /** listing：正在列谁占着，后面的挂载属于 last */
    private boolean on, killed, done, synced, recovered, listing;
    private Dump first, last;
    private final List<String> apexFails = new ArrayList<>();
    /** APEX 名字 → 文件在不在 /data 里 */
    private final HashMap<String, Boolean> backed = new HashMap<>();

    /** 又开了一次机：上一次是怎么关的留着（重启时最想看的就是它），开机时有没有重放日志重新看 */
    void newBoot() {
      recovered = on = false;
      backed.clear();
    }

    private void clear() {
      fails = failsAfterKill = apexFailCount = 0;
      why = time = null;
      killed = done = synced = listing = false;
      first = last = null;
      apexFails.clear();
      on = true;
    }

    /** /apex/com.android.art@341/lib64/x → com.android.art；不是 APEX 是 null */
    private static String apexOf(String path) {
      if (!path.startsWith("/apex/")) return null;
      int e = 6;
      while (e < path.length() && path.charAt(e) != '/' && path.charAt(e) != '@') e++;
      return e > 6 ? path.substring(6, e) : null;
    }

    /** 文件在不在 /data 里，null = 不知道。com.android.runtime 不能更新、也不压缩，总在系统分区里（每个进程都用着它的 libc） */
    private Boolean inData(String apex) {
      Boolean b = backed.get(apex);
      return b == null && apex.equals("com.android.runtime") ? Boolean.FALSE : b;
    }

    private void apexd(String raw, int body) {
      int f = raw.indexOf("Failed to unmount ", body);
      if (f < 0) f = raw.indexOf("Could not unmount ", body);
      if (f >= 0) {
        if (on && apexFailCount++ < FAILS) apexFails.add(cut(raw.substring(f), 200));
        return;
      }
      if (backed.size() >= APEXES || raw.indexOf("/apex/", body) < 0) return;
      Matcher m = BACKED.matcher(raw);
      if (!m.find(body)) return;
      String file = m.group(1) != null ? m.group(1) : m.group(4) != null ? m.group(4) : m.group(5);
      String at = m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(6), n = apexOf(at);
      if (n == null) return;
      boolean data = file.startsWith("/data/");
      if (data || !Boolean.TRUE.equals(backed.get(n))) backed.put(n, data);
    }

    private void lsof(String raw, int body) {
      if (last == null) return;
      if (raw.startsWith("...", body + 6) && raw.trim().length() == body + 9) {
        last.cut = last.torn = true;
        return;
      }
      last.rows++;
      if (last.torn) {  // 末 4 KB 是按字节截的，头一行缺了前面，进程名和号都可能不对
        last.torn = false;
        return;
      }
      Matcher m = LSOF.matcher(raw).region(body, raw.length());
      if (!m.matches()) return;
      String path = m.group(4), row = m.group(3) + " " + path;
      boolean data = path.startsWith("/data");
      if (!data) {
        if (m.group(1).equals("lsof")) return;
        String n = apexOf(path);
        if (n != null ? Boolean.FALSE.equals(inData(n)) : path.contains("/bionic/")) return;  // 摘掉的 com.android.runtime：/lib64/bionic/libc.so
        if (n == null) row += "（挂载点已经摘掉）";
      }
      (data ? last.procs : last.apexProcs).computeIfAbsent(m.group(1) + " " + m.group(2), k -> new ArrayList<>()).add(row);
    }

    private void list(boolean lsof) {
      last = new Dump();
      last.lsof = lsof;
      if (first == null) first = last;
      listing = true;
    }

    private void mount(String raw, int i) {
      if (!listing) list(false);
      int o = raw.indexOf(" opts ", i), c = raw.indexOf(":/", i);
      if (c < 0 || o < c) return;
      String dev = raw.substring(i, c), dir = raw.substring(c + 1, o), n = apexOf(dir);
      if (n != null) {
        if (dev.startsWith("/dev/block/")) last.apexes.put(n, inData(n));
      } else if (dir.startsWith("/data/") || dev.startsWith("/data/") || dev.startsWith("/dev/block/loop")) {
        if (last.mountCount++ < MOUNTS) last.mounts.add(cut(dir, 100) + "（" + cut(dev, 60) + "）");
      }
    }

    /** 是不是 lsof / 列挂载的行：成百上千行，不进「最后 N 行」 */
    boolean add(String raw, int body, double at) {
      if (raw.startsWith("lsof: ", body)) {
        lsof(raw, body);
        return true;
      }
      if (raw.startsWith("apexd", body)) {
        apexd(raw, body);
        return false;
      }
      if (raw.startsWith("EXT4-fs (ubd", body)) {
        if (raw.endsWith("): recovery complete")) recovered = true;
        return false;
      }
      if (!raw.startsWith("init: ", body)) return false;
      int i = body + 6;
      if (raw.startsWith("Reboot start, reason: ", i)) {
        clear();
      } else if (raw.startsWith("Cannot umount ", i) && raw.contains(":/data opts ")) {
        if (fails++ == 0) t1 = at;
        t2 = at;
        if (killed) failsAfterKill++;
        listing = false;
        why = cut(raw.substring(raw.lastIndexOf(": ") + 2), 80);
      } else if (raw.startsWith("Umounted ", i) && raw.contains(":/data opts ")) {
        done = true;
      } else if (raw.startsWith("Run lsof", i)) {
        list(true);
      } else if (raw.startsWith("umount timeout, last resort, kill all", i)) {
        killed = true;
        listing = false;
      } else if (raw.startsWith("sync() after umount took", i)) {
        synced = true;
      } else if (raw.startsWith("powerctl_shutdown_time_ms:", i)) {
        time = cut(raw.substring(raw.indexOf(':', i) + 1), 40);
      } else if (raw.startsWith("mount entry ", i)) {
        mount(raw, i + 12);
        return true;
      }
      return false;
    }

    private static void procs(List<String> l, Map<String, List<String>> procs) {
      int n = 0;
      for (Map.Entry<String, List<String>> e : procs.entrySet()) {
        if (n++ >= PROCS) break;
        StringBuilder b = new StringBuilder("    " + e.getKey() + "：");
        List<String> p = e.getValue();
        for (int i = 0; i < p.size() && i < PATHS; i++) b.append(i > 0 ? "；" : "").append(cut(p.get(i), 90));
        if (p.size() > PATHS) b.append("；共 ").append(p.size()).append(" 个");
        l.add(b.toString());
      }
    }

    private static void holders(List<String> l, String when, Dump d) {
      String least = d.cut ? "至少有 " : "有 ", part = "init 只记 lsof 输出的头尾各 4 KB，中间的没进日志";
      if (!d.lsof) {
        l.add(when + "：init 只列了挂载，没跑 lsof（SELinux 是强制模式时不跑），不知道是哪个进程");
      } else if (d.rows == 0) {
        l.add(when + "：lsof 没有输出（没跑起来，或者什么都没看到）");
      } else if (d.procs.isEmpty() && d.cut) {
        l.add(when + "：记下来的行里没有进程开着 /data 里的文件，但这不说明没有（" + part + "）");
      } else if (d.procs.isEmpty()) {
        l.add(when + "：没看到有进程开着 /data 里的文件");
      } else {
        l.add(when + "，开着 /data 里文件的进程" + least + d.procs.size() + " 个" + (d.cut ? "（" + part + "）：" : "："));
        procs(l, d.procs);
      }
      if (!d.apexProcs.isEmpty()) {
        l.add("  " + when + "，还用着 APEX 里文件的进程" + least + d.apexProcs.size() + " 个（APEX 的文件在 /data/apex 里的话，也会占住 /data）：");
        procs(l, d.apexProcs);
      }
      if (d.mountCount > 0) l.add("    可能连着 /data 的挂载还有 " + d.mountCount + " 个：" + String.join("；", d.mounts));
      List<String> data = new ArrayList<>(), maybe = new ArrayList<>();
      for (Map.Entry<String, Boolean> e : d.apexes.entrySet()) {
        if (e.getValue() == null) maybe.add(e.getKey());
        else if (e.getValue()) data.add(e.getKey());
      }
      if (!data.isEmpty()) l.add("    还挂着的 APEX 有 " + data.size() + " 个，文件在 /data/apex 里，会占住 /data：" + names(data));
      if (!maybe.isEmpty()) l.add("    还挂着的 APEX 有 " + maybe.size() + " 个，文件可能在 /data/apex 里（那样就会占住 /data）：" + names(maybe));
    }

    private static String names(List<String> l) {
      return cut(String.join("、", l.subList(0, Math.min(MOUNTS, l.size()))), 300) + (l.size() > MOUNTS ? "……" : "");
    }

    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (fails > 0) {
        l.add("/data " + (done ? "后来才卸掉" : "没有卸掉") + "：" + t(t1) + "–" + t(t2) + " 秒试了 " + fails + " 次不行（" + why + "）"
            + (!killed ? "" : done ? "，杀掉全部进程以后卸掉了" : "，其中 " + failsAfterKill + " 次是杀掉全部进程以后")
            + (synced ? "。卸载前后各 sync 过一次" : ""));
        if (first != null) holders(l, "杀掉全部进程以前", first);
        else if (killed) l.add("不知道是谁占着：这个系统的 init 不列（调试版安卓才有这一步，正式版没有）");
        else if (!done) l.add("不知道是谁占着：日志里没看到 init 走到列出来的那一步");
        if (last != first) {
          holders(l, "杀掉全部进程以后", last);
          if (last.any()) {
            // 上面已经写了是谁
          } else if (first.any() || apexFailCount > 0) {
            l.add("    杀掉以后只马上试了一次，那时进程可能还没退完，不能说明是内核占着；先看上面杀掉以前的" + (apexFailCount > 0 ? "，还有下面 apexd 没卸掉的" : ""));
          } else if (first.complete() && last.complete()) {
            l.add("    两次都没看到进程，也没看到别的挂载：有可能是内核里拿着（模块、循环设备），只是猜测");
          }
        }
        if (apexFailCount > 0) {
          l.add("apexd 没卸掉的 APEX，" + apexFailCount + " 行（文件在 /data/apex 里的会占住 /data）：");
          for (String s : apexFails) l.add("    " + s);
        }
      } else if (done) {
        l.add("/data 正常卸掉了");
      }
      if (time != null) l.add("init 报的用时和结果（毫秒:结果，0 = 卸掉，2 = 到时限没卸掉）：" + time);
      if (recovered) l.add("这次开机重放了 /data 的日志：上次没有正常卸掉（卸不掉，或者是强制停止）");
      return l;
    }
  }

  // ---------------------------------------------------------------- 开机慢在哪

  static final String SLOW_TITLE = "==开机慢在哪==";

  /**
   * 一加系统的 init 自己把 my_* 叠到 product 上（libfs_mgr）。没叠上的话，厂商的应用、库、资源包都看不到，得一眼看出来。
   * 只说最后一次开机的；没有挂载清单的（不是厂商系统）不说。
   */
  static final class Stacked {
    /** 这五处一定有；别的看包里有没有，没有时 init 自己会说 */
    private static final String[] ALWAYS = {"/product/app", "/product/priv-app", "/product/lib64", "/product/lib", "/product/overlay"};
    private static final String INIT = "__mount(source=overlay", OURS = "vinit: rom ok overlay ";
    private static final int MAX = 40;
    private boolean on;
    private final java.util.Set<String> init = new java.util.LinkedHashSet<>(), ours = new java.util.LinkedHashSet<>(), bad = new java.util.LinkedHashSet<>();

    void add(String raw, int body) {
      if (raw.startsWith("vinit: rom plan ", body)) {
        on = true;
        init.clear();
        ours.clear();
        bad.clear();
      }
      if (raw.startsWith("vinit: rom layout standard", body)) on = false;  // 不是一加的布局：没有 my_*，没有这一说。这一行在 rom plan 后面
      if (!on || init.size() + ours.size() + bad.size() >= MAX) return;
      int at = raw.indexOf(INIT, body), to = raw.indexOf(",target=", at), end = raw.indexOf(',', to + 1), ret = raw.lastIndexOf(")=");
      if (raw.startsWith(OURS, body)) {
        String[] w = raw.substring(body + OURS.length()).split(" ");
        if (w.length > 1 && w[1].matches("\\d+")) ours.add(w[0]);  // 「3 层」；没挂的写的是原因
      } else if (raw.startsWith("vinit: rom warn overlay ", body)) {
        bad.add(raw.substring(body + 24).split(" ")[0] + "（vinit）");
      } else if (at >= 0 && to > 0 && end > 0 && ret > end) {
        String dir = raw.substring(to + 8, end).replaceAll("/$", "");
        if (raw.startsWith(")=0", ret)) init.add(dir);
        else bad.add(dir + "（" + cut(raw.substring(ret + 2), 40) + "）");
      }
    }

    String line() {
      if (!on) return null;
      List<String> no = new ArrayList<>();
      for (String s : ALWAYS) if (!init.contains(s) && !ours.contains(s)) no.add(s);
      return cut("厂商叠加：" + (init.isEmpty() ? "没看到它自己的 init 叠" : "它自己的 init 叠上 " + init.size() + " 处 " + String.join("、", init))
          + (ours.isEmpty() ? "" : "；vinit 叠上 " + String.join("、", ours)) + (bad.isEmpty() ? "" : "；出错 " + String.join("、", bad))
          + (no.isEmpty() ? "" : "；没看到叠 " + String.join("、", no) + "，init 起来了还这样的话，那里的厂商应用、库或资源会缺"), 600);
    }
  }

  /** 厂商系统里没有、开机时补上的硬件服务管理器，和停掉的用不了的服务（android/vinit/rom.h 的 rom_lack()）。只说最后一次开机的，没有这回事不说 */
  static final class Lacked {
    private static final String HIDL = "vinit: rom ok hidl ", NO = "vinit: rom warn hidl ", SVC = "vinit: rom ok svc ", DIED = "init: Service 'hwservicemanager' (pid ";
    /** 它读系统清单没读成，自己打的。读成了的那句级别低，日志里没有 */
    private static final String SELF = "E/hwservicemanager(", UNREAD = "getFrameworkHalManifest: status from fetching VINTF information: ";
    private boolean got, unread;
    private String no;
    private int died;
    private final java.util.Set<String> off = new java.util.LinkedHashSet<>();

    void add(String raw, int body) {
      if (raw.startsWith("vinit: rom plan ", body)) {
        got = unread = false;
        no = null;
        died = 0;
        off.clear();
      } else if (raw.startsWith(HIDL, body)) got = true;
      else if (raw.startsWith(NO, body)) no = raw.substring(body + NO.length()).trim();
      else if (raw.startsWith(SVC, body) && off.size() < 20) off.add(raw.substring(body + SVC.length()).split(" ")[0]);
      else if (raw.startsWith(DIED, body)) died += raw.contains("received SIGTERM") ? 0 : 1;  // 关机时 init 停的不算
      else if (raw.startsWith(SELF, body) && raw.contains(UNREAD)) unread = true;
    }

    String line() {
      List<String> l = new ArrayList<>();
      if (got) l.add("系统里没有硬件服务管理器，开机时用安卓 14 原版的补上了" + (died > 0 ? "，但它自己退出过 " + died + " 次" : "")
          + (unread ? (died > 0 ? "，也" : "，但它") + "没读成系统清单，Wi-Fi、声音的服务会崩" : ""));
      if (no != null) l.add("系统里没有硬件服务管理器，" + (got ? "补上了但不齐" : "也没补上，多半到不了桌面") + "：" + no);
      if (!off.isEmpty()) l.add("停掉了一起来就崩的厂商服务 " + String.join("、", off) + "，它们要的处理器指令这部手机没有");
      return l.isEmpty() ? null : cut("系统缺的：" + String.join("；", l), 600);
    }
  }

  /** 进程扫描写进日志时每一行的开头（时间后面），见 {@link #scanLog} */
  static final String SCAN = "宿主扫描：";
  /** {@link PhoneMem} 每分钟写的一行的开头（时间后面）：App 没了以后，看得出是不是内存不够 */
  static final String MEM = "手机内存：";
  /** 上面那种行里，虚拟机主进程这一段的读盘缺页：「读盘缺页 58969 次（60 秒，每秒 983）」 */
  static final String FAULTS = "读盘缺页 ";
  /** {@link MemFlow} 每 20 秒写的一行的开头（时间后面）：虚拟机的内存都是什么、还了多少。不能以 {@link #MEM} 开头 */
  static final String FLOW = "内存账：";
  /** {@link MemCap} 每 10 秒（后来 20 秒、一分钟）写的一行的开头：虚拟机给了多少、合计多少、压了还了多少、手机最低到多少，都是开机以来的，所以只留最后一行 */
  static final String CAP = "内存收放：";
  /** {@link MemWeigh} 量了一次整个 App：只留最后一行 */
  static final String WEIGH = "整个 App 量了一次：";
  /** 手机的清理说 App 占得太多、马上要关（{@link PhoneWarn}） */
  static final String WARN = "手机的清理：";
  /** {@link MemGive} 记的一行的开头。放在这里：tools 里的测试单独编 LogDigest，不能带上整个 App */
  static final String GIVE = "内存归还：";
  /** 上面那种行里的两种：开机后第一眼看到的数、该还没还的原因。各留最后一条，不挤掉真的归还 */
  static final String LOOK = GIVE + "第一眼，", MISS = GIVE + "该还没还，";
  /** 上面那种行里，系统提醒收内存（onTrimMemory）的以它开头；级别只是「界面看不见了」的带着 {@link #HIDDEN} */
  static final String TRIM = "系统提醒", HIDDEN = "界面看不见了，不是内存不够";
  /** 手机发给所有应用的「整体内存很紧」（onLowMemory）：来得密，只留最后一次和次数，别挤掉真说我们的 */
  static final String LOW = TRIM + "整体内存很紧（onLowMemory";
  /** {@link HostWatch} 记的 App 到前台、退到后台 */
  private static final String FRONT = "App 前后台：", TO_FRONT = "到前台";

  static String frontLog(double at, boolean yes) {
    return String.format(Locale.ROOT, "[%6.1f] %s%s", at, FRONT, yes ? TO_FRONT : "退到后台");
  }

  /** 开完机超过这么多秒算慢 */
  static final double SLOW_SEC = 90;
  /**
   * 「开机慢在哪」最多 / 最少给多少字：内核有采样时多给一点（一次报告一千多字，最多 10 行、每行 400 字）。
   * 有这一节时摘要总长多放一点（宿主进程的扫描本来在「宿主状态」里），真超了由 {@link #fit} 去掉「最后 N 行」的旧行。
   */
  static final int SLOW_BUDGET = 9000, SLOW_BUDGET_PLAIN = 6000, SLOW_MIN = 3400;
  private static final int SLOW_EXTRA = 2500;

  /** 手机内存那几行：开头一行、可用最少的一行、最后几行、最近几次系统提醒和归还。中途重启过的只说最后一次开机 */
  static final class Mem {
    static final int MAX = 1500, LAST = 3, TRIMS = 3, GIVES = 2, FLOWS = 9, FLOW_LAST = 3, FLOW_EACH = 260, CAP_EACH = 520, WEIGH_EACH = 180, WARNS = 3;
    private static final Pattern FREE = Pattern.compile("可用 (\\d+) MB"), FLT = Pattern.compile(FAULTS + "(\\d{1,12}) 次（(\\d{1,6}) 秒");
    private String first, low, hidden, look, miss, tight, fault, cap, weigh;
    private final ArrayDeque<String> warns = new ArrayDeque<>();
    /** 读盘缺页最密的那一段，每秒几次 */
    private double rate;
    private long lowMb;
    private int n, tights;
    private double lastTs;
    /** 新一次开机的头一行已经来了，虚拟机自己的行还没到 */
    private boolean ahead;
    private final ArrayDeque<String> last = new ArrayDeque<>(), trims = new ArrayDeque<>(), gives = new ArrayDeque<>();
    /** 头 FLOWS 行和最后几行：开机那几分钟最要紧 */
    private final List<String> flows = new ArrayList<>();
    private final ArrayDeque<String> flowEnd = new ArrayDeque<>();

    Mem() {
      clear();
    }

    private void clear() {
      first = low = hidden = look = miss = tight = fault = cap = weigh = null;
      warns.clear();
      rate = 0;
      tights = 0;
      lowMb = Long.MAX_VALUE;
      n = 0;
      lastTs = Double.NaN;
      last.clear();
      trims.clear();
      gives.clear();
      flows.clear();
      flowEnd.clear();
    }

    void flow(String text, double ts, double seen) {
      fresh(ts, seen);
      String l = String.format(Locale.ROOT, "%6s  %s", t(ts), cut(text, FLOW_EACH));
      if (flows.size() < FLOWS) flows.add(l);
      else flowEnd.addLast(l);
      if (flowEnd.size() > FLOW_LAST) flowEnd.removeFirst();
    }

    void cap(String text, double ts, double seen) {
      fresh(ts, seen);
      cap = String.format(Locale.ROOT, "%6s  %s%s", t(ts), CAP, cut(text, CAP_EACH));
    }

    void weigh(String text, double ts, double seen) {
      fresh(ts, seen);
      weigh = String.format(Locale.ROOT, "%6s  %s", t(ts), cut(text, WEIGH_EACH));
    }

    void warn(String text, double ts, double seen) {
      fresh(ts, seen);
      warns.addLast(String.format(Locale.ROOT, "%6s  %s", t(ts), cut(text, WEIGH_EACH)));
      if (warns.size() > WARNS) warns.removeFirst();
    }

    /** 这一节最多多少字 */
    int max() {
      return MAX + (cap == null ? 0 : CAP_EACH + 20) + (weigh == null ? 0 : WEIGH_EACH + 20) + warns.size() * (WEIGH_EACH + 20) + (flows.size() + flowEnd.size()) * (FLOW_EACH - 40);
    }

    /** {@link MemGive} 记的一行，没带时间：seen = 虚拟机的行到了几秒 */
    void gave(String text, double seen) {
      String l = String.format(Locale.ROOT, "约%s  %s", t(seen).trim(), cut(text, 200));
      if (text.startsWith(LOOK)) look = l;
      else if (text.startsWith(MISS)) miss = l;
      else gives.addLast(l);
      if (gives.size() > GIVES) gives.removeFirst();
    }

    /** 虚拟机的行时间倒退了。这几行是别的线程写的，可能比它先到，先到的别清掉 */
    void newBoot() {
      if (!ahead) clear();
      ahead = false;
    }

    /** 是新一次开机的就把以前的清掉。seen = 虚拟机的行到了几秒 */
    private void fresh(double ts, double seen) {
      boolean early = seen - ts > 5;  // 还没有时间的是 NaN，比较是 false
      if (ts < lastTs - 1 || early && !ahead) {  // 两个线程写的，前后差一点点不算
        clear();
        ahead = early;
      }
      lastTs = ts;
    }

    void add(String text, double ts, double seen) {
      fresh(ts, seen);
      String l = String.format(Locale.ROOT, "%6s  %s", t(ts), cut(text, 200));
      Matcher f = FLT.matcher(text);
      if (f.find()) {
        long k = Long.parseLong(f.group(1)), s = Math.max(1, Long.parseLong(f.group(2)));
        if ((double) k / s > rate) {
          rate = (double) k / s;
          fault = String.format(Locale.ROOT, "%6s  读盘缺页最多的一段：%d 秒里 %d 次，每秒 %.0f（从存储或压缩交换读回来的，只数主进程）", t(ts), s, k, rate);
        }
      }
      if (text.startsWith(TRIM)) {
        if (text.contains(HIDDEN)) {  // 每次切到后台都有：只留最后一次，别挤掉真的提醒
          hidden = l;
          return;
        }
        if (text.startsWith(LOW)) {
          tights++;
          tight = l;
          return;
        }
        trims.addLast(l);
        if (trims.size() > TRIMS) trims.removeFirst();
        return;
      }
      n++;
      if (first == null) first = l;
      Matcher m = FREE.matcher(text);
      if (m.find() && Long.parseLong(m.group(1)) < lowMb) {
        lowMb = Long.parseLong(m.group(1));
        low = l;
      }
      last.addLast(l);
      if (last.size() > LAST) last.removeFirst();
    }

    private String tight() {
      return tights == 1 ? tight : tight + "（一共 " + tights + " 次，这是最后一次）";
    }

    /** lean = 篇幅紧：只要最少的、最后的和真的提醒 */
    List<String> lines(boolean lean) {
      List<String> l = new ArrayList<>();
      if (cap != null) l.add(cap);  // 最前面：篇幅不够时从末尾去
      l.addAll(warns);
      if (weigh != null) l.add(weigh);
      if (lean) {
        if (low != null && !low.equals(last.peekLast())) l.add(low + "（可用最少的一次）");
        if (n > 0) l.add(last.peekLast());
        if (fault != null) l.add(fault);
        l.addAll(trims);
        if (tight != null) l.add(tight());
        if (!gives.isEmpty()) l.add(gives.peekLast());
        else if (miss != null) l.add(miss);
        else if (look != null) l.add(look);
        if (!flowEnd.isEmpty()) l.add(flowEnd.peekLast());
        else if (!flows.isEmpty()) l.add(flows.get(flows.size() - 1));
        return l;
      }
      if (n > 0) {
        l.add("（每分钟记一次，共 " + n + " 次；左边是开机后的秒数）");
        if (!last.contains(first)) l.add(first + "（开头）");
        if (low != null && !last.contains(low) && !low.equals(first)) l.add(low + "（可用最少的一次）");
        l.addAll(last);
      }
      if (fault != null) l.add(fault);
      l.addAll(trims);
      if (tight != null) l.add(tight());
      if (look != null) l.add(look);
      if (miss != null) l.add(miss);
      l.addAll(gives);
      if (hidden != null) l.add(hidden);
      if (!flows.isEmpty()) l.add("（内存账，MB：左边是开机后的秒数）");
      l.addAll(flows);
      l.addAll(flowEnd);
      return l;
    }
  }

  /**
   * 虚拟机里的安卓（lmkd）为了腾内存杀了几个后台。只有厂商系统的那份系统日志里有（{@link RomWhy} 一行行喂进来），而且到桌面几分钟后就不收了，
   * 所以收到哪一秒也写上。日志里是几点几分，换成开机后的秒数靠 zygote 起来的那行（boot_progress_start，后面是开机后的毫秒）。
   */
  static final class Kills {
    static final String TITLE = "虚拟机里杀后台";
    private static final long DAY = 86_400_000;
    private static final Pattern KILL = Pattern.compile("Kill '[^']{0,200}' \\(\\d{1,9}\\).{0,200}?; reason: (.{1,300})");
    private int n;
    /** 一天里的第几毫秒：头一个、最后一个、日志的最后一行、开机那一刻；-1 = 没有 */
    private long first = -1, last = -1, end = -1, boot = -1;
    /** 杀的时候交换区最少还空多少、一共多少，MB */
    private long free = Long.MAX_VALUE, total;
    private final Map<String, Integer> why = new LinkedHashMap<>();

    /** now = 这一行是一天里的第几毫秒。每一行都来，好知道收到了什么时候 */
    void add(long now, String tag, String msg) {
      end = now;
      if (tag.equals("boot_progress_start")) {
        if (msg.matches("\\d{1,9}")) boot = now - Long.parseLong(msg);
      } else if (tag.equals("killinfo")) info(msg);
      else if (tag.equals("lowmemorykiller")) {
        Matcher m = KILL.matcher(msg);
        if (!m.matches()) return;
        n++;
        if (first < 0) first = now;
        last = now;
        String w = cut(m.group(1).replaceAll(" ?\\([^)]*\\)", "").trim(), 80);  // 括号里是当时的数，每次都不一样
        if (why.size() < 50 || why.containsKey(w)) why.merge(w, 1, Integer::sum);
      }
    }

    /**
     * 事件日志里杀每一个时的内存账。交换区的「一共、还空」安卓 14 在第 12、13 项，16 前面多了一项：
     * 按「还空的不会比一共的多」认，认不出就不说。
     */
    private void info(String msg) {
      if (!msg.startsWith("[") || !msg.endsWith("]")) return;
      String[] f = msg.substring(1, msg.length() - 1).split(",");
      if (f.length < 16) return;
      try {
        for (int i = 12; i < 14; i++) {
          long t = Long.parseLong(f[i].trim()), e = Long.parseLong(f[i + 1].trim());
          if (t <= 0 || e < 0 || e > t || e == 0 && f[i + 2].trim().equals("0")) continue;
          total = t / 1024;
          free = Math.min(free, e / 1024);
          return;
        }
      } catch (NumberFormatException ignored) {
        // 别的写法
      }
    }

    private String at(long now) {
      return String.format(Locale.ROOT, "%.0f", Math.floorMod(now - boot, DAY) / 1000.0);
    }

    private static String clock(long now) {
      return String.format(Locale.ROOT, "%02d:%02d:%02d", now / 3_600_000, now / 60_000 % 60, now / 1000 % 60);
    }

    /** 摘要里的一节；一个都没杀是空串 */
    String section() {
      if (n == 0) return "";
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n杀了 ").append(n).append(" 个，");
      if (boot == -1) b.append(clock(first)).append(n > 1 ? "–" + clock(last) : "");
      else b.append("约第 ").append(at(first)).append(n > 1 ? "–" + at(last) : "").append(" 秒");
      if (free != Long.MAX_VALUE) b.append("；那时虚拟机的交换区最少还空 ").append(free).append(" / ").append(total).append(" MB");
      List<Map.Entry<String, Integer>> l = new ArrayList<>(why.entrySet());
      Collections.sort(l, (x, y) -> y.getValue() - x.getValue());
      b.append("\n理由：");
      for (int i = 0; i < l.size() && i < 3; i++) b.append(i == 0 ? "" : "；").append(l.get(i).getKey()).append(' ').append(l.get(i).getValue()).append(" 次");
      return b.append(l.size() > 3 ? " 等" : "").append("\n（虚拟机自己腾内存杀的，不是手机杀的；系统日志只收到").append(boot == -1 ? " " + clock(end) : "约第 " + at(end) + " 秒")
          .append("，后面的不知道）\n").toString();
    }
  }

  /**
   * 虚拟机里的应用（ART）回收 Java 内存时，整个应用停了多久。和 {@link Kills} 一样只有厂商系统的那份系统日志里有。
   * ART 只记停了 5 毫秒以上、总共 100 毫秒以上、应用自己要的那几种，短的不在里面，所以中位数偏大。
   */
  static final class Gcs {
    static final String TITLE = "应用内存回收";
    /** 一帧：120 Hz */
    static final double FRAME = 8.3;
    /** 堆这么大（MB）以上的另外说第二段停顿：那一段就是搬堆，该跟堆大小走 */
    static final int BIG = 50;
    private static final int KEEP = 20000;
    /** 一加的在堆大小里多一截括号、后面多一串线程，别处和 AOSP 一样 */
    private static final Pattern GC = Pattern.compile("([A-Za-z ]{1,80}) GC freed .{0,300}?/(\\d+)([KMG]?)B, paused ([0-9.]+)(us|ms|s)(?:,([0-9.]+)(us|ms|s))?(?:,([0-9.]+)(us|ms|s))* total .*");
    private final List<Double> all = new ArrayList<>(), big = new ArrayList<>();
    private final Map<String, Integer> kinds = new LinkedHashMap<>();
    private int over, minor;
    private double max;
    private String who = "";

    void add(String tag, String msg) {
      int g = msg.indexOf(" GC freed "), c = msg.indexOf(": ");
      if (g < 0 || all.size() >= KEEP) return;
      if (c > 0 && c < g) {  // 标签是进程名，里面有冒号的（com.a:push）在第一个冒号就断开了
        tag += ":" + msg.substring(0, c);
        msg = msg.substring(c + 2);
      }
      Matcher m = GC.matcher(msg);
      if (!m.matches()) return;
      double a = ms(m.group(4), m.group(5)), b = m.group(6) == null ? 0 : ms(m.group(6), m.group(7)), t = a + b;
      String k = m.group(1);
      all.add(t);
      if (t > FRAME) over++;
      if (k.contains("young")) minor++;
      if (t >= max) {
        max = t;
        who = cut(tag, 40);
      }
      kinds.merge(k.contains("mark compact") ? "标记整理（CMC，停着搬堆）" : k.contains("concurrent copying") ? "边跑边抄（CC）" : "别的", 1, Integer::sum);
      double heap = Double.parseDouble(m.group(2)) * (m.group(3).equals("G") ? 1024 : m.group(3).equals("M") ? 1 : 0);
      if (heap >= BIG && m.group(6) != null && k.contains("mark compact")) big.add(b);
    }

    private static double ms(String n, String unit) {
      return Double.parseDouble(n) * (unit.equals("s") ? 1000 : unit.equals("ms") ? 1 : 0.001);
    }

    private static String at(List<Double> sorted, double part) {
      return String.format(Locale.ROOT, "%.1f", sorted.get(Math.min(sorted.size() - 1, (int) (sorted.size() * part))));
    }

    /** 摘要里的一节；一次都没有是空串 */
    String section() {
      if (all.isEmpty()) return "";
      Collections.sort(all);
      Collections.sort(big);
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n应用内存回收：").append(all.size()).append(" 次");
      if (minor > 0) b.append("（只收新对象的 ").append(minor).append("）");
      b.append("，停顿中位 ").append(at(all, .5)).append(" / 九成 ").append(at(all, .9)).append(" / 最长 ").append(at(all, 1)).append(" ms（").append(who).append("），超过一帧（").append(FRAME).append(" ms）").append(over).append(" 次；用的是");
      int i = 0;
      for (Map.Entry<String, Integer> e : kinds.entrySet()) b.append(i++ == 0 ? "" : "、").append(e.getKey()).append(kinds.size() > 1 ? " " + e.getValue() + " 次" : "");
      if (!big.isEmpty()) b.append("。堆 ").append(BIG).append(" MB 以上的 ").append(big.size()).append(" 次，搬堆那一段中位 ").append(at(big, .5)).append(" ms");
      return b.append("\n（系统只记停得久的和应用自己要的，短的不在里面）\n").toString();
    }
  }

  /** 一次进程扫描（可以有好几行）写进日志的样子：每行都带时间和 {@link #SCAN} */
  static String scanLog(double at, String scan) {
    String head = String.format(Locale.ROOT, "[%6.1f] %s", at, SCAN);
    return head + scan.replace("\n", "\n" + head);
  }

  static final String PERF_NAME = "桌面性能账";
  private static final String ROM_PLAN = "vinit: rom plan ";

  /**
   * 「桌面性能账」：厂商系统每份摘要都有，不管开得慢不慢。把内核采样的一次报告（{@link Slow#PROFILE}，十来行两三千字）压成一行：
   * 核都花在哪、等锁、缺页、踢页、内存、换人。只认得出的才写，格式以后变了就是少几项，原文在完整日志里。
   */
  static final class Perf {
    static final int MAX = 3000;
    /** 放不下时最多留开头这么多次（刚到桌面最卡），别的给最后的 */
    private static final int HEAD = 4;
    private static final Pattern HANDED = Pattern.compile("; handed (\\d+) ms (\\d+) slow (\\d+)"), TICKS = Pattern.compile("profile ticks \\d+s/(\\d+)ms cpus \\d+: idle (\\d+) kproc (\\d+) bkern (\\d+) guest (\\d+) hand (\\d+)"),
        FAULT = Pattern.compile(" ([a-z]+) (\\d+)/\\d+/\\d+"), BUSY = Pattern.compile("([\\w.]+)[!~]*(?:@k)? \\d+"), DIRECT = Pattern.compile(" direct scan \\d+ steal (\\d+)");

    /** key 后面的整数；没有是 -1 */
    static long num(String s, String key) {
      int i = s.indexOf(key);
      if (i < 0) return -1;
      long v = -1;
      for (i += key.length(); i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9' && v < 1L << 50; i++) v = Math.max(v, 0) * 10 + (s.charAt(i) - '0');
      return v;
    }

    /** 12345 → 1.2万：一行要放下十几个数 */
    static String count(long n) {
      return n < 10_000 ? "" + n : String.format(Locale.ROOT, n < 1_000_000 ? "%.1f万" : "%.0f万", n / 1e4);
    }

    private static String sec(long ms) {
      return String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0);
    }

    /** 一次报告一行；一样都认不出是空串 */
    static String row(Slow.Item r) {
      StringBuilder b = new StringBuilder();
      long wall = -1;
      String hand = "";
      for (String l : r.lines) {
        int at = l.indexOf("profile ");
        if (at < 0) continue;
        String s = l.substring(at);
        if (s.startsWith("profile ticks ")) {
          Matcher m = TICKS.matcher(s);
          if (m.lookingAt()) {
            wall = num(m.group(1), "");
            long[] v = new long[5];
            long all = 0;
            for (int i = 0; i < 5; i++) all += v[i] = num(m.group(i + 2), "");
            if (all > 0) b.append("；核 程序 ").append(v[3] * 100 / all).append("% 内核 ").append((v[1] + v[2]) * 100 / all).append("% 换人 ").append(v[4] * 100 / all).append("% 空 ").append(v[0] * 100 / all).append('%');
          }
          m = HANDED.matcher(s);
          if (m.find()) hand = "；换人 " + count(num(m.group(1), "")) + " 次 " + sec(num(m.group(2), "")) + "，慢的 " + count(num(m.group(3), ""));
        } else if (s.startsWith("profile kernel ")) {
          Matcher m = BUSY.matcher(s);
          StringBuilder k = new StringBuilder();
          for (int i = 0, from = 15; i < 3 && m.find(from); i++, from = m.end()) k.append(i == 0 ? "" : "、").append(cut(m.group(1), 28));
          if (k.length() > 0) hand += "；最忙 " + k;
        } else if (s.startsWith("profile waits ")) {
          long n = num(s, " contended "), ms = num(s, " wait_ms ");
          if (n >= 0 && ms >= 0) b.append("；等锁 ").append(count(n)).append(" 次 ").append(sec(ms)).append(" 最长 ").append(Math.max(0, num(s, " max_us ")) / 1000).append(" ms");
          long f = num(s, "; flush "), p = num(s, " pages "), k = num(s, " shoot ");
          if (f >= 0 && p >= 0) b.append("；踢页 ").append(count(f)).append(" 次 ").append(count(p)).append(" 页").append(k >= 0 ? " 打断别的核 " + count(k) : "");
        } else if (s.startsWith("profile faults ")) {
          long all = 0, file = 0, anon = 0;
          Matcher m = FAULT.matcher(s);
          while (m.find()) {
            long n = num(m.group(2), "");
            String k = m.group(1);
            all += n;
            if (k.equals("file") || k.equals("mkwrite")) file += n;
            else if (k.equals("anon") || k.equals("zero") || k.equals("cow") || k.equals("cowzero")) anon += n;
          }
          b.append("；缺页 ").append(count(all)).append("（文件 ").append(count(file)).append(" 匿名 ").append(count(anon)).append('）');
        } else if (s.startsWith("profile gc ")) {  // 补丁 0225：应用停着、回收线程在搬堆的 mremap
          long n = num(s, " moves "), ms = num(s, " ms "), max = num(s, " longest us "), block = num(s, "; copied pages "), one = num(s, " singles ");
          if (n > 0 && ms >= 0 && max >= 0) b.append("；回收搬堆 ").append(count(n)).append(" 次 ").append(ms).append(" ms 开机以来最长 ").append(max / 1000).append(" ms");
          if (block >= 0 && one >= 0 && block + one > 0) b.append(n > 0 ? " " : "；回收").append("抄回的页成块 ").append(block * 100 / (block + one)).append('%');
        } else if (s.startsWith("profile mem ")) {
          long free = num(s, " free "), low = num(s, " low ");
          if (free >= 0) b.append("；内存 MB 空 ").append(free).append(low >= 0 ? "（低线 " + low + "）" : "").append(" 匿名 ").append(num(s, " anon ")).append(" 文件 ").append(num(s, " file "));
          Matcher m = DIRECT.matcher(s);
          long stall = num(s, " stalls ");
          if (m.find() && stall >= 0) b.append(" 自己动手收 ").append(count(num(m.group(1), ""))).append(" 页 停 ").append(count(stall)).append(" 次");
        }
      }
      b.append(hand);
      return b.length() == 0 ? "" : String.format(Locale.ROOT, "%6.1f", r.t) + (wall > 0 ? "（" + (wall + 500) / 1000 + " 秒里）" : "") + b.substring(1);
    }

    /** booted = 几秒到的桌面，没到是 NaN：那就放最后几次 */
    static List<String> lines(List<Slow.Item> reports, double booted, double last) {
      List<String> l = new ArrayList<>(), rows = new ArrayList<>();
      for (Slow.Item r : reports) {
        String s = Double.isNaN(booted) || r.t > booted ? row(r) : "";
        if (!s.isEmpty()) rows.add(s);
      }
      if (rows.isEmpty()) {
        l.add(Double.isNaN(booted) ? "（没到桌面，内核也没有采样）" : "（第 " + t(booted) + " 秒到桌面，日志到第 " + t(last) + " 秒，之后内核没有采样）");
        return l;
      }
      l.add(Double.isNaN(booted) ? "（没到桌面，这是开机时的；内核采样一次一行，左边是第几秒）" : "（第 " + t(booted) + " 秒到桌面，之后内核采样一次一行，左边是第几秒；原文在完整日志里）");
      int room = MAX - l.get(0).length() - 40, a = 0, z = rows.size();
      if (len(rows) <= room) l.addAll(rows);
      else {
        int head = Double.isNaN(booted) ? 0 : HEAD;
        while (a < head && rows.get(a).length() < room) room -= rows.get(a++).length() + 1;
        while (z > a && rows.get(z - 1).length() < room) room -= rows.get(--z).length() + 1;
        l.addAll(rows.subList(0, a));
        l.add("（中间略 " + (z - a) + " 次）");
        l.addAll(rows.subList(z, rows.size()));
      }
      return l;
    }
  }

  /**
   * 开机超过 {@link #SLOW_SEC} 秒（或者过了这么久还没开完）时的一节：宿主进程的 CPU 账（App 扫的）、内核心跳、内核采样。
   *
   * <p>采样（内核 0090 起）只认开头「cohost: profile」，后面的格式不管，照抄；同一秒的几行是一次报告，要放就整次放。
   * 放不下时先要慢的那段时间的（{@link #order}），开头 20、30 秒的先不要。
   */
  static final class Slow {
    static final String PROFILE = "cohost: profile", BEAT = "cohost: heartbeat ";
    /** 每一样最多留多少次（多了丢中间的）；一次报告最多留多少行、一行最多多少字 */
    private static final int KEEP = 60, KEEP_LINES = 16, WIDTH = 600;
    /** 这之前的不算慢的那段（秒）；开完机后这么多秒以内的也还要紧 */
    private static final double EARLY = 45, NEAR = 120;

    /** 一次报告 / 扫描 / 心跳 */
    static final class Item {
      final double t;
      final List<String> lines = new ArrayList<>();
      int more;

      Item(double t) {
        this.t = t;
      }

      void add(String s) {
        if (lines.size() < KEEP_LINES) lines.add(s);
        else more++;
      }

      /** minor = 连次要的行也要 */
      String text(boolean minor) {
        StringBuilder sb = new StringBuilder();
        for (String s : lines) if (minor || !minor(s)) sb.append(sb.length() > 0 ? "\n" : "").append(s);
        if (more > 0) sb.append("\n    （还有 ").append(more).append(" 行）");
        return sb.toString();
      }
    }

    /** 放不下时先去掉的行：采样里一页一页的（按文件合起来的那行还在）；扫描里第 3、4 个进程、第 2 个进程的线程、核频 */
    static boolean minor(String s) {
      return s.startsWith("  profile guest pages") || s.startsWith("    3) ") || s.startsWith("    4) ") || s.startsWith(HostProcs.SECOND) || s.startsWith("    核频");
    }

    private static final class Items {
      final ArrayList<Item> l = new ArrayList<>();
      int total;

      Item start(double t) {
        total++;
        if (l.size() >= KEEP) l.remove(KEEP / 2);
        Item i = new Item(t);
        l.add(i);
        return i;
      }

      Item last() {
        return l.isEmpty() ? null : l.get(l.size() - 1);
      }
    }

    private Items beats = new Items(), profile = new Items(), scans = new Items();
    /** 采样自己的说明（「cohost: profile: 手机不让用……」），开机时打一次，读数的时候要知道 */
    private final List<String> notes = new ArrayList<>();
    private boolean ticks;
    private double booted = Double.NaN, last = Double.NaN;

    void clear() {
      beats = new Items();
      profile = new Items();
      scans = new Items();
      notes.clear();
      booted = last = Double.NaN;
    }

    void add(String raw, int body, double ts, double at) {
      if (!Double.isNaN(ts)) last = ts;
      if (Double.isNaN(booted) && milestone(MS_BOOTED, raw)) booted = at;
      boolean p = raw.startsWith(PROFILE, body);
      if (!p && !raw.startsWith(BEAT, body)) return;
      // 第一行留 App 的时间，内核自己的时间不要；同一次报告后面的行只留「profile …」
      String first = cut(raw.substring(0, Math.max(0, tsEnd(raw, 0))) + raw.substring(body), WIDTH);
      if (!p) {
        beats.start(at).add(first);
      } else if (raw.startsWith(":", body + PROFILE.length())) {
        if (notes.size() < 3) notes.add(first);
      } else {
        boolean t = raw.startsWith(" ticks ", body + PROFILE.length());
        Item i = profile.last();
        // 一次报告的几行可能跨过整秒；两次报告至少隔 10 秒
        if (i == null || !(Math.abs(at - i.t) < 2) || (t && ticks)) {
          profile.start(at).add(first);
          ticks = t;
        } else {
          i.add(cut("  " + raw.substring(body + 8), WIDTH));
          ticks |= t;
        }
      }
    }

    void addScan(String s, double t) {
      if (Double.isNaN(last) || t > last) last = t;  // 扫得到就是虚拟机还在：客户机早就没话了，也知道开了多久
      Item i = scans.last();
      if (i == null || !s.startsWith("    ")) (i = scans.start(t)).add("host " + String.format(Locale.ROOT, "%6.1f", t) + "  " + cut(s, WIDTH));
      else i.add(cut(s, WIDTH));
    }

    /** 开得慢，或者过了 {@link #SLOW_SEC} 秒还没开完。开机几秒就崩的、摘要做得早的不算慢 */
    boolean show() {
      return (neverBooted() ? last : booted) > SLOW_SEC;  // 没有一行带时间的日志时 last 是 NaN，比较是 false
    }

    boolean neverBooted() {
      return Double.isNaN(booted);
    }

    boolean hasContent(List<String> hostScans) {
      return beats.total + profile.total + scans.total > 0 || (hostScans != null && !hostScans.isEmpty());
    }

    int budget() {
      return profile.total > 0 ? SLOW_BUDGET : SLOW_BUDGET_PLAIN;
    }

    /** 内存里的扫描（「host 秒数  文字」）→ Item */
    private static List<Item> parse(List<String> hostScans) {
      List<Item> l = new ArrayList<>();
      for (String s : hostScans) {
        double t = 0;
        try {
          t = Double.parseDouble(s.substring(5).trim().split("\\s", 2)[0]);
        } catch (RuntimeException ignored) {
        }
        Item i = new Item(t);
        for (String x : s.split("\n")) i.add(x);
        l.add(i);
      }
      return l;
    }

    /** 总字数（带换行）不超过 budget：三部分先各有一份，用不完的让给别的 */
    List<String> lines(List<String> hostScans, int scanTotal, boolean gap, int budget) {
      List<Item> host = hostScans != null && hostScans.size() >= scans.l.size() ? parse(hostScans) : scans.l;
      int total = Math.max(host.size(), Math.max(scanTotal, scans.total));
      List<String> l = new ArrayList<>();
      if (!neverBooted()) l.add("sys.boot_completed=1 在第 " + t(booted) + " 秒（超过 " + (int) SLOW_SEC + " 秒就列这一节）");
      else l.add("sys.boot_completed=1 没出现，日志到第 " + t(last) + " 秒" + (gap ? "（日志中间有一段没看，也可能在那里）" : ""));
      l.add("（一次报告说的是上一次到这一次之间；放不下时先放慢的那段时间的，全部都在完整日志里）");
      String h = "宿主进程，共扫了 " + total + " 次" + (total == 0 ? "：没有记录" : HostProcs.LEGEND);
      String b = "内核心跳，共 " + beats.total + " 次：";
      String p = "内核采样（cohost: profile），共 " + profile.total + " 次" + (profile.total == 0 ? "（内核没有这个功能或没打开）"
          : "（guest = 客户机程序，bkern = 借用进程里的客户机内核，kproc = 虚拟机主进程）：");
      int room = budget - len(l) - len(notes) - h.length() - b.length() - p.length() - 3;
      int[] get = share(new int[] {want(profile.l), want(host), want(beats.l)}, new int[] {60, 27, 13}, room);
      // 整次整次地放，每一份都会剩一点：剩的给后面的
      List<String> ps = choose(profile.l, booted, get[0]);
      List<String> hs = choose(host, booted, get[0] + get[1] - len(ps));
      List<String> bs = choose(beats.l, booted, room - len(ps) - len(hs));
      l.add(h);
      l.addAll(hs);
      l.add(b);
      l.addAll(bs);
      l.add(p);
      l.addAll(notes);
      l.addAll(ps);
      return l;
    }

    private static int want(List<Item> l) {
      int n = 0;
      for (Item i : l) n += i.text(true).length() + 1;
      return n;
    }

    /**
     * 先要哪几次（返回下标）。慢的那段时间 = 第 {@link #EARLY} 秒以后、开完机以前（开完机后的第一次说的还是开机的时候）：
     * 先要它的最后一次和第一次，再要整份日志的最后一次（开完机了可能还慢），再从两头往中间；然后是刚开完机的、开头的、更晚的。
     */
    static List<Integer> order(double[] t, double booted) {
      List<Integer> slow = new ArrayList<>(), out = new ArrayList<>();
      int n = t.length;
      for (int i = 0; i < n; i++) if (t[i] >= EARLY && !(i > 0 && t[i - 1] >= booted)) slow.add(i);
      for (int a = 0, z = slow.size() - 1; a <= z; ) {
        out.add(slow.get(z--));
        if (a <= z) out.add(slow.get(a++));
      }
      if (n > 0 && !out.contains(n - 1)) out.add(Math.min(2, out.size()), n - 1);
      for (int i = n - 1; i >= 0; i--) if (t[i] >= EARLY && t[i] <= booted + NEAR && !out.contains(i)) out.add(i);
      for (int i = n - 1; i >= 0; i--) if (!(t[i] >= EARLY) && !out.contains(i)) out.add(i);
      for (int i = n - 1; i >= 0; i--) if (!out.contains(i)) out.add(i);
      return out;
    }

    /** 从 l 里挑总字数不超过 budget 的，整次整次地放，按时间排；放不下时先去掉次要的行，再少放几次。没放的写一行 */
    static List<String> choose(List<Item> l, double booted, int budget) {
      List<String> out = new ArrayList<>();
      if (l.isEmpty()) return out;
      if (want(l) <= budget) {
        for (Item i : l) out.add(i.text(true));
        return out;
      }
      int n = l.size(), used = 130;  // 最后那行说明
      double[] t = new double[n];
      for (int i = 0; i < n; i++) t[i] = l.get(i).t;
      List<Integer> order = order(t, booted);
      String[] put = new String[n];
      for (int pass = 0; pass < 2; pass++) {
        for (int i : order) {
          // 最要紧的那次先整个放；别的先放去掉了次要行的，还有地方再补全
          String s = l.get(i).text(pass > 0 || i == order.get(0));
          if (pass == 0 && used + s.length() + 1 > budget) s = l.get(i).text(false);
          int more = s.length() + 1 - (put[i] == null ? 0 : put[i].length() + 1);
          if (used + more > budget || (put[i] != null && more <= 0)) continue;
          used += more;
          put[i] = s;
        }
      }
      StringBuilder no = new StringBuilder();
      int left = 0;
      boolean slim = false;
      for (int i = 0; i < n; i++) {
        if (put[i] == null) {
          if (left++ < 8) no.append(no.length() > 0 ? "、" : "").append(Math.round(t[i]));
          continue;
        }
        slim |= put[i].length() < l.get(i).text(true).length();
        out.add(put[i]);
      }
      if (left == n) {  // 一次都放不下：最要紧的那次，每行放个开头
        List<String> x = l.get(order.get(0)).lines;
        int each = Math.max(60, (budget - used) / Math.min(5, x.size()) - 1);
        for (String s : x) {
          String c = minor(s) ? "" : cut(s, each - 1);
          if (c.isEmpty() || used + c.length() + 1 > budget) continue;
          used += c.length() + 1;
          out.add(c);
        }
        if (!out.isEmpty()) out.add("（篇幅不够，只放了这一次每行的开头，共 " + n + " 次）");
      } else if (left > 0 || slim) {
        out.add("（" + (left > 0 ? "没放的 " + left + " 次：第 " + no + (left > 8 ? "……" : "") + " 秒" : "") + (left > 0 && slim ? "；" : "")
            + (slim ? "有的去掉了次要的行" : "") + "）");
      }
      return out;
    }

    /** 按百分比分 room 个字，要不了那么多的把剩下的按顺序让给还不够的 */
    static int[] share(int[] want, int[] percent, int room) {
      int[] get = new int[want.length];
      int left = Math.max(0, room);
      for (int i = 0; i < want.length; i++) get[i] = Math.min(want[i], Math.max(0, room) * percent[i] / 100);
      for (int g : get) left -= g;
      for (int i = 0; i < want.length; i++) {
        int k = Math.min(left, want[i] - get[i]);
        get[i] += k;
        left -= k;
      }
      return get;
    }
  }

  /** 从 l 里挑总字数（每条加一个换行）不超过 budget 的：头上两条、尾上一条轮着拿，中间略掉的写一行。一条可以有好几行 */
  static List<String> pick(List<String> l, int budget) {
    if (len(l) <= budget) return new ArrayList<>(l);
    int a = 0, z = l.size(), used = 24;  // 「（中间 N 条略）」
    for (int k = 0; a < z; k++) {
      boolean tail = k % 3 == 2;
      int c = l.get(tail ? z - 1 : a).length() + 1;
      if (used + c > budget) break;
      used += c;
      if (tail) z--;
      else a++;
    }
    List<String> out = new ArrayList<>(l.subList(0, a));
    if (a == 0 && budget > 80) {  // 一条都放不下：至少放第一条的开头
      out.add(cut(l.get(0), budget - used - 2));
      a = 1;
    }
    if (z > a) out.add("（中间 " + (z - a) + " 条略）");
    out.addAll(l.subList(z, l.size()));
    return out;
  }

  // ---------------------------------------------------------------- bpf 加载（GSI 重启）

  /**
   * bpfloader / netbpfload 的日志行。安卓 16 的 init 在 load-bpf-programs 里 exec_start bpfloader（实际跑 tethering APEX 里的 netbpfload），
   * 它失败（exit status 38：loadAllObjects 失败，先 sleep 20 秒）后 reboot_on_failure 让 init 重启整机，虚拟机在约 27 秒处反复重启，
   * 根本到不了 zygote，所以控制台自动诊断（开完机才跑）看不到它——这一节直接从开机日志（内核控制台 + init 写 /dev/kmsg 的行）里收：
   * NetBpfLoad / LibBpfLoader / bpfloader / Kernel eBPF JIT / CRITICAL FAILURE / reboot_on_failure / bpfloader-failed / sys.powerctl。
   *
   * 单独一行「bpfloader exit code」：init 打的「Service 'bpfloader' (pid N) exited with status N waiting took S seconds」里的 N，
   * 每个不同的值数几次（中途重启会有好几次），再加一句这个值是什么意思（0 = 成功；38 = netbpfload 的 loadAllObjects 失败）。
   * 内核补丁 0074 是对症的修（Kernel eBPF JIT failure 那一行消失）；vm.bpf_skip=1 是应急开关（不是修复），也在这一节标出来。
   */
  static final class Bpf {
    private static final String[] KEYS = {
      "NetBpfLoad", "LibBpfLoader", "bpfloader", "netbpfload", "Kernel eBPF JIT", "CRITICAL FAILURE", "reboot_on_failure",
      "sys.powerctl", "bpf.progs_loaded", "load-bpf-programs", "load_bpf_programs",
    };
    private static final Pattern EXIT = Pattern.compile("Service '[^']*(?:bpfloader|netbpfload)[^']*'.*?(exited with status|killed by signal) (\\d+)");
    private static final Pattern WAIT = Pattern.compile("waiting took ([0-9.]+) seconds");
    private static final Pattern LOADED = Pattern.compile("Loaded total objects took (\\d+) ?ms");
    /** init 的「Command 'exec_start bpfloader' action=… took N ms and succeeded / and failed: …」（真实写法：成功和失败同一个句型，要看最后的词） */
    private static final Pattern CMD_TOOK = Pattern.compile("exec_start bpfloader.*? took (\\d+) ?ms and (succeeded|failed)");
    private static final Pattern PROGS = Pattern.compile("bpf\\.progs_loaded\\W{0,4}1(?!\\d)|bpf\\.progs_loaded'? to '?1(?!\\d)");
    private static final Pattern SKIP_KEY = Pattern.compile("(?<![\\w.])vm\\.bpf_skip=([0-9A-Za-z]*)");
    private static final Pattern JIT_PATH = Pattern.compile("Kernel eBPF JIT failure for (\\S+)");
    private static final Pattern JIT_SAID = Pattern.compile("um_bpf_jit: (?:self test |speed: |FAIL )");
    private static final int HEAD = 5, TAIL = 8;

    private long total;
    private final ArrayList<String> head = new ArrayList<>();
    private final ArrayDeque<String> tail = new ArrayDeque<>();
    /** 退出码 → 次数 / 最后一次的 init 行和等了几秒；用 LinkedHashMap 保持第一次出现的先后 */
    private final LinkedHashMap<String, int[]> exits = new LinkedHashMap<>();
    private String exitLine, exitWait;
    private long jitFail, critical, rebootBpf, powerctl;
    private String jitFirst;
    /** 内核自测 JIT 的结果和快慢（补丁 0129，um_bpf_jit=）；没开是空的 */
    private final List<String> jitSaid = new ArrayList<>();
    private String loadedMs, cmdTookMs, cmdFailMs;
    private boolean transferred, progsLoaded;
    private String skipLine, jitOffLine;
    /** vinit 说了「没有跳过」（开着 vm.bpf_skip 但 rc 里找不到 exec_start bpfloader） */
    private boolean skipFailed;

    void add(String raw, int body) {
      // 命令行里的两个开关只记标志，不收那一整行（启动命令行很长，会占掉头几行的位置）
      // 第一个 vm.bpf_skip 为准（和 vinit 的 cmdline_get 一致：「vm.bpf_skip=0 vm.bpf_skip=1」是关）；vm.bpf_skip_x 不算同一个 key
      Matcher sk = SKIP_KEY.matcher(raw);
      if (sk.find()) {
        String v = sk.group(1);
        if ((v.equals("1") || v.equals("on") || v.equals("true")) && skipLine == null) skipLine = "命令行里有 vm.bpf_skip=1";
      }
      if (raw.contains("um_bpf_jited_len=0")) jitOffLine = "命令行里有 um_bpf_jited_len=0";
      // 控制台回显的诊断命令（行被换行截断时 $( / grep - 可能被切到上一行，通用的 echoed 认不出来）不收
      if (raw.contains("logcat -d") || raw.contains("getprop ") || raw.contains("dmesg|") || raw.contains("dmesg |")) return;
      if (jitSaid.size() < 6 && JIT_SAID.matcher(raw).find()) jitSaid.add("编译 bpf 程序：" + cut(raw.substring(raw.indexOf("um_bpf_jit: ") + 12), 160));
      boolean hit = false;
      for (String k : KEYS) {
        if (raw.contains(k)) {
          hit = true;
          break;
        }
      }
      if (!hit) return;
      String text = raw.substring(Math.min(body, raw.length()));
      total++;
      if (head.size() < HEAD) {
        head.add(text);
      } else {
        tail.addLast(text);
        if (tail.size() > TAIL) tail.removeFirst();
      }
      boolean isBpfloader = raw.contains("bpfloader") || raw.contains("netbpfload");
      if (isBpfloader) {
        Matcher m = EXIT.matcher(raw);
        if (m.find()) {
          String code = ("killed by signal".equals(m.group(1)) ? "信号 " : "") + m.group(2);
          int[] c = exits.get(code);
          if (c == null) exits.put(code, c = new int[1]);
          c[0]++;
          exitLine = cut(text, 200);
          Matcher w = WAIT.matcher(raw);
          exitWait = w.find() ? trimZeros(w.group(1)) : null;
        }
        Matcher t = CMD_TOOK.matcher(raw);
        if (t.find()) {
          if ("failed".equals(t.group(2))) cmdFailMs = t.group(1);
          else cmdTookMs = t.group(1);
        }
        if (raw.contains("transferring control to platform bpfloader")) transferred = true;
        // 重启的证据：reboot,bpfloader-failed，或带 bpfloader / netbpfload 名字的 reboot_on_failure（别的服务如 vold 的 reboot_on_failure 不算：正常关机时也会打）
        if (raw.contains("bpfloader-failed") || (raw.contains("reboot_on_failure") && raw.contains("fail"))) rebootBpf++;
      }
      if (raw.contains("Kernel eBPF JIT")) {
        jitFail++;
        Matcher m = JIT_PATH.matcher(raw);
        if (jitFirst == null && m.find()) jitFirst = m.group(1);
      }
      if (raw.contains("CRITICAL FAILURE")) critical++;
      if (raw.contains("sys.powerctl")) powerctl++;
      Matcher l = LOADED.matcher(raw);
      if (l.find()) loadedMs = l.group(1);
      // vinit 自己打的「「exec_start bpfloader」→「setprop bpf.progs_loaded 1」」不是 bpfloader 成功
      if (PROGS.matcher(raw).find() && !raw.contains("「") && !raw.contains("→")) progsLoaded = true;
      if (raw.contains("已跳过 exec_start bpfloader")) skipLine = cut(text, 160);
      if (raw.contains("vm.bpf_skip=1") && raw.contains("没有跳过")) skipFailed = true;
    }

    /** 20.153000 → 20.153，3.000000 → 3（init 打的秒数带 6 位小数） */
    private static String trimZeros(String v) {
      if (v.indexOf('.') < 0) return v;
      int e = v.length();
      while (e > 0 && v.charAt(e - 1) == '0') e--;
      if (e > 0 && v.charAt(e - 1) == '.') e--;
      return v.substring(0, e);
    }

    /** 退出码的含义：给第一次看到的人一句话 */
    static String meaning(String code) {
      switch (code) {
        case "0": return "成功";
        case "38": return "据 LineageOS 镜像的源码推测：netbpfload 的 loadAllObjects 失败（安卓 16 QPR2 起，失败后先 sleep 20 秒再 return 38，init 因 reboot_on_failure 重启整机）";
        case "2": return "据源码推测：netbpfload 失败（安卓 15 到 16 QPR1 的写法，先 sleep 20 秒再 return 2）";
        default: return code.startsWith("信号") ? "被信号杀掉" : "不是 0：bpfloader 失败";
      }
    }

    /** culprit：让 init 重启的服务（{@link Reboots#culprit}），没有是 null */
    List<String> lines(String culprit) {
      List<String> l = new ArrayList<>(jitSaid);
      if (total == 0) {
        l.add("（日志里没有 bpfloader / NetBpfLoad / sys.powerctl 的行：这次开机没走到 load-bpf-programs，或日志里没有 init 写的 kmsg）");
        if (skipLine != null) l.add("应急开关：vm.bpf_skip=1 开着（不是修复）：" + skipLine);
        if (jitOffLine != null) l.add("注意：" + jitOffLine + "（补丁 0074 的开关被关了）");
        return l;
      }
      // 退出码：专门一行
      if (exits.isEmpty()) {
        l.add("bpfloader exit code：没出现（没有 init 报 bpfloader 退出的行；还没跑完、被 vm.bpf_skip 跳过，或日志被截掉了）");
      } else {
        StringBuilder sb = new StringBuilder("bpfloader exit code：");
        int i = 0;
        for (Map.Entry<String, int[]> e : exits.entrySet()) {
          sb.append(i++ > 0 ? "，" : "").append(e.getKey()).append(e.getValue()[0] > 1 ? " ×" + e.getValue()[0] : "");
        }
        l.add(sb.toString());
        String last = null;
        for (String k : exits.keySet()) last = k;
        l.add("  " + last + " = " + meaning(last) + (exitWait != null ? "；最后一次 init 等了 " + exitWait + " 秒" : ""));
        if (exitLine != null) l.add("  " + exitLine);
      }
      boolean bad = false;
      for (String k : exits.keySet()) bad |= !k.equals("0");
      if (cmdFailMs != null) {
        bad = true;
        l.add("init 报 exec_start bpfloader 用了 " + cmdFailMs + " ms 后失败（init 自己的 and failed 行，比 exit code 更早、更稳的失败证据）");
      }
      // 根因线索
      if (jitFail > 0) {
        l.add("根因线索：Kernel eBPF JIT failure ×" + jitFail + (jitFirst != null ? "，第一个 " + cut(jitFirst, 80) : "")
            + "（安卓 16 要求 jited_prog_len 非 0；我们的 JIT 平时关着，内核补丁 0074 报非零长度，内核参数 um_bpf_jited_len=0 关掉它）");
      } else if (bad || critical > 0) {
        l.add("根因线索：没有 Kernel eBPF JIT failure 的行（失败不是 JIT 检查：看下面的 verifier / BTF / kfunc / BPF_PROG_LOAD 行，再看 LibBpfLoader）");
      }
      if (critical > 0) l.add("CRITICAL FAILURE LOADING BPF PROGRAMS ×" + critical + "（netbpfload 的 loadAllObjects 失败，之后 sleep 20 秒）");
      if (jitOffLine != null) l.add("注意：" + jitOffLine + "（补丁 0074 的开关被关了）");
      // 重启
      if (rebootBpf > 0) {
        l.add("init 因 bpfloader 重启：是（reboot_on_failure / bpfloader-failed 共 " + rebootBpf + " 行；sys.powerctl 共 " + powerctl + " 行）");
      } else if (culprit != null) {
        l.add("init 因 bpfloader 重启：不是，是服务 " + culprit + " 失败引起的（见最前面的「谁引起的重启」）");
      } else {
        l.add("init 因 bpfloader 重启：没看到 reboot_on_failure / bpfloader-failed 的行" + (powerctl > 0 ? "（有 " + powerctl + " 行 sys.powerctl，看下面是不是别的原因的关机 / 重启）" : ""));
      }
      // 成功
      StringBuilder ok = new StringBuilder();
      if (loadedMs != null) ok.append("Loaded total objects took ").append(loadedMs).append(" ms；");
      if (transferred) ok.append("transferring control to platform bpfloader；");
      if (progsLoaded && skipLine == null) ok.append("bpf.progs_loaded=1；");  // 应急开关开着时它是 vinit 放行的，不是 bpfloader 成功
      if (cmdTookMs != null) ok.append("init 的 exec_start bpfloader 用了 ").append(cmdTookMs).append(" ms；");
      l.add("bpf 加载成功的迹象：" + (ok.length() == 0 ? "没看到（没有 Loaded total objects / bpf.progs_loaded=1）" : ok.substring(0, ok.length() - 1)));
      if (skipLine != null) {
        l.add(skipFailed
            ? "应急开关：vm.bpf_skip=1 开着，但 vinit 在 init 的 rc 里没找到 exec_start bpfloader，没有跳过（init 的写法变了）：" + skipLine
            : "应急开关：vm.bpf_skip=1 开着（不是修复：bpfloader 没跑，没有 bpf map / prog，联网多半不可用）：" + skipLine);
      } else {
        l.add("应急开关 vm.bpf_skip：没开（开发与测试「跳过 bpf 加载」，默认关）");
      }
      // 原始行：头几行和最后几行
      l.add("相关行共 " + total + " 行，" + (total > HEAD + TAIL ? "头 " + HEAD + " 行和最后 " + TAIL + " 行" : "全部") + "：");
      for (String s : head) l.add("  " + cut(s, 170));
      if (total > HEAD + tail.size()) l.add("  ……（中间 " + (total - HEAD - tail.size()) + " 行略）");
      for (String s : tail) l.add("  " + cut(s, 170));
      return l;
    }
  }

  // ---------------------------------------------------------------- 现场

  /** 现场段给摘要放的字数（约）；VmEngine 按它给摘要留余地（它加上别的段的余地不超过 MAX_CHARS 的一半） */
  public static final int SCENE_BUDGET = 5500;

  /**
   * 「现场」：自动诊断和「Settings 复现并抓崩溃」在虚拟机控制台里打出来的分段输出，格式
   * <pre>
   * ==现场开始[:标签]==
   * ==现场:名字==
   * （这一段的内容）
   * ==现场结束[:标签]==
   * </pre>
   * 这些行不写进 last.log（不然「最后 120 行」全是它），收进这里，摘要最前面按字数预算放一段。
   * 现场进行中控制台上夹进来的别的行（内核行、audit/avc、init/logd 等服务的输出、重启和内核 panic、命令回显、提示符）不收，
   * feed 返回 false 让调用方照常写 last.log、认阶段：要是它们被吞掉，现场期间的 zygote 崩溃、panic 就记不下来了。
   * 同名的段后来的盖掉先来的（后来的是空的就不盖）。收集和读取在不同线程，所以都 synchronized。
   */
  public static final class Scene {
    /** {名字, 标题, 模式（H = 留开头，T = 留结尾，M = 头尾都留）}，按放进摘要的优先顺序 */
    static final String[][] SECTIONS = {
      {"vintf", "VINTF 兼容性", "H"}, {"repro", "Settings 复现", "H"}, {"control", "DeskClock 对照", "H"}, {"crash", "崩溃缓冲", "M"},
      {"events", "am 事件", "T"}, {"dropbox", "dropbox 与 tombstone", "M"}, {"focus", "窗口焦点", "H"}, {"meta", "系统属性", "H"},
      {"crashcount", "崩溃计数", "H"}, {"main", "main/system 相关行", "T"}, {"dmesg", "内核日志", "T"},
    };
    // 手动抓的脚本（vmscene.sh）每段输出的上限和这里对齐：多出来的反正放不进摘要
    private static final int[] CAP = {1400, 600, 250, 3000, 800, 1500, 450, 750, 350, 900, 700};
    /** 只有自动诊断跑过时，预期有的段 */
    private static final String AUTO = "vintf meta focus crashcount";
    private static final int MAX_RAW = 12000;
    static final String TAG_MANUAL = "手动";

    private boolean in, manual, any;
    /** 当前这次的标签；上一次（同标签）没等到结束标记就是 incompleteTag，同标签的再收完一次才清掉 */
    private String runTag = "", incompleteTag;
    private String cur;
    private final StringBuilder buf = new StringBuilder();
    private final LinkedHashMap<String, String> got = new LinkedHashMap<>();
    private int endSeq;
    private String endTag = "";

    /** 一行控制台输出：是现场的（标记、或标记之间的内容）就收下，返回 true；不是返回 false，调用方照常处理 */
    public synchronized boolean feed(String line) {
      String t = line.trim();
      if (t.startsWith("==现场") && t.endsWith("==") && t.indexOf("$(") < 0) {
        String rest = t.substring(4, t.length() - 2);
        String tag = "";
        int c = rest.indexOf(':');
        if (c >= 0) {
          tag = rest.substring(c + 1);
          rest = rest.substring(0, c);
        }
        if (rest.isEmpty() && c == 0 && !tag.isEmpty()) {  // ==现场:名字==
          if (!in) return false;
          close();
          cur = tag;
          return true;
        }
        if (rest.equals("开始")) {
          if (in) {
            close();
            incompleteTag = runTag;  // 上一次没等到结束标记
          }
          in = any = true;
          runTag = tag;
          cur = null;
          if (tag.equals(TAG_MANUAL)) manual = true;
          return true;
        }
        if (rest.equals("结束") && in) {
          close();
          in = false;
          if (tag.equals(incompleteTag)) incompleteTag = null;
          endTag = tag;
          endSeq++;
          return true;
        }
        return false;
      }
      if (!in) return false;
      // 现场进行中夹进来的别的行不是现场的：audit/avc 刷屏任何一段都不收；内核自己的行（"[  12.3] ..."）只有内核日志那一段本来就长这样
      if (line.contains("avc:") || line.contains("audit(")) return false;
      if (tsEnd(line, 0) >= 0) {
        if (!"dmesg".equals(cur)) return false;
      } else if (chatter(line)) {
        return false;
      }
      if (cur != null && buf.length() < MAX_RAW) buf.append(line).append('\n');
      return true;
    }

    private static final String[] CHATTER_START = {
      "logd: ", "init: ", "libprocessgroup: ", "servicemanager: ", "hwservicemanager: ", "apexd: ", "vmnet: ", "vold: ", "ueventd: ",
      "netd: ", "lmkd: ", "cohost: ", "cohost_exec_flush", "KernelSU: ", "audit: ", "binder: ", "BpBinder: ", "AidlLazyServiceRegistrar: ", "reboot: ", "Kernel panic", "BUG: ", "Oops", "console:/", "> ",
    };

    /**
     * 现场进行中控制台上夹进来的、不是现场输出的行：服务自己打的日志（没有内核时间戳，行首是「名字: 」）、命令回显（$( 和 grep - 是
     * 键入的命令里才有的）、shell 的提示符。logcat 的行（以「月-日 时:分:秒.毫秒」开头）是现场的，不在这里挡。
     */
    static boolean chatter(String line) {
      if (line.contains("$(") || line.contains("grep -")) return true;
      if (logcatLine(line)) return false;
      for (String p : CHATTER_START) if (line.startsWith(p)) return true;
      return line.contains("console:/ ") || line.contains("Kernel panic") || line.contains("Oops:");
    }

    /** "12-12 10:00:00.000 ..."（logcat threadtime 的行首） */
    private static boolean logcatLine(String s) {
      return s.length() > 18 && s.charAt(2) == '-' && s.charAt(5) == ' ' && s.charAt(8) == ':' && s.charAt(11) == ':' && s.charAt(14) == '.'
          && Character.isDigit(s.charAt(0)) && Character.isDigit(s.charAt(17));
    }

    private void close() {
      if (cur != null) {
        String text = buf.toString().trim();
        if (!text.isEmpty() || !got.containsKey(cur)) got.put(cur, text);
      }
      cur = null;
      buf.setLength(0);
    }

    /** 等不到结束标记（看门狗超时）：已经收到的留着，摘要里标「没收完」 */
    public synchronized void abort() {
      if (!in) return;
      close();
      in = false;
      incompleteTag = runTag;
    }

    public synchronized void clear() {
      in = manual = any = false;
      runTag = "";
      incompleteTag = null;
      cur = null;
      buf.setLength(0);
      got.clear();
    }

    /** 结束标记收到过几次、最后一次的标签（调用方对比前后值，知道自己等的那次有没有结束） */
    public synchronized int endSeq() {
      return endSeq;
    }

    public synchronized String endTag() {
      return endTag;
    }

    public synchronized boolean running() {
      return in;
    }

    /** 摘要里的「现场」一段（budget 字左右）；一次都没抓过返回 null（不放空标题） */
    public synchronized String section(int budget) {
      if (!any) return null;
      StringBuilder out = new StringBuilder("==现场==\n");
      if (in || incompleteTag != null) out.append("（没收完）\n");
      int left = budget - out.length();
      for (int i = 0; i < SECTIONS.length; i++) {
        String name = SECTIONS[i][0];
        String text = got.get(name);
        if (text == null && in && name.equals(cur)) text = buf.toString().trim();  // 正在收的这一段
        if (text == null) {
          if (manual || (" " + AUTO + " ").contains(" " + name + " ")) {
            String miss = "（没抓到：" + name + "）\n";
            out.append(miss);
            left -= miss.length();
          }
          continue;
        }
        String head = "--" + name + "：" + SECTIONS[i][1] + "--\n";
        int take = Math.min(CAP[i], left - head.length() - 1);
        if (take < 120) {
          out.append("（篇幅不够，略：").append(name).append("）\n");
          continue;
        }
        String body = text.isEmpty() ? "（没有匹配的行）" : fitLines(text, take, SECTIONS[i][2].charAt(0));
        out.append(head).append(body).append('\n');
        left -= head.length() + body.length() + 1;
      }
      return out.toString();
    }

    /** 压到 max 字以内：mode H 留开头、T 留结尾、M 头 40% 尾 60%、N 头 25% 尾 75% */
    static String fitLines(String text, int max, char mode) {
      String[] ls = text.split("\n", -1);
      for (int i = 0; i < ls.length; i++) ls[i] = cut(ls[i], 240);
      int total = 0;
      for (String l : ls) total += l.length() + 1;
      if (total <= max) return String.join("\n", ls);
      int room = Math.max(60, max - 24);
      int h = mode == 'H' ? room : mode == 'T' ? 0 : mode == 'N' ? room / 4 : room * 4 / 10;
      int tl = mode == 'H' ? 0 : room - h;
      int a = 0, used = 0;
      while (a < ls.length && used + ls[a].length() + 1 <= h) used += ls[a++].length() + 1;
      int b = ls.length, usedT = 0;
      while (b > a && usedT + ls[b - 1].length() + 1 <= tl) usedT += ls[--b].length() + 1;
      if (a >= b) b = a;
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < a; i++) sb.append(ls[i]).append('\n');
      sb.append("（").append(a == 0 ? "前面" : b == ls.length ? "后面" : "中间").append("略 ").append(b - a).append(" 行）");
      for (int i = b; i < ls.length; i++) sb.append('\n').append(ls[i]);
      return sb.toString();
    }
  }

  // ---------------------------------------------------------------- 画面流畅度

  /**
   * 画面流畅度段给摘要放的字数（约）；VmEngine 把它算进给摘要留的余地。
   * 每段客户机 + 渲染器 + 手机侧约 3300 字，三个动作段加 idle 和 meta 约 11000，再加三行读法，所以放 11500；
   * 为了总长放得下，有这一段时现场段只给 {@link #SCENE_BUDGET_WITH_SMOOTH}（见 VmEngine.digestNow）。
   */
  public static final int SMOOTH_BUDGET = 11500;
  /** 摘要里有「画面流畅度」时，现场段只留这么多字（现场的头几段：VINTF 和复现） */
  public static final int SCENE_BUDGET_WITH_SMOOTH = 2500;

  /**
   * 「画面流畅度」：App 的「测流畅度」在虚拟机里跑 vmsmooth.sh，控制台打出分段输出，格式
   * <pre>
   * ==流畅开始:手动==
   * ==流畅:名字==
   * （这一段客户机里量到的）
   * ==流畅动作:动作:秒:段名==     （给 App 看的暗号，这里不收内容）
   * ==流畅结束:手动==
   * </pre>
   * 和 {@link Scene} 一样：这些行不写进 last.log，收进这里；每一段另外由 App 补上两块——渲染器（主机侧）的统计和手机侧的探针
   * （{@link #put}）。摘要里这一段放在「现场」后面、「启动信息」前面，最前面三行写怎么读这些数字。
   * 收集和读取在不同线程，所以都 synchronized。
   */
  public static final class Smooth {
    /** {段名, 标题}，按放进摘要的顺序；meta 单独放最前面 */
    static final String[][] SEGMENTS = {
      {"idle", "主页静止"}, {"hswipe", "桌面横滑"}, {"drawer", "应用抽屉竖滑"}, {"settings", "Settings 列表竖滑"},
    };
    static final String[] LEGEND = {
      "读法：T=一帧从该出现到画完（毫秒），G=相邻两帧该出现的间隔（理想=一个周期，2 倍=丢了一帧），P=相邻两次真正呈现的间隔；T/G/P/L 只是这一段最后约 120 帧（约 2 秒，p99 约等于最大值），「帧 N 卡顿」那一行才是整段 10 秒；渲染器行里是主机收到合成/送显指令的间隔分档。",
      "判断：T 的 p50 超过一个周期、或 G 里 2 倍/3 倍很多，又伴随每帧切换/系统调用多、客户机每往返耗时长 → 客户机出帧慢；G 基本是 1 倍但合成到达间隔不匀、刷新率在跳 → 显示节奏。",
      "线程挤在 0–3 核或低频、排队等得久 → 调度/降频；只有 max、p99 几帧高且有 rcReadColorBuffer 或着色器链接 → 尾部卡顿。T 的 p50 < 14 且 p99 < 33 排除第一种；到达间隔 16.7±3 ms 占 95% 以上排除节奏。",
    };
    private static final int MAX_RAW = 8000;
    // 一段的行按「能分清出帧慢 / 调度 / 节奏」的顺序放（vmsmooth.sh 和 SmoothProbe.end 都是这个顺序），超出上限从后面略
    private static final int CAP_META = 600, CAP_GUEST = 1300, CAP_HOST = 1500, CAP_PHONE = 950;
    /** 静止那一段没有帧，只留速率、T、SF；渲染器和手机侧留空闲时的消耗 */
    private static final int CAP_IDLE_GUEST = 500, CAP_IDLE_HOST = 600, CAP_IDLE_PHONE = 600;
    /** 一行超过这么长就在分隔符处拆成几行（拆完每行都在 fitLines 的 240 字单行上限以内，尾巴不会被整个切掉） */
    private static final int WRAP = 140;
    /** 预算再紧，每块文字也至少给这么多字 */
    private static final int MIN_TAKE = 100;
    static final String TAG_MANUAL = "手动";

    private boolean in, any;
    private String runTag = "", incompleteTag;
    private String cur;
    private String note;
    private final StringBuilder buf = new StringBuilder();
    private final LinkedHashMap<String, String> got = new LinkedHashMap<>();
    private final HashMap<String, String> host = new HashMap<>(), phone = new HashMap<>();
    private int endSeq;
    private String endTag = "";

    /** 一行控制台输出：是这次测量的（标记、或标记之间的内容）就收下，返回 true；不是返回 false，调用方照常处理 */
    public synchronized boolean feed(String line) {
      String t = line.trim();
      if (t.startsWith("==流畅") && t.endsWith("==") && t.length() > 6 && t.indexOf("$(") < 0) {
        String rest = t.substring(4, t.length() - 2);
        String tag = "";
        int c = rest.indexOf(':');
        if (c >= 0) {
          tag = rest.substring(c + 1);
          rest = rest.substring(0, c);
        }
        if (rest.isEmpty() && c == 0 && !tag.isEmpty()) {  // ==流畅:名字==
          if (!in) return false;
          close();
          cur = tag;
          return true;
        }
        if (rest.equals("开始")) {
          if (in) {
            close();
            incompleteTag = runTag;
          }
          in = any = true;
          runTag = tag;
          cur = null;
          got.clear();
          host.clear();
          phone.clear();
          return true;
        }
        if (rest.equals("动作")) return in;  // 给 App 的暗号，内容不收
        if (rest.equals("结束") && in) {
          close();
          in = false;
          if (tag.equals(incompleteTag)) incompleteTag = null;
          endTag = tag;
          endSeq++;
          return true;
        }
        return false;
      }
      if (!in) return false;
      if (line.contains("avc:") || line.contains("audit(") || tsEnd(line, 0) >= 0 || Scene.chatter(line)) return false;
      if (cur != null && buf.length() < MAX_RAW) buf.append(line).append('\n');
      return true;
    }

    private void close() {
      if (cur != null) {
        String text = buf.toString().trim();
        if (!text.isEmpty() || !got.containsKey(cur)) got.put(cur, text);
      }
      cur = null;
      buf.setLength(0);
    }

    /** App 补一块：kind 'h' = 渲染器（主机侧）统计，'p' = 手机侧探针；seg 是段名（idle / hswipe / drawer / settings） */
    public synchronized void put(String seg, char kind, String text) {
      if (seg == null || text == null) return;
      any = true;
      // 渲染器的统计是一整行很长的字，用「；」隔开；拆成多行，压缩时才能按行留头留尾，不会把一行从中间截掉
      (kind == 'h' ? host : phone).put(seg, kind == 'h' ? text.trim().replace("；", "\n") : text.trim());
    }

    /** 提醒一句（比如「开机不满 10 分钟」），放在读法后面；null = 没有 */
    public synchronized void setNote(String n) {
      note = n;
    }

    /** 等不到结束标记（看门狗超时）：已经收到的留着，摘要里标「没收完」 */
    public synchronized void abort() {
      if (!in) return;
      close();
      in = false;
      incompleteTag = runTag;
    }

    public synchronized void clear() {
      in = any = false;
      runTag = "";
      incompleteTag = null;
      cur = null;
      note = null;
      buf.setLength(0);
      got.clear();
      host.clear();
      phone.clear();
    }

    public synchronized int endSeq() {
      return endSeq;
    }

    public synchronized String endTag() {
      return endTag;
    }

    public synchronized boolean running() {
      return in;
    }

    private static final class Part {
      final String head, text, mode;
      final int cap;
      int take;

      Part(String head, String text, int cap, String mode) {
        this.head = head;
        this.text = text;
        this.cap = cap;
        this.mode = mode;
      }
    }

    /**
     * 太长的行在「；」「;」「、」后面拆成几行（每行尽量塞满到 {@link #WRAP} 字）：一行里挤了很多项（每个线程、每个调用）时，
     * 单行 240 字的上限和按行留头留尾的压缩才不会把后半截整个丢掉。短的行不动。
     */
    static String wrap(String text) {
      if (text == null || text.length() <= WRAP) return text;
      StringBuilder out = new StringBuilder();
      for (String l : text.split("\n", -1)) {
        if (out.length() > 0) out.append('\n');
        if (l.length() <= WRAP) {
          out.append(l);
          continue;
        }
        int lineStart = out.length();
        int from = 0;
        for (int i = 0; i < l.length(); i++) {
          char c = l.charAt(i);
          boolean last = i == l.length() - 1;
          if (c != '；' && c != ';' && c != '、' && !last) continue;
          String piece = l.substring(from, i + 1);
          from = i + 1;
          if (out.length() - lineStart + piece.length() > WRAP && out.length() > lineStart) {
            out.append('\n');
            lineStart = out.length();
          }
          out.append(piece);
        }
      }
      return out.toString();
    }

    /**
     * 脚本打的动作暗号「==流畅动作:动作:秒:段名==」→ {动作, 秒（夹在 0..60 之内的整数字符串）, 段名（可为空）}；
     * 不是暗号、命令回显（带 $(）、秒不是数字都返回 null。
     */
    public static String[] actionOf(String line) {
      if (line == null) return null;
      String t = line.trim();
      String pre = "==流畅动作:";
      if (!t.startsWith(pre) || !t.endsWith("==") || t.length() < pre.length() + 2 || t.indexOf("$(") >= 0) return null;
      String[] f = t.substring(pre.length(), t.length() - 2).split(":", -1);
      if (f.length < 2) return null;
      int sec;
      try {
        sec = Math.max(0, Math.min(60, Integer.parseInt(f[1].trim())));
      } catch (NumberFormatException e) {
        return null;
      }
      return new String[] {f[0], String.valueOf(sec), f.length > 2 ? f[2].trim() : ""};
    }

    /** 摘要里的「画面流畅度」一段（budget 字左右）；一次都没测过返回 null（不放空标题） */
    public synchronized String section(int budget) {
      if (!any) return null;
      StringBuilder out = new StringBuilder("==画面流畅度==\n");
      for (String l : LEGEND) out.append(l).append('\n');
      if (note != null) out.append("注意：").append(note).append('\n');
      if (in || incompleteTag != null) out.append("（没收完）\n");
      List<Part> parts = new ArrayList<>();
      String meta = cur != null && cur.equals("meta") ? buf.toString().trim() : got.get("meta");
      parts.add(new Part("--meta：系统和显示--\n", wrap(meta), CAP_META, "H"));
      for (String[] sg : SEGMENTS) {
        String n = sg[0];
        String guest = n.equals(cur) ? buf.toString().trim() : got.get(n);
        if (n.equals("settings") && got.containsKey("launch") && !got.get("launch").isEmpty())
          guest = got.get("launch") + (guest == null ? "" : "\n" + guest);
        if (guest == null && host.get(n) == null && phone.get(n) == null) {  // 这一段整个没测
          parts.add(new Part("--" + n + "：" + sg[1] + "--\n", null, 0, "H"));
          continue;
        }
        boolean idle = n.equals("idle");
        parts.add(new Part("--" + n + "：" + sg[1] + "--\n客户机：\n", wrap(guest), idle ? CAP_IDLE_GUEST : CAP_GUEST, "H"));
        parts.add(new Part("渲染器（主机侧）：\n", wrap(host.get(n)), idle ? CAP_IDLE_HOST : CAP_HOST, "N"));
        parts.add(new Part("手机侧：\n", wrap(phone.get(n)), idle ? CAP_IDLE_PHONE : CAP_PHONE, "H"));
      }
      int fixed = out.length();
      for (Part p : parts) {
        fixed += p.head.length() + 24;
        if (p.text != null) p.take = Math.min(p.text.length() + 1, p.cap);  // 先按各自需要的算（整段放得下就不压缩）
      }
      // 字数不够时「注水」：短的块拿够自己要的，长的块共用剩下的，不是按比例把所有块都砍一刀（本来就短的块不该被砍）
      int avail = budget - fixed;
      long need = 0;
      for (Part p : parts) need += p.take;
      if (need > avail) {
        int lo = MIN_TAKE, hi = 0;
        for (Part p : parts) hi = Math.max(hi, p.take);
        while (lo < hi) {  // 最大的水位 L，使 sum(min(take, L)) <= avail
          int mid = (lo + hi + 1) / 2;
          long sum = 0;
          for (Part p : parts) sum += Math.min(p.take, mid);
          if (sum <= avail) lo = mid;
          else hi = mid - 1;
        }
        for (Part p : parts) p.take = Math.min(p.take, lo);
      }
      for (Part p : parts) {
        out.append(p.head);
        if (p.text == null) out.append(p.head.endsWith("客户机：\n") ? "（没收到）" : "（没测）").append('\n');
        else if (p.text.isEmpty()) out.append("（没有内容）\n");
        else out.append(Scene.fitLines(p.text, p.take, p.mode.charAt(0))).append('\n');
      }
      return out.toString();
    }
  }

  // ---------------------------------------------------------------- GPU 直通探路

  /** 摘要里「GPU 直通探路」一段给的字数（约）；VmEngine 把它算进给摘要留的余地 */
  public static final int GPU_BUDGET = 4600;

  /**
   * 「GPU 直通探路」：App 的「GPU 直通 G0 探路」（{@link GpuProbe}）收到的 G0 行，格式
   * <pre>G0 &lt;PASS|FAIL|INFO|SKIP&gt; &lt;id&gt; key=value ...</pre>
   * 探针输出的是别人的进程里读到的东西，所以每行先清洗（只留可见 ASCII、「==」拆开、≤ 200 字），不会冒充摘要标题。
   * 分六块放：环境、kgsl、库、缓冲和 EGL、节点，和 G0B 一块（真实 ioctl 追踪、出图环路、dma-heap、内存斜坡；没跑过 G0B 就没有这一块，
   * 约 1600 字：未知 cmd / 被拒放最前，然后追踪总览和对着 10 us 门槛的转发开销估计、ioctl 表压成一行一个、各阶段稳态 kgsl 调用数、出图两遍的 latch 分位和释放计数）；
   * 每块失败 / 跳过的行放前面，字数不够时压缩的是后面的 INFO 行。
   * 放在「画面流畅度」后面、「启动信息」前面。没测过返回 null（不放空标题）。收集和读取在不同线程，所以 synchronized。
   */
  public static final class Gpu {
    static final String[] LEGEND = {
      "读法：PASS=通过 FAIL=失败 INFO=只记录；未测（G0B）：真实 ioctl 追踪、出图循环、内存斜坡、fence。"
    };
    /** 跑过 G0B 的读法：转发开销是估计（模型 v1，系数是占位），不是验收数字 */
    static final String[] LEGEND_G0B = {
      "读法：PASS=通过 FAIL=失败 INFO=只记录；G0B 的转发开销（est）是估计（model=v1，系数是占位），不是验收数字；trace.unknown / trace.verdict 要人工评审。"
    };
    private static final int MAX_LINES = 1000;
    /** 预算再紧，每块文字也至少给这么多字 */
    private static final int MIN_TAKE = 80;
    private static final int WRAP = 140;
    /** {标题, 上限}；块的顺序就是放进摘要的顺序 */
    private static final String[][] BLOCKS = {
      {"环境", "600"}, {"kgsl", "1300"}, {"库", "600"}, {"缓冲和 EGL", "700"}, {"节点", "300"}, {"G0B", "1700"},
    };
    private static final int G0B_BLOCK = 5;

    private final ArrayList<String> lines = new ArrayList<>();
    /** 这份结果是什么时候测的（「yyyy-MM-dd HH:mm」，空 = 不知道）和是不是别的系统版本测的 */
    private String when = "";
    private boolean staleBuild;

    /** 当前这份是不是跑过 G0B 的（有 trace.real 行） */
    public synchronized boolean hasG0b() {
      for (String l : lines) {
        if (l.startsWith("G0 ") && l.contains(" trace.real")) return true;
      }
      return false;
    }

    /** 记下结果的时间和是否来自别的系统版本（Build.FINGERPRINT 变了结论要重测）；每次 {@link #set} 会清掉 */
    public synchronized void setMeta(String time, boolean otherBuild) {
      when = time == null ? "" : GpuVerdict.sanitize(time);
      staleBuild = otherBuild;
    }

    /** 收一份探路输出：只收以「G0 」开头的行，每行清洗，最多 600 行；null / 空 / 没有 G0 行 = 清空 */
    public synchronized void set(String raw) {
      lines.clear();
      when = "";
      staleBuild = false;
      if (raw == null || raw.isEmpty()) return;
      for (String l : raw.split("\n", -1)) {
        if (lines.size() >= MAX_LINES) break;
        if (!l.startsWith("G0 ")) continue;
        String s = GpuVerdict.sanitize(l);
        if (s.length() > 3) lines.add(s);
      }
    }

    public synchronized void clear() {
      lines.clear();
      when = "";
      staleBuild = false;
    }

    public synchronized boolean isEmpty() {
      return lines.isEmpty();
    }

    /** 逐条明细的 id（量大、单条不要紧） */
    private static boolean isDetail(String id) {
      return id.startsWith("kgsl.prop.") || id.startsWith("kgsl.xperm.") || id.equals("lib.file") || id.equals("sys.inventory")
          || id.startsWith("kgsl.mem.matrix.") || id.startsWith("kgsl.wait.restart") || id.startsWith("heap.matrix.")
          || id.startsWith("trace.field.") || id.startsWith("trace.fdout.") || id.startsWith("trace.mmap.") || id.startsWith("trace.open.")
          || id.equals("trace.appfilter") || id.equals("trace.type") || id.equals("trace.block") || id.equals("trace.tbi") || id.equals("trace.stackfree");
    }

    /** G0B 里要人看的（最前）：追踪总览、对着门槛的转发开销、初判 */
    private static boolean isTop(String id) {
      return id.equals("trace.real") || id.equals("trace.cost") || id.equals("trace.fwd") || id.equals("trace.verdict") || id.equals("trace.stage");
    }

    /** 比总览还靠前：未知 cmd、被拒（SELinux 收窄的直接证据，才是要人看的） */
    private static boolean isHot(String id) {
      return id.startsWith("trace.unknown.") || id.startsWith("trace.denied.");
    }

    private static int blockOf(String id) {
      if (id.startsWith("trace.") || id.startsWith("surf.") || id.startsWith("heap.") || id.startsWith("mem.ramp") || id.equals("surf.stage")) return G0B_BLOCK;
      if (id.startsWith("kgsl.")) return 1;
      if (id.equals("lib.props")) return 0;
      if (id.startsWith("lib.")) return 2;
      if (id.startsWith("egl.") || id.startsWith("vk.") || id.startsWith("asurf.") || id.startsWith("ahb.")) return 3;
      if (id.equals("dev.inventory") || id.equals("sys.inventory")) return 4;
      return 0;  // env.* dev.build display.modes jni.* exe.* guard done 等
    }

    /** 太长的行在空格处拆成几行（续行缩进两格），单行 240 字的上限和按行留头留尾的压缩才不会把后半截丢掉 */
    static String wrapSpaces(String text) {
      if (text == null || text.length() <= WRAP) return text;
      StringBuilder out = new StringBuilder();
      for (String l : text.split("\n", -1)) {
        if (out.length() > 0) out.append('\n');
        if (l.length() <= WRAP) {
          out.append(l);
          continue;
        }
        StringBuilder cur = new StringBuilder();
        for (String tok : l.split(" ", -1)) {
          if (cur.length() > 0 && cur.length() + 1 + tok.length() > WRAP) {
            out.append(cur).append('\n');
            cur.setLength(0);
            cur.append("  ").append(tok);
          } else {
            if (cur.length() > 0) cur.append(' ');
            cur.append(tok);
          }
        }
        out.append(cur);
      }
      return out.toString();
    }

    private static String tok(String line, String key) {
      String p = key + "=";
      int at = line.indexOf(" " + p);
      if (at < 0) return "";
      int from = at + 1 + p.length(), to = line.indexOf(' ', from);
      return to < 0 ? line.substring(from) : line.substring(from, to);
    }

    /** 「<数>」+ 单位；空 = 没有这个键（不输出） */
    private static String withUnit(String v, String unit) {
      return v.isEmpty() ? "" : v + unit;
    }

    /**
     * trace.cmd.NN（一个 cmd 一行 12 个键）压成一行一个：{@code ioctl GPU_COMMAND n=240 p50=3.1us p99=21us err=0 sz=64}；
     * trace.phase.<名> 压成 {@code phase gl_iter n=20 kgsl_p50=123 max=130 ms_p50=4.2}。别的行原样（去掉 "G0 " 由调用方做）。
     */
    static String condense(String id, String body) {
      try {
        if (id.startsWith("trace.cmd.")) {
          String cmd = tok(body, "cmd"), cls = tok(body, "cls");
          if (cmd.isEmpty()) return body;
          StringBuilder b = new StringBuilder("ioctl ").append(cmd);
          if (!cls.isEmpty() && !cls.equals("kgsl")) b.append('(').append(cls).append(')');
          b.append(" n=").append(tok(body, "n"));
          String e = tok(body, "err");
          if (!e.isEmpty() && !e.equals("0")) b.append(" err=").append(e);
          b.append(" p50=").append(withUnit(tok(body, "p50_us"), "us")).append(" p99=").append(withUnit(tok(body, "p99_us"), "us"));
          String sz = tok(body, "sz");
          if (!sz.isEmpty()) b.append(" sz=").append(sz);
          return b.toString();
        }
        if (id.startsWith("trace.phase.")) {
          StringBuilder b = new StringBuilder("phase ").append(id.substring("trace.phase.".length())).append(" n=").append(tok(body, "n"));
          String v = tok(body, "kgsl_p50");
          if (!v.isEmpty()) b.append(" kgsl_p50=").append(v);
          v = tok(body, "kgsl_max");
          if (!v.isEmpty()) b.append(" max=").append(v);
          v = tok(body, "ms_p50");
          if (!v.isEmpty()) b.append(" ms_p50=").append(v);
          return b.toString();
        }
      } catch (RuntimeException e) {
        // 压不了就原样
      }
      return body;
    }

    /** 摘要里的「GPU 直通探路」一段（budget 字左右）；没数据返回 null */
    public synchronized String section(int budget) {
      if (lines.isEmpty()) return null;
      String verdict = null;
      boolean g0bRan = false;
      StringBuilder[] bad = new StringBuilder[BLOCKS.length], hot = new StringBuilder[BLOCKS.length], top = new StringBuilder[BLOCKS.length],
          rest = new StringBuilder[BLOCKS.length], detail = new StringBuilder[BLOCKS.length];
      for (int i = 0; i < BLOCKS.length; i++) {
        bad[i] = new StringBuilder();
        hot[i] = new StringBuilder();
        top[i] = new StringBuilder();
        rest[i] = new StringBuilder();
        detail[i] = new StringBuilder();
      }
      for (String l : lines) {
        String[] t = l.split(" ", 4);
        if (t.length < 2) continue;
        if (t[1].equals("done")) {
          rest[0].append(l.substring(3)).append('\n');
          continue;
        }
        if (t.length < 3) continue;
        if (t[2].equals("verdict")) {
          verdict = l;
          continue;
        }
        int b = blockOf(t[2]);
        if (b == G0B_BLOCK) g0bRan = true;
        if (t[2].equals("trace.real")) g0bRan = true;
        boolean worse = t[1].equals("FAIL") || t[1].equals("SKIP");
        // 顺序：失败 / 跳过 > （G0B 块：未知 cmd、被拒、追踪总览和转发估计放最前）> 每项的结论行（kgsl.mem 的 INFO 也在这）>
        // 逐条明细（kgsl.prop.<名>、kgsl.xperm.<n>、lib.file、sys.inventory、trace.field 等）；
        // 字数不够时 fitLines 丢后面的，所以丢的是明细，不是 svm_identity 这类要紧的证据
        String body = l.substring(3);
        if (b == G0B_BLOCK && !worse && !isTop(t[2]) && !isHot(t[2]) && !isDetail(t[2])) body = condense(t[2], body);
        (worse ? bad[b] : b == G0B_BLOCK && isHot(t[2]) ? hot[b] : b == G0B_BLOCK && isTop(t[2]) ? top[b] : isDetail(t[2]) ? detail[b] : rest[b])
            .append(body).append('\n');
      }
      StringBuilder out = new StringBuilder("==GPU 直通探路==\n");
      String gate = "未知", scope = "G0A", why = "", route = "", complete = "", display = "", g0bv = "", fwd = "";
      if (verdict != null) {
        for (String tok : verdict.split(" ")) {
          int eq = tok.indexOf('=');
          if (eq <= 0) continue;
          String k = tok.substring(0, eq), v = tok.substring(eq + 1);
          if (k.equals("gate")) gate = v;
          else if (k.equals("scope")) scope = v;
          else if (k.equals("reason")) why = v.length() > 100 ? v.substring(0, 100) : v;
          else if (k.equals("routeH")) route = v;
          else if (k.equals("complete")) complete = v;
          else if (k.equals("display")) display = v;
          else if (k.equals("g0b")) g0bv = v;
          else if (k.equals("fwd")) fwd = v;
        }
      }
      int paren = gate.indexOf('(');
      if (paren > 0) {  // 旧格式（gate 后面带中文「(不完整)」，被清洗成 ???）
        gate = gate.substring(0, paren);
        complete = "0";
      }
      out.append("GpuGate=").append(gate);
      if (complete.equals("0")) out.append(" 不完整");
      out.append(" 范围=").append(scope);
      if (!when.isEmpty()) out.append(" 时间=").append(when);
      if (staleBuild) out.append(" 旧版本（系统版本变了，结论过期，要重测）");
      if (!why.isEmpty()) out.append(" 原因=").append(why);
      if (!route.isEmpty()) out.append(" routeH=").append(route);
      if (scope.equals("G0B")) {  // G0B 的判决行才有这三个；G0A 的 display 恒为 unmeasured，不显示
        if (!display.isEmpty()) out.append(" display=").append(display);
        if (!g0bv.isEmpty()) out.append(" g0b=").append(g0bv);
        if (!fwd.isEmpty()) out.append(" fwd=").append(fwd);
      }
      out.append('\n');
      for (String l : g0bRan ? LEGEND_G0B : LEGEND) out.append(l).append('\n');

      List<Smooth.Part> parts = new ArrayList<>();
      for (int i = 0; i < BLOCKS.length; i++) {
        if (i == G0B_BLOCK && !g0bRan) continue;  // 没跑过 G0B 就没有这一块（不放「没有」占字数）
        String text = (bad[i].toString() + hot[i] + top[i] + rest[i] + detail[i]).trim();
        parts.add(new Smooth.Part("--" + BLOCKS[i][0] + "--\n", text.isEmpty() ? "（没有）" : wrapSpaces(text), Integer.parseInt(BLOCKS[i][1]), "H"));
      }
      int fixed = out.length();
      for (Smooth.Part p : parts) {
        fixed += p.head.length() + 2;
        p.take = Math.min(p.text.length() + 1, p.cap);
      }
      // 字数不够时「注水」：短的块拿够自己要的，长的块共用剩下的（和 Smooth.section 同一个算法，这里拷一份，不动 Smooth）
      int avail = budget - fixed;
      long need = 0;
      for (Smooth.Part p : parts) need += p.take;
      if (need > avail) {
        int lo = MIN_TAKE, hi = 0;
        for (Smooth.Part p : parts) hi = Math.max(hi, p.take);
        while (lo < hi) {
          int mid = (lo + hi + 1) / 2;
          long sum = 0;
          for (Smooth.Part p : parts) sum += Math.min(p.take, mid);
          if (sum <= avail) lo = mid;
          else hi = mid - 1;
        }
        for (Smooth.Part p : parts) p.take = Math.min(p.take, lo);
      }
      for (Smooth.Part p : parts) out.append(p.head).append(Scene.fitLines(p.text, p.take, 'H')).append('\n');
      return out.toString();
    }
  }

  // ---------------------------------------------------------------- GPU 直通 G0C

  /** 摘要里「GPU 直通 G0C」一段给的字数（约）；VmEngine 把它算进给摘要留的余地 */
  public static final int GPU_C_BUDGET = 4400;

  /**
   * 「GPU 直通 G0C」：App 的「GPU 直通 G0C 测量」（{@link GpuProbeC}）收到的 G0 行（格式同 {@link Gpu}），不并入 {@link Gpu}（G0A / G0B 的摘要和判决不变）。
   * 结构：标题 + 一行总览 + 一行读法 + 五块（每帧调用 N、显存对象 BO、Vulkan、库 ABI、QTI 句柄）；块文字和中文读数由 {@link GpuVerdict.G0c#digestBlocks} 算，
   * 这里只排版：每块先放 FAIL / SKIP，再放要人看的，最后放明细；字数不够时同 {@link Gpu} 的「注水」分配，压缩的是明细。
   * 原始 ser.* / ext.NN / sh.* / qti.t.* / qti.map.* 不进摘要（只在 logs/gpu-g0c-*.txt 里）。探针输出是别人的进程里读到的东西：每行先清洗，不会冒充摘要标题。
   * 放在「GPU 直通探路」后面、「启动信息」前面。没测过（或收到的不是 G0C 的行）返回 null。收集和读取在不同线程，所以 synchronized。
   */
  public static final class GpuC {
    private static final int MAX_LINES = 1000;
    private static final int MIN_TAKE = 80;
    /** {标题, 上限}；块的顺序就是放进摘要的顺序 */
    private static final String[][] BLOCKS = {{"每帧调用 N", "1000"}, {"显存对象 BO", "550"}, {"Vulkan", "800"}, {"库 ABI", "850"}, {"QTI 句柄", "650"}};

    private final ArrayList<String> lines = new ArrayList<>();
    private String when = "";
    private boolean staleBuild;

    /** 记下结果的时间和是否来自别的系统版本；每次 {@link #set} 会清掉 */
    public synchronized void setMeta(String time, boolean otherBuild) {
      when = time == null ? "" : GpuVerdict.sanitize(time);
      staleBuild = otherBuild;
    }

    public synchronized String when() {
      return when;
    }

    public synchronized boolean staleBuild() {
      return staleBuild;
    }

    /** 收一份 G0C 输出：只收以「G0 」开头的行，每行清洗，最多 1000 行；null / 空 / 没有 G0 行 = 清空 */
    public synchronized void set(String raw) {
      lines.clear();
      when = "";
      staleBuild = false;
      if (raw == null || raw.isEmpty()) return;
      for (String l : raw.split("\n", -1)) {
        if (lines.size() >= MAX_LINES) break;
        if (!l.startsWith("G0 ")) continue;
        String s = GpuVerdict.sanitize(l);
        if (s.length() > 3) lines.add(s);
      }
    }

    public synchronized void clear() {
      lines.clear();
      when = "";
      staleBuild = false;
    }

    public synchronized boolean isEmpty() {
      return lines.isEmpty();
    }

    /** 摘要里的「GPU 直通 G0C」一段（budget 字左右）；没数据返回 null */
    public synchronized String section(int budget) {
      if (lines.isEmpty()) return null;
      try {
        Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(String.join("\n", lines));
        GpuVerdict.G0c.Result r = GpuVerdict.G0c.decide(m);
        if (r.reason.equals("no_g0c")) return null;  // 收到的不是 G0C 的输出：不放空标题
        String[] blocks = GpuVerdict.G0c.digestBlocks(m, r);
        StringBuilder out = new StringBuilder("==GPU 直通 G0C==\n");
        out.append("G0C=").append(GpuVerdict.G0c.gateZh(r));
        if (!when.isEmpty()) out.append(" 时间=").append(when);
        if (staleBuild) out.append(" 旧版本（系统版本变了，结论过期，要重测）");
        out.append(' ').append(GpuVerdict.G0c.overview(r)).append('\n');
        out.append(GpuVerdict.G0c.LEGEND).append('\n');
        List<Smooth.Part> parts = new ArrayList<>();
        for (int i = 0; i < BLOCKS.length; i++) {
          String text = blocks[i] == null ? "" : blocks[i].trim();
          parts.add(new Smooth.Part("--" + BLOCKS[i][0] + "--\n", text.isEmpty() ? "（没有）" : Gpu.wrapSpaces(text), Integer.parseInt(BLOCKS[i][1]), "H"));
        }
        int fixed = out.length();
        for (Smooth.Part p : parts) {
          fixed += p.head.length() + 2;
          p.take = Math.min(p.text.length() + 1, p.cap);
        }
        // 字数不够时「注水」：短的块拿够自己要的，长的块共用剩下的（和 Gpu.section 同一个算法）
        int avail = budget - fixed;
        long need = 0;
        for (Smooth.Part p : parts) need += p.take;
        if (need > avail) {
          int lo = MIN_TAKE, hi = 0;
          for (Smooth.Part p : parts) hi = Math.max(hi, p.take);
          while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            long sum = 0;
            for (Smooth.Part p : parts) sum += Math.min(p.take, mid);
            if (sum <= avail) lo = mid;
            else hi = mid - 1;
          }
          for (Smooth.Part p : parts) p.take = Math.min(p.take, lo);
        }
        for (Smooth.Part p : parts) out.append(p.head).append(Scene.fitLines(p.text, p.take, 'H')).append('\n');
        return out.toString();
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  // ---------------------------------------------------------------- GPU 直通 G2 自检

  /**
   * 「G2 自检」：虚拟机里 /kgslpt-selftest（android/gpu/kgslpt-selftest.c，vinit 在 vm.gpu.selftest 时起）打在控制台上的行，格式
   * <pre>G2 &lt;步骤&gt; &lt;PASS|FAIL|SKIP&gt; [key=value ...]
   * G2 done pass=&lt;n&gt; fail=&lt;n&gt; skip=&lt;n&gt;</pre>
   * 内核侧自检（/proc/kgslpt-test）的行也由程序原样转出（步骤名以 k. 开头）。{@link Builder#feed} 发现正文（去掉时间戳后）以 "G2 " 开头的行就交给 {@link #add}。
   * 只留最近一次运行：看到 {@code G2 begin} 就清空前面收的。行来自虚拟机里别人的进程，所以每行先清洗（只留可见 ASCII、「==」拆开、≤ 200 字），
   * 不会冒充摘要标题。放在「日志：…」那一行后面、「启动信息」前面，整节 ≤ {@link #G2_BUDGET} 字。
   * 不进 G0 判决（{@link GpuVerdict}）。
   */
  public static final class G2 {
    public static final int G2_BUDGET = 2600;
    public static final int MAX_LINES = 80;
    /** 「…（略 N 行）」那一行给的余地 */
    private static final int OMIT_RESERVE = 28;
    /** 结论「通过」要求都有 PASS 行的步骤（k.*、acl.fork、perf.loop 缺席不影响「通过」，它们的 FAIL 照样算失败） */
    static final String[] REQUIRED = {
      "begin", "open", "getprop.devinfo", "getprop.model", "ctx", "mem.alloc", "mem.mmap", "mem.identity", "mem.rw", "mem.free", "close",
      "proc.reconcile", "neg.unknown", "neg.mismatch", "neg.e2big", "neg.sizebytes", "neg.badptr",
    };
    /** 放在 PASS 行最前面的几行（人要先看的数字） */
    private static final String[] FIRST = {"perf.loop", "mem.identity", "mem.mmap", "getprop.devinfo", "getprop.model"};

    private static final class Ln {
      final String text, step, st;

      Ln(String text, String step, String st) {
        this.text = text;
        this.step = step;
        this.st = st;
      }
    }

    G2() {
    }

    private final ArrayList<Ln> lines = new ArrayList<>();
    private final HashMap<String, String> last = new HashMap<>();
    private int tp, tf, ts, dropped;
    private boolean any, done;
    private int dp = -1, df = -1, ds = -1;

    /** 清掉已收的（新的一次运行开始） */
    private void reset() {
      lines.clear();
      last.clear();
      tp = tf = ts = dropped = 0;
      any = done = false;
      dp = df = ds = -1;
    }

    /** 收一行：body 是去掉时间戳后、以 "G2 " 开头的正文；不是步骤行 / done 行的（状态词不对等）忽略 */
    public void add(String body) {
      if (body == null) return;
      String s = GpuVerdict.sanitize(body);
      if (!s.startsWith("G2 ")) return;
      String[] t = s.split(" ", 4);
      if (t.length < 2 || t[1].isEmpty()) return;
      String step = t[1];
      if (step.equals("done")) {
        if (!any) return;  // 没有 begin / 步骤行的孤立 done：不当一次运行
        done = true;
        dp = kvInt(s, "pass");
        df = kvInt(s, "fail");
        ds = kvInt(s, "skip");
        return;
      }
      if (t.length < 3) return;
      String st = t[2];
      if (!st.equals("PASS") && !st.equals("FAIL") && !st.equals("SKIP")) return;
      if (step.equals("begin")) reset();
      any = true;
      last.put(step, st);
      if (st.equals("PASS")) tp++;
      else if (st.equals("FAIL")) tf++;
      else ts++;
      Ln ln = new Ln(s, step, st);
      if (lines.size() < MAX_LINES) {
        lines.add(ln);
        return;
      }
      dropped++;
      if (st.equals("FAIL")) {
        // 满了：失败行比通过行重要，挤掉最后一条 PASS 行（没有 PASS 行可挤就算丢了这条）
        for (int i = lines.size() - 1; i >= 0; i--) {
          if (lines.get(i).st.equals("PASS")) {
            lines.remove(i);
            lines.add(ln);
            return;
          }
        }
      }
    }

    /** s 里 " key=<整数>" 的值；没有 -1 */
    private static int kvInt(String s, String key) {
      String k = " " + key + "=";
      int i = s.indexOf(k);
      if (i < 0) return -1;
      i += k.length();
      int e = i;
      while (e < s.length() && s.charAt(e) >= '0' && s.charAt(e) <= '9' && e - i < 9) e++;
      return e > i ? Integer.parseInt(s.substring(i, e)) : -1;
    }

    /** 报出来的计数：有 done 行用它自己写的（它是所有步骤行的计数），没有就用收到的行数；失败取两者大的（不漏报） */
    public int passCount() {
      return done && dp >= 0 ? dp : tp;
    }

    public int failCount() {
      return Math.max(tf, done && df >= 0 ? df : 0);
    }

    public int skipCount() {
      return done && ds >= 0 ? ds : ts;
    }

    private List<String> missing() {
      List<String> m = new ArrayList<>();
      for (String r : REQUIRED) if (!"PASS".equals(last.get(r))) m.add(r);
      return m;
    }

    /** "PASS" | "FAIL" | "INCOMPLETE" | "SKIP" | "NONE"（一行 G2 也没有） */
    public String gate() {
      if (!any) return "NONE";
      if (failCount() > 0) return "FAIL";
      if (!done) return "INCOMPLETE";
      if ("SKIP".equals(last.get("open"))) return "SKIP";
      return missing().isEmpty() ? "PASS" : "INCOMPLETE";
    }

    /** 整节文本（"==G2 自检==\n" 开头，每行换行结尾，≤ {@link #G2_BUDGET} 字）；一行 G2 也没有返回 null */
    public String section() {
      if (!any) return null;
      String gate = gate();
      String concl;
      switch (gate) {
        case "PASS":
          concl = "通过";
          break;
        case "FAIL":
          concl = done ? "失败" : "失败（还没有 done 行）";
          break;
        case "SKIP":
          concl = "跳过（没开同址，open 得 ENODEV）";
          break;
        default:
          concl = done ? "不完整（缺必需步骤）" : "不完整（没有 done 行：被杀或超时）";
          break;
      }
      StringBuilder out = new StringBuilder(G2_BUDGET);
      out.append("==G2 自检==\n");
      out.append("G2 自检 结论：").append(concl).append("（通过 ").append(passCount()).append(" 失败 ").append(failCount()).append(" 跳过 ").append(skipCount())
          .append("；只含最近一次运行）\n");
      List<String> miss = missing();
      if (gate.equals("INCOMPLETE") && !miss.isEmpty()) {
        StringBuilder m = new StringBuilder("缺少必需步骤：");
        for (int i = 0; i < miss.size(); i++) m.append(i > 0 ? " " : "").append(miss.get(i));
        out.append(m.length() > 400 ? m.substring(0, 400) + "…" : m.toString()).append('\n');
      }
      // 顺序：所有 FAIL / SKIP（原顺序）、几行要先看的 PASS、其余 PASS（原顺序）
      ArrayList<String> ordered = new ArrayList<>();
      for (Ln l : lines) if (!l.st.equals("PASS")) ordered.add(l.text);
      boolean[] used = new boolean[lines.size()];
      for (String f : FIRST) {
        for (int i = 0; i < lines.size(); i++) {
          Ln l = lines.get(i);
          if (!used[i] && l.st.equals("PASS") && l.step.equals(f)) {
            used[i] = true;
            ordered.add(l.text);
          }
        }
      }
      for (int i = 0; i < lines.size(); i++) if (!used[i] && lines.get(i).st.equals("PASS")) ordered.add(lines.get(i).text);
      int total = out.length();
      for (String l : ordered) total += l.length() + 1;
      if (dropped == 0 && total <= G2_BUDGET) {
        for (String l : ordered) out.append(l).append('\n');
        return out.toString();
      }
      int i = 0;
      for (; i < ordered.size(); i++) {
        String l = ordered.get(i);
        if (out.length() + l.length() + 1 > G2_BUDGET - OMIT_RESERVE) break;
        out.append(l).append('\n');
      }
      out.append("…（略 ").append(dropped + ordered.size() - i).append(" 行）\n");
      return out.toString();
    }
  }

  /** 把一段放进摘要最前面（「启动信息」前面；没有这一节就放在「里程碑」前面，再没有就接在最后） */
  /**
   * 两个 GPU 段（GPU 直通探路 / G0C）的字数分配：基础摘要至少留 8000 字，现场 + 流畅度先占，剩下的（avail）分给两个 GPU 段；
   * 放得下就原样（返回 {GPU_BUDGET, GPU_C_BUDGET}），放不下 G0C 拿约 45%、各最少 1000。返回 {gpu 段预算, G0C 段预算}。
   * 没有对应段（长度 <= 0）时不给它留字。
   */
  public static int[] gpuBudgets(int sceneLen, int smoothLen, int gpuLen, int gcLen) {
    int avail = Math.max(0, MAX_CHARS - 8000 - Math.max(0, sceneLen) - Math.max(0, smoothLen));
    if (Math.max(0, gpuLen) + Math.max(0, gcLen) <= avail) return new int[] {GPU_BUDGET, GPU_C_BUDGET};
    int cb = Math.max(1000, Math.min(GPU_C_BUDGET, gpuLen <= 0 ? avail : avail * 45 / 100));
    int pb = Math.max(1000, Math.min(GPU_BUDGET, avail - cb));
    return new int[] {pb, cb};
  }

  /** 没到桌面的原因放在第一行：摘要很长，发的人和看的人都先看到它 */
  static String headline(String digest, String cause) {
    String title = "==诊断摘要==\n";
    if (cause == null || cause.isEmpty() || !digest.startsWith(title)) return digest;
    return title + cut(cause.replace('\n', ' '), 400) + "\n" + digest.substring(title.length());
  }

  /** KernelSU 的 ksud 在 post-fs-data 里挂模块、跑模块的脚本，init 用 exec 等着它 */
  private static final String KSU_WAIT = "/ksud post-fs-data)' (pid ";
  private static final Pattern TOOK = Pattern.compile(" exited with status \\d+ waiting took ([0-9]{1,5}\\.[0-9]+) seconds");

  private static final String STALL_NAME = "虚拟机有核停住", OPENS = "点开应用", NAMES = "手机网络解析不了的域名", PHONE_NET = "手机的网络";

  /** 看卡顿最先要看的几节，按这个先后放在最前面：摘要从后面截，截不到它们 */
  static final String[] FIRST = {"滑动", STALL_NAME, "手机内存", PERF_NAME, "图形上下文"};

  /** 把 {@link #FIRST} 里有的几节挪到第一节前面；别的先后不变，一个字不多不少 */
  static String front(String digest) {
    String d = digest;
    StringBuilder top = new StringBuilder();
    for (String n : FIRST) {
      String head = "\n==" + n + "==\n";
      int at = d.indexOf(head);
      if (at < 0) continue;
      int end = d.indexOf("\n==", at + head.length() - 1);
      end = end < 0 ? d.length() : end + 1;
      String sec = d.substring(at + 1, end);
      top.append(sec).append(sec.endsWith("\n") ? "" : "\n");
      d = d.substring(0, at + 1) + d.substring(end);
    }
    int at = d.indexOf("\n==");
    return top.length() == 0 || at < 0 ? digest : d.substring(0, at + 1) + top + d.substring(at + 1);
  }

  public static String insertTop(String digest, String sec) {
    if (sec == null || sec.isEmpty()) return digest;
    int at = digest.indexOf("==启动信息==");
    if (at < 0) at = digest.indexOf("==里程碑==");
    return at < 0 ? digest + "\n" + sec : digest.substring(0, at) + sec + digest.substring(at);
  }

  // ---------------------------------------------------------------- 小工具

  private static void section(StringBuilder out, String title, List<String> lines, int max) {
    if (lines.isEmpty()) return;
    out.append("==").append(title).append("==\n");
    int start = out.length();
    for (int i = 0; i < lines.size(); i++) {
      String s = lines.get(i);
      if (out.length() - start + s.length() + 1 > max) {
        out.append("（这一节太长，后面 ").append(lines.size() - i).append(" 行略）\n");
        return;
      }
      out.append(s).append('\n');
    }
  }

  private static int len(List<String> l) {
    int k = 0;
    for (String s : l) k += s.length() + 1;
    return k;
  }

  private static String times(int count, double t1, double t2) {
    if (Double.isNaN(t1) || Double.isNaN(t2)) return "（×" + count + "）";
    return "（×" + count + "，" + t(t1) + "–" + t(t2) + " 秒）";
  }

  static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max) + "…";
  }

  private static String t(double v) {
    return Double.isNaN(v) ? "?" : String.format(Locale.ROOT, "%.1f", v);
  }

  private static String size(long b) {
    if (b < 0) return "?";
    if (b < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", b / 1024.0);
    return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
  }
}
