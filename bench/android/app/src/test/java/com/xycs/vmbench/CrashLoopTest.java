package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.BootDoctor.Remedy;
import com.xycs.vmbench.CrashBlame.Where;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.Test;

/** 到桌面之前反复崩溃：几次算、算谁的、崩在哪儿、接着怎么办。行的写法：安卓 17 写 SIGKILL，14 写 signal 9 */
public class CrashLoopTest {
  /** 虚拟电池、虚拟基带默认不开，不在里面 */
  private static final Set<Remedy> ALL = EnumSet.complementOf(EnumSet.of(Remedy.ADRENO, Remedy.AGAIN, Remedy.BACK, Remedy.BATTERY, Remedy.DIRECT, Remedy.JIT, Remedy.MODEM, Remedy.PARTS));
  private static final String AT = "开机动画";
  private int pid = 500;

  private static String nine(boolean a17) {
    return a17 ? "SIGKILL" : "signal 9";
  }

  /** 服务自己退出：先是「received」，后面才是 init 收拾那一组进程 */
  private boolean dies(BootVerdict v, String service, double sec, boolean a17) {
    boolean b = v.line("init: Service '" + service + "' (pid " + ++pid + ") received " + nine(a17), sec);
    v.line("init: Sending " + nine(a17) + " to service '" + service + "' (pid " + pid + ") process group...", sec);
    return b;
  }

  /** init 杀的：先是「Sending」 */
  private boolean killed(BootVerdict v, String service, double sec, boolean a17) {
    v.line("init: Sending " + nine(a17) + " to service '" + service + "' (pid " + ++pid + ") process group...", sec);
    return v.line("init: Service '" + service + "' (pid " + pid + ") received " + nine(a17), sec);
  }

  private BootVerdict loop(int n) {
    BootVerdict v = new BootVerdict();
    for (int i = 0; i < n; i++) dies(v, "zygote", 18 + 12 * i, true);
    return v;
  }

  // ---- 几次、多久、哪些服务 ----

  @Test public void fourDeathsAreALoop() {
    for (boolean a17 : new boolean[] {true, false}) {
      BootVerdict v = new BootVerdict();
      for (int i = 1; i <= 4; i++) {
        assertFalse(v.looping());
        assertTrue(dies(v, "zygote", 12 * i, a17));
        assertFalse("一起重启的不算", killed(v, "netd", 12 * i, a17) || killed(v, "audioserver", 12 * i, a17));
      }
      assertTrue(v.looping());
      assertFalse("还不知道崩在哪儿", v.systemFault());
      assertEquals("安卓开机要用的服务「zygote」反复退出（4 次），到不了桌面", v.cause());
      dies(v, "zygote", 60, a17);
      assertTrue(v.cause(), v.cause().contains("（5 次）"));
      assertEquals(BootVerdict.Kind.LOOP, v.end(99, 8, false).kind);
    }
  }

  /** 正常的安卓 14：偶尔退一两次不算；开得再慢、隔很久退一次也不算；到了桌面以前的都清掉 */
  @Test public void aGoodBootIsNeverALoop() {
    BootVerdict v = loop(3);
    assertFalse(v.looping());
    v.line("init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1)", 60);
    for (int i = 0; i < 9; i++) assertFalse(dies(v, "zygote", 61 + i, false));
    assertFalse(v.looping());

    v = new BootVerdict();
    for (int i = 0; i < 4; i++) dies(v, "zygote", 85 * i, false);
    assertFalse("四次隔了四分多钟：还说不准", v.looping());
    dies(v, "zygote", 85 * 4, false);
    assertTrue("第五次：和 init 一样，到桌面之前不看隔多久", v.looping());

    v = loop(4);
    assertTrue(v.looping());
    v.booted();
    assertFalse("引擎说到桌面了", v.looping());
  }

  @Test public void otherServicesDoNotHoldTheBoot() {
    BootVerdict v = new BootVerdict();
    for (int i = 0; i < 20; i++) {
      assertFalse(dies(v, "media", i, false) || dies(v, "vendor.dlkm_loader", i, false) || dies(v, "exec 3 (/system/bin/zygote)", i, true));
      assertFalse(killed(v, "zygote", i, true) || killed(v, "surfaceflinger", i, false));
      v.line("console:/ $ echo \"init: Service 'zygote' (pid 1) received signal 9\" $(true)", i);
    }
    assertFalse(v.looping());
    for (String s : new String[] {"surfaceflinger", "servicemanager", "hwservicemanager", "netd", "keystore2", "vendor.hwcomposer-3", "vendor.gralloc-3-0"}) {
      v = new BootVerdict();
      for (int i = 0; i < 4; i++) dies(v, s, i, false);
      assertTrue(s, v.looping());
    }
    // 每个服务各数各的
    v = new BootVerdict();
    for (String s : new String[] {"zygote", "netd", "surfaceflinger"}) for (int i = 0; i < 3; i++) dies(v, s, i, false);
    assertFalse(v.looping());
  }

