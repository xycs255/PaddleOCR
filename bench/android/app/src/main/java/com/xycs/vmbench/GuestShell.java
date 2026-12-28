package com.xycs.vmbench;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 在虚拟机里跑一段脚本并拿到真实结果（退出码、标准输出、标准错误）。
 *
 * <p>原来的办法是往控制台敲一行、再在日志里等某个字样：命令会回显、和内核日志混在一起、整行写进 last.log（输的密码也会），
 * 前台有别的命令时还要排队。这里换成经共享目录（宿主 files/vmshare = 客户机 /mnt/vmshare）走文件：
 * <ol>
 *   <li>宿主建 {@code .run/<8 位十六进制>/}，放脚本正文 {@code cmd}、固定的 {@code go.sh} 和要带进去的文件；
 *   <li>控制台只敲一行纯 ASCII，让它在后台跑 go.sh（setsid 新会话，控制台立刻空出来；nsenter 进 pid 1 的挂载空间，
 *       控制台 shell 起得早，它自己那个空间里看不全 /apex）；
 *   <li>go.sh 写 pid、out、err，最后把 rc.tmp 改名成 rc，宿主看到 rc 就是跑完了。
 * </ol>
 * 文件名、正文、输出都不经过控制台，所以没有转义和泄密问题。
 *
 * <p>都是阻塞调用，在后台线程用：
 * <pre>
 * try (GuestShell.Task t = engine.guest.open()) {
 *   copy(in, t.file("f0"));
 *   GuestShell.Res r = t.exec("cat f0 &gt; " + GuestShell.sq(path), 60_000, null);
 *   if (r.rc != 0) throw new IOException(r.errText());
 * }
 * </pre>
 * 脚本的当前目录就是这次的目录，以 root 运行，标准输入是 /dev/null。
 */
public final class GuestShell {
  /** 控制台和虚拟机状态（VmEngine 实现；测试里换成假的） */
  public interface Io {
    /** 往控制台敲一行 */
    void send(String line);

    /** 这次开机的标识：没在跑返回 null。跑的过程中变了 = 虚拟机停了或重启了 */
    Object session();
  }

  /** 约每 200 毫秒调一次：更新进度，或者抛 {@link Cancelled} 取消 */
  public interface Tick {
    void tick() throws IOException;
  }

  /** 用户取消了（不当成出错） */
  public static class Cancelled extends IOException {
    public Cancelled() {
      super("已取消");
    }
  }

  public static final class Res {
    public final int rc;
    public final byte[] out, err;
    /** 用了多少 CPU（毫秒），没量、读不懂是 -1；{@link How#LOW} 的有没有真的放进后台组 */
    long cpuMs = -1;
    boolean low;
    /** 后台组、前台应用那一组的 cpu.shares：前一个低才真的让。没有、没读是 0 */
    int back, top;

    Res(int rc, byte[] out, byte[] err) {
      this.rc = rc;
      this.out = out;
      this.err = err;
    }

    public String outText() {
      return new String(out, StandardCharsets.UTF_8).trim();
    }

    public String errText() {
      return new String(err, StandardCharsets.UTF_8).trim();
    }
  }

  public static final String GUEST_SHARE = "/mnt/vmshare";
  static final String RUN_DIR = ".run";
  /** 输出最多读回这么多（列目录、pm 的输出都远小于它；大内容让脚本自己写文件） */
  private static final int MAX_OUT = 4 << 20;
  /** 文件名在客户机里是任意字节：路径全程用 ISO_8859_1 的字符串来回（一个字节一个字符），只在显示时按 UTF-8 解 */
  private static final Charset RAW = StandardCharsets.ISO_8859_1;

  /** 括号里再跑一层：脚本里写 exit 也不会跳过后面写 rc */
  static final String GO_SH = "cd \"${0%/*}\" || exit 1\n"
      + "echo $$ >pid.tmp\nmv pid.tmp pid\n"
      + "(. ./cmd) </dev/null >out 2>err\n"
      + "echo $? >rc.tmp\nmv rc.tmp rc\n";

  /** 怎么跑 */
  enum How {
    /** 和以前一字不差 */
    PLAIN,
    /** 多记一笔用了多少 CPU */
    COUNT,
    /** 没人等着它的结果：放进虚拟机的后台组。系统给那一组的份额低时，核不够用就让着别的，份额一样就让不出多少；也记账，时限放宽一半 */
    LOW
  }

