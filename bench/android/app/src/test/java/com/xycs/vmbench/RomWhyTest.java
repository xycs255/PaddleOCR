package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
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
        + RomWhy.WAITS + "\n主线程等了 1.0 秒，1 回，最长 1.0 秒，14:56:08 起，pid 552：activity。系统服务还没起来，或者死了\n", t);
  }

  /** 一个应用一秒刷几百行同样的话：点它的名 */
  @Test public void whoSpins() throws Exception {
    List<String> l = new ArrayList<>();
    l.add(l(1, 800, "I am_proc_start: [0,5762,10228,com.heytap.browser,broadcast,{com.heytap.browser/x}]"));
    for (int i = 0; i < 700; i++) l.add(l(25, 5762, "I TapHttp.:  RetryAndFollowUpInterceptor isEventListenerStub:true"));
    String t = why(l.toArray(new String[0]));
    assertTrue(t, t.contains(RomWhy.SPIN + "\ncom.heytap.browser（进程 5762） 的线程 5762：14:56:25 起有 1 秒在空转，最多一秒 700 行，一共 700 行，占收到的系统日志 99%：I TapHttp."));
    assertFalse(why(l.subList(0, 400).toArray(new String[0])).contains("空转"));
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

  /** 摘要会贴到别处：异常的原文里有网址、邮箱、文件名的抹掉，调用栈照旧 */
  @Test public void whatTheAppSaidIsMasked() throws Exception {
    String[] a = new String[16];
    for (int i = 0; i < 4; i++) {
      int pid = 1500 + i;
      a[i * 4] = l(1 + i, pid, "E AndroidRuntime: FATAL EXCEPTION: main");
      a[i * 4 + 1] = l(1 + i, pid, "E AndroidRuntime: Process: com.same" + "abcx".charAt(i) + ", PID: " + pid);
      a[i * 4 + 2] = l(1 + i, pid, "E AndroidRuntime: java.lang.SecurityException: " + (i < 3 ? "mail zhang.san@example.com" : "open content://media/external/file/12 for li.si@example.com"));
      a[i * 4 + 3] = l(1 + i, pid, "E AndroidRuntime: \tat a.B.c(B.java:1)");
    }
    String t = why(a);
    assertTrue(t, t.contains("好几个应用同一句（com.samea、com.sameb、com.samec）：java.lang.SecurityException: mail ") && t.contains("com.samex, PID: 1503"));
    assertTrue(t, t.contains("SecurityException: open ") && t.contains("    at a.B.c(B.java:1)"));
    assertFalse(t, t.contains("example.com") || t.contains("zhang") || t.contains("li.si") || t.contains("content://media"));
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

  /** time、pid、tid 都由着给的一行 */
  private static String at(String time, int pid, int tid, String rest) {
    return "12-26 " + time + String.format("  %4d  %4d %s", pid, tid, rest);
  }

  private static final String W = "ServiceManagerCppClient: ", CRYPTO = "vendor.oplus.hardware.cryptoeng.ICryptoeng/default", PROJECT = "vendor.oplus.hardware.stability.oplus_project.IOplusProject/default";

  /** 按等了多久排，不按次数；主线程的在前；从 v157–v159 的真日志里裁的样子 */
  @Test public void waitsAreCountedInMilliseconds() throws Exception {
    String[] a = new String[40];
    java.util.Arrays.fill(a, "");
    int n = 0;
    a[n++] = at("19:56:09.000", 838, 838, "D SystemServerTiming: StartX");
    a[n++] = at("23:59:58.000", 838, 838, "I " + W + "Waiting for service '" + CRYPTO + "' on '/dev/binder'...");
    a[n++] = at("23:59:58.100", 838, 900, "I " + W + "Waiting for service 'package_native' on '/dev/binder'...");
    a[n++] = at("23:59:59.100", 838, 900, "I " + W + "Waiting for service 'package_native' on '/dev/binder' successful after waiting 9000ms");
    a[n++] = at("00:00:03.004", 838, 838, "W " + W + "Service " + CRYPTO + " didn't start. Returning NULL");  // 跨了半夜
    a[n++] = at("00:00:04.000", 647, 647, "I " + W + "Waiting for service '" + PROJECT + "' on '/dev/binder'...");
    a[n++] = at("00:00:09.087", 647, 647, "W " + W + "Service " + PROJECT + " didn't start. Returning NULL");
    a[n++] = at("00:00:09.088", 647, 647, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 647 (minidumpreader), pid 647 (minidumpreader)");
    for (int i = 0; i < 9; i++) a[n++] = at("00:00:10.00" + i, 249, 249, "I auditd  : avc:  denied  { find } for pid=838 uid=1000 name=vendor.qti.hardware.perf2.IPerf/default scontext=u:r:system_server:s0 tcontext=u:object_r:default_android_service:s0 tclass=service_manager permissive=1");
    for (int i = 0; i < 4; i++) a[n++] = at("00:00:11.00" + i, 249, 249, "I auditd  : avc:  denied  { find } for pid=838 uid=1000 name=vendor.x.INobodyKnows/default scontext=u:r:a:s0 tcontext=u:object_r:b:s0 tclass=service_manager permissive=1");
    a[n++] = at("00:00:12.000", 700, 701, "I " + W + "Waiting for service 'vendor.y.IOther/default' on '/dev/binder'...");
    a[n++] = at("00:00:13.000", 838, 857, "I service_manager_slow: [150,tethering]");
    String t = why(a);
    assertEquals("00:00:09 minidumpreader：线程 minidumpreader，signal 11 (SIGSEGV)", t.split("\n")[1]);
    t = t.substring(t.indexOf(RomWhy.WAITS));
    String[] l = t.split("\n");
    assertTrue(t, l[1].startsWith("主线程等了 5.1 秒，1 回，最长 5.1 秒，00:00:04 起，pid 647：IOplusProject，等完就崩了。没有机型信息服务"));
    assertTrue(t, l[2].startsWith("主线程等了 5.0 秒，1 回，最长 5.0 秒，23:59:58 起，pid 838（system_server）：ICryptoeng。没有加密引擎"));
    assertTrue(t, l[3].startsWith("等了 9.0 秒，1 回，") && l[3].contains("package_native"));
    assertTrue(t, l[4].equals("等了 150 毫秒，1 回，最长 150 毫秒，00:00:13 起，pid 838（system_server）：tethering。查一次花得久"));
    assertTrue(t, l[5].equals("00:00:12 起在等，日志里没有结果，pid 700：IOther。表里没有，只记录"));
    assertTrue(t, t.contains("\n查不到就走，不用管：IPerf 9 次\n没见过的，只记录：INobodyKnows 4 次\n"));
    assertFalse(t, t.contains("整机都慢"));
  }

  /** 有的服务也都晚到：是整机慢，不能说缺硬件 */
  @Test public void aSlowMachineIsNotMissingHardware() throws Exception {
    String[] a = new String[5];
    for (int i = 0; i < 4; i++) a[i] = l(i, 500 + i, "I " + W + "Waiting for service '" + new String[] {"statscompanion", "vendor.a.IThere/default", "package_native", PROJECT}[i] + "' on '/dev/binder' successful after waiting 1500ms");
    a[4] = l(9, 1, "I init: x");
    String t = why(a);
    assertTrue(t, t.startsWith(RomWhy.WAITS + "\n（整机都慢：4 个本来就有的服务也晚到了一秒以上"));
    assertTrue(t, t.contains("IOplusProject。等到了，只是来得晚\n") && t.contains("IThere。等到了，只是来得晚\n") && !t.contains("没有机型信息"));
    a[0] = a[1] = "";
    assertFalse(why(a).contains("整机都慢"));
  }

  private static void crash(List<String> l, int s, int pid, String pkg, String... rest) {
    l.add(l(s, pid, "E AndroidRuntime: FATAL EXCEPTION: main"));
    l.add(l(s, pid, "E AndroidRuntime: Process: " + pkg + ", PID: " + pid));
    for (String r : rest) l.add(l(s, pid, "E AndroidRuntime: " + r));
  }

  /** 整机的原因不算到应用头上：v159 里 23 个包崩了，21 个是建不出线程和被系统服务连累 */
  @Test public void wholeMachineReasonsAreNotTheAppsFault() throws Exception {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 7; i++) crash(l, 1, 3000 + i, "com.a" + (char) ('a' + i), "DeadSystemException: The system died; earlier logs will point to the root cause");
    crash(l, 2, 3100, "com.oom", "java.lang.OutOfMemoryError: pthread_create (4112KB stack) failed: Try again", "\tat java.lang.Thread.nativeCreate(Native Method)");
    for (int i = 0; i < 3; i++) crash(l, 3, 3200 + i, "com.same" + (char) ('a' + i), "java.lang.RuntimeException: Unable to create " + i, "Caused by: java.lang.IllegalStateException: one reason " + i);
    for (int i = 0; i < 2; i++) crash(l, 4, 3300 + i, "com.two" + (char) ('a' + i), "java.lang.Error: only two");
    crash(l, 5, 3400, "com.android.systemui", "java.lang.NullPointerException: own fault");
    String t = why(l.toArray(new String[0]));
    assertTrue(t, t.contains("14:56:01 起 7 次 整机的原因，不是应用自己的错：系统服务死了，跟着死的（com.aa、com.ab、com.ac、com.ad、com.ae 等 7 个）\n"));
    assertTrue(t, t.contains("起 1 次 整机的原因，不是应用自己的错：建不出线程（4112KB 栈，Try again）（com.oom）\n"));
    assertTrue(t, t.contains("起 3 次 整机的原因，不是应用自己的错：好几个应用同一句（com.samea、com.sameb、com.samec）：java.lang.IllegalStateException: one reason #\n"));
    assertTrue(t, t.contains("Process: com.twoa") && t.contains("Process: com.twob") && t.contains("Process: com.android.systemui") && t.contains("own fault"));
    // 关机以后死的不算；同一处接着写的下一次开机又算
    l.add(l(6, 838, "I ShutdownThread: Notifying thread to start shutdown longPressBehavior=1"));
    crash(l, 7, 3500, "com.after", "java.lang.Error: x");
    l.add(l(8, 1, "I init: x"));
    l.add(l(9, 838, "I boot_progress_start: 58484"));
    crash(l, 10, 3600, "com.next", "java.lang.Error: y");
    t = why(l.toArray(new String[0]));
    assertTrue(t, t.contains("（关机以后又死了 1 个，不算）") && !t.contains("com.after") && t.contains("com.next"));
  }

  /** 网页内核和隔离进程起不来的样子（v160）：要看得到为什么，还要说清死的是谁 */
  @Test public void isolatedProcessesThatNeverStart() throws Exception {
    String t = why(
        l(1, 5624, "E ZygoteServer: Exception executing zygote command: "),
        l(1, 5624, "E ZygoteServer: java.lang.NullPointerException: Attempt to get length of null array"),
        l(1, 5624, "E ZygoteServer: \tat com.android.internal.os.Zygote.specializeAppProcess(Zygote.java:500)"),
        l(1, 5624, "E ZygoteServer: \tat com.android.internal.os.Zygote.childMain(Zygote.java:900)"),
        l(2, 5624, "E ChildZygoteInit: Fatal exception:"),
        l(2, 5624, "E ChildZygoteInit: java.lang.RuntimeException: IOException during accept()"),
        l(2, 5624, "F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 5700 (Shutdown thread), pid 5624 (webview_zygote)"));
    assertTrue(t, t.contains("ZygoteServer：Exception executing zygote command:\n    java.lang.NullPointerException: Attempt to get length of null array\n    at com.android.internal.os.Zygote.specializeAppProcess"));
    assertTrue(t, t.contains("（多半是隔离进程起不来，网页内核用不了：见 android/vinit/romsoc.c") && t.contains("ChildZygoteInit：Fatal exception:\n    java.lang.RuntimeException: IOException during accept()"));
    assertTrue(t, t.contains("webview_zygote：线程 Shutdown thread，signal 6 (SIGABRT)"));
    // 不是空指针，或者空指针在别处、只是路过那个函数：都不能说是它
    for (String[] x : new String[][] {
        {"java.lang.RuntimeException: native failure", "at com.android.internal.os.Zygote.nativeSpecializeAppProcess(Native Method)", "at com.android.internal.os.Zygote.specializeAppProcess(Zygote.java:630)"},
        {"java.lang.RuntimeException: native failure", "at com.android.internal.os.Zygote.specializeAppProcess(Zygote.java:630)", "at com.android.internal.os.Zygote.childMain(Zygote.java:900)"},
        {"java.lang.NullPointerException: x", "at com.android.internal.net.NetworkUtilsInternal.setAllowNetworkingForProcess(N.java:1)", "at com.android.internal.os.Zygote.specializeAppProcess(Zygote.java:633)"}}) {
      List<String> l = new ArrayList<>(Arrays.asList(l(1, 5624, "E ZygoteServer: Exception executing zygote command: ")));
      for (String s : x) l.add(l(1, 5624, "E ZygoteServer: " + (s.startsWith("at ") ? "\t" : "") + s));
      t = why(l.toArray(new String[0]));
      assertTrue(t, t.contains("Zygote.specializeAppProcess") && !t.contains("隔离进程起不来"));
    }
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

  @Test(timeout = 20_000) public void oddWaitLinesStayCheap() throws Exception {
    String odd = why(l(1, 1, "I ServiceManagerCppClient: Waiting for service '"), l(1, 1, "I service_manager_slow: [99999999999,x]"), l(1, 1, "I service_manager_slow: []"), l(1, 1, "W ServiceManagerCppClient: Service "),
        l(1, 1, "I am_proc_start: [0,1"), l(1, 1, "I auditd  : avc:  denied  { find } for name="), "12-26 99:99:99.1  1  1 I ServiceManagerCppClient: Waiting for service '/' on '/dev/binder'...");
    assertTrue(odd, odd.length() < 300);
    File many = dir.newFile();
    try (java.io.Writer w = Files.newBufferedWriter(many.toPath())) {
      for (int i = 0; i < 60_000; i++) w.write(l(i % 60, i, "I ServiceManagerCppClient: Waiting for service 'v.I" + i + "/default' on '/dev/binder'...") + "\n");
    }
    assertTrue(RomWhy.of(Collections.singletonList(many)).length() < RomWhy.WAITS_MAX + 100);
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

  // ---- 我们缺的 ----

  private static String lacks(String t) {
    int at = t.indexOf(RomWhy.GAPS);
    return at < 0 ? "" : t.substring(at);
  }

  private static final String GONE = ": No such file or directory";

  /** 固定的几样在最前，别的按后果排：崩了、反复、只有日志；次数、是谁、多久一次。行都是编的 */
  @Test public void whatWeLackIsSortedByHarm() throws Exception {
    List<String> l = new ArrayList<>(Arrays.asList(at("10:00:00.000", 800, 800, "D SystemServerTiming: StartX"), at("10:00:00.100", 800, 801, "I am_proc_start: [0,900,1000,com.maker.batt,service,{com.maker.batt/.S}]")));
    for (int i = 0; i < 12; i++) l.add(at(String.format("10:00:%02d.000", i * 5), 900, 950, "W System.err: java.io.FileNotFoundException: /sys/class/maker/cap: open failed: ENOENT (No such file or directory)"));
    for (int i = 0; i < 10; i++) l.add(at("10:01:00.10" + i, 700, 700, "E Maker   : Failed to open /proc/maker/flag (2)" + GONE));
    for (int i = 0; i < 9; i++) l.add(at("10:01:01.00" + i, 700, 700, "E Maker   : open /dev/maker12345 error[Permission denied]"));
    l.add(at("10:01:02.000", 710, 711, "E Maker   : cannot open /dev/maker_sync" + GONE));
    l.add(at("10:01:02.900", 710, 711, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR) in tid 711 (worker), pid 710 (makerd)"));
    l.add(at("10:01:03.000", 720, 721, "E Maker   : cannot open /dev/maker_late" + GONE));
    l.add(at("10:01:04.100", 720, 721, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR) in tid 721 (worker), pid 720 (makerd)"));  // 隔了一秒多：不算它
    l.add(at("10:01:05.000", 730, 730, "E AndroidRuntime: FATAL EXCEPTION: main"));
    l.add(at("10:01:05.000", 730, 730, "E AndroidRuntime: java.lang.RuntimeException: /sys/maker/x: open failed: EINVAL (Invalid argument)"));
    l.add(at("10:01:06.000", 800, 802, "E libpsi  : /proc/pressure/memory write failed for psi stall type 'some'; errno=22"));
    l.add(at("10:01:06.000", 500, 500, "E Hwc     : executeDisplayCommandSetBrightness: display:0 failed with:Unsupported"));
    l.add(at("10:01:06.000", 500, 500, "E Fx-JNI  : AudioEffect initCheck failed -3"));
    l.add(at("10:01:06.000", 501, 501, "E         : [Limit] cmd [/system/bin/ip link add ifb0 numtxqueues 1 type ifb] failed"));
    l.add(at("10:01:07.000", 502, 502, "E Maker   : /dev/input/event7: Function not implemented"));
    l.add(at("10:01:07.000", 502, 502, "E Maker   : /dev/input/event8: Function not implemented"));
    l.add(at("10:01:07.000", 502, 502, "E Maker   : /dev/maker_op: Operation not supported on transport endpoint"));
    String t = lacks(why(l.toArray(new String[0])));
    String[] r = t.split("\n");
    assertEquals(t, "内存压力触发器登记不了（um_psi_any）：1 次，system_server，只看到日志", r[1]);
    assertEquals(t, "没有 /dev/maker_sync：1 次，标签 Maker，一秒内那个线程就崩了", r[5]);
    assertEquals(t, "参数不认 /sys/maker/x：1 次，标签 AndroidRuntime，一秒内那个线程就崩了", r[6]);
    assertEquals(t, "没有 /sys/class/maker/cap：12 次，com.maker.batt，平均 5 秒一次", r[7]);
    assertEquals(t, "没有 /proc/maker/flag：10 次，标签 Maker，平均不到 1 秒一次", r[8]);
    assertEquals(t, "没做 /dev/input/eventN：2 次，标签 Maker，只看到日志", r[9]);
    for (String s : new String[] {"没有 /dev/maker_late：1 次，标签 Maker，只看到日志", "调亮度（底座的画面合成不收）：1 次", "声音效果（找不到那个效果）：1 次",
        "ifb 网卡（按应用限速）：1 次，只看到日志", "不支持 /dev/maker_op：1 次"}) assertTrue(s + "\n" + t, t.contains("\n" + s));
    assertEquals(t, "没权限（多半是系统规则不许，不是缺）：1 种，不列。", r[12]);
    assertEquals(t, 1 + 12, r.length);
    assertFalse(t, t.contains("见上一节") || t.contains("静音"));
  }

  /** 用户看「那行没了」就当修好了：固定的几样不管次数多少、别的有几百种，都要看得到。跟踪点合成一种 */
  @Test public void theFixedOnesAreNeverPushedOut() throws Exception {
    String psi = "E libpsi  : /proc/pressure/memory write failed for psi stall type 'some'; errno=22", want = "\n内存压力触发器登记不了（um_psi_any）：2 次，标签 libpsi，只看到日志\n";
    List<String> l = new ArrayList<>();
    for (int i = 0; i < 40; i++) for (int k = 0; k < 8; k++) l.add(l(1, 700, "E stats: open /sys/kernel/tracing/events/grp_" + (char) ('a' + i % 26) + "/ev" + i + "/id" + GONE));
    l.add(l(2, 880, psi));
    l.add(l(3, 880, psi));
    String t = lacks(why(l.toArray(new String[0])));
    assertTrue(t, t.contains(want) && t.contains("\n没有 /sys/kernel/tracing/events/…/id：320 次，标签 stats，平均不到 1 秒一次\n"));
    assertEquals(t, 3, t.split("\n").length);
    l.add(l(4, 700, "E stats: open /sys/kernel/debug/tracing/events/x/enable" + GONE));
    assertTrue(lacks(why(l.toArray(new String[0]))).contains("没有 /sys/kernel/debug/tracing/events/…/enable：1 次"));
    // 别的种类已经记满、每种都比它多，也挤不掉；别的照样最多 12 行
    l.clear();
    for (int i = 0; i < 500; i++) for (int k = 0; k < 3; k++) l.add(l(1, 700, "E T: open /dev/m" + (char) ('a' + i / 26) + (char) ('a' + i % 26) + GONE));
    l.add(l(2, 880, psi));
    l.add(l(3, 880, psi));
    l.add(l(3, 500, "E Hwc     : executeDisplayCommandSetBrightness: display:0 failed with:Unsupported"));
    t = lacks(why(l.toArray(new String[0])));
    assertTrue(t, t.contains(want) && t.contains("\n调亮度（底座的画面合成不收）：1 次"));
    assertEquals(t, RomWhy.GAPS_ROWS, t.split("\n没有 ").length - 1);
    assertTrue(t, t.contains("（还有 388 种以上没放）"));
  }

  private static String v166(String time, int pid, int tid, String rest) {
    return at(time, pid, tid, rest).replaceFirst("12-26", "12-27");
  }

  /** 按电源键、找网络助手的那几行，是 v166 真机日志的原文 */
  @Test public void thePowerKeyAndTheServiceWeStopped() throws Exception {
    String start = v166("12:55:17.173", 826, 1006, "E system_server: [theia_saupwk] start saupwkProcessKey"), power = "按电源键要等 5 秒", nas = "网络助手的服务";
    List<String> key = Arrays.asList(start,
        v166("12:55:17.173", 826, 1006, "E system_server: [theia_saupwk] prepare send key event by hidl"),
        v166("12:55:17.174", 826, 1006, "I " + W + "Waiting for service '" + PROJECT + "' on '/dev/binder'..."),
        v166("12:55:22.181", 826, 1006, "W " + W + "Service " + PROJECT + " didn't start. Returning NULL"),
        v166("12:55:22.181", 826, 1006, "E system_server: [theia_saupwk] start saupwkProcessKey"));
    String none = "E OplusNetworkStackManager: initService mNetworkStackService is null, try again in 10s";
    List<String> net = Arrays.asList(v166("12:53:20.131", 826, 1140, none), v166("12:53:58.515", 1707, 1707, none), v166("12:54:04.259", 1186, 1186, none),
        v166("12:54:14.283", 1186, 1186, "I service_manager_slow: [14,oplusnetworkstack]"));
    List<String> all = new ArrayList<>(net);
    all.addAll(key);
    String whole = why(all.toArray(new String[0])), t = lacks(whole);
    assertTrue(t, t.contains("\n按电源键要等 5 秒（去找没有的诊断服务）：1 次，标签 system_server，只看到日志\n"));
    assertTrue(t, t.contains("\n网络助手的服务（那个应用我们停了，一直有人找）：3 次，标签 OplusNetworkStackManager，只看到日志\n"));
    assertEquals(t, 4, t.split("\n").length);  // 标题、这两行、「见上一节」
    assertTrue(whole, whole.contains("\n等了 5.0 秒，1 回，最长 5.0 秒，12:55:17 起，pid 826：IOplusProject。没有机型信息服务"));
    for (String s : whole.split("\n")) if (s.contains("不用管")) assertFalse(s, s.contains(nas) || s.contains("oplusnetworkstack"));
    // 每个按键都有的那句、开关生效时的那句，都不算没修好；后一句是从公开包的库里抄的，真机日志里还没有
    String skipped = v166("12:55:17.173", 826, 1006, "E system_server: [theia_saupwk] test return, don't write POWERKEY_InputReaderProcessKey");
    for (String[] x : new String[][] {{start}, {skipped}, {start, skipped}}) assertFalse(why(x).contains(power));
    // 同一个标签说别的不算。第三句这份日志里没有，是编的
    for (String s : new String[] {"OplusNetworkStackManager first new!", "registerTcpCallback nsc com.oplus.server.wifi.OplusWifiRepairRestore$1@145c02c", "registerTcpScoreChange start!"})
      assertFalse(s, why(v166("12:53:20.131", 826, 1140, "E OplusNetworkStackManager: " + s)).contains(nas));
    // 只给人看：「自己试」那一份，有没有这几行都一样
    List<String> without = up(1);
    without.addAll(dies(2, 845, 1297, "com.oplus.gesture", GESTURE, "create service", NOTYET));
    for (int i = 0; i < 2; i++) without.addAll(key.subList(2, 4));
    List<String> with = new ArrayList<>(without);
    for (int i = 0; i < 12; i++) {
      with.add(key.get(1));
      with.addAll(net.subList(0, 3));
    }
    com.xycs.vmbench.rom.RomTrial.Boot a = look(without), b = look(with);
    assertEquals(1, a.waits.size());
    assertEquals(1, a.crashes.size());
    assertEquals(all(a), all(b));
  }

  /** 给「自己试」的那一份，每一样都写出来 */
  private static String all(com.xycs.vmbench.rom.RomTrial.Boot b) {
    return seen(b) + b.waits + b.aborts + b.sysDied + b.runs + b.zygote + b.evidence;
  }

  private String often(String... times) throws Exception {
    String[] l = new String[times.length];
    for (int i = 0; i < l.length; i++) l[i] = at(times[i], 700, 700, "E T: open /dev/m" + GONE);
    String t = lacks(why(l));
    return t.substring(t.indexOf("标签 T，") + 5, t.indexOf('\n', t.indexOf("标签 T，")));
  }

  /** 隔得越开不能写得越密 */
  @Test public void howOftenIsNotUpsideDown() throws Exception {
    String[] rare = new String[12], burst = new String[24], night = new String[12];
    for (int i = 0; i < 12; i++) {
      rare[i] = String.format("%02d:%02d:00.000", 10 + i * 15 / 60, i * 15 % 60);
      burst[2 * i] = rare[i];
      burst[2 * i + 1] = rare[i].substring(0, 6) + "04.000";
      night[i] = i < 6 ? "23:59:" + (i * 10 + "0").substring(0, 2) + ".000" : "00:00:" + ((i - 6) * 10 + "0").substring(0, 2) + ".000";
    }
    assertEquals("每次都隔 10 分钟以上", often(rare));
    assertEquals("分 12 阵，隔 10 分钟以上，一阵里平均 4 秒一次", often(burst));
    assertEquals("平均 10 秒一次", often(night));  // 跨了半夜
    // 几个线程的行没排好，早了几毫秒：不是隔了一天
    assertEquals("平均不到 1 秒一次", often("10:00:00.005", "10:00:00.003", "10:00:00.006", "10:00:00.004", "10:00:00.007", "10:00:00.005", "10:00:00.008", "10:00:00.006", "10:00:00.009", "10:00:00.007"));
  }

  /** 没权限的东西是有的：系统服务自己碰到、跟着就崩的才列；别的只说几种，不挤掉真的缺的 */
  @Test public void deniedIsNotMissing() throws Exception {
    List<String> l = new ArrayList<>(Arrays.asList(l(1, 800, "D SystemServerTiming: StartX")));
    for (int i = 0; i < 30; i++) for (int k = 0; k < 20; k++) l.add(l(1, 900, "E App: /proc/net/x" + (char) ('a' + i % 26) + i + ": open failed: EACCES (Permission denied)"));
    l.add(l(2, 800, "E T: open /dev/maker_a: Permission denied"));
    l.add(l(2, 901, "E T: open /dev/maker_b" + GONE));
    l.add(l(2, 902, "E T: open /dev/maker_c: Permission denied"));
    l.add(l(2, 902, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR) in tid 902 (w), pid 902 (w)"));
    assertEquals(RomWhy.GAPS + "\n没权限 /dev/maker_c：1 次，标签 T，一秒内那个线程就崩了\n没权限 /dev/maker_a：1 次，system_server，只看到日志\n没有 /dev/maker_b：1 次，标签 T，只看到日志\n"
        + "没权限（多半是系统规则不许，不是缺）：30 种，不列。\n", lacks(why(l.toArray(new String[0]))));
  }

  /** 别人起的名字、硬件的序列号不进摘要 */
  @Test public void namesInsidePathsAreHidden() throws Exception {
    String[][] all = {{"/dev/input/by-id/usb-JohnSmith_SN12ab34", "/dev/input/by-id/…"}, {"/dev/disk/by-uuid/ab-cd/x", "/dev/disk/by-uuid/…"}, {"/dev/shm/JohnSmith.db", "/dev/shm/…"}, {"/dev/socket/maker_sock", "/dev/socket/maker_sock"}};
    for (String[] x : all) {
      String t = lacks(why(l(1, 900, "E T: " + x[0] + GONE)));
      assertEquals("没有 " + x[1] + "：1 次，标签 T，只看到日志", t.split("\n")[1]);
    }
  }

  /** 进程没了跟着没的、路径里有别人东西的、不是这几个目录的，都不收；没有就没有这一节 */
  @Test public void thingsThatAreNotGaps() throws Exception {
    List<String> l = new ArrayList<>();
    for (String p : new String[] {"/sys/fs/cgroup/apps/uid_10123/pid_4567/cgroup.kill", "/proc/4567", "/proc/4567/stat", "/dev/block/by-name/reserve9", "/sys/x/NO_SUCH_THING", "/data/data/com.x/files/dev/z", "/storage/emulated/0/张三 /dev/z",
        "/data/a /proc/z", "/vendor/dev/z", "x/proc/z", "/sys", "/proc/"}) l.add(l(1, 900, "E T: open " + p + GONE));
    l.add(l(1, 900, "E T: open /sys/fine ok"));
    l.add("[   3.9] init: Unable to write to file '/proc/sys/maker'" + GONE);  // 内核日志
    l.add(l(2, 838, "I ShutdownThread: Notifying thread to start shutdown longPressBehavior=1"));
    l.add(l(3, 900, "E T: open /sys/after" + GONE));
    assertEquals("", why(l.toArray(new String[0])));
    // 名字里的邮箱照样打码
    assertEquals("没有 /dev/aa：1 次，标签 <EMAIL>，只看到日志", lacks(why(l(1, 700, "E someone@example.com: open /dev/aa" + GONE))).split("\n")[1]);
    // 「自己试」用的那份不数
    assertEquals("", seen(look(l)));
  }

  /** 种类、行数、字数都有上限；静音那句只在真的没有它的日志、又查过它时才说 */
  @Test(timeout = 20_000) public void theListIsBounded() throws Exception {
    File f = dir.newFile();
    String wait = l(1, 700, "I service_manager_slow: [150,vendor.oplus.hardware.performance.IPerformance/default]") + "\n", big = "/" + "a".repeat(98);
    try (java.io.Writer w = Files.newBufferedWriter(f.toPath())) {
      w.write(wait);
      for (int i = 0; i < 40_000; i++) w.write(l(i % 60, i, "E T" + i + ": /dev/" + Integer.toString(i, 36).replaceAll("\\d", "z") + "_x" + (char) ('a' + i % 26) + big + GONE) + "\n");
      for (int i = 0; i < 800; i++) w.write(l(1, 1, "E T: " + "/dev/".repeat(780) + " ENOENT") + "\n");
    }
    String t = lacks(RomWhy.of(Collections.singletonList(f)));
    assertTrue(t.length() + "", t.length() <= RomWhy.GAPS_MAX && t.contains(" 种以上没放）\n缺的服务见上一节。\n性能服务的日志在减负时是静音的"));
    java.util.regex.Matcher left = java.util.regex.Pattern.compile("（还有 (\\d+) 种以上没放）").matcher(t);
    assertTrue(t, left.find());
    assertEquals(400, Integer.parseInt(left.group(1)) + t.split("\n没有 ").length - 1);  // 只记 400 种
    for (String s : t.split("\n")) assertTrue(s, !s.startsWith("没有 ") || s.indexOf('：') <= 103);
    String[] a = new String[21];
    for (int i = 0; i < 20; i++) a[i] = l(1, 900, "E T: /dev/m" + (char) ('a' + i) + GONE);
    a[20] = "";
    t = lacks(why(a));
    assertEquals(t, 1 + RomWhy.GAPS_ROWS + 1, t.split("\n").length);
    assertTrue(t, t.endsWith("（还有 8 种没放）\n"));
    a[20] = wait.trim();
    a[19] = l(1, 700, "E PerformanceManager: Failed to get performance hal service");
    assertFalse(why(a).contains("静音"));
    a[19] = "";
    assertTrue(why(a).contains("静音"));
  }

  // ---- 系统服务死了：缺的是什么 ----

  private static List<String> systemDies(int s, String... why) {
    List<String> l = up(1);
    l.add(l(s, 845, "E AndroidRuntime: *** FATAL EXCEPTION IN SYSTEM PROCESS: main"));
    for (String w : why) l.add(l(s, 845, "E AndroidRuntime: " + w));
    return l;
  }

  @Test public void theMissingThingIsNamed() throws Exception {
    String npe = "java.lang.NullPointerException: Attempt to invoke virtual method 'void com.oplus.uifirst.TpdManager.x()' on a null object reference", node = "java.io.FileNotFoundException: /sys/maker/cpu3/id: open failed: ENOENT (No such file or directory)";
    String[][] all = {
        {"BPF 写不进：uid_permission_chunk_map", "（内核给小缓存补货慢，补丁 0144）", "java.lang.IllegalStateException: Failed to update uid permission chunk map", "Caused by: android.system.ErrnoException: nativeWriteToMapEntry failed: ENOMEM (Out of memory)"},
        {"BPF 写不进", "（内核给小缓存补货慢，补丁 0144）", "android.system.ErrnoException: nativeWriteToMapEntry failed: ENOMEM (Out of memory)"},
        {"BPF 写不进：map_maker_x", "", "java.lang.IllegalStateException: Cannot open /sys/fs/bpf/net_shared/map_maker_x."},
        {"建不出线程", "（4112KB 栈，Try again）", "java.lang.OutOfMemoryError: pthread_create (4112KB stack) failed: Try again"},
        {"没有 cpufreq 目录", "（补丁 0143）", npe}, {"没有 cpufreq 目录", "（补丁 0143）", "java.lang.IllegalArgumentException: x", "\tat com.maker.Y.getCpuClusters(Y.java:1)"},
        {"没有 /sys/maker/cpuN/id", "", node}};
    for (String[] x : all) {
      List<String> l = systemDies(2, Arrays.copyOfRange(x, 2, x.length));
      l.addAll(dies(3, 845, 1297, "com.oplus.gesture", GESTURE, "create service", NOTYET));
      assertEquals("1 system_server / " + x[0] + "\n1 com.oplus.gesture com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService " + x[0] + "以后\n", seen(look(l)));
      String t = why(l.toArray(new String[0]));
      assertTrue(t, t.contains("    （我们缺的：" + x[0] + x[1] + "）\n"));
    }
    // 整机的原因，但不是我们缺功能：别写成缺
    String t0 = why(systemDies(2, "android.database.sqlite.SQLiteFullException: database or disk is full (code 13 SQLITE_FULL)").toArray(new String[0]));
    assertTrue(t0, t0.contains("    （磁盘满了，不是缺东西：先清出空间）\n") && !t0.contains("我们缺的"));
    t0 = why(systemDies(2, "java.lang.RuntimeException: x", "Caused by: android.os.DeadSystemException").toArray(new String[0]));
    assertTrue(t0, t0.contains("DeadSystemException") && !t0.contains("我们缺的") && !t0.contains("（系统服务死了"));
    // 应用自己读不到节点就崩、自己碰到那个类：还是算应用的，「自己试」要能停它
    for (String w : new String[] {npe, node, "java.io.FileNotFoundException: /proc/maker: open failed: ENOENT (No such file or directory)"}) {
      List<String> l = up(1);
      l.addAll(dies(2, 845, 1297, "com.oplus.gesture", GESTURE, "create service", w));
      assertEquals("1 com.oplus.gesture com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService null\n", seen(look(l)));
      assertFalse(why(l.toArray(new String[0])).contains("（我们缺的："));
    }
    // 只是一个服务没起来，系统还在往下开；读的是已经没了的进程：都不能说缺
    List<String> l = up(1);
    l.add(l(2, 845, "E SystemServer: BOOT FAILURE making X ready"));
    l.add(l(2, 845, "E SystemServer: " + node));
    assertEquals("", seen(look(l)));
    assertEquals("1 system_server / null\n", seen(look(systemDies(2, node.replace("/sys/maker/cpu3/id", "/proc/1234/stat")))));
    // 栈的大小不一样也是同一件事
    l = new ArrayList<>();
    for (int i = 0; i < 2; i++) crash(l, 2 + i, 3000 + i, "com.t" + (char) ('a' + i), "java.lang.OutOfMemoryError: pthread_create (" + (1040 + i * 8) + "KB stack) failed: Try again");
    String t = why(l.toArray(new String[0]));
    assertTrue(t, t.contains("起 2 次 整机的原因，不是应用自己的错：建不出线程（1040KB 栈，Try again）（com.ta、com.tb）"));
  }

  // ---- 给「自己试」用的那一份 ----

  private com.xycs.vmbench.rom.RomTrial.Boot look(List<String> lines) throws Exception {
    File f = dir.newFile();
    Files.write(f.toPath(), lines, StandardCharsets.UTF_8);
    return RomWhy.look(Collections.singletonList(f));
  }

  /** 系统服务起来：zygote 485，系统服务 845 */
  private static List<String> up(int s) {
    return new ArrayList<>(Arrays.asList(l(s, 485, "I boot_progress_start: 5481"), l(s, 485, "D Zygote  : System server process 845 has been created")));
  }

  private static List<String> dies(int s, int by, int pid, String proc, String comp, String kind, String why) {
    return Arrays.asList(
        l(s, by, "I am_proc_start: [0," + pid + ",1000," + proc + ",service,{" + comp + "}]"),
        l(s, pid, "E AndroidRuntime: FATAL EXCEPTION: main"),
        l(s, pid, "E AndroidRuntime: Process: " + proc + ", PID: " + pid),
        l(s, pid, "E AndroidRuntime: java.lang.RuntimeException: Unable to " + kind + " " + comp.replace("/.", ".").substring(comp.replace("/.", ".").lastIndexOf('/') + 1) + ": " + why),
        l(s, pid, "E AndroidRuntime: \tat android.app.ActivityThread.handleCreateService(ActivityThread.java:5000)"),
        l(s, pid, "E AndroidRuntime: Caused by: " + why));
  }

  private static final String GESTURE = "com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService", NOTYET = "java.lang.IllegalStateException: not available until after user (id 0) is unlocked";

  private static String seen(com.xycs.vmbench.rom.RomTrial.Boot b) {
    StringBuilder s = new StringBuilder();
    for (com.xycs.vmbench.rom.RomTrial.Crash c : b.crashes) s.append(c.n).append(' ').append(c.proc).append(' ').append(c.pkg).append('/').append(c.cls).append(' ').append(c.machine).append('\n');
    return s.toString();
  }

  /** v158 那次的样子：同一个服务一起来就崩，系统服务中间重来过；第二个只崩了一次 */
  @Test public void whoAndWhichComponent() throws Exception {
    List<String> l = up(1);
    l.addAll(dies(2, 845, 1297, "com.oplus.gesture", GESTURE, "create service", NOTYET));
    l.addAll(Arrays.asList(
        l(3, 845, "E AndroidRuntime: *** FATAL EXCEPTION IN SYSTEM PROCESS: ConnectivityServiceThread"),
        l(3, 845, "E AndroidRuntime: java.lang.IllegalStateException: Failed to update uid permission chunk map"),
        l(4, 1400, "E AndroidRuntime: FATAL EXCEPTION: main"),
        l(4, 1400, "E AndroidRuntime: Process: com.oplus.x, PID: 1400"),
        l(4, 1400, "E AndroidRuntime: DeadSystemException: The system died; earlier logs will point to the root cause"),
        l(5, 485, "I boot_progress_start: 9000"),
        l(5, 485, "D Zygote  : System server process 1803 has been created")));
    l.addAll(dies(6, 1803, 2223, "com.oplus.gesture", GESTURE, "create service", NOTYET.replace("0", "10")));
    l.addAll(dies(7, 1803, 2195, "com.oplus.battery", "com.oplus.battery/com.oplus.battery.OplusBatteryService", "create service", "java.lang.NullPointerException: x"));
    com.xycs.vmbench.rom.RomTrial.Boot b = look(l);
    assertEquals("2 com.oplus.gesture com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService null\n"
        + "1 system_server / BPF 写不进：uid_permission_chunk_map\n"
        + "1 com.oplus.x / 系统服务死了，跟着死的\n"
        + "1 com.oplus.battery com.oplus.battery/com.oplus.battery.OplusBatteryService null\n", seen(b));
    assertEquals(1, b.sysDied);
    assertTrue(b.evidence, b.evidence.contains("Failed to update uid permission"));
  }

  /** 整机的原因出现以后，到系统服务重来为止，别的崩溃都不怪应用 */
  @Test public void afterTheThreadsRanOut() throws Exception {
    List<String> l = up(1);
    l.addAll(Arrays.asList(
        l(2, 3109, "E AndroidRuntime: FATAL EXCEPTION: main"),
        l(2, 3109, "E AndroidRuntime: Process: com.oplus.cosa, PID: 3109"),
        l(2, 3109, "E AndroidRuntime: java.lang.OutOfMemoryError: pthread_create (4112KB stack) failed: Try again")));
    l.addAll(dies(3, 845, 1297, "com.oplus.gesture", GESTURE, "create service", NOTYET));
    l.addAll(dies(4, 845, 1298, "com.oplus.gesture", GESTURE, "create service", NOTYET));
    String s = seen(look(l));
    assertTrue(s, s.contains("2 com.oplus.gesture com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService 建不出线程以后"));
  }

  /** 日志谁都能写：别人冒充的、没经系统服务起来的、类不在自己包里的、名字太怪太长的，都只报告，说不到组件上 */
  @Test public void forgedNamesAreOnlyReported() throws Exception {
    List<String> l = up(1);
    // 应用（1500）自己写 am_proc_start，说 1600 是别人
    l.add(l(2, 845, "I am_proc_start: [0,1500,10100,com.evil,service,{com.evil/com.evil.S}]"));
    l.addAll(dies(3, 1500, 1600, "com.oplus.gesture", GESTURE, "create service", "java.lang.IllegalStateException: a"));
    // 应用冒充 zygote 换掉系统服务的进程号
    l.add(l(4, 1500, "I boot_progress_start: 1"));
    l.add(l(4, 1500, "D Zygote  : System server process 1500 has been created"));
    l.addAll(dies(5, 1500, 1601, "com.oplus.gesture", GESTURE, "create service", "java.lang.IllegalStateException: b"));
    // 自己崩溃，嘴上说是别的包的类
    l.addAll(dies(6, 845, 1700, "com.evil", "com.evil/com.evil.S", "create service", "java.lang.IllegalStateException: c"));
    l.set(l.size() - 3, l(6, 1700, "E AndroidRuntime: java.lang.RuntimeException: Unable to create service com.oplus.gesture.server.ScreenOffGestureService: java.lang.IllegalStateException: c"));
    // Process 那行说的名字和系统记的不一样
    l.addAll(dies(7, 845, 1800, "com.evil", "com.evil/com.evil.S", "create service", "java.lang.IllegalStateException: d"));
    l.set(l.size() - 4, l(7, 1800, "E AndroidRuntime: Process: com.oplus.gesture, PID: 1800"));
    // 包名带引号、尖括号
    l.addAll(dies(8, 845, 1900, "com.a\"><x", "com.a\"><x/com.a.S", "create service", "java.lang.IllegalStateException: e"));
    // 超长的一行
    String big = new String(new char[100_000]).replace('\0', 'a');
    l.addAll(dies(9, 845, 2000, "com." + big, "com." + big + "/com." + big + ".S", "create service", big));
    com.xycs.vmbench.rom.RomTrial.Boot b = look(l);
    assertEquals(6, b.crashes.size());
    for (com.xycs.vmbench.rom.RomTrial.Crash c : b.crashes) {
      assertEquals(c.proc, "", c.cls + c.pkg);
      assertTrue(c.what.length() <= 310 && c.say.length() <= 170);
    }
  }

  /** 应用另外拉起的子进程，系统服务没有记过，能写出「zygote 重来了」：真的系统服务一说话就不认它，这期间记的都不算 */
  @Test public void aChildProcessCannotBecomeTheSystem() throws Exception {
    List<String> l = up(1);
    l.add(l(2, 845, "I am_proc_start: [0,1500,10100,com.evil,service,{com.evil/com.evil.S}]"));
    l.addAll(dies(3, 845, 1297, "com.oplus.gesture", GESTURE, "create service", NOTYET));  // 冒充以前的照算
    l.add(l(4, 7777, "I boot_progress_start: 1"));
    l.add(l(4, 7777, "D Zygote  : System server process 7778 has been created"));
    l.addAll(dies(5, 7778, 1600, "com.victim", "com.victim/com.victim.S", "create service", "java.lang.IllegalStateException: a"));
    l.addAll(dies(5, 7778, 1601, "com.victim", "com.victim/com.victim.S", "create service", "java.lang.IllegalStateException: a"));
    List<String> events = new ArrayList<>(l);
    l.add(l(6, 845, "D SomeTag: 真的还活着"));
    String want = "1 com.oplus.gesture com.oplus.gesture/com.oplus.gesture.server.ScreenOffGestureService null\n2 com.victim / null\n";
    com.xycs.vmbench.rom.RomTrial.Boot b = look(l);
    assertEquals(want, seen(b));
    assertEquals(0, b.sysDied);
    assertEquals(1, b.runs);
    // 再来一次也一样
    l.add(l(7, 7787, "I boot_progress_start: 1"));
    l.add(l(7, 7787, "D Zygote  : System server process 7788 has been created"));
    l.addAll(dies(8, 7788, 1602, "com.victim", "com.victim/com.victim.S", "create service", "java.lang.IllegalStateException: a"));
    l.add(l(9, 845, "D SomeTag: x"));
    b = look(l);
    assertEquals(want.replace("2 com.victim", "3 com.victim"), seen(b));
    assertEquals(0, b.sysDied);
    // 开头那段日志丢了，只看到冒充的：真的系统服务照样在记进程
    events.subList(0, 9).clear();
    assertTrue(events.get(0), events.get(0).contains("7777"));
    events.add(l(6, 845, "I am_proc_start: [0,1700,10100,com.b,service,{com.b/com.b.S}]"));
    b = look(events);
    assertEquals("2 com.victim / null\n", seen(b));
    assertEquals(0, b.runs);
    // 真的重来：以前那个不会再说话，照认
    l.addAll(Arrays.asList(l(10, 485, "I boot_progress_start: 9"), l(10, 485, "D Zygote  : System server process 1803 has been created")));
    l.addAll(dies(11, 1803, 2223, "com.a.b", "com.a.b/com.a.b.S", "create service", "java.lang.IllegalStateException: z"));
    b = look(l);
    assertTrue(seen(b), seen(b).endsWith("1 com.a.b com.a.b/com.a.b.S null\n"));
    assertEquals(1, b.sysDied);
  }

  /** 接收器也认；关机时死的不算；长时间反复等的带上 */
  @Test public void receiversShutdownAndWaits() throws Exception {
    List<String> l = up(1);
    l.addAll(dies(2, 845, 1297, "com.a.b", "com.a.b/com.a.b.R", "start receiver", "java.lang.IllegalStateException: a"));
    for (int i = 3; i < 9; i++) l.add(l(i, 552, "W ServiceManagerCppClient: Waited one second for activity (is service started?)"));
    l.add(l(9, 552, "W ServiceManagerCppClient: Waited one second for power (is service started?)"));
    l.add(l(10, 845, "I ShutdownThread: Notifying thread to start shutdown longPressBehavior=1"));
    l.addAll(dies(11, 845, 1298, "com.a.c", "com.a.c/com.a.c.S", "create service", "java.lang.IllegalStateException: a"));
    com.xycs.vmbench.rom.RomTrial.Boot b = look(l);
    assertEquals("1 com.a.b com.a.b/com.a.b.R null\n", seen(b));
    assertEquals("{activity=6000}", b.waits.toString());
  }

  /** v171 的 Flyme：引导占着桌面的位置，走到指纹那页就崩。照真机日志抄的 */
  private static String[] flyme(String home) {
    List<String> l = new ArrayList<>(Arrays.asList(
        l(1, 417, "I boot_progress_start: 4489"), l(1, 417, "I Zygote  : System server process 749 has been created"),
        l(2, 749, "I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.HOME] flg=0x10000100 cmp=" + home + " (has extras)} with LAUNCH_MULTIPLE from uid 0 pid 0 callingPackage (BAL_ALLOW_PERMISSION) result code=0")));
    String npe = "java.lang.NullPointerException: Attempt to invoke virtual method 'boolean android.hardware.fingerprint.FingerprintManager.hasEnrolledFingerprints()' on a null object reference";
    for (int i = 0; i < 3; i++) {
      int p = 5000 + i;
      l.add(l(10 + i, 749, "I am_proc_start: [0," + p + ",10069,com.meizu.setup,top-activity,{com.meizu.setup/com.meizu.setup.activity.SetupFingerprintActivity}]"));
      l.addAll(Arrays.asList(l(10 + i, p, "E AndroidRuntime: FATAL EXCEPTION: main"), l(10 + i, p, "E AndroidRuntime: Process: com.meizu.setup, PID: " + p),
          l(10 + i, p, "E AndroidRuntime: java.lang.RuntimeException: Unable to start activity ComponentInfo{com.meizu.setup/com.meizu.setup.activity.SetupFingerprintActivity}: " + npe),
          l(10 + i, p, "E AndroidRuntime: \tat android.app.ActivityThread.performLaunchActivity(ActivityThread.java:4333)"), l(10 + i, p, "E AndroidRuntime: Caused by: " + npe)));
    }
    l.addAll(Arrays.asList(l(20, 1625, "E AndroidRuntime: FATAL EXCEPTION: main"), l(20, 1625, "E AndroidRuntime: Process: com.android.settings, PID: 1625"),
        l(20, 1625, "E AndroidRuntime: java.lang.IllegalStateException: other")));
    return l.toArray(new String[0]);
  }

  @Test public void aStuckGuideIsTheFirstThingSaid() throws Exception {
    String t = why(flyme("com.meizu.setup/.activity.SetupLanguageActivity"));
    assertTrue(t, t.startsWith(RomWhy.TITLE + "\n【引导卡住】开机引导 com.meizu.setup 占着桌面的位置，一到 SetupFingerprintActivity 就崩，一共 3 次，所以到不了桌面。系统服务没有崩。开着时能在" + SkipGuide.AT + "跳过\n"
        + "【应用自己崩】1 个：com.android.settings 1 次。系统服务没有崩\n14:56:10 起 3 次"));
    // 占着桌面位置的是真桌面：一样的崩溃不叫引导卡住
    t = why(flyme("com.meizu.flyme.launcher/.Launcher"));
    assertTrue(t, !t.contains("引导卡住") && t.contains("【应用自己崩】2 个：com.meizu.setup 3 次、com.android.settings 1 次。系统服务没有崩\n"));
    File f = dir.newFile();
    Files.write(f.toPath(), Arrays.asList(flyme("com.meizu.setup/.activity.SetupLanguageActivity")), StandardCharsets.UTF_8);
    com.xycs.vmbench.rom.RomTrial.Boot b = RomWhy.look(Collections.singletonList(f));
    assertTrue(b.crashes.size() == 2 && b.crashes.get(0).guide && !b.crashes.get(1).guide);
  }

  /** 系统自己的程序死过，摘要最前面不能说系统服务没有崩；只是别的原生程序崩，应用照列，那一句不写 */
  @Test public void systemCrashesAreNotDenied() throws Exception {
    List<String> app = Arrays.asList(l(1, 417, "I boot_progress_start: 4489"), l(1, 417, "I Zygote  : System server process 900 has been created"),
        l(5, 3000, "E AndroidRuntime: FATAL EXCEPTION: main"), l(5, 3000, "E AndroidRuntime: Process: com.a.b, PID: 3000"), l(5, 3000, "E AndroidRuntime: java.lang.IllegalStateException: x"));
    assertTrue(why(app.toArray(new String[0])).startsWith(RomWhy.TITLE + "\n【应用自己崩】1 个：com.a.b 1 次。系统服务没有崩\n"));
    for (String[] bad : new String[][] {
        {l(9, 900, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 950 (binder:900_1), pid 900 (system_server)")},
        {l(9, 417, "E Zygote  : Exit zygote because system server (pid 900) has terminated")},
        {l(9, 500, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 510 (RenderEngine), pid 500 (surfaceflinger)")},
        {l(9, 500, "F SurfaceFlinger: bad state"), l(9, 500, "F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 500 (surfaceflinger), pid 500 (surfaceflinger)")},
        {l(9, 418, "I boot_progress_start: 9489"), l(9, 418, "I Zygote  : System server process 1900 has been created")}}) {
      List<String> l = new ArrayList<>(app);
      l.addAll(Arrays.asList(bad));
      String t = why(l.toArray(new String[0]));
      assertTrue(t, !t.contains("系统服务没有崩") && !t.contains("【应用自己崩】") && t.contains("com.a.b"));
    }
    List<String> l = new ArrayList<>(app);
    l.add(l(9, 600, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 600 (cameraserver), pid 600 (cameraserver)"));
    String t = why(l.toArray(new String[0]));
    assertTrue(t, t.contains("【应用自己崩】1 个：com.a.b 1 次\n") && !t.contains("系统服务没有崩"));
  }

  private static String kill(String at, String app, String why) {
    return "12-28 " + at + "   265   265 I lowmemorykiller: Kill '" + app + "' (2354), uid 10211, oom_score_adj 995 to free 100156kB rss, 48kB swap; reason: " + why;
  }

  private static final String LOW = "device is in direct reclaim and low on memory";
  /** v174 那份日志里的：安卓 16，交换区在第 13、14 项 */
  private static final String INFO16 = "[4137,2000,985,200,73036,11,140100,1968224,0,13796,0,11136,124060,2359292,2199388,137164,1489560,1046956,818356,72408,160640,49748,116336,0,0,0,6188,100,64,0,2680,0,0,0,1.930000,1.600000,3.350000,2.320000,9.970000]";

  private static String gc(String tag, String kind, String heap, String pause) {
    return "12-27 21:13:31.372   904   914 I " + tag + ": " + kind + " GC freed 70MB AllocSpace bytes, 859(34MB) LOS objects, 63% free, 27MB/" + heap + ", paused " + pause + " total 200.204ms";
  }

  /** 应用回收内存停了多久：哪种、中位、九成、最长是谁；堆大的另算搬堆那一段 */
  @Test public void howLongTheCollectorStops() throws Exception {
    String cmc = "Background concurrent mark compact";
    assertEquals("==应用内存回收==\n应用内存回收：3 次，停顿中位 11.7 / 九成 1054.9 / 最长 1054.9 ms（com.a.b）,超过一帧（8.3 ms）2 次；用的是标记整理（CMC，停着搬堆）。堆 50 MB 以上的 2 次，搬堆那一段中位 1054.2 ms\n（系统只记停得久的和应用自己要的，短的不在里面）\n".replace("）,超", "），超"),
        why(gc("system_server", cmc, "75MB", "287us,11.445ms"), gc("app_process64", "Explicit concurrent mark compact", "36MB", "61us,6.896ms"), gc("com.a.b", cmc, "1GB", "712us,1.0542s").replace("200.204ms", "1.200s")));
    String t = why(gc("a", "Background young concurrent copying", "9252KB", "1.5ms,20us"), gc("b", cmc, "60MB", "1ms,7ms"), gc("c", "Background young concurrent mark compact", "60MB", "1ms,3ms"));
    assertTrue(t, t.contains("3 次（只收新对象的 2），停顿中位 4.0 / 九成 8.0 / 最长 8.0 ms（b），超过一帧（8.3 ms）0 次；用的是边跑边抄（CC） 1 次、标记整理（CMC，停着搬堆） 2 次。堆 50 MB 以上的 2 次，"));
    // 一加日志里的原样
    t = why("12-28 17:37:31.372   904   914 I system_server: Background concurrent mark compact GC freed 50MB AllocSpace bytes, 38(1068KB) LOS objects, 40% free,70MB(67MB_0B_2776KB)/118MB, paused 1.174ms,41.870ms total 1.010s binder:821_E:1544:2722KB_binder:821");
    assertTrue(t, t.contains("最长 43.0 ms（system_server），超过一帧（8.3 ms）1 次；") && t.contains("堆 50 MB 以上的 1 次，搬堆那一段中位 41.9 ms"));
    assertTrue(why(gc("com.a:push", cmc, "9MB", "145us,9ms")).contains("最长 9.1 ms（com.a:push），"));
    // 没有的、写了一半的、应用随口说的，都不算
    assertEquals("", why(gc("a", cmc, "75MB", "").substring(0, 120), "12-27 21:13:31.372   904   914 I a: 1 GC freed it", "12-27 21:13:31.372   904   914 I dex2oat64: Using CollectorTypeCMC GC."));
  }

  /** 虚拟机里的系统为了腾内存杀后台：几个、第几秒、为什么、交换区还空多少、日志收到哪 */
  @Test public void whatTheSystemKilled() throws Exception {
    String boot = "12-28 17:36:54.867   438   438 I boot_progress_start: 4075", end = "12-28 17:40:04.862   265   265 E lowmemorykiller: Zone: Normal pgskip_deltas_val: 0";
    String[] real = {boot, "12-28 17:36:52.519   265   265 I lowmemorykiller: Process reaper initialized with 2 threads in the pool",
        "12-28 17:39:52.221   265   265 I killinfo: [2354,10211,995,200,100156,11,158504,1544816,0,15996,0,13492,124056,2359292,2298588,110800,1840140,901248,568756,72540,173136]",
        kill("17:39:52.221", "com.android.soundrecorder", LOW), "12-28 17:40:03.843   265   265 I killinfo: " + INFO16, kill("17:40:03.843", "com.android.shell", LOW), end};
    assertEquals("==虚拟机里杀后台==\n杀了 2 个，约第 181–193 秒；那时虚拟机的交换区最少还空 2147 / 2303 MB\n理由：" + LOW + " 2 次\n"
        + "（虚拟机自己腾内存杀的，不是手机杀的；系统日志只收到约第 194 秒，后面的不知道）\n", why(real));
    // 没有杀的不写；别人冒名的、写了一半的不算
    assertEquals("", why(boot, end));
    assertEquals("", why(boot, "12-28 17:39:52.221   265   265 I lowmemorykiller: Kill 'a", "12-28 17:39:52.221   900   900 I Other   : " + kill("17:39:52.221", "a", LOW).substring(60), end));
    // 不知道哪一刻开的机就写几点；理由括号里的数每次不一样，算同一种；安卓 14 的交换区在第 12、13 项
    String t = why(kill("23:59:58.000", "a", "low watermark is breached and swap is low (120kB < 456kB)"), kill("23:59:59.000", "b", "low watermark is breached and swap is low (99kB < 456kB)"),
        "12-28 23:59:59.500   265   265 I killinfo: [1,2,995,200,100156,11,158504,1544816,0,15996,13492,124056,2359296,1048576,110800,1840140,901248]", kill("23:59:59.900", "c", LOW));
    assertTrue(t, t.contains("杀了 3 个，23:59:58–23:59:59；那时虚拟机的交换区最少还空 1024 / 2304 MB\n理由：low watermark is breached and swap is low 2 次；" + LOW + " 1 次\n") && t.contains("系统日志只收到 23:59:59，"));
    // 过了半夜；没有交换区的不说
    t = why("12-28 23:59:50.000   438   438 I boot_progress_start: 4000", kill("00:00:10.000", "a", LOW), "12-29 00:00:10.000   265   265 I killinfo: [1,2,995,200,100156,11,158504,1544816,0,15996,0,13492,124056,0,0,110800,1840140]");
    assertTrue(t, t.contains("杀了 1 个，约第 24 秒\n理由"));
  }
}