  @Test public void shuttingDownIsNotDying() {
    BootVerdict v = loop(3);
    v.line("init: Received sys.powerctl='shutdown,' from pid: 900 (reboot)", 60);
    assertFalse(dies(v, "zygote", 61, true));
    assertFalse(v.looping());
  }

  // ---- 崩在哪儿 ----

  private static final String MEM = "@@ 1000\n%s@@@ %d\n";

  /** 安卓 17 的墓碑，pid 后面多一个 ppid；ABORT 那几层每次都一样，外面 JIT 的不一样 */
  private static String abort(int n, String process, String thread, String... own) {
    StringBuilder b = new StringBuilder("@ " + (1000 + 12 * n) + "\nTimestamp: 2026-01-01 00:00:0" + n + ".1+0800\npid: " + (700 + n) + ", ppid: 500, tid: " + (900 + n) + ", name: " + thread + "  >>> " + process + " <<<\n"
        + "signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------\n9 total frames\n      #00 pc 0000000000078910  /apex/com.android.runtime/lib64/bionic/libc.so (abort+160) (BuildId: 00)\n");
    int i = 1;
    for (String s : own) b.append(String.format("      #%02d pc %s (BuildId: 00)\n", i++, s));
    return b.append(String.format("      #%02d pc %016x  /memfd:jit-cache (deleted) (offset 0x2000000) (com.example.Loop.run+%d)\n", i, 4096 + n, n)).toString();
  }

  private static final String[] SYS = {"000000000001cd34  /system/lib64/libdemo.so (demo::Map<unsigned long, demo::V<int> >::abortOnMismatch(bool) const+484)",
      "00000000000187c8  /system/lib64/libdemo.so (demo::readUsage(unsigned int)+164)", "000000000021108c  /system/lib64/libandroid_runtime.so (android::getUsage(_JNIEnv*, _jobject*)+36)",
      "000000000046060e  /system/framework/framework.jar (offset 0x6000) (com.android.internal.util.Demo.getUsedKb+6)"};
  private static final String[] GFX = {"0000000000001000  /system/lib64/libandroid_runtime.so (nativeDraw(int)+4)", "0000000000001100  /vendor/lib64/hw/vulkan.ranchu.so (vkQueueSubmit+4)"};

  private static Tombstones.Found found(int n, String process, String... own) throws IOException {
    StringBuilder b = new StringBuilder();
    for (int i = n; i > 0; i--) b.append(abort(i, process, "main", own));
    return Tombstones.parse(String.format(MEM, b, n));
  }

  @Test public void theFirstOwnFrameIsNamed() throws IOException {
    Tombstones.Found f = found(4, "system_server", SYS);
    assertEquals("安卓 17 多写一个 ppid", "system_server 704 904 main", f.crashes.get(0).process + " " + f.crashes.get(0).pid + " " + f.crashes.get(0).tid + " " + f.crashes.get(0).thread);
    CrashBlame b = CrashBlame.of(f, "zygote");
    assertEquals(Where.SYSTEM, b.where);
    assertEquals("libdemo.so 的 demo::Map::abortOnMismatch", b.text);
    assertFalse(b.memory);
    BootVerdict v = loop(4);
    v.crashes(f);
    assertTrue(v.systemFault() && v.notGpu());
    assertEquals("安卓开机要用的 system_server 反复崩溃（4 次），每次都在同一处：libdemo.so 的 demo::Map::abortOnMismatch", v.cause());
    assertFalse(LogDigest.isCrash(v.cause()));
    // 中止说明也带上；里面有摘要当成崩溃的字样就不带
    f = Tombstones.parse(String.format(MEM, abort(1, "system_server", "main", SYS).replace("9 total", "Abort message: 'map size mismatch'\n9 total"), 1));
    assertEquals("libdemo.so 的 demo::Map::abortOnMismatch（map size mismatch）", CrashBlame.of(f, "").text);
    f = Tombstones.parse(String.format(MEM, abort(1, "system_server", "main", SYS).replace("9 total", "Abort message: 'caught SIGSEGV'\n9 total"), 1));
    assertEquals("libdemo.so 的 demo::Map::abortOnMismatch", CrashBlame.of(f, "").text);
  }

