package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 磁盘加密测速：读 vmperf 的输出、下结论、存盘再读、测完以后核对三个文件 */
public class DiskCheckTest {
  private static final String[] WARM = {"rand_read_4k_q1", "rand_read_4k_q16", "rand_write_4k_q1", "rand_write_4k_q16", "seq_read_128k", "seq_write_128k", "seq_read_1m", "seq_write_1m"};
  private static final String[] COLD = {"rand_read_4k_q1", "rand_read_4k_q16", "seq_read_128k", "seq_read_1m"};
  static final String GOOD = data("ok ops 900 mb 80 holes 40 kept 0 unsupported 0 ms 3000") + data("kept");
  static final String DONE = "DISK-MARK 264241152 4194304 3\nDISK-DONE ok ms 70000\nvinit: selftest exit 0\n";
  private static final String FILES = files("ok");
  private File dir;

  @Before public void setUp() throws Exception {
    dir = new File(Files.createTempDirectory("disk").toFile(), DiskCheck.DIR);
  }

  @After public void tearDown() {
    DiskCheck.delete(dir);
    dir.getParentFile().delete();
  }

  private static String data(String what) {
    return "DISK-DATA plain " + what + "\nDISK-DATA merged " + what + "\nDISK-DATA enc " + what + "\n";
  }

  private static String files(String enc) {
    return "DISK-FILE plain ok\nDISK-FILE merged ok\nDISK-FILE enc " + enc + "\n";
  }

  /** 每一项的速度：合并的是原来的 m 倍，加密的是 e 倍，每轮各跳 ±jump，手机还一轮比一轮慢 */
  static String rows(int rounds, double m, double e, double jump) {
    StringBuilder b = new StringBuilder("DISK-BEGIN rounds 12 size 268435456\nDISK-CACHED 0 100\n");
    Random r = new Random(1);
    for (int phase = 0; phase < 2; phase++)
      for (int n = 0; n < rounds; n++)
        for (String i : phase == 0 ? WARM : COLD) {
          double v = 30_000 * (1 + n * 0.2);
          b.append(String.format(Locale.ROOT, "DISK-R %s %s %d %.0f %.0f %.0f\n", DiskCheck.PHASE[phase], i, n, v, v * (m + jump * (2 * r.nextDouble() - 1)), v * (e + jump * (2 * r.nextDouble() - 1))));
        }
    return b.toString();
  }

  private static DiskCheck.Report read(String text, String end, int code) {
    DiskCheck.Report r = new DiskCheck.Report(1_700_000_000_000L, "152", "安全模式，6 核 1024 MB");
    for (String l : text.split("\n")) r.line(l + "\r");
    r.end = end;
    r.code = code;
    return r;
  }

  private static DiskCheck.Report ended(String text) {
    return read(text, KernelCheck.Report.ENDED, 0);
  }

  @Test public void passes() {
    DiskCheck.Report r = ended("[    0.1] Linux version 7.2\n" + rows(12, 0.8, 1.05, 0.01) + GOOD + "DISK-AES warm seq_read_128k 1000000 250000 1000000\n" + DONE + FILES);
    assertNull(r.why());
    assertFalse(r.failed());
    assertEquals(144, r.rows);
    assertEquals(12, r.items().size());
    List<String> l = r.lines();
    assertTrue(l.get(0), l.get(0).startsWith("能过 10 %：加密后每一项都没有慢过 10 %，最慢的是「"));
    assertEquals("合并读写（不加密）：测过的每一项都没有慢过 5 %；变快的有 12 项", l.get(1));
    // 比现在的盘只慢 5 %，但那是合并读写省下来的；单看加密是慢三成
    assertTrue(l.get(2), l.get(2).startsWith("单看加密这一步（和合并读写比），最多慢 3"));
    assertEquals("处理器加解密每秒 4.0 GB；占时间最多的是「连续读 128 KB」，占 25 %", l.get(3));
    assertEquals("三个盘的数据都核对过，全对；加密盘的文件里找不到明文", l.get(4));
    assertTrue(r.raw().isEmpty());
    String t = r.full();
    assertTrue(t, t.contains("数据已经在手机内存里（12 轮）\n  能过 随机读 4 KB：加密后慢 5 %（+") && t.contains("数据要从手机存储里读（12 轮）\n"));
    assertTrue(t, t.contains("现在的盘 63.0 微秒，合并读写 5") && t.contains("现在的盘 1984 MB/s"));
    assertTrue(r.section().length() <= 1800);
  }

