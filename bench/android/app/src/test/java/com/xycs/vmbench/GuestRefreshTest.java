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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 换刷新率：脚本真的在 sh 里跑，settings / dumpsys / service 是假的，照安卓 14 的规矩：
 * 有 min 和 peak 之间的模式才换（没有就是 60），用过 1035 以后不理设置，1035 给个不存在的编号就放手。
 */
public class GuestRefreshTest {
  private static final float[] P120 = {60, 90, 120};
  private GuestKit k;
  private GuestRefresh g;
  private volatile Object session = new Object();
  private volatile String busy;
  private volatile IOException broken;
  private volatile long skew;
  private volatile int runs, dieAfter;
  private volatile boolean inRun;
  /** {@link GuestRefresh#ADOPT_PREF}。{@link GuestRefreshOldWayTest} 关着它把这里的全跑一遍 */
  boolean adopt = true;
  private final List<String> notes = Collections.synchronizedList(new ArrayList<>()), vsync = Collections.synchronizedList(new ArrayList<>());
  private final Map<String, Integer> next = new HashMap<>();

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    String b = k.base.getPath();
    k.put("modes", "0 60\n1 90\n2 120\n");
    k.put("min", "0");
    k.put("peak", "0");
    k.fake("sleep", ":");
    k.fake("settings", "[ \"$1 $2 $3 $4\" = 'put --user 0 system' ] || exit 9\necho \"$5=$6\" >>" + k.calls + "\n[ -f " + b + "/deaf ] || echo $6 >" + b + "/${5%_refresh_rate}");
    k.fake("service", "[ \"$1 $2 $3 $4\" = 'call SurfaceFlinger 1035 i32' ] || exit 9\necho \"1035 $5\" >>" + k.calls
        + "\n[ -f " + b + "/no1035 ] && exit 0\nif grep -q \"^$5 \" " + b + "/modes; then echo $5 >" + b + "/door; else rm -f " + b + "/door; fi");
    k.fake("dumpsys", "cd " + b + "\nread mn <min; read pk <peak; hz=60\n"
        + "while read id r; do [ $r -ge $mn ] && [ $r -le $pk ] && { hz=$r; break; }; done <modes\n"
        + "[ -f door ] && hz=$(sed -n \"s/^$(cat door) //p\" modes)\n[ -f stuck ] && hz=$(cat stuck)\n"
        + "case \"$1 $2\" in 'SurfaceFlinger --latency') echo $((1000000000 / hz)); echo '0 0 0';;\n"
        + "'SurfaceFlinger ') echo '  displayModes:'; while read id r; do echo \"    {id=$id, hwcId=$((id + 7)), resolution=1080x2400, refreshRate=$r.00 Hz, dpi=160.00x160.00, group=0}\"; done <modes;;\n"
        + "'display ') echo \"    mActiveSfDisplayMode=DisplayMode{id=0}\"; echo \"  mActiveRenderFrameRate=$([ -f render ] && cat render || echo $hz.000004)\";; esac");
    g = new GuestRefresh(new GuestRefresh.Guest() {
      @Override public Object session() { return session; }
      @Override public String busy() { return busy; }

      @Override public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        inRun = true;
        runs++;
        try {
          return sh(script);
        } finally {
          inRun = false;
        }
      }

      private GuestShell.Res sh(String script) throws IOException {
        if (broken != null) throw broken;
        if (dieAfter > 0 && runs > dieAfter) throw new IOException("断了");
        try {
          File cmd = new File(k.base, "cmd.sh"), out = new File(k.base, "out"), err = new File(k.base, "err");
          Files.write(cmd.toPath(), script.getBytes(StandardCharsets.UTF_8));
          ProcessBuilder pb = new ProcessBuilder(GuestKit.TOOLS != null ? GuestKit.TOOLS + "/sh" : "sh", cmd.getPath());
          pb.environment().put("PATH", k.bin + ":" + (GuestKit.TOOLS != null ? GuestKit.TOOLS + ":" : "") + System.getenv("PATH"));
          int rc = pb.redirectOutput(out).redirectError(err).start().waitFor();
          assertEquals("脚本不该有报错", "", new String(Files.readAllBytes(err.toPath()), StandardCharsets.UTF_8));
          return new GuestShell.Res(rc, Files.readAllBytes(out.toPath()), new byte[0]);
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
    }, new GuestRefresh.Host() {
      @Override public long now() { return System.nanoTime() / 1_000_000 + skew; }
      @Override public void vsync(int hz) { vsync.add("" + hz); }
      @Override public void note(String msg) { notes.add(msg); }
      @Override public void next(String vm, int hz) { next.put(vm, hz); }
      @Override public void changed() {}
    });
    g.retryMs = g.busyMs = g.firstRetryMs = 5;
  }

  @After public void tearDown() {
    session = null;
    k.close();
  }

