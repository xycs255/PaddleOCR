package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 模拟 Wi-Fi 断开：摘要里怎么说，什么时候存一段系统日志，存的是哪一段 */
public class WifiDropsTest {
  @Rule public final TemporaryFolder dir = new TemporaryFolder();

  private static String digest(String... lines) {
    List<String> l = new ArrayList<>(Collections.singletonList("[    1.0] Linux version 7.2"));
    l.addAll(Arrays.asList(lines));
    return LogDigest.digest(l, null, VmEngine.ERR_LINE, 0, Collections.emptyList(), 0);
  }

  /** v167 真机日志里的那几行：每次连上约一分钟就断，内核没写是谁 */
  @Test public void theOldKernelIsNamed() {
    String d = digest("[    0.2] um_wifi: an imitation: WPA2, 866 Mbit/s, -48 dBm", "[   24.3] um_wifi: connected", "[   83.0] um_wifi: disconnected, reason 3", "[   83.4] um_wifi: connected",
        "[  144.4] um_wifi: disconnected, reason 3", "[  144.9] um_wifi: connected", "[  205.9] um_wifi: disconnected, reason 3", "[  208.1] um_wifi: connected", "[  269.4] um_wifi: disconnected, reason 3", "[  269.8] um_wifi: connected");
    assertTrue(d, d.contains("==Wi-Fi 断开==\n断开 4 次，又连上 4 次：83.0 秒（连了 58.7 秒）、144.4 秒（连了 61.0 秒）、205.9 秒（连了 61.0 秒）、269.4 秒（连了 61.3 秒）\n"
        + "其中 4 次是连上约一分钟就断：v167 的内核这样，是我们的毛病，之后的修了（补丁 0192）\n"));
  }

  @Test public void theNewKernelSaysWho() {
    String d = digest("[   24.3] um_wifi: connected", "[   40.0] um_wifi: disconnected, reason 3, by wpa_supplicant/1203", "[   41.0] um_wifi: connected",
        "[  102.4] um_wifi: disconnected, reason 3, by kworker/u16:3/77", "[  103.0] um_wifi: connected", "[  164.4] um_wifi: disconnected, reason 3, by kworker/3:0/99");
    assertTrue(d, d.contains("断开 3 次，又连上 2 次：") && d.contains("\n谁断的：安卓（wpa_supplicant） 1 次、内核自己（kworker） 2 次\n其中 2 次是连上约一分钟就断：像内核检查频道没过"));
  }

  @Test public void onlyTheLastBootAndOnlyWhenThereIsOne() {
    assertFalse(digest("[   24.3] um_wifi: connected").contains("==Wi-Fi 断开=="));
    assertFalse(digest("[   24.3] um_wifi: disconnected, reason x").contains("==Wi-Fi 断开=="));
    String d = digest("[   24.3] um_wifi: connected", "[   84.3] um_wifi: disconnected, reason 3", "[    1.0] Linux version 7.2", "[   24.3] um_wifi: connected", "[   34.3] um_wifi: disconnected, reason 3");
    assertTrue(d, d.contains("==Wi-Fi 断开==\n断开 1 次，又连上 0 次：34.3 秒（连了 10.0 秒）\n"));
    assertFalse(d, d.contains("约一分钟"));
  }

  @Test public void threeAtOnceThenRarely() {
    WifiDrops w = new WifiDrops();
    long m = 60_000;
    assertTrue(w.take(m));
    assertFalse("连着抖的算一次", w.take(m + 5_000));
    assertTrue(w.take(2 * m) && w.take(3 * m));
    assertFalse(w.take(4 * m) || w.take(12 * m));
    assertTrue(w.take(13 * m));
    int n = 4;
    for (long t = 14 * m; t < 600 * m; t += m) if (w.take(t)) n++;
    assertEquals(WifiDrops.MOST, n);
    w.begin(new File(dir.getRoot(), "none"));
    assertTrue(w.take(601 * m));
  }