  @Test public void aSlowOneFailsAndANoisyOneIsNotJudged() {
    DiskCheck.Report r = ended(rows(12, 1, 1.23, 0.01) + GOOD + DONE + FILES);
    assertTrue(r.failed());
    assertTrue(r.summary(), r.summary().startsWith("过不了 10 %：加密后有 12 项慢得更多，最慢的是「"));
    assertTrue(r.full(), r.full().contains("  没过 连续写 1 MB：加密后慢 2"));
    // 中位数没超过，但有一轮没一轮的：不能说能过，也不能说过不了
    r = ended(rows(12, 1, 1.08, 0.3) + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("说不准：有 "));
    assertFalse(r.failed());
    r = ended(rows(6, 1, 1.02, 0) + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("说不准：手机太慢，只测了 6 轮（要 10 轮）"));
    assertTrue(r.lines().toString(), r.lines().contains("合并读写（不加密）：轮数不够，说不准"));
    // 合并读写自己变慢了：以后就不能给所有的盘用上
    r = ended(rows(12, 1.2, 1.05, 0.01) + GOOD + DONE + FILES);
    assertTrue(r.lines().get(1), r.lines().get(1).startsWith("合并读写（不加密）：变慢的有 「随机读 4 KB」慢 "));
  }

  /** 个别一两轮特别离谱不影响结论 */
  @Test public void aFewOutliersDoNotMatter() {
    double[] v = new double[12];
    Arrays.fill(v, 0.05);
    v[3] = 9;
    v[7] = -0.9;
    DiskCheck.Slow s = new DiskCheck.Slow(v);
    assertEquals(0.05, s.mid, 1e-9);
    assertEquals(DiskCheck.OK, s.state(12));
    assertEquals("慢 5 %（+5 % 到 +5 %）", s.text());
    assertEquals(2, DiskCheck.Slow.trim(12));
    assertEquals(1, DiskCheck.Slow.trim(10));
    assertEquals(0, DiskCheck.Slow.trim(6));
    assertEquals(0, DiskCheck.Slow.trim(1));
    assertEquals("一样快（−4 % 到 0 %）", new DiskCheck.Slow(new double[] {-0.04, 0.001, 0.002}).text());
  }

  /** 数据不对比慢要紧：先说它，再快也不能说能过 */
  @Test public void wrongDataComesFirst() {
    String bad = "DISK-DATA enc bad sector 458760 want gen 105 got garbage sector 1 gen 2 after op 5 write sector 458752 count 9\n";
    DiskCheck.Report r = ended(rows(12, 1, 1, 0) + "DISK-DATA plain ok ops 1 mb 1 holes 1 kept 0 unsupported 0 ms 1\n" + bad + "DISK-DONE bad ms 1\nvinit: selftest exit 1\n");
    assertTrue(r.failed());
    assertTrue(r.summary(), r.summary().startsWith("不能用：加密盘上读回来的数据不对（enc bad sector 458760"));
    assertFalse(r.lines().toString(), r.lines().toString().contains("能过"));
    assertTrue(r.raw().toString(), r.raw().toString().contains("after op 5"));
    // 里面看都对，App 到文件里一看有明文
    r = ended(rows(12, 1, 1, 0) + GOOD + DONE + files("bad 加密盘的文件里有没加密的数据，扇区 9"));
    assertTrue(r.summary(), r.failed() && r.summary().startsWith("不能用：加密盘上读回来的数据不对（加密盘的文件里有没加密的数据，扇区 9）"));
    // 文件没核对成，不能当成过了
    r = ended(rows(12, 1, 1, 0) + GOOD + DONE);
    assertEquals("没测完：测速程序自己说没做完", r.summary());
    assertTrue(r.failed());
  }

