package com.xycs.vmbench;

import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 厂商系统：从开机第一秒起，就按手机还剩多少内存让虚拟机一点一点地还（内核补丁「um_mem_flow」）。要不要、要多少由 {@link MemPlan} 定，这里只管跑腿。
 *
 * <p>和 {@link MemGive} 的分别：那个要等安卓开完机、经过虚拟机里的 shell，隔几分钟才来一次；这个写一个文件，虚拟机的内核每半秒看一眼，不经过安卓。
 * 平常它只还空闲的，这时 MemGive 只在后台动，照 v161 的办法丢文件缓存，两边错开（{@link #hush}）；打开 {@link #CACHE_PREF} 才全归它管（{@link #live}），MemGive 不动。
 * 关掉、内核不认识、内核不答了、出过错，就和 v161 一样，只有 MemGive。
 */
class MemFlow {
  interface Io {
    /** 手机现在的内存 */
    MemGive.Phone phone();

    /** 现在不能打扰虚拟机的原因；null = 可以。开机没开完不算，但是在测的开机算 */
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

  /** 设置名：开关（默认关，由 {@link MakerBoost} 的第 4 档打开，只管厂商系统）；丢不丢文件缓存（默认关）；请虚拟机关掉它后台的应用（默认关）；连着几次还过以后内核很快就出错停了 */
  static final String PREF = "memFlow", CACHE_PREF = "memFlowCache", TRIM_PREF = "memFlowTrim", BAD_PREF = "memFlowBad";
  static final String TITLE = "厂商系统：空闲的内存随时还给手机", CACHE_TITLE = "厂商系统：手机内存不够时，也按余量丢文件缓存", TRIM_TITLE = "厂商系统：手机很紧张时先关虚拟机里的后台应用";
  static final String ARG = "um_mem_flow";
  static final int MAX_BAD = 2;

  /** 多久看一眼手机：读一个文件、问一次系统服务，不进虚拟机 */
  static final long STEP_MS = 2_000;
  /** 多久记一行：头十分钟 20 秒一行，后面没还过就一分钟一行 */
  static final long SAY_MS = 20_000, SAY_LATER_MS = 60_000, LATER_MS = 600_000;
  /** 手机不宽松时，虚拟机里的数最多这么旧 */
  static final long FRESH_MS = 6_000;
  /** 问了这么久没答：停下，重新问；连着 MAX_LOST 次就交回老办法 */
  static final long LOST_MS = 30_000;
  static final int MAX_LOST = 3;
  /** 这么久没听到它答话，就不算在管 */
  static final long LIVE_MS = 75_000;
  /** 老办法要动手时，这边让开多久 */
  static final long HUSH_MS = 15_000;
  /** 回到前台以后看这么久读回来多少；在后台不到 AWAY_MS 的不算 */
  static final long RETURN_MS = 30_000, AWAY_MS = 5_000;
  /** 内核起来后这么久还没答过：没有这个功能 */
  static final long MUTE_MS = 40_000;
  /** 还过以后这么快就出错停了：不排除是它弄坏的 */
  static final long SUSPECT_MS = 60_000;
  /** 控制台里这样的行才说明可能和它有关：内核自己停了、内存页记错了、它的代码报警。手机在紧张时它几秒就还一次，光看「刚还过」会把别的毛病都算给它 */
  private static final Pattern CLUE = Pattern.compile("Kernel panic - not syncing: (?!Attempted to kill init)|BUG: (?:Bad |unable to handle|kernel NULL)|kernel BUG at |WARNING: .*\\bum_(?:give_back|mem_flow)\\b");

  /** 开机时带的参数：听哪个文件。um_erofs_cache=0（解压过的数据不再另留一份压缩的）不一起带：一次只变一样，想试写在附加内核参数里 */
  static List<String> args(File ctl) {
    return Arrays.asList(ARG + "=" + ctl.getPath());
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

  /** 正在随时还空闲的：开着，而且内核最近答过话。{@link MemGive} 在前台就不用动了 */
  boolean working() {
    Session s = cur;
    return s != null && s.running && s.heardAt >= 0 && s.lost < MAX_LOST && now() - s.heardAt <= LIVE_MS && prefs.getBoolean(PREF, false);
  }

  /** 现在全归它管：连丢缓存也开着。{@link MemGive} 看见是真，在哪里都不动 */
  boolean live() {
    return prefs.getBoolean(CACHE_PREF, false) && working();
  }

  /** 老办法马上要动手：正做着的停下，这边让开一会儿。内核里两边用同一把锁，撞上了老办法会报「没做成」，几次就整次开机不再试 */
  void hush() {
    Session s = cur;
    if (s != null) s.hush();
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

  /** 控制台的一行 */
  void line(String raw) {
    Session s = cur;
    if (s == null || s.clue != null) return;
    String l = CohostCheck.strip(raw);
    if (CLUE.matcher(l).lookingAt()) s.clue = LogDigest.cut(l, 160);
  }

  /**
   * 这次是怎么停的。连着 MAX_BAD 次都是刚还过、内核日志里又有它的线索（{@link #CLUE}）就先关掉；好好停的从头数。
   * other = 已经看得出是别的原因（系统服务反复死、数据坏了……），不算，也不清
   */
  synchronized void judge(boolean crashed, boolean other) {
    Session s = cur;
    cur = null;
    if (s == null) return;
    s.running = false;
    if (!crashed) {
      if (prefs.contains(BAD_PREF)) prefs.edit().remove(BAD_PREF).apply();
      return;
    }
    if (other || s.clue == null || s.gaveAt < 0 || now() - s.gaveAt > SUSPECT_MS) return;
    int n = prefs.getInt(BAD_PREF, 0) + 1;
    prefs.edit().putInt(BAD_PREF, n).putBoolean(PREF, n < MAX_BAD && prefs.getBoolean(PREF, false)).apply();
    io.log(MemGive.LOG + "刚还过内存，内核就出错停了（" + s.clue + "），连着第 " + n + " 次" + (n < MAX_BAD ? "" : "，不知道和它有没有关系，先把「" + TITLE + "」关掉（开发者选项「" + MakerBoost.TITLE + "」里重新选一次就打开）"));
  }

  /** 是自动关掉的：每次开机说一声，不然摘要里看不出为什么没有它 */
  void sayOff() {
    int n = prefs.getInt(BAD_PREF, 0);
    if (n >= MAX_BAD && !prefs.getBoolean(PREF, false)) io.log(MemGive.LOG + "「" + TITLE + "」以前连着 " + n + " 次刚还过就出错停了，自动关掉了，这次没带");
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
    /** 连着几次等不到回答 */
    volatile int lost;
    /** 内核日志里像是和它有关的头一行 */
    volatile String clue;
    private final long began = now();
    private long seq, sentAt, saidAt = began, quiet = Long.MIN_VALUE;
    /** 等着的那次是要内存的（不是只问一声）、是连缓存一起要的；还没答完 */
    private boolean pending, asking, dropping;
    private MemPlan.Guest guest;
    private long guestAt;
    /** 上一行日志时的数：一共还了、丢了、用了多少毫秒、读回来多少 */
    private long[] was = {0, 0, 0, -1};
    private String held;
    /** 什么时候切到后台的、那时一共丢了多少；什么时候回来的、那时一共读回来多少、走了多少秒、其间丢了多少 */
    private long leftAt = -1, leftDropped, backAt = -1, backRead, away, awayDropped;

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
        dropping = asking && a.floor != MemPlan.Ask.NO_CACHE;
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
      if (lost >= MAX_LOST) io.log(MemGive.LOG + "内核又答话了");
      lost = 0;
      if (g.busy) return;  // 刚收到，还在做
      guest = g;
      guestAt = now;
      pending = false;
      if (asking && g.given > 0) gaveAt = now;
      plan.heard(g, asking, now);
    }

    /** 正做着的停下。做了多少不知道，等内核答这一声时看累计的数 */
    private void cancel() {
      plan.lost();
      send(null);
    }

    void hush() {
      synchronized (this) {
        if (!running || heardAt < 0) return;
        quiet = now() + HUSH_MS;
        if (!pending || !asking) return;
        cancel();
      }
      for (int i = 0; i < 15; i++) {  // 内核半秒看一眼；等它放手，最多一秒半
        MemPlan.Guest g = read();
        if (g != null && g.seq == seq) return;
        SystemClock.sleep(100);
      }
    }

    /** 看一次。返回 false = 这次开机不用再看了 */
    synchronized boolean step() {
      long now = now();
      listen(now);
      if (heardAt < 0 && now - began > MUTE_MS) {
        io.log(MemGive.LOG + "这个内核不会按手机余量归还，用老办法");
        return false;
      }
      MemPlan.Host h = new MemPlan.Host(io.phone(), swapFree(proc));
      boolean desktop = io.desktop();
      plan.cache = prefs.getBoolean(CACHE_PREF, false);
      String no = !prefs.getBoolean(PREF, false) ? "开关关着" : now < quiet ? "老办法正在还" : io.busy();
      if (pending && asking && (no != null || dropping && !plan.cache)) cancel();  // 关了开关、开始测试或者拍快照：正做着的也停下
      if (pending && now - sentAt >= LOST_MS) {
        if (heardAt >= 0 && ++lost == MAX_LOST) io.log(MemGive.LOG + "内核连着 " + MAX_LOST + " 次没答（" + (now - heardAt) / 1000 + " 秒），交回老办法");
        cancel();
      }
      if (no == null && lost < MAX_LOST) {
        MemPlan.Ask a = plan.next(h, guest, now);
        if (a != null) send(a);
        else if (prefs.getBoolean(TRIM_PREF, false) && plan.trim(h, desktop, now)) trim();
      }
      returned(h.p.back, now);
      long[] is = guest == null ? was : new long[] {guest.allGiven, guest.allDropped, guest.allMs, guest.refault};
      if (now - saidAt >= (now - began < LATER_MS || is[0] > was[0] ? SAY_MS : SAY_LATER_MS)) {
        io.log(LogDigest.FLOW + MemPlan.say(h, guest, guest == null ? io.held() : -1, (now - guestAt) / 1000, (now - saidAt) / 1000, is[0] - was[0], is[1] - was[1], is[2] - was[2],
            was[3] < 0 ? 0 : is[3] - was[3], plan.extra)
            + (no == null || no.equals(held) ? "" : "；先不还：" + no));
        held = no;
        saidAt = now;
        was = is;
      }
      // 只问一声：下一行、下一次决定要新的数。正做着的不打断
      if (!pending && (guest == null || now - guestAt >= (MemGive.Gate.near(h.p) ? FRESH_MS : SAY_MS - STEP_MS))) send(null);
      return true;
    }

    /** 从后台回来以后半分钟里读回来多少，记一行：后台能丢多少缓存照这个定 */
    private void returned(boolean back, long now) {
      if (back) {
        backAt = -1;
        if (leftAt >= 0) return;
        leftAt = now;
        leftDropped = guest == null ? 0 : guest.allDropped;
        return;
      }
      if (leftAt >= 0) {
        if (guest != null && now - leftAt >= AWAY_MS) {
          backAt = now;
          backRead = guest.refault;
          away = (now - leftAt) / 1000;
          awayDropped = guest.allDropped - leftDropped;
        }
        leftAt = -1;
      }
      if (backAt < 0 || now - backAt < RETURN_MS) return;
      if (guestAt - backAt < RETURN_MS) {
        if (!pending) send(null);
        return;
      }
      io.log(LogDigest.FLOW + "回到前台 " + (guestAt - backAt) / 1000 + " 秒里读回 " + (guest.refault - backRead) + "（在后台 " + away + " 秒，按余量丢了 " + awayDropped + "）");
      backAt = -1;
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