  /** 厂商系统的直通还没到过桌面：system_server 崩在系统自己的库里，也先换一次兼容图形；没停和停了都一样，只一次 */
  @Test public void newGpuPassIsDroppedForASystemCrash() throws IOException {
    for (boolean gpuNew : new boolean[] {true, false}) {
      BootVerdict v = loop(4);
      v.gpuNew = gpuNew;
      v.crashes(found(4, "system_server", SYS));
      BootDoctor d = new BootDoctor(null);
      d.trial = true;
      assertEquals(gpuNew, d.gpuFirst(v));
      v.end(99, 8, false);
      BootDoctor.Plan p = d.next(v, false, true, EnumSet.of(Remedy.GPU), "zygote");
      assertEquals(p.text, gpuNew, p.again && p.remedy == Remedy.GPU);
      assertFalse(d.next(v, false, true, EnumSet.noneOf(Remedy.class), "zygote").again);
    }
  }

  @Test public void graphicsUnknownAndOtherProcesses() throws IOException {
    assertEquals(Where.GRAPHICS, CrashBlame.of(found(4, "system_server", GFX), "zygote").where);
    assertEquals(Where.GRAPHICS, CrashBlame.of(found(4, "/system/bin/surfaceflinger", "0000000000001000  /system/bin/surfaceflinger (main+4)"), "surfaceflinger").where);
    assertEquals(Where.GRAPHICS, CrashBlame.of(found(4, "/vendor/bin/hw/android.hardware.graphics.composer3-service.ranchu", "0000000000001000  /vendor/lib64/libx.so (f+4)", "0000000000001000  /vendor/bin/hw/android.hardware.graphics.composer3-service.ranchu (main+4)"), "vendor.hwcomposer-3").where);
    for (String lib : new String[] {"libGLESv2_enc.so", "libEGL.so", "libvulkan.so", "gralloc.default.so", "libui.so", "libgui.so", "libhwui.so", "mapper.ranchu.so"})
      assertEquals(lib, Where.GRAPHICS, CrashBlame.of(found(3, "system_server", "0000000000001000  /system/lib64/" + lib + " (f+4)"), "zygote").where);
    assertEquals("别的进程崩的不是它的原因", CrashBlame.NONE, CrashBlame.of(found(4, "com.android.systemui", SYS), "zygote"));
    assertEquals(CrashBlame.NONE, CrashBlame.of(found(4, "com.example.app", SYS), ""));
    assertEquals("只有两次的记录：还说不准", CrashBlame.NONE, CrashBlame.of(found(2, "system_server", SYS), "zygote"));
    assertEquals(CrashBlame.NONE, CrashBlame.of(null, "zygote"));
    // 每次崩的地方不一样：不能说是系统自己的毛病
    Tombstones.Found f = Tombstones.parse(String.format(MEM, abort(3, "system_server", "main", SYS) + abort(2, "system_server", "main", GFX) + abort(1, "system_server", "main", SYS), 3));
    assertEquals(CrashBlame.NONE, CrashBlame.of(f, "zygote"));
    assertEquals(Where.SYSTEM, CrashBlame.of(f, "").where);
    // 没有调用栈
    f = Tombstones.parse(String.format(MEM, abort(1, "system_server", "main").replaceAll("(?m)^ +#.*\n", ""), 1));
    assertEquals(Where.UNKNOWN, CrashBlame.of(f, "").where);
  }

  @Test public void functionNames() {
    assertEquals("a::B::c", CrashBlame.name("a::B<int, c::D<e> >::c(bool) const"));
    assertEquals("a::f", CrashBlame.name("a::(anonymous namespace)::f(int (*)(int))"));
    assertEquals("com.a.B$C.d", CrashBlame.name("com.a.B$C.d"));
  }

  private static String java(int n, String cause) {
    StringBuilder b = new StringBuilder("@@ 1000\n");
    for (int i = 0; i < n; i++) b.append("@J main\n@E java.lang.RuntimeException: Failed to start service\n@A com.android.server.SystemServer.run(SystemServer.java:1)\n@C " + cause + "\n@A com.android.server.Demo.<init>(Demo.java:7)\n@A com.android.server.SystemServer.x(SystemServer.java:9)\n");
    return b + "@@@ 0\n";
  }

