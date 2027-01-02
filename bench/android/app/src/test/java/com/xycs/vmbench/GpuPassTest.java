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
    assertTrue(l.toString(), l.containsAll(Arrays.asList("cohost=all", "kgslpt=1", "vmbuf=/c/vmbuf.sock", "vm.gpu.selftest=only", "ubd0rd=/s.img", "ubd1rd=/v.img",
        "vm.disks=system,vendor", "vm.prop.debug.mesa.tu.debug=nobin")));
    assertTrue("这种开机不看护", CohostGuard.testBoot(l));
    assertFalse(RunMode.hasKey(GpuCheck.vmArgs("/s", "/v", null, ""), "vmbuf"));
    assertFalse(l.toString().contains("userdata") || l.toString().contains("ubd2"));
  }

  /** 渲染器的统计是一整行，v174 又长了：后半段 vmbuf 的错误计数不能被每行 480 字截掉 */
  @Test public void rendererStatsKeepTheVmbufHalf() {
    StringBuilder s = new StringBuilder("AHB 缓冲：feature=1");
    while (s.length() < 470) s.append(" made=12345");
    String t = GpuPass.live("", s + " present_stuck=12 present_stuck_ms=34 present_fourth=1 present_direct=99；vmbuf：live=3 get=9 enoent=0 notahb=0 einval=0 eio=7 enospc=0", 4000);
    assertTrue(t, t.contains("\n渲染器：vmbuf：live=3") && t.contains("eio=7 enospc=0"));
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
    // 查分块渲染时一次填全的那一串，换成对照用的那个词也放得下
    String all = "gmem,noresolvecntl,resolvedim,foveat0,rewindow,storesync,plainstore,rpnote";
    assertEquals(all, GpuPass.debug(all));
    assertEquals(GpuPass.STD, GpuPass.mode("venus"));
    assertEquals(GpuPass.TURNIP, GpuPass.mode("turnip"));
    assertEquals(GpuPass.ADRENO, GpuPass.mode("adreno"));
  }

  /** 填的词原样传给驱动，说明只加在后面。不说「和默认一样」：别的显卡默认不是这样 */
  @Test public void debugWordsAboutGmem() {
    assertEquals("gmem,resolvecntl", GpuPass.debug("gmem,resolvecntl"));
    for (String same : new String[] {"gmem", "gmem,resolvecntl", "resolvecntl,gmem", "gmem,resolvecntl,rpnote", "gmem,resolvecntl,a2dregs", "gmem,resolvecntl,noubwc"})
      assertTrue(same, GpuPass.debugShown(same).startsWith(same + "（强制分块渲染；看到花字"));
    assertEquals("sysmem（不分块，直接画到内存）", GpuPass.debugShown("sysmem"));
    assertTrue("sysmem 比 gmem 优先", GpuPass.debugShown("gmem,resolvecntl,sysmem").contains("不分块"));
    assertTrue(GpuPass.debugShown("noresolvecntl").contains("对照"));
    assertTrue(GpuPass.debugShown("gmem,resolvefull").contains("故意画坏"));
    for (String other : new String[] {"", "nobin", "nobin,noubwc", "resolvecntl,rpnote", "log_skip_gmem_ops"}) assertEquals(other, GpuPass.debugShown(other));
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
    // 放不下的一行行跳过，后面短的照样放
    assertEquals("aaaaaaaaaa\nc\n（还有 1 行略）\n", GpuPass.live("aaaaaaaaaa\nbbbbbbbbbb\nc", null, 15));
    assertEquals("", GpuPass.live(null, "", 100));
  }

  /** 12-24 的几份日志：命令一多，渲染器的计数、出错的命令和被拒的调用全被「还有 N 行略」吞了 */
  @Test public void liveKeepsWhatMatters() {
    StringBuilder o = new StringBuilder("GLES: Google, ANGLE (Turnip)\n  Total missed frame count: 236\negl=angle hwui=skiavk\nkgslpt: kgslpt v1\n");
    for (String s : new String[] {"state gate=ok", "calls total=35968 ok=35967 host_err=1", "hosterrs kinds=1 again=7", "fence live=433 made=7466 live_max=440", "wait n=45", "mem used=129482752", "hostfaults looks=5 faults=0 no=-95"})
      o.append("kgslpt: ").append(s).append(" x".repeat(60)).append('\n');
    String pf = " pf=5 pf0=0x4000100000/0x5 pf1=0x4000101000/0x5 pf2=0x4000102000/0x5 pf3=0x4000103000/0x5";
    String he = "kgslpt: hosterr 0 cmd=GPU_COMMAND err=-35 ctx=12 stat=0 n=1 pid=940 comm=RenderThread tgid=805 proc=ndroid.systemui first_ms=22001 last_ms=22003" + " ".repeat(30).replace(" ", "x") + pf;
    assertTrue(he.length() > 240);
    o.append(he).append('\n');
    for (int i = 0; i < 18; i++) o.append("kgslpt: cmd CMD").append(i).append(" cmd=0xc0180902 n=").append(100 + i).append(" err=0 ovh_p50_ns=2000 ovh_p99_ns=32000 host_p50_ns=1500 host_p99_ns=4500\n");
    o.append("kgslpt: cmd GPU_COMMAND cmd=0xc040094a n=341 err=1 ovh_p50_ns=1000\nkgslpt: cmd ALLOC cmd=0xc0300945 n=9 err=0 refused=1212 ovh_p50_ns=1000\n");
    for (int i = 0; i < 32; i++) o.append("kgslpt: unknown ").append(i).append(" cmd=0xc0300945 kind=einval seq=").append(i).append(" pid=700 comm=RenderEngine n=1\n");
    String t = GpuPass.live(o.toString(), "AHB 缓冲：made=3", GpuPass.LIVE_BUDGET);
    assertTrue(t, t.length() < GpuPass.LIVE_BUDGET + 30);
    for (String want : new String[] {"missed frame count: 236", "渲染器：AHB 缓冲：made=3", he + "\n", "live_max=440", "hostfaults looks=5 faults=0 no=-95", "cmd GPU_COMMAND cmd=0xc040094a n=341 err=1", "refused=1212", "CMD0 100、CMD1 101", "CMD17 117\n", "unknown cmd=0xc0300945 kind=einval comm=RenderEngine 次数=32 线程=32\n"})
      assertTrue(want + "\n----\n" + t, t.contains(want));
    assertTrue("要紧的在前", t.indexOf("hosterr 0") < t.indexOf("渲染器：") && t.indexOf("渲染器：") < t.indexOf("CMD0"));
  }

  /** 总数、最近 6 种 hosterr、出了错的命令、被拒的调用，budget 再小也在；其余的照旧受 budget 管 */
  @Test public void liveNeverCutsErrors() {
    StringBuilder o = new StringBuilder("GLES: Google, ANGLE (Turnip)\nkgslpt: state gate=ok\nkgslpt: calls total=9 ok=8 host_err=0 einval=1212\nkgslpt: fence live=1 live_max=440\nkgslpt: mem used=5 errs=0\nkgslpt: hosterrs kinds=48 again=7\n");
    for (int i = 0; i < 16; i++) o.append("kgslpt: hosterr ").append(i).append(" cmd=GPU_COMMAND err=-35 ctx=").append(i).append(" x".repeat(180)).append(" end").append(i).append('\n');
    o.append("kgslpt: cmd GETPROPERTY cmd=0xc0180902 n=7 err=0 refused=0 ovh_p50_ns=1\nkgslpt: cmd GPUOBJ_ALLOC cmd=0xc0300945 n=0 err=0 refused=1212 ovh_p50_ns=0\n");
    for (int i = 0; i < 64; i++) o.append("kgslpt: hostfd ").append(i).append(" type=dmabuf inode=").append(i).append('\n');
    for (int i = 0; i < 31; i++) o.append("kgslpt: unknown ").append(i).append(" cmd=0xc0300945 kind=einval seq=").append(i).append(" pid=").append(700 + i % 3).append(" comm=").append(i % 2 == 0 ? "RenderThread" : "GPU_completion").append(i < 10 ? " n=100" : "").append('\n');
    o.append("kgslpt: unknown 31 cmd=0xc0000999 kind=unknown seq=0 pid=1 comm=\n");
    for (int budget : new int[] {0, 300, 100000}) {
      String t = GpuPass.live(o.toString(), "AHB 缓冲：made=3", budget);
      for (int i = 0; i < 16; i++) assertEquals("内核先打新的\n" + t, i < 6, t.contains(" end" + i + "\n"));
      assertTrue(t.length() + "", t.length() <= budget + GpuPass.ERR_BUDGET + 40);
      for (String want : new String[] {"kgslpt: state gate=ok\n", "live_max=440\n", "hosterrs kinds=48 again=7\nkgslpt: hosterr 0 ", "hosterr 共 16 种，只列最近 6 种\n", "calls total=9 ok=8 host_err=0 einval=1212\n", "refused=1212", "kind=einval comm=RenderThread 次数=511 线程=16\n", "comm=GPU_completion 次数=510 线程=15\n", "cmd=0xc0000999 kind=unknown comm= 次数=1 线程=1\n"})
        assertTrue(want + "\n----\n" + t, t.contains(want));
      assertTrue("错在最前面", t.startsWith("kgslpt: state "));
      assertEquals(budget > 1000, t.contains("GLES:") && t.contains("hostfd 63 ") && !t.contains("行略"));
    }
    assertTrue(GpuPass.LIVE_SCRIPT.contains("head -n 200"));
  }

  /** 每一种行都来到最多、最长：总长还是有数的，总数那几行一行不少 */
  @Test public void liveIsBounded() {
    String x = "x".repeat(600);
    StringBuilder o = new StringBuilder();
    for (int i = 0; i < 16; i++) o.append("kgslpt: hosterr ").append(i).append(" cmd=GPU_COMMAND ").append(x).append('\n');
    for (int i = 0; i < 60; i++) o.append("kgslpt: cmd C").append(i).append(" cmd=0x1 n=9 err=5 ").append(x).append('\n');
    for (int i = 0; i < 32; i++) o.append("kgslpt: unknown ").append(i).append(" cmd=0x").append(i).append(" kind=einval seq=1 pid=1 comm=T").append(i).append(" n=1\n");
    for (String s : new String[] {"state", "calls", "hosterrs", "fence", "hostfaults"}) for (int i = 0; i < 5; i++) o.append("kgslpt: ").append(s).append(" no=").append(i).append(' ').append(x).append('\n');
    String t = GpuPass.live(o.toString(), x, GpuPass.LIVE_BUDGET);
    assertTrue(t.length() + "", t.length() <= GpuPass.LIVE_BUDGET + GpuPass.ERR_BUDGET + 40);
    for (String s : new String[] {"state no=0", "calls no=0", "hosterrs no=0", "fence no=0", "hostfaults no=0", "hosterr 5 ", "行略）"}) assertTrue(s, t.contains(s));
  }

  /** hosterr 和驱动的说明再多，也不能把丢进程、现场的行挤掉 */
  @Test public void hostErrorsDoNotPushFaultsOut() {
    LogDigest.Faults f = new LogDigest.Faults();
    for (int i = 0; i < 40; i++) {
      f.add("kgslpt: hosterr cmd=GPU_COMMAND err=-35 ctx=" + i + " " + "y".repeat(500), 0, 20 + i);
      f.add("kgslpt: note of pid 9 (R) of 8: device lost " + i, 0, 20 + i);
    }
    f.add("cohost: lost pid 812 (RenderThread): step=thread err=-1011, see fault #1", 0, 70);
    f.add("cohost: fault #1: sig 11", 0, 70);
    f.add("kgslpt: lost pid 812", 0, 70);
    List<String> l = f.lines();
    String all = String.join("\n", l);
    assertTrue(l.get(1), l.get(1).contains("cohost: lost pid 812") && l.get(2).contains("kgslpt: lost pid 812"));
    assertTrue(all, all.contains("#1 sig 11") && all.contains("device lost 0") && !all.contains("device lost 3\n") && all.length() < 4500);
    assertTrue(l.get(0), l.get(0).contains("手机 GPU 驱动没答应的共 40 行，只列前 5 行") && l.get(0).contains("驱动的说明共 40 行，只列前 3 行") && !l.get(0).contains("丢进程"));
    f.clear();
    assertTrue(f.lines().isEmpty());
  }

  /** 控制台上的 hosterr 行进「内核错误现场」：虚拟机自己已经没了、问不到 /proc 时只剩这个 */
  @Test public void hostErrorOnTheConsole() {
    LogDigest.Faults f = new LogDigest.Faults();
    String l = "kgslpt: hosterr cmd=GPU_COMMAND err=-35 ctx=12 stat=0 n=1 pid=940 comm=RenderThread tgid=805 proc=ndroid.systemui first_ms=22001 last_ms=22001 pf=0";
    assertFalse("「最后 N 行」里也要有", f.add(l, 0, 22.0));
    assertTrue(f.lines().toString(), f.lines().size() == 2 && f.lines().get(1).endsWith(l));
    String why = "kgslpt: note of pid 940 (RenderThread) of 805: device lost: GPU_COMMAND failed: Resource deadlock avoided (errno 35) (tu_kgsl_sync.h:189); ctx 12 sent 90 done 88 reset now guilty (1)";
    assertFalse(f.add(why, 0, 22.0));
    assertTrue(f.lines().toString(), f.lines().get(2).endsWith(why));
  }

  /** 调试选项 rpnote 说的渲染通道不是出错：另外列，不占「驱动的说明」的名额 */
  @Test public void renderPassNotesAreNotFaults() {
    LogDigest.Faults f = new LogDigest.Faults();
    for (int i = 0; i < 21; i++)
      f.add("kgslpt: note of pid 940 (RenderThread) of 805: rp mode=gmem bins=1x2 tile=1152x1216 layout=full fb=1080x2376 area=0:0+1080x2376 hwbin=0 sub=1 att=37x1ucs," + i, 0, 30 + i);
    List<String> l = f.lines();
    assertTrue(l.toString(), l.size() == 21 && l.get(0).contains("不是出错") && l.get(0).contains("共 21 行，只列前 20 行") && l.get(1).endsWith("att=37x1ucs,0"));
    f.add("kgslpt: note of pid 940 (RenderThread) of 805: device lost: x", 0, 60);
    l = f.lines();
    assertTrue(l.toString(), l.get(0).startsWith("现场报告 0 次") && l.get(1).endsWith("device lost: x") && l.get(2).contains("rpnote"));
    f.clear();
    assertTrue(f.lines().isEmpty());
  }

  /** rpnote 还说上传和不对齐的写回：一样不是出错 */
  @Test public void uploadAndStoreNotesAreNotFaults() {
    LogDigest.Faults f = new LogDigest.Faults();
    String up = "kgslpt: note of pid 940 (RenderThread) of 805: up fmt=9 tiling=ubwc img=1024x1024 area=5:7+23x31 row=24 off=3 aligned=0",
        st = "kgslpt: note of pid 940 (RenderThread) of 805: st path=2d fmt=37 tiling=ubwc img=1276x64 area=9:2+800x40 aligned=0";
    assertFalse(f.add(up, 0, 30));
    assertFalse(f.add(st, 0, 31));
    List<String> l = f.lines();
    assertTrue(l.toString(), l.size() == 3 && l.get(0).contains("不是出错") && l.get(1).endsWith(up) && l.get(2).endsWith(st));
  }

  // ---- 字形图三分钟（gpu-hello 的 texels.h）。v175 以前叫「字形图五分钟」，词也不一样，老结果照样要读得懂 ----

  private static final String[] TEX_OK = {"GPU load PASS entry=HMI", "GPU tiles.layer PASS info=clean bins=1x2 frames=900 ms=15000", "GPU tiles.glyph PASS info=clean bins=1x2 frames=2400 ms=15000 uploads=500000",
      "GPU tiles.junk SKIP info=corrupt bins=1x2 frames=1 ms=300 where=atlas why=shift shift=+16:+4 tex=r8 bad=9", "GPU tiles.texels PASS info=clean ok=4/4 ms=52000 beside=4000 junk=corrupt", "GPU done pass=8 fail=0 skip=1"},
      TEX_BAD = {"GPU load PASS entry=HMI", "GPU tiles.layer SKIP info=corrupt bins=1x2 frames=31 ms=700 where=layer grid=16x4 colors=5 way=clear size=1276x64 bad=768 in=0:16+928x12",
      "GPU tiles.glyph PASS info=clean bins=1x2 frames=2400 ms=15000 uploads=500000", "GPU tiles.retry.again SKIP info=corrupt bins=1x2 cell=layer frames=12 ms=300 where=layer grid=16x4",
      "GPU tiles.retry.sysmem PASS info=clean cell=layer frames=93 ms=900", "GPU tiles.retry.noubwc PASS info=clean bins=1x2 cell=layer frames=93 ms=900",
      "GPU tiles.retry.sync SKIP info=corrupt bins=1x2 cell=layer frames=40 ms=900 where=layer grid=16x4",
      "GPU tiles.texels SKIP info=corrupt ok=3/4 ms=52000 beside=4000 junk=clean again=corrupt where=layer bad=layer fix=sysmem/noubwc", "GPU done pass=5 fail=0 skip=4"};

  private static String[] inVm(String... gpu) {
    List<String> l = new ArrayList<>(Arrays.asList("cohost: policy all, x", "G2 begin PASS", "G2 done pass=1 fail=0 skip=0"));
    l.addAll(Arrays.asList(gpu));
    l.add("vinit: gpu-selftest 完，关机");
    return l.toArray(new String[0]);
  }

  private static GpuCheck.Report glyphs(String[] phone, String[] vm) {
    GpuCheck.Report r = new GpuCheck.Report(1_700_000_000_000L, "172", "4 核 4096 MB", true);
    r.parts[0] = judged(GpuCheck.PHONE, phone);
    r.parts[1] = judged(GpuCheck.VM, vm);
    r.end = CohostCheck.Report.DONE;
    return GpuCheck.Report.parse(r.toText());
  }

  private static GpuCheck.Part judged(int part, String... lines) {
    GpuCheck.Judge j = new GpuCheck.Judge(part, true);
    for (String l : lines) j.line(l);
    return j.result(CohostCheck.ENDED, 0, 61_000);
  }

  @Test public void glyphMinuteOnlyClaimsWhatItSaw() {
    GpuCheck.Report r = glyphs(TEX_OK, inVm(TEX_OK));
    assertTrue(r.glyph && r.passed() && !r.corrupt() && !r.bad());
    assertEquals("手机上画了三分多钟，虚拟机里画了一分多钟，字和透明层都没画错。只能说这次没碰到，不等于不会花", r.summary());
    assertNull(r.advice());
    assertTrue(r.full(), r.full().contains("\n字形图三分钟 ") && !r.full().contains("GPU 直通测试 "));
    // 格子不算项数
    assertEquals("通过 2 项", r.parts[0].why);
  }

  @Test public void glyphMinuteSaysWhereAndWhatHelped() {
    GpuCheck.Report r = glyphs(TEX_OK, inVm(TEX_BAD));
    assertTrue(r.summary(), !r.passed() && r.corrupt() && r.bad());
    assertEquals("手机上没画错；虚拟机里画坏了：离屏层（分块），换成 sysmem、noubwc 重跑没坏", r.summary());
    assertTrue(r.advice(), r.advice().contains("发给开发者") && r.advice().contains("兼容图形"));
    // 画坏了的那一步不能标「通过」
    assertEquals(GpuCheck.OK, r.parts[0].state);
    assertEquals(GpuCheck.FAIL, r.parts[1].state);
    assertEquals("画坏了：离屏层（分块），换成 sysmem、noubwc 重跑没坏", r.parts[1].why);
    // 字数不够：结论、原样再跑的、有用的在前，坏的那格也在
    String s = r.section(GpuCheck.MIN_BUDGET);
    assertTrue(s, s.length() <= GpuCheck.MIN_BUDGET && s.contains("虚拟机 " + TEX_BAD[7]) && s.contains("tiles.retry.again") && s.contains("tiles.retry.noubwc") && s.contains(TEX_BAD[1]));
    assertTrue(s, s.indexOf("tiles.texels SKIP") < s.indexOf("tiles.retry.again") && s.indexOf("tiles.retry.noubwc") < s.indexOf("tiles.layer SKIP"));
  }

  /** 原样重跑没再坏、画得不够多，都不能说哪个开关有用 */
  @Test public void glyphMinuteDoesNotGuessWhatHelped() {
    String[][] want = {
        {"again=clean where=layer bad=layer fix=unsure", "画坏了：离屏层（分块），原样重跑没再坏，看不出换哪个有用"},
        {"again=clean where=layer bad=layer fix=sysmem/noubwc", "画坏了：离屏层（分块），原样重跑没再坏，看不出换哪个有用"},
        {"again=corrupt where=layer bad=layer fix=none", "画坏了：离屏层（分块），换了几种选项还是坏"},
        {"again=corrupt where=atlas bad=glyph/glyph.sysmem fix=none untried=noubwc/sync", "画坏了：字形图（分块）、字形图（不分块），换选项重跑的画得不够多，看不出哪个有用"},
        {"again=corrupt where=atlas bad=glyph.sysmem fix=gmem/sync/clearsync", "画坏了：字形图（不分块），换成 gmem、flushall,syncdraw、clearsync 重跑没坏"},
        {"again=skip bad=layer fix=untested", "画坏了：离屏层（分块）"}, {"again=hang bad=layer fix=unsure", "画坏了：离屏层（分块）"}};
    for (String[] w : want)
      assertEquals(w[1], judged(GpuCheck.PHONE, "GPU load PASS", "GPU tiles.texels SKIP info=corrupt ok=3/4 ms=1 " + w[0], "GPU done pass=1 fail=0 skip=1").why);
  }

  /** 坏了当场查的：像什么、够不够三次；头两次的几行排在前面，后面的让位 */
  @Test public void glyphSaysWhatItLooksLike() {
    String[][] want = {
        {"say=late:3 where=screen bad=glyph fix=none", "画坏了：字形图（分块）。当场查的：说画完了，内容过一会才到内存，换了几种选项还是坏"},
        {"say=wrote:1 where=screen bad=glyph.alone/layer.pause fix=sleep/uncached", "画坏了：字形图（分块，旁边没有别的在画）、离屏层（分块，画画停停）。当场查的：写进内存的就是错的，重画就好（只有 1 次，还不能算），换成 画完多等 5 毫秒、不带缓存的内存 重跑没坏"},
        {"say=flush:3 where=screen bad=layer/glyph/+2 fix=none", "画坏了：离屏层（分块）、字形图（分块）、另外 2 种。当场查的：GPU 又动了一次那张图，CPU 才看到对的，像是没写到内存，换了几种选项还是坏"},
        {"say=map:3 where=screen bad=glyph fix=untested untried=sysmem", "画坏了：字形图（分块）。当场查的：GPU 那边是对的，CPU 看到的一直不对，换选项重跑的画得不够多，看不出哪个有用"},
        {"say=unsure:1 where=screen bad=glyph fix=none untried=sleep", "画坏了：字形图（分块）。当场查的：没查出来，换选项重跑的画得不够多，看不出哪个有用"}};
    for (String[] w : want)
      assertEquals(w[1], judged(GpuCheck.PHONE, "GPU load PASS", "GPU tiles.texels SKIP info=corrupt ok=5/6 ms=1 again=corrupt " + w[0], "GPU done pass=1 fail=0 skip=1").why);
    List<String> many = new ArrayList<>(Arrays.asList(TEX_BAD));
    for (int i = 1; i <= 6; i++) for (String part : new String[] {"", ".pix", ".look"}) many.add(1, "GPU tiles.hit" + i + part + " SKIP bad=1866240 up=1866240 low=0 rows=0-1439 map=0001ffff");
    String s = glyphs(TEX_OK, inVm(many.toArray(new String[0]))).section(2400);
    assertTrue(s, s.contains("tiles.hit1.look") && s.contains("tiles.hit2.pix") && s.indexOf("tiles.texels") < s.indexOf("tiles.hit2") && s.contains("tiles.layer SKIP") && (!s.contains("tiles.hit3") || s.indexOf("tiles.layer SKIP") < s.indexOf("tiles.hit3")));
    // 画面是对的，可是没画完就说画完了：不算没过，但要说
    TEX_OK[4] = TEX_OK[4].replace(" beside", " early=3 beside");
    try {
      GpuCheck.Report r = glyphs(TEX_OK, inVm(TEX_BAD));
      assertTrue(r.summary(), r.summary().startsWith("手机上没画错，但有 3 帧没画完就说画完了；"));
      r = glyphs(TEX_OK, inVm(TEX_OK));
      assertTrue(r.summary(), r.passed() && r.summary().endsWith("不等于不会花。手机上有 3 帧没画完就说画完了，虚拟机里有 3 帧没画完就说画完了"));
    } finally {
      TEX_OK[4] = TEX_OK[4].replace(" early=3", "");
    }
  }

  /** v175：没改过的画坏、改过的不坏，故意写坏的值每帧都坏。手机自己坏的要说是驱动 */
  @Test public void glyphSaysWhoDidIt() {
    String[] rows = {"GPU load PASS", "GPU tiles.layer.raw PASS info=clean bins=1x2 frames=1200 ms=30000 cr=1:0/900", "GPU tiles.hit1 SKIP info=corrupt cell=glyph.raw gmem=1 frame=321 slot=0 say=skip",
        "GPU tiles.hit1.reg SKIP hole=2064192/2064192 spill=0 store=4/4 read=ok cr=0/0 at=head diff=8816:0>1", "GPU tiles.glyph.raw SKIP info=corrupt bins=1x2 frames=1300 ms=30000 hits=2 bad_frames=5",
        "GPU tiles.flip SKIP info=zero zero=90/90 one=0/90 odd=0/0 read=ok ms=8000", "GPU tiles.leave SKIP info=skip reason=x", "GPU tiles.mix.fix PASS info=clean bins=1x2 frames=6000 ms=70000 runs=6 need=3000",
        "GPU tiles.probe.88e8 PASS info=clean frames=90 poke=88e8:1 skip=0/90", "GPU tiles.regs SKIP read=ok cr=1:0/2000,0:5/5 cmp=4 diff=8816:0>1:4", null, "GPU done pass=1 fail=0 skip=1"};
    String[][] want = {
        {"SKIP info=corrupt say=skip:3 cause=cr_cntl bad=glyph.raw/mix.raw fix=crcntl proof=flip", "画坏了：字形图（没改过的）、轮着画（没改过的）。当场查的：没画到字的地方漏了没写，留着上一帧的画面。原因查出来了：驱动有个寄存器（0x8816）一直没写，里面留着别的程序的值，GPU 就会漏掉一些地方不写。这一版的驱动已经改了，改过的没画坏，画的也够多了"},
        {"SKIP info=corrupt say=skip:3 cause=unread bad=glyph.raw/mix.fix fix=none", "画坏了：字形图（没改过的）、轮着画（改过的）。当场查的：没画到字的地方漏了没写，留着上一帧的画面。坏的和好的读到的寄存器都一样，不是这些寄存器引起的，原因还没查清。这一版驱动的改法没用，改过的还是坏"},
        {"SKIP info=corrupt cause=reg:88f0 bad=mix.busy fix=untested", "画坏了：轮着画（没改过的，旁边也在画）。多半是因为：驱动有个寄存器（0x88f0）没写，里面留着别的程序的值。这一版驱动的改法有没有用，这次说不准"},
        {"SKIP info=corrupt cause=reg:88d0 bad=mix.raw fix=untested", "画坏了：轮着画（没改过的）。画坏的时候有个寄存器（0x88d0）和平时不一样，它是驱动自己写的，为什么会变还没查清。这一版驱动的改法有没有用，这次说不准"},
        {"SKIP info=corrupt cause=can_break:8816 bad=mix.raw fix=crcntl proof=frames", "画坏了：轮着画（没改过的）。故意往一个寄存器（0x8816）里写坏的值，画面会照那个样子坏；平时画坏是不是因为它，这次没看到。这一版的驱动已经改了，改过的没画坏，画的也够多了"},
        {"SKIP info=corrupt cause=once bad=mix.raw fix=untested", "画坏了：轮着画（没改过的）。只抓到一次，看不出是哪个寄存器，再做一遍。这一版驱动的改法有没有用，这次说不准"},
        {"SKIP info=corrupt cause=not_caught bad=mix.raw fix=untested", "画坏了：轮着画（没改过的）。坏的那几帧正好没有记寄存器，再做一遍。这一版驱动的改法有没有用，这次说不准"},
        {"SKIP info=corrupt cause=mixed bad=mix.raw fix=untested", "画坏了：轮着画（没改过的）。几样证据对不上，原因还没查清。这一版驱动的改法有没有用，这次说不准"},
        {"SKIP info=corrupt cause=other bad=mix.raw again=corrupt fix=crcntl/sync", "画坏了：轮着画（没改过的），换成 改过的写法、flushall,syncdraw 重跑没坏。坏的样子和「没画到的地方漏了没写」不是一回事，原因还没查清"}};
    for (String[] w : want) {
      rows[10] = "GPU tiles.texels " + w[0];
      GpuCheck.Report r = glyphs(rows, inVm(TEX_OK));
      assertEquals("手机上不开虚拟机也画坏了：不是虚拟机的问题，是驱动。手机上" + w[1] + "；虚拟机里没画错", r.summary());
      assertTrue(r.advice(), r.bad() && r.advice().contains("驱动调试选项"));
      // 查寄存器的那几行、改过的那格，字数不够也要在
      String s = r.section(GpuCheck.MIN_BUDGET);
      for (String k : new String[] {"flip", "regs", "leave", "mix.fix"}) assertTrue(k + "\n" + s, s.contains("tiles." + k + " "));
    }
    // 只有虚拟机里坏：不许说是驱动
    assertTrue(glyphs(TEX_OK, inVm(rows)).summary().startsWith("手机上没画错；虚拟机里画坏了"));
    // 一次也没自己坏，可是故意写就坏：算过；只能说它能弄坏，不许说原因查出来了
    rows[10] = "GPU tiles.texels PASS info=clean ok=6/6 ms=1 cause=can_break:8816";
    GpuCheck.Report r = glyphs(rows, inVm(TEX_OK));
    assertTrue(r.summary(), r.passed() && r.summary().contains("都没画错") && !r.summary().contains("原因查出来了") && r.summary().endsWith("平时画坏是不是因为它，这次没看到"));
    rows[10] = "GPU tiles.texels PASS info=clean ok=6/6 ms=1 cause=none";
    assertTrue(glyphs(rows, inVm(TEX_OK)).summary().endsWith("不等于不会花"));
  }

  /** 手机上也坏，不等于虚拟机里坏的就是同一回事；底稿变了、没查出来的，不许说是驱动 */
  @Test public void glyphBlamesTheDriverOnlyWhenItMay() {
    String same = "手机上不开虚拟机也画坏了：不是虚拟机的问题，是驱动。", split = "手机上不开虚拟机也画坏了，那是驱动的问题；虚拟机里坏的不一样，要分开查。";
    String[][] want = {
        {"say=skip:3 bad=glyph.raw/mix.raw", "say=skip:1 bad=layer.raw", same}, {"say=skip:3 bad=glyph.raw", "say=wrote:3 bad=layer.raw", split},
        {"say=skip:3 bad=glyph.raw", "say=skip:3 bad=glyph.raw/mix.sysmem", split}, {"say=skip:3 bad=glyph.raw", "say=skip:3 bad=glyph.raw/mix.fix", split},
        {"say=skip:3 bad=mix.fix/mix.sysmem", "say=skip:3 bad=mix.fix/mix.sysmem", same}, {"say=skip:3 bad=glyph.raw", "say=ref:1 bad=glyph.raw", split},
        {"say=ref:3 bad=glyph.raw", "say=ref:3 bad=glyph.raw", ""}, {"say=unsure:1 bad=glyph.raw", "say=skip:3 bad=glyph.raw", ""}};
    for (String[] w : want) {
      String[][] t = new String[2][];
      for (int i = 0; i < 2; i++) t[i] = new String[] {"GPU load PASS", "GPU tiles.texels SKIP info=corrupt ok=3/6 ms=1 cause=unread " + w[i] + " fix=untested", "GPU done pass=1 fail=0 skip=1"};
      String s = glyphs(t[0], inVm(t[1])).summary();
      assertTrue(w[0] + "\n" + w[1] + "\n" + s, s.startsWith(w[2] + "手机上画坏了：") && (!w[2].isEmpty() || !s.contains("是驱动")));
    }
  }

  /** 试别的寄存器以后没写回去的要说；不分块的画得太短，不许当成测过了 */
  @Test public void glyphSaysWhatItLeftBehind() {
    String[] rows = {"GPU load PASS", "GPU tiles.mix.sysmem PASS info=clean frames=90 ms=16000 runs=4 need=700 need_ms=60000 reason=too_short", "GPU tiles.back SKIP info=failed read=none poke=88f0:0", "GPU tiles.texels PASS info=clean ok=6/6 ms=1 cause=none",
        "GPU done pass=1 fail=0 skip=1"};
    GpuCheck.Report r = glyphs(rows, inVm(TEX_OK));
    assertTrue(r.summary(), r.passed() && r.summary().contains("不分块的只画了一小会，没坏也说明不了什么") && r.summary().contains("请重启一次手机，虚拟机里的那一步这次不算数"));
    assertTrue(r.full(), r.section(GpuCheck.MIN_BUDGET).contains("tiles.back "));
    rows[2] = "GPU tiles.back PASS info=ok read=ok poke=88f0:0";
    rows[3] = "GPU tiles.texels SKIP info=corrupt ok=5/6 ms=1 cause=unread bad=mix.raw fix=untested";
    assertFalse(glyphs(rows, inVm(TEX_OK)).summary().contains("重启"));
  }

  private static String[] planted(String plant, String tex, String... more) {
    List<String> l = new ArrayList<>(Arrays.asList("GPU load PASS", "GPU tiles.plant " + plant, "GPU tiles.plant.raw SKIP info=corrupt bins=1x2 frames=300 ms=4500 hits=3 bad_frames=300 runs=3 held=300 skip=300 lost=0"));
    l.addAll(Arrays.asList(more));
    l.addAll(Arrays.asList("GPU tiles.regs SKIP read=ok c4=0:0/900 cmp=0", "GPU tiles.texels " + tex, "GPU done pass=1 fail=0 skip=1"));
    return l.toArray(new String[0]);
  }

  private static final String PROOF = "PASS info=proven raw=300/300 fix=0/310", CURED = " cause=cntl4 fix=cntl4 proof=planted other=", HOW = "先故意留下会画坏的值，没改过的几乎帧帧都坏，改过的一帧没坏";
  private static final String[] CURE_OK = planted(PROOF, "PASS info=clean ok=3/3 ms=83000 busy=9000" + CURED + "none", "GPU tiles.back PASS info=ok read=ok poke=88f0:0");

  /** v176：两边都改好了才说改好了，并且说下一步怎么试 */
  @Test public void glyphSaysTheFixWorks() {
    GpuCheck.Report r = glyphs(CURE_OK, inVm(CURE_OK));
    assertTrue(r.full(), r.passed() && !r.troubled() && !r.bad() && r.parts[0].state == GpuCheck.OK);
    assertEquals("改好了。手机上和虚拟机里都先故意留下了会画坏的值：没改过的几乎帧帧都坏，改过的一帧没坏。接着照平时的样子画了一两分钟，也没坏", r.summary());
    assertTrue(r.advice(), r.advice().contains("留在「自动」就好"));
    // 没写回去的要说，但不影响结论
    String[] stuck = planted(PROOF, CURE_OK[5].substring(17), "GPU tiles.back SKIP info=failed read=none poke=88f0:0");
    r = glyphs(stuck, inVm(CURE_OK));
    assertTrue(r.summary(), r.passed() && r.summary().startsWith("改好了。") && r.summary().endsWith("重启一次手机"));
    // 字形图对了，可是虚拟机那步里别的项目没过：不劝人去试
    String[] vm = inVm(CURE_OK);
    vm[2] = "G2 done pass=1 fail=1 skip=0";
    r = glyphs(CURE_OK, vm);
    assertTrue(r.summary(), !r.passed() && r.summary().startsWith("改好了。") && r.summary().endsWith("看下面的原因") && !r.advice().contains("gmem"));
  }

  /** 没改好、还有别的原因、说不准：一开头就看得出是哪一种，都不许劝人填 gmem */
  @Test public void glyphSaysWhenTheFixDoesNotWork() {
    String[][] want = {
        {"SKIP info=useless raw=300/300 fix=300/300", "SKIP info=corrupt ok=0/3 ms=9 say=skip:9 where=screen cause=cntl4 fix=none other=unknown bad=plant.fix/long",
            "没改好。手机上没改好：先故意留下会画坏的值，改过的和没改过的一样坏；改过的照平时的样子画，还是坏了，还没看出为什么。画坏的是：先留了坏值再画（改过的）、照平时画。当场查的：没画到字的地方漏了没写，留着上一帧的画面"},
        {"SKIP info=partly raw=300/300 fix=4/300", "SKIP info=corrupt ok=2/3 ms=9 say=skip:3 cause=cntl4 fix=partly other=none bad=plant.fix",
            "没改好。手机上没改好：先故意留下会画坏的值，改过的坏得少多了，可是还有几帧坏；改过的照平时的样子画，没画坏。画坏的是：先留了坏值再画（改过的）。当场查的：没画到字的地方漏了没写，留着上一帧的画面"},
        {PROOF, "SKIP info=corrupt ok=2/3 ms=9 say=skip:3" + CURED + "reg:8815 bad=long",
            "还有别的原因。手机上还有别的原因：" + HOW + "；改过的照平时的样子画，还是坏了，坏的时候寄存器 0x8815 和平时不同。画坏的是：照平时画。当场查的：没画到字的地方漏了没写，留着上一帧的画面"},
        {PROOF, "SKIP info=corrupt ok=2/3 ms=9 again=corrupt say=wrote:3" + CURED + "odd bad=long.busy cured=noubwc",
            "还有别的原因。手机上还有别的原因：" + HOW + "；改过的照平时的样子画，还是坏了，坏的样子也不一样。画坏的是：照平时画，旁边不停地留坏值。当场查的：写进内存的就是错的，重画就好，换成 noubwc 重跑没坏"},
        // 还是那个寄存器，只剩写回之前那一点空当：不能说成别的原因
        {PROOF, "SKIP info=corrupt ok=2/3 ms=9 say=skip:3" + CURED + "gap bad=long.busy",
            "没改好。手机上没改好：" + HOW + "；可是旁边的程序一直在改那个寄存器的时候，改过的也还会坏，多半是写回之前那一点空当没挡住。画坏的是：照平时画，旁边不停地留坏值。当场查的：没画到字的地方漏了没写，留着上一帧的画面"},
        {PROOF, "SKIP info=failed ok=2/3 ms=9" + CURED + "none err=long", "还有别的原因。手机上还有别的原因：" + HOW + "；改过的照平时的样子画，没画坏。画到一半卡死：照平时画"},
        {PROOF, "SKIP info=partial ok=1/1 ms=9" + CURED + "untested left=long.busy/long", "这次说不准。手机上这次说不准：" + HOW + "；照平时的样子画的那一段没做成"},
        {"SKIP info=healed raw=0/0 fix=0/0 lost=300/300", "SKIP info=partial ok=3/3 ms=9 cause=healed fix=untested other=none", "这次说不准。手机上这次说不准：故意留下的坏值自己变回去了，没画错也不能算改好；改过的照平时的样子画，没画坏"},
        {"SKIP info=harmless raw=0/300 fix=0/300", "SKIP info=partial ok=3/3 ms=9 cause=not_cntl4 fix=untested other=none", "这次说不准。手机上这次说不准：故意留下了坏值，没改过的也没画坏，比不出来；改过的照平时的样子画，没画坏"},
        {"SKIP info=unread raw=0/0 fix=0/0", "SKIP info=corrupt ok=2/3 ms=9 say=skip:3 cause=unknown fix=untested other=unknown bad=long",
            "没改好。手机上没改好：寄存器读不到，不知道坏值留没留住；改过的照平时的样子画，还是坏了，还没看出为什么。画坏的是：照平时画。当场查的：没画到字的地方漏了没写，留着上一帧的画面"},
        {"SKIP info=mixed raw=150/300 fix=0/300", "SKIP info=partial ok=3/3 ms=9 cause=mixed fix=untested other=none", "这次说不准。手机上这次说不准：故意留下了坏值，没改过的时坏时不坏，比不出来；改过的照平时的样子画，没画坏"},
        {"SKIP info=unread raw=0/0 fix=0/0", "SKIP info=partial ok=3/3 ms=9 cause=unknown fix=untested other=none", "这次说不准。手机上这次说不准：寄存器读不到，不知道坏值留没留住；改过的照平时的样子画，没画坏"},
        {"SKIP info=skip reason=no_planter raw=0/0 fix=0/0", "SKIP info=partial ok=1/1 ms=9 cause=untested fix=untested other=none left=plant.fix/long.busy", "这次说不准。手机上这次说不准：故意留坏值的那一步没做成；改过的照平时的样子画，没画坏"}};
    for (String[] w : want) {
      GpuCheck.Report r = glyphs(planted(w[0], w[1], "GPU tiles.long SKIP info=hang frames=9 ms=9"), inVm(CURE_OK));
      assertEquals(w[2] + "。虚拟机里改好了：" + HOW + "；接着照平时的样子画，也没坏", r.summary());
      assertTrue(r.full(), !r.passed() && r.bad() && r.parts[0].state == GpuCheck.FAIL && r.parts[1].state == GpuCheck.OK);
      assertTrue(r.advice(), r.advice().contains("「图形 → 分块画」选成「关」") && r.advice().contains("发给开发者") && r.advice().startsWith("再做一遍") == w[2].startsWith("这次说不准"));
      // 字数不够时，这几行也要在
      String s = r.section(GpuCheck.MIN_BUDGET);
      for (String k : new String[] {"plant", "plant.raw", "regs", "long"}) assertTrue(k + "\n" + s, s.contains("手机 GPU tiles." + k + " "));
      // 反过来只有虚拟机里不好
      assertTrue(glyphs(CURE_OK, inVm(planted(w[0], w[1], "GPU tiles.long SKIP info=hang frames=9 ms=9"))).summary().startsWith(w[2].substring(0, w[2].indexOf("手机上")) + "手机上改好了："));
    }
    // 有一边没测成：不能说改好了
    GpuCheck.Report r = glyphs(CURE_OK, inVm("GPU load FAIL err=x", "GPU tiles.texels SKIP reason=load_failed", "GPU done pass=0 fail=1 skip=4"));
    assertTrue(r.summary(), r.summary().startsWith("这次说不准。手机上改好了：") && r.summary().endsWith("虚拟机里没测成"));
  }

  /** v175 手机上发回来的那份：换了新的 App 以后照样读得懂，说法不变 */
  @Test public void glyphStillReadsTheOldPhone() {
    GpuCheck.Report r = glyphs(new String[] {"GPU load PASS", "GPU tiles.flip SKIP info=none zero=0/435 one=0/428 odd=0/0 read=ok ms=7890", "GPU tiles.leave SKIP info=skip reason=no_effect",
        "GPU tiles.mix.fix SKIP info=corrupt bins=1x2 frames=2419 ms=48023 hits=3 bad_frames=7 runs=4 need=8712 need_ms=183863 say=skip:3 cr=0:0/829,1:5/127", "GPU tiles.back PASS info=ok read=ok poke=88f0:0",
        "GPU tiles.texels SKIP info=corrupt ok=1/6 ms=166244 busy=65629 say=skip:6 where=screen cause=reg:88f0 bad=layer.raw/glyph.raw/mix.raw/mix.fix/mix.busy fix=none", "GPU done pass=6 fail=0 skip=30"},
        inVm("GPU tiles.texels SKIP info=corrupt ok=3/5 ms=89365 say=skip:1 where=screen cause=not_caught bad=mix.raw/mix.fix fix=none", "GPU done pass=7 fail=0 skip=14"));
    assertEquals("手机上不开虚拟机也画坏了：不是虚拟机的问题，是驱动。手机上画坏了：离屏层（没改过的）、字形图（没改过的）、轮着画（没改过的）、轮着画（改过的）、轮着画（没改过的，旁边也在画）。当场查的：没画到字的地方漏了没写，留着上一帧的画面。多半是因为：驱动有个寄存器（0x88f0）没写，里面留着别的程序的值。这一版驱动的改法没用，改过的还是坏"
        + "；虚拟机里画坏了：轮着画（没改过的）、轮着画（改过的）。当场查的：没画到字的地方漏了没写，留着上一帧的画面（只有 1 次，还不能算）。坏的那几帧正好没有记寄存器，再做一遍。这一版驱动的改法没用，改过的还是坏", r.summary());
    assertTrue(r.advice(), r.advice().contains("把「驱动调试选项」清空"));
  }

  /** 做到一半停了：故意留值的那几轮做完了的要说，没改过的坏了是应该的 */
  @Test public void glyphStoppedAfterTheProof() {
    GpuCheck.Judge j = new GpuCheck.Judge(GpuCheck.PHONE, true);
    for (String l : CURE_OK) if (!l.contains("texels")) j.line(l);
    assertEquals("取消了。停之前已经看到：故意留下会画坏的值，改过的没坏", j.partial("取消了").why);
  }

  /** 手机的 GPU 出错计数：前后各读一遍；读不到就写原因 */
  @Test public void gpuCounters() throws Exception {
    File d = Files.createTempDirectory("kgsl").toFile(), dev = new File(d, "device");
    assertTrue(dev.mkdir());
    Files.write(new File(d, "reset_count").toPath(), "2\n".getBytes(StandardCharsets.UTF_8));
    Files.write(new File(dev, "pagefaults").toPath(), "     Total|      READ|     WRITE\n         7          3          4\n".getBytes(StandardCharsets.UTF_8));
    String[] was = GpuCheck.counters(d);
    assertEquals(Arrays.asList("ENOENT", "2", "7"), Arrays.asList(was));
    assertEquals(Arrays.asList("手机的 GPU 出错计数：gpufaults 读不到（ENOENT），reset_count 2→2，pagefaults 7→7"), GpuCheck.moved(was, was));
    Fake h = new Fake("echo 3 >" + d + "/reset_count\n" + echo("GPU load PASS", "GPU done pass=1 fail=0 skip=0"), echo(VM_OK));
    h.gpu = d;
    GpuCheck k = new GpuCheck(h);
    k.tick = 20;
    GpuCheck.Report r = k.run(new GpuCheck.Report(1, "174", ""));
    assertTrue(r.full(), r.passed() && r.full().contains("手机 手机的 GPU 出错计数：gpufaults 读不到（ENOENT），reset_count 2→3，pagefaults 7→7。这一步里 GPU 出过错（也可能是别的 App 弄的）\n")
        && r.full().contains("虚拟机 手机的 GPU 出错计数：gpufaults 读不到（ENOENT），reset_count 3→3，pagefaults 7→7\n"));
    assertEquals(Collections.emptyList(), GpuCheck.moved(null, null));
    // gpufaults 一行八个数，一种出错一个（公开的一加 13 内核源码 gpufaults_show）：不是头一种涨也要看得见
    java.nio.file.Path faults = new File(d, "gpufaults").toPath();
    Files.write(faults, "0 0 0 0 0 0 0 0 \n".getBytes(StandardCharsets.UTF_8));
    was = GpuCheck.counters(d);
    assertEquals("0/0/0/0/0/0/0/0", was[0]);
    assertFalse(GpuCheck.moved(was, was).get(0).contains("出过错"));
    Files.write(faults, "0 1 0 0 0 2 0 0 \n".getBytes(StandardCharsets.UTF_8));
    assertEquals(Arrays.asList("手机的 GPU 出错计数：gpufaults 0/0/0/0/0/0/0/0→0/1/0/0/0/2/0/0（涨的是硬错、GMU），reset_count 3→3，pagefaults 7→7。这一步里 GPU 出过错（也可能是别的 App 弄的）"),
        GpuCheck.moved(was, GpuCheck.counters(d)));
    // 种数和源码里的不一样：照样报，多出来的写第几种
    assertTrue(GpuCheck.moved(new String[] {"0/0/0", "1", "0"}, new String[] {"0/1/0", "1", "0"}).get(0).contains("gpufaults 0/0/0→0/1/0（涨的是硬错），reset_count 1→1，pagefaults 0→0。这一步里 GPU 出过错"));
    assertTrue(GpuCheck.moved(new String[] {"0/0/0/0/0/0/0/0/0", "1", "0"}, new String[] {"0/0/0/0/0/0/0/0/4", "1", "0"}).get(0).contains("（涨的是第 9 种）"));
    // 前面没读到、后面读到了：比不了，写前面的原因
    assertTrue(GpuCheck.moved(new String[] {"EACCES", "1", "0"}, new String[] {"0/0", "1", "0"}).get(0).contains("gpufaults 读不到（EACCES）"));
  }

  /** 卡死、崩溃比花字还重：要说出来，那一步标没过 */
  @Test public void glyphMinuteHangsAndCrashes() {
    String[] dead = {"GPU load PASS entry=HMI", "GPU tiles.layer SKIP info=hang bins=1x2 frames=3 ms=6000 wait_ms=6000", "GPU tiles.glyph SKIP info=crash frames=1 ms=300 signal=11",
        "GPU tiles.layer.sysmem SKIP info=skip frames=0 ms=0 reason=too_many_hangs", "GPU tiles.texels SKIP info=failed ok=0/2 ms=7000 beside=4 err=layer/glyph left=layer.sysmem/glyph.sysmem", "GPU done pass=1 fail=0 skip=1"};
    GpuCheck.Report r = glyphs(dead, inVm(TEX_OK));
    assertEquals("手机上画到一半卡死：离屏层（分块），另外画到一半崩溃：字形图（分块）；虚拟机里没画错", r.summary());
    assertTrue(r.parts[0].why, r.parts[0].state == GpuCheck.FAIL && r.parts[0].why.startsWith("画到一半卡死：") && r.troubled() && !r.corrupt() && r.bad());
    assertTrue(r.advice(), r.advice().contains("发给开发者"));
    // 一边画坏一边出错；没轮到的不算出错，但也不算过
    assertEquals("画坏了：离屏层（分块），另外画的时候出错：字形图（分块）", judged(GpuCheck.PHONE, "GPU load PASS", "GPU tiles.glyph SKIP info=failed frames=0 ms=9 err=x",
        "GPU tiles.texels SKIP info=corrupt ok=0/2 ms=1 bad=layer err=glyph", "GPU done pass=1 fail=0 skip=1").why);
    GpuCheck.Part p = judged(GpuCheck.PHONE, "GPU load PASS", "GPU tiles.texels SKIP info=partial ok=2/2 ms=1 left=layer/layer.sysmem", "GPU done pass=1 fail=0 skip=1");
    assertTrue(p.why, p.state == GpuCheck.FAIL && p.why.equals("没测全"));
  }

  /** 平常那项里的画字部分画坏了：两步仍算通过，但结论里要说 */
  @Test public void theUsualCheckMentionsGlyphs() {
    GpuCheck.Report r = report(judge(0, CohostCheck.ENDED, 0, TEX_BAD), judge(1, CohostCheck.ENDED, 0, inVm(TEX_OK)));
    assertTrue(r.passed() && r.troubled() && !r.bad());
    assertEquals("两步都通过，但画字或透明层时不对。手机上不开虚拟机也画坏了：不是虚拟机的问题，是驱动。手机上画坏了：离屏层（分块），换成 sysmem、noubwc 重跑没坏", r.summary());
    assertTrue(r.advice(), r.advice().contains("复制") && r.advice().contains("字形图三分钟"));
    r = report(judge(0, CohostCheck.ENDED, 0, TEX_OK), judge(1, CohostCheck.ENDED, 0, inVm(TEX_OK)));
    assertTrue(r.summary(), r.summary().startsWith("两步都通过，可以到") && r.advice() == null);
  }

  /** 画到一半取消、App 没了：已经画坏的不能丢 */
  @Test public void glyphMinuteStoppedHalfway() throws Exception {
    String bad = "GPU tiles.layer SKIP info=corrupt bins=1x2 frames=31 ms=700 where=layer grid=16x4";
    Fake h = new Fake(echo("GPU load PASS", bad) + "exec sleep 30", echo(VM_OK));
    h.cancelAfter = 1500;
    GpuCheck k = new GpuCheck(h);
    k.softMs = k.hardMs = 700;
    k.tick = 20;
    GpuCheck.Report r = k.run(new GpuCheck.Report(1, "172", "", true));
    assertEquals(CohostCheck.Report.CANCEL, r.end);
    assertEquals("取消了。停之前已经画坏了：离屏层（分块）", r.parts[0].why);
    assertTrue(r.full(), r.parts[0].state == GpuCheck.SKIP && r.full().contains("手机 " + bad) && r.parts[1].lines.isEmpty());
    // App 没了：盘上的结果里没有这一步，从它自己的日志里捡回来
    File f = File.createTempFile("gpuglyph", ".log");
    Files.write(f.toPath(), ("启动：/x --glyph-only\nGPU load PASS\n" + bad + "\n").getBytes(StandardCharsets.UTF_8));
    r = new GpuCheck.Report(1, "172", "", true);
    GpuCheck.recover(r, f);
    assertTrue("还在测的不动", r.parts[0].lines.isEmpty());
    GpuCheck.recover(r.settled(false), f);
    assertTrue(r.parts[0].why, r.parts[0].why.contains("App 没了") && r.parts[0].why.endsWith("停之前已经画坏了：离屏层（分块）"));
    assertTrue(r.full(), r.full().contains("手机 " + bad) && !r.full().contains("启动："));
    f.delete();
    r = new GpuCheck.Report(1, "172", "", true).settled(false);
    GpuCheck.recover(r, f);
    assertTrue(r.parts[0].why, r.parts[0].why.endsWith("手机重启了）") && r.parts[0].lines.isEmpty());
  }

  /** 摘要里字形图那份排在前面：有问题的才多占地方，两份挤的时候给平常那份留够 */
  @Test public void glyphSectionShares() {
    List<String> many = new ArrayList<>(Arrays.asList(TEX_BAD));
    for (int i = 0; i < 40; i++) many.add(1, "GPU tiles.x" + i + " SKIP info=corrupt bins=1x2 frames=31 ms=700 where=layer grid=16x4 colors=5");
    GpuCheck.Report bad = glyphs(many.toArray(new String[0]), inVm(TEX_BAD)), ok = glyphs(TEX_OK, inVm(TEX_OK));
    int full = bad.glyphSection(9000, true).length();
    assertTrue(full + "", full > 2000 && full <= 2400);
    for (int room : new int[] {-500, 0, 2000}) assertTrue(bad.glyphSection(room, true).length() <= GpuCheck.MIN_BUDGET);
    assertTrue(bad.glyphSection(3000, true).length() <= 1800);
    bad.old = true;
    for (GpuCheck.Report r : new GpuCheck.Report[] {ok, bad}) {
      String s = r.glyphSection(9000, false);
      assertTrue(s, s.length() <= GpuCheck.BRIEF && s.contains("手机 GPU tiles.texels ") && s.contains("虚拟机 GPU tiles.texels "));
    }
  }

  @Test public void glyphMinuteNotFinished() {
    GpuCheck.Report r = glyphs(new String[] {"GPU load FAIL err=x", "GPU tiles.texels SKIP reason=load_failed", "GPU done pass=0 fail=1 skip=4"}, inVm(TEX_OK));
    assertTrue(r.summary(), !r.passed() && !r.corrupt() && r.summary().equals("手机上没测全；虚拟机里没画错"));
    // 普通的那份存盘格式不变，旧的也读得出来
    assertFalse(GpuCheck.Report.parse(new GpuCheck.Report(1, "171", "").toText()).glyph);
    assertTrue(r.parts[0].why, r.parts[0].why.startsWith("gpu-hello 1 项没过"));
    // 平时那一遍里字形图画错了：和分块对照表一样只报情况，说在整份的结论里
    assertEquals(GpuCheck.OK, judge(GpuCheck.PHONE, CohostCheck.ENDED, 0, TEX_BAD).state);
  }

  @Test public void glyphMinuteArguments() {
    assertEquals(Arrays.asList("/h.so", "/d.so"), GpuCheck.phoneArgs("/h.so", "/d.so", false));
    assertEquals(Arrays.asList("/h.so", "/d.so", "--glyph-only", "--glyph-ms", "90000"), GpuCheck.phoneArgs("/h.so", "/d.so", true));
    assertTrue(GpuCheck.vmArgs("/s", "/v", null, "", true).contains("vm.gpu.glyph=60000"));
    assertFalse(GpuCheck.vmArgs("/s", "/v", null, "").toString().contains("vm.gpu.glyph"));
    assertTrue("手机上那步放得下", GpuCheck.GLYPH_MS[GpuCheck.PHONE] + 30_000 < GpuCheck.PHONE_MS && GpuCheck.GLYPH_MS[GpuCheck.VM] + 120_000 < GpuCheck.VM_MS);
  }

  // ---- 分块快不快（gpu-hello 的 speed.h）----

  private static final String[] SPEED_OK = {"GPU speed.list.busy PASS say=fast gain=31 noise=4 gm=4.12/4.60 sys=5.99/6.40 frames=900/700 over=0/0 rounds=6 mhz=700/820",
      "GPU speed.list.busy.by PASS gm=4.12,4.10,4.15,4.12,4.11,4.14 sys=5.99,5.98,6.02,5.97,5.99,6.01", "GPU speed.list.paced PASS say=unsure gain=5 noise=9 gm=6.02/8.10 sys=6.34/8.60 frames=400/400 over=3/52 rounds=6",
      "GPU speed.shade.busy PASS say=same gain=1 noise=2 gm=7.00/7.20 sys=7.07/7.30 frames=500/500 over=0/0 rounds=6", "GPU speed.shade.paced SKIP say=few gain=0 noise=0 gm=0.00/0.00 sys=0.00/0.00 frames=0/0 over=0/0 rounds=0",
      "GPU speed.blur.busy PASS say=slow gain=-12 noise=3 gm=2.24/2.40 sys=2.00/2.10 frames=990/990 over=0/0 rounds=6",
      "GPU speed PASS info=ok list=fast:31 shade=same blur=slow:12 size=1440x3168 target=linear bins=3x5 pass=54/0 rounds=6 ms=61000", "GPU done pass=6 fail=0 skip=1"};

  /** 一份量好了的分块测速，SayTest 拿去看英文 */
  static GpuCheck.Part speedPart() {
    return speed(0, SPEED_OK).parts[0];
  }

  private static GpuCheck.Report speed(int code, String... lines) {
    GpuCheck.Report r = new GpuCheck.Report(1_700_000_000_000L, "176", "没开虚拟机", GpuCheck.SPEED);
    GpuCheck.Judge j = new GpuCheck.Judge(GpuCheck.PHONE, GpuCheck.SPEED);
    for (String l : lines) j.line(l);
    r.parts[0] = j.result(CohostCheck.ENDED, code, 62_000);
    r.end = CohostCheck.Report.DONE;
    return GpuCheck.Report.parse(r.toText());
  }

  @Test public void speedSaysItInOneSentence() {
    GpuCheck.Report r = speed(0, SPEED_OK);
    assertTrue(r.full(), r.kind == GpuCheck.SPEED && !r.glyph && r.passed() && !r.bad() && r.steps() == 1);
    assertEquals("分块画：列表快 31%，半透明叠层差不多，模糊慢 12%", r.summary());
    assertNull(r.advice());
    List<String> l = GpuSpeed.rows(r.parts[0]);
    assertEquals(l.toString(), 4, l.size());
    assertEquals("列表，不停地画：分块 4.12 毫秒，不分块 5.99 毫秒，快 31%（各轮相差 4 个百分点）；九成的帧在 4.60 / 6.40 毫秒以内；显卡 700 / 820 兆赫", l.get(0));
    assertEquals("列表，一秒 120 帧：分块 6.02 毫秒，不分块 6.34 毫秒，说不准（各轮相差 9 个百分点）；九成的帧在 8.10 / 8.60 毫秒以内，超过 8.3 毫秒的 3/400 帧、52/400 帧", l.get(1));
    assertTrue(l.get(3), l.get(3).contains("慢 12%") && !r.full().contains("只量够"));
    // 没画满六轮的说一声
    assertTrue(speed(0, "GPU speed.blur.busy PASS say=slow gain=-12 noise=3 gm=2.24/2.40 sys=2.00/2.10 frames=990/990 over=0/0 rounds=5", "GPU done pass=1 fail=0 skip=0").full().contains("慢 12%（只量够 5 轮，各轮相差 3 个百分点）"));
    // 哪几行作准、模糊那格最吃亏、花不花看另一项，都写在下面；不下「没修好」这种会和那一项打架的结论
    for (String w : new String[] {"以「不停地画」那几行为准", "最吃亏的情形", "看「字形图三分钟」，它没说改好，就把这台的「分块画」选成「关」", "填的词不算在内"}) assertTrue(w, GpuSpeed.NOTE.contains(w));
    assertFalse(GpuSpeed.NOTE.contains("还没证明"));
    // 复制出去的：一句话、几行数、哪些没量，都要有；虚拟机没测就不提那一步
    String s = r.full();
    assertTrue(s, s.contains("\n分块快不快 ") && s.contains(l.get(0)) && s.contains("不看画得对不对") && s.contains("费不费电") && s.contains("手机 " + SPEED_OK[1]) && !s.contains("虚拟机里："));
    s = r.speedSection();
    assertTrue(s, s.length() <= GpuCheck.MIN_BUDGET && s.contains(l.get(3)) && s.contains(GpuSpeed.NOTE));
  }

  @Test public void speedDoesNotGuess() {
    String[][] t = {{"info=partial list=unsure shade=few blur=split", "分块画：列表说不准，半透明叠层没量够，模糊说不准（两种节奏正好相反）"}, {"info=ok list=fast:5 shade=slow:140 blur=same", "分块画：列表快 5%，半透明叠层慢 140%，模糊差不多"},
        {"info=ok list=odd shade=same blur=same", "分块画：列表说不准，半透明叠层差不多，模糊差不多"}};
    for (String[] x : t) assertEquals(x[1], speed(0, "GPU speed PASS " + x[0], "GPU done pass=1 fail=0 skip=0").summary());
    String[][] bad = {{"SKIP reason=not_turnip mode=gmem", "没量完：驱动不是直通用的那个，没有分块不分块可以选"}, {"SKIP reason=no_timestamp mode=gmem", "没量完：显卡不给计时，量不了"}, {"SKIP reason=not_gmem mode=gmem", "没量完：驱动没有照着分块画，比不了"},
        {"SKIP reason=mixed pass=50/4,0/54 rounds=6 ms=61000", "没量完：驱动只有一部分照着做，快慢说不准"},
        {"SKIP info=few list=few shade=few blur=few", "没量完：画得太慢，一样也没量够"}, {"FAIL err=hang mode=gmem when=blur.busy", "没量完：分块画模糊的时候卡死了"}, {"FAIL err=crash signal=11 mode=sysmem", "没量完：不分块的那边还没开始画就崩溃了"},
        {"FAIL at=sp_took:443 err=device_lost mode=sysmem when=list.paced list=fast:31 shade=few blur=few", "没量完：不分块画列表的时候出错了（device_lost）。停之前量到的，分块画：列表快 31%，半透明叠层没量够，模糊没量够"}};
    for (String[] x : bad) {
      boolean f = x[0].startsWith("FAIL");
      GpuCheck.Report r = speed(f ? 1 : 0, "GPU speed " + x[0], "GPU done pass=0 fail=" + (f ? 1 : 0) + " skip=" + (f ? 0 : 1));
      assertEquals(x[1], r.summary());
      assertTrue(r.full(), !r.passed() && r.bad() && r.parts[0].state == GpuCheck.FAIL && r.advice().contains("发给开发者"));
    }
    // 一句话也没说就死了
    GpuCheck.Report r = speed(139);
    assertTrue(r.summary(), r.summary().startsWith("没量完：") && r.summary().contains("信号 11") && !r.passed());
  }

  @Test public void speedOnlyRunsOnThePhone() {
    Fake h = new Fake(echo(SPEED_OK) + "exit 0", "echo 不该开虚拟机; exit 1");
    GpuCheck k = new GpuCheck(h);
    k.tick = 20;
    GpuCheck.Report r = k.run(new GpuCheck.Report(1, "176", "", GpuCheck.SPEED));
    assertTrue(r.full(), r.passed() && r.cur == GpuCheck.PHONE && r.parts[1].lines.isEmpty() && r.parts[1].state == GpuCheck.SKIP);
    assertEquals("中途 App 没了，没做完", new GpuCheck.Report(1, "176", "", GpuCheck.SPEED).settled(false).summary());
    assertEquals(Arrays.asList("--speed-only", "--size", "1440x3168", "--speed-ms", "60000"), GpuSpeed.args(new int[] {1440, 3168, 560}));
    for (int[] odd : new int[][] {null, {0, 0, 0}, {1440, 5000, 1}}) assertEquals(Arrays.asList("--speed-only", "--speed-ms", "60000"), GpuSpeed.args(odd));
    assertTrue(GpuSpeed.MS + 60_000 < GpuCheck.PHONE_MS);
  }

  /** 要让用户填的几种写法都放得下（最多 80 个字，vinit.c 里还要加上 TU_DEBUG=） */
  @Test public void theUsefulWordsFit() {
    for (String s : new String[] {"gmem,resolvecntl,rpnote,a2dregs,flushall,syncdraw", "sysmem,noubwc,a2dregs,clearsync,flushall,syncdraw,rpnote", "gmem,resolvecntl,noubwc,a2dregs,flushall,syncdraw,rpnote"})
      assertEquals(s, GpuPass.debug(s));
    assertTrue(GpuPass.debugShown("gmem,a2djunk").contains("只给测试用"));
    assertTrue(GpuPass.debugShown("sysmem,clearsync").contains("不分块"));
  }

  /** 累计的漏帧数按时间记，才分得清是开机时漏的 */
  @Test public void missedByTime() {
    GpuPass.Missed m = new GpuPass.Missed();
    assertEquals("", m.add("Total missed frame count: 40\nHWC missed frame count: 1\nuptime=22\n"));
    assertEquals("", m.add("（问不到虚拟机：超时）"));
    assertEquals("漏帧累计（开机后几秒、多少）：22 秒 40，101 秒 153\n", m.add("Total missed frame count: 153\nHWC missed frame count: 1\nuptime=101\n"));
    String t = "";
    for (int i = 0; i < 30; i++) t = m.add("  Total missed frame count: " + (200 + i) + "\nuptime=" + (300 + i));
    assertTrue(t, t.contains("：22 秒 40，") && t.endsWith("329 秒 229\n") && t.split("，").length == 12);
    m.clear();
    assertEquals("", m.add("Total missed frame count: 1\nuptime=5"));
  }

  /** 问虚拟机的脚本：换成假的 dumpsys / getprop 真跑一遍；没有 /proc/kgslpt 也不能算出错 */
  @Test public void liveScript() throws Exception {
    File f = File.createTempFile("live", ".sh");
    Files.write(f.toPath(), ("dumpsys() { printf 'x\\nGLES: Google, ANGLE (Turnip)\\n  Total missed frame count: 2\\n'; }\ngetprop() { echo \"<$1>\"; }\ncut() { echo 101; }\n"
        + GpuPass.LIVE_SCRIPT + "\n").getBytes(StandardCharsets.UTF_8));
    Process p = new ProcessBuilder("sh", f.getPath()).redirectErrorStream(true).start();
    byte[] b = new byte[4096];
    int n = 0, k;
    while ((k = p.getInputStream().read(b, n, b.length - n)) > 0) n += k;
    assertEquals(0, p.waitFor());
    assertEquals("GLES: Google, ANGLE (Turnip)\n  Total missed frame count: 2\negl=<ro.hardware.egl> hwui=<debug.hwui.renderer>\nuptime=101\n", new String(b, 0, n, StandardCharsets.UTF_8));
    f.delete();
  }

  // ---- 看护 ----

  private static final String BAD = "vinit: VMGPU FAIL vmbuf errno=5", SF = "init: Service 'surfaceflinger' (pid 200) received signal 6";

  @Test public void theGuestSaysNo() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line("vinit: 第一阶段开始", 1, false));
    assertFalse(g.retry());
    assertEquals(GpuGuard.FAIL, g.line("[    1.234567] " + BAD, 1, false));
    assertTrue(g.retry() && g.failed());
    assertEquals("渲染器没有回答画面缓冲的请求（vmbuf errno=5）", g.why());
    // 只记一次，后面的结束、超时都不改原因
    assertEquals(GpuGuard.NONE, g.line(BAD, 1, false));
    assertEquals(GpuGuard.NONE, g.ended(false, "内核"));
    assertEquals(GpuGuard.NONE, g.slow());
    assertTrue(g.why().contains("errno=5"));
  }

  @Test public void somethingElseSaysNo() {
    GpuGuard g = new GpuGuard();
    // 控制台回显、别的程序打的，不在行首
    assertEquals(GpuGuard.NONE, g.line("grep 'vinit: VMGPU FAIL x' log", 1, false));
    assertEquals(GpuGuard.NONE, g.line(BAD, 1, true));
    g.booted();
    assertEquals(GpuGuard.NONE, g.line(BAD, 1, false));
    assertFalse(g.failed() || g.retry());
  }

  @Test public void graphicsServiceDiesTwice() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line(SF, 1, false));
    assertEquals(GpuGuard.NONE, g.line("init: Service 'zygote' (pid 1) received signal 9", 1, false));
    assertEquals(GpuGuard.FAIL, g.line("init: Service 'vendor.hwcomposer-3' (pid 9) exited with status 1", 1, false));
    assertFalse("安卓还在跑，不自己重开", g.retry());
    GpuGuard ok = new GpuGuard();
    ok.line(SF, 1, false);
    ok.booted();
    assertEquals("开完机以后偶尔一次不算", GpuGuard.NONE, ok.line(SF, 1, false));
    assertEquals(GpuGuard.NONE, ok.ended(false, "完成"));
    assertEquals(GpuGuard.NONE, ok.slow());
  }

  /** 到了桌面以后：五分钟里自己崩三次才算；被谁停掉的（软重启、killall）、隔得远的都不算 */
  @Test public void graphicsKeepsDyingOnTheDesktop() {
    GpuGuard g = new GpuGuard();
    g.line(SF, 20, false);
    g.booted();
    for (int i = 0; i < 9; i++) {
      assertEquals(GpuGuard.NONE, g.line("init: Service 'surfaceflinger' (pid 20" + i + ") received signal 9", 40 + i, false));
      assertEquals(GpuGuard.NONE, g.line("init: Service 'surfaceflinger' (pid 21" + i + ") exited with status 0", 40 + i, false));
    }
    for (double s : new double[] {100, 300, 450, 700}) assertEquals(GpuGuard.NONE, g.line(SF, s, false));
    assertEquals("关机时的不算", GpuGuard.NONE, g.line(SF, 710, true));
    assertEquals(GpuGuard.FAIL, g.line("init: Service 'vendor.hwcomposer-3' (pid 9) received SIGSEGV", 720, false));
    assertTrue("马上换兼容图形再开", g.retry() && g.reached());
    assertEquals("到了桌面以后，图形服务 vendor.hwcomposer-3 在 5 分钟里自己退出了 3 次", g.why());
    assertFalse(LogDigest.isCrash(GpuGuard.failText("一加", g.why(), true)));
    assertEquals(GpuGuard.NONE, g.line(SF, 721, false));
  }

  private static Tombstones.Crash crash(String process, String thread, String frame, long at) {
    Tombstones.Crash c = new Tombstones.Crash();
    c.process = process;
    c.thread = thread;
    c.at = at;
    c.signal = "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0";
    c.frames.add(frame);
    return c;
  }

  /** 系统界面的画图线程反复崩，图形服务自己没事：看崩溃记录。应用自己的、和画图无关的、到桌面以前的不算 */
  @Test public void theSystemUiKeepsDying() {
    String vk = "#00 pc 0000000000123456  /vendor/lib64/hw/vulkan.ranchu.so (tu_x+4)", other = "#00 pc 0000000000123456  /system/lib64/libfoo.so (foo+4)";
    String ui = "com.android.systemui";
    List<Tombstones.Crash> l = new ArrayList<>(Arrays.asList(crash(ui, "RenderThread", vk, 1290), crash("com.game", "RenderThread", vk, 1280), crash(ui, "main", other, 1270),
        crash("com.android.launcher", "RenderThread", vk, 1260), crash(ui, "RenderThread", vk, 1030)));
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.crashes(new Tombstones.Found(5, 1000, l), 60));
    g.booted();
    assertEquals("到桌面以前的那次不算", GpuGuard.NONE, g.crashes(new Tombstones.Found(5, 1000, l), 60));
    assertEquals(GpuGuard.FAIL, g.crashes(new Tombstones.Found(5, 1000, l), 20));
    assertTrue(g.why(), g.why().contains("com.android.systemui 这些系统界面的程序在 5 分钟里有 3 次") && g.retry());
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
    g.line(BAD, 1, false);
    assertFalse(g.reached() || g.hung(true, GpuGuard.HUNG_MS));
    assertTrue(GpuGuard.leftText(true).contains("手机重启过") && !GpuGuard.leftText(false).contains("重启"));
  }

  @Test public void stoppingIsNotAFailure() {
    GpuGuard g = new GpuGuard();
    assertEquals(GpuGuard.NONE, g.line(SF, 1, true));
    assertEquals(GpuGuard.NONE, g.line(SF, 1, true));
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
    assertTrue(codes.toString(), codes.containsAll(Arrays.asList("nodriver", "nokgsl", "novmbuf", "open", "getprop", "vmbuf", "timeout", "probe", "nohal", "noangle", "install")));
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
    bad(judge(GpuCheck.PHONE, CohostCheck.LATE, -1, "GPU load PASS"), GpuCheck.TIMEOUT, "260 秒没测完", "没跑完");
    // 丢了一行失败：以程序自己的总数为准
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 1, "GPU load PASS", "GPU done pass=1 fail=2 skip=0"), GpuCheck.FAIL, "2 项没过");
    // 都过了但退出时崩：也要说
    bad(judge(GpuCheck.PHONE, CohostCheck.ENDED, 139, PHONE_OK), GpuCheck.FAIL, "信号 11");
  }

  /** 主力机上一次真的测试（v135）里内核的计数，一字没改：行数和长度都是真的 */
  private static final String[] KERNEL = {
      "vinit: kgslpt: kgslpt v1",
      "vinit: kgslpt: state gate=ok opens=23 releases=23 live=0 hostfds=0 hostmaps=0 hostmaps_total=263 hostmap_closes=263 mmap_err=1 fault_sigbus=0 enabled=1 open_refused=1 fault_uaccess=0 closes_dead=47 protect_refused=0",
      "vinit: kgslpt: calls total=11442 ok=11428 host_err=6 unknown=1 mismatch=1 e2big=1 einval=2 enomem=0 efault_pre=2 efault_post=0 rollback=0 rollback_fail=0 acl_denied=2 bounce_max=128 refused=1 quota_refused=1",
      "vinit: kgslpt: fence live=0 made=8909 refused=0 irqs=165 signaled=165 slow=0 merges=3 foreign_waits=0 sync_drop=0 fd_err=0 late=0",
      "vinit: kgslpt: wait n=392 done=205 spun=17 slept=166 polled=0 timeouts=1 intr=3",
      "vinit: kgslpt: mem used=0 limit=2147483648 kgsl_bytes=0 objs=0 imports=0 imports_total=2 procs=0 opens=0 dmabufs=0 host_fd_max=217",
      "vinit: kgslpt: heap allocs=650 errs=0 bytes_total=2785280 vmbuf_gets=1 vmbuf_errs=1 vmbuf_tests=0",
      "vinit: kgslpt: window start=0x1000000000 end=0x2000000000 closes_foreign=0 close_err=0 protects=4",
      "vinit: kgslpt: cmd GETPROPERTY cmd=0xc0180902 n=1398 err=0 ovh_p50_ns=500 ovh_p99_ns=4000 host_p50_ns=500 host_p99_ns=3000",
      "vinit: kgslpt: cmd DRAWCTXT_CREATE cmd=0xc0080913 n=25 err=0 ovh_p50_ns=2000 ovh_p99_ns=14000 host_p50_ns=32000 host_p99_ns=32000",
      "vinit: kgslpt: cmd DRAWCTXT_DESTROY cmd=0x40040914 n=21 err=0 ovh_p50_ns=1500 ovh_p99_ns=7500 host_p50_ns=32000 host_p99_ns=32000",
      "vinit: kgslpt: cmd GPUMEM_ALLOC_ID cmd=0xc0300934 n=267 err=0 ovh_p50_ns=500 ovh_p99_ns=4500 host_p50_ns=28000 host_p99_ns=32000",
      "vinit: kgslpt: cmd GPUMEM_FREE_ID cmd=0xc0080935 n=224 err=0 ovh_p50_ns=500 ovh_p99_ns=3000 host_p50_ns=20000 host_p99_ns=32000",
      "vinit: kgslpt: cmd GPUOBJ_INFO cmd=0xc0300947 n=2 err=0 ovh_p50_ns=500 ovh_p99_ns=1000 host_p50_ns=1000 host_p99_ns=1000",
      "vinit: kgslpt: cmd GPUOBJ_FREE cmd=0x40200946 n=1 err=0 ovh_p50_ns=1000 ovh_p99_ns=1000 host_p50_ns=11000 host_p99_ns=11000",
      "vinit: kgslpt: cmd GPUOBJ_IMPORT cmd=0xc0200948 n=2 err=0 ovh_p50_ns=2000 ovh_p99_ns=5500 host_p50_ns=32000 host_p99_ns=32000",
      "vinit: kgslpt: cmd GPU_COMMAND cmd=0xc040094a n=341 err=0 ovh_p50_ns=1000 ovh_p99_ns=10000 host_p50_ns=2500 host_p99_ns=32000",
      "vinit: kgslpt: cmd TIMESTAMP_EVENT cmd=0xc0200933 n=8740 err=1 ovh_p50_ns=4000 ovh_p99_ns=25500 host_p50_ns=2500 host_p99_ns=12500",
      "vinit: kgslpt: cmd WAITTIMESTAMP_CTXTID cmd=0x400c0907 n=392 err=5 ovh_p50_ns=500 ovh_p99_ns=4000 host_p50_ns=21500 host_p99_ns=32000",
      "vinit: kgslpt: cmd READTIMESTAMP_CTXTID cmd=0xc00c0916 n=12 err=0 ovh_p50_ns=1500 ovh_p99_ns=4000 host_p50_ns=1500 host_p99_ns=5000",
      "vinit: kgslpt: unknown 0 cmd=0xc0300945 kind=einval seq=7 pid=183 comm=linker64",
      "vinit: kgslpt: unknown 1 cmd=0xc0080913 kind=refused seq=6 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 2 cmd=0xc0180902 kind=efault_pre seq=5 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 3 cmd=0xc0180902 kind=efault_pre seq=4 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 4 cmd=0xc0180902 kind=einval seq=3 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 5 cmd=0xd3880902 kind=e2big seq=2 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 6 cmd=0x80180902 kind=mismatch seq=1 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: unknown 7 cmd=0xc020093a kind=unknown seq=0 pid=113 comm=kgslpt-selftest",
      "vinit: kgslpt: end"};

  /** 分块对照表的输出。照 check.sh 里 store0 那次的样子和长度；修好它的是 resolvecntl，fixes 里的都没用 */
  private static List<String> matrix(String sum) {
    String w = "bins=1x2 sig=store0 bad=2477760 rows=0-2375 move=+32:+1216 n=816640 blank=1252800 frames=1 ms=31";
    List<String> l = new ArrayList<>(Arrays.asList("GPU tiles.gmem PASS info=clean size=1080x2400 stride=4352 frames=4 ms=5.55", "GPU tiles.proof PASS info=clean bins=1x2 store=skipped ms=26"));
    for (String c : "base mixed default ui part ubwc tall load dontcare clearatt burst s8".split(" ")) l.add("GPU tiles." + c + " SKIP info=corrupt " + w);
    for (String c : "s8keep d24s8 msaa blend tex pre second twin other".split(" ")) l.add("GPU tiles." + c + " SKIP info=skip reason=time");
    l.add("GPU tiles.again SKIP info=corrupt cell=base " + w);
    l.add("GPU tiles.fix.resolvecntl PASS info=clean cell=base after=corrupt bins=1x2 frames=3 ms=100");
    for (String c : "plainstore storesync rewindow unaligned foveat0 resolvedim".split(" ")) l.add("GPU tiles.fix." + c + " SKIP info=corrupt cell=base " + w);
    l.addAll(Arrays.asList("GPU tiles.fix.all SKIP info=skip cell=base reason=time", "GPU tiles.old SKIP info=corrupt " + w, "GPU tiles.full SKIP info=corrupt " + w, sum));
    return l;
  }

  /** 分块对照表（gpu-hello 的 matrix.h）全画错了：不算没过，项数不虚高；内核的计数也在、字数不够时，先保住结论、有用的修法，再是画错的格 */
  @Test public void tileMatrixOnlyInforms() {
    String sum = "GPU tiles.matrix SKIP info=corrupt mode=gmem ok=1/13 ms=4127 def=corrupt old=store0 full=store0 again=corrupt sig=store0 bad=base/mixed/default/+9 left=s8keep/d24s8/+7 fix=resolvecntl untried=all";
    List<String> phone = new ArrayList<>(Arrays.asList("GPU load PASS entry=HMI ms=23.3")), vm = new ArrayList<>(Arrays.asList(
        "Unknown kernel command line parameters \"reboot_exit cohost_layout=1\", will be passed to user space.", "cohost: policy all, spawner tid 27118",
        "kgslpt: /dev/kgsl-3d0 -> host, 19 rules, cohost only, limits 256 open / 16 per process, 2048 MiB",
        "vmbuf: /dev/vmbuf, the renderer is at /data/user/0/com.xycs.vmbench/cache/vmbuf.sock", "vinit: gpu-selftest 开始（only）"));
    for (int i = 0; i < 51; i++) vm.add("G2 step" + i + " PASS n=1");
    vm.addAll(Arrays.asList("G2 done pass=51 fail=0 skip=0", "vinit: gpu-selftest exit 0", "vinit: gpu-hello 开始", "GPU load PASS entry=HMI ms=23.3"));
    List<String> m = matrix(sum);
    for (List<String> l : Arrays.asList(phone, vm)) {
      l.addAll(m);
      l.add("GPU done pass=5 fail=0 skip=32");
    }
    vm.add("vinit: gpu-hello exit 0");
    vm.addAll(Arrays.asList(KERNEL));
    vm.add("vinit: gpu-selftest 完，关机");
    GpuCheck.Part p = judge(GpuCheck.PHONE, CohostCheck.ENDED, 0, phone.toArray(new String[0])), v = judge(GpuCheck.VM, CohostCheck.ENDED, 0, vm.toArray(new String[0]));
    assertEquals(p.why, GpuCheck.OK, p.state);
    assertEquals("通过 2 项，跳过 1 项", p.why);
    assertEquals(v.why, GpuCheck.OK, v.state);
    GpuCheck.Report r = report(p, v);
    r.stats = "AHB 缓冲：feature=? made=0 live=0 live_mb=0.0 fallback=0 unsupported=0 converted=0 bgra=0 compose_wait=0 compose_wait_avg_ms=0.00；vmbuf：listen=1 conn=0 conns=1 get=1 enoent=1 notahb=0 einval=0 eio=0 enospc=0 test_alloc=1 test_check=4 test_free=1";
    String all = r.full(), cut = r.section(GpuCheck.BUDGET);
    for (String s : phone) assertTrue(s, all.contains("手机 " + s));
    for (String s : vm) assertTrue(s, all.contains("虚拟机 " + s));
    assertTrue(cut, cut.length() <= GpuCheck.BUDGET && cut.contains("行略"));
    for (String who : Arrays.asList("手机 ", "虚拟机 "))
      for (String s : Arrays.asList(sum, "GPU tiles.again SKIP info=corrupt cell=base bins=1x2 sig=store0 ", "GPU tiles.fix.resolvecntl PASS info=clean cell=base after=corrupt "))
        assertTrue(who + s + "\n" + cut, cut.contains(who + s));
    // 手机上画错的格一个不少；两边一样时虚拟机里的只剩前几个
    for (String s : m) if (s.contains(" info=corrupt bins=")) assertTrue(s + "\n" + cut, cut.contains("手机 " + s));
    assertTrue(cut, cut.indexOf("tiles.matrix") < cut.indexOf("tiles.fix.resolvecntl") && cut.indexOf("tiles.fix.resolvecntl PASS") < cut.indexOf("tiles.base "));
    assertTrue(cut, cut.contains("kgslpt: calls total=") && !cut.contains("kgslpt: cmd ") && !cut.contains("reason=time"));
    // 没有画错的格时，计数照旧排在通过的前面
    phone.removeIf(s -> s.startsWith("GPU tiles."));
    vm.removeIf(s -> s.startsWith("GPU tiles."));
    cut = report(judge(GpuCheck.PHONE, CohostCheck.ENDED, 0, phone.toArray(new String[0])), judge(GpuCheck.VM, CohostCheck.ENDED, 0, vm.toArray(new String[0]))).section(GpuCheck.BUDGET);
    assertTrue(cut, cut.contains("kgslpt: cmd GPU_COMMAND ") && cut.contains("kgslpt: unknown 7 "));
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
    assertEquals(Arrays.asList("渲染器：vmbuf：第 1 条连接（pid 5）"), GpuCheck.gfxLines(Arrays.asList("09:01:22.930 vmgfx: vmbuf：第 1 条连接（pid 5）")));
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
    /** 开始这么多毫秒以后取消 */
    long cancelAfter = Long.MAX_VALUE;
    final long t0 = now();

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
      if (p == cancelAt || now() - t0 > cancelAfter) throw new GuestShell.Cancelled();
    }
    @Override public void save(GpuCheck.Report r) { saved.add(r.end + r.cur); }
    @Override public void line(int p, String l) {}
    File gpu;
    @Override public File gpuDir() { return gpu; }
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

  /** hwcomposer 崩一次，init 连带杀掉 surfaceflinger：只算一次；安卓 17 的写法也认 */
  @Test public void guardCountsOwnDeathsOnly() {
    for (String[] w : new String[][] {{"signal 11", "signal 9"}, {"SIGSEGV", "SIGKILL"}}) {
      GpuGuard g = new GpuGuard();
      assertEquals(GpuGuard.NONE, g.line("init: Service 'vendor.hwcomposer-3' (pid 310) received " + w[0], 1, false));
      assertEquals(GpuGuard.NONE, g.line("init: Sending " + w[1] + " to service 'surfaceflinger' (pid 320) process group...", 1, false));
      assertEquals(GpuGuard.NONE, g.line("init: Service 'surfaceflinger' (pid 320) received " + w[1], 1, false));
      assertEquals("又自己崩了一次", GpuGuard.FAIL, g.line("init: Service 'surfaceflinger' (pid 420) received " + w[0], 1, false));
    }
  }
}
