package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.app.Application;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 厂商系统的内存「自动」（{@link MemAuto}）和压缩内存的启动参数（{@link RunMode#injectZram}）。数字是一加 13 日志里的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MemAutoTest {
  private static final long PHONE = 15107;
  @Rule public final TemporaryFolder dir = new TemporaryFolder();
  private VmStore store;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    store = VmStore.get(RuntimeEnvironment.getApplication());
    phone(PHONE, 7159);
  }

  private void phone(long total, long avail) throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    mi.totalMem = total << 20;
    shadowOf(app.getSystemService(ActivityManager.class)).setMemoryInfo(mi);
    store.proc = dir.getRoot();
    Files.write(new File(dir.getRoot(), "meminfo").toPath(),
        ("MemTotal: " + total * 1024 + " kB\nMemFree: 1 kB\nMemAvailable:   " + avail * 1024 + " kB\nBuffers: 1 kB\n").getBytes(StandardCharsets.US_ASCII));
  }

  /** 一台厂商系统的：目录里有 ROM 这个文件就算（{@link SystemImport#maker}） */
  private VmConfig maker(String name) throws Exception {
    SystemImport s = new SystemImport(new File(store.gsiRoot, "g1"));
    s.dir.mkdirs();
    Files.write(new File(s.dir, "ROM").toPath(), new byte[] {'x'});
    VmConfig c = store.create(name);
    c.system = VmConfig.gsi("g1");
    c.memMb = 0;
    c.save();
    assertTrue(store.isMaker(c));
    return c;
  }

  @Test public void onlyWhenThePhoneHasPlenty() {
    // 日志里开机时的四种（7159、7068、4187、1500）都和以前一样：给得再少，虚拟机里连映射着的文件都放不下
    for (long avail : new long[] {7159, 7068, 4187, 1500, 8200}) assertEquals(4608, MemAuto.pick(PHONE, avail, 0));
    assertEquals(4608, MemAuto.pick(PHONE, 8854, 0));
    assertEquals(5120, MemAuto.pick(PHONE, 8855, 0));
    assertEquals(5632, MemAuto.pick(PHONE, 9500, 0));
    assertEquals(6144, MemAuto.pick(PHONE, 14000, 0));
    assertEquals("读不到可用多少：和以前一样", 4608, MemAuto.pick(PHONE, -1, 0));
    // 别的手机：小的不多要，24 GB 的不比以前少
    assertEquals(VmStore.autoMemMb(7500), MemAuto.pick(7500, 3500, 0));
    assertEquals(VmStore.autoMemMb(11400), MemAuto.pick(11400, 6000, 0));
    assertEquals(VmStore.autoMemMb(23500), MemAuto.pick(23500, 23000, 0));
  }

  private static final long[][] PHONES = {  // 系统报的、v169、快速模式原版、快速模式厂商系统
      {3700, 2048, 2048, 2048}, {5600, 2048, 2048, 2304}, {7400, 2048, 2304, 3328}, {9400, 3072, 3072, 4096},
      {11200, 3584, 3584, 4608}, {PHONE, 4608, 4608, 4608}, {17000, 5632, 5632, 5632}, {23500, 7680, 7680, 7680}, {31000, 8192, 8192, 8192}};

  /** 一共多大的手机给多少。15107 是量的，别的按标称估的 */
  @Test public void byPhoneSize() throws Exception {
    VmConfig a = store.create("原版"), m = maker("一加");
    a.memMb = 0;
    for (long[] p : PHONES) {
      String at = p[0] + " MB 的手机";
      phone(p[0], p[0] / 2);
      for (int mode = 0; mode < 2; mode++)
        for (String extra : new String[] {"", "cohost=all", "cohost=off"}) {
          store.prefs().edit().putInt("runMode", mode).putString("extraArgs", extra).commit();
          boolean fast = extra.isEmpty() ? mode == 1 : extra.endsWith("all");
          assertEquals(at, fast ? p[2] : p[1], store.memMb(a));
          assertEquals(at, fast ? p[3] : p[1], store.memMb(m));
        }
      for (int i = 1; i < 4; i++) if (p[0] > 5000) assertTrue(at + "：不越过提醒和归还内存的 45%", p[i] <= MemGive.Gate.cap(new MemGive.Phone(0, p[0], 0, true, false)) && MemGive.warn(p[i], p[0], 0, true) == null);
      assertTrue(at + "：不比以前少", p[2] >= p[1] && p[3] >= p[2]);
    }
    long was = 0, wasMaker = 0;
    for (long t = 2500; t < 33000; t += 50) {  // 大一点的手机不会反而少
      long s = VmStore.autoFast(t, false), k = VmStore.autoFast(t, true);
      assertTrue("" + t, s >= was && k >= wasMaker && k >= s && s >= VmStore.autoMemMb(t) && s - VmStore.autoMemMb(t) <= 256);
      was = s;
      wasMaker = k;
    }
  }

  /** 快速模式的多给，实际用安全模式开时退回 v169 的数；看手机空得多才给的、自己定的不动 */
  @Test public void safeModeGetsWhatItAlwaysGot() throws Exception {
    VmConfig a = store.create("原版"), m = maker("一加");
    a.memMb = 0;
    store.prefs().edit().putInt("runMode", 1).commit();
    phone(7400, 3500);
    for (VmConfig c : new VmConfig[] {a, m}) {
      store.memStart(c, false);
      assertEquals(c == a ? 2304 : 3328, store.memMb(c));
      store.memSafe(c);
      assertEquals(2048, store.memMb(c));
      assertEquals(2048, store.memGiven(c));
      store.memStop();
      c.memMb = 3072;
      store.memStart(c, false);
      store.memSafe(c);
      assertEquals(3072, store.memMb(c));
      store.memStop();
      c.memMb = 0;
    }
    store.prefs().edit().putBoolean(MemAuto.PREF, true).commit();
    phone(PHONE, 9500);
    store.memStart(m, false);
    store.memSafe(m);
    assertEquals(5632, store.memMb(m));
  }

  /** 多给了的，用满以后手机还在「宽松」那条线上：归还内存那边（v162 的 MemPlan 前台也是这条）不会转头又要回去 */
  @Test public void whatIsGivenIsNotAskedBack() {
    assertEquals(2832, MemAuto.leave(PHONE));
    int more = 0;
    for (long total = 2500; total <= 24500; total += 500)
      for (long avail = 0; avail <= total; avail += 97) {
        String at = total + "/" + avail;
        long old = VmStore.autoMemMb(total), mb = MemAuto.pick(total, avail, 0);
        assertEquals(at, 0, mb % 512);
        assertTrue(at + " 不比 v161 少", mb >= old && mb <= Math.max(old, 6144));
        assertTrue(at + " 手机剩得多反而给得少", MemAuto.pick(total, avail + 512, 0) >= mb);
        if (mb == old) continue;
        more++;
        assertTrue(at, mb <= total * 45 / 100);
        // 60 秒时差得最多的那次（903）也算上
        MemGive.Phone full = new MemGive.Phone(avail - mb - 903, total, 0, false, false);
        assertTrue(at + " " + mb, MemGive.Gate.relaxed(full));
      }
    assertTrue("" + more, more > 100);
  }

  /** 界面上写着的和真给的一样：可用的内存在分界线上晃，不换；差得多了才换 */
  @Test public void theNumberDoesNotFlicker() {
    long edge = 8855;
    for (int d = -120; d <= 500; d += 10) assertEquals("" + d, 5120, MemAuto.pick(PHONE, edge + d, 5120));
    for (int d = -500; d < 120; d += 10) assertEquals("" + d, 4608, MemAuto.pick(PHONE, edge + d, 4608));
    assertEquals(4608, MemAuto.pick(PHONE, edge - 200, 5120));
    assertEquals(5120, MemAuto.pick(PHONE, edge + 200, 4608));
    assertEquals("上次的数超出现在的范围（换过手机数据）：不用它", 4608, MemAuto.pick(PHONE, 7159, 9728));
    assertEquals(4608, MemAuto.pick(PHONE, 0, 9728));
  }

  @Test public void onlyMakerSystemsOnAutomaticAndOnlyWhenAsked() throws Exception {
    VmConfig a = store.create("原版"), m = maker("一加");
    a.memMb = 0;
    phone(PHONE, 9500);
    assertEquals("默认关着：和 v161 一样", 4608, store.memMb(m));
    assertFalse(store.autoByFree(m.system));
    store.prefs().edit().putBoolean(MemAuto.PREF, true).commit();
    assertEquals(4608, store.memMb(a));
    assertEquals(5632, store.memMb(m));
    assertEquals(5632, store.autoMb(m.system));
    assertTrue(store.summary(m), store.summary(m).contains(" 5.5 GB "));
    m.memMb = 3072;
    assertEquals("自己定的不动", 3072, store.memMb(m));
  }

  /** 开着时一直是开机给的那个数，手机的可用怎么变都不管；停了才重新算 */
  @Test public void whileItRunsItIsWhatItGot() throws Exception {
    VmConfig m = maker("一加"), other = store.create("第二台");
    store.prefs().edit().putBoolean(MemAuto.PREF, true).commit();
    other.system = m.system;
    other.memMb = 0;
    phone(PHONE, 9500);
    long shown = store.memMb(m);
    phone(PHONE, 9400);
    assertFalse(store.memStart(m, false));
    assertEquals("界面上写的就是给的", shown, store.memMb(m));
    phone(PHONE, 1900);
    assertEquals(5632, store.memMb(m));
    assertEquals("别的那台：现在可用的被这台占着，不拿来算", 5632, store.memMb(other));
    store.memStop();
    assertEquals(4608, store.memMb(m));
    assertEquals("上次给了多少还记得", 5632, store.memGiven(m));
    m.memMb = 3072;
    store.memStart(m, false);
    store.memStop();
    m.memMb = 0;
    assertEquals("最近一次是自己定的：不提再以前的自动", 4608, store.memGiven(m));
  }

  /** 停了接着再开：手机还没收回上一次占的，现在可用多少是假的，照上一次给 */
  @Test public void startingAgainKeepsTheNumber() throws Exception {
    VmConfig m = maker("一加"), other = store.create("第二台");
    android.content.SharedPreferences p = store.prefs();
    p.edit().putBoolean(MemAuto.PREF, true).commit();
    other.system = m.system;
    other.memMb = 0;
    phone(PHONE, 9500);
    assertFalse("第一次没有上一次", store.memStart(m, true));
    assertEquals(5632, store.memMb(m));
    for (int i = 0; i < 2; i++) {
      store.memStop();
      phone(PHONE, 4000);
      assertEquals("界面问过一次，不影响", 4608, store.memMb(m));
      assertTrue(store.memStart(m, true));
      assertEquals(5632, store.memMb(m));
      assertEquals(5632, store.memGiven(m));
    }
    store.memStop();
    assertFalse("用户自己点的开机：重新看手机", store.memStart(m, false));
    assertEquals(4608, store.memMb(m));
    store.memStop();
    phone(PHONE, 9500);
    store.memStart(m, false);
    store.memStop();
    phone(PHONE, 4000);
    assertFalse("换了一台", store.memStart(other, true));
    assertEquals(4608, store.memMb(other));
    // 中间改过设置的，新的设置算数
    for (Runnable change : new Runnable[] {() -> p.edit().putBoolean(MemAuto.PREF, false).commit(), () -> m.memMb = 3072}) {
      p.edit().putBoolean(MemAuto.PREF, true).commit();
      store.memStop();
      phone(PHONE, 9500);
      store.memStart(m, false);
      assertEquals(5632, store.memMb(m));
      store.memStop();
      phone(PHONE, 4000);
      change.run();
      assertFalse(store.memStart(m, true));
      assertEquals(m.memMb == 0 ? 4608 : 3072, store.memMb(m));
    }
    store.memStop();
    m.memMb = 0;
    assertFalse("上一次是自己定的，改成了自动", store.memStart(m, true));
    assertEquals(4608, store.memMb(m));
  }

  // ---- 压缩内存的参数 ----

  private static List<String> l(String s) { return new ArrayList<>(Arrays.asList(s.split(" "))); }

  @Test public void theThreeArgumentsGoTogether() {
    List<String> cmd = l("mem=4608M cohost=all"), none = l("");
    assertTrue(RunMode.injectZram(true, 4608, cmd, none));
    assertEquals("[mem=4608M, cohost=all, zram.num_devices=1, vm.zram=2304, sysctl.vm.swappiness=100]", cmd.toString());
    cmd = l("mem=4608M cohost=all");
    assertFalse("默认关着：命令行一个字不变", RunMode.injectZram(false, 4608, cmd, none));
    assertEquals(2, cmd.size());
    for (String x : new String[] {"vm.zram=0", "vm.zram", "vm.zram=", "vm.zram=00", "vm.zram=abc", "vm.zram=-5", "vm.zram=2048x", "vm.zram=16385", "vm.zram=99999999999999999999"}) {
      assertFalse(x, RunMode.injectZram(true, 4608, cmd, l(x)));
      assertEquals(x, x.matches(".*=.*([1-9]|abc).*"), RunMode.zramOdd(l(x)));
      assertEquals(2, cmd.size());
    }
    cmd = l("mem=4608M");
    assertFalse("安全模式不带", RunMode.injectZram(true, 4608, cmd, none));
    assertFalse(RunMode.injectZram(true, 4608, l("cohost=all"), l("cohost=off")));
    // 手写了大小：别的两个自己补上，大小不改（手写的排在后面，由引擎加）
    assertFalse(RunMode.zramOdd(l("vm.zram=16384")) || RunMode.zramOdd(none));
    assertTrue(RunMode.injectZram(false, 4608, cmd, l("vm.zram=1536 sysctl.vm.swappiness=60")));
    assertEquals("[mem=4608M, zram.num_devices=1]", cmd.toString());
  }

  @Test public void howBig() {
    assertEquals(2304, RunMode.zramMb(4608));
    assertEquals(2048, RunMode.zramMb(4096));
    assertEquals(1024, RunMode.zramMb(2048));
    assertEquals(3072, RunMode.zramMb(8192));
  }
}
