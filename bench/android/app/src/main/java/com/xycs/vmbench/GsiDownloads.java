package com.xycs.vmbench;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 下载 GSI 和官方模拟器镜像（{@link GsiCatalog}）：下载 → 校验 → 导入 → 删掉下载包。一次一个；下到一半的放在 files/gsi-download/，
 * App 被杀、换网络都接着下。
 *
 * <p>和别的活怎么错开：下载官方镜像、手动导入、后台活（runJob）在做时不开始；自己在下载时，前两样不让开始，后台活可以做
 * （不碰同样的文件），但导入那一步要独占：等后台活做完再导，导的时候后台活不让开始（{@link VmEngine#claimImport}）。
 * 下载、导入都不耽误开着的虚拟机。
 *
 * <p>start / pause / cancel 在界面线程调。
 */
public final class GsiDownloads {
  static final String DIR = "gsi-download";
  static final String GET = "下载", CHECK = "校验", WAIT = "等着导入", IMPORT = "导入";
  private static final String TERMS = "gsiTerms";

  interface Net {
    Downloader.Conn open(GsiCatalog.Entry x, long from) throws IOException;
  }

  private final VmEngine engine;
  private final VmStore store;
  private final File dir;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Downloader dl = new Downloader(() -> this.stop);
  Net net = (x, from) -> Downloader.https(x.url, x.hosts, from);

  /** 正在下的，或者停在半路的那一份；没有是 null */
  volatile GsiCatalog.Entry entry;
  public volatile boolean active;
  /** 做到哪一步：{@link #GET} … {@link #IMPORT} */
  volatile String what = GET;
  volatile long done, total;
  /** 这次连上的时刻和当时已有多少：算速度用 */
  volatile long startedAt, startBytes;
  /** 正在等什么（网络重试、别的活）；没在等是 null */
  volatile String note;
  /** 停下来的原因；没停过是 null */
  volatile String error;
  /** 刚下好的那一份和它的系统编号；页面看过就 {@link #clearDone} */
  volatile GsiCatalog.Entry doneEntry;
  volatile String doneId;

  private volatile boolean stop, cancelling;
  private volatile SystemImport slot;

  GsiDownloads(VmEngine engine) {
    this.engine = engine;
    store = engine.store;
    dir = new File(store.ctx.getFilesDir(), DIR);
    if (dir.isDirectory()) load();
  }

  private File archive() {
    return new File(dir, "archive");
  }

  private File job() {
    return new File(dir, "JOB");
  }

  /** 打开 App：上次下到一半的当成暂停，不自己用流量接着下 */
  private void load() {
    GsiCatalog.Entry x = null;
    try (FileInputStream in = new FileInputStream(job())) {
      byte[] b = new byte[1024];
      int n = in.read(b);
      JSONObject o = new JSONObject(new String(b, 0, Math.max(n, 0), StandardCharsets.UTF_8));
      x = GsiCatalog.get(store.ctx).find(o.getString("id"));
      if (x != null && !x.sha256.equals(o.getString("sha256"))) x = null;  // App 更新后换了文件：旧的一半接不上
    } catch (IOException | JSONException ignored) {
    }
    // 导入完、还没来得及删下载包就被杀了：也不用留
    if (x == null || installed(x) != null) {
      VmStore.deleteTree(dir);
      return;
    }
    entry = x;
    done = archive().length();
    total = x.size;
    error = DownloadRetry.PAUSED;
  }

  /** 下载目录占多少 */
  static long usedBytes(VmStore s) {
    return VmStore.usedBytes(new File(s.ctx.getFilesDir(), DIR));
  }

  // ---- 能不能下 ----

  /** 这一份已经在手机上了：它的系统；没有是 null */
  SystemImport installed(GsiCatalog.Entry x) {
    for (SystemImport s : store.gsis()) if (x.is(s.info())) return s;
    return null;
  }

  /** Google 的条款按安卓版本分，每个版本同意一次 */
  boolean agreed(GsiCatalog.Entry x) {
    return x.terms == null || store.prefs().getStringSet(TERMS, new HashSet<>()).contains(x.android);
  }

  void agree(GsiCatalog.Entry x) {
    Set<String> s = new HashSet<>(store.prefs().getStringSet(TERMS, new HashSet<>()));
    if (s.add(x.android)) store.prefs().edit().putStringSet(TERMS, s).apply();
  }

  /** 正在下的（停在半路的）那一份叫什么 */
  String name() {
    GsiCatalog.Entry x = entry;
    return x == null ? "系统" : x.title();
  }

  private boolean mine(GsiCatalog.Entry x) {
    GsiCatalog.Entry e = entry;
    return e != null && e.id.equals(x.id);
  }

  /** 还要多少空间：没下的部分 + 解开的系统（别的一份下到一半的会先删掉，算腾出来的） */
  long need(GsiCatalog.Entry x) {
    long have = done;
    return mine(x) ? x.size - have + x.unpacked : x.size + x.unpacked - (entry != null ? have : 0);
  }

  /** 空间不够的原因；够是 null */
  String noSpace(GsiCatalog.Entry x) {
    return VmStore.noSpace(store.ctx.getFilesDir(), need(x));
  }

  /** 现在下不了 x 的原因；null = 可以 */
  String cannotStart(GsiCatalog.Entry x) {
    if (cancelling) return "正在取消上一个，稍等一下";
    if (active) return mine(x) ? "已经在下了" : "正在下载「" + name() + "」，一次只下一个";
    if (engine.downloading) return "正在下载 Android 14 原版，等它下完再来";
    if (engine.importingSys) return "正在导入系统，等导入完再来";
    if (engine.job != null) return engine.job + "，等它做完再来";
    if (GpuProbe.busy()) return "GPU 探路在跑，等它做完再来";
    if (installed(x) != null) return "这个已经下载过了，在「系统」里";
    if (!agreed(x)) return "要先看过并同意 Google 的条款";
    return noSpace(x);
  }

  // ---- 下载 ----

  /** 开始下（停在半路的就是接着下）；开始不了返回原因。下到一半的是别的一份时，那一份会删掉（调用方先问过） */
  String start(GsiCatalog.Entry x) {
    String why = cannotStart(x);
    if (why != null) return why;
    boolean wipe = !mine(x);
    stop = false;
    active = true;
    entry = x;
    clearDone();
    error = null;
    note = null;
    what = GET;
    done = wipe ? 0 : archive().length();
    total = x.size;
    startBytes = done;
    startedAt = SystemClock.elapsedRealtime();
    engine.changed();
    VmService.update(store.ctx);
    engine.post("开始下载系统：" + x.url);
    new Thread(() -> work(x, wipe), "gsi-download").start();
    return null;
  }

  private void work(GsiCatalog.Entry x, boolean wipe) {
    android.os.PowerManager.WakeLock wl = engine.workLock(4 * 3600_000L);
    String err = null, id = null;
    try {
      if (wipe) VmStore.deleteTree(dir);
      if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了目录 " + dir);
      write(job(), new JSONObject().put("id", x.id).put("sha256", x.sha256).toString());
      File f = archive();
      DownloadRetry.run(() -> dl.fetch(f, x.size, from -> net.open(x, from), this::got), retry);
      step(CHECK, 0, x.size);
      if (!dl.digest(f, "SHA-256", x.size, this::step).equals(x.sha256)
          || x.sha1 != null && !dl.digest(f, "SHA-1", x.size, this::step).equals(x.sha1)) {
        if (!f.delete()) f.deleteOnExit();
        throw new IOException("下载的文件和清单里的对不上（校验不一致），已经删掉，没有导入。请重新下载");
      }
      id = install(x, f);
      VmStore.deleteTree(dir);
      engine.post("下载系统完成：" + x.title() + "（" + x.build + "）");
    } catch (Throwable e) {  // 也接 OutOfMemoryError：不然 active 一直不清
      err = stop || e instanceof DownloadRetry.Stopped || e instanceof GuestShell.Cancelled ? DownloadRetry.PAUSED : FriendlyError.of(e);
      engine.post("下载系统没做完：" + err);
    }
    String why = err, made = id;
    ui.post(() -> {
      note = null;
      what = GET;
      if (made != null) {
        entry = null;
        done = 0;
        doneEntry = x;
        doneId = made;
      } else {
        done = archive().length();
        total = x.size;
        error = why;
      }
      active = false;
      if (made != null) VmService.notifyDone(store.ctx, "「" + x.title() + "」下好了", "可以用它新建虚拟手机了");
      VmEngine.unlock(wl);
      VmService.update(store.ctx);
      engine.changed();
    });
  }

  /** 导入成一个新的系统，返回编号。没做完的那份会删掉，下载包留着 */
  private String install(GsiCatalog.Entry x, File f) throws Exception {
    step(WAIT, 0, 0);
    for (String busy; (busy = engine.claimImport(x.title())) != null; Thread.sleep(300)) {
      dl.checkStop();
      note = "已经下好，等「" + busy + "」做完再导入";
      engine.changed();
    }
    note = null;
    SystemImport s = null;
    try {
      VmStore.requireSpace(dir, x.unpacked);
      s = store.newGsiSlot();
      s.origin = x.origin();
      slot = s;
      engine.sysSlot = s;
      dl.checkStop();  // 在 slot 放好之前点的停
      step(IMPORT, 0, x.size);
      if (x.image()) s.importImage(f, x.title(), x.api, (w, d, t) -> step(IMPORT, d, t));
      else try (InputStream in = new FileInputStream(f)) {
        s.importFrom(in, x.title(), x.size, (w, d, t) -> step(IMPORT, d, t));
      }
      // 下面就要删下载包了：先让系统真的落盘，手机这时断电也不能两头都没有（别的分区和 INFO 写完时已经落盘）
      sync(s.system());
      SparseFiles.syncDir(s.dir);
      store.relinkGsis();  // 删掉过又下回来的：原来用它的虚拟手机接着用，/data 不动
      return s.id();
    } catch (Throwable e) {
      if (s != null) s.delete();
      throw e;
    } finally {
      slot = null;
      engine.releaseImport();
    }
  }

  private static void sync(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.getFD().sync();
    }
  }

  private static void write(File f, String s) throws IOException {
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write(s.getBytes(StandardCharsets.UTF_8));
      o.getFD().sync();
    }
  }

  /** 下载中的一步。别的活（复制、快照）可能同时在用空间：快满了就停，下好的留着 */
  private void got(String w, long d, long t) throws IOException {
    if (VmStore.disk.free(dir) < VmStore.RESERVE / 4) throw new IOException("手机空间不够，下载停了；腾出空间后可以接着下");
    step(w, d, t);
  }

  private void step(String w, long d, long t) {
    if (!w.equals(WAIT)) note = null;
    what = w;
    done = d;
    total = t;
    if (w.equals(IMPORT)) {  // 「导入 GSI」页、系统库看的是引擎那几个
      engine.sysDone = d;
      engine.sysAll = t;
    }
    engine.changed();
    VmService.progress(store.ctx);
  }

  private final DownloadRetry.Env retry = new DownloadRetry.Env() {
    @Override
    public boolean stopped() {
      return stop;
    }

    @Override
    public long have() {
      return archive().length();
    }

    @Override
    public void broke(String why, int secs) {
      engine.post("下载系统断了：" + why + "，" + secs + " 秒后重试");
    }

    @Override
    public void waiting(String why, int secs, int tryNo) {
      note = secs > 0 ? why + "，" + secs + " 秒后自动重试（第 " + tryNo + " 次）" : "正在重新连接……";
      startBytes = have();
      startedAt = SystemClock.elapsedRealtime();
      engine.changed();
    }

    @Override
    public void sleepSecond() throws InterruptedException {
      Thread.sleep(1000);
    }
  };

  // ---- 停 ----

  /** 校验、导入只有几分钟，停了也是从头来，只给取消 */
  boolean canPause() {
    return active && !cancelling && (what.equals(GET) || what.equals(WAIT));
  }

  void pause() {
    if (canPause()) halt();
  }

  private void halt() {
    stop = true;
    dl.disconnect();
    SystemImport s = slot;
    if (s != null) s.cancel = true;
  }

  /** 不要了：下到一半的、导到一半的都删掉 */
  void cancel() {
    if (cancelling || entry == null) return;
    cancelling = true;
    halt();
    new Thread(() -> {
      while (active) SystemClock.sleep(50);
      VmStore.deleteTree(dir);
      ui.post(() -> {
        cancelling = false;
        forget();
      });
    }, "gsi-cancel").start();
  }

  boolean cancelling() {
    return cancelling;
  }

  void clearDone() {
    doneEntry = null;
    doneId = null;
  }

  /** 文件已经删了（取消、删除全部数据）：状态回到什么都没下 */
  void forget() {
    if (active) return;
    clearDone();
    entry = null;
    done = 0;
    total = 0;
    error = null;
    note = null;
    what = GET;
    engine.changed();
  }
}
