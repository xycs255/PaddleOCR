package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.rom.RomException.Kind;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.Test;

/** ROM 检查：故意做坏的包。要么很快查完，要么取消、超时马上停得下来；占的内存都有上限 */
public class RomHostileTest {
  private static String many(String s, int n) {
    StringBuilder b = new StringBuilder(s.length() * n);
    for (int i = 0; i < n; i++) b.append(s);
    return b.toString();
  }

  private static byte[] many(byte[] u, int n) {
    byte[] b = new byte[u.length * n];
    for (int i = 0; i < n; i++) System.arraycopy(u, 0, b, i * u.length, u.length);
    return b;
  }

  /** 用正则时，这几种 4 MB 的文字要走几个小时 */
  @Test(timeout = 20000)
  public void longRunsInVintf() throws Exception {
    int n = 4000000;
    for (String s : new String[] {"<" + many("a", n), "<manifest " + many("a", n) + ">", "<manifest " + many("a ", n / 2) + ">", "<hal " + many("a='", n / 3) + ">",
        many("<", n), many("<a", n / 2), "<hal format" + many(" ", n) + ">", many("<!--", n / 4), "<name" + many("<name>", n / 6)}) {
      assertNotNull(RomText.vintf(s, RomKit.guard()));
    }
    try {  // 很多小标签：超时停得下来
      RomText.vintf(many("<a>", n / 3), new Guard(0));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.TIMEOUT, e.kind);
    }
  }

  @Test(timeout = 20000)
  public void longNamesInZip() throws Exception {
    Object[] kv = new Object[200];
    for (int i = 0; i < kv.length; i += 2) {
      kv[i] = i + many("_ota", 16000);
      kv[i + 1] = new byte[0];
    }
    RomKit.refuse(Kind.NOT_ROM, RomKit.zip(true, kv), "a.zip");
    // 目录太大的不去记
    kv = new Object[300];
    for (int i = 0; i < kv.length; i += 2) {
      kv[i] = i + many("x", 65000);
      kv[i + 1] = new byte[0];
    }
    RomKit.refuse(Kind.TOO_BIG, RomKit.zip(true, kv), "a.zip");
  }

  private static byte[] payload(byte[] data, byte[]... manifest) {
    byte[] m = RomKit.cat(manifest);
    ByteBuffer h = ByteBuffer.allocate(24);
    h.put(RomKit.b("CrAU")).putLong(2).putLong(m.length).putInt(0);
    return RomKit.cat(h.array(), m, data);
  }

  /** 一段合法的 xz 里塞几十万个空块，每块都要一份新字典：全解完要半个多小时。时间一到就停 */
  @Test(timeout = 20000)
  public void endlessEmptyBlocksInXz() throws Exception {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    new org.tukaani.xz.XZOutputStream(o, new org.tukaani.xz.LZMA2Options(0), org.tukaani.xz.XZ.CHECK_NONE).close();
    byte[] block = new byte[16];
    block[0] = 2;
    block[2] = 0x21;
    block[3] = 1;
    block[4] = 24;  // 16 MB 的字典
    CRC32 c = new CRC32();
    c.update(block, 0, 8);
    for (int i = 0; i < 4; i++) block[8 + i] = (byte) (c.getValue() >>> 8 * i);
    byte[] z = RomKit.cat(Arrays.copyOf(o.toByteArray(), 12), many(block, (4 * RomKit.MB) / 16));
    byte[] op = RomKit.msg(8, RomKit.num(1, 8), RomKit.num(2, 0), RomKit.num(3, z.length), RomKit.msg(6, RomKit.num(1, 0), RomKit.num(2, 4096)));
    byte[] pay = payload(z, RomKit.num(3, 4096), RomKit.msg(13, RomKit.msg(1, RomKit.b("system")), RomKit.msg(7, RomKit.num(1, 1 << 24)), op));
    long t = System.nanoTime();
    try {
      RomPackage.open(Src.of(pay), "", new Cache(RomKit.MB), new Guard(500));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.TIMEOUT, e.kind);
    }
    assertTrue((System.nanoTime() - t) / 1000000 + " 毫秒", System.nanoTime() - t < 10_000_000_000L);
  }

  /** 给解压器喂数据的那层：取消以后很快就停，读出来的和原来一样 */
  @Test
  public void watchedInputStops() throws Exception {
    byte[] d = RomKit.text(4, 5000);
    assertTrue(Arrays.equals(d, RomKit.all(RomKit.guard().watch(d))));
    Guard g = RomKit.guard();
    java.io.InputStream in = g.watch(d);
    g.cancel();
    try {
      for (int i = 0; i < 100; i++) in.read();
      fail();
    } catch (RomException e) {
      assertEquals(Kind.CANCELLED, e.kind);
    }
  }

  /** 先写输出多大、后写压缩方法：大小的上限一样要管用，而且在解之前就拒绝 */
  @Test
  public void fieldOrderDoesNotMatter() throws Exception {
    for (long mb : new long[] {17, 400, 3000}) {
      byte[] op = RomKit.msg(8, RomKit.num(1, 6), RomKit.msg(6, RomKit.num(1, 0), RomKit.num(2, mb << 8)), RomKit.num(1, 0), RomKit.num(2, 0), RomKit.num(3, 4096));
      byte[] p = payload(new byte[4096], RomKit.num(3, 4096), RomKit.msg(13, RomKit.msg(1, RomKit.b("system")), RomKit.msg(7, RomKit.num(1, 1 << 30)), op));
      RomKit.refuse(Kind.TOO_BIG, p, "");
    }
    // 反过来：先当成普通的，最后说是全零，可以很大
    byte[] op = RomKit.msg(8, RomKit.num(1, 0), RomKit.msg(6, RomKit.num(1, 0), RomKit.num(2, 400 << 8)), RomKit.num(1, 6));
    PayloadBin b = new PayloadBin(Src.of(payload(new byte[1], RomKit.num(3, 4096), RomKit.msg(13, RomKit.msg(1, RomKit.b("x")), op))), new Cache(RomKit.MB), RomKit.guard());
    assertTrue(Arrays.equals(new byte[9], b.parts.get(0).bytes((400L << 20) - 9, 9)));
  }

  @Test(timeout = 20000)
  public void tooManyPartitionsInPayload() throws Exception {
    assertTrue(RomKit.refuse(Kind.BROKEN, payload(new byte[1], many(RomKit.msg(13), 3000000)), "").getMessage().contains("分区太多"));
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    for (int i = 0; i < 100000; i++) o.write(RomKit.msg(3, RomKit.b("p" + i)));
    assertTrue(RomKit.refuse(Kind.BROKEN, payload(new byte[1], RomKit.msg(15, RomKit.msg(1, o.toByteArray()))), "").getMessage().contains("分区太多"));
  }

  /** 每个分区都指着同样的几万段 */
  private static byte[] shared(int parts, int extents) {
    ByteBuffer d = RomKit.le(16384 + parts * 52 + extents * 24);
    d.putInt(4096, SuperImg.GEOMETRY).putInt(4096 + 40, 8 << 20);
    d.putInt(12288, 0x414c5030).putInt(12288 + 8, 256).putInt(12288 + 44, parts * 52 + extents * 24);
    d.putInt(12288 + 80, 0).putInt(12288 + 84, parts).putInt(12288 + 88, 52).putInt(12288 + 92, parts * 52).putInt(12288 + 96, extents).putInt(12288 + 100, 24);
    d.position(12288 + 256);
    for (int i = 0; i < parts; i++) d.put(Arrays.copyOf(RomKit.b("p" + i), 36)).putInt(1).putInt(0).putInt(extents).putInt(0);
    for (int i = 0; i < extents; i++) d.putLong(8).putInt(1).putLong(0).putInt(0);
    return d.array();
  }

  @Test(timeout = 20000)
  public void sharedExtentsInSuper() throws Exception {
    RomKit.refuse(Kind.BROKEN, shared(60000, 60000), "");
    RomKit.refuse(Kind.TOO_BIG, shared(256, 60000), "");
    try {
      SuperImg.parts(Src.of(shared(4, 60000)), new Guard(0));
      fail();
    } catch (RomException e) {
      assertEquals(Kind.TIMEOUT, e.kind);
    }
    assertEquals(4, SuperImg.parts(Src.of(shared(4, 60000)), RomKit.guard()).size());
  }

  /** 几万节的名字都指着同一串 1 MB 的字 */
  @Test(timeout = 20000)
  public void sectionNamesInElf() throws Exception {
    for (int n : new int[] {4000, 60000}) {
      ByteBuffer b = RomKit.le(64 + n * 64 + RomKit.MB);
      b.putInt(0x464c457f).put((byte) 2).put((byte) 1).putShort(18, (short) 247).putLong(40, 64).putShort(58, (short) 64).putShort(60, (short) n).putShort(62, (short) 1);
      b.putLong(64 + 64 + 24, 64 + n * 64).putLong(64 + 64 + 32, RomKit.MB);
      Arrays.fill(b.array(), 64 + n * 64, b.capacity(), (byte) 'a');
      if (n == 4000) {
        Elf e = new Elf(Src.of(b.array()), false, true);
        assertEquals(n - 1, e.sections.size());
        for (String s : e.sections) assertEquals(256, s.length());
      } else {
        try {
          new Elf(Src.of(b.array()), false, true);
          fail();
        } catch (RomException e) {
          assertEquals(Kind.BROKEN, e.kind);
        }
      }
    }
  }

  /** 一个库坏了，只有要看库的那几条是「不确定」，别的照样查完 */
  @Test
  public void oneBadLibraryDoesNotStopTheCheck() throws Exception {
    RomRulesTest t = new RomRulesTest();
    t.clean();
    ByteBuffer b = ByteBuffer.wrap(RomKit.elf(183, "")).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putShort(54, (short) -1).putShort(56, (short) -1);
    t.sys.put("system/bin/vold", b.array());
    RomFacts f = new RomFacts(RomPackage.of(t.parts, RomKit.guard()), RomKit.guard(), (w, p) -> { });
    f.gather();
    assertEquals("[libs]", f.trouble.keySet().toString());
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    assertEquals(RomReport.Result.UNKNOWN, RomRules.result(l, RomRules.TABLE));
    List<String> n = new ArrayList<>();
    for (RomReport.Item i : l) if (i.unread) n.add(i.id);
    assertEquals("[pkg.abi, sf.libs, core.libs, sf.hals]", n.toString());
  }

  /** 目录清单加起来有上限：不会一个目录占几十 MB，留着六个 */
  @Test
  public void directoryListsAreBounded() throws Exception {
    Cache c = new Cache(RomKit.MB);
    RomKit.MemFs fs = new RomKit.MemFs();
    for (int d = 0; d < 12; d++) for (int i = 0; i < 6000; i++) fs.put("d" + d + "/" + many("n", 100) + i, new byte[0]);
    fs.keep = c.keep;
    RomTree t = new RomTree(RomKit.guard());
    t.mount("/", fs);
    for (int k = 0; k < 2; k++) for (int d = 0; d < 12; d++) {
      assertEquals(6000, t.list("/d" + d).size());
      assertTrue("" + c.keep.used(), c.keep.used() <= Cache.KEEP);
    }
    assertTrue("" + c.keep.used(), c.keep.used() > Cache.KEEP / 2);
  }

  @Test
  public void keepForgetsTheOldest() {
    Cache.Keep k = new Cache.Keep(100);
    Object a = new Object(), b = new Object();
    k.put(a, 1, "x", 40);
    k.put(b, 1, "y", 40);
    assertEquals("x", k.get(a, 1));
    k.put(a, 2, "z", 40);
    assertNull(k.get(b, 1));
    assertEquals("x", k.get(a, 1));
    k.put(a, 1, "w", 10);
    assertEquals(50, k.used());
    k.put(b, 2, "big", 101);
    assertNull(k.get(b, 2));
    // 很小的块也要算上记账的份
    Cache c = new Cache(10000);
    for (int i = 0; i < 1000; i++) c.put(a, i, new byte[1]);
    int n = 0;
    for (int i = 0; i < 1000; i++) if (c.get(a, i) != null) n++;
    assertTrue("" + n, n > 20 && n < 100);
  }

  /** 名字的前半段放在另一张表里的扩展属性：说读不了，不说没有 */
  @Test
  public void longXattrPrefixIsNotEmpty() throws Exception {
    byte[] img = new byte[3 * 4096];
    ByteBuffer b = ByteBuffer.wrap(img).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putInt(1024, ErofsFs.MAGIC).put(1024 + 12, (byte) 12).putInt(1024 + 40, 1).putInt(1024 + 80, 0x41);
    // 0 号是根目录，后面跟着一条扩展属性：前缀 0x80，名字「inux」，值「u」
    b.putShort(4096 + 2, (short) 4).putShort(4096 + 4, (short) (RomFs.DIR | 0755));
    int e = 4096 + 32 + 12;
    b.put(e, (byte) 4).put(e + 1, (byte) 0x80).putShort(e + 2, (short) 1).put(e + 8, (byte) 'u');
    System.arraycopy("inux".getBytes(StandardCharsets.US_ASCII), 0, img, e + 4, 4);
    RomFs f = RomFs.open(Src.of(img), new Cache(RomKit.MB), RomKit.guard());
    try {
      f.label(f.node(0));
      fail();
    } catch (RomException x) {
      assertEquals(Kind.UNSUPPORTED, x.kind);
    }
    b.put(e + 1, (byte) 1);  // 普通的别的属性：就是没有标签
    f = RomFs.open(Src.of(img), new Cache(RomKit.MB), RomKit.guard());
    assertEquals("", f.label(f.node(0)));
  }

  /** import 绕圈、一行几 MB 的脚本 */
  @Test(timeout = 20000)
  public void oddScripts() throws Exception {
    RomRulesTest t = new RomRulesTest();
    t.clean();
    t.ext.put("etc/init/a.rc", "import /system_ext/etc/init\nimport /system_ext/etc/init/a.rc\nservice " + many("s", 2000000) + " /x\n  critical\non a\n  wait " + many("w", 1000000)
        + "\n  write /proc/" + many("p", 900000) + " 1\n");
    RomFacts f = new RomFacts(RomPackage.of(t.parts, RomKit.guard()), RomKit.guard(), (w, p) -> { });
    f.gather();
    List<RomReport.Item> l = RomRules.run(f, RomRules.TABLE);
    for (RomReport.Item i : l) for (String e : i.evidence) assertTrue(i.id + " " + e.length(), e.length() < 700);
    List<String> n = new ArrayList<>();
    for (RomReport.Item i : l) if (i.state == RomReport.State.FIX) n.add(i.id);
    assertEquals("[init.critical]", n.toString());
  }
}