  private void boot(int setting) {
    g.boot("a", setting, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.patched(true);
  }

  private interface Cond {
    boolean ok() throws Exception;
  }

  private void until(Cond c) throws Exception {
    for (int i = 0; i < 1000 && !c.ok(); i++) Thread.sleep(10);
    assertTrue(notes + " " + vsync + " " + k.calls(), c.ok());
  }

  private String set() throws Exception {
    return (new String(Files.readAllBytes(new File(k.base, "min").toPath())) + "/" + new String(Files.readAllBytes(new File(k.base, "peak").toPath()))).replace("\n", "");
  }

  @Test public void aDirtyDiskIsPutRightFirst() throws Exception {
    k.put("min", "120");  // 上次没关好
    k.put("peak", "120");
    boot(0);
    assertEquals(0, g.view(true).switches);
    g.booted();
    until(() -> set().equals("60/60"));
    assertEquals("min_refresh_rate=60\npeak_refresh_rate=60\n", k.calls());
    assertEquals("画面没开着：不用说", 0, notes.size());
    assertEquals(60, g.hz());
  }

  @Test public void upAndDown() throws Exception {
    boot(120);
    g.phone(P120, 120, true);
    Thread.sleep(50);
    assertEquals("没到桌面不动", 0, runs);
    assertEquals(120, g.hint());
    g.booted();
    until(() -> g.hz() == 120);
    until(() -> notes.size() == 1);
    assertEquals("屏幕刷新率：虚拟机换到 120 Hz", notes.get(0));
    assertEquals("升的时候先放上限", "peak_refresh_rate=120\nmin_refresh_rate=120\n", k.calls());
    assertEquals("升之前就要告诉渲染器", "120", vsync.get(0));
    assertTrue(g.beforePowerOff().contains("min_refresh_rate 60"));
    new File(k.base, "calls").delete();
    vsync.clear();
    g.setting(60);
    until(() -> g.hz() == 60);
    until(() -> notes.size() == 2);
    assertEquals("降的时候先放下限", "min_refresh_rate=60\npeak_refresh_rate=60\n", k.calls());
    assertEquals("[60]", vsync.toString());
    assertEquals(60, g.hint());
    assertEquals("", g.beforePowerOff());
    assertEquals(2, g.view(true).switches);
  }

  @Test public void autoWaitsForAStablePhone() throws Exception {
    boot(0);
    g.phone(P120, 60, false);
    g.booted();
    until(() -> runs == 1);
    g.phone(P120, 120, true);
    assertEquals(120, g.hint());
    Thread.sleep(300);
    assertEquals(60, g.hz());
    until(() -> g.hz() == 120);  // 真的 1.5 秒
    g.phone(P120, 60, true);
    skew += 10_000;
    g.phone(P120, 60, true);
    until(() -> g.hz() == 60);
    assertEquals("要的一直是最高的", 120, g.hint());
  }

  @Test public void theBackdoorWhenSettingsDoNothing() throws Exception {
    k.put("deaf", "");
    boot(90);
    g.phone(P120, 60, true);
    g.booted();
    until(() -> g.hz() == 90);
    assertTrue(k.calls(), k.calls().endsWith("1035 1\n"));
    until(() -> notes.size() == 1);
    assertTrue(notes.get(0).contains("设置不管用"));
    // 下一次先让它放手，不然设置永远不管用
    new File(k.base, "deaf").delete();
    new File(k.base, "calls").delete();
    g.setting(120);
    until(() -> g.hz() == 120);
    assertEquals("1035 -1\npeak_refresh_rate=120\nmin_refresh_rate=120\n", k.calls());
  }

  @Test public void aFailureIsSaidOnce() throws Exception {
    k.put("stuck", "60");
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> notes.size() == 1);
    assertEquals("屏幕刷新率：没换成 120 Hz，还是 60 Hz：虚拟机有这个模式，但系统没换过去", notes.get(0));
    assertEquals("设置放回实际的", "60/60", set());
    assertEquals(60, g.hz());
    assertEquals("渲染器也放回去", "60", vsync.get(vsync.size() - 1));
    int n = runs;
    for (int i = 0; i < 5; i++) g.phone(P120, i % 2 == 0 ? 60 : 120, true);
    Thread.sleep(100);
    assertEquals("不再试", n, runs);
    assertTrue(RefreshRate.text(g.view(true)).contains("没换成"));
    // 改了设置就再试
    new File(k.base, "stuck").delete();
    g.setting(90);
    until(() -> g.hz() == 90);
    assertNull(g.view(true).problem);
  }

