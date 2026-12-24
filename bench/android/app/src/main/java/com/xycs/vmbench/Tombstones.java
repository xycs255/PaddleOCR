package com.xycs.vmbench;

import com.xycs.vmbench.lab.Redactor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原生崩溃的要点：从虚拟机的 /data/tombstones 里取这次开机最近几个，给自检和诊断摘要用。
 *
 * <p>只取这些：时间、进程名、pid / tid、线程名、信号那一行、中止说明、pc / lr 那一行寄存器、崩溃线程的前 {@link #FRAMES} 帧。
 * 内存内容、内存映射、别的寄存器、别的线程、日志、打开的文件、命令行参数都不要：客户机里的脚本先挑一遍（不要的不离开虚拟机），
 * 这边 {@link #parse} 按格式再认一遍，认不出来的行丢掉。中止说明是应用自己写的，可能带着网址、邮箱、文件路径：
 * 用远程实验室的规则（{@link Redactor}）抹掉以后才留下。
 *
 * <p>脚本只经 {@link GuestShell} 跑。取到的存在这台的 logs/crashes.txt（{@link Record}），虚拟机停了、App 重开了还在；下一次开机清掉。
 */
final class Tombstones {
  static final String TITLE = "原生崩溃", FILE = "crashes.txt";
  /** 最多取几个、每个几帧；摘要里这一节、自检页的详情最多几个字 */
  static final int MAX = 4, FRAMES = 20, BUDGET = 5000, BUDGET_WITH_SMOOTH = 3000;
  /** 重启前那次开机的崩溃（{@link Record#before}）最多几个字，算在上面的里面 */
  private static final int BEFORE = 1500;
  private static final int LINE_MAX = 210;
  /** 测试里换掉 */
  static String dir = "/data/tombstones";

  /**
   * 控制台里说明有原生进程刚崩了的行：crash_dump 触发的 avc、init 说服务收到了致命信号。不是每次崩溃都有这种行。
   * vendor.dlkm_loader 不算：它每次开机都这样退出（这个内核没有它要装的模块），那时 /data 也还没挂。
   */
  private static final Pattern SIGN = Pattern.compile("comm=\"crash_dump(?:32|64)?\"|^init: Service '(?!vendor\\.dlkm_loader').*received signal (?:4|5|6|7|8|11|31)\\b");

  static boolean sign(String line) {
    return (line.contains("crash_dump") || line.contains("received signal")) && SIGN.matcher(line).find();
  }

  /**
   * 输出：第一行「@@ 开机时刻」，每个崩溃一行「@ 文件时间」加挑出来的行，最后「@@@ 总数」。
   * 只算这次开机以后写的（文件时间早于开机时刻的是上次的，留 2 秒取整的余地）。文字版的墓碑里崩溃的线程在最前面，
   * 进程名后面可能跟着命令行参数，在这里就去掉。到「memory near」或「--- ---」为止；GWP-ASan 抓到的还有释放、分配那块内存时的调用栈，
   * 格式和崩溃的栈一样，也不要，到「deallocated by thread」「allocated by thread」就停；寄存器只留 lr 那一行（安卓把 lr、sp、pc、pst 打在同一行）。
   */
  static String script() {
    return "b=$(( $(date +%s) - $(cut -d. -f1 /proc/uptime) ))\necho \"@@ $b\"\nn=0\n"
        + "for f in $(ls -t " + dir + "/tombstone_?? 2>/dev/null); do\n"
        + "t=$(stat -c %Y $f 2>/dev/null) || continue\n[ \"$t\" -ge $((b - 2)) ] || break\nn=$((n + 1))\n[ $n -le " + MAX + " ] || continue\n"
        + "echo \"@ $t\"\n"
        + "head -c 131072 $f | sed -n -e '/^--- --- ---/q' -e '/^memory near/q' -e '/^memory map/q' -e '/^open files/q' -e '/^deallocated by thread/q' -e '/^allocated by thread/q'"
        + " -e '/^Timestamp: /p' -e 's/^\\(pid: .*  >>> [^ ]*\\) .*/\\1 <<</p' -e '/^signal /p' -e '/^Abort message: /p' -e '/^    lr  /p' -e '/^[0-9]* total frames/p' -e '/^      #[0-9]/p'"
        + " | cut -c1-1200 | head -n " + (FRAMES + 6) + "\ndone\necho \"@@@ $n\"\nexit 0";
  }

  static final class Crash {
    /** 墓碑文件的时间（虚拟机的秒）；开机后第几秒，不知道是 -1 */
    long at, sec = -1;
    /** 虚拟机的「时:分:秒」 */
    String clock = "?";
    String process = "?", thread = "?", pid = "?", tid = "?";
    /** 信号、代码、出错地址：墓碑里那一行原样 */
    String signal = "";
    String abort = "";
    String regs = "";
    /** 墓碑里说的帧数；没说是 -1 */
    int total = -1;
    final List<String> frames = new ArrayList<>();

    /** SIGSEGV 这样的短名字 */
    String signalName() {
      Matcher m = Pattern.compile("\\((SIG[A-Z0-9]+)\\)").matcher(signal);
      return m.find() ? m.group(1) : "信号不明";
    }

    /** 调用栈一样不一样：帧里的 pc 是相对库开头的，两次崩在同一处就一字不差 */
    private String where() {
      return process + '\n' + frames;
    }
  }

  static final class Found {
    /** 这次开机一共几个；crashes 里只有最近的几个，新的在前 */
    final int count;
    final long boot;
    final List<Crash> crashes;

    Found(int count, long boot, List<Crash> crashes) {
      this.count = count;
      this.boot = boot;
      this.crashes = Collections.unmodifiableList(crashes);
    }

    /** 一句话：崩了几个，是谁。没有崩溃返回空 */
    String brief() {
      if (count == 0) return "";
      StringBuilder b = new StringBuilder("这次开机崩过 ").append(count).append(" 个原生进程：");
      int n = 0;
      for (Crash c : crashes) {
        if (n == 3) break;
        b.append(n++ > 0 ? "、" : "").append(c.process).append("（线程 ").append(c.thread).append("，").append(c.signalName())
            .append(c.sec >= 0 ? "，开机第 " + c.sec + " 秒" : "").append("）");
      }
      if (count > n) b.append(n == 0 ? "取不到内容" : "……");
      return b.toString();
    }

    /** 每个崩溃的详情，新的在前。字数不够时少放几帧，先保证每个都有头几行 */
    String details(int budget) {
      StringBuilder b = new StringBuilder();
      int left = 0;
      for (int i = 0; i < crashes.size(); i++) {
        Crash c = crashes.get(i);
        StringBuilder h = new StringBuilder("[" + (i + 1) + "] " + c.clock + (c.sec >= 0 ? "（开机第 " + c.sec + " 秒）" : "") + " "
            + c.process + "（pid " + c.pid + "），线程 " + c.thread + "（tid " + c.tid + "）\n");
        for (String s : new String[] {c.signal, c.abort, c.regs}) if (!s.isEmpty()) h.append(s).append('\n');
        if (b.length() + h.length() + 40 > budget) {
          left = crashes.size() - i;
          break;
        }
        b.append(h);
        int same = -1;
        for (int j = 0; j < i && same < 0; j++) if (!c.frames.isEmpty() && crashes.get(j).where().equals(c.where())) same = j;
        if (same >= 0) {
          b.append("（调用栈和 [").append(same + 1).append("] 一样）\n");
          continue;
        }
        if (c.frames.isEmpty()) b.append("（没有调用栈）\n");
        // 给后面的每个留出头几行和几帧
        int room = budget - 40 - (crashes.size() - 1 - i) * Math.min(900, budget / 6), n = 0;
        while (n < c.frames.size() && b.length() + c.frames.get(n).length() < room) b.append(c.frames.get(n++)).append('\n');
        int more = Math.max(c.total, c.frames.size()) - n;
        if (more > 0) b.append("（还有 ").append(more).append(" 帧略）\n");
      }
      if (count - crashes.size() + left > 0) b.append("（还有 ").append(count - crashes.size() + left).append(" 个略）\n");
      return b.toString();
    }

    /** 和脚本的输出同一种格式，存文件用：只写认出来的 */
    private String toText() {
      StringBuilder b = new StringBuilder("@@ ").append(boot).append('\n');
      for (Crash c : crashes) {
        b.append("@ ").append(c.at).append("\nTimestamp: 0 ").append(c.clock).append("\npid: ").append(c.pid).append(", tid: ").append(c.tid).append(", name: ").append(c.thread)
            .append("  >>> ").append(c.process).append(" <<<\n");
        for (String s : new String[] {c.signal, c.abort, c.regs}) if (!s.isEmpty()) b.append(s.startsWith("lr ") ? "    " : "").append(s).append('\n');
        if (c.total >= 0) b.append(c.total).append(" total frames\n");
        for (String s : c.frames) b.append("      ").append(s).append('\n');
      }
      return b.append("@@@ ").append(count).append('\n').toString();
    }
  }

  private static final Pattern PID = Pattern.compile("pid: (\\d+), tid: (\\d+), name: (.*?)  >>> (.*) <<<.*");
  private static final Pattern CLOCK = Pattern.compile("Timestamp: \\S+ (\\d\\d:\\d\\d:\\d\\d|\\?).*");
  private static final Pattern FRAME = Pattern.compile("#\\d{2,3} pc [0-9a-f]+  .*");
  private static final Pattern REGS = Pattern.compile("lr  [0-9a-f]+  sp  [0-9a-f]+  pc  [0-9a-f]+(?:  pst [0-9a-f]+)?");

  /** 从这行起不是崩溃的栈了，是那块内存释放、分配时的栈 */
  private static final Pattern HEAP = Pattern.compile("(?:de)?allocated by thread .*");

  /** 认脚本的输出；不完整（没有结尾那行）抛异常 */
  static Found parse(String out) throws IOException {
    long boot = -1;
    int count = -1;
    List<Crash> l = new ArrayList<>();
    Crash c = null;
    boolean heap = false;
    for (String raw : out.split("\n")) {
      String s = raw.replaceAll("\\p{Cntrl}", " ").trim();
      Matcher m;
      if (s.startsWith("@@@ ")) count = (int) num(s.substring(4));
      else if (s.startsWith("@@ ")) boot = num(s.substring(3));
      else if (s.startsWith("@ ")) {
        if (l.size() == MAX) break;
        l.add(c = new Crash());
        heap = false;
        c.at = num(s.substring(2));
        if (boot > 0 && c.at > 0) c.sec = Math.max(0, c.at - boot);
      } else if (c == null || heap) continue;
      else if (HEAP.matcher(s).matches()) heap = true;
      else if ((m = CLOCK.matcher(s)).matches()) c.clock = m.group(1);
      else if (c.pid.equals("?") && (m = PID.matcher(s)).matches()) {
        c.pid = m.group(1);
        c.tid = m.group(2);
        c.thread = cut(m.group(3), 40);
        c.process = cut(m.group(4).replaceFirst(" .*", ""), 100);  // 空格后面是命令行参数，不要
      } else if (c.signal.isEmpty() && s.startsWith("signal ")) c.signal = cut(s, LINE_MAX);
      else if (c.abort.isEmpty() && s.startsWith("Abort message: ")) c.abort = cut(mask(s), 420);
      else if (c.regs.isEmpty() && REGS.matcher(s).matches()) c.regs = s;
      else if (s.endsWith(" total frames")) c.total = (int) Math.max(0, num(s.substring(0, s.indexOf(' '))));
      else if (c.frames.size() < (c.total < 0 ? FRAMES : Math.min(FRAMES, c.total)) && FRAME.matcher(s).matches()) c.frames.add(frame(s));
    }
    if (count < 0) throw new IOException("崩溃记录没读全");
    return new Found(Math.max(count, l.size()), boot, l);
  }

  /** 去掉安装目录里的随机串；太长（C++ 的函数名）去掉中间，末尾的 BuildId 留着 */
  private static String frame(String s) {
    s = s.replaceAll("/data/app/~~[^/]*/", "/data/app/");
    return s.length() <= LINE_MAX ? s : s.substring(0, LINE_MAX - 61) + "…" + s.substring(s.length() - 60);
  }

  /** 文件名里有空格时规则只抹到空格：后面到标点为止要是还有斜杠或扩展名，一起抹掉 */
  private static final java.util.regex.Pattern PATH_REST =
      java.util.regex.Pattern.compile("<PATH>(?=[^'\",:)\\]]*(?:/|\\.[A-Za-z][A-Za-z0-9]{0,4}(?![A-Za-z0-9])))[^'\",:)\\]]*");

  /** 抹掉网址、邮箱、文件路径、令牌这些；抹过的再抹一遍不会变（存了再读要过两遍） */
  private static String mask(String s) {
    s = new Redactor().redact(s).text.replace('\n', ' ');
    return PATH_REST.matcher(s).replaceAll("<PATH>");
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max - 1) + "…";
  }

  private static long num(String s) {
    try {
      return Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** 一次开机的记录：开机时先记下设置，之后每取到一次换一份新的。不会变，换的时候整个换 */
  static final class Record {
    /** 取到的时间（手机的），0 = 还没取到过 */
    final long time;
    /** 这次开机的运行模式、图形方式、加速、刷新率，一行一个 */
    final String settings;
    /** 没取到过是 null */
    final Found found;
    /** 最近一次没取成的原因；null = 取成了 */
    final String why;
    /** 重启前最近一次崩过的那次开机的崩溃，已经是写好的几行；没有是空串。日志是接着写的，摘要里两次开机都有，崩溃也要都有 */
    final String before;

    Record(long time, String settings, Found found, String why) {
      this(time, settings, found, why, "");
    }

    Record(long time, String settings, Found found, String why, String before) {
      this.time = time;
      this.settings = settings;
      this.found = found;
      this.why = why;
      this.before = before;
    }

    /** 又取到一次 */
    Record got(long time, String settings, Found f) {
      return new Record(time, settings, f, null, before);
    }

    /** 没取成。had = 开始取的时候手里的那份：之后别人已经取到了新的，就不提这次没取成 */
    Record failed(String why, Found had) {
      return found != had ? this : new Record(time, settings, found, why, before);
    }

    /** 虚拟机重启了：换成新的一次开机的记录，这次崩过的带过去；这次没崩（或没查到）就接着带更早的那次 */
    Record next(String settings) {
      String s = summary();
      return new Record(0, settings, null, null, s.isEmpty() ? before : s);
    }

    private String at() {
      return new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new java.util.Date(time));
    }

    private String summary() {
      if (found == null || found.count == 0) return "";
      String h = "重启前的一次开机崩过 " + found.count + " 个原生进程，新的在前（" + at() + " 查的）\n" + this.settings;
      if (!h.endsWith("\n")) h += "\n";
      return h + found.details(BEFORE - h.length());
    }

    /** 诊断摘要里的一节。live = 这台还开着 */
    String section(int budget, boolean live) {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
      if (found == null) b.append("没查到这次开机有没有原生进程崩溃").append(why != null ? "：" + why : live ? "" : "：没来得及查，虚拟机就停了");
      else {
        b.append(found.count == 0 ? "这次开机没有原生进程崩溃" : "这次开机崩过 " + found.count + " 个原生进程，新的在前").append("（").append(at()).append(" 查的");
        if (!live) b.append("，虚拟机已经停了，之后崩的不在里面");
        else if (why != null) b.append("，之后崩的不在里面：").append(why);
        b.append("）");
      }
      b.append('\n').append(settings);
      if (settings.length() > 0 && !settings.endsWith("\n")) b.append('\n');
      if (found != null && found.count > 0) b.append(found.details(budget - before.length() - b.length()));
      return b.append(before).toString();
    }

    void save(File f) throws IOException {
      StringBuilder b = new StringBuilder("v1\t").append(time).append('\t').append(why == null ? "" : why.replaceAll("[\\t\\r\\n]+", " ")).append('\n');
      for (String s : settings.split("\n")) if (!s.isEmpty()) b.append("= ").append(s).append('\n');
      for (String s : before.split("\n")) if (!s.isEmpty()) b.append("< ").append(s).append('\n');
      if (found != null) b.append(found.toText());
      File t = new File(f.getPath() + ".tmp");
      try (FileOutputStream o = new FileOutputStream(t)) {
        o.write(b.toString().getBytes(StandardCharsets.UTF_8));
      }
      if (!t.renameTo(f)) throw new IOException("崩溃记录没存成");
    }

    /** 没有、文件坏了返回 null */
    static Record load(File f) {
      try {
        if (!f.isFile() || f.length() > 128 << 10) return null;
        byte[] raw = new byte[(int) f.length()];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
          r.readFully(raw);
        }
        String all = new String(raw, StandardCharsets.UTF_8);
        String[] h = all.substring(0, all.indexOf('\n')).split("\t", -1);
        if (!h[0].equals("v1")) return null;
        StringBuilder set = new StringBuilder(), before = new StringBuilder();
        for (String s : all.split("\n")) if (s.startsWith("= ") || s.startsWith("< ")) (s.startsWith("= ") ? set : before).append(s, 2, s.length()).append('\n');
        int at = all.indexOf("\n@@ ");
        return new Record(Long.parseLong(h[1]), set.toString(), at < 0 ? null : parse(all.substring(at + 1)), h[2].isEmpty() ? null : h[2], before.toString());
      } catch (IOException | RuntimeException e) {
        return null;
      }
    }
  }

  private Tombstones() {}
}