  /**
   * 后台那一组。只动 cpu 组，不改 nice，也不绑核：绑到后台的几个核上它更慢、占得更久。
   * 写 0 是「我自己」，而且写的是 tasks 不是 cgroup.procs：后一种要等全系统的 fork、exec 都停一下，这一种不用（内核 cgroup_procs_write_start）
   */
  static final String GROUP = "/dev/cpuctl/background/tasks";

  /** 换到后台组；没有这个组、写不进就还在原来的组，不出声。换成了 _low 是 1 */
  private static String join(String group) {
    return "{ echo 0 >" + group + " && _low=1; } 2>/dev/null";
  }

  /** 两组各分多少（_b、_t），都是 sh 自己读，不多起进程；没有就空着 */
  private static String shares(String group) {
    String d = group.substring(0, Math.max(0, group.lastIndexOf('/')));
    return "{ read _b <" + d + "/cpu.shares; read _t <" + d + "/../top-app/cpu.shares; } 2>/dev/null";
  }

  private static final Pattern SHARES = Pattern.compile("(?m)^shares=(\\d{1,7}) (\\d{1,7})$");

  /** 换组、记账的 go.sh。times 要写 command：它是特殊内建命令，写不了文件时有的 sh 会整个退出，那就没有 rc 了 */
  static String go(How how, String group) {
    if (how == How.PLAIN) return GO_SH;
    boolean low = how == How.LOW;
    return (low ? join(group) + "\n" + shares(group) + "\n" : "")
        + GO_SH.replace("mv rc.tmp rc\n", "echo \"low=$_low\" >cpu\ncommand times >>cpu\n" + (low ? "echo \"shares=$_b $_t\" >>cpu\n" : "") + "mv rc.tmp rc\n");
  }

  private static final Pattern TIME = Pattern.compile("(\\d{1,6})m(\\d{1,2})\\.(\\d{1,9})s");

  /** times 的两行（自己、收回来的子进程，各是用户态和系统态）加起来多少毫秒；读不懂是 -1 */
  static long cpuMs(String times) {
    Matcher m = TIME.matcher(times);
    double s = 0;
    int n = 0;
    for (; m.find(); n++) s += Integer.parseInt(m.group(1)) * 60 + Double.parseDouble(m.group(2) + "." + m.group(3));
    return n == 4 ? Math.round(s * 1000) : -1;
  }

  /** App 自己到点跑的脚本的账：每次一行，到桌面 {@link #SECS} 秒后一行合计 */
  static final class Bill {
    static final String PREFIX = "自动脚本：";
    static final int SECS = 60;
    /** 哪一段 → {几次, CPU 毫秒, 没读到 CPU 的几次} */
    private final Map<String, long[]> by = new LinkedHashMap<>();
    private int back, top;

    /** 又到桌面了 */
    synchronized void begin() {
      by.clear();
      back = top = 0;
    }

    /** at = 到桌面后多少毫秒开始的；r 是 null = 没做完 */
    synchronized String add(String who, long at, long took, Res r, boolean low) {
      long[] a = by.computeIfAbsent(who, k -> new long[3]);
      a[0]++;
      long cpu = r == null ? -1 : r.cpuMs;
      if (cpu < 0) a[2]++;
      else a[1] += cpu;
      if (r != null && r.back > 0 && r.top > 0) {
        back = r.back;
        top = r.top;
      }
      return PREFIX + who + "，到桌面后 " + sec(at) + " 秒，用时 " + sec(took) + " 秒，" + (r == null ? "没做完" : cpu < 0 ? "CPU 没读到" : "CPU " + cpu + " 毫秒")
          + (low && r != null && !r.low ? "，没能放进后台组" : "");
    }

    /** 一次都没有是 null */
    synchronized String total() {
      if (by.isEmpty()) return null;
      long[] all = new long[3];
      StringBuilder b = new StringBuilder();
      for (Map.Entry<String, long[]> e : by.entrySet()) {
        long[] a = e.getValue();
        for (int i = 0; i < 3; i++) all[i] += a[i];
        b.append(b.length() == 0 ? "" : "、").append(e.getKey()).append(' ').append(a[0]).append(" 次 ").append(a[1]);
      }
      return PREFIX + "到桌面 " + SECS + " 秒里一共 " + all[0] + " 次，CPU " + all[1] + " 毫秒（" + b + "）" + (all[2] == 0 ? "" : "，其中 " + all[2] + " 次没读到")
          + (back == 0 ? "" : "；后台组的份额 " + back + "、前台应用的 " + top + (back < top ? "" : "（不比前台低，让不出多少）")) + "。这是下限：短命的小进程按时钟的格子算（一格 4 毫秒），单看一次不准；cmd、dumpsys 让系统服务干的活不在里面；自动诊断和别的脚本也没算";
    }

