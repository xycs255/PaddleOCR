package com.xycs.vmbench;

import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 厂商系统：从开机第一秒起，就按手机还剩多少内存让虚拟机一点一点地还（内核补丁「um_mem_flow」）。要不要、要多少由 {@link MemPlan} 定，这里只管跑腿。
 *
 * <p>和 {@link MemGive} 的分别：那个要等安卓开完机、经过虚拟机里的 shell，隔几分钟才来一次；这个写一个文件，虚拟机的内核每半秒看一眼，不经过安卓。
 * 用上了它（内核答过话），MemGive 就不动。关掉、内核不认识、出过错，就和 v161 一样，还是 MemGive。
 */
class MemFlow {
  interface Io {
    /** 手机现在的内存 */
    MemGive.Phone phone();

    /** 现在不能打扰虚拟机的原因；null = 可以。开机没开完不算 */
    String busy();

    /** 到桌面了 */
    boolean desktop();

    /** 虚拟机占着手机多少 MB；不知道是 -1 */
    long held();

    /** 在虚拟机里跑一段脚本 */
    GuestShell.Res run(String script) throws IOException;

    /** 写一行进日志（这里不带时间） */
    void log(String msg);
  }

  /** 设置名：开关（默认开，只管厂商系统）；请虚拟机关掉它后台的应用（默认关）；连着几次还过以后很快就出错停了 */
  static final String PREF = "memFlow", TRIM_PREF = "memFlowTrim", BAD_PREF = "memFlowBad";
  static final String TITLE = "厂商系统：内存用多少占多少", TRIM_TITLE = "厂商系统：手机很紧张时先关虚拟机里的后台应用";
  static final String ARG = "um_mem_flow";
  static final int MAX_BAD = 2;

  /** 多久看一眼手机：读一个文件、问一次系统服务，不进虚拟机 */
  static final long STEP_MS = 2_000;
  /** 多久记一行：头十分钟 20 秒一行，后面没还过就一分钟一行 */
  static final long SAY_MS = 20_000, SAY_LATER_MS = 60_000, LATER_MS = 600_000;
  /** 手机不宽松时，虚拟机里的数最多这么旧 */
  static final long FRESH_MS = 6_000;
  /** 问了这么久没答：重新问 */
  static final long LOST_MS = 30_000;
  /** 内核起来后这么久还没答过：没有这个功能 */
  static final long MUTE_MS = 40_000;
  /** 还过以后这么快就出错停了：不排除是它弄坏的 */
  static final long SUSPECT_MS = 60_000;

  /** 开机时带的参数：听哪个文件；解压过的数据不再另留一份压缩的（读 128 KB 会留 1–2 块 4 KB，占文件缓存的 3–7%，按厂商镜像里的真文件算的） */
  static List<String> args(File ctl) {
    return Arrays.asList(ARG + "=" + ctl.getPath(), "um_erofs_cache=0");
  }

  static File file(File vmDir) {
    return new File(vmDir, "memflow");
  }

  /** 起内核以前：文件要在，上一次的回答不能还在 */
  static void prepare(File ctl) throws IOException {
    out(ctl).delete();
    try (RandomAccessFile f = new RandomAccessFile(ctl, "rw")) {
      f.setLength(0);
    }
  }

  private static File out(File ctl) {
    return new File(ctl.getPath() + ".out");
  }

  private final android.content.SharedPreferences prefs;
  private final Io io;
  private final File proc;
  private volatile Session cur;

  MemFlow(android.content.SharedPreferences prefs, Io io, File proc) {
    this.prefs = prefs;
    this.io = io;
    this.proc = proc;
  }

  /** 现在是它在管（内核答过话）。{@link MemGive} 看见是真就不动 */
  boolean live() {
    Session s = cur;
    return s != null && s.running && s.heardAt >= 0 && prefs.getBoolean(PREF, true);
  }

  /** 虚拟机起来了 */
  synchronized void start(File ctl) {
    end();
    cur = new Session(ctl);
    Thread t = new Thread(cur, "mem-flow");
    t.setDaemon(true);
    t.start();
  }

  /** 虚拟机停了。之后 {@link #judge} 还要用 */
  synchronized void end() {
    if (cur != null) cur.running = false;
  }

  /** 这次是怎么停的：连着 MAX_BAD 次都是刚还过就出错停了，先关掉；好好停的从头数 */
  synchronized void judge(boolean crashed) {
    Session s = cur;
    cur = null;
    if (s == null || s.gaveAt < 0) return;
    s.running = false;
    if (!crashed || now() - s.gaveAt > SUSPECT_MS) {
      if (prefs.contains(BAD_PREF)) prefs.edit().remove(BAD_PREF).apply();
      return;
    }
    int n = prefs.getInt(BAD_PREF, 0) + 1;
    prefs.edit().putInt(BAD_PREF, n).putBoolean(PREF, n < MAX_BAD && prefs.getBoolean(PREF, true)).apply();
    if (n >= MAX_BAD) io.log(MemGive.LOG + "连着 " + n + " 次刚还过内存虚拟机就出错停了，不知道和它有没有关系，先把「" + TITLE + "」关掉（开发者选项里可以再打开）");
  }

  long now() {
    return SystemClock.elapsedRealtime();
  }

