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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** GPU 直通的纯逻辑：内核参数、渲染器特性、看护、测试的判定和存盘。不要 Android */
public class GpuPassTest {
  // ---- 参数 ----

  @Test public void kernelArgs() {
    assertEquals(Arrays.asList("kgslpt=1", "vmbuf=/c/vmbuf.sock", "vm.gpu=turnip", "androidboot.hardwareegl=angle"), GpuPass.args("/c/vmbuf.sock", false));
    List<String> l = GpuPass.args("/c/vmbuf.sock", true);
    assertEquals("androidboot.debug.hwui.renderer=skiavk", l.get(4));
    // 附加内核参数里写了的让开
    List<String> cmd = new ArrayList<>();
    RunMode.injectKnobs(true, l, cmd, Collections.singletonList("androidboot.hardwareegl=emulation"));
    assertEquals(4, cmd.size());
    assertFalse(RunMode.hasKey(cmd, "androidboot.hardwareegl"));
  }

  @Test public void selftestArgsHaveNoUserdata() {
    List<String> l = GpuCheck.vmArgs("/s.img", "/v.img", "/c/vmbuf.sock", "nobin");
    assertTrue(l.toString(), l.containsAll(Arrays.asList("cohost=all", "kgslpt=1", "vmbuf=/c/vmbuf.sock", "vm.gpu.selftest=only", "ubd0r=/s.img", "ubd1r=/v.img",
        "vm.disks=system,vendor", "vm.prop.debug.mesa.tu.debug=nobin")));
    assertTrue("这种开机不看护", CohostGuard.testBoot(l));
    assertFalse(RunMode.hasKey(GpuCheck.vmArgs("/s", "/v", null, ""), "vmbuf"));
    assertFalse(l.toString().contains("userdata") || RunMode.hasKey(l, "ubd2"));
  }

  @Test public void rendererFeatures() {
    assertEquals("A:enabled,AhbColorBuffer:enabled", GpuPass.withFeature("A:enabled", true));
    assertEquals("AhbColorBuffer:enabled", GpuPass.withFeature("", true));
    assertEquals("A:enabled", GpuPass.withFeature("A:enabled", false));
    assertEquals("A:enabled,B:disabled", GpuPass.base("A:enabled,AhbColorBuffer:enabled,B:disabled"));
    assertEquals("", GpuPass.base("AhbColorBuffer:enabled"));
    assertFalse(GpuPass.hasFeature(null) || GpuPass.hasFeature("") || GpuPass.hasFeature("XAhbColorBuffer:enabled") || GpuPass.hasFeature("AhbColorBuffer:disabled"));
  }

  @Test public void whatTheUserTypes() {
    assertEquals("nobin,noubwc", GpuPass.debug(" nobin, noubwc ,"));
    assertEquals("", GpuPass.debug(null));
    assertNull(GpuPass.debug("nobin;reboot"));
    assertNull(GpuPass.debug("a=b"));
    assertNull(GpuPass.debug(new String(new char[90]).replace('\0', 'a')));
    assertEquals(GpuPass.STD, GpuPass.mode("venus"));
    assertEquals(GpuPass.TURNIP, GpuPass.mode("turnip"));
  }

  @Test public void whyNot() {
    assertNull(GpuPass.blocked(true, true, null));
    assertEquals(GpuPass.NO_COHOST, GpuPass.blocked(false, true, null));
    assertEquals(GpuPass.NO_DRIVER, GpuPass.blocked(false, false, null));
    assertEquals("上次没成：x", GpuPass.blocked(true, true, "x"));
  }

