package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 下载 GSI：下载、校验、导入、删包；暂停、取消、断网、App 被杀；和别的活错开；下好的系统认不认得回来。网络和文件都是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GsiDownloadsTest {
  private VmEngine e;
  private FakeImage net;
  private GsiCatalog.Entry x;
  private final List<String> toasts = new ArrayList<>();
  private GsiCatalog real;

  @Before public void setUp() throws Exception {
    StoreFixture.fresh();
    real = GsiCatalog.get(RuntimeEnvironment.getApplication());
    byte[] img = new byte[600_000];
    new java.util.Random(4).nextBytes(img);
    img[1080] = 0x53;
    img[1081] = (byte) 0xef;
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(bo)) {
      z.putNextEntry(new ZipEntry("system.img"));
      z.write(img);
      z.putNextEntry(new ZipEntry("vbmeta.img"));
      z.write(new byte[4096]);
    }
    net = new FakeImage(bo.toByteArray());
    x = entry("google-BP4A.251205.006-aosp", bo.toByteArray(), img.length);
    open();
  }

  @After public void tearDown() throws Exception {
    if (e.gsi.active) e.gsi.pause();
    until(() -> !e.gsi.active);
    GsiCatalog.inst = null;
    VmStore.disk = new VmStore.Disk();
  }

  /** 真清单里的一份，换成小文件 */
  private GsiCatalog.Entry entry(String id, byte[] zip, long unpacked) throws Exception {
    GsiCatalog.Entry n = real.find(id);
    n.size = zip.length;
    n.unpacked = unpacked;
    StringBuilder sb = new StringBuilder();
    for (byte b : MessageDigest.getInstance("SHA-256").digest(zip)) sb.append(String.format("%02x", b));
    n.sha256 = sb.toString();
    return n;
  }

  /** 打开 App（再调一次相当于被杀后重新打开） */
  private void open() throws Exception {
    StoreFixture.reopen();
    AndroidImage.pause = false;
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.gsi.net = (y, from) -> {
      assertEquals(x.id, y.id);
      return net.open(from);
    };
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
      @Override public void onNeedRelaunch(VmConfig c) {}
    });
  }

  private interface Cond { boolean ok() throws Exception; }

  private void until(Cond c) throws Exception {
    for (int i = 0; i < 1000 && !c.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue("等了 5 秒没等到：" + e.gsi.what + " " + e.gsi.done + " " + e.gsi.error + " " + e.gsi.note + " " + toasts, c.ok());
  }

  private File dir() {
    return new File(StoreFixture.files(), GsiDownloads.DIR);
  }

  private long have() {
    return new File(dir(), "archive").length();
  }

  private void start() {
    e.gsi.agree(x);
    assertNull(e.gsi.start(x));
  }

  private String finish() throws Exception {
    until(() -> !e.gsi.active);
    assertNull(e.gsi.error, e.gsi.error);
    assertNotNull(e.gsi.doneId);
    return e.gsi.doneId;
  }

  @Test public void downloadsChecksImportsAndCleansUp() throws Exception {
    start();
    assertTrue(e.working());
    String id = finish();
    SystemImport s = e.store.gsis().get(0);
    assertEquals(id, s.id());
    assertEquals("Android 16 QPR2 GSI", s.title());
    assertEquals("Android 16 QPR2 GSI（ext4，1 MB，Google 官方，BP4A.251205.006）", s.info());
    assertEquals(600_000, s.system().length());
    assertFalse(dir().exists());
    assertFalse(e.working() || e.importingSys);
    assertNull(e.gsi.entry);
    assertEquals("这个已经下载过了，在「系统」里", e.gsi.start(x));
    // 快照、备份记的是 INFO：编号变了也找得回来
    assertEquals("gsi:" + id, e.store.findSystem("gsi:g99", s.info()));
  }

  @Test public void deletedSystemComesBackForItsPhone() throws Exception {
    start();
    String id = finish();
    VmConfig c = e.store.create("机");
    c.system = VmConfig.gsi(id);
    c.save();
    e.store.deleteGsi(id);
    assertNull(e.store.gsiOf(c));
    e.gsi.clearDone();
    start();
    String again = finish();
    assertFalse(id.equals(again));
    assertEquals(VmConfig.gsi(again), c.system);
  }

  @Test public void damagedFileIsDeletedAndNeverImported() throws Exception {
    x.sha256 = x.sha256.replace(x.sha256.charAt(0), x.sha256.charAt(0) == 'a' ? 'b' : 'a');
    start();
    until(() -> !e.gsi.active);
    assertTrue(e.gsi.error, e.gsi.error.contains("校验不一致"));
    assertEquals(0, have());
    assertEquals(0, e.gsi.done);
    assertTrue(e.store.gsis().isEmpty());
    assertEquals(0, e.store.gsiRoot.exists() ? e.store.gsiRoot.list().length : 0);
  }

  @Test public void pausedDownloadSurvivesRestartAndResumes() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    assertTrue(e.gsi.canPause());
    e.gsi.pause();
    until(() -> !e.gsi.active);
    assertEquals(DownloadRetry.PAUSED, e.gsi.error);
    open();
    assertEquals(x, e.gsi.entry);
    assertEquals(65_536, e.gsi.done);
    assertEquals(DownloadRetry.PAUSED, e.gsi.error);
    assertFalse("不该一打开就自己用流量", e.gsi.active);
    net.hangAfter = -1;
    start();
    finish();
    assertEquals(65_536, (long) net.asked.get(1));
  }

  @Test public void droppedNetworkContinuesByItself() throws Exception {
    net.script.add(200_000);  // 发这么多就断
    start();
    finish();
    assertEquals(2, net.asked.size());
    assertEquals(0, (long) net.asked.get(0));
    assertEquals(200_000, (long) net.asked.get(1));
  }

  @Test public void fullPhoneStopsTheDownloadAndKeepsThePart() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    e.gsi.pause();
    until(() -> !e.gsi.active);
    net.hangAfter = -1;
    e.gsi.net = (y, from) -> {
      StoreFixture.space(VmStore.RESERVE / 4 - 1);  // 开始以后别的活把空间用掉了
      return net.open(from);
    };
    start();
    until(() -> !e.gsi.active);
    assertTrue(e.gsi.error, e.gsi.error.contains("手机空间不够"));
    assertEquals(65_536, have());
    assertEquals("空间的事不重试", 2, net.asked.size());
  }

  @Test public void loginPageIsRefusedAndThePartKept() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    e.gsi.pause();
    until(() -> !e.gsi.active);
    net.hangAfter = -1;
    net.portal = true;
    start();
    until(() -> !e.gsi.active);
    assertTrue(e.gsi.error, e.gsi.error.contains("公共 Wi-Fi"));
    assertEquals(65_536, have());
    // 不知道多长、但是网页：也不能把已经下好的冲掉
    e.gsi.net = (y, from) -> new Downloader.Conn() {
      @Override public int code() { return 200; }
      @Override public long length() { return -1; }
      @Override public String type() { return "text/html; charset=utf-8"; }
      @Override public java.io.InputStream in() { throw new AssertionError(); }
      @Override public void close() {}
    };
    start();
    until(() -> !e.gsi.active);
    assertTrue(e.gsi.error, e.gsi.error.contains("公共 Wi-Fi"));
    assertEquals(65_536, have());
  }

  @Test public void tooMuchDataIsRefused() throws Exception {
    byte[] big = new byte[(int) x.size + 100_000];
    e.gsi.net = (y, from) -> new Downloader.Conn() {
      @Override public int code() { return 200; }
      @Override public long length() { return -1; }
      @Override public java.io.InputStream in() { return new java.io.ByteArrayInputStream(big); }
      @Override public void close() {}
    };
    start();
    until(() -> !e.gsi.active);
    assertTrue(e.gsi.error, e.gsi.error.contains("比该有的大"));
    assertTrue(have() <= x.size);
    assertTrue(e.store.gsis().isEmpty());
  }

  @Test public void cancelLeavesNothingBehind() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    e.gsi.cancel();
    assertEquals("正在取消上一个，稍等一下", e.gsi.start(x));
    until(() -> e.gsi.entry == null && !e.gsi.active && !e.gsi.cancelling());
    assertFalse(dir().exists());
    assertNull(e.gsi.error);
    assertFalse(e.working());
  }

  @Test public void importWaitsForAJobAndKeepsOthersOut() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    // 下载时：后台活照常，导入和官方镜像不让开始
    CountDownLatch hold = new CountDownLatch(1);
    assertTrue(e.runJob("备份「甲」", hold::await, null));
    e.importSystem(android.net.Uri.parse("content://x/y"), null);
    assertFalse(e.importingSys);
    e.install();
    assertFalse(e.downloading);
    assertTrue(e.dlError, e.dlError.contains("Android 16 QPR2 GSI"));
    e.gsi.pause();
    until(() -> !e.gsi.active);
    assertEquals("备份「甲」，等它做完再来", e.gsi.start(x));
    hold.countDown();
    until(() -> e.job == null);
    // 下好了，但有活在做：等它
    net.hangAfter = -1;
    CountDownLatch hold2 = new CountDownLatch(1), importing = new CountDownLatch(1), go = new CountDownLatch(1);
    GsiDownloads.Net plain = e.gsi.net;
    e.gsi.net = (y, from) -> {
      assertTrue(e.runJob("快照", hold2::await, null));
      return plain.open(y, from);
    };
    VmStore.disk = new VmStore.Disk() {
      @Override long free(File d) {
        if (d.getName().equals(GsiDownloads.DIR) && e.gsi.what.equals(GsiDownloads.WAIT)) {  // 占到了、正要导入
          importing.countDown();
          try {
            go.await();
          } catch (InterruptedException ignored) {
          }
        }
        return 100L << 30;
      }
    };
    start();
    until(() -> e.gsi.what.equals(GsiDownloads.WAIT) && e.gsi.note != null);
    assertTrue(e.gsi.note, e.gsi.note.contains("快照"));
    assertFalse(e.importingSys);
    hold2.countDown();
    importing.await();
    shadowOf(Looper.getMainLooper()).idle();
    assertTrue(e.importingSys);
    assertFalse("导入时后台活也开始了", e.runJob("复制", () -> {}, null));
    assertNotNull(e.cannotModify(e.store.create("乙")));
    go.countDown();
    finish();
    assertTrue(e.runJob("复制", () -> {}, null));
    until(() -> e.job == null);
  }

  @Test public void stoppingTheImportKeepsTheArchive() throws Exception {
    VmStore.disk = new VmStore.Disk() {
      @Override long free(File d) {
        if (d.getName().equals(GsiDownloads.DIR) && e.gsi.what.equals(GsiDownloads.WAIT)) e.gsi.pause();
        return 100L << 30;
      }
    };
    start();
    until(() -> !e.gsi.active);
    assertEquals(DownloadRetry.PAUSED, e.gsi.error);
    assertEquals(x.size, have());
    assertTrue(e.store.gsis().isEmpty());
    assertEquals(0, e.store.gsiRoot.list().length);
    assertFalse(e.importingSys);
    StoreFixture.space(100L << 30);
    int asked = net.asked.size();
    start();
    finish();
    assertEquals("下好的又下了一遍", asked, net.asked.size());
  }

  @Test public void leftoverAfterImportIsNotOfferedAgain() throws Exception {
    start();
    finish();
    // 导入完、删下载包之前被杀
    dir().mkdirs();
    Files.write(new File(dir(), "JOB").toPath(), ("{\"id\":\"" + x.id + "\",\"sha256\":\"" + x.sha256 + "\"}").getBytes());
    Files.write(new File(dir(), "archive").toPath(), net.zip);
    open();
    assertNull(e.gsi.entry);
    assertFalse(dir().exists());
  }

  @Test public void halfOfAnotherFileIsThrownAway() throws Exception {
    dir().mkdirs();
    Files.write(new File(dir(), "archive").toPath(), new byte[1000]);
    for (String job : new String[] {"{\"id\":\"" + x.id + "\",\"sha256\":\"00\"}", "{\"id\":\"gone\",\"sha256\":\"00\"}", "", "{"}) {
      dir().mkdirs();
      Files.write(new File(dir(), "JOB").toPath(), job.getBytes());
      open();
      assertNull(e.gsi.entry);
      assertFalse(dir().exists());
    }
  }

  @Test public void termsAndSpaceComeFirst() throws Exception {
    assertTrue(e.gsi.start(x), e.gsi.start(x).contains("条款"));
    assertEquals(0, net.asked.size());
    e.gsi.agree(x);
    assertTrue(e.gsi.agreed(real.find("google-BP3A.250905.014-gms")));  // 同一个安卓版本是同一份条款
    assertFalse(e.gsi.agreed(real.find("google-UQ1A.231205.015-aosp")));
    assertTrue(e.gsi.agreed(real.find("trebledroid-16-ci-20250617-plain")));
    StoreFixture.space((1L << 30) + 600_000);  // 放得下解开的系统，放不下「下载包 + 系统」
    assertTrue(e.gsi.start(x), e.gsi.start(x).contains("手机空间不够"));
    assertFalse(e.gsi.active);
    e.downloading = true;
    assertTrue(e.gsi.start(x).contains("Android 14 原版"));
    e.downloading = false;
    e.importingSys = true;
    assertTrue(e.gsi.start(x).contains("正在导入"));
    e.importingSys = false;
  }

  @Test public void deleteAllTakesTheHalfDownloadToo() throws Exception {
    net.hangAfter = 65_536;
    start();
    until(() -> have() == 65_536);
    assertTrue(GsiDownloads.usedBytes(e.store) >= 65_536);
    e.gsi.pause();
    until(() -> !e.gsi.active);
    e.gsi.doneEntry = x;
    e.gsi.doneId = "g1";
    e.store.deleteAll();
    e.gsi.forget();
    assertFalse(dir().exists());
    assertNull(e.gsi.entry);
    assertNull(e.gsi.doneEntry);
    assertNull(e.gsi.doneId);
  }

  @Test public void importedBytesAreTheImageInside() throws Exception {
    start();
    finish();
    try (FileInputStream in = new FileInputStream(e.store.gsis().get(0).system())) {
      in.skip(1080);
      assertEquals(0x53, in.read());
      assertEquals(0xef, in.read());
    }
  }
}
