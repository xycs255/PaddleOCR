package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 取墓碑的脚本在本机 sh 里真跑：只要这次开机的、只要那几行；摘要里的一节不超字数，存了再读一样 */
public class TombstonesTest {
  private GuestKit k;
  private File dir;

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    dir = new File(k.base, "tombstones");
    dir.mkdirs();
    Tombstones.dir = dir.getPath();
  }

  @After public void tearDown() {
    Tombstones.dir = "/data/tombstones";
    k.close();
  }

  /** 安卓 14 文字版墓碑的样子（各行的格式取自 crash_dump64 里的格式串）；SECRET 开头的都不该被带出来 */
  static String text(String process, String thread, String clock, int frames, String fn) {
    StringBuilder b = new StringBuilder("*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***\n"
        + "Build fingerprint: 'SECRET-print'\nRevision: '0'\nABI: 'arm64'\nTimestamp: 2026-12-24 " + clock + ".861234567+0800\nProcess uptime: 12s\n"
        + "Cmdline: " + process + " SECRET-arg\npid: 805, tid: 1201, name: " + thread + "  >>> " + process + " SECRET-arg <<<\nuid: 10120\n"
        + "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000018\nCause: null pointer dereference\n"
        + "Abort message: 'tu: bad fence'\nSECRET-second-line\n"
        + "    x0  5345435245540000  x1  0000000000000001  x2  0000000000000002  x3  0000000000000003\n"
        + "    lr  0000007012345678  sp  0000007fe0001000  pc  0000007012345abc  pst 0000000060001000\n\n" + frames + " total frames\nbacktrace:\n");
    for (int i = 0; i < frames; i++) b.append(String.format("      #%02d pc %016x  /vendor/lib64/hw/vulkan.ranchu.so (%s+%d) (BuildId: 0123456789abcdef0123456789abcdef)\n", i, 0x1000 + i, fn, i));
    b.append("      NOTE: SECRET-note\n\nmemory near x0 (SECRET):\n    0000007012345670 5345435245540000  SECRET..........\n"
        + "memory map (2 entries):\n    00000070'00000000-00000070'00000fff r-- 0 1000 /data/SECRET\n--- --- --- --- --- --- --- --- --- --- --- --- --- --- --- ---\n"
        + "pid: 805, tid: 806, name: SECRET-thread  >>> x <<<\n    lr  00000000000000aa  sp  00000000000000aa  pc  00000000000000aa  pst 00000000000000aa\n1 total frames\nbacktrace:\n      #00 pc 0000000000000001  SECRET\n");
    return b.toString();
  }

  private void put(String name, String text, String when) throws Exception {
    put(dir, name, text);
    if (when != null) assertEquals("", k.guest("touch -d @" + when + " " + dir + "/" + name));
  }

  static void put(File dir, String name, String text) throws Exception {
    Files.write(new File(dir, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
  }

  private Tombstones.Found look() throws Exception {
    GuestShell.Res r = k.sh().run(Tombstones.script(), 20_000);
    assertEquals(r.errText(), 0, r.rc);
    assertFalse(r.outText(), r.outText().contains("SECRET") || r.outText().contains("53454352"));
    return Tombstones.parse(r.outText());
  }

  private static long now() {
    return System.currentTimeMillis() / 1000;
  }

  @Test public void takesOnlyTheAgreedLines() throws Exception {
    put("tombstone_00", text("com.android.systemui", "RenderThread", "21:02:58", 37, "tu_fence_finish"), "" + (now() + 5));
    put("tombstone_00.pb", "SECRET", null);
    Tombstones.Found f = look();
    assertEquals(1, f.count);
    Tombstones.Crash c = f.crashes.get(0);
    assertEquals("com.android.systemui|RenderThread|805|1201|21:02:58|37|20", c.process + "|" + c.thread + "|" + c.pid + "|" + c.tid + "|" + c.clock + "|" + c.total + "|" + c.frames.size());
    String d = f.details(5000);
    assertTrue(d, d.startsWith("[1] 21:02:58（开机第 " + c.sec + " 秒） com.android.systemui（pid 805），线程 RenderThread（tid 1201）\n"
        + "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000018\nAbort message: 'tu: bad fence'\n"
        + "lr  0000007012345678  sp  0000007fe0001000  pc  0000007012345abc  pst 0000000060001000\n"
        + "#00 pc 0000000000001000  /vendor/lib64/hw/vulkan.ranchu.so (tu_fence_finish+0) (BuildId: 0123456789abcdef0123456789abcdef)\n"));
    assertTrue(d, d.contains("\n#19 ") && !d.contains("#20 ") && d.endsWith("（还有 17 帧略）\n"));
    assertTrue(f.brief(), f.brief().startsWith("这次开机崩过 1 个原生进程：com.android.systemui（线程 RenderThread，SIGSEGV，开机第 "));
    assertFalse((d + f.brief()).contains("SECRET"));
  }

  /** 主力机上取回来的三个真墓碑（去掉了应用名和内存内容）：每一帧都要认出来 */
  @Test public void realTombstones() throws Exception {
    String all;
    try (java.io.InputStream in = TombstonesTest.class.getResourceAsStream("/tombstones-a14.txt")) {
      all = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    String[] t = all.split("(?m)^== tombstone_");
    assertEquals(4, t.length);
    long at = now();
    for (int i = 1; i < 4; i++) put("tombstone_" + t[i].substring(0, 2), t[i].substring(3), "" + (at + 10 - i));
    Tombstones.Found f = look();
    assertEquals(3, f.count);
    int[] frames = {10, 16, 20};
    String[] who = {"com.android.systemui|RenderThread|805|940|21:02:57|SIGABRT", "com.sukisu.nova|RenderThread|2767|2794|17:24:42|SIGSEGV", "com.example.player|RenderThread|3127|3149|17:24:36|SIGSEGV"};
    for (int i = 0; i < 3; i++) {
      Tombstones.Crash c = f.crashes.get(i);
      assertEquals(who[i], c.process + "|" + c.thread + "|" + c.pid + "|" + c.tid + "|" + c.clock + "|" + c.signalName());
      assertEquals(frames[i], c.total);
      assertEquals(frames[i], c.frames.size());
      assertTrue(c.regs, c.regs.startsWith("lr  ") && c.regs.contains("  pc  "));
      for (String s : c.frames) assertTrue(s, s.length() <= 210 && s.matches("#\\d\\d pc [0-9a-f]{16}  /.*\\(BuildId: [0-9a-f]{32}\\)"));
    }
    assertEquals("Abort message: 'GrContext is abandoned/device lost at start of CanvasContext::draw'", f.crashes.get(0).abort);
    assertEquals("signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xffffffffffffffe8", f.crashes.get(1).signal);
    assertEquals("", f.crashes.get(1).abort);
    String d = f.details(Tombstones.BUDGET);
    assertTrue(d, d.length() <= Tombstones.BUDGET && d.contains("[3] 17:24:36") && d.contains("CanvasContext::draw(bool)+4548"));
  }

  /** GWP-ASan 抓到的：后面跟着释放、分配那块内存时的栈，和崩溃的栈一个格式 */
  private static String gwp(int frames) {
    String a = text("com.a", "main", "21:02:58", frames, "crashed");
    int i = a.indexOf("memory near");
    return a.substring(0, i) + "Cause: [GWP-ASan]: Use After Free, 0 bytes into a 16-byte allocation at 0x7012345000\n\ndeallocated by thread 77:\n"
        + "      #00 pc 0000000000009000  /system/lib64/libfree.so (SECRET_free+1)\n      #01 pc 0000000000009001  /system/lib64/libfree.so (SECRET_free+2)\n"
        + "\nallocated by thread 78:\n      #00 pc 0000000000009100  /system/lib64/libmalloc.so (SECRET_malloc+1)\n\n" + a.substring(i);
  }

  @Test public void heapStacksAreNotTheCrash() throws Exception {
    put("tombstone_00", gwp(3), "" + (now() + 5));
    Tombstones.Crash c = look().crashes.get(0);
    assertEquals(3, c.total);
    assertEquals(c.frames.toString(), 3, c.frames.size());
    // 解析的这一边自己也认得出，不靠脚本
    c = Tombstones.parse("@@ 1000\n@ 1022\n" + gwp(3).replace("3 total frames\n", "") + "\n@@@ 1").crashes.get(0);
    assertEquals(c.frames.toString(), 3, c.frames.size());
    c = Tombstones.parse("@@ 1000\n@ 1022\n" + gwp(3).replaceAll("(?m)^(de)?allocated by.*\n", "") + "\n@@@ 1").crashes.get(0);
    assertEquals("最多「N total frames」那么多", 3, c.frames.size());
  }

  @Test public void theAbortMessageIsMasked() throws Exception {
    String t = text("com.a", "main", "21:02:58", 3, "f").replace("tu: bad fence", "open https://example.com/u?id=SECRET1 for SECRET2@example.com failed: "
        + "/data/user/0/com.a/files/SECRET3.db /storage/emulated/0/DCIM/SECRET4.jpg /storage/1A2B-3C4D/SECRET5.jpg token=SECRET6abcdef, errno 24: /storage/emulated/0/My Files/SECRET7.jpg");
    put("tombstone_00", t, "" + (now() + 5));
    // 脚本的输出留在虚拟机和 App 之间，不出 App：抹掉是解析时做的
    Tombstones.Found f = Tombstones.parse(k.sh().run(Tombstones.script(), 20_000).outText());
    String a = f.crashes.get(0).abort;
    assertEquals("Abort message: 'open <URL> for <EMAIL> failed: <PATH> <PATH> <PATH> token=<SECRET>, errno 24: <PATH>'", a);
    assertFalse(a.contains("SECRET7"));
    File file = new File(k.base, "c.txt");
    new Tombstones.Record(1, "x\n", f, null).save(file);
    assertFalse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).contains("SECRET1"));
    assertEquals("存了再读不变", a, Tombstones.Record.load(file).found.crashes.get(0).abort);
  }

  @Test public void aFailedLookNeverHidesANewerSuccess() throws Exception {
    put("tombstone_00", text("com.a", "main", "21:02:58", 3, "f"), "" + (now() + 5));
    Tombstones.Record r = new Tombstones.Record(0, "x\n", null, null);
    assertEquals("超时", r.failed("超时", null).why);
    Tombstones.Record g = r.got(5, "y\n", look());
    assertNull("开始取的时候还没有，取的时候别人取到了", g.failed("超时", null).why);
    assertEquals("超时", g.failed("超时", g.found).why);
    assertEquals(g.found, g.failed("超时", g.found).found);
  }

  @Test public void aRebootCarriesTheCrashesOver() throws Exception {
    for (int i = 0; i < 4; i++) put("tombstone_0" + i, text("app" + i, "main", "21:00:0" + i, 40, "f" + i), "" + (now() + i));
    Tombstones.Record r = new Tombstones.Record(1, "运行模式：旧\n", look(), null).next("运行模式：新\n");
    File file = new File(k.base, "c.txt");
    r.save(file);
    assertEquals(r.section(5000, true), Tombstones.Record.load(file).section(5000, true));
    r = r.failed("正忙", null);
    String s = r.section(5000, true);
    assertTrue(s, s.startsWith("==原生崩溃==\n没查到这次开机有没有原生进程崩溃：正忙\n运行模式：新\n重启前的一次开机崩过 4 个原生进程，新的在前（") && s.contains("运行模式：旧\n[1] 21:00:03") && s.contains("(f3+0)"));
    r = r.got(2, "运行模式：新\n", look());
    for (int budget : new int[] {3000, 5000}) {
      s = r.section(budget, true);
      assertTrue(s.length() + "", s.length() <= budget && s.contains("\n重启前的一次开机崩过 4 个"));
    }
    assertEquals("只留前一次的", 1, r.next("").section(5000, true).split("重启前", -1).length - 1);
    assertFalse(new Tombstones.Record(1, "", Tombstones.parse("@@ 1\n@@@ 0"), null).next("").section(5000, true).contains("重启前"));
    // 中间隔了一次没崩的、一次没查到的，还在
    Tombstones.Record q = r.next("没查到\n").got(9, "没崩\n", Tombstones.parse("@@ 1\n@@@ 0")).next("");
    assertTrue(q.section(5000, true), q.section(5000, true).contains("重启前的一次开机崩过 4 个"));
  }

  @Test public void onlyThisBootNewestFirstAndAtMostFour() throws Exception {
    assertEquals(0, look().count);
    assertEquals("", look().brief());
    long boot = now() - (long) Double.parseDouble(k.guest("cut -d' ' -f1 /proc/uptime").trim());
    put("tombstone_00", text("last.boot", "main", "20:00:00", 3, "a"), "" + (boot - 30));
    assertEquals("上次开机的不算，差半分钟也不算", 0, look().count);
    for (int i = 1; i <= 6; i++) put("tombstone_0" + i, text("app" + i, "main", "21:00:0" + i, 3, "f" + i), "" + (now() + i));
    Tombstones.Found f = look();
    assertEquals(6, f.count);
    assertEquals(4, f.crashes.size());
    assertEquals("app6", f.crashes.get(0).process);
    assertEquals("app3", f.crashes.get(3).process);
    assertTrue(f.details(5000), f.details(5000).endsWith("（还有 2 个略）\n"));
    assertTrue(f.brief(), f.brief().contains("app4") && f.brief().endsWith("……"));
    // 更早的几个只用来数，不显示、不存盘
    for (int i = 10; i <= 20; i++) put("tombstone_" + i, text("app" + i, "main", "21:00:00", 3, "f" + i), "" + (now() + i));
    f = look();
    assertEquals("17 4 8", f.count + " " + f.crashes.size() + " " + f.older.size());
    assertEquals("app20 app16 app6", f.crashes.get(0).process + " " + f.older.get(0).process + " " + f.older.get(7).process);
    assertTrue(f.details(5000), f.details(5000).endsWith("（还有 13 个略）\n") && !f.details(5000).contains("app16"));
    File file = new File(k.base, "c.txt");
    new Tombstones.Record(1, "x\n", f, null).save(file);
    assertEquals(f.details(5000), Tombstones.Record.load(file).found.details(5000));
  }

  @Test public void staysInsideTheBudgetAndRepeatsNoStack() throws Exception {
    char[] fn = new char[400];
    java.util.Arrays.fill(fn, 'n');
    for (int i = 0; i < 4; i++) put("tombstone_0" + i, text("app" + i, "main", "21:00:0" + i, 40, i + new String(fn)), "" + (now() + i));
    for (int budget : new int[] {1500, 3000, 5000, 6000}) {
      String d = look().details(budget);
      assertTrue(budget + ": " + d.length(), d.length() <= budget);
      assertTrue(d, d.contains("[1] ") && d.contains("[2] ") && d.contains("#00 pc") && d.contains("(BuildId: 0123456789abcdef0123456789abcdef)"));
    }
    for (int i = 0; i < 3; i++) put("tombstone_0" + i, text("same", "main", "21:00:0" + i, 5, "f"), "" + (now() + 10 + i));
    String d = look().details(5000);
    assertEquals(d, 2, d.split("（调用栈和 \\[1\\] 一样）", -1).length - 1);
  }

  @Test public void recordSurvivesSaving() throws Exception {
    put("tombstone_07", text("com.a", "Thread-3", "21:02:58", 25, "f"), "" + (now() + 5));
    Tombstones.Record r = new Tombstones.Record(System.currentTimeMillis(), "运行模式：x\n屏幕刷新率：y\n", look(), "正忙");
    File f = new File(k.base, "c.txt");
    r.save(f);
    Tombstones.Record b = Tombstones.Record.load(f);
    for (boolean live : new boolean[] {true, false}) assertEquals(r.section(5000, live), b.section(5000, live));
    String s = b.section(5000, true);
    assertTrue(s, s.startsWith("==原生崩溃==\n这次开机崩过 1 个原生进程，新的在前（") && s.contains("之后崩的不在里面：正忙）\n运行模式：x\n屏幕刷新率：y\n[1] 21:02:58"));
    assertTrue(b.section(5000, false).contains("虚拟机已经停了，之后崩的不在里面"));
    r = new Tombstones.Record(0, "运行模式：x\n", null, null);
    r.save(f);
    assertEquals("==原生崩溃==\n没查到这次开机有没有原生进程崩溃：没来得及查，虚拟机就停了\n运行模式：x\n", Tombstones.Record.load(f).section(5000, false));
    Files.write(f.toPath(), "v1\tx".getBytes(StandardCharsets.UTF_8));
    assertNull(Tombstones.Record.load(f));
    assertNull(Tombstones.Record.load(new File(k.base, "没有")));
  }

  @Test public void cutOffOutputIsAnErrorNotNoCrash() {
    try {
      Tombstones.parse("@@ 100\n@ 120\npid: 1, tid: 1, name: a  >>> b <<<");
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("没读全"));
    }
  }

  @Test public void consoleSigns() {
    assertTrue(Tombstones.sign("type=1400 audit(1798117378.086:894): avc:  denied  { read } for  comm=\"crash_dump64\" name=\"libvulkan_vm.so\" dev=\"rootfs\""));
    assertTrue(Tombstones.sign("init: Service 'media.swcodec' (pid 512) received signal 6"));
    assertFalse("每次开机都有", Tombstones.sign("init: Service 'vendor.dlkm_loader' (pid 186) received signal 6 oneshot service took 0.143000 seconds in background"));
    assertFalse(Tombstones.sign("init: Service 'x' (pid 512) received signal 9"));
    assertFalse(Tombstones.sign("init: Service 'x' (pid 512) received signal 15"));
    assertFalse(Tombstones.sign("init: Parsing file /system/etc/init/tombstoned.rc..."));
  }

  /** 安卓 17 在 pid 后面多写一个 ppid：以前认不出，摘要里进程名全是「?」 */
  @Test public void android17HasAParentPid() throws Exception {
    put("tombstone_00", text("system_server", "main", "21:02:58", 3, "f").replace("pid: 805, tid: 1201", "pid: 805, ppid: 522, tid: 1201"), "" + (now() + 5));
    Tombstones.Crash c = look().crashes.get(0);
    assertEquals("system_server|main|805|1201", c.process + "|" + c.thread + "|" + c.pid + "|" + c.tid);
    assertTrue(Tombstones.sign("init: Service 'surfaceflinger' (pid 9) received SIGABRT"));
    assertTrue(Tombstones.sign("init: Service 'surfaceflinger' (pid 9) received signal 11"));
    assertFalse(Tombstones.sign("init: Service 'netd' (pid 9) received SIGKILL") || Tombstones.sign("init: Service 'vendor.dlkm_loader' (pid 9) received SIGABRT"));
  }

  private static String media(String process, String abort, String lib) {
    return "@ 120\nTimestamp: 0 21:02:58\npid: 512, ppid: 1, tid: 900, name: HwBinder:512_2  >>> " + process + " <<<\nsignal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------\n"
        + (abort.isEmpty() ? "" : "Abort message: '" + abort + "'\n") + "2 total frames\n      #00 pc 000000000006a1b0  /apex/com.android.runtime/lib64/bionic/libc.so (abort+156)\n      #01 pc 0000000000034400  " + lib + "\n";
  }

  /** 放视频要用的服务崩了，要说得出来是放不了视频 */
  @Test public void videoServices() throws Exception {
    String sw = "/apex/com.android.media.swcodec/lib64/libui.so", why = "gralloc-mapper is missing";
    for (String p : new String[] {"media.swcodec", "/apex/com.android.media.swcodec/bin/mediaswcodec", "com.example.player"}) {
      Tombstones.Found f = Tombstones.parse("@@ 100\n" + media(p, why, sw) + "@@@ 1");
      assertTrue(p + f.video(), f.video().startsWith("视频放不了的原因：") && f.video().contains("安卓 17") && f.video().contains("swcodec libui patch"));
      String s = new Tombstones.Record(1, "x\n", f, null).section(5000, true);
      assertTrue(s, s.indexOf("视频放不了的原因：") > 0 && s.indexOf("视频放不了的原因：") < s.indexOf("[1] "));
      assertTrue(new Tombstones.Record(1, "x\n", f, null).next("").before.contains("视频放不了的原因："));
    }
    // 画面合成服务也是这句话，但那是 /system 的那份，不关视频的事
    assertEquals("", Tombstones.parse("@@ 100\n" + media("/system/bin/surfaceflinger", why, "/system/lib64/libui.so") + "@@@ 1").video());
    assertEquals("", Tombstones.parse("@@ 100\n" + media("com.example.media", "x", "/system/lib64/libui.so") + "@@@ 1").video());
    assertEquals("", Tombstones.parse("@@ 100\n@@@ 0").video());
    // 别的原因：说得出是哪个、几次；排在最近 4 个后面的也数
    StringBuilder b = new StringBuilder("@@ 100\n");
    for (int i = 0; i < 4; i++) b.append(media("com.example.app", "", "/system/lib64/libhwui.so"));
    b.append(media("media.swcodec", "bad", sw)).append(media("media.swcodec", "", sw)).append(media("media.extractor", "", "/system/lib64/libmediaplayerservice.so"));
    assertEquals("解码视频和声音的服务崩过 2 次，读视频文件的服务崩过 1 次：这时视频会放不了或中断，原因看下面的崩溃记录", Tombstones.parse(b + "@@@ 7").video());
  }

  /** system_server 的 Java 异常只在 crash 缓冲里；应用自己的异常不带出来 */
  @Test public void javaExceptionsOfTheSystem() throws Exception {
    String one = "*** FATAL EXCEPTION IN SYSTEM PROCESS: main\njava.lang.RuntimeException: Failed to boot service for SECRET1@example.com\n\tat com.android.server.A.b(A.java:1)\n"
        + "Caused by: java.lang.IllegalStateException: no map\n\tat com.android.server.C.d(C.java:2)\n\tat com.android.server.A.b(A.java:3)\n\t... 5 more\n";
    k.put("crash", one + "FATAL EXCEPTION: main\nProcess: com.example.app, PID: 77\njava.lang.IllegalArgumentException: SECRET\n\tat com.example.app.SECRET.x(X.java:1)\n" + one);
    k.fake("logcat", "[ \"$*\" = '-d -b crash -v raw' ] && cat " + k.base + "/crash");
    GuestShell.Res r = k.sh().run(Tombstones.script(), 20_000);
    assertFalse(r.outText(), r.outText().contains("com.example.app"));
    Tombstones.Found f = Tombstones.parse(r.outText());
    assertEquals(0, f.count);
    assertEquals(2, f.javas.size());
    String want = "system_server 的 Java 异常 2 次，最近一次（线程 main）：\njava.lang.RuntimeException: Failed to boot service for <EMAIL>\nCaused by: java.lang.IllegalStateException: no map\n"
        + "  at com.android.server.C.d(C.java:2)\n  at com.android.server.A.b(A.java:3)\n";
    assertEquals(want, f.details(3000));
    File file = new File(k.base, "j.txt");
    new Tombstones.Record(1, "x\n", f, null).save(file);
    Tombstones.Record again = Tombstones.Record.load(file);
    assertEquals("存了再读不变", want, again.found.details(3000));
    assertTrue(again.section(3000, true), again.section(3000, true).contains(want));
    assertTrue(again.next("").before, again.next("").before.startsWith("重启前的一次开机没有原生进程崩溃（"));
  }
}
