package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 虚拟机转屏：脚本真的交给 sh 跑，cmd 换成一个记住状态的假命令；测记号、顺序、失败、换了一次开机 */
public class GuestRotationTest {
  private File base;
  private volatile Object session = new Object();
  private volatile IOException broken;
  /** 命令发出去之前跑（看记号是不是已经记好了） */
  private volatile Runnable before;
  private final Map<String, String> marks = new HashMap<>();
  private GuestRotation r;
  private int runs, api;

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("rot").toFile();
    // 状态：fixed、mode（free / lock N）；bad 文件存在就当不认识命令
    write("cmd", "#!/bin/sh\ncd " + base.getPath() + "\n[ \"$1\" = window ] || exit 9\n"
        + "if [ -f bad ]; then echo 'Unknown command: '$2; exit 255; fi\n"
        + "case \"$2\" in\n fixed-to-user-rotation) echo $3 >fixed;;\n"
        + " user-rotation) if [ -z \"$3\" ]; then cat mode; elif [ -f nolock ] && [ \"$3 $4\" = 'lock 1' ]; then echo no >&2; exit 1; else shift 2; echo \"$@\" >mode; fi;;\n"
        // 安卓 10、11 的写法：没有 default，也问不了
        + " set-fix-to-user-rotation) case $3 in enabled) echo $3 >fixed;; disabled) echo default >fixed;; *) exit 8;; esac;;\n"
        + " set-user-rotation) shift 2; case \"$1\" in free) echo free >mode;; lock) echo \"$@\" >mode;; *) exit 8;; esac;;\n"
        + " *) exit 9;; esac\n");
    write("settings", "#!/bin/sh\n[ \"$*\" = 'get --user 0 system accelerometer_rotation' ] || exit 9\ngrep -q free " + base.getPath() + "/mode && echo 1 || echo 0\n");
    new File(base, "settings").setExecutable(true);
    new File(base, "cmd").setExecutable(true);
    write("mode", "free\n");
    write("fixed", "default\n");
    r = new GuestRotation(new GuestRotation.Guest() {
      @Override public Object session() {
        return session;
      }

      @Override public int api() {
        return api;
      }

      @Override public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        runs++;
        if (before != null) before.run();
        if (broken != null) throw broken;
        try {
          ProcessBuilder pb = new ProcessBuilder("sh", "-c", "(" + script + "\n)");
          pb.environment().put("PATH", base.getPath() + ":" + System.getenv("PATH"));
          pb.redirectOutput(new File(base, "out")).redirectError(new File(base, "err"));
          int rc = pb.start().waitFor();
          return new GuestShell.Res(rc, Files.readAllBytes(new File(base, "out").toPath()), Files.readAllBytes(new File(base, "err").toPath()));
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
    }, new GuestRotation.Marks() {
      @Override public String get(String vm) {
        return marks.get(vm);
      }

      @Override public void put(String vm, String was) {
        if (was == null) marks.remove(vm);
        else marks.put(vm, was);
      }
    }, () -> {});
    r.retryMs = 5;
  }

  @After public void tearDown() {
    VmStore.deleteTree(base);
  }