  /** 真的 awk、假的 logcat：只要和 Wi-Fi 有关的，刷屏的挤不掉，太多时两头都在 */
  @Test public void theScriptKeepsBothEnds() throws Exception {
    File bin = dir.newFolder("bin"), cat = new File(bin, "logcat");
    Files.write(cat.toPath(), ("#!/bin/sh\necho \"$*\" >" + bin + "/args\n"
        + "i=0; while [ $i -lt 300 ]; do echo '12-27 16:55:25.123  5762  7471 I TapHttp.:  RetryAndFollowUp'; i=$((i+1)); done\n"
        + "i=0; while [ $i -lt $N ]; do echo \"12-27 16:55:25.123   829  1501 D WifiClientModeImpl: line$i\"; i=$((i+1)); done\n"
        + "echo '12-27 16:55:26.000  2001  2001 I wpa_supplicant: wlan0: CTRL-EVENT-DISCONNECTED'\n"
        + "echo '12-27 16:55:26.000   770   770 I logcat  : type=1400 audit(0.0:3986): avc:  denied'\n"
        + "echo '12-27 16:55:26.000  2001  2001 D OplusWifiSelfRecovery: x'\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(cat.setExecutable(true));
    String t = run(bin, 10);
    assertEquals(t, 12, t.trim().split("\n").length);
    assertTrue(t, t.startsWith("12-27 16:55:25.123   829  1501 D WifiClientModeImpl: line0\n") && t.contains("CTRL-EVENT-DISCONNECTED") && !t.contains("TapHttp"));
    String args = new String(Files.readAllBytes(new File(bin, "args").toPath()), StandardCharsets.UTF_8).trim();
    assertTrue(args, args.matches("-d -b main,system -v threadtime -T \\d{10}\\.000"));
    assertTrue(args, Math.abs(System.currentTimeMillis() / 1000 - 17 - Long.parseLong(args.replaceAll(".* (\\d+)\\.000", "$1"))) < 10);
    int h = WifiDrops.HEAD, all = h + WifiDrops.TAIL;
    for (int n : new int[] {h - 2, h - 1, all - 2, all - 1, 300}) {
      t = run(bin, n);
      String[] l = t.trim().split("\n");
      assertEquals(t, n + 2 > all ? all + 1 : n + 2, l.length);
      assertEquals(n + 2 > all, t.contains("（中间略去 " + (n + 2 - all) + " 行）"));
      assertTrue(t, l[h - 1].endsWith(n >= h ? "line" + (h - 1) : n == h - 1 ? "DISCONNECTED" : "x") && l[l.length - 1].endsWith("OplusWifiSelfRecovery: x"));
    }
  }

  /** 名字正好压在截断的地方：先遮再截，不留半截 */
  @Test public void aNameAtTheCutIsNotLeftInHalf() {
    WifiSet w = WifiSet.fresh();
    w.ssid = "MyHomeNetwork";
    StringBuilder b = new StringBuilder("12-27 16:55:26.000  2001  2001 D WifiX: ");
    while (b.length() < 233) b.append('.');
    String t = WifiDrops.trim(Identity.Mask.of(Identity.legacy("x"), w.secrets()).hide(b + "\"MyHomeNetwork\" rest " + b + "\nnext"));
    assertFalse(t, t.contains("MyH"));
    assertTrue(t, t.contains("…") && t.endsWith("\nnext") && t.split("\n")[0].length() <= 241);
  }

  private static String run(File bin, int n) throws Exception {
    File sh = new File(bin, "cmd");  // 和 GuestShell 一样写成文件
    Files.write(sh.toPath(), WifiDrops.script(17).getBytes(StandardCharsets.UTF_8));
    ProcessBuilder p = new ProcessBuilder("sh", sh.getPath());
    p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    p.environment().put("N", "" + n);
    p.redirectErrorStream(true);
    Process x = p.start();
    String t = new String(x.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, x.waitFor());
    return t;
  }

  @Test public void savedOneAfterAnother() throws Exception {
    File f = new File(dir.getRoot(), WifiDrops.FILE);
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    WifiDrops.write(f, o);
    assertEquals(0, o.size());
    WifiDrops.save(f, "—— 一 ——", "a");
    WifiDrops.save(f, "—— 二 ——", "");
    WifiDrops.write(f, o);
    assertEquals("\n==Wi-Fi 断开时的系统日志==\n—— 一 ——\na\n—— 二 ——\n（这几秒里没有和 Wi-Fi 有关的系统日志）\n", o.toString("UTF-8"));
    new WifiDrops().begin(f);
    assertFalse(f.exists());
  }
}
