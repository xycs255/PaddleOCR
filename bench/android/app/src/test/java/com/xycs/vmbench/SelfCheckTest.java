package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 自检的脚本在本机 sh 里真跑（安卓的命令是假的）：全好时全过；各种坏法都落在对的那一项上，不影响别的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SelfCheckTest {
  private GuestKit k;
  private Fake h;
  private SelfCheck sc;
  private File disk, tombs;

  private final class Fake implements SelfCheck.Host {
    Object ses = "boot1";
    final GuestShell sh = k.sh();
    String gfx = "3.0 秒：……：rcFBPost 42 次，平均 16.9 ms，最长 30.0 ms，分档 0/1", noRotate, rotateWhy;
    boolean backOk = true, net = true, tone = true, loud = true;
    VmSound.Stats snd = new VmSound.Stats();
    final List<String> did = new ArrayList<>();
    int cancelAt = -1;
    IOException clipErr, crashErr;
    String sndErr;
    boolean muted, phoneZero, turned, cancelNow, asked;
    int settled, rateState = SelfCheck.OK, identState = SelfCheck.OK;
    GuestDefaults.Battery phone = GuestDefaults.Battery.of(57, 100, 2, 2, 301, 3912);

    @Override public Object session() { return ses; }
    @Override public GuestShell guest() { return sh; }

    @Override public boolean clip(String text) throws IOException {
      if (clipErr != null) throw clipErr;
      return backOk;
    }

    @Override public void pressBack() {
      did.add("back");
      try {
        k.put("key", "/dev/input/event0: EV_KEY       KEY_BACK             DOWN\n");
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }

    @Override public String gfxStats() { return gfx; }

    @Override public void helper(File dst) throws IOException {
      Files.write(dst.toPath(), new byte[] {1});
      if (!tone) return;
      snd.opens++;
      snd.played += 600_000;
      snd.heard += loud ? 600_000 : 0;
      snd.peak = 6000;
    }

    @Override public VmSound.Stats sound() { return snd; }
    @Override public String soundError() { return sndErr; }
    @Override public boolean asked() { return asked; }
    @Override public boolean soundMuted() { return muted; }
    @Override public boolean phoneVolumeZero() { return phoneZero; }
    @Override public void settle() { settled++; }
    @Override public boolean turnedBack() { return turned; }
    @Override public String cannotRotate() { return noRotate; }

    @Override public String rotate(boolean land) throws IOException {
      did.add(land ? "land" : "port");
      if (land && rotateWhy != null) return rotateWhy;
      k.put("rot", land ? "90" : "0");
      return null;
    }

    @Override public GuestDefaults.Battery battery() { return phone; }
    @Override public Object[] refresh() { return new Object[] {rateState, "60 Hz 换到 120 Hz"}; }
    @Override public Object[] identity(GuestShell.Tick tick) { return new Object[] {identState, identState == SelfCheck.OK ? "都改成了" : "这几项没改成：型号"}; }
    @Override public Object[] wifi() { return new Object[] {SelfCheck.OK, "连着"}; }
    Object[] noNet;
    @Override public Object[] noNet() { return noNet; }
    @Override public Tombstones.Found crashes(GuestShell.Tick tick) throws IOException {
      if (crashErr != null) throw crashErr;
      return Tombstones.parse(sh.run(Tombstones.script(), 30_000).outText());
    }

    @Override public boolean net() { return net; }
    @Override public String netDetail(List<String> names) { return "手机：" + names; }
    @Override public List<String> netHosts() { return Arrays.asList("a.example", "b.example"); }
    @Override public File disk() { return disk; }
    @Override public long now() { return System.currentTimeMillis(); }

    @Override public void step(int done, int all, String what) throws IOException {
      if (cancelNow || done >= 0 && done == cancelAt) throw new GuestShell.Cancelled();
    }
  }

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    disk = new File(k.base, "vm");
    disk.mkdirs();
    k.fake("sleep", "exec " + (new File("/bin/sleep").exists() ? "/bin/sleep" : "/usr/bin/sleep") + " 0.05");  // 脚本里等动画的时间在这里不用真等
    k.fake("id", "echo 0");
    k.fake("getprop", "case $1 in '') cat " + k.base + "/props 2>/dev/null;; *release) echo 14;; *boot_completed) echo 1;; *sdk) echo 34;; *abilist) echo arm64-v8a;; init.svc.*) cat " + k.base + "/$1 2>/dev/null;; esac");
    k.put("init.svc.keystore2", "running\n");
    k.put("init.svc.vendor.keymint-default", "running\n");
    k.put("init.svc.vendor.gatekeeper-1-0", "running\n");
    k.fake("pidof", "[ \"$1\" = \"$(cat " + k.base + "/gone 2>/dev/null)\" ] && exit 1; echo 1");
    k.fake("df", "echo 'Filesystem 1K-blocks Used Available Use% Mounted'; echo '/dev/block/dm-3 9000000 1000000 8000000 12% /data'");
    // 真的 getevent 等到有按键才退出；这里等 pressBack 写下 key 文件（等到有内容：文件刚建好、字还没写进去时就读，会读成空的）
    k.fake("getevent", "echo 'add device 1: /dev/input/event0'; while [ ! -s " + k.base + "/key ]; do sleep 0.05; done; cat " + k.base + "/key");
    k.fake("cmd", "echo \"cmd $*\" >>" + k.calls);
    k.fake("input", "echo \"input $*\" >>" + k.calls);
    k.fake("ping", "echo 'PING a.example (1.2.3.4) 56(84) bytes of data.'");
    k.fake("nc", "cat >/dev/null; printf 'HTTP/1.1 204 No Content\\r\\n\\r\\n'");
    dumps("case \"$1\" in power) echo '  mWakefulness=Awake';; connectivity) echo ' NetworkAgentInfo{ [ETHERNET] VALIDATED }';;\n"
        + "window) r=$(cat " + k.base + "/rot 2>/dev/null || echo 0); echo ' mDisplayRotation=undefined'; echo \" mDisplayRotation=ROTATION_$r mDisplayRotation=ROTATION_$r x\";; esac");
    k.fake("app_process", "[ -s \"$CLASSPATH\" ] && echo \"app_process $*\" >>" + k.calls);
    k.put("battery", dumpsys(true, 57, false, true));
    image(4, 6, true);
    k.fake("pm", "echo \"pm $*\" >>" + k.calls + "\ncase $1 in install-create) echo 'Success: created install session [12345]';; install-abandon) [ $2 = 12345 ];; list) echo package:a; echo package:b;; esac");
    tombs = new File(k.base, "tombstones");
    tombs.mkdirs();
    Tombstones.dir = tombs.getPath();
    h = new Fake();
    sc = check();
  }

  private SelfCheck check() {
    SelfCheck s = new SelfCheck(h);
    s.tmp = k.base.getPath();
    s.bootcp = "";
    s.toneWaitMs = 300;
    s.settleMs = 0;
    s.payload = 100_000;
    return s;
  }

  @After public void tearDown() {
    Tombstones.dir = "/data/tombstones";
    k.close();
  }

  @Test public void theKeyServicesMustBeRunning() throws Exception {
    assertEquals("在跑，用底座的密钥，软件实现", item(sc.run("1"), "tee").detail);
    k.put("init.svc.vendor.gatekeeper-1-0", "restarting\n");
    SelfCheck.Item i = item(sc.run("1"), "tee");
    assertEquals(SelfCheck.FAIL, i.state);
    assertEquals("没在跑：锁屏密码的核对", i.detail);
    // 安卓 10、11：没有 keymint，钥匙串叫 keystore
    for (String f : new String[] {"keystore2", "vendor.keymint-default", "vendor.gatekeeper-1-0"}) assertTrue(new File(k.base, "init.svc." + f).delete());
    assertEquals("没在跑：钥匙串", item(sc.run("1"), "tee").detail);
    k.put("init.svc.keystore", "running\n");
    assertEquals(SelfCheck.OK, item(sc.run("1"), "tee").state);
  }

  /** 虚拟机的截图：16 字节头 + 每像素 4 字节 */
  private void image(int w, int hh, boolean colors) throws Exception {
    byte[] b = new byte[16 + w * hh * 4];
    b[0] = (byte) w;
    b[4] = (byte) hh;
    if (colors) for (int i = 16; i < b.length; i++) b[i] = (byte) (i * 31);
    Files.write(new File(k.base, "shot").toPath(), b);
    k.fake("screencap", "cat " + k.base + "/shot >\"$1\"");
  }

  private static SelfCheck.Item item(SelfCheck.Report r, String id) {
    for (SelfCheck.Item i : r.items) if (i.id.equals(id)) return i;
    throw new AssertionError(id);
  }

  /** 单测环境里 lseek 恒返回 0，查不出空洞，所以这一项在这里最好也只能是「留意」 */
  private static int best(SelfCheck.Item i) {
    if (!i.id.equals("sparse")) return SelfCheck.OK;
    assertTrue(i.detail, i.detail.startsWith("内容一致"));
    return SelfCheck.WARN;
  }

  private void only(SelfCheck.Report r, String id, int state, String says) {
    SelfCheck.Item i = item(r, id);
    assertEquals(i.detail, state, i.state);
    assertTrue(i.detail, i.detail.contains(says));
    for (SelfCheck.Item x : r.items) if (x != i) assertEquals(x.id + "：" + x.detail, best(x), x.state);
  }

  /** 假的 dumpsys：电量那份在 battery 文件里，别的由 body 说 */
  private void dumps(String body) throws IOException {
    k.fake("dumpsys", "[ \"$1\" = battery ] && exec cat " + k.base + "/battery\n" + body);
  }

  /** 安卓 14 的 dumpsys battery；老版本没有 Dock 那行 */
  private static String dumpsys(boolean present, int level, boolean ac, boolean usb) {
    return "Current Battery Service state:\n  AC powered: " + ac + "\n  USB powered: " + usb + "\n  Wireless powered: false\n  Dock powered: false\n  Max charging current: 0\n"
        + "  Charge counter: 0\n  status: 2\n  health: 2\n  present: " + present + "\n  level: " + level + "\n  scale: 100\n  voltage: 3912\n  temperature: 301\n  technology: Li-ion\n";
  }

  @Test public void batteryIsComparedWithThePhone() throws Exception {
    only(sc.run("127"), "battery", SelfCheck.OK, "虚拟机 57%、插着电，手机 57%、插着电，用命令告诉安卓的");
    k.put("vmbatt", "57,2,2,301,3912,2850000\n");
    SelfCheck c = check();
    c.battery = k.base + "/vmbatt";
    k.put("battery", dumpsys(true, 58, true, false));
    only(c.run("127"), "battery", SelfCheck.OK, "虚拟机 58%、插着电，手机 57%、插着电，虚拟电池给的");
    k.put("battery", dumpsys(true, 90, false, true));
    only(check().run("127"), "battery", SelfCheck.WARN, "虚拟机 90%");
    k.put("battery", dumpsys(true, 57, false, false));
    only(check().run("127"), "battery", SelfCheck.WARN, "没插电，手机 57%、插着电");
    k.put("battery", dumpsys(false, 0, false, false));
    only(check().run("127"), "battery", SelfCheck.WARN, "当作没有电池");
    k.put("battery", "Can't find service: battery\n");
    only(check().run("127"), "battery", SelfCheck.FAIL, "没有报电量");
    h.phone = null;
    only(check().run("127"), "battery", SelfCheck.SKIP, "关着");
  }

  @Test public void refreshRateSaysWhatTheEngineSays() {
    h.rateState = SelfCheck.WARN;
    only(sc.run("127"), "refresh", SelfCheck.WARN, "60 Hz 换到 120 Hz");
  }

  @Test public void deviceInfoSaysWhatTheEngineSays() {
    h.identState = SelfCheck.FAIL;
    only(sc.run("127"), "ident", SelfCheck.FAIL, "没改成：型号");
  }

  @Test public void everythingPassesAndNothingIsLeftBehind() throws Exception {
    File dl = new File(GuestFiles.downloadDir());
    k.guest("mkdir -p '" + dl + "'; cd '" + dl + "'; echo x >'自检 ~vmcheck.bin'; echo x >'自检 ~vmcheck (2).bin'");  // 上次测到一半断了留下的
    SelfCheck.Report r = sc.run("127");
    for (SelfCheck.Item i : r.items) assertEquals(i.id + "：" + i.detail, best(i), i.state);
    assertEquals(17, r.items.size());
    assertEquals("通过 16 项，留意 1 项", r.summary());
    assertTrue(item(r, "keys").detail, item(r, "keys").detail.contains("42 帧"));
    assertTrue(item(r, "install").detail, item(r, "install").detail.contains("2 个应用"));
    assertTrue(k.calls(), k.calls().contains("pm install-abandon 12345"));
    assertEquals("Download 里不留文件", "", k.guest("ls -A '" + GuestFiles.downloadDir() + "'"));
    assertEquals(0, disk.list().length);
    assertFalse(new File(k.base, "vmcheck.jar").exists());
    assertEquals(java.util.Arrays.asList("back", "land", "port"), h.did);
    assertEquals(1, h.settled);
    assertFalse(r.partial);
  }

  @Test public void systemTroubleIsNamed() throws Exception {
    k.put("props", "[init.svc.logd]: [running]\n[init.svc.vendor.audio-hal]: [restarting]\n");
    only(sc.run("127"), "system", SelfCheck.WARN, "vendor.audio-hal");
    k.put("gone", "surfaceflinger");
    only(check().run("127"), "system", SelfCheck.FAIL, "surfaceflinger");
  }

  @Test public void nativeCrashesComeWithTheirStack() throws Exception {
    TombstonesTest.put(tombs, "tombstone_00", TombstonesTest.text("com.android.systemui", "RenderThread", "21:02:58", 30, "tu_fence_finish"));
    SelfCheck.Report r = sc.run("127");
    only(r, "system", SelfCheck.WARN, "这次开机崩过 1 个原生进程：com.android.systemui（线程 RenderThread，SIGSEGV");
    File f = new File(k.base, "r.txt");
    r.save(f);
    SelfCheck.Report b = SelfCheck.Report.load(f);
    assertEquals(r.full(), b.full());
    assertTrue(b.full(), b.full().startsWith(b.section()) && b.full().contains("\n--系统服务和时间--\n[1] 21:02:58") && b.full().contains("\n#19 pc") && !b.full().contains("SECRET"));
    assertFalse("诊断摘要里另有一节，不重复放", b.section().contains("#00 pc"));
    h.crashErr = new IOException("上一次还没查完");
    only(check().run("127"), "system", SelfCheck.WARN, "没查成有没有原生进程崩溃：上一次还没查完");
  }

  @Test public void theNumberOnThePageIsTheNumberOfChecks() throws Exception {
    assertEquals(SelfCheck.COUNT, sc.run("127").items.size());
  }

  @Test public void colorCountReadsRight() throws Exception {
    assertTrue(sc.run("127").items.get(5).detail.contains("（抽样有 "));
    image(40, 60, true);
    byte[] b = Files.readAllBytes(new File(k.base, "shot").toPath());
    new java.util.Random(1).nextBytes(b);
    b[0] = 40;
    b[1] = b[2] = b[3] = b[5] = b[6] = b[7] = 0;
    b[4] = 60;
    Files.write(new File(k.base, "shot").toPath(), b);
    only(check().run("127"), "screen", SelfCheck.OK, "（抽样有很多种颜色）");
  }

  @Test public void blackScreenFailsButASleepingOneOnlyWarns() throws Exception {
    image(4, 6, false);
    only(sc.run("127"), "screen", SelfCheck.FAIL, "黑屏");
    dumps("case \"$1\" in power) echo mWakefulness=Asleep;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mDisplayRotation=ROTATION_$(cat " + k.base + "/rot);; esac");
    only(check().run("127"), "screen", SelfCheck.WARN, "关着");
  }

  @Test public void keyThatNeverArrives() throws Exception {
    k.put("key", "nothing\n");
    k.fake("getevent", "echo 'could not get event'");
    only(sc.run("127"), "keys", SelfCheck.FAIL, "没收到按键");
    k.fake("getevent", "echo '/dev/input/event0: EV_ABS ABS_MT_POSITION_X 000'");
    only(check().run("127"), "keys", SelfCheck.WARN, "有人碰");
  }

  @Test public void soundFailuresSayWhichSideBroke() throws Exception {
    h.tone = false;
    only(sc.run("127"), "sound", SelfCheck.FAIL, "手机这边没收到");
    k.fake("app_process", "echo 'UnsupportedOperationException Cannot create AudioTrack' >&2; exit 1");
    only(check().run("127"), "sound", SelfCheck.FAIL, "Cannot create AudioTrack");
    assertFalse("放不出来也不留助手", new File(k.base, "vmcheck.jar").exists());
    SelfCheck c = check();
    c.bootcp = "echo no classpath >&2; exit 1\n";
    only(c.run("127"), "sound", SelfCheck.FAIL, "no classpath");
    assertFalse(new File(k.base, "vmcheck.jar").exists());
    k.fake("app_process", "exit 0");
    h.tone = true;
    h.loud = false;  // 以前响过（peak 不是 0），这一声却是静音
    only(check().run("127"), "sound", SelfCheck.WARN, "全是静音");
    h.loud = true;
    h.muted = true;
    only(check().run("127"), "sound", SelfCheck.WARN, "点了静音");
    h.sndErr = "手机的播放器开不了：x";
    only(check().run("127"), "sound", SelfCheck.FAIL, "播放器开不了");
    h.sndErr = null;
    h.muted = false;
    h.phoneZero = true;
    only(check().run("127"), "sound", SelfCheck.WARN, "手机的媒体音量是 0");
    h.phoneZero = false;
    h.snd = null;
    only(check().run("127"), "sound", SelfCheck.SKIP, "没有声卡");
  }

  @Test public void networkTellsDnsFromConnection() throws Exception {
    k.fake("nc", "exit 1");
    String dumpsys = "case \"$1\" in power) echo mWakefulness=Awake;; connectivity) echo '%s';; window) echo mDisplayRotation=ROTATION_$(cat " + k.base + "/rot);; esac";
    only(sc.run("127"), "net", SelfCheck.OK, "不过自检自己没连上");
    dumps(String.format(dumpsys, " NetworkAgentInfo{ Capabilities: INTERNET&TRUSTED }"));
    only(check().run("127"), "net", SelfCheck.FAIL, "连不上外网（b.example 没有答复）");
    k.fake("nc", "case \"$*\" in *443) exit 0;; esac; echo 'nc: connect: Connection refused' >&2; exit 1");
    only(check().run("127"), "net", SelfCheck.WARN, "443 端口连得上，检测用的 80 端口不行（b.example nc: connect: Connection refused）");
    k.fake("nc", "cat >/dev/null; printf 'HTTP/1.1 204 No Content\\r\\n\\r\\n'");
    dumps(String.format(dumpsys, " NetworkAgentInfo{ Score(Policies : EVER_VALIDATED&ACCEPT_UNVALIDATED) Capabilities: INTERNET&TRUSTED }"));
    only(check().run("127"), "net", SelfCheck.WARN, "安卓还没确认能上网");
    assertFalse(item(check().run("127"), "net").detail.contains("登录"));
    k.fake("nc", "exit 1");
    k.fake("ping", "echo 'ping: unknown host' >&2; exit 1");
    only(check().run("127"), "net", SelfCheck.FAIL, "域名解析不了；手机：[a.example, b.example]");
    // 虚拟机里的 Wi-Fi 是用户自己关的：不算故障，也不叫人去查手机的网络
    h.noNet = new Object[] {SelfCheck.SKIP, GuestWifi.State.USER_OFF.text};
    only(check().run("127"), "net", SelfCheck.SKIP, "现在没有网：虚拟机里的 Wi-Fi 是你关的");
    h.noNet = null;
    k.fake("nc", "cat >/dev/null; case \"$*\" in *a.example*) echo 'nc: a.example:80: No address associated with hostname' >&2; exit 1;; esac; printf 'HTTP/1.1 204 No Content\\r\\n\\r\\n'");
    k.fake("ping", "case \"$*\" in *b.example) echo 'PING b.example (1.2.3.4) 56(84) bytes of data.';; *) exit 1;; esac");
    dumps(String.format(dumpsys, " NetworkAgentInfo{ Score(Policies : EVER_VALIDATED&IS_VALIDATED) }"));
    only(check().run("127"), "net", SelfCheck.OK, "安卓确认能上网，自检也连得上外网；这几个域名解析不了：a.example");
    // ping 用不了，别的照通：不能说域名解析不了（v167 安卓 17）
    k.fake("ping", "echo 'ping: socket: Operation not permitted' >&2; exit 2");
    k.fake("nc", "cat >/dev/null; printf 'HTTP/1.1 204 No Content\\r\\n\\r\\n'");
    String fine = item(check().run("127"), "net").detail;
    assertTrue(fine, fine.contains("自检也连得上外网") && !fine.contains("解析不了"));
    k.fake("nc", "exit 1");  // 真的一个都不行：两边说的原话都要写出来
    only(check().run("127"), "net", SelfCheck.OK, "不过自检自己没连上（a.example 没有答复；ping：ping: socket: Operation not permitted）");
    dumps(String.format(dumpsys, " NetworkAgentInfo{ Capabilities: INTERNET&TRUSTED }"));
    k.fake("ping", "echo 'PING x (1.2.3.4) 56(84) bytes of data.'");
    k.fake("nc", "cat >/dev/null; case \"$*\" in *a.example*) echo 'HTTP/1.1 302 Found';; *) echo 'HTTP/1.1 204 No Content';; esac");
    assertFalse("第一个要登录就换下一个", item(check().run("127"), "net").detail.contains("登录"));
    k.fake("nc", "cat >/dev/null; case \"$*\" in *a.example*) echo 'HTTP/1.1 302 Found';; *) exit 1;; esac");
    only(check().run("127"), "net", SelfCheck.WARN, "可能要先登录");
    h.net = false;
    only(check().run("127"), "net", SelfCheck.SKIP, "没开网络");
  }

  @Test public void rotationIsAlwaysUndone() throws Exception {
    h.rotateWhy = "这个系统不认转屏命令";
    only(sc.run("127"), "rotate", SelfCheck.FAIL, "不认转屏命令");
    assertEquals("port", h.did.get(h.did.size() - 1));
    h.rotateWhy = null;
    dumps("case \"$1\" in power) echo mWakefulness=Awake;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mDisplayRotation=ROTATION_0;; esac");
    only(check().run("127"), "rotate", SelfCheck.FAIL, "方向却不对");
    h.turned = true;
    only(check().run("127"), "rotate", SelfCheck.WARN, "又被转回来");
    h.turned = false;
    dumps("case \"$1\" in power) echo mWakefulness=Awake;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mDisplayRotation=ROTATION_90;; esac");
    h.did.clear();
    only(check().run("127"), "rotate", SelfCheck.SKIP, "现在就是横的");
    assertEquals("前台应用要横屏时不去动它", java.util.Arrays.asList("back"), h.did);
    h.noRotate = "正在录屏";
    h.did.clear();
    only(check().run("127"), "rotate", SelfCheck.SKIP, "正在录屏");
    assertEquals(java.util.Arrays.asList("back"), h.did);
  }

  /** 老安卓的窗口信息里没有方向，从屏幕信息里认 */
  @Test public void rotationOnOlderSystems() throws Exception {
    dumps("case \"$1\" in power) echo mWakefulness=Awake;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mCurrentRotation;;\n"
        + "display) echo \"    mBaseDisplayInfo=DisplayInfo{x, rotation 3, density 420}\"; echo \"    mOverrideDisplayInfo=DisplayInfo{x, displayId 0, real 1080 x 2400, "
        + "rotation $(($(cat " + k.base + "/rot 2>/dev/null || echo 0) / 90)), density 420 (420.0 x 420.0) dpi}\";; esac");
    only(sc.run("127"), "rotate", SelfCheck.OK, "转成横屏（90°）又转回来了");
  }

  @Test public void brokenChannelAndRebootSkipTheRest() throws Exception {
    k.dead = true;
    h.sh.startTimeoutMs = 300;
    SelfCheck.Report r = sc.run("127");
    assertEquals(SelfCheck.FAIL, item(r, "shell").state);
    assertEquals(SelfCheck.SKIP, item(r, "sound").state);
    assertEquals("不用虚拟机的那项照做", best(item(r, "sparse")), item(r, "sparse").state);
    assertEquals("shell", r.ids(SelfCheck.FAIL));
    k.dead = false;
    h.asked = true;
    h.clipErr = new IOException("助手没有回应") {
      @Override public String getMessage() {
        h.ses = "boot2";  // 做到剪贴板时虚拟机重启了
        return "助手没有回应";
      }
    };
    r = check().run("127");
    assertEquals("虚拟机没了，失败说明不了什么", SelfCheck.SKIP, item(r, "clip").state);
    assertEquals("", r.ids(SelfCheck.FAIL));
    assertEquals(SelfCheck.OK, item(r, "screen").state);
    assertTrue(item(r, "files").detail, item(r, "files").detail.contains("中途停了"));
    h.ses = "boot3";
    h.asked = false;  // 没人要它停：是这一项把虚拟机弄崩的
    r = check().run("127");
    assertEquals("clip", r.ids(SelfCheck.FAIL));
    assertTrue(item(r, "clip").detail, item(r, "clip").detail.contains("自己停了"));
    assertEquals(SelfCheck.SKIP, item(r, "files").state);
  }

  @Test public void cancelStopsAtOnce() throws Exception {
    h.cancelAt = 3;
    SelfCheck.Report r = sc.run("127");
    assertTrue(h.did.isEmpty());
    assertTrue(r.partial);
    assertEquals("测出来的留着", 3, r.count(SelfCheck.OK));
    assertEquals(14, r.count(SelfCheck.SKIP));
    assertTrue(r.summary(), r.summary().contains("没做完"));
    File f = new File(k.base, "r.txt");
    r.save(f);
    assertTrue(SelfCheck.Report.load(f).partial);
  }

  @Test public void cancelDoesNotWaitForAStuckCommand() throws Exception {
    k.fake("pm", "echo \"pm $*\" >>" + k.calls + "\ncase $1 in install-create) echo 'Success: created install session [777]'; exit;; esac\n"
        + "[ -e " + k.base + "/stuck ] && exit; touch " + k.base + "/stuck; while :; do sleep 1; done");
    Thread t = new Thread(() -> {
      while (!new File(k.base, "stuck").exists()) Thread.yield();
      h.cancelNow = true;
    });
    t.start();
    long t0 = System.nanoTime();
    SelfCheck.Report r = sc.run("127");
    assertTrue((System.nanoTime() - t0) / 1e9 + " 秒", System.nanoTime() - t0 < 30_000_000_000L);
    assertEquals(SelfCheck.SKIP, item(r, "install").state);
    assertEquals(SelfCheck.OK, item(r, "files").state);
    assertEquals("", r.ids(SelfCheck.FAIL));
    assertEquals("被打断的那次撤销要补上", 3, k.calls().split("install-abandon 777", -1).length);
  }

  @Test public void consoleBusyRightAfterBootIsWaitedFor() throws Exception {
    k.dead = true;
    h.sh.startTimeoutMs = 200;
    SelfCheck s = check();
    s.settleMs = 60_000;
    new Thread(() -> {
      try {
        Thread.sleep(700);
      } catch (InterruptedException ignored) {
      }
      k.dead = false;
    }).start();
    assertEquals(SelfCheck.OK, item(s.run("127"), "shell").state);
  }

  @Test public void framesAreCountedWhicheverWayTheyAreComposed() {
    assertEquals("12", SelfCheck.frames("往返 5 次；rcComposeAsync 12 次，平均 16.8 ms，最长 30.0 ms，分档 0")[0]);
    String[] f = SelfCheck.frames("rcFBPost 4 次，平均 40.0 ms，最长 1 ms；rcComposeAsync 30 次，平均 17.0 ms，最长 1 ms；rcComposeWithoutPost 4 次，平均 9.0 ms");
    assertEquals("34", f[0]);
    assertEquals("17.0", f[1]);
    assertEquals("6", SelfCheck.frames("rcComposeWithoutPost 6 次，平均 9.0 ms")[0]);
    assertEquals("0", SelfCheck.frames("这段时间没有送显/合成指令")[0]);
  }

  @Test public void missingNumbersAreNotCalledFull() throws Exception {
    k.fake("df", "echo");
    only(sc.run("127"), "space", SelfCheck.WARN, "没查全");
  }

  @Test public void reportSurvivesSavingAndFitsTheDigest() throws Exception {
    List<SelfCheck.Item> l = new ArrayList<>();
    for (int i = 0; i < 30; i++) l.add(new SelfCheck.Item("i" + i, "第 " + i + " 项", i == 29 ? SelfCheck.FAIL : SelfCheck.OK, new String(new char[140]).replace('\0', '字')));
    SelfCheck.Report r = new SelfCheck.Report(123456789000L, "127", l);
    String s = r.section();
    assertTrue(s.length() <= SelfCheck.BUDGET);
    assertTrue("没过的排在最前", s.indexOf("第 29 项") < s.indexOf("第 0 项"));
    assertTrue(s, s.contains("项略）"));
    File f = new File(k.base, "r.txt");
    r.save(f);
    assertEquals(s, SelfCheck.Report.load(f).section());
    Files.write(f.toPath(), "v1\t1\t127\nx\t9\ty\tz\n".getBytes(StandardCharsets.UTF_8));
    assertNull(SelfCheck.Report.load(f));
    assertNull(SelfCheck.Report.load(new File(k.base, "没有")));
  }
}