  @Test public void javaExceptionsCount() throws IOException {
    Tombstones.Found f = Tombstones.parse(java(5, "java.lang.IllegalStateException: no such map"));
    assertEquals(0, f.count);
    assertEquals(4, f.javas.size());
    CrashBlame b = CrashBlame.of(f, "zygote");
    assertEquals(Where.SYSTEM, b.where);
    assertEquals("com.android.server.Demo.<init>（java.lang.IllegalStateException: no such map）", b.text);
    assertEquals(CrashBlame.NONE, CrashBlame.of(f, "surfaceflinger"));
    assertEquals(Where.GRAPHICS, CrashBlame.of(Tombstones.parse(java(3, "java.lang.IllegalStateException: SurfaceFlinger is gone")), "zygote").where);
    assertNotEquals("", f.details(3000));
    assertTrue(f.details(3000), f.details(3000).startsWith("system_server 的 Java 异常至少 4 次，最近一次（线程 main）：\njava.lang.RuntimeException: Failed to start service\nCaused by: java.lang.IllegalStateException: no such map\n  at com.android.server.Demo.<init>(Demo.java:7)\n"));
  }

  // ---- 接着怎么办 ----

  private BootVerdict ended(BootVerdict v, Tombstones.Found f, int exit) {
    if (f != null) v.crashes(f);
    return v.end(exit, 8, false);
  }

  /** 同一处反复崩、和图形没关系：最多原样再开一次，不去掉直通、加速、KernelSU */
  @Test public void aSystemFaultGetsOnePlainRetry() throws IOException {
    Tombstones.Found f = found(4, "system_server", SYS);
    for (int kind = 0; kind < 3; kind++) {
      BootDoctor d = new BootDoctor(null);
      for (int i = 0; i < 2; i++) {
        // 反复崩溃、只崩过一次就没了、init 说是 critical 的
        BootVerdict v = kind == 0 ? loop(4) : new BootVerdict();
        if (kind == 2) v.line("init: critical process 'zygote' exited 4 times before boot completed", 60);
        ended(v, f, kind == 1 ? 1 : 99);
        assertEquals("只崩过一次的，第一回还说不准", kind != 1, v.systemFault());
        BootDoctor.Plan p = d.next(v, false, kind != 1, ALL, AT);
        assertEquals(new BootVerdict.Kind[] {BootVerdict.Kind.LOOP, BootVerdict.Kind.CRASH, BootVerdict.Kind.CRITICAL}[kind], v.kind);
        assertEquals(kind != 1 || i == 1, v.systemFault() && v.notGpu());
        assertTrue(v.cause(), v.cause().contains("libdemo.so 的 demo::Map::abortOnMismatch") && !LogDigest.isCrash(v.cause()));
        assertEquals(i == 0, p.again);
        assertTrue(d.off.isEmpty());
        if (i == 0) assertEquals(Remedy.AGAIN, p.remedy);
        else assertTrue(p.text, p.text.endsWith("原样再开过一次，还是不行。看起来和图形没有关系，换开机方式多半没有用。请复制诊断摘要发给开发者"));
      }
    }
  }

  /** 用户等不下去关掉的：系统的毛病不换东西；不知道的、图形的先换兼容图形 */
  @Test public void whatTheNextBootLeavesOut() throws IOException {
    for (int i = 0; i < 3; i++) {
      BootVerdict v = loop(4);
      if (i > 0) v.crashes(found(4, "system_server", i == 1 ? SYS : GFX));
      v.ours = true;
      v.end(137, 8, false);
      assertEquals("关掉时的退出码不算", BootVerdict.Kind.LOOP, v.kind);
      assertEquals(i != 1, !v.notGpu());
      BootDoctor d = new BootDoctor(null);
      assertEquals(i == 1 ? null : Remedy.GPU, d.stalled(v, ALL, AT));
      assertEquals(i == 1, d.off.isEmpty());
    }
    BootVerdict v = loop(4);
    v.ours = true;
    v.end(0, 8, false);
    assertEquals("没有直通：一次开机里已经崩了好几次，不用原样再试", Remedy.ACCEL, new BootDoctor(null).stalled(v, EnumSet.of(Remedy.ACCEL, Remedy.SAFE), AT));
  }

  @Test public void unknownLoopsKeepTheOldOrder() {
    BootDoctor d = new BootDoctor(null);
    List<Remedy> l = new ArrayList<>();
    for (BootDoctor.Plan p; (p = d.next(ended(loop(5), null, 99), false, true, ALL, AT)).again; ) l.add(p.remedy);
    assertEquals("[GPU, ACCEL, SAFE]", l.toString());
  }

  /** 只有直通开着、每次都崩在图形里，才替用户重启 */
  @Test public void onlyGraphicsLoopsAreRestarted() throws IOException {
    BootVerdict v = loop(4);
    BootDoctor d = new BootDoctor(null);
    assertFalse(d.gpuFirst(v));
    v.crashes(found(4, "system_server", SYS));
    assertFalse(d.gpuFirst(v));
    String t = d.loopText(v, ALL);
    assertTrue(t, t.contains("再等也开不到桌面，可以关机了。看起来和图形没有关系，换开机方式多半没有用。") && t.endsWith(BootDoctor.ASK));
    v.crashes(found(4, "system_server", GFX));
    assertTrue(d.gpuFirst(v));
    d.measured = true;
    assertFalse("测试开的机", d.gpuFirst(v));
    d.measured = false;
    d.tried.add(Remedy.GPU);
    assertFalse("试过了", d.gpuFirst(v));
  }