  @Test public void whyItDidNotFinish() {
    assertEquals("没测完：这台手机的处理器没有 AES 指令，用不了加密盘", read("ubd: no disk key, not starting: this CPU has no AES instructions", KernelCheck.Report.ENDED, 98).summary());
    assertEquals("没测完：内核没收下密钥（its check value is wrong）", read("ubd: no disk key, not starting: its check value is wrong", KernelCheck.Report.ENDED, 98).summary());
    assertEquals("没测完：内核没收下密钥（退出码 98）", read("x", KernelCheck.Report.ENDED, 98).summary());
    assertEquals("没测完：中途取消了", read(rows(1, 1, 1, 0), KernelCheck.Report.CANCEL, 0).summary());
    assertEquals("没测完：中途 App 没了", read(rows(1, 1, 1, 0), null, 0).summary());
    assertEquals("没测完：测到一半就停了（退出码 1）", read(rows(1, 1, 1, 0), KernelCheck.Report.ENDED, 1).summary());
    assertEquals("没测完：测速程序没起来", ended("vinit: selftest exec /vmperf 失败（No such file or directory）\nvinit: selftest exit 127").summary());
    assertEquals("没测完：3 分钟没有结果，停掉了", read(rows(1, 1, 1, 0), KernelCheck.Report.LATE, -1).summary());
    assertEquals("没测完：内核停了（panic）", read(rows(1, 1, 1, 0) + "Kernel panic - not syncing: x", KernelCheck.Report.ENDED, 134).summary());
    // 内核不认识 m、e：盘没出来，说得出是哪一句
    DiskCheck.Report r = ended("Failed to initialize device with \"1dm=/x\" : Expected '=' or flag letter (r, s, c, t or d)\nDISK-ERR open merged /dev/ubdb：No such file or directory\nvinit: selftest exit 1");
    assertEquals("没测完：测速程序没能开始", r.summary());
    assertEquals(2, r.raw().size());
  }

  private static String noCold(String t, int from) {
    StringBuilder b = new StringBuilder();
    for (String l : t.split("\n")) if (!l.startsWith("DISK-R cold") || Integer.parseInt(l.split(" ")[3]) < from) b.append(l).append('\n');
    return b.toString();
  }

