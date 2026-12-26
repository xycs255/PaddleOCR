package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RomWhyTest {
  @Rule public final TemporaryFolder dir = new TemporaryFolder();

  private String why(String... lines) throws Exception {
    File f = dir.newFile();
    Files.write(f.toPath(), Arrays.asList(lines), StandardCharsets.UTF_8);
    return RomWhy.of(Collections.singletonList(f));
  }

  private static String l(int s, int pid, String rest) {
    return String.format("12-26 14:56:%02d.738  %4d  %4d %s", s, pid, pid, rest);
  }

  /** 第一次真机启动的样子：七次都是同一句，ART 打的几百行和「signal 6」不再说一遍 */
  @Test public void theSameAbortIsOneLine() throws Exception {
    String t = why(
        l(1, 491, "F MediaProfiles: frameworks/av/media/libmedia/MediaProfiles.cpp:1582 CHECK((fp = fopen(xml, \"r\"))) failed."),
        l(1, 491, "F app_process64: runtime.cc:714] Runtime aborting..."),
        l(1, 491, "F app_process64: runtime.cc:714]   native: #08 pc 0007e388  /system/lib64/libmedia.so"),
        "--------- beginning of crash",
        l(1, 491, "F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 491 (main), pid 491 (main)"),
        l(6, 937, "F MediaProfiles: frameworks/av/media/libmedia/MediaProfiles.cpp:1582 CHECK((fp = fopen(xml, \"r\"))) failed."),
        l(6, 937, "F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 937 (main), pid 937 (main)"),
        l(7, 629, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 629 (reader), pid 629 (minidumpreader)"),
        l(7, 1044, "F DEBUG   : signal 11 (SIGSEGV)"),
        l(8, 552, "W ServiceManagerCppClient: Waited one second for activity (is service started?)"),
        l(9, 552, "I ServiceManagerCppClient: Waiting for service 'activity' on '/dev/binder'..."));
    assertEquals(RomWhy.TITLE + "\n"
        + "14:56:01 起 2 次（最后 14:56:06） MediaProfiles：frameworks/av/media/libmedia/MediaProfiles.cpp:1582 CHECK((fp = fopen(xml, \"r\"))) failed.\n"
        + "14:56:07 minidumpreader：线程 reader，signal 11 (SIGSEGV)\n"
        + "14:56:08 起 2 次（最后 14:56:09） 在等服务 activity（pid 552）\n", t);
  }

  /** Java 的：系统进程的排在应用前面，带最里面那个原因 */
  @Test public void javaCrashesKeepTheInnermostCause() throws Exception {
    String t = why(
        l(1, 900, "E AndroidRuntime: FATAL EXCEPTION: main"),
        l(1, 900, "E AndroidRuntime: Process: com.android.systemui, PID: 900"),
        l(1, 900, "E AndroidRuntime: java.lang.NullPointerException: x"),
        l(1, 900, "E AndroidRuntime: \tat a.B.c(B.java:1)"),
        l(2, 700, "E System  : ******************************************"),
        l(2, 700, "E System  : ************ Failure starting system services"),
        l(2, 700, "E System  : java.lang.RuntimeException: Failed to start service com.android.server.X: onStart threw an exception"),
        l(2, 700, "E System  : \tat com.android.server.SystemServiceManager.startService(SystemServiceManager.java:234)"),
        l(2, 700, "E System  : \tat com.android.server.SystemServer.run(SystemServer.java:900)"),
        l(2, 700, "E System  : \tat com.android.server.SystemServer.main(SystemServer.java:600)"),
        l(2, 700, "E System  : \tat java.lang.reflect.Method.invoke(Native Method)"),
        l(2, 700, "E System  : Caused by: java.util.NoSuchElementException"),
        l(2, 700, "E System  : \tat vendor.y.IZ.getService(IZ.java:50)"),
        l(2, 700, "E System  : \t... 4 more"),
        l(3, 700, "W Watchdog: *** WATCHDOG KILLING SYSTEM PROCESS: Blocked in handler on main thread (main)"));
    int sys = t.indexOf("Failure starting system services"), dog = t.indexOf("WATCHDOG KILLING"), app = t.indexOf("com.android.systemui");
    assertTrue(t, sys > 0 && dog > sys && app > dog);
    assertTrue(t, t.contains("X: onStart threw") && t.contains("Caused by: java.util.NoSuchElementException") && t.contains("vendor.y.IZ.getService"));
    assertTrue(t, t.contains("NullPointerException: x\n    at a.B.c(B.java:1)"));
    assertFalse(t, t.contains("****") || t.contains("4 more"));
  }

  /** 桌面反复崩：每次都是新进程，时间要对得上；异常信息有几行时，调用栈和原因不能丢 */
  @Test public void anAppThatKeepsCrashing() throws Exception {
    String[] a = new String[24];
    for (int i = 0; i < 4; i++) {
      int s = new int[] {1, 20, 40, 55}[i], pid = new int[] {1500, 2210, 3105, 4020}[i];
      a[i * 6] = l(s, pid, "E AndroidRuntime: FATAL EXCEPTION: main");
      a[i * 6 + 1] = l(s, pid, "E AndroidRuntime: Process: com.x.launcher, PID: " + pid);
      a[i * 6 + 2] = l(s, pid, "E AndroidRuntime: java.lang.RuntimeException: first line");
      a[i * 6 + 3] = l(s, pid, "E AndroidRuntime: second line");
      a[i * 6 + 4] = l(s, pid, "E AndroidRuntime: \tat a.B.c(B.java:1)");
      a[i * 6 + 5] = l(s, pid, "E AndroidRuntime: Caused by: java.lang.Error: real");
    }
    String t = why(a);
    assertTrue(t, t.contains("14:56:01 起 4 次（最后 14:56:55）") && t.contains("PID: 1500"));
    assertTrue(t, t.contains("first line\n    at a.B.c(B.java:1)\n    Caused by: java.lang.Error: real") && !t.contains("second line"));
  }

  /** 系统服务里有一个没起来，系统会先接着开，过一阵才在别处崩：真正的原因是前面那句 */
  @Test public void aServiceThatDidNotStart() throws Exception {
    String t = why(
        l(1, 832, "W SystemServer: ***********************************************"),
        l(1, 832, "E SystemServer: BOOT FAILURE making dynamic filter service ready"),
        l(1, 832, "E SystemServer: java.lang.NullPointerException: Attempt to get length of null array"),
        l(1, 832, "E SystemServer: \tat com.oplus.uifirst.TpdManager.<init>(TpdManager.java:150)"),
        l(1, 832, "D SystemServerTiming: StartCrashRecoveryModule"));
    assertEquals(RomWhy.TITLE + "\n14:56:01 SystemServer：BOOT FAILURE making dynamic filter service ready\n    java.lang.NullPointerException: Attempt to get length of null array\n"
        + "    at com.oplus.uifirst.TpdManager.<init>(TpdManager.java:150)\n", t);
  }

  /** 一次 JNI 中止打几十行，只算一条，不把别的挤掉；说过原因的只免掉 signal 6 */
  @Test public void oneAbortWithManyLines() throws Exception {
    String[] a = new String[63];
    for (int i = 0; i < 60; i++) a[i] = l(1, 700, "F system_server: java_vm_ext.cc:594] " + (i == 0 ? "JNI DETECTED ERROR IN APPLICATION: x" : "    at a.B.m" + i + "(B.java)"));
    a[60] = l(1, 700, "F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 700 (main), pid 700 (system_server)");
    a[61] = l(2, 800, "F Foo: 不致命的一句");
    a[62] = l(2, 800, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR) in tid 801 (android.display), pid 800 (system_server)");
    String t = why(a);
    assertTrue(t, t.contains("system_server：java_vm_ext.cc:594] JNI DETECTED ERROR IN APPLICATION: x\n    at a.B.m1(B.java)"));
    assertTrue(t, t.length() < 1500 && !t.contains("signal 6") && t.contains("线程 android.display，signal 11 (SIGSEGV)"));
  }

  /** 日志是虚拟机写的：再怪也要很快看完，内存不能没有边 */
  @Test(timeout = 20_000) public void oddLogsStayCheap() throws Exception {
    File f = dir.newFile();
    try (java.io.Writer w = Files.newBufferedWriter(f.toPath())) {
      String sp = " ".repeat(3900);
      for (int i = 0; i < 1500; i++) w.write(l(1, 1, "E " + sp) + "\n");
      w.write(l(1, 1, "E AndroidRuntime: FATAL EXCEPTION: main") + "\n");
      for (int i = 0; i < 9000; i++) w.write(l(1, 1, "E AndroidRuntime: Process: " + "x".repeat(200)) + "\n");
      for (int i = 0; i < 8000; i++) w.write(sp);
    }
    String t = RomWhy.of(Collections.singletonList(f));
    assertTrue(t, t.contains("FATAL EXCEPTION: main") && t.length() < 2000);
  }

  @Test public void nothingToSayIsEmptyAndLongIsCut() throws Exception {
    assertEquals("", why("", "乱七八糟", l(1, 1, "I init: ok")));
    assertEquals("", RomWhy.of(Collections.singletonList(new File(dir.getRoot(), "none"))));
    String[] a = new String[300];
    for (int i = 0; i < a.length; i++) a[i] = l(i % 60, 100 + i, "F T: 第" + (char) ('一' + i) + "种".repeat(40));
    String t = why(a);
    assertTrue(t.length() < RomWhy.MAX + 100);
    assertTrue(t, t.contains(" 种没放，在完整日志里）"));
  }
}
