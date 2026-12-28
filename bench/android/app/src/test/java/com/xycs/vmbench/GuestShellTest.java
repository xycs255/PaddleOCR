package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
  private String shell = "sh";

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("gsh").toFile();
    sh = new GuestShell(base, new GuestShell.Io() {
      @Override public void send(String line) {
        sent.add(line);
        if (dead) return;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/\\.run/([0-9a-f]{8})/go\\.sh").matcher(line);
        try {
          if (m.find()) new ProcessBuilder("setsid", shell, new File(base, ".run/" + m.group(1) + "/go.sh").getPath()).start();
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

  private String lineGroup;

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
    ProcessBuilder pb = new ProcessBuilder("sh", "-c", (lineGroup == null ? GuestShell.line("0123abcd") : GuestShell.line("0123abcd", lineGroup)).replace("/mnt/vmshare/.run", base.getPath() + "/.run"));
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

  // ---- 自动脚本让路 ----

  /** 手机上的 sh 是 mksh；机器上没有就只测 sh */
  private static List<String> shells() {
    List<String> l = new ArrayList<>(java.util.Arrays.asList("sh", "bash"));
    if (new File("/usr/bin/mksh").exists()) l.add("mksh");
    return l;
  }

  private GuestShell.Res how(String script, GuestShell.How how) throws Exception {
    try (GuestShell.Task t = sh.open()) {
      return t.exec(script, 10_000, null, how);
    }
  }

  /** 平常的那一种：控制台那行、go.sh 和 v174 一字不差 */
  @Test public void plainIsWordForWordAsBefore() throws Exception {
    String go = "cd \"${0%/*}\" || exit 1\necho $$ >pid.tmp\nmv pid.tmp pid\n(. ./cmd) </dev/null >out 2>err\necho $? >rc.tmp\nmv rc.tmp rc\n";
    assertEquals(go, GuestShell.go(GuestShell.How.PLAIN, "x"));
    String line = "su 0 sh -c 'mkdir -p /mnt/vmshare; N=\"nsenter --mount=/proc/1/ns/mnt --\"; $N true || N=; setsid $N sh -c \"grep -q \\\" /mnt/vmshare hostfs \\\" /proc/mounts || mount -t hostfs none /mnt/vmshare; "
        + "exec sh /mnt/vmshare/.run/0123abcd/go.sh 2>/dev/null\" </dev/null >/dev/null &'";
    assertEquals(line, GuestShell.line("0123abcd"));
    GuestShell.Res r = sh.run("cat ../*/go.sh; ls", 10_000);
    assertEquals(go + "cmd\nerr\ngo.sh\nout\npid", r.outText());
    assertEquals(-1, r.cpuMs);
    r = how("true", GuestShell.How.COUNT);
    for (String l : sent) assertFalse("只记账的也不换组", l.contains("cpuctl"));
    assertTrue(r.cpuMs >= 0 && !r.low);
  }

  @Test public void lowJoinsTheBackgroundGroup() throws Exception {
    File g = new File(base, "tasks");
    sh.group = g.getPath();
    for (String s : shells()) {
      shell = s;
      Files.write(g.toPath(), new byte[0]);
      GuestShell.Res r = how("echo out; echo bad >&2; exit 7", GuestShell.How.LOW);
      assertEquals(s, "7 out bad", r.rc + " " + r.outText() + " " + r.errText());
      assertTrue(s, r.low);
      assertEquals("没有份额那个文件", 0, r.back + r.top);
      assertEquals(s, "0\n", new String(Files.readAllBytes(g.toPath()), StandardCharsets.UTF_8));
    }
    String l = sent.get(sent.size() - 1);
    assertTrue(l, l.startsWith("su 0 sh -c '{ echo 0 >" + g + " && _low=1; } 2>/dev/null; mkdir -p "));
    assertTrue(GuestShell.line("0123abcd", GuestShell.GROUP).length() < 1000);
  }

  /** 两组各分多少，跟着记账一起带回来：后台组不比前台低就没让出什么 */
  @Test public void theSharesOfTheGroups() throws Exception {
    File bg = new File(base, "background"), top = new File(base, "top-app");
    assertTrue(bg.mkdirs() && top.mkdirs());
    sh.group = bg + "/tasks";
    Files.write(new File(bg, "cpu.shares").toPath(), "512\n".getBytes());
    Files.write(new File(top, "cpu.shares").toPath(), "4096\n".getBytes());
    for (String s : shells()) {
      shell = s;
      GuestShell.Res r = how("exit 4", GuestShell.How.LOW);
      assertEquals(s, "4 true 512 4096", r.rc + " " + r.low + " " + r.back + " " + r.top);
      assertTrue(s, r.cpuMs >= 0);
      r = how("true", GuestShell.How.COUNT);
      assertEquals(s, 0, r.back + r.top);
    }
  }

  /** 没有那一组、写不进（目录；写的时候才出错的）：照样跑完，不多说一个字 */
  @Test public void lowWithoutTheGroupStillRuns() throws Exception {
    for (String s : shells()) for (String g : new String[] {base + "/none/tasks", base.getPath(), "/dev/full"}) {
      shell = s;
      sh.group = g;
      GuestShell.Res r = how("echo out; exit 3", GuestShell.How.LOW);
      assertEquals(s + g, "3 out ", r.rc + " " + r.outText() + " " + r.errText());
      assertFalse(s + g, r.low);
      assertTrue(s + g, r.cpuMs >= 0);
      Process p = new ProcessBuilder(s, "-c", "{ echo 0 >" + g + " && _low=1; } 2>/dev/null; echo on").redirectErrorStream(true).start();
      assertEquals("on\n", new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /** 控制台那一行带上换组以后，引号还是配对的 */
  @Test public void theLowConsoleLineParses() throws Exception {
    File g = new File(base, "tasks");
    lineGroup = g.getPath();
    runConsoleLine("exit 1");
    assertEquals("0\n", new String(Files.readAllBytes(g.toPath()), StandardCharsets.UTF_8));
  }

  @Test public void theCpuOfTheScriptIsCounted() throws Exception {
    for (String s : shells()) {
      shell = s;
      GuestShell.Res r = how("sh -c 'i=0; while [ $i -lt 300000 ]; do i=$((i+1)); done'", GuestShell.How.COUNT);
      assertTrue(s + r.cpuMs, r.cpuMs >= 20 && r.cpuMs < 10_000);
      // 记账的那个文件写不了：结果照样回来
      r = how("mkdir cpu; exit 5", GuestShell.How.LOW);
      assertEquals(s, 5, r.rc);
      assertEquals(s, -1, r.cpuMs);
    }
    assertEquals(63_130, GuestShell.cpuMs("0m00.01s 0m00.02s\n1m02.10s 0m01.00s\n"));  // mksh
    assertEquals(1_006, GuestShell.cpuMs("0m0.000000s 0m0.001000s\n0m1.000000s 0m0.005000s\n"));  // dash
    for (String bad : new String[] {"", "low=1\n", "0m0.1s 0m0.1s\n", "user 0.1\nsys 0.2", "0m0,01s 0m0,01s\n0m0,01s 0m0,01s"}) assertEquals(bad, -1, GuestShell.cpuMs(bad));
  }

  /** 让着跑的等得久一半：等它开始、等它做完都是 */
  @Test public void lowGetsMoreTime() throws Exception {
    sh.group = base + "/none";
    try (GuestShell.Task t = sh.open()) {
      assertEquals(0, t.exec("sleep 1.1", 1000, null, GuestShell.How.LOW).rc);
      t.exec("sleep 1.1", 1000, null, GuestShell.How.COUNT);
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("已停止"));
    }
  }

  @Test public void theBill() {
    GuestShell.Bill b = new GuestShell.Bill();
    assertNull(b.total());
    GuestShell.Res r = new GuestShell.Res(0, new byte[0], new byte[0]);
    r.cpuMs = 40;
    r.low = true;
    assertEquals("自动脚本：复看 Wi-Fi，到桌面后 12.1 秒，用时 0.6 秒，CPU 40 毫秒", b.add("复看 Wi-Fi", 12_100, 600, r, true));
    r.low = false;
    assertTrue(b.add("复看 Wi-Fi", 0, 0, r, true).endsWith("CPU 40 毫秒，没能放进后台组"));
    assertTrue(b.add("连 Wi-Fi", 0, 0, r, false).endsWith("CPU 40 毫秒"));
    r.cpuMs = -1;
    assertTrue(b.add("连 Wi-Fi", 0, 0, r, false).endsWith("CPU 没读到"));
    assertTrue(b.add("连 Wi-Fi", 0, 0, null, true).endsWith("没做完"));
    String t = b.total();
    assertTrue(t, t.startsWith("自动脚本：到桌面 60 秒里一共 5 次，CPU 120 毫秒（复看 Wi-Fi 2 次 80、连 Wi-Fi 3 次 40），其中 2 次没读到。这是下限"));
    assertFalse("不能被当成出错行", VmEngine.ERR_LINE.matcher(t).find());
    r.back = 512;
    r.top = 4096;
    b.add("复看 Wi-Fi", 0, 0, r, true);
    assertTrue(b.total(), b.total().contains("其中 3 次没读到；后台组的份额 512、前台应用的 4096。这是下限"));
    r.back = r.top = 1024;
    b.add("复看 Wi-Fi", 0, 0, r, true);
    b.add("连 Wi-Fi", 0, 0, null, false);
    assertTrue(b.total(), b.total().contains("；后台组的份额 1024、前台应用的 1024（不比前台低，让不出多少）。这是下限"));
    b.begin();
    assertNull(b.total());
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
