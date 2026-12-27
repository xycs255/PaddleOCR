package com.xycs.vmbench.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 「系统文件直接映射」的仓库：挑、写、核对、出错时一点不留。小镜像是 resources/rom/make-direct.py 做的 */
public class DirectStoreTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private File dir, system, vendor;
  private List<DirectBuild.Disk> disks;
  private DirectBuild last;

  @Before
  public void setUp() throws Exception {
    dir = tmp.newFolder("sys");
    system = RomKit.file(tmp.getRoot(), "system.img", RomKit.res("direct-system.img.xz"));
    vendor = RomKit.file(tmp.getRoot(), "vendor.img", RomKit.res("direct-vendor.img.xz"));
    disks = new ArrayList<>(Arrays.asList(new DirectBuild.Disk("system", system), new DirectBuild.Disk("vendor", vendor)));
  }

  private DirectStore build(long limit, DirectBuild.Space space, DirectBuild.Progress p) throws IOException {
    last = new DirectBuild(disks, dir, limit, 3, 60_000, null);
    return last.build(space, p);
  }

  private DirectStore build() throws IOException {
    return build(DirectBuild.LIMIT, null, null);
  }

  private static String ls(File d) {
    String[] l = d.list();
    Arrays.sort(l);
    return String.join(" ", l);
  }

  private byte[] at(long pos, int len) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(new File(dir, DirectStore.FILE), "r")) {
      byte[] b = new byte[len];
      r.seek(pos);
      r.readFully(b);
      return b;
    }
  }

  private void flip(File f, long pos) throws IOException {
    f.setWritable(true);
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.seek(pos);
      int v = r.read();
      r.seek(pos);
      r.write(v ^ 1);
    }
  }

  private static byte[] frame() {
    byte[] one = RomKit.text(6, 40000), all = new byte[1300000];
    for (int i = 0; i < all.length; i++) all[i] = one[i % one.length];
    return all;
  }

  @Test
  public void everyByteIsTheSame() throws Exception {
    long[] seen = {0, 0};
    DirectStore s = build(DirectBuild.LIMIT, n -> {
      assertEquals("开始写之前就说准要多大", 0, new File(dir, DirectStore.TMP).length());
      seen[1] = n;
      return true;
    }, (d, a) -> {
      synchronized (seen) {
        assertTrue(d <= a);
        seen[0] = Math.max(seen[0], d * 100 / a);
      }
    });
    assertEquals(100, seen[0]);
    assertEquals(seen[1], s.bytes());
    assertEquals(s.bytes(), new File(dir, DirectStore.FILE).length());
    assertEquals("direct.bin direct.txt", ls(dir));
    assertFalse("不给写", Files.getPosixFilePermissions(new File(dir, DirectStore.FILE).toPath()).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));

    Map<String, byte[]> want = new HashMap<>();
    want.put("0 system/lib64/libwhole.so", RomKit.text(1, 8192));
    want.put("0 system/lib64/libtail.so", RomKit.text(2, 70001));
    want.put("0 system/lib64/libtwin.so", RomKit.text(2, 70001));
    want.put("0 system/lib64/libsize.so", RomKit.text(3, 70001));
    want.put("0 system/lib64/libzero.so", new byte[20000]);
    want.put("0 system/framework/framework.jar", frame());
    want.put("0 system/framework/arm64/boot.oat", RomKit.text(7, 300000));
    want.put("0 system/app/Game/Game.apk", RomKit.text(8, 60000));
    want.put("1 lib64/bionic/libc.so", RomKit.text(21, 90000));
    want.put("1 bin/linker64", RomKit.text(22, 40960));
    want.put("2 lib64/libart.so", RomKit.text(31, 200000));
    want.put("2 javalib/core-oj.jar", RomKit.text(32, 50000));
    byte[] hole = RomKit.text(41, 50000);
    Arrays.fill(hole, 8192, 40960, (byte) 0);
    want.put("3 lib64/hw/gralloc.so", hole);
    want.put("3 lib64/libv.so", RomKit.text(42, 4097));
    want.put("3 bin/hw/thing", RomKit.text(43, 12288));
    Map<String, Long> where = new HashMap<>();
    for (String l : last.list()) {
      String[] w = l.split(" ", 6);
      byte[] b = want.remove(w[0] + " " + w[5]);
      assertNotNull("不该有：" + l, b);
      long pos = Long.parseLong(w[3]);
      assertEquals(l, b.length, Long.parseLong(w[2]));
      assertArrayEquals(l, b, at(pos, b.length));
      int pad = (int) (DirectStore.pagesOf(b.length) * 4096) - b.length;
      assertArrayEquals(l, new byte[pad], at(pos + b.length, pad));
      assertEquals(l, 0, pos % (b.length >= 1 << 20 ? 65536 : b.length >= 1 << 18 ? 16384 : 4096));
      where.put(w[5], pos);
    }
    assertEquals("都放进去了", "{}", want.toString());
    assertEquals("一样的共用一份", where.get("system/lib64/libtail.so"), where.get("system/lib64/libtwin.so"));
    assertNotEquals("只是一样大的不共用", where.get("system/lib64/libtail.so"), where.get("system/lib64/libsize.so"));
    assertTrue(last.note(), last.note().contains("没放进去的 1 处：apex:com.android.broken"));
    assertTrue("从头到尾查一遍", s.spot(Long.MAX_VALUE, 1, () -> false) > 2_000_000);
  }

  /** 压缩的 APEX 断了：只跳过它，不能让整份做不成；手机存不下是另一回事，照旧往外抛 */
  @Test
  public void aCutApexIsItsOwnProblem() throws Exception {
    java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
    try (java.util.zip.DeflaterOutputStream d = new java.util.zip.DeflaterOutputStream(z)) {
      d.write(RomKit.text(9, 200_000));
    }
    DirectBuild b = new DirectBuild(disks, dir, DirectBuild.LIMIT, 1, 60_000, null);
    File to = new File(tmp.getRoot(), "t");
    b.copy(new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(z.toByteArray())), to, 200_000);
    assertEquals(200_000, to.length());
    byte[] cut = Arrays.copyOf(z.toByteArray(), z.size() / 2);
    try {
      b.copy(new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(cut)), to, 200_000);
      fail();
    } catch (RomException e) {
      // 只跳过这一个
    }
  }

  @Test
  public void theTablesSayWhereItCameFrom() throws Exception {
    DirectStore s = build();
    assertEquals(4, s.images.size());
    DirectStore.Img a = s.images.get(0), r = s.images.get(1), t = s.images.get(2), v = s.images.get(3);
    assertEquals("system apex:com.android.runtime apex:com.android.art vendor", a.name + " " + r.name + " " + t.name + " " + v.name);
    assertEquals("1 1 2 2", a.type + " " + r.type + " " + t.type + " " + v.type);
    // 只有直接挂上去的两块盘是可靠的
    assertEquals("1 2 0 1", a.flags + " " + r.flags + " " + t.flags + " " + v.flags);
    assertEquals(system.length(), a.fsSize);
    assertEquals(vendor.length(), v.fsSize);
    byte[] all = Files.readAllBytes(system.toPath());
    assertArrayEquals(RomExtract.sha256(Arrays.copyOf(all, 4096)), a.id);
    // APEX 说得出自己在 system 的哪个文件里、从哪开始
    RomFs fs = RomFs.open(Src.of(all), new Cache(1 << 20), RomKit.guard());
    assertEquals(0, r.parent);
    assertArrayEquals(r.id, RomExtract.sha256(fs.data(fs.node(r.parentIno)).bytes(r.parentOff, 4096)));
    // inode 的校验是磁盘上那几个字节的，32 和 64 字节的都有
    int meta = Src.le32(all, 1024 + 40) * 4096;
    Set<Integer> sizes = new HashSet<>();
    for (DirectStore.Ent e : s.files.subList(a.first, a.first + a.count)) {
      int p = meta + (int) e.ino * 32, len = (all[p] & 1) == 0 ? 32 : 64;
      sizes.add(len);
      assertEquals(DirectStore.crc(all, p, len), e.inodeCrc);
    }
    assertEquals(2, sizes.size());
    for (DirectStore.Ent e : s.files.subList(v.first, v.first + v.count)) assertEquals(0, e.inodeCrc);
  }

  // ---- 开机前的核对 ----

  private String why() {
    DirectStore.State s = DirectStore.state(dir, disks);
    assertEquals(s.store == null, !s.why.isEmpty());
    return s.why;
  }

  @Test
  public void nothingBuiltIsNotAnError() {
    DirectStore.State s = DirectStore.state(dir, disks);
    assertNull(s.store);
    assertEquals("", s.why);
  }

  @Test
  public void aChangedImageIsNoticed() throws Exception {
    build();
    assertEquals("", why());
    flip(system, 500_000);  // 大小没变，改了一个字节
    assertEquals("系统镜像换过或改过", why());
    build();
    assertEquals("", why());
    // 换成内容、时间都一样的另一个文件
    File other = new File(tmp.getRoot(), "other.img");
    Files.copy(vendor.toPath(), other.toPath(), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
    assertTrue(vendor.delete() && other.renameTo(vendor));
    assertEquals("系统镜像换过或改过", why());
    build();
    disks.remove(1);
    assertEquals("系统镜像换过或改过", why());
  }

  @Test
  public void aBrokenHeadOrTableIsNoticed() throws Exception {
    DirectStore s = build();
    File f = new File(dir, DirectStore.FILE);
    byte[] good = Files.readAllBytes(f.toPath());
    long[] spots = {0, 9, 30, 90, 2000, 4093, 4096 + 20, 4096 + 256 * 4 + 5, s.crcAt + 1};
    for (long p : spots) {
      flip(f, p);
      assertFalse("第 " + p + " 字节坏了没看出来", why().isEmpty());
      flip(f, p);
      assertEquals("", why());
    }
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.setLength(good.length - 1);
      assertTrue(why(), why().contains("大小"));
      r.setLength(good.length + 4096);
      assertTrue(why(), why().contains("大小"));
      r.setLength(100);
      assertFalse(why().isEmpty());
    }
    Files.write(f.toPath(), good);
    assertEquals("", why());
    // 断电：数据都在，头还没写
    Arrays.fill(good, 0, 4096, (byte) 0);
    Files.write(f.toPath(), good);
    assertTrue(why(), why().contains("没写完"));
  }

  @Test
  public void theNotesBelongToThisStore() throws Exception {
    build();
    File facts = new File(dir, DirectStore.FACTS);
    byte[] old = Files.readAllBytes(facts.toPath());
    build();
    assertEquals("", why());
    Files.write(facts.toPath(), old);  // 两次改名之间断电
    assertEquals("说明是另一份仓库的", why());
    Files.write(facts.toPath(), Arrays.copyOf(old, old.length - 3));
    assertEquals("说明没写完", why());
    assertTrue(facts.delete());
    assertFalse(why().isEmpty());
  }

  @Test
  public void aFlippedDataByteIsFoundByTheSpotCheck() throws Exception {
    DirectStore s = build();
    DirectStore.Ent e = s.files.get(0);
    for (long p : new long[] {e.at + 5, e.at + e.size - 1, e.at + e.size + 3}) {  // 中间、最后一个字节、末尾补的零
      flip(s.file, p);
      assertEquals("开机前只看头和表", "", why());
      try {
        s.spot(Long.MAX_VALUE, 7, () -> false);
        fail("第 " + p + " 字节坏了没查出来");
      } catch (IOException x) {
        assertTrue(x.getMessage(), x.getMessage().startsWith("仓库不对"));
      }
      flip(s.file, p);
    }
    s.spot(Long.MAX_VALUE, 7, () -> false);
    assertEquals("叫停就停", 0, s.spot(Long.MAX_VALUE, 7, () -> true));
  }

  // ---- 做到一半 ----

  @Test
  public void cancellingLeavesTheOldOne() throws Exception {
    String id = build().id();
    for (int k = 0; k < 6; k++) {
      int stop = k * 20;
      try {
        build(DirectBuild.LIMIT, null, (d, a) -> {
          if (d * 100 / a >= stop) last.cancel();
        });
        fail("没有停");
      } catch (IOException e) {
        assertTrue(DirectBuild.cancelled(e));
      }
      assertEquals("direct.bin direct.txt", ls(dir));
      assertEquals(id, DirectStore.state(dir, disks).store.id());
    }
  }

  @Test
  public void noSpaceWritesNothing() throws Exception {
    try {
      build(DirectBuild.LIMIT, n -> false, null);
      fail("应该不做");
    } catch (DirectBuild.NoSpace e) {
      assertTrue(e.getMessage(), e.getMessage().startsWith("存储余量不够，要 "));
    }
    assertEquals("", ls(dir));
  }

  @Test
  public void anImageThatChangesMeanwhileIsRefused() throws Exception {
    boolean[] did = {false};
    try {
      build(DirectBuild.LIMIT, null, (d, a) -> {
        synchronized (did) {
          if (!did[0]) assertTrue(vendor.setLastModified(1_000_000_000_000L));
          did[0] = true;
        }
      });
      fail("应该不要");
    } catch (IOException e) {
      assertEquals("做的时候镜像文件变了", e.getMessage());
    }
    assertEquals("", ls(dir));
  }

  @Test
  public void leftoversAreSwept() throws Exception {
    for (String n : new String[] {"direct.tmp", "direct.tmp.0", "direct.tmp.txt"}) RomKit.file(dir, n, new byte[9]);
    build();
    assertEquals("direct.bin direct.txt", ls(dir));
    RomKit.file(dir, "system.img", new byte[9]);
    RomKit.file(dir, "direct.tmp", new byte[9]);
    DirectStore.deleteTemp(dir);
    assertEquals("direct.bin direct.txt system.img", ls(dir));
    DirectStore.delete(dir);
    assertEquals("system.img", ls(dir));
  }

  // ---- 读不了的 ----

  @Test
  public void oneUnreadableFileDoesNotSpoilTheRest() throws Exception {
    // 把 framework.jar 的数据写坏一段：lz4 解出来长度不对的就不要它，别的照样
    byte[] all = Files.readAllBytes(system.toPath());
    RomFs fs = RomFs.open(Src.of(all), new Cache(1 << 20), RomKit.guard());
    RomTree t = new RomTree(RomKit.guard());
    t.mount("/", fs);
    long ino = t.find("/system/framework/arm64/boot.oat").ino;
    int at = Src.le32(all, 1024 + 40) * 4096 + (int) ino * 32;
    Arrays.fill(all, at + 64, at + 64 + 400, (byte) 0xff);  // 压缩索引全写坏
    Files.write(system.toPath(), all);
    DirectStore s = build();
    assertTrue(last.note(), last.note().contains("boot.oat"));
    for (String l : last.list()) assertFalse(l, l.endsWith("boot.oat"));
    assertTrue(s.fileCount() >= 10);
    s.spot(Long.MAX_VALUE, 3, () -> false);
    assertEquals("", why());
  }

  /** ext4 里这个文件的 inode 从哪开始 */
  private static int inode(byte[] img, String path) throws Exception {
    RomFs fs = RomFs.open(Src.of(img), new Cache(1 << 20), RomKit.guard());
    RomTree t = new RomTree(RomKit.guard());
    t.mount("/", fs);
    long ino = t.find(path).ino;
    assertEquals("只有一个块组", 1, (ino - 1) / Src.le32(img, 1024 + 40) + 1);
    return Src.le32(img, 4096 + 8) * 4096 + (int) (ino - 1) * Src.le16(img, 1024 + 88);
  }

  /** 坏的或者故意做的镜像：大小写成接近 2^63。加起来会变成负数，读一遍要几百年 */
  @Test(timeout = 20_000)
  public void aHugeSizeIsSkipped() throws Exception {
    byte[] good = Files.readAllBytes(vendor.toPath());
    for (String[] which : new String[][] {{"/lib64/libv.so"}, {"/lib64/libv.so", "/bin/hw/thing"}}) {
      byte[] all = good.clone();
      for (String p : which) DirectStore.le(all).putInt(inode(all, p) + 4, 0xfffff000).putInt(inode(all, p) + 108, 0x7fffffff);
      Files.write(vendor.toPath(), all);
      last = new DirectBuild(disks, dir, DirectBuild.LIMIT, 3, 5_000, null);
      DirectStore s = last.build(null, null);
      assertEquals(15 - which.length, s.fileCount());
      assertTrue(last.note(), last.note().contains("没放进去的 " + (1 + which.length) + " 处") && last.note().contains("太大"));
      assertTrue(s.bytes() < 4 << 20);
      s.spot(Long.MAX_VALUE, 3, () -> false);
    }
  }

  private String temps() {
    return ls(dir).replaceAll("direct\\.(bin|txt) ?", "").trim();
  }

  /** 压缩过的 APEX 要先解到临时文件：解之前先问放不放得下，一共解多少有上限 */
  @Test
  public void unpackingAsksForRoomFirst() throws Exception {
    List<Long> asked = new ArrayList<>();
    build(DirectBuild.LIMIT, n -> {
      if (asked.isEmpty()) assertEquals("还没问就解了", "", temps());
      return asked.add(n);
    }, null);
    assertEquals(2, asked.size());
    long art = 1 << 20;
    assertTrue("临时的和仓库自己的都算上：" + asked, asked.get(0) > art + 1_800_000 && asked.get(0) < art * 2 + asked.get(1));
    assertEquals("direct.bin direct.txt", ls(dir));

    DirectStore.delete(dir);
    try {
      build(DirectBuild.LIMIT, n -> {
        assertEquals("", temps());
        return false;
      }, null);
      fail("应该不做");
    } catch (DirectBuild.NoSpace e) {
      assertEquals("", ls(dir));
    }
    // 同样的镜像再挂一块：第二个 APEX 加上第一个就超了
    File copy = new File(tmp.getRoot(), "copy.img");
    Files.copy(system.toPath(), copy.toPath());
    disks.add(new DirectBuild.Disk("copy", copy));
    for (long[] w : new long[][] {{art * 3, 2}, {art * 2, 1}, {art, 0}}) {
      asked.clear();
      last = new DirectBuild(disks, dir, DirectBuild.LIMIT, 3, 60_000, null);
      last.tempLimit = w[0];
      last.build(asked::add, null);
      assertEquals("上限 " + w[0], w[1] + 1, asked.size());
      assertEquals(last.note(), w[1] < 2, last.note().contains("压缩的 APEX 太大"));
    }
  }

  @Test
  public void twoImagesThatLookTheSameAreBothLeftOut() throws Exception {
    File copy = new File(tmp.getRoot(), "product.img");
    Files.copy(vendor.toPath(), copy.toPath());
    disks.add(new DirectBuild.Disk("product", copy));
    DirectStore s = build();
    for (DirectStore.Img i : s.images) assertFalse(i.name, i.name.equals("vendor") || i.name.equals("product"));
    assertTrue(last.note(), last.note().contains("分不清"));
  }

  @Test
  public void anImageItCannotReadIsSkipped() throws Exception {
    disks.add(0, new DirectBuild.Disk("junk", RomKit.file(tmp.getRoot(), "junk.img", RomKit.text(5, 9000))));
    assertEquals(4, build().imageCount());
    assertTrue(last.note(), last.note().contains("junk"));
    disks.subList(1, 3).clear();
    try {
      build();
      fail("一个都没有");
    } catch (RomException e) {
      assertEquals(RomException.Kind.UNSUPPORTED, e.kind);
    }
  }

  // ---- 挑 ----

  @Test
  public void theLimitKeepsTheImportantOnes() throws Exception {
    DirectStore s = build(1 << 20, null, null);
    Set<String> in = new HashSet<>();
    for (String l : last.list()) in.add(l.substring(l.lastIndexOf('/') + 1));
    assertTrue("小而要紧的都在：" + in, in.containsAll(Arrays.asList("libart.so", "libc.so", "linker64", "boot.oat", "libtail.so")));
    assertFalse("放不下", in.contains("framework.jar"));
    assertTrue(s.pages * 4096 <= 1 << 20);
  }

  private static int t(String p) {
    return DirectPick.tier(p, 100_000, false);
  }

  @Test
  public void picksByWhatTheLogsShowed() {
    for (String p : new String[] {"system/lib64/libhwui.so", "system/framework/oat/arm64/services.odex", "system/framework/framework-res.apk", "system/bin/surfaceflinger",
        "system/framework/arm64/boot-framework.oat"}) assertEquals(p, 0, t(p));
    for (String p : new String[] {"priv-app/SystemUI/SystemUI.apk", "system/system_ext/priv-app/Settings/Settings.apk", "priv-app/OplusLauncher/oat/arm64/OplusLauncher.odex",
        "system/fonts/NotoSansCJK-Regular.ttc", "overlay/Foo/Foo.apk"}) assertEquals(p, 1, t(p));
    for (String p : new String[] {"lib64/libx.so", "app/Some/oat/arm64/Some.odex"}) assertEquals(p, 2, t(p));
    assertEquals(3, t("app/Battery/Battery.apk"));
    assertEquals(4, t("app/Gallery/Gallery.apk"));
    assertEquals(5, t("del-app/Shop/Shop.apk"));
    assertEquals(5, t("system/lib64/libbluetooth_jni.so"));
    // 32 位的、不会映射的、太小的都不要
    for (String p : new String[] {"system/lib/libc.so", "lib/hw/a.so", "system/framework/arm/boot.oat", "app/A/lib/arm/x.so", "system/framework/oat/arm/services.odex", "system/etc/a.conf",
        "system/apex/a.apex", "system/media/a.zip"}) assertEquals(p, DirectPick.NONE, t(p));
    assertEquals(DirectPick.NONE, DirectPick.tier("system/lib64/a.so", 4095, false));
    assertEquals(0, DirectPick.tier("system/lib64/a.so", 4096, false));
    assertEquals(0, DirectPick.tier("lib64/bionic/libc.so", 9999, true));
    assertEquals("com.android.art", DirectPick.apexName("com.google.android.art_compressed.apex"));
    assertEquals(0, DirectPick.apex("com.google.android.art_compressed.apex"));
    assertEquals(DirectPick.NONE, DirectPick.apex("com.android.vndk.v30.apex"));
    assertEquals(2, DirectPick.apex("com.android.wifi.apex"));
  }
}
