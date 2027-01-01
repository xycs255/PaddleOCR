package com.xycs.vmbench;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 开机后连 Wi-Fi 的每一步，换成假的虚拟机、假的时间；每一种失败最后都要有网。命令和那段「看一眼」的脚本用电脑上的 sh 真跑一遍 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GuestWifiTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** 假虚拟机：命令改它的样子，LOOK 按样子回答 */
  private static final class Guest implements GuestWifi.Io {
    boolean wlan = true, eth1, on = true, air, shell = true, console = true, rescueWorks = true, booted = true, alive = true, valid = true, leased;
    /** 连接命令从第几次起才管用；关开一次以后才管用；系统自己多久会连上存着的网络（-1 不会） */
    int connectWorksAt = 1;
    boolean needsToggle, noAddress;
    long autojoin = 2000;
    boolean up, eth2, override, overridden, mark, markAtLease;
    long t, upAt = -1;
    int connects;
    final Map<String, String> saved = new LinkedHashMap<>();
    final List<String> said = new ArrayList<>(), ran = new ArrayList<>(), typed = new ArrayList<>();
    final TreeMap<Long, Runnable> later = new TreeMap<>();
    WifiSet set = WifiSet.fresh();
    boolean toggled, vpn, noCaps;
    /** 断了以后，下一次完整看以前自己连回来 */
    boolean back;
    int kept;
    /** 「自动脚本让路」；让着跑的是哪几条（{@link #ran} 里的第几个） */
    boolean easy = true, light = true;
    final List<Integer> low = new ArrayList<>();
    /** 控制台被自动诊断占着，到这时候才空出来 */
    long busyTill;

    boolean net() {
      return wlan && on && !air && up && !noAddress || eth1 || eth2;
    }

    void join() {
      up = true;
      leased = !noAddress;
      markAtLease = mark;
    }

    @Override public GuestShell.Res run(String s, long ms) throws IOException {
      if (!shell || t < busyTill) {
        t += 20_000;
        throw new IOException("虚拟机里的命令没有开始跑");
      }
      t += 500;
      ran.add(GuestShell.show(s));
      String out = "";
      if (s.equals(GuestWifi.LOOK)) {
        if (back && t > 6_000) up = true;
        out = look();
      }
      else if (s.equals(GuestWifi.GLANCE)) out = look().replaceAll("(?m)^(?!addr.wlan0=|dev=).*\n", "");
      else if (s.equals(GuestWifi.STATUS)) {
        if (!light) throw new IOException("虚拟机里的命令没有开始跑");
        out = look().replaceAll("(?m)^(?!up=|caps=).*\n", "");
      } else if (s.contains("connect-network")) {
        if (!booted) out = "Received shell command when boot is not complete";
        else {
          connects++;
          saved.put("0", set.ssid);
          overridden = false;
          if (on && !air && connects >= connectWorksAt && (!needsToggle || toggled) && !up) join();
        }
      } else if (s.contains("netpolicy")) {
        overridden = true;
        override = s.contains(" true\n");
        if (override && up && !markAtLease) {  // 不计费变计费：系统断开再连
          up = false;
          upAt = autojoin < 0 ? -1 : t + autojoin;
        }
      } else if (s.contains("forget-network")) saved.remove(s.trim().substring(s.trim().lastIndexOf(' ') + 1));
      if (s.contains("set-wifi-enabled disabled")) off();
      if (s.contains("; echo 1 >")) eth2 = rescueWorks;
      if (s.contains("set-wifi-enabled enabled")) on();
      return new GuestShell.Res(0, out.getBytes(StandardCharsets.UTF_8), new byte[0]);
    }

    @Override public GuestShell.Res low(String s, long ms) throws IOException {
      low.add(ran.size());
      return run(s, ms);
    }

    @Override public boolean easy() {
      return easy;
    }

    private void off() {
      on = up = false;
      upAt = -1;
    }

    private void on() {
      if (!on) toggled = true;
      on = true;
    }

    private boolean metered() {
      return overridden ? override : markAtLease;
    }

    private String look() {
      StringBuilder b = new StringBuilder("if=lo\n");
      if (wlan) b.append("if=wlan0\n");
      if (eth1) b.append("if=eth1\naddr.eth1=192.168.127.2\n");
      if (eth2) b.append("if=eth2\naddr.eth2=192.168.127.2\n");
      b.append("on=").append(air ? "3" : on ? "1" : "0").append("\nair=").append(air ? 1 : 0).append('\n');
      boolean w = wlan && on && !air && up;
      if (w && !noAddress) b.append("addr.wlan0=192.168.127.2\n");
      b.append("dev=").append(vpn ? "tun0" : w && !noAddress ? "wlan0" : eth1 ? "eth1" : eth2 ? "eth2" : "").append('\n');
      if (w && noCaps) b.append("up=1\ncaps=\n");
      else if (w) b.append("up=1\ncaps=").append(metered() ? "" : "NOT_METERED&").append("INTERNET").append(valid ? "&VALIDATED" : "").append('\n');
      b.append("net=Network Id      SSID                         Security type\n");
      saved.forEach((k, v) -> b.append(String.format("net=%-12s %-32s %-4s\n", k, v, "wpa2-psk")));
      return b.toString();
    }

    @Override public void send(String line) {
      typed.add(line);
      if (!console) return;
      off();
      eth2 = rescueWorks;
      leased |= eth2;
    }

    @Override public boolean alive() {
      return alive;
    }

    @Override public long now() {
      return t;
    }

    @Override public void nap(long ms) {
      long end = t + ms;
      while (!later.isEmpty() && later.firstKey() <= end) {
        Map.Entry<Long, Runnable> e = later.pollFirstEntry();
        t = Math.max(t, e.getKey());
        e.getValue().run();
        if (ms > 5000) return;  // 有事就提前回来
      }
      t = end;
      if (upAt >= 0 && t >= upAt && on && !air) {
        upAt = -1;
        join();
      }
      if (t > 3_600_000) alive = false;
    }

    /** 从什么时候到什么时候在滑：定时看的要让开 */
    long slideFrom = -1, slideTo = -1;
    final List<Long> heldAt = new ArrayList<>();

    @Override public long busy(long since) {
      if (t < slideFrom || t >= slideTo) return 0;
      heldAt.add(since);
      return Math.min(500, slideTo - t);
    }

    @Override public boolean leased() {
      return leased;
    }

    @Override public void meter(boolean on) {
      mark = on;
    }

    @Override public void edit(Consumer<WifiSet> f) {
      f.accept(set);
    }

    @Override public String keep() {
      kept++;
      return "keep=ok";
    }

    @Override public void note(String s) {
      said.add(s);
    }

    @Override public void changed() {}
  }

  private static GuestWifi boot(Guest g) throws Exception {
    return boot(g, 34, false);
  }

  private static GuestWifi boot(Guest g, int api, boolean metered) throws Exception {
    GuestWifi w = new GuestWifi(g.set.copy(), api, 167, metered, g);
    w.run();
    return w;
  }

  private static long count(Guest g, String what) {
    return g.ran.stream().filter(s -> s.contains(what)).count();
  }

  // ---- 顺利的 ----

  @Test public void theFirstBootConnectsAndRemembers() throws Exception {
    Guest g = new Guest();
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertTrue(g.net());
    assertEquals(1, g.connects);
    assertTrue(g.set.joined);
    assertEquals(g.set.ssid, g.set.had);
    assertEquals(0, g.set.fails);
    assertFalse(g.eth2);
    assertEquals("能上网就不用叫助手", 0, g.kept);
  }

  @Test public void aSavedNetworkIsLeftToConnectByItself() throws Exception {
    Guest g = new Guest();
    g.saved.put("0", g.set.ssid);
    g.set.joined = true;
    g.set.had = g.set.ssid;
    g.upAt = 6000;
    g.later.put(50_000L, () -> g.alive = false);
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals("只进去看一遍", "[看]", kinds(g).toString());
  }

  @Test public void aSavedNetworkThatDoesNotIsConnectedByUs() throws Exception {
    Guest g = new Guest();
    g.saved.put("0", g.set.ssid);
    g.set.joined = true;
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(1, g.connects);
  }

  @Test public void theServiceMayNotBeReadyYet() throws Exception {
    Guest g = new Guest();
    g.booted = false;
    g.later.put(4000L, () -> g.booted = true);
    assertEquals(GuestWifi.State.OK, boot(g).state);
  }

  @Test public void theOldNameIsForgottenButNotTheUsersOwn() throws Exception {
    Guest g = new Guest();
    g.set.had = "Home-OLD1";
    g.saved.put("3", "Home-OLD1");
    g.saved.put("4", "我自己加的 网");
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(1, count(g, "forget-network 3"));
    assertEquals(1, count(g, "forget-network"));
    assertEquals(g.set.ssid, g.set.had);
  }

  // ---- 每一种失败，最后都有网 ----

  @Test public void everyFailureEndsWithANetwork() throws Exception {
    Map<String, Consumer<Guest>> bad = new LinkedHashMap<>();
    bad.put("内核没给 wlan0", g -> { g.wlan = false; g.eth1 = true; });
    bad.put("内核一块网卡都没给", g -> g.wlan = false);
    bad.put("第二次才连上", g -> g.connectWorksAt = 2);
    bad.put("关开一次才连上", g -> g.needsToggle = true);
    bad.put("一直连不上", g -> g.connectWorksAt = 99);
    bad.put("连上了没有地址", g -> g.noAddress = true);
    bad.put("服务一直不收命令", g -> g.booted = false);
    bad.put("命令通道不通", g -> g.shell = false);
    bad.put("系统把 Wi-Fi 关着", g -> g.on = false);
    bad.put("上次是我们关的", g -> { g.on = false; g.set.joined = g.set.appOff = true; });
    for (Map.Entry<String, Consumer<Guest>> e : bad.entrySet()) {
      Guest g = new Guest();
      e.getValue().accept(g);
      GuestWifi w = boot(g);
      assertTrue(e.getKey() + "：" + w.state + g.said, g.net());
      assertTrue(e.getKey(), w.state == GuestWifi.State.OK || w.state == GuestWifi.State.WIRED);
      assertEquals(e.getKey(), w.state == GuestWifi.State.OK ? 0 : 1, g.set.fails);
      if (w.state == GuestWifi.State.WIRED) assertTrue(e.getKey(), !g.set.why.isEmpty() && g.said.toString().contains("这次先用以太网"));
      assertTrue("不能一直开着机没有网 " + e.getKey(), g.said.size() > 0);
    }
  }

  /** 从开机到换好以太网：两分钟出头 */
  @Test public void givingUpDoesNotTakeForever() throws Exception {
    Guest g = new Guest();
    g.connectWorksAt = 99;
    long[] at = {0};
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g) ;
    w.run();
    at[0] = g.t;
    assertTrue("用了 " + at[0] / 1000 + " 秒", at[0] < 150_000);
    assertTrue(g.set.appOff);
    assertTrue(g.eth2);
  }

  @Test public void theSpareCardMayFailToo() throws Exception {
    Guest g = new Guest();
    g.connectWorksAt = 99;
    g.rescueWorks = false;
    GuestWifi w = boot(g);
    assertEquals(GuestWifi.State.LOST, w.state);
    assertTrue("下次开机直接用以太网，不再等第二次", g.set.gaveUp(167));
    assertEquals("只有一次，不能说成连续两次", 1, g.set.fails);
    assertTrue(g.set.gaveWhy(), g.set.gaveWhy().startsWith("上次开机 Wi-Fi 和备用网卡都没接上"));
    assertTrue(g.on);
    assertTrue(w.state.text.contains("关机再开"));
    // 备用的没接上，但 Wi-Fi 开回去就好了
    g = new Guest();
    g.connectWorksAt = 4;
    g.rescueWorks = false;
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertTrue(g.net());
    assertEquals(0, g.set.fails);
    assertFalse(g.set.appOff);
  }

  /** 开着 VPN 时默认走的是 tun0：Wi-Fi 还是好的，不能去关它、换它 */
  @Test public void aVpnIsNotADisconnect() throws Exception {
    Guest g = new Guest();
    g.vpn = true;  // 开机就自动连的 VPN
    GuestWifi w = boot(g);
    assertEquals(GuestWifi.State.OK, w.state);
    assertEquals(1, g.connects);
    assertEquals(0, g.set.fails + count(g, "set-wifi-enabled"));
    assertFalse(g.eth2);
    assertEquals(SelfCheck.OK, w.check()[0]);
    g = new Guest();
    Guest h = g;
    g.later.put(40_000L, () -> h.vpn = true);  // 连上以后才开
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(1, g.connects);
    assertFalse(g.said.toString(), g.said.toString().contains("断开了"));
    // 底下是备用的以太网，也认得
    g = new Guest();
    g.connectWorksAt = 99;
    g.vpn = true;
    assertEquals(GuestWifi.State.WIRED, boot(g).state);
    assertEquals(1, g.set.fails);
    // VPN 开着时没法让安卓留着这个网络（助手管的是默认网络）：关了以后补上
    g = new Guest();
    Guest k = g;
    g.vpn = true;
    g.valid = false;
    g.later.put(400_000L, () -> { assertEquals(0, k.kept); k.vpn = false; });
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(1, g.kept);
  }

  /** 控制台前 50 秒没空：等它，一样是连 Wi-Fi，不算没连上 */
  @Test public void aBusyConsoleAtTheStartIsWaitedFor() throws Exception {
    Guest g = new Guest();
    g.busyTill = 50_000;
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(1, g.connects);
    assertEquals(0, g.set.fails + count(g, "set-wifi-enabled"));
  }

  /** 连的中途看不到里面了，可是手机这边看到它拿了地址：不去关它 */
  @Test public void losingSightOfItIsNotAFailure() throws Exception {
    Guest g = new Guest();
    g.connectWorksAt = 99;
    g.later.put(10_000L, () -> { g.busyTill = 90_000; g.join(); });
    assertEquals(GuestWifi.State.OK, boot(g).state);  // 后来又看得到了
    assertTrue(g.said.toString(), g.said.toString().contains(GuestWifi.State.BLIND.text));
    assertEquals(0, g.set.fails + count(g, "set-wifi-enabled"));
  }

  @Test public void withoutTheShellTheHostSideSaysEnough() throws Exception {
    Guest g = new Guest();
    g.shell = false;
    g.leased = g.up = true;
    assertEquals(GuestWifi.State.BLIND, boot(g).state);
    assertEquals(0, g.set.fails);
    assertTrue(g.typed.isEmpty());
  }

  @Test public void twoBadBootsInARowMeanEthernet() throws Exception {
    Guest g = new Guest();
    for (int i = 1; i <= 2; i++) {
      g.connectWorksAt = 99;
      g.connects = 0;
      g.alive = true;
      g.t = 0;
      g.eth2 = false;
      assertFalse(g.set.gaveUp(167));
      boot(g);
      assertEquals(i, g.set.fails);
    }
    assertTrue(g.set.gaveUp(167));
    assertFalse("换了 App 版本再试", g.set.gaveUp(168));
    g.set.failed("又没连上", 168, false);
    assertEquals(1, g.set.fails);
    g.set.again();
    assertFalse(g.set.gaveUp(168));
    // 中间成功过一次就从头数
    g.set.failed("x", 168, false);
    g.connectWorksAt = 0;
    g.alive = true;
    g.eth2 = false;
    g.t = 0;
    assertEquals(GuestWifi.State.OK, boot(g).state);
    assertEquals(0, g.set.fails);
  }

  // ---- 用户自己关的 ----

  @Test public void whatTheUserTurnedOffStaysOff() throws Exception {
    Guest g = new Guest();
    g.set.joined = true;
    g.on = false;
    assertEquals(GuestWifi.State.USER_OFF, boot(g).state);
    assertFalse(g.on || g.eth2);
    assertEquals(0, g.connects + g.set.fails);
    g = new Guest();
    g.air = true;
    assertEquals(GuestWifi.State.AIRPLANE, boot(g).state);
    assertFalse(g.eth2);
    assertEquals(0, count(g, "set-wifi-enabled"));
  }

  /** 你关的、飞行模式：不去动它；你打开以后要认得，手机换到流量也要跟着标 */
  @Test public void turningItBackOnIsNoticed() throws Exception {
    for (int i = 0; i < 4; i++) {
      Guest g = new Guest();
      if (i < 2) {
        g.set.joined = true;
        g.on = false;
        g.saved.put("0", g.set.ssid);
      } else g.air = true;
      boolean self = i % 2 == 0;  // 系统自己连上，或者要 App 帮
      GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
      g.later.put(900_000L, () -> {
        assertTrue("" + w.state, w.state == GuestWifi.State.USER_OFF || w.state == GuestWifi.State.AIRPLANE);
        assertEquals(0, g.connects);
        g.on = true;
        g.air = false;
        if (self) g.join();
      });
      g.later.put(2_000_000L, () -> w.phone(true));
      w.run();
      assertEquals(GuestWifi.State.OK, w.state);
      assertTrue(g.net() && g.metered());
      assertEquals(self ? 0 : 1, g.connects);
      assertFalse(g.eth2);
    }
  }

  /** 设置页开着：不用等十分钟，也不会一直问 */
  @Test public void theSettingsPageGetsAFreshAnswer() throws Exception {
    Guest g = new Guest();
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    assertFalse("还没到桌面", w.peek());
    long[] looks = {0};
    g.later.put(1_000_000L, () -> g.off());
    g.later.put(1_001_000L, () -> { looks[0] = g.ran.size(); assertTrue(w.peek()); assertFalse("问过了", w.peek()); });
    g.later.put(1_010_000L, () -> { assertEquals(GuestWifi.State.USER_OFF, w.state); assertFalse("刚看过", w.peek()); });
    w.run();
    assertEquals(GuestWifi.State.USER_OFF, w.state);
    assertFalse(g.on || g.eth2);
  }

  @Test public void turningItOffWhileWeTryAlsoCounts() throws Exception {
    Guest g = new Guest();
    g.set.joined = true;
    g.connectWorksAt = 99;
    g.later.put(20_000L, () -> g.off());
    assertEquals(GuestWifi.State.USER_OFF, boot(g).state);
    assertFalse(g.eth2);
    assertEquals(0, g.set.fails);
  }

  @Test public void shuttingDownIsNotAFailure() throws Exception {
    Guest g = new Guest();
    g.connectWorksAt = 99;
    g.later.put(30_000L, () -> g.alive = false);
    boot(g);
    assertEquals(0, g.set.fails);
    assertFalse(g.eth2);
  }

  // ---- 连上以后 ----

  @Test public void aLaterDropIsReconnected() throws Exception {
    Guest g = new Guest();
    g.later.put(40_000L, () -> g.up = false);
    GuestWifi w = boot(g);
    assertEquals(GuestWifi.State.OK, w.state);
    assertTrue(g.net());
    assertTrue(g.said.toString().contains("断开了，再连一次"));
  }

  /** 很久以后才断、系统又没自己连回来：手机换过网络就看，不然隔一阵看一眼；平时那一眼不问系统服务 */
  @Test public void aDropMuchLaterIsAlsoReconnected() throws Exception {
    Guest g = new Guest();
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    long[] back = new long[2];
    g.later.put(700_000L, () -> g.up = false);
    g.later.put(710_000L, () -> w.phone(true));
    g.later.put(790_000L, () -> { assertTrue("手机换了网络就看", g.up); back[0] = 1; g.up = false; });
    g.later.put(790_000L + GuestWifi.EVERY + 100_000, () -> { assertTrue("没人叫也会看", g.up); back[1] = 1; });
    w.run();
    assertEquals(2, back[0] + back[1]);
    assertEquals(GuestWifi.State.OK, w.state);
    assertTrue(g.ran.contains(GuestWifi.GLANCE));
    assertEquals(0, g.set.fails);
  }

  @Test public void aLaterDropThatStaysDownEndsOnEthernet() throws Exception {
    Guest g = new Guest();
    g.later.put(40_000L, () -> { g.up = false; g.connectWorksAt = 99; });
    assertEquals(GuestWifi.State.WIRED, boot(g).state);
    assertTrue(g.net());
  }

  @Test public void noInternetIsMarkedAsKept() throws Exception {
    Guest g = new Guest();
    g.valid = false;
    boot(g);
    assertEquals(1, g.kept);
    assertTrue(g.net());
    assertTrue(g.said.toString().contains("已经让它留着"));
  }

  private static List<String> kinds(Guest g) {
    List<String> l = new ArrayList<>();
    for (String s : g.ran) l.add(s.equals(GuestWifi.LOOK) ? "看" : s.equals(GuestWifi.STATUS) ? "轻" : s.equals(GuestWifi.GLANCE) ? "瞄" : s.contains("connect-network") ? "连" : "别的");
    return l;
  }

  /** 从连上到动手留住它：在 at 毫秒时出一件事，跑到 60 秒那次以前为止 */
  private static Guest confirming(boolean easy, long at, Consumer<Guest> what) throws Exception {
    Guest g = new Guest();
    g.easy = easy;
    g.valid = false;
    if (what != null) g.later.put(at, () -> what.accept(g));
    g.later.put(50_000L, () -> g.alive = false);
    boot(g);
    return g;
  }

  /** 等「能上网」：完整的只看头尾两遍，中间三次只问一句；关掉开关和以前一样看六遍 */
  @Test public void waitingForTheInternetIsLight() throws Exception {
    Guest g = confirming(true, 0, null);
    assertEquals("[看, 连, 看, 轻, 轻, 轻, 看]", kinds(g).toString());
    assertEquals("连的那几步不让，连上以后的都让", "[3, 4, 5, 6]", g.low.toString());
    assertEquals(1, g.kept);
    Guest old = confirming(false, 0, null);
    assertEquals("[看, 连, 看, 看, 看, 看, 看, 看]", kinds(old).toString());
    assertEquals(1, old.kept);
  }

  @Test public void theInternetComesWhileWaiting() throws Exception {
    for (boolean easy : new boolean[] {true, false}) {
      Guest g = confirming(easy, 9_000, x -> x.valid = true);
      assertEquals(0, g.kept);
      assertFalse(g.said.toString(), g.said.toString().contains("没有互联网"));
      if (easy) assertEquals("[看, 连, 看, 轻, 轻]", kinds(g).toString());
    }
  }

  /** 中途断了：两种都不去留它，也不在这里重连（以后到点看的那几眼管） */
  @Test public void itDropsWhileWaiting() throws Exception {
    for (boolean easy : new boolean[] {true, false}) {
      Guest g = confirming(easy, 9_000, x -> x.up = false);
      assertEquals(0, g.kept);
      assertEquals(1, g.connects);
      if (easy) assertEquals("[看, 连, 看, 轻, 轻, 看]", kinds(g).toString());
    }
    // 断了马上又连上：完整看一眼是好的，就接着等，不当场动手
    Guest g = new Guest();
    g.valid = false;
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    g.later.put(6_000L, () -> g.up = false);
    g.later.put(50_000L, () -> g.alive = false);
    g.back = true;
    w.run();
    assertEquals("[看, 连, 看, 轻, 轻, 看, 轻, 看]", kinds(g).toString());
    assertEquals(1, g.kept);
  }

  /** 老系统的那句里没有能力那一行：不能说它没有互联网 */
  @Test public void noCapsLineIsNotNoInternet() throws Exception {
    for (boolean easy : new boolean[] {true, false}) {
      Guest g = new Guest();
      g.easy = easy;
      g.noCaps = true;
      g.later.put(50_000L, () -> g.alive = false);
      assertEquals(GuestWifi.State.OK, boot(g).state);
      assertEquals(0, g.kept);
    }
  }

  /** 那一句问不成：当场完整看，判断和以前一样 */
  @Test public void whenTheLightAskFails() throws Exception {
    Guest g = new Guest();
    g.valid = g.light = false;
    g.later.put(50_000L, () -> g.alive = false);
    boot(g);
    assertEquals("[看, 连, 看, 轻, 看, 轻, 看, 轻, 看]", kinds(g).toString());
    assertEquals(1, g.kept);
  }

  /** 到点看的让，设置页开着、有人在等的不让；关掉开关命令一条不差 */
  @Test public void whoYields() throws Exception {
    Guest g = new Guest();
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    int[] at = {0};
    g.later.put(700_000L, () -> { at[0] = g.ran.size(); assertTrue(w.peek()); });
    g.later.put(701_000L, () -> { assertEquals("瞄", kinds(g).get(at[0])); assertFalse(g.low.contains(at[0])); });
    w.run();
    assertTrue(at[0] > 0);
    int last = kinds(g).lastIndexOf("瞄");
    assertTrue(last > at[0] && g.low.contains(last));
    Guest a = new Guest(), b = new Guest();
    b.easy = false;
    boot(a);
    boot(b);
    assertEquals("能上网的，两种看的一样", kinds(a), kinds(b));
  }

  // ---- 按流量计费 ----

  @Test public void aMeteredPhoneIsMeteredFromTheStart() throws Exception {
    Guest g = new Guest();
    GuestWifi w = boot(g, 36, true);
    assertTrue(g.markAtLease && g.metered());
    assertEquals("分配地址时就标好了，不用再改", 0, count(g, "netpolicy"));
    assertTrue(((String) w.check()[1]).contains("按流量计费"));
  }

  @Test public void movingToMobileDataWaitsThenReconnects() throws Exception {
    Guest g = new Guest();
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    long[] first = {0};
    // 来回跳几下，最后停在移动数据
    g.later.put(100_000L, () -> w.phone(true));
    g.later.put(103_000L, () -> { assertTrue("网络程序马上就知道", g.mark); w.phone(false); });
    g.later.put(106_000L, () -> { w.phone(true); first[0] = g.t; });
    w.run();
    assertTrue(g.metered() && g.up);
    assertEquals(1, count(g, "set metered-network " + "'" + g.set.ssid + "' true"));
    assertEquals(1, count(g, "netpolicy"));
    assertEquals(GuestWifi.State.OK, w.state);
  }

  /** 系统没有自己连回来：帮它连；重新连会把 true 冲掉，但网络程序那边已经标了，所以还是计费，不会来回折腾 */
  @Test public void reconnectingByHandDoesNotLoop() throws Exception {
    Guest g = new Guest();
    g.autojoin = -1;
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, false, g);
    g.later.put(100_000L, () -> w.phone(true));
    w.run();
    assertTrue(g.up && g.metered());
    assertEquals(1, count(g, "netpolicy"));
    assertEquals(2, g.connects);
  }

  @Test public void theUsersChoiceBeatsThePhone() throws Exception {
    for (String m : WifiSet.METERS) {
      Guest g = new Guest();
      g.set.meter = m;
      GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, true, g);
      assertEquals(m, m.equals(WifiSet.PHONE) || m.equals(WifiSet.YES), g.mark);
      w.run();
      if (m.equals(WifiSet.KEEP)) assertEquals(0, count(g, "netpolicy"));
      else assertEquals(m, !m.equals(WifiSet.NO), g.metered());
      assertEquals(SelfCheck.OK, w.check()[0]);
    }
    // 开着时改：当场就改
    Guest g = new Guest();
    GuestWifi w = new GuestWifi(g.set.copy(), 34, 167, true, g);
    g.later.put(100_000L, () -> w.meter(WifiSet.NO));
    w.run();
    assertFalse(g.metered());
  }

  // ---- 命令 ----

  private String shell = "sh";

  private String sh(String script, String... fake) throws Exception {
    File bin = tmp.newFolder();
    for (int i = 0; i < fake.length; i += 2) {
      File f = new File(bin, fake[i]);
      Files.write(f.toPath(), ("#!/bin/sh\n" + fake[i + 1] + "\n").getBytes(StandardCharsets.UTF_8));
      assertTrue(f.setExecutable(true));
    }
    File s = tmp.newFile();
    Files.write(s.toPath(), script.getBytes(StandardCharsets.ISO_8859_1));
    ProcessBuilder pb = new ProcessBuilder(shell, s.getPath()).redirectErrorStream(true);
    pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process p = pb.start();
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    byte[] b = new byte[8192];
    for (int n; (n = p.getInputStream().read(b)) > 0; ) o.write(b, 0, n);
    p.waitFor();
    return new String(o.toByteArray(), StandardCharsets.UTF_8);
  }

  private List<String> args(String ssid, String sec, String pass, int api) throws Exception {
    return Arrays.asList(sh(GuestWifi.connect(ssid, sec, pass, api), "cmd", "for a; do printf '[%s]\\n' \"$a\"; done").trim().split("\n"));
  }

  @Test public void theConnectCommandPerVersion() throws Exception {
    assertEquals(Arrays.asList("[wifi]", "[connect-network]", "[Home-3F7A]", "[wpa2]", "[1234567890]"), args("Home-3F7A", WifiSet.WPA2, "1234567890", 30));
    for (int api : new int[] {31, 33, 34, 36})
      assertEquals(Arrays.asList("[wifi]", "[connect-network]", "[Home-3F7A]", "[wpa2]", "[1234567890]", "[-r]", "[none]"), args("Home-3F7A", WifiSet.WPA2, "1234567890", api));
    assertEquals(Arrays.asList("[wifi]", "[connect-network]", "[Home-3F7A]", "[open]", "[-r]", "[none]"), args("Home-3F7A", WifiSet.OPEN, "1234567890", 34));
  }

  @Test public void anyNameReachesTheCommandUnchanged() throws Exception {
    for (String n : new String[] {"我的 家", "it's \"mine\"", "$(reboot)`x`\\n", "-x", "a  b;c&d|e*?", "咖啡馆５Ｇ"}) {
      assertNull(n, WifiSet.badName(n));
      assertEquals("[" + n + "]", args(n, WifiSet.WPA2, "p'a\"s$s w\\d", 34).get(2));
      assertEquals("[p'a\"s$s w\\d]", args(n, WifiSet.WPA2, "p'a\"s$s w\\d", 34).get(4));
      assertTrue(sh(GuestWifi.meterScript(n, true), "cmd", "for a; do printf '[%s]\\n' \"$a\"; done").contains("[" + n + "]\n[true]"));
    }
  }

  @Test public void theLookScriptReadsARealLookingPhone() throws Exception {
    String ip = "case \"$*\" in *'addr show wlan0') echo '5: wlan0: <UP> mtu 1500'; echo '    inet 192.168.127.2/24 brd 192.168.127.255 scope global wlan0';;\n"
        + "*'route get'*) echo '1.1.1.1 via 192.168.127.1 dev wlan0 table 1005 src 192.168.127.2 uid 0'; echo '    cache';; *) exit 1;; esac";
    String cmd = "case \"$2\" in status) echo 'Wifi is enabled'; echo 'Wifi is connected to \"我的 家\"'\n"
        + "echo 'NetworkCapabilities: [ Transports: WIFI Capabilities: NOT_METERED&INTERNET&NOT_RESTRICTED&TRUSTED&VALIDATED LinkUpBandwidth>=1Kbps]';;\n"
        + "list-networks) echo 'Network Id      SSID                         Security type'; printf '%-12d %-32s %-4s\\n' 0 '我的 家' wpa2-psk 7 'AndroidWifi' open; esac";
    GuestWifi.Look l = GuestWifi.Look.of(sh(GuestWifi.LOOK, "ip", ip, "cmd", cmd, "settings", "[ $3 = wifi_on ] && echo 1 || echo 0", "dumpsys", "exit 0"));
    assertFalse(l.ifs.isEmpty());
    assertTrue(l.v.toString(), l.good() && l.valid());
    assertEquals(Boolean.FALSE, l.metered());
    assertEquals("{0=我的 家, 7=AndroidWifi}", l.saved.toString());
    GuestWifi.Look q = GuestWifi.Look.of(sh(GuestWifi.GLANCE, "ip", ip, "cmd", "exit 1", "settings", "exit 1", "dumpsys", "exit 1"));
    assertEquals("{addr.wlan0=192.168.127.2, dev=wlan0}", q.v.toString());
    q = GuestWifi.Look.of(sh(GuestWifi.GLANCE, "ip", ip.replace("dev wlan0 table 1005", "dev tun0 table 1040")));
    assertTrue(q.v.toString(), q.good() && q.vpn() && !q.wired());
    for (String d : new String[] {"", "eth2", "lo", "dummy0"}) {
      q = GuestWifi.Look.of("addr.wlan0=192.168.127.2\naddr.eth2=192.168.127.2\ndev=" + d);
      assertFalse(d, q.good());
      assertEquals(d, d.equals("eth2"), q.wired());
    }
    // 只问一句的那条：认出来的和完整的一样，手机上的 sh 是 mksh
    for (String sh : new String[] {"sh", "mksh"}) {
      if (sh.equals("mksh") && !new File("/usr/bin/mksh").exists()) continue;
      shell = sh;
      GuestWifi.Look s = GuestWifi.Look.of(sh(GuestWifi.STATUS, "cmd", cmd));
      assertEquals(sh, "{up=1, caps=" + l.get("caps") + "}", s.v.toString());
      assertTrue(s.valid());
      assertEquals("一行里两个 Capabilities 都不认错", "{up=1}", GuestWifi.Look.of(sh(GuestWifi.STATUS, "cmd", "echo 'Wifi is connected to x'; echo 'NetworkCapabilities: [ x ]'")).v.toString());
      assertEquals("{}", GuestWifi.Look.of(sh(GuestWifi.STATUS, "cmd", "echo 'Wifi is enabled'; echo 'Wifi is not connected'")).v.toString());
      assertEquals("{}", GuestWifi.Look.of(sh(GuestWifi.STATUS, "cmd", "exit 1")).v.toString());
    }
    shell = "sh";
    // 路由表看不了：改问 dumpsys
    String ds = "echo 'Active default network: 101'; echo '  NetworkAgentInfo{network{100}  lp{{InterfaceName: eth1 x}}'; echo '  NetworkAgentInfo{network{101}  lp{{InterfaceName: wlan0 LinkAddresses: []}}'";
    l = GuestWifi.Look.of(sh(GuestWifi.LOOK, "ip", "exit 1", "cmd", "exit 1", "settings", "echo 0", "dumpsys", ds));
    assertEquals("wlan0", l.get("dev"));
    assertFalse(l.good() || l.valid());
    assertNull(l.metered());
  }

  // ---- 设置 ----

  @Test public void defaultsPerSystem() {
    assertTrue(WifiSet.byDefault(true, false, 0));
    assertTrue(WifiSet.byDefault(false, true, 34) && WifiSet.byDefault(false, true, 36));
    assertFalse(WifiSet.byDefault(false, true, 33) || WifiSet.byDefault(false, false, 36) || WifiSet.byDefault(false, false, 0));
    WifiSet w = WifiSet.fresh();
    assertTrue(w.wanted(true, 0));
    assertFalse(w.wanted(false, 33));
    w.mode = WifiSet.ON;
    assertTrue(w.wanted(false, 30));
    assertFalse("安卓 10 没有这个命令", w.wanted(true, 29));
    w.mode = WifiSet.ETH;
    assertFalse(w.wanted(true, 0));
  }

  @Test public void freshOnesLookRight() {
    java.util.Set<String> names = new java.util.HashSet<>();
    for (int i = 0; i < 300; i++) {
      WifiSet w = WifiSet.fresh();
      names.add(w.ssid + w.bssid);
      assertTrue(w.ssid, w.ssid.matches("Home-[0-9A-F]{4}"));
      assertTrue(w.pass, w.pass.matches("\\d{10}"));
      assertTrue(w.bssid, WifiSet.goodBssid(w.bssid));
      assertEquals(2, Integer.parseInt(w.bssid.substring(0, 2), 16) & 3);
      String was = w.bssid;
      w.bssidApart(was);
      assertNotEquals(was, w.bssid);
    }
    assertEquals(300, names.size());
  }

  @Test public void badNamesAndPasswords() {
    for (String s : new String[] {"", " a", "a ", "a\nb", "一二三四五六七八九十一", "123456789012345678901234567890123", "\ud800"}) assertNotNull(s, WifiSet.badName(s));
    for (String s : new String[] {"1234567", "密码密码密码密码", "a\tbcdefgh", new String(new char[64]).replace('\0', 'a')}) assertNotNull(s, WifiSet.badPass(s));
    assertNull(WifiSet.badPass("12345678"));
    // 打码会把日志自己的标记也遮掉的名字
    for (String s : new String[] {"Wi-Fi", "网络", "init", "虚拟机", "wlan0", "android"}) assertNotNull(s, WifiSet.badName(s));
    for (String s : new String[] {"Home", "ice", "我家", "init-5G", "Wi-Fi 2", "a", "on"}) assertNull(s, WifiSet.badName(s));
  }

  @Test public void theFileIsCheckedWhenRead() throws Exception {
    WifiSet w = WifiSet.fresh();
    w.ssid = "我家";
    w.meter = WifiSet.KEEP;
    w.mode = WifiSet.ETH;
    w.failed("原因", 9, false);
    w.keepPast();
    assertEquals(w.json().toString(), w.copy().json().toString());
    WifiSet x = WifiSet.load(new JSONObject("{\"ssid\":\"a\\nb\",\"pass\":\"1\",\"bssid\":\"01:00:00:00:00:00\",\"mode\":\"x\",\"sec\":1,\"meter\":null,\"fails\":99,\"had\":\"\\u0001\"}"));
    assertTrue(x.ssid.startsWith("Home-") && WifiSet.goodBssid(x.bssid) && WifiSet.badPass(x.pass) == null);
    assertEquals("", x.mode + x.had);
    assertEquals(WifiSet.WPA2 + WifiSet.PHONE + WifiSet.TRIES, x.sec + x.meter + x.fails);
    assertTrue(WifiSet.load(new JSONObject()).ssid.startsWith("Home-"));
  }

  @Test public void theKernelGetsTheNameInHex() {
    WifiSet w = WifiSet.fresh();
    w.ssid = "我 A";
    w.sec = WifiSet.OPEN;
    assertEquals(Arrays.asList("um_wifi.ssid=e6889120" + "41", "um_wifi.bssid=" + w.bssid, "um_wifi.sec=0"), w.args());
  }

  @Test public void theMaskHidesNamesInEveryForm() throws Exception {
    WifiSet w = WifiSet.fresh();
    String first = w.ssid;
    w.keepPast();
    w.ssid = "我的 家";
    Identity.Mask m = Identity.Mask.of(Identity.legacy("vm1"), w.secrets());
    String line = "Kernel command line: vec0:transport=bess,wifi=1 " + String.join(" ", w.args()) + "\nwpa: \"我的 家\" " + w.bssid.toUpperCase() + " psk " + w.pass + " old " + first;
    String h = m.hide(line);
    String wpa = "wlan0: Trying to associate with SSID '\\xe6\\x88\\x91\\xe7\\x9a\\x84 \\xe5\\xae\\xb6'";
    assertFalse(m.hide(wpa), m.hide(wpa).contains("\\x"));
    assertFalse(m.hide(wpa.toUpperCase().replace("\\X", "\\x")).contains("\\x"));
    assertEquals("a\\\"b\\\\c", WifiSet.escaped("a\"b\\c", false));
    for (String s : new String[] {w.ssid, WifiSet.hex(w.ssid), w.bssid, w.bssid.toUpperCase(), w.pass, first}) assertFalse(s + " 还在：" + h, h.contains(s));
    assertTrue(h.contains("um_wifi.sec=1") && h.contains("wifi=1"));
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    java.io.OutputStream s = m.stream(o);
    s.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    s.flush();
    assertFalse(o.toString("UTF-8").contains("我的 家"));
    w = WifiSet.fresh();
    w.ssid = "a";
    assertEquals("一个字母的名字不遮，不然满篇都是", "a cat", Identity.Mask.of(Identity.legacy("vm1"), w.secrets()).hide("a cat"));
  }

  @Test public void theCheckSaysWhatIsWrong() throws Exception {
    Guest g = new Guest();
    GuestWifi w = boot(g);
    assertEquals(SelfCheck.OK, w.check()[0]);
    g.up = false;
    assertEquals(SelfCheck.FAIL, w.check()[0]);
    g.wlan = false;
    assertEquals(SelfCheck.FAIL, w.check()[0]);
    g = new Guest();
    g.connectWorksAt = 99;
    w = boot(g);
    assertEquals(SelfCheck.WARN, w.check()[0]);
    assertTrue((String) w.check()[1], ((String) w.check()[1]).contains("以太网，拿到了地址"));
    assertNull("没连上、用着以太网：没网另有原因", w.noNet());
  }

  /** 上不了网时自检要问的：只有你关的、还在连的才算在 Wi-Fi 头上 */
  @Test public void noNetworkBecauseOfWifi() throws Exception {
    Guest g = new Guest();
    GuestWifi w = boot(g);
    assertNull(w.noNet());
    g.up = false;
    assertNull("自己断了是故障", w.noNet());
    g.on = false;
    assertEquals(SelfCheck.SKIP, w.noNet()[0]);
    assertTrue((String) w.noNet()[1], ((String) w.noNet()[1]).contains("是你关的"));
    g.on = true;
    w.state = GuestWifi.State.JOINING;
    assertEquals(SelfCheck.WARN, w.noNet()[0]);
  }

  /** 正在滑的时候，定时看的那几眼往后让；手机换了网络的不让 */
  @Test public void theTimedLookWaitsForTheFinger() throws Exception {
    Guest g = new Guest();
    long[] at = {0};
    g.slideFrom = 50_000;
    g.slideTo = 90_000;
    g.later.put(89_000L, () -> at[0] = g.ran.size());
    g.later.put(20_000L, () -> at[0] = -g.ran.size());
    int[] mid = {0};
    g.later.put(45_000L, () -> mid[0] = g.ran.size());
    GuestWifi w = boot(g);
    assertEquals(GuestWifi.State.OK, w.state);
    assertFalse("60 秒那次撞上了", g.heldAt.isEmpty());
    assertEquals("滑的时候一条命令也没跑", mid[0], at[0]);
    assertTrue("滑完了照看", g.ran.size() > at[0]);
  }

  @Test public void theDigestKeepsTheLastWord() {
    List<String> log = Arrays.asList("[   0.1] um_wifi: an imitation: WPA2, 866 Mbit/s, -48 dBm", "[  30.0] um_wifi: connected", GuestWifi.TAG + "这次开机用 Wi-Fi", GuestWifi.TAG + "已连上，地址 192.168.127.2",
        "自检 ⚠ Wi-Fi 连接：没连上 Wi-Fi，现在用的是以太网，拿到了地址");
    String d = LogDigest.digest(log, "dev", VmEngine.ERR_LINE);
    assertTrue(d, d.contains("um_wifi: connected") && d.contains("Wi-Fi：已连上"));
    assertFalse(d, LogDigest.digest(new ArrayList<>(), "dev", VmEngine.ERR_LINE).contains("um_wifi"));
  }

  /** 助手调的就是这两个方法，参数顺序也对 */
  @Test public void theHelperAsksToKeepTheActiveNetwork() throws Exception {
    List<String> got = new ArrayList<>();
    com.xycs.vmclip.KeepNetProbe.run(got);
    assertEquals(Arrays.asList("net7 true true"), got);
  }
}
