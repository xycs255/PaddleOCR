package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 客户机请求 / 应答通道：控制台换成「看到那一行就在本机 sh 里跑 go.sh」，测转义、结果、超时、取消、虚拟机停了 */
public class GuestShellTest {
  private File base;
  private final List<String> sent = new ArrayList<>();
  private volatile Object session = new Object();
  private boolean dead;
  private GuestShell sh;

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("gsh").toFile();
    sh = new GuestShell(base, new GuestShell.Io() {
      @Override public void send(String line) {
        sent.add(line);
        if (dead) return;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/\\.run/([0-9a-f]{8})/go\\.sh").matcher(line);
        try {
          if (m.find()) new ProcessBuilder("setsid", "sh", new File(base, ".run/" + m.group(1) + "/go.sh").getPath()).start();
          else if (line.contains("kill -9")) new ProcessBuilder("sh", "-c", line.substring("su 0 sh -c '".length(), line.lastIndexOf('\''))).start().waitFor();
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      }

      @Override public Object session() {
        return session;
      }
    });
    sh.pollMs = 10;
  }

  @After public void tearDown() {
    VmStore.deleteTree(base);
  }

  @Test public void returnsRcOutErr() throws Exception {
    GuestShell.Res r = sh.run("echo 你好; echo bad >&2; exit 7".replace("你好", GuestShell.raw("你好")), 10_000);
    assertEquals(7, r.rc);
    assertEquals("你好", r.outText());
    assertEquals("bad", r.errText());
    assertEquals(0, new File(base, ".run").list().length);  // 用完删掉
  }

  @Test public void trickyNamesSurviveAndNeverReachTheConsole() throws Exception {
    File d = new File(base, "guest dir");
    d.mkdirs();
    String[] names = {"a b.txt", "it's \"q\" $(id) `id`.txt", "中文 名.pdf", "new\nline.txt", "-rf", "tab\t;touch zz *", "back\\slash\\n", "trail ", "$HOME", "'"};
    for (String n : names) {
      try (GuestShell.Task t = sh.open()) {
        Files.write(t.file("f0").toPath(), n.getBytes(StandardCharsets.UTF_8));
        GuestShell.Res r = t.exec("cat f0 > " + GuestShell.sq(GuestShell.raw(d.getPath() + "/" + n)), 10_000, null);
        assertEquals(n + r.errText(), 0, r.rc);
      }
      // 读回来也经脚本：测试 JVM 的文件名编码可能是 ASCII，Java 这边打不开中文名
      GuestShell.Res back = sh.run("cat " + GuestShell.sq(GuestShell.raw(d.getPath() + "/" + n)), 10_000);
      assertArrayEquals(n.getBytes(StandardCharsets.UTF_8), back.out);
    }
    for (String l : sent) {
      assertTrue(l, l.matches("[\\x20-\\x7e]+"));
      assertFalse(l, l.contains("guest dir") || l.contains("txt"));
      assertTrue("控制台一行太长", l.length() < 1000);
    }
  }

  /** 真的把那一行交给 sh 解析一遍：引号配对、su / nsenter / mount 换成假的 */
  @Test public void consoleLineParses() throws Exception {
    // 和 toybox 0.8.9 一样：-t 的数取不到，只有直接给路径才行
    runConsoleLine("[ \"$1 $2\" = '--mount=/proc/1/ns/mnt --' ] || { echo 'nsenter: /proc/0/ns/mnt: No such file or directory' >&2; exit 1; }; echo ns >> "
        + base.getPath() + "/ns; shift 2; exec \"$@\"");
    assertEquals(2, Files.readAllLines(new File(base, "ns").toPath()).size());  // 试一次，正式一次
  }

  /** 进不了 pid 1 的挂载空间（没有 nsenter、被拒绝）：留在现在的空间，脚本照样要跑 */
  @Test public void consoleLineRunsWithoutNsenter() throws Exception {
    runConsoleLine("exit 1");
  }

  private void runConsoleLine(String nsenter) throws Exception {
    File d = new File(base, ".run/0123abcd");
    d.mkdirs();
    Files.write(new File(d, "go.sh").toPath(), ("echo ran > " + base.getPath() + "/mark\n").getBytes(StandardCharsets.UTF_8));
    File bin = new File(base, "bin");
    bin.mkdirs();
    String[][] fake = {{"su", "shift; exec \"$@\""}, {"nsenter", nsenter},
        {"mkdir", "exit 0"}, {"mount", "exit 0"}, {"grep", "[ \"$2\" = ' /mnt/vmshare hostfs ' ] && echo ok > " + base.getPath() + "/grepok; exit 0"}};
    for (String[] f : fake) {
      File x = new File(bin, f[0]);
      Files.write(x.toPath(), ("#!/bin/sh\n" + f[1] + "\n").getBytes(StandardCharsets.UTF_8));
      x.setExecutable(true);
    }
    ProcessBuilder pb = new ProcessBuilder("sh", "-c", GuestShell.line("0123abcd").replace("/mnt/vmshare/.run", base.getPath() + "/.run"));
    pb.environment().put("PATH", bin.getPath() + ":" + System.getenv("PATH"));
    pb.start().waitFor();
    for (int i = 0; i < 200 && !new File(base, "mark").exists(); i++) Thread.sleep(20);
    assertTrue(new File(base, "mark").exists());
    assertTrue(new File(base, "grepok").exists());
  }

  @Test public void busyConsoleTimesOutAndLateStartDoesNothing() throws Exception {
    dead = true;
    sh.startTimeoutMs = 100;
    try {
      sh.run("echo x", 10_000);
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("控制台没有响应"));
    }
    assertEquals(0, new File(base, ".run").list().length);
  }

  @Test public void timeoutAndCancelKillTheScript() throws Exception {
    File mark = new File(base, "late");
    for (boolean cancel : new boolean[] {false, true}) {
      try (GuestShell.Task t = sh.open()) {
        int[] n = {0};
        t.exec("sleep 0.5; echo x > " + GuestShell.sq(mark.getPath()), cancel ? 10_000 : 200, () -> {
          if (cancel && ++n[0] > 10) throw new GuestShell.Cancelled();
        });
        fail();
      } catch (IOException e) {
        assertEquals(cancel, e instanceof GuestShell.Cancelled);
      }
    }
    Thread.sleep(700);
    assertFalse(mark.exists());
  }

  @Test public void vmStoppedFailsPending() throws Exception {
    dead = true;
    new Thread(() -> {
      try {
        Thread.sleep(150);
      } catch (InterruptedException ignored) {
      }
      session = null;
    }).start();
    try {
      sh.run("echo x", 10_000);
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("虚拟机停了"));
    }
    try {
      sh.open();
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage().contains("没在运行"));
    }
  }

  @Test public void quoting() {
    assertEquals("'a'\\''b'", GuestShell.sq("a'b"));
    assertEquals("中文", GuestShell.show(GuestShell.raw("中文")));
    try {
      GuestShell.sq("a\0b");
      fail();
    } catch (IllegalArgumentException ignored) {
    }
  }
}
