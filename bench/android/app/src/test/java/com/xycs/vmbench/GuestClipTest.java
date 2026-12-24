package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ClipData;
import com.xycs.vmclip.FakeGuest;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 剪贴板同步整条线：宿主这一半接真的助手代码（在本进程的线程里跑），只有系统剪贴板服务是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GuestClipTest {
  private File base, dir;
  private FakeGuest g;
  private GuestClip clip;
  private volatile Object vm = new Object();
  private volatile String busy;
  /** 助手起不来 / 起的次数 */
  private volatile boolean broken;
  /** 助手起不来，也不说为什么 */
  private volatile boolean silent;
  private volatile int boots;
  private Thread helper;
  private final List<String> phone = java.util.Collections.synchronizedList(new ArrayList<>());

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("gclip").toFile();
    dir = new File(base, ".clip");
    g = new FakeGuest(base);
    clip = new GuestClip(base, new GuestClip.Io() {
      @Override public Object session() { return vm; }
      @Override public String busy() { return busy; }
      @Override public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("vmclip\\.Main \\$S ([0-9a-f]+) ").matcher(script);
        if (!m.find()) throw new AssertionError(script);
        boots++;
        if (broken) Files.write(new File(dir, "log").toPath(), "Exception\n\tat x\nError: could not find class\n".getBytes(StandardCharsets.UTF_8));
        else if (!silent) helper = FakeGuest.boot(dir, m.group(1));
        return new GuestShell.Res(0, new byte[0], new byte[0]);
      }
      @Override public void helper(File dst) throws IOException { Files.write(dst.toPath(), new byte[] {1}); }
      @Override public void toPhone(String text, boolean secret) { phone.add((secret ? "s:" : "") + text); }
      @Override public void ready() {}
      @Override public void changed() {}
    });
    clip.pollMs = 10;
    clip.helloMs = 300;
    clip.ackMs = 1500;
    clip.retryMs = 20;
    clip.lingerPolls = 20;
  }

  @After public void tearDown() throws Exception {
    clip.gone();
    if (helper != null) helper.join(5000);
    g.settle();
    VmStore.deleteTree(base);
  }

  private static void until(String what, Callable<Boolean> c) throws Exception {
    for (int i = 0; i < 1000; i++) {
      if (c.call()) return;
      Thread.sleep(5);
    }
    fail("没等到：" + what);
  }

  private void on() throws Exception {
    clip.start();
    until("连通", () -> clip.state == GuestClip.ON);
  }

  private static ClipData text(String s) {
    return ClipData.newPlainText("", s);
  }

  @Test public void bothDirectionsAndNothingIsLeftOnDisk() throws Exception {
    on();
    clip.push("手机上的 'x'\n第二行", true);
    until("进虚拟机", () -> "手机上的 'x'\n第二行".equals(g.text()));
    until("说了传过", () -> clip.note != null && clip.note.contains("手机 → 虚拟机，12 字"));
    g.settle();
    g.copy(text("虚拟机里的"));
    until("到手机", () -> !phone.isEmpty());
    until("说了传过", () -> clip.note.contains("虚拟机 → 手机，5 字"));
    assertEquals("[虚拟机里的]", phone.toString());
    assertFalse(clip.noteBad);
    until("正文删掉", () -> !new File(dir, "h2g").exists() && !new File(dir, "g2h").exists() && !new File(dir, "g2h.in").exists());
  }

  @Test public void stopMakesTheHelperLeave() throws Exception {
    on();
    clip.stop();
    until("关掉", () -> clip.state == GuestClip.OFF);
    helper.join(5000);
    assertFalse(helper.isAlive());
    assertFalse(new File(dir, "session").exists());
    clip.push("x", false);  // 关了以后不送
    Thread.sleep(50);
    assertNull(g.text());
    on();
    assertEquals(2, boots);
  }

  @Test public void offThenOnAgainQuicklyStaysOn() throws Exception {
    for (int i = 0; i < 20; i++) {
      on();
      clip.stop();
      if (i % 2 == 1) Thread.sleep(i);
      clip.start();
      until("又连通", () -> clip.state == GuestClip.ON);
      Thread.sleep(40);
      assertEquals(GuestClip.ON, clip.state);
      clip.push("n" + i, false);
      String want = "n" + i;
      until("还能传", () -> want.equals(g.text()));
    }
  }

  @Test public void vmStopEndsEverythingAndRebootStartsFresh() throws Exception {
    on();
    vm = null;
    clip.gone();
    assertEquals(GuestClip.OFF, clip.state);
    assertFalse(dir.exists());
    Thread.sleep(100);
    assertFalse("停了以后又把目录写回来了", dir.exists());
    helper.join(5000);
    assertFalse(helper.isAlive());
    vm = new Object();
    on();
    assertEquals(2, boots);
  }

  @Test public void neverStartedShowsWhyAfterRetries() throws Exception {
    broken = true;
    clip.start();
    until("报失败", () -> clip.state == GuestClip.FAILED);
    assertEquals(3, boots);
    assertTrue(clip.why, clip.why.contains("Error: could not find class"));
    broken = false;
    on();  // 点「重试」
    assertNull(clip.why);
  }

  @Test public void deadHelperIsRestarted() throws Exception {
    clip.deadPolls = 20;
    on();
    helper.interrupt();
    until("重起", () -> boots == 2 && clip.state == GuestClip.ON);
    clip.push("again", false);
    until("还能传", () -> "again".equals(g.text()));
  }

  @Test public void waitsForOtherWorkInTheGuest() throws Exception {
    busy = "正在测速，等它结束";
    clip.start();
    until("说在等", () -> busy.equals(clip.why));
    assertEquals(0, boots);
    busy = null;
    until("连通", () -> clip.state == GuestClip.ON);
  }

  @Test public void pasteWithoutSyncStartsAHelperThenLetsItGo() throws Exception {
    g.clip = text("原来的");
    String[] seen = {null};
    assertTrue(clip.paste("你好", () -> seen[0] = g.text()));
    assertEquals("你好", seen[0]);
    g.settle();
    assertEquals("原来的", g.text());
    assertTrue(clip.paste("再来", () -> seen[0] = g.text()));
    assertEquals("连着输不该再起一次", 1, boots);
    until("自己退", () -> clip.state == GuestClip.OFF);
    helper.join(5000);
    assertFalse(helper.isAlive());
    assertTrue(phone.toString(), phone.isEmpty());
  }

  @Test public void syncedTextWaitsUntilThePasteIsDone() throws Exception {
    on();
    g.copy(text("原来的"));
    g.settle();
    clip.paste("输入", () -> {
      clip.push("手机新复制的", false);
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
      assertEquals("粘贴前被换掉了", "输入", g.text());
    });
    until("之后再传", () -> "手机新复制的".equals(g.text()));
    assertEquals("[原来的]", phone.toString());
  }

  @Test public void failedPasteKeyStillGivesTheClipboardBack() throws Exception {
    g.clip = text("原来的");
    try {
      clip.paste("x你", () -> { throw new IOException("粘贴键没按成"); });
      fail();
    } catch (IOException e) {
      assertEquals("粘贴键没按成", e.getMessage());
    }
    assertEquals("原来的", g.text());
  }

  @Test public void pasteFailuresSayWhy() throws Exception {
    busy = "正在测速，等它结束";
    try {
      clip.paste("你", () -> fail());
      fail();
    } catch (IOException e) {
      assertEquals(busy, e.getMessage());
    }
    busy = null;
    broken = true;
    try {
      clip.paste("你", () -> fail());
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("could not find class"));
    }
    broken = false;
    g.refuseWrites = true;
    try {
      clip.paste("你", () -> fail());
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("不让写"));
    }
    vm = null;
    clip.gone();
    try {
      clip.paste("你", () -> fail());
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("虚拟机停了"));
    }
  }

  @Test public void vmStoppingMidPasteFails() throws Exception {
    try {
      clip.paste("你", () -> {
        vm = null;
        clip.gone();
      });
    } catch (IOException e) {
      fail("键已经按了，只是放不回去：" + e);
    }
    assertEquals(GuestClip.OFF, clip.state);
  }

  @Test public void tooLongAndEmptyAreNotSent() throws Exception {
    on();
    clip.push("", false);
    clip.push(new String(new char[GuestClip.MAX + 1]).replace('\0', 'a'), false);
    assertTrue(clip.note, clip.noteBad && clip.note.contains("太长"));
    Thread.sleep(50);
    assertNull(g.text());
    String max = new String(new char[GuestClip.MAX]).replace('\0', '字');
    clip.push(max, false);
    until("上限以内能传", () -> max.equals(g.text()));
  }

  /** 起助手的脚本真的在 sh 里跑一遍：拷 jar、补环境变量、参数 */
  @Test public void launchScriptSetsUpTheEnvironment() throws Exception {
    File bin = new File(base, "bin");
    bin.mkdirs();
    dir.mkdirs();
    Files.write(new File(dir, "vmclip.jar").toPath(), "JAR".getBytes(StandardCharsets.UTF_8));
    Files.write(new File(base, "classpath").toPath(), "export BOOTCLASSPATH /apex/a.jar:/system/b.jar\nexport SYSTEMSERVERCLASSPATH /x.jar\n".getBytes(StandardCharsets.UTF_8));
    // 安卓 10、11：没有上面那个文件，在 /init.environ.rc 里
    File rc = new File(base, "init.environ.rc");
    File x = new File(bin, "app_process");
    Files.write(x.toPath(), "#!/bin/sh\necho \"$BOOTCLASSPATH|$CLASSPATH|$*|$(cat $CLASSPATH)\"\n".getBytes(StandardCharsets.UTF_8));
    x.setExecutable(true);
    String s = GuestClip.script("abc123").replace("/mnt/vmshare", base.getPath()).replace("/data/local/tmp", base.getPath())
        .replace("/data/system/environ", base.getPath()).replace("/init.environ.rc", rc.getPath());
    for (int i = 0; i < 3; i++) {
      boolean env = i < 2;
      if (i == 1) {
        assertTrue(new File(base, "classpath").delete());
        Files.write(rc.toPath(), "on early-init\n    export ANDROID_ROOT /system\n    export BOOTCLASSPATH /apex/a.jar:/system/b.jar\n".getBytes(StandardCharsets.UTF_8));
      }
      if (i == 2) assertTrue(rc.delete());
      ProcessBuilder pb = new ProcessBuilder("sh", "-c", new String(s.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
      pb.environment().put("PATH", bin.getPath() + ":" + System.getenv("PATH"));
      pb.environment().remove("BOOTCLASSPATH");
      assertEquals(env ? 0 : 1, pb.start().waitFor());
    }
    File log = new File(dir, "log");
    until("起来了", () -> log.length() > 0);
    Thread.sleep(50);
    String jar = base.getPath() + "/vmclip.jar";
    assertEquals("/apex/a.jar:/system/b.jar|" + jar + "|/system/bin --nice-name=vmclip com.xycs.vmclip.Main " + dir.getPath() + " abc123|JAR",
        new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8).trim());
  }

  @Test public void waitingForTheHelperCanBeCancelled() throws Exception {
    long t0 = System.nanoTime();
    int[] n = new int[1];
    clip.helloMs = 60_000;
    silent = true;
    try {
      clip.paste("你", () -> fail(), () -> {
        if (++n[0] > 3) throw new GuestShell.Cancelled();
      });
      fail();
    } catch (GuestShell.Cancelled e) {
      assertTrue(System.nanoTime() - t0 < 10_000_000_000L);
    }
  }
}
