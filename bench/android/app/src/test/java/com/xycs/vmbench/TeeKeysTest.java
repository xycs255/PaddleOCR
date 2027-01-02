package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.*;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 每台自己的根密钥：什么时候生成、跟着 /data 走到哪、打不开时怎么办、备份里的一份、证书照实写 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TeeKeysTest {
  private final TeeKeys.Box real = TeeKeys.box;
  private SoftBox box;
  private VmStore st;
  private VmConfig c;
  private final List<String> said = new ArrayList<>();

  @Before public void up() throws Exception {
    st = fresh();
    box = SoftBox.use();
    c = st.create("主力机");
  }

  @After public void down() {
    TeeKeys.box = real;
  }

  private void blank() throws Exception {
    try (RandomAccessFile r = new RandomAccessFile(c.userdata(), "rw")) {
      r.setLength(0);
      r.setLength(1 << 20);
    }
  }

  private TeeKeys.Boot boot(boolean make) throws Exception {
    return TeeKeys.boot(c, make, said::add);
  }

  /** 新的一台，到过桌面了 */
  private byte[] used(int mark) throws Exception {
    blank();
    assertNotNull(boot(true));
    img(c.userdata(), mark, false);
    put(BootLoader.initBoot(c.dir), (byte) mark);
    TeeKeys.reached(c.dir);
    return TeeKeys.load(c.dir).root;
  }

  private byte[] root(File dir) throws Exception {
    return TeeKeys.load(dir).root;
  }

  private static byte[] hex(String s) {
    byte[] b = new byte[s.length() / 2];
    for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    return b;
  }

  // ---- 生成 ----

  @Test public void onlyABlankDiskGetsKeys() throws Exception {
    assertNull("没有 /data 的文件：还说不准", boot(true));
    blank();
    assertNull("没让生成：和以前一样", boot(false));
    assertFalse(TeeKeys.has(c.dir));
    TeeKeys.Boot b = boot(true);
    assertNotNull(b);
    assertTrue(TeeKeys.fresh(c));
    byte[] r = root(c.dir);
    assertArrayEquals("以后每次开机都是同一把，不管开关、哪种模式", r, root(c.dir));
    assertNotNull(boot(false));
    assertArrayEquals(r, root(c.dir));
    assertTrue(said.isEmpty());
    VmConfig d = st.create("二号机");
    img(d.userdata(), 3, false);
    assertNull("已经有数据的：不补", TeeKeys.boot(d, true, said::add));
    assertFalse(TeeKeys.has(d.dir));
  }

  @Test public void aDiskThatIsNotQuiteBlankIsLeftAlone() throws Exception {
    blank();
    try (RandomAccessFile f = new RandomAccessFile(c.userdata(), "rw")) {
      f.seek(40000);
      f.write(1);
    }
    assertNull("开头有东西，认不出是什么：不碰", boot(true));
    blank();
    try (RandomAccessFile f = new RandomAccessFile(c.userdata(), "rw")) {
      f.setLength(9 << 20);  // 这里的占用按长度算
    }
    assertNull("占着空间：不是空白的", boot(true));
  }

  @Test public void withoutThePhonesKeystoreItBootsAsBefore() throws Exception {
    TeeKeys.box = new TeeKeys.Box() {
      @Override public byte[] seal(byte[] b) throws java.security.GeneralSecurityException { throw new java.security.GeneralSecurityException("x"); }
      @Override public byte[] open(byte[] b) { return b; }
      @Override public boolean works() { return false; }
    };
    blank();
    assertNull(boot(true));
    assertFalse(TeeKeys.has(c.dir));
    assertTrue(said.toString(), said.get(0).startsWith(TeeKeys.TAG + "这次没用上"));
  }

  @Test public void theRootNeverTouchesTheDiskInTheClear() throws Exception {
    byte[] r = used(1);
    String f = new String(all(new File(c.dir, TeeKeys.FILE)), StandardCharsets.UTF_8);
    assertFalse(f.contains(TeeKeys.hex(r)) || f.contains(android.util.Base64.encodeToString(r, android.util.Base64.NO_WRAP)));
    assertEquals("只写了是哪一把", TeeKeys.hex(Arrays.copyOf(TeeKeys.sha256(r), 4)), new JSONObject(f).getString("id"));
  }

  // ---- 控制台 ----

  @Test public void theKeyIsHandedOutOnceAndThenWiped() throws Exception {
    blank();
    TeeKeys.Boot b = boot(true);
    byte[] r = root(c.dir);
    String want = "tee-key " + TeeKeys.hex(r) + TeeKeys.hex(Arrays.copyOf(TeeKeys.sha256(r), 4));
    assertEquals(8 + 64 + 8, want.length());
    assertNull(b.line("vinit: 第一阶段开始"));
    assertNull("别人照着写的不算", b.line("x vinit: TEE ask 1"));
    assertEquals(want, b.line("vinit: TEE ask 1"));
    assertEquals("传岔了再要一次", want, b.line("vinit: TEE ask 2"));
    assertNull(b.line("vinit: TEE ok keymint gatekeeper"));
    assertEquals("keymint gatekeeper", b.ok);
    assertNull("收下以后再有人问：不给", b.line("vinit: TEE ask 3"));
  }

  @Test public void nobodyInTheSystemCanAskForIt() throws Exception {
    blank();
    TeeKeys.Boot b = boot(true);
    assertNull(b.line("init: init second stage started!"));
    assertNull(b.line("vinit: TEE ask 1"));
    b = boot(true);
    for (int i = 0; i < 3; i++) assertNotNull(b.line("vinit: TEE ask 1"));
    assertNull("最多给三次", b.line("vinit: TEE ask 1"));
  }

  // ---- 打不开 ----

  @Test public void aBusyKeystoreIsNotALostKey() throws Exception {
    byte[] r = used(1);
    box.down = 2;
    assertArrayEquals("一时没回应：再试", r, root(c.dir));
    box.down = 100;
    box.works = false;
    assertEquals(TeeKeys.BUSY, why(() -> boot(true)));
    assertFalse("不是丢了，不叫人清锁屏", TeeKeys.lost(c.dir));
    box.down = 0;
    assertArrayEquals(r, root(c.dir));
    box.down = 100;
    box.works = true;
    assertEquals("别的都好好的，就这一把不行：是它坏了", TeeKeys.LOST, why(() -> boot(true)));
  }

  @Test public void aLostKeyStopsTheBootUntilTheUserDecides() throws Exception {
    byte[] r = used(1), file = all(new File(c.dir, TeeKeys.FILE)), data = all(c.userdata());
    assertTrue(why(() -> TeeKeys.rescue(c)).contains("没有坏"));
    byte[] old = box.key;
    box.key = TeeKeys.random(32);
    assertEquals(TeeKeys.LOST, why(() -> boot(true)));
    assertTrue(TeeKeys.lost(c.dir));
    assertArrayEquals("什么都没动", file, all(new File(c.dir, TeeKeys.FILE)));
    assertArrayEquals(data, all(c.userdata()));
    box.key = old;
    assertArrayEquals("密钥库回来了就照旧", r, root(c.dir));
    box.key = TeeKeys.random(32);
    TeeKeys.rescue(c);
    TeeKeys.Boot b = boot(false);
    assertTrue(b.rescue);
    assertFalse(Arrays.equals(r, root(c.dir)));
    assertFalse(TeeKeys.lost(c.dir));
    assertArrayEquals(data, all(c.userdata()));
    TeeKeys.rescued(c.dir);
    assertFalse("只清一次", boot(false).rescue);
  }

  @Test public void aHalfDoneRescueDoesNothing() throws Exception {
    used(1);
    put(new File(c.dir, TeeKeys.RESCUE), "00112233".getBytes());  // 标记写了，新的一把还没换上就被杀了
    assertFalse("编号对不上：不清锁屏", boot(false).rescue);
  }

  @Test public void aBrokenFileIsLost() throws Exception {
    used(1);
    for (String s : new String[] {"", "{", "{}", "{\"id\":\"00000000\",\"box\":\"!!\",\"att\":\"\"}"}) {
      put(new File(c.dir, TeeKeys.FILE), s.getBytes());
      assertEquals(s, TeeKeys.LOST, why(() -> boot(true)));
    }
  }

  // ---- 起不来：只有没到过桌面的才换 ----

  @Test public void aNewOneThatCannotUseItStartsOver() throws Exception {
    blank();
    boot(true);
    img(c.userdata(), 1, false);  // 格式化过了，没到桌面
    assertTrue(TeeKeys.fresh(c));
    assertFalse("格式化过的不能当没用过", TeeKeys.skip(c));
    assertTrue(TeeKeys.bad(c));
    assertTrue(TeeKeys.drop(c));
    assertFalse(c.userdata().exists());
    assertFalse(TeeKeys.has(c.dir));
    blank();
    assertNull("以后也不再用", boot(true));
    assertFalse(TeeKeys.drop(c));
    st.factoryReset(c);
    blank();
    assertNotNull("恢复出厂以后重新来", boot(true));
  }

  @Test public void oneThatReachedTheDesktopIsNeverWiped() throws Exception {
    byte[] r = used(1), data = all(c.userdata());
    assertFalse(TeeKeys.bad(c));
    assertFalse(TeeKeys.drop(c));
    // 标记留了下来（比如到桌面那一下没删掉）：没有「刚生成」的也不动
    put(new File(c.dir, TeeKeys.BAD), TeeKeys.id(c.dir).getBytes());
    assertFalse(TeeKeys.drop(c));
    assertArrayEquals(data, all(c.userdata()));
    assertArrayEquals(r, root(c.dir));
  }

  /** 从没开过机的那台复制出来的：没有「刚生成」，可是 /data 还空白。说了换就要真的换，不然一遍遍重开 */
  @Test public void whatIsPromisedIsDone() throws Exception {
    blank();
    boot(true);
    TeeKeys.reached(c.dir);
    assertTrue(TeeKeys.bad(c));
    assertTrue(TeeKeys.drop(c));
    assertFalse(TeeKeys.has(c.dir));
  }

  @Test public void anUnknownBaseIsSkippedWhileStillBlank() throws Exception {
    blank();
    boot(true);
    assertTrue(TeeKeys.skip(c));
    assertFalse(TeeKeys.has(c.dir));
    assertTrue(c.userdata().exists());
    assertNull(boot(true));
  }

  // ---- 跟着 /data 走 ----

  @Test public void snapshotsCarryTheKey() throws Exception {
    SnapshotStore.Snap none = null;
    img(c.userdata(), 9, false);
    put(BootLoader.initBoot(c.dir), (byte) 9);
    none = SnapshotStore.take(st, c, "以前的", null);
    assertEquals("", none.keys);
    st.factoryReset(c);
    byte[] a = used(1);
    SnapshotStore.Snap s = SnapshotStore.take(st, c, "一", null);
    assertArrayEquals(a, root(s.dir));
    st.factoryReset(c);
    assertFalse(TeeKeys.has(c.dir));
    byte[] b = used(2);
    assertFalse(Arrays.equals(a, b));
    SnapshotStore.restore(st, c, s, "二", false, null);
    assertEquals(1, mark(c.userdata()));
    assertArrayEquals("/data 和它的密钥一起回来", a, root(c.dir));
    SnapshotStore.Snap k = SnapshotStore.list(c).stream().filter(x -> x.name.equals("二")).findFirst().get();
    assertNull(k.broken);
    assertArrayEquals(b, root(k.dir));
    SnapshotStore.restore(st, c, k, null, true, null);
    assertEquals(2, mark(c.userdata()));
    assertArrayEquals(b, root(c.dir));
    SnapshotStore.restore(st, c, none, null, false, null);
    assertEquals(9, mark(c.userdata()));
    assertFalse("旧快照里没有：恢复以后也没有，照老样子开", TeeKeys.has(c.dir));
    assertNull(boot(true));
    assertEquals(3, SnapshotStore.list(c).size() + 1);
  }

  @Test public void aSnapshotWithoutItsKeyIsBroken() throws Exception {
    used(1);
    SnapshotStore.Snap s = SnapshotStore.take(st, c, "一", null);
    assertTrue(new File(s.dir, TeeKeys.FILE).delete());
    SnapshotStore.Snap x = SnapshotStore.list(c).get(0);
    assertEquals("文件不完整", x.broken);
    assertFalse(why(() -> SnapshotStore.restore(st, c, s, null, false, null)).isEmpty());
    assertTrue("现在的没动", TeeKeys.has(c.dir));
  }

  @Test public void restoringForgetsWhatWasNotedAboutTheOldData() throws Exception {
    used(1);
    SnapshotStore.Snap s = SnapshotStore.take(st, c, "一", null);
    st.factoryReset(c);
    blank();
    boot(true);  // 又是新的一把，没到过桌面
    img(c.userdata(), 2, false);
    TeeKeys.bad(c);
    SnapshotStore.restore(st, c, s, null, false, null);
    assertFalse("恢复回来的有用户的东西", TeeKeys.fresh(c));
    for (String f : new String[] {TeeKeys.FRESH, TeeKeys.BAD, TeeKeys.OFF}) assertFalse(f, new File(c.dir, f).exists());
    assertFalse(TeeKeys.drop(c));
    assertEquals(1, mark(c.userdata()));
  }

  @Test public void aCopyOpensTheSameData() throws Exception {
    byte[] r = used(1);
    VmConfig d = st.cloneVm(c, "二号机", null);
    assertArrayEquals(r, root(d.dir));
    assertFalse(TeeKeys.fresh(d));
    blank();
    TeeKeys.forget(c.dir);
    boot(true);
    img(c.userdata(), 1, false);
    assertFalse("「刚生成」不带过去", TeeKeys.fresh(st.cloneVm(c, "三号机", null)));
  }

  @Test public void factoryResetEndsTheOldKey() throws Exception {
    byte[] r = used(1);
    put(new File(c.dir, TeeKeys.OFF), (byte) '1');
    st.factoryReset(c);
    for (String f : c.dir.list()) assertFalse(f, f.startsWith("keys."));
    assertFalse(Arrays.equals(r, used(2)));
  }

  // ---- 备份 ----

  private byte[] export(VmConfig v, String pass) throws Exception {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    VmBackup.write(st, v, null, pass, o, null);
    return o.toByteArray();
  }

  private VmConfig bring(byte[] z, String pass) throws Exception {
    return st.importBackup(new ByteArrayInputStream(z), pass, null);
  }

  @Test public void aBackupMovesToAnotherPhone() throws Exception {
    byte[] r = used(1), att = TeeKeys.load(c.dir).att;
    assertTrue(VmBackup.wantsPass(c, null));
    assertEquals("密码至少 6 位", why(() -> export(c, null)));
    assertEquals("密码至少 6 位", why(() -> export(c, "12345")));
    byte[] z = export(c, "密码 é 123");
    box.key = TeeKeys.random(32);  // 另一部手机
    int vms = st.list().size();
    try {
      bring(z, null);
      fail();
    } catch (VmBackup.NeedPass e) {
      assertFalse(e.wrong);
    }
    try {
      bring(z, "密码 é 124");
      fail();
    } catch (VmBackup.NeedPass e) {
      assertTrue(e.wrong);
    }
    assertEquals("没留下半成品", vms, st.list().size());
    assertEquals(0, files().toPath().resolve("vms").toFile().list((d, n) -> n.startsWith(".")).length);
    VmConfig n = bring(z, "密码 e\u0301 123");  // 同一个字，输入法给的写法不一样
    assertArrayEquals(r, root(n.dir));
    assertArrayEquals(att, TeeKeys.load(n.dir).att);
    assertFalse(TeeKeys.fresh(n));
    assertFalse(TeeKeys.boot(n, false, said::add).rescue);
  }

  @Test public void aForgottenPasswordOnlyCostsTheLock() throws Exception {
    byte[] r = used(1);
    VmConfig n = bring(export(c, "123456"), VmBackup.FORGOT);
    assertEquals(1, mark(n.userdata()));
    TeeKeys.Boot b = TeeKeys.boot(n, false, said::add);
    assertTrue("开机时清掉锁屏", b.rescue);
    assertFalse(Arrays.equals(r, root(n.dir)));
    // 还没开机就又导出、复制、拍快照：要做的事跟着走
    VmConfig m = bring(export(n, "abcdef"), "abcdef");
    assertTrue(TeeKeys.boot(m, false, said::add).rescue);
    assertTrue(TeeKeys.boot(st.cloneVm(n, "x", null), false, said::add).rescue);
    SnapshotStore.Snap s = SnapshotStore.take(st, n, "y", null);
    TeeKeys.rescued(n.dir);
    SnapshotStore.restore(st, n, s, null, false, null);
    assertTrue(TeeKeys.boot(n, false, said::add).rescue);
  }

  @Test public void backupsWithoutKeysAreAsBefore() throws Exception {
    img(c.userdata(), 4, false);
    assertFalse(VmBackup.wantsPass(c, null));
    byte[] z = export(c, null);
    java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new ByteArrayInputStream(z));
    in.getNextEntry();
    JSONObject h = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    assertEquals("以前的 App 也读得了", 1, h.getInt("v"));
    assertFalse(h.has("tee"));
    VmConfig n = bring(z, null);
    assertFalse(TeeKeys.has(n.dir));
    assertNull(TeeKeys.boot(n, true, said::add));
  }

  @Test public void aTamperedBackupKeyIsRefused() throws Exception {
    used(1);
    TeeKeys.Keys k = TeeKeys.load(c.dir);
    JSONObject o = TeeKeys.pack(k, "123456");
    assertTrue(o.getInt("rounds") >= 600_000);
    assertFalse(o.toString().contains("123456"));
    assertArrayEquals(k.root, TeeKeys.unpack(new JSONObject(o.toString()), "123456").root);
    assertNull(TeeKeys.unpack(new JSONObject(o.toString()), "1234567"));
    for (Object[] bad : new Object[][] {{"rounds", 1}, {"rounds", 2_000_000_000}, {"kdf", "md5"}, {"salt", ""}, {"att", "AAAA"}, {"box", "%%"}}) {
      JSONObject x = new JSONObject(o.toString()).put((String) bad[0], bad[1]);
      assertEquals(bad[0] + "", "备份里的密钥坏了", why(() -> TeeKeys.unpack(x, "123456")));
    }
  }

  // ---- 证书 ----

  @Test public void derivesTheSameKeysAsTheVm() throws Exception {
    byte[] root = new byte[32];
    for (int i = 0; i < 32; i++) root[i] = (byte) i;
    assertEquals("vinit/tee-test.c 里也是这个", "7b05727d55e8f1b9c9716daebb9301678ce3f48c3c4cc3479cda58a5c09ac2a4", TeeKeys.hex(TeeKeys.derive(root, "vm keymint att 1")));
    byte[] att = TeeKeys.sealAtt(root, new byte[] {5, 6});
    assertEquals("VMA\1", new String(att, 0, 4, StandardCharsets.ISO_8859_1));
    assertArrayEquals(new byte[] {5, 6}, TeeKeys.openAtt(root, att));
  }

  @Test public void theCertificatesSayWhatTheyAre() throws Exception {
    TeeKeys.Keys k = TeeKeys.make(), other = TeeKeys.make();
    assertTrue(k.att.length < 65536);
    ByteBuffer b = ByteBuffer.wrap(TeeKeys.openAtt(k.root, k.att));
    byte[][] p = new byte[5][];
    for (int i = 0; i < 5; i++) b.get(p[i] = new byte[b.getInt()]);
    assertEquals(0, b.remaining());
    CertificateFactory f = CertificateFactory.getInstance("X.509");
    X509Certificate rsa = (X509Certificate) f.generateCertificate(new ByteArrayInputStream(p[1])), ec = (X509Certificate) f.generateCertificate(new ByteArrayInputStream(p[3])), root = (X509Certificate) f.generateCertificate(new ByteArrayInputStream(p[4]));
    for (X509Certificate x : new X509Certificate[] {rsa, ec, root}) {
      x.verify(root.getPublicKey());
      x.checkValidity();
      assertEquals(3, x.getVersion());
      assertTrue(x.getBasicConstraints() >= 0 && x.getKeyUsage()[5] && !x.getKeyUsage()[0]);
      String s = x.getSubjectX500Principal().getName();
      assertTrue("照实写软件认证，不冒充谁：" + s, s.contains("Software Attestation") && !s.toLowerCase().contains("google") && !s.toLowerCase().contains("android"));
      assertEquals(root.getSubjectX500Principal(), x.getIssuerX500Principal());
      assertArrayEquals("DER 写得规矩", x.getEncoded(), x == rsa ? p[1] : x == ec ? p[3] : p[4]);
    }
    for (Object[] z : new Object[][] {{"RSA", p[0], rsa}, {"EC", p[2], ec}}) {
      Signature s = Signature.getInstance("SHA256with" + (z[0].equals("EC") ? "ECDSA" : "RSA"));
      s.initSign(KeyFactory.getInstance((String) z[0]).generatePrivate(new PKCS8EncodedKeySpec((byte[]) z[1])));
      s.update(p[4]);
      byte[] sig = s.sign();
      s.initVerify(((X509Certificate) z[2]).getPublicKey());
      s.update(p[4]);
      assertTrue(s.verify(sig));
    }
    ByteBuffer o = ByteBuffer.wrap(TeeKeys.openAtt(other.root, other.att));
    byte[] first = new byte[o.getInt()];
    o.get(first);
    assertFalse("每台自己生成，没有共用的", Arrays.equals(first, p[0]));
  }
}
