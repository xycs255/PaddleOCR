package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 厂商系统开机时的系统日志。控制台上的日志只有内核和 init 的，logd 里的又会被后面的盖掉，厂商系统还会给日志限流；
 * 开不了机时要看的多半在里面。所以从控制台能用起，就让虚拟机里的 logcat 一直往共享目录写（assets/romlog.sh），几分钟到不了桌面再看几眼卡在哪。
 *
 * <p>开机时写在共享目录的 romlog 里。共享目录每台都看得到，所以关机后（App 被杀的话是下次开机、分享之前）搬进这台自己的目录。
 */
final class RomLog {
  static final String DIR = "romlog", ASSET = "romlog.sh";
  /**
   * 共享目录在虚拟机里另外挂的地方。不用平时的 /mnt/vmshare：收日志的在 vold 起来之前就开始了，安卓 15 和更早的 vold
   * 一起来就把 /mnt 下面的都卸掉，占着的先等再杀；/mnt/vendor 哪一版都不碰
   */
  static final String MOUNT = "/mnt/vendor/vmlog";
  /** 到不了桌面时，开机后多少秒看一眼。系统服务卡死的话，看门狗五分钟后把它重启，要赶在那之前看一次 */
  static final int[] LOOK_SEC = {180, 280, 480};
  /** 到了桌面以后多久记一次各组有多少进程（romlog.sh desk）：等开机那一阵过去，又不能太晚，有人一分钟就关机了 */
  static final long DESK_MS = 25_000;
  /** 分享时最多放这么多：开头的要紧，最后的也要紧 */
  static final long HEAD = 5L << 20, TAIL = 5L << 20;

  private final File share;

  RomLog(File share) {
    this.share = share;
  }

  private File dir() {
    return new File(share, DIR);
  }

  static File kept(File vmDir) {
    return new File(vmDir, "logs/" + DIR);
  }

  /** 这台要开机了：换成空的目录，放好脚本。调之前先 {@link #settle} */
  void begin(android.content.Context c, String vm) throws IOException {
    VmStore.deleteTree(dir());
    if (!dir().mkdirs()) throw new IOException("建不了目录 " + dir());
    // 虚拟机里的进程在手机上都是 App 自己，权限只是给虚拟机里看的
    BootLoader.copyAsset(c, ASSET, new File(dir(), ASSET));
    try (FileOutputStream o = new FileOutputStream(new File(dir(), "vm"))) {
      o.write(vm.getBytes(StandardCharsets.UTF_8));
    }
  }

  static String command(String args) {
    return "su 0 sh -c '(mkdir -p " + MOUNT + "; grep -q \" " + MOUNT + " hostfs \" /proc/mounts || mount -t hostfs none " + MOUNT + "; "
        + "exec sh " + MOUNT + "/" + DIR + "/" + ASSET + " " + args + ") >/dev/null 2>&1 </dev/null &'";
  }

  /** 不用再收了：到桌面一阵以后，免得一直占 CPU */
  static String stopCommand() {
    return "su 0 sh -c '(touch " + MOUNT + "/" + DIR + "/stop; pkill -f " + DIR + "/boo[t].txt) >/dev/null 2>&1 </dev/null &'";
  }