  private static Tombstones.Found memory() throws IOException {
    StringBuilder b = new StringBuilder();
    for (int i = 3; i > 0; i--) b.append(abort(i, "zygote64", "Jit thread pool", "000000000005f2c0  /apex/com.android.art/lib64/libartbase.so (__clear_cache+56)").replace("signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------", "signal 11 (SIGSEGV), code 2 (SEGV_ACCERR), fault addr 0x1000"));
    return Tombstones.parse(String.format(MEM, b, 3));
  }

  private String ways(BootDoctor d, Set<Remedy> on) throws IOException {
    List<Remedy> l = new ArrayList<>();
    BootDoctor.Plan p;
    while ((p = d.next(ended(loop(4), memory(), 99), false, true, on, AT)).again) l.add(p.remedy);
    assertTrue(p.text, p.text.contains("还是不行。看起来和图形没有关系，换开机方式多半没有用。"));
    return l.toString();
  }

  /** 访问内存出的错：图形不用换，同址加速、快速模式照样一样样去掉；两样都没开的只原样再开一次 */
  @Test public void memoryFaultsKeepTheAccelerationRemedies() throws IOException {
    BootVerdict v = loop(4);
    v.crashes(memory());
    assertTrue(v.systemFault() && v.notGpu() && v.blame().memory);
    BootDoctor d = new BootDoctor(null);
    String t = d.loopText(v, ALL);
    assertTrue(t, t.contains("看起来和图形没有关系，可能和快速模式有关。关掉再开机时会先用：不带同址加速。") && !t.contains("多半没有用"));
    assertTrue("只是说说，什么都还没换", d.off.isEmpty() && d.tried.isEmpty());
    v.ours = true;
    v.end(0, 8, false);
    assertEquals(Remedy.ACCEL, d.stalled(v, ALL, AT));

    assertEquals("[ACCEL, SAFE]", ways(new BootDoctor(null), ALL));
    assertEquals("[SAFE]", ways(new BootDoctor(null), EnumSet.of(Remedy.GPU, Remedy.SAFE)));
    assertEquals("[AGAIN]", ways(new BootDoctor(null), EnumSet.of(Remedy.RAMDISK)));
  }

  // ---- 带着虚拟电池：系统自己的毛病也要不带它试一次 ----

  private static Set<Remedy> with(Set<Remedy> s) {
    Set<Remedy> r = EnumSet.of(Remedy.BATTERY);
    r.addAll(s);
    return r;
  }

  /** 四种样子的系统毛病：反复退出、只崩一次就停了、init 说是 critical、Java 异常 */
  private BootVerdict fault(int kind) throws IOException {
    BootVerdict v = kind == 0 || kind == 3 ? loop(4) : new BootVerdict();
    if (kind == 2) v.line("init: critical process 'zygote' exited 4 times before boot completed", 60);
    return ended(v, kind == 3 ? Tombstones.parse(java(4, "java.lang.IllegalStateException: bad battery")) : found(4, "system_server", SYS), kind == 1 ? 1 : 99);
  }

  @Test public void aSystemFaultAlsoTriesWithoutTheBattery() throws IOException {
    for (int kind = 0; kind < 4; kind++) for (Set<Remedy> on : java.util.Arrays.asList(EnumSet.of(Remedy.BATTERY), with(ALL))) {
      BootDoctor d = new BootDoctor(null);
      BootDoctor.Plan p = d.next(fault(kind), false, true, on, AT);
      assertTrue(p.text, p.again && p.remedy == Remedy.AGAIN && d.off.isEmpty());
      p = d.next(fault(kind), false, true, on, AT);
      assertTrue(p.text, p.again && p.remedy == Remedy.BATTERY && p.text.endsWith("这就再开一次：不带虚拟电池"));
      assertEquals("只去掉它", EnumSet.of(Remedy.BATTERY), d.off);
      Set<Remedy> rest = EnumSet.copyOf(on);
      rest.remove(Remedy.BATTERY);
      p = d.next(fault(kind), false, true, rest, AT);
      assertFalse(p.again);
      assertEquals(null, p.remedy);
      assertTrue(p.text, p.text.endsWith("试过不带虚拟电池、原样再开，还是不行。看起来和图形没有关系，换开机方式多半没有用。请复制诊断摘要发给开发者"));
    }
  }

