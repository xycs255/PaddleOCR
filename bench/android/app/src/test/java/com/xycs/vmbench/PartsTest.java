package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 底层分区那块盘：分区表写得对不对、坏了怎么办、虚拟机给引导程序留的话怎么认 */
public class PartsTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private static final Parts.Template T = () -> new FileInputStream("src/main/assets/" + Parts.ASSET);
  private File f;

  @Before public void setUp() throws Exception {
    f = new File(tmp.getRoot(), Parts.FILE);
  }

  private byte[] at(long off, int n) throws IOException {
    byte[] b = new byte[n];
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      r.seek(off);
      r.readFully(b);
    }
    return b;
  }

  private void put(long off, byte... b) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.seek(off);
      r.write(b);
    }
  }

  private static int crc(byte[] b, int from, int n) {
    CRC32 c = new CRC32();
    c.update(b, from, n);
    return (int) c.getValue();
  }

  /** 照 UEFI 的规定另算一遍：两份表头、各自的位置和校验值，三个分区的名字和起止 */
  @Test public void theTableIsWhatTheKernelWants() throws Exception {
    assertEquals("新建", Parts.prepare(f, T));
    assertEquals(Parts.LEN, f.length());
    assertEquals("长度要是 4096 的倍数", 0, f.length() % 4096);
    assertNull(Parts.check(f));
    long last = f.length() / 512 - 1;
    byte[] mbr = at(0, 512);
    assertTrue(mbr[510] == 0x55 && mbr[511] == (byte) 0xaa && mbr[450] == (byte) 0xee);
    for (long me : new long[] {1, last}) {
      byte[] h = at(me * 512, 512);
      ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
      assertEquals("EFI PART", new String(h, 0, 8, StandardCharsets.US_ASCII));
      int was = b.getInt(16);
      b.putInt(16, 0);
      assertEquals(crc(h, 0, 92), was);
      assertEquals(me, b.getLong(24));
      assertEquals(me == 1 ? last : 1, b.getLong(32));
      assertEquals(34, b.getLong(40));
      assertEquals(last - 33, b.getLong(48));
      byte[] t = at(b.getLong(72) * 512, 128 * 128);
      assertEquals(crc(t, 0, t.length), b.getInt(88));
      StringBuilder s = new StringBuilder();
      ByteBuffer e = ByteBuffer.wrap(t).order(ByteOrder.LITTLE_ENDIAN);
      for (int i = 0; i < 4; i++) s.append(new String(t, i * 128 + 56, 72, StandardCharsets.UTF_16LE).replace("\0", "")).append(' ').append(e.getLong(i * 128 + 32)).append('-').append(e.getLong(i * 128 + 40)).append(' ');
      assertEquals("metadata 2048-133119 misc 133120-135167 frp 135168-136191  0-0 ", s.toString());
    }
    String keep = System.getenv("PARTS_KEEP");  // 手工拿去用别的工具核对
    if (keep != null) java.nio.file.Files.copy(f.toPath(), new File(keep).toPath());
  }

  @Test public void onlyWhatIsBadIsMadeAgain() throws Exception {
    Parts.prepare(f, T);
    put(66L << 20, (byte) 7);
    put(65L << 20, (byte) 9);
    long touched = (1 << 20) + 3L * 4096 * 1000;
    put(touched, (byte) 5);
    assertNull("好的不动", Parts.prepare(f, T));
    assertEquals(5, at(touched, 1)[0]);

    put((1 << 20) + 1024 + 0x3a, (byte) 3);  // 内核记下的：里面有错
    assertEquals("metadata 坏了，重建了", Parts.prepare(f, T));
    assertNull(Parts.check(f));
    assertEquals(0, at(touched, 1)[0]);
    assertEquals("frp 留着", 7, at(66L << 20, 1)[0]);
    assertEquals(0, at(65L << 20, 1)[0]);

    for (long off : new long[] {512 + 100, 1024 + 40, Parts.LEN - 1}) {
      put(off, (byte) 0x55);
      assertEquals("分区表不对，重建了", Parts.prepare(f, T));
      assertNull(Parts.check(f));
      assertEquals(0, at(66L << 20, 1)[0]);
    }
    put(Parts.LEN, (byte) 0);
    assertEquals("分区表不对，重建了", Parts.prepare(f, T));
  }

  /** 建到一半不成：不留半个，也不冒充好的 */
  @Test public void aFailedBuildLeavesNothing() throws Exception {
    java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
    try (java.util.zip.GZIPOutputStream g = new java.util.zip.GZIPOutputStream(z)) {
      g.write(new byte[1 << 20]);
    }
    for (byte[] b : new byte[][] {z.toByteArray(), {1, 2, 3}, {}}) {
      try {
        Parts.prepare(f, () -> new ByteArrayInputStream(b));
        fail();
      } catch (IOException e) {
      }
      assertEquals(0, tmp.getRoot().list().length);
    }
  }

  @Test public void theDiskComesLast() {
    List<String> cmd = new ArrayList<>(Arrays.asList("k", "ubd0rd=/a/system.img", "ubd1rd=/b", "ubd10d=/u.img", "ubd11d=/i.img", "vm.disks=system,vendor,userdata,init_boot", "x=1"));
    assertTrue(Parts.addDisk(cmd, new File("/v/parts.img")));
    assertEquals(Arrays.asList("k", "ubd0rd=/a/system.img", "ubd1rd=/b", "ubd10d=/u.img", "ubd11d=/i.img", "ubd12d=/v/parts.img", "vm.disks=system,vendor,userdata,init_boot,parts", "x=1"), cmd);
    List<String> no = new ArrayList<>(Arrays.asList("k", "x=1"));
    assertFalse(Parts.addDisk(no, f));
    assertEquals(2, no.size());
  }

  // ---- misc ----

  private void leave(String cmd, String rec) throws IOException {
    put(65L << 20, Arrays.copyOf(cmd.getBytes(StandardCharsets.UTF_8), 32));
    put((65L << 20) + 64, Arrays.copyOf(rec.getBytes(StandardCharsets.UTF_8), 768));
  }

  @Test public void messagesAreTakenOnce() throws Exception {
    Parts.prepare(f, T);
    assertNull(Parts.takeMessage(f));
    leave("boot-recovery", "recovery\n--wipe_data\n--reason=MainClearConfirm,2027-01-02T00:00:00Z\n--locale=zh-CN\n");
    String[] m = Parts.takeMessage(f);
    assertTrue(Parts.userWipe(m));
    assertEquals(Parts.TAG + "虚拟机重启前要求清空数据，是在它的「设置」里点的，照做", Parts.messageText(m, true));
    assertNull("取走就没有了", Parts.takeMessage(f));
    assertArrayEquals(new byte[2048], at(65L << 20, 2048));
    assertNull("只动那 2 KB", Parts.check(f));
  }

  /** 只有用户在设置里点的才算；救援程序、策略、/data 挂不上要清的都不照做 */
  @Test public void onlyTheUserMayWipe() {
    for (String r : new String[] {"MainClearConfirm", "MainClearConfirm,2027", "MasterClearConfirm,x"}) assertTrue(r, Parts.userWipe(new String[] {"boot-recovery", "recovery\n--wipe_data\n--reason=" + r + "\n"}));
    for (String r : new String[] {"recovery\n--wipe_data\n--reason=RescueParty,1\n", "recovery\n--wipe_data\n", "recovery\n--prompt_and_wipe_data\n--reason=MainClearConfirm\n", "recovery\n--wipe_data\n--reason=NotMainClearConfirm\n",
        "recovery\n--wipe_data\n--reason=MainClearConfirmX\n", "recovery\n--reason=MainClearConfirm\n", "recovery\n--wipe_data --reason=MainClearConfirm\n", "recovery\n--update_package=@/cache/recovery/block.map\n--reason=MainClearConfirm\n", ""})
      assertFalse(r, Parts.userWipe(new String[] {"boot-recovery", r}));
    assertFalse(Parts.userWipe(new String[] {"", "recovery\n--wipe_data\n--reason=MainClearConfirm\n"}));
    assertFalse(Parts.userWipe(null));
    assertEquals(Parts.TAG + "虚拟机重启前要求进恢复模式，没有照做", Parts.messageText(new String[] {"boot-recovery", ""}, false));
    assertEquals(Parts.TAG + "虚拟机重启前要求清空数据，没有照做", Parts.messageText(new String[] {"boot-recovery", "recovery\n--prompt_and_wipe_data\n"}, false));
  }

  @Test public void vinitSaysWhenItCouldNot() {
    assertEquals("metadata 有错（errno 0）", Parts.failed("[    0.5] vinit: VMPARTS FAIL metadata 有错（errno 0）"));
    assertNull(Parts.failed("vinit: VMPARTS on metadata=ubdh1"));
  }
}