  private void write(String n, String s) throws IOException {
    Files.write(new File(base, n).toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  private String read(String n) throws IOException {
    return new String(Files.readAllBytes(new File(base, n).toPath()), StandardCharsets.UTF_8).trim();
  }

  private String set(boolean on) throws Exception {
    CountDownLatch l = new CountDownLatch(1);
    String[] why = {null};
    r.set("a", on, w -> {
      why[0] = w;
      l.countDown();
    });
    assertTrue(l.await(20, TimeUnit.SECONDS));
    return why[0];
  }

  private void idle() throws Exception {
    for (int i = 0; i < 1000 && r.busy(); i++) Thread.sleep(5);
    assertFalse(r.busy());
  }

  @Test public void thereAndBackRestoresTheOldMode() throws Exception {
    for (String old : new String[] {"free", "lock 0"}) {
      write("mode", old + "\n");
      before = () -> assertNotNull(marks.get("a"));  // 先记再动手
      assertNull(set(true));
      assertTrue(r.landscape());
      assertEquals("lock 1", read("mode"));
      assertEquals("enabled", read("fixed"));
      assertNull(set(false));
      assertFalse(r.landscape());
      assertEquals(old, read("mode"));
      assertEquals("default", read("fixed"));
      assertTrue(marks.isEmpty());
    }
  }

  /** 安卓 10、11：命令名不一样，别的都一样 */
  @Test public void oldCommandNames() throws Exception {
    write("cmd", read("cmd").replace("case \"$2\" in\n fixed-to", "case \"$2\" in\n new-fixed-to").replace("\n user-rotation)", "\n new-user-rotation)") + "\n");
    api = 30;
    for (String mode : new String[] {"free", "lock 0"}) {
      write("mode", mode + "\n");
      assertNull(set(true));
      assertEquals("lock 1", read("mode"));
      assertEquals("enabled", read("fixed"));
      assertNull(set(false));
      assertEquals(mode, read("mode"));
      assertEquals("default", read("fixed"));
    }
    api = 31;
    assertNotNull("12 起是新名字", set(true));
  }

  @Test public void portraitWhenAlreadyPortraitDoesNotTouchTheGuest() throws Exception {
    assertNull(set(false));
    assertEquals(0, runs);
  }

  @Test public void leavingRightAfterAskingEndsUpright() throws Exception {
    r.set("a", true, null);
    r.set("a", false, null);
    assertTrue(r.busy());
    idle();
    assertFalse(r.landscape());
    assertEquals("free", read("mode"));
    assertTrue(marks.isEmpty());
  }

  @Test public void systemWithoutTheCommandSaysSoAndStaysPortrait() throws Exception {
    write("bad", "");
    String why = set(true);
    assertTrue(why, why.contains("不认转屏命令") && why.contains("Unknown command"));
    assertFalse(r.landscape());
    assertTrue(marks.isEmpty());
  }

  @Test public void halfDoneIsUndone() throws Exception {
    write("nolock", "");
    assertNotNull(set(true));
    assertEquals("default", read("fixed"));
    assertFalse(r.landscape());
  }

  @Test public void noAnswerKeepsTheMarkUntilItIsReallyBack() throws Exception {
    broken = new IOException("虚拟机的控制台没有响应");
    assertEquals("虚拟机的控制台没有响应", set(true));
    idle();
    assertFalse(r.landscape());
    assertNotNull(marks.get("a"));  // 不知道转没转成：留到下次开机
    broken = null;
    write("mode", "lock 1\n");
    write("fixed", "enabled\n");
    session = new Object();
    r.onBooted("a");
    idle();
    assertEquals("lock 0", read("mode"));
    assertEquals("default", read("fixed"));
    assertTrue(marks.isEmpty());
  }

  @Test public void onlyTheMarkedVmIsRestoredAtBoot() throws Exception {
    marks.put("b", "lock");
    r.onBooted("a");
    idle();
    assertEquals(0, runs);
  }

  @Test public void aNewBootIsNoLongerLandscapeButRemembered() throws Exception {
    assertNull(set(true));
    session = new Object();
    assertFalse(r.landscape());
    session = null;
    assertFalse(r.landscape());
    assertEquals("虚拟机没在运行", set(false));
    assertEquals("free", marks.get("a"));
    assertEquals("虚拟机没在运行", set(true));
  }

  @Test public void poweringOffTurnsBackFirst() throws Exception {
    assertEquals("", r.beforePowerOff());
    assertNull(set(true));
    String pre = r.beforePowerOff();
    ProcessBuilder pb = new ProcessBuilder("sh", "-c", pre + "echo reboot >" + base.getPath() + "/off");
    pb.environment().put("PATH", base.getPath() + ":" + System.getenv("PATH"));
    pb.start().waitFor();
    assertEquals("lock 0", read("mode"));
    assertEquals("reboot", read("off"));
    assertFalse(r.landscape());
    assertNotNull(marks.get("a"));  // 没来得及落盘的话，下次开机再转一次
  }
}