  @Test public void liveLines() {
    String t = GpuPass.live("GLES: Google (Qualcomm), ANGLE (Vulkan 1.3 (Turnip Adreno (TM) 830))\nTotal missed frame count: 3\n==启动信息==\n\nkgslpt: gate=on", "gets=5", 9999);
    assertTrue(t, t.contains("GLES: Google") && t.contains("missed frame count: 3") && t.contains("渲染器：gets=5"));
    assertFalse("不能冒充标题", t.contains("==启动信息=="));
    assertTrue(GpuPass.turnipLine("GLES: ANGLE (Turnip Adreno)"));
    assertTrue(GpuPass.live("aaaaaaaaaa\nbbbbbbbbbb\nc", null, 15).endsWith("（还有 2 行略）\n"));
    assertEquals("", GpuPass.live(null, "", 100));
  }

  /** 问虚拟机的脚本：换成假的 dumpsys / getprop 真跑一遍；没有 /proc/kgslpt 也不能算出错 */
  @Test public void liveScript() throws Exception {
    File f = File.createTempFile("live", ".sh");
    Files.write(f.toPath(), ("dumpsys() { printf 'x\\nGLES: Google, ANGLE (Turnip)\\n  Total missed frame count: 2\\n'; }\ngetprop() { echo \"<$1>\"; }\n"
        + GpuPass.LIVE_SCRIPT + "\n").getBytes(StandardCharsets.UTF_8));
    Process p = new ProcessBuilder("sh", f.getPath()).redirectErrorStream(true).start();
    byte[] b = new byte[4096];
    int n = 0, k;
    while ((k = p.getInputStream().read(b, n, b.length - n)) > 0) n += k;
    assertEquals(0, p.waitFor());
    assertEquals("GLES: Google, ANGLE (Turnip)\n  Total missed frame count: 2\negl=<ro.hardware.egl> hwui=<debug.hwui.renderer>\n", new String(b, 0, n, StandardCharsets.UTF_8));
    f.delete();
  }

  // ---- 看护 ----

  private static final String BAD = "vinit: VMGPU FAIL vmbuf errno=5", SF = "init: Service 'surfaceflinger' (pid 200) received signal 6";