    private static String sec(long ms) {
      return String.format(Locale.ROOT, "%.1f", ms / 1000.0);
    }
  }

  private final File share;
  private final Io io;
  private final SecureRandom rnd = new SecureRandom();
  /** 等脚本开始跑的时间（毫秒）：过了还没有 pid 文件，多半是控制台被前台命令占着。测试里调小 */
  long startTimeoutMs = 20_000;
  long pollMs = 200;
  /** 测试里换成假的 */
  String group = GROUP;

  public GuestShell(File share, Io io) {
    this.share = share;
    this.io = io;
  }

  // ---- 转义 ----

  /** 单引号包起来，给 sh 用。参数是「原始字节」字符串（见 {@link #raw}）或纯 ASCII */
  public static String sq(String s) {
    if (s.indexOf('\0') >= 0) throw new IllegalArgumentException("有空字符");
    return "'" + s.replace("'", "'\\''") + "'";
  }

  /** 普通文字 → 原始字节字符串（写进脚本时每个字符正好一个字节） */
  public static String raw(String s) {
    return new String(s.getBytes(StandardCharsets.UTF_8), RAW);
  }

  /** 原始字节字符串 → 给人看的文字 */
  public static String show(String raw) {
    return new String(raw.getBytes(RAW), StandardCharsets.UTF_8);
  }

  // ---- 跑 ----

  /** 开机前 / 虚拟机停了以后：清掉上次剩下的 */
  public void clear() {
    VmStore.deleteTree(new File(share, RUN_DIR));
  }

  /** 控制台上敲的那一行（只有固定文字和十六进制编号） */
  static String line(String id) {
    return line(id, null);
  }

  /** group 不为空：从这一行起的那个 sh 就换过去，后面 mkdir、nsenter、mount 这些也算进那一组 */
  static String line(String id, String group) {
    // su 0 在 user 版 GSI 上是 vinit 定义的函数，会直接执行后面的 sh。
    // 不能写 nsenter -t 1 -m：官方 A14 的 toybox 0.8.9 选项有 7 个命名空间、存参数的数组只有 6 格，-t 的数被放错地方，
    // 它去开 /proc/0/ns/mnt，马上退出 1，脚本一次也跑不起来（v126–v129 都是这样）。直接给路径各版本都对。
    // 进不去就留在现在的挂载空间，文件类命令照样能用。标准错误留在控制台：nsenter、mount 出错时日志里看得到。
    return "su 0 sh -c '" + (group == null ? "" : join(group) + "; ") + "mkdir -p /mnt/vmshare; N=\"nsenter --mount=/proc/1/ns/mnt --\"; $N true || N=; "
        + "setsid $N sh -c \"grep -q \\\" /mnt/vmshare hostfs \\\" /proc/mounts || mount -t hostfs none /mnt/vmshare; "
        + "exec sh /mnt/vmshare/" + RUN_DIR + "/" + id + "/go.sh 2>/dev/null\" </dev/null >/dev/null &'";
  }

  /** 开一次：建好目录，之后往里放文件、跑脚本；用完 close 会把目录删掉 */
  public Task open() throws IOException {
    if (io.session() == null) throw new IOException("虚拟机没在运行");
    byte[] b = new byte[4];
    for (int i = 0; i < 5; i++) {
      rnd.nextBytes(b);
      StringBuilder id = new StringBuilder();
      for (byte x : b) id.append(String.format(java.util.Locale.ROOT, "%02x", x & 0xff));
      File d = new File(new File(share, RUN_DIR), id.toString());
      if (d.mkdirs()) return new Task(id.toString(), d);
    }
    throw new IOException("共享目录写不了（手机空间满了？）");
  }

  /** 只跑一段脚本，不带文件 */
  public Res run(String script, long timeoutMs) throws IOException {
    try (Task t = open()) {
      return t.exec(script, timeoutMs, null);
    }
  }

  public final class Task implements Closeable {
    private final String id;
    private final File dir;

    Task(String id, File dir) {
      this.id = id;
      this.dir = dir;
    }

    /** 这次目录里的一个文件（宿主这边）；脚本里用同样的名字就能读写 */
    public File file(String name) {
      if (name.indexOf('/') >= 0 || name.startsWith(".")) throw new IllegalArgumentException(name);
      return new File(dir, name);
    }

