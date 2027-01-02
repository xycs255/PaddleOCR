package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.*;
import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 快照：拍、恢复、改名、删；取消、写满、文件坏、在任何一步被杀都不丢现在的 /data */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SnapshotStoreTest {
  private VmStore st;
  private VmConfig c;

  @Before public void up() throws Exception {
    st = fresh();
    c = vm(st, "主力机", 1);
    c.root = "official";
    c.cpus = 4;
    c.save();
  }

  private static int boot(File dir) throws IOException {
    return all(BootLoader.initBoot(dir))[0];
  }

  private SnapshotStore.Snap take(String n) throws IOException {
    return SnapshotStore.take(st, c, n, null);
  }

  /** 拍完以后这台又变了：数据、Root、系统、核数 */
  private void change(int mark) throws IOException {
    img(c.userdata(), mark, true);
    put(BootLoader.initBoot(c.dir), (byte) mark);
    c.root = "nova";
    c.cpus = 7;
    c.save();
  }

  @Test public void takeChangeRestoreKeepingTheCurrentState() throws Exception {
    SnapshotStore.Snap s = take("装模块之前");
    assertArrayEquals(all(c.userdata()), all(s.data()));
    SystemImport g = gsi(st, "lineage.img（ext4，1200 MB）");
    change(2);
    c.system = VmConfig.gsi(g.id());
    c.save();
    SnapshotStore.restore(st, c, s, "恢复前", false, null);
    assertEquals(1, mark(c.userdata()));
    assertEquals(1, boot(c.dir));
    VmConfig r = VmConfig.load(c.dir);
    assertEquals("stock", r.system);
    assertEquals("official", r.root);
    assertEquals("硬件设置不跟着回去", 7, r.cpus);
    assertEquals("init_boot.img snaps userdata.img config.json".split(" ").length, c.dir.list().length);
    List<SnapshotStore.Snap> l = SnapshotStore.list(c);
    assertEquals(2, l.size());
    SnapshotStore.Snap k = l.get(0);
    assertEquals("恢复前", k.name);
    assertEquals(VmConfig.gsi(g.id()), k.system);
    assertEquals(1, k.fs);
    assertEquals(2, mark(k.data()));
    assertNull(k.broken);
    // 再恢复回去：刚才留下的那份真的能用
    if (c.wifi == null) c.wifi = st.newWifi(c, null);
    c.wifi.failed("没连上", 1, true);
    c.save();
    SnapshotStore.restore(st, c, k, null, false, null);
    assertEquals(2, mark(c.userdata()));
    assertEquals(2, boot(c.dir));
    assertEquals(VmConfig.gsi(g.id()), c.system);
    assertEquals("以前没连上的是另一个系统", 0, c.wifi.fails);
  }

  /** /data 换过了：以前记着的开机方式（比如「不带 KernelSU」）不算了 */
  @Test public void aNewDataForgetsHowItUsedToBoot() throws Exception {
    File rec = new File(c.dir, BootDoctor.Memory.FILE);
    SnapshotStore.Snap s = take("好的");
    put(rec, (byte) '{');
    SnapshotStore.restore(st, c, s, null, false, null);
    assertFalse(rec.exists());
    put(rec, (byte) '{');
    st.factoryReset(c);
    assertFalse(rec.exists());
  }

  @Test public void cancelOrFullDiskLeavesNothing() throws Exception {
    for (IOException e : new IOException[] {new GuestShell.Cancelled(), new IOException("write failed: ENOSPC (No space left on device)")}) {
      assertEquals(e.getMessage(), why(() -> SnapshotStore.take(st, c, "x", failAt(2, e))));
      assertEquals("", ls(SnapshotStore.dir(c)));
    }
    SnapshotStore.Snap s = take("x");
    change(5);
    byte[] now = all(c.userdata());
    for (boolean consume : new boolean[] {false, true}) {
      try {
        SnapshotStore.restore(st, c, s, "留着", consume, failAt(2, new GuestShell.Cancelled()));
        fail();
      } catch (GuestShell.Cancelled e) {
      }
      assertArrayEquals(now, all(c.userdata()));
      assertEquals(5, boot(c.dir));
      assertEquals("nova", VmConfig.load(c.dir).root);
      assertFalse(SnapshotStore.pending(c));
      assertEquals("config.json init_boot.img snaps userdata.img", ls(c.dir));
      assertEquals(1, SnapshotStore.list(c).size());
    }
  }

  @Test public void notEnoughSpaceIsRefusedBeforeTouchingAnything() throws Exception {
    SnapshotStore.Snap s = take("x");
    change(5);
    space(VmStore.RESERVE + LEN - 1);
    assertTrue(why(() -> take("y")).startsWith("手机空间不够"));
    assertTrue(why(() -> SnapshotStore.restore(st, c, s, null, false, null)).startsWith("手机空间不够"));
    assertEquals(5, mark(c.userdata()));
    assertEquals(1, SnapshotStore.list(c).size());
    // 用掉这份快照的办法不占新空间：现在的变成快照，快照变成现在的
    SnapshotStore.restore(st, c, s, "换下来的", true, null);
    assertEquals(1, mark(c.userdata()));
    assertEquals(1, boot(c.dir));
    assertEquals("official", VmConfig.load(c.dir).root);
    SnapshotStore.Snap k = SnapshotStore.list(c).get(0);
    assertEquals(1, SnapshotStore.list(c).size());
    assertEquals("换下来的", k.name);
    assertEquals(5, mark(k.data()));
  }

  @Test public void damagedSnapshotIsNeverRestored() throws Exception {
    SnapshotStore.Snap flipped = take("一个字节变了"), shorter = take("短了"), noMeta = take("说明坏了"), noBoot = take("缺 init_boot");
    try (RandomAccessFile r = new RandomAccessFile(flipped.data(), "rw")) {
      r.seek((3 << 20) + 100);
      r.write(99);
    }
    try (RandomAccessFile r = new RandomAccessFile(shorter.data(), "rw")) {
      r.setLength(LEN / 2);
    }
    put(new File(noMeta.dir, "meta.json"), (byte) '{');
    assertTrue(BootLoader.initBoot(noBoot.dir).delete());
    change(5);
    byte[] now = all(c.userdata());
    int broken = 0;
    for (SnapshotStore.Snap s : SnapshotStore.list(c)) {
      if (s.broken != null) broken++;
      for (boolean consume : new boolean[] {false, true}) {
        String w = why(() -> SnapshotStore.restore(st, c, s, "留着", consume, null));
        assertTrue(w, w.contains("坏了") || w.contains("用不了"));
        assertArrayEquals(now, all(c.userdata()));
        assertFalse(SnapshotStore.pending(c));
      }
    }
    assertEquals(2, broken);
    assertEquals("坏了的也还列着，能删", 4, SnapshotStore.list(c).size());
    assertEquals("config.json init_boot.img snaps userdata.img", ls(c.dir));
  }

  /** 造出「restore.json 写好以后、第 cut 次改动之后被杀」的样子，再重新打开 App */
  private VmConfig killedAt(int cut, boolean keep, boolean consume) throws Exception {
    st = fresh();
    c = vm(st, "机", 2);
    c.root = "nova";
    c.save();
    File src = new File(c.dir, consume ? "snaps/s5" : "restore.tmp");
    src.mkdirs();
    img(new File(src, "userdata.img"), 1, false);
    put(BootLoader.initBoot(src), (byte) 1);
    new File(c.dir, "restore.tmp").mkdirs();
    String j = "{\"v\":1,\"system\":\"stock\",\"root\":\"official\",\"files\":[\"userdata.img\",\"init_boot.img\"],\"src\":\"" + (consume ? "s5" : "") + "\""
        + (keep ? ",\"keepId\":\"s9\",\"keep\":{\"name\":\"前\",\"created\":9,\"root\":\"nova\",\"len\":" + LEN + "}" : "") + "}";
    if (consume) put(new File(src, "meta.json"), "{\"name\":\"用掉的\"}".getBytes("UTF-8"));
    put(new File(c.dir, "restore.json"), j.getBytes("UTF-8"));
    File kt = new File(c.dir, "snaps/.keep-s9");
    int step = 0;
    if (keep && step++ < cut) kt.mkdirs();
    for (String f : new String[] {"userdata.img", "init_boot.img"}) {
      if (keep && step++ < cut) SparseFiles.move(new File(c.dir, f), new File(kt, f));
      if (step++ < cut) SparseFiles.move(new File(src, f), new File(c.dir, f));
    }
    if (keep && step++ < cut) put(new File(kt, "meta.json"), "{\"name\":\"前\",\"created\":9}".getBytes("UTF-8"));
    if (keep && step++ < cut) SparseFiles.move(kt, new File(c.dir, "snaps/s9"));
    if (step++ < cut) {
      c.root = "official";
      c.save();
    }
    if (consume && step++ < cut) VmStore.deleteTree(src);
    last = step;
    st = reopen();
    return st.find(c.id);
  }

  private int last;

  @Test public void reopeningFinishesARestoreKilledAtAnyStep() throws Exception {
    for (boolean keep : new boolean[] {true, false})
      for (boolean consume : new boolean[] {true, false}) {
        last = 1;
        for (int cut = 0; cut <= last; cut++) {
          VmConfig v = killedAt(cut, keep, consume);
          String at = "keep " + keep + " consume " + consume + " cut " + cut;
          assertFalse(at, SnapshotStore.pending(v));
          assertEquals(at, 1, mark(v.userdata()));
          assertEquals(at, 1, boot(v.dir));
          assertEquals(at, "official", v.root);
          assertEquals(at, keep ? 1 : 0, SnapshotStore.list(v).size());
          if (keep) {
            SnapshotStore.Snap k = SnapshotStore.list(v).get(0);
            assertEquals(at, "前", k.name);
            assertNull(at, k.broken);
            assertEquals(at, 2, mark(k.data()));
            assertEquals(at, 2, boot(k.dir));
          }
          assertEquals(at, keep ? "s9" : "", ls(SnapshotStore.dir(v)));
          assertFalse(at, new File(v.dir, "restore.tmp").exists());
        }
        assertTrue("枚举到了 " + last + " 步", last >= 3);
      }
  }

  /** 还没写 restore.json 就被杀：什么都没变 */
  @Test public void killedBeforeTheCommitPointChangesNothing() throws Exception {
    img(new File(mkdir(c.dir, "restore.tmp"), "userdata.img"), 7, false);
    put(new File(c.dir, "restore.json.tmp"), (byte) '{');
    img(new File(mkdir(c.dir, "snaps/.tmp-s1"), "userdata.img"), 7, false);
    mkdir(c.dir, "snaps/.del-s2");
    VmConfig v = reopen().find(c.id);
    assertEquals(1, mark(v.userdata()));
    assertEquals("", ls(SnapshotStore.dir(v)));
    assertFalse(new File(v.dir, "restore.tmp").exists());
    assertFalse(SnapshotStore.pending(v));
  }

  private static File mkdir(File d, String n) {
    File f = new File(d, n);
    f.mkdirs();
    return f;
  }

  /** restore.json 坏了：不敢猜，什么都不删、不让开机；备用的那份还在就照它接着做 */
  @Test public void brokenJournalBlocksBootAndDeletesNothing() throws Exception {
    img(new File(mkdir(c.dir, "restore.tmp"), "userdata.img"), 7, false);
    img(new File(mkdir(c.dir, "snaps/.keep-s9"), "userdata.img"), 8, false);
    put(new File(c.dir, "restore.json"), (byte) '{', (byte) '"');
    VmStore s2 = reopen();
    VmConfig v = s2.find(c.id);
    assertTrue(SnapshotStore.pending(v));
    assertEquals(1, mark(v.userdata()));
    assertEquals(7, mark(new File(v.dir, "restore.tmp/userdata.img")));
    assertEquals(8, mark(new File(v.dir, "snaps/.keep-s9/userdata.img")));
    VmEngine e = VmEngine.get(org.robolectric.RuntimeEnvironment.getApplication());
    assertTrue(e.cannotModify(v).contains("没做完"));
    assertNull("删掉整台不用先恢复完", e.cannotDelete(v));
    assertTrue(why(() -> SnapshotStore.take(s2, v, "x", null)).contains("没做完"));
    put(new File(v.dir, "restore.tmp/restore.json"),
        "{\"system\":\"stock\",\"root\":\"none\",\"files\":[\"userdata.img\"],\"keepId\":\"s9\",\"keep\":{\"name\":\"前\"}}".getBytes("UTF-8"));
    SnapshotStore.finish(v);
    assertEquals(7, mark(v.userdata()));
    assertEquals("none", VmConfig.load(v.dir).root);
    assertNull(e.cannotModify(v));
  }

  /** 按理不会出现的情形：没有 restore.json，却剩着用户原来的 /data。宁可多一份快照也不删 */
  @Test public void strayKeptDataBecomesASnapshot() throws Exception {
    img(new File(mkdir(c.dir, "snaps/.keep-s9"), "userdata.img"), 8, false);
    VmConfig v = reopen().find(c.id);
    assertEquals("s9", ls(SnapshotStore.dir(v)));
    assertEquals(8, mark(new File(v.dir, "snaps/s9/userdata.img")));
  }

  @Test public void configThatCannotBeWrittenKeepsTheJournal() throws Exception {
    SnapshotStore.Snap s = take("x");
    change(5);
    mkdir(c.dir, "config.json.tmp/x");  // 写不了 config.json
    why(() -> SnapshotStore.restore(st, c, s, "前", false, null));
    assertTrue(SnapshotStore.pending(c));
    VmStore.deleteTree(new File(c.dir, "config.json.tmp"));
    VmConfig v = reopen().find(c.id);
    assertFalse(SnapshotStore.pending(v));
    assertEquals("official", v.root);
    assertEquals(1, mark(v.userdata()));
    assertEquals(2, SnapshotStore.list(v).size());
  }

  @Test public void renameAndDelete() throws Exception {
    SnapshotStore.Snap s = take("a");
    SnapshotStore.rename(s, "b");
    SnapshotStore.Snap r = SnapshotStore.list(c).get(0);
    assertEquals("b", r.name);
    assertEquals(s.crcData, r.crcData);
    SnapshotStore.delete(r);
    assertEquals("", ls(SnapshotStore.dir(c)));
    assertEquals(1, mark(c.userdata()));
  }

  @Test public void nothingToTakeBeforeTheFirstBoot() throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(c.userdata(), "rw")) {
      r.setLength(0);
      r.setLength(LEN);
    }
    assertTrue(why(() -> take("a")).contains("还没开过机"));
    VmConfig d = st.create("新的");
    assertTrue(why(() -> SnapshotStore.take(st, d, "a", null)).contains("还没开过机"));
  }

  /** 虚拟机进程还活着（内核对磁盘文件加着 fcntl 写锁）：拍、恢复、复制、导出都不做 */
  @Test public void lockedByALiveVm() throws Exception {
    SnapshotStore.Snap s = take("a");
    for (File f : new File[] {c.userdata(), BootLoader.initBoot(c.dir)}) {
      assertNull(SnapshotStore.blocked(c));
      Process p = new ProcessBuilder("python3", "-I", "-c",
          "import fcntl,sys;f=open(sys.argv[1],'r+b');fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB);print('ok',flush=True);sys.stdin.read()", f.getPath()).start();
      assertEquals("ok", new BufferedReader(new InputStreamReader(p.getInputStream())).readLine());
      assertTrue(why(() -> take("b")).contains("占着"));
      assertTrue(why(() -> SnapshotStore.restore(st, c, s, null, false, null)).contains("占着"));
      assertTrue(why(() -> st.cloneVm(c, "b", null)).contains("占着"));
      assertTrue(why(() -> VmBackup.write(st, c, null, new java.io.ByteArrayOutputStream(), null)).contains("占着"));
      p.getOutputStream().close();
      p.waitFor();
    }
    assertEquals(1, SnapshotStore.list(c).size());
  }

  @Test public void deletedSystemThenImportedAgain() throws Exception {
    SystemImport g = gsi(st, "lineage-21.img.xz（ext4，1200 MB）");
    c.system = VmConfig.gsi(g.id());
    c.save();
    SnapshotStore.Snap s = take("a");
    assertEquals(1, st.snapshotsOf(g));
    g.delete();
    change(5);
    c.system = "stock";
    c.save();
    assertTrue(why(() -> SnapshotStore.restore(st, c, s, null, false, null)).contains("系统已经删了"));
    assertEquals(5, mark(c.userdata()));
    gsi(st, "lineage-21.img.xz（ext4，1300 MB）");  // 大小不一样：不是同一个
    assertNull(st.findSystem(s.system, s.info));
    SystemImport again = gsi(st, "lineage-21.img（ext4，1200 MB）");
    assertEquals(1, st.snapshotsOf(again));
    SnapshotStore.restore(st, c, s, null, false, null);
    assertEquals(VmConfig.gsi(again.id()), VmConfig.load(c.dir).system);
    assertEquals(1, mark(c.userdata()));
  }

  /** 删掉导入的系统、再导入同一个（编号变了）：这台、它的快照都要接得回来，/data 一个字节不动 */
  @Test public void reimportedSystemIsPickedUpAgain() throws Exception {
    SystemImport g = gsi(st, "lineage-21.img.xz（ext4，1200 MB）");
    c.system = VmConfig.gsi(g.id());
    c.save();
    st.deleteGsi(g.id());
    assertNull(st.gsiOf(c));
    assertEquals(0, st.gsis().size());
    // 删了以后才拍的快照也要认得
    SnapshotStore.Snap s = SnapshotStore.take(st, c, "删了以后", null);
    st = StoreFixture.reopen();  // 重开 App 不能把留下的说明清掉
    c = st.find(c.id);
    gsi(st, "别的.img（ext4，900 MB）");
    st.relinkGsis();
    assertNull("不是同一个，不能乱接", st.gsiOf(c));
    SystemImport again = gsi(st, "lineage-21.img（ext4，1200 MB）");
    byte[] data = all(c.userdata());
    st.relinkGsis();
    assertEquals(VmConfig.gsi(again.id()), VmConfig.load(c.dir).system);
    assertArrayEquals(data, all(c.userdata()));
    SnapshotStore.restore(st, c, SnapshotStore.list(c).get(0), null, false, null);
    assertEquals(VmConfig.gsi(again.id()), c.system);
  }

  @Test public void halfImportedSystemIsCleanedUp() throws Exception {
    SystemImport half = st.newGsiSlot();
    put(new java.io.File(half.dir, "system.img.part"), (byte) 1);
    SystemImport ok = gsi(st, "a.img（ext4，1 MB）");
    st = StoreFixture.reopen();
    assertFalse(half.dir.exists());
    assertTrue(ok.ready());
  }

  /** 底层分区跟着 /data 走：一起拍、一起换回来；旧快照里没有的、坏了的，就把现在的删掉（下次开机建空的），不拦着恢复 */
  @Test public void devicePartitionsGoWithTheData() throws Exception {
    java.io.File ps = Parts.file(c);
    SnapshotStore.Snap old = take("旧版拍的");
    put(ps, (byte) 1);
    SnapshotStore.Snap s = take("带着的");
    change(5);
    put(ps, (byte) 2);
    SnapshotStore.restore(st, c, s, "恢复前", false, null);
    assertArrayEquals(new byte[] {1}, all(ps));
    SnapshotStore.Snap keep = SnapshotStore.list(c).get(0);
    assertEquals("恢复前", keep.name);
    assertArrayEquals(new byte[] {2}, all(new java.io.File(keep.dir, Parts.FILE)));

    assertArrayEquals("复制一台也带着", new byte[] {1}, all(Parts.file(st.cloneVm(c, "副本", null))));

    SnapshotStore.restore(st, c, old, null, false, null);
    assertFalse("旧快照里没有：不能留着新的", ps.exists());
    SnapshotStore.restore(st, c, keep, null, false, null);
    assertArrayEquals(new byte[] {2}, all(ps));
    for (boolean consume : new boolean[] {false, true}) {
      put(new java.io.File(s.dir, Parts.FILE), (byte) 9);
      SnapshotStore.restore(st, c, s, null, consume, null);
      assertEquals(1, mark(c.userdata()));
      assertFalse("坏了的不用", ps.exists());
    }
    put(ps, (byte) 3);
    st.factoryReset(c);
    assertFalse(ps.exists());
  }
}