  /** 交换区还剩多少 MB；读不到是 -1 */
  static long swapFree(File proc) {
    try (FileInputStream in = new FileInputStream(new File(proc, "meminfo"))) {
      byte[] b = new byte[4096];
      int n = in.read(b);
      String v = n <= 0 ? null : HostProcs.statusField(new String(b, 0, n, StandardCharsets.US_ASCII), "SwapFree");
      return v == null ? -1 : Long.parseLong(v.replace("kB", "").trim()) / 1024;
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  /** 一次开机。{@link #step} 单元测试直接调 */
  final class Session implements Runnable {
    private final File ctl, out;
    private final MemPlan plan = new MemPlan();
    volatile boolean running = true;
    /** 内核上一次答话、上一次真的还了，是什么时候；-1 = 没有 */
    volatile long heardAt = -1, gaveAt = -1;
    private final long began = now();
    private long seq, sentAt, saidAt = began;
    /** 等着的那次是要内存的（不是只问一声）；还没答完 */
    private boolean pending, asking;
    private MemPlan.Guest guest;
    /** 上一行日志时的数：一共还了、丢了、用了多少毫秒、读回来多少 */
    private long[] was = {0, 0, 0, -1};
    private String held;
    private boolean may = true;

    Session(File ctl) {
      this.ctl = ctl;
      out = out(ctl);
    }

    @Override
    public void run() {
      while (running) {
        try {
          if (!step()) running = false;
        } catch (RuntimeException e) {  // 系统服务偶尔会抛；下次再看
          io.log(MemGive.LOG + "出错 " + e);
        }
        try {
          Thread.sleep(STEP_MS);
        } catch (InterruptedException e) {
          return;
        }
      }
    }

    private void send(MemPlan.Ask a) {
      String l = MemPlan.Ask.line(++seq, a);
      byte[] b = Arrays.copyOf(l.getBytes(StandardCharsets.US_ASCII), 192);
      Arrays.fill(b, l.length(), b.length, (byte) ' ');  // 一次写完、一样长：不会留下上一行的尾巴
      try (RandomAccessFile f = new RandomAccessFile(ctl, "rw")) {
        f.write(b);
        pending = true;
        sentAt = now();
        asking = a != null;
      } catch (IOException e) {
        io.log(MemGive.LOG + "写不了 " + ctl.getName() + "：" + e.getMessage());
      }
    }

    private MemPlan.Guest read() {
      try (FileInputStream in = new FileInputStream(out)) {
        byte[] b = new byte[1024];
        int n = in.read(b);
        return n <= 0 ? null : MemPlan.Guest.parse(new String(b, 0, n, StandardCharsets.US_ASCII));
      } catch (IOException e) {
        return null;
      }
    }

    private void listen(long now) {
      MemPlan.Guest g = read();
      if (g == null || g.seq != seq || !pending) return;
      if (heardAt < 0) was[3] = g.refault;
      heardAt = now;
      if (g.busy) return;  // 刚收到，还在做
      guest = g;
      pending = false;
      if (asking && g.given > 0) gaveAt = now;
      plan.heard(g, asking, now);
    }

    /** 看一次。返回 false = 这次开机不用再看了 */
    boolean step() {
      long now = now();
      listen(now);
      if (heardAt < 0 && now - began > MUTE_MS) {
        io.log(MemGive.LOG + "这个内核不会按手机余量归还，用老办法");
        return false;
      }
      MemPlan.Host h = new MemPlan.Host(io.phone(), swapFree(proc));
      boolean desktop = io.desktop(), on = prefs.getBoolean(PREF, true);
      String no = on ? io.busy() : "开关关着";
      if (on != may && !on && pending && asking) send(null);  // 正做着的也停下
      may = on;
      if (no == null) {
        MemPlan.Ask a = plan.next(h, guest, desktop, now);
        if (a != null) send(a);
        else if (prefs.getBoolean(TRIM_PREF, false) && plan.trim(h, desktop, now)) trim();
      }
      if (pending && now - sentAt > LOST_MS) pending = false;
      long[] is = guest == null ? was : new long[] {guest.allGiven, guest.allDropped, guest.allMs, guest.refault};
      if (now - saidAt >= (now - began < LATER_MS || is[0] > was[0] ? SAY_MS : SAY_LATER_MS)) {
        io.log(LogDigest.FLOW + MemPlan.say(h, guest, guest == null ? io.held() : -1, (now - saidAt) / 1000, is[0] - was[0], is[1] - was[1], is[2] - was[2],
            was[3] < 0 ? 0 : is[3] - was[3], plan.extra)
            + (no == null || no.equals(held) ? "" : "；先不还：" + no));
        held = no;
        saidAt = now;
        was = is;
      }
      // 只问一声：下一行、下一次决定要新的数。正做着的不打断
      if (!pending && (guest == null || now - heardAt >= (MemGive.Gate.near(h.p) ? FRESH_MS : SAY_MS - STEP_MS))) send(null);
      return true;
    }

    private void trim() {
      try {
        GuestShell.Res r = io.run("am kill-all");
        io.log(MemGive.LOG + "手机很紧张，虚拟机里没什么可还的了，请它关掉后台的应用" + (r.rc == 0 ? "" : "，没做成（" + r.rc + "）"));
      } catch (IOException e) {
        io.log(MemGive.LOG + "想关掉虚拟机里后台的应用，没做成：" + e.getMessage());
      }
    }
  }
}