    /** 这次目录在客户机里的路径（给不看当前目录的命令用，比如 pm） */
    public String guestDir() {
      return GUEST_SHARE + "/" + RUN_DIR + "/" + id;
    }

    /**
     * 跑脚本，等它结束。script 是「原始字节」字符串：里面的路径用 sq(raw 路径)。
     * 没能开始、超时、虚拟机停了、被取消都抛 IOException（消息是能直接给人看的中文）；脚本自己失败看 {@link Res#rc}。
     */
    public Res exec(String script, long timeoutMs, Tick tick) throws IOException {
      return exec(script, timeoutMs, tick, How.PLAIN);
    }

    Res exec(String script, long timeoutMs, Tick tick, How how) throws IOException {
      boolean low = how == How.LOW;
      long startMs = low ? startTimeoutMs * 3 / 2 : startTimeoutMs;
      if (low) timeoutMs = timeoutMs * 3 / 2;
      Object ses = io.session();
      if (ses == null) throw new IOException("虚拟机没在运行");
      for (String n : new String[] {"pid", "rc", "rc.tmp", "out", "err", "cpu"}) new File(dir, n).delete();
      write(new File(dir, "cmd"), (script + "\n").getBytes(RAW));
      write(new File(dir, "go.sh"), go(how, group).getBytes(RAW));
      File rc = new File(dir, "rc"), pid = new File(dir, "pid");
      io.send(line(id, low ? group : null));
      long t0 = System.nanoTime();
      boolean begun = false;
      while (!rc.exists()) {
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (io.session() != ses) throw new IOException("虚拟机停了，没做完");
        if (!begun) {
          begun = pid.exists();
          if (!begun && ms > startMs) {
            // 那一行还在控制台排队：close 会删掉目录，轮到它时找不到 go.sh 就自己结束，不会迟到地执行
            throw new IOException("虚拟机的控制台没有响应，或者脚本没能跑起来：刚开机时可能还在做自动诊断，过一会儿再试；一直这样就去日志页发 Ctrl-C，还不行就发诊断摘要");
          }
        }
        if (ms > timeoutMs) {
          kill();
          throw new IOException("等了 " + Math.max(1, timeoutMs / 1000) + " 秒还没做完，已停止");
        }
        try {
          if (tick != null) tick.tick();
          Thread.sleep(pollMs);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          kill();
          throw new Cancelled();
        } catch (IOException | RuntimeException e) {
          kill();
          throw e;
        }
      }
      int code;
      try {
        code = Integer.parseInt(new String(read(rc, 32), RAW).trim());
      } catch (NumberFormatException e) {
        throw new IOException("虚拟机里的脚本没有正常结束");
      }
      Res r = new Res(code, read(new File(dir, "out"), MAX_OUT), read(new File(dir, "err"), 64 << 10));
      if (how != How.PLAIN) {
        try {
          String t = new String(read(new File(dir, "cpu"), 1024), RAW);
          r.cpuMs = cpuMs(t);
          r.low = t.startsWith("low=1\n");
          Matcher m = SHARES.matcher(t);
          if (m.find()) {
            r.back = Integer.parseInt(m.group(1));
            r.top = Integer.parseInt(m.group(2));
          }
        } catch (IOException ignored) {
          // 少一笔账，脚本的结果照样算
        }
      }
      return r;
    }

    /** 结束整个会话（setsid 之后 go.sh 的 pid 就是进程组号）；还没开始就让它开始时读不到脚本 */
    private void kill() {
      new File(dir, "go.sh").delete();
      String p;
      try {
        p = new String(read(new File(dir, "pid"), 32), RAW).trim();
      } catch (IOException e) {
        return;
      }
      if (p.matches("[1-9][0-9]{0,9}")) io.send("su 0 sh -c 'kill -9 -" + p + "' 2>/dev/null");  // 不写 --：有的 sh 不认
    }

    @Override
    public void close() {
      VmStore.deleteTree(dir);
    }
  }

  private static void write(File f, byte[] b) throws IOException {
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write(b);
    }
  }

  private static byte[] read(File f, int max) throws IOException {
    if (!f.exists()) return new byte[0];
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] b = new byte[(int) Math.min(max, Math.max(0, in.getChannel().size()))];
      int n = 0;
      while (n < b.length) {
        int k = in.read(b, n, b.length - n);
        if (k < 0) break;
        n += k;
      }
      return n == b.length ? b : java.util.Arrays.copyOf(b, n);
    }
  }
}