  /** 还开着时就说得出下次怎么开；用户停掉以后，下次不带它 */
  @Test public void aStoppedLoopLeavesTheBatteryOut() throws IOException {
    for (int kind = 0; kind < 4; kind += 3) {
      BootVerdict v = fault(kind);
      v.ours = true;
      BootDoctor d = new BootDoctor(null);
      String t = d.loopText(v, with(ALL));
      assertTrue(t, t.contains("看起来和图形没有关系，可能和虚拟电池有关。关掉再开机时会先用：不带虚拟电池。") && !t.contains("快速模式") && !t.contains("多半没有用"));
      assertTrue("只是说说", d.off.isEmpty() && d.tried.isEmpty());
      assertEquals(Remedy.BATTERY, d.stalled(v, with(ALL), AT));
      assertEquals(EnumSet.of(Remedy.BATTERY), d.off);
      // 下次照这样开，还是不行：没有别的了
      BootDoctor n = new BootDoctor(new BootDoctor.Memory("k", BootDoctor.Memory.NEXT, d, "", null, 0));
      assertEquals(EnumSet.of(Remedy.BATTERY), n.off);
      assertTrue(n.loopText(v, ALL).contains("换开机方式多半没有用"));
      assertEquals(null, n.stalled(v, ALL, AT));
    }
  }

  /** 访问内存出的错：先是同址加速、快速模式，最后是它；那两样都没开的，原样再开一次以后就是它 */
  @Test public void memoryFaultsEndWithTheBattery() throws IOException {
    assertEquals("[ACCEL, SAFE, BATTERY]", ways(new BootDoctor(null), with(ALL)));
    assertEquals("[SAFE, BATTERY]", ways(new BootDoctor(null), with(EnumSet.of(Remedy.GPU, Remedy.SAFE))));
    assertEquals("[AGAIN, BATTERY]", ways(new BootDoctor(null), EnumSet.of(Remedy.BATTERY)));
    BootVerdict v = loop(4);
    v.crashes(memory());
    v.ours = true;
    BootDoctor d = new BootDoctor(null);
    d.tried.addAll(EnumSet.of(Remedy.ACCEL, Remedy.SAFE));
    assertEquals(Remedy.BATTERY, d.stalled(v, with(ALL), AT));
    assertEquals(Remedy.BATTERY, new BootDoctor(null).stalled(v, EnumSet.of(Remedy.BATTERY), AT));
  }

  /** 编译 bpf 程序：访问内存出的错最先怪它；别的系统毛病原样再开一次以后就是它 */
  @Test public void systemFaultsBlameTheBpfCompilerFirst() throws IOException {
    Set<Remedy> on = with(ALL);
    on.add(Remedy.JIT);
    assertEquals("[JIT, ACCEL, SAFE]", ways(new BootDoctor(null), EnumSet.of(Remedy.JIT, Remedy.ACCEL, Remedy.SAFE)));
    assertEquals("[DIRECT, JIT, ACCEL]", ways(new BootDoctor(null), EnumSet.of(Remedy.DIRECT, Remedy.JIT, Remedy.ACCEL)));
    assertEquals("[JIT]", ways(new BootDoctor(null), EnumSet.of(Remedy.JIT)));
    BootDoctor d = new BootDoctor(null);
    assertTrue(d.loopText(fault(0), on).contains("看起来和图形没有关系，可能和编译 bpf 程序有关。关掉再开机时会先用：不编译 bpf 程序。"));
    assertEquals(Remedy.AGAIN, d.next(fault(0), false, true, on, AT).remedy);
    assertEquals(Remedy.JIT, d.next(fault(0), false, true, on, AT).remedy);
    on.remove(Remedy.JIT);
    assertEquals(Remedy.BATTERY, d.next(fault(0), false, true, on, AT).remedy);
  }

  /** 虚拟基带：系统自己的毛病，换图形没有用，但要不带它试一次 */
  @Test public void systemFaultsAlsoTryWithoutTheModem() throws IOException {
    Set<Remedy> on = with(ALL);
    on.add(Remedy.MODEM);
    BootDoctor d = new BootDoctor(null);
    assertTrue(d.loopText(fault(0), on).contains("可能和虚拟基带有关。关掉再开机时会先用：不带虚拟基带。"));
    assertEquals(Remedy.AGAIN, d.next(fault(0), false, true, on, AT).remedy);
    assertEquals(Remedy.MODEM, d.next(fault(0), false, true, on, AT).remedy);
    on.remove(Remedy.MODEM);
    assertEquals(Remedy.BATTERY, d.next(fault(0), false, true, on, AT).remedy);
    assertEquals("[AGAIN, MODEM]", ways(new BootDoctor(null), EnumSet.of(Remedy.MODEM)));
  }

