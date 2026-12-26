package com.xycs.vmbench;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import com.xycs.vmbench.rom.RomCheck;
import com.xycs.vmbench.rom.RomException;
import com.xycs.vmbench.rom.RomReport;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * 「ROM 检查」在 App 里的这一半：打开用户选的文件、在后台查、记住结果。怎么查在 {@link com.xycs.vmbench.rom.RomCheck}。
 *
 * <p>只读，不碰虚拟机，所以不占 {@link VmEngine#job}：查的时候照样能开机、关机。只和测速错开（两边的数字都会不准）。
 * 页面关了、切到后台都接着查：前台服务和唤醒锁跟着 {@link VmEngine#working}。
 *
 * <p>给不了随机读的文件（多半在网盘里）：说清楚，用户同意了才复制一份。复制出来的文件一建好就删掉名字，
 * 只靠打开着的描述符读，查完、出错、App 被杀都不会留下几个 GB。
 */
public final class RomScan {
  static final String TITLE = "ROM 检查";
  /** 上次的结果（{@link #copyText}），App 重开以后还能看到 */
  static final String FILE = "romcheck.txt";
  /** 开始查就先写这句，查完换成结果：下次打开还是这句，就是查到一半 App 没了 */
  static final String HALF = "上次查到一半，App 没了（多半是手机内存不够）。先关掉虚拟机和别的 App，再查一次。";
  /** 虚拟机开着时，手机可用内存少于前一个就不开始，查的时候少于后一个就停：检查要一百多 MB，不能害得虚拟机被系统关掉 */
  static final long START_MB = 1000, STOP_MB = 500;

  /** 打开用户选的文件；单测里换掉 */
  interface Files {
    /** 能随机读的；给不了是 null 或者抛异常 */
    FileInputStream seek(Uri u, CancellationSignal c) throws IOException;

    /** 只能从头读的 */
    InputStream stream(Uri u, CancellationSignal c) throws IOException;

    String name(Uri u, CancellationSignal c);

    /** 多大；不知道是 -1 */
    long size(Uri u, CancellationSignal c);

    /** 手机可用内存 MB；不知道是 -1 */
    long avail();
  }

  public enum Phase {
    IDLE,
    OPEN,
    COPY,
    CHECK
  }

  private final VmEngine engine;
  private final Handler ui = new Handler(Looper.getMainLooper());
  Files files;

  public volatile Phase phase = Phase.IDLE;
  /** 用户点了取消，还没停下来 */
  public volatile boolean stopping;
  /** 正在做的那一步；检查时的百分比；复制时复制了多少（all 不知道是 -1） */
  public volatile String what = "";
  public volatile int percent;
  public volatile long done, all;

  /** 选的文件叫什么。只在这一页显示，不进日志和复制的文字 */
  public volatile String name = "";
  /** 查完的结果；没查完、没查成是 null */
  public volatile RomReport report;
  /** 没查成的原因 */
  public volatile String error;
  /** 没查成时「复制」的文字：原因、包里有什么。没有文件名 */
  public volatile String errorText;
  /** 没查成是因为不能随机读：可以先复制到手机里 */
  public volatile boolean canCopy;
  /** 每有一个新结果加一 */
  public volatile int seq;

  volatile Uri uri;
  /** 查的是复制进来的那份（早删了）：原来的文件不能随机读，导入不了 */
  volatile boolean copied;
  private volatile RomCheck check;
  private volatile CancellationSignal signal;
  /** 正在复制的那个流。取消时从别的线程关掉它，不然读会一直等网络 */
  private volatile InputStream source;
  /** 自己停的：手机内存快不够了 */
  private volatile boolean low;

  RomScan(VmEngine e) {
    engine = e;
    files = new Files() {
      private ContentResolver cr() {
        return engine.store.ctx.getContentResolver();
      }

      // AutoCloseInputStream 管着描述符，只关一次：两边各关一次会被 fdsan 直接杀掉
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
        ParcelFileDescriptor p = cr().openFileDescriptor(u, "r", c);
        return p == null ? null : new ParcelFileDescriptor.AutoCloseInputStream(p);
      }

      @Override
      public InputStream stream(Uri u, CancellationSignal c) throws IOException {
        // openInputStream 里面也是这样打开的，只是不能取消
        android.content.res.AssetFileDescriptor a = cr().openAssetFileDescriptor(u, "r", c);
        return a == null ? null : a.createInputStream();
      }

      private String column(Uri u, String what, CancellationSignal s) {
        try (android.database.Cursor c = cr().query(u, new String[] {what}, null, null, null, s)) {
          return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (OperationCanceledException e) {
          throw e;
        } catch (Exception e) {
          return null;
        }
      }

      @Override
      public String name(Uri u, CancellationSignal c) {
        String s = column(u, android.provider.OpenableColumns.DISPLAY_NAME, c);
        if (s == null) s = u.getLastPathSegment();
        return s == null ? "文件" : s;
      }

      @Override
      public long size(Uri u, CancellationSignal c) {
        String s = column(u, android.provider.OpenableColumns.SIZE, c);
        return s != null && s.matches("\\d{1,18}") ? Long.parseLong(s) : -1;
      }

      @Override
      public long avail() {
        return PhoneMem.availMb(new File("/proc"));
      }
    };
  }

  public boolean busy() {
    return phase != Phase.IDLE;
  }

  private File saved() {
    return new File(engine.store.ctx.getFilesDir(), FILE);
  }

  /** App 重开以前留下的结果；没有是 null。要读文件，别在界面线程调 */
  public String last() {
    if (busy() || !saved().isFile()) return null;
    try (FileInputStream in = new FileInputStream(saved())) {
      byte[] b = new byte[(int) Math.min(saved().length(), 64 << 10)];
      int n = in.read(b);
      return n <= 0 ? null : new String(b, 0, n, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  private void save(String s) {
    if (s == null) {
      saved().delete();
      return;
    }
    try (FileOutputStream o = new FileOutputStream(saved())) {
      o.write(s.getBytes(StandardCharsets.UTF_8));
    } catch (IOException ignored) {  // 记不下来就只管这一次
    }
  }

  /** 「复制」给聊天用的：没有文件名，没有手机的信息 */
  String copyText(RomReport r) {
    return r.toText() + "App 版本 " + engine.version() + "\n";
  }

  /** 不能导入时的「复制原因」，带着整张挂载表 */
  public String copyRefusal(RomReport r) {
    return r.refusal() + "App 版本 " + engine.version() + "\n";
  }

  /** 现在不能查的原因；null = 可以。要读文件，别在重组里直接调 */
  public String cannotStart() {
    if (busy()) return "正在查，等它做完";
    if (engine.importingSys) return "正在导入系统，等导入完";
    if (engine.measuring()) return "正在测试，等它做完再查，不然测出来的不准";
    long m = guarding() ? files.avail() : -1;
    return m >= 0 && m < START_MB ? "虚拟机开着，手机内存只剩 " + m + " MB 能用。先关机再查" : null;
  }

  private boolean guarding() {
    return engine.running() || engine.busy;
  }

  /** 查这个文件。界面线程调；开始不了返回原因 */
  public String start(Uri u) {
    String why = cannotStart();
    if (why == null) begin(u, false);
    return why;
  }

  /** 上次那个文件不能随机读：先复制到手机里再查。界面线程调；开始不了返回原因 */
  public String copyFirst() {
    if (!canCopy || uri == null) return "请重新选一次文件";
    String why = cannotStart();
    if (why == null) begin(uri, true);
    return why;
  }

  public void cancel() {
    if (!busy() || stopping) return;
    stopping = true;
    CancellationSignal s = signal;
    InputStream in = source;
    new Thread(() -> {  // 会问到提供文件的那个 App
      shut(in);
      try {
        if (s != null) s.cancel();
      } catch (RuntimeException ignored) {  // 那个 App 出的错，不能把我们和虚拟机带崩
      }
    }, "rom-cancel").start();
    RomCheck c = check;
    if (c != null) c.cancel();
    engine.changed();
  }

  /** 复制完、点了取消都会来关，只关一次：各关一次可能被 fdsan 直接杀掉。已经换成下一次的流就不动 */
  private synchronized void shut(InputStream in) {
    if (in == null || source != in) return;
    source = null;
    try {
      in.close();
    } catch (IOException | RuntimeException ignored) {
    }
  }

  /**
   * 问提供文件的那个 App：叫什么、多大、打开。它可能要先把几个 GB 下载完才回答，也不一定理会取消，
   * 所以在另一个线程里问；点了取消就不等了，晚打开的流关掉。
   */
  static <T> T ask(java.util.concurrent.Callable<T> q, java.util.function.BooleanSupplier stop) throws IOException {
    Object lock = new Object();
    Object[] got = new Object[2];
    boolean[] st = new boolean[2];  // 问到了；不等了
    new Thread(() -> {
      Object v = null, bad = null;
      try {
        v = q.call();
      } catch (Throwable e) {
        bad = e;
      }
      synchronized (lock) {
        got[0] = v;
        got[1] = bad;
        st[0] = true;
        lock.notifyAll();
        if (!st[1] || !(v instanceof InputStream)) return;
      }
      try {
        ((InputStream) v).close();
      } catch (IOException | RuntimeException ignored) {
      }
    }, "rom-ask").start();
    synchronized (lock) {
      while (!st[0] && !stop.getAsBoolean()) {
        try {
          lock.wait(100);
        } catch (InterruptedException ignored) {
        }
      }
      st[1] = !st[0];
    }
    if (st[1]) throw new GuestShell.Cancelled();
    if (got[1] instanceof IOException) throw (IOException) got[1];
    if (got[1] instanceof RuntimeException) throw (RuntimeException) got[1];
    if (got[1] != null) throw new IOException((Throwable) got[1]);
    @SuppressWarnings("unchecked")
    T v = (T) got[0];
    return v;
  }

  /** 选文件的那一页关了以后，导入时还要再打开一次：把读它的许可留着。只留现在这一个 */
  private void keep(Uri u) {
    android.content.ContentResolver r = engine.store.ctx.getContentResolver();
    int read = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION;
    try {
      r.takePersistableUriPermission(u, read);
    } catch (RuntimeException ignored) {  // 有的 App 不给长期的：照旧能查，页面关了再导入时要重新选
    }
    try {
      for (android.content.UriPermission p : new java.util.ArrayList<>(r.getPersistedUriPermissions())) if (!p.getUri().equals(u)) r.releasePersistableUriPermission(p.getUri(), read);
    } catch (RuntimeException ignored) {
    }
  }

  private void begin(Uri u, boolean copy) {
    keep(u);
    uri = u;
    stopping = false;
    low = false;
    report = null;
    error = null;
    errorText = null;
    canCopy = false;
    what = "";
    percent = 0;
    done = 0;
    all = -1;
    copied = copy;
    if (!copy) name = "";
    signal = new CancellationSignal();
    phase = Phase.OPEN;
    engine.changed();
    VmService.update(engine.store.ctx);
    new Thread(() -> work(u, copy), "rom-check").start();
    Thread w = new Thread(this::watch, "rom-watch");
    w.setDaemon(true);
    w.start();
  }

  private void work(Uri u, boolean copy) {
    PowerManager.WakeLock wl = engine.workLock(4 * 3600_000L);  // 从网盘里复制要很久，和下载 GSI 一样
    long t = android.os.SystemClock.elapsedRealtime();
    RomReport r = null;
    String err = null, share = null;
    boolean can = false, halted = false;
    try {
      android.os.Process.setThreadPriority(5);  // 让着界面和虚拟机一点，又不至于被赶到小核上
      save(HALF);
      CancellationSignal c = signal;
      if (!copy) name = ask(() -> files.name(u, c), () -> stopping);
      engine.changed();
      if (copy) {
        try (RandomAccessFile f = copyIn(u)) {
          r = run(f.getChannel());
        }
      } else {
        FileInputStream in = null;
        try {
          in = ask(() -> files.seek(u, c), () -> stopping);
        } catch (IOException e) {  // 「不是一个完整的文件」之类：从头读也许还行
          if (stopping) throw e;
        }
        if (in == null) {
          err = "打不开这个文件，或者它不能随机读";
          can = true;
        } else {
          try (FileInputStream x = in) {
            r = run(x.getChannel());
          }
        }
      }
    } catch (RomException e) {
      err = e.getMessage();
      can = !copy && e.kind == RomException.Kind.NOT_SEEKABLE;
      halted = e.kind == RomException.Kind.CANCELLED;
    } catch (OperationCanceledException | GuestShell.Cancelled e) {
      halted = true;
    } catch (SecurityException e) {
      err = "手机不让读这个文件了，请重新选一次";
    } catch (Throwable e) {  // 也接 OutOfMemoryError：不然一直停在「正在查」
      err = FriendlyError.of(e);
      share = "打开或者复制文件时出错（" + e.getClass().getSimpleName() + "）";  // 原因里可能有文件名和路径
    }
    if (r == null && (halted || stopping)) {
      err = low ? "手机内存快不够了，先停下来，免得开着的虚拟机被系统关掉。关机以后再查" : new GuestShell.Cancelled().getMessage();
      can = false;
    }
    save(r == null ? null : copyText(r));
    long sec = (android.os.SystemClock.elapsedRealtime() - t) / 1000;
    engine.post(TITLE + "：" + (r != null ? r.result.label : "没查成") + "，用了 " + sec + " 秒");  // 原因里可能有文件名，不进日志
    RomReport ok = r;
    String why = err;
    RomCheck done = check;
    String text = r != null || halted || stopping ? null
        : "==ROM 检查==\n没查成：" + (share == null ? err : share) + "\n" + (done == null ? "" : done.seen()) + "App 版本 " + engine.version() + "\n";
    boolean again = can;
    ui.post(() -> {
      check = null;
      signal = null;
      report = ok;
      error = ok == null ? why : null;
      errorText = text;
      canCopy = again;
      seq++;
      stopping = false;
      phase = Phase.IDLE;
      if (ok != null) VmService.notifyDone(engine.store.ctx, "ROM 查完了", "点这里回到虚拟安卓看结果");
      VmEngine.unlock(wl);
      VmService.update(engine.store.ctx);
      engine.changed();
    });
  }

  private RomReport run(FileChannel ch) throws RomException {
    RomCheck c = new RomCheck();  // 时间从这里开始算，不能早建
    check = c;
    if (stopping) c.cancel();
    phase = Phase.CHECK;
    return c.run(ch, name, (w, p) -> {
      what = w;
      percent = p;
      engine.changed();
      VmService.progress(engine.store.ctx);
    });
  }

  /** 复制到手机里，返回打开着的那份；名字已经删了，关掉就没了 */
  private RandomAccessFile copyIn(Uri u) throws IOException {
    CancellationSignal c = signal;
    long size = ask(() -> files.size(u, c), () -> stopping);
    all = size;
    phase = Phase.COPY;
    engine.changed();
    File dir = engine.store.ctx.getCacheDir();
    VmStore.requireSpace(dir, Math.max(0, size));
    File f = new File(dir, "romcheck.tmp");
    RandomAccessFile out = new RandomAccessFile(f, "rw");
    boolean gone = f.delete(), ok = false;
    try {
      if (!gone) throw new IOException("手机里放不了临时文件");
      out.setLength(0);  // 上次刚建好 App 就没了的
      InputStream in = ask(() -> files.stream(u, c), () -> stopping);
      if (in == null) throw new IOException("读不到这个文件");
      source = in;
      if (stopping) throw new GuestShell.Cancelled();  // 刚打开时点的取消：那时还没有流可关
      byte[] b = new byte[1 << 20];
      long n = 0, look = 0;
      for (int k; (k = in.read(b)) >= 0; ) {
        if (stopping) throw new GuestShell.Cancelled();
        out.write(b, 0, k);
        done = n += k;
        if (n - look < 32 << 20) continue;
        look = n;
        VmStore.requireSpace(dir, 0);  // 不知道有多大的、别的东西也在写的：给虚拟机留着空间
        engine.changed();
        VmService.progress(engine.store.ctx);
      }
      if (n == 0) throw new IOException("这个文件是空的");
      if (size > 0 && n < size) throw new IOException("文件没有读全，网络可能断了");
      ok = true;
      return out;
    } finally {
      shut(source);
      if (!ok) out.close();
    }
  }

  /** 虚拟机开着时盯着手机内存 */
  private void watch() {
    int me = seq;
    while (busy() && seq == me) {
      long m = guarding() ? files.avail() : -1;
      if (m >= 0 && m < STOP_MB && !stopping) {
        low = true;
        cancel();
      }
      android.os.SystemClock.sleep(1000);
    }
  }
}
