package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 照手机的算法量整个 App（{@link MemWeigh}），和手机打招呼的广播里读出来的数（{@link MemBox} 在 MemFlowTest） */
public class MemWeighTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  private File proc, sys;

  private static void put(File f, String s) throws IOException {
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), s.getBytes(StandardCharsets.US_ASCII));
  }

  private void process(int pid, int anon, int file, int shmem, int swap) throws IOException {
    put(new File(proc, pid + "/smaps_rollup"), "12c00000-7ffc1000 ---p 00000000 00:00 0    [rollup]\nRss:  999999 kB\nPss:   " + (anon + file + shmem) * 1024 + " kB\nPss_Dirty:  5 kB\nPss_Anon:   " + anon * 1024
        + " kB\nPss_File:  " + file * 1024 + " kB\nPss_Shmem:  " + shmem * 1024 + " kB\nSwap: 77777 kB\nSwapPss:  " + swap * 1024 + " kB\nLocked: 0 kB\n");
  }

  private MemWeigh scale(long gfx) {
    return new MemWeigh(proc, sys) {
      @Override long graphics() { return gfx; }
      @Override long nano() { return 0; }
    };
  }

  private void fresh() throws IOException {
    proc = tmp.newFolder();
    sys = tmp.newFolder();
    process(100, 180, 60, 10, 30);  // App
    process(200, 250, 200, 3900, 20);  // 虚拟机：它的内存、直接映射的文件
    for (int i = 0; i < 50; i++) process(300 + i, 1, 1, 0, 0);
    put(new File(proc, "self/status"), "RssAnon:\t 184320 kB\nRssFile:\t 92160 kB\nRssShmem:\t 10240 kB\n");
    put(new File(proc, "meminfo"), "x");
    put(new File(proc, "400/smaps_rollup"), "");  // 内核里没有内存的
    assertTrue(new File(proc, "500").mkdir());  // 读不到
  }

  @Test public void everyProcessIsAdded() throws Exception {
    fresh();
    MemWeigh.Now n = scale(40).weigh(200, 3900);
    assertEquals(52, n.procs);
    assertEquals(1, n.missed);
    assertEquals(480, n.anon);
    assertEquals(310, n.file);
    assertEquals(50, n.swap);
    assertEquals("虚拟机的内存不算在「别的」里", 480 + 310 + 50 + 10, n.rest());
    assertEquals(220, n.app);
    MemWeigh.Rest r = MemWeigh.rest(n, 220, 500, true);
    assertEquals(850 + 540, r.mb);
    assertTrue(r.sure);
    assertEquals("App 自己又多了 100，马上算上", 850 + 540 + 100, MemWeigh.rest(n, 320, 500, true).mb);
    assertEquals("少了的等下一次量", 850 + 540, MemWeigh.rest(n, 120, 500, true).mb);
    assertEquals("内核没说显存：用估的", 850 + 540, MemWeigh.rest(n, 220, -1, true).mb);
    assertEquals("兼容图形：显存都在 App 名下", 850 + 40, MemWeigh.rest(n, 220, 0, false).mb);
    assertTrue(n.line(), n.line().contains("52 个进程（1 个读不到）") && n.line().contains("匿名 480 文件 310"));
    // 手机把虚拟机的内存压走了一截：随时回来，不当成少了
    assertEquals(840, scale(40).weigh(200, 4200).rest());
  }

  /** 有的进程读不到、没看见虚拟机的内存：加出来的偏少，还是按估的 */
  @Test public void halfAWeighingIsNotOne() throws Exception {
    fresh();
    for (int i = 0; i < 10; i++) assertTrue(new File(proc, "" + (600 + i)).mkdir());
    MemWeigh.Now n = scale(40).weigh(200, 3900);
    assertEquals(11, n.missed);
    assertFalse(MemWeigh.rest(n, 220, 500, true).sure);
    assertTrue(n.line(), n.line().endsWith("；没量全，先不用"));
    fresh();
    assertTrue(new File(proc, "200/smaps_rollup").delete() && new File(proc, "200").delete());
    assertFalse("看不见虚拟机", MemWeigh.rest(scale(40).weigh(200, 3900), 220, 500, true).sure);
  }

  @Test public void theDriversOwnCountIsBetter() throws Exception {
    fresh();
    for (String k : new String[] {"gpumem_mapped", "gpumem_unmapped", "imported_mem"}) put(new File(sys, "class/kgsl/kgsl/proc/200/" + k), (300L << 20) + "\n");
    MemWeigh.Now n = scale(-1).weigh(200, 3900);
    assertEquals(900, n.kgsl);
    assertEquals(900, MemWeigh.rest(n, 220, 500, true).gpu);
  }

  @Test public void beforeItIsWeighedItIsGuessedHigh() {
    MemWeigh.Rest r = MemWeigh.rest(null, 90, -1, true);
    assertFalse(r.sure);
    assertEquals(MemWeigh.APP_LEAST + MemWeigh.GPU + MemWeigh.FILES, r.mb);
    assertTrue(r.mb > MemWeigh.rest(null, 90, -1, false).mb);
  }

  @Test public void notTooOften() {
    MemWeigh.Now n = new MemWeigh.Now();
    n.ms = 50;
    assertEquals(MemWeigh.EARLY_GAP, MemWeigh.gap(n, 20_000, false));
    assertEquals(MemWeigh.GAP, MemWeigh.gap(n, 200_000, false));
    assertEquals(MemWeigh.NEAR_GAP, MemWeigh.gap(n, 200_000, true));
    n.ms = 2_000;
    assertEquals("慢的手机少量几次", 120_000, MemWeigh.gap(n, 20_000, true));
    proc = new File(tmp.getRoot(), "none");
    assertNull(scale(0).weigh(1, 1));
  }

  @Test public void anOldKernelDoesNotSplitIt() throws Exception {
    File f = new File(tmp.getRoot(), "r");
    put(f, "x [rollup]\nPss:   2048 kB\nSwapPss:  1024 kB\n");
    long[] s = new long[4];
    assertEquals(1, MemWeigh.rollup(f, s));
    assertEquals(2048, s[2]);
    assertEquals(1024, s[3]);
    assertEquals(-1, MemWeigh.rollup(new File(tmp.getRoot(), "gone"), s));
  }
}