  /** 第二种情况没测成：第一种照样算，但不能说「每一项都能过」；为什么没测成要说对 */
  @Test public void withoutTheColdHalf() {
    String t = rows(12, 1, 1.02, 0);
    DiskCheck.Report r = ended(noCold(t, 0) + GOOD + "DISK-DROP 0\nDISK-ERR cold：手机没让清掉缓存\n" + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("数据在手机内存里时能过 10 %，最慢的是「") && r.summary().endsWith("；从手机存储里读没测成（手机没让清掉缓存）"));
    assertEquals("合并读写（不加密）：测过的每一项都没有慢过 5 %；从手机存储里读没测成", r.lines().get(1));
    assertFalse(r.failed());
    // 测到第 5 轮才清不掉：不是手机太慢
    r = ended(noCold(t, 5) + GOOD + "DISK-ERR cold：手机没让清掉缓存\n" + DONE + FILES);
    assertTrue(r.summary(), r.summary().endsWith("；从手机存储里读没测成（手机没让清掉缓存，只有 5 轮（要 10 轮））"));
    r = ended(noCold(t, 0) + GOOD + "DISK-ERR cold：手机太慢，时间不够\n" + DONE + FILES);
    assertTrue(r.summary(), r.summary().endsWith("没测成（手机太慢，时间不够）"));
    // 一声不响少了一半，或者少一项，也不行
    r = ended(noCold(t, 0) + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().endsWith("没测成（少了数据）"));
    r = ended(t.replaceAll("(?m)^DISK-R cold seq_read_1m.*\n", "") + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().endsWith("没测成（少了数据）"));
    r = ended(t.replaceAll("(?m)^DISK-R warm seq_read_1m.*\n", "") + GOOD + DONE + FILES);
    assertEquals("说不准：有几项没有数", r.summary());
    r = ended(t.replaceAll("(?m)^DISK-R (warm|cold seq_read_1m).*\n", "") + GOOD + DONE + FILES);
    assertEquals("说不准：有几项没有数", r.summary());
    // 第二种少一项，剩下的里有一项肯定过不了：点的就是那一项
    r = ended(t.replaceAll("(?m)^DISK-R cold seq_read_1m.*\n", "").replaceAll("(?m)^(DISK-R cold seq_read_128k \\S+) .*$", "$1 100 100 150") + GOOD + DONE + FILES);
    assertEquals("过不了 10 %：加密后有 1 项慢得更多，最慢的是「连续读 128 KB（从存储里读）」慢 50 %", r.summary());
    r = ended(GOOD + DONE + FILES);
    assertEquals("说不准：一项数字也没有", r.summary());
    // 第一种已经过不了：照说，第二种没测成另起一行
    r = ended(noCold(rows(12, 1, 1.3, 0), 0) + GOOD + "DISK-ERR cold：手机没让清掉缓存\n" + DONE + FILES);
    assertTrue(r.summary(), r.failed() && r.summary().startsWith("过不了 10 %：加密后有 8 项"));
    assertTrue(r.lines().toString(), r.lines().contains("从手机存储里读没测成：手机没让清掉缓存"));
  }

  /** 读写出过错的，测够了轮数也不能下结论（测速程序后面的步骤照样会做完） */
  @Test public void anIoErrorIsNotAPass() {
    String e = "DISK-ERR aio enc rand_write_4k_q16：Input/output error\n", bad = DONE.replace("DONE ok", "DONE bad").replace("exit 0", "exit 1");
    for (String t : new String[] {noCold(rows(11, 1, 1.01, 0), 0) + e + GOOD, rows(12, 1, 1.01, 0) + GOOD + e}) {
      DiskCheck.Report r = ended(t + bad + FILES);
      assertTrue(r.failed());
      assertEquals("[不能用：加密盘读写出错（aio enc rand_write_4k_q16：Input/output error）。请复制结果发给开发者]", r.lines().toString());
      assertFalse("单独一项也不能写着能过", r.full().contains("能过"));
      assertTrue(r.raw().toString(), r.raw().toString().contains("DISK-ERR aio enc"));
    }
    DiskCheck.Report r = ended(rows(12, 1, 1, 0) + "DISK-ERR io plain write off=4096 len=512：没做满\n" + bad);
    assertTrue(r.summary(), r.summary().startsWith("不能用：现在的盘读写出错（io plain write off=4096"));
    r = ended(rows(12, 1, 1, 0) + "DISK-ERR discard merged off=0 len=512：Input/output error\n" + bad);
    assertTrue(r.summary(), r.summary().startsWith("不能用：合并读写的盘读写出错"));
    // 只有结尾那行、或者只有退出码说不对，也算
    r = ended(rows(12, 1, 1, 0) + GOOD + DONE.replace("DONE ok", "DONE bad") + FILES);
    assertTrue(r.failed() && r.summary().equals("没测完：测速程序自己说没做完") && r.lines().size() == 1);
    for (String x : new String[] {"exit 1", "signal 7"}) {
      r = ended(rows(12, 1, 1, 0) + GOOD + DONE.replace("exit 0", x) + FILES);
      assertEquals("没测完：测速程序自己说没做完", r.summary());
    }
  }

