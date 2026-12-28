package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 虚拟机叫振，手机该振多久、什么时候停、什么时候不振。话的样子就是 android/vinit/vmvib.c 说的，那边的见 vmvib-test.sh */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VibHubTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** 假马达：记下叫了什么；时间自己走，一下振完了不记 */
  private static final class Fake implements VibHub.Motor {
    static final class Later {
      final long at;
      final Runnable r;

      Later(long at, Runnable r) {
        this.at = at;
        this.r = r;
      }
    }

    final List<String> did = new ArrayList<>();
    final List<Later> later = new ArrayList<>();
    VibHub.Can can = new VibHub.Can(true, 0x27, new int[] {0, 12, 0, 0, 0, 0, 0, 5, 0});
    long now = 1000;
    boolean silent, shown = true, refuse, hold;
    String muted = "";

    @Override public VibHub.Can can() { return can; }
    @Override public void once(int ms, int amp, boolean touch) { go("on " + ms + "/" + amp + (touch ? " 触感" : "")); }
    @Override public void effect(int fx) { go("fx " + fx); }
    @Override public void mix(int[] d, int[] p, float[] s) { go("mix " + Arrays.toString(d) + Arrays.toString(p) + Arrays.toString(s)); }
    @Override public void cancel() { did.add("停"); }
    @Override public boolean silent() { return silent; }
    @Override public String muted() { return muted; }
    @Override public boolean shown() { return shown; }
    @Override public void post(Runnable r, long ms) { if (ms == 0 && !hold) r.run(); else later.add(new Later(now + ms, r)); }
    @Override public void cancel(Runnable r) { later.removeIf(l -> l.r == r); }
    @Override public long now() { return now; }
    @Override public long nano() { return now * 1_000_000; }
    @Override public long wall() { return 1766649723000L; }

    void go(String s) {
      if (refuse) throw new SecurityException();
      did.add(s);
    }

    void run(long ms) {
      long end = now + ms;
      for (;;) {
        Later first = null;
        for (Later l : later) if (l.at <= end && (first == null || l.at < first.at)) first = l;
        if (first == null) break;
        later.remove(first);
        now = Math.max(now, first.at);
        first.r.run();
      }
      now = end;
    }

    String take() {
      String s = String.join(" ", did);
      did.clear();
      return s;
    }
  }

  private final Fake f = new Fake();
  private VibHub v = new VibHub(f);
  private VmConfig c;

  @Before public void up() {
    c = new VmConfig("a", tmp.getRoot());
    v.start(c, null);
    assertTrue(v.on(3, DevHub.OPEN, "vmvib"));
    f.take();
  }

  private void say(String s) {
    assertTrue(v.on(3, DevHub.MSG, s));
  }

  /** 马达会什么照实说；参数的样子 vinit 和 vmvib.c 都认（只有这几种字符） */
  @Test public void tellsWhatTheMotorCanDo() {
    assertEquals("vm.vib=1,27,1:12.7:5", v.arg());
    assertEquals("vm.vib=0,0", new VibHub.Can(false, 0, new int[9]).arg());
    assertTrue(v.arg().matches("vm\\.vib=[0-9a-f,.:]+"));
    f.can = null;
    VibHub none = new VibHub(f);
    assertNull(none.arg());
    assertTrue(none.section(), none.section().contains("没有马达"));
  }

  @Test public void eachKindReachesTheMotor() {
    say("on:300:255");
    assertEquals("on 300/255", f.take());
    f.run(500);
    say("on:20:80");
    assertEquals("短的算触感", "on 20/80 触感", f.take());
    f.run(500);
    say("fx:5:20");
    f.run(500);
    say("mix:0,1,100;30,0,100;20,7,50;");
    assertEquals("只等一会儿的算进下一个", "fx 5 mix [0, 50][1, 7][1.0, 0.5]", f.take());
    f.run(500);
    assertEquals("自己振完的不叫停", "", f.take());
    assertEquals(4, v.heard());
    assertEquals(4, v.sent());
  }

  /** 说错的、马达不会的不理，也不影响后面的 */
  @Test public void nonsenseIsIgnored() {
    for (String s : new String[] {"", "on", "on:", "on:0:255", "on:-5:255", "on:40:0", "on:40:256", "on:99999999999:1", "off", "off:x", "amp:", "fx:3:20", "fx:99:20",
        "mix:", "mix:0,2,100;", "mix:0,9,100;", "mix:0,1;", "mix:5000,1,100;", "x:1"}) say(s);
    assertEquals("", f.take());
    say("on:40:255");
    assertEquals("on 40/255 触感", f.take());
  }

  /** on 之后马上 off：手机晚一点才开始，也让它振够虚拟机里振过的那么久，然后停；off 不能丢 */
  @Test public void offRightAfterOn() {
    say("on:1000:255");
    say("off:15");
    assertEquals("on 1000/255", f.take());
    f.run(14);
    assertEquals("", f.take());
    f.run(1);
    assertEquals("停", f.take());
    say("on:1000:255");
    say("off:0");
    assertEquals("on 1000/255 停", f.take());
    say("on:1000:255");
    f.run(400);
    say("off:400");
    assertEquals("on 1000/255 停", f.take());
    say("off:400");
    assertEquals("已经停了", "", f.take());
  }

  /** 新的顶掉旧的；等着的那个「停」是说旧的，不能把新的停掉 */
  @Test public void aNewOneReplacesTheOld() {
    say("on:1000:255");
    say("off:30");
    say("on:500:200");
    f.run(100);
    assertEquals("on 1000/255 on 500/200", f.take());
    f.run(1000);
    assertEquals("", f.take());
  }

  /** 振着时改强弱：剩下的一段重来，连着改只做最后一次；没在振、马达不会改就不动 */
  @Test public void strengthChangesOnTheWay() {
    say("amp:9");
    say("on:1000:255");
    f.run(100);
    say("amp:100");
    say("amp:100");
    assertEquals("on 1000/255 on 900/100", f.take());
    f.run(5);
    say("amp:110");
    say("amp:120");
    f.run(100);
    assertEquals("on 880/120", f.take());
    say("off:205");
    say("amp:50");
    f.run(100);
    assertEquals("停", f.take());
    say("amp:60");
    say("fx:0:20");
    say("amp:70");
    f.run(100);
    assertEquals("fx 0", f.take());
    f.can = new VibHub.Can(false, 0, new int[9]);
    v = new VibHub(f);
    up();
    say("on:1000:255");
    say("amp:70");
    f.run(100);
    assertEquals("on 1000/255", f.take());
  }

  /** 画面没开着不振；振到一半画面关了马上停 */
  @Test public void onlyWhileTheScreenIsShown() {
    say("on:3000:255");
    f.run(100);
    v.look();
    assertEquals("画面还在", "on 3000/255", f.take());
    f.shown = false;
    v.look();
    assertEquals("停", f.take());
    say("on:300:255");
    say("fx:0:20");
    assertEquals("", f.take());
    assertEquals(VibHub.AWAY, v.lastDrop());
    v.trying(6000);
    say("on:300:255");
    assertEquals("试震动时不看画面", "on 300/255", f.take());
    v.trying(0);
    assertEquals("停", f.take());
    f.shown = true;
    say("on:300:255");
    assertEquals("on 300/255", f.take());
  }

  @Test public void theSwitchWorksAtOnce() {
    say("on:3000:255");
    v.allow(false);
    assertEquals("on 3000/255 停", f.take());
    say("on:300:255");
    assertEquals(VibHub.OFF, v.lastDrop());
    v.allow(true);
    say("on:300:255");
    assertEquals("on 300/255", f.take());
    c.vibrate = false;
    v.start(c, null);
    v.on(4, DevHub.OPEN, "vmvib");
    v.on(4, DevHub.MSG, "on:300:255");
    assertEquals("开机时就关着", "停", f.take());
  }

  /** 手机静音：长的不振，触感交给手机自己的开关 */
  @Test public void quietPhone() {
    f.silent = true;
    say("on:300:255");
    assertEquals(VibHub.QUIET, v.lastDrop());
    say("on:20:255");
    say("fx:0:20");
    assertEquals("on 20/255 触感 fx 0", f.take());
  }

  @Test public void longOnesAreCutAndRationed() {
    say("on:60000:255");
    assertEquals("on 5000/255", f.take());
    long shook = 5000;
    for (int i = 0; i < 100; i++) {
      f.run(5000);
      say("on:60000:255");
    }
    for (String s : f.did) shook += Integer.parseInt(s.substring(3, s.indexOf('/')));
    assertTrue("500 秒里振了 " + shook, shook <= VibHub.SAVED_MS + 505 * VibHub.SAVE_PER_SEC);
    assertEquals("攒的用完了，只剩每 5 秒攒回来的", "on 1250/255", f.did.get(f.did.size() - 1));
    assertTrue(v.section(), v.section().contains("只给了 1250 毫秒"));
    for (int i = 0; i < 5; i++) say("on:60000:255");
    f.run(5000);
    say("on:60000:255");
    f.run(1300);
    say("on:60000:255");
    f.run(330);
    say("on:60000:255");
    assertEquals("攒的不够一小下就不振", VibHub.LONG, v.lastDrop());
    f.run(120_000);
    f.take();
    say("on:300:255");
    assertEquals("歇一阵又能振", "on 300/255", f.take());
  }

  @Test public void tooManyAtOnceAreDropped() {
    for (int i = 0; i < 100; i++) say("on:10:255");
    long n = f.did.stream().filter(s -> s.startsWith("on")).count();
    assertEquals(VibHub.STARTS_PER_SEC, n);
    assertEquals(VibHub.FAST, v.lastDrop());
    f.run(1000);
    f.take();
    say("on:10:255");
    assertEquals("on 10/255 触感", f.take());
  }

  /** 做的线程卡住时不能越攒越多；缓过来以后是停着的，后面照常 */
  @Test public void aStuckPhoneDoesNotPileUp() {
    say("on:3000:255");
    f.hold = true;
    for (int i = 0; i < 1000; i++) say("on:3000:255");
    assertTrue("攒了 " + f.later.size(), f.later.size() < 80);
    f.hold = false;
    f.run(0);
    assertEquals("停", f.did.get(f.did.size() - 1));
    f.run(3000);
    f.take();
    say("on:300:255");
    assertEquals("on 300/255", f.take());
  }

  /** 断了：振着的停；重连接着用。别的连接断了不管；虚拟机停了以后旧连接的话不听 */
  @Test public void reconnecting() {
    assertFalse("别的服务不归这里", v.on(9, DevHub.OPEN, "vmsens"));
    assertFalse(v.on(9, DevHub.MSG, "on:0:20"));
    say("on:3000:255");
    v.on(5, DevHub.OPEN, "vmvib");
    v.on(5, DevHub.CLOSE, "vmvib");
    assertEquals("on 3000/255", f.take());
    v.on(3, DevHub.CLOSE, "vmvib");
    assertEquals("停", f.take());
    assertFalse(v.linked());
    v.on(6, DevHub.OPEN, "vmvib");
    v.on(6, DevHub.MSG, "on:300:255");
    assertEquals("on 300/255", f.take());
    v.gone();
    assertEquals("停", f.take());
    assertFalse(v.on(6, DevHub.MSG, "on:300:255"));
    assertEquals("", f.take());
  }

  @Test public void aRefusingPhoneIsCounted() {
    f.refuse = true;
    say("on:300:255");
    assertEquals(VibHub.REFUSED, v.lastDrop());
    f.refuse = false;
    String[] why = {"没答"};
    v.phone(300, w -> why[0] = w);
    assertNull(why[0]);
    assertEquals("on 300/255", f.take());
  }

  @Test public void theDigestLine() {
    say("on:300:255");
    f.shown = false;
    say("on:40:255");
    say("fx:0:20");
    String s = v.section();
    assertTrue(s, s.startsWith("==震动==\n收到 3 次（效果 1、普通 2），转给手机 1 次（没转：画面没开着 2），最近一次 "));
    assertTrue(s, s.contains("振 300 毫秒") && s.endsWith("\n") && s.length() < 250);
    assertTrue(s, s.contains("\n虚拟机里：没看到换振动服务的那一行日志\n"));
    f.muted = "省电模式开着";
    v.vinit("[    0.5] vinit: vmvib rom waves=327");
    v.vinit("[    0.5] vinit: vmvib ok 1,27,1:12.7:5");
    v.vinit("[    0.5] vinit: vmvib rom ok");
    v.vinit("[    0.5] vinit: vmsens ok");
    assertTrue(v.section(), v.section().endsWith("\n虚拟机里：换上了我们的振动服务；厂商自己的触感：登记了，波形表 327 个\n手机这边：省电模式开着\n") && v.makerOn());
    v.gone();
    assertTrue("关机以后说的还是这一次", v.section().contains("收到 3 次") && v.section().contains("；已经关机") && !v.section().contains("没连上"));
    v.start(c, null);
    v.vinit("[    0.5] vinit: vmvib skipped（没有认识的振动服务）：虚拟机里不会振动");
    assertTrue(v.section(), v.section().contains("没换上（没有认识的振动服务）") && !v.makerOn());
    assertEquals("虚拟机里没换上我们的振动服务：没有认识的振动服务", v.broken());
    v.vinit("[    0.5] vinit: vmvib rom skipped（系统没说是这一种马达）：厂商自己的触感不会振");
    assertTrue(v.section(), v.section().contains("厂商自己的触感：没登记（系统没说是这一种马达）"));
  }

  /** 没带参数的每一种原因各说各的；厂商系统平常开机（一样都不沾）要带 */
  @Test public void sayWhyItWasNotGiven() {
    assertNull(VibHub.whyNot(false, false, false, false, true, true, 34));
    java.util.Set<String> all = new java.util.HashSet<>();
    for (int i = 0; i < 6; i++) {
      String s = VibHub.whyNot(i == 0, i == 1, i == 2, i == 3, i != 4, i != 5, 34);
      assertTrue(s, all.add(s));
      v.start(c, s);
      assertTrue(v.section(), v.section().equals("==震动==\n这次开机没接：" + s + "\n"));
      assertEquals("这次开机没接振动：" + s, v.broken());
    }
    assertTrue(all.add(VibHub.whyNot(false, false, false, false, true, true, 29)));
  }

  /** 厂商的一下：里面还是那几句，另外记账；不认识的编号留着给人看 */
  @Test public void theMakersOwnEffects() {
    say("rom:2;mix:0,1,84;");
    f.run(100);
    say("rom:7;fx:2:20");
    f.run(100);
    say("rom:3;on:110:255");
    assertEquals("110 毫秒的也是触感", "mix [0][1][0.84] fx 2 on 110/255 触感", f.take());
    f.run(500);
    say("on:110:255");
    assertEquals("on 110/255", f.take());
    f.run(500);
    say("odd:500");
    say("odd:500");
    say("odd:-1");
    for (String s : new String[] {"rom:", "rom:3", "rom:3;", "rom:x;on:20:255", "rom:3;off:0", "rom:3;rom:3;on:20:255", "rom:5000;on:20:255", "odd:", "odd:x"}) say(s);
    assertEquals("", f.take());
    String s = v.section();
    assertTrue(s, s.startsWith("==震动==\n收到 4 次（厂商 6、普通 1），转给手机 4 次（没转：不认识的厂商编号 3），不认识的厂商编号：-1 1 次、500 2 次，最近一次 "));
  }

  /** 厂商自己读波形文件的：打开一次振一下，名字、次数都记着 */
  @Test public void filesTheMakerOpens() {
    v.vinit("[    0.5] vinit: vmvib files ok 12 /vendor/etc/awa");
    v.vinit("[    0.5] vinit: vmvib ok 1,27");
    assertTrue(v.filesOn());
    assertTrue(v.section(), v.section().endsWith("\n厂商自己读波形文件的触感：放了 12 个名字；振动服务没说在看着；系统打开了 0 次，当成振动的 0 次\n"));
    say("own:;0;on");
    say("own:10_back;1;fx:0:20");
    assertEquals("开机时系统自己先读一遍，不算", "", f.take());
    v.booted();
    say("own:10_back;1;fx:0:20");
    assertEquals("fx 0", f.take());
    f.run(100);
    say("own:A_simple_password;3;mix:0,1,60;");
    f.run(100);
    say("own:LongPress;1;on:35:255");
    assertEquals("mix [0][1][0.6] on 35/255 触感", f.take());
    f.run(100);
    say("on:35:255");
    say("own:D_click;1;no:busy");
    say("own:x1;40;no:scan");
    assertEquals("on 35/255 触感", f.take());
    assertEquals(47, v.opened());
    assertEquals(3, v.heardOf(VibHub.FILES));
    String s = v.section();
    assertTrue(s, s.startsWith("==震动==\n收到 4 次（厂商波形文件 3、普通 1），转给手机 4 次，最近一次 "));
    assertTrue(s, s.contains("；系统打开了 47 次，当成振动的 3 次（没算：一下打开一串 1、正在振别的 1、还没到桌面 1）；名字：10_back 2、A_simple_password 1、D_click 1、LongPress 1、x1 1\n"));
    // 平常的那些照旧，不会算到它头上
    f.run(100);
    say("fx:2:20");
    assertEquals("fx 2", f.take());
    assertTrue(v.section(), v.section().contains(" 效果 2；"));
    // 这台的开关关着、画面没开着：一样不振
    f.run(100);
    v.allow(false);
    say("own:10_back;1;fx:0:20");
    assertEquals("", f.take());
    assertEquals(VibHub.OFF, v.lastDrop());
    v.allow(true);
    f.shown = false;
    say("own:10_back;1;fx:0:20");
    assertEquals("", f.take());
    assertEquals(VibHub.AWAY, v.lastDrop());
  }

  /** 「试震动」自己打开的那一下：手机照样振，但不能看着像系统打开过 */
  @Test public void ourOwnTryIsNotTheSystem() {
    v.vinit("[    0.5] vinit: vmvib files ok 12 /vendor/etc/awa");
    say("own:;0;on");
    v.booted();
    say("own:vm_try;0;mix:0,1,60;");
    assertEquals("mix [0][1][0.6]", f.take());
    f.run(100);
    say("own:vm_try;0;no:busy");
    assertEquals("", f.take());
    assertEquals(2, v.tried());
    assertEquals(0, v.opened());
    assertEquals(0, v.heardOf(VibHub.FILES));
    String s = v.section();
    assertTrue(s, s.startsWith("==震动==\n收到 1 次（试厂商波形文件 1），转给手机 1 次，"));
    assertTrue(s, s.contains("放了 12 个名字；系统打开了 0 次，当成振动的 0 次；「试震动」自己试过 2 次，不算在里面\n"));
    // 前面有几次系统打开的还没说，跟着这一句来：那几次是系统的
    f.run(100);
    say("own:vm_try;2;mix:0,1,60;");
    assertEquals(2, v.opened());
    f.run(100);
    say("own:10_back;1;mix:0,1,60;");
    assertTrue(v.section(), v.section().contains("系统打开了 3 次，当成振动的 1 次；名字：10_back 1；「试震动」自己试过 3 次，不算在里面\n"));
    v.start(c, null);
    assertEquals(0, v.tried());
  }

  @Test public void filesNonsense() {
    v.booted();
    for (String s : new String[] {"own:", "own:a", "own:a;1", "own:a;x;fx:0:20", "own:a;0;fx:0:20", "own:a b;1;fx:0:20", "own:a;1;rom:3;on:20:255", "own:a;1;own:a;1;fx:0:20", "own:a;1;off:0", "own:;0;fx:0:20", "own:a;1;fx:3:20"}) say(s);
    assertEquals("", f.take());
    for (int i = 0; i < 200; i++) say("own:n" + i + ";1;no:busy");
    assertTrue("名字再多，摘要也不会没完没了", v.section().length() < 1500);
    assertEquals("别的系统没有这回事：一个字都不提", -1, v.section().indexOf("读波形文件"));
    v.vinit("[    0.5] vinit: vmvib files skipped（底座里本来就有）：厂商自己的触感不会振");
    assertFalse(v.filesOn());
    assertTrue(v.section(), v.section().contains("\n厂商自己读波形文件的触感：没接（底座里本来就有）\n"));
    v.start(c, null);
    assertTrue(v.on(3, DevHub.OPEN, "vmvib"));
    v.vinit("[    0.5] vinit: vmvib files ok 3 /vendor/etc/awa");
    say("own:;0;no:Permission denied");
    assertTrue(v.section(), v.section().contains("放了 3 个名字；振动服务看不了那个目录（Permission denied）；系统打开了 0 次"));
  }

  /** 铃声分成一段一段：算一次；渐强对正在振的那一段有用；停了就停 */
  @Test public void aRingtoneInPieces() {
    say("rom:124;on:500:128");
    f.run(30);
    say("amp:192");
    assertEquals("on 500/128 on 470/192", f.take());
    f.run(970);
    say("rom:+124;on:500:192");
    assertEquals("on 500/192", f.take());
    say("off:10");
    f.run(20);
    assertEquals("停", f.take());
    assertEquals(1, v.heard());
    assertEquals(1, v.sent());
    assertEquals(1, v.heardOf(VibHub.MAKER));
    assertTrue(v.section(), v.section().contains("厂商 124 号，振 500 毫秒"));
  }

  /** 设置存得住；以前的虚拟机没有这一项，默认开 */
  @Test public void theSettingIsKept() throws Exception {
    VmConfig d = new VmConfig("b", tmp.newFolder("b"));
    assertTrue(d.vibrate);
    d.vibrate = false;
    d.save();
    assertFalse(VmConfig.load(d.dir).vibrate);
    File j = new File(d.dir, "config.json");
    java.nio.file.Files.write(j.toPath(), new String(java.nio.file.Files.readAllBytes(j.toPath())).replaceAll("\"vibrate\": ?false", "\"was\":1").getBytes());
    assertTrue(VmConfig.load(d.dir).vibrate);
  }
}
