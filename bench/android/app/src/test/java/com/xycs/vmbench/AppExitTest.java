package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Looper;
import android.provider.Settings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder;
import org.robolectric.util.ReflectionHelpers;

/** App 是怎么没的：系统的记录换成一句话，认对进程，摘要里有，看护不乱怪 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AppExitTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final int PID = 4242, UID = 10321;
  private Context app;
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(app.getCacheDir(), "exitlib");
    lib.mkdirs();
    app.getApplicationInfo().nativeLibraryDir = lib.getPath();
    for (String n : new String[] {"libvulkan_vm.so", "libgpuhello.so"}) new File(lib, n).createNewFile();
    VmGfx.setForTest(0, null);
    c = store.create("主力机");
    c.gpuMode = GpuPass.TURNIP;
    c.save();
  }

  @After public void tearDown() {
    VmGfx.setForTest(null, null);
  }

  /** 重开 App；存上次现场的那个线程也等完 */
  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(app);
    store = e.store;
    c = store.find(c.id);
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("app-exit")) t.join(20_000);
    shadowOf(Looper.getMainLooper()).idle();
  }

  private static ApplicationExitInfoBuilder info(int pid, long at, int reason, int status, int importance, String desc) {
    return ApplicationExitInfoBuilder.newBuilder().setPid(pid).setRealUid(UID).setPackageUid(UID).setDefiningUid(UID)
        .setProcessName(RuntimeEnvironment.getApplication().getPackageName()).setTimestamp(at).setReason(reason).setStatus(status)
        .setImportance(importance).setDescription(desc).setPss(300 << 10).setRss(512 << 10);
  }

  private void add(ApplicationExitInfo i, int sub) {
    ReflectionHelpers.setField(i, "mSubReason", sub);
    shadowOf(app.getSystemService(ActivityManager.class)).addApplicationExitInfo((Object) i);
  }

  private void died(long at, int reason, int sub, int status, String desc) {
    add(info(PID, at, reason, status, 125, desc).build(), sub);
  }

  private AppExit.Run run(long start) {
    return new AppExit.Run(c.id, PID, start, -1, false, "142");
  }

  private void left(long start) {
    store.prefs().edit().putString(AppExit.PREF, run(start).toText()).commit();
  }

  // ---- 一条记录说成什么 ----

  private static AppExit.Raw raw(int reason, int sub, int status, String desc) {
    AppExit.Raw r = new AppExit.Raw();
    r.reason = reason;
    r.sub = sub;
    r.status = status;
    r.desc = desc;
    return r;
  }

  @Test public void everyReasonHasItsOwnWords() {
    Object[][] all = {
        {10, 22, 0, "[REMOVE TASK] remove task", AppExit.Kind.USER, "最近任务"},
        {10, 21, 0, "[FORCE STOP] stop com.xycs.vmbench due to from pid 3712", AppExit.Kind.USER, "分不出是哪个"},
        {10, 0, 0, "", AppExit.Kind.USER, "分不出是哪个"},
        {10, 21, 0, "stop com.xycs.vmbench due to installPackageLI", AppExit.Kind.UPDATE, "新版本"},
        {16, 0, 0, "", AppExit.Kind.UPDATE, "新版本"},
        {8, 0, 0, "", AppExit.Kind.USER, "权限"},
        {9, 7, 0, "", AppExit.Kind.CLEANER, "后台用得太多"},
        {13, 24, 0, "kill background", AppExit.Kind.CLEANER, "后台被清理"},
        {13, 2, 0, "too many cached", AppExit.Kind.CLEANER, "后台被系统清理"},
        {13, 30, 0, "", AppExit.Kind.MEMORY, "内存不够"},
        {3, 0, 0, "", AppExit.Kind.MEMORY, "内存不够"},
        {4, 0, 0, "crash", AppExit.Kind.CRASH, "闪退"},
        {5, 0, 11, "crash", AppExit.Kind.NATIVE, "信号 11"},
        {6, 0, 0, "bg anr", AppExit.Kind.ANR, "没有反应"},
        {1, 0, 10, "", AppExit.Kind.SELF, "退出码 10"},
        {2, 0, 9, "", AppExit.Kind.UNKNOWN, "没写是谁"},
        {13, 2040, 0, "[UNKNOWN] o-kill(40)", AppExit.Kind.CLEANER, "手机自带的清理把 App 关了（记的是 o-kill 40"},
        {13, 2040, 0, "[UNKNOWN] something", AppExit.Kind.UNKNOWN, "something"},
        {13, 0, 0, "oem power save", AppExit.Kind.UNKNOWN, "oem power save"},
        {13, 0, 0, "", AppExit.Kind.UNKNOWN, "看不出原因"},
        {0, 0, 0, "", AppExit.Kind.UNKNOWN, "看不出原因"},
        {12, 0, 0, "provider died", AppExit.Kind.UNKNOWN, "看不出原因"},
    };
    for (Object[] a : all) {
      AppExit.Raw r = raw((Integer) a[0], (Integer) a[1], (Integer) a[2], (String) a[3]);
      AppExit.Kind k = AppExit.kind(r);
      String w = AppExit.words(k, r, true);
      assertEquals(w, a[4], k);
      assertTrue(w, w.contains((String) a[5]));
      // 会进提示和日志：不能被摘要当成崩溃，也不能有换行
      assertFalse(w, LogDigest.isCrash(w) || w.contains("\n") || w.contains("\t"));
      assertEquals(Arrays.asList(AppExit.Kind.USER, AppExit.Kind.CLEANER, AppExit.Kind.UPDATE).contains(k), k.innocent());
    }
    // 强行停止：几种可能都要说到，有的手机划掉也是这样记的
    AppExit.Raw stop = raw(10, 21, 0, "stop com.xycs.vmbench due to from pid 3712");
    for (String w : new String[] {"最近任务", "一键清除", "系统设置", "手机自己清理"}) assertTrue(w, AppExit.words(AppExit.kind(stop), stop, true).contains(w));
    // 不会单独标出内存不够的手机：信号 9 也可能是它，要说
    AppExit.Raw nine = raw(2, 0, 9, "");
    assertFalse(AppExit.words(AppExit.Kind.UNKNOWN, nine, true).contains("内存"));
    assertTrue(AppExit.words(AppExit.Kind.UNKNOWN, nine, false).contains("也可能是它"));
  }

  // ---- 认对是哪一条 ----

  @Test public void picksTheProcessThatRanTheVm() {
    long t = System.currentTimeMillis() - 600_000;
    add(info(PID, t - 3_600_000, 4, 0, 100, "crash").build(), 0);  // 以前同一个 pid 的
    add(info(PID, t + 1000, 5, 6, 100, "crash").setProcessName(app.getPackageName() + ":gpuqti").build(), 0);
    add(info(PID + 1, t + 2000, 4, 0, 100, "crash").build(), 0);
    died(t + 134_500, 10, 22, 0, "remove task");
    AppExit x = AppExit.find(app, run(t));
    assertEquals(x.words, AppExit.Kind.USER, x.kind);
    assertEquals(134_500, x.ms());
    assertEquals(22, x.raw.sub);
    assertEquals("REMOVE TASK", x.raw.subName);
    assertTrue(x.raw.text(), x.raw.text().contains("reason=10（USER REQUESTED） subreason=22（REMOVE TASK） status=0 importance=125 pss=300MB rss=512MB pid=4242"));
    String s = AppExit.section(x, new ArrayList<>());
    assertTrue(s, s.startsWith("==App 退出==\n这次开机没关机 App 就没了：App 被从最近任务里划掉了"));
    assertTrue(s, s.contains("开机第 134 秒") && s.contains("当时在后台，前台服务还在") && s.contains("512 MB"));
    // 最近几次只列主进程，新的在前后都行，但都在
    List<String> l = AppExit.recent(app, store.prefs());
    assertEquals(l.toString(), 4, l.size());
    assertTrue(l.get(3), l.get(3).contains("一共记着 4 条") && !l.get(3).contains("自己重开"));
  }

  @Test public void noRecordIsNotGuessed() {
    long t = System.currentTimeMillis();
    AppExit x = AppExit.find(app, new AppExit.Run("a", PID, t, 5, false, "142"));
    Settings.Global.putInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 5);
    x = AppExit.find(app, new AppExit.Run("a", PID, t, 5, false, "142"));
    assertEquals(AppExit.Kind.UNKNOWN, x.kind);
    assertNull(x.raw);
    assertEquals(-1, x.ms());
    assertTrue(x.words, x.words.contains("没有留下"));
    Settings.Global.putInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 6);
    x = AppExit.find(app, new AppExit.Run("a", PID, t, 5, false, "142"));
    assertEquals(AppExit.Kind.REBOOT, x.kind);
    assertTrue(x.words, x.words.contains("重启过") && x.words.contains("没有留下"));
    // 先划掉、后来手机才重启：有记录就照记录
    died(t + 5000, 10, 22, 0, "remove task");
    assertEquals(AppExit.Kind.USER, AppExit.find(app, new AppExit.Run("a", PID, t, 5, false, "142")).kind);
    assertNull(AppExit.Run.parse("a b c d"));
    assertNull(AppExit.Run.parse(null));
    AppExit.Run on = new AppExit.Run("a", PID, t, 5, false, "142");
    assertFalse(AppExit.Run.parse(on.toText()).stopping);
    assertTrue(AppExit.Run.parse(on.stop().toText()).stopping);
    assertEquals(t, AppExit.Run.parse(on.stop().toText()).start);
    assertEquals("142", AppExit.Run.parse(on.stop().toText()).app);
  }

  /** App 自己重开（换图形方式、分辨率）留下的信号 9 不列，也不占位置；别的信号 9 照列 */
  @Test public void ownRelaunchesAreNotListed() throws Exception {
    int me = android.os.Process.myPid();
    long now = System.currentTimeMillis();
    died(now - 3_600_000, 10, 22, 0, "remove task");
    add(info(me, now - 3_000_000, 2, 9, 100, "").build(), 0);  // 同一个 pid，不是重开的时候
    for (int i = 0; i < 20; i++) AppExit.relaunching(store.prefs());
    for (int i = 0; i < 6; i++) add(info(me, System.currentTimeMillis() + 300 + i, 2, 9, 100, "").build(), 0);
    List<String> l = AppExit.recent(app, store.prefs());
    assertEquals(l.toString(), 3, l.size());
    assertTrue(l.get(2), l.get(2).contains("一共记着 8 条") && l.get(2).contains("其中 6 条是 App 自己重开"));
    assertTrue(l.toString(), l.toString().contains("最近任务") && l.toString().contains("没写是谁"));
    assertEquals("只留最近的", 16, store.prefs().getString("appRelaunch", "").split(";").length);
    AppExit.Raw r = raw(5, 0, 11, "");
    r.pid = me;
    r.at = System.currentTimeMillis() + 300;
    assertFalse("重开时真崩了的要列", AppExit.relaunched(store.prefs(), r));
    // 虚拟机还没停完就重开了：不当成 App 出事
    store.prefs().edit().putString(AppExit.PREF, new AppExit.Run(c.id, me, now - 1000, -1, true, "142").toText()).commit();
    log("x\n");
    open();
    assertFalse(new File(c.logs(), AppExit.FILE).exists());
    assertTrue(VmEngine.bootDigests(c).isEmpty());
  }

  /** 一加上老版本自己重开的（没有我们的记号）不挤掉前面那次真的；别的 App 发的照列 */
  @Test public void onePlusSelfKillsDoNotHideTheRealOne() {
    long now = System.currentTimeMillis();
    int me = android.os.Process.myPid(), uid = android.os.Process.myUid();
    died(now - 3_600_000, 3, 0, 0, "lowmemorykiller");
    for (int i = 0; i < 9; i++) add(info(me + 1 + i, now - 1_000_000 + i * 1000, 2, 9, 100, "exit_self_2343" + i + "_" + uid).build(), 0);
    add(info(me + 20, now - 500_000, 2, 9, 100, "exit_self_23432_" + (uid + 1)).build(), 0);
    List<String> l = AppExit.recent(app, store.prefs());
    assertEquals(l.toString(), 3, l.size());
    assertTrue(l.toString(), l.toString().contains("内存不够") && l.toString().contains("没写是谁") && l.get(2).contains("其中 9 条是 App 自己重开"));
  }

  /** 点了关机还没关完 App 就没了：不说「没关机」；划掉的不另存摘要，崩溃的要存 */
  @Test public void goneWhileShuttingDown() throws Exception {
    long t = System.currentTimeMillis() - 200_000;
    log("[ 132.4] reboot: Power down soon\n");
    died(t + 134_000, 10, 21, 0, "stop com.xycs.vmbench due to from pid 1");
    store.prefs().edit().putString(AppExit.PREF, run(t).stop().toText()).commit();
    open();
    String d = e.digestNow(c);
    assertTrue(d, d.startsWith("==诊断摘要==\n正在关机时 App 没了，虚拟机跟着停了：App 被强行停止了") && d.contains("这次开机正在关机时 App 没了：") && !d.contains("没关机 App"));
    assertTrue(VmEngine.bootDigests(c).isEmpty());
    org.robolectric.shadows.ShadowActivityManager.reset();
    died(t + 134_000, 5, 0, 11, "crash");
    store.prefs().edit().putString(AppExit.PREF, run(t).stop().toText()).commit();
    open();
    assertEquals(1, VmEngine.bootDigests(c).size());
  }

  @Test @Config(sdk = 29) public void oldPhonesHaveNoRecords() {
    AppExit x = AppExit.find(app, run(System.currentTimeMillis()));
    assertTrue(x.words, x.words.contains("不提供"));
    assertTrue(AppExit.recent(app, store.prefs()).isEmpty());
    assertFalse(x.kind.innocent());
  }

  // ---- 现场 ----

  /** 手写的 protobuf：字段号照 debuggerd 的 tombstone.proto */
  private static final class Pb {
    final ByteArrayOutputStream o = new ByteArrayOutputStream();

    private void raw(long v) {
      while ((v & ~0x7fL) != 0) {
        o.write((int) (v & 0x7f) | 0x80);
        v >>>= 7;
      }
      o.write((int) v);
    }

    Pb n(int f, long v) {
      raw(f << 3);
      raw(v);
      return this;
    }

    Pb s(int f, byte[] b) {
      raw(f << 3 | 2);
      raw(b.length);
      o.write(b, 0, b.length);
      return this;
    }

    Pb s(int f, String t) { return s(f, t.getBytes(StandardCharsets.UTF_8)); }
    Pb s(int f, Pb p) { return s(f, p.o.toByteArray()); }
  }

  private static byte[] tombstone() {
    Pb crashed = new Pb().n(1, 77).s(2, "GLThread 9");
    for (int i = 0; i < 30; i++) crashed.s(4, new Pb().n(1, 0x1000 + i).n(2, 0x7f0000001000L).s(4, "draw" + i).n(5, 16).s(6, "/data/app/~~rAnDoM==/com.xycs.vmbench-x/lib/arm64/libgfx.so"));
    return new Pb().n(1, 1).s(2, "brand/x").n(5, 70).n(6, 77).s(9, "com.xycs.vmbench")
        .s(10, new Pb().n(1, 11).s(2, "SIGSEGV").n(3, 1).s(4, "SEGV_MAPERR").n(8, 1).n(9, 0xdeadL))
        .s(14, "bad file /data/user/0/com.xycs.vmbench/files/secret.txt")
        .s(16, new Pb().n(1, 70).s(2, new Pb().n(1, 70).s(2, "main").s(4, new Pb().n(1, 1).s(6, "/system/lib64/libc.so"))))
        .s(16, new Pb().n(1, 77).s(2, crashed)).s(18, new Pb().s(1, "main")).o.toByteArray();
  }

  @Test public void theNativeTraceIsShort() {
    List<String> l = AppExit.tombstone(tombstone());
    String s = String.join("\n", l);
    assertTrue(s, s.startsWith("信号 11 SIGSEGV SEGV_MAPERR，地址 0xdead\n中止说明："));
    assertTrue(s, s.contains("线程 GLThread 9\n#00 pc 1000  libgfx.so（draw0+16）"));
    assertFalse(s, s.contains("secret") || s.contains("rAnDoM") || s.contains("libc.so"));
    assertEquals(AppExit.TRACE_LINES, l.size());
    // 截断在哪都不出错
    byte[] b = tombstone();
    for (int i = 0; i < b.length; i++) AppExit.tombstone(Arrays.copyOf(b, i));
    for (int i = 0; i < 300; i++) {
      byte[] x = new byte[200];
      new java.util.Random(i).nextBytes(x);
      AppExit.tombstone(x);
    }
  }

  @Test public void anrShowsTheMainThread() {
    List<String> l = AppExit.anr("----- pid 1 -----\n\"Signal Catcher\" daemon\n  at x\n\n\"main\" prio=5 tid=1 Blocked\n  | group=\"main\"\n  at com.xycs.vmbench.A.b(A.java:1)\n  - waiting\n\n\"other\" x\n");
    assertEquals("[\"main\" prio=5 tid=1 Blocked, at com.xycs.vmbench.A.b(A.java:1), - waiting]", l.toString());
    assertTrue(AppExit.anr("什么都没有").isEmpty());
  }

  @Test public void savedAndReadBack() throws Exception {
    File f = new File(app.getCacheDir(), "x.json");
    long t = System.currentTimeMillis();
    add(info(PID, t, 5, 11, 100, "crash").setTraceInputStream(new ByteArrayInputStream(tombstone())).build(), 0);
    AppExit x = AppExit.find(app, run(t - 9000));
    x = x.with(AppExit.trace(app, x), false);
    assertEquals(AppExit.TRACE_LINES, x.trace.size());
    x.save(f);
    assertEquals(AppExit.section(x, new ArrayList<>()), AppExit.section(AppExit.load(f), new ArrayList<>()));
    AppExit.age(f);
    assertTrue(AppExit.load(f).old);
    assertTrue(AppExit.section(AppExit.load(f), new ArrayList<>()).contains("上一次开机（不是这次）没关机 App 就没了"));
    AppExit.age(f);
    assertFalse(f.exists());
    AppExit.age(f);
    Files.write(f.toPath(), "{".getBytes(StandardCharsets.UTF_8));
    assertNull(AppExit.load(f));
    assertEquals("", AppExit.section(null, new ArrayList<>()));
  }

  // ---- 引擎：看护不乱怪，摘要里有 ----

  private void log(String s) throws Exception {
    c.logs().mkdirs();
    Files.write(new File(c.logs(), "last.log").toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  /** 内存不够没的：下次打开 App 说一句，给按钮；不改设置，一件事只说一次 */
  @Test public void aMemoryKillLeavesOneHint() throws Exception {
    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    mi.totalMem = 15234L << 20;
    shadowOf(app.getSystemService(ActivityManager.class)).setMemoryInfo(mi);
    c.memMb = 9728;
    c.save();
    long t = System.currentTimeMillis();
    left(t);
    died(t + 5000, 3, 0, 0, "");
    open();
    MemHint m = e.memHint(c);
    assertEquals("开着「主力机」时，手机内存不够，系统把 App 关了：它设了 9.5 GB 内存，手机一共 14.5 GB", m.text(c.name, 15234));
    assertEquals("改成自动（4.5 GB）", MemHint.button(MemHint.advice(m.mem, 4608, false), 4608));
    assertEquals("不替用户改", 9728, c.memMb);
    open();
    assertNotNull("没点之前还在", e.memHint(c));
    e.memHintClear(c);
    open();
    assertNull("同一件事不再说", e.memHint(c));
    // 用户自己改了内存：不用说了
    left(t);
    open();
    assertNotNull(e.memHint(c));
    c.memMb = 4096;
    assertNull(e.memHint(c));
    c.memMb = 9728;
    assertNull("改回来也不再提以前那次", e.memHint(c));
    assertFalse(store.prefs().contains(MemHint.PREF + c.id));
  }

  @Test public void whichDeathsAreAboutMemory() {
    AppExit.Raw o = raw(13, 2040, 0, "[UNKNOWN] o-kill(40)"), swipe = raw(10, 22, 0, "remove task");
    AppExit a = new AppExit(AppExit.kind(o), "", run(1), o, new ArrayList<>(), false);
    assertTrue(MemHint.of(a, 9728, 15234).text("主力机", 15234).contains("没写原因，可能是内存：它设了 9.5 GB"));
    assertNull("内存给得不大：不往内存上猜", MemHint.of(a, 4608, 15234));
    for (String n : new String[] {"109", "70"}) {
      AppExit.Raw big = raw(13, 2040, 0, "[UNKNOWN] o-kill(" + n + ")");
      assertNotNull("写明是占得太多的都说", MemHint.of(new AppExit(AppExit.kind(big), "", run(1), big, new ArrayList<>(), false), 2048, 15234));
      assertEquals("手机自带的清理嫌 App 占的内存太多，把它关了（o-kill " + n + "）", AppExit.words(AppExit.Kind.CLEANER, big, true));
    }
    assertNull(MemHint.of(new AppExit(AppExit.kind(swipe), "", run(1), swipe, new ArrayList<>(), false), 9728, 15234));
    assertNull(MemHint.of(new AppExit(AppExit.Kind.UNKNOWN, "", run(1), null, new ArrayList<>(), false), 9728, 15234));
    // 建议多少：比自动大的改自动，已经是自动的小一档，最小的没得改
    assertEquals(0, MemHint.advice(5120, 4608, false));
    assertEquals(3072, MemHint.advice(4608, 4608, false));
    assertEquals(3072, MemHint.advice(4608, 4608, true));
    assertEquals("已经是自动的，那次手机空给得多：不叫人再改成自动", 3584, MemHint.advice(5120, 4608, true));
    assertEquals(2048, MemHint.advice(2560, 4608, false));
    assertEquals(-1, MemHint.advice(2048, 4608, true));
    assertNull(MemHint.parse("x"));
    assertNull(MemHint.parse(null));
  }

  /** 到过桌面以后划掉：不提直通、不拦自动开机；原因在摘要第一行，那次开机的摘要自动进历史 */
  @Test public void swipedAwayIsNotHeldAgainstThePassthrough() throws Exception {
    long t = System.currentTimeMillis() - 200_000;
    log("[ 132.4] init: service 'zygote_next' requested start, but it is");
    died(t + 134_000, 10, 22, 0, "remove task");
    left(t);
    store.prefs().edit().putString("gpuRunning", c.id + " " + t).commit();
    open();
    assertNull(e.gpuSoft(c));
    assertNull(e.gpuFailure(c));
    assertFalse(e.takeGpuHold(c));
    for (String k : new String[] {"gpuRunning", AppExit.PREF}) assertFalse(k, store.prefs().contains(k));
    String d = e.digestNow(c);
    assertTrue(d, d.startsWith("==诊断摘要==\n没关机 App 就没了，虚拟机跟着停了：App 被从最近任务里划掉了"));
    assertTrue(d, d.contains("==App 退出==") && d.contains("原始记录：reason=10") && d.contains("系统记着的最近几次"));
    List<File> h = VmEngine.bootDigests(c);
    assertEquals(1, h.size());
    assertTrue(new String(Files.readAllBytes(h.get(0).toPath()), StandardCharsets.UTF_8).contains("最近任务里划掉了"));
    open();
    assertEquals("只存一次", 1, VmEngine.bootDigests(c).size());
    assertTrue("还是那次的日志，原因还在", e.digestNow(c).contains("最近任务里划掉了"));
  }

  /** 还没到桌面就被清理：直通、加速都不记；等了很久的提一句 */
  @Test public void cleanedUpWhileBooting() throws Exception {
    for (long ms : new long[] {30_000, 120_000}) {
      long t = System.currentTimeMillis() - 300_000 - ms;
      org.robolectric.shadows.ShadowActivityManager.reset();
      died(t + ms, 13, 24, 0, "kill background");
      left(t);
      store.prefs().edit().putString("gpuBooting", c.id).putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
      open();
      assertNull(e.gpuFailure(c));
      assertNull(e.guardNote());
      assertTrue(store.prefs().getBoolean("accelLazy", false));
      assertFalse(store.prefs().contains("gpuBooting") || store.prefs().contains("accelBooting"));
      assertTrue("可能是画面卡住了才划掉的：先不自动开", e.takeGpuHold(c));
      if (ms < GpuGuard.HUNG_MS) assertNull(e.gpuSoft(c));
      else assertTrue(e.gpuSoft(c).text, e.gpuSoft(c).text.contains("开了 120 秒还没到桌面") && e.gpuSoft(c).text.contains("不算没成"));
    }
  }

  /** 厂商系统的直通还没到过桌面就卡住，用户等了很久把 App 划掉：也是自己停的，算没成；手机清理的、到过桌面的不算 */
  @Test public void swipingAwayAFrozenNewPassthroughCounts() throws Exception {
    SystemImport g = StoreFixture.gsi(store, "厂商包");
    StoreFixture.put(new File(g.dir, "ROM"), "vmrom-facts 1\nend".getBytes(StandardCharsets.UTF_8));
    c.system = VmConfig.gsi(g.id());
    c.save();
    assertTrue(store.isMaker(c));
    Object[][] all = {{30_000, 10, 22, false}, {120_000, 13, 24, false}, {120_000, 10, 22, true}};
    for (Object[] a : all) {
      long t = System.currentTimeMillis() - 400_000;
      org.robolectric.shadows.ShadowActivityManager.reset();
      died(t + (Integer) a[0], (Integer) a[1], (Integer) a[2], 0, "x");
      left(t);
      store.prefs().edit().putString("gpuBooting", c.id).commit();
      open();
      assertEquals(a[0] + " " + a[1], a[3], e.gpuFailure(c) != null);
    }
    assertEquals("头一次带直通，等了 120 秒没到桌面", e.gpuFailure(c).text);
  }

  /** 厂商系统用严格开着黑屏，等了一会儿把 App 划掉：和按停止一样算没开成，下次用宽容。刚开就划掉的、没写 o-kill 的清理、写明占内存太多的不算；第一次开机的要等满两分钟 */
  @Test public void swipingAwayABlackStrictBootCounts() throws Exception {
    c.selinux = SelinuxMode.STRICT;
    c.save();
    Object[][] all = {{90_000, 10, 22, "x", false, false}, {130_000, 10, 22, "x", false, true}, {30_000, 10, 22, "x", true, false}, {90_000, 13, 24, "x", true, false},
        {90_000, 13, 2040, "[UNKNOWN] o-kill(109)", true, false}, {90_000, 13, 2040, "[UNKNOWN] o-kill(40)", true, true}, {90_000, 10, 22, "x", true, true}};
    for (Object[] a : all) {
      new File(c.dir, SelinuxMode.FILE).delete();
      if ((Boolean) a[4]) StoreFixture.put(c.userdata(), new byte[2 << 20]);
      else StoreFixture.put(c.userdata(), new byte[1 << 16]);
      long t = System.currentTimeMillis() - 400_000;
      org.robolectric.shadows.ShadowActivityManager.reset();
      died(t + (Integer) a[0], (Integer) a[1], (Integer) a[2], 0, (String) a[3]);
      left(t);
      store.prefs().edit().putString("selBooting", c.id).commit();
      open();
      assertEquals(java.util.Arrays.toString(a), a[5], e.selinuxRecord(c) != null);
      assertFalse(store.prefs().contains("selBooting"));
    }
    assertEquals("开了 1 分钟没到桌面，被你关掉了", e.selinuxRecord(c).why);
  }

  /** 一加的 o-kill 没写原因：还没到桌面的照样换稳妥的开法，不然次次都一样被关；到过桌面的不怪直通 */
  @Test public void theMakersKillerWhileBootingStillFallsBack() throws Exception {
    long t = System.currentTimeMillis() - 300_000;
    died(t + 40_000, 13, 2040, 0, "[UNKNOWN] o-kill(40)");
    left(t);
    store.prefs().edit().putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
    open();
    assertFalse(store.prefs().getBoolean("accelLazy", false) || store.prefs().contains("accelBooting"));
    assertTrue(e.guardNote().text, e.guardNote().text.contains("手机自带的清理把 App 关了"));
    e.clearGuardNote();
    // 直通和加速都开着：一次只怪一样，先是直通
    left(t);
    store.prefs().edit().putString("gpuBooting", c.id).putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
    open();
    assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains("手机自带的清理把 App 关了"));
    assertTrue(store.prefs().getBoolean("accelLazy", false));
    assertNull(e.guardNote());
    e.gpuTryAgain(c);
    left(t);
    store.prefs().edit().putString("gpuRunning", c.id + " " + t).commit();
    open();
    assertNull(e.gpuSoft(c));
    assertNull(e.gpuFailure(c));
    assertFalse(e.takeGpuHold(c));
  }

  /** 本机驱动的开机途中被手机的清理、内存不够关掉：换 Turnip 省不下多少内存，头一次什么都不怪，只提一句；连着第二次才算没成 */
  @Test public void killedWhileBootingWithThePhonesDriver() throws Exception {
    long t = System.currentTimeMillis() - 300_000;
    Object[][] all = {{13, 2002, "[UNKNOWN] o-kill(2)"}, {3, 0, "low memory"}};
    String ver = "ab|" + app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
    for (Object[] a : all) {
      org.robolectric.shadows.ShadowActivityManager.reset();
      died(t + 60_000, (Integer) a[0], (Integer) a[1], 0, (String) a[2]);
      for (int i = 0; i < 2; i++) {
        left(t);
        store.prefs().edit().putString("gpuBooting", c.id).putBoolean("gpuBootingAdreno", true).putString("gpuFailAdrenoBuild." + c.id, ver)
            .putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
        open();
        assertEquals(a[2] + " " + i, i == 1, e.gpuAdrenoFailure(c) != null);
        assertNull(e.gpuFailure(c));
        assertTrue("加速也不怪", store.prefs().getBoolean("accelLazy", false));
        assertNull(e.guardNote());
        assertFalse(store.prefs().contains("gpuBooting") || store.prefs().contains("accelBooting"));
        assertEquals("头一次先不自动开", i == 0, e.takeGpuHold(c));
        if (i == 0) assertTrue(e.gpuSoft(c).text, e.gpuSoft(c).text.contains("开了 60 秒还没到桌面") && e.gpuSoft(c).text.contains("不算没成"));
      }
      e.gpuTryAgain(c);
    }
    // 写明是占得太多的（109）：换驱动没有用，自己少给内存，几次都不怪它
    org.robolectric.shadows.ShadowActivityManager.reset();
    died(t + 60_000, 13, 2109, 0, "[UNKNOWN] o-kill(109)");
    for (int i = 0; i < 3; i++) {
      left(t);
      store.prefs().edit().putString("gpuBooting", c.id).putBoolean("gpuBootingAdreno", true).putString("gpuFailAdrenoBuild." + c.id, ver).commit();
      open();
      assertNull("" + i, e.gpuAdrenoFailure(c));
      assertNull(e.gpuFailure(c));
      assertTrue(e.takeGpuHold(c));
    }
  }

  /** 写明是占得太多的（o-kill 109）：不换开法，下次开机自己少给内存；从 v181 换过来的第一次不算在它头上 */
  @Test public void tooMuchMemoryOnlyMeansLessMemory() throws Exception {
    long t = System.currentTimeMillis();
    died(t + 5_000, 13, 2040, 0, "[UNKNOWN] o-kill(109)");
    left(t);
    store.prefs().edit().putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
    open();
    assertTrue(store.prefs().getBoolean("accelLazy", false));
    assertNull(e.guardNote());
    assertNotNull(e.memHint(c));
    assertEquals(0, MemCap.strict(store.prefs()));
    left(t);
    store.prefs().edit().putBoolean(MemCap.RUN_PREF, true).putInt("memCapBooting", 1).putInt("memCapBad", 1).commit();
    open();
    assertEquals(1, MemCap.strict(store.prefs()));
    assertTrue("不是它没开好", store.prefs().getBoolean(MemCap.PREF, true));
  }

  /** 一加上被关的：被关前的内存账进摘要，线挪到那时的合计以下 */
  @Test public void theLastMinutesAreInTheDigest() throws Exception {
    org.robolectric.shadows.ShadowBuild.setManufacturer("OnePlus");
    long t = System.currentTimeMillis();
    died(t + 77_000, 13, 2109, 0, "[UNKNOWN] o-kill(109)");
    left(t);
    File f = MemBox.file(MemFlow.file(c.dir));
    new MemBox(f).put(76_000, "前台 合计 3100 = 虚拟机 2000", 3100, false, 5000, false);
    store.prefs().edit().putBoolean(MemCap.RUN_PREF, true).commit();
    open();
    String s = AppExit.section(AppExit.load(new File(c.logs(), AppExit.FILE)), new ArrayList<>());
    assertTrue(s, s.contains("上次被关前的内存") && s.contains("  76 前台 合计 3100 = 虚拟机 2000"));
    assertTrue(store.prefs().contains(MemCap.LINE_PREF));
    assertTrue(e.memHint(c).big);
    assertTrue(MemHint.parse(e.memHint(c).toText()).big);
  }

  /** 带着它连着两次没开到桌面整个 App 就没了，又不是因为内存：自动关掉，用户再打开就从头数 */
  @Test public void sizingIsTurnedOffWhenItKeepsFailing() throws Exception {
    store.prefs().edit().putBoolean("undo184", true).commit(); // 升上来那一次会清计数，这里测的是之后
    long t = System.currentTimeMillis() - 300_000;
    died(t + 40_000, 5, 0, 11, "crash");
    for (int i = 0; i < 2; i++) {
      assertTrue(store.prefs().getBoolean(MemCap.PREF, true));
      left(t);
      store.prefs().edit().putInt("memCapBooting", 1).commit();
      open();
    }
    assertFalse(store.prefs().getBoolean(MemCap.PREF, true));
    e.setMemCap(true);
    assertFalse(store.prefs().contains("memCapOff") || store.prefs().contains("memCapBad"));
  }

  /** 崩溃、内存不够、没有记录：和以前一样记着，话里带上原因 */
  @Test public void crashesAndTheUnclearCountAsBefore() throws Exception {
    Object[][] all = {{5, 11, "信号 11"}, {3, 0, "内存不够"}, {2, 9, "没写是谁"}, {-1, 0, "App 就没了"}};
    for (Object[] a : all) {
      long t = System.currentTimeMillis() - 300_000;
      org.robolectric.shadows.ShadowActivityManager.reset();
      if ((Integer) a[0] >= 0) died(t + 40_000, (Integer) a[0], 0, (Integer) a[1], "");
      left(t);
      store.prefs().edit().putString("gpuBooting", c.id).commit();
      open();
      assertTrue(e.gpuFailure(c).text, e.gpuFailure(c).text.contains((String) a[2]) && e.gpuFailure(c).text.contains("App 就没了"));
      e.gpuTryAgain(c);
      left(t);
      store.prefs().edit().putString("gpuRunning", c.id + " " + t).commit();
      open();
      assertTrue(e.gpuSoft(c).text, e.gpuSoft(c).text.contains("开着 GPU 直通时") && ((Integer) a[0] < 0 || e.gpuSoft(c).text.contains((String) a[2])));
      assertTrue(e.takeGpuHold(c));
      e.gpuSoftClear(c);
      left(t);
      store.prefs().edit().putString("accelBooting", "x").putBoolean("accelLazy", true).commit();
      open();
      assertFalse(store.prefs().getBoolean("accelLazy", false));
      assertTrue(e.guardNote().text, e.guardNote().text.contains("App 就没了") && ((Integer) a[0] < 0 || e.guardNote().text.contains((String) a[2])));
      e.clearGuardNote();
    }
  }

  /** Java 闪退：系统不给调用栈，用 App 自己记的 */
  @Test public void javaCrashBringsItsOwnStack() throws Exception {
    long t = System.currentTimeMillis() - 5000;
    Files.write(CrashLog.file(app).toPath(), "时间：x\n线程：main\n\njava.lang.IllegalStateException: boo\n\tat com.xycs.vmbench.A.b(A.java:12)\n".getBytes(StandardCharsets.UTF_8));
    log("x\n");
    died(t + 1000, 4, 0, 0, "crash");
    left(t);
    open();
    String d = e.digestNow(c);
    assertTrue(d, d.contains("闪退了") && d.contains("IllegalStateException: boo") && d.contains("at com.xycs.vmbench.A.b(A.java:12)"));
    // 以前留下的不算这次的
    assertTrue(CrashLog.file(app).setLastModified(t - 3_600_000));
    assertTrue(AppExit.javaTrace(CrashLog.file(app), run(t)).isEmpty());
  }

  private void until(String what, java.util.function.BooleanSupplier ok) throws Exception {
    for (int i = 0; i < 2000 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what, ok.getAsBoolean());
  }

  /** 开着时记着自己是谁，停了就删；日志里有手机内存那行，而且已经写到文件里 */
  @Test public void rememberedOnlyWhileTheVmRuns() throws Exception {
    File k = new File(lib, "libumlandroid.so");
    Files.write(k.toPath(), "#!/bin/sh\necho hello\nexec sleep 20\n".getBytes(StandardCharsets.UTF_8));
    assertTrue(k.setExecutable(true));
    c.gpuMode = GpuPass.STD;
    c.save();
    // 上一次是划掉的：这次开机以后说明那是上一次
    long t = System.currentTimeMillis() - 200_000;
    died(t + 1000, 10, 22, 0, "remove task");
    left(t);
    open();
    e.start(c);
    until("起来了", e::running);
    AppExit.Run r = AppExit.Run.parse(store.prefs().getString(AppExit.PREF, null));
    assertNotNull(r);
    assertEquals(c.id, r.vm);
    assertEquals(android.os.Process.myPid(), r.pid);
    File last = new File(c.logs(), "last.log");
    until("手机内存写进文件了", () -> {
      try {
        return new String(Files.readAllBytes(last.toPath()), StandardCharsets.UTF_8).contains("] 手机内存：可用 ");
      } catch (Exception x) {
        return false;
      }
    });
    // 系统提醒收内存：马上记一行，同一个级别不刷屏
    for (int i = 0; i < 3; i++) RuntimeEnvironment.getApplication().onTrimMemory(15);
    String log = new String(Files.readAllBytes(last.toPath()), StandardCharsets.UTF_8);
    assertEquals(log, 2, log.split("系统提醒收内存（15，内存非常紧）", -1).length);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("上一次开机（不是这次）没关机 App 就没了") && !d.startsWith("==诊断摘要==\n没关机"));
    assertTrue(d, d.contains("==手机内存=="));
    assertFalse(r.stopping);
    e.forceStop();
    r = AppExit.Run.parse(store.prefs().getString(AppExit.PREF, null));
    assertTrue("按了停止就记上（或者已经停完删掉了）", r == null || r.stopping);
    until("停了", () -> !e.running() && !e.busy);
    until("删了", () -> !store.prefs().contains(AppExit.PREF));
  }
}