  /** 次数用完了还没轮到它：说清楚下次接着试它，下次真的是它 */
  @Test public void theBatteryIsNotForgottenWhenTheTriesRunOut() throws IOException {
    BootDoctor d = new BootDoctor(null);
    for (int i = 0; i < 3; i++) assertTrue(d.next(ended(loop(5), null, 99), false, true, with(ALL), AT).again);
    d.tried.remove(Remedy.BATTERY);  // 前三次试的是别的
    d.off.remove(Remedy.BATTERY);
    BootDoctor.Plan p = d.next(fault(0), false, true, with(ALL), AT);
    assertTrue(p.text, !p.again && p.remedy == Remedy.BATTERY && p.text.contains("可能和虚拟电池有关。再点开机先按平时的方式开一次，还不行就接着试：不带虚拟电池。"));
    BootDoctor n = new BootDoctor(new BootDoctor.Memory("k", BootDoctor.Memory.MORE, d, "", null, 0));
    assertEquals(Remedy.AGAIN, n.next(fault(0), false, true, with(ALL), AT).remedy);
    assertEquals(Remedy.BATTERY, n.next(fault(0), false, true, with(ALL), AT).remedy);
    // 上次已经不带它试过的，不再试
    d.tried.add(Remedy.BATTERY);
    n = new BootDoctor(new BootDoctor.Memory("k", BootDoctor.Memory.MORE, d, "", null, 0));
    assertEquals(null, n.stalled(ended(loop(4), found(4, "system_server", SYS), 99), with(ALL), AT));
  }

  private BootVerdict once(String process, String... own) throws IOException {
    return ended(new BootVerdict(), found(1, process, own), 139);
  }

  /** 崩过一次不等于就是它弄停的：先原样再开一次，下一次崩在别处（或者没崩）就照样一样样换 */
  @Test public void twoDifferentCrashesKeepTheRemedies() throws IOException {
    String[] other = {"0000000000002000  /system/lib64/libother.so (other::run()+4)"};
    for (int i = 0; i < 2; i++) {
      BootDoctor d = new BootDoctor(null);
      BootVerdict v = once("system_server", SYS);
      assertEquals(BootVerdict.Kind.CRASH, v.kind);
      assertFalse(v.systemFault() || v.notGpu());
      assertEquals(Remedy.AGAIN, d.next(v, false, false, ALL, AT).remedy);
      v = i == 0 ? once("system_server", other) : ended(new BootVerdict(), null, 139);
      BootDoctor.Plan p = d.next(v, false, false, ALL, AT);
      assertTrue(p.text, p.again && p.remedy == Remedy.GPU && !v.systemFault() && !v.notGpu());
      // 换了兼容图形还崩在同一处：不用再换了
      v = once("system_server", other);
      p = d.next(v, false, false, EnumSet.of(Remedy.ACCEL, Remedy.SAFE), AT);
      assertEquals(i == 1, p.again);
      assertEquals(i == 0, v.systemFault());
      if (i == 0) assertTrue(p.text, p.text.contains("试过兼容图形、原样再开，还是不行。看起来和图形没有关系"));
    }
  }

  /** installd 这些单独崩一次，init 自己会拉起来：说明不了虚拟机为什么停 */
  @Test public void aHelperCrashExplainsNothing() throws IOException {
    for (String s : new String[] {"/system/bin/installd", "/system/bin/netd", "/system/bin/vold", "/system/bin/keystore2", "/system/bin/servicemanager"}) {
      BootVerdict v = once(s, SYS);
      assertEquals(s, BootVerdict.Kind.UNKNOWN, v.kind);
      assertEquals(Remedy.GPU, new BootDoctor(null).next(v, false, false, ALL, AT).remedy);
    }
    BootVerdict v = once("/system/bin/surfaceflinger", SYS);
    assertEquals("图形服务自己崩的，栈里没有图形的库也算图形", Where.GRAPHICS, v.blame().where);
    assertEquals(Remedy.GPU, new BootDoctor(null).next(v, false, false, ALL, AT).remedy);
  }

