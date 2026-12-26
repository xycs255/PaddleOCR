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

  @Test public void whatThePhoneHasLeftDecides() {
    // 日志里开机时的四种：7 GB 出头的两次和以前一样，只剩 4 GB 的少给一点
    assertEquals(4608, MemAuto.pick(PHONE, 7159, 0));
    assertEquals(4608, MemAuto.pick(PHONE, 7068, 0));
    assertEquals(4096, MemAuto.pick(PHONE, 4187, 0));
    assertEquals(4096, MemAuto.pick(PHONE, 1500, 0));
    assertEquals(5120, MemAuto.pick(PHONE, 7700, 0));
    assertEquals(5632, MemAuto.pick(PHONE, 8200, 0));
    assertEquals(6144, MemAuto.pick(PHONE, 14000, 0));
    assertEquals("读不到可用多少：和以前一样", 4608, MemAuto.pick(PHONE, -1, 0));
    // 别的手机：8 GB 的不比以前多要，24 GB 的不比以前少
    assertEquals(VmStore.autoMemMb(7500), MemAuto.pick(7500, 3500, 0));
    assertEquals(4096, MemAuto.pick(11400, 6000, 0));
    assertEquals(VmStore.autoMemMb(11400), MemAuto.pick(11400, 3000, 0));
    assertEquals(VmStore.autoMemMb(23500), MemAuto.pick(23500, 23000, 0));
  }

  @Test public void neverSqueezesThePhoneOrTheGuest() {
    for (long total = 2500; total <= 24500; total += 500)
      for (long avail = 0; avail <= total; avail += 97) {
        String at = total + "/" + avail;
        long old = VmStore.autoMemMb(total), mb = MemAuto.pick(total, avail, 0);
        assertEquals(at, 0, mb % 512);
        assertTrue(at, mb >= VmStore.MIN_MEM_MB && mb >= Math.min(4096, old) && mb <= Math.max(old, 6144));
        // 比以前多给的时候，开完机手机还剩总数的 1/8 以上（取整最多差 256）
        if (mb > old && mb > 4096) assertTrue(at + " " + mb, avail - mb - MemAuto.AROUND >= total / 8 - 256);
        if (mb > old) assertTrue(at, mb <= total * 45 / 100);
        long more = MemAuto.pick(total, avail + 512, 0);
        assertTrue(at + " 手机剩得多反而给得少", avail == 0 || more >= mb);
      }
  }

  /** 界面上写着的和真给的一样：可用的内存在分界线上晃，不换；差得多了才换 */
  @Test public void theNumberDoesNotFlicker() {
    long edge = 4608 + 256 + 600 + PHONE / 8;
    long up = MemAuto.pick(PHONE, edge + 5, 0), down = MemAuto.pick(PHONE, edge - 5, 0);
    assertEquals(5120, up);
    assertEquals(4608, down);
    for (int d = -120; d <= 120; d += 10) {
      assertEquals(up, MemAuto.pick(PHONE, edge + d, up));
      assertEquals(down, MemAuto.pick(PHONE, edge + d, down));
    }
    assertEquals(4608, MemAuto.pick(PHONE, edge - 200, up));
    assertEquals(5120, MemAuto.pick(PHONE, edge + 200, down));
    assertEquals("上次的数超出现在的范围（换过手机数据）：不用它", 4608, MemAuto.pick(PHONE, 7159, 9728));
  }

  @Test public void onlyMakerSystemsOnAutomatic() throws Exception {
    VmConfig a = store.create("原版"), m = maker("一加");
    a.memMb = 0;
    phone(PHONE, 8200);
    assertEquals(4608, store.memMb(a));
    assertEquals(5632, store.memMb(m));
    assertEquals(5632, store.autoMb(m.system));
    assertTrue(store.summary(m), store.summary(m).contains(" 5.5 GB "));
    m.memMb = 3072;
    assertEquals("自己定的不动", 3072, store.memMb(m));
    m.memMb = 0;
    store.prefs().edit().putBoolean(MemAuto.PREF, false).commit();
    assertEquals("关掉就是 v161 的", 4608, store.memMb(m));
    assertEquals(VmStore.autoMemMb(PHONE), store.autoMb(m.system));
  }

  /** 开着时一直是开机给的那个数，手机的可用怎么变都不管；停了才重新算 */
  @Test public void whileItRunsItIsWhatItGot() throws Exception {
    VmConfig m = maker("一加"), other = store.create("第二台");
    other.system = m.system;
    other.memMb = 0;
    phone(PHONE, 8200);
    long shown = store.memMb(m);
    phone(PHONE, 8100);
    store.memStart(m);
    assertEquals("界面上写的就是给的", shown, store.memMb(m));
    phone(PHONE, 1900);
    assertEquals(5632, store.memMb(m));
    assertEquals("别的那台：现在可用的被这台占着，不拿来算", 5632, store.memMb(other));
    store.memStop();
    assertEquals(4096, store.memMb(m));
    assertEquals("上次给了多少还记得", 5632, store.memGiven(m));
    m.memMb = 3072;
    store.memStart(m);
    store.memStop();
    m.memMb = 0;
    assertEquals("最近一次是自己定的：不提再以前的自动", 4096, store.memGiven(m));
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
    for (String x : new String[] {"vm.zram=0", "vm.zram", "vm.zram="}) {
      assertFalse(x, RunMode.injectZram(true, 4608, cmd, l(x)));
      assertEquals(2, cmd.size());
    }
    cmd = l("mem=4608M");
    assertFalse("安全模式不带", RunMode.injectZram(true, 4608, cmd, none));
    assertFalse(RunMode.injectZram(true, 4608, l("cohost=all"), l("cohost=off")));
    // 手写了大小：别的两个自己补上，大小不改（手写的排在后面，由引擎加）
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