  /** 手机空间用完了：老的读写方式只说得出「读写出错」，不能怪盘 */
  @Test public void thePhoneIsFull() {
    for (String e : new String[] {"DISK-ERR io merged write off=1048576 len=1048576：No space left on device\n", "DISK-ERR io plain write off=1048576 len=1048576：Input/output error\nDISK-FREE 3\n"}) {
      DiskCheck.Report r = read("DISK-BEGIN rounds 12 size 268435456\n" + e + "vinit: selftest exit 1\n", KernelCheck.Report.ENDED, 0);
      assertEquals("没测完：手机空间不够，测到一半写不下了", r.summary());
    }
    DiskCheck.Report r = ended("DISK-BEGIN rounds 12 size 268435456\nDISK-ERR io plain write off=0 len=512：Input/output error\nvinit: selftest exit 1\nDISK-FREE 5000\n");
    assertTrue(r.summary(), r.summary().startsWith("不能用：现在的盘读写出错"));
    // 建文件时就不够
    r = read("", KernelCheck.Report.ERROR, 0);
    r.error = DiskCheck.reason(new java.io.IOException("write failed: ENOSPC (No space left on device)"));
    assertEquals("没测完：起不来：手机空间不够", r.summary());
  }

  /** 「数据已经在手机内存里」要有根据：手机把它们赶走过一部分，读的那几项就不作数 */
  @Test public void readsOnlyCountWhenTheDataWasInMemory() {
    String t = rows(12, 1, 1.02, 0);
    assertTrue(ended(t + "DISK-CACHED 7 95\n" + GOOD + DONE + FILES).summary().startsWith("能过 10 %"));
    DiskCheck.Report r = ended(t + "DISK-CACHED 7 41\nDISK-CACHED 8 99\n" + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("说不准：手机内存不够，测读的数据有时只剩 41 % 在内存里。关掉别的 App 再测一次"));
    int n = 0;
    for (DiskCheck.Item i : r.items()) if (i.state() == DiskCheck.UNSURE) n++;
    assertEquals("只有第一种情况的 4 项读", 4, n);
    assertTrue(r.lines().toString(), r.lines().get(1).startsWith("合并读写（不加密）：说不准的有 4 项"));
    assertTrue(r.full(), r.full().contains("  不准 随机读 4 KB：") && r.full().contains("  能过 随机写 4 KB："));
    r = ended(t + "DISK-CACHED 7 -1\n" + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("说不准：没能确认测读的数据在不在手机内存里"));
    r = ended(t.replace("DISK-CACHED 0 100\n", "") + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("说不准：没能确认"));
  }

  /** 合并读写要不要给所有的盘用上就看那一句：波动太大时不能说成「没有变慢的」 */
  @Test public void noisyMergedIsNotCalledFine() {
    DiskCheck.Report r = ended(rows(12, 1.08, 1.08, 0.12) + GOOD + DONE + FILES);
    String l = r.lines().get(1);
    assertTrue(l, l.contains("说不准的有 ") && l.contains("中间值最差的是「") && !l.contains("没有慢过"));
    // 肯定的变慢和说不准的分开说
    r = ended(rows(12, 1.2, 1.2, 0.01) + GOOD + DONE + FILES);
    assertTrue(r.lines().get(1), r.lines().get(1).startsWith("合并读写（不加密）：变慢的有 「") && !r.lines().get(1).contains("说不准"));
    // 只慢 3 %，但是每次都慢：也要说
    r = ended(rows(12, 1.03, 1.03, 0.005) + GOOD + DONE + FILES);
    assertTrue(r.lines().get(1), r.lines().get(1).startsWith("合并读写（不加密）：变慢的有 「"));
    r = ended(rows(12, 1.02, 1.02, 0.02) + GOOD + DONE + FILES);
    assertEquals("合并读写（不加密）：测过的每一项都没有慢过 5 %", r.lines().get(1));
  }

