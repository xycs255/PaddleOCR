package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 同一个系统装成每一种刷机包，照 App 的顺序走一遍：先查，压缩着就解开再查，能导入，最后拿出来。
 * 结果都要一样：要挂的分区一个不少、一字不差，手机芯片那边的不留下。
 * version 是名字不认识、挂载表里写着要挂的（华为就有这种）；rescue 也不认识，没写要挂，说明白、不带上
 */
public class RomEveryPackageTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private final Map<String, byte[]> p = new TreeMap<>();
  private byte[] sup;
  private final byte[] junk = RomKit.text(5, 30000);
  private RomReport rep;
  private boolean staged;

  @Before public void parts() throws Exception {
    RomRulesTest t = new RomRulesTest();
    t.clean();
    t.sys.mkdir("version");
    t.vendor.put("etc/fstab.x", "system /system ext4 ro wait,logical,first_stage_mount\nproduct /product ext4 ro wait,logical,first_stage_mount\n"
        + "version /version ext4 ro wait,logical,first_stage_mount\n");
    t.parts.put("version", new RomKit.MemFs().put("etc/build.prop", "ro.comp.x=1\n"));
    t.parts.put("rescue", new RomKit.MemFs().put("a.txt", "x"));
    for (Map.Entry<String, RomFs> e : t.parts.entrySet()) p.put(e.getKey(), RomKit.pad(((RomKit.MemFs) e.getValue()).ext4(), 1 << 17));
    sup = RomKit.superImg("system_a", p.get("system"), "system_ext_a", p.get("system_ext"), "product_a", p.get("product"), "vendor_a", p.get("vendor"));
  }

  private List<RomInput> in(Object... kv) throws Exception {
    File d = tmp.newFolder();
    List<RomInput> l = new ArrayList<>();
    for (int i = 0; i < kv.length; i += 2) l.add(new RomInput((String) kv[i], new FileInputStream(RomKit.file(d, "f" + i, (byte[]) kv[i + 1])).getChannel()));
    return l;
  }

  private static void shut(List<RomInput> l) throws Exception {
    for (RomInput i : l) i.ch.close();
  }

  private void go(String what, Object... files) throws Exception {
    File dir = tmp.newFolder();
    List<RomInput> l = in(files), use = l;
    RomStage st = null;
    try {
      rep = new RomCheck().run(l, null, null);
      staged = false;
    } catch (RomException e) {
      assertEquals(what + "：" + e.getMessage(), RomException.Kind.UNPACK, e.kind);
      st = new RomStage(dir, 2, null, n -> { }, (w, d, a) -> { });
      use = new ArrayList<>();
      for (File f : st.run(l)) use.add(new RomInput(f.getName(), new FileInputStream(f).getChannel()));
      rep = new RomCheck().run(use, st, null);
      staged = true;
    }
    assertNull(what, rep.slot().why);
    assertEquals(what, "[product, system, system_ext, version]", new java.util.TreeSet<>(rep.slot().names()).toString());
    new RomUnpack(2, null).run(use, rep.slot(), dir, (w, d, a) -> { });
    String[] got = dir.list((d, n) -> n.endsWith(".img"));
    Arrays.sort(got);
    assertEquals(what, "[product.img, system.img, system_ext.img, version.img]", Arrays.toString(got));
    for (String n : rep.slot().names()) {
      byte[] b = Files.readAllBytes(new File(dir, n + ".img").toPath()), w = p.get(n);
      assertArrayEquals(what + " " + n, w, Arrays.copyOf(b, w.length));
      for (int i = w.length; i < b.length; i++) assertEquals(0, b[i]);
    }
    assertEquals(what, "vmrom 1", rep.slot().plan(true, false).split("\n")[0]);
    shut(l);
    if (st != null) shut(use);
    assertTrue(what, rep.toText().contains("rescue") || !String.join(" ", names(files)).contains("rescue"));
  }

  private static List<String> names(Object[] kv) {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < kv.length; i += 2) l.add((String) kv[i]);
    return l;
  }

  private byte[] sparse(String n) {
    byte[] b = n.equals("super") ? sup : p.get(n);
    return RomKit.sparse(b, 0, b.length / 4096);
  }

  @Test public void fullOta() throws Exception {
    RomKit.Pay y = new RomKit.Pay();
    for (String n : p.keySet()) y.part(n, p.get(n), "xz", "zero", "raw");
    byte[] pay = y.part("modem", junk, "raw").done(), zip = RomKit.zip(true, "META-INF/com/android/metadata", RomKit.b("pre-device=X\n"), "payload.bin", pay);
    go("完整 OTA", "a.zip", zip);
    assertTrue(!staged && rep.slot().names().contains("version"));
    go("payload.bin", "payload.bin", pay);
    go("套了一层的 OTA", "a.zip", RomKit.zip(false, "readme.txt", junk, "rom.zip", zip));
    assertTrue(staged);
  }

  @Test public void superBesideOtherImages() throws Exception {
    byte[] v = sparse("version"), r = p.get("rescue"), s = sparse("super");
    go("小米 tgz", "a.tgz", RomStageTest.gz(RomStageTest.tar("x/flash_all.sh", junk, "x/images/super.img", s, "x/images/version.img", v, "x/images/rescue.img", r)));
    go("压缩的 zip", "a.zip", RomKit.zip(false, "images/super.img", s, "images/version.img", v, "images/rescue.img", r));
    assertTrue(staged);
    go("没压缩的 zip", "a.zip", RomKit.zip(true, "images/super.img", sup, "images/version.img", v, "images/rescue.img", r));
    assertTrue(!staged);
    go("分成几份", "a.zip", RomKit.zip(false, "super.img.1", RomStageTest.chunk(sup, 1, 3), "super.img.0", RomStageTest.chunk(sup, 0, 3), "super.img.2", RomStageTest.chunk(sup, 2, 3), "version.img", v));
    go("7z", "a.7z", RomStageTest.seven(tmp.newFile(), "super.img", s, "version.img", v));
    go("几个文件", "super.img", s, "version.img", v, "boot.img", junk);
    go("zst", "a.zip", RomKit.zip(true, "super.img.zst", RomStageTest.zst(s), "version.img.zst", RomStageTest.zst(v)));
  }

  @Test public void onePartOneImage() throws Exception {
    List<Object> l = new ArrayList<>(Arrays.asList("android-info.txt", junk, "boot.img", junk));
    for (String n : p.keySet()) l.addAll(Arrays.asList(n + ".img", p.get(n)));
    byte[] in = RomKit.zip(false, l.toArray());
    go("一个分区一个镜像", "a.zip", in);
    go("Pixel 工厂包", "a.zip", RomKit.zip(true, "x/flash-all.sh", junk, "x/image-x.zip", in, "x/radio.img", junk));
  }

  @Test public void oldNewDat() throws Exception {
    List<Object> l = new ArrayList<>(Arrays.asList("boot.img", junk));
    for (String n : p.keySet()) {
      byte[][] d = RomStageTest.newDat(p.get(n));
      l.addAll(Arrays.asList(n + ".new.dat", d[0], n + ".transfer.list", d[1]));
    }
    go("new.dat", "a.zip", RomKit.zip(false, l.toArray()));
  }

  @Test public void samsung() throws Exception {
    byte[] ap = RomStageTest.md5(RomStageTest.tar("boot.img.lz4", RomStageTest.lz(junk), "super.img.lz4", RomStageTest.lz(sparse("super")))),
        csc = RomStageTest.md5(RomStageTest.tar("version.img.lz4", RomStageTest.lz(sparse("version")), "cache.img.lz4", RomStageTest.lz(junk)));
    go("三星 zip", "a.zip", RomKit.zip(false, "AP_X.tar.md5", ap, "BL_X.tar.md5", RomStageTest.md5(RomStageTest.tar("x", junk)), "CSC_X.tar.md5", csc, "HOME_CSC_X.tar.md5", csc));
    go("三星 AP 加 CSC", "AP_X.tar.md5", ap, "CSC_X.tar.md5", csc);
  }

  @Test public void huawei() throws Exception {
    byte[] u = RomStageTest.updateApp("SHA256RSA", junk, "SUPER", sparse("super"), "VERSION", sparse("version"), "RESCUE", p.get("rescue"), "BOOT", junk);
    go("UPDATE.APP", "UPDATE.APP", u);
    go("zip 里的 UPDATE.APP", "a.zip", RomKit.zip(false, "dload/UPDATE.APP", u));
  }
}
