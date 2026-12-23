package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 系统镜像：断点续传、自动重试、暂停取消，以及「新的全好了才换上」在任何一步断掉都不丢旧的 */
public class AndroidImageTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();
  private File dir, fresh, old;
  private final List<String> steps = new ArrayList<>(), waits = new ArrayList<>();
  private AndroidImage im;

  @Before public void setUp() {
    AndroidImage.pause = false;
    dir = new File(tmp.getRoot(), "android14");
    fresh = new File(tmp.getRoot(), "android14.new");
    old = new File(tmp.getRoot(), "android14.old");
  }

  private AndroidImage make(FakeImage f) throws Exception {
    im = new AndroidImage(dir);
    if (f != null) f.into(im);
    return im;
  }

  private DownloadRetry.Env env() {
    return new DownloadRetry.Env() {
      @Override public boolean stopped() { return AndroidImage.pause; }
      @Override public long have() { return im.downloaded(); }
      @Override public void broke(String why, int secs) { waits.add(why + "/" + secs); }
      @Override public void waiting(String why, int secs, int tryNo) {}
      @Override public void sleepSecond() {}
    };
  }

  private void install() throws Exception {
    im.install((w, d, t) -> { if (steps.isEmpty() || !steps.get(steps.size() - 1).equals(w)) steps.add(w); }, env());
  }

  /** 摆一份看着完整的镜像，内容是 mark */
  private static void full(File d, String mark) throws IOException {
    d.mkdirs();
    for (String p : AndroidImage.PARTS) Files.write(new File(d, p + ".img").toPath(), mark.getBytes());
    Files.write(new File(d, "READY").toPath(), "v".getBytes());
  }

  private static String mark(AndroidImage im) throws IOException {
    return new String(Files.readAllBytes(im.part("system").toPath()));
  }

  @Test public void installsBesideTheOldOneThenSwaps() throws Exception {
    full(dir, "old");
    FakeImage f = new FakeImage(7);
    make(f);
    install();
    assertEquals(Arrays.asList("下载", "校验", "拆包"), steps);
    assertTrue(im.pending());
    assertEquals("old", mark(im));  // 换上之前旧的还在用
    im.commit();
    assertFalse(im.pending());
    assertTrue(im.ready());
    for (int i = 0; i < AndroidImage.PARTS.length; i++) {
      byte[] b = Files.readAllBytes(im.part(AndroidImage.PARTS[i]).toPath());
      assertEquals((FakeImage.PART_SECTORS + 8) * 512, b.length);  // 含末尾零填充的那段
      assertEquals((byte) (7 + i), b[0]);
      assertArrayEquals(new byte[8 * 512], Arrays.copyOfRange(b, FakeImage.PART_SECTORS * 512, b.length));
    }
    assertFalse(new File(dir, "image.zip").exists());
    im.dropOld();
    assertFalse(old.exists());
  }

  @Test public void networkDropResumesWhereItStopped() throws Exception {
    FakeImage f = new FakeImage(1);
    f.script.addAll(Arrays.asList(100_000, 50_000, -503));
    make(f);
    install();
    assertEquals(Arrays.asList(0L, 100_000L, 150_000L, 150_000L), f.asked);
    // 每次都有新数据，等待时间从头数；服务器忙的那次没有新数据，往后排
    assertEquals(Arrays.asList("网络断了/5", "网络断了/5", "下载服务器现在忙（HTTP 503）/15"), waits);
    assertTrue(im.pending());
  }

  @Test public void loginPageDoesNotWipeThePartialDownload() throws Exception {
    FakeImage f = new FakeImage(1);
    f.script.add(100_000);
    make(f);
    try {
      im.install((w, d, t) -> f.portal = true, env());
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("公共 Wi-Fi"));
    }
    assertEquals(100_000, im.downloaded());
    f.portal = false;
    install();
    assertTrue(im.pending());
  }

  @Test public void serverIgnoringRangeStartsOverCorrectly() throws Exception {
    FakeImage f = new FakeImage(1);
    f.script.add(100_000);
    f.ignoreRange = true;
    make(f);
    install();
    assertTrue(im.pending());
  }

  @Test public void notFoundIsNotRetried() throws Exception {
    FakeImage f = new FakeImage(1);
    f.script.add(-404);
    make(f);
    try {
      install();
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("404"));
    }
    assertEquals(1, f.asked.size());
  }

  @Test public void damagedDownloadIsThrownAwayAndOldStays() throws Exception {
    full(dir, "old");
    FakeImage f = new FakeImage(1);
    make(f);
    im.zipSha1 = "00";
    try {
      install();
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("校验对不上"));
    }
    assertEquals(0, im.downloaded());
    assertTrue(im.ready());
    assertFalse(im.pending());
  }

  @Test(timeout = 20_000) public void pauseWorksEvenWhenNoDataComes() throws Exception {
    FakeImage f = new FakeImage(1);
    f.hangAfter = 65_536;
    make(f);
    String[] end = {null};
    Thread t = new Thread(() -> {
      try {
        install();
      } catch (Exception e) {
        end[0] = e.getMessage();
      }
    });
    t.start();
    while (im.downloaded() < 65_536) Thread.sleep(5);
    im.stop();
    t.join();
    assertEquals("已暂停", end[0]);
    assertEquals(65_536, im.downloaded());
    assertTrue(waits.isEmpty());
    AndroidImage.pause = false;
    f.hangAfter = -1;
    install();
    assertEquals(65_536L, (long) f.asked.get(1));
    assertTrue(im.pending());
  }

  @Test public void cancelDuringUnpackStopsAndKeepsOld() throws Exception {
    full(dir, "old");
    make(new FakeImage(1));
    try {
      im.install((w, d, t) -> { if (w.equals("拆包")) AndroidImage.pause = true; }, env());
      fail();
    } catch (DownloadRetry.Stopped expected) {
    }
    im.discardPartial();
    assertFalse(fresh.exists());
    assertEquals("old", mark(im));
  }

  // ---- 换目录的每一步之后断电，再打开 App ----

  @Test public void killedBeforeSwap() throws Exception {
    full(dir, "old");
    full(fresh, "new");
    assertEquals("new", mark(make(null)));
    assertFalse(fresh.exists() || old.exists());
  }

  @Test public void killedBetweenTheTwoRenames() throws Exception {
    full(old, "old");
    full(fresh, "new");
    assertEquals("new", mark(make(null)));
    assertFalse(fresh.exists() || old.exists());
  }

  @Test public void killedBeforeOldWasDeleted() throws Exception {
    full(dir, "new");
    full(old, "old");
    assertEquals("new", mark(make(null)));
    assertFalse(old.exists());
  }

  @Test public void onlyOldLeftIsPutBack() throws Exception {
    full(old, "old");
    fresh.mkdirs();
    Files.write(new File(fresh, "image.zip").toPath(), new byte[10]);
    assertEquals("old", mark(make(null)));
    assertEquals(10, im.downloaded());  // 下到一半的留着
  }

  @Test public void halfUnpackedNewIsNotUsed() throws Exception {
    full(dir, "old");
    full(fresh, "new");
    new File(fresh, "READY").delete();
    assertEquals("old", mark(make(null)));
    assertFalse(im.pending());
  }

  @Test public void partialFromOlderVersionIsMovedAndContinued() throws Exception {
    dir.mkdirs();
    FakeImage f = new FakeImage(3);
    Files.write(new File(dir, "image.zip").toPath(), Arrays.copyOf(f.zip, 40_000));
    Files.write(new File(dir, "system.img").toPath(), new byte[99]);  // 拆到一半的
    make(f);
    assertEquals(40_000, im.downloaded());
    assertFalse(im.part("system").exists());
    install();
    assertEquals(40_000L, (long) f.asked.get(0));
    im.commit();
    assertTrue(im.ready());
  }
}
