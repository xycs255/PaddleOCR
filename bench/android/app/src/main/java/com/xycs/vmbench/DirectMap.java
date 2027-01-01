package com.xycs.vmbench;

import com.xycs.vmbench.rom.DirectBuild;
import com.xycs.vmbench.rom.DirectStore;
import com.xycs.vmbench.rom.RomSlot;
import com.xycs.vmbench.rom.RomTrial;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「系统文件直接映射」：给有虚拟手机在用的每个系统建一份仓库（{@link DirectStore}），开机时把它的路径告诉内核（内核参数 um_direct）。
 *
 * <p>只在没有虚拟机开着、也没有别的活时，在后台低优先级地做，一有别的事就停，下次闲下来重头做；开机不等它。开关默认关：关着时不建、
 * 不带参数。仓库放在系统镜像的目录里，几台用同一个系统就共用一份，删系统、算占用都不用另外管；没有虚拟手机在用了就删掉。
 * 虚拟机刚关先歇一会儿；手机热、省电模式、没插电又电量低时先不做。做不成、核对不过的一律不用，和以前一样开机。带着它连着 {@link BadBoots#MAX} 次没开好就自动关掉。
 */
final class DirectMap {
  /** 隔这么久抽查一次，一个系统抽这么多 */
  private static final long SPOT_EVERY_MS = 12 * 3600_000L, SPOT_BYTES = 256L << 20, WORK_MS = 40 * 60_000L, AGAIN_MS = 60_000;
  /** 手机热、没电时没做，这么久以后再看；做到一半停掉的多等一会儿，免得反复从头写 */
  private static final long HOLD_MS = 5 * 60_000L, DROP_MS = 30 * 60_000L;
  /** LESS：这次开机选的是「数据和程序」，手机不让，内核只映射了数据。REDONE 后面接目录名：为内核说对不上重做过的那批镜像 */
  private static final String SPOT_PREF = "directSpot", LESS = "directMapLess", REDONE = "directRedone.";
  private static final String HOT = "手机有点热";
  private static final int SAID = 14;

  /** 一个系统：给人看的名字、仓库放哪、挂哪些只读的盘 */
  static final class Target {
    final String title;
    final File dir;
    final List<DirectBuild.Disk> disks;

    Target(String title, File dir, List<DirectBuild.Disk> disks) {
      this.title = title;
      this.dir = dir;
      this.disks = disks;
    }
  }

  private final VmEngine engine;
  private final BadBoots bad;
  private Thread worker;
  /** 让它停；停的时候又有人叫，停完再来一遍 */
  private boolean stop, again;
  /** 有别的事在做，过一会儿再看，已经排上了 */
  private Runnable waits;
  private long waitsTill;
  private DirectBuild now;
  private Target at;
  /** 后台那条线程在（哪怕只是看看有没有活）；真的在做 */
  private volatile boolean alive, working;
  /** 有活要做，虚拟机刚关，先歇着 */
  volatile boolean resting;
  /** 歇到什么时候（nanoTime），0 = 不用歇 */
  private long restTill;
  /** 手机的原因先没做、做着停了手；没有是 null */
  private volatile String held;
  /** 做到一半停掉的 */
  private boolean dropped;
  private final Object looking = new Object();
  private long nextLook, cooled;
  /** 虚拟机关了歇多久；做着热了最多一共等多久；隔多久看一眼手机。测试里改短 */
  long restMs = 2 * 60_000L, coolMs = 10 * 60_000L, lookMs = 3000;
  /** 准备好的文件、说明的话变了就加一，界面看它 */
  final AtomicInteger seq = new AtomicInteger();
  /** 正在做的（写通知和设置里），0..100 */
  volatile int percent;
  /** 这次打开 App 以来没做成的：目录 → 原因。不反复试 */
  private final Map<String, String> failed = new HashMap<>();
  /** 内核说读不出、校验不对的：关机后从头到尾查一遍 */
  private volatile File suspect;
  /** 内核说和镜像对不上的：文件自己是好的，查不出来，关机后直接重做 */
  private volatile File wrong;
  /** 最近一次开机：带了没有、为什么、内核说了什么 */
  private volatile String boot;
  /** 最近一次开机：为什么没带；内核一开头就说用不了的原因。没有是 null */
  private volatile String left, refused;
  /** 最近一次开机的映射方式，手写的也算；0 = 没带 */
  private volatile int with;
  private final List<String> said = new ArrayList<>();
  /** 内核说过仓库读进来了 */
  private boolean loaded;
  /** 内核每隔一阵报一次的数（只算那一段时间的），这里加起来：映射的页、缺页、手机 mmap，走老路的五种 */
  private final long[] sum = new long[8];
  private static final Pattern STAT = Pattern.compile("direct ptes (\\d+)/(\\d+) maps (\\d+) .*?old_way cold (\\d+) svc (\\d+) weak (\\d+) off (\\d+) later (\\d+)(?:.*? wait_ms (\\d+) timeouts (\\d+) bad (\\d+))?");
  /** 内核说的几种话（补丁里的 arch/um/kernel/direct.c）：只当 1 用了；和镜像对不上；读不出、校验不对 */
  private static final Pattern LESS_SAID = Pattern.compile("^(the host does not map the store executable|store .*, um_direct=1\\b)"),
      WRONG = Pattern.compile("another (size|inode) in the image|the store has other data"),
      BROKEN = Pattern.compile("checksum|SIGBUS|cannot read the store");
  /** 同一行的后半：等手机存储一共多少毫秒、等得太久的、内核放弃了几个文件或镜像 */
  private final long[] tail = new long[3];
  private File bootStore;
  long limit = DirectBuild.LIMIT;

  DirectMap(VmEngine engine) {
    this.engine = engine;
    bad = new BadBoots(engine.store.prefs(), RunMode.DIRECT_PREF);
  }

  int mode() {
    return RunMode.directMode(engine.store.prefs().getInt(RunMode.DIRECT_PREF, 0));
  }

  /** 设置里改了。打开时以前没做成的再试，自动恢复记着「不带它」的几台也放开 */
  void setMode(int m) {
    engine.store.prefs().edit().putInt(RunMode.DIRECT_PREF, RunMode.directMode(m)).apply();
    bad.forget();
    synchronized (this) {
      failed.clear();
      held = null;
      restTill = 0;  // 用户自己点的，不用歇
      notifyAll();
    }
    if (mode() > 0) {
      engine.recoveryAllow(BootDoctor.Remedy.DIRECT);
      poke();
    } else cancel();
    changed();
  }

  private void changed() {
    seq.incrementAndGet();
    engine.changed();
  }

  /** 前台服务要留着 */
  boolean active() {
    return alive;
  }

  // ---- 哪些系统 ----

  /** 命令行里只读的盘。补 VNDK 用的那块安卓 14 不算：只从里面拿一个目录 */
  static List<DirectBuild.Disk> disks(List<String> args) {
    List<DirectBuild.Disk> l = new ArrayList<>();
    String[] names = {};
    for (String a : args) if (a.startsWith("vm.disks=")) names = a.substring(9).split(",");
    for (String a : args) {
      if (!a.matches("ubd\\d+rd=.*")) continue;
      int i = Integer.parseInt(a.substring(3, a.indexOf("rd=")));
      if (i < names.length && !names[i].equals(RomSlot.VNDK_DISK)) l.add(new DirectBuild.Disk(names[i], new File(a.substring(a.indexOf('=') + 1))));
    }
    return l;
  }

  Target target(VmConfig c) {
    VmStore st = engine.store;
    SystemImport g = st.gsiOf(c);
    if (c.isGsi() && g == null || !st.image.ready() && st.needsStock(c.system)) return null;
    File none = new File("-");
    return new Target(st.systemName(c), g == null ? st.image.dir : g.dir, disks(VmEngine.diskArgs(st.image, g, none, none)));
  }

  /** 有虚拟手机在用的系统，最近开过的在前面 */
  private List<Target> targets() {
    List<VmConfig> vms = engine.store.list();
    vms.sort((a, b) -> Long.compare(b.lastRun, a.lastRun));
    Map<String, Target> m = new LinkedHashMap<>();
    for (VmConfig c : vms) {
      Target t = target(c);
      if (t != null && !m.containsKey(t.dir.getPath())) m.put(t.dir.getPath(), t);
    }
    return new ArrayList<>(m.values());
  }

  /** 没有虚拟手机在用的系统（那台删了、换了系统）：它的仓库一份 1 GB 多，不留着。以后又用上了再做 */
  private void prune() {
    VmStore st = engine.store;
    Set<File> used = new HashSet<>();
    for (VmConfig c : st.list()) {
      SystemImport g = st.gsiOf(c);
      if (g != null) used.add(g.dir);
      else if (!c.isGsi()) used.add(st.image.dir);
    }
    for (File d : dirs()) {
      if (used.contains(d) || !new File(d, DirectStore.FILE).exists()) continue;
      DirectStore.delete(d);
      engine.post(RunMode.DIRECT_TITLE + "：有一个系统没有虚拟手机在用了，给它准备的那份删掉了");
      changed();
    }
  }

  // ---- 后台 ----

  /** 闲下来了、开关刚打开：该建的建，该查的查。哪个线程叫都行，马上返回 */
  synchronized void poke() {
    if (mode() == 0) return;
    if (!engine.quiet()) {
      if (!engine.running()) later(AGAIN_MS);  // 开着的，关机的收尾会再叫
      return;
    }
    if (worker != null) {
      again = stop;
      return;
    }
    stop = again = false;
    percent = 0;
    alive = true;
    worker = new Thread(this::work, "direct");
    worker.start();
  }

  /** 过一会儿再看。已经排上更早的就不重复排 */
  private synchronized void later(long ms) {
    long till = android.os.SystemClock.uptimeMillis() + ms;
    if (waits != null) {
      if (waitsTill <= till) return;
      engine.ui.removeCallbacks(waits);
    }
    waitsTill = till;
    engine.ui.postDelayed(waits = () -> {
      synchronized (this) {
        waits = null;
      }
      poke();
    }, ms);
  }

  /** 虚拟机关了。手机这时多半还热，有活也先歇一会儿；歇着时前台服务留着，不然过后在后台开不起来 */
  void afterVm() {
    synchronized (this) {
      restTill = System.nanoTime() + restMs * 1000000L;
    }
    poke();
  }

  private void rest() {
    synchronized (this) {
      if (restTill == 0 || restTill - System.nanoTime() <= 0) return;
      resting = true;
    }
    VmService.update(engine.store.ctx);
    changed();
    synchronized (this) {
      for (long ms; !stop && engine.quiet() && restTill != 0 && (ms = (restTill - System.nanoTime()) / 1000000L) > 0; ) {
        try {
          wait(Math.min(ms, 1000));
        } catch (InterruptedException e) {
          stop = true;
        }
      }
      resting = false;
      restTill = 0;
    }
  }

  // ---- 手机现在合不合适 ----

  /** 现在先不做的原因，null = 可以做 */
  private String notNow() {
    try {
      android.os.PowerManager pm = engine.store.ctx.getSystemService(android.os.PowerManager.class);
      if (pm != null && android.os.Build.VERSION.SDK_INT >= 29 && pm.getCurrentThermalStatus() >= RomTrial.HOT) return HOT;
      GuestDefaults.Battery b = PhoneSync.read(engine.store.ctx);
      boolean plugged = b != null && b.plugged != 0;
      if (pm != null && pm.isPowerSaveMode() && !plugged) return "手机开着省电模式";
      return b != null && !plugged && b.level >= 0 && b.level < RomTrial.BATTERY ? "电量低于 " + RomTrial.BATTERY + "%，没插电" : null;
    } catch (RuntimeException e) {  // 问不出来就当可以
      return null;
    }
  }

  /** 抽查时用：隔几秒看一眼，不合适就停，查到哪算哪 */
  private boolean tired() {
    synchronized (looking) {
      if (System.nanoTime() - nextLook >= 0) {
        held = notNow();
        nextLook = System.nanoTime() + lookMs * 1000000L;
      }
      return held != null;
    }
  }

  /** 做着的时候隔几秒看一眼。热了就停手等它凉，写好的不作废；等太久、省电、没电了就不做了，以后再来。几个干活的线程都会走到这里 */
  private void look(DirectBuild b) {
    synchronized (looking) {  // 停手的时候别的线程堵在这里
      if (System.nanoTime() - nextLook < 0) return;
      for (String w; (w = notNow()) != null && !stopped() && engine.quiet(); cooled += lookMs) {
        if (held == null) {
          held = w;
          changed();
        }
        if (!w.equals(HOT) || cooled >= coolMs) {
          held = w;
          dropped = true;
          b.cancel();
          nextLook = Long.MAX_VALUE / 2 + System.nanoTime();  // 别的线程不要再看，免得刚好凉了又当成没停过
          return;
        }
        try {
          for (long ms = lookMs; ms > 0 && !stopped() && engine.quiet(); ms -= 100) Thread.sleep(Math.min(ms, 100));  // 点了开机要马上让开
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          b.cancel();
          return;
        }
      }
      if (held != null) {
        held = null;
        changed();
      }
      nextLook = System.nanoTime() + lookMs * 1000000L;
    }
  }

  private synchronized boolean stopped() {
    return stop;
  }

  /** 让它停，不等 */
  synchronized void cancel() {
    stop = true;
    if (now != null) now.cancel();
    notifyAll();
  }

  /** 让它停，等它真的停下（手上那 1 MB 写完就停，最慢等一次落盘）。别在界面线程调 */
  void stopAndWait() {
    Thread t;
    synchronized (this) {
      cancel();
      t = worker;
    }
    if (t == null || t == Thread.currentThread()) return;
    try {
      t.join(TimeUnit.SECONDS.toMillis(20));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** 原版系统的镜像换过了：以前没做成的不算，闲着时给新的做一份 */
  void swapped(File dir) {
    synchronized (this) {
      failed.remove(dir.getPath());
    }
    poke();
  }

  /** 这个目录要删了：正在读它、往里写的先停下。一个目录都不认就是全部 */
  void release(File dir) {
    synchronized (this) {
      if (dir == null) failed.clear();
      else failed.remove(dir.getPath());
      if (at == null) return;
      boolean mine = dir == null || at.dir.equals(dir);
      for (DirectBuild.Disk d : at.disks) mine |= dir != null && dir.equals(d.file.getParentFile());
      if (!mine) return;
    }
    stopAndWait();
    if (dir != null) later(AGAIN_MS);  // 排在后面的别的系统还要接着做
  }

  private void work() {
    android.os.PowerManager.WakeLock wl = null;
    try {
      low();
      if (!stopped() && engine.quiet()) prune();
      boolean spot = System.currentTimeMillis() - engine.store.prefs().getLong(SPOT_PREF, 0) > SPOT_EVERY_MS;
      held = null;
      dropped = false;
      if (todo(spot).isEmpty()) return;
      rest();
      List<Target> todo = todo(spot);  // 歇着时可能删了、换了系统
      if (todo.isEmpty() || stopped() || !engine.quiet()) return;
      synchronized (looking) {
        nextLook = System.nanoTime();
        cooled = 0;
      }
      if (tired()) return;
      wl = engine.workLock(WORK_MS);
      working = true;
      VmService.update(engine.store.ctx);
      changed();
      for (Target t : todo) {
        synchronized (this) {
          if (stop || held != null || !engine.quiet()) return;
          at = t;
        }
        one(t);
        synchronized (this) {
          at = null;
        }
      }
      if (spot && !stopped() && held == null) engine.store.prefs().edit().putLong(SPOT_PREF, System.currentTimeMillis()).apply();
    } catch (Throwable e) {  // 也接 OutOfMemoryError
      engine.post(RunMode.DIRECT_TITLE + "：出错了，" + e);
    } finally {
      boolean more;
      synchronized (this) {
        worker = null;
        now = null;
        at = null;
        more = again;
      }
      VmEngine.unlock(wl);
      boolean did = working;
      working = alive = false;
      if (more || !stopped() && !engine.quiet()) poke();  // 被别的事打断的，过一会儿接着来
      else if (!stopped() && held != null) {
        if (did) engine.post(RunMode.DIRECT_TITLE + "：" + held + "，先停下，过一会儿再来");
        later(dropped ? DROP_MS : HOLD_MS);
      }
      VmService.update(engine.store.ctx);
      changed();
    }
  }

  private List<Target> todo(boolean spot) {
    List<Target> l = new ArrayList<>();
    for (Target t : targets()) if (needs(t, spot)) l.add(t);
    return l;
  }

  private static void low() {
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
  }

  private boolean needs(Target t, boolean spot) {
    DirectStore.State s = DirectStore.state(t.dir, t.disks);
    return s.store == null || s.old ? !failed(t) : spot || t.dir.equals(suspect) || remake(t);
  }

  /** 内核说这份和镜像对不上，要重做。同一批镜像只重做一次：再做出来也是一样的，那几个文件就照以前的方式读 */
  private boolean remake(Target t) {
    return t.dir.equals(wrong) && !DirectStore.stamps(t.disks).equals(engine.store.prefs().getString(REDONE + t.dir.getName(), null));
  }

  private synchronized boolean failed(Target t) {
    return failed.containsKey(t.dir.getPath());
  }

  private void one(Target t) {
    DirectStore.State s = DirectStore.state(t.dir, t.disks);
    if (s.store != null && remake(t)) {
      engine.post(RunMode.DIRECT_TITLE + "：内核说「" + t.title + "」那份和系统镜像对不上，删掉重做");
      engine.store.prefs().edit().putString(REDONE + t.dir.getName(), DirectStore.stamps(t.disks)).apply();
      DirectStore.delete(t.dir);
      if (t.dir.equals(suspect)) suspect = null;
      s = DirectStore.state(t.dir, t.disks);
    }
    if (s.store != null && !s.old) {
      if (check(t, s.store)) return;
    } else if (s.store == null && !s.why.isEmpty()) {
      engine.post(RunMode.DIRECT_TITLE + "：「" + t.title + "」原来的那份不能用了（" + s.why + "），重做");
    }
    if (s.store == null || !new File(t.dir, DirectStore.FILE).exists()) DirectStore.delete(t.dir);  // 先腾地方；还能用的旧版等新的做好再换
    build(t);
  }

  /** 抽查。不对就整份删掉，返回 false */
  private boolean check(Target t, DirectStore s) {
    boolean all = t.dir.equals(suspect);
    try {
      s.spot(all ? Long.MAX_VALUE : SPOT_BYTES, System.nanoTime(), () -> stopped() || !engine.quiet() || tired());
      if (all && !stopped() && engine.quiet() && held == null) {
        suspect = null;
        engine.post(RunMode.DIRECT_TITLE + "：「" + t.title + "」那份从头查了一遍，没有坏");
      }
      return true;
    } catch (IOException e) {
      engine.post(RunMode.DIRECT_TITLE + "：「" + t.title + "」那份抽查不对（" + e.getMessage() + "），删掉重做");
      DirectStore.delete(t.dir);
      changed();
      if (all) suspect = null;
      return false;
    }
  }

  private void build(Target t) {
    DirectBuild b = new DirectBuild(t.disks, t.dir, limit, Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 2)), WORK_MS, DirectMap::low);
    synchronized (this) {
      if (stop) return;
      now = b;
    }
    long t0 = System.nanoTime();
    String why = null;
    boolean cancelled = false;
    try {
      DirectStore s = b.build(n -> VmStore.noSpace(t.dir, n) == null, (done, all) -> {
        if (!engine.quiet()) b.cancel();
        else look(b);
        int p = all <= 0 ? 0 : (int) (done * 100 / all);
        if (p != percent) {
          percent = p;
          VmService.progress(engine.store.ctx);
          engine.changed();
        }
      });
      SparseFiles.syncDir(t.dir);
      engine.post(String.format(Locale.ROOT, "%s：「%s」准备好了，%s；%s；用了 %.0f 秒", RunMode.DIRECT_TITLE, t.title, s.note(), b.note(), (System.nanoTime() - t0) / 1e9));
      changed();
    } catch (Throwable e) {
      cancelled = DirectBuild.cancelled(e);
      why = e instanceof OutOfMemoryError ? "手机给 App 的内存不够" : FriendlyError.of(e);
    }
    synchronized (this) {
      now = null;
      if (why == null || cancelled) return;
      failed.put(t.dir.getPath(), why);
    }
    engine.post(RunMode.DIRECT_TITLE + "：「" + t.title + "」没做成，照以前的方式开机：" + why);
    changed();
  }

  // ---- 开机 ----

  /** 开机前快速核对，对得上才把参数补进 cmd。返回是不是由开关带上的（手写的不算）。why = 这次开机不带的原因，没有是 null */
  boolean inject(VmConfig c, String why, List<String> cmd, List<String> ex) {
    boot = left = refused = null;
    bootStore = null;
    with = 0;
    synchronized (said) {
      said.clear();
      loaded = false;
      Arrays.fill(sum, 0);
      Arrays.fill(tail, 0);
    }
    bad.without();
    if (less()) engine.store.prefs().edit().remove(LESS).apply();
    int m = mode();
    boolean typed = RunMode.hasKey(ex, RunMode.DIRECT_ARG);
    if (m == 0 && !typed) {
      if (bad.off() != null) boot = "关着，" + bad.off();
      return false;
    }
    if (why == null && !"all".equals(RunMode.finalPolicy(cmd, ex))) why = "不是同址模式";
    DirectStore s = null;
    if (why == null) {
      Target t = target(c);
      DirectStore.State st = t == null ? null : DirectStore.state(t.dir, t.disks);
      s = st == null ? null : st.store;
      if (s == null) why = st == null || st.why.isEmpty() ? "还没准备好，关机后闲着时会自动做" : "准备好的那份不能用（" + st.why + "），关机后重做";
      else bootStore = t.dir;
    }
    if (why != null) {
      left = why;
      boot = "开着，这次没用上：" + why;
      return false;
    }
    RunMode.injectKnobs(true, Arrays.asList(RunMode.DIRECT_ARG + "=" + m, RunMode.DIRECT_STORE_ARG + "=" + new File(bootStore, DirectStore.FILE).getPath()), cmd, ex);
    String v = typed ? RunMode.knobValue(ex, RunMode.DIRECT_ARG) : String.valueOf(m);
    with = v.equals("1") ? 1 : v.equals("2") ? 2 : 0;
    boot = (typed ? "附加内核参数里写了 " : "") + RunMode.DIRECT_ARG + "=" + v + "；" + s.note();
    if (typed) return false;
    if (bad.warned()) boot += "。上一次带着它没开好，再有一次就自动关掉";
    bad.begin(m);
    return true;
  }

  /** 这次开机真的由开关带着它：没开成先怪它。内核一开头就说用不了的，和没带一样 */
  boolean used() {
    return bad.now() != 0 && refused == null;
  }

  /** 到桌面了 */
  void reached() {
    bad.reached();
  }

  /** 虚拟机停了，参数和 {@link BadBoots#ended} 一样。返回自动关掉时要说的话，没关是 null */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    int m = bad.now();
    boolean was = used();
    String how = bad.ended(desktop, asked, crash, innocent || !was);
    if (was && (how != null || bad.warned())) suspect = bootStore;  // 也可能是那份文件坏了：关机后从头查一遍
    return off(m, how);
  }

  /** App 刚起来：上次带着它开机，还没到桌面整个 App 就没了 */
  boolean left() {
    return bad.left() != 0;
  }

  String killed(boolean innocent) {
    int m = bad.left();
    return off(m, bad.killed(innocent));
  }

  /** 这次开机选的是第 2 档，手机不让，内核只当第 1 档用 */
  private boolean less() {
    return engine.store.prefs().getBoolean(LESS, false);
  }

  /** 实际用的是哪一档 */
  private String name(int m) {
    return RunMode.DIRECT_NAME[m] + (m == 2 && less() ? "（手机不让，只映射了数据）" : "");
  }

  /** 同址保护要关掉加速：这次真的带着它才一起关。why = 出了什么问题。返回关了没有 */
  boolean guarded(String why) {
    if (!used() || mode() == 0) return false;
    engine.store.prefs().edit().putInt(RunMode.DIRECT_PREF, 0).apply();
    bad.off("「" + name(bad.now()) + "」开机后同址模式出了问题（" + why + "），和同址加速一起关掉了，不确定是不是它的错。可以再打开试");
    changed();
    return true;
  }

  private String off(int m, String how) {
    if (how == null || mode() == 0) return null;  // 同址保护已经关掉了
    String t = "「" + name(m) + "」" + how + "。可以再打开试" + (m == 2 && !less() ? "，先选「" + RunMode.DIRECT_NAME[1] + "」" : "");
    engine.store.prefs().edit().putInt(RunMode.DIRECT_PREF, 0).apply();
    bad.off(t);
    return RunMode.DIRECT_TITLE + "：" + t;
  }

  /** 最近一次开机带的是什么，给「滑动测试」记下来；没带是空的 */
  String slideNote() {
    return with == 0 ? "" : "、" + RunMode.DIRECT_TITLE + " " + name(with) + (refused == null ? "" : "（内核没用上）");
  }

  /** 最近一次开机用得怎么样，设置里的一句；没开过、没带是空的。只看内存 */
  String last() {
    if (left != null) return "上次开机没用上：" + left;
    if (with == 0) return "";
    if (refused != null) return "上次开机内核没用它：" + refused;
    int h = hit();
    String s = h < 0 ? "" : "上次开机，准备好的文件用到时有 " + h + "% 直接映射上了";
    return with != 2 || !less() ? s : (s.isEmpty() ? "上次开机" : s) + "，手机不让直接映射程序，只映射了数据";
  }

  /** 用到准备好的文件的那些缺页里，直接映射上的占百分之几；内核还没报过数是 -1 */
  private int hit() {
    synchronized (said) {
      long all = sum[1];
      for (int i = 3; i < sum.length; i++) all += sum[i];
      return all == 0 ? -1 : (int) (sum[1] * 100 / all);
    }
  }

  /** 日志里的一行，没开是 null */
  String bootNote() {
    return boot == null ? null : RunMode.DIRECT_TITLE + "：" + boot;
  }

  /** 控制台的一行：内核说这件事的都留着 */
  void line(String raw) {
    int i = raw.indexOf("direct");
    if (i < 0) return;
    if (raw.startsWith("direct ptes ", i)) {
      Matcher m = STAT.matcher(raw);
      if (m.find(i)) synchronized (said) {
        for (int k = 0; k < sum.length; k++) sum[k] += Long.parseLong(m.group(k + 1));
        if (m.group(sum.length + 1) != null) for (int k = 0; k < tail.length; k++) tail[k] += Long.parseLong(m.group(sum.length + 1 + k));
      }
      return;
    }
    i = raw.indexOf("um_direct: ");
    if (i < 0) return;
    String s = raw.substring(i + 11).trim();
    synchronized (said) {
      if (s.startsWith("store ")) loaded = true;
      else if (s.startsWith("off: ") && !loaded) refused = s.substring(5);  // 用起来以后才说 off 的，是中途放弃的
      if (said.size() >= SAID) said.remove(SAID / 2);  // 头几行说用没用上，最后几行是命中多少，中间的不要
      said.add(s.length() > 200 ? s.substring(0, 200) : s);
    }
    if (with == 2 && !less() && LESS_SAID.matcher(s).find()) {
      engine.store.prefs().edit().putBoolean(LESS, true).apply();
      changed();
    }
    // 内核自己不用了的，看是为什么。别的原因（没有 PROT_EXEC 就执行、地方不够）和文件坏没坏无关，查了白查
    if (bootStore == null) return;
    if (WRONG.matcher(s).find()) wrong = bootStore;
    else if (BROKEN.matcher(s).find()) suspect = bootStore;
  }

  /** 诊断摘要里的一段。pid = 正在跑的虚拟机，0 是没在跑 */
  String section(int pid) {
    if (boot == null) return "";
    StringBuilder b = new StringBuilder("==" + RunMode.DIRECT_TITLE + "==\n").append(boot).append('\n');
    if (with == 2 && less()) b.append("  实际：").append(name(2)).append('\n');
    synchronized (said) {
      for (String s : said) b.append("  内核：").append(s).append('\n');
      if (said.isEmpty() && bootStore != null) b.append("  内核没有说话（这个内核可能还不认识这个参数）\n");
    }
    int h = hit();
    if (h >= 0) b.append(String.format(Locale.ROOT, "  开机到最近一次统计：命中 %d%%（只算准备好的文件）；直接映射 %d 页（%d MB，重复用到的重复算），%d 次缺页，手机 mmap %d 次；走老路：还没读进来 %d，有系统调用 %d，还没比过 %d，关掉的 %d，以后再说 %d；等手机存储 %d 毫秒，等太久 %d 次，内核放弃了 %d 个\n",
        h, sum[0], sum[0] >> 8, sum[1], sum[2], sum[3], sum[4], sum[5], sum[6], sum[7], tail[0], tail[1], tail[2]));
    if (pid > 0 && bootStore != null) {
      try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + pid + "/smaps"))) {
        long[] m = mapped(r, new File(bootStore, DirectStore.FILE).getPath());
        b.append(String.format(Locale.ROOT, "  虚拟机的内核进程里映射了 %d 段，用到过的有 %.1f MB\n", m[0], m[1] / 1024.0));
      } catch (IOException ignored) {
        // 刚好停了
      }
    }
    return b.toString();
  }

  /** smaps 里这个文件有几段、一共在内存里多少 KB */
  static long[] mapped(BufferedReader r, String path) throws IOException {
    long n = 0, kb = 0;
    boolean in = false;
    for (String l; (l = r.readLine()) != null; ) {
      char c = l.isEmpty() ? ' ' : l.charAt(0);
      if (c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {  // 地址是小写的，别的行大写开头。几十万行，不用正则
        in = l.endsWith(path);
        if (in) n++;
      } else if (in && l.startsWith("Rss:")) {
        kb += Long.parseLong(l.replaceAll("\\D", ""));
      }
    }
    return new long[] {n, kb};
  }

  // ---- 界面 ----

  /** 正在准备文件（{@link #percent}） */
  boolean making() {
    return working;
  }

  /** 是连着没开起来自动关掉的 */
  boolean autoOff() {
    return mode() == 0 && bad.off() != null;
  }

  /** 这次打开 App 以来有没做成的（原因在引擎日志里） */
  synchronized boolean gaveUp() {
    return !failed.isEmpty();
  }

  /** 上次开机选了它，没用上 */
  boolean skipped() {
    return left != null || with != 0 && refused != null;
  }

  /** 上次开机用到准备好的文件时，直接映射上的占百分之几；不知道是 -1 */
  int hitLast() {
    return with == 0 ? -1 : hit();
  }

  /** 设置里的一句：做好了几个、多大、正在做。要读文件，别在界面线程调 */
  String status() {
    long bytes = 0;
    int n = 0;
    List<String> fail = new ArrayList<>();
    List<Target> all = targets();
    for (Target t : all) {
      DirectStore.State s = DirectStore.state(t.dir, t.disks);
      if (s.store != null) {
        n++;
        bytes += s.store.bytes();
      }
      synchronized (this) {
        String w = failed.get(t.dir.getPath());
        if (w != null) fail.add("「" + t.title + "」没做成：" + w);
      }
    }
    if (mode() == 0) {
      String off = bad.off(), kept = n == 0 ? "" : "已经准备好的 " + VmStore.sizeText(bytes) + " 还留着";
      return off == null ? kept : off + (n == 0 ? "" : "。" + kept);
    }
    String s = working ? "正在准备 " + percent + "%" + (held == null ? "" : "，" + held + "，先停一下") : all.isEmpty() ? "还没有虚拟手机" : n == all.size() ? "准备好了，占 " + VmStore.sizeText(bytes)
        : (n > 0 ? n + " 个系统准备好了，占 " + VmStore.sizeText(bytes) + "；" : "") + (fail.isEmpty() ? (n > 0 ? "剩下的" : "还没做，") + waiting() : "");
    if (!engine.wantsCohostAll()) s += (s.isEmpty() || s.endsWith("；") ? "" : "；") + "现在选的不是同址模式，开机时用不上";
    return s + (fail.isEmpty() ? "" : (s.isEmpty() || s.endsWith("；") ? "" : "；") + String.join("；", fail));
  }

  /** 还没做完的在等什么 */
  private String waiting() {
    VmEngine e = engine;
    return e.trialOn(e.current) ? "等自己试完再做" : e.running() || e.busy ? "等虚拟机关机以后做" : e.quiet() ? held != null ? held + "，等一会儿再做" : resting ? "虚拟机刚关，过一两分钟再做" : "闲着时在后台做" : "等手上别的事做完再做";
  }

  /** 所有系统目录里准备好的、做了一半的，一共多大（没有虚拟手机在用的系统也算） */
  long bytes() {
    long n = 0;
    for (File d : dirs()) {
      File[] fs = d.listFiles((x, name) -> name.startsWith("direct."));
      if (fs != null) for (File f : fs) n += VmStore.usedBytes(f);
    }
    return n;
  }

  private List<File> dirs() {
    List<File> l = new ArrayList<>();
    l.add(engine.store.image.dir);
    for (SystemImport g : engine.store.gsis()) l.add(g.dir);
    return l;
  }

  /** 全部删掉。开着的虚拟机手里还拿着，关机后才真的腾出来。别在界面线程调 */
  void deleteAll() {
    stopAndWait();
    for (File d : dirs()) DirectStore.delete(d);
    changed();
  }
}
