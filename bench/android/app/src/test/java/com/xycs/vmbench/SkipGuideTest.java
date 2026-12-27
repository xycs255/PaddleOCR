package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 跳过开机引导：脚本在本机 sh 里真跑，pm、settings、cmd、am 是假的（照安卓的输出格式），改了什么都落在文件里 */
public class SkipGuideTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private static final String LANG = "com.meizu.setup/.activity.SetupLanguageActivity", DESK = "com.meizu.flyme.launcher/.Launcher";
  private static final String LANG_FULL = "com.meizu.setup/com.meizu.setup.activity.SetupLanguageActivity";
  private File base, bin;

  @Before public void setUp() throws Exception {
    base = tmp.getRoot();
    bin = tmp.newFolder("bin");
    // homes：优先级 组件；wizards：同样；off：停用的组件，一行一个，全名
    fake("cmd", "l=homes; case \"$*\" in *SETUP_WIZARD*) l=wizards;; esac\n"
        + "all() { sort -rn " + base + "/$l 2>/dev/null | while read -r p c; do k=${c%%/*}; n=${c#*/}; case $n in .*) f=$k/$k$n;; *) f=$c;; esac; grep -qxF \"$f\" " + base + "/off 2>/dev/null || echo \"$p $c\"; done; }\n"
        + "case \"$2\" in resolve-activity) all | head -n 1 | { read -r p c && printf 'priority=%s preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\\n%s\\n' \"$p\" \"$c\" || echo 'No activity found'; };;\n"
        + "query-activities) all | while read -r p c; do printf '  Activity #0:\\n    priority=%s preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\\n    %s\\n' \"$p\" \"$c\"; done;; esac");
    fake("settings", "echo \"$*\" >>" + base + "/settings.log; v=$1; shift; [ \"$1\" = --user ] && shift 2\ncase $v in get) cat " + base + "/s.$1.$2 2>/dev/null || echo null;;\n"
        + "put) [ -f " + base + "/readonly ] || echo \"$3\" >" + base + "/s.$1.$2;; delete) rm -f " + base + "/s.$1.$2;; esac");
    fake("pm", "echo \"$*\" >>" + base + "/pm.log; c=$4; [ -f " + base + "/nopm ] && { echo 'Error: java.lang.SecurityException'; exit 255; }\n"
        + "case $1 in disable) echo \"$c\" >>" + base + "/off; echo \"Component {$c} new state: disabled\";;\n"
        + "*) grep -vxF \"$c\" " + base + "/off >" + base + "/off2; mv " + base + "/off2 " + base + "/off; echo \"Component {$c} new state: default\";; esac");
    fake("am", "[ \"$1\" = get-current-user ] && { echo 0; exit; }; echo \"$*\" >>" + base + "/am.log");
    fake("getprop", "cat " + base + "/frp 2>/dev/null");
    fake("dumpsys", "cat " + base + "/top 2>/dev/null");
    // 魅族 22 的 Flyme 在 v171 日志里的样子
    put("homes", "2 " + LANG + "\n0 " + DESK + "\n-1000 com.android.settings/.FallbackHome\n");
    put("s.global.device_provisioned", "0\n");
    top("com.meizu.setup/.activity.SetupFingerprintActivity");
  }

  private void fake(String name, String body) throws Exception {
    File f = new File(bin, name);
    Files.write(f.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
  }

  private void put(String name, String text) throws Exception {
    Files.write(new File(base, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
  }

  private String file(String name) throws Exception {
    File f = new File(base, name);
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
  }

  private void top(String comp) throws Exception {
    put("top", "Display #0\n    topResumedActivity=ActivityRecord{5d3a u0 " + comp + " t12}\n  ResumedActivity: ActivityRecord{5d3a u0 x.y/.Z t12}\n");
  }

  private int rc;

  /** 在「虚拟机里」跑：只把记录的位置换掉，别的一个字不动 */
  private String sh(String script) throws Exception {
    File f = new File(base, "go.sh");
    Files.write(f.toPath(), script.replace(SkipGuide.record, base + "/record").getBytes(StandardCharsets.ISO_8859_1));
    ProcessBuilder b = new ProcessBuilder("sh", f.getPath()).redirectErrorStream(true);
    b.environment().put("PATH", bin + ":" + (GuestKit.TOOLS != null ? GuestKit.TOOLS + ":" : "") + System.getenv("PATH"));
    if (GuestKit.TOOLS != null) b.command(GuestKit.TOOLS + "/sh", f.getPath());
    Process p = b.start();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] x = new byte[4096];
    for (int n; (n = p.getInputStream().read(x)) > 0; ) o.write(x, 0, n);
    rc = p.waitFor();
    return new String(o.toByteArray(), StandardCharsets.UTF_8);
  }

  private SkipGuide.State look() throws Exception {
    SkipGuide.State s = SkipGuide.read(sh(SkipGuide.look()));
    assertEquals(0, rc);
    return s;
  }

  private String no() throws Exception {
    SkipGuide.Plan p = SkipGuide.plan(look());
    assertTrue(p.why != null && p.off.isEmpty() && !p.back);
    return p.why;
  }

  @Test public void theGuideIsSkippedAndCanComeBack() throws Exception {
    SkipGuide.State s = look();
    SkipGuide.Plan p = SkipGuide.plan(s);
    assertNull(p.why);
    assertEquals("com.meizu.setup", p.guide);
    assertEquals("com.meizu.flyme.launcher", p.desk);
    assertEquals(Arrays.asList(LANG_FULL), p.off);
    String say = SkipGuide.say(p);
    assertTrue(say, say.contains("com.meizu.setup") && say.contains("com.meizu.flyme.launcher") && say.contains("也不绕过恢复出厂保护和账号锁") && say.contains("放回去"));

    assertEquals("", sh(SkipGuide.skip(s, p)));
    assertEquals(0, rc);
    assertEquals("1\n", file("s.global.device_provisioned"));
    assertEquals("1\n", file("s.secure.user_setup_complete"));
    assertEquals("只停占着桌面位置的那个界面", "disable --user 0 " + LANG_FULL + "\n", file("pm.log"));
    assertEquals("force-stop --user 0 com.meizu.setup\nstart --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME\n", file("am.log"));
    assertEquals("v 1\nd 0\ns null\nc " + LANG_FULL + "\n", file("record"));

    s = look();
    assertEquals("com.meizu.flyme.launcher/com.meizu.flyme.launcher.Launcher", s.now);
    p = SkipGuide.plan(s);
    assertTrue(p.back && p.why == null);
    assertEquals("", sh(SkipGuide.back(s)));
    assertEquals(0, rc);
    assertEquals("0\n", file("s.global.device_provisioned"));
    assertEquals("原来没有的，删掉", "", file("s.secure.user_setup_complete"));
    assertEquals("", file("off") + file("record"));
    assertEquals("com.meizu.setup", SkipGuide.plan(look()).guide);
  }

  /** 引导自己又回来了：能再跳一次，原来的值照第一次记的，不会把 1 当成原值 */
  @Test public void skippingTwiceKeepsTheFirstRecord() throws Exception {
    SkipGuide.State s = look();
    sh(SkipGuide.skip(s, SkipGuide.plan(s)));
    put("off", "");
    s = look();
    SkipGuide.Plan p = SkipGuide.plan(s);
    assertTrue(p.why == null && !p.back && p.off.equals(Arrays.asList(LANG_FULL)));
    sh(SkipGuide.skip(s, p));
    assertEquals("v 1\nd 0\ns null\nc " + LANG_FULL + "\n", file("record"));
  }

  @Test public void withoutAnotherDesktopNothingIsDone() throws Exception {
    put("homes", "2 " + LANG + "\n-1000 com.android.settings/.FallbackHome\n");
    assertTrue(no(), no().contains("没有找到别的能当桌面的"));
    // 另一个也是引导，不算桌面
    put("homes", "2 " + LANG + "\n0 com.google.android.setupwizard/.SetupWizardActivity\n");
    assertTrue(no(), no().contains("没有找到别的能当桌面的"));
  }

  @Test public void factoryResetProtectionIsNotBypassed() throws Exception {
    put("s.secure.secure_frp_mode", "1\n");
    assertTrue(no(), no().contains("恢复出厂保护") && no().contains("不绕过"));
    new File(base, "s.secure.secure_frp_mode").delete();
    put("s.global.secure_frp_mode", "1\n");
    assertTrue(no(), no().contains("恢复出厂保护"));
    new File(base, "s.global.secure_frp_mode").delete();

    // 那块分区里有东西、还没设置完：不管有没有打开保护都不做
    File block = new File(base, "frp.img");
    put("frp", block.getPath() + "\n");
    byte[] b = new byte[64];
    Files.write(block.toPath(), b);
    assertNull("从来没写过", SkipGuide.plan(look()).why);
    b[32] = 0x19;
    b[33] = (byte) 0x90;
    b[34] = 0x18;
    b[35] = 0x73;
    Files.write(block.toPath(), b);
    assertNull("写过，是空的", SkipGuide.plan(look()).why);
    b[39] = 40;
    Files.write(block.toPath(), b);
    assertTrue(no(), no().contains("恢复出厂保护"));
    Files.write(block.toPath(), new byte[10]);
    assertTrue("读不全的按有算", no().contains("恢复出厂保护"));
    block.delete();
    assertNull("没有这块分区", SkipGuide.plan(look()).why);
  }

  @Test public void accountLockPagesAreNotBypassed() throws Exception {
    for (String t : new String[] {"com.google.android.gms/.auth.frp.FrpActivity", "com.maker.setup/.ActivationLockActivity", "com.maker.account/.AccountLockActivity",
        "com.maker.setup/.VerifyAccountActivity", "com.maker.finddevice/.DeviceLockedActivity"}) {
      top(t);
      assertTrue(t, no().contains("像是在要原来的账号"));
    }
    for (String t : new String[] {"com.meizu.account/.login.activity.AccountIntroduceActivity", "com.android.settings/.password.SetupChooseLockPassword", "com.meizu.setup/.activity.SetupNetworkActivity"}) {
      top(t);
      assertNull(t, SkipGuide.plan(look()).why);
    }
  }

  /** 要原来账号的那页压在后面（从它点开了联网页）也不做；灭了屏、问不到最上面是哪个也不做，不叫人换一页再试 */
  @Test public void lockPagesBehindAndADarkScreen() throws Exception {
    String net = "ActivityRecord{1a u0 com.meizu.setup/.activity.SetupNetworkActivity t9}", lock = "ActivityRecord{2b u0 com.maker.setup/.ActivationLockActivity t9}";
    put("top", "  * Task{7 #9 type=home}\n    topResumedActivity=" + net + "\n    * Hist  #1: " + net + "\n    * Hist  #0: " + lock + "\n      Intent { cmp=x.y/.Z }\n");
    assertEquals(new java.util.LinkedHashSet<>(Arrays.asList("com.maker.setup/com.maker.setup.ActivationLockActivity", "com.meizu.setup/com.meizu.setup.activity.SetupNetworkActivity")), look().pages);
    assertTrue(no(), no().contains("（ActivationLockActivity）像是在要原来的账号") && !no().contains("再试"));
    put("top", "    * Hist  #0: " + lock + "\n");
    assertTrue("灭了屏也认得出后面那页", no().contains("像是在要原来的账号"));
    for (String t : new String[] {"", "  ResumedActivity: null\n    * Hist  #0: " + net + "\n", "    * Hist  #0: " + net + "\n"}) {
      put("top", t);
      assertEquals("", look().top);
      assertTrue(t, no().contains("没看到虚拟机屏幕上是哪一页"));
    }
    put("top", "  ResumedActivity: " + net + "\n    * Hist  #0: " + net + "\n");
    assertNull(SkipGuide.plan(look()).why);
  }

  /** 引擎到桌面后只问一小份：不带慢的，认引导够用 */
  @Test public void theShortQuestion() throws Exception {
    assertFalse(SkipGuide.who(), SkipGuide.who().contains("dumpsys") || SkipGuide.who().contains("dd ") || SkipGuide.who().contains("frp"));
    SkipGuide.State s = SkipGuide.read(sh(SkipGuide.who()));
    assertEquals("[com.meizu.setup][com.meizu.flyme.launcher]", "" + SkipGuide.guides(s) + SkipGuide.desks(s));
  }

  /** 停不掉、停了以后没有桌面、记不上：都放回原样，不留记录 */
  @Test public void failuresArePutBack() throws Exception {
    SkipGuide.State s = look();
    SkipGuide.Plan p = SkipGuide.plan(s);
    put("nopm", "");
    assertTrue(sh(SkipGuide.skip(s, p)).startsWith("停不掉引导的界面"));
    assertEquals(4, rc);
    new File(base, "nopm").delete();
    new File(base, "record").delete();

    put("homes", "2 " + LANG + "\n-1000 com.android.settings/.FallbackHome\n");  // 问完以后桌面没了
    assertEquals("停了引导以后没有桌面，已经放回原样\n", sh(SkipGuide.skip(s, p)));
    assertEquals(5, rc);
    assertEquals("", file("off") + file("record") + file("am.log"));
    assertEquals("0\n", file("s.global.device_provisioned"));

    setUpHomes();
    put("readonly", "");
    assertEquals("系统没记上「设置过了」，已经放回原样\n", sh(SkipGuide.skip(s, p)));
    assertEquals(6, rc);
    assertEquals("", file("off") + file("record") + file("am.log"));
  }

  private void setUpHomes() throws Exception {
    put("homes", "2 " + LANG + "\n0 " + DESK + "\n");
  }

  @Test public void nothingToSkip() throws Exception {
    put("homes", "0 " + DESK + "\n");
    put("s.global.device_provisioned", "1\n");
    put("s.secure.user_setup_complete", "1\n");
    assertTrue(no(), no().contains("不在开机引导里"));
    // 设置过了、厂商的桌面优先级又高：不能当成引导
    put("homes", "5 com.maker.desk/.Main\n0 " + DESK + "\n");
    assertTrue(no(), no().contains("不在开机引导里"));
    put("s.global.device_provisioned", "0\n");
    put("homes", "5 com.maker.launcher/.Main\n0 com.android.launcher3/.Launcher\n");
    SkipGuide.Plan p = SkipGuide.plan(look());
    assertTrue("只差没记上", p.why == null && p.off.isEmpty() && p.guide.isEmpty() && SkipGuide.say(p).contains("只差系统没记上"));
  }

  /** 原版、GSI 的引导：系统说它是 SETUP_WIZARD，或者还没设置完时优先级更高 */
  @Test public void otherSystems() throws Exception {
    put("homes", "1 com.maker.first/.Hello\n0 com.android.launcher3/.uioverrides.QuickstepLauncher\n");
    assertEquals("com.maker.first", SkipGuide.plan(look()).guide);
    put("homes", "0 com.maker.first/.Hello\n0 com.android.launcher3/.uioverrides.QuickstepLauncher\n");
    assertEquals("", SkipGuide.plan(look()).guide);
    put("wizards", "0 com.maker.first/.Hello\n");
    assertEquals("com.maker.first", SkipGuide.plan(look()).guide);
    for (String n : new String[] {"com.google.android.setupwizard", "com.coloros.bootreg", "com.android.provision", "com.sec.android.app.SecSetupWizard", "com.huawei.hwstartupguide", "com.meizu.setup"})
      assertTrue(n, com.xycs.vmbench.rom.RomTrial.guideName(n));
    for (String n : new String[] {"com.android.settings", "com.android.launcher3", "com.meizu.flyme.launcher", "com.miui.home"}) assertFalse(n, com.xycs.vmbench.rom.RomTrial.guideName(n));
  }

  /** 没问全、虚拟机说的话不像组件名：不做，也不写进脚本 */
  @Test public void oddAnswers() {
    assertTrue(SkipGuide.plan(SkipGuide.read("")).why.contains("没问全"));
    SkipGuide.State s = SkipGuide.read("gU 0;reboot\ngD 0\ngS 0\ngN a.b/.C\ngH priority=2 x\ngH a.b/.C'; reboot '\ngH priority=0 x\ngH com.x.desk/.D$E\ngR v 1\ngR d 9\ngR c x;y/z\n");
    assertTrue(s.user == 0 && s.homes.size() == 1 && s.off.isEmpty() && s.oldDevice.equals("0"));
    assertEquals("com.x.desk/com.x.desk.D$E", s.homes.get(0).name);
  }
}
