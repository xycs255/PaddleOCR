package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.os.Looper;
import com.xycs.vmbench.Identity.Field;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 开着时改的设置：另外放着，能撤销；关机、重启、App 被杀、快照、复制、备份、恢复出厂时各怎么办。内核和网络程序是 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VmPendingTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "nextlib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    Files.write(new File(lib, "libvulkan_vm.so").toPath(), new byte[] {1});
    script("libvmnet.so", "echo \"$*\" >>" + lib + "/net\n: >\"$1\"\nexec sleep 60");
    // 见到 again 就当虚拟机里自己点了重启，off 是自己关机，die 是崩了
    script("libumlandroid.so", "echo \"$*\" >>" + lib + "/boots\necho sys.boot_completed=1\nwhile :; do\n"
        + "for w in again:99 off:0 die:139; do f=" + lib + "/${w%:*}; [ -f $f ] && { rm $f; [ $w = off:0 ] && echo 'reboot: Power down'; exit ${w#*:}; }; done\nsleep 0.05\ndone");
    c = store.create("主力机");
    c.cpus = 4;
    c.memMb = 4096;
    c.save();
    VmGfx.setForTest(0, null);
    open();
    e.setRunMode(1);
  }

  @After public void tearDown() throws Exception {
    if (e.running()) e.forceStop();
    stopped();
    VmGfx.startedWidth = VmGfx.startedHeight = 0;
    VmGfx.setForTest(null, null);
  }

  private void script(String name, String body) throws Exception {
    File f = new File(lib, name);
    Files.write(f.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  /** 相当于重新打开 App */
  private void open() throws Exception {
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("app-exit")) t.join(20_000);
    shadowOf(Looper.getMainLooper()).idle();
  }

  private interface Cond {
    boolean met() throws Exception;
  }

  private void until(String what, Cond x) throws Exception {
    for (int i = 0; i < 2000; i++) {
      if (x.met()) return;
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    throw new AssertionError(what + "：" + e.status + "\n" + e.exportLog());
  }

  private String[] boots(String n) throws Exception {
    File f = new File(lib, n);
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n") : new String[0];
  }

  private void booted(int n) throws Exception {
    until("开第 " + n + " 次", () -> boots("boots").length == n && e.booted());
  }

  private void boot(int n) throws Exception {
    e.start(c);
    booted(n);
  }

  private void stopped() throws Exception {
    until("停下", () -> !e.running() && !e.busy && VmDone.alive() == null);
  }

  private void say(String what) throws Exception {
    assertTrue(new File(lib, what).createNewFile());
  }

  private String last(String n) throws Exception {
    String[] b = boots(n);
    return b[b.length - 1];
  }

  private static boolean has(String line, String a) {
    return Arrays.asList(line.split(" ")).contains(a);
  }

  private File file() {
    return new File(c.dir, VmPending.FILE);
  }

  private VmConfig disk() throws Exception {
    return VmConfig.load(c.dir);
  }

  @Test public void whenItIsOffAChangeIsJustSaved() throws Exception {
    e.setNext(c, VmPending.MEM, 6144);
    assertEquals(6144, c.memMb);
    assertEquals(6144, disk().memMb);
    assertFalse(file().exists());
    assertSame("没有要等的就是它自己", c, c.after());
  }

  @Test public void whileOnItWaitsAndCanBeTakenBack() throws Exception {
    boot(1);
    e.setNext(c, VmPending.MEM, 6144);
    e.setNext(c, VmPending.CPUS, 2);
    assertEquals("正在用的不变", 4096, c.memMb);
    assertEquals("诊断摘要、给了多少内存照旧", 4096, disk().memMb);
    assertEquals(6144, c.after().memMb);
    assertEquals(2, c.after().cpus);
    assertEquals(Arrays.asList(VmPending.MEM, VmPending.CPUS), c.next.keys());
    assertTrue(file().exists());
    c.lastRun = 7;
    c.save();  // 引擎自己存一次，不能把等着的存进去
    assertEquals(4096, disk().memMb);
    // 改回原来的 = 没改
    e.setNext(c, VmPending.CPUS, 4);
    assertEquals(Arrays.asList(VmPending.MEM), c.next.keys());
    e.undoNext(c);
    assertTrue(c.next.isEmpty());
    assertFalse(file().exists());
    say("again");
    booted(2);
    assertTrue(last("boots"), has(last("boots"), "mem=4096M"));
  }

  @Test public void theCopyIsReadOnly() throws Exception {
    boot(1);
    e.setNext(c, VmPending.CPUS, 2);
    VmConfig a = c.after();
    a.name = "x";
    a.save();
    StoreFixture.why(a::saveOrThrow);
    assertEquals("主力机", disk().name);
  }

  @Test public void turningOffMergesThem() throws Exception {
    boot(1);
    e.setNext(c, VmPending.MEM, 6144);
    e.setNext(c, VmPending.NET, false);
    e.setNext(c, VmPending.DPI, 320);
    say("off");
    stopped();
    assertEquals("6144 false 320", c.memMb + " " + c.net + " " + c.dpi);
    assertEquals(6144, disk().memMb);
    assertFalse(file().exists());
    int nets = boots("net").length;
    boot(2);
    assertTrue(has(last("boots"), "mem=6144M"));
    assertEquals("网关了就不起网络程序", nets, boots("net").length);
  }

  /** 虚拟机里自己点的重启：不换 App 进程，马上用上；网络程序跟着重起 */
  @Test public void aRebootFromInsideUsesThem() throws Exception {
    boot(1);
    assertTrue(boots("net").length == 1 && !last("net").contains("15555"));
    e.setNext(c, VmPending.MEM, 6144);
    e.setNext(c, VmPending.ADB, true);
    e.setSelinux(c, SelinuxMode.STRICT);
    assertTrue(e.selinuxStatus(c), e.selinuxStatus(c).contains("下次开机换成严格"));
    say("again");
    booted(2);
    assertTrue(last("boots"), has(last("boots"), "mem=6144M") && has(last("boots"), SelinuxMode.ARG));
    assertTrue(last("net"), boots("net").length == 2 && last("net").contains("15555"));
    assertTrue(c.next.isEmpty());
    assertEquals(6144, store.memMb(c));
    say("again");
    booted(3);
    assertEquals("没改就不重起", 2, boots("net").length);
  }

  @Test public void theNetworkFollowsAReboot() throws Exception {
    boot(1);
    e.setNext(c, VmPending.NET, false);
    say("again");
    booted(2);
    assertEquals(1, boots("net").length);
    assertFalse(last("boots"), last("boots").contains("vmnet.sock"));
    e.setNext(c, VmPending.NET, true);
    say("again");
    booted(3);
    assertEquals(2, boots("net").length);
    assertTrue(last("boots"), last("boots").contains("vmnet.sock"));
  }

  /** 从自己定的改回「自动」：开着时写的是现在会给多少，不是正在用的那个数 */
  @Test public void backToAutomaticMemory() throws Exception {
    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    mi.totalMem = 15234L << 20;
    shadowOf(RuntimeEnvironment.getApplication().getSystemService(ActivityManager.class)).setMemoryInfo(mi);
    boot(1);
    e.setNext(c, VmPending.MEM, 0);
    assertEquals(4096, store.memMb(c));
    assertEquals(4608, store.memMb(c.after()));
    say("again");
    booted(2);
    assertTrue(last("boots"), has(last("boots"), "mem=4608M"));
    assertEquals(4608, store.memGiven(c));
  }

  /** 换了画面大小：渲染器这个进程里换不了，普通重启先留着；关机再开（重开 App）才合 */
  @Test public void aNewScreenSizeWaitsForAFreshApp() throws Exception {
    int[] r = c.resolution();
    VmGfx.startedWidth = r[0];
    VmGfx.startedHeight = r[1];
    boot(1);
    assertFalse(e.needsRelaunch(c));
    e.setNext(c, VmPending.RES, c.res == 1 ? 2 : 1);
    e.setNext(c, VmPending.DPI, 320);
    e.setNext(c, VmPending.CPUS, 2);
    assertTrue(e.needsRelaunch(c));
    assertEquals(new HashSet<>(Arrays.asList(VmPending.RES, VmPending.DPI)), e.needApp(c));
    say("again");
    booted(2);
    assertEquals("能用上的用上了", 2, c.cpus);
    assertEquals(Arrays.asList(VmPending.RES, VmPending.DPI), c.next.keys());
    assertEquals("大小照旧", r[0], c.resolution()[0]);
    assertEquals(0, c.dpi);
    // 只改回大小，显示大小就能用上了
    e.setNext(c, VmPending.RES, c.res);
    assertTrue(e.needApp(c).isEmpty());
    e.setNext(c, VmPending.RES, c.res == 1 ? 2 : 1);
    // 「重开」：关机，关好了交给界面重开 App
    VmConfig[] ask = {null};
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String m) {}
      @Override public void onResult(String t, String x) {}
      @Override public void onBooted(VmConfig v) {}
      @Override public void onNeedRelaunch(VmConfig v) { ask[0] = v; }
    });
    assertNull(e.reopen(c));
    say("off");
    until("要重开 App", () -> ask[0] != null);
    assertSame(c, ask[0]);
    assertTrue(c.next.isEmpty() && c.dpi == 320 && c.resolution()[0] != r[0]);
    assertTrue(e.needsRelaunch(c));
  }

  /** 渲染器是按兼容起的：第一次换成直通要重开 App，普通重启留着；从直通换回兼容不用 */
  @Test public void gpuPassthroughWaitsForAFreshApp() throws Exception {
    boot(1);
    assertFalse(GpuPass.hasFeature(VmGfx.appliedFeatures()));
    e.setGpuMode(c, GpuPass.TURNIP);
    assertFalse(c.gpuPass());
    assertTrue(c.after().gpuPass() && e.needsRelaunch(c));
    e.setNext(c, VmPending.SKIA, true);
    say("again");
    booted(2);
    assertFalse(c.gpuPass());
    assertTrue(c.gpuSkiaVk && c.after().gpuPass());
    say("off");
    stopped();
    assertTrue(c.gpuPass());
    // 新的 App 进程：渲染器带着直通的特性起
    VmGfx.setForTest(0, null);
    open();
    boot(3);
    assertTrue(last("boots"), has(last("boots"), "vm.gpu=turnip"));
    e.setGpuMode(c, GpuPass.STD);
    assertFalse(e.needsRelaunch(c));
    say("again");
    booted(4);
    assertFalse(last("boots"), last("boots").contains("vm.gpu=turnip"));
    assertTrue(c.next.isEmpty());
  }

  /** 开着时改了，还没重启 App 就被杀了：重新打开就合进去。「给了多少内存」说的还是被杀那次的，提醒不会认错 */
  @Test public void theAppIsKilledBeforeTheyAreUsed() throws Exception {
    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    mi.totalMem = 15234L << 20;
    shadowOf(RuntimeEnvironment.getApplication().getSystemService(ActivityManager.class)).setMemoryInfo(mi);
    c.memMb = 9728;
    c.save();
    c.next.put(VmPending.MEM, 3072);
    c.next.put(VmPending.CPUS, 2);
    c.next.put(VmPending.SELINUX, SelinuxMode.STRICT);
    Files.write(new File(c.logs(), "last.log").toPath(), "x\n".getBytes(StandardCharsets.UTF_8));
    long t = System.currentTimeMillis();
    store.prefs().edit().putString(AppExit.PREF, new AppExit.Run(c.id, 4242, t, -1, false, "142").toText()).commit();
    android.app.ApplicationExitInfo x = org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setPid(4242).setRealUid(10321).setPackageUid(10321).setDefiningUid(10321)
        .setProcessName(RuntimeEnvironment.getApplication().getPackageName()).setTimestamp(t + 5000).setReason(android.app.ApplicationExitInfo.REASON_LOW_MEMORY).setStatus(0).setImportance(125).setDescription("").build();
    shadowOf(RuntimeEnvironment.getApplication().getSystemService(ActivityManager.class)).addApplicationExitInfo((Object) x);
    open();
    assertEquals("3072 2", c.memMb + " " + c.cpus);
    assertFalse(file().exists());
    assertEquals(3072, disk().memMb);
    assertNull("内存已经改小了，不用再提醒", e.memHint(c));
    List<File> l = VmEngine.bootDigests(c);
    assertEquals(1, l.size());
    String t2 = new String(Files.readAllBytes(l.get(0).toPath()), StandardCharsets.UTF_8);
    assertTrue("补的摘要说的是被杀那次用的：" + t2, t2.contains("选的：宽容"));
    assertEquals(SelinuxMode.STRICT, c.selinux);
  }

  @Test public void aBadFileIsIgnored() throws Exception {
    for (String s : new String[] {"", "{", "[]", "{\"cpus\":99,\"memMb\":\"x\",\"res\":-1,\"dpi\":9,\"gpuMode\":\"y\",\"selinux\":3,\"net\":1,\"root\":\"none\"}"}) {
      Files.write(file().toPath(), s.getBytes(StandardCharsets.UTF_8));
      open();
      assertEquals(s, "4 4096 true official", c.cpus + " " + c.memMb + " " + c.net + " " + c.root);
      assertFalse(s, file().exists());
    }
    Files.write(file().toPath(), "{\"cpus\":2,\"memMb\":3}".getBytes(StandardCharsets.UTF_8));
    open();
    assertEquals("好的那项还算", "2 4096", c.cpus + " " + c.memMb);
  }

  @Test public void copiesAndBackupsTakeWhatYouPicked() throws Exception {
    VmConfig v = StoreFixture.vm(store, "源", 1);
    v.next.put(VmPending.CPUS, 2);
    v.next.put(VmPending.NET, false);
    VmConfig n = store.cloneVm(v, "副本", null);
    assertEquals("2 false", n.cpus + " " + n.net);
    assertFalse("等着的文件不带过去", new File(n.dir, VmPending.FILE).exists());
    assertTrue(n.next.isEmpty());
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(store, v, null, o, null);
    VmConfig b = store.importBackup(new ByteArrayInputStream(o.toByteArray()), null);
    assertEquals("2 false", b.cpus + " " + b.net);
    assertEquals("源还是原来的", 4, v.cpus);
  }

  /** 恢复快照：Root、上网跟着快照走，等着的上网不能再盖掉它；硬件是用户后来选的，留着 */
  @Test public void restoringASnapshot() throws Exception {
    VmConfig v = StoreFixture.vm(store, "源", 1);
    v.net = false;
    v.save();
    SnapshotStore.take(store, v, "a", null);
    List<SnapshotStore.Snap> l = SnapshotStore.list(v);
    v.next.put(VmPending.CPUS, 2);
    v.next.put(VmPending.NET, true);
    SnapshotStore.restore(store, v, l.get(0), null, false, null);
    assertEquals(2, v.cpus);
    assertTrue(v.next.isEmpty());
    assertFalse(new File(v.dir, VmPending.FILE).exists());
    VmConfig d = VmConfig.load(v.dir);
    assertEquals(2, d.cpus);
  }

  @Test public void factoryResetKeepsTheSettings() throws Exception {
    VmConfig v = StoreFixture.vm(store, "源", 1);
    v.next.put(VmPending.MEM, 6144);
    store.factoryReset(v);
    assertEquals(6144, v.memMb);
    assertTrue(v.next.isEmpty() && !v.userdata().exists());
  }

  /** 意外停止、开不起来以后：等着的也合进去，再开就是新的 */
  @Test public void aCrashMergesThem() throws Exception {
    boot(1);
    e.setNext(c, VmPending.CPUS, 2);
    say("die");
    stopped();
    assertEquals(2, c.cpus);
    assertFalse(file().exists());
  }

  /** 手机信息、机型直接存（引擎自己知道这次开机用的是哪份），也能撤销 */
  @Test public void phoneInfoCanBeTakenBack() throws Exception {
    boot(1);
    String was = c.ident.get(Field.MODEL);
    Identity to = c.ident.copy();
    to.set(Field.MODEL, "MyPhone 1");
    c.ident = to;
    c.save();
    assertTrue(e.identStale(c));
    e.identUndo(c);
    assertFalse(e.identStale(c));
    assertEquals(was, c.ident.get(Field.MODEL));
    assertEquals(was, disk().ident.get(Field.MODEL));
    // 换了一套编号，也撤得掉
    c.ident = store.renumber(c.ident.copy());
    c.ident.resetIds = true;
    c.save();
    assertTrue(e.identStale(c));
    e.identUndo(c);
    assertFalse(e.identStale(c));
    assertFalse(c.ident.resetIds);
    assertNotNull(c.ident.get(Field.SERIAL));
  }
}
