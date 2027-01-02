package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.rom.RomException.Kind;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** ROM 检查：从一个真的文件走完全程 */
public class RomCheckTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private File ota;

  @Before
  public void pack() throws Exception {
    byte[] pay = new RomKit.Pay().part("system", RomKit.res("ext4.img.xz"), "xz", "bz", "zero", "raw")
        .part("my_product", RomKit.res("erofs-lz4-big.img.xz"), "xz").part("my_stock", new byte[8192], "zero").done();
    ota = RomKit.file(dir.getRoot(), "张三的手机-13800000000.zip",
        RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=PKX110\n"), "payload.bin", pay));
  }

  @Test
  public void wholeRun() throws Exception {
    final List<Integer> pct = new ArrayList<>();
    final List<String> what = new ArrayList<>();
    final Thread me = Thread.currentThread();
    RomReport r = new RomCheck().run(ota, (w, p) -> {
      assertEquals(me, Thread.currentThread());
      pct.add(p);
      what.add(w);
    });
    assertEquals(0, (int) pct.get(0));
    assertEquals(100, (int) pct.get(pct.size() - 1));
    for (int i = 1; i < pct.size(); i++) assertTrue(pct.get(i) >= pct.get(i - 1));
    assertTrue(what.contains("看 SELinux 策略"));

    assertEquals("ColorOS / OxygenOS / realme UI 15.0.1", r.system);
    assertEquals("PKX110", r.model);
    assertEquals("安卓 15（API 35）", r.android);
    assertEquals(35, r.sdk);
    assertEquals(3, r.parts.size());
    assertEquals("erofs", r.parts.get(0).fs);
    // 里面几乎什么都没有；my_stock 认不出文件系统。读不全的不能给绿
    assertEquals(RomReport.Result.UNKNOWN, r.result);
    assertEquals(RomReport.State.FIX, get(r, "init.critical").state);
    // 对不上的类型可能就声明在没读到的 my_stock 里
    assertEquals(RomReport.State.UNSURE, get(r, "sel.refs").state);
    assertEquals(Arrays.asList("my_stock：认不出是什么文件系统"), get(r, "sel.refs").evidence);
    assertEquals(RomReport.State.UNSURE, get(r, "sel.props").state);
    int n = 0;
    for (RomReport.Group g : RomReport.Group.values()) n += r.of(g).size();
    assertEquals(r.items.size(), n);
  }

  private static RomReport.Item get(RomReport r, String id) {
    for (RomReport.Item i : r.items) if (i.id.equals(id)) return i;
    throw new AssertionError(id);
  }

  @Test
  public void textForChatHasNoPersonalData() throws Exception {
    RomReport r = new RomCheck().run(ota, null);
    String t = r.toText();
    assertTrue(t, t.startsWith("==ROM 检查==\n结论：现在不能导入：") && t.contains("\n结果：没有结论。"));
    assertTrue(t.contains("能导入不等于一定能开机"));
    assertTrue(t.contains("[init.critical]"));
    assertFalse(t.contains("张三"));
    assertFalse(t.contains("138"));
    assertFalse(t.contains(dir.getRoot().getPath()));
    assertTrue(t.length() < 8100);
    for (String s : t.split("\n")) assertTrue(s, s.length() < 1200);
  }

  @Test
  public void noticesSayWhatTheyMust() {
    String all = RomReport.NOTICES.toString();
    for (String s : new String[] {"能导入不等于", "还在试验", "不要把这个包刷进真手机"}) assertTrue(s, all.contains(s));
    assertFalse("没逐个核实过的不写", all.contains("数据收集"));
  }

  @Test
  public void longResultsAreCut() {
    List<RomReport.Item> l = new ArrayList<>();
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 500; i++) many.add("/system/a/very/long/path/that/goes/on/" + i + new String(new char[200]).replace('\0', 'x'));
    for (int i = 0; i < 40; i++) l.add(new RomReport.Item("a" + i, RomReport.Group.BOOT, "标题", RomReport.State.FIX, "说明", many));
    String t = new RomReport(RomReport.Result.YELLOW, "h", "", "", "安卓 15", 35, "f", 0, new ArrayList<>(), l, 0).toText();
    assertTrue("" + t.length(), t.length() < 8100);
    assertTrue(t.contains("等 500 个"));
    assertTrue(t.endsWith("（太长，后面的省略了）\n"));
  }

  @Test(timeout = 20000)
  public void cancelFromProgressAndFromAnotherThread() throws Exception {
    final RomCheck c = new RomCheck();
    try {
      c.run(ota, (w, p) -> {
        if (p >= 8) c.cancel();
      });
      fail();
    } catch (RomException e) {
      assertEquals(Kind.CANCELLED, e.kind);
    }
    final RomCheck d = new RomCheck();
    Thread t = new Thread(d::cancel);
    t.start();
    t.join();
    try {
      d.run(ota, null);
      fail();
    } catch (RomException e) {
      assertEquals(Kind.CANCELLED, e.kind);
    }
  }

  @Test
  public void timeLimit() throws Exception {
    try {
      new RomCheck(RomCheck.CACHE, 0).run(ota, null);
      fail();
    } catch (RomException e) {
      assertEquals(Kind.TIMEOUT, e.kind);
    }
  }

  /** 缓存给得很小也要查得完，结果一样；用掉的不超过上限（一次最多多放一块） */
  @Test
  public void memoryBound() throws Exception {
    RomCheck big = new RomCheck(), small = new RomCheck(200 << 10, RomCheck.LIMIT_MS);
    String a = big.run(ota, null).toText(), b = small.run(ota, null).toText();
    assertEquals(a, b);
    assertTrue("" + small.cache.peak(), small.cache.peak() <= 200 << 10);
    assertTrue(small.cache.peak() > 100 << 10);
    assertTrue(big.cache.peak() <= RomCheck.CACHE);
  }

  /** 文件原样不动，通道的位置不动、也不替别人关 */
  @Test
  public void channelIsOnlyRead() throws Exception {
    long at = ota.lastModified(), size = ota.length();
    try (FileInputStream in = new FileInputStream(ota)) {
      in.getChannel().position(7);
      new RomCheck().run(in.getChannel(), null, null);
      assertTrue(in.getChannel().isOpen());
      assertEquals(7, in.getChannel().position());
    }
    assertEquals(at, ota.lastModified());
    assertEquals(size, ota.length());
    assertEquals(1, dir.getRoot().list().length);
  }

  @Test
  public void refusals() throws Exception {
    File empty = RomKit.file(dir.getRoot(), "e.zip", new byte[0]);
    kind(Kind.NOT_SEEKABLE, empty);
    kind(Kind.NOT_SEEKABLE, new File(dir.getRoot(), "none"));
    kind(Kind.NOT_ROM, RomKit.file(dir.getRoot(), "a.txt", RomKit.text(1, 100)));
    kind(Kind.NOT_ROM, RomKit.file(dir.getRoot(), "vendor.img", RomKit.superImg("vendor_a", RomKit.res("erofs.img.xz"))));
    FileInputStream in = new FileInputStream(ota);
    in.close();
    try {
      new RomCheck().run(in.getChannel(), "", null);
      fail();
    } catch (RomException e) {
      assertEquals(Kind.NOT_SEEKABLE, e.kind);
    }
  }

  private static void kind(Kind k, File f) {
    try {
      new RomCheck().run(f, null);
      fail(f.getName());
    } catch (RomException e) {
      assertEquals(f.getName(), k, e.kind);
      assertTrue(e.getMessage(), e.getMessage().length() < 80 && !e.getMessage().contains("Exception"));
    }
  }

  /** 整个包随便改坏：要么给结果，要么抛 RomException */
  @Test(timeout = 240000)
  public void brokenFilesNeverCrash() throws Exception {
    byte[] sup = RomKit.superImg("system_a", RomKit.res("ext4.img.xz"));
    Random r = new Random(11);
    int ok = 0, bad = 0;
    for (int i = 0; i < 150; i++) {
      byte[] b = sup.clone();
      for (int k = 0; k <= i % 8; k++) {
        int p = r.nextInt(b.length);
        for (int t = 0; t < 40 && b[p] == 0; t++) p = r.nextInt(b.length);
        b[p] = (byte) r.nextInt();
      }
      File f = RomKit.file(dir.getRoot(), "b", i % 9 == 0 ? Arrays.copyOf(b, r.nextInt(b.length)) : b);
      try {
        new RomCheck().run(f, null).toText();
        ok++;
      } catch (RomException e) {
        assertTrue(e.kind.toString(), e.kind != Kind.TIMEOUT && e.kind != Kind.CANCELLED);
        bad++;
      }
    }
    assertTrue(ok + " " + bad, ok > 20 && bad > 5);
  }
}
