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
import java.util.ArrayList;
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
  private File disk;

  private final class Fake implements SelfCheck.Host {
    Object ses = "boot1";
    final GuestShell sh = k.sh();
    String gfx = "3.0 秒：……：rcFBPost 42 次，平均 16.9 ms，最长 30.0 ms，分档 0/1", noRotate, rotateWhy;
    boolean backOk = true, net = true, tone = true;
    VmSound.Stats snd = new VmSound.Stats();
    final List<String> did = new ArrayList<>();
    int cancelAt = -1;
    IOException clipErr;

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
      snd.peak = 6000;
    }

    @Override public VmSound.Stats sound() { return snd; }
    @Override public String cannotRotate() { return noRotate; }

    @Override public String rotate(boolean land) throws IOException {
      did.add(land ? "land" : "port");
      if (land && rotateWhy != null) return rotateWhy;
      k.put("rot", land ? "90" : "0");
      return null;
    }

    @Override public boolean net() { return net; }
    @Override public File disk() { return disk; }
    @Override public long now() { return System.currentTimeMillis(); }

    @Override public void step(int done, int all, String what) throws IOException {
      if (done >= 0 && done == cancelAt) throw new GuestShell.Cancelled();
    }
  }

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    disk = new File(k.base, "vm");
    disk.mkdirs();
    k.fake("sleep", "exec " + (new File("/bin/sleep").exists() ? "/bin/sleep" : "/usr/bin/sleep") + " 0.05");  // 脚本里等动画的时间在这里不用真等
    k.fake("id", "echo 0");
    k.fake("getprop", "case $1 in '') cat " + k.base + "/props 2>/dev/null;; *release) echo 14;; *boot_completed) echo 1;; *sdk) echo 34;; *abilist) echo arm64-v8a;; esac");
    k.fake("pidof", "[ \"$1\" = \"$(cat " + k.base + "/gone 2>/dev/null)\" ] && exit 1; echo 1");
    k.fake("df", "echo 'Filesystem 1K-blocks Used Available Use% Mounted'; echo '/dev/block/dm-3 9000000 1000000 8000000 12% /data'");
    // 真的 getevent 等到有按键才退出；这里等 pressBack 写下 key 文件
    k.fake("getevent", "echo 'add device 1: /dev/input/event0'; while [ ! -f " + k.base + "/key ]; do sleep 0.05; done; cat " + k.base + "/key");
    k.fake("cmd", "echo \"cmd $*\" >>" + k.calls);
    k.fake("input", "echo \"input $*\" >>" + k.calls);
    k.fake("ping", "echo 'PING connectivitycheck.gstatic.cn (1.2.3.4) 56(84) bytes of data.'");
    k.fake("nc", "cat >/dev/null; printf 'HTTP/1.1 204 No Content\\r\\n\\r\\n'");
    k.fake("dumpsys", "case \"$1\" in power) echo '  mWakefulness=Awake';; connectivity) echo ' NetworkAgentInfo{ [ETHERNET] VALIDATED }';;\n"
        + "window) r=$(cat " + k.base + "/rot 2>/dev/null || echo 0); echo ' mDisplayRotation=undefined'; echo \" mDisplayRotation=ROTATION_$r mDisplayRotation=ROTATION_$r x\";; esac");
    k.fake("app_process", "[ -s \"$CLASSPATH\" ] && echo \"app_process $*\" >>" + k.calls);
    image(4, 6, true);
    k.fake("pm", "echo \"pm $*\" >>" + k.calls + "\ncase $1 in install-create) echo 'Success: created install session [12345]';; install-abandon) [ $2 = 12345 ];; list) echo package:a; echo package:b;; esac");
    h = new Fake();
    sc = check();
  }

  private SelfCheck check() {
    SelfCheck s = new SelfCheck(h);
    s.tmp = k.base.getPath();
    s.bootcp = "";
    s.toneWaitMs = 300;
    s.payload = 100_000;
    return s;
  }

  @After public void tearDown() {
    k.close();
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

  @Test public void everythingPassesAndNothingIsLeftBehind() throws Exception {
    SelfCheck.Report r = sc.run("127");
    for (SelfCheck.Item i : r.items) assertEquals(i.id + "：" + i.detail, best(i), i.state);
    assertEquals(12, r.items.size());
    assertEquals("通过 11 项，留意 1 项", r.summary());
    assertTrue(item(r, "keys").detail, item(r, "keys").detail.contains("42 帧"));
    assertTrue(item(r, "install").detail, item(r, "install").detail.contains("2 个应用"));
    assertTrue(k.calls(), k.calls().contains("pm install-abandon 12345"));
    assertEquals("Download 里不留文件", "", k.guest("ls -A '" + GuestFiles.downloadDir() + "'"));
    assertEquals(0, disk.list().length);
    assertFalse(new File(k.base, "vmcheck.jar").exists());
    assertEquals(java.util.Arrays.asList("back", "land", "port"), h.did);
  }

  @Test public void systemTroubleIsNamed() throws Exception {
    k.put("props", "[init.svc.logd]: [running]\n[init.svc.vendor.audio-hal]: [restarting]\n");
    only(sc.run("127"), "system", SelfCheck.WARN, "vendor.audio-hal");
    k.put("gone", "surfaceflinger");
    only(check().run("127"), "system", SelfCheck.FAIL, "surfaceflinger");
  }

  @Test public void blackScreenFailsButASleepingOneOnlyWarns() throws Exception {
    image(4, 6, false);
    only(sc.run("127"), "screen", SelfCheck.FAIL, "黑屏");
    k.fake("dumpsys", "case \"$1\" in power) echo mWakefulness=Asleep;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mDisplayRotation=ROTATION_$(cat " + k.base + "/rot);; esac");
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
    h.snd = null;
    only(check().run("127"), "sound", SelfCheck.SKIP, "没有声卡");
  }

  @Test public void networkTellsDnsFromConnection() throws Exception {
    k.fake("nc", "exit 1");
    only(sc.run("127"), "net", SelfCheck.FAIL, "连不上外网");
    k.fake("ping", "echo 'ping: unknown host' >&2; exit 1");
    only(check().run("127"), "net", SelfCheck.FAIL, "域名解析不了");
    h.net = false;
    only(check().run("127"), "net", SelfCheck.SKIP, "没开网络");
  }

  @Test public void rotationIsAlwaysUndone() throws Exception {
    h.rotateWhy = "这个系统不认转屏命令";
    only(sc.run("127"), "rotate", SelfCheck.FAIL, "不认转屏命令");
    assertEquals("port", h.did.get(h.did.size() - 1));
    h.rotateWhy = null;
    k.fake("dumpsys", "case \"$1\" in power) echo mWakefulness=Awake;; connectivity) echo 'NetworkAgentInfo{ VALIDATED';; window) echo mDisplayRotation=ROTATION_0;; esac");
    only(check().run("127"), "rotate", SelfCheck.FAIL, "方向却不对");
    h.noRotate = "正在录屏";
    h.did.clear();
    only(check().run("127"), "rotate", SelfCheck.SKIP, "正在录屏");
    assertEquals(java.util.Arrays.asList("back"), h.did);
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
    h.clipErr = new IOException("助手没有回应") {
      @Override public String getMessage() {
        h.ses = "boot2";  // 做到剪贴板时虚拟机重启了
        return "助手没有回应";
      }
    };
    r = check().run("127");
    assertEquals(SelfCheck.FAIL, item(r, "clip").state);
    assertEquals(SelfCheck.OK, item(r, "screen").state);
    assertTrue(item(r, "files").detail, item(r, "files").detail.contains("中途停了"));
  }

  @Test public void cancelStopsAtOnce() throws Exception {
    h.cancelAt = 3;
    try {
      sc.run("127");
      fail();
    } catch (GuestShell.Cancelled e) {
      assertTrue(h.did.isEmpty());
    }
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