  /** 是哪台的；没有是 null */
  private String owner() {
    try (FileInputStream in = new FileInputStream(new File(dir(), "vm"))) {
      byte[] b = new byte[64];
      int n = in.read(b);
      return n <= 0 ? null : new String(b, 0, n, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  /** 把共享目录里的搬进那台自己的目录，换掉它上一次的；那台已经删了就删掉。那台正开着时别调 */
  void settle(VmStore store) {
    if (!dir().exists()) return;
    VmConfig c = store.find(owner());
    if (c != null) {
      File to = kept(c.dir);
      VmStore.deleteTree(to);
      c.logs();
      if (dir().renameTo(to)) return;
    }
    VmStore.deleteTree(dir());
  }

  /** logcat 轮换：boot.txt 最新，数字越大越早 */
  private static List<File> files(File d) {
    List<File> l = new ArrayList<>();
    for (int i = 7; i >= 0; i--) {
      File f = new File(d, "boot.txt" + (i == 0 ? "" : "." + i));
      if (f.length() > 0) l.add(f);
    }
    return l;
  }

  /** 这台以前开机留下的（{@link #settle} 搬走以后），早的在前 */
  static List<File> old(VmConfig c) {
    return files(kept(c.dir));
  }

  /** 诊断摘要里的一段（{@link RomWhy}，加上 romlog.sh 量的界面线程排队）；没有这份日志是空串 */
  String why(VmConfig c) {
    try {
      File d = c.id.equals(owner()) ? dir() : kept(c.dir);
      return RomWhy.of(files(d)) + queue(new File(d, "diag-desk.txt"));
    } catch (RuntimeException | OutOfMemoryError e) {  // 日志是虚拟机写的，再怪也不能让摘要出不来
      return "";
    }
  }

  /** 给「自己试」看的（{@link RomWhy#look}）：正开着的在共享目录里，关机搬走以后在这台自己的目录里。读不了就当什么都没看到 */
  com.xycs.vmbench.rom.RomTrial.Boot look(VmConfig c) {
    try {
      return RomWhy.look(files(c.id.equals(owner()) ? dir() : kept(c.dir)));
    } catch (RuntimeException | OutOfMemoryError e) {
      return new com.xycs.vmbench.rom.RomTrial.Boot();
    }
  }

  /** 系统日志里 zygote 起来、说系统服务是哪个进程的那几行，{@link CrashWatch} 要。正开着时调 */
  List<String> head() {
    List<String> l = new ArrayList<>();
    for (File f : files(dir())) {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
        for (String s; l.size() < 100 && (s = r.readLine()) != null; ) if (s.contains(" boot_progress_start") || s.contains("System server process ")) l.add(s);
      } catch (IOException ignored) {
        // 正在轮换：读得到多少算多少
      }
    }
    return l;
  }

  /** diag-desk.txt 里「排队」开头的几行，最多 8 行；没量过是空串 */
  static String queue(File f) {
    StringBuilder b = new StringBuilder();
    if (f.length() > 0 && f.length() < 1 << 20)
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
        int n = 0;
        for (String l; n < 8 && (l = r.readLine()) != null; )
          if (l.startsWith("排队 ")) {
            b.append(LogDigest.cut(l.substring(3), 160)).append('\n');
            n++;
          }
      } catch (IOException ignored) {
        // 没有就不说
      }
    return b.length() == 0 ? "" : "==厂商系统：界面线程等核==\n" + b;
  }

  /** 分享「完整日志」时接在后面。还没搬走的（正开着，或者 App 被杀过）在共享目录里，那份更新 */
  void write(VmConfig c, OutputStream out) throws IOException {
    File d = c.id.equals(owner()) ? dir() : kept(c.dir);
    File[] fs = d.listFiles((x, n) -> n.startsWith("diag-") && n.endsWith(".txt"));
    if (fs != null) {
      Arrays.sort(fs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
      for (File f : fs) {
        say(out, "\n==厂商系统：" + f.getName() + "==\n");
        copy(f, 0, Math.min(f.length(), 256 << 10), out);
      }
    }
    List<File> l = files(d);
    long all = 0;
    for (File f : l) all += f.length();
    if (all == 0) return;
    // 读两遍：先去掉刷屏的数一数还有多长，再按那个长度留开头和最后
    long[] size = new long[l.size()];
    for (int i = 0; i < size.length; i++) size[i] = l.get(i).length();
    Ends count = new Ends(null, 0);
    LogFlood flood = new LogFlood();
    thin(l, size, flood, count);
    long cut = Math.max(0, count.at - HEAD - TAIL);
    say(out, "\n==厂商系统：系统日志（共 " + VmStore.sizeText(all) + (flood.dropped > 0 ? "，同一个线程一秒里重复 " + LogFlood.KEEP + " 遍以上的略去 " + flood.dropped + " 行" : "") + "）==\n");
    thin(l, size, new LogFlood(), new Ends(out, cut));
  }

  private static void thin(List<File> l, long[] size, LogFlood flood, OutputStream to) throws IOException {
    try (OutputStream o = flood.to(to)) {
      for (int i = 0; i < size.length; i++) copy(l.get(i), 0, size[i], o);
    }
  }

  /** 从 {@link #HEAD} 起去掉 cut 字节，换成一行说明；out 是 null 就只数一共多长 */
  private static final class Ends extends OutputStream {
    private final OutputStream out;
    private final long cut;
    long at;

    Ends(OutputStream out, long cut) {
      this.out = out;
      this.cut = cut;
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int n) throws IOException {
      long from = at;
      at += n;
      if (out == null) return;
      if (cut == 0) {
        out.write(b, off, n);
        return;
      }
      int head = (int) Math.max(0, Math.min(n, HEAD - from)), tail = (int) Math.max(0, Math.min(n, HEAD + cut - from));
      out.write(b, off, head);
      if (from <= HEAD && at > HEAD) say(out, "\n……中间略去 " + VmStore.sizeText(cut) + "……\n");
      out.write(b, off + tail, n - tail);
    }
  }

  private static void say(OutputStream out, String s) throws IOException {
    out.write(s.getBytes(StandardCharsets.UTF_8));
  }

  private static void copy(File f, long from, long to, OutputStream out) throws IOException {
    if (to <= from) return;
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      r.seek(from);
      byte[] b = new byte[1 << 16];
      for (long left = to - from; left > 0; ) {
        int n = r.read(b, 0, (int) Math.min(b.length, left));
        if (n <= 0) return;
        out.write(b, 0, n);
        left -= n;
      }
    }
  }
}
