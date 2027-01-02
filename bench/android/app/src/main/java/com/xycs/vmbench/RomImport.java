package com.xycs.vmbench;

import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import com.xycs.vmbench.rom.RomInput;
import com.xycs.vmbench.rom.RomReport;
import com.xycs.vmbench.rom.RomSlot;
import com.xycs.vmbench.rom.RomUnpack;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 把「ROM 检查」刚查过的厂商包导入成一个系统：分区解到系统库的一个新位置里，以后新建虚拟手机时能选。
 * 只读用户选的文件，不改它们。检查时就解开了的（{@link RomScan}）直接用解好的那份。要占满手机几分钟，所以虚拟机开着时不做，做的时候也不能开机（{@link VmEngine#cannotStart}）。
 */
public final class RomImport {
  private final VmEngine engine;
  private final Handler ui = new Handler(Looper.getMainLooper());

  /** 正在导入 */
  public volatile boolean active;
  /** 用户点了取消，还没停下来 */
  public volatile boolean stopping;
  /** 导入好了的那个系统的编号 */
  public volatile String doneId;
  /** doneId、error 说的是哪个检查结果：又查了别的包，就和它没关系了 */
  public volatile RomReport doneFor;
  /** 没导入成的原因 */
  public volatile String error;

  private volatile CancellationSignal signal;
  /** 用户选了只留开机要用的分区，说的是哪个检查结果。换一个包就回到全部留下 */
  private volatile RomReport leanFor;

  RomImport(VmEngine e) {
    engine = e;
  }

  public boolean lean(RomReport r) {
    return leanFor == r;
  }

  public void lean(RomReport r, boolean on) {
    leanFor = on ? r : null;
    engine.changed();
  }

  /** 检查时手机放不下、没能留的分区，现在还要腾出多少才够。要问手机的空间，别在重组里直接调 */
  public long toFree(RomReport r) {
    return Math.max(0, r.slot().missed() + VmStore.RESERVE - VmStore.disk.free(engine.store.ctx.getFilesDir()));
  }

  /** 这个包现在不能导入的原因；null = 可以。要问手机的空间，别在重组里直接调 */
  public String cannotStart(RomReport r) {
    if (r.slot() == null) return "请重新检查一次";
    if (r.slot().why != null) return r.slot().why;
    if (engine.rom.copied && !engine.rom.kept()) return "这个文件不能直接读（多半在网盘里）。先把它下载到手机里，再从手机里选、重新检查";
    if (engine.rom.report != r || engine.rom.uri == null) return "请重新选这个包，再检查一次";
    if (active) return "正在导入";
    if (engine.running() || engine.busy) return "导入要占满手机几分钟，先把虚拟机关掉";
    if (engine.downloading || engine.gsi.active) return "正在下载系统，等它做完";
    if (engine.measuring()) return "正在测试，等它做完";
    if (engine.importingSys) return "正在导入系统，等它做完";
    if (engine.job != null) return engine.job + "，等它做完";
    return VmStore.noSpace(engine.store.ctx.getFilesDir(), engine.rom.room(r.slot(), lean(r)));
  }

  /** 开始导入。界面线程调；开始不了返回原因 */
  public String start(RomReport r) {
    String why = cannotStart(r);
    if (why == null) why = engine.claimImport(r.slot().title());
    if (why != null) return why;
    active = true;
    stopping = false;
    doneId = null;
    doneFor = null;
    error = null;
    signal = new CancellationSignal();
    engine.changed();
    VmService.update(engine.store.ctx);
    new Thread(() -> work(r), "rom-import").start();
    return null;
  }

  public void cancel() {
    if (!active) return;
    stopping = true;
    engine.cancelImport();
    CancellationSignal s = signal;
    new Thread(() -> {  // 会问到提供文件的那个 App
      try {
        s.cancel();
      } catch (RuntimeException ignored) {  // 那个 App 出的错，不能把我们带崩
      }
    }, "rom-import-cancel").start();
    engine.changed();
  }

  /** 解压用几个线程：每个线程要一二十 MB，手机一般 8 个核、有几个小的 */
  static int threads() {
    return Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 2));
  }

  private void work(RomReport r) {
    PowerManager.WakeLock wl = engine.workLock(RomUnpack.LIMIT_MS);
    RomSlot slot = r.slot();
    SystemImport s = null;
    String err = null, id = null;
    CancellationSignal c = signal;
    try {
      List<java.io.Closeable> open = new ArrayList<>();
      s = engine.rom.takeStage();  // 检查时已经解好了的
      if (s == null) s = engine.store.newGsiSlot();
      engine.sysSlot = s;
      if (stopping) throw new GuestShell.Cancelled();
      int n = threads();
      long t = System.nanoTime();
      RomUnpack un = new RomUnpack(n, () -> android.os.Process.setThreadPriority(5));  // 和检查时一样，让着界面一点
      un.lean = lean(r);
      java.io.File to = s.dir;
      un.room = x -> VmStore.requireSpace(to, x);
      try {
        List<RomInput> in = engine.rom.open(() -> stopping, c, open);
        if (in == null) throw new IOException("打不开这个文件，请重新选一次");
        long[] said = {0};
        String line = s.importRom(in, slot, un, (what, d, all) -> {
          synchronized (said) {  // 几个线程都会来；一秒最多说几次
            long now = System.nanoTime();
            if (now - said[0] < 200_000_000L && d < all) return;
            said[0] = now;
          }
          engine.sysWhat = what;
          engine.sysDone = d;
          engine.sysAll = all;
          engine.changed();
          VmService.progress(engine.store.ctx);
        });
        MakerBuzz.imported(s, slot);
        double sec = (System.nanoTime() - t) / 1e9;
        engine.post("导入厂商系统完成：" + line + String.format(java.util.Locale.ROOT, "，%d 个线程，%.0f 秒", n, sec));
        for (String x : un.notes) engine.post("  " + x);
      } finally {
        RomScan.shutAll(open);
      }
      engine.store.relinkGsis();  // 删掉过又导回来的：原来用它的虚拟手机接着用，/data 不动
      id = s.id();
    } catch (SecurityException e) {
      err = "手机不让读这个文件了，请重新选一次";
    } catch (Throwable e) {  // 也接 OutOfMemoryError：不然一直停在「正在导入」
      err = stopping || s != null && s.cancel ? new GuestShell.Cancelled().getMessage()
          : e instanceof OutOfMemoryError ? "手机给 App 的内存不够，关掉别的 App 再试" : FriendlyError.of(e);
    }
    boolean again = engine.rom.used();
    if (err != null) {
      if (s != null) s.delete();  // 只删这次新建的位置，以前导入的都不动
      engine.post("导入厂商系统没做成");  // 原因里可能有文件名，不进日志
    }
    engine.releaseImport();
    String why = err, made = id;
    ui.post(() -> {
      active = false;
      stopping = false;
      doneId = made;
      doneFor = r;
      error = why;
      if (why != null && again) engine.rom.uri = null;  // 解好的也删了：要重新选、重新检查
      if (made != null) VmService.notifyDone(engine.store.ctx, "厂商系统导入好了", "可以用它新建虚拟手机了");
      VmEngine.unlock(wl);
      VmService.update(engine.store.ctx);
      engine.changed();
    });
  }
}