  /** 别的进程跟着一起崩：最近 4 个里凑不够 3 个 system_server，往前多数几个 */
  @Test public void otherCrashesInBetweenDoNotHideIt() throws IOException {
    StringBuilder b = new StringBuilder();
    for (int i = 9; i > 0; i--) b.append(i % 2 == 0 ? abort(i, "system_server", "main", SYS) : abort(i, "/vendor/bin/hw/audio.service", "main", "0000000000003000  /vendor/lib64/libaudio.so (f+4)"));
    Tombstones.Found f = Tombstones.parse(String.format(MEM, b, 9));
    assertEquals("4 5", f.crashes.size() + " " + f.older.size());
    BootVerdict v = loop(8);
    v.crashes(f);
    assertTrue(v.cause(), v.systemFault() && v.cause().contains("system_server 反复崩溃（8 次），每次都在同一处：libdemo.so"));
    assertTrue("显示的还是 4 个", f.details(9000).endsWith("（还有 5 个略）\n"));
  }

  /** 反复崩溃的虚拟机后来被手机关掉：原因还是它，不怪直通，也不马上再开 */
  @Test public void killedWhileLooping() throws IOException {
    for (int exit : new int[] {137, 9}) for (int i = 0; i < 3; i++) {
      BootVerdict v = loop(4);
      ended(v, i == 0 ? null : found(4, "system_server", i == 1 ? SYS : GFX), exit);
      assertEquals(BootVerdict.Kind.HOST_KILLED, v.kind);
      assertTrue(v.cause(), v.cause().startsWith("安卓开机要用的") && v.cause().contains("（4 次）") && v.cause().endsWith("。后来虚拟机被手机系统关掉了"));
      assertEquals(i == 1, v.notGpu());
      BootDoctor.Plan p = new BootDoctor(null).next(v, false, false, ALL, AT);
      assertFalse(p.again);
      assertFalse(p.text, p.text.contains("内存不够"));
      assertEquals(p.text, i == 1, p.text.contains("看起来和图形没有关系，换开机方式多半没有用"));
    }
    assertEquals("没有反复崩溃的照旧", "虚拟机被手机系统关掉了", loop(3).end(137, 8, false).cause());
  }

  /** 看到过系统自己反复崩溃，后来内核又停了：再试也不从兼容图形试起 */
  @Test public void aPanicAfterASystemLoopDoesNotBlameGraphics() throws IOException {
    BootVerdict v = loop(4);
    v.line("Kernel panic - not syncing: demo", 80);
    ended(v, found(4, "system_server", SYS), 134);
    assertEquals(BootVerdict.Kind.PANIC, v.kind);
    assertTrue(v.notGpu());
    assertEquals(Remedy.AGAIN, new BootDoctor(null).next(v, false, false, ALL, AT).remedy);
  }

  /** 救援程序在反复崩溃以后要清数据：不照做，原因说清楚 */
  @Test public void aWipeAfterALoopNamesTheLoop() throws IOException {
    BootVerdict v = loop(5);
    v.crashes(found(4, "system_server", SYS));
    v.line("init: Received sys.powerctl='reboot,recovery' from pid: 900 (system_server)", 90);
    v.end(99, 8, false);
    assertEquals(BootVerdict.Kind.WIPE_REQUEST, v.kind);
    assertTrue(v.cause(), v.cause().contains("反复崩溃（5 次）") && v.cause().contains("libdemo.so") && v.cause().contains("要求进恢复模式"));
    assertFalse(new BootDoctor(null).next(v, false, true, ALL, AT).again);
  }

  /** 摘要自己也从日志里数，换了一台、App 重开过也说得出 */
  @Test public void theDigestCountsToo() {
    List<String> log = new ArrayList<>();
    for (int boot = 0; boot < 2; boot++) {
      log.add("[   0.3] Linux version 7.2.99 (build-user@build-host)");
      for (int i = 0; i < (boot == 0 ? 5 : 2); i++) {
        log.add(String.format(Locale.ROOT, "[%6.1f] init: Service 'zygote' (pid %d) received SIGKILL", 17.8 + 12 * i, 500 + i));
        log.add(String.format(Locale.ROOT, "[%6.1f] init: Sending SIGKILL to service 'zygote' (pid %d) process group...", 17.8 + 12 * i, 500 + i));
      }
    }
    String d = LogDigest.digest(log, "dev", VmEngine.ERR_LINE);
    assertTrue(d, d.contains("==反复退出==\n更早的一次开机：到桌面之前，服务 zygote 自己退出了 5 次（开机第 17.8、29.8、41.8、53.8、65.8 秒）"));
    assertFalse(LogDigest.digest(log.subList(11, log.size()), "dev", VmEngine.ERR_LINE).contains("==反复退出=="));
    d = LogDigest.headline(d, "原因\n第二行");
    assertTrue(d, d.startsWith("==诊断摘要==\n原因 第二行\ndev"));
    assertEquals("没有原因就不动", d, LogDigest.headline(d, ""));
  }
}
