package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 厂商自己读波形文件的触感：从系统、日志里找名字，写进清单。里面的 dex 是编的，只有字符串表那一段像 */
public class HapFilesTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** 字符串表：长度、内容、0 */
  private static byte[] dex(String... l) {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    b.writeBytes("dex\n039\0".getBytes(StandardCharsets.US_ASCII));
    b.writeBytes(new byte[70001]);  // 字符串落在一块的中间，也跨过块的边
    for (String s : l) {
      b.write(s.length());
      b.writeBytes(s.getBytes(StandardCharsets.UTF_8));
      b.write(0);
    }
    b.writeBytes(new byte[] {3, 'a', '_', 'b', 7});
    return b.toByteArray();
  }

  private static Map<String, RomFs> sys(byte[] framework, byte[] services) {
    Map<String, RomFs> m = new HashMap<>();
    m.put("system", new RomKit.MemFs().put("system/framework/framework.jar", framework).put("system/framework/services.jar", services));
    return m;
  }

  private HapFiles find(Map<String, RomFs> m, File... logs) {
    return HapFiles.find(tmp.getRoot(), m, Arrays.asList(logs), RomKit.guard());
  }

  private static final String LONG = "/vendor/etc/awa/A_very_long_name_for_this_one_1.he";

  @Test
  public void findsNamesInStoredAndCompressedJars() throws Exception {
    assertTrue(LONG.length() > 45);
    byte[] fw = dex("/vendor/etc/awa/", "11_long_press.he", "B_toggle", "ab_not", "BC_not", LONG, "x/y.he", "the", ".he", "F_x");
    for (boolean stored : new boolean[] {true, false}) {
      File f = new File(tmp.getRoot(), HapFiles.FILE);
      f.delete();
      HapFiles h = find(sys(RomKit.zip(stored, "a.xml", RomKit.b("C_in_xml"), "classes.dex", dex("nothing"), "classes2.dex", fw), RomKit.zip(stored, "classes.dex", dex("9_slide"))));
      assertTrue(h.any() && h.whole);
      assertEquals("hapfiles /vendor/etc/awa .he 10_back,11_long_press,9_slide,A_simple_password,A_very_long_name_for_this_one_1,B_toggle,D_click,y", h.line());
      // 记下来的读回来一样
      HapFiles r = HapFiles.read(tmp.getRoot());
      assertNotNull(r);
      assertEquals(h.line(), r.line());
      assertTrue(r.whole);
    }
  }

  @Test
  public void otherJarsAndSystemUi() throws Exception {
    byte[] none = RomKit.zip(false, "classes.dex", dex("C_plain", "z.he"));
    Map<String, RomFs> m = new HashMap<>();
    m.put("system", new RomKit.MemFs().put("system/framework/framework.jar", none).put("system/framework/maker.jar", RomKit.zip(true, "classes.dex", dex("/vendor/etc/awa/")))
        .put("system/app/Calc/Calc.apk", RomKit.zip(false, "classes.dex", dex("E_calc"))));
    m.put("system_ext", new RomKit.MemFs().put("framework/e.jar", RomKit.zip(false, "classes.dex", dex("5_ext"))).put("framework/bad.jar", RomKit.b("PK no zip"))
        .put("priv-app/MzSystemUI/MzSystemUI.apk", RomKit.zip(false, "classes.dex", dex("6_lock"))));
    assertEquals("hapfiles /vendor/etc/awa .he 10_back,5_ext,6_lock,A_simple_password,C_plain,D_click,z", find(m).line());
  }

  @Test
  public void otherMakersGetNothing() throws Exception {
    HapFiles h = find(sys(RomKit.zip(false, "classes.dex", dex("C_plain", "z.he", "vendor/etc/awards")), RomKit.zip(false)));
    assertFalse(h.any());
    assertNull(h.line());
    assertTrue("找过了，下次不用再找", HapFiles.read(tmp.getRoot()).whole);
    // 找漏了的：系统日志里说出来了，下次开机就有
    assertTrue(HapFiles.learned(tmp.getRoot(), "\n/vendor/etc/other/a.he\n").isEmpty());
    assertFalse(HapFiles.read(tmp.getRoot()).any());
    assertEquals(Arrays.asList("7_x"), HapFiles.learned(tmp.getRoot(), "/vendor/etc/awa/10_back.he\n/vendor/etc/awa/7_x.he\n"));
    assertEquals("hapfiles /vendor/etc/awa .he 10_back,7_x,A_simple_password,D_click", HapFiles.read(tmp.getRoot()).line());
  }

  /** 导入时没认出是哪一家、后来从日志里认出来的：下次开机从头补找，哪怕那时的日志里已经没有它了 */
  @Test
  public void foundOutLaterIsSearchedAgain() throws Exception {
    Map<String, RomFs> m = sys(RomKit.zip(false, "classes.dex", dex("C_plain", "z.he")), RomKit.zip(false));
    ((RomKit.MemFs) m.get("system")).put("system/priv-app/SystemUI/SystemUI.apk", RomKit.zip(false, "classes.dex", dex("6_lock")));
    assertFalse(find(m).any());
    assertTrue(HapFiles.read(tmp.getRoot()).whole);
    HapFiles.learned(tmp.getRoot(), "/vendor/etc/awa/7_x.he\n");
    assertFalse("还要补找", HapFiles.read(tmp.getRoot()).whole);
    assertEquals("hapfiles /vendor/etc/awa .he 10_back,6_lock,7_x,A_simple_password,C_plain,D_click,z", find(m).line());
    assertTrue(HapFiles.read(tmp.getRoot()).whole);
    // 已经找完的，再学到新的不用重来
    HapFiles.learned(tmp.getRoot(), "/vendor/etc/awa/8_x.he\n");
    assertTrue(HapFiles.read(tmp.getRoot()).whole);
  }

  /** 「试震动」只打开自己的那个名字，不碰系统会用的 */
  @Test
  public void tryOpensOnlyOurOwnName() throws Exception {
    File awa = tmp.newFolder("vendor", "etc", "awa");
    assertTrue(new File(awa, "10_back.he").mkdir());
    for (int rc : new int[] {3, 0}) {
      Process q = new ProcessBuilder("/bin/sh", "-c", HapFiles.tryScript().replace("/vendor/etc/awa", awa.getPath())).start();
      assertEquals(rc, q.waitFor());
      assertTrue(new File(awa, "vm_try.he").mkdir() || rc == 0);
    }
    assertFalse(HapFiles.tryScript().contains("10_back"));
  }

  @Test
  public void oldLogsTellToo() throws Exception {
    File log = tmp.newFile("boot.txt");
    Files.write(log.toPath(), ("W RealityTapManager: Failed to play HE file. File not found: /vendor/etc/awa/10_back.he\n"
        + "W x: java.io.FileNotFoundException: /vendor/etc/awa/12_new.he: open failed: ENOENT (No such file or directory)\n"
        + "W x: /vendor/etc/awa/../../bad.he /vendor/etc/awa/ok-1.2.he.tmp /vendor/etc/awa/.he /vendor/etc/awa/a;b.he\n").getBytes(StandardCharsets.UTF_8));
    // 框架里没找到：日志说了就算
    HapFiles h = find(new HashMap<>(), log, new File(tmp.getRoot(), "none"));
    assertEquals("hapfiles /vendor/etc/awa .he 10_back,12_new,A_simple_password,D_click,ok-1.2", h.line());
    // 以前记下的，再找一遍也不丢
    assertEquals(Arrays.asList("13_more"), HapFiles.learned(tmp.getRoot(), "/vendor/etc/awa/10_back.he\n/vendor/etc/awa/13_more.he\n/vendor/etc/awa/bad name.he\n/vendor/etc/awa/..he"));
    assertTrue(HapFiles.learned(tmp.getRoot(), "/vendor/etc/awa/13_more.he").isEmpty());
    assertTrue(find(new HashMap<>()).line().contains(",13_more,"));
  }

  @Test
  public void timeoutIsFinishedNextTime() throws Exception {
    Map<String, RomFs> m = sys(RomKit.zip(false, "classes.dex", dex("/vendor/etc/awa/")), RomKit.zip(false));
    File log = tmp.newFile("boot.txt");
    Files.write(log.toPath(), "/vendor/etc/awa/3_log.he\n".getBytes(StandardCharsets.UTF_8));
    HapFiles h = HapFiles.find(tmp.getRoot(), m, Collections.singletonList(log), new Guard(-1));
    assertTrue("日志里有的先用上", h.line().contains("3_log"));
    assertTrue(new File(tmp.getRoot(), HapFiles.FILE).delete());
    h = HapFiles.find(tmp.getRoot(), m, Collections.emptyList(), new Guard(-1));
    assertFalse(h.whole);
    assertFalse(HapFiles.read(tmp.getRoot()).whole);
    assertTrue(find(m).any());
  }

  @Test
  public void theLineGoesLastInAStandardPlanOnly() {
    String std = "vmrom 1\nlayout standard\nprop a=1\nend\n", line = "hapfiles /vendor/etc/awa .he a";
    assertEquals("vmrom 1\nlayout standard\nprop a=1\n" + line + "\nend\n", HapFiles.into(std, line));
    assertEquals(std, HapFiles.into(std, null));
    String oplus = "vmrom 1\ndisk my_a /mnt/vendor/my_a\nend\n";
    assertEquals(oplus, HapFiles.into(oplus, line));
    StringBuilder b = new StringBuilder("vmrom 1\nlayout standard\n");
    for (int i = 0; i < 252; i++) b.append("#\n");
    assertEquals(256, HapFiles.into(b + "end\n", line).split("\n").length);
    b.append("#\n");
    assertEquals("再多一行就超了：不放", b + "end\n", HapFiles.into(b + "end\n", line));
  }

  @Test
  public void neverTooManyNames() throws Exception {
    String[] l = new String[1000];
    for (int i = 0; i < l.length; i++) l[i] = "n" + i + "_abcdefghijklmnopqrstuvwxyz.he";
    byte[] more = dex(l);
    HapFiles h = find(sys(RomKit.zip(false, "classes.dex", dex("/vendor/etc/awa/")), RomKit.zip(false, "classes.dex", more)));
    assertEquals(HapFiles.MAX, h.size());
    assertTrue(h.line().length() < 28000 && h.line().contains("10_back"));
    assertEquals(h.line(), HapFiles.read(tmp.getRoot()).line());
  }

  @Test
  public void damagedRecordsAreSearchedAgain() throws Exception {
    File f = new File(tmp.getRoot(), HapFiles.FILE);
    assertNull(HapFiles.read(tmp.getRoot()));
    for (String s : new String[] {"", "x", "vmhap 0 whole\n-\n", "vmhap 1 whole\n", "vmhap 1 whole\n/vendor/etc/other\na\n"}) {
      Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
      assertNull(s, HapFiles.read(tmp.getRoot()));
    }
    Files.write(f.toPath(), "vmhap 1 part\n/vendor/etc/awa\nok\nnot ok\na,b\n".getBytes(StandardCharsets.UTF_8));
    assertEquals("hapfiles /vendor/etc/awa .he 10_back,A_simple_password,D_click,ok", HapFiles.read(tmp.getRoot()).line());
  }

  /** 学新名字的脚本真的跑一遍：logcat、那个目录都是假的 */
  @Test
  public void scriptMakesTheMissingOnes() throws Exception {
    File bin = tmp.newFolder("bin"), awa = tmp.newFolder("vendor", "etc", "awa"), lc = new File(bin, "logcat");
    assertTrue(new File(awa, "10_back.he").mkdir());
    Files.write(lc.toPath(), ("#!/bin/sh\ncat <<'X'\nFile not found: " + awa + "/10_back.he\n" + awa + "/7_new.he: open failed\n" + awa + "/7_new.he: open failed\n" + awa + "/bad\nX\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(lc.setExecutable(true));
    ProcessBuilder p = new ProcessBuilder("/bin/sh", "-c", HapFiles.script().replace("/vendor/etc/awa", awa.getPath())).redirectErrorStream(true);
    p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process q = p.start();
    String out = new String(q.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(awa + "/10_back.he\n" + awa + "/7_new.he\n", out);
    assertTrue(new File(awa, "7_new.he").isDirectory());
    assertEquals(2, awa.list().length);
  }

  /** 真的系统（环境变量 VM_HAP_SYSTEM 指着一个放着 system.img、system_ext.img 的目录）：原版里没有这种东西，顺便看要多久 */
  @Test
  public void realSystem() throws Exception {
    String d = System.getenv("VM_HAP_SYSTEM");
    Assume.assumeTrue(d != null);
    Map<String, File> m = new HashMap<>();
    for (String n : new String[] {"system", "system_ext"}) if (new File(d, n + ".img").exists()) m.put(n, new File(d, n + ".img"));
    long t = System.nanoTime();
    HapFiles h = HapFiles.find(tmp.getRoot(), m, Collections.emptyList(), 60_000);
    System.out.println("HAPFILES " + d + " any=" + h.any() + " whole=" + h.whole + " ms=" + (System.nanoTime() - t) / 1000000);
    assertTrue(!h.any() && h.whole);
    // 假装日志里见过它：看看一套不相干的系统里，长得像名字的有多少
    File log = tmp.newFile("boot.txt");
    Files.write(log.toPath(), "/vendor/etc/awa/10_back.he\n".getBytes(StandardCharsets.UTF_8));
    t = System.nanoTime();
    h = HapFiles.find(tmp.getRoot(), m, Collections.singletonList(log), 60_000);
    System.out.println("HAPFILES guessed ms=" + (System.nanoTime() - t) / 1000000 + " " + h.line());
    assertTrue(h.size() < 60);
  }
}
