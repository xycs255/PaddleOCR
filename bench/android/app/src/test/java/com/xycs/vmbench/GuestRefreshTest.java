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
        runs++;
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
    g.retryMs = g.busyMs = 5;
  }

  @After public void tearDown() {
    session = null;
    k.close();
  }

  private void boot(int setting) {
    g.boot("a", setting, RefreshRate.MAX, RefreshRate.table(P120), RefreshRate.LIVE, 60);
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
      g.boot("a", 0, RefreshRate.MAX, RefreshRate.table(P120), how, 120);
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

  /** 厂商系统自动时停在 60：上次留在 /data 里的 120 放回去，手机给 120 也不升；手动选了 120 马上换，改回自动又降下来 */
  @Test public void aMakersSystemStaysAt60OnAuto() throws Exception {
    k.put("min", "120");
    k.put("peak", "120");
    g.boot("a", 0, RefreshRate.MAKER_AUTO, RefreshRate.table(P120), RefreshRate.LIVE, 60);
    g.patched(true);
    g.phone(P120, 120, true);
    g.booted();
    until(() -> set().equals("60/60"));
    assertEquals("也不向手机多要", 60, g.hint());
    skew += 60_000;
    g.phone(P120, 120, true);
    Thread.sleep(100);
    assertEquals(60, g.hz());
    assertEquals(1, runs);
    g.setting(120);
    until(() -> g.hz() == 120 && set().equals("120/120"));
    assertEquals(120, g.hint());
    g.setting(0);
    skew += 60_000;
    g.phone(P120, 120, true);
    until(() -> g.hz() == 60 && set().equals("60/60"));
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
    g.boot("a", 0, RefreshRate.MAX, RefreshRate.table(P120), RefreshRate.LIVE, 60);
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
    g.boot("a", 90, RefreshRate.MAX, RefreshRate.table(P120), RefreshRate.REBOOT, 90);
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
    g.boot("a", 0, RefreshRate.MAX, new int[] {60}, RefreshRate.LIVE, 60);
    assertEquals(SelfCheck.SKIP, g.test()[0]);
  }
}