  @Test public void leftTheAppMeanwhile() {
    DiskCheck.Report r = ended(rows(12, 1, 1.02, 0) + "DISK-AWAY\n" + GOOD + DONE + FILES);
    assertTrue(r.summary(), r.summary().startsWith("能过 10 %"));
    assertTrue(r.lines().toString(), r.lines().contains("测的时候离开过 App 或者锁过屏，手机可能降了速，数字不一定准"));
  }

  @Test public void savedAndReadBack() {
    DiskCheck.Report r = new DiskCheck.Report(1_700_000_000_000L, "152", "安全模式");
    r.end = KernelCheck.Report.ENDED;
    r.ms = 70_000;
    DiskCheck.Report q = DiskCheck.Report.parse(r.headLine() + "\n" + rows(12, 0.9, 1, 0.01) + GOOD + DONE + FILES + r.tailLine() + "\n");
    assertNotNull(q);
    assertTrue(q.summary(), q.summary().startsWith("能过 10 %"));
    assertEquals("152", q.app);
    assertEquals(70_000, q.ms);
    assertNull(DiskCheck.Report.parse("别的日志\n"));
    assertEquals("没测完：中途 App 没了", DiskCheck.Report.parse(r.headLine() + "\nDISK-BEGIN rounds 12 size 1\nDISK-R warm seq").summary());
  }

  // ---- 核对文件 ----

  /** 和 vmperf_disk.h 的 dk_pat 一样；同一个数也写在 android/perf/check-vmperf.sh 里 */
  @Test public void samePatternAsVmperf() throws Exception {
    byte[] b = new byte[4 << 20];
    for (int i = 0; i < b.length / 512; i++) DiskCheck.pattern(b, i * 512, 252 * 2048 + i, 3);
    assertEquals("b1be9961715907bff6fb989d0e17158ba41125a643f580fa1910fabcb6bdf986", DiskXtsTest.hex(MessageDigest.getInstance("SHA-256").digest(b)));
  }

  /** 像内核那样把图样留在三个文件里 */
  static void fill(File dir, byte[] key) throws Exception {
    DiskXts x = new DiskXts(key);
    File[] f = DiskCheck.images(dir);
    for (int d = 0; d < 3; d++) {
      try (RandomAccessFile r = new RandomAccessFile(f[d], "rw")) {
        byte[] b = new byte[4 << 20], s = new byte[512];
        for (int i = 0; i < b.length / 512; i++) DiskCheck.pattern(b, i * 512, 252 * 2048 + i, 3);
        if (d == DiskCheck.ENC) x.encrypt(b, 0, b.length, 252 << 20);
        r.seek(252 << 20);
        r.write(b);
        for (long sec = (64 << 11) + 3; sec < 224 << 11; sec += 20011) {
          DiskCheck.pattern(s, 0, sec, 1);
          if (d == DiskCheck.ENC) x.encrypt(s, 0, 512, sec * 512);
          r.seek(sec * 512);
          r.write(s);
        }
      }
    }
  }

