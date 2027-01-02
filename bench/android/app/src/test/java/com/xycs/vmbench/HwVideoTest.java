package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.SharedPreferences;
import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 视频硬件解码：带不带的每个条件、给渲染器的名单、退回怎么记怎么作废、摘要里的一节。引擎那几项的内核是一个 sh 脚本 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class HwVideoTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final HwVideo.Dec AVC = new HwVideo.Dec("c2.qti.avc.decoder", 0, true, true), HEVC = new HwVideo.Dec("c2.qti.hevc.decoder", 1, true, false),
      VP9 = new HwVideo.Dec("c2.qti.vp9.decoder", 2, true, false), SOFT9 = new HwVideo.Dec("c2.android.vp9.decoder", 2, false, false), SOFT8 = new HwVideo.Dec("c2.android.vp8.decoder", 3, false, false);
  private static final List<HwVideo.Dec> PHONE = Arrays.asList(AVC, HEVC, VP9, SOFT9, SOFT8);
  private static final List<String> NONE = new ArrayList<>();
  private static final String P = "androidboot.qemu.hwcodec.", THREE = P + "avcdec=2 " + P + "hevcdec=2 " + P + "vpxdec=2", READY = "echo 'goldfish_pipe: media ready, codecs 0xf'; ";
  private static final String DESK = "echo sys.boot_completed=1; ", UP = "echo \"init: starting service 'console'...\"; echo 'init second stage started'; ",
      SIT = "while read x; do case \"$x\" in *'reboot -p'*) echo 'reboot: Power down'; exit 0;; esac; done; ";

  private VmEngine e;
  private VmConfig c;
  private File lib;

  @Before public void setUp() {
    HwVideo.testPhone = PHONE;
  }

  @After public void tearDown() throws Exception {
    if (e != null) {
      e.forceStop();
      until("停下", () -> !e.busy && !e.running());
      VmStore.disk = new VmStore.Disk();
    }
    VmGfx.setForTest(null, null);
    VmService.visible = false;
    HwVideo.testPhone = null;
  }

  // ---- 不用引擎的 ----

  @Test public void whatThePhoneCanDo() {
    assertEquals(HwVideo.ALL, HwVideo.hardware(PHONE));
    assertEquals("软件的不算", 0, HwVideo.hardware(Arrays.asList(SOFT9, SOFT8)));
    assertEquals("VP8 一个都没有：打开了它就放不了", HwVideo.AVC, HwVideo.hardware(Arrays.asList(AVC, VP9, SOFT9)));
    assertEquals("avc c2.qti.avc.decoder - 1\nhevc c2.qti.hevc.decoder - 0\nvp9 c2.qti.vp9.decoder c2.android.vp9.decoder 0\nvp8 - c2.android.vp8.decoder 0\n", HwVideo.list(PHONE, HwVideo.ALL));
    assertEquals("", HwVideo.list(PHONE, 0));
    assertEquals("avc c2.qti.avc.decoder - 1\n", HwVideo.list(PHONE, HwVideo.AVC));
    for (String bad : new String[] {"a b", "a\nb", "", "-", "c2.qti.avc.decoder.secure", "解码器"}) assertFalse(bad, HwVideo.nameOk(bad));
    assertTrue(HwVideo.nameOk("OMX.qcom.video.decoder.avc"));
  }

  @Test public void theCommandLineDecides() {
    assertEquals(Arrays.asList(THREE.split(" ")), HwVideo.args(HwVideo.ALL));
    assertEquals(HwVideo.ALL, HwVideo.given(HwVideo.args(HwVideo.ALL), NONE));
    assertEquals("附加内核参数里写了的听它的", HwVideo.ALL & ~HwVideo.HEVC, HwVideo.given(HwVideo.args(HwVideo.ALL), Arrays.asList(P + "hevcdec=0")));
    assertEquals("只认 2", 0, HwVideo.given(Arrays.asList(P + "avcdec=1", P + "vpxdec=20", P + "hevcdec"), NONE));
  }

  private static SharedPreferences prefs() {
    return RuntimeEnvironment.getApplication().getSharedPreferences("hwvideo", 0);
  }

  private static File live() {
    return new File(RuntimeEnvironment.getApplication().getCacheDir(), "hwvideo.live");
  }

  private static HwVideo fresh(String version) {
    return new HwVideo(prefs(), version, live());
  }

  private static HwVideo.State state(String codec, String... more) {
    return HwVideo.State.of("media codecs 0xf draw gpu live 1 yuvahb 1 undrawn 0\n" + codec + "\n" + String.join("\n", more));
  }

  private static String boot(HwVideo v, boolean stock) {
    return v.boot(HwVideo.args(v.want(null, PHONE)), NONE, PHONE, stock, null);
  }

  /** 一种解不了只退那一种；换了 App 版本、用户重新打开才再试 */
  @Test public void oneKindFallsBackByItself() {
    HwVideo v = fresh("181");
    boot(v, true);
    assertNull(v.look(state("codec vp9 opened 2 hw 2 sw 0 none 0 frames 0 standin 20 late 2 restart 2 failrun 2 why x")));
    HwVideo.State bad = state("codec vp9 opened 3 hw 3 sw 0 none 0 frames 0 standin 30 late 3 restart 3 failrun 3 why 打不开 -1010");
    assertEquals(String.format(HwVideo.Say.NOW, "VP9"), v.look(bad));
    assertNull("只说一次", v.look(bad));
    assertEquals(HwVideo.VPX, v.offMask());
    assertTrue(v.offWhy(), v.offWhy().startsWith("VP9 ") && v.offWhy().contains("打不开 -1010"));
    assertEquals("avc c2.qti.avc.decoder - 1\nhevc c2.qti.hevc.decoder - 0\n", boot(v, true));
    assertTrue(v.planned(), v.planned().startsWith("带了 H.264（c2.qti.avc.decoder）、HEVC（") && v.planned().contains("VP9 改用"));
    assertEquals("App 重开还记着", HwVideo.VPX, fresh("181").offMask());
    assertEquals("换了版本再试", 0, fresh("182").offMask());
    assertEquals("作废就是作废", 0, fresh("181").offMask());
    boot(v, true);
    v.look(bad);
    v.set(false);
    assertEquals(0, v.want(null, PHONE));
    assertEquals(HwVideo.VPX, v.offMask());
    v.set(true);
    assertEquals(HwVideo.ALL, v.want(null, PHONE));
    assertNull(v.offWhy());
  }

  @Test public void vp8DoesNotDragVp9Down() {
    HwVideo v = fresh("181");
    boot(v, true);
    assertNull(v.look(state("codec vp8 opened 9 hw 0 sw 9 none 0 frames 0 standin 0 late 0 restart 0 failrun 9 why x")));
    assertEquals(0, v.offMask());
  }

  @Test public void theGuestServiceKeepsCrashing() {
    HwVideo v = fresh("181");
    boot(v, true);
    String die = "init: Service 'android-hardware-media-c2-goldfish-hal-1-0' (pid 211) ";
    assertNull(v.line(die + "received signal 6", false));
    assertNull("被停掉的不算", v.line(die + "received signal 15", false));
    assertNull("被停掉的不算", v.line(die + "received SIGKILL", false));
    assertNull("别的服务不算", v.line("init: Service 'vendor.audio-goldfish' (pid 3) received signal 6", false));
    assertNull("关机时不算", v.line(die + "received signal 6", true));
    assertNull(v.line(die + "exited with status 1", false));
    assertNotNull(v.line(die + "received SIGABRT", false));
    assertTrue(v.section(null, NONE), v.section(null, NONE).contains("崩过 3 次，最近一次：received SIGABRT\n"));
    assertNull("早就记着了", v.line("[   30.812345] " + die + "received signal 31", false));
    assertTrue(v.section(null, NONE), v.section(null, NONE).contains("崩过 4 次，最近一次：开机后 30.8 秒 received signal 31（沙箱"));
    assertEquals(HwVideo.ALL, v.offMask());
    assertEquals(String.format(HwVideo.Say.WHY_ALL, "虚拟机的解码服务一次开机里崩了 3 次"), v.offWhy());
    boot(v, true);
    assertEquals(0, v.now());
  }

  @Test public void theKernelNeverAnswered() {
    HwVideo v = fresh("181");
    boot(v, true);
    v.line("goldfish_pipe: media ready, codecs 0xf", false);
    assertNull(v.reached());
    boot(v, true);
    assertTrue(v.reached().contains(HwVideo.Say.NOT_READY));
    assertEquals(HwVideo.ALL, v.offMask());
    HwVideo none = fresh("182");
    none.boot(NONE, NONE, PHONE, true, "x");
    assertNull("没带的那次不怪", none.reached());
  }

  /** 放着视频 App 自己崩了，连着两次才算；手机杀的、没在放的不算 */
  @Test public void theAppDiedWhileDecoding() throws Exception {
    Files.write(live().toPath(), "c2.qti.vp9.decoder\n".getBytes(StandardCharsets.UTF_8));
    assertNull(fresh("181").opened(true, false));
    assertFalse("看过就删", live().exists());
    assertNull("没在放", fresh("181").opened(true, false));
    Files.write(live().toPath(), "x".getBytes(StandardCharsets.UTF_8));
    assertNull("手机杀的", fresh("181").opened(false, true));
    assertEquals(0, fresh("181").offMask());
    Files.write(live().toPath(), "x".getBytes(StandardCharsets.UTF_8));
    assertNotNull(fresh("181").opened(true, false));
    assertEquals(HwVideo.ALL, fresh("181").offMask());
  }

  /** 好好放完、好好停了：以前崩的那次不算了 */
  @Test public void aGoodRunForgivesACrash() throws Exception {
    Files.write(live().toPath(), "x".getBytes(StandardCharsets.UTF_8));
    HwVideo v = fresh("181");
    assertNull(v.opened(true, false));
    boot(v, true);
    v.line("goldfish_pipe: media ready", false);
    v.reached();
    v.look(state("codec vp9 opened 1 hw 1 sw 0 none 0 frames 9 standin 0 late 0 restart 0 failrun 0 why "));
    assertNull(v.ended(true, true, false, false));
    Files.write(live().toPath(), "x".getBytes(StandardCharsets.UTF_8));
    assertNull(fresh("181").opened(true, false));
  }

  /** 原版系统没到桌面：那次开过解码器、连着两次才怪它；厂商系统归 MakerExtras */
  @Test public void notReachingTheDesktop() {
    HwVideo.State used = state("codec avc opened 1 hw 1 sw 0 none 0 frames 9 standin 0 late 0 restart 0 failrun 0 why ");
    HwVideo v = fresh("181");
    for (int i = 0; i < 3; i++) {
      boot(v, true);
      assertNull("没开过解码器", v.ended(false, false, true, false));
    }
    for (int i = 0; i < 3; i++) {
      boot(v, false);
      v.look(used);
      assertNull("厂商系统", v.ended(false, false, true, false));
    }
    boot(v, true);
    v.look(used);
    assertNull(v.ended(false, false, true, false));
    boot(v, true);
    v.look(used);
    assertNull("手机杀的", v.ended(false, false, true, true));
    boot(v, true);
    v.look(used);
    assertNotNull(v.ended(false, false, true, false));
    assertEquals(HwVideo.ALL, v.offMask());
  }

  /** 附加内核参数里自己写的：照写的开，渲染器也给名单，出了事不算我们带的 */
  @Test public void typedByHand() {
    HwVideo v = fresh("181");
    assertEquals("avc c2.qti.avc.decoder - 1\n", v.boot(NONE, Arrays.asList(P + "avcdec=2"), PHONE, true, HwVideo.Say.SAFE));
    assertEquals(HwVideo.AVC, v.now());
    assertEquals(0, v.mine());
    assertEquals("", v.boot(NONE, Arrays.asList(P + "avcdec=0"), PHONE, true, null));
    assertTrue(v.planned(), v.planned().contains(HwVideo.Say.TYPED));
  }

  @Test public void theBookIsReadCarefully() {
    for (String s : new String[] {null, "", "x", "media live many", "media live 1\ncodec vp9 opened x"}) assertNull(s, HwVideo.State.of(s));
    HwVideo.State t = HwVideo.State.of("media codecs 0xf draw cpu live 1 yuvahb 0 undrawn 2 later 7\ncodec vp9 opened 3 hw 2 sw 1 none 0 frames 1234 standin 2 late 1 restart 1 failrun 0 why 手机收走了 why -19\n"
        + "flow vp9 in 1240 out 1232 skip 3 decode_us 8123 get_us 1500 get_max_us 33000\ncodec av1 opened 9\nnow vp9 1920x1080 hw c2.qti.vp9.decoder\nnow avc 640x360 sw c2.android.avc.decoder\n");
    assertEquals(Arrays.asList("VP9 1920×1080，手机硬件（c2.qti.vp9.decoder）", "H.264 640×360，手机软件（c2.android.avc.decoder）"), t.now);
    assertEquals(1, t.lines().size());
    String l = t.lines().get(0);
    for (String want : new String[] {"开过 3 路（手机硬件 2、手机软件 1、都没开成 0）", "交进 1240 包、手机出 1232 张、还给虚拟机 1234 帧，其中补的 2 张", "没用上 3 张", "平均 8.1 毫秒", "平均等 1.5、最久 33.0 毫秒", "出错：手机收走了 why -19"}) assertTrue(l, l.contains(want));
    HwVideo v = fresh("181");
    assertEquals("这次打开 App 还没开过机", "", v.section(t, NONE));
    boot(v, true);
    String s = v.section(t, Arrays.asList("VP9 开了 c2.qti.vp9.decoder"));
    assertTrue(s, s.startsWith("==视频==\n这次带了 H.264") && s.contains("经过 CPU 倒一遍（慢），这种缓冲显卡画不进去，没画成 2 张") && s.contains("正在放：VP9 1920×1080") && s.contains("渲染器：VP9 开了") && s.contains("还没说接上了"));
    assertNotNull(v.toLog(t));
    assertNull("没有新开的不重复写", v.toLog(t));
  }

  // ---- 引擎 ----

  private interface Cond { boolean ok() throws Exception; }

  private void until(String what, Cond ok) throws Exception {
    for (int i = 0; i < 4000 && !ok.ok(); i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertTrue(what + "：" + e.stage + " " + e.status, ok.ok());
  }

  private void off() throws Exception {
    int[] quiet = {0};
    until("没有停下来", () -> (quiet[0] = e.busy || e.running() ? 0 : quiet[0] + 1) > 20);
  }

  private void engine(boolean maker) throws Exception {
    StoreFixture.fresh();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "videolib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    VmGfx.setForTest(0, null);
    VmService.visible = true;
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    UiKt.setEngine(e);
    e.guest.startTimeoutMs = 50;
    e.guest.pollMs = 5;
    e.store.prefs().edit().putBoolean("topShare", false).putBoolean(PhoneVsync.PREF, false).commit();
    VmGfx.oneGo = false;
    e.store.image.dir.mkdirs();
    for (String p : AndroidImage.PARTS) StoreFixture.img(e.store.image.part(p), 1, false);
    StoreFixture.put(new File(e.store.image.dir, "READY"), (byte) '1');
    c = e.store.create("一台");
    if (maker) {
      SystemImport g = StoreFixture.gsi(e.store, "厂商包");
      StringBuilder rom = new StringBuilder("vmrom-facts 1\npart system 1 ");
      for (int i = 0; i < 64; i++) rom.append('a');
      StoreFixture.put(new File(g.dir, "ROM"), (rom + "\nblank my_company\nend").getBytes(StandardCharsets.UTF_8));
      c.system = VmConfig.gsi(g.id());
    }
    c.net = false;
    c.root = VmConfig.ROOT_NONE;
    c.save();
    e.setRunMode(1);
  }

  private void kernel(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private static int with(String boot) {
    return boot.split("androidboot\\.qemu\\.hwcodec\\.[a-z]+=2", -1).length - 1;
  }

  private String once() throws Exception {
    int n = boots().length;
    e.start(c);
    until("到桌面", () -> boots().length == n + 1 && e.booted());
    String b = boots()[n];
    e.shutdown();
    off();
    return b;
  }

  /** 默认就带；关了、安全模式不带，安全模式的命令行开关开着关着一个字也不差 */
  @Test public void onByDefaultButNeverInSafeMode() throws Exception {
    engine(false);
    kernel(UP + READY + DESK + SIT);
    assertTrue(e.hwVideo());
    assertNull(e.hwVideoWhyNot(c), e.hwVideoWhyNot(c));
    VmGfx.testMediaState = "media codecs 0xf draw none live 0 yuvahb 1 undrawn 0\n";
    String b = once();
    assertEquals(b, 3, with(b));
    assertEquals(HwVideo.list(PHONE, HwVideo.ALL), VmGfx.testMedia);
    String d = e.digestNow(c);
    assertTrue(d, d.contains("==视频==\n这次带了 H.264（c2.qti.avc.decoder）") && d.contains("还没有应用用它放过视频") && d.contains(HwVideo.Say.TITLE + "（H.264、HEVC、VP9）"));
    assertNull(e.hwVideoOff());
    e.setHwVideo(false);
    assertEquals(HwVideo.Say.OFF, e.hwVideoWhyNot(c));
    b = once();
    assertEquals(b, 0, with(b));
    assertEquals("上一台的不能留着", "", VmGfx.testMedia);
    e.setRunMode(0);
    String plain = once();
    e.setHwVideo(true);
    assertEquals(HwVideo.Say.SAFE, e.hwVideoWhyNot(c));
    String safe = once();
    assertFalse(safe, safe.contains("hwcodec"));
    assertEquals(plain, safe);
    assertEquals("", VmGfx.testMedia);
    assertTrue(VmGfx.testEnv, VmGfx.testEnv.contains("VMGFX_YUV_AHB=1"));
  }

  @Test public void noHardwareNoProps() throws Exception {
    engine(false);
    HwVideo.testPhone = Arrays.asList(SOFT9, SOFT8);
    kernel(UP + READY + DESK + SIT);
    assertEquals(HwVideo.Say.NO_DECODER, e.hwVideoWhyNot(c));
    String b = once();
    assertEquals(b, 0, with(b));
  }

  /** 放着放着发现解不了：当场说，下次开机那一种不带，别的照带 */
  @Test public void aBadDecoderIsLeftOutNextTime() throws Exception {
    engine(false);
    kernel(UP + READY + DESK + SIT);
    e.start(c);
    until("到桌面", e::booted);
    assertNull(e.hwVideoNow());
    VmGfx.testMediaState = "media codecs 0xf draw gpu live 1 yuvahb 1 undrawn 0\ncodec vp9 opened 3 hw 3 sw 0 none 0 frames 0 standin 9 late 0 restart 0 failrun 3 why x\nnow vp9 1920x1080 hw c2.qti.vp9.decoder\n";
    assertEquals("VP9 1920×1080，手机硬件（c2.qti.vp9.decoder）", e.hwVideoNow());
    until("一分钟里看出来", () -> {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
      return e.hwVideoOff() != null;
    });
    assertNull("还有别的能带", e.hwVideoWhyNot(c));
    e.shutdown();
    off();
    String log = new String(Files.readAllBytes(new File(c.logs(), "last.log").toPath()), StandardCharsets.UTF_8);
    assertTrue(log, log.contains(HwVideo.TAG + "这台手机解不了 VP9") && log.contains("到现在：VP9 硬件 3 路"));
    String b = once();
    assertEquals(b, 2, with(b));
    assertFalse(b, b.contains("vpxdec"));
    e.setHwVideo(true);
    assertEquals(3, with(once()));
  }

  /** 厂商系统头一次带着没开成：马上不带再开一次，说的话里有它；用户重新打开再试 */
  @Test public void aMakerSystemDropsIt() throws Exception {
    engine(true);
    kernel(UP + READY + "case \"$*\" in *hwcodec*) exit 3;; esac; " + DESK + SIT);
    e.start(c);
    until("自己再开一次就到了", () -> boots().length == 2 && e.booted());
    assertEquals(3, with(boots()[0]));
    assertEquals(0, with(boots()[1]));
    assertTrue(e.extras.note(), e.extras.note().contains("「" + HwVideo.Say.TITLE + "」"));
    assertEquals(e.extras.off(), e.hwVideoWhyNot(c));
    assertNull("不是解码器坏了", e.hwVideoOff());
    e.shutdown();
    off();
    e.setHwVideo(true);
    assertNull(e.hwVideoWhyNot(c), e.hwVideoWhyNot(c));
  }
}
