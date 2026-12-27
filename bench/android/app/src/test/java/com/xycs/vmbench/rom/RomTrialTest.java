package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.rom.RomAdapt.Act;
import com.xycs.vmbench.rom.RomAdapt.Item;
import com.xycs.vmbench.rom.RomAdapt.Run;
import com.xycs.vmbench.rom.RomAdapt.State;
import com.xycs.vmbench.rom.RomTrial.Boot;
import com.xycs.vmbench.rom.RomTrial.Crash;
import com.xycs.vmbench.rom.RomTrial.Do;
import com.xycs.vmbench.rom.RomTrial.Known;
import com.xycs.vmbench.rom.RomTrial.Phone;
import com.xycs.vmbench.rom.RomTrial.Step;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 自己试的规矩：什么时候停哪一个、比较、次数和时间的上限、谁都不许动；还有 adapt.json 存什么、读回来认什么 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RomTrialTest {
  private static final String A = "com.oplus.gesture com.oplus.gesture.Svc", B = "com.oplus.battery com.oplus.battery.Svc", C = "com.oplus.cosa com.oplus.cosa.Svc", D = "com.oplus.olc com.oplus.olc.Svc";
  private final Known k = new Known();
  private RomAdapt a = RomAdapt.of(null, "rom1", 163);
  private RomTrial t;

  private RomTrial begin() {
    return t = new RomTrial(a, k);
  }

  private static Crash crash(String comp, int n, String machine) {
    String[] w = comp.split(" ");
    Crash c = new Crash(w[0], w[0], w[1], "坏了", "坏了", false, machine);
    c.n = n;
    return c;
  }

  /** stage 到哪、到没到桌面；每个组件崩两次。日志收到了，到了桌面的看满了时间 */
  private static Boot boot(int stage, boolean desk, String... comps) {
    Boot b = new Boot();
    b.stage = stage;
    b.desk = desk;
    b.runs = 1;
    b.watched = desk ? RomTrial.LAST_MS : 0;
    b.at = "第 " + stage + " 步";
    for (String c : comps) b.crashes.add(crash(c, 2, null));
    return b;
  }

  private static List<String> stops(List<Item> l) {
    return RomAdapt.names(l, Act.STOP, Collections.emptyList());
  }

  private Item item(String comp) {
    for (Item i : a.all()) if (i.act.name.equals(comp)) return i;
    return null;
  }

  // ---- 一轮怎么走 ----

  /** 没开到桌面、有一个反复崩：停掉它，开到了桌面，看五分钟没事，留下 */
  @Test public void stopsTheOneThatCrashesAndKeepsIt() {
    begin();
    assertTrue(stops(t.boot()).isEmpty());
    Step s = t.judge(boot(5, false, A));
    assertEquals(Do.AGAIN, s.go);
    assertEquals("这次先不启动「Svc」（com.oplus.gesture）", s.text);
    assertTrue("正在试的不算能用的", a.on().isEmpty());
    assertEquals(Arrays.asList(A), stops(t.boot()));
    assertEquals(Do.WATCH, t.judge(boot(9, true)).go);
    s = t.settle(boot(9, true));
    assertEquals(s.text, Do.END, s.go);
    assertEquals(Run.GOOD, a.run);
    assertTrue(a.mine);
    t.handOver();
    assertFalse("留着给用户用了，从这时起 /data 是他的", a.mine);
    assertEquals(State.ON, item(A).state);
    assertEquals("暂时有效，只看到一次", item(A).effect());
    assertEquals(2, a.tries);
    assertTrue(a.line(), a.line().startsWith("自己试：算数 2 次，一共开了 2 次，") && a.line().contains("停 com.oplus.gesture/Svc（暂时有效"));
  }

  /** 没有症状可治：只开一次就停下说清楚，不乱试 */
  @Test public void nothingToTryMeansOneBoot() {
    begin();
    t.boot();
    Step s = t.judge(boot(5, false));
    assertEquals(Do.END, s.go);
    assertEquals(Run.FAILED, a.run);
    assertTrue(s.text, s.text.startsWith("没开到桌面，停在「第 5 步」。没有看到 App 能自己改的"));
    assertTrue("没成的那台还是我们建的，以后可以重来", a.mine);
  }

  /** 变差了就撤，症状没变也撤；撤过的这一轮不再试 */
  @Test public void worseOrUselessIsWithdrawn() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    Step s = t.judge(boot(3, false));
    assertEquals(Do.END, s.go);
    assertEquals(State.NO, item(A).state);
    assertTrue(item(A).effect(), item(A).effect().contains("变差了（停得更早了"));

    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    assertEquals(Do.END, t.judge(boot(5, false, A)).go);
    assertEquals("撤掉了：停了以后还是一样", item(A).effect());
  }

  /** 一起试三个变差了：拆开一个一个试，次数还是只有三次 */
  @Test public void aBadGroupIsSplit() {
    begin();
    t.boot();
    assertEquals(Do.AGAIN, t.judge(boot(5, false, A, B, C, D)).go);
    assertEquals("一次最多三样", Arrays.asList(A, B, C), stops(t.boot()));
    assertEquals(Do.AGAIN, t.judge(boot(3, false)).go);
    assertEquals(Arrays.asList(A), stops(t.boot()));
    assertEquals(Do.END, t.judge(boot(6, false)).go);
    assertEquals(3, a.tries);
    assertEquals(State.ON, item(A).state);
    assertEquals(State.HINT, item(B).state);
  }

  /** 只崩过一次的不算；连着两次开机都崩才停。同一次开机不能自己和自己凑成两次 */
  @Test public void onceIsNotEnough() {
    begin();
    t.boot();
    Boot b = boot(9, true);
    b.crashes.add(crash(B, 1, null));
    assertEquals(Do.WATCH, t.judge(b).go);
    assertEquals("看满五分钟，还是这一次崩溃", Do.END, t.settle(b).go);
    assertTrue(a.all().isEmpty());

    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    b = boot(9, true, A);
    b.crashes.add(crash(B, 1, null));
    t.judge(b);
    assertEquals(Arrays.asList(A), stops(t.boot()));
    b = boot(9, true);
    b.crashes.add(crash(B, 1, null));
    assertEquals(Do.AGAIN, t.judge(b).go);
    assertEquals("第二次开机后才轮到它", Arrays.asList(A, B), stops(t.boot()));
  }

  /** 算数的三次用完：不再开，剩下的留成建议 */
  @Test public void neverMoreThanThree() {
    begin();
    int boots = 0;
    String[][] l = {{A}, {B}, {C}, {D}};
    Step s = null;
    for (int i = 0; i < 10; i++) {
      t.boot();
      boots++;
      s = t.judge(boot(5, false, l[Math.min(i, 3)]));
      if (s.go != Do.AGAIN) break;
    }
    assertEquals(3, boots);
    assertEquals(Do.END, s.go);
    assertEquals(State.HINT, item(C).state);
    assertEquals(Run.FAILED, a.run);
    assertTrue("还有一处没试，不能说都试过了：" + s.text, s.text.contains("。次数用完了，还有 1 处没试，在「App 自己改的地方」") && !s.text.contains("都试过了"));
  }

  /** 到过桌面以后停下的（用户停的、太热、在后台太久）：没有试完，还可以重新来 */
  @Test public void stoppedAfterTheDesktop() {
    begin();
    t.boot();
    assertEquals(Do.AGAIN, t.judge(boot(9, true, A)).go);
    t.boot();
    Step s = t.stop("手机太热了");
    assertEquals("手机太热了，没有试完。到过桌面", s.text);
    assertEquals(Run.PAUSED, a.run);
    assertTrue(a.mine);
    assertEquals(State.HINT, item(A).state);
  }

  /** 时间到了，才到桌面一会儿：不能说看够了，正在试的也不算有效 */
  @Test public void notEnoughTimeToSay() {
    begin();
    t.boot();
    t.judge(boot(9, true, A));
    t.boot();
    t.spent(RomTrial.TOTAL_MS);
    Boot b = boot(9, true);
    b.watched = 5000;
    assertEquals(Do.WATCH, t.judge(b).go);
    assertEquals(State.HINT, item(A).state);
    assertEquals("没看够时间，看不出有没有用", item(A).effect());
    b.watched = 10_000;
    Step s = t.settle(b);
    assertEquals(Run.USABLE, a.run);
    assertEquals("能开到桌面，只看了不到 1 分钟，时间到了，还没看到大问题", s.text);

    // 看了两分钟以上、不到五分钟
    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    t.judge(boot(9, true, A));
    t.boot();
    b = boot(9, true);
    b.watched = 200_000;
    t.judge(b);
    assertEquals("暂时有效，只看到一次", item(A).effect());
    assertEquals("能开到桌面，只看了 3 分钟，时间到了，还没看到大问题", t.settle(b).text);

    // 不带它到不了桌面的：留着，不然关机再开就又到不了，但不说有效
    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    b = boot(9, true);
    b.watched = 5000;
    t.judge(b);
    assertEquals(State.ON, item(A).state);
    assertEquals("带着它走得更远了，没看够时间，还不能算有效", item(A).effect());
  }

  /** 日志没收到：一处崩溃也看不到，不能当成好了；也不能拿它和看得到的比 */
  @Test public void noLogIsNotGoodNews() {
    begin();
    t.boot();
    Boot b = boot(9, true);
    b.runs = 0;
    assertEquals(Do.WATCH, t.judge(b).go);
    Step s = t.settle(b);
    assertEquals(Run.USABLE, a.run);
    assertEquals("能开到桌面，没收到系统日志，看不出有没有东西反复崩", s.text);

    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    t.judge(boot(9, true, A));
    t.boot();
    assertEquals(Do.WATCH, t.judge(b).go);
    assertEquals("没收到系统日志，看不出有没有用", item(A).effect());
    assertTrue(t.last().isEmpty() && a.boots.get(1).equals("到了桌面，没收到系统日志"));

    a = RomAdapt.of(null, "rom1", 163);
    a.put(Act.stop("com.oplus.gesture", "com.oplus.gesture.Svc"), State.ON, "x");
    a.seen.add("上次的");
    assertEquals(0, RomTrial.observe(a, b, k, true));
    assertEquals("平常开机也不加", 0, item(A).proof);
    assertEquals(1, a.seen.size());
    Boot z = boot(5, false);
    z.runs = 0;
    begin();
    t.boot();
    assertTrue(t.judge(z).text, t.over().text.contains("能自己改的都试过了"));
    a = RomAdapt.of(null, "rom1", 163);
    begin();
    t.boot();
    assertTrue(t.judge(z).text, t.over().text.contains("没收到系统日志，看不出 App 能改什么"));
  }

  /** 第一次没到桌面，不知道输入法是谁，试着停了；到了桌面问出来了：撤回来，说清楚要重开，也不说好了 */
  @Test public void theKeyboardIsFoundOutLater() {
    String ime = "com.oplus.words com.oplus.words.Svc";
    for (int late = 0; late < 2; late++) {
      a = RomAdapt.of(null, "rom1", 163);
      k.home.clear();
      begin();
      t.boot();
      t.judge(boot(5, false, ime, A));
      assertEquals(Arrays.asList(ime, A), stops(t.boot()));
      if (late == 0) k.home.add("com.oplus.words");
      assertEquals(Do.WATCH, t.judge(boot(9, true)).go);
      k.home.add("com.oplus.words");
      Step s = t.settle(boot(9, true));
      assertEquals(Arrays.asList(A), stops(a.on()));
      assertEquals("撤掉了：是桌面、输入法这类不能停的", item(ime).effect());
      assertEquals(Run.USABLE, a.run);
      assertTrue(s.text, s.text.startsWith("能用，还有 1 处问题：停过不该停的") && s.text.endsWith("。刚才改的撤掉了，关机再开一次生效"));
    }
    a.set("stop " + ime, true);
    k.home.clear();
    begin();
    t.boot();
    k.home.add("com.oplus.words");
    t.judge(boot(9, true));
    assertEquals("用户自己打开的听他的", State.ON, item(ime).state);
  }

  /** 不算数的也有上限：SELinux 退回、系统自己重启，怎么混着来都不会一直开下去 */
  @Test public void everyKindOfRebootTogetherIsBounded() {
    for (int mix = 0; mix < 81; mix++) {
      a = RomAdapt.of(null, "rom1", 163);
      begin();
      int boots = 0, m = mix;
      for (Step s = null; s == null || s.go == Do.AGAIN; m = m / 3 + mix) {
        t.boot();
        boots++;
        assertTrue("第 " + mix + " 种", boots <= RomTrial.STARTS);
        s = m % 3 == 0 ? t.redo("SELinux 严格没开成") : m % 3 == 1 ? t.broken() : t.judge(boot(5, false, boots % 2 == 0 ? A : B));
      }
      assertNotNull(t.over());
      assertTrue(a.trying().isEmpty() && a.run != Run.RUNNING);
    }
  }

  /** 被手机杀掉、严格模式没开成：正在试的原样再开一次，不算它不行。连着被杀两次就停 */
  @Test public void notTheRomsFault() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    assertEquals(Do.AGAIN, t.redo("SELinux 严格没开成，改用宽容").go);
    assertEquals(Arrays.asList(A), stops(t.boot()));
    assertEquals(Do.AGAIN, t.broken().go);
    assertEquals(Arrays.asList(A), stops(t.boot()));
    assertEquals(1, a.tries);
    Step s = t.broken();
    assertEquals(Do.END, s.go);
    assertTrue(s.text, s.text.contains("腾出内存"));
    assertEquals(Run.PAUSED, a.run);
    assertEquals("没试出结果，不是否决", State.HINT, item(A).state);
  }

  /** 用户停的：能用的留着，正在试的放下；还可以重新来一轮 */
  @Test public void theUserStopsIt() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    t.judge(boot(6, false, B));
    t.boot();
    t.stop("你停的");
    assertEquals(Arrays.asList(A), stops(a.on()));
    assertEquals(State.HINT, item(B).state);
    assertEquals(Do.END, t.judge(boot(9, true)).go);
    assertEquals(Run.PAUSED, a.run);
    assertTrue(a.mine);
    begin();
    assertEquals(Arrays.asList(A), stops(t.boot()));
  }

  /** 到桌面看了两分钟留下的，五分钟里系统又停了：撤掉，不敢说好 */
  @Test public void fiveMinutesLater() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    t.judge(boot(9, true));
    Boot b = boot(9, true);
    b.sysDied = 1;
    Step s = t.settle(b);
    assertEquals(Do.END, s.go);
    assertEquals(Run.USABLE, a.run);
    assertEquals(State.NO, item(A).state);
    assertTrue(s.text, s.text.startsWith("能用，还有 1 处问题：系统服务重来过 1 次"));
  }

  // ---- 比较先后 ----

  @Test public void theOrderOfComparing() {
    StringBuilder w = new StringBuilder();
    Boot x = boot(9, true), y = boot(9, true);
    assertEquals(0, RomTrial.compare(x, y, w));
    y.waits.put("activity", 9000L);
    assertTrue("新冒出来的长等待", RomTrial.compare(x, y, w) < 0);
    x.crashes.add(crash(A, 1, null));
    assertTrue("崩溃处数排在等待前面", RomTrial.compare(x, y, w) > 0);
    y.loops = 1;
    assertTrue(RomTrial.compare(x, y, w) < 0);
    x.sysDied = 1;
    assertTrue("系统服务重来排在反复退出前面", RomTrial.compare(x, y, w) > 0);
    y.desk = false;
    assertTrue("走到哪一步最要紧", RomTrial.compare(x, y, w) < 0);
    x = boot(9, true);
    y = boot(9, true);
    y.crashes.add(crash(A, 5, "建不出线程"));
    assertEquals("整机原因带出来的不算", 0, RomTrial.compare(x, y, w));
  }

  // ---- 谁都不许动 ----

  @Test public void theGuardedOnesAreNeverStopped() {
    k.home.add("com.x.desk");
    k.typed.add("media.settings.xml");
    k.plan = "vmrom 1\nfile /x/a.xml <config><component-override package=\"com.oplus.battery\"><component class=\"com.oplus.battery.Svc\" enabled=\"false\"/></component-override></config>\nend\n";
    begin();
    t.boot();
    Boot b = boot(5, false, "com.android.systemui com.android.systemui.X", "com.android.phone com.android.phone.X", "com.android.launcher com.android.launcher.X",
        "com.google.android.gms com.google.android.gms.X", "com.oplus.athena com.oplus.athena.X", "com.x.desk com.x.desk.X", "com.oplus.pay com.oplus.pay.X", "com.coloros.findmyphone com.coloros.findmyphone.X",
        "com.oplus.a com.oplus.a.KeyguardService", "com.oplus.account com.oplus.account.X", "com.sohu.inputmethod.sogou com.sohu.inputmethod.sogou.X", "com.oplus.securitypermission com.oplus.securitypermission.X", "com.android.server.telecom com.android.server.telecom.X", B);
    b.crashes.add(crash(C, 5, "建不出线程"));
    b.crashes.add(new Crash("com.oplus.blur", "", "", "eglMakeCurrent failed!", "x", false, null));
    b.aborts.add("MediaProfiles：x.cpp:1582 CHECK((fp = fopen(xml, \"r\"))) failed.");
    Step s = t.judge(b);
    assertEquals(s.text, Do.END, s.go);
    assertTrue(a.all().isEmpty());
    assertTrue("说清是我们的缺口", s.text.contains("这是虚拟机的缺口（建不出线程），不是你的包坏了"));
  }

  /** 指纹支付、证书、账号、金融、系统更新、输入法、设备管理：名字对得上就不动。厂商那两个真的反复崩的还能停 */
  @Test public void theProtectedNames() {
    for (String p : ("com.tencent.soter.soterserver org.ifaa.android.manager org.ifaa.aidl.manager com.android.keychain com.heytap.usercenter com.finshell.fin com.oplus.ota com.oplus.sau com.baidu.input_oppo "
        + "com.android.managedprovisioning com.oplus.trustservice com.x.tokenservice com.oplus.devicepolicy com.android.emergency com.oplus.romupdate").split(" ")) assertFalse(p, RomTrial.allowed(Act.stop(p, p + ".Svc")));
    for (String s : RomSlot.COMPONENTS_OFF) assertTrue(s, RomTrial.allowed(Act.stop(s.split(" ")[0], s.split(" ")[1])));
    assertTrue(RomTrial.allowed(Act.stop("org.codeaurora.ims", "org.codeaurora.ims.ImsService")));
  }

  /** 三个以上的包同一句：整机的原因 */
  @Test public void theSameWordsFromThreePackages() {
    Boot b = boot(5, false, A, B);
    b.fold();
    assertNull(b.crashes.get(0).machine);
    b.crashes.add(crash(C, 2, null));
    b.fold();
    for (Crash c : b.crashes) assertEquals("好几个应用同一句", c.machine);
    begin();
    t.boot();
    assertEquals(Do.END, t.judge(b).go);
  }

  /** 属性只有写死的那一个，用户自己写了的不碰 */
  @Test public void theOneProperty() {
    begin();
    t.boot();
    Boot b = boot(5, false);
    b.aborts.add("MediaProfiles：x.cpp:1582 CHECK((fp = fopen(xml, \"r\"))) failed.");
    assertEquals(Do.AGAIN, t.judge(b).go);
    List<Item> l = t.boot();
    assertEquals(Arrays.asList("media.settings.xml="), RomAdapt.names(l, Act.PROP, Collections.emptyList()));
    assertTrue("用户在附加内核参数里写了：听他的", RomAdapt.names(l, Act.PROP, Arrays.asList("media.settings.xml")).isEmpty());
    for (Act x : new Act[] {Act.prop("ro.boot.verifiedbootstate", "green"), Act.prop("ro.build.fingerprint", "x"), Act.prop("media.settings.xml", "/a"), Act.stop("com.android.systemui", "com.android.systemui.X"), Act.stop("a", "b"),
        Act.stop("com.a\"><x", "com.a.B")}) assertFalse(x.name, RomTrial.allowed(x));
  }

  // ---- 手机 ----

  @Test public void heatBatterySpaceAndBackground() {
    Phone p = new Phone();
    assertNull(RomTrial.cannotBegin(p));
    p.battery = 29;
    assertNotNull(RomTrial.cannotBegin(p));
    p.plugged = true;
    assertNull(RomTrial.cannotBegin(p));
    p.hot = 2;
    assertNotNull(RomTrial.cannotBegin(p));
    assertNull("开着的不为这个停", RomTrial.mustStop(p));
    begin();
    assertEquals(Do.WAIT, t.between(p, 0, 0).go);
    p.hot = 1;
    assertEquals(Do.AGAIN, t.between(p, 0, 0).go);
    p.front = false;
    assertEquals(Do.WAIT, t.between(p, 0, 0).go);
    assertEquals(Do.END, t.between(p, 0, RomTrial.AWAY_MS).go);
    p = new Phone();
    begin();
    p.hot = 2;
    assertEquals(Do.END, t.between(p, RomTrial.COOL_MS, 0).go);
    begin();
    p.hot = 3;
    assertEquals(Do.END, t.between(p, 0, 0).go);
    p = new Phone();
    p.free = (3L << 30) - 1;
    assertNotNull(RomTrial.cannotBegin(p));
    assertNull(RomTrial.mustStop(p));
    p.free = (1L << 30) - 1;
    assertNotNull(RomTrial.mustStop(p));
  }

  @Test public void fifteenMinutes() {
    begin();
    t.boot();
    t.spent(RomTrial.TOTAL_MS - RomTrial.ROOM_MS);
    assertEquals(Do.AGAIN, t.judge(boot(5, false, A)).go);
    t.boot();
    t.spent(1);
    Step s = t.judge(boot(6, false, B));
    assertEquals("剩下的不够再开一次", Do.END, s.go);
    assertEquals(State.ON, item(A).state);
    assertEquals(State.HINT, item(B).state);
  }

  // ---- 已经在用的那台 ----

  @Test public void aMachineInUseOnlyGetsHints() {
    k.asked = true;
    k.own.add("com.oplus.cosa");
    assertEquals(1, RomTrial.observe(a, boot(9, true, A, C), k, true));
    assertTrue("不自动打开", a.on().isEmpty());
    assertEquals(State.HINT, item(A).state);
    assertNull("用户自己装的", item(C));
    assertEquals("说过的不再说", 0, RomTrial.observe(a, boot(9, true, A), k, true));
    assertTrue(a.set("stop " + A, true));
    RomTrial.observe(a, boot(9, true), k, true);
    assertEquals("暂时有效，只看到一次", item(A).effect());
    RomTrial.observe(a, boot(9, true), k, true);
    assertEquals("有效，连着两次开机都没再出现", item(A).effect());
    assertTrue(a.set("stop " + A, false));
    RomTrial.observe(a, boot(9, true, A), k, true);
    assertEquals("用户关掉的不再打开", State.OFF, item(A).state);
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    assertEquals(State.OFF, item(A).state);
    assertTrue(stops(a.both()).isEmpty());
  }

  // ---- adapt.json ----

  private RomAdapt again(String rom, int app) {
    return RomAdapt.of(a.text(), rom, app);
  }

  /** 试到一半 App 没了：读回来只剩能用的，正在试的放下 */
  @Test public void killedHalfWay() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    t.judge(boot(6, false, B));
    a = again("rom1", 163);
    assertEquals(Arrays.asList(A), stops(a.on()));
    assertEquals(Arrays.asList(B), stops(a.trying()));
    assertTrue(a.interrupted());
    assertEquals(Run.PAUSED, a.run);
    assertTrue(a.trying().isEmpty() && a.mine && a.asked);
    assertFalse(a.interrupted());
    String s = a.text();
    assertEquals("存了再读一个字不差", s, again("rom1", 163).text());
    assertTrue(a.plain());
    assertFalse("平常开过了：不能再自动试", a.mine);
  }

  @Test public void badFilesAndOtherRoms() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    t.judge(boot(9, true));
    t.settle(boot(9, true));
    assertTrue("换了 ROM：从头来", again("rom2", 163).all().isEmpty());
    for (String s : new String[] {"", "{", "[]", a.text().substring(0, 200), "{\"format\":2,\"rom\":\"rom1\"}"}) assertTrue(RomAdapt.of(s, "rom1", 163).all().isEmpty());
    String evil = a.text().replace("com.oplus.gesture", "com.android.systemui");
    assertTrue("文件里写了保护名单里的也不照做", RomAdapt.of(evil, "rom1", 163).all().isEmpty());
    assertFalse(again("rom1", 163).stale());
  }

  /** App 更新以后头一次没开成：自动加的先不用，用户自己打开的不动 */
  @Test public void afterAnAppUpdate() {
    a.put(Act.stop("com.oplus.gesture", "com.oplus.gesture.Svc"), State.ON, "x");
    a.put(Act.stop("com.oplus.battery", "com.oplus.battery.Svc"), State.HINT, "x");
    a.set("stop " + B, true);
    a = again("rom1", 164);
    assertTrue(a.stale());
    assertNull("用户停的、手机杀的不算", a.booted(false, false));
    assertTrue(a.stale());
    assertNotNull(a.booted(false, true));
    assertEquals(Arrays.asList(B), stops(a.on()));
    assertFalse(again("rom1", 164).stale());
    a = again("rom1", 165);
    assertNull(a.booted(true, false));
    assertEquals(Arrays.asList(B), stops(a.on()));
  }

  /** 恢复快照、恢复出厂、复制：改动照旧，正在试的和「这是我们建的」不带 */
  @Test public void newDataKeepsWhatWorks() {
    begin();
    t.boot();
    t.judge(boot(5, false, A));
    t.boot();
    t.judge(boot(6, false, B));
    RomAdapt n = RomAdapt.of(RomAdapt.dataChanged(a.text()), "rom1", 163);
    assertEquals(Arrays.asList(A), stops(n.on()));
    assertTrue(n.trying().isEmpty() && !n.mine && n.seen.isEmpty());
    assertNull(RomAdapt.dataChanged("坏的"));
  }

  /** 放进备份的：能用的、用户关掉的。读回来还要过名单，别的 ROM 的不要；再长也装得下 */
  @Test public void whatGoesIntoABackup() {
    assertNull(RomAdapt.backup(a.text()));
    begin();
    t.boot();
    t.judge(boot(5, false, A, C));
    t.boot();
    t.judge(boot(6, false, B));
    a.set("stop " + C, false);
    a.fix("prop:x.y", false);
    String s = RomAdapt.backup(a.text());
    assertTrue(s, !s.contains("battery") && !s.contains("RUNNING"));
    RomAdapt b = RomAdapt.of(RomAdapt.restore(s, "rom1"), "rom1", 163);
    assertEquals(Arrays.asList(A), stops(b.on()));
    assertEquals(2, b.all().size());
    assertEquals(Collections.singleton("prop:x.y"), b.skipped());
    assertTrue(!b.mine && b.asked && b.run == Run.NONE && !b.stale());
    assertNull(RomAdapt.restore(s, "rom2"));
    assertNull(RomAdapt.restore("坏的", "rom1"));
    // 备份谁都能改
    b = RomAdapt.of(RomAdapt.restore(s.replace("com.oplus.gesture", "com.android.systemui").replace("\"mine\": false", "\"mine\": true").replace("\"NONE\"", "\"RUNNING\""), "rom1"), "rom1", 163);
    assertTrue(b.on().isEmpty() && !b.mine && b.run != Run.RUNNING);
    String big = new String(new char[300]).replace('\0', '长');
    a = RomAdapt.of(null, "rom1", 163);
    for (int i = 0; i < 64; i++) a.put(Act.stop("com.oplus.x" + i, "com.oplus.x" + i + ".S"), State.ON, big);
    s = RomAdapt.backup(a.text());
    assertTrue(s.length() <= RomAdapt.BACKUP_MAX);
    assertEquals(64, RomAdapt.of(s, "rom1", 163).on().size());
  }

  /** 不管多怪，摘要里只有一行 */
  @Test public void oneShortLine() {
    begin();
    for (int i = 0; i < 80; i++) if (a.free(Act.stop("com.oplus.x" + i, "com.oplus.x" + i + ".S"))) a.put(Act.stop("com.oplus.x" + i, "com.oplus.x" + i + ".S"), State.HINT, new String(new char[5000]).replace('\0', 'x'));
    assertEquals(64, a.all().size());
    assertTrue(a.line().length() <= 1200 && !a.line().contains("\n"));
    assertEquals(300, a.all().get(0).why.length());
    assertEquals(new ArrayList<>(), a.on());
  }

  // ---- 带进清单 ----

  @Test public void intoThePlan() {
    StringBuilder x = new StringBuilder("vmrom-facts 1\npart system 4096 ");
    for (int i = 0; i < 64; i++) x.append('a');
    RomSlot s = RomSlot.parse(x + "\nblank my_company\nend");
    List<String> none = Collections.emptyList();
    assertEquals("没有改动就一字不差", s.plan(true, false), s.plan(true, false, Collections.emptySet(), none, none));
    String p = s.plan(true, false, Collections.emptySet(), Arrays.asList(A, B, "坏 的", "a b\"/><x"), Arrays.asList("media.settings.xml=", "a b=c", "x=\n1"));
    String base = s.plan(true, false);
    assertEquals(base.substring(0, base.length() - 4) + "prop media.settings.xml=\n"
        + "file /mnt/vendor/my_company/etc/sysconfig/com.vm.adapt.xml <config><component-override package=\"com.oplus.gesture\"><component class=\"com.oplus.gesture.Svc\" enabled=\"false\"/></component-override>"
        + "<component-override package=\"com.oplus.battery\"><component class=\"com.oplus.battery.Svc\" enabled=\"false\"/></component-override></config>\nend\n", p);
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 2000; i++) many.add("com.oplus.x" + i + " com.oplus.x" + i + ".Service");
    assertEquals("放不下就都不带，不能让清单作废", base, s.plan(true, false, Collections.emptySet(), many, none));
    assertEquals(64, RomAdapt.key(s.text()).length());
  }

  /** 开发者选项：不带写死的停用名单。只少那一行，试的时候才看得出那几个「还没停」 */
  @Test public void withoutTheBuiltInStops() {
    StringBuilder sha = new StringBuilder();
    for (int i = 0; i < 64; i++) sha.append('a');
    RomSlot s = RomSlot.parse("vmrom-facts 1\npart system 1 " + sha + "\nblank my_company\nend");
    String all = s.plan(true, false), less = s.plan(true, false, Collections.singleton(RomSlot.NO_STOPS));
    StringBuilder cut = new StringBuilder();
    for (String l : all.split("\n")) if (!l.contains("com.vm.components.xml")) cut.append(l).append('\n');
    assertEquals(cut.toString(), less);
    String gesture = "com.oplus.gesture com.oplus.gesture.server.ScreenOffGestureService";
    k.plan = all;
    begin();
    t.boot();
    assertEquals("已经写死了，不再提", Do.END, t.judge(boot(5, false, gesture)).go);
    a = RomAdapt.of(null, "rom1", 163);
    k.plan = less;
    begin();
    t.boot();
    assertEquals(Do.AGAIN, t.judge(boot(5, false, gesture)).go);
    assertEquals(Arrays.asList(gesture), stops(t.boot()));
  }

  /** 给人看的几句：第几次、上次怎样、这次改什么；接着看的那几分钟还是同一次 */
  @Test public void whatThePageSays() {
    begin();
    t.boot();
    assertEquals("第 1 次，最多 3 次 · 已用 0 分钟", t.progress());
    assertEquals("", t.last());
    assertEquals("先原样开一次，看它自己怎么样", t.doing());
    t.judge(boot(5, false, A));
    t.boot();
    t.spent(4 * 60_000);
    assertEquals("第 2 次，最多 3 次 · 已用 4 分钟", t.progress());
    assertEquals("停在「第 5 步」", t.last());
    assertEquals("先不启动「Svc」（com.oplus.gesture）", t.doing());
    assertEquals("上次：停在「第 5 步」 → 这次先不启动「Svc」（com.oplus.gesture）", t.about());
    t.redo("系统自己要重启");
    t.boot();
    assertEquals("不算数的不加一", "第 2 次，最多 3 次 · 已用 4 分钟", t.progress());
    assertEquals(Do.WATCH, t.judge(boot(9, true)).go);
    assertEquals("还是这一次", "第 2 次，最多 3 次 · 已用 4 分钟", t.progress());
    assertEquals("", t.last());
    assertEquals("到桌面了，再看几分钟", t.doing());
    t.settle(boot(9, true));
    a = RomAdapt.of(a.text(), "rom1", 163);
    assertEquals("自己试（App 163）：PKX110\n算数 2 次，一共开机 3 次，用了 4 分钟\n第 1 次开机：停在「第 5 步」\n第 2 次开机：不算，系统自己要重启\n第 3 次开机：到了桌面，原来那处崩溃没再出现\n"
        + "不启动「Svc」（com.oplus.gesture）：暂时有效，只看到一次\n结果：能用了，到桌面以后看了 5 分钟没有大问题", a.report("PKX110"));
  }

  /** 没成的短报告不到一屏：每样都写满也不会没完没了 */
  @Test public void theReportStaysShort() {
    begin();
    for (int i = 0; i < 40; i++) a.put(Act.stop("com.oplus.p" + i, "com.oplus.p" + i + ".Svc"), State.HINT, "坏了");
    for (int i = 0; i < RomTrial.STARTS && t.over() == null; i++) {
      t.boot();
      t.redo("系统自己要重启");
    }
    String r = a.report("PKX110");
    assertTrue(r, r.split("\n").length <= 2 + RomTrial.STARTS + 10 + 1 && r.contains("…一共 40 处"));
  }

  /** 开机前就定好的那种，用户关掉的要记住；别的样子的编号不认 */
  @Test public void theBuiltInOnesCanBeTurnedOff() {
    a.fix("prop:x.y", false);
    RomAdapt b = RomAdapt.of(a.text().replace("prop:x.y", "prop:x.y\", \"component:*"), "rom1", 163);
    assertEquals(Collections.singleton("prop:x.y"), b.skipped());
    b.fix("prop:x.y", true);
    assertTrue(RomAdapt.of(b.text(), "rom1", 163).skipped().isEmpty());
  }

  /** 开机引导自己崩：不停它的组件；最后说在哪跳过 */
  @Test public void aCrashingGuideIsNotAReasonToChangeTheSystem() {
    k.guide.add("com.meizu.setup");
    Boot b = boot(8, true, "com.meizu.setup com.meizu.setup.GuideService");
    begin().boot();
    assertEquals(Do.WATCH, t.judge(b).go);
    assertTrue(a.all().isEmpty());
    assertTrue(b.crashes.get(0).guide && b.spots() == 1);
    Step s = t.settle(boot(8, true, "com.meizu.setup com.meizu.setup.GuideService"));
    assertEquals(Do.END, s.go);
    assertTrue(s.text, s.text.contains("开机引导 com.meizu.setup 崩了 2 次，卡在引导里") && s.text.contains(RomTrial.SKIP_AT));
  }

  /** 带着改动开，引导才开始崩：照样算变差（可能就是停错了东西） */
  @Test public void aNewGuideCrashCounts() {
    Boot b = boot(8, true, "com.coloros.bootreg com.coloros.bootreg.X");
    b.crashes.get(0).guide = true;
    StringBuilder why = new StringBuilder();
    assertTrue(RomTrial.compare(boot(8, true), b, why) < 0);
    assertEquals("有 1 处崩溃，上次 0 处", why.toString());
  }
}