  private static void write(File f, long at, byte[] b) throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.seek(at);
      r.write(b);
    }
  }

  @Test public void looksIntoTheFiles() throws Exception {
    byte[] key = new byte[DiskXts.KEY], other = new byte[DiskXts.KEY];
    new Random(4).nextBytes(key);
    new Random(5).nextBytes(other);
    DiskCheck.Report r = ended(DONE);
    assertEquals(252 << 20, r.markAt);
    DiskCheck.create(dir);
    assertEquals("[DISK-FILE plain bad 内容不对，扇区 516096, DISK-FILE merged bad 内容不对，扇区 516096, DISK-FILE enc bad 解出来不对，扇区 516096]", DiskCheck.verify(dir, key, r).toString());
    fill(dir, key);
    assertEquals("[DISK-FILE plain ok, DISK-FILE merged ok, DISK-FILE enc ok]", DiskCheck.verify(dir, key, r).toString());
    assertEquals("DISK-FILE enc bad 解出来不对，扇区 516096", DiskCheck.verify(dir, other, r).get(2));
    File enc = DiskCheck.images(dir)[DiskCheck.ENC];
    // 文件别处有一个扇区是明文
    byte[] s = new byte[512];
    DiskCheck.pattern(s, 0, 77, 2);
    write(enc, 77 * 512, s);
    assertEquals("DISK-FILE enc bad 加密盘的文件里有没加密的数据，扇区 77", DiskCheck.verify(dir, key, r).get(2));
    write(enc, 77 * 512, new byte[512]);
    // 坏一个字节
    write(enc, (252 << 20) + 5000, new byte[] {1, 2});
    assertEquals("DISK-FILE enc bad 解出来不对，扇区 516105", DiskCheck.verify(dir, key, r).get(2));
    // 内核根本没加密：和合并的一样
    Files.copy(DiskCheck.images(dir)[DiskCheck.MERGED].toPath(), enc.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    assertTrue(DiskCheck.verify(dir, key, r).get(2).startsWith("DISK-FILE enc bad 加密盘的文件里有没加密的数据"));
    DiskCheck.delete(dir);
    assertTrue(DiskCheck.verify(dir, key, r).get(0).startsWith("DISK-FILE plain bad 读不了"));
  }

  @Test public void temporaryFiles() throws Exception {
    DiskCheck.create(dir);
    for (File f : DiskCheck.images(dir)) assertEquals(DiskCheck.IMG, f.length());
    write(DiskCheck.images(dir)[2], 0, new byte[] {1});
    DiskCheck.create(dir);  // 上次没删干净的：重新来，是空的
    byte[] b = new byte[16];
    try (RandomAccessFile f = new RandomAccessFile(DiskCheck.images(dir)[2], "r")) {
      f.readFully(b);
    }
    assertArrayEquals(new byte[16], b);
    // 测试内核还活着（占着锁）：先不删，等它没了再来
    Process p = new ProcessBuilder("python3", "-I", "-c", "import fcntl,sys\nf=open(sys.argv[1],'r+b')\nfcntl.lockf(f,fcntl.LOCK_EX)\nprint('x',flush=True)\nsys.stdin.read()", DiskCheck.images(dir)[1].getPath()).start();
    assertEquals('x', p.getInputStream().read());
    assertFalse(DiskCheck.sweep(dir));
    assertTrue(DiskCheck.images(dir)[0].exists());
    p.getOutputStream().close();
    p.waitFor();
    Files.write(new File(dir, "ramdisk.img").toPath(), new byte[9]);
    assertTrue(DiskCheck.sweep(dir));
    assertFalse(dir.exists());
    assertTrue(DiskCheck.sweep(dir));
    assertTrue(dir.getParentFile().exists());
  }

  @Test public void theCommandLine() {
    CohostCheck.Step s = DiskCheck.step(new File("/d"), false);
    assertEquals(Arrays.asList("ubd0d=/d/plain.img", "ubd1dm=/d/merged.img", "ubd2de=/d/enc.img", "ubd_key=stdin",
        "vm.cohost_selftest=/vmperf,--disk,/dev/ubda,/dev/ubdb,/dev/ubdc", "vm.cohost_selftest_poweroff"), s.cmdline());
    assertTrue(DiskCheck.step(new File("/d"), true).cmdline().contains("cohost=all"));
  }

  @Test public void aesInCpuinfo() {
    assertFalse(DiskCheck.noAes("processor\t: 0\nFeatures\t: fp asimd evtstrm aes pmull sha1\n"));
    assertFalse(DiskCheck.noAes("Features\t: fp aes\n"));
    assertTrue(DiskCheck.noAes("processor\t: 0\nFeatures\t: fp asimd aesx crc32\n"));
    assertFalse("看不懂的不下结论", DiskCheck.noAes("flags : sse aes\n"));
  }
}
