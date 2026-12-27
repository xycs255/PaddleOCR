package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.*;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 备份文件的导出、导入、检查；坏的、不全的、别人的文件都不留半成品 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VmBackupTest {
  private VmStore st;
  private VmConfig c;

  @Before public void up() throws Exception {
    st = fresh();
    c = vm(st, "主力机", 1);
    c.root = "nova";
    c.net = false;
    c.autoBoot = true;
    c.lastRun = 5;
    c.save();
  }

  private byte[] export(SnapshotStore.Snap s) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(st, c, s, o, null);
    return o.toByteArray();
  }

  private VmConfig imp(byte[] z) throws IOException {
    return st.importBackup(new ByteArrayInputStream(z), null);
  }

  /** 导入必须失败，而且现有的不动、不留东西 */
  private String refused(byte[] z) throws Exception {
    String w = why(() -> imp(z));
    assertEquals(c.id, ls(st.root));
    assertEquals(1, st.list().size());
    return w;
  }

  private interface Entry {
    byte[] map(String name, byte[] data) throws Exception;
  }

  /** 按原来的顺序重打包；map 返回 null 就去掉这一项 */
  private static byte[] repack(byte[] z, Entry m) throws Exception {
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(z)); ZipOutputStream out = new ZipOutputStream(bo)) {
      for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
        byte[] d = m.map(e.getName(), in.readAllBytes());
        if (d == null) continue;
        out.putNextEntry(new ZipEntry(e.getName()));
        out.write(d);
      }
    }
    return bo.toByteArray();
  }

  private static byte[] head(byte[] z, String k, Object v) throws Exception {
    return repack(z, (n, d) -> n.equals("vmbackup.json") ? new JSONObject(new String(d, "UTF-8")).put(k, v).toString().getBytes("UTF-8") : d);
  }

  /** 头里的手机信息谁都能改：每一项重新查过，序列号坏了就整套换新的 */
  @Test public void aBrokenIdentityPutsNothingBadIn() throws Exception {
    JSONObject o = new JSONObject().put("serial", "x\ny").put("model", "$(id)").put("brand", "Xiaomi");
    VmConfig n = imp(head(export(null), "ident", o));
    assertTrue(n.ident.follows() && !n.renumbered);
    assertTrue(n.ident.get(Identity.Field.SERIAL).length() == 12);
    n = imp(head(export(null), "ident", o.put("serial", "ABCDEF12")));
    assertEquals("ABCDEF12|Xiaomi|", n.ident.get(Identity.Field.SERIAL) + "|" + n.ident.get(Identity.Field.BRAND) + "|" + n.ident.get(Identity.Field.MODEL));
  }

  /** Wi-Fi 跟着备份走；这部手机上已经有同名的就换新的（里面存着的旧网络记着，开机时忘掉）；改坏的不收 */
  @Test public void wifiTravelsWithTheBackup() throws Exception {
    st.editWifi(c, w -> {
      w.ssid = "我家 5G";
      w.had = "我家 5G";
      w.meter = WifiSet.YES;
      w.failed("那边没连上", 1, true);
    });
    byte[] z = export(null);
    VmConfig n = imp(z);
    assertNotEquals("我家 5G", n.wifi.ssid);
    assertEquals("我家 5G", n.wifi.had);
    st.delete(n);
    st.editWifi(c, w -> w.renew());
    n = imp(z);
    // 序列号还是和这台重着，算同一部的复制品，也换新的
    assertNotEquals("我家 5G", n.wifi.ssid);
    st.delete(n);
    c.ident = st.renumber(c.ident.copy());
    n = imp(z);
    assertEquals("我家 5G" + WifiSet.YES + 0, n.wifi.ssid + n.wifi.meter + n.wifi.fails);
    st.delete(n);
    n = imp(head(z, "wifi", new JSONObject().put("ssid", "a\nb").put("bssid", "$(id)").put("mode", "eth")));
    assertTrue(n.wifi.ssid.matches("Home-[0-9A-F]{4}") && WifiSet.goodBssid(n.wifi.bssid) && n.wifi.mode.equals(WifiSet.ETH));
    st.delete(n);
    n = imp(head(z, "wifi", JSONObject.NULL));
    assertTrue(n.wifi.ssid.startsWith("Home-"));
  }

  @Test public void roundTrip() throws Exception {
    byte[] z = export(null);
    VmBackup.read(new ByteArrayInputStream(z), null, null, null);
    VmConfig n = imp(z);
    assertEquals("主力机 2", n.name);
    assertArrayEquals(all(c.userdata()), all(n.userdata()));
    assertArrayEquals(all(BootLoader.initBoot(c.dir)), all(BootLoader.initBoot(n.dir)));
    VmConfig r = reopen().find(n.id);
    assertEquals("nova", r.root);
    assertFalse(r.net);
    assertFalse("导入的不抢自动开机", r.autoBoot);
    assertEquals(0, r.lastRun);
    assertTrue(r.created > 0);
  }

  @Test public void aSnapshotExportsItsOwnState() throws Exception {
    SnapshotStore.Snap s = SnapshotStore.take(st, c, "a", null);
    img(c.userdata(), 9, false);
    c.root = "none";
    VmConfig n = imp(export(s));
    assertEquals(1, mark(n.userdata()));
    assertEquals("nova", n.root);
  }

  /** 截断在任何地方、改掉任何一处，都不会被当成好的 */
  @Test public void truncatedOrCorrupt() throws Exception {
    byte[] z = export(null);
    int end = indexOf(z, "end".getBytes("UTF-8"));  // 最后一项的名字；它以后只剩 zip 目录
    for (int i = 0; i < 12; i++) {
      int cut = (int) ((long) end * i / 12);
      byte[] t = java.util.Arrays.copyOf(z, cut);
      String w = refused(t);
      assertTrue(w, w.contains("不是虚拟安卓的备份") || w.contains("不完整"));
      why(() -> VmBackup.read(new ByteArrayInputStream(t), null, null, null));
    }
    int rejected = 0;
    int data = indexOf(z, "userdata.simg".getBytes("UTF-8")) + 13;
    for (int at = data + 40; at < end - 60; at += Math.max(1, (end - data) / 9)) {
      byte[] bad = z.clone();
      bad[at] ^= 0x55;
      try {
        // 一长串零的压缩码改掉一位，解出来可能还是零：能导入的话内容必须一模一样
        assertArrayEquals(all(c.userdata()), all(imp(bad).userdata()));
      } catch (IOException e) {
        rejected++;
        assertFalse(ls(st.root), ls(st.root).contains(".new"));
        why(() -> VmBackup.read(new ByteArrayInputStream(bad), null, null, null));
      }
    }
    assertTrue("" + rejected, rejected > 0);
  }

  private static int indexOf(byte[] h, byte[] n) {
    return BootLoader.indexOf(h, n);
  }

  @Test public void otherFilesAreRefusedPlainly() throws Exception {
    assertEquals("不是虚拟安卓的备份文件", refused(new byte[0]));
    assertEquals("不是虚拟安卓的备份文件", refused("hello".getBytes()));
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (ZipOutputStream o = new ZipOutputStream(bo)) {
      o.putNextEntry(new ZipEntry("../../config.json"));
      o.write(1);
    }
    assertEquals("不是虚拟安卓的备份文件", refused(bo.toByteArray()));
    byte[] z = export(null);
    assertEquals("不是虚拟安卓的备份文件", refused(head(z, "type", "x")));
    assertTrue(refused(head(z, "v", 2)).contains("先升级"));
    assertTrue(refused(head(z, "dataLen", LEN * 2L)).contains("对不上"));
    assertTrue(refused(head(z, "dataLen", 1L << 50)).contains("大小不对"));
    assertTrue(refused(repack(z, (n, d) -> n.equals("userdata.simg") ? null : d)).contains("不完整"));
    assertTrue(refused(repack(z, (n, d) -> n.equals("end") ? null : d)).contains("不完整"));
    // 镜像里的段超出总大小、不是 ext4
    assertTrue(refused(repack(z, (n, d) -> {
      if (n.equals("userdata.simg")) d[16] = 1;
      if (n.equals("userdata.simg")) d[17] = d[18] = d[19] = 0;
      return d;
    })).contains("对不上"));
    assertTrue(refused(repack(z, (n, d) -> {
      if (n.equals("userdata.simg")) d[28 + 7] = 0x7f;  // 第一段的块数
      return d;
    })).contains("超出"));
    assertTrue(refused(repack(z, (n, d) -> {
      if (n.equals("userdata.simg")) for (int i = 28; i < d.length; i++) if (d[i] == 0x53 && d[i + 1] == (byte) 0xef) d[i] = 0;
      return d;
    })).contains("不是 ext4"));
  }

  @Test public void strangeSettingsAreClamped() throws Exception {
    byte[] z = head(head(head(head(head(export(null), "cpus", 99), "res", 77), "memMb", 1 << 20), "root", "../x"), "dpi", -3);
    VmConfig n = imp(head(z, "name", "  很长很长很长很长很长很长很长很长很长很长很长很长很长\n的名字 "));
    assertEquals(VmStore.maxCpus(), n.cpus);
    assertEquals(VmStore.RES_FOLLOW, n.res);
    assertEquals(0, n.memMb);
    assertEquals(0, n.dpi);
    assertEquals("none", n.root);
    assertEquals(24, n.name.length());
  }

  /** 用的 GSI 没导入：写 /data 之前就停；导入了同一个（扩展名、编号不同也认）就用它 */
  @Test public void gsiIsMatchedByWhatItIs() throws Exception {
    SystemImport g = gsi(st, "lineage-21.img.xz（ext4，1200 MB）");
    c.system = VmConfig.gsi(g.id());
    c.save();
    byte[] z = export(null);
    g.delete();
    assertTrue("系统删了的不让导出", why(() -> export(null)).contains("系统已经删了"));
    List<Long> steps = new ArrayList<>();
    try {
      st.importBackup(new ByteArrayInputStream(z), (d, a) -> steps.add(d));
      fail();
    } catch (VmBackup.NeedSystem e) {
      assertEquals("lineage-21", e.title);
      assertFalse("名字不进日志", e.getMessage().contains("lineage"));
    }
    assertTrue(steps.isEmpty());
    assertEquals(c.id, ls(st.root));
    SystemImport again = gsi(st, "lineage-21.img（ext4，1200 MB）");
    assertEquals(VmConfig.gsi(again.id()), imp(z).system);
  }

  @Test public void cancelAndFullDiskLeaveNothing() throws Exception {
    byte[] z = export(null);
    assertEquals("已取消", why(() -> st.importBackup(new ByteArrayInputStream(z), failAt(3, new GuestShell.Cancelled()))));
    assertEquals(c.id, ls(st.root));
    space(VmStore.RESERVE);
    assertTrue(refused(z).startsWith("手机空间不够"));
    space(VmStore.RESERVE / 4 - 1);  // 头里写的占用是假的，写着写着快满了
    assertTrue(refused(head(z, "used", 0)).startsWith("手机空间不够"));
    assertEquals("已取消", why(() -> VmBackup.write(st, c, null, new ByteArrayOutputStream(), failAt(2, new GuestShell.Cancelled()))));
  }

  @Test public void aSmallImageMakesASmallFile() throws Exception {
    byte[] z = export(null);
    assertTrue("8 MB 的镜像里只有约 70 KB 数据，导出 " + z.length, z.length < 200_000);
  }

  /** 用真的 python zipfile 和独立的 simg 解码核对格式，免得只有自己认得自己 */
  @Test public void readableByOtherTools() throws Exception {
    File f = File.createTempFile("bak", ".zip"), img = File.createTempFile("bak", ".img");
    Files.write(f.toPath(), export(null));
    String py = "import sys,zipfile,struct\n"
        + "z=zipfile.ZipFile(sys.argv[1]); assert z.testzip() is None\n"
        + "assert z.namelist()==['vmbackup.json','init_boot.img','userdata.simg','end']\n"
        + "d=z.read('userdata.simg'); m,a,b,fh,ch,bs,tb,tc,_=struct.unpack('<IHHHHIIII',d[:28])\n"
        + "assert (m,a,fh,ch,bs)==(0xed26ff3a,1,28,12,4096)\n"
        + "o=bytearray(); p=28\n"
        + "for i in range(tc):\n"
        + "  t,_,n,s=struct.unpack('<HHII',d[p:p+12]); o+= d[p+12:p+s] if t==0xcac1 else bytes(n*bs); p+=s\n"
        + "assert p==len(d) and len(o)==tb*bs\n"
        + "open(sys.argv[2],'wb').write(o); print('ok')\n";
    Process p = new ProcessBuilder("python3", "-I", "-c", py, f.getPath(), img.getPath()).redirectErrorStream(true).start();
    assertEquals("ok", new String(p.getInputStream().readAllBytes(), "UTF-8").trim());
    assertArrayEquals(all(c.userdata()), all(img));
  }

  @Test public void fileNameIsSafe() {
    String n = VmBackup.fileName("a/b:c\n*?");
    assertTrue(n, n.startsWith("虚拟安卓-a_b_c___-") && n.endsWith(".vmbak.zip"));
  }

  @Test public void tornImageLengthIsNotExported() throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(c.userdata(), "rw")) {
      r.setLength(0);
    }
    assertTrue(why(() -> export(null)).contains("还没开过机"));
  }

  /** 填充段几个字节就能写出几 GB，空间检查和取消都管不到：App 自己不写这种段，见到就拒绝 */
  @Test public void fillChunksAreRefused() throws Exception {
    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(28 + 16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putInt(0xed26ff3a).putShort((short) 1).putShort((short) 0).putShort((short) 28).putShort((short) 12)
        .putInt(4096).putInt(StoreFixture.LEN / 4096).putInt(1).putInt(0)
        .putShort((short) 0xcac2).putShort((short) 0).putInt(StoreFixture.LEN / 4096).putInt(16).putInt(0x01010101);
    java.io.File out = new java.io.File(StoreFixture.files(), "fill.img");
    SystemImport.writeSparse(new ByteArrayInputStream(b.array()), out);  // 导入系统照旧认
    assertEquals(1, StoreFixture.mark(out));
    java.io.File bad = new java.io.File(StoreFixture.files(), "bad.img");
    assertTrue(why(() -> SystemImport.writeSparse(new ByteArrayInputStream(b.array()), bad, StoreFixture.LEN)).contains("坏了"));
    assertEquals(0, bad.length());
    assertTrue(why(() -> SystemImport.writeSparse(new ByteArrayInputStream(b.array()), bad, 4096)).contains("大小对不上"));
  }

  @Test public void oversizedInitBootIsRefusedUpFront() throws Exception {
    try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(BootLoader.initBoot(c.dir), "rw")) {
      r.setLength(BootLoader.INIT_BOOT_BYTES + 1);
    }
    assertTrue(why(() -> export(null)).contains("init_boot 太大"));
  }
}