  @Test public void theGuestSaysNo() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line("vinit: 第一阶段开始", false));
    assertFalse(g.retry());
    assertEquals(GpuGuard.FAIL, g.line("[    1.234567] " + BAD, false));
    assertTrue(g.retry() && g.failed());
    assertEquals("渲染器没有回答画面缓冲的请求（vmbuf errno=5）", g.why());
    // 只记一次，后面的结束、超时都不改原因
    assertEquals(GpuGuard.NONE, g.line(BAD, false));
    assertEquals(GpuGuard.NONE, g.ended(false, "内核"));
    assertEquals(GpuGuard.NONE, g.slow());
    assertTrue(g.why().contains("errno=5"));
  }

  @Test public void somethingElseSaysNo() {
    GpuGuard g = new GpuGuard();
    // 控制台回显、别的程序打的，不在行首
    assertEquals(GpuGuard.NONE, g.line("grep 'vinit: VMGPU FAIL x' log", false));
    assertEquals(GpuGuard.NONE, g.line(BAD, true));
    g.booted();
    assertEquals(GpuGuard.NONE, g.line(BAD, false));
    assertFalse(g.failed() || g.retry());
  }

  @Test public void graphicsServiceDiesTwice() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line(SF, false));
    assertEquals(GpuGuard.NONE, g.line("init: Service 'zygote' (pid 1) received signal 9", false));
    assertEquals(GpuGuard.FAIL, g.line("init: Service 'vendor.hwcomposer-3' (pid 9) exited with status 1", false));
    assertFalse("安卓还在跑，不自己重开", g.retry());
    GpuGuard ok = new GpuGuard();
    ok.line(SF, false);
    ok.booted();
    assertEquals("开完机以后的不算", GpuGuard.NONE, ok.line(SF, false));
    assertEquals(GpuGuard.NONE, ok.ended(false, "完成"));
    assertEquals(GpuGuard.NONE, ok.slow());
  }

  /** 自己停的：等了很久还没到桌面的才提一句；到过桌面、已经记过原因、不是自己停的都不提 */
  @Test public void stoppingAHungBoot() {
    assertFalse(new GpuGuard().hung(true, GpuGuard.HUNG_MS - 1));
    assertTrue(new GpuGuard().hung(true, GpuGuard.HUNG_MS));
    assertFalse(new GpuGuard().hung(false, GpuGuard.HUNG_MS));
    GpuGuard g = new GpuGuard();
    g.booted();
    assertFalse(!g.reached() || g.hung(true, GpuGuard.HUNG_MS));
    g = new GpuGuard();
    g.line(BAD, false);
    assertFalse(g.reached() || g.hung(true, GpuGuard.HUNG_MS));
    assertTrue(GpuGuard.leftText(true).contains("手机重启过") && !GpuGuard.leftText(false).contains("重启"));
  }

  @Test public void stoppingIsNotAFailure() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line(SF, true));
    assertEquals(GpuGuard.NONE, g.line(SF, true));
    assertEquals(GpuGuard.NONE, g.ended(true, "内核"));
    assertFalse(g.failed());
    assertEquals(GpuGuard.FAIL, new GpuGuard().ended(false, "内核"));
    assertEquals(GpuGuard.FAIL, new GpuGuard().slow());
  }

  /** vinit.c 里每个代码都要有中文；以后加了新的也不能空着 */
  @Test public void everyCodeOfVinitHasWords() throws Exception {
    String src = new String(Files.readAllBytes(new File("../../../android/vinit/vinit.c").toPath()), StandardCharsets.UTF_8);
    List<String> codes = new ArrayList<>();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("gpu_fail\\(\"(\\w+)\"|printf\\(\"(\\w+) errno=").matcher(src);
    while (m.find()) codes.add(m.group(1) != null ? m.group(1) : m.group(2));
    assertTrue(codes.toString(), codes.containsAll(Arrays.asList("nodriver", "nokgsl", "novmbuf", "open", "getprop", "vmbuf", "timeout", "probe", "nohal", "install")));
    for (String c : codes) assertFalse(c, GpuGuard.reason(c, "").startsWith("虚拟机里走不通"));
    assertTrue(GpuGuard.reason("new", "a==b").equals("虚拟机里走不通（new a= =b）"));
  }

  // ---- 测试的判定 ----

  private static final String[] PHONE_OK = {"GPU load PASS lib=/x", "GPU triangle PASS crc=1", "GPU syncmerge SKIP errno=38", "GPU done pass=2 fail=0 skip=1"};
  private static final String[] VM_OK = {"cohost: policy all, x", "vinit: gpu-selftest 开始（only）", "G2 begin PASS v=1", "G2 done pass=1 fail=0 skip=0", "vinit: gpu-selftest exit 0",
      "vinit: gpu-hello 开始", "GPU load PASS", "GPU cb.render PASS crc=2", "GPU done pass=2 fail=0 skip=0", "vinit: gpu-hello exit 0", "vinit: kgslpt: opens=3", "vinit: gpu-selftest 完，关机"};

  private static GpuCheck.Part judge(int part, int end, int code, String... lines) {
    GpuCheck.Judge j = new GpuCheck.Judge(part);
    for (String l : lines) j.line(l);
    return j.result(end, code, 1500);
  }

  private static String[] without(String[] l, String has, String... more) {
    List<String> r = new ArrayList<>();
    for (String s : l) if (!s.contains(has)) r.add(s);
    r.addAll(Arrays.asList(more));
    return r.toArray(new String[0]);
  }

  private static void bad(GpuCheck.Part p, int state, String... why) {
    assertEquals(p.why, state, p.state);
    for (String w : why) assertTrue(p.why, p.why.contains(w));
  }

  @Test public void thePhone() {
    GpuCheck.Part p = judge(GpuCheck.PHONE, CohostCheck.ENDED, 0, PHONE_OK);
    assertEquals(p.why, GpuCheck.OK, p.state);
    assertEquals("通过 2 项，跳过 1 项", p.why);
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 1, "GPU load PASS", "GPU clear FAIL step=submit vk=-4", "GPU done pass=1 fail=1 skip=0"), GpuCheck.FAIL, "1 项没过", "clear（step=submit vk=-4）");
    // 中途崩了、没跑起来、什么都没说就 0 退出、全跳过：都不算过
    p = judge(GpuCheck.PHONE, CohostCheck.ENDED, 139, "GPU load PASS");
    bad(p, GpuCheck.FAIL, "没跑完", "信号 11");
    p = judge(GpuCheck.PHONE, CohostCheck.ENDED, 1, "CANNOT LINK EXECUTABLE \"x\": library \"libhardware.so\" not found");
    bad(p, GpuCheck.FAIL, "没有结果", "退出码 1");
    assertTrue(p.lines.toString(), p.lines.get(0).startsWith("CANNOT LINK"));
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 0), GpuCheck.FAIL, "没有结果");
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 0, "GPU load SKIP", "GPU done pass=0 fail=0 skip=1"), GpuCheck.FAIL, "全都跳过了");
    bad(judge(GpuCheck.PHONE, CohostCheck.LATE, -1, "GPU load PASS"), GpuCheck.TIMEOUT, "120 秒没测完", "没跑完");
    // 丢了一行失败：以程序自己的总数为准
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 1, "GPU load PASS", "GPU done pass=1 fail=2 skip=0"), GpuCheck.FAIL, "2 项没过");
    // 都过了但退出时崩：也要说
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 139, PHONE_OK), GpuCheck.FAIL, "信号 11");
  }

  @Test public void theVm() {
    GpuCheck.Part p = judge(GpuCheck.VM, CohostCheck.ENDED, 0, VM_OK);
    assertEquals(p.why, GpuCheck.OK, p.state);
    assertTrue(p.lines.toString(), p.lines.contains("vinit: kgslpt: opens=3"));
    bad(judge(GpuCheck.VM, CohostCheck.ENDED, 0, without(VM_OK, "policy")), GpuCheck.FAIL, "没进同址模式");
    bad(judge(GpuCheck.VM, CohostCheck.ENDED, 0, without(VM_OK, "G2 ")), GpuCheck.FAIL, "转发自检没有结果");
    bad(judge(GpuCheck.VM, CohostCheck.ENDED, 0, without(VM_OK, "GPU ", "vinit: gpu-hello 没跑：挂载 vendor 失败（x）")), GpuCheck.FAIL, "gpu-hello 没跑：挂载 vendor");
    bad(judge(GpuCheck.VM, CohostCheck.ENDED, 134, "cohost: policy all, x", "G2 begin PASS", "Kernel panic - not syncing: y"), GpuCheck.FAIL, "内核停了");
    bad(judge(GpuCheck.VM, CohostCheck.ENDED, 137, without(VM_OK, "关机")), GpuCheck.FAIL, "被手机系统杀掉了");
    bad(judge(GpuCheck.VM, CohostCheck.STUCK, -1, VM_OK), GpuCheck.FAIL, "关不了机");
    GpuCheck.Judge j = new GpuCheck.Judge(GpuCheck.VM);
    assertFalse(j.over());
    j.line("vinit: gpu-selftest 完，关机");
    assertTrue(j.over());
  }

  // ---- 整份结果 ----

  private static GpuCheck.Report report(GpuCheck.Part phone, GpuCheck.Part vm) {
    GpuCheck.Report r = new GpuCheck.Report(1_700_000_000_000L, "134", "4 核 4096 MB");
    r.parts[0] = phone;
    r.parts[1] = vm;
    r.end = CohostCheck.Report.DONE;
    r.cur = 1;
    r.stats = "gets=7";
    return r;
  }

  @Test public void reportSaysWhereTheProblemIsAndSurvivesTheDisk() throws Exception {
    GpuCheck.Part ok = judge(0, CohostCheck.ENDED, 0, PHONE_OK), vm = judge(1, CohostCheck.ENDED, 0, VM_OK), no = judge(0, CohostCheck.ENDED, 1, "GPU load FAIL a\tb");
    assertTrue(report(ok, vm).passed());
    assertTrue(report(ok, no).summary(), report(ok, no).summary().contains("问题在转发或画面缓冲"));
    assertTrue(report(no, no).summary(), report(no, no).summary().contains("手机上就没过"));
    assertFalse(report(no, vm).passed());
    GpuCheck.Report r = report(ok, no);
    GpuCheck.Report b = GpuCheck.Report.parse(r.toText());
    assertNotNull(b);
    assertEquals(r.full(), b.full());
    File f = File.createTempFile("gpucheck", ".txt");
    r.save(f);
    assertEquals(r.toText(), GpuCheck.Report.load(f).toText());
    // 坏文件、写了一半的：当没有
    for (String s : new String[] {"", "v2\t1", "v1\tx", r.toText().substring(0, r.toText().indexOf("\nP\t", 60) + 1)}) assertNull(s, GpuCheck.Report.parse(s));
    f.delete();
    assertNull(GpuCheck.Report.load(f));
  }

  /** 没过要说下一步；取消的、没做完的、过了的不说 */
  @Test public void whatToDoNext() {
    GpuCheck.Part ok = judge(0, CohostCheck.ENDED, 0, PHONE_OK), vm = judge(1, CohostCheck.ENDED, 0, VM_OK), no = judge(0, CohostCheck.ENDED, 1, "GPU load FAIL x");
    assertNull(report(ok, vm).advice());
    assertFalse(report(ok, vm).bad());
    for (GpuCheck.Report r : new GpuCheck.Report[] {report(ok, no), report(no, no), report(no, vm)})
      assertTrue(r.advice(), r.bad() && r.advice().contains("先别打开") && r.advice().contains("点「复制」把结果发给开发者"));
    GpuCheck.Report r = report(ok, no);
    r.end = CohostCheck.Report.KILLED;
    assertTrue(r.advice(), r.bad() && r.advice().contains("再测一次"));
    r.end = CohostCheck.Report.CANCEL;
    assertTrue(!r.bad() && r.advice() == null);
    r.end = CohostCheck.Report.RUN;
    assertTrue(!r.bad() && r.advice() == null);
  }

  @Test public void theRenderersOwnLines() {
    assertEquals(Arrays.asList("渲染器：vmbuf：分配缓冲（cb=0）失败：x"),
        GpuCheck.gfxLines(Arrays.asList("vmgfx: vmbuf：第 1 条连接（pid 5）", "vmgfx: 显示窗口接上", "vmgfx: vmbuf：分配缓冲（cb=0）失败：x")));
    assertEquals(Arrays.asList("渲染器：vmbuf：第 1 条连接（pid 5）"), GpuCheck.gfxLines(Arrays.asList("vmgfx: vmbuf：第 1 条连接（pid 5）")));
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 100; i++) many.add("vmgfx: vmbuf：拒绝第 " + i + " 次");
    List<String> l = GpuCheck.gfxLines(many);
    assertEquals(GpuCheck.MAX_GFX + 1, l.size());
    assertTrue(l.toString(), l.get(0).endsWith("拒绝第 0 次") && l.get(l.size() - 1).endsWith("拒绝第 99 次") && l.toString().contains("中间 84 行略"));
  }

  @Test public void theDigestKeepsWhatFailed() {
    String[] many = new String[120];
    for (int i = 0; i < 119; i++) many[i] = "GPU s" + i + " PASS aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    many[119] = "GPU last FAIL why=1";
    String s = report(judge(0, CohostCheck.ENDED, 1, many), judge(1, CohostCheck.ENDED, 0, VM_OK)).section(1500);
    assertTrue(s.length() + "", s.length() <= 1500);
    assertTrue(s, s.contains("手机 GPU last FAIL why=1") && s.contains("虚拟机 vinit: kgslpt: opens=3") && s.contains("行略"));
  }

  @Test public void appGoneHalfway() {
    GpuCheck.Report r = new GpuCheck.Report(1, "134", "");
    r.cur = 1;
    r.settled(true);
    assertEquals(CohostCheck.Report.RUN, r.end);
    r.settled(false);
    assertEquals(CohostCheck.Report.KILLED, r.end);
    assertTrue(r.parts[1].why, r.parts[1].why.contains("App 没了"));
  }

  // ---- 流程：真的起 sh ----

  private static final class Fake implements GpuCheck.Host {
    final String[] sh;
    final List<String> saved = new ArrayList<>(), kills = new ArrayList<>();
    int cancelAt = -1;

    Fake(String phone, String vm) {
      sh = new String[] {phone, vm};
    }

    @Override public Process start(int p) throws IOException {
      if (sh[p] == null) throw new IOException("没有程序");
      File f = File.createTempFile("gpucheck", ".sh");  // 走文件：命令行参数里的中文在有的机器上会变成问号
      f.deleteOnExit();
      Files.write(f.toPath(), sh[p].getBytes(StandardCharsets.UTF_8));
      return new ProcessBuilder("sh", f.getPath()).redirectErrorStream(true).start();
    }
    @Override public void kill(Process p, boolean hard) {
      kills.add(hard ? "hard" : "soft");
      if (hard) p.destroyForcibly();
      else p.destroy();
    }
    @Override public void progress(int p) throws IOException {
      if (p == cancelAt) throw new GuestShell.Cancelled();
    }
    @Override public void save(GpuCheck.Report r) { saved.add(r.end + r.cur); }
    @Override public void line(int p, String l) {}
    @Override public String stats() { return "gets=1"; }
    @Override public long now() { return System.nanoTime() / 1_000_000; }
  }

  private static GpuCheck.Report run(Fake h) {
    GpuCheck k = new GpuCheck(h);
    k.phoneMs = k.vmMs = 1500;
    k.offMs = 300;
    k.softMs = k.hardMs = 700;
    k.tick = 20;
    return k.run(new GpuCheck.Report(1, "134", ""));
  }

  private static String echo(String... l) {
    StringBuilder b = new StringBuilder();
    for (String s : l) b.append("echo '").append(s).append("'\n");
    return b.toString();
  }

  @Test public void bothSteps() {
    Fake h = new Fake(echo(PHONE_OK), echo(VM_OK));
    GpuCheck.Report r = run(h);
    assertTrue(r.full(), r.passed());
    assertEquals("gets=1", r.stats);
    assertEquals(Arrays.asList("run0", "run1", "done1"), h.saved);
    // 手机上起不来，虚拟机照样测
    r = run(new Fake(null, echo(VM_OK)));
    assertTrue(r.full(), r.parts[0].why.equals("起不来：没有程序") && r.parts[1].state == GpuCheck.OK);
  }

  @Test public void hangingProgramsAreStopped() {
    Fake h = new Fake("trap '' TERM; echo GPU load PASS; while :; do sleep 0.1; done", echo(VM_OK) + "exec sleep 30");
    long t = System.nanoTime();
    GpuCheck.Report r = run(h);
    assertEquals(r.parts[0].why, GpuCheck.TIMEOUT, r.parts[0].state);
    assertTrue(r.parts[1].why, r.parts[1].why.contains("关不了机"));
    assertTrue(h.kills.toString(), h.kills.subList(0, 2).equals(Arrays.asList("soft", "hard")));
    assertTrue((System.nanoTime() - t) / 1_000_000 < 15_000);
  }

  @Test public void cancelled() {
    Fake h = new Fake(echo(PHONE_OK), "sleep 30");
    h.cancelAt = 1;
    GpuCheck.Report r = run(h);
    assertEquals(CohostCheck.Report.CANCEL, r.end);
    assertEquals(GpuCheck.OK, r.parts[0].state);
    assertEquals("取消了", r.parts[1].why);
  }
}