  @Test public void aModeTheGuestDoesNotHave() throws Exception {
    k.put("modes", "0 60\n");
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> notes.size() == 1);
    assertTrue(notes.get(0), notes.get(0).contains("没有 120 Hz 的模式（只有 60）"));
  }

  @Test public void lowPowerInTheGuestIsNotSuccess() throws Exception {
    k.put("render", "60.0");
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> notes.size() == 1);
    assertTrue(notes.get(0), notes.get(0).contains("省电模式"));
  }

  @Test public void aLostCommandIsTriedTwice() throws Exception {
    broken = new IOException("等太久没回话");
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> notes.size() == 1);
    assertEquals(2, runs);
    assertTrue(notes.get(0).contains("等太久没回话"));
  }

  /** 手机的事件会叫醒检查，但不能把「隔一会儿再试」提前用掉；回到画面时可以重新来 */
  @Test public void aRetryIsNotUsedUpByPhoneEvents() throws Exception {
    g.retryMs = 400;
    broken = new IOException("等太久没回话");
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> runs == 1);
    for (int i = 0; i < 5; i++) {
      g.phone(P120, i % 2 == 0 ? 60 : 120, true);
      Thread.sleep(20);
    }
    assertEquals(1, runs);
    broken = null;
    until(() -> g.hz() == 120);
    assertEquals(2, runs);

    broken = new IOException("等太久没回话");
    g.retryMs = 5;
    g.setting(90);
    until(() -> notes.size() == 2);
    assertEquals(4, runs);
    g.phone(P120, 120, false);
    g.phone(P120, 120, true);
    until(() -> runs == 6);
    Thread.sleep(50);
    assertEquals("同一个原因不说第二遍", 2, notes.size());
    broken = null;
    g.phone(P120, 120, false);
    g.phone(P120, 120, true);
    until(() -> g.hz() == 90);
  }

  /** 开机就是 120 的：系统默认只按 60 画，设置要写上 */
  @Test public void aRateFixedAtBootIsReallyUsed() throws Exception {
    for (int how : new int[] {RefreshRate.REBOOT, RefreshRate.FIXED}) {
      session = new Object();
      new File(k.base, "calls").delete();
      runs = 0;
      k.put("modes", "0 120\n");
      k.put("min", "0");
      k.put("peak", "0");
      k.put("stuck", "120");
      k.put("render", "60.000004");
      k.fake("sleep", "echo 120.00001 >" + k.base.getPath() + "/render");  // 过一会儿才生效
      g.boot("a", 0, RefreshRate.table(P120), how, 120);
      g.booted();
      until(() -> set().equals("120/120"));
      until(() -> runs == 1);
      g.phone(P120, 120, true);
      Thread.sleep(100);
      assertEquals("只写一次", 1, runs);
      assertNull(g.view(true).problem);
      assertEquals(120, g.hz());
      assertTrue(g.beforePowerOff().contains("peak_refresh_rate 60"));
    }
    assertEquals(0, notes.size());
  }

  @Test public void waitsWhileBusyAndForgetsADeadSession() throws Exception {
    busy = "正在测流畅度";
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    Thread.sleep(100);
    assertEquals(0, runs);
    busy = null;
    until(() -> g.hz() == 120);
    session = null;
    g.setting(60);
    Thread.sleep(100);
    assertEquals(1, runs);
  }

  @Test public void unpatchedWaitsForAReboot() throws Exception {
    g.boot("a", 0, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.patched(false);
    g.booted();
    g.phone(P120, 120, true);
    skew += 5000;
    g.setting(90);
    until(() -> Integer.valueOf(90).equals(next.get("a")));
    assertEquals("一条命令都不发", 0, runs);
    assertEquals("不为用不上的刷新率费电", 0, g.hint());
    assertTrue(RefreshRate.text(g.view(true)).contains("重启虚拟机后生效"));
    assertEquals(SelfCheck.WARN, g.test()[0]);
    // 下一次开机就是 90
    g.boot("a", 90, RefreshRate.table(P120), RefreshRate.REBOOT, 90);
    g.booted();
    until(() -> vsync.contains("90"));
    assertEquals(90, g.hint());
    assertEquals(90, g.hz());
  }

  @Test public void theSelfCheck() throws Exception {
    boot(0);
    g.booted();
    until(() -> runs == 1);
    Object[] r = g.test();
    assertEquals(r[1] + "", SelfCheck.OK, r[0]);
    assertEquals("60 Hz 换到 120 Hz，停住 3 秒没变，又换回来了", r[1]);
    assertEquals("60/60", set());
    assertEquals(60, g.hz());
    assertEquals("60", vsync.get(vsync.size() - 1));
    k.put("stuck", "60");
    r = g.test();
    assertEquals(SelfCheck.FAIL, r[0]);
    assertEquals(60, g.hz());
    // 换过去以后命令断了：照实记着 120，不装作换回来了
    new File(k.base, "stuck").delete();
    int n = runs;
    dieAfter = n + 1;
    try {
      g.test();
      org.junit.Assert.fail();
    } catch (IOException e) {
      assertEquals("断了", e.getMessage());
    }
    assertEquals(120, g.hz());
    assertEquals("120", vsync.get(vsync.size() - 1));
    dieAfter = 0;
    assertFalse(((String) r[1]).isEmpty());
    g.boot("a", 0, new int[] {60}, RefreshRate.LIVE, 60);
    assertEquals(SelfCheck.SKIP, g.test()[0]);
  }

  // ---- 厂商系统（一加安卓 16）：自己另有一套换刷新率的 ----

  /**
   * 假的一加：合成服务听最后一个说话的（min / peak 变了时 DisplayModeDirector 说一次，没变就不说；切换应用时 {@link #boost} 直接说）。
   * 厂商那个设置一变，它自己把 peak 写成 120、把大于 60 的 min 清掉。没关掉省帧、画面不动（idle）时按 60 画，屏幕的模式不变，--latency 说的是按多少画。
   */
  private void maker() throws Exception {
    String b = k.base.getPath();
    k.put("sf", "0 120");
    k.put("dmd", "0 120");
    k.put("peak", "120");
    k.fake("settings", "cd " + b + "\n[ \"$2 $3\" = '--user 0' ] || exit 9\nf=$5\n[ $4 = system ] && f=${5%_refresh_rate}\n"
        + "case $1 in get) cat $f 2>/dev/null || echo null; exit;; delete) rm -f $f; echo \"-$5\" >>" + k.calls + ";;\n"
        + "put) echo \"$5=$6\" >>" + k.calls + "; old=$(cat $f 2>/dev/null); echo $6 >$f; [ $4 = global ] && exit;; esac\n"
        + "if [ $5 = oplus_customize_screen_refresh_rate ] && [ \"$old\" != \"$6\" ]; then echo 120.0 >peak; [ $(cat min) -gt 60 ] && echo 0 >min; fi\n"
        + "n=\"$(cat min) $(cat peak)\"; n=${n%.0}; [ \"$n\" = \"$(cat dmd)\" ] || { echo \"$n\" >dmd; echo \"$n\" >sf; }\nexit 0");
    k.fake("dumpsys", "cd " + b + "\necho \"$*\" >>asked\nread mn pk <sf; hz=60\n[ -f always ] && read mn pk <always\n"
        + "[ -f app90 ] && case \"$(cat oplus_customize_screen_refresh_rate 2>/dev/null)\" in ''|0) mn=90 pk=90;; esac\n"
        + "while read id r; do [ $r -ge $mn ] && [ $r -le $pk ] && hz=$r; done <modes\n"
        + "r=$hz; [ -f idle ] && [ \"$(cat settings_shutdown_adfr_oti 2>/dev/null)\" != 1 ] && r=60\n[ -f half ] && r=60\n"
        + "case \"$1 $2\" in 'SurfaceFlinger --latency') echo $((1000000000 / r));;\n"
        + "'SurfaceFlinger --displays') echo '    Display 4619827259835644672'; echo \"        renderRate=$r.00 Hz\"; echo \"        activeMode={fps=$r.00 Hz, modePtr={id=$((120 - hz)), vsyncRate=$hz.00 Hz, peakRefreshRate=$hz.00 Hz}}\";;\n"
        + "'display ') echo \"  mActiveRenderFrameRate=$r.000004\"; [ -f late ] && { rm late; echo 120.0 >peak; echo '60 120' >dmd; echo '60 120' >sf; };; esac\nexit 0");
  }

  private String read(String f) throws Exception {
    File x = new File(k.base, f);
    return x.exists() ? new String(Files.readAllBytes(x.toPath()), StandardCharsets.UTF_8).trim() : null;
  }

  /** 切换应用：厂商那个设置不是 60 时，绕过上面两个设置直接换到 120 */
  private void boost() throws Exception {
    if (!"2".equals(read("oplus_customize_screen_refresh_rate"))) k.put("sf", "120 120");
  }

  private void bootMaker(int setting, boolean pin) throws Exception {
    g.boot("a", setting, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.maker(pin, adopt);
    g.patched(true);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> runs == 1);
    until(() -> g.view(true).problem == null && idle());
    // 开机时系统在 120、我们以为是 60：换过去要说一声。单独测（aBootThatWasNotAt60IsTold），别的测试不数它
    notes.removeIf(s -> s.contains("（系统本来在 "));
  }

  /** 后台那个线程闲下来了：换和看都在它上面 */
  private boolean idle() throws Exception {
    int n = runs;
    Thread.sleep(80);
    return n == runs && !inRun;
  }

  /** 过了 ms 以后看一眼 */
  private void look(long ms) throws Exception {
    look(ms, 120);
  }

  private void look(long ms, float phone) throws Exception {
    int n = runs;
    skew += ms;
    g.phone(P120, phone, true);
    until(() -> runs > n && idle());
  }

  @Test public void aMakersSystemIsPinned() throws Exception {
    maker();
    k.put("idle", "");
    bootMaker(60, true);
    assertEquals("60/60", set());
    assertEquals("2", read("oplus_customize_screen_refresh_rate"));
    assertEquals("1", read("settings_shutdown_adfr_oti"));
    assertEquals("原来的记下来", "null,null", read("vmbench_fps_was"));
    boost();
    look(6000);
    assertEquals("60 60", read("sf"));
    assertEquals(60, g.hz());
    assertEquals(notes + "", 0, notes.size());
    assertTrue(RefreshRate.digest(g.view(true)), RefreshRate.digest(g.view(true)).contains("；厂商系统锁定开，系统实际 屏幕 60 画 60\n"));
    // 三档都换得了；画面不动也不掉到 60
    int[][] to = {{120, 3}, {90, 1}, {60, 2}};
    for (int[] t : to) {
      g.setting(t[0]);
      until(() -> g.hz() == t[0] && set().equals(t[0] + "/" + t[0]));
      assertEquals("" + t[1], read("oplus_customize_screen_refresh_rate"));
      until(this::idle);
      look(6000);
      assertFalse(g.view(true).off());
      assertEquals(t[0], g.view(true).paint);
    }
    assertEquals("null,null", read("vmbench_fps_was"));
    assertEquals(notes + "", 3, notes.size());
    assertEquals("0 次自己换", 0, g.view(true).drifts);
  }

  /** 屏幕在 120、只按 60 画：--latency 说 60，不能当成换到了 60 */
  @Test public void halfPaintedIsNotSuccess() throws Exception {
    maker();
    k.put("always", "120 120");
    k.put("half", "");
    g.boot("a", 60, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.maker(true, adopt);
    g.patched(true);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> g.view(true).problem != null && idle());
    assertEquals("照实际的来", 120, g.hz());
    assertEquals("120", vsync.get(vsync.size() - 1));
    assertEquals(120, g.hint());
    new File(k.base, "always").delete();
    new File(k.base, "half").delete();
    int n = runs;
    look(6000);
    assertEquals("看着的时候不抢", 120, g.hz());
    assertEquals(n + 1, runs);
    g.phone(P120, 120, false);  // 离开再回来：重新试
    skew += 10_000;
    g.phone(P120, 120, true);
    until(() -> runs > n + 1 && idle());
    assertEquals(60, g.hz());
    assertNull(g.view(true).problem);
  }

  /** 屏幕是 120、只画 60：节拍没错，说一声、改回一次，不当成换掉了，也不跟着走 */
  @Test public void paintingHalfAt120IsToldButNotFollowed() throws Exception {
    maker();
    k.put("half", "");
    bootMaker(120, true);
    assertEquals("屏幕到了就算换成", 120, g.hz());
    assertEquals("120", vsync.get(vsync.size() - 1));
    look(6000);
    assertEquals(notes + "", 2, notes.size());
    assertTrue(notes + "", notes.get(1).contains("以为是 120 Hz，实际屏幕 120 Hz、按 60 帧画"));
    assertTrue(notes + "", notes.get(1).endsWith("，改回来（第 1 次）"));
    int n = runs;
    look(6000);
    look(40_000);
    look(200_000);
    assertEquals("以后只看不改", n + 3, runs);
    assertTrue(notes + "", notes.get(2).endsWith("，屏幕没变，不管它"));
    assertEquals("一直这样只说一次", 3, notes.size());
    assertEquals(2, g.view(true).drifts);
    assertEquals(120, g.hz());
    assertEquals(120, g.hint());
    assertNull(g.view(true).problem);
  }

  /** 自动：跟着手机到 120；手机省电、发热降到 60，系统自己的设置和渲染器一起降，恢复了一起升 */
  @Test public void aMakersSystemFollowsThePhoneOnAuto() throws Exception {
    maker();
    bootMaker(0, true);
    assertEquals("向手机要最高的", 120, g.hint());
    assertEquals(120, g.hz());
    int[][] to = {{60, 2}, {120, 3}};
    for (int[] t : to) {
      skew += 20_000;
      g.phone(P120, t[0], true);
      skew += 20_000;
      g.phone(P120, t[0], true);
      until(() -> g.hz() == t[0] && idle());
      assertEquals(t[0] + "/" + t[0], set());
      assertEquals(t[0] + " " + t[0], read("sf"));
      assertEquals("" + t[1], read("oplus_customize_screen_refresh_rate"));
      assertEquals("" + t[0], vsync.get(vsync.size() - 1));
      assertEquals(120, g.hint());
      boost();
      look(6000, t[0]);
      assertFalse(g.view(true).off());
    }
    assertEquals(0, g.view(true).drifts);
  }

  /** 改不回来、跟着系统在 120 上，手机却降到了 60：再试一次 */
  @Test public void followingGivesWayWhenThePhoneDrops() throws Exception {
    maker();
    bootMaker(90, true);
    k.put("always", "120 120");
    for (int i = 0; i <= GuestRefresh.FIX_MAX && g.view(true).problem == null; i++) look(6000);
    assertEquals(120, g.hz());
    assertTrue(g.view(true).problem != null);
    int n = runs;
    g.phone(P120, 120, true);
    Thread.sleep(50);
    assertEquals("手机没变就不动", n, runs);
    g.setting(0);  // 换成自动，手机给 120：正好
    until(() -> g.view(true).problem == null && idle());
    g.setting(90);
    until(() -> g.view(true).problem != null && idle());
    new File(k.base, "always").delete();
    g.phone(new float[] {60}, 60, true);
    until(() -> g.hz() == 60 && idle());
    assertNull(g.view(true).problem);
    assertEquals("60 60", read("sf"));
  }

  /** 厂商写 peak 写得晚，盖掉了我们的 */
  @Test public void aLatePeakIsPutRight() throws Exception {
    maker();
    k.put("late", "");
    bootMaker(60, true);
    assertEquals("60/60", set());
    assertEquals("60 60", read("sf"));
  }

  @Test public void aDriftIsSeenAndPutBack() throws Exception {
    maker();
    bootMaker(60, true);
    k.put("sf", "120 120");  // 不知道谁换的
    k.put("idle", "");
    k.put("settings_shutdown_adfr_oti", "0");
    look(6000);
    assertEquals(2, notes.size());
    assertEquals("屏幕刷新率：系统自己换了：以为是 60 Hz，实际屏幕 120 Hz、按 60 帧画（系统里的设置 2/0/60/60），改回来（第 1 次）", notes.get(0));
    assertEquals("屏幕刷新率：虚拟机换到 60 Hz", notes.get(1));
    assertEquals("60 60", read("sf"));
    assertEquals(60, g.hz());
    assertEquals("60", vsync.get(vsync.size() - 1));
    assertEquals(1, g.view(true).drifts);
    look(6000);
    assertEquals(2, notes.size());
    assertFalse(g.view(true).off());
  }

  @Test public void aDriftThatKeepsComingIsFollowed() throws Exception {
    maker();
    bootMaker(60, true);
    for (int i = 0; i < GuestRefresh.FIX_MAX; i++) {
      k.put("sf", "120 120");
      look(6000);
      assertEquals(60, g.hz());
    }
    k.put("sf", "120 120");
    look(6000);
    assertEquals("不抢了，渲染器和手机都跟着", 120, g.hz());
    assertEquals("120", vsync.get(vsync.size() - 1));
    assertEquals(120, g.hint());
    assertTrue(notes + "", notes.get(notes.size() - 1).endsWith("改回过 3 次还是这样，跟着它走"));
    assertTrue(RefreshRate.text(g.view(true)), RefreshRate.text(g.view(true)).contains("系统总是自己换"));
    k.put("sf", "60 60");
    look(400_000);
    assertEquals(60, g.hz());
    assertEquals(60, g.hint());
    assertEquals("60", vsync.get(vsync.size() - 1));
    assertNull(g.view(true).problem);
  }

  @Test public void withoutThePinItIsOnlyReported() throws Exception {
    maker();
    bootMaker(60, false);
    assertEquals("和以前一样只有这两行", "min_refresh_rate=60\npeak_refresh_rate=60\n", k.calls());
    boost();
    int n = vsync.size();
    look(6000);
    look(40_000);
    assertEquals(1, notes.size());
    assertTrue(notes.get(0), notes.get(0).endsWith("（系统里的设置 null/null/60/60）。「厂商系统锁定刷新率」关着，不改它" + (adopt ? "，渲染器跟着它" : "")));
    assertEquals("min_refresh_rate=60\npeak_refresh_rate=60\n", k.calls());
    assertEquals(adopt ? 120 : 60, g.hz());
    assertEquals(adopt ? n + 1 : n, vsync.size());
    assertEquals("手机还是按选的", 60, g.hint());
    assertTrue(RefreshRate.digest(g.view(true)).contains("；厂商系统锁定关，系统实际 屏幕 120 画 120" + (adopt ? "" : "（和上面的不一样）") + "，自己换过 1 次"));
    assertFalse(g.beforePowerOff().contains("oplus"));
  }

  @Test public void turningThePinOffPutsTheMakersSettingsBack() throws Exception {
    maker();
    k.put("oplus_customize_screen_refresh_rate", "1");
    bootMaker(60, true);
    assertEquals("1,null", read("vmbench_fps_was"));
    runs = 0;
    bootMaker(60, false);
    assertEquals("1", read("oplus_customize_screen_refresh_rate"));
    assertNull(read("settings_shutdown_adfr_oti"));
    assertNull(read("vmbench_fps_was"));
    assertEquals("60/60", set());
  }

  /** 看的时候虚拟机没有这种输出（别的版本）、没回话：当没看见，不乱改 */
  @Test public void notKnowingIsNotADrift() throws Exception {
    maker();
    bootMaker(60, true);
    k.fake("dumpsys", ":");
    look(6000);
    broken = new IOException("等太久没回话");
    look(40_000);
    assertEquals(adopt ? "[屏幕刷新率：读不出系统实际的，原文：空的]" : "[]", notes.toString());
    look(130_000);
    assertEquals("只说一次", adopt ? 1 : 0, notes.size());
    assertEquals(60, g.hz());
    assertEquals(0, g.view(true).seen);
  }

  // ---- 厂商系统：跟上实际的（GuestRefresh.ADOPT_PREF） ----

  /** 开着：不锁定。front = 开完机时画面在不在前台 */
  private void bootAdopt(int setting, boolean front) {
    g.boot("a", setting, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.maker(false, true);
    g.patched(true);
    g.phone(P120, front ? 120 : 60, front);
    g.booted();
  }

  /** 显示服务说的（安卓 16 的写法）；合成服务那边什么也读不出 */
  private void onlyDisplay(String mode) throws Exception {
    String b = k.base.getPath(), f = new String(Files.readAllBytes(new File(k.bin, "dumpsys").toPath()), StandardCharsets.UTF_8);
    k.put("mode", mode);
    k.fake("dumpsys", f.substring(f.indexOf('\n') + 1).replace("'SurfaceFlinger --displays')", "'SurfaceFlinger --displays') echo '  activeMode: something new'; exit 0;")
        .replace("'display ') ", "'display ') sed \"s/HZ/$hz/g\" " + b + "/mode; "));
  }

  private static final String SF16 = "    mActiveSfDisplayMode=DisplayMode{id=0, width=1272, height=2772, xDpi=1.0, yDpi=1.0, peakRefreshRate=HZ.00001, vsyncRate=HZ.00001, appVsyncOffsetNanos=0, group=0}\n";

  @Test public void aBootInTheBackgroundIsNotPushedDown() throws Exception {
    maker();
    k.put("sf", "120 120");
    bootAdopt(0, false);
    until(() -> runs == 1 && idle());
    assertEquals("一条写的命令都没有", "", k.calls());
    assertEquals(120, g.hz());
    assertEquals("[120]", vsync.toString());
    assertEquals("[屏幕刷新率：画面不在前台，不改系统的，跟着它实际的 120 Hz]", notes.toString());
    assertTrue(RefreshRate.digest(g.view(true)), RefreshRate.digest(g.view(true)).contains("系统实际 屏幕 120 画 120"));
    assertEquals("还没写过，关机时也不用放回去", "", g.beforePowerOff());
    g.phone(P120, 60, false);
    assertTrue(idle());
    assertEquals("看一次就够", 1, runs);
    // 回到前台：手机那一刻还是 60，等它升上来，不先把系统压下去
    g.phone(P120, 60, true);
    Thread.sleep(200);
    g.phone(P120, 120, true);
    until(() -> set().equals("120/120") && idle());
    assertEquals("peak_refresh_rate=120\nmin_refresh_rate=120\n", k.calls());
    assertFalse(vsync + "", vsync.contains("60"));
    assertEquals(120, g.hz());
  }

  /** 手机一直是 60（省电）：等稳了照样换下去 */
  @Test public void aSlowPhoneStillWins() throws Exception {
    maker();
    k.put("sf", "120 120");
    bootAdopt(0, false);
    until(() -> runs == 1 && idle());
    g.phone(P120, 60, true);
    skew += 10_000;
    g.phone(P120, 60, true);
    until(() -> set().equals("60/60") && idle());
    assertEquals(60, g.hz());
  }

  @Test public void theDisplayServiceKnowsToo() throws Exception {
    for (String mode : new String[] {SF16, "    mActiveSfDisplayMode=DisplayMode{id=0, width=1272, refreshRate=HZ.00001, appVsyncOffsetNanos=0, group=0}\n"}) {
      session = new Object();
      runs = 0;
      vsync.clear();
      maker();
      new File(k.base, "calls").delete();
      onlyDisplay(mode);
      k.put("sf", "120 120");
      bootAdopt(0, false);
      until(() -> runs == 1 && idle());
      assertEquals("[120]", vsync.toString());
      k.put("half", "");
      g.phone(P120, 120, true);
      until(() -> set().equals("120/120") && idle());
      assertNull("屏幕对了就算，画多少另说", g.view(true).problem);
      look(6000);
      assertEquals(120, g.view(true).seen);
      assertEquals(60, g.view(true).paint);
      new File(k.base, "half").delete();
      g.setting(90);
      until(() -> g.hz() == 90 && idle());
      assertEquals("90/90", set());
      assertNull(g.view(true).problem);
    }
  }

  /** 只剩 --latency：说清楚是猜的，锁着也不为它去改 */
  @Test public void latencyIsOnlyAGuess() throws Exception {
    maker();
    onlyDisplay("");
    adopt = true;
    bootMaker(120, true);
    assertEquals(120, g.hz());
    k.put("half", "");
    new File(k.base, "calls").delete();
    look(6000);
    assertEquals(notes + "", 1, notes.stream().filter(s -> s.endsWith("（只问得到合成服务的周期，不一定是屏幕的），不改它")).count());
    assertEquals("", k.calls());
    assertEquals(120, g.hz());
  }

  @Test public void theRawTextIsKeptOnce() throws Exception {
    maker();
    onlyDisplay("    mActiveSfDisplayMode=null " + "x".repeat(300) + "\n");
    String f = new String(Files.readAllBytes(new File(k.bin, "dumpsys").toPath()), StandardCharsets.UTF_8);
    k.fake("dumpsys", f.substring(f.indexOf('\n') + 1).replace("echo $((1000000000 / r))", "echo 0"));
    bootAdopt(0, false);
    until(() -> notes.size() == 1 && idle());
    assertTrue(notes.get(0), notes.get(0).startsWith("屏幕刷新率：读不出系统实际的，原文：activeMode: something new mActiveSfDisplayMode=null xxx"));
    assertTrue(notes.get(0), notes.get(0).length() < 200);
    assertEquals("", k.calls());
    assertEquals(60, g.hz());
  }

  /** 不锁定、系统自己换掉：渲染器跟着，它换回来又对上；一直不换回来，回到画面时重新试 */
  @Test public void aDriftWithoutThePinIsFollowed() throws Exception {
    maker();
    bootAdopt(0, true);
    until(() -> set().equals("120/120") && idle());
    new File(k.base, "calls").delete();
    k.put("sf", "60 60");
    look(6000);
    assertEquals(60, g.hz());
    assertEquals("60", vsync.get(vsync.size() - 1));
    assertEquals("向手机要的不跟着降，不然再也回不去", 120, g.hint());
    k.put("sf", "120 120");
    look(400_000);
    assertEquals(120, g.hz());
    assertEquals("120", vsync.get(vsync.size() - 1));
    assertNull(g.view(true).problem);
    k.put("sf", "60 60");
    look(400_000);
    assertEquals(60, g.hz());
    assertEquals("看着的时候一条写的都没有", "", k.calls());
    g.phone(P120, 120, false);
    skew += 10_000;
    k.put("dmd", "x");  // 系统重新算
    g.phone(P120, 120, true);
    until(() -> g.hz() == 120 && idle());
    assertEquals("120 120", read("sf"));
    assertNull(g.view(true).problem);
  }

  /** 系统怎么都不肯换：试三次就停，以后它自己换了渲染器还跟着；写过的设置关机时放回去；离开再回来只再试三次，同一句话不重复说 */
  @Test public void aSystemThatNeverGivesInIsFollowed() throws Exception {
    maker();
    k.put("always", "120 120");
    bootAdopt(60, true);
    until(() -> g.view(true).problem != null && idle());
    assertEquals(120, g.hz());
    assertEquals(GuestRefresh.TRIES, runs);
    assertTrue(g.beforePowerOff(), g.beforePowerOff().contains("min_refresh_rate 60"));
    k.put("always", "90 90");
    look(6000);
    assertEquals(90, g.hz());
    assertEquals("90", vsync.get(vsync.size() - 1));
    int n = notes.size();
    for (int i = 1; i <= 2; i++) {
      int r = runs;
      g.phone(P120, 120, false);
      skew += 10_000;
      g.phone(P120, 120, true);
      until(() -> runs >= r + GuestRefresh.TRIES && g.view(true).problem != null && idle());
      assertEquals(r + GuestRefresh.TRIES, runs);
    }
    assertEquals(notes + "", n, notes.size());
  }

  @Test public void aBootThatWasNotAt60IsTold() throws Exception {
    maker();
    bootAdopt(60, true);
    until(() -> notes.size() == 1 && idle());
    assertEquals("[屏幕刷新率：虚拟机换到 60 Hz（系统本来在 120 Hz）]", notes.toString());
    assertEquals("min_refresh_rate=60\npeak_refresh_rate=60\n", k.calls());
  }

  /** 没换成：第一次就记一行、很快再试，最多三次；没回话和系统不肯换都算 */
  @Test public void theFirstFailureIsToldAndRetriedSoon() throws Exception {
    maker();
    broken = new IOException("等太久没回话");
    g.firstRetryMs = 300;
    bootAdopt(120, true);
    until(() -> notes.size() == 1);
    assertEquals("屏幕刷新率：没换成 120 Hz，过一会儿再试：等太久没回话", notes.get(0));
    assertEquals(1, runs);
    broken = null;
    until(() -> set().equals("120/120") && idle());
    assertEquals(2, runs);
    assertNull(g.view(true).problem);

    k.put("always", "60 60");
    g.firstRetryMs = 5;
    new File(k.base, "calls").delete();
    notes.clear();
    vsync.clear();
    g.setting(90);
    until(() -> g.view(true).problem != null && idle());
    assertEquals(k.calls(), GuestRefresh.TRIES, k.calls().split("min_refresh_rate=90\n", -1).length - 1);
    assertEquals(notes + "", 2, notes.size());
    assertTrue(notes.get(0), notes.get(0).startsWith("屏幕刷新率：没换成 90 Hz，过一会儿再试："));
    assertTrue(notes.get(1), notes.get(1).startsWith("屏幕刷新率：没换成 90 Hz，还是 60 Hz："));
    assertEquals("渲染器跟着实际的", "60", vsync.get(vsync.size() - 1));
    assertEquals(60, g.hz());
  }

  /** 原版安卓：发的命令一个字不多，换完也不去看 */
  @Test public void otherSystemsAreNotTouched() throws Exception {
    for (int hz : new int[] {60, 90, 120}) {
      String s = GuestRefresh.script(hz);
      assertFalse(s, s.contains("secure") || s.contains("global") || s.contains("--displays"));
    }
    boot(120);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> g.hz() == 120 && idle());
    skew += 1_000_000;
    g.phone(P120, 120, true);
    Thread.sleep(100);
    assertEquals(1, runs);
    assertFalse(RefreshRate.digest(g.view(true)).contains("厂商"));
  }

  // ---- 厂商系统：不按应用降刷新率（GuestRefresh.HOLD_PREF）。假的一加里有 app90 = 前台是它只肯给 90 的应用，那个设置不是自动时不管 ----

  private void bootHold(int setting, boolean pin, boolean hold) throws Exception {
    g.boot("a", setting, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.maker(pin, true, hold);
    g.patched(true);
    g.phone(P120, 120, true);
    int n = runs;
    g.booted();
    until(() -> runs > n && g.view(true).problem == null && idle());
    notes.clear();
  }

  private static final String MAKER_RATE = "oplus_customize_screen_refresh_rate", HELD = "vmbench_fps_hold";

  /** v167 的真机日志里的样子：手机一直 120，虚拟机到了某些应用里就是 90 */
  @Test public void anAppAt90IsHeldAt120() throws Exception {
    maker();
    k.put("app90", "");
    bootHold(0, false, true);
    assertEquals("3", read(MAKER_RATE));
    assertEquals("null,3", read(HELD));
    assertEquals("120/120", set());
    assertNull("省帧的不碰", read("settings_shutdown_adfr_oti"));
    look(6000);
    look(40_000);
    assertEquals(notes + "", 0, notes.size());
    assertEquals(120, g.hz());
    assertEquals(120, g.hint());
    String d = RefreshRate.digest(g.view(true));
    assertTrue(d, d.endsWith("\n虚拟机和手机：没看到对不上；不按应用降刷新率：厂商的设置定在同一档了\n"));
    // 手机省电、发热降到 60：照旧跟着降，恢复了一起升
    for (int[] t : new int[][] {{60, 2}, {120, 3}}) {
      skew += 6000;
      g.phone(P120, t[0], true);
      skew += 2000;
      g.phone(P120, t[0], true);
      until(() -> g.hz() == t[0] && idle());
      assertEquals("" + t[1], read(MAKER_RATE));
      assertEquals("null," + t[1], read(HELD));
      assertEquals(t[0] + "/" + t[0], set());
    }
  }

  @Test public void withoutTheHoldTheMismatchIsTold() throws Exception {
    maker();
    bootHold(0, false, false);
    k.put("app90", "");
    look(6000);
    assertEquals(90, g.hz());
    assertEquals("手机还是按选的", 120, g.hint());
    assertNull(read(MAKER_RATE));
    assertTrue(notes + "", notes.get(0).endsWith("「厂商系统锁定刷新率」关着，不改它，渲染器跟着它"));
    String d = RefreshRate.digest(g.view(true));
    assertTrue(d, d.endsWith("\n虚拟机和手机：看到 1 次对不上，最近一次虚拟机 90、手机 120，渲染器跟着虚拟机，手机不变；不按应用降刷新率：关\n"));
  }

  /** 虚拟机里自己选过的：一开始就不碰；我们写了以后又改的，也不再碰，关机重开还是不碰 */
  @Test public void aChoiceMadeInTheGuestIsLeftAlone() throws Exception {
    maker();
    k.put(MAKER_RATE, "1");
    bootHold(0, false, true);
    assertEquals("1", read(MAKER_RATE));
    assertNull(read(HELD));
    assertEquals("theirs", g.view(true).held);
    new File(k.base, MAKER_RATE).delete();
    bootHold(0, false, true);
    assertEquals("3", read(MAKER_RATE));
    k.put(MAKER_RATE, "0");
    for (int i = 0; i < 2; i++) {
      bootHold(0, false, true);
      assertEquals("0", read(MAKER_RATE));
      assertEquals("user", read(HELD));
    }
    k.put("app90", "");
    look(6000);
    assertEquals(90, g.hz());
    String m = notes.get(notes.size() - 1);
    assertTrue(m, m.endsWith("。虚拟机里自己选过刷新率，不改它，渲染器跟着它；手机 120 Hz，不跟着变"));
  }

  @Test public void lowPowerPutsTheMakersSettingBack() throws Exception {
    maker();
    k.put(MAKER_RATE, "0");
    bootHold(0, false, true);
    assertEquals("0,3", read(HELD));
    k.put("low_power", "1");
    bootHold(0, false, true);
    assertEquals("0", read(MAKER_RATE));
    assertNull(read(HELD));
    assertEquals("low", g.view(true).held);
    k.put("low_power", "0");
    bootHold(0, false, true);
    assertEquals("3", read(MAKER_RATE));
    // 省电时系统自己写成 60 的：不当成用户改的，也不碰
    k.put("low_power", "1");
    k.put(MAKER_RATE, "2");
    bootHold(0, false, true);
    assertEquals("2", read(MAKER_RATE));
    assertEquals("0,3", read(HELD));
    assertEquals("low", g.view(true).held);
    k.put("low_power", "0");
    k.put(MAKER_RATE, "3");
    bootHold(0, false, true);
    assertEquals("ours", g.view(true).held);
  }

  /** 关掉就放回去；锁定开着时先放回去，它记下的才是真正原来的 */
  @Test public void turningTheHoldOffPutsItBack() throws Exception {
    maker();
    bootHold(0, false, true);
    bootHold(0, false, false);
    assertNull(read(MAKER_RATE));
    assertNull(read(HELD));
    assertEquals("120/120", set());
    bootHold(0, false, true);
    bootHold(0, true, true);
    assertEquals("3", read(MAKER_RATE));
    assertEquals("null,null", read("vmbench_fps_was"));
    assertNull(read(HELD));
  }

  /** 定住了系统还是要换（厂商的名单、高温）：只说，不抢 */
  @Test public void aHeldSystemThatStillSwitchesIsNotFought() throws Exception {
    maker();
    bootHold(0, false, true);
    k.put("always", "90 90");
    String calls = k.calls();
    look(6000);
    look(40_000);
    assertEquals(calls, k.calls());
    assertEquals(90, g.hz());
    assertEquals(notes + "", 1, notes.size());
    assertTrue(notes + "", notes.get(0).endsWith("（系统里的设置 3/null/120/120）。厂商的设置已经定在 120 了还是这样，不抢，渲染器跟着它；手机 120 Hz，不跟着变"));
    // 只回一次桌面：它自己回到 120 就对上了
    new File(k.base, "always").delete();
    look(130_000);
    assertEquals(120, g.hz());
    assertNull(g.view(true).problem);
  }

  /** v167 日志第 256 秒：手机自己降到 90 几秒又回来，虚拟机不跟；一直是 90 才跟 */
  @Test public void aShortDipOfThePhoneIsNotFollowed() throws Exception {
    maker();
    bootHold(0, false, true);
    skew += 20_000;
    g.phone(P120, 90, true);
    skew += 4000;
    g.phone(P120, 90, true);
    until(this::idle);
    assertEquals(120, g.hz());
    g.phone(P120, 120, true);
    until(this::idle);
    assertEquals(1, g.view(true).dips);
    assertTrue(RefreshRate.digest(g.view(true)).contains("；手机短时间降了又回来 1 次，没跟；"));
    g.phone(P120, 90, true);
    skew += 10_500;
    g.phone(P120, 90, true);
    until(() -> g.hz() == 90 && idle());
    assertEquals("1", read(MAKER_RATE));
    assertEquals("屏幕刷新率：虚拟机换到 90 Hz（手机降到 90 Hz 了）", notes.get(notes.size() - 1));
  }
}
